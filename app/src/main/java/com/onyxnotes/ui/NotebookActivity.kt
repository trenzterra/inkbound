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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.onyxnotes.R
import com.onyxnotes.backup.AutoBackup
import com.onyxnotes.data.BackgroundStyle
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
import com.onyxnotes.data.TextBox
import com.onyxnotes.databinding.ActivityNotebookBinding
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.audio.AudioFiles
import com.onyxnotes.audio.AudioPlayer
import com.onyxnotes.audio.AudioTimeline
import com.onyxnotes.audio.Recording
import com.onyxnotes.audio.RecordingService
import com.onyxnotes.ink.InkCanvasView
import com.onyxnotes.ink.TextRenderer
import com.onyxnotes.data.IdGen
import androidx.lifecycle.repeatOnLifecycle
import com.onyxnotes.ink.InkClipboard
import com.onyxnotes.ink.Selection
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
        private const val EXTRA_PLAY_UUID = "play_uuid"
        private const val EXTRA_PLAY_MS = "play_ms"
        fun intent(c: Context, notebookId: Long, fromContents: Boolean = false) =
            Intent(c, NotebookActivity::class.java).putExtra(EXTRA_ID, notebookId)
                .putExtra(EXTRA_FROM_CONTENTS, fromContents)
        /** Opens a notebook and plays one of its clips from [fromMs] (e.g. a transcript search result). */
        fun playIntent(c: Context, notebookId: Long, clipUuid: String, fromMs: Long) =
            intent(c, notebookId).putExtra(EXTRA_PLAY_UUID, clipUuid).putExtra(EXTRA_PLAY_MS, fromMs)
    }

    private sealed class Action {
        class Add(val strokes: List<Stroke>) : Action()
        class Erase(val strokes: List<Stroke>) : Action()
        /** Strokes changed in place (moved / recoloured). */
        class Replace(val before: List<Stroke>, val after: List<Stroke>) : Action()
        /** Area erase: [removed] strokes became [added] (what was left of them). */
        class Split(val removed: List<Stroke>, val added: List<Stroke>) : Action()
        /** Text boxes: [before] were replaced by [after] (either may be empty: added / deleted). */
        class Texts(val before: List<TextBox>, val after: List<TextBox>) : Action()
    }

    private lateinit var b: ActivityNotebookBinding
    private lateinit var db: NotesDatabase
    private lateinit var pens: PenSettings
    private lateinit var notebook: Notebook
    private var pages: List<Page> = emptyList()
    private var pageIndex = 0
    private var eraser = false
    private var selecting = false
    private var listening = false
    private var texting = false
    /** A transcript waiting to be placed with the next Text-tool tap. */
    private var pendingText: String? = null

    // Audio
    private val player = AudioPlayer()
    private var playerOpen = false
    private var seeking = false
    private var recordings: List<Recording> = emptyList()
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            updateRecordingUi(); updatePlayerUi()
            // The timer and player change every second: make sure the e-ink panel shows it.
            if (RecordingService.state.value.active || playerOpen) b.canvas.refreshRegionOf(b.navRow.parent as View, fast = true)
            ticker.postDelayed(this, 1000)
        }
    }
    private val askMic = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[android.Manifest.permission.RECORD_AUDIO] == true) startRecording()
        else toast("OnyxNotes needs access to the microphone to record audio")
    }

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

    private val importClip = registerForActivityResult(Pickers.GetFile()) { uri ->
        uri ?: return@registerForActivityResult
        val pageUuid = pages.getOrNull(pageIndex)?.uuid
        lifecycleScope.launch {
            val r = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    DbWriter.read { AudioFiles.importFile(this@NotebookActivity, uri, notebook.id, pageUuid) }
                }
            }
            r.onSuccess { toast("Added clip “${it.title}” (${RecordingService.formatTime(it.durationMs)})"); refreshRecordings(); AutoBackup.backupSoon(this@NotebookActivity); clipsDialog() }
             .onFailure { toast("Couldn't add that file: ${it.message}") }
        }
    }
    private var clipToSave: Recording? = null
    private val saveClip = registerForActivityResult(Pickers.CreateTypedDocument()) { uri ->
        val r = clipToSave ?: return@registerForActivityResult
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val res = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    contentResolver.openOutputStream(uri, "wt")!!.use { o -> AudioFiles.fileFor(this@NotebookActivity, r).inputStream().use { it.copyTo(o) } }
                }
            }
            toast(if (res.isSuccess) "Saved “${r.title}”" else "Couldn't save: ${res.exceptionOrNull()?.message}")
        }
    }
    private val saveAllClips = registerForActivityResult(Pickers.OpenDocumentTree()) { tree ->
        tree ?: return@registerForActivityResult
        lifecycleScope.launch {
            val res = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val clips = DbWriter.read { db.listRecordings(notebook.id) }.filter { it.finished }
                    AudioFiles.saveAll(this@NotebookActivity, clips, tree, notebook.title)
                }
            }
            res.onSuccess { (n, where) -> toast("Saved $n clip${if (n == 1) "" else "s"} to $where") }
               .onFailure { toast("Couldn't save the clips: ${it.message}") }
        }
    }

    private val exportPdf = registerForActivityResult(Pickers.CreateDocument("application/pdf")) { uri ->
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
        // Planner left open overnight: start the new day (and carry over unfinished tasks).
        if (isPlanner && plannerCheckedDay != null && plannerCheckedDay != com.onyxnotes.data.Planner.today()) openPlannerToday()
        b.canvas.setInputPaused(false)
        ticker.post(tick)
        refreshRecordings()
    }

    // ------------------------------------------------------------------ staying responsive

    private val canvasRect = android.graphics.Rect()
    private val releaseUiHold = Runnable { b.canvas.holdInputForUi(false) }

    /**
     * Touches outside the page (toolbars, player, selection bar) pause the pen layer for a moment
     * so the buttons respond and redraw at once.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            b.canvas.getGlobalVisibleRect(canvasRect)
            if (!canvasRect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                ticker.removeCallbacks(releaseUiHold)
                b.canvas.holdInputForUi(true)
            }
        }
        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP || ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
            ticker.removeCallbacks(releaseUiHold)
            ticker.postDelayed(releaseUiHold, 350) // let the button's screen update finish first
            if (!canvasRect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                ticker.removeCallbacks(refreshToolbars)
                ticker.postDelayed(refreshToolbars, 150)
            }
        }
        return handled
    }

    /**
     * Asks the e-ink panel to redraw the toolbars. The Boox pen mode can hold back their screen
     * updates; this is a direct request to the panel and doesn't touch the pen layer.
     */
    private val refreshToolbars = Runnable {
        for (v in listOf(b.navRow.parent as View, b.topDock, b.leftDock, b.rightDock)) {
            if (v.visibility == View.VISIBLE && v.isShown) b.canvas.refreshRegionOf(v)
        }
    }

    /** Pen input just happened. */
    private fun penActivity() = b.canvas.markPenInput()

    override fun onPause() {
        // Leaving the planner: an untouched draft page (e.g. today's, if nothing was written) goes.
        if (isFinishing && isPlanner) { val nb = notebook.id; DbWriter.write { db.discardDrafts(nb) } }
        ticker.removeCallbacks(tick)
        ticker.removeCallbacks(releaseUiHold); ticker.removeCallbacks(refreshToolbars)
        b.canvas.holdInputForUi(false)
        b.canvas.setInputPaused(true)
        super.onPause()
        if (::notebook.isInitialized) {
            getPreferences(MODE_PRIVATE).edit().putInt("last_page_${notebook.id}", pageIndex).apply()
        }
    }

    override fun onStop() {
        super.onStop()
        player.pause() // playback stops when you leave the notebook; recording carries on
        AutoBackup.backupSoon(this)
    }

    override fun onDestroy() {
        player.release()
        b.canvas.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ toolbar

    private fun wireToolbar() {
        b.back.setOnClickListener { finish() }
        b.mic.setOnClickListener { micClicked(it) }
        b.clips.setOnClickListener { clipsDialog() }
        b.recLabel.setOnClickListener { recordingMenu(it) }
        b.playerClose.setOnClickListener { closePlayer() }
        b.playerPlay.setOnClickListener { player.toggle(); updatePlayerUi() }
        b.playerBack.setOnClickListener { player.skip(-15_000); updatePlayerUi() }
        b.playerFwd.setOnClickListener { player.skip(15_000); updatePlayerUi() }
        b.playerList.setOnClickListener { clipsDialog() }
        b.playerSeek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) b.playerTime.text = "${RecordingService.formatTime(p * 1000L)} / ${RecordingService.formatTime(player.durationMs)}"
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar) { seeking = true }
            override fun onStopTrackingTouch(sb: android.widget.SeekBar) { seeking = false; player.seekTo(sb.progress * 1000L); updatePlayerUi() }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                RecordingService.state.collect { updateRecordingUi(); refreshRecordings() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                var wasActive = false
                com.onyxnotes.transcribe.TranscribeService.state.collect { st ->
                    if (wasActive && !st.active) {
                        refreshRecordings()
                        st.lastError?.let { toast("Transcription stopped: $it") }
                    }
                    wasActive = st.active
                }
            }
        }
        intent.getStringExtra(EXTRA_PLAY_UUID)?.let { uuid ->
            val ms = intent.getLongExtra(EXTRA_PLAY_MS, 0)
            intent.removeExtra(EXTRA_PLAY_UUID)
            lifecycleScope.launch {
                DbWriter.read { db.listRecordings(notebook.id) }.firstOrNull { it.uuid == uuid }?.let { openPlayer(it, ms) }
            }
        }
        b.subNotebooks.setOnClickListener {
            // Came from this notebook's list → just go back to it; otherwise open it.
            if (intent.getBooleanExtra(EXTRA_FROM_CONTENTS, false)) finish()
            else startActivity(NotebookContentsActivity.intent(this, notebook.id))
        }
        b.title.setOnClickListener { renameDialog() }
        penButtons.forEach { (pen, view) ->
            view.setOnClickListener {
                if (pens.pen == pen && !eraser && !selecting && !listening && !texting) colorDialog() else { pens.pen = pen; eraser = false; selecting = false; listening = false; texting = false; applyPen() }
            }
        }
        b.eraser.setOnClickListener {
            // Tap once to pick the eraser; tap it again for its options.
            if (eraser) eraserDialog() else { eraser = true; selecting = false; listening = false; texting = false; applyPen() }
        }
        b.eraser.setOnLongClickListener { eraserDialog(); true }
        b.selectTool.setOnClickListener { selecting = !selecting; eraser = false; listening = false; texting = false; applyPen() }
        b.textTool.setOnClickListener {
            texting = !texting; eraser = false; selecting = false; listening = false
            if (!texting) pendingText = null
            applyPen()
            if (texting) toast("Text: tap the page with the pen to type there; tap a text to edit it, or drag it to move it.")
        }
        b.listenTool.setOnClickListener {
            listening = !listening; eraser = false; selecting = false; texting = false; applyPen()
            if (listening) toast("Listen: tap writing with the pen to hear what was said when you wrote it. Pick a pen to write again.")
        }
        b.selDone.setOnClickListener { selecting = false; applyPen() }
        b.selCopy.setOnClickListener { copySelection() }
        b.selHear.setOnClickListener {
            val sel = b.canvas.selectedStrokes.toList()
            selecting = false; applyPen()
            playAudioFor(sel)
        }
        b.selCut.setOnClickListener { copySelection(); deleteSelection() }
        b.selDelete.setOnClickListener { deleteSelection() }
        b.selPaste.setOnClickListener { paste() }
        b.selDuplicate.setOnClickListener { duplicateSelection() }
        b.selColour.setOnClickListener { colorDialog() }
        b.colorButton.setOnClickListener { colorDialog() }
        b.width.setOnClickListener { widthDialog() }
        b.undo.setOnClickListener { doUndo() }
        b.redo.setOnClickListener { doRedo() }
        b.prev.setOnClickListener { goTo(pageIndex - 1) }
        b.next.setOnClickListener { if (pageIndex == pages.lastIndex) addPage(pageIndex + 1) else goTo(pageIndex + 1) }
        b.pageLabel.setOnClickListener { pagePicker() }
        b.addPage.setOnClickListener { addPage(pageIndex + 1, it) }
        b.calendar.setOnClickListener { calendarDialog(pages.getOrNull(pageIndex)?.day?.let { com.onyxnotes.data.Planner.parse(it) } ?: java.time.LocalDate.now()) }
        b.more.setOnClickListener { moreMenu(it) }
        b.linkBack.setOnClickListener { linkHistory.removeLastOrNull()?.let { goTo(it) }; updateNav() }
        b.toc.setOnClickListener { tocDialog() }
    }

    private fun applyPen() {
        val pen = pens.pen
        penButtons.forEach { (p, v) -> v.isSelected = p == pen && !eraser && !selecting && !listening && !texting }
        b.eraser.isSelected = eraser
        b.selectTool.isSelected = selecting
        b.listenTool.isSelected = listening
        b.textTool.isSelected = texting
        updateTopRow()
        b.canvas.setSelectTool(selecting)
        updateSelectionBar()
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
        b.canvas.setTapTool(when { listening -> InkCanvasView.TapTool.LISTEN; texting -> InkCanvasView.TapTool.TEXT; else -> InkCanvasView.TapTool.NONE })
        b.canvas.eraseWholeStrokes = pens.eraseWholeStrokes
        b.canvas.eraserRadius = pens.eraserRadius
        b.eraser.text = if (pens.eraseWholeStrokes) "Eraser" else "Erase area"
    }

    private fun eraserDialog() {
        val modes = arrayOf("Erase whole strokes\nTouch a stroke to remove all of it", "Erase only where touched\nLike a real eraser: removes just the parts you rub out")
        val view = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), 0) }
        val modeGroup = android.widget.RadioGroup(this)
        modes.forEachIndexed { i, m ->
            modeGroup.addView(android.widget.RadioButton(this).apply { id = 100 + i; text = m; textSize = 16f; setPadding(dp(8), dp(10), dp(8), dp(10)) })
        }
        modeGroup.check(if (pens.eraseWholeStrokes) 100 else 101)
        view.addView(modeGroup)
        view.addView(android.widget.TextView(this).apply { text = "Size"; textSize = 15f; setPadding(dp(12), dp(14), dp(12), dp(4)) })
        val sizeGroup = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.HORIZONTAL }
        PenSettings.ERASER_SIZES.forEachIndexed { i, _ ->
            sizeGroup.addView(android.widget.RadioButton(this).apply { id = 200 + i; text = PenSettings.ERASER_SIZE_NAMES[i]; textSize = 15f; setPadding(dp(4), dp(10), dp(12), dp(10)) })
        }
        val cur = PenSettings.ERASER_SIZES.indices.minByOrNull { kotlin.math.abs(PenSettings.ERASER_SIZES[it] - pens.eraserRadius) } ?: 1
        sizeGroup.check(200 + cur)
        view.addView(android.widget.HorizontalScrollView(this).apply { addView(sizeGroup) })
        show(AlertDialog.Builder(this).setTitle("Eraser").setView(view)
            .setPositiveButton("OK") { _, _ ->
                pens.eraseWholeStrokes = modeGroup.checkedRadioButtonId == 100
                pens.eraserRadius = PenSettings.ERASER_SIZES[(sizeGroup.checkedRadioButtonId - 200).coerceIn(0, PenSettings.ERASER_SIZES.size - 1)]
                eraser = true; selecting = false; listening = false; texting = false
                applyPen()
            }.setNegativeButton("Cancel", null).create())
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
                    val id = DbWriter.read { db.createNotebook(t, pages.getOrNull(pageIndex)?.template ?: notebook.template, notebook.id, PageSizes.newPageHeight(this@NotebookActivity), pages.getOrNull(pageIndex)?.takeIf { it.docId == null }?.style ?: BackgroundPrefs.last(this@NotebookActivity)) }
                    startActivity(intent(this@NotebookActivity, id))
                }
            }
            .setNegativeButton("Cancel", null).create())
    }

    private fun updateNav() {
        val day = pages.getOrNull(pageIndex)?.day
        val sameDay = if (day != null) pages.filter { it.day == day } else emptyList()
        val nOf = if (sameDay.size > 1) " · ${sameDay.indexOfFirst { it.id == pages[pageIndex].id } + 1}/${sameDay.size}" else ""
        b.pageLabel.text = if (isPlanner && day != null) com.onyxnotes.data.Planner.shortLabel(day) + (if (day == com.onyxnotes.data.Planner.today()) " · today" else "") + nOf
                           else getString(R.string.page_of, pageIndex + 1, pages.size)
        b.calendar.visibility = if (isPlanner) View.VISIBLE else View.GONE
        b.prev.isEnabled = pageIndex > 0
        b.undo.isEnabled = undo.isNotEmpty()
        b.redo.isEnabled = redo.isNotEmpty()
        b.linkBack.visibility = if (linkHistory.isEmpty()) View.GONE else View.VISIBLE
        linkHistory.lastOrNull()?.let { b.linkBack.contentDescription = "Back to page ${it + 1}" }
    }

    // ------------------------------------------------------------------ pages

    private val isPlanner get() = ::notebook.isInitialized && notebook.template == PageTemplate.TASKS
    /** The day the planner last made sure today's page exists. */
    private var plannerCheckedDay: String? = null

    /**
     * Planner: makes sure today's page exists (carrying over yesterday's unfinished tasks) and
     * shows it. Called on opening and whenever the date has changed since.
     */
    private fun openPlannerToday() {
        val today = com.onyxnotes.data.Planner.today()
        plannerCheckedDay = today
        lifecycleScope.launch {
            val id = DbWriter.read { com.onyxnotes.data.Planner.pageForDay(db, notebook, today, PageSizes.newPageHeight(this@NotebookActivity)) }
            pages = DbWriter.read { db.listPages(notebook.id) }
            showPage(pages.indexOfFirst { it.id == id }.coerceAtLeast(0))
        }
    }

    /** Planner: copies [day]'s unfinished tasks to the next day now (not waiting for midnight). */
    private fun moveTasksToNextDay(day: String) {
        lifecycleScope.launch {
            val (id, n) = DbWriter.read { com.onyxnotes.data.Planner.carryToNextDay(db, notebook, day, PageSizes.newPageHeight(this@NotebookActivity)) }
            pages = DbWriter.read { db.listPages(notebook.id) }
            if (id == null) {
                toast("No unfinished tasks to move (tasks already moved, and ticked ones, stay).")
                showPage(pageIndex.coerceIn(0, pages.lastIndex)); return@launch
            }
            toast("Moved $n unfinished task${if (n == 1) "" else "s"} to ${com.onyxnotes.data.Planner.shortLabel(com.onyxnotes.data.Planner.parse(day).plusDays(1).toString())}. They're marked → here.")
            showPage(pages.indexOfFirst { it.id == id }.coerceAtLeast(0))
        }
    }

    /** Planner: goes to [day]'s page, making it if needed. */
    private fun goToDay(day: String) {
        lifecycleScope.launch {
            val id = DbWriter.read { com.onyxnotes.data.Planner.pageForDay(db, notebook, day, PageSizes.newPageHeight(this@NotebookActivity)) }
            pages = DbWriter.read { db.listPages(notebook.id) }
            showPage(pages.indexOfFirst { it.id == id }.coerceAtLeast(0))
        }
    }

    private fun loadPages(targetIndex: Int) {
        if (isPlanner && plannerCheckedDay == null) { openPlannerToday(); return }
        lifecycleScope.launch {
            pages = DbWriter.read { db.listPages(notebook.id) }
            if (pages.isEmpty()) {
                DbWriter.read { db.insertPage(notebook.id, 0, notebook.template, PageSizes.newPageHeight(this@NotebookActivity), BackgroundPrefs.last(this@NotebookActivity)) }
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
            val texts = DbWriter.read { db.loadTexts(page.id) }
            val rect = DbWriter.read { PageComposer.pdfRect(this@NotebookActivity, page) }
            val uuid = page.docId?.let { DbWriter.read { db.getDocument(it)?.uuid } }
            val links = page.docId?.let { DbWriter.read { db.docLinks(it, page.docPage) } }.orEmpty()
            // Render the PDF page off the main thread, then show everything in one screen refresh.
            val bmp = if (rect != null && uuid != null) renderPdf(uuid, page.docPage, rect) else null
            if (pages.getOrNull(pageIndex)?.id != page.id) return@launch
            pdfRect = rect; pdfUuid = uuid; pdfLinks = links
            b.canvas.showPage(page.id, page.template, strokes, bmp, rect, page.width, page.height, page.style, texts)
            // Planner: draft pages left without writing anything on them are removed.
            if (isPlanner && pages.any { it.draft && it.id != page.id }) {
                DbWriter.read { db.discardDrafts(notebook.id, keep = page.id) }
                pages = DbWriter.read { db.listPages(notebook.id) }
                pageIndex = pages.indexOfFirst { it.id == page.id }.coerceAtLeast(0)
            }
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
        if (playAudioForWritingAt(pageX, pageY)) return true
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

    private fun addPage(position: Int, anchor: View? = null) {
        if (isPlanner) {
            val dayStr = pages.getOrNull(pageIndex)?.day
            val day = dayStr?.let { com.onyxnotes.data.Planner.parse(it) } ?: java.time.LocalDate.now()
            val next = day.plusDays(1).toString()
            if (anchor == null || dayStr == null) { goToDay(next); return } // swipe past the end: next day
            b.canvas.setInputPaused(true)
            PopupMenu(this, anchor).apply {
                menu.add(0, 1, 0, "Another page for ${com.onyxnotes.data.Planner.shortLabel(dayStr)}")
                menu.add(0, 2, 0, "Next day (${com.onyxnotes.data.Planner.shortLabel(next)})")
                menu.add(0, 3, 0, "Move unfinished tasks to ${com.onyxnotes.data.Planner.shortLabel(next)}")
                setOnMenuItemClickListener {
                    if (it.itemId == 3) { moveTasksToNextDay(dayStr); return@setOnMenuItemClickListener true }
                    if (it.itemId == 1) lifecycleScope.launch {
                        val id = DbWriter.read { com.onyxnotes.data.Planner.addPageToDay(db, notebook, dayStr, PageSizes.newPageHeight(this@NotebookActivity)) }
                        pages = DbWriter.read { db.listPages(notebook.id) }
                        showPage(pages.indexOfFirst { p -> p.id == id }.coerceAtLeast(0))
                    } else goToDay(next)
                    true
                }
                setOnDismissListener { b.canvas.setInputPaused(false) }
                show()
            }
            return
        }
        // New pages look like the page you're on (or your last background, next to a PDF page).
        val current = pages.getOrNull(pageIndex)
        val template = if (current == null || current.docId != null) notebook.template else current.template
        val style = if (current == null || current.docId != null) BackgroundPrefs.last(this) else current.style
        lifecycleScope.launch {
            DbWriter.read { db.insertPage(notebook.id, position, template, PageSizes.newPageHeight(this@NotebookActivity), style) }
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

    /** Planner: writing on an automatic draft page makes it a real page. */
    private fun confirmDraftPage() {
        if (!isPlanner) return
        val page = pages.getOrNull(pageIndex) ?: return
        if (!page.draft) return
        pages = pages.map { if (it.id == page.id) it.copy(draft = false) else it }
        DbWriter.write { com.onyxnotes.data.Planner.confirm(db, page.id) }
    }

    override fun onStrokeAdded(stroke: Stroke) {
        confirmDraftPage()
        penActivity()
        undo.addLast(Action.Add(listOf(stroke))); redo.clear()
        trimUndo()
        DbWriter.write { db.insertStrokes(notebook.id, listOf(stroke)) }
        updateNav()
    }

    override fun onStrokesErased(strokes: List<Stroke>) {
        confirmDraftPage()
        penActivity()
        undo.addLast(Action.Erase(strokes)); redo.clear()
        trimUndo()
        DbWriter.write { db.deleteStrokes(notebook.id, strokes.map { it.id }) }
        updateNav()
    }

    override fun onListenTap(pageX: Float, pageY: Float) {
        if (recordings.none { it.linkedToWriting }) { toast("No writing in this notebook is linked to a recording yet."); return }
        playAudioForWritingAt(pageX, pageY, fromListenTool = true)
    }

    // ------------------------------------------------------------------ planner calendar

    /**
     * A month calendar for the planner: each day shows how many tasks are still open (or ✓ when
     * all are done). Tap a day to go to it.
     */
    private fun calendarDialog(month: java.time.LocalDate) {
        lifecycleScope.launch {
            val first = month.withDayOfMonth(1)
            val days = first.lengthOfMonth()
            val byDay = pages.filter { it.day != null }.groupBy { it.day!! }
            val open = DbWriter.read {
                (1..days).mapNotNull { d ->
                    val key = first.withDayOfMonth(d).toString()
                    // All of the day's pages together.
                    byDay[key]?.let { ps -> key to ps.flatMap { p -> com.onyxnotes.data.Planner.analyse(db.loadStrokes(p.id), db.loadTexts(p.id)) } }
                }.toMap()
            }
            val today = java.time.LocalDate.now()
            lateinit var dlg: AlertDialog
            val grid = android.widget.GridLayout(this@NotebookActivity).apply { columnCount = 7; setPadding(dp(8), dp(4), dp(8), dp(4)) }
            val cellW = dp(52)
            val week = java.time.DayOfWeek.MONDAY
            for (i in 0 until 7) grid.addView(android.widget.TextView(this@NotebookActivity).apply {
                text = week.plus(i.toLong()).getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())
                gravity = android.view.Gravity.CENTER; textSize = 13f; setTextColor(Color.DKGRAY)
            }, android.widget.GridLayout.LayoutParams().apply { width = cellW })
            val lead = (first.dayOfWeek.value - week.value + 7) % 7
            repeat(lead) { grid.addView(View(this@NotebookActivity), android.widget.GridLayout.LayoutParams().apply { width = cellW; height = dp(56) }) }
            for (d in 1..days) {
                val date = first.withDayOfMonth(d)
                val rows = open[date.toString()]
                val openN = rows?.count { it.open } ?: 0
                val status = when {
                    rows == null -> ""
                    openN > 0 -> "$openN open"
                    rows.any { it.hasTask } -> "✓"
                    else -> "·"
                }
                grid.addView(android.widget.TextView(this@NotebookActivity).apply {
                    text = "$d\n$status"
                    gravity = android.view.Gravity.CENTER; textSize = 14f; setTextColor(Color.BLACK)
                    if (date == today) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    background = GradientDrawable().apply {
                        setStroke(if (date == today) dp(2) else 1, if (date == today) Color.BLACK else Color.LTGRAY)
                        if (rows != null) setColor(0xFFEFEFEF.toInt())
                    }
                    setOnClickListener { dlg.dismiss(); goToDay(date.toString()) }
                }, android.widget.GridLayout.LayoutParams().apply { width = cellW; height = dp(56); setMargins(2, 2, 2, 2) })
            }
            val title = first.format(java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy", java.util.Locale.getDefault()))
            dlg = AlertDialog.Builder(this@NotebookActivity).setTitle(title)
                .setView(android.widget.HorizontalScrollView(this@NotebookActivity).apply { addView(grid) })
                .setNeutralButton("‹ Previous") { _, _ -> calendarDialog(first.minusMonths(1)) }
                .setPositiveButton("Next ›") { _, _ -> calendarDialog(first.plusMonths(1)) }
                .setNegativeButton("Today") { _, _ -> goToDay(today.toString()) }
                .create()
            show(dlg)
        }
    }

    // ------------------------------------------------------------------ text tool

    private val textPrefs get() = getSharedPreferences("text", MODE_PRIVATE)
    private val TEXT_MARGIN = 40f

    /** Colour for new text: the current pen's, except the highlighter's (too light to read). */
    private fun textColor() = if (pens.pen == PenType.MARKER) Color.BLACK else pens.color(pens.pen)

    /** Replaces text boxes [old] with [new] on screen and in the notebook (no undo entry). */
    private fun applyTexts(old: List<TextBox>, new: List<TextBox>) {
        b.canvas.updateTexts(new, old.map { it.id })
        val oldIds = old.map { it.id }.toSet() - new.map { it.id }.toSet()
        DbWriter.write { db.deleteTexts(notebook.id, oldIds); db.saveTexts(notebook.id, new) }
        updateNav()
    }

    private fun changeTexts(old: List<TextBox>, new: List<TextBox>) {
        if (old.isEmpty() && new.isEmpty()) return
        confirmDraftPage()
        applyTexts(old, new)
        undo.addLast(Action.Texts(old, new)); redo.clear(); trimUndo()
        updateNav()
    }

    override fun onTextTap(pageX: Float, pageY: Float) {
        val page = pages.getOrNull(pageIndex) ?: return
        pendingText?.let { text -> pendingText = null; placeLongText(text, pageX, pageY); return }
        val existing = b.canvas.textAt(pageX, pageY)
        if (existing != null) { textDialog(existing, page.id, pageX, pageY); return }
        textDialog(null, page.id, pageX, pageY)
    }

    override fun onTextDrag(fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val t = b.canvas.textAt(fromX, fromY) ?: run { onTextTap(fromX, fromY); return }
        val w = b.canvas.pageWidth; val h = b.canvas.pageHeight
        val moved = t.copy(
            x = (t.x + toX - fromX).coerceIn(0f, (w - t.width).coerceAtLeast(0f)),
            y = (t.y + toY - fromY).coerceIn(0f, (h - t.size).coerceAtLeast(0f)),
        )
        changeTexts(listOf(t), listOf(moved))
    }

    /** Where a new text box goes and how wide it is: from the tap to the right margin. */
    private fun newBoxPlace(x: Float, y: Float): Triple<Float, Float, Float> {
        val w = b.canvas.pageWidth
        var left = x.coerceIn(TEXT_MARGIN / 2, w - TEXT_MARGIN)
        if (w - TEXT_MARGIN - left < 360f) left = (w - TEXT_MARGIN - 360f).coerceAtLeast(TEXT_MARGIN / 2)
        return Triple(left, y.coerceIn(0f, b.canvas.pageHeight - 20f), w - TEXT_MARGIN - left)
    }

    /** Type new text at (x, y), or edit [t]. */
    private fun textDialog(t: TextBox?, pageId: Long, x: Float, y: Float) {
        val pad = dp(16)
        val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        val input = android.widget.EditText(this).apply {
            setText(t?.text ?: ""); setSelection(text.length)
            minLines = 3; maxLines = 12; gravity = android.view.Gravity.TOP or android.view.Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            hint = "Type here"; textSize = 18f
        }
        box.addView(input)
        val sizes = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.HORIZONTAL }
        val current = t?.size ?: textPrefs.getFloat("size", TextBox.DEFAULT_SIZE)
        TextBox.SIZES.forEachIndexed { i, _ ->
            sizes.addView(android.widget.RadioButton(this).apply { id = 300 + i; text = TextBox.SIZE_NAMES[i]; setPadding(dp(2), dp(8), dp(10), dp(8)) })
        }
        sizes.check(300 + (TextBox.SIZES.indices.minByOrNull { kotlin.math.abs(TextBox.SIZES[it] - current) } ?: 1))
        box.addView(android.widget.HorizontalScrollView(this).apply { addView(sizes) })
        val b2 = AlertDialog.Builder(this).setTitle(if (t == null) "Add text" else "Edit text").setView(box)
            .setPositiveButton("Done") { _, _ ->
                val text = input.text.toString().trimEnd()
                val size = TextBox.SIZES[(sizes.checkedRadioButtonId - 300).coerceIn(0, TextBox.SIZES.size - 1)]
                textPrefs.edit().putFloat("size", size).apply()
                when {
                    t == null && text.isBlank() -> Unit
                    t == null -> {
                        val (left, top, width) = newBoxPlace(x, y)
                        changeTexts(emptyList(), listOf(TextBox(IdGen.next(), pageId, left, top, width, text, size, textColor())))
                    }
                    text.isBlank() -> changeTexts(listOf(t), emptyList())
                    text != t.text || size != t.size -> changeTexts(listOf(t), listOf(t.copy(text = text, size = size)))
                }
            }
            .setNegativeButton("Cancel", null)
        if (t != null) b2.setNeutralButton("Delete") { _, _ -> changeTexts(listOf(t), emptyList()) }
        val dlg = b2.create()
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        show(dlg)
        input.requestFocus()
    }

    /**
     * Puts a long text (e.g. a transcript) on the page from (x, y) on, continuing on new pages
     * inserted after this one if it doesn't fit.
     */
    private fun placeLongText(text: String, x: Float, y: Float) {
        val page = pages.getOrNull(pageIndex) ?: return
        val size = textPrefs.getFloat("size", TextBox.DEFAULT_SIZE).coerceAtMost(TextBox.SIZES[1])
        val color = textColor()
        val (left, top, width) = newBoxPlace(x, y)
        val (first, rest0) = TextRenderer.split(text, size, width, b.canvas.pageHeight - TEXT_MARGIN - top)
        val here = if (first.isNotBlank()) listOf(TextBox(IdGen.next(), page.id, left, top, width, first, size, color)) else emptyList()
        changeTexts(emptyList(), here)
        var rest = rest0 ?: run { toast("Transcript added. Tap it with the Text tool to edit."); return }
        lifecycleScope.launch {
            var added = 0
            DbWriter.read {
                var position = pageIndex + 1
                val template = if (page.docId != null) notebook.template else page.template
                val h = PageSizes.newPageHeight(this@NotebookActivity)
                val w = com.onyxnotes.data.PageGeometry.WIDTH
                while (rest.isNotBlank() && added < 200) {
                    val id = db.insertPage(notebook.id, position, template, h, if (page.docId != null) BackgroundStyle() else page.style)
                    val (part, more) = TextRenderer.split(rest, size, w - 2 * TEXT_MARGIN, h - 2 * TEXT_MARGIN)
                    val piece = part.ifBlank { rest.take(2000) }
                    db.saveTexts(notebook.id, listOf(TextBox(IdGen.next(), id, TEXT_MARGIN, TEXT_MARGIN, w - 2 * TEXT_MARGIN, piece, size, color)))
                    rest = if (part.isBlank()) rest.drop(piece.length) else (more ?: "")
                    position++; added++
                }
            }
            pages = DbWriter.read { db.listPages(notebook.id) }
            updateNav()
            toast("Transcript added; it continues on $added new page${if (added == 1) "" else "s"} after this one.")
        }
    }

    override fun onStrokesSplit(removed: List<Stroke>, added: List<Stroke>) {
        confirmDraftPage()
        penActivity()
        undo.addLast(Action.Split(removed, added)); redo.clear()
        trimUndo()
        DbWriter.write { db.deleteStrokes(notebook.id, removed.map { it.id }); db.insertStrokes(notebook.id, added) }
        updateNav()
    }

    private fun trimUndo() { while (undo.size > 200) undo.removeFirst() }

    private fun doUndo() {
        val a = undo.removeLastOrNull() ?: return
        when (a) {
            is Action.Add -> {
                b.canvas.removeStrokes(a.strokes.map { it.id }.toSet())
                DbWriter.write { db.deleteStrokes(notebook.id, a.strokes.map { it.id }) }
            }
            is Action.Erase -> {
                b.canvas.addStrokes(a.strokes)
                DbWriter.write { db.insertStrokes(notebook.id, a.strokes) }
            }
            is Action.Replace -> {
                b.canvas.replaceStrokes(a.before)
                DbWriter.write { db.insertStrokes(notebook.id, a.before) }
            }
            is Action.Texts -> applyTexts(a.after, a.before)
            is Action.Split -> {
                b.canvas.swapStrokes(a.added, a.removed)
                DbWriter.write { db.deleteStrokes(notebook.id, a.added.map { it.id }); db.insertStrokes(notebook.id, a.removed) }
            }
        }
        redo.addLast(a)
        updateNav()
    }

    private fun doRedo() {
        val a = redo.removeLastOrNull() ?: return
        when (a) {
            is Action.Add -> {
                b.canvas.addStrokes(a.strokes)
                DbWriter.write { db.insertStrokes(notebook.id, a.strokes) }
            }
            is Action.Erase -> {
                b.canvas.removeStrokes(a.strokes.map { it.id }.toSet())
                DbWriter.write { db.deleteStrokes(notebook.id, a.strokes.map { it.id }) }
            }
            is Action.Replace -> {
                b.canvas.replaceStrokes(a.after)
                DbWriter.write { db.insertStrokes(notebook.id, a.after) }
            }
            is Action.Texts -> applyTexts(a.before, a.after)
            is Action.Split -> {
                b.canvas.swapStrokes(a.removed, a.added)
                DbWriter.write { db.deleteStrokes(notebook.id, a.removed.map { it.id }); db.insertStrokes(notebook.id, a.added) }
            }
        }
        undo.addLast(a)
        updateNav()
    }

    // ------------------------------------------------------------------ selection

    override fun onSelectionChanged(count: Int) = updateSelectionBar()

    override fun onStrokesReplaced(before: List<Stroke>, after: List<Stroke>) {
        confirmDraftPage()
        undo.addLast(Action.Replace(before, after)); redo.clear(); trimUndo()
        DbWriter.write { db.insertStrokes(notebook.id, after) }
        updateNav()
    }

    private fun updateSelectionBar() {
        val n = b.canvas.selectedStrokes.size
        b.selCount.text = when (n) {
            0 -> "Circle writing to select"
            1 -> "1 stroke selected"
            else -> "$n strokes selected"
        }
        for (v in listOf(b.selCopy, b.selCut, b.selDelete, b.selDuplicate, b.selColour)) v.isEnabled = n > 0
        b.selHear.visibility = if (n > 0 && hasAudio(b.canvas.selectedStrokes)) View.VISIBLE else View.GONE
        b.selPaste.isEnabled = !InkClipboard.isEmpty
    }

    private fun copySelection() {
        val sel = b.canvas.selectedStrokes
        if (sel.isEmpty()) return
        InkClipboard.copy(sel)
        updateSelectionBar()
        toast(if (sel.size == 1) "Copied 1 stroke" else "Copied ${sel.size} strokes")
    }

    private fun deleteSelection() {
        val sel = b.canvas.selectedStrokes
        if (sel.isEmpty()) return
        b.canvas.removeStrokes(sel.map { it.id }.toSet())
        onStrokesErased(sel)
    }

    /** Adds [strokes] to the page as one undoable step and selects them (ready to drag into place). */
    private fun addAndSelect(strokes: List<Stroke>) {
        if (strokes.isEmpty()) return
        b.canvas.addStrokes(strokes)
        undo.addLast(Action.Add(strokes)); redo.clear(); trimUndo()
        DbWriter.write { db.insertStrokes(notebook.id, strokes) }
        if (!selecting) { selecting = true; applyPen() }
        b.canvas.select(strokes.map { it.id })
        updateNav()
    }

    private fun duplicateSelection() {
        addAndSelect(Selection.copies(b.canvas.selectedStrokes, pages[pageIndex].id, 40f, 40f))
    }

    /** Pastes at the same spot; on the page it was copied from, offset a little so it's visible. */
    private fun paste() {
        if (InkClipboard.isEmpty) return
        val pageId = pages[pageIndex].id
        val offset = if (InkClipboard.sourcePageId == pageId) 40f else 0f
        addAndSelect(Selection.copies(InkClipboard.strokes, pageId, offset, offset))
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
        val selection = if (selecting) b.canvas.selectedStrokes else emptyList()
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
                setOnClickListener {
                    if (selection.isNotEmpty()) {
                        val after = Selection.recoloured(selection, c)
                        b.canvas.replaceStrokes(after)
                        onStrokesReplaced(selection, after)
                    } else pens.setColor(pen, c)
                    dialog.dismiss()
                }
            }
            grid.addView(v, GridLayout.LayoutParams().apply {
                width = dp(52); height = dp(52); setMargins(dp(8), dp(8), dp(8), dp(8))
            })
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(if (selection.isNotEmpty()) "Colour of selected writing" else "${pen.label} colour").setView(grid)
            .setNegativeButton("Close", null).create()
        show(dialog)
    }

    /**
     * Thickness picker: a live preview, a slider and a number box for any thickness from 0.5 to 60,
     * plus one-tap presets drawn as sample strokes.
     */
    private fun widthDialog() {
        val pen = pens.pen
        val color = pens.color(pen)
        val density = resources.displayMetrics.density
        var value = pens.width(pen)
        lateinit var dialog: AlertDialog

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val preview = android.widget.ImageView(this).apply {
            setBackgroundResource(R.drawable.card_bg)
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        root.addView(preview, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(70)))

        val row = android.widget.LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        val slider = android.widget.SeekBar(this).apply { max = 119 } // 0.5 … 60 in 0.5 steps
        val number = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            minEms = 3; gravity = android.view.Gravity.CENTER
        }
        row.addView(slider, android.widget.LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(number)
        root.addView(row)

        var updating = false
        fun show(w: Float, fromText: Boolean = false) {
            value = w.coerceIn(0.5f, 60f)
            preview.setImageDrawable(StrokeSampleDrawable(pen, color, StrokeSampleDrawable.previewPx(value, density)))
            updating = true
            slider.progress = (value * 2).toInt() - 1
            if (!fromText) number.setText(formatWidth(value))
            updating = false
        }
        slider.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) { if (fromUser && !updating) show((p + 1) / 2f) }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
        })
        number.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                if (!updating) e.toString().replace(',', '.').toFloatOrNull()?.let { show(it, fromText = true) }
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        root.addView(android.widget.TextView(this).apply {
            text = "Presets"; textSize = 14f; setTextColor(Color.DKGRAY); setPadding(0, dp(12), 0, dp(4))
        })
        val presets = android.widget.GridLayout(this).apply { columnCount = 2 }
        for (w in PenSettings.WIDTHS) {
            presets.addView(android.widget.ImageView(this).apply {
                setImageDrawable(StrokeSampleDrawable(pen, color, StrokeSampleDrawable.previewPx(w, density)))
                // Current size gets an outline (a black fill would hide the black sample stroke).
                setBackgroundResource(if (w == pens.width(pen)) R.drawable.card_bg else R.drawable.tool_bg_flat)
                setPadding(dp(14), dp(4), dp(14), dp(4))
                contentDescription = "Thickness ${formatWidth(w)}"
                setOnClickListener { pens.setWidth(pen, w); dialog.dismiss() }
            }, android.widget.GridLayout.LayoutParams().apply {
                width = dp(150); height = dp(42)
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
            })
        }
        root.addView(presets)
        show(value)

        dialog = AlertDialog.Builder(this).setTitle("${pen.label} thickness")
            .setView(android.widget.ScrollView(this).apply { addView(root) })
            .setPositiveButton("Use") { _, _ -> pens.setWidth(pen, value) }
            .setNegativeButton("Cancel", null).create()
        show(dialog)
    }

    private fun formatWidth(w: Float) = if (w % 1f == 0f) "${w.toInt()}" else "%.1f".format(w)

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
        for (v in listOf(b.penBallpoint, b.penFountain, b.penPencil, b.penBrush, b.penMarker, b.eraser, b.selectTool, b.textTool, b.listenTool)) {
            (v.layoutParams as android.view.ViewGroup.MarginLayoutParams).apply {
                marginEnd = if (side) 0 else dp(4); bottomMargin = if (side) dp(4) else 0
            }
        }
        (b.width.layoutParams as android.view.ViewGroup.MarginLayoutParams).apply {
            marginStart = if (side) 0 else dp(4); topMargin = if (side) dp(4) else 0
        }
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

    /**
     * Page background: template, line / grid / dot spacing, line width (dot size) and shade, with a
     * live preview. Applies to this page or to every handwritten page of the notebook.
     */
    private fun templateDialog() {
        val page = pages[pageIndex]
        val isPdfPage = page.docId != null
        var template = if (isPdfPage) notebook.template else page.template
        var style = if (isPdfPage) BackgroundPrefs.last(this) else page.style
        val mm = BackgroundStyle.MM_PER_UNIT
        lateinit var refresh: () -> Unit

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        fun chipRow(labels: List<String>, isOn: (Int) -> Boolean, onPick: (Int) -> Unit): android.widget.LinearLayout {
            val row = android.widget.LinearLayout(this)
            labels.forEachIndexed { i, l ->
                row.addView(android.widget.TextView(this).apply {
                    text = l; gravity = android.view.Gravity.CENTER; textSize = 14f
                    setTextColor(getColorStateList(R.color.tool_text))
                    setBackgroundResource(R.drawable.tool_bg)
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                    tag = i
                    setOnClickListener { onPick(i); refresh() }
                }, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            }
            row.tag = isOn
            return row
        }
        fun label() = android.widget.TextView(this).apply { textSize = 14f; setTextColor(Color.BLACK); setPadding(0, dp(12), 0, 0) }

        if (isPdfPage) root.addView(android.widget.TextView(this).apply {
            text = "This page shows a PDF, so its background isn't visible. Settings apply to the notebook's handwritten pages."
            textSize = 13f; setTextColor(Color.DKGRAY); setPadding(0, 0, 0, dp(8))
        })
        // The planner layout is for planner notebooks only.
        val choices = PageTemplate.entries.filter { (it == PageTemplate.TASKS) == (template == PageTemplate.TASKS) }
        val templates = chipRow(choices.map { it.label }, { choices.indexOf(template) == it }) { template = choices[it] }
        root.addView(templates)

        val preview = android.widget.ImageView(this).apply {
            setBackgroundResource(R.drawable.card_bg); setPadding(dp(2), dp(2), dp(2), dp(2))
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }
        root.addView(preview, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(170)).apply { topMargin = dp(10) })

        val spacingLabel = label(); root.addView(spacingLabel)
        val spacingBar = android.widget.SeekBar(this).apply { max = 34 } // 3 … 20 mm in 0.5 mm steps
        root.addView(spacingBar)
        val presets = chipRow(listOf("5 mm", "6 mm", "7 mm", "8.7 mm", "10 mm"), { false }) { i ->
            style = style.copy(spacing = floatArrayOf(5f, 6f, 7.1f, 8.7f, 10f)[i] / mm)
        }
        root.addView(presets)

        val widthLabel = label(); root.addView(widthLabel)
        val widthBar = android.widget.SeekBar(this).apply { max = 22 } // 0.5 … 6 in 0.25 steps
        root.addView(widthBar)

        root.addView(label().apply { text = "Shade" })
        val shades = intArrayOf(BackgroundStyle.SHADE_LIGHT, BackgroundStyle.SHADE_MEDIUM, BackgroundStyle.SHADE_DARK, BackgroundStyle.SHADE_BLACK)
        val shadeRow = chipRow(listOf("Light", "Medium", "Dark", "Black"), { shades[it] == style.shade }) { style = style.copy(shade = shades[it]) }
        root.addView(shadeRow)
        root.addView(android.widget.TextView(this).apply {
            text = "Reset to default"; textSize = 14f; setTextColor(Color.DKGRAY)
            setPadding(0, dp(14), 0, dp(4))
            paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            setOnClickListener { style = BackgroundStyle(); refresh() }
        })

        var updating = false
        refresh = {
            updating = true
            for (row in listOf(templates, shadeRow)) {
                @Suppress("UNCHECKED_CAST") val on = row.tag as (Int) -> Boolean
                for (i in 0 until row.childCount) row.getChildAt(i).isSelected = on(i)
            }
            val noun = when (template) { PageTemplate.GRID -> "Grid size"; PageTemplate.DOTS -> "Dot spacing"; else -> "Line spacing" }
            spacingLabel.text = "$noun: ${"%.1f".format(style.spacing * mm)} mm on screen"
            widthLabel.text = (if (template == PageTemplate.DOTS) "Dot size: " else "Line width: ") + "%.2f".format(style.lineWidth).trimEnd('0').trimEnd('.')
            spacingBar.progress = ((style.spacing * mm - 3f) * 2f).roundToInt()
            widthBar.progress = ((style.lineWidth - 0.5f) * 4f).roundToInt()
            val blank = template == PageTemplate.BLANK
            for (v in listOf(spacingLabel, spacingBar, presets, widthLabel, widthBar)) v.visibility = if (blank) View.GONE else View.VISIBLE
            // Preview: the top of a page at the same scale as on screen (dialog width ≈ part of the page).
            val pw = (resources.displayMetrics.widthPixels * 0.8f).toInt().coerceAtLeast(200)
            val ph = dp(166)
            val scale = resources.displayMetrics.widthPixels / page.width
            val bmp = android.graphics.Bitmap.createBitmap(pw, ph, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp); c.scale(scale, scale)
            com.onyxnotes.ink.PageRenderer.drawBackground(c, template, pw / scale, ph / scale, style)
            preview.setImageBitmap(bmp)
            updating = false
        }
        spacingBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser && !updating) { style = style.copy(spacing = (3f + p / 2f) / mm); refresh() }
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
        })
        widthBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser && !updating) { style = style.copy(lineWidth = 0.5f + p / 4f); refresh() }
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
        })
        refresh()

        val builder = AlertDialog.Builder(this).setTitle("Page background")
            .setView(android.widget.ScrollView(this).apply { addView(root) })
            .setNeutralButton("All pages") { _, _ -> applyBackground(template, style, allPages = true) }
            .setNegativeButton("Cancel", null)
        if (!isPdfPage) builder.setPositiveButton("This page") { _, _ -> applyBackground(template, style, allPages = false) }
        show(builder.create())
    }

    private fun applyBackground(template: PageTemplate, style: BackgroundStyle, allPages: Boolean) {
        BackgroundPrefs.remember(this, style)
        notebook = notebook.copy(template = template)
        val page = pages[pageIndex]
        lifecycleScope.launch {
            DbWriter.read {
                if (allPages) db.setNotebookBackground(notebook.id, template, style)
                else { db.setPageBackground(page.id, template, style); db.setNotebookTemplate(notebook.id, template) }
            }
            pages = DbWriter.read { db.listPages(notebook.id) }
            val now = pages.getOrNull(pageIndex) ?: return@launch
            b.canvas.setBackground(now.template, now.style)
            if (allPages) toast("Background applied to all handwritten pages")
        }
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
            if (!isPlanner) menu.add(0, 1, 0, "Insert page before") // planner: use + (this day / next day)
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
            menu.add(0, 13, 0, "Audio clips…")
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
                    13 -> clipsDialog()
                }
                true
            }
            setOnDismissListener { b.canvas.setInputPaused(false) }
            show()
        }
    }

    /** One row at the top: navigation, or the selection bar, or the audio player. */
    private fun updateTopRow() {
        b.navRow.visibility = if (selecting || playerOpen) View.INVISIBLE else View.VISIBLE
        b.selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        b.playerBar.visibility = if (playerOpen && !selecting) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ audio recording

    private fun micClicked(anchor: View) {
        if (RecordingService.state.value.active) { recordingMenu(anchor); return }
        val needed = buildList {
            add(android.Manifest.permission.RECORD_AUDIO)
            if (android.os.Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS) // for the Pause/Stop notification
        }
        val missing = needed.filter { androidx.core.content.ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (android.Manifest.permission.RECORD_AUDIO !in missing) startRecording()
        if (missing.isNotEmpty()) askMic.launch(missing.toTypedArray())
    }

    private fun startRecording() {
        if (RecordingService.state.value.active) return
        RecordingService.start(this, notebook.id, pages.getOrNull(pageIndex)?.uuid)
        toast("Recording. It keeps going in other apps and with the screen off; stop it here or from the notification.")
    }

    private fun recordingMenu(anchor: View) {
        val st = RecordingService.state.value
        if (!st.active) return
        b.canvas.setInputPaused(true)
        PopupMenu(this, anchor).apply {
            if (st.notebookId != notebook.id) menu.add(0, 0, 0, "Recording for another notebook").isEnabled = false
            menu.add(0, 1, 0, if (st.paused) "Resume recording" else "Pause recording")
            menu.add(0, 2, 0, "Stop recording")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> if (st.paused) RecordingService.resume(this@NotebookActivity) else RecordingService.pause(this@NotebookActivity)
                    2 -> { RecordingService.stop(this@NotebookActivity); toast("Recording saved. Tap your writing with a finger to hear that moment.") }
                }
                true
            }
            setOnDismissListener { b.canvas.setInputPaused(false) }
            show()
        }
    }

    private fun updateRecordingUi() {
        val st = RecordingService.state.value
        b.mic.isSelected = st.active
        b.recLabel.visibility = if (st.active) View.VISIBLE else View.GONE
        if (st.active) b.recLabel.text = (if (st.paused) "❚❚ " else "● ") + RecordingService.formatTime(st.elapsedMs())
    }

    private fun refreshRecordings() {
        if (!::notebook.isInitialized) return
        lifecycleScope.launch {
            recordings = DbWriter.read {
                AudioFiles.repairInterrupted(this@NotebookActivity, RecordingService.state.value.uuid)
                db.listRecordings(notebook.id)
            }
            val any = recordings.any { it.linkedToWriting && it.finished }
            b.listenTool.visibility = if (any) View.VISIBLE else View.GONE
            if (!any && listening) { listening = false; applyPen() }
        }
    }

    /**
     * Finger tap on handwriting: play the recording from when it was written (a couple of seconds
     * earlier, so you hear the lead-in).
     */
    private fun playAudioForWritingAt(pageX: Float, pageY: Float, fromListenTool: Boolean = false): Boolean {
        val linked = recordings.filter { it.linkedToWriting }
        if (linked.isEmpty()) return false
        // Fingers are wide and e-ink touch isn't precise: take the nearest writing that has audio,
        // within about half a centimetre.
        val stroke = b.canvas.nearestStroke(pageX, pageY, 60f) { s -> linked.any { AudioTimeline.offsetAt(it.segments, s.createdAt) != null } }
        if (stroke == null) {
            if (fromListenTool) toast(if (b.canvas.nearestStroke(pageX, pageY, 30f) != null) "This writing wasn't made while recording, so there's no audio for it." else "Tap on writing to hear it.")
            else if (b.canvas.nearestStroke(pageX, pageY, 30f) != null && pdfLinks.isEmpty())
                toast("This writing wasn't made while recording, so there's no audio for it.")
            return false
        }
        return playAudioFor(listOf(stroke))
    }

    /** Plays the audio from when the earliest of [strokes] (that has audio) was written. */
    private fun playAudioFor(strokes: List<Stroke>): Boolean {
        val live = RecordingService.state.value
        val (stroke, hit) = strokes.sortedBy { it.createdAt }.firstNotNullOfOrNull { s ->
            recordings.lastOrNull { it.linkedToWriting && AudioTimeline.offsetAt(it.segments, s.createdAt) != null }?.let { s to it }
        } ?: return false
        if (!hit.finished || hit.uuid == live.uuid) {
            toast("This was written during the recording that's still running. Stop it to play it back.")
            return true
        }
        openPlayer(hit, (AudioTimeline.offsetAt(hit.segments, stroke.createdAt)!! - 2000).coerceAtLeast(0))
        return true
    }

    /** Whether any of [strokes] was written while a (finished) recording was running. */
    private fun hasAudio(strokes: Collection<Stroke>) = strokes.any { s ->
        recordings.any { it.linkedToWriting && it.finished && AudioTimeline.offsetAt(it.segments, s.createdAt) != null }
    }

    private var hintShown = false

    private fun openPlayer(rec: Recording, fromMs: Long) {
        val file = AudioFiles.fileFor(this, rec)
        if (!file.exists()) { toast("The audio file for this clip is missing"); return }
        try {
            player.play(rec, file, fromMs) { runOnUiThread { updatePlayerUi() } }
        } catch (t: Throwable) {
            toast("Couldn't play this recording: ${t.message}"); return
        }
        playerOpen = true
        updateTopRow(); updatePlayerUi()
        if (!hintShown && rec.linkedToWriting) { hintShown = true; toast("Tip: tap writing with your finger, or select it with the selection tool and tap Hear, to hear what was said when you wrote it.") }
    }

    private fun closePlayer() {
        player.release()
        playerOpen = false
        updateTopRow()
    }

    private fun updatePlayerUi() {
        if (!playerOpen) return
        val dur = player.durationMs
        val pos = player.positionMs
        if (!seeking) {
            b.playerSeek.max = (dur / 1000).toInt().coerceAtLeast(1)
            b.playerSeek.progress = (pos / 1000).toInt()
            b.playerTime.text = "${RecordingService.formatTime(pos)} / ${RecordingService.formatTime(dur)}"
        }
        b.playerPlay.setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private var clipsShown: AlertDialog? = null

    /**
     * This notebook's audio clips: record a new one, import an audio file, save them all to a
     * folder, and play any clip (▶) or open its actions (⋮: go to page, rename, save, share, delete).
     */
    private fun clipsDialog() {
        lifecycleScope.launch {
            recordings = DbWriter.read { db.listRecordings(notebook.id) }
            clipsShown?.dismiss()
            val fmt = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            val live = RecordingService.state.value
            val list = android.widget.LinearLayout(this@NotebookActivity).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)) }
            lateinit var dlg: AlertDialog
            fun action(label: String, icon: Int, run: () -> Unit) {
                list.addView(android.widget.TextView(this@NotebookActivity).apply {
                    text = label; textSize = 17f; setTextColor(android.graphics.Color.BLACK)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0); compoundDrawablePadding = dp(14)
                    setPadding(dp(12), dp(12), dp(12), dp(12)); minHeight = dp(52); gravity = android.view.Gravity.CENTER_VERTICAL
                    setOnClickListener { dlg.dismiss(); run() }
                })
            }
            if (live.active && live.notebookId == notebook.id) action(if (live.paused) "Recording paused — resume or stop…" else "Recording… pause or stop", R.drawable.ic_stop) { recordingMenu(b.mic) }
            else if (!live.active) action("Record a new clip", R.drawable.ic_mic) { micClicked(b.mic) }
            action("Add an audio file (MP3, M4A, WAV…)", R.drawable.ic_import) { importClip.launch("audio/*") }
            if (recordings.any { it.finished }) action("Save all clips to a folder…", R.drawable.ic_forward) { saveAllClips.launch(null) }
            val untranscribed = recordings.filter { it.finished && !it.transcriptDone && !com.onyxnotes.transcribe.TranscribeService.state.value.isBusyWith(it.id) }
            if (untranscribed.size > 1) action("Transcribe all ${untranscribed.size} clips without a transcript", R.drawable.ic_list) { transcribe(untranscribed) }
            action("Search what was said…", R.drawable.ic_toc) { searchTranscripts() }
            action("Transcription settings…", R.drawable.ic_more) { speechModelDialog(null) }
            list.addView(View(this@NotebookActivity).apply { setBackgroundColor(0xFF999999.toInt()); layoutParams = android.widget.LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(0, dp(6), 0, dp(6)) } })
            if (recordings.isEmpty()) list.addView(android.widget.TextView(this@NotebookActivity).apply {
                text = "No clips yet. Record one (anything you write meanwhile is linked to it) or add an audio file."
                textSize = 15f; setPadding(dp(12), dp(8), dp(12), dp(12))
            })
            for (r in recordings) {
                val page = pages.indexOfFirst { it.uuid == r.pageUuid }.takeIf { it >= 0 }?.let { " · page ${it + 1}" } ?: ""
                val state = if (r.finished) RecordingService.formatTime(r.durationMs) else "recording…"
                val kind = if (r.linkedToWriting || !r.finished) "" else " · ${r.ext.uppercase()} file"
                val ts = com.onyxnotes.transcribe.TranscribeService.state.value
                val tr = when {
                    ts.recordingId == r.id -> " · transcribing ${ts.percent}%"
                    r.id in ts.queued -> " · waiting to transcribe"
                    r.transcriptDone -> " · transcript"
                    r.transcriptPartial -> " · transcript ${r.transcriptPercent()}% done"
                    else -> ""
                }
                val row = android.widget.LinearLayout(this@NotebookActivity).apply { gravity = android.view.Gravity.CENTER_VERTICAL; minimumHeight = dp(60) }
                val playing = player.recording?.uuid == r.uuid && player.isPlaying
                row.addView(android.widget.ImageView(this@NotebookActivity).apply {
                    setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
                    setPadding(dp(12), dp(12), dp(12), dp(12)); isEnabled = r.finished; alpha = if (r.finished) 1f else 0.3f
                    contentDescription = "Play ${r.title}"
                    setOnClickListener {
                        if (player.recording?.uuid == r.uuid && playerOpen) { player.toggle(); updatePlayerUi() } else openPlayer(r, 0)
                        dlg.dismiss()
                    }
                }, android.widget.LinearLayout.LayoutParams(dp(52), dp(52)))
                row.addView(android.widget.TextView(this@NotebookActivity).apply {
                    text = "${r.title}\n${fmt.format(java.util.Date(r.startedAt))} · $state$kind$page$tr"
                    textSize = 15f; setTextColor(android.graphics.Color.BLACK); setPadding(dp(8), dp(6), dp(8), dp(6))
                    setOnClickListener { dlg.dismiss(); if (r.finished) openPlayer(r, 0) else recordingActions(r) }
                }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(android.widget.ImageView(this@NotebookActivity).apply {
                    setImageResource(R.drawable.ic_more); setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = "More for ${r.title}"
                    setOnClickListener { dlg.dismiss(); recordingActions(r) }
                }, android.widget.LinearLayout.LayoutParams(dp(52), dp(52)))
                list.addView(row)
            }
            dlg = AlertDialog.Builder(this@NotebookActivity).setTitle("Audio clips")
                .setView(android.widget.ScrollView(this@NotebookActivity).apply { addView(list) })
                .setNegativeButton("Close", null).create()
            clipsShown = dlg
            show(dlg)
        }
    }

    private fun recordingActions(r: Recording) {
        val page = pages.indexOfFirst { it.uuid == r.pageUuid }
        val actions = buildList {
            if (r.finished) add("Play" to { openPlayer(r, 0) })
            val ts = com.onyxnotes.transcribe.TranscribeService.state.value
            when {
                ts.isBusyWith(r.id) -> add("Stop transcribing" to { com.onyxnotes.transcribe.TranscribeService.cancel(this@NotebookActivity, r.id); toast("Stopped. What's transcribed so far is kept.") })
                !r.finished -> Unit
                r.transcriptDone -> Unit
                r.transcriptPartial -> add("Continue transcribing (${r.transcriptPercent()}% done)" to { transcribe(listOf(r)) })
                else -> add("Transcribe" to { transcribe(listOf(r)) })
            }
            if (r.hasTranscript) add((if (r.transcriptDone) "Transcript" else "Transcript so far") to { transcriptDialog(r) })
            if (page >= 0) add("Go to page ${page + 1}" to { goTo(page) })
            add("Rename…" to { renameRecording(r) })
            if (r.finished) add("Save to…" to { clipToSave = r; saveClip.launch("${PdfExporter.safeName(r.title)}.${r.ext}" to AudioFiles.mimeFor(r.ext)) })
            if (r.finished) add("Share…" to { shareRecording(r) })
            if (r.hasTranscript && !ts.isBusyWith(r.id)) add("Delete transcript…" to {
                confirm("Delete the transcript of “${r.title}”?", "The audio stays; you can transcribe it again.") {
                    lifecycleScope.launch { DbWriter.read { db.deleteTranscript(r.id) }; refreshRecordings() }
                }
            })
            add("Delete…" to { deleteRecording(r) })
        }
        show(AlertDialog.Builder(this).setTitle(r.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, w -> actions[w].second() }
            .setNegativeButton("Close", null).create())
    }

    private fun renameRecording(r: Recording) {
        val input = android.widget.EditText(this).apply { setText(r.title); selectAll(); setPadding(dp(20), dp(12), dp(20), dp(12)) }
        show(AlertDialog.Builder(this).setTitle("Rename clip").setView(input)
            .setPositiveButton("Save") { _, _ ->
                val t = input.text.toString().trim().ifEmpty { r.title }
                lifecycleScope.launch { DbWriter.read { db.renameRecording(r.id, t) }; refreshRecordings() }
            }.setNegativeButton("Cancel", null).create())
    }

    private fun shareRecording(r: Recording) {
        val file = AudioFiles.fileFor(this, r)
        if (!file.exists()) { toast("The audio file is missing"); return }
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = AudioFiles.mimeFor(r.ext)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, "${PdfExporter.safeName(r.title)}.${r.ext}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Share clip"))
    }

    private fun deleteRecording(r: Recording) {
        confirm("Delete “${r.title}”?", "The audio${if (r.hasTranscript) " and its transcript are" else " is"} removed from this notebook (copies in older backups stay). Your writing stays.") {
            if (player.recording?.uuid == r.uuid) closePlayer()
            com.onyxnotes.transcribe.TranscribeService.cancel(this, r.id)
            lifecycleScope.launch {
                DbWriter.read { db.deleteRecording(r.id); AudioFiles.fileFor(this@NotebookActivity, r).delete() }
                refreshRecordings()
            }
        }
    }

    // ------------------------------------------------------------------ transcription

    /** Transcribes [clips] on this device, asking which speech model to use the first time. */
    private fun transcribe(clips: List<Recording>) {
        val ids = clips.filter { it.finished }.map { it.id }
        if (ids.isEmpty()) return
        if (com.onyxnotes.transcribe.Whisper.chosenModel(this) == null) { speechModelDialog { transcribe(clips) }; return }
        if (android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        com.onyxnotes.transcribe.TranscribeService.add(this, *ids.toLongArray())
        val model = com.onyxnotes.transcribe.Whisper.chosenModel(this)!!
        val first = if (!com.onyxnotes.transcribe.Whisper.isInstalled(this, model)) "First the speech model is downloaded (${model.approxMb} MB, only this once). " else ""
        toast(first + "Transcribing on this device; it carries on in the background. Progress is in the notification.")
    }
    private val askNotifications = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    /** Choose the speech model (and see how much space it takes). [then] runs after choosing. */
    private fun speechModelDialog(then: (() -> Unit)?) {
        val W = com.onyxnotes.transcribe.Whisper
        val models = com.onyxnotes.transcribe.SpeechModel.entries
        val current = W.chosenModel(this)
        val labels = models.map { m ->
            val have = if (W.isInstalled(this, m)) " · downloaded" else ""
            "${m.label} (${m.approxMb} MB)$have\n${m.description}"
        }.toTypedArray()
        var pick = models.indexOf(current ?: com.onyxnotes.transcribe.SpeechModel.STANDARD)
        val used = W.installedBytes(this)
        val msg = "Transcription runs entirely on this device, in English; your audio is never uploaded. " +
            "The speech model is downloaded once." + (if (used > 0) " Using ${used / 1_048_576} MB now." else "")
        show(AlertDialog.Builder(this).setTitle("Speech model · English, on this device")
            .setSingleChoiceItems(labels, pick) { _, w -> pick = w }
            .setPositiveButton(if (then != null) "Continue" else "Save") { _, _ ->
                W.setChosenModel(this, models[pick])
                if (!com.onyxnotes.transcribe.TranscribeService.state.value.active) W.deleteOtherModels(this, models[pick])
                then?.invoke()
            }
            .setNeutralButton("About") { _, _ ->
                show(AlertDialog.Builder(this).setTitle("About transcription").setMessage(
                    "$msg\n\nRoughly how long it takes depends on the model: on a Boox, expect up to about as long as the clip itself " +
                    "with Standard, half that with Fast, and longer with Most accurate. It keeps going with the screen off; " +
                    "if it's interrupted, choose “Continue transcribing” and it picks up where it stopped.\n\n" +
                    "Speech engine: Whisper (whisper.cpp, MIT licence) by OpenAI and Georgi Gerganov.\n\n" +
                    W.systemInfo(this)).setPositiveButton("OK", null).create())
            }
            .setNegativeButton("Cancel", null).create())
    }

    /** The transcript, one line per sentence or so; tap a line to hear it. */
    private fun transcriptDialog(r0: Recording, highlight: String? = null) {
        lifecycleScope.launch {
            val r = DbWriter.read { db.getRecording(r0.id) } ?: return@launch
            val lines = r.transcript.orEmpty()
            val list = android.widget.LinearLayout(this@NotebookActivity).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(4)) }
            lateinit var dlg: AlertDialog
            var focus: View? = null
            if (lines.isEmpty()) list.addView(android.widget.TextView(this@NotebookActivity).apply {
                text = if (r.transcriptDone) "No speech was found in this clip." else "Nothing transcribed yet."; textSize = 16f; setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            for (l in lines) {
                val hit = highlight != null && l.text.contains(highlight, ignoreCase = true)
                val tv = android.widget.TextView(this@NotebookActivity).apply {
                    val t = android.text.SpannableStringBuilder()
                    t.append(com.onyxnotes.transcribe.Transcript.time(l.startMs), android.text.style.ForegroundColorSpan(0xFF666666.toInt()), 0)
                    t.append("   ")
                    val from = t.length
                    t.append(l.text)
                    if (hit) {
                        var i = l.text.indexOf(highlight!!, ignoreCase = true)
                        while (i >= 0) {
                            t.setSpan(android.text.style.BackgroundColorSpan(0xFFFFE066.toInt()), from + i, from + i + highlight.length, 0)
                            t.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), from + i, from + i + highlight.length, 0)
                            i = l.text.indexOf(highlight, i + highlight.length, ignoreCase = true)
                        }
                    }
                    text = t; textSize = 17f; setTextColor(android.graphics.Color.BLACK)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setOnClickListener { dlg.dismiss(); openPlayer(r, (l.startMs - 500).coerceAtLeast(0)) }
                }
                if (hit && focus == null) focus = tv
                list.addView(tv)
            }
            if (!r.transcriptDone && r.hasTranscript) list.addView(android.widget.TextView(this@NotebookActivity).apply {
                text = "… transcribed up to ${com.onyxnotes.transcribe.Transcript.time(r.transcriptUptoMs)} of ${com.onyxnotes.transcribe.Transcript.time(r.durationMs)}"
                textSize = 15f; setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            val scroll = android.widget.ScrollView(this@NotebookActivity).apply { addView(list) }
            dlg = AlertDialog.Builder(this@NotebookActivity).setTitle(r.title)
                .setView(scroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Copy / share…") { _, _ -> transcriptExport(r) }
                .create()
            show(dlg)
            focus?.let { f -> scroll.post { scroll.scrollTo(0, (f.top - dp(40)).coerceAtLeast(0)) } }
        }
    }

    private var transcriptToSave: Pair<String, String>? = null
    private val saveTranscript = registerForActivityResult(Pickers.CreateTypedDocument()) { uri ->
        val (_, text) = transcriptToSave ?: return@registerForActivityResult
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val res = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } } }
            toast(if (res.isSuccess) "Transcript saved" else "Couldn't save: ${res.exceptionOrNull()?.message}")
        }
    }

    private fun transcriptText(r: Recording, withTimes: Boolean): String {
        val lines = r.transcript.orEmpty()
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.LONG, java.text.DateFormat.SHORT).format(java.util.Date(r.startedAt))
        return "${r.title}\n$date · ${RecordingService.formatTime(r.durationMs)} · ${notebook.title}\n\n" +
            com.onyxnotes.transcribe.Transcript.plainText(lines, withTimes) + "\n"
    }

    private fun transcriptExport(r: Recording) {
        val opts = arrayOf("Copy text", "Copy text with times", "Share…", "Save as a text file…", "Put on the page…", "Put on the page with times…")
        show(AlertDialog.Builder(this).setTitle("Transcript of “${r.title}”").setItems(opts) { _, w ->
            when (w) {
                0, 1 -> {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(r.title, transcriptText(r, withTimes = w == 1)))
                    toast("Transcript copied")
                }
                2 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, r.title); putExtra(Intent.EXTRA_TEXT, transcriptText(r, false))
                }, "Share transcript"))
                3 -> {
                    transcriptToSave = r.title to transcriptText(r, withTimes = true)
                    saveTranscript.launch("${PdfExporter.safeName(r.title)}.txt" to "text/plain")
                }
                4, 5 -> {
                    val lines = r.transcript.orEmpty()
                    if (lines.isEmpty()) { toast("This transcript is empty"); return@setItems }
                    pendingText = com.onyxnotes.transcribe.Transcript.plainText(lines, withTimes = w == 5)
                    texting = true; eraser = false; selecting = false; listening = false
                    applyPen()
                    toast("Tap the page with the pen where the transcript should start.")
                }
            }
        }.setNegativeButton("Close", null).create())
    }

    /** Finds clips (in any notebook) where something was said. */
    private fun searchTranscripts() {
        val input = android.widget.EditText(this).apply { hint = "Words to look for"; isSingleLine = true; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        show(AlertDialog.Builder(this).setTitle("Search what was said").setView(input)
            .setMessage("Searches the transcripts and titles of the clips in all notebooks.")
            .setPositiveButton("Search") { _, _ ->
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) showSearchResults(q)
            }.setNegativeButton("Cancel", null).create())
    }

    private fun showSearchResults(q: String) {
        lifecycleScope.launch {
            data class Hit(val rec: Recording, val notebookTitle: String, val line: com.onyxnotes.transcribe.TranscriptLine?)
            val hits = DbWriter.read {
                db.searchTranscripts(q).flatMap { r ->
                    val nbTitle = db.getNotebook(r.notebookId)?.title ?: "?"
                    val lines = com.onyxnotes.transcribe.Transcript.matches(r.transcript.orEmpty(), q)
                    when {
                        lines.isNotEmpty() -> lines.take(20).map { Hit(r, nbTitle, it) }
                        r.title.contains(q, ignoreCase = true) -> listOf(Hit(r, nbTitle, null))
                        else -> emptyList()
                    }
                }
            }
            if (hits.isEmpty()) {
                show(AlertDialog.Builder(this@NotebookActivity).setTitle("“$q”")
                    .setMessage("Not found in any clip's transcript. (Clips that haven't been transcribed can't be searched.)")
                    .setPositiveButton("OK", null).create())
                return@launch
            }
            val labels = hits.map { h ->
                val where = if (h.rec.notebookId == notebook.id) h.rec.title else "${h.notebookTitle} › ${h.rec.title}"
                if (h.line == null) where else "$where · ${com.onyxnotes.transcribe.Transcript.time(h.line.startMs)}\n“${h.line.text}”"
            }.toTypedArray()
            show(AlertDialog.Builder(this@NotebookActivity).setTitle("“$q” · ${hits.size} found")
                .setItems(labels) { _, w ->
                    val h = hits[w]
                    val from = ((h.line?.startMs ?: 0) - 500).coerceAtLeast(0)
                    if (h.rec.notebookId == notebook.id) {
                        if (h.line == null) transcriptDialog(h.rec) else openPlayer(h.rec, from)
                    } else startActivity(playIntent(this@NotebookActivity, h.rec.notebookId, h.rec.uuid, from))
                }
                .setNegativeButton("Close", null).create())
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

}
