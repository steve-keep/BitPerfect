package com.bitperfect.app.output

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.BitPerfectApplication
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.core.output.TrackInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verify
import org.mockito.MockitoAnnotations
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.mockito.Mockito.mock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BitPerfectApplication::class)
class OutputRepositoryTest {

    @Mock
    private lateinit var mockPlayerRepository: PlayerRepository

    @Before
    fun setup() {
        MockitoAnnotations.openMocks(this)
        // Mock required flow from PlayerRepository
        `when`(mockPlayerRepository.isPlaying).thenReturn(MutableStateFlow(false))
    }

    private fun createOutputRepository(scope: CoroutineScope): OutputRepository {
        val context = ApplicationProvider.getApplicationContext<BitPerfectApplication>()
        return OutputRepository(
            context = context,
            playerRepository = mockPlayerRepository,
            scope = scope
        )
    }

    @Test
    fun `takeOverAndPlay delegates to playerRepository playTrack`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val tracks = listOf<TrackInfo>()
        val startIndex = 0

        outputRepository.takeOverAndPlay(tracks, startIndex)

        verify(mockPlayerRepository).playTrack(tracks, startIndex)
    }

    @Test
    fun `play delegates to playerRepository play`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        outputRepository.play()

        verify(mockPlayerRepository).play()
    }

    @Test
    fun `pause delegates to playerRepository pause`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        outputRepository.pause()

        verify(mockPlayerRepository).pause()
    }

    @Test
    fun `togglePlayPause delegates to playerRepository togglePlayPause`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        outputRepository.togglePlayPause()

        verify(mockPlayerRepository).togglePlayPause()
    }

    @Test
    fun `seekTo delegates to playerRepository seekTo`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val position = 1000L
        outputRepository.seekTo(position)

        verify(mockPlayerRepository).seekTo(position)
    }

    @Test
    fun `getPositionMs delegates to playerRepository positionMs`() = runTest {
        val expectedPosition = 1234L
        val mockStateFlow = MutableStateFlow(expectedPosition)
        `when`(mockPlayerRepository.positionMs).thenReturn(mockStateFlow)

        val outputRepository = createOutputRepository(backgroundScope)
        val position = outputRepository.getPositionMs()

        assertEquals(expectedPosition, position)
    }

    @Test
    fun `skipNext delegates to playerRepository skipNext`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        outputRepository.skipNext()

        verify(mockPlayerRepository).skipNext()
    }

    @Test
    fun `skipPrev delegates to playerRepository skipPrev`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        outputRepository.skipPrev()

        verify(mockPlayerRepository).skipPrev()
    }

    @Test
    fun `appendToQueue delegates to playerRepository addToQueue`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val track = mock(TrackInfo::class.java)

        outputRepository.appendToQueue(track)

        verify(mockPlayerRepository).addToQueue(track)
    }

    @Test
    fun `appendAlbumToQueue delegates to playerRepository addAlbumToQueue`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val tracks = listOf<TrackInfo>()

        outputRepository.appendAlbumToQueue(tracks)

        verify(mockPlayerRepository).addAlbumToQueue(tracks)
    }

    @Test
    fun `insertNextInQueue delegates to playerRepository playNext`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val track = mock(TrackInfo::class.java)

        outputRepository.insertNextInQueue(track)

        verify(mockPlayerRepository).playNext(track)
    }

    @Test
    fun `insertAlbumNextInQueue delegates to playerRepository playAlbumNext`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val tracks = listOf<TrackInfo>()

        outputRepository.insertAlbumNextInQueue(tracks)

        verify(mockPlayerRepository).playAlbumNext(tracks)
    }

    @Test
    fun `reorderQueue delegates to playerRepository moveMediaItem`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val fromIndex = 1
        val toIndex = 2

        outputRepository.reorderQueue(fromIndex, toIndex)

        verify(mockPlayerRepository).moveMediaItem(fromIndex, toIndex)
    }

    @Test
    fun `removeFromQueue delegates to playerRepository removeMediaItem`() = runTest {
        val outputRepository = createOutputRepository(backgroundScope)
        val index = 1

        outputRepository.removeFromQueue(index)

        verify(mockPlayerRepository).removeMediaItem(index)
    }

    @Test
    fun `switchTo updates activeDevice cleanly`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val outputRepository = createOutputRepository(backgroundScope)
            val bluetoothDevice = com.bitperfect.core.output.OutputDevice.Bluetooth(
                address = "00:11:22:33:44:55",
                name = "Studio Headphones",
                batteryPercent = null
            )

            outputRepository.switchTo(bluetoothDevice, emptyList(), 0)
            assertEquals(bluetoothDevice, outputRepository.activeDevice.value)

            outputRepository.switchTo(com.bitperfect.core.output.OutputDevice.ThisPhone, emptyList(), 0)
            assertEquals(com.bitperfect.core.output.OutputDevice.ThisPhone, outputRepository.activeDevice.value)
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `transactional Wi-Fi switch failure keeps previous device active and emits error`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val context = ApplicationProvider.getApplicationContext<BitPerfectApplication>()
            val wifiSpeaker = com.bitperfect.core.output.OutputDevice.Upnp(
                udn = "wiim-fail",
                friendlyName = "Kitchen WiiM",
                ipAddress = "192.168.1.90"
            )
            val failingController = mock(WiimOutputController::class.java)
            `when`(
                failingController.takeOver(
                    tracks = org.mockito.ArgumentMatchers.anyList(),
                    startIndex = org.mockito.ArgumentMatchers.anyInt(),
                    startPositionMs = org.mockito.ArgumentMatchers.anyLong(),
                    playWhenReady = org.mockito.ArgumentMatchers.anyBoolean(),
                    shuffleModeEnabled = org.mockito.ArgumentMatchers.anyBoolean(),
                    repeatMode = org.mockito.ArgumentMatchers.anyInt()
                )
            ).thenReturn(false)

            val repo = OutputRepository(
                context = context,
                playerRepository = mockPlayerRepository,
                scope = backgroundScope,
                wiimControllerFactory = { _, _, _ -> failingController }
            )

            val track = TrackInfo(1L, "Song", "Artist", "Album", 100_000L, 1, null, null, -1L)
            val result = repo.switchToAndAwait(wifiSpeaker, listOf(track), 0)

            org.junit.Assert.assertFalse(result)
            assertEquals(com.bitperfect.core.output.OutputDevice.ThisPhone, repo.activeDevice.value)
            assertEquals("Couldn't connect to Kitchen WiiM", repo.sheetErrorMessage.value)
            repo.release()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `successful Wi-Fi switch delegates controls and external disconnect reverts to ThisPhone paused`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val context = ApplicationProvider.getApplicationContext<BitPerfectApplication>()
            val prefsRepo = com.bitperfect.core.output.SpeakerPreferencesRepository(context)
            prefsRepo.resetDevicePreferences("wiim-ok")

            val wifiSpeaker = com.bitperfect.core.output.OutputDevice.Upnp(
                udn = "wiim-ok",
                friendlyName = "Living Room WiiM",
                ipAddress = "192.168.1.55"
            )
            val transport = object : WiimOutputController.RemoteHttpTransport {
                override fun get(url: String, connectTimeoutMs: Int, readTimeoutMs: Int) = 200 to "{}"
                override fun postSoap(url: String, soapAction: String, envelope: String) = 200 to "<ok/>"
            }

            lateinit var capturedLostCallback: () -> Unit
            val repo = OutputRepository(
                context = context,
                playerRepository = mockPlayerRepository,
                scope = backgroundScope,
                speakerPreferencesRepository = prefsRepo,
                wiimControllerFactory = { dev, delayProvider, onLost ->
                    capturedLostCallback = onLost
                    WiimOutputController(context, dev, delayProvider, onLost, transport)
                }
            )

            val track = TrackInfo(10L, "Movies", "Alien Ant Farm", "ANThology", 195_000L, 2, null, null, -1L)
            `when`(mockPlayerRepository.captureSnapshot(listOf(track), 0)).thenReturn(
                com.bitperfect.core.output.PlaybackSnapshot(
                    tracks = listOf(track),
                    currentIndex = 0,
                    positionMs = 24_000L,
                    isPlaying = true,
                    shuffleModeEnabled = true,
                    repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
                )
            )

            val switched = repo.switchToAndAwait(wifiSpeaker, listOf(track), 0)
            org.junit.Assert.assertTrue(switched)
            assertEquals(wifiSpeaker, repo.activeDevice.value)
            org.junit.Assert.assertTrue(repo.routingState.value.castPlayer != null)

            // Remote volume adjustment updates unified volume
            repo.setVolume(77)
            assertEquals(77, repo.volume.value)

            // Simulate Wi-Fi drop mid-song -> pauses and reverts to ThisPhone
            capturedLostCallback()
            testScheduler.advanceUntilIdle()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(com.bitperfect.core.output.OutputDevice.ThisPhone, repo.activeDevice.value)
            org.junit.Assert.assertTrue(repo.routingState.value.pauseOnSwitch)
            org.junit.Assert.assertNull(repo.routingState.value.castPlayer)
            assertEquals("Living Room WiiM disconnected. Playback paused.", repo.sheetErrorMessage.value)

            repo.release()
            testScheduler.advanceUntilIdle()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `USB DAC routing toggles useUsbAudioSink and speaker preferences apply custom names and delay`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val context = ApplicationProvider.getApplicationContext<BitPerfectApplication>()
            val prefsRepo = com.bitperfect.core.output.SpeakerPreferencesRepository(context)
            prefsRepo.resetDevicePreferences("usb_dac_7")

            val repo = OutputRepository(
                context = context,
                playerRepository = mockPlayerRepository,
                scope = backgroundScope,
                speakerPreferencesRepository = prefsRepo
            )

            val dac = com.bitperfect.core.output.OutputDevice.UsbDac(
                deviceId = 7,
                productName = "Chord Mojo 2",
                protocol = com.bitperfect.core.output.UacProtocol.UAC2
            )
            repo.setSpeakerCustomName(dac.id, "Desk Reference DAC")
            repo.setSpeakerAudioDelayMs(dac.id, 150)
            assertEquals("Desk Reference DAC", repo.resolveDisplayName(dac))

            val track = TrackInfo(1L, "Track", "Artist", "Album", 120_000L, 1, null, null, -1L)
            `when`(mockPlayerRepository.captureSnapshot(listOf(track), 0)).thenReturn(
                com.bitperfect.core.output.PlaybackSnapshot(listOf(track), 0, 1000L, true)
            )

            val ok = repo.switchToAndAwait(dac, listOf(track), 0)
            org.junit.Assert.assertTrue(ok)
            assertEquals(dac, repo.activeDevice.value)
            org.junit.Assert.assertTrue(repo.routingState.value.useUsbAudioSink)
            assertEquals(1150L, repo.routingState.value.snapshot?.positionMs)

            // Back to ThisPhone turns off UsbAudioSink
            repo.switchToAndAwait(com.bitperfect.core.output.OutputDevice.ThisPhone, listOf(track), 0)
            org.junit.Assert.assertFalse(repo.routingState.value.useUsbAudioSink)

            repo.release()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `refreshActiveRemotePlayback triggers immediate poll on active WiimOutputController`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val context = ApplicationProvider.getApplicationContext<BitPerfectApplication>()
            val wifiSpeaker = com.bitperfect.core.output.OutputDevice.Upnp(
                udn = "wiim-refresh",
                friendlyName = "Bedroom WiiM",
                ipAddress = "192.168.1.77"
            )
            val transport = object : WiimOutputController.RemoteHttpTransport {
                override fun get(url: String, connectTimeoutMs: Int, readTimeoutMs: Int) = 200 to "{}"
                override fun postSoap(url: String, soapAction: String, envelope: String) = 200 to "<ok/>"
            }
            var immediatePollCalls = 0
            lateinit var testController: WiimOutputController

            val repo = OutputRepository(
                context = context,
                playerRepository = mockPlayerRepository,
                scope = backgroundScope,
                wiimControllerFactory = { dev, delayProvider, onLost ->
                    object : WiimOutputController(context, dev, delayProvider, onLost, transport) {
                        override fun triggerImmediatePoll() {
                            immediatePollCalls++
                            super.triggerImmediatePoll()
                        }
                    }.also { testController = it }
                }
            )

            val track = TrackInfo(1L, "Song", "Artist", "Album", 100_000L, 1, null, null, -1L)
            org.junit.Assert.assertTrue(repo.switchToAndAwait(wifiSpeaker, listOf(track), 0))
            val before = immediatePollCalls
            repo.refreshActiveRemotePlayback()

            assertEquals(before + 1, immediatePollCalls)
            testController.release()
            repo.release()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }
}
