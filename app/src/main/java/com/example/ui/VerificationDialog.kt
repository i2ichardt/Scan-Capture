package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.capture.ScanVerificationResult
import com.example.ui.theme.AmberGold
import com.example.ui.theme.CrimsonAlert
import com.example.ui.theme.SignalEmerald
import com.example.ui.theme.SlateSurfaceHigh
import com.example.ui.theme.SurveyCyan
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.Locale

@Composable
fun VerificationResultDialog(
    result: ScanVerificationResult,
    onDismiss: () -> Unit,
) {
    val accent = if (result.passed) SignalEmerald else CrimsonAlert
    val badgeText = if (result.passed) {
        stringResource(R.string.check_scan_pass)
    } else {
        stringResource(R.string.check_scan_fail)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("verification_result_dialog"),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (result.passed) Icons.Default.CheckCircle else Icons.Default.Error,
                    contentDescription = badgeText,
                    tint = accent,
                    modifier = Modifier.size(28.dp),
                )
                Column {
                    Text(
                        text = "${stringResource(R.string.check_scan_title)}: $badgeText",
                        style = MaterialTheme.typography.titleLarge,
                        color = accent,
                    )
                    Text(
                        text = result.scanName,
                        style = MaterialTheme.typography.labelMedium,
                        color = TextSecondary,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = result.summary,
                    style = MaterialTheme.typography.bodyLarge,
                    color = TextPrimary,
                )

                for (seg in result.segmentReports) {
                    val depthPct = if (seg.transformsFrameCount > 0) {
                        (seg.depthFileCount * 100) / seg.transformsFrameCount
                    } else 0
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = SlateSurfaceHigh,
                        border = BorderStroke(
                            1.dp,
                            if (seg.passed) SignalEmerald.copy(alpha = 0.5f) else CrimsonAlert.copy(alpha = 0.6f),
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = seg.segmentName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = TextPrimary,
                                )
                                Text(
                                    text = if (seg.passed) "PASS" else "FAIL",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (seg.passed) SignalEmerald else CrimsonAlert,
                                )
                            }
                            VerifyStatLine(
                                "Photos with depth",
                                "${seg.depthFileCount} / ${seg.transformsFrameCount} ($depthPct%)",
                            )
                            VerifyStatLine(
                                "Pose jumps",
                                "${seg.poseJumpCount}",
                                valueColor = if (seg.poseJumpCount == 0) SignalEmerald else AmberGold,
                            )
                            VerifyStatLine(
                                "Longest photo gap",
                                String.format(
                                    Locale.US,
                                    "%.1f s (%d gaps > 2.5 s)",
                                    seg.longestGapSeconds,
                                    seg.gapsOver25SecCount,
                                ),
                                valueColor = if (seg.longestGapSeconds <= 2.5) SignalEmerald else AmberGold,
                            )
                            VerifyStatLine(
                                "Exposure range",
                                seg.exposureRangeLabel,
                            )
                            VerifyStatLine(
                                "Point cloud",
                                String.format(Locale.US, "%,d points", seg.plyPointCount),
                            )
                            VerifyStatLine(
                                "ply_file_path",
                                if (seg.plyFilePathPresent && seg.hasPointsPly) "Present & file exists" else "Missing",
                                valueColor = if (seg.plyFilePathPresent && seg.hasPointsPly) SignalEmerald else CrimsonAlert,
                            )
                            VerifyStatLine(
                                "GPS points",
                                "${seg.gpsPointCount}",
                                valueColor = if (seg.gpsPointCount > 0) SurveyCyan else TextSecondary,
                            )
                            val bestAccStr = seg.bestGpsAccuracyMeters?.let {
                                String.format(Locale.US, "±%.1f m", it)
                            } ?: "None"
                            val bestAccColor = when {
                                seg.bestGpsAccuracyMeters == null -> TextSecondary
                                seg.bestGpsAccuracyMeters <= 5.0 -> SignalEmerald
                                seg.bestGpsAccuracyMeters <= 12.0 -> AmberGold
                                else -> CrimsonAlert
                            }
                            VerifyStatLine(
                                "Best GPS accuracy",
                                bestAccStr,
                                valueColor = bestAccColor,
                            )
                            if (seg.issues.isNotEmpty()) {
                                Spacer(Modifier.height(2.dp))
                                for (issue in seg.issues) {
                                    Text(
                                        text = "• $issue",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = CrimsonAlert,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                modifier = Modifier.testTag("verification_dismiss_button"),
            ) {
                Text(stringResource(R.string.action_close))
            }
        },
    )
}

@Composable
private fun VerifyStatLine(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = SurveyCyan,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
        Text(text = value, style = MaterialTheme.typography.labelSmall, color = valueColor)
    }
}
