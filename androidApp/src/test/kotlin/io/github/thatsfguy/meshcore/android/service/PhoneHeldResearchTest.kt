package io.github.thatsfguy.meshcore.android.service

import io.github.thatsfguy.meshcore.android.StorageSession
import io.github.thatsfguy.meshcore.platform.PassiveBleConnection
import io.github.thatsfguy.meshcore.platform.PassiveBleTransport
import io.github.thatsfguy.meshcore.platform.openPhoneHeldIdentity
import io.github.thatsfguy.meshcore.protocol.PhoneHeldIdentitySession
import io.github.thatsfguy.meshcore.transport.IncomingFrame
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneHeldResearchTest {
    private open class Radio : Transport {
        override val state = MutableStateFlow(TransportState.Connected)
        override val incoming = emptyFlow<IncomingFrame>()
        var sends = 0
        override suspend fun connect() { error("dry run must not connect") }
        override suspend fun disconnect() { error("dry run must not disconnect") }
        override suspend fun send(frame: ByteArray) { sends++; error("dry run must not send") }
    }

    private class BleRadio(mtu: Int = 247) : Radio(), PassiveBleTransport {
        var lease: PassiveBleConnection? = PassiveBleConnection(mtu)
        override val passiveBleConnection: PassiveBleConnection? get() = lease?.takeIf { it.active }
        fun drop(next: TransportState) { state.value = next; lease?.end() }
    }

    private class Fixture(mtu: Int = 247) {
        val storage = StorageSession(7, Any())
        val radio = BleRadio(mtu)
        var current = PhoneHeldResearchContext(storage, true, 11, radio, true, "v1.19.0", "Test board")
        val identities = mutableListOf<PhoneHeldIdentitySession>()
        val controller = PhoneHeldResearchController({ current }) {
            openPhoneHeldIdentity(true).also { identities += it }
        }
    }

    private val peer = hex("197f6b23e16c8532c6abc838facd5ea789be0c76b2920334039bfa8b3d368d61")

    @Test fun defaultOffDryRunsCannotCreateAnIdentityOrSend() {
        val f = Fixture()
        assertEquals(PhoneHeldAvailability.DISABLED, f.controller.snapshot().availability)
        assertEquals(PhoneHeldDryRunOutcome.UNAVAILABLE, f.controller.dryRunAdvert("Alice", 1).outcome)
        assertEquals(PhoneHeldDryRunOutcome.UNAVAILABLE, f.controller.dryRunDirectMessage(peer, "secret", 1).outcome)
        assertTrue(f.identities.isEmpty())
        assertEquals(0, f.radio.sends)
    }

    @Test fun everyLocalPrerequisiteGatesExplicitOptIn() {
        val cases = listOf<Pair<(Fixture) -> Unit, PhoneHeldAvailability>>(
            { f: Fixture -> f.current = f.current.copy(storage = null) } to PhoneHeldAvailability.VAULT_UNAVAILABLE,
            { f: Fixture -> f.storage.revoke() } to PhoneHeldAvailability.VAULT_UNAVAILABLE,
            { f: Fixture -> f.current = f.current.copy(serviceReady = false) } to PhoneHeldAvailability.SERVICE_UNAVAILABLE,
            { f: Fixture -> f.current = f.current.copy(transport = null) } to PhoneHeldAvailability.NO_RADIO,
            { f: Fixture -> f.radio.state.value = TransportState.Connecting } to PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED,
            { f: Fixture -> f.current = f.current.copy(engineReady = false) } to PhoneHeldAvailability.ENGINE_NOT_READY,
            { f: Fixture -> f.current = f.current.copy(transport = Radio()) } to PhoneHeldAvailability.UNSUPPORTED_LINK,
            { f: Fixture -> f.radio.lease = null } to PhoneHeldAvailability.CAPACITY_UNAVAILABLE,
            { f: Fixture -> f.radio.lease = PassiveBleConnection(23) } to PhoneHeldAvailability.CAPACITY_UNAVAILABLE,
        )
        for ((change, expected) in cases) {
            val f = Fixture()
            change(f)
            assertEquals(expected, f.controller.enable().availability)
            assertTrue(f.identities.isEmpty())
            assertEquals(0, f.radio.sends)
        }
    }

    @Test fun explicitOptInIsIdempotentAndSnapshotsDefensivelyCopyPublicIdentity() {
        val f = Fixture()
        val first = f.controller.enable()
        assertEquals(PhoneHeldAvailability.ACTIVE, first.availability)
        val key = assertNotNull(first.publicKey)
        assertEquals(32, key.size)
        key.fill(0)
        assertFalse(first.publicKey!!.all { it == 0.toByte() })
        assertContentEquals(first.publicKey, f.controller.enable().publicKey)
        assertEquals(1, f.identities.size)
        assertEquals(7, first.storageGeneration)
        assertEquals(11, first.connectionGeneration)
        assertEquals(244, first.maxWriteBytes)
        assertEquals("v1.19.0", first.firmwareVersion)
        assertEquals(PhoneHeldRawCommandSupport.UNVERIFIED, first.rawCommandSupport)
        f.controller.revoke()
        assertEquals(PhoneHeldAvailability.REVOKED, f.controller.snapshot().availability)
        assertFailsWith<IllegalStateException> { f.identities.single().buildZeroHopAdvert("Alice", 1) }
        assertEquals(PhoneHeldDryRunOutcome.UNAVAILABLE, f.controller.dryRunAdvert("Alice", 1).outcome)
        val replacement = f.controller.enable()
        assertEquals(2, f.identities.size)
        assertFalse(first.publicKey!!.contentEquals(replacement.publicKey))
    }

    @Test fun staleStorageGenerationTransportAndLeaseRevokeRatherThanRebind() {
        val changes = listOf<(Fixture) -> Unit>(
            { it.current = it.current.copy(storage = StorageSession(8, Any())) },
            { it.current = it.current.copy(connectionGeneration = 12) },
            { it.current = it.current.copy(transport = BleRadio()) },
            { it.radio.lease = PassiveBleConnection(247) },
        )
        for (change in changes) {
            val f = Fixture()
            f.controller.enable()
            change(f)
            val result = f.controller.dryRunAdvert("Alice", 1)
            assertEquals(PhoneHeldDryRunOutcome.UNAVAILABLE, result.outcome)
            assertEquals(PhoneHeldAvailability.CONNECTION_CHANGED, result.snapshot.availability)
            assertNull(result.snapshot.publicKey)
            assertFailsWith<IllegalStateException> { f.identities.single().buildZeroHopAdvert("Alice", 1) }
            assertEquals(1, f.identities.size)
        }
    }

    @Test fun disconnectAndErrorSynchronouslyRevokeEvenBeforeAnotherControllerCall() {
        for (state in listOf(TransportState.Disconnected, TransportState.Error)) {
            val f = Fixture()
            f.controller.enable()
            f.radio.drop(state)
            assertFailsWith<IllegalStateException> { f.identities.single().buildZeroHopAdvert("Alice", 1) }
            assertEquals(PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED, f.controller.snapshot().availability)
            f.radio.state.value = TransportState.Connected
            f.radio.lease = PassiveBleConnection(247)
            assertEquals(PhoneHeldDryRunOutcome.UNAVAILABLE, f.controller.dryRunAdvert("Alice", 1).outcome)
            assertEquals(PhoneHeldAvailability.ACTIVE, f.controller.enable().availability)
            assertEquals(2, f.identities.size)
        }
    }

    @Test fun changedLocalReadinessRevokesAndRequiresFreshOptIn() {
        val changes = listOf<Pair<(Fixture) -> Unit, PhoneHeldAvailability>>(
            { f: Fixture -> f.storage.revoke() } to PhoneHeldAvailability.VAULT_UNAVAILABLE,
            { f: Fixture -> f.current = f.current.copy(serviceReady = false) } to PhoneHeldAvailability.SERVICE_UNAVAILABLE,
            { f: Fixture -> f.current = f.current.copy(transport = null) } to PhoneHeldAvailability.NO_RADIO,
            { f: Fixture -> f.radio.state.value = TransportState.Connecting } to PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED,
            { f: Fixture -> f.current = f.current.copy(engineReady = false) } to PhoneHeldAvailability.ENGINE_NOT_READY,
        )
        for ((change, expected) in changes) {
            val f = Fixture()
            f.controller.enable()
            change(f)
            assertEquals(expected, f.controller.snapshot().availability)
            assertFailsWith<IllegalStateException> { f.identities.single().buildZeroHopAdvert("Alice", 1) }
        }
    }

    @Test fun passiveAdvertAndDmReportOnlyMetadataAndUnverifiedFirmware() {
        val f = Fixture()
        f.controller.enable()
        val advert = f.controller.dryRunAdvert("Alice", 1)
        assertEquals(PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS, advert.outcome)
        assertEquals(110, advert.frameBytes)
        val dm = f.controller.dryRunDirectMessage(peer, "private test", 1)
        assertEquals(PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS, dm.outcome)
        assertEquals(40, dm.frameBytes)
        assertEquals(PhoneHeldRawCommandSupport.UNVERIFIED, dm.snapshot.rawCommandSupport)
        assertFalse(dm.toString().contains("private test"))
        assertEquals(0, f.radio.sends)
    }

    @Test fun capacityBoundariesAndInvalidInputNeverTruncateOrSend() {
        for ((capacity, expected) in listOf(167 to PhoneHeldDryRunOutcome.FRAME_TOO_LARGE,
            168 to PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS, 172 to PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS,
            244 to PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS)) {
            val f = Fixture(capacity + 3)
            f.controller.enable()
            val result = f.controller.dryRunDirectMessage(peer, "x".repeat(155), 1)
            assertEquals(expected, result.outcome)
            assertEquals(168, result.frameBytes)
            assertEquals(capacity, result.snapshot.maxWriteBytes)
            assertEquals(PhoneHeldDryRunOutcome.INVALID_PACKET, f.controller.dryRunDirectMessage(peer, "x".repeat(156), 1).outcome)
            assertEquals(PhoneHeldDryRunOutcome.INVALID_PACKET, f.controller.dryRunDirectMessage(ByteArray(31), "test", 1).outcome)
            assertEquals(PhoneHeldDryRunOutcome.INVALID_PACKET, f.controller.dryRunDirectMessage(ByteArray(32), "test", 1).outcome)
            assertEquals(PhoneHeldDryRunOutcome.INVALID_PACKET, f.controller.dryRunAdvert("[invalid]", 1).outcome)
            assertEquals(0, f.radio.sends)
        }
        val minimum = Fixture(27)
        minimum.controller.enable()
        assertEquals(PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS, minimum.controller.dryRunDirectMessage(peer, "", 1).outcome)
        assertEquals(PhoneHeldDryRunOutcome.FRAME_TOO_LARGE, minimum.controller.dryRunAdvert("A", 1).outcome)
    }

    @Test fun leaseEndDuringIdentityCreationCannotPublishSuccessOrKeepSeed() {
        val f = Fixture()
        lateinit var made: PhoneHeldIdentitySession
        val controller = PhoneHeldResearchController({ f.current }) {
            openPhoneHeldIdentity(true).also { made = it; f.radio.lease!!.end() }
        }
        assertNotEquals(PhoneHeldAvailability.ACTIVE, controller.enable().availability)
        assertFailsWith<IllegalStateException> { made.buildZeroHopAdvert("A", 1) }
    }

    @Test fun concurrentLeaseEndAndStatusCallsFinishWithoutLockInversion() {
        val f = Fixture()
        f.controller.enable()
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val statuses = executor.submit { start.await(); repeat(50) { f.controller.snapshot() } }
            val ending = executor.submit { start.await(); f.radio.lease!!.end() }
            start.countDown()
            statuses.get(5, TimeUnit.SECONDS)
            ending.get(5, TimeUnit.SECONDS)
            assertFailsWith<IllegalStateException> { f.identities.single().buildZeroHopAdvert("A", 1) }
        } finally { executor.shutdownNow() }
    }

    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
