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
class NotesDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "onyxnotes.db"
        const val DB_VERSION = 1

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
                updated_at INTEGER NOT NULL)""",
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
        // Future schema migrations go here. Never drop user data.
    }

    // ---------------------------------------------------------------- notebooks

    fun listNotebooks(): List<Notebook> {
        val out = ArrayList<Notebook>()
        readableDatabase.rawQuery(
            """SELECT n.id, n.uuid, n.title, n.template, n.created_at, n.updated_at,
                      (SELECT COUNT(*) FROM pages p WHERE p.notebook_id = n.id)
               FROM notebooks n ORDER BY n.updated_at DESC""", null
        ).use { c ->
            while (c.moveToNext()) {
                out += Notebook(
                    c.getLong(0), c.getString(1), c.getString(2), PageTemplate.fromId(c.getInt(3)),
                    c.getLong(4), c.getLong(5), c.getInt(6)
                )
            }
        }
        return out
    }

    fun getNotebook(id: Long): Notebook? = listNotebooks().firstOrNull { it.id == id }

    fun createNotebook(title: String, template: PageTemplate): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val id = db.insertOrThrow("notebooks", null, ContentValues().apply {
                put("uuid", UUID.randomUUID().toString())
                put("title", title)
                put("template", template.id)
                put("created_at", now)
                put("updated_at", now)
            })
            insertPageRow(db, id, 0, template)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun renameNotebook(id: Long, title: String) {
        writableDatabase.update("notebooks", ContentValues().apply {
            put("title", title)
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id.toString()))
    }

    fun setNotebookTemplate(id: Long, template: PageTemplate) {
        writableDatabase.update("notebooks", ContentValues().apply { put("template", template.id) },
            "id=?", arrayOf(id.toString()))
    }

    fun deleteNotebook(id: Long) {
        writableDatabase.delete("notebooks", "id=?", arrayOf(id.toString()))
    }

    fun touchNotebook(id: Long) {
        writableDatabase.execSQL(
            "UPDATE notebooks SET updated_at=? WHERE id=?",
            arrayOf<Any>(System.currentTimeMillis(), id)
        )
    }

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

    private fun touchNotebookIn(db: SQLiteDatabase, notebookId: Long) {
        db.execSQL("UPDATE notebooks SET updated_at=? WHERE id=?", arrayOf<Any>(System.currentTimeMillis(), notebookId))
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
