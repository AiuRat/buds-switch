package com.xm4widget.app.widget

import com.xm4widget.app.protocol.NcAsmMode
import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetUiStateTest {

    @Test
    fun `shows permission missing when BLUETOOTH_CONNECT is not granted`() {
        val state = WidgetUiState.resolve(
            hasPermission = false,
            isBluetoothEnabled = true,
            isDeviceConnected = true,
            currentMode = NcAsmMode.NOISE_CANCELLING,
            isBusy = false
        )
        assertEquals(WidgetUiState.PermissionMissing, state)
    }

    @Test
    fun `shows disconnected when bluetooth is off or earbuds are disconnected`() {
        val btOff = WidgetUiState.resolve(
            hasPermission = true,
            isBluetoothEnabled = false,
            isDeviceConnected = true,
            currentMode = NcAsmMode.NOISE_CANCELLING,
            isBusy = false
        )
        assertEquals(WidgetUiState.Disconnected, btOff)

        val budsOff = WidgetUiState.resolve(
            hasPermission = true,
            isBluetoothEnabled = true,
            isDeviceConnected = false,
            currentMode = NcAsmMode.AMBIENT_SOUND,
            isBusy = true
        )
        assertEquals(WidgetUiState.Disconnected, budsOff)
    }

    @Test
    fun `shows connected state with active mode when earbuds are connected`() {
        val connected = WidgetUiState.resolve(
            hasPermission = true,
            isBluetoothEnabled = true,
            isDeviceConnected = true,
            currentMode = NcAsmMode.AMBIENT_SOUND,
            isBusy = false
        )
        assertEquals(
            WidgetUiState.Connected(activeMode = NcAsmMode.AMBIENT_SOUND, isBusy = false),
            connected
        )
    }
}
