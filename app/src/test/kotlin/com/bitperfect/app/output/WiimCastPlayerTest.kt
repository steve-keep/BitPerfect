package com.bitperfect.app.output

import androidx.media3.common.DeviceInfo
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.output.WiimCastPlayer.Companion.toMediaItem
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.TrackInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WiimCastPlayerTest {

    @Test
    fun `exposes PLAYBACK_TYPE_REMOTE device info, playlist items, volume, shuffle, and repeat`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val transport = object : WiimOutputController.RemoteHttpTransport {
                val calls = mutableListOf<String>()
                override fun get(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<Int, String?> {
                    calls.add(url)
                    return 200 to "{}"
                }
                override fun postSoap(url: String, soapAction: String, envelope: String) = 200 to "<ok/>"
            }

            val device = OutputDevice.Upnp(
                udn = "wiim-cast-1",
                friendlyName = "Studio WiiM",
                ipAddress = "192.168.1.77",
                supportsLinkPlay = true
            )
            val controller = WiimOutputController(context, device, transport = transport)
            val track1 = TrackInfo(11L, "Track 1", "Artist", "Album", 120_000L, 1, null, null, 5L)
            val track2 = TrackInfo(12L, "Track 2", "Artist", "Album", 140_000L, 2, null, null, 5L)
            val castPlayer = WiimCastPlayer(controller, listOf(track1.toMediaItem(), track2.toMediaItem()))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            assertEquals(DeviceInfo.PLAYBACK_TYPE_REMOTE, castPlayer.deviceInfo.playbackType)
            assertEquals(2, castPlayer.mediaItemCount)
            assertEquals("Track 1", castPlayer.getMediaItemAt(0).mediaMetadata.title.toString())

            // Hardware / remote volume adjustments
            castPlayer.setDeviceVolume(60, 0)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(60, controller.volume.value)
            castPlayer.increaseDeviceVolume(0)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(65, controller.volume.value)
            castPlayer.decreaseDeviceVolume(0)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(60, controller.volume.value)

            // Shuffle & Repeat controls
            castPlayer.shuffleModeEnabled = true
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue(controller.shuffleModeEnabled.value)
            castPlayer.repeatMode = Player.REPEAT_MODE_ALL
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(Player.REPEAT_MODE_ALL, controller.repeatMode.value)

            // Play/Pause
            castPlayer.playWhenReady = false
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse(controller.isPlaying.value)
            castPlayer.playWhenReady = true
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue(controller.isPlaying.value)

            castPlayer.release()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
