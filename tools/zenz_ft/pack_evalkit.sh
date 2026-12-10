#!/usr/bin/env bash
# Packs what colab_eval.ipynb reads from Drive (FlickIME-ft/evalkit) into OUT (default build/evalkit):
#   cpp.tar.gz        the zenz JNI and llama.cpp (app/src/main/cpp at HEAD); the notebook builds it with CUDA
#   assets.tar.gz     the engine's assets without zenz.gguf (the models come from elsewhere)
#   flickime-eval.jar ConvEval with the engine and the Kotlin runtime (JAR, default the v1.49 one)
#   data.tar.gz       the eval sets: data/eval (12/04), data/eval_1208, data/eval_1209 (events.tsv each),
#                     data/ajimee.tsv, data/casual.tsv
# The logs are the author's own writing: the kit goes to the author's Drive only, never into git.
# usage: tools/zenz_ft/pack_evalkit.sh [OUT]   (env JAR, AJIMEE)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
OUT=${1:-build/evalkit}
JAR=${JAR:-build/predeval/v149.jar}
AJIMEE=${AJIMEE:-build/ajimee.tsv}
mkdir -p "$OUT"
git archive --format=tar.gz -o "$OUT/cpp.tar.gz" HEAD app/src/main/cpp
tar -czf "$OUT/assets.tar.gz" --exclude=zenz.gguf -C app/src/main assets
cp "$JAR" "$OUT/flickime-eval.jar"
T="$(mktemp -d)"
mkdir -p "$T/data/eval" "$T/data/eval_1208" "$T/data/eval_1209"
cp eval/events.tsv "$T/data/eval/"
cp out/eval_1208/events.tsv "$T/data/eval_1208/"
cp out/eval_1209/events.tsv "$T/data/eval_1209/"
cp "$AJIMEE" "$T/data/ajimee.tsv"
cp tools/eval/casual.tsv "$T/data/casual.tsv"
tar -czf "$OUT/data.tar.gz" -C "$T" data
rm -rf "$T"
ls -l "$OUT"
