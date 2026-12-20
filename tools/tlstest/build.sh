#!/usr/bin/env bash
# Builds tlstest64.exe and tlstest32.exe (bcrypt AES + WinHTTP HTTPS) into out/ via llvm-mingw.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw

x86_64-w64-mingw32-clang -O2 -Wall -o out/tlstest64.exe tlstest.c -lbcrypt -lwinhttp
i686-w64-mingw32-clang   -O2 -Wall -o out/tlstest32.exe tlstest.c -lbcrypt -lwinhttp
ls -l out
