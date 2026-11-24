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
import com.onyxnotes.cloud.CloudAccount
import com.onyxnotes.cloud.CloudSetup
import com.onyxnotes.cloud.GoogleDriveAccount
import com.onyxnotes.cloud.OneDriveAccount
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
        work("Backing up to the new folder…") { AutoBackup.runBackup(this, force = true, ::report).getOrThrow() }
    }

    private val pickExportFolder = registerForActivityResult(Pickers.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        work("Exporting PDFs…") {
            val dir = DocumentFile.fromTreeUri(this, uri) ?: error("That folder isn't available")
            "${PdfExporter.writeAllToFolder(this, dir)} PDF(s) exported"
        }
    }

    private val pickRestoreFile = registerForActivityResult(Pickers.GetFile()) { uri ->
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
        b.backupNow.setOnClickListener { work("Backing up…") { AutoBackup.runBackup(this, force = true, ::report).getOrThrow() } }
        b.chooseFolder.text = "Choose backup folder on this device…"

        b.cloudPdfs.isChecked = AutoBackup.cloudPdfs(this)
        b.cloudPdfs.setOnCheckedChangeListener { _, on -> AutoBackup.setCloudPdfs(this, on) }
        b.includePdfs.isChecked = AutoBackup.includePdfs(this)
        b.includePdfs.setOnCheckedChangeListener { _, on -> AutoBackup.setIncludePdfs(this, on) }

        b.restore.setOnClickListener { pickRestoreFile.launch("*/*") }
        b.exportPdfs.setOnClickListener { pickExportFolder.launch(null) }
        updateStatus()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        signingIn?.checkNow() // back from the browser: check the sign-in straight away
    }

    /** The account whose sign-in code screen is open, if any. */
    private var signingIn: CloudAccount? = null

    private fun updateStatus() {
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val last = AutoBackup.lastSuccess(this)
        val (nb, pg, st) = NotesDatabase.get(this).totals()
        b.status.text = buildString {
            append("Library: $nb notebooks · $pg pages · $st strokes\n")
            append("Last automatic backup: ${if (last == 0L) "never" else fmt.format(Date(last))}\n")
            CloudSetup.accounts(this@BackupActivity).filter { it.isConnected }.takeIf { it.isNotEmpty() }?.let { list ->
                append("Uploading automatically to: ${list.joinToString { it.displayName }}\n")
            }
            append("Backup folder: ${AutoBackup.folderLabel(this@BackupActivity)} (newest ${AutoBackup.KEEP} kept)")
            AutoBackup.lastError(this@BackupActivity)?.let { append("\nLast problem: $it") }
        }
        b.interval.text = "Every ${AutoBackup.intervalHours(this)} hours"
        b.interval.isEnabled = AutoBackup.isEnabled(this)

        val drive = Pickers.isInstalled(this, Pickers.DRIVE_PACKAGE)
        val oneDrive = Pickers.isInstalled(this, Pickers.ONEDRIVE_PACKAGE)
        b.toDrive.visibility = if (drive) View.VISIBLE else View.GONE
        b.toOneDrive.visibility = if (oneDrive) View.VISIBLE else View.GONE
        renderCloudAccounts()
        b.cloudNote.text = when {
            drive || oneDrive -> "Opens the app so you can choose the folder and save. " +
                (if (drive && oneDrive) "" else "Install ${if (drive) "OneDrive" else "Google Drive"} from the Play Store to back up there too.")
            else -> "Install Google Drive or OneDrive from the Play Store (and sign in) to back up to the cloud. Until then, backups stay on this device."
        }
    }

    // ------------------------------------------------------------------ automatic cloud backup

    private fun renderCloudAccounts() {
        val box = b.cloudAccounts
        box.removeAllViews()
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        for (acc in CloudSetup.accounts(this)) {
            box.addView(android.widget.TextView(this).apply {
                textSize = 17f; setTextColor(android.graphics.Color.BLACK); setTypeface(typeface, android.graphics.Typeface.BOLD)
                text = acc.displayName; setPadding(0, dp(8), 0, dp(2))
            })
            box.addView(android.widget.TextView(this).apply {
                textSize = 14f; setTextColor(android.graphics.Color.DKGRAY); setPadding(0, 0, 0, dp(6))
                text = when {
                    !acc.isConfigured -> "Not set up yet. You'll need an ID from ${if (acc is GoogleDriveAccount) "Google" else "Microsoft"} (one time; see the steps)."
                    !acc.isConnected -> "Not connected."
                    acc.needsReconnect -> "Connected with older, narrower access. Connect again to choose any OneDrive folder (fixes “Item not found” upload errors)."
                    else -> buildString {
                        append("Connected. Every automatic backup is uploaded to ${acc.folderDescription} (newest ${AutoBackup.KEEP} kept)")
                        append(if (AutoBackup.cloudPdfs(this@BackupActivity)) ", with each notebook as a PDF in “PDFs” and recordings in “Audio”." else ".")
                        append("\nLast upload: ${acc.lastUpload().takeIf { it > 0 }?.let { fmt.format(Date(it)) } ?: "not yet"}")
                        acc.lastError()?.let { append("\nLast problem: $it") }
                    }
                }
            })
            val row = android.widget.LinearLayout(this)
            fun button(label: String, onClick: () -> Unit) = row.addView(android.widget.TextView(this).apply {
                text = label; textSize = 15f; gravity = android.view.Gravity.CENTER
                setTextColor(getColorStateList(com.onyxnotes.R.color.tool_text)); setBackgroundResource(com.onyxnotes.R.drawable.tool_bg)
                setPadding(dp(14), dp(10), dp(14), dp(10)); setOnClickListener { onClick() }
            }, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8); bottomMargin = dp(8) })
            when {
                !acc.isConfigured -> button("Set up ${acc.displayName}…") { setupDialog(acc) }
                !acc.isConnected -> { button("Connect…") { connect(acc) }; button("Change IDs…") { setupDialog(acc) } }
                acc.needsReconnect -> { button("Connect again…") { connect(acc) }; button("Disconnect") { acc.disconnect(); updateStatus() } }
                else -> { button("Upload now") { work("Backing up…") { AutoBackup.runBackup(this, force = true, ::report).getOrThrow() } }
                          button("Choose folder…") { chooseCloudFolder(acc) }
                          button("Disconnect") { acc.disconnect(); updateStatus() } }
            }
            box.addView(row)
        }
    }

    /** One-time entry of the IDs from the user's own Google / Microsoft app registration. */
    private fun setupDialog(acc: CloudAccount) {
        val google = acc is GoogleDriveAccount
        val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        col.addView(android.widget.TextView(this).apply {
            textSize = 14f; setTextColor(android.graphics.Color.DKGRAY)
            text = if (google)
                "In Google Cloud Console: create a project, enable the Google Drive API, set up the consent screen (External, then Publish app), " +
                    "and create an OAuth client of type “TVs and Limited Input devices”. Paste its Client ID and Client secret here.\n\n" +
                    "Step-by-step instructions: README → “Automatic backup to Google Drive and OneDrive”."
            else
                "In the Microsoft Entra admin centre (entra.microsoft.com): App registrations → New registration, " +
                    "“Personal Microsoft accounts only”. Then Authentication → “Allow public client flows” → Yes. " +
                    "Paste the Application (client) ID here.\n\nStep-by-step instructions: README → “Automatic backup to Google Drive and OneDrive”."
        })
        val id = android.widget.EditText(this).apply { hint = if (google) "Client ID (…apps.googleusercontent.com)" else "Application (client) ID"; setSingleLine() }
        val secret = android.widget.EditText(this).apply { hint = "Client secret"; setSingleLine() }
        if (google) {
            id.setText(CloudSetup.googleClientId(this) ?: ""); secret.setText(CloudSetup.googleClientSecret(this) ?: "")
            col.addView(id); col.addView(secret)
        } else { id.setText(CloudSetup.oneDriveClientId(this) ?: ""); col.addView(id) }
        AlertDialog.Builder(this).setTitle("Set up ${acc.displayName}")
            .setView(android.widget.ScrollView(this).apply { addView(col) })
            .setPositiveButton("Save & connect") { _, _ ->
                if (id.text.isBlank() || (google && secret.text.isBlank())) { toast("Please paste the ID${if (google) " and secret" else ""}"); return@setPositiveButton }
                if (google) CloudSetup.setGoogle(this, id.text.toString(), secret.text.toString()) else CloudSetup.setOneDrive(this, id.text.toString())
                acc.disconnect(); updateStatus(); connect(acc)
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Sign-in with a code: show it, let the user enter it on any device, wait for the result. */
    private fun connect(acc: CloudAccount) {
        val waiting = AlertDialog.Builder(this).setMessage("Contacting ${acc.displayName}…").setCancelable(false).show()
        lifecycleScope.launch {
            val code = withContext(Dispatchers.IO) { runCatching { acc.startSignIn() } }
            waiting.dismiss()
            val dc = code.getOrElse { e ->
                AlertDialog.Builder(this@BackupActivity).setTitle("Couldn't start sign-in")
                    .setMessage("${e.message}\n\nCheck the ID${if (acc is GoogleDriveAccount) " and secret" else ""} (Change IDs…) and that the device is online.")
                    .setPositiveButton("OK", null).show()
                return@launch
            }
            val col = android.widget.LinearLayout(this@BackupActivity).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
            col.addView(android.widget.TextView(this@BackupActivity).apply {
                textSize = 15f; setTextColor(android.graphics.Color.BLACK)
                text = "1. On your phone or computer, open:\n${dc.verificationUrl}\n\n2. Sign in to ${acc.displayName} and enter this code:"
            })
            col.addView(android.widget.TextView(this@BackupActivity).apply {
                text = dc.userCode; textSize = 32f; setTextColor(android.graphics.Color.BLACK); setTextIsSelectable(true)
                setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD); setPadding(0, dp(12), 0, dp(12))
            })
            col.addView(android.widget.TextView(this@BackupActivity).apply {
                text = "Open the page on this device instead"; textSize = 15f; setTextColor(getColorStateList(com.onyxnotes.R.color.tool_text))
                setBackgroundResource(com.onyxnotes.R.drawable.tool_bg); setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener {
                    (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("code", dc.userCode))
                    toast("Code copied")
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(dc.verificationUrl))) }
                        .onFailure { toast("No web browser on this device; use your phone instead") }
                }
            })
            col.addView(android.widget.TextView(this@BackupActivity).apply {
                text = "This screen closes by itself once you've signed in."; textSize = 13f; setTextColor(android.graphics.Color.DKGRAY); setPadding(0, dp(12), 0, 0)
            })
            lateinit var dialog: AlertDialog
            signingIn = acc
            val job = launch {
                val r = withContext(Dispatchers.IO) { runCatching { acc.finishSignIn(dc) } }
                signingIn = null
                dialog.dismiss()
                r.onSuccess {
                    toast("${acc.displayName} connected")
                    updateStatus()
                    work("Making the first cloud backup…") { AutoBackup.runBackup(this@BackupActivity, force = true, ::report).getOrThrow() }
                }
                r.onFailure { e ->
                    if (e !is kotlinx.coroutines.CancellationException) AlertDialog.Builder(this@BackupActivity).setTitle("Sign-in didn't complete")
                        .setMessage(e.message).setPositiveButton("OK", null).show()
                }
            }
            dialog = AlertDialog.Builder(this@BackupActivity).setTitle("Connect ${acc.displayName}")
                .setView(android.widget.ScrollView(this@BackupActivity).apply { addView(col) })
                .setNegativeButton("Cancel") { _, _ -> job.cancel() }
                .setCancelable(false).show()
        }
    }

    // ------------------------------------------------------------------ cloud folder choice

    private fun chooseCloudFolder(acc: CloudAccount) {
        when (acc) {
            is OneDriveAccount -> browseOneDrive(acc, emptyList())
            is GoogleDriveAccount -> nameGoogleFolder(acc)
        }
    }

    /** Runs [call] off the main thread with a short "working" message; shows errors. */
    private fun <T> cloudCall(label: String, call: () -> T, then: (T) -> Unit) {
        val d = AlertDialog.Builder(this).setMessage(label).setCancelable(false).show()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching(call) }
            d.dismiss()
            r.onSuccess(then).onFailure { e ->
                updateStatus() // e.g. shows "Connect again…" after a refusal
                AlertDialog.Builder(this@BackupActivity).setTitle("Something went wrong")
                    .setMessage(e.message ?: e.javaClass.simpleName).setPositiveButton("OK", null).show()
            }
        }
    }

    /**
     * OneDrive folder browser. [path] is the list of folders opened so far (empty = top of OneDrive).
     */
    private fun browseOneDrive(acc: OneDriveAccount, path: List<OneDriveAccount.Folder>) {
        cloudCall("Opening OneDrive…", {
            val here = path.lastOrNull()?.id ?: acc.rootId()
            here to acc.listFolders(here)
        }) { (hereId, folders) ->
            val pathLabel = path.joinToString("/") { it.name }
            val items = listOf("➕  New folder here…") + folders.map { "📁  ${it.name}" }
            val dlg = AlertDialog.Builder(this)
                .setTitle(if (path.isEmpty()) "OneDrive" else "OneDrive / $pathLabel")
                .setItems(items.toTypedArray()) { _, w ->
                    if (w == 0) newOneDriveFolder(acc, path, hereId)
                    else browseOneDrive(acc, path + folders[w - 1])
                }
                .setNegativeButton("Cancel", null)
            if (path.isNotEmpty()) {
                dlg.setPositiveButton("Use this folder") { _, _ ->
                    acc.setFolder(hereId, pathLabel); updateStatus()
                    toast("Backups will go to “$pathLabel” in OneDrive")
                }
                dlg.setNeutralButton("Up") { _, _ -> browseOneDrive(acc, path.dropLast(1)) }
            }
            dlg.show()
        }
    }

    private fun newOneDriveFolder(acc: OneDriveAccount, path: List<OneDriveAccount.Folder>, parentId: String) {
        val input = android.widget.EditText(this).apply { setText(OneDriveAccount.DEFAULT_FOLDER); selectAll() }
        AlertDialog.Builder(this).setTitle("New folder").setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { OneDriveAccount.DEFAULT_FOLDER }
                cloudCall("Creating folder…", { acc.createFolder(parentId, name) }) { f -> browseOneDrive(acc, path + f) }
            }
            .setNegativeButton("Cancel") { _, _ -> browseOneDrive(acc, path) }.show()
    }

    private fun nameGoogleFolder(acc: GoogleDriveAccount) {
        val input = android.widget.EditText(this).apply { setText(GoogleDriveAccount.FOLDER_NAME); selectAll() }
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
            addView(android.widget.TextView(this@BackupActivity).apply {
                textSize = 14f; setTextColor(android.graphics.Color.DKGRAY)
                text = "Google only lets OnyxNotes see folders it created itself, so it makes a new folder with this name at the top of your Drive.\n\n" +
                    "To keep backups somewhere else, move the folder in Google Drive afterwards: OnyxNotes keeps uploading to it wherever it is."
            })
            addView(input)
        }
        AlertDialog.Builder(this).setTitle("Google Drive folder").setView(col)
            .setPositiveButton("Create & use") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { GoogleDriveAccount.FOLDER_NAME }
                cloudCall("Creating folder…", { acc.useNewFolder(name) }) { updateStatus(); toast("Backups will go to “$name” in Google Drive") }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun intervalDialog() {
        val hours = intArrayOf(3, 6, 12, 24, 48, 168)
        val labels = arrayOf("Every 3 hours", "Every 6 hours", "Every 12 hours", "Daily", "Every 2 days", "Weekly")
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
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progressSink = { msg -> runOnUiThread { dialog.setMessage(msg) } }
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { block() } }
            progressSink = {}
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            dialog.dismiss()
            updateStatus()
            r.onSuccess { msg -> msg?.let { toast(it) } }
            r.onFailure { e ->
                AlertDialog.Builder(this@BackupActivity).setTitle("Something went wrong")
                    .setMessage(e.message ?: e.javaClass.simpleName).setPositiveButton("OK", null).show()
            }
        }
    }

    /** Receives progress text from the backup running in [work] (throttled for e-ink). */
    private var progressSink: (String) -> Unit = {}
    private var lastProgress = 0L
    private fun report(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastProgress > 800) { lastProgress = now; progressSink(msg) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
