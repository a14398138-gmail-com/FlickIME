package dev.flickime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable

/** Colours and key rendering for one keyboard look. */
/** User-tunable glass look; every value is a percentage of the default (100 = default). */
data class GlassParams(
    val body: Int = 100,      // key opacity
    val sheen: Int = 100,     // specular highlight
    val rim: Int = 100,       // rim light
    val radius: Int = 100,    // corner roundness
    val shadow: Int = 100,    // drop shadow
    val color: Int = 100,     // backdrop colour blobs
    val veil: Int = 100,      // veil over background / panel tint
    val blur: Int = 100,      // live background blur radius
) {
    companion object {
        /** key, label, max */
        val fields = listOf(
            Triple("body", "キーの不透明度", 250), Triple("sheen", "ハイライト", 250), Triple("rim", "ふちの光", 250),
            Triple("radius", "角の丸み", 250), Triple("shadow", "影", 300), Triple("color", "背景の色の強さ", 200),
            Triple("veil", "背景の膜の濃さ", 300), Triple("blur", "背景のぼかし", 200),
        )
    }
    fun get(key: String) = when (key) {
        "body" -> body; "sheen" -> sheen; "rim" -> rim; "radius" -> radius
        "shadow" -> shadow; "color" -> color; "blur" -> blur; else -> veil
    }
    fun with(key: String, v: Int) = when (key) {
        "body" -> copy(body = v); "sheen" -> copy(sheen = v); "rim" -> copy(rim = v); "radius" -> copy(radius = v)
        "shadow" -> copy(shadow = v); "color" -> copy(color = v); "blur" -> copy(blur = v); "veil" -> copy(veil = v); else -> this
    }
}

private fun pct(a: Int, p: Int) = (a * p / 100).coerceIn(0, 255)

class Theme(
    val glass: Boolean,
    val night: Boolean,
    private val dp: Float,
    val params: GlassParams = GlassParams(),
    val transparent: Boolean = true,
    val tone: Int = 0,
) {
    val darkGlass: Boolean = when (tone) { 1 -> true; 2 -> false; else -> night }

    val text = if (glass) (if (darkGlass) Color.WHITE else Color.rgb(20, 24, 34)) else if (night) Color.WHITE else Color.rgb(30, 30, 30)
    val englishText = if (glass && darkGlass) Color.rgb(150, 200, 255) else Color.rgb(50, 110, 220)
    val primary = Color.rgb(90, 140, 240)
    val selectedBg = if (glass) Color.argb(if (darkGlass) 64 else 120, 255, 255, 255)
        else if (night) Color.rgb(70, 90, 130) else Color.rgb(190, 210, 245)

    val popupFill = if (glass) (if (darkGlass) Color.argb(215, 58, 122, 238) else Color.argb(225, 66, 133, 244)) else Color.rgb(90, 140, 240)
    val popupText = Color.WHITE
    val popupGuide = if (glass) (if (darkGlass) Color.argb(215, 28, 32, 44) else Color.argb(230, 246, 248, 255))
        else if (night) Color.argb(230, 80, 80, 86) else Color.argb(235, 255, 255, 255)

    /** Solid background used by the standard theme (glass draws [GlassBackdrop] / [LiquidGlassPanelDrawable] instead). */
    val background = if (night) Color.rgb(28, 28, 30) else Color.rgb(226, 228, 232)
    private val keyColor = if (night) Color.rgb(66, 66, 70) else Color.WHITE
    private val accentColor = if (night) Color.rgb(48, 48, 52) else Color.rgb(196, 200, 207)
    private val pressedColor = if (night) Color.rgb(96, 120, 170) else Color.rgb(170, 196, 245)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.0f * dp }
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowRect = RectF()
    private val hlRect = RectF()
    private val rimRect = RectF()
    private val clipPath = Path()
    private val stdKeyRadius = 6f * dp
    private val shadowColor = Color.argb(pct(if (darkGlass) 48 else 24, params.shadow), 0, 0, 16)

    enum class Kind { NORMAL, ACCENT, PRIMARY, PRESSED }

    private class KeyShaders(
        val top: Float, val bot: Float, val kind: Kind,
        val body: LinearGradient, val topSheen: LinearGradient, val botBounce: LinearGradient, val rim: LinearGradient,
    )
    private val shaderCache = ArrayList<KeyShaders>(24)

    private fun keyShaders(top: Float, bot: Float, kind: Kind): KeyShaders {
        for (i in 0 until shaderCache.size) {
            val s = shaderCache[i]
            if (s.kind == kind && s.top == top && s.bot == bot) return s
        }
        val bodyGrad: LinearGradient
        val topSheenA: Int
        val topRimA: Int
        if (darkGlass) {
            val (cTop, cBot) = when (kind) {
                Kind.PRESSED -> Color.argb(pct(132, params.body), 255, 255, 255) to Color.argb(pct(92, params.body), 215, 228, 255)
                Kind.PRIMARY -> Color.argb(pct(168, params.body), 56, 122, 238) to Color.argb(pct(142, params.body), 38, 92, 204)
                Kind.ACCENT -> Color.argb(pct(132, params.body), 22, 26, 36) to Color.argb(pct(114, params.body), 14, 18, 26)
                Kind.NORMAL -> Color.argb(pct(112, params.body), 74, 78, 92) to Color.argb(pct(92, params.body), 52, 56, 70)
            }
            bodyGrad = LinearGradient(0f, top, 0f, bot, cTop, cBot, Shader.TileMode.CLAMP)
            topSheenA = when (kind) { Kind.PRESSED -> 56; Kind.PRIMARY -> 52; Kind.ACCENT -> 24; Kind.NORMAL -> 34 }
            topRimA = when (kind) { Kind.PRESSED -> 200; Kind.PRIMARY -> 155; Kind.ACCENT -> 100; Kind.NORMAL -> 125 }
        } else {
            val (cTop, cBot) = when (kind) {
                Kind.PRESSED -> Color.argb(pct(235, params.body), 255, 255, 255) to Color.argb(pct(205, params.body), 224, 236, 255)
                Kind.PRIMARY -> Color.argb(pct(190, params.body), 66, 133, 244) to Color.argb(pct(162, params.body), 48, 108, 220)
                Kind.ACCENT -> Color.argb(pct(128, params.body), 196, 205, 222) to Color.argb(pct(106, params.body), 176, 186, 206)
                Kind.NORMAL -> Color.argb(pct(178, params.body), 255, 255, 255) to Color.argb(pct(142, params.body), 242, 246, 255)
            }
            bodyGrad = LinearGradient(0f, top, 0f, bot, cTop, cBot, Shader.TileMode.CLAMP)
            topSheenA = 88
            topRimA = 230
        }
        val h = bot - top
        val topSheenGrad = LinearGradient(0f, top, 0f, top + h * 0.45f,
            Color.argb(pct(topSheenA, params.sheen), 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        val botBounceGrad = LinearGradient(0f, bot - h * 0.22f, 0f, bot,
            Color.argb(0, 255, 255, 255), Color.argb(pct(if (darkGlass) 15 else 28, params.sheen), 255, 255, 255), Shader.TileMode.CLAMP)
        val rimColors = if (darkGlass) intArrayOf(
            Color.argb(pct(topRimA, params.rim), 255, 255, 255),
            Color.argb(pct(22, params.rim), 255, 255, 255),
            Color.argb(pct(14, params.rim), 255, 255, 255),
            Color.argb(pct(56, params.rim), 255, 255, 255),
        ) else intArrayOf(
            Color.argb(pct(topRimA, params.rim), 255, 255, 255),
            Color.argb(pct(80, params.rim), 255, 255, 255),
            Color.argb(pct(55, params.rim), 170, 185, 215),
            Color.argb(pct(155, params.rim), 255, 255, 255),
        )
        val rimGrad = LinearGradient(0f, top + 0.5f * dp, 0f, bot - 0.5f * dp, rimColors, RIM_STOPS, Shader.TileMode.CLAMP)
        val entry = KeyShaders(top, bot, kind, bodyGrad, topSheenGrad, botBounceGrad, rimGrad)
        if (shaderCache.size >= 64) shaderCache.clear()
        shaderCache.add(entry)
        return entry
    }

    fun drawKey(c: Canvas, r: RectF, kind: Kind) {
        if (!glass) {
            fill.shader = null
            fill.color = when (kind) { Kind.PRESSED -> pressedColor; Kind.PRIMARY -> primary; Kind.ACCENT -> accentColor; Kind.NORMAL -> keyColor }
            c.drawRoundRect(r, stdKeyRadius, stdKeyRadius, fill)
            return
        }
        val maxR = minOf(r.width(), r.height()) * 0.5f
        val radius = (maxR * params.radius / 100f).coerceIn(0f, maxR)

        // soft drop shadow under the glass
        shadow.shader = null
        shadow.color = shadowColor
        shadowRect.set(r.left, r.top + 1.5f * dp, r.right, r.bottom + 1.5f * dp)
        c.drawRoundRect(shadowRect, radius, radius, shadow)

        // translucent frosted body
        val shaders = keyShaders(r.top, r.bottom, kind)
        fill.shader = shaders.body
        c.drawRoundRect(r, radius, radius, fill)

        // smooth inner convex sheen + bottom internal bounce clipped to the capsule shape
        clipPath.rewind()
        clipPath.addRoundRect(r, radius, radius, Path.Direction.CW)
        val saved = c.save()
        c.clipPath(clipPath)
        hlRect.set(r.left, r.top, r.right, r.top + r.height() * 0.45f)
        sheen.shader = shaders.topSheen
        c.drawRect(hlRect, sheen)
        hlRect.set(r.left, r.bottom - r.height() * 0.22f, r.right, r.bottom)
        sheen.shader = shaders.botBounce
        c.drawRect(hlRect, sheen)
        c.restoreToCount(saved)

        // liquid-glass specular refraction rim
        val inset = 0.5f * dp
        rimRect.set(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset)
        val rimR = maxOf(0f, radius - inset)
        rim.shader = shaders.rim
        c.drawRoundRect(rimRect, rimR, rimR, rim)
    }

    /** Frosted rounded pill drawable for chips, selected candidates, and panel rows. */
    fun pillDrawable(radiusDp: Float = 14f, alphaScale: Float = 1f, insetVDp: Float = 0f): Drawable {
        val fillA = ((if (darkGlass) 78 else 145) * alphaScale).toInt().coerceIn(0, 255)
        val rimA = ((if (darkGlass) 75 else 170) * alphaScale).toInt().coerceIn(0, 255)
        val gd = GradientDrawable().apply {
            cornerRadius = radiusDp * dp
            setColor(if (darkGlass) Color.argb(fillA, 255, 255, 255) else Color.argb(fillA, 255, 255, 255))
            setStroke((1 * dp).toInt().coerceAtLeast(1), Color.argb(rimA, 255, 255, 255))
        }
        val iv = (insetVDp * dp).toInt()
        // the inset is only drawn: an InsetDrawable reports it as padding, and a view given it as background
        // would take that padding (losing its own side padding for good: candidates then run together)
        return if (iv > 0) object : InsetDrawable(gd, 0, iv, 0, iv) {
            override fun getPadding(padding: android.graphics.Rect): Boolean { padding.set(0, 0, 0, 0); return false }
        } else gd
    }

    /** Frosted overlay colour for expanded candidate panel. */
    fun panelOverlayColor(): Int =
        if (darkGlass) Color.argb(110, 14, 18, 28) else Color.argb(130, 244, 247, 255)

    companion object {
        private val RIM_STOPS = floatArrayOf(0f, 0.30f, 0.75f, 1f)

        fun of(c: Context): Theme {
            val night = (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            return Theme(
                Prefs.glassTheme(c),
                night,
                c.resources.displayMetrics.density,
                Prefs.glassParams(c),
                Prefs.glassTransparent(c),
                Prefs.glassTone(c),
            )
        }
    }
}

/**
 * Liquid-glass translucent panel drawable used for the live blurred keyboard window
 * (docked: top corners rounded; floating: all corners rounded). Provides a rounded
 * [Outline] so Android 12+ `setBackgroundBlurRadius` clips the backdrop blur cleanly.
 */
class LiquidGlassPanelDrawable(
    private val dark: Boolean,
    private val dp: Float,
    private val params: GlassParams,
    private val blurActive: Boolean,
    private val allCorners: Boolean = false,
) : Drawable() {
    private val cornerR = (if (allCorners) 22f else 28f) * dp
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * dp
    }
    private val panelPath = Path()
    private val rimPath = Path()
    private val fillRect = RectF()
    private val rimRect = RectF()
    private val sheenRect = RectF()
    private var fillGrad: LinearGradient? = null
    private var sheenGrad: LinearGradient? = null
    private var rimGrad: LinearGradient? = null

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) {
            fillGrad = null; sheenGrad = null; rimGrad = null
            return
        }
        val r = minOf(cornerR, w * 0.5f, h * 0.5f)
        val radii = if (allCorners) {
            floatArrayOf(r, r, r, r, r, r, r, r)
        } else {
            floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        fillRect.set(bounds)
        panelPath.rewind()
        panelPath.addRoundRect(fillRect, radii, Path.Direction.CW)

        val inset = 0.625f * dp
        rimRect.set(fillRect.left + inset, fillRect.top + inset, fillRect.right - inset, fillRect.bottom - (if (allCorners) inset else 0f))
        val rr = maxOf(0f, r - inset)
        val rimRadii = if (allCorners) {
            floatArrayOf(rr, rr, rr, rr, rr, rr, rr, rr)
        } else {
            floatArrayOf(rr, rr, rr, rr, 0f, 0f, 0f, 0f)
        }
        rimPath.rewind()
        rimPath.addRoundRect(rimRect, rimRadii, Path.Direction.CW)

        val (topColor, botColor) = if (blurActive) {
            if (dark) {
                Color.argb(pct(56, params.veil), 14, 16, 24) to Color.argb(pct(74, params.veil), 14, 16, 24)
            } else {
                Color.argb(pct(82, params.veil), 242, 245, 252) to Color.argb(pct(104, params.veil), 242, 245, 252)
            }
        } else {
            if (dark) {
                Color.argb(pct(170, params.veil), 16, 18, 28) to Color.argb(pct(192, params.veil), 16, 18, 28)
            } else {
                Color.argb(pct(196, params.veil), 238, 242, 250) to Color.argb(pct(216, params.veil), 238, 242, 250)
            }
        }
        fillGrad = LinearGradient(0f, fillRect.top, 0f, fillRect.bottom, topColor, botColor, Shader.TileMode.CLAMP)

        val sheenH = minOf(32f * dp, h * 0.35f)
        sheenRect.set(fillRect.left, fillRect.top, fillRect.right, fillRect.top + sheenH)
        sheenGrad = LinearGradient(
            0f, sheenRect.top, 0f, sheenRect.bottom,
            Color.argb(pct(if (dark) 26 else 72, params.sheen), 255, 255, 255),
            Color.argb(0, 255, 255, 255),
            Shader.TileMode.CLAMP,
        )

        val rimTopA = pct(if (dark) 105 else 210, params.rim)
        rimGrad = if (allCorners) {
            LinearGradient(
                0f, rimRect.top, 0f, rimRect.bottom,
                intArrayOf(
                    Color.argb(rimTopA, 255, 255, 255),
                    Color.argb(pct(if (dark) 22 else 70, params.rim), 255, 255, 255),
                    Color.argb(pct(if (dark) 12 else 45, params.rim), 255, 255, 255),
                    Color.argb(pct(if (dark) 48 else 130, params.rim), 255, 255, 255),
                ),
                floatArrayOf(0f, 0.25f, 0.75f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            LinearGradient(
                0f, rimRect.top, 0f, rimRect.bottom,
                intArrayOf(
                    Color.argb(rimTopA, 255, 255, 255),
                    Color.argb(pct(if (dark) 24 else 80, params.rim), 255, 255, 255),
                    Color.argb(0, 255, 255, 255),
                ),
                floatArrayOf(0f, 0.14f, 0.35f),
                Shader.TileMode.CLAMP,
            )
        }
    }

    override fun getOutline(outline: Outline) {
        if (!bounds.isEmpty) outline.setRoundRect(bounds, cornerR)
    }

    override fun draw(c: Canvas) {
        val fg = fillGrad ?: return
        fillPaint.shader = fg
        c.drawPath(panelPath, fillPaint)

        val sg = sheenGrad
        if (sg != null) {
            val saved = c.save()
            c.clipPath(panelPath)
            sheenPaint.shader = sg
            c.drawRect(sheenRect, sheenPaint)
            c.restoreToCount(saved)
        }

        val rg = rimGrad
        if (rg != null) {
            rimPaint.shader = rg
            c.drawPath(rimPath, rimPaint)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Colourful, softly lit backdrop the glass keys sit on. Translucent when the window behind is blurred. */
class GlassBackdrop(
    private val night: Boolean,
    private val translucent: Boolean,
    private val image: Bitmap? = null,
    private val params: GlassParams = GlassParams(),
    /** [image] already has the veil in its pixels ([BackgroundImage.veiled]) */
    private val preVeiled: Boolean = false,
) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private var cachedW = -1
    private var cachedH = -1
    private var baseGrad: LinearGradient? = null
    private var blobGrads: Array<RadialGradient>? = null

    private fun ensureShaders(wi: Int, hi: Int) {
        if (wi == cachedW && hi == cachedH) return
        cachedW = wi; cachedH = hi
        val w = wi.toFloat(); val h = hi.toFloat()
        val baseA = if (translucent) 150 else 255
        baseGrad = LinearGradient(0f, 0f, 0f, h,
            if (night) Color.argb(baseA, 18, 22, 38) else Color.argb(baseA, 232, 238, 250),
            if (night) Color.argb(baseA, 10, 12, 22) else Color.argb(baseA, 214, 222, 240), Shader.TileMode.CLAMP)
        val a = pct(if (night) 120 else 110, params.color)
        if (a < 30 || w <= 0f || h <= 0f) { blobGrads = null; return }
        fun blob(cx: Float, cy: Float, r: Float, color: Int) =
            RadialGradient(cx, cy, r, color, Color.argb(0, Color.red(color), Color.green(color), Color.blue(color)), Shader.TileMode.CLAMP)
        blobGrads = arrayOf(
            blob(w * 0.12f, h * 0.20f, w * 0.55f, Color.argb(a, 80, 120, 255)),
            blob(w * 0.85f, h * 0.30f, w * 0.50f, Color.argb(a, 190, 90, 240)),
            blob(w * 0.55f, h * 0.95f, w * 0.60f, Color.argb(a, 40, 200, 200)),
            blob(w * 0.95f, h * 0.90f, w * 0.35f, Color.argb(a - 30, 255, 140, 120)),
        )
    }

    override fun draw(c: Canvas) {
        val b = bounds
        val wi = b.width(); val hi = b.height()
        val w = wi.toFloat(); val h = hi.toFloat()
        if (image != null) {
            // centre-crop the user's picture, then a light veil so labels stay readable
            val scale = maxOf(w / image.width, h / image.height)
            val sw = w / scale; val sh = h / scale
            val sx = (image.width - sw) / 2; val sy = (image.height - sh) / 2
            srcRect.set(sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt())
            p.shader = null
            if (preVeiled) { p.alpha = 255; c.drawBitmap(image, srcRect, b, p); return }
            // frosted: the picture shows through a pale (dark at night) base at the veil's strength, and the
            // veil goes over it once more. (Until 0.84 this look came from the paint keeping the veil's alpha
            // from the previous frame, so it appeared only from the second frame on; now every frame is the same.)
            val a = if (night) pct(80, params.veil) else pct(70, params.veil)
            p.color = if (night) Color.rgb(14, 16, 28) else Color.rgb(222, 228, 242)
            c.drawRect(b, p)
            p.color = Color.argb(a, 0, 0, 0) // only the alpha matters for the picture
            c.drawBitmap(image, srcRect, b, p)
            p.color = if (night) Color.argb(a, 0, 0, 0) else Color.argb(a, 255, 255, 255)
            c.drawRect(b, p)
            return
        }
        ensureShaders(wi, hi)
        p.shader = baseGrad
        c.drawRect(b, p)
        val blobs = blobGrads ?: return
        for (g in blobs) {
            p.shader = g
            c.drawRect(b, p)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = if (translucent) PixelFormat.TRANSLUCENT else PixelFormat.OPAQUE
}

/** The user's chosen keyboard background, stored downscaled in app storage. */
object BackgroundImage {
    private fun file(c: Context) = java.io.File(c.filesDir, "background.jpg")

    @Volatile private var cached: Pair<Long, Bitmap?>? = null

    /** The picture, decoded once per change (a rebuilt keyboard must not wait for a JPEG decode). */
    fun load(c: Context): Bitmap? {
        val f = file(c)
        val stamp = if (f.exists()) f.lastModified() * 31 + f.length() else 0L
        cached?.let { (k, b) -> if (k == stamp) return b }
        val b = if (stamp == 0L) null else decodeSafe(f.path)
        cached = stamp to b
        return b
    }

    @Volatile private var veiledCache: Pair<String, Bitmap>? = null

    /**
     * The picture with the veil painted into its pixels. The keyboard draws this one: drawn as a picture
     * plus a translucent layer, a keyboard shown after a pause could come up without the layer.
     */
    fun veiled(c: Context, night: Boolean, veilPct: Int): Bitmap? {
        val src = load(c) ?: return null
        val key = "${System.identityHashCode(src)}:$night:$veilPct"
        veiledCache?.let { (k, b) -> if (k == key) return b }
        val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val a = (if (night) 80 else 70) * veilPct / 100
        android.graphics.Canvas(out).drawColor(if (night) Color.argb(a.coerceIn(0, 255), 0, 0, 0) else Color.argb(a.coerceIn(0, 255), 255, 255, 255))
        veiledCache = key to out
        return out
    }

    fun clear(c: Context) { file(c).delete(); Prefs.touchBackground(c) }

    /** Most pixels a saved picture may have; above this a drawn bitmap can hit the hardware-rendering limit. */
    private const val MAX_PIXELS = 12_000_000

    /** Loads a saved picture without trusting its size (an older version saved tall ones unbounded). */
    private fun decodeSafe(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while ((bounds.outWidth.toLong() / sample) * (bounds.outHeight / sample) > MAX_PIXELS) sample *= 2
        return runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    /** Decodes [bytes] (any size), scales to at most the screen width, caps the height, saves as JPEG. */
    fun save(c: Context, bytes: ByteArray): Boolean {
        val dm = c.resources.displayMetrics
        val maxW = dm.widthPixels.coerceAtLeast(720)
        val maxH = (dm.heightPixels * 2).coerceAtLeast(maxW)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        // Sample by the final scale (width fit), and by total pixels so a very tall picture stays small to decode.
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxW) sample *= 2
        while ((bounds.outWidth.toLong() / sample) * (bounds.outHeight / sample) > MAX_PIXELS) sample *= 2
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() ?: return false
        var scaled = if (bmp.width > maxW) Bitmap.createScaledBitmap(bmp, maxW, bmp.height * maxW / bmp.width, true) else bmp
        // Keep the top part of a very tall picture (aspect ratio kept).
        if (scaled.height > maxH) scaled = Bitmap.createBitmap(scaled, 0, 0, scaled.width, maxH)
        val buf = java.io.ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 90, buf)
        atomicWrite(file(c), buf.toByteArray())
        Prefs.touchBackground(c)
        return true
    }
}
