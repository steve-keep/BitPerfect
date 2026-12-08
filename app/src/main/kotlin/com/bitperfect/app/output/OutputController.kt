package com.bitperfect.app.output

import com.bitperfect.core.output.TrackInfo

/**
 * Abstraction over local and external playback output controllers.
 */
interface OutputController {
    suspend fun takeOver(
        tracks: List<TrackInfo>,
        startIndex: Int,
        startPositionMs: Long,
        playWhenReady: Boolean = true,
        shuffleModeEnabled: Boolean = false,
        repeatMode: Int = 0
    ): Boolean

    suspend fun play()
    suspend fun pause()
    suspend fun seekTo(positionMs: Long)
    suspend fun getPositionMs(): Long
    suspend fun skipNext()
    suspend fun skipPrev()
    suspend fun setVolume(volumePercent: Int)
    suspend fun setShuffleModeEnabled(enabled: Boolean)
    suspend fun setRepeatMode(repeatMode: Int)
    suspend fun appendToQueue(track: TrackInfo)
    suspend fun appendAlbumToQueue(tracks: List<TrackInfo>)
    suspend fun insertNextInQueue(track: TrackInfo)
    suspend fun insertAlbumNextInQueue(tracks: List<TrackInfo>)
    suspend fun reorderQueue(fromIndex: Int, toIndex: Int)
    suspend fun removeFromQueue(index: Int)
    suspend fun release()
}
