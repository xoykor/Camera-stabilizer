package br.com.a50os.procam.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StabilizedGlRenderer(
    private val imuEngine: ImuStabilizerEngine
) {
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentPreviewSurfaceObj: Surface? = null
    private var encoderBaseBootNs: Long = 0L
    private var lastEncodedPtsNs: Long = -1L

    private var previewWidth = 1080
    private var previewHeight = 1440
    private var encoderWidth = 1080
    private var encoderHeight = 1920
    private var onFrameEncodedCallback: (() -> Unit)? = null

    private var program = 0
    private var aPosLoc = 0
    private var aTexLoc = 0
    private var uStMatrixLoc = 0
    private var uTexLoc = 0

    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    @Volatile var cameraInputSurface: Surface? = null
        private set

    private val stMatrix = FloatArray(16)
    private var loggedStMatrix = false
    private val meshVertices = FloatArray(StabilizerCore.VERTEX_COUNT * 4)
    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(meshVertices.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val indexCount = StabilizerCore.GRID_COLS * StabilizerCore.GRID_ROWS * 6
    private val indexBuffer: ShortBuffer = buildIndexBuffer()

    // Geometria da lente ativa (atualizada pelo Camera2Controller)
    @Volatile private var focalLengthMm = 3.93f
    @Volatile private var sensorWidthMm = 5.184f
    @Volatile private var sensorHeightMm = 3.888f
    @Volatile private var sensorOrientationDeg = 90
    @Volatile private var isFront = false
    @Volatile private var zoomRatio = 1.0f
    @Volatile private var bufferWidth = 1440
    @Volatile private var bufferHeight = 1080
    @Volatile private var stabilizationMode = StabilizationMode.STANDARD
    @Volatile private var rollingShutterEnabled = true

    fun start(onCameraSurfaceReady: (Surface) -> Unit) {
        if (glThread != null) {
            cameraInputSurface?.let { onCameraSurfaceReady(it) }
            return
        }
        val thread = HandlerThread("GlRenderThread").apply { start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        handler.post {
            initEgl()
            initGl()
            val tex = SurfaceTexture(oesTextureId).apply {
                setDefaultBufferSize(bufferWidth, bufferHeight)
                setOnFrameAvailableListener({ renderFrame() }, handler)
            }
            surfaceTexture = tex
            val surf = Surface(tex)
            cameraInputSurface = surf
            onCameraSurfaceReady(surf)
        }
    }

    fun stop() {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            destroySurface(previewEglSurface).also { previewEglSurface = EGL14.EGL_NO_SURFACE }
            destroySurface(encoderEglSurface).also { encoderEglSurface = EGL14.EGL_NO_SURFACE }
            onFrameEncodedCallback = null
            cameraInputSurface?.release()
            cameraInputSurface = null
            surfaceTexture?.release()
            surfaceTexture = null
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (oesTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                oesTextureId = 0
            }
            destroySurface(dummySurface).also { dummySurface = EGL14.EGL_NO_SURFACE }
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    fun setCameraBufferSize(width: Int, height: Int) {
        bufferWidth = width
        bufferHeight = height
        glHandler?.post {
            surfaceTexture?.setDefaultBufferSize(width, height)
        }
    }

    fun updateLensGeometry(
        focalMm: Float,
        sensorW: Float,
        sensorH: Float,
        orientationDeg: Int,
        front: Boolean,
        zoom: Float,
        mode: StabilizationMode,
        rollingShutter: Boolean
    ) {
        focalLengthMm = focalMm
        sensorWidthMm = sensorW
        sensorHeightMm = sensorH
        sensorOrientationDeg = orientationDeg
        isFront = front
        zoomRatio = zoom
        stabilizationMode = mode
        rollingShutterEnabled = rollingShutter
    }

    fun setPreviewSurface(surface: Surface, width: Int, height: Int) {
        glHandler?.post {
            previewWidth = width.coerceAtLeast(1)
            previewHeight = height.coerceAtLeast(1)
            if (surface === currentPreviewSurfaceObj && previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                return@post
            }
            makeDummyCurrent()
            destroySurface(previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
            currentPreviewSurfaceObj = null
            val cfg = eglConfig ?: return@post
            if (surface.isValid) {
                previewEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0
                )
                if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                    currentPreviewSurfaceObj = surface
                }
            }
        }
    }

    fun clearPreviewSurface() {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            makeDummyCurrent()
            destroySurface(previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
            currentPreviewSurfaceObj = null
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
    }

    fun setEncoderSurface(
        surface: Surface,
        width: Int,
        height: Int,
        baseBootNs: Long,
        onFrameEncoded: () -> Unit
    ) {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            makeDummyCurrent()
            destroySurface(encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
            encoderWidth = width.coerceAtLeast(1)
            encoderHeight = height.coerceAtLeast(1)
            encoderBaseBootNs = baseBootNs
            lastEncodedPtsNs = -1L
            onFrameEncodedCallback = onFrameEncoded
            val cfg = eglConfig
            if (cfg != null && surface.isValid) {
                encoderEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0
                )
            }
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
    }

    fun clearEncoderSurface() {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            makeDummyCurrent()
            destroySurface(encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
            encoderBaseBootNs = 0L
            lastEncodedPtsNs = -1L
            onFrameEncodedCallback = null
            latch.countDown()
        }
        latch.await(800, TimeUnit.MILLISECONDS)
    }

    private fun renderFrame() {
        val tex = surfaceTexture ?: return
        makeDummyCurrent()
        runCatching {
            tex.updateTexImage()
        }.onFailure { return }

        val frameTs = tex.timestamp
        tex.getTransformMatrix(stMatrix)
        val stHasRot = kotlin.math.abs(stMatrix[0]) < 0.5f && kotlin.math.abs(stMatrix[1]) > 0.5f
        if (!loggedStMatrix) {
            loggedStMatrix = true
            android.util.Log.i("A50ProCam", "stMatrix=${stMatrix.joinToString()} hasRot=$stHasRot")
        }

        val outAspect = if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
            encoderWidth.toFloat() / encoderHeight.toFloat()
        } else {
            previewWidth.toFloat() / previewHeight.toFloat()
        }

        imuEngine.core.computeStabilizedMesh(
            outVertices = meshVertices,
            frameTimestampNs = frameTs,
            focalLengthMm = focalLengthMm,
            sensorWidthMm = sensorWidthMm,
            sensorHeightMm = sensorHeightMm,
            sensorOrientationDeg = sensorOrientationDeg,
            isFront = isFront,
            mirrorFront = true,
            zoomRatio = zoomRatio,
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            outputAspectPortrait = outAspect,
            mode = stabilizationMode,
            rollingShutterEnabled = rollingShutterEnabled,
            stMatrixHasRotation = stHasRot
        )

        vertexBuffer.clear()
        vertexBuffer.put(meshVertices)
        vertexBuffer.position(0)

        if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                drawMesh(previewWidth, previewHeight)
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
            }
        }

        if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                drawMesh(encoderWidth, encoderHeight)
                if (encoderBaseBootNs <= 0L) encoderBaseBootNs = frameTs
                var relNs = (frameTs - encoderBaseBootNs).coerceAtLeast(0L)
                if (lastEncodedPtsNs >= 0L && relNs <= lastEncodedPtsNs) {
                    relNs = lastEncodedPtsNs + 1_000_000L
                }
                lastEncodedPtsNs = relNs
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, relNs)
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
                onFrameEncodedCallback?.invoke()
            }
        }
    }

    private fun drawMesh(w: Int, h: Int) {
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(uTexLoc, 0)
        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

        vertexBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

        indexBuffer.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, indexBuffer)

        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val cfg = configs[0] ?: throw IllegalStateException("No EGLConfig found")
        eglConfig = cfg

        eglContext = EGL14.eglCreateContext(
            eglDisplay, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        dummySurface = EGL14.eglCreatePbufferSurface(
            eglDisplay, cfg,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeDummyCurrent()
    }

    private fun makeDummyCurrent() {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY && dummySurface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
        }
    }

    private fun destroySurface(surface: EGLSurface) {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY && surface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, surface)
        }
    }

    private fun initGl() {
        val vs = compileShader(
            GLES20.GL_VERTEX_SHADER,
            """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uStMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
            """.trimIndent()
        )
        val fs = compileShader(
            GLES20.GL_FRAGMENT_SHADER,
            """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
            """.trimIndent()
        )
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix")
        uTexLoc = GLES20.glGetUniformLocation(program, "sTexture")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun buildIndexBuffer(): ShortBuffer {
        val cols = StabilizerCore.GRID_COLS
        val rows = StabilizerCore.GRID_ROWS
        val stride = cols + 1
        val buf = ByteBuffer.allocateDirect(indexCount * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val tl = (r * stride + c).toShort()
                val tr = (tl + 1).toShort()
                val bl = ((r + 1) * stride + c).toShort()
                val br = (bl + 1).toShort()
                buf.put(tl); buf.put(bl); buf.put(tr)
                buf.put(tr); buf.put(bl); buf.put(br)
            }
        }
        buf.position(0)
        return buf
    }
}
