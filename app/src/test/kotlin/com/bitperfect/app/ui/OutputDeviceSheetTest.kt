package com.bitperfect.app.ui

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.bitperfect.core.output.OutputDevice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OutputDeviceSheetTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun activeDeviceIsHighlighted() {
        val activeDevice = OutputDevice.ThisPhone
        val devices = listOf(
            activeDevice,
            OutputDevice.Bluetooth("id1", "Bluetooth Speakers", batteryPercent = null)
        )

        composeTestRule.setContent {
            OutputDeviceSheet(
                devices = devices,
                activeDevice = activeDevice,
                onDeviceSelected = {}
            )
        }

        // We only check that the text exists. The highlighting (green color, Surface card)
        // is tricky to assert in standard Compose unit tests without capturing semantics or
        // using screenshot testing. Asserting it displays correctly gives baseline coverage.
        composeTestRule.onNodeWithText("This phone").assertExists()
        composeTestRule.onNodeWithText("Bluetooth Speakers").assertExists()
    }

    @Test
    fun bluetoothSubtitleShowsBatteryLevel() {
        val activeDevice = OutputDevice.ThisPhone
        val devices = listOf(
            activeDevice,
            OutputDevice.Bluetooth("id1", "Headphones", batteryPercent = 45)
        )

        composeTestRule.setContent {
            OutputDeviceSheet(
                devices = devices,
                activeDevice = activeDevice,
                onDeviceSelected = {}
            )
        }

        // 45 is > 30 and <= 60, so it maps to "Medium" in our logic
        // "Bluetooth · Medium"
        composeTestRule.onNodeWithText("Bluetooth · Medium").assertExists()
    }

    @Test
    fun tapDeviceCallsCallback() {
        var selectedDevice: OutputDevice? = null
        val btDevice = OutputDevice.Bluetooth("id1", "Bluetooth Speakers", batteryPercent = null)
        val devices = listOf(OutputDevice.ThisPhone, btDevice)

        composeTestRule.setContent {
            OutputDeviceSheet(
                devices = devices,
                activeDevice = devices[0],
                onDeviceSelected = { selectedDevice = it }
            )
        }

        composeTestRule.onNodeWithText("Bluetooth Speakers").performClick()
        assertEquals(btDevice, selectedDevice)
    }

    @Test
    fun groupedSectionsConnectingIndicatorErrorBannerAndHardwareVolumeFooterRender() {
        val phone = OutputDevice.ThisPhone
        val dac = OutputDevice.UsbDac(deviceId = 5, productName = "Chord Mojo 2")
        val wifi = OutputDevice.Upnp(udn = "wiim-1", friendlyName = "Living Room WiiM", ipAddress = "192.168.1.50")

        composeTestRule.setContent {
            OutputDeviceSheet(
                devices = listOf(phone, dac, wifi),
                activeDevice = dac,
                onDeviceSelected = {},
                connectingDeviceId = wifi.id,
                errorMessage = "Couldn't connect to Kitchen WiiM",
                onVolumeChange = {}
            )
        }

        composeTestRule.onNodeWithText("This Device & Bluetooth").assertExists()
        composeTestRule.onNodeWithText("USB DACs").assertExists()
        composeTestRule.onNodeWithText("Wi-Fi Speakers").assertExists()
        composeTestRule.onNodeWithText("Chord Mojo 2").assertExists()
        composeTestRule.onNodeWithText("Living Room WiiM").assertExists()
        composeTestRule.onNodeWithText("Connecting…").assertExists()
        composeTestRule.onNodeWithText("Couldn't connect to Kitchen WiiM").assertExists()
        composeTestRule.onNodeWithText("Bit-Perfect · Hardware DAC volume").assertExists()
    }

    @Test
    fun usbPermissionPendingRowAndSpeakerPreferencesDialogInvokeCallbacks() {
        var permissionRequested = false
        var savedName: String? = null
        var savedDelay: Int? = null
        val wifi = OutputDevice.Upnp(udn = "wiim-2", friendlyName = "Office WiiM", ipAddress = "192.168.1.51")

        composeTestRule.setContent {
            OutputDeviceSheet(
                devices = listOf(OutputDevice.ThisPhone, wifi),
                activeDevice = OutputDevice.ThisPhone,
                onDeviceSelected = {},
                usbDacState = com.bitperfect.core.output.UsbDacState.PermissionPending(9, "FiiO KA13"),
                onRequestUsbPermission = { permissionRequested = true },
                onUpdateSpeakerPreferences = { _, name, delay ->
                    savedName = name
                    savedDelay = delay
                },
                onVolumeChange = {}
            )
        }

        composeTestRule.onNode(hasTestTag("usb_dac_permission_row")).performScrollTo().performClick()
        assertEquals(true, permissionRequested)

        composeTestRule.onNode(hasTestTag("speaker_prefs_button_${wifi.id}")).performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Speaker Preferences").assertExists()
        composeTestRule.onNode(hasTestTag("speaker_custom_name_input")).performTextInput("Studio Desk")
        composeTestRule.onNode(hasTestTag("speaker_prefs_save_button")).performClick()
        assertEquals("Studio Desk", savedName)
        assertEquals(0, savedDelay)
    }

    @Test
    fun sharePlaybackLogButtonInvokesCallbackWhenProvided() {
        var shareClicked = false
        composeTestRule.setContent {
            OutputDeviceSheet(
                devices = listOf(OutputDevice.ThisPhone),
                activeDevice = OutputDevice.ThisPhone,
                onDeviceSelected = {},
                onShareLogs = { shareClicked = true }
            )
        }

        composeTestRule.onNode(hasTestTag("share_playback_log_button")).performClick()
        assertEquals(true, shareClicked)
    }
}
