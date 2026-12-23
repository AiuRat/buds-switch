package com.xm4widget.app.bluetooth

import com.xm4widget.app.protocol.MessageType
import com.xm4widget.app.protocol.NcAsmMode
import com.xm4widget.app.protocol.ProtocolVersion
import com.xm4widget.app.protocol.SonyFrameCodec
import com.xm4widget.app.protocol.SonyNcAsmCodec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeWfXm4Transport(
    override val protocolHint: ProtocolVersion = ProtocolVersion.V2,
    private val dropFirstInit: Boolean = true
) : SonyTransport {
    private val inbound = ArrayDeque<ByteArray>()
    val sentPayloads = mutableListOf<ByteArray>()
    val sentAckSeqs = mutableListOf<Int>()

    var currentNcMode = NcAsmMode.NOISE_CANCELLING
    var currentAmbientLevel = 20
    private var initSeenCount = 0

    override suspend fun send(bytes: ByteArray) {
        val msg = SonyFrameCodec.decodeFrame(bytes)
        if (msg.type == MessageType.ACK) {
            sentAckSeqs.add(msg.sequenceNumber)
            return
        }

        sentPayloads.add(msg.payload)
        val cmd = msg.payload[0]

        if (cmd == SonyNcAsmCodec.CMD_INIT_REQUEST && dropFirstInit && initSeenCount++ == 0) {
            // Simulate earbuds ignoring the very first init packet.
            return
        }

        // Send ACK with toggled sequence number.
        inbound.addLast(SonyFrameCodec.encodeAck(msg.sequenceNumber))

        when (cmd) {
            SonyNcAsmCodec.CMD_INIT_REQUEST -> {
                val reply = if (protocolHint == ProtocolVersion.V2) {
                    byteArrayOf(0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00)
                } else {
                    byteArrayOf(0x01, 0x00, 0x40, 0x10)
                }
                inbound.addLast(SonyFrameCodec.encode(MessageType.COMMAND_1, 0, reply))
            }
            SonyNcAsmCodec.CMD_NCASM_GET -> {
                if (protocolHint == ProtocolVersion.V2) {
                    // Simulate unsolicited notification arriving before the RET frame.
                    val notify = byteArrayOf(0x69, 0x17, 0x01, 0x01, 0x00, 0x02, 0x00, 0x14)
                    inbound.addLast(SonyFrameCodec.encode(MessageType.COMMAND_1, 1, notify))

                    val effect: Byte = if (currentNcMode == NcAsmMode.OFF) 0x00 else 0x01
                    val asm: Byte = if (currentNcMode == NcAsmMode.AMBIENT_SOUND) 0x01 else 0x00
                    val ret = byteArrayOf(0x67, 0x17, 0x01, effect, asm, 0x02, 0x00, currentAmbientLevel.toByte())
                    inbound.addLast(SonyFrameCodec.encode(MessageType.COMMAND_1, 0, ret))
                } else {
                    val ret = byteArrayOf(0x67, 0x02, 0x11, 0x02, 0x02, 0x01, 0x00, 0x00)
                    inbound.addLast(SonyFrameCodec.encode(MessageType.COMMAND_1, 0, ret))
                }
            }
            SonyNcAsmCodec.CMD_NCASM_SET -> {
                if (protocolHint == ProtocolVersion.V2 && msg.payload.size == 8) {
                    currentNcMode = when {
                        msg.payload[3] == 0x00.toByte() -> NcAsmMode.OFF
                        msg.payload[4] == 0x01.toByte() -> NcAsmMode.AMBIENT_SOUND
                        else -> NcAsmMode.NOISE_CANCELLING
                    }
                    currentAmbientLevel = msg.payload[7].toInt() and 0xff
                }
            }
            SonyNcAsmCodec.CMD_V2_BATTERY_GET -> {
                if (protocolHint == ProtocolVersion.V2 && msg.payload.size >= 2) {
                    when (msg.payload[1]) {
                        SonyNcAsmCodec.BATTERY_SUB_DUAL -> {
                            val ret = byteArrayOf(0x23, 0x09, 0x55, 0x00, 0x50, 0x00, 0x64, 0x64)
                            inbound.addLast(SonyFrameCodec.encode(MessageType.COMMAND_1, 1, ret))
                        }
                        SonyNcAsmCodec.BATTERY_SUB_CASE -> {
                            val ret = byteArrayOf(0x23, 0x0a, 0x46, 0x00, 0x1e)
                            inbound.addLast(SonyFrameCodec.encode(MessageType.COMMAND_1, 0, ret))
                        }
                    }
                }
            }
        }
    }

    override suspend fun receiveChunk(timeoutMs: Long): ByteArray? =
        if (inbound.isEmpty()) null else inbound.removeFirst()

    override fun close() = Unit
}

class SonyHeadphonesClientTest {

    @Test
    fun `WF-1000XM4 session retries init switches NC to Ambient and back and reads battery`() = runTest {
        val transport = FakeWfXm4Transport(protocolHint = ProtocolVersion.V2, dropFirstInit = true)
        val client = SonyHeadphonesClient(transport, readTimeoutMs = 100L)

        val version = client.initDevice(maxAttempts = 3, attemptTimeoutMs = 50L)
        assertEquals(ProtocolVersion.V2, version)

        val initial = client.readNcAsmState()
        assertEquals(NcAsmMode.NOISE_CANCELLING, initial.mode)
        assertTrue(initial.includesWindNoiseReduction)

        // Switch to Ambient Sound (Transparency)
        val ambientResult = client.setNcAsmMode(
            targetMode = NcAsmMode.AMBIENT_SOUND,
            ambientLevel = 20,
            focusOnVoice = false,
            currentState = initial
        )
        assertEquals(NcAsmMode.AMBIENT_SOUND, ambientResult.mode)
        assertEquals(NcAsmMode.AMBIENT_SOUND, transport.currentNcMode)
        assertArrayEquals(
            byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x01, 0x02, 0x00, 0x14),
            transport.sentPayloads.last()
        )

        // Switch back to Noise Cancelling
        val ncResult = client.setNcAsmMode(
            targetMode = NcAsmMode.NOISE_CANCELLING,
            ambientLevel = 20,
            focusOnVoice = false,
            currentState = ambientResult
        )
        assertEquals(NcAsmMode.NOISE_CANCELLING, ncResult.mode)
        assertEquals(NcAsmMode.NOISE_CANCELLING, transport.currentNcMode)
        assertArrayEquals(
            byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x00, 0x02, 0x00, 0x14),
            transport.sentPayloads.last()
        )

        val bat = client.readBatteryBestEffort()
        assertNotNull(bat)
        assertEquals(85, bat!!.leftPercent)
        assertEquals(80, bat.rightPercent)
        assertEquals(70, bat.casePercent)
        assertTrue(transport.sentAckSeqs.isNotEmpty())
    }

    @Test
    fun `V1 session never sends 0x22 battery request`() = runTest {
        val transport = FakeWfXm4Transport(protocolHint = ProtocolVersion.V1, dropFirstInit = false)
        val client = SonyHeadphonesClient(transport, readTimeoutMs = 100L)

        assertEquals(ProtocolVersion.V1, client.initDevice())
        val state = client.readNcAsmState()
        assertEquals(NcAsmMode.NOISE_CANCELLING, state.mode)

        client.setNcAsmMode(NcAsmMode.AMBIENT_SOUND, ambientLevel = 18, focusOnVoice = false, currentState = state)
        assertArrayEquals(
            byteArrayOf(0x68, 0x02, 0x11, 0x02, 0x00, 0x01, 0x00, 0x12),
            transport.sentPayloads.last()
        )

        val bat = client.readBatteryBestEffort()
        assertNull(bat)
        assertTrue(transport.sentPayloads.none { it.isNotEmpty() && it[0] == 0x22.toByte() })
    }

    @Test
    fun `detects 1-earbud ambient to 2-earbud ANC transition on subsequent read`() = runTest {
        val transport = FakeWfXm4Transport(protocolHint = ProtocolVersion.V2, dropFirstInit = false)
        transport.currentNcMode = NcAsmMode.AMBIENT_SOUND
        val client = SonyHeadphonesClient(transport, readTimeoutMs = 100L)

        client.initDevice()
        assertEquals(NcAsmMode.AMBIENT_SOUND, client.readNcAsmState().mode)

        // User puts in second earbud; firmware switches internally to NOISE_CANCELLING
        transport.currentNcMode = NcAsmMode.NOISE_CANCELLING
        val updated = client.readNcAsmState(preferredInquiredType = 0x15)
        assertEquals(NcAsmMode.NOISE_CANCELLING, updated.mode)
    }
}
