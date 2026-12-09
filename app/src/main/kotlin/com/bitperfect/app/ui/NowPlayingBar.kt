package com.bitperfect.app.ui

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.bitperfect.app.ui.theme.VerificationGreen
import androidx.compose.material3.IconButton

val LocalBottomContentPadding = compositionLocalOf { 0.dp }

@Composable
fun NowPlayingBar(
    isPlayingFlow: StateFlow<Boolean>,
    currentTrackTitle: String?,
    currentTrackArtist: String?,
    currentAlbumArtUri: Uri?,
    enabled: Boolean,
    isExternalOutput: Boolean,
    onPlayPause: () -> Unit,
    onOutputDeviceClick: () -> Unit,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
    primaryColor: Color = MaterialTheme.colorScheme.primary,
    activeOutputName: String? = null
) {
    val isPlaying by isPlayingFlow.collectAsState()

    Surface(
        modifier = modifier
            .fillMaxWidth(),
        color = Color.Transparent,
        tonalElevation = 0.dp
    ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            bottom = WindowInsets.navigationBars
                                .asPaddingValues()
                                .calculateBottomPadding()
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clickable(onClick = onExpand)
                            .padding(
                                top = 8.dp,
                                start = 16.dp,
                                bottom = 8.dp
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (currentAlbumArtUri != null) {
                            AsyncImage(
                                model = ImageRequest.Builder(LocalContext.current)
                                    .data(currentAlbumArtUri)
                                    .allowHardware(false)
                                    .build(),
                                contentDescription = "Album Art",
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                contentScale = ContentScale.Crop
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0xFF141414))
                            )
                        }

                        Spacer(modifier = Modifier.width(16.dp))

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .testTag("now_playing_text_column")
                        ) {
                            Text(
                                text = currentTrackTitle ?: "",
                                style = MaterialTheme.typography.bodyLarge,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("now_playing_title")
                            )
                            if (!currentTrackArtist.isNullOrEmpty()) {
                                Text(
                                    text = currentTrackArtist,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color.White.copy(alpha = 0.7f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("now_playing_artist")
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = onOutputDeviceClick,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("mini_player_output_device_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Speaker,
                            contentDescription = if (!activeOutputName.isNullOrBlank()) {
                                "Output Device: $activeOutputName"
                            } else {
                                "Output Device"
                            },
                            tint = if (isExternalOutput) primaryColor else Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    val interactionSource = remember { MutableInteractionSource() }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .padding(end = 16.dp)
                            .size(48.dp)
                            .clip(CircleShape)
                            .testTag("now_playing_play_pause")
                            .semantics { role = Role.Button }
                            .clickable(
                                interactionSource = interactionSource,
                                indication = LocalIndication.current,
                                enabled = enabled,
                                onClick = onPlayPause
                            )
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.White.copy(alpha = if (enabled) 1f else 0.4f),
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
    }
}

@Composable
fun NowPlayingSheetContainer(
    containerHeight: Dp,
    currentAlbumArtUri: Uri?,
    progressProvider: () -> Float,
    miniPlayerContent: @Composable () -> Unit,
    expandedContent: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val showScreen by remember { derivedStateOf { progressProvider() > 0.01f } }
    val showBar by remember { derivedStateOf { progressProvider() < 0.5f } }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(containerHeight)
            .testTag("now_playing_sheet_container")
    ) {
        // Shared Blurred Album Art / Frosted Background
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = progressProvider()
                    val cornerPx = with(density) { (24.dp * (1f - p)).toPx() }
                    clip = true
                    shape = RoundedCornerShape(
                        topStart = cornerPx,
                        topEnd = cornerPx,
                        bottomStart = 0f,
                        bottomEnd = 0f
                    )
                    alpha = 0.88f + 0.12f * (p * 4f).coerceIn(0f, 1f)
                }
        ) {
            if (currentAlbumArtUri != null) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(currentAlbumArtUri)
                        .allowHardware(false)
                        .crossfade(true)
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .blur(50.dp)
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.7f))
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF191C20))
                )
            }
        }

        if (showScreen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = progressProvider() }
            ) {
                expandedContent()
            }
        }

        if (showBar) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .graphicsLayer { alpha = (1f - progressProvider() * 2f).coerceIn(0f, 1f) }
            ) {
                miniPlayerContent()
            }
        }
    }
}

