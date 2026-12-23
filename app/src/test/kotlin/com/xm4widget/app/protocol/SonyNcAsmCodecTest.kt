package com.xm4widget.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonyNcAsmCodecTest {

    @Test
    fun `parseInitReply detects WF-1000XM4 as V2 and WH-1000XM3 as V1`() {
        val wfXm4Init = byteArrayOf(0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00)
        assertEquals(ProtocolVersion.V2, SonyNcAsmCodec.parseInitReply(wfXm4Init))

        val v1Init = byteArrayOf(0x01, 0x00, 0x40, 0x10)
        assertEquals(ProtocolVersion.V1, SonyNcAsmCodec.parseInitReply(v1Init))
    }

    @Test
    fun `WF-1000XM4 8-byte V2 NCASM payloads parse and serialize accurately for 0x15 and 0x17`() {
        // Real WF-1000XM4 hardware reply on 0x15: 67 15 01 01 01 02 00 14
        val hwAmb15 = byteArrayOf(0x67, 0x15, 0x01, 0x01, 0x01, 0x02, 0x00, 0x14)
        val hwState = SonyNcAsmCodec.parseNcAsmPayload(ProtocolVersion.V2, hwAmb15)
        assertNotNull(hwState)
        assertEquals(NcAsmMode.AMBIENT_SOUND, hwState!!.mode)
        assertTrue(hwState.includesWindNoiseReduction)
        assertEquals(0x15.toByte(), hwState.inquiredType)
        assertEquals(20, hwState.ambientLevel)

        val setAnc15 = SonyNcAsmCodec.buildSetNcAsmPayload(
            version = ProtocolVersion.V2,
            targetMode = NcAsmMode.NOISE_CANCELLING,
            focusOnVoice = false,
            ambientLevel = 20,
            includesWindNoiseReduction = true,
            inquiredType = 0x15
        )
        assertArrayEquals(byteArrayOf(0x68, 0x15, 0x01, 0x01, 0x00, 0x02, 0x00, 0x14), setAnc15)

        // Noise Cancelling ON on WF-1000XM4 (0x17): 67 17 01 01 00 02 00 14
        val ncReply = byteArrayOf(0x67, 0x17, 0x01, 0x01, 0x00, 0x02, 0x00, 0x14)
        val ncState = SonyNcAsmCodec.parseNcAsmPayload(ProtocolVersion.V2, ncReply)
        assertNotNull(ncState)
        assertEquals(NcAsmMode.NOISE_CANCELLING, ncState!!.mode)
        assertTrue(ncState.includesWindNoiseReduction)
        assertFalse(ncState.focusOnVoice)
        assertEquals(20, ncState.ambientLevel)

        // Ambient Sound ON, level=15, focusOnVoice=true: 67 17 01 01 01 02 01 0f
        val ambReply = byteArrayOf(0x67, 0x17, 0x01, 0x01, 0x01, 0x02, 0x01, 0x0f)
        val ambState = SonyNcAsmCodec.parseNcAsmPayload(ProtocolVersion.V2, ambReply)
        assertNotNull(ambState)
        assertEquals(NcAsmMode.AMBIENT_SOUND, ambState!!.mode)
        assertTrue(ambState.includesWindNoiseReduction)
        assertTrue(ambState.focusOnVoice)
        assertEquals(15, ambState.ambientLevel)

        // Wind Noise Reduction: 67 17 01 01 00 03 00 00
        val windReply = byteArrayOf(0x67, 0x17, 0x01, 0x01, 0x00, 0x03, 0x00, 0x00)
        assertEquals(
            NcAsmMode.WIND_NOISE_REDUCTION,
            SonyNcAsmCodec.parseNcAsmPayload(ProtocolVersion.V2, windReply)?.mode
        )

        // Off: 67 17 01 00 00 02 00 14
        val offReply = byteArrayOf(0x67, 0x17, 0x01, 0x00, 0x00, 0x02, 0x00, 0x14)
        assertEquals(
            NcAsmMode.OFF,
            SonyNcAsmCodec.parseNcAsmPayload(ProtocolVersion.V2, offReply)?.mode
        )

        // Serialize NC for WF-1000XM4 (8 bytes)
        val setNc = SonyNcAsmCodec.buildSetNcAsmPayload(
            version = ProtocolVersion.V2,
            targetMode = NcAsmMode.NOISE_CANCELLING,
            focusOnVoice = false,
            ambientLevel = 20,
            includesWindNoiseReduction = true
        )
        assertArrayEquals(byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x00, 0x02, 0x00, 0x14), setNc)

        // Serialize Ambient Sound for WF-1000XM4 (8 bytes)
        val setAmb = SonyNcAsmCodec.buildSetNcAsmPayload(
            version = ProtocolVersion.V2,
            targetMode = NcAsmMode.AMBIENT_SOUND,
            focusOnVoice = true,
            ambientLevel = 12,
            includesWindNoiseReduction = true
        )
        assertArrayEquals(byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x01, 0x02, 0x01, 0x0c), setAmb)
    }

    @Test
    fun `7-byte V2 devices without wind noise reduction serialize 7 bytes`() {
        val reply7 = byteArrayOf(0x67, 0x17, 0x01, 0x01, 0x01, 0x00, 0x10)
        val state = SonyNcAsmCodec.parseNcAsmPayload(ProtocolVersion.V2, reply7)
        assertNotNull(state)
        assertEquals(NcAsmMode.AMBIENT_SOUND, state!!.mode)
        assertFalse(state.includesWindNoiseReduction)
        assertEquals(16, state.ambientLevel)

        val setAmb7 = SonyNcAsmCodec.buildSetNcAsmPayload(
            version = ProtocolVersion.V2,
            targetMode = NcAsmMode.AMBIENT_SOUND,
            focusOnVoice = false,
            ambientLevel = 16,
            includesWindNoiseReduction = false
        )
        assertArrayEquals(byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x01, 0x00, 0x10), setAmb7)
    }

    @Test
    fun `V1 payloads parse and never emit dangerous V2 battery opcode 0x22`() {
        val v1Nc = byteArrayOf(0x67, 0x02, 0x11, 0x02, 0x02, 0x01, 0x00, 0x00)
        val parsed = SonyNcAsmCodec.parseNcAsmPayload(ProtocolVersion.V1, v1Nc)
        assertEquals(NcAsmMode.NOISE_CANCELLING, parsed?.mode)

        val v1SetAmb = SonyNcAsmCodec.buildSetNcAsmPayload(
            version = ProtocolVersion.V1,
            targetMode = NcAsmMode.AMBIENT_SOUND,
            focusOnVoice = false,
            ambientLevel = 20
        )
        assertArrayEquals(byteArrayOf(0x68, 0x02, 0x11, 0x02, 0x00, 0x01, 0x00, 0x14), v1SetAmb)

        // Critical safety guard: 0x22 is POWER_OFF on V1!
        assertNull(SonyNcAsmCodec.buildV2BatteryRequest(ProtocolVersion.V1, SonyNcAsmCodec.BATTERY_SUB_DUAL))
    }

    @Test
    fun `V2 dual earbud and case battery replies parse accurately`() {
        val dual = byteArrayOf(0x23, 0x09, 0x64, 0x00, 0x5a, 0x01, 0x64, 0x64)
        val s1 = SonyNcAsmCodec.parseV2BatteryReply(dual)
        assertNotNull(s1)
        assertEquals(100, s1!!.leftPercent)
        assertFalse(s1.leftCharging)
        assertEquals(90, s1.rightPercent)
        assertTrue(s1.rightCharging)

        val caseReply = byteArrayOf(0x23, 0x0a, 0x50, 0x00, 0x1e)
        val s2 = SonyNcAsmCodec.parseV2BatteryReply(caseReply, s1)
        assertNotNull(s2)
        assertEquals(80, s2!!.casePercent)
        assertFalse(s2.caseCharging)
    }
}
