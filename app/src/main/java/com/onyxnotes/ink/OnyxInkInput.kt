package com.onyxnotes.ink

import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceView
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import com.onyxnotes.data.PenType

/**
 * Boox low-latency pen input using the Onyx pen SDK's raw-drawing mode.
 *
 * While raw drawing is enabled the e-ink controller draws the stroke itself, directly from the
 * digitizer, as the pen moves — no Android frame, no e-ink waveform refresh — which is why it has
 * no visible lag. When the pen lifts we receive the full point list, store the stroke and paint it
 * into our own bitmap so the page survives redraws, page turns and export.
 */
class OnyxInkInput(
    private val view: SurfaceView,
    private val listener: InkInputListener,
) : InkInput {

    override val isLowLatency = true

    @Volatile private var penDown = false
    override val isPenDown get() = penDown

    private val main = Handler(Looper.getMainLooper())
    private val maxPressure: Float = runCatching { EpdController.getMaxTouchPressure() }
        .getOrDefault(0f).takeIf { it > 0f } ?: 4096f

    private var area = Rect()
    private var opened = false
    private var paused = false
    private var eraserTool = false
    private var selectTool = false
    private var pen = PenType.BALLPOINT
    private var color = Color.BLACK
    private var widthPx = 3f

    private val callback = object : RawInputCallback() {
        override fun onBeginRawDrawing(b: Boolean, p: TouchPoint) { penDown = true }
        override fun onEndRawDrawing(b: Boolean, p: TouchPoint) { penDown = false }
        override fun onRawDrawingTouchPointMoveReceived(p: TouchPoint) {}

        override fun onRawDrawingTouchPointListReceived(list: TouchPointList) {
            val pts = pack(list)
            main.post {
                when {
                    eraserTool -> listener.onEraserPath(pts)
                    selectTool -> listener.onSelectPath(pts)
                    else -> listener.onPenStroke(pts)
                }
            }
        }

        override fun onBeginRawErasing(b: Boolean, p: TouchPoint) { penDown = true }
        override fun onEndRawErasing(b: Boolean, p: TouchPoint) { penDown = false }
        override fun onRawErasingTouchPointMoveReceived(p: TouchPoint) {}

        override fun onRawErasingTouchPointListReceived(list: TouchPointList) {
            val pts = pack(list)
            main.post { listener.onEraserPath(pts) }
        }

        override fun onPenUpRefresh(rect: RectF) {
            // Our surface already holds the finished stroke (painted in onPenStroke); let the
            // SDK's pen-up refresh reveal it with the correct colours.
        }
    }

    private val helper: TouchHelper = TouchHelper.create(view, callback)

    private fun pack(list: TouchPointList): FloatArray {
        val n = list.size()
        val out = FloatArray(n * 3)
        for (i in 0 until n) {
            val p = list.get(i)
            out[i * 3] = p.x
            out[i * 3 + 1] = p.y
            out[i * 3 + 2] = (p.pressure / maxPressure).coerceIn(0f, 1f)
        }
        return out
    }

    override fun setDrawingArea(area: Rect) {
        if (area.isEmpty) return
        this.area = Rect(area)
        try {
            if (opened) {
                helper.setRawDrawingEnabled(false)
                helper.closeRawDrawing()
            }
            helper.setLimitRect(Rect(area), ArrayList())
                .openRawDrawing()
            opened = true
            helper.enableSideBtnErase(true)
            applyPen()
            enableRaw(!paused)
        } catch (t: Throwable) {
            Log.e(TAG, "openRawDrawing failed", t)
        }
    }

    override fun setPen(pen: PenType, color: Int, widthPx: Float) {
        this.pen = pen; this.color = color; this.widthPx = widthPx
        if (opened) applyPen()
    }

    private fun applyPen() {
        val style = when (pen) {
            PenType.BALLPOINT -> TouchHelper.STROKE_STYLE_PENCIL
            PenType.FOUNTAIN -> TouchHelper.STROKE_STYLE_FOUNTAIN
            PenType.PENCIL -> TouchHelper.STROKE_STYLE_CHARCOAL_V2
            PenType.MARKER -> TouchHelper.STROKE_STYLE_MARKER
            PenType.BRUSH -> TouchHelper.STROKE_STYLE_NEO_BRUSH
        }
        if (selectTool) {
            // Selection lasso: thin dashed grey line, drawn live like ink.
            helper.setStrokeStyle(TouchHelper.STROKE_STYLE_DASH)
            helper.setStrokeWidth(3f)
            helper.setStrokeColor(0xFF777777.toInt())
        } else {
            helper.setStrokeStyle(style)
            helper.setStrokeWidth(widthPx)
            helper.setStrokeColor(color or 0xFF000000.toInt())
        }
        helper.setRawDrawingRenderEnabled(true)
    }

    /**
     * The eraser tool doesn't use raw drawing: the pen's ordinary touch events are handled
     * directly (see [onTouchEvent]), so erased ink disappears from the page as the pen moves
     * instead of only after lifting it. (The pen's side button still erases through raw input.)
     */
    override fun setEraserTool(enabled: Boolean) {
        if (eraserTool == enabled) return
        eraserTool = enabled
        if (opened) enableRaw(!paused)
    }

    private var erasing = false
    private val eraserPts = ArrayList<Float>()
    private var lastX = 0f
    private var lastY = 0f

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!eraserTool || paused || !opened) return false
        val tool = event.getToolType(0)
        if (tool != android.view.MotionEvent.TOOL_TYPE_STYLUS && tool != android.view.MotionEvent.TOOL_TYPE_ERASER) return false
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                if (!area.contains(event.x.toInt(), event.y.toInt())) return false
                erasing = true; penDown = true
                fastUpdates(true)
                eraserPts.clear(); lastX = event.x; lastY = event.y
                listener.onEraserMove(floatArrayOf(event.x, event.y, 1f), false)
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!erasing) return false
                eraserPts.clear(); eraserPts += lastX; eraserPts += lastY; eraserPts += 1f
                for (h in 0 until event.historySize) { eraserPts += event.getHistoricalX(h); eraserPts += event.getHistoricalY(h); eraserPts += 1f }
                eraserPts += event.x; eraserPts += event.y; eraserPts += 1f
                lastX = event.x; lastY = event.y
                listener.onEraserMove(eraserPts.toFloatArray(), false)
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (!erasing) return false
                erasing = false; penDown = false
                fastUpdates(false) // the final redraw is in full quality (colours)
                listener.onEraserMove(floatArrayOf(lastX, lastY, 1f, event.x, event.y, 1f), true)
            }
            else -> return erasing
        }
        return true
    }

    /** Fast (black-and-white) e-ink updates while erasing, so the page keeps up with the pen. */
    private fun fastUpdates(on: Boolean) = runCatching {
        if (on) EpdController.setViewDefaultUpdateMode(view, UpdateMode.DU) else EpdController.resetViewUpdateMode(view)
    }

    override fun setSelectTool(enabled: Boolean) {
        selectTool = enabled
        if (opened) applyPen()
    }

    override fun setPaused(paused: Boolean) {
        this.paused = paused
        if (opened) enableRaw(!paused)
    }

    /**
     * Switches raw drawing on or off. Switching it on resets the SDK's drawing settings (with
     * the eraser that brought back black "ink" while erasing), so they're applied again.
     */
    private fun enableRaw(on: Boolean) {
        val really = on && !eraserTool
        helper.setRawDrawingEnabled(really)
        if (really) applyPen()
    }

    override fun redrawSurface(redraw: () -> Unit) {
        if (!opened || paused) { redraw(); return }
        // Leaving raw-drawing mode drops the fast ink overlay so the freshly painted surface
        // (after undo, erase, page turn…) is what the e-ink panel shows.
        helper.setRawDrawingEnabled(false)
        redraw()
        enableRaw(true)
    }

    override fun releaseHeldUpdates() {
        if (!opened || paused) return
        // Stepping out of raw-drawing mode for a moment lets the e-ink controller show the
        // toolbar and other views' pending updates; the page itself is already on our surface.
        runCatching { helper.setRawDrawingEnabled(false); enableRaw(true) }
    }

    override fun refreshRegionOf(v: android.view.View, fast: Boolean) {
        runCatching { EpdController.refreshScreen(v, if (fast) UpdateMode.DU else UpdateMode.GU) }
    }

    override fun fullScreenRefresh() {
        runCatching { EpdController.repaintEveryThing(UpdateMode.GC) }
    }

    override fun release() {
        runCatching {
            helper.setRawDrawingEnabled(false)
            helper.closeRawDrawing()
        }
        opened = false
    }

    companion object { private const val TAG = "OnyxInkInput" }
}
