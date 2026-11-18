package com.onyxnotes.audio

import org.json.JSONArray

/**
 * One stretch of continuous recording: from [wallStart] to [wallEnd] (device clock, ms) the audio
 * file advanced from [audioStart]. [wallEnd] is -1 while it's still recording.
 */
data class AudioSegment(val wallStart: Long, val wallEnd: Long, val audioStart: Long) {
    val isOpen get() = wallEnd < 0
}

/** An audio recording that belongs to a notebook (started on the page with [pageUuid]). */
data class Recording(
    val id: Long,
    val uuid: String,
    val notebookId: Long,
    val pageUuid: String?,
    val title: String,
    val startedAt: Long,
    val durationMs: Long,
    val segments: List<AudioSegment>,
    val finished: Boolean,
    /** Audio file type: "aac" for clips recorded here, the original type for imported ones. */
    val ext: String = AudioFiles.EXTENSION,
    /** What was said, with times; null if never transcribed. Partial while [transcriptDone] is false. */
    val transcript: List<com.onyxnotes.transcribe.TranscriptLine>? = null,
    /** How far into the audio transcription has got (to continue after an interruption). */
    val transcriptUptoMs: Long = 0,
    val transcriptDone: Boolean = false,
) {
    val hasTranscript get() = transcript != null
    /** Transcription was started but not finished (cancelled, or the app was stopped). */
    val transcriptPartial get() = transcript != null && !transcriptDone
    fun transcriptPercent() = if (durationMs <= 0) 0 else (transcriptUptoMs * 100 / durationMs).toInt().coerceIn(0, 99)
    /** Imported clips (and very old recordings) aren't linked to handwriting. */
    val linkedToWriting get() = segments.isNotEmpty()
}

/**
 * Links handwriting to audio. Every stroke has the time it was written; a recording knows when it
 * was running (pauses included), so a stroke maps to the moment in the audio when it was written.
 */
object AudioTimeline {

    /**
     * Where in the audio (ms) [wallTime] falls, or null if the recording wasn't running then.
     * Writing during a pause maps to where the audio resumed.
     */
    fun offsetAt(segments: List<AudioSegment>, wallTime: Long, now: Long = System.currentTimeMillis()): Long? {
        if (segments.isEmpty()) return null
        val first = segments.first()
        if (wallTime < first.wallStart) return null
        for ((i, s) in segments.withIndex()) {
            val end = if (s.isOpen) now else s.wallEnd
            if (wallTime in s.wallStart..end) return s.audioStart + (wallTime - s.wallStart)
            val next = segments.getOrNull(i + 1)
            if (next != null && wallTime > end && wallTime < next.wallStart) return next.audioStart
        }
        return null
    }

    /** Total recorded audio (ms). */
    fun duration(segments: List<AudioSegment>, now: Long = System.currentTimeMillis()): Long =
        segments.sumOf { (if (it.isOpen) now else it.wallEnd) - it.wallStart }

    fun encode(segments: List<AudioSegment>): String = JSONArray().apply {
        segments.forEach { put(JSONArray().put(it.wallStart).put(it.wallEnd).put(it.audioStart)) }
    }.toString()

    fun decode(s: String?): List<AudioSegment> = runCatching {
        val a = JSONArray(s ?: "[]")
        List(a.length()) { i -> a.getJSONArray(i).let { AudioSegment(it.getLong(0), it.getLong(1), it.getLong(2)) } }
    }.getOrDefault(emptyList())

    /** Closes the last segment as if the recording stopped [lengthMs] into the audio (used to repair interrupted ones). */
    fun closeAt(segments: List<AudioSegment>, lengthMs: Long): List<AudioSegment> {
        val last = segments.lastOrNull() ?: return segments
        if (!last.isOpen) return segments
        val end = last.wallStart + (lengthMs - last.audioStart).coerceAtLeast(0)
        return segments.dropLast(1) + last.copy(wallEnd = end)
    }
}
