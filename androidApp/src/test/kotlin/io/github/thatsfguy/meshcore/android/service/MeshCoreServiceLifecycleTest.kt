package io.github.thatsfguy.meshcore.android.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.thatsfguy.meshcore.android.StorageSession
import io.github.thatsfguy.meshcore.android.storage.DiagnosticsLog
import io.github.thatsfguy.meshcore.android.storage.Preferences
import io.github.thatsfguy.meshcore.engine.EngineState
import io.github.thatsfguy.meshcore.engine.MeshCoreEngine
import io.github.thatsfguy.meshcore.model.Contact
import io.github.thatsfguy.meshcore.presentation.DmRequest
import io.github.thatsfguy.meshcore.protocol.Codes
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.transport.ConnectionMemory
import io.github.thatsfguy.meshcore.transport.IncomingFrame
import io.github.thatsfguy.meshcore.transport.ReconnectAttempt
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@OptIn(ExperimentalCoroutinesApi::class)
class MeshCoreServiceLifecycleTest {
    /** Inject a ready runtime without opening storage or starting Android services. */
    private fun MeshCoreService.setField(name: String, value: Any?) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun MeshCoreService.startRadio(label: String, transport: Transport) {
        val factory: (ReconnectAttempt) -> Transport = { transport }
        javaClass.getDeclaredMethod("startSupervisor", String::class.java, Function1::class.java)
            .apply { isAccessible = true }.invoke(this, label, factory)
    }

    private class Radio : Transport {
        // Keep the engine waiting for Connected so the test needs no
        // protocol handshake; only supervisor ownership is under test.
        override val state = MutableStateFlow(TransportState.Connecting)
        override val incoming = emptyFlow<IncomingFrame>()
        var disconnects = 0
        var sends = 0
        override suspend fun connect() = Unit
        override suspend fun disconnect() { disconnects++; state.value = TransportState.Disconnected }
        override suspend fun send(frame: ByteArray) { sends++ }
    }

    @Test
    fun acceptedDmCallbackKeepsItsRadioBeforeDispatchAndCannotCloseSuccessorsRequest() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val service = Robolectric.buildService(MeshCoreService::class.java).get()
        val prefs = Preferences(context)
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 0 })
        service.setField("scope", backgroundScope)
        service.setField("prefs", prefs)
        service.setField("diagnostics", DiagnosticsLog(prefs))
        service.setField("engine", engine)
        val contact = Contact(ByteArray(32) { 1 }, Codes.ADV_TYPE_CHAT, 0, -1,
            byteArrayOf(), "Bob", 0, null, null, 0)
        val now = System.currentTimeMillis() / 1000
        prefs.dmRequestsOutstanding = DmRequest.Outstanding.NONE.asked("Bob", now)
        engine.attach(Radio())
        runCurrent()
        val accept = service.javaClass.getDeclaredMethod("addAcceptedDmContact", String::class.java, String::class.java)
            .apply { isAccessible = true }
        // Enqueue A's callback, then switch to B before the coroutine runs.
        accept.invoke(service, "Bob", contact.publicKeyHex)
        val replacement = Radio()
        engine.attach(replacement)
        @Suppress("UNCHECKED_CAST")
        val contacts = engine.javaClass.getDeclaredField("_contacts").apply { isAccessible = true }
            .get(engine) as MutableStateFlow<Map<String, Contact>>
        contacts.value = mapOf(contact.publicKeyHex to contact)
        runCurrent()

        assertTrue(prefs.dmRequestsOutstanding.answers("Bob", now))
        assertEquals(0, replacement.sends)
        // Positive control: the same callback from B closes its request
        // without re-adding the existing contact or sending any command.
        accept.invoke(service, "Bob", contact.publicKeyHex)
        runCurrent()
        assertFalse(prefs.dmRequestsOutstanding.answers("Bob", now))
        assertEquals(0, replacement.sends)
        engine.detach()
    }

    @Test
    fun oldHandoverReleaseAndFinallyCannotDetachOrReconnectOverNewUserConnection() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val service = Robolectric.buildService(MeshCoreService::class.java).get()
        val session = StorageSession(1, Any())
        val prefs = Preferences(context)
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 0 },
            sessionActive = { session.active })
        service.setField("scope", backgroundScope)
        service.setField("prefs", prefs)
        service.setField("diagnostics", DiagnosticsLog(prefs))
        service.setField("engine", engine)
        service.setField("storageSession", session)
        service.setField("_readyService", MutableStateFlow<MeshCoreService?>(service))
        service.setField("currentMemory", ConnectionMemory.Tcp("radio-a", 4403))
        val old = Radio()
        service.startRadio("A", old)
        runCurrent()

        val entered = CompletableDeferred<MeshCoreService.UpdateHandover>()
        val finish = CompletableDeferred<Unit>()
        val updating = async {
            service.withRadioHandedOver { handover -> entered.complete(handover); finish.await() }
        }
        val handover = entered.await()
        runCurrent()
        val replacement = Radio()
        service.setField("currentMemory", ConnectionMemory.Tcp("radio-b", 4403))
        service.startRadio("B", replacement)
        runCurrent()

        handover.releaseRadio()
        assertSame(replacement, service.activeTransport.value)
        assertNotEquals(EngineState.Detached, engine.state.value)
        finish.complete(Unit)
        updating.await()
        runCurrent()

        assertSame(replacement, service.activeTransport.value)
        assertEquals("B", service.connectionLabel.value)
        assertEquals(0, replacement.disconnects)
        service.disconnect()
        runCurrent()
        session.revoke()
        session.awaitStopped()
    }
}
