package com.onyxnotes.audio

import android.content.Context
import android.media.MediaMetadataRetriever
import com.onyxnotes.data.NotesDatabase
import java.io.File

/**
 * Where recordings live: files/audio/<uuid>.aac. AAC in ADTS framing is used because it stays
 * playable even if recording stops abruptly (battery, app killed) — an MP4 file wouldn't.
 */
object AudioFiles {
    const val EXTENSION = "aac"
    const val MIME = "audio/aac"

    /** Audio types a clip can be (recorded clips are AAC; imported ones keep their type). */
    private val MIMES = mapOf(
        "aac" to "audio/aac", "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "mp4" to "audio/mp4",
        "wav" to "audio/wav", "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/ogg",
        "flac" to "audio/flac", "amr" to "audio/amr", "3gp" to "audio/3gpp", "webm" to "audio/webm",
    )
    val EXTENSIONS get() = MIMES.keys
    val UUID_AUDIO = Regex("[0-9a-fA-F-]{36}\\.(" + MIMES.keys.joinToString("|") + ")")

    fun mimeFor(ext: String) = MIMES[ext.lowercase()] ?: "audio/*"

    fun dir(c: Context) = File(c.filesDir, "audio").apply { mkdirs() }
    fun fileFor(c: Context, uuid: String, ext: String = EXTENSION) = File(dir(c), "$uuid.${ext.lowercase()}")
    fun fileFor(c: Context, r: Recording) = fileFor(c, r.uuid, r.ext)

    /**
     * Copies [clips] into a "<notebook> clips" folder inside the folder [tree] you picked, as
     * "<title>.<type>". Returns how many were saved and where.
     */
    fun saveAll(c: Context, clips: List<Recording>, tree: android.net.Uri, notebookTitle: String): Pair<Int, String> {
        val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(c, tree) ?: throw IllegalStateException("folder not available")
        val folderName = com.onyxnotes.export.PdfExporter.safeName("$notebookTitle clips")
        val dir = root.findFile(folderName)?.takeIf { it.isDirectory } ?: root.createDirectory(folderName)
            ?: throw IllegalStateException("can't create a folder there")
        val used = dir.listFiles().mapNotNull { it.name?.lowercase() }.toMutableSet()
        var n = 0
        for (r in clips) {
            val src = fileFor(c, r)
            if (!src.exists()) continue
            val base = com.onyxnotes.export.PdfExporter.safeName(r.title)
            var name = "$base.${r.ext}"; var k = 2
            while (name.lowercase() in used) name = "$base (${k++}).${r.ext}"
            used += name.lowercase()
            val doc = dir.createFile(mimeFor(r.ext).takeIf { it != "audio/*" } ?: "application/octet-stream", name)
                ?: throw IllegalStateException("can't create files there")
            c.contentResolver.openOutputStream(doc.uri)!!.use { o -> src.inputStream().use { it.copyTo(o) } }
            n++
        }
        val label = runCatching { android.provider.DocumentsContract.getTreeDocumentId(tree).substringAfter(':') }.getOrDefault("")
        return n to (if (label.isEmpty()) folderName else "$label/$folderName")
    }

    /**
     * Imports an audio file (MP3, M4A, WAV, OGG, …) as a clip of [notebookId]. The file is copied
     * into OnyxNotes, so it stays available (and in backups) even if the original goes away.
     */
    fun importFile(c: Context, uri: android.net.Uri, notebookId: Long, pageUuid: String?): Recording {
        val cr = c.contentResolver
        val name = runCatching {
            cr.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
        val ext = name?.substringAfterLast('.', "")?.lowercase()?.takeIf { it in MIMES }
            ?: cr.getType(uri)?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }?.lowercase()?.takeIf { it in MIMES }
            ?: throw IllegalArgumentException("That doesn't look like an audio file OnyxNotes can play (${MIMES.keys.joinToString()}).")
        val uuid = java.util.UUID.randomUUID().toString()
        val file = fileFor(c, uuid, ext)
        try {
            cr.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
            val title = name?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Imported clip"
            val db = NotesDatabase.get(c)
            val id = db.insertRecording(uuid, notebookId, pageUuid, title, System.currentTimeMillis(), emptyList(), ext)
            db.finishRecording(id, lengthMs(file), emptyList())
            return db.getRecording(id)!!
        } catch (t: Throwable) {
            file.delete(); throw t
        }
    }

    /** Length of an audio file in ms (0 if it can't be read). */
    fun lengthMs(file: File): Long = runCatching {
        MediaMetadataRetriever().run {
            try { setDataSource(file.path); extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L }
            finally { release() }
        }
    }.getOrDefault(0L)

    /**
     * Recordings that were still "recording" when the app was stopped unexpectedly: finish them
     * using the length of what was actually saved. [activeUuid] is a recording in progress now.
     */
    fun repairInterrupted(c: Context, activeUuid: String?) {
        val db = NotesDatabase.get(c)
        for (r in db.unfinishedRecordings()) {
            if (r.uuid == activeUuid) continue
            val f = fileFor(c, r)
            val length = if (f.exists()) lengthMs(f).takeIf { it > 0 } ?: AudioTimeline.duration(r.segments) else 0L
            val segments = AudioTimeline.closeAt(r.segments, length)
            db.finishRecording(r.id, AudioTimeline.duration(segments), segments)
        }
    }

    /** Deletes audio files whose recording no longer exists (e.g. the notebook was deleted). */
    fun deleteOrphans(c: Context, activeUuid: String? = RecordingService.state.value.uuid) {
        val keep = NotesDatabase.get(c).allRecordingUuids() + listOfNotNull(activeUuid)
        dir(c).listFiles()?.forEach { f -> if (f.nameWithoutExtension !in keep) f.delete() }
    }
}
