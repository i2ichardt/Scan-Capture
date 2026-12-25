package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FactCheck
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ScanSummary
import com.example.ui.theme.CrimsonAlert
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.SignalEmerald
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateSurface
import com.example.ui.theme.SlateSurfaceHigh
import com.example.ui.theme.SurveyCyan
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ScansScreen(
    scans: List<ScanSummary>,
    isLoading: Boolean,
    isExportingZip: Boolean,
    saveFolderLabel: String,
    onChooseFolder: () -> Unit,
    onCheckLastScan: () -> Unit,
    onCheckScan: (ScanSummary) -> Unit,
    onRenameScan: (ScanSummary, String) -> Unit,
    onExportZip: (ScanSummary) -> Unit,
    onDeleteScan: (ScanSummary) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    var scanToDelete by remember { mutableStateOf<ScanSummary?>(null) }
    var scanToRename by remember { mutableStateOf<ScanSummary?>(null) }
    var scanToExportZip by remember { mutableStateOf<ScanSummary?>(null) }
    var renameInput by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        // Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("scans_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = TextPrimary,
                    )
                }
                Spacer(Modifier.width(6.dp))
                Column {
                    Text(
                        text = stringResource(R.string.scans_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = TextPrimary,
                    )
                    Text(
                        text = "Folder: $saveFolderLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = SurveyCyan,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onChooseFolder,
                    modifier = Modifier.testTag("scans_choose_folder_button"),
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.settings_choose_folder))
                }
                FilledTonalButton(
                    onClick = onCheckLastScan,
                    modifier = Modifier.testTag("scans_check_last_button"),
                ) {
                    Icon(Icons.Default.FactCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_check_last_scan))
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        if (isExportingZip) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = SurveyCyan.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, SurveyCyan.copy(alpha = 0.5f)),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = SurveyCyan)
                    Text(
                        text = "Compressing scan into ZIP archive…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextPrimary,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = SurveyCyan)
            }
        } else if (scans.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SlateSurface,
                    border = BorderStroke(1.dp, SlateBorder),
                ) {
                    Column(
                        modifier = Modifier.padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhotoLibrary,
                            contentDescription = null,
                            tint = TextSecondary,
                            modifier = Modifier.size(40.dp),
                        )
                        Text(
                            text = stringResource(R.string.scans_empty_title),
                            style = MaterialTheme.typography.titleLarge,
                            color = TextPrimary,
                        )
                        Text(
                            text = stringResource(R.string.scans_empty_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary,
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(scans, key = { it.id }) { scan ->
                    ScanRowCard(
                        scan = scan,
                        onCheck = { onCheckScan(scan) },
                        onRename = {
                            scanToRename = scan
                            renameInput = scan.name
                        },
                        onExportZip = { scanToExportZip = scan },
                        onDelete = { scanToDelete = scan },
                    )
                }
            }
        }
    }

    // Rename Dialog
    val renaming = scanToRename
    if (renaming != null) {
        AlertDialog(
            onDismissRequest = { scanToRename = null },
            title = { Text(stringResource(R.string.rename_scan_title)) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text(stringResource(R.string.rename_scan_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rename_scan_input"),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (renameInput.isNotBlank()) {
                            onRenameScan(renaming, renameInput.trim())
                        }
                        scanToRename = null
                    },
                    modifier = Modifier.testTag("rename_confirm_button"),
                ) {
                    Text(stringResource(R.string.action_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { scanToRename = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    // Delete Confirmation Dialog
    val deleting = scanToDelete
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { scanToDelete = null },
            title = { Text(stringResource(R.string.delete_scan_title)) },
            text = {
                Text(stringResource(R.string.delete_scan_message, deleting.name))
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteScan(deleting)
                        scanToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = CrimsonAlert),
                    modifier = Modifier.testTag("delete_confirm_button"),
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { scanToDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    // Exact Location Privacy Warning Dialog before ZIP Export
    val exporting = scanToExportZip
    if (exporting != null) {
        AlertDialog(
            onDismissRequest = { scanToExportZip = null },
            modifier = Modifier.testTag("zip_location_warning_dialog"),
            icon = {
                Icon(
                    imageVector = Icons.Default.LocationOn,
                    contentDescription = null,
                    tint = CrimsonAlert,
                )
            },
            title = { Text(stringResource(R.string.zip_location_warning_title)) },
            text = {
                Text(stringResource(R.string.zip_location_warning_message, exporting.name))
            },
            confirmButton = {
                Button(
                    onClick = {
                        scanToExportZip = null
                        onExportZip(exporting)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SurveyCyan, contentColor = ObsidianBg),
                    modifier = Modifier.testTag("zip_export_confirm_button"),
                ) {
                    Text(stringResource(R.string.action_export_anyway))
                }
            },
            dismissButton = {
                TextButton(onClick = { scanToExportZip = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun ScanRowCard(
    scan: ScanSummary,
    onCheck: () -> Unit,
    onRename: () -> Unit,
    onExportZip: () -> Unit,
    onDelete: () -> Unit,
) {
    val dateStr = remember(scan.lastModifiedMs) {
        SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.getDefault()).format(Date(scan.lastModifiedMs))
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = SlateSurface,
        border = BorderStroke(1.dp, SlateBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("scan_card_${scan.name}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = scan.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = dateStr,
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                    MetricChip("${scan.photoCount} photos", SurveyCyan)
                    MetricChip("${scan.segmentCount} seg", SignalEmerald)
                    MetricChip(formatBytes(scan.totalSizeBytes), TextPrimary)
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onCheck) {
                    Icon(
                        imageVector = Icons.Default.FactCheck,
                        contentDescription = "Verify ${scan.name}",
                        tint = SignalEmerald,
                    )
                }
                IconButton(onClick = onRename) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "Rename ${scan.name}",
                        tint = TextPrimary,
                    )
                }
                IconButton(onClick = onExportZip) {
                    Icon(
                        imageVector = Icons.Default.Archive,
                        contentDescription = "Export ${scan.name} as ZIP",
                        tint = SurveyCyan,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Delete ${scan.name}",
                        tint = CrimsonAlert,
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricChip(text: String, color: androidx.compose.ui.graphics.Color) {
    Box(
        modifier = Modifier
            .background(SlateSurfaceHigh, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(text = text, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) {
        String.format(Locale.US, "%.1f GB", gb)
    } else {
        val mb = bytes / (1024.0 * 1024.0)
        String.format(Locale.US, "%.1f MB", mb)
    }
}
