package com.bitperfect.app.output

import android.content.Context
import android.net.wifi.WifiManager
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Discovers WiiM / LinkPlay and UPnP AVTransport Wi-Fi speakers over SSDP multicast.
 */
open class UpnpManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    companion object {
        private const val TAG = "UpnpManager"
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val DISCOVERY_WINDOW_MS = 3500L
        private const val LIVE_REFRESH_INTERVAL_MS = 4500L

        private val M_SEARCH_PAYLOAD = (
            "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 3\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
                "\r\n"
            ).toByteArray(Charsets.US_ASCII)

        internal fun mergeDeviceJson(
            ip: String,
            baseUrl: String,
            playerStatusJson: JSONObject?,
            statusJson: JSONObject?,
            upnpFallback: OutputDevice.Upnp? = null
        ): OutputDevice.Upnp? {
            if (playerStatusJson == null && statusJson == null) return null

            val statusName = statusJson?.optString("DeviceName")?.takeIf { it.isNotBlank() }
                ?: statusJson?.optString("device_name")?.takeIf { it.isNotBlank() }
            val playerName = playerStatusJson?.optString("DeviceName")?.takeIf { it.isNotBlank() }
                ?: playerStatusJson?.optString("device_name")?.takeIf { it.isNotBlank() }
            val friendlyName = statusName ?: playerName ?: upnpFallback?.friendlyName ?: "WiiM @ $ip"

            val udn = statusJson?.optString("uuid")?.takeIf { it.isNotBlank() }
                ?: playerStatusJson?.optString("uuid")?.takeIf { it.isNotBlank() }
                ?: upnpFallback?.udn
                ?: ip

            val modelName = statusJson?.optString("hardware")?.takeIf { it.isNotBlank() }
                ?: statusJson?.optString("project")?.takeIf { it.isNotBlank() }
                ?: upnpFallback?.modelName

            return OutputDevice.Upnp(
                udn = udn,
                friendlyName = friendlyName,
                ipAddress = ip,
                baseUrl = baseUrl,
                avTransportControlUrl = upnpFallback?.avTransportControlUrl ?: "http://$ip:49152/upnp/control/rendertransport1",
                renderingControlUrl = upnpFallback?.renderingControlUrl ?: "http://$ip:49152/upnp/control/rendercontrol1",
                modelName = modelName,
                supportsLinkPlay = true
            )
        }

        internal fun parseUpnpDescriptionXml(
            locationUrl: String,
            xmlContent: String
        ): OutputDevice.Upnp? {
            return try {
                val uri = URI(locationUrl)
                val host = uri.host ?: return null
                val port = if (uri.port > 0) uri.port else 80
                val baseHttp = "${uri.scheme ?: "http"}://$host:$port"

                val factory = DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = false
                }
                val doc = factory.newDocumentBuilder().parse(xmlContent.byteInputStream())
                val friendlyName = doc.getElementsByTagName("friendlyName").item(0)?.textContent?.trim()
                    ?: "Wi-Fi Speaker ($host)"
                val rawUdn = doc.getElementsByTagName("UDN").item(0)?.textContent?.trim()
                val udn = rawUdn?.removePrefix("uuid:")?.takeIf { it.isNotBlank() } ?: host
                val modelName = doc.getElementsByTagName("modelName").item(0)?.textContent?.trim()
                    ?.takeIf { it.isNotBlank() }

                var avTransportControlUrl: String? = null
                var renderingControlUrl: String? = null

                val services = doc.getElementsByTagName("service")
                for (i in 0 until services.length) {
                    val serviceNode = services.item(i)
                    val children = serviceNode.childNodes
                    var serviceType = ""
                    var controlUrl = ""
                    for (j in 0 until children.length) {
                        val child = children.item(j)
                        when (child.nodeName) {
                            "serviceType" -> serviceType = child.textContent.trim()
                            "controlURL" -> controlUrl = child.textContent.trim()
                        }
                    }
                    if (controlUrl.isNotBlank()) {
                        val resolvedUrl = resolveServiceUrl(baseHttp, controlUrl)
                        if (serviceType.contains("AVTransport", ignoreCase = true)) {
                            avTransportControlUrl = resolvedUrl
                        } else if (serviceType.contains("RenderingControl", ignoreCase = true)) {
                            renderingControlUrl = resolvedUrl
                        }
                    }
                }

                if (avTransportControlUrl == null) return null

                OutputDevice.Upnp(
                    udn = udn,
                    friendlyName = friendlyName,
                    ipAddress = host,
                    baseUrl = baseHttp,
                    avTransportControlUrl = avTransportControlUrl,
                    renderingControlUrl = renderingControlUrl ?: "$baseHttp/upnp/control/rendercontrol1",
                    modelName = modelName,
                    supportsLinkPlay = false
                )
            } catch (e: Exception) {
                AppLogger.w(TAG, "Failed parsing UPnP XML: ${e.message}")
                null
            }
        }

        private fun resolveServiceUrl(baseHttp: String, controlPath: String): String {
            return if (controlPath.startsWith("http://") || controlPath.startsWith("https://")) {
                controlPath
            } else if (controlPath.startsWith("/")) {
                "$baseHttp$controlPath"
            } else {
                "$baseHttp/$controlPath"
            }
        }

        internal fun extractLocationHeader(ssdpResponse: String): String? {
            return ssdpResponse.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }
    }

    private val _devices = MutableStateFlow<List<OutputDevice.Upnp>>(emptyList())
    open val devices: StateFlow<List<OutputDevice.Upnp>> = _devices.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    open val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    private var discoveryJob: Job? = null
    private var liveDiscoveryJob: Job? = null

    open fun start() {
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch(ioDispatcher) {
            runDiscoveryPass()
        }
    }

    open fun startLiveDiscovery() {
        if (liveDiscoveryJob?.isActive == true) return
        liveDiscoveryJob = scope.launch(ioDispatcher) {
            while (isActive) {
                runDiscoveryPass()
                delay(LIVE_REFRESH_INTERVAL_MS)
            }
        }
    }

    open fun stopLiveDiscovery() {
        liveDiscoveryJob?.cancel()
        liveDiscoveryJob = null
    }

    open fun stop() {
        stopLiveDiscovery()
        discoveryJob?.cancel()
        discoveryJob = null
        _isDiscovering.value = false
    }

    open fun removeDevice(deviceId: String) {
        _devices.value = _devices.value.filterNot { it.id == deviceId }
    }

    private suspend fun runDiscoveryPass() {
        _isDiscovering.value = true
        try {
            val found = discoverDevices()
            if (found.isNotEmpty() || _devices.value.isNotEmpty()) {
                val mergedById = LinkedHashMap<String, OutputDevice.Upnp>()
                for (d in found) {
                    mergedById[d.id] = d
                }
                _devices.value = mergedById.values.toList()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "SSDP discovery pass failed: ${e.message}")
        } finally {
            _isDiscovering.value = false
        }
    }

    protected open suspend fun discoverDevices(): List<OutputDevice.Upnp> = withContext(ioDispatcher) {
        val discovered = LinkedHashMap<String, OutputDevice.Upnp>()
        val seenIps = HashSet<String>()
        var multicastLock: WifiManager.MulticastLock? = null
        var socket: MulticastSocket? = null

        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("BitPerfect_SSDP")?.apply {
                setReferenceCounted(false)
                acquire()
            }

            socket = MulticastSocket().apply {
                soTimeout = 1000
                reuseAddress = true
            }

            val iface = findWifiNetworkInterface()
            if (iface != null) {
                try {
                    socket.networkInterface = iface
                    AppLogger.d(TAG, "SSDP M-SEARCH bound to interface ${iface.name}")
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Failed binding SSDP socket to ${iface.name}: ${e.message}")
                }
            } else {
                AppLogger.w(TAG, "No Wi-Fi multicast interface found for SSDP M-SEARCH")
            }

            val group = InetAddress.getByName(SSDP_ADDRESS)
            val requestPacket = DatagramPacket(M_SEARCH_PAYLOAD, M_SEARCH_PAYLOAD.size, group, SSDP_PORT)
            socket.send(requestPacket)
            AppLogger.d(TAG, "Sent SSDP M-SEARCH to $SSDP_ADDRESS:$SSDP_PORT")

            val deadline = System.currentTimeMillis() + DISCOVERY_WINDOW_MS
            val recvBuf = ByteArray(4096)

            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    socket.receive(packet)
                    val responseText = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val location = extractLocationHeader(responseText)
                    val ip = location?.let { loc ->
                        try {
                            URI(loc).host
                        } catch (_: Exception) {
                            null
                        }
                    } ?: packet.address?.hostAddress

                    if (!ip.isNullOrBlank() && seenIps.add(ip)) {
                        AppLogger.d(TAG, "SSDP response from $ip, LOCATION=$location")
                        val device = probeDevice(ip, location)
                        if (device != null) {
                            AppLogger.i(
                                TAG,
                                "Discovered speaker: '${device.friendlyName}' ip=${device.ipAddress} " +
                                    "linkPlay=${device.supportsLinkPlay} base=${device.baseUrl} " +
                                    "avTransport=${device.avTransportControlUrl}"
                            )
                            discovered[device.id] = device
                            // Push immediately so UI updates live as speakers answer!
                            val currentList = LinkedHashMap<String, OutputDevice.Upnp>()
                            for (existing in _devices.value) {
                                currentList[existing.id] = existing
                            }
                            currentList[device.id] = device
                            _devices.value = currentList.values.toList()
                        } else {
                            AppLogger.d(TAG, "SSDP responder $ip did not yield usable AVTransport/LinkPlay device")
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // Continue polling until deadline
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "SSDP socket error: ${e.message}")
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {
            }
        }
        discovered.values.toList()
    }

    private fun findWifiNetworkInterface(): NetworkInterface? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            interfaces.toList().firstOrNull { iface ->
                !iface.isLoopback && iface.isUp &&
                    iface.interfaceAddresses.any { it.address is Inet4Address } &&
                    (iface.name.startsWith("wlan") || iface.name.startsWith("wifi") || iface.supportsMulticast())
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun probeDevice(ip: String, locationUrl: String?): OutputDevice.Upnp? {
        // Parse UPnP description XML first so real AVTransport/RenderingControl control URLs
        // are preserved even when the speaker also answers LinkPlay HTTP API probes.
        val upnpFallback: OutputDevice.Upnp? = if (!locationUrl.isNullOrBlank()) {
            val xml = fetchText(locationUrl)
            if (xml != null) {
                parseUpnpDescriptionXml(locationUrl, xml).also { parsed ->
                    if (parsed != null) {
                        AppLogger.d(TAG, "Parsed UPnP XML for $ip: avTransport=${parsed.avTransportControlUrl}")
                    } else {
                        AppLogger.d(TAG, "UPnP XML at $locationUrl had no AVTransport service")
                    }
                }
            } else {
                AppLogger.d(TAG, "Failed fetching UPnP XML at $locationUrl")
                null
            }
        } else {
            null
        }

        // Prefer LinkPlay HTTPS 443 -> HTTPS 4443 -> HTTP 80
        val candidates = listOf(
            "https://$ip:443",
            "https://$ip:4443",
            "http://$ip"
        )
        for (baseUrl in candidates) {
            val playerStatus = fetchJson("$baseUrl/httpapi.asp?command=getPlayerStatusEx")
            val status = fetchJson("$baseUrl/httpapi.asp?command=getStatusEx")
            val merged = mergeDeviceJson(ip, baseUrl, playerStatus, status, upnpFallback)
            if (merged != null) {
                return merged
            }
        }

        return upnpFallback
    }

    private fun fetchJson(url: String): JSONObject? {
        val text = fetchText(url) ?: return null
        return try {
            val obj = JSONObject(text)
            if (obj.length() > 0) obj else null
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchText(url: String): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = SslUtils.openConnection(url, connectTimeoutMs = 1200, readTimeoutMs = 1500)
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                AppLogger.d(TAG, "Probe HTTP $code from $url")
                null
            }
        } catch (e: Exception) {
            AppLogger.d(TAG, "Probe failed for $url: ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }
}
