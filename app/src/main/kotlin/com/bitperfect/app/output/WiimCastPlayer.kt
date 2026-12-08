package com.bitperfect.app.output

import android.content.ContentUris
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.bitperfect.core.output.TrackInfo
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Media3 SimpleBasePlayer wrapper for [WiimOutputController].
 * Keeps MediaLibrarySession, lock-screen controls, notifications, Android Auto,
 * and remote hardware volume buttons synchronized with active Wi-Fi speaker playback.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class WiimCastPlayer(
    val controller: WiimOutputController,
    initialPlaylist: List<MediaItem> = emptyList(),
    looper: Looper = Looper.getMainLooper()
) : SimpleBasePlayer(looper) {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val playlistLock = Any()

    @Volatile
    private var currentPlaylist: List<MediaItem> = initialPlaylist

    @Volatile
    private var isDeviceMuted: Boolean = false

    init {
        scope.launch {
            controller.isPlaying.collect { invalidateState() }
        }
        scope.launch {
            controller.positionMs.collect { invalidateState() }
        }
        scope.launch {
            controller.volume.collect { invalidateState() }
        }
        scope.launch {
            controller.currentTrackIndex.collect { invalidateState() }
        }
        scope.launch {
            controller.shuffleModeEnabled.collect { invalidateState() }
        }
        scope.launch {
            controller.repeatMode.collect { invalidateState() }
        }
        var hasSeenControllerTracks = controller.tracks.value.isNotEmpty()
        scope.launch {
            controller.tracks.collect { updatedTracks ->
                if (updatedTracks.isEmpty() && !hasSeenControllerTracks) {
                    return@collect
                }
                if (updatedTracks.isNotEmpty()) {
                    hasSeenControllerTracks = true
                }
                val updatedItems = updatedTracks.map { it.toMediaItem() }
                synchronized(playlistLock) {
                    if (currentPlaylist.size != updatedItems.size ||
                        currentPlaylist.map { it.mediaId } != updatedItems.map { it.mediaId }
                    ) {
                        currentPlaylist = updatedItems
                    }
                }
                invalidateState()
            }
        }
    }

    fun syncPlaylist(items: List<MediaItem>) {
        synchronized(playlistLock) {
            currentPlaylist = items
        }
        invalidateState()
    }

    override fun getState(): State {
        val snapshotPlaylist = synchronized(playlistLock) { currentPlaylist }
        val activeIdx = if (snapshotPlaylist.isEmpty()) {
            0
        } else {
            controller.currentTrackIndex.value.coerceIn(0, snapshotPlaylist.lastIndex)
        }

        val mediaItemDataList = snapshotPlaylist.map { item ->
            val durationMs = item.mediaMetadata.extras?.getLong("track_duration_ms") ?: 0L
            MediaItemData.Builder(item.mediaId)
                .setMediaItem(item)
                .setMediaMetadata(item.mediaMetadata)
                .setDurationUs(if (durationMs > 0L) durationMs * 1000L else C.TIME_UNSET)
                .setIsSeekable(true)
                .build()
        }

        val availableCommands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS
            )
            .build()

        val remoteDeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
            .setMinVolume(0)
            .setMaxVolume(100)
            .build()

        return State.Builder()
            .setAvailableCommands(availableCommands)
            .setPlaylist(mediaItemDataList)
            .setCurrentMediaItemIndex(activeIdx)
            .setPlaybackState(if (snapshotPlaylist.isEmpty()) Player.STATE_IDLE else Player.STATE_READY)
            .setPlayWhenReady(controller.isPlaying.value, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setContentPositionMs(controller.positionMs.value)
            .setShuffleModeEnabled(controller.shuffleModeEnabled.value)
            .setRepeatMode(controller.repeatMode.value)
            .setDeviceInfo(remoteDeviceInfo)
            .setDeviceVolume(controller.volume.value.coerceIn(0, 100))
            .setIsDeviceMuted(isDeviceMuted)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        controller.optimisticallySetPlaying(playWhenReady)
        invalidateState()
        scope.launch {
            if (playWhenReady) controller.play() else controller.pause()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> {
        controller.optimisticallySetPlaying(false)
        invalidateState()
        scope.launch {
            controller.pause()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val currentIdx = controller.currentTrackIndex.value
        scope.launch {
            if (mediaItemIndex != C.INDEX_UNSET && mediaItemIndex != currentIdx) {
                when (seekCommand) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> controller.skipNext()
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> controller.skipPrev()
                    else -> {
                        val tracks = controller.tracks.value
                        if (mediaItemIndex in tracks.indices) {
                            controller.takeOver(
                                tracks = tracks,
                                startIndex = mediaItemIndex,
                                startPositionMs = if (positionMs == C.TIME_UNSET) 0L else positionMs,
                                playWhenReady = controller.isPlaying.value,
                                shuffleModeEnabled = controller.shuffleModeEnabled.value,
                                repeatMode = controller.repeatMode.value
                            )
                        }
                    }
                }
            } else if (positionMs != C.TIME_UNSET) {
                controller.seekTo(positionMs)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        scope.launch { controller.setShuffleModeEnabled(shuffleModeEnabled) }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        scope.launch { controller.setRepeatMode(repeatMode) }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
        isDeviceMuted = deviceVolume == 0
        scope.launch { controller.setVolume(deviceVolume) }
        return Futures.immediateVoidFuture()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        val next = (controller.volume.value + 5).coerceIn(0, 100)
        isDeviceMuted = false
        scope.launch { controller.setVolume(next) }
        return Futures.immediateVoidFuture()
    }

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        val next = (controller.volume.value - 5).coerceIn(0, 100)
        isDeviceMuted = next == 0
        scope.launch { controller.setVolume(next) }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceMuted(muted: Boolean, flags: Int): ListenableFuture<*> {
        isDeviceMuted = muted
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<*> {
        syncPlaylist(mediaItems)
        val tracks = mediaItems.map { it.toTrackInfo() }
        val safeStartIndex = if (startIndex == C.INDEX_UNSET) 0 else startIndex
        val safeStartPos = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs
        scope.launch(Dispatchers.IO) {
            controller.takeOver(
                tracks = tracks,
                startIndex = safeStartIndex,
                startPositionMs = safeStartPos,
                playWhenReady = true,
                shuffleModeEnabled = controller.shuffleModeEnabled.value,
                repeatMode = controller.repeatMode.value
            )
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        val newTracks = mediaItems.map { it.toTrackInfo() }
        synchronized(playlistLock) {
            val mutable = currentPlaylist.toMutableList()
            val insertAt = index.coerceIn(0, mutable.size)
            mutable.addAll(insertAt, mediaItems)
            currentPlaylist = mutable
        }
        invalidateState()
        scope.launch(Dispatchers.IO) {
            controller.appendAlbumToQueue(newTracks)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        synchronized(playlistLock) {
            val mutable = currentPlaylist.toMutableList()
            if (fromIndex in mutable.indices && newIndex in 0..mutable.size) {
                val moved = mutable.removeAt(fromIndex)
                mutable.add(newIndex.coerceIn(0, mutable.size), moved)
                currentPlaylist = mutable
            }
        }
        invalidateState()
        scope.launch(Dispatchers.IO) {
            controller.reorderQueue(fromIndex, newIndex)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        synchronized(playlistLock) {
            val mutable = currentPlaylist.toMutableList()
            val safeFrom = fromIndex.coerceIn(0, mutable.size)
            val safeTo = toIndex.coerceIn(safeFrom, mutable.size)
            mutable.subList(safeFrom, safeTo).clear()
            currentPlaylist = mutable
        }
        invalidateState()
        scope.launch(Dispatchers.IO) {
            for (idx in (toIndex - 1) downTo fromIndex) {
                controller.removeFromQueue(idx)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        scope.cancel()
        CoroutineScope(Dispatchers.IO).launch {
            controller.release()
        }
        return Futures.immediateVoidFuture()
    }

    companion object {
        fun MediaItem.toTrackInfo(): TrackInfo {
            val extras = mediaMetadata.extras
            return TrackInfo(
                id = mediaId.toLongOrNull() ?: -1L,
                title = mediaMetadata.title?.toString() ?: "Unknown",
                artist = mediaMetadata.artist?.toString() ?: "Unknown Artist",
                albumTitle = mediaMetadata.albumTitle?.toString() ?: "Unknown Album",
                durationMs = extras?.getLong("track_duration_ms") ?: 0L,
                trackNumber = mediaMetadata.trackNumber ?: 0,
                filePath = extras?.getString("track_file_path"),
                dataPath = extras?.getString("track_data_path"),
                albumId = mediaMetadata.artworkUri?.lastPathSegment?.toLongOrNull() ?: -1L
            )
        }

        fun TrackInfo.toMediaItem(): MediaItem {
            val uri = if (id > 0L) {
                ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
            } else {
                Uri.EMPTY
            }
            val artworkUri = if (albumId != -1L) {
                ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId)
            } else {
                null
            }
            return MediaItem.Builder()
                .setUri(uri)
                .setMediaId(id.toString())
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setArtist(artist)
                        .setAlbumTitle(albumTitle)
                        .setTrackNumber(trackNumber)
                        .setArtworkUri(artworkUri)
                        .setExtras(
                            Bundle().apply {
                                putLong("track_duration_ms", durationMs)
                                putString("track_file_path", filePath)
                                putString("track_data_path", dataPath)
                            }
                        )
                        .build()
                )
                .build()
        }
    }
}
