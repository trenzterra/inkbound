package com.onyxnotes.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/**
 * Plain SQLite storage. The database file itself is the app's native, open format: every backup
 * contains a consistent copy of it, readable with any SQLite tool.
 *
 * Every stroke is written the moment the pen lifts, so nothing is lost if the device sleeps,
 * the battery dies or the app is killed.
 */
class NotesDatabase internal constructor(context: Context, name: String = DB_NAME) :
    SQLiteOpenHelper(context.applicationContext, name, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "onyxnotes.db"
        const val DB_VERSION = 2

        @Volatile private var instance: NotesDatabase? = null
        fun get(context: Context): NotesDatabase =
            instance ?: synchronized(this) {
                instance ?: NotesDatabase(context).also { instance = it }
            }

        val SCHEMA = listOf(
            """CREATE TABLE notebooks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                template INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                parent_id INTEGER REFERENCES notebooks(id) ON DELETE CASCADE,
                sort_order INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX idx_notebooks_parent ON notebooks(parent_id, sort_order)",
            """CREATE TABLE pages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid TEXT NOT NULL UNIQUE,
                notebook_id INTEGER NOT NULL REFERENCES notebooks(id) ON DELETE CASCADE,
                position INTEGER NOT NULL,
                template INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL)""",
            "CREATE INDEX idx_pages_notebook ON pages(notebook_id, position)",
            """CREATE TABLE strokes (
                id INTEGER PRIMARY KEY,
                page_id INTEGER NOT NULL REFERENCES pages(id) ON DELETE CASCADE,
                pen INTEGER NOT NULL,
                color INTEGER NOT NULL,
                width REAL NOT NULL,
                points BLOB NOT NULL,
                created_at INTEGER NOT NULL)""",
            "CREATE INDEX idx_strokes_page ON strokes(page_id)",
        )
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        SCHEMA.forEach(db::execSQL)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Migrations only ever add; user data is never dropped.
        if (oldVersion < 2) {
            // v2: sub-notebooks. Existing notebooks become top-level (parent_id NULL).
            db.execSQL("ALTER TABLE notebooks ADD COLUMN parent_id INTEGER REFERENCES notebooks(id) ON DELETE CASCADE")
            db.execSQL("ALTER TABLE notebooks ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX idx_notebooks_parent ON notebooks(parent_id, sort_order)")
        }
    }

    // ---------------------------------------------------------------- notebooks

    private val notebookSelect = """
        SELECT n.id, n.uuid, n.title, n.template, n.created_at, n.updated_at,
               (SELECT COUNT(*) FROM pages p WHERE p.notebook_id = n.id),
               n.parent_id, n.sort_order,
               (SELECT COUNT(*) FROM notebooks c WHERE c.parent_id = n.id)
        FROM notebooks n"""

    private fun queryNotebooks(where: String, order: String, args: Array<String>?): List<Notebook> {
        val out = ArrayList<Notebook>()
        readableDatabase.rawQuery("$notebookSelect WHERE $where ORDER BY $order", args).use { c ->
            while (c.moveToNext()) {
                out += Notebook(
                    c.getLong(0), c.getString(1), c.getString(2), PageTemplate.fromId(c.getInt(3)),
                    c.getLong(4), c.getLong(5), c.getInt(6),
                    if (c.isNull(7)) null else c.getLong(7), c.getInt(8), c.getInt(9)
                )
            }
        }
        return out
    }

    /** Top-level notebooks (the library), most recently used first. */
    fun listNotebooks(): List<Notebook> = queryNotebooks("n.parent_id IS NULL", "n.updated_at DESC", null)

    /** Direct sub-notebooks of [parentId], in the user's chosen order. */
    fun listChildren(parentId: Long): List<Notebook> =
        queryNotebooks("n.parent_id = ?", "n.sort_order, n.created_at, n.id", arrayOf(parentId.toString()))

    fun getNotebook(id: Long): Notebook? = queryNotebooks("n.id = ?", "n.id", arrayOf(id.toString())).firstOrNull()

    /** Root … [id] inclusive, for breadcrumbs. */
    fun ancestry(id: Long): List<Notebook> {
        val out = ArrayList<Notebook>()
        var cur = getNotebook(id)
        while (cur != null && out.size < 64) {
            out.add(0, cur)
            cur = cur.parentId?.let { getNotebook(it) }
        }
        return out
    }

    /** [root] followed by all its sub-notebooks, depth-first in list order. */
    fun subtree(root: Notebook): List<Notebook> {
        val out = ArrayList<Notebook>()
        fun walk(nb: Notebook) { out += nb; listChildren(nb.id).forEach(::walk) }
        walk(root)
        return out
    }

    fun createNotebook(title: String, template: PageTemplate, parentId: Long? = null): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val order = if (parentId == null) 0 else db.rawQuery(
                "SELECT COALESCE(MAX(sort_order) + 1, 0) FROM notebooks WHERE parent_id=?", arrayOf(parentId.toString())
            ).use { it.moveToFirst(); it.getInt(0) }
            val id = db.insertOrThrow("notebooks", null, ContentValues().apply {
                put("uuid", UUID.randomUUID().toString())
                put("title", title)
                put("template", template.id)
                put("created_at", now)
                put("updated_at", now)
                if (parentId != null) put("parent_id", parentId) else putNull("parent_id")
                put("sort_order", order)
            })
            insertPageRow(db, id, 0, template)
            if (parentId != null) touchNotebookIn(db, parentId)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    /** Moves a sub-notebook up (-1) or down (+1) among its siblings. */
    fun moveNotebook(nb: Notebook, delta: Int) {
        val parent = nb.parentId ?: return
        val siblings = listChildren(parent).toMutableList()
        val i = siblings.indexOfFirst { it.id == nb.id }
        val j = i + delta
        if (i < 0 || j !in siblings.indices) return
        siblings.add(j, siblings.removeAt(i))
        val db = writableDatabase
        db.beginTransaction()
        try {
            siblings.forEachIndexed { pos, s ->
                db.execSQL("UPDATE notebooks SET sort_order=? WHERE id=?", arrayOf<Any>(pos, s.id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun renameNotebook(id: Long, title: String) {
        writableDatabase.update("notebooks", ContentValues().apply { put("title", title) }, "id=?", arrayOf(id.toString()))
        touchNotebook(id)
    }

    fun setNotebookTemplate(id: Long, template: PageTemplate) {
        writableDatabase.update("notebooks", ContentValues().apply { put("template", template.id) },
            "id=?", arrayOf(id.toString()))
    }

    /** Deletes the notebook, its pages and (via ON DELETE CASCADE) every sub-notebook below it. */
    fun deleteNotebook(id: Long) {
        writableDatabase.delete("notebooks", "id=?", arrayOf(id.toString()))
    }

    fun touchNotebook(id: Long) = touchNotebookIn(writableDatabase, id)

    // ---------------------------------------------------------------- pages

    fun listPages(notebookId: Long): List<Page> {
        val out = ArrayList<Page>()
        readableDatabase.rawQuery(
            "SELECT id, uuid, notebook_id, position, template FROM pages WHERE notebook_id=? ORDER BY position",
            arrayOf(notebookId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += Page(c.getLong(0), c.getString(1), c.getLong(2), c.getInt(3), PageTemplate.fromId(c.getInt(4)))
            }
        }
        return out
    }

    /** Inserts a new page at [position] (0-based), shifting later pages down. */
    fun insertPage(notebookId: Long, position: Int, template: PageTemplate): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                "UPDATE pages SET position = position + 1 WHERE notebook_id=? AND position>=?",
                arrayOf<Any>(notebookId, position)
            )
            val id = insertPageRow(db, notebookId, position, template)
            touchNotebookIn(db, notebookId)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun deletePage(page: Page) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("pages", "id=?", arrayOf(page.id.toString()))
            db.execSQL(
                "UPDATE pages SET position = position - 1 WHERE notebook_id=? AND position>?",
                arrayOf<Any>(page.notebookId, page.position)
            )
            touchNotebookIn(db, page.notebookId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setPageTemplate(pageId: Long, template: PageTemplate) {
        writableDatabase.update("pages", ContentValues().apply {
            put("template", template.id)
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(pageId.toString()))
    }

    private fun insertPageRow(db: SQLiteDatabase, notebookId: Long, position: Int, template: PageTemplate): Long {
        val now = System.currentTimeMillis()
        return db.insertOrThrow("pages", null, ContentValues().apply {
            put("uuid", UUID.randomUUID().toString())
            put("notebook_id", notebookId)
            put("position", position)
            put("template", template.id)
            put("created_at", now)
            put("updated_at", now)
        })
    }

    /** Marks a notebook and all of its parents as modified (so the library sorts by real activity). */
    private fun touchNotebookIn(db: SQLiteDatabase, notebookId: Long) {
        db.execSQL(
            """WITH RECURSIVE anc(id) AS (
                   SELECT ? UNION ALL
                   SELECT n.parent_id FROM notebooks n JOIN anc ON n.id = anc.id WHERE n.parent_id IS NOT NULL)
               UPDATE notebooks SET updated_at = ? WHERE id IN (SELECT id FROM anc)""",
            arrayOf<Any>(notebookId, System.currentTimeMillis())
        )
    }

    // ---------------------------------------------------------------- strokes

    fun loadStrokes(pageId: Long): MutableList<Stroke> {
        val out = ArrayList<Stroke>()
        readableDatabase.rawQuery(
            "SELECT id, pen, color, width, points, created_at FROM strokes WHERE page_id=? ORDER BY created_at, id",
            arrayOf(pageId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += Stroke(
                    c.getLong(0), pageId, PenType.fromId(c.getInt(1)), c.getInt(2), c.getFloat(3),
                    PointCodec.decode(c.getBlob(4)), c.getLong(5)
                )
            }
        }
        return out
    }

    fun insertStrokes(notebookId: Long, strokes: Collection<Stroke>) {
        if (strokes.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (s in strokes) {
                db.insertWithOnConflict("strokes", null, strokeValues(s), SQLiteDatabase.CONFLICT_REPLACE)
            }
            touchNotebookIn(db, notebookId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteStrokes(notebookId: Long, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.delete("strokes", "id=?", arrayOf(id.toString()))
            touchNotebookIn(db, notebookId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun strokeValues(s: Stroke) = ContentValues().apply {
        put("id", s.id)
        put("page_id", s.pageId)
        put("pen", s.pen.id)
        put("color", s.color)
        put("width", s.width)
        put("points", PointCodec.encode(s.points))
        put("created_at", s.createdAt)
    }

    fun totals(): Triple<Int, Int, Int> {
        fun count(table: String) = readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null)
            .use { it.moveToFirst(); it.getInt(0) }
        return Triple(count("notebooks"), count("pages"), count("strokes"))
    }
}
