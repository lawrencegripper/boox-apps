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

enum class Kind { H1, H2, H3, PARA, BULLET, CODE, TABLE, IMAGE, CHART, DETAILS }

private const val FIELD = "\u0000"
private val SUMMARY = Regex("""<summary>(.*?)</summary>""", RegexOption.DOT_MATCHES_ALL)
private val IMAGE_LINE = Regex("""^!\[([^\]]*)\]\(\s*([^)\s]+)[^)]*\)\s*$""")

val RED = Color.rgb(0xC6, 0x28, 0x28)

class MonoSpan : MetricAffectingSpan() {
    private fun apply(p: TextPaint) { p.typeface = Typeface.MONOSPACE; p.textSize *= 0.92f }
    override fun updateDrawState(tp: TextPaint) = apply(tp)
    override fun updateMeasureState(tp: TextPaint) = apply(tp)
}

enum class NotesMode { AUTO, ON, OFF }

enum class Change { NONE, CHANGED, INSERTED, DELETED }

private data class Entry(val kind: Kind, val text: String, val styled: CharSequence? = null, val change: Change = Change.NONE)

class Block(val id: Int, val kind: Kind, val text: String, val height: Int, val change: Change = Change.NONE, val paint: (Canvas) -> Unit) {
    var page = 0
    var top = 0f
    var depth = 0
    var group: String? = null
    var folds: List<String> = emptyList()
    var open = false
    val bottom get() = top + height
}

class DocLayout(
    md: String, val width: Int, val height: Int, density: Float, prevMd: String? = null, val tag: String? = null,
    val mode: NotesMode = NotesMode.AUTO, private val flipped: Set<String> = emptySet(), commentQuotes: List<String> = emptyList(),
) {
    val left = width * 0.06f
    private val narrowW = (width * 0.62f).toInt()
    private val wideW = (width * 0.88f).toInt()
    // the width blocks are being built at; draw closures capture their own copy
    private var textWidth = narrowW
    private val narrowPages = HashSet<Int>()
    private val decoded = HashMap<String, android.graphics.Bitmap?>()
    val quotesKey = commentQuotes.hashCode()

    fun notesOn(page: Int) = page in narrowPages
    fun textWidthOf(page: Int) = if (notesOn(page)) narrowW else wideW
    fun marginXOf(page: Int) = if (notesOn(page)) width * 0.71f else width.toFloat()
    fun pageSig(page: Int) = (if (notesOn(page)) "n" else "w") + blocks.filter { it.page == page }.joinToString(",") { "${it.id}@${it.top.toInt()}" }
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
    private val foldHead = TextPaint(body).apply { typeface = ReaderPrefs.boldFace }
    private val foldMeta = TextPaint(body).apply { textSize = bodySp * 0.8f * density }
    private val foldBox = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.GRID; style = Paint.Style.STROKE; strokeWidth = 3f }

    val blocks: List<Block>
    val pageCount: Int
    val title: String

    init {
        val parsed = parse(md)
        title = parsed.firstOrNull { it.first == Kind.H1 }?.second ?: "Untitled"
        val entries = if (prevMd != null) redline(parse(prevMd), parsed) else parsed.map { Entry(it.first, it.second) }
        textWidth = narrowW
        val narrow = if (mode != NotesMode.OFF) expand(entries) else emptyList()
        textWidth = wideW
        val wide = if (mode != NotesMode.ON) expand(entries) else emptyList()
        val ref = narrow.ifEmpty { wide }
        val commented = commentQuotes.mapNotNull { matchIn(ref, it)?.id }.toSet()
        val out = ArrayList<Block>()
        var i = 0
        var page = 0
        // AUTO: a page is laid out narrow, with the margin, only when a commented block lands on it
        while (i < ref.size) {
            val end = when (mode) {
                NotesMode.ON -> place(narrow, i, page).also { narrowPages += page; out += narrow.subList(i, it) }
                NotesMode.OFF -> place(wide, i, page).also { out += wide.subList(i, it) }
                NotesMode.AUTO -> {
                    val we = place(wide, i, page)
                    val firstC = (i until we).firstOrNull { wide[it].id in commented }
                    if (firstC == null) we.also { out += wide.subList(i, it) }
                    else {
                        val ne = place(narrow, i, page)
                        if ((i until ne).any { narrow[it].id in commented }) ne.also { narrowPages += page; out += narrow.subList(i, it) }
                        else place(wide, i, page, stopBefore = firstC).also { out += wide.subList(i, it) }
                    }
                }
            }
            i = end
            page++
        }
        blocks = out
        pageCount = maxOf(page, 1)
    }

    private fun place(list: List<Block>, from: Int, page: Int, stopBefore: Int = Int.MAX_VALUE): Int {
        var y = topY
        var i = from
        while (i < list.size && i < stopBefore) {
            val b = list[i]
            val leaving = if (i > from) (list[i - 1].folds.size - b.folds.size) else 0
            val gap = when (b.kind) { Kind.H1, Kind.H2, Kind.H3 -> body.textSize * 1.3f; Kind.BULLET -> body.textSize * 0.25f; else -> body.textSize * 0.7f } + maxOf(leaving, 0) * pad * 2.5f
            val keep = if (b.open) minOf(list.getOrNull(i + 1)?.height?.toFloat() ?: 0f, body.textSize * 3) else 0f
            if (y > topY && y + gap + b.height + keep > bottomY) break
            b.page = page
            b.top = if (y == topY) y else y + gap
            y = b.bottom
            i++
        }
        return i
    }

    private fun build(id: Int, e: Entry): Block = when (e.kind) {
        Kind.TABLE -> tableBlock(id, e.text, e.change)
        Kind.IMAGE -> imageBlock(id, e.text, e.change)
        Kind.CHART -> Chart(e.text, textWidth, body.textSize).let { ch -> Block(id, Kind.CHART, ch.label, ch.height, e.change) { c -> ch.draw(c) } }
        else -> layoutFor(e.kind, e.text, e.styled).let { l -> Block(id, e.kind, e.text, l.height, e.change) { c -> l.draw(c) } }
    }

    // ids number the fully expanded doc so comment anchors don't move when a fold opens
    private fun expand(entries: List<Entry>): List<Block> {
        val out = mutableListOf<Block>()
        val seen = HashMap<String, Int>()
        var nextId = 0
        fun size(list: List<Pair<Kind, String>>): Int = list.sumOf { (k, t) -> 1 + if (k == Kind.DETAILS) size(parse(t.split(FIELD)[1])) else 0 }
        fun walk(list: List<Entry>, depth: Int, folds: List<String>) {
            for (e in list) {
                if (e.kind != Kind.DETAILS) { out += build(nextId++, e).also { it.depth = depth; it.folds = folds }; continue }
                val (summary, inner, dflt) = e.text.split(FIELD)
                val n = seen.merge(summary, 1, Int::plus)!!
                val key = if (n == 1) summary else "$summary#$n"
                val open = (dflt == "1") xor (key in flipped)
                val parsed = parse(inner)
                out += foldBlock(nextId++, summary, inner, open, depth, e.change).also { it.depth = depth; it.group = key; it.open = open; it.folds = folds }
                if (open) walk(parsed.map { Entry(it.first, it.second, null, e.change) }, depth + 1, folds + key) else nextId += size(parsed)
            }
        }
        walk(entries, 0, emptyList())
        return out
    }

    private fun foldX(depth: Int) = pad * (2.5f - 1.2f * depth)

    private fun foldBlock(id: Int, summary: String, inner: String, open: Boolean, depth: Int, change: Change): Block {
        val lines = inner.lines().count { it.isNotBlank() && !it.trimStart().startsWith("```") }
        val meta = if (open) "tap to hide" else "$lines lines · tap to open"
        val metaW = foldMeta.measureText(meta)
        val label = inline((if (open) "▾  " else "▸  ") + summary)
        val l = StaticLayout.Builder.obtain(label, 0, label.length, foldHead, (textWidth - metaW - pad * 6).toInt().coerceAtLeast(10))
            .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY).build()
        val h = l.height + pad * 3
        val tw = textWidth
        val x0 = -foldX(depth); val x1 = tw + foldX(depth)
        return Block(id, Kind.DETAILS, "$summary: ${plain(inner).replace(Regex("\\s+"), " ").trim()}", h.toInt(), change) { c ->
            if (open) c.drawLine(x0, h, x1, h, foldBox) else c.drawRoundRect(RectF(x0, 0f, x1, h), pad, pad, foldBox)
            c.save(); c.translate(pad * 2, pad * 1.5f); l.draw(c); c.restore()
            c.drawText(meta, tw - metaW - pad * 2, pad * 1.5f + foldHead.textSize * 0.95f, foldMeta)
        }
    }

    fun foldAt(page: Int, x: Float, y: Float): Block? =
        blocks.firstOrNull { it.kind == Kind.DETAILS && it.page == page && y in it.top..it.bottom.toFloat() && x in left..left + textWidthOf(page) }

    private fun layoutFor(k: Kind, t: String, styled: CharSequence? = null): StaticLayout {
        val paint = when (k) { Kind.H1 -> h1; Kind.H2, Kind.H3 -> h2; Kind.CODE -> fitCode(t); else -> body }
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
        val tw = textWidth
        val caption = TextPaint(footer).apply { textSize = body.textSize * 0.8f }
        val capLayout = alt.takeIf { it.isNotBlank() }?.let {
            StaticLayout.Builder.obtain(it, 0, it.length, caption, textWidth).setIncludePad(false).build()
        }
        val capH = capLayout?.let { it.height + pad } ?: 0f
        val bmp = if (url.startsWith("data:")) decoded.getOrPut(url) { runCatching {
            val bytes = Base64.decode(url.substringAfter(","), Base64.DEFAULT)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= wideW) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() } else null
        val label = "[image] " + alt.ifBlank { url.takeIf { !it.startsWith("data:") }.orEmpty() }
        if (bmp == null) {
            val msg = if (url.startsWith("data:")) "image could not be decoded" else "image not shipped: $url"
            val h = body.textSize * 3
            return Block(id, Kind.IMAGE, label, (h + capH).toInt(), change) { c ->
                c.drawRect(0f, 0f, tw.toFloat(), h, Paint().apply { color = Color.LTGRAY; style = Paint.Style.STROKE; strokeWidth = 3f })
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
        val tw = textWidth
        val widths = weight.map { (tw * it / weight.sum()).toInt() }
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
            c.drawLine(0f, 0f, tw.toFloat(), 0f, grid)
            laid.forEachIndexed { ri, r ->
                var x = 0f
                r.forEachIndexed { ci, l ->
                    c.save(); c.translate(x + pad, y + pad); l.draw(c); c.restore()
                    x += widths[ci]
                }
                y += rowH[ri]
                c.drawLine(0f, y, tw.toFloat(), y, if (ri == 0) body else grid)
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
        if (notesOn(page)) c.drawLine(marginXOf(page), topY, marginXOf(page), bottomY, rule)
        for (h in blocks) {
            if (h.kind != Kind.DETAILS || !h.open) continue
            val members = blocks.filter { it.page == page && (it === h || h.group in it.folds) }
            if (members.isEmpty()) continue
            val top = if (h.page == page) h.top else topY - pad
            c.drawRoundRect(RectF(left - foldX(h.depth), top, left + textWidthOf(page) + foldX(h.depth), members.maxOf { it.bottom } + pad * 1.5f), pad, pad, foldBox)
        }
        for (b in blocks) {
            if (b.page != page) continue
            c.save()
            val x = if (b.kind == Kind.BULLET) left + body.textSize * 1.2f else left
            if (b.kind == Kind.BULLET) c.drawCircle(left + body.textSize * 0.4f, b.top + body.textSize * 0.6f, body.textSize * 0.16f, body)
            if (b.kind == Kind.CODE && b.depth == 0) c.drawLine(left - 10f, b.top, left - 10f, b.bottom, rule)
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

    fun blockForQuote(q: String): Block? = matchIn(blocks, q)

    private fun matchIn(list: List<Block>, q: String): Block? {
        val key = norm(q).take(60)
        if (key.isEmpty()) return null
        return list.firstOrNull { it.change != Change.DELETED && norm(it.text).startsWith(key) }
            ?: list.firstOrNull { it.change != Change.DELETED && norm(it.text).contains(key.take(30)) }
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

    fun contents(): List<Block> = blocks.filter { (it.kind == Kind.H1 || it.kind == Kind.H2) && it.depth == 0 && it.change != Change.DELETED }

    fun headingText(b: Block) = plain(b.text)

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
            fun special(l: String) = l.isBlank() || l.trimStart().startsWith("<details") || l.trimStart().startsWith("</details") || l.startsWith("#") || l.startsWith("```") || l.startsWith("|") || l.startsWith("- ") ||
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
                    l.trimStart().startsWith("<details") -> {
                        val open = Regex("""\bopen\b""").containsMatchIn(l.substringBefore(">"))
                        val buf = mutableListOf(l.substringAfter(">", ""))
                        var depth = 1; var fence = false; i++
                        while (i < lines.size) {
                            val t = lines[i].trim()
                            if (t.startsWith("```")) fence = !fence
                            if (!fence && t.startsWith("<details")) depth++
                            if (!fence && t.startsWith("</details")) { depth--; if (depth == 0) { i++; break } }
                            buf += lines[i++]
                        }
                        var inner = buf.joinToString("\n")
                        val m = SUMMARY.find(inner)
                        val summary = m?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim()?.ifEmpty { null } ?: "Details"
                        if (m != null) inner = inner.removeRange(m.range)
                        out += Kind.DETAILS to listOf(summary, inner.trim('\n'), if (open) "1" else "0").joinToString(FIELD)
                    }
                    l.trimStart().startsWith("</details") || l.trimStart().startsWith("<summary") -> i++
                    IMAGE_LINE.matches(l.trim()) -> { out += Kind.IMAGE to l.trim(); i++ }
                    l.startsWith("|") -> {
                        val buf = mutableListOf<String>()
                        while (i < lines.size && lines[i].startsWith("|")) buf += lines[i++]
                        out += Kind.TABLE to buf.filterNot { it.matches(Regex("""^\|[-:| ]+\|$""")) }.joinToString("\n")
                    }
                    l.startsWith("## ") -> { out += Kind.H2 to l.removePrefix("## "); i++ }
                    l.startsWith("### ") -> { out += Kind.H3 to l.removePrefix("### "); i++ }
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
