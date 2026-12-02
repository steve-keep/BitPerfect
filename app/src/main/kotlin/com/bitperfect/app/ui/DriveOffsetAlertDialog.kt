package com.bitperfect.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.bitperfect.app.R
import com.bitperfect.app.ui.theme.DarkColorScheme
import com.bitperfect.app.ui.theme.OnSurfaceDark
import com.bitperfect.app.ui.theme.Shapes
import com.bitperfect.app.ui.theme.SurfaceContainerHighDark
import com.bitperfect.app.ui.theme.SurfaceContainerHighestDark
import com.bitperfect.app.ui.theme.SurfaceContainerLowDark
import com.bitperfect.app.ui.theme.Typography
import com.bitperfect.app.usb.DriveInfo

private val WarningAmber = Color(0xFFF5A623)
private val WarningAmberContainer = Color(0x24F5A623)
private val WarningAmberBorder = Color(0x66F5A623)

internal val DialogContainerColorKey = SemanticsPropertyKey<Color>("DialogContainerColor")
internal var SemanticsPropertyReceiver.dialogContainerColor by DialogContainerColorKey

fun DriveInfo.displayName(): String {
    val cleanVendor = vendor.trim()
    val cleanModel = model.trim()
    return when {
        cleanVendor.isNotEmpty() && cleanModel.isNotEmpty() -> "$cleanVendor $cleanModel"
        cleanVendor.isNotEmpty() -> cleanVendor
        cleanModel.isNotEmpty() -> cleanModel
        else -> "Unknown Optical Drive"
    }
}

@Composable
fun UnknownDriveOffsetDialog(
    driveInfo: DriveInfo,
    onSaveManualOffset: (Int) -> Unit,
    onStartCalibration: () -> Unit,
    onDismiss: () -> Unit
) {
    var offsetInput by rememberSaveable(driveInfo.devicePath, driveInfo.vendor, driveInfo.model) {
        mutableStateOf("")
    }
    val parsedOffset = AppViewModel.parseDriveOffsetInput(offsetInput)
    val showValidationError = offsetInput.isNotBlank() && parsedOffset == null

    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = Typography,
        shapes = Shapes
    ) {
        val dialogBg = SurfaceContainerLowDark
        val primaryText = OnSurfaceDark
        val secondaryText = OnSurfaceDark.copy(alpha = 0.72f)

        AlertDialog(
            onDismissRequest = onDismiss,
            modifier = Modifier
                .testTag("unknown_offset_dialog")
                .semantics { dialogContainerColor = dialogBg },
            containerColor = dialogBg,
            iconContentColor = WarningAmber,
            titleContentColor = primaryText,
            textContentColor = secondaryText,
            icon = {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = stringResource(R.string.unknown_offset_title),
                    tint = WarningAmber,
                    modifier = Modifier.size(32.dp)
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.unknown_offset_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = primaryText
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        color = WarningAmberContainer,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, WarningAmberBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = driveInfo.displayName(),
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            color = WarningAmber,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }

                    Text(
                        text = stringResource(R.string.unknown_offset_description),
                        style = MaterialTheme.typography.bodyMedium,
                        color = secondaryText
                    )

                    Text(
                        text = stringResource(R.string.unknown_offset_manual_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryText
                    )

                    OutlinedTextField(
                        value = offsetInput,
                        onValueChange = { offsetInput = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("manual_offset_input"),
                        singleLine = true,
                        isError = showValidationError,
                        label = { Text(stringResource(R.string.unknown_offset_input_label)) },
                        placeholder = { Text(stringResource(R.string.unknown_offset_input_placeholder)) },
                        supportingText = {
                            if (showValidationError) {
                                Text(
                                    text = stringResource(R.string.unknown_offset_invalid_input),
                                    modifier = Modifier.testTag("manual_offset_error")
                                )
                            } else {
                                Text(stringResource(R.string.unknown_offset_input_hint))
                            }
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = SurfaceContainerHighDark,
                            unfocusedContainerColor = SurfaceContainerHighDark,
                            focusedTextColor = primaryText,
                            unfocusedTextColor = primaryText,
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                            focusedLabelColor = MaterialTheme.colorScheme.primary,
                            unfocusedLabelColor = secondaryText,
                            focusedPlaceholderColor = secondaryText,
                            unfocusedPlaceholderColor = secondaryText,
                            focusedSupportingTextColor = secondaryText,
                            unfocusedSupportingTextColor = secondaryText,
                            errorSupportingTextColor = MaterialTheme.colorScheme.error,
                            errorBorderColor = MaterialTheme.colorScheme.error,
                            errorLabelColor = MaterialTheme.colorScheme.error,
                            cursorColor = MaterialTheme.colorScheme.primary
                        ),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (parsedOffset != null) {
                                    onSaveManualOffset(parsedOffset)
                                }
                            }
                        )
                    )

                    Button(
                        onClick = {
                            if (parsedOffset != null) {
                                onSaveManualOffset(parsedOffset)
                            }
                        },
                        enabled = parsedOffset != null,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = Color.Black,
                            disabledContainerColor = SurfaceContainerHighestDark,
                            disabledContentColor = primaryText.copy(alpha = 0.38f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("save_manual_offset_button")
                    ) {
                        Text(stringResource(R.string.unknown_offset_save_button))
                    }

                    OutlinedButton(
                        onClick = onStartCalibration,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = primaryText
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("start_calibration_wizard_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.unknown_offset_calibrate_wizard_button))
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = secondaryText
                    ),
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("dismiss_offset_alert_button")
                ) {
                    Text(stringResource(R.string.unknown_offset_later_button))
                }
            }
        )
    }
}

@Composable
fun UnknownDriveOffsetBanner(
    driveInfo: DriveInfo,
    onEnterOffsetClick: () -> Unit,
    onCalibrateClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = WarningAmberContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, WarningAmberBorder),
        modifier = modifier
            .fillMaxWidth()
            .testTag("unknown_offset_banner")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = stringResource(R.string.unknown_offset_banner_title),
                    tint = WarningAmber,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.unknown_offset_banner_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(
                            R.string.unknown_offset_banner_subtitle,
                            driveInfo.displayName()
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onEnterOffsetClick,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("unknown_offset_enter_button")
                ) {
                    Text(stringResource(R.string.unknown_offset_enter_short))
                }
                Button(
                    onClick = onCalibrateClick,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WarningAmber,
                        contentColor = Color.Black
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("unknown_offset_calibrate_button")
                ) {
                    Text(stringResource(R.string.unknown_offset_calibrate_short))
                }
            }
        }
    }
}
