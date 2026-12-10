package com.bitperfect.app.ui

import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.bitperfect.app.ui.theme.BitPerfectTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainLibraryBarTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun mainLibraryBar_displaysStatusLabelAndFilledButtonsWithAccessibleTargets() {
        var aboutClicks = 0
        var settingsClicks = 0

        composeTestRule.setContent {
            BitPerfectTheme(darkTheme = true) {
                MainLibraryBar(
                    statusText = "12 Albums • 4 Artists • 110 Tracks",
                    onAboutClick = { aboutClicks++ },
                    onSettingsClick = { settingsClicks++ }
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("main_library_bar_scrim").assertIsDisplayed()
        composeTestRule.onNodeWithTag("main_library_top_bar").assertIsDisplayed()
        composeTestRule.onNodeWithTag("status_label").assertIsDisplayed()
        composeTestRule.onNodeWithText("12 Albums • 4 Artists • 110 Tracks").assertIsDisplayed()

        val aboutNode = composeTestRule.onNodeWithTag("library_about_button")
            .assertIsDisplayed()
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(40.dp)
        with(composeTestRule.density) {
            val touchBounds = aboutNode.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.width.toDp() >= 48.dp)
            assertTrue(touchBounds.height.toDp() >= 48.dp)
        }
        aboutNode.performClick()

        val settingsNode = composeTestRule.onNodeWithTag("library_settings_button")
            .assertIsDisplayed()
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(40.dp)
        with(composeTestRule.density) {
            val touchBounds = settingsNode.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.width.toDp() >= 48.dp)
            assertTrue(touchBounds.height.toDp() >= 48.dp)
        }
        settingsNode.performClick()

        composeTestRule.onNodeWithContentDescription("Statistics").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Settings").assertIsDisplayed()

        assertEquals(1, aboutClicks)
        assertEquals(1, settingsClicks)
    }

    @Test
    fun mainLibraryBar_handlesEmptyStatusInLightThemeWithoutHidingControls() {
        var settingsClicks = 0

        composeTestRule.setContent {
            BitPerfectTheme(darkTheme = false) {
                MainLibraryBar(
                    statusText = "",
                    onAboutClick = {},
                    onSettingsClick = { settingsClicks++ }
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("main_library_bar_scrim").assertIsDisplayed()
        composeTestRule.onNodeWithTag("library_about_button").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Statistics").assertIsDisplayed()
        composeTestRule.onNodeWithTag("library_settings_button")
            .assertIsDisplayed()
            .performClick()

        assertEquals(1, settingsClicks)
    }
}
