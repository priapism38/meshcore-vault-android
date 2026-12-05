package io.github.thatsfguy.meshcore.android.service

import io.github.thatsfguy.meshcore.android.StorageSession
import io.github.thatsfguy.meshcore.platform.PassiveBleConnection
import io.github.thatsfguy.meshcore.platform.PassiveBleTransport
import io.github.thatsfguy.meshcore.platform.openPhoneHeldIdentity
import io.github.thatsfguy.meshcore.protocol.Codes
import io.github.thatsfguy.meshcore.protocol.PhoneHeldIdentitySession
import io.github.thatsfguy.meshcore.protocol.PhoneHeldPacket
import io.github.thatsfguy.meshcore.protocol.PhoneHeldRadioFrames
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState

enum class PhoneHeldAvailability {
    DISABLED, REVOKED, VAULT_UNAVAILABLE, SERVICE_UNAVAILABLE, NO_RADIO, CONNECTION_CHANGED,
    TRANSPORT_NOT_CONNECTED, ENGINE_NOT_READY, UNSUPPORTED_LINK, CAPACITY_UNAVAILABLE, IDENTITY_UNAVAILABLE, ACTIVE,
}

/** There is no passive firmware capability query for raw command 65. */
enum class PhoneHeldRawCommandSupport { UNVERIFIED }

enum class PhoneHeldDryRunOutcome { LOCAL_FRAME_FITS, UNAVAILABLE, INVALID_PACKET, FRAME_TOO_LARGE, CRYPTO_FAILURE }

/** A moment-in-time local check, never authorization to transmit. Public identity bytes are copied. */
class PhoneHeldResearchSnapshot internal constructor(
    val availability: PhoneHeldAvailability,
    publicKey: ByteArray? = null,
    val storageGeneration: Long? = null,
    val connectionGeneration: Long? = null,
    val maxWriteBytes: Int? = null,
    val firmwareVersion: String? = null,
    val boardName: String? = null,
) {
    private val key = publicKey?.copyOf()
    val publicKey: ByteArray? get() = key?.copyOf()
    val rawCommandSupport: PhoneHeldRawCommandSupport = PhoneHeldRawCommandSupport.UNVERIFIED
}

/** Metadata only: neither plaintext nor prepared frame bytes can escape through this result. */
data class PhoneHeldDryRunResult(
    val outcome: PhoneHeldDryRunOutcome,
    val snapshot: PhoneHeldResearchSnapshot,
    val frameBytes: Int? = null,
)

/** The service supplies a fresh view while holding its lifecycle lock. */
internal data class PhoneHeldResearchContext(
    val storage: StorageSession<*>?,
    val serviceReady: Boolean,
    val connectionGeneration: Long,
    val transport: Transport?,
    val engineReady: Boolean,
    val firmwareVersion: String? = null,
    val boardName: String? = null,
)

/**
 * Owns one volatile identity. No transport send method is reachable here. The service serializes
 * its public calls and connection changes; this monitor additionally handles synchronous BLE-end
 * callbacks from other threads. No lease callback acquires the service lifecycle lock.
 */
internal class PhoneHeldResearchController(
    private val context: () -> PhoneHeldResearchContext,
    private val createIdentity: () -> PhoneHeldIdentitySession = { openPhoneHeldIdentity(optedIn = true) },
) {
    private val monitor = Any()
    private var binding: Binding? = null
    private var inactiveReason = PhoneHeldAvailability.DISABLED

    private class Binding(
        val identity: PhoneHeldIdentitySession,
        val storage: StorageSession<*>,
        val generation: Long,
        val transport: Transport,
        val lease: PassiveBleConnection,
    ) {
        var registration: AutoCloseable? = null
    }

    fun enable(): PhoneHeldResearchSnapshot = synchronized(monitor) {
        val current = context()
        val unavailable = gate(current)
        if (unavailable != null) {
            revokeLocked(unavailable)
            return@synchronized snapshot(unavailable)
        }
        binding?.let { existing ->
            if (matches(existing, current)) return@synchronized snapshot(PhoneHeldAvailability.ACTIVE, current, existing)
        }
        revokeLocked(PhoneHeldAvailability.CONNECTION_CHANGED)
        val transport = checkNotNull(current.transport)
        val lease = (transport as PassiveBleTransport).passiveBleConnection
            ?: return@synchronized snapshot(PhoneHeldAvailability.CAPACITY_UNAVAILABLE)
        val identity = try { createIdentity() } catch (_: Exception) {
            inactiveReason = PhoneHeldAvailability.IDENTITY_UNAVAILABLE
            return@synchronized snapshot(inactiveReason)
        }
        val fresh = Binding(identity, checkNotNull(current.storage), current.connectionGeneration, transport, lease)
        binding = fresh
        fresh.registration = lease.onEnd {
            synchronized(monitor) {
                if (binding === fresh) revokeLocked(PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED)
            }
        }
        // Storage revocation is also checked here, including when it races identity generation.
        val after = context()
        val failure = gate(after) ?: if (!matches(fresh, after)) PhoneHeldAvailability.CONNECTION_CHANGED else null
        if (binding !== fresh || failure != null) {
            revokeLocked(failure ?: PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED)
            snapshot(inactiveReason)
        } else snapshot(PhoneHeldAvailability.ACTIVE, after, fresh)
    }

    fun snapshot(): PhoneHeldResearchSnapshot = synchronized(monitor) { checkedSnapshot() }

    fun revoke(reason: PhoneHeldAvailability = PhoneHeldAvailability.REVOKED) = synchronized(monitor) {
        revokeLocked(reason)
    }

    fun dryRunAdvert(name: String, timestamp: Long): PhoneHeldDryRunResult = dryRun {
        it.buildZeroHopAdvert(name, timestamp)
    }

    /** The caller must authenticate this complete 32-byte key out of band before invoking this API. */
    fun dryRunDirectMessage(authenticatedPeerPublicKey: ByteArray, text: String, timestamp: Long): PhoneHeldDryRunResult {
        if (authenticatedPeerPublicKey.size != 32) return synchronized(monitor) {
            val snapshot = checkedSnapshot()
            PhoneHeldDryRunResult(
                if (snapshot.availability == PhoneHeldAvailability.ACTIVE) PhoneHeldDryRunOutcome.INVALID_PACKET
                else PhoneHeldDryRunOutcome.UNAVAILABLE, snapshot,
            )
        }
        val peer = authenticatedPeerPublicKey.copyOf()
        return dryRun { it.buildZeroHopDirectMessage(peer, text, timestamp) }
    }

    private fun dryRun(build: (PhoneHeldIdentitySession) -> PhoneHeldPacket): PhoneHeldDryRunResult = synchronized(monitor) {
        val before = checkedSnapshot()
        if (before.availability != PhoneHeldAvailability.ACTIVE) {
            return@synchronized PhoneHeldDryRunResult(PhoneHeldDryRunOutcome.UNAVAILABLE, before)
        }
        val bound = checkNotNull(binding)
        val frame = try {
            PhoneHeldRadioFrames.prepareSend(build(bound.identity), Codes.MAX_FRAME_SIZE)
        } catch (_: IllegalArgumentException) {
            return@synchronized failedBuild(PhoneHeldDryRunOutcome.INVALID_PACKET)
        } catch (_: Exception) {
            return@synchronized failedBuild(PhoneHeldDryRunOutcome.CRYPTO_FAILURE)
        }
        try {
            // An ended lease marks itself inactive before waiting for this monitor to revoke.
            val after = checkedSnapshot()
            if (binding !== bound || after.availability != PhoneHeldAvailability.ACTIVE) {
                PhoneHeldDryRunResult(PhoneHeldDryRunOutcome.UNAVAILABLE, after)
            } else {
                val outcome = if (frame.size <= minOf(checkNotNull(after.maxWriteBytes), Codes.MAX_FRAME_SIZE))
                    PhoneHeldDryRunOutcome.LOCAL_FRAME_FITS else PhoneHeldDryRunOutcome.FRAME_TOO_LARGE
                PhoneHeldDryRunResult(outcome, after, frame.size)
            }
        } finally {
            frame.fill(0)
        }
    }

    private fun failedBuild(outcome: PhoneHeldDryRunOutcome): PhoneHeldDryRunResult {
        val after = checkedSnapshot()
        return PhoneHeldDryRunResult(
            if (after.availability == PhoneHeldAvailability.ACTIVE) outcome else PhoneHeldDryRunOutcome.UNAVAILABLE,
            after,
        )
    }

    private fun checkedSnapshot(): PhoneHeldResearchSnapshot {
        val bound = binding ?: return snapshot(inactiveReason)
        val current = context()
        val reason = gate(current) ?: if (!matches(bound, current)) PhoneHeldAvailability.CONNECTION_CHANGED else null
        if (reason != null) {
            revokeLocked(reason)
            return snapshot(reason)
        }
        return snapshot(PhoneHeldAvailability.ACTIVE, current, bound)
    }

    private fun gate(current: PhoneHeldResearchContext): PhoneHeldAvailability? {
        val lease = (current.transport as? PassiveBleTransport)?.passiveBleConnection
        return when {
            current.storage?.active != true -> PhoneHeldAvailability.VAULT_UNAVAILABLE
            !current.serviceReady -> PhoneHeldAvailability.SERVICE_UNAVAILABLE
            current.transport == null -> PhoneHeldAvailability.NO_RADIO
            current.transport.state.value != TransportState.Connected -> PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED
            !current.engineReady -> PhoneHeldAvailability.ENGINE_NOT_READY
            current.transport !is PassiveBleTransport -> PhoneHeldAvailability.UNSUPPORTED_LINK
            lease?.active != true -> PhoneHeldAvailability.CAPACITY_UNAVAILABLE
            // The smallest zero-hop DM is 22 packet bytes plus command and priority.
            lease.maxWriteBytes < 24 -> PhoneHeldAvailability.CAPACITY_UNAVAILABLE
            else -> null
        }
    }

    private fun matches(bound: Binding, current: PhoneHeldResearchContext): Boolean =
        current.storage === bound.storage && current.storage.generation == bound.storage.generation &&
            current.connectionGeneration == bound.generation && current.transport === bound.transport &&
            (current.transport as? PassiveBleTransport)?.passiveBleConnection === bound.lease && bound.lease.active

    private fun snapshot(
        reason: PhoneHeldAvailability,
        current: PhoneHeldResearchContext? = null,
        bound: Binding? = null,
    ) = PhoneHeldResearchSnapshot(
        reason, bound?.identity?.publicKey, bound?.storage?.generation, bound?.generation,
        bound?.lease?.maxWriteBytes, current?.firmwareVersion, current?.boardName,
    )

    private fun revokeLocked(reason: PhoneHeldAvailability) {
        val previous = binding
        binding = null
        if (previous != null || inactiveReason != PhoneHeldAvailability.DISABLED || reason == PhoneHeldAvailability.REVOKED) {
            inactiveReason = reason
        }
        previous?.registration?.close()
        previous?.identity?.revoke()
    }
}
