package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ar.ArCaptureController
import com.example.capture.ScanVerificationResult
import com.example.capture.ScanVerifier
import com.example.data.ScanSettings
import com.example.data.ScanStorageManager
import com.example.data.ScanSummary
import com.example.data.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream

enum class AppScreen {
    CAPTURE,
    FULL_MAP,
    SCANS,
    SETTINGS,
}

class ScanCaptureViewModel(application: Application) : AndroidViewModel(application) {

    val storageManager = ScanStorageManager(application)
    private val settingsRepo = SettingsRepository(application)

    val settings: StateFlow<ScanSettings> = settingsRepo.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ScanSettings(),
    )

    val arController = ArCaptureController(
        context = application,
        storageManager = storageManager,
        scope = viewModelScope,
        onCameraResolutionDetected = { res ->
            viewModelScope.launch { settingsRepo.updateCameraResolution(res) }
        },
        onScanSaved = { refreshScans() },
    )

    val hudState = arController.hudState

    private val _activeScreen = MutableStateFlow(AppScreen.CAPTURE)
    val activeScreen: StateFlow<AppScreen> = _activeScreen.asStateFlow()

    private val _scans = MutableStateFlow<List<ScanSummary>>(emptyList())
    val scans: StateFlow<List<ScanSummary>> = _scans.asStateFlow()

    private val _isLoadingScans = MutableStateFlow(false)
    val isLoadingScans: StateFlow<Boolean> = _isLoadingScans.asStateFlow()

    private val _verificationResult = MutableStateFlow<ScanVerificationResult?>(null)
    val verificationResult: StateFlow<ScanVerificationResult?> = _verificationResult.asStateFlow()

    private val _isVerifying = MutableStateFlow(false)
    val isVerifying: StateFlow<Boolean> = _isVerifying.asStateFlow()

    private val _uiMessage = MutableStateFlow<String?>(null)
    val uiMessage: StateFlow<String?> = _uiMessage.asStateFlow()

    private val _isExportingZip = MutableStateFlow(false)
    val isExportingZip: StateFlow<Boolean> = _isExportingZip.asStateFlow()

    var pendingZipScan: ScanSummary? = null

    init {
        viewModelScope.launch {
            settings.collect { latest ->
                arController.currentSettings = latest
            }
        }
        arController.checkAvailability()
        refreshScans()
    }

    fun navigateTo(screen: AppScreen) {
        _activeScreen.value = screen
        if (screen == AppScreen.SCANS) {
            refreshScans()
        }
    }

    fun navigateBack() {
        _activeScreen.value = AppScreen.CAPTURE
    }

    fun clearUiMessage() {
        _uiMessage.value = null
    }

    fun refreshScans() {
        viewModelScope.launch {
            _isLoadingScans.value = true
            _scans.value = storageManager.listScans(settings.value.saveFolderUri)
            _isLoadingScans.value = false
        }
    }

    fun checkLastScan() {
        viewModelScope.launch {
            _isVerifying.value = true
            val lastDir = storageManager.getMostRecentScanDir(settings.value.saveFolderUri)
            if (lastDir == null) {
                _verificationResult.value = ScanVerificationResult(
                    scanName = "None",
                    passed = false,
                    summary = "FAIL: No saved scans were found in ${settings.value.saveFolderLabel}.",
                    totalPhotosVerified = 0,
                    totalDepthVerified = 0,
                    totalPoseJumps = 0,
                    longestGapSeconds = 0.0,
                    totalPoints = 0,
                    allPlyPathsValid = false,
                    exposureSummary = "Not logged",
                    segmentReports = emptyList(),
                )
            } else {
                _verificationResult.value = ScanVerifier.verifyScan(lastDir)
            }
            _isVerifying.value = false
        }
    }

    fun checkSpecificScan(scanName: String) {
        viewModelScope.launch {
            _isVerifying.value = true
            val dir = withContext(Dispatchers.IO) {
                storageManager.findScanDir(settings.value.saveFolderUri, scanName)
            }
            if (dir == null) {
                _verificationResult.value = ScanVerificationResult(
                    scanName = scanName,
                    passed = false,
                    summary = "FAIL: Could not open scan folder '$scanName'.",
                    totalPhotosVerified = 0,
                    totalDepthVerified = 0,
                    totalPoseJumps = 0,
                    longestGapSeconds = 0.0,
                    totalPoints = 0,
                    allPlyPathsValid = false,
                    exposureSummary = "Not logged",
                    segmentReports = emptyList(),
                )
            } else {
                _verificationResult.value = ScanVerifier.verifyScan(dir)
            }
            _isVerifying.value = false
        }
    }

    fun dismissVerificationResult() {
        _verificationResult.value = null
    }

    fun renameScan(scan: ScanSummary, newName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = storageManager.findScanDir(settings.value.saveFolderUri, scan.name)
            val ok = dir?.renameTo(newName) == true
            _uiMessage.value = if (ok) "Renamed scan to $newName" else "Could not rename scan"
            refreshScans()
        }
    }

    fun deleteScan(scan: ScanSummary) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = storageManager.findScanDir(settings.value.saveFolderUri, scan.name)
            val ok = dir?.deleteRecursively() == true
            _uiMessage.value = if (ok) "Deleted ${scan.name}" else "Failed to delete ${scan.name}"
            refreshScans()
        }
    }

    fun exportPendingScanZip(outputStream: OutputStream?) {
        val scan = pendingZipScan
        pendingZipScan = null
        if (scan == null || outputStream == null) return
        viewModelScope.launch {
            _isExportingZip.value = true
            val ok = withContext(Dispatchers.IO) {
                val dir = storageManager.findScanDir(settings.value.saveFolderUri, scan.name)
                if (dir != null) {
                    storageManager.exportScanToZip(dir, outputStream)
                } else {
                    false
                }
            }
            _isExportingZip.value = false
            _uiMessage.value = if (ok) "Exported ${scan.name}.zip" else "ZIP export failed"
        }
    }

    fun setSaveFolderFromSaf(uri: Uri) {
        val label = formatSafTreeLabel(uri)
        viewModelScope.launch {
            settingsRepo.updateSaveFolder(uri.toString(), label)
            refreshScans()
            _uiMessage.value = "Save folder set to $label"
        }
    }

    fun resetSaveFolderToDefault() {
        viewModelScope.launch {
            settingsRepo.updateSaveFolder(null, "Documents/ScanCapture")
            refreshScans()
            _uiMessage.value = "Using default Documents/ScanCapture folder"
        }
    }

    fun updateGreenThresholds(minPhotos: Int, minDirections: Int, maxDistanceMeters: Float) {
        viewModelScope.launch {
            settingsRepo.updateGreenThresholds(minPhotos, minDirections, maxDistanceMeters)
        }
    }

    fun updateCaptureThresholds(moveMeters: Float, turnDegrees: Float, minSharpness: Double) {
        viewModelScope.launch {
            settingsRepo.updateCaptureThresholds(moveMeters, turnDegrees, minSharpness)
        }
    }

    fun updateDepthSettings(minConfidence: Int, maxDepthMeters: Float) {
        viewModelScope.launch {
            settingsRepo.updateDepthSettings(minConfidence, maxDepthMeters)
        }
    }

    fun updateOverlayMaxDistance(maxDistanceMeters: Float) {
        viewModelScope.launch {
            settingsRepo.updateOverlayMaxDistance(maxDistanceMeters)
        }
    }

    fun updateLockExposureSharedCamera(enabled: Boolean) {
        arController.onSharedCameraSettingChanged(enabled)
        viewModelScope.launch {
            settingsRepo.updateLockExposureSharedCamera(enabled)
        }
    }

    private fun formatSafTreeLabel(uri: Uri): String {
        val decoded = Uri.decode(uri.lastPathSegment ?: uri.toString())
        val afterColon = decoded.substringAfter(':', decoded)
        return afterColon.ifBlank { "Selected Folder" }
    }

    override fun onCleared() {
        super.onCleared()
        arController.destroy()
    }
}
