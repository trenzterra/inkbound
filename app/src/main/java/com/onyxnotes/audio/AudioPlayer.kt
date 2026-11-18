package com.onyxnotes.audio

import android.media.MediaPlayer
import java.io.File

/** Plays one recording at a time (thin wrapper around MediaPlayer). */
class AudioPlayer {
    private var player: MediaPlayer? = null
    var recording: Recording? = null
        private set

    val isPlaying get() = runCatching { player?.isPlaying == true }.getOrDefault(false)
    val positionMs get() = runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
    val durationMs get() = runCatching { player?.duration?.toLong()?.takeIf { it > 0 } }.getOrNull() ?: (recording?.durationMs ?: 0L)

    /** Opens [rec] (if not already open) and plays from [fromMs]. */
    fun play(rec: Recording, file: File, fromMs: Long = 0, onComplete: () -> Unit = {}) {
        if (recording?.uuid != rec.uuid || player == null) {
            release()
            player = MediaPlayer().apply {
                setDataSource(file.path)
                prepare()
                setOnCompletionListener { onComplete() }
            }
            recording = rec
        }
        seekTo(fromMs)
        player?.start()
    }

    fun toggle() { player?.let { if (it.isPlaying) it.pause() else it.start() } }
    fun pause() { runCatching { player?.pause() } }

    fun seekTo(ms: Long) {
        val p = player ?: return
        val target = ms.coerceIn(0, durationMs.coerceAtLeast(0)).toInt()
        if (android.os.Build.VERSION.SDK_INT >= 26) p.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST) else p.seekTo(target)
    }

    fun skip(deltaMs: Long) = seekTo(positionMs + deltaMs)

    fun release() {
        runCatching { player?.release() }
        player = null
        recording = null
    }
}
