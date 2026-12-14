package xyz.gripdev.reader

import android.content.Context
import android.content.SharedPreferences

object ReaderPrefs {
    private lateinit var p: SharedPreferences
    val sizes = floatArrayOf(12f, 14f, 16f, 18f)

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

    val body get() = sizes[sizeIdx]
    val lineMult get() = if (relaxed) 1.45f else 1.15f

    /** Changes whenever text would reflow, so ink drawn on the old layout is dropped. */
    fun layoutKey() = "s$sizeIdx" + (if (relaxed) "r" else "n") + (if (notes) "m" else "f")
}
