#!/usr/bin/env bash
# Every candidate list after every key press (GoldenDump.kt): run before and after a refactor of candidates()
# and compare the two files (cmp); they must be identical.
# usage: tools/predeval/golden.sh OUT log=EVAL_DIR ajimee=build/ajimee.tsv casual=tools/eval/casual.tsv
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="${1:?out}"; shift
JAR="$("$ROOT/tools/predeval/build.sh")"
java -Xmx3g -cp "$JAR" dev.flickime.engine.GoldenDump "$ROOT/app/src/main/assets" "$OUT" "$@"
