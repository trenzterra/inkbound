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
        val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        var i = 0
        while (i < points.size) { r.union(points[i], points[i + 1]); i += 3 }
        return r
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
