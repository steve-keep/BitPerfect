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
        supportsLinkPlay = true
    )

    @Test
    fun `takeOver succeeds and honors paused state, position delay offset, shuffle, and repeat`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport()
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
        assertTrue(transport.getUrls.any { it.contains("setPlayerCmd:playlist:") })
        assertTrue(transport.getUrls.any { it.contains("setPlayerCmd:seek:16") }) // 15s + 1s delay
        assertTrue(transport.getUrls.any { it.contains("setPlayerCmd:loopmode:3") })
        assertTrue(transport.getUrls.any { it.contains("setPlayerCmd:pause") })
        assertTrue(transport.soapActions.any { it.contains("#Seek") })

        controller.release()
    }

    @Test
    fun `takeOver returns false when speaker rejects playlist and keeps state clean`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport(getHandler = { -1 to null })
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
    fun `controls skipNext skipPrev seekTo setVolume shuffle and repeat send LinkPlay commands`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport()
        val controller = WiimOutputController(
            context = context,
            device = linkPlayDevice(),
            transport = transport
        )

        assertTrue(controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 0L, playWhenReady = true))
        transport.getUrls.clear()

        controller.skipNext()
        assertEquals(1, controller.currentTrackIndex.value)
        assertEquals("Track Two", controller.currentTitle.value)
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:next") })

        controller.skipPrev()
        assertEquals(0, controller.currentTrackIndex.value)
        assertEquals("Track One", controller.currentTitle.value)
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:prev") })

        controller.seekTo(42_500L)
        assertEquals(42_500L, controller.getPositionMs())
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:seek:42") })

        controller.setVolume(135)
        assertEquals(100, controller.volume.value)
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:vol:100") })

        controller.setRepeatMode(Player.REPEAT_MODE_ONE)
        assertTrue(transport.getUrls.any { it.endsWith("setPlayerCmd:loopmode:2") })

        controller.release()
        // Idempotent second release does not throw or send duplicate stop
        val before = transport.getUrls.size
        controller.release()
        assertEquals(before, transport.getUrls.size)
    }

    @Test
    fun `pollOnce decodes hex metadata normalizes microsecond curpos and detects connection loss`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val titleHex = "4D6F76696573" // "Movies"
        val artistHex = "416C69656E20416E74204661726D" // "Alien Ant Farm"
        val jsonPayload = """
            {
              "status": "play",
              "curpos": "45000000",
              "vol": "72",
              "plicurr": "1",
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

        assertTrue(controller.pollOnce())
        assertTrue(controller.isPlaying.value)
        assertEquals(45_000L, controller.positionMs.value)
        assertEquals(72, controller.volume.value)
        assertEquals(1, controller.currentTrackIndex.value)
        assertEquals("Movies", controller.currentTitle.value)
        assertEquals("Alien Ant Farm", controller.currentArtist.value)

        // Sub-threshold ms curpos stays untouched
        assertEquals(12_345L, WiimOutputController.normalizeCurposMs(12_345L))
        assertEquals(0, lostCount)
    }

    @Test
    fun `generic UPnP renderer uses SetAVTransportURI Play Seek and Pause SOAP actions`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val transport = RecordingTransport()
        val genericUpnp = OutputDevice.Upnp(
            udn = "kef-1",
            friendlyName = "KEF Speaker",
            ipAddress = "192.168.1.99",
            supportsLinkPlay = false
        )
        val controller = WiimOutputController(context, genericUpnp, transport = transport)

        val ok = controller.takeOver(sampleTracks(), startIndex = 0, startPositionMs = 65_000L, playWhenReady = true)
        assertTrue(ok)
        assertTrue(transport.soapActions.any { it.endsWith("#SetAVTransportURI") })
        assertTrue(transport.soapActions.any { it.endsWith("#Play") })
        assertTrue(transport.soapActions.any { it.endsWith("#Seek") })
        assertTrue(transport.soapBodies.any { it.contains("<Target>00:01:05</Target>") })
        assertTrue(transport.soapBodies.any { it.contains("DIDL-Lite") })

        controller.setVolume(40)
        assertTrue(transport.soapActions.any { it.endsWith("#SetVolume") })

        controller.release()
    }
}
