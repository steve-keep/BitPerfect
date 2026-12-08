package com.bitperfect.app.output

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.output.UsbDacState
import com.bitperfect.core.utils.AppLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PlaybackDiagnosticsTest {

    @Before
    fun setUp() {
        AppLogger.clearLogs()
    }

    @Test
    fun `buildReport includes speaker details queue state and runtime logs`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppLogger.i("WiimOutputController", "AVTransport playback armed")
        val speaker = OutputDevice.Upnp(
            udn = "wiim-123",
            friendlyName = "Living Room",
            ipAddress = "192.168.1.77",
            baseUrl = "https://192.168.1.77:443",
            avTransportControlUrl = "http://192.168.1.77:49152/upnp/control/rendertransport1",
            modelName = "AmlogicA113",
            supportsLinkPlay = true
        )
        val track = TrackInfo(42L, "Courage", "Alien Ant Farm", "ANThology", 210_000L, 1, "/music/01.flac", "/music/01.flac", 9L)

        val report = PlaybackDiagnostics.buildReport(
            context = context,
            activeDevice = speaker,
            availableDevices = listOf(OutputDevice.ThisPhone, speaker),
            usbDacState = UsbDacState.Absent,
            isDiscoveringWifi = true,
            isWiredHeadsetConnected = false,
            isPlaying = true,
            positionMs = 12_345L,
            volumePercent = 18,
            currentQueueIndex = 0,
            queueTracks = listOf(track)
        )

        assertTrue(report.contains("Living Room"))
        assertTrue(report.contains("192.168.1.77"))
        assertTrue(report.contains("rendertransport1"))
        assertTrue(report.contains("Volume: 18%"))
        assertTrue(report.contains("Courage"))
        assertTrue(report.contains("AVTransport playback armed"))
    }

    @Test
    fun `createShareIntent writes cache file and attaches FileProvider URI`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val report = "Sample playback diagnostic output\nLine 2"
        val intent = PlaybackDiagnostics.createShareIntent(context, report)

        val logFile = File(context.cacheDir, PlaybackDiagnostics.LOG_FILENAME)
        assertTrue(logFile.exists())
        assertEquals(report, logFile.readText(Charsets.UTF_8))

        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals("BitPerfect Playback Diagnostic Log", intent.getStringExtra(Intent.EXTRA_SUBJECT))
        @Suppress("DEPRECATION")
        val uri = intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
        assertNotNull(uri)
        assertTrue(uri.toString().contains(PlaybackDiagnostics.LOG_FILENAME))
        assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
    }
}
