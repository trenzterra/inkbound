package com.onyxnotes.transcriber

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.onyxnotes.transcribe.Transcript
import com.onyxnotes.transcriber.databinding.ActivityMainBinding
import com.onyxnotes.transcriber.databinding.DialogOptionsBinding
import com.onyxnotes.transcriber.databinding.ItemJobBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** The list of transcripts, and where you pick (or share in) a file to transcribe. */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val adapter = JobAdapter()
    private val onChange: () -> Unit = { refresh() }

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { import(it) } }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        JobStore.init(this)
        if (!TranscribeService.running) {
            JobStore.markInterrupted()
            if (JobStore.nextWaiting() != null) TranscribeService.start(this)
        }

        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter
        b.add.setOnClickListener { pick.launch(arrayOf("audio/*", "video/*", "application/ogg")) }
        b.toolbar.menu.add("Free up space…").setOnMenuItemClickListener { freeSpace(); true }
        b.toolbar.menu.add("About").setOnMenuItemClickListener { about(); true }
        if (savedInstanceState == null) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onStart() {
        super.onStart()
        JobStore.addListener(onChange)
        refresh()
    }

    override fun onStop() {
        JobStore.removeListener(onChange)
        super.onStop()
    }

    private fun refresh() {
        val jobs = JobStore.all()
        adapter.submit(jobs)
        b.empty.visibility = if (jobs.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun handleShare(i: Intent?) {
        val uri: Uri? = when (i?.action) {
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                                  else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW -> i.data
            else -> null
        }
        if (uri != null) import(uri)
    }

    // ---------------------------------------------------------------- adding a file

    /** Copies the file into the app (so it stays available), checks it has audio, then asks how to transcribe it. */
    private fun import(uri: Uri) {
        val dialog = MaterialAlertDialogBuilder(this).setMessage("Getting the file ready…").setCancelable(false).show()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { copyIn(uri) } }
            dialog.dismiss()
            result.fold(
                onSuccess = { (id, name, ext, duration) -> askOptions(id, name, ext, duration) },
                onFailure = { e ->
                    MaterialAlertDialogBuilder(this@MainActivity).setTitle("Can't transcribe this file")
                        .setMessage(e.message ?: "It couldn't be read.").setPositiveButton("OK", null).show()
                },
            )
        }
    }

    private data class Imported(val id: String, val name: String, val ext: String, val durationMs: Long)

    private fun copyIn(uri: Uri): Imported {
        var name = "Recording"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { name = it }
        }
        if (name == "Recording") uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { name = it }
        val ext = name.substringAfterLast('.', "").lowercase().takeIf { it.length in 1..5 && it.all(Char::isLetterOrDigit) }
            ?: contentResolver.getType(uri)?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) } ?: "audio"
        val id = UUID.randomUUID().toString()
        val dir = JobStore.dir(id).apply { mkdirs() }
        val dest = File(dir, "audio.$ext")
        try {
            (contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("The file couldn't be opened.")).use { input ->
                dest.outputStream().use { input.copyTo(it, 1 shl 20) }
            }
            if (!hasAudio(dest)) throw IllegalArgumentException("There's no audio this phone can play in this file.")
            val duration = durationOf(dest)
            if (duration <= 0) throw IllegalArgumentException("The recording seems to be empty.")
            return Imported(id, name.substringBeforeLast('.').ifBlank { name }, ext, duration)
        } catch (e: Throwable) {
            dir.deleteRecursively(); throw e
        }
    }

    private fun hasAudio(f: File): Boolean = runCatching {
        val x = MediaExtractor()
        try { x.setDataSource(f.path); (0 until x.trackCount).any { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } }
        finally { x.release() }
    }.getOrDefault(false)

    private fun durationOf(f: File): Long = runCatching {
        val r = MediaMetadataRetriever()
        try { r.setDataSource(f.path); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0 } finally { r.release() }
    }.getOrDefault(0L).takeIf { it > 0 } ?: runCatching {
        val x = MediaExtractor()
        try {
            x.setDataSource(f.path)
            (0 until x.trackCount).map { x.getTrackFormat(it) }.first { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                .getLong(MediaFormat.KEY_DURATION) / 1000
        } finally { x.release() }
    }.getOrDefault(0L)

    private fun askOptions(id: String, name: String, ext: String, durationMs: Long) {
        val p = prefs(this)
        val d = DialogOptionsBinding.inflate(layoutInflater)
        val speakerChoices = listOf("Don't label speakers", "Work out how many") + (2..10).map { "$it people" }
        d.speakers.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, speakerChoices)
        val savedSpeakers = p.getInt("speakers", SpeakerCount.AUTO)
        d.speakers.setSelection(when (savedSpeakers) { SpeakerCount.OFF -> 0; SpeakerCount.AUTO -> 1; else -> (savedSpeakers).coerceIn(2, 10) })
        val savedModel = runCatching { SpeechModel.valueOf(p.getString("model", null)!!) }.getOrDefault(SpeechModel.ACCURATE)
        val buttons = SpeechModel.entries.map { m ->
            RadioButton(this).apply {
                this.id = View.generateViewId()
                val have = if (Models.isInstalled(this@MainActivity, m.model)) " · downloaded" else ""
                text = "${m.label}  (${m.model.approxMb} MB$have)\n${m.description}"
                setPadding(paddingLeft, 12, paddingRight, 12)
                d.models.addView(this)
                isChecked = m == savedModel
            }
        }
        fun chosenSpeakers() = when (val pos = d.speakers.selectedItemPosition) { 0 -> SpeakerCount.OFF; 1 -> SpeakerCount.AUTO; else -> pos }
        fun chosenModel() = SpeechModel.entries[buttons.indexOfFirst { it.isChecked }.coerceAtLeast(0)]
        fun updateNote() {
            val need = buildList {
                add(chosenModel().model)
                if (chosenSpeakers() != SpeakerCount.OFF) addAll(SpeakerModels.ALL)
            }.filter { !Models.isInstalled(this, it) }
            d.downloadNote.text = if (need.isEmpty()) "Everything needed is already on this phone."
                else "The first time, ${need.sumOf { it.bytes } / 1_000_000} MB of models download (Wi-Fi recommended). After that it works offline."
        }
        d.models.setOnCheckedChangeListener { _, _ -> updateNote() }
        d.speakers.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, idl: Long) = updateNote()
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        updateNote()
        var started = false
        MaterialAlertDialogBuilder(this)
            .setTitle("Transcribe “$name” (${Transcript.time(durationMs)})")
            .setView(d.root)
            .setPositiveButton("Start") { _, _ ->
                started = true
                val model = chosenModel(); val speakers = chosenSpeakers()
                p.edit().putString("model", model.name).putInt("speakers", speakers).apply()
                JobStore.save(Job(id, name, System.currentTimeMillis(), ext, durationMs, model, speakers))
                askForNotifications()
                TranscribeService.start(this)
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { if (!started) JobStore.dir(id).deleteRecursively() }
            .show()
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // ---------------------------------------------------------------- menu

    private fun freeSpace() {
        val mb = Models.installedBytes(this) / 1_000_000
        if (TranscribeService.running) {
            Toast.makeText(this, "Wait until transcription has finished.", Toast.LENGTH_SHORT).show(); return
        }
        MaterialAlertDialogBuilder(this).setTitle("Free up space")
            .setMessage("The downloaded models use $mb MB. Remove them? They download again when they're next needed.\n\nTranscripts and recordings are kept.")
            .setPositiveButton("Remove") { _, _ -> Models.dir(this).deleteRecursively() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun about() {
        MaterialAlertDialogBuilder(this).setTitle("Transcriber")
            .setMessage("Transcribes English recordings on this phone with Whisper (whisper.cpp), and tells speakers apart " +
                "with pyannote segmentation 3.0 and a 3D-Speaker CAM++ voice model (run with ONNX Runtime).\n\n" +
                "Your audio and transcripts never leave the phone. The internet is only used to download the models once, " +
                "from Hugging Face.")
            .setPositiveButton("OK", null).show()
    }

    // ---------------------------------------------------------------- list

    private inner class JobAdapter : RecyclerView.Adapter<JobAdapter.H>() {
        private var items: List<Job> = emptyList()

        fun submit(list: List<Job>) { items = list; notifyDataSetChanged() }

        inner class H(val v: ItemJobBinding) : RecyclerView.ViewHolder(v.root)

        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = H(ItemJobBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: H, position: Int) {
            val j = items[position]
            val c = h.v.root.context
            h.v.name.text = j.name
            val speakers = when (j.speakers) {
                SpeakerCount.OFF -> null
                SpeakerCount.AUTO -> if (j.turns != null) "${Speakers.present(j).size} speakers" else "speakers"
                else -> "${j.speakers} speakers"
            }
            h.v.details.text = listOfNotNull(
                DateUtils.formatDateTime(c, j.createdAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH),
                Transcript.time(j.durationMs), j.model.label, speakers,
            ).joinToString(" · ")
            h.v.progress.visibility = if (j.state.active) View.VISIBLE else View.GONE
            h.v.progress.isIndeterminate = j.state == JobState.WAITING
            if (j.state == JobState.WORKING) h.v.progress.setProgressCompat(j.progress, true)
            h.v.status.text = when (j.state) {
                JobState.WAITING -> "Waiting to start…"
                JobState.WORKING -> "${j.status.ifBlank { "Working" }}… ${j.progress}%"
                JobState.DONE -> j.lines.firstOrNull()?.text?.let { "“${it.take(120)}”" } ?: "Nothing was said in this recording."
                JobState.STOPPED -> if (j.transcriptDone) "Stopped before finding the speakers." else "Stopped at ${Transcript.time(j.uptoMs)}."
                JobState.FAILED -> "Didn't finish: ${j.error}"
            }
            h.v.action.text = when (j.state) {
                JobState.WAITING, JobState.WORKING -> "Stop"
                JobState.DONE -> "Open"
                JobState.STOPPED -> "Continue"
                JobState.FAILED -> "Try again"
            }
            h.v.action.setOnClickListener {
                when (j.state) {
                    JobState.WAITING, JobState.WORKING -> JobStore.update(j.id) { it.copy(state = JobState.STOPPED, status = "") }
                    JobState.DONE -> open(j)
                    JobState.STOPPED, JobState.FAILED -> {
                        JobStore.update(j.id) { it.copy(state = JobState.WAITING, error = null) }
                        TranscribeService.start(c)
                    }
                }
            }
            h.v.root.setOnClickListener { open(j) }
            h.v.more.setOnClickListener { v ->
                PopupMenu(c, v).apply {
                    menu.add("Rename").setOnMenuItemClickListener { rename(j); true }
                    menu.add("Delete").setOnMenuItemClickListener { confirmDelete(c, j) { }; true }
                }.show()
            }
        }
    }

    private fun open(j: Job) = startActivity(TranscriptActivity.intent(this, j.id))

    private fun rename(j: Job) {
        val e = EditText(this).apply { setText(j.name); setSelection(text.length) }
        val box = FrameLayout(this).apply { setPadding(56, 16, 56, 0); addView(e) }
        MaterialAlertDialogBuilder(this).setTitle("Rename").setView(box)
            .setPositiveButton("OK") { _, _ -> e.text.toString().trim().takeIf { it.isNotEmpty() }?.let { n -> JobStore.update(j.id) { it.copy(name = n) } } }
            .setNegativeButton("Cancel", null).show()
    }

    companion object {
        fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

        fun confirmDelete(c: Context, j: Job, after: () -> Unit) {
            MaterialAlertDialogBuilder(c).setTitle("Delete “${j.name}”?")
                .setMessage("The transcript and this app's copy of the recording are deleted. The original file isn't touched.")
                .setPositiveButton("Delete") { _, _ -> JobStore.delete(j.id); after() }
                .setNegativeButton("Cancel", null).show()
        }
    }
}
