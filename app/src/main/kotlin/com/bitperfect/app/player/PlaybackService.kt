package com.bitperfect.app.player

import android.app.PendingIntent
import android.content.ContentUris
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.session.DefaultMediaNotificationProvider
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.bitperfect.app.MainActivity
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.core.utils.SettingsManager
import com.bitperfect.app.BitPerfectApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import com.bitperfect.app.output.PlaybackRoutingState
import com.bitperfect.app.output.WiimCastPlayer
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture


@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var player: ExoPlayer? = null
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var currentUseUsbAudioSink: Boolean = false
    private var currentCastPlayer: WiimCastPlayer? = null
    private var lastAppliedRoutingGeneration: Long = 0L
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val libraryRepository: LibraryRepository by lazy { LibraryRepository(this) }
    private val settingsManager: SettingsManager by lazy { SettingsManager(this) }

    @androidx.annotation.VisibleForTesting
    internal var recentlyPlayedRecorderOverride: RecentlyPlayedRecorder? = null

    @androidx.annotation.VisibleForTesting
    internal var recordRecentlyPlayedDelayMs: Long = 500L

    private val defaultRecentlyPlayedRecorder: RecentlyPlayedRecorder by lazy {
        RecentlyPlayedRecorder(
            context = this,
            libraryRepository = libraryRepository,
            speakerTypeProviderProvider = { (application as? BitPerfectApplication)?.speakerTypeProvider }
        )
    }

    private val recentlyPlayedRecorder: RecentlyPlayedRecorder
        get() = recentlyPlayedRecorderOverride ?: defaultRecentlyPlayedRecorder

    private var observedSessionPlayer: Player? = null
    private var activeTransitionToken: Long = 0L
    private var lastRecordedTransitionToken: Long = -1L
    private var scheduledTransitionToken: Long = -1L
    private var pendingTransitionItem: MediaItem? = null
    private var pendingRecordJob: Job? = null

    private fun scheduleRecordRecentlyPlayed(token: Long, mediaItem: MediaItem) {
        scheduledTransitionToken = token
        pendingRecordJob?.cancel()
        pendingRecordJob = serviceScope.launch {
            if (recordRecentlyPlayedDelayMs > 0L) {
                delay(recordRecentlyPlayedDelayMs)
            }
            if (activeTransitionToken != token || lastRecordedTransitionToken == token) {
                return@launch
            }
            val recorded = recentlyPlayedRecorder.record(mediaItem, settingsManager.outputFolderUri)
            if (recorded) {
                lastRecordedTransitionToken = token
                (application as? BitPerfectApplication)?.playerRepository?.notifyRecentlyPlayedUpdated()
                mediaLibrarySession?.notifyChildrenChanged("recent_albums", Int.MAX_VALUE, null)
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal val sessionPlayerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            pendingRecordJob?.cancel()
            pendingRecordJob = null
            scheduledTransitionToken = -1L
            if (mediaItem == null) {
                pendingTransitionItem = null
                return
            }
            activeTransitionToken++
            pendingTransitionItem = mediaItem
            val p = observedSessionPlayer
            if (p != null && (p.isPlaying || p.playWhenReady)) {
                scheduleRecordRecentlyPlayed(activeTransitionToken, mediaItem)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) return
            val item = observedSessionPlayer?.currentMediaItem ?: pendingTransitionItem ?: return
            val token = activeTransitionToken
            if (lastRecordedTransitionToken != token && scheduledTransitionToken != token) {
                scheduleRecordRecentlyPlayed(token, item)
            }
        }
    }

    private fun attachSessionPlayerListener(targetPlayer: Player?) {
        if (observedSessionPlayer === targetPlayer) return
        observedSessionPlayer?.removeListener(sessionPlayerListener)
        observedSessionPlayer = targetPlayer
        targetPlayer?.addListener(sessionPlayerListener)
    }

    private fun buildExoPlayer(useUsbAudioSink: Boolean = false): ExoPlayer {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs    = */ 15_000,
                /* maxBufferMs    = */ 50_000,
                /* bufferForPlayback      = */ 1_500,
                /* bufferForPlaybackAfterRebuffer = */ 3_000
            )
            .build()

        val renderersFactory = if (useUsbAudioSink) {
            UsbAudioRenderersFactory(applicationContext ?: this, bitPerfectEnabled = true)
        } else {
            DefaultRenderersFactory(this)
        }

        return ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
    }

    private fun applyRoutingState(routing: PlaybackRoutingState) {
        if (routing.generation == 0L || routing.generation == lastAppliedRoutingGeneration) return
        lastAppliedRoutingGeneration = routing.generation

        val castPlayer = routing.castPlayer
        if (castPlayer != null) {
            player?.pause()
            val prevCast = currentCastPlayer
            currentCastPlayer = castPlayer
            mediaLibrarySession?.setPlayer(castPlayer)
            attachSessionPlayerListener(castPlayer)
            if (prevCast != null && prevCast !== castPlayer) {
                prevCast.release()
            }
            return
        }

        val prevCast = currentCastPlayer
        currentCastPlayer = null

        val exo = player
        if (exo == null || routing.useUsbAudioSink != currentUseUsbAudioSink) {
            val oldExo = exo
            val snapshot = routing.snapshot
            val app = application as? BitPerfectApplication

            val capturedItems = if (snapshot != null && snapshot.tracks.isNotEmpty() && app != null) {
                app.playerRepository.buildMediaItems(snapshot.tracks)
            } else {
                buildList {
                    if (oldExo != null) {
                        for (i in 0 until oldExo.mediaItemCount) {
                            add(oldExo.getMediaItemAt(i))
                        }
                    }
                }
            }
            val targetIndex = when {
                capturedItems.isEmpty() -> 0
                snapshot != null && snapshot.tracks.isNotEmpty() -> snapshot.currentIndex.coerceIn(0, capturedItems.lastIndex)
                oldExo != null -> oldExo.currentMediaItemIndex.coerceIn(0, capturedItems.lastIndex)
                else -> 0
            }
            val targetPosMs = (snapshot?.positionMs ?: oldExo?.currentPosition ?: 0L).coerceAtLeast(0L)
            val shouldPlay = !routing.pauseOnSwitch && (snapshot?.isPlaying ?: (oldExo?.isPlaying ?: false))
            val shuffleEnabled = snapshot?.shuffleModeEnabled ?: (oldExo?.shuffleModeEnabled ?: false)
            val repeatModeValue = snapshot?.repeatMode ?: (oldExo?.repeatMode ?: Player.REPEAT_MODE_OFF)

            val newExo = buildExoPlayer(useUsbAudioSink = routing.useUsbAudioSink)
            newExo.shuffleModeEnabled = shuffleEnabled
            newExo.repeatMode = repeatModeValue
            if (capturedItems.isNotEmpty()) {
                newExo.setMediaItems(capturedItems, targetIndex, targetPosMs)
                newExo.prepare()
                if (shouldPlay) {
                    newExo.play()
                } else {
                    newExo.pause()
                }
            }

            player = newExo
            currentUseUsbAudioSink = routing.useUsbAudioSink
            mediaLibrarySession?.setPlayer(newExo)
            attachSessionPlayerListener(newExo)
            oldExo?.release()
        } else {
            mediaLibrarySession?.setPlayer(exo)
            attachSessionPlayerListener(exo)
            if (prevCast != null) {
                val snapshot = routing.snapshot
                val app = application as? BitPerfectApplication
                val capturedItems = if (snapshot != null && snapshot.tracks.isNotEmpty() && app != null) {
                    app.playerRepository.buildMediaItems(snapshot.tracks)
                } else {
                    emptyList()
                }
                if (snapshot != null) {
                    exo.shuffleModeEnabled = snapshot.shuffleModeEnabled
                    exo.repeatMode = snapshot.repeatMode
                }
                if (capturedItems.isNotEmpty() && snapshot != null) {
                    val safeIdx = snapshot.currentIndex.coerceIn(0, capturedItems.lastIndex)
                    val safePos = snapshot.positionMs.coerceAtLeast(0L)
                    exo.setMediaItems(capturedItems, safeIdx, safePos)
                    exo.prepare()
                    if (!routing.pauseOnSwitch && snapshot.isPlaying) {
                        exo.play()
                    } else {
                        exo.pause()
                    }
                } else if (routing.pauseOnSwitch) {
                    exo.pause()
                }
            } else if (routing.pauseOnSwitch) {
                exo.pause()
            }
        }

        if (prevCast != null) {
            prevCast.release()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID,
            "Playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "CDPocket playback controls"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        setMediaNotificationProvider(DefaultMediaNotificationProvider(this))

        val exoPlayer = buildExoPlayer(useUsbAudioSink = false)
        player = exoPlayer
        currentUseUsbAudioSink = false

        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, exoPlayer, BrowseCallback())
            .setSessionActivity(sessionActivityPendingIntent)
            .build()
        attachSessionPlayerListener(exoPlayer)

        val app = application as? BitPerfectApplication
        if (app != null) {
            serviceScope.launch {
                try {
                    app.outputRepository.routingState.collect { routing ->
                        applyRoutingState(routing)
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }



    private fun safeGetString(resId: Int, fallback: String): String = try {
        getString(resId)
    } catch (_: Exception) {
        fallback
    }

    private fun performLibrarySearch(query: String): List<MediaItem> {
        val outputFolderUri = settingsManager.outputFolderUri
        val artists = libraryRepository.getLibrary(outputFolderUri)
        return AndroidAutoSearchHelper.searchMediaItems(
            query = query,
            artists = artists,
            artistThumbnailProvider = { artistName ->
                libraryRepository.getArtistThumbnailUrl(artistName, outputFolderUri)
            },
            artistsGroupTitle = safeGetString(com.bitperfect.app.R.string.auto_search_group_artists, "Artists"),
            albumsGroupTitle = safeGetString(com.bitperfect.app.R.string.auto_search_group_albums, "Albums")
        )
    }

    private inner class BrowseCallback : MediaLibrarySession.Callback {

        private val searchCacheLock = Any()
        private var cachedSearchKey: String? = null
        private var cachedSearchTimestampMs: Long = 0L
        private var cachedSearchResults: List<MediaItem> = emptyList()

        private fun getOrComputeSearchResults(query: String, forceRefresh: Boolean = false): List<MediaItem> {
            val normalizedKey = query.trim().lowercase()
            if (normalizedKey.isEmpty()) return emptyList()
            val now = System.currentTimeMillis()
            synchronized(searchCacheLock) {
                if (!forceRefresh &&
                    cachedSearchKey == normalizedKey &&
                    (now - cachedSearchTimestampMs) <= 10_000L
                ) {
                    return cachedSearchResults
                }
            }
            val fresh = performLibrarySearch(query)
            synchronized(searchCacheLock) {
                cachedSearchKey = normalizedKey
                cachedSearchTimestampMs = now
                cachedSearchResults = fresh
            }
            return fresh
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootExtras = Bundle().apply {
                putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            }
            val rootItem = MediaItem.Builder()
                .setMediaId("root")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("CDPocket")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setExtras(rootExtras)
                        .build()
                )
                .build()

            val resultParams = LibraryParams.Builder()
                .setExtras(rootExtras)
                .build()

            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, resultParams))
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            val results = getOrComputeSearchResults(query, forceRefresh = true)
            session.notifySearchResultChanged(browser, query, results.size, params)
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val results = getOrComputeSearchResults(query, forceRefresh = false)
            val safePage = page.coerceAtLeast(0).toLong()
            val safePageSize = if (pageSize <= 0) results.size.toLong() else pageSize.toLong()
            val fromIndex = (safePage * safePageSize).coerceAtMost(results.size.toLong()).toInt()
            val toIndex = ((fromIndex.toLong() + safePageSize).coerceAtMost(results.size.toLong())).toInt()
            val paged = if (fromIndex >= toIndex) emptyList() else results.subList(fromIndex, toIndex)

            val styleExtras = Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }
            val resultParams = LibraryParams.Builder().setExtras(styleExtras).build()
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paged), resultParams))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val outputFolderUri = settingsManager.outputFolderUri
            val item: MediaItem? = when {
                mediaId.startsWith("artist_") -> {
                    val artistName = mediaId.removePrefix("artist_")
                    val artist = libraryRepository.getLibrary(outputFolderUri).find { it.name == artistName }
                    artist?.let {
                        val thumb = libraryRepository.getArtistThumbnailUrl(it.name, outputFolderUri)
                        val artworkUri = thumb?.let { url -> android.net.Uri.parse(url) } ?: it.albums.firstOrNull()?.artUri
                        AndroidAutoSearchHelper.buildArtistMediaItem(it, artworkUri)
                    }
                }
                mediaId.startsWith("album_") -> {
                    val albumId = mediaId.removePrefix("album_").toLongOrNull()
                    if (albumId != null) {
                        val artists = libraryRepository.getLibrary(outputFolderUri)
                        val match = artists.firstNotNullOfOrNull { artist ->
                            artist.albums.find { it.id == albumId }?.let { artist to it }
                        }
                        match?.let { (artist, album) ->
                            AndroidAutoSearchHelper.buildAlbumMediaItem(artist.name, album)
                        }
                    } else null
                }
                else -> {
                    val trackId = mediaId.toLongOrNull()
                    trackId?.let { id ->
                        libraryRepository.getTrack(id, outputFolderUri)?.let { track ->
                            AndroidAutoSearchHelper.buildPlayableTrackMediaItem(track)
                        }
                    }
                }
            }
            return if (item != null) {
                Futures.immediateFuture(LibraryResult.ofItem(item, null))
            } else {
                Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            }
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val outputFolderUri = settingsManager.outputFolderUri

            val items = when (parentId) {
                "root" -> {
                    val folderExtras = Bundle().apply {
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                    }

                    val recentlyAddedItem = MediaItem.Builder()
                        .setMediaId("recent_added")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle("New")
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .setExtras(folderExtras)
                                .build()
                        )
                        .build()

                    val recentAlbumsItem = MediaItem.Builder()
                        .setMediaId("recent_albums")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle("Recent")
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .setExtras(folderExtras)
                                .build()
                        )
                        .build()

                    val allArtistsItem = MediaItem.Builder()
                        .setMediaId("all_artists")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(safeGetString(com.bitperfect.app.R.string.auto_search_group_artists, "Artists"))
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .setExtras(folderExtras)
                                .build()
                        )
                        .build()

                    val allAlbumsItem = MediaItem.Builder()
                        .setMediaId("all_albums")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle("All Albums")
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .setExtras(folderExtras)
                                .build()
                        )
                        .build()

                    listOf(recentlyAddedItem, recentAlbumsItem, allArtistsItem, allAlbumsItem)
                }
                "recent_added" -> {
                    val recentAddedAlbums = libraryRepository.getLatestRippedAlbums(outputFolderUri)
                    recentAddedAlbums.map { (artist, album) ->
                        AndroidAutoSearchHelper.buildAlbumMediaItem(artist.name, album)
                    }
                }
                "recent_albums" -> {
                    val recent = libraryRepository.getRecentlyPlayedAlbums(outputFolderUri, 50)
                    val artistCounts = mutableMapOf<String, Int>()
                    for ((artistInfo, _) in recent) {
                        artistCounts[artistInfo.name] = artistCounts.getOrDefault(artistInfo.name, 0) + 1
                    }

                    val processedArtists = mutableSetOf<String>()
                    val recentlyPlayedItems = mutableListOf<MediaItem>()

                    for ((artistInfo, albumInfo) in recent) {
                        if (recentlyPlayedItems.size >= 10) break

                        val count = artistCounts.getOrDefault(artistInfo.name, 0)
                        if (count > 1) {
                            if (processedArtists.contains(artistInfo.name)) {
                                continue
                            }
                            val thumbnailUrl = libraryRepository.getArtistThumbnailUrl(artistInfo.name, outputFolderUri)
                            if (thumbnailUrl != null) {
                                val artistExtras = Bundle().apply {
                                    putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                                    putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                                }
                                val artistItem = MediaItem.Builder()
                                    .setMediaId("artist_${artistInfo.name}")
                                    .setMediaMetadata(
                                        MediaMetadata.Builder()
                                            .setTitle(artistInfo.name)
                                            .setArtworkUri(android.net.Uri.parse(thumbnailUrl))
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setExtras(artistExtras)
                                            .build()
                                    )
                                    .build()
                                recentlyPlayedItems.add(artistItem)
                                processedArtists.add(artistInfo.name)
                            } else {
                                recentlyPlayedItems.add(
                                    AndroidAutoSearchHelper.buildAlbumMediaItem(artistInfo.name, albumInfo)
                                )
                            }
                        } else {
                            recentlyPlayedItems.add(
                                AndroidAutoSearchHelper.buildAlbumMediaItem(artistInfo.name, albumInfo)
                            )
                        }
                    }
                    recentlyPlayedItems
                }
                "all_artists" -> {
                    val artists = libraryRepository.getLibrary(outputFolderUri)
                    artists.map { artist ->
                        val thumbnailUrl = libraryRepository.getArtistThumbnailUrl(artist.name, outputFolderUri)
                        val artworkUri = thumbnailUrl?.let { android.net.Uri.parse(it) }
                            ?: artist.albums.firstOrNull()?.artUri
                        AndroidAutoSearchHelper.buildArtistMediaItem(artist, artworkUri)
                    }
                }
                "all_albums" -> {
                    val artists = libraryRepository.getLibrary(outputFolderUri)
                    val allAlbums = artists.flatMap { artist ->
                        artist.albums.map { album ->
                            artist to album
                        }
                    }

                    val sortedAlbums = allAlbums.sortedWith(
                        compareBy<Pair<com.bitperfect.app.library.ArtistInfo, com.bitperfect.app.library.AlbumInfo>> { it.first.name }
                            .thenBy { it.second.title }
                    )

                    sortedAlbums.map { (artist, album) ->
                        AndroidAutoSearchHelper.buildAlbumMediaItem(artist.name, album)
                    }
                }
                else -> {
                    when {
                        parentId.startsWith("artist_") -> {
                            val artistName = parentId.removePrefix("artist_")
                            val artists = libraryRepository.getLibrary(outputFolderUri)
                            val artistInfo = artists.find { it.name == artistName }
                            artistInfo?.albums?.sortedBy { it.title.lowercase() }?.map { album ->
                                AndroidAutoSearchHelper.buildAlbumMediaItem(artistInfo.name, album)
                            } ?: emptyList()
                        }
                        parentId.startsWith("album_") -> {
                            val albumId = parentId.removePrefix("album_").toLongOrNull()
                            if (albumId != null) {
                                libraryRepository.getTracksForAlbum(albumId, outputFolderUri).first.map { track ->
                                    AndroidAutoSearchHelper.buildPlayableTrackMediaItem(track)
                                }
                            } else {
                                emptyList()
                            }
                        }
                        else -> emptyList()
                    }
                }
            }

            val resultParams = when {
                parentId.startsWith("album_") -> {
                    val listExtras = Bundle().apply {
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                    }
                    LibraryParams.Builder().setExtras(listExtras).build()
                }
                parentId == "root" || parentId == "recent_added" || parentId == "recent_albums" || parentId == "all_artists" || parentId == "all_albums" || parentId.startsWith("artist_") -> {
                    val styleExtras = Bundle().apply {
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                    }
                    LibraryParams.Builder().setExtras(styleExtras).build()
                }
                else -> params
            }

            return Futures.immediateFuture(
                LibraryResult.ofItemList(ImmutableList.copyOf(items), resultParams)
            )
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>
        ): ListenableFuture<List<MediaItem>> {
            val resolvedItems = mutableListOf<MediaItem>()
            val outputFolderUri = settingsManager.outputFolderUri

            for (mediaItem in mediaItems) {
                when {
                    mediaItem.mediaId.startsWith("album_") -> {
                        val albumId = mediaItem.mediaId.removePrefix("album_").toLongOrNull() ?: continue
                        val tracks = libraryRepository.getTracksForAlbum(albumId, outputFolderUri).first
                        tracks.forEach { track ->
                            resolvedItems.add(AndroidAutoSearchHelper.buildPlayableTrackMediaItem(track))
                        }
                    }
                    mediaItem.mediaId.startsWith("artist_") -> {
                        val artistName = mediaItem.mediaId.removePrefix("artist_")
                        val artist = libraryRepository.getLibrary(outputFolderUri).find { it.name == artistName }
                        artist?.albums?.forEach { album ->
                            val tracks = libraryRepository.getTracksForAlbum(album.id, outputFolderUri).first
                            tracks.forEach { track ->
                                resolvedItems.add(AndroidAutoSearchHelper.buildPlayableTrackMediaItem(track))
                            }
                        }
                    }
                    mediaItem.mediaId.isBlank() && mediaItem.requestMetadata.searchQuery != null -> {
                        val artists = libraryRepository.getLibrary(outputFolderUri)
                        val tracks = AndroidAutoSearchHelper.resolveVoiceSearchTracks(
                            searchQuery = mediaItem.requestMetadata.searchQuery,
                            extras = mediaItem.requestMetadata.extras,
                            artists = artists,
                            libraryRepository = libraryRepository,
                            outputFolderUri = outputFolderUri
                        )
                        tracks.forEach { track ->
                            resolvedItems.add(AndroidAutoSearchHelper.buildPlayableTrackMediaItem(track))
                        }
                    }
                    else -> {
                        val trackId = mediaItem.mediaId.toLongOrNull() ?: continue

                        if (mediaItem.mediaMetadata.title != null) {
                            // Fast path: metadata already populated by PlayerRepository.
                            // Just reattach the URI — skip all database and SAF lookups.
                            val uri = ContentUris.withAppendedId(
                                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, trackId
                            )
                            resolvedItems.add(mediaItem.buildUpon().setUri(uri).build())
                        } else {
                            // Slow path: bare mediaId from Android Auto browsing.
                            // Must look up metadata from the library.
                            val foundTrack = libraryRepository.getTrack(trackId, outputFolderUri)
                            if (foundTrack != null) {
                                resolvedItems.add(AndroidAutoSearchHelper.buildPlayableTrackMediaItem(foundTrack))
                            }
                        }
                    }
                }
            }
            return Futures.immediateFuture(resolvedItems)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onDestroy() {
        pendingRecordJob?.cancel()
        pendingRecordJob = null
        attachSessionPlayerListener(null)
        serviceScope.cancel()

        mediaLibrarySession?.apply {
            release()
            mediaLibrarySession = null
        }
        currentCastPlayer?.apply {
            release()
            currentCastPlayer = null
        }
        player?.apply {
            release()
            player = null
        }
        super.onDestroy()
    }
}
