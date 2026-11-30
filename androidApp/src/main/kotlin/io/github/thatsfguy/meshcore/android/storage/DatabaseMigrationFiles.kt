package io.github.thatsfguy.meshcore.android.storage

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * A recorded cutover of a CLOSED database and all of its SQLite sidecars.
 * Export operates on a copy: the original file set stays byte-for-byte intact
 * until an encrypted copy has passed verification. Unknown recovery files are
 * never overwritten or removed. An immutable source manifest makes partial
 * preparation retryable, and the prepared manifest makes each rename resumable.
 */
internal class DatabaseMigrationFiles(
    private val database: File,
    private val syncDirectory: (File) -> Unit = ::syncDatabaseDirectory,
) {
    private val parent = requireNotNull(database.parentFile)
    private val directory = File(parent, database.name + ".encryption-migration")
    private val sourceRecord = File(directory, "source")
    private val manifest = File(directory, "prepared")
    private val promoted = File(directory, "promoted")
    private val committed = File(directory, "committed")
    private val complete = File(directory, "complete")
    private val snapshot = File(directory, "snapshot")
    private val encrypted = File(directory, "encrypted")
    private val initialCreation = DatabaseCreationFiles(database, syncDirectory)

    fun checkForHistoricalFiles() {
        initialCreation.checkForHistoricalFiles()
        val historical = listOf(database.name + ".encrypting", database.name + ".plaintext-backup", "meshcore-nokey.db")
        check(historical.none { name -> SUFFIXES.any { File(parent, name + it).exists() } }) {
            "Unrecorded historical database files require recovery"
        }
        check(parent.listFiles().orEmpty().none { file ->
            (file.name.startsWith(database.name + "-") &&
                SUFFIXES.drop(1).none { file.name == database.name + it }) ||
                historical.any { file.name.startsWith(it + "-") || file.name.startsWith(it + ".") }
        }) { "Unrecognized database recovery sidecars" }
        if (directory.exists()) {
            check(directory.isDirectory) { "Migration path is not a directory" }
            checkKnownFiles()
            if (!manifest.exists()) checkRecoverablePreparation()
        } else if (!database.exists()) {
            check(SUFFIXES.drop(1).none { File(parent, database.name + it).exists() }) {
                "Orphaned database sidecars require recovery"
            }
        } else {
            check(database.isFile && database.length() >= 16) { "Invalid existing database file" }
        }
    }

    /** Missing wrappers may be created only for a new or unambiguously plaintext store. */
    fun mayCreateKey(): Boolean = !manifest.exists() && initialCreation.mayCreateKey() &&
        (!database.exists() || DatabaseKey.isPlaintextDatabase(database))

    /** Publish freshness before committing the first key, so a lost old store is never guessed fresh. */
    fun prepareInitialCreationIntent(hasExistingWrapper: Boolean) {
        checkForHistoricalFiles()
        if (!directory.exists()) initialCreation.prepareIntent(hasExistingWrapper)
    }

    fun prepareInitialCreation(createAndVerify: (File) -> Unit, verifyEncrypted: (File) -> Unit) {
        checkForHistoricalFiles()
        if (!directory.exists()) initialCreation.prepare(createAndVerify, verifyEncrypted)
    }

    fun prepare(exportAndVerify: (File, File) -> Unit, verifyEncrypted: (File) -> Unit) {
        checkForHistoricalFiles()
        if (complete.exists()) {
            check(database.isFile && !DatabaseKey.isPlaintextDatabase(database)) {
                "Completed encrypted database is missing or replaced"
            }
            check(dataFiles().none { it.exists() }) { "Unexpected files after migration cleanup" }
            return
        }
        if (!manifest.exists()) {
            if (!DatabaseKey.isPlaintextDatabase(database)) return
            if (!directory.exists()) {
                check(directory.mkdir()) { "Could not create migration directory" }
                syncDirectory(parent)
            }
            if (!sourceRecord.exists()) {
                checkRecoverablePreparation()
                writeRecord(sourceRecord, encodeRecord(currentSource()))
            }
            val source = readRecord(sourceRecord, prepared = false).source
            check(currentSource() == source) { "Source history changed since interrupted preparation" }
            // The immutable prestate proves every work copy is redundant with the
            // still intact originals. A torn export can therefore be regenerated.
            dataFiles().filter { it.name.startsWith("snapshot") || it.name.startsWith("encrypted") }
                .forEach { if (it.exists()) { check(it.delete()); syncDirectory(directory) } }
            source.forEach { (suffix, expected) ->
                val original = File(parent, database.name + suffix)
                val copy = File(directory, snapshot.name + suffix)
                original.inputStream().use { input ->
                    FileOutputStream(copy).use { output -> input.copyTo(output); output.fd.sync() }
                }
                check(digest(copy) == expected && digest(original) == expected) {
                    "Database changed while preparing its migration"
                }
            }
            syncDirectory(directory)
            exportAndVerify(snapshot, encrypted)
            check(encrypted.isFile && !DatabaseKey.isPlaintextDatabase(encrypted)) { "Export is not encrypted" }
            check(SUFFIXES.drop(1).none { File(directory, encrypted.name + it).exists() }) {
                "Encrypted export has uncheckpointed sidecars"
            }
            syncFile(encrypted)
            check(currentSource() == source) { "Database changed during export" }
            // A complete, synced manifest is the authorization to retire source files.
            writeRecord(manifest, encodeRecord(source, digest(encrypted)))
        }
        checkKnownFiles()
        val record = readRecord(manifest, prepared = true)
        // A prior rename may have succeeded before its directory sync failed.
        // Reestablish both directory barriers before advancing the transaction.
        syncDirectory(directory)
        syncDirectory(parent)
        if (committed.exists()) {
            check(database.isFile && !DatabaseKey.isPlaintextDatabase(database)) { "Committed database is missing" }
            checkRetiredFiles(record, allowRemoved = true)
            return // cleanup was interrupted after a verified Room open
        }
        if (promoted.exists()) {
            check(database.isFile && !DatabaseKey.isPlaintextDatabase(database)) { "Promoted database is missing" }
            checkRetiredFiles(record, allowRemoved = false)
            return
        }
        if (encrypted.exists()) {
            check(digest(encrypted) == record.encrypted) { "Encrypted export changed before cutover" }
            verifyEncrypted(encrypted)
            // Sidecars move BEFORE the main file; the manifest makes even a crash
            // in the middle recoverable without attaching them to the new DB.
            record.source.entries.sortedBy { if (it.key.isEmpty()) 1 else 0 }.forEach { (suffix, hash) ->
                val from = File(parent, database.name + suffix)
                val to = File(directory, "original$suffix")
                if (from.exists()) {
                    check(!to.exists() && digest(from) == hash) { "Source changed or duplicate recovery file" }
                    move(from, to)
                } else {
                    check(digest(to) == hash) { "Original recovery file is missing" }
                }
            }
            check(SUFFIXES.none { File(parent, database.name + it).exists() }) { "Unexpected source sidecar" }
            move(encrypted, database)
        } else {
            // Crash after the final rename but before its durable promoted record.
            check(database.isFile && digest(database) == record.encrypted) { "Interrupted cutover is ambiguous" }
            record.source.forEach { (suffix, hash) ->
                check(digest(File(directory, "original$suffix")) == hash) { "Original recovery file is missing" }
            }
            check(SUFFIXES.drop(1).none { File(parent, database.name + it).exists() }) { "Unexpected source sidecar" }
        }
        writeRecord(promoted, "meshcore-encryption-v1")
    }

    /** Called only after Room has actually opened, checked the key and validated its schema. */
    fun finishAfterVerifiedOpen() {
        if (!directory.exists() || complete.exists()) return
        checkKnownFiles()
        val record = readRecord(manifest, prepared = true) // never clean an unrecognized transaction
        check(promoted.isFile) { "Migration was not promoted" }
        checkRetiredFiles(record, allowRemoved = committed.exists())
        if (!committed.exists()) writeRecord(committed, "meshcore-encryption-v1")
        syncDirectory(directory)
        // Only these transaction-owned redundant copies are removable. Keep the
        // non-secret records to distinguish a completed migration from lost history.
        dataFiles().forEach { file ->
            if (file.exists()) {
                check(file.isFile && file.delete()) { "Could not remove redundant plaintext migration copy" }
                syncDirectory(directory)
            }
        }
        writeRecord(complete, "meshcore-encryption-v1")
    }

    private data class Record(val encrypted: String?, val source: Map<String, String>)

    private fun checkRetiredFiles(record: Record, allowRemoved: Boolean) {
        check(SUFFIXES.none { File(directory, "encrypted$it").exists() }) { "Unexpected encrypted staging files" }
        SUFFIXES.forEach { suffix ->
            val original = File(directory, "original$suffix")
            if (original.exists()) {
                check(suffix in record.source && digest(original) == record.source[suffix]) {
                    "Unrecorded or changed original recovery file"
                }
            } else {
                check(allowRemoved || suffix !in record.source) { "Original recovery file is missing" }
            }
        }
    }

    private fun readRecord(file: File, prepared: Boolean): Record {
        val lines = file.readLines()
        check(lines.firstOrNull() == "meshcore-encryption-v1") { "Unknown migration record" }
        val values = lines.drop(1).associate { line ->
            check(line.count { it == '=' } == 1) { "Invalid migration record" }
            line.substringBefore('=') to line.substringAfter('=')
        }
        check(values.size == lines.size - 1) { "Duplicate migration record" }
        check(values.keys.all { it == "encrypted" || it.removePrefix("source") in SUFFIXES && it.startsWith("source") }) {
            "Unexpected migration record"
        }
        check(values.values.all { it.matches(Regex("[0-9a-f]{64}")) }) { "Invalid migration digest" }
        val source = values.filterKeys { it.startsWith("source") }.mapKeys { it.key.removePrefix("source") }
        check("" in source) { "Migration has no original database" }
        check(("encrypted" in values) == prepared) { "Wrong migration record stage" }
        return Record(values["encrypted"], source)
    }

    private fun encodeRecord(source: Map<String, String>, encryptedHash: String? = null): String =
        (listOf("meshcore-encryption-v1") + listOfNotNull(encryptedHash?.let { "encrypted=$it" }) +
            source.map { (suffix, hash) -> "source$suffix=$hash" }).joinToString("\n")

    private fun currentSource(): Map<String, String> {
        check(database.isFile && DatabaseKey.isPlaintextDatabase(database)) { "Original plaintext database is missing" }
        return SUFFIXES.filter { File(parent, database.name + it).exists() }
            .associateWith { digest(File(parent, database.name + it)) }
    }

    private fun checkRecoverablePreparation() {
        check(database.isFile && DatabaseKey.isPlaintextDatabase(database)) { "Original plaintext database is missing" }
        check(!promoted.exists() && !committed.exists() && !complete.exists()) { "Unrecorded migration state" }
        check(SUFFIXES.none { File(directory, "original$it").exists() }) { "Unrecorded original recovery files" }
        if (sourceRecord.exists()) {
            check(currentSource() == readRecord(sourceRecord, prepared = false).source) {
                "Original history changed after interrupted preparation"
            }
        } else {
            // A crash between mkdir and the atomic source record can leave only
            // empty space or a partial NON-SECRET metadata file, never history.
            check(dataFiles().none { it.exists() }) { "Unrecorded database work files require recovery" }
            check(directory.listFiles().orEmpty().all { it.name == "source.tmp" }) { "Unrecorded preparation files" }
        }
    }

    private fun dataFiles(): List<File> = listOf("snapshot", "encrypted", "original").flatMap { name ->
        SUFFIXES.map { File(directory, name + it) }
    }

    private fun checkKnownFiles() {
        val records = listOf("source", "prepared", "promoted", "committed", "complete")
        val known = dataFiles().map { it.name } + records + records.map { "$it.tmp" }
        check(requireNotNull(directory.listFiles()).all { it.isFile && it.name in known }) {
            "Unrecognized files in migration recovery directory"
        }
        listOf(promoted, committed, complete).filter { it.exists() }.forEach {
            check(it.readText() == "meshcore-encryption-v1") { "Incomplete migration state record" }
        }
    }

    private fun move(from: File, to: File) {
        check(!to.exists() && from.renameTo(to)) { "Could not move database migration file" }
        syncDirectory(requireNotNull(from.parentFile))
        syncDirectory(requireNotNull(to.parentFile))
    }

    private fun writeRecord(file: File, value: String) {
        check(!file.exists()) { "Migration record already exists" }
        val temporary = File(directory, file.name + ".tmp")
        // A record temporary contains hashes/state only; a torn write never
        // authorizes a source-file move and can safely be replaced on retry.
        if (temporary.exists()) check(temporary.isFile && temporary.delete()) { "Could not replace partial migration metadata" }
        FileOutputStream(temporary).use { output -> output.write(value.encodeToByteArray()); output.fd.sync() }
        check(temporary.renameTo(file)) { "Could not publish migration record" }
        syncDirectory(directory)
    }

    private fun digest(file: File): String {
        check(file.isFile) { "Database migration file is missing" }
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private fun syncFile(file: File) = FileOutputStream(file, true).use { it.fd.sync() }

    private companion object { val SUFFIXES = listOf("", "-wal", "-shm", "-journal") }
}

internal fun syncDatabaseDirectory(directory: File) {
    check(directory.isDirectory) { "Database directory is missing" }
    val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
    try { Os.fsync(descriptor) } finally { Os.close(descriptor) }
}
