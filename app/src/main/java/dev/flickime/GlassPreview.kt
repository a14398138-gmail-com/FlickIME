package dev.flickime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/** A few glass keys on the backdrop, redrawn live while the sliders move. */
class GlassPreview(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val image = BackgroundImage.load(context)
    var params = GlassParams()
        set(v) { field = v; invalidate() }
    var transparent = true
        set(v) { field = v; invalidate() }
    var tone = 0
        set(v) { field = v; invalidate() }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 22 * dp }
    private val wallPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (2 * 64 * dp).toInt())

    private fun drawSampleWallpaper(c: Canvas, dark: Boolean) {
        val w = width.toFloat()
        val h = height.toFloat()
        wallPaint.shader = null
        wallPaint.color = if (dark) Color.rgb(20, 22, 34) else Color.rgb(225, 232, 245)
        c.drawRect(0f, 0f, w, h, wallPaint)
        val alphaScale = if (params.blur > 0) 1f else 0.85f
        val a = (if (dark) 205 else 185) * alphaScale
        fun blob(cx: Float, cy: Float, r: Float, rgb: Int) {
            val col = Color.argb(a.toInt().coerceIn(0, 255), Color.red(rgb), Color.green(rgb), Color.blue(rgb))
            wallPaint.shader = RadialGradient(cx, cy, r.coerceAtLeast(1f), col, Color.argb(0, Color.red(rgb), Color.green(rgb), Color.blue(rgb)), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h, wallPaint)
        }
        blob(w * 0.14f, h * 0.18f, w * 0.50f, Color.rgb(220, 110, 48))
        blob(w * 0.42f, h * 0.58f, w * 0.52f, Color.rgb(185, 58, 175))
        blob(w * 0.78f, h * 0.22f, w * 0.48f, Color.rgb(66, 98, 225))
        blob(w * 0.85f, h * 0.85f, w * 0.52f, Color.rgb(24, 170, 178))
    }

    override fun onDraw(c: Canvas) {
        val theme = Theme(true, night, dp, params, transparent, tone)
        if (transparent) {
            drawSampleWallpaper(c, theme.darkGlass)
            LiquidGlassPanelDrawable(theme.darkGlass, dp, params, blurActive = params.blur > 0, allCorners = false)
                .apply { setBounds(0, 0, width, height) }
                .draw(c)
        } else {
            GlassBackdrop(theme.darkGlass, false, image, params).apply { setBounds(0, 0, width, height) }.draw(c)
        }
        val labels = listOf("あ", "か", "さ", "⌫", "た", "な", "は", "⏎")
        val cols = 4; val cw = width / cols.toFloat(); val rh = height / 2f; val m = 4.5f * dp
        labels.forEachIndexed { i, s ->
            val r = RectF((i % cols) * cw + m, (i / cols) * rh + m, (i % cols + 1) * cw - m, (i / cols + 1) * rh - m)
            val kind = when (s) { "⏎" -> Theme.Kind.PRIMARY; "⌫" -> Theme.Kind.ACCENT; else -> Theme.Kind.NORMAL }
            theme.drawKey(c, r, kind)
            label.color = if (kind == Theme.Kind.PRIMARY) Color.WHITE else theme.text
            if (theme.darkGlass || kind == Theme.Kind.PRIMARY) {
                label.setShadowLayer(2f * dp, 0f, 1f * dp, Color.argb(95, 0, 0, 0))
            } else {
                label.clearShadowLayer()
            }
            val icon = LineIcons.forKeyLabel(s)
            if (icon != null) LineIcons.draw(c, icon, r.centerX(), r.centerY(), label.textSize * 1.05f, label)
            else c.drawText(s, r.centerX(), r.centerY() + label.textSize / 3, label)
        }
    }
}
