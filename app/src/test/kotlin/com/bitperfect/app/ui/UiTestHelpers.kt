package com.bitperfect.app.ui

import android.content.Context
import com.bitperfect.app.output.OutputRepository
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.TrackInfo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow

fun fakeOutputRepository(context: Context, playerRepository: PlayerRepository): OutputRepository {
    val activeDeviceFlow = MutableStateFlow<OutputDevice>(OutputDevice.ThisPhone)
    val availableDevicesFlow = MutableStateFlow<List<OutputDevice>>(listOf(OutputDevice.ThisPhone))
    val isDiscoveringFlow = MutableStateFlow(false)
    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    val isPlayingFlow: kotlinx.coroutines.flow.StateFlow<Boolean> =
        playerRepository.isPlaying ?: MutableStateFlow(false)

    return mockk<OutputRepository>(relaxed = true) {
        every { activeDevice } returns activeDeviceFlow
        every { availableDevices } returns availableDevicesFlow
        every { isDiscovering } returns isDiscoveringFlow
        every { isPlaying } returns isPlayingFlow
        coEvery { takeOverAndPlay(any(), any()) } coAnswers {
            val tracks = firstArg<List<TrackInfo>>()
            val startIndex = secondArg<Int>()
            playerRepository.playTrack(tracks, startIndex)
        }
        coEvery { play() } coAnswers { playerRepository.play() }
        coEvery { pause() } coAnswers { playerRepository.pause() }
        coEvery { togglePlayPause() } coAnswers { playerRepository.togglePlayPause() }
        coEvery { seekTo(any()) } coAnswers { playerRepository.seekTo(firstArg()) }
        coEvery { skipNext() } coAnswers { playerRepository.skipNext() }
        coEvery { skipPrev() } coAnswers { playerRepository.skipPrev() }
        coEvery { appendToQueue(any()) } coAnswers { playerRepository.addToQueue(firstArg()) }
        coEvery { appendAlbumToQueue(any()) } coAnswers { playerRepository.addAlbumToQueue(firstArg()) }
        coEvery { insertNextInQueue(any()) } coAnswers { playerRepository.playNext(firstArg()) }
        coEvery { insertAlbumNextInQueue(any()) } coAnswers { playerRepository.playAlbumNext(firstArg()) }
        coEvery { reorderQueue(any(), any()) } coAnswers { playerRepository.moveMediaItem(firstArg(), secondArg()) }
        coEvery { removeFromQueue(any()) } coAnswers { playerRepository.removeMediaItem(firstArg()) }
    }
}
