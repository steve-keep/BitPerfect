package com.bitperfect.app.library

import android.content.Context
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import android.provider.DocumentsContract

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryRepositoryTest {

    private lateinit var context: Context
    private lateinit var repository: LibraryRepository
    private lateinit var tempDir: File

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        repository = LibraryRepository(context)
        tempDir = File(context.cacheDir, "test_library_dir")
        tempDir.mkdirs()
    }

    @Test
    fun getListeningStatistics_noUri_returnsNull() {
        val stats = repository.getListeningStatistics(null)
        assertNull(stats)
    }

    // Since it's tricky to mock DocumentFile from tree URI fully in Robolectric without heavy
    // ContentProvider shadowing, we will rely on the fact that if recently-played.jsonl doesn't exist,
    // it returns null or empty stats.

    // We can test the stats logic by doing a small hack or focusing on the pure logic.
    // Given the complexity of DocumentsProvider, let's just make sure it returns null when dir doesn't exist.
    @Test
    fun getListeningStatistics_invalidUri_returnsNull() {
        val stats = repository.getListeningStatistics("content://com.android.externalstorage.documents/tree/primary%3AMusic")
        assertNull(stats)
    }


    @Test
    fun escapeSqlLike_escapesSpecialCharactersCorrectly() {
        val input = "Music\\Album_Name%100"
        val expected = "Music\\\\Album\\_Name\\%100"
        val actual = repository.escapeSqlLike(input)
        assertEquals(expected, actual)
    }

    @Test
    fun escapeSqlLike_noSpecialCharacters_returnsSameString() {
        val input = "Music/Normal/Path"
        val actual = repository.escapeSqlLike(input)
        assertEquals(input, actual)
    }

    @Test
    fun parseAndResolveAlbumLog_resolvesStaleAlbumIdsFromAnotherPhoneByArtistAndTitle() {
        val newAlbum1 = AlbumInfo(9001L, "Dark Side of the Moon", Uri.parse("content://media/external/audio/albumart/9001"))
        val newAlbum2 = AlbumInfo(9002L, "OK Computer", Uri.parse("content://media/external/audio/albumart/9002"))
        val newAlbum3 = AlbumInfo(9003L, "Kid A", Uri.parse("content://media/external/audio/albumart/9003"))
        val library = listOf(
            ArtistInfo(101L, "Pink Floyd", listOf(newAlbum1)),
            ArtistInfo(102L, "Radiohead", listOf(newAlbum2, newAlbum3))
        )

        // Old phone albumIds (111, 222, 333) do not match new phone MediaStore IDs (9001, 9002, 9003)
        val jsonl = """
            {"albumId":111,"albumTitle":"Dark Side of the Moon","artist":"Pink Floyd"}
            {"albumId":222,"albumTitle":"ok computer","artist":"Radiohead Feat. Guest","albumArtist":"radiohead"}
            {"albumId":999,"albumTitle":"Deleted Album","artist":"Nobody"}
            {"albumId":333,"albumTitle":"Kid A","artist":"Radiohead"}
            {"albumId":9001,"albumTitle":"Dark Side of the Moon","artist":"Pink Floyd"}
        """.trimIndent()

        val result = repository.parseAndResolveAlbumLog(jsonl.byteInputStream(), library, limit = 10)

        assertEquals(3, result.size)
        // Re-played Dark Side (old ID 111 + new ID 9001) deduplicates and moves to most-recent (index 0)
        assertEquals(9001L, result[0].second.id)
        assertEquals("Pink Floyd", result[0].first.name)
        assertEquals(9003L, result[1].second.id)
        assertEquals(9002L, result[2].second.id)
        assertEquals(newAlbum2.artUri, result[2].second.artUri)
    }

    @Test
    fun parseAndResolveAlbumLog_respectsLimitAndHandlesMissingAlbumIdField() {
        val album1 = AlbumInfo(501L, "Album One", Uri.parse("content://media/external/audio/albumart/501"))
        val album2 = AlbumInfo(502L, "Album Two", Uri.parse("content://media/external/audio/albumart/502"))
        val album3 = AlbumInfo(503L, "Album Three", Uri.parse("content://media/external/audio/albumart/503"))
        val library = listOf(ArtistInfo(1L, "Artist", listOf(album1, album2, album3)))

        val jsonl = """
            {"albumTitle":"Album One","artist":"Artist"}
            {"albumTitle":"Album Two","artist":"Artist"}
            {"albumTitle":"Album Three","artist":"Artist"}
        """.trimIndent()

        val result = repository.parseAndResolveAlbumLog(jsonl.byteInputStream(), library, limit = 2)

        assertEquals(2, result.size)
        assertEquals(503L, result[0].second.id)
        assertEquals(502L, result[1].second.id)
    }

    @Test
    fun getRecentlyPlayedAndLatestAlbums_returnEmptyForNullOrInvalidUri() {
        assertEquals(emptyList<Pair<ArtistInfo, AlbumInfo>>(), repository.getRecentlyPlayedAlbums(null))
        assertEquals(emptyList<Pair<ArtistInfo, AlbumInfo>>(), repository.getLatestRippedAlbums(null))
        assertEquals(
            emptyList<Pair<ArtistInfo, AlbumInfo>>(),
            repository.getRecentlyPlayedAlbums("content://com.android.externalstorage.documents/tree/primary%3AMusic")
        )
        assertEquals(
            emptyList<Pair<ArtistInfo, AlbumInfo>>(),
            repository.getLatestRippedAlbums("content://com.android.externalstorage.documents/tree/primary%3AMusic")
        )
    }
}
