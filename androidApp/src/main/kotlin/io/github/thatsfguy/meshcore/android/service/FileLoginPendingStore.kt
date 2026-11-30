package io.github.thatsfguy.meshcore.android.service

import android.util.AtomicFile
import io.github.thatsfguy.meshcore.android.storage.syncDatabaseDirectory
import io.github.thatsfguy.meshcore.engine.LoginPendingStore
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * A denial journal in noBackupFilesDir. It contains public identities and send
 * counts only. A malformed/unwritable journal never becomes a new empty one.
 */
internal class FileLoginPendingStore(
    private val directory: File,
    override val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val syncDirectory: (File) -> Unit = ::syncDatabaseDirectory,
) : LoginPendingStore {
    private val file = File(directory, "login-pending-v1")
    private val atomic = AtomicFile(file)

    override fun load(companionKey: String): Map<String, Int> = synchronized(monitor) {
        read()[companionKey]?.toMap() ?: emptyMap()
    }

    override fun sent(companionKey: String, nodeKey: String) = synchronized(monitor) {
        require(KEY.matches(companionKey) && KEY.matches(nodeKey))
        val pending = read()
        check(companionKey in pending || pending.size < LoginPendingStore.MAX_COMPANIONS)
        val nodes = pending.getOrPut(companionKey) { LinkedHashMap() }
        check(nodeKey in nodes || nodes.size < LoginPendingStore.MAX_NODES)
        val count = nodes[nodeKey] ?: 0
        check(count < Int.MAX_VALUE)
        nodes[nodeKey] = count + 1
        write(pending)
    }

    override fun settled(companionKey: String, nodeKey: String) = synchronized(monitor) {
        val pending = read()
        val nodes = checkNotNull(pending[companionKey])
        val count = checkNotNull(nodes[nodeKey])
        if (count == 1) nodes.remove(nodeKey) else nodes[nodeKey] = count - 1
        if (nodes.isEmpty()) pending.remove(companionKey)
        write(pending)
    }

    private fun read(): LinkedHashMap<String, LinkedHashMap<String, Int>> {
        if (!file.exists() && !File(directory, "${file.name}.bak").exists()) return LinkedHashMap()
        val text = atomic.openRead().use { input ->
            val bytes = ByteArray(MAX_BYTES + 1)
            var used = 0
            while (used < bytes.size) {
                val count = input.read(bytes, used, bytes.size - used)
                if (count < 0) break
                if (count == 0) continue
                used += count
            }
            check(used <= MAX_BYTES) { "Login journal is too large" }
            bytes.copyOf(used).toString(Charsets.US_ASCII)
        }
        check(text.endsWith('\n')) { "Incomplete login journal" }
        val lines = text.dropLast(1).split('\n')
        check(lines.size >= 3 && lines[0] == HEADER) { "Invalid login journal" }
        val declaration = lines[1].split(' ')
        check(declaration.size == 2 && declaration[0] == "records") { "Invalid login journal count" }
        val records = checkNotNull(declaration[1].toIntOrNull())
        check(records in 0..MAX_RECORDS && lines.size == records + 3) { "Incomplete login journal" }
        val footer = lines.last().split(' ')
        check(footer.size == 3 && footer[0] == "end" && footer[1] == records.toString()) { "Invalid login journal footer" }
        val body = lines.dropLast(1).joinToString("\n", postfix = "\n")
        check(footer[2] == checksum(body)) { "Login journal checksum failed" }
        val result = LinkedHashMap<String, LinkedHashMap<String, Int>>()
        for (line in lines.drop(2).dropLast(1)) {
            val parts = line.split(' ')
            check(parts.size == 3 && KEY.matches(parts[0]) && KEY.matches(parts[1])) { "Invalid login journal" }
            val count = checkNotNull(parts[2].toIntOrNull()).also { check(it > 0) }
            check(parts[0] in result || result.size < LoginPendingStore.MAX_COMPANIONS)
            val nodes = result.getOrPut(parts[0]) { LinkedHashMap() }
            check(parts[1] !in nodes && nodes.size < LoginPendingStore.MAX_NODES)
            nodes[parts[1]] = count
        }
        return result
    }

    private fun write(pending: Map<String, Map<String, Int>>) {
        check(directory.isDirectory) { "Login journal directory is unavailable" }
        val text = buildString {
            appendLine(HEADER)
            appendLine("records ${pending.values.sumOf { it.size }}")
            for ((companion, nodes) in pending) {
                for ((node, count) in nodes) appendLine("$companion $node $count")
            }
        }
        val complete = text + "end ${pending.values.sumOf { it.size }} ${checksum(text)}\n"
        val output = atomic.startWrite()
        try {
            output.write(complete.toByteArray(Charsets.US_ASCII))
            output.fd.sync()
            atomic.finishWrite(output)
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
        // AtomicFile may log a failed rename instead of throwing. Read back
        // the authoritative record before allowing a frame onto the wire.
        check(read() == pending) { "Login journal publication could not be verified" }
        syncDirectory(directory)
    }

    /** Digest of public bookkeeping only, never a password or credential verifier. */
    private fun checksum(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.US_ASCII)).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private companion object {
        const val HEADER = "meshcore-login-pending-v1"
        const val MAX_BYTES = 1024 * 1024
        const val MAX_RECORDS = LoginPendingStore.MAX_COMPANIONS * LoginPendingStore.MAX_NODES
        val KEY = Regex("[0-9a-f]{64}")
        val monitor = Any()
    }
}
