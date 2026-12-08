package com.bitperfect.app.output

import android.content.Context
import android.net.wifi.WifiManager
import androidx.media3.common.Player
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder

/**
 * Controls playback, seeking, volume, queue sync, and live status polling
 * on WiiM / LinkPlay and UPnP AVTransport Wi-Fi speakers.
 */
open class WiimOutputController(
    private val context: Context,
    val device: OutputDevice.Upnp,
    private val audioDelayMsProvider: () -> Int = { 0 },
    private val onConnectionLost: () -> Unit = {},
    private val transport: RemoteHttpTransport = DefaultRemoteHttpTransport()
) : OutputController {

    interface RemoteHttpTransport {
        fun get(url: String, connectTimeoutMs: Int = 2500, readTimeoutMs: Int = 3000): Pair<Int, String?>
        fun postSoap(url: String, soapAction: String, envelope: String): Pair<Int, String?>
    }

    class DefaultRemoteHttpTransport : RemoteHttpTransport {
        override fun get(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<Int, String?> {
            var conn: HttpURLConnection? = null
            return try {
                conn = SslUtils.openConnection(url, connectTimeoutMs, readTimeoutMs)
                conn.requestMethod = "GET"
                val code = conn.responseCode
                val body = if (code in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    null
                }
                code to body
            } catch (_: Exception) {
                -1 to null
            } finally {
                conn?.disconnect()
            }
        }

        override fun postSoap(url: String, soapAction: String, envelope: String): Pair<Int, String?> {
            var conn: HttpURLConnection? = null
            return try {
                conn = SslUtils.openConnection(url, connectTimeoutMs = 2500, readTimeoutMs = 3000)
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                conn.setRequestProperty("SOAPAction", "\"$soapAction\"")
                conn.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val body = if (code in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    null
                }
                code to body
            } catch (_: Exception) {
                -1 to null
            } finally {
                conn?.disconnect()
            }
        }
    }

    companion object {
        private const val TAG = "WiimOutputController"
        private const val POLL_INTERVAL_MS = 1000L
        private const val MAX_CONSECUTIVE_POLL_FAILURES = 3
        private const val CURPOS_MICROSECONDS_THRESHOLD_MS = 10L * 3600L * 1000L

        internal fun decodeHexString(hex: String?): String? {
            if (hex.isNullOrBlank()) return null
            val clean = hex.trim()
            if (clean.length % 2 != 0 || !clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return clean
            }
            return try {
                val bytes = ByteArray(clean.length / 2)
                for (i in bytes.indices) {
                    bytes[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
                String(bytes, Charsets.UTF_8).trimEnd('\u0000').takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                clean
            }
        }

        internal fun normalizeCurposMs(rawValue: Long): Long {
            if (rawValue <= 0L) return 0L
            return if (rawValue > CURPOS_MICROSECONDS_THRESHOLD_MS) {
                rawValue / 1000L
            } else {
                rawValue
            }
        }

        /**
         * LinkPlay loopmode values:
         * 0 = normal sequence, 1 = loop all, 2 = repeat one, 3 = shuffle + loop, 4 = shuffle
         */
        internal fun toLinkPlayLoopMode(shuffleEnabled: Boolean, repeatMode: Int): Int {
            return when {
                repeatMode == Player.REPEAT_MODE_ONE -> 2
                shuffleEnabled && repeatMode == Player.REPEAT_MODE_ALL -> 3
                shuffleEnabled -> 4
                repeatMode == Player.REPEAT_MODE_ALL -> 1
                else -> 0
            }
        }

        internal fun formatHhMmSs(ms: Long): String {
            val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
            val h = totalSeconds / 3600L
            val m = (totalSeconds % 3600L) / 60L
            val s = totalSeconds % 60L
            return String.format("%02d:%02d:%02d", h, m, s)
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollingJob: Job? = null

    @Volatile
    private var httpServer: FlacHttpServer? = null

    @Volatile
    private var released = false

    @Volatile
    private var connectionLostNotified = false

    private val _tracks = MutableStateFlow<List<TrackInfo>>(emptyList())
    val tracks: StateFlow<List<TrackInfo>> = _tracks.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _volume = MutableStateFlow(50)
    val volume: StateFlow<Int> = _volume.asStateFlow()

    private val _currentTrackIndex = MutableStateFlow(0)
    val currentTrackIndex: StateFlow<Int> = _currentTrackIndex.asStateFlow()

    private val _currentTitle = MutableStateFlow<String?>(null)
    val currentTitle: StateFlow<String?> = _currentTitle.asStateFlow()

    private val _currentArtist = MutableStateFlow<String?>(null)
    val currentArtist: StateFlow<String?> = _currentArtist.asStateFlow()

    private val _currentAlbum = MutableStateFlow<String?>(null)
    val currentAlbum: StateFlow<String?> = _currentAlbum.asStateFlow()

    private val _shuffleModeEnabled = MutableStateFlow(false)
    val shuffleModeEnabled: StateFlow<Boolean> = _shuffleModeEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    @Volatile
    private var localHostIp: String = "127.0.0.1"

    fun currentArtUrl(albumId: Long): String? {
        val port = httpServer?.listeningPort ?: return null
        if (port <= 0 || albumId <= 0L) return null
        return "http://$localHostIp:$port/art/$albumId.jpg"
    }

    override suspend fun takeOver(
        tracks: List<TrackInfo>,
        startIndex: Int,
        startPositionMs: Long,
        playWhenReady: Boolean,
        shuffleModeEnabled: Boolean,
        repeatMode: Int
    ): Boolean {
        if (released) return false

        _tracks.value = tracks
        val safeIndex = if (tracks.isEmpty()) 0 else startIndex.coerceIn(0, tracks.lastIndex)
        _currentTrackIndex.value = safeIndex
        _shuffleModeEnabled.value = shuffleModeEnabled
        _repeatMode.value = repeatMode

        val activeTrack = tracks.getOrNull(safeIndex)
        _currentTitle.value = activeTrack?.title
        _currentArtist.value = activeTrack?.artist
        _currentAlbum.value = activeTrack?.albumTitle

        val compensatedStartMs = (startPositionMs + audioDelayMsProvider()).coerceAtLeast(0L)
        _positionMs.value = startPositionMs.coerceAtLeast(0L)

        // Probe reachability when no tracks are loaded yet
        if (tracks.isEmpty()) {
            val reachable = withContext(Dispatchers.IO) { probeReachable() }
            if (!reachable) return false
            _isPlaying.value = false
            startPolling()
            return true
        }

        val serverStarted = withContext(Dispatchers.IO) {
            try {
                httpServer?.stop()
                localHostIp = getWifiIpAddress()
                val srv = FlacHttpServer(context, tracks) { localHostIp }
                val port = srv.start(0)
                if (port <= 0) {
                    srv.stop()
                    return@withContext false
                }
                httpServer = srv

                val commandSuccess = if (device.supportsLinkPlay) {
                    val playlistUrl = "http://$localHostIp:$port/playlist.m3u8"
                    val encoded = URLEncoder.encode(playlistUrl, "UTF-8")
                    val loaded = sendLinkPlayCommand("setPlayerCmd:playlist:$encoded")
                    if (!loaded) {
                        false
                    } else {
                        if (safeIndex > 0) {
                            sendSoapAction(
                                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                                controlUrl = device.avTransportControlUrl,
                                action = "Seek",
                                body = """
                                    <InstanceID>0</InstanceID>
                                    <Unit>TRACK_NR</Unit>
                                    <Target>${safeIndex + 1}</Target>
                                """.trimIndent()
                            )
                        }
                        if (compensatedStartMs > 0L) {
                            sendLinkPlayCommand("setPlayerCmd:seek:${compensatedStartMs / 1000L}")
                        }
                        sendLinkPlayCommand(
                            "setPlayerCmd:loopmode:${toLinkPlayLoopMode(shuffleModeEnabled, repeatMode)}"
                        )
                        if (!playWhenReady) {
                            sendLinkPlayCommand("setPlayerCmd:pause")
                        }
                        true
                    }
                } else {
                    val track = tracks[safeIndex]
                    val trackUrl = "http://$localHostIp:$port/track/${track.id}.flac"
                    val didl = buildDidlMetadata(track, localHostIp, port)
                    val setUriOk = sendSoapAction(
                        serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                        controlUrl = device.avTransportControlUrl,
                        action = "SetAVTransportURI",
                        body = """
                            <InstanceID>0</InstanceID>
                            <CurrentURI>${escapeXml(trackUrl)}</CurrentURI>
                            <CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>
                        """.trimIndent()
                    )
                    if (!setUriOk) {
                        false
                    } else {
                        if (playWhenReady) {
                            sendSoapAction(
                                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                                controlUrl = device.avTransportControlUrl,
                                action = "Play",
                                body = "<InstanceID>0</InstanceID><Speed>1</Speed>"
                            )
                        }
                        if (compensatedStartMs > 0L) {
                            sendSoapAction(
                                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                                controlUrl = device.avTransportControlUrl,
                                action = "Seek",
                                body = """
                                    <InstanceID>0</InstanceID>
                                    <Unit>REL_TIME</Unit>
                                    <Target>${formatHhMmSs(compensatedStartMs)}</Target>
                                """.trimIndent()
                            )
                        }
                        if (!playWhenReady) {
                            sendSoapAction(
                                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                                controlUrl = device.avTransportControlUrl,
                                action = "Pause",
                                body = "<InstanceID>0</InstanceID>"
                            )
                        }
                        true
                    }
                }

                if (!commandSuccess) {
                    srv.stop()
                    httpServer = null
                    return@withContext false
                }
                true
            } catch (e: Exception) {
                AppLogger.w(TAG, "takeOver failed: ${e.message}")
                httpServer?.stop()
                httpServer = null
                false
            }
        }

        if (!serverStarted) {
            return false
        }

        _isPlaying.value = playWhenReady
        startPolling()
        return true
    }

    private fun probeReachable(): Boolean {
        return if (device.supportsLinkPlay) {
            val (code, body) = transport.get(
                "${device.baseUrl}/httpapi.asp?command=getPlayerStatusEx",
                connectTimeoutMs = 1500,
                readTimeoutMs = 2000
            )
            code in 200..299 && !body.isNullOrBlank()
        } else {
            sendSoapAction(
                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                controlUrl = device.avTransportControlUrl,
                action = "GetTransportInfo",
                body = "<InstanceID>0</InstanceID>"
            )
        }
    }

    override suspend fun play() {
        _isPlaying.value = true
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:resume")
            } else {
                sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Play",
                    body = "<InstanceID>0</InstanceID><Speed>1</Speed>"
                )
            }
        }
    }

    override suspend fun pause() {
        _isPlaying.value = false
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:pause")
            } else {
                sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Pause",
                    body = "<InstanceID>0</InstanceID>"
                )
            }
        }
    }

    fun optimisticallySetPlaying(playing: Boolean) {
        _isPlaying.value = playing
    }

    override suspend fun seekTo(positionMs: Long) {
        val targetMs = positionMs.coerceAtLeast(0L)
        _positionMs.value = targetMs
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:seek:${targetMs / 1000L}")
            } else {
                sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Seek",
                    body = """
                        <InstanceID>0</InstanceID>
                        <Unit>REL_TIME</Unit>
                        <Target>${formatHhMmSs(targetMs)}</Target>
                    """.trimIndent()
                )
            }
        }
    }

    override suspend fun getPositionMs(): Long = _positionMs.value

    override suspend fun skipNext() {
        val currentList = _tracks.value
        val nextIndex = (_currentTrackIndex.value + 1).coerceAtMost((currentList.size - 1).coerceAtLeast(0))
        if (nextIndex != _currentTrackIndex.value) {
            _currentTrackIndex.value = nextIndex
            _positionMs.value = 0L
            currentList.getOrNull(nextIndex)?.let { nextTrack ->
                _currentTitle.value = nextTrack.title
                _currentArtist.value = nextTrack.artist
                _currentAlbum.value = nextTrack.albumTitle
            }
        }
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:next")
            } else {
                val track = currentList.getOrNull(nextIndex)
                val port = httpServer?.listeningPort ?: -1
                if (track != null && port > 0) {
                    val didl = buildDidlMetadata(track, localHostIp, port)
                    sendSoapAction(
                        serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                        controlUrl = device.avTransportControlUrl,
                        action = "SetAVTransportURI",
                        body = """
                            <InstanceID>0</InstanceID>
                            <CurrentURI>http://$localHostIp:$port/track/${track.id}.flac</CurrentURI>
                            <CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>
                        """.trimIndent()
                    )
                    if (_isPlaying.value) {
                        sendSoapAction(
                            serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                            controlUrl = device.avTransportControlUrl,
                            action = "Play",
                            body = "<InstanceID>0</InstanceID><Speed>1</Speed>"
                        )
                    }
                } else {
                    sendSoapAction(
                        serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                        controlUrl = device.avTransportControlUrl,
                        action = "Next",
                        body = "<InstanceID>0</InstanceID>"
                    )
                }
            }
        }
    }

    override suspend fun skipPrev() {
        val currentList = _tracks.value
        val prevIndex = (_currentTrackIndex.value - 1).coerceAtLeast(0)
        if (prevIndex != _currentTrackIndex.value) {
            _currentTrackIndex.value = prevIndex
            _positionMs.value = 0L
            currentList.getOrNull(prevIndex)?.let { prevTrack ->
                _currentTitle.value = prevTrack.title
                _currentArtist.value = prevTrack.artist
                _currentAlbum.value = prevTrack.albumTitle
            }
        }
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:prev")
            } else {
                sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Previous",
                    body = "<InstanceID>0</InstanceID>"
                )
            }
        }
    }

    override suspend fun setVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        _volume.value = clamped
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:vol:$clamped")
            } else {
                sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:RenderingControl:1",
                    controlUrl = device.renderingControlUrl,
                    action = "SetVolume",
                    body = """
                        <InstanceID>0</InstanceID>
                        <Channel>Master</Channel>
                        <DesiredVolume>$clamped</DesiredVolume>
                    """.trimIndent()
                )
            }
        }
    }

    override suspend fun setShuffleModeEnabled(enabled: Boolean) {
        _shuffleModeEnabled.value = enabled
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:loopmode:${toLinkPlayLoopMode(enabled, _repeatMode.value)}")
            }
        }
    }

    override suspend fun setRepeatMode(repeatMode: Int) {
        _repeatMode.value = repeatMode
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:loopmode:${toLinkPlayLoopMode(_shuffleModeEnabled.value, repeatMode)}")
            }
        }
    }

    override suspend fun appendToQueue(track: TrackInfo) {
        httpServer?.appendTrack(track)
        syncUpdatedPlaylist()
    }

    override suspend fun appendAlbumToQueue(tracks: List<TrackInfo>) {
        httpServer?.appendTracks(tracks)
        syncUpdatedPlaylist()
    }

    override suspend fun insertNextInQueue(track: TrackInfo) {
        httpServer?.insertTrackAfterIndex(_currentTrackIndex.value, track)
        syncUpdatedPlaylist()
    }

    override suspend fun insertAlbumNextInQueue(tracks: List<TrackInfo>) {
        httpServer?.insertTracksAfterIndex(_currentTrackIndex.value, tracks)
        syncUpdatedPlaylist()
    }

    override suspend fun reorderQueue(fromIndex: Int, toIndex: Int) {
        httpServer?.moveTrack(fromIndex, toIndex)
        syncUpdatedPlaylist()
    }

    override suspend fun removeFromQueue(index: Int) {
        httpServer?.removeTrack(index)
        syncUpdatedPlaylist()
    }

    private suspend fun syncUpdatedPlaylist() {
        val srv = httpServer ?: return
        _tracks.value = srv.getTracksSnapshot()
        if (device.supportsLinkPlay && srv.listeningPort > 0) {
            withContext(Dispatchers.IO) {
                val url = "http://$localHostIp:${srv.listeningPort}/playlist.m3u8"
                val encoded = URLEncoder.encode(url, "UTF-8")
                sendLinkPlayCommand("setPlayerCmd:playlist:$encoded")
            }
        }
    }

    override suspend fun release() {
        if (released) return
        released = true
        stopPolling()
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:stop")
            } else {
                sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Stop",
                    body = "<InstanceID>0</InstanceID>"
                )
            }
            httpServer?.stop()
            httpServer = null
        }
        scope.cancel()
    }

    internal fun startPolling() {
        if (pollingJob?.isActive == true || released) return
        pollingJob = scope.launch {
            var consecutiveFailures = 0
            while (isActive && !released) {
                val success = pollOnce()
                if (success) {
                    consecutiveFailures = 0
                } else {
                    consecutiveFailures++
                    if (consecutiveFailures >= MAX_CONSECUTIVE_POLL_FAILURES && !connectionLostNotified) {
                        connectionLostNotified = true
                        AppLogger.w(TAG, "Lost connection to ${device.friendlyName} after $consecutiveFailures failed polls")
                        withContext(Dispatchers.Main) {
                            onConnectionLost()
                        }
                        break
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    internal fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    internal fun pollOnce(): Boolean {
        if (!device.supportsLinkPlay) {
            val ok = sendSoapActionWithResponse(
                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                controlUrl = device.avTransportControlUrl,
                action = "GetPositionInfo",
                body = "<InstanceID>0</InstanceID>"
            )
            if (ok != null) {
                parseRelTimeFromSoap(ok)?.let { _positionMs.value = it }
                return true
            }
            return false
        }

        val (code, body) = transport.get("${device.baseUrl}/httpapi.asp?command=getPlayerStatusEx")
        if (code !in 200..299 || body.isNullOrBlank()) {
            return false
        }
        return try {
            val json = JSONObject(body)
            val statusStr = json.optString("status").ifBlank { json.optString("play_status") }
            if (statusStr.isNotBlank()) {
                _isPlaying.value = statusStr.equals("play", ignoreCase = true)
            }

            if (json.has("curpos")) {
                val rawPos = json.optString("curpos").toLongOrNull() ?: json.optLong("curpos", -1L)
                if (rawPos >= 0L) {
                    _positionMs.value = normalizeCurposMs(rawPos)
                }
            }

            if (json.has("vol")) {
                val rawVol = json.optString("vol").toIntOrNull() ?: json.optInt("vol", -1)
                if (rawVol in 0..100) {
                    _volume.value = rawVol
                }
            }

            if (json.has("plicurr")) {
                val rawIdx = json.optString("plicurr").toIntOrNull() ?: json.optInt("plicurr", -1)
                if (rawIdx >= 0) {
                    _currentTrackIndex.value = rawIdx
                }
            }

            decodeHexString(json.optString("Title"))?.let { _currentTitle.value = it }
            decodeHexString(json.optString("Artist"))?.let { _currentArtist.value = it }
            decodeHexString(json.optString("Album"))?.let { _currentAlbum.value = it }
            true
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed parsing getPlayerStatusEx: ${e.message}")
            false
        }
    }

    private fun parseRelTimeFromSoap(xml: String): Long? {
        val match = Regex("<RelTime>(\\d{2}):(\\d{2}):(\\d{2})</RelTime>").find(xml) ?: return null
        val (h, m, s) = match.destructured
        return ((h.toLong() * 3600L) + (m.toLong() * 60L) + s.toLong()) * 1000L
    }

    private fun sendLinkPlayCommand(command: String): Boolean {
        val (code, body) = transport.get("${device.baseUrl}/httpapi.asp?command=$command")
        return code in 200..299 && body != null
    }

    private fun sendSoapAction(
        serviceUrn: String,
        controlUrl: String,
        action: String,
        body: String
    ): Boolean = sendSoapActionWithResponse(serviceUrn, controlUrl, action, body) != null

    private fun sendSoapActionWithResponse(
        serviceUrn: String,
        controlUrl: String,
        action: String,
        body: String
    ): String? {
        val envelope = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:$action xmlns:u="$serviceUrn">
                  $body
                </u:$action>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        val (code, responseBody) = transport.postSoap(controlUrl, "$serviceUrn#$action", envelope)
        return if (code in 200..299) responseBody ?: "" else null
    }

    private fun buildDidlMetadata(track: TrackInfo, ip: String, port: Int): String {
        val artTag = if (track.albumId > 0L) {
            "<upnp:albumArtURI>http://$ip:$port/art/${track.albumId}.jpg</upnp:albumArtURI>"
        } else ""
        return """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <item id="${track.id}" parentID="0" restricted="1">
                <dc:title>${escapeXml(track.title)}</dc:title>
                <upnp:artist>${escapeXml(track.artist)}</upnp:artist>
                <upnp:album>${escapeXml(track.albumTitle)}</upnp:album>
                <upnp:originalTrackNumber>${track.trackNumber}</upnp:originalTrackNumber>
                $artTag
                <upnp:class>object.item.audioItem.musicTrack</upnp:class>
              </item>
            </DIDL-Lite>
        """.trimIndent()
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    @Suppress("DEPRECATION")
    protected open fun getWifiIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                val all = interfaces.toList()
                val preferred = all.firstOrNull { iface ->
                    iface.isUp && !iface.isLoopback &&
                        (iface.name.startsWith("wlan") || iface.name.startsWith("wifi")) &&
                        iface.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
                }
                val fallbackIface = preferred ?: all.firstOrNull { iface ->
                    iface.isUp && !iface.isLoopback &&
                        !iface.name.startsWith("tun") && !iface.name.startsWith("ppp") &&
                        iface.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
                }
                val addr = fallbackIface?.inetAddresses?.toList()
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress
                if (!addr.isNullOrBlank()) return addr
            }
        } catch (_: Exception) {
        }

        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val ipInt = wm?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                String.format(
                    "%d.%d.%d.%d",
                    ipInt and 0xff,
                    ipInt shr 8 and 0xff,
                    ipInt shr 16 and 0xff,
                    ipInt shr 24 and 0xff
                )
            } else {
                "127.0.0.1"
            }
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }
}
