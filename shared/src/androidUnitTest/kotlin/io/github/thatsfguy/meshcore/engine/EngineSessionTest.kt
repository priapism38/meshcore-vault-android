package io.github.thatsfguy.meshcore.engine

import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.protocol.Codes
import io.github.thatsfguy.meshcore.transport.IncomingFrame
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineSessionTest {
    @Test
    fun revokedSessionCannotSendOrAttachAnotherRadio() = runTest {
        var active = true
        var sends = 0
        val radio = object : Transport {
            override val state = MutableStateFlow(TransportState.Disconnected)
            override val incoming = MutableSharedFlow<IncomingFrame>(extraBufferCapacity = 8)
            override suspend fun connect() { state.value = TransportState.Connected }
            override suspend fun disconnect() { state.value = TransportState.Disconnected }
            override suspend fun send(frame: ByteArray) { sends++ }
        }
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 0 }, sessionActive = { active })
        engine.attach(radio)
        runCurrent()
        active = false
        radio.incoming.emit(IncomingFrame(byteArrayOf(Codes.PUSH_CODE_MSG_WAITING.toByte())))
        runCurrent()
        var sendRejected = false
        try { engine.sendRaw(byteArrayOf(1)) } catch (_: CancellationException) { sendRejected = true }
        var attachRejected = false
        try { engine.attach(radio) } catch (_: CancellationException) { attachRejected = true }
        assertTrue(sendRejected)
        assertTrue(attachRejected)
        assertEquals(0, sends)
        engine.detach()
    }
}
