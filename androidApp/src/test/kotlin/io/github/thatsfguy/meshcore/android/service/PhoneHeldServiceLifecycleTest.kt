package io.github.thatsfguy.meshcore.android.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.thatsfguy.meshcore.android.StorageSession
import io.github.thatsfguy.meshcore.android.storage.DiagnosticsLog
import io.github.thatsfguy.meshcore.android.storage.Preferences
import io.github.thatsfguy.meshcore.engine.EngineState
import io.github.thatsfguy.meshcore.engine.MeshCoreEngine
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.platform.PassiveBleConnection
import io.github.thatsfguy.meshcore.platform.PassiveBleTransport
import io.github.thatsfguy.meshcore.protocol.PhoneHeldIdentitySession
import io.github.thatsfguy.meshcore.transport.IncomingFrame
import io.github.thatsfguy.meshcore.transport.ReconnectAttempt
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneHeldServiceLifecycleTest {
    private class Radio(initialState: TransportState = TransportState.Connected) : PassiveBleTransport {
        override val state = MutableStateFlow(initialState)
        override val incoming = emptyFlow<IncomingFrame>()
        override val passiveBleConnection = PassiveBleConnection(247)
        var sends = 0
        var connects = 0
        override suspend fun connect() { connects++ }
        override suspend fun disconnect() { passiveBleConnection.end(); state.value = TransportState.Disconnected }
        override suspend fun send(frame: ByteArray) { sends++; error("passive checks must not send") }
    }

    private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    private fun Any.setField(name: String, value: Any?) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }
    private fun MeshCoreService.identity(): PhoneHeldIdentitySession {
        val binding = assertNotNull(assertNotNull(field("phoneHeldResearch")).field("binding"))
        return binding.field("identity") as PhoneHeldIdentitySession
    }

    @Test fun everyServiceOwnershipExitRevokesTheIdentitySynchronously() = runTest {
        for (edge in listOf("vault", "disconnect", "replace", "shutdown", "destroy", "firmware")) {
            val caseJob = SupervisorJob(backgroundScope.coroutineContext[Job])
            val caseScope = CoroutineScope(backgroundScope.coroutineContext + caseJob)
            try {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val service = Robolectric.buildService(MeshCoreService::class.java).get()
                val session = StorageSession(12, Any())
                val prefs = Preferences(context)
                val engine = MeshCoreEngine(caseScope, AndroidCryptoProvider(), { 0 }, sessionActive = { session.active })
                service.setField("prefs", prefs)
                service.setField("diagnostics", DiagnosticsLog(prefs))
                service.setField("engine", engine)
                service.javaClass.getDeclaredMethod("bindStorageSession", StorageSession::class.java)
                    .apply { isAccessible = true }.invoke(service, session)
                service.setField("scope", caseScope)
                service.setField("_readyService", MutableStateFlow<MeshCoreService?>(service))
                val radio = Radio()
                @Suppress("UNCHECKED_CAST")
                val active = service.field("_activeTransport") as MutableStateFlow<Transport?>
                active.value = radio
                @Suppress("UNCHECKED_CAST")
                val state = engine.field("_state") as MutableStateFlow<EngineState>
                state.value = EngineState.Ready
                assertEquals(PhoneHeldAvailability.DISABLED, service.phoneHeldResearchSnapshot().availability)
                assertEquals(PhoneHeldAvailability.ACTIVE, service.enablePhoneHeldResearch().availability)
                val identity = service.identity()
                assertEquals(PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS, service.dryRunPhoneHeldAdvert("Test", 1).outcome)
                assertEquals(0, radio.sends)
                when (edge) {
                    "vault" -> session.revoke()
                    "disconnect" -> service.disconnect()
                    "replace" -> {
                        val successor = Radio(TransportState.Connecting)
                        val factory: (ReconnectAttempt) -> Transport = { successor }
                        service.javaClass.getDeclaredMethod("startSupervisor", String::class.java, Function1::class.java)
                            .apply { isAccessible = true }.invoke(service, "replacement", factory)
                        runCurrent()
                        assertSame(successor, service.activeTransport.value)
                        assertEquals(1, successor.connects)
                        assertEquals(0, successor.sends)
                        assertNotEquals(PhoneHeldAvailability.ACTIVE, service.phoneHeldResearchSnapshot().availability)
                        // Simulate completion of the successor's handshake without sending test traffic.
                        successor.state.value = TransportState.Connected
                        state.value = EngineState.Ready
                        assertEquals(PhoneHeldAvailability.ACTIVE, service.enablePhoneHeldResearch().availability)
                        assertNotEquals(identity, service.identity())
                        service.revokePhoneHeldResearch()
                    }
                    "shutdown" -> service.javaClass.getDeclaredMethod("stopRuntime", Boolean::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(service, true)
                    "destroy" -> service.onDestroy()
                    "firmware" -> service.withRadioHandedOver {
                        assertNotEquals(PhoneHeldAvailability.ACTIVE, service.phoneHeldResearchSnapshot().availability)
                        assertFailsWith<IllegalStateException> { identity.buildZeroHopAdvert("Test", 1) }
                    }
                }
                assertFailsWith<IllegalStateException>(edge) { identity.buildZeroHopAdvert("Test", 1) }
                assertNotEquals(PhoneHeldAvailability.ACTIVE, service.phoneHeldResearchSnapshot().availability, edge)
                assertEquals(0, radio.sends)
                runCurrent()
                service.disconnect()
                session.revoke()
            } finally {
                caseJob.cancel()
            }
        }
    }

    @Test fun endedBleLeaseRevokesServiceIdentityBeforeAnySubsequentApiCall() = runTest {
        val service = Robolectric.buildService(MeshCoreService::class.java).get()
        val session = StorageSession(1, Any())
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 0 })
        service.setField("engine", engine)
        service.setField("storageSession", session)
        service.setField("_readyService", MutableStateFlow<MeshCoreService?>(service))
        val radio = Radio()
        @Suppress("UNCHECKED_CAST")
        (service.field("_activeTransport") as MutableStateFlow<Transport?>).value = radio
        @Suppress("UNCHECKED_CAST")
        (engine.field("_state") as MutableStateFlow<EngineState>).value = EngineState.Ready
        service.enablePhoneHeldResearch()
        val identity = service.identity()
        radio.passiveBleConnection.end()
        assertFailsWith<IllegalStateException> { identity.buildZeroHopAdvert("Test", 1) }
        assertEquals(PhoneHeldDryRunOutcome.UNAVAILABLE, service.dryRunPhoneHeldAdvert("Test", 1).outcome)
        assertEquals(0, radio.sends)
        session.revoke()
    }
}
