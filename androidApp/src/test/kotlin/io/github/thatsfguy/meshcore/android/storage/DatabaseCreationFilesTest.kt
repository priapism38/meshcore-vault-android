package io.github.thatsfguy.meshcore.android.storage

import java.io.File
import java.io.IOException
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseCreationFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val encrypted = ByteArray(128) { (it + 21).toByte() }
    private fun database() = File(temporary.newFolder(), "meshcore.db")
    private fun state(db: File) = File(db.parentFile, db.name + ".initial-creation")
    private fun files(db: File, sync: (File) -> Unit = {}) = DatabaseMigrationFiles(db, sync)
    private fun create(target: File) { target.writeBytes(encrypted) }
    private fun verify(target: File) { assertContentEquals(encrypted, target.readBytes()) }
    private fun intent(db: File) = files(db).prepareInitialCreationIntent(hasExistingWrapper = false)

    @Test fun `fresh creation promotes a verified private candidate and retains a durable receipt`() {
        val db = database()
        intent(db)
        files(db).prepareInitialCreation({ target ->
            assertFalse(db.exists())
            assertTrue(File(state(db), "intent").exists())
            assertEquals(state(db), target.parentFile)
            create(target)
        }, ::verify)
        verify(db)
        assertTrue(File(state(db), "complete").isFile)
        assertFalse(File(state(db), "intent").exists())
        assertFalse(files(db).mayCreateKey())
    }

    @Test fun `interruption before creation after zero length and after first write can retry`() {
        for (partial in listOf<ByteArray?>(null, byteArrayOf(), byteArrayOf(1, 2, 3))) {
            val db = database()
            intent(db)
            assertFailsWith<IOException> {
                files(db).prepareInitialCreation({ candidate ->
                    partial?.let(candidate::writeBytes)
                    throw IOException("No space left")
                }, ::verify)
            }
            assertFalse(db.exists())
            files(db).prepareInitialCreationIntent(hasExistingWrapper = true)
            files(db).prepareInitialCreation(::create, ::verify)
            verify(db)
        }
    }

    @Test fun `interruption before intent publication permits retry without creating a database`() {
        val db = database()
        assertFailsWith<SimulatedCrash> {
            files(db) { if (state(db).exists() && !File(state(db), "intent").exists()) throw SimulatedCrash() }
                .prepareInitialCreationIntent(hasExistingWrapper = false)
        }
        assertFalse(db.exists())
        intent(db)
        files(db).prepareInitialCreation(::create, ::verify)
        verify(db)
    }

    @Test fun `partial intent metadata without any database can be replaced`() {
        val db = database()
        assertTrue(state(db).mkdir())
        File(state(db), "intent.tmp").writeText("torn metadata")
        intent(db)
        files(db).prepareInitialCreation(::create, ::verify)
        verify(db)
    }

    @Test fun `interrupted marker publication and cleanup resume without replacing the promoted database`() {
        for (stage in listOf("intent", "prepared", "promoted", "complete", "cleanup")) {
            val db = database()
            var interrupted = false
            val transaction = files(db) {
                val reached = when (stage) {
                    "intent" -> File(state(db), "intent").exists() && !File(state(db), "candidate").exists()
                    "prepared" -> File(state(db), "prepared").exists() && !db.exists()
                    "promoted" -> db.exists() && !File(state(db), "complete").exists()
                    "complete" -> File(state(db), "complete").exists() && File(state(db), "intent").exists()
                    else -> File(state(db), "complete").exists() && !File(state(db), "intent").exists()
                }
                if (!interrupted && reached) { interrupted = true; throw SimulatedCrash() }
            }
            assertFailsWith<SimulatedCrash> {
                transaction.prepareInitialCreationIntent(hasExistingWrapper = false)
                transaction.prepareInitialCreation(::create, ::verify)
            }
            assertTrue(interrupted)
            files(db).prepareInitialCreationIntent(hasExistingWrapper = true)
            files(db).prepareInitialCreation(::create, ::verify)
            verify(db)
            assertTrue(File(state(db), "complete").exists())
        }
    }

    @Test fun `zero length and truncated historical databases remain byte for byte unchanged`() {
        for (bytes in listOf(byteArrayOf(), byteArrayOf(1, 2, 3))) {
            val db = database().apply { writeBytes(bytes) }
            assertFailsWith<IllegalStateException> { intent(db) }
            assertContentEquals(bytes, db.readBytes())
            assertFalse(state(db).exists())
        }
    }

    @Test fun `existing wrapper without live database or intent cannot create replacement storage`() {
        val db = database()
        assertFailsWith<IllegalStateException> { files(db).prepareInitialCreationIntent(hasExistingWrapper = true) }
        assertFalse(db.exists())
        assertFalse(state(db).exists())
    }

    @Test fun `missing previously published database is never a fresh installation`() {
        val db = database()
        intent(db)
        files(db).prepareInitialCreation(::create, ::verify)
        assertTrue(db.delete())
        assertFailsWith<IllegalStateException> { files(db).checkForHistoricalFiles() }
        assertFailsWith<IllegalStateException> { intent(db) }
        assertFalse(db.exists())
    }

    @Test fun `plaintext replacement of a completed database is rejected before creating migration files`() {
        val db = database()
        intent(db)
        files(db).prepareInitialCreation(::create, ::verify)
        val replacement = "SQLite format 3\u0000unrelated historical rows".encodeToByteArray()
        db.writeBytes(replacement)
        assertFailsWith<IllegalStateException> { files(db).prepare({ _, _ -> error("Unexpected export") }, ::verify) }
        assertContentEquals(replacement, db.readBytes())
        assertFalse(File(db.parentFile, db.name + ".encryption-migration").exists())
    }

    @Test fun `intent retry reestablishes directory durability before key persistence may proceed`() {
        val db = database()
        assertFailsWith<SimulatedCrash> {
            files(db) { if (File(state(db), "intent").exists()) throw SimulatedCrash() }
                .prepareInitialCreationIntent(hasExistingWrapper = false)
        }
        val synced = mutableListOf<File>()
        files(db) { synced += it }.prepareInitialCreationIntent(hasExistingWrapper = true)
        assertEquals(listOf(state(db), db.parentFile), synced)
        assertFalse(db.exists())
    }

    @Test fun `retry requires directory durability before candidate promotion or marker cleanup`() {
        for (marker in listOf("prepared", "complete")) {
            val db = database()
            intent(db)
            assertFailsWith<SimulatedCrash> {
                files(db) { if (File(state(db), marker).exists()) throw SimulatedCrash() }
                    .prepareInitialCreation(::create, ::verify)
            }
            val intentBytes = File(state(db), "intent").readBytes()
            val markerBytes = File(state(db), marker).readBytes()
            assertFailsWith<IOException> {
                files(db) { throw IOException("Directory sync unavailable") }
                    .prepareInitialCreation({ error("Unexpected creation") }, ::verify)
            }
            assertContentEquals(intentBytes, File(state(db), "intent").readBytes())
            assertContentEquals(markerBytes, File(state(db), marker).readBytes())
            assertEquals(marker == "complete", db.exists())
            files(db).prepareInitialCreation(::create, ::verify)
            verify(db)
        }
    }

    @Test fun `live files appearing during private creation are never removed or replaced`() {
        for (suffix in listOf("", "-wal", "-shm", "-journal", "-unknown")) {
            val db = database()
            intent(db)
            val historical = File(db.path + suffix)
            assertFailsWith<IllegalStateException> {
                files(db).prepareInitialCreation({ candidate ->
                    create(candidate)
                    historical.writeText("historical bytes")
                }, ::verify)
            }
            assertEquals("historical bytes", historical.readText())
            assertFalse(File(state(db), "complete").exists())
        }
    }

    @Test fun `unknown candidate sidecars prevent retry and remain untouched`() {
        val db = database()
        intent(db)
        val unknown = File(state(db), "candidate-unknown").apply { writeText("unknown history") }
        assertFailsWith<IllegalStateException> { files(db).prepareInitialCreation(::create, ::verify) }
        assertEquals("unknown history", unknown.readText())
        assertFalse(db.exists())
    }

    @Test fun `checkpointed candidate cannot be promoted alongside SQLite sidecars`() {
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val db = database()
            intent(db)
            assertFailsWith<IllegalStateException> {
                files(db).prepareInitialCreation({ candidate ->
                    create(candidate)
                    File(candidate.path + suffix).writeText("uncheckpointed bytes")
                }, ::verify)
            }
            assertFalse(db.exists())
            assertEquals("uncheckpointed bytes", File(state(db), "candidate$suffix").readText())
        }
    }

    @Test fun `prepared candidate with changed bytes is preserved and rejected`() {
        val db = database()
        intent(db)
        assertFailsWith<SimulatedCrash> {
            files(db) { if (File(state(db), "prepared").exists()) throw SimulatedCrash() }
                .prepareInitialCreation(::create, ::verify)
        }
        val candidate = File(state(db), "candidate").apply { appendText("changed") }
        val bytes = candidate.readBytes()
        assertFailsWith<IllegalStateException> { files(db).prepareInitialCreation(::create, ::verify) }
        assertContentEquals(bytes, candidate.readBytes())
        assertFalse(db.exists())
    }

    @Test fun `migration and historical files cannot be absorbed into initial creation`() {
        for (name in listOf("meshcore.db.encrypting", "meshcore.db.plaintext-backup", "meshcore-nokey.db", "meshcore.db-journal")) {
            val db = database()
            val historical = File(db.parentFile, name).apply { writeText("original history") }
            assertFailsWith<IllegalStateException> { intent(db) }
            assertEquals("original history", historical.readText())
            assertFalse(state(db).exists())
        }
    }

    private class SimulatedCrash : RuntimeException()
}
