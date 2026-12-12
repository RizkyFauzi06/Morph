package com.morph.app.core

/**
 * PBI 6.2: what the Home banner and the progress notification both show for a running queue.
 * One function builds the words for both, so the app and the notification shade never disagree.
 */
data class ProgressDisplay(
    /** "Mengonversi (2/3)" for a batch, "Mengonversi ke MKV" for a single file */
    val title: String,
    /** "video.mp4 → MKV" */
    val fileLine: String,
    /** The engine's current step, e.g. "Memproses 45%" */
    val step: String,
    val percent: Int
)

/** Display for the job being converted, or null while nothing is running. */
fun progressDisplayFor(queue: List<ConversionJob>, strings: Strings): ProgressDisplay? {
    val job = queue.firstOrNull { it.status == JobStatus.PROCESSING } ?: return null
    val position = queue.indexOfFirst { it.id == job.id } + 1
    return ProgressDisplay(
        title = if (queue.size > 1) strings.convertingBatchInfo(position, queue.size) else strings.convertingTo(job.targetFormat),
        fileLine = "${job.originalFileName} → ${job.targetFormat.uppercase()}",
        step = job.progressMessage,
        percent = job.progress.coerceIn(0, 100)
    )
}
