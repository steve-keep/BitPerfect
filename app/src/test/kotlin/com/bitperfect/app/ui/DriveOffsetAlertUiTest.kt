package com.bitperfect.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.bitperfect.app.ui.theme.SurfaceContainerLowDark
import com.bitperfect.app.usb.DriveInfo
import com.bitperfect.app.usb.DriveStatus
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveOffsetAlertUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val testDrive = DriveInfo(
        vendor = "PIONEER",
        model = "BDR-XD07B",
        firmware = "1.02",
        isOptical = true,
        devicePath = "/dev/bus/usb/001/003"
    )

    @Test
    fun dialogValidatesInputAndInvokesManualSave() {
        var savedOffset: Int? = null

        composeTestRule.setContent {
            UnknownDriveOffsetDialog(
                driveInfo = testDrive,
                onSaveManualOffset = { savedOffset = it },
                onStartCalibration = {},
                onDismiss = {}
            )
        }

        composeTestRule.onNodeWithTag("unknown_offset_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithText("PIONEER BDR-XD07B").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("save_manual_offset_button").performScrollTo().assertIsNotEnabled()

        composeTestRule.onNodeWithTag("manual_offset_input").performScrollTo().performTextInput("invalid")
        composeTestRule.onNodeWithText("Enter a whole number between -10000 and +10000").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("save_manual_offset_button").performScrollTo().assertIsNotEnabled()

        composeTestRule.onNodeWithTag("manual_offset_input").performScrollTo().performTextReplacement("+667")
        composeTestRule.onNodeWithTag("save_manual_offset_button").performScrollTo().assertIsEnabled()
        composeTestRule.onNodeWithTag("save_manual_offset_button").performClick()

        assertEquals(667, savedOffset)
    }

    @Test
    fun dialogCalibrationAndDismissButtonsInvokeCallbacks() {
        var calibrationStarted = false
        var dismissed = false

        composeTestRule.setContent {
            UnknownDriveOffsetDialog(
                driveInfo = testDrive,
                onSaveManualOffset = {},
                onStartCalibration = { calibrationStarted = true },
                onDismiss = { dismissed = true }
            )
        }

        composeTestRule.onNodeWithTag("start_calibration_wizard_button").performScrollTo().performClick()
        assertTrue(calibrationStarted)

        composeTestRule.onNodeWithTag("dismiss_offset_alert_button").performClick()
        assertTrue(dismissed)
    }

    @Test
    fun deviceListShowsUnknownOffsetBannerWithBothActionButtons() {
        val mockViewModel = mock(AppViewModel::class.java)
        `when`(mockViewModel.driveStatus).thenReturn(MutableStateFlow(DriveStatus.Empty(testDrive)))
        `when`(mockViewModel.discMetadata).thenReturn(MutableStateFlow(null))
        `when`(mockViewModel.coverArtUrl).thenReturn(MutableStateFlow(null))
        `when`(mockViewModel.isKeyDisc).thenReturn(MutableStateFlow(false))

        var enterClicked = false
        var calibrateClicked = false

        composeTestRule.setContent {
            DeviceList(
                viewModel = mockViewModel,
                bannerState = RipBannerState(false, 0, 0, 0f, "", "", null),
                unknownOffsetDrive = testDrive,
                onEnterOffsetClick = { enterClicked = true },
                onCalibrateOffsetClick = { calibrateClicked = true }
            )
        }

        composeTestRule.onNodeWithTag("unknown_offset_banner").assertIsDisplayed()
        composeTestRule.onNodeWithTag("unknown_offset_enter_button").performClick()
        composeTestRule.onNodeWithTag("unknown_offset_calibrate_button").performClick()

        assertTrue(enterClicked)
        assertTrue(calibrateClicked)
    }

    @Test
    fun dialogUsesDarkBackgroundEvenInsideLightTheme() {
        composeTestRule.setContent {
            MaterialTheme(colorScheme = lightColorScheme(surface = Color.White, background = Color.White)) {
                UnknownDriveOffsetDialog(
                    driveInfo = testDrive,
                    onSaveManualOffset = {},
                    onStartCalibration = {},
                    onDismiss = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("unknown_offset_dialog")
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher("uses dark mode container color") { node ->
                    val bgColor = node.config[DialogContainerColorKey]
                    bgColor == SurfaceContainerLowDark && bgColor.luminance() < 0.1f
                }
            )
    }
}
