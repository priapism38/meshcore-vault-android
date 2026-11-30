package io.github.thatsfguy.meshcore.android.service

import io.github.thatsfguy.meshcore.engine.LoginPendingStore
import io.github.thatsfguy.meshcore.engine.LoginOutcome
import io.github.thatsfguy.meshcore.engine.MeshCoreEngine
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.protocol.BufferWriter
import io.github.thatsfguy.meshcore.protocol.Codes
import io.github.thatsfguy.meshcore.transport.IncomingFrame
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class FileLoginPendingStoreTest {
    private val companion = "11".repeat(32)
    private val node = "22".repeat(32)

    @Test
    fun recreatingTheServiceEngineAndFileStoreCannotValidateAChangedPasswordFromAnOldReply() = runTest {
        val directory = Files.createTempDirectory("meshcore-login-recreation-test").toFile()
        try {
            fun engine() = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L },
                loginPendingStore = FileLoginPendingStore(directory, StandardTestDispatcher(testScheduler)) {})
            val firstRadio = Radio()
            val first = engine()
            first.attach(firstRadio)
            runCurrent()
            firstRadio.identify()
            runCurrent()
            val pending = async { runCatching { first.sendLogin(ByteArray(32) { 0x22 }, "old password") } }
            runCurrent()
            assertEquals(mapOf(node to 1), FileLoginPendingStore(directory) {}.load(companion))
            first.detach()
            runCurrent()
            assertTrue(pending.await().isFailure)

            val secondRadio = Radio()
            val second = engine() // Like initializeRuntime: new engine and new file-store instance.
            second.attach(secondRadio)
            runCurrent()
            secondRadio.identify()
            runCurrent()
            assertTrue(second.sendLogin(ByteArray(32) { 0x22 }, "changed password").credentialUnresolved)
            assertEquals(0, secondRadio.loginSends)
            secondRadio.push(BufferWriter().apply {
                writeByte(Codes.PUSH_CODE_LOGIN_SUCCESS)
                writeByte(1)
                writeBytes(ByteArray(6) { 0x22 })
                writeUInt32LE(1_700_000_000L)
            }.toBytes())
            runCurrent()
            val fresh = async { second.sendLogin(ByteArray(32) { 0x22 }, "changed password") }
            runCurrent()
            assertFalse(fresh.isCompleted, "the old success predates the new credential's transmission")
            secondRadio.push(byteArrayOf(Codes.PUSH_CODE_LOGIN_FAIL.toByte()))
            assertEquals(LoginOutcome.Rejected, fresh.await())
            second.detach()
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun newStoreInstancesRetainEveryOutstandingSendUntilItsOwnSettlement() = withDirectory { directory ->
        FileLoginPendingStore(directory) {}.sent(companion, node)
        FileLoginPendingStore(directory) {}.sent(companion, node)
        assertEquals(mapOf(node to 2), FileLoginPendingStore(directory) {}.load(companion))
        FileLoginPendingStore(directory) {}.settled(companion, node)
        assertEquals(mapOf(node to 1), FileLoginPendingStore(directory) {}.load(companion))
        FileLoginPendingStore(directory) {}.settled(companion, node)
        assertTrue(FileLoginPendingStore(directory) {}.load(companion).isEmpty())
        val lines = File(directory, "login-pending-v1").readLines()
        assertEquals("records 0", lines[1])
        assertTrue(lines.last().startsWith("end 0 "))
    }

    @Test
    fun malformedJournalCannotBeLoadedOrReplacedByAnEmptyOne() = withDirectory { directory ->
        val file = File(directory, "login-pending-v1")
        file.writeText("broken original evidence")
        assertFailsWith<IllegalStateException> { FileLoginPendingStore(directory) {}.load(companion) }
        assertFailsWith<IllegalStateException> { FileLoginPendingStore(directory) {}.sent(companion, node) }
        assertEquals("broken original evidence", file.readText())
    }

    @Test
    fun headerOnlyTruncationCannotErasePublishedDebt() = withDirectory { directory ->
        val file = File(directory, "login-pending-v1")
        FileLoginPendingStore(directory) {}.sent(companion, node)
        file.writeText(file.readLines().first() + "\n")
        val original = file.readBytes()
        assertFailsWith<IllegalStateException> { FileLoginPendingStore(directory) {}.load(companion) }
        assertFailsWith<IllegalStateException> { FileLoginPendingStore(directory) {}.sent(companion, node) }
        assertTrue(original.contentEquals(file.readBytes()))
    }

    @Test
    fun missingFooterCannotTurnAValidPrefixIntoAnAuthoritativeJournal() = withDirectory { directory ->
        val file = File(directory, "login-pending-v1")
        FileLoginPendingStore(directory) {}.sent(companion, node)
        file.writeText(file.readLines().dropLast(1).joinToString("\n", postfix = "\n"))
        assertFailsWith<IllegalStateException> { FileLoginPendingStore(directory) {}.load(companion) }
    }

    @Test
    fun droppingACompleteTrailingRecordFailsCountAndChecksumValidation() = withDirectory { directory ->
        val file = File(directory, "login-pending-v1")
        val store = FileLoginPendingStore(directory) {}
        store.sent(companion, node)
        store.sent(companion, "33".repeat(32))
        val lines = file.readLines().toMutableList()
        lines.removeAt(lines.lastIndex - 1)
        // Also alter both counts: the checksum must independently catch a
        // well-formed reduced record, not merely an unchanged count field.
        lines[1] = "records 1"
        lines[lines.lastIndex] = lines.last().replaceFirst("end 2 ", "end 1 ")
        file.writeText(lines.joinToString("\n", postfix = "\n"))
        assertFailsWith<IllegalStateException> { FileLoginPendingStore(directory) {}.load(companion) }
    }

    @Test
    fun directorySyncFailureRetainsConservativeDebtForTheNextService() = withDirectory { directory ->
        val store = FileLoginPendingStore(directory) { throw IOException("synthetic fsync failure") }
        assertFailsWith<IOException> { store.sent(companion, node) }
        assertEquals(mapOf(node to 1), FileLoginPendingStore(directory) {}.load(companion))
    }

    @Test
    fun unfinishedAtomicReplacementKeepsThePreviousDenial() = withDirectory { directory ->
        FileLoginPendingStore(directory) {}.sent(companion, node)
        File(directory, "login-pending-v1.new").writeText("unfinished replacement")
        assertEquals(mapOf(node to 1), FileLoginPendingStore(directory) {}.load(companion))
    }

    @Test
    fun identityLimitDoesNotEvictAnyPreviouslyPublishedDebt() = withDirectory { directory ->
        repeat(LoginPendingStore.MAX_COMPANIONS) { index ->
            FileLoginPendingStore(directory) {}.sent(index.toString(16).padStart(64, '0'), node)
        }
        assertFailsWith<IllegalStateException> {
            FileLoginPendingStore(directory) {}.sent("ff".repeat(32), node)
        }
        repeat(LoginPendingStore.MAX_COMPANIONS) { index ->
            assertEquals(mapOf(node to 1), FileLoginPendingStore(directory) {}.load(index.toString(16).padStart(64, '0')))
        }
    }

    private fun withDirectory(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("meshcore-login-journal-test").toFile()
        try { block(directory) } finally { directory.deleteRecursively() }
    }

    /** Identifies without starting the unrelated handshake/sync workflow. */
    private class Radio : Transport {
        override val state = MutableStateFlow(TransportState.Disconnected)
        private val frames = MutableSharedFlow<IncomingFrame>(extraBufferCapacity = 16)
        override val incoming: Flow<IncomingFrame> = frames.asSharedFlow()
        var loginSends = 0
        override suspend fun connect() { state.value = TransportState.Connected }
        override suspend fun disconnect() { state.value = TransportState.Disconnected }
        override suspend fun send(frame: ByteArray) {
            if ((frame[0].toInt() and 0xff) == Codes.CMD_SEND_LOGIN) {
                loginSends++
                push(BufferWriter().apply {
                    writeByte(Codes.RESP_CODE_SENT)
                    writeByte(0)
                    writeBytes(ByteArray(4) { 0x22 })
                    writeUInt32LE(3_000L)
                }.toBytes())
            }
        }
        fun push(frame: ByteArray) { check(frames.tryEmit(IncomingFrame(frame))) }
        fun identify() = push(BufferWriter().apply {
            writeByte(Codes.RESP_CODE_SELF_INFO)
            writeByte(Codes.ADV_TYPE_CHAT)
            writeByte(22); writeByte(30)
            writeBytes(ByteArray(32) { 0x11 })
            writeInt32LE(0); writeInt32LE(0)
            writeByte(1); writeByte(1); writeByte(0); writeByte(1)
            writeUInt32LE(910_525L); writeUInt32LE(250_000L)
            writeByte(10); writeByte(5)
            writeString("test companion"); writeByte(0)
        }.toBytes())
    }
}
