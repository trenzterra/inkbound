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
        // With the eraser tool active, keep capturing the pen but don't paint fast ink.
        helper.setRawDrawingRenderEnabled(!eraserTool)
    }

    override fun setEraserTool(enabled: Boolean) {
        eraserTool = enabled
        if (opened) helper.setRawDrawingRenderEnabled(!enabled)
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
        helper.setRawDrawingEnabled(on)
        if (on) applyPen()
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
