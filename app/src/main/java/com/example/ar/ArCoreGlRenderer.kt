package com.example.ar

import android.content.Context
import android.hardware.display.DisplayManager
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.Display
import android.view.Surface
import com.example.data.ScanSettings
import com.example.mapping.MapPin
import com.example.mapping.SparseVoxelMap
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * OpenGL ES 2.0 renderer drawing:
 * 1. Full-screen live ARCore camera feed (zero distortion via transformCoordinates2d)
 * 2. World-locked Red/Yellow/Green 10 cm voxel coverage overlay fixed to real surfaces
 * 3. World-locked "Come back here" pin beacons
 *
 * The overlay is rendered purely to the screen GLSurfaceView; saved photos come strictly
 * from frame.acquireCameraImage() so the overlay never appears in saved photos.
 */
class ArCoreGlRenderer(
    private val context: Context,
    private val voxelMap: SparseVoxelMap,
    private val onSurfaceTextureReady: (textureId: Int) -> Unit,
    private val onArFrameUpdate: (session: Session, frame: Frame) -> Unit,
    private val getSession: () -> Session?,
    private val getSettings: () -> ScanSettings,
    private val getShowOverlay: () -> Boolean,
    private val getPins: () -> List<MapPin>,
) : GLSurfaceView.Renderer {

    private var cameraTextureId: Int = -1
    private var viewportWidth: Int = 1
    private var viewportHeight: Int = 1
    private var displayGeometryDirty: Boolean = true

    // Camera quad shader & buffers
    private var bgProgram: Int = 0
    private var bgPosAttrib: Int = 0
    private var bgTexAttrib: Int = 0
    private var bgTexUniform: Int = 0
    private val quadCoords: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, -1f, 1f, 1f, -1f, 1f, 1f)
    )
    private val quadTexCoords: FloatBuffer = createFloatBuffer(FloatArray(8))

    // Voxel + pin point overlay shader
    private var overlayProgram: Int = 0
    private var overlayPosAttrib: Int = 0
    private var overlayColorAttrib: Int = 0
    private var overlayMvpUniform: Int = 0
    private var overlayMvUniform: Int = 0
    private var overlayPointScaleUniform: Int = 0

    // Cached GL vertex buffer rebuilt only when voxel map version or settings change
    private var cachedMapVersion: Long = -1L
    private var cachedSettings: ScanSettings? = null
    private var cachedVoxelBuffer: FloatBuffer? = null
    private var cachedVoxelCount: Int = 0

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.04f, 0.06f, 0.09f, 1.0f)

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )

        bgProgram = buildProgram(BG_VERTEX_SHADER, BG_FRAGMENT_SHADER)
        bgPosAttrib = GLES20.glGetAttribLocation(bgProgram, "a_Position")
        bgTexAttrib = GLES20.glGetAttribLocation(bgProgram, "a_TexCoord")
        bgTexUniform = GLES20.glGetUniformLocation(bgProgram, "u_Texture")

        overlayProgram = buildProgram(OVERLAY_VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)
        overlayPosAttrib = GLES20.glGetAttribLocation(overlayProgram, "a_Position")
        overlayColorAttrib = GLES20.glGetAttribLocation(overlayProgram, "a_Color")
        overlayMvpUniform = GLES20.glGetUniformLocation(overlayProgram, "u_MvpMatrix")
        overlayMvUniform = GLES20.glGetUniformLocation(overlayProgram, "u_MvMatrix")
        overlayPointScaleUniform = GLES20.glGetUniformLocation(overlayProgram, "u_PointScale")

        onSurfaceTextureReady(cameraTextureId)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        displayGeometryDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        val session = getSession() ?: return
        try {
            if (displayGeometryDirty) {
                val dm = context.getSystemService(DisplayManager::class.java)
                val rotation = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
                session.setDisplayGeometry(rotation, viewportWidth, viewportHeight)
                displayGeometryDirty = false
            }

            session.setCameraTextureName(cameraTextureId)
            val frame = session.update()
            val camera = frame.camera

            // 1. Draw live ARCore camera feed full-screen
            drawCameraBackground(frame)

            // 2. Run capture + live voxel map logic on this ARCore frame
            onArFrameUpdate(session, frame)

            // 3. Draw world-locked Red/Yellow/Green 3D coverage overlay & pins
            if (getShowOverlay() && camera.trackingState == TrackingState.TRACKING) {
                camera.getViewMatrix(viewMatrix, 0)
                camera.getProjectionMatrix(projMatrix, 0, 0.1f, 60.0f)
                Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)
                drawVoxelOverlay()
                drawPinBeacons(getPins())
            }
        } catch (_: Throwable) {
            // Protect GL thread from transient ARCore pause/lifecycle exceptions
        }
    }

    private fun drawCameraBackground(frame: Frame) {
        if (frame.hasDisplayGeometryChanged() || quadTexCoords.get(0) == 0f && quadTexCoords.get(2) == 0f) {
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                quadCoords,
                Coordinates2d.TEXTURE_NORMALIZED,
                quadTexCoords,
            )
        }

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glUseProgram(bgProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glUniform1i(bgTexUniform, 0)

        quadCoords.position(0)
        GLES20.glVertexAttribPointer(bgPosAttrib, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
        GLES20.glEnableVertexAttribArray(bgPosAttrib)

        quadTexCoords.position(0)
        GLES20.glVertexAttribPointer(bgTexAttrib, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glEnableVertexAttribArray(bgTexAttrib)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(bgPosAttrib)
        GLES20.glDisableVertexAttribArray(bgTexAttrib)
        GLES20.glDepthMask(true)
    }

    private fun drawVoxelOverlay() {
        val currentVersion = voxelMap.getVersion()
        val settings = getSettings()
        if (currentVersion != cachedMapVersion || settings != cachedSettings) {
            val (arr, count) = voxelMap.buildGlVertexSnapshot(settings)
            cachedVoxelCount = count
            cachedMapVersion = currentVersion
            cachedSettings = settings
            if (count > 0) {
                val needed = count * 7
                var buf = cachedVoxelBuffer
                if (buf == null || buf.capacity() < needed) {
                    buf = ByteBuffer.allocateDirect(needed * 4)
                        .order(ByteOrder.nativeOrder())
                        .asFloatBuffer()
                    cachedVoxelBuffer = buf
                }
                buf.clear()
                buf.put(arr, 0, needed)
                buf.position(0)
            }
        }

        val buffer = cachedVoxelBuffer ?: return
        val count = cachedVoxelCount
        if (count <= 0) return

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)

        GLES20.glUseProgram(overlayProgram)
        GLES20.glUniformMatrix4fv(overlayMvpUniform, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(overlayMvUniform, 1, false, viewMatrix, 0)
        // Scale 10 cm voxel surfels nicely relative to screen height
        GLES20.glUniform1f(overlayPointScaleUniform, viewportHeight * 0.135f)

        val strideBytes = 7 * 4
        buffer.position(0)
        GLES20.glVertexAttribPointer(
            overlayPosAttrib, 3, GLES20.GL_FLOAT, false, strideBytes, buffer
        )
        GLES20.glEnableVertexAttribArray(overlayPosAttrib)

        buffer.position(3)
        GLES20.glVertexAttribPointer(
            overlayColorAttrib, 4, GLES20.GL_FLOAT, false, strideBytes, buffer
        )
        GLES20.glEnableVertexAttribArray(overlayColorAttrib)

        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, count)

        GLES20.glDisableVertexAttribArray(overlayPosAttrib)
        GLES20.glDisableVertexAttribArray(overlayColorAttrib)
        GLES20.glDepthMask(true)
        GLES20.glDisable(GLES20.GL_BLEND)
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
            // High-visibility Survey Cyan beacon
            data[base + 3] = 0.22f
            data[base + 4] = 0.74f
            data[base + 5] = 0.97f
            data[base + 6] = 0.95f
        }
        val buf = createFloatBuffer(data)

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)

        GLES20.glUseProgram(overlayProgram)
        GLES20.glUniformMatrix4fv(overlayMvpUniform, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(overlayMvUniform, 1, false, viewMatrix, 0)
        GLES20.glUniform1f(overlayPointScaleUniform, viewportHeight * 0.28f)

        val strideBytes = 7 * 4
        buf.position(0)
        GLES20.glVertexAttribPointer(overlayPosAttrib, 3, GLES20.GL_FLOAT, false, strideBytes, buf)
        GLES20.glEnableVertexAttribArray(overlayPosAttrib)

        buf.position(3)
        GLES20.glVertexAttribPointer(overlayColorAttrib, 4, GLES20.GL_FLOAT, false, strideBytes, buf)
        GLES20.glEnableVertexAttribArray(overlayColorAttrib)

        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, pins.size)

        GLES20.glDisableVertexAttribArray(overlayPosAttrib)
        GLES20.glDisableVertexAttribArray(overlayColorAttrib)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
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

        private const val OVERLAY_VERTEX_SHADER = """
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
                gl_PointSize = clamp(u_PointScale / dist, 4.0, 28.0);
                v_Color = a_Color;
            }
        """

        private const val OVERLAY_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec4 v_Color;
            void main() {
                vec2 c = gl_PointCoord - vec2(0.5);
                float r = length(c);
                if (r > 0.48) discard;
                float edge = smoothstep(0.48, 0.32, r);
                gl_FragColor = vec4(v_Color.rgb, v_Color.a * edge);
            }
        """
    }
}
