package com.onyxnotes.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.view.View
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

/**
 * Backup & export, kept simple:
 *  * Back up to Google Drive / OneDrive — opens that app so you pick the folder there.
 *  * Automatic backups go to a folder you choose on this device.
 *  * Restore, and export every notebook as PDFs to a folder.
 */
class BackupActivity : AppCompatActivity() {

    private lateinit var b: ActivityBackupBinding

    private val pickBackupFolder = registerForActivityResult(Pickers.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        AutoBackup.setFolder(this, uri)
        updateStatus()
        work("Backing up to the new folder…") { AutoBackup.runBackup(this, force = true).getOrThrow() }
    }

    private val pickExportFolder = registerForActivityResult(Pickers.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        work("Exporting PDFs…") {
            val dir = DocumentFile.fromTreeUri(this, uri) ?: error("That folder isn't available")
            "${PdfExporter.writeAllToFolder(this, dir)} PDF(s) exported"
        }
    }

    private val pickRestoreFile = registerForActivityResult(Pickers.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        AlertDialog.Builder(this).setTitle("Restore from this backup?")
            .setMessage("Notebooks in the backup are added. If a notebook exists in both, the newer copy is kept. Nothing else is deleted.")
            .setPositiveButton("Restore") { _, _ ->
                work("Restoring…") {
                    val r = contentResolver.openInputStream(uri)!!.use { BackupManager.restore(this, it) }
                    "Restore complete: ${r.added} added, ${r.updated} updated, ${r.skipped} already up to date"
                }
            }.setNegativeButton("Cancel", null).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityBackupBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.back.setOnClickListener { finish() }

        b.toDrive.setOnClickListener { sendBackupTo(Pickers.DRIVE_PACKAGE, "Google Drive") }
        b.toOneDrive.setOnClickListener { sendBackupTo(Pickers.ONEDRIVE_PACKAGE, "OneDrive") }

        b.autoEnabled.isChecked = AutoBackup.isEnabled(this)
        b.autoEnabled.setOnCheckedChangeListener { _, on -> AutoBackup.setEnabled(this, on); updateStatus() }
        b.interval.setOnClickListener { intervalDialog() }
        b.chooseFolder.setOnClickListener { pickBackupFolder.launch(null) }
        b.backupNow.setOnClickListener { work("Backing up…") { AutoBackup.runBackup(this, force = true).getOrThrow() } }

        b.includePdfs.isChecked = AutoBackup.includePdfs(this)
        b.includePdfs.setOnCheckedChangeListener { _, on -> AutoBackup.setIncludePdfs(this, on) }

        b.restore.setOnClickListener { pickRestoreFile.launch(arrayOf("*/*")) }
        b.exportPdfs.setOnClickListener { pickExportFolder.launch(null) }
        updateStatus()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val last = AutoBackup.lastSuccess(this)
        val (nb, pg, st) = NotesDatabase.get(this).totals()
        b.status.text = buildString {
            append("Library: $nb notebooks · $pg pages · $st strokes\n")
            append("Last automatic backup: ${if (last == 0L) "never" else fmt.format(Date(last))}\n")
            append("Backup folder: ${AutoBackup.folderLabel(this@BackupActivity)} (newest ${AutoBackup.KEEP} kept)")
            AutoBackup.lastError(this@BackupActivity)?.let { append("\nLast problem: $it") }
        }
        b.interval.text = "Every ${AutoBackup.intervalHours(this)} hours"
        b.interval.isEnabled = AutoBackup.isEnabled(this)

        val drive = Pickers.isInstalled(this, Pickers.DRIVE_PACKAGE)
        val oneDrive = Pickers.isInstalled(this, Pickers.ONEDRIVE_PACKAGE)
        b.toDrive.visibility = if (drive) View.VISIBLE else View.GONE
        b.toOneDrive.visibility = if (oneDrive) View.VISIBLE else View.GONE
        b.cloudNote.text = when {
            drive || oneDrive -> "Opens the app so you can choose the folder and save. " +
                (if (drive && oneDrive) "" else "Install ${if (drive) "OneDrive" else "Google Drive"} from the Play Store to back up there too.")
            else -> "Install Google Drive or OneDrive from the Play Store (and sign in) to back up to the cloud. Until then, backups stay on this device."
        }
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

    /** Makes a backup and opens Google Drive / OneDrive with it, where you pick the folder and save. */
    private fun sendBackupTo(pkg: String, appName: String) {
        work("Preparing backup…") {
            val dir = File(cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val f = File(dir, BackupManager.suggestedFileName())
            f.outputStream().use { BackupManager.writeBackup(this, it, AutoBackup.includePdfs(this)) }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            withContext(Dispatchers.Main) {
                try {
                    startActivity(Intent(Intent.ACTION_SEND).apply {
                        type = BackupManager.MIME
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TITLE, f.name)
                        clipData = ClipData.newRawUri(f.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        setPackage(pkg)
                    })
                } catch (e: ActivityNotFoundException) {
                    toast("$appName isn't available on this device")
                }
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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
