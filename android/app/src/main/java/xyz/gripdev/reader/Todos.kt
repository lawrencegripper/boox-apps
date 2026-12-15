package xyz.gripdev.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One pen stroke of a todo line; y is relative to the top of the row it was written in. */
class TStroke(val sid: Long, val width: Float, val pts: List<Pt>) {
    fun bounds() = RectF(pts.minOf { it.x }, pts.minOf { it.y }, pts.maxOf { it.x }, pts.maxOf { it.y })
}

class TNote(val author: String, val text: String, val at: Long)

class TodoItem(
    val id: String, var page: String, var order: Double, var created: Long,
    val strokes: MutableList<TStroke> = mutableListOf(),
    var text: String? = null, var author: String = "me", var done: Boolean = false, var doneAt: Long = 0, var doneBy: String? = null,
    var due: String? = null, var n: Int = 0, var inkRev: Int = 0, var sentRev: Int = 0, var readRev: Int = 0,
    var status: String = "", var updated: Long = created, var deleted: Boolean = false,
    var showInk: Boolean = false, val noteStrokes: MutableList<TStroke> = mutableListOf(), var noteRev: Int = 0, var noteSentRev: Int = 0,
    val notes: MutableList<TNote> = mutableListOf(), var color: String? = null,
    var detail: String? = null, var detailAt: Long = 0, var parent: String? = null,
) {
    /** Typed text replaces the handwriting once the hub has read the latest ink, unless the owner asked to see the ink. */
    fun showsText() = text != null && (strokes.isEmpty() || (!showInk && readRev >= inkRev && status != "unreadable"))
    fun hasNotes() = noteStrokes.isNotEmpty() || notes.isNotEmpty() || detail != null
    fun inkBounds(): RectF? = strokes.takeIf { it.isNotEmpty() }?.let { s -> RectF(s[0].bounds()).also { r -> s.forEach { r.union(it.bounds()) } } }
}

class TodoPage(val id: String, val title: String, val created: Long)

fun drawInk(c: Canvas, s: TStroke, paint: Paint, dy: Float = 0f) {
    val pts = s.pts
    if (pts.size == 1) {
        paint.style = Paint.Style.FILL; c.drawCircle(pts[0].x, pts[0].y + dy, s.width / 2, paint); paint.style = Paint.Style.STROKE; return
    }
    for (i in 1 until pts.size) {
        val a = pts[i - 1]; val b = pts[i]
        paint.strokeWidth = s.width * (0.4f + 1.1f * (a.p + b.p) / 2f)
        c.drawLine(a.x, a.y + dy, b.x, b.y + dy, paint)
    }
}

/** Todo lines and pages, kept as an append-only log on the tablet and synced through the hub outbox. */
object Todos {
    // saturated so they survive Kaleido's colour filter, and kept apart from the age labels (orange, red) and Claude's purple
    val COLORS = linkedMapOf("blue" to 0xFF0050FF.toInt(), "green" to 0xFF00A83A.toInt(), "teal" to 0xFF00AEC2.toInt(), "grey" to 0xFF808080.toInt())

    /** The category colour as a light wash behind a line. */
    fun tint(c: Int) = (c and 0x00FFFFFF) or 0x2E000000
    var lastDeleted: Pair<TodoItem, Long>? = null

    /** "", "1d"… and its colour: grey under 3 days, orange from 3, red from 7. */
    fun age(item: TodoItem): Pair<String, Int> {
        val days = (System.currentTimeMillis() - item.created) / 86_400_000L
        val colour = when { days >= 7 -> 0xFFC62828.toInt(); days >= 3 -> 0xFFE05A00.toInt(); else -> 0xFF8A8F96.toInt() }
        return (if (days < 1) "" else "${days}d") to colour
    }

    /** An empty box, or a green tick in it once done. */
    fun drawCheck(c: Canvas, cx: Float, cy: Float, d: Float, done: Boolean) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        val h = 11 * d
        p.color = if (done) 0xFF2B8A3E.toInt() else Color.BLACK; p.strokeWidth = 2.2f * d
        c.drawRoundRect(cx - h, cy - h, cx + h, cy + h, 3 * d, 3 * d, p)
        if (done) {
            p.strokeWidth = 3.5f * d
            c.drawLine(cx - 6 * d, cy, cx - 1.5f * d, cy + 5.5f * d, p)
            c.drawLine(cx - 1.5f * d, cy + 5.5f * d, cx + 7 * d, cy - 6 * d, p)
        }
    }
    val FIXED = listOf(TodoPage("today", "Today", 0), TodoPage("later", "Later", 0), TodoPage("someday", "Someday", 0))
    val items = linkedMapOf<String, TodoItem>()
    val pages = linkedMapOf<String, TodoPage>()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<() -> Unit>()
    private lateinit var log: File
    private lateinit var inkDir: File
    private var loaded = false
    private val rng = java.security.SecureRandom()

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    private fun changed() = main.post { listeners.toList().forEach { it() } }

    fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        log = File(ctx.filesDir, "todos.jsonl")
        inkDir = File(ctx.filesDir, "todo-ink").apply { mkdirs() }
        load()
    }

    fun allPages(): List<TodoPage> = FIXED + pages.values.sortedBy { it.created }

    fun newId(): String = "i${System.currentTimeMillis()}-" + ByteArray(2).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun maxOrder(page: String) = items.values.filter { it.page == page }.maxOfOrNull { it.order } ?: 0.0

    fun active(page: String) = items.values.filter { it.page == page && it.parent == null && !it.done && !it.deleted }.sortedBy { it.order }

    fun children(id: String) = items.values.filter { it.parent == id && !it.deleted }.sortedBy { it.created }

    fun done(page: String) = items.values.filter { it.page == page && it.parent == null && it.done && !it.deleted }.sortedByDescending { it.doneAt }

    fun newPage(): TodoPage {
        val now = System.currentTimeMillis()
        val p = TodoPage("p$now", java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.UK).format(java.util.Date(now)), now)
        pages[p.id] = p
        append(JSONObject().put("k", "page").put("id", p.id).put("title", p.title).put("created", p.created))
        return p
    }

    fun create(page: String, parent: String? = null): TodoItem {
        val now = System.currentTimeMillis()
        val it = TodoItem(newId(), page, maxOrder(page) + 1, now, parent = parent)
        items[it.id] = it
        saveMeta(it)
        Trace.event("todo.create", "todo" to it.id, "page" to page)
        return it
    }

    fun addStroke(item: TodoItem, s: TStroke) {
        item.strokes += s
        item.inkRev++
        append(JSONObject().put("k", "stroke").put("id", item.id).put("s", strokeJson(s)))
        saveMeta(item)
    }

    fun removeStrokes(item: TodoItem, gone: Collection<TStroke>) {
        item.strokes.removeAll(gone.toSet())
        gone.forEach { append(JSONObject().put("k", "unstroke").put("id", item.id).put("sid", it.sid)) }
        if (item.strokes.isEmpty() && item.text == null) { delete(item); return }
        item.inkRev++
        saveMeta(item)
    }

    fun setDone(item: TodoItem, done: Boolean) {
        Trace.event("todo.done", "todo" to item.id, "done" to done)
        item.done = done; item.doneAt = if (done) System.currentTimeMillis() else 0; item.doneBy = if (done) "me" else null
        touch(item)
    }

    fun move(item: TodoItem, page: String) {
        Trace.event("todo.move", "todo" to item.id, "from" to item.page, "to" to page)
        if (item.done) { item.done = false; item.doneAt = 0; item.doneBy = null }
        item.page = page; item.order = maxOrder(page) + 1
        touch(item)
    }

    fun setDue(item: TodoItem, due: String?) { item.due = due; touch(item) }

    fun setColor(item: TodoItem, c: String?) {
        Trace.event("todo.color", "todo" to item.id, "color" to c)
        item.color = c
        touch(item)
    }

    fun restore(item: TodoItem) {
        Trace.event("todo.restore", "todo" to item.id)
        item.deleted = false
        items[item.id] = item
        if (lastDeleted?.first === item) lastDeleted = null
        touch(item)
    }

    fun setShowInk(item: TodoItem, on: Boolean) { item.showInk = on; saveMeta(item); changed() }

    fun addNoteStroke(item: TodoItem, s: TStroke) {
        item.noteStrokes += s
        item.noteRev++
        append(JSONObject().put("k", "nstroke").put("id", item.id).put("s", strokeJson(s)))
        saveMeta(item)
    }

    fun removeNoteStrokes(item: TodoItem, gone: Collection<TStroke>) {
        item.noteStrokes.removeAll(gone.toSet())
        gone.forEach { append(JSONObject().put("k", "unnstroke").put("id", item.id).put("sid", it.sid)) }
        item.noteRev++
        saveMeta(item)
        changed()
    }

    /** Queues a PNG of the whole notes page; the line itself goes first so the hub knows the item. */
    fun flushNotes(item: TodoItem, density: Float, width: Int) {
        if (item.noteRev <= item.noteSentRev || item.deleted) return
        flushInk(density)
        val rev = item.noteRev
        val strokes = item.noteStrokes.toList()
        val f = File(inkDir, "${item.id}-notes-$rev.png")
        val tp = Trace.current()?.traceparent
        Io.run {
            renderPage(strokes, density, width, f)
            main.post {
                Hub.send("/todos/notes", JSONObject().put("id", item.id).put("notes_rev", rev).put("png_file", f.path), tp)
                if (rev > item.noteSentRev) { item.noteSentRev = rev; saveMeta(item); changed() }
            }
        }
    }

    fun delete(item: TodoItem) {
        Trace.event("todo.delete", "todo" to item.id)
        lastDeleted = item to System.currentTimeMillis()
        item.deleted = true
        items.remove(item.id)
        touch(item)
    }

    private fun touch(item: TodoItem) {
        item.updated = System.currentTimeMillis()
        saveMeta(item)
        pushMeta(item)
        changed()
    }

    /** Renders each line whose ink changed since it was last queued and queues it, in creation order. */
    fun flushInk(density: Float) {
        val dirty = items.values.filter { it.inkRev > it.sentRev && it.strokes.isNotEmpty() && !it.deleted }.sortedBy { it.created }
        for (item in dirty) {
            val rev = item.inkRev
            val strokes = item.strokes.toList()
            val f = File(inkDir, "${item.id}-$rev.png")
            val tp = Trace.current()?.traceparent
            Io.run {
                renderPng(strokes, density, f)
                main.post {
                    Hub.send("/todos/upsert", metaBody(item).put("ink_rev", rev).put("png_file", f.path), tp)
                    if (rev > item.sentRev) { item.sentRev = rev; saveMeta(item); changed() }
                }
            }
        }
        if (dirty.isNotEmpty()) changed()
    }

    /** Runs after anything already queued through the Io thread, so a hand-off never overtakes its line's ink. */
    fun handoff(item: TodoItem) {
        item.status = "handing to Claude"
        saveMeta(item)
        val body = JSONObject().put("id", item.id)
        Io.run { main.post { Hub.send("/todos/handoff", body) } }
        changed()
    }

    private fun renderPng(strokes: List<TStroke>, d: Float, f: File) {
        val b = RectF(strokes[0].bounds()).also { r -> strokes.forEach { r.union(it.bounds()) } }
        val m = 12 * d
        val w = (b.width() + 2 * m).toInt().coerceIn(8, 4000)
        val h = (b.height() + 2 * m).toInt().coerceIn(8, 2000)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        Canvas(bmp).apply { drawColor(Color.WHITE); translate(m - b.left, m - b.top); strokes.forEach { drawInk(this, it, paint) } }
        java.io.FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out); out.fd.sync() }
        bmp.recycle()
    }

    private fun renderPage(strokes: List<TStroke>, d: Float, width: Int, f: File) {
        val bottom = (strokes.maxOfOrNull { it.bounds().bottom } ?: 0f) + 24 * d
        val h = bottom.toInt().coerceIn(64, 12000)
        val bmp = Bitmap.createBitmap(width.coerceIn(64, 4000), h, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        Canvas(bmp).apply { drawColor(Color.WHITE); strokes.forEach { drawInk(this, it, paint) } }
        java.io.FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out); out.fd.sync() }
        bmp.recycle()
    }

    private fun metaBody(item: TodoItem): JSONObject = JSONObject().put("id", item.id).put("page", item.page).put("created", item.created)
        .put("updated", item.updated).put("done", item.done).put("due", item.due ?: "").put("deleted", item.deleted).put("color", item.color ?: "").put("parent", item.parent ?: "")
        .apply { pages[item.page]?.let { put("page_title", it.title) } }

    private fun pushMeta(item: TodoItem) {
        // a line that was never sent goes with its ink on the next flush
        if (item.sentRev == 0 && item.author == "me") return
        Hub.send("/todos/upsert", metaBody(item))
    }

    /** A todo from the hub, via an event or a full pull; the newer edit of page, done and due wins. */
    fun merge(o: JSONObject) {
        val id = o.getString("id")
        val deleted = o.optBoolean("deleted")
        val page = o.optString("page", "today")
        val known = items[id]
        if (known == null && deleted) return
        val item = known ?: TodoItem(id, page, maxOrder(page) + 1, o.optLong("created", System.currentTimeMillis()), author = o.optString("author", "claude"), updated = 0)
            .also { items[id] = it; it.sentRev = o.optInt("ink_rev") }
        item.n = o.optInt("n", item.n)
        if (!o.isNull("text")) item.text = o.optString("text").ifEmpty { null } ?: item.text
        item.status = o.optString("status")
        if (item.parent == null && !o.isNull("parent")) item.parent = o.optString("parent").ifEmpty { null }
        item.readRev = o.optInt("read_rev")
        if (known == null) item.noteSentRev = o.optInt("notes_rev")
        o.optLong("detail_at").takeIf { it > item.detailAt }?.let { at ->
            item.detail = if (o.isNull("detail")) null else o.optString("detail").ifEmpty { null }
            item.detailAt = at
        }
        o.optJSONArray("notes")?.let { a ->
            item.notes.clear()
            for (i in 0 until a.length()) a.getJSONObject(i).let { n -> item.notes += TNote(n.optString("author"), n.optString("text"), n.optLong("at")) }
        }
        val title = if (o.isNull("page_title")) "" else o.optString("page_title")
        if (page.startsWith("p") && page !in pages) {
            pages[page] = TodoPage(page, title.ifEmpty { "Page" }, o.optLong("created"))
            append(JSONObject().put("k", "page").put("id", page).put("title", pages[page]!!.title).put("created", pages[page]!!.created))
        }
        val upd = o.optLong("updated")
        if (upd > item.updated) {
            if (item.page != page) item.order = maxOrder(page) + 1
            item.page = page
            item.done = o.optBoolean("done")
            item.doneAt = if (o.isNull("done_at")) 0 else o.optLong("done_at")
            item.doneBy = if (o.isNull("done_by")) null else o.optString("done_by")
            item.due = if (o.isNull("due")) null else o.optString("due").ifEmpty { null }
            item.color = if (o.isNull("color")) null else o.optString("color").ifEmpty { null }
            item.updated = upd
            if (deleted) { item.deleted = true; items.remove(id) }
        }
        saveMeta(item)
        changed()
    }

    fun pull(res: JSONObject) {
        val ps = res.optJSONArray("pages") ?: JSONArray()
        val ts = res.optJSONArray("todos") ?: JSONArray()
        main.post {
            for (i in 0 until ps.length()) ps.getJSONObject(i).let { p ->
                val id = p.getString("id")
                if (id !in pages) pages[id] = TodoPage(id, p.optString("title", "Page"), id.drop(1).toLongOrNull() ?: 0)
            }
            for (i in 0 until ts.length()) runCatching { merge(ts.getJSONObject(i)) }
        }
    }

    // --- append-only log ---

    private fun strokeJson(s: TStroke) = JSONObject().put("sid", s.sid).put("w", s.width.toDouble())
        .put("pts", JSONArray().apply { s.pts.forEach { p -> put(p.x.toDouble()); put(p.y.toDouble()); put(p.p.toDouble()); put(p.t) } })

    private fun strokeOf(o: JSONObject): TStroke {
        val a = o.getJSONArray("pts")
        val pts = (0 until a.length() / 4).map { i -> Pt(a.getDouble(i * 4).toFloat(), a.getDouble(i * 4 + 1).toFloat(), a.getDouble(i * 4 + 2).toFloat(), a.getLong(i * 4 + 3)) }
        return TStroke(o.getLong("sid"), o.getDouble("w").toFloat(), pts)
    }

    private fun metaJson(it: TodoItem) = JSONObject().put("k", "item").put("id", it.id).put("page", it.page).put("order", it.order)
        .put("created", it.created).put("text", it.text).put("author", it.author).put("done", it.done).put("doneAt", it.doneAt)
        .put("doneBy", it.doneBy).put("due", it.due).put("n", it.n).put("inkRev", it.inkRev).put("sentRev", it.sentRev)
        .put("readRev", it.readRev).put("status", it.status).put("updated", it.updated).put("deleted", it.deleted)
        .put("showInk", it.showInk).put("color", it.color).put("detail", it.detail).put("detailAt", it.detailAt).put("parent", it.parent).put("noteRev", it.noteRev).put("noteSentRev", it.noteSentRev)
        .put("notes", JSONArray().apply { it.notes.forEach { n -> put(JSONObject().put("author", n.author).put("text", n.text).put("at", n.at)) } })

    private fun saveMeta(it: TodoItem) = append(metaJson(it))

    // synchronous and tiny: the log is the only copy of ink written offline
    private fun append(o: JSONObject) {
        runCatching { log.appendText(o.toString() + "\n") }.onFailure { android.util.Log.w("Reader", "todo log append failed", it) }
    }

    private fun load() {
        if (!log.exists()) return
        var lines = 0
        runCatching {
            log.forEachLine { l ->
                if (l.isBlank()) return@forEachLine
                lines++
                val o = runCatching { JSONObject(l) }.getOrNull() ?: return@forEachLine
                val id = o.optString("id")
                when (o.optString("k")) {
                    "page" -> pages[id] = TodoPage(id, o.optString("title"), o.optLong("created"))
                    "item" -> {
                        fun s(k: String) = if (o.isNull(k)) null else o.optString(k).ifEmpty { null }
                        val it = items.getOrPut(id) { TodoItem(id, o.optString("page"), o.optDouble("order"), o.optLong("created")) }
                        it.page = o.optString("page"); it.order = o.optDouble("order"); it.created = o.optLong("created")
                        it.text = s("text"); it.author = o.optString("author", "me"); it.done = o.optBoolean("done"); it.doneAt = o.optLong("doneAt")
                        it.doneBy = s("doneBy"); it.due = s("due"); it.n = o.optInt("n"); it.inkRev = o.optInt("inkRev"); it.sentRev = o.optInt("sentRev")
                        it.readRev = o.optInt("readRev"); it.status = o.optString("status"); it.updated = o.optLong("updated"); it.deleted = o.optBoolean("deleted")
                        it.showInk = o.optBoolean("showInk"); it.color = s("color"); it.detail = s("detail"); it.detailAt = o.optLong("detailAt"); it.parent = s("parent"); it.noteRev = o.optInt("noteRev"); it.noteSentRev = o.optInt("noteSentRev")
                        it.notes.clear()
                        o.optJSONArray("notes")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { n -> it.notes += TNote(n.optString("author"), n.optString("text"), n.optLong("at")) } }
                    }
                    "stroke" -> items[id]?.strokes?.add(strokeOf(o.getJSONObject("s")))
                    "unstroke" -> items[id]?.strokes?.removeAll { it.sid == o.optLong("sid") }
                    "nstroke" -> items[id]?.noteStrokes?.add(strokeOf(o.getJSONObject("s")))
                    "unnstroke" -> items[id]?.noteStrokes?.removeAll { it.sid == o.optLong("sid") }
                }
            }
        }.onFailure { android.util.Log.w("Reader", "todo log load failed", it) }
        items.values.removeAll { it.deleted }
        if (lines > 4 * (items.size + items.values.sumOf { it.strokes.size + it.noteStrokes.size } + pages.size) + 500) compact()
    }

    private fun compact() {
        val tmp = File(log.path + ".tmp")
        tmp.bufferedWriter().use { w ->
            pages.values.forEach { p -> w.write(JSONObject().put("k", "page").put("id", p.id).put("title", p.title).put("created", p.created).toString()); w.newLine() }
            items.values.forEach { it ->
                w.write(metaJson(it).toString()); w.newLine()
                it.strokes.forEach { s -> w.write(JSONObject().put("k", "stroke").put("id", it.id).put("s", strokeJson(s)).toString()); w.newLine() }
                it.noteStrokes.forEach { s -> w.write(JSONObject().put("k", "nstroke").put("id", it.id).put("s", strokeJson(s)).toString()); w.newLine() }
            }
        }
        tmp.renameTo(log)
        Trace.event("todo.compact", "items" to items.size)
    }
}
