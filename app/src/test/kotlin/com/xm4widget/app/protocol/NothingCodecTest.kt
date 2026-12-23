package com.xm4widget.app.protocol

import com.xm4widget.app.bluetooth.NothingHeadphonesClient
import com.xm4widget.app.bluetooth.SonyTransport
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NothingCodecTest {

    @Test
    fun `crc16Modbus matches standard check vector`() {
        val crc = NothingCodec.crc16Modbus("123456789".toByteArray(Charsets.US_ASCII))
        assertEquals(0x4B37, crc)
    }

    @Test
    fun `encodeFrame matches golden Nothing frames`() {
        val batFrame = NothingCodec.encodeFrame(NothingCodec.CMD_BATTERY_READ, 1)
        assertArrayEquals(
            byteArrayOf(0x55, 0x60, 0x01, 0x07, 0xC0.toByte(), 0x00, 0x00, 0x01, 0xAC.toByte(), 0xDF.toByte()),
            batFrame
        )

        val fwFrame = NothingCodec.encodeFrame(NothingCodec.CMD_FIRMWARE_READ, 3)
        assertArrayEquals(
            byteArrayOf(0x55, 0x60, 0x01, 0x42, 0xC0.toByte(), 0x00, 0x00, 0x03, 0xE0.toByte(), 0xD1.toByte()),
            fwFrame
        )
    }

    @Test
    fun `accumulator handles split chunks CRC tail and garbage prefix`() {
        val body = byteArrayOf(0x55, 0x60, 0x01, 0x07, 0x40, 0x03, 0x00, 0x01, 0x01, 0x06, 0x8D.toByte())
        val crc = NothingCodec.crc16Modbus(body)
        val wire = byteArrayOf(0x00, 0x7F) +
            body +
            byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte()) +
            body

        val acc = NothingFrameAccumulator()
        val out = mutableListOf<NothingFrame>()
        for (b in wire) {
            out.addAll(acc.feed(byteArrayOf(b)))
        }
        assertEquals(2, out.size)
        assertEquals(NothingCodec.REPLY_BATTERY, out[0].commandId)
        assertEquals(NothingCodec.REPLY_BATTERY, out[1].commandId)
    }

    @Test
    fun `Ear stick capabilities map transparency action to Off and parse 0x01 0x03 0x05`() {
        val stickCaps = HeadsetCapabilities.forDevice(HeadsetBrand.NOTHING, "Ear (stick)")
        assertFalse(stickCaps.supportsTransparency)
        assertFalse(stickCaps.supportsAmbientLevel)

        assertArrayEquals(
            byteArrayOf(0x01, 0x01, 0x00),
            NothingCodec.buildAncSetPayload(NcAsmMode.NOISE_CANCELLING, stickCaps.supportsTransparency)
        )
        assertArrayEquals(
            byteArrayOf(0x01, 0x05, 0x00),
            NothingCodec.buildAncSetPayload(NcAsmMode.AMBIENT_SOUND, stickCaps.supportsTransparency)
        )

        val cmfCaps = HeadsetCapabilities.forDevice(HeadsetBrand.NOTHING, "CMF Buds Pro 2")
        assertTrue(cmfCaps.supportsTransparency)
        assertArrayEquals(
            byteArrayOf(0x01, 0x07, 0x00),
            NothingCodec.buildAncSetPayload(NcAsmMode.AMBIENT_SOUND, cmfCaps.supportsTransparency)
        )

        // Parse 0x401E reply with code 0x03 (Ear stick alias for NC)
        val ancFrame = NothingFrame(byteArrayOf(0x55, 0x60, 0x01, 0x1E, 0x40, 0x02, 0x00, 0x01, 0x01, 0x03))
        assertEquals(NcAsmMode.NOISE_CANCELLING, NothingCodec.parseAncMode(ancFrame))
    }

    @Test
    fun `NothingHeadphonesClient syncs battery firmware anc and sets NC mode`() = runTest {
        val inbound = ArrayDeque<ByteArray>()
        val sentFrames = mutableListOf<NothingFrame>()
        val acc = NothingFrameAccumulator()

        val fakeTransport = object : SonyTransport {
            override val protocolHint: ProtocolVersion = ProtocolVersion.V2

            override suspend fun send(bytes: ByteArray) {
                val frames = acc.feed(bytes)
                for (f in frames) {
                    sentFrames.add(f)
                    when (f.commandId) {
                        NothingCodec.CMD_BATTERY_READ -> {
                            inbound.addLast(
                                NothingCodec.encodeFrame(
                                    NothingCodec.REPLY_BATTERY,
                                    1,
                                    byteArrayOf(0x03, 0x02, 90, 0x03, 85, 0x04, 70)
                                )
                            )
                        }
                        NothingCodec.CMD_FIRMWARE_READ -> {
                            inbound.addLast(
                                NothingCodec.encodeFrame(
                                    NothingCodec.REPLY_FIRMWARE,
                                    2,
                                    "1.0.2.0".toByteArray(Charsets.UTF_8)
                                )
                            )
                        }
                        NothingCodec.CMD_ANC_READ -> {
                            inbound.addLast(
                                NothingCodec.encodeFrame(
                                    NothingCodec.REPLY_ANC,
                                    3,
                                    byteArrayOf(0x01, 0x05)
                                )
                            )
                        }
                    }
                }
            }

            override suspend fun receiveChunk(timeoutMs: Long): ByteArray? =
                if (inbound.isEmpty()) null else inbound.removeFirst()

            override fun close() = Unit
        }

        val caps = HeadsetCapabilities.forDevice(HeadsetBrand.NOTHING, "Ear (stick)")
        val client = NothingHeadphonesClient(fakeTransport, "Ear (stick)", caps, readTimeoutMs = 100L)

        val snap = client.syncState()
        assertEquals(NcAsmMode.OFF, snap.mode)
        assertEquals("1.0.2.0", snap.firmware)
        assertNotNull(snap.battery)
        assertEquals(90, snap.battery!!.leftPercent)
        assertEquals(85, snap.battery!!.rightPercent)
        assertEquals(70, snap.battery!!.casePercent)

        val setResult = client.setAncMode(NcAsmMode.NOISE_CANCELLING)
        assertEquals(NcAsmMode.NOISE_CANCELLING, setResult)
        val lastSent = sentFrames.last()
        assertEquals(NothingCodec.CMD_ANC_SET, lastSent.commandId)
        assertArrayEquals(byteArrayOf(0x01, 0x01, 0x00), lastSent.slice(8, 3))
    }
}
