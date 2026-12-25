package com.example.ar

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import java.util.concurrent.Executor
import kotlin.math.pow

enum class ExposureLockState {
    OFF_STANDARD_ARCORE,
    SETTLING,
    LOCKED,
}

/**
 * Manages ARCore's Shared Camera mode via Camera2 so photogrammetry scans can:
 * - Let AE & AWB settle for ~2 seconds at scan start (or after tapping "Re-meter"),
 *   then lock both with CONTROL_AE_LOCK and CONTROL_AWB_LOCK for consistent stops across photos.
 * - Disable extra edge sharpening (EDGE_MODE_OFF) where supported.
 * - Apply a fixed sRGB tone curve (TONEMAP_MODE_CONTRAST_CURVE) where supported.
 * - Record exact SENSOR_EXPOSURE_TIME (ns) and SENSOR_SENSITIVITY (ISO) from every CaptureResult.
 * - Report errors cleanly so ArCaptureController can fall back to standard ARCore mode.
 */
class SharedCameraManager(
    private val context: Context,
    private val onCameraStreaming: () -> Unit,
    private val onLockStateChanged: (ExposureLockState) -> Unit,
    private val onFallbackRequired: (reason: String) -> Unit,
) {
    private val lock = Any()
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var sharedCamera: SharedCamera? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null

    private var supportsEdgeModeOff: Boolean = false
    private var supportsContrastTonemap: Boolean = false
    private var isOpeningOrOpen: Boolean = false

    @Volatile
    var isStreaming: Boolean = false
        private set

    @Volatile
    var lockState: ExposureLockState = ExposureLockState.SETTLING
        private set

    @Volatile
    var latestExposureTimeNs: Long? = null
        private set

    @Volatile
    var latestIso: Int? = null
        private set

    private var pendingLockRunnable: Runnable? = null

    private val fixedSrgbTonemapCurve: TonemapCurve by lazy {
        // 17-point monotonic sRGB gamma curve (input -> output)
        val pts = FloatArray(17 * 2)
        for (i in 0..16) {
            val x = i / 16.0f
            val y = if (x <= 0.0031308f) {
                12.92f * x
            } else {
                (1.055 * x.toDouble().pow(1.0 / 2.4) - 0.055).toFloat().coerceIn(0f, 1f)
            }
            pts[i * 2] = x
            pts[i * 2 + 1] = y
        }
        TonemapCurve(pts, pts, pts)
    }

    @SuppressLint("MissingPermission")
    fun open(arSession: Session) {
        synchronized(lock) {
            if (isOpeningOrOpen) return
            isOpeningOrOpen = true
            isStreaming = false
        }

        try {
            val thread = HandlerThread("ScanCapture-Camera2").also { it.start() }
            val handler = Handler(thread.looper)
            synchronized(lock) {
                backgroundThread = thread
                backgroundHandler = handler
            }

            val sc = arSession.sharedCamera
            val cameraId = arSession.cameraConfig.cameraId
            val cameraManager = context.getSystemService(CameraManager::class.java)
            if (cameraManager == null) {
                failAndClose("CameraManager unavailable")
                return
            }

            // Probe Camera2 hardware support for EDGE_MODE_OFF & fixed TONEMAP_MODE_CONTRAST_CURVE
            try {
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                supportsEdgeModeOff = edgeModes?.contains(CaptureRequest.EDGE_MODE_OFF) == true
                val tonemapModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
                supportsContrastTonemap =
                    tonemapModes?.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) == true
            } catch (_: Exception) {
                supportsEdgeModeOff = false
                supportsContrastTonemap = false
            }

            synchronized(lock) {
                sharedCamera = sc
            }

            // Register empty app surfaces list (ARCore delivers full-res CPU images via frame.acquireCameraImage)
            sc.setAppSurfaces(cameraId, emptyList())

            val wrappedDeviceCallback = sc.createARDeviceStateCallback(
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(lock) {
                            cameraDevice = camera
                        }
                        createCaptureSessionInternal(camera, sc, handler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        close()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        failAndClose("Camera2 device error ($error)")
                    }
                },
                handler,
            )

            cameraManager.openCamera(cameraId, wrappedDeviceCallback, handler)
        } catch (e: Exception) {
            failAndClose(e.message ?: "Unable to open Shared Camera")
        }
    }

    private fun createCaptureSessionInternal(
        camera: CameraDevice,
        sc: SharedCamera,
        handler: Handler,
    ) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            val arSurfaces = sc.arCoreSurfaces
            if (arSurfaces.isEmpty()) {
                failAndClose("ARCore returned no Shared Camera surfaces")
                return
            }
            for (surface in arSurfaces) {
                builder.addTarget(surface)
            }
            applyPhotogrammetryCaptureControls(builder, lockAeAwb = false)

            synchronized(lock) {
                previewBuilder = builder
            }

            val wrappedSessionCallback = sc.createARSessionStateCallback(
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(lock) {
                            captureSession = session
                        }
                        try {
                            session.setRepeatingRequest(builder.build(), captureCallback, handler)
                            isStreaming = true
                            lockState = ExposureLockState.SETTLING
                            onLockStateChanged(ExposureLockState.SETTLING)
                            onCameraStreaming()
                        } catch (e: Exception) {
                            failAndClose("Failed starting Camera2 repeating request: ${e.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        failAndClose("Camera2 capture session configuration failed")
                    }
                },
                handler,
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputs = arSurfaces.map { OutputConfiguration(it) }
                val executor = Executor { cmd -> handler.post(cmd) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    executor,
                    wrappedSessionCallback,
                )
                camera.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(arSurfaces, wrappedSessionCallback, handler)
            }
        } catch (e: Exception) {
            failAndClose("Shared Camera session error: ${e.message}")
        }
    }

    /**
     * Unlocks AE & AWB for [settleDurationMs] (~2 s) so exposure and white balance settle,
     * then locks both CONTROL_AE_LOCK and CONTROL_AWB_LOCK for the remainder of the scan.
     */
    fun settleThenLockExposure(settleDurationMs: Long = SETTLE_DURATION_MS) {
        val handler = synchronized(lock) { backgroundHandler } ?: return
        handler.post {
            cancelPendingLockOnHandler(handler)
            applyLockFlagOnHandler(lockAeAwb = false, handler = handler)
            lockState = ExposureLockState.SETTLING
            onLockStateChanged(ExposureLockState.SETTLING)

            val lockTask = Runnable {
                applyLockFlagOnHandler(lockAeAwb = true, handler = handler)
                lockState = ExposureLockState.LOCKED
                onLockStateChanged(ExposureLockState.LOCKED)
            }
            synchronized(lock) {
                pendingLockRunnable = lockTask
            }
            handler.postDelayed(lockTask, settleDurationMs)
        }
    }

    /**
     * Releases AE/AWB lock when idle (not recording) so preview adapts naturally before next scan.
     */
    fun unlockForIdlePreview() {
        val handler = synchronized(lock) { backgroundHandler } ?: return
        handler.post {
            cancelPendingLockOnHandler(handler)
            applyLockFlagOnHandler(lockAeAwb = false, handler = handler)
            lockState = ExposureLockState.SETTLING
            onLockStateChanged(ExposureLockState.SETTLING)
        }
    }

    private fun cancelPendingLockOnHandler(handler: Handler) {
        val existing = synchronized(lock) {
            val r = pendingLockRunnable
            pendingLockRunnable = null
            r
        }
        if (existing != null) {
            handler.removeCallbacks(existing)
        }
    }

    private fun applyLockFlagOnHandler(lockAeAwb: Boolean, handler: Handler) {
        val session = synchronized(lock) { captureSession } ?: return
        val builder = synchronized(lock) { previewBuilder } ?: return
        try {
            applyPhotogrammetryCaptureControls(builder, lockAeAwb)
            session.setRepeatingRequest(builder.build(), captureCallback, handler)
        } catch (_: Exception) {
        }
    }

    private fun applyPhotogrammetryCaptureControls(
        builder: CaptureRequest.Builder,
        lockAeAwb: Boolean,
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AE_LOCK, lockAeAwb)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, lockAeAwb)

        if (supportsEdgeModeOff) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        }
        if (supportsContrastTonemap) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, fixedSrgbTonemapCurve)
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            if (expNs != null && expNs > 0L) {
                latestExposureTimeNs = expNs
            }
            if (iso != null && iso > 0) {
                latestIso = iso
            }
        }
    }

    private fun failAndClose(reason: String) {
        close()
        onFallbackRequired(reason)
    }

    fun close() {
        val sessionToClose: CameraCaptureSession?
        val deviceToClose: CameraDevice?
        val threadToStop: HandlerThread?
        val handlerToClear: Handler?
        val pendingTask: Runnable?

        synchronized(lock) {
            isStreaming = false
            isOpeningOrOpen = false
            sessionToClose = captureSession
            deviceToClose = cameraDevice
            threadToStop = backgroundThread
            handlerToClear = backgroundHandler
            pendingTask = pendingLockRunnable
            captureSession = null
            cameraDevice = null
            previewBuilder = null
            sharedCamera = null
            backgroundThread = null
            backgroundHandler = null
            pendingLockRunnable = null
        }

        if (handlerToClear != null && pendingTask != null) {
            handlerToClear.removeCallbacks(pendingTask)
        }
        try {
            sessionToClose?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            sessionToClose?.close()
        } catch (_: Exception) {
        }
        try {
            deviceToClose?.close()
        } catch (_: Exception) {
        }
        try {
            threadToStop?.quitSafely()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val SETTLE_DURATION_MS = 2_000L
    }
}
