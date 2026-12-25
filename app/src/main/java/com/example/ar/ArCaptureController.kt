package com.example.ar

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import com.example.capture.CaptureWriterPipeline
import com.example.capture.ImageProcessing
import com.example.capture.SystemHealthMonitor
import com.example.capture.WriterCommand
import com.example.data.DirHandle
import com.example.data.PoseData
import com.example.data.ScanSettings
import com.example.data.ScanStorageManager
import com.example.data.SegmentDirs
import com.example.export.CameraIntrinsicsData
import com.example.export.CapturedFrameRecord
import com.example.export.DepthFrameRecord
import com.example.export.NerfstudioFormatters
import com.example.mapping.AnchorDriftManager
import com.example.mapping.MapPin
import com.example.mapping.SparseVoxelMap
import com.example.mapping.TopDownMapSnapshot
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    val showNewSegmentPrompt: Boolean = false,
    val statusToast: String? = null,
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
)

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
    private val healthMonitor = SystemHealthMonitor(context, storageManager)

    private val _hudState = MutableStateFlow(CaptureHudState())
    val hudState: StateFlow<CaptureHudState> = _hudState.asStateFlow()

    @Volatile
    var currentSettings: ScanSettings = ScanSettings()

    @Volatile
    private var session: Session? = null
    private var userRequestedInstall = true
    private var isSessionResumed = false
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

    private val writerPipeline = CaptureWriterPipeline(
        onPhotoWritten = { /* Disk write succeeded */ },
        onWriteError = { err ->
            _hudState.update { it.copy(statusToast = "Write error: $err") }
        },
    )

    fun getSession(): Session? = session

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
        } catch (e: Exception) {
            _hudState.update {
                it.copy(
                    arSupportStatus = ArCoreSupportStatus.UNSUPPORTED,
                    arErrorMessage = e.message,
                )
            }
            ArCoreSupportStatus.UNSUPPORTED
        }
    }

    fun resumeArSession(activity: Activity): Boolean {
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

            if (session == null) {
                val newSession = Session(activity)
                configureSession(newSession)
                session = newSession
            }

            session?.resume()
            isSessionResumed = true
            _hudState.update {
                it.copy(
                    arSupportStatus = ArCoreSupportStatus.SUPPORTED,
                    arErrorMessage = null,
                )
            }
            return true
        } catch (e: Exception) {
            _hudState.update {
                it.copy(
                    arSupportStatus = ArCoreSupportStatus.ERROR,
                    arErrorMessage = e.message ?: "Unable to start ARCore session",
                )
            }
            return false
        }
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
        isSessionResumed = false
        try {
            session?.pause()
        } catch (_: Exception) {
        }
    }

    fun destroy() {
        pauseArSession()
        anchorManager.detachAll()
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        writerPipeline.close()
    }

    fun cycleOverlayMode() {
        _hudState.update { it.copy(overlayMode = it.overlayMode.next()) }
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
            voxelMap.clear()
            pathPoints.clear()
            pins.clear()
            segmentFrames.clear()
            segmentDepthRecords.clear()

            activeScanDir = scanDir
            activeSegmentDirs = segDirs
            activeSegmentIndex = 1
            activeSegmentCreatedUtc = CaptureWriterPipeline.nowIsoUtc()
            totalPhotosAcrossScan = 0
            totalDepthAcrossScan = 0
            skippedBlurs = 0
            lastCapturedPose = null
            lastRawDepthTimestampNs = -1L
            lastPointCloudTimestampNs = -1L
            trackingLostSinceMs = 0L
            needsSegmentSplitOnNextGoodTracking = false
            lastVoxelGrowthMs = SystemClock.elapsedRealtime()
            lastKnownVoxelCount = 0
            cumulativeRotationWithoutTranslationDeg = 0f
            cumulativeTranslationMeters = 0f
            accumulatedElapsedMs = 0L
            recordingStartWallMs = SystemClock.elapsedRealtime()
        }

        _hudState.update {
            it.copy(
                recordingState = RecordingState.RECORDING,
                activeScanName = scanDir.name,
                segmentIndex = 1,
                photoCount = 0,
                depthCount = 0,
                skippedBlurCount = 0,
                elapsedMs = 0L,
                showNewSegmentPrompt = false,
                statusToast = "Recording ${scanDir.name} (Segment 1)",
            )
        }
        refreshTopDownMap(force = true)
    }

    fun pauseRecording() {
        if (_hudState.value.recordingState != RecordingState.RECORDING) return
        synchronized(stateLock) {
            accumulatedElapsedMs += SystemClock.elapsedRealtime() - recordingStartWallMs
        }
        _hudState.update { it.copy(recordingState = RecordingState.PAUSED) }
    }

    fun resumeRecording() {
        if (_hudState.value.recordingState != RecordingState.PAUSED) return
        synchronized(stateLock) {
            recordingStartWallMs = SystemClock.elapsedRealtime()
            lastVoxelGrowthMs = SystemClock.elapsedRealtime()
        }
        _hudState.update { it.copy(recordingState = RecordingState.RECORDING) }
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

        val snapshotToFinalize: FinalizeSnapshot? = synchronized(stateLock) {
            if (currentState == RecordingState.RECORDING) {
                accumulatedElapsedMs += SystemClock.elapsedRealtime() - recordingStartWallMs
            }
            val segDirs = activeSegmentDirs
            if (segDirs != null && segmentFrames.isNotEmpty()) {
                val corrected = anchorManager.computeCorrectedFrames(segmentFrames.toList())
                FinalizeSnapshot(
                    segDirs = segDirs,
                    correctedFrames = corrected,
                    depthRecords = segmentDepthRecords.toList(),
                    intrinsics = lastIntrinsics,
                    plyVertices = voxelMap.exportPlyVertices(),
                    createdUtc = activeSegmentCreatedUtc,
                    imageWidth = selectedCpuWidth.coerceAtLeast(lastIntrinsics.width),
                    imageHeight = selectedCpuHeight.coerceAtLeast(lastIntrinsics.height),
                )
            } else {
                null
            }
        }

        _hudState.update {
            it.copy(
                recordingState = RecordingState.FINALIZING,
                statusToast = "Applying anchor drift corrections & saving final files…",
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
                    lastCapturedPose = null
                }
                isFinalizing.set(false)
                onScanSaved()
                _hudState.update {
                    it.copy(
                        recordingState = RecordingState.IDLE,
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
                val shouldSplit = synchronized(stateLock) {
                    val flag = needsSegmentSplitOnNextGoodTracking && segmentFrames.isNotEmpty()
                    if (flag) needsSegmentSplitOnNextGoodTracking = false
                    flag
                }
                trackingLostSinceMs = 0L
                if (shouldSplit) {
                    startNextSegmentInSameScan()
                }
            }
        } else {
            trackingLostSinceMs = 0L
        }

        // Process pose, motion speed, live depth map, and automatic photo capture
        if (isGoodTracking) {
            // IMPORTANT: Always use camera.pose (NOT displayOrientedPose) for OpenGL camera-to-world!
            val rawArPose = camera.pose
            val cameraPose = PoseData.fromArCorePose(rawArPose)
            lastKnownCameraPose = cameraPose

            val frameTsNs = frame.timestamp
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

            if (isDepthSupported) {
                try {
                    frame.acquireRawDepthImage16Bits().use { depthImg ->
                        val depthTs = depthImg.timestamp
                        if (depthTs != lastRawDepthTimestampNs) {
                            frame.acquireRawDepthConfidenceImage().use { confImg ->
                                freshDepthWidth = depthImg.width
                                freshDepthHeight = depthImg.height
                                freshDepthTsNs = depthTs
                                freshDepthMm = ImageProcessing.extractRawDepth16Bit(depthImg)
                                freshConfidence = ImageProcessing.extractConfidence8Bit(confImg)
                                lastRawDepthTimestampNs = depthTs
                            }
                        }
                    }
                } catch (_: NotYetAvailableException) {
                    // Normal until ARCore builds depth from sideways motion
                } catch (_: Exception) {
                }
            }

            // Determine whether auto-capture criteria (20 cm or 8 deg) are met
            val settings = currentSettings
            val shouldAttemptCapture = if (recState == RecordingState.RECORDING) {
                val prevCap = lastCapturedPose
                if (prevCap == null) {
                    true
                } else {
                    val moved = PoseData.distanceMeters(prevCap, cameraPose)
                    val turned = PoseData.rotationAngleDegrees(prevCap, cameraPose)
                    moved >= settings.moveThresholdMeters || turned >= settings.turnThresholdDegrees
                }
            } else {
                false
            }

            var capturedPhotoNumber: Int? = null
            var capturedNv21ForColor: ByteArray? = null
            var capturedWidthForColor = 0
            var capturedHeightForColor = 0

            if (shouldAttemptCapture) {
                try {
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
                        if (quality.meanLuma < 38.0) {
                            lastTooDarkTimeMs = nowMs
                        }

                        if (quality.laplacianVariance < settings.minSharpnessThreshold) {
                            // Blurry frame: skip and immediately try next frame!
                            skippedBlurs++
                            consecutiveBlurSkips++
                            if (consecutiveBlurSkips >= 3) {
                                lastSlowDownTimeMs = nowMs
                            }
                        } else {
                            consecutiveBlurSkips = 0
                            // Copy NV21 while CPU Image is open; .use{} releases ARCore Image promptly!
                            val nv21 = ImageProcessing.yuv420888ToNv21(cpuImg)
                            val scaledIntrinsics = cpuIntrinsics.scaledTo(imgW, imgH)

                            // Extract optional exposure time and ISO from ARCore imageMetadata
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

                            val segDirs = synchronized(stateLock) { activeSegmentDirs }
                            if (segDirs != null) {
                                val nextFrameNum = synchronized(stateLock) { segmentFrames.size + 1 }
                                val baseName = NerfstudioFormatters.frameBaseName(nextFrameNum)
                                val attachment = anchorManager.attachToNearestOrCreate(
                                    session = arSession,
                                    rawArPose = rawArPose,
                                    originalCameraPose = cameraPose,
                                )
                                val frameRecord = CapturedFrameRecord(
                                    frameNumber = nextFrameNum,
                                    filePath = "images/$baseName.jpg",
                                    timestampNs = frameTsNs,
                                    intrinsics = scaledIntrinsics,
                                    originalPose = cameraPose,
                                    finalPose = cameraPose,
                                    anchorId = attachment?.anchorId,
                                    relativeToAnchorPose = attachment?.relativeToAnchorPose,
                                    trackingState = tracking.name,
                                    sharpness = quality.laplacianVariance,
                                    exposureTimeNs = exposureNs,
                                    iso = isoVal,
                                )

                                val depthRec = if (freshDepthMm != null && freshConfidence != null) {
                                    val depthIntr = scaledIntrinsics.scaledTo(freshDepthWidth, freshDepthHeight)
                                    DepthFrameRecord(
                                        frameNumber = nextFrameNum,
                                        depthFilePath = "depth/$baseName.png",
                                        confidenceFilePath = "confidence/$baseName.png",
                                        depthTimestampNs = freshDepthTsNs,
                                        depthWidth = freshDepthWidth,
                                        depthHeight = freshDepthHeight,
                                        depthIntrinsics = depthIntr,
                                        cameraPose = cameraPose,
                                    )
                                } else {
                                    null
                                }

                                val snapshotFrames = synchronized(stateLock) {
                                    val copy = ArrayList(segmentFrames)
                                    copy.add(frameRecord)
                                    copy
                                }
                                val depthSoFar = synchronized(stateLock) {
                                    segmentDepthRecords.size + if (depthRec != null) 1 else 0
                                }

                                val enqueued = writerPipeline.tryEnqueueFrame(
                                    WriterCommand.SaveFrame(
                                        segmentDirs = segDirs,
                                        frameRecord = frameRecord,
                                        nv21Bytes = nv21,
                                        imageWidth = imgW,
                                        imageHeight = imgH,
                                        depthRecord = depthRec,
                                        depthMm = freshDepthMm,
                                        confidenceBytes = freshConfidence,
                                        currentSegmentFramesSnapshot = snapshotFrames,
                                        depthModeName = if (isDepthSupported) "AUTOMATIC_RAW_DEPTH" else "FEATURE_POINTS_FALLBACK",
                                        settings = settings,
                                        createdIsoUtc = activeSegmentCreatedUtc,
                                        totalDepthSavedSoFar = depthSoFar,
                                    )
                                )
                                if (enqueued) {
                                    synchronized(stateLock) {
                                        segmentFrames.add(frameRecord)
                                        if (depthRec != null) {
                                            segmentDepthRecords.add(depthRec)
                                            totalDepthAcrossScan++
                                        }
                                        totalPhotosAcrossScan++
                                        lastCapturedPose = cameraPose
                                    }
                                    capturedPhotoNumber = nextFrameNum
                                    capturedNv21ForColor = nv21
                                    capturedWidthForColor = imgW
                                    capturedHeightForColor = imgH
                                } else {
                                    // Bounded background queue is full: ask user to slow down!
                                    lastSlowDownTimeMs = nowMs
                                }
                            }
                        }
                    }
                } catch (_: NotYetAvailableException) {
                } catch (_: Exception) {
                }
            }

            // Update sparse 10 cm voxel map using ONLY NEW depth frames (or feature points fallback)
            if (isDepthSupported) {
                if (freshDepthMm != null && freshConfidence != null) {
                    val depthIntr = cpuIntrinsics.scaledTo(freshDepthWidth, freshDepthHeight)
                    voxelMap.integrateRawDepth(
                        depthMm = freshDepthMm!!,
                        confidence = freshConfidence!!,
                        depthWidth = freshDepthWidth,
                        depthHeight = freshDepthHeight,
                        depthIntrinsics = depthIntr,
                        cameraPose = cameraPose,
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
        val prevSnapshot = synchronized(stateLock) {
            val scanDir = activeScanDir ?: return
            val prevSegDirs = activeSegmentDirs
            val corrected = if (prevSegDirs != null && segmentFrames.isNotEmpty()) {
                FinalizeSnapshot(
                    segDirs = prevSegDirs,
                    correctedFrames = anchorManager.computeCorrectedFrames(segmentFrames.toList()),
                    depthRecords = segmentDepthRecords.toList(),
                    intrinsics = lastIntrinsics,
                    plyVertices = voxelMap.exportPlyVertices(),
                    createdUtc = activeSegmentCreatedUtc,
                    imageWidth = selectedCpuWidth.coerceAtLeast(lastIntrinsics.width),
                    imageHeight = selectedCpuHeight.coerceAtLeast(lastIntrinsics.height),
                )
            } else {
                null
            }

            val newSegIndex = activeSegmentIndex + 1
            val newSegDirs = storageManager.createSegmentFolder(scanDir, newSegIndex)
                ?: return

            anchorManager.detachAll()
            voxelMap.clear()
            pathPoints.clear()
            pins.clear()
            segmentFrames.clear()
            segmentDepthRecords.clear()

            activeSegmentIndex = newSegIndex
            activeSegmentDirs = newSegDirs
            activeSegmentCreatedUtc = CaptureWriterPipeline.nowIsoUtc()
            lastCapturedPose = null
            lastKnownVoxelCount = 0
            lastVoxelGrowthMs = SystemClock.elapsedRealtime()
            prevSnapshotPair(corrected, newSegIndex)
        }

        val (toFinalize, newSegIndex) = prevSnapshot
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

    private fun publishHudUpdate(nowMs: Long, tracking: TrackingState, isGoodTracking: Boolean) {
        val warnings = mutableListOf<String>()
        val recState = _hudState.value.recordingState

        if (!isGoodTracking && recState != RecordingState.IDLE) {
            warnings.add("Tracking lost, go back to where you were")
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
        if (nowMs - lastTooDarkTimeMs < 2_200L) {
            warnings.add("Too dark")
        }

        // Pixel 8 Pro stereo-from-motion hint when map isn't filling in
        val mapStalled = isGoodTracking &&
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
            !isGoodTracking &&
            trackingLostSinceMs > 0L &&
            (nowMs - trackingLostSinceMs >= 3_500L) &&
            synchronized(stateLock) { segmentFrames.isNotEmpty() }

        _hudState.update {
            it.copy(
                trackingState = tracking.name,
                isTrackingGood = isGoodTracking,
                photoCount = totalPhotosAcrossScan,
                depthCount = totalDepthAcrossScan,
                skippedBlurCount = skippedBlurs,
                elapsedMs = elapsed,
                freeStorageBytes = latestHealth.freeStorageBytes,
                activeWarnings = warnings,
                showNewSegmentPrompt = showSplitPrompt,
            )
        }
    }

    private fun refreshTopDownMap(force: Boolean) {
        if (!force && _hudState.value.arSupportStatus != ArCoreSupportStatus.SUPPORTED) return
        val (pathCopy, pinsCopy) = synchronized(stateLock) {
            pathPoints.toList() to pins.toList()
        }
        val snapshot = voxelMap.buildTopDownSnapshot(
            settings = currentSettings,
            pathPoints = pathCopy,
            cameraPose = lastKnownCameraPose,
            pins = pinsCopy,
        )
        _hudState.update { it.copy(mapSnapshot = snapshot) }
    }

    private data class FinalizeSnapshot(
        val segDirs: SegmentDirs,
        val correctedFrames: List<CapturedFrameRecord>,
        val depthRecords: List<DepthFrameRecord>,
        val intrinsics: CameraIntrinsicsData,
        val plyVertices: List<com.example.export.PlyVertex>,
        val createdUtc: String,
        val imageWidth: Int,
        val imageHeight: Int,
    )

    companion object {
        private const val TRACKING_LOSS_SEGMENT_TIMEOUT_MS = 8_000L
    }
}
