package xyz.gripdev.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class LibraryActivity : Activity() {
    private val d by lazy { resources.displayMetrics.density }
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private val listener: () -> Unit = { if (!swiping) rerender() }
    private var swiping = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = (20 * d).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE); setPadding(p, p, p, p / 2) }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, p / 2) }
        header.addView(text("gripdev reader", 30f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(text("Todo  ›", 20f, bold = true).apply {
            val pad = (12 * d).toInt()
            setPadding(pad * 2, pad, pad * 2, pad)
            background = GradientDrawable().apply { setStroke((1.5f * d).toInt().coerceAtLeast(1), Color.BLACK); cornerRadius = 8 * d }
            setOnClickListener { startActivity(Intent(this@LibraryActivity, TodoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        })
        root.addView(header)
        scroll = ScrollView(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(-1, (1 * d).toInt().coerceAtLeast(1)))
        status = text("", 15f).apply { setPadding(0, p / 2, 0, 0); setOnClickListener { showFailed(this@LibraryActivity) } }
        root.addView(status)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        Hub.listen(listener)
        render()
    }

    override fun onPause() {
        Hub.unlisten(listener)
        super.onPause()
    }

    private fun text(s: String, size: Float, bold: Boolean = false, color: Int = Color.BLACK) = TextView(this).apply {
        text = s; textSize = size + 2; setTextColor(color)
        typeface = if (bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
    }

    private fun when_(raw: String): String {
        val n = raw.toDoubleOrNull() ?: return raw
        val ms = if (n < 1e12) (n * 1000).toLong() else n.toLong()
        val day = SimpleDateFormat("yyyyMMdd", Locale.US)
        val fmt = if (day.format(Date(ms)) == day.format(Date())) "HH:mm" else "d MMM HH:mm"
        return SimpleDateFormat(fmt, Locale.UK).format(Date(ms))
    }

    private fun activity(doc: DocInfo): Long {
        val n = doc.updated.toDoubleOrNull() ?: 0.0
        val updatedMs = if (n < 1e12) (n * 1000).toLong() else n.toLong()
        return maxOf(doc.touched, updatedMs)
    }

    // rebuilding the rows from inside a row's own touch handler crashes ViewGroup.dispatchDraw, so defer a frame
    private fun rerender() = list.post { render() }

    private fun render() {
        status.text = Hub.statusLine()
        list.removeAllViews()
        if (!Hub.hasPeer) Hub.pairingCode?.let { code ->
            list.addView(text("Pair this tablet: on your computer run  reader pair  and check it shows", 18f))
            list.addView(text(code, 40f).apply { typeface = android.graphics.Typeface.MONOSPACE; setPadding(0, 8, 0, 24) })
        }
        if (Hub.docs.isEmpty()) {
            list.addView(text("No documents yet. From a Claude session, run: reader open <doc.md>", 18f))
            return
        }
        val order = compareByDescending<DocInfo> { it.openedByClaude }.thenByDescending { activity(it) }
        val inbox = Hub.docs.values.filter { !it.settled }.sortedWith(order)
        val settled = Hub.docs.values.filter { it.settled }.sortedWith(order)
        section("Inbox", inbox.size)
        if (inbox.isEmpty()) list.addView(text("Nothing waiting. Swipe a settled doc left to bring it back.", 16f, color = GREY).apply { setPadding(0, 0, 0, (16 * d).toInt()) })
        inbox.forEach { row(it) }
        if (settled.isNotEmpty()) {
            section("Settled", settled.size)
            settled.forEach { row(it) }
        }
        list.addView(text("Swipe left to settle, right to delete.", 14f, color = GREY).apply { setPadding(0, (8 * d).toInt(), 0, 0) })
    }

    private fun section(title: String, n: Int) {
        list.addView(text("$title  ($n)", 20f, bold = true).apply { setPadding(0, (12 * d).toInt(), 0, (8 * d).toInt()) })
    }

    private fun row(doc: DocInfo) {
        val p = (16 * d).toInt()
        val fg = if (doc.settled) GREY else Color.BLACK
        val holder = FrameLayout(this)
        // revealed under the card while dragging: Delete on the left (swipe right), Settle on the right (swipe left)
        val under = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val del = text("Delete", 20f, bold = true, color = Color.WHITE).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START; setPadding(p, 0, p, 0)
            background = GradientDrawable().apply { setColor(RED); cornerRadius = 8 * d }
        }
        val settle = text(if (doc.settled) "Move to Inbox" else "Settle", 20f, bold = true, color = Color.WHITE).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END; setPadding(p, 0, p, 0)
            background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = 8 * d }
        }
        under.addView(del, LinearLayout.LayoutParams(0, -1, 1f))
        under.addView(settle, LinearLayout.LayoutParams(0, -1, 1f))
        under.visibility = View.INVISIBLE
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(p, p, p, p); gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = 8 * d
                setStroke(((if (doc.openedByClaude) 4f else 1.5f) * d).toInt(), if (doc.settled) GREY else Color.BLACK)
            }
        }
        card.addView(text(doc.title.ifEmpty { doc.id }, 22f, bold = true, color = fg))
        val unread = Hub.unread(doc.id)
        val bits = mutableListOf<String>()
        if (doc.openedByClaude) bits += "opened by Claude"
        if (doc.version > 0) bits += "v${doc.version}"
        if (doc.updated.isNotEmpty()) bits += "updated ${when_(doc.updated)}"
        if (unread > 0) bits += "$unread ${if (unread == 1) "reply" else "replies"} to read"
        if (!Hub.hasMd(doc.id)) bits += "not downloaded yet"
        card.addView(text(bits.joinToString("  ·  "), 16f, color = fg).apply { setPadding(0, (6 * d).toInt(), 0, 0) })
        holder.addView(under, FrameLayout.LayoutParams(-1, -1))
        holder.addView(card, FrameLayout.LayoutParams(-1, -2))
        swipe(holder, card, under, del, settle, doc)
        list.addView(holder, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, (12 * d).toInt()) })
    }

    private fun swipe(holder: View, card: View, under: View, del: View, settle: View, doc: DocInfo) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val step = 60f
        var x0 = 0f; var y0 = 0f; var dx = 0f; var shown = 0f; var dragging = false; var finger = true
        holder.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = e.rawX; y0 = e.rawY; dx = 0f; shown = 0f; dragging = false
                    finger = e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    dx = e.rawX - x0
                    val dy = e.rawY - y0
                    if (!dragging && finger && abs(dx) > slop && abs(dx) > abs(dy) * 1.5f) {
                        dragging = true; swiping = true
                        scroll.requestDisallowInterceptTouchEvent(true)
                        under.visibility = View.VISIBLE
                    }
                    // e-ink: redraw in coarse steps rather than every frame
                    if (dragging && abs(dx - shown) >= step) {
                        shown = dx
                        card.translationX = dx
                        del.visibility = if (dx > 0) View.VISIBLE else View.INVISIBLE
                        settle.visibility = if (dx < 0) View.VISIBLE else View.INVISIBLE
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    swiping = false
                    if (!dragging) {
                        if (abs(dx) < slop && abs(e.rawY - y0) < slop) startActivity(Intent(this, MainActivity::class.java).putExtra("doc", doc.id))
                        return@setOnTouchListener true
                    }
                    val commit = abs(dx) > holder.width * 0.35f
                    card.translationX = 0f
                    when {
                        commit && dx < 0 -> Hub.settle(doc.id, !doc.settled)
                        commit && dx > 0 -> { confirmDelete(doc); return@setOnTouchListener true }
                    }
                    rerender()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { swiping = false; card.translationX = 0f; rerender(); true }
                else -> false
            }
        }
    }

    private fun confirmDelete(doc: DocInfo) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${doc.title.ifEmpty { doc.id }}?")
            .setMessage("Removes the doc and its comment threads on the hub too.")
            .setPositiveButton("Delete") { _, _ -> Hub.delete(doc.id) }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { rerender() }
            .show()
    }

    companion object {
        private val GREY = Color.rgb(0x6B, 0x6B, 0x6B)
    }
}

/** Comments the hub refused stay on the tablet; the reviewer decides to retry or let them go. */
fun showFailed(a: android.app.Activity) {
    val n = Hub.failedCount
    if (n == 0) return
    android.app.AlertDialog.Builder(a)
        .setTitle("$n not sent")
        .setMessage("The hub refused ${if (n == 1) "this item" else "these items"}: ${Hub.failedReason()}. Retry sends them again; discard deletes them from the tablet.")
        .setPositiveButton("Retry") { _, _ -> Hub.retryFailed() }
        .setNegativeButton("Discard") { _, _ -> Hub.discardFailed() }
        .setNeutralButton("Cancel", null)
        .show()
}
