package app.castmirror.capture

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import app.castmirror.util.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.floor

/**
 * A GLES2 compositor that sits between the mirrored display and the video encoder.
 *
 * ### Why it exists
 *
 * Cast negotiates the video resolution once, in the OFFER, and offers no way to change it
 * mid-session. The encoder's input surface and its frame size are therefore **fixed for the whole
 * session** — chosen landscape, `encodeWidth >= encodeHeight`. But the phone rotates, and its
 * captured content changes aspect ratio when it does. Feeding a portrait screen straight into a
 * fixed landscape encoder either stretches it or, if the virtual display is left at the encoder's
 * size, ends up as a tiny rotated image in a sea of black.
 *
 * This class breaks that coupling. The [MediaProjection][android.media.projection.MediaProjection]
 * renders into [inputSurface] — a [SurfaceTexture] sized to the phone's *current* real resolution,
 * so the capture is always the natural shape of the screen. Every captured frame is then drawn as
 * an aspect-preserved, centred quad into the fixed landscape encoder surface, with black bars
 * filling the rest. A portrait phone appears centred with pillar bars; a landscape phone fills the
 * frame; rotating live re-letterboxes smoothly, with no distortion and no tiny-screen-in-void.
 *
 * ### How it works
 *
 * All EGL and GL calls happen on one dedicated thread ([glThread]); GL contexts are not
 * thread-safe and this keeps every touch of the context on the same thread. The constructor blocks
 * until that thread has built the context and the [SurfaceTexture], so [inputSurface] is valid the
 * moment it returns.
 *
 * - EGL is initialised with the encoder surface as the window surface, using a recordable config
 *   so `eglSwapBuffers` queues each composited frame straight to the encoder's input.
 * - A single external-OES texture receives the captured screen; its [SurfaceTexture] fires
 *   [onFrameAvailable][SurfaceTexture.OnFrameAvailableListener] on the GL thread, which draws one
 *   frame.
 * - The [SurfaceTexture]'s transform matrix is applied to the texture coordinates (it carries the
 *   vertical flip and any crop), and a separately computed scale is applied to the vertex
 *   positions to fit the source rectangle into the encode frame.
 * - `eglPresentationTimeANDROID` stamps each frame with the [SurfaceTexture]'s timestamp, which is
 *   `CLOCK_MONOTONIC` — the same base the encoder's `presentationTimeUs` and the RTP timestamp
 *   derivation assume, so lip-sync accounting is unaffected by the extra hop.
 *
 * ### Rotation
 *
 * [setSourceSize] updates the [SurfaceTexture]'s default buffer size and recomputes the letterbox
 * fit. The caller pairs it with `VirtualDisplay.resize` to the same dimensions and a key-frame
 * request, so the whole picture re-encodes cleanly at the new aspect.
 *
 * **Device-only verifiable.** There is no GL context in the build sandbox, so this class compiles
 * there but cannot run there; its behaviour can only be confirmed on a real device.
 *
 * ### Optional repeat ticker (LG Cast)
 *
 * Chromecast wants the lowest possible latency, so by default the compositor draws once per
 * captured frame, exactly as before ([repeatFps] = 0). LG Cast's TV appcasting sink is different:
 * it expects a steady 60 fps stream, while a `VirtualDisplay` only produces frames when the screen
 * changes (variable rate, often ~36-46 fps while scrolling) and the MTK encoder ignores
 * `KEY_REPEAT_PREVIOUS_FRAME_AFTER`. Passing a positive [repeatFps] turns on a drift-corrected
 * [Handler] ticker on this class's GL thread: the ticker draws the latest captured texture into the
 * encoder surface at [repeatFps], re-rendering the same texture when no new frame has arrived
 * (duplicate frames). Captured frames are consumed as they arrive so a 120 Hz display never blocks
 * the display pipeline; extra captures between ticks are coalesced, and the ticker skips missed
 * slots rather than bursting after a stall. Each repeated frame gets a fresh, strictly increasing
 * monotonic presentation timestamp, so the encoder emits a real access unit (new PTS, valid P-frame
 * chain) at the target cadence. [Stats] exposes captures, renders, duplicates and GL failures.
 *
 * @param outputSurface the encoder's input surface. Owned by the caller; not released here.
 * @param encodeWidth the fixed encode width in pixels.
 * @param encodeHeight the fixed encode height in pixels.
 * @param initialSourceWidth the phone's current display width in pixels.
 * @param initialSourceHeight the phone's current display height in pixels.
 * @param repeatFps 0 (default) = draw only when a captured frame arrives; &gt; 0 = redraw the
 *   latest texture at this rate from a GL-thread ticker (duplicate frames when capture is slow).
 */
class LetterboxCompositor(
    private val outputSurface: Surface,
    private val encodeWidth: Int,
    private val encodeHeight: Int,
    initialSourceWidth: Int,
    initialSourceHeight: Int,
    repeatFps: Int = 0,
) {

    /**
     * Ticker rate for repeat mode. 0 preserves the original draw-on-arrival behaviour (Chromecast);
     * positive values are clamped to [MAX_REPEAT_FPS] so a bad caller cannot spin the GL thread.
     */
    private val repeatFps: Int = repeatFps.coerceIn(0, MAX_REPEAT_FPS)
    private val tickPeriodMs: Double =
        if (this.repeatFps > 0) RepeatTickerSchedule.periodMs(this.repeatFps) else 0.0

    /** Point-in-time delivery diagnostics for repeat mode; safe to read from any thread. */
    data class Stats(
        val renderedFrames: Long,
        val capturedFrames: Long,
        val duplicateFrames: Long,
        val coalescedFrames: Long,
        val glFailures: Long,
        val maxCaptureGapMs: Long,
        val lastRenderElapsedMs: Long,
        val repeatFps: Int,
        val fatal: Boolean,
        val lastError: String?,
    )

    private val glThread = HandlerThread("castmirror-gl").apply { start() }
    private val handler = Handler(glThread.looper)

    @Volatile
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var textureId = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uStMatrixLoc = 0
    private var uScaleLoc = 0
    private var uTextureLoc = 0

    private val stMatrix = FloatArray(16)
    private var scaleX = 1f
    private var scaleY = 1f

    @Volatile
    private var sourceWidth = initialSourceWidth.coerceAtLeast(2)

    @Volatile
    private var sourceHeight = initialSourceHeight.coerceAtLeast(2)

    @Volatile
    private var released = false

    private lateinit var surfaceTexture: SurfaceTexture

    // ---- Repeat-ticker / delivery diagnostics (GL thread unless @Volatile) ----
    private val tickerRunnable = Runnable { onRepeatTick() }
    private var nextTickTargetMs = 0.0
    private var hasImage = false
    private var frameDirty = false
    private var lastPresentationNs = 0L
    private var lastDrawCaptureCount = 0L
    private var lastCaptureNs = 0L
    private var consecutiveFailures = 0

    @Volatile
    private var renderedFrames = 0L

    @Volatile
    private var capturedFrames = 0L

    @Volatile
    private var duplicateFrames = 0L

    @Volatile
    private var coalescedFrames = 0L

    @Volatile
    private var glFailures = 0L

    @Volatile
    private var maxCaptureGapMs = 0L

    @Volatile
    private var lastRenderElapsedMs = 0L

    @Volatile
    private var fatal = false

    @Volatile
    private var lastError: String? = null

    /**
     * The surface the virtual display must render the screen into.
     *
     * Sized to the phone's real resolution, not the encoder's, so the captured content keeps its
     * natural aspect ratio before letterboxing.
     */
    lateinit var inputSurface: Surface
        private set

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_VERTICES); position(0) }

    init {
        val ready = CountDownLatch(1)
        var failure: Throwable? = null
        handler.post {
            try {
                initEgl()
                initGl()
                surfaceTexture = SurfaceTexture(textureId).also {
                    it.setDefaultBufferSize(sourceWidth, sourceHeight)
                    it.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
                }
                inputSurface = Surface(surfaceTexture)
                recomputeScale()
                if (repeatFps > 0) {
                    nextTickTargetMs = SystemClock.uptimeMillis().toDouble() + tickPeriodMs
                    scheduleNextRepeatTick()
                }
            } catch (e: Throwable) {
                failure = e
            } finally {
                ready.countDown()
            }
        }
        ready.await()
        failure?.let {
            release()
            throw IllegalStateException("could not initialise the GL compositor", it)
        }
        AppLog.i(
            "compositor: ${sourceWidth}x$sourceHeight -> letterbox into ${encodeWidth}x$encodeHeight" +
                if (repeatFps > 0) " (repeat ticker ${repeatFps} Hz)" else ""
        )
    }

    /**
     * Updates the captured source resolution after a rotation.
     *
     * Runs on the GL thread. The [SurfaceTexture]'s buffer is resized so the next captured frame
     * arrives at the new aspect ratio, and the letterbox fit is recomputed for it.
     */
    fun setSourceSize(width: Int, height: Int) {
        val w = width.coerceAtLeast(2)
        val h = height.coerceAtLeast(2)
        if (w == sourceWidth && h == sourceHeight) return
        sourceWidth = w
        sourceHeight = h
        if (released) return
        handler.post {
            if (released) return@post
            runCatching {
                surfaceTexture.setDefaultBufferSize(w, h)
                recomputeScale()
            }.onFailure { AppLog.w("compositor: source resize failed", it) }
        }
        AppLog.i("compositor: source resized to ${w}x$h")
    }

    /**
     * Delivery diagnostics snapshot; safe from any thread. Counters are cumulative for this
     * compositor instance (callers diff consecutive snapshots for interval rates).
     */
    fun snapshot(): Stats = Stats(
        renderedFrames = renderedFrames,
        capturedFrames = capturedFrames,
        duplicateFrames = duplicateFrames,
        coalescedFrames = coalescedFrames,
        glFailures = glFailures,
        maxCaptureGapMs = maxCaptureGapMs,
        lastRenderElapsedMs = lastRenderElapsedMs,
        repeatFps = repeatFps,
        fatal = fatal,
        lastError = lastError,
    )

    /** Releases the GL context, the texture, the surface and the thread. Idempotent. */
    fun release() {
        if (released) return
        released = true
        runCatching { handler.removeCallbacks(tickerRunnable) }
        if (Thread.currentThread() === glThread) {
            cleanupOnGlThread()
            glThread.quitSafely()
            return
        }
        val done = CountDownLatch(1)
        val posted = runCatching {
            handler.post {
                cleanupOnGlThread()
                done.countDown()
            }
        }.getOrDefault(false)
        if (posted) {
            // Bounded: if eglSwapBuffers is blocked on a stalled encoder, the caller must still be
            // able to release the codec (which unblocks the swap) instead of hanging in teardown.
            val finished = runCatching { done.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                .getOrDefault(false)
            if (!finished) {
                AppLog.w(
                    "compositor: release timed out after ${RELEASE_TIMEOUT_MS}ms; continuing teardown"
                )
            }
        }
        glThread.quitSafely()
    }

    private fun cleanupOnGlThread() {
        runCatching { if (::surfaceTexture.isInitialized) surfaceTexture.release() }
        runCatching { if (::inputSurface.isInitialized) inputSurface.release() }
        if (program != 0) runCatching { GLES20.glDeleteProgram(program) }
        if (textureId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
        releaseEgl()
    }

    // ---- GL thread work ---------------------------------------------------------------------

    /**
     * Called on the GL thread for every captured frame. In repeat mode the frame is consumed
     * immediately (releasing the producer's buffer) and the ticker decides when to draw it; in the
     * default Chromecast mode the frame is drawn straight away as before.
     */
    private fun onFrameAvailable() {
        if (released) return
        val nowNs = System.nanoTime()
        val previousCaptureNs = lastCaptureNs
        if (previousCaptureNs != 0L) {
            val gapMs = (nowNs - previousCaptureNs) / 1_000_000L
            if (gapMs > maxCaptureGapMs) maxCaptureGapMs = gapMs
        }
        lastCaptureNs = nowNs
        capturedFrames++
        if (repeatFps <= 0) {
            drawAvailableFrame()
            return
        }
        try {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(stMatrix)
            hasImage = true
            frameDirty = true
        } catch (e: Throwable) {
            recordGlFailure("updateTexImage", e)
        }
    }

    private fun drawAvailableFrame() {
        if (released) return
        try {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(stMatrix)

            drawQuad()

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, surfaceTexture.timestamp)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            renderedFrames++
            lastRenderElapsedMs = SystemClock.elapsedRealtime()
            consecutiveFailures = 0
        } catch (e: Throwable) {
            glFailures++
            if (!released) AppLog.w("compositor: draw failed", e)
        }
    }

    /** Draws the current external-OES texture as the letterboxed quad into the encode frame. */
    private fun drawQuad() {
        GLES20.glViewport(0, 0, encodeWidth, encodeHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTextureLoc, 0)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, STRIDE, vertexBuffer)
        vertexBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, STRIDE, vertexBuffer)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uScaleLoc, scaleX, scaleY)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
    }

    // ---- Repeat ticker (GL thread) ----------------------------------------------------------

    private fun scheduleNextRepeatTick() {
        if (released || repeatFps <= 0) return
        val nowMs = SystemClock.uptimeMillis()
        handler.postDelayed(tickerRunnable, RepeatTickerSchedule.delayMs(nextTickTargetMs, nowMs))
    }

    private fun onRepeatTick() {
        if (released || repeatFps <= 0) return
        val nowMs = SystemClock.uptimeMillis()
        if (RepeatTickerSchedule.firedEarly(nextTickTargetMs, nowMs)) {
            scheduleNextRepeatTick()
            return
        }
        if (hasImage && !fatal) drawRepeatFrame()
        val afterMs = SystemClock.uptimeMillis()
        nextTickTargetMs = RepeatTickerSchedule.advanceAfterTick(
            nextTickTargetMs,
            afterMs,
            tickPeriodMs,
        )
        if (released || fatal) return
        handler.postDelayed(tickerRunnable, RepeatTickerSchedule.delayMs(nextTickTargetMs, afterMs))
    }

    /**
     * One ticker frame: redraws the latest captured texture into the encoder surface. When no new
     * capture arrived since the previous tick this is a duplicate frame with a fresh presentation
     * timestamp. A blocked swap or slow encoder delays the tick; the schedule then skips the missed
     * slots instead of bursting (handled by [RepeatTickerSchedule.advanceAfterTick]).
     */
    private fun drawRepeatFrame() {
        val duplicate = !frameDirty
        val nowNs = System.nanoTime()
        val presentationNs = maxOf(nowNs, lastPresentationNs + MIN_PRESENTATION_STEP_NS)
        try {
            drawQuad()
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationNs)
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                throw IllegalStateException(
                    "eglSwapBuffers failed (error=0x${Integer.toHexString(EGL14.eglGetError())})"
                )
            }
            lastPresentationNs = presentationNs
            renderedFrames++
            if (duplicate) duplicateFrames++
            val capturesAtDraw = capturedFrames
            if (capturesAtDraw > lastDrawCaptureCount) {
                val freshCaptures = capturesAtDraw - lastDrawCaptureCount
                if (freshCaptures > 1L) coalescedFrames += freshCaptures - 1L
                lastDrawCaptureCount = capturesAtDraw
            }
            frameDirty = false
            lastRenderElapsedMs = SystemClock.elapsedRealtime()
            consecutiveFailures = 0
        } catch (e: Throwable) {
            recordGlFailure("repeat draw", e)
        }
    }

    private fun recordGlFailure(where: String, e: Throwable) {
        glFailures++
        lastError = "$where: ${e.message ?: e.javaClass.simpleName}"
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_GL_FAILURES) {
            if (!fatal) {
                fatal = true
                AppLog.w(
                    "compositor: repeat feed failed ${consecutiveFailures}x in a row; stopping ticker",
                    e,
                )
            }
        } else if (consecutiveFailures == 1 || consecutiveFailures % 5 == 0) {
            AppLog.w("compositor: $where failed (${consecutiveFailures}x in a row)", e)
        }
    }

    /**
     * Recomputes the vertex scale that fits the source rectangle into the encode frame.
     *
     * The quad spans the whole clip volume; multiplying its x/y by these factors shrinks it to the
     * largest centred rectangle with the source's aspect ratio. Whichever axis is not scaled to 1
     * leaves black bars on the two opposite edges.
     */
    private fun recomputeScale() {
        val sourceAspect = sourceWidth.toFloat() / sourceHeight.toFloat()
        val encodeAspect = encodeWidth.toFloat() / encodeHeight.toFloat()
        if (sourceAspect > encodeAspect) {
            // Source is wider: fill width, bars top and bottom.
            scaleX = 1f
            scaleY = encodeAspect / sourceAspect
        } else {
            // Source is taller (a portrait phone in a landscape frame): fill height, bars sides.
            scaleX = sourceAspect / encodeAspect
            scaleY = 1f
        }
    }

    // ---- EGL / GL setup ---------------------------------------------------------------------

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0
        ) { "eglChooseConfig found no recordable RGBA8888 config" }
        val config = configs[0] ?: error("null EGL config")

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, outputSurface, surfaceAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed on the encoder surface" }

        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }
    }

    private fun initGl() {
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix")
        uScaleLoc = GLES20.glGetUniformLocation(program, "uScale")
        uTextureLoc = GLES20.glGetUniformLocation(program, "uTexture")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        Matrix.setIdentityM(stMatrix, 0)
    }

    private fun releaseEgl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        check(program != 0) { "glCreateProgram failed" }
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] == GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            "program link failed: $log"
        }
        // The shaders are no longer needed once linked into the program.
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "glCreateShader failed" }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] == GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            "shader compile failed: $log"
        }
        return shader
    }

    private companion object {
        /** EGL config attribute that marks a surface as safe for MediaCodec input. */
        const val EGL_RECORDABLE_ANDROID = 0x3142

        /** Upper bound for the optional repeat ticker (LG Cast uses 60 Hz). */
        const val MAX_REPEAT_FPS = 120

        /** Consecutive GL failures that mark the repeat feed dead; the caller can degrade. */
        const val MAX_CONSECUTIVE_GL_FAILURES = 10

        /** Keeps consecutive presentation timestamps strictly increasing for MediaCodec. */
        const val MIN_PRESENTATION_STEP_NS = 1_000_000L

        /** Bounded wait for GL cleanup so a blocked swap cannot hang teardown. */
        const val RELEASE_TIMEOUT_MS = 800L

        /** Bytes between consecutive vertices: 4 floats (x, y, u, v). */
        const val STRIDE = 4 * 4

        /**
         * Full clip-volume quad as a triangle strip: `(x, y, u, v)` per vertex.
         *
         * Positions span `[-1, 1]`; the vertex shader multiplies them by the fit scale. Texture
         * coordinates span `[0, 1]` and are transformed by the SurfaceTexture matrix.
         */
        val QUAD_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

        val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uStMatrix;
            uniform vec2 uScale;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition.xy * uScale, 0.0, 1.0);
                vTexCoord = (uStMatrix * aTexCoord).xy;
            }
        """.trimIndent()

        val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """.trimIndent()
    }
}

/**
 * Pure clock arithmetic for [LetterboxCompositor]'s optional repeat ticker.
 *
 * Android's [Handler] wakes on millisecond boundaries while a 60 Hz period is 16.666… ms. Keeping
 * the next target as a [Double] and rounding the delay up keeps the average rate at the requested
 * fps instead of drifting to 62.5 Hz (16 ms) or 58.8 Hz (17 ms). If a tick arrives more than one
 * period late (a blocked `eglSwapBuffers` or a slow encoder frame), the missed slots are skipped
 * and the target resynchronises to `now + period` instead of firing a catch-up burst.
 *
 * Exposed so the scheduling rules can be unit-tested on the JVM without a GL context.
 */
object RepeatTickerSchedule {
    /** Period of [fps] in milliseconds (fractional: 60 Hz → 16.666… ms). */
    fun periodMs(fps: Int): Double = 1_000.0 / fps.coerceAtLeast(1)

    /** Delay in milliseconds (at least 1) until [targetMs]; rounded up so ticks never fire early. */
    fun delayMs(targetMs: Double, nowMs: Long): Long =
        ceil(targetMs - nowMs.toDouble()).toLong().coerceAtLeast(1L)

    /**
     * Target for the tick after a draw at [nowMs]. Normally `targetMs + periodMs`; if that is
     * already in the past, whole missed periods are skipped and the schedule resyncs.
     */
    fun advanceAfterTick(targetMs: Double, nowMs: Long, periodMs: Double): Double {
        require(periodMs > 0.0) { "periodMs must be positive" }
        var next = targetMs + periodMs
        if (next <= nowMs.toDouble()) {
            val behindPeriods = floor((nowMs.toDouble() - next) / periodMs).toLong() + 1L
            next += behindPeriods * periodMs
            if (next <= nowMs.toDouble()) next = nowMs.toDouble() + periodMs
        }
        return next
    }

    /** True when a tick scheduled for [targetMs] woke early and must be re-posted without drawing. */
    fun firedEarly(targetMs: Double, nowMs: Long): Boolean =
        nowMs.toDouble() < targetMs - EARLY_EPSILON_MS

    private const val EARLY_EPSILON_MS = 0.5
}
