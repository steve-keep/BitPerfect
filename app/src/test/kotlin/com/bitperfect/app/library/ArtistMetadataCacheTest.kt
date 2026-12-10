package com.bitperfect.app.library

import android.app.Application
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.bitperfect.core.services.ArtistMetadataResult
import com.bitperfect.core.services.AudioDbRepository
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArtistMetadataCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var cacheRootDir: File

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        cacheRootDir = tempFolder.newFolder("artist_cache")
    }

    @Test
    fun `getCachedMetadata reads strBiographyEN and image from SAF artist json case-insensitively and caches locally`() {
        val safRoot = tempFolder.newFolder("Music")
        val artistDir = File(safRoot, "pink floyd").apply { mkdirs() }
        File(artistDir, "artist.json").writeText(
            """
            {
              "artists": [
                {
                  "strArtist": "Pink Floyd",
                  "strBiographyEN": "English rock band formed in London in 1965.",
                  "strArtistWideThumb": "http://example.com/pinkfloyd.jpg",
                  "strGenre": "Progressive Rock"
                }
              ]
            }
            """.trimIndent()
        )

        val cache = ArtistMetadataCache(
            context = application,
            audioDbRepository = FakeAudioDbRepository(),
            cacheRootDir = cacheRootDir,
            treeDirectoryResolver = { DocumentFile.fromFile(safRoot) }
        )

        val loaded = cache.getCachedMetadata("Pink Floyd", "file://${safRoot.absolutePath}")
        assertNotNull(loaded)
        assertEquals("English rock band formed in London in 1965.", loaded!!.biography)
        assertEquals("https://example.com/pinkfloyd.jpg", loaded.remoteImageUrl)
        assertEquals("https://example.com/pinkfloyd.jpg", cache.getRemoteThumbnailUrl("Pink Floyd", "file://${safRoot.absolutePath}"))
        assertEquals("English rock band formed in London in 1965.", cache.getBio("Pink Floyd", "file://${safRoot.absolutePath}"))

        // Clear memory and remove SAF dir to prove disk cache metadata.json was written
        cache.clearMemoryCache()
        artistDir.deleteRecursively()

        val fromDisk = cache.getCachedMetadata("Pink Floyd", "file://${safRoot.absolutePath}")
        assertNotNull(fromDisk)
        assertEquals("English rock band formed in London in 1965.", fromDisk!!.biography)
        assertEquals("https://example.com/pinkfloyd.jpg", fromDisk.remoteImageUrl)
    }

    @Test
    fun `ensureCached downloads bio and portrait image locally and syncs SAF artist json`() = runTest {
        val safRoot = tempFolder.newFolder("MusicSaf")
        val artistDir = File(safRoot, "Miles Davis").apply { mkdirs() }
        var nowMs = 1_000_000L

        val fakeRepo = FakeAudioDbRepository(
            metadataResult = ArtistMetadataResult(
                artistName = "Miles Davis",
                biography = "American jazz trumpeter and bandleader.",
                imageUrl = "https://example.com/miles.png",
                genre = "Jazz"
            ),
            imageBytesResult = byteArrayOf(1, 2, 3, 4, 5) to "png"
        )

        val cache = ArtistMetadataCache(
            context = application,
            audioDbRepository = fakeRepo,
            cacheRootDir = cacheRootDir,
            clockMs = { nowMs },
            treeDirectoryResolver = { DocumentFile.fromFile(safRoot) }
        )

        val cached = cache.ensureCached("Miles Davis", "file://${safRoot.absolutePath}")
        assertNotNull(cached)
        assertEquals("American jazz trumpeter and bandleader.", cached!!.biography)
        assertEquals("https://example.com/miles.png", cached.remoteImageUrl)
        assertTrue(cached.hasValidLocalImage())
        assertTrue(cached.localImagePath!!.endsWith("artist_image.png"))

        // In-app model uses downloaded local file:// URI; remote getter retains https:// for Android Auto
        val inAppModel = cache.getInAppThumbnailModel("Miles Davis", "file://${safRoot.absolutePath}")
        val remoteUrl = cache.getRemoteThumbnailUrl("Miles Davis", "file://${safRoot.absolutePath}")
        assertNotNull(inAppModel)
        assertTrue(inAppModel!!.startsWith("file://"))
        assertEquals("https://example.com/miles.png", remoteUrl)

        // SAF artist.json should also be populated
        val safArtistJson = File(artistDir, "artist.json")
        assertTrue(safArtistJson.exists())
        val parsedSaf = JSONObject(safArtistJson.readText()).getJSONArray("artists").getJSONObject(0)
        assertEquals("American jazz trumpeter and bandleader.", parsedSaf.getString("strBiographyEN"))
        assertEquals("https://example.com/miles.png", parsedSaf.getString("strArtistThumb"))

        // Second call within TTL hits memory/disk cache without any network fetch
        assertEquals(1, fakeRepo.metadataCalls)
        assertEquals(1, fakeRepo.imageDownloadCalls)
        nowMs += 60_000L
        cache.ensureCached("Miles Davis", "file://${safRoot.absolutePath}")
        assertEquals(1, fakeRepo.metadataCalls)
        assertEquals(1, fakeRepo.imageDownloadCalls)
    }

    @Test
    fun `ensureCached re-downloads image if local file disappears and falls back cleanly without SAF folder`() = runTest {
        var nowMs = 5_000_000L
        val fakeRepo = FakeAudioDbRepository(
            metadataResult = ArtistMetadataResult(
                artistName = "Daft Punk",
                biography = "French electronic music duo.",
                imageUrl = "https://example.com/daft.jpg"
            ),
            imageBytesResult = byteArrayOf(9, 8, 7) to "jpg"
        )

        val cache = ArtistMetadataCache(
            context = application,
            audioDbRepository = fakeRepo,
            cacheRootDir = cacheRootDir,
            clockMs = { nowMs },
            treeDirectoryResolver = { null }
        )

        val initial = cache.ensureCached("Daft Punk", outputFolderUriString = null)
        assertNotNull(initial)
        assertTrue(initial!!.hasValidLocalImage())
        assertEquals(1, fakeRepo.metadataCalls)
        assertEquals(1, fakeRepo.imageDownloadCalls)

        // Delete cached local image file; metadata doesn't need refetching, but image should re-download
        File(initial.localImagePath!!).delete()
        cache.clearMemoryCache()

        val healed = cache.ensureCached("Daft Punk", outputFolderUriString = null)
        assertNotNull(healed)
        assertTrue(healed!!.hasValidLocalImage())
        assertEquals(1, fakeRepo.metadataCalls)
        assertEquals(2, fakeRepo.imageDownloadCalls)
    }

    @Test
    fun `ensureCached retries missing fields after cooldown and returns null when nothing resolved`() = runTest {
        var nowMs = 10_000L
        val fakeRepo = FakeAudioDbRepository(metadataResult = null, imageBytesResult = null)
        val cache = ArtistMetadataCache(
            context = application,
            audioDbRepository = fakeRepo,
            cacheRootDir = cacheRootDir,
            clockMs = { nowMs },
            treeDirectoryResolver = { null }
        )

        assertNull(cache.ensureCached("Obscure Artist", null))
        assertEquals(1, fakeRepo.metadataCalls)

        // Immediately retrying before 12h cooldown skips redundant network call
        nowMs += 5_000L
        assertNull(cache.ensureCached("Obscure Artist", null))
        assertEquals(1, fakeRepo.metadataCalls)

        // After 12h cooldown, retries and populates metadata when backend now has data
        nowMs += 13L * 60L * 60L * 1000L
        fakeRepo.metadataResult = ArtistMetadataResult(
            artistName = "Obscure Artist",
            biography = "Newly discovered indie artist.",
            imageUrl = null
        )
        val resolved = cache.ensureCached("Obscure Artist", null)
        assertEquals(2, fakeRepo.metadataCalls)
        assertNotNull(resolved)
        assertEquals("Newly discovered indie artist.", resolved!!.biography)
    }

    private class FakeAudioDbRepository(
        var metadataResult: ArtistMetadataResult? = null,
        var imageBytesResult: Pair<ByteArray, String>? = null
    ) : AudioDbRepository() {
        var metadataCalls = 0
        var imageDownloadCalls = 0

        override suspend fun fetchArtistMetadata(artistName: String): ArtistMetadataResult? {
            metadataCalls++
            return metadataResult
        }

        override suspend fun downloadImageBytes(imageUrl: String): Pair<ByteArray, String>? {
            imageDownloadCalls++
            return imageBytesResult
        }
    }
}
