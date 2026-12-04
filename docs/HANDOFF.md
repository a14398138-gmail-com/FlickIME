# 引き継ぎメモ（Claude Code 用）

このリポジトリで作業を続ける AI 向けのメモ。最初にこれと `AGENTS.md` を読むこと。

## 前提
- FlickIME は作者 1 人（POCO F7）だけが使う、Android 用の日本語フリック IME。
- 依頼ごとに次の流れで進めている:
  1. 変更する
  2. `app/build.gradle.kts` の versionCode / versionName を 1 つ上げる（いまは 1.11）
  3. `./gradlew -q testDebugUnitTest assembleDebug` でテストとビルドを通す
  4. コミットして main に push する
  5. APK を作者に渡す
- 会話は日本語でする。結論から書き、平易な言葉で説明する。
- コミットメッセージは英語で書き、末尾に作業したモデルの Co-Authored-By 行を付ける。
- `eval/`、`out/`、作者のログ（*.jsonl / *.txt）、ツイートで学習したモデルは、作者の私的なデータ。コミットにも返答にも書き写さない。

## ここから再開する（12/05 1.11 統合済み）
- **main の状態:** GitHub の 1.10（8fb3353）に、ローカルの文書コミット 2 つと今回の **1.11**（w1 / w2 / w4 / w5 調整版の統合、`KanaFirstEval.kt` 追加、テスト＆APK ビルド済み）を積んだ状態。この PC に GitHub のサインインが無い場合は、Google ドライブの「FlickIME 1.07（未push）」フォルダーに 1.11 の APK・パッチ（`flickime-1.11.patch`）・バンドル（`flickime-1.11.bundle`）・更新後の `HANDOFF.md` を置いてある。
- **基準値（1.11、zenz あり、12/04 のログ）:**
  - **dev:** log one=94.8% (1.10 比 +0.8 pt) taps=1.22 (-0.09) vis=93.0% top1=85.6% miss=2.1% (-1.2 pt) / part vis=29.6% ／ AJIMEE one=86.5% top1=84.8% miss=7.1% ／ 口語 one=96.0% top1=93.5% ／ ksr=7.2% (+2.2 pt) ksr_new=2.9% (+2.4 pt) conv1=70.7% ／ `KANAFIRST` first=86.2% (1.10 比 +2.8 pt) wrong=55 (-20) short kfirst=98.4%
  - **test:** log one=94.8% taps=1.16 vis=93.3% top1=86.1% miss=2.0% / part vis=26.9% ／ ksr=12.1% ksr_new=3.5% conv1=71.0% ／ `KANAFIRST` first=88.8% wrong=34 short kfirst=95.3%
- **1.10 基準値（参考、12/04 のログ）:**
  - zenz あり dev: log one=94.0% taps=1.31 vis=91.8% top1=85.9% miss=3.3% / part vis=29.6% ／ AJIMEE one=86.5% top1=84.8% ／ 口語 one=96.0% top1=93.5% ／ ksr=5.0% ksr_new=0.5% conv1=71.1% ／ `KANAFIRST` first=83.4% wrong=75
  - zenz なし dev: log one=87.1% taps=1.79 vis=82.5% top1=69.2% miss=9.7% / part vis=37.0% ／ AJIMEE one=64.0% top1=57.1% ／ 口語 one=92.0% top1=89.1% ／ ksr=5.0%
- **w1〜w6 の検証結果（zenz あり判定、w3〜w5 は DeepSeek V4.1 Flash Free にて続行）:**
  - **w1（採用・1.11 統合済み）:** 読み全体が辞書語にあるのに最良文が複数語に分割されたとき、その 1 語を別の文分割候補の前に出す（単体 zenz: log one 94.0→94.3%, taps 1.31→1.30）。
  - **w2（採用・1.11 統合済み）:** 最良 2 文から 1 語／隣接 2 語を他の LM 既知語・ユーザー語に差し替えた再変換候補を生成し、上位 4 件（`reconvertZenz = 4`、`ZENZ_MAX_CANDIDATES = 15` 上限）を zenz の同一バッチで再スコア・先頭 4 件を候補に出す（単体 zenz: log one 94.0→94.2%, taps 1.31→1.23, miss 3.3→2.3%, ksr 5.0→6.6%, ksr_new 0.5→2.2%）。
  - **w3（不採用）:** 2 語分割の先頭語追加＋n-gram 差ゲート（<150）は NOZENZ で log one 87.3%・part vis 40.7% だったが、zenz ありで `log one 94.0→93.7%`・`part vis 29.6→22.2%` に悪化したため差し戻し。zenz で測る場合は `Sentence.zenz` のスコア差（nats）でゲートするか zenz 側の余裕確保が必要。
  - **w4（採用・1.11 統合済み）:** 複数語入力の末尾で打ちかけの語を補完する候補（`tailCompletions`）を、2 文字以上伸びかつ未完語または LM で元の末尾より頻出な場合に限り、最初の非自明な別分割文の直後・他予測より前に 1 件出す（単体 zenz: 回帰ゼロで ksr 5.0→5.5%, ksr_new 0.5→1.0%）。
  - **w5（調整して採用・1.11 統合済み）:** 新評価器 `tools/predeval/KanaFirstEval.kt` / `kanafirst.sh` を追加。1〜2 文字読みおよび最良変換が 1 文字語だけ漢字化されたときはひらがな（または 1 文字語をかなに戻した文 `kanaParticles`）を先頭に保ち、通常の 1 文字漢字化かな戻し候補は `part vis` を守るため `reconversions` の直後に配置（単体版は `part vis` 29.6→22.2% と競合したが、配置調整後の統合版で `part vis` 29.6% を維持したまま `KANAFIRST` first 83.4→86.2%, wrong 75→55 を達成）。
  - **w6（不採用）:** 助詞省略ボーナス（`EVAL_POB=1000`）は `NOZENZ=1` で `log one 87.1→87.0%`・`ajimee one 64.0→63.5%`・`conv1 71.1→70.7%` に悪化し、zenz ありでも最大 1 件しか動かない見込みのため不採用。
- **採用条件（12/04 からこれで判定、zenz あり）:** log one が上がる（同じなら taps が下がる）／ AJIMEE と口語の top1 がそれぞれ 1.0 pt 以上下がらない／ AJIMEE と口語の one がそれぞれ 2.0 pt 以上下がらない／ ksr と conv1 が 1.0 pt 以上下がらない。試行は `NOZENZ=1`、採否は zenz ありで。
- **次にやること:**
  1. **学習の処理を評価器と揃える。** 評価の再生（`ConvEval.runLog`、`PredEval`、`KanaFirstEval`）はアプリの `CommitLearner` ではなく自前の学習の写しを使っている（切れ端の除外、選び直した 1 番目への罰、予測の読みでの学習などが入っていない）。学習の中身を engine の純 Kotlin の関数にまとめ、アプリと評価器の両方から呼ぶ。基準値が変わるので、1.11 の区切りから着手する。これができると、調査 3（機能語は文脈なしで学習しない）を測れる。
  2. 下の「他の OSS IME から」の未着手の候補（調査 3、5、7〜11）と、w3 の zenz スコア差ゲート。

## 評価（JDK だけで動く）
- 最初に 1 回 `tools/loop/setup.sh` を実行する。
- 作者のログは、`python3 tools/build_predict_eval.py LOG.jsonl eval` で評価データ `eval/` に変換する。
- 評価のコマンド:
  - `tools/loop/eval_all.sh dev <tag>`: まとめて全部
  - `tools/predeval/conv.sh log eval dev`: 主指標の `one` = 読みを打ち終えてから 1 アクション（確定キーまたは見えている候補のタップ）で確定できた割合
  - `tools/predeval/run.sh eval dev`: `ksr` = 予測変換で節約できたキー入力の割合。12 キーの押し方どおりに再生する（じ＝し＋゛）
  - AJIMEE と口語 50 文: 回帰がないかの確認に使う
- zenz を PC 上で動かすには、`tools/loop/build_zenz_host.sh` を実行して `ZENZ_LIB=...` を設定する（setup.sh が自動でやる）。
- 変更は必ず数値で確かめてから入れる。評価データの語や文をハードコードしない。

## 次にやること（12/04 のログ分析から。優先順）
1. ~~直したときに学習を取り消す処理を広げる~~ → 1.05 で済み（`engine/CorrectionTracker.kt`、テストは `CorrectionTrackerTest`）。
   - カーソルの手前に打った文字（確定・空白・英字）を追い、⌫ がどの確定を消したかを見る。続けて消した確定は、半分以上消えたら学習を戻す。ただし 1 回の ⌫ の連続で 5 語以上消えたら、書き直しではなく文を捨てたと見なして戻さない。
   - 同じ読み（または片方の読みがもう片方で始まる）を 60 秒以内に別の変換で確定し直し、前の語が文中から消えていたら、前の語の学習を戻す。共通部分が同じ変換なら戻さない（低くてもいけるかも → 低くても）。
   - ログに `retype` 行（committed / reading / retyped）を書く。`correction` 行には `run`（その ⌫ の連続で消えた語数）を足した。`build_predict_eval.py` は retype された確定も評価から外す。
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
- フリック方向のミス（同じキーの別の段: い⇄う）を直す（azooKey の誤り訂正）: ログで「消して打ち直した 1 文字違い」8 件のうち該当 0 件。効く根拠がなく、余計な直しが出るだけなので入れていない。
- 全角カタカナ候補を決まった位置へ上げる（Mozc の t13n promotion）: 3〜5 番目のどこに置いても log one が下がった（89.2 → 88.1〜89.0%）。

まだ試していない候補（12/04 夕方の 2 回目の調査で、Opus がソースを読んで確かめたもの。効きそうな順。番号は上の「途中だったサブエージェント」で使っている）:
1. 最良の文の 1 語だけを差し替えた文を、zenz に渡す候補に足す（Mozc `converter/immutable_converter.cc` の InsertCandidatesImpl が区切りごとに `nbest_generator.Reset(prev, next)`。akaza `graph_resolver.rs` の get_candidates）。差分コスト = conn(prev.rid, m.lid) + m.cost + conn(m.rid, next.lid) − 元の語の分、区切りごとに上位 2〜3 語、差分 3453 未満。N-best 16 + 差し替え 8 のように枠を入れ替えて zenz の負担を同じにする。→ w2 に渡した。
2. 部分確定の 1 語目を、全部の N-best と後ろ向き Viterbi のコスト β（その語で始まる最良の文）で選ぶ（Mozc `InsertCandidatesForRealtimeWithCandidateChecker` の FIRST_INNER_SEGMENT、`dictionary_predictor.cc` の CalculatePrefixPenalty、azooKey `KanaKanjiConverter.swift` の firstClauseResults）。区切りの学習は Mozc `rewriter/user_boundary_history_rewriter.cc`。→ w3 に渡した。
3. 1 文字のかなと機能語は、文脈なしでは学習しない（Mozc `rewriter/user_segment_history_rewriter.cc` の GetScore / RememberFirstCandidate、azooKey `DicdataStore.swift` の needWValueMemory）。機能語は Mozc `data/rules/pos_matcher_rule.def` の Functional。評価器の学習をアプリと揃えてから測る。
4. 区切りごとのひらがなの形も候補に入れる（Mozc InsertDummyCandidates）。「機能語を全部かなにした最良の文」を 1 本足して zenz に選ばせる。物差しの案 kana-fn: 正解の機能語がかななのに 1 番目では漢字になっている変換の割合。→ w5 に渡した。
5. zenz が迷った位置から別の文を作る（azooKey `ZenzCandidateEvaluator.swift` の evaluateAsIs → `zenzai.swift` → `FullInputProcessingWithPrefixConstraint.swift`。上位トークンの確率比 0.25 / 0.5）。JNI に「2 位トークンの位置とバイト列」を返す関数を足す必要がある。工数大。
6. 助詞を省いた言い方のつながりのボーナス（Mozc `converter/caching_connector.h` の ApplyBonus、既定 1000）。→ w6。
7. zenz で次に打つかなを予測する（azooKey `ZenzInputTextGenerator.swift`、zenz-v3 のみ）。速さとノイズに注意。
8. 確定直後の次の語（ゼロクエリ、Mozc `user_history_predictor.cc` の LookupEntry、1 語に最大 6 個）。測るには PredEval に「空の読みで候補をタップ」を足す必要がある。作者は助詞の末尾予測を切っているので、助詞は出さない。
9. 区切り方が最良の文と同じ別の文は、文字数の予算内だけバーに出す（Mozc の kSingleSegmentCharCoverage=12）。評価器のバー幅の物差しを持ち込まないこと。
10. 品詞の組み合わせで崩れた候補を落とす（Mozc `converter/candidate_filter.cc`: 接頭詞と後ろの語の不一致、音便と後ろの語の不一致、コスト差 6907 超かつ構造コスト 1151 超）。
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
- `engine/Converter.kt` から `Candidate.kt`・`UserHistory.kt`・`Kana.kt` を分けた。分けた後も評価の明細は 1 行も変わっていない。
- 残っている大きなもの: `FlickIMEService.kt` の画面の組み立て（`onCreateInputView` / `buildKeyboard`）と 3 つのパネル（絵文字・📋・定型文）の開閉。ビューの参照が入り組んでいるので、実機で確かめながら分けること。

## メモ
- 改善ループの指示書は `docs/GOAL_opencode.md`。GLM や DeepSeek が出してきたパッチは、必ず自分で測り直してから取り込む。任せる前の確認や任せ方の注意（12/04 に GLM へ任せて失敗したときの反省）は、同じ文書の §6 にある。
- 作者が GitHub に直接ファイルを上げることがあるので、push する前に `git pull --rebase` する。
- Windows で作業するとき:
  - パスが長いフォルダでは llama.cpp のビルドが「ファイル名または拡張子が長すぎます」で止まる。短いフォルダに置くか、`subst Q: <フォルダ>` で短いドライブにしてから `Q:` で gradlew を動かす。
  - `python3` がないことがある。setup.sh などは、`python` を呼ぶだけの `python3` を PATH に置いて動かす（`PYTHONUTF8=1` も付ける）。
  - Claude Code からこの PC のシェル（Git Bash）にヒアドキュメント（`cat <<EOF`）で書くと、続けて 2 つ並んだバックスラッシュが 1 つになってしまう。バックスラッシュを含むスクリプトは、ファイル書き込みのツールで書く。
  - Java には `/c/...` ではなく `C:/...` 形式のパスを渡す（Git Bash のパスのままだと読めない）。
  - 評価を 2 つ同時に動かすと、評価器の jar の作り直しがぶつかって片方が失敗することがある（jar ができてから並べる）。
  - zenz を PC で動かす（12/04 から。スマホと同じ条件で測れる）:
    - コンパイラは llvm-mingw（GitHub の mstorsjo/llvm-mingw、ucrt-x86_64 の zip を `C:\Users\ms202\tools\` に展開済み。管理者権限は要らない）。cmake と ninja は Android SDK の `cmake\3.22.1\bin` のものを使う。
    - `PATH` に llvm-mingw の `bin` と SDK の cmake の `bin` を足し、`JAVA_HOME` を設定して、短いパス（`subst Q:`）から `tools/loop/build_zenz_host.sh` を実行する。実行時ライブラリは静的リンクするので、できた `libzenzjni.dll` はそれだけで読める。
    - スマホで使っているモデルは作者がツイートで学習したもの（私的なデータ）。Google ドライブの `zenz-tweets.gguf` を `build/zenz/`（git の対象外）に置くと、`setup.sh` が `ZENZ_MODEL` に設定する。
    - zenz ありの評価は遅い（log の 1 件で 0.3 秒ほど、全部で 10 分前後）。試行の途中は `NOZENZ=1 tools/loop/eval_all.sh …`（zenz なし）で絞り込み、採否は zenz ありで決める。
