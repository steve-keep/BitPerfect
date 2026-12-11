package com.bitperfect.app.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Report
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.bitperfect.app.R
import com.bitperfect.app.library.LibraryMetadataExportState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import com.bitperfect.app.BuildConfig
import com.bitperfect.core.utils.SettingsManager
import com.bitperfect.app.usb.DeviceStateManager
import com.bitperfect.app.usb.DriveInfo
import com.bitperfect.app.usb.DriveStatus
import com.bitperfect.app.usb.VirtualDiscPreset

import android.content.Context
import com.bitperfect.core.services.DriveOffsetRepository
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settingsManager: SettingsManager,
    driveOffsetRepository: DriveOffsetRepository,
    viewModel: AppViewModel,
    onCalibrateOffsetClick: () -> Unit = {}
) {
    val driveStatus by viewModel.driveStatus.collectAsState()
    val driveInfo = driveStatus.info
    val coverArtUrl by viewModel.coverArtUrl.collectAsState()
    @Suppress("USELESS_ELVIS")
    val exportStateFlow = viewModel.libraryExportState
        ?: remember { kotlinx.coroutines.flow.MutableStateFlow<LibraryMetadataExportState>(LibraryMetadataExportState.Idle) }
    val libraryExportState by exportStateFlow.collectAsState()

    var outputFolderUri by remember { mutableStateOf(settingsManager.outputFolderUri) }

    // Observe offsets, initial load completion, and calibration revisions
    val offsets by driveOffsetRepository.offsets.collectAsState()
    val isOffsetsLoaded by driveOffsetRepository.isLoaded.collectAsState()
    val offsetRevision by driveOffsetRepository.offsetRevision.collectAsState()
    var showDriveOffsetDialog by remember { mutableStateOf(false) }

    val context = androidx.compose.ui.platform.LocalContext.current

    val prefs = context.getSharedPreferences("crash_prefs", Context.MODE_PRIVATE)
    var lastCrash by remember { mutableStateOf(prefs.getString("last_crash", null)) }
    var cachedDriveProfileCount by remember { mutableIntStateOf(viewModel.getCachedDriveProfileCount()) }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let {
            val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(it, takeFlags)

            val uriString = it.toString()
            outputFolderUri = uriString
            settingsManager.outputFolderUri = uriString
            viewModel.loadLibrary()
        }
    }

    val bottomInset = LocalBottomContentPadding.current
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("settings_list"),
        contentPadding = PaddingValues(bottom = bottomInset + 16.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp) // Minimal spacing for the "slabs" feel
    ) {
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
                ) {
                    Text(
                        text = "Destination Folder",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clickable { folderPickerLauncher.launch(null) }
                        ) {
                            Row(
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Folder,
                                    contentDescription = "Folder",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                val displayPath = outputFolderUri?.let { uriStr ->
                                    try {
                                        val decoded = java.net.URLDecoder.decode(uriStr, "UTF-8")
                                        decoded.substringAfterLast(":")
                                    } catch (e: Exception) {
                                        uriStr
                                    }
                                } ?: "Not set"
                                Text(
                                    text = "/$displayPath",
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Button(
                            onClick = { folderPickerLauncher.launch(null) },
                            shape = MaterialTheme.shapes.small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            ),
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Browse")
                        }
                    }
                }
            }
        }

        item {
            Column(modifier = Modifier.padding(start = 24.dp, top = 24.dp, bottom = 8.dp)) {
                Text(
                    text = "LIBRARY MAINTENANCE",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }



        item {

            Row(

                modifier = Modifier

                    .fillMaxWidth()

                    .clickable {

                        android.widget.Toast.makeText(context, "Rebuilding artist index...", android.widget.Toast.LENGTH_SHORT).show()

                        viewModel.rebuildArtistIndex()

                    }

                    .padding(horizontal = 24.dp, vertical = 12.dp),

                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically

            ) {

                Icon(

                    imageVector = Icons.Default.Folder,

                    contentDescription = "Rebuild artist index",

                    tint = MaterialTheme.colorScheme.onSurfaceVariant,

                    modifier = Modifier.size(24.dp)

                )

                Spacer(modifier = Modifier.width(16.dp))

                Column(modifier = Modifier.weight(1f)) {

                    Text(

                        text = "Rebuild artist index",

                        style = MaterialTheme.typography.titleMedium,

                        color = MaterialTheme.colorScheme.onSurface

                    )

                    Text(

                        text = "Scans your collection to enable Similar Artists",

                        style = MaterialTheme.typography.bodyMedium,

                        color = MaterialTheme.colorScheme.onSurfaceVariant

                    )

                }

                Icon(

                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,

                    contentDescription = "Navigate",

                    tint = MaterialTheme.colorScheme.onSurfaceVariant

                )

            }

        }

        item {
            val isExporting = libraryExportState is LibraryMetadataExportState.Exporting
            val subtitleText = when (val state = libraryExportState) {
                is LibraryMetadataExportState.Idle -> stringResource(R.string.settings_export_library_metadata_subtitle)
                is LibraryMetadataExportState.Exporting -> stringResource(R.string.settings_export_library_metadata_exporting)
                is LibraryMetadataExportState.Success -> stringResource(
                    R.string.settings_export_library_metadata_success,
                    state.fileName,
                    state.trackCount
                )
                is LibraryMetadataExportState.Error -> state.message
            }
            val subtitleColor = when (libraryExportState) {
                is LibraryMetadataExportState.Error -> MaterialTheme.colorScheme.error
                is LibraryMetadataExportState.Success -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("export_library_metadata_button")
                    .clickable(enabled = !isExporting) {
                        viewModel.exportLibraryMetadata()
                    }
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Download,
                    contentDescription = stringResource(R.string.settings_export_library_metadata_title),
                    tint = if (isExporting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_export_library_metadata_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = subtitleColor
                    )
                }
                if (isExporting) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .size(20.dp)
                            .testTag("export_library_metadata_progress"),
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("clear_artist_cache_button")
                    .clickable {
                        viewModel.clearAllArtistMetadataCache()
                    }
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.DeleteSweep,
                    contentDescription = stringResource(R.string.settings_clear_artist_cache_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_clear_artist_cache_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.settings_clear_artist_cache_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            Column(modifier = Modifier.padding(start = 24.dp, top = 24.dp, bottom = 8.dp)) {

                Text(
                    text = "DISC DRIVE",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            Column {
                val driveStateColor: Color
                val driveStateIcon: androidx.compose.ui.graphics.vector.ImageVector?
                val driveStateIconTint: Color
                val driveStateTextColor: Color
                var isUnknownOffset = false
                var driveStatusSubtitle: String? = null

                if (driveInfo != null) {
                    if (offsets == null && !isOffsetsLoaded && offsetRevision == 0) {
                        // Data not loaded yet, use neutral state
                        driveStateColor = MaterialTheme.colorScheme.surfaceContainerHighest
                        driveStateIcon = null
                        driveStateIconTint = MaterialTheme.colorScheme.onSurface
                        driveStateTextColor = MaterialTheme.colorScheme.onSurface
                    } else {
                        val offsetInfo = remember(driveInfo.vendor, driveInfo.model, offsets, offsetRevision) {
                            driveOffsetRepository.findOffset(driveInfo.vendor, driveInfo.model)
                        }
                        if (offsetInfo != null) {
                            val knownOffset = offsetInfo.offset
                            if (knownOffset != null) {
                                // Match found with offset != null -> Green background
                                driveStateColor = Color(0xFF4CAF50)
                                driveStateIcon = Icons.Default.CheckCircle
                                driveStateIconTint = Color.White
                                driveStateTextColor = Color.White
                                driveStatusSubtitle = "Read offset: ${AppViewModel.formatDriveOffset(knownOffset)} samples"
                            } else {
                                // Match found with offset == null -> Yellow background
                                driveStateColor = Color(0xFFFFC107)
                                driveStateIcon = Icons.Default.Warning
                                driveStateIconTint = Color.Black
                                driveStateTextColor = Color.Black
                                isUnknownOffset = true
                                driveStatusSubtitle = "Offset unknown — tap to enter or calibrate"
                            }
                        } else {
                            // No match found -> Red background
                            driveStateColor = Color(0xFFF44336)
                            driveStateIcon = Icons.Default.Report
                            driveStateIconTint = Color.White
                            driveStateTextColor = Color.White
                            isUnknownOffset = driveInfo.isOptical
                            if (driveInfo.isOptical) {
                                driveStatusSubtitle = "Offset unknown — tap to enter or calibrate"
                            }
                        }
                    }
                } else {
                    driveStateColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    driveStateIcon = null
                    driveStateIconTint = MaterialTheme.colorScheme.onSurface
                    driveStateTextColor = MaterialTheme.colorScheme.onSurface
                }

                Surface(
                    color = driveStateColor,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .testTag("settings_drive_status_card")
                        .let {
                            if (isUnknownOffset) {
                                it.clickable { showDriveOffsetDialog = true }
                            } else {
                                it
                            }
                        }
                ) {
                    Box(modifier = Modifier.padding(16.dp)) {
                        Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (driveInfo != null) {
                                        val vendor = driveInfo.vendor.ifBlank { "" }
                                        val product = driveInfo.model.ifBlank { "" }
                                        val displayName = if (vendor.isNotBlank() && product.isNotBlank()) {
                                            "$vendor $product"
                                        } else if (vendor.isNotBlank()) {
                                            vendor
                                        } else if (product.isNotBlank()) {
                                            product
                                        } else {
                                            "Unknown Drive"
                                        }
                                        displayName
                                    } else "No drive connected",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = driveStateTextColor
                                )
                                if (driveStatusSubtitle != null) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = driveStatusSubtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = driveStateTextColor.copy(alpha = 0.85f)
                                    )
                                }
                            }
                            if (driveStateIcon != null) {
                                Icon(
                                    imageVector = driveStateIcon,
                                    contentDescription = null,
                                    tint = driveStateIconTint,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))

                if (driveInfo != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val discReady = driveStatus as? DriveStatus.DiscReady
                                val offset = driveOffsetRepository.findOffset(driveInfo.vendor, driveInfo.model)?.offset
                                sendDebugInfo(context, driveInfo, discReady?.toc, discReady?.rawToc, offset, coverArtUrl, viewModel.ripStates.value, viewModel.discMetadata.value)
                            }
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Share,
                            contentDescription = "Share",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Send Debug Info",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.testTag("SendDebugInfoTitle")
                            )
                            Text(
                                text = "Share drive information for troubleshooting",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "Navigate",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                val clearCacheClearedMsg = stringResource(R.string.settings_clear_drive_cache_toast_cleared)
                val clearCacheEmptyMsg = stringResource(R.string.settings_clear_drive_cache_toast_empty)
                val clearCacheSubtitle = if (cachedDriveProfileCount > 0) {
                    pluralStringResource(R.plurals.settings_clear_drive_cache_count, cachedDriveProfileCount, cachedDriveProfileCount)
                } else {
                    stringResource(R.string.settings_clear_drive_cache_empty)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("clear_drive_cache_button")
                        .clickable {
                            val cleared = viewModel.clearDriveDetectionCache()
                            cachedDriveProfileCount = viewModel.getCachedDriveProfileCount()
                            val toastText = if (cleared > 0) clearCacheClearedMsg else clearCacheEmptyMsg
                            android.widget.Toast.makeText(context, toastText, android.widget.Toast.LENGTH_SHORT).show()
                        }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteSweep,
                        contentDescription = stringResource(R.string.settings_clear_drive_cache_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_clear_drive_cache_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = clearCacheSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (lastCrash != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                sendCrashLog(context, lastCrash!!)
                                prefs.edit().remove("last_crash").apply()
                                lastCrash = null
                            }
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Crash Log",
                            tint = Color(0xFFF44336), // Red warning color
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Share Crash Log",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "A crash was detected previously",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "Navigate",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
            }
        }

        if (BuildConfig.DEBUG) {
            item {
                DebugVirtualDriveSection()
            }
        }

        item {
            Column(modifier = Modifier.padding(start = 24.dp, top = 24.dp, bottom = 8.dp)) {
                Text(
                    text = "PLAYBACK DIAGNOSTICS",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            val logLineCount = com.bitperfect.core.utils.AppLogger.getLogLineCount()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("share_playback_log_row")
                    .clickable { viewModel.sharePlaybackLogs() }
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = stringResource(R.string.share_playback_log_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.share_playback_log_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.share_playback_log_subtitle, logLineCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (showDriveOffsetDialog && driveInfo != null) {
        UnknownDriveOffsetDialog(
            driveInfo = driveInfo,
            onSaveManualOffset = { offset ->
                driveOffsetRepository.saveCalibratedOffset(driveInfo.vendor, driveInfo.model, offset)
                showDriveOffsetDialog = false
            },
            onStartCalibration = {
                showDriveOffsetDialog = false
                onCalibrateOffsetClick()
            },
            onDismiss = {
                showDriveOffsetDialog = false
            }
        )
    }
}

@Composable
private fun DebugVirtualDriveSection() {
    val virtualState by DeviceStateManager.virtualDriveState.collectAsState()

    Column(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(start = 24.dp, top = 16.dp, bottom = 8.dp)) {
            Text(
                text = "VIRTUAL CD DRIVE (DEBUG)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Enable Virtual CD Drive",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Emulates a USB optical drive with real TOCs & MusicBrainz lookup",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = virtualState.enabled,
                        onCheckedChange = { DeviceStateManager.setVirtualDriveEnabled(it) },
                        modifier = Modifier.testTag("virtual_drive_toggle")
                    )
                }

                if (virtualState.enabled) {
                    Spacer(modifier = Modifier.height(12.dp))

                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.testTag("virtual_drive_simulation_pill")
                    ) {
                        Text(
                            text = "SIMULATION MODE ACTIVE",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "Disc Preset",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )

                    VirtualDiscPreset.entries.forEach { preset ->
                        val isSelected = virtualState.selectedPreset == preset
                        Surface(
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            } else {
                                Color.Transparent
                            },
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .clickable { DeviceStateManager.selectVirtualDiscPreset(preset) }
                                .testTag("virtual_preset_${preset.name.lowercase()}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { DeviceStateManager.selectVirtualDiscPreset(preset) }
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = preset.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = preset.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Simulate Transient Read Jitter",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Triggers periodic overlap mismatches & paranoia recovery",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = virtualState.simulateTransientJitter,
                            onCheckedChange = { DeviceStateManager.setVirtualJitterEnabled(it) },
                            modifier = Modifier.testTag("virtual_jitter_toggle")
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { DeviceStateManager.reloadVirtualTray() },
                            shape = MaterialTheme.shapes.small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("virtual_reload_button")
                        ) {
                            Text("Reload Disc")
                        }
                        Button(
                            onClick = { DeviceStateManager.ejectDrive() },
                            shape = MaterialTheme.shapes.small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("virtual_eject_button")
                        ) {
                            Text("Eject")
                        }
                    }
                }
            }
        }
    }
}



private fun sendDebugInfo(context: android.content.Context, driveInfo: DriveInfo?, toc: com.bitperfect.core.models.DiscToc?, rawToc: ByteArray?, offset: Int?, coverArtUrl: String?, ripStates: Map<Int, com.bitperfect.app.usb.TrackRipState>, discMetadata: com.bitperfect.core.models.DiscMetadata?) {
    val sb = java.lang.StringBuilder()
    sb.appendLine("# CDPocket Debug Report")
    sb.appendLine()
    sb.appendLine("Generated at: ${java.time.LocalDateTime.now()}")
    sb.appendLine()

    sb.appendLine("## Drive Information")
    if (driveInfo != null) {
        sb.appendLine("- Vendor: ${driveInfo.vendor}")
        sb.appendLine("- Model: ${driveInfo.model}")
    } else {
        sb.appendLine("- Vendor: None")
        sb.appendLine("- Model: None")
    }
    sb.appendLine()

    sb.appendLine("## USB Information")
    if (driveInfo != null) {
        sb.appendLine("- Vendor ID: ${driveInfo.vendorId} (0x${driveInfo.vendorId?.toString(16)?.uppercase()})")
        sb.appendLine("- Product ID: ${driveInfo.productId} (0x${driveInfo.productId?.toString(16)?.uppercase()})")
        sb.appendLine("- Device Path: ${driveInfo.devicePath}")
    } else {
        sb.appendLine("- Vendor ID: None")
        sb.appendLine("- Product ID: None")
        sb.appendLine("- Device Path: None")
    }
    sb.appendLine()

    sb.appendLine("## Drive Capabilities")
    sb.appendLine("- C2 Error Pointers: No")
    sb.appendLine("- Subchannel Reading: No")
    sb.appendLine("- Full TOC Reading: No")
    sb.appendLine("- Read Offset: ${offset ?: "Unknown"} samples")
    sb.appendLine()

    sb.appendLine("## Transport Settings")
    sb.appendLine("- Compatibility Mode: Enabled")
    sb.appendLine("- Compatibility Cached: No")
    sb.appendLine()

    sb.appendLine("## Phone Information")
    sb.appendLine("- Android Version: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
    sb.appendLine("- Device: ${android.os.Build.MODEL}")
    sb.appendLine("- Product: ${android.os.Build.PRODUCT}")
    sb.appendLine()

    sb.appendLine("## Disc")
    val arId = toc?.let { com.bitperfect.core.utils.computeAccurateRipDiscId(it) }
    if (toc == null) {
        sb.appendLine("No disc inserted")
    } else {
        sb.appendLine("- Track count: ${toc.trackCount}")
        sb.appendLine("- Lead-out LBA: ${toc.leadOutLba}")
        if (toc.audioLeadOutLba != null) {
            sb.appendLine("- Audio session lead-out LBA: ${toc.audioLeadOutLba}")
            sb.appendLine()
            sb.appendLine("### CD-Extra Diagnostics")
            sb.appendLine("- Data track detected: Yes")
            sb.appendLine("- Audio session lead-out LBA: ${toc.audioLeadOutLba}")
            sb.appendLine("- Physical lead-out LBA: ${toc.leadOutLba}")
            val source = toc.audioLeadOutSource
            if (source != null) {
                sb.appendLine("- Resolution method: ${source.name}")
            }
            if (toc.firstDataTrackLba != null && toc.audioLeadOutSource == com.bitperfect.core.models.AudioLeadOutSource.HEURISTIC) {
                sb.appendLine()
                sb.appendLine("Heuristic calculation:")
                sb.appendLine("${toc.firstDataTrackLba} - 11400 = ${toc.audioLeadOutLba}")
            }
        }
        sb.appendLine()
        sb.appendLine("### Tracks")
        sb.appendLine("| Track | LBA |")
        sb.appendLine("|---|---|")
        for (track in toc.tracks) {
            sb.appendLine("| ${track.trackNumber} | ${track.lba} |")
        }
        sb.appendLine()

        sb.appendLine("### AccurateRip")
        sb.appendLine("```")
        sb.appendLine("id1: ${String.format("%08x", arId!!.id1 and 0xFFFFFFFFL)}")
        sb.appendLine("id2: ${String.format("%08x", arId.id2 and 0xFFFFFFFFL)}")
        sb.appendLine("id3: ${String.format("%08x", arId.id3)}")
        sb.appendLine("```")
        sb.appendLine("URL: `${arId.toUrl(toc.trackCount)}`")
        sb.appendLine()

        val mbId = com.bitperfect.core.utils.computeMusicBrainzDiscId(toc)
        val tocStr = com.bitperfect.core.utils.computeMusicBrainzTocString(toc)
        sb.appendLine("### MusicBrainz")
        sb.appendLine("ID: `$mbId`")
        sb.appendLine("Lookup URL: `https://musicbrainz.org/ws/2/discid/$mbId?fmt=json&inc=artist-credits+recordings`")
        sb.appendLine("TOC Fallback URL: `https://musicbrainz.org/ws/2/discid/-?toc=$tocStr&fmt=json&inc=artist-credits+recordings&cdstubs=no`")
        sb.appendLine()

        if (coverArtUrl != null) {
            sb.appendLine("### Cover Art")
            sb.appendLine("URL: `$coverArtUrl`")
            sb.appendLine()
        }

        if (discMetadata != null) {
            val normalisedArtistName = discMetadata.artistName
                .replace('\u2010', '-')
                .replace('\u2011', '-')
                .replace('\u2012', '-')
                .replace('\u2013', '-')
                .replace('\u2014', '-')

            val encodedArtist = java.net.URLEncoder.encode(normalisedArtistName, "UTF-8")
            val encodedAlbum = java.net.URLEncoder.encode(discMetadata.albumTitle, "UTF-8")

            sb.appendLine("### AudioDB")
            sb.appendLine("Search URL: `https://www.theaudiodb.com/api/v1/json/2/search.php?s=$encodedArtist`")
            sb.appendLine()

            sb.appendLine("### iTunes Search URLs")
            sb.appendLine("Stage 1 (Primary strict): `https://itunes.apple.com/search?term=$encodedArtist+$encodedAlbum&media=music&entity=album&attribute=albumTerm&limit=25`")
            sb.appendLine("Stage 2 (Relaxed text): `https://itunes.apple.com/search?term=$encodedArtist+$encodedAlbum&media=music&entity=album&limit=25`")
            sb.appendLine("Stage 3 (Album only): `https://itunes.apple.com/search?term=$encodedAlbum&media=music&entity=album&limit=25`")
            sb.appendLine("Stage 4 (Broad media): `https://itunes.apple.com/search?term=$encodedArtist+$encodedAlbum&media=music&limit=25`")
            sb.appendLine()
        }
    }

    if (toc != null || rawToc != null) {
        sb.appendLine("### Raw TOC")
        if (rawToc != null) {
            sb.appendLine("```")
            rawToc.toList().chunked(16).forEachIndexed { index, bytes ->
                val byteOffset = String.format("%04x", index * 16)
                val hexString = bytes.joinToString(" ") { String.format("%02x", it) }
                sb.appendLine("$byteOffset: $hexString")
            }
            sb.appendLine("```")
        } else {
            sb.appendLine("Not available")
        }
        sb.appendLine()
    }

    if (toc != null) {
        sb.appendLine("---")
        sb.appendLine()
        sb.appendLine("## Test Fixture")
        sb.appendLine()

        sb.appendLine("### Disc IDs")
        sb.appendLine("id1:   ${String.format("%08x", arId!!.id1 and 0xFFFFFFFFL)}")
        sb.appendLine("id2:   ${String.format("%08x", arId.id2 and 0xFFFFFFFFL)}")
        sb.appendLine("cddbId: ${String.format("%08x", arId.id3)}")
        sb.appendLine()

        sb.appendLine("### TOC (JSON)")
        sb.appendLine("```json")
        val tocJson = org.json.JSONObject()
        val tracksArray = org.json.JSONArray()
        for (track in toc.tracks) {
            val trackJson = org.json.JSONObject()
            trackJson.put("trackNumber", track.trackNumber)
            trackJson.put("lba", track.lba)
            tracksArray.put(trackJson)
        }
        tocJson.put("tracks", tracksArray)
        tocJson.put("leadOutLba", toc.leadOutLba)
        if (toc.audioLeadOutLba != null) {
            tocJson.put("audioLeadOutLba", toc.audioLeadOutLba)
        }
        val source = toc.audioLeadOutSource
        if (source != null) {
            tocJson.put("audioLeadOutSource", source.name)
        }
        if (toc.firstDataTrackLba != null) {
            tocJson.put("firstDataTrackLba", toc.firstDataTrackLba)
        }
        sb.appendLine(tocJson.toString(2))
        sb.appendLine("```")
        sb.appendLine()

        sb.appendLine("### Drive")
        sb.appendLine("vendor:  ${driveInfo?.vendor ?: ""}")
        sb.appendLine("product: ${driveInfo?.model ?: ""}")
        sb.appendLine("offset:  ${offset ?: "0"}")
        sb.appendLine()

        sb.appendLine("### Track Checksums")
        if (ripStates.isEmpty()) {
            sb.appendLine("No rip data available this session.")
        } else {
            sb.appendLine("| Track | Status | Computed | Expected |")
            sb.appendLine("|-------|--------|----------|----------|")
            for (i in 1..toc.trackCount) {
                val state = ripStates[i]
                if (state != null) {
                    val status = state.status.name

                    val computedStr = if (state.status == com.bitperfect.app.usb.RipStatus.IDLE) {
                        "—"
                    } else {
                        val v1 = state.computedChecksumV1?.let { String.format("0x%08X", it) } ?: "—"
                        val v2 = state.computedChecksumV2?.let { String.format("0x%08X", it) } ?: "—"
                        "V1:$v1, V2:$v2"
                    }

                    val expectedStr = if (state.status == com.bitperfect.app.usb.RipStatus.IDLE) {
                        "—"
                    } else if (state.expectedChecksumsV1.isEmpty() && state.expectedChecksumsV2.isEmpty()) {
                        "none"
                    } else if (state.expectedChecksumsV1 == state.expectedChecksumsV2 && state.expectedChecksumsV2.isNotEmpty()) {
                        val db = state.expectedChecksumsV2.joinToString(",") { String.format("0x%08X", it) }
                        "DB:$db"
                    } else {
                        val v1 = state.expectedChecksumsV1.joinToString(",") { String.format("0x%08X", it) }
                        val v2 = state.expectedChecksumsV2.joinToString(",") { String.format("0x%08X", it) }
                        "V1:$v1, V2:$v2"
                    }

                    sb.appendLine("| $i | $status | $computedStr | $expectedStr |")
                }
            }
        }
        sb.appendLine()
    }

    val sendIntent = Intent().apply {
        action = Intent.ACTION_SEND
        putExtra(Intent.EXTRA_TEXT, sb.toString())
        type = "text/plain"
    }

    val shareIntent = Intent.createChooser(sendIntent, "Share Debug Info")
    context.startActivity(shareIntent)
}

private fun sendCrashLog(context: android.content.Context, crashLog: String) {
    val sendIntent = Intent().apply {
        action = Intent.ACTION_SEND
        putExtra(Intent.EXTRA_TEXT, "CDPocket Crash Log:\n\n$crashLog")
        type = "text/plain"
    }
    val shareIntent = Intent.createChooser(sendIntent, "Share Crash Log")
    context.startActivity(shareIntent)
}
