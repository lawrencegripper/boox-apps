package xyz.gripdev.reader

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File

class Recorder(private val ctx: Context, private val onTick: (Long) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val tones by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }.getOrNull() }
    private var rec: MediaRecorder? = null
    private var file: File? = null
    private var start = 0L
    private var pending: Runnable? = null
    private var player: MediaPlayer? = null

    val active get() = rec != null || pending != null

    private val tick = object : Runnable {
        override fun run() {
            if (rec == null) return
            onTick(SystemClock.elapsedRealtime() - start)
            handler.postDelayed(this, 1000)
        }
    }

    fun start(onError: (String) -> Unit) {
        if (active) return
        tones?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        // starts after the beep so the beep isn't in the recording
        pending = Runnable { pending = null; begin(onError) }.also { handler.postDelayed(it, 180) }
    }

    private fun begin(onError: (String) -> Unit) {
        val dir = File(ctx.filesDir, "audio").apply { mkdirs() }
        val f = File(dir, "v-${System.currentTimeMillis()}.m4a")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(96000)
            r.setOutputFile(f.path)
            r.prepare()
            r.start()
        } catch (ex: Exception) {
            r.release(); onError("Recording failed: ${ex.message}"); return
        }
        rec = r; file = f; start = SystemClock.elapsedRealtime()
        handler.post(tick)
    }

    /** Returns the file and duration, or null if too short / cancelled. */
    fun stop(): Pair<File, Long>? {
        pending?.let { handler.removeCallbacks(it); pending = null; return null }
        val r = rec ?: return null
        rec = null
        val dur = SystemClock.elapsedRealtime() - start
        val ok = runCatching { r.stop() }.isSuccess && dur >= 500
        r.release()
        val f = file!!
        if (!ok) { f.delete(); return null }
        tones?.startTone(ToneGenerator.TONE_PROP_ACK, 150)
        return f to dur
    }

    fun play(f: File, onDone: () -> Unit) {
        player?.release()
        player = MediaPlayer().apply {
            setDataSource(f.path); prepare(); start()
            setOnCompletionListener { it.release(); if (player === it) player = null; onDone() }
        }
    }

    fun release() { player?.release(); player = null; if (rec != null) stop() }
}

fun fmt(ms: Long) = "%d:%02d".format(ms / 60000, (ms / 1000) % 60)
