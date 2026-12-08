#!/usr/bin/env bash
# Slips (a forgotten ゛ / ゜ / 小, a neighbouring key, ま / わ ⇄ ゛): are the author's conversions still on top when one
# slip is put into the reading? (SlipEval.kt; SLIP_KINDS, SLIP_DUMP, zenz with ZENZ_LIB)
# usage: tools/predeval/slip.sh EVAL_DIR [dev|test]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
P="${1:?eval dir}"; SPLIT="${2:-dev}"
JAR="$("$ROOT/tools/predeval/build.sh")"
java -Xmx3g -cp "$JAR" dev.flickime.engine.SlipEval "$ROOT/app/src/main/assets" "$P" "$SPLIT"
