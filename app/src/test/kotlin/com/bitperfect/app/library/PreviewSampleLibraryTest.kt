package com.bitperfect.app.library

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.BuildConfig
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.app.ui.AppViewModel
import com.bitperfect.app.ui.fakeOutputRepository
import com.bitperfect.app.usb.DeviceStateManager
import com.bitperfect.app.usb.DriveStatus
import com.bitperfect.core.utils.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreviewSampleLibraryTest {

    private val testScheduler = TestCoroutineScheduler()
    private val testDispatcher = StandardTestDispatcher(testScheduler)
    private lateinit var application: Application
    private lateinit var playerRepo: PlayerRepository
    private lateinit var libraryRepo: LibraryRepository

    private var originalDriveStatusFlow: kotlinx.coroutines.flow.StateFlow<DriveStatus>? = null

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        application = ApplicationProvider.getApplicationContext()
        SettingsManager(application).outputFolderUri = null

        DeviceStateManager.initialize(application)
        val field = DeviceStateManager::class.java.getDeclaredField("driveStatus")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        originalDriveStatusFlow = field.get(DeviceStateManager) as? kotlinx.coroutines.flow.StateFlow<DriveStatus>
        field.set(DeviceStateManager, MutableStateFlow<DriveStatus>(DriveStatus.NoDrive))

        playerRepo = Mockito.mock(PlayerRepository::class.java)
        Mockito.`when`(playerRepo.isPlaying).thenReturn(MutableStateFlow(false))
        Mockito.`when`(playerRepo.currentMediaId).thenReturn(MutableStateFlow(null))
        Mockito.`when`(playerRepo.currentIndex).thenReturn(MutableStateFlow(0))
        Mockito.`when`(playerRepo.currentTimeline).thenReturn(MutableStateFlow(emptyList()))
        Mockito.`when`(playerRepo.currentTrackTitle).thenReturn(MutableStateFlow(null))
        Mockito.`when`(playerRepo.currentAlbumArtUri).thenReturn(MutableStateFlow(null))
        Mockito.`when`(playerRepo.positionMs).thenReturn(MutableStateFlow(0L))
        Mockito.`when`(playerRepo.onRecentlyPlayedUpdated).thenReturn(MutableSharedFlow())

        libraryRepo = Mockito.mock(LibraryRepository::class.java)
        Mockito.`when`(libraryRepo.onLibraryUpdated).thenReturn(MutableSharedFlow())
        Mockito.`when`(libraryRepo.getLibrary(Mockito.any())).thenReturn(emptyList())
        Mockito.`when`(libraryRepo.getTotalTracks(Mockito.any())).thenReturn(0)
        Mockito.`when`(libraryRepo.getRecentlyPlayedAlbums(Mockito.any(), Mockito.anyInt())).thenReturn(emptyList())
        Mockito.`when`(libraryRepo.getLatestRippedAlbums(Mockito.any(), Mockito.anyInt())).thenReturn(emptyList())
    }

    @After
    fun teardown() {
        Dispatchers.resetMain()
        val field = DeviceStateManager::class.java.getDeclaredField("driveStatus")
        field.isAccessible = true
        if (originalDriveStatusFlow != null) {
            field.set(DeviceStateManager, originalDriveStatusFlow)
        } else {
            val detectorField = DeviceStateManager::class.java.getDeclaredField("usbDriveDetector")
            detectorField.isAccessible = true
            detectorField.set(DeviceStateManager, null)
        }
    }

    @Test
    fun `PreviewSampleLibrary builds rich artists, albums, tracks, and cached cover art`() {
        val data = PreviewSampleLibrary.build(application)

        assertTrue(data.artists.size >= 12)
        assertTrue(data.totalAlbums >= 40)
        assertTrue(data.totalTracks > 0)
        assertTrue(data.latestRipped.isNotEmpty())
        assertTrue(data.recentlyPlayed.isNotEmpty())
        assertTrue(data.rediscover.isNotEmpty())

        val firstArtist = data.artists.first()
        val firstAlbum = firstArtist.albums.first()
        assertTrue(PreviewSampleLibrary.isSampleId(firstArtist.id))
        assertTrue(PreviewSampleLibrary.isSampleId(firstAlbum.id))
        assertNotNull(firstAlbum.artUri)
        val artFile = File(firstAlbum.artUri!!.path!!)
        assertTrue(artFile.exists() && artFile.length() > 0L)
        assertTrue(data.tracksByAlbumId[firstAlbum.id].orEmpty().isNotEmpty())
        assertFalse(data.artistBios[firstArtist.name].isNullOrBlank())
        assertFalse(data.artistThumbnails[firstArtist.name].isNullOrBlank())
    }

    @Test
    fun `BuildConfig preview flag matches GitHub build environment`() {
        val isGitHubActions = System.getenv("GITHUB_ACTIONS") == "true"
        assertEquals(!isGitHubActions, BuildConfig.SHOW_PREVIEW_SAMPLE_LIBRARY)
    }

    @Test
    fun `AppViewModel loads sample library when preview flag enabled and no folder configured`() = runTest(testScheduler) {
        val vm = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            libraryRepository = libraryRepo,
            ioDispatcher = testDispatcher,
            enablePreviewSampleLibrary = true
        )
        advanceUntilIdle()

        assertTrue(vm.isOutputFolderConfigured.value)
        assertTrue(vm.artists.value.size >= 12)
        assertTrue(vm.latestRippedAlbums.value.isNotEmpty())
        assertTrue(vm.recentlyPlayedAlbums.value.isNotEmpty())
        assertTrue(vm.rediscoverAlbums.value.isNotEmpty())
        assertNull(SettingsManager(application).outputFolderUri)

        val sampleAlbum = vm.artists.value.first().albums.first()
        vm.selectAlbum(sampleAlbum.id, sampleAlbum.title)
        advanceUntilIdle()

        val trackState = vm.trackListViewState.value
        assertNotNull(trackState)
        assertEquals(sampleAlbum.title, trackState?.title)
        assertTrue(trackState?.tracks.orEmpty().isNotEmpty())

        val events = mutableListOf<String>()
        val eventJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiEvent.collect { events.add(it) }
        }
        vm.playAlbum(trackState!!.tracks)
        advanceUntilIdle()
        assertEquals(1, events.size)
        assertTrue(events.first().contains("Sample preview"))
        eventJob.cancel()

        vm.selectArtist(vm.artists.value.first().name)
        assertNotNull(vm.selectedArtist.value)
        assertFalse(vm.selectedArtistBio.value.isNullOrBlank())
        assertFalse(vm.selectedArtistThumbnail.value.isNullOrBlank())
        assertTrue(vm.similarArtists.value.isNotEmpty())
    }

    @Test
    fun `AppViewModel does not load sample library when preview flag is disabled`() = runTest(testScheduler) {
        val vm = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            libraryRepository = libraryRepo,
            ioDispatcher = testDispatcher,
            enablePreviewSampleLibrary = false
        )
        advanceUntilIdle()

        assertFalse(vm.isOutputFolderConfigured.value)
        assertTrue(vm.artists.value.isEmpty())
        assertTrue(vm.latestRippedAlbums.value.isEmpty())
        assertTrue(vm.recentlyPlayedAlbums.value.isEmpty())
        assertTrue(vm.rediscoverAlbums.value.isEmpty())
    }

    @Test
    fun `AppViewModel falls back to sample library when configured folder has no albums yet`() = runTest(testScheduler) {
        SettingsManager(application).outputFolderUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val vm = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            libraryRepository = libraryRepo,
            ioDispatcher = testDispatcher,
            enablePreviewSampleLibrary = true
        )
        advanceUntilIdle()

        assertTrue(vm.isOutputFolderConfigured.value)
        assertTrue(vm.artists.value.size >= 12)
        assertTrue(vm.latestRippedAlbums.value.isNotEmpty())
    }

    @Test
    fun `AppViewModel shows real library instead of sample library once real albums exist`() = runTest(testScheduler) {
        SettingsManager(application).outputFolderUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val realAlbum = AlbumInfo(id = 42L, title = "Real Album", artUri = null)
        val realArtist = ArtistInfo(id = 7L, name = "Real Artist", albums = listOf(realAlbum))
        Mockito.`when`(libraryRepo.getLibrary(Mockito.any())).thenReturn(listOf(realArtist))
        Mockito.`when`(libraryRepo.getTotalTracks(Mockito.any())).thenReturn(10)

        val vm = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            libraryRepository = libraryRepo,
            ioDispatcher = testDispatcher,
            enablePreviewSampleLibrary = true
        )
        advanceUntilIdle()

        assertTrue(vm.isOutputFolderConfigured.value)
        assertEquals(listOf(realArtist), vm.artists.value)
    }
}
