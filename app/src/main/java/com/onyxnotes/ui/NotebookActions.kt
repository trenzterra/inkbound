package com.onyxnotes.ui

import android.app.DatePickerDialog
import android.content.Context
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotebookSort
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageSizes
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.pdf.PdfStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

/**
 * Notebook actions shared by the library and the sub-notebook list. Create it as an Activity
 * property (it registers an activity-result launcher, which must happen before onStart).
 */
class NotebookActions(
    private val activity: AppCompatActivity,
    private val onChanged: () -> Unit,
) {
    private val db by lazy { NotesDatabase.get(activity) }
    private var pendingExport: Notebook? = null

    private var importParent: Notebook? = null

    private val importPdf = activity.registerForActivityResult(Pickers.GetFile()) { uri ->
        uri ?: return@registerForActivityResult
        val parent = importParent
        val dialog = AlertDialog.Builder(activity).setMessage("Importing PDF… (from Google Drive or OneDrive this includes downloading it)").setCancelable(false).show()
        activity.lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    PdfStore.import(activity, uri, parent?.id) { done, total ->
                        activity.runOnUiThread { dialog.setMessage("Reading links… page $done of $total") }
                    }
                }
            }
            dialog.dismiss()
            onChanged()
            r.onSuccess {
                val extras = listOfNotNull(
                    it.links.takeIf { n -> n > 0 }?.let { n -> "$n links" },
                    it.outline.takeIf { n -> n > 0 }?.let { n -> "$n contents entries" },
                )
                toast("Imported ${it.pages} pages" + if (extras.isEmpty()) "" else " (${extras.joinToString()})")
                openPages(it.notebookId)
            }
            r.onFailure {
                AlertDialog.Builder(activity).setTitle("Couldn't import this PDF")
                    .setMessage(it.message ?: it.javaClass.simpleName).setPositiveButton("OK", null).show()
            }
        }
    }

    /** Pick a PDF and import it as a notebook (or as a sub-notebook of [parent]). */
    fun importPdf(parent: Notebook? = null) {
        importParent = parent
        importPdf.launch("application/pdf")
    }

    private val exportPdf = activity.registerForActivityResult(Pickers.CreateDocument("application/pdf")) { uri ->
        val nb = pendingExport ?: return@registerForActivityResult
        uri ?: return@registerForActivityResult
        exportWithProgress(activity, nb, uri) { onChanged() }
    }

    /** Tap on a notebook: show its sub-notebook list if it has any, otherwise go straight to writing. */
    fun open(nb: Notebook) {
        if (nb.childCount > 0) openContents(nb.id) else openPages(nb.id)
    }

    fun openPages(id: Long) = activity.startActivity(NotebookActivity.intent(activity, id))
    fun openContents(id: Long) = activity.startActivity(NotebookContentsActivity.intent(activity, id))

    fun menu(anchor: View, nb: Notebook, canReorder: Boolean = false, isFirst: Boolean = false, isLast: Boolean = false) {
        PopupMenu(activity, anchor).apply {
            menu.add(0, 1, 0, "Open pages")
            menu.add(0, 2, 0, if (nb.childCount > 0) "Sub-notebooks (${nb.childCount})" else "Sub-notebooks")
            menu.add(0, 3, 0, "New sub-notebook…")
            menu.add(0, 4, 0, "Rename…")
            menu.add(0, 9, 0, "Change date…")
            menu.add(0, 11, 0, "Move to…")
            if (canReorder && !isFirst) menu.add(0, 5, 0, "Move up")
            if (canReorder && !isLast) menu.add(0, 6, 0, "Move down")
            menu.add(0, 7, 0, if (nb.childCount > 0) "Export as PDF (with sub-notebooks)…" else "Export as PDF…")
            menu.add(0, 10, 0, "Import PDF as sub-notebook…")
            menu.add(0, 8, 0, "Delete…")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> openPages(nb.id)
                    2 -> openContents(nb.id)
                    3 -> newNotebookDialog(parent = nb)
                    4 -> renameDialog(nb)
                    5 -> move(nb, -1)
                    6 -> move(nb, +1)
                    7 -> { pendingExport = nb; exportPdf.launch(PdfExporter.fileNameFor(nb)) }
                    8 -> deleteDialog(nb)
                    9 -> datePicker(activity, nb.datedAt) { picked ->
                        activity.lifecycleScope.launch { DbWriter.read { db.setNotebookDate(nb.id, picked) }; onChanged() }
                    }.show()
                    10 -> importPdf(parent = nb)
                    11 -> moveDialog(nb)
                }
                true
            }
            show()
        }
    }

    /** New top-level notebook ([parent] == null) or sub-notebook of [parent]. */
    fun newNotebookDialog(parent: Notebook? = null, openAfter: Boolean = parent == null) {
        val input = EditText(activity).apply {
            hint = if (parent == null) "Notebook name" else "Sub-notebook name"
            setText(
                if (parent == null) "Notebook ${java.text.DateFormat.getDateInstance().format(java.util.Date())}"
                else "Topic ${parent.childCount + 1}"
            )
            selectAll()
        }
        val templates = PageTemplate.entries.map { it.label }.toTypedArray()
        var chosen = (parent?.template ?: PageTemplate.LINED).ordinal
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle(if (parent == null) "New notebook" else "New sub-notebook in “${parent.title}”")
            .setView(container)
            .setSingleChoiceItems(templates, chosen) { _, w -> chosen = w }
            .setPositiveButton("Create") { _, _ ->
                var title = input.text.toString().trim().ifEmpty { "Untitled" }
                // Planner chosen but the suggested notebook name left as it was: call it a planner.
                if (PageTemplate.entries[chosen] == PageTemplate.TASKS && title.startsWith("Notebook ")) title = "Planner"
                activity.lifecycleScope.launch {
                    val id = DbWriter.read { db.createNotebook(title, PageTemplate.entries[chosen], parent?.id, PageSizes.newPageHeight(activity), BackgroundPrefs.last(activity)) }
                    onChanged()
                    if (openAfter) openPages(id)
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    fun renameDialog(nb: Notebook) {
        val input = EditText(activity).apply { setText(nb.title); selectAll() }
        AlertDialog.Builder(activity).setTitle("Rename").setView(input)
            .setPositiveButton("Save") { _, _ ->
                activity.lifecycleScope.launch {
                    DbWriter.read { db.renameNotebook(nb.id, input.text.toString().trim().ifEmpty { nb.title }) }
                    onChanged()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun move(nb: Notebook, delta: Int) {
        activity.lifecycleScope.launch { DbWriter.read { db.moveNotebook(nb, delta) }; onChanged() }
    }

    fun deleteDialog(nb: Notebook) {
        activity.lifecycleScope.launch {
            val all = DbWriter.read { db.subtree(nb) }
            val pages = all.sumOf { it.pageCount }
            val subs = all.size - 1
            val what = if (subs > 0) "$pages page(s) and $subs sub-notebook(s)" else "$pages page(s)"
            AlertDialog.Builder(activity).setTitle("Delete “${nb.title}”?")
                .setMessage("This deletes $what. Earlier backups are not affected.")
                .setPositiveButton("Delete") { _, _ ->
                    activity.lifecycleScope.launch {
                        DbWriter.read { db.deleteNotebook(nb.id); PdfStore.deleteOrphans(activity); com.onyxnotes.audio.AudioFiles.deleteOrphans(activity) }
                        onChanged()
                    }
                }.setNegativeButton("Cancel", null).show()
        }
    }

    /**
     * "Move to…": pick any other notebook or sub-notebook (or the library's top level) to move
     * [nb] into. Notebooks inside [nb] itself are left out, since it can't go inside itself.
     */
    fun moveDialog(nb: Notebook) {
        activity.lifecycleScope.launch {
            val all = DbWriter.read { db.tree() }
            val inside = DbWriter.read { db.subtree(nb).map { it.id }.toSet() }
            val targets = ArrayList<Pair<String, Long?>>()
            if (nb.parentId != null) targets += "⌂  Library (top level)" to null
            for ((t, depth) in all) {
                if (t.id in inside) continue
                val here = if (t.id == nb.parentId) "   (currently here)" else ""
                targets += ("      ".repeat(depth) + (if (depth > 0) "└ " else "") + t.title + here) to t.id
            }
            if (targets.isEmpty()) { toast("There's nowhere else to move it yet"); return@launch }
            AlertDialog.Builder(activity).setTitle("Move “${nb.title}” into…")
                .setItems(targets.map { it.first }.toTypedArray()) { _, w ->
                    val target = targets[w].second
                    if (target == nb.parentId) return@setItems
                    activity.lifecycleScope.launch {
                        val ok = DbWriter.read { db.moveNotebookTo(nb.id, target) }
                        val where = target?.let { id -> all.firstOrNull { it.first.id == id }?.first?.title } ?: "the library"
                        toast(if (ok) "Moved “${nb.title}” into $where" else "Can't move a notebook inside itself")
                        onChanged()
                    }
                }
                .setNegativeButton("Cancel", null).show()
        }
    }

    /** Lets the user choose how a list is ordered; the choice is remembered under [prefKey]. */
    fun sortDialog(prefKey: String, options: List<NotebookSort>) {
        val current = sortFor(activity, prefKey, options.first())
        AlertDialog.Builder(activity).setTitle("Sort by")
            .setSingleChoiceItems(options.map { it.label }.toTypedArray(), options.indexOf(current)) { d, w ->
                activity.getSharedPreferences("lists", Context.MODE_PRIVATE).edit().putString(prefKey, options[w].name).apply()
                d.dismiss(); onChanged()
            }.show()
    }

    private fun toast(s: String) = Toast.makeText(activity, s, Toast.LENGTH_LONG).show()

    companion object {
        /** Exports [nb] (with sub-notebooks) to [uri], showing page-by-page progress. */
        fun exportWithProgress(activity: AppCompatActivity, nb: Notebook, uri: android.net.Uri, done: () -> Unit = {}) {
            val dialog = AlertDialog.Builder(activity).setMessage("Exporting “${nb.title}”…").setCancelable(false).show()
            // Long exports: keep the screen (and so the app) awake until done.
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    runCatching {
                        var last = 0L
                        activity.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                            PdfExporter.writeNotebook(activity, nb, out) { page, total ->
                                val now = System.currentTimeMillis()
                                if (now - last > 700 || page == total) { // e-ink: don't redraw too often
                                    last = now
                                    activity.runOnUiThread { dialog.setMessage("Exporting page $page of $total…") }
                                }
                            }
                        }
                    }
                }
                dialog.dismiss()
                activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                r.onSuccess { report ->
                    val note = report.summary
                    if (note == null) Toast.makeText(activity, "Exported “${nb.title}” (${report.pages} pages)", Toast.LENGTH_LONG).show()
                    else AlertDialog.Builder(activity).setTitle("Exported “${nb.title}”").setMessage(note)
                        .setPositiveButton("OK", null).show()
                }
                r.onFailure { e ->
                    AlertDialog.Builder(activity).setTitle("Export failed")
                        .setMessage(e.message ?: e.javaClass.simpleName)
                        .setPositiveButton("OK", null).show()
                }
                done()
            }
        }

        fun sortFor(c: Context, prefKey: String, default: NotebookSort): NotebookSort =
            c.getSharedPreferences("lists", Context.MODE_PRIVATE).getString(prefKey, null)
                ?.let { runCatching { NotebookSort.valueOf(it) }.getOrNull() } ?: default

        /** "3 Nov 2026 · 12 pages · 2 sub-notebooks" — the date is the notebook's own (changeable) date. */
        fun subtitle(nb: Notebook, date: String): String = buildString {
            append(date)
            append(" · ${nb.pageCount} page${if (nb.pageCount == 1) "" else "s"}")
            if (nb.childCount > 0) append(" · ${nb.childCount} sub-notebook${if (nb.childCount == 1) "" else "s"}")
        }

        /** Date picker for re-dating; keeps the original time of day. */
        fun datePicker(c: Context, current: Long, onPick: (Long) -> Unit): DatePickerDialog {
            val cal = Calendar.getInstance().apply { timeInMillis = current }
            return DatePickerDialog(c, { _, y, m, d ->
                cal.set(y, m, d)
                onPick(cal.timeInMillis)
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).apply {
                setTitle("Notebook date")
            }
        }
    }
}
