package com.xm4widget.app.data

import android.content.Context
import com.xm4widget.app.protocol.BatterySnapshot
import com.xm4widget.app.protocol.HeadsetBrand
import com.xm4widget.app.protocol.NcAsmMode

class WidgetPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (!prefs.getBoolean(KEY_AMBIENT_20_MIGRATED, false)) {
            prefs.edit()
                .putInt(KEY_AMBIENT_LEVEL, DEFAULT_AMBIENT_LEVEL)
                .putBoolean(KEY_AMBIENT_20_MIGRATED, true)
                .apply()
        }
    }

    var deviceAddress: String?
        get() = prefs.getString(KEY_DEVICE_ADDRESS, null)
        set(value) = prefs.edit().putString(KEY_DEVICE_ADDRESS, value).apply()

    var deviceName: String?
        get() = prefs.getString(KEY_DEVICE_NAME, null)
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    var deviceBrand: HeadsetBrand
        get() {
            val raw = prefs.getString(KEY_DEVICE_BRAND, HeadsetBrand.SONY.name)
            return runCatching { HeadsetBrand.valueOf(raw ?: "") }.getOrDefault(HeadsetBrand.SONY)
        }
        set(value) = prefs.edit().putString(KEY_DEVICE_BRAND, value.name).apply()

    var supportsTransparency: Boolean
        get() = prefs.getBoolean(KEY_SUPPORTS_TRANSPARENCY, true)
        set(value) = prefs.edit().putBoolean(KEY_SUPPORTS_TRANSPARENCY, value).apply()

    var currentMode: NcAsmMode
        get() {
            val raw = prefs.getString(KEY_CURRENT_MODE, NcAsmMode.NOISE_CANCELLING.name)
            return runCatching { NcAsmMode.valueOf(raw ?: "") }.getOrDefault(NcAsmMode.NOISE_CANCELLING)
        }
        set(value) = prefs.edit().putString(KEY_CURRENT_MODE, value.name).apply()

    var ambientLevel: Int
        get() = prefs.getInt(KEY_AMBIENT_LEVEL, DEFAULT_AMBIENT_LEVEL).coerceIn(1, 20)
        set(value) = prefs.edit().putInt(KEY_AMBIENT_LEVEL, value.coerceIn(1, 20)).apply()

    var focusOnVoice: Boolean
        get() = prefs.getBoolean(KEY_FOCUS_ON_VOICE, false)
        set(value) = prefs.edit().putBoolean(KEY_FOCUS_ON_VOICE, value).apply()

    var tapActiveTurnsOff: Boolean
        get() = prefs.getBoolean(KEY_TAP_ACTIVE_OFF, false)
        set(value) = prefs.edit().putBoolean(KEY_TAP_ACTIVE_OFF, value).apply()

    var cachedProtocolVersion: String?
        get() = prefs.getString(KEY_PROTOCOL_VERSION, null)
        set(value) = prefs.edit().putString(KEY_PROTOCOL_VERSION, value).apply()

    var cachedInquiredType: Int
        get() = prefs.getInt(KEY_INQUIRED_TYPE, -1)
        set(value) = prefs.edit().putInt(KEY_INQUIRED_TYPE, value).apply()

    var cachedIncludesWind: Boolean
        get() = prefs.getBoolean(KEY_INCLUDES_WIND, true)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDES_WIND, value).apply()

    var isBusy: Boolean
        get() = prefs.getBoolean(KEY_IS_BUSY, false)
        set(value) = prefs.edit().putBoolean(KEY_IS_BUSY, value).apply()

    var isConnected: Boolean
        get() = prefs.getBoolean(KEY_IS_CONNECTED, false)
        set(value) = prefs.edit().putBoolean(KEY_IS_CONNECTED, value).apply()

    var lastStatus: String
        get() = prefs.getString(KEY_LAST_STATUS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_STATUS, value).apply()

    var lastLog: String
        get() = prefs.getString(KEY_LAST_LOG, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_LOG, value).apply()

    fun saveBattery(snapshot: BatterySnapshot?) {
        val edit = prefs.edit()
        if (snapshot == null) {
            edit.remove(KEY_BAT_L).remove(KEY_BAT_R).remove(KEY_BAT_C)
        } else {
            edit.putInt(KEY_BAT_L, snapshot.leftPercent)
                .putInt(KEY_BAT_R, snapshot.rightPercent)
                .putInt(KEY_BAT_C, snapshot.casePercent)
        }
        edit.apply()
    }

    fun getBattery(): BatterySnapshot? {
        val l = prefs.getInt(KEY_BAT_L, -1)
        val r = prefs.getInt(KEY_BAT_R, -1)
        val c = prefs.getInt(KEY_BAT_C, -1)
        if (l < 0 && r < 0 && c < 0) return null
        return BatterySnapshot(leftPercent = l, rightPercent = r, casePercent = c)
    }

    companion object {
        private const val PREFS_NAME = "xm4_widget_prefs"
        private const val KEY_DEVICE_ADDRESS = "device_address"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_DEVICE_BRAND = "device_brand"
        private const val KEY_SUPPORTS_TRANSPARENCY = "supports_transparency"
        private const val KEY_CURRENT_MODE = "current_mode"
        private const val KEY_AMBIENT_LEVEL = "ambient_level"
        private const val KEY_AMBIENT_20_MIGRATED = "ambient_20_migrated_v121"
        private const val DEFAULT_AMBIENT_LEVEL = 20
        private const val KEY_FOCUS_ON_VOICE = "focus_on_voice"
        private const val KEY_TAP_ACTIVE_OFF = "tap_active_off"
        private const val KEY_IS_BUSY = "is_busy"
        private const val KEY_IS_CONNECTED = "is_connected"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_LOG = "last_log"
        private const val KEY_BAT_L = "bat_l"
        private const val KEY_BAT_R = "bat_r"
        private const val KEY_BAT_C = "bat_c"
        private const val KEY_PROTOCOL_VERSION = "protocol_version"
        private const val KEY_INQUIRED_TYPE = "inquired_type"
        private const val KEY_INCLUDES_WIND = "includes_wind"
    }
}
