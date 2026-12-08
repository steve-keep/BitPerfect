package com.bitperfect.app.output

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.content.FileProvider
import com.bitperfect.app.BuildConfig
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.output.UsbDacState
import com.bitperfect.core.utils.AppLogger
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PlaybackDiagnostics {
    const val LOG_FILENAME = "bitperfect-playback-log.txt"

    fun buildReport(
        context: Context,
        activeDevice: OutputDevice,
        availableDevices: List<OutputDevice>,
        usbDacState: UsbDacState,
        isDiscoveringWifi: Boolean,
        isWiredHeadsetConnected: Boolean,
        isPlaying: Boolean,
        positionMs: Long,
        volumePercent: Int,
        currentQueueIndex: Int,
        queueTracks: List<TrackInfo>,
        logs: String = AppLogger.getFormattedLogs()
    ): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())
        val wifiIp = resolveWifiIpv4(context)
        val currentTrack = queueTracks.getOrNull(currentQueueIndex)

        return buildString {
            appendLine("# BitPerfect Playback Diagnostic Log")
            appendLine("Generated: $timestamp")
            appendLine("App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Wi-Fi IPv4: $wifiIp")
            appendLine()

            appendLine("## Active Output")
            appendLine("- Selected: ${formatDeviceDetails(activeDevice)}")
            appendLine("- Volume: $volumePercent%")
            appendLine("- Wired headset connected: $isWiredHeadsetConnected")
            appendLine("- USB DAC state: $usbDacState")
            appendLine("- Wi-Fi SSDP discovery active: $isDiscoveringWifi")
            appendLine()

            appendLine("## Discovered Outputs (${availableDevices.size})")
            if (availableDevices.isEmpty()) {
                appendLine("- (none)")
            } else {
                availableDevices.forEachIndexed { idx, dev ->
                    val marker = if (dev.id == activeDevice.id) "*" else "-"
                    appendLine("$marker [$idx] ${formatDeviceDetails(dev)}")
                }
            }
            appendLine()

            appendLine("## Playback & Queue")
            appendLine("- isPlaying: $isPlaying")
            appendLine("- positionMs: $positionMs")
            appendLine("- queueIndex: $currentQueueIndex / ${queueTracks.size}")
            if (currentTrack != null) {
                appendLine("- currentTrack: id=${currentTrack.id} #${currentTrack.trackNumber} '${currentTrack.title}' by '${currentTrack.artist}' (${currentTrack.durationMs}ms)")
                appendLine("- trackPaths: dataPath=${currentTrack.dataPath} filePath=${currentTrack.filePath} albumId=${currentTrack.albumId}")
            } else {
                appendLine("- currentTrack: <none>")
            }
            appendLine()

            appendLine("## Runtime Logs")
            if (logs.isBlank()) {
                appendLine("(No buffered log entries yet)")
            } else {
                appendLine(logs)
            }
        }
    }

    fun createShareIntent(context: Context, reportText: String): Intent {
        val logFile = File(context.cacheDir, LOG_FILENAME)
        logFile.writeText(reportText, Charsets.UTF_8)
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, logFile)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "BitPerfect Playback Diagnostic Log")
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("BitPerfect Playback Diagnostic Log", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun formatDeviceDetails(device: OutputDevice): String {
        return when (device) {
            is OutputDevice.ThisPhone -> "ThisPhone(id=${device.id})"
            is OutputDevice.Bluetooth -> "Bluetooth(id=${device.id}, name='${device.name}', addr=${device.address})"
            is OutputDevice.UsbDac -> "UsbDac(id=${device.id}, name='${device.productName}', vendor='${device.vendorName}', proto=${device.protocol})"
            is OutputDevice.Upnp -> "Upnp(id=${device.id}, name='${device.friendlyName}', model=${device.modelName}, ip=${device.ipAddress}, " +
                "linkPlay=${device.supportsLinkPlay}, baseUrl=${device.baseUrl}, avTransport=${device.avTransportControlUrl}, " +
                "renderingControl=${device.renderingControlUrl})"
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveWifiIpv4(context: Context): String {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val networks = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
                } else {
                    cm.allNetworks.toList()
                }.distinct()
                for (net in networks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        val ip = cm.getLinkProperties(net)
                            ?.linkAddresses
                            ?.mapNotNull { it.address as? Inet4Address }
                            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                            ?.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val wlan = ifaces.firstOrNull { iface ->
                iface.isUp && !iface.isLoopback &&
                    (iface.name.startsWith("wlan") || iface.name.startsWith("wifi")) &&
                    iface.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
            }
            wlan?.inetAddresses?.toList()?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
                ?: "unavailable"
        } catch (_: Exception) {
            "unavailable"
        }
    }
}
