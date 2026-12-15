package xyz.gripdev.reader

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import android.text.style.MetricAffectingSpan

enum class Kind { H1, H2, PARA, BULLET, CODE, TABLE, IMAGE, CHART }

private val IMAGE_LINE = Regex("""^!\[([^\]]*)\]\(\s*([^)\s]+)[^)]*\)\s*$""")

val RED = Color.rgb(0xC6, 0x28, 0x28)

class MonoSpan : MetricAffectingSpan() {
    private fun apply(p: TextPaint) { p.typeface = Typeface.MONOSPACE; p.textSize *= 0.92f }
    override fun updateDrawState(tp: TextPaint) = apply(tp)
    override fun updateMeasureState(tp: TextPaint) = apply(tp)
}

enum class Change { NONE, CHANGED, INSERTED, DELETED }

private data class Entry(val kind: Kind, val text: String, val styled: CharSequence? = null, val change: Change = Change.NONE)

class Block(val id: Int, val kind: Kind, val text: String, val height: Int, val change: Change = Change.NONE, val paint: (Canvas) -> Unit) {
    var page = 0
    var top = 0f
    val bottom get() = top + height
}

class DocLayout(md: String, val width: Int, val height: Int, density: Float, prevMd: String? = null, val tag: String? = null, val notes: Boolean = true) {
    val left = width * 0.06f
    val textWidth = (width * if (notes) 0.62f else 0.88f).toInt()
    val marginX = if (notes) width * 0.71f else width.toFloat()
    private val topY = height * 0.04f
    private val bottomY = height * 0.95f

    private val bodySp = ReaderPrefs.body
    private val lineMult = ReaderPrefs.lineMult
    private val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = bodySp * density; typeface = ReaderPrefs.face }
    private val h1 = TextPaint(body).apply { textSize = bodySp * 1.6f * density; typeface = ReaderPrefs.boldFace }
    private val h2 = TextPaint(body).apply { textSize = bodySp * 1.3f * density; typeface = ReaderPrefs.boldFace }
    private val code = TextPaint(body).apply { textSize = 11.5f * density; typeface = Typeface.MONOSPACE }
    private val minCode = 10.5f * density
    private val rule = Paint().apply { color = Color.LTGRAY; strokeWidth = 2f }
    private val grid = Paint().apply { color = Color.GRAY; strokeWidth = 2f }
    private val cell = TextPaint(body).apply { textSize = bodySp * 0.86f * density }
    private val cellHead = TextPaint(cell).apply { typeface = ReaderPrefs.boldFace }
    private val pad = 6 * density
    private val footer = TextPaint(body).apply { textSize = 13 * density }
    private val bar = Paint().apply { color = RED }
    private val tagPaint = TextPaint(body).apply { textSize = 13 * density; typeface = ReaderPrefs.boldFace }

    val blocks: List<Block>
    val pageCount: Int
    val title: String

    init {
        val parsed = parse(md)
        title = parsed.firstOrNull { it.first == Kind.H1 }?.second ?: "Untitled"
        val entries = if (prevMd != null) redline(parse(prevMd), parsed) else parsed.map { Entry(it.first, it.second) }
        blocks = entries.mapIndexed { i, e ->
            when (e.kind) {
                Kind.TABLE -> tableBlock(i, e.text, e.change)
                Kind.IMAGE -> imageBlock(i, e.text, e.change)
                Kind.CHART -> Chart(e.text, textWidth, body.textSize).let { ch -> Block(i, Kind.CHART, ch.label, ch.height, e.change) { c -> ch.draw(c) } }
                else -> layoutFor(e.kind, e.text, e.styled).let { l -> Block(i, e.kind, e.text, l.height, e.change) { c -> l.draw(c) } }
            }
        }
        var page = 0
        var y = topY
        for (b in blocks) {
            val gap = when (b.kind) { Kind.H1, Kind.H2 -> body.textSize * 1.3f; Kind.BULLET -> body.textSize * 0.25f; else -> body.textSize * 0.7f }
            if (y > topY && y + gap + b.height > bottomY) { page++; y = topY }
            b.page = page
            b.top = if (y == topY) y else y + gap
            y = b.bottom
        }
        pageCount = page + 1
    }

    private fun layoutFor(k: Kind, t: String, styled: CharSequence? = null): StaticLayout {
        val paint = when (k) { Kind.H1 -> h1; Kind.H2 -> h2; Kind.CODE -> fitCode(t); else -> body }
        val text = styled ?: if (k == Kind.CODE) t else inline(t)
        val w = if (k == Kind.BULLET) textWidth - (body.textSize * 1.2f).toInt() else textWidth
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, w)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, if (k == Kind.CODE) 1.0f else lineMult)
            .setIncludePad(false)
            .setBreakStrategy(if (k == Kind.CODE) Layout.BREAK_STRATEGY_SIMPLE else Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(if (k == Kind.CODE) Layout.HYPHENATION_FREQUENCY_NONE else Layout.HYPHENATION_FREQUENCY_NORMAL)
            .build()
    }

    // diagrams must not wrap, so each code block gets the largest monospace size that fits its widest line
    private fun fitCode(t: String): TextPaint {
        val cols = (t.lines().maxOfOrNull { it.length } ?: 1).coerceAtLeast(1)
        val perPx = code.measureText("M") / code.textSize
        return TextPaint(code).apply { textSize = (textWidth / (cols * perPx) * 0.98f).coerceIn(minCode, body.textSize * 0.9f) }
    }

    // scaled to the text column, never above 2x (upscaled bitmaps blur on the 300 dpi layer)
    private fun imageBlock(id: Int, line: String, change: Change): Block {
        val m = IMAGE_LINE.find(line.trim())
        val alt = m?.groupValues?.get(1).orEmpty()
        val url = m?.groupValues?.get(2).orEmpty()
        val caption = TextPaint(footer).apply { textSize = body.textSize * 0.8f }
        val capLayout = alt.takeIf { it.isNotBlank() }?.let {
            StaticLayout.Builder.obtain(it, 0, it.length, caption, textWidth).setIncludePad(false).build()
        }
        val capH = capLayout?.let { it.height + pad } ?: 0f
        val bmp = if (url.startsWith("data:")) runCatching {
            val bytes = Base64.decode(url.substringAfter(","), Base64.DEFAULT)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= textWidth) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() else null
        val label = "[image] " + alt.ifBlank { url.takeIf { !it.startsWith("data:") }.orEmpty() }
        if (bmp == null) {
            val msg = if (url.startsWith("data:")) "image could not be decoded" else "image not shipped: $url"
            val h = body.textSize * 3
            return Block(id, Kind.IMAGE, label, (h + capH).toInt(), change) { c ->
                c.drawRect(0f, 0f, textWidth.toFloat(), h, Paint().apply { color = Color.LTGRAY; style = Paint.Style.STROKE; strokeWidth = 3f })
                c.drawText(msg, pad * 2, h / 2 + caption.textSize / 3, caption)
                capLayout?.let { c.save(); c.translate(0f, h + pad); it.draw(c); c.restore() }
            }
        }
        val maxH = (bottomY - topY) * 0.85f - capH
        val scale = minOf(textWidth / bmp.width.toFloat(), maxH / bmp.height, 2f)
        val w = bmp.width * scale; val h = bmp.height * scale
        val x0 = (textWidth - w) / 2
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        return Block(id, Kind.IMAGE, label, (h + capH).toInt(), change) { c ->
            c.drawBitmap(bmp, null, RectF(x0, 0f, x0 + w, h), paint)
            capLayout?.let { c.save(); c.translate(0f, h + pad); it.draw(c); c.restore() }
        }
    }

    private fun tableBlock(id: Int, t: String, change: Change = Change.NONE): Block {
        val rows = t.lines().map { r -> r.trim().trim('|').split("|").map { it.trim() } }
        val n = rows.maxOf { it.size }
        val weight = (0 until n).map { c -> rows.maxOf { it.getOrNull(c)?.length ?: 0 }.coerceIn(6, 60).toFloat() }
        val widths = weight.map { (textWidth * it / weight.sum()).toInt() }
        val laid = rows.mapIndexed { ri, r ->
            (0 until n).map { c ->
                val txt = inline(r.getOrNull(c) ?: "")
                StaticLayout.Builder.obtain(txt, 0, txt.length, if (ri == 0) cellHead else cell, (widths[c] - 2 * pad).toInt().coerceAtLeast(10))
                    .setLineSpacing(0f, 1.1f).setIncludePad(false)
                    .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY).setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL).build()
            }
        }
        val rowH = laid.map { r -> r.maxOf { it.height } + 2 * pad }
        val total = rowH.sum().toInt()
        return Block(id, Kind.TABLE, rows.joinToString(" / ") { it.joinToString(" | ") }, total, change) { c ->
            var y = 0f
            c.drawLine(0f, 0f, textWidth.toFloat(), 0f, grid)
            laid.forEachIndexed { ri, r ->
                var x = 0f
                r.forEachIndexed { ci, l ->
                    c.save(); c.translate(x + pad, y + pad); l.draw(c); c.restore()
                    x += widths[ci]
                }
                y += rowH[ri]
                c.drawLine(0f, y, textWidth.toFloat(), y, if (ri == 0) body else grid)
            }
            var x = 0f
            c.drawLine(0f, 0f, 0f, y, grid)
            for (w in widths) { x += w; c.drawLine(x, 0f, x, y, grid) }
        }
    }

    private fun inline(s: String): CharSequence {
        val out = SpannableStringBuilder()
        val re = Regex("""\*\*(.+?)\*\*|`([^`]+)`""")
        var last = 0
        for (m in re.findAll(s)) {
            out.append(s, last, m.range.first)
            val start = out.length
            if (m.groupValues[1].isNotEmpty()) {
                out.append(m.groupValues[1]); out.setSpan(BoldSpan(ReaderPrefs.boldFace), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                out.append(m.groupValues[2]); out.setSpan(MonoSpan(), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            last = m.range.last + 1
        }
        out.append(s, last, s.length)
        return out
    }

    fun draw(c: Canvas, page: Int) {
        c.drawColor(Color.WHITE)
        if (notes) c.drawLine(marginX, topY, marginX, bottomY, rule)
        for (b in blocks) {
            if (b.page != page) continue
            c.save()
            val x = if (b.kind == Kind.BULLET) left + body.textSize * 1.2f else left
            if (b.kind == Kind.BULLET) c.drawCircle(left + body.textSize * 0.4f, b.top + body.textSize * 0.6f, body.textSize * 0.16f, body)
            if (b.kind == Kind.CODE) c.drawLine(left - 10f, b.top, left - 10f, b.bottom, rule)
            if (b.change != Change.NONE) {
                c.drawRect(left * 0.45f, b.top, left * 0.45f + 7f, b.bottom, bar)
                tag?.let { c.drawText(it, left * 0.05f, b.top + tagPaint.textSize, tagPaint) }
            }
            c.translate(x, b.top)
            b.paint(c)
            c.restore()
        }
        val label = "${page + 1} / $pageCount"
        c.drawText(label, width / 2f - footer.measureText(label) / 2, height * 0.985f, footer)
    }

    fun blockForQuote(q: String): Block? {
        val key = norm(q).take(60)
        if (key.isEmpty()) return null
        return blocks.firstOrNull { it.change != Change.DELETED && norm(it.text).startsWith(key) }
            ?: blocks.firstOrNull { it.change != Change.DELETED && norm(it.text).contains(key.take(30)) }
    }

    private fun norm(s: String) = s.replace("**", "").replace("`", "").replace(Regex("\\s+"), " ").trim().lowercase()

    private fun redline(old: List<Pair<Kind, String>>, new: List<Pair<Kind, String>>): List<Entry> {
        val n = old.size; val m = new.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0)
            dp[i][j] = if (old[i].second == new[j].second) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        val out = mutableListOf<Entry>()
        var i = 0; var j = 0
        val dels = mutableListOf<Int>(); val ins = mutableListOf<Int>()
        // changes are marked only by the bar in the left gutter; text renders as the new version, removals leave no text
        var removed = false
        fun flush() {
            ins.forEach { out += Entry(new[it].first, new[it].second, null, Change.CHANGED) }
            removed = removed || (dels.isNotEmpty() && ins.isEmpty())
            dels.clear(); ins.clear()
        }
        while (i < n || j < m) {
            if (i < n && j < m && old[i].second == new[j].second) {
                flush()
                out += Entry(new[j].first, new[j].second, null, if (removed) Change.CHANGED else Change.NONE)
                removed = false; i++; j++
            }
            else if (j < m && (i >= n || dp[i][j + 1] >= dp[i + 1][j])) ins += j++
            else dels += i++
        }
        flush()
        return out
    }

    private fun plain(s: String) = s.replace("**", "").replace("`", "")

    fun blocksIn(page: Int, top: Float, bottom: Float): List<Block> =
        blocks.filter { it.page == page && it.bottom >= top && it.top <= bottom }.ifEmpty { listOfNotNull(blockAt(page, (top + bottom) / 2)) }

    fun blockAt(page: Int, y: Float): Block? =
        blocks.filter { it.page == page }.minByOrNull {
            when { y < it.top -> it.top - y; y > it.bottom -> y - it.bottom; else -> 0f }
        }

    companion object {
        private val RAW = setOf(Kind.CODE, Kind.TABLE, Kind.IMAGE, Kind.CHART)

        fun parse(md: String): List<Pair<Kind, String>> {
            val out = mutableListOf<Pair<Kind, String>>()
            val lines = md.lines()
            var i = 0
            fun special(l: String) = l.isBlank() || l.startsWith("#") || l.startsWith("```") || l.startsWith("|") || l.startsWith("- ") ||
                Regex("""^\d+\. """).containsMatchIn(l) || IMAGE_LINE.matches(l.trim())
            while (i < lines.size) {
                val l = lines[i]
                when {
                    l.startsWith("```") -> {
                        val lang = l.removePrefix("```").trim().lowercase()
                        val buf = mutableListOf<String>(); i++
                        while (i < lines.size && !lines[i].startsWith("```")) buf += lines[i++]
                        i++
                        out += (if (lang == "chart") Kind.CHART else Kind.CODE) to buf.joinToString("\n")
                    }
                    IMAGE_LINE.matches(l.trim()) -> { out += Kind.IMAGE to l.trim(); i++ }
                    l.startsWith("|") -> {
                        val buf = mutableListOf<String>()
                        while (i < lines.size && lines[i].startsWith("|")) buf += lines[i++]
                        out += Kind.TABLE to buf.filterNot { it.matches(Regex("""^\|[-:| ]+\|$""")) }.joinToString("\n")
                    }
                    l.startsWith("## ") || l.startsWith("### ") -> { out += Kind.H2 to l.trimStart('#', ' '); i++ }
                    l.startsWith("# ") -> { out += Kind.H1 to l.removePrefix("# "); i++ }
                    l.isBlank() -> i++
                    l.startsWith("- ") || Regex("""^\d+\. """).containsMatchIn(l) -> {
                        val sb = StringBuilder(l.removePrefix("- ")); i++
                        while (i < lines.size && lines[i].startsWith("  ") && lines[i].isNotBlank()) sb.append(' ').append(lines[i++].trim())
                        out += Kind.BULLET to sb.toString()
                    }
                    else -> {
                        val sb = StringBuilder(l); i++
                        while (i < lines.size && !special(lines[i])) sb.append(' ').append(lines[i++].trim())
                        out += Kind.PARA to sb.toString()
                    }
                }
            }
            return out
        }
    }
}
