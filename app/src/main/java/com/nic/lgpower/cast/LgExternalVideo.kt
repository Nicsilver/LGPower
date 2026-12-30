package com.nic.lgpower.cast

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import app.castmirror.capture.LetterboxCompositor
import com.connectsdk.service.webos.lgcast.screenmirroring.service.MirroringService
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * LGPower's own 1080p60 H.264 encoder feeding LG's appcasting RTP pipeline.
 *
 * Why this exists: LG's bundled `VideoCaptureIF` (`com.lge.lib.lgcast.func.h`, inspected with
 * javap) records with `MediaRecorder` into an MPEG-TS pipe at a fixed **30 fps**, then parses TS
 * packets/PES/H.264 NALs back out in Java. The appcasting capability and RTP streamer, however,
 * are configured for **60 fps**, and LG chooses a RAM-dependent 1.5-6 Mbps bitrate. That mismatch
 * (30 fps MediaRecorder + TS/PES parser + 60 fps timestamps + low bitrate) shows up as stale blocks
 * and partial-frame artefacts on the TV.
 *
 * Instead, this class drives a MediaCodec surface encoder directly through a VirtualDisplay on the
 * MediaProjection that `MirroringService` already created (Android 14+ forbids reusing the consent
 * Intent for a second projection). It feeds Annex-B access units into the same
 * [MirroringService.injectVideoFrame] hook readycast uses for secondary displays, so the LG
 * appcasting receiver still gets SRTP/RTP + AAC audio from LG's pipeline:
 *
 *  - H.264 Main profile, 60 fps, 6 Mbps default target (1 s IDR, no B-frames; 8/12/16/24 Mbps
 *    selectable), limited-range BT.709 SDR. The 6 Mbps "Resilient" tier asks for CBR so packet
 *    rate stays smooth instead of bursting a huge VBR keyframe at once; the other tiers keep
 *    VBR and serve as the A/B comparison. Appcasting is unretransmitted SRTP/UDP, so fewer
 *    packets per frame directly means fewer damaged frames on the TV;
 *  - a GL [LetterboxCompositor] repeat feed between the VirtualDisplay and the encoder input surface:
 *    the VirtualDisplay only delivers frames when the screen changes (VFR, often ~36-46 fps while
 *    scrolling) and MTK's encoder ignores `KEY_REPEAT_PREVIOUS_FRAME_AFTER`, which starved the TV
 *    appcasting sink (GStreamer "video underrun!", missing reference macroblocks). The compositor's
 *    GL-thread ticker redraws the latest captured texture at a steady 60 Hz, inserting duplicate
 *    frames with fresh monotonic presentation timestamps so MediaCodec emits a steady 60 fps
 *    access-unit stream and the P-frame chain stays intact;
 *  - canvas fitted to the TV sink's 1080x1920 portrait / 1920x1080 landscape bounds and the phone
 *    display's current aspect (e.g. 864x1920 on a 1080x2400 portrait phone), advertised to the TV
 *    through `MirroringService.setExternalSource(...)` before PLAY;
 *  - SPS/PPS cached and repeated before the first few IDRs (matching LG's stock
 *    VideoCaptureIF, which sends them on the first five IDRs); every access unit is Annex-B;
 *  - presentation timestamps relative to `MirroringService.getStreamStartMs()`;
 *  - rotation rebuilds the encoder and pushes a new video capability (SET_PARAMETER) to the TV;
 *  - fallbacks: if EGL/GLES setup fails the VirtualDisplay feeds the encoder directly (the original
 *    VFR path, so LG Cast still works); if the GL feed fails or stalls mid-session the encoder
 *    degrades to that direct feed; if the encoder itself fails, [Listener.onFailed] lets
 *    [LgCastService] fall back to LG's stock 30 fps MediaRecorder capture;
 *  - failures that the direct feed cannot absorb are reported through [Listener.onFailed] so
 *    [LgCastService] can fall back to LG's stock `VideoCaptureIF` without ending the session.
 *
 * All listener callbacks run on the encoder thread; [LgCastService] marshals them to the main
 * thread before touching UI state.
 */
internal class LgExternalVideo(
    context: Context,
    private val listener: Listener,
) {
    /** Result and lifecycle callbacks; invoked on the encoder's handler thread. */
    interface Listener {
        /** First IDR has been injected: the stream is actually flowing. */
        fun onStarted(layout: Layout, bitrateBps: Int, profile: String)

        /** The encoder rebuilt for a display rotation and the TV was sent a new geometry. */
        fun onLayoutChanged(layout: Layout, bitrateBps: Int)

        /** The external encoder cannot continue; the caller should switch to LG's stock capture. */
        fun onFailed(reason: String)
    }

    /** Geometry advertised to the TV and used to configure the encoder and VirtualDisplay. */
    data class Layout(
        val width: Int,
        val height: Int,
        val orientation: String,
        val displayWidth: Int,
        val displayHeight: Int,
        val densityDpi: Int,
    ) {
        val isPortrait: Boolean get() = orientation == "portrait"
        val shortLabel: String get() = "${width}×${height}"
    }

    private data class EncoderInstance(
        val codec: MediaCodec,
        val surface: Surface,
        val bitrateBps: Int,
        val label: String,
    )

    private val appContext: Context = context.applicationContext
    private val displayManager: DisplayManager? =
        appContext.getSystemService(DisplayManager::class.java)
    private val densityDpi: Int = appContext.resources.displayMetrics.densityDpi

    @Volatile
    private var running = false
    @Volatile
    private var handlerThread: HandlerThread? = null
    @Volatile
    private var handler: Handler? = null
    @Volatile
    private var projection: MediaProjection? = null

    // Only touched on the encoder handler thread (or before it starts).
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var currentLayout: Layout? = null
    private var currentBitrate: Int = 0
    private var currentLowBurst: Boolean = false
    private var currentProfile: String = ""
    private var displayListenerRegistered = false

    // GL repeat compositor (steady 60 fps feed) and fallback state.
    private var compositor: LetterboxCompositor? = null
    private var feedMode: String = FEED_DIRECT
    private var glSetupFailures = 0L
    private var healthRunnable: Runnable? = null
    private var pipelineStartedAtMs = 0L

    // Interval statistics for the periodic stats line (reset every STATS_INTERVAL_MS / rotation).
    private var statsLastFramesInjected = 0L
    private var statsLastCompositorCaptured = 0L
    private var statsLastCompositorRendered = 0L
    private var statsLastCompositorDuplicates = 0L
    private var statsLastCompositorCoalesced = 0L
    private val ptsGaps = PtsGapTracker()

    // H.264 Annex-B state.
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var waitingForKeyFrame = true
    private var paramSetIdrsInjected = 0
    private var lastBuildDropReason: String? = null

    // Presentation timestamps relative to MirroringService.getStreamStartMs().
    private var streamStartMs: Long = 0L
    private var firstPtsUs: Long? = null
    private var firstArrivalElapsedMs: Long = 0L
    private var startOffsetMs: Long = 0L
    private var lastRelMs: Long = -1L
    private var lastPtsWarningAtMs: Long = 0L

    // Diagnostics.
    private var framesInjected = 0L
    private var keyFramesInjected = 0L
    private var bytesInjected = 0L
    private val keyFrames = KeyFrameTracker()
    // Per-interval access-unit sizes: large IDRs/P-frames turn into bursts of UDP packets,
    // and appcasting cannot retransmit lost ones, so size spikes matter for the TV's decoder.
    private var intervalFrames = 0L
    private var intervalBytes = 0L
    private var intervalMaxFrameBytes = 0
    private var intervalMaxKeyBytes = 0
    private var framesDropped = 0L
    private var lastStatsAtMs = 0L
    private var lastDropLogAtMs = 0L
    private var startedCallbackSent = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            // Delivered on the encoder handler: safe to rebuild directly.
            checkRotation()
        }
    }

    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (codec !== this@LgExternalVideo.codec) {
                runCatching { codec.releaseOutputBuffer(index, false) }
                return
            }
            try {
                handleOutputBuffer(codec, index, info)
            } catch (e: Throwable) {
                Log.e(TAG, "external video: output processing failed", e)
                failAndRelease("output processing failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                runCatching { codec.releaseOutputBuffer(index, false) }
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (codec !== this@LgExternalVideo.codec) return
            Log.e(
                TAG,
                "external video: encoder error recoverable=${e.isRecoverable} " +
                    "diagnostic=${e.diagnosticInfo}",
                e,
            )
            failAndRelease("encoder error: ${e.diagnosticInfo ?: e.message}")
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (codec !== this@LgExternalVideo.codec) return
            Log.i(
                TAG,
                "external video: output format $format" +
                    " [mime=${format.getString(MediaFormat.KEY_MIME)}" +
                    " profile=${format.optInt(MediaFormat.KEY_PROFILE)}" +
                    " level=${format.optInt(MediaFormat.KEY_LEVEL)}" +
                    " range=${format.optInt(MediaFormat.KEY_COLOR_RANGE)}" +
                    " standard=${format.optInt(MediaFormat.KEY_COLOR_STANDARD)}" +
                    " transfer=${format.optInt(MediaFormat.KEY_COLOR_TRANSFER)}" +
                    " bitrate=${format.optInt(MediaFormat.KEY_BIT_RATE)}" +
                    " bitrateMode=${format.optInt(MediaFormat.KEY_BITRATE_MODE)}" +
                    " intraRefresh=${format.optInt(KEY_INTRA_REFRESH_PERIOD)}" +
                    " fps=${format.optInt(MediaFormat.KEY_FRAME_RATE)}]",
            )
            val outputBitrateMode = format.optInt(MediaFormat.KEY_BITRATE_MODE)
            if (currentProfile.contains("cbr") &&
                outputBitrateMode != MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            ) {
                Log.w(
                    TAG,
                    "external video: requested CBR but encoder reports bitrate-mode=$outputBitrateMode; " +
                        "rate control fell back to the vendor default",
                )
            }
            // Some vendor encoders only expose SPS/PPS in csd-0/csd-1 here instead of a
            // BUFFER_FLAG_CODEC_CONFIG buffer; cache them so the first IDR can carry them.
            if (sps == null || pps == null) {
                for (key in CSD_KEYS) {
                    val bytes = runCatching {
                        val buffer = format.getByteBuffer(key) ?: return@runCatching null
                        val dup = buffer.duplicate()
                        ByteArray(dup.remaining()).also { dup.get(it) }
                    }.getOrNull() ?: continue
                    if (bytes.isNotEmpty()) cacheParameterSets(bytes, "format:$key")
                }
            }
        }
    }

    /**
     * Starts encoding into LG's external-video sink. Returns false when no projection/layout is
     * available; asynchronous failures arrive through [Listener.onFailed].
     */
    fun start(
        projection: MediaProjection?,
        layout: Layout,
        bitrateBps: Int,
        lowBurst: Boolean = false,
    ): Boolean {
        if (running) return false
        if (projection == null) {
            Log.e(TAG, "external video: no MediaProjection available")
            return false
        }
        if (layout.width <= 0 || layout.height <= 0 || bitrateBps <= 0) {
            Log.e(TAG, "external video: invalid layout ${layout.width}x${layout.height} @ $bitrateBps")
            return false
        }
        this.projection = projection
        this.currentLayout = layout
        this.currentBitrate = bitrateBps
        this.currentLowBurst = lowBurst
        this.streamStartMs = MirroringService.getStreamStartMs().let {
            if (it > 0) it else SystemClock.elapsedRealtime()
        }
        running = true
        val thread = HandlerThread("lgcast-external-video").apply { start() }
        handlerThread = thread
        val h = Handler(thread.looper)
        handler = h
        h.post { startPipeline(layout) }
        return true
    }

    /**
     * Stops the encoder and releases the VirtualDisplay/surface. Safe to call from any thread and
     * more than once; blocks briefly (up to ~1.2 s) when called off the encoder thread.
     */
    fun stop() {
        running = false
        val h = handler
        val t = handlerThread
        if (h == null && t == null && codec == null && compositor == null) return
        if (h != null && Thread.currentThread() !== t) {
            val latch = CountDownLatch(1)
            val posted = h.post {
                releasePipelineLocked("stop")
                latch.countDown()
            }
            if (posted) {
                val released = runCatching { latch.await(1200, TimeUnit.MILLISECONDS) }
                    .getOrDefault(false)
                if (!released) {
                    Log.w(TAG, "external video: release timed out after 1200ms; continuing teardown")
                }
            } else {
                releasePipelineLocked("stop")
            }
            runCatching { t?.quitSafely() }
            runCatching { t?.join(300) }
        } else {
            releasePipelineLocked("stop")
            runCatching { t?.quitSafely() }
        }
        handler = null
        handlerThread = null
    }

    // ---------------------------------------------------------------------------------------
    // Pipeline lifecycle (encoder thread)
    // ---------------------------------------------------------------------------------------

    private fun startPipeline(advertised: Layout) {
        if (!running) return
        try {
            val h = handler ?: return
            val fresh = computeLayout(appContext) ?: advertised
            currentLayout = fresh
            Log.i(
                TAG,
                "external video: starting encoder ${fresh.width}x${fresh.height}@$FRAME_RATE " +
                    "(${fresh.orientation}, display ${fresh.displayWidth}x${fresh.displayHeight}) " +
                    "requested=${currentBitrate / 1_000_000}Mbps lowBurst=$currentLowBurst",
            )

            val instance = createEncoder(fresh, currentBitrate)
                ?: throw IllegalStateException(
                    "no H.264 surface encoder accepted ${fresh.width}x${fresh.height}@$FRAME_RATE" +
                        " (lowBurst=$currentLowBurst)",
                )
            codec = instance.codec
            inputSurface = instance.surface
            currentBitrate = instance.bitrateBps
            currentProfile = instance.label
            feedMode = FEED_GL_REPEAT
            sps = null
            pps = null
            waitingForKeyFrame = true
            paramSetIdrsInjected = 0

            registerDisplayListener(h)
            if (!running) {
                // Stop was requested while the codec was being created.
                releasePipelineLocked("stop during start")
                return
            }

            // Start the codec before EGL/the VirtualDisplay so no input buffer is queued into a
            // codec that has not started (Chromecast does the same in VideoEncoderFrameSource).
            instance.codec.start()

            // VirtualDisplay → SurfaceTexture → fixed 60 Hz swaps → encoder input surface.
            // If EGL/GLES setup fails, keep the original direct VirtualDisplay→encoder feed.
            val comp = createCompositor(instance.surface, fresh)
            compositor = comp
            feedMode = if (comp != null) FEED_GL_REPEAT else FEED_DIRECT
            var vd = createVirtualDisplay(fresh, comp?.inputSurface ?: instance.surface, h)
            if (vd == null && comp != null) {
                Log.w(
                    TAG,
                    "external video: VirtualDisplay rejected the GL input surface; " +
                        "retrying with the direct encoder surface",
                )
                glSetupFailures++
                compositor = null
                feedMode = FEED_DIRECT
                runCatching { comp.release() }
                vd = createVirtualDisplay(fresh, instance.surface, h)
            }
            if (vd == null) {
                throw IllegalStateException("MediaProjection.createVirtualDisplay returned null")
            }
            virtualDisplay = vd
            if (!running) {
                releasePipelineLocked("stop during start")
                return
            }
            pipelineStartedAtMs = SystemClock.elapsedRealtime()
            resetStatsWindow(pipelineStartedAtMs)
            armHealthCheck(h)
            Log.i(
                TAG,
                "external video: pipeline running ${fresh.width}x${fresh.height}@$FRAME_RATE " +
                    "${currentBitrate / 1_000_000}Mbps (${currentProfile}) mode=$feedMode " +
                    "compositor=${compositor != null}",
            )

            // The display may have rotated between preflight and PLAY; keep the TV in sync.
            if (fresh.width != advertised.width || fresh.height != advertised.height ||
                fresh.orientation != advertised.orientation
            ) {
                Log.i(
                    TAG,
                    "external video: layout changed before start (${advertised.shortLabel} → " +
                        "${fresh.shortLabel}); pushing capability update",
                )
                pushLayoutToTv()
                listener.onLayoutChanged(fresh, currentBitrate)
            }
            // Catch a rotation that landed between computeLayout() and codec.start().
            checkRotation()
        } catch (e: Throwable) {
            Log.e(TAG, "external video: pipeline start failed", e)
            failAndRelease("start failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Creates the GL repeat compositor that turns the VirtualDisplay's variable-rate captures into
     * a steady 60 fps encoder feed. Returns null when EGL/GLES setup fails; the caller then feeds
     * the VirtualDisplay straight into the encoder (the original VFR path, so LG Cast still works).
     */
    private fun createCompositor(encoderSurface: Surface, layout: Layout): LetterboxCompositor? {
        return try {
            val comp = LetterboxCompositor(
                outputSurface = encoderSurface,
                encodeWidth = layout.width,
                encodeHeight = layout.height,
                // The VirtualDisplay renders at the encode canvas size (same aspect as the display),
                // so the compositor is a same-size GL bridge: no extra display-composition cost and
                // no scaling artefacts. Its letterbox fit still protects odd aligned aspects.
                initialSourceWidth = layout.width,
                initialSourceHeight = layout.height,
                repeatFps = FRAME_RATE,
            )
            Log.i(
                TAG,
                "external video: GL repeat compositor active (${layout.width}x${layout.height} " +
                    "canvas → ${FRAME_RATE} Hz ticker → encoder)",
            )
            comp
        } catch (e: Throwable) {
            glSetupFailures++
            Log.w(
                TAG,
                "external video: GL compositor setup failed for ${layout.shortLabel}; " +
                    "falling back to direct VirtualDisplay→encoder feed",
                e,
            )
            null
        }
    }

    private fun createVirtualDisplay(layout: Layout, surface: Surface, h: Handler): VirtualDisplay? =
        projection?.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            layout.width,
            layout.height,
            layout.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            h,
        )

    private fun registerDisplayListener(h: Handler) {
        if (displayListenerRegistered) return
        runCatching { displayManager?.registerDisplayListener(displayListener, h) }
            .onSuccess { displayListenerRegistered = true }
            .onFailure { Log.w(TAG, "external video: could not watch for rotation", it) }
    }

    private fun checkRotation() {
        if (!running) return
        val old = currentLayout ?: return
        val fresh = computeLayout(appContext) ?: return
        if (fresh.width == old.width && fresh.height == old.height &&
            fresh.orientation == old.orientation
        ) {
            return
        }
        Log.i(
            TAG,
            "external video: display rotated ${old.width}x${old.height} (${old.orientation}) → " +
                "${fresh.width}x${fresh.height} (${fresh.orientation})",
        )
        rebuildForLayout(fresh)
    }

    private fun rebuildForLayout(newLayout: Layout) {
        val vd = virtualDisplay ?: return
        val oldCodec = codec ?: return
        val oldSurface = inputSurface ?: return
        val oldLayout = currentLayout ?: return
        val oldCompositor = compositor

        val created = createEncoder(newLayout, currentBitrate)
        if (created == null) {
            Log.e(
                TAG,
                "external video: rotation encoder rejected ${newLayout.width}x${newLayout.height}; " +
                    "keeping ${oldLayout.width}x${oldLayout.height}",
            )
            return
        }
        var newCompositor: LetterboxCompositor? = null
        try {
            created.codec.start()
            newCompositor = createCompositor(created.surface, newLayout)
            val newVdSurface = newCompositor?.inputSurface ?: created.surface
            vd.setSurface(null)
            vd.resize(newLayout.width, newLayout.height, newLayout.densityDpi)
            vd.setSurface(newVdSurface)
        } catch (e: Throwable) {
            Log.e(TAG, "external video: rotation swap failed; restoring old encoder", e)
            runCatching { created.codec.stop() }
            runCatching { created.codec.release() }
            runCatching { created.surface.release() }
            newCompositor?.let { runCatching { it.release() } }
            val restored = runCatching {
                vd.resize(oldLayout.width, oldLayout.height, oldLayout.densityDpi)
                vd.setSurface(oldCompositor?.inputSurface ?: oldSurface)
            }.isSuccess
            if (!restored) {
                Log.e(TAG, "external video: could not restore old encoder after rotation swap failure")
                failAndRelease("rotation swap failed and old encoder could not be restored")
            }
            return
        }

        // The new pipeline is attached to the TV; tear down the old one (its ticker stops here).
        runCatching { oldCompositor?.release() }
        runCatching { oldCodec.stop() }
        runCatching { oldCodec.release() }
        runCatching { oldSurface.release() }

        codec = created.codec
        inputSurface = created.surface
        compositor = newCompositor
        feedMode = if (newCompositor != null) FEED_GL_REPEAT else FEED_DIRECT
        currentLayout = newLayout
        currentBitrate = created.bitrateBps
        currentProfile = created.label
        sps = null
        pps = null
        waitingForKeyFrame = true
        paramSetIdrsInjected = 0
        // The new encoder restarts its presentation clock; delivered-PTS tracking stays continuous
        // so a large rotation gap is still visible in the session worst-case diagnostics.
        ptsGaps.resetEncoderClock()
        resetStatsWindow(SystemClock.elapsedRealtime())
        handler?.let { armHealthCheck(it) }
        Log.i(
            TAG,
            "external video: encoder rebuilt ${newLayout.width}x${newLayout.height}@$FRAME_RATE " +
                "${currentBitrate / 1_000_000}Mbps (${currentProfile}) mode=$feedMode " +
                "compositor=${compositor != null}",
        )
        pushLayoutToTv()
        listener.onLayoutChanged(newLayout, currentBitrate)
    }

    private fun pushLayoutToTv() {
        val layout = currentLayout ?: return
        // The static geometry is updated immediately; MirroringService posts SET_PARAMETER to the TV.
        MirroringService.updateExternalSource(
            layout.width,
            layout.height,
            currentBitrate,
            layout.width,
            layout.height,
            layout.orientation,
        )
    }

    // ---------------------------------------------------------------------------------------
    // GL feed health: degrade to the direct VirtualDisplay→encoder path if the ticker dies
    // ---------------------------------------------------------------------------------------

    private fun armHealthCheck(h: Handler) {
        cancelHealthCheck()
        val runnable = object : Runnable {
            override fun run() {
                if (!running) return
                if (checkCompositorHealth()) {
                    handler?.postDelayed(this, HEALTH_INTERVAL_MS)
                }
            }
        }
        healthRunnable = runnable
        h.postDelayed(runnable, HEALTH_INTERVAL_MS)
    }

    private fun cancelHealthCheck() {
        healthRunnable?.let { r -> handler?.removeCallbacks(r) }
        healthRunnable = null
    }

    /** Returns true while the health check should keep polling (i.e. the GL feed is still active). */
    private fun checkCompositorHealth(): Boolean {
        val comp = compositor ?: return false
        val stats = comp.snapshot()
        if (stats.fatal) {
            Log.w(
                TAG,
                "external video: GL feed failed (glFailures=${stats.glFailures}, " +
                    "lastError=${stats.lastError}); degrading to direct VirtualDisplay feed",
            )
            degradeToDirectLocked("GL feed fatal: ${stats.lastError ?: "unknown GL failure"}")
            return compositor != null
        }
        val now = SystemClock.elapsedRealtime()
        if (stats.renderedFrames > 0L && now - stats.lastRenderElapsedMs > COMPOSITOR_STALL_MS) {
            val stalledMs = now - stats.lastRenderElapsedMs
            Log.w(
                TAG,
                "external video: GL ticker stalled ${stalledMs}ms (rendered=${stats.renderedFrames}, " +
                    "captured=${stats.capturedFrames}, dup=${stats.duplicateFrames}); " +
                    "degrading to direct VirtualDisplay feed",
            )
            degradeToDirectLocked("ticker stalled ${stalledMs}ms")
            return compositor != null
        }
        return true
    }

    /**
     * Runtime fallback for the GL feed: switch the VirtualDisplay from the compositor's input
     * SurfaceTexture back to the encoder input surface directly. The TV keeps receiving frames (at
     * the VirtualDisplay's variable rate, which is still better than a frozen or stock 30 fps
     * stream) until the session ends. A failure here reports through onFailed → stock fallback.
     */
    private fun degradeToDirectLocked(reason: String) {
        val comp = compositor ?: return
        val vd = virtualDisplay
        val encoderSurface = inputSurface
        if (vd == null || encoderSurface == null) {
            compositor = null
            runCatching { comp.release() }
            failAndRelease("GL feed failed ($reason)")
            return
        }
        try {
            // Detach the VirtualDisplay and stop the GL ticker before re-attaching it to the encoder
            // surface, so the two producers never write into the same encoder BufferQueue at once.
            vd.setSurface(null)
        } catch (e: Throwable) {
            Log.e(TAG, "external video: could not detach VirtualDisplay from GL input surface", e)
            compositor = null
            runCatching { comp.release() }
            failAndRelease("GL-to-direct switch failed: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        compositor = null
        feedMode = FEED_DIRECT
        runCatching { comp.release() }
        try {
            vd.setSurface(encoderSurface)
        } catch (e: Throwable) {
            Log.e(TAG, "external video: could not attach VirtualDisplay to direct encoder surface", e)
            failAndRelease("GL-to-direct switch failed: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        Log.w(
            TAG,
            "external video: degraded to direct VirtualDisplay→encoder feed ($reason); " +
                "GL ticker stopped (VFR frames until the session ends)",
        )
        requestSyncFrame()
    }

    /** Asks the encoder for a fresh IDR, e.g. after switching the feed source. */
    private fun requestSyncFrame() {
        val c = codec ?: return
        runCatching {
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            c.setParameters(params)
        }.onFailure { Log.w(TAG, "external video: sync frame request failed", it) }
    }

    private fun failAndRelease(reason: String) {
        if (!running && codec == null && virtualDisplay == null && compositor == null) return
        running = false
        releasePipelineLocked("failure")
        val t = handlerThread
        handler = null
        handlerThread = null
        runCatching { t?.quitSafely() }
        listener.onFailed(reason)
    }

    /** Releases VirtualDisplay/encoder resources; idempotent, encoder thread (or stop path). */
    private fun releasePipelineLocked(reason: String) {
        cancelHealthCheck()
        if (displayListenerRegistered) {
            displayListenerRegistered = false
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        }
        val compStats = compositor?.snapshot()
        virtualDisplay?.let { vd ->
            runCatching { vd.setSurface(null) }
            runCatching { vd.release() }
        }
        virtualDisplay = null
        // Stop the repeat ticker/GL context before stopping the encoder; release() is bounded so a
        // blocked swap cannot hang teardown (stopping the codec afterwards unblocks it).
        compositor?.let { comp -> runCatching { comp.release() } }
        compositor = null
        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null
        inputSurface?.let { s -> runCatching { s.release() } }
        inputSurface = null
        sps = null
        pps = null
        waitingForKeyFrame = true
        paramSetIdrsInjected = 0
        firstPtsUs = null
        lastRelMs = -1L
        val worstDeliveredGapMs = ptsGaps.sessionMaxDeliveredGapMs
        val worstEncoderGapMs = ptsGaps.sessionMaxEncoderGapMs
        val keySession = keyFrames.sessionSnapshot()
        ptsGaps.resetAll()
        keyFrames.resetAll()
        val glFailuresTotal = glSetupFailures + (compStats?.glFailures ?: 0L)
        Log.i(
            TAG,
            "external video: pipeline released ($reason; mode=$feedMode frames=$framesInjected " +
                "key=$keyFramesInjected dropped=$framesDropped bytes=$bytesInjected " +
                "keyAvg=${keySession.avgBytes}B keyMax=${keySession.maxBytes}B " +
                "keyGapMax=${keySession.maxIntervalMs}ms " +
                "dup=${compStats?.duplicateFrames ?: 0L} coalesced=${compStats?.coalescedFrames ?: 0L} " +
                "glFail=$glFailuresTotal worstPtsGap=${worstDeliveredGapMs}ms " +
                "worstEncPtsGap=${worstEncoderGapMs}ms lowBurst=$currentLowBurst)",
        )
    }

    // ---------------------------------------------------------------------------------------
    // Encoder configuration
    // ---------------------------------------------------------------------------------------

    /**
     * Tries a ladder of reasonable H.264 configurations and returns the first one the vendor
     * encoder accepts. In low-burst mode CBR comes first, then the standard VBR attempts; any
     * rejected configuration falls through to the next one. Main/4.2/limited-BT.709 first, then
     * progressively safer fallbacks.
     */
    private fun createEncoder(layout: Layout, requestedBitrate: Int): EncoderInstance? {
        for (bitrate in bitrateLadder(requestedBitrate)) {
            for ((label, format) in formatAttempts(layout, bitrate, currentLowBurst)) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createEncoderByType(VIDEO_MIME)
                    codec.setCallback(
                        codecCallback,
                        handler ?: throw IllegalStateException("encoder handler missing"),
                    )
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val surface = codec.createInputSurface()
                    Log.i(
                        TAG,
                        "external video: encoder configured $label ${layout.width}x${layout.height}@$FRAME_RATE " +
                            "${bitrate / 1_000_000}Mbps lowBurst=$currentLowBurst",
                    )
                    return EncoderInstance(codec, surface, bitrate, label)
                } catch (e: Throwable) {
                    Log.w(
                        TAG,
                        "external video: encoder rejected $label @ ${bitrate / 1_000_000}Mbps: " +
                            "${e.message ?: e.javaClass.simpleName}",
                    )
                    runCatching { codec?.release() }
                }
            }
        }
        return null
    }

    private fun bitrateLadder(requested: Int): List<Int> =
        listOf(
            requested,
            24_000_000,
            16_000_000,
            12_000_000,
            8_000_000,
            6_000_000,
        )
            .filter { it <= requested && it >= 6_000_000 }
            .distinct()
            .sortedDescending()

    // ---------------------------------------------------------------------------------------
    // Frame parsing / injection
    // ---------------------------------------------------------------------------------------

    private fun handleOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        val buffer = codec.getOutputBuffer(index) ?: return
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val data = ByteArray(info.size)
        buffer.get(data)
        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (isConfig) {
            cacheParameterSets(data, "codec-config")
            return
        }
        val nals = normalizeNals(data)
        if (nals.isEmpty()) {
            dropFrame("output buffer had no H.264 NALs (${data.size}B)")
            return
        }
        val au = buildAccessUnit(nals, isKey)
        if (au == null) {
            dropFrame(
                lastBuildDropReason
                    ?: "frame not sendable yet (waitingForKeyFrame=$waitingForKeyFrame, size=${data.size}B)",
            )
            return
        }
        if (!MirroringService.isExternalSinkReady()) {
            dropFrame("RTP video sink is not ready")
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        val ptsMs = nextPtsMs(info.presentationTimeUs, nowElapsed)
        ptsGaps.record(info.presentationTimeUs, ptsMs)
        MirroringService.injectVideoFrame(au, ptsMs)

        framesInjected++
        bytesInjected += au.size
        val key = isKey || containsIdr(nals)
        intervalFrames++
        intervalBytes += au.size
        if (au.size > intervalMaxFrameBytes) intervalMaxFrameBytes = au.size
        if (key) {
            keyFramesInjected++
            if (au.size > intervalMaxKeyBytes) intervalMaxKeyBytes = au.size
            keyFrames.record(ptsMs, au.size)
        }
        if (!startedCallbackSent) {
            startedCallbackSent = true
            val layout = currentLayout
            Log.i(
                TAG,
                "external video: first IDR injected (${au.size}B, pts=${ptsMs}ms, " +
                    "sps=${sps?.size}B pps=${pps?.size}B, ${currentLayout?.shortLabel}@$FRAME_RATE " +
                    "${currentBitrate / 1_000_000}Mbps, mode=$feedMode, " +
                    "firstIdrAfter=${nowElapsed - pipelineStartedAtMs}ms, " +
                    "compositor=${compositor != null})",
            )
            if (layout != null) listener.onStarted(layout, currentBitrate, currentProfile)
        }
        val now = SystemClock.elapsedRealtime()
        logStatsIfDue(now, ptsMs)
    }

    /** Resets the per-interval counters used by the periodic stats line. */
    private fun resetStatsWindow(nowElapsedMs: Long) {
        val compStats = compositor?.snapshot()
        lastStatsAtMs = nowElapsedMs
        statsLastFramesInjected = framesInjected
        statsLastCompositorCaptured = compStats?.capturedFrames ?: 0L
        statsLastCompositorRendered = compStats?.renderedFrames ?: 0L
        statsLastCompositorDuplicates = compStats?.duplicateFrames ?: 0L
        statsLastCompositorCoalesced = compStats?.coalescedFrames ?: 0L
        intervalFrames = 0L
        intervalBytes = 0L
        intervalMaxFrameBytes = 0
        intervalMaxKeyBytes = 0
        keyFrames.resetInterval()
        ptsGaps.resetInterval()
    }

    /**
     * Periodic diagnostics: delivered fps, capture fps, ticker duplicates/coalesced captures, GL
     * failures and the worst PTS gaps in the interval. In `mode=gl60` a healthy loop looks like
     * `deliveredFps≈60 renderedFps≈60 captureFps≈30-45 dup≈20-30` (static/moving mix);
     * in `mode=direct` only the delivered/capture-independent fields are available.
     */
    private fun logStatsIfDue(nowElapsedMs: Long, lastPtsMs: Long) {
        if (nowElapsedMs - lastStatsAtMs < STATS_INTERVAL_MS) return
        val intervalMs = (nowElapsedMs - lastStatsAtMs).coerceAtLeast(1L)
        val compStats = compositor?.snapshot()
        val glFailuresTotal = glSetupFailures + (compStats?.glFailures ?: 0L)
        val framesDelta = framesInjected - statsLastFramesInjected
        val deliveredFps = framesDelta * 1000.0 / intervalMs
        val avgFrameBytes = if (intervalFrames > 0) intervalBytes / intervalFrames else 0L
        val keyStats = keyFrames.snapshot()
        val elapsed = if (nowElapsedMs > streamStartMs) nowElapsedMs - streamStartMs else 1L
        val mbps = bytesInjected * 8.0 / elapsed / 1000.0
        val feedText = if (compStats != null) {
            val captureFps = (compStats.capturedFrames - statsLastCompositorCaptured) * 1000.0 / intervalMs
            val renderedFps = (compStats.renderedFrames - statsLastCompositorRendered) * 1000.0 / intervalMs
            val duplicateDelta = compStats.duplicateFrames - statsLastCompositorDuplicates
            val coalescedDelta = compStats.coalescedFrames - statsLastCompositorCoalesced
            "mode=$feedMode renderedFps=${"%.1f".format(renderedFps)} " +
                "captureFps=${"%.1f".format(captureFps)} dup=$duplicateDelta " +
                "coalesced=$coalescedDelta"
        } else {
            "mode=$feedMode"
        }
        Log.i(
            TAG,
            "external video: stats frames=$framesInjected deliveredFps=${"%.1f".format(deliveredFps)} " +
                "$feedText key=$keyFramesInjected dropped=$framesDropped glFail=$glFailuresTotal " +
                "keyGapMax=${keyStats.maxIntervalMs}ms " +
                "keyAvg=${keyStats.avgBytes}B " +
                "maxPtsGap=${ptsGaps.intervalMaxDeliveredGapMs}ms " +
                "maxEncPtsGap=${ptsGaps.intervalMaxEncoderGapMs}ms " +
                "frameAvg=${avgFrameBytes}B frameMax=${intervalMaxFrameBytes}B " +
                "keyMax=${intervalMaxKeyBytes}B " +
                "avg=${"%.1f".format(mbps)}Mbps target=${currentBitrate / 1_000_000}Mbps " +
                "${currentLayout?.shortLabel}@$FRAME_RATE profile=$currentProfile " +
                "lowBurst=$currentLowBurst lastPts=${lastPtsMs}ms",
        )
        statsLastFramesInjected = framesInjected
        intervalFrames = 0L
        intervalBytes = 0L
        intervalMaxFrameBytes = 0
        intervalMaxKeyBytes = 0
        keyFrames.resetInterval()
        if (compStats != null) {
            statsLastCompositorCaptured = compStats.capturedFrames
            statsLastCompositorRendered = compStats.renderedFrames
            statsLastCompositorDuplicates = compStats.duplicateFrames
            statsLastCompositorCoalesced = compStats.coalescedFrames
        }
        ptsGaps.resetInterval()
        lastStatsAtMs = nowElapsedMs
    }

    /**
     * Builds one Annex-B access unit. Parameter sets are stripped and re-inserted before every
     * IDR; delta frames are held back until an IDR with SPS/PPS has gone out.
     */
    private fun buildAccessUnit(nals: List<ByteArray>, isKeyFrame: Boolean): ByteArray? {
        lastBuildDropReason = null
        val payload = ArrayList<ByteArray>(nals.size)
        var hasVcl = false
        var hasIdr = false
        var sawParamSets = false
        for (nal in nals) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                NAL_SPS -> {
                    sps = nal.copyOf()
                    sawParamSets = true
                }
                NAL_PPS -> {
                    pps = nal.copyOf()
                    sawParamSets = true
                }
                NAL_IDR -> {
                    hasVcl = true
                    hasIdr = true
                    payload.add(nal)
                }
                NAL_SLICE -> {
                    hasVcl = true
                    payload.add(nal)
                }
                else -> payload.add(nal)
            }
        }
        if (!hasVcl) {
            if (sawParamSets) Log.i(TAG, "external video: cached SPS=${sps?.size}B PPS=${pps?.size}B")
            return null
        }
        val key = isKeyFrame || hasIdr
        if (key) {
            val cachedSps = sps
            val cachedPps = pps
            // LG's stock VideoCaptureIF sends its cached SPS/PPS ahead of the first five IDRs
            // only; repeating them on every IDR is not what the receiver sees from its own
            // sender. The RTP setup's codec_data already carries the parameter sets.
            val includeParamSets = paramSetIdrsInjected < PARAM_SET_IDR_COUNT
            if (includeParamSets && (cachedSps == null || cachedPps == null)) {
                lastBuildDropReason =
                    "IDR without SPS/PPS (sps=${cachedSps?.size} pps=${cachedPps?.size})"
                return null
            }
            val out = ByteArrayOutputStream(
                (if (includeParamSets) (cachedSps?.size ?: 0) + (cachedPps?.size ?: 0) else 0) +
                    32 + payload.sumOf { it.size + 4 },
            )
            if (includeParamSets && cachedSps != null && cachedPps != null) {
                writeStartCode(out)
                out.write(cachedSps)
                writeStartCode(out)
                out.write(cachedPps)
                paramSetIdrsInjected++
            }
            for (nal in payload) {
                writeStartCode(out)
                out.write(nal)
            }
            waitingForKeyFrame = false
            return out.toByteArray()
        }
        if (waitingForKeyFrame) {
            lastBuildDropReason = "delta frame before the first IDR with SPS/PPS"
            return null
        }
        val out = ByteArrayOutputStream(32 + payload.sumOf { it.size + 4 })
        for (nal in payload) {
            writeStartCode(out)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun cacheParameterSets(data: ByteArray, source: String) {
        val units = splitAnnexB(data).ifEmpty { splitLengthPrefixed(data) ?: listOf(data) }
        for (nal in units) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                NAL_SPS -> {
                    sps = nal.copyOf()
                    Log.i(TAG, "external video: cached SPS (${sps?.size}B) from $source")
                }
                NAL_PPS -> {
                    pps = nal.copyOf()
                    Log.i(TAG, "external video: cached PPS (${pps?.size}B) from $source")
                }
            }
        }
    }

    private fun normalizeNals(data: ByteArray): List<ByteArray> {
        val annexB = splitAnnexB(data)
        if (annexB.isNotEmpty()) return annexB
        // Some vendor encoders emit AVCC-style length-prefixed output; convert defensively.
        val lengthPrefixed = splitLengthPrefixed(data)
        if (lengthPrefixed != null) {
            Log.w(TAG, "external video: converted length-prefixed encoder output to Annex-B")
            return lengthPrefixed
        }
        return emptyList()
    }

    private fun containsIdr(nals: List<ByteArray>): Boolean =
        nals.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == NAL_IDR }

    private fun writeStartCode(out: ByteArrayOutputStream) {
        out.write(0)
        out.write(0)
        out.write(0)
        out.write(1)
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        val codeLengths = ArrayList<Int>()
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i)
                    codeLengths.add(3)
                    i += 3
                    continue
                }
                if (i + 4 <= data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i)
                    codeLengths.add(4)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val from = starts[idx] + codeLengths[idx]
            val to = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            if (to > from) out.add(data.copyOfRange(from, to))
        }
        return out
    }

    private fun splitLengthPrefixed(data: ByteArray): List<ByteArray>? {
        val units = ArrayList<ByteArray>(4)
        var i = 0
        while (i + 4 <= data.size) {
            val length = ((data[i].toInt() and 0xFF) shl 24) or
                ((data[i + 1].toInt() and 0xFF) shl 16) or
                ((data[i + 2].toInt() and 0xFF) shl 8) or
                (data[i + 3].toInt() and 0xFF)
            if (length <= 0 || length > data.size - i - 4) return null
            units.add(data.copyOfRange(i + 4, i + 4 + length))
            i += 4 + length
        }
        return if (i == data.size && units.isNotEmpty()) units else null
    }

    /**
     * Converts encoder PTS (arbitrary monotonic clock) into milliseconds relative to
     * `MirroringService.getStreamStartMs()`. Using the first frame's PTS as the base makes this
     * independent of whether MediaCodec timestamps use CLOCK_MONOTONIC or CLOCK_BOOTTIME; the
     * initial offset captures the encoder startup delay relative to PLAY. A PTS jump/restart
     * (e.g. after an encoder rebuild) continues at frame pace instead of producing a huge or
     * backwards RTP timestamp.
     */
    private fun nextPtsMs(framePtsUs: Long, arrivalElapsedMs: Long): Long {
        val first = firstPtsUs
        if (first == null) {
            firstPtsUs = framePtsUs
            firstArrivalElapsedMs = arrivalElapsedMs
            startOffsetMs = (arrivalElapsedMs - streamStartMs).coerceAtLeast(0L)
            lastRelMs = 0L
            Log.i(
                TAG,
                "external video: PTS base firstPtsUs=$framePtsUs streamStartMs=$streamStartMs " +
                    "offset=${startOffsetMs}ms",
            )
            return startOffsetMs
        }
        val rawRel = (framePtsUs - first) / 1000L
        val arrivalRel = (arrivalElapsedMs - firstArrivalElapsedMs).coerceAtLeast(0L)
        var rel = rawRel
        // MediaCodec can hand out duplicate PTS for repeated previous frames on a static screen,
        // and a rebuilt encoder can restart its clock. Keep RTP timestamps strictly increasing
        // and close to wall-clock pacing when that happens.
        if (rawRel <= lastRelMs || rawRel > arrivalRel + 2_000L) {
            rel = maxOf(lastRelMs + 1L, arrivalRel)
            firstPtsUs = framePtsUs - rel * 1000L
            val now = SystemClock.elapsedRealtime()
            if (now - lastPtsWarningAtMs > 2_000L) {
                lastPtsWarningAtMs = now
                Log.w(
                    TAG,
                    "external video: PTS discontinuity (rawRel=${rawRel}ms, lastRel=${lastRelMs}ms, " +
                        "arrivalRel=${arrivalRel}ms); rebasing to ${rel}ms",
                )
            }
        }
        lastRelMs = rel
        return startOffsetMs + rel
    }

    private fun dropFrame(reason: String) {
        framesDropped++
        val now = SystemClock.elapsedRealtime()
        if (now - lastDropLogAtMs > 2_000L) {
            lastDropLogAtMs = now
            Log.w(TAG, "external video: dropped frame ($framesDropped total): $reason")
        }
    }

    companion object {
        private const val TAG = "LgCast"
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val FRAME_RATE = 60
        private const val FEED_GL_REPEAT = "gl60"
        private const val FEED_DIRECT = "direct"
        private const val HEALTH_INTERVAL_MS = 1_000L
        private const val COMPOSITOR_STALL_MS = 3_000L
        private const val KEY_FRAME_INTERVAL_SECONDS = 1
        private const val KEY_INTRA_REFRESH_PERIOD = "intra-refresh-period"
        private const val PARAM_SET_IDR_COUNT = 5
        // Vendor C2 encoders (MTK's c2.mtk.avc.encoder logs "no c2 equivalents for
        // repeat-previous-frame-after") ignore this key, so the GL repeat ticker is the real steady
        // 60 fps source. Kept only as a safety net for the direct-feed fallback / other SoCs.
        private const val REPEAT_PREVIOUS_FRAME_AFTER_US = 100_000L
        private const val STATS_INTERVAL_MS = 5_000L
        private const val VIRTUAL_DISPLAY_NAME = "LGPower-LGCast"
        private const val ALIGN = 16

        // TV appcasting sink limits (LG G4; landscape 1920x1080, portrait 1080x1920).
        private const val PORTRAIT_MAX_WIDTH = 1080
        private const val PORTRAIT_MAX_HEIGHT = 1920
        private const val LANDSCAPE_MAX_WIDTH = 1920
        private const val LANDSCAPE_MAX_HEIGHT = 1080

        const val ORIENTATION_PORTRAIT = "portrait"
        const val ORIENTATION_LANDSCAPE = "landscape"

        private const val NAL_SLICE = 1
        private const val NAL_IDR = 5
        private const val NAL_SPS = 7
        private const val NAL_PPS = 8
        private val CSD_KEYS = listOf("csd-0", "csd-1", "csd-2")

        /**
         * Current display geometry fitted into the TV sink's portrait/landscape bounds without
         * upscaling. The VirtualDisplay scales the mirrored phone content to fill this canvas
         * (same aspect as the display), so `activeWidth/activeHeight == width/height`.
         */
        fun computeLayout(context: Context): Layout? {
            val app = context.applicationContext
            val dm = app.getSystemService(DisplayManager::class.java) ?: return null
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
            val point = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(point)
            val dw = point.x
            val dh = point.y
            if (dw <= 0 || dh <= 0) return null
            val portrait = dh > dw
            val maxW = if (portrait) PORTRAIT_MAX_WIDTH else LANDSCAPE_MAX_WIDTH
            val maxH = if (portrait) PORTRAIT_MAX_HEIGHT else LANDSCAPE_MAX_HEIGHT
            val scale = minOf(1.0, maxW.toDouble() / dw, maxH.toDouble() / dh)
            val width = align16((dw * scale).roundToInt())
            val height = align16((dh * scale).roundToInt())
            return Layout(
                width = width,
                height = height,
                orientation = if (portrait) ORIENTATION_PORTRAIT else ORIENTATION_LANDSCAPE,
                displayWidth = dw,
                displayHeight = dh,
                densityDpi = app.resources.displayMetrics.densityDpi,
            )
        }

        /**
         * Quick configure-only probe used before asking LG's service to start: if the phone has no
         * usable H.264 surface encoder for the target geometry, LgCastService starts LG's stock
         * MediaRecorder path from the beginning instead of failing after the TV has started.
         */
        fun probeEncoder(layout: Layout, bitrateBps: Int, lowBurst: Boolean = false): Boolean {
            if (layout.width <= 0 || layout.height <= 0 || bitrateBps <= 0) return false
            var lastError: String? = null
            val ladder = listOf(
                bitrateBps,
                24_000_000,
                16_000_000,
                12_000_000,
                8_000_000,
                6_000_000,
            )
                .filter { it <= bitrateBps && it >= 6_000_000 }
                .distinct()
                .sortedDescending()
            for (bitrate in ladder) {
                for ((label, format) in formatAttempts(layout, bitrate, lowBurst)) {
                    var codec: MediaCodec? = null
                    try {
                        codec = MediaCodec.createEncoderByType(VIDEO_MIME)
                        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        Log.i(
                            TAG,
                            "external video: preflight accepted $label ${layout.width}x${layout.height}@$FRAME_RATE " +
                                "${bitrate / 1_000_000}Mbps lowBurst=$lowBurst",
                        )
                        return true
                    } catch (e: Throwable) {
                        lastError = "${e.message ?: e.javaClass.simpleName}"
                        Log.w(
                            TAG,
                            "external video: preflight rejected $label @ ${bitrate / 1_000_000}Mbps: $lastError",
                        )
                    } finally {
                        runCatching { codec?.release() }
                    }
                }
            }
            Log.w(TAG, "external video: preflight failed for ${layout.width}x${layout.height} ($lastError)")
            return false
        }

        /**
         * Shared encoder configuration ladder for both the preflight probe and the live encoder.
         * Low-burst mode (the 6 Mbps resilient tier) asks for CBR before falling back to VBR so
         * packet rate stays smooth; all attempts use Main/4.2, 1 s IDR, no B-frames and BT.709
         * limited range. `intra-refresh-period` is deliberately not enabled: MTK C2 exposes the
         * key, but the TV appcasting receiver's handling of intra-refresh streams is unverified.
         */
        private fun formatAttempts(
            layout: Layout,
            bitrateBps: Int,
            lowBurst: Boolean,
        ): List<Pair<String, MediaFormat>> {
            fun base(): MediaFormat =
                MediaFormat.createVideoFormat(VIDEO_MIME, layout.width, layout.height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FRAME_RATE.toFloat())
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_SECONDS)
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_PREVIOUS_FRAME_AFTER_US)
                }

            fun MediaFormat.main42Vbr() {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                )
                setInteger("max-bitrate", bitrateBps)
            }

            fun MediaFormat.main42Cbr() {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
                setInteger("max-bitrate", bitrateBps)
            }

            fun MediaFormat.limitedBt709() {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }

            val attempts = ArrayList<Pair<String, MediaFormat>>(8)
            if (lowBurst) {
                attempts.add(
                    "main-L4.2-cbr-bt709-limited-lowlatency" to base().apply {
                        main42Cbr()
                        limitedBt709()
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    },
                )
                attempts.add(
                    "main-L4.2-cbr-bt709-limited" to base().apply {
                        main42Cbr()
                        limitedBt709()
                    },
                )
            }
            attempts.add(
                "main-L4.2-vbr-bt709-limited-lowlatency" to base().apply {
                    main42Vbr()
                    limitedBt709()
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                },
            )
            attempts.add(
                "main-L4.2-vbr-bt709-limited-filtered" to base().apply {
                    main42Vbr()
                    limitedBt709()
                },
            )
            attempts.add(
                "main-L4.2-vbr" to base().apply { main42Vbr() },
            )
            attempts.add(
                "main-plain" to base().apply {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                },
            )
            attempts.add(
                "baseline-plain" to base().apply {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                },
            )
            return attempts
        }

        private fun align16(value: Int): Int {
            val aligned = (value / ALIGN) * ALIGN
            return aligned.coerceAtLeast(ALIGN)
        }
    }
}

/**
 * Tracks keyframe (IDR) interval and size per stats interval and for the whole session.
 *
 * On appcasting's unretransmitted UDP path, a giant VBR IDR is a burst of dozens of packets and
 * error propagation lasts until the next IDR. This tracker lets the stats line show whether the
 * low-burst tier actually shrank keyframes and kept the IDR interval near 1 s. Pure JVM state so
 * it can be unit-tested without a device.
 */
internal class KeyFrameTracker {
    data class Snapshot(
        val frames: Int,
        val avgBytes: Int,
        val maxBytes: Int,
        val maxIntervalMs: Long,
    )

    private var lastPtsMs = -1L
    private var intervalFrames = 0
    private var intervalBytes = 0L
    private var intervalMaxBytes = 0
    private var intervalMaxIntervalMs = 0L
    private var sessionFrames = 0
    private var sessionBytes = 0L
    private var sessionMaxBytes = 0
    private var sessionMaxIntervalMs = 0L

    /** Records one injected keyframe at delivered PTS [ptsMs] with [bytes] Annex-B bytes. */
    fun record(ptsMs: Long, bytes: Int) {
        if (lastPtsMs >= 0L) {
            val gap = ptsMs - lastPtsMs
            if (gap > intervalMaxIntervalMs) intervalMaxIntervalMs = gap
            if (gap > sessionMaxIntervalMs) sessionMaxIntervalMs = gap
        }
        lastPtsMs = ptsMs
        intervalFrames++
        intervalBytes += bytes
        if (bytes > intervalMaxBytes) intervalMaxBytes = bytes
        sessionFrames++
        sessionBytes += bytes
        if (bytes > sessionMaxBytes) sessionMaxBytes = bytes
    }

    /** Keyframe stats for the current stats interval (cleared after each stats line). */
    fun snapshot(): Snapshot = Snapshot(
        frames = intervalFrames,
        avgBytes = if (intervalFrames > 0) (intervalBytes / intervalFrames).toInt() else 0,
        maxBytes = intervalMaxBytes,
        maxIntervalMs = intervalMaxIntervalMs,
    )

    /** Keyframe stats across the whole session (survives interval resets/rotation). */
    fun sessionSnapshot(): Snapshot = Snapshot(
        frames = sessionFrames,
        avgBytes = if (sessionFrames > 0) (sessionBytes / sessionFrames).toInt() else 0,
        maxBytes = sessionMaxBytes,
        maxIntervalMs = sessionMaxIntervalMs,
    )

    /** Resets per-interval maxima after a stats line or layout change. */
    fun resetInterval() {
        lastPtsMs = -1L
        intervalFrames = 0
        intervalBytes = 0L
        intervalMaxBytes = 0
        intervalMaxIntervalMs = 0L
    }

    /** Resets everything when the pipeline is released. */
    fun resetAll() {
        resetInterval()
        sessionFrames = 0
        sessionBytes = 0L
        sessionMaxBytes = 0
        sessionMaxIntervalMs = 0L
    }
}

/**
 * Tracks how evenly the encoder's output PTS and the delivered (RTP) PTS advance.
 *
 * With the GL repeat ticker both should sit around 16-17 ms at 60 fps. A larger interval gap means
 * the encoder stalled, the ticker woke late, or [LgExternalVideo]'s PTS normaliser had to rebase.
 * Pure JVM state so the cadence accounting can be unit-tested without a device.
 */
internal class PtsGapTracker {
    private var lastFramePtsUs = -1L
    private var lastDeliveredPtsMs = 0L
    private var hasDeliveredPts = false

    /** Worst encoder-output PTS gap in the current stats interval. */
    var intervalMaxEncoderGapMs = 0L
        private set

    /** Worst encoder-output PTS gap across the session (including rotation rebuilds). */
    var sessionMaxEncoderGapMs = 0L
        private set

    /** Worst delivered (RTP) PTS gap in the current stats interval. */
    var intervalMaxDeliveredGapMs = 0L
        private set

    /** Worst delivered (RTP) PTS gap across the session. */
    var sessionMaxDeliveredGapMs = 0L
        private set

    /** Records one injected access unit: [framePtsUs] from MediaCodec, [deliveredPtsMs] to RTP. */
    fun record(framePtsUs: Long, deliveredPtsMs: Long) {
        val previousFramePtsUs = lastFramePtsUs
        if (previousFramePtsUs >= 0L) {
            val gapMs = (framePtsUs - previousFramePtsUs) / 1000L
            if (gapMs > intervalMaxEncoderGapMs) intervalMaxEncoderGapMs = gapMs
            if (gapMs > sessionMaxEncoderGapMs) sessionMaxEncoderGapMs = gapMs
        }
        lastFramePtsUs = framePtsUs
        if (hasDeliveredPts) {
            val gapMs = deliveredPtsMs - lastDeliveredPtsMs
            if (gapMs > intervalMaxDeliveredGapMs) intervalMaxDeliveredGapMs = gapMs
            if (gapMs > sessionMaxDeliveredGapMs) sessionMaxDeliveredGapMs = gapMs
        }
        lastDeliveredPtsMs = deliveredPtsMs
        hasDeliveredPts = true
    }

    /** Clears the per-interval maxima after a stats line or layout reset. */
    fun resetInterval() {
        intervalMaxEncoderGapMs = 0L
        intervalMaxDeliveredGapMs = 0L
    }

    /** Forgets the encoder PTS base after a rebuild restarts its presentation clock. */
    fun resetEncoderClock() {
        lastFramePtsUs = -1L
    }

    /** Forgets both streams when the pipeline is released. */
    fun resetAll() {
        lastFramePtsUs = -1L
        lastDeliveredPtsMs = 0L
        hasDeliveredPts = false
        intervalMaxEncoderGapMs = 0L
        sessionMaxEncoderGapMs = 0L
        intervalMaxDeliveredGapMs = 0L
        sessionMaxDeliveredGapMs = 0L
    }
}

private fun MediaFormat.optInt(key: String): Int = runCatching { getInteger(key) }.getOrDefault(-1)
