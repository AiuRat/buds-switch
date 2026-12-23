package com.xm4widget.app.protocol

enum class HeadsetBrand {
    SONY,
    NOTHING
}

data class HeadsetCapabilities(
    val brand: HeadsetBrand,
    val supportsTransparency: Boolean,
    val supportsAmbientLevel: Boolean,
    val supportsVoiceFocus: Boolean
) {
    companion object {
        fun forDevice(brand: HeadsetBrand, deviceName: String): HeadsetCapabilities {
            val lower = deviceName.lowercase()
            return when (brand) {
                HeadsetBrand.SONY -> HeadsetCapabilities(
                    brand = HeadsetBrand.SONY,
                    supportsTransparency = true,
                    supportsAmbientLevel = true,
                    supportsVoiceFocus = true
                )
                HeadsetBrand.NOTHING -> {
                    val isStick = lower.contains("stick")
                    val isOpen = lower.contains("open")
                    HeadsetCapabilities(
                        brand = HeadsetBrand.NOTHING,
                        supportsTransparency = !isStick && !isOpen,
                        supportsAmbientLevel = false,
                        supportsVoiceFocus = false
                    )
                }
            }
        }
    }
}
