#!/usr/bin/env bash
# Builds dnstest64.exe and dnstest32.exe into out/ via llvm-mingw.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw

x86_64-w64-mingw32-clang -O2 -Wall -o out/dnstest64.exe dnstest.c -ldnsapi -liphlpapi -lws2_32
i686-w64-mingw32-clang   -O2 -Wall -o out/dnstest32.exe dnstest.c -ldnsapi -liphlpapi -lws2_32
ls -l out
