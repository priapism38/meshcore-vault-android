package io.github.thatsfguy.meshcore.protocol

import io.github.thatsfguy.meshcore.crypto.CryptoProvider
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneHeldDirectMessageTest {
    private val crypto = AndroidCryptoProvider()

    private fun session(seed: String, provider: CryptoProvider = crypto): PhoneHeldIdentitySession =
        PhoneHeldIdentitySession.createOptIn(object : CryptoProvider by provider {
            override fun generateEd25519Seed(): ByteArray = hex(seed)
        }, optedIn = true)

    @Test
    fun agreementMatchesIndependentOpenSslAndFirmwareVectors() {
        // Node v24.17.0 / OpenSSL 3.5.7 oracle. Ed PKCS8 prefix:
        // 302e020100300506032b657004220420 || seed. X25519 PKCS8 prefix:
        // 302e020100300506032b656e04220420 || clamped SHA512(seed)[0..31].
        // crypto.createPublicKey(xPrivate) supplies each X25519 public key:
        // the oracle never uses our Edwards-to-Montgomery conversion.
        // crypto.diffieHellman({privateKey:xAlice, publicKey:xBobPublic}).
        assertContentEquals(hex(ALICE_PUBLIC), crypto.ed25519PublicKey(hex(ALICE_SEED)))
        assertContentEquals(hex(BOB_PUBLIC), crypto.ed25519PublicKey(hex(BOB_SEED)))
        assertContentEquals(hex(SHARED), crypto.meshCoreSharedSecret(hex(ALICE_SEED), hex(BOB_PUBLIC)))
        assertContentEquals(hex(SHARED), crypto.meshCoreSharedSecret(hex(BOB_SEED), hex(ALICE_PUBLIC)))
        // MeshCore a2921870 Identity.cpp test_client_prv first scalar half:
        // 7065e18fd9fabb70c1ed90dca19907de698c88b709ea146eafd93d9b830c7b60.
        // Oracle uses this X25519 private scalar and Alice's independent X pub.
        assertContentEquals(
            hex("5d8f7593be6f36fea3ceb0cc306b6cec8342fd91d3d1e08bee90d424b0b98a15"),
            crypto.meshCoreSharedSecret(
                hex(ALICE_SEED),
                hex("1ec77175b0918ed206f9ae04ec136d6d5d4315bb26305427f645b492e9350c10"),
            ),
        )
    }

    @Test
    fun noncanonicalInvalidAndNonPrimeSubgroupPeersAreRejected() {
        for (peer in invalidPeers()) {
            assertNull(crypto.meshCoreSharedSecret(hex(ALICE_SEED), peer), peer.toList().toString())
        }
        assertNull(crypto.meshCoreSharedSecret(ByteArray(31), hex(BOB_PUBLIC)))
        assertNull(crypto.meshCoreSharedSecret(ByteArray(33), hex(BOB_PUBLIC)))
        val alice = session(ALICE_SEED)
        val bob = session(BOB_SEED)
        try {
            for (peer in invalidPeers()) {
                assertFailsWith<IllegalArgumentException> {
                    alice.buildZeroHopDirectMessage(peer, "short", 1)
                }
                val incoming = hex(ALICE_TO_BOB)
                if (peer.isNotEmpty()) incoming[3] = peer[0]
                assertNull(bob.decryptZeroHopDirectMessage(peer, incoming))
            }
        } finally {
            alice.revoke()
            bob.revoke()
        }
    }

    @Test
    fun keyAgreementUsesASnapshotOfTheCallersPeerAndPacket() {
        val bobKey = hex(BOB_PUBLIC)
        val reply = hex(BOB_TO_ALICE)
        val provider = object : CryptoProvider by crypto {
            override fun meshCoreSharedSecret(seed: ByteArray, peerPublicKey: ByteArray): ByteArray? {
                // Deterministically mutate the original buffers after the call has started.
                bobKey.fill(0)
                reply.fill(0)
                return crypto.meshCoreSharedSecret(seed, peerPublicKey)
            }
        }
        val alice = session(ALICE_SEED, provider)
        try {
            val outbound = alice.buildZeroHopDirectMessage(bobKey, "hello MeshCore 🔐", 0x01020304)
            assertContentEquals(hex(ALICE_TO_BOB), outbound.encodedBytes())

            hex(BOB_PUBLIC).copyInto(bobKey)
            hex(BOB_TO_ALICE).copyInto(reply)
            val decoded = assertNotNull(alice.decryptZeroHopDirectMessage(bobKey, reply))
            assertEquals("reply ✓", decoded.text)
        } finally {
            alice.revoke()
        }
    }

    @Test
    fun canonicalTxAndRxMatchIndependentOpenSslPacketsAndCompanionFrames() {
        // Plain TX = 0403020100 || UTF8("hello MeshCore 🔐"), padded with
        // zeroes to 32 bytes. OpenSSL AES-128-ECB, autoPadding=false,
        // key=shared[0..15]; HMAC-SHA256(shared,ciphertext)[0..1] = 4200.
        // Raw = 0a 00 || receiver[0] || sender[0] || MAC || ciphertext.
        val alice = session(ALICE_SEED)
        val bob = session(BOB_SEED)
        try {
            val outbound = alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "hello MeshCore 🔐", 0x01020304)
            assertContentEquals(hex(ALICE_TO_BOB), outbound.encodedBytes())
            assertContentEquals(
                hex("4101" + ALICE_TO_BOB),
                PhoneHeldRadioFrames.prepareSend(outbound, maxWriteBytes = 172),
            )
            val received = assertNotNull(PhoneHeldRadioFrames.readReceived(
                hex("88f8c4" + ALICE_TO_BOB), maxNotifyBytes = 172,
            ))
            assertEquals(-2.0, received.snr)
            assertEquals(-60, received.rssi)
            val decoded = assertNotNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), received.packet))
            assertEquals(PhoneHeldDirectMessage(0x01020304, "hello MeshCore 🔐"), decoded)
            // Reverse oracle vector also covers an unsigned timestamp's high bit.
            val reply = bob.buildZeroHopDirectMessage(hex(ALICE_PUBLIC), "reply ✓", 0xffff_ffffL)
            assertContentEquals(hex(BOB_TO_ALICE), reply.encodedBytes())
            assertEquals(
                PhoneHeldDirectMessage(0xffff_ffffL, "reply ✓"),
                alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)),
            )
            outbound.encodedBytes().fill(0)
            assertContentEquals(hex(ALICE_TO_BOB), outbound.encodedBytes())
            assertFalse(decoded.toString().contains("hello"))
        } finally {
            alice.revoke()
            bob.revoke()
        }
    }

    @Test
    fun byteCapacityHandlesUtf8AndBlockBoundariesWithoutTruncation() {
        val alice = session(ALICE_SEED)
        val bob = session(BOB_SEED)
        try {
            val accepted = listOf("", "x", "x".repeat(11), "x".repeat(12), "x".repeat(155),
                "é".repeat(77) + "x", "🔐".repeat(38) + "abc", "tab\tline\nreturn\rDEL\u007f")
            for (text in accepted) {
                val packet = alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), text, 0)
                val raw = packet.encodedBytes()
                assertEquals(6 + ((5 + text.encodeToByteArray().size + 15) / 16) * 16, raw.size)
                assertEquals(PhoneHeldDirectMessage(0, text), bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), raw))
            }
            val max = alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "x".repeat(155), 1)
            assertEquals(166, max.encodedBytes().size)
            assertEquals(168, PhoneHeldRadioFrames.prepareSend(max, maxWriteBytes = 168).size)
            assertFailsWith<IllegalArgumentException> {
                PhoneHeldRadioFrames.prepareSend(max, maxWriteBytes = 167)
            }
            assertNotNull(PhoneHeldRadioFrames.readReceived(
                byteArrayOf(0x88.toByte(), 0, 0) + max.encodedBytes(), maxNotifyBytes = 169,
            ))
            assertNull(PhoneHeldRadioFrames.readReceived(
                byteArrayOf(0x88.toByte(), 0, 0) + max.encodedBytes(), maxNotifyBytes = 168,
            ))
            for (text in listOf("x".repeat(156), "é".repeat(78), "🔐".repeat(39), "nul\u0000tail", "\ud800")) {
                assertFails { alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), text, 1) }
            }
            for (control in 1 until 0x20) {
                if (control == 9 || control == 10 || control == 13) continue
                assertFailsWith<IllegalArgumentException> {
                    alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "a${control.toChar()}b", 1)
                }
            }
        } finally {
            alice.revoke()
            bob.revoke()
        }
    }

    @Test
    fun unsupportedAttemptsTimestampsAndPlatformsFailClosed() {
        val alice = session(ALICE_SEED)
        try {
            for (attempt in listOf(-1, 1, 2, 3, 4, 255, Int.MAX_VALUE)) {
                assertFailsWith<IllegalArgumentException> {
                    alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "text", 1, attempt)
                }
            }
            for (timestamp in listOf(-1L, 0x1_0000_0000L, Long.MAX_VALUE)) {
                assertFailsWith<IllegalArgumentException> {
                    alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "text", timestamp)
                }
            }
        } finally {
            alice.revoke()
        }
        val unsupported = object : CryptoProvider by crypto {
            override val supportsMeshCoreKeyAgreement: Boolean get() = false
            override fun meshCoreSharedSecret(seed: ByteArray, peerPublicKey: ByteArray): ByteArray? =
                error("Unsupported codec must not invoke key agreement")
        }
        val disabled = session(ALICE_SEED, unsupported)
        try {
            assertFailsWith<IllegalStateException> {
                disabled.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "text", 1)
            }
            assertNull(disabled.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
        } finally {
            disabled.revoke()
        }
    }

    @Test
    fun wrongHashesTypesVersionsRoutesPathsSizesAndTamperingAreRejected() {
        val bob = session(BOB_SEED)
        try {
            val raw = hex(ALICE_TO_BOB)
            val wrongHeaders = listOf(0x08, 0x09, 0x0b, 0x12, 0x0e, 0x4a, 0x8a, 0xca)
            for (header in wrongHeaders) {
                assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), raw.copyOf().also { it[0] = header.toByte() }))
            }
            // Noncanonical zero-hop widths as well as actual/ragged paths.
            for (path in listOf(1, 0x40, 0x80, 0xc0, 0xff)) {
                assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), raw.copyOf().also { it[1] = path.toByte() }))
            }
            for (position in 2 until raw.size) {
                val changed = raw.copyOf()
                changed[position] = (changed[position].toInt() xor 1).toByte()
                assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), changed), "tamper at $position")
            }
            for (length in listOf(0, 1, 2, 6, 21, 23, 37, 39, 167, 182, 10000)) {
                assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), raw.copyOf(length)))
            }
            // Valid unrelated Ed25519 public key with the SAME first byte 03.
            // A compact hash match cannot replace full-key agreement/MAC.
            assertNull(bob.decryptZeroHopDirectMessage(
                hex("039cc6f78de10517437082286798a3ce2e7ec4671f4a06db2e743fa3127aef6d"), raw,
            ))
        } finally {
            bob.revoke()
        }
    }

    @Test
    fun authenticatedMalformedPlaintextsAreRejected() {
        val bob = session(BOB_SEED)
        try {
            val plaintexts = mutableListOf<ByteArray>()
            for (flags in listOf(1, 2, 3, 4, 8, 255)) {
                plaintexts += plain(byteArrayOf('x'.code.toByte())).also { it[4] = flags.toByte() }
            }
            // Nonzero padding, an extended attempt tail, and nonminimal zero padding.
            plaintexts += plain(byteArrayOf(0x78, 0, 1))
            plaintexts += plain(byteArrayOf(0x78, 0, 4))
            plaintexts += plain(byteArrayOf(0x78), blocks = 3)
            // Invalid UTF-8: orphan continuation, overlong, surrogate, >U+10FFFF, truncated.
            for (bad in listOf("80", "c0af", "eda080", "f4908080", "e282")) plaintexts += plain(hex(bad))
            for (control in 1 until 0x20) {
                if (control == 9 || control == 10 || control == 13) continue
                plaintexts += plain(byteArrayOf('a'.code.toByte(), control.toByte(), 'b'.code.toByte()))
            }
            for (malformed in plaintexts) {
                assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), sealForBob(malformed)))
            }
            // Extra authenticated ciphertext blocks exceed the capacity, even if text is short.
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), sealForBob(plain(byteArrayOf(0x78), blocks = 11))))
        } finally {
            bob.revoke()
        }
    }

    @Test
    fun macIsVerifiedBeforeDecryptionAndMutableSecretsAreCleared() {
        val provider = TrackingCrypto()
        val alice = session(ALICE_SEED, provider)
        val bob = session(BOB_SEED, provider)
        try {
            alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "text", 1)
            provider.assertCleared()
            assertNotNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB)))
            provider.assertCleared()
            provider.decryptCalls = 0
            val tampered = hex(ALICE_TO_BOB).also { it[4] = (it[4].toInt() xor 1).toByte() }
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), tampered))
            assertEquals(0, provider.decryptCalls)
            provider.assertCleared()
            for (failure in listOf("encrypt", "hmac")) {
                provider.failAt = failure
                assertFails { alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "text", 1) }
                provider.assertCleared()
            }
            provider.failAt = "decrypt"
            val different = alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "different", 2)
            provider.assertCleared()
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), different.encodedBytes()))
            provider.assertCleared()
            provider.failAt = ""
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), sealForBob(plain(hex("c0af")))))
            provider.assertCleared()
        } finally {
            alice.revoke()
            bob.revoke()
        }
    }

    @Test
    fun malformedAgreementResultsAreClearedAndNeverUsed() {
        for (bad in listOf(ByteArray(32), ByteArray(31) { 1 }, ByteArray(33) { 1 })) {
            val provider = object : CryptoProvider by crypto {
                override fun meshCoreSharedSecret(seed: ByteArray, peerPublicKey: ByteArray): ByteArray = bad
                override fun aesEcbEncrypt(key16: ByteArray, plaintext: ByteArray): ByteArray = error("must not encrypt")
                override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = error("must not authenticate")
            }
            val alice = session(ALICE_SEED, provider)
            try {
                assertFailsWith<IllegalArgumentException> { alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "text", 1) }
                assertTrue(bad.all { it == 0.toByte() })
                bad.fill(1)
                if (bad.size == 32) bad.fill(0)
                assertNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
                assertTrue(bad.all { it == 0.toByte() })
            } finally {
                alice.revoke()
            }
        }
    }

    @Test
    fun revocationPreventsFutureDmOperationsButCannotRetractMintedCiphertext() {
        val alice = session(ALICE_SEED)
        val packet = alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "hello MeshCore 🔐", 0x01020304)
        alice.revoke()
        assertFailsWith<IllegalStateException> { alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "text", 1) }
        assertFailsWith<IllegalStateException> { alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)) }
        assertContentEquals(hex(ALICE_TO_BOB), packet.encodedBytes())
    }

    @Test
    fun addressSwappedReflectionOfMintedCiphertextIsRejected() {
        val alice = session(ALICE_SEED)
        try {
            val outbound = alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "hello MeshCore 🔐", 0x01020304)
            assertContentEquals(hex(ALICE_TO_BOB), outbound.encodedBytes())
            val reflected = reflectToAlice(outbound)
            repeat(2) { assertNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), reflected)) }
            // A distinct valid inbound message still succeeds and is then remembered.
            assertNotNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
            assertNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
        } finally {
            alice.revoke()
        }
    }

    @Test
    fun exactInboundReplayIsRejectedWithoutDecryptingAgain() {
        val provider = TrackingCrypto()
        val bob = session(BOB_SEED, provider)
        try {
            assertNotNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB)))
            assertEquals(1, provider.decryptCalls)
            repeat(2) { assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB))) }
            assertEquals(1, provider.decryptCalls)
            provider.assertCleared()
        } finally {
            bob.revoke()
        }
    }

    @Test
    fun simultaneousDuplicatesReleasePlaintextOnlyOnce() {
        val firstAgreementEntered = CountDownLatch(1)
        val releaseFirstAgreement = CountDownLatch(1)
        val agreementCalls = AtomicInteger()
        val provider = object : CryptoProvider by crypto {
            override fun meshCoreSharedSecret(seed: ByteArray, peerPublicKey: ByteArray): ByteArray? {
                if (agreementCalls.incrementAndGet() == 1) {
                    firstAgreementEntered.countDown()
                    check(releaseFirstAgreement.await(5, TimeUnit.SECONDS)) {
                        "timed out waiting to release the first agreement"
                    }
                }
                return crypto.meshCoreSharedSecret(seed, peerPublicKey)
            }
        }
        val bob = session(BOB_SEED, provider)
        val executor = Executors.newFixedThreadPool(2)
        val callersReady = CountDownLatch(2)
        try {
            val results = List(2) {
                executor.submit<PhoneHeldDirectMessage?> {
                    callersReady.countDown()
                    check(callersReady.await(5, TimeUnit.SECONDS)) { "duplicate caller was not ready" }
                    bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB))
                }
            }
            assertTrue(firstAgreementEntered.await(5, TimeUnit.SECONDS))
            releaseFirstAgreement.countDown()
            assertEquals(1, results.count { it.get(5, TimeUnit.SECONDS) != null })
            assertEquals(1, agreementCalls.get())
        } finally {
            releaseFirstAgreement.countDown()
            executor.shutdownNow()
            bob.revoke()
        }
    }

    @Test
    fun fingerprintProviderFailureIsFailClosedWithoutPoisoningHistory() {
        var failFingerprint = true
        val provider = object : CryptoProvider by crypto {
            override fun sha256(data: ByteArray): ByteArray {
                if (failFingerprint) throw IllegalStateException("simulated fingerprint failure")
                return crypto.sha256(data)
            }
        }
        val bob = session(BOB_SEED, provider)
        try {
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB)))
            failFingerprint = false
            assertNotNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB)))
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB)))
        } finally {
            bob.revoke()
        }
    }

    @Test
    fun fingerprintIncludesTheFullPeerKeyRatherThanItsAddressPrefix() {
        // Deliberately equal test agreement results isolate the cache's peer-key binding.
        // Both distinct, valid full public keys also share the same one-byte address.
        val otherPeer = hex("039cc6f78de10517437082286798a3ce2e7ec4671f4a06db2e743fa3127aef6d")
        val provider = object : CryptoProvider by crypto {
            override fun meshCoreSharedSecret(seed: ByteArray, peerPublicKey: ByteArray): ByteArray = hex(SHARED)
        }
        val bob = session(BOB_SEED, provider)
        try {
            assertNotNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB)))
            assertNotNull(bob.decryptZeroHopDirectMessage(otherPeer, hex(ALICE_TO_BOB)))
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), hex(ALICE_TO_BOB)))
            assertNull(bob.decryptZeroHopDirectMessage(otherPeer, hex(ALICE_TO_BOB)))
        } finally {
            bob.revoke()
        }
    }

    @Test
    fun inboundAndOutboundShareOne128EntryFifoWithoutDuplicateRefresh() {
        val alice = session(ALICE_SEED)
        try {
            assertNotNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
            val oldestOutbound = alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "cache", 0)
            for (timestamp in 1L..126L) alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "cache", timestamp)
            // 128 distinct entries: neither a replay nor a duplicate build refreshes FIFO order.
            assertNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
            alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "cache", 0)
            alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "cache", 127)
            assertNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), reflectToAlice(oldestOutbound)))
            // The 129th distinct entry evicted only the first inbound fingerprint.
            assertNotNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
            // Accepting that evicted inbound message in turn evicts the oldest outbound entry.
            assertNotNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), reflectToAlice(oldestOutbound)))
            assertNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), reflectToAlice(oldestOutbound)))
        } finally {
            alice.revoke()
        }
    }

    @Test
    fun malformedPacketsNeitherPoisonNorEvictTheReplayHistory() {
        val bob = session(BOB_SEED)
        try {
            val valid = hex(ALICE_TO_BOB)
            // Identical fingerprint, but invalid outer envelope: do not remember it.
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), valid.copyOf().also { it[0] = 0x12 }))
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), valid.copyOf().also { it[4] = 0 }))
            assertNotNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), valid))
            repeat(129) { index ->
                val malformed = plain(byteArrayOf('x'.code.toByte())).also {
                    it[0] = index.toByte()
                    it[4] = 1 // Valid MAC, unsupported attempt; complete plaintext parsing must fail.
                }
                assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), sealForBob(malformed)))
            }
            assertNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), valid))
            assertNotNull(bob.decryptZeroHopDirectMessage(hex(ALICE_PUBLIC), sealForBob(plain(byteArrayOf(0x78)))))
        } finally {
            bob.revoke()
        }
    }

    @Test
    fun revokeClearsRememberedFingerprintsAndDisablesReplayOperations() {
        val fingerprints = mutableListOf<ByteArray>()
        val provider = object : CryptoProvider by crypto {
            override fun sha256(data: ByteArray): ByteArray = crypto.sha256(data).also { fingerprints += it }
        }
        val alice = session(ALICE_SEED, provider)
        alice.buildZeroHopDirectMessage(hex(BOB_PUBLIC), "outbound", 1)
        assertNotNull(alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
        assertEquals(2, fingerprints.size)
        assertTrue(fingerprints.all { bytes -> bytes.any { it != 0.toByte() } })
        alice.revoke()
        alice.revoke()
        assertTrue(fingerprints.all { bytes -> bytes.all { it == 0.toByte() } })
        assertFailsWith<IllegalStateException> {
            alice.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE))
        }
        // A new session has no durable history, even if a test supplies the same seed.
        val restarted = session(ALICE_SEED)
        try {
            assertNotNull(restarted.decryptZeroHopDirectMessage(hex(BOB_PUBLIC), hex(BOB_TO_ALICE)))
        } finally {
            restarted.revoke()
        }
    }

    private fun reflectToAlice(packet: PhoneHeldDirectMessagePacket): ByteArray = packet.encodedBytes().also {
        it[2] = hex(ALICE_PUBLIC)[0]
        it[3] = hex(BOB_PUBLIC)[0]
    }

    private inner class TrackingCrypto : CryptoProvider by crypto {
        val ephemeral = mutableListOf<ByteArray>()
        var failAt = ""
        var decryptCalls = 0
        override fun meshCoreSharedSecret(seed: ByteArray, peerPublicKey: ByteArray): ByteArray? =
            crypto.meshCoreSharedSecret(seed, peerPublicKey)?.also { ephemeral += it }
        override fun aesEcbEncrypt(key16: ByteArray, plaintext: ByteArray): ByteArray {
            ephemeral += key16
            ephemeral += plaintext
            check(failAt != "encrypt")
            return crypto.aesEcbEncrypt(key16, plaintext)
        }
        override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            check(failAt != "hmac")
            return crypto.hmacSha256(key, data).also { ephemeral += it }
        }
        override fun aesEcbDecrypt(key16: ByteArray, ciphertext: ByteArray): ByteArray {
            decryptCalls++
            ephemeral += key16
            check(failAt != "decrypt")
            return crypto.aesEcbDecrypt(key16, ciphertext).also { ephemeral += it }
        }
        fun assertCleared() {
            assertTrue(ephemeral.isNotEmpty())
            for (bytes in ephemeral) assertTrue(bytes.all { it == 0.toByte() })
            ephemeral.clear()
        }
    }

    private fun plain(text: ByteArray, blocks: Int = (5 + text.size + 15) / 16): ByteArray =
        ByteArray(blocks * 16).also { it[0] = 1; text.copyInto(it, destinationOffset = 5) }

    /** Malformed plaintext fixtures have valid crypto so failures exercise parsing. */
    private fun sealForBob(plaintext: ByteArray): ByteArray {
        val ciphertext = crypto.aesEcbEncrypt(hex(SHARED).copyOfRange(0, 16), plaintext)
        val mac = crypto.hmacSha256(hex(SHARED), ciphertext)
        return byteArrayOf(0x0a, 0, 0x29, 0x03, mac[0], mac[1]) + ciphertext
    }

    private fun invalidPeers(): List<ByteArray> = listOf(
        ByteArray(31), ByteArray(33), ByteArray(32),
        ByteArray(32).also { it[0] = 1 }, // identity
        ByteArray(32).also { it[0] = 2 }, // canonical y but not on the curve
        hex("0100000000000000000000000000000000000000000000000000000000000080"), // noncanonical x=0 sign
        hex("ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"), // order two
        hex("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"), // y=p
        hex("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"), // y=p+1
        ByteArray(32) { 0xff.toByte() },
        // Bob + (0,-1) => (-x,-y), a valid curve point outside the prime subgroup.
        hex("c453451ebe43350f4dd1e56b2cb2f438c9e1ad92f401ed37686b436cdd699228"),
    )

    private fun hex(value: String): ByteArray {
        require(value.length % 2 == 0) { "Fixture hex must contain complete bytes" }
        return value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private companion object {
        const val ALICE_SEED = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        const val BOB_SEED = "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
        const val ALICE_PUBLIC = "03a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8"
        const val BOB_PUBLIC = "29acbae141bccaf0b22e1a94d34d0bc7361e526d0bfe12c89794bc9322966dd7"
        const val SHARED = "f6f92efb32945aff683324a1c984c5001f46aaea513f3453138d740b3a604b7d"
        const val ALICE_TO_BOB = "0a0029034200366eb4e1d77a81070b76a372e5d704d857582e370e0a40e6b17346979f3247f9"
        const val BOB_TO_ALICE = "0a0003290dfcf80c595ffe713b125dac64e72bac4daa"
    }
}
