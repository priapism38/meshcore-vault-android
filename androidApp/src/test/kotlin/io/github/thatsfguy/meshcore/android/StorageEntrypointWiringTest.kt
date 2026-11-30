package io.github.thatsfguy.meshcore.android

import java.nio.file.Files
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

/** Process-recreation boundaries run against real durable authorization records. */
@OptIn(ExperimentalCoroutinesApi::class)
class StorageEntrypointWiringTest {
    @Test
    fun backgroundProcessRestartCannotReopenARevokedSession() = runTest {
        val directory = Files.createTempDirectory("storage-session").toFile()
        try {
            var opens = 0
            fun process() = StorageReadiness(this, { opens++; Any() }, StandardTestDispatcher(testScheduler),
                authorization = FileStorageAuthorization(directory) {})
            val foreground = process()
            foreground.retry()
            advanceUntilIdle()
            assertIs<StorageOpenState.Ready<Any>>(foreground.state.value)
            foreground.lock().await()
            val background = process()
            repeat(10) { background.retry() }
            advanceUntilIdle()
            assertIs<StorageOpenState.Locked>(background.state.value)
            assertEquals(1, opens)
            background.unlock().await()
            advanceUntilIdle()
            assertIs<StorageOpenState.Ready<Any>>(background.state.value)
            assertEquals(2, opens)
            background.lock().await()
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun interruptedAuthorizationAndMalformedPermitsRemainLocked() {
        val directory = Files.createTempDirectory("storage-session").toFile()
        try {
            val auth = FileStorageAuthorization(directory) {}
            assertTrue(auth.isAuthorized())
            auth.revoke()
            java.io.File(directory, "storage-session/authorizing").writeText("partial")
            assertFalse(FileStorageAuthorization(directory) {}.isAuthorized())
            java.io.File(directory, "storage-session/authorized").writeText("partial")
            assertFalse(FileStorageAuthorization(directory) {}.isAuthorized())
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun permitChangesSyncTheirParentDirectory() {
        val directory = Files.createTempDirectory("storage-session").toFile()
        try {
            val synced = mutableListOf<String>()
            val auth = FileStorageAuthorization(directory) { synced += it.name }
            assertTrue(auth.isAuthorized())
            assertEquals(listOf("storage-session-initializing", directory.name), synced)
            auth.revoke()
            assertEquals("storage-session", synced.last())
            auth.authorize()
            assertTrue(auth.isAuthorized())
            assertEquals(4, synced.size)
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun interruptedInitialPermitWriteCanRecoverOnProcessRestart() {
        val directory = Files.createTempDirectory("storage-session").toFile()
        try {
            val interrupted = FileStorageAuthorization(directory, writePermitFile = { file, _ ->
                file.writeText("partial")
                throw IOException("disk full")
            }, syncDirectory = {})
            assertFailsWith<IOException> { interrupted.isAuthorized() }
            assertFalse(File(directory, "storage-session").exists())
            assertEquals("partial", File(directory, "storage-session-initializing/authorizing").readText())

            assertTrue(FileStorageAuthorization(directory) {}.isAuthorized())
            assertFalse(File(directory, "storage-session-initializing").exists())
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun preparedInitialPermitCanRecoverBeforeAndAfterPublication() {
        for (failureAt in listOf("storage-session-initializing", "parent")) {
            val directory = Files.createTempDirectory("storage-session").toFile()
            try {
                val interrupted = FileStorageAuthorization(directory) { target ->
                    if (target.name == failureAt || (failureAt == "parent" && target == directory)) {
                        throw IOException("interrupted directory sync")
                    }
                }
                assertFailsWith<IOException> { interrupted.isAuthorized() }
                assertEquals(failureAt == "parent", File(directory, "storage-session").exists())

                assertTrue(FileStorageAuthorization(directory) {}.isAuthorized())
                assertFalse(File(directory, "storage-session-initializing").exists())
            } finally { directory.deleteRecursively() }
        }
    }

    @Test
    fun abandonedPreparationCannotReauthorizeAnEstablishedRevocation() {
        val directory = Files.createTempDirectory("storage-session").toFile()
        try {
            // Leave a complete prepared permit as if the first process died
            // immediately before publishing the initial directory.
            val interrupted = FileStorageAuthorization(directory) { target ->
                if (target.name == "storage-session-initializing") throw IOException("interrupted")
            }
            assertFailsWith<IOException> { interrupted.isAuthorized() }
            FileStorageAuthorization(directory) {}.revoke()

            val restarted = FileStorageAuthorization(directory) {}
            repeat(3) { assertFalse(restarted.isAuthorized()) }
            assertTrue(File(directory, "storage-session-initializing/authorized").isFile)
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun denialAppearingBeforeInitialPublicationIsNotOverwritten() {
        val directory = Files.createTempDirectory("storage-session").toFile()
        try {
            val interrupted = FileStorageAuthorization(directory) { target ->
                if (target.name == "storage-session-initializing") {
                    assertTrue(File(directory, "storage-session").mkdir())
                }
            }
            assertFailsWith<IllegalStateException> { interrupted.isAuthorized() }
            assertFalse(FileStorageAuthorization(directory) {}.isAuthorized())
            assertFalse(File(directory, "storage-session/authorized").exists())
        } finally { directory.deleteRecursively() }
    }
}
