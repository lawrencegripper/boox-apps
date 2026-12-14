package xyz.gripdev.reader

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/** Spans with W3C ids, buffered on disk and shipped to the hub's /trace, so tablet and hub read as one trace. */
object Trace {
    private const val TAG = "Reader"
    private const val CAP_BYTES = 2L * 1024 * 1024
    private val rnd = SecureRandom()
    private val lock = Any()
    private var file: File? = null
    private val current = ThreadLocal<Span?>()
    private val muted = ThreadLocal<Boolean>()
    // spans land in memory first; traceLoop moves them to disk off the UI thread
    private val mem = ArrayList<String>()
    @Volatile private var onDisk = 0

    /** Drops spans ended on this thread while set, for sampled-out work like empty polls. */
    fun mute(on: Boolean) = muted.set(on)

    class Span internal constructor(val name: String, val traceId: String, val spanId: String, val parentId: String?) {
        val attrs = JSONObject()
        var error: String? = null
        private val startMs = System.currentTimeMillis()
        private val t0 = SystemClock.elapsedRealtimeNanos()
        val traceparent get() = "00-$traceId-$spanId-01"
        fun attr(k: String, v: Any?): Span { attrs.put(k, v ?: JSONObject.NULL); return this }
        fun fail(msg: String) { error = msg }
        fun end() = record(this, startMs, (SystemClock.elapsedRealtimeNanos() - t0) / 1e6)
    }

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "spans.jsonl").also { f -> onDisk = runCatching { f.readLines().count { it.isNotBlank() } }.getOrDefault(0) }
    }

    fun current(): Span? = current.get()

    fun start(name: String, parent: Span? = current.get(), vararg attrs: Pair<String, Any?>): Span =
        Span(name, parent?.traceId ?: hex(16), hex(8), parent?.spanId).also { s -> attrs.forEach { (k, v) -> s.attr(k, v) } }

    inline fun <T> span(name: String, vararg attrs: Pair<String, Any?>, parent: Span? = current(), block: (Span) -> T): T {
        val s = start(name, parent, *attrs)
        val prev = enter(s)
        try {
            return block(s)
        } catch (e: Throwable) {
            s.fail(e.toString())
            throw e
        } finally {
            exit(prev)
            s.end()
        }
    }

    /** A zero-length span for a decision, e.g. why a redraw happened or an open was ignored. */
    fun event(name: String, vararg attrs: Pair<String, Any?>) = start(name, current.get(), *attrs).end()

    /** Parent for work that resumes later, e.g. an outbox item sent after the span that queued it ended. */
    fun remoteParent(tp: String?): Span? {
        val p = tp?.split('-') ?: return null
        return if (p.size == 4 && p[1].length == 32 && p[2].length == 16) Span("", p[1], p[2], null) else null
    }

    fun enter(s: Span): Span? = current.get().also { current.set(s) }
    fun exit(prev: Span?) = current.set(prev)

    private fun hex(bytes: Int): String {
        val b = ByteArray(bytes).also { rnd.nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun record(s: Span, startMs: Long, durMs: Double) {
        val rec = JSONObject()
            .put("trace_id", s.traceId).put("span_id", s.spanId).put("parent_id", s.parentId ?: JSONObject.NULL)
            .put("name", s.name).put("start", startMs).put("duration_ms", Math.round(durMs * 10) / 10.0)
            .put("status", if (s.error != null) "error" else "ok").put("error", s.error ?: JSONObject.NULL)
            .put("attrs", s.attrs)
        if (muted.get() == true) return
        Log.i(TAG, "${s.name} ${"%.1f".format(durMs)}ms ${s.attrs}" + (s.error?.let { " ERROR $it" } ?: ""))
        synchronized(lock) { mem += rec.toString() }
    }

    fun pending(): Int = synchronized(lock) { mem.size } + onDisk

    fun flushToDisk() = synchronized(lock) {
        val f = file ?: return@synchronized
        if (mem.isEmpty()) return@synchronized
        runCatching {
            // keep the newest half when the buffer outgrows its cap (hub unreachable for a long time)
            if (f.exists() && f.length() > CAP_BYTES) f.writeText(f.readLines().let { it.drop(it.size / 2) }.joinToString("\n", postfix = "\n"))
            f.appendText(mem.joinToString("\n", postfix = "\n"))
            onDisk += mem.size
            mem.clear()
        }
    }

    /** Removes and returns up to `max` buffered spans; `putBack` restores them if shipping fails. */
    fun drain(max: Int = 200): List<String> = synchronized(lock) {
        flushToDisk()
        val f = file?.takeIf { it.exists() } ?: return emptyList()
        val lines = f.readLines().filter { it.isNotBlank() }
        val (take, keep) = lines.take(max) to lines.drop(max)
        f.writeText(if (keep.isEmpty()) "" else keep.joinToString("\n", postfix = "\n"))
        onDisk = keep.size
        take
    }

    fun putBack(lines: List<String>) = synchronized(lock) {
        val f = file ?: return
        val rest = if (f.exists()) f.readText() else ""
        f.writeText(lines.joinToString("\n", postfix = "\n") + rest)
        onDisk += lines.size
    }
}
