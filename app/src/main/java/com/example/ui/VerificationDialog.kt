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
import com.example.ui.theme.CrimsonAlert
import com.example.ui.theme.SignalEmerald
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateSurfaceHigh
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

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
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = result.summary,
                    style = MaterialTheme.typography.bodyLarge,
                    color = TextPrimary,
                )

                for (seg in result.segmentReports) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = SlateSurfaceHigh,
                        border = BorderStroke(1.dp, if (seg.passed) SignalEmerald.copy(alpha = 0.5f) else CrimsonAlert.copy(alpha = 0.6f)),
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
                            Text(
                                text = "Photos: ${seg.diskImageCount} on disk / ${seg.transformsFrameCount} in transforms.json • Depth PNGs: ${seg.depthFileCount} • PLY: ${if (seg.hasPointsPly) "OK" else "Missing"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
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
