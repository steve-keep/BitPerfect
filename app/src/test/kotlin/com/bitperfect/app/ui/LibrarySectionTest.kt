package com.bitperfect.app.ui



import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.bitperfect.app.library.ArtistInfo
import com.bitperfect.app.library.AlbumInfo
import org.robolectric.shadows.ShadowLooper
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.test.runTest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibrarySectionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun verifyEmptyStateDisplaysMusicNoteAndText() {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val fakeFactory = object : com.bitperfect.app.player.PlayerRepository.MediaControllerFactory { override fun build(context: android.content.Context, token: androidx.media3.session.SessionToken) = com.google.common.util.concurrent.Futures.immediateFuture(org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)) }
        val playerRepo = com.bitperfect.app.player.PlayerRepository(application, fakeFactory)
        val mockViewModel = AppViewModel(application, playerRepo, fakeOutputRepository(application, playerRepo))

        val settingsManager = com.bitperfect.core.utils.SettingsManager(application)
        settingsManager.outputFolderUri = "content://dummy"
        mockViewModel.loadLibrary()

        composeTestRule.setContent {
            LibrarySection(viewModel = mockViewModel)
        }

        composeTestRule.onNodeWithText("No albums found").assertIsDisplayed()
    }

    @Test
    fun verifyNonEmptyStateDisplaysArtistsAndAlbums() = runTest {
        val application = org.robolectric.RuntimeEnvironment.getApplication()

        // Ensure folder configured is false so it doesn't run IO thread loads immediately
        val settingsManager = com.bitperfect.core.utils.SettingsManager(application)
        settingsManager.outputFolderUri = null

        val fakeFactory = object : com.bitperfect.app.player.PlayerRepository.MediaControllerFactory { override fun build(context: android.content.Context, token: androidx.media3.session.SessionToken) = com.google.common.util.concurrent.Futures.immediateFuture(org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)) }
        val playerRepo = com.bitperfect.app.player.PlayerRepository(application, fakeFactory)
        val mockViewModel = AppViewModel(application, playerRepo, fakeOutputRepository(application, playerRepo))

        val albums = listOf(
            AlbumInfo(id = 1L, title = "Test Album", artUri = null)
        )
        val artists = listOf(
            ArtistInfo(id = 1L, name = "Test Artist", albums = albums)
        )

        val artistsFlowField = AppViewModel::class.java.getDeclaredField("_artists")
        artistsFlowField.isAccessible = true
        val flow = artistsFlowField.get(mockViewModel) as MutableStateFlow<List<ArtistInfo>>
        flow.value = artists

        mockViewModel.searchQuery.value = ""

        // Setup output folder so it displays library
        val _isOutputFolderConfiguredField = AppViewModel::class.java.getDeclaredField("_isOutputFolderConfigured")
        _isOutputFolderConfiguredField.isAccessible = true
        val configuredFlow = _isOutputFolderConfiguredField.get(mockViewModel) as MutableStateFlow<Boolean>
        configuredFlow.value = true

        composeTestRule.setContent {
            LibrarySection(viewModel = mockViewModel)
        }

        composeTestRule.mainClock.advanceTimeBy(5000)
        composeTestRule.waitForIdle()
        composeTestRule.mainClock.advanceTimeBy(5000)

        composeTestRule.onNodeWithText("Test Artist").assertIsDisplayed()
        composeTestRule.onNodeWithText("Test Album").assertIsDisplayed()
    }

    @Test
    fun verifyDiagonalAndHorizontalScrollingInLibrarySection() = runTest {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val settingsManager = com.bitperfect.core.utils.SettingsManager(application)
        settingsManager.outputFolderUri = null

        val fakeFactory = object : com.bitperfect.app.player.PlayerRepository.MediaControllerFactory {
            override fun build(context: android.content.Context, token: androidx.media3.session.SessionToken) =
                com.google.common.util.concurrent.Futures.immediateFuture(
                    org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)
                )
        }
        val playerRepo = com.bitperfect.app.player.PlayerRepository(application, fakeFactory)
        val viewModel = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            enablePreviewSampleLibrary = true
        )

        composeTestRule.setContent {
            LibrarySection(viewModel = viewModel)
        }

        composeTestRule.mainClock.advanceTimeBy(1000)
        composeTestRule.waitForIdle()

        // Horizontal touch swipe on the hero carousel should scroll horizontally past the first card
        val firstHeroAlbum = viewModel.latestRippedAlbums.value[0].second
        composeTestRule.onNodeWithText(firstHeroAlbum.title).assertIsDisplayed()
        composeTestRule.onNode(hasTestTag("latest_ripped_row"))
            .performTouchInput { swipeLeft() }
        composeTestRule.waitForIdle()
        val anyLaterHeroDisplayed = viewModel.latestRippedAlbums.value.drop(1).any { (_, album) ->
            runCatching {
                composeTestRule.onNodeWithText(album.title).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        org.junit.Assert.assertTrue("Expected hero carousel to scroll to a later album", anyLaterHeroDisplayed)

        // Diagonal-vertical touch gesture starting directly on top of a horizontal row should yield to vertical scroll
        val recentNodeBefore = composeTestRule.onNode(hasTestTag("recently_played_row")).fetchSemanticsNode()
        val recentTopBefore = recentNodeBefore.positionInRoot.y
        composeTestRule.onNode(hasTestTag("recently_played_row"))
            .performTouchInput {
                val start = Offset(recentNodeBefore.size.width * 0.5f, recentNodeBefore.size.height * 0.5f)
                down(start)
                moveBy(Offset(20f, -220f))
                up()
            }
        composeTestRule.waitForIdle()
        val recentTopAfter = composeTestRule.onNode(hasTestTag("recently_played_row")).fetchSemanticsNode().positionInRoot.y
        org.junit.Assert.assertTrue(
            "Expected diagonal-vertical swipe to scroll vertically (top moved from $recentTopBefore to $recentTopAfter)",
            recentTopAfter < recentTopBefore
        )

        // Scroll horizontally via semantics to the last album of the first artist
        val firstArtist = viewModel.artists.value.first()
        composeTestRule.onNode(hasTestTag("library_vertical_list"))
            .performScrollToNode(hasText(firstArtist.name))
        val firstRowTag = "artist_row_${firstArtist.id}"
        composeTestRule.onNode(hasTestTag(firstRowTag))
            .performScrollToNode(hasText(firstArtist.albums.last().title))
        composeTestRule.onNodeWithText(firstArtist.albums.last().title).assertIsDisplayed()

        // Scroll vertically all the way to the last artist
        val lastArtist = viewModel.artists.value.last()
        composeTestRule.onNode(hasTestTag("library_vertical_list"))
            .performScrollToNode(hasText(lastArtist.name))
        composeTestRule.onNodeWithText(lastArtist.name).assertIsDisplayed()
    }

    @Test
    fun verifyHorizontalRowHasInertiaAfterRelease() = runTest {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val settingsManager = com.bitperfect.core.utils.SettingsManager(application)
        settingsManager.outputFolderUri = null

        val fakeFactory = object : com.bitperfect.app.player.PlayerRepository.MediaControllerFactory {
            override fun build(context: android.content.Context, token: androidx.media3.session.SessionToken) =
                com.google.common.util.concurrent.Futures.immediateFuture(
                    org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)
                )
        }
        val playerRepo = com.bitperfect.app.player.PlayerRepository(application, fakeFactory)
        val viewModel = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            enablePreviewSampleLibrary = true
        )

        composeTestRule.setContent {
            LibrarySection(viewModel = viewModel)
        }

        composeTestRule.mainClock.advanceTimeBy(1000)
        composeTestRule.waitForIdle()

        val rowNode = composeTestRule.onNode(hasTestTag("recently_played_row")).fetchSemanticsNode()
        val rowWidth = rowNode.size.width.toFloat()
        val rowMidY = rowNode.size.height * 0.5f

        val secondRecentTitle = when (val item = viewModel.recentlyPlayedAlbums.value[1]) {
            is com.bitperfect.app.library.RecentlyPlayedItem.AlbumItem -> item.album.title
            is com.bitperfect.app.library.RecentlyPlayedItem.ArtistGroupItem -> item.artistName
        }

        composeTestRule.mainClock.autoAdvance = false
        try {
            composeTestRule.onNode(hasTestTag("recently_played_row"))
                .performTouchInput {
                    down(Offset(rowWidth * 0.85f, rowMidY))
                    advanceEventTime(16L)
                    moveTo(Offset(rowWidth * 0.65f, rowMidY))
                    advanceEventTime(16L)
                    moveTo(Offset(rowWidth * 0.45f, rowMidY))
                    advanceEventTime(16L)
                    moveTo(Offset(rowWidth * 0.25f, rowMidY))
                    advanceEventTime(16L)
                    moveTo(Offset(rowWidth * 0.10f, rowMidY))
                    up()
                }
            composeTestRule.mainClock.advanceTimeByFrame()

            val leftAtRelease = runCatching {
                composeTestRule.onNodeWithText(secondRecentTitle).fetchSemanticsNode().positionInRoot.x
            }.getOrNull()

            // Advance clock with no finger contact to allow fling inertia to coast further
            repeat(25) {
                composeTestRule.mainClock.advanceTimeByFrame()
            }

            val leftAfterCoast = runCatching {
                composeTestRule.onNodeWithText(secondRecentTitle).fetchSemanticsNode().positionInRoot.x
            }.getOrNull()

            val scrolledFurther = if (leftAtRelease != null && leftAfterCoast != null) {
                leftAfterCoast < leftAtRelease - 20f
            } else {
                // Scrolled completely past secondRecentTitle into later items
                viewModel.recentlyPlayedAlbums.value.drop(3).any { item ->
                    val label = when (item) {
                        is com.bitperfect.app.library.RecentlyPlayedItem.AlbumItem -> item.album.title
                        is com.bitperfect.app.library.RecentlyPlayedItem.ArtistGroupItem -> item.artistName
                    }
                    runCatching {
                        composeTestRule.onNodeWithText(label).assertIsDisplayed()
                        true
                    }.getOrDefault(false)
                }
            }
            org.junit.Assert.assertTrue(
                "Expected horizontal album row to continue scrolling with inertia after finger lift (atRelease=$leftAtRelease, afterCoast=$leftAfterCoast)",
                scrolledFurther
            )
        } finally {
            composeTestRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun verifyHeaderContentAndTopPaddingSupport() = runTest {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val settingsManager = com.bitperfect.core.utils.SettingsManager(application)
        settingsManager.outputFolderUri = null

        val fakeFactory = object : com.bitperfect.app.player.PlayerRepository.MediaControllerFactory {
            override fun build(context: android.content.Context, token: androidx.media3.session.SessionToken) =
                com.google.common.util.concurrent.Futures.immediateFuture(
                    org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)
                )
        }
        val playerRepo = com.bitperfect.app.player.PlayerRepository(application, fakeFactory)
        val viewModel = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            enablePreviewSampleLibrary = true
        )

        composeTestRule.setContent {
            LibrarySection(
                viewModel = viewModel,
                topContentPadding = 64.dp,
                headerContent = {
                    androidx.compose.material3.Text("Custom Drive Header")
                }
            )
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Custom Drive Header").assertIsDisplayed()
        composeTestRule.onNodeWithText("Search artists or albums").assertIsDisplayed()
    }

    @Test
    fun verifyClickingArtistHeaderInvokesOnArtistClick() = runTest {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        val settingsManager = com.bitperfect.core.utils.SettingsManager(application)
        settingsManager.outputFolderUri = null

        val fakeFactory = object : com.bitperfect.app.player.PlayerRepository.MediaControllerFactory {
            override fun build(context: android.content.Context, token: androidx.media3.session.SessionToken) =
                com.google.common.util.concurrent.Futures.immediateFuture(
                    org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)
                )
        }
        val playerRepo = com.bitperfect.app.player.PlayerRepository(application, fakeFactory)
        val viewModel = AppViewModel(
            application = application,
            playerRepository = playerRepo,
            outputRepository = fakeOutputRepository(application, playerRepo),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            enablePreviewSampleLibrary = false
        )

        val artistsField = AppViewModel::class.java.getDeclaredField("_artists")
        artistsField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (artistsField.get(viewModel) as MutableStateFlow<List<ArtistInfo>>).value = listOf(
            ArtistInfo(id = 77L, name = "Miles Davis", albums = listOf(AlbumInfo(id = 10L, title = "Kind of Blue", artUri = null)))
        )
        val configuredField = AppViewModel::class.java.getDeclaredField("_isOutputFolderConfigured")
        configuredField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (configuredField.get(viewModel) as MutableStateFlow<Boolean>).value = true

        var clickedArtist: String? = null
        composeTestRule.setContent {
            LibrarySection(
                viewModel = viewModel,
                onArtistClick = { clickedArtist = it }
            )
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNode(hasTestTag("artist_header_77")).performClick()
        org.junit.Assert.assertEquals("Miles Davis", clickedArtist)
    }
}
