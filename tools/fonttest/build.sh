#!/usr/bin/env bash
# Builds fonttest64.exe into out/ via llvm-mingw.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw

x86_64-w64-mingw32-clang -O2 -Wall -o out/fonttest64.exe fonttest.c -lgdi32
ls -l out
