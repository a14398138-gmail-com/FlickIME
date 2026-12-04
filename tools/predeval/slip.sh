#!/usr/bin/env bash
# Forgotten ゛ / ゜ / 小: are the author's conversions still on top when one mark is dropped? (SlipEval.kt)
# usage: tools/predeval/slip.sh EVAL_DIR [dev|test]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
P="${1:?eval dir}"; SPLIT="${2:-dev}"
JAR="$("$ROOT/tools/predeval/build.sh")"
java -Xmx3g -cp "$JAR" dev.flickime.engine.SlipEval "$ROOT/app/src/main/assets" "$P" "$SPLIT"
