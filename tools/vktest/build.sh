#!/usr/bin/env bash
# Builds vktest for the three architectures Wine runs here, into out/ via llvm-mingw.
#   VULKAN_HEADERS  a Vulkan-Headers include directory (default: Homebrew's or /usr/include)
# shaders.h is checked in; regenerate it after editing the shaders with
#   ./build.sh shaders     (needs glslangValidator)
set -euo pipefail
cd "$(dirname "$0")"

if [ "${1:-}" = shaders ]; then
  tmp="$(mktemp -d)"
  glslangValidator -V --quiet -x -o "$tmp/vert" triangle.vert
  glslangValidator -V --quiet -x -o "$tmp/frag" triangle.frag
  {
    echo "/* Generated from triangle.vert and triangle.frag: glslangValidator -V -x. Do not edit. */"
    echo "static const uint32_t triangle_vert[] = {"; cat "$tmp/vert"; echo "};"
    echo "static const uint32_t triangle_frag[] = {"; cat "$tmp/frag"; echo "};"
  } > shaders.h
  rm -rf "$tmp"
  exit 0
fi

# shellcheck source=../mingw-env.sh
source ../mingw-env.sh
ensure_llvm_mingw

if [ -n "${VULKAN_HEADERS:-}" ]; then
  headers="$VULKAN_HEADERS"
elif command -v brew >/dev/null 2>&1 && [ -f "$(brew --prefix vulkan-headers 2>/dev/null)/include/vulkan/vulkan.h" ]; then
  headers="$(cd "$(brew --prefix vulkan-headers)/include" && pwd -P)"
elif [ -f /usr/include/vulkan/vulkan.h ]; then
  headers="/usr/include"
else
  echo "error: vulkan/vulkan.h not found; set VULKAN_HEADERS or install vulkan-headers." >&2
  exit 1
fi
test -f "$headers/vulkan/vulkan.h" || { echo "no vulkan/vulkan.h under $headers" >&2; exit 1; }

# Isolate vulkan headers so host /usr/include stdint.h never shadows mingw headers.
vk_inc="$(mktemp -d)"
trap 'rm -rf "$vk_inc"' EXIT
ln -s "$headers/vulkan" "$vk_inc/vulkan"
[ -d "$headers/vk_video" ] && ln -s "$headers/vk_video" "$vk_inc/vk_video" || true

mkdir -p out
for pair in aarch64:vktest-arm64 x86_64:vktest64 i686:vktest32; do
  "${pair%%:*}-w64-mingw32-clang" -O2 -Wall -I"$vk_inc" -o "out/${pair##*:}.exe" vktest.c -luser32
done
for pair in x86_64:presentwait64 i686:presentwait32; do
  "${pair%%:*}-w64-mingw32-clang" -O2 -Wall -Werror -I"$vk_inc" -o "out/${pair##*:}.exe" presentwait.c -luser32
done
ls -l out
