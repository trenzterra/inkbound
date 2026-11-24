package com.onyxnotes.data

import android.graphics.RectF
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/**
 * All ink is stored in a fixed, device-independent page coordinate space so notes look identical
 * on any screen, in PDFs and after restore. 1404 x 1872 is the Air 4C's native panel resolution
 * (3:4), so on the device one page unit is roughly one physical pixel.
 */
object PageGeometry {
    /** Every page is this many units wide; one unit is roughly one Air 4C pixel. */
    const val WIDTH = 1404f
    /** Height of pages made before pages took the screen's shape (3:4). */
    const val HEIGHT = 1872f

    /** Height (page units) of a page with the same shape as a [viewW] x [viewH] writing area. */
    fun heightFor(viewW: Int, viewH: Int): Float =
        if (viewW <= 0 || viewH <= 0) HEIGHT else (WIDTH * viewH / viewW).coerceIn(WIDTH * 0.4f, WIDTH * 3f)
}

/**
 * How a page's lines, grid or dots look. Spacing and width are in page units (the page is 1404
 * units wide; on the Air 4C screen one unit ≈ [MM_PER_UNIT] mm).
 */
data class BackgroundStyle(
    /** Distance between lines, grid lines or dots. */
    val spacing: Float = DEFAULT_SPACING,
    /** Line thickness; dots are drawn a little larger (see [dotRadius]). */
    val lineWidth: Float = DEFAULT_LINE_WIDTH,
    /** Grey level of the lines, 0 (black) … 255 (white). */
    val shade: Int = SHADE_MEDIUM,
) {
    val dotRadius: Float get() = lineWidth * 1.75f
    /** Dots are small, so they're drawn a little darker than lines to stay visible. */
    val dotShade: Int get() = (shade - 0x28).coerceAtLeast(0)

    companion object {
        const val DEFAULT_SPACING = 62f
        const val DEFAULT_LINE_WIDTH = 1.5f
        const val SHADE_LIGHT = 0xD4
        const val SHADE_MEDIUM = 0xB8
        const val SHADE_DARK = 0x8C
        const val SHADE_BLACK = 0x50
        /** Air 4C portrait screen is ~157 mm wide and pages are 1404 units wide. */
        const val MM_PER_UNIT = 157f / 1404f
        val MIN_SPACING = 3f / MM_PER_UNIT
        val MAX_SPACING = 20f / MM_PER_UNIT
        const val MIN_LINE_WIDTH = 0.5f
        const val MAX_LINE_WIDTH = 6f
    }
}

enum class PageTemplate(val id: Int, val label: String) {
    BLANK(0, "Blank"),
    LINED(1, "Lined"),
    GRID(2, "Grid"),
    DOTS(3, "Dotted"),
    /** Planner day: a checkbox and a line per task (see [com.onyxnotes.data.Planner]). */
    TASKS(4, "Tasks (planner)");

    companion object {
        fun fromId(id: Int) = entries.firstOrNull { it.id == id } ?: BLANK
    }
}

enum class PenType(val id: Int, val label: String, val defaultWidth: Float) {
    BALLPOINT(0, "Ballpoint", 3.5f),
    FOUNTAIN(1, "Fountain", 5f),
    PENCIL(2, "Pencil", 3f),
    MARKER(3, "Highlighter", 28f),
    BRUSH(4, "Brush", 9f);

    companion object {
        fun fromId(id: Int) = entries.firstOrNull { it.id == id } ?: BALLPOINT
    }
}

data class Notebook(
    val id: Long,
    val uuid: String,
    val title: String,
    val template: PageTemplate,
    val createdAt: Long,
    val updatedAt: Long,
    val pageCount: Int = 0,
    /** Null for top-level notebooks; otherwise the notebook this one is a sub-notebook of. */
    val parentId: Long? = null,
    /** Position among its siblings (sub-notebooks are listed in this order). */
    val sortOrder: Int = 0,
    /** Number of direct sub-notebooks. */
    val childCount: Int = 0,
    /** The notebook's own date, which the user can change ("re-date"). Starts as the creation date. */
    val datedAt: Long = createdAt,
)

/** How notebook lists are ordered. */
enum class NotebookSort(val label: String) {
    MANUAL("Your order"),
    RECENT("Recently edited"),
    DATE_NEW("Date (newest first)"),
    DATE_OLD("Date (oldest first)"),
    NAME("Name (A–Z)");

    val sql: String get() = when (this) {
        MANUAL -> "n.sort_order, n.created_at, n.id"
        RECENT -> "n.updated_at DESC"
        DATE_NEW -> "n.dated_at DESC, n.id DESC"
        DATE_OLD -> "n.dated_at ASC, n.id ASC"
        NAME -> "n.title COLLATE NOCASE, n.id"
    }
}

data class Page(
    val id: Long,
    val uuid: String,
    val notebookId: Long,
    val position: Int,
    val template: PageTemplate,
    /** If set, this page shows page [docPage] of an imported PDF underneath the ink. */
    val docId: Long? = null,
    val docPage: Int = 0,
    /** Page size in page units (width is always [PageGeometry.WIDTH]). */
    val width: Float = PageGeometry.WIDTH,
    val height: Float = PageGeometry.HEIGHT,
    /** Spacing, thickness and shade of the template's lines / grid / dots. */
    val style: BackgroundStyle = BackgroundStyle(),
    /** Planner pages: the day this page is for ("2026-11-24"), else null. */
    val day: String? = null,
    /** Planner pages: unfinished tasks have been carried forward to a later day. */
    val carried: Boolean = false,
    /**
     * Planner pages made automatically (today's page, a day opened from the calendar…) are
     * drafts until something is written on them; an untouched draft is removed again.
     */
    val draft: Boolean = false,
    /** Planner pages: task rows already carried forward to a later day. */
    val carriedRows: Set<Int> = emptySet(),
)

/** A clickable area on an imported PDF page, in 0..1 coordinates of the page (top-left origin). */
data class PdfLink(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    /** 0-based page of the same PDF, for internal links. */
    val targetPage: Int?,
    /** Web / mail address, for external links. */
    val uri: String?,
)

/** One entry of an imported PDF's table of contents (bookmarks). */
data class OutlineEntry(val level: Int, val title: String, val targetPage: Int)

data class PdfDocumentInfo(val id: Long, val uuid: String, val title: String, val pageCount: Int)

/**
 * One pen stroke. [points] is packed as x0,y0,p0, x1,y1,p1, ... in page coordinates with
 * pressure normalised to 0..1.
 */
class Stroke(
    val id: Long,
    val pageId: Long,
    val pen: PenType,
    val color: Int,
    val width: Float,
    val points: FloatArray,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val pointCount: Int get() = points.size / 3

    val bounds: RectF by lazy {
        val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        var i = 0
        while (i < points.size) {
            val x = points[i]; val y = points[i + 1]
            if (x < r.left) r.left = x
            if (x > r.right) r.right = x
            if (y < r.top) r.top = y
            if (y > r.bottom) r.bottom = y
            i += 3
        }
        val pad = width * 1.5f
        r.inset(-pad, -pad)
        r
    }

    fun copyTo(newPageId: Long, newId: Long = IdGen.next()) =
        Stroke(newId, newPageId, pen, color, width, points, createdAt)
}

/** Packs stroke points into a compact little-endian blob (format byte + float triples). */
object PointCodec {
    private const val FORMAT_V1: Byte = 1

    fun encode(points: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(1 + points.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(FORMAT_V1)
        for (f in points) buf.putFloat(f)
        return buf.array()
    }

    fun decode(blob: ByteArray): FloatArray {
        if (blob.isEmpty()) return FloatArray(0)
        val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val format = buf.get()
        require(format == FORMAT_V1) { "Unknown stroke format $format" }
        val out = FloatArray((blob.size - 1) / 4)
        for (i in out.indices) out[i] = buf.getFloat()
        return out
    }
}

/**
 * Generates unique, monotonically increasing ids on the client so a stroke has its final id the
 * instant it is drawn (undo/redo never has to wait for a database round-trip).
 */
object IdGen {
    private val last = AtomicLong(0)
    fun next(): Long {
        while (true) {
            val prev = last.get()
            val candidate = maxOf(prev + 1, System.currentTimeMillis() * 1000)
            if (last.compareAndSet(prev, candidate)) return candidate
        }
    }
}

/**
 * Typed text on a page: [text] wrapped to [width], top-left corner at ([x], [y]), all in page
 * units. [size] is the font size in page units.
 */
data class TextBox(
    val id: Long,
    val pageId: Long,
    val x: Float,
    val y: Float,
    val width: Float,
    val text: String,
    val size: Float,
    val color: Int,
    val createdAt: Long = System.currentTimeMillis(),
) {
    companion object {
        /** Font sizes offered (page units; 1 unit ≈ 1 Air 4C pixel) and their names. */
        val SIZES = floatArrayOf(26f, 34f, 46f, 64f)
        val SIZE_NAMES = arrayOf("Small", "Normal", "Large", "Heading")
        const val DEFAULT_SIZE = 34f
    }
}
