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
    private var opened: MeshCoreDatabase? = null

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
        check(context.root.parentFile == context.baseContext.cacheDir)
        context.root.deleteRecursively()
    }

    @Test fun freshEncryptedOpenPersistsRowsAcrossClose() {
        val first = openDatabase()
        runBlocking { first.messages().insert(message("new encrypted history", 1)) }
        assertTrue(DatabaseKey.hasWrapper(Preferences(context)))
        closePublishedDatabase()
        assertFalse(DatabaseKey.isPlaintextDatabase(context.getDatabasePath("meshcore.db")))
        assertEquals(listOf("new encrypted history"), texts(openDatabase()))
    }

    @Test fun wrongValidKeyAndMissingWrapperPreserveHistoryAndDoNotPublishFailedOpen() = runBlocking {
        copyUncheckpointedHistory()
        val before = databaseFiles()
        assertTrue(before.getValue("meshcore.db-wal").isNotEmpty())
        val preferences = Preferences(context)
        val original = checkNotNull(preferences.getSealed(STRICT_SLOT))
        val wrong = Base64.encodeToString(KeystoreDatabaseKeyVault(context).seal(ByteArray(32)), Base64.NO_WRAP)
        check(preferences.putSealedDurably(STRICT_SLOT, wrong))
        expectUnavailable(StorageFailureReason.DATABASE_REJECTED) { openDatabase() }
        assertEquals(wrong, preferences.getSealed(STRICT_SLOT))
        assertFilesEqual(before)
        assertFalse(context.getDatabasePath("meshcore-nokey.db").exists())

        check(preferences.putSealedDurably(STRICT_SLOT, "malformed!"))
        expectUnavailable(StorageFailureReason.KEY_WRAPPER_DAMAGED) { openDatabase() }
        assertEquals("malformed!", preferences.getSealed(STRICT_SLOT))
        assertFilesEqual(before)

        check(context.getSharedPreferences("meshcore_prefs", Context.MODE_PRIVATE)
            .edit().remove("sealed_" + STRICT_SLOT).commit())
        expectUnavailable(StorageFailureReason.KEY_MISSING_OR_INVALIDATED) { openDatabase() }
        assertNull(preferences.getSealed(STRICT_SLOT))
        assertFilesEqual(before)

        check(preferences.putSealedDurably(STRICT_SLOT, original))
        assertEquals(listOf("history survives key failures"), texts(openDatabase()))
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
            val control = template.copyTo(File(context.root, "main-only.db"))
            android.database.sqlite.SQLiteDatabase.openDatabase(control.path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { isolated ->
                isolated.rawQuery("SELECT text FROM messages ORDER BY receivedAt", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("main-file history", rows.getString(0))
                    assertFalse("Second row must depend on the WAL", rows.moveToNext())
                }
            }
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                val from = File(template.path + suffix)
                if (from.exists()) from.copyTo(File(context.getDatabasePath("meshcore.db").path + suffix))
            }
        }
        val target = context.getDatabasePath("meshcore.db")
        assertTrue(DatabaseKey.isPlaintextDatabase(target))
        assertTrue(File(target.path + "-wal").length() > 0)
        val encrypted = openDatabase()
        assertEquals(listOf("main-file history", "WAL-only history"), texts(encrypted))
        assertCompatibleIdentity(encrypted)
        closePublishedDatabase()
        assertFalse(DatabaseKey.isPlaintextDatabase(target))
        val transaction = File(target.parentFile, target.name + ".encryption-migration")
        assertTrue(File(transaction, "complete").exists())
        assertTrue(transaction.listFiles()!!.none { it.name.startsWith("original") || it.name.startsWith("snapshot") })
        val reopened = openDatabase()
        assertEquals(listOf("main-file history", "WAL-only history"), texts(reopened))
        assertCompatibleIdentity(reopened)
    }

    @Test fun hotRollbackJournalRecoversCommittedHistoryBeforeExport() {
        val template = createBaselineV20Database()
        val target = context.getDatabasePath("meshcore.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(template.path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { live ->
            live.disableWriteAheadLogging()
            live.rawQuery("PRAGMA journal_mode=DELETE", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("delete", it.getString(0))
            }
            live.execSQL("PRAGMA synchronous=FULL")
            live.execSQL("PRAGMA cache_size=8")
            live.beginTransaction()
            try {
                live.execSQL("UPDATE messages SET text='uncommitted'")
                live.execSQL("CREATE TABLE spill (payload BLOB)")
                repeat(80) { live.execSQL("INSERT INTO spill VALUES(randomblob(32768))") }
                val journal = File(template.path + "-journal")
                val magic = journal.inputStream().use { java.io.DataInputStream(it).readLong() }
                assertEquals("SQLite hot journal header", 0xd9d505f920a163d7uL.toLong(), magic)
                template.copyTo(target)
                journal.copyTo(File(target.path + "-journal"))
            } finally {
                live.endTransaction()
            }
        }
        assertEquals(listOf("main-file history"), texts(openDatabase()))
        closePublishedDatabase()
        assertFalse(DatabaseKey.isPlaintextDatabase(target))
        assertEquals(listOf("main-file history"), texts(openDatabase()))
    }

    @Test fun stagedLegacyKeyIsRewrappedOnlyAfterOpeningItsHistory() = runBlocking {
        val template = createBaselineV20Database()
        val target = context.getDatabasePath("meshcore.db")
        val key = ByteArray(32) { (it + 1).toByte() }
        val textKey = key.joinToString("") { "%02x".format(it) }
        System.loadLibrary("sqlcipher")
        net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(template.path, byteArrayOf(), null,
            net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READWRITE or
                net.zetetic.database.sqlcipher.SQLiteDatabase.CREATE_IF_NECESSARY, preserveDatabaseOnCorruption, null).use { db ->
            db.execSQL("ATTACH DATABASE ? AS encrypted KEY ?", arrayOf(target.path, textKey))
            db.rawQuery("SELECT sqlcipher_export('encrypted')", null).use { check(it.moveToFirst()) }
            db.execSQL("PRAGMA encrypted.user_version=20")
            db.execSQL("DETACH DATABASE encrypted")
        }
        val prefs = Preferences(context)
        val vault = KeystoreSecretVault()
        val wrong = Base64.encodeToString(vault.seal(ByteArray(32)), Base64.NO_WRAP)
        check(prefs.putSealedDurably("db_passphrase", wrong))
        val original = databaseFiles()
        expectUnavailable(StorageFailureReason.DATABASE_REJECTED) { openDatabase() }
        assertNull(prefs.getSealed(STRICT_SLOT))
        assertEquals(wrong, prefs.getSealed("db_passphrase"))
        assertFilesEqual(original)
        val legacy = Base64.encodeToString(vault.seal(key), Base64.NO_WRAP)
        check(prefs.putSealedDurably("db_passphrase", legacy))
        assertEquals(listOf("main-file history"), texts(openDatabase()))
        assertNotNull(prefs.getSealed(STRICT_SLOT))
        assertNull(prefs.getSealed("db_passphrase"))
        closePublishedDatabase()
        assertEquals(listOf("main-file history"), texts(openDatabase()))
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
        runBlocking { copyUncheckpointedHistory() }
        val path = context.getDatabasePath("meshcore.db")
        path.writeBytes(ByteArray(4096) { 7 })
        val before = databaseFiles()
        expectUnavailable(StorageFailureReason.DATABASE_REJECTED) { openDatabase() }
        assertFilesEqual(before)
    }

    @Test fun roomSchemaRejectionPreservesMainAndLiveWal() = runBlocking {
        copyUncheckpointedHistory(incompatibleSchema = true)
        val before = databaseFiles()
        assertTrue(before.getValue("meshcore.db-wal").isNotEmpty())
        expectUnavailable(StorageFailureReason.DATABASE_REJECTED) { openDatabase() }
        assertFilesEqual(before)
    }

    private suspend fun copyUncheckpointedHistory(incompatibleSchema: Boolean = false) {
        val source = IsolatedContext(context.baseContext, File(context.root, "template-" + UUID.randomUUID()).apply { check(mkdir()) })
        val db = MeshCoreDatabase.openEncrypted(source)
        try {
            db.openHelper.writableDatabase.query("PRAGMA wal_autocheckpoint=0").use { check(it.moveToFirst()) }
            db.messages().insert(message("history survives key failures", 1))
            if (incompatibleSchema) db.openHelper.writableDatabase.execSQL(
                "UPDATE room_master_table SET identity_hash='unsupported' WHERE id=42",
            )
            val main = source.getDatabasePath("meshcore.db")
            check(File(main.path + "-wal").length() > 0)
            source.root.listFiles()!!.filter { it.name.startsWith("meshcore.db") }.forEach { file ->
                check(file.copyRecursively(File(context.root, file.name)))
            }
            val wrapper = checkNotNull(Preferences(source).getSealed(STRICT_SLOT))
            check(Preferences(context).putSealedDurably(STRICT_SLOT, wrapper))
        } finally {
            db.close()
            source.getSharedPreferences("meshcore_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }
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

    private fun databaseFiles(): Map<String, ByteArray> = context.root.walkTopDown().filter {
        it.isFile && it.relativeTo(context.root).path.startsWith("meshcore")
    }.associate { it.relativeTo(context.root).path to it.readBytes() }

    private fun assertFilesEqual(before: Map<String, ByteArray>) {
        val after = databaseFiles()
        assertEquals(before.keys, after.keys)
        before.forEach { (name, bytes) -> assertArrayEquals(name, bytes, after[name]) }
    }

    private fun expectUnavailable(reason: StorageFailureReason, block: () -> Unit) {
        try { block(); fail("storage should be unavailable") } catch (expected: StorageUnavailableException) {
            assertEquals(reason, expected.reason)
            assertNull(opened)
        }
    }

    private fun openDatabase() = MeshCoreDatabase.openEncrypted(context).also { opened = it }
    private fun closePublishedDatabase() {
        opened?.close()
        opened = null
    }

    private class IsolatedContext(base: Context, val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File =
            if (File(name).isAbsolute) File(name).also { check(it.toPath().startsWith(root.toPath())) } else File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences(root.name + "-" + name, mode)
    }

    private companion object {
        const val STRICT_SLOT = DatabaseKey.PREF_KEY
        const val BASELINE_V20_IDENTITY_HASH = "f28417d4807147de131a206e6c4dfea1"
    }
}
