package xyz.gripdev.reader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Pt(val x: Float, val y: Float, val p: Float, val t: Long)

enum class Style { FOUNTAIN, PENCIL }

sealed class Item {
    abstract val id: Long
    abstract val page: Int
    abstract val block: Int
}

data class InkStroke(
    override val id: Long, override val page: Int, override val block: Int,
    val style: Style, val width: Float, val pts: List<Pt>,
) : Item()

data class VoiceNote(
    override val id: Long, override val page: Int, override val block: Int,
    val x: Float, val y: Float, val file: String, val durMs: Long,
) : Item()

/** One background thread for disk writes, so the UI thread never waits on flash storage. */
object Io {
    private val ex = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "reader-io").apply { isDaemon = true } }
    fun run(block: () -> Unit) { ex.execute { runCatching(block).onFailure { android.util.Log.w("Reader", "io failed", it) } } }
    /** Waits for queued writes, e.g. before reading a file back. */
    fun sync() { runCatching { ex.submit {}.get() } }
}

/**
 * Ink per doc as JSONL: a header line with the layout it was drawn on, then one item per line,
 * so committing a stroke is an append rather than a rewrite of every stroke so far.
 */
object Store {
    private fun header(layout: String) = JSONObject().put("layout", layout).toString()

    fun rewrite(f: File, items: List<Item>, layout: String) {
        val text = buildString {
            append(header(layout)).append('\n')
            items.forEach { append(toJson(it, full = true)).append('\n') }
        }
        Io.run {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(f)
        }
    }

    // synchronous: a stroke is only on disk here until its comment is queued, and appends are tiny
    fun append(f: File, item: Item, layout: String) {
        val line = toJson(item, full = true).toString()
        Io.sync()
        if (!f.exists()) f.writeText(header(layout) + "\n")
        f.appendText(line + "\n")
    }

    /** Ink is in screen coordinates, so it is dropped when the layout it was drawn on has changed. */
    fun load(f: File, layout: String): List<Item> {
        Io.sync()
        if (!f.exists()) return emptyList()
        return runCatching {
            val lines = f.readLines().filter { it.isNotBlank() }
            if (lines.isEmpty() || JSONObject(lines[0]).optString("layout") != layout) emptyList()
            else lines.drop(1).mapNotNull { l -> runCatching { fromJson(JSONObject(l)) }.getOrNull() }
        }.getOrDefault(emptyList())
    }

    fun toJson(it: Item, full: Boolean): JSONObject = when (it) {
        is InkStroke -> JSONObject().put("type", "ink").put("id", it.id).put("page", it.page).put("block", it.block)
            .put("style", it.style.name).put("width", it.width.toDouble()).apply {
                val xs = it.pts.map { p -> p.x }; val ys = it.pts.map { p -> p.y }
                put("bbox", JSONArray(listOf(xs.min(), ys.min(), xs.max(), ys.max()).map { v -> v.toDouble() }))
                if (full) put("pts", JSONArray().apply { it.pts.forEach { p -> put(p.x.toDouble()); put(p.y.toDouble()); put(p.p.toDouble()); put(p.t) } })
            }
        is VoiceNote -> JSONObject().put("type", "voice").put("id", it.id).put("page", it.page).put("block", it.block)
            .put("x", it.x.toDouble()).put("y", it.y.toDouble()).put("file", it.file).put("durMs", it.durMs)
    }

    private fun fromJson(o: JSONObject): Item = when (o.getString("type")) {
        "ink" -> {
            val a = o.getJSONArray("pts")
            val pts = (0 until a.length() / 4).map { i ->
                Pt(a.getDouble(i * 4).toFloat(), a.getDouble(i * 4 + 1).toFloat(), a.getDouble(i * 4 + 2).toFloat(), a.getLong(i * 4 + 3))
            }
            InkStroke(o.getLong("id"), o.getInt("page"), o.getInt("block"), Style.valueOf(o.getString("style")), o.getDouble("width").toFloat(), pts)
        }
        else -> VoiceNote(o.getLong("id"), o.getInt("page"), o.getInt("block"), o.getDouble("x").toFloat(), o.getDouble("y").toFloat(), o.getString("file"), o.getLong("durMs"))
    }
}
