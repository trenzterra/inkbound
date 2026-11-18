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
    val UUID_AUDIO = Regex("[0-9a-fA-F-]{36}\\.aac")

    fun dir(c: Context) = File(c.filesDir, "audio").apply { mkdirs() }
    fun fileFor(c: Context, uuid: String) = File(dir(c), "$uuid.$EXTENSION")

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
            val f = fileFor(c, r.uuid)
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
