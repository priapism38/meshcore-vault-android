package io.github.thatsfguy.meshcore.android.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

@Database(
    entities = [
        MessageEntity::class, ContactEntity::class, ChannelEntity::class,
        PathHistoryEntity::class, DiscoveredEntity::class, NeighbourEntity::class,
    ],
    version = 20,
    exportSchema = true,
)
abstract class MeshCoreDatabase : RoomDatabase() {
    abstract fun messages(): MessageDao
    abstract fun contacts(): ContactDao
    abstract fun channels(): ChannelDao
    abstract fun paths(): PathHistoryDao
    abstract fun discovered(): DiscoveredDao
    abstract fun neighbours(): NeighbourDao

    private var cipherPassword: ByteArray? = null

    override fun close() {
        try {
            super.close()
        } finally {
            cipherPassword?.fill(0)
            cipherPassword = null
        }
    }

    companion object {
        private const val DB_NAME = "meshcore.db"

        /** v2 adds path_history — message/contact data is preserved. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `path_history` (" +
                        "`selfKey` TEXT NOT NULL, `contactKey` TEXT NOT NULL, " +
                        "`pathHex` TEXT NOT NULL, `hops` INTEGER NOT NULL, " +
                        "`successes` INTEGER NOT NULL, `failures` INTEGER NOT NULL, " +
                        "`lastWorkedAt` INTEGER NOT NULL, `lastUsedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`selfKey`, `contactKey`, `pathHex`))",
                )
            }
        }

        /** v3 adds messages.attempts (retry counter). */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `attempts` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v4 adds the discovery inbox. */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `discovered` (" +
                        "`selfKey` TEXT NOT NULL, `keyHex` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                        "`type` INTEGER NOT NULL, `latitude` REAL, `longitude` REAL, " +
                        "`firstHeardAt` INTEGER NOT NULL, `lastHeardAt` INTEGER NOT NULL, " +
                        "`snr` REAL NOT NULL, `rssi` INTEGER NOT NULL, `advertHex` TEXT NOT NULL, " +
                        "PRIMARY KEY(`selfKey`, `keyHex`))",
                )
            }
        }

        /**
         * v5 adds messages.reactionsJson. ALTER TABLE ADD COLUMN only —
         * no table rewrite, so existing message rows are untouched.
         */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `reactionsJson` TEXT")
            }
        }

        /** v6 adds messages.hops. ADD COLUMN only. */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `hops` INTEGER")
            }
        }

        /**
         * v7 adds path_history.hashWidth. ADD COLUMN only, defaulting to
         * 0 = "unknown": existing rows were written with a hop count
         * that was really a byte count, and the width they were recorded
         * at is not recoverable from the stored hex. They are repaired
         * (or deleted) at runtime once the radio reports its width —
         * doing it here would mean guessing 1, which is exactly the
         * assumption that produced the wrong counts.
         */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `path_history` ADD COLUMN `hashWidth` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v8 adds messages.arrivalPathHex / arrivalHashWidth — the route
         * a message came in on. ADD COLUMN only; existing rows keep NULL,
         * which reads as "not known" rather than "direct".
         */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `arrivalPathHex` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `arrivalHashWidth` INTEGER")
            }
        }

        /**
         * v9 adds messages.repeatHopsHex / repeatHashWidth — which nodes
         * were heard re-broadcasting a message WE sent. Separate from
         * arrivalPath* on purpose: that column means "the route this
         * reached me by" and an outgoing row has no such thing. They were
         * briefly the same column, and one field meaning two opposite
         * directions is how a screen ends up confidently wrong.
         */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `repeatHopsHex` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `repeatHashWidth` INTEGER")
            }
        }

        /**
         * A node's BLE address, learned when it entered update mode.
         *
         * Without it a node that goes into update mode and stays there
         * is unreachable by both routes at once: off the mesh, and with
         * an address the app never recorded.
         */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `otaAddress` TEXT")
                db.execSQL(
                    "ALTER TABLE `contacts` ADD COLUMN `otaAnnouncedAt` INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * What a node said it was, kept for when it can no longer say.
         */
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `boardName` TEXT")
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `firmwareVersion` TEXT")
            }
        }

        /**
         * Update mode as its own column.
         *
         * It used to be read off `otaAddress` being non-null, which
         * conflated a durable property of the hardware with something
         * the node is doing this afternoon. Existing rows start at 0 —
         * not in update mode — which is the right default: a node that
         * really is waiting will be re-flagged the moment it answers,
         * and the alternative would resurrect the stale claim this
         * column exists to end.
         */
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `contacts` ADD COLUMN `updateModeSince` " +
                        "INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * The watermark that turns a persisted `start ota` reply back
         * into an event.
         *
         * Separate from v12 because v12 had already been applied when
         * this was found. Adding a column to a version that has shipped
         * — even only to one phone — changes its identity hash, and Room
         * then refuses to open a database it has no migration for. A new
         * version costs nothing and is the only safe way.
         */
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `contacts` ADD COLUMN `otaReplyHandledAt` " +
                        "INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * Declare everything already in the console log accounted for.
         *
         * v13 gave the `start ota` reply a watermark, but left it at 0 on
         * existing rows — so the first time a node's firmware panel was
         * opened after upgrading, a reply from days ago was consumed as
         * though it had just arrived and the node was announced as being
         * in update mode. Seen on 13 Mile immediately after the upgrade:
         * "Recorded just now", from a reply that was nothing of the kind.
         *
         * Stamping the watermark to the upgrade moment says the only
         * true thing available — this app has seen all of that history
         * already — and any flag set by it goes with it. A node that
         * really is waiting re-announces itself the moment it answers
         * again, which is the same rule every other transition follows.
         */
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE `contacts` SET `otaReplyHandledAt` = " +
                        "CAST(strftime('%s','now') AS INTEGER) * 1000, " +
                        "`updateModeSince` = 0",
                )
            }
        }

        /**
         * Clear board names that are firmware versions.
         *
         * The Firmware panel asked a node `board` and `ver` as two
         * separate coroutines, so their console rows could be written in
         * the opposite order to the sends — and since a CLI reply is
         * matched to its command by position, each answer was filed
         * under the other one. The version was then stored here as the
         * node's board, which is what the firmware picker narrows on and
         * what the bootloader scan matches names against.
         *
         * The sends are sequential now and `NodeIdentityReplies` refuses
         * an answer of the wrong shape, so nothing new is written. This
         * clears what already was: null means "ask again", which is the
         * correct state, and no real `getManufacturerName()` looks like
         * a version.
         */
        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE `contacts` SET `boardName` = NULL WHERE `boardName` LIKE " +
                        "'%(Build:%' OR `boardName` GLOB 'v[0-9]*' OR `boardName` GLOB '[0-9]*.[0-9]*'",
                )
            }
        }

        /**
         * Clear board names that are a node's `start ota` reply.
         *
         * The same defect as v15, with a different intruder: an
         * unanswered `board` leaves the reply queue holding an
         * expectation, and `OK - mac: …` satisfied it. On a live
         * repeater this was stored and shown as the board — and it is
         * what the build picker narrows on, so it offered all
         * thirty-one boards in the release instead of the one.
         *
         * `NodeIdentityReplies` now refuses an answer of that shape, so
         * nothing new is written; this clears what already was. Null
         * means "ask again", which is correct and cheap.
         */
        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE `contacts` SET `boardName` = NULL WHERE `boardName` LIKE '%mac:%' " +
                        "OR `boardName` LIKE 'OK%'",
                )
            }
        }

        /**
         * v17 adds the neighbour store: a repeater's one-hop table, kept
         * with the local clock reading that produced it.
         *
         * CREATE TABLE only — nothing existing is touched. There is no
         * back-fill to do and none that would be honest: `heard_seconds_ago`
         * is elapsed time against the moment of collection, and rows that
         * were never collected have no such moment.
         */
        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `neighbours` (" +
                        "`selfKey` TEXT NOT NULL, `repeaterKey` TEXT NOT NULL, " +
                        "`keyPrefixHex` TEXT NOT NULL, `snr` REAL NOT NULL, " +
                        "`heardSecondsAgo` INTEGER NOT NULL, `collectedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`selfKey`, `repeaterKey`, `keyPrefixHex`))",
                )
            }
        }

        /**
         * v18 adds `messages.copies` — how many times one message was
         * delivered to us.
         *
         * Defaults to 1, which is the truth for every existing row in
         * the only sense available: each is one delivery that was
         * written down. The retries that preceded this migration were
         * written down as separate rows and stay that way; back-filling
         * a count onto them would mean guessing which of them were the
         * same message, which is exactly the judgement the dedup key
         * now makes at arrival time and cannot make in hindsight.
         */
        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `messages` ADD COLUMN `copies` INTEGER NOT NULL DEFAULT 1",
                )
            }
        }

        /**
         * The fewest hops a heard node's advert has arrived with. Zero is
         * "heard direct" — a node within this radio's own range — one of
         * the two signals for which repeaters are worth adding.
         * Nullable: rows from before this was recorded never had it.
         */
        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `discovered` ADD COLUMN `minHops` INTEGER")
            }
        }

        /**
         * The signal of a heard node's latest direct copy. `snr` is the
         * latest copy of any kind, which after a relay measures the last
         * repeater rather than the node, so it cannot stand beside "direct".
         */
        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `discovered` ADD COLUMN `directSnr` REAL")
            }
        }

        /** The session owner serializes opens and owns the returned Room instance. */
        internal fun openEncrypted(context: Context): MeshCoreDatabase {
            var candidate: MeshCoreDatabase? = null
            var keyText: ByteArray? = null
            try {
                System.loadLibrary("sqlcipher")
                val databaseFile = context.getDatabasePath(DB_NAME)
                val files = DatabaseMigrationFiles(databaseFile)
                files.checkForHistoricalFiles()
                val prefs = Preferences(context)
                files.prepareInitialCreationIntent(DatabaseKey.hasWrapper(prefs))
                val key = kotlinx.coroutines.runBlocking {
                    DatabaseKey.prepare(prefs, files.mayCreateKey())
                }
                val password = try { passphraseText(key.passphrase) } finally { key.passphrase.fill(0) }
                keyText = password
                files.prepare(
                    exportAndVerify = { source, target -> migratePlaintextToEncrypted(source, target, password) },
                    verifyEncrypted = { file -> verifyEncrypted(file, password) },
                )
                files.prepareInitialCreation(
                    createAndVerify = { file ->
                        buildVerifiedRoom(context, file.absolutePath, password).close()
                        // A read-only verification of a WAL-mode file can create a
                        // new WAL index. Promote one self-contained file instead.
                        SQLiteDatabase.openDatabase(file.path, password, null, SQLiteDatabase.OPEN_READWRITE,
                            preserveDatabaseOnCorruption, null).use { db ->
                            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { mode ->
                                check(mode.moveToFirst() && mode.getString(0).equals("delete", ignoreCase = true))
                            }
                        }
                    },
                    verifyEncrypted = { file -> verifyEncrypted(file, password) },
                )
                check(databaseFile.isFile) { "Expected the prepared database" }
                verifyBeforeWritableOpen(context, databaseFile, password)
                candidate = buildVerifiedRoom(context, DB_NAME, password)
                key.commitVerifiedOpen()
                files.finishAfterVerifiedOpen()
                DatabaseKey.markEncrypted()
                return candidate
            } catch (failure: Throwable) {
                runCatching { candidate?.close() }
                val unavailable = classifyOpenFailure(failure)
                DatabaseKey.markUnavailable(unavailable.reason.safeMessage)
                throw unavailable
            } finally {
                keyText?.fill(0)
            }
        }

        internal fun closeEncrypted(database: MeshCoreDatabase) = database.close()

        /** SQLite can unlink WAL/SHM on a failed native open, even with a preserving error handler. */
        private fun verifyBeforeWritableOpen(context: Context, database: File, password: ByteArray) {
            val suffixes = listOf("", "-wal", "-shm", "-journal")
            val source = suffixes.map { File(database.path + it) }.filter { it.exists() }
            // All writers are stopped while the session owner opens storage. A cache
            // copy lets SQLite recover a hot journal or checkpoint without touching history.
            val scratch = File(context.cacheDir, "meshcore-encrypted-open-check")
            if (!scratch.isDirectory) check(scratch.mkdir())
            val copy = File(scratch, "candidate.db")
            val owned = suffixes.map { File(copy.path + it) }
            fun clearCopy() {
                check(requireNotNull(scratch.listFiles()).all { it in owned && it.isFile })
                owned.filter(File::exists).forEach { check(it.delete()) }
            }
            clearCopy()
            var primaryFailure: Throwable? = null
            try {
                source.forEach { it.copyTo(File(copy.path + it.name.removePrefix(database.name))) }
                SQLiteDatabase.openDatabase(copy.path, password, null, SQLiteDatabase.OPEN_READWRITE,
                    preserveDatabaseOnCorruption, null).use { verifyIntegrity(it, encrypted = true) }
                // Room can change journal mode before rejecting a schema or migration.
                try {
                    buildVerifiedRoom(context, copy.absolutePath, password).close()
                } catch (failure: IllegalStateException) {
                    if (failure is StorageUnavailableException) throw failure
                    throw StorageUnavailableException(StorageFailureReason.DATABASE_REJECTED, failure)
                }
            } catch (failure: Throwable) {
                primaryFailure = failure
                throw failure
            } finally {
                try { clearCopy() } catch (cleanup: Exception) {
                    primaryFailure?.addSuppressed(cleanup) ?: throw cleanup
                }
            }
        }

        internal fun classifyOpenFailure(failure: Throwable): StorageUnavailableException {
            if (failure is StorageUnavailableException) return failure
            val reason = when (failure) {
                is LinkageError -> StorageFailureReason.NATIVE_LIBRARY_UNAVAILABLE
                is android.database.sqlite.SQLiteDatabaseCorruptException -> StorageFailureReason.DATABASE_REJECTED
                is android.database.sqlite.SQLiteException ->
                    if (failure.message.orEmpty().contains("not a database", ignoreCase = true))
                        StorageFailureReason.DATABASE_REJECTED else StorageFailureReason.UNKNOWN
                is Exception -> StorageFailureReason.UNKNOWN
                else -> throw failure
            }
            return StorageUnavailableException(reason, failure)
        }

        private fun buildVerifiedRoom(context: Context, name: String, password: ByteArray): MeshCoreDatabase {
            val helperPassword = password.copyOf()
            var database: MeshCoreDatabase? = null
            try {
                database = Room.databaseBuilder(context, MeshCoreDatabase::class.java, name)
                    .addMigrations(
                        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4,
                        MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8,
                        MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14,
                        MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17,
                        MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20,
                    )
                    .openHelperFactory(PreservingCipherOpenHelperFactory(helperPassword))
                    .build()
                database.cipherPassword = helperPassword
                val opened = database.openHelper.writableDatabase
                opened.query("PRAGMA quick_check").use(::requireQuickCheck)
                return database
            } catch (t: Throwable) {
                runCatching { database?.close() }
                helperPassword.fill(0)
                throw t
            }
        }

        /** Hex TEXT preserves compatibility with the passphrases used by earlier builds. */
        private fun passphraseText(passphrase: ByteArray): ByteArray {
            val digits = "0123456789abcdef"
            return ByteArray(passphrase.size * 2) { index ->
                val b = passphrase[index / 2].toInt()
                digits[if (index % 2 == 0) (b ushr 4) and 15 else b and 15].code.toByte()
            }
        }

        /** Only the work snapshot is opened for writes; original WAL/journal files stay intact. */
        private fun migratePlaintextToEncrypted(source: File, target: File, keyText: ByteArray) {
            val expected: Map<String, Long>
            val version: Int
            SQLiteDatabase.openDatabase(
                source.absolutePath, byteArrayOf(), null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
                preserveDatabaseOnCorruption, null,
            ).use { plain ->
                verifyIntegrity(plain, encrypted = false)
                version = plain.version
                expected = tableCounts(plain)
                plain.execSQL("ATTACH DATABASE ? AS encrypted KEY ?", arrayOf(target.absolutePath, keyText))
                try {
                    plain.rawQuery("SELECT sqlcipher_export('encrypted')", null).use { check(it.moveToFirst()) }
                    // sqlcipher_export intentionally does not copy user_version.
                    plain.execSQL("PRAGMA encrypted.user_version = $version")
                } finally {
                    plain.execSQL("DETACH DATABASE encrypted")
                }
            }
            SQLiteDatabase.openDatabase(
                target.absolutePath, keyText, null, SQLiteDatabase.OPEN_READONLY, preserveDatabaseOnCorruption, null,
            ).use { encrypted ->
                verifyIntegrity(encrypted, encrypted = true)
                check(encrypted.version == version && tableCounts(encrypted) == expected) {
                    "Encrypted export does not match the complete source history"
                }
            }
        }

        private fun verifyEncrypted(file: File, keyText: ByteArray) {
            SQLiteDatabase.openDatabase(
                file.absolutePath, keyText, null, SQLiteDatabase.OPEN_READONLY, preserveDatabaseOnCorruption, null,
            ).use { verifyIntegrity(it, encrypted = true) }
        }

        private fun verifyIntegrity(database: SQLiteDatabase, encrypted: Boolean) {
            database.rawQuery("PRAGMA quick_check", null).use(::requireQuickCheck)
            if (encrypted) database.rawQuery("PRAGMA cipher_integrity_check", null).use { cursor ->
                if (cursor.moveToFirst()) throw StorageUnavailableException(StorageFailureReason.DATABASE_REJECTED,
                    IllegalStateException("SQLCipher integrity check returned errors"))
            }
        }

        internal fun requireQuickCheck(cursor: android.database.Cursor) {
            if (!cursor.moveToFirst() || cursor.getString(0) != "ok" || cursor.moveToNext()) {
                throw StorageUnavailableException(StorageFailureReason.DATABASE_REJECTED,
                    IllegalStateException("SQLite integrity check returned an invalid result"))
            }
        }

        private fun tableCounts(database: SQLiteDatabase): Map<String, Long> {
            val tables = database.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name", null,
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
            return tables.associateWith { name ->
                val quoted = name.replace("\"", "\"\"")
                database.rawQuery("SELECT COUNT(*) FROM \"$quoted\"", null).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getLong(0)
                }
            }
        }
    }
}
