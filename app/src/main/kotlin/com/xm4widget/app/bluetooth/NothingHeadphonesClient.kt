package com.xm4widget.app.bluetooth

import android.util.Log
import com.xm4widget.app.protocol.BatterySnapshot
import com.xm4widget.app.protocol.HeadsetCapabilities
import com.xm4widget.app.protocol.NcAsmMode
import com.xm4widget.app.protocol.NothingCodec
import com.xm4widget.app.protocol.NothingFrameAccumulator
import kotlinx.coroutines.delay

data class NothingSyncSnapshot(
    val mode: NcAsmMode,
    val battery: BatterySnapshot?,
    val firmware: String?
)

/**
 * Client for Nothing / CMF RFCOMM protocol over [SonyTransport].
 */
class NothingHeadphonesClient(
    private val transport: SonyTransport,
    private val deviceName: String,
    private val capabilities: HeadsetCapabilities,
    private val readTimeoutMs: Long = 500L
) {
    private val accumulator = NothingFrameAccumulator()
    private var opId = 0

    private fun nextOp(): Int {
        opId += 1
        if (opId > 250) opId = 1
        return opId
    }

    suspend fun syncState(): NothingSyncSnapshot {
        val batteryReq = NothingCodec.encodeFrame(NothingCodec.CMD_BATTERY_READ, nextOp())
        val firmwareReq = NothingCodec.encodeFrame(NothingCodec.CMD_FIRMWARE_READ, nextOp())
        val ancReq = NothingCodec.encodeFrame(NothingCodec.CMD_ANC_READ, nextOp())

        Log.d("XM4Proto", "Nothing TX battery/fw/anc")
        transport.send(batteryReq)
        delay(35)
        transport.send(firmwareReq)
        delay(35)
        transport.send(ancReq)

        var mode: NcAsmMode? = null
        var battery: BatterySnapshot? = null
        var firmware: String? = null

        val deadline = System.currentTimeMillis() + 1200L
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceIn(60L, readTimeoutMs)
            val chunk = transport.receiveChunk(remaining) ?: break
            Log.d("XM4Proto", "Nothing RX chunk (${chunk.size}B): ${chunk.toHex()}")
            val frames = accumulator.feed(chunk)
            for (frame in frames) {
                Log.d("XM4Proto", "Nothing RX cmd=0x%04x len=${frame.bytes.size}".format(frame.commandId))
                NothingCodec.parseBattery(frame, battery ?: BatterySnapshot())?.let {
                    battery = it
                }
                NothingCodec.parseFirmware(frame)?.let {
                    firmware = it
                }
                NothingCodec.parseAncMode(frame)?.let {
                    mode = it
                }
            }
            if (mode != null && battery != null && firmware != null) {
                break
            }
        }

        val resolvedMode = mode ?: NcAsmMode.OFF
        return NothingSyncSnapshot(
            mode = resolvedMode,
            battery = battery,
            firmware = firmware
        )
    }

    suspend fun setAncMode(requestedMode: NcAsmMode): NcAsmMode {
        val effectiveMode = if (!capabilities.supportsTransparency && requestedMode == NcAsmMode.AMBIENT_SOUND) {
            NcAsmMode.OFF
        } else {
            requestedMode
        }
        val payload = NothingCodec.buildAncSetPayload(
            mode = effectiveMode,
            supportsTransparency = capabilities.supportsTransparency
        )
        val frame = NothingCodec.encodeFrame(NothingCodec.CMD_ANC_SET, nextOp(), payload)
        Log.d("XM4Proto", "Nothing TX ANC set ($effectiveMode): ${frame.toHex()}")
        transport.send(frame)
        // Drain up to 250ms for Nothing's write ack (0x700F) or ANC push (0xE003).
        val deadline = System.currentTimeMillis() + 250L
        var observedMode: NcAsmMode? = null
        var gotAck = false
        while (System.currentTimeMillis() < deadline && !gotAck) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(30L)
            val chunk = transport.receiveChunk(remaining) ?: break
            val frames = accumulator.feed(chunk)
            for (f in frames) {
                if (f.commandId == 0x700F) gotAck = true
                NothingCodec.parseAncMode(f)?.let { observedMode = it }
            }
        }
        return observedMode ?: effectiveMode
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02x".format(it) }
}
