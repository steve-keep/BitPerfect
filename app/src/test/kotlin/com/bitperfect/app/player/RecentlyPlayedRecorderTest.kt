package com.bitperfect.app.player

import android.content.Context
import androidx.media3.common.MediaItem
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.app.output.SpeakerType
import com.bitperfect.app.output.SpeakerTypeProvider
import com.bitperfect.core.output.TrackInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class RecentlyPlayedRecorderTest {

    @Test
    fun `record writes full JSON line including android_auto speaker type and FLAC tags`() = runBlocking {
        val context = mock(Context::class.java)
        val libraryRepository = mock(LibraryRepository::class.java)
        val speakerProvider = mock(SpeakerTypeProvider::class.java)
        `when`(speakerProvider.getCurrentType()).thenReturn(SpeakerType.ANDROID_AUTO)

        val folderUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val track = TrackInfo(
            id = 42L,
            title = "Smells Like Teen Spirit",
            artist = "Nirvana",
            albumTitle = "Nevermind",
            durationMs = 301_000L,
            trackNumber = 1,
            filePath = null,
            dataPath = null,
            albumId = 777L,
            discNumber = 1,
            isAccurateRipVerified = true
        )
        `when`(libraryRepository.getTrack(42L, folderUri)).thenReturn(track)
        `when`(libraryRepository.getTrackFlacTags(42L)).thenReturn(
            mapOf(
                "BPM" to "117",
                "GENRE" to "Grunge",
                "STYLE" to "Alternative Rock",
                "DATE" to "1991",
                "ALBUMARTIST" to "Nirvana"
            )
        )

        val writtenLines = mutableListOf<String>()
        val recorder = RecentlyPlayedRecorder(
            context = context,
            libraryRepository = libraryRepository,
            speakerTypeProviderProvider = { speakerProvider },
            clockMs = { 1_796_000_000_000L },
            appendJsonLine = { uri, line ->
                assertEquals(folderUri, uri)
                writtenLines.add(line)
                true
            }
        )

        val item = MediaItem.Builder().setMediaId("42").build()
        val result = recorder.record(item, folderUri)

        assertTrue(result)
        assertEquals(1, writtenLines.size)
        assertTrue(writtenLines[0].endsWith("\n"))
        val json = JSONObject(writtenLines[0].trim())
        assertEquals(1_796_000_000_000L, json.getLong("timestamp"))
        assertEquals("android_auto", json.getString("speakerType"))
        assertEquals(777L, json.getLong("albumId"))
        assertEquals("Nevermind", json.getString("albumTitle"))
        assertEquals("Nirvana", json.getString("artist"))
        assertEquals(42L, json.getLong("trackId"))
        assertEquals("Smells Like Teen Spirit", json.getString("trackTitle"))
        assertEquals(1, json.getInt("trackNumber"))
        assertEquals(true, json.getBoolean("accurateRipVerified"))
        assertEquals("Grunge", json.getString("genre"))
        assertEquals("1991", json.getString("year"))
        assertEquals(117.0, json.getDouble("bpm"), 0.01)
    }

    @Test
    fun `record ignores invalid mediaId blank folderUri missing track or missing albumId`() = runBlocking {
        val context = mock(Context::class.java)
        val libraryRepository = mock(LibraryRepository::class.java)
        val folderUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val written = mutableListOf<String>()

        `when`(libraryRepository.getTrack(10L, folderUri)).thenReturn(null)
        `when`(libraryRepository.getTrack(11L, folderUri)).thenReturn(
            TrackInfo(
                id = 11L,
                title = "Orphan",
                artist = "Unknown",
                albumTitle = "",
                durationMs = 1000L,
                trackNumber = 1,
                filePath = null,
                dataPath = null,
                albumId = -1L
            )
        )

        val recorder = RecentlyPlayedRecorder(
            context = context,
            libraryRepository = libraryRepository,
            appendJsonLine = { _, line ->
                written.add(line)
                true
            }
        )

        assertFalse(recorder.record(MediaItem.Builder().setMediaId("album_5").build(), folderUri))
        assertFalse(recorder.record(MediaItem.Builder().setMediaId("10").build(), null))
        assertFalse(recorder.record(MediaItem.Builder().setMediaId("10").build(), "   "))
        assertFalse(recorder.record(MediaItem.Builder().setMediaId("10").build(), folderUri))
        assertFalse(recorder.record(MediaItem.Builder().setMediaId("11").build(), folderUri))
        assertTrue(written.isEmpty())
    }
}
