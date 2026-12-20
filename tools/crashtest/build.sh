#!/usr/bin/env bash
# Builds crash64.exe and crash32.exe into out/ via llvm-mingw (or local mingw-w64 GCC).
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh

if ensure_llvm_mingw 2>/dev/null && command -v i686-w64-mingw32-clang >/dev/null 2>&1; then
  x86_64-w64-mingw32-clang -O2 -Wall -Werror -o out/crash64.exe crashtest.c
  i686-w64-mingw32-clang   -O2 -Wall -Werror -o out/crash32.exe crashtest.c
elif command -v x86_64-w64-mingw32-gcc >/dev/null 2>&1 && command -v i686-w64-mingw32-gcc >/dev/null 2>&1; then
  x86_64-w64-mingw32-gcc -O2 -Wall -Werror -o out/crash64.exe crashtest.c
  i686-w64-mingw32-gcc   -O2 -Wall -Werror -o out/crash32.exe crashtest.c
else
  ensure_llvm_mingw
fi
ls -l out/crash64.exe out/crash32.exe
