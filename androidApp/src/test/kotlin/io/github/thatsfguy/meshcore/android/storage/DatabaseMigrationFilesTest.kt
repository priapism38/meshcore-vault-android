package io.github.thatsfguy.meshcore.android.storage

import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** File-system crash points run without a SQLCipher JNI or an Android Keystore. */
class DatabaseMigrationFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    private val encryptedBytes = ByteArray(128) { (it + 21).toByte() }
    private val plaintextBytes = "SQLite format 3\u0000original history".encodeToByteArray()

    private fun database(): File = File(temporary.newFolder(), "meshcore.db").apply { writeBytes(plaintextBytes) }
    private fun state(db: File): File = File(db.parentFile, db.name + ".encryption-migration")
    private fun files(db: File, sync: (File) -> Unit = {}): DatabaseMigrationFiles = DatabaseMigrationFiles(db, sync)
    private fun export(source: File, target: File) {
        assertContentEquals(plaintextBytes, source.readBytes())
        target.writeBytes(encryptedBytes)
    }
    private fun verify(target: File) = assertContentEquals(encryptedBytes, target.readBytes())

    @Test fun `fresh directory has no migration and may create its first key`() {
        val db = File(temporary.newFolder(), "new-databases/meshcore.db")
        val fresh = files(db)
        fresh.checkForHistoricalFiles()
        assertTrue(fresh.mayCreateKey())
        fresh.prepare({ _, _ -> error("no plaintext export") }, ::verify)
        fresh.finishAfterVerifiedOpen()
        assertFalse(state(db).exists())
        assertFalse(db.exists()) // Room owns creating the encrypted database.
    }

    @Test fun `cutover includes every sidecar and retains originals until verified open`() {
        val db = database()
        val sidecars = listOf("-wal", "-shm", "-journal")
        sidecars.forEach { File(db.path + it).writeText("history in $it") }
        val migration = files(db)
        assertTrue(migration.mayCreateKey())
        migration.prepare({ snapshot, target ->
            sidecars.forEach {
                assertEquals("history in $it", File(snapshot.path + it).readText())
                assertEquals("history in $it", File(db.path + it).readText())
            }
            export(snapshot, target)
        }, ::verify)
        verify(db)
        sidecars.forEach {
            assertFalse(File(db.path + it).exists())
            assertEquals("history in $it", File(state(db), "original$it").readText())
        }
        assertContentEquals(plaintextBytes, File(state(db), "original").readBytes())
        migration.finishAfterVerifiedOpen()
        assertFalse(File(state(db), "original").exists())
        assertFalse(File(state(db), "snapshot").exists())
        assertTrue(File(state(db), "complete").exists())
        files(db).prepare({ _, _ -> error("second export") }, ::verify)
        verify(db)
    }

    @Test fun `crash after any original sidecar rename is resumable`() {
        val db = database()
        File(db.path + "-wal").writeText("WAL-only history")
        var crashed = false
        assertFailsWith<SimulatedCrash> {
            files(db) {
                if (!crashed && File(state(db), "original-wal").exists() && db.exists()) {
                    crashed = true
                    throw SimulatedCrash()
                }
            }.prepare(::export, ::verify)
        }
        assertTrue(crashed)
        assertContentEquals(plaintextBytes, db.readBytes())
        assertEquals("WAL-only history", File(state(db), "original-wal").readText())
        files(db).prepare({ _, _ -> error("re-export") }, ::verify)
        verify(db)
        files(db).finishAfterVerifiedOpen()
    }

    @Test fun `crash after retiring main database never creates an empty replacement`() {
        val db = database()
        assertFailsWith<SimulatedCrash> {
            files(db) {
                if (File(state(db), "original").exists() && !db.exists()) throw SimulatedCrash()
            }.prepare(::export, ::verify)
        }
        assertFalse(db.exists())
        val retry = files(db)
        retry.checkForHistoricalFiles()
        assertFalse(retry.mayCreateKey())
        retry.prepare({ _, _ -> error("re-export") }, ::verify)
        verify(db)
    }

    @Test fun `crash after encrypted rename but before promoted record resumes safely`() {
        val db = database()
        assertFailsWith<SimulatedCrash> {
            files(db) {
                if (db.exists() && !DatabaseKey.isPlaintextDatabase(db) && !File(state(db), "promoted").exists()) {
                    throw SimulatedCrash()
                }
            }.prepare(::export, ::verify)
        }
        verify(db)
        files(db).prepare({ _, _ -> error("re-export") }, ::verify)
        assertTrue(File(state(db), "promoted").exists())
        files(db).finishAfterVerifiedOpen()
    }

    @Test fun `cleanup interrupted after verified open can resume with missing redundant files`() {
        val db = database()
        files(db).prepare(::export, ::verify)
        var crashed = false
        assertFailsWith<SimulatedCrash> {
            files(db) {
                if (!crashed && File(state(db), "committed").exists() && !File(state(db), "snapshot").exists()) {
                    crashed = true
                    throw SimulatedCrash()
                }
            }.finishAfterVerifiedOpen()
        }
        assertTrue(crashed)
        val retry = files(db)
        retry.prepare({ _, _ -> error("re-export") }, ::verify)
        retry.finishAfterVerifiedOpen()
        verify(db)
        assertTrue(File(state(db), "complete").exists())
    }

    @Test fun `unknown historical databases and orphan sidecars fail without modification`() {
        for (name in listOf("meshcore.db.encrypting", "meshcore.db.plaintext-backup", "meshcore-nokey.db", "meshcore-nokey.db-wal", "meshcore.db-mj123")) {
            val db = database()
            val historical = File(db.parentFile, name).apply { writeText("unique historical rows") }
            assertFailsWith<IllegalStateException> { files(db).checkForHistoricalFiles() }
            assertEquals("unique historical rows", historical.readText())
            assertContentEquals(plaintextBytes, db.readBytes())
            assertFalse(state(db).exists())
        }
        val absent = File(temporary.newFolder(), "meshcore.db")
        File(absent.path + "-wal").writeText("orphan history")
        assertFailsWith<IllegalStateException> { files(absent).checkForHistoricalFiles() }
        assertFalse(absent.exists())
    }

    @Test fun `failed export preserves source set and safely regenerates redundant work on retry`() {
        val db = database()
        File(db.path + "-wal").writeText("WAL history")
        assertFailsWith<SimulatedCrash> {
            files(db).prepare({ _, target -> target.writeText("partial encrypted copy"); throw SimulatedCrash() }, ::verify)
        }
        assertContentEquals(plaintextBytes, db.readBytes())
        assertEquals("WAL history", File(db.path + "-wal").readText())
        assertEquals("partial encrypted copy", File(state(db), "encrypted").readText())
        val retry = files(db)
        retry.checkForHistoricalFiles()
        retry.prepare(::export, ::verify)
        verify(db)
    }

    @Test fun `source changed during export is never overwritten`() {
        val db = database()
        assertFailsWith<IllegalStateException> {
            files(db).prepare({ source, target ->
                export(source, target)
                db.appendText("new unique rows")
            }, ::verify)
        }
        assertTrue(db.readText().endsWith("new unique rows"))
        assertTrue(File(state(db), "encrypted").exists())
        assertFalse(File(state(db), "original").exists())
        assertFailsWith<IllegalStateException> { files(db).checkForHistoricalFiles() }
    }

    @Test fun `crash between directory creation and source record can retry`() {
        for (partialMetadata in listOf(false, true)) {
            val db = database()
            check(state(db).mkdir())
            if (partialMetadata) File(state(db), "source.tmp").writeText("partial hash metadata")
            files(db).prepare(::export, ::verify)
            verify(db)
        }
    }

    @Test fun `partial prepared and promoted metadata cannot authorize destructive changes`() {
        val db = database()
        assertFailsWith<SimulatedCrash> {
            files(db).prepare({ _, _ -> throw SimulatedCrash() }, ::verify)
        }
        File(state(db), "prepared.tmp").writeText("partial manifest")
        File(state(db), "promoted.tmp").writeText("partial state")
        files(db).prepare(::export, ::verify)
        verify(db)
        assertFalse(File(state(db), "prepared.tmp").exists())
        assertFalse(File(state(db), "promoted.tmp").exists())
    }

    @Test fun `work files without a published source record remain untouched`() {
        val db = database()
        check(state(db).mkdir())
        File(state(db), "snapshot").writeText("unproven historical rows")
        assertFailsWith<IllegalStateException> { files(db).checkForHistoricalFiles() }
        assertContentEquals(plaintextBytes, db.readBytes())
        assertEquals("unproven historical rows", File(state(db), "snapshot").readText())
    }

    @Test fun `crash after source manifest publishes can regenerate snapshot`() {
        val db = database()
        assertFailsWith<SimulatedCrash> {
            files(db) {
                if (File(state(db), "source").exists() && !File(state(db), "snapshot").exists()) {
                    throw SimulatedCrash()
                }
            }.prepare(::export, ::verify)
        }
        files(db).prepare(::export, ::verify)
        verify(db)
    }

    @Test fun `missing encrypted database after committed migration cannot become fresh storage`() {
        val db = database()
        files(db).prepare(::export, ::verify)
        files(db).finishAfterVerifiedOpen()
        assertTrue(db.delete())
        assertFailsWith<IllegalStateException> { files(db).prepare(::export, ::verify) }
    }

    @Test fun `unknown transaction file prevents cleanup`() {
        val db = database()
        files(db).prepare(::export, ::verify)
        File(state(db), "unexpected-history").writeText("unmerged data")
        assertFailsWith<IllegalStateException> { files(db).finishAfterVerifiedOpen() }
        assertContentEquals(plaintextBytes, File(state(db), "original").readBytes())
        assertEquals("unmerged data", File(state(db), "unexpected-history").readText())
    }

    @Test fun `unrecorded original sidecar is never treated as redundant history`() {
        val db = database()
        files(db).prepare(::export, ::verify)
        File(state(db), "original-wal").writeText("unrecorded historical rows")
        assertFailsWith<IllegalStateException> { files(db).finishAfterVerifiedOpen() }
        assertEquals("unrecorded historical rows", File(state(db), "original-wal").readText())
    }

    private class SimulatedCrash : RuntimeException()
}
