package xyz.gripdev.reader

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

private const val SEP = " ⁂ "

private const val DIAGRAM = -1

class MainActivity : Activity() {
    private val d by lazy { resources.displayMetrics.density }
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private lateinit var pageBtn: Button
    private var backPage: Int? = null
    private lateinit var talkBtn: Button

    private var touchHelper: TouchHelper? = null
    private var rawOpened = false
    private var style = Style.FOUNTAIN
    private var widthIdx = 1
    private val widths = floatArrayOf(2.5f, 4f, 6f)
    private var maxPressure = 4096f

    private var doc: DocLayout? = null
    private var docId = ""
    private var loadedVersion = -1
    private var docMd = ""
    private var prevMd: String? = null
    private var redlineTag: String? = null
    private var page = 0
    private val items = mutableListOf<Item>()
    private val sentStrokes = mutableSetOf<Long>()
    private var base: Bitmap? = null
    private var baseCanvas: Canvas? = null
    private val sessionFile get() = File(filesDir, "session-$docId.jsonl")
    // ids of strokes whose comment reached the outbox; strokes missing here are sent again after a restart
    private val sentFile get() = File(filesDir, "sent-$docId.txt")

    private fun markSent(ids: List<Long>) {
        if (docId.isEmpty() || ids.isEmpty()) return
        sentFile.appendText(ids.joinToString("\n", postfix = "\n"))
    }

    private fun clearInk() {
        items.clear(); sentStrokes.clear(); sentFile.delete(); persist()
    }
    private val pagePrefs by lazy { getSharedPreferences("pages", MODE_PRIVATE) }
    private fun layoutKey() = "v${Hub.version(docId)}:${ReaderPrefs.layoutKey(notesMode().name)}"
    private fun notesMode() = when { ReaderPrefs.notesAuto -> NotesMode.AUTO; ReaderPrefs.notes -> NotesMode.ON; else -> NotesMode.OFF }
    private fun commentQuotes() = Hub.threads.values.filter { it.doc == docId }.sortedBy { it.created }.map { it.quote.substringBefore(SEP) }
    private fun layoutStale() = doc?.let { it.mode == NotesMode.AUTO && it.quotesKey != commentQuotes().hashCode() } == true
    private var diagram = false
    private var diagramFrom = 0
    private lateinit var bar: LinearLayout
    private lateinit var diagramBar: LinearLayout

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val cardBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.5f }
    private val cardFill = Paint().apply { color = Color.WHITE }
    private val cardText by lazy { TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 13.5f * d; typeface = Typeface.DEFAULT } }
    private val cardHead by lazy { TextPaint(cardText).apply { typeface = Typeface.DEFAULT_BOLD } }
    private lateinit var notesBtn: Button
    private val cardRects = mutableListOf<Pair<RectF, String>>()

    private var fingerDown: PointF? = null
    private var fingerMoved = false
    private var recAnchor: PointF? = null
    private var recThread: ReviewThread? = null
    private val recorder by lazy { Recorder(this) { ms -> setStatus("● RECORDING ${fmt(ms)}   release to save") } }
    private val holdToRecord = Runnable { fingerDown?.let { startRecording(it.x, it.y, null) } }
    private val flushInk = Runnable { sendPendingInk() }
    private var lastPen = 0L
    private val redraw = Runnable { if (SystemClock.uptimeMillis() - lastPen < 2000) scheduleRedraw() else requestMargin() }
    // card updates arrive in bursts (label, transcript, reply); repaint once things go quiet
    private fun scheduleRedraw() { handler.removeCallbacks(redraw); handler.postDelayed(redraw, 2000) }

    // every redraw request in one main-loop turn collapses into one panel refresh, keeping the strongest
    private var pendingFull: String? = null
    private var pendingGc = false
    private var pendingMargin = false
    private val redrawNow = Runnable {
        val full = pendingFull
        when {
            full != null -> fullRedraw(pendingGc, full)
            pendingMargin -> redrawMargin()
        }
        pendingFull = null; pendingGc = false; pendingMargin = false
    }
    private fun requestRedraw(reason: String, gc: Boolean = false) {
        if (pendingFull == null) pendingFull = reason
        pendingGc = pendingGc || gc
        handler.removeCallbacks(redrawNow); handler.post(redrawNow)
    }
    private fun requestMargin() { pendingMargin = true; handler.removeCallbacks(redrawNow); handler.post(redrawNow) }
    // a resume usually recreates the surface, whose callback redraws anyway
    private val resumeRedraw = Runnable { requestRedraw("resume") }
    private var cardsSig = ""
    // hub events fire on every poll and connectivity flip; only cards that actually changed justify touching the panel
    private val hubListener: () -> Unit = {
        updateStatus()
        if (Hub.hasMd(docId) && Hub.version(docId) != loadedVersion) onDocChanged()
        else if (layoutStale()) runOnUiThread { reflow("comments changed") }
        else if (cardsSignature() != cardsSig) scheduleRedraw()
    }

    private fun cardsSignature(): String = if (doc?.notesOn(page) != true) "off" else
        Hub.threads.values.filter { it.doc == docId }.joinToString("|") { "${it.id}:${it.label}:${it.status}:${it.msgs.size}:${it.msgs.lastOrNull()?.text?.length}" }

    private fun redrawMargin() {
        val dl = doc ?: return fullRedraw(reason = "cards changed, no layout")
        if (layoutStale()) return reflow("comments changed")
        val c = baseCanvas ?: return
        Trace.span("redraw", "kind" to "margin", "reason" to "cards changed", "doc" to docId, "page" to page) {
            render(c, page)
            cardsSig = cardsSignature()
            blit(Rect(dl.marginXOf(page).toInt(), 0, dl.width, dl.height))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        docId = intent.getStringExtra("doc") ?: run { finish(); return }
        buildUi()
        loadDoc()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        if (isOnyx) maxPressure = runCatching { EpdController.getMaxTouchPressure() }.getOrDefault(4096f).takeIf { it > 0 } ?: 4096f
        Hub.listen(hubListener)
        Hub.markOpened(docId)
        updateStatus()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        surface = SurfaceView(this).apply { holder.setFormat(PixelFormat.RGBA_8888) }
        root.addView(surface, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        status = TextView(this).apply {
            setTextColor(Color.BLACK); textSize = 15f; setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (6 * d).toInt()); maxLines = 2
            setOnClickListener { showFailed(this@MainActivity) }
        }
        root.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1 * d).toInt().coerceAtLeast(1)))
        root.addView(status)
        bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((6 * d).toInt(), 0, (6 * d).toInt(), (6 * d).toInt()) }
        diagramBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((6 * d).toInt(), 0, (6 * d).toInt(), (6 * d).toInt()); visibility = View.GONE }
        fun btn(label: String, weight: Float = 1f, into: LinearLayout = bar, onClick: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 16f; setTextColor(Color.BLACK)
            background = GradientDrawable().apply { setColor(Color.WHITE); setStroke((1.5f * d).toInt(), Color.BLACK); cornerRadius = 6 * d }
            stateListAnimator = null; maxLines = 1; minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
            into.addView(this, LinearLayout.LayoutParams(0, (48 * d).toInt(), weight).apply { setMargins((3 * d).toInt(), 0, (3 * d).toInt(), 0) })
        }
        btn("Docs") { finish() }
        btn("Prev") { turn(-1) }
        pageBtn = btn("1/1") { requestRedraw("refresh button", gc = true) }
        btn("Next") { turn(1) }
        btn("Contents", 1.3f) { openContents() }
        btn("Undo") { undo() }
        btn("Diagram", 1.3f) { openDiagram() }
        btn("Aa") { openSettings() }
        btn("Clear ink") { items.removeAll { it.page == page && it is InkStroke }; persist(); requestRedraw("clear ink") }
        talkBtn = btn("Hold: talk", 1.4f) {}
        talkBtn.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sendPendingInk(); val a = voiceAnchor(); startRecording(a.x, a.y, recentThread()) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopRecording()
            }
            true
        }
        notesBtn = btn("Notes") { pressNotes() }
        btn("Cancel", into = diagramBar) { closeDiagram(send = false) }
        btn("Undo", into = diagramBar) { undo() }
        btn("Clear", into = diagramBar) { items.removeAll { it.page == DIAGRAM && it is InkStroke }; persist(); requestRedraw("clear diagram") }
        btn("Send diagram", 2f, into = diagramBar) { closeDiagram(send = true) }
        root.addView(bar)
        root.addView(diagramBar)
        setContentView(root)
        updateLabels()

        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hgt: Int) { onSurfaceSize(w, hgt) }
            override fun surfaceDestroyed(h: SurfaceHolder) {}
        })
        surface.setOnTouchListener { _, e -> onTouch(e) }
    }

    private fun openSettings() {
        touchHelper?.setRawDrawingEnabled(false)
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val pad = (24 * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { setColor(Color.WHITE); setStroke((2 * d).toInt(), Color.BLACK); cornerRadius = 10 * d }
        }
        var layoutChanged = false
        fun relayoutFor(change: () -> Unit) {
            sendPendingInk()
            change()
            clearInk()
            doc?.let { relayout(it.width, it.height) }
            layoutChanged = true
        }
        lateinit var build: () -> Unit
        fun heading(t: String) = TextView(this).apply {
            text = t; textSize = 20f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.BLACK); setPadding(0, pad / 2, 0, pad / 3)
        }
        fun row(vararg opts: Triple<String, Boolean, () -> Unit>, sizes: List<Float>? = null, faces: List<Typeface>? = null) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            opts.forEachIndexed { i, (label, selected, onClick) ->
                addView(Button(this@MainActivity).apply {
                    text = label; isAllCaps = false; textSize = sizes?.get(i) ?: 20f; stateListAnimator = null
                    faces?.let { typeface = it[i] }
                    setTextColor(if (selected) Color.WHITE else Color.BLACK)
                    background = GradientDrawable().apply { setColor(if (selected) Color.BLACK else Color.WHITE); setStroke((1.5f * d).toInt(), Color.BLACK); cornerRadius = 6 * d }
                    setOnClickListener { onClick(); build() }
                }, LinearLayout.LayoutParams(0, (64 * d).toInt(), 1f).apply { setMargins((4 * d).toInt(), 0, (4 * d).toInt(), 0) })
            }
        }
        build = {
            box.removeAllViews()
            box.addView(heading("Text size"))
            box.addView(row(*ReaderPrefs.sizes.indices.map { i ->
                Triple("A", i == ReaderPrefs.sizeIdx, { if (i != ReaderPrefs.sizeIdx) relayoutFor { ReaderPrefs.sizeIdx = i } })
            }.toTypedArray(), sizes = ReaderPrefs.sizes.map { it + 4f }))
            box.addView(heading("Font"))
            box.addView(row(*Family.entries.map { f ->
                Triple(f.label, f == ReaderPrefs.font, { if (f != ReaderPrefs.font) relayoutFor { ReaderPrefs.font = f } })
            }.toTypedArray(), faces = Family.entries.map { Fonts.get(it, ReaderPrefs.weights[ReaderPrefs.weightIdx]) }))
            box.addView(heading("Weight"))
            box.addView(row(*listOf("Regular", "Medium", "Heavy").mapIndexed { i, l ->
                Triple(l, i == ReaderPrefs.weightIdx, { if (i != ReaderPrefs.weightIdx) relayoutFor { ReaderPrefs.weightIdx = i } })
            }.toTypedArray(), faces = ReaderPrefs.weights.map { Fonts.get(ReaderPrefs.font, it) }))
            box.addView(heading("Letter edges"))
            box.addView(row(
                Triple("Normal", !ReaderPrefs.darker, { ReaderPrefs.darker = false }),
                Triple("Darker", ReaderPrefs.darker, { ReaderPrefs.darker = true }),
            ))
            box.addView(heading("Line spacing"))
            box.addView(row(
                Triple("Normal", !ReaderPrefs.relaxed, { if (ReaderPrefs.relaxed) relayoutFor { ReaderPrefs.relaxed = false } }),
                Triple("Relaxed", ReaderPrefs.relaxed, { if (!ReaderPrefs.relaxed) relayoutFor { ReaderPrefs.relaxed = true } }),
            ))
            box.addView(heading("Margin notes"))
            box.addView(row(
                Triple("Auto", ReaderPrefs.notesAuto, { if (!ReaderPrefs.notesAuto) relayoutFor { ReaderPrefs.notesAuto = true } }),
                Triple("Shown", !ReaderPrefs.notesAuto && ReaderPrefs.notes, { relayoutFor { ReaderPrefs.notesAuto = false; ReaderPrefs.notes = true } }),
                Triple("Hidden", !ReaderPrefs.notesAuto && !ReaderPrefs.notes, { relayoutFor { ReaderPrefs.notesAuto = false; ReaderPrefs.notes = false } }),
            ))
            if (layoutChanged) box.addView(TextView(this).apply {
                text = "Ink on this document was cleared because the text reflowed. Your sent comments are kept."
                textSize = 16f; setTextColor(Color.BLACK); setPadding(0, pad / 2, 0, 0)
            })
            box.addView(row(Triple("Done", false, { dlg.dismiss() })).apply { setPadding(0, pad, 0, 0) })
        }
        build()
        dlg.setContentView(box)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout((surface.width * 0.7f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        dlg.setOnDismissListener { updateLabels(); requestRedraw("settings closed", gc = true) }
        dlg.show()
    }

    private fun jumpTo(p: Int) {
        val n = doc?.pageCount ?: return
        val np = p.coerceIn(0, n - 1)
        if (np == page) return
        sendPendingInk(redraw = false)
        backPage = page
        page = np
        savePage()
        updateLabels()
        requestRedraw("jump")
    }

    private fun openContents() {
        if (diagram) return
        val dl = doc ?: return
        touchHelper?.setRawDrawingEnabled(false)
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val pad = (20 * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { setColor(Color.WHITE); setStroke((2 * d).toInt(), Color.BLACK); cornerRadius = 10 * d }
        }
        fun go(p: Int) { dlg.dismiss(); jumpTo(p) }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 18f; setTextColor(Color.BLACK); stateListAnimator = null; maxLines = 1
            background = GradientDrawable().apply { setColor(Color.WHITE); setStroke((1.5f * d).toInt(), Color.BLACK); cornerRadius = 6 * d }
            setOnClickListener { onClick() }
        }
        fun cell(w: Float) = LinearLayout.LayoutParams(0, (56 * d).toInt(), w).apply { setMargins((4 * d).toInt(), 0, (4 * d).toInt(), 0) }
        box.addView(LinearLayout(this).apply {
            addView(button("Start") { go(0) }, cell(1f))
            addView(button("End") { go(dl.pageCount - 1) }, cell(1f))
            backPage?.let { b -> addView(button("Back to page ${b + 1}") { go(b) }, cell(1.6f)) }
        })
        val field = EditText(this).apply {
            hint = "Page (1 to ${dl.pageCount})"; textSize = 18f; setTextColor(Color.BLACK); setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        }
        fun goField() { field.text.toString().toIntOrNull()?.let { go(it - 1) } }
        field.setOnEditorActionListener { _, _, _ -> goField(); true }
        box.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(0, pad / 2, 0, pad / 2)
            addView(field, cell(1.6f))
            addView(button("Go") { goField() }, cell(1f))
        })
        val heads = dl.contents()
        val current = heads.lastOrNull { it.page <= page }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var currentRow: View? = null
        if (heads.isEmpty()) list.addView(TextView(this).apply { text = "This document has no headings."; textSize = 18f; setTextColor(Color.BLACK) })
        for (h in heads) {
            val here = h === current
            val part = h.kind == Kind.H1
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(if (part) (8 * d).toInt() else (32 * d).toInt(), (10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt())
                setBackgroundColor(if (here) Color.BLACK else Color.WHITE)
                val fg = if (here) Color.WHITE else Color.BLACK
                addView(TextView(this@MainActivity).apply {
                    text = dl.headingText(h); textSize = if (part) 19f else 17f; setTextColor(fg)
                    typeface = if (part) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@MainActivity).apply { text = "${h.page + 1}"; textSize = 17f; setTextColor(fg); setPadding((12 * d).toInt(), 0, 0, 0) })
                setOnClickListener { go(h.page) }
            }
            if (here) currentRow = row
            list.addView(row)
        }
        val scroll = ScrollView(this).apply { addView(list); isVerticalScrollBarEnabled = true }
        box.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1 * d).toInt().coerceAtLeast(1)))
        box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        box.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1 * d).toInt().coerceAtLeast(1)))
        box.addView(LinearLayout(this).apply { setPadding(0, pad / 2, 0, 0); addView(button("Close") { dlg.dismiss() }, cell(1f)) })
        currentRow?.let { r -> scroll.post { scroll.scrollTo(0, (r.top - scroll.height / 3).coerceAtLeast(0)) } }
        dlg.setContentView(box)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout((surface.width * 0.8f).toInt(), (surface.height * 0.9f).toInt())
        dlg.setOnDismissListener { updateLabels(); requestRedraw("contents closed", gc = true) }
        dlg.show()
    }

    // pages before the first one whose layout changed keep their ink; the current page's content stays in view
    private fun reflow(reason: String) {
        val old = doc ?: return
        if (diagram) return
        sendPendingInk(redraw = false)
        val anchor = old.blocks.firstOrNull { it.page == page }?.id
        relayout(old.width, old.height)
        val nw = doc!!
        page = nw.blocks.firstOrNull { it.id == anchor }?.page ?: page
        savePage()
        val first = (0 until maxOf(old.pageCount, nw.pageCount)).firstOrNull { old.pageSig(it) != nw.pageSig(it) }
        if (first != null) {
            items.removeAll { it is InkStroke && it.page >= first }
            persist()
        }
        updateLabels()
        requestRedraw(reason, gc = true)
    }

    // auto shows the margin only on pages with comments; a press pins the opposite of this page, a second press returns to auto
    private fun pressNotes() {
        if (ReaderPrefs.notesAuto) { ReaderPrefs.notesAuto = false; ReaderPrefs.notes = doc?.notesOn(page) != true }
        else ReaderPrefs.notesAuto = true
        reflow("notes button")
    }

    private fun openDiagram() {
        if (doc == null || diagram) return
        sendPendingInk(redraw = false)
        diagramFrom = page; page = DIAGRAM; diagram = true
        bar.visibility = View.GONE; diagramBar.visibility = View.VISIBLE
        setStatus("Diagram: draw with the pen. Send diagram adds it as a comment on page ${diagramFrom + 1}; Cancel discards it.")
        Trace.event("diagram.open", "doc" to docId, "page" to diagramFrom)
        requestRedraw("diagram open", gc = true)
    }

    private fun closeDiagram(send: Boolean) {
        val strokes = items.filterIsInstance<InkStroke>().filter { it.page == DIAGRAM }
        if (send && strokes.isEmpty()) { setStatus("Nothing drawn yet. Draw with the pen, or Cancel."); return }
        if (send) sendDiagram(strokes)
        items.removeAll { it.page == DIAGRAM }
        persist()
        diagram = false; page = diagramFrom
        diagramBar.visibility = View.GONE; bar.visibility = View.VISIBLE
        updateLabels()
        if (!send) updateStatus()
        requestRedraw("diagram closed", gc = true)
    }

    private fun sendDiagram(strokes: List<InkStroke>) {
        val dl = doc ?: return
        val box = RectF(boundsOf(strokes[0])).also { b -> strokes.forEach { b.union(RectF(boundsOf(it))) } }
        val m = 30 * d
        val crop = Rect((box.left - m).toInt().coerceAtLeast(0), (box.top - m).toInt().coerceAtLeast(0),
            (box.right + m).toInt().coerceAtMost(dl.width), (box.bottom + m).toInt().coerceAtMost(dl.height))
        val bmp = Bitmap.createBitmap(crop.width(), crop.height(), Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply { drawColor(Color.WHITE); translate(-crop.left.toFloat(), -crop.top.toFloat()); strokes.forEach { drawStroke(this, it) } }
        val blks = dl.blocks.filter { it.page == diagramFrom }.take(2)
        val th = ReviewThread("t${System.currentTimeMillis()}", docId, null, diagramFrom, blks.joinToString(SEP) { it.text.take(160) },
            "diagram for page ${diagramFrom + 1}", blks.firstOrNull()?.top ?: 0f, dy = 0f, docV = Hub.version(docId))
        val msgId = "m${SystemClock.elapsedRealtimeNanos()}"
        val f = File(File(filesDir, "ink").apply { mkdirs() }, "$msgId.png")
        Trace.span("diagram.send", "doc" to docId, "strokes" to strokes.size) {
            Hub.postLater(th, Msg(msgId, "me", "diagram", null, f.path, 0)) {
                java.io.FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out); out.fd.sync() }
                bmp.recycle()
                JSONObject().put("png_file", f.path)
            }
        }
        Hub.save()
        setStatus("Diagram sent for page ${diagramFrom + 1}.")
    }

    private fun relayout(w: Int, h: Int) {
        doc = DocLayout(docMd, w, h, d, prevMd, redlineTag, notesMode(), ReaderPrefs.flippedFolds(docId), commentQuotes())
        page = page.coerceIn(0, doc!!.pageCount - 1)
    }

    private fun onSurfaceSize(w: Int, h: Int) {
        if (doc == null || doc!!.width != w || doc!!.height != h) {
            relayout(w, h)
            base = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            baseCanvas = Canvas(base!!)
        }
        setupRaw(w, h)
        handler.removeCallbacks(resumeRedraw)
        requestRedraw("surface changed")
    }

    private fun loadDoc() {
        items.clear(); sentStrokes.clear()
        File(filesDir, "session-$docId.json").delete()
        page = pagePrefs.getInt(docId, 0)
        items += Store.load(sessionFile, layoutKey())
        if (!sentFile.exists()) markSent(items.map { it.id })
        val sent = runCatching { sentFile.readLines().mapNotNull { it.trim().toLongOrNull() }.toSet() }.getOrDefault(emptySet())
        sentStrokes += items.map { it.id }.filter { it in sent }
        if (items.any { it is InkStroke && it.id !in sentStrokes }) { handler.removeCallbacks(flushInk); handler.postDelayed(flushInk, 2500) }
        val md = Hub.md(docId)
        docMd = md ?: "# ${Hub.docs[docId]?.title?.ifEmpty { null } ?: "Not downloaded yet"}\n\nThis document will appear when the tablet next reaches the hub."
        prevMd = Hub.prevMd(docId)
        redlineTag = Hub.docs[docId]?.redline?.let { "#$it" }
        loadedVersion = if (md == null) -1 else Hub.version(docId)
    }

    private fun onDocChanged() {
        val first = loadedVersion == -1
        sendPendingInk(redraw = false)
        loadDoc()
        persist()
        doc?.let { relayout(it.width, it.height) }
        if (!first) setStatus("Document updated" + (redlineTag?.let { " from $it" } ?: "") + ". Changes are underlined, removals struck through in red.")
        requestRedraw("doc changed", gc = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = intent.getStringExtra("doc") ?: return
        if (id == docId) return
        sendPendingInk(redraw = false)
        savePage()
        docId = id
        loadDoc()
        doc?.let { relayout(it.width, it.height) }
        Hub.markOpened(docId)
        setStatus("Opened by Claude: ${Hub.docs[docId]?.title ?: docId}")
        requestRedraw("opened by claude", gc = true)
    }

    private fun setupRaw(w: Int, h: Int) {
        if (!isOnyx) return
        val th = touchHelper ?: TouchHelper.create(surface, rawCallback).also { touchHelper = it }
        th.setLimitRect(Rect(0, 0, w, h), emptyList())
        if (!rawOpened) {
            th.openRawDrawing()
            runCatching { th.enableSideBtnErase(true) }
            rawOpened = true
        }
        applyPen()
    }

    private fun strokeWidthPx() = widths[widthIdx] * d / 2f * 1.5f

    private fun applyPen() {
        touchHelper?.let { th ->
            th.setStrokeWidth(strokeWidthPx())
            th.setStrokeColor(Color.BLACK)
            th.setStrokeStyle(if (style == Style.FOUNTAIN) TouchHelper.STROKE_STYLE_FOUNTAIN else TouchHelper.STROKE_STYLE_PENCIL)
            if (rawOpened) { th.setRawDrawingEnabled(false); th.setRawDrawingEnabled(true) }
        }
        updateLabels()
    }

    private fun updateLabels() {
        if (!::pageBtn.isInitialized) return
        pageBtn.text = "${page + 1}/${doc?.pageCount ?: 1}"
        val on = doc?.notesOn(page) == true
        notesBtn.text = when { ReaderPrefs.notesAuto -> "Notes"; ReaderPrefs.notes -> "Notes on"; else -> "Notes off" }
        (notesBtn.background as GradientDrawable).setColor(if (on) Color.BLACK else Color.WHITE)
        notesBtn.setTextColor(if (on) Color.WHITE else Color.BLACK)
    }

    private fun setStatus(s: String) = runOnUiThread { status.text = s }

    private fun updateStatus() {
        if (recorder.active || diagram) return
        val n = Hub.threads.values.count { it.doc == docId }
        setStatus(Hub.statusLine() + " · $n threads. Pen: comment. Hold: voice. Tap left or right half: page.")
    }

    private val rawCallback = object : RawInputCallback() {
        override fun onBeginRawDrawing(b: Boolean, p: TouchPoint) { palm(true); lastPen = SystemClock.uptimeMillis(); handler.removeCallbacks(flushInk) }
        override fun onEndRawDrawing(b: Boolean, p: TouchPoint) { palm(false); lastPen = SystemClock.uptimeMillis() }
        override fun onRawDrawingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawDrawingTouchPointListReceived(list: TouchPointList) {
            val pts = list.points.map { Pt(it.x, it.y, (it.pressure / maxPressure).coerceIn(0f, 1f), it.timestamp) }
            runOnUiThread { commitStroke(pts) }
        }
        override fun onBeginRawErasing(b: Boolean, p: TouchPoint) { palm(true) }
        override fun onEndRawErasing(b: Boolean, p: TouchPoint) { palm(false) }
        override fun onRawErasingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawErasingTouchPointListReceived(list: TouchPointList) {
            val pts = list.points.map { PointF(it.x, it.y) }
            runOnUiThread { eraseAlong(pts) }
        }
    }

    private fun palm(penDown: Boolean) {
        if (!isOnyx) return
        runCatching {
            if (penDown) EpdController.setAppCTPDisableRegion(this, arrayOf(Rect(0, 0, surface.width, surface.height)))
            else EpdController.appResetCTPDisableRegion(this)
        }
    }

    private fun onTouch(e: MotionEvent): Boolean = when (e.getToolType(0)) {
        MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> true
        else -> onFinger(e)
    }

    private fun onFinger(e: MotionEvent): Boolean {
        if (diagram) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { fingerDown = PointF(e.x, e.y); fingerMoved = false; handler.postDelayed(holdToRecord, 450) }
            MotionEvent.ACTION_POINTER_DOWN -> { handler.removeCallbacks(holdToRecord); fingerMoved = true }
            MotionEvent.ACTION_MOVE -> {
                val s = fingerDown ?: return true
                if (!recorder.active && hypot(e.x - s.x, e.y - s.y) > 24 * d) { fingerMoved = true; handler.removeCallbacks(holdToRecord) }
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(holdToRecord)
                val s = fingerDown ?: return true
                when {
                    recorder.active -> stopRecording()
                    !fingerMoved -> tap(s.x, s.y)
                    abs(e.x - s.x) > 80 * d && abs(e.x - s.x) > abs(e.y - s.y) -> turn(if (e.x < s.x) 1 else -1)
                }
                fingerDown = null
            }
            MotionEvent.ACTION_CANCEL -> { handler.removeCallbacks(holdToRecord); if (recorder.active) stopRecording(); fingerDown = null }
        }
        return true
    }

    private fun commitStroke(pts: List<Pt>) {
        val dl = doc ?: return
        if (pts.isEmpty()) return
        val cy = pts.map { it.y }.average().toFloat()
        val s = InkStroke(SystemClock.elapsedRealtimeNanos(), page, dl.blockAt(page, cy)?.id ?: -1, style, strokeWidthPx(), pts)
        items += s
        drawStroke(baseCanvas!!, s)
        Store.append(sessionFile, s, layoutKey())
        handler.removeCallbacks(flushInk)
        handler.postDelayed(flushInk, 2500)
    }

    private fun eraseAlong(pts: List<PointF>) {
        val r = 14 * d
        val hit = items.filter { it is InkStroke && it.page == page && it.pts.any { p -> pts.any { q -> hypot(p.x - q.x, p.y - q.y) < r } } }
        if (hit.isEmpty()) return
        items.removeAll(hit.toSet())
        persist()
        requestRedraw("erase")
    }

    private fun undo() {
        val last = items.lastOrNull { it.page == page } ?: return
        items.remove(last)
        persist()
        requestRedraw("undo")
    }

    private fun turn(delta: Int) {
        if (diagram) return
        val n = doc?.pageCount ?: return
        val np = (page + delta).coerceIn(0, n - 1)
        if (np == page) return
        sendPendingInk(redraw = false)
        page = np
        savePage()
        requestRedraw("page turn")
    }

    private fun tap(x: Float, y: Float) {
        if (diagram) return
        cardRects.firstOrNull { it.first.contains(x, y) }?.let { (_, id) ->
            startActivity(Intent(this, ThreadActivity::class.java).putExtra("thread", id)); return
        }
        doc?.foldAt(page, x, y)?.let { toggleFold(it); return }
        turn(if (x < surface.width / 2f) -1 else 1)
    }

    // only ink below the fold moves, so ink above it on this page and earlier pages stays
    private fun toggleFold(b: Block) {
        val key = b.group ?: return
        sendPendingInk(redraw = false)
        items.removeAll { it is InkStroke && (it.page > b.page || (it.page == b.page && (it.pts.maxOfOrNull { p -> p.y } ?: 0f) > b.top)) }
        persist()
        ReaderPrefs.flipFold(docId, key)
        doc?.let { relayout(it.width, it.height) }
        page = doc?.blocks?.firstOrNull { it.kind == Kind.DETAILS && it.group == key }?.page ?: page
        Trace.event("fold.toggle", "doc" to docId, "open" to !b.open)
        requestRedraw("fold toggled", gc = true)
    }

    // --- async send ---

    private class Group(val page: Int, val strokes: MutableList<InkStroke>, val box: RectF)

    /** The strokes are already on the panel, so a send only needs the margin repainted for its new card. */
    private fun sendPendingInk(redraw: Boolean = true) {
        handler.removeCallbacks(flushInk)
        val pending = items.filterIsInstance<InkStroke>().filter { it.id !in sentStrokes && it.page != DIAGRAM }
        if (pending.isEmpty()) return
        // ink left unsent by a previous run can be found before the page is laid out
        val dl = doc ?: run { handler.postDelayed(flushInk, 1000); return }
        val b = base ?: run { handler.postDelayed(flushInk, 1000); return }
        val span = Trace.start("ink.send", null, "doc" to docId, "strokes" to pending.size, "pen_up_ms" to (SystemClock.uptimeMillis() - lastPen))
        val prevSpan = Trace.enter(span)
        try { sendGroups(dl, b, pending, span) } finally { Trace.exit(prevSpan); span.end() }
        Hub.save()
        if (redraw) requestMargin()
    }

    private fun sendGroups(dl: DocLayout, b: Bitmap, pending: List<InkStroke>, span: Trace.Span) {
        val gap = 6 * d * 2.6f
        val groups = mutableListOf<Group>()
        for (s in pending) {
            val box = RectF(boundsOf(s))
            val near = groups.filter { it.page == s.page && RectF(it.box).apply { inset(-gap, -gap) }.intersects(box.left, box.top, box.right, box.bottom) }
            val g = Group(s.page, mutableListOf(s), box)
            for (n in near) { g.strokes += n.strokes; g.box.union(n.box); groups.remove(n) }
            groups += g
        }
        for (g in groups) {
            val crop = Rect(0, (g.box.top - 30 * d).toInt().coerceAtLeast(0), b.width, (g.box.bottom + 30 * d).toInt().coerceAtMost(b.height))
            // render only the crop's strip of the page rather than a second full-screen bitmap
            val bmp = Bitmap.createBitmap(crop.width(), crop.height(), Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply { translate(0f, -crop.top.toFloat()); render(this, g.page, cards = false) }
            val blks = dl.blocksIn(g.page, g.box.top, g.box.bottom)
            val anchor = if (blks.size == 1) "block ${blks[0].id}" else "blocks ${blks.first().id}-${blks.last().id}"
            val th = ReviewThread("t${System.currentTimeMillis()}${groups.indexOf(g)}", docId, null, g.page, blks.joinToString(SEP) { it.text.take(160) }, anchor, g.box.top,
                dy = g.box.top - blks.first().top, docV = Hub.version(docId))
            val msgId = "m${SystemClock.elapsedRealtimeNanos()}"
            val f = File(File(filesDir, "ink").apply { mkdirs() }, "$msgId.png")
            val ids = g.strokes.map { it.id }
            Hub.postLater(th, Msg(msgId, "me", "ink", null, f.path, 0), onQueued = { markSent(ids) }) {
                java.io.FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out); out.fd.sync() }
                bmp.recycle()
                JSONObject().put("png_file", f.path)
            }
            sentStrokes += ids
        }
        span.attr("groups", groups.size)
    }

    private fun recentThread(): ReviewThread? =
        Hub.threads.values.lastOrNull { it.doc == docId && it.page == page && System.currentTimeMillis() - it.created < 60_000 && it.msgs.size == 1 && it.msgs[0].kind == "ink" }

    private fun voiceAnchor(): PointF {
        val dl = doc!!
        val last = items.lastOrNull { it.page == page && it is InkStroke } as InkStroke?
        val y = last?.let { boundsOf(it).centerY().toFloat() } ?: (dl.height / 2f)
        return PointF(dl.marginXOf(page) + 40 * d, y.coerceIn(40 * d, dl.height - 40 * d))
    }

    private fun startRecording(x: Float, y: Float, attachTo: ReviewThread?) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); setStatus("Microphone permission needed for voice notes."); return
        }
        if (recorder.active) return
        recAnchor = PointF(x, y); recThread = attachTo
        Trace.event("voice.record.start", "doc" to docId, "attach" to (attachTo?.label ?: ""))
        showRecording(true)
        recorder.start { err -> showRecording(false); setStatus(err) }
    }

    private fun stopRecording() {
        val res = recorder.stop()
        showRecording(false)
        if (res == null) { Trace.event("voice.record.discarded", "doc" to docId, "reason" to "too short"); setStatus("Too short. Hold, speak, then release."); return }
        val (f, dur) = res
        val dl = doc ?: return
        val a = recAnchor!!
        val th = recThread ?: run {
            val blk = dl.blockAt(page, a.y)
            ReviewThread("t${System.currentTimeMillis()}", docId, null, page, blk?.text?.take(160) ?: "", blk?.let { "block ${it.id}" } ?: "", a.y,
                dy = blk?.let { a.y - it.top } ?: 0f, docV = Hub.version(docId))
        }
        Trace.span("voice.send", "doc" to docId, "dur_ms" to dur, "bytes" to f.length(), "attached" to (recThread != null)) {
            Hub.post(th, Msg("m${SystemClock.elapsedRealtimeNanos()}", "me", "voice", null, f.path, dur), JSONObject().put("audio_file", f.path))
        }
        Hub.save()
        setStatus("Voice note sent (${fmt(dur)})" + (if (recThread != null) " with your ink" else "") + ". Transcribing on the hub...")
        requestMargin()
    }

    private fun showRecording(on: Boolean) {
        (talkBtn.background as GradientDrawable).setColor(if (on) Color.BLACK else Color.WHITE)
        talkBtn.setTextColor(if (on) Color.WHITE else Color.BLACK)
        talkBtn.text = if (on) "● REC" else "Hold: talk"
        val r = Rect(0, 0, surface.width, (56 * d).toInt())
        val c = surface.holder.lockCanvas(r) ?: return
        base?.let { c.drawBitmap(it, 0f, 0f, null) }
        if (on) {
            c.drawRect(r, Paint().apply { color = Color.BLACK })
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 24 * d; typeface = Typeface.DEFAULT_BOLD }
            val label = "●  RECORDING  ·  release to save"
            c.drawText(label, r.centerX() - tp.measureText(label) / 2, r.centerY() + 8 * d, tp)
        }
        surface.holder.unlockCanvasAndPost(c)
        if (on) setStatus("● RECORDING 0:00   release to save")
    }

    // --- rendering ---

    private fun render(c: Canvas, p: Int, cards: Boolean = true) {
        if (p == DIAGRAM) {
            c.drawColor(Color.WHITE)
            val hint = "Diagram for page ${diagramFrom + 1}. Draw with the pen, then Send diagram."
            c.drawText(hint, 24 * d, 30 * d, TextPaint(cardText).apply { textSize = 15 * d })
            for (it in items) if (it.page == p && it is InkStroke) drawStroke(c, it)
            cardRects.clear()
            return
        }
        doc?.draw(c, p)
        if (c === baseCanvas) { cardText.typeface = ReaderPrefs.face; cardHead.typeface = ReaderPrefs.boldFace }
        for (it in items) if (it.page == p && it is InkStroke) drawStroke(c, it)
        if (cards && doc?.notesOn(p) == true) drawCards(c, p) else if (cards) cardRects.clear()
        if (c === baseCanvas && ReaderPrefs.darker) Trace.span("darken") { base?.let { Edges.darken(it) } }
    }

    private fun drawCards(c: Canvas, p: Int) {
        val dl = doc ?: return
        cardRects.clear()
        val x0 = dl.marginXOf(p) + 8 * d
        val w = (dl.width - x0 - 8 * d).toInt()
        val pad = 6 * d
        var lastBottom = 0f
        val visible = Hub.threads.values.filter { it.doc == docId }.mapNotNull { t ->
            // cards follow their block: pages reflow as the margin comes and goes
            val blk = dl.blockForQuote(t.quote.substringBefore(SEP))
            if ((blk?.page ?: t.page) != p) null else t to (blk?.let { it.top + t.dy } ?: t.y)
        }.sortedBy { it.second }
        for ((t, y) in visible) {
            val head = "#${t.label ?: "…"}  " + when (t.status) { "replied" -> "Claude replied"; "updated" -> "✓ updated"; "update requested", "updating" -> "updating…"; "waiting" -> "waiting for the session"; else -> if (t.msgs.any { it.author == "claude" }) "" else "sent" }
            val body = Hub.summary(t)
            val hl = StaticLayout.Builder.obtain(head, 0, head.length, cardHead, (w - 2 * pad).toInt()).build()
            val bl = StaticLayout.Builder.obtain(body, 0, body.length, cardText, (w - 2 * pad).toInt())
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY).setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setMaxLines(9).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
            val h = hl.height + bl.height + 3 * pad
            val top = maxOf(y, lastBottom + 6 * d)
            val r = RectF(x0, top, x0 + w, top + h)
            c.drawRoundRect(r, 6 * d, 6 * d, cardFill)
            c.drawRoundRect(r, 6 * d, 6 * d, cardBorder)
            if (t.status == "replied") c.drawRect(r.left, r.top, r.left + 6f, r.bottom, Paint().apply { color = Color.BLACK })
            c.save(); c.translate(r.left + pad, r.top + pad); hl.draw(c); c.translate(0f, hl.height + pad); bl.draw(c); c.restore()
            cardRects += r to t.id
            lastBottom = r.bottom
        }
    }

    private fun fullRedraw(gc: Boolean = false, reason: String = "other") {
        val c = baseCanvas ?: return
        Trace.span("redraw", "kind" to "full", "reason" to reason, "gc" to gc, "doc" to docId, "page" to page) {
            render(c, page)
            cardsSig = cardsSignature()
            if (gc && isOnyx) runCatching { EpdController.applyGCOnce() }
            blit(null)
            if (isOnyx && rawOpened) {
                touchHelper?.setRawDrawingEnabled(false)
                touchHelper?.setRawDrawingEnabled(true)
            }
        }
        updateLabels()
    }

    private fun blit(r: Rect?) {
        val b = base ?: return
        val c = (if (r != null) surface.holder.lockCanvas(r) else surface.holder.lockCanvas()) ?: return
        c.drawBitmap(b, 0f, 0f, null)
        surface.holder.unlockCanvasAndPost(c)
    }

    private fun drawStroke(c: Canvas, s: InkStroke) {
        val pts = s.pts
        if (pts.size == 1) {
            ink.style = Paint.Style.FILL; c.drawCircle(pts[0].x, pts[0].y, s.width / 2, ink); ink.style = Paint.Style.STROKE; return
        }
        if (s.style == Style.PENCIL) {
            val path = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                for (i in 1 until pts.size) { val a = pts[i - 1]; val b = pts[i]; quadTo(a.x, a.y, (a.x + b.x) / 2, (a.y + b.y) / 2) }
                lineTo(pts.last().x, pts.last().y)
            }
            ink.strokeWidth = s.width
            c.drawPath(path, ink)
        } else {
            for (i in 1 until pts.size) {
                val a = pts[i - 1]; val b = pts[i]
                ink.strokeWidth = s.width * (0.4f + 1.1f * (a.p + b.p) / 2f)
                c.drawLine(a.x, a.y, b.x, b.y, ink)
            }
        }
    }

    private fun boundsOf(s: InkStroke): Rect {
        val pad = (s.width * 2 + 4).toInt()
        return Rect(s.pts.minOf { it.x }.toInt() - pad, s.pts.minOf { it.y }.toInt() - pad, s.pts.maxOf { it.x }.toInt() + pad, s.pts.maxOf { it.y }.toInt() + pad)
    }

    private fun persist() {
        if (docId.isEmpty()) return
        Store.rewrite(sessionFile, items.toList(), layoutKey())
        savePage()
    }

    private fun savePage() { if (docId.isNotEmpty() && page >= 0) pagePrefs.edit().putInt(docId, page).apply() }

    override fun onResume() {
        super.onResume()
        if (rawOpened) { touchHelper?.setRawDrawingEnabled(true); handler.postDelayed(resumeRedraw, 400) }
    }

    override fun onPause() {
        handler.removeCallbacks(resumeRedraw)
        sendPendingInk(redraw = false)
        savePage()
        Hub.markOpened(docId)
        if (rawOpened) touchHelper?.setRawDrawingEnabled(false)
        if (recorder.active) stopRecording()
        super.onPause()
    }

    override fun onDestroy() {
        Hub.unlisten(hubListener)
        recorder.release()
        touchHelper?.closeRawDrawing()
        super.onDestroy()
    }
}
