package com.onyxnotes.ink

import android.graphics.RectF
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.Stroke
import kotlin.math.hypot

/** Geometry for the selection tool. All coordinates are page units. */
object Selection {

    /** Share of a stroke's points that must fall inside the lasso for it to be selected. */
    const val INSIDE_SHARE = 0.6f

    /** Gestures smaller than this (page units) count as a tap. */
    const val TAP_SIZE = 14f

    /** Strokes mostly inside the closed lasso [polygon] (x,y,pressure triples). */
    fun lasso(strokes: List<Stroke>, polygon: FloatArray): List<Stroke> {
        if (polygon.size < 9) return emptyList()
        val box = extent(polygon)
        return strokes.filter { s ->
            if (!RectF.intersects(box, s.bounds)) return@filter false
            var inside = 0
            val n = s.pointCount
            for (i in 0 until n) if (contains(polygon, s.points[i * 3], s.points[i * 3 + 1])) inside++
            inside >= n * INSIDE_SHARE
        }
    }

    /** Even-odd point-in-polygon test; the polygon is implicitly closed. */
    fun contains(polygon: FloatArray, x: Float, y: Float): Boolean {
        val n = polygon.size / 3
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = polygon[i * 3]; val yi = polygon[i * 3 + 1]
            val xj = polygon[j * 3]; val yj = polygon[j * 3 + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        return inside
    }

    fun extent(points: FloatArray): RectF {
        // (RectF.union(x, y) only moves one side per call, which breaks for a single point.)
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        var i = 0
        while (i + 1 < points.size) {
            val x = points[i]; val y = points[i + 1]
            if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y
            i += 3
        }
        return RectF(l, t, r, b)
    }

    fun isTap(points: FloatArray): Boolean {
        val e = extent(points)
        return e.width() < TAP_SIZE && e.height() < TAP_SIZE
    }

    /** Union of the strokes' bounds (null when empty). */
    fun bounds(strokes: Collection<Stroke>): RectF? {
        if (strokes.isEmpty()) return null
        val r = RectF(strokes.first().bounds)
        strokes.forEach { r.union(it.bounds) }
        return r
    }

    /** The topmost stroke passing within [radius] of (x, y). */
    fun hit(strokes: List<Stroke>, x: Float, y: Float, radius: Float = 16f): Stroke? =
        strokes.lastOrNull { s ->
            val r = radius + s.width / 2f
            if (x < s.bounds.left - r || x > s.bounds.right + r || y < s.bounds.top - r || y > s.bounds.bottom + r) return@lastOrNull false
            val p = s.points
            if (s.pointCount == 1) return@lastOrNull hypot(x - p[0], y - p[1]) <= r
            var j = 0
            while (j + 3 < p.size) {
                if (distToSegment(x, y, p[j], p[j + 1], p[j + 3], p[j + 4]) <= r) return@lastOrNull true
                j += 3
            }
            false
        }

    /**
     * Area eraser: what's left of [s] after erasing along [eraser] (x,y,pressure triples) with
     * [radius]. Returns null if nothing of the stroke was touched; otherwise the remaining pieces
     * (possibly none), each a new stroke with the same pen, colour, width and time (so writing
     * stays linked to its audio).
     */
    fun eraseArea(s: Stroke, eraser: FloatArray, radius: Float): List<Stroke>? {
        val r = radius + s.width / 2f
        val box = extent(eraser).apply { inset(-r, -r) }
        if (!RectF.intersects(box, s.bounds)) return null
        // Fill in long gaps between points, so the eraser can cut between two far-apart points.
        val pts = densify(s.points, (radius / 2f).coerceAtLeast(1f))
        val n = pts.size / 3
        val keep = BooleanArray(n) { i -> !touchedBy(eraser, pts[i * 3], pts[i * 3 + 1], r) }
        if (keep.all { it }) return null
        val pieces = ArrayList<Stroke>()
        var i = 0
        while (i < n) {
            if (!keep[i]) { i++; continue }
            var j = i
            while (j < n && keep[j]) j++
            if (j - i >= 2 || (s.pointCount == 1 && j - i == 1)) {
                pieces += Stroke(IdGen.next(), s.pageId, s.pen, s.color, s.width, pts.copyOfRange(i * 3, j * 3), s.createdAt)
            }
            i = j
        }
        return pieces
    }

    private fun touchedBy(eraser: FloatArray, x: Float, y: Float, r: Float): Boolean {
        val m = eraser.size / 3
        if (m == 1) return hypot(x - eraser[0], y - eraser[1]) <= r
        for (k in 0 until m - 1) {
            if (distToSegment(x, y, eraser[k * 3], eraser[k * 3 + 1], eraser[k * 3 + 3], eraser[k * 3 + 4]) <= r) return true
        }
        return false
    }

    /** Adds interpolated points so that no two neighbours are more than [step] apart. */
    fun densify(points: FloatArray, step: Float): FloatArray {
        val n = points.size / 3
        if (n < 2) return points
        val out = ArrayList<Float>(points.size)
        for (i in 0 until n) {
            if (i > 0) {
                val ax = points[i * 3 - 3]; val ay = points[i * 3 - 2]; val ap = points[i * 3 - 1]
                val bx = points[i * 3]; val by = points[i * 3 + 1]; val bp = points[i * 3 + 2]
                val parts = (hypot(bx - ax, by - ay) / step).toInt()
                for (k in 1 until parts) {
                    val t = k.toFloat() / parts
                    out += ax + (bx - ax) * t; out += ay + (by - ay) * t; out += ap + (bp - ap) * t
                }
            }
            out += points[i * 3]; out += points[i * 3 + 1]; out += points[i * 3 + 2]
        }
        return out.toFloatArray()
    }

    /** Distance from (x, y) to the nearest part of [s]'s line. */
    fun distance(s: Stroke, x: Float, y: Float): Float {
        val p = s.points
        if (s.pointCount == 1) return hypot(x - p[0], y - p[1])
        var best = Float.MAX_VALUE
        var j = 0
        while (j + 3 < p.size) { best = minOf(best, distToSegment(x, y, p[j], p[j + 1], p[j + 3], p[j + 4])); j += 3 }
        return (best - s.width / 2f).coerceAtLeast(0f)
    }

    /** The stroke nearest to (x, y) among [strokes], if one is within [maxDistance]. */
    fun nearest(strokes: List<Stroke>, x: Float, y: Float, maxDistance: Float): Stroke? {
        var best: Stroke? = null; var bestD = maxDistance
        for (s in strokes) {
            val b = s.bounds
            if (x < b.left - bestD || x > b.right + bestD || y < b.top - bestD || y > b.bottom + bestD) continue
            val d = distance(s, x, y)
            if (d <= bestD) { best = s; bestD = d }
        }
        return best
    }

    private fun distToSegment(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        if (len2 == 0f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    /** Same strokes (same ids, same stacking order) shifted by (dx, dy). */
    fun moved(strokes: List<Stroke>, dx: Float, dy: Float): List<Stroke> = strokes.map { s ->
        val pts = s.points.copyOf()
        var i = 0
        while (i < pts.size) { pts[i] += dx; pts[i + 1] += dy; i += 3 }
        Stroke(s.id, s.pageId, s.pen, s.color, s.width, pts, s.createdAt)
    }

    fun recoloured(strokes: List<Stroke>, color: Int): List<Stroke> =
        strokes.map { Stroke(it.id, it.pageId, it.pen, color, it.width, it.points, it.createdAt) }

    /** New strokes (new ids, on top of everything) for pasting onto [pageId], shifted by (dx, dy). */
    fun copies(strokes: List<Stroke>, pageId: Long, dx: Float = 0f, dy: Float = 0f): List<Stroke> {
        val now = System.currentTimeMillis()
        return moved(strokes, dx, dy).mapIndexed { i, s ->
            Stroke(IdGen.next(), pageId, s.pen, s.color, s.width, s.points, now + i)
        }
    }
}

/** In-app clipboard for handwriting; works across pages and notebooks while the app is open. */
object InkClipboard {
    var strokes: List<Stroke> = emptyList()
        private set
    var sourcePageId: Long = -1
        private set

    val isEmpty get() = strokes.isEmpty()

    fun copy(list: List<Stroke>) {
        strokes = list.toList()
        sourcePageId = list.firstOrNull()?.pageId ?: -1
    }
}
