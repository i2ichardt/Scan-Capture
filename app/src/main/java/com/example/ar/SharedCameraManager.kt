package com.example.ar

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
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
import androidx.core.content.ContextCompat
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
    private var openGeneration: Long = 0L
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var sharedCamera: SharedCamera? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null

    private var supportsEdgeModeOff: Boolean = false
    private var supportsContrastTonemap: Boolean = false
    private var supportsVideoStabOff: Boolean = false
    private var supportsOpticalStabOff: Boolean = false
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
        val gen: Long
        synchronized(lock) {
            if (isOpeningOrOpen) return
            isOpeningOrOpen = true
            isStreaming = false
            openGeneration++
            gen = openGeneration
        }

        val hasCameraPerm = try {
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!hasCameraPerm) {
            failAndClose("Camera permission not granted", gen)
            return
        }

        try {
            val thread = HandlerThread("ScanCapture-Camera2").also { it.start() }
            val handler = Handler(thread.looper)
            val stillCurrent = synchronized(lock) {
                if (gen != openGeneration) {
                    false
                } else {
                    backgroundThread = thread
                    backgroundHandler = handler
                    true
                }
            }
            if (!stillCurrent) {
                try {
                    thread.quitSafely()
                } catch (_: Throwable) {
                }
                return
            }

            val sc = arSession.sharedCamera
            val cameraId = arSession.cameraConfig.cameraId
            val cameraManager = context.getSystemService(CameraManager::class.java)
            if (cameraManager == null) {
                failAndClose("CameraManager unavailable", gen)
                return
            }

            // Probe Camera2 hardware support for EDGE_MODE_OFF, fixed tonemap, and disabling EIS/OIS
            try {
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                supportsEdgeModeOff = edgeModes?.contains(CaptureRequest.EDGE_MODE_OFF) == true
                val tonemapModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
                supportsContrastTonemap =
                    tonemapModes?.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) == true
                val videoStabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                supportsVideoStabOff =
                    videoStabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                supportsOpticalStabOff =
                    oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true
            } catch (_: Throwable) {
                supportsEdgeModeOff = false
                supportsContrastTonemap = false
                supportsVideoStabOff = false
                supportsOpticalStabOff = false
            }

            val registered = synchronized(lock) {
                if (gen != openGeneration) {
                    false
                } else {
                    sharedCamera = sc
                    true
                }
            }
            if (!registered) return

            // Register empty app surfaces list (ARCore delivers full-res CPU images via frame.acquireCameraImage)
            sc.setAppSurfaces(cameraId, emptyList())

            val wrappedDeviceCallback = sc.createARDeviceStateCallback(
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        val active = synchronized(lock) {
                            if (gen != openGeneration) {
                                false
                            } else {
                                cameraDevice = camera
                                true
                            }
                        }
                        if (!active) {
                            try {
                                camera.close()
                            } catch (_: Throwable) {
                            }
                            return
                        }
                        createCaptureSessionInternal(camera, sc, handler, gen)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        val active = synchronized(lock) { gen == openGeneration }
                        if (!active) {
                            try {
                                camera.close()
                            } catch (_: Throwable) {
                            }
                            return
                        }
                        close()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        val active = synchronized(lock) { gen == openGeneration }
                        if (!active) {
                            try {
                                camera.close()
                            } catch (_: Throwable) {
                            }
                            return
                        }
                        failAndClose("Camera2 device error ($error)", gen)
                    }
                },
                handler,
            )

            cameraManager.openCamera(cameraId, wrappedDeviceCallback, handler)
        } catch (t: Throwable) {
            failAndClose(t.message ?: "Unable to open Shared Camera", gen)
        }
    }

    private fun isGenerationCurrent(gen: Long): Boolean = synchronized(lock) {
        gen == openGeneration && isOpeningOrOpen
    }

    private fun createCaptureSessionInternal(
        camera: CameraDevice,
        sc: SharedCamera,
        handler: Handler,
        gen: Long,
    ) {
        if (!isGenerationCurrent(gen)) return
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            val arSurfaces = sc.arCoreSurfaces
            if (arSurfaces.isEmpty()) {
                failAndClose("ARCore returned no Shared Camera surfaces", gen)
                return
            }
            for (surface in arSurfaces) {
                builder.addTarget(surface)
            }
            applyPhotogrammetryCaptureControls(builder, lockAeAwb = false)

            val stored = synchronized(lock) {
                if (gen != openGeneration) {
                    false
                } else {
                    previewBuilder = builder
                    true
                }
            }
            if (!stored) return

            val wrappedSessionCallback = sc.createARSessionStateCallback(
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        val active = synchronized(lock) {
                            if (gen != openGeneration || !isOpeningOrOpen) {
                                false
                            } else {
                                captureSession = session
                                true
                            }
                        }
                        if (!active) {
                            try {
                                session.close()
                            } catch (_: Throwable) {
                            }
                            return
                        }
                        try {
                            session.setRepeatingRequest(builder.build(), captureCallback, handler)
                            val stillActive = synchronized(lock) {
                                if (gen != openGeneration || !isOpeningOrOpen) {
                                    false
                                } else {
                                    isStreaming = true
                                    lockState = ExposureLockState.SETTLING
                                    true
                                }
                            }
                            if (!stillActive) return
                            onLockStateChanged(ExposureLockState.SETTLING)
                            onCameraStreaming()
                        } catch (t: Throwable) {
                            failAndClose("Failed starting Camera2 repeating request: ${t.message}", gen)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        failAndClose("Camera2 capture session configuration failed", gen)
                    }
                },
                handler,
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputs = arSurfaces.map { OutputConfiguration(it) }
                val executor = Executor { cmd ->
                    try {
                        if (isGenerationCurrent(gen)) {
                            handler.post(cmd)
                        }
                    } catch (_: Throwable) {
                    }
                }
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
        } catch (t: Throwable) {
            failAndClose("Shared Camera session error: ${t.message}", gen)
        }
    }

    /**
     * Unlocks AE & AWB for [settleDurationMs] (~2 s) so exposure and white balance settle,
     * then locks both CONTROL_AE_LOCK and CONTROL_AWB_LOCK for the remainder of the scan.
     */
    fun settleThenLockExposure(settleDurationMs: Long = SETTLE_DURATION_MS) {
        val (handler, gen) = synchronized(lock) {
            if (!isOpeningOrOpen) return
            (backgroundHandler ?: return) to openGeneration
        }
        try {
            handler.post {
                if (!isGenerationCurrent(gen)) return@post
                cancelPendingLockOnHandler(handler)
                applyLockFlagOnHandler(lockAeAwb = false, handler = handler, gen = gen)
                lockState = ExposureLockState.SETTLING
                onLockStateChanged(ExposureLockState.SETTLING)

                val lockTask = Runnable {
                    if (!isGenerationCurrent(gen)) return@Runnable
                    applyLockFlagOnHandler(lockAeAwb = true, handler = handler, gen = gen)
                    lockState = ExposureLockState.LOCKED
                    onLockStateChanged(ExposureLockState.LOCKED)
                }
                val scheduled = synchronized(lock) {
                    if (gen != openGeneration || !isOpeningOrOpen) {
                        false
                    } else {
                        pendingLockRunnable = lockTask
                        true
                    }
                }
                if (scheduled) {
                    try {
                        handler.postDelayed(lockTask, settleDurationMs)
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Releases AE/AWB lock when idle (not recording) so preview adapts naturally before next scan.
     */
    fun unlockForIdlePreview() {
        val (handler, gen) = synchronized(lock) {
            if (!isOpeningOrOpen) return
            (backgroundHandler ?: return) to openGeneration
        }
        try {
            handler.post {
                if (!isGenerationCurrent(gen)) return@post
                cancelPendingLockOnHandler(handler)
                applyLockFlagOnHandler(lockAeAwb = false, handler = handler, gen = gen)
                lockState = ExposureLockState.SETTLING
                onLockStateChanged(ExposureLockState.SETTLING)
            }
        } catch (_: Throwable) {
        }
    }

    private fun cancelPendingLockOnHandler(handler: Handler) {
        val existing = synchronized(lock) {
            val r = pendingLockRunnable
            pendingLockRunnable = null
            r
        }
        if (existing != null) {
            try {
                handler.removeCallbacks(existing)
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyLockFlagOnHandler(lockAeAwb: Boolean, handler: Handler, gen: Long) {
        val (session, builder) = synchronized(lock) {
            if (gen != openGeneration || !isOpeningOrOpen) return
            (captureSession ?: return) to (previewBuilder ?: return)
        }
        try {
            applyPhotogrammetryCaptureControls(builder, lockAeAwb)
            session.setRepeatingRequest(builder.build(), captureCallback, handler)
        } catch (_: Throwable) {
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

        if (supportsVideoStabOff) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
        }
        if (supportsOpticalStabOff) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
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
            try {
                val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                if (expNs != null && expNs > 0L) {
                    latestExposureTimeNs = expNs
                }
                if (iso != null && iso > 0) {
                    latestIso = iso
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun failAndClose(reason: String, gen: Long) {
        val shouldNotify = synchronized(lock) { gen == openGeneration }
        if (!shouldNotify) return
        close()
        try {
            onFallbackRequired(reason)
        } catch (_: Throwable) {
        }
    }

    fun close() {
        val sessionToClose: CameraCaptureSession?
        val deviceToClose: CameraDevice?
        val threadToStop: HandlerThread?
        val handlerToClear: Handler?
        val pendingTask: Runnable?

        synchronized(lock) {
            openGeneration++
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
            try {
                handlerToClear.removeCallbacks(pendingTask)
            } catch (_: Throwable) {
            }
        }
        try {
            sessionToClose?.stopRepeating()
        } catch (_: Throwable) {
        }
        try {
            sessionToClose?.close()
        } catch (_: Throwable) {
        }
        try {
            deviceToClose?.close()
        } catch (_: Throwable) {
        }
        try {
            threadToStop?.quitSafely()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val SETTLE_DURATION_MS = 2_000L
    }
}
