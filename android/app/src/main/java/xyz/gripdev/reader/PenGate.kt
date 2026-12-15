package xyz.gripdev.reader

import android.os.Handler
import android.os.SystemClock

/**
 * Holds back redraws that nobody asked for (sync status, read-back text, ink settling) until the pen has been
 * quiet for a while, then runs them once. A full redraw pauses the raw ink layer, which breaks a stroke in progress.
 */
class PenGate(private val handler: Handler, private val quietMs: Long = 5000, private val run: (List<String>) -> Unit) {
    @Volatile var down = false
    @Volatile private var last = 0L
    private val reasons = LinkedHashSet<String>()

    fun touch() { last = SystemClock.uptimeMillis() }

    fun quiet() = !down && SystemClock.uptimeMillis() - last >= quietMs

    fun request(reason: String) {
        reasons += reason
        handler.removeCallbacks(tick)
        val wait = if (quiet()) 0L else maxOf(100L, quietMs - (SystemClock.uptimeMillis() - last))
        if (wait > 0) Trace.event("redraw.deferred", "reason" to reason, "wait_ms" to wait, "queued" to reasons.size, "pen_down" to down)
        handler.postDelayed(tick, wait)
    }

    fun cancel() { handler.removeCallbacks(tick); reasons.clear() }

    private val tick: Runnable = Runnable {
        if (!quiet()) { handler.postDelayed(tick, if (down) quietMs else maxOf(100L, quietMs - (SystemClock.uptimeMillis() - last))); return@Runnable }
        val r = reasons.toList()
        reasons.clear()
        if (r.isNotEmpty()) run(r)
    }
}
