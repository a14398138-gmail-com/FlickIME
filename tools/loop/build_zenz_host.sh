#!/usr/bin/env bash
# Builds libzenzjni for this PC (Linux: .so, macOS: .dylib, Windows: .dll) from app/src/main/cpp, so the JVM
# evaluators can rerank with zenz like the phone does. Needs cmake, a C++17 compiler and a JDK (for jni.h).
# Windows (Git Bash): put llvm-mingw's bin (clang, clang++) and a cmake + ninja (the Android SDK's cmake/<ver>/bin
# has both) on PATH, set JAVA_HOME, and keep the repository on a short path (or subst a drive letter onto it):
# llama.cpp's object paths pass Windows' 260-character limit otherwise. The runtime is linked in statically, so
# the .dll loads without llvm-mingw on PATH.
# usage: tools/loop/build_zenz_host.sh   → prints the library path (use it as ZENZ_LIB)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
B="$ROOT/build/zenzhost"
mkdir -p "$B"
EXTRA=()
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXTRA=(-G Ninja -DCMAKE_C_COMPILER=clang -DCMAKE_CXX_COMPILER=clang++ -DCMAKE_SHARED_LINKER_FLAGS=-static) ;;
esac
cmake -S "$ROOT/app/src/main/cpp" -B "$B" -DCMAKE_BUILD_TYPE=Release -DGGML_NATIVE=ON "${EXTRA[@]}" >"$B/configure.log" 2>&1 || { tail -30 "$B/configure.log" >&2; exit 1; }
cmake --build "$B" --target zenzjni -j"$( (nproc || sysctl -n hw.ncpu) 2>/dev/null || echo 4)" >"$B/build.log" 2>&1 || { tail -30 "$B/build.log" >&2; exit 1; }
LIB="$(ls "$B"/libzenzjni.* | head -1)"
# Java on Windows needs C:/… paths, not Git Bash's /c/…
if command -v cygpath >/dev/null; then cygpath -m "$LIB"; else echo "$LIB"; fi
