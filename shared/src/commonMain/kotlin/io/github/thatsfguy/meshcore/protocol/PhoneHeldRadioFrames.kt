package io.github.thatsfguy.meshcore.protocol

/** Offline codec for a companion link known to support full raw packets.
 * The caller supplies its measured single-frame capacity, e.g. ATT MTU minus
 * three on BLE. Constructing a frame neither probes the radio nor transmits.
 */
object PhoneHeldRadioFrames {
    /** Only packets minted by the phone-held protocol can cross this TX boundary. */
    fun prepareSend(packet: PhoneHeldPacket, maxWriteBytes: Int, priority: Int = 1): ByteArray {
        require(priority in 0..255) { "Raw packet priority must fit one byte" }
        val raw = packet.encodedBytes()
        require(raw.size + 2 <= minOf(maxWriteBytes, Codes.MAX_FRAME_SIZE)) {
            "Raw packet exceeds companion write capacity"
        }
        return byteArrayOf(Codes.CMD_SEND_RAW_PACKET.toByte(), priority.toByte()) + raw
    }

    /** Extract an untrusted RF packet. The protocol consumer still authenticates its payload. */
    fun readReceived(frame: ByteArray, maxNotifyBytes: Int): DeviceEvent.LogRxData? {
        // Three companion bytes (code, SNR, RSSI), then at least a mesh header and path length.
        if (frame.size !in 5..minOf(maxNotifyBytes, Codes.MAX_FRAME_SIZE)) return null
        if (frame[0] != Codes.PUSH_CODE_LOG_RX_DATA.toByte()) return null
        return ResponseParser.parse(frame) as? DeviceEvent.LogRxData
    }
}
