package io.github.thatsfguy.meshcore.protocol

import io.github.thatsfguy.meshcore.crypto.CryptoProvider
import io.github.thatsfguy.meshcore.util.MAX_DISPLAY_NAME_BYTES
import io.github.thatsfguy.meshcore.util.sanitizeDisplayName
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** A complete standard packet minted by the opt-in phone identity, never arbitrary caller bytes. */
sealed class PhoneHeldPacket {
    internal abstract fun encodedBytes(): ByteArray
}

/** Immutable, public, signed zero-hop chat-node advertisement. */
class PhoneHeldAdvertPacket private constructor(private val encoded: ByteArray) : PhoneHeldPacket() {
    internal override fun encodedBytes(): ByteArray = encoded.copyOf()

    companion object {
        // Only a typed, validated standard advert can acquire this capability.
        internal fun build(
            crypto: CryptoProvider,
            seed: ByteArray,
            name: String,
            timestamp: Long,
        ): PhoneHeldAdvertPacket {
            require(timestamp in 0..0xFFFF_FFFFL) { "timestamp must fit an unsigned 32-bit second count" }
            require(name.length in 1..MAX_DISPLAY_NAME_BYTES) { "advert name is too long or empty" }
            require(name.isNotBlank()) { "advert name must not be blank" }
            require(name.none { it in "[]\\:,?*" }) {
                "advert name contains unsupported characters"
            }
            val nameBytes = name.encodeToByteArray()
            require(nameBytes.decodeToString() == name) { "advert name contains invalid Unicode" }
            require(nameBytes.size in 1..MAX_DISPLAY_NAME_BYTES) {
                "advert name must contain 1 to $MAX_DISPLAY_NAME_BYTES UTF-8 bytes"
            }
            require(sanitizeDisplayName(name) == name) { "advert name would change when displayed" }
            // MeshCore a2921870: MAX_ADVERT_DATA_SIZE=32; no terminating NUL.
            // AdvertDataBuilder emits chat type 1 | name flag 0x80, with no location/features.
            val payload = Advert.build(
                crypto, seed, timestamp,
                Advert.buildAppData(Codes.ADV_TYPE_CHAT, name, null, null),
            )
            check(payload.size == 101 + nameBytes.size && Advert.verifySignature(crypto, payload)) {
                "could not produce a valid signed phone advert"
            }
            // Mesh::createAdvert + sendZeroHop: v0, ADVERT(4), DIRECT(2), zero path.
            return PhoneHeldAdvertPacket(byteArrayOf(0x12, 0x00) + payload)
        }
    }
}

/**
 * Deliberately opt-in, fresh, session-only software identity for the research proof.
 *
 * No seed import/export, persistence, radio-key import or arbitrary signing surface exists here.
 * The trusted platform [CryptoProvider] generates/uses the seed in process memory; this is not
 * a hardware-nonexportable key or a phone-compromise guarantee. Call [revoke] explicitly when
 * the owning session ends. Process death loses the identity. JVM/native copies made by crypto
 * cannot be guaranteed erased by the best-effort array clearing here.
 *
 * Revocation and cryptographic operations serialize. Previously minted public adverts and
 * ciphertext remain public packet data; revocation cannot retract copies already handed out.
 * The latest 128 distinct outbound or accepted inbound DMs are remembered in this session
 * to reject exact replays and address-swapped reflections. Eviction or process death loses
 * that protection; the legacy MAC still cannot establish sender direction or freshness.
 * This object does not attach to a radio, send a frame, or enable a product mode.
 */
class PhoneHeldIdentitySession private constructor(
    private val crypto: CryptoProvider,
    private var seed: ByteArray?,
    private val identityPublicKey: ByteArray,
) {
    private val monitor = SynchronizedObject()
    private val seenDirectMessages = ArrayDeque<ByteArray>(DM_HISTORY_LIMIT)

    /** Public information only; callers cannot mutate the session's identity. */
    val publicKey: ByteArray get() = identityPublicKey.copyOf()

    fun buildZeroHopAdvert(name: String, timestamp: Long): PhoneHeldAdvertPacket = synchronized(monitor) {
        PhoneHeldAdvertPacket.build(crypto, activeSeed(), name, timestamp)
    }

    /** The peer's full public key must have been authenticated by the caller. */
    fun buildZeroHopDirectMessage(
        authenticatedPeerPublicKey: ByteArray,
        text: String,
        timestamp: Long,
        attempt: Int = 0,
    ): PhoneHeldDirectMessagePacket = synchronized(monitor) {
        val active = activeSeed()
        require(authenticatedPeerPublicKey.size == 32) { "A full authenticated peer key is required" }
        val peer = authenticatedPeerPublicKey.copyOf()
        val packet = PhoneHeldDirectMessagePacket.encrypt(
            crypto, active, identityPublicKey, peer, text, timestamp, attempt,
        )
        rememberDirectMessage(directMessageFingerprint(peer, packet.encodedBytes()))
        packet
    }

    /** Malformed, unauthenticated or recently seen packets return null; a revoked session throws. */
    fun decryptZeroHopDirectMessage(
        authenticatedPeerPublicKey: ByteArray,
        encodedPacket: ByteArray,
    ): PhoneHeldDirectMessage? = synchronized(monitor) {
        val active = activeSeed()
        // Bound all caller-controlled copies before hashing or invoking the codec.
        if (authenticatedPeerPublicKey.size != 32 ||
            encodedPacket.size !in PHONE_HELD_DM_MIN_PACKET_BYTES..PHONE_HELD_DM_MAX_PACKET_BYTES ||
            (encodedPacket.size - PHONE_HELD_DM_PREFIX_BYTES) % 16 != 0
        ) return@synchronized null
        val peer = authenticatedPeerPublicKey.copyOf()
        val packet = encodedPacket.copyOf()
        val fingerprint = try {
            directMessageFingerprint(peer, packet)
        } catch (_: Exception) {
            return@synchronized null
        }
        if (seenDirectMessages.any { it.contentEquals(fingerprint) }) {
            fingerprint.fill(0)
            return@synchronized null
        }
        val message = PhoneHeldDirectMessages.decrypt(crypto, active, identityPublicKey, peer, packet)
        if (message == null) fingerprint.fill(0) else rememberDirectMessage(fingerprint)
        message
    }

    /** Idempotent; prevents further crypto operations and best-effort clears the owned seed. */
    fun revoke() = synchronized(monitor) {
        seed?.fill(0)
        seed = null
        seenDirectMessages.forEach { it.fill(0) }
        seenDirectMessages.clear()
    }

    private fun activeSeed(): ByteArray = checkNotNull(seed) { "phone identity session is revoked" }

    /** Fixed full-key prefix plus MAC/ciphertext; swappable outer addresses are excluded. */
    private fun directMessageFingerprint(peer: ByteArray, packet: ByteArray): ByteArray {
        val input = ByteArray(32 + packet.size - PHONE_HELD_DM_AUTHENTICATED_BODY_OFFSET)
        peer.copyInto(input)
        packet.copyInto(input, destinationOffset = 32, startIndex = PHONE_HELD_DM_AUTHENTICATED_BODY_OFFSET)
        return crypto.sha256(input).also {
            check(it.size == 32) { "Unexpected fingerprint size" }
        }
    }

    /** Called only under monitor, after successful encryption or complete authenticated parsing. */
    private fun rememberDirectMessage(fingerprint: ByteArray) {
        // Repeated outbound builds do not extend an entry's FIFO lifetime.
        if (seenDirectMessages.any { it.contentEquals(fingerprint) }) {
            fingerprint.fill(0)
            return
        }
        if (seenDirectMessages.size == DM_HISTORY_LIMIT) seenDirectMessages.removeFirst().fill(0)
        seenDirectMessages.addLast(fingerprint)
    }

    companion object {
        private const val DM_HISTORY_LIMIT = 128

        /** Disabled by default; only a new CSPRNG identity can enter this session. */
        internal fun createOptIn(crypto: CryptoProvider, optedIn: Boolean = false): PhoneHeldIdentitySession {
            require(optedIn) { "phone-held identity research requires explicit opt-in" }
            repeat(128) {
                val generated = crypto.generateEd25519Seed()
                // Own a copy and drop the RNG's temporary, including malformed returns.
                val candidate = try {
                    require(generated.size == 32) { "platform returned an invalid Ed25519 seed" }
                    generated.copyOf()
                } finally {
                    generated.fill(0)
                }
                var retained = false
                try {
                    val pub = crypto.ed25519PublicKey(candidate)
                    check(pub.size == 32) { "platform returned an invalid Ed25519 public key" }
                    // Firmware LocalIdentity::validatePrivateKey reserves these first-byte hashes.
                    if (pub[0] != 0.toByte() && pub[0] != 0xFF.toByte()) {
                        val session = PhoneHeldIdentitySession(crypto, candidate, pub.copyOf())
                        retained = true
                        return session
                    }
                } finally {
                    if (!retained) candidate.fill(0)
                }
            }
            error("could not generate an acceptable phone identity")
        }
    }
}
