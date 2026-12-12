package com.morph.app

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.MediaInformation
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StreamInformation
import com.morph.app.core.BmpWriter
import com.morph.app.core.ConversionCapabilityManager
import com.morph.app.core.EpubBuilder
import com.morph.app.core.EpubParser
import com.morph.app.core.JpegPdfWriter
import com.morph.app.core.readJpegInfo
import com.morph.app.core.MorphOutputFile
import com.morph.app.core.OutputManager
import com.morph.app.core.Pdfium
import com.morph.app.core.TrimRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.random.Random

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * Debug-only stress run. Generates varied media on the phone (FFmpegKit lavfi, Bitmap, PdfDocument,
 * EpubBuilder), runs every conversion the UI offers through MorphEngine.executeConversion, checks
 * each output and deletes it again. Results: logcat tag "MorphStress" and
 * Android/data/com.morph.app/files/stress_report.txt.
 *
 *   adb shell am start -n com.morph.app/.StressRunActivity [--es only video|audio|image|doc|office|pdf|special|trim|merge]
 */
class StressRunActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val text = TextView(this).apply { textSize = 11f; setPadding(24, 48, 24, 48) }
        setContentView(ScrollView(this).apply { addView(text) })
        val only = intent.getStringExtra("only")
        scope.launch {
            withContext(Dispatchers.IO) {
                StressRun(applicationContext, only) { line -> runOnUiThread { text.append(line + "\n") } }.run()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

private class StressRun(private val ctx: Context, private val only: String?, private val show: (String) -> Unit) {
    private val root = File(ctx.getExternalFilesDir(null), "stress_in").apply { deleteRecursively(); mkdirs() }
    private val report = File(ctx.getExternalFilesDir(null), "stress_report.txt").apply { delete() }
    private val probeCache = mutableMapOf<String, MediaInformation?>()
    private val problems = mutableListOf<String>()
    private var passed = 0

    private class Case(
        val input: File, val target: String, val preset: Int = 0, val res: Int = 0, val fps: Int = 0,
        val expectFail: Boolean = false, val check: ((File) -> String?)? = null, val trim: TrimRange? = null
    )

    private fun log(line: String) {
        Log.i("MorphStress", line)
        report.appendText(line + "\n")
        show(line)
    }

    private fun wants(group: String) = only == null || only == group

    suspend fun run() {
        val fdsBefore = openFds()
        val threadsBefore = Thread.getAllStackTraces().size
        val heapBefore = Debug.getNativeHeapAllocatedSize()
        val start = SystemClock.elapsedRealtime()
        log("=== Morph stress run on ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}), x264-native=${MorphNative.isAvailable}")

        if (wants("video")) videoCases()
        if (wants("audio")) audioCases()
        if (wants("image")) imageCases()
        if (wants("doc")) documentCases()
        if (wants("office")) officeCases()
        if (wants("pdf")) pdfCases()
        if (wants("special")) specialCases()
        if (wants("trim")) trimCases()
        if (wants("merge")) mergeCases()
        if (only == "merge5k") merge5kCases()
        if (only == "diag") diagCases()
        if (only == "vp9hw") vp9HardwareCases()
        if (only == "fps") fpsCases()

        val minutes = (SystemClock.elapsedRealtime() - start) / 60000.0
        log("=== Leaks: fds ${fdsBefore} -> ${openFds()}, threads $threadsBefore -> ${Thread.getAllStackTraces().size}, " +
            "native heap ${heapBefore / 1_048_576} MB -> ${Debug.getNativeHeapAllocatedSize() / 1_048_576} MB")
        log("=== SUMMARY: ${passed} passed, ${problems.size} failed in ${"%.1f".format(minutes)} min")
        problems.forEach { log("FAILED: $it") }
        log("=== DONE")
        root.deleteRecursively()
    }

    // ---------------------------------------------------------------- inputs

    private fun ffmpeg(args: String): Boolean {
        val s = FFmpegKit.execute("-y -hide_banner $args")
        if (!ReturnCode.isSuccess(s.returnCode)) log("GEN-FAILED: $args :: ${s.allLogsAsString?.takeLast(300)}")
        return ReturnCode.isSuccess(s.returnCode)
    }

    private fun gen(name: String, args: String): File? {
        val f = File(root, name)
        return f.takeIf { ffmpeg("$args \"${f.absolutePath}\"") && f.length() > 0 }
    }

    private fun video(size: String, rate: Int, seconds: Int) = "-f lavfi -i testsrc2=size=$size:rate=$rate:duration=$seconds"
    private fun tone(seconds: Number, freq: Int = 440) = "-f lavfi -i sine=frequency=$freq:sample_rate=48000:duration=$seconds"

    // ---------------------------------------------------------------- cases

    private suspend fun videoCases() {
        log("--- video inputs")
        val h264 = "-c:v libopenh264 -b:v 2M"
        val av = "-map 0:v -map 1:a"
        val inputs = listOfNotNull(
            gen("v_h264_aac.mp4", "${video("1280x720", 30, 4)} ${tone(4)} $av $h264 -c:a aac -ac 2 -b:a 192k"),
            hevcSource(),
            gen("v_land.mp4", "${video("1280x720", 30, 4)} ${tone(4)} $av $h264 -c:a aac -ac 2")?.let { land ->
                File(root, "v_portrait.mp4").takeIf { ffmpeg("-display_rotation 90 -i \"${land.absolutePath}\" -c copy \"${it.absolutePath}\"") }
                    .also { land.delete() }
            },
            gen("v_odd.mkv", "${video("641x361", 25, 3)} ${tone(3)} $av -c:v ffv1 -c:a flac"),
            gen("v_anamorphic.mkv", "${video("720x480", 30, 3)} ${tone(3)} $av -vf setsar=32/27 -c:v mpeg4 -q:v 4 -c:a ac3 -b:a 192k"),
            gen("v_noaudio.mp4", "${video("854x480", 30, 3)} $h264"),
            gen("v_twoaudio.mkv", "${video("854x480", 30, 3)} ${tone(3)} ${tone(3, 880)} -map 0:v -map 1:a -map 2:a $h264 -c:a:0 aac -c:a:1 libopus -ac 2"),
            gen("v_vfr.mp4", "${video("854x480", 30, 4)} ${tone(4)} $av -vf \"select='not(eq(mod(n\\,7)\\,3))*not(eq(mod(n\\,11)\\,5))'\" -fps_mode vfr $h264 -c:a aac -ac 2"),
            gen("v_vp8_vorbis.webm", "${video("854x480", 30, 3)} ${tone(3)} $av -c:v libvpx -deadline realtime -cpu-used 8 -b:v 1M -c:a libvorbis -ac 2"),
            gen("v_mpeg4_mp3.avi", "${video("640x480", 25, 3)} ${tone(3)} $av -c:v mpeg4 -q:v 5 -c:a libmp3lame -b:a 128k"),
            gen("v_pcm.mov", "${video("640x360", 30, 3)} ${tone(3)} $av $h264 -c:a pcm_s16le -ac 2"),
            gen("v_av1_10bit.mkv", "${video("320x240", 24, 2)} ${tone(2)} $av -c:v libaom-av1 -cpu-used 8 -row-mt 1 -pix_fmt yuv420p10le -b:v 400k -c:a libopus -ac 2"),
            gen("v_flv.flv", "${video("640x360", 30, 3)} ${tone(3)} $av $h264 -c:a aac -ac 2"),
            gen("v_3gp.3gp", "${video("352x288", 15, 3)} ${tone(3)} $av -c:v libopenh264 -b:v 300k -c:a aac -ac 1 -ar 16000 -b:a 32k"),
            gen("v_ts.ts", "${video("640x360", 30, 3)} ${tone(3)} $av $h264 -c:a aac -ac 2"),
            gen("v_wmv.wmv", "${video("640x360", 25, 3)} ${tone(3)} $av -c:v wmv2 -b:v 1M -c:a wmav2 -ac 2"),
            gen("v_theora.ogv", "${video("640x360", 25, 3)} ${tone(3)} $av -c:v libtheora -q:v 6 -c:a libvorbis -ac 2"),
            gen("v_itunes.m4v", "${video("640x360", 30, 3)} ${tone(3)} $av $h264 -c:a aac -ac 2 -f mp4"),
            gen("v_tiny_1s.mp4", "${video("320x240", 30, 1)} ${tone(1)} $av -c:v libopenh264 -b:v 500k -c:a aac -ac 2"),
            gen("v_small_360.mp4", "${video("640x360", 30, 3)} ${tone(3)} $av $h264 -c:a aac -ac 2")
        )
        log("generated ${inputs.size} video inputs")
        // Every offered target on High
        for (input in inputs) for (target in ConversionCapabilityManager.getTargetFormats(input.name)) {
            val noTrack = input.name == "v_noaudio.mp4" && ConversionCapabilityManager.isAudioOnlyTarget(target)
            runCase(Case(input, target, expectFail = noTrack))
        }
        // Presets, Instant, resolution and FPS on the most common sources
        for (name in listOf("v_h264_aac.mp4", "v_hevc_1080.mp4", "v_portrait.mp4", "v_twoaudio.mkv", "v_small_360.mp4")) {
            val input = inputs.find { it.name == name } ?: continue
            for (target in listOf("mp4", "mkv", "webm")) for (preset in 1..3) runCase(Case(input, target, preset))
        }
        inputs.find { it.name == "v_hevc_1080.mp4" }?.let {
            runCase(Case(it, "mp4", 0, res = 480, fps = 24))
            runCase(Case(it, "mov", 1, res = 720, fps = 60))
            runCase(Case(it, "webm", 1, res = 720, fps = 30))
        }
    }

    private suspend fun audioCases() {
        log("--- audio inputs")
        val inputs = listOfNotNull(
            gen("a.mp3", "${tone(8)} -c:a libmp3lame -b:a 192k -ac 2"),
            gen("a.wav", "${tone(4)} -c:a pcm_s16le -ac 2"),
            gen("a.flac", "${tone(4)} -c:a flac"),
            gen("a.m4a", "${tone(8)} -c:a aac -b:a 256k -ac 2"),
            gen("a.ogg", "${tone(4)} -c:a libvorbis -ac 2"),
            gen("a.opus", "${tone(4)} -c:a libopus -b:a 96k"),
            gen("a.aac", "${tone(4)} -c:a aac -b:a 128k -f adts"),
            gen("a.amr", "${tone(4)} -c:a libopencore_amrnb -ar 8000 -ac 1 -b:a 12.2k"),
            gen("a.aiff", "${tone(3)} -c:a pcm_s16be"),
            gen("a.wma", "${tone(3)} -c:a wmav2 -b:a 128k"),
            gen("a_short.mp3", "${tone(0.3)} -c:a libmp3lame -b:a 128k")
        )
        log("generated ${inputs.size} audio inputs")
        for (input in inputs) {
            val ext = input.extension
            for (target in ConversionCapabilityManager.getTargetFormats(input.name)) {
                runCase(Case(input, target, 0))
                runCase(Case(input, target, 2))
                if (ConversionCapabilityManager.isLosslessCompatible(ext, target)) runCase(Case(input, target, 3))
            }
        }
    }

    private suspend fun imageCases() {
        log("--- image inputs")
        val photo = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            c.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 800f, 600f, Color.TRANSPARENT, Color.BLUE, Shader.TileMode.CLAMP) })
            c.drawCircle(400f, 300f, 150f, Paint().apply { color = Color.RED })
        }
        fun save(name: String, write: (File) -> Unit) = File(root, name).also(write).takeIf { it.length() > 0 }
        val inputs = listOfNotNull(
            save("i_alpha.png") { f -> f.outputStream().use { photo.compress(Bitmap.CompressFormat.PNG, 100, it) } },
            save("i.jpg") { f -> f.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) } },
            save("i.webp") { f -> f.outputStream().use { photo.compress(MorphEngine.compressFormatFor("webp", 90), 90, it) } },
            save("i.bmp") { f -> BmpWriter.writeBitmapAsBmp(photo, f) },
            save("i_tiny.png") { f -> f.outputStream().use { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) } },
            gen("i_anim.gif", "-f lavfi -i testsrc2=size=160x120:rate=5:duration=1"),
            gen("i.ico", "-f lavfi -i testsrc2=size=64x64:rate=1:duration=1 -frames:v 1 -pix_fmt rgba -c:v png -f ico"),
            gen("i_huge.jpg", "-f lavfi -i testsrc2=size=8600x4800:rate=1:duration=1 -frames:v 1 -q:v 6"),
            // PBI 6.3: textures Android can't decode; FFmpeg turns them into PNG
            dds("i_dxt1.dds", 64, 48, "DXT1", data = dxt1Blocks(64, 48)),
            dds("i_rgba.dds", 32, 32, null, data = bgraGradient(32, 32)),
            File(root, "i.svg").apply {
                writeText("""<svg xmlns="http://www.w3.org/2000/svg" width="300" height="200"><rect width="300" height="200" fill="#09f"/><circle cx="150" cy="100" r="60" fill="#f30"/><text x="20" y="190">Morph</text></svg>""")
            }
        )
        gen("i_scan.tiff", "-f lavfi -i testsrc2=size=320x240:rate=1:duration=1 -frames:v 1 -c:v tiff")?.let {
            val offered = ConversionCapabilityManager.getTargetFormats(it.name)
            record("i_scan.tiff offers nothing", if (offered.isEmpty()) null else "offers $offered but Android can't decode TIFF", 0, 0)
        }
        log("generated ${inputs.size} image inputs")
        val whiteBehindAlpha: (File) -> String? = { out ->
            val bmp = BitmapFactory.decodeFile(out.absolutePath)
            val px = bmp?.getPixel(2, 2)
            if (px != null && Color.red(px) > 240 && Color.green(px) > 240 && Color.blue(px) > 240) null else "transparent corner is not white: ${px?.let { Integer.toHexString(it) }}"
        }
        val keepsDdsSizeAndAlpha: (File) -> String? = { out ->
            val bmp = BitmapFactory.decodeFile(out.absolutePath)
            when {
                bmp == null -> "PNG does not decode"
                bmp.width != 32 || bmp.height != 32 -> "size ${bmp.width}x${bmp.height}, wanted 32x32"
                Color.alpha(bmp.getPixel(0, 0)) > 16 || Color.alpha(bmp.getPixel(31, 0)) < 239 ->
                    "alpha lost: ${Integer.toHexString(bmp.getPixel(0, 0))} .. ${Integer.toHexString(bmp.getPixel(31, 0))}"
                else -> null
            }
        }
        for (input in inputs) for (target in ConversionCapabilityManager.getTargetFormats(input.name)) {
            val check = when {
                input.name == "i_alpha.png" && target in setOf("jpg", "bmp") -> whiteBehindAlpha
                input.name == "i_rgba.dds" -> keepsDdsSizeAndAlpha
                else -> null
            }
            runCase(Case(input, target, 0, check = check))
            if (target in setOf("jpg", "webp")) runCase(Case(input, target, 2))
        }
        // BC7 (DX10 header): FFmpeg's DDS decoder doesn't read it, so Morph must say so
        runCase(Case(dds("i_bc7.dds", 16, 16, "DX10", dxgiFormat = 98, data = ByteArray(16 * 16)), "png", expectFail = true))
        // Many photos into one PDF: size compared to the photos themselves
        val dir = File(root, "album").apply { mkdirs() }
        if (ffmpeg("-f lavfi -i testsrc2=size=1600x1200:rate=30:duration=1 -q:v 4 \"${dir.absolutePath}/p_%02d.jpg\"")) {
            val photos = dir.listFiles().orEmpty().sortedBy { it.name }
            val inBytes = photos.sumOf { it.length() }
            val before = outputKeys()
            val t0 = SystemClock.elapsedRealtime()
            val r = runCatching { MorphEngine.mergeImagesToPdf(ctx, photos.map(::uriOf), "album.jpg", 0) { _, _ -> } }
            val ms = SystemClock.elapsedRealtime() - t0
            val created = outputs().filter { it.uri.toString() !in before }
            val outBytes = created.sumOf { it.size }
            val ratio = if (inBytes > 0) outBytes.toDouble() / inBytes else 0.0
            record("${photos.size} JPGs -> 1 PDF", when {
                r.isFailure -> "FAILED: ${r.exceptionOrNull()?.message}"
                ratio > 3 -> "PDF is ${"%.1f".format(ratio)}x the photos (${inBytes / 1024} KB -> ${outBytes / 1024} KB)"
                else -> null
            }, ms, outBytes, "ratio ${"%.2f".format(ratio)}")
            created.forEach { OutputManager.deleteOutputFile(ctx, it) }
        }
    }

    // PBI 6.5: JPEGs are streamed into the PDF at High quality (orientation, mixed inputs, xref stream, RAM)
    private suspend fun mergeCases() {
        log("--- merge")
        val dir = File(root, "merge").apply { mkdirs() }
        val rotated = File(dir, "rot6.jpg")
        val png = File(dir, "alpha.png")
        if (!ffmpeg("-f lavfi -i testsrc2=size=640x360:rate=1:duration=1 -frames:v 1 \"${rotated.absolutePath}\"")) return
        ExifInterface(rotated.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        png.outputStream().use { Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }

        suspend fun merge(label: String, uris: List<Uri>, check: (PdfRenderer) -> String?) {
            val before = outputKeys()
            val t0 = SystemClock.elapsedRealtime()
            val r = runCatching { MorphEngine.mergeImagesToPdf(ctx, uris, "merge.jpg", 0) { _, _ -> } }
            val ms = SystemClock.elapsedRealtime() - t0
            val created = outputs().filter { it.uri.toString() !in before }
            val problem = when {
                r.isFailure -> "FAILED: ${r.exceptionOrNull()?.message}"
                created.isEmpty() -> "no output"
                else -> runCatching { ctx.contentResolver.openFileDescriptor(created.first().uri, "r")!!.use { fd -> PdfRenderer(fd).use(check) } }
                    .getOrElse { "unreadable PDF: ${it.message}" }
            }
            record(label, problem, ms, created.sumOf { it.size })
            created.forEach { OutputManager.deleteOutputFile(ctx, it) }
        }

        merge("EXIF 6 JPEG -> portrait page", listOf(uriOf(rotated))) { pr ->
            pr.openPage(0).use { if (it.height > it.width) null else "page ${it.width}x${it.height} is not portrait" }
        }
        merge("JPEG + PNG with alpha -> 2 pages", listOf(uriOf(rotated), uriOf(png))) { pr ->
            if (pr.pageCount == 2) null else "pageCount ${pr.pageCount}"
        }

        // Over the size limit the album continues in a second PDF (the real limit is 9.5 GB: see merge5k)
        val t0 = SystemClock.elapsedRealtime()
        val before = outputKeys()
        var detail = ""
        val split = runCatching {
            MorphEngine.mergeImagesToPdf(ctx, List(5) { uriOf(rotated) }, "split.jpg", 0, onResultDetail = { detail = it }, maxPartBytes = rotated.length() * 2) { _, _ -> }
        }
        val parts = outputs().filter { it.uri.toString() !in before }.sortedBy { it.name }
        val pages = parts.map { p -> ctx.contentResolver.openFileDescriptor(p.uri, "r")!!.use { fd -> PdfRenderer(fd).use { it.pageCount } } }
        record("5 JPGs over the limit -> 3 PDFs", when {
            split.isFailure -> "FAILED: ${split.exceptionOrNull()?.message}"
            pages != listOf(2, 2, 1) -> "pages per part $pages"
            split.getOrNull()?.endsWith(parts[0].name) != true -> "result is ${split.getOrNull()}, not the first part"
            "3" !in detail -> "detail is \"$detail\""
            else -> null
        }, SystemClock.elapsedRealtime() - t0, parts.sumOf { it.size }, parts.joinToString { it.name } + " | $detail")
        parts.forEach { OutputManager.deleteOutputFile(ctx, it) }

        // A failure after part 1 is saved must not leave that part behind
        val keys = outputKeys()
        val broken = runCatching {
            MorphEngine.mergeImagesToPdf(ctx, List(4) { uriOf(rotated) } + uriOf(File(dir, "missing.jpg")), "split.jpg", 0, maxPartBytes = rotated.length() * 2) { _, _ -> }
        }
        val left = outputKeys() - keys
        record("failed split leaves nothing behind", if (broken.isSuccess) "merge did not fail" else if (left.isNotEmpty()) "left $left" else null, 0, 0, "${broken.exceptionOrNull()?.message}")

        // RAM: 100 photos of 4000x3000 must not grow PSS much (no full-resolution bitmap per page)
        val album = File(dir, "album").apply { mkdirs() }
        if (ffmpeg("-f lavfi -i testsrc2=size=4000x3000:rate=100:duration=1 -q:v 2 \"${album.absolutePath}/p_%03d.jpg\"")) {
            val photos = album.listFiles().orEmpty().sortedBy { it.name }
            // Preset 0 streams the JPEGs (threshold 100 MB); preset 1 is the old decode + re-encode path, for comparison only.
            suspend fun ramRun(preset: Int, threshold: Boolean) {
                val startPss = Debug.getPss()
                val peak = AtomicLong(0)
                val sampler = CoroutineScope(Dispatchers.Default).launch { while (true) { peak.set(maxOf(peak.get(), Debug.getPss())); delay(200) } }
                val before = outputKeys()
                val t1 = SystemClock.elapsedRealtime()
                val r = runCatching { MorphEngine.mergeImagesToPdf(ctx, photos.map(::uriOf), "album.jpg", preset) { _, _ -> } }
                val ms = SystemClock.elapsedRealtime() - t1
                peak.set(maxOf(peak.get(), Debug.getPss()))
                sampler.cancel()
                val growthMb = (peak.get() - startPss) / 1024 // getPss is in KB
                val created = outputs().filter { it.uri.toString() !in before }
                val pages = created.firstOrNull()?.let { out ->
                    runCatching { ctx.contentResolver.openFileDescriptor(out.uri, "r")!!.use { fd -> PdfRenderer(fd).use { it.pageCount } } }.getOrNull()
                }
                record("${photos.size} x 4000x3000 JPG -> PDF (RAM, preset $preset)", when {
                    r.isFailure -> "FAILED: ${r.exceptionOrNull()?.message}"
                    pages != photos.size -> "pageCount $pages, expected ${photos.size}"
                    threshold && growthMb > 100 -> "PSS grew $growthMb MB"
                    else -> null
                }, ms, created.sumOf { it.size }, "peak PSS growth $growthMb MB, $ms ms")
                created.forEach { OutputManager.deleteOutputFile(ctx, it) }
            }
            ramRun(0, threshold = true)
            ramRun(1, threshold = false)
        }
        dir.deleteRecursively()
    }

    /** PBI 6.7: 5,000 photos, ~12 GB (needs ~35 GB free, ~5 min): split into parts that all open fast. Only with --es only merge5k. */
    private suspend fun merge5kCases() {
        log("--- merge5k")
        log("free space start: ${root.usableSpace / 1_048_576} MB")

        val dir = File(root, "merge5k").apply { mkdirs() }
        val w = 4000
        val h = 3000

        fun fillTexturedBitmap(bmp: Bitmap, seed: Int) {
            val stripH = 64
            val row = IntArray(w * stripH)
            var state = (seed + 1) * 0x9E3779B9.toInt()
            var y0 = 0
            while (y0 < h) {
                val rows = minOf(stripH, h - y0)
                var idx = 0
                for (dy in 0 until rows) {
                    val y = y0 + dy
                    val gy = (y * 255) / h
                    for (x in 0 until w) {
                        state = state xor (state shl 13)
                        state = state xor (state ushr 17)
                        state = state xor (state shl 5)
                        val n = (state and 0x3F) - 32
                        val r = (((x * 255) / w) + n).coerceIn(0, 255)
                        val g = (gy + ((state ushr 6) and 0x3F) - 32).coerceIn(0, 255)
                        val b = ((((x + y) * 127) / (w + h)) + ((state ushr 12) and 0x3F) - 32).coerceIn(0, 255)
                        row[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                bmp.setPixels(row, 0, w, 0, y0, w, rows)
                y0 += rows
            }
        }

        val genStart = SystemClock.elapsedRealtime()
        val seedDir = File(dir, "seeds").apply { mkdirs() }
        val probe = File(dir, "probe.jpg")
        val tmpBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        fillTexturedBitmap(tmpBmp, 0)
        val bestQ = listOf(70, 74, 78, 82).minByOrNull { q ->
            probe.delete()
            probe.outputStream().buffered().use { tmpBmp.compress(Bitmap.CompressFormat.JPEG, q, it) }
            val sz = probe.length()
            log("probe q=$q -> $sz B (${sz / 1024} KB)")
            if (sz * 5000L > 9_950_000_000L) abs(sz - 2_400_000L) else Long.MAX_VALUE
        } ?: 78
        probe.delete()

        val seeds = (0 until 10).map { s ->
            if (s > 0) fillTexturedBitmap(tmpBmp, s)
            File(seedDir, "seed_$s.jpg").also { f ->
                f.outputStream().buffered().use { tmpBmp.compress(Bitmap.CompressFormat.JPEG, bestQ, it) }
            }
        }
        tmpBmp.recycle()
        System.gc()
        log("generated 10 distinct seeds (q=$bestQ, avg=${seeds.sumOf { it.length() } / seeds.size / 1024} KB) in ${SystemClock.elapsedRealtime() - genStart} ms")

        val album = File(dir, "album").apply { mkdirs() }
        val buf = ByteArray(1024 * 1024)
        for (i in 0 until 5000) {
            val src = seeds[i % seeds.size]
            val dst = File(album, "p_%04d.jpg".format(i + 1))
            src.inputStream().use { inp ->
                dst.outputStream().use { outp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        outp.write(buf, 0, n)
                    }
                }
            }
            if ((i + 1) % 500 == 0) {
                log("copied ${i + 1}/5000 (${(SystemClock.elapsedRealtime() - genStart) / 1000} s)")
            }
        }
        seedDir.deleteRecursively()
        val genMs = SystemClock.elapsedRealtime() - genStart
        val photos = album.listFiles().orEmpty().sortedBy { it.name }
        val albumBytes = photos.sumOf { it.length() }
        log("album: ${photos.size} files, $albumBytes B (${albumBytes / 1_048_576} MB) in $genMs ms (q=$bestQ)")
        if (photos.size != 5000) {
            dir.deleteRecursively()
            return
        }

        val uris = photos.map(::uriOf)
        val tempDir = File(ctx.filesDir, "morph_tmp")

        suspend fun runMerge(label: String, list: List<Uri>, preset: Int, pssLimitMb: Long?): List<MorphOutputFile> {
            val startPss = Debug.getPss()
            val peakPss = AtomicLong(startPss)
            val peakTemp = AtomicLong(0L)
            val minFree = AtomicLong(root.usableSpace)
            val sampler = CoroutineScope(Dispatchers.Default).launch {
                while (true) {
                    peakPss.set(maxOf(peakPss.get(), Debug.getPss()))
                    peakTemp.set(maxOf(peakTemp.get(), tempDir.listFiles()?.sumOf { it.length() } ?: 0L))
                    minFree.set(minOf(minFree.get(), root.usableSpace))
                    delay(200)
                }
            }
            var progressCount = 0
            var prevPct = -1
            var monotonic = true
            var lastPct = 0
            var lastMsg = ""
            val before = outputKeys()
            val t0 = SystemClock.elapsedRealtime()
            val r = runCatching {
                MorphEngine.mergeImagesToPdf(ctx, list, "merge5k.jpg", preset) { msg, pct ->
                    progressCount++
                    if (pct < prevPct) monotonic = false
                    prevPct = pct
                    lastPct = pct
                    lastMsg = msg
                }
            }
            val ms = SystemClock.elapsedRealtime() - t0
            peakPss.set(maxOf(peakPss.get(), Debug.getPss()))
            sampler.cancel()

            val growthMb = (peakPss.get() - startPss) / 1024
            val created = outputs().filter { it.uri.toString() !in before }.sortedBy { it.name }
            val outBytes = created.sumOf { it.size }
            val pages = created.sumOf { f ->
                runCatching { ctx.contentResolver.openFileDescriptor(f.uri, "r")!!.use { fd -> PdfRenderer(fd).use { it.pageCount } } }.getOrDefault(0)
            }
            val problem = when {
                r.isFailure -> "FAILED: ${r.exceptionOrNull()?.message}"
                created.size != 2 -> "${created.size} PDFs, expected 2"
                pages != list.size -> "pageCount $pages, expected ${list.size}"
                pssLimitMb != null && growthMb > pssLimitMb -> "PSS grew $growthMb MB (> $pssLimitMb MB)"
                !monotonic -> "progress decreased"
                else -> null
            }
            val note = "parts=${created.map { it.size }} peakPSS=${growthMb}MB temp=${peakTemp.get() / 1_048_576}MB minFree=${minFree.get() / 1_048_576}MB " +
                "prog=${progressCount}calls(mono=$monotonic,end=${lastPct}%:'$lastMsg')"
            record(label, problem, ms, outBytes, note)
            return created
        }

        for (part in runMerge("5000 x 4000x3000 JPG -> PDF (preset 0)", uris, 0, pssLimitMb = 150)) {
            val openT0 = SystemClock.elapsedRealtime()
            var openMs = 0L
            val renderTimes = mutableListOf<String>()
            val renderErr = runCatching {
                ctx.contentResolver.openFileDescriptor(part.uri, "r")!!.use { fd ->
                    PdfRenderer(fd).use { pr ->
                        openMs = SystemClock.elapsedRealtime() - openT0
                        for (idx in listOf(0, pr.pageCount / 2, pr.pageCount - 1)) {
                            val rt0 = SystemClock.elapsedRealtime()
                            pr.openPage(idx).use { page ->
                                val bmp = Bitmap.createBitmap(200, 150, Bitmap.Config.ARGB_8888)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                bmp.recycle()
                            }
                            renderTimes += "p${idx + 1}=${SystemClock.elapsedRealtime() - rt0}ms"
                        }
                    }
                }
            }.exceptionOrNull()?.message ?: if (openMs > 5000) "took $openMs ms to open" else null
            record("open + render ${part.name}", renderErr, openMs, part.size, "open=${openMs}ms ${renderTimes.joinToString(" ")}")
            OutputManager.deleteOutputFile(ctx, part)
        }

        dir.deleteRecursively()
        log("free space end: ${root.usableSpace / 1_048_576} MB")
    }

    private suspend fun documentCases() {
        log("--- documents")
        val pdf = File(root, "doc.pdf").also { writePdf(it, pages = 4, scanPage = true) }
        val many = File(root, "many_pages.pdf").also { writePdf(it, pages = 40, scanPage = false) }
        for (input in listOf(pdf, many)) for (target in ConversionCapabilityManager.getTargetFormats(input.name)) {
            // The text-only PDF can't get smaller: Morph keeps it and says so
            if (target == "pdf") for (preset in 0..2) runCase(Case(input, target, preset, expectFail = input == many))
            else runCase(Case(input, target))
        }
        val chapters = (1..40).joinToString("\n\n") { c -> "Chapter $c\n\n" + (1..120).joinToString("\n\n") { "Paragraf $c.$it " + "kata ".repeat(40) } }
        val texts = listOf(
            File(root, "big_book.txt").apply { writeText(chapters) } to "Chapter 40",
            File(root, "notepad.txt").apply { writeBytes(("\uFEFF" + "Satu baris\r\n\r\nDua baris").toByteArray()) } to "Dua baris",
            File(root, "legacy.txt").apply { writeBytes("café naïve Señor".toByteArray(charset("windows-1252"))) } to "café naïve",
            File(root, "damaged.txt").apply { writeBytes(("Halo 漢字 😀 ".repeat(200)).toByteArray() + byteArrayOf(0xE2.toByte(), 0x82.toByte())) } to "漢字 😀"
        )
        for ((file, marker) in texts) {
            runCase(Case(file, "epub", check = { out ->
                val text = runCatching { EpubParser.parseEpubToText(out) }.getOrElse { return@Case "unreadable EPUB: ${it.message}" }
                if (text.contains(marker)) null else "\"$marker\" missing (mojibake?)"
            }))
        }
        runCase(Case(File(root, "empty.txt").apply { writeBytes(ByteArray(0)) }, "epub", expectFail = true))
        runCase(Case(File(root, "blank.txt").apply { writeText("  \n\n \t ") }, "epub", expectFail = true))

        val book = File(root, "book.epub")
        EpubBuilder.build(EpubBuilder.splitChapters(chapters) { "Part $it" }, "Buku <Stress> & 😀", "id", book)
        runCase(Case(book, "txt", check = { out -> if (out.readText().contains("Paragraf 40.120")) null else "last paragraph missing" }))
        runCase(Case(File(root, "random.epub").apply { writeBytes(Random(1).nextBytes(4096)) }, "txt", expectFail = true))
        // External entity: the output must never contain the app's own files
        val xxe = File(root, "xxe.epub").also {
            writeEpub(it, """<?xml version="1.0"?><!DOCTYPE package [<!ENTITY x SYSTEM "file:///proc/self/status">]>""", "&x;")
        }
        runCase(Case(xxe, "txt", check = { out -> if (out.readText().contains("TracerPid")) "XXE: /proc/self/status leaked into the TXT" else null }))
    }

    /** PBI 6.4: DOCX and Markdown to EPUB/TXT, on Android's own SAX parser (Expat), not the JVM one the unit tests use. */
    private suspend fun officeCases() {
        log("--- office")
        fun para(text: String, style: String? = null) =
            "<w:p>${style?.let { "<w:pPr><w:pStyle w:val=\"$it\"/></w:pPr>" } ?: ""}<w:r><w:t xml:space=\"preserve\">$text</w:t></w:r></w:p>"
        fun picture(n: Int, alt: String = "Gambar $n") = "<w:p><w:r><w:drawing><wp:inline><wp:docPr id=\"$n\" name=\"p$n\" descr=\"$alt\"/><a:graphic><a:graphicData>" +
            "<pic:pic><pic:blipFill><a:blip r:embed=\"rIdImg$n\"/></pic:blipFill></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"
        val textBox = "<w:p><w:r><w:t>Jangkar kotak</w:t></w:r><w:r><mc:AlternateContent><mc:Choice Requires=\"wps\"><w:drawing><wp:anchor><a:graphic><a:graphicData>" +
            "<wps:wsp><wps:txbx><w:txbxContent>${para("Isi kotak teks")}</w:txbxContent></wps:txbx></wps:wsp></a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice>" +
            "<mc:Fallback><w:pict><v:shape><v:textbox><w:txbxContent>${para("Isi kotak teks")}</w:txbxContent></v:textbox></v:shape></w:pict></mc:Fallback></mc:AlternateContent></w:r></w:p>"
        val small = para("Daftar isi\t1", "TOC1") + para("Bab Satu", "Heading1") +
            "<w:p><w:r><w:t>Teks dengan catatan</w:t></w:r><w:r><w:footnoteReference w:id=\"1\"/></w:r>" +
            "<w:hyperlink r:id=\"rIdLink\"><w:r><w:t xml:space=\"preserve\"> tautan</w:t></w:r></w:hyperlink></w:p>" +
            "<w:p><w:pPr><w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"1\"/></w:numPr></w:pPr><w:r><w:t>Butir daftar</w:t></w:r></w:p>" +
            "<w:tbl><w:tr><w:tc>${para("Sel A")}</w:tc><w:tc>${para("Sel B")}</w:tc></w:tr></w:tbl>" +
            picture(1) + textBox + para("Bab Dua", "Heading1") + para("Penutup.")
        val docx = File(root, "o_dokumen.docx").also { writeDocx(it, small, listOf(png(64, 48, noise = false))) }
        runCase(Case(docx, "epub", check = { out ->
            epubProblem(out, listOf("Bab Satu", "Butir daftar", "Sel A", "Isi kotak teks", "Penutup.", "Sumber catatan"))
                ?: java.util.zip.ZipFile(out).use { if (it.getEntry("OEBPS/images/img1.png") == null) "picture missing" else null }
        }))
        runCase(Case(docx, "txt", check = { out ->
            val t = out.readText()
            when {
                "Daftar isi" in t -> "Word's table of contents leaked"
                t.split("Isi kotak teks").size != 2 -> "text box read ${t.split("Isi kotak teks").size - 1} times"
                "tautan (https://example.com)" !in t -> "link lost"
                "[1] Sumber catatan." !in t -> "footnote lost"
                "[Gambar 1]" !in t -> "picture alt text lost"
                else -> null
            }
        }))

        // A long document: 200 chapters, 6,000 paragraphs and 20 noisy pictures (~6 MB)
        val pictures = (1..20).map { png(400, 300, noise = true, seed = it) }
        val bigBody = StringBuilder()
        for (c in 1..200) {
            bigBody.append(para("Bab $c", "Heading1"))
            for (p in 1..30) bigBody.append(para("Paragraf $c.$p " + "kata ".repeat(30)))
            if (c % 10 == 0) bigBody.append(picture(c / 10))
        }
        val big = File(root, "o_besar.docx").also { writeDocx(it, bigBody.toString(), pictures) }
        runCase(Case(big, "epub", check = { out ->
            epubProblem(out, listOf("Paragraf 200.30"))
                ?: java.util.zip.ZipFile(out).use { z -> if (z.getEntry("OEBPS/images/img20.png") == null) "picture 20 missing" else null }
        }))
        runCase(Case(big, "txt", check = { out -> if (out.readText().contains("Paragraf 200.30")) null else "last paragraph missing" }))
        // Cancel mid-way, then the next conversion still works
        val before = outputKeys()
        val (r, stopMs) = coroutineScope {
            val job = async { runCatching { MorphEngine.executeConversion(ctx, uriOf(big), "epub", big.name, 0, { _, _ -> }) } }
            delay(150)
            val t0 = SystemClock.elapsedRealtime()
            MorphEngine.cancelCurrentConversion()
            job.await() to SystemClock.elapsedRealtime() - t0
        }
        outputs().filter { it.uri.toString() !in before }.forEach { OutputManager.deleteOutputFile(ctx, it) }
        record("cancel o_besar.docx -> epub after 150 ms", when {
            r.isSuccess -> "finished instead of cancelling"
            stopMs > 3_000 -> "took $stopMs ms to stop"
            else -> null
        }, stopMs, 0)
        runCase(Case(docx, "epub"))

        // Pictures only, no alt text: an EPUB of pictures is fine, a TXT would be empty
        val picturesOnly = File(root, "o_gambar.docx").also { writeDocx(it, picture(1, alt = ""), listOf(png(64, 48, noise = false))) }
        runCase(Case(picturesOnly, "epub"))
        runCase(Case(picturesOnly, "txt", expectFail = true))
        runCase(Case(File(root, "o_acak.docx").apply { writeBytes(Random(2).nextBytes(4096)) }, "epub", expectFail = true))
        // A DOCTYPE is refused: no local file read (XXE), no entity expansion ("billion laughs")
        val xxe = File(root, "o_xxe.docx").also {
            writeDocx(it, para("&x;"), prolog = """<?xml version="1.0"?><!DOCTYPE w:document [<!ENTITY x SYSTEM "file:///proc/self/status">]>""")
        }
        runCase(Case(xxe, "txt", expectFail = true))
        val ents = (1..5).joinToString("") { i -> "<!ENTITY e$i \"" + "&e${i - 1};".repeat(10) + "\">" }
        val bomb = File(root, "o_bom.docx").also {
            writeDocx(it, para("&e5;"), prolog = """<?xml version="1.0"?><!DOCTYPE w:document [<!ENTITY e0 "ha">$ents]>""")
        }
        runCase(Case(bomb, "txt", expectFail = true))

        val md = File(root, "o_catatan.md").apply {
            writeText(
                "---\ntitle: x\n---\n# Judul\n\nTeks **tebal** dan [tautan](https://example.com).\n\n## Bab 1\n\n- satu\n  - dua\n\n" +
                    "| A | B |\n|---|---|\n| 1 | 2 |\n\n```\nkode <b>\n```\n\nCatatan[^1].\n\n## Bab 2\n\nAkhir.\n\n[^1]: Isi catatan.\n"
            )
        }
        runCase(Case(md, "epub", check = { out -> epubProblem(out, listOf("Judul", "tebal", "dua", "kode <b>", "Isi catatan", "Akhir.")) }))
        runCase(Case(md, "txt", check = { out ->
            val t = out.readText()
            if ("title: x" in t || "tautan (https://example.com)" !in t || "  • dua" !in t) "markdown not rendered:\n${t.take(300)}" else null
        }))
        val bigMd = File(root, "o_besar.md").apply {
            writeText((1..300).joinToString("\n\n") { c ->
                "## Bab $c\n\n" + (1..40).joinToString("\n\n") { p -> "Paragraf $c.$p dengan *miring*, `kode` dan [tautan](https://example.com/$p). " + "kata ".repeat(20) }
            })
        }
        runCase(Case(bigMd, "epub", check = { out -> epubProblem(out, listOf("Paragraf 300.40")) }))
        runCase(Case(File(root, "o_kosong.md").apply { writeText("<!-- hanya komentar -->\n\n   \n") }, "epub", expectFail = true))
    }

    /** PBI 6.6: text PDFs to EPUB/TXT through the real PDFium (libmorph-pdf), which the JVM tests can't load. */
    private suspend fun pdfCases() {
        log("--- pdf")
        fun filler(prefix: String, n: Int) = (1..n).map { "$prefix baris $it berisi teks biasa untuk menguji tata letak dokumen." }
        val bookPages = listOf(
            listOf("#Bab 1 Awal", "Pada tanggal tujuh belas Agustus seluruh rakyat merayakan hari kemer-",
                "dekaan dengan upacara bendera di lapangan desa dan sekolah.", "", "Daftar acara:", "• Upacara bendera", "• Lomba panjat pinang"),
            filler("Halaman dua", 6),
            listOf("#Bab 2 Tengah") + filler("Halaman tiga", 4) + "Kalimat ini terus berlanjut melewati batas halaman dan",
            listOf("akhirnya selesai di halaman berikutnya.") + filler("Halaman empat", 4),
            listOf("#Bab 3 Akhir") + filler("Halaman lima", 5),
            filler("Halaman enam", 6)
        )
        fun drawBook(doc: PdfDocument) {
            val body = Paint().apply { textSize = 11f }
            val head = Paint().apply { textSize = 24f }
            bookPages.forEachIndexed { i, lines ->
                val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, i + 1).create())
                page.canvas.drawText("Buku Uji", 50f, 40f, body)
                page.canvas.drawText("${i + 1}", 290f, 815f, body)
                var y = 100f
                for (line in lines) {
                    if (line.startsWith("#")) { page.canvas.drawText(line.drop(1), 50f, y, head); y += 40f }
                    else { if (line.isNotEmpty()) page.canvas.drawText(line, 50f, y, body); y += if (line.isEmpty()) 10f else 14.5f }
                }
                doc.finishPage(page)
            }
        }
        val book = File(root, "o_buku.pdf").also { f -> PdfDocument().also { drawBook(it); f.outputStream().use { o -> it.writeTo(o) }; it.close() } }
        val markers = listOf("Bab 1 Awal", "Bab 2 Tengah", "Bab 3 Akhir", "kemerdekaan", "melewati batas halaman dan akhirnya selesai")
        // The system's own PDFium (PdfRenderer) loads first, then ours: both copies must coexist in one process
        run {
            val t0 = SystemClock.elapsedRealtime()
            val problem = runCatching {
                ParcelFileDescriptor.open(book, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { if (it.pageCount != 6) "PdfRenderer saw ${it.pageCount} pages, expected 6" else null }
                }
            }.getOrElse { "PdfRenderer failed: $it" }
            record("PdfRenderer opens o_buku.pdf before libmorph-pdf loads", problem, SystemClock.elapsedRealtime() - t0, book.length())
        }
        record("o_buku.pdf page 1 font sizes (heading 24, body 11)", pdfSizeProblem(book, "Bab 1 Awal" to 24f, "Pada tanggal" to 11f), 0, 0)
        val bookTitles = listOf("Bab 1 Awal", "Bab 2 Tengah", "Bab 3 Akhir")
        runCase(Case(book, "epub", check = { out ->
            epubProblem(out, markers) ?: navProblem(out, bookTitles)
                ?: if ("Buku Uji" in EpubParser.parseEpubToText(out)) "running head \"Buku Uji\" kept" else null
        }))
        runCase(Case(book, "txt", check = { out ->
            val t = out.readText()
            markers.firstOrNull { it !in t }?.let { m ->
                // Show what is there instead, hidden characters spelled out
                val at = t.indexOf(m.take(5)).coerceAtLeast(0)
                val near = t.substring(at, minOf(t.length, at + 30)).map { if (it < ' ' || it.code in 0x7F..0xBF) "\\u%04X".format(it.code) else "$it" }.joinToString("")
                "\"$m\" missing near: $near"
            }
                ?: if ("Buku Uji" in t) "running head kept"
                else if (t.lines().any { it.trim().matches(Regex("\\d{1,3}")) }) "page number kept" else null
        }))

        // Producers like Ghostscript write "/F1 1 Tf" and scale with the text matrix: sizes must still come out as 24 / 11
        val matrix = File(root, "o_matriks.pdf").also { writeMatrixPdf(it) }
        record("o_matriks.pdf font sizes (heading 24, body 11)", pdfSizeProblem(matrix, "Bab Satu" to 24f, "Isi bab satu baris 1" to 11f), 0, 0)
        runCase(Case(matrix, "epub", check = { out -> epubProblem(out, listOf("Bab Satu", "Bab Dua")) ?: navProblem(out, listOf("Bab Satu", "Bab Dua")) }))

        // A page that is only a picture has no text: TXT fails with hint, EPUB keeps it as a picture
        val scan = File(root, "o_scan.pdf").also { f ->
            val doc = PdfDocument()
            val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
            val png = png(400, 560, noise = true, seed = 5)
            BitmapFactory.decodeByteArray(png, 0, png.size).let { page.canvas.drawBitmap(it, null, android.graphics.Rect(0, 0, 595, 842), null); it.recycle() }
            doc.finishPage(page)
            f.outputStream().use { doc.writeTo(it) }
            doc.close()
        }
        runCase(Case(scan, "txt", expectFail = true))
        runCase(Case(scan, "epub", check = { out -> scanEpubProblem(out) }))

        val gambar = File(root, "o_gambar.pdf")
        val gambarSpec = writePicturesPdf(gambar)
        runCase(Case(gambar, "epub", check = { out -> picturesEpubProblem(out, gambarSpec) }))

        val tabel = File(root, "o_tabel.pdf").also { writeTablesPdf(it) }
        runCase(Case(tabel, "epub", check = { out -> tablesEpubProblem(out) }))
        runCase(Case(tabel, "txt", check = { out -> tablesTxtProblem(out.readText()) }))

        val tabel610 = File(root, "o_tabel_610.pdf").also { writeTables610Pdf(it) }
        runCase(Case(tabel610, "epub", check = { out -> tables610EpubProblem(out) }))
        runCase(Case(tabel610, "txt", check = { out -> tables610TxtProblem(out.readText()) }))

        val diagram = File(root, "o_diagram.pdf").also { writeDiagramPdf(it) }
        runCase(Case(diagram, "epub", check = { out -> diagramEpubProblem(out) }))
        runCase(Case(diagram, "txt", check = { out -> diagramTxtProblem(out.readText()) }))

        runCase(Case(File(root, "o_rusak.pdf").apply { writeBytes(Random(4).nextBytes(4096)) }, "epub", expectFail = true))

        // 300 pages x 40 lines (time is in the PASS line)
        val big = File(root, "o_besar.pdf").also { f ->
            val doc = PdfDocument()
            val paint = Paint().apply { textSize = 11f }
            for (p in 1..300) {
                val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, p).create())
                for (l in 1..40) page.canvas.drawText("Halaman $p baris $l: teks panjang untuk menguji kecepatan pembacaan dokumen.", 50f, 100f + (l - 1) * 17f, paint)
                doc.finishPage(page)
            }
            f.outputStream().use { doc.writeTo(it) }
            doc.close()
        }
        runCase(Case(big, "epub", check = { out -> epubProblem(out, listOf("Halaman 300 baris 40")) }))
        // The same book through PDFium alone: splits the time above into native text vs Kotlin layout + EPUB
        val t0 = SystemClock.elapsedRealtime()
        val chars = synchronized(Pdfium) {
            val doc = Pdfium.open(big.absolutePath)
            try { (0 until Pdfium.pageCount(doc)).sumOf { (Pdfium.pageChars(doc, it)?.size ?: 0) / 7 } } finally { Pdfium.close(doc) }
        }
        record("o_besar.pdf PDFium text only ($chars chars)", if (chars > 0) null else "no chars", SystemClock.elapsedRealtime() - t0, big.length())
        listOf(book, matrix, scan, gambar, tabel, tabel610, diagram, big, File(root, "o_rusak.pdf")).forEach { it.delete() }
    }

    private suspend fun specialCases() {
        log("--- special")
        val base = hevcSource() ?: return
        val clip = File(root, "s_hevc_12s.mp4").takeIf { ffmpeg("-stream_loop 1 -i \"${base.absolutePath}\" -c copy -t 12 \"${it.absolutePath}\"") } ?: return
        encoderPaths()
        // Instant vs High into M4A (same command): alternate so neither always gets the warm file cache
        for (preset in listOf(3, 0, 3, 0)) runCase(Case(clip, "m4a", preset))
        // Cancel at different moments, then the next conversion must still work
        for (delayMs in listOf(300L, 2_000L, 5_000L)) {
            val before = outputKeys()
            val result = coroutineScope {
                val job = async {
                    runCatching { MorphEngine.executeConversion(ctx, uriOf(clip), "mp4", clip.name, 0, { _, _ -> }) }
                }
                delay(delayMs)
                val t0 = SystemClock.elapsedRealtime()
                MorphEngine.cancelCurrentConversion()
                job.await() to SystemClock.elapsedRealtime() - t0
            }
            val (r, stopMs) = result
            outputs().filter { it.uri.toString() !in before }.forEach { OutputManager.deleteOutputFile(ctx, it) }
            record("cancel after ${delayMs} ms", when {
                r.isSuccess -> "finished instead of cancelling"
                stopMs > 3_000 -> "took $stopMs ms to stop"
                else -> null
            }, stopMs, 0)
            runCase(Case(clip, "mkv", 2)) // works right after a cancel
        }
        // A 12 s 1080p HEVC clip on High, as in the device QA
        runCase(Case(clip, "mp4", 0))
        runCase(Case(clip, "mkv", 0))
        // Entity expansion ("billion laughs", kept small): must fail or stay small, never blow up
        val bomb = File(root, "laughs.epub").also {
            val ents = (1..5).joinToString("") { i -> "<!ENTITY e$i \"" + "&e${i - 1};".repeat(10) + "\">" }
            writeEpub(it, """<?xml version="1.0"?><!DOCTYPE package [<!ENTITY e0 "ha">$ents]>""", "&e5;")
        }
        runCase(Case(bomb, "txt", check = { out ->
            if (out.length() > 100_000) "entities expanded to ${out.length() / 1024} KB: a real bomb would exhaust memory" else null
        }))
    }

    /** Targeted FFmpeg experiments (only = "diag"): which encoder/decoder pairs really work here. */
    private fun diagCases() {
        log("--- diag")
        fun attempt(name: String, args: String) {
            val s = FFmpegKit.execute("-y -hide_banner $args")
            val ok = ReturnCode.isSuccess(s.returnCode)
            if (ok) passed++ else problems += name
            log("${if (ok) "PASS" else "FAIL"} $name" + if (ok) "" else " :: " + (s.allLogsAsString ?: "").takeLast(500).replace('\n', ' '))
        }
        val src = "-f lavfi -i testsrc2=size=640x360:rate=30:duration=2"
        val p = root.absolutePath
        attempt("vp9 libvpx realtime encode", "$src -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 1M \"$p/rt.webm\"")
        attempt("vp9 libvpx realtime -> native vp9 decoder", "-i \"$p/rt.webm\" -f null -")
        attempt("vp9 libvpx realtime -> libvpx-vp9 decoder", "-c:v libvpx-vp9 -i \"$p/rt.webm\" -f null -")
        attempt("vp9 libvpx realtime row-mt tiles (Morph args) encode", "$src -c:v libvpx-vp9 -deadline realtime -cpu-used 6 -row-mt 1 -tile-columns 2 -lag-in-frames 0 -b:v 1M -pix_fmt yuv420p \"$p/morph.webm\"")
        attempt("vp9 Morph args -> native decoder", "-i \"$p/morph.webm\" -f null -")
        attempt("vp9 libvpx good encode", "$src -c:v libvpx-vp9 -deadline good -cpu-used 4 -b:v 1M \"$p/good.webm\"")
        attempt("vp9 libvpx good -> native decoder", "-i \"$p/good.webm\" -f null -")
        attempt("vp9 libvpx -> ivf (no WebM muxer)", "$src -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 1M \"$p/rt.ivf\"")
        attempt("vp9 ivf -> native decoder", "-i \"$p/rt.ivf\" -f null -")
        attempt("vp9 libvpx -> vp9_mediacodec (hardware) decoder", "-c:v vp9_mediacodec -i \"$p/rt.webm\" -f null -")
        attempt("vp9 libvpx 1 thread no alt-ref encode", "$src -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -threads 1 -row-mt 0 -auto-alt-ref 0 -lag-in-frames 0 -b:v 1M \"$p/t1.webm\"")
        attempt("vp9 1 thread no alt-ref -> native decoder", "-i \"$p/t1.webm\" -f null -")
        attempt("vp9 libvpx lossless encode", "$src -frames:v 5 -c:v libvpx-vp9 -lossless 1 \"$p/ll.webm\"")
        attempt("vp9 lossless -> native decoder", "-i \"$p/ll.webm\" -f null -")
        attempt("vp9 libvpx crf encode", "$src -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -crf 32 -b:v 0 \"$p/crf.webm\"")
        attempt("vp9 crf -> native decoder", "-i \"$p/crf.webm\" -f null -")
        attempt("vp9_mediacodec encode", "$src -pix_fmt nv12 -c:v vp9_mediacodec -b:v 1M \"$p/hw.webm\"")
        attempt("vp9_mediacodec -> native decoder", "-i \"$p/hw.webm\" -f null -")
        attempt("vp8 libvpx encode", "$src -c:v libvpx -deadline realtime -cpu-used 8 -b:v 1M \"$p/vp8.webm\"")
        attempt("vp8 libvpx -> native decoder", "-i \"$p/vp8.webm\" -f null -")
        attempt("av1 -> dav1d decoder", "$src -c:v libaom-av1 -cpu-used 8 -b:v 500k \"$p/av1.mkv\" ")
        attempt("av1 decode", "-i \"$p/av1.mkv\" -f null -")
        val mono = "-f lavfi -i sine=frequency=440:sample_rate=48000:duration=2"
        val mono8k = "-f lavfi -i sine=frequency=440:sample_rate=8000:duration=2"
        attempt("vorbis mono 48k -b:a 256k", "$mono -c:a libvorbis -b:a 256k \"$p/a1.ogg\"")
        attempt("vorbis mono 48k -b:a 160k", "$mono -c:a libvorbis -b:a 160k \"$p/a2.ogg\"")
        attempt("vorbis mono 48k -b:a 112k", "$mono -c:a libvorbis -b:a 112k \"$p/a3.ogg\"")
        attempt("vorbis mono 8k -b:a 112k", "$mono8k -c:a libvorbis -b:a 112k \"$p/a4.ogg\"")
        attempt("vorbis mono 48k -q:a 6", "$mono -c:a libvorbis -q:a 6 \"$p/a5.ogg\"")
        attempt("vorbis mono 8k -q:a 2", "$mono8k -c:a libvorbis -q:a 2 \"$p/a6.ogg\"")
        attempt("vorbis stereo 48k -b:a 256k", "$mono -ac 2 -c:a libvorbis -b:a 256k \"$p/a7.ogg\"")
        attempt("opus mono 8k -b:a 160k", "$mono8k -c:a libopus -b:a 160k \"$p/a8.opus\"")
        attempt("aac mono 8k -b:a 256k", "$mono8k -c:a aac -b:a 256k \"$p/a9.m4a\"")
        attempt("mp3 mono 8k -b:a 320k", "$mono8k -c:a libmp3lame -b:a 320k \"$p/a10.mp3\"")
        attempt("ico rgba png", "-f lavfi -i testsrc2=size=64x64:rate=1:duration=1 -frames:v 1 -pix_fmt rgba -c:v png -f ico \"$p/i.ico\"")
    }

    /** FPS option through the real engine (x264-native on this phone): frame counts per container and rate. */
    private suspend fun fpsCases() {
        log("--- fps")
        val src = hevcSource() ?: return
        val small = gen("f_360_30.mp4", "${video("640x360", 30, 4)} ${tone(4)} -map 0:v -map 1:a -c:v libopenh264 -b:v 2M -c:a aac -ac 2") ?: return
        for (input in listOf(small, src)) for (target in listOf("mp4", "mov", "mkv")) for (fps in listOf(24, 30, 50, 60)) {
            runCase(Case(input, target, 1, res = if (input == src) 720 else 0, fps = fps))
        }
    }

    /** Frames that really decode vs frames sent, for vp9_mediacodec at the settings Morph uses. */
    private fun vp9HardwareCases() {
        log("--- vp9 hardware")
        fun decodedFrames(f: File): Int {
            val s = com.arthenica.ffmpegkit.FFprobeKit.execute("-v error -count_frames -select_streams v:0 -show_entries stream=nb_read_frames -of csv=p=0 \"${f.absolutePath}\"")
            return s.output?.trim()?.lines()?.lastOrNull()?.trim()?.toIntOrNull() ?: -1
        }
        val encoders = listOf(
            "vp8_mediacodec" to "-vf format=nv12 -c:v vp8_mediacodec -bitrate_mode cbr -g 60",
            "libvpx(vp8)" to "-vf format=yuv420p -c:v libvpx -deadline realtime -cpu-used 6 -lag-in-frames 0",
            "vp9_mediacodec g=1" to "-vf format=nv12 -c:v vp9_mediacodec -bitrate_mode cbr -g 1"
        )
        for ((name, args) in encoders) for (size in listOf("640x360", "1920x1080")) for (seconds in listOf(1, 3, 10)) for (kbps in listOf(700, 4000)) {
            val out = File(root, "enc_${size}_${seconds}_$kbps.webm")
            val t0 = SystemClock.elapsedRealtime()
            val ok = ReturnCode.isSuccess(FFmpegKit.execute("-y -f lavfi -i testsrc2=size=$size:rate=30:duration=$seconds $args -b:v ${kbps}k \"${out.absolutePath}\"").returnCode)
            val ms = SystemClock.elapsedRealtime() - t0
            val got = if (ok) decodedFrames(out) else -1
            record("$name $size ${seconds}s ${kbps}k", if (!ok) "encode failed" else if (got != seconds * 30) "decoded $got of ${seconds * 30} frames" else null, ms, out.length())
            out.delete()
        }
        val sizes = listOf<String>()
        for (size in sizes) for (seconds in listOf(1, 3, 6)) for (kbps in listOf(300, 700, 2000)) for (mode in listOf("cbr", "vbr")) {
            val out = File(root, "hw_${size}_${seconds}_${kbps}_$mode.webm")
            val cmd = "-y -f lavfi -i testsrc2=size=$size:rate=30:duration=$seconds -vf format=nv12 -c:v vp9_mediacodec -bitrate_mode $mode -g 60 -b:v ${kbps}k \"${out.absolutePath}\""
            val ok = ReturnCode.isSuccess(FFmpegKit.execute(cmd).returnCode)
            val sent = seconds * 30
            val got = if (ok) decodedFrames(out) else -1
            val problem = when {
                !ok -> "encode failed"
                got != sent -> "decoded $got of $sent frames"
                else -> null
            }
            record("vp9_mediacodec $size ${seconds}s ${kbps}k $mode", problem, 0, out.length())
            out.delete()
        }
        // Same check for the H.264 hardware encoder, for comparison
        for (size in listOf("320x240", "854x480")) for (kbps in listOf(300, 2000)) {
            val out = File(root, "h264hw_${size}_$kbps.mp4")
            val ok = ReturnCode.isSuccess(FFmpegKit.execute("-y -f lavfi -i testsrc2=size=$size:rate=30:duration=3 -vf format=nv12 -c:v h264_mediacodec -bitrate_mode cbr -g 60 -b:v ${kbps}k \"${out.absolutePath}\"").returnCode)
            val got = if (ok) decodedFrames(out) else -1
            record("h264_mediacodec $size 3s ${kbps}k cbr", if (!ok) "encode failed" else if (got != 90) "decoded $got of 90 frames" else null, 0, out.length())
            out.delete()
        }
    }

    // ---------------------------------------------------------------- run + check

    /** PBI 6.3 (only = "trim"): the kept length on every H.264 path, Instant, GIF and audio targets. */
    private suspend fun trimCases() {
        log("--- trim")
        val cut = TrimRange(2_000, 6_500) // 4.5 s of a 10 s clip
        val av = "-map 0:v -map 1:a -c:v libopenh264 -b:v 2M -c:a aac -ac 2"
        val inputs = listOfNotNull(
            gen("t_h264_aac.mp4", "${video("1280x720", 30, 10)} ${tone(10)} $av"),
            gen("t_land.mp4", "${video("1280x720", 30, 10)} ${tone(10)} $av")?.let { land ->
                File(root, "t_portrait.mp4").takeIf { ffmpeg("-display_rotation 90 -i \"${land.absolutePath}\" -c copy \"${it.absolutePath}\"") }
                    .also { land.delete() }
            },
            gen("t_noaudio.mp4", "${video("854x480", 30, 10)} -c:v libopenh264 -b:v 1M")
        )
        for (input in inputs) for ((target, preset) in listOf("mp4" to 0, "mkv" to 0, "mkv" to 3, "mov" to 1, "webm" to 1, "gif" to 0, "mp3" to 0, "m4a" to 3)) {
            val noTrack = input.name == "t_noaudio.mp4" && ConversionCapabilityManager.isAudioOnlyTarget(target)
            runCase(Case(input, target, preset, expectFail = noTrack, trim = cut, check = { out -> keptLengthProblem(out, cut, target) }))
        }
    }

    /** The container and every stream that reports a length must hold the cut, not the whole clip. */
    private fun keptLengthProblem(out: File, cut: TrimRange, target: String): String? {
        val info = FFprobeKit.getMediaInformation(out.absolutePath).mediaInformation ?: return "output can't be probed"
        val wanted = cut.durationMs / 1000.0
        val slack = if (target == "gif") 0.25 else 0.15
        // A stream that starts late plays out of sync (MKV once put the video 2 s after the audio)
        info.streams.firstNotNullOfOrNull { st ->
            st.allProperties?.optString("start_time")?.toDoubleOrNull()?.takeIf { it > 0.1 }?.let { "${st.type} starts at ${"%.2f".format(it)} s" }
        }?.let { return it }
        val lengths = listOf("container" to info.duration?.toDoubleOrNull()) +
            info.streams.map { "${it.type} stream" to it.allProperties?.optString("duration")?.toDoubleOrNull() }
        return lengths.firstNotNullOfOrNull { (what, seconds) ->
            seconds?.takeIf { abs(it - wanted) > slack }?.let { "$what is ${"%.2f".format(it)} s, wanted ${"%.2f".format(wanted)} s" }
        }
    }

    /** A minimal DDS texture; [fourCC] null writes uncompressed 32-bit BGRA with alpha. */
    private fun dds(name: String, width: Int, height: Int, fourCC: String?, dxgiFormat: Int = 0, data: ByteArray): File {
        val dx10 = fourCC == "DX10"
        val buf = ByteBuffer.allocate(128 + (if (dx10) 20 else 0) + data.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DDS ".toByteArray())
        // Header: size, flags (caps|height|width|pixelformat + linear size or pitch), height, width, pitch, depth, mips
        buf.putInt(124).putInt(0x1007 or if (fourCC != null) 0x80000 else 0x8).putInt(height).putInt(width)
            .putInt(if (fourCC != null) data.size else width * 4).putInt(0).putInt(0)
        repeat(11) { buf.putInt(0) }
        buf.putInt(32) // pixel format size
        if (fourCC != null) {
            buf.putInt(0x4).put(fourCC.toByteArray()).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0)
        } else {
            buf.putInt(0x41).putInt(0).putInt(32).putInt(0x00ff0000).putInt(0x0000ff00).putInt(0x000000ff).putInt(0xff000000.toInt())
        }
        buf.putInt(0x1000).putInt(0).putInt(0).putInt(0).putInt(0) // caps = texture
        if (dx10) buf.putInt(dxgiFormat).putInt(3).putInt(0).putInt(1).putInt(0) // 2D, one image
        buf.put(data)
        return File(root, name).apply { writeBytes(buf.array()) }
    }

    /** DXT1 blocks, each one solid colour (index 0), a different colour per block. */
    private fun dxt1Blocks(width: Int, height: Int): ByteArray {
        val blocks = (width / 4) * (height / 4)
        val buf = ByteBuffer.allocate(blocks * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(blocks) { i -> buf.putShort(((i * 2654435761L) and 0xffff).toInt().toShort()).putShort(0).putInt(0) }
        return buf.array()
    }

    /** BGRA pixels; alpha runs from 0 on the left to 255 on the right. */
    private fun bgraGradient(width: Int, height: Int): ByteArray = ByteArray(width * height * 4).also { px ->
        for (y in 0 until height) for (x in 0 until width) {
            val o = (y * width + x) * 4
            px[o] = (x * 8).toByte(); px[o + 1] = (y * 8).toByte(); px[o + 2] = 0x80.toByte()
            px[o + 3] = (x * 255 / (width - 1)).toByte()
        }
    }

    private suspend fun runCase(c: Case) {
        val label = "${c.input.name} -> ${c.target} p${c.preset}" + (if (c.res > 0) " ${c.res}p" else "") + (if (c.fps > 0) " ${c.fps}fps" else "") +
            (c.trim?.let { " trim ${it.startMs}-${it.endMs}ms" } ?: "")
        val before = outputKeys()
        var detail: String? = null
        val t0 = SystemClock.elapsedRealtime()
        val result = withTimeoutOrNull(300_000) {
            runCatching {
                MorphEngine.executeConversion(ctx, uriOf(c.input), c.target, c.input.name, c.preset, { _, _ -> }, c.res, c.fps, trim = c.trim) { detail = it }
            }
        } ?: run {
            MorphEngine.cancelCurrentConversion()
            Result.failure(IllegalStateException("timeout after 5 min"))
        }
        val ms = SystemClock.elapsedRealtime() - t0
        val created = outputs().filter { it.uri.toString() !in before }
        val out = created.firstOrNull()?.let(::localCopy)
        val problem = try {
            when {
                c.expectFail && result.isSuccess -> "should have failed"
                c.expectFail -> if (result.exceptionOrNull()?.message.isNullOrBlank()) "failed without a message" else null
                result.isFailure -> "FAILED: ${result.exceptionOrNull()?.message?.take(200)}"
                out == null || out.length() <= 0 -> "no output file"
                created.size > 1 && !(c.input.extension == "pdf" && c.target != "pdf") -> "${created.size} outputs for one conversion"
                else -> c.check?.invoke(out) ?: checkOutput(c, out)
            }
        } catch (e: Exception) {
            "check crashed: $e"
        }
        val failNote = result.exceptionOrNull()?.message?.takeIf { c.expectFail }
        record(label, problem, ms, out?.length() ?: 0, listOfNotNull(detail, failNote, mediaNote(c, out)).joinToString("; "))
        created.forEach { OutputManager.deleteOutputFile(ctx, it) }
        if (out != null && out.parentFile == root) out.delete()
    }

    private fun record(label: String, problem: String?, ms: Long, bytes: Long, note: String = "") {
        val line = "%s %6d ms %8d KB  %s%s".format(if (problem == null) "PASS" else "FAIL", ms, bytes / 1024, label,
            listOfNotNull(problem?.let { " !! $it" }, note.takeIf { it.isNotBlank() }?.let { " | $it" }).joinToString(""))
        if (problem == null) passed++ else problems += "$label: $problem"
        log(line)
    }

    private val videoTargets = setOf("mp4", "mkv", "mov", "webm", "avi", "gif")

    private fun checkOutput(c: Case, out: File): String? {
        val target = c.target
        if (target in setOf("png", "jpg", "jpeg", "webp", "bmp")) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(out.absolutePath, o)
            return if (o.outWidth > 0 && o.outHeight > 0) null else "image does not decode"
        }
        if (target == "pdf") return if (out.readBytes().copyOf(5).decodeToString() == "%PDF-") null else "not a PDF"
        if (target in setOf("txt", "epub")) return null
        val info = FFprobeKit.getMediaInformation(out.absolutePath).mediaInformation ?: return "output can't be probed"
        val src = probe(c.input)
        val v = info.streams.firstOrNull { it.type == "video" && !attached(it) }
        val audio = info.streams.filter { it.type == "audio" }
        val srcHasAudio = src?.streams?.any { it.type == "audio" } == true
        if (target in videoTargets) {
            v ?: return "no video stream"
            val w = v.width?.toInt() ?: 0
            val h = v.height?.toInt() ?: 0
            if (target != "gif" && (w % 2 != 0 || h % 2 != 0)) return "odd size ${w}x$h"
            val (dw, dh) = displaySize(v)
            val (sw, sh) = src?.streams?.firstOrNull { it.type == "video" && !attached(it) }?.let(::displaySize) ?: (0.0 to 0.0)
            if (sw > 0 && (sw > sh) != (dw > dh) && abs(sw - sh) > 1) return "orientation changed: ${sw.toInt()}x${sh.toInt()} -> ${dw.toInt()}x${dh.toInt()}"
            if (sw > 0 && c.preset != 3 && target != "gif" && abs((dw / dh) / (sw / sh) - 1) > 0.03) return "shape changed: ${"%.3f".format(sw / sh)} -> ${"%.3f".format(dw / dh)}"
            if (c.preset == 2 && c.res == 0 && maxOf(w, h) > 854 && target != "gif") return "Low is ${w}x$h (> 854)"
            if (sw > 0 && c.preset != 3 && maxOf(dw, dh) > maxOf(sw, sh) + 2) return "upscaled ${sw.toInt()}x${sh.toInt()} -> ${dw.toInt()}x${dh.toInt()}"
            if (c.res > 0 && minOf(w, h) > c.res) return "resolution ${c.res} ignored: ${w}x$h"
            if (srcHasAudio && target != "gif" && audio.isEmpty()) return "audio lost"
        } else if (ConversionCapabilityManager.isAudioOnlyTarget(target)) {
            if (v != null) return "video kept in an audio file"
            if (audio.size != 1) return "${audio.size} audio streams"
        }
        val srcDur = c.trim?.let { it.durationMs / 1000.0 } ?: src?.duration?.toDoubleOrNull() ?: 0.0
        val outDur = info.duration?.toDoubleOrNull() ?: 0.0
        if (srcDur > 0 && outDur > 0 && abs(srcDur - outDur) > maxOf(0.5, srcDur * 0.1)) return "duration ${"%.2f".format(srcDur)} s -> ${"%.2f".format(outDur)} s"
        if (target in videoTargets && target != "gif" && v != null) frameProblem(out, v, info, if (c.fps == 0 && c.trim == null) frameCount(c.input) else -1)?.let { return it }
        return decodeProblem(out, target in videoTargets)
    }

    /**
     * Every frame must decode: vp9_mediacodec wrote files whose last 30-60 frames did not, which
     * an exit code or a 30-frame decode never noticed. Tolerance: 2% or 3 frames (CFR rounding).
     */
    private val frameCache = mutableMapOf<String, Int>()

    private fun frameCount(f: File, cache: Boolean = true): Int {
        if (cache) frameCache[f.absolutePath]?.let { return it }
        val s = FFprobeKit.execute("-v error -count_frames -select_streams v:0 -show_entries stream=nb_read_frames -of csv=p=0 \"${f.absolutePath}\"")
        val n = s.output?.trim()?.lines()?.lastOrNull()?.trim()?.toIntOrNull() ?: -1
        if (cache) frameCache[f.absolutePath] = n
        return n
    }

    /** [sourceFrames] >= 0: a variable-rate source keeps its own frames, so never expect more than it has. */
    private fun frameProblem(out: File, v: StreamInformation, info: MediaInformation, sourceFrames: Int): String? {
        val rate = v.averageFrameRate?.split('/')?.let { p ->
            val n = p.getOrNull(0)?.toDoubleOrNull() ?: 0.0
            val d = p.getOrNull(1)?.toDoubleOrNull() ?: 1.0
            if (d > 0) n / d else 0.0
        } ?: 0.0
        val seconds = v.allProperties?.optString("duration")?.toDoubleOrNull() ?: info.duration?.toDoubleOrNull() ?: 0.0
        val expected = if (sourceFrames > 0) minOf(rate * seconds, sourceFrames.toDouble()) else rate * seconds
        if (expected < 1) return null
        val decoded = frameCount(out, cache = false) // outputs reuse names: never cache them
        return if (decoded < expected - maxOf(3.0, expected * 0.02)) "decoded $decoded of ~${expected.toInt()} frames" else null
    }

    /** Null when the first 30 frames (video) or 2 s (audio) really decode. */
    private fun decodeProblem(out: File, video: Boolean): String? {
        val s = FFmpegKit.execute("-v error -i \"${out.absolutePath}\" ${if (video) "-frames:v 30" else "-t 2"} -f null -")
        return if (ReturnCode.isSuccess(s.returnCode)) null else "does not decode: " + (s.allLogsAsString ?: "").takeLast(160).replace('\n', ' ')
    }

    private fun mediaNote(c: Case, out: File?): String? {
        if (out == null || c.target !in videoTargets && !ConversionCapabilityManager.isAudioOnlyTarget(c.target)) return null
        val info = runCatching { FFprobeKit.getMediaInformation(out.absolutePath).mediaInformation }.getOrNull() ?: return null
        val v = info.streams.firstOrNull { it.type == "video" && !attached(it) }
        val a = info.streams.firstOrNull { it.type == "audio" }
        val srcA = probe(c.input)?.streams?.filter { it.type == "audio" }.orEmpty()
        val copyExpected = MorphEngine.shouldCopyAudio(c.target, c.preset, srcA.map { it.codec ?: "" }, srcA.singleOrNull()?.bitrate?.toLongOrNull())
        return listOfNotNull(
            v?.let { "${it.codec} ${it.width}x${it.height}" },
            a?.let { "${it.codec} ${(it.bitrate?.toLongOrNull() ?: 0) / 1000}k" + if (copyExpected) " (kept)" else "" }
        ).joinToString(", ")
    }

    // ---------------------------------------------------------------- helpers

    private fun probe(f: File): MediaInformation? = probeCache.getOrPut(f.absolutePath) {
        runCatching { FFprobeKit.getMediaInformation(f.absolutePath).mediaInformation }.getOrNull()
    }

    private fun attached(s: StreamInformation) = s.allProperties?.optJSONObject("disposition")?.optInt("attached_pic", 0) == 1

    /** Width/height as shown: sample aspect ratio applied, then the display rotation. */
    private fun displaySize(s: StreamInformation): Pair<Double, Double> {
        val sar = s.sampleAspectRatio?.split(':')?.let { p ->
            val n = p.getOrNull(0)?.toDoubleOrNull()
            val d = p.getOrNull(1)?.toDoubleOrNull()
            if (n != null && d != null && n > 0 && d > 0) n / d else null
        } ?: 1.0
        val w = (s.width ?: 0) * sar
        val h = (s.height ?: 0).toDouble()
        val sides = s.allProperties?.optJSONArray("side_data_list")
        val rotation = (0 until (sides?.length() ?: 0)).firstNotNullOfOrNull { i -> sides?.optJSONObject(i)?.takeIf { it.has("rotation") }?.optInt("rotation") } ?: 0
        return if (abs(rotation) % 180 == 90) h to w else w to h
    }

    private fun uriOf(f: File): Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.provider", f)

    private fun outputs(): List<MorphOutputFile> = OutputManager.listOutputFiles(ctx)

    private fun outputKeys(): Set<String> = outputs().map { it.uri.toString() }.toSet()

    /** SAF outputs have no File: copy them next to the inputs so they can be probed. */
    private fun localCopy(item: MorphOutputFile): File? = item.file ?: runCatching {
        File(root, "out_${System.nanoTime()}.${item.extension}").also { dst ->
            ctx.contentResolver.openInputStream(item.uri)!!.use { input -> dst.outputStream().use { input.copyTo(it) } }
        }
    }.getOrNull()

    private fun openFds() = File("/proc/self/fd").list()?.size ?: -1

    /**
     * The 1080p HEVC source, encoded once: libkvazaar aborts the process (pthread_mutex_destroy on a
     * destroyed mutex) when a second kvazaar encoder closes. Morph itself never encodes with kvazaar.
     */
    private fun hevcSource(): File? = File(root, "v_hevc_1080.mp4").takeIf { it.length() > 0 }
        ?: gen("v_hevc_1080.mp4", "${video("1920x1080", 30, 6)} ${tone(6)} -map 0:v -map 1:a -c:v libkvazaar -kvazaar-params preset=ultrafast -b:v 8M -tag:v hvc1 -c:a aac -ac 2 -b:a 320k")

    /**
     * Encoders other phones end up on but this one never picks by itself (its hardware VP9 and
     * x264-native win): Morph's exact FFmpeg commands for VP8, libopenh264 and h264_mediacodec.
     */
    private fun encoderPaths() {
        log("--- encoder paths")
        val sources = listOfNotNull(File(root, "v_h264_aac.mp4"), File(root, "v_portrait.mp4"), hevcSource()).filter { it.length() > 0 }
        val plan = listOf("webm" to "libvpx", "mp4" to "libopenh264", "mkv" to "libopenh264", "mov" to "libopenh264", "mp4" to "h264_mediacodec")
        for (src in sources) for ((target, encoder) in plan) for (preset in 0..2) {
            if (encoder == "h264_mediacodec" && preset > 0) continue
            val rotation = probe(src)?.streams?.firstOrNull { it.type == "video" }?.let { st ->
                val sides = st.allProperties?.optJSONArray("side_data_list")
                (0 until (sides?.length() ?: 0)).firstNotNullOfOrNull { i -> sides?.optJSONObject(i)?.takeIf { it.has("rotation") }?.optInt("rotation") }
            } ?: 0
            val out = File(root, "path_${System.nanoTime()}.$target")
            val audio = probe(src)?.streams?.filter { it.type == "audio" }.orEmpty()
            val copy = MorphEngine.shouldCopyAudio(target, preset, audio.map { it.codec ?: "" }, audio.singleOrNull()?.bitrate?.toLongOrNull())
            val cmd = MorphEngine.buildFFmpegCommand(src.absolutePath, out, src.extension, target, preset, 4_000_000L, abs(rotation), 0, 0, encoder, copy)
            val t0 = SystemClock.elapsedRealtime()
            val session = FFmpegKit.execute(cmd)
            val ms = SystemClock.elapsedRealtime() - t0
            val c = Case(src, target, preset)
            val problem = if (!ReturnCode.isSuccess(session.returnCode)) "FAILED: " + (session.allLogsAsString ?: "").takeLast(200).replace('\n', ' ')
                else runCatching { checkOutput(c, out) }.getOrElse { "check crashed: $it" }
            record("[$encoder] ${src.name} -> $target p$preset", problem, ms, out.length(), mediaNote(c, out) ?: "")
            out.delete()
        }
    }

    private fun writePdf(file: File, pages: Int, scanPage: Boolean) {
        val doc = PdfDocument()
        val paint = Paint().apply { textSize = 18f }
        // A "scanned" page: a 150 DPI camera-like picture (pattern + sensor noise), what compressPdf shrinks
        val scan = if (scanPage && gen("scan.png", "-f lavfi -i testsrc2=size=1240x1754:rate=1:duration=1 -vf noise=alls=12:allf=t -frames:v 1") != null) {
            BitmapFactory.decodeFile(File(root, "scan.png").absolutePath)
        } else null
        repeat(pages) { i ->
            val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, i + 1).create())
            if (scan != null && i == 0) page.canvas.drawBitmap(scan, null, android.graphics.Rect(0, 0, 595, 842), null)
            repeat(30) { line -> page.canvas.drawText("Halaman ${i + 1}, baris ${line + 1}: Morph stress test", 40f, 60f + line * 24, paint) }
            doc.finishPage(page)
        }
        file.outputStream().use { doc.writeTo(it) }
        doc.close()
        scan?.recycle()
    }

    private fun png(w: Int, h: Int, noise: Boolean, seed: Int = 0): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (noise) {
            val r = Random(seed)
            bmp.setPixels(IntArray(w * h) { r.nextInt() or 0xFF000000.toInt() }, 0, w, 0, 0, w, h)
        } else {
            bmp.eraseColor(Color.rgb(200, 60, 30))
        }
        return java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray().also { bmp.recycle() }
    }

    /** Every chapter parses as XML on Android's own parser, and the text holds [markers]. */
    private fun epubProblem(out: File, markers: List<String>): String? {
        java.util.zip.ZipFile(out).use { zip ->
            for (e in zip.entries()) {
                if (!e.name.endsWith(".xhtml")) continue
                try {
                    zip.getInputStream(e).use { s ->
                        val p = android.util.Xml.newPullParser().apply { setInput(s, "UTF-8") }
                        while (p.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) { }
                    }
                } catch (x: Exception) {
                    return "${e.name} is not well-formed: ${x.message}"
                }
            }
        }
        val text = runCatching { EpubParser.parseEpubToText(out) }.getOrElse { return "unreadable EPUB: ${it.message}" }
        return markers.firstOrNull { it !in text }?.let { "\"$it\" missing" }
    }

    /** Every chapter title is a navigation entry (toc.ncx), not just somewhere in the text: a heading that degraded into a paragraph fails. */
    private fun navProblem(out: File, titles: List<String>): String? {
        val ncx = java.util.zip.ZipFile(out).use { z -> z.getInputStream(z.getEntry("OEBPS/toc.ncx")).readBytes().toString(Charsets.UTF_8) }
        return titles.firstOrNull { "<text>$it</text>" !in ncx }?.let { "\"$it\" is not in toc.ncx" }
    }

    /** Reads page 1 through Pdfium.pageChars and compares the font size of the char where each text starts. */
    private fun pdfSizeProblem(file: File, vararg expected: Pair<String, Float>): String? {
        val chars = synchronized(Pdfium) {
            val doc = Pdfium.open(file.absolutePath)
            if (Pdfium.isOpenError(doc)) return "Pdfium.open failed: $doc"
            try { Pdfium.pageChars(doc, 0) } finally { Pdfium.close(doc) }
        } ?: return "page 1 did not load"
        val text = String(CharArray((chars.size - 2) / 7) { chars[2 + it * 7].toInt().toChar() })
        for ((needle, size) in expected) {
            val at = text.indexOf(needle)
            if (at < 0) return "\"$needle\" not found in the page text"
            val got = chars[2 + at * 7 + 5]
            if (Math.abs(got - size) > 1f) return "\"$needle\" has font size $got, expected $size"
        }
        return null
    }

    /** Hand-written PDF: Helvetica (base 14), "/F1 1 Tf" and the real size in the text matrix. */
    private fun writeMatrixPdf(file: File) {
        val content = StringBuilder()
        var y = 780f
        for (chapter in listOf("Satu", "Dua")) {
            content.append("BT /F1 1 Tf 24 0 0 24 50 $y Tm (Bab $chapter) Tj ET\n")
            y -= 36f
            for (n in 1..3) {
                content.append("BT /F1 1 Tf 11 0 0 11 50 $y Tm (Isi bab ${chapter.lowercase()} baris $n berisi teks biasa.) Tj ET\n")
                y -= 14.5f
            }
            y -= 40f
        }
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 5 0 R /Resources << /Font << /F1 4 0 R >> >> >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Length ${content.length} >>\nstream\n${content}endstream"
        )
        val pdf = StringBuilder("%PDF-1.4\n")
        val offsets = objects.mapIndexed { i, body ->
            pdf.length.also { pdf.append("${i + 1} 0 obj\n$body\nendobj\n") }
        }
        val xref = pdf.length
        pdf.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { pdf.append("%010d 00000 n \n".format(it)) }
        pdf.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        file.writeBytes(pdf.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private class PicturesPdfSpec(val jpegA: ByteArray, val jpegB: ByteArray, val jpegD: ByteArray)

    private fun solidJpeg(w: Int, h: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        return java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray().also { bmp.recycle() }
    }

    private fun pdfStream(dictEntries: String, data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("<< $dictEntries /Length ${data.size} >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
        out.write(data)
        out.write("\nendstream".toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    private fun writePdfObjects(file: File, objects: List<ByteArray>) {
        val out = java.io.ByteArrayOutputStream()
        fun ascii(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        ascii("%PDF-1.4\n")
        val offsets = objects.mapIndexed { i, body ->
            out.size().also {
                ascii("${i + 1} 0 obj\n")
                out.write(body)
                ascii("\nendobj\n")
            }
        }
        val xref = out.size()
        ascii("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { ascii("%010d 00000 n \n".format(it)) }
        ascii("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        file.writeBytes(out.toByteArray())
    }

    /** Hand-written 4-page PDF for PBI 6.8: (a) RGB JPEG copy, (b) JPEG+SMask, (c) /Rotate 90, (d) Form XObject. */
    private fun writePicturesPdf(file: File): PicturesPdfSpec {
        val jpegA = solidJpeg(120, 90, Color.rgb(210, 50, 40))
        val jpegB = solidJpeg(100, 80, Color.rgb(20, 60, 220))
        val jpegC = solidJpeg(160, 80, Color.rgb(30, 180, 50))
        val jpegD = solidJpeg(130, 95, Color.rgb(180, 140, 20))
        val smaskB = ByteArray(100 * 80) { idx -> if (idx % 100 < 50) 0 else 255.toByte() }

        val c1 = "BT /F1 1 Tf 11 0 0 11 50 720 Tm (Teks atas halaman satu) Tj ET\n" +
            "q 120 0 0 90 50 560 cm /ImA Do Q\n" +
            "BT /F1 1 Tf 11 0 0 11 50 480 Tm (Teks bawah halaman satu) Tj ET\n"
        val c2 = "BT /F1 1 Tf 11 0 0 11 50 720 Tm (Teks halaman dua) Tj ET\n" +
            "q 100 0 0 80 50 580 cm /ImB Do Q\n"
        val c3 = "BT /F1 1 Tf 11 0 0 11 50 750 Tm (Teks halaman tiga) Tj ET\n" +
            "q 240 0 0 120 50 580 cm /ImC Do Q\n"
        val formContent = "q 130 0 0 95 0 0 cm /ImD Do Q\n"
        val c4 = "BT /F1 1 Tf 11 0 0 11 50 720 Tm (Teks atas form) Tj ET\n" +
            "q 1 0 0 1 50 500 cm /Fm1 Do Q\n" +
            "BT /F1 1 Tf 11 0 0 11 50 420 Tm (Teks bawah form) Tj ET\n"

        // Object numbering: 1 Catalog, 2 Pages, 3 Font, 4..7 Pages, 8..11 Page contents, 12..17 XObjects
        val objs = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.ISO_8859_1),
            "<< /Type /Pages /Kids [4 0 R 5 0 R 6 0 R 7 0 R] /Count 4 >>".toByteArray(Charsets.ISO_8859_1),
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>".toByteArray(Charsets.ISO_8859_1),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 8 0 R /Resources << /Font << /F1 3 0 R >> /XObject << /ImA 12 0 R >> >> >>".toByteArray(Charsets.ISO_8859_1),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 9 0 R /Resources << /Font << /F1 3 0 R >> /XObject << /ImB 14 0 R >> >> >>".toByteArray(Charsets.ISO_8859_1),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Rotate 90 /Contents 10 0 R /Resources << /Font << /F1 3 0 R >> /XObject << /ImC 15 0 R >> >> >>".toByteArray(Charsets.ISO_8859_1),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 11 0 R /Resources << /Font << /F1 3 0 R >> /XObject << /Fm1 17 0 R >> >> >>".toByteArray(Charsets.ISO_8859_1),
            pdfStream("", c1.toByteArray(Charsets.ISO_8859_1)),
            pdfStream("", c2.toByteArray(Charsets.ISO_8859_1)),
            pdfStream("", c3.toByteArray(Charsets.ISO_8859_1)),
            pdfStream("", c4.toByteArray(Charsets.ISO_8859_1)),
            pdfStream("/Type /XObject /Subtype /Image /Width 120 /Height 90 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode", jpegA),
            pdfStream("/Type /XObject /Subtype /Image /Width 100 /Height 80 /ColorSpace /DeviceGray /BitsPerComponent 8", smaskB),
            pdfStream("/Type /XObject /Subtype /Image /Width 100 /Height 80 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /SMask 13 0 R", jpegB),
            pdfStream("/Type /XObject /Subtype /Image /Width 160 /Height 80 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode", jpegC),
            pdfStream("/Type /XObject /Subtype /Image /Width 130 /Height 95 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode", jpegD),
            pdfStream("/Type /XObject /Subtype /Form /BBox [0 0 200 150] /Resources << /XObject << /ImD 16 0 R >> >>", formContent.toByteArray(Charsets.ISO_8859_1))
        )
        writePdfObjects(file, objs)
        return PicturesPdfSpec(jpegA, jpegB, jpegD)
    }

    private fun scanEpubProblem(out: File): String? {
        java.util.zip.ZipFile(out).use { zip ->
            val images = mutableListOf<String>()
            for (e in zip.entries()) {
                if (e.name.endsWith(".xhtml")) {
                    try {
                        zip.getInputStream(e).use { s ->
                            val p = android.util.Xml.newPullParser().apply { setInput(s, "UTF-8") }
                            while (p.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) { }
                        }
                    } catch (x: Exception) {
                        return "${e.name} is not well-formed: ${x.message}"
                    }
                }
                if (e.name.startsWith("OEBPS/images/") && !e.isDirectory) {
                    val bytes = zip.getInputStream(e).readBytes()
                    if (bytes.isEmpty()) return "${e.name} is empty"
                    images += e.name.removePrefix("OEBPS/")
                }
            }
            if (images.size != 1) return "expected 1 scan image, got ${images.size}"
            val ch = zip.getInputStream(zip.getEntry("OEBPS/chapter_1.xhtml")).readBytes().toString(Charsets.UTF_8)
            if ("<img src=\"${images[0]}\"" !in ch) return "chapter_1.xhtml missing <img src=\"${images[0]}\""
            val opf = zip.getInputStream(zip.getEntry("OEBPS/content.opf")).readBytes().toString(Charsets.UTF_8)
            if (images[0] !in opf) return "content.opf missing ${images[0]}"
        }
        return null
    }

    private fun picturesEpubProblem(out: File, spec: PicturesPdfSpec): String? {
        val markers = listOf(
            "Teks atas halaman satu", "Teks bawah halaman satu",
            "Teks halaman dua", "Teks halaman tiga",
            "Teks atas form", "Teks bawah form"
        )
        epubProblem(out, markers)?.let { return it }
        java.util.zip.ZipFile(out).use { zip ->
            val imgs = zip.entries().asSequence()
                .filter { it.name.startsWith("OEBPS/images/") && !it.isDirectory }
                .associate { it.name.removePrefix("OEBPS/") to zip.getInputStream(it).readBytes() }
            if (imgs.size != 4) return "expected 4 images, got ${imgs.size}"
            val ch = zip.getInputStream(zip.getEntry("OEBPS/chapter_1.xhtml")).readBytes().toString(Charsets.UTF_8)
            val srcs = Regex("<img src=\"([^\"]+)\"").findAll(ch).map { it.groupValues[1] }.toList()
            if (srcs.size != 4) return "expected 4 <img> tags, got ${srcs.size}"

            val aPos = ch.indexOf("Teks atas halaman satu")
            val bPos = ch.indexOf("Teks bawah halaman satu")
            val img1Pos = ch.indexOf(srcs[0])
            if (!(aPos < img1Pos && img1Pos < bPos)) return "page 1 image out of reading order"
            if (!imgs.getValue(srcs[0]).contentEquals(spec.jpegA)) return "page 1 JPEG was re-encoded"

            val rawB = imgs.getValue(srcs[1])
            if (rawB.contentEquals(spec.jpegB)) return "page 2 SMask JPEG was copied raw"
            val bmpB = BitmapFactory.decodeByteArray(rawB, 0, rawB.size) ?: return "page 2 image failed to decode"
            try {
                val left = bmpB.getPixel(bmpB.width / 4, bmpB.height / 2)
                val right = bmpB.getPixel(3 * bmpB.width / 4, bmpB.height / 2)
                if (Color.red(left) <= 235 || Color.green(left) <= 235 || Color.blue(left) <= 235) {
                    return "page 2 masked pixel not white: ${Integer.toHexString(left)}"
                }
                if (Color.blue(right) <= 150 || Color.red(right) >= 80) {
                    return "page 2 unmasked pixel not blue: ${Integer.toHexString(right)}"
                }
            } finally {
                bmpB.recycle()
            }

            val rawC = imgs.getValue(srcs[2])
            val bmpC = BitmapFactory.decodeByteArray(rawC, 0, rawC.size) ?: return "page 3 rotated image failed to decode"
            try {
                if (bmpC.height <= bmpC.width) return "page 3 /Rotate 90 image not portrait: ${bmpC.width}x${bmpC.height}"
                val mid = bmpC.getPixel(bmpC.width / 2, bmpC.height / 2)
                if (Color.green(mid) <= 140 || Color.red(mid) >= 80) {
                    return "page 3 rotated pixel not green: ${Integer.toHexString(mid)}"
                }
            } finally {
                bmpC.recycle()
            }

            val dTop = ch.indexOf("Teks atas form")
            val dBot = ch.indexOf("Teks bawah form")
            val img4Pos = ch.indexOf(srcs[3])
            if (!(dTop < img4Pos && img4Pos < dBot)) return "page 4 form image out of reading order"
            if (!imgs.getValue(srcs[3]).contentEquals(spec.jpegD)) return "page 4 form JPEG was not copied raw"
        }
        return null
    }

    private fun writeTablesPdf(file: File) {
        val doc = PdfDocument()
        val body = Paint().apply { textSize = 11f; color = Color.BLACK }
        val bold = Paint().apply { textSize = 11f; color = Color.BLACK; typeface = Typeface.DEFAULT_BOLD }
        val linePaint = Paint().apply { color = Color.BLACK; strokeWidth = 1f; style = Paint.Style.STROKE }
        val xs = floatArrayOf(50f, 170f, 290f, 410f)
        val ys = floatArrayOf(120f, 160f, 200f, 240f)

        fun drawCells(canvas: Canvas, rows: List<List<String>>) {
            for (r in rows.indices) {
                val p = if (r == 0) bold else body
                val y = ys[r] + 25f
                for (c in rows[r].indices) {
                    canvas.drawText(rows[r][c], xs[c] + 12f, y, p)
                }
            }
        }

        val p1 = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
        p1.canvas.drawText("Paragraf pembuka tabel.", 50f, 80f, body)
        for (y in ys) p1.canvas.drawLine(xs.first(), y, xs.last(), y, linePaint)
        for (x in xs) p1.canvas.drawLine(x, ys.first(), x, ys.last(), linePaint)
        drawCells(p1.canvas, listOf(listOf("Kol1", "Kol2", "Kol3"), listOf("a", "b", "c"), listOf("d", "e", "f")))
        p1.canvas.drawText("Paragraf penutup tabel.", 50f, 280f, body)
        doc.finishPage(p1)

        val p2 = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 2).create())
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                p2.canvas.drawRect(xs[c], ys[r], xs[c + 1], ys[r + 1], linePaint)
            }
        }
        drawCells(p2.canvas, listOf(listOf("H1", "H2", "H3"), listOf("a", "b", "c"), listOf("x", "y", "z")))
        doc.finishPage(p2)

        file.outputStream().use { doc.writeTo(it) }
        doc.close()
    }

    private fun tablesEpubProblem(out: File): String? {
        epubProblem(out, listOf("Paragraf pembuka tabel.", "Paragraf penutup tabel.", "Kol1", "d", "f", "H1", "x", "z"))?.let { return it }
        java.util.zip.ZipFile(out).use { zip ->
            val xhtml = zip.entries().asSequence()
                .filter { it.name.endsWith(".xhtml") }
                .joinToString("\n") { zip.getInputStream(it).readBytes().toString(Charsets.UTF_8) }
            val tables = Regex("<table>").findAll(xhtml).count()
            val rows = Regex("<tr>").findAll(xhtml).count()
            if (tables != 2) return "expected 2 <table>, got $tables"
            if (rows != 6) return "expected 6 <tr>, got $rows"
            if ("<td>a</td><td>b</td><td>c</td>" !in xhtml) return "missing a|b|c row in XHTML"
            if ("<td>d</td><td>e</td><td>f</td>" !in xhtml) return "missing d|e|f row in XHTML"
            if ("<td>x</td><td>y</td><td>z</td>" !in xhtml) return "missing x|y|z row in XHTML"
        }
        return null
    }

    private fun tablesTxtProblem(t: String): String? {
        if ("Paragraf pembuka tabel." !in t || "Paragraf penutup tabel." !in t) return "missing surrounding paragraphs"
        val abcCount = Regex("a \\| b \\| c").findAll(t).count()
        if (abcCount != 2) return "expected 'a | b | c' twice, got $abcCount"
        if ("d | e | f" !in t) return "missing 'd | e | f'"
        if ("x | y | z" !in t) return "missing 'x | y | z'"
        return null
    }

    private fun writeTables610Pdf(file: File) {
        val doc = PdfDocument()
        val body = Paint().apply { textSize = 11f; color = Color.BLACK }
        val bold = Paint().apply { textSize = 11f; color = Color.BLACK; typeface = Typeface.DEFAULT_BOLD }
        val small = Paint().apply { textSize = 9.5f; color = Color.BLACK }
        val linePaint = Paint().apply { color = Color.BLACK; strokeWidth = 1f; style = Paint.Style.STROKE }

        // Page 1: borderless aligned 4x3 table between intro and outro
        val p1 = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
        p1.canvas.drawText("Pengantar tabel tanpa garis.", 50f, 70f, body)
        val bx = floatArrayOf(50f, 200f, 320f)
        val borderlessRows = listOf(
            listOf("Produk", "Stok", "Harga"),
            listOf("Buku", "10", "50000"),
            listOf("Pena", "25", "5000"),
            listOf("Tas", "8", "120000")
        )
        borderlessRows.forEachIndexed { r, row ->
            val p = if (r == 0) bold else body
            val y = 120f + r * 22f
            row.forEachIndexed { c, s -> p1.canvas.drawText(s, bx[c], y, p) }
        }
        p1.canvas.drawText("Penutup tabel tanpa garis.", 50f, 250f, body)
        doc.finishPage(p1)

        // Pages 2..4: ruled 3-column table spanning 3 pages with repeated header and page numbers
        val xs = floatArrayOf(50f, 170f, 290f, 410f)
        val ys = floatArrayOf(120f, 160f, 200f, 240f, 280f)
        for (pg in 0 until 3) {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, pg + 2).create())
            for (y in ys) page.canvas.drawLine(xs.first(), y, xs.last(), y, linePaint)
            for (x in xs) page.canvas.drawLine(x, ys.first(), x, ys.last(), linePaint)
            val rows = listOf(listOf("No", "Nama", "Nilai")) + (1..3).map { k ->
                val idx = pg * 3 + k
                listOf("$idx", "r$idx", "${idx * 10}")
            }
            rows.forEachIndexed { r, row ->
                val p = if (r == 0) bold else body
                val y = ys[r] + 25f
                row.forEachIndexed { c, s -> page.canvas.drawText(s, xs[c] + 12f, y, p) }
            }
            page.canvas.drawText("${pg + 2}", 290f, 815f, body)
            doc.finishPage(page)
        }

        // Page 5: two-column prose article
        val p5 = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 5).create())
        for (r in 0 until 30) {
            val y = 80f + r * 16f
            p5.canvas.drawText("Kolom kiri artikel baris ${r.toString().padStart(2, '0')} panjang sekali.", 40f, y, small)
            p5.canvas.drawText("Kolom kanan artikel baris ${r.toString().padStart(2, '0')} panjang juga.", 310f, y, small)
        }
        p5.canvas.drawText("5", 290f, 815f, body)
        doc.finishPage(p5)

        file.outputStream().use { doc.writeTo(it) }
        doc.close()
    }

    private fun tables610EpubProblem(out: File): String? {
        val markers = listOf(
            "Pengantar tabel tanpa garis.", "Penutup tabel tanpa garis.",
            "Buku", "120000", "r1", "r9",
            "Kolom kiri artikel baris 00", "Kolom kanan artikel baris 29"
        )
        epubProblem(out, markers)?.let { return it }
        java.util.zip.ZipFile(out).use { zip ->
            val xhtml = zip.entries().asSequence()
                .filter { it.name.endsWith(".xhtml") }
                .joinToString("\n") { zip.getInputStream(it).readBytes().toString(Charsets.UTF_8) }
            val tableMatches = Regex("<table>(.*?)</table>", RegexOption.DOT_MATCHES_ALL).findAll(xhtml).toList()
            if (tableMatches.size != 2) return "expected 2 <table>, got ${tableMatches.size}"
            if ("<td>Buku</td><td>10</td><td>50000</td>" !in tableMatches[0].value) return "borderless row missing"
            val rows2 = Regex("<tr>").findAll(tableMatches[1].value).count()
            if (rows2 != 10) return "expected 10 <tr> in merged 3-page table, got $rows2"
            val hdrCount = Regex("<t[hd]>(?:<b>)?No(?:</b>)?</t[hd]>").findAll(tableMatches[1].value).count()
            if (hdrCount != 1) return "expected repeated header once, got $hdrCount"
        }
        return null
    }

    private fun tables610TxtProblem(t: String): String? {
        if ("Buku | 10 | 50000" !in t) return "missing borderless row in TXT"
        if (Regex("No \\| Nama \\| Nilai").findAll(t).count() != 1) return "repeated header not collapsed in TXT"
        for (k in 1..9) if ("$k | r$k | ${k * 10}" !in t) return "missing r$k in TXT"
        if (t.lines().any { "Kolom kiri artikel" in it && "|" in it }) return "two-column prose turned into table"
        return null
    }

    private fun writeDiagramPdf(file: File) {
        val doc = PdfDocument()
        val body = Paint().apply { textSize = 11f; color = Color.BLACK }
        val small = Paint().apply { textSize = 9.5f; color = Color.BLACK }
        val axisPaint = Paint().apply { color = Color.BLACK; strokeWidth = 1.5f; style = Paint.Style.STROKE }
        fun fillPaint(rgb: Int) = Paint().apply { color = rgb; style = Paint.Style.FILL }

        val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
        val c = page.canvas
        c.drawText("Laporan visual kuartal ini.", 50f, 70f, body)

        // Bar chart: axes + 4 colored filled bars + short axis labels
        c.drawLine(110f, 120f, 110f, 270f, axisPaint)
        c.drawLine(110f, 270f, 350f, 270f, axisPaint)
        c.drawRect(130f, 210f, 165f, 270f, fillPaint(Color.rgb(45, 114, 210)))
        c.drawRect(185f, 160f, 220f, 270f, fillPaint(Color.rgb(46, 160, 67)))
        c.drawRect(240f, 180f, 275f, 270f, fillPaint(Color.rgb(219, 132, 33)))
        c.drawRect(295f, 140f, 330f, 270f, fillPaint(Color.rgb(207, 60, 60)))
        c.drawText("100", 84f, 128f, small)
        c.drawText("50", 90f, 198f, small)
        c.drawText("0", 95f, 270f, small)
        c.drawText("Q1", 140f, 283f, small)
        c.drawText("Q2", 195f, 283f, small)
        c.drawText("Q3", 250f, 283f, small)
        c.drawText("Q4", 305f, 283f, small)
        c.drawText("Gambar 1. Penjualan kuartalan.", 50f, 315f, body)

        // Pie chart: 3 colored filled arc wedges
        val pie = RectF(140f, 380f, 300f, 540f)
        c.drawArc(pie, 0f, 150f, true, fillPaint(Color.rgb(45, 114, 210)))
        c.drawArc(pie, 150f, 120f, true, fillPaint(Color.rgb(46, 160, 67)))
        c.drawArc(pie, 270f, 90f, true, fillPaint(Color.rgb(219, 132, 33)))
        c.drawText("Figure 2. Pangsa pasar.", 50f, 575f, body)

        doc.finishPage(page)
        file.outputStream().use { doc.writeTo(it) }
        doc.close()
    }

    private fun diagramEpubProblem(out: File): String? {
        val markers = listOf("Laporan visual kuartal ini.", "Gambar 1. Penjualan kuartalan.", "Figure 2. Pangsa pasar.")
        epubProblem(out, markers)?.let { return it }
        java.util.zip.ZipFile(out).use { zip ->
            val imgs = zip.entries().asSequence()
                .filter { it.name.startsWith("OEBPS/images/") && !it.isDirectory }
                .associate { it.name.removePrefix("OEBPS/") to zip.getInputStream(it).readBytes() }
            if (imgs.size != 2) return "expected 2 diagram PNGs, got ${imgs.size}"
            if (imgs.keys.any { !it.endsWith(".png") }) return "diagram image not PNG: ${imgs.keys}"
            if (imgs.values.any { it.size < 8 || it[0] != 0x89.toByte() || it[1] != 0x50.toByte() }) return "invalid PNG header"
            val ch = zip.getInputStream(zip.getEntry("OEBPS/chapter_1.xhtml")).readBytes().toString(Charsets.UTF_8)
            val srcs = Regex("<img src=\"([^\"]+)\"").findAll(ch).map { it.groupValues[1] }.toList()
            if (srcs.size != 2) return "expected 2 <img> tags, got ${srcs.size}"
            val introPos = ch.indexOf("Laporan visual kuartal ini.")
            val img1Pos = ch.indexOf(srcs[0])
            val cap1Pos = ch.indexOf("Gambar 1. Penjualan kuartalan.")
            val img2Pos = ch.indexOf(srcs[1])
            val cap2Pos = ch.indexOf("Figure 2. Pangsa pasar.")
            if (!(introPos < img1Pos && img1Pos < cap1Pos && cap1Pos < img2Pos && img2Pos < cap2Pos)) {
                return "diagrams/captions out of order"
            }
            for (lbl in listOf("Q1", "Q2", "Q3", "Q4")) {
                if (lbl in ch) return "axis label $lbl leaked into EPUB XHTML"
            }
        }
        return null
    }

    private fun diagramTxtProblem(t: String): String? {
        for (m in listOf("Laporan visual kuartal ini.", "Gambar 1. Penjualan kuartalan.", "Figure 2. Pangsa pasar.", "Q1", "Q2", "Q3", "Q4")) {
            if (m !in t) return "missing \"$m\" in diagram TXT"
        }
        return null
    }

    private fun writeDocx(file: File, body: String, images: List<ByteArray> = emptyList(), prolog: String = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>") {
        val w = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        val pkg = "http://schemas.openxmlformats.org/package/2006/relationships"
        val ns = "xmlns:w=\"$w\" xmlns:r=\"$rel\" xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\"" +
            " xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"" +
            " xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\" xmlns:wps=\"http://schemas.microsoft.com/office/word/2010/wordprocessingShape\"" +
            " xmlns:v=\"urn:schemas-microsoft-com:vml\""
        ZipOutputStream(file.outputStream()).use { zip ->
            fun putBytes(name: String, data: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() }
            fun putText(name: String, text: String) = putBytes(name, text.toByteArray())
            putText("[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>")
            putText("_rels/.rels", "<Relationships xmlns=\"$pkg\"><Relationship Id=\"rId1\" Type=\"$rel/officeDocument\" Target=\"word/document.xml\"/></Relationships>")
            putText("word/document.xml", "$prolog<w:document $ns><w:body>$body<w:sectPr/></w:body></w:document>")
            putText("word/_rels/document.xml.rels", "<Relationships xmlns=\"$pkg\">" +
                "<Relationship Id=\"rIdStyles\" Type=\"$rel/styles\" Target=\"styles.xml\"/>" +
                "<Relationship Id=\"rIdNum\" Type=\"$rel/numbering\" Target=\"numbering.xml\"/>" +
                "<Relationship Id=\"rIdFn\" Type=\"$rel/footnotes\" Target=\"footnotes.xml\"/>" +
                "<Relationship Id=\"rIdLink\" Type=\"$rel/hyperlink\" Target=\"https://example.com\" TargetMode=\"External\"/>" +
                images.indices.joinToString("") { "<Relationship Id=\"rIdImg${it + 1}\" Type=\"$rel/image\" Target=\"media/image${it + 1}.png\"/>" } +
                "</Relationships>")
            putText("word/styles.xml", "<w:styles xmlns:w=\"$w\">" +
                "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>" +
                "<w:style w:type=\"paragraph\" w:styleId=\"TOC1\"><w:name w:val=\"toc 1\"/></w:style></w:styles>")
            putText("word/numbering.xml", "<w:numbering xmlns:w=\"$w\"><w:abstractNum w:abstractNumId=\"0\"><w:lvl w:ilvl=\"0\"><w:numFmt w:val=\"bullet\"/></w:lvl></w:abstractNum>" +
                "<w:num w:numId=\"1\"><w:abstractNumId w:val=\"0\"/></w:num></w:numbering>")
            putText("word/footnotes.xml", "<w:footnotes xmlns:w=\"$w\"><w:footnote w:id=\"1\"><w:p><w:r><w:footnoteRef/></w:r>" +
                "<w:r><w:t xml:space=\"preserve\"> Sumber catatan.</w:t></w:r></w:p></w:footnote></w:footnotes>")
            images.forEachIndexed { i, png -> putBytes("word/media/image${i + 1}.png", png) }
        }
    }

    private fun writeEpub(file: File, prolog: String, title: String) {
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="a.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            put("a.opf", "$prolog<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\"><metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>$title</dc:title></metadata>" +
                "<manifest><item id=\"c\" href=\"c.xhtml\" media-type=\"application/xhtml+xml\"/></manifest><spine><itemref idref=\"c\"/></spine></package>")
            put("c.xhtml", "<html><body><p>Isi bab satu.</p></body></html>")
        }
    }
}
