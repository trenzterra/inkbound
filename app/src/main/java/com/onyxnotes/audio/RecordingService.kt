package com.onyxnotes.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.onyxnotes.R
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.ui.NotebookActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Records audio for a notebook, also while you use other apps or the screen is off. Runs as a
 * foreground service (with a notification offering Pause / Resume / Stop), which is how Android
 * allows recording in the background.
 */
class RecordingService : Service() {

    data class State(
        val recordingId: Long = -1,
        val uuid: String? = null,
        val notebookId: Long = -1,
        val paused: Boolean = false,
        val segments: List<AudioSegment> = emptyList(),
    ) {
        val active get() = uuid != null
        fun elapsedMs(now: Long = System.currentTimeMillis()) = AudioTimeline.duration(segments, now)
    }

    companion object {
        private val _state = MutableStateFlow(State())
        /** Observed by the editor (indicator, linking new writing to the recording). */
        val state: StateFlow<State> get() = _state

        private const val ACTION_START = "start"
        private const val ACTION_PAUSE = "pause"
        private const val ACTION_RESUME = "resume"
        private const val ACTION_STOP = "stop"
        private const val EXTRA_NOTEBOOK = "notebook"
        private const val EXTRA_PAGE = "page"
        private const val CHANNEL = "recording"
        private const val NOTIFICATION_ID = 42

        fun start(c: Context, notebookId: Long, pageUuid: String?) {
            val i = Intent(c, RecordingService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_NOTEBOOK, notebookId).putExtra(EXTRA_PAGE, pageUuid)
            androidx.core.content.ContextCompat.startForegroundService(c, i)
        }
        fun pause(c: Context) = c.startService(Intent(c, RecordingService::class.java).setAction(ACTION_PAUSE))
        fun resume(c: Context) = c.startService(Intent(c, RecordingService::class.java).setAction(ACTION_RESUME))
        fun stop(c: Context) = c.startService(Intent(c, RecordingService::class.java).setAction(ACTION_STOP))

        fun formatTime(ms: Long): String {
            val s = ms / 1000
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }
    }

    private var recorder: MediaRecorder? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> begin(intent.getLongExtra(EXTRA_NOTEBOOK, -1), intent.getStringExtra(EXTRA_PAGE))
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> finish()
            null -> finish() // restarted by the system without a command: nothing to resume safely
        }
        return START_NOT_STICKY
    }

    private fun begin(notebookId: Long, pageUuid: String?) {
        if (_state.value.active) { notifyUpdate(); return }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(paused = false),
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        val uuid = UUID.randomUUID().toString()
        val file = AudioFiles.fileFor(this, uuid)
        try {
            recorder = newRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(44_100)
                setAudioEncodingBitRate(64_000) // ~28 MB per hour, clear speech
                setOutputFile(file.path)
                prepare()
                start()
            }
        } catch (t: Throwable) {
            android.util.Log.e("OnyxNotes", "Couldn't start recording", t)
            file.delete(); recorder?.release(); recorder = null
            stopSelf(); return
        }
        val now = System.currentTimeMillis()
        val segments = listOf(AudioSegment(now, -1, 0))
        val title = "Recording " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(now))
        val id = NotesDatabase.get(this).insertRecording(uuid, notebookId, pageUuid, title, now, segments)
        _state.value = State(id, uuid, notebookId, false, segments)
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OnyxNotes:recording").apply { acquire(12 * 60 * 60 * 1000L) }
        notifyUpdate()
    }

    @Suppress("DEPRECATION")
    private fun newRecorder() = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()

    private fun pauseRecording() {
        val s = _state.value
        if (!s.active || s.paused) return
        runCatching { recorder?.pause() }
        val now = System.currentTimeMillis()
        val segments = s.segments.dropLast(1) + s.segments.last().copy(wallEnd = now)
        _state.value = s.copy(paused = true, segments = segments)
        save(finished = false)
        notifyUpdate()
    }

    private fun resumeRecording() {
        val s = _state.value
        if (!s.active || !s.paused) return
        runCatching { recorder?.resume() }
        val now = System.currentTimeMillis()
        val segments = s.segments + AudioSegment(now, -1, AudioTimeline.duration(s.segments, now))
        _state.value = s.copy(paused = false, segments = segments)
        save(finished = false)
        notifyUpdate()
    }

    private fun finish() {
        val s = _state.value
        if (s.active) {
            runCatching { recorder?.stop() }
            val now = System.currentTimeMillis()
            val segments = s.segments.map { if (it.isOpen) it.copy(wallEnd = now) else it }
            _state.value = s.copy(segments = segments, paused = true)
            save(finished = true)
        }
        if (s.active) com.onyxnotes.backup.AutoBackup.backupSoon(this) // back up the new recording soon
        recorder?.release(); recorder = null
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        _state.value = State()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun save(finished: Boolean) {
        val s = _state.value
        val segs = s.segments
        val id = s.recordingId
        DbWriter.write { NotesDatabase.get(this).updateRecording(id, AudioTimeline.duration(segs), segs, finished) }
    }

    override fun onDestroy() {
        if (_state.value.active) finish()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notification

    private fun notifyUpdate() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification(_state.value.paused))
    }

    private fun notification(paused: Boolean): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Audio recording", NotificationManager.IMPORTANCE_LOW))
        }
        fun action(action: String) = PendingIntent.getService(this, action.hashCode(),
            Intent(this, RecordingService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = _state.value.notebookId.takeIf { it > 0 }?.let {
            PendingIntent.getActivity(this, 1, NotebookActivity.intent(this, it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val started = System.currentTimeMillis() - _state.value.elapsedMs()
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(if (paused) "Recording paused" else "Recording audio")
            .setContentText("OnyxNotes · tap to open the notebook")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(!paused).setWhen(started)
            .setContentIntent(open)
            .addAction(0, if (paused) "Resume" else "Pause", action(if (paused) ACTION_RESUME else ACTION_PAUSE))
            .addAction(0, "Stop", action(ACTION_STOP))
            .build()
    }
}
