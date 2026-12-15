package xyz.gripdev.reader

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.hypot

/** One todo's own page: its title, then a body of Claude's detail and notes with an endless ink canvas over and below them. */
class NoteActivity : Activity() {
    private val d by lazy { resources.displayMetrics.density }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var item: TodoItem
    private lateinit var surface: SurfaceView
    private lateinit var title: TextView
    private lateinit var titleInk: ImageView
    private lateinit var meta: TextView
    private var doc: DocLayout? = null
    private var noteLayouts: List<Pair<Float, android.text.StaticLayout>> = emptyList()
    private var bodySig = ""
    private val gate by lazy { PenGate(handler) { reasons -> settledRedraw(reasons) } }
    // subtasks: ruled lines between Claude's text and the free canvas, frozen while the pen is writing
    private var subs: List<TodoItem> = emptyList()
    private var subTop = 0f
    private var subRows = 0
    private val pendingSub = HashMap<Int, String>()
    private val subRowH get() = 84 * d
    private val subHead get() = 52 * d
    private val rowsTop get() = subTop + subHead
    private val canvasTop get() = rowsTop + subRows * subRowH
    private val subPaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f * resources.displayMetrics.scaledDensity; typeface = Fonts.get(Family.ATKINSON, 500) } }
    private val subHeadPaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20f * resources.displayMetrics.scaledDensity; typeface = Fonts.get(Family.ATKINSON, 700) } }
    private val subRule = Paint().apply { color = 0xFFBDBDBD.toInt(); strokeWidth = 1f }
    private lateinit var status: TextView
    private lateinit var colourBar: View
    private lateinit var check: View
    private lateinit var ageLabel: TextView

    private var touchHelper: TouchHelper? = null
    private var rawOpened = false
    private var maxPressure = 4096f
    private var base: Bitmap? = null
    private var baseCanvas: Canvas? = null
    // the canvas moves a screen at a time; strokes are stored in page coordinates
    private var screen = 0
    private var fingerDown: PointF? = null
    private val stylusPts = ArrayList<Pt>()

    private val penWidth get() = 2.2f * d
    // one screen per detail page, so the rendered detail and the ink share page coordinates
    private val step get() = (base?.height ?: surface.height).coerceAtLeast(1)
    private val offset get() = screen * step

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val dot = Paint().apply { color = 0xFFCFCFCF.toInt() }
    private val small by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f * resources.displayMetrics.scaledDensity; color = 0xFF616161.toInt(); textAlign = Paint.Align.RIGHT } }

    private val todosListener: () -> Unit = {
        val live = Todos.items[item.id]
        if (live == null || live.deleted) finish() else { item = live; updateHeader(); if (buildBody()) gate.request("detail changed") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Todos.init(this)
        item = Todos.items[intent.getStringExtra("id")] ?: run { finish(); return }
        if (isOnyx) maxPressure = runCatching { EpdController.getMaxTouchPressure() }.getOrDefault(4096f).takeIf { it > 0 } ?: 4096f
        buildUi()
        Todos.listen(todosListener)
        Trace.event("todo.notes.open", "todo" to item.id, "strokes" to item.noteStrokes.size)
    }

    private fun button(label: String, into: LinearLayout, size: Float = 16f, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = size; setTextColor(Color.BLACK)
        background = GradientDrawable().apply { setColor(Color.WHITE); setStroke((1.5f * d).toInt(), Color.BLACK); cornerRadius = 6 * d }
        stateListAnimator = null; minWidth = 0; minimumWidth = 0; setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
        setOnClickListener { onClick() }
        into.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (46 * d).toInt()).apply { setMargins(0, 0, (8 * d).toInt(), 0) })
    }

    private fun buildUi() {
        val pad = (16 * d).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (4 * d).toInt()) }
        root.addView(bar)
        val pageTitle = Todos.allPages().firstOrNull { it.id == item.page }?.title ?: "List"
        button("‹ $pageTitle", bar) { finish() }
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        button("Undo", bar) { undo() }
        button("To Claude", bar) {
            flushNotes()
            Todos.flushInk(d)
            Todos.handoff(item)
            status.text = "Sent to Claude with this page."
        }
        button("Delete", bar) { flushNotes(); Todos.delete(item); finish() }

        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, (6 * d).toInt(), pad, (6 * d).toInt()) }
        root.addView(head)
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(titleRow)
        colourBar = View(this)
        titleRow.addView(colourBar, LinearLayout.LayoutParams((20 * d).toInt(), (60 * d).toInt()).apply { setMargins(0, 0, (4 * d).toInt(), 0) })
        check = object : View(this) {
            override fun onDraw(c: Canvas) { Todos.drawCheck(c, width / 2f, height / 2f, d, item.done) }
        }.apply { setOnClickListener { Trace.event("todo.check", "todo" to item.id, "done" to !item.done); Todos.setDone(item, !item.done) } }
        titleRow.addView(check, LinearLayout.LayoutParams((56 * d).toInt(), (56 * d).toInt()))
        title = TextView(this).apply { textSize = 30f; setTextColor(Color.BLACK); typeface = Fonts.get(Family.ATKINSON, 650) }
        titleRow.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        ageLabel = TextView(this).apply { textSize = 19f; typeface = Fonts.get(Family.ATKINSON, 700); setPadding((12 * d).toInt(), 0, (4 * d).toInt(), 0) }
        titleRow.addView(ageLabel)
        titleInk = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_START }
        head.addView(titleInk, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        meta = TextView(this).apply { textSize = 15f; setTextColor(0xFF616161.toInt()); setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt()) }
        head.addView(meta)
        val due = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(due)
        due.addView(TextView(this).apply { text = "Due"; textSize = 15f; setTextColor(Color.BLACK); setPadding(0, 0, (10 * d).toInt(), 0) })
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.UK)
        fun inDays(n: Int) = iso.format(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, n) }.time)
        fun next(dow: Int) = iso.format(Calendar.getInstance().apply { do { add(Calendar.DAY_OF_YEAR, 1) } while (get(Calendar.DAY_OF_WEEK) != dow) }.time)
        button("None", due, 14f) { Todos.setDue(item, null) }
        button("Today", due, 14f) { Todos.setDue(item, inDays(0)) }
        button("Tomorrow", due, 14f) { Todos.setDue(item, inDays(1)) }
        button("Saturday", due, 14f) { Todos.setDue(item, next(Calendar.SATURDAY)) }
        button("Next Monday", due, 14f) { Todos.setDue(item, next(Calendar.MONDAY)) }

        root.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1.5f * d).toInt().coerceAtLeast(1)))
        surface = SurfaceView(this).apply { holder.setFormat(PixelFormat.RGBA_8888) }
        root.addView(surface, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1 * d).toInt().coerceAtLeast(1)))
        status = TextView(this).apply { textSize = 14f; setTextColor(Color.BLACK); setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (8 * d).toInt()) }
        root.addView(status)
        setContentView(root)
        updateHeader()
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hgt: Int) { onSurfaceSize(w, hgt) }
            override fun surfaceDestroyed(h: SurfaceHolder) {}
        })
        surface.setOnTouchListener { _, e -> onTouch(e) }
        surface.setOnHoverListener { _, e -> if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) gate.touch(); false }
    }

    private fun updateHeader() {
        val it = item
        title.text = it.text ?: if (it.strokes.isEmpty()) "" else "Reading your handwriting…"
        val b = it.inkBounds()
        if (b != null && !it.showsText()) {
            val m = 8 * d
            val bmp = Bitmap.createBitmap((b.width() + 2 * m).toInt().coerceAtLeast(8), (b.height() + 2 * m).toInt().coerceAtLeast(8), Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply { drawColor(Color.WHITE); translate(m - b.left, m - b.top); it.strokes.forEach { s -> drawInk(this, s, ink) } }
            titleInk.setImageBitmap(bmp); titleInk.visibility = View.VISIBLE
        } else titleInk.visibility = View.GONE
        val fmt = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.UK)
        val days = (System.currentTimeMillis() - it.created) / 86_400_000L
        val age = when (days) { 0L -> "today"; 1L -> "yesterday"; else -> "$days days ago" }
        val due = it.due?.let { d -> runCatching { "due " + fmt.format(java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.UK).parse(d)!!) }.getOrDefault("due $d") }
        val pageTitle = Todos.allPages().firstOrNull { p -> p.id == it.page }?.title ?: it.page
        val sync = when {
            it.noteStrokes.isEmpty() -> null
            it.noteRev > it.noteSentRev -> "notes not sent yet"
            else -> "notes sent"
        }
        val line = listOfNotNull(if (it.n > 0) "T${it.n}" else null, pageTitle, "added ${fmt.format(java.util.Date(it.created))} ($age)", due,
            if (it.done) "done" else null, if (it.author == "claude") "added by Claude" else null, sync).joinToString(" · ")
        val cat = it.color?.let { k -> Todos.COLORS[k]?.let { c -> k to c } }
        meta.text = if (cat == null) line else android.text.SpannableStringBuilder().apply {
            append("● ${cat.first}", android.text.style.ForegroundColorSpan(cat.second), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append(" · ").append(line)
        }
        val catColour = it.color?.let { k -> Todos.COLORS[k] }
        colourBar.setBackgroundColor(catColour ?: Color.TRANSPARENT)
        (colourBar.parent as View).setBackgroundColor(catColour?.let { c -> Todos.tint(c) } ?: Color.TRANSPARENT)
        check.invalidate()
        val (ageText, ageColour) = Todos.age(it)
        ageLabel.text = if (it.done) "" else ageText
        ageLabel.setTextColor(ageColour)
        status.text = Hub.statusLine() + " · Pen: notes and diagrams · Swipe up or down: a screen · screen ${screen + 1}"
    }

    // --- canvas ---

    private fun onSurfaceSize(w: Int, h: Int) {
        if (base?.width != w || base?.height != h) {
            base = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            baseCanvas = Canvas(base!!)
            bodySig = ""
        }
        buildBody()
        setupRaw(w, h)
        redraw("surface")
    }

    private fun redraw(reason: String) {
        val c = baseCanvas ?: return
        Trace.span("redraw", "kind" to "todo.notes", "reason" to reason, "screen" to screen) {
            val top = offset.toFloat(); val bottom = top + c.height
            val dl = doc
            if (dl != null && screen < dl.pageCount) dl.draw(c, screen) else c.drawColor(Color.WHITE)
            val textEnd = canvasTop
            // dots only where there is no text, so the grid never sits under words
            val g = 32 * d
            var y = (g - offset % g) % g
            while (y < c.height) {
                if (top + y > textEnd + g) { var x = g; while (x < c.width) { c.drawCircle(x, y, 1.2f * d, dot); x += g } }
                y += g
            }
            for ((ny, l) in noteLayouts) {
                if (ny + l.height < top || ny > bottom) continue
                c.save(); c.translate(c.width * 0.06f, ny - top); l.draw(c); c.restore()
            }
            drawSubs(c, top)
            ink.color = Color.BLACK
            item.noteStrokes.forEach { s -> val b = s.bounds(); if (b.bottom >= top && b.top <= bottom) drawInk(c, s, ink, -top) }
            c.drawText("screen ${screen + 1} · swipe up for more room", c.width - 12 * d, c.height - 8 * d, small)
            blit()
            if (isOnyx && rawOpened) { touchHelper?.setRawDrawingEnabled(false); touchHelper?.setRawDrawingEnabled(true) }
        }
        updateHeader()
    }

    private fun endOf(dl: DocLayout) = dl.blocks.filter { it.page == dl.pageCount - 1 }.maxOfOrNull { it.bottom } ?: 0f

    /** Lays out Claude's detail (as a reader doc) and dated notes for the body; true when it changed. */
    private fun buildBody(): Boolean {
        val w = base?.width ?: return false
        val h = base?.height ?: return false
        val claude = item.notes.filter { it.author == "claude" }
        val kids = Todos.children(item.id)
        val sig = "${w}x$h|${item.detail}|" + claude.joinToString("|") { "${it.at}${it.text}" } + "|" +
            kids.joinToString("|") { "${it.id}${it.done}${it.text}${it.strokes.size}${it.showsText()}" }
        if (sig == bodySig) return false
        bodySig = sig
        doc = item.detail?.let { md -> runCatching { DocLayout(md, w, h, d, mode = NotesMode.OFF) }.getOrNull() }
        var y = doc?.let { (it.pageCount - 1) * step + endOf(it) + 28 * d } ?: (24 * d)
        val tw = (w * 0.88f).toInt()
        val fmt = java.text.SimpleDateFormat("EEE d MMM HH:mm", java.util.Locale.UK)
        val out = ArrayList<Pair<Float, android.text.StaticLayout>>()
        for (n in claude) {
            val text = android.text.SpannableStringBuilder().apply {
                append("Claude", android.text.style.ForegroundColorSpan(PURPLE_NOTE), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val s = length
                append("  ${fmt.format(java.util.Date(n.at))}\n")
                setSpan(android.text.style.ForegroundColorSpan(0xFF616161.toInt()), s, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append(n.text)
            }
            val l = android.text.StaticLayout.Builder.obtain(text, 0, text.length, notePaint, tw).setLineSpacing(0f, 1.15f).build()
            out += y to l
            y += l.height + 22 * d
        }
        noteLayouts = out
        subTop = y + 8 * d
        if (pendingSub.isEmpty()) subs = kids
        subRows = maxOf(3, subs.size + 2)
        Trace.event("todo.notes.body", "todo" to item.id, "detail" to (item.detail?.length ?: 0), "pages" to (doc?.pageCount ?: 0), "notes" to claude.size)
        return true
    }

    private val notePaint by lazy { android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = ReaderPrefs.body * d; typeface = Fonts.get(Family.ATKINSON, 450) } }

    private fun blit() {
        val b = base ?: return
        val c = surface.holder.lockCanvas() ?: return
        c.drawBitmap(b, 0f, 0f, null)
        surface.holder.unlockCanvasAndPost(c)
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
        th.setStrokeWidth(penWidth)
        th.setStrokeColor(Color.BLACK)
        th.setStrokeStyle(TouchHelper.STROKE_STYLE_FOUNTAIN)
        th.setRawDrawingEnabled(false); th.setRawDrawingEnabled(true)
    }

    private val rawCallback = object : RawInputCallback() {
        override fun onBeginRawDrawing(b: Boolean, p: TouchPoint) { gate.down = true; gate.touch(); palm(true); handler.removeCallbacks(flush) }
        override fun onEndRawDrawing(b: Boolean, p: TouchPoint) { gate.down = false; gate.touch(); palm(false) }
        override fun onRawDrawingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawDrawingTouchPointListReceived(list: TouchPointList) {
            val pts = list.points.map { Pt(it.x, it.y, (it.pressure / maxPressure).coerceIn(0f, 1f), it.timestamp) }
            runOnUiThread { commit(pts) }
        }
        override fun onBeginRawErasing(b: Boolean, p: TouchPoint) { gate.down = true; gate.touch(); palm(true) }
        override fun onEndRawErasing(b: Boolean, p: TouchPoint) { gate.down = false; gate.touch(); palm(false) }
        override fun onRawErasingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawErasingTouchPointListReceived(list: TouchPointList) {
            val pts = list.points.map { PointF(it.x, it.y) }
            runOnUiThread { erase(pts) }
        }
    }

    private fun palm(penDown: Boolean) {
        if (!isOnyx) return
        runCatching {
            if (penDown) EpdController.setAppCTPDisableRegion(this, arrayOf(Rect(0, 0, surface.width, surface.height)))
            else EpdController.appResetCTPDisableRegion(this)
        }
    }

    private val flush = Runnable {
        flushNotes()
        if (pendingSub.isNotEmpty() || subs.any { it.inkRev > it.sentRev }) {
            Todos.flushInk(d)
            gate.request("subtasks settled")
        }
    }

    /** Once the pen is quiet; new subtask lines only snap into the list if that doesn't move them. */
    private fun settledRedraw(reasons: List<String>) {
        val kids = Todos.children(item.id)
        if (pendingSub.all { (row, id) -> kids.getOrNull(row)?.id == id }) pendingSub.clear()
        bodySig = ""
        buildBody()
        Trace.event("redraw.coalesced", "kind" to "todo.notes", "coalesced" to reasons.size, "reasons" to reasons.joinToString())
        redraw("coalesced")
    }

    private fun drawSubs(c: Canvas, top: Float) {
        val w = c.width.toFloat()
        subHeadPaint.color = Color.BLACK
        c.drawText("Subtasks", 66 * d, subTop + subHead * 0.7f - top, subHeadPaint)
        for (i in 0 until subRows) {
            val rt = rowsTop + i * subRowH - top
            if (rt > c.height || rt + subRowH < 0) continue
            c.drawLine(58 * d, rt + subRowH - 1, w - 16 * d, rt + subRowH - 1, subRule)
            val it = pendingSub[i]?.let { id -> Todos.items[id] } ?: subs.getOrNull(i) ?: continue
            val mid = rt + subRowH / 2
            Todos.drawCheck(c, 42 * d, mid, d, it.done)
            val grey = 0xFF757575.toInt()
            if (it.showsText() && pendingSub[i] == null) {
                subPaint.color = if (it.done) grey else Color.BLACK
                c.drawText(it.text!!, 66 * d, mid + subPaint.textSize * 0.36f, subPaint)
            } else {
                ink.color = if (it.done) grey else Color.BLACK
                it.strokes.forEach { s -> drawInk(c, s, ink, rt) }
                if (it.strokes.isEmpty()) it.text?.let { t -> subPaint.color = Color.BLACK; c.drawText(t, 66 * d, mid + subPaint.textSize * 0.36f, subPaint) }
            }
        }
    }

    private fun subRowAt(pageY: Float): Int? = if (pageY >= rowsTop && pageY < canvasTop) ((pageY - rowsTop) / subRowH).toInt() else null

    private fun toggleSub(row: Int) {
        val it = subs.getOrNull(row) ?: return
        Todos.setDone(it, !it.done)
        bodySig = ""; buildBody(); redraw("subtask ticked")
    }

    /** Pen on a subtask line: a tap in the box or a strike ticks it, anything else is that line's ink. */
    private fun commitSub(row: Int, pts: List<Pt>): Boolean {
        val rowTop = rowsTop + row * subRowH
        val xs = pts.map { it.x }; val ys = pts.map { it.y }
        val existing = pendingSub[row]?.let { Todos.items[it] } ?: subs.getOrNull(row)
        if (existing != null && pendingSub[row] == null) {
            if (xs.max() < 72 * d && xs.max() - xs.min() < 14 * d && ys.max() - ys.min() < 14 * d) { toggleSub(row); return true }
            val content = if (existing.showsText()) android.graphics.RectF(66 * d, 0f, 66 * d + subPaint.measureText(existing.text!!), 1f) else existing.inkBounds()
            if (content != null && content.width() > 40 * d && ys.max() - ys.min() < subRowH * 0.3f &&
                xs.max() - xs.min() >= 0.7f * content.width() && minOf(xs.max(), content.right) - maxOf(xs.min(), content.left) >= 0.6f * content.width()) {
                toggleSub(row); return true
            }
        }
        if (existing == null && row >= subs.size + pendingSub.size + 2) return false
        val s = TStroke(SystemClock.elapsedRealtimeNanos(), penWidth, pts.map { Pt(it.x, it.y + offset - rowTop, it.p, it.t) })
        baseCanvas?.let { ink.color = Color.BLACK; drawInk(it, s, ink, rowTop - offset) }
        if (!isOnyx) blit()
        val target = existing ?: Todos.create(item.page, item.id).also { pendingSub[row] = it.id }
        Todos.addStroke(target, s)
        handler.removeCallbacks(flush)
        handler.postDelayed(flush, 2500)
        return true
    }

    private fun flushNotes() {
        handler.removeCallbacks(flush)
        if (item.noteRev <= item.noteSentRev) return
        Trace.span("todo.notes.flush", "todo" to item.id, "strokes" to item.noteStrokes.size) { Todos.flushNotes(item, d, surface.width) }
        updateHeader()
    }

    private fun commit(pts: List<Pt>) {
        if (pts.isEmpty()) return
        subRowAt(pts.map { it.y }.average().toFloat() + offset)?.let { row -> if (commitSub(row, pts)) return }
        val s = TStroke(SystemClock.elapsedRealtimeNanos(), penWidth, pts.map { Pt(it.x, it.y + offset, it.p, it.t) })
        baseCanvas?.let { ink.color = Color.BLACK; drawInk(it, s, ink, -offset.toFloat()) }
        if (!isOnyx) blit()
        Todos.addNoteStroke(item, s)
        handler.removeCallbacks(flush)
        handler.postDelayed(flush, 3000)
    }

    private fun erase(pts: List<PointF>) {
        val r = 14 * d
        val gone = item.noteStrokes.filter { s -> s.pts.any { p -> pts.any { q -> hypot(p.x - q.x, p.y - offset - q.y) < r } } }
        if (gone.isEmpty()) return
        Todos.removeNoteStrokes(item, gone)
        handler.removeCallbacks(flush); handler.postDelayed(flush, 3000)
        gate.request("erase")
    }

    private fun undo() {
        val last = item.noteStrokes.lastOrNull() ?: return
        Todos.removeNoteStrokes(item, listOf(last))
        handler.removeCallbacks(flush); handler.postDelayed(flush, 3000)
        redraw("undo")
    }

    private fun onTouch(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) {
            if (!isOnyx) when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { stylusPts.clear(); stylusPts += Pt(e.x, e.y, e.pressure, e.eventTime) }
                MotionEvent.ACTION_MOVE -> stylusPts += Pt(e.x, e.y, e.pressure, e.eventTime)
                MotionEvent.ACTION_UP -> { stylusPts += Pt(e.x, e.y, e.pressure, e.eventTime); commit(stylusPts.toList()) }
            }
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> fingerDown = PointF(e.x, e.y)
            MotionEvent.ACTION_UP -> {
                val s = fingerDown ?: return true
                fingerDown = null
                val dy = e.y - s.y
                if (abs(dy) < 20 * d && abs(e.x - s.x) < 20 * d && s.x < 72 * d) subRowAt(s.y + offset)?.let { toggleSub(it); return true }
                // a screen per swipe: e-ink can't animate, and the raw ink layer is re-synced after each move
                if (abs(dy) > 60 * d && abs(dy) > abs(e.x - s.x)) {
                    val next = (screen + if (dy < 0) 1 else -1).coerceAtLeast(0)
                    if (next != screen) { screen = next; pendingSub.clear(); bodySig = ""; buildBody(); redraw("scroll") }
                }
            }
            MotionEvent.ACTION_CANCEL -> fingerDown = null
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        // the raw layer is owned only while resumed, so the list and a notes page hand it over cleanly
        base?.let { setupRaw(it.width, it.height) }
        handler.postDelayed({ redraw("resume") }, 400)
    }

    override fun onPause() {
        gate.cancel()
        flushNotes()
        if (rawOpened) { touchHelper?.closeRawDrawing(); rawOpened = false }
        super.onPause()
    }

    override fun onDestroy() {
        Todos.unlisten(todosListener)
        if (rawOpened) touchHelper?.closeRawDrawing()
        super.onDestroy()
    }
}

private const val PURPLE_NOTE = 0xFF862E9C.toInt()
