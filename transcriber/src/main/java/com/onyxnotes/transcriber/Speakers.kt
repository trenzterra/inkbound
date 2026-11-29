package com.onyxnotes.transcriber

import com.onyxnotes.transcribe.Transcript
import com.onyxnotes.transcribe.TranscriptLine

/** A stretch of the transcript said by one person (or, without speakers, one paragraph). */
data class Block(val speaker: Int, val startMs: Long, val endMs: Long, val firstLine: Int, val text: String)

object Speakers {
    /**
     * Who said each line: the speaker heard most during it. A line nobody was heard in gets the
     * nearest speaker within 2 seconds, otherwise −1.
     */
    fun assign(lines: List<TranscriptLine>, turns: List<SpeakerTurn>): IntArray {
        val sorted = turns.sortedBy { it.startMs }
        return IntArray(lines.size) { i ->
            val l = lines[i]
            val end = maxOf(l.endMs, l.startMs + 500)
            val heard = HashMap<Int, Long>()
            for (t in sorted) {
                if (t.startMs >= end) break
                val o = minOf(end, t.endMs) - maxOf(l.startMs, t.startMs)
                if (o > 0) heard[t.speaker] = (heard[t.speaker] ?: 0) + o
            }
            heard.maxByOrNull { it.value }?.key ?: run {
                val near = sorted.minByOrNull { t -> maxOf(t.startMs - end, l.startMs - t.endMs, 0) }
                if (near != null && maxOf(near.startMs - end, l.startMs - near.endMs) <= 2000) near.speaker else -1
            }
        }
    }

    /**
     * Lines put together: a new block when the speaker changes, or (without speakers, or for the
     * same speaker) after a pause of [pauseMs] or more.
     */
    fun blocks(lines: List<TranscriptLine>, who: IntArray, pauseMs: Long = 3000): List<Block> {
        val out = ArrayList<Block>()
        var i = 0
        while (i < lines.size) {
            val spk = who.getOrElse(i) { -1 }
            val sb = StringBuilder(lines[i].text)
            var j = i + 1
            while (j < lines.size && who.getOrElse(j) { -1 } == spk && lines[j].startMs - lines[j - 1].endMs < pauseMs) {
                sb.append(' ').append(lines[j].text); j++
            }
            out += Block(spk, lines[i].startMs, lines[j - 1].endMs, i, sb.toString())
            i = j
        }
        return out
    }

    /** The transcript as plain text: each block with its speaker (if known) and time. */
    fun plainText(job: Job): String {
        val bs = blocks(job.lines, job.lineSpeakers())
        return buildString {
            append(job.name).append('\n')
            for (b in bs) {
                append('\n')
                if (b.speaker >= 0) append(job.speakerName(b.speaker)).append(" (").append(Transcript.time(b.startMs)).append(")\n")
                else append('[').append(Transcript.time(b.startMs)).append("] ")
                append(b.text).append('\n')
            }
        }
    }

    /**
     * Renumbers speakers so that Speaker 1 is the first one heard in the transcript, Speaker 2 the
     * next, and so on (speakers who said no transcribed line come last).
     */
    fun renumber(lines: List<TranscriptLine>, turns: List<SpeakerTurn>): List<SpeakerTurn> {
        val map = HashMap<Int, Int>()
        for (s in assign(lines, turns)) if (s >= 0) map.getOrPut(s) { map.size }
        for (t in turns.sortedBy { it.startMs }) map.getOrPut(t.speaker) { map.size }
        return turns.map { it.copy(speaker = map[it.speaker]!!) }
    }

    /** The speakers that appear, in order of first appearance. */
    fun present(job: Job): List<Int> = job.lineSpeakers().filter { it >= 0 }.distinct()
}
