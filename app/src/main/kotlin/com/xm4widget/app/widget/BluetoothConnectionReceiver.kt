package com.xm4widget.app.widget

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.util.Log
import com.xm4widget.app.R
import com.xm4widget.app.bluetooth.AndroidBluetoothConnector
import com.xm4widget.app.bluetooth.SonyHeadphonesController
import com.xm4widget.app.data.WidgetPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BluetoothConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = WidgetPreferences(context)
        val action = intent.action ?: return
        Log.d("XM4Proto", "BT broadcast: $action")

        when (action) {
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    markDisconnected(context, prefs)
                }
            }
            AudioManager.ACTION_AUDIO_BECOMING_NOISY -> {
                if (AndroidBluetoothConnector.detectConnectedDevice(context, prefs.deviceAddress) == null) {
                    markDisconnected(context, prefs)
                }
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val device = getBluetoothDevice(intent)
                val otherConnected = AndroidBluetoothConnector.detectConnectedDevice(context, null)
                if (otherConnected != null && (device == null || !otherConnected.address.equals(device.address, true))) {
                    // Another supported headset is still connected; switch active device to it.
                    handleConnected(context, prefs, otherConnected.address, otherConnected.name)
                } else {
                    markDisconnected(context, prefs)
                }
            }
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                val device = getBluetoothDevice(intent) ?: return
                if (!AndroidBluetoothConnector.hasConnectPermission(context)) return
                if (!isSupportedDevice(device)) return

                if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    if (AndroidBluetoothConnector.detectConnectedDevice(context, null) == null) {
                        markDisconnected(context, prefs)
                    }
                } else if (state == BluetoothProfile.STATE_CONNECTED) {
                    handleConnected(context, prefs, device.address, safeName(device))
                }
            }
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (!AndroidBluetoothConnector.hasConnectPermission(context)) return
                val device = getBluetoothDevice(intent) ?: return
                if (!isSupportedDevice(device)) return
                handleConnected(context, prefs, device.address, safeName(device))
            }
        }
    }

    private fun markDisconnected(context: Context, prefs: WidgetPreferences) {
        prefs.isConnected = false
        prefs.isBusy = false
        prefs.lastStatus = context.getString(R.string.widget_label_disconnected)
        CoroutineScope(Dispatchers.IO).launch {
            SonyHeadphonesController.invalidateSession()
        }
        AncWidgetProvider.updateAllWidgets(context)
    }

    private fun handleConnected(
        context: Context,
        prefs: WidgetPreferences,
        address: String,
        name: String?
    ) {
        if (!AndroidBluetoothConnector.hasConnectPermission(context)) return
        prefs.deviceAddress = address
        if (!name.isNullOrBlank()) {
            prefs.deviceName = name
        }
        prefs.isConnected = true
        AncWidgetProvider.updateAllWidgets(context)

        // Multiple ACL/A2DP/HFP broadcasts fire within milliseconds on connect; run only one RFCOMM sync.
        if (!SonyHeadphonesController.tryReserveConnectSync()) {
            return
        }

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Give earbuds ~900ms after ACL/A2DP connect before opening RFCOMM.
                delay(900)
                SonyHeadphonesController.syncAfterConnectAndMonitor(context.applicationContext)
            } finally {
                AncWidgetProvider.updateAllWidgets(context.applicationContext)
                pending.finish()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isSupportedDevice(device: BluetoothDevice): Boolean =
        AndroidBluetoothConnector.classifyBrand(device) != null

    @SuppressLint("MissingPermission")
    private fun safeName(device: BluetoothDevice): String? =
        runCatching { device.name }.getOrNull()

    @Suppress("DEPRECATION")
    private fun getBluetoothDevice(intent: Intent): BluetoothDevice? {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }
}
