package xyz.gripdev.reader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class Msg(val id: String, val author: String, val kind: String, var text: String?, val file: String?, val durMs: Long, val at: Long = System.currentTimeMillis())

class ReviewThread(
    val id: String, val doc: String, var label: String?, val page: Int, val quote: String, val anchor: String, var y: Float,
    val msgs: MutableList<Msg> = mutableListOf(), var status: String = "open", val created: Long = System.currentTimeMillis(),
    val dy: Float = 0f, val docV: Int = 0,
)

class DocInfo(
    val id: String, var title: String, var version: Int = 0, var updated: String = "", var src: String = "",
    var redline: String? = null, var openedByClaude: Boolean = false, var lastOpened: Long = 0, var touched: Long = 0,
    var settled: Boolean = false,
)

class HttpError(val code: Int, val reason: String = "") : RuntimeException("HTTP $code $reason")

/** Docs, threads, outbox and the hub connection. Survives activity switches. */
object Hub {
    private const val BASE = "http://127.0.0.1:8787"
    private val main = Handler(Looper.getMainLooper())
    private lateinit var dir: File
    private lateinit var docsDir: File
    private var token: String? = null
    private var extDir: File? = null
    private var keyFile: File? = null
    private var ownId: String? = null
    var route = "none"; private set
    val threads = linkedMapOf<String, ReviewThread>()
    val docs = linkedMapOf<String, DocInfo>()
    private val outbox = ArrayDeque<JSONObject>()
    // items the hub refused (e.g. their doc was deleted); kept so nothing is dropped silently
    private val failedItems = ArrayList<JSONObject>()
    private var backoffMs = 0L
    private val lock = Object()
    private var seq = 0
    var online = false; private set
    var paired = true; private set
    private val listeners = mutableListOf<() -> Unit>()
    var foreground: Activity? = null
    private var started = false
    @Volatile private var tunnelUp = false
    @Volatile private var tunnelStarting = false
    @Volatile private var pollGen = 0
    @Volatile private var pollBeat = 0L
    @Volatile private var pollConn: HttpURLConnection? = null
    private var lastIroh = 0L
    private var lastShip = 0L
    private var polls = 0L

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    private fun changed() = main.post { listeners.toList().forEach { it() } }

    fun start(ctx: Context) {
        if (started) return
        started = true
        dir = ctx.filesDir
        docsDir = File(dir, "docs").apply { mkdirs() }
        extDir = ctx.getExternalFilesDir(null)
        keyFile = File(dir, "iroh.key")
        val prefs = ctx.getSharedPreferences("hub", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("v3", false)) {
            listOf("doc.md", "doc.prev.md", "session.json", "threads.json", "outbox.json").forEach { File(dir, it).delete() }
            prefs.edit().putBoolean("v3", true).apply()
        }
        load()
        kotlin.concurrent.thread(isDaemon = true, name = "hub-send") { sendLoop() }
        startPollThread()
        kotlin.concurrent.thread(isDaemon = true, name = "hub-watchdog") { watchdogLoop() }
        kotlin.concurrent.thread(isDaemon = true, name = "hub-trace") { traceLoop() }
    }

    /** Ships buffered spans in batches, so tracing doesn't add its own radio wakeups to every poll. */
    private fun traceLoop() {
        while (true) {
            java.lang.Thread.sleep(15000)
            Trace.flushToDisk()
            if (!online) continue
            val pending = Trace.pending()
            val idle = System.currentTimeMillis() - lastShip
            if (pending == 0 || (pending < 100 && idle < 5 * 60_000)) continue
            lastShip = System.currentTimeMillis()
            val lines = Trace.drain()
            if (lines.isEmpty()) continue
            val arr = JSONArray()
            lines.forEach { l -> runCatching { arr.put(JSONObject(l)) } }
            try { rawHttp("POST", "/trace", JSONObject().put("spans", arr).toString(), 15000, null) } catch (e: Exception) { Trace.putBack(lines) }
        }
    }

    val queued get() = synchronized(lock) { outbox.size }
    val failedCount get() = synchronized(lock) { failedItems.size }
    fun failedReason(): String = synchronized(lock) { failedItems.lastOrNull()?.optString("failed") ?: "" }

    fun retryFailed() {
        synchronized(lock) { failedItems.forEach { it.remove("failed"); outbox.addLast(it) }; failedItems.clear(); backoffMs = 0; persist(); lock.notifyAll() }
        Trace.event("outbox.retry_failed")
        changed()
    }

    fun discardFailed() {
        synchronized(lock) { Trace.event("outbox.discard_failed", "count" to failedItems.size); failedItems.clear(); persist() }
        changed()
    }

    fun statusLine(): String {
        val q = queued
        val net = when {
            !paired || (!online && peer() == null) -> "○ not paired: run reader pair on your computer"
            online && route == "iroh" -> "● connected via iroh"
            online -> "● connected (USB)"
            else -> "○ offline"
        }
        val f = failedCount
        return "$net · " + (if (q > 0) "$q waiting to send" else "all sent") + (if (f > 0) " · $f not sent: ${failedReason()} (tap to retry)" else "")
    }

    fun version(doc: String) = docs[doc]?.version ?: 0
    fun md(doc: String): String? = File(docsDir, "$doc.md").takeIf { it.exists() }?.readText()
    fun hasMd(doc: String) = File(docsDir, "$doc.md").exists()
    fun prevMd(doc: String): String? = File(docsDir, "$doc.prev.md").takeIf { it.exists() }?.readText()

    fun unread(doc: String): Int {
        val since = docs[doc]?.lastOpened ?: 0
        return threads.values.count { t -> t.doc == doc && t.msgs.any { it.author == "claude" && it.at > since } }
    }

    fun markOpened(doc: String) {
        docs[doc]?.apply { lastOpened = System.currentTimeMillis(); openedByClaude = false }
        requestSave(); changed()
    }

    fun post(thread: ReviewThread, msg: Msg, extra: JSONObject = JSONObject(), tp: String? = Trace.current()?.traceparent) {
        thread.msgs += msg
        threads[thread.id] = thread
        val body = extra.put("doc", thread.doc).put("thread", thread.id).put("id", msg.id).put("author", msg.author).put("kind", msg.kind)
            .put("page", thread.page).put("quote", thread.quote).put("anchor", thread.anchor).put("durMs", msg.durMs)
        msg.text?.let { body.put("text", it) }
        enqueue("/messages", body, tp)
    }

    /** Shows the message now and queues it once `payload` (PNG or audio encoding) has run off the main thread. */
    fun postLater(thread: ReviewThread, msg: Msg, onQueued: () -> Unit = {}, payload: () -> JSONObject) {
        thread.msgs += msg
        threads[thread.id] = thread
        changed()
        val tp = Trace.current()?.traceparent
        Io.run {
            val extra = payload()
            main.post {
                thread.msgs.remove(msg)
                post(thread, msg, extra, tp)
                onQueued()
            }
        }
    }

    /** Optimistic: the library moves the row now, the hub catches up through the outbox. */
    fun settle(doc: String, settled: Boolean) {
        Trace.event("doc.settle", "doc" to doc, "settled" to settled)
        docs[doc]?.settled = settled
        requestSave()
        enqueue("/docs/settle", JSONObject().put("id", doc).put("settled", settled))
    }

    fun delete(doc: String) {
        Trace.event("doc.delete", "doc" to doc)
        removeLocal(doc)
        enqueue("/docs/delete", JSONObject().put("id", doc))
    }

    private fun removeLocal(doc: String) {
        if (docs.remove(doc) == null) return
        listOf("$doc.md", "$doc.prev.md").forEach { File(docsDir, it).delete() }
        File(dir, "session-$doc.json").delete()
        threads.values.removeAll { it.doc == doc }
        save()
        changed()
    }

    fun requestUpdate(thread: ReviewThread) {
        thread.status = "update requested"
        enqueue("/update", JSONObject().put("thread", thread.label ?: thread.id))
    }

    fun send(path: String, body: JSONObject, tp: String? = Trace.current()?.traceparent) = enqueue(path, body, tp)

    // the item is on disk before this returns, so a kill right after "sent" in the UI loses nothing
    private fun enqueue(path: String, body: JSONObject, tp: String? = Trace.current()?.traceparent) {
        val oid = java.util.UUID.randomUUID().toString()
        if (path != "/messages") body.put("op", oid)
        val item = JSONObject().put("oid", oid).put("path", path).put("body", body)
        tp?.let { item.put("tp", it) }
        synchronized(lock) { outbox.addLast(item); persist(); lock.notifyAll() }
        changed()
    }

    /** Ink PNGs and voice audio stay as files in the outbox and are only encoded when sent. */
    private fun wireBody(body: JSONObject): String {
        val b = JSONObject(body.toString())
        for ((fileKey, b64Key) in listOf("png_file" to "png_b64", "audio_file" to "audio_b64")) {
            val path = b.optString(fileKey).ifEmpty { null } ?: continue
            val f = File(path)
            if (!f.exists()) throw HttpError(410, "attachment missing on the tablet")
            b.put(b64Key, android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP))
            b.remove(fileKey)
        }
        return b.toString()
    }

    private fun moveToFailed(item: JSONObject, reason: String) {
        synchronized(lock) {
            if (outbox.firstOrNull() === item) outbox.removeFirst() else outbox.remove(item)
            failedItems += item.put("failed", reason)
            persist()
        }
        Trace.event("outbox.failed", "path" to item.optString("path"), "reason" to reason)
        changed()
    }

    /** Waits out a backoff, but wakes as soon as a transport comes back or new work arrives. */
    private fun backoff() {
        backoffMs = if (backoffMs == 0L) 1000 else minOf(backoffMs * 2, 30_000)
        synchronized(lock) { lock.wait(backoffMs) }
    }

    private fun wake() { synchronized(lock) { backoffMs = 0; lock.notifyAll() } }

    private fun sendLoop() {
        while (true) {
            val item = synchronized(lock) { while (outbox.isEmpty()) lock.wait(); outbox.first() }
            try {
                val parent = Trace.remoteParent(item.optString("tp").ifEmpty { null })
                val res = Trace.span("outbox.send", "path" to item.getString("path"), "queued" to queued, parent = parent) {
                    http("POST", item.getString("path"), wireBody(item.getJSONObject("body")), 15000)
                }
                res.optString("label").takeIf { it.isNotEmpty() }?.let { lab ->
                    threads[item.getJSONObject("body").optString("thread")]?.label = lab
                }
                synchronized(lock) { outbox.remove(item); persist() }
                backoffMs = 0
                setOnline(true)
                changed()
            } catch (e: HttpError) {
                // a 4xx other than 401 won't succeed by retrying as is (e.g. its doc was deleted); park it where the reviewer can see it
                if (e.code in 400..499 && e.code != 401) moveToFailed(item, e.reason.ifEmpty { "hub said ${e.code}" })
                else { failed(e); backoff() }
            } catch (e: Exception) {
                failed(e); backoff()
            }
        }
    }

    /** Short code shown on both screens during `reader pair`. */
    val pairingCode: String?
        get() = ownId?.takeIf { it.length >= 8 && !it.startsWith("error") }?.let { "${it.substring(0, 4)}-${it.substring(4, 8)}".uppercase() }

    val hasPeer get() = peer() != null

    /** Binding iroh can take a while (network probes); it runs on its own thread so no caller ever waits on it. */
    private fun startTunnel() {
        if (tunnelUp || tunnelStarting || !Tunnel.available) return
        tunnelStarting = true
        kotlin.concurrent.thread(isDaemon = true, name = "hub-tunnel") {
            try {
                val id = runCatching { Tunnel.start(keyFile!!.path) }.getOrNull() ?: return@thread
                if (id.startsWith("error")) return@thread
                tunnelUp = true
                Trace.event("tunnel.start")
                if (ownId != id) {
                    ownId = id
                    runCatching { extDir?.let { File(it, "node_id").writeText(id) } }
                    changed()
                }
            } finally {
                tunnelStarting = false
            }
        }
    }

    private fun startPollThread() {
        val gen = ++pollGen
        pollBeat = System.currentTimeMillis()
        kotlin.concurrent.thread(isDaemon = true, name = "hub-poll-$gen") { pollLoop(gen) }
    }

    // a long poll can hang past every timeout (a half-open socket across a hub restart); replace the stuck thread
    private fun watchdogLoop() {
        while (true) {
            java.lang.Thread.sleep(15000)
            val stalled = System.currentTimeMillis() - pollBeat
            if (stalled < 60_000) continue
            Trace.event("poll.watchdog", "stalled_ms" to stalled, "gen" to pollGen)
            runCatching { pollConn?.disconnect() }
            startPollThread()
        }
    }

    // iroh keeps probing the network while bound; on the cable that's wasted Wi-Fi wakeups
    private fun stopTunnelIfIdle() {
        if (!tunnelUp || System.currentTimeMillis() - lastIroh < 3 * 60_000) return
        runCatching { Tunnel.stop() }
        tunnelUp = false
        Trace.event("tunnel.stop", "reason" to "on usb")
    }

    private fun peer(): JSONObject? = runCatching {
        extDir?.let { File(it, "peer") }?.takeIf { it.exists() }?.readText()?.let { JSONObject(it) }
    }.getOrNull()

    private fun pollLoop(gen: Int) {
        // the pairing code needs the key's id before any peer exists; otherwise iroh waits until USB fails
        if (peer() == null) startTunnel()
        while (gen == pollGen) {
            pollBeat = System.currentTimeMillis()
            try {
                // the long poll only answers after up to 25 s, so probe first to show "connected" promptly
                refreshLibrary()
                while (gen == pollGen) {
                    pollBeat = System.currentTimeMillis()
                    // one in ten empty polls is traced; the rest would only say "nothing happened" every 25 s
                    val sampled = polls++ % 10 == 0L
                    Trace.mute(!sampled)
                    val ps = Trace.start("poll", null, "since" to seq)
                    val prev = Trace.enter(ps)
                    val t0 = System.currentTimeMillis()
                    val evs: List<JSONObject>
                    var reset = false
                    try {
                        val res = http("GET", "/events?since=$seq", null, 35000)
                        pollBeat = System.currentTimeMillis()
                        if (gen != pollGen) return
                        setOnline(true)
                        val newSeq = res.getInt("seq")
                        reset = res.optBoolean("reset")
                        val arr = res.getJSONArray("events")
                        val before = seq
                        evs = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { reset || it.optInt("seq") > before }
                        ps.attr("events", evs.size).attr("seq_after", newSeq).attr("transport", route).attr("reset", reset)
                        // advance only once the whole response parsed; one bad event must not replay the rest forever
                        seq = newSeq
                        if (evs.isNotEmpty() || reset) Trace.mute(false)
                    } catch (e: Exception) {
                        Trace.mute(false)
                        ps.fail(e.toString())
                        throw e
                    } finally {
                        Trace.exit(prev)
                        ps.end()
                        Trace.mute(false)
                    }
                    if (route == "usb") stopTunnelIfIdle()
                    if (reset) { scheduleRefresh(); requestSave() }
                    if (evs.isNotEmpty()) main.post {
                        for (ev in evs) Trace.span("event.apply", "type" to ev.optString("type"), "doc" to ev.optString("doc"), "seq" to ev.optInt("seq"), parent = ps) { s ->
                            runCatching { apply(ev) }.onFailure { s.fail(it.toString()); android.util.Log.w("reader", "event skipped: $ev", it) }
                        }
                        requestSave()
                        changed()
                    }
                    // a hub that answers instantly with nothing new must not turn this into a busy loop
                    if (evs.isEmpty() && System.currentTimeMillis() - t0 < 1000) java.lang.Thread.sleep(1000)
                }
            } catch (e: Exception) {
                failed(e); java.lang.Thread.sleep(3000)
            }
        }
    }

    private fun failed(e: Exception) {
        if (e is HttpError && e.code == 401) { token = null; setPaired(false); setOnline(true) } else setOnline(false)
    }

    private fun setOnline(v: Boolean) {
        if (online == v) return
        online = v
        Trace.event("online.change", "online" to v, "transport" to route)
        if (v) wake()
        changed()
    }
    private fun setPaired(v: Boolean) { if (paired != v) { paired = v; Trace.event("pairing", "paired" to v, "has_peer" to (peer() != null)); changed() } }

    private fun setRoute(r: String) {
        if (route != r) { Trace.event("transport.change", "from" to route, "to" to r); route = r; wake() }
    }

    @Volatile private var refreshQueued = false

    /** Many events can each ask for a library refresh; one in flight covers them all. */
    private fun scheduleRefresh() {
        if (refreshQueued) return
        refreshQueued = true
        kotlin.concurrent.thread(isDaemon = true) {
            refreshQueued = false
            runCatching { refreshLibrary() }
        }
    }

    /** GET /docs; an old hub without it 404s, and the cached list stays. */
    private fun refreshLibrary() {
        val res = try { http("GET", "/docs", null, 10000) } catch (e: HttpError) { if (e.code == 404) { setOnline(true); return } else throw e }
        setOnline(true)
        val arr = res.optJSONArray("docs") ?: return
        main.post {
            val fetch = mutableListOf<String>()
            val onHub = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                val id = d.getString("id")
                onHub += id
                val info = docs.getOrPut(id) { DocInfo(id, d.optString("title")) }
                if (!pendingFor(id)) info.settled = d.optBoolean("settled")
                info.title = d.optString("title").ifEmpty { info.title }
                info.src = d.optString("src")
                info.updated = d.opt("updated")?.toString() ?: ""
                if (d.optInt("version") > info.version || !hasMd(id)) fetch += id
            }
            docs.keys.filter { it !in onHub && !pendingFor(it) }.forEach { removeLocal(it) }
            val back = synchronized(lock) { failedItems.filter { docOf(it) in onHub } }
            if (back.isNotEmpty()) synchronized(lock) {
                back.forEach { it.remove("failed"); failedItems.remove(it); outbox.addLast(it) }
                persist(); lock.notifyAll()
            }
            requestSave(); changed()
            fetch.forEach { fetchDoc(it, null) }
            onHub.forEach { fetchThreads(it) }
        }
        kotlin.concurrent.thread(isDaemon = true) { runCatching { Todos.pull(http("GET", "/todos", null, 15000)) } }
    }

    private fun docOf(item: JSONObject): String {
        val b = item.optJSONObject("body") ?: return ""
        return b.optString("doc").ifEmpty { if (item.optString("path").startsWith("/docs/")) b.optString("id") else "" }
    }

    // a queued or failed settle/delete/message for this doc means the hub's view is about to change; don't overwrite it
    private fun pendingFor(doc: String) = synchronized(lock) { outbox.any { docOf(it) == doc } || failedItems.any { docOf(it) == doc } }

    /** Rebuilds threads and replies from the hub, for anything missed while offline or lost in a crash. */
    private fun fetchThreads(id: String) {
        kotlin.concurrent.thread(isDaemon = true) {
            val res = runCatching { http("GET", "/doc/threads?id=$id", null, 15000) }.getOrNull() ?: return@thread
            val arr = res.optJSONArray("threads") ?: return@thread
            main.post {
                var touched = false
                for (i in 0 until arr.length()) {
                    val h = arr.getJSONObject(i)
                    val tid = h.getString("id")
                    val t = threads.getOrPut(tid) {
                        touched = true
                        // position is unknown here; docV -1 makes the card follow its quoted block
                        ReviewThread(tid, id, null, h.optInt("page"), h.optString("quote"), h.optString("anchor"), 0f, docV = -1)
                    }
                    if (!h.isNull("label")) t.label = h.optString("label")
                    t.status = h.optString("status").ifEmpty { t.status }
                    val ms = h.optJSONArray("msgs") ?: continue
                    for (j in 0 until ms.length()) {
                        val m = ms.getJSONObject(j)
                        val text = if (m.isNull("text")) null else m.optString("text").ifEmpty { null }
                        val existing = t.msgs.find { it.id == m.getString("id") }
                        if (existing == null) { t.msgs += Msg(m.getString("id"), m.getString("author"), m.getString("kind"), text, null, m.optLong("durMs")); touched = true }
                        else if (text != null && existing.text != text) { existing.text = text; touched = true }
                    }
                }
                if (touched) { requestSave(); changed() }
            }
        }
    }

    private fun fetchDoc(id: String, label: String?) {
        kotlin.concurrent.thread(isDaemon = true) {
            val d = runCatching { http("GET", "/doc?id=$id", null, 15000) }.getOrNull() ?: return@thread
            val md = d.optString("md")
            if (md.isEmpty()) return@thread
            main.post {
                val info = docs.getOrPut(id) { DocInfo(id, "") }
                val v = d.optInt("version")
                if (v <= info.version && hasMd(id)) return@post
                val cur = File(docsDir, "$id.md")
                if (cur.exists()) {
                    val old = cur.readText()
                    if (old != md) { File(docsDir, "$id.prev.md").writeText(old); info.redline = label }
                }
                cur.writeText(md)
                info.version = v
                info.title = d.optString("title").ifEmpty { titleOf(md) ?: info.title.ifEmpty { id } }
                info.src = d.optString("src").ifEmpty { info.src }
                info.updated = d.opt("updated")?.toString() ?: System.currentTimeMillis().toString()
                info.touched = System.currentTimeMillis()
                requestSave(); changed()
            }
        }
    }

    private fun titleOf(md: String) = md.lineSequence().firstOrNull { it.startsWith("# ") }?.removePrefix("# ")?.trim()

    private fun apply(ev: JSONObject) {
        val doc = ev.optString("doc").ifEmpty { "default" }
        when (ev.getString("type")) {
            "message" -> {
                val m = ev.getJSONObject("msg")
                val t = threads[ev.getString("thread")] ?: run { fetchThreads(doc); return }
                t.label = ev.optString("label", t.label)
                // org.json turns JSON null into the string "null" via optString
                val text = if (m.isNull("text")) null else m.optString("text").ifEmpty { null }
                val existing = t.msgs.find { it.id == m.getString("id") }
                if (existing != null) existing.text = text ?: existing.text
                else t.msgs += Msg(m.getString("id"), m.getString("author"), m.getString("kind"), text, null, m.optLong("durMs"))
                if (m.getString("author") == "claude" && t.status == "open") t.status = "replied"
                if (m.getString("author") == "claude") docs[t.doc]?.settled = false
            }
            "status" -> threads[ev.getString("thread")]?.status = ev.getString("status")
            "todo" -> Todos.merge(ev.getJSONObject("todo"))
            "doc" -> {
                val label = ev.optString("label").ifEmpty { null }
                ev.optString("thread").takeIf { it.isNotEmpty() }?.let { threads[it]?.status = "updated" }
                docs.getOrPut(doc) { DocInfo(doc, "") }
                if (ev.optInt("version") > version(doc) || !hasMd(doc)) fetchDoc(doc, label)
                scheduleRefresh()
            }
            "docs" -> {
                if (ev.optBoolean("deleted")) removeLocal(doc)
                scheduleRefresh()
            }
            "open" -> {
                val info = docs.getOrPut(doc) { DocInfo(doc, "") }
                info.settled = false
                if (!hasMd(doc)) fetchDoc(doc, null)
                // a replayed open (after a reinstall or seq reset) must not yank the reader to an old doc
                val ts = ev.optLong("ts")
                val age = System.currentTimeMillis() / 1000 - ts
                if (ts > 0 && age > 120) { Trace.current()?.attr("decision", "ignored")?.attr("reason", "stale open, ${age}s old"); return }
                val act = foreground
                if (act != null) {
                    Trace.current()?.attr("decision", "navigated")
                    act.startActivity(Intent(act, MainActivity::class.java).putExtra("doc", doc)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                } else {
                    Trace.current()?.attr("decision", "marked")?.attr("reason", "app in background")
                    info.openedByClaude = true; info.touched = System.currentTimeMillis()
                }
            }
        }
    }

    private fun readToken(): String? {
        token?.let { return it }
        token = peer()?.optString("token")?.ifEmpty { null }
        return token
    }

    private fun http(method: String, path: String, body: String?, timeout: Int): JSONObject =
        Trace.span("sync.call", "method" to method, "path" to path.substringBefore('?')) { s ->
            try {
                rawHttp(method, path, body, timeout, s.traceparent).also { s.attr("transport", route) }
            } catch (e: HttpError) {
                s.attr("status", e.code).attr("transport", route)
                throw e
            }
        }

    class UnverifiedHub : java.io.IOException("loopback listener is not the paired hub")

    /** USB (adb reverse) when the cable is in and the listener proves it is the paired hub, otherwise the iroh tunnel. */
    private fun rawHttp(method: String, path: String, body: String?, timeout: Int, tp: String?): JSONObject {
        try {
            return usbHttp(method, path, body, timeout, tp).also { setRoute("usb") }
        } catch (e: java.io.IOException) {
            if (e !is java.net.ConnectException && e !is UnverifiedHub) throw e
            val p = peer() ?: throw e
            startTunnel()
            if (!tunnelUp) throw e
            lastIroh = System.currentTimeMillis()
            return irohHttp(p, method, path, body, timeout, tp).also { setRoute("iroh") }
        }
    }

    private fun irohHttp(p: JSONObject, method: String, path: String, body: String?, timeout: Int, tp: String?): JSONObject {
        val req = JSONObject().put("method", method).put("path", path).put("token", p.optString("token").ifEmpty { readToken() ?: "" })
        body?.let { req.put("body", it) }
        tp?.let { req.put("traceparent", it) }
        val res = JSONObject(Tunnel.call(p.getString("hub"), p.optString("relay"), req.toString(), timeout))
        val code = res.optInt("status")
        if (code == 0) throw java.io.IOException(res.optString("body"))
        if (code !in 200..299) throw HttpError(code, errorOf(res.optString("body")))
        setPaired(true)
        return JSONObject(res.optString("body").ifEmpty { "{}" })
    }

    private fun errorOf(body: String) = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty().take(80)

    private val rng = java.security.SecureRandom()

    // anything on the tablet can listen on 127.0.0.1:8787 while the cable is out, so the token only goes to a listener
    // that just signed a fresh nonce with the paired hub's key; checked per request since the listener can change between calls
    private fun usbListenerIsHub(hubId: String): Boolean {
        val nonce = ByteArray(16).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val c = URL("$BASE/hello?nonce=$nonce").openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 5000
        if (c.responseCode != 200) return false
        val sig = JSONObject(c.inputStream.bufferedReader().readText()).optString("sig")
        return Tunnel.available && Tunnel.verifyHub(hubId, nonce, sig)
    }

    private fun usbHttp(method: String, path: String, body: String?, timeout: Int, tp: String?): JSONObject {
        val hubId = peer()?.optString("hub")?.ifEmpty { null }
        val tok = readToken()
        if (tok != null && hubId != null) {
            if (!Trace.span("usb.verify") { usbListenerIsHub(hubId) }) throw UnverifiedHub()
        }
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 1500; c.readTimeout = timeout
        if (path.startsWith("/events")) pollConn = c
        if (tok != null && hubId != null) c.setRequestProperty("X-Reader-Token", tok)
        tp?.let { c.setRequestProperty("traceparent", it) }
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        if (code !in 200..299) throw HttpError(code, errorOf(runCatching { c.errorStream?.bufferedReader()?.readText() }.getOrNull() ?: ""))
        setPaired(true)
        return JSONObject(c.inputStream.bufferedReader().readText())
    }

    // called under `lock`; synchronous on purpose: the outbox is the only copy of unsent work
    private fun persist() {
        val text = JSONObject().put("queue", JSONArray(outbox.toList())).put("failed", JSONArray(failedItems.toList())).toString()
        val tmp = File(dir, "outbox.json.tmp")
        java.io.FileOutputStream(tmp).use { it.write(text.toByteArray()); it.fd.sync() }
        tmp.renameTo(File(dir, "outbox.json"))
    }

    private val saveNow = Runnable { save() }

    /** Coalesces bursts of changes into one write, shortly after they stop. */
    fun requestSave() { main.removeCallbacks(saveNow); main.postDelayed(saveNow, 500) }

    private fun saveIndex() {
        val arr = JSONArray()
        for (d in docs.values) arr.put(JSONObject().put("id", d.id).put("title", d.title).put("version", d.version).put("updated", d.updated)
            .put("src", d.src).put("redline", d.redline).put("openedByClaude", d.openedByClaude).put("lastOpened", d.lastOpened).put("touched", d.touched).put("settled", d.settled))
        val text = JSONObject().put("docs", arr).toString()
        Io.run { File(docsDir, "index.json").writeText(text) }
    }

    fun save() {
        val arr = JSONArray()
        for (t in threads.values) arr.put(JSONObject().put("id", t.id).put("doc", t.doc).put("label", t.label).put("page", t.page).put("quote", t.quote)
            .put("anchor", t.anchor).put("y", t.y.toDouble()).put("status", t.status).put("created", t.created).put("dy", t.dy.toDouble()).put("docV", t.docV)
            .put("msgs", JSONArray().apply { t.msgs.forEach { m -> put(JSONObject().put("id", m.id).put("author", m.author).put("kind", m.kind).put("text", m.text).put("file", m.file).put("durMs", m.durMs).put("at", m.at)) } }))
        val text = JSONObject().put("seq", seq).put("threads", arr).toString()
        Io.run { File(dir, "threads.json").writeText(text) }
        saveIndex()
    }

    private fun load() {
        fun clean(v: String?) = v?.takeIf { it.isNotEmpty() && it != "null" }
        runCatching {
            val a = JSONObject(File(docsDir, "index.json").readText()).getJSONArray("docs")
            for (i in 0 until a.length()) a.getJSONObject(i).let { d ->
                docs[d.getString("id")] = DocInfo(d.getString("id"), d.optString("title"), d.optInt("version"), d.optString("updated"), d.optString("src"),
                    clean(d.optString("redline")), d.optBoolean("openedByClaude"), d.optLong("lastOpened"), d.optLong("touched"), d.optBoolean("settled"))
            }
        }
        runCatching {
            val o = JSONObject(File(dir, "threads.json").readText())
            seq = o.optInt("seq")
            val arr = o.getJSONArray("threads")
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                val th = ReviewThread(t.getString("id"), t.optString("doc", "default"), clean(t.optString("label")), t.getInt("page"), t.getString("quote"), t.getString("anchor"),
                    t.getDouble("y").toFloat(), status = t.getString("status"), created = t.getLong("created"),
                    dy = t.optDouble("dy", 0.0).toFloat(), docV = t.optInt("docV", -1))
                val ms = t.getJSONArray("msgs")
                for (j in 0 until ms.length()) ms.getJSONObject(j).let { m ->
                    th.msgs += Msg(m.getString("id"), m.getString("author"), m.getString("kind"), clean(m.optString("text")),
                        clean(m.optString("file")), m.optLong("durMs"), m.optLong("at"))
                }
                threads[th.id] = th
            }
        }
        runCatching {
            val text = File(dir, "outbox.json").readText()
            val o = if (text.trimStart().startsWith("[")) JSONObject().put("queue", JSONArray(text)) else JSONObject(text)
            o.optJSONArray("queue")?.let { a -> for (i in 0 until a.length()) outbox.addLast(a.getJSONObject(i)) }
            o.optJSONArray("failed")?.let { a -> for (i in 0 until a.length()) failedItems += a.getJSONObject(i) }
        }
    }

    fun summary(t: ReviewThread): String {
        val mine = t.msgs.lastOrNull { it.author == "me" }
        val theirs = t.msgs.lastOrNull { it.author == "claude" }
        val me = when { mine == null -> ""; mine.text != null -> mine.text!!; mine.kind == "ink" -> "(handwriting)"; mine.kind == "diagram" -> "(diagram)"; else -> "(voice, transcribing...)" }
        return buildString {
            append(me.take(140))
            if (theirs != null) append("\nClaude: ").append(theirs.text?.take(200))
        }
    }
}
