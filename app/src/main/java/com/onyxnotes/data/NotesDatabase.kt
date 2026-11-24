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
        const val DB_VERSION = 12

        @Volatile private var instance: NotesDatabase? = null
        fun get(context: Context): NotesDatabase =
            instance ?: synchronized(this) {
                instance ?: NotesDatabase(context).also { instance = it }
            }

        /** Imported PDFs. The PDF file itself lives in files/documents/<uuid>.pdf. */
        private val DOCUMENT_SCHEMA = listOf(
            """CREATE TABLE documents (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                page_count INTEGER NOT NULL,
                created_at INTEGER NOT NULL)""",
            """CREATE TABLE doc_pages (
                doc_id INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
                page_index INTEGER NOT NULL,
                width REAL NOT NULL,
                height REAL NOT NULL,
                PRIMARY KEY (doc_id, page_index))""",
            """CREATE TABLE doc_links (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                doc_id INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
                page_index INTEGER NOT NULL,
                x0 REAL NOT NULL, y0 REAL NOT NULL, x1 REAL NOT NULL, y1 REAL NOT NULL,
                target_page INTEGER,
                uri TEXT)""",
            "CREATE INDEX idx_doc_links_page ON doc_links(doc_id, page_index)",
            """CREATE TABLE doc_outline (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                doc_id INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
                ord INTEGER NOT NULL,
                level INTEGER NOT NULL,
                title TEXT NOT NULL,
                target_page INTEGER NOT NULL)""",
        )

        val SCHEMA = listOf(
            """CREATE TABLE notebooks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                template INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                parent_id INTEGER REFERENCES notebooks(id) ON DELETE CASCADE,
                sort_order INTEGER NOT NULL DEFAULT 0,
                dated_at INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX idx_notebooks_parent ON notebooks(parent_id, sort_order)",
        ) + DOCUMENT_SCHEMA + listOf(
            """CREATE TABLE pages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid TEXT NOT NULL UNIQUE,
                notebook_id INTEGER NOT NULL REFERENCES notebooks(id) ON DELETE CASCADE,
                position INTEGER NOT NULL,
                template INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                doc_id INTEGER REFERENCES documents(id) ON DELETE SET NULL,
                doc_page INTEGER NOT NULL DEFAULT 0,
                width REAL NOT NULL DEFAULT 1404,
                height REAL NOT NULL DEFAULT 1872,
                bg_spacing REAL NOT NULL DEFAULT 62,
                bg_line_width REAL NOT NULL DEFAULT 1.5,
                bg_shade INTEGER NOT NULL DEFAULT 184,
                day TEXT,
                carried INTEGER NOT NULL DEFAULT 0,
                draft INTEGER NOT NULL DEFAULT 0,
                carry_from TEXT,
                carried_rows TEXT)""",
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

        /** Tables in dependency order (parents first) — used by backups. */
        val TABLES = listOf("documents", "doc_pages", "doc_links", "doc_outline", "notebooks", "pages", "strokes", "texts", "recordings")

        /** Audio recordings (files in files/audio/<uuid>.aac). */
        private val RECORDING_SCHEMA = listOf(
            """CREATE TABLE recordings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid TEXT NOT NULL UNIQUE,
                notebook_id INTEGER NOT NULL REFERENCES notebooks(id) ON DELETE CASCADE,
                page_uuid TEXT,
                title TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                segments TEXT NOT NULL DEFAULT '[]',
                finished INTEGER NOT NULL DEFAULT 0,
                ext TEXT NOT NULL DEFAULT 'aac',
                transcript TEXT,
                transcript_upto INTEGER NOT NULL DEFAULT 0,
                transcript_done INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX idx_recordings_notebook ON recordings(notebook_id, started_at)",
        )

        /** Typed text boxes on pages. Positions and sizes in page units. */
        private val TEXT_SCHEMA = listOf(
            """CREATE TABLE texts (
                id INTEGER PRIMARY KEY,
                page_id INTEGER NOT NULL REFERENCES pages(id) ON DELETE CASCADE,
                x REAL NOT NULL,
                y REAL NOT NULL,
                width REAL NOT NULL,
                text TEXT NOT NULL,
                size REAL NOT NULL,
                color INTEGER NOT NULL,
                created_at INTEGER NOT NULL)""",
            "CREATE INDEX idx_texts_page ON texts(page_id)",
        )

        /** Every table, for creating a fresh database (backups use this too). */
        val FULL_SCHEMA get() = SCHEMA + RECORDING_SCHEMA + TEXT_SCHEMA
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        FULL_SCHEMA.forEach(db::execSQL)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Migrations only ever add; user data is never dropped.
        if (oldVersion < 2) {
            // v2: sub-notebooks. Existing notebooks become top-level (parent_id NULL).
            db.execSQL("ALTER TABLE notebooks ADD COLUMN parent_id INTEGER REFERENCES notebooks(id) ON DELETE CASCADE")
            db.execSQL("ALTER TABLE notebooks ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX idx_notebooks_parent ON notebooks(parent_id, sort_order)")
        }
        if (oldVersion < 3) {
            // v3: user-settable notebook dates + imported PDFs.
            db.execSQL("ALTER TABLE notebooks ADD COLUMN dated_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE notebooks SET dated_at = created_at")
            DOCUMENT_SCHEMA.forEach(db::execSQL)
            db.execSQL("ALTER TABLE pages ADD COLUMN doc_id INTEGER REFERENCES documents(id) ON DELETE SET NULL")
            db.execSQL("ALTER TABLE pages ADD COLUMN doc_page INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 4) {
            // v4: pages have their own size. Existing pages keep the original 3:4 shape.
            db.execSQL("ALTER TABLE pages ADD COLUMN width REAL NOT NULL DEFAULT 1404")
            db.execSQL("ALTER TABLE pages ADD COLUMN height REAL NOT NULL DEFAULT 1872")
        }
        if (oldVersion < 5) {
            // v5: per-page background style. Defaults are exactly the previous look.
            db.execSQL("ALTER TABLE pages ADD COLUMN bg_spacing REAL NOT NULL DEFAULT 62")
            db.execSQL("ALTER TABLE pages ADD COLUMN bg_line_width REAL NOT NULL DEFAULT 1.5")
            db.execSQL("ALTER TABLE pages ADD COLUMN bg_shade INTEGER NOT NULL DEFAULT 184")
        }
        if (oldVersion < 6) {
            // v6: audio recordings (created with today's columns).
            RECORDING_SCHEMA.forEach(db::execSQL)
        } else {
            // v7: clips can be imported audio files of other types.
            if (oldVersion < 7) db.execSQL("ALTER TABLE recordings ADD COLUMN ext TEXT NOT NULL DEFAULT 'aac'")
            // v8: transcripts.
            if (oldVersion < 8) {
                db.execSQL("ALTER TABLE recordings ADD COLUMN transcript TEXT")
                db.execSQL("ALTER TABLE recordings ADD COLUMN transcript_upto INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE recordings ADD COLUMN transcript_done INTEGER NOT NULL DEFAULT 0")
            }
        }
        // v9: text boxes.
        if (oldVersion < 9) TEXT_SCHEMA.forEach(db::execSQL)
        // v10: planner days.
        if (oldVersion < 10) {
            db.execSQL("ALTER TABLE pages ADD COLUMN day TEXT")
            db.execSQL("ALTER TABLE pages ADD COLUMN carried INTEGER NOT NULL DEFAULT 0")
        }
        // v11: planner draft pages.
        if (oldVersion < 11) {
            db.execSQL("ALTER TABLE pages ADD COLUMN draft INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE pages ADD COLUMN carry_from TEXT")
        }
        // v12: planner carry-over per task row.
        if (oldVersion < 12) db.execSQL("ALTER TABLE pages ADD COLUMN carried_rows TEXT")
    }

    // ---------------------------------------------------------------- notebooks

    private val notebookSelect = """
        SELECT n.id, n.uuid, n.title, n.template, n.created_at, n.updated_at,
               (SELECT COUNT(*) FROM pages p WHERE p.notebook_id = n.id),
               n.parent_id, n.sort_order,
               (SELECT COUNT(*) FROM notebooks c WHERE c.parent_id = n.id),
               n.dated_at
        FROM notebooks n"""

    private fun queryNotebooks(where: String, order: String, args: Array<String>?): List<Notebook> {
        val out = ArrayList<Notebook>()
        readableDatabase.rawQuery("$notebookSelect WHERE $where ORDER BY $order", args).use { c ->
            while (c.moveToNext()) {
                out += Notebook(
                    c.getLong(0), c.getString(1), c.getString(2), PageTemplate.fromId(c.getInt(3)),
                    c.getLong(4), c.getLong(5), c.getInt(6),
                    if (c.isNull(7)) null else c.getLong(7), c.getInt(8), c.getInt(9), c.getLong(10)
                )
            }
        }
        return out
    }

    /** Top-level notebooks (the library). */
    fun listNotebooks(sort: NotebookSort = NotebookSort.RECENT): List<Notebook> =
        queryNotebooks("n.parent_id IS NULL", sort.sql, null)

    /** Direct sub-notebooks of [parentId]; by default in the user's own order. */
    fun listChildren(parentId: Long, sort: NotebookSort = NotebookSort.MANUAL): List<Notebook> =
        queryNotebooks("n.parent_id = ?", sort.sql, arrayOf(parentId.toString()))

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

    fun createNotebook(
        title: String, template: PageTemplate, parentId: Long? = null, pageHeight: Float = PageGeometry.HEIGHT,
        style: BackgroundStyle = BackgroundStyle(),
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = insertNotebookRow(db, title, template, parentId)
            insertPageRow(db, id, 0, template, height = pageHeight, style = style)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    /**
     * A notebook whose pages are the pages of an imported PDF, one notebook page per PDF page,
     * each shaped like its PDF page ([sizes] in points).
     */
    fun createNotebookFromDocument(title: String, parentId: Long?, docId: Long, sizes: List<Pair<Float, Float>>): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = insertNotebookRow(db, title, PageTemplate.BLANK, parentId)
            sizes.forEachIndexed { i, (w, h) ->
                insertPageRow(db, id, i, PageTemplate.BLANK, docId, i, height = PageGeometry.WIDTH * h / w)
            }
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    private fun insertNotebookRow(db: SQLiteDatabase, title: String, template: PageTemplate, parentId: Long?): Long {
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
            put("dated_at", now)
        })
        if (parentId != null) touchNotebookIn(db, parentId)
        return id
    }

    /** Re-dates a notebook (shown in lists and used by the date sort orders). */
    fun setNotebookDate(id: Long, datedAt: Long) {
        writableDatabase.update("notebooks", ContentValues().apply { put("dated_at", datedAt) }, "id=?", arrayOf(id.toString()))
        touchNotebook(id)
    }

    /**
     * Moves notebook [id] (with everything inside it) into [newParent], or to the top level of the
     * library when [newParent] is null. It goes to the end of its new list. Returns false (and
     * changes nothing) if that would put a notebook inside itself.
     */
    fun moveNotebookTo(id: Long, newParent: Long?): Boolean {
        val nb = getNotebook(id) ?: return false
        if (newParent != null && ancestry(newParent).any { it.id == id }) return false
        if (nb.parentId == newParent) return true
        val db = writableDatabase
        db.beginTransaction()
        try {
            val order = if (newParent == null) 0 else db.rawQuery(
                "SELECT COALESCE(MAX(sort_order) + 1, 0) FROM notebooks WHERE parent_id=?", arrayOf(newParent.toString())
            ).use { it.moveToFirst(); it.getInt(0) }
            db.update("notebooks", ContentValues().apply {
                if (newParent != null) put("parent_id", newParent) else putNull("parent_id")
                put("sort_order", order)
            }, "id=?", arrayOf(id.toString()))
            nb.parentId?.let { touchNotebookIn(db, it) }
            touchNotebookIn(db, id) // also marks the new parents
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    /** Every notebook as (notebook, depth), in library order — for "Move to…" pickers. */
    fun tree(): List<Pair<Notebook, Int>> {
        val out = ArrayList<Pair<Notebook, Int>>()
        fun walk(nb: Notebook, depth: Int) { out += nb to depth; listChildren(nb.id).forEach { walk(it, depth + 1) } }
        listNotebooks(NotebookSort.NAME).forEach { walk(it, 0) }
        return out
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

    // ---------------------------------------------------------------- audio recordings

    private val recordingSelect = "SELECT id, uuid, notebook_id, page_uuid, title, started_at, duration_ms, segments, finished, ext, transcript, transcript_upto, transcript_done FROM recordings"

    private fun readRecordings(where: String, args: Array<String>?): List<com.onyxnotes.audio.Recording> =
        readableDatabase.rawQuery("$recordingSelect WHERE $where ORDER BY started_at", args).use { c ->
            buildList {
                while (c.moveToNext()) add(com.onyxnotes.audio.Recording(
                    c.getLong(0), c.getString(1), c.getLong(2), if (c.isNull(3)) null else c.getString(3), c.getString(4),
                    c.getLong(5), c.getLong(6), com.onyxnotes.audio.AudioTimeline.decode(c.getString(7)), c.getInt(8) != 0,
                    c.getString(9),
                    com.onyxnotes.transcribe.Transcript.decode(if (c.isNull(10)) null else c.getString(10)).takeUnless { c.isNull(10) },
                    c.getLong(11), c.getInt(12) != 0,
                ))
            }
        }

    fun insertRecording(uuid: String, notebookId: Long, pageUuid: String?, title: String, startedAt: Long,
                        segments: List<com.onyxnotes.audio.AudioSegment>, ext: String = "aac"): Long {
        val id = writableDatabase.insertOrThrow("recordings", null, ContentValues().apply {
            put("uuid", uuid); put("notebook_id", notebookId); put("page_uuid", pageUuid); put("title", title); put("ext", ext)
            put("started_at", startedAt); put("segments", com.onyxnotes.audio.AudioTimeline.encode(segments)); put("finished", 0)
        })
        touchNotebook(notebookId)
        return id
    }

    /** Saves progress of a recording (pause / resume), or its final state when [finished]. */
    fun updateRecording(id: Long, durationMs: Long, segments: List<com.onyxnotes.audio.AudioSegment>, finished: Boolean) {
        writableDatabase.update("recordings", ContentValues().apply {
            put("duration_ms", durationMs); put("segments", com.onyxnotes.audio.AudioTimeline.encode(segments)); put("finished", if (finished) 1 else 0)
        }, "id=?", arrayOf(id.toString()))
        if (finished) getRecording(id)?.let { touchNotebook(it.notebookId) }
    }

    fun finishRecording(id: Long, durationMs: Long, segments: List<com.onyxnotes.audio.AudioSegment>) = updateRecording(id, durationMs, segments, true)

    fun getRecording(id: Long) = readRecordings("id=?", arrayOf(id.toString())).firstOrNull()
    fun listRecordings(notebookId: Long) = readRecordings("notebook_id=?", arrayOf(notebookId.toString()))
    fun unfinishedRecordings() = readRecordings("finished=0", null)
    /** Every clip, newest first, for the library-wide list. */
    fun allRecordingsNewestFirst() = allRecordings().sortedByDescending { it.startedAt }
    fun allRecordings() = readRecordings("1=1", null)
    fun allRecordingUuids(): Set<String> = allRecordings().map { it.uuid }.toSet()

    /**
     * Saves transcription progress: the lines so far, how far into the audio it has got, and
     * whether it's finished. [done] also marks the notebook as changed (so it's backed up).
     */
    fun saveTranscript(id: Long, lines: List<com.onyxnotes.transcribe.TranscriptLine>, uptoMs: Long, done: Boolean) {
        writableDatabase.update("recordings", ContentValues().apply {
            put("transcript", com.onyxnotes.transcribe.Transcript.encode(lines)); put("transcript_upto", uptoMs); put("transcript_done", if (done) 1 else 0)
        }, "id=?", arrayOf(id.toString()))
        if (done) getRecording(id)?.let { touchNotebook(it.notebookId) }
    }

    fun deleteTranscript(id: Long) {
        writableDatabase.update("recordings", ContentValues().apply {
            putNull("transcript"); put("transcript_upto", 0); put("transcript_done", 0)
        }, "id=?", arrayOf(id.toString()))
        getRecording(id)?.let { touchNotebook(it.notebookId) }
    }

    /** Clips whose transcript (or title) contains [query], newest first. */
    fun searchTranscripts(query: String): List<com.onyxnotes.audio.Recording> {
        val like = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        return readRecordings("(transcript LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\')", arrayOf(like, like)).sortedByDescending { it.startedAt }
    }

    fun renameRecording(id: Long, title: String) {
        writableDatabase.update("recordings", ContentValues().apply { put("title", title) }, "id=?", arrayOf(id.toString()))
        getRecording(id)?.let { touchNotebook(it.notebookId) }
    }

    fun deleteRecording(id: Long) {
        val nb = getRecording(id)?.notebookId
        writableDatabase.delete("recordings", "id=?", arrayOf(id.toString()))
        nb?.let { touchNotebook(it) }
    }

    /** Deletes the notebook, its pages and (via ON DELETE CASCADE) every sub-notebook below it. */
    fun deleteNotebook(id: Long) {
        writableDatabase.delete("notebooks", "id=?", arrayOf(id.toString()))
    }

    // ---------------------------------------------------------------- imported PDFs

    fun insertDocument(
        uuid: String, title: String, sizes: List<Pair<Float, Float>>,
        links: Map<Int, List<PdfLink>>, outline: List<OutlineEntry>,
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = db.insertOrThrow("documents", null, ContentValues().apply {
                put("uuid", uuid); put("title", title); put("page_count", sizes.size)
                put("created_at", System.currentTimeMillis())
            })
            sizes.forEachIndexed { i, (w, h) ->
                db.insertOrThrow("doc_pages", null, ContentValues().apply {
                    put("doc_id", id); put("page_index", i); put("width", w); put("height", h)
                })
            }
            for ((page, list) in links) for (l in list) {
                db.insertOrThrow("doc_links", null, ContentValues().apply {
                    put("doc_id", id); put("page_index", page)
                    put("x0", l.left); put("y0", l.top); put("x1", l.right); put("y1", l.bottom)
                    if (l.targetPage != null) put("target_page", l.targetPage) else putNull("target_page")
                    if (l.uri != null) put("uri", l.uri) else putNull("uri")
                })
            }
            outline.forEachIndexed { i, e ->
                db.insertOrThrow("doc_outline", null, ContentValues().apply {
                    put("doc_id", id); put("ord", i); put("level", e.level); put("title", e.title)
                    put("target_page", e.targetPage)
                })
            }
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun getDocument(id: Long): PdfDocumentInfo? = readableDatabase.rawQuery(
        "SELECT id, uuid, title, page_count FROM documents WHERE id=?", arrayOf(id.toString())
    ).use { if (it.moveToFirst()) PdfDocumentInfo(it.getLong(0), it.getString(1), it.getString(2), it.getInt(3)) else null }

    fun listDocuments(): List<PdfDocumentInfo> = readableDatabase.rawQuery(
        "SELECT id, uuid, title, page_count FROM documents", null
    ).use { c -> buildList { while (c.moveToNext()) add(PdfDocumentInfo(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3))) } }

    /** Size of a PDF page in points, as displayed (rotation applied). */
    fun docPageSize(docId: Long, pageIndex: Int): Pair<Float, Float>? = readableDatabase.rawQuery(
        "SELECT width, height FROM doc_pages WHERE doc_id=? AND page_index=?", arrayOf(docId.toString(), pageIndex.toString())
    ).use { if (it.moveToFirst()) it.getFloat(0) to it.getFloat(1) else null }

    fun docLinks(docId: Long, pageIndex: Int): List<PdfLink> = readableDatabase.rawQuery(
        "SELECT x0, y0, x1, y1, target_page, uri FROM doc_links WHERE doc_id=? AND page_index=?",
        arrayOf(docId.toString(), pageIndex.toString())
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(PdfLink(
                c.getFloat(0), c.getFloat(1), c.getFloat(2), c.getFloat(3),
                if (c.isNull(4)) null else c.getInt(4), if (c.isNull(5)) null else c.getString(5)
            ))
        }
    }

    fun docOutline(docId: Long): List<OutlineEntry> = readableDatabase.rawQuery(
        "SELECT level, title, target_page FROM doc_outline WHERE doc_id=? ORDER BY ord", arrayOf(docId.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(OutlineEntry(c.getInt(0), c.getString(1), c.getInt(2))) } }

    /** Removes PDFs no page uses any more; returns their uuids so the files can be deleted. */
    fun deleteOrphanDocuments(): List<String> {
        val db = writableDatabase
        val orphans = db.rawQuery(
            "SELECT id, uuid FROM documents d WHERE NOT EXISTS (SELECT 1 FROM pages p WHERE p.doc_id = d.id)", null
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }
        for ((id, _) in orphans) db.delete("documents", "id=?", arrayOf(id.toString()))
        return orphans.map { it.second }
    }

    fun touchNotebook(id: Long) = touchNotebookIn(writableDatabase, id)

    // ---------------------------------------------------------------- pages

    fun listPages(notebookId: Long): List<Page> {
        val out = ArrayList<Page>()
        readableDatabase.rawQuery(
            "SELECT id, uuid, notebook_id, position, template, doc_id, doc_page, width, height, bg_spacing, bg_line_width, bg_shade, day, carried, draft, carried_rows FROM pages WHERE notebook_id=? ORDER BY position",
            arrayOf(notebookId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += Page(
                    c.getLong(0), c.getString(1), c.getLong(2), c.getInt(3), PageTemplate.fromId(c.getInt(4)),
                    if (c.isNull(5)) null else c.getLong(5), c.getInt(6), c.getFloat(7), c.getFloat(8),
                    BackgroundStyle(c.getFloat(9), c.getFloat(10), c.getInt(11)),
                    if (c.isNull(12)) null else c.getString(12), c.getInt(13) != 0, c.getInt(14) != 0,
                    if (c.isNull(15)) emptySet() else c.getString(15).split(',').mapNotNull { it.trim().toIntOrNull() }.toSet(),
                )
            }
        }
        return out
    }

    /** Inserts a new page at [position] (0-based), shifting later pages down. */
    fun insertPage(
        notebookId: Long, position: Int, template: PageTemplate, height: Float = PageGeometry.HEIGHT,
        style: BackgroundStyle = BackgroundStyle(),
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                "UPDATE pages SET position = position + 1 WHERE notebook_id=? AND position>=?",
                arrayOf<Any>(notebookId, position)
            )
            val id = insertPageRow(db, notebookId, position, template, height = height, style = style)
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

    /** Changes a page's height (page units); the caller makes sure no ink would be cut off. */
    fun setPageHeight(pageId: Long, height: Float) {
        writableDatabase.update("pages", ContentValues().apply {
            put("height", height)
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(pageId.toString()))
    }

    /** Sets a page's background (template + style). */
    fun setPageBackground(pageId: Long, template: PageTemplate, style: BackgroundStyle) {
        writableDatabase.update("pages", backgroundValues(template, style), "id=?", arrayOf(pageId.toString()))
    }

    /** Sets the background of every handwritten page of a notebook (PDF pages keep their PDF). */
    fun setNotebookBackground(notebookId: Long, template: PageTemplate, style: BackgroundStyle) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update("pages", backgroundValues(template, style), "notebook_id=? AND doc_id IS NULL", arrayOf(notebookId.toString()))
            db.update("notebooks", ContentValues().apply { put("template", template.id) }, "id=?", arrayOf(notebookId.toString()))
            touchNotebookIn(db, notebookId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun backgroundValues(template: PageTemplate, style: BackgroundStyle) = ContentValues().apply {
        put("template", template.id)
        put("bg_spacing", style.spacing)
        put("bg_line_width", style.lineWidth)
        put("bg_shade", style.shade)
        put("updated_at", System.currentTimeMillis())
    }

    fun setPageTemplate(pageId: Long, template: PageTemplate) {
        writableDatabase.update("pages", ContentValues().apply {
            put("template", template.id)
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(pageId.toString()))
    }

    /**
     * Planner: marks a page as an automatic draft. [pending] records the task rows it carried
     * over (JSON: source page id → rows); they count as carried once the draft is written on.
     */
    fun setPageDraft(pageId: Long, draft: Boolean, pending: String?) {
        writableDatabase.update("pages", ContentValues().apply {
            put("draft", if (draft) 1 else 0); if (pending != null) put("carry_from", pending) else putNull("carry_from")
        }, "id=?", arrayOf(pageId.toString()))
    }

    /**
     * Planner: turns draft [pageId] into a real page. Returns the rows it carried over (JSON, see
     * [setPageDraft]), or null if it wasn't a draft. Use [Planner.confirm], which also marks them.
     */
    fun takeDraft(pageId: Long): String? {
        val pending = readableDatabase.rawQuery("SELECT carry_from FROM pages WHERE id=? AND draft=1", arrayOf(pageId.toString())).use {
            if (!it.moveToFirst()) return null
            if (it.isNull(0)) "" else it.getString(0)
        }
        writableDatabase.execSQL("UPDATE pages SET draft=0, carry_from=NULL WHERE id=?", arrayOf<Any>(pageId))
        return pending
    }

    /** Planner: adds [rows] to the task rows of [pageId] that have been carried forward. */
    fun addCarriedRows(pageId: Long, rows: Collection<Int>) {
        val now = readableDatabase.rawQuery("SELECT carried_rows FROM pages WHERE id=?", arrayOf(pageId.toString())).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getString(0).split(',').mapNotNull { r -> r.trim().toIntOrNull() }.toSet() else emptySet()
        }
        writableDatabase.update("pages", ContentValues().apply { put("carried_rows", (now + rows).sorted().joinToString(",")) },
            "id=?", arrayOf(pageId.toString()))
    }

    /** Planner: removes draft pages of [notebookId] that were never written on, except [keep]. */
    fun discardDrafts(notebookId: Long, keep: Long? = null): Int {
        val drafts = listPages(notebookId).filter { it.draft && it.id != keep }
        // Highest position first, so the positions of the others stay valid.
        for (p in drafts.sortedByDescending { it.position }) deletePage(p)
        return drafts.size
    }

    /** Planner: sets the day a page is for, and whether its unfinished tasks were carried forward. */
    fun setPageDay(pageId: Long, day: String?, carried: Boolean) {
        writableDatabase.update("pages", ContentValues().apply {
            if (day != null) put("day", day) else putNull("day"); put("carried", if (carried) 1 else 0)
        }, "id=?", arrayOf(pageId.toString()))
    }

    private fun insertPageRow(
        db: SQLiteDatabase, notebookId: Long, position: Int, template: PageTemplate,
        docId: Long? = null, docPage: Int = 0, height: Float = PageGeometry.HEIGHT,
        style: BackgroundStyle = BackgroundStyle(),
    ): Long {
        val now = System.currentTimeMillis()
        return db.insertOrThrow("pages", null, ContentValues().apply {
            put("uuid", UUID.randomUUID().toString())
            put("notebook_id", notebookId)
            put("position", position)
            put("template", template.id)
            put("created_at", now)
            put("updated_at", now)
            if (docId != null) put("doc_id", docId) else putNull("doc_id")
            put("doc_page", docPage)
            put("width", PageGeometry.WIDTH)
            put("height", height)
            put("bg_spacing", style.spacing)
            put("bg_line_width", style.lineWidth)
            put("bg_shade", style.shade)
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

    // ---------------------------------------------------------------- text boxes

    fun loadTexts(pageId: Long): MutableList<TextBox> {
        val out = ArrayList<TextBox>()
        readableDatabase.rawQuery(
            "SELECT id, x, y, width, text, size, color, created_at FROM texts WHERE page_id=? ORDER BY created_at, id",
            arrayOf(pageId.toString())
        ).use { c ->
            while (c.moveToNext()) out += TextBox(c.getLong(0), pageId, c.getFloat(1), c.getFloat(2), c.getFloat(3),
                c.getString(4), c.getFloat(5), c.getInt(6), c.getLong(7))
        }
        return out
    }

    /** Adds or replaces (same id) text boxes. */
    fun saveTexts(notebookId: Long, texts: Collection<TextBox>) {
        if (texts.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (t in texts) db.insertWithOnConflict("texts", null, ContentValues().apply {
                put("id", t.id); put("page_id", t.pageId); put("x", t.x); put("y", t.y); put("width", t.width)
                put("text", t.text); put("size", t.size); put("color", t.color); put("created_at", t.createdAt)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            touchNotebookIn(db, notebookId)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun deleteTexts(notebookId: Long, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.delete("texts", "id=?", arrayOf(id.toString()))
            touchNotebookIn(db, notebookId)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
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
