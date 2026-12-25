package com.example.ui

import android.app.Activity
import android.opengl.GLSurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Exposure
import androidx.compose.material.icons.filled.FactCheck
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LayersClear
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.ar.ArCaptureController
import com.example.ar.ArCoreGlRenderer
import com.example.ar.ArCoreSupportStatus
import com.example.ar.CaptureHudState
import com.example.ar.ExposureLockState
import com.example.ar.OverlayMode
import com.example.ar.RecordingState
import com.example.capture.GpsAvailabilityState
import com.example.ui.theme.AmberGold
import com.example.ui.theme.CrimsonAlert
import com.example.ui.theme.HudScrim
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PinAccent
import com.example.ui.theme.SignalEmerald
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateSurface
import com.example.ui.theme.SurveyCyan
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun CaptureHudScreen(
    arController: ArCaptureController,
    hudState: CaptureHudState,
    hasCameraPermission: Boolean,
    deferArSessionStart: Boolean = false,
    isVerifying: Boolean,
    onRequestCameraPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onRetryArCoreInstall: () -> Unit,
    onExpandMap: () -> Unit,
    onOpenScans: () -> Unit,
    onOpenSettings: () -> Unit,
    onCheckLastScan: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current

    // Leaving the app with Back while a scan is recording would abandon it without the final
    // poses and point cloud being written. Keep the user on the capture screen until Stop.
    BackHandler(enabled = hudState.recordingState != RecordingState.IDLE) {
        arController.showStatusToast(
            if (hudState.recordingState == RecordingState.FINALIZING) {
                "Still saving the scan…"
            } else {
                "Tap Stop to save the scan before leaving"
            }
        )
    }

    // Auto-clear status toast after 3.2 seconds
    LaunchedEffect(hudState.statusToast) {
        if (hudState.statusToast != null) {
            delay(3200L)
            arController.clearStatusToast()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
    ) {
        // 1. Live Full-Screen ARCore Camera + World-Locked 3D Voxel Overlay
        if (hasCameraPermission &&
            hudState.arSupportStatus == ArCoreSupportStatus.SUPPORTED &&
            !deferArSessionStart
        ) {
            val renderer = remember(arController) {
                ArCoreGlRenderer(
                    context = context.applicationContext,
                    voxelMap = arController.voxelMap,
                    onSurfaceTextureReady = { /* texture bound inside onDrawFrame */ },
                    onArFrameUpdate = { session, frame -> arController.onArFrame(session, frame) },
                    withSession = { block -> arController.withActiveSession(block) },
                    getSettings = { arController.currentSettings },
                    getOverlayMode = { arController.hudState.value.overlayMode },
                    getPins = { arController.getCurrentPins() },
                )
            }
            val glSurfaceView = remember(context) {
                GLSurfaceView(context).apply {
                    preserveEGLContextOnPause = true
                    setEGLContextClientVersion(3)
                    setEGLConfigChooser(8, 8, 8, 8, 16, 0)
                    setRenderer(renderer)
                    renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                }
            }

            DisposableEffect(lifecycleOwner, glSurfaceView, hasCameraPermission) {
                var glResumed = false
                fun resumeArAndGl() {
                    arController.onLocationPermissionChanged()
                    if (activity != null && arController.resumeArSession(activity) && !glResumed) {
                        try {
                            glSurfaceView.onResume()
                            glResumed = true
                        } catch (_: Throwable) {
                        }
                    }
                }
                fun pauseGlAndAr() {
                    if (glResumed) {
                        try {
                            glSurfaceView.onPause()
                        } catch (_: Throwable) {
                        }
                        glResumed = false
                    }
                    arController.pauseArSession()
                }
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> resumeArAndGl()
                        Lifecycle.Event.ON_PAUSE -> pauseGlAndAr()
                        else -> Unit
                    }
                }
                // addObserver replays ON_RESUME synchronously if lifecycle is already RESUMED.
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                    pauseGlAndAr()
                }
            }

            AndroidView(
                factory = { glSurfaceView },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("ar_camera_surface"),
            )
        } else if (hasCameraPermission &&
            hudState.arSupportStatus == ArCoreSupportStatus.SUPPORTED &&
            deferArSessionStart
        ) {
            // Brief blank canvas while one-time location permission prompt is shown
            Box(modifier = Modifier.fillMaxSize())
        } else {
            // Permission / ARCore availability gating card
            ArGatingCard(
                hasCameraPermission = hasCameraPermission,
                arSupportStatus = hudState.arSupportStatus,
                errorMessage = hudState.arErrorMessage,
                onRequestCameraPermission = onRequestCameraPermission,
                onOpenAppSettings = onOpenAppSettings,
                onRetryArCoreInstall = onRetryArCoreInstall,
                onOpenScans = onOpenScans,
                onCheckLastScan = onCheckLastScan,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // 2. Landscape Field-Instrument HUD Overlay
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // Top Telemetry Strip
            TopTelemetryBar(
                hudState = hudState,
                isVerifying = isVerifying,
                onCycleOverlayMode = { arController.cycleOverlayMode() },
                onCheckLastScan = onCheckLastScan,
                onOpenScans = onOpenScans,
                onOpenSettings = onOpenSettings,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(),
            )

            // Center-Top Large Warnings Banner Stack
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 60.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (warning in hudState.activeWarnings.take(2)) {
                    LargeWarningBanner(
                        message = warning,
                        isCritical = warning.startsWith("Tracking") ||
                            warning.startsWith("Position jumped") ||
                            warning.startsWith("Phone") ||
                            warning.startsWith("Low storage"),
                    )
                }

                val gapReason = hudState.photoGapReason
                AnimatedVisibility(
                    visible = gapReason != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    if (gapReason != null) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = ObsidianBg.copy(alpha = 0.88f),
                            border = BorderStroke(1.5.dp, AmberGold),
                            modifier = Modifier.testTag("photo_gap_reason_banner"),
                        ) {
                            Text(
                                text = gapReason,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = AmberGold,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = hudState.showNewSegmentPrompt,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    Button(
                        onClick = { arController.requestNewSegmentNow() },
                        colors = ButtonDefaults.buttonColors(containerColor = AmberGold, contentColor = ObsidianBg),
                        modifier = Modifier.testTag("start_new_segment_button"),
                    ) {
                        Text(
                            text = "Can't recover? Start Segment ${hudState.segmentIndex + 1}",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }

                // Finalizing / 2.5 cm point cloud rebuild progress card
                AnimatedVisibility(
                    visible = hudState.recordingState == RecordingState.FINALIZING,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = SlateSurface.copy(alpha = 0.95f),
                        border = BorderStroke(1.dp, SurveyCyan),
                        shadowElevation = 6.dp,
                        modifier = Modifier
                            .width(340.dp)
                            .testTag("finalizing_progress_card"),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val pct = ((hudState.finalizingProgress ?: 0f) * 100f).toInt().coerceIn(0, 100)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = hudState.finalizingLabel ?: "Finalizing scan…",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TextPrimary,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "$pct%",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = SurveyCyan,
                                )
                            }
                            LinearProgressIndicator(
                                progress = { hudState.finalizingProgress ?: 0f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp),
                                color = SurveyCyan,
                                trackColor = SlateBorder,
                            )
                        }
                    }
                }

                // Transient status toast
                val toast = hudState.statusToast
                AnimatedVisibility(visible = toast != null, enter = fadeIn(), exit = fadeOut()) {
                    if (toast != null) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = SlateSurface.copy(alpha = 0.92f),
                            border = BorderStroke(1.dp, SurveyCyan.copy(alpha = 0.6f)),
                        ) {
                            Text(
                                text = toast,
                                style = MaterialTheme.typography.labelLarge,
                                color = TextPrimary,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }

            // Bottom-Left: Top-Down Mini Map + Quick "Pin Here" & "Re-meter" Controls
            if (hasCameraPermission && hudState.arSupportStatus == ArCoreSupportStatus.SUPPORTED) {
                Row(
                    modifier = Modifier.align(Alignment.BottomStart),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MiniTopDownMapCard(
                        snapshot = hudState.mapSnapshot,
                        onExpand = onExpandMap,
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.Start,
                    ) {
                        // Exposure & White Balance Lock Status Badge
                        val (aeLabel, aeColor) = when (hudState.exposureLockState) {
                            ExposureLockState.LOCKED -> stringResource(R.string.exposure_locked_label) to SignalEmerald
                            ExposureLockState.SETTLING -> stringResource(R.string.exposure_settling_label) to AmberGold
                            ExposureLockState.OFF_STANDARD_ARCORE -> stringResource(R.string.exposure_standard_label) to TextSecondary
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = HudScrim,
                            border = BorderStroke(1.dp, aeColor.copy(alpha = 0.55f)),
                            modifier = Modifier.testTag("exposure_status_badge"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = if (hudState.exposureLockState == ExposureLockState.LOCKED) {
                                        Icons.Default.Lock
                                    } else {
                                        Icons.Default.Exposure
                                    },
                                    contentDescription = null,
                                    tint = aeColor,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = aeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = aeColor,
                                )
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilledTonalButton(
                                onClick = { arController.dropPinAtCurrentPosition() },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("hud_drop_pin_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AddLocationAlt,
                                    contentDescription = null,
                                    tint = PinAccent,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_drop_pin))
                            }
                            FilledTonalButton(
                                onClick = { arController.remeterExposure() },
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = SurveyCyan.copy(alpha = 0.18f),
                                    contentColor = TextPrimary,
                                ),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("remeter_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Exposure,
                                    contentDescription = null,
                                    tint = SurveyCyan,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_remeter))
                            }
                        }
                    }
                }
            }

            // Right-Hand Ergonomic Landscape Capture Rail (Start / Pause / Resume / Stop)
            if (hasCameraPermission && hudState.arSupportStatus == ArCoreSupportStatus.SUPPORTED) {
                RightCaptureControlRail(
                    recordingState = hudState.recordingState,
                    onStart = { arController.startNewScan() },
                    onPause = { arController.pauseRecording() },
                    onResume = { arController.resumeRecording() },
                    onStop = { arController.stopAndFinalizeScan() },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(top = 48.dp),
                )
            }
        }
    }
}

@Composable
private fun TopTelemetryBar(
    hudState: CaptureHudState,
    isVerifying: Boolean,
    onCycleOverlayMode: () -> Unit,
    onCheckLastScan: () -> Unit,
    onOpenScans: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = HudScrim,
        border = BorderStroke(1.dp, SlateBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            // Left: Segment + Tracking + Depth mode status
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val trackColor = when {
                    hudState.isTrackingGood -> SignalEmerald
                    hudState.arSupportStatus == ArCoreSupportStatus.SUPPORTED -> AmberGold
                    else -> CrimsonAlert
                }
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(trackColor, CircleShape)
                )
                Text(
                    text = String.format(Locale.US, "SEG %02d", hudState.segmentIndex),
                    style = MaterialTheme.typography.labelMedium,
                    color = SurveyCyan,
                )
                val depthColor = when (hudState.isDepthSupported) {
                    true -> SignalEmerald
                    false -> AmberGold
                    null -> TextSecondary
                }
                Text(
                    text = hudState.depthModeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = depthColor,
                )
            }

            // Center: Photos, Depth %, Elapsed Time, Free Storage
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TelemetryMetric(label = "PHOTOS", value = "${hudState.photoCount}")
                val depthPct = hudState.depthCoveragePercent
                val depthPctColor = when {
                    depthPct == null -> TextSecondary
                    depthPct >= 80 -> SignalEmerald
                    depthPct >= 50 -> AmberGold
                    else -> CrimsonAlert
                }
                TelemetryMetric(
                    label = "DEPTH",
                    value = depthPct?.let { "$it%" } ?: "—",
                    valueColor = depthPctColor,
                    modifier = Modifier.testTag("hud_depth_percent"),
                )
                TelemetryMetric(label = "TIME", value = formatElapsedTime(hudState.elapsedMs))
                val gps = hudState.gpsStatus
                val (gpsValue, gpsColor) = when (gps.availability) {
                    GpsAvailabilityState.FIX -> {
                        val acc = gps.accuracyMeters
                        if (acc != null && acc.isFinite() && acc > 0f) {
                            val col = when {
                                acc <= 5.0f -> SignalEmerald
                                acc <= 12.0f -> AmberGold
                                else -> CrimsonAlert
                            }
                            String.format(Locale.US, "±%.1fm", acc) to col
                        } else {
                            "Fix" to SignalEmerald
                        }
                    }
                    GpsAvailabilityState.SEARCHING -> stringResource(R.string.gps_searching) to AmberGold
                    GpsAvailabilityState.PROVIDER_OFF -> stringResource(R.string.gps_off) to AmberGold
                    GpsAvailabilityState.NO_PERMISSION -> stringResource(R.string.gps_denied) to TextSecondary
                    GpsAvailabilityState.UNAVAILABLE -> stringResource(R.string.gps_unavailable) to TextSecondary
                }
                TelemetryMetric(
                    label = stringResource(R.string.gps_label),
                    value = gpsValue,
                    valueColor = gpsColor,
                    modifier = Modifier.testTag("hud_gps_accuracy"),
                )
                TelemetryMetric(label = "FREE", value = formatBytes(hudState.freeStorageBytes))
            }

            // Right: 3-Mode Overlay Button, Check Last Scan, Scans, Settings (all 48dp+ touch targets)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val (modeText, modeColor, modeIcon) = when (hudState.overlayMode) {
                    OverlayMode.VISIBLE_ONLY -> Triple(
                        stringResource(R.string.overlay_mode_visible_only),
                        SurveyCyan,
                        Icons.Default.Layers,
                    )
                    OverlayMode.NEEDS_WORK -> Triple(
                        stringResource(R.string.overlay_mode_needs_work),
                        AmberGold,
                        Icons.Default.Layers,
                    )
                    OverlayMode.OFF -> Triple(
                        stringResource(R.string.overlay_mode_off),
                        TextSecondary,
                        Icons.Default.LayersClear,
                    )
                }
                FilledTonalButton(
                    onClick = onCycleOverlayMode,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = modeColor.copy(alpha = 0.16f),
                        contentColor = modeColor,
                    ),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("overlay_mode_button"),
                ) {
                    Icon(
                        imageVector = modeIcon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = modeText,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                IconButton(
                    onClick = onCheckLastScan,
                    enabled = !isVerifying,
                    modifier = Modifier.testTag("hud_check_last_scan_button"),
                ) {
                    if (isVerifying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = SignalEmerald,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.FactCheck,
                            contentDescription = stringResource(R.string.action_check_last_scan),
                            tint = SignalEmerald,
                        )
                    }
                }
                IconButton(
                    onClick = onOpenScans,
                    modifier = Modifier.testTag("open_scans_button"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Folder,
                        contentDescription = stringResource(R.string.action_scans),
                        tint = TextPrimary,
                    )
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("open_settings_button"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = stringResource(R.string.action_settings),
                        tint = TextPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun TelemetryMetric(
    label: String,
    value: String,
    valueColor: Color = TextPrimary,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = valueColor,
        )
    }
}

@Composable
private fun LargeWarningBanner(
    message: String,
    isCritical: Boolean,
) {
    val bg = if (isCritical) CrimsonAlert.copy(alpha = 0.92f) else AmberGold.copy(alpha = 0.94f)
    val fg = if (isCritical) Color.White else ObsidianBg
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bg,
        shadowElevation = 6.dp,
        modifier = Modifier.testTag("warning_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = fg,
            )
        }
    }
}

@Composable
private fun RightCaptureControlRail(
    recordingState: RecordingState,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = HudScrim,
        border = BorderStroke(1.dp, SlateBorder),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (recordingState) {
                RecordingState.IDLE -> {
                    Button(
                        onClick = onStart,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SignalEmerald,
                            contentColor = ObsidianBg,
                        ),
                        modifier = Modifier
                            .width(108.dp)
                            .height(60.dp)
                            .testTag("start_button"),
                    ) {
                        Icon(Icons.Default.FiberManualRecord, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_start), style = MaterialTheme.typography.titleMedium)
                    }
                }
                RecordingState.RECORDING -> {
                    Button(
                        onClick = onPause,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AmberGold,
                            contentColor = ObsidianBg,
                        ),
                        modifier = Modifier
                            .width(108.dp)
                            .height(54.dp)
                            .testTag("pause_button"),
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_pause))
                    }
                    Button(
                        onClick = onStop,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CrimsonAlert,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .width(108.dp)
                            .height(54.dp)
                            .testTag("stop_button"),
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_stop))
                    }
                }
                RecordingState.PAUSED -> {
                    Button(
                        onClick = onResume,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SignalEmerald,
                            contentColor = ObsidianBg,
                        ),
                        modifier = Modifier
                            .width(108.dp)
                            .height(54.dp)
                            .testTag("resume_button"),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_resume))
                    }
                    Button(
                        onClick = onStop,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CrimsonAlert,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .width(108.dp)
                            .height(54.dp)
                            .testTag("stop_button"),
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_stop))
                    }
                }
                RecordingState.FINALIZING -> {
                    Column(
                        modifier = Modifier
                            .width(108.dp)
                            .padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(color = SurveyCyan, modifier = Modifier.size(28.dp))
                        Text(
                            text = "Saving…",
                            style = MaterialTheme.typography.labelMedium,
                            color = TextPrimary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArGatingCard(
    hasCameraPermission: Boolean,
    arSupportStatus: ArCoreSupportStatus,
    errorMessage: String?,
    onRequestCameraPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onRetryArCoreInstall: () -> Unit,
    onOpenScans: () -> Unit,
    onCheckLastScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .padding(24.dp)
            .fillMaxWidth(0.72f),
        shape = RoundedCornerShape(18.dp),
        color = SlateSurface,
        border = BorderStroke(1.dp, SlateBorder),
    ) {
        Column(
            modifier = Modifier.padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Default.CameraAlt,
                contentDescription = null,
                tint = SurveyCyan,
                modifier = Modifier.size(36.dp),
            )
            when {
                !hasCameraPermission -> {
                    Text(
                        text = stringResource(R.string.camera_permission_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary,
                    )
                    Text(
                        text = stringResource(R.string.camera_permission_rationale),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onRequestCameraPermission,
                            modifier = Modifier.testTag("grant_camera_button"),
                        ) {
                            Text(stringResource(R.string.grant_camera_permission))
                        }
                        OutlinedButton(onClick = onOpenAppSettings) {
                            Text(stringResource(R.string.open_app_settings))
                        }
                    }
                }
                arSupportStatus == ArCoreSupportStatus.CHECKING -> {
                    CircularProgressIndicator(color = SurveyCyan, modifier = Modifier.size(28.dp))
                    Text(
                        text = stringResource(R.string.arcore_checking),
                        style = MaterialTheme.typography.bodyLarge,
                        color = TextPrimary,
                    )
                }
                arSupportStatus == ArCoreSupportStatus.NEEDS_INSTALL -> {
                    Text(
                        text = stringResource(R.string.arcore_install_required),
                        style = MaterialTheme.typography.bodyLarge,
                        color = TextPrimary,
                    )
                    Button(onClick = onRetryArCoreInstall) {
                        Text(stringResource(R.string.arcore_install_button))
                    }
                }
                else -> {
                    Text(
                        text = stringResource(R.string.arcore_unsupported_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = AmberGold,
                    )
                    Text(
                        text = errorMessage ?: stringResource(R.string.arcore_unsupported_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        // A camera/ARCore start error is often temporary (camera briefly held
                        // by another app). Without a retry the only way out was restarting.
                        if (arSupportStatus == ArCoreSupportStatus.ERROR) {
                            Button(
                                onClick = onRetryArCoreInstall,
                                modifier = Modifier.testTag("retry_ar_button"),
                            ) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                        Button(onClick = onOpenScans) {
                            Text(stringResource(R.string.browse_scans_offline))
                        }
                        OutlinedButton(onClick = onCheckLastScan) {
                            Text(stringResource(R.string.action_check_last_scan))
                        }
                    }
                }
            }
        }
    }
}

private fun formatElapsedTime(elapsedMs: Long): String {
    val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}
