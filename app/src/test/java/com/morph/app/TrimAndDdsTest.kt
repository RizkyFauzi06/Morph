package com.morph.app

import android.net.TestUri
import com.morph.app.core.ConversionCapabilityManager
import com.morph.app.core.ConversionJobRequest
import com.morph.app.core.ConversionQueueManager
import com.morph.app.core.FileCategory
import com.morph.app.core.FileCategoryManager
import com.morph.app.core.TrimRange
import com.morph.app.core.formatClipTime
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Locale

/** PBI 6.3: video trim and DDS textures. */
class TrimAndDdsTest {

    // --- DDS -> PNG ---

    @Test
    fun ddsIsAnImageThatOnlyFfmpegReads() {
        assertEquals(FileCategory.IMAGE, FileCategoryManager.getCategory("dds"))
        assertEquals(FileCategory.IMAGE, FileCategoryManager.getCategory("DDS"))
        // Android's decoder can't read DDS: it must never take the plain image or images-to-PDF route
        assertFalse(MorphEngine.isDecodableImage("dds"))
        assertEquals(MorphEngine.Route.DDS_TO_PNG, MorphEngine.routeFor("dds", "png"))
    }

    @Test
    fun ddsConvertsToPngOnly() {
        assertEquals(listOf("png"), ConversionCapabilityManager.getTargetFormats("texture.dds", "image/vnd-ms.dds"))
        assertEquals(listOf("png"), ConversionCapabilityManager.getTargetFormats("texture.dds", "application/octet-stream"))
    }

    // --- Trim ---

    @Test
    fun wholeClipIsNoTrim() {
        assertNull(TrimRange.of(0, 30_000, 30_000))
        assertNull(TrimRange.of(0, 0, 30_000))       // nothing chosen
        assertNull(TrimRange.of(5_000, 5_000, 30_000)) // empty range
        assertNull(TrimRange.of(9_000, 4_000, 30_000)) // reversed
    }

    @Test
    fun rangeIsClampedToTheClip() {
        assertEquals(TrimRange(0, 30_000), TrimRange.of(-200, 30_000, 60_000))
        val r = TrimRange.of(1_500, 12_000, 30_000)!!
        assertEquals(10_500, r.durationMs)
        assertEquals(TrimRange(2_000, 30_000), TrimRange.of(2_000, 99_000, 30_000))
    }

    @Test
    fun ffmpegSecondsAlwaysUseADot() {
        val previous = Locale.getDefault()
        try {
            // Indonesian formats 1.5 as "1,5"; FFmpeg would reject "-ss 1,500"
            Locale.setDefault(Locale.forLanguageTag("id-ID"))
            assertEquals("-ss 1.500 -to 12.000", TrimRange(1_500, 12_000).ffmpegInputArgs())
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun trimGoesBeforeTheInput() {
        val out = File("out.mkv")
        val cmd = MorphEngine.buildFFmpegCommand(
            "saf:7.mp4", out, "mp4", "mkv", 0, 8_000_000L, 0, 0, 0, "h264_mediacodec",
            trim = TrimRange(1_500, 12_000)
        )
        assertTrue(cmd, cmd.startsWith("-y -ss 1.500 -to 12.000 -i \"saf:7.mp4\""))
        // No trim: the command is unchanged
        val plain = MorphEngine.buildFFmpegCommand("saf:7.mp4", out, "mp4", "mkv", 0, 8_000_000L, 0, 0, 0, "h264_mediacodec")
        assertTrue(plain, plain.startsWith("-y -i \"saf:7.mp4\""))
    }

    @Test
    fun trimmedAudioIsReEncoded() {
        // Copying a seeked audio track pushed the video 2 s late in MKV (Redmi 15, FFmpeg 8), so a cut never copies
        assertTrue(MorphEngine.shouldCopyAudio("mkv", 0, listOf("aac"), 128_000L))
        assertFalse(MorphEngine.shouldCopyAudio("mkv", 0, listOf("aac"), 128_000L, trimmed = true))
        assertFalse(MorphEngine.shouldCopyAudio("mp4", 0, listOf("aac"), 128_000L, trimmed = true))
    }

    @Test
    fun clipTimeReadsLikeATimecode() {
        assertEquals("0:00.0", formatClipTime(0))
        assertEquals("0:01.5", formatClipTime(1_500))
        assertEquals("0:12.0", formatClipTime(12_049)) // tenths, never rounded up past the thumb
        assertEquals("12:34.2", formatClipTime(754_200))
        assertEquals("1:02:03.4", formatClipTime(3_723_400))
    }

    @Test
    fun queueHandsTheTrimToTheJob() {
        ConversionQueueManager.clearAll()
        try {
            val trim = TrimRange(1_000, 5_000)
            val id = ConversionQueueManager.addJobs(
                listOf(ConversionJobRequest(TestUri("content://t/a.mp4"), "a.mp4", "video/mp4", "mkv", 0, trim = trim))
            ).single()
            assertEquals(trim, ConversionQueueManager.queueState.value.single { it.id == id }.trim)
        } finally {
            ConversionQueueManager.clearAll()
        }
    }
}
