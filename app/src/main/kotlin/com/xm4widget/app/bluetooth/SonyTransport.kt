package com.xm4widget.app.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.xm4widget.app.protocol.HeadsetBrand
import com.xm4widget.app.protocol.HeadsetCapabilities
import com.xm4widget.app.protocol.NothingCodec
import com.xm4widget.app.protocol.ProtocolException
import com.xm4widget.app.protocol.ProtocolVersion
import com.xm4widget.app.protocol.SonyNcAsmCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.util.UUID

interface SonyTransport : Closeable {
    val protocolHint: ProtocolVersion
    val isAlive: Boolean
        get() = true
    suspend fun send(bytes: ByteArray)
    suspend fun receiveChunk(timeoutMs: Long): ByteArray?
}

data class PairedDeviceInfo(
    val name: String,
    val address: String,
    val brand: HeadsetBrand?,
    val capabilities: HeadsetCapabilities?,
    val isConnectedNow: Boolean = false
) {
    val isSupported: Boolean
        get() = brand != null
}

class BluetoothPermissionMissingException :
    SecurityException("Missing BLUETOOTH_CONNECT permission")

class BluetoothDisabledException :
    IllegalStateException("Bluetooth is turned off")

class DeviceNotFoundException(message: String) :
    IllegalStateException(message)

object AndroidBluetoothConnector {
    fun hasConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        val adapter = getAdapter(context) ?: return false
        return adapter.isEnabled
    }

    @SuppressLint("MissingPermission")
    fun classifyBrand(device: BluetoothDevice): HeadsetBrand? {
        val uuids = device.uuids?.map { it.uuid }.orEmpty().toSet()
        if (SonyNcAsmCodec.SERVICE_UUID_V2 in uuids || SonyNcAsmCodec.SERVICE_UUID_V1 in uuids) {
            return HeadsetBrand.SONY
        }
        if (NothingCodec.CONTROL_UUID in uuids) {
            return HeadsetBrand.NOTHING
        }
        val lower = device.name?.lowercase().orEmpty()
        return when {
            lower.contains("wf-") || lower.contains("wh-") || lower.contains("linkbuds") || lower.contains("sony") ->
                HeadsetBrand.SONY
            lower.contains("ear (") || lower.contains("nothing") || lower.contains("cmf buds") ||
                lower.contains("cmf headphone") || lower.contains("cmf neckband") || lower.contains("cmf clip") ->
                HeadsetBrand.NOTHING
            else -> null
        }
    }

    @SuppressLint("MissingPermission")
    private fun getConnectedAudioAddresses(context: Context): Set<String> {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptySet()
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val addresses = mutableSetOf<String>()
        for (dev in outputs) {
            val isBtType = dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                        dev.type == AudioDeviceInfo.TYPE_HEARING_AID))
            if (!isBtType) continue
            val addr = dev.address
            if (!addr.isNullOrBlank()) {
                addresses.add(addr.uppercase())
            }
        }
        return addresses
    }

    @SuppressLint("MissingPermission")
    fun detectConnectedDevice(context: Context, preferredAddress: String?): PairedDeviceInfo? {
        if (!hasConnectPermission(context)) return null
        val adapter = getAdapter(context) ?: return null
        if (!adapter.isEnabled) return null

        val activeAddresses = getConnectedAudioAddresses(context)
        if (activeAddresses.isEmpty()) return null

        val paired = listPairedDevices(context)
        val connectedSupported = paired.filter { it.isSupported && it.address.uppercase() in activeAddresses }
        if (connectedSupported.isEmpty()) return null

        if (!preferredAddress.isNullOrBlank()) {
            connectedSupported.firstOrNull { it.address.equals(preferredAddress, ignoreCase = true) }?.let {
                return it
            }
        }
        return connectedSupported.first()
    }

    @SuppressLint("MissingPermission")
    fun isDeviceConnectedNow(context: Context, preferredAddress: String?): Boolean {
        if (!hasConnectPermission(context)) return false
        val adapter = getAdapter(context) ?: return false
        if (!adapter.isEnabled) return false

        if (detectConnectedDevice(context, preferredAddress) != null) {
            return true
        }

        val a2dpState = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP)
        }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
        val hfpState = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
        }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)

        if (a2dpState == BluetoothProfile.STATE_DISCONNECTED &&
            hfpState == BluetoothProfile.STATE_DISCONNECTED
        ) {
            return false
        }
        return false
    }

    @SuppressLint("MissingPermission")
    fun listPairedDevices(context: Context): List<PairedDeviceInfo> {
        if (!hasConnectPermission(context)) throw BluetoothPermissionMissingException()
        val adapter = getAdapter(context) ?: return emptyList()
        if (!adapter.isEnabled) throw BluetoothDisabledException()

        val activeAddresses = getConnectedAudioAddresses(context)

        return adapter.bondedDevices
            .orEmpty()
            .map { device ->
                val name = device.name?.takeIf { it.isNotBlank() } ?: device.address
                val brand = classifyBrand(device)
                val caps = brand?.let { HeadsetCapabilities.forDevice(it, name) }
                val connected = device.address.uppercase() in activeAddresses
                PairedDeviceInfo(
                    name = name,
                    address = device.address,
                    brand = brand,
                    capabilities = caps,
                    isConnectedNow = connected
                )
            }
            .sortedWith(
                compareByDescending<PairedDeviceInfo> { it.isSupported && it.isConnectedNow }
                    .thenByDescending { it.isSupported }
                    .thenByDescending { it.isConnectedNow }
                    .thenBy { it.name.lowercase() }
            )
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(
        context: Context,
        preferredAddress: String?,
        connectTimeoutMs: Long = 4500L
    ): Pair<PairedDeviceInfo, SonyTransport> = withContext(Dispatchers.IO) {
        if (!hasConnectPermission(context)) throw BluetoothPermissionMissingException()
        val adapter = getAdapter(context) ?: throw DeviceNotFoundException("Bluetooth unavailable")
        if (!adapter.isEnabled) throw BluetoothDisabledException()

        val bonded = adapter.bondedDevices.orEmpty()
        val connectedAuto = detectConnectedDevice(context, preferredAddress)

        val chosenInfo = connectedAuto ?: run {
            val all = listPairedDevices(context)
            when {
                !preferredAddress.isNullOrBlank() ->
                    all.firstOrNull { it.address.equals(preferredAddress, ignoreCase = true) }
                        ?: all.firstOrNull { it.isSupported }
                else -> all.firstOrNull { it.isSupported }
            }
        } ?: throw DeviceNotFoundException("Поддерживаемые наушники не найдены")

        val targetDevice = bonded.firstOrNull { it.address.equals(chosenInfo.address, ignoreCase = true) }
            ?: runCatching { adapter.getRemoteDevice(chosenInfo.address) }.getOrNull()
            ?: throw DeviceNotFoundException("Устройство ${chosenInfo.name} не найдено")

        val resolvedBrand = chosenInfo.brand ?: classifyBrand(targetDevice) ?: HeadsetBrand.SONY
        val resolvedCaps = chosenInfo.capabilities ?: HeadsetCapabilities.forDevice(resolvedBrand, chosenInfo.name)
        val finalInfo = chosenInfo.copy(brand = resolvedBrand, capabilities = resolvedCaps)

        val candidates: List<Pair<UUID, ProtocolVersion>> = when (resolvedBrand) {
            HeadsetBrand.NOTHING -> listOf(NothingCodec.CONTROL_UUID to ProtocolVersion.V2)
            HeadsetBrand.SONY -> resolveSonyUuidOrder(targetDevice)
        }

        var lastError: Throwable? = null
        for ((uuid, version) in candidates) {
            repeat(2) { attempt ->
                var socket: BluetoothSocket? = null
                try {
                    socket = targetDevice.createRfcommSocketToServiceRecord(uuid)
                    withTimeout(connectTimeoutMs) {
                        socket.connect()
                    }
                    return@withContext finalInfo to AndroidRfcommTransport(socket, version)
                } catch (ce: CancellationException) {
                    runCatching { socket?.close() }
                    throw ce
                } catch (t: Throwable) {
                    runCatching { socket?.close() }
                    lastError = t
                    if (attempt == 0) {
                        kotlinx.coroutines.delay(250L)
                    }
                }
            }
        }

        throw IOException(
            "Не удалось подключиться к ${finalInfo.name} (${lastError?.message ?: "ошибка RFCOMM"})",
            lastError
        )
    }

    @SuppressLint("MissingPermission")
    private fun resolveSonyUuidOrder(device: BluetoothDevice): List<Pair<UUID, ProtocolVersion>> {
        val uuids = device.uuids?.map { it.uuid }.orEmpty().toSet()
        val hasV2 = SonyNcAsmCodec.SERVICE_UUID_V2 in uuids
        val hasV1 = SonyNcAsmCodec.SERVICE_UUID_V1 in uuids
        return when {
            hasV2 && !hasV1 -> listOf(
                SonyNcAsmCodec.SERVICE_UUID_V2 to ProtocolVersion.V2,
                SonyNcAsmCodec.SERVICE_UUID_V1 to ProtocolVersion.V1
            )
            hasV1 && !hasV2 -> listOf(
                SonyNcAsmCodec.SERVICE_UUID_V1 to ProtocolVersion.V1,
                SonyNcAsmCodec.SERVICE_UUID_V2 to ProtocolVersion.V2
            )
            else -> listOf(
                SonyNcAsmCodec.SERVICE_UUID_V2 to ProtocolVersion.V2,
                SonyNcAsmCodec.SERVICE_UUID_V1 to ProtocolVersion.V1
            )
        }
    }

    private fun getAdapter(context: Context): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }
}

private class AndroidRfcommTransport(
    private val socket: BluetoothSocket,
    override val protocolHint: ProtocolVersion
) : SonyTransport {
    private val incoming = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    @Volatile
    private var closed = false

    override val isAlive: Boolean
        get() = !closed && socket.isConnected && !readerJob.isCompleted

    private val readerJob: Job = CoroutineScope(Dispatchers.IO).launch {
        val buf = ByteArray(2048)
        try {
            val stream = socket.inputStream
            while (!closed) {
                val read = stream.read(buf)
                if (read <= 0) break
                incoming.trySend(buf.copyOf(read))
            }
        } catch (_: IOException) {
            // Socket closed or disconnected
        } finally {
            closed = true
            incoming.close()
        }
    }

    override suspend fun send(bytes: ByteArray) = withContext(Dispatchers.IO) {
        try {
            val out = socket.outputStream
            out.write(bytes)
            out.flush()
        } catch (e: IOException) {
            closed = true
            throw ProtocolException("Bluetooth send failed: ${e.message}", e)
        }
    }

    override suspend fun receiveChunk(timeoutMs: Long): ByteArray? {
        return withTimeoutOrNull(timeoutMs) {
            incoming.receiveCatching().getOrNull()
        }
    }

    override fun close() {
        closed = true
        readerJob.cancel()
        runCatching { socket.close() }
        incoming.close()
    }
}
