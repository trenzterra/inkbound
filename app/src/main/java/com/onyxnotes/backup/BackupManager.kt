package com.onyxnotes.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotesDatabase
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Native backup format: a ZIP file with the extension `.onyxnotes` containing
 *
 *  * `onyxnotes.db`  – a complete, consistent SQLite copy of every notebook, page and stroke
 *  * `manifest.json` – format version, app version, timestamp and counts
 *
 * Restoring merges by notebook UUID, keeps the notebook / sub-notebook tree, and never deletes
 * anything that isn't in the backup.
 */
object BackupManager {
    const val FORMAT_VERSION = 1
    const val EXTENSION = "onyxnotes"
    const val MIME = "application/octet-stream"
    private const val DB_ENTRY = "onyxnotes.db"
    private const val MANIFEST_ENTRY = "manifest.json"

    fun suggestedFileName(prefix: String = "OnyxNotes-backup"): String {
        val ts = java.text.SimpleDateFormat("yyyy-MM-dd_HHmm", java.util.Locale.US).format(java.util.Date())
        return "$prefix-$ts.$EXTENSION"
    }

    /** Writes a full backup to [out]. Safe to call while the app is in use. */
    fun writeBackup(context: Context, out: OutputStream) {
        val snapshot = snapshotDatabase(context)
        try {
            val (nb, pg, st) = NotesDatabase.get(context).totals()
            val manifest = JSONObject().apply {
                put("format", "onyxnotes-backup")
                put("formatVersion", FORMAT_VERSION)
                put("schemaVersion", NotesDatabase.DB_VERSION)
                put("createdAt", System.currentTimeMillis())
                put("app", context.packageName)
                put("notebooks", nb); put("pages", pg); put("strokes", st)
            }
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
                zip.write(manifest.toString(2).toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(DB_ENTRY))
                snapshot.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        } finally {
            snapshot.delete()
        }
    }

    /**
     * Copies all rows into a fresh database file inside one read transaction, giving a
     * point-in-time-consistent snapshot without stopping the app (works on every API level).
     */
    private fun snapshotDatabase(context: Context): File {
        val file = File(context.cacheDir, "snapshot-${System.nanoTime()}.db")
        file.delete()
        val target = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            NotesDatabase.SCHEMA.forEach(target::execSQL)
            target.version = NotesDatabase.DB_VERSION
            val src = NotesDatabase.get(context).readableDatabase
            src.beginTransactionNonExclusive()
            target.beginTransaction()
            try {
                for (table in listOf("notebooks", "pages", "strokes")) copyTable(src, target, table)
                target.setTransactionSuccessful()
            } finally {
                target.endTransaction()
                src.endTransaction()
            }
        } finally {
            target.close()
        }
        File(file.path + "-journal").delete()
        return file
    }

    private fun copyTable(src: SQLiteDatabase, dst: SQLiteDatabase, table: String) {
        src.rawQuery("SELECT * FROM $table", null).use { c ->
            val cols = c.columnNames
            while (c.moveToNext()) {
                val v = ContentValues()
                for (i in cols.indices) {
                    when (c.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_INTEGER -> v.put(cols[i], c.getLong(i))
                        android.database.Cursor.FIELD_TYPE_FLOAT -> v.put(cols[i], c.getDouble(i))
                        android.database.Cursor.FIELD_TYPE_STRING -> v.put(cols[i], c.getString(i))
                        android.database.Cursor.FIELD_TYPE_BLOB -> v.put(cols[i], c.getBlob(i))
                        else -> v.putNull(cols[i])
                    }
                }
                dst.insertOrThrow(table, null, v)
            }
        }
    }

    data class RestoreResult(val added: Int, val updated: Int, val skipped: Int)

    /**
     * Merges a `.onyxnotes` backup into the local library:
     *  * notebooks that don't exist locally are added;
     *  * notebooks that exist are replaced only if the backup copy is newer;
     *  * local notebooks missing from the backup are left untouched.
     */
    fun restore(context: Context, input: InputStream): RestoreResult {
        val tmp = File(context.cacheDir, "restore-${System.nanoTime()}.db")
        var foundDb = false
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.name == DB_ENTRY) {
                    tmp.outputStream().use { zip.copyTo(it) }
                    foundDb = true
                }
            }
        }
        require(foundDb) { "Not an OnyxNotes backup file" }
        try {
            val backup = SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                return mergeFrom(context, backup)
            } finally {
                backup.close()
            }
        } finally {
            tmp.delete()
            File(tmp.path + "-journal").delete()
        }
    }

    private class BackupNotebook(
        val id: Long, val uuid: String, val title: String, val template: Int,
        val createdAt: Long, val updatedAt: Long, val parentId: Long?, val sortOrder: Int,
    )

    private fun mergeFrom(context: Context, backup: SQLiteDatabase): RestoreResult {
        // Backups made before sub-notebooks existed (format v1) have no parent/sort columns.
        val cols = backup.rawQuery("PRAGMA table_info(notebooks)", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }
        val hasTree = "parent_id" in cols
        val all = backup.rawQuery(
            "SELECT id, uuid, title, template, created_at, updated_at" +
                (if (hasTree) ", parent_id, sort_order" else "") + " FROM notebooks", null
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(BackupNotebook(
                    c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4), c.getLong(5),
                    if (hasTree && !c.isNull(6)) c.getLong(6) else null,
                    if (hasTree) c.getInt(7) else 0,
                ))
            }
        }
        // Parents before children, so every sub-notebook can be attached to its (local) parent.
        val ids = all.map { it.id }.toSet()
        val byParent = all.groupBy { it.parentId?.takeIf { p -> p in ids } }
        val ordered = ArrayList<BackupNotebook>()
        fun walk(parent: Long?) { byParent[parent].orEmpty().forEach { ordered += it; walk(it.id) } }
        walk(null)

        val db = NotesDatabase.get(context).writableDatabase
        val localIdFor = HashMap<Long, Long>() // backup notebook id → local notebook id
        var added = 0; var updated = 0; var skipped = 0
        db.beginTransaction()
        try {
            for (b in ordered) {
                val local = db.rawQuery("SELECT id, updated_at FROM notebooks WHERE uuid=?", arrayOf(b.uuid)).use {
                    if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
                }
                if (local != null) {
                    localIdFor[b.id] = local.first
                    if (b.updatedAt <= local.second) { skipped++; continue }
                    // Backup copy is newer: replace this notebook's own pages in place. Keeping the
                    // row (and its id) means local sub-notebooks under it are never touched.
                    db.update("notebooks", ContentValues().apply {
                        put("title", b.title)
                        put("template", b.template)
                        put("updated_at", b.updatedAt)
                    }, "id=?", arrayOf(local.first.toString()))
                    db.delete("pages", "notebook_id=?", arrayOf(local.first.toString()))
                    copyPages(backup, db, b.id, local.first)
                    updated++
                } else {
                    val parent = b.parentId?.let { localIdFor[it] }
                    val newNb = db.insertOrThrow("notebooks", null, ContentValues().apply {
                        put("uuid", b.uuid)
                        put("title", b.title)
                        put("template", b.template)
                        put("created_at", b.createdAt)
                        put("updated_at", b.updatedAt)
                        if (parent != null) put("parent_id", parent) else putNull("parent_id")
                        put("sort_order", b.sortOrder)
                    })
                    localIdFor[b.id] = newNb
                    copyPages(backup, db, b.id, newNb)
                    added++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return RestoreResult(added, updated, skipped)
    }

    private fun copyPages(backup: SQLiteDatabase, db: SQLiteDatabase, backupNotebookId: Long, newNotebookId: Long) {
        backup.rawQuery(
            "SELECT id, uuid, position, template, created_at, updated_at FROM pages WHERE notebook_id=?",
            arrayOf(backupNotebookId.toString())
        ).use { pc ->
            while (pc.moveToNext()) {
                val bPage = pc.getLong(0)
                // A page uuid can only clash if a stale copy exists elsewhere; drop that stale row.
                db.delete("pages", "uuid=?", arrayOf(pc.getString(1)))
                val newPage = db.insertOrThrow("pages", null, ContentValues().apply {
                    put("uuid", pc.getString(1))
                    put("notebook_id", newNotebookId)
                    put("position", pc.getInt(2))
                    put("template", pc.getInt(3))
                    put("created_at", pc.getLong(4))
                    put("updated_at", pc.getLong(5))
                })
                backup.rawQuery(
                    "SELECT pen, color, width, points, created_at FROM strokes WHERE page_id=?",
                    arrayOf(bPage.toString())
                ).use { sc ->
                    while (sc.moveToNext()) {
                        db.insertOrThrow("strokes", null, ContentValues().apply {
                            put("id", IdGen.next())
                            put("page_id", newPage)
                            put("pen", sc.getInt(0))
                            put("color", sc.getInt(1))
                            put("width", sc.getDouble(2))
                            put("points", sc.getBlob(3))
                            put("created_at", sc.getLong(4))
                        })
                    }
                }
            }
        }
    }
}
