package com.xm4widget.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SonyFrameCodecTest {

    @Test
    fun `encode and decode init request matches golden bytes`() {
        val payload = byteArrayOf(0x00, 0x00)
        val encoded = SonyFrameCodec.encode(MessageType.COMMAND_1, 0, payload)

        // 0x3E | 0x0C 0x00 0x00 0x00 0x00 0x02 0x00 0x00 | checksum (0x0C+0x02=0x0E) | 0x3C
        val expected = byteArrayOf(
            0x3e, 0x0c, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x0e, 0x3c
        )
        assertArrayEquals(expected, encoded)

        val decoded = SonyFrameCodec.decodeFrame(encoded)
        assertEquals(MessageType.COMMAND_1, decoded.type)
        assertEquals(0, decoded.sequenceNumber)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun `escapes and unescapes marker bytes inside payload`() {
        val specialPayload = byteArrayOf(0x3c, 0x3d, 0x3e)
        val encoded = SonyFrameCodec.encode(MessageType.COMMAND_1, 1, specialPayload)

        // Inner markers must not appear unescaped between START_MARKER and END_MARKER.
        val inner = encoded.copyOfRange(1, encoded.size - 1)
        assertEquals(false, inner.any { it == 0x3c.toByte() || it == 0x3e.toByte() })

        val decoded = SonyFrameCodec.decodeFrame(encoded)
        assertEquals(1, decoded.sequenceNumber)
        assertArrayEquals(specialPayload, decoded.payload)
    }

    @Test
    fun `escapes checksum when checksum itself equals special marker`() {
        // Choose payload so body sum mod 256 == 0x3D:
        // body = [0x0c, 0x00, 0x00, 0x00, 0x00, 0x01, 0x30] -> sum = 0x0c + 0x01 + 0x30 = 0x3d!
        val payload = byteArrayOf(0x30)
        val encoded = SonyFrameCodec.encode(MessageType.COMMAND_1, 0, payload)
        val decoded = SonyFrameCodec.decodeFrame(encoded)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun `frame accumulator handles fragmented reads noise and back to back frames`() {
        val f1 = SonyFrameCodec.encode(MessageType.ACK, 1)
        val f2 = SonyFrameCodec.encode(MessageType.COMMAND_1, 0, byteArrayOf(0x67, 0x17, 0x01, 0x01, 0x00, 0x02, 0x00, 0x14))
        // Prepend transport garbage + truncated partial frame before real frames.
        val stream = byteArrayOf(0x00, 0x7f, 0x3e, 0x0c, 0x01) + f1 + f2

        val acc = FrameAccumulator()
        val extracted = mutableListOf<ByteArray>()
        for (byte in stream) {
            extracted.addAll(acc.feed(byteArrayOf(byte)))
        }

        assertEquals(2, extracted.size)
        val m1 = SonyFrameCodec.decodeBody(extracted[0])
        val m2 = SonyFrameCodec.decodeBody(extracted[1])
        assertEquals(MessageType.ACK, m1.type)
        assertEquals(1, m1.sequenceNumber)
        assertEquals(MessageType.COMMAND_1, m2.type)
        assertEquals(0, m2.sequenceNumber)
    }

    @Test
    fun `rejects malformed frames`() {
        assertThrows(ProtocolException::class.java) {
            SonyFrameCodec.decodeBody(byteArrayOf())
        }
        assertThrows(ProtocolException::class.java) {
            SonyFrameCodec.decodeBody(byteArrayOf(0x3d))
        }
        assertThrows(ProtocolException::class.java) {
            SonyFrameCodec.decodeBody(byteArrayOf(0x0c, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x00))
        }
        assertThrows(ProtocolException::class.java) {
            SonyFrameCodec.decodeBody(byteArrayOf(0x0c, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0c, 0x00))
        }
        assertThrows(ProtocolException::class.java) {
            SonyFrameCodec.decodeBody(byteArrayOf(0x0c, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        }
    }
}
