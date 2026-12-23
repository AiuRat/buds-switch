package com.xm4widget.app.protocol

enum class ProtocolVersion {
    V1,
    V2
}

enum class MessageType(val code: Byte) {
    ACK(0x01),
    COMMAND_1(0x0c),
    COMMAND_2(0x0e);

    companion object {
        fun fromCode(code: Byte): MessageType? = entries.firstOrNull { it.code == code }
    }
}

enum class NcAsmMode {
    NOISE_CANCELLING,
    AMBIENT_SOUND,
    WIND_NOISE_REDUCTION,
    OFF
}

data class NcAsmState(
    val mode: NcAsmMode,
    val focusOnVoice: Boolean = false,
    val ambientLevel: Int = 20,
    val includesWindNoiseReduction: Boolean = true,
    val inquiredType: Byte = 0x17,
    val v1NcSettingType: Byte = 0x02,
    val v1AsmSettingType: Byte = 0x01
)

data class BatterySnapshot(
    val leftPercent: Int = -1,
    val leftCharging: Boolean = false,
    val rightPercent: Int = -1,
    val rightCharging: Boolean = false,
    val casePercent: Int = -1,
    val caseCharging: Boolean = false
)

data class SonyMessage(
    val type: MessageType,
    val sequenceNumber: Int,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SonyMessage) return false
        return type == other.type &&
            sequenceNumber == other.sequenceNumber &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + sequenceNumber
        result = 31 * result + payload.contentHashCode()
        return result
    }
}
