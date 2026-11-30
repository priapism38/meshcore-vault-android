package io.github.thatsfguy.meshcore.android.storage

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real Keystore authorizations using an isolated alias and database family. */
@RunWith(AndroidJUnit4::class)
class DatabaseKeyPolicyTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var alias: String
    private lateinit var prefsName: String

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val id = UUID.randomUUID().toString()
        root = File(context.cacheDir, "database-key-policy-$id").apply { check(mkdir()) }
        alias = KeystoreDatabaseKeyVault.KEY_ALIAS + ".test." + id
        prefsName = "database-key-policy-$id"
        assertTrue("These tests require an unlocked secure emulator", AndroidDatabaseDeviceLock(context).secure)
        assertFalse(AndroidDatabaseDeviceLock(context).locked)
    }

    @After fun tearDown() {
        if (::alias.isInitialized) deleteOwnedAlias()
        if (::prefsName.isInitialized) context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        if (::root.isInitialized) {
            check(root.parentFile == context.cacheDir && root.name.startsWith("database-key-policy-"))
            root.deleteRecursively()
        }
    }

    @Test fun databaseKeyPolicyIsVerifiedAfterRecreatingTheVault() = runBlocking {
        val expected = ByteArray(32) { it.toByte() }
        val vault = isolatedVault()
        val wrapped = vault.seal(expected)
        val loaded = checkNotNull(AndroidDatabaseWrappingKeys(alias).load())
        assertTrue(AndroidDatabaseWrappingKeys(alias).isUnlockedDeviceRequired(loaded))
        assertArrayEquals(expected, isolatedVault().unseal(wrapped))
    }

    @Test fun missingKeystoreKeyPreservesWrapperAndCompleteEncryptedFileFamily() = runBlocking {
        val expected = ByteArray(32) { (it + 1).toByte() }
        val wrapper = Base64.encodeToString(isolatedVault().seal(expected), Base64.NO_WRAP)
        val preferences = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        check(preferences.edit().putString("wrapper", wrapper).commit())
        createEncryptedHistory(expected)
        val before = fileBytes()
        deleteOwnedAlias()
        val unavailable = expectUnavailable {
            WrappedDatabaseKey().prepare(
                read = { preferences.getString("wrapper", null) },
                persist = { error("A missing history key must not be replaced") },
                vault = isolatedVault(), allowCreate = false,
            )
        }
        assertEquals(StorageFailureReason.KEY_MISSING_OR_INVALIDATED, unavailable.reason)
        assertFalse(unavailable.reason.canRetry)
        assertEquals(wrapper, preferences.getString("wrapper", null))
        assertFilesEqual(before)
        assertEquals(null, AndroidDatabaseWrappingKeys(alias).load())
    }

    @Test fun damagedWrapperHasSafeFailureAndPreservesEncryptedFiles() = runBlocking {
        val expected = ByteArray(32) { (it + 1).toByte() }
        val wrapped = isolatedVault().seal(expected).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val wrapper = Base64.encodeToString(wrapped, Base64.NO_WRAP)
        createEncryptedHistory(expected)
        val before = fileBytes()
        val unavailable = expectUnavailable {
            WrappedDatabaseKey().prepare(
                read = { wrapper }, persist = { error("A damaged wrapper must not be replaced") },
                vault = isolatedVault(), allowCreate = false,
            )
        }
        assertEquals(StorageFailureReason.KEY_WRAPPER_DAMAGED, unavailable.reason)
        assertNotNull(unavailable.cause)
        assertEquals(unavailable.reason.safeMessage, unavailable.message)
        assertFalse(unavailable.message.orEmpty().contains(root.path))
        assertFalse(unavailable.message.orEmpty().contains(wrapper))
        assertFilesEqual(before)
    }

    private fun isolatedVault() = KeystoreDatabaseKeyVault(AndroidDatabaseDeviceLock(context), AndroidDatabaseWrappingKeys(alias))

    private fun deleteOwnedAlias() {
        check(alias.startsWith(KeystoreDatabaseKeyVault.KEY_ALIAS + ".test."))
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    private fun createEncryptedHistory(key: ByteArray) {
        System.loadLibrary("sqlcipher")
        val database = File(root, "history.db")
        SQLiteDatabase.openDatabase(database.path, key, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY, null, null).use {
            it.execSQL("CREATE TABLE history (message TEXT NOT NULL)")
            it.execSQL("INSERT INTO history VALUES ('preserved history')")
        }
        assertFalse(DatabaseKey.isPlaintextDatabase(database))
        // Unknown sidecars must survive a failure before any database open.
        for ((index, suffix) in listOf("-wal", "-shm", "-journal").withIndex()) {
            File(database.path + suffix).writeBytes(ByteArray(37 + index) { (it + index).toByte() })
        }
    }

    private fun fileBytes(): Map<String, ByteArray> = root.listFiles()!!.associate { it.name to it.readBytes() }

    private fun assertFilesEqual(before: Map<String, ByteArray>) {
        val after = fileBytes()
        assertEquals(before.keys, after.keys)
        before.forEach { (name, bytes) -> assertArrayEquals(name, bytes, after[name]) }
    }

    private suspend fun expectUnavailable(block: suspend () -> Unit): StorageUnavailableException {
        try {
            block()
            fail("Storage should be unavailable")
        } catch (expected: StorageUnavailableException) {
            return expected
        }
        error("No storage failure")
    }
}
