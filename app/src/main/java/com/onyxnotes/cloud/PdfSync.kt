package com.onyxnotes.cloud

import android.content.Context
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.export.PdfExporter
import org.json.JSONObject
import java.io.File

/**
 * Keeps a readable PDF of every notebook in the cloud backup folder, under "PDFs/", arranged like
 * the library (sub-notebooks in folders). Only notebooks that changed since their last upload are
 * uploaded again; PDFs of notebooks you deleted or renamed are removed.
 */
object PdfSync {
    const val FOLDER = "PDFs"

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
        // Notebooks that no longer exist: remove their PDFs.
        val current = wanted.map { it.first.uuid }.toSet()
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
