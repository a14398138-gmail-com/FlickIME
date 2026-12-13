package dev.flickime

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.flickime.engine.UserDictionary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logInfo: TextView
    private lateinit var dictInfo: TextView
    private lateinit var glassSwitch: Switch
    private val log by lazy { CommitLog(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }
        fun text(s: String, size: Float = 15f) = TextView(this).apply { text = s; textSize = size; setPadding(0, pad / 2, 0, pad / 2) }
        fun button(s: String, onClick: () -> Unit) = Button(this).apply { text = s; isAllCaps = false; setOnClickListener { onClick() } }

        col.addView(text("FlickIME", 24f))
        col.addView(text("Mozc辞書を使うフリック入力IMEです。確定した変換（読み→表記）を端末内に暗号化して記録します。パスワード欄とシークレット入力欄では記録も学習もしません。"))
        status = text("")
        col.addView(status)
        col.addView(button("1. キーボードを有効にする") { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) })
        col.addView(button("2. キーボードを切り替える") { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker() })
        val preview = GlassPreview(this).apply {
            params = Prefs.glassParams(this@SettingsActivity)
            transparent = Prefs.glassTransparent(this@SettingsActivity)
            tone = Prefs.glassTone(this@SettingsActivity)
        }
        col.addView(Switch(this).apply {
            text = "リキッドガラス風デザイン"
            isChecked = Prefs.glassTheme(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setGlassTheme(this@SettingsActivity, v) }
        }.also { glassSwitch = it })
        col.addView(Switch(this).apply {
            text = "背景を透過してぼかす（Android 12以降）"
            isChecked = Prefs.glassTransparent(this@SettingsActivity)
            setOnCheckedChangeListener { _, v ->
                Prefs.setGlassTransparent(this@SettingsActivity, v)
                preview.transparent = v
            }
        })
        col.addView(text("ガラスの色調", 15f))
        col.addView(android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
            listOf("自動", "ダーク", "ライト").forEachIndexed { i, label ->
                addView(android.widget.RadioButton(this@SettingsActivity).apply {
                    id = 9200 + i
                    text = label
                    textSize = 15f
                    setPadding(0, 0, (18 * dp).toInt(), 0)
                })
            }
            check(9200 + Prefs.glassTone(this@SettingsActivity))
            setOnCheckedChangeListener { _, id ->
                val t = id - 9200
                Prefs.setGlassTone(this@SettingsActivity, t)
                preview.tone = t
            }
        })
        col.addView(button("ガラスの背景に画像を設定") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
            }, REQ_IMAGE)
        })
        col.addView(button("背景画像を外す") { BackgroundImage.clear(this); toast("背景画像を外しました"); recreate() })

        col.addView(text("ガラスの調整", 20f))
        col.addView(text("100% が初期値です。変更はキーボードを開き直すと反映されます。", 13f))
        col.addView(preview)
        val bars = ArrayList<Pair<String, android.widget.SeekBar>>()
        for ((key, name, max) in GlassParams.fields) {
            val caption = text("")
            fun setCaption(v: Int) { caption.text = "$name: $v%" }
            val bar = android.widget.SeekBar(this).apply {
                this.max = max
                progress = preview.params.get(key)
                setCaption(progress)
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar, v: Int, fromUser: Boolean) {
                        setCaption(v)
                        preview.params = preview.params.with(key, v)
                    }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar) { Prefs.setGlassParams(this@SettingsActivity, preview.params) }
                })
            }
            bars.add(key to bar)
            col.addView(caption); col.addView(bar)
        }
        col.addView(button("ガラスの調整を初期値に戻す") {
            Prefs.setGlassParams(this, GlassParams())
            preview.params = GlassParams()
            bars.forEach { (k, b) -> b.progress = GlassParams().get(k) }
        })
        // flick sensitivity: the slider runs from "low" (40dp) to "high" (6dp)
        val flickCaption = text("")
        fun flickLabel(dpv: Int) {
            val level = when { dpv <= 12 -> "高い"; dpv <= 18 -> "やや高い"; dpv <= 26 -> "標準"; dpv <= 32 -> "やや低い"; else -> "低い" }
            flickCaption.text = "フリック感度: $level（${dpv}dp 動かすとフリック）"
        }
        flickLabel(Prefs.flickThresholdDp(this))
        col.addView(flickCaption)
        col.addView(android.widget.SeekBar(this).apply {
            max = 34
            progress = 40 - Prefs.flickThresholdDp(this@SettingsActivity)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, v: Int, fromUser: Boolean) {
                    flickLabel(40 - v)
                    Prefs.setFlickThresholdDp(this@SettingsActivity, 40 - v)
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
            })
        })
        col.addView(Switch(this).apply {
            text = "長押し削除を句読点で一瞬止める"
            isChecked = Prefs.deleteHitStop(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setDeleteHitStop(this@SettingsActivity, v) }
        })
        col.addView(text("⌫の長押し・左スライドで消していくと、、。「」や改行の手前と、未確定の文字を消し終えて確定済みの文に入るところで少し止まります。そこで指を離せば残りはそのまま。⌫を上にフリックすると前の句読点まで一度に消し、◀▶を上にフリックすると句読点まで移動します。たくさん消したあとは候補バーの「元に戻す」で戻せます。", 13f))
        col.addView(Switch(this).apply {
            text = "ローマ字入力（10列キーボード）"
            isChecked = Prefs.romajiInput(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setRomajiInput(this@SettingsActivity, v) }
        })
        col.addView(text("日本語キーボードを10列のローマ字配列に切り替えます（英字キーボードはそのまま）。q〜pの長押しで数字を入力できます。", 13f))
        col.addView(EditText(this).apply { hint = "ここで試し打ち" })

        col.addView(text("12キーの配置・サイズ調整", 20f))
        col.addView(text("上の「ここで試し打ち」をタップしてキーボードを出したまま動かすと、リアルタイムで確認できます。", 13f))
        var curPad = Prefs.padParams(this)
        var syncingPadUi = false
        val padSliders = ArrayList<() -> Unit>()
        fun addPadRadio(title: String, baseId: Int, labels: List<String>, get: (PadParams) -> Int, set: (PadParams, Int) -> PadParams, hint: String? = null) {
            col.addView(text(title, 15f))
            val rg = android.widget.RadioGroup(this).apply {
                orientation = android.widget.RadioGroup.HORIZONTAL
                labels.forEachIndexed { i, label ->
                    addView(android.widget.RadioButton(this@SettingsActivity).apply {
                        id = baseId + i
                        text = label
                        textSize = 15f
                        setPadding(0, 0, (18 * dp).toInt(), 0)
                    })
                }
                check(baseId + get(curPad))
                setOnCheckedChangeListener { _, id ->
                    if (!syncingPadUi && id >= baseId) {
                        curPad = set(curPad, id - baseId).clamped()
                        Prefs.setPadParams(this@SettingsActivity, curPad)
                    }
                }
            }
            padSliders.add {
                syncingPadUi = true
                rg.check(baseId + get(curPad))
                syncingPadUi = false
            }
            col.addView(rg)
            if (hint != null) col.addView(text(hint, 13f))
        }
        addPadRadio(
            "12キー配列（片手持ち）",
            9300,
            listOf("標準", "左手持ち", "右手持ち"),
            get = { it.handMode },
            set = { p, v -> p.copy(handMode = v) },
            hint = "左手持ちはひらがな3列を左端に寄せ、⌫・◀・␣・⏎を内側、⚙・▶・😊・123を右端にまとめます（右手持ちはその左右反転）。",
        )
        addPadRadio(
            "横幅の寄せ位置（横幅100%未満のとき）",
            9310,
            listOf("中央", "左寄せ", "右寄せ"),
            get = { it.align },
            set = { p, v -> p.copy(align = v) },
        )
        fun addPadSlider(min: Int, maxVal: Int, step: Int = 1, get: (PadParams) -> Int, set: (PadParams, Int) -> PadParams, fmt: (Int) -> String) {
            val caption = text("")
            fun updateCap(v: Int) { caption.text = fmt(v) }
            val bar = android.widget.SeekBar(this).apply {
                max = (maxVal - min) / step
                progress = ((get(curPad) - min) / step).coerceIn(0, max)
                updateCap(get(curPad))
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                        val v = min + p * step
                        updateCap(v)
                        if (fromUser) {
                            curPad = set(curPad, v).clamped()
                            Prefs.setPadParams(this@SettingsActivity, curPad)
                        }
                    }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
                })
            }
            padSliders.add {
                val v = get(curPad)
                bar.progress = ((v - min) / step).coerceIn(0, bar.max)
                updateCap(v)
            }
            col.addView(caption)
            col.addView(bar)
        }
        addPadSlider(PadParams.MIN_HEIGHT_PCT, PadParams.MAX_HEIGHT_PCT, get = { it.heightPct }, set = { p, v -> p.copy(heightPct = v) }) { v ->
            "12キーの高さ: ${v}%（1段約 ${(52 * v / 100f).toInt()}dp）"
        }
        addPadSlider(PadParams.MIN_WIDTH_PCT, PadParams.MAX_WIDTH_PCT, get = { it.widthPct }, set = { p, v -> p.copy(widthPct = v) }) { v ->
            "12キーの横幅: ${v}%"
        }
        addPadSlider(PadParams.MIN_SIDE_PERMILLE, PadParams.MAX_SIDE_PERMILLE, step = 5, get = { it.sidePermille }, set = { p, v -> p.copy(sidePermille = v) }) { v ->
            val midTenths = (1000 - 2 * v) / 3
            "左右ボタンの幅: ${v / 10}.${v % 10}%（ひらがな列各 ${midTenths / 10}.${midTenths % 10}%）"
        }
        addPadSlider(PadParams.MIN_GAP_PCT, PadParams.MAX_GAP_PCT, get = { it.gapPct }, set = { p, v -> p.copy(gapPct = v) }) { v ->
            "キーの隙間: ${v}%"
        }
        addPadSlider(PadParams.MIN_STRIP_DP, PadParams.MAX_STRIP_DP, get = { it.stripExtraDp }, set = { p, v -> p.copy(stripExtraDp = v) }) { v ->
            "下部スライドバーの広さ: +${v}dp"
        }
        col.addView(button("12キーの配置・サイズを初期値に戻す") {
            curPad = PadParams()
            Prefs.setPadParams(this, curPad)
            padSliders.forEach { it() }
        })

        col.addView(text("変換", 20f))
        col.addView(Switch(this).apply {
            text = "zenz（ニューラル変換）で候補を並べ替える"
            isChecked = Prefs.zenzEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setZenzEnabled(this@SettingsActivity, v) }
        })
        col.addView(text("入力が少し止まったときに、文の候補をzenzで並べ替えます。オフにすると電池とメモリを節約できます（キーボードの再起動後に反映）。", 13f))
        col.addView(Switch(this).apply {
            text = "ライブ変換（入力しながら自動変換）"
            isChecked = Prefs.liveConversion(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setLiveConversion(this@SettingsActivity, v) }
        })
        col.addView(text("打鍵中はn-gramで即時変換し、手が止まるとzenzで自然な表現に整えます。未確定中の削除・途中タップ・スペースキーの左右スライドでひらがな表示に戻り、次の入力や指を離したタイミングで再変換します。", 13f))
        col.addView(Switch(this).apply {
            text = "自信のない部分に色を付ける"
            isChecked = Prefs.markUnsure(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setMarkUnsure(this@SettingsActivity, v) }
        })
        col.addView(text("ライブ変換で、2番目の候補とほぼ同じくらいありえて書き方が違う部分の背景を薄いオレンジにします（zenzで整えたあと、読み全体のときだけ）。確定する前に見直す目安です。", 13f))
        col.addView(Switch(this).apply {
            text = "確定した直後に次の語を予測する"
            isChecked = Prefs.nextWordPrediction(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setNextWordPrediction(this@SettingsActivity, v) }
        })
        col.addView(text("確定すると、その語のあとに前に打った語を候補バーに出します。候補をゴミ箱へドラッグすると、その語は予測に出なくなります。直前にコピーした文字があるときは、そのチップを優先します。", 13f))
        col.addView(Switch(this).apply {
            text = "次の語の予測に助詞・助動詞も出す"
            isChecked = Prefs.nextWordParticles(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setNextWordParticles(this@SettingsActivity, v) }
        })
        col.addView(text("オフにすると「は」「です」「ました」などは出さず、名詞や動詞などだけを出します。", 13f))
        col.addView(Switch(this).apply {
            text = "隣のキーの打ち間違いも直す"
            isChecked = Prefs.wideSlips(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setWideSlips(this@SettingsActivity, v) }
        })
        col.addView(text("隣のキーを押した打ち間違い（ひほん→日本）、同じキーの別の方向へのフリック（きょお→今日）、わ・まと゛の押し違いを直した候補を、zenzが自然だと判断したときだけ2番目に出します。zenzを使っているときだけ働きます。", 13f))
        col.addView(text("長い読みはひらがなを先頭に", 15f))
        col.addView(android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
            listOf("切", "入", "日替わり").forEachIndexed { i, label ->
                addView(android.widget.RadioButton(this@SettingsActivity).apply {
                    id = 9400 + i
                    text = label
                    textSize = 15f
                    setPadding(0, 0, (18 * dp).toInt(), 0)
                })
            }
            check(9400 + Prefs.KANA_FIRST_LONG_VALUES.indexOf(Prefs.kanaFirstLong(this@SettingsActivity)))
            setOnCheckedChangeListener { _, id ->
                Prefs.KANA_FIRST_LONG_VALUES.getOrNull(id - 9400)?.let { Prefs.setKanaFirstLong(this@SettingsActivity, it) }
            }
        })
        col.addView(text("ライブ変換で、zenzがひらがなを1番目にした3文字以上の読みは、ひらがなを先頭にします（変換は2番目）。日替わりは効果を確かめるため、1日おきに入と切を切り替えます。", 13f))
        val custom = Engine.customZenz(this)
        col.addView(text(if (custom.exists()) "使用中: 読み込んだモデル（${custom.length() / 1_000_000} MB）" else "使用中: 標準のモデル（zenz-v3.2-small）", 13f))
        col.addView(button("zenzモデルを読み込む（.gguf）") {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, REQ_ZENZ)
        })
        if (custom.exists()) col.addView(button("標準のモデルに戻す") {
            confirm("読み込んだzenzモデルを削除して、標準のモデルに戻しますか？") {
                Thread { custom.delete(); Engine.reloadZenz(this); runOnUiThread { toast("標準のモデルに戻しました"); refresh() } }.start()
            }
        })

        col.addView(text("ユーザー辞書", 20f))
        col.addView(text("候補に出なかった語を区切って確定（例: 思想史＋学）すると、読み全体の単語として自動で登録されます。", 13f))
        col.addView(text("Gboardの書き出し（zip / dictionary.txt）、Google日本語入力・Mozcの書き出し、MS-IMEのtxt、「読み<TAB>単語」のテキストを読み込めます。", 13f))
        dictInfo = text("")
        col.addView(dictInfo)
        // manual registration
        val readingIn = EditText(this).apply { hint = "読み（ひらがな）"; isSingleLine = true }
        val wordIn = EditText(this).apply { hint = "単語"; isSingleLine = true }
        col.addView(readingIn); col.addView(wordIn)
        val found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val searchIn = EditText(this).apply { hint = "登録語を検索（読み・単語）"; isSingleLine = true }
        fun showFound() {
            found.removeAllViews()
            for (w in userDict().search(searchIn.text.toString(), 50)) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                row.addView(text("${w.surface}（${w.reading}）"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(button("削除") {
                    userDict().remove(w.reading, w.surface); saveDict(); showFound(); refresh()
                })
                found.addView(row)
            }
        }
        col.addView(button("辞書に登録") {
            val r = dev.flickime.engine.Kana.toHiragana(readingIn.text.toString().trim())
            val w = wordIn.text.toString().trim()
            when {
                r.isEmpty() || w.isEmpty() -> toast("読みと単語を入力してください")
                // checked before add(): it answers only false, which used to read as "already registered"
                r.length > UserDictionary.MAX_READING -> toast("読みは ${UserDictionary.MAX_READING} 文字までです")
                !UserDictionary.isTypeableReading(r) -> toast("読みはひらがな・ー・半角英数字で入力してください")
                !UserDictionary.isStorable(w) -> toast("単語にタブや改行は使えません")
                userDict().add(r, w) -> { saveDict(); readingIn.setText(""); wordIn.setText(""); toast("「$w」を登録しました"); refresh(); showFound() }
                else -> toast("すでに登録されています")
            }
        })
        col.addView(searchIn)
        searchIn.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) = showFound()
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
        })
        col.addView(found)
        showFound()

        col.addView(button("辞書をインポート") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }, REQ_IMPORT)
        })
        col.addView(button("ユーザー辞書を削除") {
            confirm("インポートした単語をすべて削除しますか？") {
                userDict().clear(); UserDictStore.clear(this); refresh()
            }
        })

        col.addView(text("英語モードで手打ちした、なぞり入力の単語リストにない英単語は自動で登録され、次からなぞり入力で出るようになります。", 13f))
        col.addView(button("登録した英単語を削除") {
            confirm("自動登録した英単語をすべて削除しますか？（再起動後に反映）") { UserWordsStore.clear(this); GlideStore.clear(this); refresh() }
        })

        col.addView(text("定型文", 20f))
        col.addView(text("キーボードの候補バーの定型文ボタン（紙のアイコン）を押すと、ここで登録したテキストがそのまま入力されます。", 13f))
        val snippetIn = EditText(this).apply { hint = "登録するテキスト（改行も可）"; setText(SnippetStore.load(this@SettingsActivity).firstOrNull().orEmpty()) }
        col.addView(snippetIn)
        col.addView(button("定型文を保存") {
            val t = snippetIn.text.toString()
            SnippetStore.save(this, if (t.isEmpty()) emptyList() else listOf(t))
            toast(if (t.isEmpty()) "定型文を消しました" else "保存しました")
        })

        col.addView(text("クリップボード", 20f))
        col.addView(text("コピーしたテキストは、候補バー左のコピー履歴ボタン（クリップボードのアイコン）から呼び出せます（最大30件＋固定したもの、端末内に暗号化して保存）。パスワード管理アプリなどが「機密」としてコピーしたものは保存しません。", 13f))
        col.addView(button("クリップボード履歴を削除") {
            confirm("クリップボード履歴をすべて削除しますか？") { ClipStore.clear(this); toast("削除しました") }
        })

        col.addView(text("候補バー", 20f))
        col.addView(text("候補を何段で並べるか（縦画面のとき。横画面とフローティングは1段）。2段以上では、入らない候補は右端の下向き矢印の一覧に出ます。", 13f))
        col.addView(android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
            for (n in 1..3) addView(android.widget.RadioButton(this@SettingsActivity).apply {
                id = 9100 + n; text = "${n}段"; textSize = 16f
                setPadding(0, 0, (24 * resources.displayMetrics.density).toInt(), 0)
            })
            check(9100 + Prefs.barRows(this@SettingsActivity))
            setOnCheckedChangeListener { _, id -> Prefs.setBarRows(this@SettingsActivity, id - 9100) }
        })
        col.addView(Switch(this).apply {
            text = "候補バーの右端に候補一覧ボタン（下向き矢印）を出す"
            isChecked = Prefs.expandButton(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setExpandButton(this@SettingsActivity, v) }
        })
        col.addView(text("消しても、候補バーを上にスワイプすれば一覧が開きます（下にスワイプで閉じる）。", 13f))

        col.addView(text("遊び", 20f))
        col.addView(Switch(this).apply {
            text = "変換前の文字を虹色に光らせる（流れる）"
            isChecked = Prefs.rainbowComposing(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setRainbowComposing(this@SettingsActivity, v) }
        })
        col.addView(text("入力中の文字に色を付けて送り直します。流れるのは打っている間だけで、手を止めて1秒たつと色はそのまま止まります（文字が変わるたびに候補を出し直すアプリで、候補のタップが効かなくならないように）。アプリによっては色が付かなかったり、少し重くなったりします。", 13f))

        col.addView(text("確定ログ", 20f))
        col.addView(Switch(this).apply {
            text = "確定ログを記録する"
            isChecked = Prefs.loggingEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setLoggingEnabled(this@SettingsActivity, v) }
        })
        logInfo = text("")
        col.addView(logInfo)
        col.addView(button("ログを書き出す（JSONL・復号済み）") {
            val name = "flickime-log-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".jsonl"
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream" /* any other type makes the picker append its own extension (.jsonl.json) */; putExtra(Intent.EXTRA_TITLE, name)
            }, REQ_EXPORT)
        })
        col.addView(button("ログを削除") {
            confirm("確定ログをすべて削除しますか？") { log.clear(); refresh() }
        })
        col.addView(button("学習履歴をリセット") {
            confirm("変換の学習履歴をリセットしますか？") {
                Engine.converter?.history?.clear(); HistoryStore.clear(this); GlideStore.clear(this); toast("リセットしました")
            }
        })
        col.addView(text("書き出したファイルは暗号化されていません。扱いに注意してください。ログの鍵はこの端末のキーストアにあり、アプリを削除すると暗号化ログは読めなくなります。", 13f))
        col.addView(text("辞書: Mozc dictionary_oss（BSD / IPAdic）・SudachiDict（Works Applications, Apache License 2.0）・mecab-ipadic-NEologd（Apache License 2.0）、英単語: JMdict（EDRDG, CC BY-SA 4.0）、wordfreq（CC BY-SA 4.0）、言語モデル: Wikipedia（CC BY-SA）・Tatoeba（CC BY 2.0 FR）・llm-jp-corpus v3 のWeb文（zenz-v2.5-dataset経由、ODC-BY / Common Crawl利用規約）・おーぷん2ちゃんねる対話コーパス（稲葉通将, Apache-2.0）、zenz-v3.2-small（三輪敬太, CC BY-SA 4.0）、llama.cpp（MIT）", 12f))
        col.addView(button("ライセンス表記を見る") {
            val body = runCatching { assets.open("licenses.txt").bufferedReader().use { it.readText() } }.getOrDefault("")
            val tv = TextView(this).apply { text = body; textSize = 12f; setTextIsSelectable(true); setPadding(pad, pad / 2, pad, pad / 2) }
            android.app.AlertDialog.Builder(this).setTitle("ライセンス").setView(ScrollView(this).apply { addView(tv) })
                .setPositiveButton("閉じる", null).show()
        })
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.startsWith(packageName) == true
        status.text = "状態: " + (if (enabled) "有効" else "未有効") + " / " + (if (current) "使用中" else "未選択")
        dictInfo.text = "登録語数: ${userDict().size} 語 / 自動登録した英単語: ${UserWordsStore.load(this).size} 語"
        logInfo.text = "記録件数: ${log.count()} 件（${log.sizeBytes() / 1024} KB）"
    }

    /** The IME's live dictionary if the engine is loaded, otherwise a copy read from storage. */
    private fun userDict(): UserDictionary = Engine.converter?.userDict ?: (cachedDict ?: UserDictionary().also {
        it.load(UserDictStore.load(this)); cachedDict = it
    })
    private var cachedDict: UserDictionary? = null

    private fun importDictionary(uri: android.net.Uri) {
        Thread {
            val result = runCatching {
                val bytes = contentResolver.openInputStream(uri)!!.use { UserDictionary.readLimited(it, 64 * 1024 * 1024) }
                val words = UserDictionary.parse(UserDictionary.decode(UserDictionary.unzipIfNeeded(bytes)))
                val dict = userDict()
                var added = 0
                synchronized(dict) { words.forEach { if (dict.add(it.reading, it.surface, it.posId)) added++ } }
                UserDictStore.save(this, dict.serialize())
                words.size to added
            }
            runOnUiThread {
                result.onSuccess { (read, added) ->
                    toast(if (read == 0) "単語が見つかりませんでした" else "$read 語を読み込み、$added 語を追加しました")
                }.onFailure { e -> toast(if (e is dev.flickime.engine.DictionaryTooLargeException) "ファイルが大きすぎます" else "読み込みに失敗しました") }
                refresh()
            }
        }.start()
    }

    /** Copies a .gguf model in (checked by its magic bytes) and switches the keyboard to it. */
    private fun importZenz(uri: android.net.Uri) {
        toast("読み込み中…")
        Thread {
            val dst = Engine.customZenz(this)
            val tmp = java.io.File(filesDir, "zenz-custom.tmp")
            val ok = runCatching {
                contentResolver.openInputStream(uri)!!.use { i ->
                    val head = ByteArray(4)
                    if (i.read(head) != 4 || String(head, Charsets.US_ASCII) != "GGUF") return@runCatching false
                    tmp.outputStream().use { o ->
                        o.write(head)
                        val buf = ByteArray(1 shl 16); var total = 4L
                        while (true) { val n = i.read(buf); if (n < 0) break; total += n; if (total > 600_000_000L) return@runCatching false; o.write(buf, 0, n) }
                    }
                }
                tmp.renameTo(dst)
            }.getOrDefault(false)
            if (!ok) tmp.delete() else Engine.reloadZenz(this)
            val loaded = ok && Engine.converter?.zenz != null
            runOnUiThread {
                toast(when { !ok -> "GGUF のモデルファイルではありません"; loaded -> "zenzモデルを切り替えました"; else -> "読み込みましたが、キーボードの次の起動で使われます" })
                refresh()
            }
        }.start()
    }

    private fun saveDict() {
        val text = userDict().serialize()
        Thread { UserDictStore.save(this, text) }.start()
    }

    private fun confirm(msg: String, ok: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK") { _, _ -> ok() }.setNegativeButton("キャンセル", null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    @Deprecated("simple activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_IMAGE && resultCode == RESULT_OK && uri != null) {
            Thread {
                val ok = runCatching { BackgroundImage.save(this, contentResolver.openInputStream(uri)!!.use { UserDictionary.readLimited(it, 50 * 1024 * 1024) }) }.getOrDefault(false)
                runOnUiThread {
                    if (ok) {
                        Prefs.setGlassTheme(this, true)
                        Prefs.setGlassTransparent(this, false)
                        toast("背景画像を設定しました")
                        recreate()
                    } else toast("画像を読み込めませんでした")
                }
            }.start()
            return
        }
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK && uri != null) { importDictionary(uri); return }
        if (requestCode == REQ_ZENZ && resultCode == RESULT_OK && uri != null) { importZenz(uri); return }
        if (requestCode == REQ_EXPORT && resultCode == RESULT_OK && uri != null) {
            Thread {
                val r = runCatching { contentResolver.openOutputStream(uri)!!.use { log.exportTo(it) } }.getOrNull()
                // the size, to compare with the file where it was saved (a 12/13 export arrived cut at 512 KiB)
                runOnUiThread { toast(if (r != null) "${r.first} 件（${(r.second + 1023) / 1024} KB）を書き出しました" else "書き出しに失敗しました") }
            }.start()
        }
    }

    companion object {
        private const val REQ_EXPORT = 1
        private const val REQ_IMPORT = 2
        private const val REQ_ZENZ = 7
        private const val REQ_IMAGE = 3
    }
}
