package io.github.thatsfguy.meshcore.android.storage

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real SQLCipher JNI, Room schema validation and Keystore on an isolated database directory. */
@RunWith(AndroidJUnit4::class)
class EncryptedDatabaseTest {
    private lateinit var context: IsolatedContext

    @Before fun setUp() {
        closePublishedDatabase()
        val base = ApplicationProvider.getApplicationContext<Context>()
        context = IsolatedContext(base, File(base.cacheDir, "encrypted-db-test-" + UUID.randomUUID()).apply {
            check(mkdir())
        })
    }

    @After fun tearDown() {
        closePublishedDatabase()
        context.getSharedPreferences("meshcore_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        // Only a newly generated test-owned directory is ever removed.
        check(context.root.parentFile == context.cacheDir)
        context.root.deleteRecursively()
    }

    @Test fun freshEncryptedOpenPersistsRowsAndPublishesOneVerifiedInstance() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val opens = (1..2).map { pool.submit<MeshCoreDatabase> {
                start.await()
                MeshCoreDatabase.openEncrypted(context)
            } }
            start.countDown()
            val first = opens[0].get(30, TimeUnit.SECONDS)
            assertSame(first, opens[1].get(30, TimeUnit.SECONDS))
            runBlocking { first.messages().insert(message("new encrypted history", 1)) }
            assertNotNull(Preferences(context).getSealed("db_passphrase"))
            assertNull(DatabaseKey.encryptionUnavailableReason)
            closePublishedDatabase()
            assertFalse(DatabaseKey.isPlaintextDatabase(context.getDatabasePath("meshcore.db")))
            val reopened = MeshCoreDatabase.openEncrypted(context)
            assertEquals(listOf("new encrypted history"), texts(reopened))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun wrongValidKeyAndMissingWrapperPreserveHistoryAndDoNotPublishFailedOpen() = runBlocking {
        val database = MeshCoreDatabase.openEncrypted(context)
        database.messages().insert(message("history survives key failures", 1))
        closePublishedDatabase()
        val before = databaseFiles()
        val preferences = Preferences(context)
        val original = checkNotNull(preferences.getSealed("db_passphrase"))
        val wrong = Base64.encodeToString(KeystoreSecretVault().seal(ByteArray(32) { 42 }), Base64.NO_WRAP)
        check(preferences.putSealedDurably("db_passphrase", wrong))
        expectUnavailable { MeshCoreDatabase.openEncrypted(context) }
        assertNull(publishedDatabase())
        assertEquals(wrong, preferences.getSealed("db_passphrase"))
        assertFilesEqual(before)
        assertFalse(context.getDatabasePath("meshcore-nokey.db").exists())

        check(context.getSharedPreferences("meshcore_prefs", Context.MODE_PRIVATE)
            .edit().remove("sealed_db_passphrase").commit())
        expectUnavailable { MeshCoreDatabase.openEncrypted(context) }
        assertNull(preferences.getSealed("db_passphrase"))
        assertNull(publishedDatabase())
        assertFilesEqual(before)

        check(preferences.putSealedDurably("db_passphrase", original))
        assertEquals(listOf("history survives key failures"), texts(MeshCoreDatabase.openEncrypted(context)))
    }

    @Test fun legacyRoomDatabaseIncludingWalOnlyRowsConvertsAndReopensEncrypted() = runBlocking {
        // Seed the exact upstream v20 DDL and identity, independent of the Room
        // compiler under test. Keep its path separate so closing this template
        // cannot checkpoint the copied target WAL.
        val template = createBaselineV20Database()
        android.database.sqlite.SQLiteDatabase.openDatabase(
            template.path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE or
                android.database.sqlite.SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
        ).use { live ->
            live.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { result ->
                assertTrue(result.moveToFirst())
                assertEquals(0, result.getInt(0))
            }
            live.execSQL(
                "INSERT INTO messages (selfKey,kind,peerKey,text,timestamp,receivedAt,outgoing,status,txtType,attempts,copies) " +
                    "VALUES ('self','dm','peer','WAL-only history',2,2,0,2,0,0,1)",
            )
            assertTrue(File(template.path + "-wal").length() > 0)
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                val from = File(template.path + suffix)
                if (from.exists()) from.copyTo(File(context.getDatabasePath("meshcore.db").path + suffix))
            }
        }
        val target = context.getDatabasePath("meshcore.db")
        assertTrue(DatabaseKey.isPlaintextDatabase(target))
        assertTrue(File(target.path + "-wal").length() > 0)
        val encrypted = MeshCoreDatabase.openEncrypted(context)
        assertEquals(listOf("main-file history", "WAL-only history"), texts(encrypted))
        assertCompatibleIdentity(encrypted)
        closePublishedDatabase()
        assertFalse(DatabaseKey.isPlaintextDatabase(target))
        val transaction = File(target.parentFile, target.name + ".encryption-migration")
        assertTrue(File(transaction, "complete").exists())
        assertTrue(transaction.listFiles()!!.none { it.name.startsWith("original") || it.name.startsWith("snapshot") })
        val reopened = MeshCoreDatabase.openEncrypted(context)
        assertEquals(listOf("main-file history", "WAL-only history"), texts(reopened))
        assertCompatibleIdentity(reopened)
    }

    private fun createBaselineV20Database(): File {
        val baseline = InstrumentationRegistry.getInstrumentation().context.assets
            .open("legacy-room-v20.json").bufferedReader().use { JSONObject(it.readText()) }
            .getJSONObject("database")
        assertEquals(20, baseline.getInt("version"))
        assertEquals(BASELINE_V20_IDENTITY_HASH, baseline.getString("identityHash"))
        val template = context.getDatabasePath("template.db")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(template, null).use { database ->
            database.beginTransaction()
            try {
                val entities = baseline.getJSONArray("entities")
                for (index in 0 until entities.length()) {
                    val entity = entities.getJSONObject(index)
                    val tableName = entity.getString("tableName")
                    database.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", tableName))
                    val indices = entity.getJSONArray("indices")
                    for (entry in 0 until indices.length()) {
                        database.execSQL(indices.getJSONObject(entry).getString("createSql")
                            .replace("\${TABLE_NAME}", tableName))
                    }
                }
                val setup = baseline.getJSONArray("setupQueries")
                for (index in 0 until setup.length()) database.execSQL(setup.getString(index))
                database.version = baseline.getInt("version")
                database.execSQL(
                    "INSERT INTO messages (selfKey,kind,peerKey,text,timestamp,receivedAt,outgoing,status,txtType,attempts,copies) " +
                        "VALUES ('self','dm','peer','main-file history',1,1,0,2,0,0,1)",
                )
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            database.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(BASELINE_V20_IDENTITY_HASH, it.getString(0))
            }
        }
        return template
    }

    private fun assertCompatibleIdentity(database: MeshCoreDatabase) {
        // Room may retain an accepted legacy identity or write the current one.
        // The baseline fixture always starts with the upstream identity above.
        val reference = Room.inMemoryDatabaseBuilder(context, MeshCoreDatabase::class.java).build()
        val current = try { identityHash(reference) } finally { reference.close() }
        assertTrue("Legacy v20 identity must remain accepted after conversion",
            identityHash(database) in setOf(BASELINE_V20_IDENTITY_HASH, current))
    }

    private fun identityHash(database: MeshCoreDatabase): String = database.openHelper.writableDatabase
        .query("SELECT identity_hash FROM room_master_table WHERE id=42").use { cursor ->
            check(cursor.moveToFirst())
            cursor.getString(0)
        }

    @Test fun corruptEncryptedFileIsPreservedByCipherCorruptionHandler() {
        MeshCoreDatabase.openEncrypted(context)
        closePublishedDatabase()
        val path = context.getDatabasePath("meshcore.db")
        path.writeBytes(ByteArray(4096) { 7 })
        val before = databaseFiles()
        expectUnavailable { MeshCoreDatabase.openEncrypted(context) }
        assertNull(publishedDatabase())
        assertFilesEqual(before)
    }

    private fun message(text: String, at: Long) = MessageEntity(
        selfKey = "self", kind = "dm", peerKey = "peer", senderName = null,
        text = text, timestamp = at, receivedAt = at, outgoing = false,
        status = MessageStatus.Delivered.ordinal, ackHash = null, contentKey = null, snr = null,
    )

    private fun texts(database: MeshCoreDatabase): List<String> =
        database.openHelper.writableDatabase.query("SELECT text FROM messages ORDER BY receivedAt").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private fun databaseFiles(): Map<String, ByteArray> = context.root.listFiles()!!.filter {
        it.isFile && it.name.startsWith("meshcore.db")
    }.associate { it.name to it.readBytes() }

    private fun assertFilesEqual(before: Map<String, ByteArray>) {
        val after = databaseFiles()
        assertEquals(before.keys, after.keys)
        before.forEach { (name, bytes) -> assertArrayEquals(name, bytes, after[name]) }
    }

    private fun expectUnavailable(block: () -> Unit) {
        try { block(); fail("storage should be unavailable") } catch (expected: StorageUnavailableException) {
            assertNotNull(expected.message)
        }
    }

    private fun publishedDatabase(): MeshCoreDatabase? = instanceField.get(null) as MeshCoreDatabase?
    private fun closePublishedDatabase() {
        publishedDatabase()?.close()
        instanceField.set(null, null)
    }

    private val instanceField = MeshCoreDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }

    private class IsolatedContext(base: Context, val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences(root.name + "-" + name, mode)
    }

    private companion object {
        const val BASELINE_V20_IDENTITY_HASH = "f28417d4807147de131a206e6c4dfea1"
    }
}
