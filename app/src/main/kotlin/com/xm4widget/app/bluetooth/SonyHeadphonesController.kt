package com.xm4widget.app.bluetooth

import android.content.Context
import android.util.Log
import com.xm4widget.app.data.WidgetPreferences
import com.xm4widget.app.protocol.BatterySnapshot
import com.xm4widget.app.protocol.HeadsetBrand
import com.xm4widget.app.protocol.HeadsetCapabilities
import com.xm4widget.app.protocol.NcAsmMode
import com.xm4widget.app.protocol.NcAsmState
import com.xm4widget.app.protocol.ProtocolVersion
import com.xm4widget.app.widget.AncWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

data class OperationResult(
    val success: Boolean,
    val mode: NcAsmMode,
    val deviceName: String? = null,
    val brand: HeadsetBrand = HeadsetBrand.SONY,
    val battery: BatterySnapshot? = null,
    val message: String = ""
)

object SonyHeadphonesController {
    private const val SESSION_IDLE_MS = 20_000L

    private val mutex = Mutex()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private sealed interface ProtocolAdapter {
        data class Sony(
            val client: SonyHeadphonesClient,
            val version: ProtocolVersion,
            var cachedState: NcAsmState? = null
        ) : ProtocolAdapter

        data class Nothing(
            val client: NothingHeadphonesClient,
            var currentMode: NcAsmMode = NcAsmMode.OFF,
            var firmware: String? = null
        ) : ProtocolAdapter
    }

    private data class WarmSession(
        val deviceInfo: PairedDeviceInfo,
        val brand: HeadsetBrand,
        val capabilities: HeadsetCapabilities,
        val transport: SonyTransport,
        val adapter: ProtocolAdapter
    )

    private var warmSession: WarmSession? = null
    private var idleCloseJob: Job? = null
    private var postConnectMonitorJob: Job? = null
    private val lastConnectSyncMs = AtomicLong(0L)
    private val lastConnectTriggerMs = AtomicLong(0L)

    /**
     * Thread-safe debounce for redundant ACL/A2DP/HFP broadcasts fired together on connect.
     */
    fun tryReserveConnectSync(minIntervalMs: Long = 2500L): Boolean {
        val now = System.currentTimeMillis()
        while (true) {
            val prev = lastConnectTriggerMs.get()
            if (prev > 0L && now - prev < minIntervalMs) return false
            if (lastConnectTriggerMs.compareAndSet(prev, now)) return true
        }
    }

    suspend fun invalidateSession() = withContext(Dispatchers.IO) {
        postConnectMonitorJob?.cancel()
        postConnectMonitorJob = null
        lastConnectSyncMs.set(0L)
        lastConnectTriggerMs.set(0L)
        mutex.withLock {
            closeWarmSessionLocked()
        }
    }

    /**
     * Runs initial sync after BT connect and (for Sony TWS) monitors briefly (~18s)
     * for 1-earbud Ambient -> 2-earbud ANC firmware auto-switching.
     */
    suspend fun syncAfterConnectAndMonitor(context: Context) {
        val now = System.currentTimeMillis()
        while (true) {
            val prev = lastConnectSyncMs.get()
            if (prev > 0L && now - prev < 1500L) return
            if (lastConnectSyncMs.compareAndSet(prev, now)) break
        }

        val appContext = context.applicationContext
        postConnectMonitorJob?.cancel()

        val initial = syncState(appContext)
        AncWidgetProvider.updateAllWidgets(appContext)
        if (!initial.success || initial.brand != HeadsetBrand.SONY) return

        val bothEarbudsOutInitially = initial.battery != null &&
            initial.battery.leftPercent > 0 &&
            initial.battery.rightPercent > 0
        if (bothEarbudsOutInitially && initial.mode != NcAsmMode.AMBIENT_SOUND) {
            return
        }

        postConnectMonitorJob = sessionScope.launch {
            val checkDelaysMs = longArrayOf(2500L, 2500L, 3000L, 4000L, 5000L)
            var lastMode = initial.mode
            for (waitMs in checkDelaysMs) {
                delay(waitMs)
                if (!AndroidBluetoothConnector.isDeviceConnectedNow(
                        appContext,
                        WidgetPreferences(appContext).deviceAddress
                    )
                ) {
                    break
                }
                val res = syncState(appContext, refreshBattery = false)
                if (res.success) {
                    if (res.mode != lastMode) {
                        Log.d("XM4Proto", "Post-connect mode changed: $lastMode -> ${res.mode}")
                    }
                    AncWidgetProvider.updateAllWidgets(appContext)
                    if (lastMode == NcAsmMode.AMBIENT_SOUND && res.mode == NcAsmMode.NOISE_CANCELLING) {
                        break
                    }
                    lastMode = res.mode
                }
            }
        }
    }

    suspend fun switchToMode(
        context: Context,
        requestedMode: NcAsmMode,
        allowToggleOff: Boolean = false,
        fetchBattery: Boolean = false
    ): OperationResult = withContext(Dispatchers.IO) {
        postConnectMonitorJob?.cancel()
        postConnectMonitorJob = null

        mutex.withLock {
            val t0 = System.currentTimeMillis()
            val prefs = WidgetPreferences(context)
            prefs.isBusy = true
            idleCloseJob?.cancel()

            try {
                for (attempt in 0..1) {
                    val session = getOrCreateSessionLocked(context, prefs)
                    try {
                        val result = when (val adapter = session.adapter) {
                            is ProtocolAdapter.Sony -> switchSony(session, adapter, prefs, requestedMode, allowToggleOff, fetchBattery, t0)
                            is ProtocolAdapter.Nothing -> switchNothing(session, adapter, prefs, requestedMode, allowToggleOff, t0)
                        }
                        scheduleIdleCloseLocked()
                        return@withLock result
                    } catch (t: Throwable) {
                        closeWarmSessionLocked()
                        if (attempt == 0 && warmReconnectWorthTrying(t)) {
                            Log.w("XM4Proto", "Warm session failed, reconnecting once: ${t.message}")
                            continue
                        }
                        throw t
                    }
                }
                error("Unreachable")
            } catch (t: Throwable) {
                closeWarmSessionLocked()
                Log.e("XM4Proto", "switchToMode failed at ${System.currentTimeMillis() - t0}ms", t)
                val msg = humanizeError(t)
                prefs.isConnected = false
                prefs.lastStatus = msg
                prefs.lastLog = "ERR: ${t.javaClass.simpleName}: ${t.message}"
                return@withLock OperationResult(
                    success = false,
                    mode = prefs.currentMode,
                    deviceName = prefs.deviceName,
                    brand = prefs.deviceBrand,
                    message = msg
                )
            } finally {
                prefs.isBusy = false
            }
        }
    }

    suspend fun syncState(
        context: Context,
        refreshBattery: Boolean = true
    ): OperationResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val t0 = System.currentTimeMillis()
            val prefs = WidgetPreferences(context)
            prefs.isBusy = true
            idleCloseJob?.cancel()

            try {
                val session = getOrCreateSessionLocked(context, prefs)
                val result = when (val adapter = session.adapter) {
                    is ProtocolAdapter.Sony -> syncSony(session, adapter, prefs, refreshBattery, t0)
                    is ProtocolAdapter.Nothing -> syncNothing(session, adapter, prefs, t0)
                }
                scheduleIdleCloseLocked()
                return@withLock result
            } catch (t: Throwable) {
                closeWarmSessionLocked()
                Log.e("XM4Proto", "syncState failed at ${System.currentTimeMillis() - t0}ms", t)
                val msg = humanizeError(t)
                prefs.isConnected = false
                prefs.lastStatus = msg
                prefs.lastLog = "SYNC ERR: ${t.javaClass.simpleName}: ${t.message}"
                return@withLock OperationResult(
                    success = false,
                    mode = prefs.currentMode,
                    deviceName = prefs.deviceName,
                    brand = prefs.deviceBrand,
                    message = msg
                )
            } finally {
                prefs.isBusy = false
            }
        }
    }

    private suspend fun switchSony(
        session: WarmSession,
        adapter: ProtocolAdapter.Sony,
        prefs: WidgetPreferences,
        requestedMode: NcAsmMode,
        allowToggleOff: Boolean,
        fetchBattery: Boolean,
        t0: Long
    ): OperationResult {
        val knownState = resolveKnownSonyState(session, adapter, prefs, forceRead = allowToggleOff && prefs.tapActiveTurnsOff)
        val targetMode = if (
            allowToggleOff &&
            prefs.tapActiveTurnsOff &&
            knownState.mode == requestedMode
        ) {
            NcAsmMode.OFF
        } else {
            requestedMode
        }

        val ambientLevel = prefs.ambientLevel
        val applied = adapter.client.setNcAsmMode(
            targetMode = targetMode,
            ambientLevel = ambientLevel,
            focusOnVoice = prefs.focusOnVoice,
            currentState = knownState
        )
        adapter.cachedState = applied

        val battery = if (fetchBattery) adapter.client.readBatteryBestEffort() else prefs.getBattery()
        prefs.currentMode = applied.mode
        prefs.isConnected = true
        if (fetchBattery) prefs.saveBattery(battery)
        val modeTitle = modeLabel(applied.mode, session.capabilities)
        val elapsed = System.currentTimeMillis() - t0
        prefs.lastStatus = "$modeTitle • ${session.deviceInfo.name}"
        prefs.lastLog = "OK ${elapsed}ms (SONY ${adapter.version.name}, 0x%02x, wind=${applied.includesWindNoiseReduction}): $modeTitle, lvl=$ambientLevel"
            .format(applied.inquiredType)
        Log.d("XM4Proto", prefs.lastLog)

        return OperationResult(
            success = true,
            mode = applied.mode,
            deviceName = session.deviceInfo.name,
            brand = HeadsetBrand.SONY,
            battery = battery,
            message = prefs.lastStatus
        )
    }

    private suspend fun syncSony(
        session: WarmSession,
        adapter: ProtocolAdapter.Sony,
        prefs: WidgetPreferences,
        refreshBattery: Boolean,
        t0: Long
    ): OperationResult {
        val preferredInq = prefs.cachedInquiredType.takeIf { it >= 0 }?.toByte()
        val state = adapter.client.readNcAsmState(preferredInquiredType = preferredInq)
        adapter.cachedState = state
        cacheSonyCapabilities(prefs, adapter.version, state)

        val battery = if (refreshBattery) adapter.client.readBatteryBestEffort() else prefs.getBattery()
        prefs.currentMode = state.mode
        // Do not overwrite user's saved ambientLevel with firmware replies:
        // WF-1000XM4 reports 0x0a (10) during automatic Ambient Sound transitions.
        prefs.focusOnVoice = state.focusOnVoice
        prefs.isConnected = true
        if (refreshBattery) prefs.saveBattery(battery)
        val modeTitle = modeLabel(state.mode, session.capabilities)
        val elapsed = System.currentTimeMillis() - t0
        prefs.lastStatus = "$modeTitle • ${session.deviceInfo.name}"
        prefs.lastLog = "SYNC ${elapsed}ms (SONY ${adapter.version.name}, 0x%02x, wind=${state.includesWindNoiseReduction}): $modeTitle, lvl=${state.ambientLevel}"
            .format(state.inquiredType)
        Log.d("XM4Proto", prefs.lastLog)

        return OperationResult(
            success = true,
            mode = state.mode,
            deviceName = session.deviceInfo.name,
            brand = HeadsetBrand.SONY,
            battery = battery,
            message = prefs.lastStatus
        )
    }

    private suspend fun switchNothing(
        session: WarmSession,
        adapter: ProtocolAdapter.Nothing,
        prefs: WidgetPreferences,
        requestedMode: NcAsmMode,
        allowToggleOff: Boolean,
        t0: Long
    ): OperationResult {
        val effectiveRequested = if (!session.capabilities.supportsTransparency && requestedMode == NcAsmMode.AMBIENT_SOUND) {
            NcAsmMode.OFF
        } else if (allowToggleOff && prefs.tapActiveTurnsOff && adapter.currentMode == requestedMode) {
            NcAsmMode.OFF
        } else {
            requestedMode
        }

        val appliedMode = adapter.client.setAncMode(effectiveRequested)
        adapter.currentMode = appliedMode

        prefs.currentMode = appliedMode
        prefs.isConnected = true
        val modeTitle = modeLabel(appliedMode, session.capabilities)
        val elapsed = System.currentTimeMillis() - t0
        prefs.lastStatus = "$modeTitle • ${session.deviceInfo.name}"
        prefs.lastLog = "OK ${elapsed}ms (NOTHING, fw=${adapter.firmware ?: "?"}): $modeTitle"
        Log.d("XM4Proto", prefs.lastLog)

        return OperationResult(
            success = true,
            mode = appliedMode,
            deviceName = session.deviceInfo.name,
            brand = HeadsetBrand.NOTHING,
            battery = prefs.getBattery(),
            message = prefs.lastStatus
        )
    }

    private suspend fun syncNothing(
        session: WarmSession,
        adapter: ProtocolAdapter.Nothing,
        prefs: WidgetPreferences,
        t0: Long
    ): OperationResult {
        val snap = adapter.client.syncState()
        adapter.currentMode = snap.mode
        adapter.firmware = snap.firmware

        prefs.currentMode = snap.mode
        prefs.isConnected = true
        prefs.saveBattery(snap.battery)
        val modeTitle = modeLabel(snap.mode, session.capabilities)
        val elapsed = System.currentTimeMillis() - t0
        prefs.lastStatus = "$modeTitle • ${session.deviceInfo.name}"
        prefs.lastLog = "SYNC ${elapsed}ms (NOTHING, fw=${snap.firmware ?: "?"}): $modeTitle"
        Log.d("XM4Proto", prefs.lastLog)

        return OperationResult(
            success = true,
            mode = snap.mode,
            deviceName = session.deviceInfo.name,
            brand = HeadsetBrand.NOTHING,
            battery = snap.battery,
            message = prefs.lastStatus
        )
    }

    private suspend fun getOrCreateSessionLocked(
        context: Context,
        prefs: WidgetPreferences
    ): WarmSession {
        // Always check which supported device is actually connected right now.
        val connectedNow = AndroidBluetoothConnector.detectConnectedDevice(context, prefs.deviceAddress)
        val targetAddress = connectedNow?.address ?: prefs.deviceAddress

        val existing = warmSession
        if (existing != null && existing.transport.isAlive &&
            (targetAddress.isNullOrBlank() || existing.deviceInfo.address.equals(targetAddress, ignoreCase = true))
        ) {
            return existing
        }

        closeWarmSessionLocked()
        val (deviceInfo, transport) = AndroidBluetoothConnector.connect(
            context = context,
            preferredAddress = targetAddress
        )
        val brand = deviceInfo.brand ?: HeadsetBrand.SONY
        val caps = deviceInfo.capabilities ?: HeadsetCapabilities.forDevice(brand, deviceInfo.name)

        prefs.deviceAddress = deviceInfo.address
        prefs.deviceName = deviceInfo.name
        prefs.deviceBrand = brand
        prefs.supportsTransparency = caps.supportsTransparency

        try {
            val adapter: ProtocolAdapter = when (brand) {
                HeadsetBrand.SONY -> {
                    val client = SonyHeadphonesClient(transport)
                    val version = client.initDevice()
                    ProtocolAdapter.Sony(client = client, version = version)
                }
                HeadsetBrand.NOTHING -> {
                    val client = NothingHeadphonesClient(
                        transport = transport,
                        deviceName = deviceInfo.name,
                        capabilities = caps
                    )
                    ProtocolAdapter.Nothing(client = client)
                }
            }
            val created = WarmSession(
                deviceInfo = deviceInfo,
                brand = brand,
                capabilities = caps,
                transport = transport,
                adapter = adapter
            )
            warmSession = created
            return created
        } catch (t: Throwable) {
            runCatching { transport.close() }
            throw t
        }
    }

    private suspend fun resolveKnownSonyState(
        session: WarmSession,
        adapter: ProtocolAdapter.Sony,
        prefs: WidgetPreferences,
        forceRead: Boolean
    ): NcAsmState {
        if (!forceRead) {
            adapter.cachedState?.let { return it }
            val cachedInq = prefs.cachedInquiredType
            val cachedVer = prefs.cachedProtocolVersion
            if (cachedInq >= 0 && cachedVer == adapter.version.name) {
                return NcAsmState(
                    mode = prefs.currentMode,
                    focusOnVoice = prefs.focusOnVoice,
                    ambientLevel = prefs.ambientLevel,
                    includesWindNoiseReduction = prefs.cachedIncludesWind,
                    inquiredType = cachedInq.toByte()
                )
            }
        }

        val preferredInq = prefs.cachedInquiredType.takeIf { it >= 0 }?.toByte()
        val read = runCatching {
            adapter.client.readNcAsmState(preferredInquiredType = preferredInq)
        }.getOrNull()

        if (read != null) {
            adapter.cachedState = read
            cacheSonyCapabilities(prefs, adapter.version, read)
            return read
        }

        return NcAsmState(
            mode = prefs.currentMode,
            focusOnVoice = prefs.focusOnVoice,
            ambientLevel = prefs.ambientLevel,
            includesWindNoiseReduction = adapter.version == ProtocolVersion.V2,
            inquiredType = if (adapter.version == ProtocolVersion.V2) 0x15 else 0x02
        )
    }

    private fun cacheSonyCapabilities(
        prefs: WidgetPreferences,
        version: ProtocolVersion,
        state: NcAsmState
    ) {
        prefs.cachedProtocolVersion = version.name
        prefs.cachedInquiredType = state.inquiredType.toInt() and 0xff
        prefs.cachedIncludesWind = state.includesWindNoiseReduction
    }

    private fun scheduleIdleCloseLocked() {
        idleCloseJob?.cancel()
        idleCloseJob = sessionScope.launch {
            delay(SESSION_IDLE_MS)
            mutex.withLock {
                closeWarmSessionLocked()
            }
        }
    }

    private fun closeWarmSessionLocked() {
        idleCloseJob?.cancel()
        idleCloseJob = null
        val current = warmSession
        warmSession = null
        runCatching { current?.transport?.close() }
    }

    private fun warmReconnectWorthTrying(t: Throwable): Boolean =
        t !is BluetoothPermissionMissingException &&
            t !is BluetoothDisabledException &&
            t !is DeviceNotFoundException

    fun modeLabel(mode: NcAsmMode, caps: HeadsetCapabilities? = null): String = when (mode) {
        NcAsmMode.NOISE_CANCELLING -> "Шумоподавление"
        NcAsmMode.AMBIENT_SOUND -> "Прозрачность"
        NcAsmMode.WIND_NOISE_REDUCTION -> "Подавление ветра"
        NcAsmMode.OFF -> if (caps?.supportsTransparency == false) "Открытый режим (Выкл)" else "Выкл"
    }

    private fun humanizeError(t: Throwable): String = when (t) {
        is BluetoothPermissionMissingException -> "Нет разрешения Bluetooth"
        is BluetoothDisabledException -> "Bluetooth выключен"
        is DeviceNotFoundException -> "Наушники не найдены"
        else -> "Нет связи с наушниками"
    }
}
