#!/usr/bin/env bash
# Can zenz continue the reading being typed? (ZenzPredDiag.kt: open v3 prompt, no EE01)
# usage: tools/predeval/zpred.sh SOURCE [SPLIT]
#   SOURCE = an eval directory (events.tsv) or tsv=FILE
# zenz: export ZENZ_LIB=$PWD/build/zenzhost/libzenzjni.so (tools/loop/build_zenz_host.sh)
#       ZENZ_MODEL, ZENZ_THREADS, ZPRED_K, ZPRED_MAX, ZPRED_SHOW are passed through
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
P="${1:?source}"; SPLIT="${2:-dev}"
JAR="$("$ROOT/tools/predeval/build.sh")"
java -Xmx3g -cp "$JAR" dev.flickime.engine.ZenzPredDiag "$ROOT/app/src/main/assets" "$P" "$SPLIT"
