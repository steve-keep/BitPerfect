package com.bitperfect.app.player

import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import java.util.UUID
import android.os.Bundle
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.core.utils.SettingsManager
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import android.net.Uri
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import com.bitperfect.app.output.SpeakerTypeProvider

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow

open class PlayerRepository(
    private val context: Context,
    private val factory: MediaControllerFactory = DefaultMediaControllerFactory(),
    private var speakerTypeProvider: SpeakerTypeProvider? = null
) {
    open val onRecentlyPlayedUpdated = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    open fun notifyRecentlyPlayedUpdated() {
        onRecentlyPlayedUpdated.tryEmit(Unit)
    }

    fun interface MediaControllerFactory {
        fun build(context: Context, token: SessionToken): ListenableFuture<MediaController>
    }

    private class DefaultMediaControllerFactory : MediaControllerFactory {
        override fun build(context: Context, token: SessionToken): ListenableFuture<MediaController> {
            return MediaController.Builder(context, token).buildAsync()
        }
    }

    fun setSpeakerTypeProvider(provider: SpeakerTypeProvider) {
        this.speakerTypeProvider = provider
    }

    fun clearSpeakerTypeProvider() {
        this.speakerTypeProvider?.clear()
    }

    private var controller: MediaController? = null

    private val libraryRepository by lazy { LibraryRepository(context) }
    private val settingsManager by lazy { SettingsManager(context) }
    private val scope = CoroutineScope(Dispatchers.IO)

    private val _isControllerReady = MutableStateFlow(false)
    open val isControllerReady: StateFlow<Boolean> = _isControllerReady.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    open val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentMediaId = MutableStateFlow<String?>(null)
    open val currentMediaId: StateFlow<String?> = _currentMediaId.asStateFlow()

    private val _currentTrackTitle = MutableStateFlow<String?>(null)
    open val currentTrackTitle: StateFlow<String?> = _currentTrackTitle.asStateFlow()

    private val _currentTrackArtist = MutableStateFlow<String?>(null)
    open val currentTrackArtist: StateFlow<String?> = _currentTrackArtist.asStateFlow()

    private val _currentAlbumTitle = MutableStateFlow<String?>(null)
    open val currentAlbumTitle: StateFlow<String?> = _currentAlbumTitle.asStateFlow()

    private val _currentAlbumArtUri = MutableStateFlow<Uri?>(null)
    open val currentAlbumArtUri: StateFlow<Uri?> = _currentAlbumArtUri.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    open val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _syncedLyrics = MutableStateFlow<String?>(null)
    open val syncedLyrics: StateFlow<String?> = _syncedLyrics.asStateFlow()

    private val _currentTimeline = MutableStateFlow<List<MediaItem>>(emptyList())
    open val currentTimeline: StateFlow<List<MediaItem>> = _currentTimeline.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    open val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _shuffleModeEnabled = MutableStateFlow(false)
    open val shuffleModeEnabled: StateFlow<Boolean> = _shuffleModeEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    open val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = controller?.isPlaying ?: false
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            _shuffleModeEnabled.value = shuffleModeEnabled
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            _repeatMode.value = repeatMode
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem == null) return

            _currentMediaId.value = mediaItem.mediaId
            _currentTrackTitle.value = mediaItem.mediaMetadata.title?.toString()
            _currentTrackArtist.value = mediaItem.mediaMetadata.artist?.toString()
            _currentAlbumTitle.value = mediaItem.mediaMetadata.albumTitle?.toString()
            _currentAlbumArtUri.value = mediaItem.mediaMetadata.artworkUri
            _currentIndex.value = controller?.currentMediaItemIndex ?: 0

            scope.launch {
                kotlinx.coroutines.delay(500)
                updateSyncedLyrics(mediaItem)
            }
        }

        private fun updateSyncedLyrics(mediaItem: MediaItem) {
            val trackId = mediaItem.mediaId.toLongOrNull()
            if (trackId == null) {
                _syncedLyrics.value = null
                return
            }

            scope.launch(Dispatchers.IO) {
                try {
                    // Extract dataPath manually as it's not present in TrackInfo model
                    var dataPath: String? = null
                    val projection = arrayOf(android.provider.MediaStore.Audio.Media.DATA)
                    val selection = "${android.provider.MediaStore.Audio.Media._ID} = ?"
                    val selectionArgs = arrayOf(trackId.toString())
                    context.contentResolver.query(
                        android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        projection,
                        selection,
                        selectionArgs,
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val dataCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DATA)
                            dataPath = cursor.getString(dataCol)
                        }
                    }

                    if (dataPath != null) {
                        val file = java.io.File(dataPath!!)
                        if (file.exists()) {
                            val audioFile = org.jaudiotagger.audio.AudioFileIO.read(file)
                            val tag = audioFile.tag
                            val vorbisTag = when (tag) {
                                is org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag -> tag
                                is org.jaudiotagger.tag.flac.FlacTag -> tag.vorbisCommentTag
                                else -> null
                            }
                            if (vorbisTag != null) {
                                val lyrics = vorbisTag.getFirst("SYNCEDLYRICS")
                                _syncedLyrics.value = if (lyrics.isNotBlank()) lyrics else null
                                return@launch
                            }
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                _syncedLyrics.value = null
            }
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            val items = mutableListOf<MediaItem>()
            val c = controller
            if (c != null && !timeline.isEmpty) {
                for (i in 0 until timeline.windowCount) {
                    val window = androidx.media3.common.Timeline.Window()
                    timeline.getWindow(i, window)
                    if (window.mediaItem != null) {
                        items.add(window.mediaItem!!)
                    }
                }
            }
            _currentTimeline.value = items
            _currentIndex.value = controller?.currentMediaItemIndex ?: 0
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            _positionMs.value = controller?.currentPosition ?: 0L
        }
    }

    private var pendingPlayPause = false

    open suspend fun connect() {
        try {
            // Check context package name first to prevent NPE inside Media3 ComponentName when mocked context is used in tests
            if (context.packageName != null) {
                val componentName = ComponentName(context.packageName, PlaybackService::class.java.name)
                // Just pass context directly, as the session token has internal NPEs if ComponentName has a null package.
                // Using string package avoids passing mock Contexts that throw exceptions inside native ComponentName methods.
                // SessionToken constructor DOES NOT take context. Wait...
                // SessionToken constructor takes (Context context, ComponentName componentName)
                val sessionToken = SessionToken(context, componentName)
                val newController = factory.build(context, sessionToken).await().apply {
                    addListener(listener)
                    // Initialize state
                    _isPlaying.value = isPlaying
                    _currentMediaId.value = currentMediaItem?.mediaId
                    _currentTrackTitle.value = currentMediaItem?.mediaMetadata?.title?.toString()
                    _currentTrackArtist.value = currentMediaItem?.mediaMetadata?.artist?.toString()
                    _currentAlbumTitle.value = currentMediaItem?.mediaMetadata?.albumTitle?.toString()
                    _currentAlbumArtUri.value = currentMediaItem?.mediaMetadata?.artworkUri
                    _positionMs.value = currentPosition

                    val items = mutableListOf<MediaItem>()
                    val tl = currentTimeline
                    if (!tl.isEmpty) {
                        for (i in 0 until tl.windowCount) {
                            val window = androidx.media3.common.Timeline.Window()
                            tl.getWindow(i, window)
                            if (window.mediaItem != null) {
                                items.add(window.mediaItem!!)
                            }
                        }
                    }
                    _currentTimeline.value = items
                    _currentIndex.value = currentMediaItemIndex
                    _shuffleModeEnabled.value = shuffleModeEnabled
                    _repeatMode.value = repeatMode
                }

                controller = newController
                _isControllerReady.value = true

                if (pendingPlayPause) {
                    pendingPlayPause = false
                    val c = controller
                    if (c != null) {
                        if (c.isPlaying) c.pause() else c.play()
                    }
                }
            }
        } catch (e: Throwable) {
            // Ignore in tests
        }
    }

    open fun disconnect() {
        _isControllerReady.value = false
        controller?.apply {
            removeListener(listener)
            release()
        }
        controller = null
    }

    @androidx.annotation.VisibleForTesting
    internal open fun playAlbum(tracks: List<TrackInfo>) {
        playTrack(tracks, 0)
    }

    @androidx.annotation.VisibleForTesting
    internal open fun playTrack(tracks: List<TrackInfo>, index: Int) {
        val mediaItems = tracks.map { track ->
            val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, track.id)
            val albumArtUri = if (track.albumId != -1L) ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), track.albumId) else null
            MediaItem.Builder()
                .setUri(uri)
                .setMediaId(track.id.toString())
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(track.title)
                        .setArtist(track.artist)
                        .setAlbumTitle(track.albumTitle)
                        .setTrackNumber(track.trackNumber)
                        .setArtworkUri(albumArtUri)
                        .setExtras(Bundle().apply {
                            putString("queue_uid", UUID.randomUUID().toString())
                            putLong("track_duration_ms", track.durationMs)
                            putString("track_file_path", track.filePath)
                            putString("track_data_path", track.dataPath)
                        })
                        .build()
                )
                .build()
        }

        controller?.apply {
            stop()
            setMediaItems(mediaItems, index, androidx.media3.common.C.TIME_UNSET)
            prepare()
            play()
        }
    }

    private fun trackToMediaItem(track: TrackInfo): MediaItem {
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, track.id)
        val albumArtUri = if (track.albumId != -1L) ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), track.albumId) else null
        return MediaItem.Builder()
            .setUri(uri)
            .setMediaId(track.id.toString())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.albumTitle)
                    .setTrackNumber(track.trackNumber)
                    .setArtworkUri(albumArtUri)
                    .setExtras(Bundle().apply {
                        putString("queue_uid", UUID.randomUUID().toString())
                        putLong("track_duration_ms", track.durationMs)
                        putString("track_file_path", track.filePath)
                        putString("track_data_path", track.dataPath)
                    })
                    .build()
            )
            .build()
    }

    open fun playNext(track: TrackInfo) {
        controller?.let {
            val item = trackToMediaItem(track)
            val insertIndex = if (it.mediaItemCount > 0) it.currentMediaItemIndex + 1 else 0
            it.addMediaItem(insertIndex, item)
            if (!it.isPlaying && it.playbackState == Player.STATE_IDLE) {
                it.prepare()
                it.play()
            }
        }
    }

    open fun playAlbumNext(tracks: List<TrackInfo>) {
        controller?.let {
            val mediaItems = tracks.map { track -> trackToMediaItem(track) }
            val insertIndex = if (it.mediaItemCount > 0) it.currentMediaItemIndex + 1 else 0
            it.addMediaItems(insertIndex, mediaItems)
            if (!it.isPlaying && it.playbackState == Player.STATE_IDLE) {
                it.prepare()
                it.play()
            }
        }
    }

    open fun addToQueue(track: TrackInfo) {
        controller?.let {
            val item = trackToMediaItem(track)
            it.addMediaItem(item)
            if (!it.isPlaying && it.playbackState == Player.STATE_IDLE) {
                it.prepare()
                it.play()
            }
        }
    }

    open fun addAlbumToQueue(tracks: List<TrackInfo>) {
        controller?.let {
            val mediaItems = tracks.map { track -> trackToMediaItem(track) }
            it.addMediaItems(mediaItems)
            if (!it.isPlaying && it.playbackState == Player.STATE_IDLE) {
                it.prepare()
                it.play()
            }
        }
    }

    open suspend fun play() = kotlinx.coroutines.withContext(Dispatchers.Main) {
        controller?.play()
    }

    open suspend fun pause() = kotlinx.coroutines.withContext(Dispatchers.Main) {
        controller?.pause()
    }

    open fun togglePlayPause() {
        val c = controller ?: run { pendingPlayPause = true; return }
        if (c.isPlaying) c.pause() else c.play()
    }

    open suspend fun setQueueAndPlay(mediaIds: List<String>, startIndex: Int, startPositionMs: Long) =
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            val c = controller ?: return@withContext
            val mediaItems = mediaIds.map { id ->
                val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id.toLong())
                MediaItem.Builder().setUri(uri).setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply { putString("queue_uid", UUID.randomUUID().toString()) }).build()).build()
            }
            c.stop()
            c.setMediaItems(mediaItems, startIndex, startPositionMs)
            c.prepare()
            c.play()
        }

    open suspend fun seekTo(ms: Long) = kotlinx.coroutines.withContext(Dispatchers.Main) {
        controller?.seekTo(ms)
    }

    open fun skipNext() {
        controller?.seekToNext()
    }

    open fun skipPrev() {
        controller?.seekToPrevious()
    }

    open fun pollPosition() {
        controller?.let {
            _positionMs.value = it.currentPosition
        }
    }

    open fun clearQueue() {
        controller?.let {
            val count = it.mediaItemCount
            val currentIndex = it.currentMediaItemIndex
            if (currentIndex + 1 < count) {
                it.removeMediaItems(currentIndex + 1, count)
            }
        }
    }

    open fun removeMediaItem(index: Int) {
        controller?.removeMediaItem(index)
    }

    open fun moveMediaItem(currentIndex: Int, newIndex: Int) {
        controller?.moveMediaItem(currentIndex, newIndex)
    }

    open suspend fun setShuffleModeEnabled(enabled: Boolean) = kotlinx.coroutines.withContext(Dispatchers.Main) {
        controller?.shuffleModeEnabled = enabled
        _shuffleModeEnabled.value = enabled
    }

    open suspend fun toggleShuffle() = kotlinx.coroutines.withContext(Dispatchers.Main) {
        val next = !(controller?.shuffleModeEnabled ?: _shuffleModeEnabled.value)
        controller?.shuffleModeEnabled = next
        _shuffleModeEnabled.value = next
    }

    open suspend fun setRepeatMode(mode: Int) = kotlinx.coroutines.withContext(Dispatchers.Main) {
        controller?.repeatMode = mode
        _repeatMode.value = mode
    }

    open suspend fun cycleRepeatMode() = kotlinx.coroutines.withContext(Dispatchers.Main) {
        val current = controller?.repeatMode ?: _repeatMode.value
        val next = when (current) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        controller?.repeatMode = next
        _repeatMode.value = next
    }

    open suspend fun captureSnapshot(
        fallbackTracks: List<TrackInfo> = emptyList(),
        fallbackIndex: Int = 0
    ): com.bitperfect.core.output.PlaybackSnapshot = kotlinx.coroutines.withContext(Dispatchers.Main) {
        val c = controller
        val timelineItems = _currentTimeline.value
        val resolvedTracks = if (timelineItems.isNotEmpty()) {
            timelineItems.map { item ->
                val id = item.mediaId.toLongOrNull() ?: -1L
                val fallbackMatch = fallbackTracks.find { it.id == id }
                fallbackMatch ?: TrackInfo(
                    id = id,
                    title = item.mediaMetadata.title?.toString() ?: "Unknown",
                    artist = item.mediaMetadata.artist?.toString() ?: "Unknown Artist",
                    albumTitle = item.mediaMetadata.albumTitle?.toString() ?: "Unknown Album",
                    durationMs = item.mediaMetadata.extras?.getLong("track_duration_ms") ?: 0L,
                    trackNumber = item.mediaMetadata.trackNumber ?: 0,
                    filePath = item.mediaMetadata.extras?.getString("track_file_path"),
                    dataPath = item.mediaMetadata.extras?.getString("track_data_path"),
                    albumId = item.mediaMetadata.artworkUri?.lastPathSegment?.toLongOrNull() ?: -1L
                )
            }
        } else {
            fallbackTracks
        }

        val currentIdx = when {
            resolvedTracks.isEmpty() -> 0
            c != null -> c.currentMediaItemIndex.coerceIn(0, resolvedTracks.lastIndex)
            else -> fallbackIndex.coerceIn(0, resolvedTracks.lastIndex)
        }
        val currentPos = (c?.currentPosition ?: _positionMs.value).coerceAtLeast(0L)
        val playing = c?.isPlaying ?: _isPlaying.value
        val shuffle = c?.shuffleModeEnabled ?: _shuffleModeEnabled.value
        val repeat = c?.repeatMode ?: _repeatMode.value

        com.bitperfect.core.output.PlaybackSnapshot(
            tracks = resolvedTracks,
            currentIndex = currentIdx,
            positionMs = currentPos,
            isPlaying = playing,
            shuffleModeEnabled = shuffle,
            repeatMode = repeat
        )
    }

    open suspend fun restoreSnapshot(
        snapshot: com.bitperfect.core.output.PlaybackSnapshot,
        forcePaused: Boolean = false
    ) = kotlinx.coroutines.withContext(Dispatchers.Main) {
        val c = controller ?: return@withContext
        c.shuffleModeEnabled = snapshot.shuffleModeEnabled
        c.repeatMode = snapshot.repeatMode
        _shuffleModeEnabled.value = snapshot.shuffleModeEnabled
        _repeatMode.value = snapshot.repeatMode

        if (snapshot.tracks.isEmpty()) {
            if (forcePaused) c.pause()
            return@withContext
        }

        val mediaItems = snapshot.tracks.map { trackToMediaItem(it) }
        val safeIdx = snapshot.currentIndex.coerceIn(0, mediaItems.lastIndex)
        val safePos = snapshot.positionMs.coerceAtLeast(0L)
        val shouldPlay = snapshot.isPlaying && !forcePaused

        c.stop()
        c.setMediaItems(mediaItems, safeIdx, safePos)
        c.prepare()
        if (shouldPlay) {
            c.play()
        } else {
            c.pause()
        }
        _positionMs.value = safePos
        _currentIndex.value = safeIdx
    }

    open fun buildMediaItems(tracks: List<TrackInfo>): List<MediaItem> {
        return tracks.map { trackToMediaItem(it) }
    }
}
