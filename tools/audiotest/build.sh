#!/usr/bin/env bash
# Builds audiotest for 64-bit (x86_64) and 32-bit (i386) into out/ via llvm-mingw.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw

x86_64-w64-mingw32-clang -O2 -Wall -o out/audiotest64.exe audiotest.c -lole32 -ldsound -lwinmm -luuid -lm
i686-w64-mingw32-clang   -O2 -Wall -o out/audiotest32.exe audiotest.c -lole32 -ldsound -lwinmm -luuid -lm
ls -l out
