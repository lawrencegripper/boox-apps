package xyz.gripdev.reader

import android.content.Context
import android.content.SharedPreferences

object ReaderPrefs {
    private lateinit var p: SharedPreferences
    val sizes = floatArrayOf(14f, 16f, 18f, 20f)

    fun init(ctx: Context) { p = ctx.getSharedPreferences("reader", Context.MODE_PRIVATE) }

    var sizeIdx: Int
        get() = p.getInt("size", 1).coerceIn(0, sizes.size - 1)
        set(v) = p.edit().putInt("size", v).apply()
    var relaxed: Boolean
        get() = p.getBoolean("relaxed", false)
        set(v) = p.edit().putBoolean("relaxed", v).apply()
    var notes: Boolean
        get() = p.getBoolean("notes", true)
        set(v) = p.edit().putBoolean("notes", v).apply()
    var notesAuto: Boolean
        get() = p.getBoolean("notesAuto", true)
        set(v) = p.edit().putBoolean("notesAuto", v).apply()


    var font: Family
        get() = Family.entries.getOrElse(p.getInt("font", 0)) { Family.ROBOTO }
        set(v) = p.edit().putInt("font", v.ordinal).apply()
    var weightIdx: Int
        get() = p.getInt("weight", 0).coerceIn(0, weights.size - 1)
        set(v) = p.edit().putInt("weight", v).apply()
    var darker: Boolean
        get() = p.getBoolean("darker", false)
        set(v) = p.edit().putBoolean("darker", v).apply()

    val weights = intArrayOf(400, 500, 600)
    val face get() = Fonts.get(font, weights[weightIdx])
    val boldFace get() = Fonts.get(font, weights[weightIdx] + 300)
    val sans get() = Fonts.get(Family.ROBOTO, weights[weightIdx])
    val sansBold get() = Fonts.get(Family.ROBOTO, weights[weightIdx] + 300)

    fun flippedFolds(doc: String): Set<String> = p.getStringSet("folds:$doc", null).orEmpty()
    fun flipFold(doc: String, key: String) {
        val s = flippedFolds(doc).toMutableSet()
        if (!s.remove(key)) s += key
        p.edit().putStringSet("folds:$doc", s).apply()
    }

    val body get() = sizes[sizeIdx]
    val lineMult get() = if (relaxed) 1.45f else 1.15f

    /** Changes whenever text would reflow, so ink drawn on the old layout is dropped. */
    fun layoutKey(notes: String) = "s${body.toInt()}" + (if (relaxed) "r" else "n") + notes + "${font.name}${weightIdx}h"
}
