#!/usr/bin/env bash
# Builds standalone upstream Wine regression tests out-of-tree using llvm-mingw
# and a proton-wine source checkout (no Wine build tree required for ntdll tests).
#
# Usage:
#   WINE_SRC=../wine-arm64ec tools/winetests/build.sh
#
# Outputs into tools/winetests/out/:
#   ntdll_unwind64.exe   <- dlls/ntdll/tests/unwind.c
#   ntdll_virtual64.exe  <- dlls/ntdll/tests/virtual.c
#   win32u_d3dkmt64.exe  <- dlls/win32u/tests/d3dkmt.c (optional, if WINE_BUILD has generated headers)
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out

WINE_SRC="${WINE_SRC:-$(cd ../../../wine-arm64ec && pwd -P)}"
test -f "$WINE_SRC/include/wine/test.h" || {
  echo "winetests/build.sh: WINE_SRC does not look like a Wine tree: $WINE_SRC" >&2
  exit 1
}

build_inside() {
  local wine_src="$1"
  local out_dir="$2"
  local clang_inc
  clang_inc="$(find "$(dirname "$(command -v x86_64-w64-mingw32-clang)")/../lib/clang" -maxdepth 2 -name include -type d | head -n 1)"
  test -n "$clang_inc" || { echo "cannot locate clang builtin include dir" >&2; exit 1; }

  local tmp
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN

  for spec in \
    "ntdll_unwind64:unwind:$wine_src/dlls/ntdll/tests/unwind.c:-lntdll -luser32 -ladvapi32" \
    "ntdll_virtual64:virtual:$wine_src/dlls/ntdll/tests/virtual.c:-lntdll -luser32 -ladvapi32"
  do
    local name fn src libs
    name="$(printf '%s' "$spec" | cut -d: -f1)"
    fn="$(printf '%s' "$spec" | cut -d: -f2)"
    src="$(printf '%s' "$spec" | cut -d: -f3)"
    libs="$(printf '%s' "$spec" | cut -d: -f4)"

    cat > "$tmp/testlist_${name}.c" <<EOF
#define STANDALONE
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <wine/test.h>

const char * __cdecl __wine_dbg_strdup( const char *str )
{
    return wine_dbg_sprintf( "%s", str ? str : "(null)" );
}

extern void func_${fn}(void);
const struct test winetest_testlist[] = {
    { "${fn}", func_${fn} },
    { 0, 0 }
};
EOF

    # shellcheck disable=SC2086
    x86_64-w64-mingw32-clang -O2 -nostdinc \
      -D__WINESRC__ -D__WINE_PE_BUILD -D_UCRT -Wno-format \
      -I"$wine_src/include" -I"$wine_src/include/msvcrt" -isystem "$clang_inc" \
      -o "$out_dir/${name}.exe" "$src" "$tmp/testlist_${name}.c" $libs
  done
}

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw
build_inside "$WINE_SRC" "$PWD/out"

ls -lh out/*.exe
