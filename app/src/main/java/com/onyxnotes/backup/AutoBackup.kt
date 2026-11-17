package com.onyxnotes.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.onyxnotes.data.NotesDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Backup settings and scheduling.
 *
 * Cloud backup uses Android's Storage Access Framework: the user picks a file location once in
 * the system picker, where the OneDrive and Google Drive apps appear as storage providers (when
 * installed and signed in). The app keeps write permission to that file and overwrites it on each
 * automatic backup, and the cloud app syncs it — no passwords or API keys stored in OnyxNotes.
 */
object AutoBackup {
    private const val PREFS = "backup"
    private const val KEY_CLOUD_URI = "cloud_uri"
    private const val KEY_CLOUD_NAME = "cloud_name"
    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERVAL_H = "interval_hours"
    private const val KEY_LAST_OK = "last_ok"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_LAST_DATA_STAMP = "last_data_stamp"

    const val LOCAL_KEEP = 10
    private const val PERIODIC_WORK = "auto-backup"
    private const val DEBOUNCED_WORK = "backup-after-edit"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(c: Context) = prefs(c).getBoolean(KEY_ENABLED, true)

    /** Also store every notebook as a readable PDF inside each backup (on by default, for safety). */
    fun includePdfs(c: Context) = prefs(c).getBoolean("include_pdfs", true)
    fun setIncludePdfs(c: Context, on: Boolean) = prefs(c).edit().putBoolean("include_pdfs", on).remove(KEY_LAST_DATA_STAMP).apply()
    fun intervalHours(c: Context) = prefs(c).getInt(KEY_INTERVAL_H, 24)
    fun cloudUri(c: Context): Uri? = prefs(c).getString(KEY_CLOUD_URI, null)?.let(Uri::parse)
    fun cloudName(c: Context): String? = prefs(c).getString(KEY_CLOUD_NAME, null)
    fun lastSuccess(c: Context) = prefs(c).getLong(KEY_LAST_OK, 0L)
    fun lastError(c: Context): String? = prefs(c).getString(KEY_LAST_ERROR, null)

    fun localBackupDir(c: Context): File =
        File(c.getExternalFilesDir(null) ?: c.filesDir, "backups").apply { mkdirs() }

    fun setCloudTarget(c: Context, uri: Uri, displayName: String?) {
        try {
            c.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Some providers don't offer persistable grants; the backup run will report it.
        }
        prefs(c).edit().putString(KEY_CLOUD_URI, uri.toString()).putString(KEY_CLOUD_NAME, displayName)
            .remove(KEY_LAST_DATA_STAMP).apply()
        schedule(c)
    }

    fun clearCloudTarget(c: Context) {
        cloudUri(c)?.let {
            runCatching {
                c.contentResolver.releasePersistableUriPermission(
                    it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        prefs(c).edit().remove(KEY_CLOUD_URI).remove(KEY_CLOUD_NAME).apply()
        schedule(c)
    }

    fun setEnabled(c: Context, enabled: Boolean, intervalHours: Int = intervalHours(c)) {
        prefs(c).edit().putBoolean(KEY_ENABLED, enabled).putInt(KEY_INTERVAL_H, intervalHours).apply()
        schedule(c)
    }

    /** (Re)schedules the periodic backup according to settings. */
    fun schedule(c: Context) {
        val wm = WorkManager.getInstance(c)
        if (!isEnabled(c)) {
            wm.cancelUniqueWork(PERIODIC_WORK); wm.cancelUniqueWork(DEBOUNCED_WORK); return
        }
        val req = PeriodicWorkRequestBuilder<BackupWorker>(intervalHours(c).toLong(), TimeUnit.HOURS)
            .setConstraints(constraints(c))
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** Called when the user leaves a notebook: back up a couple of minutes later (debounced). */
    fun backupSoon(c: Context) {
        if (!isEnabled(c)) return
        val req = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInitialDelay(2, TimeUnit.MINUTES)
            .setConstraints(constraints(c))
            .build()
        WorkManager.getInstance(c).enqueueUniqueWork(DEBOUNCED_WORK, ExistingWorkPolicy.REPLACE, req)
    }

    private fun constraints(c: Context) = Constraints.Builder()
        .setRequiredNetworkType(if (cloudUri(c) != null) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED) // folder copies work offline
        .build()

    /**
     * Runs a backup now: a timestamped local copy (last [LOCAL_KEEP] kept) plus an overwrite of the
     * cloud file if one is configured. Skips work if nothing changed since the last success.
     */
    suspend fun runBackup(c: Context, force: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        val p = prefs(c)
        val stamp = dataStamp(c)
        if (!force && stamp == p.getLong(KEY_LAST_DATA_STAMP, -1L)) {
            return@withContext Result.success("No changes since last backup")
        }
        try {
            // 1) Local rotating copy (always works, even offline).
            val dir = localBackupDir(c)
            val local = File(dir, BackupManager.suggestedFileName())
            local.outputStream().use { BackupManager.writeBackup(c, it, includePdfs(c)) }
            dir.listFiles { f -> f.name.contains(BackupManager.MARKER) }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(LOCAL_KEEP)
                ?.forEach { it.delete() }

            // 2) Cloud copy (OneDrive / Google Drive / any provider the user picked).
            val cloud = cloudUri(c)
            if (cloud != null) overwrite(c, cloud, local)

            // 3) Copy in a folder you chose (e.g. one a sync app uploads to OneDrive).
            val folder = folderUri(c)
            if (folder != null) {
                val dirDoc = androidx.documentfile.provider.DocumentFile.fromTreeUri(c, folder)
                    ?: throw IllegalStateException("The backup folder is no longer available")
                val target = dirDoc.findFile(FOLDER_FILE_NAME) ?: dirDoc.createFile(BackupManager.MIME, FOLDER_FILE_NAME)
                    ?: throw IllegalStateException("Can't create a file in the backup folder")
                overwrite(c, target.uri, local)
            }
            p.edit().putLong(KEY_LAST_OK, System.currentTimeMillis()).remove(KEY_LAST_ERROR)
                .putLong(KEY_LAST_DATA_STAMP, stamp).apply()
            val where = listOfNotNull("locally", cloud?.let { cloudName(c) ?: "the cloud" }, folder?.let { "the backup folder" })
            Result.success("Backed up " + where.joinToString(", ").replace(Regex(", ([^,]*)$"), " and $1"))
        } catch (t: Throwable) {
            p.edit().putString(KEY_LAST_ERROR, "${t.javaClass.simpleName}: ${t.message}").apply()
            Result.failure(t)
        }
    }

    /** Single, always-current file kept in the backup folder (sync apps upload it; OneDrive keeps versions). */
    const val FOLDER_FILE_NAME = "OnyxNotes-backup.onyxnotes.zip"

    fun folderUri(c: Context): Uri? = prefs(c).getString(KEY_FOLDER_URI, null)?.let(Uri::parse)

    fun setFolderTarget(c: Context, uri: Uri) {
        runCatching {
            c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        prefs(c).edit().putString(KEY_FOLDER_URI, uri.toString()).remove(KEY_LAST_DATA_STAMP).apply()
        schedule(c)
    }

    fun clearFolderTarget(c: Context) {
        folderUri(c)?.let { u -> runCatching { c.contentResolver.releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
        prefs(c).edit().remove(KEY_FOLDER_URI).apply()
        schedule(c)
    }

    /**
     * Replaces the content of [target] with [source]. Storage apps differ in which write modes they
     * accept, so the truncating modes are tried in turn (never plain "w", which can leave old bytes
     * at the end of a shorter file).
     */
    fun overwrite(c: Context, target: Uri, source: File) {
        var last: Throwable? = null
        for (mode in listOf("wt", "rwt")) {
            try {
                val out = c.contentResolver.openOutputStream(target, mode) ?: continue
                out.use { o -> source.inputStream().use { it.copyTo(o) } }
                return
            } catch (t: Throwable) {
                last = t
            }
        }
        throw IllegalStateException("The storage app didn't let OnyxNotes update “${target.lastPathSegment}”" +
            (last?.message?.let { " ($it)" } ?: ""), last)
    }

    /** Cheap fingerprint of the library: changes whenever anything is edited. */
    private fun dataStamp(c: Context): Long {
        val db = NotesDatabase.get(c).readableDatabase
        return db.rawQuery(
            "SELECT COALESCE(MAX(updated_at),0) + COUNT(*) * 31 + (SELECT COALESCE(MAX(id),0) + COUNT(*) FROM strokes) FROM notebooks",
            null
        ).use { it.moveToFirst(); it.getLong(0) }
    }
}

class BackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val r = AutoBackup.runBackup(applicationContext)
        return if (r.isSuccess) Result.success() else if (runAttemptCount < 3) Result.retry() else Result.failure()
    }
}
