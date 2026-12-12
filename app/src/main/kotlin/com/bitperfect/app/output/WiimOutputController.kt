package com.bitperfect.app.output

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.media3.common.Player
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
                    val err = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }
                        .getOrNull()
                        ?.replace("\n", " ")
                        ?.take(256)
                    AppLogger.w(TAG, "HTTP GET $url -> HTTP $code err=${err ?: "<empty>"}")
                    null
                }
                code to body
            } catch (e: Exception) {
                AppLogger.w(TAG, "HTTP GET $url exception: ${e.javaClass.simpleName}: ${e.message}")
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
                    val err = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }
                        .getOrNull()
                        ?.replace("\n", " ")
                        ?.take(400)
                    AppLogger.w(TAG, "SOAP $soapAction url=$url -> HTTP $code fault=${err ?: "<empty>"}")
                    null
                }
                code to body
            } catch (e: Exception) {
                AppLogger.w(TAG, "SOAP $soapAction url=$url exception: ${e.javaClass.simpleName}: ${e.message}")
                -1 to null
            } finally {
                conn?.disconnect()
            }
        }
    }

    companion object {
        private const val TAG = "WiimOutputController"
        private const val POLL_INTERVAL_MS = 1000L
        private const val MAX_CONSECUTIVE_POLL_FAILURES = 6
        private const val TRACK_URI_PROBE_INTERVAL_MS = 4000L
        private const val CURPOS_MICROSECONDS_THRESHOLD_MS = 10L * 3600L * 1000L

        internal const val LINKPLAY_LOOP_MODE_LOOP_ALL = 0
        internal const val LINKPLAY_LOOP_MODE_SINGLE_LOOP = 1
        internal const val LINKPLAY_LOOP_MODE_SHUFFLE_LOOP = 2
        internal const val LINKPLAY_LOOP_MODE_SHUFFLE_NO_LOOP = 3
        internal const val LINKPLAY_LOOP_MODE_NORMAL = 4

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

        internal fun isLinkPlayResponseError(body: String?): Boolean {
            val trimmed = body?.trim().orEmpty()
            if (trimmed.isEmpty()) return true
            val lower = trimmed.lowercase()
            if (lower == "failed" || lower.startsWith("failed") ||
                lower == "unknown command" || lower.startsWith("unknown command") ||
                lower == "error" || lower.startsWith("error:") || lower.startsWith("error ")
            ) {
                return true
            }
            if (trimmed.startsWith("{")) {
                return try {
                    val obj = JSONObject(trimmed)
                    val st = obj.optString("status").lowercase()
                    st == "fail" || st == "failed" || st == "error"
                } catch (_: Exception) {
                    false
                }
            }
            return false
        }

        /**
         * WiiM / LinkPlay loopmode values:
         * 0 = loop all, 1 = single repeat, 2 = shuffle + loop, 3 = shuffle (no loop), 4 = normal (no shuffle, no loop)
         */
        internal fun toLinkPlayLoopMode(shuffleEnabled: Boolean, repeatMode: Int): Int {
            return when {
                repeatMode == Player.REPEAT_MODE_ONE -> LINKPLAY_LOOP_MODE_SINGLE_LOOP
                shuffleEnabled && repeatMode == Player.REPEAT_MODE_ALL -> LINKPLAY_LOOP_MODE_SHUFFLE_LOOP
                shuffleEnabled -> LINKPLAY_LOOP_MODE_SHUFFLE_NO_LOOP
                repeatMode == Player.REPEAT_MODE_ALL -> LINKPLAY_LOOP_MODE_LOOP_ALL
                else -> LINKPLAY_LOOP_MODE_NORMAL
            }
        }

        internal fun extractTrackIdFromUri(uri: String?): Long? {
            if (uri.isNullOrBlank()) return null
            val match = Regex("/track/(-?\\d+)\\.[A-Za-z0-9]+").find(uri) ?: return null
            return match.groupValues.getOrNull(1)?.toLongOrNull()
        }

        internal fun formatHhMmSs(ms: Long): String {
            val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
            val h = totalSeconds / 3600L
            val m = (totalSeconds % 3600L) / 60L
            val s = totalSeconds % 60L
            return String.format("%02d:%02d:%02d", h, m, s)
        }

        internal fun formatDidlDuration(ms: Long): String {
            val clamped = ms.coerceAtLeast(0L)
            val totalSeconds = clamped / 1000L
            val h = totalSeconds / 3600L
            val m = (totalSeconds % 3600L) / 60L
            val s = totalSeconds % 60L
            val millis = clamped % 1000L
            return String.format("%02d:%02d:%02d.%03d", h, m, s, millis)
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollingJob: Job? = null
    private val immediatePollTrigger = Channel<Unit>(Channel.CONFLATED)

    private val lockSync = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var httpServer: FlacHttpServer? = null

    @Volatile
    private var released = false

    @Volatile
    private var connectionLostNotified = false

    @Volatile
    private var usingSingleUriMode = false

    @Volatile
    private var observedRemotePlayingForCurrentTrack = false

    @Volatile
    private var queuedNextTrackIndex: Int? = null

    @Volatile
    private var lastObservedTrackPosMs: Long = 0L

    @Volatile
    private var lastTrackTransitionTimeMs: Long = 0L

    @Volatile
    private var lastTrackUriProbeMs: Long = 0L

    @Volatile
    private var correctedLoopModeForCurrentTrack: Boolean = false

    @Volatile
    private var lastLoggedTransportState: String? = null

    @Volatile
    private var pendingSeekPositionMs: Long? = null

    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    internal var enableAutoPollingForTest: Boolean = true

    @Volatile
    private var pauseGuardUntilMs: Long = 0L

    @Volatile
    private var seekGuardTargetMs: Long = 0L

    @Volatile
    private var seekGuardUntilMs: Long = 0L

    private val deferredSeekLock = Any()
    private var deferredSeekJob: Job? = null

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
            AppLogger.i(TAG, "takeOver(empty queue) probe '${device.friendlyName}' -> reachable=$reachable")
            if (!reachable) return false
            _isPlaying.value = false
            startPolling()
            return true
        }

        val serverStarted = withContext(Dispatchers.IO) {
            try {
                httpServer?.stop()
                localHostIp = getWifiIpAddress()
                if (localHostIp == "127.0.0.1") {
                    AppLogger.w(
                        TAG,
                        "Wi-Fi IP resolved to 127.0.0.1; speaker ${device.ipAddress} may not reach HTTP stream"
                    )
                }
                val srv = FlacHttpServer(context, tracks) { localHostIp }
                val port = srv.start(0)
                if (port <= 0) {
                    AppLogger.e(TAG, "Failed starting FlacHttpServer (port=$port)")
                    srv.stop()
                    return@withContext false
                }
                httpServer = srv

                AppLogger.i(
                    TAG,
                    "takeOver target='${device.friendlyName}' ip=${device.ipAddress} linkPlay=${device.supportsLinkPlay} " +
                        "avTransport=${device.avTransportControlUrl} host=$localHostIp:$port " +
                        "tracks=${tracks.size} startIndex=$safeIndex startMs=$compensatedStartMs playWhenReady=$playWhenReady"
                )

                val commandSuccess = startPlaybackAtIndex(
                    tracks = tracks,
                    index = safeIndex,
                    startPositionMs = compensatedStartMs,
                    playWhenReady = playWhenReady
                )

                if (commandSuccess && device.supportsLinkPlay) {
                    // Single-URI AVTransport mode manages repeat/shuffle on Android;
                    // keep the speaker itself in non-looping normal mode (4) so it never loops a single track URI.
                    sendLinkPlayCommand(
                        "setPlayerCmd:loopmode:${LINKPLAY_LOOP_MODE_NORMAL}"
                    )
                }

                if (!commandSuccess) {
                    AppLogger.w(TAG, "takeOver failed to start playback on '${device.friendlyName}'")
                    srv.stop()
                    httpServer = null
                    return@withContext false
                }
                true
            } catch (e: Exception) {
                AppLogger.e(TAG, "takeOver threw exception for '${device.friendlyName}': ${e.message}", e)
                httpServer?.stop()
                httpServer = null
                false
            }
        }

        if (!serverStarted) {
            releasePlaybackLocks()
            return false
        }

        _isPlaying.value = playWhenReady
        if (playWhenReady) {
            acquirePlaybackLocks()
        } else {
            releasePlaybackLocks()
        }
        startPolling()
        return true
    }

    private fun startPlaybackAtIndex(
        tracks: List<TrackInfo>,
        index: Int,
        startPositionMs: Long,
        playWhenReady: Boolean
    ): Boolean {
        val srv = httpServer ?: return false
        val port = srv.listeningPort
        if (port <= 0) return false
        val track = tracks.getOrNull(index) ?: return false

        val trackUrl = "http://$localHostIp:$port/track/${track.id}.flac"
        val didl = buildDidlMetadata(track, localHostIp, port, trackUrl)
        observedRemotePlayingForCurrentTrack = false
        usingSingleUriMode = true
        queuedNextTrackIndex = null
        lastObservedTrackPosMs = startPositionMs.coerceAtLeast(0L)
        lastTrackTransitionTimeMs = clockMs()
        lastTrackUriProbeMs = 0L
        correctedLoopModeForCurrentTrack = false
        lastLoggedTransportState = null
        pauseGuardUntilMs = 0L
        cancelDeferredSeek()

        if (startPositionMs > 0L) {
            pendingSeekPositionMs = startPositionMs
            seekGuardTargetMs = startPositionMs
            seekGuardUntilMs = clockMs() + 8000L
            _positionMs.value = startPositionMs
        } else {
            pendingSeekPositionMs = null
            seekGuardTargetMs = 0L
            seekGuardUntilMs = 0L
        }

        AppLogger.i(TAG, "Loading track index=$index id=${track.id} title='${track.title}' url=$trackUrl startMs=$startPositionMs")

        // Primary path for ALL UPnP/WiiM devices: standard AVTransport SetAVTransportURI + Play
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

        if (setUriOk) {
            queueNextUriBestEffort(tracks, index, port)

            val playOk = if (playWhenReady) {
                sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Play",
                    body = "<InstanceID>0</InstanceID><Speed>1</Speed>"
                )
            } else {
                true
            }

            if (playOk) {
                if (playWhenReady && startPositionMs > 0L) {
                    launchDeferredSeek(startPositionMs)
                } else if (!playWhenReady) {
                    sendSoapAction(
                        serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                        controlUrl = device.avTransportControlUrl,
                        action = "Pause",
                        body = "<InstanceID>0</InstanceID>"
                    )
                }
                AppLogger.i(TAG, "AVTransport playback armed successfully for '${track.title}' (play=$playWhenReady)")
                return true
            }
            AppLogger.w(TAG, "AVTransport SetAVTransportURI succeeded but Play SOAP failed")
        } else {
            AppLogger.w(TAG, "AVTransport SetAVTransportURI failed at ${device.avTransportControlUrl}")
        }

        // Fallback for LinkPlay speakers when UPnP AVTransport fails: direct track HTTP URL (not .m3u8)
        if (device.supportsLinkPlay) {
            val encodedTrackUrl = URLEncoder.encode(trackUrl, "UTF-8")
            AppLogger.i(TAG, "Falling back to LinkPlay direct track URL: setPlayerCmd:play:$trackUrl")
            val played = sendLinkPlayCommand("setPlayerCmd:play:$encodedTrackUrl")
            if (played) {
                if (playWhenReady && startPositionMs > 0L) {
                    launchDeferredSeek(startPositionMs)
                } else if (!playWhenReady) {
                    sendLinkPlayCommand("setPlayerCmd:pause")
                }
                return true
            }
            AppLogger.w(TAG, "LinkPlay direct track play fallback also failed")
        }

        pendingSeekPositionMs = null
        seekGuardUntilMs = 0L
        return false
    }

    private fun cancelDeferredSeek() {
        synchronized(deferredSeekLock) {
            deferredSeekJob?.cancel()
            deferredSeekJob = null
        }
    }

    private fun launchDeferredSeek(targetMs: Long) {
        if (targetMs <= 0L || released) return
        val generationMs = targetMs
        synchronized(deferredSeekLock) {
            deferredSeekJob?.cancel()
            deferredSeekJob = scope.launch {
                val maxAttempts = 25 // ~3.75s max wait for stream open & status=play
                var ready = false
                for (attempt in 0 until maxAttempts) {
                    if (!isActive || released) return@launch
                    val state = queryRemotePlaybackState()
                    if (state.isPlaying) {
                        ready = true
                        AppLogger.d(TAG, "Speaker '${device.friendlyName}' reached play state after ${attempt * 150}ms; seeking to ${generationMs}ms")
                        break
                    }
                    delay(150L)
                }
                if (!ready) {
                    AppLogger.w(TAG, "Timed out waiting for play state on '${device.friendlyName}'; attempting seek to ${generationMs}ms anyway")
                }

                sendSeekWithFallback(generationMs)

                if (generationMs >= 3000L) {
                    delay(650L)
                    if (!isActive || released) return@launch
                    val verifyState = queryRemotePlaybackState()
                    val observedPos = verifyState.positionMs
                    val minExpected = (generationMs - 5000L).coerceAtLeast(1500L)
                    if (observedPos != null && observedPos < minExpected) {
                        AppLogger.w(
                            TAG,
                            "Speaker '${device.friendlyName}' still at ${observedPos}ms after seek to ${generationMs}ms; retrying seek"
                        )
                        sendSeekWithFallback(generationMs)
                    }
                }

                if (pendingSeekPositionMs == generationMs) {
                    pendingSeekPositionMs = null
                }
                seekGuardUntilMs = clockMs() + 2000L
            }
        }
    }

    internal suspend fun awaitPendingSeekForTest() {
        val job = synchronized(deferredSeekLock) { deferredSeekJob }
        job?.join()
    }

    private data class RemotePlaybackState(
        val isPlaying: Boolean,
        val positionMs: Long?
    )

    private fun queryRemotePlaybackState(): RemotePlaybackState {
        if (device.supportsLinkPlay) {
            val (code, body) = transport.get(
                "${device.baseUrl}/httpapi.asp?command=getPlayerStatusEx",
                connectTimeoutMs = 1000,
                readTimeoutMs = 1500
            )
            if (code in 200..299 && !body.isNullOrBlank()) {
                try {
                    val json = JSONObject(body)
                    val statusStr = json.optString("status").ifBlank { json.optString("play_status") }
                    val playing = statusStr.equals("play", ignoreCase = true) ||
                        statusStr.equals("playing", ignoreCase = true)
                    val pos = if (json.has("curpos")) {
                        val rawPos = json.optString("curpos").toLongOrNull() ?: json.optLong("curpos", -1L)
                        if (rawPos >= 0L) normalizeCurposMs(rawPos) else 0L
                    } else {
                        null
                    }
                    return RemotePlaybackState(playing, pos)
                } catch (_: Exception) {
                }
            }
        }

        val transportXml = sendSoapActionWithResponse(
            serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
            controlUrl = device.avTransportControlUrl,
            action = "GetTransportInfo",
            body = "<InstanceID>0</InstanceID>"
        )
        val playing = transportXml?.let { parseTransportStateFromSoap(it) } == "PLAYING"
        val posXml = if (playing) {
            sendSoapActionWithResponse(
                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                controlUrl = device.avTransportControlUrl,
                action = "GetPositionInfo",
                body = "<InstanceID>0</InstanceID>"
            )
        } else {
            null
        }
        val pos = posXml?.let { parseRelTimeFromSoap(it) }
        return RemotePlaybackState(playing, pos)
    }

    private fun sendSeekWithFallback(targetMs: Long): Boolean {
        val clampedMs = targetMs.coerceAtLeast(0L)
        val targetRelTime = formatHhMmSs(clampedMs)
        val upnpOk = sendSoapAction(
            serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
            controlUrl = device.avTransportControlUrl,
            action = "Seek",
            body = """
                <InstanceID>0</InstanceID>
                <Unit>REL_TIME</Unit>
                <Target>$targetRelTime</Target>
            """.trimIndent()
        )
        AppLogger.i(TAG, "Seek SOAP target=$targetRelTime (${clampedMs}ms) -> ok=$upnpOk")
        if (!upnpOk && device.supportsLinkPlay) {
            return sendLinkPlayCommand("setPlayerCmd:seek:${clampedMs / 1000L}")
        }
        return upnpOk
    }

    private fun queueNextUriBestEffort(tracks: List<TrackInfo>, currentIndex: Int, port: Int) {
        val nextIdx = resolveNextTrackIndex(tracks, currentIndex)
        if (nextIdx == null) {
            queuedNextTrackIndex = null
            val cleared = sendSoapAction(
                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                controlUrl = device.avTransportControlUrl,
                action = "SetNextAVTransportURI",
                body = """
                    <InstanceID>0</InstanceID>
                    <NextURI></NextURI>
                    <NextURIMetaData></NextURIMetaData>
                """.trimIndent()
            )
            AppLogger.d(TAG, "SetNextAVTransportURI cleared (end of queue) -> ok=$cleared")
            return
        }
        val nextTrack = tracks.getOrNull(nextIdx) ?: run {
            queuedNextTrackIndex = null
            return
        }
        val nextUrl = "http://$localHostIp:$port/track/${nextTrack.id}.flac"
        val nextDidl = buildDidlMetadata(nextTrack, localHostIp, port, nextUrl)
        val ok = sendSoapAction(
            serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
            controlUrl = device.avTransportControlUrl,
            action = "SetNextAVTransportURI",
            body = """
                <InstanceID>0</InstanceID>
                <NextURI>${escapeXml(nextUrl)}</NextURI>
                <NextURIMetaData>${escapeXml(nextDidl)}</NextURIMetaData>
            """.trimIndent()
        )
        queuedNextTrackIndex = if (ok) nextIdx else null
        AppLogger.d(TAG, "SetNextAVTransportURI idx=$nextIdx ('${nextTrack.title}') -> ok=$ok")
    }

    private fun resolveNextTrackIndex(tracks: List<TrackInfo>, currentIndex: Int): Int? {
        if (tracks.isEmpty()) return null
        if (_repeatMode.value == Player.REPEAT_MODE_ONE) return currentIndex
        if (currentIndex + 1 < tracks.size) return currentIndex + 1
        return if (_repeatMode.value == Player.REPEAT_MODE_ALL) 0 else null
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
        pauseGuardUntilMs = 0L
        _isPlaying.value = true
        acquirePlaybackLocks()
        val pendingTarget = pendingSeekPositionMs
        withContext(Dispatchers.IO) {
            val upnpOk = sendSoapAction(
                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                controlUrl = device.avTransportControlUrl,
                action = "Play",
                body = "<InstanceID>0</InstanceID><Speed>1</Speed>"
            )
            if (!upnpOk && device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:resume")
            }
            if (pendingTarget != null && pendingTarget > 0L) {
                launchDeferredSeek(pendingTarget)
            }
        }
    }

    override suspend fun pause() {
        pauseGuardUntilMs = clockMs() + 1500L
        _isPlaying.value = false
        releasePlaybackLocks()
        withContext(Dispatchers.IO) {
            val upnpOk = sendSoapAction(
                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                controlUrl = device.avTransportControlUrl,
                action = "Pause",
                body = "<InstanceID>0</InstanceID>"
            )
            if (!upnpOk && device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:pause")
            }
        }
    }

    fun optimisticallySetPlaying(playing: Boolean) {
        if (playing) {
            pauseGuardUntilMs = 0L
            _isPlaying.value = true
            acquirePlaybackLocks()
        } else {
            pauseGuardUntilMs = clockMs() + 1500L
            _isPlaying.value = false
            releasePlaybackLocks()
        }
    }

    override suspend fun seekTo(positionMs: Long) {
        val targetMs = positionMs.coerceAtLeast(0L)
        pendingSeekPositionMs = null
        cancelDeferredSeek()
        seekGuardTargetMs = targetMs
        seekGuardUntilMs = clockMs() + 3000L
        lastObservedTrackPosMs = targetMs
        _positionMs.value = targetMs
        withContext(Dispatchers.IO) {
            sendSeekWithFallback(targetMs)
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
            if (currentList.getOrNull(nextIndex) != null && (httpServer?.listeningPort ?: -1) > 0) {
                startPlaybackAtIndex(currentList, nextIndex, 0L, _isPlaying.value)
            } else {
                val upnpOk = sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Next",
                    body = "<InstanceID>0</InstanceID>"
                )
                if (!upnpOk && device.supportsLinkPlay) {
                    sendLinkPlayCommand("setPlayerCmd:next")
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
            if (currentList.getOrNull(prevIndex) != null && (httpServer?.listeningPort ?: -1) > 0) {
                startPlaybackAtIndex(currentList, prevIndex, 0L, _isPlaying.value)
            } else {
                val upnpOk = sendSoapAction(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "Previous",
                    body = "<InstanceID>0</InstanceID>"
                )
                if (!upnpOk && device.supportsLinkPlay) {
                    sendLinkPlayCommand("setPlayerCmd:prev")
                }
            }
        }
    }

    override suspend fun setVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        _volume.value = clamped
        withContext(Dispatchers.IO) {
            val linkPlayOk = if (device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:vol:$clamped")
            } else {
                false
            }
            if (!linkPlayOk) {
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
                val mode = if (usingSingleUriMode) LINKPLAY_LOOP_MODE_NORMAL else toLinkPlayLoopMode(enabled, _repeatMode.value)
                sendLinkPlayCommand("setPlayerCmd:loopmode:$mode")
            }
        }
    }

    override suspend fun setRepeatMode(repeatMode: Int) {
        _repeatMode.value = repeatMode
        withContext(Dispatchers.IO) {
            if (device.supportsLinkPlay) {
                val mode = if (usingSingleUriMode) LINKPLAY_LOOP_MODE_NORMAL else toLinkPlayLoopMode(_shuffleModeEnabled.value, repeatMode)
                sendLinkPlayCommand("setPlayerCmd:loopmode:$mode")
            }
            val srv = httpServer ?: return@withContext
            val port = srv.listeningPort
            if (port > 0) {
                queueNextUriBestEffort(_tracks.value, _currentTrackIndex.value, port)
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
        val updated = srv.getTracksSnapshot()
        _tracks.value = updated
        if (srv.listeningPort > 0) {
            withContext(Dispatchers.IO) {
                queueNextUriBestEffort(updated, _currentTrackIndex.value, srv.listeningPort)
            }
        }
    }

    override suspend fun release() {
        if (released) return
        released = true
        AppLogger.i(TAG, "Releasing controller for '${device.friendlyName}'")
        cancelDeferredSeek()
        stopPolling()
        releasePlaybackLocks()
        withContext(Dispatchers.IO) {
            val stopped = sendSoapAction(
                serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                controlUrl = device.avTransportControlUrl,
                action = "Stop",
                body = "<InstanceID>0</InstanceID>"
            )
            if (!stopped && device.supportsLinkPlay) {
                sendLinkPlayCommand("setPlayerCmd:stop")
            }
            httpServer?.stop()
            httpServer = null
        }
        scope.cancel()
    }

    private fun acquirePlaybackLocks() {
        synchronized(lockSync) {
            if (released) return
            try {
                if (wakeLock == null) {
                    val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CDPocket::WiimCastWakeLock")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire()
                }
            } catch (_: Throwable) {
            }
            try {
                if (wifiLock == null) {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(mode, "CDPocket::WiimCastWifiLock")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun releasePlaybackLocks() {
        synchronized(lockSync) {
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
            } catch (_: Throwable) {
            }
            try {
                if (wifiLock?.isHeld == true) {
                    wifiLock?.release()
                }
            } catch (_: Throwable) {
            }
        }
    }

    internal fun isWakeLockHeldForTest(): Boolean = synchronized(lockSync) {
        wakeLock?.isHeld == true
    }

    internal fun isWifiLockHeldForTest(): Boolean = synchronized(lockSync) {
        wifiLock?.isHeld == true
    }

    open fun triggerImmediatePoll() {
        if (released) return
        immediatePollTrigger.trySend(Unit)
    }

    internal fun startPolling() {
        if (!enableAutoPollingForTest || pollingJob?.isActive == true || released) return
        pollingJob = scope.launch {
            var consecutiveFailures = 0
            while (isActive && !released) {
                val success = pollOnce()
                if (success) {
                    consecutiveFailures = 0
                } else {
                    consecutiveFailures++
                    AppLogger.d(
                        TAG,
                        "Poll failed ($consecutiveFailures/$MAX_CONSECUTIVE_POLL_FAILURES) for '${device.friendlyName}'"
                    )
                    if (consecutiveFailures >= MAX_CONSECUTIVE_POLL_FAILURES && !connectionLostNotified) {
                        connectionLostNotified = true
                        releasePlaybackLocks()
                        AppLogger.w(TAG, "Lost connection to ${device.friendlyName} after $consecutiveFailures failed polls")
                        withContext(Dispatchers.Main) {
                            onConnectionLost()
                        }
                        break
                    }
                }
                withTimeoutOrNull(POLL_INTERVAL_MS) {
                    immediatePollTrigger.receive()
                }
            }
        }
    }

    internal fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    internal fun pollOnce(): Boolean {
        if (!device.supportsLinkPlay) {
            return pollUpnpOnly()
        }

        val (code, body) = transport.get("${device.baseUrl}/httpapi.asp?command=getPlayerStatusEx")
        if (code !in 200..299 || body.isNullOrBlank()) {
            return pollUpnpOnly()
        }
        return try {
            val json = JSONObject(body)
            val statusStr = json.optString("status").ifBlank { json.optString("play_status") }
            if (statusStr.isNotBlank() && statusStr != lastLoggedTransportState) {
                lastLoggedTransportState = statusStr
                AppLogger.d(
                    TAG,
                    "Poll '${device.friendlyName}' status=$statusStr curpos=${json.optString("curpos")} vol=${json.optString("vol")}"
                )
            }

            if (usingSingleUriMode && json.has("loop")) {
                val reportedLoop = json.optString("loop").toIntOrNull() ?: json.optInt("loop", -1)
                if (reportedLoop in 0..2 && !correctedLoopModeForCurrentTrack) {
                    correctedLoopModeForCurrentTrack = true
                    AppLogger.i(TAG, "Speaker '${device.friendlyName}' reported loop=$reportedLoop in single-URI mode; resetting to normal=$LINKPLAY_LOOP_MODE_NORMAL")
                    sendLinkPlayCommand("setPlayerCmd:loopmode:$LINKPLAY_LOOP_MODE_NORMAL")
                }
            }

            if (statusStr.equals("play", ignoreCase = true) || statusStr.equals("playing", ignoreCase = true)) {
                if (clockMs() >= pauseGuardUntilMs) {
                    observedRemotePlayingForCurrentTrack = true
                    _isPlaying.value = true
                    acquirePlaybackLocks()
                }
            } else if (statusStr.equals("pause", ignoreCase = true) || statusStr.equals("paused", ignoreCase = true)) {
                pauseGuardUntilMs = 0L
                _isPlaying.value = false
                releasePlaybackLocks()
            } else if (statusStr.equals("stop", ignoreCase = true) || statusStr.equals("stopped", ignoreCase = true)) {
                pauseGuardUntilMs = 0L
                handleRemoteStopped()
                return true
            }

            val prevObservedPos = lastObservedTrackPosMs
            if (json.has("curpos")) {
                val rawPos = json.optString("curpos").toLongOrNull() ?: json.optLong("curpos", -1L)
                if (rawPos >= 0L) {
                    val normalizedPos = normalizeCurposMs(rawPos)
                    applyPolledPositionMs(normalizedPos)
                    lastObservedTrackPosMs = _positionMs.value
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
                // In single-URI AVTransport mode WiiM reports plicurr="0"; do not clobber our queue index with 0.
                if (rawIdx >= 0 && rawIdx < _tracks.value.size && (!usingSingleUriMode || rawIdx > 0)) {
                    _currentTrackIndex.value = rawIdx
                } else if (rawIdx >= 0 && _tracks.value.isEmpty() && !usingSingleUriMode) {
                    _currentTrackIndex.value = rawIdx
                }
            }

            val decodedTitle = decodeHexString(json.optString("Title"))?.takeIf { !isLikelyRawTrackUrl(it) }
            val decodedArtist = decodeHexString(json.optString("Artist"))?.takeIf { !isLikelyRawTrackUrl(it) }
            val decodedAlbum = decodeHexString(json.optString("Album"))?.takeIf { !isLikelyRawTrackUrl(it) }

            val tracksSnapshot = _tracks.value
            val advancedThisPoll = if (usingSingleUriMode && _isPlaying.value && tracksSnapshot.isNotEmpty()) {
                checkAndSyncRemoteTrackTransition(
                    tracks = tracksSnapshot,
                    prevObservedPos = prevObservedPos,
                    decodedTitle = decodedTitle,
                    posXmlFromUpnp = null
                )
            } else {
                false
            }

            if (!advancedThisPoll) {
                decodedTitle?.let { _currentTitle.value = it }
                decodedArtist?.let { _currentArtist.value = it }
                decodedAlbum?.let { _currentAlbum.value = it }
            }
            true
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed parsing getPlayerStatusEx: ${e.message}")
            false
        }
    }

    private fun pollUpnpOnly(): Boolean {
        val posXml = sendSoapActionWithResponse(
            serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
            controlUrl = device.avTransportControlUrl,
            action = "GetPositionInfo",
            body = "<InstanceID>0</InstanceID>"
        ) ?: return false

        val prevObservedPos = lastObservedTrackPosMs
        val parsedRelTime = parseRelTimeFromSoap(posXml)
        parsedRelTime?.let {
            applyPolledPositionMs(it)
            lastObservedTrackPosMs = _positionMs.value
        }

        val transportXml = sendSoapActionWithResponse(
            serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
            controlUrl = device.avTransportControlUrl,
            action = "GetTransportInfo",
            body = "<InstanceID>0</InstanceID>"
        )
        if (transportXml != null) {
            val state = parseTransportStateFromSoap(transportXml)
            if (state != null && state != lastLoggedTransportState) {
                lastLoggedTransportState = state
                AppLogger.d(TAG, "UPnP Poll '${device.friendlyName}' CurrentTransportState=$state")
            }
            when (state) {
                "PLAYING" -> {
                    if (clockMs() >= pauseGuardUntilMs) {
                        observedRemotePlayingForCurrentTrack = true
                        _isPlaying.value = true
                        acquirePlaybackLocks()
                    }
                    val tracksSnapshot = _tracks.value
                    if (usingSingleUriMode && tracksSnapshot.isNotEmpty()) {
                        checkAndSyncRemoteTrackTransition(
                            tracks = tracksSnapshot,
                            prevObservedPos = prevObservedPos,
                            decodedTitle = null,
                            posXmlFromUpnp = posXml
                        )
                    }
                }
                "PAUSED_PLAYBACK" -> {
                    pauseGuardUntilMs = 0L
                    _isPlaying.value = false
                    releasePlaybackLocks()
                }
                "STOPPED" -> {
                    pauseGuardUntilMs = 0L
                    handleRemoteStopped()
                }
            }
        }
        return true
    }

    private fun checkAndSyncRemoteTrackTransition(
        tracks: List<TrackInfo>,
        prevObservedPos: Long,
        decodedTitle: String?,
        posXmlFromUpnp: String?
    ): Boolean {
        val curIndex = _currentTrackIndex.value
        val curTrack = tracks.getOrNull(curIndex) ?: return false
        val queuedIdx = queuedNextTrackIndex
        val queuedTrack = queuedIdx?.let { tracks.getOrNull(it) }
        val now = clockMs()
        val posMs = _positionMs.value
        val notSeeking = pendingSeekPositionMs == null && now >= seekGuardUntilMs

        val titleChangedToQueued = decodedTitle != null &&
            queuedTrack != null &&
            !decodedTitle.equals(curTrack.title, ignoreCase = true) &&
            decodedTitle.equals(queuedTrack.title, ignoreCase = true)

        val posWrappedBack = notSeeking &&
            (now - lastTrackTransitionTimeMs) >= 5_000L &&
            (
                (prevObservedPos >= 15_000L && posMs in 0L..10_000L) ||
                    (curTrack.durationMs in 1L..19_999L &&
                        prevObservedPos >= (curTrack.durationMs / 2L).coerceAtLeast(3_000L) &&
                        posMs < 3_000L)
                )

        val nearOrPastDuration = queuedIdx != null &&
            curTrack.durationMs > 0L &&
            prevObservedPos >= (curTrack.durationMs - 8_000L).coerceAtLeast(10_000L) &&
            (now - lastTrackUriProbeMs) >= 1_500L

        val periodicProbeDue = queuedIdx != null &&
            (now - lastTrackUriProbeMs) >= TRACK_URI_PROBE_INTERVAL_MS &&
            (now - lastTrackTransitionTimeMs) >= TRACK_URI_PROBE_INTERVAL_MS

        val posXml = when {
            posXmlFromUpnp != null -> posXmlFromUpnp
            titleChangedToQueued || posWrappedBack || nearOrPastDuration || periodicProbeDue -> {
                lastTrackUriProbeMs = now
                sendSoapActionWithResponse(
                    serviceUrn = "urn:schemas-upnp-org:service:AVTransport:1",
                    controlUrl = device.avTransportControlUrl,
                    action = "GetPositionInfo",
                    body = "<InstanceID>0</InstanceID>"
                )
            }
            else -> null
        }

        val remoteTrackId = posXml?.let { extractTrackIdFromUri(parseTrackUriFromSoap(it)) }
        if (remoteTrackId != null && remoteTrackId != curTrack.id) {
            val matchedIdx = when {
                queuedTrack != null && queuedTrack.id == remoteTrackId -> queuedIdx
                else -> findMatchingTrackIndex(tracks, remoteTrackId, curIndex)
            }
            if (matchedIdx != null) {
                advanceToGaplessNextTrack(tracks, matchedIdx, posMs)
                return true
            }
        }

        if (remoteTrackId == null && titleChangedToQueued) {
            queuedIdx?.let {
                advanceToGaplessNextTrack(tracks, it, posMs)
                return true
            }
        }

        val wrappedAtTrackEnd = posWrappedBack &&
            (now - lastTrackTransitionTimeMs) >= 8_000L &&
            (curTrack.durationMs <= 0L || prevObservedPos >= (curTrack.durationMs - 15_000L).coerceAtLeast(15_000L))

        if (wrappedAtTrackEnd && (remoteTrackId == null || remoteTrackId == curTrack.id)) {
            if (_repeatMode.value == Player.REPEAT_MODE_ONE) {
                lastTrackTransitionTimeMs = now
                lastObservedTrackPosMs = posMs
                val port = httpServer?.listeningPort ?: -1
                if (port > 0) {
                    queueNextUriBestEffort(tracks, curIndex, port)
                }
                return false
            }
            AppLogger.w(
                TAG,
                "Detected unexpected track loop/restart on '${device.friendlyName}' for '${curTrack.title}' ($prevObservedPos -> $posMs); advancing queue"
            )
            handleRemoteStopped()
            return true
        }

        return false
    }

    private fun findMatchingTrackIndex(tracks: List<TrackInfo>, trackId: Long, currentIndex: Int): Int? {
        val nextCandidate = currentIndex + 1
        if (nextCandidate in tracks.indices && tracks[nextCandidate].id == trackId) {
            return nextCandidate
        }
        val idx = tracks.indexOfFirst { it.id == trackId }
        return if (idx >= 0) idx else null
    }

    private fun advanceToGaplessNextTrack(
        tracks: List<TrackInfo>,
        nextIdx: Int,
        observedPositionMs: Long
    ) {
        val nextTrack = tracks.getOrNull(nextIdx) ?: return
        val clampedPos = observedPositionMs.coerceAtLeast(0L)
        AppLogger.i(TAG, "Gapless transition detected on '${device.friendlyName}': index=${_currentTrackIndex.value} -> $nextIdx ('${nextTrack.title}')")
        _currentTrackIndex.value = nextIdx
        _positionMs.value = clampedPos
        _currentTitle.value = nextTrack.title
        _currentArtist.value = nextTrack.artist
        _currentAlbum.value = nextTrack.albumTitle
        observedRemotePlayingForCurrentTrack = true
        lastObservedTrackPosMs = clampedPos
        lastTrackTransitionTimeMs = clockMs()
        lastTrackUriProbeMs = lastTrackTransitionTimeMs
        correctedLoopModeForCurrentTrack = false
        queuedNextTrackIndex = null

        val port = httpServer?.listeningPort ?: -1
        if (port > 0) {
            queueNextUriBestEffort(tracks, nextIdx, port)
        }
    }

    private fun applyPolledPositionMs(normalizedPosMs: Long) {
        val pending = pendingSeekPositionMs
        if (pending != null && pending > 0L) {
            if (kotlin.math.abs(normalizedPosMs - pending) <= 4000L) {
                pendingSeekPositionMs = null
                _positionMs.value = normalizedPosMs
            }
            return
        }

        val now = clockMs()
        if (now < seekGuardUntilMs) {
            if (kotlin.math.abs(normalizedPosMs - seekGuardTargetMs) > 4000L) {
                return
            }
            seekGuardUntilMs = 0L
        }

        _positionMs.value = normalizedPosMs
    }

    private fun handleRemoteStopped() {
        if (!usingSingleUriMode || !observedRemotePlayingForCurrentTrack || !_isPlaying.value) {
            return
        }
        observedRemotePlayingForCurrentTrack = false
        val currentList = _tracks.value
        val nextIdx = resolveNextTrackIndex(currentList, _currentTrackIndex.value)
        if (nextIdx != null && (httpServer?.listeningPort ?: -1) > 0) {
            AppLogger.i(TAG, "Track finished on '${device.friendlyName}'; auto-advancing to index=$nextIdx")
            _currentTrackIndex.value = nextIdx
            _positionMs.value = 0L
            currentList.getOrNull(nextIdx)?.let { nextTrack ->
                _currentTitle.value = nextTrack.title
                _currentArtist.value = nextTrack.artist
                _currentAlbum.value = nextTrack.albumTitle
            }
            startPlaybackAtIndex(currentList, nextIdx, 0L, playWhenReady = true)
        } else {
            AppLogger.i(TAG, "Queue ended on '${device.friendlyName}'")
            queuedNextTrackIndex = null
            _isPlaying.value = false
            releasePlaybackLocks()
        }
    }

    private fun isLikelyRawTrackUrl(text: String): Boolean {
        val lower = text.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.endsWith(".flac")
    }

    private fun parseRelTimeFromSoap(xml: String): Long? {
        val match = Regex("<RelTime>(\\d{2}):(\\d{2}):(\\d{2})</RelTime>").find(xml) ?: return null
        val (h, m, s) = match.destructured
        return ((h.toLong() * 3600L) + (m.toLong() * 60L) + s.toLong()) * 1000L
    }

    private fun parseTrackUriFromSoap(xml: String): String? {
        val match = Regex("<TrackURI>([^<]*)</TrackURI>", RegexOption.IGNORE_CASE).find(xml)
            ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun parseTransportStateFromSoap(xml: String): String? {
        val match = Regex("<CurrentTransportState>([^<]+)</CurrentTransportState>", RegexOption.IGNORE_CASE)
            .find(xml) ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.uppercase()
    }

    private fun sendLinkPlayCommand(command: String): Boolean {
        val url = "${device.baseUrl}/httpapi.asp?command=$command"
        val (code, body) = transport.get(url)
        val ok = code in 200..299 && !isLinkPlayResponseError(body)
        if (!ok) {
            AppLogger.w(TAG, "LinkPlay command '$command' failed: HTTP $code body=${body?.take(120)}")
        } else {
            AppLogger.d(TAG, "LinkPlay command '$command' -> HTTP $code body=${body?.take(80)}")
        }
        return ok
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

    private fun buildDidlMetadata(track: TrackInfo, ip: String, port: Int, trackUrl: String): String {
        val artTag = if (track.albumId > 0L) {
            "<upnp:albumArtURI>http://$ip:$port/art/${track.albumId}.jpg</upnp:albumArtURI>"
        } else ""
        val durationAttr = if (track.durationMs > 0L) {
            " duration=\"${formatDidlDuration(track.durationMs)}\""
        } else ""
        return """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <item id="${track.id}" parentID="0" restricted="1">
                <dc:title>${escapeXml(track.title)}</dc:title>
                <upnp:artist>${escapeXml(track.artist)}</upnp:artist>
                <upnp:album>${escapeXml(track.albumTitle)}</upnp:album>
                <upnp:originalTrackNumber>${track.trackNumber}</upnp:originalTrackNumber>
                $artTag
                <res protocolInfo="http-get:*:audio/flac:*"$durationAttr>${escapeXml(trackUrl)}</res>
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
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val networks = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
                } else {
                    cm.allNetworks.toList()
                }.distinct()

                for (network in networks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        val lp = cm.getLinkProperties(network)
                        val ipv4 = lp?.linkAddresses
                            ?.mapNotNull { it.address as? Inet4Address }
                            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                            ?.hostAddress
                        if (!ipv4.isNullOrBlank()) {
                            AppLogger.d(TAG, "Resolved Wi-Fi IP via ConnectivityManager: $ipv4")
                            return ipv4
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.d(TAG, "ConnectivityManager IP lookup failed: ${e.message}")
        }

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                val all = interfaces.toList().filter { iface ->
                    iface.isUp && !iface.isLoopback &&
                        !iface.name.startsWith("tun") &&
                        !iface.name.startsWith("ppp") &&
                        !iface.name.startsWith("rmnet") &&
                        !iface.name.startsWith("ccmni") &&
                        !iface.name.startsWith("p2p") &&
                        !iface.name.startsWith("dummy") &&
                        !iface.name.startsWith("v4-")
                }
                val preferred = all.firstOrNull { iface ->
                    (iface.name.startsWith("wlan") || iface.name.startsWith("wifi") ||
                        iface.name.startsWith("ap") || iface.name.startsWith("swlan")) &&
                        iface.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
                } ?: all.firstOrNull { iface ->
                    iface.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
                }
                val addr = preferred?.inetAddresses?.toList()
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress
                if (!addr.isNullOrBlank()) {
                    AppLogger.d(TAG, "Resolved Wi-Fi IP via NetworkInterface(${preferred?.name}): $addr")
                    return addr
                }
            }
        } catch (e: Exception) {
            AppLogger.d(TAG, "NetworkInterface IP lookup failed: ${e.message}")
        }

        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val ipInt = wm?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                val formatted = String.format(
                    "%d.%d.%d.%d",
                    ipInt and 0xff,
                    ipInt shr 8 and 0xff,
                    ipInt shr 16 and 0xff,
                    ipInt shr 24 and 0xff
                )
                AppLogger.d(TAG, "Resolved Wi-Fi IP via WifiManager: $formatted")
                formatted
            } else {
                "127.0.0.1"
            }
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }
}
