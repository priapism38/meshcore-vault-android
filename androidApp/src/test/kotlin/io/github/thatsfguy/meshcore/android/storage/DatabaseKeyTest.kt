package io.github.thatsfguy.meshcore.android.storage

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class DatabaseKeyTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Vault : SecretVault {
        var seals = 0
        var failure: Exception? = null
        override suspend fun seal(plaintext: ByteArray): ByteArray {
            failure?.let { throw it }
            seals++
            return byteArrayOf(99) + plaintext
        }
        override suspend fun unseal(sealed: ByteArray): ByteArray {
            failure?.let { throw it }
            check(sealed.first() == 99.toByte())
            return sealed.drop(1).toByteArray()
        }
    }

    @Test fun `new key is roundtripped and durably stored before it is returned`() = runBlocking {
        val vault = Vault()
        var stored: String? = null
        var committed = false
        val result = WrappedDatabaseKey().load({ stored }, {
            stored = it
            committed = true
            true
        }, vault, allowCreate = true)
        assertTrue(committed)
        assertEquals(32, result.size)
        assertContentEquals(result, vault.unseal(Base64.decode(stored, Base64.NO_WRAP)))
        assertEquals(1, vault.seals)
    }

    @Test fun `existing wrapper is read without sealing or overwriting`() = runBlocking {
        val vault = Vault()
        val expected = ByteArray(32) { it.toByte() }
        val stored = Base64.encodeToString(byteArrayOf(99) + expected, Base64.NO_WRAP)
        assertContentEquals(expected, WrappedDatabaseKey().load({ stored }, { error("overwrite") }, vault, false))
        assertEquals(0, vault.seals)
    }

    @Test fun `missing wrapper for saved encrypted history never creates a replacement`() = runBlocking {
        val vault = Vault()
        assertFailsWith<StorageUnavailableException> {
            WrappedDatabaseKey().load({ null }, { error("write") }, vault, allowCreate = false)
        }
        assertEquals(0, vault.seals)
    }

    @Test fun `unseal failure preserves wrapper and original cause`() = runBlocking {
        val failure = IllegalStateException("diagnostic-only secret-like text")
        val vault = Vault().apply { this.failure = failure }
        val exception = assertFailsWith<StorageUnavailableException> {
            WrappedDatabaseKey().load({ "AQ==" }, { error("overwrite") }, vault, false)
        }
        assertSame(failure, exception.cause)
        assertFalse(exception.message.orEmpty().contains("diagnostic-only"))
        assertEquals(0, vault.seals)
    }

    @Test fun `malformed wrapper and wrong-length key cannot be replaced`() = runBlocking {
        for (stored in listOf("%%%", Base64.encodeToString(byteArrayOf(99, 1, 2), Base64.NO_WRAP))) {
            val vault = Vault()
            assertFailsWith<StorageUnavailableException> {
                WrappedDatabaseKey().load({ stored }, { error("overwrite") }, vault, true)
            }
            assertEquals(0, vault.seals)
        }
    }

    @Test fun `failed disk commit never permits memory-only wrapper on retry`() = runBlocking {
        val keys = WrappedDatabaseKey()
        val vault = Vault()
        var memoryOnly: String? = null
        assertFailsWith<StorageUnavailableException> {
            keys.load({ null }, { memoryOnly = it; false }, vault, true)
        }
        assertNotNull(memoryOnly)
        assertFailsWith<StorageUnavailableException> {
            keys.load({ memoryOnly }, { error("retry write") }, vault, false)
        }
        assertEquals(1, vault.seals)
    }

    @Test fun `sealing failure does not write a wrapper`() = runBlocking<Unit> {
        val vault = Vault().apply { failure = IllegalStateException("locked") }
        assertFailsWith<StorageUnavailableException> {
            WrappedDatabaseKey().load({ null }, { error("write") }, vault, true)
        }
    }

    @Test fun `secret purge retains durable database wrapper and removes other secrets`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("meshcore_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val preferences = Preferences(context)
        assertTrue(preferences.putSealedDurably("db_passphrase", "wrapped-database-key"))
        preferences.putSealed("password_node", "wrapped-password")
        preferences.clearAllSealed()
        assertEquals("wrapped-database-key", preferences.getSealed("db_passphrase"))
        assertEquals(null, preferences.getSealed("password_node"))
    }

    @Test fun `plaintext detection requires the complete header`() {
        val file = temporary.newFile()
        file.writeBytes("SQLite format 3\u0000".encodeToByteArray())
        assertTrue(DatabaseKey.isPlaintextDatabase(file))
        file.writeBytes("SQLite format 3X".encodeToByteArray())
        assertFalse(DatabaseKey.isPlaintextDatabase(file))
    }
}
