package xyz.gripdev.reader

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Kaleido 3 colours: saturated, and spaced in lightness so series still separate where colour washes out. */
object Palette {
    val INK = Color.BLACK
    val MUTED = Color.rgb(0x5F, 0x66, 0x70)
    val GRID = Color.rgb(0xC4, 0xC8, 0xCE)
    val SERIES = intArrayOf(
        Color.rgb(0x1F, 0x5F, 0xBF),
        Color.rgb(0xE0, 0x5A, 0x00),
        Color.rgb(0x2B, 0x8A, 0x3E),
        Color.rgb(0x86, 0x2E, 0x9C),
    )
    val GOOD = Color.rgb(0x2B, 0x8A, 0x3E)
    val BAD = Color.rgb(0xC6, 0x28, 0x28)
}

/** ```chart block: JSON with type stats | bar | line. Drawn natively so it stays sharp on the 300 dpi layer. */
class Chart(json: String, private val width: Int, body: Float) {
    private val spec: JSONObject? = runCatching { JSONObject(json) }.getOrNull()
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.INK; textSize = body; typeface = ReaderPrefs.sans }
    private val small = TextPaint(text).apply { textSize = body * 0.8f }
    private val bold = TextPaint(text).apply { typeface = ReaderPrefs.sansBold }
    private val big = TextPaint(bold).apply { textSize = body * 2.0f }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.GRID; strokeWidth = 2f }
    private val gap = body * 0.6f
    private val title = spec?.optString("title").orEmpty()
    private val titleH = if (title.isNotEmpty()) bold.textSize * 1.6f else 0f

    val height: Int
    val label: String get() = "[chart] " + title.ifEmpty { spec?.optString("type").orEmpty() }
    private val painter: (Canvas) -> Unit

    init {
        val (h, p) = when (spec?.optString("type")) {
            "stats" -> stats(spec)
            "bar" -> bars(spec)
            "line" -> line(spec)
            else -> error(if (spec == null) "chart: invalid JSON" else "chart: type must be stats, bar or line")
        }
        height = (h + titleH).toInt()
        painter = p
    }

    fun draw(c: Canvas) {
        if (title.isNotEmpty()) c.drawText(title, 0f, bold.textSize, bold)
        c.save(); c.translate(0f, titleH); painter(c); c.restore()
    }

    private fun error(msg: String): Pair<Float, (Canvas) -> Unit> =
        text.textSize * 2 to { c -> c.drawText(msg, 0f, text.textSize * 1.3f, small) }

    private fun series(o: JSONObject): List<Pair<String, List<Double>>> {
        val arr = o.optJSONArray("series") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val s = arr.getJSONObject(i)
            s.optString("name") to s.getJSONArray("values").let { v -> (0 until v.length()).map { v.getDouble(it) } }
        }
    }

    private fun strings(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }

    private fun fmt(v: Double): String = when {
        abs(v) >= 1e6 -> trim(v / 1e6) + "M"
        abs(v) >= 1e4 -> trim(v / 1e3) + "k"
        else -> trim(v)
    }

    private fun trim(v: Double) = if (v == floor(v)) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')

    private fun legend(c: Canvas, names: List<String>, y: Float) {
        var x = 0f
        names.forEachIndexed { i, n ->
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.SERIES[i % Palette.SERIES.size] }
            val s = small.textSize
            c.drawRect(x, y - s * 0.8f, x + s * 0.8f, y, p)
            c.drawText(n, x + s * 1.2f, y, small)
            x += s * 2.2f + small.measureText(n)
        }
    }

    private fun stats(o: JSONObject): Pair<Float, (Canvas) -> Unit> {
        val items = o.optJSONArray("items") ?: JSONArray()
        val n = items.length().coerceAtLeast(1)
        val perRow = minOf(n, if (width < 1300) 3 else 4)
        val rows = ceil(n / perRow.toDouble()).toInt()
        val tileW = (width - gap * (perRow - 1)) / perRow
        val pad = gap
        val inner = tileW - 2 * pad
        val tiles = (0 until items.length()).map { Tile(items.getJSONObject(it), inner) }
        val hasSpark = tiles.any { it.spark.size > 1 }
        val tileH = pad * 2 + (tiles.maxOfOrNull { it.headH } ?: 0f) + small.textSize * 1.5f + (if (hasSpark) big.textSize * 0.9f else 0f)
        return rows * tileH + (rows - 1) * gap to { c ->
            tiles.forEachIndexed { i, t ->
                val x = (i % perRow) * (tileW + gap)
                val y = (i / perRow) * (tileH + gap)
                c.drawRoundRect(RectF(x, y, x + tileW, y + tileH), pad, pad, gridPaint.apply { style = Paint.Style.STROKE; strokeWidth = 3f })
                c.save(); c.translate(x + pad, y + pad); t.label.draw(c); c.restore()
                var ty = y + pad + t.label.height + big.textSize * 1.0f
                c.drawText(t.value, x + pad, ty, t.valuePaint)
                if (t.unit.isNotEmpty()) {
                    if (t.unitInline) c.drawText(t.unit, x + pad + t.valuePaint.measureText(t.value) + small.textSize * 0.3f, ty, small)
                    else { ty += small.textSize * 1.3f; c.drawText(t.unit, x + pad, ty, small) }
                }
                if (t.delta.isNotEmpty()) {
                    val arrow = if (t.delta.trimStart().startsWith("-")) "▼ " else "▲ "
                    val dp = TextPaint(bold).apply { textSize = small.textSize; color = when (t.good) { true -> Palette.GOOD; false -> Palette.BAD; null -> Palette.MUTED } }
                    c.drawText(TextUtils.ellipsize(arrow + t.delta, dp, inner, TextUtils.TruncateAt.END).toString(), x + pad, ty + small.textSize * 1.5f, dp)
                }
                if (t.spark.size > 1) {
                    val top = ty + small.textSize * 1.9f
                    spark(c, t.spark, RectF(x + pad, top, x + tileW - pad, top + big.textSize * 0.7f))
                }
            }
        }
    }

    private inner class Tile(o: JSONObject, inner: Float) {
        val label: StaticLayout = o.optString("label").let {
            StaticLayout.Builder.obtain(it, 0, it.length, small, inner.toInt().coerceAtLeast(1))
                .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
        }
        val value = o.optString("value")
        val valuePaint = TextPaint(big).apply { val w = measureText(value); if (w > inner) textSize *= inner / w }
        val unit = o.optString("unit")
        val unitInline = valuePaint.measureText(value) + small.textSize * 0.3f + small.measureText(unit) <= inner
        val delta = o.optString("delta")
        val good: Boolean? = if (o.has("good")) o.optBoolean("good") else null
        val spark = o.optJSONArray("spark")?.let { s -> (0 until s.length()).map { s.getDouble(it) } }.orEmpty()
        val headH = label.height + big.textSize * 1.15f + (if (unit.isNotEmpty() && !unitInline) small.textSize * 1.3f else 0f)
    }

    private fun spark(c: Canvas, v: List<Double>, r: RectF) {
        val lo = v.min(); val hi = v.max(); val span = (hi - lo).takeIf { it > 0 } ?: 1.0
        val p = Path()
        v.forEachIndexed { i, d ->
            val x = r.left + r.width() * i / (v.size - 1)
            val y = r.bottom - (r.height() * ((d - lo) / span)).toFloat()
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        c.drawPath(p, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.SERIES[0]; style = Paint.Style.STROKE; strokeWidth = 4f; strokeJoin = Paint.Join.ROUND })
    }

    private fun bars(o: JSONObject): Pair<Float, (Canvas) -> Unit> {
        val labels = strings(o.optJSONArray("labels"))
        val ser = series(o)
        val unit = o.optString("unit")
        val max = ser.flatMap { it.second }.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val labelW = minOf(width * 0.32f, (labels.maxOfOrNull { text.measureText(it) } ?: 0f) + gap)
        val barH = text.textSize * 0.95f
        val rowH = barH * ser.size + gap * 1.1f
        val legendH = if (ser.size > 1) small.textSize * 1.8f else 0f
        val valueW = small.measureText(fmt(max) + " " + unit) + gap
        val plotW = width - labelW - valueW
        return legendH + rowH * labels.size to { c ->
            if (ser.size > 1) legend(c, ser.map { it.first }, small.textSize)
            labels.forEachIndexed { li, l ->
                val top = legendH + li * rowH
                val lt = TextUtils.ellipsize(l, text, labelW - gap, TextUtils.TruncateAt.END).toString()
                c.drawText(lt, 0f, top + (barH * ser.size) / 2 + text.textSize * 0.35f, text)
                ser.forEachIndexed { si, (_, vals) ->
                    val v = vals.getOrElse(li) { 0.0 }
                    val y = top + si * barH
                    val w = (plotW * (v / max)).toFloat()
                    c.drawRect(labelW, y + barH * 0.12f, labelW + w, y + barH * 0.88f, Paint().apply { color = Palette.SERIES[si % Palette.SERIES.size] })
                    c.drawText(fmt(v) + if (unit.isNotEmpty()) " $unit" else "", labelW + w + gap * 0.4f, y + barH * 0.75f, small)
                }
            }
            c.drawLine(labelW, legendH, labelW, legendH + rowH * labels.size - gap, Paint().apply { color = Palette.INK; strokeWidth = 2f })
        }
    }

    private fun niceMax(v: Double): Double {
        if (v <= 0) return 1.0
        val mag = 10.0.pow(floor(log10(v)))
        return listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * mag }.first { it >= v }
    }

    private fun line(o: JSONObject): Pair<Float, (Canvas) -> Unit> {
        val xs = strings(o.optJSONArray("x"))
        val ser = series(o)
        val unit = o.optString("unit")
        val all = ser.flatMap { it.second }
        val lo = minOf(0.0, all.minOrNull() ?: 0.0)
        val hi = niceMax(all.maxOrNull() ?: 1.0)
        val axisW = small.measureText(fmt(hi)) + gap
        val plotH = minOf(width * 0.42f, text.textSize * 14)
        val legendH = small.textSize * 1.8f
        val xLabelH = small.textSize * 1.6f
        val n = ser.maxOfOrNull { it.second.size } ?: 0
        return legendH + plotH + xLabelH to { c ->
            legend(c, ser.map { it.first }, small.textSize)
            val top = legendH
            val left = axisW
            val right = width.toFloat() - gap
            val bottom = top + plotH
            for (k in 0..3) {
                val v = lo + (hi - lo) * k / 3
                val y = bottom - (plotH * k / 3)
                c.drawLine(left, y, right, y, gridPaint.apply { style = Paint.Style.STROKE; strokeWidth = 2f })
                c.drawText(fmt(v), 0f, y + small.textSize * 0.35f, small)
            }
            if (unit.isNotEmpty()) c.drawText(unit, left, top - small.textSize * 0.2f + small.textSize, small)
            fun px(i: Int) = if (n <= 1) left else left + (right - left) * i / (n - 1)
            fun py(v: Double) = bottom - (plotH * ((v - lo) / (hi - lo))).toFloat()
            ser.forEachIndexed { si, (_, vals) ->
                val color = Palette.SERIES[si % Palette.SERIES.size]
                val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = color; style = Paint.Style.STROKE; strokeWidth = 5f; strokeJoin = Paint.Join.ROUND
                    if (si % 2 == 1) pathEffect = DashPathEffect(floatArrayOf(18f, 10f), 0f)
                }
                val path = Path()
                vals.forEachIndexed { i, v -> if (i == 0) path.moveTo(px(i), py(v)) else path.lineTo(px(i), py(v)) }
                c.drawPath(path, stroke)
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
                val m = text.textSize * 0.28f
                vals.forEachIndexed { i, v -> marker(c, si, px(i), py(v), m, fill) }
            }
            if (xs.isNotEmpty()) {
                val picks = listOf(0, xs.size / 2, xs.size - 1).distinct()
                for (i in picks) {
                    val l = xs[i]
                    val x = (px(i) - small.measureText(l) / 2).coerceIn(left, right - small.measureText(l))
                    c.drawText(l, x, bottom + small.textSize * 1.3f, small)
                }
            }
        }
    }

    // shape per series so lines stay distinguishable where Kaleido mutes the colour
    private fun marker(c: Canvas, si: Int, x: Float, y: Float, m: Float, p: Paint) {
        when (si % 4) {
            0 -> c.drawCircle(x, y, m, p)
            1 -> c.drawRect(x - m, y - m, x + m, y + m, p)
            2 -> c.drawPath(Path().apply { moveTo(x, y - m * 1.2f); lineTo(x + m * 1.1f, y + m); lineTo(x - m * 1.1f, y + m); close() }, p)
            else -> c.drawPath(Path().apply { moveTo(x, y - m * 1.3f); lineTo(x + m * 1.3f, y); lineTo(x, y + m * 1.3f); lineTo(x - m * 1.3f, y); close() }, p)
        }
    }
}
