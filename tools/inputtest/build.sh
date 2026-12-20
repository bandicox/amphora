#!/usr/bin/env bash
# Builds inputtest for 64-bit (x86_64) and 32-bit (i386) into out/ via llvm-mingw.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw

x86_64-w64-mingw32-clang -O2 -Wall -o out/inputtest64.exe inputtest.c -luser32 -ldinput8 -ldxguid -lole32
i686-w64-mingw32-clang   -O2 -Wall -o out/inputtest32.exe inputtest.c -luser32 -ldinput8 -ldxguid -lole32
ls -l out
