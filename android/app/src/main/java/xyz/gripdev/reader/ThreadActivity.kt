package xyz.gripdev.reader

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File

class ThreadActivity : Activity() {
    // render() runs on every hub change; ink crops never change once sent
    private val images = HashMap<String, android.graphics.Bitmap?>()
    private val d by lazy { resources.displayMetrics.density }
    private lateinit var thread: ReviewThread
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var talk: Button
    private lateinit var update: Button
    private val recorder by lazy { Recorder(this) { ms -> status.text = "● RECORDING ${fmt(ms)}   release to send" } }
    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        thread = Hub.threads[intent.getStringExtra("thread")] ?: run { finish(); return }
        val p = (16 * d).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE); setPadding(p, p, p, p) }
        root.addView(TextView(this).apply {
            text = "On: “${thread.quote.substringBefore(" / ").take(300)}”"
            setTextColor(Color.DKGRAY); textSize = 15f; setTypeface(Typeface.DEFAULT, Typeface.ITALIC)
        })
        scroll = ScrollView(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        status = TextView(this).apply { setTextColor(Color.BLACK); textSize = 14f; setPadding(0, p / 2, 0, p / 2) }
        root.addView(status)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun btn(label: String, weight: Float, onClick: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 16f; setTextColor(Color.BLACK)
            background = GradientDrawable().apply { setColor(Color.WHITE); setStroke((1.5f * d).toInt(), Color.BLACK); cornerRadius = 6 * d }
            stateListAnimator = null
            setOnClickListener { onClick() }
            bar.addView(this, LinearLayout.LayoutParams(0, (56 * d).toInt(), weight).apply { setMargins((4 * d).toInt(), 0, (4 * d).toInt(), 0) })
        }
        btn("Back", 1f) { finish() }
        talk = btn("Hold: talk", 2f) {}
        talk.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { setRec(true); recorder.start { err -> setRec(false); status.text = err } }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopTalk()
            }
            true
        }
        update = btn("Update document", 2f) {
            Hub.requestUpdate(thread); Hub.save(); render()
            status.text = "Asked Claude to apply this thread to the document. The page will redline when it lands."
        }
        root.addView(bar)
        setContentView(root)
        Hub.listen(listener)
        render()
    }

    private fun setRec(on: Boolean) {
        (talk.background as GradientDrawable).setColor(if (on) Color.BLACK else Color.WHITE)
        talk.setTextColor(if (on) Color.WHITE else Color.BLACK)
        talk.text = if (on) "● REC" else "Hold: talk"
        if (on) status.text = "● RECORDING 0:00   release to send"
    }

    private fun stopTalk() {
        val res = recorder.stop()
        setRec(false)
        if (res == null) { status.text = "Too short. Hold, speak, then release."; return }
        val (f, dur) = res
        Trace.span("voice.send", "doc" to thread.doc, "thread" to (thread.label ?: thread.id), "dur_ms" to dur, "bytes" to f.length()) {
            Hub.postLater(thread, Msg("m${SystemClock.elapsedRealtimeNanos()}", "me", "voice", null, f.path, dur)) {
                JSONObject().put("audio_b64", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
            }
        }
        Hub.save()
        status.text = "Sent (${fmt(dur)}). Transcribing on the hub..."
        render()
    }

    private fun render() {
        list.removeAllViews()
        val p = (12 * d).toInt()
        for (m in thread.msgs) {
            val mine = m.author == "me"
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(p, p, p, p)
                background = GradientDrawable().apply {
                    setColor(Color.WHITE); setStroke((if (mine) 1.5f else 3f * 1f).let { (it * d).toInt() }, Color.BLACK); cornerRadius = 8 * d
                }
            }
            box.addView(TextView(this).apply {
                text = if (mine) "You" + when (m.kind) { "voice" -> "  ·  voice ${fmt(m.durMs)}  ▶ tap to play"; "ink" -> "  ·  handwriting"; else -> "" } else "Claude"
                typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.BLACK); textSize = 14f
            })
            if (m.kind == "ink" && m.file != null && File(m.file).exists()) {
                box.addView(ImageView(this).apply { setImageBitmap(images.getOrPut(m.file) { BitmapFactory.decodeFile(m.file) }); adjustViewBounds = true })
            }
            if (m.text != null || m.kind == "voice") box.addView(TextView(this).apply {
                text = m.text ?: "transcribing..."; setTextColor(Color.BLACK); textSize = 18f; setLineSpacing(0f, 1.15f)
            })
            if (m.kind == "voice" && m.file != null) box.setOnClickListener { recorder.play(File(m.file)) { status.text = "" } }
            val lp = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(if (mine) (60 * d).toInt() else 0, (8 * d).toInt(), if (mine) 0 else (60 * d).toInt(), 0)
            }
            list.addView(box, lp)
        }
        update.isEnabled = thread.status !in setOf("update requested", "updating")
        update.text = when (thread.status) { "update requested", "updating" -> "Updating…"; "updated" -> "Update again"; else -> "Update document" }
        if (!recorder.active && status.text.isNullOrEmpty()) status.text = "#${thread.label ?: "…"} · ${if (Hub.online) "connected" else "offline, will send when connected"}"
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onPause() { if (recorder.active) stopTalk(); super.onPause() }

    override fun onDestroy() { Hub.unlisten(listener); recorder.release(); super.onDestroy() }
}
