#!/usr/bin/env bash
# Shared helper sourced by tools/*/build.sh to ensure llvm-mingw is on PATH.
# Resolution order:
#   1. Already on PATH (e.g. GitHub Actions ci-test-assets.yml or `nix develop`)
#   2. $LLVM_MINGW_ROOT/bin
#   3. Nix Flake output from sibling amphora-engine (`#macos-llvm-mingw` / `#android-llvm-mingw`)

ensure_llvm_mingw() {
  if command -v x86_64-w64-mingw32-clang >/dev/null 2>&1; then
    return 0
  fi

  if [ -n "${LLVM_MINGW_ROOT:-}" ] && [ -x "${LLVM_MINGW_ROOT}/bin/x86_64-w64-mingw32-clang" ]; then
    export PATH="${LLVM_MINGW_ROOT}/bin:${PATH}"
    return 0
  fi

  local repo_root engine attr out
  repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
  engine="${AMPHORA_ENGINE:-${repo_root}/../amphora-engine}"

  if command -v nix >/dev/null 2>&1 && [ -f "${engine}/flake.nix" ]; then
    case "$(uname -s)" in
      Darwin) attr="macos-llvm-mingw" ;;
      Linux)  attr="android-llvm-mingw" ;;
      *)      attr="" ;;
    esac
    if [ -n "$attr" ]; then
      out="$(nix build --no-link --print-out-paths "${engine}#${attr}")"
      if [ -x "${out}/bin/x86_64-w64-mingw32-clang" ]; then
        export PATH="${out}/bin:${PATH}"
        return 0
      fi
    fi
  fi

  echo "error: x86_64-w64-mingw32-clang not found on PATH." >&2
  echo "Provide llvm-mingw via PATH, LLVM_MINGW_ROOT, or Nix + sibling amphora-engine (${engine})." >&2
  return 1
}
