package com.bitperfect.app.player

import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import com.bitperfect.app.library.AlbumInfo
import com.bitperfect.app.library.ArtistInfo
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.core.output.TrackInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AndroidAutoSearchHelperTest {

    private val darkSide = AlbumInfo(10L, "The Dark Side of the Moon", Uri.parse("content://media/external/audio/albumart/10"))
    private val wishYou = AlbumInfo(11L, "Wish You Were Here", Uri.parse("content://media/external/audio/albumart/11"))
    private val kindOfBlue = AlbumInfo(20L, "Kind of Blue", Uri.parse("content://media/external/audio/albumart/20"))

    private val pinkFloyd = ArtistInfo(1L, "Pink Floyd", listOf(darkSide, wishYou))
    private val milesDavis = ArtistInfo(2L, "Miles Davis", listOf(kindOfBlue))
    private val libraryArtists = listOf(pinkFloyd, milesDavis)

    private val sampleTracks = listOf(
        TrackInfo(101L, "Time", "Pink Floyd", "The Dark Side of the Moon", 413_000L, 4, null, null, 10L),
        TrackInfo(201L, "So What", "Miles Davis", "Kind of Blue", 544_000L, 1, null, null, 20L)
    )

    @Test
    fun `searchMediaItems returns artist and artist albums when querying artist name`() {
        val results = AndroidAutoSearchHelper.searchMediaItems(
            query = "pink floyd",
            artists = libraryArtists,
            artistThumbnailProvider = { if (it == "Pink Floyd") "https://example.com/pf.jpg" else null }
        )

        assertEquals(3, results.size)

        val artistItem = results[0]
        assertEquals("artist_Pink Floyd", artistItem.mediaId)
        assertEquals("Pink Floyd", artistItem.mediaMetadata.title)
        assertEquals(true, artistItem.mediaMetadata.isBrowsable)
        assertEquals(false, artistItem.mediaMetadata.isPlayable)
        assertEquals(MediaMetadata.MEDIA_TYPE_ARTIST, artistItem.mediaMetadata.mediaType)
        assertEquals(Uri.parse("https://example.com/pf.jpg"), artistItem.mediaMetadata.artworkUri)
        assertEquals("Artists", artistItem.mediaMetadata.extras?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE))
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            artistItem.mediaMetadata.extras?.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM)
        )

        val albumIds = results.drop(1).map { it.mediaId }.toSet()
        assertEquals(setOf("album_10", "album_11"), albumIds)
        assertEquals("Albums", results[1].mediaMetadata.extras?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE))
        assertEquals("Pink Floyd", results[1].mediaMetadata.subtitle)
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            results[1].mediaMetadata.extras?.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM)
        )
    }

    @Test
    fun `searchMediaItems matches album title and multi-word artist plus album queries`() {
        val byAlbum = AndroidAutoSearchHelper.searchMediaItems(
            query = "kind of blue",
            artists = libraryArtists
        )
        assertEquals(1, byAlbum.size)
        assertEquals("album_20", byAlbum[0].mediaId)
        assertEquals("Kind of Blue", byAlbum[0].mediaMetadata.title)
        assertEquals("Miles Davis", byAlbum[0].mediaMetadata.subtitle)

        val byCombined = AndroidAutoSearchHelper.searchMediaItems(
            query = "miles blue",
            artists = libraryArtists
        )
        assertEquals(1, byCombined.size)
        assertEquals("album_20", byCombined[0].mediaId)
    }

    @Test
    fun `searchMediaItems returns only artists and albums, ignores blank queries, and falls back for invalid artist thumbnails`() {
        assertEquals(emptyList<Any>(), AndroidAutoSearchHelper.searchMediaItems("   ", libraryArtists))

        // Song-only query ("So What") does not return individual tracks in Android Auto search
        val songOnlyResults = AndroidAutoSearchHelper.searchMediaItems(
            query = "So What",
            artists = libraryArtists
        )
        assertTrue(songOnlyResults.isEmpty())

        // Invalid "null" thumbnail falls back to first album art URI
        val artistWithInvalidThumb = AndroidAutoSearchHelper.searchMediaItems(
            query = "Miles Davis",
            artists = libraryArtists,
            artistThumbnailProvider = { "null" }
        )
        assertEquals(2, artistWithInvalidThumb.size)
        assertEquals("artist_Miles Davis", artistWithInvalidThumb[0].mediaId)
        assertEquals(kindOfBlue.artUri, artistWithInvalidThumb[0].mediaMetadata.artworkUri)
        assertEquals("album_20", artistWithInvalidThumb[1].mediaId)
    }

    @Test
    fun `resolveVoiceSearchTracks resolves album, artist, track, and empty query fallback`() {
        val mockRepo = mock(LibraryRepository::class.java)
        val darkSideTracks = listOf(sampleTracks[0])
        val kindOfBlueTracks = listOf(sampleTracks[1])

        `when`(mockRepo.getTracksForAlbum(eq(10L), any())).thenReturn(darkSideTracks to 1)
        `when`(mockRepo.getTracksForAlbum(eq(11L), any())).thenReturn(emptyList<TrackInfo>() to 0)
        `when`(mockRepo.getTracksForAlbum(eq(20L), any())).thenReturn(kindOfBlueTracks to 1)
        `when`(mockRepo.getRecentlyPlayedAlbums(any(), eq(1))).thenReturn(listOf(milesDavis to kindOfBlue))
        `when`(mockRepo.searchTracks(eqString("Time"), any(), anyInt())).thenReturn(darkSideTracks)

        // Album voice focus
        val albumExtras = Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE)
            putString(MediaStore.EXTRA_MEDIA_ALBUM, "Dark Side of the Moon")
            putString(MediaStore.EXTRA_MEDIA_ARTIST, "Pink Floyd")
        }
        val albumResult = AndroidAutoSearchHelper.resolveVoiceSearchTracks(
            searchQuery = "Dark Side of the Moon",
            extras = albumExtras,
            artists = libraryArtists,
            libraryRepository = mockRepo,
            outputFolderUri = "content://tree/music"
        )
        assertEquals(darkSideTracks, albumResult)

        // Artist voice focus
        val artistExtras = Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
            putString(MediaStore.EXTRA_MEDIA_ARTIST, "Miles Davis")
        }
        val artistResult = AndroidAutoSearchHelper.resolveVoiceSearchTracks(
            searchQuery = "Miles Davis",
            extras = artistExtras,
            artists = libraryArtists,
            libraryRepository = mockRepo,
            outputFolderUri = "content://tree/music"
        )
        assertEquals(kindOfBlueTracks, artistResult)

        // Track fallback
        val trackResult = AndroidAutoSearchHelper.resolveVoiceSearchTracks(
            searchQuery = "Time",
            extras = null,
            artists = libraryArtists,
            libraryRepository = mockRepo,
            outputFolderUri = "content://tree/music"
        )
        assertTrue(trackResult.any { it.id == 101L })

        // Empty voice query ("Play music") falls back to recently played album
        val emptyResult = AndroidAutoSearchHelper.resolveVoiceSearchTracks(
            searchQuery = "",
            extras = Bundle(),
            artists = libraryArtists,
            libraryRepository = mockRepo,
            outputFolderUri = "content://tree/music"
        )
        assertEquals(kindOfBlueTracks, emptyResult)
    }

    private fun eqString(value: String): String {
        eq(value)
        return value
    }
}
