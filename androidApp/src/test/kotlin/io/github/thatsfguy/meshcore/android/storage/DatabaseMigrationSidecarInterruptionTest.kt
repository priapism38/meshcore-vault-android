package io.github.thatsfguy.meshcore.android.storage

import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(Parameterized::class)
class DatabaseMigrationSidecarInterruptionTest(private val interruptedSuffix: String) {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `each original sidecar retirement resumes without losing any source bytes`() {
        val db = File(temporary.newFolder(), "meshcore.db")
        val source = mapOf(
            "" to "SQLite format 3\u0000original history".encodeToByteArray(),
            "-wal" to "WAL-only history".encodeToByteArray(),
            "-shm" to "shared memory bytes".encodeToByteArray(),
            "-journal" to "rollback history".encodeToByteArray(),
        )
        source.forEach { (suffix, bytes) -> File(db.path + suffix).writeBytes(bytes) }
        val state = File(db.parentFile, db.name + ".encryption-migration")
        val encrypted = ByteArray(128) { (it + 21).toByte() }
        var interrupted = false
        assertFailsWith<SimulatedCrash> {
            DatabaseMigrationFiles(db) {
                if (!interrupted && File(state, "original$interruptedSuffix").exists() && db.exists()) {
                    interrupted = true
                    throw SimulatedCrash()
                }
            }.prepare({ snapshot, target ->
                source.forEach { (suffix, bytes) -> assertContentEquals(bytes, File(snapshot.path + suffix).readBytes()) }
                target.writeBytes(encrypted)
            }, { assertContentEquals(encrypted, it.readBytes()) })
        }
        assertTrue(interrupted)
        source.forEach { (suffix, bytes) ->
            val retired = File(state, "original$suffix")
            assertContentEquals(bytes, (if (retired.exists()) retired else File(db.path + suffix)).readBytes())
        }
        DatabaseMigrationFiles(db) {}.prepare({ _, _ -> error("Unexpected repeated export") }, {
            assertContentEquals(encrypted, it.readBytes())
        })
        source.forEach { (suffix, bytes) -> assertContentEquals(bytes, File(state, "original$suffix").readBytes()) }
        assertContentEquals(encrypted, db.readBytes())
        DatabaseMigrationFiles(db) {}.finishAfterVerifiedOpen()
    }

    private class SimulatedCrash : RuntimeException()

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "retirement of {0}")
        fun suffixes(): List<Array<String>> = listOf("-wal", "-shm", "-journal").map { arrayOf(it) }
    }
}
