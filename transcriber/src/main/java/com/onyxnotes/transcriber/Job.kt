package com.onyxnotes.transcriber

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.onyxnotes.transcribe.TranscriptLine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class JobState { WAITING, WORKING, DONE, STOPPED, FAILED;
    val active get() = this == WAITING || this == WORKING
}

/** How speakers are labelled: not at all, by guessing how many there are, or a given number. */
object SpeakerCount {
    const val OFF = -1
    const val AUTO = 0
}

/**
 * One audio file to transcribe, and what has been done so far. Transcription goes piece by piece
 * ([uptoMs] is how far it got), so it can continue after being stopped; speakers are worked out
 * once the words are done.
 */
data class Job(
    val id: String,
    val name: String,
    val createdAt: Long,
    val audioExt: String,
    val durationMs: Long,
    val model: SpeechModel,
    /** [SpeakerCount.OFF], [SpeakerCount.AUTO] or the number of people. */
    val speakers: Int,
    val state: JobState = JobState.WAITING,
    /** What's happening now, e.g. "Transcribing", and how far (0–100), while it runs. */
    val status: String = "",
    val progress: Int = 0,
    val error: String? = null,
    val lines: List<TranscriptLine> = emptyList(),
    val uptoMs: Long = 0,
    val transcriptDone: Boolean = false,
    /** Who spoke when; null until worked out (or if speakers are off). */
    val turns: List<SpeakerTurn>? = null,
    /** Names you gave the speakers (by number); others are "Speaker n". */
    val names: Map<Int, String> = emptyMap(),
) {
    val wantsSpeakers get() = speakers != SpeakerCount.OFF
    val speakersDone get() = !wantsSpeakers || turns != null
    val finished get() = transcriptDone && speakersDone

    fun speakerName(n: Int) = names[n]?.takeIf { it.isNotBlank() } ?: "Speaker ${n + 1}"

    /** Which speaker said each line (−1 if not known). */
    fun lineSpeakers(): IntArray = turns?.let { Speakers.assign(lines, it) } ?: IntArray(lines.size) { -1 }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("createdAt", createdAt); put("audioExt", audioExt)
        put("durationMs", durationMs); put("model", model.name); put("speakers", speakers)
        put("state", state.name); put("status", status); put("progress", progress); error?.let { put("error", it) }
        put("lines", JSONArray().apply { for (l in lines) put(JSONArray().put(l.startMs).put(l.endMs).put(l.text)) })
        put("uptoMs", uptoMs); put("transcriptDone", transcriptDone)
        turns?.let { t -> put("turns", JSONArray().apply { for (x in t) put(JSONArray().put(x.startMs).put(x.endMs).put(x.speaker)) }) }
        put("names", JSONObject().apply { for ((k, v) in names) put(k.toString(), v) })
    }

    companion object {
        fun fromJson(o: JSONObject): Job {
            val la = o.optJSONArray("lines") ?: JSONArray()
            val ta = o.optJSONArray("turns")
            val na = o.optJSONObject("names") ?: JSONObject()
            return Job(
                id = o.getString("id"), name = o.getString("name"), createdAt = o.getLong("createdAt"),
                audioExt = o.optString("audioExt", "audio"), durationMs = o.optLong("durationMs"),
                model = runCatching { SpeechModel.valueOf(o.getString("model")) }.getOrDefault(SpeechModel.STANDARD),
                speakers = o.optInt("speakers", SpeakerCount.OFF),
                state = runCatching { JobState.valueOf(o.getString("state")) }.getOrDefault(JobState.STOPPED),
                status = o.optString("status"), progress = o.optInt("progress"),
                error = if (o.has("error")) o.getString("error") else null,
                lines = List(la.length()) { i -> la.getJSONArray(i).let { TranscriptLine(it.getLong(0), it.getLong(1), it.getString(2)) } },
                uptoMs = o.optLong("uptoMs"), transcriptDone = o.optBoolean("transcriptDone"),
                turns = ta?.let { List(it.length()) { i -> it.getJSONArray(i).let { a -> SpeakerTurn(a.getLong(0), a.getLong(1), a.getInt(2)) } } },
                names = na.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { it to na.getString(k) } }.toMap(),
            )
        }
    }
}

/**
 * Keeps the jobs (each in its own folder with a copy of the audio and a job.json), and tells
 * whoever is listening when one changes. Safe to use from any thread; listeners are called on
 * the main thread.
 */
object JobStore {
    private var root: File? = null
    private val jobs = LinkedHashMap<String, Job>()
    private val listeners = LinkedHashSet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    @Synchronized fun init(c: Context) {
        if (root != null) return
        val r = File(c.filesDir, "jobs").apply { mkdirs() }
        root = r
        r.listFiles()?.forEach { d ->
            val f = File(d, "job.json")
            if (f.exists()) runCatching { Job.fromJson(JSONObject(f.readText())) }.getOrNull()?.let { jobs[it.id] = it }
        }
    }

    fun dir(id: String) = File(root!!, id)
    fun audio(j: Job) = File(dir(j.id), "audio.${j.audioExt}")

    @Synchronized fun all(): List<Job> = jobs.values.sortedByDescending { it.createdAt }
    @Synchronized fun get(id: String): Job? = jobs[id]
    @Synchronized fun nextWaiting(): Job? = jobs.values.filter { it.state == JobState.WAITING }.minByOrNull { it.createdAt }

    fun save(j: Job) {
        synchronized(this) {
            jobs[j.id] = j
            val d = dir(j.id).apply { mkdirs() }
            val tmp = File(d, "job.json.tmp")
            tmp.writeText(j.toJson().toString())
            if (!tmp.renameTo(File(d, "job.json"))) { File(d, "job.json").delete(); tmp.renameTo(File(d, "job.json")) }
        }
        notifyChanged()
    }

    /** Changes a job if it still exists; returns the new version. */
    fun update(id: String, change: (Job) -> Job): Job? {
        val j = synchronized(this) { jobs[id]?.let(change) } ?: return null
        save(j)
        return j
    }

    fun delete(id: String) {
        synchronized(this) { jobs.remove(id); dir(id).deleteRecursively() }
        notifyChanged()
    }

    /** Jobs left half-done when the app was closed by the system are shown as stopped. */
    fun markInterrupted() {
        for (j in all()) if (j.state == JobState.WORKING)
            update(j.id) { it.copy(state = JobState.STOPPED, status = "", error = null) }
    }

    fun addListener(l: () -> Unit) = synchronized(this) { listeners += l }
    fun removeListener(l: () -> Unit) = synchronized(this) { listeners -= l }
    private fun notifyChanged() {
        val ls = synchronized(this) { listeners.toList() }
        main.post { ls.forEach { it() } }
    }
}
