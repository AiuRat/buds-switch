package com.xm4widget.app.widget

import com.xm4widget.app.protocol.NcAsmMode

sealed class WidgetUiState {
    data object PermissionMissing : WidgetUiState()
    data object Disconnected : WidgetUiState()
    data class Connected(
        val activeMode: NcAsmMode,
        val isBusy: Boolean
    ) : WidgetUiState()

    companion object {
        fun resolve(
            hasPermission: Boolean,
            isBluetoothEnabled: Boolean,
            isDeviceConnected: Boolean,
            currentMode: NcAsmMode,
            isBusy: Boolean
        ): WidgetUiState = when {
            !hasPermission -> PermissionMissing
            !isBluetoothEnabled || !isDeviceConnected -> Disconnected
            else -> Connected(activeMode = currentMode, isBusy = isBusy)
        }
    }
}
