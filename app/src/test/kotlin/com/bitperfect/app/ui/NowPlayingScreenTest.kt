package com.bitperfect.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.bitperfect.app.player.PlayerRepository
import com.bitperfect.core.utils.SettingsManager
import com.google.common.util.concurrent.Futures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class NowPlayingScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun createViewModel(): AppViewModel {
        val application = RuntimeEnvironment.getApplication()
        SettingsManager(application).outputFolderUri = null
        val fakeFactory = object : PlayerRepository.MediaControllerFactory {
            override fun build(context: android.content.Context, token: SessionToken) =
                Futures.immediateFuture(mock(MediaController::class.java))
        }
        val playerRepo = PlayerRepository(application, fakeFactory)
        return AppViewModel(application, playerRepo, fakeOutputRepository(application, playerRepo))
    }

    @Test
    fun bottomIconsHave30dpSizeAnd48dpTouchTargets_andTopSpacingIsCompact() {
        val viewModel = createViewModel()
        var outputClicks = 0
        var collapseClicks = 0

        composeTestRule.setContent {
            Box(modifier = Modifier.fillMaxSize()) {
                NowPlayingScreen(
                    viewModel = viewModel,
                    enabled = true,
                    isExternalOutput = false,
                    onOutputDeviceClick = { outputClicks++ },
                    onCollapse = { collapseClicks++ }
                )
            }
        }

        composeTestRule.onNodeWithText("Now Playing").assertIsDisplayed()

        val rootBounds = composeTestRule.onNodeWithTag("now_playing_root_column").getUnclippedBoundsInRoot()
        val topBarBounds = composeTestRule.onNodeWithTag("now_playing_top_bar").getUnclippedBoundsInRoot()
        val topPadding = topBarBounds.top - rootBounds.top
        assertTrue("Expected compact top padding (<= 12.dp), got $topPadding", topPadding <= 12.dp)

        val artworkBounds = composeTestRule.onNodeWithTag("now_playing_artwork")
            .getUnclippedBoundsInRoot()
        val artworkWidth = artworkBounds.right - artworkBounds.left
        val artworkHeight = artworkBounds.bottom - artworkBounds.top
        assertTrue("Expected full-width artwork (>= 320.dp), got $artworkWidth", artworkWidth >= 320.dp)
        assertEquals("Expected square artwork", artworkWidth.value, artworkHeight.value, 1f)

        val controlsBounds = composeTestRule.onNodeWithTag("now_playing_controls")
            .getUnclippedBoundsInRoot()
        val bottomBarBounds = composeTestRule.onNodeWithTag("now_playing_bottom_bar")
            .getUnclippedBoundsInRoot()
        val gapAboveBottomBar = bottomBarBounds.top - controlsBounds.bottom
        assertTrue("Expected balanced gap above bottom bar (0..80.dp), got $gapAboveBottomBar", gapAboveBottomBar >= 0.dp && gapAboveBottomBar <= 80.dp)

        val outputButton = composeTestRule.onNodeWithTag("now_playing_output_device_button")
        outputButton.assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        val queueButton = composeTestRule.onNodeWithTag("now_playing_queue_button")
        queueButton.assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        val outputIconBounds = composeTestRule.onNodeWithTag("now_playing_output_device_icon", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertEquals(30f, outputIconBounds.right.value - outputIconBounds.left.value, 1f)
        assertEquals(30f, outputIconBounds.bottom.value - outputIconBounds.top.value, 1f)

        val queueIconBounds = composeTestRule.onNodeWithTag("now_playing_queue_icon", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertEquals(30f, queueIconBounds.right.value - queueIconBounds.left.value, 1f)
        assertEquals(30f, queueIconBounds.bottom.value - queueIconBounds.top.value, 1f)

        val outputButtonBounds = outputButton.getUnclippedBoundsInRoot()
        assertEquals("Bottom left icon should align with top bar left edge", topBarBounds.left.value, outputButtonBounds.left.value, 1f)

        outputButton.performClick()
        assertEquals(1, outputClicks)

        composeTestRule.onNodeWithContentDescription("Collapse").performClick()
        assertEquals(1, collapseClicks)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h470dp-mdpi")
    fun compactViewport_bottomIconsRemainDisplayed() {
        val viewModel = createViewModel()
        composeTestRule.setContent {
            Box(modifier = Modifier.fillMaxSize()) {
                NowPlayingScreen(
                    viewModel = viewModel,
                    enabled = true,
                    isExternalOutput = true,
                    onOutputDeviceClick = {},
                    onCollapse = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("now_playing_output_device_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("now_playing_queue_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("now_playing_shuffle_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("now_playing_repeat_button").assertIsDisplayed()
    }

    @Test
    fun shuffleAndRepeatButtonsHave48dpTouchTargetsAndDelegateToViewModel() {
        val application = RuntimeEnvironment.getApplication()
        SettingsManager(application).outputFolderUri = null
        val fakeFactory = object : PlayerRepository.MediaControllerFactory {
            override fun build(context: android.content.Context, token: SessionToken) =
                Futures.immediateFuture(mock(MediaController::class.java))
        }
        val playerRepo = PlayerRepository(application, fakeFactory)
        val mockOutputRepo = fakeOutputRepository(application, playerRepo)
        val viewModel = AppViewModel(application, playerRepo, mockOutputRepo)

        composeTestRule.setContent {
            Box(modifier = Modifier.fillMaxSize()) {
                NowPlayingScreen(
                    viewModel = viewModel,
                    enabled = true,
                    isExternalOutput = false,
                    onOutputDeviceClick = {},
                    onCollapse = {}
                )
            }
        }

        val shuffleBtn = composeTestRule.onNodeWithTag("now_playing_shuffle_button")
        shuffleBtn.assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        shuffleBtn.performClick()

        val repeatBtn = composeTestRule.onNodeWithTag("now_playing_repeat_button")
        repeatBtn.assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        repeatBtn.performClick()

        composeTestRule.waitForIdle()
        io.mockk.coVerify { mockOutputRepo.toggleShuffle() }
        io.mockk.coVerify { mockOutputRepo.cycleRepeatMode() }
    }
}
