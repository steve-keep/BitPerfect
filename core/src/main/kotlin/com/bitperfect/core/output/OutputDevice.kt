package com.bitperfect.core.output

enum class OutputCategory {
    LOCAL_AND_BLUETOOTH,
    USB_DAC,
    WIFI_SPEAKERS
}

enum class UacProtocol {
    UAC1,
    UAC2
}

sealed class OutputDevice {
    abstract val id: String
    abstract val displayName: String
    abstract val category: OutputCategory

    object ThisPhone : OutputDevice() {
        override val id = "this_phone"
        override val displayName = "This phone"
        override val category = OutputCategory.LOCAL_AND_BLUETOOTH
    }

    data class Bluetooth(
        val address: String,
        val name: String,
        val batteryPercent: Int? = null
    ) : OutputDevice() {
        override val id = address
        override val displayName = name
        override val category = OutputCategory.LOCAL_AND_BLUETOOTH
    }

    data class UsbDac(
        val deviceId: Int,
        val productName: String,
        val vendorName: String = "",
        val protocol: UacProtocol = UacProtocol.UAC2,
        val deviceName: String = ""
    ) : OutputDevice() {
        override val id: String = "usb_dac_$deviceId"
        override val displayName: String = productName.ifBlank { "USB DAC" }
        override val category: OutputCategory = OutputCategory.USB_DAC
    }

    data class Upnp(
        val udn: String,
        val friendlyName: String,
        val ipAddress: String,
        val baseUrl: String = "http://$ipAddress",
        val avTransportControlUrl: String = "http://$ipAddress:49152/upnp/control/rendertransport1",
        val renderingControlUrl: String = "http://$ipAddress:49152/upnp/control/rendercontrol1",
        val modelName: String? = null,
        val supportsLinkPlay: Boolean = true
    ) : OutputDevice() {
        override val id: String = udn
        override val displayName: String = friendlyName.ifBlank { "Wi-Fi Speaker ($ipAddress)" }
        override val category: OutputCategory = OutputCategory.WIFI_SPEAKERS
    }
}

data class PlaybackSnapshot(
    val tracks: List<TrackInfo>,
    val currentIndex: Int,
    val positionMs: Long,
    val isPlaying: Boolean,
    val shuffleModeEnabled: Boolean = false,
    val repeatMode: Int = 0
)

/**
 * Future-ready routing group model: currently routes to a single [primaryDeviceId],
 * while tracking optional multi-room group memberships cleanly for future speaker grouping.
 */
data class SpeakerGroupState(
    val primaryDeviceId: String = OutputDevice.ThisPhone.id,
    val memberDeviceIds: Set<String> = setOf(OutputDevice.ThisPhone.id),
    val groupName: String? = null,
    val supportsMultiRoom: Boolean = false
)

