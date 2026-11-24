package com.onyxnotes.ink

import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.SurfaceView
import com.onyxnotes.data.PenType

/** Receives finished pen gestures in view coordinates. */
interface InkInputListener {
    /** A completed stroke: packed x,y,pressure(0..1) triples in view pixels. */
    fun onPenStroke(points: FloatArray)

    /** An eraser gesture (pen eraser end, side button, or eraser tool): packed x,y,pressure triples. */
    fun onEraserPath(points: FloatArray)

    /** A gesture made with the selection tool (a lasso, a tap, or a drag of the selection). */
    fun onSelectPath(points: FloatArray) {}

    /**
     * Live erasing (eraser tool on Boox): new eraser points as the pen moves (x,y,pressure
     * triples in view pixels, starting with the previous batch's last point), and [done] when the
     * pen lifts.
     */
    fun onEraserMove(points: FloatArray, done: Boolean) {}
}

/**
 * Abstraction over how pen input is captured and how live ink is shown while writing.
 *
 *  * [OnyxInkInput] – Boox raw-drawing mode: the e-ink controller paints ink directly as the pen
 *    moves (the same mechanism the built-in Notes app uses), bypassing Android's normal render +
 *    e-ink refresh cycle. This is what removes the refresh lag.
 *  * [GenericInkInput] – ordinary MotionEvent drawing for any other Android device.
 */
interface InkInput {
    val isLowLatency: Boolean

    /** The drawable page area changed (view-local pixels). */
    fun setDrawingArea(area: Rect)

    fun setPen(pen: PenType, color: Int, widthPx: Float)

    /** When true, pen-tip input erases instead of inking (eraser tool selected in the toolbar). */
    fun setEraserTool(enabled: Boolean)

    /** When true, the pen draws a dashed selection lasso instead of ink. */
    fun setSelectTool(enabled: Boolean)

    /** Suspend pen capture, e.g. while a dialog or menu is open over the canvas. */
    fun setPaused(paused: Boolean)

    /**
     * Run [redraw] (which repaints the surface) such that the result becomes visible. For the
     * Onyx engine this temporarily leaves raw-drawing mode, which also clears the fast ink layer.
     */
    fun redrawSurface(redraw: () -> Unit)

    /** Deep e-ink refresh to clear ghosting. */
    fun fullScreenRefresh() {}

    /** Lets screen updates of the rest of the UI through (Boox pen mode can hold them back). */
    fun releaseHeldUpdates() {}

    /** Asks the e-ink panel to redraw [v] now (Boox pen mode can hold back its updates). */
    fun refreshRegionOf(v: android.view.View, fast: Boolean = false) {}

    /** True while the pen is touching the page (mid-stroke). */
    val isPenDown: Boolean get() = false

    /** Forward non-raw touch events. Returns true if consumed. */
    fun onTouchEvent(event: MotionEvent): Boolean = false

    fun release()

    companion object {
        fun isOnyxDevice(): Boolean {
            val m = Build.MANUFACTURER.lowercase()
            val b = Build.BRAND.lowercase()
            return m.contains("onyx") || b.contains("onyx") || b.contains("boox")
        }

        fun create(view: SurfaceView, listener: InkInputListener, liveRenderer: LiveInkRenderer): InkInput {
            if (isOnyxDevice()) {
                try {
                    return OnyxInkInput(view, listener)
                } catch (t: Throwable) {
                    android.util.Log.w("OnyxNotes", "Onyx raw drawing unavailable, falling back", t)
                }
            }
            return GenericInkInput(listener, liveRenderer)
        }
    }
}

/** Implemented by the canvas so the generic engine can paint ink while the pen moves. */
interface LiveInkRenderer {
    fun drawLiveSegment(pen: PenType, color: Int, widthPx: Float, x0: Float, y0: Float, x1: Float, y1: Float, pressure: Float)
    fun drawEraserFeedback(x: Float, y: Float)
}

/** Plain Android input path (phones, tablets, emulator, non-Boox e-readers). */
class GenericInkInput(
    private val listener: InkInputListener,
    private val live: LiveInkRenderer,
) : InkInput {
    override val isLowLatency = false

    private var area = Rect()
    private var pen = PenType.BALLPOINT
    private var color = 0xFF000000.toInt()
    private var widthPx = 3f
    private var eraserTool = false
    private var selectTool = false
    private var selecting = false
    private var paused = false

    private var points = FloatArray(512)
    private var count = 0
    private var erasing = false
    private var active = false

    override fun setDrawingArea(area: Rect) { this.area = Rect(area) }
    override fun setPen(pen: PenType, color: Int, widthPx: Float) {
        this.pen = pen; this.color = color; this.widthPx = widthPx
    }
    override fun setEraserTool(enabled: Boolean) { eraserTool = enabled }
    override fun setSelectTool(enabled: Boolean) { selectTool = enabled }
    override fun setPaused(paused: Boolean) { this.paused = paused }
    override fun redrawSurface(redraw: () -> Unit) = redraw()
    override fun release() {}

    private fun add(x: Float, y: Float, p: Float) {
        if (count + 3 > points.size) points = points.copyOf(points.size * 2)
        points[count++] = x; points[count++] = y; points[count++] = p
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (paused) return false
        val tool = event.getToolType(0)
        if (tool == MotionEvent.TOOL_TYPE_FINGER && stylusSeen) return false // palm/finger → gestures
        if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) stylusSeen = true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!area.contains(event.x.toInt(), event.y.toInt())) return false
                count = 0
                active = true
                erasing = eraserTool || tool == MotionEvent.TOOL_TYPE_ERASER ||
                    (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
                selecting = selectTool && !erasing
                add(event.x, event.y, pressureOf(event.pressure, tool))
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!active) return false
                for (h in 0 until event.historySize) {
                    feed(event.getHistoricalX(h), event.getHistoricalY(h), pressureOf(event.getHistoricalPressure(h), tool))
                }
                feed(event.x, event.y, pressureOf(event.pressure, tool))
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!active) return false
                active = false
                val out = points.copyOf(count)
                when {
                    erasing -> listener.onEraserPath(out)
                    selecting -> listener.onSelectPath(out)
                    else -> listener.onPenStroke(out)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                active = false; count = 0
                return true
            }
        }
        return false
    }

    private fun feed(x: Float, y: Float, p: Float) {
        val cx = x.coerceIn(area.left.toFloat(), area.right.toFloat())
        val cy = y.coerceIn(area.top.toFloat(), area.bottom.toFloat())
        val lx = points[count - 3]; val ly = points[count - 2]
        add(cx, cy, p)
        when {
            erasing -> live.drawEraserFeedback(cx, cy)
            selecting -> live.drawLiveSegment(PenType.BALLPOINT, 0xFF888888.toInt(), 2f, lx, ly, cx, cy, p)
            else -> live.drawLiveSegment(pen, color, widthPx, lx, ly, cx, cy, p)
        }
    }

    private fun pressureOf(raw: Float, tool: Int): Float =
        if (tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_MOUSE) 0.5f
        else raw.coerceIn(0f, 1f)

    companion object {
        @Volatile private var stylusSeen = false
    }
}
