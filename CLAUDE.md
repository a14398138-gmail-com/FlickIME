# CLAUDE.md — FlickIME

@AGENTS.md

## Where to Start
- Read [AGENTS.md](AGENTS.md) and [docs/HANDOFF.md](docs/HANDOFF.md) first for project architecture, conventions, evaluation scripts, and release history.
- If `CLAUDE.local.md` exists in the repo root (gitignored), read it for this machine's Windows paths, keystore details, and APK delivery steps.

## Current State (`main` @ v1.40)
- Single-user Android Japanese flick IME (target device: POCO F7).
- Pure Kotlin conversion/glide engine lives under `app/src/main/java/dev/flickime/engine/`; UI/IME service lives under `app/src/main/java/dev/flickime/`.
- Unit tests (`testDebugUnitTest`): 127 tests (117 passed, 10 host-gated `ZenzTest` skips when `ZENZ_LIB` / `ZENZ_MODEL` are unset, 0 failures).
- v1.37 added next-word (zero query) predictions after a commit: `UserHistory` `nexts` table (separate from conversion `pairs`), `Converter.nextWords`, `PredEval` zero-query taps (`zq=`). v1.38 offers particles / auxiliaries as next words too (`nextWordFilter = 0`; setting `next_word_particles` switches back to 1).
- v1.39 repairs a kana typed on a neighbouring key (same flick, `KeySlips`) and わ ⇄ ゛ slips, and lets zenz judge slip repairs with the reading as it was meant (`Converter.zenzSlipShow = -1` second place, `zenzSlipFirst = 3` first place; narrow n-gram repairs stay as before). Measure with `tools/predeval/slip.sh` (`SLIP_KINDS`, `SLIP_DUMP`).
- v1.40 lets zenz choose among the best 3 slip repairs (`Converter.zenzSlipCandidates`) and also repairs another flick of the same key (`flickSlipPenalty = 2000`, zenz verdict only). The last committed word as the n-gram's left context (`Converter.leftWord`, `leftContext`) is wired up but off: no gain with zenz. `SLIP_DUMP` lines carry each repair's kind for offline sweeps. It also fixes the missed-゛ position shifting past text typed after it (`Converter.missedAfterEdit`) and clears the slip-repair caches when the history changes.
- **Romaji keyboard (`Prefs.romajiInput` / `Layouts.romaji`) is frozen** per user request (keep off by default; do not extend unless asked).

## Core Workflow & Rules
- Reply concisely in Japanese; lead with conclusions and use plain explanations.
- Standard delivery workflow per feature/fix:
  1. Implement change and add unit tests under `app/src/test/java/dev/flickime/`.
  2. Bump `versionCode` and `versionName` in `app/build.gradle.kts` (currently `140` / `"1.40"`).
  3. Run unit tests + debug APK build (`testDebugUnitTest assembleDebug`).
  4. Sign APK with the shared debug keystore and deliver to the user's APK folder (never overwrite `%USERPROFILE%\.android\debug.keystore`).
  5. Write commit message in English with a `Co-Authored-By:` trailer, and push to `origin/main` (run `git pull --rebase` first if needed).
- Token saving: hand low-skill, token-heavy chores to cheap models through OpenCode Go (`opencode-go/subq-savant-1.4-free` or `opencode-go/deepseek-v4.1-flash`); re-measure whatever they return before adopting it, and they never push.
- **Privacy (Strict):** Never commit, print, or quote private user text or conversions from `eval/`, `out/`, JSONL logs, or personal `zenz-tweets.gguf` data.
