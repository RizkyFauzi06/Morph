package com.morph.app

import android.net.TestUri
import com.morph.app.core.*
import org.junit.Assert.*
import org.junit.Test

/** PBI 6.2: the Home banner and the notification read their text from one function. */
class ConversionProgressTest {

    private val strings = IndonesianStrings

    private fun job(name: String, target: String, status: JobStatus, progress: Int = 0, step: String = "") =
        ConversionJob(
            inputUri = TestUri("content://test/$name"),
            originalFileName = name,
            mimeType = "video/mp4",
            targetFormat = target,
            qualityPreset = 0,
            status = status,
            progress = progress,
            progressMessage = step
        )

    @Test
    fun nothingRunningShowsNothing() {
        assertNull(progressDisplayFor(emptyList(), strings))
        assertNull(progressDisplayFor(listOf(job("a.mp4", "mkv", JobStatus.WAITING)), strings))
        assertNull(progressDisplayFor(listOf(job("a.mp4", "mkv", JobStatus.COMPLETED, 100)), strings))
    }

    @Test
    fun singleJobNamesTheTargetFormat() {
        val display = progressDisplayFor(
            listOf(job("video wa.mp4", "mkv", JobStatus.PROCESSING, 45, "Memproses 45%")),
            strings
        )!!
        assertEquals(strings.convertingTo("mkv"), display.title)
        assertEquals("video wa.mp4 → MKV", display.fileLine)
        assertEquals("Memproses 45%", display.step)
        assertEquals(45, display.percent)
    }

    @Test
    fun batchShowsPositionOfTheRunningJob() {
        val queue = listOf(
            job("a.png", "jpg", JobStatus.COMPLETED, 100),
            job("b.png", "jpg", JobStatus.PROCESSING, 70),
            job("c.png", "jpg", JobStatus.WAITING)
        )
        val display = progressDisplayFor(queue, strings)!!
        assertEquals(strings.convertingBatchInfo(2, 3), display.title)
        assertEquals("b.png → JPG", display.fileLine)
        assertEquals(70, display.percent)
    }

    @Test
    fun percentStaysInRange() {
        assertEquals(100, progressDisplayFor(listOf(job("a.mp4", "mkv", JobStatus.PROCESSING, 140)), strings)!!.percent)
        assertEquals(0, progressDisplayFor(listOf(job("a.mp4", "mkv", JobStatus.PROCESSING, -5)), strings)!!.percent)
    }
}
