package com.onyxnotes.ink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import com.onyxnotes.data.BackgroundStyle
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The writing surface. Holds an offscreen bitmap of the current page (background + all strokes)
 * and copies it to the SurfaceView. Pen input comes from an [InkInput] engine.
 */
class InkCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : SurfaceView(context, attrs), SurfaceHolder.Callback, InkInputListener, LiveInkRenderer {

    interface Listener {
        fun onStrokeAdded(stroke: Stroke)
        fun onStrokesErased(strokes: List<Stroke>)
        /** Area eraser: [removed] strokes were replaced by what's left of them, [added]. */
        fun onStrokesSplit(removed: List<Stroke>, added: List<Stroke>) {}
        /** Pen tap with the listen tool. */
        fun onListenTap(pageX: Float, pageY: Float) {}
        /** Pen tap with the text tool. */
        fun onTextTap(pageX: Float, pageY: Float) {}
        /** Pen drag with the text tool, starting at (fromX, fromY). */
        fun onTextDrag(fromX: Float, fromY: Float, toX: Float, toY: Float) {}
        /** Finger swipe: +1 next page, -1 previous page. */
        fun onSwipe(direction: Int)
        /** Finger tap at a point in page units (used to follow PDF links). Return true if handled. */
        fun onTap(pageX: Float, pageY: Float): Boolean = false
        /** The on-screen size of the page changed; [pxPerUnit] = device pixels per page unit. */
        fun onPageScaleChanged(pxPerUnit: Float) {}
        /** The writing area is now [w] x [h] pixels. */
        fun onViewportChanged(w: Int, h: Int) {}
        /** The selection changed; [count] strokes are selected. */
        fun onSelectionChanged(count: Int) {}
        /** Strokes were changed in place (moved / recoloured): same ids, [before] → [after]. */
        fun onStrokesReplaced(before: List<Stroke>, after: List<Stroke>) {}
    }

    var listener: Listener? = null

    private var input: InkInput? = null
    private var pageId: Long = -1
    private var template = PageTemplate.BLANK
    private val strokes = ArrayList<Stroke>()
    private var bgStyle = BackgroundStyle()
    private var pageW = PageGeometry.WIDTH
    private var pageH = PageGeometry.HEIGHT
    private var pdfBitmap: android.graphics.Bitmap? = null
    private var pdfRect: RectF? = null

    private var pen = PenType.BALLPOINT
    private var color = Color.BLACK
    private var widthPage = PenType.BALLPOINT.defaultWidth
    private var eraserTool = false
    private var selectTool = false
    private val selected = LinkedHashSet<Long>()
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.BLACK; strokeWidth = 3f
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val handlePaint = Paint().apply { style = Paint.Style.FILL; color = Color.BLACK }
    private var paused = false

    private var content: Bitmap? = null
    private val pageToView = Matrix()
    private val viewToPage = Matrix()
    private var scale = 1f
    private val pageRect = RectF()
    private val surfaceReady get() = holder.surface?.isValid == true

    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val eraserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.GRAY; strokeWidth = 2f
    }
    private val marginColor = Color.rgb(0xE6, 0xE6, 0xE6)

    init {
        holder.addCallback(this)
        setZOrderOnTop(false)
    }

    val isLowLatency: Boolean get() = input?.isLowLatency == true

    // ------------------------------------------------------------------ lifecycle

    override fun surfaceCreated(h: SurfaceHolder) {
        if (input == null) input = InkInput.create(this, this, this)
    }

    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
        listener?.onViewportChanged(width, height)
        relayout()
        refreshSurface()
    }

    /** Fits the current page into the view and tells the pen engine where the page now is. */
    private fun relayout() {
        val oldScale = scale
        layoutPage(width, height)
        if (oldScale != scale) listener?.onPageScaleChanged(scale)
        rebuildContent()
        input?.let {
            it.setDrawingArea(Rect(pageRect.left.toInt(), pageRect.top.toInt(), pageRect.right.toInt(), pageRect.bottom.toInt()))
            applyPenToInput()
            it.setEraserTool(eraserTool)
            it.setSelectTool(selectTool)
            it.setPaused(paused)
        }
    }

    override fun surfaceDestroyed(h: SurfaceHolder) {
        input?.release()
        input = null
    }

    fun release() {
        input?.release()
        input = null
        content?.recycle()
        content = null
    }

    private fun layoutPage(w: Int, h: Int) {
        val margin = 0f
        scale = min((w - margin * 2) / pageW, (h - margin * 2) / pageH)
        val pw = pageW * scale
        val ph = pageH * scale
        val left = ((w - pw) / 2f).toInt().toFloat()
        val top = ((h - ph) / 2f).toInt().toFloat()
        pageRect.set(left, top, left + pw, top + ph)
        pageToView.reset()
        pageToView.postScale(scale, scale)
        pageToView.postTranslate(left, top)
        pageToView.invert(viewToPage)
        if (content?.width != w || content?.height != h) {
            content?.recycle()
            content = Bitmap.createBitmap(max(1, w), max(1, h), Bitmap.Config.ARGB_8888)
        }
    }

    // ------------------------------------------------------------------ public API

    /** Device pixels per page unit at the current size (for rendering PDF pages sharply). */
    val pxPerUnit: Float get() = scale

    /**
     * Shows a page. For pages of an imported PDF, [pdf] is the PDF page bitmap and [pdfArea] where it
     * sits (page units); the bitmap can be replaced later with [setPdfBitmap].
     */
    fun showPage(
        pageId: Long, template: PageTemplate, pageStrokes: List<Stroke>,
        pdf: android.graphics.Bitmap? = null, pdfArea: RectF? = null,
        width: Float = PageGeometry.WIDTH, height: Float = PageGeometry.HEIGHT,
        style: BackgroundStyle = BackgroundStyle(),
        pageTexts: List<com.onyxnotes.data.TextBox> = emptyList(),
    ) {
        this.bgStyle = style
        texts.clear(); texts.addAll(pageTexts)
        val sizeChanged = width != pageW || height != pageH
        pageW = width; pageH = height
        if (sizeChanged && this.width > 0 && this.height > 0) relayout()
        if (this.pageId != pageId && selected.isNotEmpty()) { selected.clear(); listener?.onSelectionChanged(0) }
        this.pageId = pageId
        this.template = template
        this.pdfBitmap = pdf
        this.pdfRect = pdfArea
        strokes.clear()
        strokes.addAll(pageStrokes)
        rebuildContent()
        refreshSurface()
    }

    fun setPdfBitmap(pdf: android.graphics.Bitmap?) {
        if (pdfRect == null) return
        pdfBitmap = pdf
        rebuildContent(); refreshSurface()
    }

    fun setBackground(template: PageTemplate, style: BackgroundStyle) {
        this.template = template
        this.bgStyle = style
        rebuildContent(); refreshSurface()
    }

    fun setPen(pen: PenType, color: Int, widthPage: Float) {
        this.pen = pen; this.color = color; this.widthPage = widthPage
        applyPenToInput()
    }

    fun setEraserTool(enabled: Boolean) {
        eraserTool = enabled
        input?.setEraserTool(enabled)
    }

    /** Pause pen capture while dialogs/menus cover the canvas. */
    // ------------------------------------------------------------------ selection

    /** Tools where a pen tap means "here": Listen (play the writing's audio) and Text. */
    enum class TapTool { NONE, LISTEN, TEXT }
    private var tapTool = TapTool.NONE
    fun setTapTool(tool: TapTool) {
        tapTool = tool
        input?.setSelectTool(selectTool || tool != TapTool.NONE)
    }

    fun setSelectTool(enabled: Boolean) {
        selectTool = enabled
        input?.setSelectTool(enabled || tapTool != TapTool.NONE)
        if (!enabled && selected.isNotEmpty()) clearSelection()
    }

    val selectedStrokes: List<Stroke> get() = strokes.filter { it.id in selected }

    fun clearSelection() {
        if (selected.isEmpty()) return
        selected.clear()
        rebuildContent(); refreshSurface()
        listener?.onSelectionChanged(0)
    }

    fun select(ids: Collection<Long>) {
        selected.clear(); selected.addAll(ids)
        rebuildContent(); refreshSurface()
        listener?.onSelectionChanged(selected.size)
    }

    /** Swaps in changed versions of existing strokes (matched by id), e.g. for undo of a move. */
    fun replaceStrokes(list: List<Stroke>) {
        val byId = list.associateBy { it.id }
        for (i in strokes.indices) byId[strokes[i].id]?.let { strokes[i] = it }
        rebuildContent(); refreshSurface()
    }

    override fun onSelectPath(points: FloatArray) {
        if (pageId < 0 || points.isEmpty()) return
        val pts = toPage(points)
        if (tapTool != TapTool.NONE) {
            // A pen tap (or short touch): where it started is what was meant.
            refreshSurface() // clear the dashed trace
            val n = pts.size / 3
            when {
                tapTool == TapTool.LISTEN -> listener?.onListenTap(pts[0], pts[1])
                Selection.isTap(pts) -> listener?.onTextTap(pts[0], pts[1])
                else -> listener?.onTextDrag(pts[0], pts[1], pts[(n - 1) * 3], pts[(n - 1) * 3 + 1])
            }
            return
        }
        val box = Selection.bounds(selectedStrokes)
        val n = pts.size / 3
        val startsOnSelection = box != null && RectF(box).apply { inset(-24f, -24f) }.contains(pts[0], pts[1])
        when {
            // Drag that starts on the selection: move it.
            startsOnSelection && !Selection.isTap(pts) -> {
                val dx = pts[(n - 1) * 3] - pts[0]; val dy = pts[(n - 1) * 3 + 1] - pts[1]
                val before = selectedStrokes
                val after = Selection.moved(before, dx, dy)
                replaceStrokesQuiet(after)
                rebuildContent(); refreshSurface()
                listener?.onStrokesReplaced(before, after)
            }
            // Tap: select the stroke under the pen, or clear the selection.
            Selection.isTap(pts) -> {
                val hit = Selection.hit(strokes, pts[0], pts[1])
                if (hit != null) select(listOf(hit.id)) else { selected.clear(); rebuildContent(); refreshSurface(); listener?.onSelectionChanged(0) }
            }
            // Lasso.
            else -> select(Selection.lasso(strokes, pts).map { it.id })
        }
    }

    private fun replaceStrokesQuiet(list: List<Stroke>) {
        val byId = list.associateBy { it.id }
        for (i in strokes.indices) byId[strokes[i].id]?.let { strokes[i] = it }
    }

    private fun drawSelection(c: Canvas) {
        val box = Selection.bounds(selectedStrokes) ?: return
        box.inset(-10f, -10f)
        c.drawRect(box, selectionPaint)
        val h = 9f
        for (x in floatArrayOf(box.left, box.right)) for (y in floatArrayOf(box.top, box.bottom)) {
            c.drawRect(x - h, y - h, x + h, y + h, handlePaint)
        }
    }

    fun setInputPaused(paused: Boolean) {
        this.paused = paused
        applyPause()
    }

    private var pausedNow = false

    /**
     * Pauses or resumes the pen layer. Pausing drops the fast ink from the screen, so the page is
     * repainted from our copy straight away: otherwise strokes the e-ink panel hadn't taken from
     * our copy yet would vanish until the next full refresh.
     */
    private fun applyPause() {
        val p = paused || uiHold
        input?.setPaused(p)
        if (p && !pausedNow && !inkDirty.isEmpty) { blit(Rect(inkDirty)); inkDirty.setEmpty() }
        pausedNow = p
    }

    /** Where new ink was painted into our copy while the fast ink was showing it. */
    private val inkDirty = Rect()

    private var uiHold = false

    /** When pen input last arrived (uptime ms). */
    var lastPenInputAt = 0L
        private set

    fun markPenInput() { lastPenInputAt = android.os.SystemClock.uptimeMillis() }

    /**
     * Lets held-back screen updates (toolbars…) through. If ink was added since the page was
     * last repainted, the page is repainted from our copy at the same time, so no stroke
     * disappears when the fast ink is dropped.
     */
    fun releaseHeldUpdates() {
        val inp = input ?: return
        if (!inkDirty.isEmpty) { val r = Rect(inkDirty); inkDirty.setEmpty(); inp.redrawSurface { blit(r) } }
        else inp.releaseHeldUpdates()
    }

    /**
     * While a toolbar is being touched, the pen layer steps aside: on Boox, low-latency pen mode
     * holds back screen updates of everything else, which would make buttons seem unresponsive.
     */
    fun holdInputForUi(hold: Boolean) {
        if (uiHold == hold) return
        // Never while writing: a palm resting on a toolbar mustn't interrupt the stroke.
        if (hold && (input?.isPenDown == true || android.os.SystemClock.uptimeMillis() - lastPenInputAt < 400)) return
        uiHold = hold
        applyPause()
    }

    /** Re-add strokes (undo of erase / redo of draw). */
    fun addStrokes(list: List<Stroke>) {
        strokes.addAll(list)
        strokes.sortWith(compareBy<Stroke>({ it.createdAt }, { it.id }))
        rebuildContent(); refreshSurface()
    }

    fun removeStrokes(ids: Set<Long>) {
        strokes.removeAll { it.id in ids }
        if (selected.removeAll(ids)) listener?.onSelectionChanged(selected.size)
        rebuildContent(); refreshSurface()
    }

    fun deepRefresh() {
        rebuildContent()
        refreshSurface()
        input?.fullScreenRefresh()
    }

    fun currentStrokes(): List<Stroke> = strokes.toList()

    /** The topmost stroke at a point (page units), e.g. to play the audio from when it was written. */
    fun strokeAt(pageX: Float, pageY: Float): Stroke? = Selection.hit(strokes, pageX, pageY, radius = 22f)

    private fun applyPenToInput() {
        input?.setPen(pen, color, max(1f, widthPage * scale))
    }

    // ------------------------------------------------------------------ rendering

    private fun rebuildContent() {
        val bmp = content ?: return
        val c = Canvas(bmp)
        c.drawColor(marginColor)
        c.save()
        c.concat(pageToView)
        c.clipRect(0f, 0f, pageW, pageH)
        PageRenderer.drawPage(c, template, strokes, pdfBitmap, pdfRect, pageW, pageH, bgStyle, texts)
        if (selected.isNotEmpty()) drawSelection(c)
        c.restore()
    }

    private fun drawStrokeToContent(s: Stroke) {
        val bmp = content ?: return
        val c = Canvas(bmp)
        c.concat(pageToView)
        c.clipRect(0f, 0f, pageW, pageH)
        StrokeRenderer.draw(c, s)
    }

    private fun blit(dirty: Rect?) {
        val bmp = content ?: return
        if (!surfaceReady) return
        val canvas = try {
            if (dirty != null) holder.lockCanvas(Rect(dirty)) else holder.lockCanvas()
        } catch (e: Exception) { null } ?: return
        try {
            canvas.drawBitmap(bmp, 0f, 0f, null)
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    /** Full repaint that is guaranteed to become visible (leaves raw-drawing mode briefly). */
    private fun refreshSurface() {
        inkDirty.setEmpty()
        val inp = input
        if (inp == null) blit(null) else inp.redrawSurface { blit(null) }
    }

    private fun viewRectOf(s: Stroke): Rect {
        val r = RectF(s.bounds)
        pageToView.mapRect(r)
        val out = Rect()
        r.roundOut(out)
        out.inset(-4, -4)
        return out
    }

    // LiveInkRenderer — used by the generic (non-Boox) engine while the pen moves.
    override fun drawLiveSegment(pen: PenType, color: Int, widthPx: Float, x0: Float, y0: Float, x1: Float, y1: Float, pressure: Float) {
        if (!surfaceReady) return
        val w = when (pen) {
            PenType.FOUNTAIN -> widthPx * (0.35f + pressure)
            PenType.BRUSH -> widthPx * (0.12f + 1.6f * pressure * pressure)
            else -> widthPx
        }
        val dirty = Rect(
            (min(x0, x1) - w - 2).toInt(), (min(y0, y1) - w - 2).toInt(),
            (max(x0, x1) + w + 2).toInt(), (max(y0, y1) + w + 2).toInt()
        )
        val canvas = try { holder.lockCanvas(dirty) } catch (e: Exception) { null } ?: return
        try {
            content?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            livePaint.color = color
            livePaint.alpha = if (pen == PenType.MARKER) 0x66 else 0xFF
            livePaint.strokeWidth = w
            canvas.drawLine(x0, y0, x1, y1, livePaint)
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
        // Keep the segment in the bitmap so later dirty-rect blits don't erase it.
        content?.let { Canvas(it).drawLine(x0, y0, x1, y1, livePaint) }
    }

    override fun drawEraserFeedback(x: Float, y: Float) {
        if (!surfaceReady) return
        val r = eraserRadius * scale
        val dirty = Rect((x - r - 4).toInt(), (y - r - 4).toInt(), (x + r + 4).toInt(), (y + r + 4).toInt())
        val canvas = try { holder.lockCanvas(dirty) } catch (e: Exception) { null } ?: return
        try {
            content?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            canvas.drawCircle(x, y, r, eraserPaint)
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    // ------------------------------------------------------------------ InkInputListener

    override fun onPenStroke(points: FloatArray) {
        if (pageId < 0 || points.size < 3) return
        val pagePts = toPage(points)
        val stroke = Stroke(IdGen.next(), pageId, pen, color, widthPage, pagePts)
        strokes.add(stroke)
        if (input?.isLowLatency == true) {
            // Fast ink is already on screen; paint our copy into the bitmap and surface region.
            drawStrokeToContent(stroke)
            val r = viewRectOf(stroke)
            blit(r)
            inkDirty.union(r)
        } else {
            // Generic path drew approximate live segments; re-render the stroke properly.
            rebuildContent()
            blit(viewRectOf(stroke))
        }
        listener?.onStrokeAdded(stroke)
    }

    // ------------------------------------------------------------------ text boxes

    private val texts = ArrayList<com.onyxnotes.data.TextBox>()
    val pageTexts: List<com.onyxnotes.data.TextBox> get() = texts
    val pageWidth get() = pageW
    val pageHeight get() = pageH

    /** The text box at a point (page units), with a little slack around it. */
    fun textAt(x: Float, y: Float): com.onyxnotes.data.TextBox? =
        texts.lastOrNull { TextRenderer.bounds(it).apply { inset(-16f, -16f) }.contains(x, y) }

    /** Adds [add] (replacing any with the same id) and removes [removeIds]; redraws. */
    fun updateTexts(add: List<com.onyxnotes.data.TextBox>, removeIds: Collection<Long> = emptyList()) {
        val gone = removeIds.toSet() + add.map { it.id }
        texts.removeAll { it.id in gone }
        texts.addAll(add.filter { it.pageId == pageId })
        texts.sortWith(compareBy({ it.createdAt }, { it.id }))
        rebuildContent(); refreshSurface()
    }

    /** Erase whole strokes (true) or only the parts the eraser touches (false). */
    var eraseWholeStrokes = true
    /** Eraser size (radius, page units). */
    var eraserRadius = ERASER_RADIUS

    override fun onEraserPath(points: FloatArray) {
        if (pageId < 0 || points.isEmpty()) return
        val pagePts = toPage(points)
        if (!eraseWholeStrokes) { eraseArea(pagePts); return }
        val hit = strokes.filter { intersects(it, pagePts) }
        if (hit.isEmpty()) {
            if (input?.isLowLatency != true) blit(null) // clear eraser cursor
            return
        }
        strokes.removeAll(hit.toSet())
        rebuildContent()
        refreshSurface()
        listener?.onStrokesErased(hit)
    }

    // ------------------------------------------------------------------ live erasing

    /** Strokes on the page when the current eraser gesture began (id → stroke). */
    private var eraseStart: Map<Long, Stroke>? = null

    override fun onEraserMove(points: FloatArray, done: Boolean) {
        if (pageId < 0) return
        val start = eraseStart ?: strokes.associateBy { it.id }.also { eraseStart = it }
        val pts = toPage(points)
        val dirty = RectF()
        if (eraseWholeStrokes) {
            val hit = strokes.filter { intersects(it, pts) }
            if (hit.isNotEmpty()) {
                val ids = hit.map { it.id }.toSet()
                strokes.removeAll { it.id in ids }
                selected.removeAll(ids)
                hit.forEach { dirty.union(it.bounds) }
            }
        } else {
            val removed = ArrayList<Stroke>(); val added = ArrayList<Stroke>()
            for (s in strokes) {
                val rest = Selection.eraseArea(s, pts, eraserRadius) ?: continue
                removed += s; added += rest
            }
            if (removed.isNotEmpty()) {
                val ids = removed.map { it.id }.toSet()
                strokes.removeAll { it.id in ids }
                selected.removeAll(ids)
                strokes.addAll(added)
                strokes.sortWith(compareBy<Stroke>({ it.createdAt }, { it.id }))
                removed.forEach { dirty.union(it.bounds) }
            }
        }
        if (!dirty.isEmpty) { redrawRegion(dirty); eraseDirty.union(dirty) }
        if (!done) return
        // Show the erased area once more in full quality (live updates were fast black-and-white).
        if (!eraseDirty.isEmpty) redrawRegion(eraseDirty)
        eraseDirty.setEmpty()
        // The whole gesture as one change (for undo and saving).
        eraseStart = null
        val now = strokes.map { it.id }.toSet()
        val gone = start.values.filter { it.id !in now }
        val new = strokes.filter { it.id !in start }
        when {
            gone.isEmpty() -> Unit
            new.isEmpty() -> listener?.onStrokesErased(gone)
            else -> listener?.onStrokesSplit(gone, new)
        }
    }

    /** Re-renders just [pageArea] (page units) of our copy of the page and shows it. */
    private fun redrawRegion(pageArea: RectF) {
        val bmp = content ?: return
        val area = RectF(pageArea).apply { inset(-4f, -4f) }
        val vr = RectF(area); pageToView.mapRect(vr)
        val r = Rect(); vr.roundOut(r); r.inset(-2, -2)
        if (!r.intersect(0, 0, bmp.width, bmp.height)) return
        val c = Canvas(bmp)
        c.save()
        c.clipRect(r)
        c.drawColor(marginColor)
        c.concat(pageToView)
        c.clipRect(0f, 0f, pageW, pageH)
        PageRenderer.drawPage(c, template, strokes.filter { RectF.intersects(it.bounds, area) }, pdfBitmap, pdfRect, pageW, pageH, bgStyle, texts)
        if (selected.isNotEmpty()) drawSelection(c)
        c.restore()
        blit(r)
    }

    /** See [InkInput.refreshRegionOf]. */
    fun refreshRegionOf(v: View, fast: Boolean = false) = input?.refreshRegionOf(v, fast)

    /** Everything the current eraser gesture changed (page units). */
    private val eraseDirty = RectF()

    private fun eraseArea(eraser: FloatArray) {
        val removed = ArrayList<Stroke>()
        val added = ArrayList<Stroke>()
        for (s in strokes) {
            val rest = Selection.eraseArea(s, eraser, eraserRadius) ?: continue
            removed += s; added += rest
        }
        if (removed.isEmpty()) {
            if (input?.isLowLatency != true) blit(null)
            return
        }
        val gone = removed.map { it.id }.toSet()
        strokes.removeAll { it.id in gone }
        strokes.addAll(added)
        strokes.sortWith(compareBy<Stroke>({ it.createdAt }, { it.id }))
        selected.removeAll(gone)
        rebuildContent()
        refreshSurface()
        listener?.onStrokesSplit(removed, added)
    }

    /** Undo/redo of an area erase: take out [remove] (by id) and put back [add]. */
    fun swapStrokes(remove: Collection<Stroke>, add: List<Stroke>) {
        val ids = remove.map { it.id }.toSet()
        strokes.removeAll { it.id in ids }
        strokes.addAll(add)
        strokes.sortWith(compareBy<Stroke>({ it.createdAt }, { it.id }))
        rebuildContent(); refreshSurface()
    }

    private fun toPage(points: FloatArray): FloatArray {
        val out = points.copyOf()
        val xy = FloatArray(2)
        var i = 0
        while (i < out.size) {
            xy[0] = out[i]; xy[1] = out[i + 1]
            viewToPage.mapPoints(xy)
            out[i] = xy[0].coerceIn(0f, pageW)
            out[i + 1] = xy[1].coerceIn(0f, pageH)
            i += 3
        }
        return out
    }

    private fun intersects(s: Stroke, eraser: FloatArray): Boolean {
        val radius = eraserRadius + s.width / 2f
        val b = s.bounds
        val pts = s.points
        var i = 0
        while (i < eraser.size) {
            val ex = eraser[i]; val ey = eraser[i + 1]
            if (ex >= b.left - radius && ex <= b.right + radius && ey >= b.top - radius && ey <= b.bottom + radius) {
                if (s.pointCount == 1) {
                    if (hypot(ex - pts[0], ey - pts[1]) <= radius) return true
                } else {
                    var j = 0
                    while (j + 3 < pts.size) {
                        if (distToSegment(ex, ey, pts[j], pts[j + 1], pts[j + 3], pts[j + 4]) <= radius) return true
                        j += 3
                    }
                }
            }
            i += 3
        }
        return false
    }

    private fun distToSegment(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        if (len2 == 0f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    // ------------------------------------------------------------------ touch

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            val start = e1 ?: return false
            val dx = e2.x - start.x
            val dy = e2.y - start.y
            if (abs(dx) > width / 5f && abs(dx) > abs(dy) * 1.5f) {
                listener?.onSwipe(if (dx < 0) 1 else -1)
                return true
            }
            return false
        }
    })

    // Finger taps are watched here, before anything else sees the touch (the Onyx pen layer can
    // install its own touch listener), and allow for the jitter of e-ink touch screens.
    private val tapSlop = 28 * resources.displayMetrics.density
    private var tapX = 0f
    private var tapY = 0f
    private var tapCandidate = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val tool = event.getToolType(0)
        if (tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_UNKNOWN) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { tapCandidate = true; tapX = event.x; tapY = event.y }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tapCandidate = false
                MotionEvent.ACTION_MOVE -> if (hypot(event.x - tapX, event.y - tapY) > tapSlop) tapCandidate = false
                MotionEvent.ACTION_UP -> if (tapCandidate && event.eventTime - event.downTime < 700) {
                    tapCandidate = false
                    val pt = floatArrayOf(tapX, tapY)
                    viewToPage.mapPoints(pt)
                    post { listener?.onTap(pt[0], pt[1]) }
                }
            }
        } else tapCandidate = false
        return super.dispatchTouchEvent(event)
    }

    /** The stroke nearest to a point (page units), within [maxDistance], among [among] (default: all). */
    fun nearestStroke(pageX: Float, pageY: Float, maxDistance: Float, among: (Stroke) -> Boolean = { true }): Stroke? =
        Selection.nearest(strokes.filter(among), pageX, pageY, maxDistance)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (input?.onTouchEvent(event) == true) return true
        // Fingers (pen is handled by the raw-drawing engine on Boox): swipe to turn pages.
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
            gestures.onTouchEvent(event)
            return true
        }
        return super.onTouchEvent(event)
    }

    companion object {
        /** Eraser radius in page units. */
        const val ERASER_RADIUS = 14f
    }
}
