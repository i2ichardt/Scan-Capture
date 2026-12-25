package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.mapping.CoverageStatus
import com.example.mapping.TopDownMapSnapshot
import com.example.ui.theme.HudScrim
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PinAccent
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateSurface
import com.example.ui.theme.SurveyCyan
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.VoxelGreen
import com.example.ui.theme.VoxelRed
import com.example.ui.theme.VoxelYellow
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Compact corner top-down live map showing camera path, current position & direction,
 * Red/Yellow/Green scanned surfaces (blank = unscanned), and dropped pins.
 * Tapping expands it to full screen with pinch zoom.
 */
@Composable
fun MiniTopDownMapCard(
    snapshot: TopDownMapSnapshot,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .size(width = 188.dp, height = 132.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onExpand)
            .testTag("minimap_card"),
        shape = RoundedCornerShape(14.dp),
        color = HudScrim,
        border = BorderStroke(1.dp, SlateBorder),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawTopDownMap(
                    snapshot = snapshot,
                    pixelsPerMeter = 18f,
                    panOffset = Offset.Zero,
                    centerOnCamera = true,
                )
            }
            // Top-left compact stats badge
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(ObsidianBg.copy(alpha = 0.72f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                LegendDot(VoxelGreen)
                Text(
                    text = "${snapshot.greenCount}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextPrimary,
                )
                LegendDot(VoxelYellow)
                Text(
                    text = "${snapshot.yellowCount}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextPrimary,
                )
                LegendDot(VoxelRed)
                Text(
                    text = "${snapshot.redCount}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextPrimary,
                )
            }
            // Top-right expand icon
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(24.dp)
                    .background(ObsidianBg.copy(alpha = 0.72f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.OpenInFull,
                    contentDescription = "Expand top-down map",
                    tint = TextPrimary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/**
 * Full-screen interactive top-down map with pinch-to-zoom, pan, recenter,
 * and tap-to-drop "Come back here" pins in blank unscanned space.
 */
@Composable
fun FullScreenMapOverlay(
    snapshot: TopDownMapSnapshot,
    onDropPinAtCurrent: () -> Unit,
    onDropPinAtWorld: (Float, Float) -> Unit,
    onRemovePin: (Long) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)

    var zoomScale by remember { mutableFloatStateOf(42f) } // pixels per meter
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .testTag("fullscreen_map_canvas")
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        zoomScale = (zoomScale * zoom).coerceIn(10f, 180f)
                        panOffset += pan
                    }
                }
                .pointerInput(snapshot.cameraX, snapshot.cameraZ, snapshot.pins, zoomScale, panOffset) {
                    detectTapGestures { tapOffset ->
                        val cx = size.width / 2f + panOffset.x
                        val cy = size.height / 2f + panOffset.y
                        val worldX = snapshot.cameraX + (tapOffset.x - cx) / zoomScale
                        val worldZ = snapshot.cameraZ + (tapOffset.y - cy) / zoomScale

                        // Tap near an existing pin to remove it; otherwise drop a new pin
                        val nearbyPin = snapshot.pins.minByOrNull { pin ->
                            hypot(
                                (pin.xMeters - worldX).toDouble(),
                                (pin.zMeters - worldZ).toDouble()
                            )
                        }
                        val hitRadiusMeters = (32f / zoomScale).coerceAtLeast(0.35f)
                        if (nearbyPin != null &&
                            hypot(
                                (nearbyPin.xMeters - worldX).toDouble(),
                                (nearbyPin.zMeters - worldZ).toDouble()
                            ) <= hitRadiusMeters
                        ) {
                            onRemovePin(nearbyPin.id)
                        } else {
                            onDropPinAtWorld(worldX, worldZ)
                        }
                    }
                },
        ) {
            drawTopDownMap(
                snapshot = snapshot,
                pixelsPerMeter = zoomScale,
                panOffset = panOffset,
                centerOnCamera = true,
            )
        }

        // Top bar
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(12.dp),
            shape = RoundedCornerShape(14.dp),
            color = SlateSurface.copy(alpha = 0.92f),
            border = BorderStroke(1.dp, SlateBorder),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Top-Down Coverage Map",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary,
                    )
                    Text(
                        text = stringResource(R.string.map_blank_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onDropPinAtCurrent,
                        modifier = Modifier.testTag("map_drop_pin_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.AddLocationAlt,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_drop_pin))
                    }
                    FilledTonalButton(
                        onClick = {
                            panOffset = Offset.Zero
                            zoomScale = 42f
                        },
                        modifier = Modifier.testTag("map_recenter_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.MyLocation,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_recenter))
                    }
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.testTag("map_close_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = TextPrimary,
                        )
                    }
                }
            }
        }

        // Bottom legend pill
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(12.dp),
            shape = RoundedCornerShape(12.dp),
            color = SlateSurface.copy(alpha = 0.92f),
            border = BorderStroke(1.dp, SlateBorder),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LegendItem(VoxelRed, "${stringResource(R.string.legend_red)} (${snapshot.redCount})")
                LegendItem(VoxelYellow, "${stringResource(R.string.legend_yellow)} (${snapshot.yellowCount})")
                LegendItem(VoxelGreen, "${stringResource(R.string.legend_green)} (${snapshot.greenCount})")
                LegendItem(PinAccent, "${stringResource(R.string.legend_pin)} (${snapshot.pins.size})")
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color) {
    Box(
        modifier = Modifier
            .size(8.dp)
            .background(color, CircleShape)
    )
}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(color, CircleShape)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = TextPrimary,
        )
    }
}

private fun DrawScope.drawTopDownMap(
    snapshot: TopDownMapSnapshot,
    pixelsPerMeter: Float,
    panOffset: Offset,
    centerOnCamera: Boolean,
) {
    val originX = size.width / 2f + panOffset.x
    val originY = size.height / 2f + panOffset.y
    val refX = if (centerOnCamera) snapshot.cameraX else 0f
    val refZ = if (centerOnCamera) snapshot.cameraZ else 0f

    fun toScreen(wx: Float, wz: Float): Offset {
        return Offset(
            x = originX + (wx - refX) * pixelsPerMeter,
            y = originY + (wz - refZ) * pixelsPerMeter,
        )
    }

    // Subtle 1-meter reference grid on blank unscanned space
    val gridStepPx = pixelsPerMeter
    if (gridStepPx >= 12f) {
        val gridColor = Color(0xFF1E293B).copy(alpha = 0.55f)
        val startX = (originX - refX * pixelsPerMeter) % gridStepPx
        var gx = startX
        while (gx < size.width) {
            drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
            gx += gridStepPx
        }
        val startY = (originY - refZ * pixelsPerMeter) % gridStepPx
        var gy = startY
        while (gy < size.height) {
            drawLine(gridColor, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
            gy += gridStepPx
        }
    }

    // Draw 10 cm scanned surface cells (unscanned space stays blank)
    val cellPx = (0.10f * pixelsPerMeter).coerceAtLeast(2.2f)
    val halfCell = cellPx / 2f
    for (cell in snapshot.cells) {
        val pt = toScreen(cell.xMeters, cell.zMeters)
        if (pt.x < -cellPx || pt.x > size.width + cellPx || pt.y < -cellPx || pt.y > size.height + cellPx) {
            continue
        }
        val color = when (cell.status) {
            CoverageStatus.RED -> VoxelRed.copy(alpha = 0.85f)
            CoverageStatus.YELLOW -> VoxelYellow.copy(alpha = 0.85f)
            CoverageStatus.GREEN -> VoxelGreen.copy(alpha = 0.85f)
        }
        drawRect(
            color = color,
            topLeft = Offset(pt.x - halfCell, pt.y - halfCell),
            size = Size(cellPx, cellPx),
        )
    }

    // Draw walk path polyline
    if (snapshot.pathPoints.size >= 2) {
        val path = Path()
        val first = toScreen(snapshot.pathPoints[0].first, snapshot.pathPoints[0].second)
        path.moveTo(first.x, first.y)
        for (i in 1 until snapshot.pathPoints.size) {
            val p = toScreen(snapshot.pathPoints[i].first, snapshot.pathPoints[i].second)
            path.lineTo(p.x, p.y)
        }
        drawPath(
            path = path,
            color = Color.White.copy(alpha = 0.78f),
            style = Stroke(width = 2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }

    // Draw "Come back here" pins
    for (pin in snapshot.pins) {
        val pt = toScreen(pin.xMeters, pin.zMeters)
        drawCircle(
            color = PinAccent.copy(alpha = 0.25f),
            radius = 14f,
            center = pt,
        )
        drawCircle(
            color = PinAccent,
            radius = 6.5f,
            center = pt,
        )
        drawCircle(
            color = Color.White,
            radius = 2.5f,
            center = pt,
        )
    }

    // Draw current camera position & viewing direction cone
    val camPt = toScreen(snapshot.cameraX, snapshot.cameraZ)
    val headingRad = atan2(snapshot.cameraForwardZ.toDouble(), snapshot.cameraForwardX.toDouble())
    val coneLen = 28f
    val spreadRad = Math.toRadians(28.0)
    val leftPt = Offset(
        x = camPt.x + (cos(headingRad - spreadRad) * coneLen).toFloat(),
        y = camPt.y + (sin(headingRad - spreadRad) * coneLen).toFloat(),
    )
    val rightPt = Offset(
        x = camPt.x + (cos(headingRad + spreadRad) * coneLen).toFloat(),
        y = camPt.y + (sin(headingRad + spreadRad) * coneLen).toFloat(),
    )
    val conePath = Path().apply {
        moveTo(camPt.x, camPt.y)
        lineTo(leftPt.x, leftPt.y)
        lineTo(rightPt.x, rightPt.y)
        close()
    }
    drawPath(conePath, color = SurveyCyan.copy(alpha = 0.35f))
    drawCircle(color = Color.White, radius = 6.5f, center = camPt)
    drawCircle(color = SurveyCyan, radius = 4.2f, center = camPt)
}
