# CLAUDE.md — FlickIME

@AGENTS.md

## Where to Start
- Read [AGENTS.md](AGENTS.md) and [docs/HANDOFF.md](docs/HANDOFF.md) first for project architecture, conventions, evaluation scripts, and release history.
- If `CLAUDE.local.md` exists in the repo root (gitignored), read it for this machine's Windows paths, keystore details, and APK delivery steps.

## Current State (`main` @ v1.36 / `174aca4`)
- Single-user Android Japanese flick IME (target device: POCO F7).
- Pure Kotlin conversion/glide engine lives under `app/src/main/java/dev/flickime/engine/`; UI/IME service lives under `app/src/main/java/dev/flickime/`.
- Unit tests (`testDebugUnitTest`): 113 tests (103 passed, 10 host-gated `ZenzTest` skips when `ZENZ_LIB` / `ZENZ_MODEL` are unset, 0 failures).
- **Romaji keyboard (`Prefs.romajiInput` / `Layouts.romaji`) is frozen** per user request (keep off by default; do not extend unless asked).

## Core Workflow & Rules
- Reply concisely in Japanese; lead with conclusions and use plain explanations.
- Standard delivery workflow per feature/fix:
  1. Implement change and add unit tests under `app/src/test/java/dev/flickime/`.
  2. Bump `versionCode` and `versionName` in `app/build.gradle.kts` (currently `136` / `"1.36"`).
  3. Run unit tests + debug APK build (`testDebugUnitTest assembleDebug`).
  4. Sign APK with the shared debug keystore and deliver to the user's APK folder (never overwrite `%USERPROFILE%\.android\debug.keystore`).
  5. Write commit message in English with a `Co-Authored-By:` trailer, and push to `origin/main` (run `git pull --rebase` first if needed).
- **Privacy (Strict):** Never commit, print, or quote private user text or conversions from `eval/`, `out/`, JSONL logs, or personal `zenz-tweets.gguf` data.
