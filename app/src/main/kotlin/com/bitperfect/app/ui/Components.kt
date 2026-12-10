package com.bitperfect.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.scrollToIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import com.bitperfect.app.usb.DriveStatus
import com.bitperfect.app.R
import com.bitperfect.app.library.AlbumInfo
import com.bitperfect.core.models.DiscToc
import com.bitperfect.core.models.DiscMetadata
import androidx.compose.ui.graphics.Color
import com.bitperfect.app.ui.theme.TextSecondary
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.res.painterResource
import androidx.core.graphics.drawable.toBitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import coil.compose.SubcomposeAsyncImage
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Eject
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign

private const val HORIZONTAL_LOCK_BIAS = 1.25f

private fun Modifier.axisLockedHorizontalScroll(
    state: LazyListState,
    flingBehavior: FlingBehavior
): Modifier = composed {
    val scope = rememberCoroutineScope()
    this
        .semantics {
            scrollBy { x, _ ->
                if (x != 0f) {
                    state.dispatchRawDelta(x)
                    true
                } else {
                    false
                }
            }
            scrollToIndex { targetIndex ->
                if (targetIndex in 0 until state.layoutInfo.totalItemsCount) {
                    scope.launch { state.scrollToItem(targetIndex) }
                    true
                } else {
                    false
                }
            }
        }
        .pointerInput(state, flingBehavior) {
            val touchSlop = viewConfiguration.touchSlop
            val maxVelocity = viewConfiguration.maximumFlingVelocity
            val velocityTracker = VelocityTracker()
            var activeScrollJob: Job? = null

            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (activeScrollJob?.isActive == true) {
                    activeScrollJob?.cancel()
                    activeScrollJob = null
                }

                velocityTracker.resetTracking()
                velocityTracker.addPointerInputChange(down)

                var activePointerId = down.id
                val startPos = down.position
                var lockedHorizontal = false
                var dragChannel: Channel<Float>? = null
                var flingVelocityDeferred: CompletableDeferred<Float>? = null

                fun startHorizontalScrollSession(initialDelta: Float = 0f) {
                    val channel = Channel<Float>(Channel.UNLIMITED)
                    val velocityDeferred = CompletableDeferred<Float>()
                    dragChannel = channel
                    flingVelocityDeferred = velocityDeferred
                    if (initialDelta != 0f) {
                        channel.trySend(initialDelta)
                    }
                    activeScrollJob = scope.launch {
                        state.scroll(MutatePriority.UserInput) {
                            while (isActive) {
                                val step = channel.receive()
                                if (step.isNaN()) break
                                scrollBy(step)
                            }
                            val flingVelocity = velocityDeferred.await()
                            if (flingVelocity != 0f) {
                                with(flingBehavior) {
                                    performFling(flingVelocity)
                                }
                            }
                        }
                    }
                }

                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == activePointerId }
                            ?: event.changes.firstOrNull { it.pressed }?.also {
                                activePointerId = it.id
                            }
                            ?: break

                        if (change.isConsumed) break

                        velocityTracker.addPointerInputChange(change)

                        if (!change.pressed) {
                            val totalDx = change.position.x - startPos.x
                            val totalDy = change.position.y - startPos.y
                            val isFastHorizontalFlick = !lockedHorizontal &&
                                (abs(totalDx) >= touchSlop || abs(totalDy) >= touchSlop) &&
                                abs(totalDx) > abs(totalDy) * HORIZONTAL_LOCK_BIAS

                            if (lockedHorizontal || isFastHorizontalFlick) {
                                val velocityX = velocityTracker.calculateVelocity(
                                    Velocity(maxVelocity, maxVelocity)
                                ).x
                                if (!lockedHorizontal) {
                                    startHorizontalScrollSession(-totalDx)
                                }
                                flingVelocityDeferred?.complete(-velocityX)
                                dragChannel?.trySend(Float.NaN)
                                dragChannel?.close()
                                dragChannel = null
                            }
                            break
                        }

                        val delta = change.positionChange()
                        if (!lockedHorizontal) {
                            val totalDx = change.position.x - startPos.x
                            val totalDy = change.position.y - startPos.y
                            if (abs(totalDx) >= touchSlop || abs(totalDy) >= touchSlop) {
                                if (abs(totalDx) > abs(totalDy) * HORIZONTAL_LOCK_BIAS) {
                                    lockedHorizontal = true
                                    change.consume()
                                    startHorizontalScrollSession(-delta.x)
                                } else {
                                    // Vertical or steep diagonal gesture: yield immediately to parent LazyColumn
                                    break
                                }
                            }
                        } else {
                            change.consume()
                            if (delta.x != 0f) {
                                dragChannel?.trySend(-delta.x)
                            }
                        }
                    }
                } finally {
                    flingVelocityDeferred?.complete(0f)
                    dragChannel?.trySend(Float.NaN)
                    dragChannel?.close()
                }
            }
        }
}

@Composable
private fun CoverThumbnail(
    modelData: Any?,
    contentDescription: String?,
    targetSizeDp: Dp,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop
) {
    val context = LocalContext.current
    val targetSizePx = with(LocalDensity.current) { targetSizeDp.roundToPx() }.coerceAtLeast(64)
    val request = remember(context, modelData, targetSizePx) {
        ImageRequest.Builder(context)
            .data(modelData)
            .size(targetSizePx)
            .precision(Precision.INEXACT)
            .crossfade(false)
            .diskCachePolicy(CachePolicy.ENABLED)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        modifier = modifier,
        contentScale = contentScale,
        placeholder = ColorPainter(Color(0xFF141414)),
        error = ColorPainter(Color(0xFF141414))
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> Sliderow(
    items: List<T>,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    key: ((T) -> Any)? = null,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(0.dp),
    itemContent: @Composable (T) -> Unit
) {
    val snappingLayout = remember(state) {
        SnapLayoutInfoProvider(state, SnapPosition.Start)
    }
    val flingBehavior = rememberSnapFlingBehavior(snappingLayout)

    LazyRow(
        modifier = modifier.axisLockedHorizontalScroll(state, flingBehavior),
        state = state,
        userScrollEnabled = false,
        contentPadding = contentPadding,
        horizontalArrangement = horizontalArrangement,
        flingBehavior = flingBehavior
    ) {
        items(items = items, key = key) { item ->
            itemContent(item)
        }
    }
}

@Composable
fun throbbingBackgroundModifier(): Modifier {
    val infiniteTransition = rememberInfiniteTransition()
    val color by infiniteTransition.animateColor(
        initialValue = Color(0xFF141414),
        targetValue = Color(0xFF2A2A2A),
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "throbbing color"
    )
    return Modifier.background(color)
}

@Composable
fun AlbumHeader(
    onSaveClick: () -> Unit = {},
    title: String,
    artistName: String,
    coverArtUrl: String?,
    trackCount: Int,
    isCdMode: Boolean = false,
    isRipping: Boolean = false,
    overallProgress: Float = 0f,
    ripStatusText: String? = null,
    isFullyVerified: Boolean = false,
    isMissingTracks: Boolean = false,
    isAlbumPlaying: Boolean = false,
    isAwaitingEject: Boolean = false,
    onEjectClick: () -> Unit = {},
    modifier: Modifier = Modifier,
    onArtistClick: () -> Unit = {},
    onPlayClick: () -> Unit = {},
    onStopRipClick: () -> Unit = {},
    dominantColor: Color = Color(0xFF141414),
    primaryColor: Color = MaterialTheme.colorScheme.primary
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.radialGradient(
                    colors = listOf(dominantColor.copy(alpha = 0.5f), Color.Transparent),
                    radius = 800f
                )
            )
            .padding(
                top = 16.dp + WindowInsets.statusBars.asPaddingValues().calculateTopPadding(),
                bottom = 16.dp,
                start = 16.dp,
                end = 16.dp
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            AsyncImage(
                model = coil.request.ImageRequest.Builder(LocalContext.current)
                    .data(coverArtUrl)
                    .allowHardware(false)
                    .crossfade(true)
                    .build(),
                contentDescription = title,
                modifier = Modifier
                    .size(240.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop,
                placeholder = ColorPainter(Color(0xFF141414)),
                error = ColorPainter(Color(0xFF141414))
            )
            Spacer(modifier = Modifier.height(24.dp))

            val verifiedIconId = "verified_icon"
            val missingIconId = "missing_icon"
            val textToDisplay = buildAnnotatedString {
                append(title)
                if (isMissingTracks && !isCdMode) {
                    append(" ")
                    appendInlineContent(missingIconId, "[icon]")
                } else if (isFullyVerified && !isCdMode) {
                    append(" ")
                    appendInlineContent(verifiedIconId, "[icon]")
                }
            }

            val inlineContent = mapOf(
                Pair(
                    verifiedIconId,
                    InlineTextContent(
                        Placeholder(
                            width = 24.sp,
                            height = 24.sp,
                            placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Verified,
                            contentDescription = "AccurateRip Verified",
                            tint = com.bitperfect.app.ui.theme.VerificationGreen,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                ),
                Pair(
                    missingIconId,
                    InlineTextContent(
                        Placeholder(
                            width = 110.sp,
                            height = 24.sp,
                            placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                        )
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.height(24.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Warning,
                                    contentDescription = "Tracks Missing",
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Missing Tracks",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                )
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = textToDisplay,
                    inlineContent = inlineContent,
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = artistName,
                style = MaterialTheme.typography.titleMedium,
                color = primaryColor,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.clickable { onArtistClick() }
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "$trackCount Tracks",
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0x99FFFFFF),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Spacer(modifier = Modifier.height(24.dp))
            if (isRipping) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        LinearProgressIndicator(
                            progress = { overallProgress },
                            modifier = Modifier
                                .weight(1f)
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = primaryColor,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        IconButton(onClick = onStopRipClick) {
                            Icon(
                                imageVector = Icons.Default.Clear,
                                contentDescription = "Stop Rip",
                                tint = Color.White
                            )
                        }
                    }
                    if (!ripStatusText.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = ripStatusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xB3FFFFFF),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("header_rip_status_text")
                        )
                    }
                }
            } else if (isAwaitingEject) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = Color(0xFFFFC107),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Eject disc to save to library",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFFFC107)
                        )
                    }
                    IconButton(onClick = onEjectClick) {
                        Icon(
                            imageVector = Icons.Default.Eject,
                            contentDescription = "Eject disc",
                            tint = Color.White
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = if (isCdMode) onSaveClick else onPlayClick,
                        modifier = Modifier
                            .size(56.dp)
                            .background(
                                color = primaryColor,
                                shape = androidx.compose.foundation.shape.CircleShape
                            )
                    ) {
                        if (isCdMode) {
                            Icon(
                                Icons.Default.Download,
                                contentDescription = "Save Disc",
                                tint = Color.Black,
                                modifier = Modifier.size(32.dp)
                            )
                        } else {
                            Icon(
                                if (isAlbumPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (isAlbumPlaying) "Pause" else "Play",
                                tint = Color.Black,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RipProgressContent(
    bannerState: RipBannerState,
    onStopRipClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Artwork thumbnail
        if (bannerState.artworkBytes != null) {
            Image(
                bitmap = BitmapFactory.decodeByteArray(
                    bannerState.artworkBytes, 0, bannerState.artworkBytes.size
                ).asImageBitmap(),
                contentDescription = null,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Album,
                    contentDescription = null
                )
            }
        }

        Spacer(modifier = Modifier.width(16.dp))

        // Text and progress
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = "Ripping ${bannerState.completedTracks} of ${bannerState.totalTracks} tracks",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            LinearProgressIndicator(
                progress = { bannerState.overallProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                color = Color(0xFF3DDC68),
                trackColor = Color(0xFF2A2A2A)
            )
            Text(
                text = bannerState.artistName,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0x99FFFFFF)
            )
            Text(
                text = bannerState.totalTracksLabel,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0x66FFFFFF)
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        IconButton(onClick = onStopRipClick) {
            Icon(
                imageVector = Icons.Default.Clear,
                contentDescription = "Stop Rip",
                tint = Color.White
            )
        }
    }
}

@Composable
private fun DiscReadyCard(
    toc: DiscToc?,
    discMetadata: DiscMetadata?,
    coverArtUrl: String?,
    isKeyDisc: Boolean = false,
    onClick: () -> Unit = {},
    onEjectClick: () -> Unit = {}
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF141414)),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color(0xFF2A2A2A)),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(16.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SubcomposeAsyncImage(
                model = coil.request.ImageRequest.Builder(LocalContext.current)
                    .data(coverArtUrl)
                    .allowHardware(false)
                    .crossfade(true)
                    .build(),
                contentDescription = discMetadata?.albumTitle ?: "Album Art",
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop,
                loading = {
                    Box(modifier = Modifier.fillMaxSize().then(throbbingBackgroundModifier()))
                },
                error = {
                    Box(modifier = Modifier.fillMaxSize().then(throbbingBackgroundModifier()))
                }
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = discMetadata?.albumTitle ?: "Disc Ready",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isKeyDisc) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.Default.Verified,
                            contentDescription = "AccurateRip Verified",
                            tint = Color(0xFF3DDC68)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = discMetadata?.artistName ?: "Looking up metadata…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0x99FFFFFF),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = toc?.let { "${it.trackCount} tracks" } ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0x66FFFFFF)
                )
            }
            IconButton(onClick = onEjectClick) {
                Icon(
                    imageVector = Icons.Default.Eject,
                    contentDescription = "Eject Disc",
                    tint = Color.White
                )
            }
        }
    }
}

@Composable
fun DeviceList(
    modifier: Modifier = Modifier,
    viewModel: AppViewModel,
    bannerState: RipBannerState,
    unknownOffsetDrive: com.bitperfect.app.usb.DriveInfo? = null,
    onEnterOffsetClick: () -> Unit = {},
    onCalibrateOffsetClick: () -> Unit = {},
    onNavigateToTrackList: () -> Unit = {},
    onViewCd: () -> Unit = {}
) {
    val driveStatus by viewModel.driveStatus.collectAsState()
    val discMetadata by viewModel.discMetadata.collectAsState()
    val coverArtUrl by viewModel.coverArtUrl.collectAsState()
    val isKeyDisc by viewModel.isKeyDisc.collectAsState()

    if (driveStatus !is DriveStatus.NoDrive) {
        val isSimulationMode = driveStatus.info?.devicePath == com.bitperfect.app.usb.VirtualCdTransport.VIRTUAL_DEVICE_PATH
        Column(modifier = modifier) {
            if (isSimulationMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("simulation_mode_badge")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Album,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "SIMULATION MODE",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                    if (driveStatus is DriveStatus.Open || driveStatus is DriveStatus.Empty) {
                        TextButton(
                            onClick = { com.bitperfect.app.usb.DeviceStateManager.reloadVirtualTray() },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text("Reload Virtual Disc")
                        }
                    }
                }
            }
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (bannerState.isVisible) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF141414)),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0xFF2A2A2A)),
                        modifier = Modifier.fillMaxWidth().clickable {
                            viewModel.viewCdTracks()
                            onNavigateToTrackList()
                        }
                    ) {
                        RipProgressContent(
                            bannerState = bannerState,
                            onStopRipClick = {
                                viewModel.cancelRip(true)
                                viewModel.ejectDrive()
                            }
                        )
                    }
                } else {
                    when (val currentStatus = driveStatus) {
                        is DriveStatus.NoDrive -> { /* Should not be reached, handled above */ }
                        is DriveStatus.Connecting -> DriveStatusCard(
                            icon = Icons.Outlined.HourglassEmpty,
                            headline = "Connecting…",
                            subtitle = "Detecting drive capabilities",
                            showSpinner = true
                        )
                    is DriveStatus.PermissionDenied -> DriveStatusCard(
                        icon = Icons.Outlined.Lock,
                        headline = "Access Denied",
                        subtitle = "Re-connect and allow access when prompted"
                    )
                    is DriveStatus.NotOptical -> DriveStatusCard(
                        icon = Icons.Outlined.DeviceUnknown,
                        headline = "Unsupported Device",
                        subtitle = "Connected device is not a CD drive"
                    )
                    is DriveStatus.Empty -> DriveStatusCard(
                        icon = Icons.Outlined.Album,
                        headline = "No Disc Inserted",
                        subtitle = "Insert a CD to continue"
                    )
                    is DriveStatus.Open -> DriveStatusCard(
                        icon = Icons.Default.Eject,
                        headline = "Tray Open",
                        subtitle = "Insert a CD and close the tray"
                    )
                    is DriveStatus.SpinningUp -> DriveStatusCard(
                        icon = Icons.Outlined.HourglassBottom,
                        headline = "Spinning Up…",
                        subtitle = "Reading disc information",
                        showSpinner = true
                    )
                    is DriveStatus.DetectingDisc -> DriveStatusCard(
                        icon = Icons.Outlined.HourglassBottom,
                        headline = "Detecting Disc…",
                        subtitle = "Reading disc information",
                        showSpinner = true
                    )
                    is DriveStatus.Ejecting -> DriveStatusCard(
                        icon = Icons.Default.Eject,
                        headline = "Ejecting…",
                        subtitle = "Opening disc tray",
                        showSpinner = true
                    )
                    is DriveStatus.DiscReady -> {
                        DiscReadyCard(
                            toc = currentStatus.toc,
                            discMetadata = discMetadata,
                            coverArtUrl = coverArtUrl,
                            isKeyDisc = isKeyDisc,
                            onClick = {
                                viewModel.viewCdTracks()
                                onViewCd()
                            },
                            onEjectClick = {
                                viewModel.ejectDrive()
                            }
                        )
                    }
                        is DriveStatus.Error -> DriveStatusCard(
                            icon = Icons.Outlined.ErrorOutline,
                            headline = "Drive Error",
                            subtitle = currentStatus.message
                        )
                    }
                }
            }
            if (unknownOffsetDrive != null && !bannerState.isVisible) {
                Spacer(modifier = Modifier.height(10.dp))
                UnknownDriveOffsetBanner(
                    driveInfo = unknownOffsetDrive,
                    onEnterOffsetClick = onEnterOffsetClick,
                    onCalibrateClick = onCalibrateOffsetClick
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibrarySection(
    viewModel: AppViewModel,
    modifier: Modifier = Modifier,
    topContentPadding: Dp = 0.dp,
    headerContent: (@Composable () -> Unit)? = null,
    onAlbumClick: (AlbumInfo) -> Unit = {},
    onArtistClick: (String) -> Unit = {}
) {
    val isConfigured by viewModel.isOutputFolderConfigured.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val filteredArtists by viewModel.filteredArtists.collectAsStateWithLifecycle()
    val recentlyPlayedAlbums by viewModel.recentlyPlayedAlbums.collectAsStateWithLifecycle()
    val rediscoverAlbums by viewModel.rediscoverAlbums.collectAsStateWithLifecycle()
    val latestRippedAlbums by viewModel.latestRippedAlbums.collectAsStateWithLifecycle()

    val focusManager = LocalFocusManager.current
    val verticalListState = rememberLazyListState()

    LaunchedEffect(verticalListState.isScrollInProgress) {
        if (verticalListState.isScrollInProgress) {
            focusManager.clearFocus()
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val availableWidth = maxWidth
        val defaultAlbumWidth = remember(availableWidth) {
            ((availableWidth - 72.dp) / 3.5f).coerceAtLeast(72.dp)
        }
        val heroItemWidth = remember(defaultAlbumWidth) {
            (defaultAlbumWidth * 3) + 32.dp
        }
        val wideAlbumWidth = remember(defaultAlbumWidth) {
            (defaultAlbumWidth * 2) + 16.dp
        }

        val bottomInset = LocalBottomContentPadding.current

        if (!isConfigured) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = topContentPadding)
            ) {
                headerContent?.invoke()
                Box(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(bottom = bottomInset)
                ) {
                    Text(
                        "Set an output folder in Settings to browse your library",
                        Modifier.align(Alignment.Center),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                state = verticalListState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("library_vertical_list"),
                contentPadding = PaddingValues(top = topContentPadding, bottom = bottomInset + 24.dp)
            ) {
                if (headerContent != null) {
                    item(key = "device_header", contentType = "device_header") {
                        headerContent()
                    }
                }
                item(key = "search_bar", contentType = "search_bar") {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { viewModel.searchQuery.value = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        placeholder = { Text("Search artists or albums") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = "Search") },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { viewModel.searchQuery.value = "" }) {
                                    Icon(Icons.Default.Clear, contentDescription = "Clear search")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = Color.DarkGray
                        )
                    )
                }

                if (filteredArtists.isEmpty()) {
                    item(key = "empty_state", contentType = "empty_state") {
                        Box(Modifier.fillParentMaxSize()) {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(horizontal = 16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MusicNote,
                                    contentDescription = null,
                                    modifier = Modifier.size(48.dp),
                                    tint = Color.White
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = "No albums found",
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyLarge
                                )
                            }
                        }
                    }
                } else {
                    if (searchQuery.isBlank() && latestRippedAlbums.isNotEmpty()) {
                        item(key = "latest_ripped_carousel", contentType = "hero_carousel") {
                            val heroRowState = rememberLazyListState()
                            Sliderow(
                                items = latestRippedAlbums,
                                state = heroRowState,
                                key = { (_, album) -> "hero_${album.id}" },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 16.dp, bottom = 16.dp)
                                    .testTag("latest_ripped_row"),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp)
                            ) { (artist, album) ->
                                Box(
                                    modifier = Modifier
                                        .width(heroItemWidth)
                                        .aspectRatio(2.2f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color(0xFF141414))
                                        .clickable { onAlbumClick(album) }
                                ) {
                                    CoverThumbnail(
                                        modelData = album.artUri,
                                        contentDescription = null,
                                        targetSizeDp = 72.dp,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .alpha(0.35f)
                                    )

                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .drawBehind {
                                                drawRect(
                                                    brush = Brush.horizontalGradient(
                                                        colors = listOf(
                                                            Color.Black.copy(alpha = 0.25f),
                                                            Color.Black.copy(alpha = 0.72f)
                                                        )
                                                    )
                                                )
                                            }
                                    )

                                    Row(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CoverThumbnail(
                                            modelData = album.artUri,
                                            contentDescription = album.title,
                                            targetSizeDp = 128.dp,
                                            modifier = Modifier
                                                .fillMaxHeight()
                                                .aspectRatio(1f)
                                                .clip(RoundedCornerShape(8.dp))
                                        )

                                        Spacer(modifier = Modifier.width(16.dp))

                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Text(
                                                text = album.title,
                                                style = MaterialTheme.typography.titleLarge,
                                                color = Color.White,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = artist.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = TextSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (searchQuery.isBlank() && recentlyPlayedAlbums.isNotEmpty()) {
                        item(key = "recently_played_section", contentType = "album_row_section") {
                            val rowState = rememberLazyListState()
                            val flingBehavior = ScrollableDefaults.flingBehavior()
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "Recently Played",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                                )
                                LazyRow(
                                    state = rowState,
                                    userScrollEnabled = false,
                                    flingBehavior = flingBehavior,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 16.dp)
                                        .axisLockedHorizontalScroll(rowState, flingBehavior)
                                        .testTag("recently_played_row"),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    contentPadding = PaddingValues(horizontal = 16.dp)
                                ) {
                                    items(
                                        items = recentlyPlayedAlbums,
                                        key = { item ->
                                            when (item) {
                                                is com.bitperfect.app.library.RecentlyPlayedItem.AlbumItem -> "recent_album_${item.album.id}"
                                                is com.bitperfect.app.library.RecentlyPlayedItem.ArtistGroupItem -> "recent_artist_${item.artistName}"
                                            }
                                        }
                                    ) { item ->
                                        when (item) {
                                            is com.bitperfect.app.library.RecentlyPlayedItem.AlbumItem -> {
                                                AlbumGridTile(
                                                    title = item.album.title,
                                                    artModel = item.album.artUri,
                                                    width = defaultAlbumWidth,
                                                    isCircular = false,
                                                    onClick = { onAlbumClick(item.album) }
                                                )
                                            }
                                            is com.bitperfect.app.library.RecentlyPlayedItem.ArtistGroupItem -> {
                                                AlbumGridTile(
                                                    title = item.artistName,
                                                    artModel = item.thumbnailUrl,
                                                    width = defaultAlbumWidth,
                                                    isCircular = true,
                                                    onClick = { onArtistClick(item.artistName) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (searchQuery.isBlank() && rediscoverAlbums.isNotEmpty()) {
                        item(key = "rediscover_section", contentType = "album_row_section") {
                            val rowState = rememberLazyListState()
                            val flingBehavior = ScrollableDefaults.flingBehavior()
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "Rediscover",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                                )
                                LazyRow(
                                    state = rowState,
                                    userScrollEnabled = false,
                                    flingBehavior = flingBehavior,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 16.dp)
                                        .axisLockedHorizontalScroll(rowState, flingBehavior)
                                        .testTag("rediscover_row"),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    contentPadding = PaddingValues(horizontal = 16.dp)
                                ) {
                                    items(
                                        items = rediscoverAlbums,
                                        key = { (_, album) -> "rediscover_${album.id}" }
                                    ) { (_, album) ->
                                        AlbumGridTile(
                                            title = album.title,
                                            artModel = album.artUri,
                                            width = defaultAlbumWidth,
                                            isCircular = false,
                                            onClick = { onAlbumClick(album) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    items(
                        items = filteredArtists,
                        key = { artist -> "artist_${artist.id}" },
                        contentType = { "album_row_section" }
                    ) { artist ->
                        val rowState = rememberLazyListState()
                        val flingBehavior = ScrollableDefaults.flingBehavior()
                        val itemWidth = if (artist.albums.size < 3) wideAlbumWidth else defaultAlbumWidth

                        Column(modifier = Modifier.fillMaxWidth()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable { onArtistClick(artist.name) }
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                                    .testTag("artist_header_${artist.id}"),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Text(
                                    text = artist.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                            }
                            LazyRow(
                                state = rowState,
                                userScrollEnabled = false,
                                flingBehavior = flingBehavior,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 16.dp)
                                    .axisLockedHorizontalScroll(rowState, flingBehavior)
                                    .testTag("artist_row_${artist.id}"),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp)
                            ) {
                                items(
                                    items = artist.albums,
                                    key = { album -> album.id }
                                ) { album ->
                                    AlbumGridTile(
                                        title = album.title,
                                        artModel = album.artUri,
                                        width = itemWidth,
                                        isCircular = false,
                                        onClick = { onAlbumClick(album) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlbumGridTile(
    title: String,
    artModel: Any?,
    width: Dp,
    isCircular: Boolean,
    onClick: () -> Unit
) {
    val clipShape = if (isCircular) androidx.compose.foundation.shape.CircleShape else RoundedCornerShape(8.dp)
    Column(
        modifier = Modifier
            .width(width)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CoverThumbnail(
            modelData = artModel,
            contentDescription = title,
            targetSizeDp = width,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(clipShape)
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

@Composable
private fun DriveStatusCard(
    icon: ImageVector,
    headline: String,
    subtitle: String,
    showSpinner: Boolean = false
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = Color(0xFF141414)
        ),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color(0x14FFFFFF)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                if (showSpinner) {
                    CircularProgressIndicator(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 2.dp
                    )
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = Color(0x99FFFFFF)
                )
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column {
                Text(
                    text = headline,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold
                    ),
                    color = Color.White
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0x99FFFFFF)
                )
            }
        }
    }
}
