package io.github.thatsfguy.meshcore.android.storage

import android.content.Context
import android.util.Base64
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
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
import javax.crypto.AEADBadTagException
import java.security.UnrecoverableKeyException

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

    private suspend fun WrappedDatabaseKey.load(
        read: () -> String?,
        persist: (String) -> Boolean,
        vault: SecretVault,
        allowCreate: Boolean,
    ): ByteArray = prepare(read, persist, vault, allowCreate).passphrase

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
        val failure = assertFailsWith<StorageUnavailableException> {
            WrappedDatabaseKey().load({ null }, { error("write") }, vault, allowCreate = false)
        }
        assertEquals(StorageFailureReason.KEY_MISSING_OR_INVALIDATED, failure.reason)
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
            val failure = assertFailsWith<StorageUnavailableException> {
                WrappedDatabaseKey().load({ stored }, { error("overwrite") }, vault, true)
            }
            assertEquals(StorageFailureReason.KEY_WRAPPER_DAMAGED, failure.reason)
            assertEquals(0, vault.seals)
        }
    }

    @Test fun `failed disk commit never permits memory-only wrapper on retry`() = runBlocking {
        val keys = WrappedDatabaseKey()
        val vault = Vault()
        var memoryOnly: String? = null
        val first = assertFailsWith<StorageUnavailableException> {
            keys.load({ null }, { memoryOnly = it; false }, vault, true)
        }
        assertEquals(StorageFailureReason.KEY_PERSISTENCE_FAILED, first.reason)
        assertNotNull(memoryOnly)
        val retry = assertFailsWith<StorageUnavailableException> {
            keys.load({ memoryOnly }, { error("retry write") }, vault, false)
        }
        assertEquals(StorageFailureReason.KEY_PERSISTENCE_FAILED, retry.reason)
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
        assertTrue(preferences.putSealedDurably(DatabaseKey.PREF_KEY, "strict-wrapped-database-key"))
        preferences.putSealed("password_node", "wrapped-password")
        preferences.clearAllSealed()
        assertEquals("wrapped-database-key", preferences.getSealed("db_passphrase"))
        assertEquals("strict-wrapped-database-key", preferences.getSealed(DatabaseKey.PREF_KEY))
        assertEquals(null, preferences.getSealed("password_node"))
    }

    @Test fun `plaintext detection requires the complete header`() {
        val file = temporary.newFile()
        file.writeBytes("SQLite format 3\u0000".encodeToByteArray())
        assertTrue(DatabaseKey.isPlaintextDatabase(file))
        file.writeBytes("SQLite format 3X".encodeToByteArray())
        assertFalse(DatabaseKey.isPlaintextDatabase(file))
    }

    @Test fun `key exceptions have safe typed reasons without replacement writes`() = runBlocking {
        val cases = listOf(
            UserNotAuthenticatedException("private device diagnostic") to StorageFailureReason.DEVICE_LOCKED,
            UnrecoverableKeyException("private wrapped diagnostic").apply {
                initCause(UserNotAuthenticatedException())
            } to StorageFailureReason.DEVICE_LOCKED,
            UnrecoverableKeyException("private missing diagnostic") to StorageFailureReason.KEY_MISSING_OR_INVALIDATED,
            KeyPermanentlyInvalidatedException("private key diagnostic") to StorageFailureReason.KEY_MISSING_OR_INVALIDATED,
            AEADBadTagException("private wrapper diagnostic") to StorageFailureReason.KEY_WRAPPER_DAMAGED,
            IllegalStateException("private unknown diagnostic") to StorageFailureReason.UNKNOWN,
        )
        for ((cause, reason) in cases) {
            val vault = Vault().apply { failure = cause }
            val failure = assertFailsWith<StorageUnavailableException> {
                WrappedDatabaseKey().load({ "AQ==" }, { error("write") }, vault, true)
            }
            assertEquals(reason, failure.reason)
            assertSame(cause, failure.cause)
            assertEquals(reason.safeMessage, failure.message)
            assertFalse(failure.message.orEmpty().contains("private"))
            assertEquals(0, vault.seals)
        }
    }

    @Test fun `all reasons expose fixed safe presentation and retry policy`() {
        for (reason in StorageFailureReason.entries) {
            val cause = IllegalStateException("/private/key-wrapper/AQ==")
            val failure = StorageUnavailableException(reason, cause)
            assertEquals(reason.safeMessage, failure.message)
            assertSame(cause, failure.cause)
            assertFalse(failure.message.orEmpty().contains("/private"))
            assertFalse(failure.message.orEmpty().contains("AQ=="))
            if (reason != StorageFailureReason.DEVICE_LOCKED) {
                assertFalse(failure.message.orEmpty().contains("Unlock"))
            }
            assertEquals(reason in setOf(StorageFailureReason.DEVICE_LOCKED, StorageFailureReason.UNKNOWN), reason.canRetry)
        }
    }

    @Test fun `legacy recovery preserves original key and waits for a verified open`() = runBlocking {
        val original = ByteArray(32) { it.toByte() }
        val legacy = Vault()
        val strict = Vault()
        var legacyRecord: String? = Base64.encodeToString(legacy.seal(original), Base64.NO_WRAP)
        var current: String? = null
        var promotions = 0
        val prepared = WrappedDatabaseKey().prepare(
            read = { current }, persist = { error("fresh key write") }, vault = strict, allowCreate = false,
            readLegacy = { legacyRecord }, legacyVault = legacy,
            promoteLegacy = { current = it; legacyRecord = null; promotions++; true },
        )
        assertContentEquals(original, prepared.passphrase)
        assertEquals(null, current)
        assertNotNull(legacyRecord)
        assertEquals(0, promotions)
        prepared.commitVerifiedOpen()
        prepared.commitVerifiedOpen()
        assertEquals(1, promotions)
        assertEquals(null, legacyRecord)
        assertContentEquals(original, WrappedDatabaseKey().load({ current }, { error("write") }, strict, false))
    }

    @Test fun `unverified legacy open cannot retire the original wrapper`() = runBlocking {
        val legacy = Vault()
        val originalRecord = Base64.encodeToString(legacy.seal(ByteArray(32) { 7 }), Base64.NO_WRAP)
        var legacyRecord: String? = originalRecord
        var promotions = 0
        val prepared = WrappedDatabaseKey().prepare(
            read = { null }, persist = { error("write") }, vault = Vault(), allowCreate = false,
            readLegacy = { legacyRecord }, legacyVault = legacy,
            promoteLegacy = { legacyRecord = null; promotions++; true },
        )
        // The caller discards a key that failed database verification.
        prepared.passphrase.fill(0)
        assertEquals(0, promotions)
        assertEquals(originalRecord, legacyRecord)
    }

    @Test fun `legacy recovery cannot use a strict policy failure as a downgrade`() = runBlocking {
        val legacy = Vault()
        val originalRecord = Base64.encodeToString(legacy.seal(ByteArray(32) { 7 }), Base64.NO_WRAP)
        val strict = Vault().apply { failure = StorageUnavailableException(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE) }
        val failure = assertFailsWith<StorageUnavailableException> {
            WrappedDatabaseKey().prepare(
                read = { null }, persist = { error("write") }, vault = strict, allowCreate = true,
                readLegacy = { originalRecord }, legacyVault = legacy,
                promoteLegacy = { error("retire legacy") },
            )
        }
        assertEquals(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE, failure.reason)
        assertEquals(1, legacy.seals)
    }

    @Test fun `strict wrapper failure never falls back to an available legacy wrapper`() = runBlocking {
        val legacy = Vault()
        val strict = Vault().apply { failure = UserNotAuthenticatedException() }
        val failure = assertFailsWith<StorageUnavailableException> {
            WrappedDatabaseKey().prepare(
                read = { "AQ==" }, persist = { error("write") }, vault = strict, allowCreate = false,
                readLegacy = { error("legacy must not be read") }, legacyVault = legacy,
                promoteLegacy = { error("retire legacy") },
            )
        }
        assertEquals(StorageFailureReason.DEVICE_LOCKED, failure.reason)
    }

    @Test fun `failed legacy promotion poisons memory-only strict record until restart`() = runBlocking {
        val keys = WrappedDatabaseKey()
        val legacy = Vault()
        val originalRecord = Base64.encodeToString(legacy.seal(ByteArray(32) { 7 }), Base64.NO_WRAP)
        var current: String? = null
        val prepared = keys.prepare(
            read = { current }, persist = { error("write") }, vault = Vault(), allowCreate = false,
            readLegacy = { originalRecord }, legacyVault = legacy,
            promoteLegacy = { current = it; false },
        )
        val failure = assertFailsWith<StorageUnavailableException> { prepared.commitVerifiedOpen() }
        assertEquals(StorageFailureReason.KEY_PERSISTENCE_FAILED, failure.reason)
        assertNotNull(current)
        assertEquals(StorageFailureReason.KEY_PERSISTENCE_FAILED, assertFailsWith<StorageUnavailableException> {
            keys.load({ current }, { error("write") }, Vault(), false)
        }.reason)
    }

    @Test fun `preference promotion publishes strict wrapper and retires legacy together`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("meshcore_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = Preferences(context)
        assertFalse(DatabaseKey.hasWrapper(prefs))
        assertTrue(prefs.putSealedDurably(DatabaseKey.LEGACY_PREF_KEY, "legacy"))
        assertTrue(DatabaseKey.hasWrapper(prefs))
        assertTrue(prefs.promoteDatabaseKeyDurably("strict"))
        assertEquals(null, prefs.getSealed(DatabaseKey.LEGACY_PREF_KEY))
        assertEquals("strict", Preferences(context).getSealed(DatabaseKey.PREF_KEY))
        assertTrue(DatabaseKey.hasWrapper(prefs))
    }

    @Test fun `a throwing first commit retains its diagnostic cause and blocks memory-only retry`() = runBlocking {
        val keys = WrappedDatabaseKey()
        val cause = IllegalStateException("private disk diagnostic")
        var memoryOnly: String? = null
        val failure = assertFailsWith<StorageUnavailableException> {
            keys.load({ null }, { memoryOnly = it; throw cause }, Vault(), true)
        }
        assertEquals(StorageFailureReason.KEY_PERSISTENCE_FAILED, failure.reason)
        assertSame(cause, failure.cause)
        assertFalse(failure.message.orEmpty().contains("private"))
        val retry = assertFailsWith<StorageUnavailableException> {
            keys.load({ memoryOnly }, { error("write") }, Vault(), false)
        }
        assertEquals(StorageFailureReason.KEY_PERSISTENCE_FAILED, retry.reason)
        assertSame(cause, retry.cause)
    }

    @Test fun `cancellation while unsealing propagates without storing another key`() = runBlocking {
        val cause = CancellationException("cancelled open")
        val vault = Vault().apply { failure = cause }
        assertSame(cause, assertFailsWith<CancellationException> {
            WrappedDatabaseKey().load({ "AQ==" }, { error("write") }, vault, true)
        })
        assertEquals(0, vault.seals)
    }

    @Test fun `an incorrectly typed stored wrapper is classified as damaged`() = runBlocking {
        val cause = ClassCastException("private preference diagnostic")
        val failure = assertFailsWith<StorageUnavailableException> {
            WrappedDatabaseKey().load({ throw cause }, { error("write") }, Vault(), true)
        }
        assertEquals(StorageFailureReason.KEY_WRAPPER_DAMAGED, failure.reason)
        assertSame(cause, failure.cause)
    }

    @Test fun `a changed legacy record cannot be retired by an earlier prepared key`() = runBlocking {
        val legacy = Vault()
        var legacyRecord: String? = Base64.encodeToString(legacy.seal(ByteArray(32) { 7 }), Base64.NO_WRAP)
        val prepared = WrappedDatabaseKey().prepare(
            read = { null }, persist = { error("write") }, vault = Vault(), allowCreate = false,
            readLegacy = { legacyRecord }, legacyVault = legacy,
            promoteLegacy = { error("retire changed record") },
        )
        legacyRecord = "changed-wrapper"
        val failure = assertFailsWith<StorageUnavailableException> { prepared.commitVerifiedOpen() }
        assertEquals(StorageFailureReason.KEY_WRAPPER_DAMAGED, failure.reason)
        assertEquals("changed-wrapper", legacyRecord)
    }

    @Test fun `a duplicate legacy wrapper is retired only after strict key verification`() = runBlocking {
        val vault = Vault()
        val strict = Base64.encodeToString(vault.seal(ByteArray(32) { 8 }), Base64.NO_WRAP)
        var legacy: String? = "legacy-wrapper"
        var promotions = 0
        val prepared = WrappedDatabaseKey().prepare(
            read = { strict }, persist = { error("write") }, vault = vault, allowCreate = false,
            readLegacy = { legacy }, legacyVault = Vault().apply { failure = IllegalStateException("must not unseal") },
            promoteLegacy = { assertEquals(strict, it); legacy = null; promotions++; true },
        )
        assertEquals("legacy-wrapper", legacy)
        assertEquals(0, promotions)
        prepared.commitVerifiedOpen()
        assertEquals(null, legacy)
        assertEquals(1, promotions)
    }
}
