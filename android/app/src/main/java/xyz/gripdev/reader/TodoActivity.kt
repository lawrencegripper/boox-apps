package xyz.gripdev.reader

import android.app.Activity
import android.app.Dialog
import android.content.Intent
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
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.HorizontalScrollView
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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val GREEN = 0xFF2B8A3E.toInt()
private const val PURPLE = 0xFF862E9C.toInt()

/** Handwritten todo lists: one item per ruled line, pages for Today, Later, Someday and brain dumps. */
class TodoActivity : Activity() {
    private val d by lazy { resources.displayMetrics.density }
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private lateinit var undoBar: LinearLayout
    private lateinit var undoText: TextView
    private lateinit var tabs: LinearLayout
    private var tabsSig = ""

    private var touchHelper: TouchHelper? = null
    private var rawOpened = false
    private var maxPressure = 4096f
    private var base: Bitmap? = null
    private var baseCanvas: Canvas? = null

    private var page = "today"
    private var scroll = 0
    // the layout the reviewer is writing against; frozen until the next redraw so new lines don't shift rows mid-word
    private var rows: List<Row> = emptyList()
    private val pendingRows = LinkedHashMap<Int, String>()
    private var drawnLayout = ""
    private var drawnRowSigs: List<String> = emptyList()
    private val gate by lazy { PenGate(handler) { reasons -> refresh(reasons) } }

    private var menu: Menu? = null
    private var fingerDown: PointF? = null
    private var fingerMoved = false
    private val stylusPts = ArrayList<Pt>()

    private val rowH get() = 84 * d
    private val gutter get() = 66 * d
    private val penWidth get() = 2.2f * d

    sealed class Row {
        class Item(val item: TodoItem) : Row()
        object Blank : Row()
        object DoneHeader : Row()
        object LaterHeader : Row()
        class Later(val item: TodoItem) : Row()
        class Done(val item: TodoItem) : Row()
    }

    class Menu(val item: TodoItem, val cx: Float, val cy: Float) { var opening = true }

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val rule = Paint().apply { color = 0xFFBDBDBD.toInt(); strokeWidth = 1f }
    private val sp by lazy { resources.displayMetrics.scaledDensity }
    private val textPaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 22f * sp } }
    private val typedPaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 27f * sp; typeface = Fonts.get(Family.ATKINSON, 500) } }
    private val agePaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 19f * sp; typeface = Fonts.get(Family.ATKINSON, 700); textAlign = Paint.Align.RIGHT } }
    private val checkZone get() = 72 * d
    private val headPaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f * sp; typeface = Fonts.get(Family.ATKINSON, 700) } }
    private val catPaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13f * sp; typeface = Fonts.get(Family.ATKINSON, 700); textAlign = Paint.Align.CENTER; color = Color.WHITE } }
    private val badgePaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f * sp; typeface = Fonts.get(Family.ATKINSON, 700); textAlign = Paint.Align.CENTER } }
    private val small by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f * sp; color = 0xFF616161.toInt() } }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    private val todosListener: () -> Unit = { refreshTabs(); requestRedraw("todos changed") }
    private val hubListener: () -> Unit = { updateStatus(); requestRedraw("hub changed") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Todos.init(this)
        page = getSharedPreferences("todo", MODE_PRIVATE).getString("page", "today")!!.takeIf { p -> Todos.allPages().any { it.id == p } } ?: "today"
        if (isOnyx) maxPressure = runCatching { EpdController.getMaxTouchPressure() }.getOrDefault(4096f).takeIf { it > 0 } ?: 4096f
        buildUi()
        Todos.listen(todosListener)
        Hub.listen(hubListener)
        updateStatus()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((6 * d).toInt(), (6 * d).toInt(), (6 * d).toInt(), (6 * d).toInt()) }
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabs) })
        root.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1.5f * d).toInt().coerceAtLeast(1)))
        surface = SurfaceView(this).apply { holder.setFormat(PixelFormat.RGBA_8888) }
        root.addView(surface, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1 * d).toInt().coerceAtLeast(1)))
        status = TextView(this).apply {
            setTextColor(Color.BLACK); textSize = 14f; setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (8 * d).toInt()); maxLines = 2
            setOnClickListener { showFailed(this@TodoActivity) }
        }
        undoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            setBackgroundColor(Color.BLACK); setPadding((16 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
        }
        undoText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 17f; maxLines = 1 }
        undoBar.addView(undoText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        undoBar.addView(Button(this).apply {
            text = "Undo"; isAllCaps = false; textSize = 17f; setTextColor(Color.BLACK); stateListAnimator = null
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = 6 * d }
            setOnClickListener { Todos.lastDeleted?.first?.let { Todos.restore(it) }; hideUndo(); fullRedraw("undo delete", force = true) }
        }, LinearLayout.LayoutParams((110 * d).toInt(), (44 * d).toInt()))
        root.addView(undoBar)
        root.addView(status)
        setContentView(root)
        refreshTabs()
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hgt: Int) { onSurfaceSize(w, hgt) }
            override fun surfaceDestroyed(h: SurfaceHolder) {}
        })
        surface.setOnTouchListener { _, e -> onTouch(e) }
        surface.setOnHoverListener { _, e -> if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) gate.touch(); false }
    }

    private fun tabButton(label: String, selected: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 17f; setTextColor(if (selected) Color.WHITE else Color.BLACK)
        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        background = GradientDrawable().apply { setColor(if (selected) Color.BLACK else Color.WHITE); setStroke((1.5f * d).toInt(), Color.BLACK); cornerRadius = 6 * d }
        stateListAnimator = null; minWidth = 0; minimumWidth = 0; setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
        setOnClickListener { onClick() }
        tabs.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (46 * d).toInt()).apply { setMargins((3 * d).toInt(), 0, (3 * d).toInt(), 0) })
    }

    private fun refreshTabs() {
        val ps = Todos.allPages()
        val labels = ps.map { p -> val n = Todos.active(p.id).size; if (n > 0) "${p.title}  $n" else p.title }
        val sig = page + "|" + labels.joinToString("|")
        if (sig == tabsSig) return
        tabsSig = sig
        tabs.removeAllViews()
        tabButton("‹ Docs", false) {
            startActivity(Intent(this, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        ps.forEachIndexed { i, p -> tabButton(labels[i], p.id == page) { showPage(p.id) } }
        tabButton("+ Page", false) { showPage(Todos.newPage().id) }
    }

    private fun showPage(id: String) {
        if (id == page) return
        flushPending()
        Trace.event("todo.page", "page" to id)
        page = id; scroll = 0
        getSharedPreferences("todo", MODE_PRIVATE).edit().putString("page", id).apply()
        refreshTabs()
        fullRedraw("page switch", force = true)
    }

    private fun updateStatus() {
        status.text = Hub.statusLine() + " · Pen: write a line · Tick the box or strike it through when done · Tap a line: its notes · Hold: menu · Swipe: pages, or a screen up/down"
    }

    // --- layout and drawing ---

    private fun visibleRows() = ((base?.height ?: surface.height) / rowH).toInt().coerceAtLeast(1)

    private fun layoutRows(): List<Row> {
        val act = Todos.active(page)
        val dn = Todos.done(page)
        val out = ArrayList<Row>()
        act.forEach { out += Row.Item(it) }
        val open = doneOpen(page)
        val doneRows = if (dn.isEmpty()) 0 else 1 + if (open) minOf(dn.size, 5) else 0
        val lt = if (page == "today") Todos.active("later") else emptyList()
        val ltOpen = laterOpen()
        val laterRows = if (lt.isEmpty()) 0 else 1 + if (ltOpen) minOf(lt.size, 5) else 0
        repeat(maxOf(3, visibleRows() - act.size - doneRows - laterRows)) { out += Row.Blank }
        if (lt.isNotEmpty()) { out += Row.LaterHeader; if (ltOpen) lt.forEach { out += Row.Later(it) } }
        if (dn.isNotEmpty()) { out += Row.DoneHeader; if (open) dn.forEach { out += Row.Done(it) } }
        return out
    }

    private val prefs by lazy { getSharedPreferences("todo", MODE_PRIVATE) }
    private fun doneOpen(p: String) = prefs.getBoolean("done_open_$p", false)
    private fun laterOpen() = prefs.getBoolean("later_open_today", false)

    private fun toggleLaterSection() {
        val open = !laterOpen()
        Trace.event("todo.later_section", "open" to open)
        prefs.edit().putBoolean("later_open_today", open).apply()
        flushPending()
        fullRedraw("later section", force = true)
    }

    private fun toggleDoneSection() {
        val open = !doneOpen(page)
        Trace.event("todo.done_section", "page" to page, "open" to open)
        prefs.edit().putBoolean("done_open_$page", open).apply()
        flushPending()
        fullRedraw("done section", force = true)
    }

    private fun rowAt(y: Float) = scroll + (y / rowH).toInt()
    private fun rowTop(abs: Int) = (abs - scroll) * rowH

    /** Lines written since the last re-layout stay where the pen put them, unless the fresh layout puts them there too. */
    private fun currentRows(): List<Row> {
        val fresh = layoutRows()
        if (pendingRows.isEmpty() || rows.isEmpty()) return fresh
        val stays = pendingRows.all { (abs, id) -> (fresh.getOrNull(abs) as? Row.Item)?.item?.id == id }
        return if (stays) fresh.also { pendingRows.clear() } else rows
    }

    private fun itemSig(it: TodoItem) = "${it.id}|${it.strokes.size}|${it.text}|${it.status}|${chip(it)}|${it.showsText()}|${it.due}|${it.n}|${it.hasNotes()}|${it.color}|${it.done}|${Todos.age(it).first}|${it.author}|${Todos.progress(it.id)}"

    private fun layoutKey(rs: List<Row>) = buildString {
        append(page).append('/').append(scroll).append('/')
        rs.forEach { r -> append(when (r) { is Row.Item -> r.item.id; is Row.Done -> "d" + r.item.id; Row.Blank -> "_"; Row.DoneHeader -> "#"; Row.LaterHeader -> "L"; is Row.Later -> "l" + r.item.id }).append(',') }
        pendingRows.forEach { (a, id) -> append(a).append(':').append(id).append(';') }
    }

    private fun rowSig(rs: List<Row>, abs: Int): String = pendingRows[abs]?.let { id -> Todos.items[id]?.let { "p" + itemSig(it) } } ?: when (val r = rs.getOrNull(abs)) {
        is Row.Item -> itemSig(r.item)
        is Row.Done -> "d" + itemSig(r.item)
        Row.DoneHeader -> "#${Todos.done(page).size}${doneOpen(page)}"
        Row.LaterHeader -> "L${Todos.active("later").size}${laterOpen()}"
        is Row.Later -> "l" + itemSig(r.item)
        else -> "_"
    }

    private fun visibleSigs(rs: List<Row>) = (scroll..scroll + visibleRows()).map { rowSig(rs, it) }

    private fun drawRowAt(c: Canvas, rs: List<Row>, abs: Int) {
        val top = rowTop(abs)
        drawRow(c, rs.getOrNull(abs) ?: Row.Blank, top)
        pendingRows[abs]?.let { Todos.items[it] }?.let { drawItem(c, it, top, top + rowH / 2, c.width.toFloat(), done = it.done) }
    }

    private fun render(c: Canvas) {
        c.drawColor(Color.WHITE)
        scroll = scroll.coerceIn(0, maxOf(0, rows.size - visibleRows()))
        val h = c.height
        for (i in scroll until maxOf(rows.size, (pendingRows.keys.maxOrNull() ?: 0) + 1)) {
            if (rowTop(i) > h) break
            drawRowAt(c, rows, i)
        }
        if (Todos.active(page).isEmpty() && Todos.done(page).isEmpty()) {
            small.textAlign = Paint.Align.RIGHT
            c.drawText("Write a to-do on any line", c.width - 16 * d, rowTop(scroll) + rowH * 0.6f, small)
            small.textAlign = Paint.Align.LEFT
        }
        if (scroll > 0 || rows.size > scroll + visibleRows()) {
            small.textAlign = Paint.Align.RIGHT
            c.drawText("${scroll + 1}-${minOf(rows.size, scroll + visibleRows())} of ${rows.size} lines, swipe up or down", c.width - 16 * d, h - 6 * d, small)
            small.textAlign = Paint.Align.LEFT
        }
    }

    private fun drawRow(c: Canvas, r: Row, top: Float) {
        val w = c.width.toFloat()
        val mid = top + rowH / 2
        c.drawLine(gutter - 8 * d, top + rowH - 1, w - 16 * d, top + rowH - 1, rule)
        when (r) {
            Row.Blank -> {}
            Row.DoneHeader -> sectionHeader(c, "Done  ${Todos.done(page).size}  " + if (doneOpen(page)) "▾" else "▸", top, w)
            Row.LaterHeader -> sectionHeader(c, "Later  ${Todos.active("later").size}  " + if (laterOpen()) "▾" else "▸", top, w)
            is Row.Item -> drawItem(c, r.item, top, mid, w, done = false)
            is Row.Later -> drawItem(c, r.item, top, mid, w, done = false)
            is Row.Done -> drawItem(c, r.item, top, mid, w, done = true)
        }
    }

    private fun sectionHeader(c: Canvas, label: String, top: Float, w: Float) {
        headPaint.color = Color.BLACK
        c.drawText(label, gutter, top + rowH * 0.62f, headPaint)
        fill.color = Color.BLACK
        c.drawRect(gutter - 8 * d, top + rowH - 2.5f * d, w - 16 * d, top + rowH, fill)
    }

    private fun drawItem(c: Canvas, it: TodoItem, top: Float, mid: Float, w: Float, done: Boolean) {
        it.color?.let { k -> Todos.COLORS[k] }?.let { cat ->
            fill.color = Todos.tint(cat); c.drawRect(20 * d, top + 1, w - 16 * d, top + rowH - 2, fill)
            fill.color = cat; c.drawRect(0f, top + 1, 20 * d, top + rowH - 2, fill)
        }
        Todos.drawCheck(c, 42 * d, mid, d, done)
        val (age, ageColour) = Todos.age(it)
        var right = w - 18 * d
        if (!done && age.isNotEmpty()) {
            agePaint.color = ageColour
            c.drawText(age, right, mid + agePaint.textSize * 0.36f, agePaint)
            right -= agePaint.measureText(age) + 12 * d
        }
        Todos.progress(it.id)?.let { (n, total) ->
            val complete = n == total
            val pct = "${n * 100 / total}%"
            agePaint.color = if (complete) GREEN else Color.BLACK
            c.drawText(pct, right, mid + agePaint.textSize * 0.36f, agePaint)
            right -= agePaint.measureText(pct) + 12 * d
            val y = top + rowH - 7 * d
            fill.color = 0xFFDADADA.toInt(); c.drawRect(gutter, y, w - 18 * d, y + 3 * d, fill)
            fill.color = if (complete) GREEN else Color.BLACK; c.drawRect(gutter, y, gutter + (w - 18 * d - gutter) * n / total, y + 3 * d, fill)
        }
        if (it.author == "claude") {
            // text stays black; a small badge marks lines Claude added
            val r = 11 * d
            fill.color = PURPLE; c.drawCircle(right - r, mid, r, fill)
            badgePaint.color = Color.WHITE; c.drawText("C", right - r, mid + badgePaint.textSize * 0.36f, badgePaint)
        }
        val typed = it.showsText()
        if (!typed) {
            ink.color = if (done) 0xFF757575.toInt() else Color.BLACK
            it.strokes.forEach { s -> drawInk(c, s, ink, top) }
        }
        val meta = buildList {
            it.color?.let { k -> Todos.CATEGORY[k] }?.let { add(it) }
            if (it.hasNotes()) add("▤ notes")
            if (it.n > 0) add("T${it.n}")
            it.due?.let { due -> add("due ${shortDate(due)}") }
            chip(it)?.let { add(it) }
            if (done && it.doneBy == "claude") add("by Claude")
        }.joinToString(" · ")
        small.textAlign = Paint.Align.RIGHT
        small.color = if (!done && it.due != null && overdue(it.due!!)) RED else 0xFF616161.toInt()
        c.drawText(meta, w - 18 * d, top + 20 * d, small)
        small.textAlign = Paint.Align.LEFT; small.color = 0xFF616161.toInt()
        val text = it.text ?: return
        if (typed) {
            typedPaint.color = if (done) 0xFF757575.toInt() else Color.BLACK
            c.drawText(ellipsize(text, typedPaint, w - gutter - 84 * d), gutter, mid + typedPaint.textSize * 0.36f, typedPaint)
        } else {
            val b = it.inkBounds()!!
            val tw = small.measureText(text)
            val x = b.right + 16 * d
            if (x + tw < w - 120 * d) c.drawText(text, x, mid + small.textSize * 0.35f, small)
            else c.drawText(ellipsize(text, small, w - gutter - 24 * d), gutter, top + rowH - 8 * d, small)
        }
    }

    private fun chip(it: TodoItem): String? = when {
        it.strokes.isEmpty() -> null
        it.sentRev < it.inkRev -> if (Hub.online) "sending" else "queued"
        it.status == "unreadable" -> "can't read"
        it.text == null -> "reading…"
        else -> null
    }

    private fun ellipsize(s: String, p: Paint, max: Float): String {
        if (p.measureText(s) <= max) return s
        var n = s.length
        while (n > 1 && p.measureText(s, 0, n) + p.measureText("…") > max) n--
        return s.take(n) + "…"
    }

    private fun shortDate(iso: String) = runCatching {
        val dt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.UK).parse(iso)!!
        java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.UK).format(dt)
    }.getOrDefault(iso)

    private fun overdue(iso: String) = iso < java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.UK).format(java.util.Date())

    /** Redraws nobody tapped for wait for the pen to go quiet; user actions call fullRedraw directly. */
    private fun requestRedraw(reason: String) {
        if (menu != null) return
        gate.request(reason)
    }

    /** After the pen is quiet: a full redraw only if lines moved, otherwise just the rows whose content changed. */
    private fun refresh(reasons: List<String>) {
        if (menu != null || baseCanvas == null) return
        val rs = currentRows()
        if (layoutKey(rs) != drawnLayout) { fullRedraw("coalesced", force = true, coalesced = reasons, rs = rs); return }
        val sigs = visibleSigs(rs)
        val changed = sigs.indices.filter { it >= drawnRowSigs.size || sigs[it] != drawnRowSigs[it] }
        if (changed.isEmpty()) return
        Trace.span("redraw", "kind" to "todo.rows", "rows" to changed.size, "deferred" to true, "coalesced" to reasons.size, "reasons" to reasons.joinToString()) {
            changed.forEach { partialRow(rs, scroll + it) }
        }
        drawnRowSigs = sigs
    }

    // only that row's pixels change, and the raw layer is left alone
    private fun partialRow(rs: List<Row>, abs: Int) {
        val c = baseCanvas ?: return
        val top = rowTop(abs)
        c.save(); c.clipRect(0f, top, c.width.toFloat(), top + rowH); c.drawColor(Color.WHITE); drawRowAt(c, rs, abs); c.restore()
        val r = Rect(0, top.toInt().coerceAtLeast(0), c.width, (top + rowH).toInt().coerceAtMost(c.height))
        if (r.isEmpty) return
        val sc = surface.holder.lockCanvas(r) ?: return
        sc.drawBitmap(base!!, 0f, 0f, null)
        surface.holder.unlockCanvasAndPost(sc)
    }

    private fun fullRedraw(reason: String, force: Boolean = false, coalesced: List<String> = emptyList(), rs: List<Row> = currentRows()) {
        val c = baseCanvas ?: return
        if (menu != null) return
        if (!force && layoutKey(rs) == drawnLayout && visibleSigs(rs) == drawnRowSigs) return
        gate.cancel()
        Trace.span("redraw", "kind" to "todo", "reason" to reason, "page" to page, "deferred" to coalesced.isNotEmpty(), "coalesced" to coalesced.size, "reasons" to coalesced.joinToString()) {
            rows = rs
            render(c)
            drawnLayout = layoutKey(rows)
            drawnRowSigs = visibleSigs(rows)
            blit()
            if (isOnyx && rawOpened) { touchHelper?.setRawDrawingEnabled(false); touchHelper?.setRawDrawingEnabled(true) }
        }
    }

    private fun blit(extra: ((Canvas) -> Unit)? = null) {
        val b = base ?: return
        val c = surface.holder.lockCanvas() ?: return
        c.drawBitmap(b, 0f, 0f, null)
        extra?.invoke(c)
        surface.holder.unlockCanvasAndPost(c)
    }

    private fun onSurfaceSize(w: Int, h: Int) {
        if (base?.width != w || base?.height != h) {
            base = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            baseCanvas = Canvas(base!!)
            rows = emptyList()
        }
        setupRaw(w, h)
        fullRedraw("surface", force = true)
    }

    // --- pen ---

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
        override fun onBeginRawDrawing(b: Boolean, p: TouchPoint) { gate.down = true; gate.touch(); palm(true); handler.removeCallbacks(flushInk) }
        override fun onEndRawDrawing(b: Boolean, p: TouchPoint) { gate.down = false; gate.touch(); palm(false) }
        override fun onRawDrawingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawDrawingTouchPointListReceived(list: TouchPointList) {
            val pts = list.points.map { Pt(it.x, it.y, (it.pressure / maxPressure).coerceIn(0f, 1f), it.timestamp) }
            runOnUiThread { commitStroke(pts) }
        }
        override fun onBeginRawErasing(b: Boolean, p: TouchPoint) { gate.down = true; gate.touch(); palm(true) }
        override fun onEndRawErasing(b: Boolean, p: TouchPoint) { gate.down = false; gate.touch(); palm(false) }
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

    // sends the ink but leaves the lines where they were written; the redraw waits for the pen
    private val flushInk = Runnable {
        Trace.span("todo.flush", "page" to page) { Todos.flushInk(d) }
        requestRedraw("ink settled")
    }

    private fun flushPending() {
        handler.removeCallbacks(flushInk)
        pendingRows.clear()
        Trace.span("todo.flush", "page" to page) { Todos.flushInk(d) }
    }

    private fun toggleDone(item: TodoItem) {
        Trace.event("todo.check", "todo" to item.id, "done" to !item.done)
        flushPending()
        Todos.setDone(item, !item.done)
        fullRedraw("checkbox", force = true)
    }

    private fun commitStroke(pts: List<Pt>) {
        if (pts.isEmpty() || menu != null) return
        val xs = pts.map { it.x }; val ys = pts.map { it.y }
        // a pen tap in the checkbox column toggles the line instead of becoming ink
        if (xs.max() < checkZone && xs.max() - xs.min() < 14 * d && ys.max() - ys.min() < 14 * d) {
            itemAt(ys.average().toFloat())?.let { toggleDone(it); return }
        }
        val abs = rowAt(pts.map { it.y }.average().toFloat())
        val top = rowTop(abs)
        val s = TStroke(SystemClock.elapsedRealtimeNanos(), penWidth, pts.map { Pt(it.x, it.y - top, it.p, it.t) })
        val pending = pendingRows[abs]?.let { Todos.items[it] }
        val row = rows.getOrNull(abs)
        val existing = pending ?: when (row) {
            is Row.Item -> row.item
            Row.Blank, null -> null
            else -> { requestRedraw("ink on done lines"); return }
        }
        if (existing != null && pending == null && isStrike(existing, s)) {
            Trace.event("todo.strike", "todo" to existing.id)
            Todos.setDone(existing, true)
            flushPending()
            fullRedraw("struck through", force = true)
            return
        }
        baseCanvas?.let { ink.color = Color.BLACK; drawInk(it, s, ink, top) }
        if (!isOnyx) blit()
        val target = existing ?: Todos.create(page).also { pendingRows[abs] = it.id }
        Todos.addStroke(target, s)
        handler.removeCallbacks(flushInk)
        handler.postDelayed(flushInk, 2500)
    }

    /** A flat, mostly one-directional stroke spanning most of the line's ink or text. */
    private fun isStrike(item: TodoItem, s: TStroke): Boolean {
        val b = s.bounds()
        val textBox = item.text?.let { RectF(gutter, rowH * 0.3f, gutter + typedPaint.measureText(it), rowH * 0.7f) }
        val content = (if (item.showsText()) textBox else item.inkBounds() ?: textBox) ?: return false
        val cw = content.width()
        if (cw < 40 * d || s.pts.size < 5) return false
        val overlap = minOf(b.right, content.right) - maxOf(b.left, content.left)
        val dxs = s.pts.zipWithNext { a, c -> c.x - a.x }.filter { abs(it) > 0.5f }
        val forward = dxs.count { it > 0 }
        val oneWay = maxOf(forward, dxs.size - forward) >= 0.8f * dxs.size
        return b.height() < rowH * 0.3f && b.width() >= 0.7f * cw && overlap >= 0.6f * cw && oneWay
    }

    private fun eraseAlong(pts: List<PointF>) {
        val r = 14 * d
        var hit = false
        for (abs in scroll until rows.size) {
            val item = pendingRows[abs]?.let { Todos.items[it] } ?: (rows[abs] as? Row.Item)?.item ?: continue
            val top = rowTop(abs)
            val gone = item.strokes.filter { s -> s.pts.any { p -> pts.any { q -> hypot(p.x - q.x, p.y + top - q.y) < r } } }
            if (gone.isNotEmpty()) {
                Todos.removeStrokes(item, gone)
                if (item.deleted) pendingRows.values.remove(item.id)
                hit = true
            }
        }
        if (hit) { handler.removeCallbacks(flushInk); handler.postDelayed(flushInk, 1500); requestRedraw("erase") }
    }

    // --- finger ---

    private val longPress = Runnable {
        val s = fingerDown ?: return@Runnable
        val item = itemAt(s.y) ?: return@Runnable
        flushPending()
        showMenu(item, s.x, s.y)
    }

    private fun onTouch(e: MotionEvent): Boolean = when (e.getToolType(0)) {
        MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> { if (!isOnyx) stylus(e); true }
        else -> onFinger(e)
    }

    /** Pen input for devices without the Onyx raw layer, e.g. an emulator. */
    private fun stylus(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { stylusPts.clear(); stylusPts += Pt(e.x, e.y, e.pressure, e.eventTime) }
            MotionEvent.ACTION_MOVE -> stylusPts += Pt(e.x, e.y, e.pressure, e.eventTime)
            MotionEvent.ACTION_UP -> { stylusPts += Pt(e.x, e.y, e.pressure, e.eventTime); commitStroke(stylusPts.toList()) }
        }
    }

    private fun onFinger(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { fingerDown = PointF(e.x, e.y); fingerMoved = false; if (menu == null) handler.postDelayed(longPress, 450) }
            MotionEvent.ACTION_POINTER_DOWN -> { handler.removeCallbacks(longPress); fingerMoved = true }
            MotionEvent.ACTION_MOVE -> {
                val s = fingerDown ?: return true
                if (hypot(e.x - s.x, e.y - s.y) > 24 * d) { fingerMoved = true; handler.removeCallbacks(longPress) }
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                val s = fingerDown ?: return true
                fingerDown = null
                val m = menu
                if (m != null) {
                    val choice = optionAt(m, e.x, e.y)
                    if (m.opening) {
                        // the lift that ends the long press leaves the menu open, unless the finger was dragged onto a choice
                        m.opening = false
                        if (choice != null && hypot(e.x - s.x, e.y - s.y) > 40 * d) pick(m, choice)
                    } else if (choice == null) closeMenu() else pick(m, choice)
                    return true
                }
                val dx = e.x - s.x; val dy = e.y - s.y
                when {
                    !fingerMoved && rows.getOrNull(rowAt(s.y)) === Row.DoneHeader -> toggleDoneSection()
                    !fingerMoved && rows.getOrNull(rowAt(s.y)) === Row.LaterHeader -> toggleLaterSection()
                    !fingerMoved -> itemAt(s.y)?.let { item -> if (s.x < checkZone) toggleDone(item) else openNotes(item) }
                    abs(dx) > 100 * d && abs(dx) > abs(dy) -> {
                        val ps = Todos.allPages()
                        val i = ps.indexOfFirst { it.id == page }
                        ps.getOrNull(i + if (dx < 0) 1 else -1)?.let { showPage(it.id) }
                    }
                    // a screenful per swipe: e-ink can't animate, and the raw ink layer is re-synced after every move
                    abs(dy) > 60 * d -> {
                        flushPending()
                        val step = maxOf(1, visibleRows() - 1)
                        scroll += if (dy < 0) step else -step
                        fullRedraw("scroll", force = true)
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> { handler.removeCallbacks(longPress); fingerDown = null }
        }
        return true
    }

    private fun itemAt(y: Float): TodoItem? = when (val r = rows.getOrNull(rowAt(y))) {
        is Row.Item -> r.item
        is Row.Done -> r.item
        is Row.Later -> r.item
        else -> pendingRows[rowAt(y)]?.let { Todos.items[it] }
    }

    private fun openNotes(item: TodoItem) {
        flushPending()
        Trace.event("todo.open", "todo" to item.id)
        startActivity(Intent(this, NoteActivity::class.java).putExtra("id", item.id))
    }

    // --- radial menu: stays open after the long press; tap a choice, tap outside or the centre to close ---

    private val options = listOf("Today", "Later", "Someday", "Done", "Open", "Ink", "Delete")
    private val swatches = Todos.COLORS.keys.toList() + "none"
    private val slice get() = 360.0 / options.size
    private val radius get() = 195 * d
    private val hub get() = 42 * d
    private val ringMid get() = radius + 42 * d
    private val outer get() = radius + 84 * d
    private val swatchR get() = 23 * d

    private fun swatchCentre(m: Menu, i: Int): PointF {
        val a = Math.toRadians(-90.0 + 360.0 / swatches.size * i)
        return PointF(m.cx + ringMid * cos(a).toFloat(), m.cy + ringMid * sin(a).toFloat())
    }

    private fun showMenu(item: TodoItem, x: Float, y: Float) {
        val r = outer + 8 * d
        val cx = x.coerceIn(r, surface.width - r)
        val cy = y.coerceIn(r, surface.height - r)
        val m = Menu(item, cx, cy)
        menu = m
        Trace.event("todo.menu", "todo" to item.id)
        if (isOnyx && rawOpened) touchHelper?.setRawDrawingEnabled(false)
        blit { c -> drawMenu(c, m) }
    }

    private fun label(option: String, item: TodoItem) = when (option) {
        "Done" -> if (item.done) "Undo" else "Done"
        "Ink" -> if (item.showInk) "Hide ink" else "Show ink"
        else -> option
    }

    private fun drawMenu(c: Canvas, m: Menu) {
        // a solid band so the outer ring reads as "colours", apart from the actions inside
        fill.color = 0xFFD6D6D6.toInt()
        c.drawCircle(m.cx, m.cy, outer, fill)
        line.color = Color.BLACK; line.strokeWidth = 2 * d
        c.drawCircle(m.cx, m.cy, outer, line)
        swatches.forEachIndexed { i, k ->
            val p = swatchCentre(m, i)
            val colour = Todos.COLORS[k]
            fill.color = colour ?: Color.WHITE
            c.drawCircle(p.x, p.y, swatchR, fill)
            line.color = Color.BLACK; line.strokeWidth = 2 * d
            c.drawCircle(p.x, p.y, swatchR, line)
            if (colour == null) c.drawLine(p.x - swatchR * 0.7f, p.y + swatchR * 0.7f, p.x + swatchR * 0.7f, p.y - swatchR * 0.7f, line)
            Todos.CATEGORY[k]?.takeIf { k != (m.item.color ?: "none") }?.let { name -> c.drawText(name, p.x, p.y + catPaint.textSize * 0.36f, catPaint) }
            if (k == (m.item.color ?: "none")) {
                line.strokeWidth = 5 * d
                c.drawCircle(p.x, p.y, swatchR + 7 * d, line)
                val tick = Path().apply { moveTo(p.x - 10 * d, p.y); lineTo(p.x - 3 * d, p.y + 8 * d); lineTo(p.x + 11 * d, p.y - 9 * d) }
                line.style = Paint.Style.STROKE
                line.color = Color.WHITE; line.strokeWidth = 8 * d; c.drawPath(tick, line)
                line.color = Color.BLACK; line.strokeWidth = 4 * d; c.drawPath(tick, line)
            }
        }
        line.color = Color.BLACK; line.strokeWidth = 3 * d
        c.drawCircle(m.cx, m.cy, radius, line)
        fill.color = Color.WHITE
        c.drawCircle(m.cx, m.cy, radius, fill)
        line.color = Color.BLACK; line.strokeWidth = 3 * d
        c.drawCircle(m.cx, m.cy, radius, line)
        c.drawCircle(m.cx, m.cy, hub, line)
        line.strokeWidth = 1.5f * d
        for (i in options.indices) {
            val a = Math.toRadians(-90.0 + slice * (i + 0.5))
            c.drawLine(m.cx + hub * cos(a).toFloat(), m.cy + hub * sin(a).toFloat(), m.cx + radius * cos(a).toFloat(), m.cy + radius * sin(a).toFloat(), line)
        }
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 19f * sp; typeface = Fonts.get(Family.ATKINSON, 700); textAlign = Paint.Align.CENTER }
        options.forEachIndexed { i, option ->
            val a = Math.toRadians(-90.0 + slice * i)
            p.color = when {
                option == "Done" -> GREEN
                option == "Delete" -> RED
                option == "Ink" && m.item.strokes.isEmpty() -> 0xFF9E9E9E.toInt()
                option.lowercase() == m.item.page && !m.item.done -> 0xFF9E9E9E.toInt()
                else -> Color.BLACK
            }
            c.drawText(label(option, m.item), m.cx + radius * 0.64f * cos(a).toFloat(), m.cy + radius * 0.64f * sin(a).toFloat() + p.textSize * 0.35f, p)
        }
        p.color = Color.BLACK; p.textSize = 30f * sp
        c.drawText("×", m.cx, m.cy + p.textSize * 0.35f, p)
    }

    private fun optionAt(m: Menu, x: Float, y: Float): String? {
        val dx = x - m.cx; val dy = y - m.cy
        val dist = hypot(dx, dy)
        if (dist > radius && dist <= outer + 8 * d) {
            val i = swatches.indices.minByOrNull { i -> swatchCentre(m, i).let { p -> hypot(p.x - x, p.y - y) } } ?: return null
            return swatchCentre(m, i).let { p -> if (hypot(p.x - x, p.y - y) < swatchR + 14 * d) "color:${swatches[i]}" else null }
        }
        if (dist < hub || dist > radius) return null
        val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
        return options[(((deg + 90) / slice).roundToInt() % options.size + options.size) % options.size]
    }

    private fun pick(m: Menu, choice: String) {
        closeMenu(redraw = false)
        Trace.event("todo.menu.pick", "todo" to m.item.id, "choice" to choice)
        val it = m.item
        when (choice) {
            "Today", "Later", "Someday" -> choice.lowercase().let { p -> if (it.page != p || it.done) Todos.move(it, p) }
            "Done" -> Todos.setDone(it, !it.done)
            "Ink" -> Todos.setShowInk(it, !it.showInk)
            "Delete" -> { Todos.delete(it); showUndo() }
            "Open" -> { fullRedraw("menu", force = true); openNotes(it); return }
            else -> if (choice.startsWith("color:")) Todos.setColor(it, choice.removePrefix("color:").takeIf { c -> c != "none" })
        }
        fullRedraw("menu $choice", force = true)
    }

    private val hideUndoLater = Runnable { hideUndo() }

    private fun showUndo() {
        val (item, at) = Todos.lastDeleted ?: return
        val left = 5000 - (System.currentTimeMillis() - at)
        if (left <= 0) return
        undoText.text = "Deleted: " + (item.text ?: if (item.strokes.isNotEmpty()) "handwritten line" else "item")
        undoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideUndoLater)
        handler.postDelayed(hideUndoLater, left)
    }

    private fun hideUndo() {
        handler.removeCallbacks(hideUndoLater)
        undoBar.visibility = View.GONE
    }

    private fun closeMenu(redraw: Boolean = true) {
        menu = null
        if (isOnyx && rawOpened) touchHelper?.setRawDrawingEnabled(true)
        if (redraw) fullRedraw("menu closed", force = true)
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        refreshTabs()
        showUndo()
        // the raw layer is owned only while resumed, so the list and a notes page hand it over cleanly
        base?.let { setupRaw(it.width, it.height) }
        handler.postDelayed({ fullRedraw("resume") }, 400)
    }

    override fun onPause() {
        gate.cancel()
        flushPending()
        if (menu != null) closeMenu(redraw = false)
        if (rawOpened) { touchHelper?.closeRawDrawing(); rawOpened = false }
        super.onPause()
    }

    override fun onDestroy() {
        Todos.unlisten(todosListener)
        Hub.unlisten(hubListener)
        if (rawOpened) touchHelper?.closeRawDrawing()
        super.onDestroy()
    }
}
