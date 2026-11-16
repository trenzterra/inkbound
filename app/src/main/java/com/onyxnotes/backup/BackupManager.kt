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
 * Restoring merges by notebook UUID and never deletes anything that isn't in the backup.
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

    private fun mergeFrom(context: Context, backup: SQLiteDatabase): RestoreResult {
        val db = NotesDatabase.get(context).writableDatabase
        var added = 0; var updated = 0; var skipped = 0
        db.beginTransaction()
        try {
            backup.rawQuery("SELECT id, uuid, title, template, created_at, updated_at FROM notebooks", null).use { nc ->
                while (nc.moveToNext()) {
                    val bId = nc.getLong(0)
                    val uuid = nc.getString(1)
                    val bUpdated = nc.getLong(5)
                    val local = db.rawQuery("SELECT id, updated_at FROM notebooks WHERE uuid=?", arrayOf(uuid)).use {
                        if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
                    }
                    if (local != null) {
                        if (bUpdated <= local.second) { skipped++; continue }
                        db.delete("notebooks", "id=?", arrayOf(local.first.toString()))
                        updated++
                    } else {
                        added++
                    }
                    val newNb = db.insertOrThrow("notebooks", null, ContentValues().apply {
                        put("uuid", uuid)
                        put("title", nc.getString(2))
                        put("template", nc.getInt(3))
                        put("created_at", nc.getLong(4))
                        put("updated_at", bUpdated)
                    })
                    copyPages(backup, db, bId, newNb)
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
