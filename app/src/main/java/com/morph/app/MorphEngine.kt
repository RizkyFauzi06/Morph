package com.morph.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.morph.app.core.*
import com.morph.app.ui.components.formatFileSize
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

object MorphEngine {

    private const val TAG = "MorphEngine"

    // Encoder names. Hardware ones are FFmpeg's MediaCodec wrappers; X264_NATIVE is x264 (NEON)
    // through MorphNative and never appears on an FFmpeg command line.
    private const val HW_H264 = "h264_mediacodec"
    internal const val X264_NATIVE = "x264-native"
    private const val SW_H264 = "libopenh264"
    /**
     * WebM is always VP8 in software. Both VP9 encoders failed frame-counted checks on a Redmi 15:
     * libvpx-vp9 (ffmpeg-kit 8.1.7) writes VP9 that no decoder reads (FFmpeg, libvpx, MediaCodec; WebM
     * or IVF; any thread/alt-ref/lossless/CRF setting), and vp9_mediacodec loses its last 30-60 frames
     * (a 1 s clip decodes to nothing). VP8 was complete, faster than vp8_mediacodec (1080p 10 s:
     * 7.4 s vs 12.7 s) and plays on every Android version.
     */
    private const val SW_WEBM = "libvpx"
    /** Stand-in for targets with a single fixed encoder (audio, GIF, AVI) and for Instant copy. */
    internal const val DEFAULT_ENCODER = "default"
    private val H264_TARGETS = setOf("mp4", "mkv", "mov")

    internal fun isHardwareEncoder(encoder: String) = encoder.endsWith("_mediacodec")

    /**
     * Encoders to try, fastest first. ffmpeg-kit-full is LGPL (no libx264), so software H.264 is
     * native x264 when libmorph-native is present, else libopenh264. A hardware encoder whose
     * firmware already proved it caps the bitrate below what this conversion needs is skipped.
     */
    internal fun videoEncoderOrder(
        targetExt: String,
        targetVideoBps: Long,
        hwCapBps: (String) -> Long?,
        nativeX264: Boolean
    ): List<String> {
        val chain = when (targetExt) {
            in H264_TARGETS -> listOfNotNull(HW_H264, X264_NATIVE.takeIf { nativeX264 }, SW_H264)
            "webm" -> listOf(SW_WEBM)
            else -> return listOf(DEFAULT_ENCODER)
        }
        return chain.filterNot { isHardwareEncoder(it) && hardwareTooSlowFor(hwCapBps(it), targetVideoBps) }
    }

    /** A recorded cap below the underflow line means this hardware run would be thrown away anyway. */
    internal fun hardwareTooSlowFor(capBps: Long?, targetVideoBps: Long): Boolean =
        capBps != null && capBps < targetVideoBps * UNDERFLOW_RATIO

    private const val BT709_TAGS = "-colorspace bt709 -color_primaries bt709 -color_trc bt709 -color_range tv"

    /**
     * Encoder-only flags. MediaCodec: CBR so drivers that honour it hit -b:v, -g for a ~2 s GOP
     * (FFmpeg's default is 1 frame). VP8 (libvpx): realtime speed 6-8, no lookahead; VP9-only options
     * (-row-mt, -tile-columns) must not be passed to it. BT.709 tags so nothing is labelled "gbr" (RGB).
     */
    internal fun videoCodecArgs(encoder: String, preset: Int): String = when (encoder) {
        HW_H264 -> "-c:v $encoder -bitrate_mode cbr -g 60 $BT709_TAGS"
        SW_WEBM -> "-c:v $SW_WEBM -deadline realtime -cpu-used ${vpxSpeed(preset)} -lag-in-frames 0 $BT709_TAGS"
        else -> "-c:v $encoder $BT709_TAGS"
    }

    internal fun vpxSpeed(preset: Int): Int = when (preset) {
        1 -> 7
        2 -> 8
        else -> 6
    }

    /** Hardware encoders take NV12 (YUV420SemiPlanar); many Qualcomm chips reject planar yuv420p. */
    internal fun encoderPixelFormat(encoder: String): String = if (isHardwareEncoder(encoder)) "nv12" else "yuv420p"

    /** Video bitrate per quality preset (High = the source-derived base). */
    internal fun videoBitrateForPreset(preset: Int, baseBps: Long): Long = when (preset) {
        1 -> (baseBps * 0.6).toLong()
        2 -> (baseBps * 0.35).toLong()
        else -> baseBps
    }

    /** Audio bitrate per target and quality preset (0 High, 1 Medium, 2 Low). Lossless targets ignore it. */
    internal fun audioKbpsFor(targetExt: String, preset: Int): Int {
        val (high, medium, low) = when (targetExt) {
            "webm" -> Triple(192, 128, 96)
            "mp3" -> Triple(320, 192, 128)
            "aac", "m4a" -> Triple(256, 192, 128)
            "opus" -> Triple(160, 128, 96)
            "ogg" -> Triple(256, 160, 112)
            else -> Triple(256, 160, 96) // mp4, mkv, mov, avi
        }
        return when (preset) { 1 -> medium; 2 -> low; else -> high }
    }

    /**
     * Keep the source audio (-c:a copy) instead of re-encoding it. High: whenever the target holds
     * the codec (no quality loss, no AAC encode time). Medium/Low: only when the source is already at
     * or under that preset's bitrate, since re-encoding would grow the file and still lose quality.
     * Exactly one audio stream: FFmpeg's default pick and the x264 mux's 1:a:0 must be the same one.
     */
    internal fun shouldCopyAudio(targetExt: String, preset: Int, audioCodecs: List<String>, sourceAudioBps: Long?, trimmed: Boolean = false): Boolean {
        if (preset == 3) return false // Instant copies every stream on its own
        // PBI 6.3: a copied track from a seeked input pushed the video late by the cut in MKV (FFmpeg 8,
        // Redmi 15: video started at 2.0 s, audio at 0). Re-encoding a cut track is cheap and always lines up.
        if (trimmed) return false
        val codec = audioCodecs.singleOrNull() ?: return false
        if (!ConversionCapabilityManager.canKeepAudioCodec(targetExt, codec)) return false
        if (preset == 0) return true
        val bps = sourceAudioBps ?: return false
        return bps in 1..audioKbpsFor(targetExt, preset) * 1000L
    }

    /** Media time after which a running hardware encode is checked for an ignored bitrate. */
    private const val EARLY_BITRATE_CHECK_MS = 5_000L

    /** Output under this share of the target size = the driver ignored -b:v (Redmi 15: ~13%). */
    private const val UNDERFLOW_RATIO = 0.35

    /** Software output at least twice as dense as hardware => the driver, not the content, was the cause. */
    internal fun confirmsHwIgnoredBitrate(hwBytesPerMs: Double, swBytesPerMs: Double): Boolean =
        hwBytesPerMs > 0 && swBytesPerMs >= hwBytesPerMs * 2

    internal fun isBitrateUnderflow(outputBytes: Long, targetBitsPerSec: Long, durationMs: Long): Boolean {
        if (durationMs <= 0 || targetBitsPerSec <= 0) return false
        val expectedBytes = targetBitsPerSec / 8.0 * (durationMs / 1000.0)
        return outputBytes < expectedBytes * UNDERFLOW_RATIO
    }

    /** HFX-4A: longest rendered PDF page edge (~A4 at 300 DPI) to stay clear of OutOfMemoryError. */
    private const val MAX_PDF_RENDER_EDGE_PX = 2480f

    /** Which converter handles a conversion. Pure, so the whole offered matrix is unit-tested. */
    internal enum class Route { PDF_TO_IMAGES, PDF_COMPRESS, IMAGES_TO_PDF, SVG_TO_IMAGE, DDS_TO_PNG, EPUB_TO_TXT, TXT_TO_EPUB, DOCUMENT, IMAGE, MEDIA }

    /** Images Android decodes (decodeBitmap). SVG and DDS have their own routes; TIFF has no Android decoder. */
    internal fun isDecodableImage(ext: String): Boolean =
        FileCategoryManager.getCategory(ext) == FileCategory.IMAGE && ext !in setOf("svg", "dds", "tiff", "tif")

    internal fun routeFor(inputExt: String, targetExt: String): Route = when {
        inputExt == "pdf" && targetExt in listOf("jpg", "jpeg", "png", "webp") -> Route.PDF_TO_IMAGES
        inputExt == "pdf" && targetExt == "pdf" -> Route.PDF_COMPRESS
        // GIF, ICO and HEIC/HEIF used to fall through to FFmpeg, whose audio recipe ("-vn") always failed
        targetExt == "pdf" && isDecodableImage(inputExt) -> Route.IMAGES_TO_PDF
        inputExt == "svg" && targetExt in listOf("png", "jpg", "jpeg", "webp") -> Route.SVG_TO_IMAGE
        inputExt == "dds" && targetExt == "png" -> Route.DDS_TO_PNG
        inputExt == "epub" && targetExt == "txt" -> Route.EPUB_TO_TXT
        inputExt == "txt" && targetExt == "epub" -> Route.TXT_TO_EPUB
        inputExt in setOf("pdf", "docx", "md", "markdown") && targetExt in setOf("epub", "txt") -> Route.DOCUMENT
        isDecodableImage(inputExt) && targetExt in listOf("png", "jpg", "jpeg", "webp", "bmp") -> Route.IMAGE
        else -> Route.MEDIA // video and audio through FFmpeg
    }

    sealed class ConvertState {
        object Idle : ConvertState()
        data class Converting(val format: String, val progress: Int) : ConvertState()
        object Success : ConvertState()
        data class Error(val message: String, val originalUri: Uri? = null, val targetFormat: String = "") : ConvertState()
    }

    val currentStatus = MutableStateFlow<ConvertState>(ConvertState.Idle)

    private var activeJob: Job? = null

    suspend fun executeConversion(
        context: Context,
        inputUri: Uri,
        outputExtension: String,
        originalFileName: String,
        qualityPreset: Int,
        onProgress: (String, Int) -> Unit,
        videoResolution: Int = 0, // PBI 5.2: target short side (1080/720/480), 0 = original
        videoFps: Int = 0, // PBI 5.2: 60/30/24, 0 = original
        outputBaseName: String? = null, // PBI 6.1: name the user typed, without extension
        trim: TrimRange? = null, // PBI 6.3: part of a video to keep, null = whole clip
        onResultDetail: (String) -> Unit = {} // HFX-5: e.g. PDF size comparison (kept last: callers pass it as a trailing lambda)
    ): String = withContext(Dispatchers.IO) {
        // Routing reads the real input name; everything below names its output after outputName
        val inputExt = originalFileName.substringAfterLast('.', "").trim().lowercase()
        val targetExt = outputExtension.trim().removePrefix(".").lowercase()
        val outputName = OutputManager.outputNameFor(originalFileName, outputBaseName)
        activeJob = coroutineContext[Job]

        val resultDeferred = CompletableDeferred<String>()

        try {
            when (routeFor(inputExt, targetExt)) {
                Route.PDF_TO_IMAGES -> {
                    convertPdfToImages(context, inputUri, targetExt, outputName, qualityPreset, onProgress,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.PDF_COMPRESS -> {
                    compressPdf(context, inputUri, outputName, qualityPreset, onProgress, onResultDetail,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.IMAGES_TO_PDF -> {
                    resultDeferred.complete(
                        writeImagesToPdf(context, listOf(inputUri), outputName, onProgress = onProgress)
                    )
                }
                Route.SVG_TO_IMAGE -> {
                    convertSvgToImage(context, inputUri, targetExt, outputName, qualityPreset, onProgress,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.DDS_TO_PNG -> {
                    convertDdsToPng(context, inputUri, outputName, onProgress,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.EPUB_TO_TXT -> {
                    convertEpubToTxt(context, inputUri, outputName, onProgress,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.TXT_TO_EPUB -> {
                    convertTxtToEpub(context, inputUri, outputName, onProgress,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.DOCUMENT -> {
                    convertDocument(context, inputUri, inputExt, targetExt, outputName, onProgress,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.IMAGE -> {
                    convertImageNatively(context, inputUri, targetExt, outputName, qualityPreset, onProgress,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
                Route.MEDIA -> {
                    convertMediaWithFFmpeg(context, inputUri, inputExt, targetExt, outputName, qualityPreset, videoResolution, videoFps, trim, onProgress, onResultDetail,
                        { path -> resultDeferred.complete(path) },
                        { err -> resultDeferred.completeExceptionally(IOException(err)) }
                    )
                }
            }

            resultDeferred.await()
        } finally {
            if (activeJob == coroutineContext[Job]) {
                activeJob = null
            }
            withContext(NonCancellable) {
                currentStatus.value = ConvertState.Idle
            }
        }
    }

    // --- 1. MEDIA CONVERTER (FFMPEG) ---
    private suspend fun convertMediaWithFFmpeg(
        context: Context,
        inputUri: Uri,
        inputExt: String,
        targetExt: String,
        originalFileName: String,
        qualityPreset: Int,
        videoResolution: Int,
        videoFps: Int,
        trim: TrimRange?,
        onProgress: (String, Int) -> Unit,
        onResultDetail: (String) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val tempInput = OutputManager.createTempFile(context, "in_media", inputExt)
        val tempOutput = OutputManager.createTempFile(context, "out_media", targetExt)

        try {
            updateProgress(targetExt, strings.enginePreparingMedia, 5, onProgress)

            // Read the source straight from its content:// URI ("saf:" protocol) so big videos
            // don't need a full copy in cache (2x storage). Each saf: parameter is single-use.
            var useSaf = true
            fun inputArg(): String =
                if (useSaf) FFmpegKitConfig.getSafParameterForRead(context, inputUri) else tempInput.absolutePath

            var inputSize = getFileSizeFromUri(context, inputUri)
            // Clean cache copy of the source: used when saf: can't be probed or a saf: run fails
            fun copyInputToCache() {
                useSaf = false
                tempInput.delete()
                context.contentResolver.openInputStream(inputUri)?.use { input ->
                    FileOutputStream(tempInput).use { output -> input.copyTo(output) }
                } ?: throw IOException(strings.engineErrReadInput)
                if (!tempInput.exists() || tempInput.length() <= 0) {
                    throw IOException(strings.engineErrInputEmpty)
                }
                inputSize = tempInput.length()
            }

            var mediaInfo = try {
                FFprobeKit.getMediaInformation(inputArg()).mediaInformation
            } catch (e: Exception) {
                Log.w(TAG, "SAF probe failed, falling back to cache copy", e)
                null
            }

            if (mediaInfo == null || mediaInfo.streams.isNullOrEmpty()) {
                // Non-seekable providers (streams, some cloud apps), or a saf: probe that saw no
                // streams: copy to cache so codecs are read reliably (Instant depends on them)
                copyInputToCache()
                mediaInfo = FFprobeKit.getMediaInformation(inputArg()).mediaInformation
            }

            // Audio output from a video with no audio stream would be an empty/broken file
            if (ConversionCapabilityManager.isAudioOnlyTarget(targetExt) &&
                mediaInfo?.streams?.none { it.type.equals("audio", ignoreCase = true) } == true
            ) {
                throw IOException(strings.engineErrNoAudioTrack)
            }

            val totalDurationStr = mediaInfo?.duration
            val sourceDurationMs = (totalDurationStr?.toDoubleOrNull()?.times(1000))?.toLong() ?: 0L
            // PBI 6.3: clamped to the probed length (null again if it covers the whole clip).
            // Progress and the bitrate guard measure the output, so they use the kept length.
            val keptTrim = trim?.let { if (sourceDurationMs > 0) TrimRange.of(it.startMs, it.endMs, sourceDurationMs) else it }
            val totalDurationMs = keptTrim?.durationMs ?: sourceDurationMs

            val originalBitrateBps = if (sourceDurationMs > 0 && inputSize > 0) {
                ((inputSize * 8.0) / (sourceDurationMs / 1000.0)).toLong()
            } else {
                4000000L
            }
            // PBI 5.2: fewer pixels need proportionally fewer bits, or 480p stays as big as 1080p
            val sourceShortSide = mediaInfo?.streams
                ?.firstOrNull { it.type.equals("video", ignoreCase = true) && !isAttachedPicture(it) }
                ?.let { minOf(it.width ?: 0L, it.height ?: 0L) } ?: 0L
            val pixelRatio = if (videoResolution > 0 && sourceShortSide > videoResolution) {
                (videoResolution.toDouble() / sourceShortSide).let { it * it }
            } else 1.0
            val videoBitrateBps = (originalBitrateBps * 0.9 * pixelRatio).toLong().coerceIn(400000L, 20000000L)

            // Video rotation check
            val videoRotation = getVideoRotation(mediaInfo)

            // Lossless / Stream Copy validation (extension-level rule)
            val isLosslessSupported = ConversionCapabilityManager.isLosslessCompatible(inputExt, targetExt)
            // Crucial: If video has rotation metadata and target is MKV or WebM, stream copy causes unrotated orientation on Android
            // PBI 5.2: a resolution/FPS change needs re-encoding, so Instant (-c copy) is off
            // PBI 6.3: a copy can only cut on keyframes (seconds off), so a trim re-encodes too
            val wantsVideoChange = videoResolution > 0 || videoFps > 0 || keptTrim != null
            val rotationBlocksCopy = ConversionCapabilityManager.rotationBlocksStreamCopy(videoRotation, targetExt)
            val codecsFit = qualityPreset != 3 || isStreamCopyCodecSafe(mediaInfo, targetExt)
            val isLosslessCapable = !wantsVideoChange && isLosslessSupported && !rotationBlocksCopy &&
                // BUG-03: the probed source codecs must really fit the target container
                codecsFit

            // Told to the user on success, so "Instant" never silently becomes a full re-encode
            var instantNote: String? = null
            val effectivePreset = if (qualityPreset == 3 && !isLosslessCapable) {
                Log.i(TAG, "Instant not used for $inputExt -> $targetExt: rotation=$videoRotation " +
                    "codecsFit=$codecsFit videoChange=$wantsVideoChange extOk=$isLosslessSupported")
                instantNote = when {
                    keptTrim != null -> strings.instantSkippedTrim
                    rotationBlocksCopy -> strings.instantSkippedRotation(targetExt.uppercase())
                    !codecsFit -> strings.instantSkippedCodec(targetExt.uppercase())
                    else -> strings.instantSkippedGeneric
                }
                0 // Fallback to High if format/codec doesn't support stream copying
            } else {
                qualityPreset
            }

            fun failed(r: Pair<ReturnCode?, String>) = !ReturnCode.isSuccess(r.first) && !ReturnCode.isCancel(r.first)

            // Software decoding only: FFmpeg's MediaCodec decoders lost the colour range on a Redmi 15
            // (dark output) and gave no measurable speed-up (0.93x -> 0.94x), so they were removed.
            val prefs = MorphPrefs(context)
            val firmware = Build.FINGERPRINT ?: ""
            val sourceVideo = mediaInfo?.streams
                ?.firstOrNull { it.type.equals("video", ignoreCase = true) && !isAttachedPicture(it) }
            val audioStreams = mediaInfo?.streams?.filter { it.type.equals("audio", ignoreCase = true) }.orEmpty()
            val hasAudio = audioStreams.isNotEmpty()
            val sourceAudioBps = audioStreams.singleOrNull()?.bitrate?.toLongOrNull()
            // Turned off once a run that kept the source audio failed, so a bad track can't fail the job
            var keepAudio = true
            var lastRunCopiedAudio = false

            // Tries each encoder (hardware first) on the current input. Hardware failures are instant.
            suspend fun encodeWithFallback(preset: Int): Pair<ReturnCode?, String> {
                val targetVideoBps = videoBitrateForPreset(preset, videoBitrateBps)
                val copyAudio = keepAudio && shouldCopyAudio(targetExt, preset, audioStreams.map { it.codec ?: "" }, sourceAudioBps, trimmed = keptTrim != null)
                lastRunCopiedAudio = copyAudio
                // A kept track brings its own bitrate into the size the bitrate guard expects
                val audioBps = sourceAudioBps.takeIf { copyAudio } ?: (audioKbpsFor(targetExt, preset) * 1000L)
                val targetBps = targetVideoBps + audioBps
                val encoders = if (preset == 3) {
                    listOf(DEFAULT_ENCODER)
                } else {
                    videoEncoderOrder(targetExt, targetVideoBps, { prefs.hwEncoderCapBps(it, firmware) }, MorphNative.isAvailable)
                }
                var result: Pair<ReturnCode?, String> = null to ""
                // Output rate (bytes per ms) the hardware run had when it was judged too small
                var hwBytesPerMs: Double? = null
                var hwEncoder: String? = null
                for ((index, encoder) in encoders.withIndex()) {
                    if (index > 0) {
                        Log.w(TAG, "${encoders[index - 1]} not used (rc=${result.first?.value}): ${result.second.takeLast(300).trim()}; trying $encoder")
                        updateProgress(targetExt, strings.enginePreparingMedia, 5, onProgress)
                    }
                    // Vendor drivers may ignore -b:v even in CBR (Redmi 15: 79 MB -> 5.5 MB at Medium,
                    // ~1.5 Mbps whatever the target). Any preset is guarded when software can redo it.
                    val watchBitrate = isHardwareEncoder(encoder) && index < encoders.lastIndex
                    // Set from FFmpegKit's statistics thread, read here after the session ends
                    val underflow = java.util.concurrent.atomic.AtomicBoolean(false)
                    val rateAtAbort = java.util.concurrent.atomic.AtomicReference<Double>(null)
                    tempOutput.delete()
                    result = if (encoder == X264_NATIVE) {
                        runNativeX264(
                            context, ::inputArg, tempOutput, targetExt, preset, targetVideoBps, sourceVideo,
                            videoRotation, videoResolution, videoFps, hasAudio, copyAudio, keptTrim, totalDurationMs, onProgress
                        )
                    } else {
                        runFFmpeg(
                            buildFFmpegCommand(inputArg(), tempOutput, inputExt, targetExt, preset, videoBitrateBps, videoRotation, videoResolution, videoFps, encoder, copyAudio, keptTrim),
                            targetExt, totalDurationMs, onProgress,
                            // Decide after 5 s of video instead of wasting a whole hardware encode
                            abortWhen = if (watchBitrate) { bytes, timeMs ->
                                (timeMs >= EARLY_BITRATE_CHECK_MS && isBitrateUnderflow(bytes, targetBps, timeMs))
                                    .also { if (it) rateAtAbort.set(bytes.toDouble() / timeMs) }
                            } else null,
                            onAbort = { underflow.set(true) }
                        )
                    }
                    // Clips shorter than the early check are judged on the finished file
                    if (watchBitrate && !underflow.get() && !failed(result) && !ReturnCode.isCancel(result.first)) {
                        underflow.set(isBitrateUnderflow(tempOutput.length(), targetBps, totalDurationMs))
                        if (underflow.get()) rateAtAbort.set(tempOutput.length().toDouble() / totalDurationMs)
                    }
                    if (underflow.get()) {
                        Log.w(TAG, "$encoder output far below target, redoing in software")
                        hwBytesPerMs = rateAtAbort.get()
                        hwEncoder = encoder
                        continue
                    }
                    if (!failed(result)) {
                        // Remember the cap only when software proves the content needed the bits.
                        // A static screen recording is small in software too and must not flag the device.
                        val hwRate = hwBytesPerMs
                        val hwName = hwEncoder
                        if (hwRate != null && hwName != null && !ReturnCode.isCancel(result.first) && totalDurationMs > 0 &&
                            confirmsHwIgnoredBitrate(hwRate, tempOutput.length().toDouble() / totalDurationMs)
                        ) {
                            val capBps = (hwRate * 8000).toLong()
                            Log.w(TAG, "$hwName caps the bitrate near $capBps bps on this firmware; skipping it when a target needs more")
                            prefs.setHwEncoderCapBps(hwName, firmware, capBps)
                        }
                        if (!ReturnCode.isCancel(result.first)) Log.i(TAG, "Video done: encode=$encoder")
                        break
                    }
                }
                return result
            }

            var usedPreset = effectivePreset
            var ffmpegResult = encodeWithFallback(usedPreset)

            // Safety net: if stream copy still fails (e.g. odd timestamps), re-encode instead of failing
            if (usedPreset == 3 && failed(ffmpegResult)) {
                Log.w(TAG, "Stream copy failed (${ffmpegResult.first?.value}), retrying with re-encode")
                instantNote = strings.instantSkippedGeneric
                usedPreset = 0
                updateProgress(targetExt, strings.enginePreparingMedia, 5, onProgress)
                ffmpegResult = encodeWithFallback(usedPreset)
            }

            // A kept source track the muxer rejects (or a damaged one) must not fail the job: encode it instead
            if (lastRunCopiedAudio && failed(ffmpegResult)) {
                Log.w(TAG, "Failed with the source audio kept (${ffmpegResult.first?.value}), retrying with re-encoded audio")
                keepAudio = false
                updateProgress(targetExt, strings.enginePreparingMedia, 5, onProgress)
                ffmpegResult = encodeWithFallback(usedPreset)
            }

            // Last resort: some providers' saf: fds misbehave for certain demuxers/muxers. Copy once
            // (useSaf turns false, so this can't repeat) and reuse that copy for every encoder.
            if (useSaf && failed(ffmpegResult)) {
                Log.w(TAG, "FFmpeg failed on saf: input (${ffmpegResult.first?.value}), retrying from cache copy")
                copyInputToCache()
                updateProgress(targetExt, strings.enginePreparingMedia, 5, onProgress)
                ffmpegResult = encodeWithFallback(usedPreset)
            }

            val returnCode = ffmpegResult.first

            if (ReturnCode.isSuccess(returnCode)) {
                updateProgress(targetExt, strings.engineFinalizingValidating, 98, onProgress)

                // Validate output file
                when (val valResult = ConversionValidator.validateFile(tempOutput, targetExt)) {
                    is ConversionValidator.ValidationResult.Invalid -> {
                        OutputManager.cleanTempFiles(tempInput, tempOutput)
                        withContext(Dispatchers.Main) {
                            val errMsg = strings.engineErrInvalidOutput(valResult.reason)
                            currentStatus.value = ConvertState.Error(errMsg, inputUri, targetExt)
                            onError(errMsg)
                        }
                    }
                    is ConversionValidator.ValidationResult.Valid -> {
                        val finalPath = OutputManager.finalizeOutput(context, tempOutput, originalFileName, targetExt)
                        OutputManager.cleanTempFiles(tempInput)
                        withContext(Dispatchers.Main) {
                            if (finalPath != null) {
                                currentStatus.value = ConvertState.Success
                                onProgress(strings.engineFinished100, 100)
                                instantNote?.let(onResultDetail)
                                onSuccess(finalPath)
                            } else {
                                currentStatus.value = ConvertState.Error(strings.engineErrSaveOutput, inputUri, targetExt)
                                onError(strings.engineErrSaveOutput)
                            }
                        }
                    }
                }
            } else if (ReturnCode.isCancel(returnCode)) {
                OutputManager.cleanTempFiles(tempInput, tempOutput)
                withContext(Dispatchers.Main) {
                    currentStatus.value = ConvertState.Idle
                    onError(strings.engineCancelled)
                }
            } else {
                val failLogs = ffmpegResult.second
                OutputManager.cleanTempFiles(tempInput, tempOutput)
                val errorMessage = when {
                    usedPreset == 3 ->
                        strings.engineErrStreamCopyIncompatible
                    failLogs.contains("does not support", ignoreCase = true) ->
                        strings.engineErrFormatNotSupported
                    else ->
                        strings.engineErrFFmpeg(returnCode?.value ?: -1)
                }
                withContext(Dispatchers.Main) {
                    currentStatus.value = ConvertState.Error(errorMessage, inputUri, targetExt)
                    onError(errorMessage)
                }
            }
        } catch (e: Exception) {
            OutputManager.cleanTempFiles(tempInput, tempOutput)
            throw e
        }
    }

    /**
     * Video filter chain for re-encoding: optional downscale (PBI 5.2 resolution, or the Low
     * preset's 854px cap), then force even dimensions so H.264/yuv420p never fails on odd sizes
     * (e.g. 1081x1921 phone recordings). FFmpeg autorotates first, so iw/ih are display-oriented.
     */
    internal fun buildVideoFilterArgs(preset: Int, videoResolution: Int, videoFps: Int, outPixFmt: String? = null): String {
        val filters = mutableListOf<String>()
        when {
            // Scale the short side to the target, never upscale, keep aspect ratio
            videoResolution > 0 -> filters += "scale='if(gt(iw,ih),-2,min($videoResolution,iw))':'if(gt(iw,ih),min($videoResolution,ih),-2)'"
            // Low: long side 854 at most; smaller clips keep their size (upscaling only cost time and bytes)
            preset == 2 -> filters += "scale='if(gt(iw,ih),min(854,iw),-2)':'if(gt(iw,ih),-2,min(854,ih))'"
        }
        // With an explicit output format, convert once here (BT.709 matrix) so swscale doesn't detour via RGB
        filters += if (outPixFmt != null) {
            "scale='trunc(iw/2)*2':'trunc(ih/2)*2':out_color_matrix=bt709:out_range=tv,format=$outPixFmt"
        } else {
            "scale='trunc(iw/2)*2':'trunc(ih/2)*2'"
        }
        val fpsArg = if (videoFps > 0) "-r $videoFps " else ""
        return "-vf \"${filters.joinToString(",")}\" $fpsArg"
    }

    /** "2.4 MB → 850 KB (-65%)"; a bigger result shows "(+12%)". */
    internal fun formatSizeChange(beforeBytes: Long, afterBytes: Long): String {
        val pct = if (beforeBytes > 0) Math.round((afterBytes - beforeBytes) * 100.0 / beforeBytes) else 0L
        val sign = if (pct > 0) "+" else ""
        return "${formatFileSize(beforeBytes)} → ${formatFileSize(afterBytes)} ($sign$pct%)"
    }

    internal fun buildFFmpegCommand(
        inputArg: String,
        tempOutput: File,
        inputExt: String,
        targetExt: String,
        preset: Int,
        videoBitrateBps: Long,
        videoRotation: Int,
        videoResolution: Int,
        videoFps: Int,
        videoEncoder: String,
        copyAudio: Boolean = false,
        trim: TrimRange? = null
    ): String {
        val qualityArgs = buildFFmpegQualityArgs(inputExt, targetExt, preset, videoBitrateBps, videoRotation, videoResolution, videoFps, videoEncoder, copyAudio)
        return "-y ${trimArgs(trim)}-i \"$inputArg\" $qualityArgs \"${tempOutput.absolutePath}\""
    }

    /** "-ss … -to … " before an input, or nothing. */
    private fun trimArgs(trim: TrimRange?): String = trim?.let { "${it.ffmpegInputArgs()} " } ?: ""

    /**
     * Software H.264 through native x264 (NEON): FFmpeg decodes + scales the source into a named
     * pipe as raw I420 at a constant frame rate, x264 encodes that to an Annex-B file, then FFmpeg
     * muxes it with the source audio. Same (ReturnCode, logs) shape as runFFmpeg.
     */
    private suspend fun runNativeX264(
        context: Context,
        inputArg: () -> String,
        tempOutput: File,
        targetExt: String,
        preset: Int,
        targetVideoBps: Long,
        source: com.arthenica.ffmpegkit.StreamInformation?,
        rotation: Int,
        videoResolution: Int,
        videoFps: Int,
        hasAudio: Boolean,
        copyAudio: Boolean,
        trim: TrimRange?,
        totalDurationMs: Long,
        onProgress: (String, Int) -> Unit
    ): Pair<ReturnCode?, String> {
        val width = source?.width?.toInt() ?: 0
        val height = source?.height?.toInt() ?: 0
        val streamIndex = source?.index
        if (width <= 0 || height <= 0 || streamIndex == null) return ReturnCode(1) to "x264: unknown source size"

        val (outW, outH) = MorphNative.outputSize(width, height, rotation, preset, videoResolution, source.sampleAspectRatio)
        val (fpsNum, fpsDen) = MorphNative.frameRate(source.averageFrameRate, videoFps)
        val kbps = (targetVideoBps / 1000).toInt().coerceAtLeast(100)
        val keyint = Math.round(fpsNum.toDouble() / fpsDen * 2).toInt().coerceAtLeast(1)

        // Never call FFmpegKitConfig.ignoreSignal(SIGPIPE) here: that flag makes FFmpegKit SKIP its own
        // signal(SIGPIPE, SIG_IGN) (verified in libffmpegkit.so term_init). nativeX264Open sets SIG_IGN.
        val pipe = FFmpegKitConfig.registerNewFFmpegPipe(context)
        val elementary = OutputManager.createTempFile(context, "x264_es", "h264")
        try {
            val handle = MorphNative.nativeX264Open(
                pipe, elementary.absolutePath, outW, outH, fpsNum, fpsDen, MorphNative.x264PresetFor(preset), kbps, keyint
            )
            if (MorphNative.isOpenError(handle)) return ReturnCode(1) to "x264 open failed ($handle)"

            // shortcut: a user cancel in the first ~0.5 s, before FFmpeg opens the pipe, can leave that
            // FFmpeg thread blocked in open(); the conversion still cancels, only the thread leaks.
            val (decode, frames) = try {
                coroutineScope {
                    val encoded = async(Dispatchers.IO) { MorphNative.nativeX264Encode(handle) }
                    val decode = runFFmpeg(
                        "-y ${trimArgs(trim)}-i \"${inputArg()}\" -map 0:$streamIndex -an -sn -dn " +
                            "-vf \"scale=$outW:$outH:out_color_matrix=bt709:out_range=tv,format=yuv420p\" " +
                            "-fps_mode cfr -r $fpsNum/$fpsDen -f rawvideo -pix_fmt yuv420p \"$pipe\"",
                        targetExt, totalDurationMs, onProgress
                    )
                    // FFmpeg failed before or while writing: release the reader instead of waiting
                    if (!ReturnCode.isSuccess(decode.first)) MorphNative.cancel()
                    decode to encoded.await()
                }
            } finally {
                MorphNative.nativeX264Close(handle) // after the encode call returned (structured scope)
            }
            // Order matters: a failed decode also cancels the reader (ERR_CANCELLED), but that must
            // stay a failure so the next encoder (libopenh264) gets its turn, not a user cancel
            if (ReturnCode.isCancel(decode.first)) return ReturnCode(ReturnCode.CANCEL) to decode.second
            if (!ReturnCode.isSuccess(decode.first)) return decode
            if (frames == MorphNative.ERR_CANCELLED) return ReturnCode(ReturnCode.CANCEL) to decode.second
            if (frames <= 0) return ReturnCode(1) to "x264 encode failed ($frames)\n${decode.second}"

            // Constant-rate video from the pipe + original audio; x264 already wrote BT.709 VUI
            // The same cut on the audio input keeps it in sync with the trimmed video
            val audioIn = if (hasAudio) "${trimArgs(trim)}-i \"${inputArg()}\" " else ""
            val audioCodec = if (copyAudio) "-c:a copy" else "-c:a aac -b:a ${audioKbpsFor(targetExt, preset)}k"
            val audioOut = if (hasAudio) "-map 1:a:0 $audioCodec " else ""
            val container = when (targetExt) {
                "mp4", "mov" -> "-movflags +faststart "
                else -> ""
            }
            return runFFmpeg(
                "-y -f h264 -framerate $fpsNum/$fpsDen -i \"${elementary.absolutePath}\" $audioIn" +
                    "-map 0:v:0 -c:v copy $audioOut$container\"${tempOutput.absolutePath}\"",
                // The mux is a quick copy: keep the bar where the decode left it instead of resetting it
                targetExt, totalDurationMs, onProgress = { _, _ -> }
            )
        } finally {
            FFmpegKitConfig.closeFFmpegPipe(pipe)
            elementary.delete()
        }
    }

    /** Runs one FFmpeg command and reports progress. Returns the return code and the full log. */
    private suspend fun runFFmpeg(
        command: String,
        targetExt: String,
        totalDurationMs: Long,
        onProgress: (String, Int) -> Unit,
        abortWhen: ((outputBytes: Long, mediaTimeMs: Long) -> Boolean)? = null,
        onAbort: () -> Unit = {}
    ): Pair<ReturnCode?, String> {
        val strings = AppStrings.get()
        val ffmpegSession = CompletableDeferred<ReturnCode?>()
        var aborted = false

        val session = FFmpegKit.executeAsync(
            command,
            { s -> ffmpegSession.complete(s.returnCode) },
            { log -> Log.d(TAG, "[FFmpeg] ${log.message}") },
            { stats ->
                if (!aborted && abortWhen != null && abortWhen(stats.size, stats.time.toLong())) {
                    aborted = true
                    onAbort()
                    FFmpegKit.cancel(stats.sessionId)
                }
                if (!ffmpegSession.isCompleted) {
                    if (totalDurationMs > 0) {
                        val percentage = ((stats.time.toFloat() / totalDurationMs) * 95).toInt().coerceIn(5, 95)
                        currentStatus.value = ConvertState.Converting(targetExt, percentage)
                        onProgress(strings.engineProcessedPercent(percentage), percentage)
                    } else {
                        val seconds = (stats.time / 1000).toLong()
                        currentStatus.value = ConvertState.Converting(targetExt, 50)
                        onProgress(strings.engineProcessedSeconds(seconds), 50)
                    }
                }
            }
        )

        val returnCode = ffmpegSession.await()
        return returnCode to (session.allLogsAsString ?: "")
    }

    /**
     * BUG-03: inspects the probed streams and asks ConversionCapabilityManager whether
     * `-c copy` into [targetExt] is safe. Missing probe data => not safe (re-encode).
     */
    private fun isStreamCopyCodecSafe(mediaInfo: com.arthenica.ffmpegkit.MediaInformation?, targetExt: String): Boolean {
        val streams = mediaInfo?.streams ?: return false
        if (streams.isEmpty()) return false

        val videoCodecs = streams
            .filter { it.type.equals("video", ignoreCase = true) && !isAttachedPicture(it) }
            .map { it.codec ?: "" }
        val audioCodecs = streams
            .filter { it.type.equals("audio", ignoreCase = true) }
            .map { it.codec ?: "" }

        val compatible = ConversionCapabilityManager.isStreamCopyCodecCompatible(targetExt, videoCodecs, audioCodecs)
        Log.i(TAG, "Stream copy guard -> $targetExt video=$videoCodecs audio=$audioCodecs compatible=$compatible")
        return compatible
    }

    /** Cover art (MP3/M4A/MKV attachments) shows up as a video stream with disposition.attached_pic=1. */
    private fun isAttachedPicture(stream: com.arthenica.ffmpegkit.StreamInformation): Boolean {
        return try {
            stream.allProperties?.optJSONObject("disposition")?.optInt("attached_pic", 0) == 1
        } catch (_: Exception) {
            false
        }
    }

    private fun getVideoRotation(mediaInfo: com.arthenica.ffmpegkit.MediaInformation?): Int {
        if (mediaInfo == null) return 0
        val videoStream = mediaInfo.streams?.firstOrNull { it.type.equals("video", ignoreCase = true) } ?: return 0

        // 1. Check stream tags ("rotate")
        val tags = videoStream.tags
        if (tags != null) {
            val tagRotate = tags.optString("rotate", "").toIntOrNull()
                ?: if (tags.has("rotate")) tags.optInt("rotate", 0) else null
            if (tagRotate != null && tagRotate != 0) {
                return ((tagRotate % 360) + 360) % 360
            }
        }

        // 2. Check side_data_list in stream properties
        try {
            val allProps = videoStream.allProperties
            val sideDataList = allProps?.optJSONArray("side_data_list")
            if (sideDataList != null) {
                for (i in 0 until sideDataList.length()) {
                    val sideData = sideDataList.optJSONObject(i)
                    if (sideData != null && sideData.has("rotation")) {
                        val rot = sideData.optInt("rotation", 0)
                        if (rot != 0) {
                            return ((rot % 360) + 360) % 360
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gagal membaca rotasi video dari side_data_list", e)
        }

        return 0
    }

    internal fun buildFFmpegQualityArgs(
        inputExt: String,
        targetExt: String,
        preset: Int,
        videoBitrateBps: Long,
        videoRotation: Int = 0,
        videoResolution: Int = 0,
        videoFps: Int = 0,
        videoEncoder: String = DEFAULT_ENCODER,
        copyAudio: Boolean = false // shouldCopyAudio: keep the source track instead of [encoder]
    ): String {
        fun audioArgs(encoder: String): String = when {
            copyAudio -> "-c:a copy"
            encoder == "pcm_s16le" || encoder == "flac" -> "-c:a $encoder" // lossless: no bitrate
            // libvorbis rejects bitrates above its per-channel limit (mono 256k, 112k at 8 kHz). Quality
            // q8/q5/q3 is ~256/160/112 kbps stereo and valid for any channel count or sample rate.
            encoder == "libvorbis" -> "-c:a libvorbis -q:a ${when (preset) { 1 -> 5; 2 -> 3; else -> 8 }}"
            else -> "-c:a $encoder -b:a ${audioKbpsFor(targetExt, preset)}k"
        }

        // Stream Copy (Lossless Remuxing)
        if (preset == 3) {
            return when (targetExt) {
                "mp4", "mov" -> "-c copy -sn -dn -movflags +faststart"
                "mkv", "webm" -> "-c copy -sn -dn"
                "m4a" -> "-vn -sn -dn -c:a copy -movflags +faststart"
                "aac", "mp3", "opus", "ogg", "flac", "wav" -> "-vn -sn -dn -c:a copy"
                else -> "-c copy"
            }
        }

        // Target: Animated GIF
        if (targetExt == "gif") {
            val fps = when (preset) {
                0 -> 15
                1 -> 12
                else -> 10
            }
            val maxDim = when (preset) {
                0 -> 480
                1 -> 360
                else -> 240
            }
            val rotateArg = if (videoRotation != 0) "-metadata:s:v rotate=0 " else ""
            val filterGraph = "fps=$fps,scale='if(gt(iw,ih),min($maxDim,iw),-2)':'if(gt(iw,ih),-2,min($maxDim,ih))':flags=lanczos,split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse"
            return "-an -sn -dn $rotateArg-vf \"$filterGraph\""
        }

        val rotateArg = if (videoRotation != 0) "-metadata:s:v rotate=0 " else ""
        val videoArgs = buildVideoFilterArgs(preset, videoResolution, videoFps)

        // Target: WebM (always VP8 libvpx, see SW_WEBM)
        if (targetExt == "webm") {
            val encoder = SW_WEBM
            val filters = buildVideoFilterArgs(preset, videoResolution, videoFps, encoderPixelFormat(encoder))
            val bv = videoBitrateForPreset(preset, videoBitrateBps)
            // yuv420p (format= in the filter): VP8 only takes 8-bit 4:2:0, so 10-bit sources are converted
            return "$filters${videoCodecArgs(encoder, preset)} -b:v $bv ${audioArgs("libopus")} $rotateArg"
        }

        // Target: Standard Video Containers (MP4, MKV, MOV, AVI)
        if (targetExt in listOf("mp4", "mkv", "mov", "avi")) {
            val fastStartArg = when (targetExt) {
                "mp4", "mov" -> "-movflags +faststart "
                // Matroska holds a whole cluster (up to 5 s / 5 MB) in memory before writing it, so the
                // live size check could see ~0 bytes and wrongly abort a healthy hardware encode.
                "mkv" -> "-cluster_time_limit 1000 "
                else -> ""
            }
            val bv = videoBitrateForPreset(preset, videoBitrateBps)
            val ba = "${audioKbpsFor(targetExt, preset)}k"
            // AVI keeps FFmpeg's default MPEG-4 Part 2 + MP3 encoders, which are already fast
            if (targetExt == "avi") {
                return "$fastStartArg$videoArgs-b:v $bv -b:a $ba $rotateArg"
            }
            // ffmpeg-kit-full is LGPL: no libx264 (asking for it failed every encode in v1.0.2).
            // Here: h264_mediacodec or libopenh264; native x264 runs outside this command.
            val encoder = if (videoEncoder == HW_H264) HW_H264 else SW_H264
            val filters = buildVideoFilterArgs(preset, videoResolution, videoFps, encoderPixelFormat(encoder))
            return "${videoCodecArgs(encoder, preset)} ${audioArgs("aac")} $fastStartArg$filters-b:v $bv $rotateArg"
        }

        // Target: Audio Formats (bitrates in audioKbpsFor)
        val audioCommon = "-vn -sn -dn"
        val audioEncoder = when (targetExt) {
            "wav" -> "pcm_s16le"
            "flac" -> "flac"
            "mp3" -> "libmp3lame"
            "aac", "m4a" -> "aac"
            "opus" -> "libopus"
            "ogg" -> "libvorbis"
            else -> return audioCommon
        }
        val faststart = if (targetExt == "m4a") " -movflags +faststart" else ""
        return "$audioCommon ${audioArgs(audioEncoder)}$faststart"
    }

    // --- 2. PDF TO IMAGES ---
    private suspend fun convertPdfToImages(
        context: Context,
        inputUri: Uri,
        targetExtension: String,
        originalFileName: String,
        qualityPreset: Int,
        onProgress: (String, Int) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val tempPdf = OutputManager.createTempFile(context, "in_pdf", "pdf")
        val createdTempFiles = mutableListOf<File>()
        var openPfd: ParcelFileDescriptor? = null
        var openRenderer: PdfRenderer? = null

        try {
            updateProgress(targetExtension, strings.engineReadingPdf, 10, onProgress)

            context.contentResolver.openInputStream(inputUri)?.use { input ->
                FileOutputStream(tempPdf).use { output -> input.copyTo(output) }
            } ?: throw IOException(strings.engineErrPdfRead)

            val pfd = ParcelFileDescriptor.open(tempPdf, ParcelFileDescriptor.MODE_READ_ONLY)
            openPfd = pfd
            val renderer = PdfRenderer(pfd)
            openRenderer = renderer
            val pageCount = renderer.pageCount

            if (pageCount == 0) {
                throw IllegalStateException(strings.engineErrPdfNoPages)
            }

            val scale = when (qualityPreset) {
                0, 3 -> 2.0f // High / Lossless (144+ DPI)
                1    -> 1.5f // Medium
                2    -> 1.0f // Low (72 DPI)
                else -> 1.5f
            }

            val format = if (targetExtension == "png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val qualityVal = when (qualityPreset) {
                0, 3 -> 100
                1    -> 85
                2    -> 65
                else -> 85
            }

            val baseName = originalFileName.substringBeforeLast('.', "doc")
            var lastSavedPath: String? = null

            for (i in 0 until pageCount) {
                currentCoroutineContext().ensureActive()

                val percent = (((i + 1).toFloat() / pageCount) * 85).toInt() + 10
                updateProgress(targetExtension, strings.engineRenderingPage(i + 1, pageCount), percent, onProgress)

                val pageSuffix = if (pageCount > 1) "_hal_${i + 1}" else ""
                val pageFileName = "$baseName$pageSuffix.$targetExtension"
                val tempPageFile = OutputManager.createTempFile(context, "pdf_page_$i", targetExtension)
                createdTempFiles.add(tempPageFile)

                // One page in memory at a time; page and bitmap are always released
                var bitmap: Bitmap? = null
                try {
                    renderer.openPage(i).use { page ->
                        // HFX-4A: clamp the longest edge so huge pages (A0 posters) don't OOM low-RAM phones
                        var pageScale = scale
                        val longestEdge = maxOf(page.width, page.height) * pageScale
                        if (longestEdge > MAX_PDF_RENDER_EDGE_PX) {
                            pageScale *= MAX_PDF_RENDER_EDGE_PX / longestEdge
                        }
                        val width = (page.width * pageScale).toInt().coerceAtLeast(1)
                        val height = (page.height * pageScale).toInt().coerceAtLeast(1)

                        val pageBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bitmap = pageBitmap
                        Canvas(pageBitmap).drawColor(Color.WHITE) // PDF pages need opaque white background
                        page.render(pageBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    }

                    FileOutputStream(tempPageFile).use { fos ->
                        bitmap!!.compress(format, qualityVal, fos)
                    }
                } finally {
                    bitmap?.recycle()
                }

                val savedPath = OutputManager.finalizeOutput(context, tempPageFile, pageFileName, targetExtension, sourceName = originalFileName)
                if (savedPath != null) lastSavedPath = savedPath
            }

            closePdfRenderer(openRenderer, openPfd)
            openRenderer = null
            openPfd = null
            OutputManager.cleanTempFiles(tempPdf, *createdTempFiles.toTypedArray())

            withContext(Dispatchers.Main) {
                if (lastSavedPath != null) {
                    currentStatus.value = ConvertState.Success
                    val msg = if (pageCount > 1) strings.enginePagesExtractedSuccess(pageCount) else lastSavedPath
                    onSuccess(msg)
                } else {
                    currentStatus.value = ConvertState.Error(strings.engineErrSavePdfImage, inputUri, targetExtension)
                    onError(strings.engineErrSavePdfImage)
                }
            }
        } catch (e: Exception) {
            // Release native renderer + fd even on cancellation / OOM-adjacent failures
            closePdfRenderer(openRenderer, openPfd)
            OutputManager.cleanTempFiles(tempPdf, *createdTempFiles.toTypedArray())
            throw e
        }
    }

    private fun closePdfRenderer(renderer: PdfRenderer?, pfd: ParcelFileDescriptor?) {
        try { renderer?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
    }

    // --- 3. PDF COMPRESSOR ---
    private suspend fun compressPdf(
        context: Context,
        inputUri: Uri,
        originalFileName: String,
        qualityPreset: Int,
        onProgress: (String, Int) -> Unit,
        onResultDetail: (String) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val tempInput = OutputManager.createTempFile(context, "comp_in", "pdf")
        val tempOutput = OutputManager.createTempFile(context, "comp_out", "pdf")
        var openPfd: ParcelFileDescriptor? = null
        var openRenderer: PdfRenderer? = null

        try {
            updateProgress("pdf", strings.engineAnalyzingPdf, 10, onProgress)

            context.contentResolver.openInputStream(inputUri)?.use { input ->
                FileOutputStream(tempInput).use { output -> input.copyTo(output) }
            } ?: throw IOException(strings.engineErrPdfRead)

            val pfd = ParcelFileDescriptor.open(tempInput, ParcelFileDescriptor.MODE_READ_ONLY)
            openPfd = pfd
            val renderer = PdfRenderer(pfd)
            openRenderer = renderer
            val pageCount = renderer.pageCount

            if (pageCount == 0) {
                throw IllegalStateException(strings.engineErrPdfEmpty)
            }

            // Longest rendered edge + JPEG quality. ~2200px on A4 is ~190 DPI: text stays sharp.
            val (maxEdgePx, jpegQuality) = when (qualityPreset) {
                1 -> 1800 to 65 // Medium
                2 -> 1400 to 50 // Low
                else -> 2200 to 80 // High (Instant does not apply to PDF)
            }

            FileOutputStream(tempOutput).use { fos ->
                JpegPdfWriter(fos.buffered()).use { writer ->
                    for (i in 0 until pageCount) {
                        currentCoroutineContext().ensureActive()

                        renderer.openPage(i).use { page ->
                            val scale = maxEdgePx.toFloat() / maxOf(page.width, page.height)
                            val width = (page.width * scale).toInt().coerceAtLeast(1)
                            val height = (page.height * scale).toInt().coerceAtLeast(1)
                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            val jpeg = try {
                                Canvas(bitmap).drawColor(Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) }.toByteArray()
                            } finally {
                                bitmap.recycle()
                            }
                            // Page keeps its original size in points; only the image inside is resampled
                            writer.addPage(jpeg, width, height, page.width.toFloat(), page.height.toFloat())
                        }

                        val percent = (((i + 1).toFloat() / pageCount) * 80).toInt() + 10
                        updateProgress("pdf", strings.engineCompressingPage(i + 1, pageCount), percent, onProgress)
                    }
                }
            }

            closePdfRenderer(openRenderer, openPfd)
            openRenderer = null
            openPfd = null

            // HFX-5: measure before finalizeOutput moves/deletes the temp files
            val beforeBytes = tempInput.length()
            val afterBytes = tempOutput.length()

            // Text-only or already-optimized PDFs grow when rasterized: keep the original, save nothing
            if (afterBytes >= beforeBytes) {
                OutputManager.cleanTempFiles(tempInput, tempOutput)
                val msg = strings.pdfAlreadyOptimal(formatFileSize(beforeBytes))
                withContext(Dispatchers.Main) {
                    currentStatus.value = ConvertState.Error(msg, inputUri, "pdf")
                    onError(msg)
                }
                return
            }

            val finalPath = OutputManager.finalizeOutput(context, tempOutput, originalFileName, "pdf")
            OutputManager.cleanTempFiles(tempInput, tempOutput)

            withContext(Dispatchers.Main) {
                if (finalPath != null) {
                    currentStatus.value = ConvertState.Success
                    onResultDetail(strings.pdfCompressionResult(formatSizeChange(beforeBytes, afterBytes)))
                    onSuccess(finalPath)
                } else {
                    currentStatus.value = ConvertState.Error(strings.engineErrSavePdfCompress, inputUri, "pdf")
                    onError(strings.engineErrSavePdfCompress)
                }
            }
        } catch (e: Exception) {
            // Release native renderer and fd on cancel/error
            closePdfRenderer(openRenderer, openPfd)
            OutputManager.cleanTempFiles(tempInput, tempOutput)
            throw e
        }
    }

    // --- 4. IMAGE(S) TO PDF ---
    suspend fun mergeImagesToPdf(
        context: Context,
        inputUris: List<Uri>,
        originalFileName: String,
        qualityPreset: Int = 0,
        outputBaseName: String? = null, // PBI 6.1: name the user typed, without extension
        onResultDetail: (String) -> Unit = {},
        maxPartBytes: Long = MAX_PDF_PART_BYTES,
        onProgress: (String, Int) -> Unit
    ): String = writeImagesToPdf(
        context, inputUris,
        OutputManager.outputNameFor(originalFileName, outputBaseName),
        qualityPreset, onResultDetail, maxPartBytes, onProgress
    )

    /** Under the 10 GB a PDF can index (JpegPdfWriter.close), with room for one more huge photo. */
    private const val MAX_PDF_PART_BYTES = 9_500_000_000L

    /**
     * [outputName] is the input name or the one the user typed (OutputManager.outputNameFor).
     * A result over [maxPartBytes] continues in a new PDF ("name_part1", "name_part2"); returns the first one.
     */
    private suspend fun writeImagesToPdf(
        context: Context,
        inputUris: List<Uri>,
        outputName: String,
        qualityPreset: Int = 0,
        onResultDetail: (String) -> Unit = {},
        maxPartBytes: Long = MAX_PDF_PART_BYTES,
        onProgress: (String, Int) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val strings = AppStrings.get()
        val tempOutput = OutputManager.createTempFile(context, "img_merge_pdf", "pdf")
        val saved = ArrayList<String>() // the PDF, or its parts
        activeJob = coroutineContext[Job] // so cancelCurrentConversion() can stop a merge too
        // JPEG pages via JpegPdfWriter, not PdfDocument: Skia stores bitmaps as raw Flate pixels, which
        // made 30 photos (2.9 MB) a 13.5 MB PDF on a Redmi 15. Page size stays 1 px = 1 pt as before.
        val jpegQuality = when (qualityPreset) {
            1 -> 85 // Medium
            2 -> 75 // Low
            else -> 92 // High
        }

        try {
            val total = inputUris.size
            var done = 0
            var percent = 5
            while (done < total) {
                FileOutputStream(tempOutput).buffered().use { out ->
                    JpegPdfWriter(out).use { writer ->
                        while (done < total && (writer.pageCount == 0 || writer.bytesWritten < maxPartBytes)) {
                            currentCoroutineContext().ensureActive()
                            percent = ((done.toFloat() / total) * 85).toInt() + 5
                            val uri = inputUris[done++]
                            updateProgress("pdf", strings.engineBuildingPdfPage(done, total), percent, onProgress)

                            // High keeps the original JPEG bytes (no decode: flat RAM, no quality loss, 5,000 photos fit);
                            // Medium/Low and non-JPEG inputs still decode and re-encode.
                            val info = if (qualityPreset == 0) {
                                (context.contentResolver.openInputStream(uri) ?: throw IOException(strings.engineErrReadInput))
                                    .use { readJpegInfo(it) }
                            } else null
                            if (info != null) {
                                val orientation = runCatching {
                                    context.contentResolver.openInputStream(uri)?.use {
                                        ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                                    }
                                }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
                                (context.contentResolver.openInputStream(uri) ?: throw IOException(strings.engineErrReadInput))
                                    .use { writer.addJpegPage(it, info, orientation) }
                                continue
                            }

                            val bitmap = opaqueOnWhite(decodeBitmap(context, uri))
                            val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) }.toByteArray()
                            writer.addPage(jpeg, bitmap.width, bitmap.height, bitmap.width.toFloat(), bitmap.height.toFloat())
                            bitmap.recycle()
                        }
                    }
                }
                // Each part is saved (and its temp file freed) before the next one starts
                updateProgress("pdf", strings.engineSavingPdfDoc, if (done < total) percent else 95, onProgress)
                val name = if (saved.isEmpty() && done == total) outputName else OutputManager.partName(outputName, saved.size + 1)
                saved += OutputManager.finalizeOutput(context, tempOutput, name, "pdf", sourceName = outputName)
                    ?: throw IOException(strings.engineErrSaveMergedPdf)
            }

            if (saved.size > 1) onResultDetail(strings.pdfSplitResult(saved.size))
            withContext(Dispatchers.Main) {
                currentStatus.value = ConvertState.Success
            }
            saved.first()
        } catch (e: Exception) {
            OutputManager.cleanTempFiles(tempOutput)
            // Cancelled or failed: no half album left behind
            saved.forEach { path -> resolveOutputFile(context, path)?.let { OutputManager.deleteOutputFile(context, it) } }
            withContext(Dispatchers.Main) {
                val errMsg = strings.engineErrMergePdf(e.message ?: "")
                currentStatus.value = ConvertState.Error(errMsg, inputUris.firstOrNull(), "pdf")
            }
            throw e
        }
    }

    // --- 5. NATIVE IMAGE CONVERTER ---
    private suspend fun convertImageNatively(
        context: Context,
        inputUri: Uri,
        extension: String,
        originalFileName: String,
        qualityPreset: Int,
        onProgress: (String, Int) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val targetExt = extension.trim().removePrefix(".").lowercase()
        val tempOutput = OutputManager.createTempFile(context, "img_out", targetExt)

        try {
            updateProgress(targetExt, strings.engineProcessingImage, 40, onProgress)

            val bitmap = decodeBitmap(context, inputUri)

            updateProgress(targetExt, strings.engineCompressingImage, 70, onProgress)

            // JPG and 24-bit BMP have no alpha: composite on white, or transparent pixels turn black
            val finalBitmap = if (targetExt in listOf("jpg", "jpeg", "bmp")) opaqueOnWhite(bitmap) else bitmap

            if (targetExt == "bmp") {
                BmpWriter.writeBitmapAsBmp(finalBitmap, tempOutput)
            } else {
                val qualitySetting = when (qualityPreset) {
                    0, 3 -> 100 // High / Lossless
                    1    -> 85  // Medium
                    2    -> 65  // Low
                    else -> 90
                }
                FileOutputStream(tempOutput).use { fos ->
                    finalBitmap.compress(compressFormatFor(targetExt, qualitySetting), qualitySetting, fos)
                }
            }
            finalBitmap.recycle()

            val finalPath = OutputManager.finalizeOutput(context, tempOutput, originalFileName, targetExt)
            OutputManager.cleanTempFiles(tempOutput)

            withContext(Dispatchers.Main) {
                if (finalPath != null) {
                    currentStatus.value = ConvertState.Success
                    onSuccess(finalPath)
                } else {
                    currentStatus.value = ConvertState.Error(strings.engineErrSaveImage, inputUri, targetExt)
                    onError(strings.engineErrSaveImage)
                }
            }
        } catch (e: Exception) {
            OutputManager.cleanTempFiles(tempOutput)
            throw e
        }
    }

    // --- 6. SVG CONVERTER ---
    private suspend fun convertSvgToImage(
        context: Context,
        inputUri: Uri,
        targetExtension: String,
        originalFileName: String,
        qualityPreset: Int,
        onProgress: (String, Int) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        var tempSvgOut: File? = null
        try {
            tempSvgOut = SvgConverter.convertSvg(
                context = context,
                inputUri = inputUri,
                targetExtension = targetExtension,
                qualityPreset = qualityPreset,
                onProgress = { step, percent ->
                    updateProgress(targetExtension, step, percent, onProgress)
                }
            )

            val finalPath = OutputManager.finalizeOutput(context, tempSvgOut, originalFileName, targetExtension)
            OutputManager.cleanTempFiles(tempSvgOut)

            withContext(Dispatchers.Main) {
                if (finalPath != null) {
                    currentStatus.value = ConvertState.Success
                    onSuccess(finalPath)
                } else {
                    val errMsg = AppStrings.get().engineErrSaveSvg
                    currentStatus.value = ConvertState.Error(errMsg, inputUri, targetExtension)
                    onError(errMsg)
                }
            }
        } catch (e: Exception) {
            OutputManager.cleanTempFiles(tempSvgOut)
            throw e
        }
    }

    // --- DDS TEXTURE TO PNG (PBI 6.3) ---
    /** Android has no DDS decoder; FFmpeg's decodes the full-size texture (top mip level) into one PNG. */
    private suspend fun convertDdsToPng(
        context: Context,
        inputUri: Uri,
        originalFileName: String,
        onProgress: (String, Int) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val tempInput = OutputManager.createTempFile(context, "in_dds", "dds")
        val tempOutput = OutputManager.createTempFile(context, "out_dds", "png")
        try {
            updateProgress("png", strings.engineReadingTexture, 10, onProgress)
            // A cache copy named .dds, so FFmpeg picks its DDS reader whatever name the provider gives
            context.contentResolver.openInputStream(inputUri)?.use { input ->
                FileOutputStream(tempInput).use { output -> input.copyTo(output) }
            } ?: throw IOException(strings.engineErrReadInput)
            if (tempInput.length() <= 0) throw IOException(strings.engineErrInputEmpty)

            updateProgress("png", strings.engineReadingTexture, 40, onProgress)
            val (returnCode, logs) = runFFmpeg(
                "-y -i \"${tempInput.absolutePath}\" -frames:v 1 \"${tempOutput.absolutePath}\"",
                "png", 0L, onProgress
            )
            val failure = when {
                ReturnCode.isCancel(returnCode) -> strings.engineCancelled
                !ReturnCode.isSuccess(returnCode) -> {
                    // e.g. BC6H/BC7 or cube maps, which FFmpeg's DDS decoder doesn't read
                    Log.w(TAG, "DDS decode failed (${returnCode?.value}): ${logs.takeLast(300).trim()}")
                    strings.engineErrDdsUnsupported
                }
                else -> (ConversionValidator.validateFile(tempOutput, "png") as? ConversionValidator.ValidationResult.Invalid)
                    ?.let { strings.engineErrInvalidOutput(it.reason) }
            }
            val finalPath = if (failure == null) OutputManager.finalizeOutput(context, tempOutput, originalFileName, "png") else null
            OutputManager.cleanTempFiles(tempInput, tempOutput)

            withContext(Dispatchers.Main) {
                when {
                    finalPath != null -> {
                        currentStatus.value = ConvertState.Success
                        onProgress(strings.engineFinished100, 100)
                        onSuccess(finalPath)
                    }
                    ReturnCode.isCancel(returnCode) -> {
                        currentStatus.value = ConvertState.Idle
                        onError(strings.engineCancelled)
                    }
                    else -> {
                        val errMsg = failure ?: strings.engineErrSaveOutput
                        currentStatus.value = ConvertState.Error(errMsg, inputUri, "png")
                        onError(errMsg)
                    }
                }
            }
        } catch (e: Exception) {
            OutputManager.cleanTempFiles(tempInput, tempOutput)
            throw e
        }
    }

    // --- 7. EPUB TO TXT ---
    // --- TXT TO EPUB (PBI 5.4) ---
    private suspend fun convertTxtToEpub(
        context: Context,
        inputUri: Uri,
        originalFileName: String,
        onProgress: (String, Int) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val tempEpub = OutputManager.createTempFile(context, "out_epub", "epub")
        val job = currentCoroutineContext()[Job]

        try {
            updateProgress("epub", strings.engineReadingTxt, 10, onProgress)

            // shortcut: whole TXT is held in memory; fine for books (a few MB), stream it if 100MB+ logs matter
            val bytes = context.contentResolver.openInputStream(inputUri)?.use { it.readBytes() }
                ?: throw IOException(strings.engineErrReadInput)
            val text = EpubBuilder.decodeText(bytes)
            if (text.isBlank()) throw IOException(strings.engineErrInputEmpty)

            job?.ensureActive()
            updateProgress("epub", strings.engineBuildingEpub, 30, onProgress)
            val chapters = EpubBuilder.splitChapters(text) { strings.epubChunkTitle(it) }
            if (chapters.isEmpty()) throw IOException(strings.engineErrInputEmpty)

            val title = originalFileName.substringBeforeLast('.', originalFileName)
            EpubBuilder.build(
                chapters = chapters,
                title = title,
                language = AppStrings.currentLanguage, // best guess for dc:language; text language is unknown
                output = tempEpub,
                onProgress = { done, total ->
                    val percent = 30 + (done * 65 / total)
                    updateProgress("epub", strings.engineWritingChapter(done, total), percent, onProgress)
                },
                checkCancelled = { job?.ensureActive() }
            )

            val finalPath = OutputManager.finalizeOutput(context, tempEpub, originalFileName, "epub")
            OutputManager.cleanTempFiles(tempEpub)

            withContext(Dispatchers.Main) {
                if (finalPath != null) {
                    currentStatus.value = ConvertState.Success
                    onProgress(strings.engineFinished100, 100)
                    onSuccess(finalPath)
                } else {
                    currentStatus.value = ConvertState.Error(strings.engineErrSaveOutput, inputUri, "epub")
                    onError(strings.engineErrSaveOutput)
                }
            }
        } catch (e: Exception) {
            OutputManager.cleanTempFiles(tempEpub)
            throw e
        }
    }

    // --- DOCX / Markdown (PBI 6.4) and PDF (PBI 6.6) -> EPUB or TXT ---
    private suspend fun convertDocument(
        context: Context,
        inputUri: Uri,
        inputExt: String,
        targetExt: String,
        originalFileName: String,
        onProgress: (String, Int) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val job = currentCoroutineContext()[Job]
        // DOCX is a ZIP and PDFium opens a path: both need a real file to seek in
        val tempInput = if (inputExt == "docx" || inputExt == "pdf") OutputManager.createTempFile(context, "in_$inputExt", inputExt) else null
        val tempOutput = OutputManager.createTempFile(context, "out_doc", targetExt)

        try {
            updateProgress(targetExt, strings.engineReadingDocument, 10, onProgress)
            val reader: java.io.Closeable? = tempInput?.let { file ->
                context.contentResolver.openInputStream(inputUri)?.use { input ->
                    FileOutputStream(file).use { output -> input.copyTo(output) }
                } ?: throw IOException(strings.engineErrReadInput)
                if (inputExt == "pdf") PdfReader(file) else DocxReader(file)
            }
            // Readers stay open until the EPUB is written so pictures stream straight from the source
            reader.use {
                val book = when (reader) {
                    is PdfReader -> reader.read(withPictures = targetExt == "epub") { job?.ensureActive() }
                    is DocxReader -> reader.read { job?.ensureActive() }
                    else -> {
                        // shortcut: whole Markdown file in memory, like TXT -> EPUB; fine for notes and books
                        val bytes = context.contentResolver.openInputStream(inputUri)?.use { it.readBytes() }
                            ?: throw IOException(strings.engineErrReadInput)
                        MarkdownReader.read(EpubBuilder.decodeText(bytes))
                    }
                }
                if (book.blocks.isEmpty()) throw IOException(strings.engineErrInputEmpty)
                job?.ensureActive()

                if (targetExt == "txt") {
                    updateProgress("txt", strings.engineSavingEpubTxt, 80, onProgress)
                    val text = DocRenderer.plainText(book, strings.epubNotesTitle)
                    // A document of pictures only has no text: say so rather than save an empty file
                    if (text.isBlank()) throw IOException(strings.engineErrInputEmpty)
                    tempOutput.writeText(text, Charsets.UTF_8)
                } else {
                    updateProgress("epub", strings.engineBuildingEpub, 30, onProgress)
                    val chapters = DocRenderer.epubChapters(book, { strings.epubChunkTitle(it) }, strings.epubNotesTitle)
                    EpubBuilder.build(
                        chapters = chapters,
                        title = originalFileName.substringBeforeLast('.', originalFileName),
                        language = AppStrings.currentLanguage, // best guess for dc:language, as for TXT
                        output = tempOutput,
                        onProgress = { done, total ->
                            updateProgress("epub", strings.engineWritingChapter(done, total), 30 + (done * 65 / total), onProgress)
                        },
                        checkCancelled = { job?.ensureActive() },
                        resources = book.resources,
                        stylesheet = DocRenderer.STYLESHEET
                    )
                }
            }

            val finalPath = OutputManager.finalizeOutput(context, tempOutput, originalFileName, targetExt)
            withContext(Dispatchers.Main) {
                if (finalPath != null) {
                    currentStatus.value = ConvertState.Success
                    onProgress(strings.engineFinished100, 100)
                    onSuccess(finalPath)
                } else {
                    currentStatus.value = ConvertState.Error(strings.engineErrSaveOutput, inputUri, targetExt)
                    onError(strings.engineErrSaveOutput)
                }
            }
        } finally {
            OutputManager.cleanTempFiles(tempInput, tempOutput)
        }
    }

    private suspend fun convertEpubToTxt(
        context: Context,
        inputUri: Uri,
        originalFileName: String,
        onProgress: (String, Int) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val strings = AppStrings.get()
        val tempEpub = OutputManager.createTempFile(context, "in_epub", "epub")
        val tempTxt = OutputManager.createTempFile(context, "out_txt", "txt")

        try {
            updateProgress("txt", strings.engineReadingEpub, 10, onProgress)

            context.contentResolver.openInputStream(inputUri)?.use { input ->
                FileOutputStream(tempEpub).use { output -> input.copyTo(output) }
            } ?: throw IOException(strings.engineErrReadEpub)

            val extractedText = EpubParser.parseEpubToText(tempEpub) { step, percent ->
                updateProgress("txt", step, percent, onProgress)
            }

            updateProgress("txt", strings.engineSavingEpubTxt, 95, onProgress)
            tempTxt.writeText(extractedText, Charsets.UTF_8)

            val finalPath = OutputManager.finalizeOutput(context, tempTxt, originalFileName, "txt")
            OutputManager.cleanTempFiles(tempEpub, tempTxt)

            withContext(Dispatchers.Main) {
                if (finalPath != null) {
                    currentStatus.value = ConvertState.Success
                    onSuccess(finalPath)
                } else {
                    currentStatus.value = ConvertState.Error(strings.engineErrSaveTxt, inputUri, "txt")
                    onError(strings.engineErrSaveTxt)
                }
            }
        } catch (e: Exception) {
            OutputManager.cleanTempFiles(tempEpub, tempTxt)
            throw e
        }
    }

    /** Longest decoded image edge; a 200 MP photo would otherwise need ~800 MB and crash. */
    private const val MAX_IMAGE_EDGE_PX = 8192

    /** Decodes an image URI as a software bitmap, downscaled so its longest edge fits MAX_IMAGE_EDGE_PX. */
    /** [bitmap] itself when it has no alpha, else a copy on white (the original is recycled). */
    private fun opaqueOnWhite(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val opaque = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(opaque).apply {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, 0f, 0f, null)
        }
        bitmap.recycle()
        return opaque
    }

    internal fun decodeBitmap(context: Context, uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = android.graphics.ImageDecoder.createSource(context.contentResolver, uri)
            return android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > MAX_IMAGE_EDGE_PX) {
                    val f = MAX_IMAGE_EDGE_PX.toDouble() / longest
                    decoder.setTargetSize(
                        (info.size.width * f).toInt().coerceAtLeast(1),
                        (info.size.height * f).toInt().coerceAtLeast(1)
                    )
                }
            }
        }
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_EDGE_PX) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IOException(AppStrings.get().engineErrReadInput)
    }

    /** WEBP_LOSSLESS ignores quality, so Medium/Low must use lossy WebP to actually shrink. */
    internal fun compressFormatFor(targetExt: String, quality: Int): Bitmap.CompressFormat = when (targetExt) {
        "png" -> Bitmap.CompressFormat.PNG
        "webp" -> when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            quality >= 100 -> Bitmap.CompressFormat.WEBP_LOSSLESS
            else -> Bitmap.CompressFormat.WEBP_LOSSY
        }
        else -> Bitmap.CompressFormat.JPEG
    }

    private fun updateProgress(
        format: String,
        message: String,
        percent: Int,
        onProgress: (String, Int) -> Unit
    ) {
        currentStatus.value = ConvertState.Converting(format, percent)
        onProgress(message, percent)
    }

    fun cancelCurrentConversion() {
        MorphNative.cancel()
        activeJob?.cancel()
        activeJob = null
        FFmpegKit.cancel()
        currentStatus.value = ConvertState.Idle
    }
}
