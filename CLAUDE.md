# CLAUDE.md — FlickIME

@AGENTS.md

## Where to Start
- Read [AGENTS.md](AGENTS.md) and [docs/HANDOFF.md](docs/HANDOFF.md) first for project architecture, conventions, evaluation scripts, and release history.
- If `CLAUDE.local.md` exists in the repo root (gitignored), read it for this machine's Windows paths, keystore details, and APK delivery steps.

## Current State (`main` @ v1.46)
- Single-user Android Japanese flick IME (target device: POCO F7).
- Pure Kotlin conversion/glide engine lives under `app/src/main/java/dev/flickime/engine/`; UI/IME service lives under `app/src/main/java/dev/flickime/`.
- Unit tests (`testDebugUnitTest`): 136 tests (126 passed, 10 host-gated `ZenzTest` skips when `ZENZ_LIB` / `ZENZ_MODEL` are unset, 0 failures).
- v1.37 added next-word (zero query) predictions after a commit: `UserHistory` `nexts` table (separate from conversion `pairs`), `Converter.nextWords`, `PredEval` zero-query taps (`zq=`). v1.38 offers particles / auxiliaries as next words too (`nextWordFilter = 0`; setting `next_word_particles` switches back to 1).
- v1.39 repairs a kana typed on a neighbouring key (same flick, `KeySlips`) and わ ⇄ ゛ slips, and lets zenz judge slip repairs with the reading as it was meant (`Converter.zenzSlipShow = -1` second place, `zenzSlipFirst = 3` first place; narrow n-gram repairs stay as before). Measure with `tools/predeval/slip.sh` (`SLIP_KINDS`, `SLIP_DUMP`).
- v1.40 lets zenz choose among the best 3 slip repairs (`Converter.zenzSlipCandidates`) and also repairs another flick of the same key (`flickSlipPenalty = 2000`, zenz verdict only). The last committed word as the n-gram's left context (`Converter.leftWord`, `leftContext`) is wired up but off: no gain with zenz. `SLIP_DUMP` lines carry each repair's kind for offline sweeps. It also fixes the missed-゛ position shifting past text typed after it (`Converter.missedAfterEdit`) and clears the slip-repair caches when the history changes.
- v1.41 (editing): a held / slid ⌫ pauses (`KeyboardView.HIT_STOP_MS`) in front of 、。「」 etc. and where the composition ends (`DeleteStops`, `Prefs.deleteHitStop`); ⌫ flicked up deletes back to the previous stop, ◀▶ flicked up jump to it (`Action.DeleteToStop` / `JumpLeft` / `JumpRight`); a run that deleted 4+ committed chars offers 元に戻す (`CorrectionTracker.abandonRun`). 「」 typed for a kana next to や are repaired (`KeySlips`, `Converter.bracketSlipFixes`; だ」が → 誰が). When the app ends our composition itself (its own suggestion tapped), the IME stops writing it back (`FlickIMEService.compositionTaken`). zenz next-kana input prediction was measured (`tools/predeval/zpred.sh`) and not adopted.
- v1.42: the rainbow composing text only animates for `RAINBOW_ANIM_MS` after a key (each tick rewrote the text, and YouTube Music's search suggestions redrew under the finger, so taps were lost). HANDOFF 1.42 has a breakdown of where conversions still fail (12/04 / 12/08 dev) and the improvement ideas drawn from it.
- v1.43: the live conversion tints the words a nearly-as-likely sentence writes differently (`Converter.unsureSpans`, `unsureGapZenz = 1.0`, `Prefs.markUnsure`; ConvEval prints `unsure` precision / recall, `EVAL_UNSURE_SWEEP`). The log gains `touches` (key offsets + flick direction), `context_long` (80 chars) and `unsure`. Katakana-in-bar, digit cost (`EVAL_NUMBER_COST`), homophone context learning and chip-width capping were measured and dropped (HANDOFF 1.43). Savant / DeepSeek reviewed a masked failure set (`out/failset_masked.tsv`, never commit).
- v1.44: on 1-2 kana readings zenz stops a history pick from jumping first when it scores more than `reorderZenzGapShort` (1.0) worse than the first (12/08 dev top1 +2, nothing else moves). `historyJumpMinLen` (two picks before a jump on short readings) is measured and left off. Round 2 of the Savant / DeepSeek review (`out/review2_*_1208.md`) agrees on: fix the eval first, earlier prefix candidates for partial commits, notation-class preference, zenz for all candidates, a slip confusion table from real retypes.
- v1.45: the commit log records the bar as it was when the candidate was pressed (`FlickIMEService.noteBarPress`): `bar` (panel / next / split / live / plain), `seg_len`, `bar_slots` (on screen), `bar_dp`, `tap_x`, `bar_scroll_dp`. Round-3 experiment 1 (cuts of the lead sentence as early partial-commit candidates, `Converter.prefixTake` / `prefixOrder` / `prefixBeforeUnsure`, `EVAL_PREFIX_*`) is measured and left off: +1 partial commit on 12/08 dev, but 0.2-0.4 pt fewer answers visible in the bar.
- v1.46 (overnight OpenCode loops, re-measured): the whole-reading word / English / symbol / single-kanji buckets follow the order zenz already gave the one-word sentences it scored (`Converter.zenzAll = 1`, `zenzOrdered`); nothing is added to the zenz batch, so first places and speed do not move (+4 rows visible in the bar over 12/04 and 12/08, dev and test). DeepSeek's version (words added to the batch and allowed first place, `EVAL_ZENZ_ALL_K` / `_RANK` / `_KATA`) won top1 only on the dev split it was tuned on and lost it on the other three: left off. Savant's early exact-word slot (branch `loop/20261209-savant`) moved nothing outside 12/08 dev: not taken. Re-measure loop patches on splits they were not tuned on (`docs/GOAL_opencode.md` §6).
- **Romaji keyboard (`Prefs.romajiInput` / `Layouts.romaji`) is frozen** per user request (keep off by default; do not extend unless asked).

## Core Workflow & Rules
- Reply concisely in Japanese; lead with conclusions and use plain explanations.
- Standard delivery workflow per feature/fix:
  1. Implement change and add unit tests under `app/src/test/java/dev/flickime/`.
  2. Bump `versionCode` and `versionName` in `app/build.gradle.kts` (currently `146` / `"1.46"`).
  3. Run unit tests + debug APK build (`testDebugUnitTest assembleDebug`).
  4. Sign APK with the shared debug keystore and deliver to the user's APK folder (never overwrite `%USERPROFILE%\.android\debug.keystore`).
  5. Write commit message in English with a `Co-Authored-By:` trailer, and push to `origin/main` (run `git pull --rebase` first if needed).
- Token saving: hand low-skill, token-heavy chores to cheap models through OpenCode Go (`opencode-go/subq-savant-1.4-free` or `opencode-go/deepseek-v4.1-flash`); re-measure whatever they return before adopting it, and they never push.
- **Privacy (Strict):** Never commit, print, or quote private user text or conversions from `eval/`, `out/`, JSONL logs, or personal `zenz-tweets.gguf` data.
