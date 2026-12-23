package com.xm4widget.app.protocol

import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Framing and command codec for Nothing / CMF audio devices (Ear (stick), Ear (2), CMF Buds, etc.)
 * over Bluetooth RFCOMM SPP UUID aeac4a03-dff5-498f-843a-34487cf133eb.
 */
object NothingCodec {
    val CONTROL_UUID: UUID = UUID.fromString("aeac4a03-dff5-498f-843a-34487cf133eb")

    const val START_MARKER: Byte = 0x55
    private const val PROTO_BYTE_1: Byte = 0x60
    private const val PROTO_BYTE_2: Byte = 0x01
    private const val HEADER_SIZE = 8
    private const val MAX_BUFFER = 4096

    const val CMD_BATTERY_READ = 0xC007
    const val CMD_ANC_READ = 0xC01E
    const val CMD_FIRMWARE_READ = 0xC042
    const val CMD_ANC_SET = 0xF00F

    const val REPLY_BATTERY = 0x4007
    const val PUSH_BATTERY = 0xE001
    const val REPLY_ANC = 0x401E
    const val PUSH_ANC = 0xE003
    const val PUSH_ANC_ALT = 0x6003
    const val REPLY_FIRMWARE = 0x4042

    const val ANC_CODE_NC_HIGH: Byte = 0x01
    const val ANC_CODE_NC_MID: Byte = 0x02
    const val ANC_CODE_NC_LOW: Byte = 0x03
    const val ANC_CODE_NC_ADAPTIVE: Byte = 0x04
    const val ANC_CODE_OFF: Byte = 0x05
    const val ANC_CODE_TRANSPARENCY: Byte = 0x07

    fun crc16Modbus(data: ByteArray, length: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else (crc ushr 1)
            }
        }
        return crc and 0xFFFF
    }

    fun encodeFrame(commandId: Int, opId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= 255) { "Nothing payload too large: ${payload.size}" }
        val body = ByteArray(HEADER_SIZE + payload.size)
        body[0] = START_MARKER
        body[1] = PROTO_BYTE_1
        body[2] = PROTO_BYTE_2
        body[3] = (commandId and 0xFF).toByte()
        body[4] = ((commandId ushr 8) and 0xFF).toByte()
        body[5] = (payload.size and 0xFF).toByte()
        body[6] = 0x00
        body[7] = (opId and 0xFF).toByte()
        payload.copyInto(body, destinationOffset = HEADER_SIZE)

        val crc = crc16Modbus(body)
        val out = ByteArray(body.size + 2)
        body.copyInto(out)
        out[body.size] = (crc and 0xFF).toByte()
        out[body.size + 1] = ((crc ushr 8) and 0xFF).toByte()
        return out
    }

    fun buildAncSetPayload(mode: NcAsmMode, supportsTransparency: Boolean): ByteArray {
        val code = when (mode) {
            NcAsmMode.NOISE_CANCELLING, NcAsmMode.WIND_NOISE_REDUCTION -> ANC_CODE_NC_HIGH
            NcAsmMode.AMBIENT_SOUND -> if (supportsTransparency) ANC_CODE_TRANSPARENCY else ANC_CODE_OFF
            NcAsmMode.OFF -> ANC_CODE_OFF
        }
        return byteArrayOf(0x01, code, 0x00)
    }

    fun parseAncMode(frame: NothingFrame): NcAsmMode? {
        if (frame.commandId != REPLY_ANC && frame.commandId != PUSH_ANC && frame.commandId != PUSH_ANC_ALT) {
            return null
        }
        val code = frame.byteAt(9) ?: return null
        return when (code) {
            ANC_CODE_NC_HIGH, ANC_CODE_NC_MID, ANC_CODE_NC_LOW, ANC_CODE_NC_ADAPTIVE -> NcAsmMode.NOISE_CANCELLING
            ANC_CODE_TRANSPARENCY -> NcAsmMode.AMBIENT_SOUND
            ANC_CODE_OFF -> NcAsmMode.OFF
            else -> null
        }
    }

    fun parseFirmware(frame: NothingFrame): String? {
        if (frame.commandId != REPLY_FIRMWARE) return null
        val len = frame.byteAt(5)?.toInt()?.and(0xFF) ?: return null
        val slice = frame.slice(8, len) ?: return null
        val text = String(slice, Charsets.UTF_8).trim('\u0000').trim()
        return text.ifEmpty { null }
    }

    fun parseBattery(frame: NothingFrame, current: BatterySnapshot = BatterySnapshot()): BatterySnapshot? {
        if (frame.commandId != REPLY_BATTERY && frame.commandId != PUSH_BATTERY) return null
        val count = frame.byteAt(8)?.toInt()?.and(0xFF) ?: return null
        var snap = current
        for (i in 0 until count) {
            val id = frame.byteAt(9 + 2 * i)?.toInt()?.and(0xFF) ?: break
            val raw = frame.byteAt(10 + 2 * i)?.toInt()?.and(0xFF) ?: break
            val level = raw and 0x7F
            val charging = (raw and 0x80) != 0
            snap = when (id) {
                2 -> snap.copy(leftPercent = level, leftCharging = charging)
                3 -> snap.copy(rightPercent = level, rightCharging = charging)
                4 -> snap.copy(casePercent = level, caseCharging = charging)
                6 -> snap.copy(leftPercent = level, leftCharging = charging, rightPercent = level, rightCharging = charging)
                else -> snap
            }
        }
        return snap
    }

    fun supportsAncOnFirmware(deviceName: String, firmware: String?): Boolean {
        if (!deviceName.lowercase().contains("stick")) return !deviceName.lowercase().contains("open")
        // Ear (stick) added Noise Reduction in 1.0.2.x firmware (3rd segment == "2").
        val fw = firmware ?: return true
        val third = fw.split('.').getOrNull(2)
        return third == null || third == "2" || (third.toIntOrNull()?.let { it >= 2 } == true)
    }
}

data class NothingFrame(
    val bytes: ByteArray
) {
    val commandId: Int
        get() = (bytes[3].toInt() and 0xFF) or ((bytes[4].toInt() and 0xFF) shl 8)

    fun byteAt(offset: Int): Byte? = bytes.getOrNull(offset)

    fun slice(from: Int, length: Int): ByteArray? {
        if (from < 0 || length < 0 || from + length > bytes.size) return null
        return bytes.copyOfRange(from, from + length)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is NothingFrame && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()
}

class NothingFrameAccumulator {
    private val buf = ByteArrayOutputStream()
    private var expectedCrc: ByteArray = ByteArray(0)

    fun feed(chunk: ByteArray, length: Int = chunk.size): List<NothingFrame> {
        if (length > 0) {
            val safeLen = length.coerceAtMost(chunk.size)
            if (buf.size() + safeLen > 4096) {
                buf.reset()
                expectedCrc = ByteArray(0)
            }
            if (safeLen <= 4096) {
                buf.write(chunk, 0, safeLen)
            }
        }
        val out = mutableListOf<NothingFrame>()
        var raw = buf.toByteArray()

        while (raw.isNotEmpty()) {
            if (expectedCrc.isNotEmpty()) {
                val n = minOf(expectedCrc.size, raw.size)
                var match = true
                for (i in 0 until n) {
                    if (raw[i] != expectedCrc[i]) {
                        match = false
                        break
                    }
                }
                if (match) {
                    raw = raw.copyOfRange(n, raw.size)
                    expectedCrc = expectedCrc.copyOfRange(n, expectedCrc.size)
                    if (raw.isEmpty()) break
                } else {
                    expectedCrc = ByteArray(0)
                }
            }

            val startIdx = raw.indexOfFirst { it == NothingCodec.START_MARKER }
            if (startIdx < 0) {
                raw = ByteArray(0)
                break
            }
            if (startIdx > 0) {
                raw = raw.copyOfRange(startIdx, raw.size)
            }
            if (raw.size < 8) break

            val payloadLen = raw[5].toInt() and 0xFF
            val frameLen = 8 + payloadLen
            if (raw.size < frameLen) {
                if (raw.size > 4096) {
                    raw = raw.copyOfRange(1, raw.size)
                    continue
                }
                break
            }

            val frameBytes = raw.copyOfRange(0, frameLen)
            val crc = NothingCodec.crc16Modbus(frameBytes)
            expectedCrc = byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte())
            out.add(NothingFrame(frameBytes))
            raw = raw.copyOfRange(frameLen, raw.size)
        }

        buf.reset()
        if (raw.isNotEmpty()) {
            buf.write(raw)
        }
        return out
    }

    fun reset() {
        buf.reset()
        expectedCrc = ByteArray(0)
    }
}
