package com.morph.app.core

import java.util.Locale

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/** PBI 6.3: the part of a video to keep, in milliseconds from the start of the clip. */
data class TrimRange(val startMs: Long, val endMs: Long) {

    val durationMs: Long get() = endMs - startMs

    /** Input options for FFmpeg; they go before `-i`, so decoding starts near the cut. */
    fun ffmpegInputArgs(): String = "-ss ${seconds(startMs)} -to ${seconds(endMs)}"

    companion object {
        /** The range clamped to a clip of [totalMs], or null when it keeps the whole clip (or nothing). */
        fun of(startMs: Long, endMs: Long, totalMs: Long): TrimRange? {
            if (totalMs <= 0) return null
            val start = startMs.coerceIn(0, totalMs)
            val end = endMs.coerceIn(0, totalMs)
            if (end <= start || (start == 0L && end == totalMs)) return null
            return TrimRange(start, end)
        }

        // Locale.US: Indonesian would write "1,500", which FFmpeg rejects
        private fun seconds(ms: Long) = String.format(Locale.US, "%.3f", ms / 1000.0)
    }
}

/** "0:01.5", "12:34.2", "1:02:03.4": a timecode, the same in every language. Tenths are cut, not rounded. */
fun formatClipTime(ms: Long): String {
    val tenths = ms.coerceAtLeast(0) / 100
    val totalSeconds = tenths / 10
    val h = totalSeconds / 3600
    val m = totalSeconds / 60 % 60
    val s = totalSeconds % 60
    val tail = "${s.toString().padStart(2, '0')}.${tenths % 10}"
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$tail" else "$m:$tail"
}
