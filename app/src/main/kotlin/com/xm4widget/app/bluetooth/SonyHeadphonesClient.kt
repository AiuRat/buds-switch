package com.xm4widget.app.bluetooth

import com.xm4widget.app.protocol.BatterySnapshot
import com.xm4widget.app.protocol.FrameAccumulator
import com.xm4widget.app.protocol.MessageType
import com.xm4widget.app.protocol.NcAsmMode
import com.xm4widget.app.protocol.NcAsmState
import com.xm4widget.app.protocol.ProtocolException
import com.xm4widget.app.protocol.ProtocolVersion
import com.xm4widget.app.protocol.SonyFrameCodec
import com.xm4widget.app.protocol.SonyMessage
import com.xm4widget.app.protocol.SonyNcAsmCodec

/**
 * Stateful Sony MDR RFCOMM session over a [SonyTransport].
 * Handles 1-bit alternating sequence numbers, automatic ACKs for device commands,
 * V1/V2 protocol negotiation, and WF-1000XM4 NC/ASM switching.
 */
class SonyHeadphonesClient(
    private val transport: SonyTransport,
    private val readTimeoutMs: Long = 800L
) {
    private val accumulator = FrameAccumulator()
    private val pendingFrames = ArrayDeque<ByteArray>()
    private var seqNumber: Int = 0
    var protocolVersion: ProtocolVersion = transport.protocolHint
        private set

    suspend fun initDevice(maxAttempts: Int = 3, attemptTimeoutMs: Long = 850L): ProtocolVersion {
        val initReq = SonyNcAsmCodec.buildInitRequest()
        var lastError: Throwable? = null

        repeat(maxAttempts) {
            try {
                val reply = sendCommandAndReadResponse(
                    payload = initReq,
                    expectedCommandId = SonyNcAsmCodec.CMD_INIT_REPLY,
                    expectedSubType = null,
                    timeoutMs = attemptTimeoutMs
                )
                val detected = SonyNcAsmCodec.parseInitReply(reply)
                if (detected != null) {
                    protocolVersion = detected
                    return detected
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw ProtocolException(
            "Headphones did not respond to init handshake",
            lastError
        )
    }

    suspend fun readNcAsmState(preferredInquiredType: Byte? = null): NcAsmState {
        val baseCandidates = when (protocolVersion) {
            ProtocolVersion.V2 -> listOf(
                SonyNcAsmCodec.V2_INQUIRED_NCASM_STD,
                SonyNcAsmCodec.V2_INQUIRED_NCASM_WIND,
                SonyNcAsmCodec.V2_INQUIRED_NCASM_XM6
            )
            ProtocolVersion.V1 -> listOf(SonyNcAsmCodec.V1_INQUIRED_NCASM)
        }
        val candidates = if (preferredInquiredType != null && preferredInquiredType in baseCandidates) {
            listOf(preferredInquiredType) + baseCandidates.filter { it != preferredInquiredType }
        } else {
            baseCandidates
        }

        var lastError: Throwable? = null
        for (inquired in candidates) {
            try {
                val payload = sendCommandAndReadResponse(
                    payload = SonyNcAsmCodec.buildGetNcAsmPayload(protocolVersion, inquired),
                    expectedCommandId = SonyNcAsmCodec.CMD_NCASM_RET,
                    expectedSubType = inquired,
                    timeoutMs = 650L
                )
                val parsed = SonyNcAsmCodec.parseNcAsmPayload(protocolVersion, payload)
                if (parsed != null) return parsed
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw ProtocolException("Failed to query current ANC/Ambient state", lastError)
    }

    suspend fun setNcAsmMode(
        targetMode: NcAsmMode,
        ambientLevel: Int,
        focusOnVoice: Boolean,
        currentState: NcAsmState? = null
    ): NcAsmState {
        val state = currentState ?: runCatching { readNcAsmState() }.getOrNull()
        val includesWind = state?.includesWindNoiseReduction ?: (protocolVersion == ProtocolVersion.V2)
        val inquired = state?.inquiredType ?: when (protocolVersion) {
            ProtocolVersion.V2 -> SonyNcAsmCodec.V2_INQUIRED_NCASM_WIND
            ProtocolVersion.V1 -> SonyNcAsmCodec.V1_INQUIRED_NCASM
        }
        val effectiveAmbientLevel = ambientLevel.coerceIn(
            SonyNcAsmCodec.MIN_AMBIENT_LEVEL,
            SonyNcAsmCodec.MAX_AMBIENT_LEVEL
        )

        val cmd = SonyNcAsmCodec.buildSetNcAsmPayload(
            version = protocolVersion,
            targetMode = targetMode,
            focusOnVoice = focusOnVoice,
            ambientLevel = effectiveAmbientLevel,
            includesWindNoiseReduction = includesWind,
            inquiredType = inquired,
            v1NcSettingType = state?.v1NcSettingType ?: 0x02,
            v1AsmSettingType = state?.v1AsmSettingType ?: 0x01
        )
        sendCommand(cmd)

        return NcAsmState(
            mode = targetMode,
            focusOnVoice = focusOnVoice && targetMode == NcAsmMode.AMBIENT_SOUND,
            ambientLevel = effectiveAmbientLevel,
            includesWindNoiseReduction = includesWind,
            inquiredType = inquired,
            v1NcSettingType = state?.v1NcSettingType ?: 0x02,
            v1AsmSettingType = state?.v1AsmSettingType ?: 0x01
        )
    }

    suspend fun readBatteryBestEffort(): BatterySnapshot? {
        if (protocolVersion != ProtocolVersion.V2) return null
        var snapshot = BatterySnapshot()
        var anyRead = false

        for (sub in listOf(SonyNcAsmCodec.BATTERY_SUB_DUAL, SonyNcAsmCodec.BATTERY_SUB_DUAL2)) {
            val req = SonyNcAsmCodec.buildV2BatteryRequest(protocolVersion, sub) ?: continue
            val resp = runCatching {
                sendCommandAndReadResponse(
                    payload = req,
                    expectedCommandId = SonyNcAsmCodec.CMD_V2_BATTERY_RET,
                    expectedSubType = sub,
                    timeoutMs = 900L
                )
            }.getOrNull()
            if (resp != null) {
                val parsed = SonyNcAsmCodec.parseV2BatteryReply(resp, snapshot)
                if (parsed != null) {
                    snapshot = parsed
                    anyRead = true
                    break
                }
            }
        }

        if (anyRead) {
            val caseReq = SonyNcAsmCodec.buildV2BatteryRequest(
                protocolVersion,
                SonyNcAsmCodec.BATTERY_SUB_CASE
            )
            if (caseReq != null) {
                val caseResp = runCatching {
                    sendCommandAndReadResponse(
                        payload = caseReq,
                        expectedCommandId = SonyNcAsmCodec.CMD_V2_BATTERY_RET,
                        expectedSubType = SonyNcAsmCodec.BATTERY_SUB_CASE,
                        timeoutMs = 700L
                    )
                }.getOrNull()
                if (caseResp != null) {
                    SonyNcAsmCodec.parseV2BatteryReply(caseResp, snapshot)?.let { snapshot = it }
                }
            }
            return snapshot
        }

        val singleReq = SonyNcAsmCodec.buildV2BatteryRequest(
            protocolVersion,
            SonyNcAsmCodec.BATTERY_SUB_SINGLE
        ) ?: return null
        val singleResp = runCatching {
            sendCommandAndReadResponse(
                payload = singleReq,
                expectedCommandId = SonyNcAsmCodec.CMD_V2_BATTERY_RET,
                expectedSubType = SonyNcAsmCodec.BATTERY_SUB_SINGLE,
                timeoutMs = 900L
            )
        }.getOrNull() ?: return null

        return SonyNcAsmCodec.parseV2BatteryReply(singleResp, snapshot)
    }

    suspend fun sendCommand(payload: ByteArray, type: MessageType = MessageType.COMMAND_1) {
        val frame = SonyFrameCodec.encode(type, seqNumber, payload)
        android.util.Log.d("XM4Proto", "TX cmd seq=$seqNumber payload=${payload.toHex()} frame=${frame.toHex()}")
        seqNumber = SonyFrameCodec.nextSequence(seqNumber)
        transport.send(frame)
        waitForAck(readTimeoutMs)
    }

    suspend fun sendCommandAndReadResponse(
        payload: ByteArray,
        expectedCommandId: Byte,
        expectedSubType: Byte?,
        type: MessageType = MessageType.COMMAND_1,
        timeoutMs: Long = readTimeoutMs
    ): ByteArray {
        val frame = SonyFrameCodec.encode(type, seqNumber, payload)
        android.util.Log.d("XM4Proto", "TX req seq=$seqNumber payload=${payload.toHex()} frame=${frame.toHex()}")
        seqNumber = SonyFrameCodec.nextSequence(seqNumber)
        transport.send(frame)

        repeat(MAX_FRAMES_PER_TRANSACTION) {
            val msg = readNextMessage(timeoutMs)
            if (msg.type == MessageType.ACK) {
                seqNumber = msg.sequenceNumber
                return@repeat
            }
            val p = msg.payload
            if (msg.type == type &&
                p.isNotEmpty() &&
                p[0] == expectedCommandId &&
                (expectedSubType == null || (p.size >= 2 && p[1] == expectedSubType))
            ) {
                return p
            }
        }
        throw ProtocolException("Timed out waiting for response 0x%02x".format(expectedCommandId))
    }

    private suspend fun waitForAck(timeoutMs: Long) {
        repeat(MAX_FRAMES_PER_TRANSACTION) {
            val msg = readNextMessage(timeoutMs)
            if (msg.type == MessageType.ACK) {
                seqNumber = msg.sequenceNumber
                return
            }
        }
        throw ProtocolException("No ACK received from device")
    }

    private suspend fun readNextMessage(timeoutMs: Long): SonyMessage {
        while (true) {
            while (pendingFrames.isEmpty()) {
                val chunk = transport.receiveChunk(timeoutMs)
                    ?: throw ProtocolException("Bluetooth read timed out or disconnected")
                android.util.Log.d("XM4Proto", "RX chunk (${chunk.size}B): ${chunk.toHex()}")
                val extracted = accumulator.feed(chunk)
                for (rawBody in extracted) {
                    pendingFrames.addLast(rawBody)
                }
            }
            val body = pendingFrames.removeFirst()
            val msg = runCatching { SonyFrameCodec.decodeBody(body) }
                .onFailure { android.util.Log.w("XM4Proto", "Decode fail: ${it.message}, body=${body.toHex()}") }
                .getOrNull() ?: continue

            android.util.Log.d("XM4Proto", "RX msg: type=${msg.type} seq=${msg.sequenceNumber} payload=${msg.payload.toHex()}")
            if (msg.type == MessageType.COMMAND_1 || msg.type == MessageType.COMMAND_2) {
                // Device retransmits unacknowledged COMMAND frames until we ACK with toggled seq.
                val ack = SonyFrameCodec.encodeAck(msg.sequenceNumber)
                android.util.Log.d("XM4Proto", "TX ACK: ${ack.toHex()}")
                transport.send(ack)
            }
            return msg
        }
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02x".format(it) }

    companion object {
        private const val MAX_FRAMES_PER_TRANSACTION = 16
    }
}
