package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ar.ArCoreSupportStatus
import com.example.ui.AppScreen
import com.example.ui.CaptureHudScreen
import com.example.ui.FullScreenMapOverlay
import com.example.ui.ScanCaptureViewModel
import com.example.ui.ScansScreen
import com.example.ui.SettingsScreen
import com.example.ui.VerificationResultDialog
import com.example.ui.theme.ScanCaptureTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Keep the screen on throughout outdoor scanning sessions
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            ScanCaptureTheme {
                ScanCaptureRoot()
            }
        }
    }
}

@Composable
fun ScanCaptureRoot(
    viewModel: ScanCaptureViewModel = viewModel(),
) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity

    val hudState by viewModel.hudState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val scans by viewModel.scans.collectAsStateWithLifecycle()
    val isLoadingScans by viewModel.isLoadingScans.collectAsStateWithLifecycle()
    val activeScreen by viewModel.activeScreen.collectAsStateWithLifecycle()
    val verificationResult by viewModel.verificationResult.collectAsStateWithLifecycle()
    val isVerifying by viewModel.isVerifying.collectAsStateWithLifecycle()
    val isExportingZip by viewModel.isExportingZip.collectAsStateWithLifecycle()
    val uiMessage by viewModel.uiMessage.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    var hasFineLocationPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var locationPromptAttempted by remember { mutableStateOf(false) }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasFineLocationPermission = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        viewModel.arController.onLocationPermissionChanged()
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    // Android SAF Folder Picker (defaults initial location to Documents on API 26+)
    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
            }
            viewModel.setSaveFolderFromSaf(uri)
        }
    }

    // Android SAF CreateDocument for ZIP export
    val createZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri: Uri? ->
        if (uri != null) {
            val stream = context.contentResolver.openOutputStream(uri)
            viewModel.exportPendingScanZip(stream)
        } else {
            viewModel.pendingZipScan = null
        }
    }

    // Request camera permission automatically on first launch
    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Request precise location permission once after camera permission is granted.
    // Scanning continues normally if the user refuses.
    LaunchedEffect(hasCameraPermission) {
        if (hasCameraPermission && !hasFineLocationPermission && !locationPromptAttempted) {
            locationPromptAttempted = true
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
    }

    // Re-check ARCore availability if transient checking state returned on launch
    LaunchedEffect(hudState.arSupportStatus) {
        if (hudState.arSupportStatus == ArCoreSupportStatus.CHECKING) {
            delay(350L)
            viewModel.arController.checkAvailability()
        }
    }

    LaunchedEffect(uiMessage) {
        val msg = uiMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearUiMessage()
        }
    }

    val launchFolderPicker: () -> Unit = {
        val initialUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Documents"
            )
        } else {
            null
        }
        folderPickerLauncher.launch(initialUri)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when (activeScreen) {
            AppScreen.CAPTURE -> {
                CaptureHudScreen(
                    arController = viewModel.arController,
                    hudState = hudState,
                    hasCameraPermission = hasCameraPermission,
                    isVerifying = isVerifying,
                    onRequestCameraPermission = {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    },
                    onOpenAppSettings = {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        )
                        context.startActivity(intent)
                    },
                    onRetryArCoreInstall = {
                        if (activity != null) {
                            viewModel.arController.resumeArSession(activity)
                        }
                    },
                    onExpandMap = { viewModel.navigateTo(AppScreen.FULL_MAP) },
                    onOpenScans = { viewModel.navigateTo(AppScreen.SCANS) },
                    onOpenSettings = { viewModel.navigateTo(AppScreen.SETTINGS) },
                    onCheckLastScan = { viewModel.checkLastScan() },
                )
            }

            AppScreen.FULL_MAP -> {
                FullScreenMapOverlay(
                    snapshot = hudState.mapSnapshot,
                    onDropPinAtCurrent = { viewModel.arController.dropPinAtCurrentPosition() },
                    onDropPinAtWorld = { wx, wz -> viewModel.arController.dropPinAtWorldXZ(wx, wz) },
                    onRemovePin = { id -> viewModel.arController.removePin(id) },
                    onClose = { viewModel.navigateBack() },
                )
            }

            AppScreen.SCANS -> {
                ScansScreen(
                    scans = scans,
                    isLoading = isLoadingScans,
                    isExportingZip = isExportingZip,
                    saveFolderLabel = settings.saveFolderLabel,
                    onChooseFolder = launchFolderPicker,
                    onCheckLastScan = { viewModel.checkLastScan() },
                    onCheckScan = { scan -> viewModel.checkSpecificScan(scan.name) },
                    onRenameScan = { scan, newName -> viewModel.renameScan(scan, newName) },
                    onExportZip = { scan ->
                        viewModel.pendingZipScan = scan
                        createZipLauncher.launch("${scan.name}.zip")
                    },
                    onDeleteScan = { scan -> viewModel.deleteScan(scan) },
                    onBack = { viewModel.navigateBack() },
                )
            }

            AppScreen.SETTINGS -> {
                SettingsScreen(
                    settings = settings,
                    isDepthSupported = hudState.isDepthSupported,
                    cameraModeLabel = hudState.cameraModeLabel,
                    onChooseFolder = launchFolderPicker,
                    onResetFolder = { viewModel.resetSaveFolderToDefault() },
                    onUpdateGreenThresholds = { minPhotos, minDirs, maxDist ->
                        viewModel.updateGreenThresholds(minPhotos, minDirs, maxDist)
                    },
                    onUpdateCaptureThresholds = { moveM, turnDeg, sharp ->
                        viewModel.updateCaptureThresholds(moveM, turnDeg, sharp)
                    },
                    onUpdateDepthSettings = { conf, maxD ->
                        viewModel.updateDepthSettings(conf, maxD)
                    },
                    onUpdateOverlayMaxDistance = { rangeM ->
                        viewModel.updateOverlayMaxDistance(rangeM)
                    },
                    onUpdateLockExposureSharedCamera = { enabled ->
                        viewModel.updateLockExposureSharedCamera(enabled)
                    },
                    onBack = { viewModel.navigateBack() },
                )
            }
        }

        // Plain-English PASS/FAIL Verification Dialog
        val result = verificationResult
        if (result != null) {
            VerificationResultDialog(
                result = result,
                onDismiss = { viewModel.dismissVerificationResult() },
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
