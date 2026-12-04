# 引き継ぎメモ（Claude Code 用）

このリポジトリで作業を続ける AI 向けのメモ。最初にこれと `AGENTS.md` を読むこと。

## 前提
- FlickIME は作者 1 人（POCO F7）だけが使う、Android 用の日本語フリック IME。
- 依頼ごとに次の流れで進めている:
  1. 変更する
  2. `app/build.gradle.kts` の versionCode / versionName を 1 つ上げる（いまは 1.07）
  3. `./gradlew -q testDebugUnitTest assembleDebug` でテストとビルドを通す
  4. コミットして main に push する
  5. APK を作者に渡す
- 会話は日本語でする。結論から書き、平易な言葉で説明する。
- コミットメッセージは英語で書き、末尾に作業したモデルの Co-Authored-By 行を付ける。
- `eval/`、`out/`、作者のログ（*.jsonl / *.txt）、ツイートで学習したモデルは、作者の私的なデータ。コミットにも返答にも書き写さない。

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
4. **「ひらがなを 1 番目から外す」処理（0.86）を絞る。** 未着手に近い。
   - 1〜2 文字の読みと、崩れた変換（死ましたか？、していマス）のときは外さない。
   - 事・迄・寧ろ・何・無い・有り・出来・言う は、ひらがなを優先する。
   - 例: で が 出 と誤って確定された。
   - 12/04 サブエージェント B: 3 文字未満で外さない案は、評価の数値が一切変わらず測れなかった（答えが読みそのものの確定は Enter 1 回と数えるため）。測るには「ひらがなの確定でも、1 番目が漢字だと誤って確定しやすい」ことを評価に入れる必要がある。
5. **崩れた別の文候補**（助詞が 1 文字の漢字になっただけ: と→と可、し→氏）→ 1.08 で済み（サブエージェント B）。すでに出した文と、読み 1 文字の語だけが違う別の文は、バーの枠に数えず候補の最後に回す。zenz なし: log one 86.6 → 87.1%、AJIMEE one 67.5 → 68.0%、ksr 1.8 → 3.3%（崩れた候補が下がって予測が見える位置に来た）。

評価の基準値（1.08、dev、zenz-tweets.gguf を使う zenz あり）:
- log one=94.0% taps=1.31 conv top1=85.9% miss=3.3% / part vis=29.6%
- AJIMEE one=86.5% top1=84.8% / 口語 one=96.0% top1=93.5% / ksr=3.2%（予測の評価は zenz を使わない）

ほかに分かっていること:
- ~~zenz の文から語を切り出すとき、語をまたいだ切れ端（「えをいい」など）がそのまま学習されている~~ → 1.08 で済み。文の学習で 1.5%（9,474 個中 142 個）がこの切れ端だった。読みと同じひらがなで辞書の語でもないものは、学習しない・語ペアにも入れない（`Converter.worthLearning`）。
- 入力前の文（context_before）が空になるのは、0.99 以降の確定の 21%。ほとんどは正当（検索窓の新しい検索、スプレッドシートの新しいセル、送信の直後）。続けて打っている途中で空になるのは Chrome 13%、ChatGPT 14%。アプリが何も返さない（入力中の読みさえ無い）のは全体の 2% ほど。zenz のない PC では測れないので、自前で文脈を補う処理は入れていない。
- 打ちかけの予測は効いている（サブエージェント、YouTube など）。
- 部分確定（長い読みの先頭の語だけを確定）はログ全体で 104 回あり、71 回が 7 番目以降だった。評価器は 12/04 からこれを打っていた読みの候補列で採点する（`part n= vis=`）。

## 他の OSS IME から（12/04 調査）
試して入れなかったもの:
- フリック方向のミス（同じキーの別の段: い⇄う）を直す（azooKey の誤り訂正）: ログで「消して打ち直した 1 文字違い」8 件のうち該当 0 件。効く根拠がなく、余計な直しが出るだけなので入れていない。
- 全角カタカナ候補を決まった位置へ上げる（Mozc の t13n promotion）: 3〜5 番目のどこに置いても log one が下がった（89.2 → 88.1〜89.0%）。

まだ試していない候補（効きそうな順）:
1. zenz の再ランクで、学習した語を下げない（azooKey `ZenzCandidateEvaluator.swift` の learningPriority: 学習語のトークンに読みの長さに応じた加点）。PC で zenz を動かせる環境で測る。
2. 学習の日数減衰（azooKey `LearningMemory.swift`: 32 日ごとに回数を半分、128 日使わなければ消す）。保存形式に日付が要る。
3. 出したのに選ばれない予測を引っ込める（Mozc `user_history_predictor.cc` の MaybeRemoveUnselectedHistory: 表示回数に対する選択率が 0.05 未満なら消す）。
4. 文節の区切りの学習（Mozc `user_boundary_history_rewriter.cc`）と、順位を変えたときだけ書く文脈つきの学習（`user_segment_history_rewriter.cc`）。
5. zenz の推論が遅いときの打ち切りと休止（Karukan: 500ms で打ち切り、2 秒から倍々で最大 60 秒休む）。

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
- 改善ループの指示書は `docs/GOAL_opencode.md`。GLM や DeepSeek が出してきたパッチは、必ず自分で測り直してから取り込む。
- 作者が GitHub に直接ファイルを上げることがあるので、push する前に `git pull --rebase` する。
- Windows で作業するとき:
  - パスが長いフォルダでは llama.cpp のビルドが「ファイル名または拡張子が長すぎます」で止まる。短いフォルダに置くか、`subst Q: <フォルダ>` で短いドライブにしてから `Q:` で gradlew を動かす。
  - `python3` がないことがある。setup.sh などは、`python` を呼ぶだけの `python3` を PATH に置いて動かす（`PYTHONUTF8=1` も付ける）。
  - zenz を PC で動かす（12/04 から。スマホと同じ条件で測れる）:
    - コンパイラは llvm-mingw（GitHub の mstorsjo/llvm-mingw、ucrt-x86_64 の zip を `C:\Users\ms202\tools\` に展開済み。管理者権限は要らない）。cmake と ninja は Android SDK の `cmake\3.22.1\bin` のものを使う。
    - `PATH` に llvm-mingw の `bin` と SDK の cmake の `bin` を足し、`JAVA_HOME` を設定して、短いパス（`subst Q:`）から `tools/loop/build_zenz_host.sh` を実行する。実行時ライブラリは静的リンクするので、できた `libzenzjni.dll` はそれだけで読める。
    - スマホで使っているモデルは作者がツイートで学習したもの（私的なデータ）。Google ドライブの `zenz-tweets.gguf` を `build/zenz/`（git の対象外）に置くと、`setup.sh` が `ZENZ_MODEL` に設定する。
    - zenz ありの評価は遅い（log の 1 件で 0.3 秒ほど、全部で 10 分前後）。試行の途中は `NOZENZ=1 tools/loop/eval_all.sh …`（zenz なし）で絞り込み、採否は zenz ありで決める。
