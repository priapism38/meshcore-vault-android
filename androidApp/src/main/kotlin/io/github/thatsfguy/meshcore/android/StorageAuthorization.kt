package io.github.thatsfguy.meshcore.android

import io.github.thatsfguy.meshcore.android.storage.syncDatabaseDirectory
import java.io.File
import java.io.FileOutputStream

internal interface StorageAuthorization {
    fun isAuthorized(): Boolean
    fun revoke()
    fun authorize()

    class Memory(private var authorized: Boolean = true) : StorageAuthorization {
        override fun isAuthorized() = authorized
        override fun revoke() { authorized = false }
        override fun authorize() { authorized = true }
    }
}

/** An existing directory without its durable permit always means locked. */
internal class FileStorageAuthorization(
    private val parent: File,
    private val writePermitFile: (File, ByteArray) -> Unit = { file, bytes ->
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    },
    private val syncDirectory: (File) -> Unit = ::syncDatabaseDirectory,
) : StorageAuthorization {
    private val directory = File(parent, "storage-session")
    private val permit = File(directory, "authorized")

    override fun isAuthorized(): Boolean {
        if (!directory.exists()) initialize()
        return directory.isDirectory && permit.isFile && permit.readText() == PERMIT
    }

    override fun revoke() {
        if (!directory.exists()) {
            check(directory.mkdir())
            syncDirectory(parent)
        }
        if (permit.exists()) check(permit.delete()) { "Could not revoke storage session" }
        syncDirectory(directory)
    }

    override fun authorize() {
        if (!directory.exists()) {
            initialize()
        } else {
            publishPermit(directory)
        }
    }

    /**
     * Only a complete, synced permit may introduce the canonical directory.
     * An interrupted preparation can be rebuilt on a later startup, while an
     * established canonical directory without a permit continues to mean denied.
     * AndroidStorage serializes these operations with authorizationTransitions.
     */
    private fun initialize() {
        val preparing = File(parent, "storage-session-initializing")
        check(preparing.isDirectory || preparing.mkdir()) { "Could not prepare storage session" }
        val preparedPermit = File(preparing, "authorized")
        if (preparedPermit.exists()) check(preparedPermit.delete()) { "Could not rebuild storage session" }
        publishPermit(preparing)
        // Do not overwrite an established denial if a canonical directory exists.
        check(!directory.exists()) { "Storage session already initialized" }
        check(preparing.renameTo(directory)) { "Could not initialize storage session" }
        syncDirectory(parent)
    }

    private fun publishPermit(target: File) {
        val temporary = File(target, "authorizing")
        writePermitFile(temporary, PERMIT.toByteArray(Charsets.US_ASCII))
        check(temporary.renameTo(File(target, "authorized"))) { "Could not authorize storage session" }
        syncDirectory(target)
    }

    private companion object { const val PERMIT = "meshcore-storage-session-v1" }
}
