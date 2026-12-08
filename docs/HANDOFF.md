# 引き継ぎメモ（Claude Code 用）

このリポジトリで作業を続ける AI 向けのメモ。最初にこれと `AGENTS.md` を読むこと。

## 前提
- FlickIME は作者 1 人（POCO F7）だけが使う、Android 用の日本語フリック IME。
- 依頼ごとに次の流れで進めている:
  1. 変更する
  2. `app/build.gradle.kts` の versionCode / versionName を 1 つ上げる（いまは 1.40）
  3. `./gradlew -q testDebugUnitTest assembleDebug` でテストとビルドを通す
  4. コミットして main に push する
  5. APK を作者に渡す
- 会話は日本語でする。結論から書き、平易な言葉で説明する。
- コミットメッセージは英語で書き、末尾に作業したモデルの Co-Authored-By 行を付ける。
- `eval/`、`out/`、作者のログ（*.jsonl / *.txt）、ツイートで学習したモデルは、作者の私的なデータ。コミットにも返答にも書き写さない。

## 1.40 = zenz が直しを 3 つから選ぶ・同じキーの別方向も直す（12/08）
- **zenz が選ぶ直しを 1 → 3 つに**（`Converter.zenzSlipCandidates = 3`、`slipRepairs`）: n-gram で元の文より自然な直し（別の変換になるもの）を上位 3 つまで、それぞれ「直した読み」で zenz に採点させ、いちばん自然なものを出す（n-gram の 1 番は意図と違うことが多い: ひほん → 資本 が 日本 より先）。読みが同じ直しは 1 回の採点にまとめる。4 つにすると各種類 0.5 pt ほど上がるが、zenz の並べ替え（直しの判定を待ってから出る）が 1.39 相当より 8〜12% 遅くなるので 3 にした（3 なら 2〜6%）。
- **同じキーの別方向のフリック**（い⇄う、きょお → 今日）を既定オン（`flickSlipPenalty = 2000`、zenz の判定があるときだけ）。1000 だとほかの種類の直しが枠を取られて 2〜4 pt 下がった。わ のキーに ー を足した（右フリック。`KeySlips`、らんめん → らーめん）。
- **左文脈（直前に確定した語を n-gram の文頭の代わりに使う）は入れたが既定は切**（`Converter.leftWord`、`leftContext = 0`、CommitLearner / ReplayLearner が設定）。ログの確定の約半分（12/04 / 12/07 dev 55 / 44%）で効く条件はそろうが、zenz がすでに前の文を読んでいるので変換は良くならなかった（zenz あり: one 95.3 / 94.3% で同じ、top1 87.4 / 86.1 → 87.4 / 85.9%。zenz なしでも one ±0.2、top1 ±0.5 pt でどのモードも誤差）。使うなら直すこと（別セッションのレビュー）: 直しの採点は左文脈なし、キャッシュのキーにモードとペアの設定が入っていない、ペアのボーナスが `pairs` を読むが確定をまたいだ組は `nexts` に入っている（1.37）、ReplayLearner は次の語の確定を左文脈にしない（アプリはする）。
- **レビュー（別セッション、Savant 10 並列）で見つかった不具合を直した:**
  - ゛ が効かなかった位置（`missedMa`）が、そのあとに打った文字の後ろへずれていた（すみ+゛+せん → すみせんま を試していた）。`Converter.missedAfterEdit` で、ちょうどその位置に打った文字の前に残す。1.39 のま・わ⇄゛ の直しは、ずれのため ゛ が最後の打鍵のときしか効いていなかった（SlipEval は位置を直接渡すので測れていなかった）。
  - `slipReadings` で、゛ が効かなかった位置への ま / わ の挿入を最初に置く（濁音の多い読みで上限 8 / 12 個に切られていた）。
  - 学習（履歴の版が変わる）と `lmWeight` の変更で、直しのキャッシュ（`slipCache` / `slipListCache`）も消す。zenz なしの候補の並びは、ログで 12/04 の 7 / 34,133 件、12/07 の 11 / 44,428 件が変わる（2〜3 番目の直しが出る・消える。AJIMEE・口語は全件一致）。
  - zenz が途中で止められた直しの採点を「直しなし」と記録していたのをやめた（次にもう一度並べ替える）。設定「隣のキーの打ち間違いも直す」を切り替えたら zenz の判定を消す。`shouldRunLiveZenz` の `ngramSentences` をロックの中で呼ぶ。
  - 直していないもの: SlipEval の ま・わ⇄゛ の作り方に、実際には ゛ が効く文字のあとに「効かなかった ゛」を置く例が混じる。SlipEval は部分確定を `e.reading` で採点する（ConvEval とアプリは `e.typed`）。
- **SlipEval のダンプに直しの種類**（`repairKind`: f / k / d / m / w）と直した読みのハッシュを足した。K、種類ごとの追加ペナルティ、しきい値をあとから振れる。
- **計測（dev、zenz あり、1.39 → 1.40）:**
  - 12/04: 付け忘れ top2 48.6 → 51.4%（top1 14.5 → 16.1%）、隣のキー 40.2 → 42.9%（10.1 → 10.2%）、ま・わ⇄゛ 60.7 → 61.4%（33.3 → 33.9%）、同じキーの別方向 0 → 35.4%（0 → 8.0%）、noise 2.4 → 3.2%、noise1 0.3%（同じ）。
  - 12/07: 付け忘れ 50.2 → 50.8%（15.7 → 15.9%）、隣のキー 40.9 → 42.8%（14.7 → 15.1%）、ま・わ⇄゛ 61.6 → 61.3%（33.4 → 33.6%）、別方向 0.4 → 38.3%（→ 11.5%）、noise 3.0 → 3.3%、noise1 0.0%（同じ）。
  - ConvEval log 12/04 one 95.3 → 95.2%（1 件）、top1 87.4%（同じ）、12/07 one 94.3% / top1 86.1%（同じ）。AJIMEE・口語は同じ。
  - test（1 回だけ）: 12/04 付け忘れ 51.3 → 51.8%（top1 17.3 → 18.0%）、隣のキー 38.8 → 41.1%（12.9 → 13.7%）、ま・わ⇄゛ 61.5 → 61.1%（35.7%）、別方向 → 40.0%（14.1%）、noise 3.4%（同じ）、noise1 0%。12/07 付け忘れ 44.9 → 47.5%（15.0 → 14.9%）、隣のキー 35.3 → 37.7%（11.0 → 11.6%）、ま・わ⇄゛ 55.3 → 55.8%（25.4 → 25.2%）、別方向 → 30.9%（9.9%）、noise 4.9 → 5.4%、noise1 0.3%（同じ）。ConvEval log test は 12/04 one 94.7% / top1 86.6%、12/07 95.0% / 85.6% で 1.39 と同じ。
  - 速さ（PC、zenz だけを走らせて、同じ時間帯に並べて）: AJIMEE 443 → 468 ms/件、口語 199 → 202 ms/件（1.39 相当 = K 1・別方向切）。
- 実機で見ること: 別方向の直し（い⇄う など）が邪魔な 2 番目になっていないか。ま・わ⇄゛ の直しが、゛ のあとに続けて打っても出るようになったか。

## 1.39 = 隣のキー・わ⇄゛の打ち間違いを zenz で判定して直す（12/08）
- **何をするか:** 打ち間違いを直した候補（`Converter.slipRepair`）を、zenz が「直した読み」で採点する（「案 A」）。直した読みでの zenz の総合点（n-gram × `zenzWeight` + NLL）が、打ったとおりの読みの最良の文より 1 以上よいと 2 番目（`zenzSlipShow = -1`）、3 以上よいと 1 番目（`zenzSlipFirst = 3`、元の 1 番目は 2 番目へ）。zenz に見せる直しは n-gram で元の文より自然なもの（`zenzSlipGate = 0`）の最良 1 つ。zenz が出さないと決めたときは、従来の狭い直し（゛゜小 の付け忘れ・ま⇄゛、n-gram で `slipPenalty` 以上）を今までどおり 2 番目に出す（従来の分は減らさない）。
- **直せる打ち間違いを広げた:**
  - 隣のキー（上下左右、同じフリック方向。`KeySlips`、`keySlipPenalty = 1000`）。かなの 3×4 の並びはどの持ち方でも同じ。12/07 のログで、変換前に消して打ち直した 1 文字違い 96 件のうち 47 件がこれ（斜め 8 件、同じキーの別方向 23 件、離れたキー 11 件）。斜め（`diagSlipPenalty`）と別方向（`flickSlipPenalty`）は入れてあるが既定は切（-1）。
  - わ⇄゛（わ は ゛ の右）: ま⇄゛ と同じ 3 通り（`waSlipFixes`）。゛ が効かなかった位置には ま と わ の両方を試す。
  - ラティスの付け忘れの仕組み（`build(slips = true)` + `nBestOneFix`、直しは 1 か所だけ）を、1 文字の置き換え一般にした（`slipForms`）。
- **zenz の判定が出るまで**（ライブ変換の最初の表示、zenz なし）は狭い直しだけ（`ngramWideSlips = false`）。n-gram だけで広い直しを出すと、正しく打った読みに間違った直しが出る割合が 12/04 dev で 1.5 → 9.5% になったため。zenz なしでは候補の並びが 1.38 と全件一致（`GoldenDump`、ログ 12/04 + AJIMEE + 口語 / 12/07）。
- 設定「隣のキーの打ち間違いも直す」（`Prefs.wideSlips`、既定オン）を切ると `zenzSlipFixes = false`（1.38 と同じ）。
- **物差し（`tools/predeval/slip.sh`、`SlipEval`）:** 打ち間違いの種類ごと（`SLIP_KINDS`: mark / key / maw / flick / diag）に top1 / top2 / bar、正しく打った読みの `noise`（バーに間違った直し）と `noise1`（それが 1 番目）。zenz あり（`ZENZ_LIB`）ならアプリと同じく zenz で並べてから候補を出す。`SLIP_DUMP=FILE` で 1 件ごとの zenz の差・n-gram の差を書き出し、しきい値をあとから振れる（`EVAL_ZENZ_SLIP_SHOW=1e9` と緩い `EVAL_ZENZ_SLIP_GATE` で回す）。設定は `EVAL_KEY_SLIPS` `EVAL_KEY_SLIP_PENALTY` `EVAL_WA_SLIPS` `EVAL_ZENZ_SLIPS` `EVAL_ZENZ_SLIP_GATE/SHOW/FIRST` `EVAL_NGRAM_WIDE` `EVAL_DIAG_SLIP_PENALTY` `EVAL_FLICK_SLIP_PENALTY`。
- **計測（dev、zenz あり、zenz-tweets）:** 1.38 → 1.39。
  - 12/04: 付け忘れ top2 48.4 → 48.6%（top1 2.8 → 14.5%）、隣のキー 0 → 40.2%（top1 0 → 10.1%）、ま・わ⇄゛ 33.3 → 60.7%（top1 0.2 → 33.3%）、noise 1.5 → 2.4%、noise1 0 → 0.3%。
  - 12/07: 付け忘れ 50.2%（top1 15.7%）、隣のキー 40.9%（14.7%）、ま・わ⇄゛ 61.6%（33.4%）、noise 3.0%、noise1 0.0%（1.38 の zenz ありは測っていない。zenz なしの 1.38 は 49.0 / 0 / 35.7%、noise 1.9%）。
  - しきい値の比較（12/04 / 12/07、gate 0）: 2 番目に出す差を 0 にすると top2 は付け忘れ 47 / 49、隣のキー 45 / 47、ま・わ 62 / 62% まで上がるが、間違った直しが 7.8 / 6.8%。1 番目に上げる差を 2 にすると top1 は 26 / 29、24 / 26、47 / 47% だが間違った 1 番目が 0.3 / 0.2%。gate を 1000 / 2000 に上げると、zenz に回す割合（正しく打った読みの 30% → 16〜19% → 10〜12%）とともに top2 が 1〜4 pt 下がる。
  - 変換（ConvEval）: log 12/04 one 95.4 → 95.3%（1 件）、top1 87.2 → 87.4%、12/07 one 94.3%（同じ）、top1 86.0 → 86.1%、AJIMEE / 口語は同じ。予測（PredEval）は zenz を使わないので同じ。
  - test（1 回だけ、zenz あり、1.38 → 1.39）: 12/04 付け忘れ top2 49.8 → 51.3%（top1 1.8 → 17.3%）、隣のキー 0 → 38.8%（0 → 12.9%）、ま・わ⇄゛ 32.3 → 61.5%（0.2 → 35.7%）、noise 2.0 → 3.4%、noise1 0 → 0%。12/07 付け忘れ 44.4 → 44.9%（4.0 → 15.0%）、隣のキー 0.2 → 35.3%（0.2 → 11.0%）、ま・わ⇄゛ 30.4 → 55.3%（0.1 → 25.4%）、noise 4.4 → 4.9%、noise1 0 → 0.3%。ConvEval log 12/04 one 94.7% / top1 86.6%（同じ）、12/07 one 95.1 → 95.0%、top1 85.7 → 85.6%（どちらも 1 件）。
  - 速さ（PC、zenz だけを走らせて）: AJIMEE 372 → 399 ms/件、口語 177 → 171 ms/件。直しを zenz に見せるとき（正しく打った読みの約 3 割）に、直した読みでの採点が 1 回増える。
- 実機で見ること: 1 番目が直しに変わる場面（スペース・確定で直しが入る）が邪魔でないか。邪魔なら `zenzSlipFirst` を上げるか、設定で切る。zenz の後で 2 番目が入れ替わるちらつき（ライブ変換）。

## 1.38 = 次の語の予測に助詞・助動詞も出す（12/08）
- 作者の指示で「とりあえず出してみる」。`Converter.nextWordFilter` の既定を `1 → 0`。設定「次の語の予測に助詞・助動詞も出す」（`Prefs.nextWordParticles`、既定オン）を切ると 1.37 と同じ（filter=1）。
- 計測（PredEval、244dp）: dev 12/04 `ksr 7.5 → 7.7%`（`ksr_new 3.3 → 3.4%`、`zq_fill 64.1 → 79.1%`、`zq_prec 5.4 → 5.1%`）、12/07 `12.8 → 13.7%`（`3.8 → 4.7%`、`62.4 → 80.7%`、`8.3 → 13.3%`）。test（1 回だけ）12/04 `13.5 → 14.2%`（`ksr_new 5.0 → 5.8%`、`zq_fill 82.8%`、`zq_prec 11.8%`）、12/07 `7.7 → 8.4%`（`-2.3 → -1.7%`、`76.0%`、`10.5%`）。`conv1` ほかは同じ。
- 実機で見ること: バーに出る回数が 2 割ほど増える。邪魔なら設定で切る。

## 1.37 = 確定直後の次の語の予測（ゼロクエリ、「他の OSS IME から」の 8）（12/08）
- **何をするか:** 確定して読みが空になったら、その語のあとに前に打った語を候補バーに出す（Mozc の user_history_predictor の考え方）。タップするとその語を確定し、続けてその次の語を出す。キーを押す・カーソルを動かす（確定のエコー 400ms 以降）・モードを変えると消える。
- **学習（`UserHistory.learnNext` / `nexts`、`CommitLearning.Word` / `learnPairs(before=)`）:** 変換の並べ替えに使う語ペア（`pairs`）とは別の表 `nexts`（「前の語 → 次の語の読みと表記 → 回数」）に覚える。変換の候補には一切使わないので、`one` などは変わらない（`golden.sh` で前後の候補の並びが全件一致）。覚えるのは、1 回の入力の中の隣り合う語と、前の入力の最後の語 → 次の入力の最初の語（間に何も入っていないとき＝入力開始時の文脈がその語で終わるとき。アプリは `CommitLearner`、評価器は `ReplayLearner` で同じ判定）。保存は `q` 行（5 列なので 1.36 以前は読み飛ばす）。最近覚えたものが後ろに来る順で保存し、出す順は回数→新しさ。
- **出し方（`Converter.nextWords`）:** 文脈の末尾に一致する最長の「前の語」で引く。助詞・助動詞など辞書が予測に使わない品詞（`predict_ids.txt` にない左 ID）は出さない（作者が助詞の末尾予測を切っているため。`nextWordFilter = 1`）。1 打で済む語、ゴミ箱で消した語（`history.block`）も出さない。最大 6 個。📋・フローティング・定型文のボタンは残し、その右に並べる（直前にコピーしたチップがあるとき・パネルを開いているときは出さない）。設定「確定した直後に次の語を予測する」（既定オン）。ログの commit 行には `next_word: true` が付く。
- **評価器（`PredEval`）:** 前の確定の直後（前のイベントが部分確定でなく、文脈がその表記で終わる）の対象と、途中で予測をタップした直後に、`nextWords` の見える分（バー幅 380 − ボタン 136 = 244dp、`ZQ_BAR_DP`）から、残りの読みと表記の先頭に一致する最長の語をタップする（1 打）。`zq=`（使った対象の割合）と `zq_taps=` を出す。`EVAL_ZQ=0` で従来と同じ数値（12/04 dev ksr 7.0%、12/07 dev 12.0%）。
- **計測（dev、zenz なしの PredEval）:**
  - 採用した設定: 12/04 `ksr 7.0% → 7.5%`（`ksr_new 2.8 → 3.3%`、`zq=3.2%`）、12/07 `ksr 12.0% → 12.8%`（`ksr_new 3.2 → 3.8%`、`zq=4.0%`）。`conv1` は同じ（67.7% / 67.9%）。
  - 比べた設定（バー幅 380dp で計測）: 入力をまたぐ組だけ覚える 7.3 / 12.3%、2 回以上見た語だけ 7.3 / 12.4%、かな 1〜2 文字も出さない（filter=2）7.6 / 12.7%、**助詞・助動詞も出す（filter=0）7.9 / 13.7%**（244dp では 7.7 / 13.7%）。filter=0 の伸びは大きいが、作者の方針（助詞は出さない）に合わせて入れていない。作者が望めば `nextWordFilter = 0` にするだけ。
  - 出しすぎの目安（`zq_fill` = 確定直後にバーに何か出た割合、`zq_prec` = 出たときにタップされた割合。どちらも dev、244dp）: 採用した設定 12/04 `fill 64.1% / prec 5.4%`、12/07 `62.4% / 8.3%`。助詞・助動詞も出す（filter=0）と 12/04 `79.1% / 5.1%`、12/07 `80.7% / 13.3%`。`saved` `hit` `first1` `conv1` はどの設定でも同じ（打ちながらの予測と変換には触れないため）。
  - test（採用した設定で 1 回だけ）: 12/04 `ksr 12.8% → 13.5%`（`ksr_new 4.5 → 5.0%`、`zq=3.3%`）、12/07 `ksr 7.1% → 7.7%`（`ksr_new -2.8 → -2.3%`、`zq=2.7%`）。`conv1` は同じ（71.7% / 66.4%）。
  - テスト: `NextWordTest`（5 件）と `CommitLearningTest` の 2 件を追加し、計 120 件（110 件合格、10 件は `ZENZ_LIB` / `ZENZ_MODEL` 未設定のスキップ、失敗 0）。
- **実機で確かめること:** 確定のエコーでバーが消えないか（400ms）、チャットで送信（⏎）した直後の表示、絵文字・📋 パネルとの重なり、候補をゴミ箱へ送ったときの残りの表示。

## 1.36 = 左手持ちパターン1・片手配置と寄せ位置（12/08, `174aca4`）
- **片手持ち 12 キー配列と寄せ位置（`PadParams.kt` / `KeyboardView.kt` / `CommitLog.kt` / `SettingsActivity.kt` / `PadParamsTest.kt`）:**
  - `PadParams.handMode`（`0=標準`, `1=左手持ち(パターン1)`, `2=右手持ち`）と `PadParams.align`（`0=中央`, `1=左寄せ`, `2=右寄せ`）および `keyBounds12()` を追加し、シングルトン `Layouts.kana` / `Layouts.number` を壊さず動的に列配置を変更できるようにした。
  - 左手持ち（パターン1）はひらがな 3 列を左端に詰め、内側列（`col3`）に `⌫ / ◀ / ␣ / ⏎`、右端列（`col4`）に `⚙ / ▶ / 😊 / 123` を配置（`◀` は常に `▶` の左）。数字パッド側も同様のパターン1配置に対応。
  - `KeyboardView` で横幅 100% 未満時の `contentLeft` を寄せ位置に対応させ、左右端列でのフリックポップアップを画面内にクランプ（`drawFlickPopup`）。
  - 設定画面の「12キーの配置・サイズ調整」に配列・寄せ位置の `RadioGroup` を追加（「ここで試し打ち」を開いたままリアルタイム反映）。
  - テスト: `PadParamsTest` 6/6 合格を含む計 113 件実行（103 件合格、10 件は `ZENZ_LIB` / `ZENZ_MODEL` 未設定時のスキップ、失敗 0）。

## 1.35 = 変換精度（Savant 1.4 並列探索の統合）（12/08, `75f1876`）
- **変換・予測・ライブ変換の統合（`Converter.kt` / `FlickIMEService.kt` / `ConverterTest.kt`）:**
  - `zenzWeight = 0.15f`、`zenzGenPenalty = -2000`、`reorder()` 内の `historyRankKey()`（一致した学習履歴の優先順位維持）を採用。
  - `candidates()` で余剰 N-best 経路と読み先頭が一致する接頭語変換候補を `reorder()` 後に追加し、部分確定の到達性を改善。
  - `Converter.shouldRunLiveZenz`（`liveZenzSkipPicks = 3`）を追加し、`scheduleLiveZenz()` で不要な背景推論を削減。
  - 計測結果（`zenz=on` dev）: `12/04 dev` `top1 86.4% → 87.2%`、`mrr 0.901 → 0.905`、`taps 1.16 → 1.13`、`miss 1.3% → 1.0%` / `12/07 dev` `taps 1.15 → 1.12`、`miss 1.5% → 1.0%` / `PREDEVAL ksr 6.7% → 7.0%` / `KANAFIRST conv top1 90.4% → 91.3%`（一時ワークツリー・`exp/savant-*` ブランチは整理済み）。

## 1.34 = 12キーのサイズ調整スライダー（12/07, `a86cc80`）
- **`PadParams.kt` / `KeyDef.col12` / `FlickIMEService.prefListener` / `SettingsActivity.kt` / `PadParamsTest.kt`:**
  - 12 キーの高さ・横幅・左右ボタン幅・キーの隙間・下部スライドバーの広さを「ここで試し打ち」を開いたままリアルタイム調整できる 5 本の SeekBar と初期値リセットボタンを追加。

## 1.33 = 削除左スライド加速・コンパクト化・カーソル速度調整（12/07, `891975f`）
- **`CursorSlider.kt` / `KeyboardView.kt` / `CursorSliderTest.kt`:**
  - `⌫` キーの左スライドで削除速度と連打バーストが加速する処理（`bsSliding` / `bsAccel`）を追加。
  - 12 キーの基準サイズ・余白を詰め（`rowHeightDp = 52f`, `mH = 2.2dp`, `mV = 2.6dp`, `edgePad = 2dp`）、指の動きの速さに合わせてカーソル移動量を調整する `CursorSlider`（5/5 合格）をスペーススライド・`◀▶` 長押しスライド・下部スライドバーへ導入。

## 1.32 = 10列ローマ字試作（凍結中）・12キー比率と下部バー調整（12/07, `4ab480a`）
- **`Romaji.kt` / `Layouts.romaji` / `Prefs.romajiInput` / `RomajiTest.kt`:**
  - 10 列 4 段ローマ字入力（`Prefs.romajiInput`、既定値オフ・9/9 合格）を追加（**作者要望により現在凍結中**）。
  - 12 キー左右ボタン列を `SIDE = 0.205f` に広げ、下部カーソルスライド領域を拡大。

## 1.31 = 英語なぞり入力の精度向上 + zenz LSE 計算高速化（12/07）
- **Savant 1.4 並列探索の統合（`GlideDecoder.kt` / `GlideDecoderTest.kt` / `zenz_jni.cpp`）:**
  - **英語グライド入力（`exp/savant-glide` より採用）:** 長さ窓の調整（`LEN_MIN = 0.6f`, `LEN_MAX = 1.5f`）・始点/終点キー中心からのアンカー距離コスト（`ANCHOR_W = 0.6f`）・2 次ベジェ角丸めテンプレート（`CORNER_CUT = 0.35f`、ホットループ内ゼロ確保維持）および回帰テスト `roundedCornersDecode` を統合。
    - `GlideBenchTest`（`n=577, sigma=0.3`）: `top1 78.7% → 90.6%`（**+11.9pt**）、`top3 89.4% → 98.1%`（**+8.7pt**）、`1ms/word`。
    - 高ノイズ汎化（`GLIDE_N=1200, GLIDE_SIGMA=0.35, n=1135`）: `top1 73.5% → 85.8%`、`top3 87.8% → 96.0%`、`1ms/word`。
    - 個人語彙学習（`personal`）`42.0% → 90.7%` が `62.7% → 93.0%`、日常一般語（`general`）`78.2% → 87.7%`。
  - **`zenz` JNI（`exp/savant-zenz` より採用）:** `dist_stats()` の全語彙 log-sum-exp を `exp(double)` → 4 倍展開 `expf`（和は `double` 維持で LSE 差 ~1e-7）へ変更し、NLL ループで取得済み logits ポインタを再利用。`dist_stats` パス単体で約 25% 高速化、`casual` / `ajimee` / `12/04 dev` の `CONVEVAL` 精度は完全一致。
  - **補足（見送り記録・`exp/savant-decay`）:** 学習履歴の時間減衰・未選択予測整理の 3 仮説は、`NOZENZ` で改善に見えても `zenz=on` で `miss` 倍増や `KANAFIRST` 後退が起きたため不採用とした。

## 1.30 = ライブ変換中の文章途中タップで区切り変更＋ひらがな戻り（12/07）
- **文章途中タップ時の読み位置マッピング（`Converter.kt` / `FlickIMEService.kt` / `ConverterTest.kt` / `SettingsActivity.kt`）:**
  - `Converter.surfaceToReadingOffset` を追加し、ライブ変換表示中の未確定文の途中をタップした際に `liveCandidate.segments`（および複数文字文節内の比例補間／セグメント情報なし時のフォールバック）を使って表記オフセットから対応するひらがな読みの境界位置を逆算できるようにした。
  - `FlickIMEService.onUpdateSelection` でライブ変換文中の途中タップを検知すると、`cur` を算出した境界位置へ移し、`liveHoldKana = true` にして入力欄をひらがな表示（前半ハイライト＋タップ位置カーソル）へ戻しつつ、候補バーにはその区切りの候補を表示する（文末タップ時は全文ライブ変換に戻る）。
  - `ConverterTest` に `surfaceToReadingOffsetMapsBoundariesAndMidSegments` テストを追加。

## 1.29 = ライブ変換中の削除でもひらがな表示に戻す（12/07）
- **削除時のひらがな一時戻り（`FlickIMEService.kt` / `SettingsActivity.kt`）:**
  - `liveHoldKana` 状態を追加し、ライブ変換オン中に未確定文字列へ `⌫` を行ったときはひらがな表示へ戻して 1 文字ずつ確実に消せるようにした（候補選択中の `⌫` も含む。次の文字入力・濁点／小書き変換・スライド終了で自動的にライブ変換へ復帰、そのまま `Enter` を押せば表示中のひらがなを確定）。
  - 削除中も候補バー側には更新された候補（および 200ms 停止後の `zenz` 候補）を引き続き表示する。

## 1.28 = ライブ変換のスライド区切り調整中はひらがな表示に改善（12/07）
- **スライド中のひらがな一時表示（`KeyboardView.kt` / `FlickIMEService.kt` / `SettingsActivity.kt`）:**
  - `KeyboardView.Listener.onCursorSlide(active)` と下端スライドストリップの開始・終了通知を追加し、ライブ変換オン中にスペーススライド・`◀▶` 長押し／スライド・下端ストリップ横スライドをしている間（指を離すまで）は入力欄をひらがな表示（前半ハイライト＋1 文字等速のひらがなカーソル位置）に切り替えるようにした。
  - スライド中も候補バー側には現在位置で区切ったライブ変換候補をリアルタイムにプレビューし、指を離した瞬間にその区切りで入力欄を即座にライブ再変換（停止 200ms 後の `zenz` 反映にも対応）する。

## 1.27 = ライブ変換モード + スペーススライド文節区切り（12/07）
- **設定トグル（`CommitLog.kt` / `SettingsActivity.kt`）:**
  - `Prefs.liveConversion`（初期値 `false`）と設定画面の「ライブ変換（入力しながら自動変換）」スイッチを追加。オフ時は従来と完全に同一動作。
- **n-gram 即時ライブ変換＋停止後 `zenz` 再順位（`FlickIMEService.kt` / `Converter.kt`）:**
  - 打鍵中は高速な n-gram 変換（数 ms）だけで未確定欄にリアルタイム表示（予測候補ではなく読み全体の最有力変換 `Converter.pickLiveCandidate` を表示）。直前変換に後続文字を継ぎ足して表示するため、打鍵ごとのひらがな点滅も抑止した。
  - 手が止まって 200ms 経過するとバックグラウンドで `zenzRerank` を実行し、より自然な文があれば候補と表示を差し替える（途中で追加入力・削除・Enter 確定すれば即キャンセルし、画面に表示中の文をそのまま確定する）。
  - スペースキー押下時は表示中のライブ変換先頭候補を飛ばして 2 番目から巡回し、入力欄内タップによるカーソル移動はひらがなと漢字の文字数ズレによる誤判定をガードした。
- **スペーススライド等でのカーソル位置文節区切り（`Converter.liveSplit` / `FlickIMEService.kt` / `ConverterTest.kt`）:**
  - 未確定中にスペースキースライド（または `◀▶`）で境界 `k` を動かすと、`Converter.liveSplit` により `[0..k]` と `[k..n]` に分けてそれぞれ変換し、未確定欄を `[前半の変換]|[後半の変換]` でライブ再変換（前半ハイライト＋境界位置へカーソル移動）。停止後 200ms で左右それぞれの `zenz` も反映。
  - `ConverterTest` に `pickLiveCandidate` と `liveSplit`（境界変更・全境界不変条件）のテストを追加。

## 1.26 = カーソル移動の入力欄貫通を防止（12/07）
- **入力欄内クランプ制御（`CursorMover.kt` / `FlickIMEService.kt` / `CursorMoverTest.kt`）:**
  - スペースキースライド・`◀▶` のタップ／長押し／スライド・下端ストリップでのカーソル移動（`Action.CursorLeft` / `CursorRight` / `Left` / `Right`、未変換時）について、生の `DPAD_LEFT` / `DPAD_RIGHT` キー送信を原則やめ、`getSurroundingText`（API 31+）または `getTextBeforeCursor` / `getTextAfterCursor` / `getSelectedText` から周辺テキストウィンドウを取得して書記素（`BreakIterator`）単位で `InputConnection.setSelection()` を行うように変更した（`TYPE_NULL` の端末アプリ等のみ従来の DPAD 送信を維持）。
  - テキストの先頭・末尾や空欄では `MoveAction.Stay` として無操作で止め、Android のフォーカス探索による他ビュー／ボタンへの貫通を防止した。選択範囲がある場合は進行側の端へ収縮し、非同期エディタでの連続スライド向けに 100ms の楽観的ペンディング位置追跡も入れた。
  - 下端ストリップの上下移動（`Action.CursorUp` / `CursorDown`）についても、単一行入力欄（`TYPE_CLASS_TEXT` 非複数行など）やドキュメントの先頭・末尾では DPAD 上下を送らないようにガードした。
  - 純粋ユニットテスト `CursorMoverTest` を追加し、境界停止・選択範囲収縮・サロゲートペア／結合文字／CRLF・オフセット計算・連続スライド・上下移動ガードを検証。

## 1.25 = 打ち忘れ厳密探索 (`nBestOneFix`) + バイト完全一致の約 2.8 倍高速化（12/07）
- **打ち忘れ補正の強化（`Converter.kt` / `ConverterTest.kt`）:**
  - `forgotMarkFix()` の `nBest(24)` 後段フィルタを、状態数 `{0, 1}` の 2 状態前向き DP ＋ 後ろ向き A* (`nBestOneFix`) へ置き換え、0 回修正・2 回以上修正の経路に押し出されていた 1 回修正経路を漏れなく列挙するようにした。
  - 打ち忘れ対象 (`fixedReading`) にも `learnedCost` と `userDict` 参照を適用し、`forgotPenalty = 300` と設定した（先頭候補 `FIRST_SENTENCE` は 1 位に固定し、補正候補は 2 位 `REPAIR` に維持）。
- **バイト完全一致の高速化・省メモリ化（`Converter.kt` / `UserHistory.kt` / `Dictionary.kt`）:**
  - OpenCode（`deepseek-v4.1-flash`）の JFR プロファイルから特定したホットスポットを統合（出力は `golden.sh` で 1 バイトの差異もない完全一致を確認済み）:
    - `candidates()` で `tailCompletions()` を 1 回だけ計算して `predictions()` に渡し、v1.24 で発生していた二重計算を解消。`dictPredCache` 上限も 64 → 512 に拡張。
    - `UserHistory` に二段マップ (`scoreByReading` / `pairByFirst` + `scoresFor()`) を持たせ、ホットパスでの `"$r\t$s"` キー文字列生成を排除。`build()` でも学習済み語の長さが一致しない辞書項目 (`Dictionary.surfaceLen()`) で `dict.surface()` 生成を省略。
    - `nBestOneFix()` の作業配列を `Converter` インスタンスの再利用プール化（`synchronized(this)` 内）＋ `fixedReading` 非存在時の早期リターン。
    - `lmScore` / `lmScoreOf` に `history.hasPairs()` ガードを追加。
- **計測結果（`v1.24 -> v1.25`、`test` は凍結版で 1 回のみ実施）:**
  - **`golden.sh`（出力 100% バイト一致、NOZENZ 3 回中央値）:**
    - set1 (`log=eval ajimee casual`, 34,133 calls): `64,180ms -> 22,819ms`（**2.81 倍高速化**）
    - set2 (`12/06`, 37,051 calls): `65,998ms -> 23,679ms`（**2.79 倍高速化**）
  - **`SLIPEVAL`:**
    - 12/04 `dev`: `top2 44.2% -> 47.2%` / `bar 43.0% -> 46.0%` / `noise 0.9% -> 1.5%` / `ms 1.5 -> 1.6`
    - 12/04 `test`: `top2 42.3% -> 49.6%` / `bar 41.9% -> 49.3%` / `noise 1.6% -> 2.1%` / `ms 2.5 -> 1.5`
    - 12/06 `dev`: `top2 43.5% -> 50.0%` / `bar 42.4% -> 49.1%` / `noise 1.6% -> 2.1%` / `ms 1.4 -> 1.4`
    - 12/06 `test`: `top2 39.5% -> 46.0%` / `bar 39.2% -> 45.5%` / `noise 1.4% -> 2.1%` / `ms 2.5 -> 1.3`
  - **`CONVEVAL` (`zenz=on`):**
    - 12/04 `dev`: `one 95.4%` / `top1 86.4%` / `miss 1.3%`（維持）
    - 12/04 `test`: `one 94.7%` / `top1 85.8%` / `miss 1.2%` / `ms/item 128 -> 113`
    - 12/06 `dev`: `one 94.7%` / `top1 85.8%` / `miss 1.1%`（維持）
    - 12/06 `test`: `one 95.1% -> 95.0%` / `top1 86.2%` / `miss 1.0%` / `ms/item 128 -> 113`
    - `ajimee` (`88.5% / 85.9%`, `ms/item 348 -> 327`)・`casual` (`100.0% / 93.5%`)・`PREDEVAL`・`KANAFIRST` すべて維持（`PREDEVAL test` 時間も 11.4s→8.4s / 14.2s→9.5s に短縮）。

## 1.24 = 末尾補完の予測合流 + 低確信変換のかな優先（12/06）
- **並列探索の監査と採用結果:**
  - **予測変換（`exp/overnight-pred` より採用・`Converter.kt`）:** `tailPos` の既定値を `1 -> 0` にし、`tailCompletions()` を常に計算して通常の予測枠（上限 4）へも流しつつ、独立スロット `TAIL_FIRST` でも提示するようにした（候補バー幅を圧迫せずに未学習語などの打鍵削減率を引き上げ）。
  - **かな優先判定（`exp/overnight-kana` より採用・`Converter.kt` / `ConverterTest.kt`）:** `kanaFirstCostGap = 3000`・`kanaFirstZenzGap = 4.0f` と `conversionFarBehind()` を追加。ひらがな文が最良で、かつ最有力な漢字変換が単語コスト差 `>= 3000` かつ `zenz` スコア差 `>= 4.0` で大きく劣る場合に限り、3 文字以上の読みでもかなを先頭に維持する（`zenz` 無効時は従来どおり）。
  - **打ち忘れ補正（`exp/overnight-slip` 監査結果・見送り）:** `S.REPAIR` を先頭へ出す案は `12/04 CONVEVAL dev top1` を `-1.0pt`（86.4% → 85.4%）押し下げ、先頭維持＋`小`マージン緩和でも `SLIPEVAL` 誤爆率 `noise` が許容量を超えた（`1.2%` / `2.2%`）ため、`slipFix()` は v1.23 のまま据え置いた。
- **計測結果（すべて `zenz=on`、v1.23 → v1.24、`test` は凍結版で 1 回のみ実施）:**
  - `PREDEVAL`:
    - 12/04 `dev`: `ksr 6.4% -> 6.7%`（`ksr_new 2.2% -> 2.5%`）、`saved 7.5% -> 8.0%`、`conv1 67.7%`（維持）
    - 12/04 `test`: `ksr 11.9% -> 12.4%`（`ksr_new 3.4% -> 4.1%`）、`saved 12.9% -> 13.5%`、`conv1 71.5%`（維持）
    - 12/06 `dev`: `ksr 10.4% -> 10.9%`（`ksr_new 2.5% -> 3.1%`）、`saved 11.6% -> 12.4%`、`conv1 70.9%`（維持）
    - 12/06 `test`: `ksr 10.2% -> 10.9%`（`ksr_new 0.9% -> 1.9%`）、`saved 14.2% -> 14.9%`、`conv1 65.3%`（維持）
  - `KANAFIRST`:
    - 12/04 `dev`: `first 87.3% -> 89.3%`（`wrong 51 -> 36`）、`kana 79.0% -> 86.3%`、`conv top1 90.4%`（維持）
    - 12/04 `test`: `first 88.2% -> 89.6%`（`wrong 41 -> 30`）、`kana 84.1% -> 89.9%`、`conv top1 89.4%`（維持）
    - 12/06 `dev`: `first 88.0% -> 89.6%`（`wrong 52 -> 37`）、`kana 82.8% -> 89.2%`、`conv top1 89.7%`（維持）
    - 12/06 `test`: `first 87.2% -> 88.6%`（`wrong 54 -> 41`）、`kana 79.7% -> 86.5%`、`conv top1 89.8% -> 89.4%`
  - `CONVEVAL`:
    - 12/04 `dev`: `one 95.4%` / `taps 1.16` / `top1 86.4%` / `mrr 0.901` / `miss 1.3%`（完全一致）
    - 12/04 `test`: `one 94.7%` / `taps 1.13` / `top1 85.8%` / `mrr 0.897` / `miss 1.2%`
    - 12/06 `dev`: `one 94.7%` / `taps 1.13` / `top1 85.8%` / `mrr 0.897` / `miss 1.1%`
    - 12/06 `test`: `one 95.3% -> 95.1%` / `taps 1.10` / `top1 86.6% -> 86.2%` / `mrr 0.903 -> 0.900` / `miss 1.0%`
    - `ajimee` (`one 88.5%`, `top1 85.9%`)・`casual` (`one 100.0%`, `top1 93.5%`)（完全一致）

## 1.23 = 変換精度向上 + 下端スライド領域の上下操作・目印表示（12/06）
- **変換精度（`Converter.kt` / `LetterSpell.kt`）:**
  - `zenzWeight` を `0.30f -> 0.20f` に調整し、`zenz` の文脈スコアを 1〜2 文目選択により効くようにした。
  - `candidates()` の候補配置・救済を改善（4 件超過の `ALT_SENTENCE` を `DEFERRED_ALT` に回して欠落防止、単文節読みでも `ALT_SENTENCE` を追加、2 文節時の `FIRST_WORD(1)` 救済で部分確定の到達性を改善、`DEFERRED_ALT` を `PREFIX` より前へ）。
  - `align()` に `LetterSpell.lookup`・全角/大文字小文字同一視の ASCII 照合・`JaNumbers.at` / `JaNumbers.man` を追加し、英数字混じり文節のアラインメントと学習切れを改善（AJIMEE の `MI6` 等を救済）。
  - `reorder()` に `reorderZenzGap = 3.0f` を導入し、文全体の一致履歴があっても現文脈で `zenz` が強く不自然（差 3.0 超）と判定する候補は先頭へ強制浮上させない。
  - 計測結果（すべて `zenz=on`、ホールドアウト `test` は最終コードで 1 回のみ実施）:
    - 12/04 `log dev` (`n=830`): `one 95.1% -> 95.4%`、`taps 1.19 -> 1.16`、`vis 93.3% -> 93.8%`、`top1 85.3% -> 86.4%`、`mrr 0.894 -> 0.901`、`miss 1.6% -> 1.3%`、`part vis 33.3% -> 40.7%`、`KANAFIRST 86.3% -> 87.3%`
    - 12/04 `ajimee` (`n=200`): `one 87.5% -> 88.5%`、`taps 3.51 -> 3.33`、`vis 87.4% -> 88.4%`、`top1 84.8% -> 85.9%`、`mrr 0.878 -> 0.887`、`miss 6.6% -> 6.1%`
    - 12/04 `casual` (`n=50`): `one 100.0%`、`top1 93.5%`、`miss 0.0%`（維持）
    - 12/04 `log test` (`n=830`, 参考・1.15 比): `one 94.7%`、`taps 1.15 -> 1.13`、`vis 93.1%`、`top1 85.3% -> 85.8%`、`mrr 0.894 -> 0.898`、`miss 1.6% -> 1.2%`、`part vis 23.1%`、`KANAFIRST 87.9% -> 88.2%`
    - 12/06 `log dev` (`n=1022`): `one 94.3% -> 94.7%`、`taps 1.17 -> 1.13`、`vis 92.7% -> 93.2%`、`top1 85.2% -> 85.8%`、`mrr 0.892 -> 0.898`、`miss 1.6% -> 1.1%`、`part vis 22.9% -> 28.6%`
    - 12/06 `log test` (`n=1020`, `8bc151f` 比): `one 95.3% -> 95.3%`、`taps 1.10 -> 1.10`、`vis 93.8% -> 93.8%`、`top1 86.0% -> 86.6%`、`mrr 0.899 -> 0.903`、`miss 1.2% -> 1.0%`、`part vis 22.2% -> 29.6%`、`PREDEVAL ksr 10.7% -> 10.2%`
- **下端スライド領域（`Layouts.kt` / `FlickIMEService.kt`）:**
  - `Action.CursorUp` / `Action.CursorDown` を追加し、未変換確定中（`reading.isEmpty()`）に限り `DPAD_UP` / `DPAD_DOWN` を送信。
  - キーボード下端の余白ストリップを軸ロック付き 2D スライド（横 `12dp`・縦 `24dp` 刻み）にし、フローティング時は無効化。
  - `dispatchDraw` でストリップ中央やや上（システムジェスチャーバーを避けた位置）に横バーと左右 `‹ ›` シェブロン、余白 `>= 24dp` 時に上下 `⌃ ⌄` シェブロンの目印を描画（待機時 alpha 95 / 操作時 alpha 195、フレーム毎のアロケーションなし）。

## 1.17 = 高速化（Antigravity の「1.16」パッチ）＋ cloud の 1.16（削除のログ）（12/05、push 済み）
- 両方とも 1.15 から分かれた別の 1.16 だったので、マージして 1.17 にした。下は高速化パッチの説明（パッチに付いていたもの）と、cloud 側での確かめ直し。
- **エンジン（起動・打鍵変換レイテンシ）:**
  - `Dictionary`: ひらがな＋`ー` の 1 文字・遅延 2 文字プレフィックス範囲索引、逐次絞り込み（`prefixStart`/`prefixStep`/`exactAt`）、ゼロ確保の補完走査・LM ハッシュ計算。
  - `LanguageModel`: 1 段線形補間＋ギャロッピング二分探索、`deqTable[256]` 事前計算、非ボクシング `unigramCost` / 文字列連結なしの `hash`/`knows`。
  - `Converter` / `UserHistory`: `build()` の再利用配列＋`rid` 重複排除、`nBest()` のプリミティブ二分ヒープ化、L1 常駐 1024 スロット LM トライグラムキャッシュ、`slipFix()` のキャッシュ非汚染化＋下界枝刈り、`dictPredictions()` のゼロ確保上位 8 件抽出＋LRU キャッシュ、`align()` の高速化。
  - `JaNumbers` / `Kana`: 初期化の直接ループ化＋先頭 1〜2 文字 O(1) 棄却、テーブル高速パースとフラット配列参照。
- **英語グライド（`GlideDecoder` / `EnglishTyping`）:**
  - `26×26` フラットバケット（`ln(rank+10)` 事前計算）、プリミティブ配列によるゼロ確保形状照合、`hypot`→`sqrt`/二乗距離化、厳密な分枝限定法、先頭文字ごと 26 バケットの遅延ソート。
- **zenz JNI（`zenz_jni.cpp` / `Zenz.kt` / `Converter.zenzRerank` / `FlickIMEService`）:**
  - プレフィックス木バッチ採点と貪欲経路探索を統合した `nativeScoreAndGenerate`（分岐時は一致先頭 KV を `llama_memory_seq_cp` で再利用し、再トークン化一致時は `genNll` も再利用）、`dist_stats` による LSE/argmax 1 パス化、`llama_batch` 再利用、`llama_set_abort_callback` による連打時の即時キャンセル（`Zenz.cancel()`）。
- **Android UI / 起動 / I/O（`Theme` / `KeyboardView` / `EmojiPanel` / `FlickIMEService` / `Engine` / `CommitLog`）:**
  - ガラス描画 `LinearGradient` / `GlassBackdrop` シェーダキャッシュ、キー矩形キャッシュ＋ゼロ確保 `onDraw()`＋デッドゾーン微小移動の冗長再描画抑止、絵文字・グライド初期化の `io` オフロードと `Engine` ロック分離、`renderCandidates()` 差分更新、KeyStore `SecretKey` キャッシュ。
- **cloud での確かめ直し（1.15 と比べて。11/23–28 のログ・AJIMEE・口語）:**
  - zenz なし: `golden.sh`（ログを学習つきで全確定・1 キーごと再生、AJIMEE、口語の 32,381 回）で**完全一致**。33.1 → 15.7 秒（2.1 倍）。
  - zenz あり（PC 用 libzenzjni を両方の zenz_jni.cpp から作り直して比較）: **完全一致ではない**。AJIMEE・口語 4,206 回中 3 回、ログ dev 870 件中 3 件で並びが変わる（zenz の計算の順・再利用で、僅差の候補が入れ替わる）。
    - 口語: one 98.0 → 100%、top1 93.5 → 95.7%（傘かして → 傘貸して）。AJIMEE: one 89.5 → 89.0%、top1 87.9 → 87.4%（各 1 件）。ログ dev: one 97.7 → 97.6%（1 件、正解が 1 → 2 番目）、taps 1.07 のまま。差し引きほぼ同じなので採用。
    - 速さ（zenz あり、ms/件）: 口語 134 → 118、AJIMEE 277 → 215、ログ dev 96 → 79。
  - 実機で確かめること: 連打したときの zenz の中断（`Zenz.cancel()`。中断した回は n-gram の並びのまま。キャッシュには残らない）、ガラスの描画、絵文字・グライドの初期化を io に移した影響。
- **パッチに付いていた検証結果（「精度劣化ゼロ」は zenz なしについて。zenz ありは上のとおり数件変わる）:**
  - `GoldenDump`（zenz なし、AJIMEE + 口語 4,206 回）: `18,535 ms → 7,215 ms`（**2.57x**、`cmp` バイト完全一致）。
  - `ConvEval`（zenz なし）: AJIMEE 200 `49 → 11 ms/item`（**4.45x**、精度完全一致）、口語 50 `36 → 10 ms/item`（**3.60x**、精度完全一致）。
  - `ConvEval`（zenz あり、`zenz.gguf`）: 口語 50 `404 → 302 ms/item`（`one=98.0% top1=93.5%` 維持）、AJIMEE 20 件 `936 → 828 ms/item`（`one=85.0% top1=80.0%` 維持）。
  - Gradle `BenchTest`: round 0 `32.4 → 2.9 ms`（worst `659 → 35 ms`）、round 2 `10.1 → 1.9 ms`（**5.2x**）。
  - Gradle `GlideBenchTest`: `bench` `9.0s (15ms/w) → 0.94s (1ms/w)`（**9.6x**、`top1=78.7% top3=89.4%` 維持）、`personal` `23.9s → 2.42s`（**9.9x**、`42.0% → 90.7%` 維持）。
  - `OptimizationEquivalenceTest`（zenz 実機統合含む全 6 件）および `./gradlew -q testDebugUnitTest assembleDebug`（ARM64 NDK ビルド含む）通過済み。

## 1.15（12/05、GitHub main に push 済み）
- **採用して統合（DeepSeek V4.1 Flash Free が実装、zenz あり `dev` / `test` で検証）:**
  - **調査 9（同じ区切りの文字数予算＋別の 1 語目を接戦時のみ先に出す）:** 同じ区切り方をする別の文は 1 つ目だけ無条件で残し、続く同区切り候補は累計文字数予算（`singleSegmentCharBudget = 10`）を超えると末尾（`DEFERRED_ALT`）へ回す（`ALT_SENTENCE` の上位枠を別区切りや予測に空ける）。あわせて `RUNNER_UP` の `closeSecond` 判定を共通化し、接戦でないときの別の 1 語目も末尾へ回す。
    - 単体（zenz あり dev）: `log one 94.8 → 94.9%`、`taps 1.20 → 1.19`、`miss 1.8 → 1.6%`、`part vis=33.3%`（維持）／`AJIMEE one=87.5%`・`top1=84.8%`／口語 `100% / 93.5%`／`ksr=6.4%`／`KANAFIRST first=86.3% wrong=52`。
  - **調査 10（品詞のつながり＝構造コストで崩れた別の文を末尾へ回す）:** `Dictionary.entry()` でアロケーションなしに辞書引きし、先頭文より BOS/EOS 込みの接続コスト合計が `ALT_STRUCTURE_GAP`（`1500`）より大きく悪い別の文を末尾（`DEFERRED_ALT`）へ回す（削除はしないので `miss` は増えず、学習済み表記や辞書外語を含む文は除外しない）。
    - 単体（zenz あり dev）: `log one 94.8 → 94.9%`、`vis 93.0 → 93.1%`、`mrr 0.893 → 0.894`、`part vis=33.3%`（維持）／`AJIMEE one=88.0%`・`top1=84.8%`／口語 `100% / 93.5%`／`ksr=6.5%`／`KANAFIRST first=86.3% wrong=52`。
- **1.15 統合版（調査 9 + 10、zenz-tweets.gguf・zenz あり）の数値（これを基準値にする）:**
  - **dev（vs 1.14 `3399290`）:** `log all=830 one=95.1%`（`94.8%`, +0.3 pt。単体各 `94.9%` から相乗で初の 95% 台）`taps=1.19`（`1.20`）`vis=93.3%`（`93.0%`）`top1=85.3%` `mrr=0.894`（`0.893`）`miss=1.6%`（`1.8%`）`part vis=33.3%`（維持）／`AJIMEE one=87.5%`（`88.0%`）・`top1=84.8%`・`miss=6.6%`（`7.1%`）／口語 `one=100.0%`・`top1=93.5%`／`PREDEVAL ksr=6.5%`（`6.3%`）・`ksr_new=2.3%`（`2.1%`）・`conv1=67.7%`／`KANAFIRST first=86.3% wrong=52`。
  - **test（1 回のみ計測）:** `log all=830 one=94.7% taps=1.15 vis=93.1% top1=85.3% mrr=0.894 miss=1.6% / part vis=23.1%`／`AJIMEE one=87.5% top1=84.8% miss=6.6%`／口語 `one=100.0% top1=93.5%`／`PREDEVAL targets=487 ksr=11.9% ksr_new=3.3% conv1=71.7%`／`KANAFIRST all=804 first=87.9% wrong=40`。
- **不採用とした検証（調査 5: zenz 分岐生成、`exp/i5-zenz-branch`、Opus 5.5 + Gemini で実装・検証）:**
  - `zenz_jni.cpp` に KV 共有の分岐バッチ生成（`nativeGenerateBranches`）を実装し、`N=4, ratio=0.1` の上限診断で `log dev`（非部分確定 583 件）の `ONLY_BRANCH=7`（すべて `R1`、最大 +0.5 pt）、`AJIMEE` で +2 件を確認。最良設定（`N=1, ratio=0.25, penalty=0`）は `AJIMEE one 88.0 → 88.5%`・`top1 84.8 → 85.4%`・`taps 1.20 → 1.16`・`miss 1.8 → 1.5%`・遅延 ~1.0x まで改善したものの、`log one` が `94.8%` から上がらず、`part vis` が `33.3 → 25.9%`（`RUNNER_UP` 割り込みで 2 件後退）に下がったため不採用。
- **次にやること:**
  1. 実機で 1.15（および 1.11 以降の再変換・クリップボード・今回の別候補整理）を確かめる。
  2. 下の「他の OSS IME から」の残り（7、8、11）、および `FlickIMEService.kt` の画面組み立て・パネル分割。

## これ以前の経緯（1.12〜1.14、12/05 朝）
- **main の状態:** GitHub の 1.10（`8fb3353`）の上に、ローカルだけのコミットが 7 つ（push していない。この PC には GitHub のサインインが無い）。下の 4 つのあと、5. 12/05 の検証結果の HANDOFF、6. w3 の変更、7. **1.12**（w3 を作者の判断で採用、版と HANDOFF）。
  1. `64de639` GOAL_opencode.md の反省（§6 任せ方の注意）
  2. `911430a` 12/04 夕方の引き継ぎ
  3. `cdad098` **1.11**（w1 / w2 / w4 / w5 の統合。OpenCode の DeepSeek / Gemini がまとめ、Claude Code が zenz ありで検証済み）
  4. `d10488b` **学習の処理をアプリと評価器で共通にした**（`engine/CommitLearning.kt`、`tools/predeval/EvalLog.kt`。OpenCode が実装、Claude Code が見直し・テスト 63 件・計測してコミット）。アプリの動きの違いは 1 つだけ: 長いひらがなの確定（読み 7 文字以上を ⏎ で確定。多くはカーソル移動で打ち切られたもの）を語ペアに入れない。版は 1.11 のまま。
  - Google ドライブの「FlickIME 1.07（未push）」に、1.12 の APK と、push していない 7 コミットのパッチ・バンドル（`flickime-1.10-to-1.12.*`）がある。
- **1.11 の検証（12/05、Claude Code、zenz あり、12/04 のログの dev、旧評価器）:** log one 94.0 → 94.8%、taps 1.31 → 1.22、vis 91.8 → 93.0%、miss 3.3 → 2.1%、top1 85.9 → 85.6% ／ AJIMEE・口語は one・top1 とも同じ ／ ksr 5.0 → 7.2%、ksr_new 0.5 → 2.9%、conv1 71.1 → 70.7%。採用条件を満たす。速さは、別のツールの評価と同時に走ったため測れていない（w2 の再変換が zenz に 4 個まで足すので、実機の体感を確かめること）。
- **基準値（`d10488b`、新しい評価器 = 再生でもアプリと同じ学習、dev）:** 学習の写し方が変わったので、これより前の数値とは比べられない。
  - zenz あり: log one=94.9% taps=1.20 vis=93.1% top1=85.3% miss=1.8% / part vis=37.0% ／ AJIMEE one=86.5% top1=84.8% ／ 口語 one=96.0% top1=93.5% ／ ksr=6.4% ksr_new=2.2% conv1=67.5% ／ KANAFIRST first=86.3% wrong=52
  - zenz なし: log one=86.5% taps=1.56 vis=81.7% top1=66.9% miss=6.1% / part vis=33.3% ／ AJIMEE one=64.0% top1=57.1% ／ 口語 one=92.0% top1=89.1% ／ ksr=6.4% conv1=67.5% ／ KANAFIRST first=73.0% wrong=56 ／ SLIPEVAL top2=44.2% noise=0.9%
- **調査 3（短い読みを文脈なしで学習しない）は不採用。zenz なしの数値で学習の変更を判断しないこと。**
  - zenz なしでは大きく効いて見えた: 1 文字の読みを学習しないと log one 86.5 → 90.4%、2 文字以下で 92.3%、3 文字以下で 92.7%。ksr も 6.4 → 8.5%（2 文字以下）。
  - zenz あり（スマホの条件）では逆: log one 94.9 → 94.5〜94.8%、miss 1.8 → 2.8〜2.9%、taps 1.20 → 1.25〜1.28（top1 は 85.3 → 86.1% と少し上がる）。前に確定した短い語が候補に出るので、学習を切ると「候補に無い」が増える。
  - 1 番目を飛ばして選んだときの罰（penalize）は、外しても数値がほぼ動かない（zenz なし one +0.1）。
- **w3（部分確定。2 番目の文が近いときは 2 番目を譲る＋別の 1 語目）→ 1.12 で採用（作者の判断）。** 採用条件（log one が上がる）は満たさないが、作者が入れると決めた。
  - zenz あり: log one 94.9 → 94.8%（1 件）、部分確定がバーに見える割合 37.0 → 33.3% ／ AJIMEE one 86.5 → 88.0%、口語 96.0 → 100%（1.08 で失った分は戻る）。「2 番目を譲る」だけ（`altFirstWords = 0`）でも log 94.8%、part vis 29.6%。
  - 作者のログでは 1 件の損（部分確定の 2 文字の 1 語目が 2 → 3 番目でバーの外へ 2 件、別の 1 語目で 30 → 4 番目に見えるようになったもの 1 件、通常の確定 ±1）、公開の文では明らかな得（2 番目の文が正解のものが 3 → 2 番目）。
  - 1.12 の値（zenz あり、dev、新しい評価器）: log one=94.8% taps=1.20 top1=85.3% miss=1.8% / part vis=33.3% ／ AJIMEE one=88.0% top1=84.8% ／ 口語 one=100% top1=93.5% ／ ksr=6.3% conv1=67.7%。これを次の基準値にする。
- **次にやること:**
  1. GitHub への push（作者が別のツールで行う。`git pull --rebase` してから）。
  2. 1.11 を実機で試す（特に変換の速さ。w2 の再変換）。
  3. 下の「他の OSS IME から」の残り（5、7〜11）。学習の変更は、必ず zenz ありの log で決める。
  4. 採用条件のメモ（12/04 から、zenz あり）: log one が上がる（同じなら taps が下がる）／ AJIMEE と口語の top1 がそれぞれ 1.0 pt 以上下がらない／ AJIMEE と口語の one がそれぞれ 2.0 pt 以上下がらない／ ksr と conv1 が 1.0 pt 以上下がらない。試行は `NOZENZ=1`、採否は zenz ありで。
- **12/04〜05 のサブエージェントと別のツールの経緯（記録）:**
  - Claude Code のサブエージェント（Opus）6 つ（w1〜w6）と、作者が動かした OpenCode（DeepSeek V4.1 Flash）・Antigravity（Gemini）が、同じ worktree で並行して作業していた。w1 / w2 / w4 / w5 のブランチのコミットは OpenCode が作ったもの（w4 / w5 は中身を書き換えたうえで）。w5 の版は zenz ありで測られないまま 1.11 に入ったが、1.11 全体の zenz ありの検証で採用条件を満たした。
  - 同じフォルダーを 2 つ以上の AI が同時に触ると、未コミットの変更を消し合う（w3 の作業ツリーが途中で `reset` された）。並行で動かすときは、作業フォルダーとブランチを分け、だれが何をするかを先に決めること。
  - w1〜w6 の報告の要点: w1 = 読み全体が 1 語なら別の分け方より前（log +0.3）。w2 = 1〜2 語の差し替え（再変換）と zenz での採点（候補に無い 20 → 14 件）。w4 = 打ちかけの最後の語の補完を 1 つ前に（ksr +0.5）。w5 = 物差し `KanaFirstEval` を追加。作者は答えがかなのとき ⏎ より 1 番目のタップを多く使う（324 対 150）。w6 = 助詞を省いた言い方のボーナスは zenz ありで動く余地が 1 件しかなく不採用（コードは `w6/out/particle_omission.patch`）。

## 評価（JDK だけで動く）
- 最初に 1 回 `tools/loop/setup.sh` を実行する。
- 作者のログは、`python3 tools/build_predict_eval.py LOG.jsonl eval` で評価データ `eval/` に変換する。
- 評価のコマンド:
  - `tools/loop/eval_all.sh dev <tag>`: まとめて全部
  - `tools/predeval/conv.sh log eval dev`: 主指標の `one` = 読みを打ち終えてから 1 アクション（確定キーまたは見えている候補のタップ）で確定できた割合
  - `tools/predeval/run.sh eval dev`: `ksr` = 予測変換で節約できたキー入力の割合。12 キーの押し方どおりに再生する（じ＝し＋゛）
  - AJIMEE と口語 50 文: 回帰がないかの確認に使う
  - conv.sh は `BLOCKERS` 行も出す: 正解がバーに無いとき、バーを占めていた候補の出どころ（`Candidate.source`）の内訳。明細では各候補が `表記[SOURCE]` で出る。
  - `tools/predeval/golden.sh OUT log=eval ajimee=build/ajimee.tsv casual=tools/eval/casual.tsv`: 全部の読みの 1 キーごとの候補の並びを丸ごと書き出す。並びを変えないはずの変更（作り替え）の前後で取り、`cmp` で一致を確かめる。
- zenz を PC 上で動かすには、`tools/loop/build_zenz_host.sh` を実行して `ZENZ_LIB=...` を設定する（setup.sh が自動でやる）。
- 変更は必ず数値で確かめてから入れる。評価データの語や文をハードコードしない。

## 次にやること（12/04 のログ分析から。優先順）
1. ~~直したときに学習を取り消す処理を広げる~~ → 1.05 で済み（`engine/CorrectionTracker.kt`、テストは `CorrectionTrackerTest`）。
   - カーソルの手前に打った文字（確定・空白・英字）を追い、⌫ がどの確定を消したかを見る。続けて消した確定は、半分以上消えたら学習を戻す。ただし 1 回の ⌫ の連続で 5 語以上消えたら、書き直しではなく文を捨てたと見なして戻さない。
   - 同じ読み（または片方の読みがもう片方で始まる）を 60 秒以内に別の変換で確定し直し、前の語が文中から消えていたら、前の語の学習を戻す。共通部分が同じ変換なら戻さない（低くてもいけるかも → 低くても）。
   - ログに `retype` 行（committed / reading / retyped）を書く。`correction` 行には `run`（その ⌫ の連続で消えた語数）を足した。`build_predict_eval.py` は retype された確定も評価から外す。
   - 1.16: ログに 2 種類足した（どちらも非公開の欄・ログ記録オフでは書かない）。評価データ作り（`build_predict_eval.py`）はまだ使っていない。
     - `remove`: 候補をゴミ箱へ捨てた。`mode`（kana / english）・`reading`・`full_reading`・`surface`・`kind`・`source`・`rank`（その候補の位置）・`result`（blocked = 予測を二度と出さない / forgot_history / forgot_dict / forgot_history_dict / not_learned = 学習した語でなく何もしなかった）。
     - `compose_delete`: 変換前の読みを ⌫ で消した。続けて押した ⌫ をまとめて 1 行（次の別のキー・タップ・確定のときに書く）。`before`（消す前の読み）・`after`・`deleted`（消えた文字）・`count`・`cleared`（読みを全部消したか）。直後の確定行と並べると「打ち間違い → 打ち直し」が分かる。
   - `UserHistory.revert` は差分で戻すようにした（前の確定を後から戻しても、後の確定の学習が残る）。
   - one / ksr では測れない（評価は削除を再生しない）。1.05 の基準値（zenz なし、dev）: log one=89.2%、ajimee one=67.5%、口語 one=92.0%、ksr=1.9%。
2. ~~濁点・半濁点・小の付け忘れを、どの位置でも直す~~ → 1.06 で済み（`Converter.forgotMarkFix`）。
   - ラティスに「1 文字だけ ゛゜小 を足した読みの辞書語」を足し（`build(forgotMarks = true)`）、直しがちょうど 1 か所の文のうち最良のものを、元の文より `slipPenalty` 以上自然なときだけ 2 番目に出す。2 か所以上を許すと、こじつけの直し（研究科博士 → 研究が爆死）が出た。
   - 物差しを足した: `tools/predeval/slip.sh eval dev`。ログの変換から ゛゜小 を 1 つ消した読みで、正解が上位 2 個に入る割合（top2）と、正しく打った読みに直しが出る割合（noise）。`FORGOT_PENALTY` / `SLIP_PENALTY` で振れる。
   - top2 0.5% → 45.3%（正しく打ったときの上限は 82.2%）、noise 0.5%。直しのペナルティは 0 が最良（0 / 250 / 500 / 1000 / 2000 を比較）。log / AJIMEE / 口語の one は 1.05 と同じ、ksr 1.9 → 1.8%（1 件）。
3. ~~文の先頭の語の候補を 2〜3 番目に出す~~ → 1.08 で一部済み（サブエージェント A）。
   - 最良の分割が 3 語以上のとき、その 1 語目を最良の文のすぐ後ろ（2 番目）に出す。`reorder()` は、学習による並べ替えを同じ長さの候補の中だけにした（前は読み全体の候補を全部前、部分の候補を全部後ろに並べ直していたので、部分の候補をどこに置いても最後に回っていた）。
   - zenz あり: log one 93.4 → 94.0%、部分確定がバーに見える割合 0 → 29.6%。代わりに長い文を打つ場面で 2 番目の別の文が 3 番目に下がり、AJIMEE one 88.0 → 86.5%、口語 one 100 → 96.0%（top1 は変わらず）。採用条件（GOAL_opencode.md）は満たす。
   - まだのもの: 1 語目の別の変換（同じ読みの別表記）や区切りの違う語、2 語の文の 1 語目。部分確定 27 件のうち 17 件はまだバーの外か候補に無い。
4. **「ひらがなを 1 番目から外す」処理（0.86）を絞る。** → 1.11 で一部対応（1〜2 文字、および 1 文字語だけ漢字化された文の先頭かな保持＋かな戻し補助候補）。
   - まだのもの: 崩れた変換（死ましたか？、していマス）一般の判定や、事・迄・寧ろ・何・無い・有り・出来・言う などの補助用言・形式名詞のひらがな優先（学習統一と調査 3 の後に見直す）。
5. **崩れた別の文候補**（助詞が 1 文字の漢字になっただけ: と→と可、し→氏）→ 1.08 で済み（サブエージェント B）。すでに出した文と、読み 1 文字の語だけが違う別の文は、バーの枠に数えず候補の最後に回す。zenz なし: log one 86.6 → 87.1%、AJIMEE one 67.5 → 68.0%、ksr 1.8 → 3.3%（崩れた候補が下がって予測が見える位置に来た）。

6. **予測（ksr）** → 1.09 で改善（サブエージェント Opus）。
   - ksr が 0.98 の 10.4% から 1.8% に下がって見えたのは、評価データの入れ替わりのせい。いまの log.jsonl は 11/29〜12/04 だけで、0.98 のエンジンでも同じ 1.8% になる（エンジンの劣化ではない）。dev で、前に同じ読みと表記で確定したことがある対象は 12% だけ。
   - 辞書からの予測を LM のユニグラムコストで並べる（辞書コストだと人名や珍しい複合語が先に来ていた）。読みがかなにしかならないときに最良候補のすぐ後ろへ出す 2 個は、LM が知っている語か自分の語だけ。
   - 3 文字目からは、長い文の中でしか書いていない自分の語（学習の重み 1）も予測に出す（2 個まで）。
   - 読みが複数語に分割され、読み全体は語でないとき（長い語を打っている途中）は、予測を別の分け方の文より前に出す。読み全体が語でもあるときは、LM がその語より頻出と見る予測を 1 個だけ前に出す。
   - zenz あり: ksr 3.2 → 5.0%。log / AJIMEE / 口語の one と top1、conv1 は 1.08 と同じ。
   - 残り: 最後の変換の失敗（バーに無い・候補に無い）が節約分の大半を打ち消している。「別の分け方の文」と「予測」の並べ方を、one を落とさずに見分けられれば ksr 5% 台後半が見える。

評価の基準値（1.09 / 1.10 は同じ、dev、zenz-tweets.gguf を使う zenz あり。zenz なしは「ここから再開する」に）:
- log one=94.0% taps=1.31 conv top1=85.9% miss=3.3% / part vis=29.6%
- AJIMEE one=86.5% top1=84.8% / 口語 one=96.0% top1=93.5% / ksr=5.0%（予測の評価は zenz を使わない）

ksr について（12/04 に調べた）:
- 0.98 の 10.4% と 1.05 の 1.9% の差は評価データの違いで、壊れてはいない。11/23–28 のデータでは 1.07 も 10.5% のまま。
- 11/23–28 の dev は 22% が「前に確定したのと同じ文の打ち直し」で、そこの ksr は 50%、新しい文は 1.7%。12/04 のログには打ち直しがほとんどない。
- PredEval は `ksr_new`（初めて打つ文だけの ksr）と `new`（その割合）も出す。データをまたいで比べるときは ksr_new を見る。
- 新しい文の ksr が低いのは、短いチャットの言い回しが多く補完で減らせる打鍵が少ないのと、変換の取りこぼし（候補にない → 3+文字数で数える）が節約分を食うため。
- 1.08（cloud 側。Claude Code の 1.08 / 1.09 とは別の枝で、1.10 で合流）: 長い読みの最後の打ちかけの語を補完する予測（きょうはさぶえ → 今日はサブエージェント、`tailPredictions`）。完全一致の語の後に置く。ksr 10.5 → 10.6 dev / 4.4 → 4.6 test、one は同じ。予測の並びの先頭に置くと ksr は +0.3 だが test の one が 0.2 下がった。

ほかに分かっていること:
- ~~zenz の文から語を切り出すとき、語をまたいだ切れ端（「えをいい」など）がそのまま学習されている~~ → 1.08 で済み。文の学習で 1.5%（9,474 個中 142 個）がこの切れ端だった。読みと同じひらがなで辞書の語でもないものは、学習しない・語ペアにも入れない（`Converter.worthLearning`）。
- 入力前の文（context_before）が空になるのは、0.99 以降の確定の 21%。ほとんどは正当（検索窓の新しい検索、スプレッドシートの新しいセル、送信の直後）。続けて打っている途中で空になるのは Chrome 13%、ChatGPT 14%。アプリが何も返さない（入力中の読みさえ無い）のは全体の 2% ほど。zenz のない PC では測れないので、自前で文脈を補う処理は入れていない。
- 打ちかけの予測は効いている（サブエージェント、YouTube など）。
- 部分確定（長い読みの先頭の語だけを確定）はログ全体で 104 回あり、71 回が 7 番目以降だった。評価器は 12/04 からこれを打っていた読みの候補列で採点する（`part n= vis=`）。

## 他の OSS IME から（12/04 調査）
試して入れなかったもの:
- フリック方向のミス（同じキーの別の段: い⇄う）を直す（azooKey の誤り訂正）: ログで「消して打ち直した 1 文字違い」8 件のうち該当 0 件。効く根拠がなく、余計な直しが出るだけなので入れていない。→ 1.39: 12/07 のログの変換前の打ち直し（`compose_delete`）では 96 件中 23 件あった。仕組みは入れた（`flickSlipPenalty`）が既定は切。多いのは隣のキー（47 件）で、こちらは 1.39 で入れた。→ 1.40: zenz の判定つきで既定オン（2000）。
- 全角カタカナ候補を決まった位置へ上げる（Mozc の t13n promotion）: 3〜5 番目のどこに置いても log one が下がった（89.2 → 88.1〜89.0%）。

まだ試していない候補（12/04 夕方の 2 回目の調査で、Opus がソースを読んで確かめたもの。効きそうな順。番号は上の「途中だったサブエージェント」で使っている）:
1. 最良の文の 1 語だけを差し替えた文を、zenz に渡す候補に足す（Mozc `converter/immutable_converter.cc` の InsertCandidatesImpl が区切りごとに `nbest_generator.Reset(prev, next)`。akaza `graph_resolver.rs` の get_candidates）。差分コスト = conn(prev.rid, m.lid) + m.cost + conn(m.rid, next.lid) − 元の語の分、区切りごとに上位 2〜3 語、差分 3453 未満。N-best 16 + 差し替え 8 のように枠を入れ替えて zenz の負担を同じにする。→ w2 に渡した。
2. 部分確定の 1 語目を、全部の N-best と後ろ向き Viterbi のコスト β（その語で始まる最良の文）で選ぶ（Mozc `InsertCandidatesForRealtimeWithCandidateChecker` の FIRST_INNER_SEGMENT、`dictionary_predictor.cc` の CalculatePrefixPenalty、azooKey `KanaKanjiConverter.swift` の firstClauseResults）。区切りの学習は Mozc `rewriter/user_boundary_history_rewriter.cc`。→ w3 に渡した。
3. 1 文字のかなと機能語は、文脈なしでは学習しない（Mozc `rewriter/user_segment_history_rewriter.cc` の GetScore / RememberFirstCandidate、azooKey `DicdataStore.swift` の needWValueMemory）。機能語は Mozc `data/rules/pos_matcher_rule.def` の Functional。評価器の学習をアプリと揃えてから測る。
4. 区切りごとのひらがなの形も候補に入れる（Mozc InsertDummyCandidates）。「機能語を全部かなにした最良の文」を 1 本足して zenz に選ばせる。物差しの案 kana-fn: 正解の機能語がかななのに 1 番目では漢字になっている変換の割合。→ w5 に渡した。
5. ~~zenz が迷った位置から別の文を作る（azooKey `ZenzCandidateEvaluator.swift` の evaluateAsIs → `zenzai.swift` → `FullInputProcessingWithPrefixConstraint.swift`。上位トークンの確率比 0.25 / 0.5）。~~ → 検証後不採用（`exp/i5-zenz-branch`: `N=1, ratio=0.25` で `AJIMEE +0.5 pt`・`taps 1.20→1.16` だが `log one=94.8%` 横ばい・`part vis 33.3→25.9%`）。
6. 助詞を省いた言い方のつながりのボーナス（Mozc `converter/caching_connector.h` の ApplyBonus、既定 1000）。→ w6。
7. zenz で次に打つかなを予測する（azooKey `ZenzInputTextGenerator.swift`、zenz-v3 のみ）。速さとノイズに注意。
8. ~~確定直後の次の語（ゼロクエリ、Mozc `user_history_predictor.cc` の LookupEntry、1 語に最大 6 個）。~~ → **1.37 で採用**（PredEval に「確定直後の空の読みで候補をタップ」を追加。助詞・助動詞は出さない）。
9. ~~区切り方が最良の文と同じ別の文は、文字数の予算内だけバーに出す（Mozc の kSingleSegmentCharCoverage=12）。~~ → **1.15 で採用済み**（`singleSegmentCharBudget = 10`＋非接戦時の別 1 語目後回し）。
10. ~~品詞の組み合わせで崩れた候補を落とす（Mozc `converter/candidate_filter.cc`: 接頭詞と後ろの語の不一致、音便と後ろの語の不一致、コスト差 6907 超かつ構造コスト 1151 超）。~~ → **1.15 で採用済み**（`ALT_STRUCTURE_GAP = 1500` で末尾 `DEFERRED_ALT` へ移動）。
11. 以前の調査から: 学習の日数減衰（azooKey `LearningMemory.swift`）、出したのに選ばれない予測を引っ込める（Mozc MaybeRemoveUnselectedHistory）、zenz の推論の打ち切りと休止（Karukan）。zenz の再ランクで学習語を下げない（azooKey learningPriority）は、12/04 のログでは効く余地が 2 件しかなかった。
- ライセンス: Mozc は BSD-3、azooKey と akaza は MIT、karukan は Apache-2.0、libkkc は GPL-3.0（考え方だけ使う）。考え方を自分で実装し直すだけなら条件はかからない。

## コードの構成（1.07 で神クラスを分けた）
- `FlickIMEService.kt` は変換の本体と画面の組み立てだけ。ほかは役割ごとのファイル:
  - `Engine.kt`（辞書・LM・zenz・グライドの読み込み）
  - `CommitLearner.kt`（確定からの学習、複合語、語ペア、取り消し、履歴の保存）
  - `EnglishTyping.kt`（英語の打鍵候補とグライド）
  - `ClipboardHistory.kt`（コピー履歴のデータ）
  - `BadReportFlow.kt`（👎報告）
  - `CandidateBin.kt`（候補をゴミ箱へドラッグして消す）
- 1.20: カーソル移動。◀▶ を長押し（350ms）してから横にスライド、空白キーのスライド、キーの下の何もない帯（ナビゲーションバーの上の余白）のスライドは、どれも `Action.CursorLeft/CursorRight`（12dp ごとに 1 文字）。1.21 からは ◀▶ のタップと同じ処理（`moveBoundary`）: 読みの中のカーソル＝最初の区切り（`cur` 1 つ。カーソルより前を変換し、次の文字はカーソルに入る）を動かし、候補を選んでいる途中なら変換の区切りから動く。読みの端で止まる。入力していないときは文書のカーソル。◀▶ のタップは離したときに働く。1.22: ◀▶ を押したまま動かさなければ、その向きに 70ms ごとに動き続ける（連続移動を復活）。指を横に 12dp 動かすと連続移動は止まり、スライドで動かす。
- 1.20: 候補の境目が消える不具合を直した。Liquid Glass の選択中の背景（`pillDrawable(insetVDp=…)` の InsetDrawable）が余白をもつため、背景にした候補の左右の余白が 0 に上書きされ、選択を外しても戻らなかった（空白キーで選んだことのある候補が詰まって並ぶ）。
- 1.19: UI のアイコンは絵文字を使わず `LineIcons.kt` の線画（24 グリッド、線幅 1.75、角丸）に統一した。キーは今までのラベル（⌫ ⏎ 😊 🌐 ⚙ ◀ ▶ ␣ ⇧ ⇪ 👎 ✓）を名前として残し、`KeyboardView` が線画に置き換えて描く。候補バー・📋 の一覧・フローティングの取っ手・ゴミ箱・絵文字パネルのタブと下段は `IconDrawable`。新しいアイコンを足すときは `LineIcons.I` に足す。
- `engine/Converter.kt` から `Candidate.kt`・`UserHistory.kt`・`Kana.kt` を分けた。分けた後も評価の明細は 1 行も変わっていない。
- 学習の規則は `engine/CommitLearning.kt`（12/05）。アプリ（`CommitLearner.kt`）と評価器（`tools/predeval/EvalLog.kt` の `ReplayLearner`）の両方がこれを呼ぶので、学習の変更はそのまま評価で測れる。
- `Converter.candidates()` は 1.14 で 3 段にした（並びは 1 件も変えていない）:
  1. バケット: 候補の出どころごとの遅延シーケンス（`Candidate.Source`: FIRST_SENTENCE / ALT_SENTENCE / FIRST_WORD / TAIL_FIRST / DICT_PRED / EXACT_WORD / PREFIX など 24 種）。
  2. スロット表（`plan`）: どのバケットから何個取るかを上から並べたリスト。条件（語数、先頭がひらがなか、3 文字以上か など）はここに集める。
  3. 組み立て: スロットの順に取り出し、重複を飛ばして詰め、最後に `reorder()`（学習した語を同じ長さの候補の中で前へ）。
  - 同じバケットが複数のスロットに出てくると、前回の続きから取る（辞書の予測は最初に来たスロットで全部出る）。`take` は、すでに並んでいて足されなかった候補も 1 個と数える。
  - 並びを変えたいときはスロット表を、候補の中身を変えたいときはバケットを触る。どちらも golden.sh で前後を比べ、意図しない差がないか見る。
  - 作り替えの確認: 11/23–28 のログ（全確定・1 キーごと）・AJIMEE・口語の 32,381 回の呼び出しで、作り替え前と完全に一致。zenz あり（AJIMEE・口語）、`EVAL_TAIL_POS=2`、`EVAL_TAIL=0` でも一致。
- 残っている大きなもの: `FlickIMEService.kt` の画面の組み立て（`onCreateInputView` / `buildKeyboard`）と 3 つのパネル（絵文字・📋・定型文）の開閉。ビューの参照が入り組んでいるので、実機で確かめながら分けること。

## メモ
- 改善ループの指示書は `docs/GOAL_opencode.md`。GLM や DeepSeek が出してきたパッチは、必ず自分で測り直してから取り込む。任せる前の確認や任せ方の注意（12/04 に GLM へ任せて失敗したときの反省）は、同じ文書の §6 にある。
- 作者が GitHub に直接ファイルを上げることがあるので、push する前に `git pull --rebase` する。
- Windows で作業するとき:
  - パスが長いフォルダでは llama.cpp のビルドが「ファイル名または拡張子が長すぎます」で止まる。短いフォルダに置くか、`subst Q: <フォルダ>` で短いドライブにしてから `Q:` で gradlew を動かす。
  - `gradlew.bat` を Python の `subprocess.run(..., capture_output=True)` で呼ぶ場合は、`--no-daemon` を付けるかファイルへリダイレクトしないと、新しく立った Gradle デーモンがパイプを握って終了待ちになることがある。
  - `python3` がないことがある。setup.sh などは、`python` を呼ぶだけの `python3` を PATH に置いて動かす（`PYTHONUTF8=1` も付ける）。
  - Claude Code からこの PC のシェル（Git Bash）にヒアドキュメント（`cat <<EOF`）で書くと、続けて 2 つ並んだバックスラッシュが 1 つになってしまう。バックスラッシュを含むスクリプトは、ファイル書き込みのツールで書く。
  - Java には `/c/...` ではなく `C:/...` 形式のパスを渡す（Git Bash のパスのままだと読めない）。
  - 評価を 2 つ同時に動かすと、評価器の jar の作り直しがぶつかって片方が失敗することがある（jar ができてから並べる）。
  - zenz を PC で動かす（12/04 から。スマホと同じ条件で測れる）:
    - コンパイラは llvm-mingw（GitHub の mstorsjo/llvm-mingw、ucrt-x86_64 の zip を `C:\Users\ms202\tools\` に展開済み。管理者権限は要らない）。cmake と ninja は Android SDK の `cmake\3.22.1\bin` のものを使う。
    - `PATH` に llvm-mingw の `bin` と SDK の cmake の `bin` を足し、`JAVA_HOME` を設定して、短いパス（`subst Q:`）から `tools/loop/build_zenz_host.sh` を実行する。実行時ライブラリは静的リンクするので、できた `libzenzjni.dll` はそれだけで読める。
    - スマホで使っているモデルは作者がツイートで学習したもの（私的なデータ）。Google ドライブの `zenz-tweets.gguf` を `build/zenz/`（git の対象外）に置くと、`setup.sh` が `ZENZ_MODEL` に設定する。
    - zenz ありの評価は遅い（log の 1 件で 0.3 秒ほど、全部で 10 分前後）。試行の途中は `NOZENZ=1 tools/loop/eval_all.sh …`（zenz なし）で絞り込み、採否は zenz ありで決める。
- **現在の凍結事項・追加の運用メモ（12/08）:**
  - ローマ字キーボード（`Prefs.romajiInput` / `Layouts.romaji`）は作者の指示により現在凍結中（既定値オフのまま触らない）。
  - Google Drive 向け APK 署名は、`apksigner` で必ず先にローカルの一時パスへ署名出力（`--v4-signing-enabled false`）＋ `zipalign -c -P 16 4` 検証を行い、完成後に Google Drive フォルダへコピーすること（DriveFS へ直接 `--out` すると `CONTENT_METADATA_MISMATCH` で削除されることがある）。
  - 最新のローカル評価データ（11/29〜12/07 分）は git 管理外の `out/eval_1207/` に取り込み済み（私的データのため中身を引用・コミットしない）。
