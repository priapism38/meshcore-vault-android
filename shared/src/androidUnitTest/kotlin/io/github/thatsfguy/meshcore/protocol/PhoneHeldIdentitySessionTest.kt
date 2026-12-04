package io.github.thatsfguy.meshcore.protocol

import io.github.thatsfguy.meshcore.crypto.CryptoProvider
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneHeldIdentitySessionTest {
    private val crypto = AndroidCryptoProvider()

    /** Fixed source exists only in tests; production has no seed-taking identity factory. */
    private fun fixedCrypto(): CryptoProvider = object : CryptoProvider by crypto {
        override fun generateEd25519Seed(): ByteArray = hex(SEED)
    }

    private fun session(provider: CryptoProvider = fixedCrypto()): PhoneHeldIdentitySession =
        PhoneHeldIdentitySession.createOptIn(provider, optedIn = true)

    @Test
    fun disabledByDefaultDoesNotEvenGenerateAKey() {
        var generated = false
        val provider = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray {
                generated = true
                error("must not be called")
            }
        }
        assertFailsWith<IllegalArgumentException> { PhoneHeldIdentitySession.createOptIn(provider) }
        assertFalse(generated)
    }

    @Test
    fun standardAdvertMatchesIndependentOpenSslVectorByteForByte() {
        // Independent oracle: Node v24.17.0 / OpenSSL 3.5.7, crypto.sign(null,message,key).
        // RFC 8032 test-1 seed in PKCS8: 302e020100300506032b657004220420 || seed.
        // message = raw pubkey || uint32LE(1700000000) || 81 || UTF8("Phone PoC").
        // Full packet = 12 00 || pubkey || timestamp || Ed25519 signature || appdata.
        val identity = session()
        val packet = identity.buildZeroHopAdvert("Phone PoC", 1_700_000_000).encodedBytes()
        assertContentEquals(hex(VECTOR), packet)
        assertContentEquals(hex(PUBLIC_KEY), identity.publicKey)
        val parsedPacket = assertNotNull(RawPacket.parse(packet))
        assertEquals(2, parsedPacket.routeType)
        assertEquals(4, parsedPacket.payloadType)
        assertEquals(0, parsedPacket.payloadVer)
        assertEquals(0, parsedPacket.hopCount)
        assertEquals(0, parsedPacket.pathBytes.size)
        val advert = assertNotNull(Advert.parseVerified(crypto, parsedPacket.payload))
        assertEquals(Codes.ADV_TYPE_CHAT, advert.type)
        assertEquals("Phone PoC", advert.name)
        assertEquals(1_700_000_000L, advert.timestamp)
        assertNull(advert.latitude)
        assertNull(advert.longitude)
        identity.revoke()
    }

    @Test
    fun publicKeyAndMintedPacketAreDefensiveCopies() {
        val identity = session()
        identity.publicKey.fill(0)
        assertContentEquals(hex(PUBLIC_KEY), identity.publicKey)
        val packet = identity.buildZeroHopAdvert("Phone PoC", 1_700_000_000)
        packet.encodedBytes().fill(0)
        assertContentEquals(hex(VECTOR), packet.encodedBytes())
        identity.revoke()
        // Public packet data already minted can be retained; revoke does not retract it.
        assertContentEquals(hex(VECTOR), packet.encodedBytes())
    }

    @Test
    fun separateOptInsGenerateSeparateFreshIdentities() {
        val first = session(crypto)
        val second = session(crypto)
        assertFalse(first.publicKey.contentEquals(second.publicKey))
        first.revoke()
        second.revoke()
    }

    @Test
    fun revokeClearsOwnedSeedAndDisablesAllFurtherIdentityOperations() {
        val rngTemporary = hex(SEED)
        var ownedSeed: ByteArray? = null
        var signatures = 0
        val provider = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray = rngTemporary
            override fun ed25519PublicKey(seed: ByteArray): ByteArray {
                ownedSeed = seed
                return crypto.ed25519PublicKey(seed)
            }
            override fun ed25519Sign(message: ByteArray, seed: ByteArray): ByteArray {
                signatures++
                return crypto.ed25519Sign(message, seed)
            }
        }
        val identity = session(provider)
        assertTrue(rngTemporary.all { it == 0.toByte() })
        assertContentEquals(hex(SEED), assertNotNull(ownedSeed))
        identity.buildZeroHopAdvert("Phone", 1)
        identity.revoke()
        identity.revoke()
        assertTrue(assertNotNull(ownedSeed).all { it == 0.toByte() })
        assertFailsWith<IllegalStateException> { identity.buildZeroHopAdvert("Phone", 1) }
        assertFailsWith<IllegalStateException> {
            identity.buildZeroHopDirectMessage(ByteArray(32), "test", 1)
        }
        assertFailsWith<IllegalStateException> {
            identity.decryptZeroHopDirectMessage(ByteArray(32), ByteArray(0))
        }
        assertEquals(1, signatures)
    }

    @Test
    fun initializationFailureClearsTemporaryAndOwnedSeed() {
        val rngTemporary = hex(SEED)
        var failedSeed: ByteArray? = null
        val provider = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray = rngTemporary
            override fun ed25519PublicKey(seed: ByteArray): ByteArray {
                failedSeed = seed
                error("simulated platform failure")
            }
        }
        assertFailsWith<IllegalStateException> { session(provider) }
        assertTrue(rngTemporary.all { it == 0.toByte() })
        assertTrue(assertNotNull(failedSeed).all { it == 0.toByte() })
    }

    @Test
    fun revocationWaitsForInFlightSigningAndThenPreventsNewSigning() {
        val enteredSign = CountDownLatch(1)
        val releaseSign = CountDownLatch(1)
        val enteredRevoke = CountDownLatch(1)
        val finishedRevoke = CountDownLatch(1)
        var ownedSeed: ByteArray? = null
        val provider = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray = hex(SEED)
            override fun ed25519Sign(message: ByteArray, seed: ByteArray): ByteArray {
                ownedSeed = seed
                enteredSign.countDown()
                check(releaseSign.await(10, TimeUnit.SECONDS))
                return crypto.ed25519Sign(message, seed)
            }
        }
        val identity = session(provider)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val signing = executor.submit<PhoneHeldAdvertPacket> { identity.buildZeroHopAdvert("Phone", 1) }
            assertTrue(enteredSign.await(10, TimeUnit.SECONDS))
            val revoking = executor.submit {
                enteredRevoke.countDown()
                identity.revoke()
                finishedRevoke.countDown()
            }
            assertTrue(enteredRevoke.await(10, TimeUnit.SECONDS))
            assertFalse(finishedRevoke.await(100, TimeUnit.MILLISECONDS))
            assertContentEquals(hex(SEED), assertNotNull(ownedSeed))
            releaseSign.countDown()
            assertNotNull(signing.get(10, TimeUnit.SECONDS))
            revoking.get(10, TimeUnit.SECONDS)
            assertTrue(assertNotNull(ownedSeed).all { it == 0.toByte() })
            assertFailsWith<IllegalStateException> { identity.buildZeroHopAdvert("Phone", 1) }
        } finally {
            releaseSign.countDown()
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
            identity.revoke()
        }
    }

    @Test
    fun malformedPlatformSeedAndPublicKeyFailClosedAndAreCleared() {
        val shortSeed = ByteArray(31) { 42 }
        val malformedSeed = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray = shortSeed
        }
        assertFailsWith<IllegalArgumentException> { session(malformedSeed) }
        assertTrue(shortSeed.all { it == 0.toByte() })
        var heldSeed: ByteArray? = null
        val malformedPub = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray = hex(SEED)
            override fun ed25519PublicKey(seed: ByteArray): ByteArray {
                heldSeed = seed
                return ByteArray(31)
            }
        }
        assertFailsWith<IllegalStateException> { session(malformedPub) }
        assertTrue(assertNotNull(heldSeed).all { it == 0.toByte() })
    }

    @Test
    fun firmwareReservedIdentityPrefixesAreRetriedAndDiscarded() {
        val attempts = mutableListOf<ByteArray>()
        val provider = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray = hex(SEED)
            override fun ed25519PublicKey(seed: ByteArray): ByteArray {
                attempts.add(seed)
                return when (attempts.size) {
                    1 -> ByteArray(32) // reserved 00 prefix
                    2 -> ByteArray(32) { 0xFF.toByte() }
                    else -> crypto.ed25519PublicKey(seed)
                }
            }
        }
        val identity = session(provider)
        assertEquals(3, attempts.size)
        assertTrue(attempts.take(2).all { seed -> seed.all { it == 0.toByte() } })
        assertContentEquals(hex(SEED), attempts.last())
        identity.revoke()
        assertTrue(attempts.last().all { it == 0.toByte() })
    }

    @Test
    fun aPlatformThatOnlyProducesReservedKeysIsBounded() {
        val attempts = mutableListOf<ByteArray>()
        val provider = object : CryptoProvider by crypto {
            override fun generateEd25519Seed(): ByteArray = hex(SEED)
            override fun ed25519PublicKey(seed: ByteArray): ByteArray {
                attempts.add(seed)
                return ByteArray(32)
            }
        }
        assertFailsWith<IllegalStateException> { session(provider) }
        assertEquals(128, attempts.size)
        assertTrue(attempts.all { seed -> seed.all { it == 0.toByte() } })
    }

    @Test
    fun nameBudgetCountsUtf8BytesWithoutTruncationAndRejectsUnsupportedNames() {
        val identity = session()
        for (name in listOf("a".repeat(31), "📱".repeat(7) + "abc")) {
            val raw = identity.buildZeroHopAdvert(name, 1).encodedBytes()
            assertEquals(134, raw.size)
            assertEquals(name, assertNotNull(Advert.parseVerified(crypto, raw.copyOfRange(2, raw.size))).name)
        }
        for (name in listOf("", " ", "a".repeat(32), "📱".repeat(8), "nul\u0000name", "line\nname",
            "bad:port", "bad,name", "[bad]", "bad\\name", "bad?", "bad*", "\uD800",
            " leading", "trailing ", "bidi\u202Ename", "isolate\u2066name", "mark\u200Fname")) {
            assertFailsWith<IllegalArgumentException>(name) { identity.buildZeroHopAdvert(name, 1) }
        }
        // Invalid user input does not discard the active identity.
        assertContentEquals(hex(VECTOR), identity.buildZeroHopAdvert("Phone PoC", 1_700_000_000).encodedBytes())
        identity.revoke()
    }

    @Test
    fun timestampUsesFullUnsigned32BitRangeAndNeverWraps() {
        val identity = session()
        for (timestamp in listOf(0L, 0xFFFF_FFFFL)) {
            val raw = identity.buildZeroHopAdvert("Time", timestamp).encodedBytes()
            assertEquals(timestamp, assertNotNull(Advert.parseVerified(crypto, raw.copyOfRange(2, raw.size))).timestamp)
        }
        for (timestamp in listOf(-1L, 0x1_0000_0000L, Long.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { identity.buildZeroHopAdvert("Time", timestamp) }
        }
        identity.revoke()
    }

    @Test
    fun malformedOrForgedSignerOutputCannotMintAnAdvertCapability() {
        for (size in listOf(0, 63, 64, 65)) {
            val provider = object : CryptoProvider by crypto {
                override fun generateEd25519Seed(): ByteArray = hex(SEED)
                override fun ed25519Sign(message: ByteArray, seed: ByteArray): ByteArray = ByteArray(size)
            }
            val identity = session(provider)
            assertFailsWith<IllegalStateException> { identity.buildZeroHopAdvert("Phone", 1) }
            identity.revoke()
        }
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) {
        text.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    companion object {
        private const val SEED = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
        private const val PUBLIC_KEY = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        private const val VECTOR = "1200" + PUBLIC_KEY + "00f15365" +
            "0de9bc39c729b6585c1bb27fdd71576c30491f5f5c4db613ca9166b7113738f9" +
            "f21730f2b29a6f0ad2898cc104ad6764027830c26ef5715b561592dd77ae550f" +
            "8150686f6e6520506f43"
    }
}
