package com.example.ar

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.example.data.ScanSettings
import com.example.mapping.MapPin
import com.example.mapping.SparseVoxelMap
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * OpenGL ES 3.0 renderer drawing:
 * 1. Full-screen live ARCore camera feed (exact landscape alignment via transformCoordinates2d)
 * 2. Depth-only solid voxel cube pre-pass (hides far scanned surfaces behind nearer scanned surfaces
 *    even when live depth is missing)
 * 3. GPU-instanced constant real-world-size flat surface patches with:
 *    - Live ARCore depth occlusion test on the GPU (frame.acquireDepthImage16Bits(), mm)
 *    - >100° average-view-direction backface culling (skipped for many-direction voxels)
 *    - Configurable max overlay distance (default 8 m) with 2 m smooth fade-out
 *    - 3 overlay modes: Visible only, Needs work (Red+Yellow only), Off
 * 4. World-locked "Come back here" pin beacons
 *
 * The overlay is rendered purely to the screen GLSurfaceView; saved photos come strictly
 * from frame.acquireCameraImage() so the overlay never appears in saved photos.
 */
class ArCoreGlRenderer(
    private val context: Context,
    private val voxelMap: SparseVoxelMap,
    private val onSurfaceTextureReady: (textureId: Int) -> Unit,
    private val onArFrameUpdate: (session: Session, frame: Frame) -> Unit,
    /**
     * Runs the given block with the active ARCore session while holding the controller's
     * session lock, so the session cannot be paused/closed/replaced in the middle of a frame.
     * The block is not called when no session is ready.
     */
    private val withSession: (block: (Session) -> Unit) -> Unit,
    private val getSettings: () -> ScanSettings,
    private val getOverlayMode: () -> OverlayMode,
    private val getPins: () -> List<MapPin>,
) : GLSurfaceView.Renderer {

    private var cameraTextureId: Int = -1
    private var depthTextureId: Int = -1
    private var depthTextureWidth: Int = 0
    private var depthTextureHeight: Int = 0
    private var lastDepthTimestampNs: Long = -1L
    private var compactDepthBuffer: ByteBuffer? = null

    private var viewportWidth: Int = 1
    private var viewportHeight: Int = 1
    private var displayGeometryDirty: Boolean = true

    // Camera background quad (ESSL 1.00 for universal OES support)
    private var bgProgram: Int = 0
    private var bgPosAttrib: Int = 0
    private var bgTexAttrib: Int = 0
    private var bgTexUniform: Int = 0
    private val quadCoords: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, -1f, 1f, 1f, -1f, 1f, 1f)
    )
    private val quadTexCoords: FloatBuffer = createFloatBuffer(FloatArray(8))
    private var texCoordsInitialized: Boolean = false

    // Pass 1: Depth-only solid voxel cubes (ESSL 3.00 instanced)
    private var cubeDepthProgram: Int = 0
    private var cubeMvpUniform: Int = 0
    private var cubeCameraPosUniform: Int = 0
    private var cubeMaxDistUniform: Int = 0

    // Pass 2: Flat surface patches with GPU depth occlusion + backface cull + distance fade
    private var patchProgram: Int = 0
    private var patchMvpUniform: Int = 0
    private var patchViewUniform: Int = 0
    private var patchCameraPosUniform: Int = 0
    private var patchMaxDistUniform: Int = 0
    private var patchHideGreenUniform: Int = 0
    private var patchHasDepthUniform: Int = 0
    private var patchDepthTexUniform: Int = 0
    private var patchUvOriginUniform: Int = 0
    private var patchUvAxisXUniform: Int = 0
    private var patchUvAxisYUniform: Int = 0

    // Pin beacons program (ESSL 1.00)
    private var pinProgram: Int = 0
    private var pinPosAttrib: Int = 0
    private var pinColorAttrib: Int = 0
    private var pinMvpUniform: Int = 0
    private var pinMvUniform: Int = 0
    private var pinPointScaleUniform: Int = 0

    // GPU Vertex Buffer Objects
    private var cubeVboId: Int = 0
    private var patchVboId: Int = 0
    private var instanceVboId: Int = 0
    private var instanceVboCapacityBytes: Int = 0

    // Cached instance data rebuilt & uploaded only when voxel map version or green thresholds change
    private var cachedMapVersion: Long = -1L
    private var cachedGreenPhotos: Int = -1
    private var cachedGreenDirs: Int = -1
    private var cachedGreenDist: Float = -1f
    private var cachedInstanceBuffer: FloatBuffer? = null
    private var cachedVoxelCount: Int = 0
    private var instanceScratch: FloatArray? = null
    private var lastInstanceSyncMs: Long = 0L

    private var cachedDisplay: Display? = null
    private var lastDisplayRotation: Int = -1
    private var depthRowScratch: ByteArray? = null

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.04f, 0.06f, 0.09f, 1.0f)

        // 1. External OES camera texture
        val textures = IntArray(2)
        GLES30.glGenTextures(2, textures, 0)
        cameraTextureId = textures[0]
        depthTextureId = textures[1]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        // 2. Live ARCore 16-bit depth texture (GL_RG8: R = low byte, G = high byte in mm)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        // 3. Compile shader programs
        bgProgram = buildProgram(BG_VERTEX_SHADER, BG_FRAGMENT_SHADER)
        bgPosAttrib = GLES30.glGetAttribLocation(bgProgram, "a_Position")
        bgTexAttrib = GLES30.glGetAttribLocation(bgProgram, "a_TexCoord")
        bgTexUniform = GLES30.glGetUniformLocation(bgProgram, "u_Texture")

        cubeDepthProgram = buildProgram(CUBE_DEPTH_VERTEX_SHADER, CUBE_DEPTH_FRAGMENT_SHADER)
        cubeMvpUniform = GLES30.glGetUniformLocation(cubeDepthProgram, "u_MvpMatrix")
        cubeCameraPosUniform = GLES30.glGetUniformLocation(cubeDepthProgram, "u_CameraPos")
        cubeMaxDistUniform = GLES30.glGetUniformLocation(cubeDepthProgram, "u_MaxOverlayDist")

        patchProgram = buildProgram(PATCH_VERTEX_SHADER, PATCH_FRAGMENT_SHADER)
        patchMvpUniform = GLES30.glGetUniformLocation(patchProgram, "u_MvpMatrix")
        patchViewUniform = GLES30.glGetUniformLocation(patchProgram, "u_ViewMatrix")
        patchCameraPosUniform = GLES30.glGetUniformLocation(patchProgram, "u_CameraPos")
        patchMaxDistUniform = GLES30.glGetUniformLocation(patchProgram, "u_MaxOverlayDist")
        patchHideGreenUniform = GLES30.glGetUniformLocation(patchProgram, "u_HideGreen")
        patchHasDepthUniform = GLES30.glGetUniformLocation(patchProgram, "u_HasDepth")
        patchDepthTexUniform = GLES30.glGetUniformLocation(patchProgram, "u_DepthTexture")
        patchUvOriginUniform = GLES30.glGetUniformLocation(patchProgram, "u_UvOrigin")
        patchUvAxisXUniform = GLES30.glGetUniformLocation(patchProgram, "u_UvAxisX")
        patchUvAxisYUniform = GLES30.glGetUniformLocation(patchProgram, "u_UvAxisY")

        pinProgram = buildProgram(PIN_VERTEX_SHADER, PIN_FRAGMENT_SHADER)
        pinPosAttrib = GLES30.glGetAttribLocation(pinProgram, "a_Position")
        pinColorAttrib = GLES30.glGetAttribLocation(pinProgram, "a_Color")
        pinMvpUniform = GLES30.glGetUniformLocation(pinProgram, "u_MvpMatrix")
        pinMvUniform = GLES30.glGetUniformLocation(pinProgram, "u_MvMatrix")
        pinPointScaleUniform = GLES30.glGetUniformLocation(pinProgram, "u_PointScale")

        // 4. Create static GPU VBOs for unit cube, unit quad patch, and dynamic voxel instances
        val vbos = IntArray(3)
        GLES30.glGenBuffers(3, vbos, 0)
        cubeVboId = vbos[0]
        patchVboId = vbos[1]
        instanceVboId = vbos[2]
        instanceVboCapacityBytes = 0
        cachedMapVersion = -1L
        lastInstanceSyncMs = 0L
        depthTextureWidth = 0
        depthTextureHeight = 0
        lastDepthTimestampNs = -1L

        val cubeBuf = createFloatBuffer(UNIT_CUBE_VERTICES)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, cubeVboId)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            UNIT_CUBE_VERTICES.size * 4,
            cubeBuf,
            GLES30.GL_STATIC_DRAW,
        )

        val patchBuf = createFloatBuffer(UNIT_QUAD_VERTICES)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, patchVboId)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            UNIT_QUAD_VERTICES.size * 4,
            patchBuf,
            GLES30.GL_STATIC_DRAW,
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        onSurfaceTextureReady(cameraTextureId)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        displayGeometryDirty = true
        texCoordsInitialized = false
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        withSession { session -> drawFrameWithSession(session) }
    }

    private fun drawFrameWithSession(session: Session) {
        try {
            // The activity is sensorLandscape: flipping the phone 180° changes the display
            // rotation WITHOUT a surface size change, so onSurfaceChanged never fires. Check the
            // rotation every frame or the camera image ends up upside down after a flip.
            var display = cachedDisplay
            if (display == null) {
                display = context.getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
                cachedDisplay = display
            }
            val rotation = display?.rotation ?: Surface.ROTATION_0
            if (displayGeometryDirty || rotation != lastDisplayRotation) {
                session.setDisplayGeometry(rotation, viewportWidth, viewportHeight)
                lastDisplayRotation = rotation
                displayGeometryDirty = false
            }

            session.setCameraTextureName(cameraTextureId)
            val frame = session.update()
            val camera = frame.camera

            // 1. Draw live ARCore camera feed full-screen & update NDC->Texture UVs
            drawCameraBackground(frame)

            // 2. Run capture + live voxel map integration on this ARCore frame
            onArFrameUpdate(session, frame)

            // 3. Draw occluded world-locked flat surface patches & pins
            val overlayMode = getOverlayMode()
            if (overlayMode != OverlayMode.OFF && camera.trackingState == TrackingState.TRACKING) {
                // Acquire & upload live ARCore depth image (in mm) and release it EVERY frame
                var hasLiveDepth = false
                try {
                    frame.acquireDepthImage16Bits().use { depthImg ->
                        uploadLiveDepthTexture(depthImg)
                        hasLiveDepth = depthTextureWidth > 0 && depthTextureHeight > 0
                    }
                } catch (_: NotYetAvailableException) {
                    hasLiveDepth = false
                } catch (_: Throwable) {
                    hasLiveDepth = false
                }

                camera.getViewMatrix(viewMatrix, 0)
                camera.getProjectionMatrix(projMatrix, 0, 0.1f, 60.0f)
                Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)

                val camPose = camera.pose
                val camX = camPose.tx()
                val camY = camPose.ty()
                val camZ = camPose.tz()

                drawOccludedVoxelOverlay(
                    overlayMode = overlayMode,
                    settings = getSettings(),
                    hasLiveDepth = hasLiveDepth,
                    camX = camX,
                    camY = camY,
                    camZ = camZ,
                )
                drawPinBeacons(getPins())
            }
        } catch (_: Throwable) {
            // Protect GL thread from transient ARCore pause/lifecycle exceptions
        }
    }

    private fun drawCameraBackground(frame: Frame) {
        if (frame.hasDisplayGeometryChanged() || !texCoordsInitialized) {
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                quadCoords,
                Coordinates2d.TEXTURE_NORMALIZED,
                quadTexCoords,
            )
            texCoordsInitialized = true
        }

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(bgProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES30.glUniform1i(bgTexUniform, 0)

        quadCoords.position(0)
        GLES30.glVertexAttribPointer(bgPosAttrib, 2, GLES30.GL_FLOAT, false, 0, quadCoords)
        GLES30.glEnableVertexAttribArray(bgPosAttrib)

        quadTexCoords.position(0)
        GLES30.glVertexAttribPointer(bgTexAttrib, 2, GLES30.GL_FLOAT, false, 0, quadTexCoords)
        GLES30.glEnableVertexAttribArray(bgTexAttrib)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(bgPosAttrib)
        GLES30.glDisableVertexAttribArray(bgTexAttrib)
        GLES30.glDepthMask(true)
    }

    /**
     * Uploads ARCore's 16-bit depth image (millimeters, little-endian) into an RG8 GPU texture
     * so the fragment shader reconstructs exact millimeters per pixel with zero CPU conversion.
     */
    private fun uploadLiveDepthTexture(depthImg: Image) {
        val ts = depthImg.timestamp
        if (ts == lastDepthTimestampNs && depthTextureWidth > 0 && depthTextureHeight > 0) {
            return
        }
        val width = depthImg.width
        val height = depthImg.height
        if (width <= 0 || height <= 0) return

        val plane = depthImg.planes[0]
        val srcBuf = plane.buffer
        val rowStride = plane.rowStride
        val rowBytes = width * 2

        val uploadBuf: ByteBuffer = if (rowStride == rowBytes) {
            srcBuf.rewind()
            srcBuf
        } else {
            val needed = rowBytes * height
            var dst = compactDepthBuffer
            if (dst == null || dst.capacity() < needed) {
                dst = ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder())
                compactDepthBuffer = dst
            }
            dst.clear()
            var rowScratch = depthRowScratch
            if (rowScratch == null || rowScratch.size < rowBytes) {
                rowScratch = ByteArray(rowBytes)
                depthRowScratch = rowScratch
            }
            for (y in 0 until height) {
                srcBuf.position(y * rowStride)
                srcBuf.get(rowScratch, 0, rowBytes)
                dst.put(rowScratch, 0, rowBytes)
            }
            dst.flip()
            dst
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTextureId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        if (width != depthTextureWidth || height != depthTextureHeight) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RG8,
                width,
                height,
                0,
                GLES30.GL_RG,
                GLES30.GL_UNSIGNED_BYTE,
                uploadBuf,
            )
            depthTextureWidth = width
            depthTextureHeight = height
        } else {
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                0,
                0,
                width,
                height,
                GLES30.GL_RG,
                GLES30.GL_UNSIGNED_BYTE,
                uploadBuf,
            )
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        lastDepthTimestampNs = ts
    }

    private fun syncInstanceVboIfNeeded(settings: ScanSettings) {
        val currentVersion = voxelMap.getVersion()
        val thresholdsChanged = settings.greenMinPhotos != cachedGreenPhotos ||
            settings.greenMinDirections != cachedGreenDirs ||
            settings.greenMaxDistanceMeters != cachedGreenDist

        if (currentVersion == cachedMapVersion && !thresholdsChanged) return

        // While recording, the map version changes on nearly every depth frame. Rebuilding and
        // re-uploading every voxel each time costs several MB of copying per frame on a big
        // map, so refresh the overlay at most ~4 times a second.
        val nowMs = SystemClock.elapsedRealtime()
        if (!thresholdsChanged &&
            cachedMapVersion != -1L &&
            nowMs - lastInstanceSyncMs < INSTANCE_SYNC_MIN_INTERVAL_MS
        ) {
            return
        }
        lastInstanceSyncMs = nowMs

        val (arr, count) = voxelMap.buildGlInstanceSnapshot(settings, reuse = instanceScratch)
        instanceScratch = arr
        cachedVoxelCount = count
        cachedMapVersion = currentVersion
        cachedGreenPhotos = settings.greenMinPhotos
        cachedGreenDirs = settings.greenMinDirections
        cachedGreenDist = settings.greenMaxDistanceMeters

        if (count <= 0) return

        val neededFloats = count * SparseVoxelMap.FLOATS_PER_INSTANCE
        val neededBytes = neededFloats * 4
        var buf = cachedInstanceBuffer
        if (buf == null || buf.capacity() < neededFloats) {
            buf = ByteBuffer.allocateDirect(neededBytes)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            cachedInstanceBuffer = buf
        }
        buf.clear()
        buf.put(arr, 0, neededFloats)
        buf.position(0)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instanceVboId)
        if (neededBytes > instanceVboCapacityBytes) {
            // Allocate with 25% headroom to reduce GPU buffer reallocations during a walk
            val allocBytes = (neededBytes * 5) / 4
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, allocBytes, null, GLES30.GL_DYNAMIC_DRAW)
            instanceVboCapacityBytes = allocBytes
        }
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, neededBytes, buf)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun drawOccludedVoxelOverlay(
        overlayMode: OverlayMode,
        settings: ScanSettings,
        hasLiveDepth: Boolean,
        camX: Float,
        camY: Float,
        camZ: Float,
    ) {
        syncInstanceVboIfNeeded(settings)
        val count = cachedVoxelCount
        if (count <= 0) return

        val maxDist = settings.overlayMaxDistanceMeters.coerceIn(3.0f, 15.0f)
        val instanceStrideBytes = SparseVoxelMap.FLOATS_PER_INSTANCE * 4

        // Clear depth buffer for this frame's 3D occlusion passes
        GLES30.glDepthMask(true)
        GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)

        // =====================================================================
        // PASS 1: Solid scanned voxel cubes into DEPTH BUFFER ONLY (color off)
        // All voxels (including green) occlude farther surfaces even if live depth is missing.
        // =====================================================================
        GLES30.glColorMask(false, false, false, false)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LESS)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glCullFace(GLES30.GL_BACK)
        GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL)
        GLES30.glPolygonOffset(2.0f, 4.0f)

        GLES30.glUseProgram(cubeDepthProgram)
        GLES30.glUniformMatrix4fv(cubeMvpUniform, 1, false, mvpMatrix, 0)
        GLES30.glUniform3f(cubeCameraPosUniform, camX, camY, camZ)
        GLES30.glUniform1f(cubeMaxDistUniform, maxDist)

        // Attrib 0: unit cube vertices (per-vertex)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, cubeVboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glVertexAttribDivisor(0, 0)

        // Attrib 1: voxel world center (per-instance)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instanceVboId)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, instanceStrideBytes, 0)
        GLES30.glVertexAttribDivisor(1, 1)

        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, 36, count)

        GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glColorMask(true, true, true, true)

        // =====================================================================
        // PASS 2: Flat surface patches with depth test + live depth occlusion +
        //         >100° backface cull + max distance fade + Needs-work filter
        // =====================================================================
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        GLES30.glUseProgram(patchProgram)
        GLES30.glUniformMatrix4fv(patchMvpUniform, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(patchViewUniform, 1, false, viewMatrix, 0)
        GLES30.glUniform3f(patchCameraPosUniform, camX, camY, camZ)
        GLES30.glUniform1f(patchMaxDistUniform, maxDist)
        GLES30.glUniform1f(patchHideGreenUniform, if (overlayMode == OverlayMode.NEEDS_WORK) 1.0f else 0.0f)
        GLES30.glUniform1f(patchHasDepthUniform, if (hasLiveDepth) 1.0f else 0.0f)

        // Affine Screen-NDC [0..1] -> Depth-UV transform computed from frame.transformCoordinates2d
        val blU = quadTexCoords.get(0)
        val blV = quadTexCoords.get(1)
        val tlU = quadTexCoords.get(2)
        val tlV = quadTexCoords.get(3)
        val brU = quadTexCoords.get(4)
        val brV = quadTexCoords.get(5)
        GLES30.glUniform2f(patchUvOriginUniform, blU, blV)
        GLES30.glUniform2f(patchUvAxisXUniform, brU - blU, brV - blV)
        GLES30.glUniform2f(patchUvAxisYUniform, tlU - blU, tlV - blV)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTextureId)
        GLES30.glUniform1i(patchDepthTexUniform, 1)

        // Attrib 0: unit quad corners [-1..1] (per-vertex)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, patchVboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glVertexAttribDivisor(0, 0)

        // Per-instance attributes from instanceVboId:
        // location 1: a_Center (vec3, byte offset 0)
        // location 2: a_AvgDir (vec3, byte offset 12)
        // location 3: a_ColorStatus (vec4, byte offset 24)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instanceVboId)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, instanceStrideBytes, 0)
        GLES30.glVertexAttribDivisor(1, 1)

        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 3, GLES30.GL_FLOAT, false, instanceStrideBytes, 12)
        GLES30.glVertexAttribDivisor(2, 1)

        GLES30.glEnableVertexAttribArray(3)
        GLES30.glVertexAttribPointer(3, 4, GLES30.GL_FLOAT, false, instanceStrideBytes, 24)
        GLES30.glVertexAttribDivisor(3, 1)

        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, 6, count)

        // Cleanly reset all instanced divisors & bindings so non-VBO passes stay pristine
        GLES30.glVertexAttribDivisor(1, 0)
        GLES30.glVertexAttribDivisor(2, 0)
        GLES30.glVertexAttribDivisor(3, 0)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glDisableVertexAttribArray(2)
        GLES30.glDisableVertexAttribArray(3)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawPinBeacons(pins: List<MapPin>) {
        if (pins.isEmpty()) return
        val data = FloatArray(pins.size * 7)
        for (i in pins.indices) {
            val p = pins[i]
            val base = i * 7
            data[base] = p.xMeters
            data[base + 1] = p.yMeters
            data[base + 2] = p.zMeters
            data[base + 3] = 0.22f
            data[base + 4] = 0.74f
            data[base + 5] = 0.97f
            data[base + 6] = 0.95f
        }
        val buf = createFloatBuffer(data)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)

        GLES30.glUseProgram(pinProgram)
        GLES30.glUniformMatrix4fv(pinMvpUniform, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(pinMvUniform, 1, false, viewMatrix, 0)
        GLES30.glUniform1f(pinPointScaleUniform, viewportHeight * 0.28f)

        val strideBytes = 7 * 4
        buf.position(0)
        GLES30.glVertexAttribPointer(pinPosAttrib, 3, GLES30.GL_FLOAT, false, strideBytes, buf)
        GLES30.glEnableVertexAttribArray(pinPosAttrib)

        buf.position(3)
        GLES30.glVertexAttribPointer(pinColorAttrib, 4, GLES30.GL_FLOAT, false, strideBytes, buf)
        GLES30.glEnableVertexAttribArray(pinColorAttrib)

        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, pins.size)

        GLES30.glDisableVertexAttribArray(pinPosAttrib)
        GLES30.glDisableVertexAttribArray(pinColorAttrib)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }

    private fun createFloatBuffer(values: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }
    }

    companion object {
        private const val INSTANCE_SYNC_MIN_INTERVAL_MS = 250L

        // Unit quad in [-1, 1] x [-1, 1] (2 triangles, 6 vertices)
        private val UNIT_QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
             1f, -1f,
             1f,  1f,
            -1f, -1f,
             1f,  1f,
            -1f,  1f,
        )

        // Unit cube centered at origin with side length 1.0 (half-extent 0.5), CCW outward faces
        private val UNIT_CUBE_VERTICES = floatArrayOf(
            // Front (+Z)
            -0.5f, -0.5f,  0.5f,   0.5f, -0.5f,  0.5f,   0.5f,  0.5f,  0.5f,
            -0.5f, -0.5f,  0.5f,   0.5f,  0.5f,  0.5f,  -0.5f,  0.5f,  0.5f,
            // Back (-Z)
             0.5f, -0.5f, -0.5f,  -0.5f, -0.5f, -0.5f,  -0.5f,  0.5f, -0.5f,
             0.5f, -0.5f, -0.5f,  -0.5f,  0.5f, -0.5f,   0.5f,  0.5f, -0.5f,
            // Right (+X)
             0.5f, -0.5f,  0.5f,   0.5f, -0.5f, -0.5f,   0.5f,  0.5f, -0.5f,
             0.5f, -0.5f,  0.5f,   0.5f,  0.5f, -0.5f,   0.5f,  0.5f,  0.5f,
            // Left (-X)
            -0.5f, -0.5f, -0.5f,  -0.5f, -0.5f,  0.5f,  -0.5f,  0.5f,  0.5f,
            -0.5f, -0.5f, -0.5f,  -0.5f,  0.5f,  0.5f,  -0.5f,  0.5f, -0.5f,
            // Top (+Y)
            -0.5f,  0.5f,  0.5f,   0.5f,  0.5f,  0.5f,   0.5f,  0.5f, -0.5f,
            -0.5f,  0.5f,  0.5f,   0.5f,  0.5f, -0.5f,  -0.5f,  0.5f, -0.5f,
            // Bottom (-Y)
            -0.5f, -0.5f, -0.5f,   0.5f, -0.5f, -0.5f,   0.5f, -0.5f,  0.5f,
            -0.5f, -0.5f, -0.5f,   0.5f, -0.5f,  0.5f,  -0.5f, -0.5f,  0.5f,
        )

        private const val BG_VERTEX_SHADER = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                gl_Position = a_Position;
                v_TexCoord = a_TexCoord;
            }
        """

        private const val BG_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES u_Texture;
            void main() {
                gl_FragColor = texture2D(u_Texture, v_TexCoord);
            }
        """

        // Pass 1: Depth-only solid voxel cubes (9.6 cm)
        private const val CUBE_DEPTH_VERTEX_SHADER = """#version 300 es
            uniform mat4 u_MvpMatrix;
            uniform vec3 u_CameraPos;
            uniform float u_MaxOverlayDist;
            layout(location = 0) in vec3 a_CubeVert;
            layout(location = 1) in vec3 a_Center;
            void main() {
                float dist = length(a_Center - u_CameraPos);
                if (dist > u_MaxOverlayDist + 0.5 || dist < 0.12) {
                    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                    return;
                }
                vec3 worldPos = a_Center + a_CubeVert * 0.096;
                gl_Position = u_MvpMatrix * vec4(worldPos, 1.0);
            }
        """

        private const val CUBE_DEPTH_FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            void main() {
                // Depth-only pass: color writing is disabled via glColorMask
            }
        """

        // Pass 2: World-sized flat surface patches with backface cull, range fade & live depth occlusion
        private const val PATCH_VERTEX_SHADER = """#version 300 es
            uniform mat4 u_MvpMatrix;
            uniform mat4 u_ViewMatrix;
            uniform vec3 u_CameraPos;
            uniform float u_MaxOverlayDist;
            uniform float u_HideGreen;

            layout(location = 0) in vec2 a_QuadPos;
            layout(location = 1) in vec3 a_Center;
            layout(location = 2) in vec3 a_AvgDir;
            layout(location = 3) in vec4 a_ColorStatus;

            out vec4 v_Color;
            out vec2 v_LocalUv;
            out vec4 v_ClipPos;
            out float v_ViewDepth;

            void main() {
                // Mode "Needs work": hide green patches (statusFlag == 2.0)
                if (u_HideGreen > 0.5 && a_ColorStatus.a > 1.5) {
                    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                    return;
                }

                vec3 toCamVec = u_CameraPos - a_Center;
                float camDist = length(toCamVec);
                if (camDist > u_MaxOverlayDist || camDist < 0.15) {
                    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                    return;
                }
                vec3 toCam = toCamVec / camDist;

                // Backface cull if viewing > 100 degrees away from average photo direction
                // cos(100 deg) = -0.17364818; skip when avgDir is (0,0,0) (many directions)
                float avgLen = length(a_AvgDir);
                vec3 patchNormal;
                if (avgLen > 0.5) {
                    vec3 avgDir = a_AvgDir / avgLen;
                    if (dot(toCam, avgDir) < -0.17364818) {
                        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                        return;
                    }
                    patchNormal = avgDir;
                } else {
                    patchNormal = toCam;
                }

                // Smooth fade-out over the last 2 meters of max overlay distance
                float fadeStart = max(0.0, u_MaxOverlayDist - 2.0);
                float distFade = 1.0 - smoothstep(fadeStart, u_MaxOverlayDist, camDist);

                // Constant real-world-size flat patch (8.2 cm x 8.2 cm) oriented on the surface
                vec3 upRef = abs(patchNormal.y) < 0.9 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
                vec3 tangentU = normalize(cross(upRef, patchNormal));
                vec3 tangentV = cross(patchNormal, tangentU);
                vec3 localOffset = (tangentU * a_QuadPos.x + tangentV * a_QuadPos.y) * 0.041;

                // Small forward bias clears this voxel's own 9.6 cm depth cube without flicker
                vec3 worldPos = a_Center + toCam * 0.086 + localOffset;
                vec4 clipPos = u_MvpMatrix * vec4(worldPos, 1.0);
                gl_Position = clipPos;
                v_ClipPos = clipPos;

                // True surface camera-Z depth for live ARCore depth comparison
                vec4 trueViewPos = u_ViewMatrix * vec4(a_Center + localOffset, 1.0);
                v_ViewDepth = -trueViewPos.z;
                v_LocalUv = a_QuadPos;

                // Slightly see-through alpha so building surfaces stay visible underneath
                float baseAlpha = (a_ColorStatus.a > 1.5) ? 0.44 : ((a_ColorStatus.a > 0.5) ? 0.52 : 0.56);
                v_Color = vec4(a_ColorStatus.rgb, baseAlpha * distFade);
            }
        """

        private const val PATCH_FRAGMENT_SHADER = """#version 300 es
            precision highp float;

            uniform float u_HasDepth;
            uniform sampler2D u_DepthTexture;
            uniform vec2 u_UvOrigin;
            uniform vec2 u_UvAxisX;
            uniform vec2 u_UvAxisY;

            in vec4 v_Color;
            in vec2 v_LocalUv;
            in vec4 v_ClipPos;
            in float v_ViewDepth;

            out vec4 fragColor;

            void main() {
                // Crisp rounded flat tile shape with soft anti-aliased edge
                vec2 q = abs(v_LocalUv) - vec2(0.68);
                float sdf = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - 0.24;
                if (sdf > 0.0) {
                    discard;
                }
                float edgeAlpha = smoothstep(0.0, -0.10, sdf);

                // Compare dot depth with live ARCore depth image (mm) on the GPU
                if (u_HasDepth > 0.5) {
                    vec2 ndc = v_ClipPos.xy / max(v_ClipPos.w, 1e-5);
                    vec2 screen01 = ndc * 0.5 + 0.5;
                    vec2 depthUv = u_UvOrigin + screen01.x * u_UvAxisX + screen01.y * u_UvAxisY;
                    if (depthUv.x >= 0.0 && depthUv.x <= 1.0 && depthUv.y >= 0.0 && depthUv.y <= 1.0) {
                        vec2 rg = texture(u_DepthTexture, depthUv).rg;
                        float depthMm = floor(rg.r * 255.0 + 0.5) + floor(rg.g * 255.0 + 0.5) * 256.0;
                        float realDepthM = depthMm * 0.001;
                        float tolerance = max(0.30, 0.10 * realDepthM);
                        if (realDepthM > 0.05 && (v_ViewDepth - realDepthM) > tolerance) {
                            discard;
                        }
                    }
                }

                fragColor = vec4(v_Color.rgb, v_Color.a * edgeAlpha);
            }
        """

        private const val PIN_VERTEX_SHADER = """
            uniform mat4 u_MvpMatrix;
            uniform mat4 u_MvMatrix;
            uniform float u_PointScale;
            attribute vec3 a_Position;
            attribute vec4 a_Color;
            varying vec4 v_Color;
            void main() {
                vec4 viewPos = u_MvMatrix * vec4(a_Position, 1.0);
                gl_Position = u_MvpMatrix * vec4(a_Position, 1.0);
                float dist = max(-viewPos.z, 0.25);
                gl_PointSize = clamp(u_PointScale / dist, 8.0, 32.0);
                v_Color = a_Color;
            }
        """

        private const val PIN_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec4 v_Color;
            void main() {
                vec2 c = gl_PointCoord - vec2(0.5);
                float r = length(c);
                if (r > 0.48) discard;
                float edge = smoothstep(0.48, 0.30, r);
                gl_FragColor = vec4(v_Color.rgb, v_Color.a * edge);
            }
        """
    }
}
