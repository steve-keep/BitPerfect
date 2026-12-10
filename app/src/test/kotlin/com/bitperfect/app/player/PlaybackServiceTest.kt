package com.bitperfect.app.player

import android.content.ContentUris
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaSession
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.app.library.ArtistInfo
import com.bitperfect.app.library.AlbumInfo
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.collect.ImmutableList
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.launch

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class PlaybackServiceTest {

    private lateinit var playbackService: PlaybackService
    private lateinit var mockLibraryRepository: LibraryRepository

    @Before
    fun setup() {
        // Build the service but do not call create() yet
        val controller = Robolectric.buildService(PlaybackService::class.java)
        playbackService = controller.get()
        mockLibraryRepository = mock(LibraryRepository::class.java)

        // Inject the mock BEFORE onCreate is called to prevent errors inside the real dependencies,
        // but Robolectric might trigger onCreate via create().
        // For Media3 MediaLibraryService, creating multiple sessions in the same process can conflict.
        // We ensure MediaSession.Builder provides unique IDs or we tear down properly.
        val field = PlaybackService::class.java.getDeclaredField("libraryRepository\$delegate")
        field.isAccessible = true
        field.set(playbackService, lazy { mockLibraryRepository })

        controller.create()
    }

    @org.junit.After
    fun tearDown() {
        playbackService.onDestroy()
    }

    @Test
    fun `onAddMediaItems resolves media items using LibraryRepository`() {
        val trackId = 123L
        val albumId = 456L

        val trackInfo = TrackInfo(
            id = trackId,
            title = "Test Track",
            trackNumber = 5,
            durationMs = 3000L,
            discNumber = 1, artist = "Artist", albumTitle = "AlbumTitle", filePath = null, dataPath = null,
            albumId = albumId
        )

        `when`(mockLibraryRepository.getTrack(eq(trackId), any())).thenReturn(trackInfo)

        val innerClass = Class.forName("com.bitperfect.app.player.PlaybackService\$BrowseCallback")
        val constructor = innerClass.getDeclaredConstructors()[0]
        constructor.isAccessible = true
        val callback = constructor.newInstance(playbackService)

        val inputMediaItem = MediaItem.Builder().setMediaId(trackId.toString()).build()

        val onAddMediaItemsMethod = callback::class.java.getDeclaredMethods().first { it.name == "onAddMediaItems" }
        onAddMediaItemsMethod.isAccessible = true

        val controllerInfoClass = MediaSession.ControllerInfo::class.java
        // We can just use allocateInstance via sun.misc.Unsafe to bypass constructor
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafe.javaClass.getDeclaredMethod("allocateInstance", Class::class.java)
        val dummyController = allocateInstance.invoke(unsafe, controllerInfoClass)

        @Suppress("UNCHECKED_CAST")
        val future = onAddMediaItemsMethod.invoke(
            callback,
            mock(MediaSession::class.java),
            dummyController,
            listOf(inputMediaItem)
        ) as ListenableFuture<List<MediaItem>>?

        val resultItems = future?.get()

        assertEquals(1, resultItems?.size)
        val resolvedItem = resultItems?.get(0)
        assertEquals(trackId.toString(), resolvedItem?.mediaId)
        assertEquals("Test Track", resolvedItem?.mediaMetadata?.title)
        assertEquals(5, resolvedItem?.mediaMetadata?.trackNumber)
        val expectedArtUri = Uri.parse("content://media/external/audio/albumart/$albumId")
        assertEquals(expectedArtUri, resolvedItem?.mediaMetadata?.artworkUri)
    }

    @Test
    fun `onAddMediaItems uses fast path when metadata already populated`() {
        val trackId = 123L
        val albumId = 456L

        val inputMediaItem = MediaItem.Builder()
            .setMediaId(trackId.toString())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Fast Path Track")
                    .setArtist("Fast Path Artist")
                    .setAlbumTitle("Fast Path Album")
                    .setTrackNumber(7)
                    .setArtworkUri(Uri.parse("content://media/external/audio/albumart/$albumId"))
                    .build()
            )
            .build()

        val innerClass = Class.forName("com.bitperfect.app.player.PlaybackService\$BrowseCallback")
        val constructor = innerClass.getDeclaredConstructors()[0]
        constructor.isAccessible = true
        val callback = constructor.newInstance(playbackService)

        val onAddMediaItemsMethod = callback::class.java.getDeclaredMethods().first { it.name == "onAddMediaItems" }
        onAddMediaItemsMethod.isAccessible = true

        val controllerInfoClass = MediaSession.ControllerInfo::class.java
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafe.javaClass.getDeclaredMethod("allocateInstance", Class::class.java)
        val dummyController = allocateInstance.invoke(unsafe, controllerInfoClass)

        @Suppress("UNCHECKED_CAST")
        val future = onAddMediaItemsMethod.invoke(
            callback,
            mock(MediaSession::class.java),
            dummyController,
            listOf(inputMediaItem)
        ) as ListenableFuture<List<MediaItem>>?

        val resultItems = future?.get()

        // Verify libraryRepository.getTrack is NEVER called
        org.mockito.Mockito.verify(mockLibraryRepository, org.mockito.Mockito.never()).getTrack(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any())

        assertEquals(1, resultItems?.size)
        val resolvedItem = resultItems?.get(0)
        assertEquals(trackId.toString(), resolvedItem?.mediaId)
        assertEquals("Fast Path Track", resolvedItem?.mediaMetadata?.title)
        assertEquals("Fast Path Artist", resolvedItem?.mediaMetadata?.artist)
        assertEquals("Fast Path Album", resolvedItem?.mediaMetadata?.albumTitle)
        assertEquals(7, resolvedItem?.mediaMetadata?.trackNumber)
        val expectedArtUri = Uri.parse("content://media/external/audio/albumart/$albumId")
        assertEquals(expectedArtUri, resolvedItem?.mediaMetadata?.artworkUri)
        val expectedExternalUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, trackId)
        assertEquals(expectedExternalUri, resolvedItem?.localConfiguration?.uri)
    }

    @Test
    fun `onAddMediaItems resolves album items using LibraryRepository`() {
        val albumId = 456L

        val track1 = TrackInfo(
            id = 1L,
            title = "Track 1",
            trackNumber = 1,
            durationMs = 3000L,
            discNumber = 1, artist = "Artist", albumTitle = "AlbumTitle", filePath = null, dataPath = null,
            albumId = albumId
        )

        val track2 = TrackInfo(
            id = 2L,
            title = "Track 2",
            trackNumber = 2,
            durationMs = 3000L,
            discNumber = 1, artist = "Artist", albumTitle = "AlbumTitle", filePath = null, dataPath = null,
            albumId = albumId
        )

        `when`(mockLibraryRepository.getTracksForAlbum(eq(albumId), any())).thenReturn(Pair(listOf(track1, track2), null))

        val innerClass = Class.forName("com.bitperfect.app.player.PlaybackService\$BrowseCallback")
        val constructor = innerClass.getDeclaredConstructors()[0]
        constructor.isAccessible = true
        val callback = constructor.newInstance(playbackService)

        val inputMediaItem = MediaItem.Builder().setMediaId("album_$albumId").build()

        val onAddMediaItemsMethod = callback::class.java.getDeclaredMethods().first { it.name == "onAddMediaItems" }
        onAddMediaItemsMethod.isAccessible = true

        val controllerInfoClass = MediaSession.ControllerInfo::class.java
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafe.javaClass.getDeclaredMethod("allocateInstance", Class::class.java)
        val dummyController = allocateInstance.invoke(unsafe, controllerInfoClass)

        @Suppress("UNCHECKED_CAST")
        val future = onAddMediaItemsMethod.invoke(
            callback,
            mock(MediaSession::class.java),
            dummyController,
            listOf(inputMediaItem)
        ) as ListenableFuture<List<MediaItem>>?

        val resultItems = future?.get()

        assertEquals(2, resultItems?.size)

        val resolvedItem1 = resultItems?.get(0)
        assertEquals("1", resolvedItem1?.mediaId)
        assertEquals("Track 1", resolvedItem1?.mediaMetadata?.title)

        val resolvedItem2 = resultItems?.get(1)
        assertEquals("2", resolvedItem2?.mediaId)
        assertEquals("Track 2", resolvedItem2?.mediaMetadata?.title)
    }

    @Test
    fun `onGetChildren root returns sorted albums`() {
        val album1 = AlbumInfo(id = 1L, title = "Zebra", artUri = null)
        val album2 = AlbumInfo(id = 2L, title = "Apple", artUri = null)
        val album3 = AlbumInfo(id = 3L, title = "Banana", artUri = null)

        val artist1 = ArtistInfo(id = 100L, name = "Artist B", albums = listOf(album1, album2))
        val artist2 = ArtistInfo(id = 101L, name = "Artist A", albums = listOf(album3))

        // For Kotlin testing with Mockito when the argument might be null
        `when`(mockLibraryRepository.getLibrary(org.mockito.ArgumentMatchers.any())).thenReturn(listOf(artist1, artist2))

        val innerClass = Class.forName("com.bitperfect.app.player.PlaybackService\$BrowseCallback")
        val constructor = innerClass.getDeclaredConstructors()[0]
        constructor.isAccessible = true
        val callback = constructor.newInstance(playbackService)

        val onGetChildrenMethod = callback::class.java.getDeclaredMethods().first { it.name == "onGetChildren" }
        onGetChildrenMethod.isAccessible = true

        val controllerInfoClass = MediaSession.ControllerInfo::class.java
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafe.javaClass.getDeclaredMethod("allocateInstance", Class::class.java)
        val dummyController = allocateInstance.invoke(unsafe, controllerInfoClass)

        // Allocate a dummy session instance without invoking the constructor
        val mediaLibrarySessionClass = MediaLibrarySession::class.java
        val dummySession = allocateInstance.invoke(unsafe, mediaLibrarySessionClass)

        // We can just pass null for the MediaLibrarySession if it's not used in the callback,
        // which it shouldn't be for this test case.
        @Suppress("UNCHECKED_CAST")
        val future = onGetChildrenMethod.invoke(
            callback,
            dummySession,
            dummyController,
            "root",
            0,
            0,
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<ImmutableList<MediaItem>>>?

        val result = future?.get()
        val items = result?.value

        assertEquals(4, items?.size)

        assertEquals("recent_added", items?.get(0)?.mediaId)
        assertEquals("New", items?.get(0)?.mediaMetadata?.title)
        assertEquals(true, items?.get(0)?.mediaMetadata?.isBrowsable)
        assertEquals(false, items?.get(0)?.mediaMetadata?.isPlayable)

        assertEquals("recent_albums", items?.get(1)?.mediaId)
        assertEquals("Recent", items?.get(1)?.mediaMetadata?.title)
        assertEquals(true, items?.get(1)?.mediaMetadata?.isBrowsable)
        assertEquals(false, items?.get(1)?.mediaMetadata?.isPlayable)

        assertEquals("all_artists", items?.get(2)?.mediaId)
        assertEquals("Artists", items?.get(2)?.mediaMetadata?.title)
        assertEquals(true, items?.get(2)?.mediaMetadata?.isBrowsable)
        assertEquals(false, items?.get(2)?.mediaMetadata?.isPlayable)

        assertEquals("all_albums", items?.get(3)?.mediaId)
        assertEquals("All Albums", items?.get(3)?.mediaMetadata?.title)
        assertEquals(true, items?.get(3)?.mediaMetadata?.isBrowsable)
        assertEquals(false, items?.get(3)?.mediaMetadata?.isPlayable)

        @Suppress("UNCHECKED_CAST")
        val futureAllArtists = onGetChildrenMethod.invoke(
            callback,
            dummySession,
            dummyController,
            "all_artists",
            0,
            0,
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<ImmutableList<MediaItem>>>?

        val itemsAllArtists = futureAllArtists?.get()?.value
        assertEquals(2, itemsAllArtists?.size)
        assertEquals("artist_Artist B", itemsAllArtists?.get(0)?.mediaId)
        assertEquals("artist_Artist A", itemsAllArtists?.get(1)?.mediaId)

        @Suppress("UNCHECKED_CAST")
        val futureAllAlbums = onGetChildrenMethod.invoke(
            callback,
            dummySession,
            dummyController,
            "all_albums",
            0,
            0,
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<ImmutableList<MediaItem>>>?

        val resultAllAlbums = futureAllAlbums?.get()
        val itemsAllAlbums = resultAllAlbums?.value

        assertEquals(3, itemsAllAlbums?.size)

        // Sorting should be: Artist A (Banana), Artist B (Apple), Artist B (Zebra)
        assertEquals("album_3", itemsAllAlbums?.get(0)?.mediaId)
        assertEquals("Banana", itemsAllAlbums?.get(0)?.mediaMetadata?.title)
        assertEquals("Artist A", itemsAllAlbums?.get(0)?.mediaMetadata?.subtitle)
        assertEquals(true, itemsAllAlbums?.get(0)?.mediaMetadata?.isBrowsable)
        assertEquals(true, itemsAllAlbums?.get(0)?.mediaMetadata?.isPlayable)

        assertEquals("album_2", itemsAllAlbums?.get(1)?.mediaId)
        assertEquals("Apple", itemsAllAlbums?.get(1)?.mediaMetadata?.title)
        assertEquals("Artist B", itemsAllAlbums?.get(1)?.mediaMetadata?.subtitle)

        assertEquals("album_1", itemsAllAlbums?.get(2)?.mediaId)
        assertEquals("Zebra", itemsAllAlbums?.get(2)?.mediaMetadata?.title)
        assertEquals("Artist B", itemsAllAlbums?.get(2)?.mediaMetadata?.subtitle)
    }

    @Test
    fun `sessionPlayerListener records played track once and notifies PlayerRepository`() = kotlinx.coroutines.runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        com.bitperfect.core.utils.SettingsManager(context).outputFolderUri =
            "content://com.android.externalstorage.documents/tree/primary%3AMusic"

        var recordedCount = 0
        var lastRecordedMediaId: String? = null
        val customRecorder = object : RecentlyPlayedRecorder(context, mockLibraryRepository) {
            override suspend fun record(mediaItem: MediaItem, outputFolderUri: String?): Boolean {
                recordedCount++
                lastRecordedMediaId = mediaItem.mediaId
                return true
            }
        }

        playbackService.recentlyPlayedRecorderOverride = customRecorder
        playbackService.recordRecentlyPlayedDelayMs = 0L

        val app = context as com.bitperfect.app.BitPerfectApplication
        val notifiedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val collectJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            app.playerRepository.onRecentlyPlayedUpdated.collect {
                notifiedCount.incrementAndGet()
            }
        }

        val item1 = MediaItem.Builder().setMediaId("9001").build()
        // Transition occurs before play starts (paused initially), then playback starts
        playbackService.sessionPlayerListener.onMediaItemTransition(
            item1,
            androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        )
        playbackService.sessionPlayerListener.onIsPlayingChanged(true)
        // Second onIsPlayingChanged(true) for the same track transition must not double-record
        playbackService.sessionPlayerListener.onIsPlayingChanged(true)

        // Drain Main looper & background coroutine
        val deadline = System.currentTimeMillis() + 2000L
        while (recordedCount == 0 && System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(20L)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        collectJob.cancel()

        assertEquals(1, recordedCount)
        assertEquals("9001", lastRecordedMediaId)
        assertEquals(1, notifiedCount.get())
    }

    @Test
    fun `onSearch and onGetSearchResult search across artists and albums and notify session`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        com.bitperfect.core.utils.SettingsManager(context).outputFolderUri =
            "content://com.android.externalstorage.documents/tree/primary%3AMusic"

        val album1 = AlbumInfo(id = 10L, title = "Kind of Blue", artUri = Uri.parse("content://media/external/audio/albumart/10"))
        val album2 = AlbumInfo(id = 11L, title = "Sketches of Spain", artUri = Uri.parse("content://media/external/audio/albumart/11"))
        val artist = ArtistInfo(id = 100L, name = "Miles Davis", albums = listOf(album1, album2))

        `when`(mockLibraryRepository.getLibrary(any())).thenReturn(listOf(artist))
        `when`(
            mockLibraryRepository.searchTracks(
                org.mockito.ArgumentMatchers.anyString(),
                any(),
                org.mockito.ArgumentMatchers.anyInt()
            )
        ).thenReturn(emptyList())

        val innerClass = Class.forName("com.bitperfect.app.player.PlaybackService\$BrowseCallback")
        val constructor = innerClass.getDeclaredConstructors()[0]
        constructor.isAccessible = true
        val callback = constructor.newInstance(playbackService)

        val onSearchMethod = callback::class.java.getDeclaredMethods().first { it.name == "onSearch" }
        onSearchMethod.isAccessible = true
        val onGetSearchResultMethod = callback::class.java.getDeclaredMethods().first { it.name == "onGetSearchResult" }
        onGetSearchResultMethod.isAccessible = true

        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafe.javaClass.getDeclaredMethod("allocateInstance", Class::class.java)
        val dummyController = allocateInstance.invoke(unsafe, MediaSession.ControllerInfo::class.java) as MediaSession.ControllerInfo
        val mockSession = mock(MediaLibrarySession::class.java)

        @Suppress("UNCHECKED_CAST")
        val searchFuture = onSearchMethod.invoke(
            callback,
            mockSession,
            dummyController,
            "Miles Davis",
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<Void>>
        searchFuture.get()

        // Must notify Android Auto / MediaLibrarySession of exact search result count (1 artist + 2 albums = 3)
        org.mockito.Mockito.verify(mockSession).notifySearchResultChanged(
            eq(dummyController),
            eq("Miles Davis"),
            eq(3),
            org.mockito.ArgumentMatchers.isNull()
        )

        @Suppress("UNCHECKED_CAST")
        val resultFuture = onGetSearchResultMethod.invoke(
            callback,
            mockSession,
            dummyController,
            "Miles Davis",
            0,
            Int.MAX_VALUE,
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<ImmutableList<MediaItem>>>
        val items = resultFuture.get().value

        assertEquals(3, items?.size)
        assertEquals("artist_Miles Davis", items?.get(0)?.mediaId)
        assertEquals("album_10", items?.get(1)?.mediaId)
        assertEquals("album_11", items?.get(2)?.mediaId)

        // Also search by album title
        @Suppress("UNCHECKED_CAST")
        val albumSearchFuture = onSearchMethod.invoke(
            callback,
            mockSession,
            dummyController,
            "Sketches",
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<Void>>
        albumSearchFuture.get()

        org.mockito.Mockito.verify(mockSession).notifySearchResultChanged(
            eq(dummyController),
            eq("Sketches"),
            eq(1),
            org.mockito.ArgumentMatchers.isNull()
        )

        @Suppress("UNCHECKED_CAST")
        val albumResultFuture = onGetSearchResultMethod.invoke(
            callback,
            mockSession,
            dummyController,
            "Sketches",
            0,
            10,
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<ImmutableList<MediaItem>>>
        val albumItems = albumResultFuture.get().value

        assertEquals(1, albumItems?.size)
        assertEquals("album_11", albumItems?.get(0)?.mediaId)
        assertEquals("Sketches of Spain", albumItems?.get(0)?.mediaMetadata?.title)
        assertEquals("Miles Davis", albumItems?.get(0)?.mediaMetadata?.subtitle)

        // onGetLibraryRoot declares android.media.browse.SEARCH_SUPPORTED = true
        val onGetRootMethod = callback::class.java.getDeclaredMethods().first { it.name == "onGetLibraryRoot" }
        onGetRootMethod.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val rootFuture = onGetRootMethod.invoke(
            callback,
            mockSession,
            dummyController,
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<MediaItem>>
        val rootResult = rootFuture.get()
        assertEquals(
            true,
            rootResult.params?.extras?.getBoolean("android.media.browse.SEARCH_SUPPORTED", false)
        )
    }

    @Test
    fun `onGetChildren album returns tracks and onAddMediaItems resolves voice search`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        com.bitperfect.core.utils.SettingsManager(context).outputFolderUri =
            "content://com.android.externalstorage.documents/tree/primary%3AMusic"

        val album = AlbumInfo(id = 42L, title = "Blue Train", artUri = Uri.parse("content://media/external/audio/albumart/42"))
        val artist = ArtistInfo(id = 7L, name = "John Coltrane", albums = listOf(album))
        val track = TrackInfo(
            id = 701L,
            title = "Blue Train",
            artist = "John Coltrane",
            albumTitle = "Blue Train",
            durationMs = 640_000L,
            trackNumber = 1,
            filePath = null,
            dataPath = null,
            albumId = 42L
        )

        `when`(mockLibraryRepository.getLibrary(any())).thenReturn(listOf(artist))
        `when`(mockLibraryRepository.getTracksForAlbum(eq(42L), any())).thenReturn(listOf(track) to 1)

        val innerClass = Class.forName("com.bitperfect.app.player.PlaybackService\$BrowseCallback")
        val constructor = innerClass.getDeclaredConstructors()[0]
        constructor.isAccessible = true
        val callback = constructor.newInstance(playbackService)

        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafe.javaClass.getDeclaredMethod("allocateInstance", Class::class.java)
        val dummyController = allocateInstance.invoke(unsafe, MediaSession.ControllerInfo::class.java)
        val dummySession = allocateInstance.invoke(unsafe, MediaLibrarySession::class.java)

        val onGetChildrenMethod = callback::class.java.getDeclaredMethods().first { it.name == "onGetChildren" }
        onGetChildrenMethod.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val childrenFuture = onGetChildrenMethod.invoke(
            callback,
            dummySession,
            dummyController,
            "album_42",
            0,
            Int.MAX_VALUE,
            null
        ) as ListenableFuture<androidx.media3.session.LibraryResult<ImmutableList<MediaItem>>>
        val albumTracks = childrenFuture.get().value
        assertEquals(1, albumTracks?.size)
        assertEquals("701", albumTracks?.get(0)?.mediaId)
        assertEquals(true, albumTracks?.get(0)?.mediaMetadata?.isPlayable)
        assertEquals(false, albumTracks?.get(0)?.mediaMetadata?.isBrowsable)

        // Voice search item (empty mediaId with RequestMetadata.searchQuery)
        val voiceItem = MediaItem.Builder()
            .setMediaId("")
            .setRequestMetadata(
                MediaItem.RequestMetadata.Builder()
                    .setSearchQuery("John Coltrane")
                    .build()
            )
            .build()

        val onAddMediaItemsMethod = callback::class.java.getDeclaredMethods().first { it.name == "onAddMediaItems" }
        onAddMediaItemsMethod.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val resolvedFuture = onAddMediaItemsMethod.invoke(
            callback,
            mock(MediaSession::class.java),
            dummyController,
            listOf(voiceItem)
        ) as ListenableFuture<List<MediaItem>>
        val resolved = resolvedFuture.get()
        assertEquals(1, resolved.size)
        assertEquals("701", resolved[0].mediaId)
    }

    @Test
    fun `applyRoutingState swaps MediaLibrarySession to WiimCastPlayer and restores ExoPlayer on revert`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val transport = object : com.bitperfect.app.output.WiimOutputController.RemoteHttpTransport {
            override fun get(url: String, connectTimeoutMs: Int, readTimeoutMs: Int) = 200 to "{}"
            override fun postSoap(url: String, soapAction: String, envelope: String) = 200 to "<ok/>"
        }
        val wifiDevice = com.bitperfect.core.output.OutputDevice.Upnp("u-svc", "Lounge WiiM", "192.168.1.40")
        val controller = com.bitperfect.app.output.WiimOutputController(context, wifiDevice, transport = transport)
        val castPlayer = com.bitperfect.app.output.WiimCastPlayer(controller, emptyList())
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        val sessionField = PlaybackService::class.java.getDeclaredField("mediaLibrarySession")
        sessionField.isAccessible = true
        val session = sessionField.get(playbackService) as MediaLibrarySession

        val applyMethod = PlaybackService::class.java.getDeclaredMethod(
            "applyRoutingState",
            com.bitperfect.app.output.PlaybackRoutingState::class.java
        )
        applyMethod.isAccessible = true

        // 1. Switch session to WiimCastPlayer
        applyMethod.invoke(
            playbackService,
            com.bitperfect.app.output.PlaybackRoutingState(
                targetDevice = wifiDevice,
                castPlayer = castPlayer,
                generation = 1L
            )
        )
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(castPlayer, session.player)

        // 2. Revert to ThisPhone paused with snapshot
        val snapshot = com.bitperfect.core.output.PlaybackSnapshot(
            tracks = emptyList(),
            currentIndex = 0,
            positionMs = 0L,
            isPlaying = false,
            shuffleModeEnabled = true,
            repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
        )
        applyMethod.invoke(
            playbackService,
            com.bitperfect.app.output.PlaybackRoutingState(
                targetDevice = com.bitperfect.core.output.OutputDevice.ThisPhone,
                castPlayer = null,
                useUsbAudioSink = false,
                pauseOnSwitch = true,
                snapshot = snapshot,
                generation = 2L
            )
        )
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        org.junit.Assert.assertTrue(session.player is androidx.media3.exoplayer.ExoPlayer)
        assertEquals(true, session.player.shuffleModeEnabled)
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ALL, session.player.repeatMode)
        assertEquals(false, session.player.playWhenReady)
    }
}
