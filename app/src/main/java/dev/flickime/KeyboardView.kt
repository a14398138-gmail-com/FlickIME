package dev.flickime

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import dev.flickime.engine.GlideDecoder
import kotlin.math.abs
import kotlin.math.hypot

/** Keyboard drawn on one canvas: flick 12-key layouts and a QWERTY layout with glide typing. */
@SuppressLint("ViewConstructor")
class KeyboardView(context: Context, private val listener: Listener, private val theme: Theme) : View(context) {
    interface Listener {
        fun onText(text: String)
        fun onAction(action: Action)
        fun onCursorSlide(active: Boolean) {}
        /** ⌫ went down (true) / up (false): one press, which may delete many characters. */
        fun onBackspaceRun(active: Boolean) {}
        /** Asked after each ⌫ of a held or slid ⌫: pause here (the next character is a 、。 or committed text)? */
        fun backspaceStop(): Boolean = false
        /**
         * Right before [onText] for a kana / letter key: where the finger went down on the key, relative to its centre
         * in key widths / heights (-0.5..0.5 on the key), and the flick direction (0 tap, 1 left, 2 up, 3 right, 4 down).
         * Only logged for now: a touch model for slip repairs could use it later.
         */
        fun onKeyTouch(dx: Float, dy: Float, dir: Int) {}
        fun onGlide(path: List<GlideDecoder.P>, centers: Map<Char, GlideDecoder.P>, keyWidth: Float, keyHeight: Float)
    }

    private val dp = resources.displayMetrics.density
    private val textColor = theme.text
    private val primaryColor = theme.primary
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = textColor; textAlign = Paint.Align.CENTER }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.RIGHT }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryColor; alpha = 170; style = Paint.Style.STROKE; strokeWidth = 6 * dp
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    var layout: KeyLayout = Layouts.kana
        set(v) { field = v; shift = 0; requestLayout(); invalidate() }

    /** While kana is being composed, the globe key turns into the ゛゜ key (like Gboard). */
    var composing = false
        set(v) { if (field != v) { field = v; invalidate() } }

    /** ⚙ is not needed while converting: it becomes 👎, and ✓ while a report is open. */
    var reportKey = false
        set(v) { if (field != v) { field = v; invalidate() } }
    var reporting = false
        set(v) { if (field != v) { field = v; invalidate() } }

    private fun effective(k: KeyDef): Action = when {
        k.action == Action.Globe && composing && layout === Layouts.kana -> Action.Dakuten
        // flicked up: to the clause boundary
        k.action == Action.Left && dir == 2 -> Action.JumpLeft
        k.action == Action.Right && dir == 2 -> Action.JumpRight
        k.action == Action.Settings && (reporting || composing && reportKey) -> Action.Report
        else -> k.action
    }

    /** 0 = off, 1 = next letter only, 2 = caps lock */
    var shift = 0
        set(v) { field = v; invalidate() }
    private var lastShiftTap = 0L
    private var shiftLongPressed = false
    private val shiftLock = Runnable {
        shiftLongPressed = true
        shift = 2
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private var pressed: KeyDef? = null
    private var downX = 0f
    private var downY = 0f
    private var dir = 0 // 0 center, 1 left, 2 up, 3 right, 4 down
    private var gliding = false
    private val trail = ArrayList<GlideDecoder.P>()

    private val repeat = Handler(Looper.getMainLooper())
    /** Key that repeats while held: ⌫, and ◀▶ (cursor) */
    private var repeatAction: Action = Action.Backspace
    private val repeater = object : Runnable {
        override fun run() {
            listener.onAction(repeatAction)
            if (repeatAction == Action.Backspace && listener.backspaceStop()) { hitStop(this); return }
            repeat.postDelayed(this, if (repeatAction == Action.Backspace) 60 else 70)
        }
    }

    /**
     * A held ⌫ reached a 、。 or the committed text: it stops there for a moment (a "hit stop"), so lifting the finger
     * keeps the rest; held on, it goes on.
     */
    private fun hitStop(next: Runnable) {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        repeat.postDelayed(next, HIT_STOP_MS)
    }
    /** ⌫ was flicked up (delete to the stop): the press does nothing more. */
    private var bsFlicked = false

    /**
     * ◀▶ held: the cursor keeps moving the key's way while the finger stays put; once the finger slides, the
     * slide moves it instead (one place per step, either way). A tap still does what ◀▶ do.
     */
    private var arrowSlide = false
    private var arrowSliding = false
    private var arrowAnchorX = 0f
    private val arrowSlider = CursorSlider(baseStepDp = 12f)
    private val spaceSlider = CursorSlider(baseStepDp = 13f)
    private var lastMoveTime = 0L
    private var downTimeMs = 0L

    private var bsSliding = false
    private var bsTickCount = 0
    private val bsAccel = object : Runnable {
        override fun run() {
            if (!bsSliding || pressed?.action != Action.Backspace) return
            val pullDp = (downX - curX) / dp
            if (pullDp < 10f) {
                repeat.postDelayed(this, 80)
                return
            }
            val t = ((pullDp - 16f) / 140f).coerceIn(0f, 1f)
            val delayMs = (62f - 44f * t).toLong().coerceIn(18L, 62L)
            val burst = when {
                pullDp >= 145f -> 3
                pullDp >= 90f -> 2
                else -> 1
            }
            var stop = false
            for (i in 0 until burst) {
                listener.onAction(Action.Backspace)
                if (listener.backspaceStop()) { stop = true; break }
            }
            bsTickCount++
            if (stop) { hitStop(this); return }
            if (delayMs >= 40L || bsTickCount % 3 == 0) tick()
            repeat.postDelayed(this, delayMs)
        }
    }

    private fun emitHorizontalSteps(steps: Int) {
        if (steps == 0) return
        val act = if (steps > 0) Action.CursorRight else Action.CursorLeft
        repeat(abs(steps)) { listener.onAction(act) }
        tick()
    }
    private val arrowHold = Runnable {
        val a = pressed?.action
        if ((a == Action.Left || a == Action.Right) && !gliding) {
            arrowSlide = true; arrowSliding = false; arrowAnchorX = curX
            listener.onCursorSlide(true)
            repeatAction = if (a == Action.Left) Action.CursorLeft else Action.CursorRight
            listener.onAction(repeatAction)
            repeat.postDelayed(repeater, 70)
        }
    }

    private val landscape get() =
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    /**
     * Floating: the card's width over the portrait screen width (0 = docked). The keys keep the docked
     * portrait keyboard's proportions at any size: rows and labels scale with it.
     */
    var floatScale = 0f
        set(v) { field = v; requestLayout(); invalidate() }

    /** User-tunable 12-key pad geometry. */
    var padParams: PadParams = PadParams()
        set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    private val padHeightScale get() = if (!layout.qwerty) padParams.heightPct / 100f else 1f

    /** Rows are lower in landscape so the app keeps most of the screen. */
    private val rowScale get() = if (floatScale > 0f) floatScale else if (landscape) (if (layout.qwerty) 0.78f else 0.7f) else 1f
    private val labelScale get() = (if (floatScale > 0f) floatScale.coerceIn(0.7f, 1.15f) else 1f) * (if (!layout.qwerty) padHeightScale.coerceIn(0.82f, 1.18f) else 1f)

    /** In landscape the 12-key pads are kept to a thumb-friendly width, centred. */
    private val contentWidth get() = if (!layout.qwerty && floatScale == 0f) {
        val base = if (landscape) minOf(width.toFloat(), 460 * dp) else width.toFloat()
        base * (padParams.widthPct / 100f)
    } else width.toFloat()
    private val contentLeft get() = if (!layout.qwerty && floatScale == 0f) {
        when (padParams.align) {
            PadParams.ALIGN_LEFT -> 0f
            PadParams.ALIGN_RIGHT -> width - contentWidth
            else -> (width - contentWidth) / 2f
        }
    } else (width - contentWidth) / 2f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (layout.rows * layout.rowHeightDp * rowScale * padHeightScale * dp).toInt())
    }

    private var cachedRects: Array<RectF> = emptyArray()
    private var cachedLayout: KeyLayout? = null
    private var cachedW = -1
    private var cachedH = -1
    private var cachedFloatScale = -1f
    private var cachedLand = false
    private var cachedPadParams: PadParams? = null
    private val drawRect = RectF()
    private val trailPath = Path()
    private val neckPath = Path()
    private val popupRect = RectF()
    private val lpBgRect = RectF()
    private val lpCellRect = RectF()
    private val lpSelRect = RectF()

    private fun ensureRects(): Array<RectF> {
        val land = landscape
        if (cachedLayout === layout && cachedW == width && cachedH == height &&
            cachedFloatScale == floatScale && cachedLand == land && cachedPadParams == padParams) return cachedRects
        val keys = layout.keys
        val rh = height / layout.rows.toFloat()
        val g = if (layout.qwerty) 1f else padParams.gapPct / 100f
        val edgePad = if (theme.glass && !layout.qwerty) 2f * g * dp else 0f
        val mH = (if (layout.qwerty) 2.5f else 2.2f * g) * dp
        val mV = (if (layout.glide) 2.5f else if (layout.qwerty) 3f else 2.6f * g) * dp
        val cw = contentWidth - 2 * edgePad; val cl = contentLeft + edgePad
        cachedRects = Array(keys.size) { i ->
            val k = keys[i]
            val (kx, kw) = if (k.col12 in 0..4) padParams.keyBounds12(k.col12, k.row, k.action) else (k.x to k.w)
            RectF(cl + kx * cw + mH, k.row * rh + mV, cl + (kx + kw) * cw - mH, (k.row + k.rowSpan) * rh - mV)
        }
        cachedLayout = layout; cachedW = width; cachedH = height; cachedFloatScale = floatScale; cachedLand = land; cachedPadParams = padParams
        return cachedRects
    }

    private fun rectOf(k: KeyDef): RectF {
        val rects = ensureRects()
        val idx = layout.keys.indexOf(k)
        if (idx >= 0) return rects[idx]
        val rh = height / layout.rows.toFloat()
        val g = if (layout.qwerty) 1f else padParams.gapPct / 100f
        val edgePad = if (theme.glass && !layout.qwerty) 2f * g * dp else 0f
        val mH = (if (layout.qwerty) 2.5f else 2.2f * g) * dp
        val mV = (if (layout.glide) 2.5f else if (layout.qwerty) 3f else 2.6f * g) * dp
        val cw = contentWidth - 2 * edgePad; val cl = contentLeft + edgePad
        val (kx, kw) = if (k.col12 in 0..4) padParams.keyBounds12(k.col12, k.row, k.action) else (k.x to k.w)
        return RectF(cl + kx * cw + mH, k.row * rh + mV, cl + (kx + kw) * cw - mH, (k.row + k.rowSpan) * rh - mV)
    }

    private fun out(k: KeyDef, s: String?): String? =
        if (s != null && shift > 0 && k.shifted != null && s == k.label) k.shifted else s

    override fun onDraw(canvas: Canvas) {
        if (!theme.glass) canvas.drawColor(theme.background)
        val keys = layout.keys
        val rects = ensureRects()
        val lift = -1.5f * dp
        var pressedRect: RectF? = null
        for (i in keys.indices) {
            val k = keys[i]
            val baseRect = rects[i]
            val isPressed = k === pressed && !gliding
            if (isPressed) pressedRect = baseRect
            val r = if (isPressed && theme.glass) {
                drawRect.set(baseRect)
                drawRect.inset(lift, lift) // glass "lifts" when pressed
                drawRect
            } else baseRect
            theme.drawKey(canvas, r, when {
                isPressed -> Theme.Kind.PRESSED
                k.primary -> Theme.Kind.PRIMARY
                k.action == Action.Shift && (shift > 0 || shiftHoldId >= 0) -> Theme.Kind.PRESSED
                k.accent -> Theme.Kind.ACCENT
                else -> Theme.Kind.NORMAL
            })
            val showFlick = false // the flick popup is drawn on top of everything below
            val label = when {
                showFlick -> k.flicks.getOrNull(dir) ?: ""
                k.action == Action.Shift -> if (shift == 2) "⇪" else "⇧"
                effective(k) == Action.Report -> if (reporting) "✓" else "👎"
                // only the globe key's ゛゜: ◀▶ also act differently while any key is flicked up (JumpLeft / JumpRight,
                // [dir] is shared), and showed ゛゜ then
                effective(k) == Action.Dakuten -> "゛゜"
                else -> out(k, k.label)!!
            }
            labelPaint.color = if (k.primary) Color.WHITE else textColor
            if (theme.glass && (theme.darkGlass || k.primary)) {
                labelPaint.setShadowLayer(2f * dp, 0f, 1f * dp, Color.argb(95, 0, 0, 0))
            } else {
                labelPaint.clearShadowLayer()
            }
            labelPaint.textSize = when {
                showFlick -> 30f
                layout.glide && label.length == 1 -> 21f
                label.length <= 2 -> 24f
                else -> 15f
            } * dp * labelScale
            // function keys (⌫ ⏎ 😊 🌐 ⚙ …) are drawn as line icons, not as emoji / glyphs
            val icon = if (showFlick) null else LineIcons.forKeyLabel(label)
            if (icon != null) {
                LineIcons.draw(canvas, icon, r.centerX(), r.centerY(), (if (layout.glide) 21f else 23f) * dp * labelScale, labelPaint)
            } else {
                canvas.drawText(label, r.centerX(), r.centerY() + labelPaint.textSize / 3, labelPaint)
            }
            if (layout === Layouts.romaji && !k.longPress.isNullOrEmpty()) {
                hintPaint.color = textColor
                hintPaint.alpha = 135
                hintPaint.textSize = 10f * dp * labelScale
                canvas.drawText(k.longPress[0], r.right - 5f * dp, r.top + 12f * dp * labelScale, hintPaint)
            }
        }
        pressed?.let { k ->
            if (!gliding && !layout.glide && k.action == Action.Input && k.flicks.size > 1) {
                drawFlickPopup(canvas, pressedRect ?: rectOf(k), k)
            }
        }
        if (lpOpen) drawLongPress(canvas)
        if (gliding && trail.size > 1) {
            trailPath.rewind()
            trailPath.moveTo(trail[0].x, trail[0].y)
            for (i in 1 until trail.size) trailPath.lineTo(trail[i].x, trail[i].y)
            canvas.drawPath(trailPath, trailPaint)
        }
    }

    /** How far the finger must move before a touch counts as a flick (smaller = more sensitive). */
    var flickThresholdDp = Prefs.DEFAULT_FLICK_DP.toFloat()

    private var curX = 0f
    private var curY = 0f

    // space-bar trackpad: sliding along the space bar moves the cursor
    private var spaceDrag = false
    private var spaceAnchorX = 0f

    /** Space above the keyboard (candidate bar) that the popup may draw into. */
    var topHeadroom = 0f

    /** The popup can extend past our bounds, so the parents must repaint too. */
    private fun redraw() {
        invalidate()
        (parent as? View)?.invalidate()
        (parent?.parent as? View)?.invalidate()
    }

    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bubbleRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * dp
        color = Color.argb(145, 255, 255, 255)
    }
    private val bubbleText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    /**
     * Gboard-like flick preview: only the chosen character is stretched out of the key
     * in the direction of the finger.
     */
    private fun drawFlickPopup(c: Canvas, r: RectF, k: KeyDef) {
        if (dir == 0) return // only the character being pulled is shown
        val ch = k.flicks.getOrNull(dir) ?: k.flicks[0] ?: return
        val cx = r.centerX(); val cy = r.centerY()
        val size = minOf(r.width(), r.height()) * 0.92f
        val rad = size / 2
        val gapX = r.width() * 0.5f + rad * 0.55f
        val gapY = r.height() * 0.5f + rad * 0.55f
        val minY = -topHeadroom + rad + 2 * dp
        val vx = FLICK_VX[dir]; val vy = FLICK_VY[dir]
        // pull: the bubble follows the finger a little further than the guide position
        val dx = curX - downX; val dy = curY - downY
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
        val pull = (dist / (r.width() * 1.2f)).coerceIn(0f, 1f)
        val padX = rad * 1.12f + 2 * dp
        val bx = (cx + vx * (gapX + pull * rad * 0.35f)).coerceIn(padX, maxOf(padX, width - padX))
        val by = maxOf(minY, cy + vy * (gapY + pull * rad * 0.35f))
        bubblePaint.color = theme.popupFill
        // the stretched "neck" between the key and the bubble
        neckPath.rewind()
        val w0 = (if (vx != 0f) r.height() else r.width()) * 0.32f
        val w1 = rad * 0.8f
        if (vx != 0f) {
            val x0 = cx + vx * r.width() * 0.25f
            neckPath.moveTo(x0, cy - w0); neckPath.lineTo(bx, by - w1); neckPath.lineTo(bx, by + w1); neckPath.lineTo(x0, cy + w0)
        } else {
            val y0 = cy + vy * r.height() * 0.25f
            neckPath.moveTo(cx - w0, y0); neckPath.lineTo(bx - w1, by); neckPath.lineTo(bx + w1, by); neckPath.lineTo(cx + w0, y0)
        }
        neckPath.close()
        c.drawPath(neckPath, bubblePaint)
        val big = rad * (1f + 0.12f * pull)
        popupRect.set(bx - big, by - big, bx + big, by + big)
        c.drawRoundRect(popupRect, big * 0.45f, big * 0.45f, bubblePaint)
        if (theme.glass) c.drawRoundRect(popupRect, big * 0.45f, big * 0.45f, bubbleRimPaint)
        bubbleText.color = theme.popupText; bubbleText.alpha = 255
        bubbleText.textSize = 30 * dp
        c.drawText(ch, bx, by + bubbleText.textSize / 3, bubbleText)
    }

    private fun tick() = performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

    private fun keyWidth() = width / 13f

    private fun centers(): Map<Char, GlideDecoder.P> {
        val rects = ensureRects()
        val out = HashMap<Char, GlideDecoder.P>(32)
        val keys = layout.keys
        for (i in keys.indices) {
            val ch = keys[i].letter ?: continue
            val r = rects[i]
            out[ch] = GlideDecoder.P(r.centerX(), r.centerY())
        }
        return out
    }

    // ---- long-press popup (English keyboard) ----
    private var lpOpen = false
    private var lpOptions: List<String> = emptyList()
    private var lpIndex = 0
    private var lpLeft = 0f
    private var lpTop = 0f
    private var lpCell = 0f
    private var lpCellH = 0f
    private var lpCols = 1
    private var lpRows = 1
    private var lpX = 0f
    private var lpMoved = false
    private val longPress = Runnable {
        val k = pressed ?: return@Runnable
        val opts = longPressOf(k) ?: return@Runnable
        if (gliding || spaceDrag) return@Runnable
        lpOptions = opts.map { o -> if (shift > 0 && o.length == 1 && o[0].isLetter()) o[0].uppercaseChar().toString() else o }
        val r = rectOf(k)
        lpCell = maxOf(r.width(), 34 * dp)
        lpCellH = r.height() * 1.05f
        // wrap long lists (the period key has 16) into rows of up to 8, like LatinIME
        lpCols = minOf(lpOptions.size, 8, maxOf(1, (width / lpCell).toInt()))
        lpRows = (lpOptions.size + lpCols - 1) / lpCols
        val total = lpCell * lpCols
        lpLeft = (r.left - (lpCell - r.width()) / 2).coerceIn(0f, maxOf(0f, width - total))
        lpTop = maxOf(-topHeadroom, r.top - lpCellH * lpRows - 4 * dp)
        lpIndex = 0; lpMoved = false; lpX = curX
        lpOpen = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        redraw()
    }

    /** Shifted symbol keys (= → +) have their own choices, or none. */
    private fun longPressOf(k: KeyDef): List<String>? =
        if (shift > 0 && k.letter == null && k.shifted != null && k.shifted != k.label) k.shiftedLongPress else k.longPress

    private val lpPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun drawLongPress(c: Canvas) {
        val radius = 10 * dp
        lpPaint.color = theme.popupGuide
        lpPaint.alpha = 250
        lpBgRect.set(lpLeft, lpTop, lpLeft + lpCell * lpCols, lpTop + lpCellH * lpRows)
        c.drawRoundRect(lpBgRect, radius, radius, lpPaint)
        val inset = 2 * dp
        val selRadius = radius * 0.8f
        lpOptions.forEachIndexed { i, o ->
            // first row sits right above the key, further rows stack upwards
            val col = i % lpCols; val row = lpRows - 1 - i / lpCols
            lpCellRect.set(lpLeft + col * lpCell, lpTop + row * lpCellH, lpLeft + (col + 1) * lpCell, lpTop + (row + 1) * lpCellH)
            if (i == lpIndex) {
                lpPaint.color = theme.popupFill
                lpSelRect.set(lpCellRect.left + inset, lpCellRect.top + inset, lpCellRect.right - inset, lpCellRect.bottom - inset)
                c.drawRoundRect(lpSelRect, selRadius, selRadius, lpPaint)
            }
            labelPaint.color = if (i == lpIndex) theme.popupText else textColor
            labelPaint.textSize = 22 * dp
            c.drawText(o, lpCellRect.centerX(), lpCellRect.centerY() + labelPaint.textSize / 3, labelPaint)
        }
    }

    // multi-touch: the finger being tracked, and a shift key held down by another finger
    private var activeId = -1
    private var shiftHoldId = -1
    private var shiftHoldUsed = false
    private var shiftBeforeHold = 0

    private fun begin(x: Float, y: Float, timeMs: Long) {
        // touches in the gaps between keys go to the nearest key
        val keys = layout.keys
        val rects = ensureRects()
        var hit: KeyDef? = null
        for (i in keys.indices) {
            if (rects[i].contains(x, y)) { hit = keys[i]; break }
        }
        if (hit == null && keys.isNotEmpty()) {
            var bestDist = Float.MAX_VALUE
            for (i in keys.indices) {
                val r = rects[i]
                val dx = r.centerX() - x; val dy = r.centerY() - y
                val d2 = dx * dx + dy * dy
                if (d2 < bestDist) { bestDist = d2; hit = keys[i] }
            }
        }
        pressed = hit
        downX = x; downY = y; curX = x; curY = y; dir = 0; gliding = false
        lastMoveTime = timeMs; downTimeMs = timeMs
        spaceDrag = false; spaceAnchorX = x
        arrowSlider.reset(); spaceSlider.reset()
        bsSliding = false; bsTickCount = 0; bsFlicked = false
        repeat.removeCallbacks(bsAccel)
        trail.clear(); trail.add(GlideDecoder.P(x, y))
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        val a = pressed?.action
        if (a == Action.Backspace) {
            repeatAction = a
            listener.onBackspaceRun(true)
            listener.onAction(a)
            listener.backspaceStop() // the first one waits for the repeat anyway
            repeat.postDelayed(repeater, 400)
        }
        // ◀▶: a tap acts on release; held, the slide that follows moves the cursor
        arrowSlide = false
        if (a == Action.Left || a == Action.Right) repeat.postDelayed(arrowHold, 350)
        if (pressed?.action == Action.Shift) { shiftLongPressed = false; repeat.postDelayed(shiftLock, 400) }
        lpOpen = false
        if (pressed?.let(::longPressOf) != null) repeat.postDelayed(longPress, 350)
        redraw()
    }

    /** The tracked finger lifted: type its key (or finish its glide / cursor slide). */
    private fun finish() {
        repeat.removeCallbacks(repeater)
        repeat.removeCallbacks(bsAccel)
        repeat.removeCallbacks(shiftLock)
        repeat.removeCallbacks(longPress)
        repeat.removeCallbacks(arrowHold)
        bsSliding = false
        val k = pressed
        pressed = null
        if (k?.action == Action.Backspace) listener.onBackspaceRun(false)
        if (lpOpen) {
            lpOpen = false
            lpOptions.getOrNull(lpIndex)?.let { listener.onText(it) }
            if (shift == 1) shift = 0
        } else if (gliding) {
            gliding = false
            listener.onGlide(ArrayList(trail), centers(), keyWidth(), height / layout.rows.toFloat())
            if (shift == 1) shift = 0
        } else if (spaceDrag) {
            spaceDrag = false // the slide moved the cursor; don't also type a space
            listener.onCursorSlide(false)
        } else if (arrowSlide) {
            arrowSlide = false // held and slid: the cursor moved already
            listener.onCursorSlide(false)
        } else if (k != null) fire(k)
        if (shiftHoldId >= 0 && shift == 0) shift = 1 // still holding shift: keep capitals coming
        trail.clear()
        redraw()
    }

    private fun releaseShiftHold() {
        if (shiftHoldId < 0) return
        shiftHoldId = -1
        // used as a modifier (shift held + letters): go back to what it was before
        if (shiftHoldUsed) shift = if (shiftBeforeHold == 2) 2 else 0
        redraw()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeId = e.getPointerId(0); shiftHoldId = -1
                begin(e.x, e.y, e.eventTime)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                if (pressed?.action == Action.Shift && shiftHoldId < 0 && !gliding) {
                    // shift is being held: it becomes a modifier for the new finger
                    repeat.removeCallbacks(shiftLock)
                    if (shiftLongPressed) { shiftLongPressed = false; shiftBeforeHold = 0 } else shiftBeforeHold = shift
                    shiftHoldId = activeId; shiftHoldUsed = true
                    if (shift == 0) shift = 1
                    pressed = null
                } else if (pressed != null && !gliding) {
                    // two-thumb typing: the first key is typed as the second lands. A flick under way may not have
                    // reached the threshold yet (it was typed as the centre kana): judge it from where that finger is
                    // now, with a lower threshold
                    val idx = e.findPointerIndex(activeId)
                    if (idx >= 0 && dir == 0 && !lpOpen && !layout.glide && (pressed?.flicks?.size ?: 0) > 1) {
                        dir = flickDir(e.getX(idx) - downX, e.getY(idx) - downY, flickThresholdDp * dp * ROLLOVER_FLICK_FRACTION)
                    }
                    finish()
                }
                activeId = e.getPointerId(i)
                begin(e.getX(i), e.getY(i), e.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = e.findPointerIndex(activeId)
                if (idx < 0 || pressed == null) return true
                val x = e.getX(idx); val y = e.getY(idx)
                val evTime = e.eventTime
                curX = x; curY = y
                if (lpOpen) {
                    if (!lpMoved && (abs(x - lpX) > 8 * dp || abs(y - downY) > 12 * dp)) lpMoved = true
                    if (lpMoved) {
                        val col = ((x - lpLeft) / lpCell).toInt().coerceIn(0, lpCols - 1)
                        val row = (lpRows - 1 - ((y - lpTop) / lpCellH).toInt()).coerceIn(0, lpRows - 1)
                        val i = (row * lpCols + col).coerceIn(0, lpOptions.size - 1)
                        if (i != lpIndex) { lpIndex = i; tick(); redraw() }
                    }
                    lastMoveTime = evTime
                    return true
                }
                if (pressed?.action == Action.Backspace) {
                    if (bsFlicked) return true
                    val up = downY - y
                    if (!bsSliding && up >= flickThresholdDp * dp && up > abs(x - downX)) {
                        // flicked up: back to the previous 、。 in one go
                        bsFlicked = true
                        repeat.removeCallbacks(repeater)
                        listener.onAction(Action.DeleteToStop)
                        tick()
                        return true
                    }
                    if (!bsSliding && downX - x >= 16 * dp) {
                        bsSliding = true
                        bsTickCount = 0
                        repeat.removeCallbacks(repeater)
                        listener.onAction(Action.Backspace)
                        tick()
                        if (listener.backspaceStop()) hitStop(bsAccel) else repeat.postDelayed(bsAccel, 55)
                    }
                    lastMoveTime = evTime
                    return true
                }
                if (arrowSlide) {
                    if (!arrowSliding && abs(x - arrowAnchorX) >= 10 * dp) {
                        arrowSliding = true
                        repeat.removeCallbacks(repeater)
                        arrowSlider.reset(arrowAnchorX / dp, lastMoveTime)
                        emitHorizontalSteps(arrowSlider.update(x / dp, evTime))
                        lastMoveTime = evTime
                        return true
                    }
                    if (arrowSliding) emitHorizontalSteps(arrowSlider.update(x / dp, evTime))
                    lastMoveTime = evTime
                    return true
                }
                if (pressed?.action == Action.Space) {
                    val startThresh = 12 * dp
                    if (!spaceDrag && abs(x - downX) >= startThresh) {
                        spaceDrag = true
                        listener.onCursorSlide(true)
                        // anchor at the press time: the previous move's time made the first 12dp look instant (2 steps)
                        spaceSlider.reset(downX / dp, downTimeMs)
                        emitHorizontalSteps(spaceSlider.update(x / dp, evTime))
                        lastMoveTime = evTime
                        return true
                    }
                    if (spaceDrag) {
                        emitHorizontalSteps(spaceSlider.update(x / dp, evTime))
                    }
                    lastMoveTime = evTime
                    return true
                }
                lastMoveTime = evTime
                val dx = x - downX; val dy = y - downY
                val d2 = dx * dx + dy * dy
                if (layout.glide) {
                    if (e.pointerCount == 1) for (h in 0 until e.historySize) trail.add(GlideDecoder.P(e.getHistoricalX(h), e.getHistoricalY(h)))
                    trail.add(GlideDecoder.P(x, y))
                    val gThresh = keyWidth() * 0.7f
                    if (!gliding && pressed?.letter != null && d2 > gThresh * gThresh) { gliding = true; repeat.removeCallbacks(longPress) }
                    if (gliding) invalidate()
                } else {
                    val nd = flickDir(dx, dy, flickThresholdDp * dp)
                    val prevDir = dir
                    if (nd != dir) dir = nd
                    // a flick under way is not a long-press (the digits have both)
                    // (lpOptions stays filled after the first long-press, so it can't tell; an open list returned above)
                    if (nd != 0) repeat.removeCallbacks(longPress)
                    if ((dir != 0 || prevDir != 0) && (pressed?.flicks?.size ?: 0) > 1) redraw()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val id = e.getPointerId(e.actionIndex)
                when (id) {
                    activeId -> { finish(); activeId = -1 }
                    shiftHoldId -> releaseShiftHold()
                }
            }
            MotionEvent.ACTION_UP -> {
                val id = e.getPointerId(e.actionIndex)
                if (id == activeId) finish()
                releaseShiftHold()
                activeId = -1
            }
            MotionEvent.ACTION_CANCEL -> {
                val wasSliding = spaceDrag || arrowSlide
                if (pressed?.action == Action.Backspace) listener.onBackspaceRun(false)
                repeat.removeCallbacks(repeater); repeat.removeCallbacks(bsAccel); repeat.removeCallbacks(shiftLock); repeat.removeCallbacks(longPress)
                repeat.removeCallbacks(arrowHold); arrowSlide = false; arrowSliding = false; spaceDrag = false; bsSliding = false
                if (wasSliding) listener.onCursorSlide(false)
                lpOpen = false; pressed = null; gliding = false; trail.clear()
                shiftHoldId = -1; activeId = -1; redraw()
            }
        }
        return true
    }


    private fun fire(k: KeyDef) {
        when (k.action) {
            Action.Input -> {
                val s = out(k, k.flicks.getOrNull(dir) ?: k.flicks[0]) ?: return
                val r = rectOf(k)
                if (r.width() > 0f && r.height() > 0f) listener.onKeyTouch((downX - r.centerX()) / r.width(), (downY - r.centerY()) / r.height(), dir)
                listener.onText(s)
                if (shift == 1) shift = 0
            }
            // like Gboard: tap = next letter, double-tap or long-press = caps lock, tap again = off
            Action.Shift -> {
                if (shiftLongPressed) { shiftLongPressed = false; return }
                val now = SystemClock.uptimeMillis()
                shift = when {
                    shift == 0 -> 1
                    shift == 1 && now - lastShiftTap < 400 -> 2
                    else -> 0
                }
                lastShiftTap = now
            }
            Action.Backspace -> Unit // handled on down / repeat
            else -> listener.onAction(effective(k))
        }
    }

    /** Letters should be capitalised for the next glided word? */
    val glideCaps: Boolean get() = shift > 0

    companion object {
        /** How long a held ⌫ stops at a 、。 or at the committed text. */
        const val HIT_STOP_MS = 450L
        /** The flick threshold, scaled, for a finger still moving when the next one lands (two-thumb typing). */
        const val ROLLOVER_FLICK_FRACTION = 0.5f

        /** 0 centre, 1 left, 2 up, 3 right, 4 down: a move of ([dx], [dy]) px, a flick from [threshold] px on. */
        fun flickDir(dx: Float, dy: Float, threshold: Float): Int =
            if (dx * dx + dy * dy < threshold * threshold) 0
            else if (abs(dx) > abs(dy)) (if (dx < 0) 1 else 3) else (if (dy < 0) 2 else 4)
        private val FLICK_VX = floatArrayOf(0f, -1f, 0f, 1f, 0f)
        private val FLICK_VY = floatArrayOf(0f, 0f, -1f, 0f, 1f)
    }
}
