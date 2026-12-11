package com.bitperfect.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.bitperfect.app.library.AlbumInfo
import com.bitperfect.app.library.ArtistInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArtistScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun moreOptionsMenuTriggersRefreshAndClearArtistInfo() {
        val mockViewModel = Mockito.mock(AppViewModel::class.java)
        val bush = ArtistInfo(
            id = 1L,
            name = "Bush",
            albums = listOf(
                AlbumInfo(10L, "Razorblade Suitcase", null),
                AlbumInfo(11L, "The Science of Things", null)
            )
        )
        val refreshingFlow = MutableStateFlow(false)

        Mockito.`when`(mockViewModel.selectedArtist).thenReturn(MutableStateFlow(bush))
        Mockito.`when`(mockViewModel.selectedArtistThumbnail).thenReturn(MutableStateFlow(null))
        Mockito.`when`(mockViewModel.selectedArtistBio).thenReturn(MutableStateFlow("Some bio"))
        Mockito.`when`(mockViewModel.totalAlbumsCount).thenReturn(MutableStateFlow(2))
        Mockito.`when`(mockViewModel.similarArtists).thenReturn(MutableStateFlow(emptyList()))
        Mockito.`when`(mockViewModel.isRefreshingArtistMetadata).thenReturn(refreshingFlow)

        composeTestRule.setContent {
            ArtistScreen(
                viewModel = mockViewModel,
                onNavigateToAlbum = { _, _ -> },
                onNavigateBack = {}
            )
        }

        composeTestRule.onNodeWithTag("artist_more_options_button").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithTag("artist_refresh_info_menu_item").assertIsDisplayed().performClick()
        Mockito.verify(mockViewModel).refreshSelectedArtistMetadata()

        composeTestRule.onNodeWithTag("artist_more_options_button").performClick()
        composeTestRule.onNodeWithTag("artist_clear_cache_menu_item").assertIsDisplayed().performClick()
        Mockito.verify(mockViewModel).clearSelectedArtistMetadata()

        refreshingFlow.value = true
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("artist_refresh_progress").assertIsDisplayed()
    }
}
