package com.bitperfect.app.output

import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.TrackInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WiimOutputControllerTest {

    private class RecordingTransport(
        var getHandler: (String) -> Pair<Int, String?> = { 200 to "{}" },
        var postSoapHandler: (String, String, String) -> Pair<Int, String?> = { _, _, _ -> 200 to "<ok/>" }
    ) : WiimOutputController.RemoteHttpTransport {
        val getUrls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val soapActions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val soapBodies = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun get(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<Int, String?> {
            getUrls.add(url)
            return getHandler(url)
        }

        override fun postSoap(url: String, soapAction: String, envelope: String): Pair<Int, String?> {
            soapActions.add(soapAction)
            soapBodies.add(envelope)
            return postSoapHandler(url, soapAction, envelope)
        }
    }

    private fun sampleTracks() = listOf(
        TrackInfo(1L, "Track One", "Artist A", "Album X", 180_000L, 1, null, null, 10L),
        TrackInfo(2L, "Track Two", "Artist A", "Album X", 200_000L, 2, null, null, 10L)
    )

    private fun linkPlayDevice() = OutputDevice.Upnp(
        udn = "wiim-1",
        friendlyName = "WiiM Pro",
        ipAddress = "192.168.1.50",
        baseUrl = "https://192.168.1.50:443",
        avTransportControlUrl = "http://192.168.1.50:49152/upnp/control/rendertransport1",
        renderingControlUrl = "http://192.168.1.50:49152/upnp/control/rendercontrol1",
        supportsLinkPlay = true
    )

    @Test
    fun `takeOver on WiiM uses UPnP SetAVTransportURI with DIDL res metadata and honors paused state and delay offset`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var remoteStatusJson = """{"status":"load","curpos":"0","vol":"18"}"""
        val transport = RecordingTransport(
            getHandler = { url ->
                if (url.contains("getPlayerStatusEx")) 200 to remoteStatusJson else 200 to "OK"
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            audioDelayMsProvider = { 1000 }, // +1s offset
            transport = transport
        )

        val ok = controller.takeOver(
            tracks = sampleTracks(),
            startIndex = 1,
            startPositionMs = 15_000L,
            playWhenReady = false,
            shuffleModeEnabled = true,
            repeatMode = Player.REPEAT_MODE_ALL
        )

        assertTrue(ok)
        assertFalse(controller.isPlaying.value)
        assertEquals(1, controller.currentTrackIndex.value)
        assertEquals(16_000L, controller.positionMs.value)
        assertTrue(transport.soapActions.any { it.endsWith("#SetAVTransportURI") })
        assertTrue(transport.soapActions.any { it.endsWith("#SetNextAVTransportURI") })
        assertTrue(transport.soapActions.any { it.endsWith("#Pause") })
        assertFalse(transport.soapActions.any { it.endsWith("#Seek") })
        assertTrue(transport.soapBodies.any { it.contains("protocolInfo=&quot;http-get:*:audio/flac:*&quot;") })
        assertTrue(transport.soapBodies.any { it.contains("/track/2.flac") })
        assertTrue(transport.getUrls.any { it.contains("setPlayerCmd:loopmode:4") })
        assertFalse(transport.getUrls.any { it.contains("playlist.m3u8") })

        // Poll returning status=load curpos=0 while paused must not clobber handover timestamp
        assertTrue(controller.pollOnce())
        assertEquals(16_000L, controller.positionMs.value)

        // Resuming playback triggers the deferred seek to 16s once speaker reaches play state
        remoteStatusJson = """{"status":"play","curpos":"16000","vol":"18"}"""
        controller.play()
        controller.awaitPendingSeekForTest()
        assertTrue(transport.soapActions.any { it.endsWith("#Seek") })
        assertTrue(transport.soapBodies.any { it.contains("<Target>00:00:16</Target>") }) // 15s + 1s delay

        controller.release()
    }

    @Test
    fun `takeOver falls back to LinkPlay direct track url when UPnP SOAP fails`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport(
            getHandler = { 200 to "OK" },
            postSoapHandler = { _, _, _ -> -1 to null }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        )

        val ok = controller.takeOver(
            tracks = sampleTracks(),
            startIndex = 0,
            startPositionMs = 0L,
            playWhenReady = true
        )

        assertTrue(ok)
        assertTrue(transport.getUrls.any { it.contains("setPlayerCmd:play:") && it.contains("track%2F1.flac") })
        assertFalse(transport.getUrls.any { it.contains("playlist.m3u8") })
        controller.release()
    }

    @Test
    fun `takeOver returns false when both UPnP and LinkPlay fail or return Failed body`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport(
            getHandler = { 200 to "Failed" },
            postSoapHandler = { _, _, _ -> 500 to "SOAP Fault" }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        )

        val ok = controller.takeOver(
            tracks = sampleTracks(),
            startIndex = 0,
            startPositionMs = 0L,
            playWhenReady = true
        )

        assertFalse(ok)
        controller.release()
    }

    @Test
    fun `isLinkPlayResponseError rejects Failed unknown command and error payloads`() {
        assertTrue(WiimOutputController.isLinkPlayResponseError(null))
        assertTrue(WiimOutputController.isLinkPlayResponseError("   "))
        assertTrue(WiimOutputController.isLinkPlayResponseError("Failed"))
        assertTrue(WiimOutputController.isLinkPlayResponseError("unknown command"))
        assertTrue(WiimOutputController.isLinkPlayResponseError("Error: unsupported"))
        assertTrue(WiimOutputController.isLinkPlayResponseError("""{"status":"fail"}"""))
        assertFalse(WiimOutputController.isLinkPlayResponseError("OK"))
        assertFalse(WiimOutputController.isLinkPlayResponseError("""{"status":"play","vol":"18"}"""))
    }

    @Test
    fun `controls skipNext skipPrev seekTo setVolume shuffle and repeat work reliably`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport(getHandler = { 200 to "OK" })
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        )

        assertTrue(controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 0L, playWhenReady = true))
        transport.getUrls.clear()
        transport.soapActions.clear()
        transport.soapBodies.clear()

        controller.skipNext()
        assertEquals(1, controller.currentTrackIndex.value)
        assertEquals("Track Two", controller.currentTitle.value)
        assertTrue(transport.soapBodies.any { it.contains("/track/2.flac") })

        controller.skipPrev()
        assertEquals(0, controller.currentTrackIndex.value)
        assertEquals("Track One", controller.currentTitle.value)
        assertTrue(transport.soapBodies.any { it.contains("/track/1.flac") })

        controller.seekTo(42_500L)
        assertEquals(42_500L, controller.getPositionMs())
        assertTrue(transport.soapBodies.any { it.contains("<Target>00:00:42</Target>") })

        controller.setVolume(135)
        assertEquals(100, controller.volume.value)
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:vol:100") })

        controller.setRepeatMode(Player.REPEAT_MODE_ONE)
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:loopmode:4") })
        assertTrue(transport.soapBodies.any { it.contains("<NextURI>") && it.contains("/track/1.flac</NextURI>") })

        controller.release()
        // Idempotent second release does not throw or send duplicate stop
        val beforeSoap = transport.soapActions.size
        val beforeGet = transport.getUrls.size
        controller.release()
        assertEquals(beforeSoap, transport.soapActions.size)
        assertEquals(beforeGet, transport.getUrls.size)
    }

    @Test
    fun `pollOnce decodes hex metadata normalizes microsecond curpos and preserves queue index when WiiM reports plicurr 0`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val titleHex = "4D6F76696573" // "Movies"
        val artistHex = "416C69656E20416E74204661726D" // "Alien Ant Farm"
        val jsonPayload = """
            {
              "status": "play",
              "curpos": "45000000",
              "vol": "72",
              "plicurr": "0",
              "Title": "$titleHex",
              "Artist": "$artistHex"
            }
        """.trimIndent()

        var lostCount = 0
        val transport = RecordingTransport(getHandler = { 200 to jsonPayload })
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            onConnectionLost = { lostCount++ },
            transport = transport
        )

        // Start playback at track index 1 in single-URI mode
        assertTrue(controller.takeOver(sampleTracks(), startIndex = 1, startPositionMs = 0L, playWhenReady = true))
        assertTrue(controller.pollOnce())
        assertTrue(controller.isPlaying.value)
        assertEquals(45_000L, controller.positionMs.value)
        assertEquals(72, controller.volume.value)
        // plicurr="0" in single-URI mode must NOT clobber track index 1
        assertEquals(1, controller.currentTrackIndex.value)
        assertEquals("Movies", controller.currentTitle.value)
        assertEquals("Alien Ant Farm", controller.currentArtist.value)

        // Sub-threshold ms curpos stays untouched
        assertEquals(12_345L, WiimOutputController.normalizeCurposMs(12_345L))
        assertEquals(0, lostCount)
        controller.release()
    }

    @Test
    fun `generic UPnP renderer uses SetAVTransportURI Play Seek and Pause SOAP actions`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport(
            postSoapHandler = { _, action, _ ->
                when {
                    action.endsWith("#GetTransportInfo") ->
                        200 to "<CurrentTransportState>PLAYING</CurrentTransportState>"
                    action.endsWith("#GetPositionInfo") ->
                        200 to "<RelTime>00:01:05</RelTime>"
                    else -> 200 to "<ok/>"
                }
            }
        )
        val genericUpnp = OutputDevice.Upnp(
            udn = "kef-1",
            friendlyName = "KEF Speaker",
            ipAddress = "192.168.1.99",
            supportsLinkPlay = false
        )
        val controller = WiimOutputController(context, genericUpnp, transport = transport)

        val ok = controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 65_000L, playWhenReady = true)
        assertTrue(ok)
        controller.awaitPendingSeekForTest()
        assertTrue(transport.soapActions.any { it.endsWith("#SetAVTransportURI") })
        assertTrue(transport.soapActions.any { it.endsWith("#Play") })
        assertTrue(transport.soapActions.any { it.endsWith("#Seek") })
        assertTrue(transport.soapBodies.any { it.contains("<Target>00:01:05</Target>") })
        assertTrue(transport.soapBodies.any { it.contains("DIDL-Lite") })
        assertTrue(transport.soapBodies.any { it.contains("protocolInfo=&quot;http-get:*:audio/flac:*&quot;") })

        controller.setVolume(40)
        assertTrue(transport.soapActions.any { it.endsWith("#SetVolume") })

        controller.release()
    }

    @Test
    fun `deferred handover seek waits for speaker play state instead of seeking during load`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val statusPollCount = java.util.concurrent.atomic.AtomicInteger(0)
        val seekSent = java.util.concurrent.atomic.AtomicBoolean(false)
        val seekCount = java.util.concurrent.atomic.AtomicInteger(0)

        val transport = RecordingTransport(
            getHandler = { url ->
                if (url.contains("getPlayerStatusEx")) {
                    val count = statusPollCount.incrementAndGet()
                    when {
                        count <= 2 -> 200 to """{"status":"load","curpos":"0","vol":"18"}"""
                        !seekSent.get() -> 200 to """{"status":"play","curpos":"-557","vol":"18"}"""
                        else -> 200 to """{"status":"play","curpos":"141000","vol":"18"}"""
                    }
                } else {
                    200 to "OK"
                }
            },
            postSoapHandler = { _, action, _ ->
                if (action.endsWith("#Seek")) {
                    seekSent.set(true)
                    seekCount.incrementAndGet()
                }
                200 to "<ok/>"
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        )

        val ok = controller.takeOver(
            tracks = sampleTracks(),
            startIndex = 0,
            startPositionMs = 141_231L,
            playWhenReady = true
        )
        assertTrue(ok)
        assertEquals(141_231L, controller.positionMs.value)

        controller.awaitPendingSeekForTest()

        assertTrue(statusPollCount.get() >= 3)
        assertEquals(1, seekCount.get())
        assertTrue(transport.soapBodies.any { it.contains("<Target>00:02:21</Target>") })

        controller.release()
    }

    @Test
    fun `deferred handover seek retries once when speaker stays at zero after initial seek`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val seekCount = java.util.concurrent.atomic.AtomicInteger(0)
        val transport = RecordingTransport(
            getHandler = { url ->
                if (url.contains("getPlayerStatusEx")) {
                    200 to """{"status":"play","curpos":"0","vol":"18"}"""
                } else {
                    200 to "OK"
                }
            },
            postSoapHandler = { _, action, _ ->
                if (action.endsWith("#Seek")) {
                    seekCount.incrementAndGet()
                }
                200 to "<ok/>"
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        )

        assertTrue(controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 141_231L, playWhenReady = true))
        controller.awaitPendingSeekForTest()

        assertEquals(2, seekCount.get())
        controller.release()
    }

    @Test
    fun `pollOnce ignores stale curpos 0 during seek guard window`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var polledJson = """{"status":"play","curpos":"0","vol":"18"}"""
        val transport = RecordingTransport(
            getHandler = { url ->
                if (url.contains("getPlayerStatusEx")) 200 to polledJson else 200 to "OK"
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        )

        assertTrue(controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 0L, playWhenReady = true))
        controller.seekTo(42_500L)
        assertEquals(42_500L, controller.positionMs.value)

        // Stale curpos=0 immediately after seek must be ignored while guard is active
        assertTrue(controller.pollOnce())
        assertEquals(42_500L, controller.positionMs.value)

        // Position near seek target clears guard and updates smoothly
        polledJson = """{"status":"play","curpos":"43000","vol":"18"}"""
        assertTrue(controller.pollOnce())
        assertEquals(43_000L, controller.positionMs.value)

        controller.release()
    }

    @Test
    fun `toLinkPlayLoopMode maps Android repeat and shuffle modes to WiiM LinkPlay loopmode values`() {
        assertEquals(4, WiimOutputController.toLinkPlayLoopMode(shuffleEnabled = false, repeatMode = Player.REPEAT_MODE_OFF))
        assertEquals(0, WiimOutputController.toLinkPlayLoopMode(shuffleEnabled = false, repeatMode = Player.REPEAT_MODE_ALL))
        assertEquals(1, WiimOutputController.toLinkPlayLoopMode(shuffleEnabled = false, repeatMode = Player.REPEAT_MODE_ONE))
        assertEquals(3, WiimOutputController.toLinkPlayLoopMode(shuffleEnabled = true, repeatMode = Player.REPEAT_MODE_OFF))
        assertEquals(2, WiimOutputController.toLinkPlayLoopMode(shuffleEnabled = true, repeatMode = Player.REPEAT_MODE_ALL))
        assertEquals(1, WiimOutputController.toLinkPlayLoopMode(shuffleEnabled = true, repeatMode = Player.REPEAT_MODE_ONE))
    }

    @Test
    fun `pollOnce resets speaker loopmode to normal 4 when WiiM reports loop 0 or 1 in single-URI mode`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport(
            getHandler = { url ->
                if (url.contains("getPlayerStatusEx")) {
                    200 to """{"status":"play","curpos":"5000","vol":"40","loop":"0"}"""
                } else {
                    200 to "OK"
                }
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        ).apply {
            enableAutoPollingForTest = false
        }

        assertTrue(controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 0L, playWhenReady = true))
        transport.getUrls.clear()

        assertTrue(controller.pollOnce())
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:loopmode:4") })

        // Repeated poll within same track only corrects loopmode once
        transport.getUrls.clear()
        assertTrue(controller.pollOnce())
        assertFalse(transport.getUrls.any { it.contains("setPlayerCmd:loopmode:") })

        controller.release()
    }

    @Test
    fun `pollOnce detects gapless SetNextAVTransportURI transition via GetPositionInfo and pre-queues track 3 then clears on last track`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tracks = listOf(
            TrackInfo(1L, "Track One", "Artist A", "Album X", 180_000L, 1, null, null, 10L),
            TrackInfo(2L, "Track Two", "Artist A", "Album X", 200_000L, 2, null, null, 10L),
            TrackInfo(3L, "Track Three", "Artist A", "Album X", 210_000L, 3, null, null, 10L)
        )
        var nowMs = 10_000L
        var statusJson = """{"status":"play","curpos":"175000","vol":"50"}"""
        var currentRemoteTrackId = 1L

        val transport = RecordingTransport(
            getHandler = { url ->
                if (url.contains("getPlayerStatusEx")) 200 to statusJson else 200 to "OK"
            },
            postSoapHandler = { _, action, _ ->
                if (action.endsWith("#GetPositionInfo")) {
                    200 to "<TrackURI>http://127.0.0.1:8080/track/${currentRemoteTrackId}.flac</TrackURI><RelTime>00:00:02</RelTime>"
                } else {
                    200 to "<ok/>"
                }
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        ).apply {
            enableAutoPollingForTest = false
            clockMs = { nowMs }
        }

        assertTrue(controller.takeOver(tracks, startIndex = 0, startPositionMs = 0L, playWhenReady = true))
        transport.soapBodies.clear()
        transport.soapActions.clear()

        // First poll near end of Track 1 records position 175s (Track 1 still active)
        nowMs += 5_000L
        assertTrue(controller.pollOnce())
        assertEquals(0, controller.currentTrackIndex.value)

        // WiiM transitions gaplessly to Track 2 via SetNextAVTransportURI; curpos resets to 2s
        nowMs += 5_000L
        statusJson = """{"status":"play","curpos":"2000","vol":"50"}"""
        currentRemoteTrackId = 2L
        assertTrue(controller.pollOnce())

        assertEquals(1, controller.currentTrackIndex.value)
        assertEquals("Track Two", controller.currentTitle.value)
        assertTrue(transport.soapBodies.any { it.contains("<NextURI>") && it.contains("/track/3.flac</NextURI>") })

        // Advance through Track 2 -> Track 3; final track clears SetNextAVTransportURI
        transport.soapBodies.clear()
        nowMs += 10_000L
        statusJson = """{"status":"play","curpos":"195000","vol":"50"}"""
        assertTrue(controller.pollOnce())

        nowMs += 5_000L
        statusJson = """{"status":"play","curpos":"1500","vol":"50"}"""
        currentRemoteTrackId = 3L
        assertTrue(controller.pollOnce())

        assertEquals(2, controller.currentTrackIndex.value)
        assertEquals("Track Three", controller.currentTitle.value)
        assertTrue(transport.soapBodies.any { it.contains("<NextURI></NextURI>") })

        controller.release()
    }

    @Test
    fun `pollOnce detects unexpected single-track loop wraparound at track end and forces queue advance`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tracks = listOf(
            TrackInfo(1L, "Track One", "Artist A", "Album X", 30_000L, 1, null, null, 10L),
            TrackInfo(2L, "Track Two", "Artist A", "Album X", 40_000L, 2, null, null, 10L)
        )
        var nowMs = 10_000L
        var statusJson = """{"status":"play","curpos":"27000","vol":"50"}"""

        val transport = RecordingTransport(
            getHandler = { url ->
                if (url.contains("getPlayerStatusEx")) 200 to statusJson else 200 to "OK"
            },
            postSoapHandler = { _, action, _ ->
                if (action.endsWith("#GetPositionInfo")) {
                    // Speaker looped the same track URI back to 0:01 instead of advancing
                    200 to "<TrackURI>http://127.0.0.1:8080/track/1.flac</TrackURI><RelTime>00:00:01</RelTime>"
                } else {
                    200 to "<ok/>"
                }
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        ).apply {
            enableAutoPollingForTest = false
            clockMs = { nowMs }
        }

        assertTrue(controller.takeOver(tracks, startIndex = 0, startPositionMs = 0L, playWhenReady = true))
        nowMs += 10_000L
        assertTrue(controller.pollOnce()) // observes curpos=27s on Track 1

        transport.soapBodies.clear()
        nowMs += 5_000L
        statusJson = """{"status":"play","curpos":"1000","vol":"50"}"""
        assertTrue(controller.pollOnce())

        assertEquals(1, controller.currentTrackIndex.value)
        assertEquals("Track Two", controller.currentTitle.value)
        assertTrue(transport.soapBodies.any { it.contains("<CurrentURI>") && it.contains("/track/2.flac</CurrentURI>") })

        controller.release()
    }

    @Test
    fun `playback WakeLock and WifiLock are acquired while playing and released on pause and release`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val remoteStatus = java.util.concurrent.atomic.AtomicReference("play")
        val transport = RecordingTransport(
            getHandler = { 200 to """{"status":"${remoteStatus.get()}","curpos":"1000","vol":"50"}""" },
            postSoapHandler = { _, action, _ ->
                when {
                    action.endsWith("#Pause") -> remoteStatus.set("pause")
                    action.endsWith("#Play") -> remoteStatus.set("play")
                }
                200 to "<ok/>"
            }
        )
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        ).apply {
            enableAutoPollingForTest = false
        }

        assertTrue(controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 0L, playWhenReady = true))
        assertTrue(controller.isWakeLockHeldForTest())
        assertTrue(controller.isWifiLockHeldForTest())

        controller.pause()
        assertFalse(controller.isWakeLockHeldForTest())
        assertFalse(controller.isWifiLockHeldForTest())

        controller.play()
        assertTrue(controller.isWakeLockHeldForTest())
        assertTrue(controller.isWifiLockHeldForTest())

        controller.release()
        assertFalse(controller.isWakeLockHeldForTest())
        assertFalse(controller.isWifiLockHeldForTest())
    }
}
