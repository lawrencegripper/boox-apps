package xyz.gripdev.reader

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import kotlin.math.pow
import kotlin.math.roundToInt

enum class Family(val label: String, val asset: String?) {
    ROBOTO("Roboto", null),
    LITERATA("Literata", "fonts/Literata.ttf"),
    ATKINSON("Atkinson", "fonts/AtkinsonHyperlegibleNext.ttf"),
}

object Fonts {
    private lateinit var assets: AssetManager
    private val cache = HashMap<String, Typeface>()

    fun init(ctx: Context) { assets = ctx.assets }

    fun get(f: Family, weight: Int): Typeface = cache.getOrPut("${f.name}$weight") {
        f.asset?.let { runCatching { Typeface.Builder(assets, it).setFontVariationSettings("'wght' $weight").build() }.getOrNull() }
            ?: Typeface.create(Typeface.DEFAULT, weight, false)
    }
}

class BoldSpan(private val face: Typeface) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) { tp.typeface = face }
    override fun updateMeasureState(tp: TextPaint) { tp.typeface = face }
}

/** E-ink shows mid-greys lighter than intended, so anti-aliased edges fade; a gamma curve on neutral greys restores stem weight. */
object Edges {
    private val lut = IntArray(256) { (255 * (it / 255.0).pow(1.6)).roundToInt() }

    fun darken(b: Bitmap) {
        val w = b.width
        val row = IntArray(w)
        for (y in 0 until b.height) {
            b.getPixels(row, 0, w, 0, y, w, 1)
            var changed = false
            for (i in 0 until w) {
                val p = row[i]
                val r = p shr 16 and 0xFF
                if (r == 0 || r == 0xFF || r != (p shr 8 and 0xFF) || r != (p and 0xFF)) continue
                val v = lut[r]
                row[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                changed = true
            }
            if (changed) b.setPixels(row, 0, w, 0, y, w, 1)
        }
    }
}
