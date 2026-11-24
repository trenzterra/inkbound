package com.onyxnotes.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.onyxnotes.cloud.CloudSetup
import com.onyxnotes.cloud.PdfSync
import com.onyxnotes.data.NotesDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Automatic backups: a dated backup file is written to a folder you choose (or, until you choose
 * one, to the app's own storage), keeping the newest [KEEP], and uploaded to Google Drive and/or
 * OneDrive when those accounts are connected (see [com.onyxnotes.cloud.CloudAccount]).
 */
object AutoBackup {
    private const val PREFS = "backup"
    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERVAL_H = "interval_hours"
    private const val KEY_LAST_OK = "last_ok"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_LAST_DATA_STAMP = "last_data_stamp"

    /** How many automatic backups are kept in the backup folder. */
    const val KEEP = 10
    private const val PERIODIC_WORK = "auto-backup"
    private const val DEBOUNCED_WORK = "backup-after-edit"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(c: Context) = prefs(c).getBoolean(KEY_ENABLED, true)
    fun intervalHours(c: Context) = prefs(c).getInt(KEY_INTERVAL_H, 24)
    fun lastSuccess(c: Context) = prefs(c).getLong(KEY_LAST_OK, 0L)
    fun lastError(c: Context): String? = prefs(c).getString(KEY_LAST_ERROR, null)

    /** Also store every notebook as a readable PDF inside each backup (on by default, for safety). */
    fun includePdfs(c: Context) = prefs(c).getBoolean("include_pdfs", true)
    fun setIncludePdfs(c: Context, on: Boolean) = prefs(c).edit().putBoolean("include_pdfs", on).remove(KEY_LAST_DATA_STAMP).apply()

    /** Also keep a PDF of every notebook in the cloud folder (under "PDFs/"). On by default. */
    fun cloudPdfs(c: Context) = prefs(c).getBoolean("cloud_pdfs", true)
    fun setCloudPdfs(c: Context, on: Boolean) = prefs(c).edit().putBoolean("cloud_pdfs", on).apply()

    /** The app's own backup folder, used until you choose one. */
    fun appBackupDir(c: Context): File =
        File(c.getExternalFilesDir(null) ?: c.filesDir, "backups").apply { mkdirs() }

    /** The folder you chose for backups, or null for the app's own folder. */
    fun folderUri(c: Context): Uri? = prefs(c).getString(KEY_FOLDER_URI, null)?.let(Uri::parse)

    /** A readable name for where backups go, e.g. "Documents/OnyxNotes". */
    fun folderLabel(c: Context): String {
        val uri = folderUri(c) ?: return "This app's storage (choose a folder to keep backups somewhere you can see)"
        val id = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return uri.toString()
        // e.g. "primary:Documents/OnyxNotes" → "Documents/OnyxNotes"
        return id.substringAfter(':').ifEmpty { "Internal storage" }
    }

    fun setFolder(c: Context, uri: Uri) {
        folderUri(c)?.let { old -> if (old != uri) release(c, old) }
        runCatching {
            c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        prefs(c).edit().putString(KEY_FOLDER_URI, uri.toString()).remove(KEY_LAST_DATA_STAMP).apply()
    }

    private fun release(c: Context, uri: Uri) = runCatching {
        c.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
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
        val req = PeriodicWorkRequestBuilder<BackupWorker>(intervalHours(c).toLong(), TimeUnit.HOURS).build()
        wm.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /**
     * Called when the user leaves a notebook (or a recording or transcription finishes): a
     * backup on the device a couple of minutes later (debounced). Cloud uploads wait for the
     * scheduled backup (every few hours or daily, as chosen) or "Back up now".
     */
    fun backupSoon(c: Context) {
        if (!isEnabled(c)) return
        val req = OneTimeWorkRequestBuilder<BackupWorker>().setInitialDelay(2, TimeUnit.MINUTES)
            .setInputData(androidx.work.workDataOf(BackupWorker.KEY_CLOUD to false)).build()
        WorkManager.getInstance(c).enqueueUniqueWork(DEBOUNCED_WORK, ExistingWorkPolicy.REPLACE, req)
    }

    /**
     * Makes a dated backup, saves it in the backup folder (keeping the newest [KEEP]) and uploads
     * it to every connected cloud account. Skips the work if nothing changed since the last
     * success (unless [force]); a cloud upload that failed earlier is retried with the same backup.
     * If the chosen folder can't be written (e.g. the SD card was removed), the backup goes to the
     * app's own storage instead and the problem is reported.
     */
    suspend fun runBackup(c: Context, force: Boolean = false, progress: (String) -> Unit = {}, cloud: Boolean = true): Result<String> = withContext(Dispatchers.IO) {
        val p = prefs(c)
        val stamp = dataStamp(c)
        // Device-only runs (after leaving a notebook) don't upload; the next scheduled run does.
        val accounts = if (cloud) CloudSetup.accounts(c).filter { it.isConnected } else emptyList()
        val unchanged = !force && stamp == p.getLong(KEY_LAST_DATA_STAMP, -1L)
        val pdfs = cloudPdfs(c)
        val pendingUploads = accounts.filter { it.uploadedStamp() != stamp || (pdfs && it.pdfStamp() != stamp) }
        if (unchanged && pendingUploads.isEmpty()) return@withContext Result.success("No changes since the last backup")

        val notes = ArrayList<String>()
        try {
            val file: File
            if (unchanged && lastBackupFile(c) != null) {
                file = lastBackupFile(c)!! // only cloud uploads left to do
            } else {
                progress("Making backup…")
                file = makeBackupFile(c)
                var folderProblem = false
                try {
                    val folder = folderUri(c)
                    if (folder != null) {
                        try { copyToFolder(c, folder, file); notes += folderLabel(c) } catch (t: Throwable) {
                            copyToAppDir(c, file); notes += "the app's storage (the backup folder wasn't available)"
                            folderProblem = true
                            p.edit().putString(KEY_LAST_ERROR, "Couldn't write to the backup folder (${t.message}); saved in the app's storage instead").apply()
                        }
                    } else { copyToAppDir(c, file); notes += "the app's storage" }
                } catch (t: Throwable) {
                    p.edit().putString(KEY_LAST_ERROR, "${t.javaClass.simpleName}: ${t.message}").apply()
                    return@withContext Result.failure(t)
                }
                p.edit().putLong(KEY_LAST_OK, System.currentTimeMillis()).putLong(KEY_LAST_DATA_STAMP, stamp).apply()
                if (!folderProblem) p.edit().remove(KEY_LAST_ERROR).apply()
            }

            // Cloud uploads.
            var failed: Throwable? = null
            for (acc in if (unchanged) pendingUploads else accounts) {
                try {
                    if (acc.uploadedStamp() != stamp) {
                        acc.upload(file, file.name) { sent, total -> progress("Uploading to ${acc.displayName}… ${sent * 100 / total.coerceAtLeast(1)}%") }
                        runCatching { acc.prune(KEEP) }
                        acc.setUploadedStamp(stamp)
                    }
                    if (pdfs && acc.pdfStamp() != stamp) {
                        PdfSync.sync(c, acc, progress)
                        acc.setPdfStamp(stamp)
                    }
                    acc.recordResult(null)
                    notes += acc.displayName
                } catch (t: Throwable) {
                    acc.recordResult(t.message ?: t.javaClass.simpleName)
                    failed = t
                }
            }
            val summary = "Backed up to " + notes.joinToString(", ").replace(Regex(", ([^,]*)$"), " and $1")
            if (failed != null) Result.failure(IllegalStateException("$summary, but a cloud upload failed (it will be retried): ${failed.message}", failed))
            else Result.success(summary)
        } catch (t: Throwable) {
            p.edit().putString(KEY_LAST_ERROR, "${t.javaClass.simpleName}: ${t.message}").apply()
            Result.failure(t)
        }
    }

    /** The most recent backup, kept in the cache so a failed upload can be retried later. */
    private fun lastBackupDir(c: Context) = File(c.cacheDir, "last-backup").apply { mkdirs() }
    private fun lastBackupFile(c: Context): File? = lastBackupDir(c).listFiles()?.firstOrNull { it.name.contains(BackupManager.MARKER) }

    private fun makeBackupFile(c: Context): File {
        val dir = lastBackupDir(c)
        val tmp = File(dir, "writing.tmp")
        tmp.outputStream().use { BackupManager.writeBackup(c, it, includePdfs(c)) }
        dir.listFiles()?.filter { it != tmp }?.forEach { it.delete() }
        return File(dir, BackupManager.suggestedFileName()).also { tmp.renameTo(it) }
    }

    private fun copyToAppDir(c: Context, file: File) {
        val dir = appBackupDir(c)
        file.copyTo(File(dir, file.name), overwrite = true)
        dir.listFiles { f -> f.name.contains(BackupManager.MARKER) }
            ?.sortedByDescending { it.lastModified() }?.drop(KEEP)?.forEach { it.delete() }
    }

    private fun copyToFolder(c: Context, folder: Uri, file: File) {
        val dir = DocumentFile.fromTreeUri(c, folder) ?: throw IllegalStateException("folder not available")
        if (!dir.canWrite()) throw IllegalStateException("no permission to write there")
        val doc = dir.createFile(BackupManager.MIME, file.name) ?: throw IllegalStateException("can't create a file there")
        try {
            c.contentResolver.openOutputStream(doc.uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
        } catch (t: Throwable) {
            doc.delete(); throw t
        }
        dir.listFiles().filter { it.isFile && it.name?.contains(BackupManager.MARKER) == true && it.name!!.startsWith("OnyxNotes-backup") }
            .sortedByDescending { it.name } // names carry the date and time, so this is newest first
            .drop(KEEP).forEach { it.delete() }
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
    companion object { const val KEY_CLOUD = "cloud" }

    override suspend fun doWork(): Result {
        val r = AutoBackup.runBackup(applicationContext, cloud = inputData.getBoolean(KEY_CLOUD, true))
        return if (r.isSuccess) Result.success() else if (runAttemptCount < 3) Result.retry() else Result.failure()
    }
}
