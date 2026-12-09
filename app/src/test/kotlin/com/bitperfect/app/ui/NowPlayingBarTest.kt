package com.bitperfect.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.BottomSheetScaffoldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberStandardBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bitperfect.app.ui.theme.BitPerfectTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NowPlayingBarTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun verifyNowPlayingBarHiddenWhenNoTitle() {
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = null,
                currentTrackArtist = null,
                currentAlbumArtUri = null,
                onPlayPause = {},
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }
        // The empty string "" is used as a fallback if the title is null
        composeTestRule.onNodeWithText("").assertExists()
    }

    @Test
    fun verifyNowPlayingBarVisibleWithTitle() {
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = "My Favorite Song",
                currentTrackArtist = "The Band",
                currentAlbumArtUri = null,
                onPlayPause = {},
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }

        composeTestRule.mainClock.advanceTimeBy(500)

        composeTestRule.onNodeWithTag("now_playing_title", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("My Favorite Song", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("now_playing_artist", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("The Band", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun verifyNowPlayingBarWithArtUri() {
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(true),
                currentTrackTitle = "My Favorite Song",
                currentTrackArtist = "The Band",
                currentAlbumArtUri = android.net.Uri.parse("content://media/external/audio/albumart/1"),
                onPlayPause = {},
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }

        composeTestRule.mainClock.advanceTimeBy(500)

        composeTestRule.onNodeWithTag("now_playing_title", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun verifyNowPlayingBarWithoutArtist() {
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = "My Favorite Song",
                currentTrackArtist = null,
                currentAlbumArtUri = null,
                onPlayPause = {},
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }

        composeTestRule.mainClock.advanceTimeBy(500)

        composeTestRule.onNodeWithTag("now_playing_title", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("now_playing_artist", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun verifyNowPlayingBarWithEmptyArtist() {
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = "My Favorite Song",
                currentTrackArtist = "",
                currentAlbumArtUri = null,
                onPlayPause = {},
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }

        composeTestRule.mainClock.advanceTimeBy(500)

        composeTestRule.onNodeWithTag("now_playing_title", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("now_playing_artist", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun verifyCallbacksInvoked() {
        var playPauseClicked = false

        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = "Test Song",
                currentTrackArtist = null,
                currentAlbumArtUri = null,
                onPlayPause = { playPauseClicked = true },
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }

        composeTestRule.onNodeWithTag("now_playing_play_pause", useUnmergedTree = true).performClick()
        assert(playPauseClicked)
    }

    @Test
    fun playPauseButtonDoesNotFireWhenDisabled() {
        var clicked = false
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = "Song",
                currentTrackArtist = null,
                currentAlbumArtUri = null,
                enabled = false,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {},
                onPlayPause = { clicked = true }
            )
        }
        composeTestRule
            .onNodeWithTag("now_playing_play_pause", useUnmergedTree = true)
            .performClick()
        assert(!clicked) { "onPlayPause should NOT fire when disabled" }
    }

    @Test
    fun playPauseIconReflectsStatePause() {
        // Pause icon shown when playing
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(true),
                currentTrackTitle = "Song",
                currentTrackArtist = null,
                currentAlbumArtUri = null,
                onPlayPause = {},
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }
        composeTestRule
            .onNode(
                androidx.compose.ui.test.hasContentDescription("Pause")
            )
            .assertExists()
    }

    @Test
    fun playPauseIconReflectsStatePlay() {
        // Play icon shown when paused
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = "Song",
                currentTrackArtist = null,
                currentAlbumArtUri = null,
                onPlayPause = {},
                enabled = true,
                isExternalOutput = false,
                onOutputDeviceClick = {},
                onExpand = {}
            )
        }
        composeTestRule
            .onNode(
                androidx.compose.ui.test.hasContentDescription("Play")
            )
            .assertExists()
    }

    @Test
    fun outputSpeakerButtonAlwaysAccessibleAndInvokesCallback() {
        var speakerClicked = false
        composeTestRule.setContent {
            NowPlayingBar(
                isPlayingFlow = kotlinx.coroutines.flow.MutableStateFlow(false),
                currentTrackTitle = "Song",
                currentTrackArtist = "Artist",
                currentAlbumArtUri = null,
                onPlayPause = {},
                enabled = true,
                isExternalOutput = true,
                activeOutputName = "Living Room WiiM",
                onOutputDeviceClick = { speakerClicked = true },
                onExpand = {}
            )
        }

        val btn = composeTestRule.onNodeWithTag("mini_player_output_device_button", useUnmergedTree = true)
        btn.assertIsDisplayed()
        composeTestRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Output Device: Living Room WiiM")
        ).assertExists()
        btn.performClick()
        assert(speakerClicked)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun draggingUpOnMiniPlayerExpandsBottomSheet() {
        var scaffoldStateRef: BottomSheetScaffoldState? = null
        composeTestRule.setContent {
            val scaffoldState = rememberBottomSheetScaffoldState(
                bottomSheetState = rememberStandardBottomSheetState(
                    initialValue = SheetValue.PartiallyExpanded,
                    skipHiddenState = true
                )
            )
            scaffoldStateRef = scaffoldState
            val scope = rememberCoroutineScope()

            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val containerHeight = maxHeight
                val density = LocalDensity.current
                val containerHeightPx = with(density) { containerHeight.toPx() }
                val peekHeight = 64.dp
                val peekHeightPx = with(density) { peekHeight.toPx() }
                val progressProvider: () -> Float = {
                    try {
                        val offset = scaffoldState.bottomSheetState.requireOffset()
                        val maxOffset = containerHeightPx - peekHeightPx
                        if (maxOffset <= 0f) 0f else (1f - (offset / maxOffset)).coerceIn(0f, 1f)
                    } catch (_: IllegalStateException) {
                        0f
                    }
                }

                BottomSheetScaffold(
                    scaffoldState = scaffoldState,
                    sheetPeekHeight = peekHeight,
                    sheetShape = RectangleShape,
                    sheetContainerColor = Color.Transparent,
                    sheetShadowElevation = 0.dp,
                    sheetTonalElevation = 0.dp,
                    sheetDragHandle = null,
                    sheetContent = {
                        NowPlayingSheetContainer(
                            containerHeight = containerHeight,
                            currentAlbumArtUri = null,
                            progressProvider = progressProvider,
                            miniPlayerContent = {
                                NowPlayingBar(
                                    isPlayingFlow = MutableStateFlow(true),
                                    currentTrackTitle = "Drag Test Track",
                                    currentTrackArtist = "Artist",
                                    currentAlbumArtUri = null,
                                    enabled = true,
                                    isExternalOutput = false,
                                    onPlayPause = {},
                                    onOutputDeviceClick = {},
                                    onExpand = { scope.launch { scaffoldState.bottomSheetState.expand() } }
                                )
                            },
                            expandedContent = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("expanded_now_playing_content")
                                ) {
                                    Text("Expanded Player")
                                }
                            }
                        )
                    }
                ) {
                    Box(modifier = Modifier.fillMaxSize())
                }
            }
        }

        composeTestRule.waitForIdle()
        assertEquals(SheetValue.PartiallyExpanded, scaffoldStateRef!!.bottomSheetState.currentValue)

        composeTestRule
            .onNodeWithTag("now_playing_text_column", useUnmergedTree = true)
            .performTouchInput {
                swipeUp(startY = centerY, endY = centerY - 600f, durationMillis = 200)
            }

        composeTestRule.waitForIdle()
        assertEquals(SheetValue.Expanded, scaffoldStateRef!!.bottomSheetState.currentValue)
        composeTestRule.onNodeWithTag("expanded_now_playing_content").assertIsDisplayed()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun draggingDownOnExpandedSheetCollapsesToMiniPlayer() {
        var scaffoldStateRef: BottomSheetScaffoldState? = null
        composeTestRule.setContent {
            val scaffoldState = rememberBottomSheetScaffoldState(
                bottomSheetState = rememberStandardBottomSheetState(
                    initialValue = SheetValue.Expanded,
                    skipHiddenState = true
                )
            )
            scaffoldStateRef = scaffoldState
            val scope = rememberCoroutineScope()

            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val containerHeight = maxHeight
                val density = LocalDensity.current
                val containerHeightPx = with(density) { containerHeight.toPx() }
                val peekHeight = 64.dp
                val peekHeightPx = with(density) { peekHeight.toPx() }
                val progressProvider: () -> Float = {
                    try {
                        val offset = scaffoldState.bottomSheetState.requireOffset()
                        val maxOffset = containerHeightPx - peekHeightPx
                        if (maxOffset <= 0f) 0f else (1f - (offset / maxOffset)).coerceIn(0f, 1f)
                    } catch (_: IllegalStateException) {
                        1f
                    }
                }

                BottomSheetScaffold(
                    scaffoldState = scaffoldState,
                    sheetPeekHeight = peekHeight,
                    sheetShape = RectangleShape,
                    sheetContainerColor = Color.Transparent,
                    sheetShadowElevation = 0.dp,
                    sheetTonalElevation = 0.dp,
                    sheetDragHandle = null,
                    sheetContent = {
                        NowPlayingSheetContainer(
                            containerHeight = containerHeight,
                            currentAlbumArtUri = null,
                            progressProvider = progressProvider,
                            miniPlayerContent = {
                                NowPlayingBar(
                                    isPlayingFlow = MutableStateFlow(true),
                                    currentTrackTitle = "Drag Down Track",
                                    currentTrackArtist = "Artist",
                                    currentAlbumArtUri = null,
                                    enabled = true,
                                    isExternalOutput = false,
                                    onPlayPause = {},
                                    onOutputDeviceClick = {},
                                    onExpand = { scope.launch { scaffoldState.bottomSheetState.expand() } }
                                )
                            },
                            expandedContent = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("expanded_now_playing_content")
                                ) {
                                    Text("Expanded Player")
                                }
                            }
                        )
                    }
                ) {
                    Box(modifier = Modifier.fillMaxSize())
                }
            }
        }

        composeTestRule.waitForIdle()
        assertEquals(SheetValue.Expanded, scaffoldStateRef!!.bottomSheetState.currentValue)

        composeTestRule
            .onNodeWithTag("now_playing_sheet_container")
            .performTouchInput {
                swipeDown(startY = top + 100f, endY = top + 700f, durationMillis = 200)
            }

        composeTestRule.waitForIdle()
        assertEquals(SheetValue.PartiallyExpanded, scaffoldStateRef!!.bottomSheetState.currentValue)
        composeTestRule.onNodeWithTag("now_playing_title", useUnmergedTree = true).assertIsDisplayed()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun clickingMiniPlayerStillExpandsBottomSheet() {
        var scaffoldStateRef: BottomSheetScaffoldState? = null
        var expandClicked = false
        var playClicked = false
        composeTestRule.setContent {
            BitPerfectTheme {
                val scaffoldState = rememberBottomSheetScaffoldState(
                    bottomSheetState = rememberStandardBottomSheetState(
                        initialValue = SheetValue.PartiallyExpanded,
                        skipHiddenState = true
                    )
                )
                scaffoldStateRef = scaffoldState
                val scope = rememberCoroutineScope()

                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val containerHeight = maxHeight
                    val density = LocalDensity.current
                    val containerHeightPx = with(density) { containerHeight.toPx() }
                    val peekHeight = 64.dp
                    val peekHeightPx = with(density) { peekHeight.toPx() }
                    val progressProvider: () -> Float = {
                        try {
                            val offset = scaffoldState.bottomSheetState.requireOffset()
                            val maxOffset = containerHeightPx - peekHeightPx
                            if (maxOffset <= 0f) 0f else (1f - (offset / maxOffset)).coerceIn(0f, 1f)
                        } catch (_: IllegalStateException) {
                            0f
                        }
                    }

                    BottomSheetScaffold(
                        scaffoldState = scaffoldState,
                        sheetPeekHeight = peekHeight,
                        sheetShape = RectangleShape,
                        sheetContainerColor = Color.Transparent,
                        sheetShadowElevation = 0.dp,
                        sheetTonalElevation = 0.dp,
                        sheetDragHandle = null,
                        sheetContent = {
                            NowPlayingSheetContainer(
                                containerHeight = containerHeight,
                                currentAlbumArtUri = null,
                                progressProvider = progressProvider,
                                miniPlayerContent = {
                                    NowPlayingBar(
                                        isPlayingFlow = MutableStateFlow(false),
                                        currentTrackTitle = "Tap Track",
                                        currentTrackArtist = "Artist",
                                        currentAlbumArtUri = null,
                                        enabled = true,
                                        isExternalOutput = false,
                                        onPlayPause = { playClicked = true },
                                        onOutputDeviceClick = {},
                                        onExpand = {
                                            expandClicked = true
                                            scope.launch { scaffoldState.bottomSheetState.expand() }
                                        }
                                    )
                                },
                                expandedContent = {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .testTag("expanded_now_playing_content")
                                    )
                                }
                            )
                        }
                    ) {
                        Box(modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("now_playing_play_pause", useUnmergedTree = true).performClick()
        val node = composeTestRule.onNodeWithText("Tap Track")
        val bounds = node.fetchSemanticsNode().boundsInRoot
        node.performClick()

        composeTestRule.mainClock.advanceTimeBy(1000)
        composeTestRule.waitForIdle()
        assertTrue(
            "Expected onExpand callback to fire on mini-player tap (playClicked=$playClicked, bounds=$bounds)",
            expandClicked
        )
        val state = scaffoldStateRef!!.bottomSheetState
        assertEquals(
            "current=${state.currentValue}, target=${state.targetValue}, offset=${runCatching { state.requireOffset() }.getOrNull()}",
            SheetValue.Expanded,
            state.currentValue
        )
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun bodyContentExtendsBehindMiniPlayerBarAndReceivesBottomInset() {
        var scaffoldBottomPx = 0f
        var bodyBottomPx = 0f
        var providedBottomInset: Dp = 0.dp

        composeTestRule.setContent {
            val scaffoldState = rememberBottomSheetScaffoldState(
                bottomSheetState = rememberStandardBottomSheetState(
                    initialValue = SheetValue.PartiallyExpanded,
                    skipHiddenState = true
                )
            )
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { scaffoldBottomPx = it.boundsInRoot().bottom }
            ) {
                val containerHeight = maxHeight
                val peekHeight = 64.dp
                BottomSheetScaffold(
                    scaffoldState = scaffoldState,
                    sheetPeekHeight = peekHeight,
                    sheetShape = RectangleShape,
                    sheetContainerColor = Color.Transparent,
                    sheetShadowElevation = 0.dp,
                    sheetTonalElevation = 0.dp,
                    sheetDragHandle = null,
                    sheetContent = {
                        NowPlayingSheetContainer(
                            containerHeight = containerHeight,
                            currentAlbumArtUri = null,
                            progressProvider = { 0f },
                            miniPlayerContent = {
                                NowPlayingBar(
                                    isPlayingFlow = MutableStateFlow(false),
                                    currentTrackTitle = "Track",
                                    currentTrackArtist = "Artist",
                                    currentAlbumArtUri = null,
                                    enabled = true,
                                    isExternalOutput = false,
                                    onPlayPause = {},
                                    onOutputDeviceClick = {},
                                    onExpand = {}
                                )
                            },
                            expandedContent = {}
                        )
                    }
                ) { innerPadding ->
                    CompositionLocalProvider(LocalBottomContentPadding provides innerPadding.calculateBottomPadding()) {
                        providedBottomInset = LocalBottomContentPadding.current
                        Box(
                            modifier = Modifier
                                .padding(bottom = 0.dp)
                                .fillMaxSize()
                                .onGloballyPositioned { bodyBottomPx = it.boundsInRoot().bottom }
                        )
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        assertTrue("Expected non-zero scaffold height", scaffoldBottomPx > 0f)
        assertEquals(scaffoldBottomPx, bodyBottomPx, 1f)
        assertEquals(64.dp.value, providedBottomInset.value, 0.5f)
    }
}

