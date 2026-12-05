package dev.flickime

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import kotlin.math.cos
import kotlin.math.sin

/**
 * The keyboard's UI icons as simple line drawings (no emoji): drawn on a 24×24 grid with round caps, one stroke
 * width for all, in the text color of where they sit. Keys keep their old labels (⌫, ⏎, 😊 …) as names; the
 * keyboard draws the icon for them ([forKeyLabel]).
 */
object LineIcons {
    enum class I {
        SETTINGS, BACKSPACE, LEFT, RIGHT, EMOJI, SPACE, GLOBE, ENTER, SHIFT, CAPS, REPORT, CHECK,
        CLIPBOARD, NOTE, KEYBOARD, FLOAT, DOCK, EXPAND, COLLAPSE, GRIP_L, GRIP_R, PIN, PINNED, CLOSE, TRASH,
        CLOCK, PERSON, LEAF, FOOD, TRAVEL, BALL, BULB, HEART, FLAG,
    }

    /** Stroke width in grid units (24 = the icon's size). */
    private const val STROKE = 1.75f

    fun forKeyLabel(label: String): I? = when (label) {
        "⚙" -> I.SETTINGS; "⌫" -> I.BACKSPACE; "◀" -> I.LEFT; "▶" -> I.RIGHT; "😊" -> I.EMOJI; "␣" -> I.SPACE
        "🌐" -> I.GLOBE; "⏎" -> I.ENTER; "⇧" -> I.SHIFT; "⇪" -> I.CAPS; "👎" -> I.REPORT; "✓" -> I.CHECK
        else -> null
    }

    /** The emoji panel's section names (emoji_panel.tsv: "😀 顔" …) to their icon. */
    fun forEmojiSection(name: String): I? = when (name) {
        "最近" -> I.CLOCK; "顔" -> I.EMOJI; "人" -> I.PERSON; "自然" -> I.LEAF; "食べ物" -> I.FOOD; "旅行" -> I.TRAVEL
        "活動" -> I.BALL; "物" -> I.BULB; "記号" -> I.HEART; "旗" -> I.FLAG
        else -> null
    }

    private class Shape(val stroke: Path, val fill: Path?)
    private val cache = HashMap<I, Shape>()

    /** Draws [icon] [size] px wide centred on ([cx], [cy]) in [paint]'s color (its style and width are set here). */
    fun draw(c: Canvas, icon: I, cx: Float, cy: Float, size: Float, paint: Paint) {
        val shape = cache.getOrPut(icon) { build(icon) }
        val s = size / 24f
        val style = paint.style; val width = paint.strokeWidth; val cap = paint.strokeCap; val join = paint.strokeJoin
        c.save()
        c.translate(cx - size / 2, cy - size / 2)
        c.scale(s, s)
        if (shape.fill != null) { paint.style = Paint.Style.FILL; c.drawPath(shape.fill, paint) }
        paint.style = Paint.Style.STROKE; paint.strokeWidth = STROKE
        paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
        c.drawPath(shape.stroke, paint)
        c.restore()
        paint.style = style; paint.strokeWidth = width; paint.strokeCap = cap; paint.strokeJoin = join
    }

    private fun Path.line(vararg xy: Float) { moveTo(xy[0], xy[1]); var i = 2; while (i < xy.size) { lineTo(xy[i], xy[i + 1]); i += 2 } }
    private fun Path.dot(x: Float, y: Float) { moveTo(x, y); lineTo(x + 0.01f, y) }
    private fun Path.circle(x: Float, y: Float, r: Float) = addCircle(x, y, r, Path.Direction.CW)
    private fun Path.rrect(l: Float, t: Float, r: Float, b: Float, rad: Float) = addRoundRect(RectF(l, t, r, b), rad, rad, Path.Direction.CW)

    private fun build(i: I): Shape {
        val p = Path()
        var fill: Path? = null
        when (i) {
            I.SETTINGS -> {
                // a gear: eight teeth around a ring, a hole in the middle
                for (k in 0 until 8) {
                    val a = Math.toRadians(k * 45.0)
                    fun pt(r: Float, d: Double) = floatArrayOf(12 + r * cos(a + Math.toRadians(d)).toFloat(), 12 + r * sin(a + Math.toRadians(d)).toFloat())
                    val p1 = pt(7.2f, -15.0); val p2 = pt(9.6f, -9.0); val p3 = pt(9.6f, 9.0); val p4 = pt(7.2f, 15.0)
                    if (k == 0) p.moveTo(p1[0], p1[1]) else p.lineTo(p1[0], p1[1])
                    p.lineTo(p2[0], p2[1]); p.lineTo(p3[0], p3[1]); p.lineTo(p4[0], p4[1])
                }
                p.close(); p.circle(12f, 12f, 3f)
            }
            I.BACKSPACE -> { p.line(21f, 6f, 9f, 6f, 3f, 12f, 9f, 18f, 21f, 18f); p.close(); p.line(12.5f, 9.5f, 17.5f, 14.5f); p.line(17.5f, 9.5f, 12.5f, 14.5f) }
            I.LEFT -> p.line(15f, 5f, 8f, 12f, 15f, 19f)
            I.RIGHT -> p.line(9f, 5f, 16f, 12f, 9f, 19f)
            I.EMOJI -> {
                p.circle(12f, 12f, 9f)
                p.moveTo(8f, 14.2f); p.quadTo(12f, 18.6f, 16f, 14.2f)
                fill = Path().apply { circle(9f, 10f, 1.15f); circle(15f, 10f, 1.15f) }
            }
            I.SPACE -> p.line(4f, 10f, 4f, 15f, 20f, 15f, 20f, 10f)
            I.GLOBE -> { p.circle(12f, 12f, 9f); p.addOval(RectF(8f, 3f, 16f, 21f), Path.Direction.CW); p.line(3f, 12f, 21f, 12f) }
            I.ENTER -> { p.line(19f, 5f, 19f, 13f, 6f, 13f); p.line(10f, 9f, 6f, 13f, 10f, 17f) }
            I.SHIFT -> { p.line(12f, 4f, 4f, 12.5f, 8.5f, 12.5f, 8.5f, 19.5f, 15.5f, 19.5f, 15.5f, 12.5f, 20f, 12.5f); p.close() }
            I.CAPS -> {
                val arrow = Path().apply { line(12f, 3f, 4f, 11.5f, 8.5f, 11.5f, 8.5f, 17f, 15.5f, 17f, 15.5f, 11.5f, 20f, 11.5f); close() }
                p.addPath(arrow); fill = arrow
                p.line(8.5f, 21f, 15.5f, 21f)
            }
            I.REPORT -> {
                // thumbs down: the cuff and the hand
                p.rrect(3f, 3.2f, 7f, 14f, 1f)
                p.moveTo(7f, 3.2f); p.lineTo(17f, 3.2f); p.quadTo(19.1f, 3.2f, 19.4f, 5.2f); p.lineTo(20.6f, 12.3f)
                p.quadTo(20.8f, 14.5f, 18.6f, 14.5f); p.lineTo(13.3f, 14.5f); p.lineTo(14.1f, 18.4f)
                p.quadTo(14.4f, 19.8f, 13.4f, 20.6f); p.quadTo(12.2f, 21.4f, 11f, 20.5f); p.lineTo(7f, 13.6f)
            }
            I.CHECK -> p.line(5f, 12.5f, 10f, 17.5f, 19f, 6.5f)
            I.CLIPBOARD -> {
                p.rrect(5.5f, 4.5f, 18.5f, 21f, 2f); p.rrect(9f, 2.5f, 15f, 6.5f, 1.2f)
                p.line(9f, 11f, 15f, 11f); p.line(9f, 15f, 13.5f, 15f)
            }
            I.NOTE -> {
                p.line(6f, 3f, 14f, 3f, 19f, 8f, 19f, 21f, 6f, 21f); p.close()
                p.line(14f, 3f, 14f, 8f, 19f, 8f); p.line(9f, 12.5f, 16f, 12.5f); p.line(9f, 16.5f, 16f, 16.5f)
            }
            I.KEYBOARD -> {
                p.rrect(2.5f, 6f, 21.5f, 18f, 2f)
                for (x in floatArrayOf(6.5f, 10f, 13.75f, 17.5f)) p.dot(x, 10f)
                p.line(8f, 14f, 16f, 14f)
            }
            I.FLOAT -> {
                p.rrect(3f, 8f, 16f, 21f, 1.5f)
                p.moveTo(8f, 8f); p.lineTo(8f, 4.5f); p.quadTo(8f, 3f, 9.5f, 3f); p.lineTo(19.5f, 3f); p.quadTo(21f, 3f, 21f, 4.5f)
                p.lineTo(21f, 14.5f); p.quadTo(21f, 16f, 19.5f, 16f); p.lineTo(16f, 16f)
            }
            I.DOCK -> { p.rrect(3f, 4f, 21f, 20f, 2f); p.line(3f, 13.5f, 21f, 13.5f); p.line(8f, 16.8f, 16f, 16.8f) }
            I.EXPAND -> p.line(6f, 9f, 12f, 15f, 18f, 9f)
            I.COLLAPSE -> p.line(6f, 15f, 12f, 9f, 18f, 15f)
            I.GRIP_L -> p.line(6f, 17f, 6f, 6f, 17f, 6f)
            I.GRIP_R -> p.line(7f, 6f, 18f, 6f, 18f, 17f)
            I.PIN, I.PINNED -> {
                val head = Path().apply { line(9f, 3f, 15f, 3f, 14f, 9.5f, 17.5f, 13.5f, 6.5f, 13.5f, 10f, 9.5f); close() }
                p.addPath(head); p.line(12f, 13.5f, 12f, 21f)
                if (i == I.PINNED) fill = head
            }
            I.CLOSE -> { p.line(6f, 6f, 18f, 18f); p.line(18f, 6f, 6f, 18f) }
            I.TRASH -> {
                p.line(4f, 7f, 20f, 7f); p.line(9.5f, 7f, 9.5f, 4f, 14.5f, 4f, 14.5f, 7f)
                p.line(6f, 7f, 7f, 20.5f, 17f, 20.5f, 18f, 7f); p.line(10f, 11f, 10f, 17f); p.line(14f, 11f, 14f, 17f)
            }
            I.CLOCK -> { p.circle(12f, 12f, 9f); p.line(12f, 7f, 12f, 12f, 15.5f, 14f) }
            I.PERSON -> { p.circle(12f, 8f, 3.8f); p.moveTo(4.5f, 20.5f); p.quadTo(5f, 14.5f, 12f, 14.5f); p.quadTo(19f, 14.5f, 19.5f, 20.5f) }
            I.LEAF -> { p.moveTo(5f, 19f); p.quadTo(5f, 5f, 19f, 5f); p.quadTo(19f, 19f, 5f, 19f); p.close(); p.line(5f, 19f, 13.5f, 10.5f) }
            I.FOOD -> {
                // a rice ball
                p.moveTo(12f, 3.5f); p.quadTo(13f, 3.5f, 20f, 16.5f); p.quadTo(21.3f, 20f, 18f, 20f); p.lineTo(6f, 20f)
                p.quadTo(2.7f, 20f, 4f, 16.5f); p.quadTo(11f, 3.5f, 12f, 3.5f); p.close()
                p.line(9f, 20f, 9f, 14.5f, 15f, 14.5f, 15f, 20f)
            }
            I.TRAVEL -> {
                // a train
                p.rrect(6f, 3f, 18f, 18f, 3f); p.line(6f, 10f, 18f, 10f); p.dot(9.3f, 14f); p.dot(14.7f, 14f)
                p.line(9.5f, 18f, 7.5f, 21f); p.line(14.5f, 18f, 16.5f, 21f)
            }
            I.BALL -> {
                p.circle(12f, 12f, 9f)
                val pts = (0 until 5).map { k -> val a = Math.toRadians(-90.0 + k * 72.0); floatArrayOf(12 + 3.4f * cos(a).toFloat(), 12 + 3.4f * sin(a).toFloat()) }
                p.moveTo(pts[0][0], pts[0][1]); for (k in 1 until 5) p.lineTo(pts[k][0], pts[k][1]); p.close()
                for (k in 0 until 5) { val a = Math.toRadians(-90.0 + k * 72.0); p.line(pts[k][0], pts[k][1], 12 + 9f * cos(a).toFloat(), 12 + 9f * sin(a).toFloat()) }
            }
            I.BULB -> {
                p.arcTo(RectF(6f, 3.5f, 18f, 15.5f), 135f, 270f, true); p.lineTo(15f, 17f); p.lineTo(9f, 17f); p.close()
                p.line(9.5f, 19.5f, 14.5f, 19.5f); p.line(10.5f, 21.8f, 13.5f, 21.8f)
            }
            I.HEART -> {
                p.moveTo(12f, 20f); p.cubicTo(4f, 14.5f, 3f, 10f, 4.5f, 7.5f); p.cubicTo(6.5f, 4f, 11f, 4.5f, 12f, 8f)
                p.cubicTo(13f, 4.5f, 17.5f, 4f, 19.5f, 7.5f); p.cubicTo(21f, 10f, 20f, 14.5f, 12f, 20f); p.close()
            }
            I.FLAG -> { p.line(5f, 21f, 5f, 3.5f); p.line(5f, 4f, 18f, 4f, 15.5f, 8.5f, 18f, 13f, 5f, 13f) }
        }
        return Shape(p, fill)
    }
}

/** A [LineIcons] icon as a drawable, centred in its bounds at [sizePx] (smaller if the bounds are). */
class IconDrawable(val icon: LineIcons.I, color: Int, private val sizePx: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val size = minOf(sizePx, b.width().toFloat(), b.height().toFloat())
        if (size <= 0f) return
        LineIcons.draw(canvas, icon, b.exactCenterX(), b.exactCenterY(), size, paint)
    }

    override fun getIntrinsicWidth() = sizePx.toInt()
    override fun getIntrinsicHeight() = sizePx.toInt()
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
