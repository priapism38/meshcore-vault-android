package io.github.thatsfguy.meshcore.android.storage

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Only the private, never-published first-creation candidate may be discarded on retry. */
internal class DatabaseCreationFiles(
    private val database: File,
    private val syncDirectory: (File) -> Unit = ::syncDatabaseDirectory,
) {
    private val parent = requireNotNull(database.parentFile)
    private val directory = File(parent, database.name + ".initial-creation")
    private val intent = File(directory, "intent")
    private val prepared = File(directory, "prepared")
    private val complete = File(directory, "complete")
    private val candidate = File(directory, "candidate")

    fun checkForHistoricalFiles() {
        check(parent.listFiles().orEmpty().none { file ->
            file.name.startsWith(database.name + "-") && SUFFIXES.drop(1).none { file.name == database.name + it }
        }) { "Unrecognized database recovery sidecars" }
        if (!directory.exists()) return
        check(directory.isDirectory) { "Initial creation path is not a directory" }
        check(!File(parent, database.name + ".encryption-migration").exists()) { "Conflicting database transactions" }
        val records = listOf("intent", "prepared", "complete")
        val known = records + records.map { "$it.tmp" } + SUFFIXES.map { "candidate$it" }
        check(requireNotNull(directory.listFiles()).all { it.isFile && it.name in known }) {
            "Unrecognized initial creation files"
        }
        listOf(intent, complete).filter { it.exists() }.forEach {
            check(it.readText() == VERSION) { "Invalid initial creation record" }
        }
        if (complete.exists()) {
            check(database.isFile && database.length() >= 16 && !DatabaseKey.isPlaintextDatabase(database)) {
                "Previously created encrypted database is missing or replaced"
            }
            check(SUFFIXES.none { File(directory, "candidate$it").exists() }) { "Unexpected initial creation candidate" }
            if (prepared.exists()) readPrepared()
            return
        }
        if (!intent.exists()) {
            check(!database.exists() && liveSidecars().none { it.exists() }) { "Unrecorded initial creation history" }
            check(directory.listFiles().orEmpty().all { it.name == "intent.tmp" }) { "Unrecorded initial creation files" }
            return
        }
        check(liveSidecars().none { it.exists() }) { "Unexpected sidecars during initial creation" }
        if (prepared.exists()) {
            val expected = readPrepared()
            check(candidate.exists() != database.exists()) { "Ambiguous initial creation promotion" }
            check(SUFFIXES.drop(1).none { File(candidate.path + it).exists() }) { "Initial creation has uncheckpointed sidecars" }
            check(digest(if (candidate.exists()) candidate else database) == expected) { "Initial creation database changed" }
        } else {
            check(!database.exists()) { "Unrecorded database requires recovery" }
        }
    }

    fun mayCreateKey(): Boolean = !prepared.exists() && !complete.exists()

    fun prepareIntent(hasExistingWrapper: Boolean) {
        checkForHistoricalFiles()
        if (intent.exists() || complete.exists()) {
            // A prior call may have observed its rename but failed its fsync.
            // Reestablish both barriers before persisting a key or removing work.
            syncDirectory(directory)
            syncDirectory(parent)
            return
        }
        if (database.exists()) return
        check(!hasExistingWrapper) { "Existing database key without recorded history requires recovery" }
        check(liveSidecars().none { it.exists() }) { "Orphaned database sidecars require recovery" }
        if (!parent.exists()) {
            check(parent.mkdirs()) { "Could not create database directory" }
            syncDirectory(requireNotNull(parent.parentFile))
        }
        if (!directory.exists()) {
            check(directory.mkdir()) { "Could not create initial creation directory" }
            syncDirectory(parent)
        }
        writeRecord(intent, VERSION)
    }

    /** The callback creates, checkpoints, verifies and closes an EMPTY encrypted candidate. */
    fun prepare(createAndVerify: (File) -> Unit, verifyEncrypted: (File) -> Unit) {
        checkForHistoricalFiles()
        if (!directory.exists()) {
            check(database.exists()) { "Initial creation intent is missing" }
            return
        }
        syncDirectory(directory)
        syncDirectory(parent)
        if (complete.exists()) {
            cleanupRecords()
            return
        }
        check(intent.exists()) { "Initial creation intent is missing" }
        if (!prepared.exists()) {
            // A durable intent and absent live family prove these private files
            // were never a published database, even after a torn first write.
            SUFFIXES.sortedBy { if (it.isEmpty()) 1 else 0 }.forEach { suffix ->
                val file = File(candidate.path + suffix)
                if (file.exists()) remove(file)
            }
            createAndVerify(candidate)
            check(candidate.isFile && candidate.length() >= 16 && !DatabaseKey.isPlaintextDatabase(candidate)) {
                "Initial database is not encrypted"
            }
            check(SUFFIXES.drop(1).none { File(candidate.path + it).exists() }) { "Initial database has uncheckpointed sidecars" }
            verifyEncrypted(candidate)
            FileOutputStream(candidate, true).use { it.fd.sync() }
            syncDirectory(directory)
            writeRecord(prepared, digest(candidate))
        }
        checkForHistoricalFiles()
        if (candidate.exists()) {
            verifyEncrypted(candidate)
            checkForHistoricalFiles()
            check(!database.exists() && liveSidecars().none { it.exists() }) { "Initial creation destination is occupied" }
            check(candidate.renameTo(database)) { "Could not promote initial database" }
            syncDirectory(directory)
            syncDirectory(parent)
        }
        // Keep a durable receipt forever: losing a published database can never
        // turn an existing installation back into an empty first installation.
        writeRecord(complete, VERSION)
        cleanupRecords()
    }

    private fun cleanupRecords() {
        listOf(intent, prepared, File(directory, "intent.tmp"), File(directory, "prepared.tmp"), File(directory, "complete.tmp"))
            .filter { it.exists() }.forEach(::remove)
    }

    private fun remove(file: File) {
        check(file.isFile && file.delete()) { "Could not remove initial creation file" }
        syncDirectory(directory)
    }

    private fun writeRecord(file: File, value: String) {
        check(!file.exists()) { "Initial creation record already exists" }
        val temporary = File(directory, file.name + ".tmp")
        if (temporary.exists()) remove(temporary)
        FileOutputStream(temporary).use { it.write(value.encodeToByteArray()); it.fd.sync() }
        check(temporary.renameTo(file)) { "Could not publish initial creation record" }
        syncDirectory(directory)
    }

    private fun readPrepared(): String = prepared.readText().also {
        check(it.matches(Regex("[0-9a-f]{64}"))) { "Invalid initial creation digest" }
    }

    private fun liveSidecars(): List<File> = SUFFIXES.drop(1).map { File(database.path + it) }

    private fun digest(file: File): String {
        check(file.isFile) { "Initial creation database is missing" }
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

    private companion object {
        const val VERSION = "meshcore-initial-creation-v1"
        val SUFFIXES = listOf("", "-wal", "-shm", "-journal")
    }
}
