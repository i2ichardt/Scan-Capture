package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ScanSettings
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.SignalEmerald
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateSurface
import com.example.ui.theme.SlateSurfaceHigh
import com.example.ui.theme.SurveyCyan
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.Locale

@Composable
fun SettingsScreen(
    settings: ScanSettings,
    isDepthSupported: Boolean?,
    cameraModeLabel: String,
    onChooseFolder: () -> Unit,
    onResetFolder: () -> Unit,
    onUpdateGreenThresholds: (minPhotos: Int, minDirs: Int, maxDistMeters: Float) -> Unit,
    onUpdateCaptureThresholds: (moveMeters: Float, turnDeg: Float, minSharpness: Double) -> Unit,
    onUpdateDepthSettings: (minConf: Int, maxDepthMeters: Float) -> Unit,
    onUpdateOverlayMaxDistance: (maxDistanceMeters: Float) -> Unit,
    onUpdateLockExposureSharedCamera: (enabled: Boolean) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("settings_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = TextPrimary,
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPrimary,
                )
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = SignalEmerald.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, SignalEmerald.copy(alpha = 0.45f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = SignalEmerald,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.settings_privacy_note),
                        style = MaterialTheme.typography.labelMedium,
                        color = SignalEmerald,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Two-column landscape layout
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Left Column: Storage & Hardware
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SettingsCard(title = stringResource(R.string.settings_storage_folder), icon = Icons.Default.FolderOpen) {
                    Text(
                        text = settings.saveFolderLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = SurveyCyan,
                    )
                    Text(
                        text = if (settings.saveFolderUri == null) {
                            "Default app Documents/ScanCapture folder (accessible over USB). Tap Choose Folder to pick public Documents/ScanCapture."
                        } else {
                            "Custom folder chosen via Android folder picker for direct USB transfer."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onChooseFolder,
                            modifier = Modifier.testTag("choose_folder_button"),
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_choose_folder))
                        }
                        if (settings.saveFolderUri != null) {
                            OutlinedButton(
                                onClick = onResetFolder,
                                modifier = Modifier.testTag("reset_folder_button"),
                            ) {
                                Text(stringResource(R.string.settings_reset_folder))
                            }
                        }
                    }
                }

                SettingsCard(title = stringResource(R.string.settings_camera_resolution), icon = Icons.Default.CameraAlt) {
                    InfoRow("CPU Image Size", settings.cameraCpuResolution)
                    InfoRow("Camera Mode", cameraModeLabel)
                    InfoRow("Camera Focus", "Fixed (ARCore FocusMode.FIXED)")
                    InfoRow(
                        "Depth Sensor / Mode",
                        when (isDepthSupported) {
                            true -> "Raw Depth + Confidence (AUTOMATIC)"
                            false -> "Unsupported — ARCore Feature Points Fallback"
                            null -> "Checking device capabilities…"
                        }
                    )
                    InfoRow("JPEG Output", "Quality 95, no rotation/crop/filters")
                    InfoRow("Voxel Grid Size", "10 cm live map / 2.5 cm final points.ply")
                    InfoRow("Direction Separation", "At least 10° between views")

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(SlateSurfaceHigh, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Lock exposure & white balance",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPrimary,
                            )
                            Text(
                                text = "Uses ARCore Shared Camera + Camera2 (2s settle, EDGE_MODE_OFF, fixed tone curve). Falls back to standard ARCore if unsupported.",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = settings.lockExposureSharedCamera,
                            onCheckedChange = onUpdateLockExposureSharedCamera,
                            modifier = Modifier.testTag("lock_exposure_switch"),
                        )
                    }
                }
            }

            // Right Column: Green Coverage & Capture Thresholds
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SettingsCard(title = "Green Coverage Thresholds", icon = Icons.Default.Tune) {
                    StepperSettingRow(
                        label = "Min saved photos for Green",
                        valueText = "${settings.greenMinPhotos} photos",
                        onDecrement = {
                            onUpdateGreenThresholds(
                                (settings.greenMinPhotos - 1).coerceAtLeast(1),
                                settings.greenMinDirections,
                                settings.greenMaxDistanceMeters,
                            )
                        },
                        onIncrement = {
                            onUpdateGreenThresholds(
                                (settings.greenMinPhotos + 1).coerceAtMost(20),
                                settings.greenMinDirections,
                                settings.greenMaxDistanceMeters,
                            )
                        },
                        testTagPrefix = "green_photos",
                    )
                    StepperSettingRow(
                        label = "Min viewing directions (≥10° apart)",
                        valueText = "${settings.greenMinDirections} angles",
                        onDecrement = {
                            onUpdateGreenThresholds(
                                settings.greenMinPhotos,
                                (settings.greenMinDirections - 1).coerceAtLeast(1),
                                settings.greenMaxDistanceMeters,
                            )
                        },
                        onIncrement = {
                            onUpdateGreenThresholds(
                                settings.greenMinPhotos,
                                (settings.greenMinDirections + 1).coerceAtMost(10),
                                settings.greenMaxDistanceMeters,
                            )
                        },
                        testTagPrefix = "green_dirs",
                    )
                    StepperSettingRow(
                        label = "Closest photo distance for Green",
                        valueText = String.format(Locale.US, "%.1f m", settings.greenMaxDistanceMeters),
                        onDecrement = {
                            onUpdateGreenThresholds(
                                settings.greenMinPhotos,
                                settings.greenMinDirections,
                                (settings.greenMaxDistanceMeters - 0.5f).coerceAtLeast(1.0f),
                            )
                        },
                        onIncrement = {
                            onUpdateGreenThresholds(
                                settings.greenMinPhotos,
                                settings.greenMinDirections,
                                (settings.greenMaxDistanceMeters + 0.5f).coerceAtMost(8.0f),
                            )
                        },
                        testTagPrefix = "green_dist",
                    )
                }

                SettingsCard(title = "Auto-Capture & Depth Filtering", icon = Icons.Default.Tune) {
                    StepperSettingRow(
                        label = "Capture step distance",
                        valueText = "${(settings.moveThresholdMeters * 100).toInt()} cm",
                        onDecrement = {
                            onUpdateCaptureThresholds(
                                (settings.moveThresholdMeters - 0.05f).coerceAtLeast(0.05f),
                                settings.turnThresholdDegrees,
                                settings.minSharpnessThreshold,
                            )
                        },
                        onIncrement = {
                            onUpdateCaptureThresholds(
                                (settings.moveThresholdMeters + 0.05f).coerceAtMost(1.0f),
                                settings.turnThresholdDegrees,
                                settings.minSharpnessThreshold,
                            )
                        },
                        testTagPrefix = "capture_dist",
                    )
                    StepperSettingRow(
                        label = "Capture turn angle",
                        valueText = "${settings.turnThresholdDegrees.toInt()}°",
                        onDecrement = {
                            onUpdateCaptureThresholds(
                                settings.moveThresholdMeters,
                                (settings.turnThresholdDegrees - 2f).coerceAtLeast(2f),
                                settings.minSharpnessThreshold,
                            )
                        },
                        onIncrement = {
                            onUpdateCaptureThresholds(
                                settings.moveThresholdMeters,
                                (settings.turnThresholdDegrees + 2f).coerceAtMost(30f),
                                settings.minSharpnessThreshold,
                            )
                        },
                        testTagPrefix = "capture_turn",
                    )
                    StepperSettingRow(
                        label = "Sharpness cutoff (blur skip)",
                        valueText = "${settings.minSharpnessThreshold.toInt()}",
                        onDecrement = {
                            onUpdateCaptureThresholds(
                                settings.moveThresholdMeters,
                                settings.turnThresholdDegrees,
                                (settings.minSharpnessThreshold - 10.0).coerceAtLeast(10.0),
                            )
                        },
                        onIncrement = {
                            onUpdateCaptureThresholds(
                                settings.moveThresholdMeters,
                                settings.turnThresholdDegrees,
                                (settings.minSharpnessThreshold + 10.0).coerceAtMost(300.0),
                            )
                        },
                        testTagPrefix = "sharpness",
                    )
                    StepperSettingRow(
                        label = "Max depth range",
                        valueText = String.format(Locale.US, "%.1f m", settings.maxDepthMeters),
                        onDecrement = {
                            onUpdateDepthSettings(
                                settings.minDepthConfidence,
                                (settings.maxDepthMeters - 0.5f).coerceAtLeast(2.0f),
                            )
                        },
                        onIncrement = {
                            onUpdateDepthSettings(
                                settings.minDepthConfidence,
                                (settings.maxDepthMeters + 0.5f).coerceAtMost(8.0f),
                            )
                        },
                        testTagPrefix = "max_depth",
                    )
                    StepperSettingRow(
                        label = "Min depth confidence (0–255)",
                        valueText = "${settings.minDepthConfidence}",
                        onDecrement = {
                            onUpdateDepthSettings(
                                (settings.minDepthConfidence - 16).coerceAtLeast(0),
                                settings.maxDepthMeters,
                            )
                        },
                        onIncrement = {
                            onUpdateDepthSettings(
                                (settings.minDepthConfidence + 16).coerceAtMost(240),
                                settings.maxDepthMeters,
                            )
                        },
                        testTagPrefix = "depth_conf",
                    )

                    // Live overlay visibility range slider (3 to 15 m, fades over last 2 m)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(SlateSurfaceHigh, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        val rangeM = settings.overlayMaxDistanceMeters.coerceIn(3.0f, 15.0f)
                        val fadeStartM = (rangeM - 2.0f).coerceAtLeast(0.0f)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Live overlay range",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPrimary,
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "%.1f m (fades %.1f–%.1f m)",
                                    rangeM,
                                    fadeStartM,
                                    rangeM,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = SurveyCyan,
                            )
                        }
                        Slider(
                            value = rangeM,
                            onValueChange = { raw ->
                                val snapped = (kotlin.math.round(raw * 2f) / 2f).coerceIn(3.0f, 15.0f)
                                onUpdateOverlayMaxDistance(snapped)
                            },
                            valueRange = 3.0f..15.0f,
                            steps = 23, // 0.5 m increments from 3.0 to 15.0
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("overlay_range_slider"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = SlateSurface,
        border = BorderStroke(1.dp, SlateBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(icon, contentDescription = null, tint = SurveyCyan, modifier = Modifier.size(18.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            }
            content()
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(SlateSurfaceHigh, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        Text(value, style = MaterialTheme.typography.labelMedium, color = TextPrimary)
    }
}

@Composable
private fun StepperSettingRow(
    label: String,
    valueText: String,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    testTagPrefix: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(SlateSurfaceHigh, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = SurveyCyan)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilledTonalIconButton(
                onClick = onDecrement,
                modifier = Modifier.testTag("${testTagPrefix}_dec"),
            ) {
                Icon(Icons.Default.Remove, contentDescription = "Decrease $label", modifier = Modifier.size(18.dp))
            }
            FilledTonalIconButton(
                onClick = onIncrement,
                modifier = Modifier.testTag("${testTagPrefix}_inc"),
            ) {
                Icon(Icons.Default.Add, contentDescription = "Increase $label", modifier = Modifier.size(18.dp))
            }
        }
    }
}
