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
    private val syncDirectory: (File) -> Unit = ::syncDatabaseDirectory,
) : StorageAuthorization {
    private val directory = File(parent, "storage-session")
    private val permit = File(directory, "authorized")

    override fun isAuthorized(): Boolean {
        if (!directory.exists()) {
            check(directory.mkdir()) { "Could not initialize storage session" }
            syncDirectory(parent)
            authorize()
        }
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
            check(directory.mkdir())
            syncDirectory(parent)
        }
        val temporary = File(directory, "authorizing")
        FileOutputStream(temporary).use { output ->
            output.write(PERMIT.toByteArray(Charsets.US_ASCII))
            output.fd.sync()
        }
        check(temporary.renameTo(permit)) { "Could not authorize storage session" }
        syncDirectory(directory)
    }

    private companion object { const val PERMIT = "meshcore-storage-session-v1" }
}
