package com.xm4widget.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import com.xm4widget.app.R
import com.xm4widget.app.bluetooth.AndroidBluetoothConnector
import com.xm4widget.app.bluetooth.SonyHeadphonesController
import com.xm4widget.app.data.WidgetPreferences
import com.xm4widget.app.protocol.NcAsmMode
import com.xm4widget.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class AncWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val prefs = WidgetPreferences(context)
        prefs.isBusy = false
        syncConnectionFlag(context, prefs)
        for (appWidgetId in appWidgetIds) {
            renderWidget(context, appWidgetManager, appWidgetId, prefs)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)

        val action = intent.action
        val targetMode = when (action) {
            ACTION_SET_ANC -> NcAsmMode.NOISE_CANCELLING
            ACTION_SET_AMBIENT -> NcAsmMode.AMBIENT_SOUND
            ACTION_REFRESH, ACTION_CHECK_CONNECTION -> null
            else -> return
        }

        if (!AndroidBluetoothConnector.hasConnectPermission(context)) {
            val openApp = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            runCatching { context.startActivity(openApp) }
            updateAllWidgets(context)
            return
        }

        val prefs = WidgetPreferences(context)
        val connectedDevice = AndroidBluetoothConnector.detectConnectedDevice(context, prefs.deviceAddress)
        val connectedNow = connectedDevice != null

        // If earbuds are disconnected, show the clean disconnected state and do not attempt RFCOMM switching.
        if (!connectedNow) {
            prefs.isConnected = false
            prefs.isBusy = false
            prefs.lastStatus = context.getString(R.string.widget_label_disconnected)
            updateAllWidgets(context)
            if (action == ACTION_SET_ANC || action == ACTION_SET_AMBIENT || action == ACTION_CHECK_CONNECTION) {
                CoroutineScope(Dispatchers.IO).launch {
                    SonyHeadphonesController.invalidateSession()
                }
            }
            return
        }

        // Sync active device metadata immediately if the user switched between Sony and Nothing earbuds.
        connectedDevice?.let { dev ->
            prefs.deviceAddress = dev.address
            prefs.deviceName = dev.name
            dev.brand?.let { prefs.deviceBrand = it }
            dev.capabilities?.let { prefs.supportsTransparency = it.supportsTransparency }
        }

        // Connected! If user tapped the disconnected card after a missed broadcast, sync current mode silently.
        if (action == ACTION_CHECK_CONNECTION) {
            prefs.isConnected = true
            prefs.isBusy = true
            updateAllWidgets(context)
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    withTimeoutOrNull(5000L) {
                        SonyHeadphonesController.syncAfterConnectAndMonitor(context.applicationContext)
                    }
                } finally {
                    prefs.isBusy = false
                    updateAllWidgets(context.applicationContext)
                    pendingResult.finish()
                }
            }
            return
        }

        prefs.isConnected = true
        val optimisticMode = if (targetMode != null) {
            if (!prefs.supportsTransparency && targetMode == NcAsmMode.AMBIENT_SOUND) {
                NcAsmMode.OFF
            } else if (prefs.tapActiveTurnsOff && prefs.currentMode == targetMode) {
                NcAsmMode.OFF
            } else {
                targetMode
            }
        } else {
            prefs.currentMode
        }

        // Immediate optimistic UI update so taps feel instantaneous.
        prefs.isBusy = true
        if (targetMode != null) {
            prefs.currentMode = optimisticMode
        }
        updateAllWidgets(context)

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Hard cap well below Android's 10s BroadcastReceiver ANR limit.
                withTimeoutOrNull(6500L) {
                    if (targetMode != null) {
                        SonyHeadphonesController.switchToMode(
                            context = context.applicationContext,
                            requestedMode = targetMode,
                            allowToggleOff = true,
                            fetchBattery = false
                        )
                    } else {
                        SonyHeadphonesController.syncState(context.applicationContext)
                    }
                }
            } finally {
                prefs.isBusy = false
                updateAllWidgets(context.applicationContext)
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_SET_ANC = "com.xm4widget.app.ACTION_SET_ANC"
        const val ACTION_SET_AMBIENT = "com.xm4widget.app.ACTION_SET_AMBIENT"
        const val ACTION_REFRESH = "com.xm4widget.app.ACTION_REFRESH"
        const val ACTION_CHECK_CONNECTION = "com.xm4widget.app.ACTION_CHECK_CONNECTION"

        fun syncConnectionFlag(context: Context, prefs: WidgetPreferences) {
            if (!AndroidBluetoothConnector.hasConnectPermission(context)) {
                prefs.isConnected = false
                return
            }
            val active = AndroidBluetoothConnector.detectConnectedDevice(context, prefs.deviceAddress)
            if (active != null) {
                prefs.isConnected = true
                prefs.deviceAddress = active.address
                prefs.deviceName = active.name
                active.brand?.let { prefs.deviceBrand = it }
                active.capabilities?.let { prefs.supportsTransparency = it.supportsTransparency }
            } else {
                prefs.isConnected = false
            }
        }

        fun updateAllWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, AncWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            val prefs = WidgetPreferences(context)
            for (id in ids) {
                renderWidget(context, manager, id, prefs)
            }
        }

        private fun renderWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
            prefs: WidgetPreferences
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_anc_2x1)
            val hasPerm = AndroidBluetoothConnector.hasConnectPermission(context)
            val btEnabled = AndroidBluetoothConnector.isBluetoothEnabled(context)
            val uiState = WidgetUiState.resolve(
                hasPermission = hasPerm,
                isBluetoothEnabled = btEnabled,
                isDeviceConnected = prefs.isConnected,
                currentMode = prefs.currentMode,
                isBusy = prefs.isBusy
            )

            when (uiState) {
                is WidgetUiState.PermissionMissing -> {
                    views.setViewVisibility(R.id.layout_connected, View.GONE)
                    views.setViewVisibility(R.id.layout_disconnected, View.VISIBLE)
                    views.setTextViewText(R.id.txt_disconnected, "Нет прав Bluetooth")
                    views.setOnClickPendingIntent(
                        R.id.layout_disconnected,
                        createActionPendingIntent(context, ACTION_CHECK_CONNECTION, 103)
                    )
                }
                is WidgetUiState.Disconnected -> {
                    views.setViewVisibility(R.id.layout_connected, View.GONE)
                    views.setViewVisibility(R.id.layout_disconnected, View.VISIBLE)
                    views.setTextViewText(
                        R.id.txt_disconnected,
                        context.getString(R.string.widget_label_disconnected)
                    )
                    views.setOnClickPendingIntent(
                        R.id.layout_disconnected,
                        createActionPendingIntent(context, ACTION_CHECK_CONNECTION, 103)
                    )
                }
                is WidgetUiState.Connected -> {
                    views.setViewVisibility(R.id.layout_connected, View.VISIBLE)
                    views.setViewVisibility(R.id.layout_disconnected, View.GONE)

                    val mode = uiState.activeMode
                    val isAnc = mode == NcAsmMode.NOISE_CANCELLING || mode == NcAsmMode.WIND_NOISE_REDUCTION
                    val isAmbient = mode == NcAsmMode.AMBIENT_SOUND ||
                        (!prefs.supportsTransparency && mode == NcAsmMode.OFF)

                    val ancBg = if (isAnc) R.drawable.widget_pill_anc_active else R.drawable.widget_pill_inactive
                    val ambBg = if (isAmbient) R.drawable.widget_pill_ambient_active else R.drawable.widget_pill_inactive
                    views.setInt(R.id.btn_anc, "setBackgroundResource", ancBg)
                    views.setInt(R.id.btn_ambient, "setBackgroundResource", ambBg)

                    val activeText = Color.WHITE
                    val inactiveText = Color.parseColor("#A3ACB9")
                    val activeIcon = Color.WHITE
                    val inactiveIcon = Color.parseColor("#8D96A5")

                    views.setTextColor(R.id.txt_anc, if (isAnc) activeText else inactiveText)
                    views.setTextColor(R.id.txt_ambient, if (isAmbient) activeText else inactiveText)
                    views.setInt(R.id.icon_anc, "setColorFilter", if (isAnc) activeIcon else inactiveIcon)
                    views.setInt(R.id.icon_ambient, "setColorFilter", if (isAmbient) activeIcon else inactiveIcon)

                    views.setTextViewText(R.id.txt_anc, context.getString(R.string.widget_label_anc))
                    views.setTextViewText(R.id.txt_ambient, context.getString(R.string.widget_label_ambient))

                    val ancAlpha = if (uiState.isBusy && isAnc) 0.72f else 1.0f
                    val ambAlpha = if (uiState.isBusy && isAmbient) 0.72f else 1.0f
                    views.setFloat(R.id.btn_anc, "setAlpha", ancAlpha)
                    views.setFloat(R.id.btn_ambient, "setAlpha", ambAlpha)

                    views.setOnClickPendingIntent(
                        R.id.btn_anc,
                        createActionPendingIntent(context, ACTION_SET_ANC, 101)
                    )
                    views.setOnClickPendingIntent(
                        R.id.btn_ambient,
                        createActionPendingIntent(context, ACTION_SET_AMBIENT, 102)
                    )
                }
            }

            manager.updateAppWidget(appWidgetId, views)
        }

        private fun createActionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, AncWidgetProvider::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
