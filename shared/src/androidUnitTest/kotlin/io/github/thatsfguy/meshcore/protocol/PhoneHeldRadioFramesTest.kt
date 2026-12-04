package io.github.thatsfguy.meshcore.protocol

import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.platform.openPhoneHeldIdentity
import io.github.thatsfguy.meshcore.util.hexToBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PhoneHeldRadioFramesTest {
    private val crypto = AndroidCryptoProvider()

    @Test
    fun command65ContainsExactlyTheStandardPacketAndRespectsTheWriteBudget() {
        assertFailsWith<IllegalArgumentException> { openPhoneHeldIdentity() }
        val sender = openPhoneHeldIdentity(optedIn = true)
        try {
            val packet = sender.buildZeroHopAdvert("Portable", 1234)
            val raw = packet.encodedBytes()
            val exact = raw.size + 2
            assertContentEquals(byteArrayOf(0x41, 1) + raw, PhoneHeldRadioFrames.prepareSend(packet, exact))
            assertContentEquals(
                byteArrayOf(0x41, -1) + raw, PhoneHeldRadioFrames.prepareSend(packet, exact, priority = 255),
            )
            for (limit in listOf(0, 20, exact - 1)) {
                assertFailsWith<IllegalArgumentException> { PhoneHeldRadioFrames.prepareSend(packet, limit) }
            }
            for (invalid in listOf(-1, 256)) {
                assertFailsWith<IllegalArgumentException> { PhoneHeldRadioFrames.prepareSend(packet, exact, invalid) }
            }
        } finally {
            sender.revoke()
        }
    }

    @Test
    fun companionRoundTripCarriesOnlyTheEncodedDm() {
        val sender = openPhoneHeldIdentity(optedIn = true)
        val recipient = openPhoneHeldIdentity(optedIn = true)
        try {
            val message = "From one phone to another."
            val packet = sender.buildZeroHopDirectMessage(recipient.publicKey, message, 4321)
            val command = PhoneHeldRadioFrames.prepareSend(packet, Codes.MAX_FRAME_SIZE)
            assertContentEquals(byteArrayOf(0x41, 1) + packet.encodedBytes(), command)
            val push = byteArrayOf(0x88.toByte(), -6, -98) + command.copyOfRange(2, command.size)
            val received = assertNotNull(PhoneHeldRadioFrames.readReceived(push, push.size))
            assertEquals(-1.5, received.snr)
            assertEquals(-98, received.rssi)
            assertEquals(message, assertNotNull(recipient.decryptZeroHopDirectMessage(sender.publicKey, received.packet)).text)
        } finally {
            sender.revoke()
            recipient.revoke()
        }
    }

    @Test
    fun readsAndAuthenticatesIndependentMeshcoreGoChatAdvert() {
        // OwlShack/meshcore-go 3e2cff6, advert_test.go, TestAdvertFromBytes "chat advert with name".
        // The fixture supplies the signed payload. Add a direct zero-hop header and raw RX prefix here.
        val payload = hexToBytes(
            "49A10AA4BF939B21052B3216C571A9D6D49BEC3BCD54F716778AF1A3D06BD7BF9A1AC269" +
                "B1396C0F2D9C9A3B038A170F01E3E5A40DEDC0A7C7FF2AA1C34CD41917AABBE28E52A82" +
                "D5A0A8EBB98E693BAA2D380EDD16CCDFB02B72F12FFE599FE5F77ED0281F09F8F8DEFB88F" +
                "484C5A204F62732031202D204C6574734D657368203162",
        )
        val frame = byteArrayOf(0x88.toByte(), 0, -90, 0x12, 0) + payload
        val received = assertNotNull(PhoneHeldRadioFrames.readReceived(frame, frame.size))
        val raw = assertNotNull(RawPacket.parse(received.packet))
        assertEquals(Codes.PAYLOAD_TYPE_ADVERT, raw.payloadType)
        val info = assertNotNull(Advert.parseVerified(crypto, raw.payload))
        assertEquals(1774328474L, info.timestamp)
        assertEquals("🏍️HLZ Obs 1 - LetsMesh 1b", info.name)
        assertNull(PhoneHeldRadioFrames.readReceived(frame, frame.size - 1))
        assertNull(PhoneHeldRadioFrames.readReceived(frame.copyOf(4), frame.size))
        assertNull(PhoneHeldRadioFrames.readReceived(frame.copyOf(173), 512))
        frame[0] = 0x41
        assertNull(PhoneHeldRadioFrames.readReceived(frame, frame.size))
    }
}
