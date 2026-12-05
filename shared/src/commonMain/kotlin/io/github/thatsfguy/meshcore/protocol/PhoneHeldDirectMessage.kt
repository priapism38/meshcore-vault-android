package io.github.thatsfguy.meshcore.protocol

import io.github.thatsfguy.meshcore.crypto.CryptoProvider

/**
 * A complete legacy (payload version 0) TXT_MSG packet produced on the phone.
 * Constructed only by encryption, with direct routing, no path, and attempt 0.
 * It contains ciphertext, never an identity seed or a derived shared secret.
 */
class PhoneHeldDirectMessagePacket private constructor(
    private val packet: ByteArray,
) : PhoneHeldPacket() {
    internal override fun encodedBytes(): ByteArray = packet.copyOf()

    companion object {
        /** UTF-8 bytes, not characters. No truncation or alternate send path. */
        const val MAX_TEXT_BYTES = 155

        internal fun encrypt(
            crypto: CryptoProvider,
            seed: ByteArray,
            publicKey: ByteArray,
            authenticatedPeerPublicKey: ByteArray,
            text: String,
            timestamp: Long,
            attempt: Int,
        ): PhoneHeldDirectMessagePacket {
            check(crypto.supportsMeshCoreKeyAgreement) { "MeshCore key agreement is unavailable" }
            require(timestamp in 0..0xffff_ffffL) { "timestamp must be an unsigned 32-bit value" }
            require(attempt == 0) { "Only attempt 0 is supported" }
            require(seed.size == 32 && publicKey.size == 32) { "Invalid local identity" }
            require(authenticatedPeerPublicKey.size == 32) { "A full authenticated peer key is required" }
            require(text.length <= MAX_TEXT_BYTES && text.none { it.code < 0x20 && it !in "\t\n\r" }) {
                "Unsupported message text"
            }
            val peer = authenticatedPeerPublicKey.copyOf()
            val textBytes = text.encodeToByteArray(throwOnInvalidSequence = true)
            var shared: ByteArray? = null
            var aesKey: ByteArray? = null
            var padded: ByteArray? = null
            var ciphertext: ByteArray? = null
            var mac: ByteArray? = null
            try {
                require(textBytes.size <= MAX_TEXT_BYTES) { "Message exceeds the UTF-8 byte limit" }
                val secret = crypto.meshCoreSharedSecret(seed, peer)
                    ?: throw IllegalArgumentException("Invalid peer key or unavailable key agreement")
                shared = secret
                require(secret.size == 32 && secret.any { it != 0.toByte() }) { "Invalid shared secret" }
                val key = secret.copyOfRange(0, 16)
                aesKey = key
                // No terminator/extra block when already aligned, matching
                // BaseChatMesh::composeMsgPacket and Utils::encrypt.
                val plain = ByteArray(((5 + textBytes.size + 15) / 16) * 16)
                padded = plain
                for (i in 0..3) plain[i] = (timestamp ushr (8 * i)).toByte()
                plain[4] = 0 // TXT_TYPE_PLAIN << 2 | attempt 0
                textBytes.copyInto(plain, destinationOffset = 5)
                val encrypted = crypto.aesEcbEncrypt(key, plain)
                ciphertext = encrypted
                check(encrypted.size == plain.size) { "Unexpected ciphertext size" }
                val tag = crypto.hmacSha256(secret, encrypted)
                mac = tag
                check(tag.size == 32) { "Unexpected HMAC size" }
                val raw = ByteArray(PHONE_HELD_DM_PREFIX_BYTES + encrypted.size)
                raw[0] = ZERO_HOP_DM_HEADER.toByte()
                raw[1] = 0 // one-byte path hashes, zero hops
                raw[2] = peer[0] // MeshCore identity hash is the public-key prefix
                raw[3] = publicKey[0]
                raw[4] = tag[0]
                raw[5] = tag[1]
                encrypted.copyInto(raw, destinationOffset = PHONE_HELD_DM_PREFIX_BYTES)
                check(raw.size <= PHONE_HELD_DM_MAX_PACKET_BYTES) { "Encoded packet exceeds the bounded transport" }
                return PhoneHeldDirectMessagePacket(raw)
            } finally {
                textBytes.fill(0)
                shared?.fill(0)
                aesKey?.fill(0)
                padded?.fill(0)
                ciphertext?.fill(0)
                mac?.fill(0)
            }
        }
    }
}

/**
 * Text verified with MeshCore's legacy two-byte shared-secret MAC and a caller-
 * supplied authenticated full peer key. The symmetric MAC covers ciphertext
 * only: outer addresses can be swapped to reflect one's own ciphertext, so
 * this result cannot prove sender direction. The timestamp is an untrusted clock;
 * the wire codec itself provides no freshness, replay protection, ACKs or retries.
 * [PhoneHeldIdentitySession] adds bounded, process-local duplicate/reflection rejection.
 * Static-key MeshCore DMs retain their short-MAC and forward-secrecy limitations.
 */
data class PhoneHeldDirectMessage(val timestamp: Long, val text: String) {
    override fun toString(): String = "PhoneHeldDirectMessage(<redacted>)"
}

/** Session-internal operations: the session owns, locks and revokes the seed. */
internal object PhoneHeldDirectMessages {
    /** Null on unsupported platforms, wrong envelopes, malformed text, or MAC failure. */
    fun decrypt(
        crypto: CryptoProvider,
        seed: ByteArray,
        publicKey: ByteArray,
        authenticatedPeerPublicKey: ByteArray,
        encodedPacket: ByteArray,
    ): PhoneHeldDirectMessage? {
        if (!crypto.supportsMeshCoreKeyAgreement || seed.size != 32 || publicKey.size != 32 ||
            authenticatedPeerPublicKey.size != 32
        ) return null
        if (encodedPacket.size !in PHONE_HELD_DM_MIN_PACKET_BYTES..PHONE_HELD_DM_MAX_PACKET_BYTES ||
            (encodedPacket.size - PHONE_HELD_DM_PREFIX_BYTES) % 16 != 0
        ) return null
        val raw = encodedPacket.copyOf()
        val peer = authenticatedPeerPublicKey.copyOf()
        // Exact envelope checks: v0, TXT_MSG, direct, canonical empty path.
        // Never infer a peer's full key from the unauthenticated one-byte hash.
        if (raw[0].toInt() != ZERO_HOP_DM_HEADER || raw[1] != 0.toByte() ||
            raw[2] != publicKey[0] || raw[3] != peer[0]
        ) return null
        val ciphertext = raw.copyOfRange(PHONE_HELD_DM_PREFIX_BYTES, raw.size)
        var shared: ByteArray? = null
        var aesKey: ByteArray? = null
        var mac: ByteArray? = null
        var plaintext: ByteArray? = null
        return try {
            val secret = crypto.meshCoreSharedSecret(seed, peer) ?: return null
            shared = secret
            if (secret.size != 32 || secret.all { it == 0.toByte() }) return null
            val tag = crypto.hmacSha256(secret, ciphertext)
            mac = tag
            if (tag.size != 32) return null
            var difference = 0
            for (i in 0..1) difference = difference or (tag[i].toInt() xor raw[4 + i].toInt())
            if (difference != 0) return null // Authenticate before any decryption.
            val key = secret.copyOfRange(0, 16)
            aesKey = key
            val plain = crypto.aesEcbDecrypt(key, ciphertext)
            plaintext = plain
            if (plain.size != ciphertext.size || plain[4] != 0.toByte()) return null
            // Legacy zero padding only; a full last block needs no terminator.
            // Reject hidden tails, extended attempts, and extra all-zero blocks.
            var end = 5
            while (end < plain.size && plain[end] != 0.toByte()) {
                // Firmware UTF8Helpers.h permits TAB/LF/CR, and also DEL.
                val byte = plain[end].toInt() and 0xff
                if (byte < 0x20 && byte != 9 && byte != 10 && byte != 13) return null
                end++
            }
            if (plain.size - end >= 16 || (end until plain.size).any { plain[it] != 0.toByte() }) return null
            if (end - 5 > PhoneHeldDirectMessagePacket.MAX_TEXT_BYTES) return null
            val text = plain.decodeToString(startIndex = 5, endIndex = end, throwOnInvalidSequence = true)
            var timestamp = 0L
            for (i in 0..3) timestamp = timestamp or ((plain[i].toLong() and 0xff) shl (8 * i))
            PhoneHeldDirectMessage(timestamp, text)
        } catch (_: Exception) {
            null
        } finally {
            shared?.fill(0)
            aesKey?.fill(0)
            mac?.fill(0)
            plaintext?.fill(0)
        }
    }
}

private const val ZERO_HOP_DM_HEADER = 0x0a // v0 | TXT_MSG (2 << 2) | direct (2)
internal const val PHONE_HELD_DM_AUTHENTICATED_BODY_OFFSET = 4 // MAC x2, then ciphertext
internal const val PHONE_HELD_DM_PREFIX_BYTES = 6 // header, path length, dest, src, MAC x2
internal const val PHONE_HELD_DM_MIN_PACKET_BYTES = PHONE_HELD_DM_PREFIX_BYTES + 16
// 5+155 plaintext bytes -> 160 ciphertext -> 166 raw -> 169 raw-RX bytes.
// Fits both wrappers under the fork's conservative 172-byte frame allowance.
internal const val PHONE_HELD_DM_MAX_PACKET_BYTES = 166
