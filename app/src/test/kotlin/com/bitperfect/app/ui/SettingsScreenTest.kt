package com.bitperfect.app.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import com.bitperfect.core.utils.SettingsManager
import com.bitperfect.core.services.DriveOffsetRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun verifySettingsScreenRenders() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive))
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        val settingsManager = SettingsManager(application)
        val driveOffsetRepository = DriveOffsetRepository(application)

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = settingsManager,
                driveOffsetRepository = driveOffsetRepository,
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithText("Send Debug Info").assertDoesNotExist()
        composeTestRule.onAllNodesWithText("LIBRARY MAINTENANCE").assertCountEquals(1)
        composeTestRule.onAllNodesWithText("Rebuild artist index").assertCountEquals(1)
    }

    @Test
    fun verifySettingsScreenCalibrateClick() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()

        com.bitperfect.app.usb.DeviceStateManager.initialize(application)
        val driveInfo = com.bitperfect.app.usb.DriveInfo("VendorX", "ProductY", null, true, 0, 0, "path")
        val driveStatusFlow = kotlinx.coroutines.flow.MutableStateFlow<com.bitperfect.app.usb.DriveStatus>(
            com.bitperfect.app.usb.DriveStatus.DiscReady(driveInfo, com.bitperfect.core.models.DiscToc(listOf(com.bitperfect.core.models.TocEntry(1, 0)), 100))
        )
        val driveStatusField = try {
            com.bitperfect.app.usb.DeviceStateManager::class.java.getDeclaredField("driveStatus").apply {
                isAccessible = true
            }
        } catch (e: Exception) { null }
        val originalDriveStatusFlow = try {
            driveStatusField?.get(com.bitperfect.app.usb.DeviceStateManager)
        } catch (e: Exception) { null }

        try {
            try {
                driveStatusField?.set(com.bitperfect.app.usb.DeviceStateManager, driveStatusFlow)
            } catch (e: Exception) {}

            val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
            org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(driveStatusFlow)
            org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow("http://example.com/cover.jpg"))
            org.mockito.Mockito.`when`(mockViewModel.ripStates).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(emptyMap()))
            org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
            val settingsManager = SettingsManager(application)
            val driveOffsetRepository = DriveOffsetRepository(application)

            val offsetsFlow = kotlinx.coroutines.flow.MutableStateFlow<List<com.bitperfect.core.models.DriveOffset>?>(
                listOf(com.bitperfect.core.models.DriveOffset("VendorX ProductY", "VendorX", "ProductY", null, 0, 0))
            )
            val offsetField = DriveOffsetRepository::class.java.getDeclaredField("_offsets")
            offsetField.isAccessible = true
            offsetField.set(driveOffsetRepository, offsetsFlow)

            composeTestRule.setContent {
                SettingsScreen(
                    settingsManager = settingsManager,
                    driveOffsetRepository = driveOffsetRepository,
                    viewModel = mockViewModel,
                    onCalibrateOffsetClick = {}
                )
            }

            composeTestRule.waitForIdle()
            composeTestRule.mainClock.advanceTimeBy(2000)

            driveStatusFlow.value = com.bitperfect.app.usb.DriveStatus.DiscReady(driveInfo, null)
            composeTestRule.waitForIdle()
            composeTestRule.mainClock.advanceTimeBy(100)
        } finally {
            try {
                if (originalDriveStatusFlow != null) {
                    driveStatusField?.set(com.bitperfect.app.usb.DeviceStateManager, originalDriveStatusFlow)
                }
            } catch (e: Exception) {}
        }
    }

    @Test
    fun verifyDebugVirtualDriveSectionRendersAndToggles() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        com.bitperfect.app.usb.DeviceStateManager.initialize(application)
        com.bitperfect.app.usb.DeviceStateManager.setVirtualDriveEnabled(false)

        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive)
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        val settingsManager = SettingsManager(application)
        val driveOffsetRepository = DriveOffsetRepository(application)

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = settingsManager,
                driveOffsetRepository = driveOffsetRepository,
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("virtual_drive_toggle"))
        val toggle = composeTestRule.onNode(hasTestTag("virtual_drive_toggle"))
        toggle.assertIsDisplayed()
        toggle.performClick()
        composeTestRule.waitForIdle()

        org.junit.Assert.assertTrue(com.bitperfect.app.usb.DeviceStateManager.virtualDriveState.value.enabled)
        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasText("SIMULATION MODE ACTIVE"))
        composeTestRule.onNodeWithText("SIMULATION MODE ACTIVE").assertIsDisplayed()

        // Clean up so other tests don't retain virtual drive state
        com.bitperfect.app.usb.DeviceStateManager.setVirtualDriveEnabled(false)
    }

    @Test
    fun verifyDeviceListShowsSimulationBadgeOnlyForVirtualDrive() {
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        val virtualInfo = com.bitperfect.app.usb.DriveInfo(
            vendor = "VIRTUAL",
            model = "CD-ROM SIMULATOR",
            firmware = "1.00",
            isOptical = true,
            devicePath = com.bitperfect.app.usb.VirtualCdTransport.VIRTUAL_DEVICE_PATH
        )
        val statusFlow = kotlinx.coroutines.flow.MutableStateFlow<com.bitperfect.app.usb.DriveStatus>(
            com.bitperfect.app.usb.DriveStatus.Empty(virtualInfo)
        )
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(statusFlow)
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.isKeyDisc).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(false))

        composeTestRule.setContent {
            DeviceList(
                viewModel = mockViewModel,
                bannerState = RipBannerState(
                    isVisible = false,
                    completedTracks = 0,
                    totalTracks = 0,
                    overallProgress = 0f,
                    artistName = "",
                    totalTracksLabel = "",
                    artworkBytes = null
                )
            )
        }

        composeTestRule.onNode(androidx.compose.ui.test.hasTestTag("simulation_mode_badge")).assertIsDisplayed()
        composeTestRule.onNodeWithText("SIMULATION MODE").assertIsDisplayed()

        // Switch to a physical device path -> badge must disappear
        statusFlow.value = com.bitperfect.app.usb.DriveStatus.Empty(virtualInfo.copy(devicePath = "/dev/bus/usb/001/002"))
        composeTestRule.waitForIdle()
        composeTestRule.onNode(androidx.compose.ui.test.hasTestTag("simulation_mode_badge")).assertDoesNotExist()
    }

    @Test
    fun verifySettingsUnknownDriveCardOpensOffsetDialogAndSavesManualOffset() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        application.getSharedPreferences("calibrated_offsets_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        val driveInfo = com.bitperfect.app.usb.DriveInfo(
            vendor = "VIRTUAL",
            model = "CD-ROM SIMULATOR",
            firmware = "1.0",
            isOptical = true,
            devicePath = "virtual://sim"
        )
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.Empty(driveInfo))
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))

        val settingsManager = SettingsManager(application)
        val driveOffsetRepository = DriveOffsetRepository(application)
        val isLoadedField = DriveOffsetRepository::class.java.getDeclaredField("_isLoaded").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (isLoadedField.get(driveOffsetRepository) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = true

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = settingsManager,
                driveOffsetRepository = driveOffsetRepository,
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("settings_drive_status_card"))
        val driveCard = composeTestRule.onNode(hasTestTag("settings_drive_status_card"))
        driveCard.performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNode(androidx.compose.ui.test.hasTestTag("unknown_offset_dialog")).assertIsDisplayed()
        composeTestRule.onNode(androidx.compose.ui.test.hasTestTag("manual_offset_input"))
            .performScrollTo()
            .performTextInput("-12")
        composeTestRule.onNode(androidx.compose.ui.test.hasTestTag("save_manual_offset_button"))
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        composeTestRule.waitForIdle()

        org.junit.Assert.assertEquals(-12, driveOffsetRepository.findOffset("VIRTUAL", "CD-ROM SIMULATOR")?.offset)
        composeTestRule.onNodeWithText("Read offset: -12 samples").assertIsDisplayed()
    }

    @Test
    fun verifyClearDriveDetectionCacheButtonClearsSavedProfilesAndUpdatesUi() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        java.io.File(application.filesDir, "drive_profiles").deleteRecursively()

        val profileRepo = com.bitperfect.app.ripping.capability.DefaultDriveProfileRepository(application)
        profileRepo.saveProfile(
            com.bitperfect.app.ripping.capability.DriveProfile(
                vendor = "ASUS",
                model = "SDRW-08D2S-U",
                firmware = "A814",
                preferredReadSize = 26,
                maxReliableReadSize = 26,
                supportsStreaming = true,
                likelyCachesAudio = true,
                stableLargeReads = true,
                unstableSeeking = false,
                retrySuccessRate = 0f,
                overlapInstabilityRate = 0f
            )
        )

        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive)
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.getCachedDriveProfileCount()).thenAnswer { profileRepo.getProfileCount() }
        org.mockito.Mockito.`when`(mockViewModel.clearDriveDetectionCache()).thenAnswer { profileRepo.clearAllProfiles() }

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = SettingsManager(application),
                driveOffsetRepository = DriveOffsetRepository(application),
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("clear_drive_cache_button"))
        val clearButton = composeTestRule.onNode(hasTestTag("clear_drive_cache_button"))
        clearButton.assertIsDisplayed()
        composeTestRule.onNodeWithText("1 cached drive profile — tap to clear and re-probe").assertIsDisplayed()

        clearButton.performClick()
        composeTestRule.waitForIdle()

        org.junit.Assert.assertEquals(0, profileRepo.getProfileCount())
        composeTestRule.onNodeWithText("No cached drive profiles saved").assertIsDisplayed()
    }

    @Test
    fun verifySharePlaybackLogRowInvokesViewModel() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive)
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = SettingsManager(application),
                driveOffsetRepository = DriveOffsetRepository(application),
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("share_playback_log_row"))
        val row = composeTestRule.onNode(hasTestTag("share_playback_log_row"))
        row.assertIsDisplayed()
        row.performClick()

        org.mockito.Mockito.verify(mockViewModel).sharePlaybackLogs()
    }

    @Test
    fun verifyExportLibraryMetadataButtonRendersAndInvokesViewModel() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive)
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.libraryExportState).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.library.LibraryMetadataExportState.Idle)
        )

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = SettingsManager(application),
                driveOffsetRepository = DriveOffsetRepository(application),
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("export_library_metadata_button"))
        val button = composeTestRule.onNode(hasTestTag("export_library_metadata_button"))
        button.assertIsDisplayed()
        composeTestRule.onNodeWithText("Extract library metadata").assertIsDisplayed()
        composeTestRule.onNodeWithText("Download full JSON metadata for LLMs to Downloads").assertIsDisplayed()

        button.performClick()
        org.mockito.Mockito.verify(mockViewModel).exportLibraryMetadata()
    }

    @Test
    fun verifyExportLibraryMetadataButtonReflectsExportingAndSuccessStates() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val exportFlow = kotlinx.coroutines.flow.MutableStateFlow<com.bitperfect.app.library.LibraryMetadataExportState>(
            com.bitperfect.app.library.LibraryMetadataExportState.Exporting
        )
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive)
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.libraryExportState).thenReturn(exportFlow)

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = SettingsManager(application),
                driveOffsetRepository = DriveOffsetRepository(application),
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("export_library_metadata_button"))
        composeTestRule.onNodeWithTag("export_library_metadata_progress").assertIsDisplayed()
        composeTestRule.onNodeWithText("Extracting library metadata…").assertIsDisplayed()

        // Clicking while exporting must not trigger another export
        composeTestRule.onNodeWithTag("export_library_metadata_button").performClick()
        org.mockito.Mockito.verify(mockViewModel, org.mockito.Mockito.never()).exportLibraryMetadata()

        exportFlow.value = com.bitperfect.app.library.LibraryMetadataExportState.Success(
            fileName = "cdpocket-library-metadata-20251210-104000.json",
            savedUri = "content://media/external/downloads/1",
            artistCount = 3,
            albumCount = 5,
            trackCount = 42
        )
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("export_library_metadata_progress").assertDoesNotExist()
        composeTestRule.onNodeWithText("Downloaded cdpocket-library-metadata-20251210-104000.json (42 tracks) to Downloads")
            .assertIsDisplayed()
    }

    @Test
    fun verifyExportLibraryMetadataErrorStateHidesProgressAndReEnablesRetry() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val exportFlow = kotlinx.coroutines.flow.MutableStateFlow<com.bitperfect.app.library.LibraryMetadataExportState>(
            com.bitperfect.app.library.LibraryMetadataExportState.Exporting
        )
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive)
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.libraryExportState).thenReturn(exportFlow)

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = SettingsManager(application),
                driveOffsetRepository = DriveOffsetRepository(application),
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("export_library_metadata_button"))
        composeTestRule.onNodeWithTag("export_library_metadata_progress").assertIsDisplayed()

        exportFlow.value = com.bitperfect.app.library.LibraryMetadataExportState.Error(
            "Library metadata export timed out. Please try again."
        )
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("export_library_metadata_progress").assertDoesNotExist()
        composeTestRule.onNodeWithText("Library metadata export timed out. Please try again.").assertIsDisplayed()

        composeTestRule.onNodeWithTag("export_library_metadata_button").performClick()
        org.mockito.Mockito.verify(mockViewModel).exportLibraryMetadata()
    }

    @Test
    fun verifyClearArtistInfoCacheButtonRendersAndInvokesViewModel() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val mockViewModel = org.mockito.Mockito.mock(AppViewModel::class.java)
        org.mockito.Mockito.`when`(mockViewModel.driveStatus).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.usb.DriveStatus.NoDrive)
        )
        org.mockito.Mockito.`when`(mockViewModel.coverArtUrl).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.discMetadata).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(null))
        org.mockito.Mockito.`when`(mockViewModel.libraryExportState).thenReturn(
            kotlinx.coroutines.flow.MutableStateFlow(com.bitperfect.app.library.LibraryMetadataExportState.Idle)
        )

        composeTestRule.setContent {
            SettingsScreen(
                settingsManager = SettingsManager(application),
                driveOffsetRepository = DriveOffsetRepository(application),
                viewModel = mockViewModel,
                onCalibrateOffsetClick = {}
            )
        }

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("clear_artist_cache_button"))
        val button = composeTestRule.onNode(hasTestTag("clear_artist_cache_button"))
        button.assertIsDisplayed()
        composeTestRule.onNodeWithText("Clear artist info cache").assertIsDisplayed()

        button.performClick()
        org.mockito.Mockito.verify(mockViewModel).clearAllArtistMetadataCache()
    }
}
