package com.compress.all.flutter_compress

import android.content.Context
import android.media.MediaCodecInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.DefaultMuxer
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Media3-Transformer video transcoder. Owns only the encode pipeline (bitrate,
 * scaling, codec fallback, progress, cancellation); metadata, thumbnails and
 * saving live in their own classes ([MediaProbe], [Thumbnailer], [DownloadSaver]).
 *
 * One [Transformer] runs at a time — the Dart layer calls compress sequentially.
 * All Transformer interaction happens on the main looper (see the plugin).
 */
class CompressionEngine(
    private val context: Context,
    private val onProgress: (Map<String, Any?>) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val progressHolder = ProgressHolder()
    private var activeTransformer: Transformer? = null
    private var activeId: String? = null
    private var cancelledId: String? = null
    private var pollRunnable: Runnable? = null

    /**
     * The suspended `runTransformer` call for the active job.
     *
     * `Transformer.cancel()` tears the pipeline down **without** invoking
     * `Transformer.Listener` (Media3 logs "Export error after export ended" and
     * swallows any late codec error), so cancellation has to resume this itself
     * or the caller's future would hang forever.
     */
    private var activeCont: CancellableContinuation<ExportResult>? = null

    /**
     * A cancel that arrived before its job registered.
     *
     * Dart binds the job id to its token before the channel call lands, so a
     * cancel in that window would otherwise be dropped and the job would run to
     * completion despite the token reading cancelled. Dart issues one compress at
     * a time, so remembering the latest id is enough.
     */
    private var preCancelledId: String? = null

    /** Whether this job started the foreground service, so `stop` stays balanced. */
    private var serviceStarted = false

    // ---- estimate ----------------------------------------------------------

    fun estimate(path: String, config: CompressionConfig): Map<String, Any?> {
        val info = MediaProbe.videoInfo(path)
        val durationMs = clampDuration(info["durationMs"] as Long, config)
        val (tw, th) = SizeMath.targetDimensions(
            info["width"] as Int,
            info["height"] as Int,
            config,
            info["rotation"] as Int,
        )
        val videoBps = SizeMath.videoBitrateBps(config, durationMs, info["bitrateKbps"] as Int, th)
        val audioBps = if (config.removeAudio) 0 else (config.audioBitrateKbps ?: 128) * 1000
        val totalBits = (videoBps + audioBps).toLong() * durationMs / 1000
        return mapOf(
            "estimatedSizeBytes" to totalBits / 8,
            "estimatedBitrateKbps" to (videoBps + audioBps) / 1000,
            "targetWidth" to tw,
            "targetHeight" to th,
        )
    }

    // ---- compress ----------------------------------------------------------

    suspend fun compress(
        id: String,
        path: String,
        config: CompressionConfig,
        outputDir: String? = null,
        outputName: String? = null,
    ): Map<String, Any?> {
        // A cancel may have landed before this call did.
        if (preCancelledId == id) {
            preCancelledId = null
            throw CompressionCancelledException()
        }
        val info = MediaProbe.videoInfo(path)
        val srcW = info["width"] as Int
        val srcH = info["height"] as Int
        val rotation = info["rotation"] as Int
        val (dispW, dispH) = if (rotation % 180 != 0) srcH to srcW else srcW to srcH
        val originalSize = File(path).length()
        val durationMs = clampDuration(info["durationMs"] as Long, config)
        val (tw, th) = SizeMath.targetDimensions(srcW, srcH, config, rotation)
        val videoMime = resolveVideoMime(config.codec)
        val usedCodec = if (videoMime == MimeTypes.VIDEO_H265) "h265" else "h264"
        val videoBps = SizeMath.videoBitrateBps(config, durationMs, info["bitrateKbps"] as Int, th)
        // Android's Media3 muxer only produces mp4, so the extension is always
        // mp4 regardless of the requested container.
        val outFile = context.resolveOutput(outputDir, outputName, path, "mp4")

        // What the encode actually produced, as opposed to what we asked for
        // (CLAUDE.md §12.1). Callers can only trust a request if we report back.
        var actualFrameRate: Double? = null
        var actualHasAudio: Boolean? = null
        var outDurationMs = durationMs
        try {
            val export = runTransformer(
                id, buildEditedItem(path, config, dispW, dispH, tw, th), outFile, videoMime,
                encoderSettings(config, videoMime, videoBps), config.notification,
            )
            // Media3 1.9 renamed `durationMs` to `approximateDurationMs` (same value:
            // the muxed track span) and deprecated the old field.
            val exportMs = export.approximateDurationMs
            if (exportMs > 0) outDurationMs = exportMs
            if (export.videoFrameCount > 0 && exportMs > 0) {
                actualFrameRate = export.videoFrameCount * 1000.0 / exportMs
            }
            actualHasAudio = export.audioMimeType != null

            // A large gap here means the encoder ignored the requested bitrate, so
            // a target size won't be met — worth surfacing, but only when it's bad.
            val achieved = export.averageVideoBitrate
            if (achieved > 0 && achieved < videoBps / 2) {
                Log.w(
                    TAG,
                    "encoder delivered ${achieved / 1000}kbps of ${videoBps / 1000}kbps " +
                        "requested (${export.videoEncoderName}); output will undershoot the target",
                )
            }
        } catch (e: Throwable) {
            // Cancellation and export errors both leave a partially muxed file
            // behind; don't let it accumulate in the cache.
            outFile.delete()
            throw e
        }

        val compressedSize = outFile.length()
        val skipped = SizeMath.keepsOriginal(
            compressedSize, originalSize, config.keepOriginalIfLarger, config.minSavingsPercent,
        )
        if (skipped) outFile.delete()
        return mapOf(
            "id" to id,
            "outputPath" to if (skipped) path else outFile.absolutePath,
            "originalSizeBytes" to originalSize,
            "compressedSizeBytes" to if (skipped) originalSize else compressedSize,
            "width" to if (skipped) srcW else tw,
            "height" to if (skipped) srcH else th,
            // The *output* duration: a muxer told the wrong duration truncates
            // the file, and reporting the source length would hide that.
            "durationMs" to if (skipped) durationMs else outDurationMs,
            "codec" to usedCodec,
            "skipped" to skipped,
            "frameRate" to actualFrameRate,
            "hasAudio" to if (skipped) null else actualHasAudio,
        )
    }

    private fun buildEditedItem(
        path: String, config: CompressionConfig, dispW: Int, dispH: Int, tw: Int, th: Int,
    ): EditedMediaItem {
        val item = MediaItem.Builder().setUri(Uri.fromFile(File(path)))
        if (config.trimStartMs != null && config.trimEndMs != null) {
            item.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(config.trimStartMs)
                    .setEndPositionMs(config.trimEndMs)
                    .build(),
            )
        }
        // Only attach a scaling effect when the display size actually changes.
        // Attaching it unconditionally runs every frame through the GL pipeline,
        // which on slower devices produces frames faster than the encoder drains
        // them — the surface runs out of buffers and frames are silently dropped.
        // [dispW]/[dispH] are upright pixels (rotation already swapped).
        val effects = if (tw == dispW && th == dispH) {
            Effects(emptyList(), emptyList())
        } else {
            Effects(
                emptyList(),
                listOf(Presentation.createForWidthAndHeight(tw, th, Presentation.LAYOUT_SCALE_TO_FIT)),
            )
        }
        return EditedMediaItem.Builder(item.build())
            .setRemoveAudio(config.removeAudio)
            .setEffects(effects)
            .build()
    }

    /**
     * Encoder settings for this job.
     *
     * Target-size mode pins **CBR**. With the default VBR the bitrate is only a
     * soft average: the rate controller spends what it thinks the content needs,
     * and re-encoding already-compressed footage looks "easy" to it (the first
     * encode already discarded the fine detail), so it undershoots hard — an
     * 80 MB target could land near 20 MB. Quality modes stay VBR, where letting
     * the bitrate float with content is exactly the point.
     *
     * Falls back to VBR when no encoder Media3 would use for [videoMime] has CBR
     * ([supportsCbr]).
     */
    private fun encoderSettings(
        config: CompressionConfig,
        videoMime: String,
        videoBps: Int,
    ): VideoEncoderSettings {
        val builder = VideoEncoderSettings.Builder().setBitrate(videoBps)
        val cbrSupported = supportsCbr(videoMime)
        val useCbr = config.targetSizeMB != null && cbrSupported
        if (useCbr) {
            builder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }
        // Media3 defaults `operating-rate` to Integer.MAX_VALUE. MediaCodec's
        // documented sentinel for "as fast as possible" is Short.MAX_VALUE, so
        // INT_MAX is out of contract; older Qualcomm OMX encoders can react to it
        // by dropping input frames. Priority 1 = non-realtime, correct for a
        // transcode (and what Media3 already requests).
        builder.setEncoderPerformanceParameters(OPERATING_RATE_MAX, PRIORITY_NON_REALTIME)
        return builder.build()
    }

    private suspend fun runTransformer(
        id: String,
        editedItem: EditedMediaItem,
        outFile: File,
        videoMime: String,
        videoEncoderSettings: VideoEncoderSettings,
        notification: CompressionService.NotificationSpec?,
    ): ExportResult = suspendCancellableCoroutine { cont ->
        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(videoEncoderSettings)
            .setEnableFallback(true) // let Media3 downgrade unsupported settings
            .build()

        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory)
            // Use the default muxer factory. Its `long` overload is NOT a timeout:
            // since Media3 1.4.x that parameter is `videoDurationMs`, so passing a
            // "generous timeout" told the muxer the video was that many ms long
            // and truncated every longer input to it (1.9 deprecates the overload
            // but it still means a duration). The no-arg constructor leaves the
            // duration unset (C.TIME_UNSET), i.e. "use the real duration".
            // Since 1.9 DefaultMuxer writes through Media3's InAppMp4Muxer rather
            // than the platform MediaMuxer.
            .setMuxerFactory(DefaultMuxer.Factory())
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, result: ExportResult) {
                    finishJob()
                    if (cont.isActive) cont.resume(result)
                }

                override fun onFallbackApplied(
                    composition: Composition,
                    original: TransformationRequest,
                    fallback: TransformationRequest,
                ) {
                    // Media3 silently downgraded what we asked for.
                    Log.w(TAG, "fallback applied: $original -> $fallback")
                }

                override fun onError(c: Composition, r: ExportResult, e: ExportException) {
                    // Read before finishJob(), which clears the flag.
                    val wasCancelled = cancelledId == id
                    finishJob()
                    if (!cont.isActive) return
                    if (wasCancelled) cont.resumeWithException(CompressionCancelledException())
                    else cont.resumeWithException(RuntimeException(describe(e), e))
                }
            })
            .build()

        cont.invokeOnCancellation { mainHandler.post { runCatching { transformer.cancel() } } }
        // Register, re-check, and start on the main looper, the same queue abort()
        // uses. A cancel posted while the file was probed sets preCancelledId
        // before this runnable, so the job must not reach transformer.start.
        mainHandler.post {
            if (!cont.isActive) return@post
            activeTransformer = transformer
            activeId = id
            activeCont = cont
            serviceStarted = CompressionService.start(context, notification)
            if (preCancelledId == id) {
                preCancelledId = null
                runCatching { transformer.cancel() }
                val waiting = activeCont
                finishJob()
                if (waiting != null && waiting.isActive) {
                    waiting.resumeWithException(CompressionCancelledException())
                }
                return@post
            }
            transformer.start(singleItemComposition(editedItem), outFile.absolutePath)
            startProgressPolling(id, outFile)
        }
    }

    /** Tear down the active job's bookkeeping. Must run on the main looper. */
    private fun finishJob() {
        stopProgressPolling()
        activeTransformer = null
        activeId = null
        activeCont = null
        cancelledId = null
        if (serviceStarted) {
            serviceStarted = false
            CompressionService.stop(context)
        }
    }

    // ---- progress / cancel -------------------------------------------------

    private fun startProgressPolling(id: String, out: File) {
        val start = System.nanoTime()
        pollRunnable = object : Runnable {
            override fun run() {
                val t = activeTransformer ?: return
                if (t.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    val fraction = progressHolder.progress / 100.0
                    val elapsedMs = (System.nanoTime() - start) / 1_000_000
                    onProgress(
                        mapOf(
                            "id" to id,
                            "progress" to fraction,
                            "estimatedRemainingMs" to
                                if (fraction > 0.01) ((elapsedMs / fraction) - elapsedMs).toLong() else null,
                            "currentOutputBytes" to if (out.exists()) out.length() else null,
                        ),
                    )
                }
                mainHandler.postDelayed(this, 250)
            }
        }.also { mainHandler.post(it) }
    }

    private fun stopProgressPolling() {
        pollRunnable?.let { mainHandler.removeCallbacks(it) }
        pollRunnable = null
    }

    /** Cancel [id], or the active job when [id] is null. */
    fun cancel(id: String?) {
        val requested = id ?: activeId ?: return
        mainHandler.post { abort(requested) }
    }

    fun cancelAll() {
        mainHandler.post { abort(activeId) }
    }

    /**
     * Stop the active job and complete its caller with a cancellation.
     *
     * `Transformer.cancel()` never calls back into [Transformer.Listener], so
     * resuming the continuation here is what keeps `compress()` from hanging.
     * Runs on the main looper, where all job state is mutated.
     */
    private fun abort(id: String?) {
        if (id == null) return
        if (id != activeId) {
            // Either already finished, or it hasn't registered yet — remember it
            // so compress() can refuse to start.
            preCancelledId = id
            return
        }
        cancelledId = id
        runCatching { activeTransformer?.cancel() }
        val cont = activeCont
        finishJob()
        // A racing onError may already have resumed it; isActive guards that.
        if (cont != null && cont.isActive) {
            cont.resumeWithException(CompressionCancelledException())
        }
    }

    fun isCompressing(): Boolean = activeTransformer != null

    // ---- helpers -----------------------------------------------------------

    private fun clampDuration(fullDurationMs: Long, config: CompressionConfig): Long {
        val s = config.trimStartMs
        val e = config.trimEndMs
        return if (s != null && e != null) (e - s).coerceAtLeast(1) else fullDurationMs
    }

    /** Requested codec → mime, falling back to H.264 when there's no HEVC encoder. */
    private fun resolveVideoMime(codec: String): String {
        val hasHevc = EncoderUtil.getSupportedEncoders(MimeTypes.VIDEO_H265).isNotEmpty()
        return if (codec == "h265" && hasHevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
    }

    private fun describe(e: ExportException): String = buildString {
        append("code=").append(e.errorCode)
        e.message?.let { append("; ").append(it) }
        e.cause?.let { append("; cause=").append(it.message ?: it.toString()) }
    }

    private companion object {
        const val TAG = "FlutterCompress"

        /** MediaCodec's documented "as fast as possible" operating rate. */
        const val OPERATING_RATE_MAX = 32767 // Short.MAX_VALUE
        const val PRIORITY_NON_REALTIME = 1
    }
}

/**
 * Whether the encoders Media3 will choose from offer constant bitrate.
 *
 * Media3's default selector uses hardware encoders only, as long as the phone has
 * one, and an export fails with code 4003 when none of them has the requested
 * bitrate mode. So ask the same list. Asking every encoder broke all compression on
 * phones whose hardware H.264 encoder has no CBR (Galaxy A14/A15/A16 5G, Moto G 2025)
 * once Android 15 gave the software encoder CBR.
 */
internal fun supportsCbr(videoMime: String): Boolean =
    EncoderSelector.DEFAULT.selectEncoderInfos(videoMime).any { encoder ->
        EncoderUtil.isBitrateModeSupported(
            encoder, videoMime, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
        )
    }

/**
 * The one-item [Composition] every export runs.
 *
 * Media3 1.9 removed the `EditedMediaItemSequence` constructors, so the 1.4.1
 * call `EditedMediaItemSequence(item)` is a NoSuchMethodError under 1.9. Of the
 * replacements, only the deprecated `Builder(EditedMediaItem...)` keeps the 1.4
 * track semantics: the output carries the source's own tracks, minus any the
 * item removes. The non-deprecated `Builder(Set<trackType>)` and
 * `withAudioAndVideoFrom()` *force* the listed tracks instead: list audio, and a
 * `removeAudio` request or a source without audio gets a generated silent AAC
 * track. Media3 still ships the deprecated builder (b/445884217 tracks its
 * removal); a deliberate upgrade that drops it must choose track types here.
 *
 * HDR input is tone-mapped to SDR in OpenGL: Media3's default KEEP_HDR turns an
 * H.264 request into HEVC-HDR on phones with an HEVC HDR encoder (SCORECAT.md).
 */
@Suppress("DEPRECATION")
internal fun singleItemComposition(editedItem: EditedMediaItem): Composition =
    Composition.Builder(EditedMediaItemSequence.Builder(editedItem).build())
        .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
        .build()
