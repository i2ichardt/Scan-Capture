package com.example.ar

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.example.capture.CaptureWriterPipeline
import com.example.capture.GpsUiStatus
import com.example.capture.ImageProcessing
import com.example.capture.LocationHeadingLogger
import com.example.capture.SystemHealthMonitor
import com.example.capture.WriterCommand
import com.example.data.DirHandle
import com.example.data.PoseData
import com.example.data.PoseHistoryBuffer
import com.example.data.ScanSettings
import com.example.data.ScanStorageManager
import com.example.data.SegmentDirs
import com.example.export.CameraIntrinsicsData
import com.example.export.CapturedFrameRecord
import com.example.export.ClockPair
import com.example.export.DepthFrameRecord
import com.example.export.NerfstudioFormatters
import com.example.export.RemeterEventRecord
import com.example.mapping.AnchorDriftManager
import com.example.mapping.MapPin
import com.example.mapping.SparseVoxelMap
import com.example.mapping.TopDownMapSnapshot
import com.example.mapping.TrackingJumpDetector
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.MetadataNotFoundException
import com.google.ar.core.exceptions.NotYetAvailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class RecordingState {
    IDLE,
    RECORDING,
    PAUSED,
    FINALIZING,
}

enum class ArCoreSupportStatus {
    CHECKING,
    SUPPORTED,
    NEEDS_INSTALL,
    UNSUPPORTED,
    ERROR,
}

enum class OverlayMode(val label: String) {
    VISIBLE_ONLY("Visible only"),
    NEEDS_WORK("Needs work"),
    OFF("Off"),
    ;

    fun next(): OverlayMode = when (this) {
        VISIBLE_ONLY -> NEEDS_WORK
        NEEDS_WORK -> OFF
        OFF -> VISIBLE_ONLY
    }
}

data class CaptureHudState(
    val arSupportStatus: ArCoreSupportStatus = ArCoreSupportStatus.CHECKING,
    val arErrorMessage: String? = null,
    val recordingState: RecordingState = RecordingState.IDLE,
    val isDepthSupported: Boolean? = null,
    val depthModeLabel: String = "Checking depth…",
    val cameraResolutionLabel: String = "",
    val trackingState: String = "INITIALIZING",
    val isTrackingGood: Boolean = false,
    val activeScanName: String? = null,
    val segmentIndex: Int = 1,
    val photoCount: Int = 0,
    val depthCount: Int = 0,
    val skippedBlurCount: Int = 0,
    val elapsedMs: Long = 0L,
    val freeStorageBytes: Long = 0L,
    val overlayMode: OverlayMode = OverlayMode.VISIBLE_ONLY,
    val activeWarnings: List<String> = emptyList(),
    val photoGapReason: String? = null,
    val exposureLockState: ExposureLockState = ExposureLockState.OFF_STANDARD_ARCORE,
    val cameraModeLabel: String = "Shared Camera",
    val cameraFallbackNotice: String? = null,
    val remeterCount: Int = 0,
    val showNewSegmentPrompt: Boolean = false,
    val statusToast: String? = null,
    val finalizingProgress: Float? = null,
    val finalizingLabel: String? = null,
    val gpsStatus: GpsUiStatus = GpsUiStatus(),
    val mapSnapshot: TopDownMapSnapshot = TopDownMapSnapshot(
        cells = emptyList(),
        pathPoints = emptyList(),
        cameraX = 0f,
        cameraZ = 0f,
        cameraForwardX = 0f,
        cameraForwardZ = -1f,
        pins = emptyList(),
        redCount = 0,
        yellowCount = 0,
        greenCount = 0,
    ),
) {
    val depthCoveragePercent: Int?
        get() = if (photoCount > 0) {
            ((depthCount * 100.0) / photoCount).toInt().coerceIn(0, 100)
        } else {
            null
        }
}

/**
 * Core ARCore session manager and live capture engine.
 * - Selects the back camera config with largest CPU image size and fixed focus.
 * - Enables Raw Depth (Config.DepthMode.AUTOMATIC) if supported; falls back cleanly to feature points.
 * - Triggers auto-capture every 20 cm or 8 degrees after sharpness check.
 * - Integrates only NEW raw depth frames into the 10 cm sparse voxel map.
 * - Attaches photos to nearby ARCore anchors and writes drift-corrected final poses on Stop.
 * - Splits into a new numbered segment if tracking is lost and cannot recover cleanly.
 */
class ArCaptureController(
    private val context: Context,
    private val storageManager: ScanStorageManager,
    private val scope: CoroutineScope,
    private val onCameraResolutionDetected: (String) -> Unit,
    private val onScanSaved: () -> Unit,
) {
    val voxelMap = SparseVoxelMap(voxelSizeMeters = 0.10f)
    private val anchorManager = AnchorDriftManager()
    private val jumpDetector = TrackingJumpDetector()
    private val poseHistory = PoseHistoryBuffer(maxEntries = 90)
    private val healthMonitor = SystemHealthMonitor(context, storageManager)
    private val locationLogger = LocationHeadingLogger(context)

    private val _hudState = MutableStateFlow(
        CaptureHudState(gpsStatus = locationLogger.status.value)
    )
    val hudState: StateFlow<CaptureHudState> = _hudState.asStateFlow()

    @Volatile
    var currentSettings: ScanSettings = ScanSettings()

    private val sessionLock = Any()
    @Volatile
    private var session: Session? = null
    private var lastActivityRef: WeakReference<Activity>? = null
    private var userRequestedInstall = true
    @Volatile
    private var isLifecycleResumed = false
    @Volatile
    private var isSessionResumed = false
    @Volatile
    private var isUsingSharedCamera = false
    @Volatile
    private var sharedCameraDisabledForRun = false
    private val sharedCameraFallbackRequested = AtomicBoolean(false)
    @Volatile
    private var sharedCameraStartedMs = 0L
    @Volatile
    private var sharedCameraFrameCount = 0
    @Volatile
    private var sharedCameraSawTracking = false
    @Volatile
    private var sharedCameraSawDepth = false
    private var sharedCameraTranslatedMeters = 0f
    private var sharedCameraMovingSinceMs = 0L
    private var isDepthSupported = false
    private var selectedCpuWidth = 0
    private var selectedCpuHeight = 0

    // Active scan / segment state (guarded by stateLock)
    private val stateLock = Any()
    private var activeScanDir: DirHandle? = null
    private var activeSegmentDirs: SegmentDirs? = null
    private var activeSegmentIndex = 1
    private var activeSegmentCreatedUtc = ""
    private val segmentFrames = mutableListOf<CapturedFrameRecord>()
    private val segmentDepthRecords = mutableListOf<DepthFrameRecord>()
    private val segmentRemeterEvents = mutableListOf<RemeterEventRecord>()
    private var segmentStartClocks: ClockPair? = null
    private var lastSegmentArcoreTsNs = -1L
    private var lastSegmentElapsedRealtimeNs = -1L
    private var lastSegmentWallEpochMs = 0L
    private var lastIntrinsics = CameraIntrinsicsData(1920, 1080, 1400f, 1400f, 960f, 540f)
    private var totalPhotosAcrossScan = 0
    private var totalDepthAcrossScan = 0
    private var skippedBlurs = 0

    // Timing & motion tracking
    private var recordingStartWallMs = 0L
    private var accumulatedElapsedMs = 0L
    private var lastCapturedPose: PoseData? = null
    private var lastFramePose: PoseData? = null
    private var lastFrameTimestampNs = 0L
    private var lastRawDepthTimestampNs = -1L
    private var lastPointCloudTimestampNs = -1L

    // Tracking loss & segment split state
    private var trackingLostSinceMs = 0L
    private var needsSegmentSplitOnNextGoodTracking = false
    private var isPoseJumpActive = false
    private var jumpJustRecoveredFlagForNextFrame = false

    // 0.5 s depth-wait window state (never reuses an already-saved depth timestamp)
    private var photoDueSinceMs = 0L
    private var lastCandidateSampleMs = 0L
    private var lastSavedDepthTimestampNs = -1L
    private val pendingSharpFrames = ArrayDeque<PendingSharpFrame>()

    // 2 s photo-gap diagnostics (blurry, tracking, depth, storage queue)
    private var lastSavedPhotoWallMs = 0L
    private var lastMovingWallMs = 0L
    private var lastBlurRejectWallMs = 0L
    private var lastQueueFullWallMs = 0L
    private var lastDepthWaitWallMs = 0L

    // Exposure / luminance monitoring
    private var lastOverexposedTimeMs = 0L
    private var lastExposureProbeMs = 0L

    // Pixel 8 Pro motion parallax hint ("Move sideways, not just turning in place")
    private var lastVoxelGrowthMs = SystemClock.elapsedRealtime()
    private var lastKnownVoxelCount = 0
    private var cumulativeRotationWithoutTranslationDeg = 0f
    private var cumulativeTranslationMeters = 0f
    private var consecutiveBlurSkips = 0
    private var lastTooDarkTimeMs = 0L
    private var lastSlowDownTimeMs = 0L

    // Path & pins for the current segment
    private val pathPoints = mutableListOf<Pair<Float, Float>>()
    private val pins = mutableListOf<MapPin>()
    private val nextPinId = AtomicLong(1L)
    private var lastKnownCameraPose = PoseData.IDENTITY

    // Throttled UI/map refresh timestamps
    private var lastHudRefreshMs = 0L
    private var lastMapRefreshMs = 0L
    private var lastHealthPollMs = 0L
    private var latestHealth = healthMonitor.sample()

    private val isFinalizing = AtomicBoolean(false)

    // Top-down map cell cache (guarded by mapRefreshLock)
    private val mapRefreshLock = Any()
    private var lastMapSnapshot: TopDownMapSnapshot? = null
    private var mapCellsVersion = -1L
    private var mapCellsBuiltMs = 0L
    private var mapCellsGreenPhotos = -1
    private var mapCellsGreenDirs = -1
    private var mapCellsGreenDist = -1f

    private val sharedCameraManager: SharedCameraManager = SharedCameraManager(
        context = context,
        onCameraStreaming = {
            scope.launch(Dispatchers.Main) {
                val resumedOk = synchronized(sessionLock) {
                    val activeSession = session
                    if (!isLifecycleResumed ||
                        !isUsingSharedCamera ||
                        activeSession == null ||
                        !sharedCameraManager.isStreaming
                    ) {
                        return@launch
                    }
                    try {
                        activeSession.resume()
                        isSessionResumed = true
                        sharedCameraStartedMs = SystemClock.elapsedRealtime()
                        sharedCameraFrameCount = 0
                        sharedCameraSawTracking = false
                        sharedCameraSawDepth = false
                        sharedCameraTranslatedMeters = 0f
                        sharedCameraMovingSinceMs = 0L
                        true
                    } catch (t: Throwable) {
                        requestFallbackToStandardArCore("Shared Camera resume failed: ${t.message}")
                        false
                    }
                }
                if (resumedOk) {
                    if (_hudState.value.recordingState == RecordingState.RECORDING) {
                        sharedCameraManager.settleThenLockExposure()
                    }
                    startSharedCameraWatchdog()
                }
            }
        },
        onLockStateChanged = { state ->
            _hudState.update { it.copy(exposureLockState = state) }
        },
        onFallbackRequired = { reason ->
            requestFallbackToStandardArCore(reason)
        },
    )

    private val writerPipeline = CaptureWriterPipeline(
        onPhotoWritten = { /* Disk write succeeded */ },
        onWriteError = { err ->
            _hudState.update { it.copy(statusToast = "Write error: $err") }
        },
    )

    /**
     * Runs [block] with the active, resumed ARCore session while holding the session lock.
     * The GL thread renders and captures inside this call, so the main thread can never pause,
     * close or swap the session (lifecycle pause, Shared Camera fallback) in the middle of a
     * frame. [block] is skipped when no session is ready.
     */
    fun withActiveSession(block: (Session) -> Unit) {
        synchronized(sessionLock) {
            if (!isSessionResumed) return
            if (isUsingSharedCamera && !sharedCameraManager.isStreaming) return
            val active = session ?: return
            block(active)
        }
    }

    fun getCurrentPins(): List<MapPin> = synchronized(stateLock) { pins.toList() }

    fun checkAvailability(): ArCoreSupportStatus {
        return try {
            val availability = ArCoreApk.getInstance().checkAvailability(context)
            val status = when {
                availability.isTransient -> ArCoreSupportStatus.CHECKING
                availability.isSupported -> ArCoreSupportStatus.SUPPORTED
                else -> ArCoreSupportStatus.UNSUPPORTED
            }
            _hudState.update {
                it.copy(
                    arSupportStatus = status,
                    freeStorageBytes = storageManager.getAvailableStorageBytes(),
                )
            }
            status
        } catch (t: Throwable) {
            _hudState.update {
                it.copy(
                    arSupportStatus = ArCoreSupportStatus.UNSUPPORTED,
                    arErrorMessage = t.message,
                )
            }
            ArCoreSupportStatus.UNSUPPORTED
        }
    }

    fun resumeArSession(activity: Activity): Boolean {
        lastActivityRef = WeakReference(activity)
        val availability = checkAvailability()
        if (availability == ArCoreSupportStatus.UNSUPPORTED) return false

        try {
            when (ArCoreApk.getInstance().requestInstall(activity, userRequestedInstall)) {
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                    userRequestedInstall = false
                    _hudState.update { it.copy(arSupportStatus = ArCoreSupportStatus.NEEDS_INSTALL) }
                    return false
                }
                ArCoreApk.InstallStatus.INSTALLED -> Unit
            }

            isLifecycleResumed = true

            val wantShared = currentSettings.lockExposureSharedCamera && !sharedCameraDisabledForRun
            synchronized(sessionLock) {
                if (session != null && isUsingSharedCamera != wantShared &&
                    _hudState.value.recordingState == RecordingState.IDLE
                ) {
                    closeCurrentSessionOnlyLocked(keepLifecycleResumed = true)
                }

                if (session == null) {
                    if (wantShared) {
                        try {
                            val sharedSession = Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
                            val sharedDepthOk = sharedSession.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                            if (!sharedDepthOk) {
                                // Never hold two live ARCore Session instances simultaneously.
                                try { sharedSession.close() } catch (_: Throwable) {}
                                val stdCandidate = Session(activity)
                                val stdDepthOk = stdCandidate.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                                if (stdDepthOk) {
                                    sharedCameraDisabledForRun = true
                                    configureAndAttachStandardSessionLocked(
                                        stdSession = stdCandidate,
                                        fallbackReason = "Shared Camera does not support Raw Depth here",
                                    )
                                } else {
                                    try { stdCandidate.close() } catch (_: Throwable) {}
                                    val reopenedShared = Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
                                    configureAndAttachSharedSessionLocked(reopenedShared)
                                }
                            } else {
                                configureAndAttachSharedSessionLocked(sharedSession)
                            }
                        } catch (t: Throwable) {
                            sharedCameraDisabledForRun = true
                            createAndConfigureStandardSessionLocked(
                                activity = activity,
                                fallbackReason = t.message ?: "Shared Camera unsupported",
                            )
                        }
                    } else {
                        createAndConfigureStandardSessionLocked(activity = activity, fallbackReason = null)
                    }
                }

                val activeSession = session ?: return false
                if (isUsingSharedCamera) {
                    if (!isSessionResumed || !sharedCameraManager.isStreaming) {
                        sharedCameraManager.open(activeSession)
                    }
                } else {
                    if (!isSessionResumed) {
                        activeSession.resume()
                        isSessionResumed = true
                    }
                }
            }
            _hudState.update {
                it.copy(
                    arSupportStatus = ArCoreSupportStatus.SUPPORTED,
                    arErrorMessage = null,
                )
            }
            return true
        } catch (t: Throwable) {
            isSessionResumed = false
            _hudState.update {
                it.copy(
                    arSupportStatus = ArCoreSupportStatus.ERROR,
                    arErrorMessage = t.message ?: "Unable to start ARCore session",
                )
            }
            return false
        }
    }

    private fun configureAndAttachSharedSessionLocked(sharedSession: Session) {
        configureSession(sharedSession)
        session = sharedSession
        isUsingSharedCamera = true
        sharedCameraFallbackRequested.set(false)
        _hudState.update {
            it.copy(
                cameraModeLabel = "Shared Camera (AE/AWB Lock)",
                exposureLockState = ExposureLockState.SETTLING,
                cameraFallbackNotice = null,
            )
        }
    }

    private fun createAndConfigureStandardSessionLocked(activity: Activity, fallbackReason: String?) {
        val stdSession = Session(activity)
        configureAndAttachStandardSessionLocked(stdSession, fallbackReason)
    }

    private fun configureAndAttachStandardSessionLocked(stdSession: Session, fallbackReason: String?) {
        configureSession(stdSession)
        session = stdSession
        isUsingSharedCamera = false
        val notice = if (fallbackReason != null) {
            "Standard ARCore mode ($fallbackReason) — logging shutter & ISO per photo"
        } else {
            null
        }
        _hudState.update {
            it.copy(
                cameraModeLabel = "Standard ARCore (logging AE/ISO)",
                exposureLockState = ExposureLockState.OFF_STANDARD_ARCORE,
                cameraFallbackNotice = notice,
                statusToast = notice ?: it.statusToast,
            )
        }
    }

    private fun startSharedCameraWatchdog() {
        // Tie this watchdog to the camera start it was created for. Without this, a watchdog
        // left over from before a quick pause/resume could fire just after the restart (when
        // the frame counter was reset to 0) and wrongly drop Shared Camera mode.
        val startedMsForThisWatchdog = sharedCameraStartedMs
        scope.launch(Dispatchers.Default) {
            delay(SHARED_CAMERA_START_WATCHDOG_MS)
            if (isUsingSharedCamera &&
                isSessionResumed &&
                sharedCameraStartedMs == startedMsForThisWatchdog &&
                sharedCameraFrameCount == 0
            ) {
                requestFallbackToStandardArCore("no camera frames received in Shared Camera mode")
            }
        }
    }

    private fun requestFallbackToStandardArCore(reason: String) {
        if (!sharedCameraFallbackRequested.compareAndSet(false, true)) return
        sharedCameraDisabledForRun = true
        scope.launch(Dispatchers.Main) {
            synchronized(sessionLock) {
                val shouldResume = isLifecycleResumed
                closeCurrentSessionOnlyLocked(keepLifecycleResumed = shouldResume)
                val activity = lastActivityRef?.get()
                if (shouldResume && activity != null && !activity.isFinishing && !activity.isDestroyed) {
                    try {
                        createAndConfigureStandardSessionLocked(activity = activity, fallbackReason = reason)
                        session?.resume()
                        isSessionResumed = true
                    } catch (t: Throwable) {
                        isSessionResumed = false
                        _hudState.update {
                            it.copy(
                                arSupportStatus = ArCoreSupportStatus.ERROR,
                                arErrorMessage = t.message ?: "Unable to restart standard ARCore session",
                            )
                        }
                    }
                }
            }
        }
    }

    private fun closeCurrentSessionOnly(keepLifecycleResumed: Boolean = false) {
        synchronized(sessionLock) {
            closeCurrentSessionOnlyLocked(keepLifecycleResumed = keepLifecycleResumed)
        }
    }

    private fun closeCurrentSessionOnlyLocked(keepLifecycleResumed: Boolean) {
        if (!keepLifecycleResumed) {
            isLifecycleResumed = false
        }
        isSessionResumed = false
        // Pause ARCore session before tearing down Camera2 so callbacks cannot race resume()/pause().
        try {
            session?.pause()
        } catch (_: Throwable) {
        }
        sharedCameraManager.close()
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        poseHistory.clear()
        lastFramePose = null
        lastFrameTimestampNs = 0L
        val hadSession = session != null
        session = null
        isUsingSharedCamera = false
        if (hadSession) {
            onArWorldCoordinatesLost()
        }
    }

    /**
     * A closed ARCore session takes its world coordinate system and its anchors with it; the
     * next session starts from a new origin. Anything positioned in the old coordinates must
     * not be mixed with the new ones:
     * - during a scan, the next tracked frame starts a new numbered segment;
     * - when idle, the live coverage map, path and pins are simply cleared.
     */
    private fun onArWorldCoordinatesLost() {
        anchorManager.detachAll()
        jumpDetector.reset()
        synchronized(stateLock) {
            if (activeScanDir != null) {
                needsSegmentSplitOnNextGoodTracking = true
                clearPendingCaptureWindow()
            } else {
                voxelMap.clear()
                pathPoints.clear()
                pins.clear()
            }
        }
    }

    /**
     * Drops everything positioned in the current ARCore coordinates without starting a new
     * segment folder. Used when the coordinates changed but the current segment has no photos
     * yet, so there is nothing to split off.
     */
    private fun resetLiveMapForNewCoordinates() {
        synchronized(stateLock) {
            anchorManager.detachAll()
            jumpDetector.reset()
            poseHistory.clear()
            voxelMap.clear()
            pathPoints.clear()
            pins.clear()
            lastCapturedPose = null
            isPoseJumpActive = false
            jumpJustRecoveredFlagForNextFrame = false
            clearPendingCaptureWindow()
            lastKnownVoxelCount = 0
            lastVoxelGrowthMs = SystemClock.elapsedRealtime()
        }
        refreshTopDownMap(force = true)
    }

    private fun configureSession(arSession: Session) {
        // Choose the BACK camera config with the LARGEST CPU image size
        val filter = CameraConfigFilter(arSession)
            .setFacingDirection(CameraConfig.FacingDirection.BACK)
        val configs = arSession.getSupportedCameraConfigs(filter)
        val bestConfig = configs.maxWithOrNull(
            compareBy<CameraConfig> { it.imageSize.width.toLong() * it.imageSize.height.toLong() }
                .thenBy { it.fpsRange.upper }
        )
        if (bestConfig != null) {
            arSession.cameraConfig = bestConfig
            selectedCpuWidth = bestConfig.imageSize.width
            selectedCpuHeight = bestConfig.imageSize.height
            val resLabel = "${selectedCpuWidth} × ${selectedCpuHeight}"
            onCameraResolutionDetected(resLabel)
            _hudState.update { it.copy(cameraResolutionLabel = resLabel) }
        }

        val config = arSession.config
        // Fixed focus as requested for stable photogrammetry intrinsics
        config.focusMode = Config.FocusMode.FIXED
        config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        config.planeFindingMode = Config.PlaneFindingMode.DISABLED
        config.lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY

        // Enable AUTOMATIC depth mode if supported; otherwise fall back to ARCore feature points
        isDepthSupported = arSession.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
        config.depthMode = if (isDepthSupported) {
            Config.DepthMode.AUTOMATIC
        } else {
            Config.DepthMode.DISABLED
        }
        arSession.configure(config)

        _hudState.update {
            it.copy(
                isDepthSupported = isDepthSupported,
                depthModeLabel = if (isDepthSupported) {
                    "Raw Depth Active"
                } else {
                    "Depth Unsupported — Using Feature Points"
                },
            )
        }
    }

    fun pauseArSession() {
        synchronized(sessionLock) {
            isLifecycleResumed = false
            isSessionResumed = false
            // Pause ARCore first so Shared Camera callbacks cannot invoke resume() during teardown.
            try {
                session?.pause()
            } catch (_: Throwable) {
            }
            if (isUsingSharedCamera) {
                sharedCameraManager.close()
            }
            poseHistory.clear()
            lastFramePose = null
            lastFrameTimestampNs = 0L
        }
    }

    fun destroy() {
        closeCurrentSessionOnly()
        locationLogger.destroy()
        anchorManager.detachAll()
        writerPipeline.close()
    }

    fun onLocationPermissionChanged() {
        locationLogger.refreshPermissionAndProviderStatus()
        _hudState.update { it.copy(gpsStatus = locationLogger.status.value) }
    }

    /**
     * Re-meters exposure and white balance for ~2 s in Shared Camera mode, then locks both again.
     * Every re-meter use is logged in metadata.json.
     */
    fun remeterExposure(reason: String = "manual_button") {
        if (!isUsingSharedCamera) {
            _hudState.update {
                it.copy(
                    statusToast = "Standard ARCore auto-exposure is active (shutter & ISO logged per photo)"
                )
            }
            return
        }
        val frameNum = synchronized(stateLock) {
            val ev = RemeterEventRecord(
                timestampUtc = CaptureWriterPipeline.nowIsoUtc(),
                frameNumber = segmentFrames.size,
                reason = reason,
            )
            segmentRemeterEvents.add(ev)
            segmentRemeterEvents.size
        }
        sharedCameraManager.settleThenLockExposure(SharedCameraManager.SETTLE_DURATION_MS)
        _hudState.update {
            it.copy(
                remeterCount = frameNum,
                exposureLockState = ExposureLockState.SETTLING,
                statusToast = "Re-metering exposure & white balance (2s)…",
            )
        }
    }

    fun onSharedCameraSettingChanged(enabled: Boolean) {
        if (enabled) {
            sharedCameraDisabledForRun = false
            sharedCameraFallbackRequested.set(false)
        }
    }

    fun cycleOverlayMode() {
        _hudState.update { it.copy(overlayMode = it.overlayMode.next()) }
    }

    fun showStatusToast(message: String) {
        _hudState.update { it.copy(statusToast = message) }
    }

    fun clearStatusToast() {
        _hudState.update { it.copy(statusToast = null) }
    }

    fun dropPinAtCurrentPosition() {
        val pose = lastKnownCameraPose
        val (fx, fy, fz) = pose.forwardVector()
        // Place pin 1.2m in front of camera so it sits clearly in front of the user
        val px = pose.tx + fx * 1.2f
        val py = pose.ty + fy * 1.2f
        val pz = pose.tz + fz * 1.2f
        addPin(px, py, pz)
    }

    fun dropPinAtWorldXZ(xMeters: Float, zMeters: Float) {
        addPin(xMeters, lastKnownCameraPose.ty, zMeters)
    }

    private fun addPin(x: Float, y: Float, z: Float) {
        val id = nextPinId.getAndIncrement()
        synchronized(stateLock) {
            pins.add(MapPin(id = id, xMeters = x, yMeters = y, zMeters = z, label = "Pin $id"))
        }
        refreshTopDownMap(force = true)
        _hudState.update { it.copy(statusToast = "Dropped 'Come back here' Pin #$id") }
    }

    fun removePin(pinId: Long) {
        synchronized(stateLock) {
            pins.removeAll { it.id == pinId }
        }
        refreshTopDownMap(force = true)
    }

    fun startNewScan() {
        if (_hudState.value.recordingState != RecordingState.IDLE) return
        val health = healthMonitor.sample()
        if (health.isCriticalStorage) {
            _hudState.update { it.copy(statusToast = "Storage critically low (< 150 MB). Free up space first.") }
            return
        }

        val scanDir = storageManager.createNewScanFolder(currentSettings.saveFolderUri)
        if (scanDir == null) {
            _hudState.update { it.copy(statusToast = "Could not create scan folder. Check save folder in Settings.") }
            return
        }
        val segDirs = storageManager.createSegmentFolder(scanDir, 1)
        if (segDirs == null) {
            _hudState.update { it.copy(statusToast = "Could not create segment_001 folder.") }
            return
        }

        synchronized(stateLock) {
            anchorManager.detachAll()
            jumpDetector.reset()
            poseHistory.clear()
            voxelMap.clear()
            pathPoints.clear()
            pins.clear()
            segmentFrames.clear()
            segmentDepthRecords.clear()
            segmentRemeterEvents.clear()
            segmentStartClocks = null
            lastSegmentArcoreTsNs = -1L
            lastSegmentElapsedRealtimeNs = -1L
            lastSegmentWallEpochMs = 0L

            activeScanDir = scanDir
            activeSegmentDirs = segDirs
            activeSegmentIndex = 1
            activeSegmentCreatedUtc = CaptureWriterPipeline.nowIsoUtc()
            totalPhotosAcrossScan = 0
            totalDepthAcrossScan = 0
            skippedBlurs = 0
            lastCapturedPose = null
            lastRawDepthTimestampNs = -1L
            lastSavedDepthTimestampNs = -1L
            lastPointCloudTimestampNs = -1L
            trackingLostSinceMs = 0L
            needsSegmentSplitOnNextGoodTracking = false
            isPoseJumpActive = false
            jumpJustRecoveredFlagForNextFrame = false
            clearPendingCaptureWindow()
            lastVoxelGrowthMs = SystemClock.elapsedRealtime()
            lastKnownVoxelCount = 0
            cumulativeRotationWithoutTranslationDeg = 0f
            cumulativeTranslationMeters = 0f
            accumulatedElapsedMs = 0L
            val nowStart = SystemClock.elapsedRealtime()
            recordingStartWallMs = nowStart
            lastSavedPhotoWallMs = nowStart
            lastMovingWallMs = 0L
            lastBlurRejectWallMs = 0L
            lastQueueFullWallMs = 0L
            lastDepthWaitWallMs = 0L
            lastOverexposedTimeMs = 0L
        }

        locationLogger.startSegment(segDirs)

        if (isUsingSharedCamera) {
            sharedCameraManager.settleThenLockExposure(SharedCameraManager.SETTLE_DURATION_MS)
        }

        _hudState.update {
            it.copy(
                recordingState = RecordingState.RECORDING,
                activeScanName = scanDir.name,
                segmentIndex = 1,
                photoCount = 0,
                depthCount = 0,
                skippedBlurCount = 0,
                remeterCount = 0,
                elapsedMs = 0L,
                showNewSegmentPrompt = false,
                statusToast = if (isUsingSharedCamera) {
                    "Recording ${scanDir.name} — settling exposure (2s) then locking"
                } else {
                    "Recording ${scanDir.name} (Segment 1)"
                },
            )
        }
        refreshTopDownMap(force = true)
    }

    fun pauseRecording() {
        if (_hudState.value.recordingState != RecordingState.RECORDING) return
        synchronized(stateLock) {
            accumulatedElapsedMs += SystemClock.elapsedRealtime() - recordingStartWallMs
            clearPendingCaptureWindow()
        }
        locationLogger.pauseSegment()
        _hudState.update {
            it.copy(
                recordingState = RecordingState.PAUSED,
                gpsStatus = locationLogger.status.value,
            )
        }
    }

    fun resumeRecording() {
        if (_hudState.value.recordingState != RecordingState.PAUSED) return
        synchronized(stateLock) {
            val nowResume = SystemClock.elapsedRealtime()
            recordingStartWallMs = nowResume
            lastVoxelGrowthMs = nowResume
            lastSavedPhotoWallMs = nowResume
            lastBlurRejectWallMs = 0L
            lastQueueFullWallMs = 0L
            lastDepthWaitWallMs = 0L
        }
        locationLogger.resumeSegment()
        _hudState.update {
            it.copy(
                recordingState = RecordingState.RECORDING,
                gpsStatus = locationLogger.status.value,
            )
        }
    }

    fun requestNewSegmentNow() {
        if (_hudState.value.recordingState != RecordingState.RECORDING) return
        synchronized(stateLock) {
            needsSegmentSplitOnNextGoodTracking = true
        }
        _hudState.update { it.copy(showNewSegmentPrompt = false) }
    }

    fun stopAndFinalizeScan() {
        val currentState = _hudState.value.recordingState
        if (currentState != RecordingState.RECORDING && currentState != RecordingState.PAUSED) return
        if (!isFinalizing.compareAndSet(false, true)) return

        val locSummary = locationLogger.stopSegment()
        val snapshotToFinalize: FinalizeSnapshot? = synchronized(stateLock) {
            if (currentState == RecordingState.RECORDING) {
                accumulatedElapsedMs += SystemClock.elapsedRealtime() - recordingStartWallMs
            }
            val segDirs = activeSegmentDirs
            if (segDirs != null && segmentFrames.isNotEmpty()) {
                val corrected = anchorManager.computeCorrectedFrames(segmentFrames.toList())
                val correctedDepths = AnchorDriftManager.applyCorrectionToDepthRecords(
                    segmentDepthRecords.toList(),
                    corrected,
                )
                val endClocks = if (lastSegmentArcoreTsNs > 0L && lastSegmentElapsedRealtimeNs > 0L) {
                    ClockPair(
                        arcoreTimestampNs = lastSegmentArcoreTsNs,
                        elapsedRealtimeNs = lastSegmentElapsedRealtimeNs,
                        utcTime = LocationHeadingLogger.formatUtcIsoMillis(lastSegmentWallEpochMs),
                    )
                } else {
                    null
                }
                FinalizeSnapshot(
                    segDirs = segDirs,
                    correctedFrames = corrected,
                    depthRecords = correctedDepths,
                    intrinsics = lastIntrinsics,
                    plyVertices = fallbackPlyVerticesLocked(),
                    createdUtc = activeSegmentCreatedUtc,
                    imageWidth = selectedCpuWidth.coerceAtLeast(lastIntrinsics.width),
                    imageHeight = selectedCpuHeight.coerceAtLeast(lastIntrinsics.height),
                    cameraMode = if (isUsingSharedCamera) "SHARED_CAMERA" else "STANDARD_ARCORE",
                    exposureLocked = isUsingSharedCamera && sharedCameraManager.lockState == ExposureLockState.LOCKED,
                    remeterEvents = segmentRemeterEvents.toList(),
                    gpsPointCount = locSummary.gpsPointCount,
                    headingSampleCount = locSummary.headingSampleCount,
                    gpsPermissionGranted = locSummary.gpsPermissionGranted,
                    segmentStartClocks = segmentStartClocks,
                    segmentEndClocks = endClocks,
                )
            } else {
                null
            }
        }

        _hudState.update {
            it.copy(
                recordingState = RecordingState.FINALIZING,
                finalizingProgress = 0f,
                finalizingLabel = "Applying anchor corrections & rebuilding 2.5 cm point cloud…",
                statusToast = null,
            )
        }

        scope.launch(Dispatchers.Default) {
            try {
                if (snapshotToFinalize != null) {
                    val done = CompletableDeferred<Boolean>()
                    writerPipeline.finalizeSegment(
                        WriterCommand.FinalizeSegment(
                            segmentDirs = snapshotToFinalize.segDirs,
                            finalFrames = snapshotToFinalize.correctedFrames,
                            depthRecords = snapshotToFinalize.depthRecords,
                            defaultIntrinsics = snapshotToFinalize.intrinsics,
                            plyVertices = snapshotToFinalize.plyVertices,
                            depthModeName = if (isDepthSupported) "AUTOMATIC_RAW_DEPTH" else "FEATURE_POINTS_FALLBACK",
                            settings = currentSettings,
                            createdIsoUtc = snapshotToFinalize.createdUtc,
                            imageWidth = snapshotToFinalize.imageWidth,
                            imageHeight = snapshotToFinalize.imageHeight,
                            completion = done,
                            onProgress = { progress, label ->
                                _hudState.update {
                                    it.copy(
                                        finalizingProgress = progress.coerceIn(0f, 1f),
                                        finalizingLabel = label,
                                    )
                                }
                            },
                            cameraMode = snapshotToFinalize.cameraMode,
                            exposureLocked = snapshotToFinalize.exposureLocked,
                            remeterEvents = snapshotToFinalize.remeterEvents,
                            gpsPointCount = snapshotToFinalize.gpsPointCount,
                            headingSampleCount = snapshotToFinalize.headingSampleCount,
                            gpsPermissionGranted = snapshotToFinalize.gpsPermissionGranted,
                            segmentStartClocks = snapshotToFinalize.segmentStartClocks,
                            segmentEndClocks = snapshotToFinalize.segmentEndClocks,
                        )
                    )
                }
            } finally {
                synchronized(stateLock) {
                    anchorManager.detachAll()
                    activeScanDir = null
                    activeSegmentDirs = null
                    segmentFrames.clear()
                    segmentDepthRecords.clear()
                    segmentRemeterEvents.clear()
                    segmentStartClocks = null
                    lastSegmentArcoreTsNs = -1L
                    lastSegmentElapsedRealtimeNs = -1L
                    lastSegmentWallEpochMs = 0L
                    lastCapturedPose = null
                    clearPendingCaptureWindow()
                }
                if (isUsingSharedCamera) {
                    sharedCameraManager.unlockForIdlePreview()
                }
                isFinalizing.set(false)
                onScanSaved()
                _hudState.update {
                    it.copy(
                        recordingState = RecordingState.IDLE,
                        finalizingProgress = null,
                        finalizingLabel = null,
                        showNewSegmentPrompt = false,
                        statusToast = "Scan saved (${it.photoCount} photos across ${it.segmentIndex} segment(s))",
                    )
                }
            }
        }
    }

    /**
     * Called once per ARCore camera frame from ArCoreGlRenderer.onDrawFrame().
     */
    fun onArFrame(arSession: Session, frame: Frame) {
        val nowMs = SystemClock.elapsedRealtime()
        val camera = frame.camera
        val tracking = camera.trackingState
        val isGoodTracking = tracking == TrackingState.TRACKING
        val recState = _hudState.value.recordingState

        if (isUsingSharedCamera) {
            sharedCameraFrameCount++
            if (isGoodTracking) {
                sharedCameraSawTracking = true
            } else if (!sharedCameraSawTracking &&
                sharedCameraStartedMs > 0L &&
                nowMs - sharedCameraStartedMs >= SHARED_CAMERA_TRACKING_WATCHDOG_MS
            ) {
                requestFallbackToStandardArCore("tracking did not initialize in Shared Camera mode")
                return
            }
        }

        // Poll storage & thermal health every 2 seconds
        if (nowMs - lastHealthPollMs >= 2_000L) {
            lastHealthPollMs = nowMs
            latestHealth = healthMonitor.sample()
            if (latestHealth.isCriticalStorage && recState == RecordingState.RECORDING) {
                pauseRecording()
                _hudState.update { it.copy(statusToast = "Paused: Low storage (< 150 MB remaining)") }
            }
        }

        // Handle tracking loss and automatic segment split on unrecoverable loss
        if (recState == RecordingState.RECORDING) {
            if (!isGoodTracking) {
                if (trackingLostSinceMs == 0L) {
                    trackingLostSinceMs = nowMs
                } else if (nowMs - trackingLostSinceMs >= TRACKING_LOSS_SEGMENT_TIMEOUT_MS) {
                    synchronized(stateLock) {
                        needsSegmentSplitOnNextGoodTracking = true
                    }
                }
            } else {
                // 0 = nothing to do, 1 = split into a new segment, 2 = segment has no photos
                // yet, so just drop the old-coordinate map instead of creating an empty folder.
                val splitAction = synchronized(stateLock) {
                    if (!needsSegmentSplitOnNextGoodTracking) {
                        0
                    } else {
                        needsSegmentSplitOnNextGoodTracking = false
                        if (segmentFrames.isNotEmpty()) 1 else 2
                    }
                }
                trackingLostSinceMs = 0L
                when (splitAction) {
                    1 -> startNextSegmentInSameScan()
                    2 -> resetLiveMapForNewCoordinates()
                }
            }
        } else {
            trackingLostSinceMs = 0L
        }

        if (!isGoodTracking) {
            poseHistory.clear()
            lastFramePose = null
            lastFrameTimestampNs = 0L
        }

        // Process pose, motion speed, live depth map, and automatic photo capture
        if (isGoodTracking) {
            // IMPORTANT: Always use camera.pose (NOT displayOrientedPose) for OpenGL camera-to-world!
            val rawArPose = camera.pose
            val cameraPose = PoseData.fromArCorePose(rawArPose)
            lastKnownCameraPose = cameraPose

            val frameTsNs = frame.timestamp
            // Record this frame's pose BEFORE looking up the depth pose. Raw depth is often
            // stamped with the current frame's time; if the current pose is not in the history
            // yet, the lookup returns the previous frame's pose (one frame of motion off).
            poseHistory.record(frameTsNs, cameraPose)
            val frameElapsedRealtimeNs = SystemClock.elapsedRealtimeNanos()
            val frameWallEpochMs = System.currentTimeMillis()
            if (recState == RecordingState.RECORDING) {
                synchronized(stateLock) {
                    if (segmentStartClocks == null) {
                        segmentStartClocks = ClockPair(
                            arcoreTimestampNs = frameTsNs,
                            elapsedRealtimeNs = frameElapsedRealtimeNs,
                            utcTime = LocationHeadingLogger.formatUtcIsoMillis(frameWallEpochMs),
                        )
                    }
                    lastSegmentArcoreTsNs = frameTsNs
                    lastSegmentElapsedRealtimeNs = frameElapsedRealtimeNs
                    lastSegmentWallEpochMs = frameWallEpochMs
                }
            }
            var linearSpeedMps = 0f
            var angularSpeedDegPs = 0f
            val prevPose = lastFramePose
            if (prevPose != null && lastFrameTimestampNs > 0L && frameTsNs > lastFrameTimestampNs) {
                val dtSec = (frameTsNs - lastFrameTimestampNs) / 1_000_000_000.0f
                if (dtSec in 0.005f..1.0f) {
                    val dDist = PoseData.distanceMeters(prevPose, cameraPose)
                    val dAngle = PoseData.rotationAngleDegrees(prevPose, cameraPose)
                    linearSpeedMps = dDist / dtSec
                    angularSpeedDegPs = dAngle / dtSec

                    if (isUsingSharedCamera && !sharedCameraSawDepth && dDist > 0.005f) {
                        sharedCameraTranslatedMeters += dDist
                        if (sharedCameraMovingSinceMs == 0L && sharedCameraTranslatedMeters >= 0.15f) {
                            sharedCameraMovingSinceMs = nowMs
                        }
                    }

                    if (dDist < 0.03f) {
                        cumulativeRotationWithoutTranslationDeg += dAngle
                    } else {
                        cumulativeTranslationMeters += dDist
                        if (cumulativeTranslationMeters > 0.25f) {
                            cumulativeRotationWithoutTranslationDeg = 0f
                            cumulativeTranslationMeters = 0f
                        }
                    }
                }
            }
            lastFramePose = cameraPose
            lastFrameTimestampNs = frameTsNs

            if (linearSpeedMps > 0.08f || angularSpeedDegPs > 4.0f) {
                lastMovingWallMs = nowMs
            }
            if (linearSpeedMps > 1.35f || angularSpeedDegPs > 65.0f) {
                lastSlowDownTimeMs = nowMs
            }

            // Record path point every 15 cm for the top-down map
            synchronized(stateLock) {
                val lastPt = pathPoints.lastOrNull()
                if (lastPt == null ||
                    kotlin.math.hypot(
                        (cameraPose.tx - lastPt.first).toDouble(),
                        (cameraPose.tz - lastPt.second).toDouble()
                    ) >= 0.15
                ) {
                    pathPoints.add(cameraPose.tx to cameraPose.tz)
                    // The path is copied for the map several times a second; keep it bounded
                    // on very long sessions by dropping the oldest stretch (~750 m kept).
                    if (pathPoints.size > MAX_PATH_POINTS) {
                        pathPoints.subList(0, MAX_PATH_POINTS / 4).clear()
                    }
                }
            }

            // Secondary ambient light check from ARCore LightEstimate
            val pixelIntensity = frame.lightEstimate.pixelIntensity
            if (pixelIntensity > 0f && pixelIntensity < 0.14f) {
                lastTooDarkTimeMs = nowMs
            }

            // Acquire camera image intrinsics (matching CPU image space)
            val arIntrinsics = camera.imageIntrinsics
            val intrDims = arIntrinsics.imageDimensions
            val intrFocal = arIntrinsics.focalLength
            val intrPrincipal = arIntrinsics.principalPoint
            val cpuIntrinsics = CameraIntrinsicsData(
                width = intrDims[0],
                height = intrDims[1],
                flX = intrFocal[0],
                flY = intrFocal[1],
                cx = intrPrincipal[0],
                cy = intrPrincipal[1],
            )
            lastIntrinsics = cpuIntrinsics

            // Check if a NEW raw depth frame is available on this ARCore frame
            var freshDepthMm: ShortArray? = null
            var freshConfidence: ByteArray? = null
            var freshDepthWidth = 0
            var freshDepthHeight = 0
            var freshDepthTsNs = -1L
            var freshDepthPose: PoseData = cameraPose
            var hasTrustworthyDepthPose = false

            if (isDepthSupported) {
                try {
                    frame.acquireRawDepthImage16Bits().use { depthImg ->
                        val depthTs = depthImg.timestamp
                        if (depthTs != lastRawDepthTimestampNs) {
                            val depthAgeNs = frameTsNs - depthTs
                            if (depthAgeNs in -20_000_000L..300_000_000L) {
                                val interpPose = poseHistory.tryInterpolateAt(
                                    targetTimestampNs = depthTs,
                                    maxBracketGapNs = 200_000_000L,
                                    maxEdgeDeltaNs = 120_000_000L,
                                )
                                frame.acquireRawDepthConfidenceImage().use { confImg ->
                                    freshDepthWidth = depthImg.width
                                    freshDepthHeight = depthImg.height
                                    freshDepthTsNs = depthTs
                                    freshDepthMm = ImageProcessing.extractRawDepth16Bit(depthImg)
                                    freshConfidence = ImageProcessing.extractConfidence8Bit(confImg)
                                    freshDepthPose = interpPose ?: cameraPose
                                    hasTrustworthyDepthPose = interpPose != null ||
                                        kotlin.math.abs(depthAgeNs) <= 45_000_000L
                                    lastRawDepthTimestampNs = depthTs
                                }
                            } else {
                                // Ignore stale raw depth from before a pause/hitch/tracking reset
                                lastRawDepthTimestampNs = depthTs
                            }
                        }
                    }
                } catch (_: NotYetAvailableException) {
                    // Normal until ARCore builds depth from sideways motion
                } catch (_: Exception) {
                }
            }

            val settings = currentSettings

            // Evaluate tracking jump (kinematics + depth-vs-map >25cm disagreement) while recording
            var poseJumpBlocked = false
            if (recState == RecordingState.RECORDING) {
                val depthAgreement = if (freshDepthMm != null && freshConfidence != null && hasTrustworthyDepthPose) {
                    val depthIntr = cpuIntrinsics.scaledTo(freshDepthWidth, freshDepthHeight)
                    voxelMap.evaluateDepthAgreement(
                        depthMm = freshDepthMm,
                        confidence = freshConfidence,
                        depthWidth = freshDepthWidth,
                        depthHeight = freshDepthHeight,
                        depthIntrinsics = depthIntr,
                        cameraPose = freshDepthPose,
                        minConfidence = settings.minDepthConfidence,
                        maxDepthMeters = 5.0f,
                        toleranceMeters = 0.25f,
                    )
                } else {
                    null
                }
                // "Depth available" means depth can actually be compared against the map. With
                // a (nearly) empty map - e.g. right after Start or a segment split - there is
                // nothing to compare against, so a flagged jump could never be cleared by depth
                // and capture would stay blocked. Let the detector use its no-depth rule then.
                val canCompareDepthToMap = isDepthSupported &&
                    voxelMap.getVoxelCount() >= SparseVoxelMap.MIN_VOXELS_FOR_DEPTH_AGREEMENT
                val jumpEval = jumpDetector.evaluate(
                    pose = cameraPose,
                    timestampNs = frameTsNs,
                    nowMs = nowMs,
                    depthAgreement = depthAgreement,
                    depthAvailable = canCompareDepthToMap,
                )
                isPoseJumpActive = jumpEval.isJumpActive
                poseJumpBlocked = jumpEval.isJumpActive
                if (jumpEval.newlyTriggered) {
                    vibrateAlert()
                    // Do not interpolate depth poses across the discontinuity.
                    poseHistory.clear()
                    poseHistory.record(frameTsNs, cameraPose)
                }
                if (jumpEval.recovered) {
                    jumpJustRecoveredFlagForNextFrame = true
                    _hudState.update { it.copy(statusToast = "Position matched map — resumed capturing") }
                }
                if (jumpEval.shouldStartNewSegment) {
                    if (synchronized(stateLock) { segmentFrames.isNotEmpty() }) {
                        startNextSegmentInSameScan()
                    } else {
                        // No photos in this segment yet: nothing to split off. Adopt the new
                        // coordinates in place, otherwise the jump flag would block capture
                        // forever (no photos could ever be saved to make a split possible).
                        resetLiveMapForNewCoordinates()
                    }
                    poseJumpBlocked = false
                    isPoseJumpActive = false
                }
            } else {
                isPoseJumpActive = false
            }

            if (poseJumpBlocked) {
                clearPendingCaptureWindow()
            }

            // Determine whether auto-capture criteria (20 cm or 8 deg) are met
            val isPhotoDue = if (recState == RecordingState.RECORDING && !poseJumpBlocked) {
                val prevCap = lastCapturedPose
                if (prevCap == null) {
                    true
                } else {
                    val moved = PoseData.distanceMeters(prevCap, cameraPose)
                    val turned = PoseData.rotationAngleDegrees(prevCap, cameraPose)
                    moved >= settings.moveThresholdMeters || turned >= settings.turnThresholdDegrees
                }
            } else {
                clearPendingCaptureWindow()
                false
            }

            var capturedPhotoNumber: Int? = null
            var capturedNv21ForColor: ByteArray? = null
            var capturedWidthForColor = 0
            var capturedHeightForColor = 0

            if (isPhotoDue) {
                lastMovingWallMs = nowMs
                if (photoDueSinceMs == 0L) {
                    photoDueSinceMs = nowMs
                }
                val waitedMs = nowMs - photoDueSinceMs
                val hasUnusedFreshDepth = isDepthSupported &&
                    hasTrustworthyDepthPose &&
                    freshDepthMm != null &&
                    freshConfidence != null &&
                    freshDepthTsNs > 0L &&
                    freshDepthTsNs != lastSavedDepthTimestampNs
                val waitWindowTimedOut = !isDepthSupported || waitedMs >= DEPTH_WAIT_WINDOW_MS

                // After 2 s without a saved photo while moving, ease sharpness slightly
                // while enforcing HARD_BLUR_FLOOR so badly blurred photos are never saved.
                val inPhotoGap = lastSavedPhotoWallMs > 0L && (nowMs - lastSavedPhotoWallMs >= PHOTO_GAP_WARNING_MS)
                val effectiveSharpnessThreshold = if (inPhotoGap) {
                    minOf(
                        settings.minSharpnessThreshold,
                        maxOf(settings.minSharpnessThreshold * 0.72, HARD_BLUR_FLOOR),
                    )
                } else {
                    settings.minSharpnessThreshold
                }

                // Sample current RGB frame when:
                // - we are committing now (fresh depth arrived or 0.5 s timeout elapsed), OR
                // - we don't have a sharp candidate yet, OR
                // - ~75 ms elapsed since last buffered sharp candidate while waiting for depth
                val shouldSampleCurrentRgb = hasUnusedFreshDepth ||
                    waitWindowTimedOut ||
                    pendingSharpFrames.isEmpty() ||
                    (nowMs - lastCandidateSampleMs >= CANDIDATE_SAMPLE_INTERVAL_MS)

                var currentSharpCandidate: PendingSharpFrame? = null
                if (shouldSampleCurrentRgb) {
                    lastCandidateSampleMs = nowMs
                    currentSharpCandidate = acquireSharpCandidate(
                        frame = frame,
                        frameTsNs = frameTsNs,
                        elapsedRealtimeNs = frameElapsedRealtimeNs,
                        rawArPose = rawArPose,
                        cameraPose = cameraPose,
                        cpuIntrinsics = cpuIntrinsics,
                        trackingName = tracking.name,
                        sharpnessThreshold = effectiveSharpnessThreshold,
                        nowMs = nowMs,
                    )
                    if (currentSharpCandidate != null && !hasUnusedFreshDepth && !waitWindowTimedOut) {
                        addPendingSharpCandidate(currentSharpCandidate)
                    }
                }

                // Decide whether to commit a photo on this frame
                val commitFrame: PendingSharpFrame?
                val commitWithDepth: Boolean
                if (hasUnusedFreshDepth) {
                    // Pick the sharp frame closest in time to freshDepthTsNs (never reusing old depth)
                    commitFrame = selectClosestSharpCandidate(
                        targetTimestampNs = freshDepthTsNs,
                        currentCandidate = currentSharpCandidate,
                    )
                    commitWithDepth = commitFrame != null
                } else if (waitWindowTimedOut) {
                    // 0.5 s elapsed without new depth: save best sharp frame anyway with has_depth = 0
                    commitFrame = currentSharpCandidate ?: pendingSharpFrames.lastOrNull()
                    commitWithDepth = false
                } else {
                    if (pendingSharpFrames.isNotEmpty()) {
                        lastDepthWaitWallMs = nowMs
                    }
                    commitFrame = null
                    commitWithDepth = false
                }

                if (commitFrame != null) {
                    val segDirs = synchronized(stateLock) { activeSegmentDirs }
                    if (segDirs != null) {
                        val nextFrameNum = synchronized(stateLock) { segmentFrames.size + 1 }
                        val baseName = NerfstudioFormatters.frameBaseName(nextFrameNum)
                        val attachment = anchorManager.attachToNearestOrCreate(
                            session = arSession,
                            rawArPose = commitFrame.rawArPose,
                            originalCameraPose = commitFrame.cameraPose,
                        )
                        val frameRecord = CapturedFrameRecord(
                            frameNumber = nextFrameNum,
                            filePath = "images/$baseName.jpg",
                            timestampNs = commitFrame.timestampNs,
                            intrinsics = commitFrame.intrinsics,
                            originalPose = commitFrame.cameraPose,
                            finalPose = commitFrame.cameraPose,
                            anchorId = attachment?.anchorId,
                            relativeToAnchorPose = attachment?.relativeToAnchorPose,
                            trackingState = commitFrame.trackingName,
                            sharpness = commitFrame.sharpness,
                            exposureTimeNs = commitFrame.exposureTimeNs,
                            iso = commitFrame.iso,
                            hasDepth = commitWithDepth,
                            poseJump = jumpJustRecoveredFlagForNextFrame,
                            elapsedRealtimeNs = commitFrame.elapsedRealtimeNs,
                        )

                        val depthRec = if (commitWithDepth && freshDepthMm != null && freshConfidence != null) {
                            val depthIntr = commitFrame.intrinsics.scaledTo(freshDepthWidth, freshDepthHeight)
                            DepthFrameRecord(
                                frameNumber = nextFrameNum,
                                depthFilePath = "depth/$baseName.png",
                                confidenceFilePath = "confidence/$baseName.png",
                                depthTimestampNs = freshDepthTsNs,
                                depthWidth = freshDepthWidth,
                                depthHeight = freshDepthHeight,
                                depthIntrinsics = depthIntr,
                                originalDepthPose = freshDepthPose,
                                finalDepthPose = freshDepthPose,
                            )
                        } else {
                            null
                        }

                        // transforms.json is only re-written on some frames; copying the whole
                        // frame list for every photo is wasted work on long scans.
                        val snapshotFrames: List<CapturedFrameRecord> =
                            if (CaptureWriterPipeline.shouldFlushTransforms(nextFrameNum)) {
                                synchronized(stateLock) {
                                    val copy = ArrayList<CapturedFrameRecord>(segmentFrames.size + 1)
                                    copy.addAll(segmentFrames)
                                    copy.add(frameRecord)
                                    copy
                                }
                            } else {
                                emptyList()
                            }
                        val depthSoFar = synchronized(stateLock) {
                            segmentDepthRecords.size + if (depthRec != null) 1 else 0
                        }

                        val remeterSnapshot = synchronized(stateLock) { segmentRemeterEvents.toList() }
                        val locSnap = locationLogger.currentSegmentSummary()
                        val startClocksSnap = synchronized(stateLock) { segmentStartClocks }
                        val endClocksSnap = synchronized(stateLock) {
                            if (lastSegmentArcoreTsNs > 0L && lastSegmentElapsedRealtimeNs > 0L) {
                                ClockPair(
                                    arcoreTimestampNs = lastSegmentArcoreTsNs,
                                    elapsedRealtimeNs = lastSegmentElapsedRealtimeNs,
                                    utcTime = LocationHeadingLogger.formatUtcIsoMillis(lastSegmentWallEpochMs),
                                )
                            } else {
                                null
                            }
                        }
                        val saveCommand =
                            WriterCommand.SaveFrame(
                                segmentDirs = segDirs,
                                frameRecord = frameRecord,
                                nv21Bytes = commitFrame.nv21,
                                imageWidth = commitFrame.width,
                                imageHeight = commitFrame.height,
                                depthRecord = depthRec,
                                depthMm = if (commitWithDepth) freshDepthMm else null,
                                confidenceBytes = if (commitWithDepth) freshConfidence else null,
                                currentSegmentFramesSnapshot = snapshotFrames,
                                segmentFrameCount = nextFrameNum,
                                depthModeName = if (isDepthSupported) "AUTOMATIC_RAW_DEPTH" else "FEATURE_POINTS_FALLBACK",
                                settings = settings,
                                createdIsoUtc = activeSegmentCreatedUtc,
                                totalDepthSavedSoFar = depthSoFar,
                                cameraMode = if (isUsingSharedCamera) "SHARED_CAMERA" else "STANDARD_ARCORE",
                                exposureLocked = isUsingSharedCamera && sharedCameraManager.lockState == ExposureLockState.LOCKED,
                                remeterEvents = remeterSnapshot,
                                gpsPointCount = locSnap.gpsPointCount,
                                headingSampleCount = locSnap.headingSampleCount,
                                gpsPermissionGranted = locSnap.gpsPermissionGranted,
                                segmentStartClocks = startClocksSnap,
                                segmentEndClocks = endClocksSnap,
                            )
                        // Enqueue and record the frame in one step under the state lock, and
                        // never after Stop has taken its snapshot. Otherwise a photo could be
                        // written to disk that the final transforms.json does not list.
                        val enqueued = synchronized(stateLock) {
                            if (isFinalizing.get() || activeSegmentDirs !== segDirs) {
                                false
                            } else if (writerPipeline.tryEnqueueFrame(saveCommand)) {
                                segmentFrames.add(frameRecord)
                                if (depthRec != null) {
                                    segmentDepthRecords.add(depthRec)
                                    totalDepthAcrossScan++
                                    lastSavedDepthTimestampNs = freshDepthTsNs
                                }
                                totalPhotosAcrossScan++
                                lastCapturedPose = commitFrame.cameraPose
                                true
                            } else {
                                false
                            }
                        }
                        if (enqueued) {
                            jumpJustRecoveredFlagForNextFrame = false
                            lastSavedPhotoWallMs = nowMs
                            lastBlurRejectWallMs = 0L
                            lastQueueFullWallMs = 0L
                            lastDepthWaitWallMs = 0L
                            clearPendingCaptureWindow()
                            capturedPhotoNumber = nextFrameNum
                            capturedNv21ForColor = commitFrame.nv21
                            capturedWidthForColor = commitFrame.width
                            capturedHeightForColor = commitFrame.height
                        } else if (!isFinalizing.get()) {
                            // Bounded background queue is full: ask user to slow down!
                            lastSlowDownTimeMs = nowMs
                            lastQueueFullWallMs = nowMs
                        }
                    }
                }
            } else if (recState == RecordingState.RECORDING && nowMs - lastExposureProbeMs >= 500L) {
                // Lightweight periodic exposure check while locked so over/underexposure warns immediately
                lastExposureProbeMs = nowMs
                probeExposureOnly(frame, nowMs)
            }

            // Runtime verification that Raw Depth actually arrives in Shared Camera mode once moving
            if (freshDepthMm != null) {
                sharedCameraSawDepth = true
            } else if (isUsingSharedCamera &&
                isDepthSupported &&
                !sharedCameraSawDepth &&
                sharedCameraTranslatedMeters >= 0.45f &&
                sharedCameraMovingSinceMs > 0L &&
                nowMs - sharedCameraMovingSinceMs >= SHARED_CAMERA_DEPTH_WATCHDOG_MS
            ) {
                requestFallbackToStandardArCore("Raw Depth did not arrive in Shared Camera mode")
            }

            // Update sparse 10 cm voxel map ONLY when not in a flagged pose jump and depth pose is trustworthy
            if (!poseJumpBlocked) {
                if (isDepthSupported) {
                    if (freshDepthMm != null && freshConfidence != null && hasTrustworthyDepthPose) {
                        val depthIntr = cpuIntrinsics.scaledTo(freshDepthWidth, freshDepthHeight)
                        voxelMap.integrateRawDepth(
                            depthMm = freshDepthMm,
                            confidence = freshConfidence,
                            depthWidth = freshDepthWidth,
                            depthHeight = freshDepthHeight,
                            depthIntrinsics = depthIntr,
                            cameraPose = freshDepthPose,
                            minConfidence = settings.minDepthConfidence,
                            maxDepthMeters = settings.maxDepthMeters,
                            savedPhotoNumber = capturedPhotoNumber,
                            nv21Color = capturedNv21ForColor,
                            colorWidth = capturedWidthForColor,
                            colorHeight = capturedHeightForColor,
                        )
                    }
                } else {
                    // Fallback to ARCore feature points when Raw Depth is unsupported
                    try {
                        frame.acquirePointCloud().use { cloud ->
                            val ts = cloud.timestamp
                            if (ts != lastPointCloudTimestampNs || capturedPhotoNumber != null) {
                                lastPointCloudTimestampNs = ts
                                voxelMap.integrateFeaturePoints(
                                    pointsBuffer = cloud.points,
                                    cameraPose = cameraPose,
                                    maxDepthMeters = settings.maxDepthMeters,
                                    savedPhotoNumber = capturedPhotoNumber,
                                )
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            // Track whether voxel map is filling in (for Pixel 8 Pro motion-parallax hint)
            val voxelCount = voxelMap.getVoxelCount()
            if (voxelCount > lastKnownVoxelCount + 8) {
                lastKnownVoxelCount = voxelCount
                lastVoxelGrowthMs = nowMs
            }
        }

        // Update HUD warnings & counters at ~8 Hz
        if (nowMs - lastHudRefreshMs >= 125L) {
            lastHudRefreshMs = nowMs
            publishHudUpdate(nowMs, tracking, isGoodTracking)
        }

        // Refresh top-down minimap snapshot at ~4 Hz
        if (nowMs - lastMapRefreshMs >= 250L) {
            lastMapRefreshMs = nowMs
            refreshTopDownMap(force = false)
        }
    }

    private fun startNextSegmentInSameScan() {
        // Stop is already saving this scan: do not split underneath it.
        if (isFinalizing.get()) return
        val (scanDirForNewSegment, newSegIndex) = synchronized(stateLock) {
            (activeScanDir ?: return) to (activeSegmentIndex + 1)
        }
        // Create the new folder first. If that fails, keep recording into the current segment
        // (with GPS/heading logging still running) instead of silently losing the logger.
        val newSegDirs = storageManager.createSegmentFolder(scanDirForNewSegment, newSegIndex)
        if (newSegDirs == null) {
            _hudState.update {
                it.copy(statusToast = "Could not create Segment $newSegIndex folder — continuing in current segment")
            }
            return
        }
        val prevLocSummary = locationLogger.stopSegment()
        val prevSnapshot = synchronized(stateLock) {
            if (activeScanDir !== scanDirForNewSegment || isFinalizing.get()) return
            val prevSegDirs = activeSegmentDirs
            val endClocks = if (lastSegmentArcoreTsNs > 0L && lastSegmentElapsedRealtimeNs > 0L) {
                ClockPair(
                    arcoreTimestampNs = lastSegmentArcoreTsNs,
                    elapsedRealtimeNs = lastSegmentElapsedRealtimeNs,
                    utcTime = LocationHeadingLogger.formatUtcIsoMillis(lastSegmentWallEpochMs),
                )
            } else {
                null
            }
            val corrected = if (prevSegDirs != null && segmentFrames.isNotEmpty()) {
                val correctedFrames = anchorManager.computeCorrectedFrames(segmentFrames.toList())
                val correctedDepths = AnchorDriftManager.applyCorrectionToDepthRecords(
                    segmentDepthRecords.toList(),
                    correctedFrames,
                )
                FinalizeSnapshot(
                    segDirs = prevSegDirs,
                    correctedFrames = correctedFrames,
                    depthRecords = correctedDepths,
                    intrinsics = lastIntrinsics,
                    plyVertices = fallbackPlyVerticesLocked(),
                    createdUtc = activeSegmentCreatedUtc,
                    imageWidth = selectedCpuWidth.coerceAtLeast(lastIntrinsics.width),
                    imageHeight = selectedCpuHeight.coerceAtLeast(lastIntrinsics.height),
                    cameraMode = if (isUsingSharedCamera) "SHARED_CAMERA" else "STANDARD_ARCORE",
                    exposureLocked = isUsingSharedCamera && sharedCameraManager.lockState == ExposureLockState.LOCKED,
                    remeterEvents = segmentRemeterEvents.toList(),
                    gpsPointCount = prevLocSummary.gpsPointCount,
                    headingSampleCount = prevLocSummary.headingSampleCount,
                    gpsPermissionGranted = prevLocSummary.gpsPermissionGranted,
                    segmentStartClocks = segmentStartClocks,
                    segmentEndClocks = endClocks,
                )
            } else {
                null
            }

            anchorManager.detachAll()
            jumpDetector.reset()
            poseHistory.clear()
            voxelMap.clear()
            pathPoints.clear()
            pins.clear()
            segmentFrames.clear()
            segmentDepthRecords.clear()
            segmentRemeterEvents.clear()
            segmentStartClocks = null
            lastSegmentArcoreTsNs = -1L
            lastSegmentElapsedRealtimeNs = -1L
            lastSegmentWallEpochMs = 0L

            activeSegmentIndex = newSegIndex
            activeSegmentDirs = newSegDirs
            activeSegmentCreatedUtc = CaptureWriterPipeline.nowIsoUtc()
            lastCapturedPose = null
            isPoseJumpActive = false
            jumpJustRecoveredFlagForNextFrame = false
            clearPendingCaptureWindow()
            val nowSplit = SystemClock.elapsedRealtime()
            lastSavedPhotoWallMs = nowSplit
            lastBlurRejectWallMs = 0L
            lastQueueFullWallMs = 0L
            lastDepthWaitWallMs = 0L
            lastKnownVoxelCount = 0
            lastVoxelGrowthMs = nowSplit
            prevSnapshotPair(corrected, newSegIndex)
        }

        locationLogger.startSegment(newSegDirs)

        val (toFinalize, _) = prevSnapshot
        if (toFinalize != null) {
            scope.launch(Dispatchers.Default) {
                writerPipeline.finalizeSegment(
                    WriterCommand.FinalizeSegment(
                        segmentDirs = toFinalize.segDirs,
                        finalFrames = toFinalize.correctedFrames,
                        depthRecords = toFinalize.depthRecords,
                        defaultIntrinsics = toFinalize.intrinsics,
                        plyVertices = toFinalize.plyVertices,
                        depthModeName = if (isDepthSupported) "AUTOMATIC_RAW_DEPTH" else "FEATURE_POINTS_FALLBACK",
                        settings = currentSettings,
                        createdIsoUtc = toFinalize.createdUtc,
                        imageWidth = toFinalize.imageWidth,
                        imageHeight = toFinalize.imageHeight,
                        completion = CompletableDeferred(),
                        cameraMode = toFinalize.cameraMode,
                        exposureLocked = toFinalize.exposureLocked,
                        remeterEvents = toFinalize.remeterEvents,
                        gpsPointCount = toFinalize.gpsPointCount,
                        headingSampleCount = toFinalize.headingSampleCount,
                        gpsPermissionGranted = toFinalize.gpsPermissionGranted,
                        segmentStartClocks = toFinalize.segmentStartClocks,
                        segmentEndClocks = toFinalize.segmentEndClocks,
                    )
                )
            }
        }

        _hudState.update {
            it.copy(
                segmentIndex = newSegIndex,
                showNewSegmentPrompt = false,
                statusToast = "Tracking reset — started Segment $newSegIndex in new coordinates",
            )
        }
        refreshTopDownMap(force = true)
    }

    private fun prevSnapshotPair(snap: FinalizeSnapshot?, idx: Int) = snap to idx

    /**
     * The 10 cm live voxels are only written to points.ply when the segment saved no depth
     * frames (otherwise the 2.5 cm cloud is rebuilt from the depth PNGs). Skip building a
     * list of up to 220k vertices when it would be thrown away. Caller holds stateLock.
     */
    private fun fallbackPlyVerticesLocked(): List<com.example.export.PlyVertex> {
        return if (segmentDepthRecords.isEmpty()) voxelMap.exportPlyVertices() else emptyList()
    }

    private fun publishHudUpdate(nowMs: Long, tracking: TrackingState, isGoodTracking: Boolean) {
        val warnings = mutableListOf<String>()
        val recState = _hudState.value.recordingState

        if (!isGoodTracking && recState != RecordingState.IDLE) {
            warnings.add("Tracking lost, go back to where you were")
        } else if (isPoseJumpActive && recState == RecordingState.RECORDING) {
            warnings.add("Position jumped, go back to where you were")
        }
        if (latestHealth.isPhoneTooHot) {
            warnings.add("Phone too hot")
        }
        if (latestHealth.isLowStorage) {
            warnings.add("Low storage")
        }
        if (nowMs - lastSlowDownTimeMs < 1_800L) {
            warnings.add("Slow down")
        }
        val lockedNow = isUsingSharedCamera && sharedCameraManager.lockState == ExposureLockState.LOCKED
        if (nowMs - lastOverexposedTimeMs < 2_200L) {
            warnings.add(if (lockedNow) "Overexposed — tap Re-meter" else "Overexposed")
        }
        if (nowMs - lastTooDarkTimeMs < 2_200L) {
            warnings.add(if (lockedNow) "Underexposed — tap Re-meter" else "Too dark")
        }

        // Pixel 8 Pro stereo-from-motion hint when map isn't filling in
        val mapStalled = isGoodTracking &&
            !isPoseJumpActive &&
            (nowMs - lastVoxelGrowthMs > 3_500L) &&
            (cumulativeRotationWithoutTranslationDeg > 28f || lastKnownVoxelCount < 35)
        if (mapStalled && warnings.isEmpty()) {
            warnings.add("Move sideways, not just turning in place")
        }

        val elapsed = synchronized(stateLock) {
            when (recState) {
                RecordingState.RECORDING -> accumulatedElapsedMs + (nowMs - recordingStartWallMs)
                RecordingState.PAUSED, RecordingState.FINALIZING -> accumulatedElapsedMs
                RecordingState.IDLE -> 0L
            }
        }

        val showSplitPrompt = recState == RecordingState.RECORDING &&
            ((!isGoodTracking && trackingLostSinceMs > 0L && (nowMs - trackingLostSinceMs >= 3_500L)) || isPoseJumpActive) &&
            synchronized(stateLock) { segmentFrames.isNotEmpty() }

        // 2-second photo gap reason while moving: blurry, tracking, depth, or storage queue
        val gapMs = if (recState == RecordingState.RECORDING && lastSavedPhotoWallMs > 0L) {
            nowMs - lastSavedPhotoWallMs
        } else {
            0L
        }
        val isMovingRecently = (nowMs - lastMovingWallMs <= 1_800L) || !isGoodTracking || isPoseJumpActive
        val photoGapReason: String? = if (recState == RecordingState.RECORDING && gapMs >= PHOTO_GAP_WARNING_MS && isMovingRecently) {
            val reason = when {
                !isGoodTracking || isPoseJumpActive -> "tracking"
                nowMs - lastQueueFullWallMs <= 2_500L || writerPipeline.getPendingQueueSize() >= 4 -> "storage queue"
                nowMs - lastBlurRejectWallMs <= 2_000L -> "blurry"
                nowMs - lastDepthWaitWallMs <= 2_000L || (photoDueSinceMs > 0L && isDepthSupported) -> "depth"
                else -> null
            }
            if (reason != null) {
                val sec = gapMs / 1000L
                "No photo for ${sec}s: $reason"
            } else {
                null
            }
        } else {
            null
        }

        _hudState.update {
            it.copy(
                trackingState = tracking.name,
                isTrackingGood = isGoodTracking && !isPoseJumpActive,
                photoCount = totalPhotosAcrossScan,
                depthCount = totalDepthAcrossScan,
                skippedBlurCount = skippedBlurs,
                elapsedMs = elapsed,
                freeStorageBytes = latestHealth.freeStorageBytes,
                activeWarnings = warnings,
                photoGapReason = photoGapReason,
                showNewSegmentPrompt = showSplitPrompt,
                gpsStatus = locationLogger.status.value,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrateAlert() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(VibratorManager::class.java)
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(280L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                val v = context.getSystemService(Vibrator::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(280L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    v?.vibrate(280L)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun refreshTopDownMap(force: Boolean) {
        if (!force && _hudState.value.arSupportStatus != ArCoreSupportStatus.SUPPORTED) return
        val (pathCopy, pinsCopy) = synchronized(stateLock) {
            pathPoints.toList() to pins.toList()
        }
        val settings = currentSettings
        val snapshot = synchronized(mapRefreshLock) {
            val nowMs = SystemClock.elapsedRealtime()
            val version = voxelMap.getVersion()
            val thresholdsSame = settings.greenMinPhotos == mapCellsGreenPhotos &&
                settings.greenMinDirections == mapCellsGreenDirs &&
                settings.greenMaxDistanceMeters == mapCellsGreenDist
            // Rebuilding the coloured cells walks every voxel. Do it only when the map
            // actually changed, and at most once a second while it keeps changing; the camera
            // marker, path and pins still refresh on every call.
            val canReuseCells = mapCellsVersion != -1L &&
                thresholdsSame &&
                (version == mapCellsVersion ||
                    (!force && nowMs - mapCellsBuiltMs < MAP_CELLS_REBUILD_INTERVAL_MS))
            if (!canReuseCells) {
                mapCellsVersion = version
                mapCellsBuiltMs = nowMs
                mapCellsGreenPhotos = settings.greenMinPhotos
                mapCellsGreenDirs = settings.greenMinDirections
                mapCellsGreenDist = settings.greenMaxDistanceMeters
            }
            val built = voxelMap.buildTopDownSnapshot(
                settings = settings,
                pathPoints = pathCopy,
                cameraPose = lastKnownCameraPose,
                pins = pinsCopy,
                reuseCellsFrom = if (canReuseCells) lastMapSnapshot else null,
            )
            lastMapSnapshot = built
            built
        }
        _hudState.update { it.copy(mapSnapshot = snapshot) }
    }

    private fun acquireSharpCandidate(
        frame: Frame,
        frameTsNs: Long,
        elapsedRealtimeNs: Long,
        rawArPose: com.google.ar.core.Pose,
        cameraPose: PoseData,
        cpuIntrinsics: CameraIntrinsicsData,
        trackingName: String,
        sharpnessThreshold: Double,
        nowMs: Long,
    ): PendingSharpFrame? {
        return try {
            frame.acquireCameraImage().use { cpuImg ->
                val imgW = cpuImg.width
                val imgH = cpuImg.height
                val yPlane = cpuImg.planes[0]
                val quality = ImageProcessing.computeSharpnessAndLuma(
                    yBuffer = yPlane.buffer,
                    width = imgW,
                    height = imgH,
                    rowStride = yPlane.rowStride,
                    pixelStride = yPlane.pixelStride,
                )
                if (quality.meanLuma < 38.0 || quality.crushedLowFraction > 0.35) {
                    lastTooDarkTimeMs = nowMs
                }
                if (quality.meanLuma > 218.0 || quality.clippedHighFraction > 0.20) {
                    lastOverexposedTimeMs = nowMs
                }

                if (quality.laplacianVariance < sharpnessThreshold) {
                    skippedBlurs++
                    consecutiveBlurSkips++
                    lastBlurRejectWallMs = nowMs
                    if (consecutiveBlurSkips >= 3) {
                        lastSlowDownTimeMs = nowMs
                    }
                    null
                } else {
                    consecutiveBlurSkips = 0
                    val nv21 = ImageProcessing.yuv420888ToNv21(cpuImg)
                    val scaledIntrinsics = cpuIntrinsics.scaledTo(imgW, imgH)

                    var exposureNs: Long? = null
                    var isoVal: Int? = null
                    try {
                        val metadata = frame.imageMetadata
                        exposureNs = try {
                            metadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME)
                        } catch (_: MetadataNotFoundException) {
                            null
                        }
                        isoVal = try {
                            metadata.getInt(ImageMetadata.SENSOR_SENSITIVITY)
                        } catch (_: MetadataNotFoundException) {
                            null
                        }
                    } catch (_: Exception) {
                    }
                    // Fall back to Camera2 TotalCaptureResult telemetry in Shared Camera mode
                    if (exposureNs == null && isUsingSharedCamera) {
                        exposureNs = sharedCameraManager.latestExposureTimeNs
                    }
                    if (isoVal == null && isUsingSharedCamera) {
                        isoVal = sharedCameraManager.latestIso
                    }

                    PendingSharpFrame(
                        nv21 = nv21,
                        width = imgW,
                        height = imgH,
                        timestampNs = frameTsNs,
                        elapsedRealtimeNs = elapsedRealtimeNs,
                        rawArPose = rawArPose,
                        cameraPose = cameraPose,
                        intrinsics = scaledIntrinsics,
                        trackingName = trackingName,
                        sharpness = quality.laplacianVariance,
                        exposureTimeNs = exposureNs,
                        iso = isoVal,
                    )
                }
            }
        } catch (_: NotYetAvailableException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun probeExposureOnly(frame: Frame, nowMs: Long) {
        try {
            frame.acquireCameraImage().use { cpuImg ->
                val yPlane = cpuImg.planes[0]
                val quality = ImageProcessing.computeSharpnessAndLuma(
                    yBuffer = yPlane.buffer,
                    width = cpuImg.width,
                    height = cpuImg.height,
                    rowStride = yPlane.rowStride,
                    pixelStride = yPlane.pixelStride,
                )
                if (quality.meanLuma < 38.0 || quality.crushedLowFraction > 0.35) {
                    lastTooDarkTimeMs = nowMs
                }
                if (quality.meanLuma > 218.0 || quality.clippedHighFraction > 0.20) {
                    lastOverexposedTimeMs = nowMs
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun addPendingSharpCandidate(candidate: PendingSharpFrame) {
        pendingSharpFrames.addLast(candidate)
        while (pendingSharpFrames.size > MAX_PENDING_SHARP_CANDIDATES) {
            pendingSharpFrames.removeFirst()
        }
    }

    private fun selectClosestSharpCandidate(
        targetTimestampNs: Long,
        currentCandidate: PendingSharpFrame?,
    ): PendingSharpFrame? {
        var best: PendingSharpFrame? = currentCandidate
        var bestDelta = if (currentCandidate != null) {
            kotlin.math.abs(currentCandidate.timestampNs - targetTimestampNs)
        } else {
            Long.MAX_VALUE
        }
        for (cand in pendingSharpFrames) {
            val delta = kotlin.math.abs(cand.timestampNs - targetTimestampNs)
            if (delta < bestDelta) {
                bestDelta = delta
                best = cand
            }
        }
        return best
    }

    private fun clearPendingCaptureWindow() {
        photoDueSinceMs = 0L
        lastCandidateSampleMs = 0L
        pendingSharpFrames.clear()
    }

    private data class PendingSharpFrame(
        val nv21: ByteArray,
        val width: Int,
        val height: Int,
        val timestampNs: Long,
        val elapsedRealtimeNs: Long,
        val rawArPose: com.google.ar.core.Pose,
        val cameraPose: PoseData,
        val intrinsics: CameraIntrinsicsData,
        val trackingName: String,
        val sharpness: Double,
        val exposureTimeNs: Long?,
        val iso: Int?,
    )

    private data class FinalizeSnapshot(
        val segDirs: SegmentDirs,
        val correctedFrames: List<CapturedFrameRecord>,
        val depthRecords: List<DepthFrameRecord>,
        val intrinsics: CameraIntrinsicsData,
        val plyVertices: List<com.example.export.PlyVertex>,
        val createdUtc: String,
        val imageWidth: Int,
        val imageHeight: Int,
        val cameraMode: String,
        val exposureLocked: Boolean,
        val remeterEvents: List<RemeterEventRecord>,
        val gpsPointCount: Int,
        val headingSampleCount: Int,
        val gpsPermissionGranted: Boolean,
        val segmentStartClocks: ClockPair?,
        val segmentEndClocks: ClockPair?,
    )

    companion object {
        private const val TRACKING_LOSS_SEGMENT_TIMEOUT_MS = 8_000L
        private const val DEPTH_WAIT_WINDOW_MS = 500L
        private const val CANDIDATE_SAMPLE_INTERVAL_MS = 75L
        private const val MAX_PENDING_SHARP_CANDIDATES = 3
        private const val PHOTO_GAP_WARNING_MS = 2_000L
        private const val HARD_BLUR_FLOOR = 25.0
        private const val SHARED_CAMERA_START_WATCHDOG_MS = 4_500L
        private const val SHARED_CAMERA_TRACKING_WATCHDOG_MS = 6_000L
        private const val SHARED_CAMERA_DEPTH_WATCHDOG_MS = 5_000L
        private const val MAX_PATH_POINTS = 5_000
        private const val MAP_CELLS_REBUILD_INTERVAL_MS = 1_000L
    }
}
