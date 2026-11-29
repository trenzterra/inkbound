package com.onyxnotes.transcriber

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.onyxnotes.transcribe.Transcript
import com.onyxnotes.transcriber.databinding.ActivityTranscriptBinding
import com.onyxnotes.transcriber.databinding.ItemBlockBinding
import java.io.File

/** One transcript: read it, tap a part to hear it, name the speakers, share or save it. */
class TranscriptActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_ID = "job"
        fun intent(c: Context, id: String) = Intent(c, TranscriptActivity::class.java).putExtra(EXTRA_ID, id)

        /** Speaker colours, readable on light and dark backgrounds. */
        private val COLOURS = intArrayOf(
            0xFF3D5AFE.toInt(), 0xFFE65100.toInt(), 0xFF2E7D32.toInt(), 0xFFAD1457.toInt(), 0xFF00838F.toInt(),
            0xFF6A1B9A.toInt(), 0xFF8D6E00.toInt(), 0xFF5D4037.toInt(), 0xFFC62828.toInt(), 0xFF455A64.toInt(),
        )
    }

    private lateinit var b: ActivityTranscriptBinding
    private lateinit var id: String
    private var job: Job? = null
    private var blocks: List<Block> = emptyList()
    private val adapter = BlockAdapter()
    private val onChange: () -> Unit = { load() }

    private var player: MediaPlayer? = null
    private val ticker = Handler(Looper.getMainLooper())
    private var playingBlock = -1
    private var dragging = false

    private val saveText = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val j = job ?: return@registerForActivityResult
        if (uri != null) runCatching {
            contentResolver.openOutputStream(uri)!!.use { it.write(Speakers.plainText(j).toByteArray()) }
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        }.onFailure { Toast.makeText(this, "Couldn't save: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityTranscriptBinding.inflate(layoutInflater)
        setContentView(b.root)
        JobStore.init(this)
        id = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        b.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        b.toolbar.setNavigationOnClickListener { finish() }
        b.toolbar.inflateMenu(R.menu.transcript)
        b.toolbar.setOnMenuItemClickListener { item ->
            val j = job ?: return@setOnMenuItemClickListener false
            when (item.itemId) {
                R.id.share -> share(j)
                R.id.copy -> copy(Speakers.plainText(j))
                R.id.names -> nameSpeakers(j)
                R.id.recount -> recount(j)
                R.id.save -> saveText.launch("${j.name}.txt")
                R.id.delete -> MainActivity.confirmDelete(this, j) { finish() }
            }
            true
        }
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter
        b.working.setOnClickListener {
            val j = job ?: return@setOnClickListener
            if (j.state == JobState.STOPPED || j.state == JobState.FAILED) {
                JobStore.update(j.id) { it.copy(state = JobState.WAITING, error = null) }
                TranscribeService.start(this)
            }
        }
        b.play.setOnClickListener { togglePlay() }
        b.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) showTime(p.toLong()) }
            override fun onStartTrackingTouch(s: SeekBar?) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar?) { dragging = false; seekTo(b.seek.progress.toLong(), play = false) }
        })
    }

    override fun onStart() {
        super.onStart()
        JobStore.addListener(onChange)
        load()
    }

    override fun onStop() {
        JobStore.removeListener(onChange)
        player?.pause(); updatePlayer()
        super.onStop()
    }

    override fun onDestroy() {
        ticker.removeCallbacksAndMessages(null)
        player?.release(); player = null
        super.onDestroy()
    }

    private fun load() {
        val j = JobStore.get(id) ?: run { finish(); return }
        job = j
        b.toolbar.title = j.name
        b.toolbar.subtitle = listOfNotNull(Transcript.time(j.durationMs),
            Speakers.present(j).size.takeIf { it > 0 }?.let { if (it == 1) "1 speaker" else "$it speakers" }).joinToString(" · ")
        blocks = Speakers.blocks(j.lines, j.lineSpeakers())
        adapter.notifyDataSetChanged()
        b.toolbar.menu.findItem(R.id.names)?.isVisible = j.turns != null
        b.toolbar.menu.findItem(R.id.recount)?.isVisible = j.transcriptDone && !j.state.active
        b.working.visibility = if (j.state == JobState.DONE) View.GONE else View.VISIBLE
        b.workingProgress.visibility = if (j.state.active) View.VISIBLE else View.GONE
        b.workingProgress.isIndeterminate = j.state == JobState.WAITING
        if (j.state == JobState.WORKING) b.workingProgress.setProgressCompat(j.progress, true)
        b.workingText.text = when (j.state) {
            JobState.WAITING -> "Waiting to start…"
            JobState.WORKING -> "${j.status.ifBlank { "Working" }}… ${j.progress}%" +
                if (j.status.startsWith("Finding")) "\nSpeaker names appear when this is done." else ""
            JobState.STOPPED -> "Stopped. Tap here to continue."
            JobState.FAILED -> "Didn't finish: ${j.error}\nTap here to try again."
            JobState.DONE -> ""
        }
        if (player == null) b.seek.max = j.durationMs.toInt()
        showTime(player?.currentPosition?.toLong() ?: 0)
    }

    // ---------------------------------------------------------------- playing

    private fun ensurePlayer(): MediaPlayer? {
        player?.let { return it }
        val j = job ?: return null
        return runCatching {
            MediaPlayer().apply {
                setDataSource(JobStore.audio(j).path)
                prepare()
                setOnCompletionListener { updatePlayer() }
                b.seek.max = duration
            }
        }.onFailure { Toast.makeText(this, "Can't play this recording: ${it.message}", Toast.LENGTH_LONG).show() }
            .getOrNull()?.also { player = it }
    }

    private fun togglePlay() {
        val p = ensurePlayer() ?: return
        if (p.isPlaying) p.pause() else p.start()
        updatePlayer()
    }

    private fun seekTo(ms: Long, play: Boolean) {
        val p = ensurePlayer() ?: return
        p.seekTo(ms.toInt())
        if (play && !p.isPlaying) p.start()
        updatePlayer()
    }

    private fun updatePlayer() {
        val p = player
        val playing = p?.isPlaying == true
        b.play.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        b.play.contentDescription = if (playing) "Pause" else "Play"
        val pos = p?.currentPosition?.toLong() ?: 0
        if (!dragging) { b.seek.progress = pos.toInt(); showTime(pos) }
        val now = if (p == null) -1 else blocks.indexOfLast { it.startMs <= pos }.takeIf { it >= 0 && pos <= blocks[it].endMs + 1500 } ?: -1
        if (now != playingBlock) {
            val old = playingBlock; playingBlock = now
            if (old >= 0) adapter.notifyItemChanged(old)
            if (now >= 0) adapter.notifyItemChanged(now)
        }
        ticker.removeCallbacksAndMessages(null)
        if (playing) ticker.postDelayed({ updatePlayer() }, 250)
    }

    private fun showTime(ms: Long) {
        b.time.text = "${Transcript.time(ms)} / ${Transcript.time(job?.durationMs ?: 0)}"
    }

    // ---------------------------------------------------------------- transcript

    private fun colour(speaker: Int) = COLOURS[speaker % COLOURS.size]

    private inner class BlockAdapter : RecyclerView.Adapter<BlockAdapter.H>() {
        inner class H(val v: ItemBlockBinding) : RecyclerView.ViewHolder(v.root)

        override fun getItemCount() = blocks.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = H(ItemBlockBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: H, position: Int) {
            val bl = blocks[position]
            val j = job ?: return
            if (bl.speaker >= 0) {
                h.v.speaker.visibility = View.VISIBLE
                h.v.speaker.text = j.speakerName(bl.speaker)
                h.v.speaker.setTextColor(adjustForTheme(colour(bl.speaker)))
                h.v.speaker.setOnClickListener { renameSpeaker(j, bl.speaker) }
            } else {
                h.v.speaker.visibility = View.GONE
            }
            h.v.time.text = Transcript.time(bl.startMs)
            h.v.text.text = bl.text
            h.v.root.setBackgroundColor(if (position == playingBlock)
                ColorUtils.setAlphaComponent(MaterialColors.getColor(h.v.root, com.google.android.material.R.attr.colorPrimary), 36)
                else Color.TRANSPARENT)
            h.v.root.setOnClickListener { seekTo(bl.startMs, play = true) }
            h.v.root.setOnLongClickListener {
                copy((if (bl.speaker >= 0) "${j.speakerName(bl.speaker)}: " else "") + bl.text); true
            }
        }
    }

    /** Lightens speaker colours in dark mode so they stay readable. */
    private fun adjustForTheme(c: Int): Int {
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return if (night) ColorUtils.blendARGB(c, Color.WHITE, 0.45f) else c
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Transcript", text))
        if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun share(j: Job) {
        val text = Speakers.plainText(j)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, j.name)
        if (text.length < 50_000) send.putExtra(Intent.EXTRA_TEXT, text)
        else {
            // Long transcripts go as a file: some apps can't take that much text.
            val dir = File(cacheDir, "share").apply { mkdirs() }
            val f = File(dir, j.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80) + ".txt").apply { writeText(text) }
            send.putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(this, "$packageName.files", f))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share transcript"))
    }

    private fun nameField(hint: String, value: String?): Pair<TextInputLayout, TextInputEditText> {
        val l = TextInputLayout(this).apply { this.hint = hint }
        val e = TextInputEditText(l.context).apply { setText(value ?: ""); isSingleLine = true }
        l.addView(e)
        return l to e
    }

    private fun renameSpeaker(j: Job, speaker: Int) {
        val (l, e) = nameField("Speaker ${speaker + 1}", j.names[speaker])
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(56, 24, 56, 0); addView(l) }
        MaterialAlertDialogBuilder(this).setTitle("Who is Speaker ${speaker + 1}?").setView(box)
            .setPositiveButton("OK") { _, _ ->
                val n = e.text.toString().trim()
                JobStore.update(j.id) { it.copy(names = it.names.toMutableMap().apply { if (n.isEmpty()) remove(speaker) else put(speaker, n) }) }
            }
            .setNegativeButton("Cancel", null).show()
        e.requestFocus()
    }

    private fun nameSpeakers(j: Job) {
        val present = Speakers.present(j)
        if (present.isEmpty()) return
        val fields = present.map { s -> s to nameField("Speaker ${s + 1}", j.names[s]) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(56, 24, 56, 0)
            fields.forEach { addView(it.second.first) }
        }
        MaterialAlertDialogBuilder(this).setTitle("Name the speakers")
            .setMessage("Tap a part of the transcript to hear who it is.")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("OK") { _, _ ->
                val names = fields.mapNotNull { (s, f) -> f.second.text.toString().trim().takeIf { it.isNotEmpty() }?.let { s to it } }.toMap()
                JobStore.update(j.id) { it.copy(names = names) }
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Works out the speakers again, e.g. with the right number of people. */
    private fun recount(j: Job) {
        val choices = listOf("Don't label speakers", "Work out how many") + (2..10).map { "$it people" }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@TranscriptActivity, android.R.layout.simple_spinner_dropdown_item, choices)
            setSelection(when (j.speakers) { SpeakerCount.OFF -> 0; SpeakerCount.AUTO -> 1; else -> j.speakers.coerceIn(2, 10) })
        }
        val box = LinearLayout(this).apply { setPadding(56, 24, 56, 0); addView(spinner, LinearLayout.LayoutParams(-1, -2)) }
        MaterialAlertDialogBuilder(this).setTitle("Find speakers again")
            .setMessage("The words stay as they are; only the speaker labels are worked out again. Names you gave are cleared.")
            .setView(box)
            .setPositiveButton("Start") { _, _ ->
                val n = when (val p = spinner.selectedItemPosition) { 0 -> SpeakerCount.OFF; 1 -> SpeakerCount.AUTO; else -> p }
                JobStore.update(j.id) {
                    it.copy(speakers = n, turns = null, names = emptyMap(),
                        state = if (n == SpeakerCount.OFF) JobState.DONE else JobState.WAITING, error = null)
                }
                if (n != SpeakerCount.OFF) TranscribeService.start(this)
            }
            .setNegativeButton("Cancel", null).show()
    }
}
