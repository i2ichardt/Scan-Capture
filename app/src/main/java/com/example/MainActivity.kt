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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
    var isLocationPromptInFlight by remember {
        mutableStateOf(hasCameraPermission && !hasFineLocationPermission)
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasFineLocationPermission = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        isLocationPromptInFlight = false
        viewModel.arController.onLocationPermissionChanged()
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && !hasFineLocationPermission && !locationPromptAttempted) {
            isLocationPromptInFlight = true
        }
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
            val stream = try {
                context.contentResolver.openOutputStream(uri)
            } catch (_: Exception) {
                null
            }
            viewModel.exportPendingScanZip(stream)
        } else {
            viewModel.pendingZipScan = null
        }
    }

    // Request camera permission automatically on first launch
    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            try {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            } catch (_: Exception) {
            }
        }
    }

    // Request precise location permission once after camera permission is granted.
    // ARCore/Shared Camera startup is deferred until this dialog closes to avoid ON_PAUSE races.
    LaunchedEffect(hasCameraPermission) {
        if (hasCameraPermission && !hasFineLocationPermission && !locationPromptAttempted) {
            locationPromptAttempted = true
            isLocationPromptInFlight = true
            try {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                )
            } catch (_: Exception) {
                isLocationPromptInFlight = false
            }
        } else if (hasFineLocationPermission || locationPromptAttempted) {
            isLocationPromptInFlight = false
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
        try {
            folderPickerLauncher.launch(initialUri)
        } catch (_: Exception) {
        }
    }

    // Pick up a camera permission granted from the system Settings page while we were away.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !hasCameraPermission) {
                val grantedNow = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
                if (grantedNow) {
                    if (!hasFineLocationPermission && !locationPromptAttempted) {
                        isLocationPromptInFlight = true
                    }
                    hasCameraPermission = true
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // The capture screen stays alive underneath the full-screen map. Removing it paused
        // the AR session (camera off, tracking reset) every time the map was opened, even in
        // the middle of a recording, and froze the map it was supposed to show live.
        if (activeScreen == AppScreen.CAPTURE || activeScreen == AppScreen.FULL_MAP) {
            CaptureHudScreen(
                arController = viewModel.arController,
                hudState = hudState,
                hasCameraPermission = hasCameraPermission,
                deferArSessionStart = isLocationPromptInFlight,
                isVerifying = isVerifying,
                onRequestCameraPermission = {
                    try {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    } catch (_: Exception) {
                    }
                },
                onOpenAppSettings = {
                    try {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        )
                        context.startActivity(intent)
                    } catch (_: Exception) {
                    }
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

        when (activeScreen) {
            AppScreen.CAPTURE -> Unit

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
                        try {
                            createZipLauncher.launch("${scan.name}.zip")
                        } catch (_: Exception) {
                            viewModel.pendingZipScan = null
                        }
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
