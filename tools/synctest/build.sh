#!/usr/bin/env bash
# Builds synctest64.exe, fsyncstress64.exe, and p0test64.exe into out/ via llvm-mingw.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw

x86_64-w64-mingw32-clang -O2 -Wall -o out/synctest64.exe synctest.c
x86_64-w64-mingw32-clang -O2 -Wall -o out/fsyncstress64.exe fsyncstress.c
x86_64-w64-mingw32-clang -O2 -Wall -o out/p0test64.exe p0test.c
ls -l out
