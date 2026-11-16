package com.onyxnotes.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.GridLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.onyxnotes.R
import com.onyxnotes.backup.AutoBackup
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.Page
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import com.onyxnotes.databinding.ActivityNotebookBinding
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.ink.InkCanvasView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NotebookActivity : AppCompatActivity(), InkCanvasView.Listener {

    companion object {
        private const val EXTRA_ID = "notebook_id"
        private const val EXTRA_FROM_CONTENTS = "from_contents"
        private const val STATE_PAGE = "page_index"
        fun intent(c: Context, notebookId: Long, fromContents: Boolean = false) =
            Intent(c, NotebookActivity::class.java).putExtra(EXTRA_ID, notebookId)
                .putExtra(EXTRA_FROM_CONTENTS, fromContents)
    }

    private sealed class Action {
        class Draw(val stroke: Stroke) : Action()
        class Erase(val strokes: List<Stroke>) : Action()
    }

    private lateinit var b: ActivityNotebookBinding
    private lateinit var db: NotesDatabase
    private lateinit var pens: PenSettings
    private lateinit var notebook: Notebook
    private var pages: List<Page> = emptyList()
    private var pageIndex = 0
    private var eraser = false

    private val undo = ArrayDeque<Action>()
    private val redo = ArrayDeque<Action>()

    private val penButtons by lazy {
        mapOf(
            PenType.BALLPOINT to b.penBallpoint, PenType.FOUNTAIN to b.penFountain,
            PenType.PENCIL to b.penPencil, PenType.MARKER to b.penMarker, PenType.BRUSH to b.penBrush,
        )
    }

    private val exportPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)!!.use { PdfExporter.writeNotebook(this@NotebookActivity, notebook, it) }
                }
            }
            toast(if (ok.isSuccess) "PDF exported" else "Export failed: ${ok.exceptionOrNull()?.message}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityNotebookBinding.inflate(layoutInflater)
        setContentView(b.root)
        db = NotesDatabase.get(this)
        pens = PenSettings(this)

        val id = intent.getLongExtra(EXTRA_ID, -1)
        val nb = db.getNotebook(id)
        if (nb == null) { finish(); return }
        notebook = nb
        showTitle()
        pageIndex = savedInstanceState?.getInt(STATE_PAGE)
            ?: getPreferences(MODE_PRIVATE).getInt("last_page_$id", 0)

        b.canvas.listener = this
        wireToolbar()
        applyPen()
        loadPages(pageIndex)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_PAGE, pageIndex)
    }

    override fun onResume() {
        super.onResume()
        if (::notebook.isInitialized) showTitle()
        b.canvas.setInputPaused(false)
    }

    override fun onPause() {
        b.canvas.setInputPaused(true)
        super.onPause()
        if (::notebook.isInitialized) {
            getPreferences(MODE_PRIVATE).edit().putInt("last_page_${notebook.id}", pageIndex).apply()
        }
    }

    override fun onStop() {
        super.onStop()
        AutoBackup.backupSoon(this)
    }

    override fun onDestroy() {
        b.canvas.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ toolbar

    private fun wireToolbar() {
        b.back.setOnClickListener { finish() }
        b.subNotebooks.setOnClickListener {
            // Came from this notebook's list → just go back to it; otherwise open it.
            if (intent.getBooleanExtra(EXTRA_FROM_CONTENTS, false)) finish()
            else startActivity(NotebookContentsActivity.intent(this, notebook.id))
        }
        b.title.setOnClickListener { renameDialog() }
        penButtons.forEach { (pen, view) ->
            view.setOnClickListener {
                if (pens.pen == pen && !eraser) colorDialog() else { pens.pen = pen; eraser = false; applyPen() }
            }
        }
        b.eraser.setOnClickListener { eraser = !eraser; applyPen() }
        b.color.setOnClickListener { colorDialog() }
        b.width.setOnClickListener { widthDialog() }
        b.undo.setOnClickListener { doUndo() }
        b.redo.setOnClickListener { doRedo() }
        b.prev.setOnClickListener { goTo(pageIndex - 1) }
        b.next.setOnClickListener { if (pageIndex == pages.lastIndex) addPage(pageIndex + 1) else goTo(pageIndex + 1) }
        b.pageLabel.setOnClickListener { jumpDialog() }
        b.addPage.setOnClickListener { addPage(pageIndex + 1) }
        b.more.setOnClickListener { moreMenu(it) }
    }

    private fun applyPen() {
        val pen = pens.pen
        penButtons.forEach { (p, v) -> v.isSelected = p == pen && !eraser }
        b.eraser.isSelected = eraser
        val swatch = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(pens.color(pen))
            setStroke(3, Color.BLACK)
        }
        b.color.background = swatch
        b.width.text = formatWidth(pens.width(pen))
        b.canvas.setPen(pen, pens.color(pen), pens.width(pen))
        b.canvas.setEraserTool(eraser)
    }

    /** "Physics › Mechanics" so you always know which sub-notebook you're writing in. */
    private fun showTitle() {
        lifecycleScope.launch {
            val path = DbWriter.read { db.ancestry(notebook.id) }
            b.title.text = path.joinToString(" › ") { it.title }.ifEmpty { notebook.title }
            val subs = DbWriter.read { db.getNotebook(notebook.id)?.childCount ?: 0 }
            b.subNotebooks.text = if (subs > 0) "☰ Sub-notebooks ($subs)" else "☰ Sub-notebooks"
        }
    }

    private fun newSubNotebookDialog() {
        val input = android.widget.EditText(this).apply {
            hint = "Sub-notebook name"
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        show(AlertDialog.Builder(this).setTitle("New sub-notebook in “${notebook.title}”").setView(input)
            .setPositiveButton("Create & open") { _, _ ->
                val t = input.text.toString().trim().ifEmpty { "Untitled" }
                lifecycleScope.launch {
                    val id = DbWriter.read { db.createNotebook(t, pages.getOrNull(pageIndex)?.template ?: notebook.template, notebook.id) }
                    startActivity(intent(this@NotebookActivity, id))
                }
            }
            .setNegativeButton("Cancel", null).create())
    }

    private fun formatWidth(w: Float) = if (w % 1f == 0f) "${w.toInt()}" else "$w"

    private fun updateNav() {
        b.pageLabel.text = getString(R.string.page_of, pageIndex + 1, pages.size)
        b.prev.isEnabled = pageIndex > 0
        b.undo.isEnabled = undo.isNotEmpty()
        b.redo.isEnabled = redo.isNotEmpty()
        b.lowLatencyBadge.visibility = if (b.canvas.isLowLatency) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ pages

    private fun loadPages(targetIndex: Int) {
        lifecycleScope.launch {
            pages = DbWriter.read { db.listPages(notebook.id) }
            if (pages.isEmpty()) {
                DbWriter.read { db.insertPage(notebook.id, 0, notebook.template) }
                pages = DbWriter.read { db.listPages(notebook.id) }
            }
            showPage(targetIndex.coerceIn(0, pages.lastIndex))
        }
    }

    private fun showPage(index: Int) {
        pageIndex = index
        val page = pages[index]
        undo.clear(); redo.clear()
        lifecycleScope.launch {
            val strokes = DbWriter.read { db.loadStrokes(page.id) }
            if (pages.getOrNull(pageIndex)?.id != page.id) return@launch
            b.canvas.showPage(page.id, page.template, strokes)
            updateNav()
        }
        updateNav()
    }

    private fun goTo(index: Int) {
        if (index < 0 || index > pages.lastIndex || index == pageIndex) return
        showPage(index)
    }

    private fun addPage(position: Int) {
        val template = pages.getOrNull(pageIndex)?.template ?: notebook.template
        lifecycleScope.launch {
            DbWriter.read { db.insertPage(notebook.id, position, template) }
            pages = DbWriter.read { db.listPages(notebook.id) }
            showPage(position.coerceIn(0, pages.lastIndex))
        }
    }

    private fun deleteCurrentPage() {
        val page = pages[pageIndex]
        confirm("Delete page ${pageIndex + 1}?", "Its handwriting will be removed permanently.") {
            lifecycleScope.launch {
                DbWriter.read { db.deletePage(page) }
                val target = pageIndex.coerceAtMost(pages.size - 2)
                loadPages(target.coerceAtLeast(0))
            }
        }
    }

    override fun onSwipe(direction: Int) {
        if (direction > 0 && pageIndex == pages.lastIndex) addPage(pageIndex + 1) else goTo(pageIndex + direction)
    }

    // ------------------------------------------------------------------ ink events

    override fun onStrokeAdded(stroke: Stroke) {
        undo.addLast(Action.Draw(stroke)); redo.clear()
        trimUndo()
        DbWriter.write { db.insertStrokes(notebook.id, listOf(stroke)) }
        updateNav()
    }

    override fun onStrokesErased(strokes: List<Stroke>) {
        undo.addLast(Action.Erase(strokes)); redo.clear()
        trimUndo()
        DbWriter.write { db.deleteStrokes(notebook.id, strokes.map { it.id }) }
        updateNav()
    }

    private fun trimUndo() { while (undo.size > 200) undo.removeFirst() }

    private fun doUndo() {
        val a = undo.removeLastOrNull() ?: return
        when (a) {
            is Action.Draw -> {
                b.canvas.removeStrokes(setOf(a.stroke.id))
                DbWriter.write { db.deleteStrokes(notebook.id, listOf(a.stroke.id)) }
            }
            is Action.Erase -> {
                b.canvas.addStrokes(a.strokes)
                DbWriter.write { db.insertStrokes(notebook.id, a.strokes) }
            }
        }
        redo.addLast(a)
        updateNav()
    }

    private fun doRedo() {
        val a = redo.removeLastOrNull() ?: return
        when (a) {
            is Action.Draw -> {
                b.canvas.addStrokes(listOf(a.stroke))
                DbWriter.write { db.insertStrokes(notebook.id, listOf(a.stroke)) }
            }
            is Action.Erase -> {
                b.canvas.removeStrokes(a.strokes.map { it.id }.toSet())
                DbWriter.write { db.deleteStrokes(notebook.id, a.strokes.map { it.id }) }
            }
        }
        undo.addLast(a)
        updateNav()
    }

    private fun clearPage() {
        val all = b.canvas.currentStrokes()
        if (all.isEmpty()) return
        confirm("Clear this page?", "You can undo this.") {
            b.canvas.removeStrokes(all.map { it.id }.toSet())
            onStrokesErased(all)
        }
    }

    // ------------------------------------------------------------------ dialogs

    /** Shows a dialog with pen input paused so ink can't land on top of it. */
    private fun show(dialog: Dialog) {
        b.canvas.setInputPaused(true)
        dialog.setOnDismissListener { b.canvas.setInputPaused(false); applyPen() }
        dialog.show()
    }

    private fun colorDialog() {
        val pen = pens.pen
        val grid = GridLayout(this).apply {
            columnCount = 5
            setPadding(dp(16), dp(16), dp(16), dp(8))
        }
        lateinit var dialog: AlertDialog
        PenSettings.PALETTE.forEachIndexed { i, c ->
            val v = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(c)
                    setStroke(if (c == pens.color(pen)) dp(4) else dp(1), Color.BLACK)
                }
                contentDescription = PenSettings.PALETTE_NAMES[i]
                setOnClickListener { pens.setColor(pen, c); dialog.dismiss() }
            }
            grid.addView(v, GridLayout.LayoutParams().apply {
                width = dp(52); height = dp(52); setMargins(dp(8), dp(8), dp(8), dp(8))
            })
        }
        dialog = AlertDialog.Builder(this).setTitle("${pen.label} colour").setView(grid)
            .setNegativeButton("Close", null).create()
        show(dialog)
    }

    private fun widthDialog() {
        val pen = pens.pen
        val labels = PenSettings.WIDTHS.map { formatWidth(it) }.toTypedArray()
        val current = PenSettings.WIDTHS.indexOfFirst { it == pens.width(pen) }
        val dialog = AlertDialog.Builder(this).setTitle("${pen.label} thickness")
            .setSingleChoiceItems(labels, current) { d, which ->
                pens.setWidth(pen, PenSettings.WIDTHS[which]); d.dismiss()
            }
            .setNegativeButton("Close", null).create()
        show(dialog)
    }

    private fun jumpDialog() {
        val labels = Array(pages.size) { "Page ${it + 1}" }
        show(AlertDialog.Builder(this).setTitle("Go to page")
            .setSingleChoiceItems(labels, pageIndex) { d, which -> d.dismiss(); goTo(which) }
            .create())
    }

    private fun templateDialog() {
        val labels = PageTemplate.entries.map { it.label }.toTypedArray()
        val page = pages[pageIndex]
        show(AlertDialog.Builder(this).setTitle("Page background")
            .setSingleChoiceItems(labels, page.template.ordinal) { d, which ->
                d.dismiss()
                val t = PageTemplate.entries[which]
                pages = pages.toMutableList().also { it[pageIndex] = page.copy(template = t) }
                b.canvas.setTemplate(t)
                DbWriter.write { db.setPageTemplate(page.id, t); db.setNotebookTemplate(notebook.id, t) }
                notebook = notebook.copy(template = t)
            }.create())
    }

    private fun renameDialog() {
        val input = android.widget.EditText(this).apply {
            setText(notebook.title); setSelection(text.length)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        show(AlertDialog.Builder(this).setTitle("Rename notebook").setView(input)
            .setPositiveButton("Save") { _, _ ->
                val t = input.text.toString().trim().ifEmpty { notebook.title }
                notebook = notebook.copy(title = t)
                DbWriter.write { db.renameNotebook(notebook.id, t) }
                showTitle()
            }
            .setNegativeButton("Cancel", null).create())
    }

    private fun confirm(title: String, message: String, onYes: () -> Unit) {
        show(AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("OK") { _, _ -> onYes() }
            .setNegativeButton("Cancel", null).create())
    }

    private fun moreMenu(anchor: View) {
        b.canvas.setInputPaused(true)
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "Insert page before")
            menu.add(0, 2, 0, "Delete this page")
            menu.add(0, 3, 0, "Clear this page")
            menu.add(0, 4, 0, "Page background…")
            menu.add(0, 5, 0, "Refresh screen (clear ghosting)")
            menu.add(0, 6, 0, "Export as PDF (with sub-notebooks)…")
            menu.add(0, 7, 0, "Rename notebook…")
            menu.add(0, 8, 0, "New sub-notebook…")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> addPage(pageIndex)
                    2 -> deleteCurrentPage()
                    3 -> clearPage()
                    4 -> templateDialog()
                    5 -> b.canvas.deepRefresh()
                    6 -> exportPdf.launch(PdfExporter.fileNameFor(notebook))
                    7 -> renameDialog()
                    8 -> newSubNotebookDialog()
                }
                true
            }
            setOnDismissListener { b.canvas.setInputPaused(false) }
            show()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

}
