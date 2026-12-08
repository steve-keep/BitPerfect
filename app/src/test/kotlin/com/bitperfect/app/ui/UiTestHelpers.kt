package com.bitperfect.app.ui

import android.content.Context
import androidx.media3.common.Player
import com.bitperfect.app.output.OutputRepository
import com.bitperfect.app.output.PlaybackRoutingState
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.SpeakerGroupState
import com.bitperfect.core.output.SpeakerPreferences
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.output.UsbDacState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

fun fakeOutputRepository(context: Context, playerRepository: PlayerRepository): OutputRepository {
    val activeDeviceFlow = MutableStateFlow<OutputDevice>(OutputDevice.ThisPhone)
    val availableDevicesFlow = MutableStateFlow<List<OutputDevice>>(listOf(OutputDevice.ThisPhone))
    val connectingDeviceIdFlow = MutableStateFlow<String?>(null)
    val outputErrorFlow = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val sheetErrorFlow = MutableStateFlow<String?>(null)
    val usbDacStateFlow = MutableStateFlow<UsbDacState>(UsbDacState.Absent)
    val discoveringWifiFlow = MutableStateFlow(false)
    val wiredHeadsetFlow = MutableStateFlow(false)
    val speakerPrefsFlow = MutableStateFlow<Map<String, SpeakerPreferences>>(emptyMap())
    val groupStateFlow = MutableStateFlow(SpeakerGroupState())
    val routingStateFlow = MutableStateFlow(PlaybackRoutingState())
    val volumeFlow = MutableStateFlow(50)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val isPlayingFlow: StateFlow<Boolean> =
        playerRepository.isPlaying ?: MutableStateFlow(false)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val positionMsFlow: StateFlow<Long> =
        playerRepository.positionMs ?: MutableStateFlow(0L)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val currentIndexFlow: StateFlow<Int> =
        playerRepository.currentIndex ?: MutableStateFlow(0)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val shuffleFlow: StateFlow<Boolean> =
        playerRepository.shuffleModeEnabled ?: MutableStateFlow(false)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val repeatFlow: StateFlow<Int> =
        playerRepository.repeatMode ?: MutableStateFlow(Player.REPEAT_MODE_OFF)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val titleFlow: StateFlow<String?> =
        playerRepository.currentTrackTitle ?: MutableStateFlow(null)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val artistFlow: StateFlow<String?> =
        playerRepository.currentTrackArtist ?: MutableStateFlow(null)

    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val albumFlow: StateFlow<String?> =
        playerRepository.currentAlbumTitle ?: MutableStateFlow(null)

    return mockk<OutputRepository>(relaxed = true) {
        every { activeDevice } returns activeDeviceFlow
        every { availableDevices } returns availableDevicesFlow
        every { connectingDeviceId } returns connectingDeviceIdFlow
        every { outputError } returns outputErrorFlow
        every { sheetErrorMessage } returns sheetErrorFlow
        every { usbDacState } returns usbDacStateFlow
        every { isDiscoveringWifi } returns discoveringWifiFlow
        every { isWiredHeadsetConnected } returns wiredHeadsetFlow
        every { speakerPreferences } returns speakerPrefsFlow
        every { speakerGroupState } returns groupStateFlow
        every { routingState } returns routingStateFlow
        every { volume } returns volumeFlow
        every { isPlaying } returns isPlayingFlow
        every { positionMs } returns positionMsFlow
        every { currentTrackIndex } returns currentIndexFlow
        every { shuffleModeEnabled } returns shuffleFlow
        every { repeatMode } returns repeatFlow
        every { currentTrackTitle } returns titleFlow
        every { currentTrackArtist } returns artistFlow
        every { currentAlbumTitle } returns albumFlow
        every { resolveDisplayName(any()) } answers {
            val dev = firstArg<OutputDevice>()
            speakerPrefsFlow.value[dev.id]?.customName ?: dev.displayName
        }

        coEvery { takeOverAndPlay(any(), any()) } coAnswers {
            val tracks = firstArg<List<TrackInfo>>()
            val startIndex = secondArg<Int>()
            playerRepository.playTrack(tracks, startIndex)
        }
        coEvery { switchToAndAwait(any(), any(), any()) } coAnswers {
            val target = firstArg<OutputDevice>()
            activeDeviceFlow.value = target
            true
        }
        coEvery { play() } coAnswers { playerRepository.play() }
        coEvery { pause() } coAnswers { playerRepository.pause() }
        coEvery { togglePlayPause() } coAnswers { playerRepository.togglePlayPause() }
        coEvery { seekTo(any()) } coAnswers { playerRepository.seekTo(firstArg()) }
        coEvery { skipNext() } coAnswers { playerRepository.skipNext() }
        coEvery { skipPrev() } coAnswers { playerRepository.skipPrev() }
        coEvery { setVolume(any()) } coAnswers { volumeFlow.value = firstArg() }
        coEvery { toggleShuffle() } coAnswers { playerRepository.toggleShuffle() }
        coEvery { cycleRepeatMode() } coAnswers { playerRepository.cycleRepeatMode() }
        coEvery { appendToQueue(any()) } coAnswers { playerRepository.addToQueue(firstArg()) }
        coEvery { appendAlbumToQueue(any()) } coAnswers { playerRepository.addAlbumToQueue(firstArg()) }
        coEvery { insertNextInQueue(any()) } coAnswers { playerRepository.playNext(firstArg()) }
        coEvery { insertAlbumNextInQueue(any()) } coAnswers { playerRepository.playAlbumNext(firstArg()) }
        coEvery { reorderQueue(any(), any()) } coAnswers { playerRepository.moveMediaItem(firstArg(), secondArg()) }
        coEvery { removeFromQueue(any()) } coAnswers { playerRepository.removeMediaItem(firstArg()) }
    }
}
