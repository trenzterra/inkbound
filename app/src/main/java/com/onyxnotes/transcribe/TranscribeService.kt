package com.onyxnotes.transcribe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.onyxnotes.R
import com.onyxnotes.audio.AudioFiles
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.ui.NotebookActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking

/**
 * Transcribes clips in the background (a foreground service with a progress notification), one
 * after another. Downloads the speech model first if needed. Keeps going with the screen off.
 */
class TranscribeService : Service() {

    data class State(
        val recordingId: Long = -1,
        val title: String = "",
        val notebookId: Long = -1,
        /** e.g. "Downloading the speech model" or "Transcribing". */
        val phase: String = "",
        val percent: Int = 0,
        val queued: List<Long> = emptyList(),
        val lastError: String? = null,
    ) {
        val active get() = recordingId >= 0 || queued.isNotEmpty()
        fun isBusyWith(id: Long) = id == recordingId || id in queued
    }

    companion object {
        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> get() = _state

        private const val ACTION_ADD = "add"
        private const val ACTION_CANCEL = "cancel"
        private const val EXTRA_ID = "id"
        private const val CHANNEL = "transcription"
        private const val NOTIFICATION_ID = 43
        private const val DONE_NOTIFICATION_ID = 44

        /** Queues clips for transcription (the speech model must have been chosen). */
        fun add(c: Context, vararg recordingIds: Long) {
            for (id in recordingIds) {
                androidx.core.content.ContextCompat.startForegroundService(c,
                    Intent(c, TranscribeService::class.java).setAction(ACTION_ADD).putExtra(EXTRA_ID, id))
            }
        }

        /** Stops transcribing [recordingId] (what's done so far is kept), or everything if -1. */
        fun cancel(c: Context, recordingId: Long = -1) =
            c.startService(Intent(c, TranscribeService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, recordingId))
    }

    private val queue = java.util.concurrent.LinkedBlockingDeque<Long>()
    @Volatile private var cancelCurrent = false
    @Volatile private var cancelAll = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotified = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        when (intent?.action) {
            ACTION_ADD -> {
                val id = intent.getLongExtra(EXTRA_ID, -1)
                if (id >= 0 && !_state.value.isBusyWith(id)) {
                    queue.add(id)
                    _state.value = _state.value.copy(queued = queue.toList(), lastError = null)
                }
                startWorker()
            }
            ACTION_CANCEL -> {
                val id = intent.getLongExtra(EXTRA_ID, -1)
                if (id < 0) { cancelAll = true; queue.clear(); cancelCurrent = true }
                else if (id == _state.value.recordingId) cancelCurrent = true
                else queue.remove(id)
                _state.value = _state.value.copy(queued = queue.toList())
                if (worker == null) stopNow()
            }
            else -> if (worker == null) stopNow()
        }
        return START_NOT_STICKY
    }

    private fun startWorker() {
        if (worker != null) return
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OnyxNotes:transcribe").apply { acquire(24 * 60 * 60 * 1000L) }
        worker = Thread({ work() }, "transcribe").apply { priority = Thread.NORM_PRIORITY; start() }
    }

    private fun work() {
        var whisper: Whisper? = null
        var error: String? = null
        try {
            while (!cancelAll) {
                val id = queue.poll() ?: break
                cancelCurrent = false
                val db = NotesDatabase.get(this)
                val rec = db.getRecording(id) ?: continue
                if (!rec.finished || (rec.transcriptDone)) continue
                publish(rec.id, rec.title, rec.notebookId, "Getting ready", 0)

                // The speech model (downloaded the first time).
                val model = Whisper.chosenModel(this) ?: SpeechModel.STANDARD
                if (!Whisper.isInstalled(this, model)) {
                    publish(rec.id, rec.title, rec.notebookId, "Downloading the speech model (${model.approxMb} MB, once)", 0)
                    Whisper.download(this, model, { have, total ->
                        publish(rec.id, rec.title, rec.notebookId, "Downloading the speech model (${model.approxMb} MB, once)", (have * 100 / total.coerceAtLeast(1)).toInt())
                    }, { cancelCurrent || cancelAll })
                    Whisper.deleteOtherModels(this, model)
                }
                if (whisper == null) whisper = Whisper.open(this, Whisper.modelFile(this, model))
                val engine = whisper

                val file = AudioFiles.fileFor(this, rec)
                if (!file.exists()) { error = "The audio file of “${rec.title}” is missing"; continue }
                publish(rec.id, rec.title, rec.notebookId, "Transcribing", rec.transcriptPercent())
                val outcome = Transcriber.run(
                    rec, { s, off, prompt, l -> engine.transcribe(s, off, prompt, l) },
                    open = { start -> PcmReader(file, start) },
                    save = { lines, upto, done -> runBlocking { DbWriter.read { db.saveTranscript(rec.id, lines, upto, done) } } },
                    progress = { p -> publish(rec.id, rec.title, rec.notebookId, "Transcribing", p) },
                    cancelled = { cancelCurrent || cancelAll },
                )
                if (outcome == Transcriber.Outcome.DONE) {
                    notifyDone(rec.title, rec.notebookId)
                    com.onyxnotes.backup.AutoBackup.backupSoon(this)
                }
            }
        } catch (t: InterruptedException) {
            // cancelled during the download
        } catch (t: Throwable) {
            android.util.Log.e("OnyxNotes", "Transcription failed", t)
            error = t.message ?: t.javaClass.simpleName
        } finally {
            runCatching { whisper?.close() }
            _state.value = State(lastError = error)
            if (error != null) notifyError(error)
            android.os.Handler(mainLooper).post { worker = null; stopNow() }
        }
    }

    private fun publish(id: Long, title: String, notebookId: Long, phase: String, percent: Int) {
        _state.value = State(id, title, notebookId, phase, percent, queue.toList())
        val now = System.currentTimeMillis()
        if (now - lastNotified > 3000 || percent == 0) { // e-ink: don't redraw the notification constantly
            lastNotified = now
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
        }
    }

    private fun stopNow() {
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        cancelAll = true; cancelCurrent = true
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notifications

    private fun channel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Transcription", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun openNotebook(notebookId: Long, code: Int) = notebookId.takeIf { it > 0 }?.let {
        PendingIntent.getActivity(this, code, NotebookActivity.intent(this, it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        channel(nm)
        val s = _state.value
        val cancel = PendingIntent.getService(this, 7, Intent(this, TranscribeService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, -1L),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val more = if (s.queued.isNotEmpty()) " · ${s.queued.size} more waiting" else ""
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_audio_list)
            .setContentTitle(if (s.title.isEmpty()) "Transcribing" else "${s.phase}: ${s.title}")
            .setContentText("${s.percent}%$more · runs on this device")
            .setProgress(100, s.percent, s.phase.isEmpty())
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openNotebook(s.notebookId, 2))
            .addAction(0, "Stop", cancel)
            .build()
    }

    private fun notifyDone(title: String, notebookId: Long) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        channel(nm)
        nm.notify(DONE_NOTIFICATION_ID, NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_audio_list)
            .setContentTitle("Transcript ready")
            .setContentText(title)
            .setAutoCancel(true)
            .setContentIntent(openNotebook(notebookId, 3))
            .build())
    }

    private fun notifyError(msg: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        channel(nm)
        nm.notify(DONE_NOTIFICATION_ID, NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_audio_list)
            .setContentTitle("Transcription stopped")
            .setContentText(msg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg + " What was transcribed so far is kept; choose Continue transcribing to carry on."))
            .setAutoCancel(true)
            .build())
    }
}
