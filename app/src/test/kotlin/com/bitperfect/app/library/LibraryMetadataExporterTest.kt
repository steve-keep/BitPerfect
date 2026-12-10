package com.bitperfect.app.library

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.bitperfect.app.output.OutputRepository
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.app.ui.AppViewModel
import com.bitperfect.core.output.TrackInfo
import com.bitperfect.core.utils.SettingsManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito.any
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.anyString
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryMetadataExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var application: android.app.Application

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        SettingsManager(application).outputFolderUri = null
    }

    @Test
    fun `exportToDeviceDownloads returns null when library is empty and does not write`() {
        val mockRepo = mock(LibraryRepository::class.java)
        `when`(mockRepo.getLibrary(null)).thenReturn(emptyList())

        var writeCalled = false
        val writer = DownloadsFileWriter { _, _, _ ->
            writeCalled = true
            Uri.parse("content://downloads/public_downloads/1")
        }

        val exporter = LibraryMetadataExporter(
            context = application,
            libraryRepository = mockRepo,
            downloadsWriter = writer
        )

        val result = exporter.exportToDeviceDownloads(null, previewSampleData = null)
        assertNull(result)
        assertFalse(writeCalled)
    }

    @Test
    fun `exportToDeviceDownloads aggregates full artist album track FLAC AccurateRip and play metadata`() {
        val rootDir = tempFolder.newFolder("CDPocket")
        val artistDir = File(rootDir, "Miles Davis").apply { mkdirs() }
        val albumDir = File(artistDir, "Kind of Blue").apply { mkdirs() }
        val trackFile = File(albumDir, "01 - So What.flac").apply { writeText("flac-placeholder") }

        File(rootDir, "artists.json").writeText(
            """
            {
              "Miles Davis": {
                "styles": ["modal jazz", "cool jazz"],
                "mood": "reflective"
              }
            }
            """.trimIndent()
        )
        File(artistDir, "artist.json").writeText(
            """
            {
              "artists": [
                {
                  "strArtist": "Miles Davis",
                  "strGenre": "Jazz",
                  "strStyle": "Hard Bop",
                  "strCountry": "United States",
                  "intFormedYear": "1944",
                  "strMusicBrainzID": "561d854a-6a28-4aa7-8c99-323e6ce46c2a",
                  "strBiography": "American jazz trumpeter and bandleader.",
                  "strArtistThumb": "https://example.com/miles.jpg"
                }
              ]
            }
            """.trimIndent()
        )
        File(albumDir, "CDPocket.jsonl").writeText(
            """
            {"disc":1,"track":1,"totalTracks":5,"accurateRip":{"isVerified":true,"checksumMatched":true,"matchedVersion":2,"confidence":42,"inDatabase":true,"checksumV1":"0x12345678","checksumV2":"0xABCDEF01"}}
            """.trimIndent() + "\n"
        )
        File(rootDir, "new-releases.jsonl").writeText(
            """
            {"timestamp":1700000000000,"albumId":101,"albumTitle":"Kind of Blue","artist":"Miles Davis","albumArtist":"Miles Davis","genre":"Jazz","year":"1959","mbAlbumId":"mb-album-101","tags":["Modal Jazz","Jazz"]}
            """.trimIndent() + "\n"
        )
        File(rootDir, "recently-played.jsonl").writeText(
            """
            {"timestamp":1700005000000,"durationMs":562000,"artist":"Miles Davis","albumId":101,"albumTitle":"Kind of Blue","trackId":1001,"trackTitle":"So What","trackNumber":1,"speakerType":"usb_dac","bpm":136.0,"initialKey":"Dm"}
            {"timestamp":1700010000000,"durationMs":562000,"artist":"Miles Davis","albumId":101,"albumTitle":"Kind of Blue","trackId":1001,"trackTitle":"So What","trackNumber":1,"speakerType":"wifi"}
            """.trimIndent() + "\n"
        )

        val folderUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val albumInfo = AlbumInfo(101L, "Kind of Blue", Uri.parse("content://media/external/audio/albumart/101"))
        val artistInfo = ArtistInfo(1L, "Miles Davis", listOf(albumInfo))
        val trackInfo = TrackInfo(
            id = 1001L,
            title = "So What",
            artist = "Miles Davis",
            albumTitle = "Kind of Blue",
            durationMs = 562000L,
            trackNumber = 1,
            filePath = trackFile.absolutePath,
            dataPath = trackFile.absolutePath,
            albumId = 101L,
            discNumber = 1,
            isAccurateRipVerified = true
        )

        val mockRepo = mock(LibraryRepository::class.java)
        `when`(mockRepo.getLibrary(folderUri)).thenReturn(listOf(artistInfo))
        `when`(mockRepo.getTracksForAlbum(101L, folderUri)).thenReturn(listOf(trackInfo) to 5)
        `when`(mockRepo.readFlacFileMetadata(trackFile.absolutePath)).thenReturn(
            FlacFileMetadata(
                tags = mapOf(
                    "TITLE" to "So What",
                    "ARTIST" to "Miles Davis",
                    "ALBUM" to "Kind of Blue",
                    "ALBUMARTIST" to "Miles Davis",
                    "DATE" to "1959",
                    "GENRE" to "Jazz",
                    "LABEL" to "Columbia",
                    "COMPOSER" to "Miles Davis",
                    "MUSICBRAINZ_ALBUMID" to "mb-album-101"
                ),
                format = "FLAC 16 bits",
                bitsPerSample = 16,
                sampleRateHz = 44100,
                bitrateKbps = "850"
            )
        )

        var capturedFileName: String? = null
        var capturedMimeType: String? = null
        var capturedBytes: ByteArray? = null
        val savedUri = Uri.parse("content://media/external/downloads/99")

        val exporter = LibraryMetadataExporter(
            context = application,
            libraryRepository = mockRepo,
            downloadsWriter = DownloadsFileWriter { fileName, mimeType, content ->
                capturedFileName = fileName
                capturedMimeType = mimeType
                capturedBytes = content
                savedUri
            },
            clockMs = { 1765363200000L },
            treeDirectoryResolver = { DocumentFile.fromFile(rootDir) }
        )

        val result = exporter.exportToDeviceDownloads(folderUri)
        assertNotNull(result)
        assertEquals(savedUri, result!!.savedUri)
        assertEquals(1, result.artistCount)
        assertEquals(1, result.albumCount)
        assertEquals(1, result.trackCount)
        assertEquals("cdpocket-library-metadata-20251210-104000.json", capturedFileName)
        assertEquals("application/json", capturedMimeType)

        val rootJson = JSONObject(String(capturedBytes!!, Charsets.UTF_8))
        assertEquals(LibraryMetadataExporter.SCHEMA_VERSION, rootJson.getString("schema"))
        assertEquals("CDPocket", rootJson.getString("app"))
        assertFalse(rootJson.getBoolean("isSampleLibrary"))

        val summary = rootJson.getJSONObject("summary")
        assertEquals(1, summary.getInt("totalArtists"))
        assertEquals(1, summary.getInt("totalAlbums"))
        assertEquals(1, summary.getInt("totalTracks"))
        assertEquals(562000L, summary.getLong("totalDurationMs"))
        assertEquals(1, summary.getInt("verifiedTracks"))
        assertEquals(2, summary.getInt("totalPlays"))
        assertEquals(1124000L, summary.getLong("totalListeningTimeMs"))

        val artistJson = rootJson.getJSONArray("artists").getJSONObject(0)
        assertEquals("Miles Davis", artistJson.getString("name"))
        assertEquals("reflective", artistJson.getString("mood"))
        assertEquals("United States", artistJson.getString("country"))
        assertEquals("1944", artistJson.getString("formedYear"))
        assertEquals("American jazz trumpeter and bandleader.", artistJson.getString("biography"))
        assertEquals(2, artistJson.getInt("playCount"))
        val stylesList = (0 until artistJson.getJSONArray("styles").length()).map {
            artistJson.getJSONArray("styles").getString(it)
        }
        assertTrue(stylesList.containsAll(listOf("modal jazz", "cool jazz", "hard bop", "jazz")))

        val albumJson = artistJson.getJSONArray("albums").getJSONObject(0)
        assertEquals("Kind of Blue", albumJson.getString("title"))
        assertEquals("1959", albumJson.getString("year"))
        assertEquals("Jazz", albumJson.getString("genre"))
        assertEquals("Columbia", albumJson.getString("label"))
        assertEquals(5, albumJson.getInt("expectedTrackCount"))
        assertEquals(2, albumJson.getInt("playCount"))
        assertTrue(albumJson.has("addedAt"))

        val trackJson = albumJson.getJSONArray("tracks").getJSONObject(0)
        assertEquals("So What", trackJson.getString("title"))
        assertEquals(1, trackJson.getInt("trackNumber"))
        assertEquals(2, trackJson.getInt("playCount"))
        assertEquals("Dm", trackJson.getString("initialKey"))
        assertEquals(136.0, trackJson.getDouble("bpm"), 0.01)

        val audioFormat = trackJson.getJSONObject("audioFormat")
        assertEquals(16, audioFormat.getInt("bitsPerSample"))
        assertEquals(44100, audioFormat.getInt("sampleRateHz"))

        val accurateRip = trackJson.getJSONObject("accurateRip")
        assertTrue(accurateRip.getBoolean("isVerified"))
        assertEquals(42, accurateRip.getInt("confidence"))
        assertEquals("0xABCDEF01", accurateRip.getString("checksumV2"))

        val tags = trackJson.getJSONObject("tags")
        assertEquals("Miles Davis", tags.getString("COMPOSER"))
        assertEquals("1959", tags.getString("DATE"))
        verify(mockRepo).getCachedArtistMetadata("Miles Davis", null)
        verify(mockRepo, never()).getCachedArtistMetadata("Miles Davis", folderUri)
    }

    @Test
    fun `exportToDeviceDownloads exports preview sample library when real library is empty`() {
        val mockRepo = mock(LibraryRepository::class.java)
        `when`(mockRepo.getLibrary(null)).thenReturn(emptyList())
        val sampleData = PreviewSampleLibrary.build(application)

        var capturedBytes: ByteArray? = null
        val exporter = LibraryMetadataExporter(
            context = application,
            libraryRepository = mockRepo,
            downloadsWriter = DownloadsFileWriter { _, _, content ->
                capturedBytes = content
                Uri.parse("content://downloads/public_downloads/7")
            }
        )

        val result = exporter.exportToDeviceDownloads(null, previewSampleData = sampleData)
        assertNotNull(result)
        assertEquals(sampleData.artists.size, result!!.artistCount)
        assertEquals(sampleData.totalTracks, result.trackCount)

        val rootJson = JSONObject(String(capturedBytes!!, Charsets.UTF_8))
        assertTrue(rootJson.getBoolean("isSampleLibrary"))
        assertEquals(sampleData.artists.size, rootJson.getJSONArray("artists").length())
        val firstArtist = rootJson.getJSONArray("artists").getJSONObject(0)
        assertTrue(firstArtist.getString("biography").isNotBlank())
        verify(mockRepo, never()).getTrackFlacTags(anyLong())
        verify(mockRepo, never()).readFlacFileMetadata(anyString())
    }

    @Test
    fun `MediaStoreDownloadsWriter inserts writes and publishes file in Downloads`() {
        val mockResolver = mock(ContentResolver::class.java)
        val mockContext = mock(android.content.Context::class.java)
        `when`(mockContext.contentResolver).thenReturn(mockResolver)

        val expectedUri = Uri.parse("content://media/external/downloads/123")
        val outStream = ByteArrayOutputStream()
        `when`(mockResolver.insert(eq(MediaStore.Downloads.EXTERNAL_CONTENT_URI), any(ContentValues::class.java)))
            .thenReturn(expectedUri)
        `when`(mockResolver.openOutputStream(expectedUri)).thenReturn(outStream)

        val payload = "{\"schema\":\"v1\"}".toByteArray(Charsets.UTF_8)
        val writer = MediaStoreDownloadsWriter(mockContext)
        val actualUri = writer.writeToDownloads("cdpocket-library-metadata.json", "application/json", payload)

        assertEquals(expectedUri, actualUri)
        assertEquals("{\"schema\":\"v1\"}", outStream.toString(Charsets.UTF_8.name()))
        verify(mockResolver).update(eq(expectedUri), any(ContentValues::class.java), eq(null), eq(null))
        verify(mockResolver, never()).delete(eq(expectedUri), eq(null), eq(null))
    }

    @Test
    fun `AppViewModel exportLibraryMetadata updates state to Success and emits uiEvent`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val mockPlayer = mock(PlayerRepository::class.java)
        `when`(mockPlayer.isPlaying).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(false))
        `when`(mockPlayer.currentMediaId).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.currentIndex).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(0))
        `when`(mockPlayer.currentTimeline).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(emptyList()))
        `when`(mockPlayer.currentTrackTitle).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.currentTrackArtist).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.currentAlbumArtUri).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.positionMs).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(0L))
        `when`(mockPlayer.onRecentlyPlayedUpdated).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())

        val mockLibraryRepo = mock(LibraryRepository::class.java)
        `when`(mockLibraryRepo.getLibrary(null)).thenReturn(emptyList())
        `when`(mockLibraryRepo.onLibraryUpdated).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())

        val mockExporter = mock(LibraryMetadataExporter::class.java)
        val expectedResult = LibraryMetadataExportResult(
            fileName = "cdpocket-library-metadata-20251210-104000.json",
            savedUri = Uri.parse("content://media/external/downloads/55"),
            artistCount = 4,
            albumCount = 9,
            trackCount = 82
        )
        `when`(mockExporter.exportToDeviceDownloads(null, null)).thenReturn(expectedResult)

        val viewModel = AppViewModel(
            application = application,
            playerRepository = mockPlayer,
            outputRepository = com.bitperfect.app.ui.fakeOutputRepository(application, mockPlayer),
            libraryRepository = mockLibraryRepo,
            ioDispatcher = dispatcher,
            enablePreviewSampleLibrary = false,
            libraryMetadataExporter = mockExporter
        )

        val eventDeferred = async { viewModel.uiEvent.first() }
        viewModel.exportLibraryMetadata()
        advanceUntilIdle()

        val state = viewModel.libraryExportState.value
        assertTrue(state is LibraryMetadataExportState.Success)
        val success = state as LibraryMetadataExportState.Success
        assertEquals("cdpocket-library-metadata-20251210-104000.json", success.fileName)
        assertEquals(82, success.trackCount)

        val message = eventDeferred.await()
        assertTrue(message.contains("cdpocket-library-metadata-20251210-104000.json"))
    }

    @Test
    fun `MediaStoreDownloadsWriter returns written uri even when publish update throws`() {
        val mockResolver = mock(ContentResolver::class.java)
        val mockContext = mock(android.content.Context::class.java)
        `when`(mockContext.contentResolver).thenReturn(mockResolver)

        val expectedUri = Uri.parse("content://media/external/downloads/124")
        val outStream = ByteArrayOutputStream()
        `when`(mockResolver.insert(eq(MediaStore.Downloads.EXTERNAL_CONTENT_URI), any(ContentValues::class.java)))
            .thenReturn(expectedUri)
        `when`(mockResolver.openOutputStream(expectedUri)).thenReturn(outStream)
        `when`(mockResolver.update(eq(expectedUri), any(ContentValues::class.java), eq(null), eq(null)))
            .thenThrow(IllegalStateException("Provider quirk"))

        val payload = "{\"ok\":true}".toByteArray(Charsets.UTF_8)
        val writer = MediaStoreDownloadsWriter(mockContext)
        val actualUri = writer.writeToDownloads("cdpocket-library-metadata.json", "application/json", payload)

        assertEquals(expectedUri, actualUri)
        verify(mockResolver, never()).delete(eq(expectedUri), eq(null), eq(null))
    }

    @Test
    fun `AppViewModel exportLibraryMetadata catches OutOfMemoryError transitions to Error and allows retry`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val mockPlayer = createBasicMockPlayer()
        val mockLibraryRepo = mock(LibraryRepository::class.java)
        `when`(mockLibraryRepo.getLibrary(null)).thenReturn(emptyList())
        `when`(mockLibraryRepo.onLibraryUpdated).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())

        val expectedResult = LibraryMetadataExportResult(
            fileName = "cdpocket-library-metadata-retry.json",
            savedUri = Uri.parse("content://media/external/downloads/88"),
            artistCount = 2,
            albumCount = 3,
            trackCount = 25
        )
        val mockExporter = mock(LibraryMetadataExporter::class.java)
        `when`(mockExporter.exportToDeviceDownloads(null, null))
            .thenThrow(OutOfMemoryError("Heap exhausted while parsing tags"))
            .thenReturn(expectedResult)

        val viewModel = AppViewModel(
            application = application,
            playerRepository = mockPlayer,
            outputRepository = com.bitperfect.app.ui.fakeOutputRepository(application, mockPlayer),
            libraryRepository = mockLibraryRepo,
            ioDispatcher = dispatcher,
            enablePreviewSampleLibrary = false,
            libraryMetadataExporter = mockExporter
        )

        viewModel.exportLibraryMetadata()
        advanceUntilIdle()

        val errorState = viewModel.libraryExportState.value
        assertTrue(errorState is LibraryMetadataExportState.Error)
        assertTrue((errorState as LibraryMetadataExportState.Error).message.contains("Heap exhausted"))

        // Verify retry works once out of Exporting state
        viewModel.exportLibraryMetadata()
        advanceUntilIdle()

        val successState = viewModel.libraryExportState.value
        assertTrue(successState is LibraryMetadataExportState.Success)
        assertEquals("cdpocket-library-metadata-retry.json", (successState as LibraryMetadataExportState.Success).fileName)
    }

    @Test
    fun `AppViewModel exportLibraryMetadata transitions to Error when export times out`() = kotlinx.coroutines.runBlocking {
        val mockPlayer = createBasicMockPlayer()
        val mockLibraryRepo = mock(LibraryRepository::class.java)
        `when`(mockLibraryRepo.getLibrary(null)).thenReturn(emptyList())
        `when`(mockLibraryRepo.onLibraryUpdated).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())

        val blockLatch = java.util.concurrent.CountDownLatch(1)
        val mockExporter = mock(LibraryMetadataExporter::class.java)
        `when`(mockExporter.exportToDeviceDownloads(null, null)).thenAnswer {
            try {
                blockLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            null
        }

        val viewModel = AppViewModel(
            application = application,
            playerRepository = mockPlayer,
            outputRepository = com.bitperfect.app.ui.fakeOutputRepository(application, mockPlayer),
            libraryRepository = mockLibraryRepo,
            ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
            enablePreviewSampleLibrary = false,
            libraryMetadataExporter = mockExporter
        ).apply {
            exportTimeoutMs = 50L
        }

        try {
            viewModel.exportLibraryMetadata()

            val deadline = System.currentTimeMillis() + 3_000L
            while (viewModel.libraryExportState.value !is LibraryMetadataExportState.Error &&
                System.currentTimeMillis() < deadline
            ) {
                kotlinx.coroutines.delay(20L)
            }

            val state = viewModel.libraryExportState.value
            assertTrue("Expected Error after timeout, got $state", state is LibraryMetadataExportState.Error)
            assertTrue((state as LibraryMetadataExportState.Error).message.contains("timed out", ignoreCase = true))
        } finally {
            blockLatch.countDown()
        }
    }

    @Test
    fun `AppViewModel exportLibraryMetadata resets Exporting to Idle when cancelled mid-flight`() = kotlinx.coroutines.runBlocking {
        val mockPlayer = createBasicMockPlayer()
        val mockLibraryRepo = mock(LibraryRepository::class.java)
        `when`(mockLibraryRepo.getLibrary(null)).thenReturn(emptyList())
        `when`(mockLibraryRepo.onLibraryUpdated).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())

        val startedLatch = java.util.concurrent.CountDownLatch(1)
        val blockLatch = java.util.concurrent.CountDownLatch(1)
        val mockExporter = mock(LibraryMetadataExporter::class.java)
        `when`(mockExporter.exportToDeviceDownloads(null, null)).thenAnswer {
            startedLatch.countDown()
            try {
                blockLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            null
        }

        val viewModel = AppViewModel(
            application = application,
            playerRepository = mockPlayer,
            outputRepository = com.bitperfect.app.ui.fakeOutputRepository(application, mockPlayer),
            libraryRepository = mockLibraryRepo,
            ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
            enablePreviewSampleLibrary = false,
            libraryMetadataExporter = mockExporter
        )

        try {
            viewModel.exportLibraryMetadata()
            assertTrue(startedLatch.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(viewModel.libraryExportState.value is LibraryMetadataExportState.Exporting)

            viewModel.cancelExportMetadata()

            val deadline = System.currentTimeMillis() + 3_000L
            while (viewModel.libraryExportState.value is LibraryMetadataExportState.Exporting &&
                System.currentTimeMillis() < deadline
            ) {
                kotlinx.coroutines.delay(20L)
            }

            assertEquals(LibraryMetadataExportState.Idle, viewModel.libraryExportState.value)
        } finally {
            blockLatch.countDown()
        }
    }

    private fun createBasicMockPlayer(): PlayerRepository {
        val mockPlayer = mock(PlayerRepository::class.java)
        `when`(mockPlayer.isPlaying).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(false))
        `when`(mockPlayer.currentMediaId).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.currentIndex).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(0))
        `when`(mockPlayer.currentTimeline).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(emptyList()))
        `when`(mockPlayer.currentTrackTitle).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.currentTrackArtist).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.currentAlbumArtUri).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        `when`(mockPlayer.positionMs).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(0L))
        `when`(mockPlayer.onRecentlyPlayedUpdated).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())
        return mockPlayer
    }
}
