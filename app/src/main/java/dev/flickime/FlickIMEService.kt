package dev.flickime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.HorizontalScrollView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.flickime.engine.Candidate
import dev.flickime.engine.Converter
import dev.flickime.engine.CorrectionTracker
import dev.flickime.engine.Dictionary
import dev.flickime.engine.GlideDecoder
import dev.flickime.engine.LanguageModel
import dev.flickime.engine.LogIds
import dev.flickime.engine.Romaji
import dev.flickime.engine.UserHistory
import dev.flickime.engine.Kana
import org.json.JSONObject
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.util.concurrent.Executors

class FlickIMEService : InputMethodService(), KeyboardView.Listener {
    /** Conversion only (candidates, zenz). */
    private val worker = Executors.newSingleThreadExecutor()
    /** File I/O (log, history, dictionary, clipboard) so saving never delays the next candidates. */
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var keyboard: KeyboardView
    private lateinit var candRow: BarRows
    private lateinit var candScroll: SwipeHorizontalScrollView
    private lateinit var log: CommitLog
    private lateinit var expandButton: TextView
    private var showExpandButton = true
    private lateinit var panel: SwipeScrollView
    private lateinit var flow: FlowLayout
    private var expanded = false

    private var mode = Mode.KANA
    private var romajiMode = false
    private val reading = StringBuilder()
    private var candidates: List<Candidate> = emptyList()
    /**
     * The reading [candidates] were converted for. The bar keeps the last list until the worker sends the next one, so
     * right after ⌫ (かんじ → かん) it still offers 漢字: picking that would cut past the reading (a crash), and
     * はし's 箸 would be committed and learnt for ばし. See [candidatesFit].
     */
    private var candidatesFor = ""
    /** [candidates] were converted for the reading as it is now (not a list kept from before the last edit). */
    private fun candidatesFit() = candidatesFor == reading.toString()
    /** Romaji: the trailing n becomes ん; a list that fitted still does (a trailing n is converted as ん). */
    private fun finalizeTrailingN(): Boolean {
        val fit = candidatesFit()
        if (!Romaji.finalizeTrailingN(reading)) return false
        if (fit) candidatesFor = reading.toString()
        return true
    }
    private var selected = -1
    @Volatile private var seq = 0
    /** User-chosen length of the first segment (◀▶ while converting); 0 = automatic. */
    private var themeKey = ""
    private val barViews = ArrayList<TextView>()
    private var lastRendered: List<Candidate>? = null
    /** Which ranking produced the shown candidates (logged with each commit). */
    private var candidatesEngine = "ngram"
    private var privateField = false

    /** Learning from commits and taking it back (CommitLearner). */
    private val learner = CommitLearner(object : CommitLearner.Host {
        override val context: Context get() = applicationContext
        override val io get() = this@FlickIMEService.io
        override val inputConnection get() = currentInputConnection
        override val isPrivate get() = privateField
        override val appPackage get() = currentInputEditorInfo?.packageName ?: ""
        // correction / retype lines: which version wrote them, like every other line
        override fun log(ev: JSONObject) {
            if (!ev.has("version")) ev.put("version", BuildConfig.VERSION_NAME)
            io.execute { this@FlickIMEService.log.append(ev) }
        }
        override val compositionContext get() = this@FlickIMEService.compositionContext
    })

    /** The English keyboard's word suggestions and glide typing (EnglishTyping). */
    private val english = EnglishTyping(object : EnglishTyping.Host {
        override val context: Context get() = applicationContext
        override val worker get() = this@FlickIMEService.worker
        override val io get() = this@FlickIMEService.io
        override val main get() = this@FlickIMEService.main
        override val inputConnection get() = currentInputConnection
        override val isPrivate get() = privateField
        override val alphaMode get() = mode == Mode.ALPHA
        override val composing get() = reading.isNotEmpty()
        override val glideCaps get() = keyboard.glideCaps
        override val candidates get() = this@FlickIMEService.candidates
        override fun showCandidates(list: List<Candidate>, selected: Int) {
            this@FlickIMEService.candidates = list; this@FlickIMEService.selected = selected; renderCandidates()
        }
        override fun sendDelete() = sendKey(KeyEvent.KEYCODE_DEL)
    })

    private val dp get() = resources.displayMetrics.density
    private val night get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private lateinit var theme: Theme

    // ---- clipboard ----
    private val clipHistory = ClipboardHistory(this, io, main) { if (::clipChip.isInitialized) { updateBarButtons(); if (clipOpen) renderClips() } }
    private lateinit var clipButton: TextView
    private lateinit var floatButton: TextView
    private lateinit var snippetButton: TextView

    /** 👎 reports (BadReportFlow). */
    private val badReports = BadReportFlow(object : BadReportFlow.Host {
        override val context: Context get() = applicationContext
        override val io get() = this@FlickIMEService.io
        override val inputConnection get() = currentInputConnection
        override val isPrivate get() = privateField
        override val appPackage get() = currentInputEditorInfo?.packageName ?: ""
        override fun log(ev: JSONObject) { io.execute { this@FlickIMEService.log.append(ev) } }
        override fun notice(text: String) = this@FlickIMEService.notice(text)
        override fun updateBarButtons() = this@FlickIMEService.updateBarButtons()
        override fun commitComposition() = this@FlickIMEService.commitComposition()
    })

    /** Absolute position of the start of the composition (or of the cursor when idle). */
    private fun compositionStart(): Int {
        if (composeStart >= 0) return composeStart
        val et = currentInputConnection?.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0) ?: return -1
        if (et.selectionStart < 0) return -1
        return et.startOffset + et.selectionStart - (if (reading.isNotEmpty()) shownCaret else 0)
    }

    private fun onBadButton() {
        if (badReports.active) { badReports.finish(confirmed = true); return }
        if (reading.isEmpty() || candidates.isEmpty()) return
        if (!Prefs.loggingEnabled(this)) {
            notice("設定でログをオンにすると記録できます"); return
        }
        badReports.start(reading.toString(), compositionContext, candidates.take(8).map { it.surface }, candidatesEngine, compositionStart())
        updateBarButtons()
        notice("正しい形で入力して、最後にチェックのキーを押してください")
    }

    private lateinit var snippetPanel: ScrollView
    private lateinit var snippetList: LinearLayout
    private var snippetOpen = false
    private lateinit var clipChip: TextView
    private lateinit var clipPanel: ScrollView
    private lateinit var clipList: LinearLayout
    private var clipOpen = false
    private lateinit var emojiPanel: EmojiPanel
    private var emojiOpen = false
    private val emojiCategories by lazy {
        assets.open("emoji_panel.tsv").bufferedReader().readLines().filter { it.isNotBlank() }.map { line ->
            val p = line.split('\t'); p[0] to p.drop(1).filter { drawable(it) }
        }
    }

    // emoji newer than this phone's font come out as a box: leave them out (panel and candidates)
    private val glyphPaint = android.graphics.Paint()
    private val glyphOk = HashMap<String, Boolean>()
    @Synchronized private fun drawable(s: String): Boolean = glyphOk.getOrPut(s) { runCatching { glyphPaint.hasGlyph(s) }.getOrDefault(true) }
    private fun isEmojiLike(s: String) = s.isNotEmpty() && s.codePointAt(0).let { it >= 0x2190 && Character.getType(it) == Character.OTHER_SYMBOL.toInt() }

    private val landscape get() =
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    /** Candidate rows (setting, portrait docked only; landscape and floating keep one). */
    private fun barRows() = if (landscape || Prefs.floating(this)) 1 else Prefs.barRows(this)
    private fun barHeightDp() = if (landscape) 36f else barRows().let { if (it == 1) 44f else 36f * it }

    /** Keep the app visible in landscape instead of switching to the full-screen text box. */
    override fun onEvaluateFullscreenMode(): Boolean = false

    /** Height of the current key layout; overlay panels are sized to exactly this. */
    private fun keyboardHeightPx(): Int = keyboard.height.takeIf { it > 0 }
        ?: (keyboard.layout.rows * keyboard.layout.rowHeightDp * (if (landscape) 0.7f else 1f) * dp).toInt()

    private fun fitToKeyboard(v: View) {
        val h = keyboardHeightPx()
        if (v.layoutParams.height != h) { v.layoutParams = v.layoutParams.apply { height = h } }
    }

    private fun showEmoji(on: Boolean) {
        emojiOpen = on
        if (on) fitToKeyboard(emojiPanel)
        if (on) {
            expand(false); if (clipOpen) showClips(false)
            if (snippetOpen) { snippetOpen = false; snippetPanel.visibility = View.GONE; snippetButton.lineIcon(LineIcons.I.NOTE) }
            emojiPanel.show()
        }
        emojiPanel.visibility = if (on) View.VISIBLE else View.GONE
        keyboard.visibility = if (on || expanded || clipOpen) View.INVISIBLE else View.VISIBLE
    }
    private fun updateBarButtons() {
        // the next words after a commit share the idle bar with its buttons
        val idle = reading.isEmpty() && (candidates.isEmpty() || nextWordsShown)
        clipButton.visibility = if (idle) View.VISIBLE else View.GONE
        floatButton.visibility = if (idle) View.VISIBLE else View.GONE
        snippetButton.visibility = if (idle) View.VISIBLE else View.GONE
        // 👎 only while converting, and only with the log on (it is a report for later tuning)
        if (::keyboard.isInitialized) {
            // the ⚙ key: 👎 while converting (log on), ✓ while a report is open
            keyboard.reportKey = Prefs.loggingEnabled(this)
            keyboard.reporting = badReports.active
        }
        val recent = clipHistory.recent()
        val showChip = idle && recent != null && !nextWordsShown
        clipChip.visibility = if (showChip) View.VISIBLE else View.GONE
        if (showChip) clipChip.text = recent!!.text.replace('\n', ' ').take(30)
    }

    /** The bar shows the words that came next before ([Converter.nextWords]), nothing typed yet. */
    private val nextWordsShown get() =
        reading.isEmpty() && candidates.firstOrNull()?.source == Candidate.Source.NEXT_WORD
    /** When the commit they follow was made (its own cursor echo must not take them away). */
    private var nextWordsAt = 0L

    /**
     * Right after a commit: the words that came after [ctx]'s last word before, in the empty bar. [forUrl]: [ctx] ends
     * with a post's link on X ([Converter.urlNextWord]): shown in English mode too, and over a fresh clip's chip.
     */
    private fun showNextWords(ctx: String, forUrl: Boolean = false) {
        if (privateField || romajiMode || !forUrl && mode != Mode.KANA || !Prefs.nextWordPrediction(this)) return
        // a fresh clip's chip, or a panel over the keyboard, comes first
        if (clipOpen || snippetOpen || emojiOpen || !forUrl && clipHistory.recent() != null) return
        val my = seq
        nextWordsAt = android.os.SystemClock.uptimeMillis()
        val filter = if (Prefs.nextWordParticles(this)) 0 else 1
        worker.execute {
            if (my != seq) return@execute
            val list = runCatching {
                Engine.get(applicationContext).also { c -> if (c.config.nextWordFilter != filter) c.updateConfig { it.copy(nextWordFilter = filter) } }.nextWords(ctx)
            }.getOrDefault(emptyList())
            if (list.isEmpty()) return@execute
            main.post {
                if (my != seq || reading.isNotEmpty() || candidates.isNotEmpty() || clipOpen || snippetOpen || emojiOpen) return@post
                candidates = list
                candidatesEngine = "next"
                renderCandidates()
            }
        }
    }

    /** Anything but tapping one of them: the next words go away. */
    private fun clearNextWords() {
        if (!nextWordsShown) return
        bumpSeq()
        candidates = emptyList()
        renderCandidates()
    }

    private fun pasteClip(stored: String) {
        if (reading.isNotEmpty()) commitCurrent()
        flushEditRuns()
        val ic = currentInputConnection ?: return
        clipHistory.paste(stored, ic)
        showClips(false)
        updateBarButtons()
        urlContext()?.let { showNextWords(it, forUrl = true) }
    }

    /** The text before the cursor when it ends with a post's link on X ([Converter.urlNextWord]), else null. */
    private fun urlContext(): String? {
        if (privateField || reading.isNotEmpty()) return null
        return currentInputConnection?.getTextBeforeCursor(URL_CONTEXT, 0)?.toString()?.takeIf { Converter.urlNextWord(it) != null }
    }

    private fun showSnippets(on: Boolean) {
        snippetOpen = on
        if (on) {
            fitToKeyboard(snippetPanel)
            expand(false)
            if (clipOpen) showClips(false)
            if (::emojiPanel.isInitialized && emojiOpen) { emojiOpen = false; emojiPanel.visibility = View.GONE }
            renderSnippets(SnippetStore.load(this))
        }
        snippetPanel.visibility = if (on) View.VISIBLE else View.GONE
        keyboard.visibility = if (on || expanded || clipOpen) View.INVISIBLE else View.VISIBLE
        snippetButton.lineIcon(if (on) LineIcons.I.KEYBOARD else LineIcons.I.NOTE)
    }

    private fun renderSnippets(items: List<String>) {
        snippetList.removeAllViews()
        val pad = (12 * dp).toInt()
        if (items.isEmpty()) {
            snippetList.addView(TextView(this).apply {
                text = "定型文はまだありません。設定画面の「定型文」から登録できます。"; setTextColor(fgColor()); setPadding(pad, pad, pad, pad)
            })
            return
        }
        for (item in items) {
            snippetList.addView(TextView(this).apply {
                text = item; maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setTextColor(fgColor())
                setPadding(pad, pad, pad, pad)
                if (theme.glass) background = theme.pillDrawable(14f)
                else setBackgroundColor(Color.argb(if (night) 40 else 120, 255, 255, 255))
                setOnClickListener {
                    if (reading.isNotEmpty()) commitCurrent()
                    flushEditRuns()
                    currentInputConnection?.commitText(item, 1)
                    showSnippets(false)
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins((6 * dp).toInt(), (3 * dp).toInt(), (6 * dp).toInt(), (3 * dp).toInt())
            })
        }
    }

    private fun showClips(on: Boolean) {
        clipOpen = on
        if (on && ::snippetPanel.isInitialized && snippetOpen) { snippetOpen = false; snippetPanel.visibility = View.GONE; snippetButton.lineIcon(LineIcons.I.NOTE) }
        if (on) fitToKeyboard(clipPanel)
        if (on) { expand(false); if (::emojiPanel.isInitialized && emojiOpen) { emojiOpen = false; emojiPanel.visibility = View.GONE } }
        clipPanel.visibility = if (on) View.VISIBLE else View.GONE
        keyboard.visibility = if (on || expanded) View.INVISIBLE else View.VISIBLE
        clipButton.lineIcon(if (on) LineIcons.I.KEYBOARD else LineIcons.I.CLIPBOARD)
        if (on) renderClips()
    }

    private fun renderClips() {
        clipList.removeAllViews()
        val pad = (12 * dp).toInt()
        if (clipHistory.clips.isEmpty()) {
            clipList.addView(TextView(this).apply {
                text = "コピーしたテキストがここに表示されます"; setTextColor(fgColor()); setPadding(pad, pad, pad, pad)
            })
            return
        }
        // newest copies on top, pinned items at the bottom (at the author's request)
        val sorted = clipHistory.clips.sortedWith(compareBy<ClipItem> { it.pinned }.thenByDescending { it.time })
        for (item in sorted) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                if (theme.glass) background = theme.pillDrawable(14f)
                else setBackgroundColor(Color.argb(if (night) 40 else 120, 255, 255, 255))
            }
            val tv = TextView(this).apply {
                text = if (item.text.length > 300) item.text.take(300) + "…（${item.text.length}文字）" else item.text
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setTextColor(fgColor())
                setPadding(pad, pad, pad, pad)
                setOnClickListener { pasteClip(item.text) }
            }
            fun icon(i: LineIcons.I, desc: String, onClick: () -> Unit) = TextView(this).apply {
                lineIcon(i, 20f); contentDescription = desc
                setOnClickListener { onClick() }
            }
            row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(icon(if (item.pinned) LineIcons.I.PINNED else LineIcons.I.PIN, if (item.pinned) "固定を外す" else "固定") {
                clipHistory.togglePin(item.text); renderClips()
            }, LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt()))
            row.addView(icon(LineIcons.I.CLOSE, "削除") {
                clipHistory.remove(item.text); renderClips(); updateBarButtons()
            }, LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt()))
            clipList.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins((6 * dp).toInt(), (3 * dp).toInt(), (6 * dp).toInt(), (3 * dp).toInt())
            })
        }
    }

    // ---- zenz: re-rank after a short pause in typing ----
    private val zenzWorker = Executors.newSingleThreadExecutor()
    /** Text before the composition (zenz uses it as left context). */
    private var compositionContext = ""

    private fun captureContext() {
        compositionContext = currentInputConnection?.getTextBeforeCursor(40, 0)?.toString().orEmpty()
    }

    private var crossWindowBlurEnabled = false
    private var blurListener: java.util.function.Consumer<Boolean>? = null
    private var padParams: PadParams = PadParams()

    private val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when {
            key == null || key.startsWith("pad_") -> {
                padParams = Prefs.padParams(this)
                if (::keyboard.isInitialized) keyboard.padParams = padParams
                if (!floating) {
                    val pad = bottomStripPx(navInset)
                    inputRoot?.let { r ->
                        if (r.paddingBottom != pad) {
                            r.setPadding(0, 0, 0, pad)
                            r.requestLayout()
                            r.invalidate()
                        }
                    }
                }
                window?.window?.decorView?.requestLayout()
            }
            key == "flick_dp" -> if (::keyboard.isInitialized) keyboard.flickThresholdDp = Prefs.flickThresholdDp(this).toFloat()
            key == "romaji_input" -> {
                romajiMode = Prefs.romajiInput(this)
                if (::keyboard.isInitialized) applyMode()
            }
            key == "live_conversion" -> liveMode = Prefs.liveConversion(this)
        }
    }

    override fun onCreate() {
        super.onCreate()
        padParams = Prefs.padParams(this)
        Prefs.prefs(this).registerOnSharedPreferenceChangeListener(prefListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
            crossWindowBlurEnabled = wm.isCrossWindowBlurEnabled
            val listener = java.util.function.Consumer<Boolean> { enabled ->
                crossWindowBlurEnabled = enabled
                if (::theme.isInitialized) applyWindowBackdrop(window?.window)
            }
            blurListener = listener
            wm.addCrossWindowBlurEnabledListener(mainExecutor, listener)
        }
        // decode the background picture before the first show needs it
        worker.execute { runCatching { if (Prefs.glassTheme(applicationContext) && !Prefs.glassTransparent(applicationContext)) BackgroundImage.load(applicationContext) } }
        if (Prefs.zenzEnabled(this)) zenzWorker.execute { Engine.loadZenz(applicationContext) }
        clipHistory.start()
        log = CommitLog(this)
        worker.execute {
            runCatching { Engine.get(applicationContext); dev.flickime.engine.JaNumbers.small.size }
            scheduleHistoryCleanup()
        }
        // pre-warm English glide dictionary and emoji glyph filtering off the conversion worker
        io.execute { runCatching { Engine.glide(applicationContext) }; runCatching { emojiCategories } }
    }

    /**
     * Once (and again whenever the history comes from a version before 1.55), on [io] once the converter is loaded:
     * takes the particle-ending phrases older versions learned from whole sentences out of the predictions
     * ([dev.flickime.engine.HistoryCleanup]; history.bin.bak first; conversions keep them).
     */
    private fun scheduleHistoryCleanup() {
        val ctx = applicationContext
        val conv = Engine.converter ?: return
        val done = Prefs.historyParticleCleanupDone(ctx) && !conv.history.annexMigrated
        if (done) return
        io.execute {
            runCatching {
                dev.flickime.engine.HistoryCleanup.runOnce(
                    conv, HistoryStore.f(ctx), HistoryStore.backup(ctx), done = false,
                    save = { HistoryStore.save(ctx, it) }, markDone = { Prefs.setHistoryParticleCleanupDone(ctx) },
                )
            }
        }
    }

    // ---- floating keyboard (Gboard-style) ----
    private var floating = false
    private var floatContainer: FrameLayout? = null
    private var floatCard: View? = null
    private var originalWindowBg: android.graphics.drawable.Drawable? = null
    private var savedOriginalBg = false

    private fun isLiveTransparentGlass(): Boolean =
        ::theme.isInitialized && !floating && theme.glass && theme.transparent

    private fun applyWindowBackdrop(w: android.view.Window?) {
        if (w == null) return
        if (!savedOriginalBg) {
            originalWindowBg = w.decorView.background
            savedOriginalBg = true
        }
        if (floating) {
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) w.setBackgroundBlurRadius(0)
            return
        }
        if (isLiveTransparentGlass()) {
            w.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.findViewById<View>(android.R.id.inputArea)?.background = null
            @Suppress("DEPRECATION")
            w.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) w.isNavigationBarContrastEnforced = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                w.insetsController?.setSystemBarsAppearance(
                    if (theme.darkGlass) 0 else android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                )
            }
            val blurPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && crossWindowBlurEnabled) {
                (28f * dp * theme.params.blur / 100f).toInt().coerceIn(0, 180)
            } else 0
            w.setBackgroundDrawable(LiquidGlassPanelDrawable(theme.darkGlass, dp, theme.params, blurActive = blurPx > 0, allCorners = false))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) w.setBackgroundBlurRadius(blurPx)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) w.setBackgroundBlurRadius(0)
        if (savedOriginalBg) w.setBackgroundDrawable(originalWindowBg)
    }

    override fun onCreateInputView(): View {
        floating = Prefs.floating(this)
        val kb = buildKeyboard()
        val w = window.window
        applyWindowBackdrop(w)
        if (!floating) {
            floatContainer = null; floatCard = null
            return kb
        }
        val screenH = if (Build.VERSION.SDK_INT >= 30)
            (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).currentWindowMetrics.bounds.height()
        else resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels
        val container = object : FrameLayout(this) {
            override fun onMeasure(wSpec: Int, hSpec: Int) {
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(screenH, MeasureSpec.EXACTLY))
            }
        }
        // the card keeps the docked portrait keyboard's proportions; its size is a scale of the portrait width
        val portraitW = minOf(screenW, screenH).toFloat()
        val maxScale = minOf(screenW / portraitW, 1.0f)
        fun clampScale(v: Float) = v.coerceIn(0.45f, maxScale)
        var scale = clampScale(Prefs.floatScale(this).takeIf { it > 0f } ?: if (landscape) 0.6f else 0.82f)
        keyboard.floatScale = scale
        val cardW = (portraitW * scale).toInt()
        val cardRadius = (if (theme.glass && theme.transparent) 22f else 18f) * dp
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 12 * dp
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, cardRadius)
            }
            clipToOutline = true
            background = kb.background
        }
        // drag handle with a button to dock the keyboard again
        val handle = FrameLayout(this)
        val grip = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 3 * dp; setColor(Color.argb(140, Color.red(theme.text), Color.green(theme.text), Color.blue(theme.text)))
            }
        }
        handle.addView(grip, FrameLayout.LayoutParams((48 * dp).toInt(), (5 * dp).toInt(), Gravity.CENTER))
        handle.addView(TextView(this).apply {
            lineIcon(LineIcons.I.DOCK, 18f)
            contentDescription = "固定に戻す"
            setOnClickListener { setFloating(false) }
        }, FrameLayout.LayoutParams((44 * dp).toInt(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END).apply { marginEnd = (34 * dp).toInt() })
        // corner grips: drag to resize (the opposite bottom corner stays put)
        fun grip(left: Boolean) = TextView(this).apply {
            lineIcon(if (left) LineIcons.I.GRIP_L else LineIcons.I.GRIP_R, 18f)
            contentDescription = "サイズ変更"
        }
        val gripL = grip(true); val gripR = grip(false)
        handle.addView(gripL, FrameLayout.LayoutParams((34 * dp).toInt(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        handle.addView(gripR, FrameLayout.LayoutParams((34 * dp).toInt(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END))
        card.addView(handle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (22 * dp).toInt()))
        kb.background = null
        card.addView(kb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        container.addView(card, FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT))

        fun clampAndPlace(x: Float, y: Float) {
            val maxX = (container.width - card.width).coerceAtLeast(0).toFloat()
            val maxY = (container.height - card.height).coerceAtLeast(0).toFloat()
            card.translationX = x.coerceIn(0f, maxX); card.translationY = y.coerceIn(0f, maxY)
        }
        // while resizing: the edge that stays put (left or right x, bottom y)
        var anchor: Triple<Boolean, Float, Float>? = null
        var placed = false
        card.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val a = anchor
            if (a != null) {
                val (keepRight, ax, bottom) = a
                clampAndPlace(if (keepRight) ax - card.width else ax, bottom - card.height)
            } else if (!placed) {
                val (px, py) = Prefs.floatPos(this)
                clampAndPlace(if (px < 0) (container.width - card.width) / 2f else px, if (py < 0) container.height - card.height - 80 * dp else py)
                placed = true
            } else clampAndPlace(card.translationX, card.translationY)
        }
        for ((g, keepRight) in listOf(gripL to true, gripR to false)) {
            var startX = 0f; var startScale = 0f
            g.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = e.rawX; startScale = scale
                        anchor = Triple(keepRight, if (keepRight) card.translationX + card.width else card.translationX, card.translationY + card.height)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - startX) * (if (keepRight) -1 else 1)
                        val ns = clampScale(startScale + dx / portraitW)
                        // never taller than most of the screen
                        if (ns != scale && (card.height + (ns - scale) * keyboard.height / scale) < container.height * 0.9f) {
                            scale = ns
                            keyboard.floatScale = ns
                            card.layoutParams = card.layoutParams.apply { width = (portraitW * ns).toInt() }
                            window.window?.decorView?.requestLayout()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        anchor = null
                        Prefs.setFloatScale(this, scale)
                        Prefs.setFloatPos(this, card.translationX, card.translationY)
                    }
                }
                true
            }
        }
        var lastX = 0f; var lastY = 0f
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = e.rawX; lastY = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    clampAndPlace(card.translationX + e.rawX - lastX, card.translationY + e.rawY - lastY)
                    lastX = e.rawX; lastY = e.rawY
                    window.window?.decorView?.requestLayout() // refresh the touchable region
                }
                MotionEvent.ACTION_UP -> Prefs.setFloatPos(this, card.translationX, card.translationY)
            }
            true
        }
        floatContainer = container; floatCard = card
        return container
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val container = floatContainer ?: return
        val card = floatCard ?: return
        if (!floating || !container.isShown) return
        // the app is not resized; only the floating card receives touches
        val h = container.height
        outInsets.contentTopInsets = h
        outInsets.visibleTopInsets = h
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        val x = card.translationX.toInt(); val y = card.translationY.toInt()
        outInsets.touchableRegion.set(x, y, x + card.width, y + card.height)
    }

    private fun setFloating(on: Boolean) {
        commitComposition()
        Prefs.setFloating(this, on)
        setInputView(onCreateInputView())
    }

    private fun buildKeyboard(): LinearLayout {
        theme = Theme.of(this)
        themeKey = Prefs.themeKey(this)
        romajiMode = Prefs.romajiInput(this)
        padParams = Prefs.padParams(this)
        barViews.clear()
        // the empty strip below the keys (over the navigation bar): sliding along it moves the cursor
        // paints are reused every frame so dispatchDraw below never allocates
        val stripBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stripChevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.5f * dp
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        var stripAnchorX = Float.NaN
        var stripAnchorY = Float.NaN
        var stripActive = false
        var stripSlid = false
        var stripAxis = 0
        var stripLastTime = 0L
        val stripSliderX = CursorSlider(baseStepDp = 12f)
        val stripSliderY = CursorSlider(baseStepDp = 24f, minGain = 0.75f, maxGain = 2.0f)
        val root = object : LinearLayout(this) {
            init { orientation = LinearLayout.VERTICAL }
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                super.dispatchDraw(canvas)
                if (!floating && paddingBottom > 0) {
                    val alpha = if (stripActive) 195 else 95
                    val col = Color.argb(alpha, Color.red(theme.text), Color.green(theme.text), Color.blue(theme.text))
                    stripBarPaint.color = col
                    stripChevronPaint.color = col
                    val cx = width / 2f
                    // upper-middle of the strip: clears the system gesture pill and is centered on what is left
                    val cy = height - paddingBottom * 0.62f
                    val bw = 36f * dp; val bh = 1.6f * dp
                    canvas.drawRoundRect(cx - bw, cy - bh, cx + bw, cy + bh, bh, bh, stripBarPaint)
                    // ‹ › : slide left / right
                    canvas.drawLine(cx - 46.0f * dp, cy - 3.6f * dp, cx - 50.0f * dp, cy, stripChevronPaint)
                    canvas.drawLine(cx - 50.0f * dp, cy, cx - 46.0f * dp, cy + 3.6f * dp, stripChevronPaint)
                    canvas.drawLine(cx + 46.0f * dp, cy - 3.6f * dp, cx + 50.0f * dp, cy, stripChevronPaint)
                    canvas.drawLine(cx + 50.0f * dp, cy, cx + 46.0f * dp, cy + 3.6f * dp, stripChevronPaint)
                    if (paddingBottom >= 24 * dp) {
                        // ⌃ ⌄ : slide up / down (only when the strip is tall enough to tell them apart)
                        canvas.drawLine(cx - 3.6f * dp, cy - 6.0f * dp, cx, cy - 8.5f * dp, stripChevronPaint)
                        canvas.drawLine(cx, cy - 8.5f * dp, cx + 3.6f * dp, cy - 6.0f * dp, stripChevronPaint)
                        canvas.drawLine(cx - 3.6f * dp, cy + 6.0f * dp, cx, cy + 8.5f * dp, stripChevronPaint)
                        canvas.drawLine(cx, cy + 8.5f * dp, cx + 3.6f * dp, cy + 6.0f * dp, stripChevronPaint)
                    }
                }
            }
        }
        inputRoot = root
        root.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    if (!floating && v.paddingBottom > 0 && e.y >= v.height - v.paddingBottom) {
                        stripAnchorX = e.x; stripAnchorY = e.y; stripLastTime = e.eventTime
                        stripActive = true; stripSlid = false; stripAxis = 0
                        stripSliderX.reset(e.x / dp, e.eventTime); stripSliderY.reset(e.y / dp, e.eventTime)
                        v.invalidate(); true
                    } else false
                MotionEvent.ACTION_MOVE -> if (!stripActive) false else {
                    val evTime = e.eventTime
                    val dx = e.x - stripAnchorX; val dy = e.y - stripAnchorY
                    if (stripAxis == 0) {
                        if (kotlin.math.abs(dx) >= 10 * dp && kotlin.math.abs(dx) >= kotlin.math.abs(dy) * 0.7f) {
                            stripAxis = 1; stripSlid = true; onCursorSlide(true)
                            stripSliderX.reset(stripAnchorX / dp, stripLastTime)
                        } else if (kotlin.math.abs(dy) >= 20 * dp && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                            stripAxis = 2
                            stripSliderY.reset(stripAnchorY / dp, stripLastTime)
                        }
                    } else if (stripAxis == 1 && kotlin.math.abs(dy) >= 26 * dp && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.4f) {
                        stripAxis = 2; stripSliderY.reset(stripAnchorY / dp, stripLastTime)
                    } else if (stripAxis == 2 && kotlin.math.abs(dx) >= 14 * dp && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.2f) {
                        stripAxis = 1; if (!stripSlid) { stripSlid = true; onCursorSlide(true) }
                        stripSliderX.reset(stripAnchorX / dp, stripLastTime)
                    }
                    when (stripAxis) {
                        1 -> {
                            val steps = stripSliderX.update(e.x / dp, evTime)
                            if (steps != 0) {
                                val act = if (steps > 0) Action.CursorRight else Action.CursorLeft
                                repeat(kotlin.math.abs(steps)) { onAction(act) }
                                v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                stripAnchorX = e.x; stripAnchorY = e.y
                            }
                        }
                        2 -> {
                            val steps = stripSliderY.update(e.y / dp, evTime)
                            if (steps != 0) {
                                val act = if (steps > 0) Action.CursorDown else Action.CursorUp
                                repeat(kotlin.math.abs(steps)) { onAction(act) }
                                v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                stripAnchorX = e.x; stripAnchorY = e.y
                            }
                        }
                    }
                    stripLastTime = evTime
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val was = stripActive; stripActive = false; stripAxis = 0; stripAnchorX = Float.NaN; stripAnchorY = Float.NaN
                    if (stripSlid) { stripSlid = false; onCursorSlide(false) }
                    if (was) v.invalidate()
                    was
                }
                else -> stripActive
            }
        }
        val bgImage = if (theme.glass && !theme.transparent) BackgroundImage.load(this) else null
        if (theme.glass && theme.transparent) {
            root.background = if (floating) {
                LiquidGlassPanelDrawable(theme.darkGlass, dp, theme.params, blurActive = false, allCorners = true)
            } else null
        } else if (bgImage != null) {
            root.background = opaque(GlassBackdrop(theme.darkGlass, translucent = false, image = bgImage, params = theme.params))
        } else if (theme.glass) {
            // opaque backdrop: the app behind the keyboard must not show through
            root.background = opaque(GlassBackdrop(theme.darkGlass, translucent = false, params = theme.params))
        } else {
            root.setBackgroundColor(theme.background)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            if (theme.glass) setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        candRow = BarRows(this).apply {
            rows = barRows()
            // after each layout the bar's positions are real: what is on screen now (pred_seen_len)
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> noteSeenOnScreen() }
        }
        candScroll = SwipeHorizontalScrollView(this).apply {
            suppress = { bin.dragging != null }
            // several rows wrap at the bar's width instead of scrolling
            isFillViewport = candRow.rows > 1
            isHorizontalScrollBarEnabled = false
            addView(candRow)
            onSwipeUp = { if (candidates.isNotEmpty()) { expand(true); true } else false }
            onSwipeDown = { if (expanded) { expand(false); true } else false }
        }
        clipButton = TextView(this).apply {
            lineIcon(LineIcons.I.CLIPBOARD)
            contentDescription = "コピー履歴"
            setOnClickListener { showClips(!clipOpen) }
        }
        bar.addView(clipButton, LinearLayout.LayoutParams((48 * dp).toInt(), LinearLayout.LayoutParams.MATCH_PARENT))
        floatButton = TextView(this).apply {
            lineIcon(if (floating) LineIcons.I.DOCK else LineIcons.I.FLOAT)
            contentDescription = if (floating) "固定に戻す" else "フローティング"
            setOnClickListener { setFloating(!floating) }
        }
        bar.addView(floatButton, LinearLayout.LayoutParams((44 * dp).toInt(), LinearLayout.LayoutParams.MATCH_PARENT))
        snippetButton = TextView(this).apply {
            lineIcon(LineIcons.I.NOTE)
            contentDescription = "定型文"
            // one registered text, typed straight away (set it in the settings screen)
            setOnClickListener {
                val t = SnippetStore.load(this@FlickIMEService).firstOrNull()
                if (t.isNullOrEmpty()) notice("設定画面の「定型文」で登録してください")
                else { if (reading.isNotEmpty()) commitCurrent(); flushEditRuns(); currentInputConnection?.commitText(t, 1) }
            }
        }
        bar.addView(snippetButton, LinearLayout.LayoutParams((44 * dp).toInt(), LinearLayout.LayoutParams.MATCH_PARENT))
        clipChip = TextView(this).apply {
            gravity = Gravity.CENTER_VERTICAL; isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setTextColor(fgColor())
            setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
            val ic = IconDrawable(LineIcons.I.CLIPBOARD, fgColor(), 16 * dp).apply { setBounds(0, 0, (16 * dp).toInt(), (16 * dp).toInt()) }
            setCompoundDrawablesRelative(ic, null, null, null); compoundDrawablePadding = (6 * dp).toInt()
            if (theme.glass) background = theme.pillDrawable(14f) else setBackgroundColor(theme.selectedBg)
            visibility = View.GONE
            setOnClickListener { clipHistory.clips.firstOrNull()?.let { pasteClip(it.text) } }
        }
        bar.addView(clipChip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(0, (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
        })
        bar.addView(candScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        // messages and confirmations shown in place of the candidates (a toast from the keyboard may not show at all)
        noticeText = TextView(this).apply {
            gravity = Gravity.CENTER_VERTICAL; isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setTextColor(fgColor())
            setPadding((12 * dp).toInt(), 0, (8 * dp).toInt(), 0)
        }
        noticeAction = TextView(this).apply {
            gravity = Gravity.CENTER; setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setTextColor(fgColor())
            setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), 0)
            if (theme.glass) background = theme.pillDrawable(12f) else setBackgroundColor(theme.selectedBg)
        }
        val noticeClose = TextView(this).apply {
            lineIcon(LineIcons.I.CLOSE, 18f); contentDescription = "閉じる"
            setOnClickListener { notice(null) }
        }
        noticeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            addView(noticeText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            addView(noticeAction, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT).apply {
                setMargins(0, (6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
            })
            addView(noticeClose, LinearLayout.LayoutParams((40 * dp).toInt(), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        bar.addView(noticeRow, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        expandButton = TextView(this).apply {
            lineIcon(LineIcons.I.EXPAND); contentDescription = "候補一覧"
            visibility = View.INVISIBLE
            setOnClickListener { expand(!expanded) }
        }
        bar.addView(expandButton, LinearLayout.LayoutParams((48 * dp).toInt(), LinearLayout.LayoutParams.MATCH_PARENT))
        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (barHeightDp() * dp).toInt()))

        val body = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        root.clipChildren = false; root.clipToPadding = false
        keyboard = KeyboardView(this, this, theme).apply {
            topHeadroom = barHeightDp() * dp
            flickThresholdDp = Prefs.flickThresholdDp(this@FlickIMEService).toFloat()
            padParams = this@FlickIMEService.padParams
        }
        body.addView(keyboard)
        flow = FlowLayout(this).apply { rowHeight = (48 * dp).toInt() }
        if (theme.glass) flow.setBackgroundColor(theme.panelOverlayColor())
        panel = SwipeScrollView(this).apply {
            suppress = { bin.dragging != null }
            addView(flow)
            visibility = View.GONE
            // pulling down while already at the top closes the panel; otherwise it just scrolls
            onSwipeDown = { if (scrollY == 0) { expand(false); true } else false }
        }
        body.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (4 * 56 * dp).toInt()))
        clipList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt()) }
        clipPanel = ScrollView(this).apply { addView(clipList); visibility = View.GONE }
        body.addView(clipPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (4 * 58 * dp).toInt()))
        clipOpen = false
        snippetList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt()) }
        snippetPanel = ScrollView(this).apply { addView(snippetList); visibility = View.GONE }
        body.addView(snippetPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (4 * 58 * dp).toInt()))
        snippetOpen = false
        emojiPanel = EmojiPanel(this, theme, { emojiCategories },
            onPick = { e -> flushEditRuns(); currentInputConnection?.commitText(e, 1) },
            onBack = { showEmoji(false) },
            onSpace = { flushEditRuns(); currentInputConnection?.commitText(" ", 1) },
            onDelete = { sendKey(KeyEvent.KEYCODE_DEL) },
        ).apply { visibility = View.GONE }
        body.addView(emojiPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (4 * 58 * dp).toInt()))
        emojiOpen = false
        root.addView(body)
        // Gboard-style removal: long-press a candidate, drag it onto the bin
        bin.attach(this, body, theme, fgColor())
        // Android 15 draws the IME edge-to-edge: keep keys above the navigation bar
        // (the strip with the system ∨ / 🌐 buttons), the way Gboard does.
        root.setOnApplyWindowInsetsListener { _, insets -> applyNavInset(insets); insets }
        // the first frame already sits above the navigation bar: use the height seen last time instead of
        // waiting for the insets (they come a few frames after the window shows)
        if (!floating) {
            val known = navInset.takeIf { it > 0 } ?: Prefs.navInset(this, landscape).takeIf { it >= 0 } ?: systemNavBarHeight()
            if (known > 0) navInset = known
            val pad = bottomStripPx(known.coerceAtLeast(0))
            if (pad > 0) root.setPadding(0, 0, 0, pad)
        }
        root.requestApplyInsets()
        applyMode()
        return root
    }

    private fun fgColor() = theme.text

    /** Shows line icon [i] in this button instead of text (the UI uses no emoji for its icons). */
    private fun TextView.lineIcon(i: LineIcons.I, sizeDp: Float = 22f) {
        text = ""
        foreground = IconDrawable(i, fgColor(), sizeDp * dp)
    }

    /** Solid colour under the glass so nothing behind the keyboard window can ever show through. */
    private fun opaque(d: android.graphics.drawable.Drawable) = android.graphics.drawable.LayerDrawable(arrayOf(
        android.graphics.drawable.ColorDrawable(if (theme.darkGlass) Color.rgb(14, 16, 28) else Color.rgb(222, 228, 242)), d,
    ))

    private fun expand(on: Boolean) {
        val want = on && candidates.isNotEmpty()
        if (want == expanded) return
        expanded = want
        panel.visibility = if (expanded) View.VISIBLE else View.GONE
        keyboard.visibility = if (expanded) View.INVISIBLE else View.VISIBLE
        expandButton.lineIcon(if (expanded) LineIcons.I.COLLAPSE else LineIcons.I.EXPAND)
        if (expanded) { fitToKeyboard(panel); renderPanel(); panel.scrollTo(0, 0) } else flow.removeAllViews()
    }

    private fun candidateView(i: Int, c: Candidate, highlight: Boolean) = TextView(this).apply {
        text = c.surface
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setTextColor(if (c.kind == Candidate.Kind.ENGLISH) theme.englishText else fgColor())
        setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
        gravity = Gravity.CENTER
        isSingleLine = true
        if (highlight) {
            if (theme.glass) background = theme.pillDrawable(12f, insetVDp = 4f) else setBackgroundColor(theme.selectedBg)
        }
        setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
        setOnClickListener { expand(false); commitCandidate(i, via = "tap") }
        // bar views are reused between keystrokes: look the candidate up by position at press time
        setOnLongClickListener { v -> candidates.getOrNull(i)?.let { startCandidateDrag(it, v) }; true }
        setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) noteBarPress(i, v, e)
            bin.dragging != null && bin.onTouch(e)
        }
    }

    /**
     * The bar as it was when a candidate was pressed (ACTION_DOWN, before the click closes the panel): logged with the
     * commit it leads to, so the log tells how many candidates were really on screen and where the finger landed.
     */
    private class BarPress(
        val index: Int, val at: Long, val x: Float, val slots: Int, val scroll: Int, val panel: Boolean,
        /** the ranking of the bar under the finger (zenz / ngram / next), and how long that bar had been on screen */
        val engine: String, val age: Long,
        /** what was under the finger: the commit may be another candidate if the bar was redrawn before the finger lifted */
        val surface: String?,
    )
    private var barPress: BarPress? = null
    /** When the bar was last drawn ([renderCandidates]; uptime ms). */
    private var barDrawnAt = 0L

    private fun noteBarPress(i: Int, v: View, e: MotionEvent) {
        val now = android.os.SystemClock.uptimeMillis()
        barPress = BarPress(i, now, if (v.width > 0) e.x / v.width else -1f,
            visibleBarSlots(), if (::candScroll.isInitialized) candScroll.scrollX else 0, expanded,
            candidatesEngine, if (barDrawnAt > 0) now - barDrawnAt else -1, candidates.getOrNull(i)?.surface)
    }

    /** Bar candidates on screen now: wholly, or at least 48 dp of them (the rule ConvEval's bar model uses). */
    private fun visibleBarSlots(): Int {
        if (!::candScroll.isInitialized || candScroll.width == 0) return 0
        val left = candScroll.scrollX
        val right = left + candScroll.width
        return barViews.count { onScreen(it, left, right) }
    }

    private fun onScreen(tv: View, left: Int, right: Int): Boolean {
        if (tv.visibility != View.VISIBLE || tv.width == 0) return false
        val seen = minOf(tv.right, right) - maxOf(tv.left, left)
        return (tv.left >= left && tv.right <= right) || seen >= 48 * dp
    }

    // ---- notes on the composition's bars for its commit lines (cleared with [clearTouches]) ----
    /** The reading state (reading / segment) of the last bar drawn, its first candidate, and the one of the state before. */
    private var barTopState = ""
    private var barTop: String? = null
    private var prevBarTop: String? = null
    /**
     * surface -> the shortest reading it was on screen at (pred_seen_len). One that is not a prefix of the reading now
     * is from before a ⌫ / edit and gives way.
     */
    private val seenAt = HashMap<String, String>()
    /** The last whole-reading zenz rerank on the worker (the ◀ halves are not timed): its reading and how long it took (zenz_ms). */
    private class ZenzTime(val reading: String, val ms: Long)
    @Volatile private var zenzTime: ZenzTime? = null

    private fun clearBarNotes() {
        barTopState = ""; barTop = null; prevBarTop = null; seenAt.clear(); zenzTime = null
    }

    /** [renderCandidates]: the first candidate per reading state; a new list for the same state (zenz) replaces it. */
    private fun noteBarTop() {
        if (reading.isEmpty() || !candidatesFit() || candidates.isEmpty()) return
        val state = "$candidatesFor/$segLen"
        if (state != barTopState) { prevBarTop = barTop; barTopState = state }
        barTop = candidates[0].surface
    }

    /** The bar was laid out: the candidates on screen were seen at this reading. */
    private fun noteSeenOnScreen() {
        if (reading.isEmpty() || !candidatesFit() || !::candScroll.isInitialized || candScroll.width == 0) return
        val r = reading.toString()
        val left = candScroll.scrollX
        val right = left + candScroll.width
        for (i in barViews.indices) {
            val c = candidates.getOrNull(i) ?: break
            val tv = barViews[i]
            if (!onScreen(tv, left, right) || !c.surface.contentEquals(tv.text)) continue
            val old = seenAt[c.surface]
            if (old == null || !r.startsWith(old)) seenAt[c.surface] = r
        }
    }

    /** Worker: a whole-reading zenz rerank of [r] started at [t0] (uptime ms) and finished for the current keystroke. */
    private fun noteZenzTime(r: String, t0: Long) {
        zenzTime = ZenzTime(r, android.os.SystemClock.uptimeMillis() - t0)
    }

    /**
     * The experiments in effect, logged as `ab` with each commit (flags joined with ","). kfl: plain kana first on
     * long readings ([Prefs.kanaFirstLong]) as the converter has it, so 1 only with the live conversion on.
     */
    private fun abFlags(): String = "kfl=" + (if (Engine.converter?.config?.kanaFirstLong == true) 1 else 0)

    // ---- drag a candidate to the bin ----
    private val bin = CandidateBin { removeCandidate(it) }

    private fun startCandidateDrag(c: Candidate, v: View) {
        if (english.glideMode || !bin.attached) return
        val conv = Engine.converter
        val r = c.fullReading ?: reading.substring(0, c.consumed.coerceAtMost(reading.length))
        val removable = english.typeSuggest || c.kind == Candidate.Kind.PREDICTION ||
            conv != null && (conv.history.count(r, c.surface) > 0 || conv.history.predCount(r, c.surface) > 0 ||
                conv.userDict.lookup(r).any { it.surface == c.surface })
        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        if (!removable) { notice("「${c.surface}」は普通の変換候補なので消せません（消せるのは予測と学習した語）"); return }
        bin.start(c, v)
    }

    private lateinit var noticeRow: LinearLayout
    private lateinit var noticeText: TextView
    private lateinit var noticeAction: TextView
    private val hideNotice = Runnable { notice(null) }

    /** A message in the candidate bar (null hides it); with [action], a button that runs [onAction]. */
    private fun notice(text: String?, action: String? = null, onAction: (() -> Unit)? = null) {
        if (!::noticeRow.isInitialized) return
        main.removeCallbacks(hideNotice)
        if (text == null) {
            if (noticeRow.visibility != View.VISIBLE) return
            noticeRow.visibility = View.GONE; candScroll.visibility = View.VISIBLE
            updateBarButtons()
            return
        }
        noticeText.text = text
        noticeAction.visibility = if (action != null) View.VISIBLE else View.GONE
        noticeAction.text = action
        noticeAction.setOnClickListener { notice(null); onAction?.invoke() }
        noticeRow.visibility = View.VISIBLE; candScroll.visibility = View.GONE; clipChip.visibility = View.GONE
        main.postDelayed(hideNotice, if (action != null) 6000 else 2500)
    }

    /** Ids that tie the log's lines together: each commit's `id`, and the composition (`comp`) a line belongs to. */
    private val logIds by lazy { LogIds(Prefs.logSeq(this)) { Prefs.setLogSeq(this, it) } }

    /** A log line, unless the field is private or logging is off; [inComposition]: it carries the composition's id. */
    private fun logEvent(ev: JSONObject, inComposition: Boolean = false) {
        if (privateField || !Prefs.loggingEnabled(this)) return
        if (inComposition) ev.put("comp", logIds.composition)
        ev.put("version", BuildConfig.VERSION_NAME).put("app", currentInputEditorInfo?.packageName ?: "")
        io.execute { log.append(ev) }
    }

    /**
     * A run of ⌫ inside the composition (fixing the reading before converting): logged as one
     * "compose_delete" line when the next other key, tap or commit comes.
     */
    /**
     * One press of ⌫ (KeyboardView.Listener.onBackspaceRun), which may delete many characters: the committed text it
     * deleted so far (put back by "元に戻す"), the selection it starts with, and whether the next ⌫ should wait
     * (a 、。 or the committed text comes next: [backspaceStop]).
     */
    private var bsRunOn = false
    private val bsRunText = StringBuilder()
    private var bsRunSel = ""
    private var bsStopAhead = false
    private var hitStopOn = true

    override fun onBackspaceRun(active: Boolean) {
        if (active) {
            bsRunOn = true; bsRunText.setLength(0); bsStopAhead = false
            bsRunSel = if (reading.isEmpty() && !privateField) currentInputConnection?.getSelectedText(0)?.toString().orEmpty() else ""
            return
        }
        if (!bsRunOn) return
        bsRunOn = false; bsStopAhead = false; bsRunSel = ""
        val gone = bsRunText.toString()
        bsRunText.setLength(0)
        val n = gone.codePointCount(0, gone.length)
        if (n < UNDO_DELETE_MIN || reading.isNotEmpty() || privateField) return
        val ic = currentInputConnection ?: return
        // put back only where it was taken: the text before the cursor is still what the run left
        val left = ic.getTextBeforeCursor(UNDO_CHECK_CHARS, 0)?.toString() ?: return
        notice("${n}字を削除", "元に戻す") {
            val ic2 = currentInputConnection ?: return@notice
            if (reading.isNotEmpty() || ic2.getTextBeforeCursor(UNDO_CHECK_CHARS, 0)?.toString() != left) return@notice
            learner.corrections.abandonRun()
            textDelete.discard()
            ic2.commitText(gone, 1)
            learner.corrections.typed(gone)
            logEvent(JSONObject().put("type", "undo_delete").put("ts", System.currentTimeMillis()).put("chars", n))
        }
    }

    override fun backspaceStop(): Boolean {
        val stop = bsStopAhead
        bsStopAhead = false
        return stop && hitStopOn
    }

    /** ⌫ in committed text, before the key is sent: what it takes (for "元に戻す"), and whether to stop after it. */
    private fun noteCommittedDelete(ic: android.view.inputmethod.InputConnection) {
        if (!bsRunOn) return
        if (bsRunSel.isNotEmpty()) { bsRunText.insert(0, bsRunSel); bsRunSel = ""; return }
        val before = ic.getTextBeforeCursor(3, 0)?.toString().orEmpty()
        if (before.isEmpty()) return
        val w = if (before.length >= 2 && Character.isSurrogatePair(before[before.length - 2], before.last())) 2 else 1
        if (!privateField) bsRunText.insert(0, before.takeLast(w))
        bsStopAhead = DeleteStops.pausesAfter(before)
    }

    /**
     * Where each key of this composition was touched (KeyboardView.Listener.onKeyTouch): "か:12,-30,0 " per key =
     * the text, the offset from the key's centre in hundredths of its width / height, the flick direction. Logged
     * with commits and compose_delete lines for a touch model later (not used yet); cleared when the composition ends.
     */
    private val touchLog = StringBuilder()
    private var touchKeys = 0
    private var pendingTouch: String? = null
    override fun onKeyTouch(dx: Float, dy: Float, dir: Int) {
        pendingTouch = "${Math.round(dx * 100)},${Math.round(dy * 100)},$dir"
    }
    /** The composition is over (committed whole, dropped or reset): its touches, its log id and its bar notes go. */
    private fun clearTouches() { touchLog.setLength(0); touchKeys = 0; logIds.endComposition(); clearBarNotes(); splitRun.clear() }

    private var bsBefore: String? = null
    private var bsDeleted = StringBuilder()
    private var bsCount = 0
    private var bsTs = 0L

    private fun flushComposeDelete() {
        val before = bsBefore ?: return
        val after = reading.toString()
        logEvent(JSONObject()
            .put("type", "compose_delete")
            .put("ts", bsTs)
            .put("before", before)
            .put("after", after)
            .put("deleted", bsDeleted.toString())
            .put("count", bsCount)
            .put("cleared", after.isEmpty())
            .apply { if (touchLog.isNotEmpty()) put("touches", touchLog.toString().trimEnd()) }, inComposition = true)
        bsBefore = null; bsDeleted.setLength(0); bsCount = 0
    }

    /**
     * ⌫ / ⌫ flicked up in committed text: one "text_delete" line per run (EditLog.kt), ended where a compose_delete run
     * is (and by text put in from a panel), dropped by "元に戻す". Nothing is kept in a private field or with logging off.
     */
    private val textDelete = TextDeleteRun()

    /** [cursor]: the editor's cursor before it (the selection's end for [TextDeleteRun.Via.SEL]; -1 = unknown). */
    private fun noteTextDelete(text: String, via: TextDeleteRun.Via, correction: Boolean, cursor: Int) {
        if (privateField || !Prefs.loggingEnabled(this)) return
        textDelete.deleted(text, via, correction, System.currentTimeMillis(), cursor)
    }

    /** The user's moves of the composition's boundary since its last commit (the commit line's split_ops / split_from). */
    private val splitRun = MoveRun()
    /** Cursor moves with nothing composed: one "cursor_move" line per run, ended like a text_delete run. */
    private val cursorRun = MoveRun()

    private fun isMove(a: Action) = a == Action.Left || a == Action.Right || a == Action.CursorLeft || a == Action.CursorRight ||
        a == Action.JumpLeft || a == Action.JumpRight || a == Action.CursorUp || a == Action.CursorDown

    /** ops: operations (a tap / flick of ◀▶ or one slide each); moved: chars the cursor ended up from where it was. */
    private fun flushCursorMoves() {
        val t = cursorRun.take() ?: return
        logEvent(JSONObject().put("type", "cursor_move").put("ts", t.ts).put("ops", t.ops)
            .apply { if (t.from >= 0 && lastSelStart >= 0) put("moved", lastSelStart - t.from) })
    }

    /** Text or a commit goes in: the runs of deletions and of cursor moves before it are over. */
    private fun flushEditRuns() {
        flushTextDelete()
        flushCursorMoves()
    }

    private fun flushTextDelete() {
        val l = textDelete.end() ?: return
        logEvent(JSONObject()
            .put("type", "text_delete")
            .put("ts", l.ts)
            .put("deleted", l.deleted)
            .put("count", l.count)
            .put("via", l.via))
    }

    /** What ⌫ with nothing composed is about to delete (before the key is sent): the selection, else the last character. */
    private fun backspaceTarget(ic: android.view.inputmethod.InputConnection): Pair<String, TextDeleteRun.Via> {
        if (privateField || !Prefs.loggingEnabled(this)) return "" to TextDeleteRun.Via.BS
        // asked every time: the editor's last reported selection may be late or unknown (-1)
        val sel = ic.getSelectedText(0)?.toString().orEmpty()
        if (sel.isNotEmpty()) return sel to TextDeleteRun.Via.SEL
        val before = ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
        val w = if (before.length >= 2 && Character.isSurrogatePair(before[0], before[1])) 2 else 1
        return before.takeLast(w) to TextDeleteRun.Via.BS
    }

    /** A candidate dragged to the bin: what was removed, where it stood and what the removal did. */
    private fun logRemove(c: Candidate, mode: String, reading: String, result: String) {
        logEvent(JSONObject()
            .put("type", "remove")
            .put("ts", System.currentTimeMillis())
            .put("mode", mode)
            .put("reading", reading)
            .put("full_reading", this.reading.toString())
            .put("surface", c.surface)
            .put("kind", c.kind.name)
            .put("source", c.source?.name ?: JSONObject.NULL)
            .put("rank", candidates.indexOfFirst { it === c })
            .put("result", result), inComposition = this.reading.isNotEmpty())
    }

    private fun removeCandidate(c: Candidate) {
        if (english.glideMode) return
        if (english.typeSuggest) {
            // an English suggestion while typing: not suggested again
            english.blockSuggestion(c)
            logRemove(c, "english", english.typedWordText(), "blocked")
            notice("「${c.surface}」を候補に出さないようにしました")
            english.showSuggestions(candidates.filter { it !== c }.map { it.surface })
            return
        }
        val conv = Engine.converter ?: return
        val r = c.fullReading ?: reading.substring(0, c.consumed.coerceAtMost(reading.length))
        if (c.kind == Candidate.Kind.PREDICTION) {
            // out of the predictions only: what the word taught conversions stays (deleting a learned conversion
            // candidate below forgets both)
            conv.history.forgetPrediction(r, c.surface)
            conv.history.block(r, c.surface)
            logRemove(c, "kana", r, "blocked")
            learner.historyDirty = true
            learner.saveHistory()
            notice("「${c.surface}」を予測に出さないようにしました")
            // a next word: the others stay in the bar (refresh would empty it, nothing being typed)
            if (nextWordsShown) { candidates = candidates.filter { it !== c }; renderCandidates() } else refresh()
            return
        }
        val fromHistory = conv.history.forget(r, c.surface)
        val fromDict = conv.userDict.remove(r, c.surface)
        logRemove(c, "kana", r, when { fromHistory && fromDict -> "forgot_history_dict"; fromHistory -> "forgot_history"; fromDict -> "forgot_dict"; else -> "not_learned" })
        if (!fromHistory && !fromDict) {
            notice("学習した候補ではありません")
            return
        }
        learner.historyDirty = true
        learner.saveHistory()
        if (fromDict) { val text = conv.userDict.serialize(); io.execute { UserDictStore.save(applicationContext, text) } }
        notice("「${c.surface}」を候補から削除しました")
        refresh()
    }

    private fun renderPanel() {
        flow.removeAllViews()
        candidates.forEachIndexed { i, c -> flow.addView(candidateView(i, c, i == selected)) }
    }

    private var inputRoot: View? = null
    /** Last non-zero navigation bar height: some show-ups report 0 insets for a moment (the keyboard then sat a row too low). */
    private var navInset = 0

    /** Bottom cursor-slide strip height: always taller than the bare nav inset so sliding is easy to grab. */
    private fun bottomStripPx(baseNavPx: Int): Int {
        if (floating) return 0
        val extraDp = if (landscape) padParams.stripExtraDp * 0.6f else padParams.stripExtraDp.toFloat()
        val extra = (extraDp * dp).toInt()
        val minH = (((if (landscape) 20f else 34f) + extraDp) * dp).toInt()
        return maxOf(baseNavPx + extra, minH)
    }

    private fun applyNavInset(insets: android.view.WindowInsets?) {
        val v = inputRoot ?: return
        val bottom = when {
            insets == null -> 0
            Build.VERSION.SDK_INT >= 30 -> maxOf(
                insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom,
                insets.getInsets(android.view.WindowInsets.Type.tappableElement()).bottom,
            )
            else -> @Suppress("DEPRECATION") insets.systemWindowInsetBottom
        }
        if (bottom > 0 && bottom != navInset) { navInset = bottom; Prefs.setNavInset(this, landscape, bottom) }
        val pad = bottomStripPx(if (bottom > 0) bottom else navInset)
        if (v.paddingBottom != pad) v.setPadding(0, 0, 0, pad)
    }

    /** The system's navigation bar height, for the very first show before any insets were seen. */
    private fun systemNavBarHeight(): Int {
        @Suppress("DiscouragedApi")
        val id = resources.getIdentifier(if (landscape) "navigation_bar_height_landscape" else "navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    override fun onWindowShown() {
        super.onWindowShown()
        applyWindowBackdrop(window?.window)
        // insets can arrive late or not at all for a re-shown window: apply what the window has now, right away
        inputRoot?.let { r -> applyNavInset(r.rootWindowInsets); r.requestApplyInsets() }
        redrawAll()
    }

    /**
     * A keyboard shown again after a long pause could keep showing its old frame (the picture without its
     * veil and the glass keys) until a key press redrew it: redraw everything now and once more on the
     * next frame, when the window has its final size.
     */
    private fun redrawAll() {
        val r = inputRoot ?: return
        fun once() {
            r.background?.invalidateSelf()
            r.invalidate()
            if (::keyboard.isInitialized) keyboard.invalidate()
            if (::candRow.isInitialized) candRow.invalidate()
        }
        once()
        r.requestLayout()
        r.postOnAnimation { once() }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        rainbow = Prefs.rainbowComposing(this)
        showExpandButton = Prefs.expandButton(this)
        liveMode = Prefs.liveConversion(this)
        romajiMode = Prefs.romajiInput(this)
        padParams = Prefs.padParams(this)
        if (::keyboard.isInitialized) keyboard.padParams = padParams
        cursorSliding = false
        liveHoldKana = false
        hitStopOn = Prefs.deleteHitStop(this)
        markUnsure = Prefs.markUnsure(this)
        lastCandStart = -1; editorShowsComposing = false
        bsRunOn = false; bsRunText.setLength(0); bsStopAhead = false
        // runs of deletions / cursor moves left over from the field before (no onFinishInputView came): they ended there
        flushEditRuns()
        super.onStartInputView(info, restarting)
        // rebuild the view when the theme was switched in settings
        if (::theme.isInitialized && themeKey != Prefs.themeKey(this)) setInputView(onCreateInputView())
        inputRoot?.let { r -> r.rootWindowInsets?.let { applyNavInset(it) } }
        redrawAll()
        if (!restarting) badReports.finish(confirmed = false)
        lastSelStart = info.initialSelStart
        lastSelEnd = info.initialSelEnd
        lastSel = if (info.initialSelStart >= 0 && info.initialSelStart == info.initialSelEnd) info.initialSelStart else -1
        cursorMover.reset()
        english.reset()
        // still composing here means no onFinishInputView came: rotation / dark mode (the framework restarts the view
        // without it; in an app that handles them itself the field and our composing region stay) or the app restarting
        // input. Leave what the composition shows as text, else the next key writes over it. Not a commit: after the
        // app's restart the old connection has already finished it, and a commit would write it twice.
        if (reading.isNotEmpty()) dropComposition("restart")
        resetComposition()
        if (::clipPanel.isInitialized && clipOpen) showClips(false)
        if (::emojiPanel.isInitialized && emojiOpen) showEmoji(false)
        if (::snippetPanel.isInitialized && snippetOpen) showSnippets(false)
        if (::keyboard.isInitialized) keyboard.flickThresholdDp = Prefs.flickThresholdDp(this).toFloat()
        clipHistory.checkCleared()
        val cls = info.inputType and InputType.TYPE_MASK_CLASS
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val password = (cls == InputType.TYPE_CLASS_TEXT && variation in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        )) || (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        val noLearning = (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        privateField = password || noLearning
        mode = when {
            cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE || cls == InputType.TYPE_CLASS_DATETIME -> Mode.NUMBER
            password || variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS -> Mode.ALPHA
            else -> Mode.KANA
        }
        if (::keyboard.isInitialized) applyMode()
        // a field that opens with a post's link on X before the cursor: offer its quotes page at once
        urlContext()?.let { showNextWords(it, forUrl = true) }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        notice(null); bin.end()
        bsRunOn = false; bsRunText.setLength(0); bsStopAhead = false
        flushComposeDelete()
        // a slide cut short by the keyboard closing still ends here
        if (cursorSliding) { splitRun.slide(false); cursorRun.slide(false) }
        flushEditRuns()
        cursorSliding = false
        liveHoldKana = false
        cursorMover.reset()
        // the app took the composition (a suggestion of its own tapped): committing now would write into its text
        if (reading.isNotEmpty()) {
            if (compositionTaken()) dropComposition("finish")
            else commitComposition(finishing = true)
        }
        // only after the commit: super finishes the composing text when just the view closes (Back), leaving what it
        // showed in the field, and the commit would then write it a second time (今日今日)
        super.onFinishInputView(finishingInput)
        learner.corrections.finish()
        learner.clearPairs()
        english.finishTypedWord()
        learner.saveHistory()
    }

    override fun onDestroy() {
        runCatching { Prefs.prefs(this).unregisterOnSharedPreferenceChangeListener(prefListener) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurListener?.let { l ->
                runCatching { (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).removeCrossWindowBlurEnabledListener(l) }
            }
            blurListener = null
        }
        pendingZenzTask?.let { main.removeCallbacks(it); pendingZenzTask = null }
        clipHistory.stop()
        learner.saveHistory()
        worker.shutdown()
        io.shutdown()
        zenzWorker.shutdown()
        super.onDestroy()
    }

    private fun applyMode() {
        keyboard.layout = Layouts.of(mode, romajiMode)
        if (mode != Mode.ALPHA) english.clearSuggestions()
    }

    override fun onGlide(path: List<GlideDecoder.P>, centers: Map<Char, GlideDecoder.P>, keyWidth: Float, keyHeight: Float) {
        flushEditRuns()
        english.onGlide(path, centers, keyWidth, keyHeight)
    }

    // ---- KeyboardView.Listener ----

    override fun onText(text: String) {
        keyPressed()
        val touch = pendingTouch
        pendingTouch = null
        flushComposeDelete()
        notice(null)
        clearNextWords()
        english.endGlide()
        learner.corrections.endRun()
        flushEditRuns()
        cursorMover.reset()
        dropReason()?.let { dropComposition(it) }
        if (touch != null && mode == Mode.KANA && !privateField && touchKeys < TOUCH_LOG_KEYS) {
            touchLog.append(text).append(':').append(touch).append(' ')
            touchKeys++
        }
        if (mode == Mode.ALPHA) english.trackTyped(text)
        if (mode != Mode.KANA) {
            currentInputConnection?.commitText(text, 1)
            learner.corrections.typed(text)
            return
        }
        if (selected >= 0) commitCandidate(selected)
        learner.resetCompound()
        if (reading.isEmpty()) captureContext()
        // typed where the cursor is inside the composition (the user tapped into it)
        val at = caret
        if (romajiMode) {
            val beforeLen = reading.length
            val newAt = Romaji.feed(reading, at, text)
            val delta = reading.length - beforeLen
            if (missedMa.isNotEmpty()) setMissedMa(Converter.missedAfterEdit(missedMa, at, delta))
            cur = if (cur >= 0 && newAt < reading.length) newAt else -1
        } else {
            reading.insert(at, text)
            if (missedMa.isNotEmpty()) setMissedMa(Converter.missedAfterEdit(missedMa, at, text.length))
            cur = if (cur >= 0 && at + text.length < reading.length) at + text.length else -1
        }
        liveHoldKana = false
        refresh()
    }

    override fun onAction(action: Action) {
        keyPressed()
        if (action != Action.Report) notice(null)
        if (action != Action.Shift) clearNextWords()
        val ic = currentInputConnection ?: return
        if (action == Action.Backspace && english.backspaceAfterGlide()) return
        val deleting = action == Action.Backspace || action == Action.DeleteToStop
        if (!deleting && action != Action.Shift) flushComposeDelete()
        english.endGlide()
        // anything but ⌫ ends a run of deletions (what it took back is decided before the next conversion)
        if (!deleting && action != Action.Shift) { learner.corrections.endRun(); flushTextDelete() }
        if (!isMove(action) && action != Action.Shift) flushCursorMoves()
        // the user moved the cursor away and the editor dropped our composing region without telling us, or the app
        // ended the composition itself
        dropReason()?.let { dropComposition(it) }
        english.beforeAction(action)
        if (action != Action.CursorLeft && action != Action.CursorRight && action != Action.Left && action != Action.Right) {
            cursorMover.reset()
        }
        when (action) {
            Action.Backspace -> when {
                selected >= 0 -> { selected = -1; if (liveMode) liveHoldKana = true; showComposing(); renderCandidates() }
                reading.isNotEmpty() -> {
                    val at = caret
                    if (at == 0) {
                        // cursor at the start of the composition: delete what is in front of it, keep the rest unconverted
                        currentInputConnection?.let { ic ->
                            val before = ic.getTextBeforeCursor(3, 0)?.toString().orEmpty()
                            if (before.isNotEmpty()) {
                                val w = if (before.length >= 2 && Character.isSurrogatePair(before[before.length - 2], before.last())) 2 else 1
                                bsStopAhead = bsRunOn && DeleteStops.pausesAfter(before)
                                val hit = learner.trackCorrection()   // 院進学|して → 院進|して takes back part of a commit
                                noteTextDelete(before.takeLast(w), TextDeleteRun.Via.BS, hit, lastSelStart)
                                ic.deleteSurroundingText(w, 0)
                                if (composeStart >= w) composeStart -= w   // the composition moved left with it
                            }
                        }
                    } else {
                        if (bsBefore == null) { bsBefore = reading.toString(); bsTs = System.currentTimeMillis() }
                        // the last kana before the cursor: the next ⌫ goes into the committed text, so a held ⌫ stops here
                        bsStopAhead = bsRunOn && (at == 1 || DeleteStops.pausesAfter(reading.substring(0, at)))
                        bsDeleted.insert(0, reading[at - 1]); bsCount++
                        reading.deleteCharAt(at - 1)
                        setMissedMa(emptySet())
                        if (cur >= 0) cur = at - 1
                        if (reading.isEmpty()) cur = -1
                        if (liveMode) liveHoldKana = true
                        learner.resetCompound(); refresh()
                    }
                }
                else -> {
                    val (gone, via) = backspaceTarget(ic)
                    noteCommittedDelete(ic)
                    val hit = learner.trackCorrection()
                    noteTextDelete(gone, via, hit, if (via == TextDeleteRun.Via.SEL) lastSelEnd else lastSelStart)
                    sendKey(KeyEvent.KEYCODE_DEL)
                }
            }
            // ⌫ flicked up: back to the previous 、。 (in the reading: the part before the cursor, up to a 、。 in it)
            Action.DeleteToStop -> when {
                reading.isNotEmpty() -> {
                    val at = caret
                    val n = DeleteStops.backToStop(reading.substring(0, at))
                    if (n > 0) {
                        if (bsBefore == null) { bsBefore = reading.toString(); bsTs = System.currentTimeMillis() }
                        bsDeleted.insert(0, reading.substring(at - n, at)); bsCount += n
                        reading.delete(at - n, at)
                        setMissedMa(emptySet())
                        if (cur >= 0) cur = at - n
                        if (reading.isEmpty()) cur = -1
                        selected = -1
                        if (liveMode) liveHoldKana = true
                        learner.resetCompound(); refresh()
                    }
                }
                else -> {
                    val before = ic.getTextBeforeCursor(DELETE_TO_STOP_MAX, 0)?.toString().orEmpty()
                    val n = DeleteStops.backToStop(before)
                    if (n > 0) {
                        val gone = before.substring(before.length - n)
                        if (bsRunOn && !privateField) bsRunText.insert(0, gone)
                        val hit = learner.trackCorrection(n)
                        noteTextDelete(gone, TextDeleteRun.Via.STOP, hit, lastSelStart)
                        ic.deleteSurroundingText(n, 0)
                    }
                }
            }
            Action.JumpLeft -> jumpToStop(-1)
            Action.JumpRight -> jumpToStop(+1)
            Action.Space -> when {
                reading.isNotEmpty() -> {
                    if (romajiMode && selected < 0 && finalizeTrailingN()) {
                        if (candidates.isNotEmpty() && candidatesFit() && candidates.all { it.consumed <= reading.length }) {
                            selected = 0
                            bumpSeq()
                            showComposing()
                            renderCandidates()
                        } else {
                            refresh()
                        }
                    } else if (candidates.isNotEmpty() && candidatesFit()) {
                        val alreadyLiveTop = liveMode && !liveHoldKana && !cursorSliding && selected < 0 &&
                            candidates.size > 1 && liveCandidate != null &&
                            candidates[0].surface == liveCandidate!!.surface && candidates[0].consumed == liveCandidate!!.consumed
                        selected = if (alreadyLiveTop) 1 else (selected + 1) % candidates.size
                        // the list stays put while it is being picked from: a late result for this reading (Space
                        // starts no conversion, so it would pass) swapped it under the selection, and ⏎ committed the
                        // word at the same place in the new list, not the one on screen
                        bumpSeq()
                        showComposing(); renderCandidates()
                    }
                    // else: the bar still holds the list of the reading before the last edit; its own comes shortly
                }
                else -> { ic.commitText(" ", 1); learner.corrections.typed(" ") }
            }
            Action.Enter -> when {
                selected >= 0 -> commitCandidate(selected)
                reading.isNotEmpty() -> commitCurrent()
                else -> {
                    val ei = currentInputEditorInfo
                    val act = ei?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
                    val noEnter = (ei?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
                    // sent / searched: the next text is a new message, not a correction of this one
                    if (!noEnter && act != EditorInfo.IME_ACTION_NONE && act != EditorInfo.IME_ACTION_UNSPECIFIED) { learner.corrections.finish(); ic.performEditorAction(act) }
                    else { sendKey(KeyEvent.KEYCODE_ENTER); learner.corrections.typed("\n") }
                }
            }
            // like Gboard: ◀▶ set where the first segment ends (the cursor inside the composition moves by tapping)
            Action.CursorLeft -> moveCursor(-1)
            Action.CursorRight -> moveCursor(+1)
            // vertical drift in the strip: only outside a composition, so it never disturbs one
            Action.CursorUp -> if (reading.isEmpty()) moveCursorVertical(-1)
            Action.CursorDown -> if (reading.isEmpty()) moveCursorVertical(+1)
            Action.Left -> moveCursor(-1)
            Action.Right -> moveCursor(+1)
            Action.Mode -> {
                commitComposition()
                mode = if (mode == Mode.KANA) Mode.ALPHA else Mode.KANA
                applyMode()
            }
            Action.Dakuten -> if (reading.isNotEmpty()) {
                if (selected >= 0) { selected = -1 }
                val at = caret
                val next = if (at > 0) Layouts.cycleDakuten(reading[at - 1]) else null
                if (next != null) { reading.setCharAt(at - 1, next); liveHoldKana = false; learner.resetCompound(); refresh() }
                // ゛ did nothing here (み, ん…): likely a ま (the key above) or わ (the key to the right) — the converter tries both
                else if (at > 0) { setMissedMa(missedMa + at); liveHoldKana = false; refresh() }
            }
            Action.ToNumber -> {
                commitComposition()
                mode = Mode.NUMBER; applyMode()
            }
            Action.Shift -> Unit
            Action.Emoji -> {
                commitComposition()
                showEmoji(true)
            }
            Action.Report -> onBadButton()
            Action.Settings -> {
                commitComposition()
                startActivity(android.content.Intent(this, SettingsActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            // the globe key swaps the Japanese and English keyboards (switching to another IME
            // is still available from the system's globe button in the navigation bar)
            Action.Globe -> {
                commitComposition()
                mode = if (mode == Mode.KANA) Mode.ALPHA else Mode.KANA
                applyMode()
            }
            Action.ToAlpha -> {
                commitComposition()
                mode = Mode.ALPHA
                applyMode()
            }
            Action.Input -> Unit
        }
    }

    /**
     * The user moved the cursor (tapped in the text, dragged a handle...). If that happened
     * outside the text being composed, finish the composition where it is so later edits
     * (⌫ etc.) act at the new cursor instead of at the old composing text.
     */
    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        lastSelStart = newSelStart
        lastSelEnd = newSelEnd
        lastSel = if (newSelStart == newSelEnd) newSelStart else -1
        lastCandStart = candidatesStart
        if (textDelete.active && !textDelete.follows(newSelStart, newSelEnd)) flushTextDelete()
        if (candidatesStart >= 0) editorShowsComposing = true
        cursorMover.onSelectionUpdated(newSelStart, newSelEnd)
        // While our own commit/composing edits are in flight the editor briefly reports no
        // composing region (candidatesStart < 0); that is not the user moving the cursor.
        val movedOutside = candidatesStart >= 0 &&
            (newSelStart != newSelEnd || newSelStart < candidatesStart || newSelEnd > candidatesEnd)
        // Some editors (Chrome, …) drop the composing region when the user taps elsewhere and then
        // report candidatesStart < 0, the same as while our own edits are in flight: tell the two
        // apart by checking that the text before the cursor still ends with what we are composing.
        val movedAway = movedOutside || reading.isNotEmpty() && candidatesStart < 0 &&
            (newSelStart != oldSelStart || newSelEnd != oldSelEnd) && cursorLeftComposition()
        if (reading.isNotEmpty() && movedAway) dropComposition("selection_moved")
        else if (reading.isNotEmpty() && candidatesStart >= 0) {
            composeStart = candidatesStart
            // the user tapped inside the unconverted composition: keep composing, move our cursor there
            // Only a real tap: the cursor actually moved, and not as the echo of our own edit. Some editors
            // report the new composing text before the new cursor, which looked like a tap inside it.
            val ownEcho = android.os.SystemClock.uptimeMillis() - lastComposeAt < 250
            val compLen = candidatesEnd - candidatesStart
            if (!ownEcho && !cursorSliding && newSelStart != oldSelStart && newSelStart == newSelEnd && selected < 0 &&
                shownComposing.isNotEmpty() && compLen == shownComposing.length) {
                val p = (newSelStart - candidatesStart).coerceIn(0, shownComposing.length)
                val rStr = reading.toString()
                val mapped = if (shownComposing == rStr) p else {
                    val live = liveCandidate
                    val segs = if (live != null && shownComposing.startsWith(live.surface)) live.segments else null
                    Converter.surfaceToReadingOffset(p, shownComposing.length, reading.length, segs)
                }
                val next = if (mapped >= reading.length) -1 else mapped
                if (liveMode) {
                    if (next != cur || (!liveHoldKana && next >= 0)) {
                        if (next != cur) splitRun.moved(caret, System.currentTimeMillis())
                        cur = next
                        liveHoldKana = next >= 0
                        shownCaret = caret
                        refresh()
                    }
                } else if (next != cur) {
                    splitRun.moved(caret, System.currentTimeMillis())
                    cur = next
                    shownCaret = caret
                    refresh()
                }
            }
        }
        if (reading.isEmpty() && (newSelStart != oldSelStart || newSelEnd != oldSelEnd) && candidatesStart < 0) {
            english.cursorMoved(oldSelEnd, newSelStart, newSelEnd)
            // right after a post's link on X (pasted by the app's own menu, or the cursor put there): its quotes page
            val url = if (newSelStart == newSelEnd) urlContext() else null
            if (url != null) {
                // other next words still in the bar (a link pasted after a commit) give way to it
                if (candidates.firstOrNull()?.surface != Converter.urlNextWord(url)) {
                    clearNextWords()
                    // the English keyboard's own suggestions / glide alternatives are no composition either, and would
                    // make showNextWords bail out on a non-empty bar; reset its state so a later tap cannot act on them
                    if (candidates.isNotEmpty() && reading.isEmpty()) {
                        english.clearSuggestions()
                        english.endGlide()
                        if (candidates.isNotEmpty()) { bumpSeq(); candidates = emptyList(); renderCandidates() }
                    }
                }
                showNextWords(url, forUrl = true)
            }
            // the user moved the cursor after the commit (not the commit's own echo): its next words no longer fit
            else if (android.os.SystemClock.uptimeMillis() - nextWordsAt > NEXT_WORDS_ECHO_MS) clearNextWords()
        }
    }

    /** What [showComposing] last put in the editor, and where the cursor is inside it. */
    private var shownComposing = ""
    private var shownCaret = 0
    private var lastComposeAt = 0L
    /** When we last wrote the composing text (the rainbow's ticks too). */
    private var lastWriteAt = 0L
    /** The composing region as the editor last reported it (-1: none), and whether this editor reports one at all. */
    private var lastCandStart = -1
    private var editorShowsComposing = false

    /**
     * The app ended our composition by itself (one of its own suggestions tapped, the search box filled in...): the
     * editor, which does report composing regions, has had [TAKEN_AFTER_MS] since our last write and shows none. Writing
     * the composition again (a late zenz result, the rainbow, the next kana) would put the reading back into the app's
     * text and undo the tap, so the composition just ends where it is.
     */
    private fun compositionTaken(): Boolean = reading.isNotEmpty() && shownComposing.isNotEmpty() &&
        editorShowsComposing && lastCandStart < 0 &&
        android.os.SystemClock.uptimeMillis() - lastWriteAt > TAKEN_AFTER_MS
    /** The editor's cursor as last reported (-1 = a selection / unknown). */
    private var lastSel = -1
    private var lastSelStart = -1
    private var lastSelEnd = -1
    private val cursorMover = CursorMover()

    /** Cursor inside the (unconverted) composition, or -1 = at its end. */
    private var cur = -1
    private val caret get() = if (cur in 0 until reading.length) cur else reading.length
    /** Where the composing region starts in the editor (from onUpdateSelection). */
    private var composeStart = -1
    /**
     * The cursor inside the composition is also where the first segment ends (like Gboard):
     * everything before it is converted, the rest stays as it is.
     */
    private val segLen get() = if (cur in 1 until reading.length) cur else 0

    private fun cursorLeftComposition(): Boolean {
        if (reading.isEmpty() || shownComposing.isEmpty()) return false
        val ic = currentInputConnection ?: return false
        if (!ic.getSelectedText(0).isNullOrEmpty()) return true
        val c = shownCaret.coerceIn(0, shownComposing.length)
        val before = ic.getTextBeforeCursor(c, 0)?.toString() ?: return false
        if (before != shownComposing.substring(0, c)) return true
        if (c == shownComposing.length) return false
        val after = ic.getTextAfterCursor(shownComposing.length - c, 0)?.toString() ?: return false
        return after != shownComposing.substring(c)
    }

    /** Why the composition has to be dropped before a key acts ([dropComposition]'s reason), or null. */
    private fun dropReason(): String? = when {
        compositionTaken() -> "taken"
        cursorLeftComposition() -> "cursor_left"
        else -> null
    }

    /** Leaves the kana where it is and forgets the composition. */
    /** Where ゛ was pressed with no effect in the current reading (see Converter.slipFix). */
    private var missedMa: Set<Int> = emptySet()
    private fun setMissedMa(v: Set<Int>) { missedMa = v; Engine.converter?.missedMaAt = v }

    private fun bumpSeq(): Int {
        pendingZenzTask?.let { main.removeCallbacks(it); pendingZenzTask = null }
        val next = ++seq
        Engine.converter?.zenz?.cancel()
        return next
    }

    /**
     * [reason] goes to the log: "taken" (the app ended it), "cursor_left" (seen at a key), "selection_moved" (seen in
     * onUpdateSelection), "restart" (the input restarted under it), "finish" (the keyboard closed while it was taken).
     * A reading still there is logged as "compose_drop" in its composition: the editor keeps what it showed as plain
     * text, which the corrections do not follow ("text_delete" when ⌫ takes it).
     */
    private fun dropComposition(reason: String) {
        flushComposeDelete()
        flushEditRuns()
        ComposeDrop.line(reason, reading, shownComposing)?.let { l ->
            logEvent(JSONObject()
                .put("type", "compose_drop")
                .put("ts", System.currentTimeMillis())
                .put("reason", l.reason)
                .put("reading", l.reading)
                .apply { l.shown?.let { put("shown", it) } }
                .put("len", l.len)
                .apply { splitRun.take()?.let { put("split_ops", it.ops).put("split_from", it.from) } }, inComposition = true)
        }
        currentInputConnection?.finishComposingText()
        bumpSeq()
        clearLive()
        reading.setLength(0); candidates = emptyList(); selected = -1; setMissedMa(emptySet())
        shownComposing = ""; cur = -1; composeStart = -1
        learner.resetCompound(); learner.clearPairs()
        clearTouches()
        if (::keyboard.isInitialized) keyboard.composing = false
        if (::candRow.isInitialized) renderCandidates()
    }

    private fun sendKey(code: Int) {
        val ic = currentInputConnection ?: return
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    // ---- composition ----

    private fun resetComposition() {
        clearLive()
        reading.setLength(0); candidates = emptyList(); selected = -1; bumpSeq(); setMissedMa(emptySet())
        cur = -1; composeStart = -1
        learner.resetCompound()
        learner.clearPairs()
        clearTouches()
        if (::keyboard.isInitialized) keyboard.composing = false
        if (::candRow.isInitialized) renderCandidates()
    }

    // ---- live conversion (instant n-gram while typing + debounced zenz on pause) ----
    private var liveMode = false
    private var liveReading = ""
    private var liveCandidate: Candidate? = null
    private var liveSplitLeft = -1
    private var liveSegLen = -1
    private var cursorSliding = false
    private var liveHoldKana = false
    /** Where the live conversion (whole reading, zenz-ranked) may be wrong: ranges of its surface, drawn tinted. */
    private var liveUnsure: List<IntRange> = emptyList()
    private var markUnsure = true
    private var pendingZenzTask: Runnable? = null

    private fun clearLive() {
        liveReading = ""
        liveCandidate = null
        liveSplitLeft = -1
        liveSegLen = -1
        liveHoldKana = false
        liveUnsure = emptyList()
    }

    override fun onCursorSlide(active: Boolean) {
        if (cursorSliding == active) return
        cursorSliding = active
        splitRun.slide(active)
        cursorRun.slide(active)
        if (!liveMode || reading.isEmpty() || selected >= 0) return
        if (active) {
            bumpSeq()
            showComposing()
        } else {
            liveHoldKana = false
            val r = reading.toString()
            val sl = segLen
            if (liveCandidate != null && liveReading == r && liveSegLen == sl) {
                showComposing()
                if (Prefs.zenzEnabled(this) && r.length >= 2 && selected < 0) {
                    scheduleLiveZenz(seq, r, sl, if (privateField) "" else compositionContext)
                }
            } else {
                refresh()
            }
        }
    }

    // ---- rainbow (a toy): the unconverted text cycles through the hues, flowing left to right ----
    private var rainbow = false
    private var rainbowPhase = 0f
    /** The rainbow moves until then (a while after the last key), then keeps its colours. */
    private var rainbowUntil = 0L
    private fun keyPressed() { rainbowUntil = android.os.SystemClock.uptimeMillis() + RAINBOW_ANIM_MS }

    private val rainbowTick = object : Runnable {
        override fun run() {
            if (!rainbow || reading.isEmpty() || selected >= 0) return
            if (compositionTaken()) { dropComposition("taken"); return }
            // only while typing: every tick rewrites the composing text, and apps that refresh their suggestions on
            // each change (YouTube Music's search) redraw the list under the finger, so a tap on it is lost
            if (android.os.SystemClock.uptimeMillis() > rainbowUntil) return
            // the editor shows no composing region right now (ours in flight, or the app ending it): don't write over it
            if (editorShowsComposing && lastCandStart < 0) { main.postDelayed(this, 70); return }
            // the user just moved the cursor (a tap to move the boundary) and we have not caught up: re-sending
            // now would put the cursor back, so wait for the next tick
            if (composeStart >= 0 && lastSel >= 0 && lastSel != composeStart + shownCaret) { main.postDelayed(this, 70); return }
            rainbowPhase = (rainbowPhase + 14f) % 360f
            showComposing(tick = true)
        }
    }

    private val hsvBuf = floatArrayOf(0f, 0.85f, 0.95f)
    private fun rainbowText(t: String, highlightEnd: Int = segLen): CharSequence = android.text.SpannableString(t).apply {
        var i = 0
        while (i < t.length) {
            val n = Character.charCount(t.codePointAt(i))
            hsvBuf[0] = ((rainbowPhase - i * 28f) % 360f + 360f) % 360f
            setSpan(android.text.style.ForegroundColorSpan(Color.HSVToColor(hsvBuf)), i, i + n, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i += n
        }
        setSpan(android.text.style.UnderlineSpan(), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (highlightEnd in 1 until t.length) setSpan(android.text.style.BackgroundColorSpan(Color.argb(90, 90, 140, 240)), 0, highlightEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun tintUnsure(t: CharSequence, spans: List<IntRange>): CharSequence {
        if (spans.isEmpty() || t !is android.text.Spannable) return t
        for (r in spans) t.setSpan(android.text.style.BackgroundColorSpan(UNSURE_TINT), r.first, r.last + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return t
    }

    /** [tick]: only the rainbow's colours changed; not an edit (taps inside the text right after it still count). */
    private fun showComposing(tick: Boolean = false) {
        if (::keyboard.isInitialized) keyboard.composing = reading.isNotEmpty()
        val ic = currentInputConnection ?: return
        main.removeCallbacks(rainbowTick)
        val r = reading.toString()
        // never a pick that runs past the reading (a list from before the last edit): the substring below would throw
        if (selected >= 0 && (candidates.getOrNull(selected)?.consumed ?: Int.MAX_VALUE) > r.length) selected = -1
        val useLiveDisplay = liveMode && !cursorSliding && !liveHoldKana
        val liveExact = liveCandidate != null && liveReading == r && liveSegLen == segLen
        val liveText = if (useLiveDisplay && selected < 0 && r.isNotEmpty()) {
            when {
                liveExact -> liveCandidate!!.surface
                liveCandidate != null && segLen == 0 && cur < 0 && r.startsWith(liveReading) && r.length > liveReading.length ->
                    liveCandidate!!.surface + r.substring(liveReading.length)
                else -> r
            }
        } else ""
        val liveHighlightEnd = if (useLiveDisplay && selected < 0 && segLen in 1 until r.length &&
            liveExact && liveSplitLeft in 1 until liveText.length) liveSplitLeft else 0
        // the parts the next-best sentence writes differently: a light amber behind them (whole reading only)
        val unsure = if (useLiveDisplay && selected < 0 && liveExact && segLen == 0 && liveText == liveCandidate?.surface)
            liveUnsure.filter { it.first >= 0 && it.last < liveText.length } else emptyList()
        val text: CharSequence = if (rainbow && selected < 0 && reading.isNotEmpty()) {
            main.postDelayed(rainbowTick, 70)
            tintUnsure(rainbowText(if (useLiveDisplay) liveText else r, if (useLiveDisplay) liveHighlightEnd else segLen), unsure)
        } else if (selected >= 0) {
            val c = candidates[selected]
            c.surface + reading.substring(c.consumed)
        } else if (useLiveDisplay) {
            if (liveHighlightEnd > 0) {
                android.text.SpannableString(liveText).apply {
                    setSpan(android.text.style.BackgroundColorSpan(Color.argb(90, 90, 140, 240)), 0, liveHighlightEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(android.text.style.UnderlineSpan(), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else if (unsure.isNotEmpty()) {
                tintUnsure(android.text.SpannableString(liveText).apply {
                    setSpan(android.text.style.UnderlineSpan(), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }, unsure)
            } else liveText
        } else if (segLen in 1 until reading.length) {
            // highlight the segment being converted
            android.text.SpannableString(reading).apply {
                setSpan(android.text.style.BackgroundColorSpan(Color.argb(90, 90, 140, 240)), 0, segLen, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.UnderlineSpan(), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else r
        shownComposing = text.toString()
        if (!tick) lastComposeAt = android.os.SystemClock.uptimeMillis()
        lastWriteAt = android.os.SystemClock.uptimeMillis()
        val at = when {
            selected >= 0 -> text.length
            useLiveDisplay -> when {
                cur == 0 -> 0
                segLen in 1 until r.length && liveExact && liveSplitLeft in 0..text.length -> liveSplitLeft
                else -> text.length
            }
            else -> caret
        }
        if (at < text.length && composeStart < 0) {
            // not reported by the editor yet: work it out from the cursor after placing the text at the end
            ic.setComposingText(text, 1)
            ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)?.let {
                if (it.selectionStart >= 0) composeStart = it.startOffset + it.selectionStart - text.length
            }
        }
        if (at < text.length && composeStart >= 0) {
            shownCaret = at
            ic.beginBatchEdit()
            ic.setComposingText(text, 1)
            ic.setSelection(composeStart + at, composeStart + at)
            ic.endBatchEdit()
        } else {
            shownCaret = shownComposing.length
            ic.setComposingText(text, 1)
        }
    }

    /** Shrink / extend the first segment, like Gboard's ◀▶ during conversion. */
    /**
     * The slides (◀▶ held, the space bar, the strip below the keys): one place per step, the same as tapping ◀▶.
     * In the composition the cursor is also where the first segment ends, so there is one thing to move.
     */
    private fun readTextWindow(ic: android.view.inputmethod.InputConnection): CursorMover.TextWindow? {
        if ((currentInputEditorInfo?.inputType ?: InputType.TYPE_NULL) == InputType.TYPE_NULL) return null
        fun recoverOffset(a: Int, b: Int, etFallback: Boolean): Int {
            val ls = lastSelStart
            val le = lastSelEnd
            if (ls >= 0 && le >= 0) {
                val lo = minOf(ls, le)
                val hi = maxOf(ls, le)
                if (lo >= a && hi - lo == b - a) return lo - a
            }
            if (etFallback && ls < 0) {
                val et = ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
                if (et != null && et.startOffset >= 0 && et.selectionStart >= 0 && et.selectionEnd >= 0) {
                    val lo = et.startOffset + minOf(et.selectionStart, et.selectionEnd)
                    val hi = et.startOffset + maxOf(et.selectionStart, et.selectionEnd)
                    if (lo >= a && hi - lo == b - a) return lo - a
                }
            }
            return -1
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val st = ic.getSurroundingText(64, 64, 0)
            if (st != null && st.selectionStart >= 0 && st.selectionEnd >= 0) {
                val s = st.text.toString()
                val a = minOf(st.selectionStart, st.selectionEnd).coerceIn(0, s.length)
                val b = maxOf(st.selectionStart, st.selectionEnd).coerceIn(0, s.length)
                val off = if (st.offset >= 0) st.offset else recoverOffset(a, b, etFallback = false)
                return CursorMover.TextWindow(s, a, b, off)
            }
        }
        val bRaw = ic.getTextBeforeCursor(64, 0)?.toString()
        val aRaw = ic.getTextAfterCursor(64, 0)?.toString()
        if (bRaw == null && aRaw == null) return null
        val before = bRaw.orEmpty()
        val after = aRaw.orEmpty()
        val sel = ic.getSelectedText(0)?.toString().orEmpty()
        val s = before + sel + after
        val a = before.length
        val b = a + sel.length
        return CursorMover.TextWindow(s, a, b, recoverOffset(a, b, etFallback = true))
    }

    private fun moveCursor(delta: Int) {
        if (reading.isNotEmpty()) {
            cursorMover.reset()
            moveBoundary(delta)
            return
        }
        val ic = currentInputConnection ?: return
        val win = readTextWindow(ic)
        val act = cursorMover.planHorizontal(win, delta, android.os.SystemClock.uptimeMillis())
        if (act != CursorMover.MoveAction.Stay) cursorRun.moved(lastSelStart, System.currentTimeMillis())
        when (act) {
            CursorMover.MoveAction.Stay -> Unit
            is CursorMover.MoveAction.SetSelection -> ic.setSelection(act.pos, act.pos)
            is CursorMover.MoveAction.SendDpad -> sendKey(if (act.delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
        }
    }

    /** ◀ / ▶ flicked up: to the start of this clause / past the next 、。 (inside a composition: like a tap). */
    private fun jumpToStop(dir: Int) {
        if (reading.isNotEmpty()) { moveCursor(dir); return }
        val ic = currentInputConnection ?: return
        val win = readTextWindow(ic) ?: return
        val n = if (dir < 0) DeleteStops.backToStop(win.text.substring(0, win.selStart))
        else DeleteStops.forwardToStop(win.text.substring(win.selEnd))
        if (n == 0) return
        cursorRun.moved(lastSelStart, System.currentTimeMillis())
        if (win.offset >= 0) {
            val pos = win.offset + if (dir < 0) win.selStart - n else win.selEnd + n
            ic.setSelection(pos, pos)
        } else {
            val key = if (dir < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            val span = if (dir < 0) win.text.substring(win.selStart - n, win.selStart) else win.text.substring(win.selEnd, win.selEnd + n)
            repeat(span.codePointCount(0, span.length)) { sendKey(key) }
        }
    }

    private fun moveCursorVertical(delta: Int) {
        val ic = currentInputConnection ?: return
        val inputType = currentInputEditorInfo?.inputType ?: InputType.TYPE_NULL
        val win = readTextWindow(ic)
        if (cursorMover.canMoveVertical(inputType, win, delta)) {
            cursorRun.moved(lastSelStart, System.currentTimeMillis())
            sendKey(if (delta < 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN)
        }
    }

    private fun moveBoundary(delta: Int) {
        if (romajiMode) finalizeTrailingN()
        val n = reading.length
        // like Gboard: before converting, the whole reading is one segment and ◀ shrinks it from the end;
        // while converting (space pressed), start from where the converter put the first boundary
        val base = when {
            cur in 0 until n -> cur
            selected >= 0 -> runCatching { Engine.get(applicationContext).firstSegmentLength(reading.toString()) }.getOrDefault(n)
            else -> n
        }
        // the cursor can also go to the very start of the composition (0): ⌫ there deletes the text in
        // front of it (院進学|して → 院進|して) and the reading stays unconverted
        val next = (base + delta).coerceIn(0, n)
        if (next == caret && selected < 0) return
        cur = if (next >= n) -1 else next
        splitRun.moved(base, System.currentTimeMillis())
        refresh()
    }

    private fun refresh() {
        selected = -1
        val r = reading.toString()
        val my = bumpSeq()
        if (r.isEmpty()) {
            clearLive()
            showComposing()
            candidates = emptyList()
            renderCandidates()
            // ⌫ took the whole reading: what its bars showed says nothing about the next one
            clearBarNotes()
            return
        }
        val sl = segLen
        val ctx = if (privateField) "" else compositionContext
        val useZenz = Prefs.zenzEnabled(this)
        val wideSlips = Prefs.wideSlips(this)
        // the kana-first A/B only changes the live conversion (⏎ commits the first candidate)
        val kanaFirst = liveMode && Prefs.kanaFirstLongOn(this)
        Engine.converter?.let { conv ->
            if (conv.config.zenzSlipFixes != wideSlips || conv.config.kanaFirstLong != kanaFirst)
                conv.updateConfig { it.copy(zenzSlipFixes = wideSlips, kanaFirstLong = kanaFirst) }
        }
        val pendLen = if (romajiMode && sl == 0) Romaji.trailingAsciiLen(r) else 0
        if (pendLen > 0) {
            val head = r.substring(0, r.length - pendLen)
            val pend = r.substring(r.length - pendLen)
            if (head.isEmpty()) {
                clearLive()
                showComposing()
                candidates = if (pend == "n") listOf(Candidate("ん", 1, Candidate.Kind.KANA), Candidate("ン", 1, Candidate.Kind.KANA)) else emptyList()
                candidatesFor = r
                candidatesEngine = "ngram"
                renderCandidates()
                return
            }
            val candQuery = if (pend == "n") head + "ん" else head
            if (!liveMode) {
                showComposing()
                worker.execute {
                    if (my != seq) return@execute
                    var engine = "ngram"
                    val cands = runCatching {
                        val conv = Engine.get(applicationContext)
                        if (conv.zenzRanked(candQuery, ctx)) engine = "zenz"
                        conv.candidates(candQuery, ctx)
                            .filter { it.kind != Candidate.Kind.SYMBOL || !isEmojiLike(it.surface) || drawable(it.surface) }
                    }.getOrElse {
                        engine = "fallback"
                        listOf(Candidate(candQuery, candQuery.length, Candidate.Kind.KANA), Candidate(Kana.toKatakana(candQuery), candQuery.length, Candidate.Kind.KANA))
                    }
                    main.post {
                        if (my == seq) { candidates = cands; candidatesFor = r; candidatesEngine = engine; renderCandidates() }
                    }
                }
                return
            }
            val prevLive = if (liveReading == head && liveSegLen == 0) liveCandidate else null
            if (pend != "n" && prevLive != null) {
                // no new conversion: the head's list (set with prevLive) stays the bar for this reading, as before
                candidatesFor = r
                showComposing()
                return
            }
            val eagerComposing = cursorSliding || liveHoldKana || liveCandidate == null ||
                (cur < 0 && r.startsWith(liveReading) && r.length > liveReading.length)
            if (eagerComposing) showComposing()
            worker.execute {
                if (my != seq) return@execute
                var engine = "ngram"
                var liveCand = prevLive
                val cands = runCatching {
                    val conv = Engine.get(applicationContext)
                    if (conv.zenzRanked(candQuery, ctx)) engine = "zenz"
                    val filtered = conv.candidates(candQuery, ctx)
                        .filter { it.kind != Candidate.Kind.SYMBOL || !isEmojiLike(it.surface) || drawable(it.surface) }
                    if (liveCand == null) {
                        liveCand = Converter.pickLiveCandidate(conv.candidates(head, ctx), head.length)
                    }
                    filtered
                }.getOrElse {
                    engine = "fallback"
                    if (liveCand == null) liveCand = Candidate(head, head.length, Candidate.Kind.KANA)
                    listOf(Candidate(candQuery, candQuery.length, Candidate.Kind.KANA), Candidate(Kana.toKatakana(candQuery), candQuery.length, Candidate.Kind.KANA))
                }
                main.post {
                    if (my != seq) return@post
                    candidates = cands
                    candidatesFor = r
                    candidatesEngine = engine
                    liveReading = head
                    liveCandidate = liveCand
                    liveSplitLeft = -1
                    liveSegLen = 0
                    if (!cursorSliding && !liveHoldKana) showComposing()
                    renderCandidates()
                }
            }
            return
        }
        if (!liveMode) {
            showComposing()
            worker.execute {
                if (my != seq) return@execute // a newer keystroke is already queued
                var engine = "ngram"
                val cands = runCatching {
                    val conv = Engine.get(applicationContext)
                    // zenz ranks the sentences before anything is shown (no n-gram first, no swap later)
                    if (sl == 0 && r.length >= 2 && conv.zenz != null && useZenz && !conv.zenzRanked(r, ctx)) {
                        if (my != seq) return@execute
                        val t0 = android.os.SystemClock.uptimeMillis()
                        conv.zenzRerank(r, ctx)
                        if (my != seq) return@execute
                        noteZenzTime(r, t0)
                    }
                    if (sl == 0 && conv.zenzRanked(r, ctx)) engine = "zenz"
                    (if (sl in 1..r.length) conv.segmentCandidates(r, sl, context = ctx) else conv.candidates(r, ctx))
                        .filter { it.kind != Candidate.Kind.SYMBOL || !isEmojiLike(it.surface) || drawable(it.surface) }
                }.getOrElse {
                    engine = "fallback"
                    listOf(Candidate(r, r.length, Candidate.Kind.KANA), Candidate(Kana.toKatakana(r), r.length, Candidate.Kind.KANA))
                }
                main.post {
                    if (my == seq) { candidates = cands; candidatesFor = r; candidatesEngine = engine; renderCandidates() }
                }
            }
            return
        }
        // In live mode: keep showing the live conversion while typing ahead; skip transient hiragana on backspace/split stop,
        // and show plain hiragana while the user is actively sliding to adjust the boundary.
        val eagerComposing = cursorSliding || liveHoldKana || liveCandidate == null ||
            (sl == 0 && cur < 0 && r.startsWith(liveReading) && r.length > liveReading.length) ||
            (liveReading == r && liveSegLen == sl)
        if (eagerComposing) showComposing()
        worker.execute {
            if (my != seq) return@execute
            var engine = "ngram"
            var liveCand: Candidate? = null
            var splitLeft = -1
            var needsZenz = false
            var hasZenz = false
            var unsure = emptyList<IntRange>()
            val cands = runCatching {
                val conv = Engine.get(applicationContext)
                hasZenz = conv.zenz != null
                if (sl in 1 until r.length) {
                    val split = conv.liveSplit(r, sl, context = ctx)
                    val filtered = split.candidates.filter { it.kind != Candidate.Kind.SYMBOL || !isEmojiLike(it.surface) || drawable(it.surface) }
                    liveCand = split.joined ?: filtered.firstOrNull()
                    splitLeft = split.leftSurface.length
                    val left = r.substring(0, sl)
                    val leftRanked = left.length < 2 || conv.zenzRanked(left, ctx)
                    val right = r.substring(sl)
                    val rightCtx = (ctx + split.leftSurface).takeLast(40)
                    val rightRanked = right.length < 2 || conv.zenzRanked(right, rightCtx)
                    needsZenz = useZenz && hasZenz && (!leftRanked || !rightRanked)
                    engine = if (leftRanked && rightRanked && (left.length >= 2 || right.length >= 2)) "zenz" else "ngram"
                    filtered
                } else {
                    val filtered = conv.candidates(r, ctx)
                        .filter { it.kind != Candidate.Kind.SYMBOL || !isEmojiLike(it.surface) || drawable(it.surface) }
                    liveCand = Converter.pickLiveCandidate(filtered, r.length)
                    val ranked = r.length < 2 || conv.zenzRanked(r, ctx)
                    needsZenz = useZenz && hasZenz && !ranked
                    unsure = unsureOf(conv, r, ctx, liveCand, ranked && hasZenz)
                    engine = if (r.length >= 2 && ranked) "zenz" else "ngram"
                    filtered
                }
            }.getOrElse {
                engine = "fallback"
                val fb = listOf(Candidate(r, r.length, Candidate.Kind.KANA), Candidate(Kana.toKatakana(r), r.length, Candidate.Kind.KANA))
                liveCand = fb.first()
                fb
            }
            main.post {
                if (my != seq) return@post
                candidates = cands
                candidatesFor = r
                candidatesEngine = engine
                liveReading = r
                liveCandidate = liveCand
                liveSplitLeft = splitLeft
                liveSegLen = sl
                liveUnsure = unsure
                if (!cursorSliding && !liveHoldKana) showComposing()
                renderCandidates()
                if (!cursorSliding && needsZenz && selected < 0) scheduleLiveZenz(my, r, sl, ctx)
            }
        }
    }

    /** [Converter.unsureSpans] of the live candidate, once zenz has ranked the whole reading (n-gram alone flickers). */
    private fun unsureOf(conv: Converter, r: String, ctx: String, live: Candidate?, ranked: Boolean): List<IntRange> =
        if (!markUnsure || !ranked || live == null || live.consumed != r.length || r.length < 2) emptyList()
        else runCatching { conv.unsureSpans(r, live.surface, ctx) }.getOrDefault(emptyList())

    private fun scheduleLiveZenz(my: Int, r: String, sl: Int, ctx: String) {
        pendingZenzTask?.let { main.removeCallbacks(it); pendingZenzTask = null }
        val task = Runnable {
            if (my != seq || selected >= 0 || cursorSliding) return@Runnable
            pendingZenzTask = null
            worker.execute {
                if (my != seq || cursorSliding) return@execute
                var liveCand2: Candidate? = null
                var splitLeft2 = -1
                var unsure2 = emptyList<IntRange>()
                val cands2 = runCatching {
                    val conv = Engine.get(applicationContext)
                    if (conv.zenz == null) return@execute
                    if (sl in 1 until r.length) {
                        val left = r.substring(0, sl)
                        val leftNeeded = left.length >= 2 && !conv.zenzRanked(left, ctx) && conv.shouldRunLiveZenz(left, ctx)
                        if (leftNeeded) conv.zenzRerank(left, ctx)
                        if (my != seq || cursorSliding) return@execute
                        val leftSurf = Converter.pickLiveCandidate(conv.candidates(left, ctx), left.length)?.surface ?: left
                        val right = r.substring(sl)
                        val rightCtx = (ctx + leftSurf).takeLast(40)
                        val rightNeeded = right.length >= 2 && !conv.zenzRanked(right, rightCtx) && conv.shouldRunLiveZenz(right, rightCtx)
                        if (rightNeeded) conv.zenzRerank(right, rightCtx)
                        if (my != seq || cursorSliding) return@execute
                        if (!leftNeeded && !rightNeeded) return@execute
                        val split2 = conv.liveSplit(r, sl, context = ctx)
                        val filtered2 = split2.candidates.filter { it.kind != Candidate.Kind.SYMBOL || !isEmojiLike(it.surface) || drawable(it.surface) }
                        liveCand2 = split2.joined ?: filtered2.firstOrNull()
                        splitLeft2 = split2.leftSurface.length
                        filtered2
                    } else {
                        if (!conv.shouldRunLiveZenz(r, ctx)) return@execute
                        val t0 = android.os.SystemClock.uptimeMillis()
                        conv.zenzRerank(r, ctx)
                        if (my != seq || cursorSliding) return@execute
                        noteZenzTime(r, t0)
                        val filtered2 = conv.candidates(r, ctx)
                            .filter { it.kind != Candidate.Kind.SYMBOL || !isEmojiLike(it.surface) || drawable(it.surface) }
                        liveCand2 = Converter.pickLiveCandidate(filtered2, r.length)
                        unsure2 = unsureOf(conv, r, ctx, liveCand2, true)
                        filtered2
                    }
                }.getOrNull() ?: return@execute
                main.post {
                    if (my != seq || selected >= 0 || cursorSliding) return@post
                    if (compositionTaken()) { dropComposition("taken"); return@post }
                    val changed = liveCand2?.surface != liveCandidate?.surface || splitLeft2 != liveSplitLeft || liveSegLen != sl ||
                        unsure2 != liveUnsure
                    candidates = cands2
                    candidatesFor = r
                    candidatesEngine = "zenz"
                    liveReading = r
                    liveCandidate = liveCand2
                    liveSplitLeft = splitLeft2
                    liveSegLen = sl
                    liveUnsure = unsure2
                    if (changed && !liveHoldKana) showComposing()
                    renderCandidates()
                }
            }
        }
        pendingZenzTask = task
        main.postDelayed(task, LIVE_ZENZ_DELAY_MS)
    }

    private fun commitCurrent(finishing: Boolean = false) {
        if (romajiMode) Romaji.finalizeTrailingN(reading)
        if (liveMode && !liveHoldKana) commitLive(finishing) else commitKana(finishing)
    }

    private fun commitLive(finishing: Boolean = false) {
        val r = reading.toString()
        if (r.isEmpty()) return
        val sl = segLen
        // Freeze whatever is currently shown so a racing background zenz pass never alters the commit on Enter.
        bumpSeq()
        val pendLen = if (romajiMode && sl == 0) Romaji.trailingAsciiLen(r) else 0
        if (pendLen > 0) {
            val head = r.substring(0, r.length - pendLen)
            val pend = r.substring(r.length - pendLen)
            if (head.isEmpty()) { commitKana(finishing); return }
            val conv = Engine.converter
            val ctx = if (privateField) "" else compositionContext
            val headCand = if (liveCandidate != null && liveReading == head && liveSegLen == 0) liveCandidate
            else if (conv == null) null
            else runCatching { Converter.pickLiveCandidate(conv.candidates(head, ctx), head.length) }.getOrNull()
            val headSurf = headCand?.surface ?: head
            commit(Candidate(headSurf + pend, r.length, headCand?.kind ?: Candidate.Kind.WORD), rank = 0, via = "live", finishing = finishing)
            return
        }
        val live = liveCandidate
        if (live != null && liveReading == r && liveSegLen == sl) {
            val rank = candidates.indexOf(live).let { if (it >= 0) it else 0 }
            commit(live, rank = rank, via = "live", finishing = finishing)
            return
        }
        val conv = Engine.converter
        val ctx = if (privateField) "" else compositionContext
        val c = if (conv == null) null else runCatching {
            if (sl in 1 until r.length) conv.liveSplit(r, sl, context = ctx).let { it.joined ?: it.candidates.firstOrNull() }
            else Converter.pickLiveCandidate(conv.candidates(r, ctx), r.length)
        }.getOrNull()
        if (c != null) commit(c, rank = 0, via = "live", finishing = finishing) else commitKana(finishing)
    }

    private fun commitKana(finishing: Boolean = false) {
        val r = reading.toString()
        commit(Candidate(r, r.length, Candidate.Kind.KANA), rank = -1, via = "kana", finishing = finishing)
    }

    /** [via]: "tap" (tapped in the bar or the panel) or "select" (picked with the cursor, committed by a key). */
    private fun commitCandidate(i: Int, via: String = "select", finishing: Boolean = false) {
        flushEditRuns()
        if (english.glideMode) { english.replaceGlide(i); return }
        if (english.typeSuggest) { english.acceptSuggestion(i); return }
        val c = candidates.getOrNull(i) ?: return
        // tapped / picked in a list kept from before the last edit (its own still on the worker): not for this reading
        if (reading.isNotEmpty() && (!candidatesFit() || c.consumed > reading.length)) return
        if (romajiMode && c.consumed == reading.length) Romaji.finalizeTrailingN(reading)
        commit(c, rank = i, via = via, finishing = finishing)
    }

    /**
     * Ends the composition before the keyboard turns to something else (another layout, the emoji panel, settings, the
     * input view closing): a candidate picked with Space is what the field shows, so that, and when it covers only the
     * start of the reading the rest too, as the kana it is shown as (left composing, the other layout's next text
     * would write over it while [reading] still held it); else the reading as [commitCurrent] does.
     */
    private fun commitComposition(finishing: Boolean = false) {
        if (reading.isEmpty()) return
        if (selected in candidates.indices) {
            commitCandidate(selected, finishing = finishing)
            if (reading.isNotEmpty()) commitKana(finishing)
        } else commitCurrent(finishing)
    }

    /**
     * [via] is logged: "tap" / "select" ([commitCandidate]), "live" (what the live conversion showed, by ⏎ or another
     * key: in the ◀ bar its [rank] is where the joined sentence stands there) or "kana" (the reading as typed, rank -1).
     * [finishing]: the input view is closing; everything stays but the work that only prepares the next bar (the
     * conversion of what is left, the next words), which would run on the worker while the view goes away.
     */
    private fun commit(c: Candidate, rank: Int, via: String, finishing: Boolean = false) {
        flushComposeDelete()
        val ic = currentInputConnection ?: return
        val full = reading.toString()
        val consumedReading = full.substring(0, c.consumed)
        learner.corrections.endRun()
        flushEditRuns()
        // 80 characters are logged (context_long) to try longer zenz contexts later; the engine is given 40
        val beforeLong = ic.getTextBeforeCursor(80, 0)?.toString().orEmpty()
        val before = beforeLong.takeLast(40)
        // the unsure marks the first conversion showed when this was committed (their precision can be read off the log)
        val unsureShown = if (liveCandidate != null && liveReading == full && liveSegLen == 0 && liveUnsure.isNotEmpty())
            liveCandidate!!.surface + "@" + liveUnsure.joinToString(",") { "${it.first}-${it.last}" } else null
        // a next word picked before anything was typed: what it follows is the text right before it
        val nextWord = full.isEmpty()
        val press = barPress?.takeIf { via == "tap" && it.index == rank && android.os.SystemClock.uptimeMillis() - it.at < BAR_PRESS_MS }
        // in the ◀ bar: where the joined sentence (what ⏎ commits) stood, whatever was committed
        val split = segLen in 1 until full.length
        val joinedRank = if (split && liveCandidate != null && liveReading == full && liveSegLen == segLen) liveCandidate?.let { candidates.indexOf(it) } ?: -1 else -1
        barPress = null
        if (nextWord) compositionContext = before
        // /quotes after a shared post link: its query (?s=20) goes first, or the link would still open the post
        if (nextWord && c.source == Candidate.Source.NEXT_WORD) {
            val link = ic.getTextBeforeCursor(URL_CONTEXT, 0)?.toString().orEmpty()
            if (c.surface == Converter.urlNextWord(link)) Converter.urlQueryLength(link).takeIf { it > 0 }?.let { ic.deleteSurroundingText(it, 0) }
        }
        ic.commitText(c.surface, 1)
        learner.trackCompound(full, c, candidates)
        val ts = System.currentTimeMillis()

        // the moves of the boundary before this commit (taken even when nothing is logged: the next commit starts over)
        val moves = splitRun.take()
        var entry: CorrectionTracker.Commit? = null
        if (privateField) learner.corrections.typed(c.surface)
        else {
            entry = learner.learn(c, consumedReading, rank, candidates, ts)
            if (Prefs.loggingEnabled(this)) {
                val topCand = candidates.firstOrNull { it.consumed == c.consumed }
                val top = topCand?.surface
                val id = logIds.next()
                entry.logId = id
                entry.logComp = logIds.composition
                val ev = JSONObject()
                    .put("type", "commit")
                    .put("ts", ts)
                    // ties this line to the corrections / retypes of it (ref_id) and to the rest of its composition
                    .put("id", id)
                    .put("comp", logIds.composition)
                    .put("version", BuildConfig.VERSION_NAME)
                    // which ranking produced the list this was picked from: zenz / ngram (3-gram only) / fallback
                    .put("engine", if (rank < 0) "none" else candidatesEngine)
                    .put("app", currentInputEditorInfo?.packageName ?: "")
                    .put("reading", consumedReading)
                    .put("surface", c.surface)
                    .put("kind", c.kind.name)
                    .put("rank", rank)
                    .put("via", via)
                    .put("top", top ?: JSONObject.NULL)
                    .put("full_reading", full)
                    // how much of full_reading the candidate covered (a prediction covers the typed part)
                    .put("consumed", c.consumed)
                    .put("context_before", before)
                    // what the engine was given as the left context: context_before ends with what the composition
                    // showed (the live conversion from 1.27), which an eval must not see (build_predict_eval.py)
                    .put("engine_context", compositionContext)
                if (beforeLong.length > before.length) ev.put("context_long", beforeLong)
                // the bucket of Converter.candidates the bar's first came from (top is the bar's, after the kana lead)
                topCand?.source?.let { ev.put("top_source", it.name) }
                // moved the boundary before this: where it was (kana from the reading's start; consumed is where it ended)
                moves?.let { ev.put("split_ops", it.ops).put("split_from", it.from) }
                if (touchLog.isNotEmpty()) ev.put("touches", touchLog.toString().trimEnd())
                // which list it came from and what of it was on screen (ConvEval models the bar; this is the phone's)
                ev.put("bar", when {
                    press?.panel == true -> "panel"
                    nextWord -> "next"
                    split -> "split"
                    liveMode -> "live"
                    else -> "plain"
                })
                if (split) ev.put("seg_len", segLen)
                if (split && joinedRank >= 0) ev.put("joined_rank", joinedRank)
                // live conversion on: the ◀ bar is LiveSplit's (off: Converter.segmentCandidates')
                ev.put("live", liveMode)
                ev.put("bar_slots", press?.slots ?: visibleBarSlots())
                if (::candScroll.isInitialized) ev.put("bar_dp", Math.round(candScroll.width / dp))
                if (press != null) {
                    ev.put("tap_x", Math.round(press.x * 100) / 100.0)
                    ev.put("bar_scroll_dp", Math.round(press.scroll / dp))
                    ev.put("press_engine", press.engine)
                    if (press.age >= 0) ev.put("press_age_ms", press.age)
                    // the bar was redrawn under the finger (a zenz pass came in): the commit is not what was pressed
                    if (press.surface != null && press.surface != c.surface) ev.put("press_moved", true)
                }
                unsureShown?.let { ev.put("unsure", it) }
                c.segments?.let { segs -> ev.put("segments", org.json.JSONArray(segs.map { it.second })) }
                c.fullReading?.let { ev.put("predicted_reading", it) }
                if (nextWord) ev.put("next_word", true)
                // which bucket of Converter.candidates it came from (none for the kana or a live commit built here)
                c.source?.let { ev.put("source", it.name) }
                if (!nextWord) {
                    // where the plain reading stood in the bar (-1: not in it), for the kana-first A/B
                    val kanaRank = candidates.indexOfFirst { it.consumed == full.length && it.surface == full }
                    ev.put("kana_rank", kanaRank)
                    ev.put("top_kana", kanaRank == 0)
                    // the bar before this one: the last drawn if this reading's own never was (committed before it came)
                    val prevTop = if (barTopState == "$full/$segLen") prevBarTop else barTop
                    prevTop?.let { ev.put("prev_top", it) }
                    zenzTime?.let { if (it.reading == full) ev.put("zenz_ms", it.ms) }
                    if (c.kind == Candidate.Kind.PREDICTION) seenAt[c.surface]?.let { if (full.startsWith(it)) ev.put("pred_seen_len", it.length) }
                }
                ev.put("ab", abFlags())
                io.execute { log.append(ev) }
            }
            // after the commit's own log line: a "retype" line may point back at an earlier one
            learner.track(entry)
        }

        badReports.committed(c.surface)
        clearLive()
        reading.delete(0, c.consumed)
        setMissedMa(emptySet())
        cur = -1; composeStart = -1
        selected = -1
        if (reading.isNotEmpty()) captureContext()
        keyboard.composing = reading.isNotEmpty()
        if (reading.isEmpty()) { learner.compositionDone(entry); clearTouches() }
        if (finishing) {
            candidates = emptyList(); bumpSeq(); renderCandidates()
        } else if (reading.isNotEmpty()) refresh() else {
            // what the bar offers next follows the text up to and including this commit
            val after = (compositionContext + c.surface).takeLast(URL_CONTEXT)
            candidates = emptyList(); bumpSeq(); renderCandidates()
            showNextWords(after)
        }
    }

    // ---- candidate bar ----

    private fun renderCandidates() {
        barDrawnAt = android.os.SystemClock.uptimeMillis()
        // the bar only needs the first few; the pulled-up panel shows all of them.
        // TextViews are reused between keystrokes instead of being recreated.
        val shownCount = minOf(candidates.size, 40)
        while (barViews.size < shownCount) {
            val tv = candidateView(barViews.size, Candidate("", 0, Candidate.Kind.WORD), false)
            tv.tag = false
            barViews.add(tv)
            candRow.addView(tv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val normalColor = fgColor()
        val enColor = theme.englishText
        for (i in barViews.indices) {
            val tv = barViews[i]
            if (i >= shownCount) {
                if (tv.visibility != View.GONE) tv.visibility = View.GONE
                continue
            }
            val c = candidates[i]
            if (tv.visibility != View.VISIBLE) tv.visibility = View.VISIBLE
            if (tv.text != c.surface) tv.text = c.surface
            val color = if (c.kind == Candidate.Kind.ENGLISH) enColor else normalColor
            if (tv.currentTextColor != color) tv.setTextColor(color)
            val sel = i == selected
            if (tv.tag != sel) {
                tv.tag = sel
                if (sel) {
                    if (theme.glass) tv.background = theme.pillDrawable(12f, insetVDp = 4f)
                    else tv.setBackgroundColor(theme.selectedBg)
                } else {
                    tv.background = null
                }
                // a background may bring padding of its own: keep the gap between candidates
                tv.setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
            }
        }
        val expandVis = when {
            !showExpandButton -> View.GONE
            candidates.isEmpty() -> View.INVISIBLE
            else -> View.VISIBLE
        }
        if (expandButton.visibility != expandVis) expandButton.visibility = expandVis
        updateBarButtons()
        if (clipOpen && candidates.isNotEmpty()) showClips(false)
        if (candidates.isEmpty()) expand(false) else if (expanded) renderPanel()
        if (selected >= 0) barViews.getOrNull(selected)?.let { v -> candScroll.post { candScroll.smoothScrollTo(maxOf(0, v.left - (40 * dp).toInt()), 0) } }
        else if (candidates !== lastRendered) candScroll.scrollTo(0, 0)
        lastRendered = candidates
        noteBarTop()
    }

    companion object {
        private const val LIVE_ZENZ_DELAY_MS = 200L
        /** Cursor updates this soon after a commit are its own echo, not the user moving the cursor. */
        private const val NEXT_WORDS_ECHO_MS = 400L
        /** How much text before the cursor is read for a link (links to posts on X are longer than 40 characters). */
        private const val URL_CONTEXT = 120
        /** A run of ⌫ that deleted at least this many characters of committed text offers "元に戻す". */
        private const val UNDO_DELETE_MIN = 4
        /** How long after our last write an editor showing no composing region means the app ended it. */
        private const val TAKEN_AFTER_MS = 300L
        /** Behind the parts of the live conversion that may be wrong ([Converter.unsureSpans]). */
        val UNSURE_TINT = Color.argb(80, 255, 170, 0)
        /** A press on a candidate counts for the commit that follows within this long. */
        private const val BAR_PRESS_MS = 5000L
        /** At most this many key touches are kept per composition for the log. */
        const val TOUCH_LOG_KEYS = 80
        /** How long the rainbow keeps moving after the last key. */
        private const val RAINBOW_ANIM_MS = 1000L
        private const val UNDO_CHECK_CHARS = 32
        /** How far back ⌫ flicked up looks for a 、。 (with none, it deletes this much). */
        private const val DELETE_TO_STOP_MAX = 200
    }
}
