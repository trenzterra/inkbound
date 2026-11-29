package com.onyxnotes.transcriber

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
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.onyxnotes.transcribe.PcmReader
import com.onyxnotes.transcribe.Whisper

/**
 * Runs the waiting jobs one after another, in the background with a progress notification, so
 * it keeps going with the screen off or in other apps. Stopping a job (or deleting it) is done
 * by changing it in [JobStore]; the work checks that as it goes.
 */
class TranscribeService : Service() {

    companion object {
        private const val CHANNEL = "progress"
        private const val CHANNEL_DONE = "finished"
        private const val NOTIFICATION_ID = 1

        @Volatile var running = false; private set

        fun start(c: Context) {
            ContextCompat.startForegroundService(c, Intent(c, TranscribeService::class.java))
        }

        fun channels(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Transcribing", NotificationManager.IMPORTANCE_LOW))
            if (nm.getNotificationChannel(CHANNEL_DONE) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Finished transcripts", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private val lock = Any()
    private var worker: Thread? = null
    private var exiting = false
    private var restarting = false
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotified = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        JobStore.init(this)
        channels(this)
        val alreadyRunning = synchronized(lock) {
            lastStartId = startId
            val alive = worker?.isAlive == true
            (alive && !exiting).also { if (!it && alive) restarting = true }
        }
        if (!alreadyRunning) worker?.join() // one that's just finishing: let it end first
        ServiceCompat.startForeground(this, NOTIFICATION_ID, progressNotification("Getting ready…", "", -1),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        if (alreadyRunning) return START_NOT_STICKY // the running worker picks up the new job
        synchronized(lock) { exiting = false; restarting = false }
        running = true
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Transcriber:work").apply { acquire(12 * 60 * 60 * 1000L) }
        worker = Thread({
            try {
                while (true) {
                    val next = synchronized(lock) { JobStore.nextWaiting().also { if (it == null) exiting = true } } ?: break
                    process(next)
                }
            } finally {
                running = false
                wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
                val (stop, id) = synchronized(lock) { !restarting to lastStartId }
                if (stop) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelfResult(id) // does nothing if a newer start came in meanwhile
                }
            }
        }, "transcribe").apply { start() }
        return START_NOT_STICKY
    }

    /**
     * Android 15 allows this kind of background work about 6 hours a day. If that runs out, stop
     * (the job can be continued later from where it got to) instead of being stopped by force.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        for (j in JobStore.all()) if (j.state.active)
            JobStore.update(j.id) { it.copy(state = JobState.STOPPED, status = "", error = null) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun process(first: Job) {
        val id = first.id
        var job = JobStore.update(id) { it.copy(state = JobState.WORKING, error = null, status = "Getting ready", progress = 0) } ?: return
        val cancelled = { JobStore.get(id)?.state != JobState.WORKING }
        fun status(text: String, percent: Int) {
            JobStore.update(id) { if (it.state == JobState.WORKING) it.copy(status = text, progress = percent) else it }
            notifyProgress(job.name, text, percent)
        }
        try {
            // 1. Models (downloaded once).
            val needed = buildList {
                if (!job.transcriptDone) add(job.model.model)
                if (!job.speakersDone) addAll(SpeakerModels.ALL)
            }.filter { !Models.isInstalled(this, it) }
            val totalBytes = needed.sumOf { it.bytes }
            var doneBytes = 0L
            for (m in needed) {
                Models.download(this, m, { got, _ ->
                    status("Downloading models (${(doneBytes + got) / 1_000_000} of ${totalBytes / 1_000_000} MB)",
                        ((doneBytes + got) * 100 / totalBytes).toInt())
                }, cancelled)
                doneBytes += m.bytes
            }

            // 2. Words.
            if (!job.transcriptDone) {
                status("Transcribing", (job.uptoMs * 100 / job.durationMs.coerceAtLeast(1)).toInt())
                val ok = Whisper.open(this, Models.file(this, job.model.model)).use { w ->
                    Work.transcribe(job, w::transcribe, { PcmReader(JobStore.audio(job), it) },
                        save = { lines, upto, done ->
                            job = JobStore.update(id) { it.copy(lines = lines, uptoMs = upto, transcriptDone = done) } ?: job
                        },
                        progress = { status("Transcribing", it) }, cancelled = cancelled)
                }
                if (!ok) return
            }

            // 3. Speakers.
            if (!job.speakersDone) {
                status("Finding speakers", 0)
                val turns = OnnxSpeakerModels(Models.file(this, SpeakerModels.SEGMENTATION),
                    Models.file(this, SpeakerModels.EMBEDDING), Whisper.threads()).use { m ->
                    Work.speakers(job, Diarizer(m.segmentation, m.embedding), PcmReader(JobStore.audio(job)),
                        { status("Finding speakers", it) }, cancelled)
                } ?: return
                job = JobStore.update(id) { it.copy(turns = turns) } ?: return
            }

            job = JobStore.update(id) { it.copy(state = JobState.DONE, status = "", progress = 100) } ?: return
            notifyFinished(job, null)
        } catch (e: InterruptedException) {
            // stopped or deleted
        } catch (e: Throwable) {
            val msg = when (e) {
                is OutOfMemoryError -> "The phone ran out of memory. Close other apps and try again."
                else -> e.message ?: e.javaClass.simpleName
            }
            JobStore.update(id) { it.copy(state = JobState.FAILED, status = "", error = msg) }?.let { notifyFinished(it, msg) }
        }
    }

    // ---------------------------------------------------------------- notifications

    private fun openApp(jobId: String?): PendingIntent {
        val i = if (jobId != null) TranscriptActivity.intent(this, jobId) else Intent(this, MainActivity::class.java)
        i.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        return PendingIntent.getActivity(this, jobId?.hashCode() ?: 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun progressNotification(title: String, text: String, percent: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(if (percent >= 0) "$text · $percent%" else text)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openApp(null))
            .build()

    private fun notifyProgress(title: String, text: String, percent: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotified < 1000) return
        lastNotified = now
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, progressNotification(title, text, percent))
    }

    private fun notifyFinished(job: Job, error: String?) {
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (error == null) "Transcript ready" else "Transcription failed")
            .setContentText(if (error == null) job.name else "${job.name}: $error")
            .setAutoCancel(true)
            .setContentIntent(openApp(if (error == null) job.id else null))
            .build()
        runCatching { getSystemService(NotificationManager::class.java).notify(job.id.hashCode(), n) }
    }
}
