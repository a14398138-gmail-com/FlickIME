package dev.flickime

import android.content.Context
import android.view.View
import android.view.ViewGroup

/**
 * The candidates in the bar. One row: a single line as wide as its candidates (the bar scrolls it).
 * Several rows: candidates fill the bar's width row by row, left to right, top to bottom; what does
 * not fit is left to the pulled-up panel (▾). A candidate wider than the bar gets a row of its own,
 * cut at the edge.
 */
class BarRows(context: Context) : ViewGroup(context) {
    var rows = 1
        set(v) { field = v.coerceIn(1, 3); requestLayout() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val rowH = h / rows
        val childH = MeasureSpec.makeMeasureSpec(rowH, MeasureSpec.EXACTLY)
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        if (rows == 1) {
            var w = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == View.GONE) continue
                c.measure(unbounded, childH); w += c.measuredWidth
            }
            setMeasuredDimension(w, h)
            return
        }
        // several rows: as wide as the bar (the scroll view's fillViewport gives the exact width)
        val avail = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) 0 else MeasureSpec.getSize(widthMeasureSpec)
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            c.measure(unbounded, childH)
            if (avail > 0 && c.measuredWidth > avail) c.measure(MeasureSpec.makeMeasureSpec(avail, MeasureSpec.EXACTLY), childH)
        }
        setMeasuredDimension(avail, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val rowH = (b - t) / rows
        var x = 0; var row = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            val cw = c.measuredWidth
            if (rows > 1 && x > 0 && x + cw > w) { row++; x = 0 }
            if (row >= rows) { c.layout(w, 0, w, 0); continue } // no room: only in the panel
            c.layout(x, row * rowH, x + cw, row * rowH + rowH)
            x += cw
        }
    }
}
