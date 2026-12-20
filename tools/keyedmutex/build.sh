#!/usr/bin/env bash
# Builds keyedmutex64.exe into out/ via llvm-mingw (or $CC / local mingw-w64 GCC).
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh

LIBS=(-ld3d11 -ldxgi -ldxguid -luuid)

if [ -n "${CC:-}" ]; then
  "$CC" -O2 -Wall -Werror -o out/keyedmutex64.exe keyedmutex.c "${LIBS[@]}"
elif ensure_llvm_mingw 2>/dev/null; then
  x86_64-w64-mingw32-clang -O2 -Wall -Werror -o out/keyedmutex64.exe keyedmutex.c "${LIBS[@]}"
elif command -v x86_64-w64-mingw32-gcc >/dev/null 2>&1; then
  x86_64-w64-mingw32-gcc -O2 -Wall -Werror -o out/keyedmutex64.exe keyedmutex.c "${LIBS[@]}"
else
  ensure_llvm_mingw
fi
ls -l out/keyedmutex64.exe
