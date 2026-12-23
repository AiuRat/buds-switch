package com.xm4widget.app.protocol

import java.util.UUID

/**
 * Pure payload encoder/decoder for Sony MDR V1 and V2 protocols,
 * including WF-1000XM4 V2 8-byte NC/ASM + Wind Noise Reduction layout.
 */
object SonyNcAsmCodec {
    val SERVICE_UUID_V2: UUID = UUID.fromString("956C7B26-D49A-4BA8-B03F-B17D393CB6E2")
    val SERVICE_UUID_V1: UUID = UUID.fromString("96CC203E-5068-46ad-B32D-E316F5E069BA")

    const val CMD_INIT_REQUEST: Byte = 0x00
    const val CMD_INIT_REPLY: Byte = 0x01

    const val CMD_NCASM_GET: Byte = 0x66
    const val CMD_NCASM_RET: Byte = 0x67
    const val CMD_NCASM_SET: Byte = 0x68
    const val CMD_NCASM_NOTIFY: Byte = 0x69

    // V2-only battery opcodes (NEVER send 0x22 on V1 — 0x22 is POWER_OFF on V1!).
    const val CMD_V2_BATTERY_GET: Byte = 0x22
    const val CMD_V2_BATTERY_RET: Byte = 0x23
    const val BATTERY_SUB_DUAL: Byte = 0x09
    const val BATTERY_SUB_DUAL2: Byte = 0x01
    const val BATTERY_SUB_CASE: Byte = 0x0a
    const val BATTERY_SUB_SINGLE: Byte = 0x00

    const val V2_INQUIRED_NCASM_WIND: Byte = 0x17
    const val V2_INQUIRED_NCASM_STD: Byte = 0x15
    const val V2_INQUIRED_NCASM_XM6: Byte = 0x19
    const val V1_INQUIRED_NCASM: Byte = 0x02

    const val MIN_AMBIENT_LEVEL = 1
    const val MAX_AMBIENT_LEVEL = 20

    fun buildInitRequest(): ByteArray = byteArrayOf(CMD_INIT_REQUEST, 0x00)

    fun parseInitReply(payload: ByteArray): ProtocolVersion? {
        if (payload.isEmpty() || payload[0] != CMD_INIT_REPLY) return null
        return when {
            payload.size >= 8 -> ProtocolVersion.V2
            payload.size == 4 -> ProtocolVersion.V1
            else -> null
        }
    }

    fun buildGetNcAsmPayload(version: ProtocolVersion, inquiredType: Byte? = null): ByteArray {
        val typeByte = inquiredType ?: when (version) {
            ProtocolVersion.V2 -> V2_INQUIRED_NCASM_WIND
            ProtocolVersion.V1 -> V1_INQUIRED_NCASM
        }
        return byteArrayOf(CMD_NCASM_GET, typeByte)
    }

    fun parseNcAsmPayload(version: ProtocolVersion, payload: ByteArray): NcAsmState? {
        if (payload.isEmpty()) return null
        if (payload[0] != CMD_NCASM_RET && payload[0] != CMD_NCASM_NOTIFY) return null

        return when (version) {
            ProtocolVersion.V2 -> parseV2NcAsm(payload)
            ProtocolVersion.V1 -> parseV1NcAsm(payload)
        }
    }

    private fun parseV2NcAsm(payload: ByteArray): NcAsmState? {
        if (payload.size !in 6..9) return null
        val inquired = payload[1]
        if (inquired != V2_INQUIRED_NCASM_WIND &&
            inquired != V2_INQUIRED_NCASM_STD &&
            inquired != V2_INQUIRED_NCASM_XM6 &&
            inquired != 0x22.toByte()
        ) {
            return null
        }
        // Some models (e.g., XM6 on 0x17) return all-zero dummy bytes; ignore non-state replies.
        if (inquired == V2_INQUIRED_NCASM_WIND && payload.size >= 7 && payload[2] == 0x00.toByte() &&
            payload.drop(2).all { it == 0x00.toByte() }
        ) {
            return null
        }

        // WF-1000XM4 returns 8 bytes (byte[5] = wind noise reduction 0x02/0x03) on inquired 0x15 or 0x17.
        val includesWind = payload.size >= 8 &&
            (inquired == V2_INQUIRED_NCASM_WIND || inquired == V2_INQUIRED_NCASM_STD)
        val noNoiseCancelling = (inquired == 0x22.toByte())

        val enabled = payload[3] != 0x00.toByte()
        val mode = when {
            !enabled -> NcAsmMode.OFF
            includesWind -> when (payload[5].toInt() and 0xff) {
                0x03, 0x05 -> NcAsmMode.WIND_NOISE_REDUCTION
                0x02 -> if (payload[4] == 0x01.toByte()) NcAsmMode.AMBIENT_SOUND else NcAsmMode.NOISE_CANCELLING
                else -> if (payload[4] == 0x01.toByte()) NcAsmMode.AMBIENT_SOUND else NcAsmMode.NOISE_CANCELLING
            }
            noNoiseCancelling -> NcAsmMode.AMBIENT_SOUND
            else -> if (payload[4] == 0x01.toByte()) NcAsmMode.AMBIENT_SOUND else NcAsmMode.NOISE_CANCELLING
        }

        val voiceIdx = if (includesWind) 6 else payload.size - 2
        val levelIdx = if (includesWind) 7 else payload.size - 1
        if (voiceIdx < 4 || levelIdx >= payload.size) return null

        val focusOnVoice = payload[voiceIdx] == 0x01.toByte()
        val rawLevel = (payload[levelIdx].toInt() and 0xff).coerceIn(0, MAX_AMBIENT_LEVEL)

        return NcAsmState(
            mode = mode,
            focusOnVoice = focusOnVoice,
            ambientLevel = rawLevel,
            includesWindNoiseReduction = includesWind,
            inquiredType = inquired
        )
    }

    private fun parseV1NcAsm(payload: ByteArray): NcAsmState? {
        if (payload.size != 8 || payload[1] != V1_INQUIRED_NCASM) return null
        val enabled = payload[2] != 0x00.toByte()
        val ncSettingType = payload[3]
        val ncValue = payload[4]
        val asmSettingType = payload[5]
        val focusOnVoice = payload[6] != 0x00.toByte()
        val rawLevel = (payload[7].toInt() and 0xff).coerceIn(0, MAX_AMBIENT_LEVEL)

        val mode = when {
            !enabled -> NcAsmMode.OFF
            ncValue == 0x00.toByte() && rawLevel > 0 -> NcAsmMode.AMBIENT_SOUND
            ncSettingType == 0x02.toByte() && ncValue == 0x01.toByte() -> NcAsmMode.WIND_NOISE_REDUCTION
            else -> NcAsmMode.NOISE_CANCELLING
        }

        return NcAsmState(
            mode = mode,
            focusOnVoice = mode == NcAsmMode.AMBIENT_SOUND && focusOnVoice,
            ambientLevel = rawLevel,
            includesWindNoiseReduction = ncSettingType == 0x02.toByte(),
            inquiredType = V1_INQUIRED_NCASM,
            v1NcSettingType = ncSettingType,
            v1AsmSettingType = asmSettingType
        )
    }

    fun buildSetNcAsmPayload(
        version: ProtocolVersion,
        targetMode: NcAsmMode,
        focusOnVoice: Boolean = false,
        ambientLevel: Int = MAX_AMBIENT_LEVEL,
        includesWindNoiseReduction: Boolean = true,
        inquiredType: Byte? = null,
        v1NcSettingType: Byte = 0x02,
        v1AsmSettingType: Byte = 0x01
    ): ByteArray {
        val clampedLevel = ambientLevel.coerceIn(MIN_AMBIENT_LEVEL, MAX_AMBIENT_LEVEL)
        return when (version) {
            ProtocolVersion.V2 -> {
                val typeByte = inquiredType ?: V2_INQUIRED_NCASM_WIND
                val effectByte: Byte = if (targetMode == NcAsmMode.OFF) 0x00 else 0x01
                val asmSelectByte: Byte = if (targetMode == NcAsmMode.AMBIENT_SOUND) 0x01 else 0x00
                val voiceByte: Byte = if (focusOnVoice && targetMode == NcAsmMode.AMBIENT_SOUND) 0x01 else 0x00
                val levelByte: Byte = clampedLevel.toByte()

                if (includesWindNoiseReduction &&
                    (typeByte == V2_INQUIRED_NCASM_WIND || typeByte == V2_INQUIRED_NCASM_STD)
                ) {
                    val windByte: Byte = if (targetMode == NcAsmMode.WIND_NOISE_REDUCTION) 0x03 else 0x02
                    byteArrayOf(
                        CMD_NCASM_SET,
                        typeByte,
                        0x01,
                        effectByte,
                        asmSelectByte,
                        windByte,
                        voiceByte,
                        levelByte
                    )
                } else {
                    byteArrayOf(
                        CMD_NCASM_SET,
                        typeByte,
                        0x01,
                        effectByte,
                        asmSelectByte,
                        voiceByte,
                        levelByte
                    )
                }
            }
            ProtocolVersion.V1 -> {
                val effectByte: Byte = if (targetMode == NcAsmMode.OFF) 0x00 else 0x11
                val ncValue: Byte = when (targetMode) {
                    NcAsmMode.NOISE_CANCELLING -> if (v1NcSettingType == 0x02.toByte()) 0x02 else 0x01
                    NcAsmMode.WIND_NOISE_REDUCTION -> 0x01
                    NcAsmMode.AMBIENT_SOUND, NcAsmMode.OFF -> 0x00
                }
                val voiceByte: Byte = if (focusOnVoice && targetMode == NcAsmMode.AMBIENT_SOUND) 0x01 else 0x00
                val levelByte: Byte = when (targetMode) {
                    NcAsmMode.AMBIENT_SOUND -> clampedLevel.toByte()
                    else -> 0x00
                }
                byteArrayOf(
                    CMD_NCASM_SET,
                    V1_INQUIRED_NCASM,
                    effectByte,
                    v1NcSettingType,
                    ncValue,
                    v1AsmSettingType,
                    voiceByte,
                    levelByte
                )
            }
        }
    }

    fun buildV2BatteryRequest(version: ProtocolVersion, subType: Byte): ByteArray? {
        if (version != ProtocolVersion.V2) return null
        return byteArrayOf(CMD_V2_BATTERY_GET, subType)
    }

    fun parseV2BatteryReply(payload: ByteArray, current: BatterySnapshot = BatterySnapshot()): BatterySnapshot? {
        if (payload.size < 4 || payload[0] != CMD_V2_BATTERY_RET) return null
        return when (payload[1]) {
            BATTERY_SUB_DUAL, BATTERY_SUB_DUAL2 -> {
                if (payload.size < 6) return null
                val left = payload[2].toInt() and 0xff
                val right = payload[4].toInt() and 0xff
                current.copy(
                    leftPercent = if (left > 0) left else -1,
                    leftCharging = payload[3] == 0x01.toByte(),
                    rightPercent = if (right > 0) right else -1,
                    rightCharging = payload[5] == 0x01.toByte()
                )
            }
            BATTERY_SUB_CASE -> {
                val caseLevel = payload[2].toInt() and 0xff
                current.copy(
                    casePercent = if (caseLevel > 0) caseLevel else current.casePercent,
                    caseCharging = payload[3] == 0x01.toByte()
                )
            }
            BATTERY_SUB_SINGLE -> {
                val level = payload[2].toInt() and 0xff
                current.copy(
                    leftPercent = level,
                    leftCharging = payload[3] == 0x01.toByte(),
                    rightPercent = level,
                    rightCharging = payload[3] == 0x01.toByte()
                )
            }
            else -> null
        }
    }
}
