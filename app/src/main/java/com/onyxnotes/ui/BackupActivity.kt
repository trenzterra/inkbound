package com.onyxnotes.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.onyxnotes.backup.AutoBackup
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.databinding.ActivityBackupBinding
import com.onyxnotes.export.PdfExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

class BackupActivity : AppCompatActivity() {

    private lateinit var b: ActivityBackupBinding

    // ---- pickers (system file picker: OneDrive / Google Drive appear here when their apps are installed)

    private val pdfZip = registerForActivityResult(Pickers.CreateDocument("application/zip")) { uri ->
        uri?.let { u -> work("Exporting PDFs…") { contentResolver.openOutputStream(u)!!.use { PdfExporter.writeAllAsZip(this, it) }; "All notebooks exported" } }
    }

    private val pdfFolder = registerForActivityResult(Pickers.OpenDocumentTree()) { uri ->
        uri?.let { u ->
            work("Exporting PDFs…") {
                val dir = DocumentFile.fromTreeUri(this, u) ?: error("Folder not accessible")
                val count = PdfExporter.writeAllToFolder(this, dir)
                "$count PDF(s) exported"
            }
        }
    }

    private val backupFile = registerForActivityResult(Pickers.CreateDocument(BackupManager.MIME)) { uri ->
        uri?.let { u ->
            checkWork("Backing up…") {
                contentResolver.openOutputStream(u, "wt")!!.use { BackupManager.writeBackup(this, it, AutoBackup.includePdfs(this)) }
                // Read the saved file back and check it, so you know it can be restored.
                contentResolver.openInputStream(u)!!.use { BackupManager.check(this, it) }
            }
        }
    }

    private val restoreFile = registerForActivityResult(Pickers.OpenDocument()) { uri ->
        uri?.let { u ->
            AlertDialog.Builder(this).setTitle("Restore from backup?")
                .setMessage("Notebooks in the backup are added. If a notebook exists in both, the newer copy is kept. Nothing else is deleted.")
                .setPositiveButton("Restore") { _, _ ->
                    work("Restoring…") {
                        val r = contentResolver.openInputStream(u)!!.use { BackupManager.restore(this, it) }
                        "Restore complete: ${r.added} added, ${r.updated} updated, ${r.skipped} already up to date"
                    }
                }.setNegativeButton("Cancel", null).show()
        }
    }

    private val checkFile = registerForActivityResult(Pickers.OpenDocument()) { uri ->
        uri?.let { u -> checkWork("Checking backup…") { contentResolver.openInputStream(u)!!.use { BackupManager.check(this, it) } } }
    }

    /** Runs [block] with a progress message and shows the backup check's findings. */
    private fun checkWork(label: String, block: suspend () -> BackupManager.CheckResult) {
        val dialog = AlertDialog.Builder(this).setMessage(label).setCancelable(false).show()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { block() } }
            dialog.dismiss()
            updateStatus()
            r.onSuccess { c ->
                AlertDialog.Builder(this@BackupActivity)
                    .setTitle(if (c.ok) "Backup checked ✓" else "Problems found in this backup")
                    .setMessage(c.summary()).setPositiveButton("OK", null).show()
            }
            r.onFailure { e ->
                AlertDialog.Builder(this@BackupActivity).setTitle("Something went wrong")
                    .setMessage(e.message ?: e.javaClass.simpleName).setPositiveButton("OK", null).show()
            }
        }
    }

    // ---- OneDrive: upload once through OneDrive's own screen, then link that existing file.

    private val oneDriveUpload = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        AlertDialog.Builder(this).setTitle("Step 2 of 2: link the uploaded file")
            .setMessage("When OneDrive has finished uploading, tap Continue. In the file picker, tap ☰ (top left), " +
                "open OneDrive and choose “${AutoBackup.FOLDER_FILE_NAME}” in the folder you uploaded it to.\n\n" +
                "OnyxNotes will then update that file with every automatic backup.")
            .setPositiveButton("Continue") { _, _ -> linkExisting.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
            .setNegativeButton("Cancel", null).show()
    }

    private val linkExisting = registerForActivityResult(Pickers.OpenDocumentForWriting()) { uri ->
        uri ?: return@registerForActivityResult
        val name = displayName(uri)
        AutoBackup.setCloudTarget(this, uri, name)
        checkWork("Linking “${name ?: "file"}”…") {
            // Prove it works now: write a fresh backup into the file and read it back.
            val r = AutoBackup.runBackup(this, force = true)
            if (r.isFailure) {
                AutoBackup.clearCloudTarget(this)
                throw IllegalStateException(
                    "This storage app didn't let OnyxNotes update the file, so automatic cloud backup can't use it. " +
                        "You can still use “Upload backup to OneDrive…” any time, or a backup folder with a sync app.\n\n" +
                        "(${r.exceptionOrNull()?.message})"
                )
            }
            contentResolver.openInputStream(uri)!!.use { BackupManager.check(this, it) }
        }
    }

    private val backupFolder = registerForActivityResult(Pickers.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        AutoBackup.setFolderTarget(this, uri)
        work("Backing up into the folder…") { AutoBackup.runBackup(this, force = true).getOrThrow() }
    }

    /** Step 1 of the OneDrive set-up: a backup under a fixed name, handed to OneDrive's upload screen. */
    private fun setUpOneDrive() {
        AlertDialog.Builder(this).setTitle("Step 1 of 2: upload to OneDrive")
            .setMessage("OneDrive can't be chosen when an app saves a new file (that's how the OneDrive app works on every Android device), " +
                "but it can be chosen for a file that's already there.\n\nOneDrive will now open with a backup called " +
                "“${AutoBackup.FOLDER_FILE_NAME}”. Pick a folder (for example a new “OnyxNotes” folder) and upload it.")
            .setPositiveButton("Open OneDrive") { _, _ ->
                work("Preparing backup…") {
                    val dir = File(cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                    val f = File(dir, AutoBackup.FOLDER_FILE_NAME)
                    f.outputStream().use { BackupManager.writeBackup(this, it, AutoBackup.includePdfs(this)) }
                    val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
                    withContext(Dispatchers.Main) {
                        oneDriveUpload.launch(Intent(Intent.ACTION_SEND).apply {
                            type = BackupManager.MIME
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = android.content.ClipData.newRawUri(f.name, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            setPackage(Pickers.ONEDRIVE_PACKAGE)
                        })
                    }
                    null
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private val cloudTarget = registerForActivityResult(Pickers.CreateDocument(BackupManager.MIME)) { uri ->
        uri ?: return@registerForActivityResult
        AutoBackup.setCloudTarget(this, uri, displayName(uri))
        work("Backing up to cloud…") { AutoBackup.runBackup(this, force = true).getOrThrow() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityBackupBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.back.setOnClickListener { finish() }

        b.exportPdfZip.setOnClickListener { pdfZip.launch("OnyxNotes-PDFs-${today()}.zip") }
        b.exportPdfFolder.setOnClickListener { pdfFolder.launch(null) }
        b.backupToFile.setOnClickListener { backupFile.launch(BackupManager.suggestedFileName()) }
        b.shareBackup.setOnClickListener { shareBackup(null) }
        b.uploadDrive.setOnClickListener { shareBackup(Pickers.DRIVE_PACKAGE) }
        b.uploadOneDrive.setOnClickListener { shareBackup(Pickers.ONEDRIVE_PACKAGE) }
        b.cloudHelp.setOnClickListener { cloudDiagnosis() }
        b.setupOneDrive.setOnClickListener { setUpOneDrive() }
        b.linkExisting.setOnClickListener { linkExisting.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
        b.chooseFolder.setOnClickListener { backupFolder.launch(null) }
        b.stopFolder.setOnClickListener { AutoBackup.clearFolderTarget(this); updateStatus() }
        b.includePdfs.isChecked = AutoBackup.includePdfs(this)
        b.includePdfs.setOnCheckedChangeListener { _, on -> AutoBackup.setIncludePdfs(this, on) }
        b.restore.setOnClickListener { restoreFile.launch(arrayOf("*/*")) }
        b.checkBackup.setOnClickListener { checkFile.launch(arrayOf("*/*")) }

        b.autoEnabled.isChecked = AutoBackup.isEnabled(this)
        b.autoEnabled.setOnCheckedChangeListener { _, on -> AutoBackup.setEnabled(this, on); updateStatus() }
        b.interval.setOnClickListener { intervalDialog() }
        b.chooseCloud.setOnClickListener { cloudTarget.launch("OnyxNotes-autobackup.${BackupManager.EXTENSION}") }
        b.stopCloud.setOnClickListener { AutoBackup.clearCloudTarget(this); updateStatus() }
        b.backupNow.setOnClickListener { work("Backing up…") { AutoBackup.runBackup(this, force = true).getOrThrow() } }
        updateStatus()
    }

    private fun updateStatus() {
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val last = AutoBackup.lastSuccess(this)
        val cloud = AutoBackup.cloudName(this) ?: AutoBackup.cloudUri(this)?.lastPathSegment
        val (nb, pg, st) = NotesDatabase.get(this).totals()
        b.status.text = buildString {
            append("Library: $nb notebooks · $pg pages · $st strokes\n")
            append("Last backup: ${if (last == 0L) "never" else fmt.format(Date(last))}\n")
            AutoBackup.lastError(this@BackupActivity)?.let { append("Last error: $it\n") }
            append("Cloud file: ${cloud ?: "not set"}\n")
            append("Backup folder: ${AutoBackup.folderUri(this@BackupActivity)?.let { android.net.Uri.decode(it.lastPathSegment ?: "") } ?: "not set"}\n")
            append("Local copies (last ${AutoBackup.LOCAL_KEEP}): ${AutoBackup.localBackupDir(this@BackupActivity).absolutePath}")
        }
        b.interval.text = "Every ${AutoBackup.intervalHours(this)} hours"
        b.interval.isEnabled = AutoBackup.isEnabled(this)
        b.stopCloud.isEnabled = AutoBackup.cloudUri(this) != null
        b.uploadDrive.visibility = if (Pickers.isInstalled(this, Pickers.DRIVE_PACKAGE)) android.view.View.VISIBLE else android.view.View.GONE
        val oneDrive = Pickers.isInstalled(this, Pickers.ONEDRIVE_PACKAGE)
        b.uploadOneDrive.visibility = if (oneDrive) android.view.View.VISIBLE else android.view.View.GONE
        b.setupOneDrive.visibility = if (oneDrive) android.view.View.VISIBLE else android.view.View.GONE
        b.stopFolder.isEnabled = AutoBackup.folderUri(this) != null
    }

    /** Explains, for this device, why Drive / OneDrive may not appear in the file picker. */
    private fun cloudDiagnosis() {
        val providers = Pickers.storageProviders(this)
        fun line(name: String, pkg: String): String {
            if (pkg == Pickers.ONEDRIVE_PACKAGE && Pickers.isInstalled(this, pkg)) {
                return "• OneDrive is installed. Its app never appears when another app saves a NEW file (on every Android device), " +
                    "only when opening an existing one. Use “Set up automatic OneDrive backup” — it uploads once through OneDrive, " +
                    "then links that file."
            }
            val installed = Pickers.isInstalled(this, pkg)
            val provides = providers.any { it.second == pkg }
            return when {
                !installed -> "✗ $name app is not installed. Install it from the Play Store (Settings → Apps → enable Google Play on Boox) and sign in."
                !provides -> "• $name app is installed but isn't offering storage to other apps yet. Open it once and sign in, then try again."
                else -> "✓ $name is available. In the file picker tap ☰ (top left) and choose “$name”."
            }
        }
        val picker = Pickers.defaultPickerIfNotStandard(this)
        val msg = buildString {
            append(line("Google Drive", Pickers.DRIVE_PACKAGE)).append("\n\n")
            append(line("OneDrive", Pickers.ONEDRIVE_PACKAGE)).append("\n\n")
            append(when (picker) {
                null -> "✓ This device has Android's standard file picker, which OnyxNotes now always uses. Cloud storage is listed in its ☰ menu."
                "none" -> "✗ This device has no file picker that can save to other apps. Use “Upload backup to Google Drive / OneDrive” instead."
                else -> "✗ This device only has its own file picker (“$picker”), which may show local storage only. Use “Upload backup to Google Drive / OneDrive” instead; automatic cloud backup needs a picker that lists the cloud app."
            })
            append("\n\nStorage the picker can show: ").append(providers.joinToString { it.first }.ifEmpty { "none found" })
        }
        AlertDialog.Builder(this).setTitle("Google Drive & OneDrive").setMessage(msg).setPositiveButton("OK", null).show()
    }

    private fun intervalDialog() {
        val hours = intArrayOf(6, 12, 24, 48, 168)
        val labels = arrayOf("Every 6 hours", "Every 12 hours", "Daily", "Every 2 days", "Weekly")
        AlertDialog.Builder(this).setTitle("Automatic backup")
            .setSingleChoiceItems(labels, hours.indexOf(AutoBackup.intervalHours(this))) { d, w ->
                AutoBackup.setEnabled(this, true, hours[w]); b.autoEnabled.isChecked = true
                d.dismiss(); updateStatus()
            }.show()
    }

    /**
     * Writes a backup to the cache and hands it to another app. With [targetPackage] (Google Drive or
     * OneDrive) it goes straight to that app's upload screen — no file picker involved.
     */
    private fun shareBackup(targetPackage: String?) {
        work("Preparing backup…") {
            val dir = File(cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val f = File(dir, BackupManager.suggestedFileName())
            f.outputStream().use { BackupManager.writeBackup(this, it, AutoBackup.includePdfs(this)) }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = BackupManager.MIME
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                putExtra(Intent.EXTRA_TITLE, f.name)
                clipData = android.content.ClipData.newRawUri(f.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            withContext(Dispatchers.Main) {
                if (targetPackage != null) {
                    try {
                        startActivity(Intent(send).setPackage(targetPackage))
                    } catch (e: android.content.ActivityNotFoundException) {
                        startActivity(Intent.createChooser(send, "Send backup to…"))
                    }
                } else startActivity(Intent.createChooser(send, "Send backup to…"))
            }
            null
        }
    }

    private fun work(label: String, block: suspend () -> String?) {
        val dialog = AlertDialog.Builder(this).setMessage(label).setCancelable(false).show()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { block() } }
            dialog.dismiss()
            updateStatus()
            r.onSuccess { msg -> msg?.let { toast(it) } }
            r.onFailure { e ->
                AlertDialog.Builder(this@BackupActivity).setTitle("Something went wrong")
                    .setMessage(e.message ?: e.javaClass.simpleName).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()?.let { name ->
        val auth = uri.authority.orEmpty()
        val where = when {
            auth.contains("skydrive") || auth.contains("onedrive") -> "OneDrive"
            auth.contains("google.android.apps.docs") -> "Google Drive"
            else -> null
        }
        if (where != null) "$name ($where)" else name
    }

    private fun today() = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(Date())
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
