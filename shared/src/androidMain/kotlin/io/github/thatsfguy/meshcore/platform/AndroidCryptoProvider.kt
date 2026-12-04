package io.github.thatsfguy.meshcore.platform

import io.github.thatsfguy.meshcore.crypto.CryptoProvider
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.math.ec.rfc7748.X25519
import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Android implementation of [CryptoProvider]. JCA for SHA-2, HMAC and
 * AES-ECB; Bouncy Castle for Ed25519 (same split as the sibling
 * reticulum-mobile-app's AndroidCryptoProvider).
 *
 * AES-ECB (no padding) exists solely because the MeshCore wire protocol
 * mandates it. It is not suitable for new storage or messaging formats.
 */
class AndroidCryptoProvider : CryptoProvider {

    private val random = SecureRandom()

    override fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    override fun sha512(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-512").digest(data)

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    override fun aesEcbDecrypt(key16: ByteArray, ciphertext: ByteArray): ByteArray {
        require(key16.size == 16) { "AES-128 key must be 16 bytes, got ${key16.size}" }
        require(ciphertext.size % 16 == 0) { "ECB ciphertext must be block-aligned" }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key16, "AES"))
        return cipher.doFinal(ciphertext)
    }

    override fun aesEcbEncrypt(key16: ByteArray, plaintext: ByteArray): ByteArray {
        require(key16.size == 16) { "AES-128 key must be 16 bytes, got ${key16.size}" }
        require(plaintext.size % 16 == 0) { "ECB plaintext must be block-aligned" }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"))
        return cipher.doFinal(plaintext)
    }

    override val supportsMeshCoreKeyAgreement: Boolean get() = true

    override fun meshCoreSharedSecret(seed: ByteArray, peerPublicKey: ByteArray): ByteArray? {
        if (seed.size != 32 || peerPublicKey.size != 32) return null
        // Snapshot public input so validation and conversion see the same key.
        val peer = peerPublicKey.copyOf()
        val scalar = ByteArray(32)
        val shared = ByteArray(32)
        var expanded: ByteArray? = null
        var accepted = false
        try {
            // BC checks canonical encoding, curve membership, non-identity
            // and prime subgroup membership. Conversion alone is insufficient.
            if (!Ed25519.validatePublicKeyFull(peer, 0)) return null

            // Public field arithmetic only: u = (1 + y) / (1 - y) mod p.
            // The sign bit encodes x and is not part of y.
            peer[31] = (peer[31].toInt() and 0x7f).toByte()
            val y = BigInteger(1, peer.reversedArray())
            val denominator = BigInteger.ONE.subtract(y).mod(CURVE25519_P)
            if (denominator == BigInteger.ZERO) return null
            val u = BigInteger.ONE.add(y).multiply(denominator.modInverse(CURVE25519_P))
                .mod(CURVE25519_P)
            val publicU = ByteArray(32)
            val bigEndianU = u.toByteArray()
            for (i in publicU.indices) {
                val source = bigEndianU.lastIndex - i
                if (source >= 0) publicU[i] = bigEndianU[source]
            }

            val digest = sha512(seed)
            expanded = digest
            digest.copyInto(scalar, endIndex = 32)
            X25519.clampPrivateKey(scalar)
            if (!X25519.calculateAgreement(scalar, 0, publicU, 0, shared, 0)) return null
            // calculateAgreement already rejects zero; keep this explicit at
            // the protocol boundary if the provider implementation changes.
            if (shared.all { it == 0.toByte() }) return null
            accepted = true
            return shared
        } catch (_: Exception) {
            return null
        } finally {
            expanded?.fill(0)
            scalar.fill(0)
            if (!accepted) shared.fill(0)
            // JVM/provider-internal copies cannot be reliably erased here.
        }
    }

    override fun generateEd25519Seed(): ByteArray =
        Ed25519PrivateKeyParameters(random).encoded

    override fun ed25519PublicKey(seed: ByteArray): ByteArray =
        Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded

    override fun ed25519Sign(message: ByteArray, seed: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(seed, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    override fun ed25519Verify(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        return try {
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            verifier.update(message, 0, message.size)
            verifier.verifySignature(signature)
        } catch (_: Exception) {
            false
        }
    }

    override fun randomBytes(length: Int): ByteArray {
        val out = ByteArray(length)
        random.nextBytes(out)
        return out
    }

    override fun aesGcmSeal(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(key32.size == 32) { "AES-256 key must be 32 bytes, got ${key32.size}" }
        require(nonce12.size == GCM_NONCE_LEN) { "GCM nonce must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key32, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce12),
        )
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    override fun aesGcmOpen(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? {
        if (key32.size != 32 || nonce12.size != GCM_NONCE_LEN) return null
        if (ciphertextAndTag.size < GCM_TAG_BITS / 8) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key32, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, nonce12),
            )
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            cipher.doFinal(ciphertextAndTag)
            // A bad tag throws AEADBadTagException; a wrong passphrase and
            // a tampered file are the same answer to the caller — null.
        }.getOrNull()
    }

    private companion object {
        val CURVE25519_P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        const val GCM_NONCE_LEN = 12
        const val GCM_TAG_BITS = 128
    }
}

/** Convenience factory. */
fun androidCryptoProvider(): CryptoProvider = AndroidCryptoProvider()
