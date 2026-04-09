package com.example.androidmannyvision

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * H.264 decoder feeding a [Surface] (e.g. [android.view.SurfaceView] holder or [android.view.TextureView]).
 * All codec work runs on an internal thread; [setOutputSurface] may be called from the main thread.
 *
 * [onError] is invoked from the decoder thread; callers that touch UI should post to the main thread.
 *
 * Uses **synchronous** [MediaCodec.dequeueInputBuffer] / [MediaCodec.dequeueOutputBuffer] on this
 * thread (no [MediaCodec.setCallback]): some devices accept async input buffers but never deliver
 * [MediaCodec.Callback.onOutputBufferAvailable], which yields a black TextureView.
 *
 * **Format A/B tests** (annex-B vs AVCC, inline SPS/PPS, CSD shape): use [Debug]; defaults match
 * production heuristics (AUTO packing, strip in-band SPS/PPS, raw csd, SW strategies honored).
 */
class DecoderRenderer(
    private val onError: (Throwable) -> Unit = {}
) {

    /**
     * Invoked on the main looper after a successful [initCodecLocked] with the [MediaFormat] width/height.
     * Use to call [android.graphics.SurfaceTexture.setDefaultBufferSize] for [android.view.TextureView].
     */
    var onDecoderDimensionsResolved: ((width: Int, height: Int) -> Unit)? = null

    /** Set from the UI thread before [reinitDecoderWithCurrentStrategy]; read on the decoder thread. */
    @Volatile
    /** Default: BT.709 VUI in SPS — VT often leaves matrix “unspecified”; raw SPS → BT.601 guess → green cast. */
    var colorStrategy: DecoderColorStrategy = DecoderColorStrategy.VUI_709_LIMITED

    private val thread = HandlerThread("MannyDisplay-decoder").apply { start() }
    private val handler = Handler(thread.looper)

    private val releaseLock = Any()

    @Volatile
    private var released = false

    /**
     * Bumped on [resetStreamStateThenRun] and [release] (decoder thread). [submitCodecConfig] /
     * [submitFrame] / [submitResize] capture this when enqueuing work so late async packets from an
     * old session are dropped after a reset (in addition to caller-side guards). Not used for
     * [setOutputSurface] / [reinitDecoderWithCurrentStrategy], which must apply UI-driven state.
     */
    @Volatile
    private var streamGeneration: Long = 0L

    @Volatile
    private var outputSurface: Surface? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private var codec: MediaCodec? = null
    private var width = 1280
    private var height = 720
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var ptsUs = 0L

    /**
     * Strictly increasing presentation time (ns) passed to [MediaCodec.releaseOutputBuffer] for
     * Surface rendering. Input [ptsUs] follows **decode** order; with B-frames the decoder outputs
     * in **display** order but keeps each buffer's input PTS, so [BufferInfo.presentationTimeUs]
     * can go backward — QCOM + TextureView then often shows garbage/green. We decouple Surface
     * scheduling from stream PTS by stepping this counter per rendered frame.
     */
    private var surfacePresentationNs = 0L

    private data class PendingAu(val bytes: ByteArray, val flags: Int)

    private val pendingFrames = ArrayDeque<PendingAu>()
    private val bootFrames = ArrayDeque<PendingAu>()

    /** One-shot log after first IDR in a decoder session (see [prepareAccessUnit]). */
    private var loggedFirstIdrAu = false

    /** One-shot warning if many inputs queue with zero output callbacks (diagnostic). */
    private var warnedDecoderOutputStall = false

    private var loggedAuPackingMode = false

    /** Cropped SPS size for fallback [initCodecLocked] if coded size fails to start. */
    private var spsCroppedSize: Pair<Int, Int>? = null

    /**
     * NAL length field width (1–4 bytes) from MDSP 0x01 when it is a full avcC (configurationVersion==1).
     * Must match how we pack access units; default 4 when 0x01 is length-prefixed SPS/PPS only.
     */
    private var avcNalLengthBytes: Int = 4

    private var outputBuffersSeen = 0
    private var inputsQueued = 0L
    private var droppedAccessUnits = 0L

    /** Per-frame PTS increment; widened for SW decoders that choke on 1 ms steps. */
    private var ptsStepUs: Long = PTS_STEP_US

    /** Copied from [Debug.logAccessUnitHeadHexCount] at each [initCodecLocked]. */
    private var auHeadHexLogsRemaining = 0

    /**
     * Fingerprint of the last successful [initCodecLocked] (CSD + effective SW/HW + format hints).
     * Used to skip redundant [reinitDecoderWithCurrentStrategy] (e.g. Raw vs "Safe decode" on High
     * both map to the same HW path — re-init was destroying the DPB and causing artifacts).
     */
    private var lastEffectiveInitFingerprint: String? = null

    /**
     * Opt-in diagnostics for annex-B vs AVCC, inline parameter sets, and CSD layout.
     * All defaults are **off** (normal behavior).
     */
    object Debug {
        enum class AuPackingOverride { AUTO, FORCE_ANNEX_B, FORCE_AVCC_4 }

        /** [AUTO] uses [decoderWantsAnnexByteStream]; force one container to test heuristics. */
        @JvmField
        var auPackingOverride: AuPackingOverride = AuPackingOverride.AUTO

        /**
         * If true, do not drop in-band SPS/PPS from access units (test for mid-stream PS updates).
         * Still skips non-VCL-only AUs.
         */
        @JvmField
        var keepInlineSpsPpsInAccessUnit: Boolean = false

        /**
         * If true, wrap csd-0/csd-1 as **4-byte length + NAL** (unusual; many OMX decoders want raw RBSP).
         */
        @JvmField
        var csdAsFourByteLengthPrefixed: Boolean = false

        /** If true, never pick C2/OMX.google SW decoders (still use VUI etc. from strategy). */
        @JvmField
        var forceHardwareDecoderOnly: Boolean = false

        /** Log first bytes of the first N queued AUs per decoder session at level DEBUG (0 = off). */
        @JvmField
        var logAccessUnitHeadHexCount: Int = 0
    }

    /**
     * Assigns [outputSurface] from the **calling** thread (no post). Use when the main thread must
     * publish a new [Surface] before [initCodecLocked] returns (see [bindOutputSurface] from
     * [onDecoderDimensionsResolved]). Async updates still go through [setOutputSurface].
     */
    fun bindOutputSurface(surface: Surface?) {
        outputSurface = surface
    }

    fun setOutputSurface(surface: Surface?) {
        if (released) return
        if (!handler.post {
                if (released) return@post
                outputSurface = surface
                if (surface == null) {
                    releaseCodecLocked()
                } else if (sps != null && pps != null) {
                    initCodecLocked()
                }
            }
        ) {
            Log.w(TAG, "setOutputSurface: handler dead, ignoring")
        }
    }

    /**
     * Clears parameter sets and codec on the decoder thread, then runs [onCompleteOnMain] on the main looper.
     * Use this before opening a new TCP connection so incoming 0x01/0x02 cannot be applied and then wiped by a late reset.
     */
    fun resetStreamStateThenRun(onCompleteOnMain: () -> Unit) {
        if (released) {
            Log.w(TAG, "resetStreamStateThenRun: decoder released; skipping reset")
            return
        }
        val runCompleteOnMain = Runnable { onCompleteOnMain() }
        val scheduled = handler.post {
            if (released) {
                mainHandler.post(runCompleteOnMain)
                return@post
            }
            try {
                streamGeneration++
                releaseCodecLocked()
                sps = null
                pps = null
                spsCroppedSize = null
                avcNalLengthBytes = 4
                pendingFrames.clear()
                bootFrames.clear()
                loggedFirstIdrAu = false
                loggedAuPackingMode = false
                ptsUs = 0L
                surfacePresentationNs = 0L
                ptsStepUs = PTS_STEP_US
                droppedAccessUnits = 0L
                outputBuffersSeen = 0
                inputsQueued = 0L
            } catch (e: Throwable) {
                Log.e(TAG, "resetStreamStateThenRun: reset failed", e)
            } finally {
                mainHandler.post(runCompleteOnMain)
            }
        }
        if (!scheduled) {
            Log.e(TAG, "resetStreamStateThenRun: decoder handler dead; opening connection anyway")
            mainHandler.post(runCompleteOnMain)
        }
    }

    fun submitCodecConfig(payload: ByteArray) {
        if (released) return
        val postedGen = streamGeneration
        if (!handler.post {
                if (released) return@post
                if (postedGen != streamGeneration) return@post
                H264CodecConfig.avcNalLengthSizeBytesFromDecoderConfig(payload)?.let { nlb ->
                    avcNalLengthBytes = nlb
                    Log.i(TAG, "avcC in 0x01: NAL length field = $nlb byte(s) (must match access-unit packing)")
                }
                val prevSps = sps
                val prevPps = pps
                val pairs = H264CodecConfig.extractSpsPpsFromPayload(payload)
                for ((t, nal) in pairs) {
                    when (t) {
                        7 -> sps = nal
                        8 -> pps = nal
                    }
                }
                sps?.let { nal ->
                    H264SpsReader.spsLumaSizes(nal)?.let { (coded, cropped) ->
                        width = coded.first
                        height = coded.second
                        spsCroppedSize = cropped
                        Log.i(
                            TAG,
                            "SPS coded ${coded.first}x${coded.second} cropped=" +
                                (cropped?.let { "${it.first}x${it.second}" } ?: "none")
                        )
                    }
                }
                if (sps != null && pps != null) {
                    val dup = codec != null &&
                        prevSps != null && prevPps != null &&
                        sps!!.contentEquals(prevSps) && pps!!.contentEquals(prevPps)
                    if (dup) {
                        Log.d(
                            TAG,
                            "0x01 duplicate: SPS/PPS unchanged vs active decoder; skip re-init/Surface churn"
                        )
                        return@post
                    }
                    // Surface may be created inside [initCodecLocked] via [onDecoderDimensionsResolved]
                    // (TextureView defers [Surface] until coded size is known).
                    initCodecLocked()
                } else {
                    Log.d(TAG, "Codec config partial: sps=${sps != null} pps=${pps != null} bytes=${payload.size}")
                }
            }
        ) {
            Log.w(TAG, "submitCodecConfig: handler dead")
        }
    }

    fun submitFrame(payload: ByteArray) {
        if (released) return
        val postedGen = streamGeneration
        if (!handler.post {
                if (released) return@post
                if (postedGen != streamGeneration) return@post
                val pending = prepareAccessUnit(payload)
                if (pending == null) {
                    droppedAccessUnits++
                    if (droppedAccessUnits <= 5L || droppedAccessUnits % 100L == 0L) {
                        Log.w(
                            TAG,
                            "prepareAccessUnit dropped #$droppedAccessUnits payload=${payload.size} B (no VCL NAL?)"
                        )
                    }
                    return@post
                }
                val c = codec
                if (c == null) {
                    while (bootFrames.size >= MAX_BOOT_FRAMES) bootFrames.removeFirst()
                    bootFrames.addLast(pending)
                    return@post
                }
                while (pendingFrames.size >= MAX_PENDING_FRAMES) {
                    pendingFrames.removeFirst()
                    droppedAccessUnits++
                    if (droppedAccessUnits <= 5L || droppedAccessUnits % 100L == 0L) {
                        Log.w(TAG, "pendingFrames cap ($MAX_PENDING_FRAMES); dropped oldest (decode backlog)")
                    }
                }
                pendingFrames.addLast(pending)
                tryQueueInputLocked()
            }
        ) {
            Log.w(TAG, "submitFrame: handler dead")
        }
    }

    fun submitResize(payload: ByteArray) {
        if (released) return
        val postedGen = streamGeneration
        if (!handler.post {
                if (released) return@post
                if (postedGen != streamGeneration) return@post
                if (payload.size < 8) return@post
                val w = PacketParser.readBe32(payload, 0)
                val h = PacketParser.readBe32(payload, 4)
                if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return@post
                if (sps != null) {
                    // Mac 0x03 is display size; MediaFormat must match SPS *coded* size. Re-init with
                    // resize-only dims breaks many HW decoders (e.g. 1920×1080 vs 1920×1088) → black surface.
                    Log.d(TAG, "Ignoring MDSP resize ${w}x$h (already have SPS; decoder using ${width}x$height)")
                    return@post
                }
                if (w == width && h == height) return@post
                width = w
                height = h
                // H.264 needs SPS/PPS for a valid MediaFormat; do not start codec from resize + PPS alone.
                Log.d(TAG, "MDSP resize ${w}x$h stored; waiting for SPS/PPS (0x01) before init")
            }
        ) {
            Log.w(TAG, "submitResize: handler dead")
        }
    }

    /**
     * Reconfigures [MediaCodec] with the current [colorStrategy] if SPS/PPS and surface are available.
     * Call from the main thread after changing [colorStrategy] while streaming.
     */
    fun reinitDecoderWithCurrentStrategy() {
        if (released) return
        if (!handler.post {
                if (released) return@post
                if (sps != null && pps != null && outputSurface != null) {
                    val fp = computeEffectiveInitFingerprintLocked()
                    if (codec != null && fp != null && fp == lastEffectiveInitFingerprint) {
                        Log.i(
                            TAG,
                            "reinitDecoderWithCurrentStrategy: skipped (same effective decoder config as running codec)"
                        )
                        return@post
                    }
                    initCodecLocked()
                }
            }
        ) {
            Log.w(TAG, "reinitDecoderWithCurrentStrategy: handler dead")
        }
    }

    fun release() {
        synchronized(releaseLock) {
            if (released) return
            released = true
        }
        val done = CountDownLatch(1)
        val t = thread
        val posted = handler.post {
            try {
                streamGeneration++
                releaseCodecLocked()
                sps = null
                pps = null
                spsCroppedSize = null
                avcNalLengthBytes = 4
                pendingFrames.clear()
                bootFrames.clear()
            } finally {
                done.countDown()
            }
            t.quitSafely()
        }
        if (!posted) {
            done.countDown()
            try {
                t.quitSafely()
            } catch (_: Exception) {
            }
        }
        try {
            if (!done.await(10, TimeUnit.SECONDS)) {
                Log.w(TAG, "release: timed out waiting for decoder cleanup")
            }
            t.join(5000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Annex-B vs length-prefixed (AVCC) access units per decoder.
     *
     * - HW OMX (e.g. QCOM) and **C2** `c2.android.avc.decoder` generally accept **Annex-B** elementary
     *   stream like Mac/VT sends; feeding AVCC here has produced corrupt / artifact output on C2 + High.
     * - **OMX.google.h264.decoder** typically wants **AVCC**; Annex-B often queues with no output.
     */
    private fun decoderWantsAnnexByteStream(): Boolean {
        val c = codec
        val n = c?.name?.lowercase().orEmpty()
        if (n.contains("c2.android.avc")) return true
        if (c != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    if (c.codecInfo.isSoftwareOnly) return false
                } catch (_: Exception) {
                }
            }
            if (n.contains("google")) return false
            return true
        }
        // Pre-codec boot frames: Annex-B matches C2 (preferred SW) and HW.
        return true
    }

    private fun codecIsSoftwareOnly(c: MediaCodec): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                if (c.codecInfo.isSoftwareOnly) return true
            } catch (_: Exception) {
            }
        }
        val n = c.name.lowercase()
        return n.contains("google") || n.contains("c2.android.avc")
    }

    private fun outputDrainWaitUs(c: MediaCodec): Long {
        if (outputBuffersSeen > 0) return 0L
        return if (codecIsSoftwareOnly(c)) {
            if (inputsQueued < 120) 20_000L else 0L
        } else {
            if (inputsQueued < 24) 5_000L else 0L
        }
    }

    /**
     * Annex-B or AVCC-length NALs → strip in-band SPS/PPS, pack AVCC AU, set keyframe flag for IDR.
     * Returns null if there is nothing to decode (e.g. parameter-set-only payload).
     */
    private fun prepareAccessUnit(payload: ByteArray): PendingAu? {
        val nalsFromAnnex = H264AnnexB.splitNals(payload)
        val nals = when {
            nalsFromAnnex.size > 1 -> nalsFromAnnex
            nalsFromAnnex.size <= 1 && H264AnnexB.looksLikeLengthPrefixedAvcc(payload, avcNalLengthBytes) -> {
                val fromAvcc = H264AnnexB.splitAvccLengthPrefixed(payload, avcNalLengthBytes)
                if (fromAvcc.isNotEmpty()) fromAvcc else nalsFromAnnex
            }
            nalsFromAnnex.size <= 1 && avcNalLengthBytes != 4 &&
                H264AnnexB.looksLikeLengthPrefixedAvcc(payload, 4) -> {
                val from4 = H264AnnexB.splitAvccLengthPrefixed(payload, 4)
                if (from4.isNotEmpty()) from4 else nalsFromAnnex
            }
            nalsFromAnnex.size <= 1 && H264AnnexB.looksLikeFourByteLengthAvcc(payload) -> {
                val fromAvcc = H264AnnexB.splitAvccLengthPrefixedFourByte(payload)
                if (fromAvcc.isNotEmpty()) fromAvcc else nalsFromAnnex
            }
            else -> nalsFromAnnex
        }
        if (nals.isEmpty()) return null
        val beforeCount = nals.size
        if (!H264AnnexB.accessUnitHasVclNal(nals)) return null
        val filtered = if (Debug.keepInlineSpsPpsInAccessUnit) {
            nals
        } else {
            H264AnnexB.filterOutSpsPpsNals(nals)
        }
        if (!H264AnnexB.accessUnitHasVclNal(filtered)) return null
        val stripped = if (Debug.keepInlineSpsPpsInAccessUnit) {
            0
        } else {
            beforeCount - filtered.size
        }
        val isIdr = H264AnnexB.accessUnitContainsIdr(filtered)
        val flags = if (isIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        if (isIdr && !loggedFirstIdrAu) {
            loggedFirstIdrAu = true
            val stripNote =
                if (Debug.keepInlineSpsPpsInAccessUnit) "kept inline SPS/PPS (debug)"
                else "stripped $stripped parameter NAL(s) before decode"
            Log.i(TAG, "First IDR AU in session: $stripNote")
        }
        val wireLooksAnnexB =
            H264AnnexB.hasLeadingAnnexBStartCode(payload) || nalsFromAnnex.size > 1
        val useAnnexBPackedAu = wireLooksAnnexB && decoderWantsAnnexByteStream()
        val au = when (Debug.auPackingOverride) {
            Debug.AuPackingOverride.FORCE_ANNEX_B ->
                H264AnnexB.packAnnexBAccessUnit(filtered)
            Debug.AuPackingOverride.FORCE_AVCC_4 ->
                H264AnnexB.packLengthPrefixedAccessUnit(filtered, 4)
            Debug.AuPackingOverride.AUTO ->
                if (useAnnexBPackedAu) {
                    H264AnnexB.packAnnexBAccessUnit(filtered)
                } else {
                    try {
                        H264AnnexB.packLengthPrefixedAccessUnit(filtered, avcNalLengthBytes)
                    } catch (e: IllegalArgumentException) {
                        Log.w(TAG, "pack AU (nalLen=$avcNalLengthBytes): ${e.message}; retry 4-byte")
                        H264AnnexB.packLengthPrefixedAccessUnit(filtered, 4)
                    }
                }
        }
        if (!loggedAuPackingMode) {
            loggedAuPackingMode = true
            val detail = when (Debug.auPackingOverride) {
                Debug.AuPackingOverride.FORCE_ANNEX_B ->
                    "DEBUG FORCE Annex-B AU (${filtered.size} NALs)"
                Debug.AuPackingOverride.FORCE_AVCC_4 ->
                    "DEBUG FORCE AVCC 4-byte (${filtered.size} NALs)"
                Debug.AuPackingOverride.AUTO ->
                    when {
                        useAnnexBPackedAu ->
                            "Annex-B AU (${filtered.size} NALs after SPS/PPS strip)"
                        wireLooksAnnexB ->
                            "AVCC ${avcNalLengthBytes}-byte lengths (wire Annex-B → length-prefix for non-C2 SW)"
                        else ->
                            "AVCC ${avcNalLengthBytes}-byte length prefixes (${filtered.size} NALs)"
                    }
            }
            Log.i(TAG, "MediaCodec input: $detail")
        }
        return PendingAu(au, flags)
    }

    private fun initCodecLocked() {
        val s = sps ?: return
        val p = pps ?: return
        releaseCodecLocked()
        loggedFirstIdrAu = false
        warnedDecoderOutputStall = false
        loggedAuPackingMode = false
        ptsUs = 0L
        surfacePresentationNs = 0L
        ptsStepUs = PTS_STEP_US
        outputBuffersSeen = 0
        inputsQueued = 0L
        pendingFrames.clear()
        auHeadHexLogsRemaining = Debug.logAccessUnitHeadHexCount
        val codedW = width
        val codedH = height
        // SurfaceTexture consumer size must be set before MediaCodec.configure(surface): the codec
        // attaches as producer at configure time. Applying default size only after start() still
        // leaves 0×0 (or wrong) buffers during configure — both OMX.qcom and OMX.google can then
        // accept input without ever signaling onOutputBufferAvailable.
        applySurfaceDefaultSizeOnMainBeforeQueueLocked()
        // Do not capture Surface before apply: [onDecoderDimensionsResolved] recreates Surface after
        // setDefaultBufferSize; configuring with the pre-size Surface never connects the producer.
        var surface = outputSurface
        if (surface == null) {
            Log.e(TAG, "initCodecLocked: outputSurface null after surface setup (SurfaceView / texture ready?)")
            return
        }
        var started = startDecoderWithCsd(surface, s, p, stripStartCodes = true)
            || startDecoderWithCsd(surface, s, p, stripStartCodes = false)
        val cropped = spsCroppedSize
        if (!started && cropped != null &&
            (cropped.first != codedW || cropped.second != codedH)
        ) {
            Log.w(
                TAG,
                "Decoder start failed at coded ${codedW}x$codedH; retrying with cropped ${cropped.first}x${cropped.second}"
            )
            width = cropped.first
            height = cropped.second
            applySurfaceDefaultSizeOnMainBeforeQueueLocked()
            surface = outputSurface
            if (surface == null) {
                Log.e(TAG, "initCodecLocked: outputSurface null after cropped size apply")
                width = codedW
                height = codedH
                onError(IllegalStateException("Output surface lost during decoder setup"))
                return
            }
            started = startDecoderWithCsd(surface, s, p, stripStartCodes = true)
                || startDecoderWithCsd(surface, s, p, stripStartCodes = false)
        }
        if (!started) {
            width = codedW
            height = codedH
            onError(IllegalStateException("MediaCodec failed to start (csd)"))
            return
        }
        val running = codec
        if (running != null) {
            ptsStepUs = if (codecIsSoftwareOnly(running)) SOFTWARE_PTS_STEP_US else PTS_STEP_US
        }
        while (bootFrames.isNotEmpty()) {
            pendingFrames.addLast(bootFrames.removeFirst())
        }
        tryQueueInputLocked()
        lastEffectiveInitFingerprint = computeEffectiveInitFingerprintLocked()
        Log.i(TAG, "Decoder running ${width}x$height")
    }

    /**
     * Stable string for [lastEffectiveInitFingerprint]: matches what [startDecoderWithCsd] feeds
     * into [MediaFormat] plus whether we would select a software decoder (High forces HW).
     */
    private fun computeEffectiveInitFingerprintLocked(): String? {
        val s = sps ?: return null
        val p = pps ?: return null
        val s0 = H264AnnexB.stripStartCode(s)
        val p0 = H264AnnexB.stripStartCode(p)
        if (s0.isEmpty() || p0.isEmpty()) return null
        val strategy = colorStrategy
        val vuiFullRange =
            strategy == DecoderColorStrategy.VUI_709_FULL ||
                strategy == DecoderColorStrategy.VUI_FULL_AND_FORMAT_HINTS
        val useRawSps =
            strategy == DecoderColorStrategy.RAW_ENCODER ||
                strategy == DecoderColorStrategy.SOFTWARE_GOOGLE_RAW
        val spsForCsd = if (useRawSps) {
            s0
        } else {
            H264SpsVuiPatcher.rewriteSpsWithBt709Vui(s0, videoFullRange = vuiFullRange) ?: s0
        }
        val csd0: ByteArray
        val csd1: ByteArray
        if (Debug.csdAsFourByteLengthPrefixed) {
            csd0 = H264AnnexB.packLengthPrefixedAccessUnit(listOf(spsForCsd), 4)
            csd1 = H264AnnexB.packLengthPrefixedAccessUnit(listOf(p0), 4)
        } else {
            csd0 = spsForCsd
            csd1 = p0
        }
        val profileIdc = profileIdcFromSpsCsd(spsForCsd)
        val wantSw = !Debug.forceHardwareDecoderOnly &&
            (strategy == DecoderColorStrategy.SOFTWARE_GOOGLE_709LIM ||
                strategy == DecoderColorStrategy.SOFTWARE_GOOGLE_RAW)
        val effectiveSw = wantSw && (profileIdc == null || profileIdc < 100)
        val hintsKind = when (strategy) {
            DecoderColorStrategy.VUI_LIMITED_AND_FORMAT_HINTS,
            DecoderColorStrategy.SOFTWARE_GOOGLE_709LIM,
            DecoderColorStrategy.SOFTWARE_GOOGLE_RAW -> 1
            DecoderColorStrategy.VUI_FULL_AND_FORMAT_HINTS -> 2
            else -> 0
        }
        return "$effectiveSw|$hintsKind|${width}x${height}|${csd0.contentHashCode()}|${csd1.contentHashCode()}|${Debug.csdAsFourByteLengthPrefixed}"
    }

    /**
     * Runs [onDecoderDimensionsResolved] on the main looper and blocks the decoder thread until it
     * completes (short timeout). Call **before** [startDecoderWithCsd] so [SurfaceTexture] buffer
     * dimensions match the format passed to [MediaCodec.configure]. Safe if callback is null (no-op).
     */
    private fun applySurfaceDefaultSizeOnMainBeforeQueueLocked() {
        val cb = onDecoderDimensionsResolved ?: return
        val w = width
        val h = height
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                cb(w, h)
            } catch (e: Exception) {
                Log.w(TAG, "onDecoderDimensionsResolved failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out waiting for SurfaceTexture default size on main thread")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** @return true if codec is running */
    private fun startDecoderWithCsd(
        surface: Surface,
        spsNal: ByteArray,
        ppsNal: ByteArray,
        stripStartCodes: Boolean
    ): Boolean {
        return try {
            val s0 = if (stripStartCodes) H264AnnexB.stripStartCode(spsNal) else spsNal
            val p0 = if (stripStartCodes) H264AnnexB.stripStartCode(ppsNal) else ppsNal
            if (s0.isEmpty() || p0.isEmpty()) return false
            val strategy = colorStrategy
            val vuiFullRange = strategy == DecoderColorStrategy.VUI_709_FULL ||
                strategy == DecoderColorStrategy.VUI_FULL_AND_FORMAT_HINTS
            val useRawSps = strategy == DecoderColorStrategy.RAW_ENCODER ||
                strategy == DecoderColorStrategy.SOFTWARE_GOOGLE_RAW
            val spsForCsd = if (useRawSps) {
                s0
            } else {
                H264SpsVuiPatcher.rewriteSpsWithBt709Vui(s0, videoFullRange = vuiFullRange) ?: s0
            }
            val rewritten = spsForCsd !== s0
            val profileIdcLogged = profileIdcFromSpsCsd(spsForCsd)
            profileIdcLogged?.let { pid ->
                Log.i(
                    TAG,
                    "SPS profile_idc=$pid (66=Baseline 77=Main 100=High); " +
                        "SW decoders may not support High/10-bit"
                )
            }
            Log.i(
                TAG,
                "decode mode=${strategy.logTag} vuiFullRange=$vuiFullRange spsRewritten=$rewritten " +
                    "(csd ${if (stripStartCodes) "RBSP" else "raw"})"
            )
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8 * 1024 * 1024)
            when (strategy) {
                // Raw SPS: do **not** set KEY_COLOR_* on the format. Forcing BT.709 limited here has caused
                // green/purple tints on some QCOM + TextureView paths when SPS/VUI disagrees with hints.
                DecoderColorStrategy.RAW_ENCODER -> Unit
                DecoderColorStrategy.VUI_LIMITED_AND_FORMAT_HINTS ->
                    applyVideoFormatColorHints(format, fullRange = false)
                DecoderColorStrategy.VUI_FULL_AND_FORMAT_HINTS ->
                    applyVideoFormatColorHints(format, fullRange = true)
                DecoderColorStrategy.SOFTWARE_GOOGLE_709LIM,
                DecoderColorStrategy.SOFTWARE_GOOGLE_RAW ->
                    // Helps Surface/TextureView color conversion vs default (reduces green/purple garbage).
                    applyVideoFormatColorHints(format, fullRange = false)
                else -> Unit
            }
            val csd0Bytes: ByteArray
            val csd1Bytes: ByteArray
            if (Debug.csdAsFourByteLengthPrefixed) {
                Log.w(
                    TAG,
                    "DEBUG: csd-0/csd-1 as 4-byte length + NAL (non-standard for many decoders)"
                )
                csd0Bytes = H264AnnexB.packLengthPrefixedAccessUnit(listOf(spsForCsd), 4)
                csd1Bytes = H264AnnexB.packLengthPrefixedAccessUnit(listOf(p0), 4)
            } else {
                csd0Bytes = spsForCsd
                csd1Bytes = p0
            }
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0Bytes))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1Bytes))
            val c = createDecoderForStrategy(profileIdcLogged)
            c.configure(format, surface, null, 0)
            c.start()
            codec = c
            Log.i(TAG, "MediaCodec started: ${c.name}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Decoder start failed (${if (stripStartCodes) "RBSP" else "raw"} csd): ${e.message}")
            releaseCodecLocked()
            false
        }
    }

    private fun applyVideoFormatColorHints(format: MediaFormat, fullRange: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            format.setInteger(
                MediaFormat.KEY_COLOR_RANGE,
                if (fullRange) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED
            )
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        } catch (_: Exception) {
        }
    }

    /**
     * [profileIdc] from SPS (e.g. 100 = High). On many devices **both** `c2.android.avc.decoder` and
     * `OMX.google.h264.decoder` accept High-profile input but never return renderable Surface buffers;
     * only hardware AVC decoders work for typical MDSP streams.
     */
    private fun createDecoderForStrategy(profileIdc: Int?): MediaCodec {
        val useSw = !Debug.forceHardwareDecoderOnly &&
            (colorStrategy == DecoderColorStrategy.SOFTWARE_GOOGLE_709LIM ||
                colorStrategy == DecoderColorStrategy.SOFTWARE_GOOGLE_RAW)
        if (!useSw) {
            if (Debug.forceHardwareDecoderOnly &&
                (colorStrategy == DecoderColorStrategy.SOFTWARE_GOOGLE_709LIM ||
                    colorStrategy == DecoderColorStrategy.SOFTWARE_GOOGLE_RAW)
            ) {
                Log.w(TAG, "DEBUG: forceHardwareDecoderOnly — using default HW AVC decoder")
            }
            return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        if (profileIdc != null && profileIdc >= 100) {
            Log.w(
                TAG,
                "SW strategy ignored for profile_idc=$profileIdc (High+): " +
                    "software AVC→Surface rarely works for High (C2 + OMX.google both stall); using HW decoder"
            )
            return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        data class SwCandidate(val name: String, val rank: Int)

        val candidates = ArrayList<SwCandidate>()
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            if (mime !in info.supportedTypes) continue
            val name = info.name
            val nl = name.lowercase()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    if (!info.isSoftwareOnly) continue
                } catch (_: Exception) {
                    continue
                }
            } else {
                if (!nl.contains("google") && !nl.contains("c2.android.avc")) continue
            }
            val rank = when {
                name.equals("c2.android.avc.decoder", ignoreCase = true) -> 0
                name.startsWith("c2.android.avc.decoder", ignoreCase = true) -> 1
                name.contains("OMX.google", ignoreCase = true) -> 2
                else -> 3
            }
            candidates.add(SwCandidate(name, rank))
        }
        candidates.sortBy { it.rank }
        for (cand in candidates) {
            try {
                Log.i(TAG, "Using software decoder: ${cand.name}")
                return MediaCodec.createByCodecName(cand.name)
            } catch (_: Exception) {
            }
        }
        if (candidates.isEmpty()) {
            Log.w(TAG, "MediaCodecList reported no isSoftwareOnly AVC decoders; trying OMX.google by name")
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                if (mime !in info.supportedTypes) continue
                if (!info.name.contains("OMX.google", ignoreCase = true)) continue
                try {
                    Log.i(TAG, "Using software decoder: ${info.name}")
                    return MediaCodec.createByCodecName(info.name)
                } catch (_: Exception) {
                }
            }
        }
        Log.w(TAG, "Software AVC create failed; using default decoder (likely HW)")
        return MediaCodec.createDecoderByType(mime)
    }

    private fun releaseCodecLocked() {
        val c = codec ?: return
        codec = null
        lastEffectiveInitFingerprint = null
        try {
            c.stop()
        } catch (_: Exception) {
        }
        try {
            c.release()
        } catch (_: Exception) {
        }
    }

    /**
     * Drain decoded frames with timeoutUs==0. Must run on the decoder thread; [codec] must match
     * the current instance (guarded by caller).
     */
    @Suppress("DEPRECATION")
    private fun drainOutputSyncLocked(c: MediaCodec, firstWaitUs: Long = 0L) {
        val info = MediaCodec.BufferInfo()
        var waitUs = firstWaitUs
        while (codec === c) {
            val out = try {
                c.dequeueOutputBuffer(info, waitUs)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "dequeueOutputBuffer: ${e.message}")
                break
            }
            waitUs = 0L
            when {
                out >= 0 -> {
                    val endOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    outputBuffersSeen++
                    if (outputBuffersSeen <= 5 || outputBuffersSeen % 90 == 0) {
                        Log.i(
                            TAG,
                            "dequeueOutput #$outputBuffersSeen ptsUs=${info.presentationTimeUs} " +
                                "flags=${info.flags} size=${info.size} render=${!endOfStream} " +
                                "(inputsQueued=$inputsQueued)"
                        )
                    }
                    try {
                        if (endOfStream) {
                            c.releaseOutputBuffer(out, false)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            val stepNs = ptsStepUs * 1_000L
                            val tNs = surfacePresentationNs
                            surfacePresentationNs += stepNs
                            c.releaseOutputBuffer(out, tNs)
                        } else {
                            c.releaseOutputBuffer(out, true)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "releaseOutputBuffer: ${e.message}")
                    }
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        Log.i(TAG, "outputFormat: ${c.outputFormat}")
                    } catch (e: Exception) {
                        Log.i(TAG, "outputFormat changed (could not read format: ${e.message})")
                    }
                }
                out == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                else -> return
            }
        }
    }

    private fun tryQueueInputLocked() {
        val c = codec ?: return
        drainOutputSyncLocked(c, outputDrainWaitUs(c))
        while (pendingFrames.isNotEmpty() && codec === c) {
            val inIdx = try {
                c.dequeueInputBuffer(0L)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "dequeueInputBuffer: ${e.message}")
                break
            }
            if (inIdx < 0) break
            val pending = pendingFrames.removeFirst()
            val data = pending.bytes
            val buf = c.getInputBuffer(inIdx)
            if (buf == null) {
                pendingFrames.addFirst(pending)
                break
            }
            if (buf.remaining() < data.size) {
                pendingFrames.addFirst(pending)
                onError(IllegalStateException("Input buffer too small for frame"))
                break
            }
            buf.clear()
            buf.put(data)
            if (auHeadHexLogsRemaining > 0) {
                auHeadHexLogsRemaining--
                val hn = min(16, data.size)
                val hex = data.sliceArray(0 until hn).joinToString(" ") { b ->
                    "%02X".format(b.toInt() and 0xFF)
                }
                Log.d(TAG, "AU first $hn bytes: $hex")
            }
            val pts = ptsUs
            ptsUs += ptsStepUs
            try {
                c.queueInputBuffer(inIdx, 0, data.size, pts, pending.flags)
            } catch (e: Exception) {
                pendingFrames.addFirst(pending)
                Log.w(TAG, "queueInputBuffer: ${e.message}")
                break
            }
            inputsQueued++
            if (!warnedDecoderOutputStall && inputsQueued >= 45L && outputBuffersSeen == 0) {
                warnedDecoderOutputStall = true
                val nm = try {
                    c.name
                } catch (_: Exception) {
                    "unknown"
                }
                Log.w(
                    TAG,
                    "No output after $inputsQueued inputs for $nm (outputBuffersSeen=0 this session). " +
                        "This codec accepted input but never returned a renderable output buffer. " +
                        "C2/Google SW + H.264 High (100) often fails here — use Raw SPS / HW decode. " +
                        "If you still see colors or blocky garbage, it is usually the last frame from a " +
                        "previous decoder on the same SurfaceTexture, not a successful SW decode."
                )
            }
            if (inputsQueued <= 5L || inputsQueued % 60L == 0L) {
                Log.i(
                    TAG,
                    "queueInputBuffer #$inputsQueued bytes=${data.size} key=${pending.flags != 0} " +
                        "outputs=$outputBuffersSeen"
                )
            }
            drainOutputSyncLocked(c, outputDrainWaitUs(c))
        }
        drainOutputSyncLocked(c, outputDrainWaitUs(c))
    }

    companion object {
        private const val TAG = "MannyDisplay"
        private const val MAX_BOOT_FRAMES = 90
        private const val MAX_PENDING_FRAMES = 90

        /**
         * Monotonic PTS when MDSP has no timestamps. Use ~one frame at 30fps so B-frame reordering
         * and reference lists stay coherent; 1ms steps look like ~1000fps and often cause macroblocking.
         */
        private const val PTS_STEP_US = 33_333L

        /** SW decoders use the same spacing (was validated separately). */
        private const val SOFTWARE_PTS_STEP_US = 33_333L

        /**
         * [spsForCsd] is either a normal SPS NAL (byte0 = header with type 7, byte1 = profile_idc) or,
         * after [H264SpsVuiPatcher.rewriteSpsWithBt709Vui], RBSP **without** the NAL header (byte0 = profile_idc).
         */
        private fun profileIdcFromSpsCsd(spsForCsd: ByteArray): Int? {
            if (spsForCsd.isEmpty()) return null
            return if ((spsForCsd[0].toInt() and 0x1F) == 7 && spsForCsd.size >= 2) {
                spsForCsd[1].toInt() and 0xFF
            } else {
                spsForCsd[0].toInt() and 0xFF
            }
        }
    }
}
