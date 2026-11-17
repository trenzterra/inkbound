package com.onyxnotes.ui

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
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
import com.onyxnotes.data.OutlineEntry
import com.onyxnotes.data.Page
import com.onyxnotes.data.PdfLink
import com.onyxnotes.data.PageSizes
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import com.onyxnotes.databinding.ActivityNotebookBinding
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.ink.InkCanvasView
import com.onyxnotes.pdf.PageComposer
import com.onyxnotes.pdf.PdfStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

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

    // Imported-PDF state for the page on screen.
    private var pdfLinks: List<PdfLink> = emptyList()
    private var pdfRect: RectF? = null
    private var pdfUuid: String? = null
    /** Pages to return to after following links ("back"). */
    private val linkHistory = ArrayDeque<Int>()

    private val penButtons by lazy {
        mapOf(
            PenType.BALLPOINT to b.penBallpoint, PenType.FOUNTAIN to b.penFountain,
            PenType.PENCIL to b.penPencil, PenType.MARKER to b.penMarker, PenType.BRUSH to b.penBrush,
        )
    }

    private val exportPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        uri ?: return@registerForActivityResult
        b.canvas.setInputPaused(true)
        NotebookActions.exportWithProgress(this, notebook, uri) { b.canvas.setInputPaused(false) }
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
        applyToolbarPosition(toolbarPosition())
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
        b.colorButton.setOnClickListener { colorDialog() }
        b.width.setOnClickListener { widthDialog() }
        b.undo.setOnClickListener { doUndo() }
        b.redo.setOnClickListener { doRedo() }
        b.prev.setOnClickListener { goTo(pageIndex - 1) }
        b.next.setOnClickListener { if (pageIndex == pages.lastIndex) addPage(pageIndex + 1) else goTo(pageIndex + 1) }
        b.pageLabel.setOnClickListener { pagePicker() }
        b.addPage.setOnClickListener { addPage(pageIndex + 1) }
        b.more.setOnClickListener { moreMenu(it) }
        b.linkBack.setOnClickListener { linkHistory.removeLastOrNull()?.let { goTo(it) }; updateNav() }
        b.toc.setOnClickListener { tocDialog() }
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
        b.width.setImageDrawable(
            StrokeSampleDrawable(pen, pens.color(pen), StrokeSampleDrawable.previewPx(pens.width(pen), resources.displayMetrics.density))
        )
        b.canvas.setPen(pen, pens.color(pen), pens.width(pen))
        b.canvas.setEraserTool(eraser)
    }

    /** "Physics › Mechanics" so you always know which sub-notebook you're writing in. */
    private fun showTitle() {
        lifecycleScope.launch {
            val path = DbWriter.read { db.ancestry(notebook.id) }
            b.title.text = path.joinToString(" › ") { it.title }.ifEmpty { notebook.title }
            val subs = DbWriter.read { db.getNotebook(notebook.id)?.childCount ?: 0 }
            b.subNotebooks.contentDescription = if (subs > 0) "Sub-notebooks ($subs)" else "Sub-notebooks"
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
                    val id = DbWriter.read { db.createNotebook(t, pages.getOrNull(pageIndex)?.template ?: notebook.template, notebook.id, PageSizes.newPageHeight(this@NotebookActivity)) }
                    startActivity(intent(this@NotebookActivity, id))
                }
            }
            .setNegativeButton("Cancel", null).create())
    }

    private fun updateNav() {
        b.pageLabel.text = getString(R.string.page_of, pageIndex + 1, pages.size)
        b.prev.isEnabled = pageIndex > 0
        b.undo.isEnabled = undo.isNotEmpty()
        b.redo.isEnabled = redo.isNotEmpty()
        b.linkBack.visibility = if (linkHistory.isEmpty()) View.GONE else View.VISIBLE
        linkHistory.lastOrNull()?.let { b.linkBack.contentDescription = "Back to page ${it + 1}" }
        b.lowLatencyBadge.visibility = if (b.canvas.isLowLatency) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ pages

    private fun loadPages(targetIndex: Int) {
        lifecycleScope.launch {
            pages = DbWriter.read { db.listPages(notebook.id) }
            if (pages.isEmpty()) {
                DbWriter.read { db.insertPage(notebook.id, 0, notebook.template, PageSizes.newPageHeight(this@NotebookActivity)) }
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
            val rect = DbWriter.read { PageComposer.pdfRect(this@NotebookActivity, page) }
            val uuid = page.docId?.let { DbWriter.read { db.getDocument(it)?.uuid } }
            val links = page.docId?.let { DbWriter.read { db.docLinks(it, page.docPage) } }.orEmpty()
            // Render the PDF page off the main thread, then show everything in one screen refresh.
            val bmp = if (rect != null && uuid != null) renderPdf(uuid, page.docPage, rect) else null
            if (pages.getOrNull(pageIndex)?.id != page.id) return@launch
            pdfRect = rect; pdfUuid = uuid; pdfLinks = links
            b.canvas.showPage(page.id, page.template, strokes, bmp, rect, page.width, page.height)
            updateNav()
            updateToc(page)
            prefetch(index + 1)
        }
        updateNav()
    }

    private suspend fun renderPdf(uuid: String, docPage: Int, rect: RectF) = withContext(Dispatchers.IO) {
        val s = b.canvas.pxPerUnit
        PdfStore.render(this@NotebookActivity, uuid, docPage, (rect.width() * s).roundToInt(), (rect.height() * s).roundToInt())
    }

    /** Renders the next PDF page in the background so turning the page is instant. */
    private fun prefetch(index: Int) {
        val page = pages.getOrNull(index) ?: return
        val docId = page.docId ?: return
        lifecycleScope.launch {
            val rect = DbWriter.read { PageComposer.pdfRect(this@NotebookActivity, page) } ?: return@launch
            val uuid = DbWriter.read { db.getDocument(docId)?.uuid } ?: return@launch
            renderPdf(uuid, page.docPage, rect)
        }
    }

    override fun onViewportChanged(w: Int, h: Int) = PageSizes.rememberViewport(this, w, h)

    override fun onPageScaleChanged(pxPerUnit: Float) {
        val rect = pdfRect ?: return
        val uuid = pdfUuid ?: return
        val page = pages.getOrNull(pageIndex) ?: return
        lifecycleScope.launch {
            val bmp = renderPdf(uuid, page.docPage, rect)
            if (pages.getOrNull(pageIndex)?.id == page.id) b.canvas.setPdfBitmap(bmp)
        }
    }

    // ------------------------------------------------------------------ PDF links & contents

    /** Finger tap on the page: follow a PDF link if there is one under the finger. */
    override fun onTap(pageX: Float, pageY: Float): Boolean {
        val rect = pdfRect ?: return false
        if (pdfLinks.isEmpty()) return false
        val nx = (pageX - rect.left) / rect.width()
        val ny = (pageY - rect.top) / rect.height()
        val slop = 0.012f // be generous: fingers are wider than a link's text
        val hit = pdfLinks
            .filter { nx >= it.left - slop && nx <= it.right + slop && ny >= it.top - slop && ny <= it.bottom + slop }
            .minByOrNull { (it.right - it.left) * (it.bottom - it.top) } ?: return false
        val page = pages[pageIndex]
        when {
            hit.targetPage != null -> jumpToDocPage(page.docId!!, hit.targetPage, remember = true)
            hit.uri != null -> openExternal(hit.uri)
        }
        return true
    }

    private fun jumpToDocPage(docId: Long, docPage: Int, remember: Boolean) {
        val target = pages.indexOfFirst { it.docId == docId && it.docPage == docPage }
        if (target < 0) { toast("That page of the PDF has been deleted from this notebook"); return }
        if (target == pageIndex) return
        if (remember) {
            linkHistory.addLast(pageIndex)
            while (linkHistory.size > 30) linkHistory.removeFirst()
        }
        goTo(target)
    }

    private fun openExternal(uri: String) {
        show(AlertDialog.Builder(this).setTitle("Open link?").setMessage(uri)
            .setPositiveButton("Open") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
                } catch (e: ActivityNotFoundException) {
                    toast("No app on this device can open this link")
                }
            }
            .setNegativeButton("Cancel", null).create())
    }

    private var tocEntries: List<OutlineEntry> = emptyList()
    private var tocDocId: Long? = null

    private fun updateToc(page: Page) {
        val docId = page.docId
        if (docId == tocDocId) { b.toc.visibility = if (tocEntries.isEmpty()) View.GONE else View.VISIBLE; return }
        lifecycleScope.launch {
            tocEntries = docId?.let { DbWriter.read { db.docOutline(it) } }.orEmpty()
            tocDocId = docId
            b.toc.visibility = if (tocEntries.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    /** The imported PDF's own table of contents (bookmarks). */
    private fun tocDialog() {
        val docId = tocDocId ?: return
        val current = pages.getOrNull(pageIndex)?.docPage ?: 0
        val labels = tocEntries.map { "    ".repeat(it.level.coerceAtMost(6)) + it.title + "   · p.${it.targetPage + 1}" }.toTypedArray()
        val selected = tocEntries.indexOfLast { it.targetPage <= current }
        show(AlertDialog.Builder(this).setTitle("Contents")
            .setSingleChoiceItems(labels, selected) { d, which ->
                d.dismiss(); jumpToDocPage(docId, tocEntries[which].targetPage, remember = true)
            }
            .setNegativeButton("Close", null).create())
    }

    private fun goTo(index: Int) {
        if (index < 0 || index > pages.lastIndex || index == pageIndex) return
        showPage(index)
    }

    private fun addPage(position: Int) {
        val template = pages.getOrNull(pageIndex)?.template ?: notebook.template
        lifecycleScope.launch {
            DbWriter.read { db.insertPage(notebook.id, position, template, PageSizes.newPageHeight(this@NotebookActivity)) }
            pages = DbWriter.read { db.listPages(notebook.id) }
            showPage(position.coerceIn(0, pages.lastIndex))
        }
    }

    private fun deleteCurrentPage() {
        val page = pages[pageIndex]
        confirm("Delete page ${pageIndex + 1}?", "Its handwriting will be removed permanently.") {
            lifecycleScope.launch {
                DbWriter.read { db.deletePage(page); PdfStore.deleteOrphans(this@NotebookActivity) }
                linkHistory.clear()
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

    /** Thickness picker: each option is drawn as a sample stroke in the pen's colour. */
    private fun widthDialog() {
        val pen = pens.pen
        val density = resources.displayMetrics.density
        lateinit var dialog: AlertDialog
        val list = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        for (w in PenSettings.WIDTHS) {
            val row = android.widget.ImageView(this).apply {
                setImageDrawable(StrokeSampleDrawable(pen, pens.color(pen), StrokeSampleDrawable.previewPx(w, density)))
                setBackgroundResource(R.drawable.tool_bg_flat)
                isSelected = w == pens.width(pen)
                setPadding(dp(18), dp(6), dp(18), dp(6))
                contentDescription = "Thickness $w"
                setOnClickListener { pens.setWidth(pen, w); dialog.dismiss() }
            }
            list.addView(row, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(46)))
        }
        dialog = AlertDialog.Builder(this).setTitle("${pen.label} thickness")
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setNegativeButton("Close", null).create()
        show(dialog)
    }

    private fun dateDialog() {
        show(NotebookActions.datePicker(this, notebook.datedAt) { picked ->
            notebook = notebook.copy(datedAt = picked)
            DbWriter.write { db.setNotebookDate(notebook.id, picked) }
            toast("Notebook dated ${java.text.DateFormat.getDateInstance().format(java.util.Date(picked))}")
        })
    }

    private fun pagePicker() {
        show(PagePickerDialog(this, pages, pageIndex) { goTo(it) })
    }

    // ------------------------------------------------------------------ toolbar position

    private enum class ToolbarPosition(val label: String) { TOP("Top"), LEFT("Left side"), RIGHT("Right side") }

    private fun toolbarPosition() = runCatching {
        ToolbarPosition.valueOf(getSharedPreferences("editor", MODE_PRIVATE).getString("toolbar", null)!!)
    }.getOrDefault(ToolbarPosition.TOP)

    /** Moves the pens & tools strip to the top, or into a column on the left or right. */
    private fun applyToolbarPosition(pos: ToolbarPosition) {
        val tools = b.tools
        (tools.parent as? android.view.ViewGroup)?.removeView(tools)
        val side = pos != ToolbarPosition.TOP
        tools.orientation = if (side) android.widget.LinearLayout.VERTICAL else android.widget.LinearLayout.HORIZONTAL
        tools.setPadding(dp(if (side) 4 else 8), dp(2), dp(if (side) 4 else 8), dp(4))
        // Divider and spacing follow the strip's direction.
        b.toolDivider.layoutParams = android.widget.LinearLayout.LayoutParams(
            if (side) dp(40) else dp(1), if (side) dp(1) else dp(40)
        ).apply {
            if (side) { topMargin = dp(6); bottomMargin = dp(8); gravity = android.view.Gravity.CENTER_HORIZONTAL }
            else { marginStart = dp(4); marginEnd = dp(10) }
        }
        for (v in listOf(b.penBallpoint, b.penFountain, b.penPencil, b.penBrush, b.penMarker, b.eraser)) {
            (v.layoutParams as android.view.ViewGroup.MarginLayoutParams).apply {
                marginEnd = if (side) 0 else dp(4); bottomMargin = if (side) dp(4) else 0
            }
        }
        (b.width.layoutParams as android.view.ViewGroup.MarginLayoutParams).apply {
            marginStart = if (side) 0 else dp(4); topMargin = if (side) dp(4) else 0
        }
        b.lowLatencyBadge.maxWidth = if (side) dp(70) else Int.MAX_VALUE
        b.lowLatencyBadge.textSize = if (side) 10f else 13f
        val lp = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        when (pos) {
            ToolbarPosition.TOP -> b.topDock.addView(tools, lp)
            ToolbarPosition.LEFT -> b.leftDock.addView(tools, lp)
            ToolbarPosition.RIGHT -> b.rightDock.addView(tools, lp)
        }
        b.topDock.visibility = if (pos == ToolbarPosition.TOP) View.VISIBLE else View.GONE
        b.leftDock.visibility = if (pos == ToolbarPosition.LEFT) View.VISIBLE else View.GONE
        b.leftRule.visibility = b.leftDock.visibility
        b.rightDock.visibility = if (pos == ToolbarPosition.RIGHT) View.VISIBLE else View.GONE
        b.rightRule.visibility = b.rightDock.visibility
    }

    private fun toolbarDialog() {
        val options = ToolbarPosition.entries
        show(AlertDialog.Builder(this).setTitle("Pens & tools toolbar")
            .setSingleChoiceItems(options.map { it.label }.toTypedArray(), options.indexOf(toolbarPosition())) { d, w ->
                getSharedPreferences("editor", MODE_PRIVATE).edit().putString("toolbar", options[w].name).apply()
                applyToolbarPosition(options[w])
                d.dismiss()
            }.create())
    }

    // ------------------------------------------------------------------ page shape

    /**
     * Gives this notebook's handwritten pages the shape of the screen (no side margins). PDF pages
     * keep the PDF's shape; a page keeps its size if shortening it would cut off writing.
     */
    private fun fitPagesToScreen() {
        val target = PageSizes.newPageHeight(this)
        lifecycleScope.launch {
            var changed = 0; var kept = 0
            DbWriter.read {
                for (p in db.listPages(notebook.id)) {
                    if (p.docId != null || kotlin.math.abs(p.height - target) < 0.5f) continue
                    val lowest = db.loadStrokes(p.id).maxOfOrNull { it.bounds.bottom - it.width * 1.5f } ?: 0f
                    if (lowest > target) { kept++; continue }
                    db.setPageHeight(p.id, target); changed++
                }
            }
            pages = DbWriter.read { db.listPages(notebook.id) }
            showPage(pageIndex.coerceIn(0, pages.lastIndex))
            toast(when {
                changed == 0 && kept == 0 -> "All pages already fit the screen"
                kept == 0 -> "$changed page(s) now fit the screen"
                else -> "$changed page(s) now fit the screen; $kept kept their size so no writing is cut off"
            })
        }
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
            menu.add(0, 9, 0, "Change notebook date…")
            menu.add(0, 10, 0, "Go to page…")
            menu.add(0, 11, 0, "Toolbar position (top / side)…")
            menu.add(0, 12, 0, "Fit pages to screen")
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
                    9 -> dateDialog()
                    10 -> pagePicker()
                    11 -> toolbarDialog()
                    12 -> fitPagesToScreen()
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
