package com.inkbound.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.inkbound.audio.AudioFiles
import com.inkbound.data.IdGen
import com.inkbound.data.NotesDatabase
import com.inkbound.export.PdfExporter
import com.inkbound.pdf.PdfStore
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Native backup format: a ZIP file with the extension `.inkbound` containing
 *
 *  * `inkbound.db`  – a complete, consistent SQLite copy of every notebook, page and stroke
 *  * `manifest.json` – format version, app version, timestamp and counts
 *  * `documents/<uuid>.pdf` – the original files of imported PDFs
 *
 * Restoring merges by notebook UUID, keeps the notebook / sub-notebook tree, and never deletes
 * anything that isn't in the backup.
 */
object BackupManager {
    const val FORMAT_VERSION = 2
    /** Backups are ordinary ZIP files, so any computer, phone or cloud website can open them. */
    const val EXTENSION = "inkbound.zip"
    const val MIME = "application/zip"
    /** Every backup file name contains this (older backups end in just ".inkbound"). */
    const val MARKER = ".inkbound"
    private const val PDF_DIR = "PDFs/"
    private const val DB_ENTRY = "inkbound.db"
    /**
     * Names used by backups made before the app was renamed (it used to be called OnyxNotes):
     * they're still recognised, so old backups restore and can be checked.
     */
    private const val LEGACY_DB_ENTRY = "onyxnotes.db"
    const val LEGACY_MARKER = ".onyxnotes"
    private fun isDbEntry(name: String) = name == DB_ENTRY || name == LEGACY_DB_ENTRY
    private const val DOC_DIR = "documents/"
    private const val AUDIO_DIR = "audio/"
    private const val MANIFEST_ENTRY = "manifest.json"

    fun suggestedFileName(prefix: String = "Inkbound-backup"): String {
        val ts = java.text.SimpleDateFormat("yyyy-MM-dd_HHmm", java.util.Locale.US).format(java.util.Date())
        return "$prefix-$ts.$EXTENSION"
    }

    /**
     * Writes a full backup to [out]. Safe to call while the app is in use. With [includePdfs],
     * every notebook is also stored as a readable PDF (folder `PDFs/`, mirroring the library), so
     * the notes can be read anywhere even without Inkbound.
     */
    fun writeBackup(context: Context, out: OutputStream, includePdfs: Boolean = false) {
        val snapshot = snapshotDatabase(context)
        try {
            val (nb, pg, st) = NotesDatabase.get(context).totals()
            val manifest = JSONObject().apply {
                put("format", "inkbound-backup")
                put("formatVersion", FORMAT_VERSION)
                put("schemaVersion", NotesDatabase.DB_VERSION)
                put("createdAt", System.currentTimeMillis())
                put("app", context.packageName)
                put("notebooks", nb); put("pages", pg); put("strokes", st)
            }
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry(DB_ENTRY))
                snapshot.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                // Imported PDFs referenced by the snapshot (files never change after import), each
                // with a size and SHA-256 fingerprint so restores and checks can prove it's intact.
                val docs = org.json.JSONArray()
                for ((uuid, title) in documentList(snapshot)) {
                    val f = PdfStore.fileFor(context, uuid)
                    if (!f.exists()) continue
                    zip.putNextEntry(ZipEntry("$DOC_DIR$uuid.pdf"))
                    val sha = f.inputStream().use { copyWithSha256(it, zip) }
                    zip.closeEntry()
                    docs.put(JSONObject().put("uuid", uuid).put("title", title).put("bytes", f.length()).put("sha256", sha))
                }
                manifest.put("documents", docs)
                // Audio recordings, fingerprinted the same way.
                val audio = org.json.JSONArray()
                for ((uuid, title, ext) in recordingList(snapshot)) {
                    val f = AudioFiles.fileFor(context, uuid, ext)
                    if (!f.exists()) continue
                    zip.putNextEntry(ZipEntry("$AUDIO_DIR$uuid.$ext"))
                    val sha = f.inputStream().use { copyWithSha256(it, zip) }
                    zip.closeEntry()
                    audio.put(JSONObject().put("uuid", uuid).put("title", title).put("ext", ext).put("bytes", f.length()).put("sha256", sha))
                }
                manifest.put("audio", audio)
                if (includePdfs) {
                    val problems = ArrayList<String>()
                    val n = PdfExporter.writeTreeInto(context, zip, PDF_DIR, onError = { nb, e ->
                        if (e is OutOfMemoryError) System.gc()
                        problems += "“${nb.title}”: ${e.message ?: e.javaClass.simpleName}"
                    })
                    manifest.put("pdfs", n)
                    if (problems.isNotEmpty()) {
                        manifest.put("pdfProblems", org.json.JSONArray(problems))
                        zip.putNextEntry(ZipEntry("${PDF_DIR}_could-not-export.txt"))
                        zip.write(("These notebooks couldn't be saved as PDF in this backup (their notes are still in the backup):\n" +
                            problems.joinToString("\n")).toByteArray())
                        zip.closeEntry()
                    }
                }
                zip.putNextEntry(ZipEntry("README.txt"))
                zip.write(readme(includePdfs).toByteArray())
                zip.closeEntry()
                // Written last so it can list the PDFs' fingerprints (entry order doesn't matter).
                zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
                zip.write(manifest.toString(2).toByteArray())
                zip.closeEntry()
            }
        } finally {
            snapshot.delete()
        }
    }

    private fun readme(pdfs: Boolean) = buildString {
        append("Inkbound backup\n================\n\n")
        if (pdfs) append("PDFs/          Every notebook as a PDF you can open anywhere (sub-notebooks in folders).\n")
        append("inkbound.db   All notebooks, pages and pen strokes (a standard SQLite database).\n")
        append("documents/     The original files of imported PDFs.\n")
        append("manifest.json  What's inside, with fingerprints used to check the backup.\n\n")
        append("To restore: Inkbound → Backup & export → Restore from backup file.\n")
    }

    /** (uuid, title) of every imported PDF in a backup database; empty for backups made before PDF import. */
    private fun documentList(dbFile: File): List<Pair<String, String>> =
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val hasDocs = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='documents'", null).use { it.moveToFirst() }
            if (!hasDocs) emptyList()
            else db.rawQuery("SELECT uuid, title FROM documents", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
        }

    /** (uuid, title, file type) of every audio clip in a backup database; empty for older backups. */
    private fun recordingList(dbFile: File): List<Triple<String, String, String>> =
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val cols = columns(db, "recordings")
            if ("uuid" !in cols) emptyList()
            else db.rawQuery("SELECT uuid, title, " + (if ("ext" in cols) "ext" else "'aac'") + " FROM recordings", null)
                .use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) } }
        }

    /** Copies [input] to [out] and returns the SHA-256 of the bytes copied (hex). */
    private fun copyWithSha256(input: InputStream, out: OutputStream): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            out.write(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Result of checking a backup file without restoring it. */
    class CheckResult(
        val ok: Boolean,
        val createdAt: Long?,
        val notebooks: Int, val pages: Int, val strokes: Int,
        /** (title, size in bytes, fingerprint verified) for each PDF found. */
        val pdfs: List<Triple<String, Long, Boolean>>,
        val problems: List<String>,
        /** Bytes read from the backup file, i.e. its size. */
        val backupBytes: Long,
        /** (title, size in bytes, fingerprint verified) for each audio recording found. */
        val audio: List<Triple<String, Long, Boolean>> = emptyList(),
    ) {
        fun summary(): String = buildString {
            createdAt?.let { append("Backup made ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))}\n") }
            append("$notebooks notebooks · $pages pages · $strokes strokes\n")
            if (pdfs.isNotEmpty()) {
                append("\nImported PDFs:\n")
                for ((title, size, verified) in pdfs) append("${if (verified) "✓" else "•"} $title — ${mb(size)}${if (verified) ", fingerprint matches" else ""}\n")
                val total = pdfs.sumOf { it.second }
                if (backupBytes in 1 until total) {
                    append("\nThe PDFs total ${mb(total)} but the whole backup is ${mb(backupBytes)}: the backup is a ZIP file, " +
                        "which compresses the parts of the PDFs that weren't already compressed. Nothing is left out.\n")
                }
            }
            if (audio.isNotEmpty()) {
                val verified = audio.all { it.third }
                append("\nAudio recordings: ${audio.size} (${mb(audio.sumOf { it.second })})${if (verified) ", fingerprints match" else ""}\n")
            }
            if (problems.isEmpty()) append("\nEverything needed to restore is present and intact.")
            else { append("\nProblems:\n"); problems.forEach { append("✗ $it\n") } }
        }

        private fun mb(b: Long) = if (b >= 1_048_576) "%.1f MB".format(b / 1_048_576.0) else "%.0f KB".format(b / 1024.0)
    }

    /**
     * Reads a backup completely and checks it can be restored: the database opens, every imported
     * PDF it refers to is present, and each PDF matches the size and fingerprint recorded when the
     * backup was made. Changes nothing.
     */
    fun check(context: Context, input: InputStream): CheckResult {
        val work = File(context.cacheDir, "check-${System.nanoTime()}").apply { mkdirs() }
        val counting = CountingInputStream(input)
        val problems = ArrayList<String>()
        try {
            var manifest: JSONObject? = null
            val found = HashMap<String, Pair<Long, String>>() // uuid → size, sha256
            val foundAudio = HashMap<String, Pair<Long, String>>()
            var foundDb = false
            ZipInputStream(counting).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    when {
                        isDbEntry(e.name) -> { File(work, "backup.db").outputStream().use { zip.copyTo(it) }; foundDb = true }
                        e.name == MANIFEST_ENTRY -> manifest = runCatching { JSONObject(zip.readBytes().decodeToString()) }.getOrNull()
                        e.name.startsWith(DOC_DIR) -> {
                            val name = e.name.removePrefix(DOC_DIR)
                            if (PdfStore.UUID_PDF.matches(name)) {
                                val sink = CountingOutputStream()
                                val sha = copyWithSha256(zip, sink)
                                found[name.removeSuffix(".pdf")] = sink.count to sha
                            }
                        }
                        e.name.startsWith(AUDIO_DIR) -> {
                            val name = e.name.removePrefix(AUDIO_DIR)
                            if (AudioFiles.UUID_AUDIO.matches(name)) {
                                val sink = CountingOutputStream()
                                val sha = copyWithSha256(zip, sink)
                                foundAudio[name.substringBeforeLast('.')] = sink.count to sha
                            }
                        }
                    }
                }
            }
            if (!foundDb) return CheckResult(false, null, 0, 0, 0, emptyList(), listOf("This isn't an Inkbound backup (no notes database inside)."), counting.count)

            val dbFile = File(work, "backup.db")
            val counts = runCatching {
                SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    fun n(t: String) = db.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getInt(0) }
                    Triple(n("notebooks"), n("pages"), n("strokes"))
                }
            }.getOrElse { problems += "The notes database inside is damaged: ${it.message}"; Triple(0, 0, 0) }

            val recorded = HashMap<String, JSONObject>()
            manifest?.optJSONArray("documents")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { recorded[it.getString("uuid")] = it } }
            val pdfs = ArrayList<Triple<String, Long, Boolean>>()
            for ((uuid, title) in runCatching { documentList(dbFile) }.getOrDefault(emptyList())) {
                val got = found[uuid]
                val rec = recorded[uuid]
                when {
                    got == null -> problems += "The PDF “$title” is missing from the backup."
                    rec != null && (rec.getLong("bytes") != got.first || rec.getString("sha256") != got.second) ->
                        problems += "The PDF “$title” is damaged (it doesn't match the fingerprint taken when the backup was made)."
                    else -> pdfs += Triple(title, got.first, rec != null)
                }
            }
            val recordedAudio = HashMap<String, JSONObject>()
            manifest?.optJSONArray("audio")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { recordedAudio[it.getString("uuid")] = it } }
            val audio = ArrayList<Triple<String, Long, Boolean>>()
            for ((uuid, title, _) in runCatching { recordingList(dbFile) }.getOrDefault(emptyList())) {
                val got = foundAudio[uuid]
                val rec = recordedAudio[uuid]
                when {
                    got == null -> problems += "The recording “$title” is missing from the backup."
                    rec != null && (rec.getLong("bytes") != got.first || rec.getString("sha256") != got.second) ->
                        problems += "The recording “$title” is damaged (it doesn't match its fingerprint)."
                    else -> audio += Triple(title, got.first, rec != null)
                }
            }
            return CheckResult(problems.isEmpty(), manifest?.optLong("createdAt")?.takeIf { it > 0 },
                counts.first, counts.second, counts.third, pdfs, problems, counting.count, audio)
        } finally {
            work.deleteRecursively()
        }
    }

    private class CountingInputStream(private val inner: InputStream) : java.io.FilterInputStream(inner) {
        var count = 0L; private set
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
    }

    private class CountingOutputStream : OutputStream() {
        var count = 0L; private set
        override fun write(b: Int) { count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { count += len }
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
            NotesDatabase.FULL_SCHEMA.forEach(target::execSQL)
            target.version = NotesDatabase.DB_VERSION
            val src = NotesDatabase.get(context).readableDatabase
            src.beginTransactionNonExclusive()
            target.beginTransaction()
            try {
                for (table in NotesDatabase.TABLES) copyTable(src, target, table)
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
     * Merges a `.inkbound` backup into the local library:
     *  * notebooks that don't exist locally are added;
     *  * notebooks that exist are replaced only if the backup copy is newer;
     *  * local notebooks missing from the backup are left untouched.
     */
    fun restore(context: Context, input: InputStream): RestoreResult {
        val work = File(context.cacheDir, "restore-${System.nanoTime()}").apply { mkdirs() }
        val tmp = File(work, "backup.db")
        var foundDb = false
        var manifest: JSONObject? = null
        val shas = HashMap<String, String>()
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (isDbEntry(e.name)) {
                    tmp.outputStream().use { zip.copyTo(it) }
                    foundDb = true
                } else if (e.name == MANIFEST_ENTRY) {
                    manifest = runCatching { JSONObject(zip.readBytes().decodeToString()) }.getOrNull()
                } else if (e.name.startsWith(DOC_DIR)) {
                    // Only plain "<uuid>.pdf" names are accepted (no paths can escape the folder).
                    val name = e.name.removePrefix(DOC_DIR)
                    if (PdfStore.UUID_PDF.matches(name)) {
                        shas[name.removeSuffix(".pdf")] = File(work, name).outputStream().use { copyWithSha256(zip, it) }
                    }
                } else if (e.name.startsWith(AUDIO_DIR)) {
                    val name = e.name.removePrefix(AUDIO_DIR)
                    if (AudioFiles.UUID_AUDIO.matches(name)) {
                        shas["audio:" + name.substringBeforeLast('.')] = File(work, name).outputStream().use { copyWithSha256(zip, it) }
                    }
                }
            }
        }
        require(foundDb) { "Not an Inkbound backup file" }
        // Never install a PDF that doesn't match the fingerprint recorded when the backup was made.
        manifest?.optJSONArray("documents")?.let { docs ->
            for (i in 0 until docs.length()) {
                val d = docs.getJSONObject(i)
                val got = shas[d.getString("uuid")]
                if (got != null && got != d.getString("sha256")) {
                    work.deleteRecursively()
                    throw IllegalStateException("This backup is damaged: the PDF “${d.optString("title")}” inside it doesn't match its fingerprint. Nothing was restored.")
                }
            }
        }
        manifest?.optJSONArray("audio")?.let { list ->
            for (i in 0 until list.length()) {
                val d = list.getJSONObject(i)
                val got = shas["audio:" + d.getString("uuid")]
                if (got != null && got != d.getString("sha256")) {
                    work.deleteRecursively()
                    throw IllegalStateException("This backup is damaged: the recording “${d.optString("title")}” inside it doesn't match its fingerprint. Nothing was restored.")
                }
            }
        }
        try {
            val backup = SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                return mergeFrom(context, backup, work).also { PdfStore.deleteOrphans(context); AudioFiles.deleteOrphans(context) }
            } finally {
                backup.close()
            }
        } finally {
            work.deleteRecursively()
            File(tmp.path + "-journal").delete()
        }
    }

    private class BackupNotebook(
        val id: Long, val uuid: String, val title: String, val template: Int,
        val createdAt: Long, val updatedAt: Long, val parentId: Long?, val sortOrder: Int, val datedAt: Long,
    )

    private fun columns(db: SQLiteDatabase, table: String): Set<String> =
        db.rawQuery("PRAGMA table_info($table)", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(1)) } }

    /** Adds the backup's imported PDFs that aren't on this device; returns backup id → local id. */
    private fun mergeDocuments(context: Context, backup: SQLiteDatabase, db: SQLiteDatabase, files: File): Map<Long, Long> {
        val map = HashMap<Long, Long>()
        if ("doc_id" !in columns(backup, "pages")) return map // backup predates PDF import
        backup.rawQuery("SELECT id, uuid, title, page_count, created_at FROM documents", null).use { c ->
            while (c.moveToNext()) {
                val bId = c.getLong(0); val uuid = c.getString(1)
                val local = db.rawQuery("SELECT id FROM documents WHERE uuid=?", arrayOf(uuid)).use {
                    if (it.moveToFirst()) it.getLong(0) else null
                }
                if (local != null) { map[bId] = local; continue }
                val newId = db.insertOrThrow("documents", null, ContentValues().apply {
                    put("uuid", uuid); put("title", c.getString(2)); put("page_count", c.getInt(3)); put("created_at", c.getLong(4))
                })
                map[bId] = newId
                for (t in listOf("doc_pages", "doc_links", "doc_outline")) {
                    backup.rawQuery("SELECT * FROM $t WHERE doc_id=?", arrayOf(bId.toString())).use { r ->
                        val cols = r.columnNames
                        while (r.moveToNext()) {
                            val v = ContentValues()
                            for (i in cols.indices) {
                                if (cols[i] == "id") continue
                                when (r.getType(i)) {
                                    android.database.Cursor.FIELD_TYPE_INTEGER -> v.put(cols[i], r.getLong(i))
                                    android.database.Cursor.FIELD_TYPE_FLOAT -> v.put(cols[i], r.getDouble(i))
                                    android.database.Cursor.FIELD_TYPE_STRING -> v.put(cols[i], r.getString(i))
                                    else -> v.putNull(cols[i])
                                }
                            }
                            v.put("doc_id", newId)
                            db.insertOrThrow(t, null, v)
                        }
                    }
                }
                val src = File(files, "$uuid.pdf")
                if (src.exists()) src.copyTo(PdfStore.fileFor(context, uuid), overwrite = true)
            }
        }
        return map
    }

    private fun mergeFrom(context: Context, backup: SQLiteDatabase, files: File): RestoreResult {
        // Backups made before sub-notebooks existed (format v1) have no parent/sort columns.
        val cols = backup.rawQuery("PRAGMA table_info(notebooks)", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }
        val hasTree = "parent_id" in cols
        val hasDate = "dated_at" in cols
        val all = backup.rawQuery(
            "SELECT id, uuid, title, template, created_at, updated_at, " +
                (if (hasTree) "parent_id, sort_order, " else "NULL, 0, ") +
                (if (hasDate) "dated_at" else "created_at") + " FROM notebooks", null
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(BackupNotebook(
                    c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4), c.getLong(5),
                    if (c.isNull(6)) null else c.getLong(6), c.getInt(7), c.getLong(8),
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
            val docIds = mergeDocuments(context, backup, db, files)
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
                        put("dated_at", b.datedAt)
                    }, "id=?", arrayOf(local.first.toString()))
                    db.delete("pages", "notebook_id=?", arrayOf(local.first.toString()))
                    copyPages(backup, db, b.id, local.first, docIds)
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
                        put("dated_at", b.datedAt)
                    })
                    localIdFor[b.id] = newNb
                    copyPages(backup, db, b.id, newNb, docIds)
                    added++
                }
            }
            mergeRecordings(context, backup, db, files, localIdFor)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return RestoreResult(added, updated, skipped)
    }

    /** Adds the backup's recordings that aren't on this device, attached to the restored notebooks. */
    private fun mergeRecordings(context: Context, backup: SQLiteDatabase, db: SQLiteDatabase, files: File, localIdFor: Map<Long, Long>) {
        if ("uuid" !in columns(backup, "recordings")) return // backup made before recordings existed
        val cols = columns(backup, "recordings")
        val hasExt = "ext" in cols
        val hasTranscript = "transcript" in cols
        backup.rawQuery("SELECT uuid, notebook_id, page_uuid, title, started_at, duration_ms, segments, finished, " +
            (if (hasExt) "ext" else "'aac'") + ", " +
            (if (hasTranscript) "transcript, transcript_upto, transcript_done" else "NULL, 0, 0") + " FROM recordings", null).use { c ->
            while (c.moveToNext()) {
                val uuid = c.getString(0)
                fun putTranscript(v: ContentValues) = v.apply {
                    if (c.isNull(9)) putNull("transcript") else put("transcript", c.getString(9))
                    put("transcript_upto", c.getLong(10)); put("transcript_done", c.getInt(11))
                }
                val local = db.rawQuery("SELECT transcript_done, transcript_upto FROM recordings WHERE uuid=?", arrayOf(uuid)).use {
                    if (it.moveToFirst()) (it.getInt(0) != 0) to it.getLong(1) else null
                }
                if (local != null) {
                    // Already here: just take the backup's transcript if it's further along.
                    val (localDone, localUpto) = local
                    if (!c.isNull(9) && !localDone && (c.getInt(11) != 0 || c.getLong(10) > localUpto))
                        db.update("recordings", putTranscript(ContentValues()), "uuid=?", arrayOf(uuid))
                    continue
                }
                val notebook = localIdFor[c.getLong(1)] ?: continue
                db.insertOrThrow("recordings", null, ContentValues().apply {
                    put("uuid", uuid); put("notebook_id", notebook)
                    if (c.isNull(2)) putNull("page_uuid") else put("page_uuid", c.getString(2))
                    put("title", c.getString(3)); put("started_at", c.getLong(4)); put("duration_ms", c.getLong(5))
                    put("segments", c.getString(6)); put("finished", c.getInt(7)); put("ext", c.getString(8))
                    putTranscript(this)
                })
                val src = File(files, "$uuid.${c.getString(8)}")
                if (src.exists()) src.copyTo(AudioFiles.fileFor(context, uuid, c.getString(8)), overwrite = true)
            }
        }
    }

    private fun copyPages(
        backup: SQLiteDatabase, db: SQLiteDatabase, backupNotebookId: Long, newNotebookId: Long, docIds: Map<Long, Long>,
    ) {
        val pageCols = columns(backup, "pages")
        val hasTexts = "text" in columns(backup, "texts") // backups made before text boxes have none
        val hasDocs = "doc_id" in pageCols
        val hasSize = "height" in pageCols
        val hasStyle = "bg_spacing" in pageCols
        val hasDay = "day" in pageCols
        val hasRows = "carried_rows" in pageCols
        backup.rawQuery(
            "SELECT id, uuid, position, template, created_at, updated_at, " +
                (if (hasDocs) "doc_id, doc_page, " else "NULL, 0, ") +
                (if (hasSize) "width, height, " else "1404, 1872, ") +
                (if (hasStyle) "bg_spacing, bg_line_width, bg_shade" else "62, 1.5, 184") +
                (if (hasDay) ", day, carried" else ", NULL, 0") +
                (if (hasRows) ", carried_rows" else ", NULL") + " FROM pages WHERE notebook_id=?",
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
                    val doc = if (pc.isNull(6)) null else docIds[pc.getLong(6)]
                    if (doc != null) put("doc_id", doc) else putNull("doc_id")
                    put("doc_page", pc.getInt(7))
                    put("width", pc.getDouble(8))
                    put("height", pc.getDouble(9))
                    put("bg_spacing", pc.getDouble(10))
                    put("bg_line_width", pc.getDouble(11))
                    put("bg_shade", pc.getInt(12))
                    if (pc.isNull(13)) putNull("day") else put("day", pc.getString(13))
                    put("carried", pc.getInt(14))
                    if (pc.isNull(15)) putNull("carried_rows") else put("carried_rows", pc.getString(15))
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
                if (hasTexts) backup.rawQuery(
                    "SELECT x, y, width, text, size, color, created_at FROM texts WHERE page_id=?", arrayOf(bPage.toString())
                ).use { tc ->
                    while (tc.moveToNext()) db.insertOrThrow("texts", null, ContentValues().apply {
                        put("id", IdGen.next()); put("page_id", newPage)
                        put("x", tc.getDouble(0)); put("y", tc.getDouble(1)); put("width", tc.getDouble(2))
                        put("text", tc.getString(3)); put("size", tc.getDouble(4)); put("color", tc.getInt(5)); put("created_at", tc.getLong(6))
                    })
                }
            }
        }
    }
}
