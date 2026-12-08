package com.bitperfect.core.output

sealed interface UsbDacState {
    data object Absent : UsbDacState

    data class PermissionPending(
        val deviceId: Int,
        val productName: String
    ) : UsbDacState

    data class Connected(
        val deviceId: Int,
        val productName: String,
        val vendorName: String = "",
        val protocol: UacProtocol = UacProtocol.UAC2,
        val deviceName: String = ""
    ) : UsbDacState
}
