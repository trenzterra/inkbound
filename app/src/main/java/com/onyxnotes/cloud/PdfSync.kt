package com.onyxnotes.cloud

import android.content.Context
import com.onyxnotes.audio.AudioFiles
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.export.PdfExporter
import org.json.JSONObject
import java.io.File

/**
 * Keeps a readable PDF of every notebook in the cloud backup folder, under "PDFs/", arranged like
 * the library (sub-notebooks in folders), and every finished audio recording under "Audio/" in the
 * same arrangement. Only what changed since its last upload is uploaded again; files of notebooks
 * or recordings you deleted or renamed are removed.
 */
object PdfSync {
    const val FOLDER = "PDFs"
    const val AUDIO_FOLDER = "Audio"

    private class Entry(val path: String, val id: String, val stamp: Long)

    private fun load(acc: CloudAccount): MutableMap<String, Entry> {
        val j = runCatching { JSONObject(acc.prefs.getString("pdf_state", "{}")!!) }.getOrDefault(JSONObject())
        return j.keys().asSequence().associateWith { k ->
            j.getJSONObject(k).let { Entry(it.getString("path"), it.optString("id"), it.getLong("stamp")) }
        }.toMutableMap()
    }

    private fun save(acc: CloudAccount, state: Map<String, Entry>) {
        val j = JSONObject()
        state.forEach { (k, e) -> j.put(k, JSONObject().put("path", e.path).put("id", e.id).put("stamp", e.stamp)) }
        acc.prefs.edit().putString("pdf_state", j.toString()).commit()
    }

    /** Where each notebook's PDF goes: (notebook, folder path, file name), names unique per folder. */
    fun layout(c: Context): List<Triple<Notebook, List<String>, String>> {
        val db = NotesDatabase.get(c)
        val used = HashSet<String>()
        val out = ArrayList<Triple<Notebook, List<String>, String>>()
        fun walk(nb: Notebook, dir: List<String>) {
            val base = PdfExporter.uniqueName(dir.joinToString("/") + "/", PdfExporter.safeName(nb.title), used)
            out += Triple(nb, listOf(FOLDER) + dir, "$base.pdf")
            db.listChildren(nb.id).forEach { walk(it, dir + base) }
        }
        db.listNotebooks().forEach { walk(it, emptyList()) }
        return out
    }

    /** Brings the cloud PDFs up to date. Returns how many were uploaded. */
    fun sync(c: Context, acc: CloudAccount, progress: (String) -> Unit = {}): Int {
        val state = load(acc)
        val wanted = layout(c)
        var uploaded = 0
        val todo = wanted.filter { (nb, dir, name) ->
            val e = state[nb.uuid]
            e == null || e.path != (dir + name).joinToString("/") || e.stamp != nb.updatedAt
        }
        todo.forEachIndexed { i, (nb, dir, name) ->
            progress("Uploading PDFs to ${acc.displayName}… ${i + 1} of ${todo.size}: ${nb.title}")
            val tmp = File(c.cacheDir, "sync-${System.nanoTime()}.pdf")
            try {
                tmp.outputStream().use { PdfExporter.writeNotebook(c, nb, it, includeSubNotebooks = false) }
                val id = acc.uploadFile(tmp, dir, name, "application/pdf")
                val old = state[nb.uuid]
                // OneDrive replaces a file at the same path in place (same id); otherwise remove the old copy.
                if (old != null && old.id.isNotEmpty() && old.id != id) runCatching { acc.deleteRemote(old.id) }
                state[nb.uuid] = Entry((dir + name).joinToString("/"), id, nb.updatedAt)
                save(acc, state) // remember progress, so an interrupted sync resumes where it stopped
                uploaded++
            } finally {
                tmp.delete()
            }
        }
        // Audio recordings: Audio/<notebook path>/<title>.aac, uploaded once (they don't change).
        val placeOf = wanted.associate { (nb, dir, name) -> nb.id to (listOf(AUDIO_FOLDER) + dir.drop(1) + name.removeSuffix(".pdf")) }
        val used = HashSet<String>()
        val recordings = NotesDatabase.get(c).allRecordings().filter { it.finished && placeOf.containsKey(it.notebookId) }
        val audioTodo = recordings.mapNotNull { r ->
            val dir = placeOf.getValue(r.notebookId)
            val name = PdfExporter.uniqueName(dir.joinToString("/") + "/", PdfExporter.safeName(r.title), used) + "." + r.ext
            val e = state["a:" + r.uuid]
            if (e != null && e.path == (dir + name).joinToString("/")) null else Triple(r, dir, name)
        }
        audioTodo.forEachIndexed { i, (r, dir, name) ->
            val f = AudioFiles.fileFor(c, r)
            if (!f.exists()) return@forEachIndexed
            progress("Uploading recordings to ${acc.displayName}… ${i + 1} of ${audioTodo.size}: ${r.title}")
            val id = acc.uploadFile(f, dir, name, AudioFiles.mimeFor(r.ext))
            val old = state["a:" + r.uuid]
            if (old != null && old.id.isNotEmpty() && old.id != id) runCatching { acc.deleteRemote(old.id) }
            state["a:" + r.uuid] = Entry((dir + name).joinToString("/"), id, r.durationMs)
            save(acc, state)
            uploaded++
        }

        // Finished transcripts: a text file next to the audio, re-uploaded if it changes.
        val transcribed = recordings.filter { it.transcriptDone && !it.transcript.isNullOrEmpty() }
        for (r in transcribed) {
            val audio = state["a:" + r.uuid] ?: continue
            val path = audio.path.substringBeforeLast('.') + ".txt"
            val text = r.title + "\n\n" + com.onyxnotes.transcribe.Transcript.plainText(r.transcript!!, withTimes = true) + "\n"
            val stamp = text.hashCode().toLong()
            val e = state["t:" + r.uuid]
            if (e != null && e.path == path && e.stamp == stamp) continue
            progress("Uploading transcripts to ${acc.displayName}… ${r.title}")
            val tmp = File(c.cacheDir, "sync-${System.nanoTime()}.txt")
            try {
                tmp.writeText(text)
                val parts = path.split('/')
                val id = acc.uploadFile(tmp, parts.dropLast(1), parts.last(), "text/plain")
                if (e != null && e.id.isNotEmpty() && e.id != id) runCatching { acc.deleteRemote(e.id) }
                state["t:" + r.uuid] = Entry(path, id, stamp)
                save(acc, state)
                uploaded++
            } finally { tmp.delete() }
        }

        // Notebooks, recordings and transcripts that no longer exist: remove their files.
        val current = wanted.map { it.first.uuid }.toSet() + recordings.map { "a:" + it.uuid } +
            transcribed.filter { state.containsKey("a:" + it.uuid) }.map { "t:" + it.uuid }
        for (gone in state.keys - current) {
            state[gone]?.id?.let { runCatching { acc.deleteRemote(it) } }
            state.remove(gone)
        }
        save(acc, state)
        return uploaded
    }

    /** Forget what was uploaded (e.g. after choosing a different cloud folder). */
    fun reset(acc: CloudAccount) = acc.prefs.edit().remove("pdf_state").apply()
}
