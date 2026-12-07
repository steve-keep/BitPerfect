package com.bitperfect.core.output

sealed class OutputDevice {
    abstract val id: String
    abstract val displayName: String

    object ThisPhone : OutputDevice() {
        override val id = "this_phone"
        override val displayName = "This phone"
    }

    data class Bluetooth(
        val address: String,
        val name: String,
        val batteryPercent: Int? = null
    ) : OutputDevice() {
        override val id = address
        override val displayName = name
    }
}
