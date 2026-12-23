package com.xm4widget.app.protocol

import java.io.ByteArrayOutputStream

/**
 * Encodes and decodes framed Sony MDR Bluetooth RFCOMM messages.
 *
 * Wire format:
 *   0x3E [escaped(type, seq, lenBE[4], payload..., checksum)] 0x3C
 * Special bytes inside the frame body (0x3C, 0x3D, 0x3E) are escaped as
 * 0x3D followed by (byte & 0xEF).
 */
object SonyFrameCodec {
    const val START_MARKER: Byte = 0x3e
    const val END_MARKER: Byte = 0x3c
    const val ESCAPE_MARKER: Byte = 0x3d
    private const val ESCAPE_MASK: Int = 0xef
    const val MAX_MESSAGE_SIZE: Int = 2048

    fun encode(type: MessageType, sequenceNumber: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val body = ByteArray(6 + payload.size)
        body[0] = type.code
        body[1] = (sequenceNumber and 0xff).toByte()
        val len = payload.size
        body[2] = ((len ushr 24) and 0xff).toByte()
        body[3] = ((len ushr 16) and 0xff).toByte()
        body[4] = ((len ushr 8) and 0xff).toByte()
        body[5] = (len and 0xff).toByte()
        payload.copyInto(body, destinationOffset = 6)

        val checksum = checksum(body, 0, body.size)

        val out = ByteArrayOutputStream(body.size + 4)
        out.write(START_MARKER.toInt() and 0xff)
        writeEscaped(out, body)
        writeEscapedByte(out, checksum)
        out.write(END_MARKER.toInt() and 0xff)

        val frame = out.toByteArray()
        require(frame.size <= MAX_MESSAGE_SIZE) {
            "Encoded Sony frame exceeds max size: ${frame.size}"
        }
        return frame
    }

    fun encodeAck(receivedSeq: Int): ByteArray =
        encode(MessageType.ACK, nextSequence(receivedSeq), ByteArray(0))

    fun nextSequence(seq: Int): Int = (1 - (seq and 0x01))

    /**
     * Decodes a complete framed message (with or without outer 0x3E/0x3C markers).
     */
    fun decodeFrame(rawFrame: ByteArray): SonyMessage {
        val bodyBytes = if (
            rawFrame.size >= 2 &&
            rawFrame.first() == START_MARKER &&
            rawFrame.last() == END_MARKER
        ) {
            rawFrame.copyOfRange(1, rawFrame.size - 1)
        } else {
            rawFrame
        }
        return decodeBody(bodyBytes)
    }

    /**
     * Decodes an escaped inner body (without outer 0x3E / 0x3C markers).
     */
    fun decodeBody(escapedBody: ByteArray): SonyMessage {
        val unescaped = unescape(escapedBody)
        // Minimum unescaped body: type(1) + seq(1) + length(4) + checksum(1) = 7
        if (unescaped.size < 7) {
            throw ProtocolException("Frame too short: ${unescaped.size} bytes")
        }

        val declaredLength =
            ((unescaped[2].toInt() and 0xff) shl 24) or
                ((unescaped[3].toInt() and 0xff) shl 16) or
                ((unescaped[4].toInt() and 0xff) shl 8) or
                (unescaped[5].toInt() and 0xff)

        if (declaredLength < 0 || declaredLength != unescaped.size - 7) {
            throw ProtocolException(
                "Invalid payload length $declaredLength for ${unescaped.size} unescaped bytes"
            )
        }

        val expectedChecksum = checksum(unescaped, 0, 6 + declaredLength)
        val actualChecksum = unescaped[6 + declaredLength]
        if (expectedChecksum != actualChecksum) {
            throw ProtocolException(
                "Checksum mismatch: expected 0x%02x, got 0x%02x".format(expectedChecksum, actualChecksum)
            )
        }

        val type = MessageType.fromCode(unescaped[0])
            ?: throw ProtocolException("Unknown message type: 0x%02x".format(unescaped[0]))

        val seq = unescaped[1].toInt() and 0xff
        val payload = unescaped.copyOfRange(6, 6 + declaredLength)
        return SonyMessage(type = type, sequenceNumber = seq, payload = payload)
    }

    fun escape(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(src.size)
        writeEscaped(out, src)
        return out.toByteArray()
    }

    fun unescape(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(src.size)
        var i = 0
        while (i < src.size) {
            val b = src[i]
            if (b == ESCAPE_MARKER) {
                i++
                if (i >= src.size) {
                    throw ProtocolException("Dangling escape byte at end of frame")
                }
                val restored = when (val escapedVal = src[i].toInt() and 0xff) {
                    0x2c -> END_MARKER.toInt() and 0xff
                    0x2d -> ESCAPE_MARKER.toInt() and 0xff
                    0x2e -> START_MARKER.toInt() and 0xff
                    else -> throw ProtocolException("Invalid escaped byte: 0x%02x".format(escapedVal))
                }
                out.write(restored)
            } else {
                out.write(b.toInt() and 0xff)
            }
            i++
        }
        return out.toByteArray()
    }

    fun checksum(data: ByteArray, start: Int, endExclusive: Int): Byte {
        var sum = 0
        for (i in start until endExclusive) {
            sum += data[i].toInt() and 0xff
        }
        return (sum and 0xff).toByte()
    }

    private fun writeEscaped(out: ByteArrayOutputStream, bytes: ByteArray) {
        for (b in bytes) {
            writeEscapedByte(out, b)
        }
    }

    private fun writeEscapedByte(out: ByteArrayOutputStream, b: Byte) {
        when (b) {
            END_MARKER, ESCAPE_MARKER, START_MARKER -> {
                out.write(ESCAPE_MARKER.toInt() and 0xff)
                out.write((b.toInt() and 0xff) and ESCAPE_MASK)
            }
            else -> out.write(b.toInt() and 0xff)
        }
    }
}

class ProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Incrementally extracts complete Sony frames from arbitrary RFCOMM byte chunks,
 * resynchronizing cleanly on stray bytes or truncated frames.
 */
class FrameAccumulator {
    private val buffer = ByteArrayOutputStream()
    private var inFrame = false

    fun feed(chunk: ByteArray, length: Int = chunk.size): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        for (i in 0 until length) {
            val b = chunk[i]
            when {
                b == SonyFrameCodec.START_MARKER -> {
                    // Any incomplete data before a new START_MARKER was truncated; resync cleanly.
                    buffer.reset()
                    inFrame = true
                }
                inFrame && b == SonyFrameCodec.END_MARKER -> {
                    frames.add(buffer.toByteArray())
                    buffer.reset()
                    inFrame = false
                }
                inFrame -> {
                    if (buffer.size() >= SonyFrameCodec.MAX_MESSAGE_SIZE) {
                        buffer.reset()
                        inFrame = false
                        throw ProtocolException("Frame exceeded max length without end marker")
                    }
                    buffer.write(b.toInt() and 0xff)
                }
            }
        }
        return frames
    }

    fun reset() {
        buffer.reset()
        inFrame = false
    }
}
