package dev.flickime

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import dev.flickime.engine.Candidate

/**
 * Gboard-style removal: long-press a candidate, drag it onto the bin. The chip follows the finger over the
 * keyboard; dropping it on the bin calls [onDrop].
 */
class CandidateBin(private val onDrop: (Candidate) -> Unit) {
    private var body: FrameLayout? = null
    private lateinit var trashView: TextView
    private lateinit var dragChip: TextView
    private lateinit var theme: Theme
    private var dp = 1f
    /** The candidate being dragged (null: none). */
    var dragging: Candidate? = null
        private set
    private var overTrash = false

    /** The bin and the chip are drawn over [body] (rebuilt with the keyboard: the theme may have changed). */
    fun attach(ctx: Context, body: FrameLayout, theme: Theme, fg: Int) {
        this.body = body; this.theme = theme; dp = ctx.resources.displayMetrics.density
        trashView = TextView(ctx).apply {
            text = "ここで離すと削除"; gravity = Gravity.CENTER
            val ic = IconDrawable(LineIcons.I.TRASH, fg, 26 * dp).apply { setBounds(0, 0, (26 * dp).toInt(), (26 * dp).toInt()) }
            setCompoundDrawablesRelative(null, ic, null, null); compoundDrawablePadding = (4 * dp).toInt()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setTextColor(fg)
            visibility = View.GONE; elevation = 8 * dp
        }
        body.addView(trashView, FrameLayout.LayoutParams((150 * dp).toInt(), (80 * dp).toInt(), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = (14 * dp).toInt() })
        dragChip = TextView(ctx).apply {
            gravity = Gravity.CENTER; isSingleLine = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(fg)
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 10 * dp; setColor(theme.selectedBg) }
            visibility = View.GONE; elevation = 12 * dp
        }
        body.addView(dragChip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    val attached get() = body != null

    private fun trashBg(hot: Boolean) = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = 16 * dp
        setColor(if (hot) Color.argb(230, 220, 60, 60) else Color.argb(200, Color.red(theme.selectedBg), Color.green(theme.selectedBg), Color.blue(theme.selectedBg)))
        setStroke((2 * dp).toInt(), if (hot) Color.WHITE else Color.argb(120, Color.red(theme.text), Color.green(theme.text), Color.blue(theme.text)))
    }

    /** Starts dragging [c] from its view [v] (the caller has checked that it can be removed). */
    fun start(c: Candidate, v: View) {
        v.parent?.requestDisallowInterceptTouchEvent(true)
        dragging = c; overTrash = false
        dragChip.text = c.surface; dragChip.visibility = View.VISIBLE
        trashView.background = trashBg(false); trashView.visibility = View.VISIBLE
        // the chip starts where the candidate is
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        moveChip(loc[0] + v.width / 2f, loc[1] + v.height / 2f)
    }

    private fun moveChip(rawX: Float, rawY: Float) {
        val body = body ?: return
        val bl = IntArray(2); body.getLocationOnScreen(bl)
        dragChip.translationX = rawX - bl[0] - dragChip.width / 2f
        dragChip.translationY = rawY - bl[1] - dragChip.height / 2f - 24 * dp // above the finger
        val tl = IntArray(2); trashView.getLocationOnScreen(tl)
        val m = 16 * dp
        val hot = rawX >= tl[0] - m && rawX <= tl[0] + trashView.width + m && rawY >= tl[1] - m && rawY <= tl[1] + trashView.height + m
        if (hot != overTrash) {
            overTrash = hot
            trashView.background = trashBg(hot)
            trashView.animate().scaleX(if (hot) 1.12f else 1f).scaleY(if (hot) 1.12f else 1f).setDuration(90).start()
            if (hot) trashView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    /** Touch events of the candidate being dragged; false when nothing is dragged. */
    fun onTouch(e: MotionEvent): Boolean {
        val c = dragging ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> moveChip(e.rawX, e.rawY)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val drop = e.actionMasked == MotionEvent.ACTION_UP && overTrash
                end()
                if (drop) onDrop(c)
            }
        }
        return true
    }

    fun end() {
        dragging = null; overTrash = false
        if (::dragChip.isInitialized) dragChip.visibility = View.GONE
        if (::trashView.isInitialized) { trashView.visibility = View.GONE; trashView.scaleX = 1f; trashView.scaleY = 1f }
    }
}
