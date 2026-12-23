package com.xm4widget.app.ui

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.xm4widget.app.R
import com.xm4widget.app.bluetooth.AndroidBluetoothConnector
import com.xm4widget.app.bluetooth.SonyHeadphonesController
import com.xm4widget.app.data.WidgetPreferences
import com.xm4widget.app.protocol.HeadsetBrand
import com.xm4widget.app.protocol.HeadsetCapabilities
import com.xm4widget.app.protocol.NcAsmMode
import com.xm4widget.app.widget.AncWidgetProvider
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: WidgetPreferences

    private lateinit var cardPermission: View
    private lateinit var txtDeviceName: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtBattery: TextView
    private lateinit var txtAmbientLevel: TextView
    private lateinit var txtDiag: TextView
    private lateinit var btnAnc: LinearLayout
    private lateinit var btnAmbient: LinearLayout
    private lateinit var txtAnc: TextView
    private lateinit var txtAmbient: TextView
    private lateinit var btnOff: MaterialButton
    private lateinit var groupSonyAmbient: View
    private lateinit var sliderAmbient: Slider
    private lateinit var switchVoiceFocus: MaterialSwitch
    private lateinit var switchTapOff: MaterialSwitch
    private var isUpdatingUi = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshUi()
        AncWidgetProvider.updateAllWidgets(this)
        if (granted) {
            autoDetectActiveDevice()
            syncFromDevice()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = WidgetPreferences(this)

        cardPermission = findViewById(R.id.card_permission)
        txtDeviceName = findViewById(R.id.txt_device_name)
        txtStatus = findViewById(R.id.txt_status)
        txtBattery = findViewById(R.id.txt_battery)
        txtAmbientLevel = findViewById(R.id.txt_ambient_level)
        txtDiag = findViewById(R.id.txt_diag)
        btnAnc = findViewById(R.id.app_btn_anc)
        btnAmbient = findViewById(R.id.app_btn_ambient)
        txtAnc = findViewById(R.id.app_txt_anc)
        txtAmbient = findViewById(R.id.app_txt_ambient)
        btnOff = findViewById(R.id.app_btn_off)
        groupSonyAmbient = findViewById(R.id.group_sony_ambient)
        sliderAmbient = findViewById(R.id.slider_ambient)
        switchVoiceFocus = findViewById(R.id.switch_voice_focus)
        switchTapOff = findViewById(R.id.switch_tap_off)

        findViewById<MaterialButton>(R.id.btn_grant_permission).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }

        findViewById<MaterialButton>(R.id.btn_pick_device).setOnClickListener {
            showDevicePicker()
        }

        findViewById<MaterialButton>(R.id.btn_sync).setOnClickListener {
            syncFromDevice()
        }

        btnAnc.setOnClickListener { switchMode(NcAsmMode.NOISE_CANCELLING) }
        btnAmbient.setOnClickListener {
            val target = if (prefs.supportsTransparency) NcAsmMode.AMBIENT_SOUND else NcAsmMode.OFF
            switchMode(target)
        }
        btnOff.setOnClickListener { switchMode(NcAsmMode.OFF) }

        findViewById<MaterialButton>(R.id.btn_pin_widget).setOnClickListener {
            pinWidgetToHomeScreen()
        }

        sliderAmbient.value = prefs.ambientLevel.toFloat()
        txtAmbientLevel.text = "${prefs.ambientLevel} / 20"
        sliderAmbient.addOnChangeListener { _, value, fromUser ->
            val level = value.toInt().coerceIn(1, 20)
            txtAmbientLevel.text = "$level / 20"
            if (fromUser) {
                prefs.ambientLevel = level
            }
        }
        sliderAmbient.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) {
                if (prefs.currentMode == NcAsmMode.AMBIENT_SOUND && prefs.deviceBrand == HeadsetBrand.SONY) {
                    switchMode(NcAsmMode.AMBIENT_SOUND)
                }
            }
        })

        switchVoiceFocus.isChecked = prefs.focusOnVoice
        switchVoiceFocus.setOnCheckedChangeListener { _, checked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            prefs.focusOnVoice = checked
            if (prefs.currentMode == NcAsmMode.AMBIENT_SOUND && prefs.deviceBrand == HeadsetBrand.SONY) {
                switchMode(NcAsmMode.AMBIENT_SOUND)
            }
        }

        switchTapOff.isChecked = prefs.tapActiveTurnsOff
        switchTapOff.setOnCheckedChangeListener { _, checked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            prefs.tapActiveTurnsOff = checked
        }

        if (AndroidBluetoothConnector.hasConnectPermission(this)) {
            autoDetectActiveDevice()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        if (AndroidBluetoothConnector.hasConnectPermission(this)) {
            val active = autoDetectActiveDevice()
            val connectedNow = active != null
            prefs.isConnected = connectedNow
            if (!connectedNow) {
                prefs.lastStatus = getString(R.string.widget_label_disconnected)
                refreshUi()
                AncWidgetProvider.updateAllWidgets(this)
                return
            }
            refreshUi()
            AncWidgetProvider.updateAllWidgets(this)
            syncFromDevice()
        } else {
            refreshUi()
        }
    }

    private fun autoDetectActiveDevice() = runCatching {
        val connected = AndroidBluetoothConnector.detectConnectedDevice(this, prefs.deviceAddress)
        if (connected != null) {
            prefs.deviceAddress = connected.address
            prefs.deviceName = connected.name
            connected.brand?.let { prefs.deviceBrand = it }
            connected.capabilities?.let { prefs.supportsTransparency = it.supportsTransparency }
            return@runCatching connected
        }

        if (prefs.deviceAddress.isNullOrBlank()) {
            val devices = AndroidBluetoothConnector.listPairedDevices(this)
            val best = devices.firstOrNull { it.isSupported }
            if (best != null) {
                prefs.deviceAddress = best.address
                prefs.deviceName = best.name
                best.brand?.let { prefs.deviceBrand = it }
                best.capabilities?.let { prefs.supportsTransparency = it.supportsTransparency }
            }
        }
        null
    }.getOrNull()

    private fun showDevicePicker() {
        if (!AndroidBluetoothConnector.hasConnectPermission(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
            return
        }

        val devices = try {
            AndroidBluetoothConnector.listPairedDevices(this)
        } catch (t: Throwable) {
            Toast.makeText(this, t.message ?: "Bluetooth недоступен", Toast.LENGTH_SHORT).show()
            return
        }

        if (devices.isEmpty()) {
            Toast.makeText(this, "Нет сопряжённых Bluetooth-устройств", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = devices.map {
            val tag = buildString {
                if (it.isConnectedNow) append(" [Подключены]")
                when (it.brand) {
                    HeadsetBrand.SONY -> append(" • Sony ★")
                    HeadsetBrand.NOTHING -> append(" • Nothing ★")
                    null -> Unit
                }
            }
            "${it.name}$tag\n${it.address}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Выберите наушники")
            .setItems(labels) { _, which ->
                val chosen = devices[which]
                prefs.deviceAddress = chosen.address
                prefs.deviceName = chosen.name
                val brand = chosen.brand ?: HeadsetBrand.SONY
                prefs.deviceBrand = brand
                prefs.supportsTransparency = chosen.capabilities?.supportsTransparency
                    ?: HeadsetCapabilities.forDevice(brand, chosen.name).supportsTransparency
                refreshUi()
                syncFromDevice()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun switchMode(mode: NcAsmMode) {
        if (!AndroidBluetoothConnector.hasConnectPermission(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
            return
        }

        txtStatus.text = "Переключение…"
        lifecycleScope.launch {
            val result = SonyHeadphonesController.switchToMode(
                context = applicationContext,
                requestedMode = mode,
                allowToggleOff = false
            )
            refreshUi()
            AncWidgetProvider.updateAllWidgets(applicationContext)
            if (!result.success) {
                Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun syncFromDevice() {
        lifecycleScope.launch {
            SonyHeadphonesController.syncState(applicationContext)
            refreshUi()
            AncWidgetProvider.updateAllWidgets(applicationContext)
        }
    }

    private fun pinWidgetToHomeScreen() {
        val manager = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, AncWidgetProvider::class.java)
        if (manager.isRequestPinAppWidgetSupported) {
            val callback = PendingIntent.getBroadcast(
                this,
                200,
                Intent(this, AncWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val ok = manager.requestPinAppWidget(provider, null, callback)
            if (!ok) {
                Toast.makeText(
                    this,
                    "Добавьте виджет «Шумодав / Прозрачность (2×1)» через меню виджетов",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            Toast.makeText(
                this,
                "Удерживайте палец на рабочем столе → Виджеты → Buds Switch",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun refreshUi() {
        val hasPerm = AndroidBluetoothConnector.hasConnectPermission(this)
        cardPermission.visibility = if (hasPerm) View.GONE else View.VISIBLE

        val brandTag = when (prefs.deviceBrand) {
            HeadsetBrand.SONY -> "Sony"
            HeadsetBrand.NOTHING -> "Nothing"
        }
        val name = prefs.deviceName ?: "Автопоиск (Sony / Nothing)"
        val addr = prefs.deviceAddress?.let { " • $brandTag" } ?: ""
        txtDeviceName.text = "$name$addr"

        val statusText = if (!prefs.isConnected) {
            getString(R.string.widget_label_disconnected)
        } else {
            prefs.lastStatus.ifBlank {
                SonyHeadphonesController.modeLabel(prefs.currentMode)
            }
        }
        txtStatus.text = statusText

        val bat = prefs.getBattery()
        if (prefs.isConnected && bat != null && (bat.leftPercent >= 0 || bat.rightPercent >= 0 || bat.casePercent >= 0)) {
            val parts = buildList {
                if (bat.leftPercent >= 0) add("Л: ${bat.leftPercent}%")
                if (bat.rightPercent >= 0) add("П: ${bat.rightPercent}%")
                if (bat.casePercent >= 0) add("Кейс: ${bat.casePercent}%")
            }
            txtBattery.text = "Заряд • ${parts.joinToString("  •  ")}"
            txtBattery.visibility = View.VISIBLE
        } else {
            txtBattery.visibility = View.GONE
        }

        val supportsTransparency = prefs.supportsTransparency
        txtAmbient.text = if (supportsTransparency) "Прозрачность" else "Открытый (Выкл)"
        btnOff.visibility = if (supportsTransparency) View.VISIBLE else View.GONE
        groupSonyAmbient.visibility = if (prefs.deviceBrand == HeadsetBrand.SONY) View.VISIBLE else View.GONE

        val mode = prefs.currentMode
        val isAnc = prefs.isConnected && (mode == NcAsmMode.NOISE_CANCELLING || mode == NcAsmMode.WIND_NOISE_REDUCTION)
        val isSecondary = prefs.isConnected && (
            mode == NcAsmMode.AMBIENT_SOUND || (!supportsTransparency && mode == NcAsmMode.OFF)
            )
        btnAnc.setBackgroundResource(
            if (isAnc) R.drawable.widget_pill_anc_active else R.drawable.widget_pill_inactive
        )
        btnAmbient.setBackgroundResource(
            if (isSecondary) R.drawable.widget_pill_ambient_active else R.drawable.widget_pill_inactive
        )
        txtAnc.setTextColor(if (isAnc) Color.WHITE else Color.parseColor("#A3ACB9"))
        txtAmbient.setTextColor(if (isSecondary) Color.WHITE else Color.parseColor("#A3ACB9"))

        isUpdatingUi = true
        try {
            sliderAmbient.value = prefs.ambientLevel.toFloat()
            txtAmbientLevel.text = "${prefs.ambientLevel} / 20"
            switchVoiceFocus.isChecked = prefs.focusOnVoice
            switchTapOff.isChecked = prefs.tapActiveTurnsOff
            txtDiag.text = prefs.lastLog
        } finally {
            isUpdatingUi = false
        }
    }
}
