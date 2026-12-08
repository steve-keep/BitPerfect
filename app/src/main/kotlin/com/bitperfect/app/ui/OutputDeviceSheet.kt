package com.bitperfect.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.SpeakerGroup
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bitperfect.app.R
import com.bitperfect.app.ui.theme.VerificationGreen
import com.bitperfect.core.output.OutputCategory
import com.bitperfect.core.output.OutputDevice
import com.bitperfect.core.output.SpeakerPreferences
import com.bitperfect.core.output.SpeakerPreferencesRepository
import com.bitperfect.core.output.UsbDacState
import kotlin.math.roundToInt

@Composable
fun OutputDeviceSheet(
    devices: List<OutputDevice>,
    activeDevice: OutputDevice,
    onDeviceSelected: (OutputDevice) -> Unit,
    modifier: Modifier = Modifier,
    connectingDeviceId: String? = null,
    usbDacState: UsbDacState = UsbDacState.Absent,
    isDiscoveringWifi: Boolean = false,
    isWiredHeadsetConnected: Boolean = false,
    speakerPreferences: Map<String, SpeakerPreferences> = emptyMap(),
    volumePercent: Int = 50,
    errorMessage: String? = null,
    onVolumeChange: ((Int) -> Unit)? = null,
    onRequestUsbPermission: (() -> Unit)? = null,
    onUpdateSpeakerPreferences: ((deviceId: String, customName: String?, audioDelayMs: Int) -> Unit)? = null,
    onResetSpeakerPreferences: ((deviceId: String) -> Unit)? = null,
    onDismissError: (() -> Unit)? = null,
    onShareLogs: (() -> Unit)? = null
) {
    var editingDevice by remember { mutableStateOf<OutputDevice?>(null) }

    val localDevices = remember(devices) {
        devices.filter { it.category == OutputCategory.LOCAL_AND_BLUETOOTH }
    }
    val usbDevices = remember(devices) {
        devices.filter { it.category == OutputCategory.USB_DAC }
    }
    val wifiDevices = remember(devices) {
        devices.filter { it.category == OutputCategory.WIFI_SPEAKERS }
    }

    val navBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = navBottomPadding + 16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, top = 12.dp, bottom = 12.dp, end = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Connect",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            if (connectingDeviceId != null || isDiscoveringWifi) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isDiscoveringWifi && connectingDeviceId == null) {
                        Text(
                            text = "Searching…",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.6f),
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = VerificationGreen
                    )
                }
            }
        }

        if (!errorMessage.isNullOrBlank()) {
            Surface(
                color = Color(0xFF2D1919),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("output_sheet_error_banner")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.ErrorOutline,
                        contentDescription = null,
                        tint = Color(0xFFFFB4AB),
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFDAD6),
                        modifier = Modifier.weight(1f)
                    )
                    if (onDismissError != null) {
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss error",
                                tint = Color(0xFFFFB4AB),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState())
        ) {
            if (localDevices.isNotEmpty()) {
                SectionHeader(title = "This Device & Bluetooth")
                localDevices.forEach { device ->
                    key(device.id) {
                        OutputDeviceRow(
                            device = device,
                            isActive = device.id == activeDevice.id,
                            isConnecting = device.id == connectingDeviceId,
                            isWiredHeadsetConnected = isWiredHeadsetConnected,
                            preferences = speakerPreferences[device.id],
                            onSelect = { onDeviceSelected(device) },
                            onEditPreferences = if (onUpdateSpeakerPreferences != null) {
                                { editingDevice = device }
                            } else {
                                null
                            }
                        )
                    }
                }
            }

            if (usbDevices.isNotEmpty() || usbDacState is UsbDacState.PermissionPending) {
                Spacer(modifier = Modifier.height(10.dp))
                SectionHeader(title = "USB DACs")
                usbDevices.forEach { device ->
                    key(device.id) {
                        OutputDeviceRow(
                            device = device,
                            isActive = device.id == activeDevice.id,
                            isConnecting = device.id == connectingDeviceId,
                            isWiredHeadsetConnected = false,
                            preferences = speakerPreferences[device.id],
                            onSelect = { onDeviceSelected(device) },
                            onEditPreferences = if (onUpdateSpeakerPreferences != null) {
                                { editingDevice = device }
                            } else {
                                null
                            }
                        )
                    }
                }
                if (usbDevices.isEmpty() && usbDacState is UsbDacState.PermissionPending) {
                    Surface(
                        color = Color(0xFF1A1A1A),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .clickable(enabled = onRequestUsbPermission != null) {
                                onRequestUsbPermission?.invoke()
                            }
                            .testTag("usb_dac_permission_row")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Usb,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(26.dp)
                            )
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = usbDacState.productName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = Color.White
                                )
                                Text(
                                    text = "Tap to allow USB audio access",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = VerificationGreen
                                )
                            }
                        }
                    }
                }
            }

            if (wifiDevices.isNotEmpty() || isDiscoveringWifi) {
                Spacer(modifier = Modifier.height(10.dp))
                SectionHeader(title = "Wi-Fi Speakers")
                if (wifiDevices.isEmpty()) {
                    Surface(
                        color = Color(0xFF171717),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "Scanning local network for speakers…",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.6f),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                        )
                    }
                } else {
                    wifiDevices.forEach { device ->
                        key(device.id) {
                            OutputDeviceRow(
                                device = device,
                                isActive = device.id == activeDevice.id,
                                isConnecting = device.id == connectingDeviceId,
                                isWiredHeadsetConnected = false,
                                preferences = speakerPreferences[device.id],
                                onSelect = { onDeviceSelected(device) },
                                onEditPreferences = if (onUpdateSpeakerPreferences != null) {
                                    { editingDevice = device }
                                } else {
                                    null
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (activeDevice is OutputDevice.UsbDac) {
            Surface(
                color = Color(0xFF1B241E),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .testTag("usb_dac_bit_perfect_footer")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        tint = VerificationGreen,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "Bit-Perfect · Hardware DAC volume",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = VerificationGreen
                    )
                }
            }
        } else if (onVolumeChange != null) {
            var sliderValue by remember(volumePercent) { mutableFloatStateOf(volumePercent.toFloat()) }
            Surface(
                color = Color(0xFF1A1A1A),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = "Output Volume",
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Slider(
                        value = sliderValue,
                        valueRange = 0f..100f,
                        onValueChange = { next ->
                            sliderValue = next
                            onVolumeChange(next.roundToInt())
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("output_volume_slider"),
                        colors = SliderDefaults.colors(
                            thumbColor = VerificationGreen,
                            activeTrackColor = VerificationGreen,
                            inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                        )
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "${sliderValue.roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.75f)
                    )
                }
            }
        }

        if (onShareLogs != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                color = Color(0xFF1A1A1A),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onShareLogs)
                    .testTag("share_playback_log_button")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.78f),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.share_playback_log_button),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White.copy(alpha = 0.85f)
                    )
                }
            }
        }
    }

    val targetForEdit = editingDevice
    if (targetForEdit != null && onUpdateSpeakerPreferences != null) {
        val currentPrefs = speakerPreferences[targetForEdit.id]
        SpeakerPreferencesDialog(
            device = targetForEdit,
            initialCustomName = currentPrefs?.customName ?: "",
            initialDelayMs = currentPrefs?.audioDelayMs ?: 0,
            onDismiss = { editingDevice = null },
            onSave = { name, delay ->
                onUpdateSpeakerPreferences(targetForEdit.id, name, delay)
                editingDevice = null
            },
            onReset = {
                onResetSpeakerPreferences?.invoke(targetForEdit.id)
                editingDevice = null
            }
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = Color.White.copy(alpha = 0.5f),
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 6.dp, bottom = 4.dp)
    )
}

@Composable
private fun OutputDeviceRow(
    device: OutputDevice,
    isActive: Boolean,
    isConnecting: Boolean,
    isWiredHeadsetConnected: Boolean,
    preferences: SpeakerPreferences?,
    onSelect: () -> Unit,
    onEditPreferences: (() -> Unit)?
) {
    val resolvedName = preferences?.customName?.takeIf { it.isNotBlank() } ?: device.displayName
    val delayMs = preferences?.audioDelayMs ?: 0

    val subtitle = remember(device, isConnecting, isWiredHeadsetConnected, delayMs, preferences) {
        if (isConnecting) {
            "Connecting…"
        } else {
            val base = when (device) {
                is OutputDevice.ThisPhone -> {
                    when {
                        isWiredHeadsetConnected -> "Wired headphones connected"
                        !preferences?.customName.isNullOrBlank() -> "Phone speaker"
                        else -> null
                    }
                }
                is OutputDevice.Bluetooth -> buildString {
                    append("Bluetooth")
                    val battery = device.batteryPercent
                    if (battery != null) {
                        append(" · ")
                        append(
                            when {
                                battery > 60 -> "High"
                                battery > 30 -> "Medium"
                                else -> "Low"
                            }
                        )
                    }
                }
                is OutputDevice.UsbDac -> "${device.protocol.name} · Bit-Perfect Direct"
                is OutputDevice.Upnp -> {
                    device.modelName?.takeIf { it.isNotBlank() }
                        ?: if (device.supportsLinkPlay) "LinkPlay · Hi-Res Wi-Fi" else "UPnP / DLNA Speaker"
                }
            }
            if (delayMs != 0) {
                val delayStr = if (delayMs > 0) "+${delayMs}ms sync" else "${delayMs}ms sync"
                if (base != null) "$base · $delayStr" else delayStr
            } else {
                base
            }
        }
    }

    val icon = when (device) {
        is OutputDevice.ThisPhone -> if (isWiredHeadsetConnected) Icons.Default.Headphones else Icons.Default.PhoneAndroid
        is OutputDevice.Bluetooth -> Icons.Default.BluetoothAudio
        is OutputDevice.UsbDac -> Icons.Default.Usb
        is OutputDevice.Upnp -> if (device.supportsLinkPlay) Icons.Default.SpeakerGroup else Icons.Default.Speaker
    }

    val rowBackground = when {
        isActive -> Color.White.copy(alpha = 0.08f)
        isConnecting -> Color.White.copy(alpha = 0.05f)
        else -> Color.Transparent
    }

    Surface(
        color = rowBackground,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (isActive || isConnecting) 16.dp else 0.dp, vertical = 2.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onSelect)
            .testTag("output_device_row_${device.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = if (isActive || isConnecting) 12.dp else 24.dp,
                    end = if (isActive || isConnecting) 8.dp else 16.dp,
                    top = 12.dp,
                    bottom = 12.dp
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isActive || isConnecting) VerificationGreen else Color.White.copy(alpha = 0.72f),
                modifier = Modifier.size(26.dp)
            )

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = resolvedName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isActive) VerificationGreen else Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isConnecting) VerificationGreen else Color.White.copy(alpha = 0.55f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isConnecting) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("connecting_indicator_${device.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = VerificationGreen
                    )
                }
            } else if (onEditPreferences != null) {
                IconButton(
                    onClick = onEditPreferences,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("speaker_prefs_button_${device.id}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = "Speaker preferences",
                        tint = if (preferences != null) VerificationGreen.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.45f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeakerPreferencesDialog(
    device: OutputDevice,
    initialCustomName: String,
    initialDelayMs: Int,
    onDismiss: () -> Unit,
    onSave: (customName: String?, audioDelayMs: Int) -> Unit,
    onReset: () -> Unit
) {
    var nameInput by remember(device.id) { mutableStateOf(initialCustomName) }
    var delayMs by remember(device.id) { mutableIntStateOf(initialDelayMs) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1A1A1A),
        titleContentColor = Color.White,
        textContentColor = Color.White,
        title = {
            Text(
                text = "Speaker Preferences",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = device.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.6f)
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("Custom Display Name") },
                    placeholder = { Text(device.displayName) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("speaker_custom_name_input"),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = VerificationGreen,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.3f),
                        focusedLabelColor = VerificationGreen,
                        unfocusedLabelColor = Color.White.copy(alpha = 0.6f)
                    )
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Audio Sync Delay",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White
                    )
                    Text(
                        text = if (delayMs > 0) "+${delayMs} ms" else "$delayMs ms",
                        style = MaterialTheme.typography.labelLarge,
                        color = VerificationGreen
                    )
                }
                Slider(
                    value = delayMs.toFloat(),
                    valueRange = SpeakerPreferencesRepository.MIN_AUDIO_DELAY_MS.toFloat()..
                        SpeakerPreferencesRepository.MAX_AUDIO_DELAY_MS.toFloat(),
                    onValueChange = { delayMs = (it / 10f).roundToInt() * 10 },
                    modifier = Modifier.testTag("speaker_delay_slider"),
                    colors = SliderDefaults.colors(
                        thumbColor = VerificationGreen,
                        activeTrackColor = VerificationGreen,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                    )
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Preferences are saved per speaker for seamless switching and future multi-room grouping.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.5f)
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(nameInput.trim().takeIf { it.isNotEmpty() }, delayMs) },
                modifier = Modifier.testTag("speaker_prefs_save_button")
            ) {
                Text("Save", color = VerificationGreen)
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = onReset,
                    modifier = Modifier.testTag("speaker_prefs_reset_button")
                ) {
                    Text("Reset", color = Color.White.copy(alpha = 0.7f))
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = Color.White.copy(alpha = 0.7f))
                }
            }
        }
    )
}
