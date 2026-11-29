package com.onyxnotes.transcribe

// Copied from OnyxNotes (app/src/main/java/com/onyxnotes/transcribe/Transcript.kt); keep the two in step.

import org.json.JSONArray

/** One line of a transcript: what was said between [startMs] and [endMs] of the clip. */
data class TranscriptLine(val startMs: Long, val endMs: Long, val text: String)

object Transcript {
    fun encode(lines: List<TranscriptLine>): String = JSONArray().apply {
        for (l in lines) put(JSONArray().put(l.startMs).put(l.endMs).put(l.text))
    }.toString()

    fun decode(s: String?): List<TranscriptLine> {
        if (s.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(s)
            List(a.length()) { i -> a.getJSONArray(i).let { TranscriptLine(it.getLong(0), it.getLong(1), it.getString(2)) } }
        }.getOrDefault(emptyList())
    }

    /** Things Whisper writes for non-speech, e.g. "[BLANK_AUDIO]", "(music)", "[ Silence ]". */
    private val NOISE = Regex("""^[\s.]*([\[(*][^\])*]*[\])*][\s.]*)+$""")

    /**
     * Parses the speech engine's output ("t0\tt1\ttext" lines, times relative to the piece of
     * audio it was given), shifting the times by [offsetMs] and dropping non-speech markers.
     */
    fun parseEngineOutput(raw: String, offsetMs: Long): List<TranscriptLine> = raw.lineSequence().mapNotNull { line ->
        val parts = line.split('\t', limit = 3)
        if (parts.size < 3) return@mapNotNull null
        val text = parts[2].trim()
        if (text.isEmpty() || NOISE.matches(text)) return@mapNotNull null
        TranscriptLine(offsetMs + (parts[0].toLongOrNull() ?: 0), offsetMs + (parts[1].toLongOrNull() ?: 0), text)
    }.toList()

    /** The transcript as plain text, optionally with a time in front of each line. */
    fun plainText(lines: List<TranscriptLine>, withTimes: Boolean): String =
        if (!withTimes) joinParagraphs(lines)
        else lines.joinToString("\n") { "[${time(it.startMs)}] ${it.text}" }

    /** Lines run together into paragraphs, starting a new one after a pause of 3 s or more. */
    fun joinParagraphs(lines: List<TranscriptLine>): String = buildString {
        var lastEnd = -1L
        for (l in lines) {
            if (isNotEmpty()) append(if (l.startMs - lastEnd >= 3000) "\n\n" else " ")
            append(l.text)
            lastEnd = l.endMs
        }
    }

    /** The line being said at [ms] (or the last one before it). */
    fun lineAt(lines: List<TranscriptLine>, ms: Long): Int = lines.indexOfLast { it.startMs <= ms }

    /** Lines that contain [query] (case-insensitive). */
    fun matches(lines: List<TranscriptLine>, query: String): List<TranscriptLine> =
        if (query.isBlank()) emptyList() else lines.filter { it.text.contains(query.trim(), ignoreCase = true) }

    /** The last words said, used to give the speech engine context when it continues. */
    fun tail(lines: List<TranscriptLine>, chars: Int = 200): String =
        lines.takeLast(6).joinToString(" ") { it.text }.takeLast(chars)

    fun time(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}
