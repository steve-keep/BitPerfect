package com.bitperfect.app.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.app.library.LibraryRepository
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.app.usb.DeviceStateManager
import com.bitperfect.app.usb.DriveInfo
import com.bitperfect.app.usb.DriveStatus
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.models.DriveOffset
import com.bitperfect.core.models.TocEntry
import com.bitperfect.core.services.DriveOffsetRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
import org.mockito.Mockito.any
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class UnknownDriveOffsetViewModelTest {

    private lateinit var application: Application
    private lateinit var driveOffsetRepository: DriveOffsetRepository
    private lateinit var mockDriveStatusFlow: MutableStateFlow<DriveStatus>
    private var originalDriveStatusFlow: StateFlow<DriveStatus>? = null

    private val testScheduler = TestCoroutineScheduler()
    private val testDispatcher = StandardTestDispatcher(testScheduler)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        application = ApplicationProvider.getApplicationContext()
        application.getSharedPreferences("calibrated_offsets_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        DeviceStateManager.initialize(application)
        val field = DeviceStateManager::class.java.getDeclaredField("driveStatus").apply {
            isAccessible = true
        }
        originalDriveStatusFlow = try {
            field.get(DeviceStateManager) as? StateFlow<DriveStatus>
        } catch (_: Exception) {
            null
        }
        mockDriveStatusFlow = MutableStateFlow(DriveStatus.NoDrive)
        field.set(DeviceStateManager, mockDriveStatusFlow)

        driveOffsetRepository = DriveOffsetRepository(application)
        val isLoadedField = DriveOffsetRepository::class.java.getDeclaredField("_isLoaded").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        (isLoadedField.get(driveOffsetRepository) as MutableStateFlow<Boolean>).value = true

        val offsetsField = DriveOffsetRepository::class.java.getDeclaredField("_offsets").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        (offsetsField.get(driveOffsetRepository) as MutableStateFlow<List<DriveOffset>?>).value = listOf(
            DriveOffset("KNOWN VENDOR KNOWN MODEL", "KNOWN", "MODEL", 48, 10, 100),
            DriveOffset("NULL OFFSET", "NULLV", "NULLM", null, 0, 0)
        )
    }

    @After
    fun teardown() {
        Dispatchers.resetMain()
        val field = DeviceStateManager::class.java.getDeclaredField("driveStatus").apply {
            isAccessible = true
        }
        if (originalDriveStatusFlow != null) {
            field.set(DeviceStateManager, originalDriveStatusFlow)
        }
    }

    private fun createViewModel(): AppViewModel {
        val mockPlayer = mock(PlayerRepository::class.java)
        `when`(mockPlayer.isPlaying).thenReturn(MutableStateFlow(false))
        `when`(mockPlayer.currentMediaId).thenReturn(MutableStateFlow(null))
        `when`(mockPlayer.currentIndex).thenReturn(MutableStateFlow(0))
        `when`(mockPlayer.currentTimeline).thenReturn(MutableStateFlow(emptyList()))
        `when`(mockPlayer.currentTrackTitle).thenReturn(MutableStateFlow(null))
        `when`(mockPlayer.currentAlbumArtUri).thenReturn(MutableStateFlow(null))
        `when`(mockPlayer.positionMs).thenReturn(MutableStateFlow(0L))
        `when`(mockPlayer.onRecentlyPlayedUpdated).thenReturn(MutableSharedFlow())

        val mockLibrary = mock(LibraryRepository::class.java)
        `when`(mockLibrary.onLibraryUpdated).thenReturn(MutableSharedFlow())
        `when`(mockLibrary.getLibrary(any())).thenReturn(emptyList())
        `when`(mockLibrary.getTotalTracks(any())).thenReturn(0)
        `when`(mockLibrary.getRecentlyPlayedAlbums(any(), anyInt())).thenReturn(emptyList())
        `when`(mockLibrary.getLatestRippedAlbums(any(), anyInt())).thenReturn(emptyList())
        `when`(mockLibrary.getTracksForAlbum(anyLong(), any())).thenReturn(Pair(emptyList(), null))

        return AppViewModel(
            application = application,
            playerRepository = mockPlayer,
            outputRepository = fakeOutputRepository(application, mockPlayer),
            libraryRepository = mockLibrary,
            ioDispatcher = testDispatcher,
            lookupMusicBrainz = { null },
            driveOffsetRepository = driveOffsetRepository
        )
    }

    @Test
    fun `parseDriveOffsetInput validates signed integers and rejects invalid strings`() {
        assertEquals(667, AppViewModel.parseDriveOffsetInput(" +667 "))
        assertEquals(-472, AppViewModel.parseDriveOffsetInput("-472"))
        assertEquals(0, AppViewModel.parseDriveOffsetInput("0"))
        assertEquals(0, AppViewModel.parseDriveOffsetInput("+0"))
        assertNull(AppViewModel.parseDriveOffsetInput(""))
        assertNull(AppViewModel.parseDriveOffsetInput("+"))
        assertNull(AppViewModel.parseDriveOffsetInput("-"))
        assertNull(AppViewModel.parseDriveOffsetInput("abc"))
        assertNull(AppViewModel.parseDriveOffsetInput("12.5"))
        assertNull(AppViewModel.parseDriveOffsetInput("10001"))
        assertNull(AppViewModel.parseDriveOffsetInput("-10001"))
    }

    @Test
    fun `formatDriveOffset formats positive zero and negative offsets`() {
        assertEquals("+667", AppViewModel.formatDriveOffset(667))
        assertEquals("0", AppViewModel.formatDriveOffset(0))
        assertEquals("-12", AppViewModel.formatDriveOffset(-12))
    }

    @Test
    fun `connecting unknown drive shows dialog once per attachment and persists manual offset`() = runTest(testScheduler) {
        val vm = createViewModel()
        val events = mutableListOf<String>()
        val collectJob = launch {
            vm.uiEvent.collect { events.add(it) }
        }
        advanceUntilIdle()

        assertNull(vm.unknownOffsetDrive.value)
        assertFalse(vm.showUnknownOffsetDialog.value)

        val unknownDrive = DriveInfo(
            vendor = "VIRTUAL",
            model = "CD-ROM SIMULATOR",
            firmware = "1.0",
            isOptical = true,
            devicePath = "virtual://cd-rom-simulator"
        )
        mockDriveStatusFlow.value = DriveStatus.Empty(unknownDrive)
        advanceUntilIdle()

        assertEquals(unknownDrive, vm.unknownOffsetDrive.value)
        assertTrue(vm.showUnknownOffsetDialog.value)

        // Dismiss dialog ("Not Now") -> banner stays active, disc transition does not re-pop dialog
        vm.dismissUnknownOffsetDialog()
        assertFalse(vm.showUnknownOffsetDialog.value)
        assertNotNull(vm.unknownOffsetDrive.value)

        mockDriveStatusFlow.value = DriveStatus.DiscReady(
            unknownDrive,
            DiscToc(listOf(TocEntry(1, 0)), 1000)
        )
        advanceUntilIdle()
        assertFalse(vm.showUnknownOffsetDialog.value)

        // Re-opening manually via banner works
        vm.openUnknownOffsetDialog()
        assertTrue(vm.showUnknownOffsetDialog.value)

        // Saving manual offset persists to repository and clears both alert & banner
        vm.saveManualDriveOffset(unknownDrive.vendor, unknownDrive.model, 667)
        advanceUntilIdle()

        assertNull(vm.unknownOffsetDrive.value)
        assertFalse(vm.showUnknownOffsetDialog.value)
        assertEquals(667, driveOffsetRepository.findOffset("VIRTUAL", "CD-ROM SIMULATOR")?.offset)
        assertTrue(events.any { it.contains("+667") })

        collectJob.cancel()
    }

    @Test
    fun `connecting known drive does not alert and detaching resets prompt for next attach`() = runTest(testScheduler) {
        val vm = createViewModel()
        advanceUntilIdle()

        val knownDrive = DriveInfo("KNOWN", "MODEL", "1.0", true, devicePath = "/dev/usb/1")
        mockDriveStatusFlow.value = DriveStatus.Empty(knownDrive)
        advanceUntilIdle()

        assertNull(vm.unknownOffsetDrive.value)
        assertFalse(vm.showUnknownOffsetDialog.value)

        // Drive present in DB with null offset MUST trigger alert
        val nullOffsetDrive = DriveInfo("NULLV", "NULLM", "1.0", true, devicePath = "/dev/usb/2")
        mockDriveStatusFlow.value = DriveStatus.Empty(nullOffsetDrive)
        advanceUntilIdle()
        assertEquals(nullOffsetDrive, vm.unknownOffsetDrive.value)
        assertTrue(vm.showUnknownOffsetDialog.value)

        vm.dismissUnknownOffsetDialog()
        assertFalse(vm.showUnknownOffsetDialog.value)

        // Unplug and plug same drive back in -> alerts again
        mockDriveStatusFlow.value = DriveStatus.NoDrive
        advanceUntilIdle()
        assertNull(vm.unknownOffsetDrive.value)

        mockDriveStatusFlow.value = DriveStatus.Empty(nullOffsetDrive)
        advanceUntilIdle()
        assertEquals(nullOffsetDrive, vm.unknownOffsetDrive.value)
        assertTrue(vm.showUnknownOffsetDialog.value)
    }

    @Test
    fun `non optical drive never triggers unknown offset alert`() = runTest(testScheduler) {
        val vm = createViewModel()
        advanceUntilIdle()

        mockDriveStatusFlow.value = DriveStatus.NotOptical
        advanceUntilIdle()

        assertNull(vm.unknownOffsetDrive.value)
        assertFalse(vm.showUnknownOffsetDialog.value)
    }
}
