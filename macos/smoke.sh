#!/usr/bin/env bash
# Builds amphora-core, generates Swift 6 UniFFI bindings, compiles AmphoraKit +
# amphora-cli + the macOS E2E test suite with `-swift-version 6 -warnings-as-errors`,
# and executes the full S1+S2 dual-host verification against a local HTTP server.
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
core_dir="$repo_root/core"
macos_dir="$repo_root/macos"
out="$(mktemp -d)"
server_pid=""

cleanup() {
  if [[ -n "$server_pid" ]]; then
    kill "$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
  fi
  chmod -R u+w "$out" 2>/dev/null || true
  rm -rf "$out"
}
trap cleanup EXIT

(
  cd "$core_dir"
  cargo build --release --locked -p amphora-core
  cargo build --profile wasm-release --locked --target wasm32-unknown-unknown -p amphora-plugin-itch
  cargo run --release --locked -q -p uniffi-bindgen -- generate \
    --library target/release/libamphora_core.dylib --language swift --out-dir "$out/bindings"
)

itch_wasm="$core_dir/target/wasm32-unknown-unknown/wasm-release/amphora_plugin_itch.wasm"

mkdir -p "$out/build"

# 1. Build AmphoraKit Swift 6 dynamic library + module (wraps UniFFI bindings cleanly)
swiftc -swift-version 6 -warnings-as-errors -parse-as-library \
  -module-name AmphoraKit \
  -emit-module -emit-module-path "$out/build/AmphoraKit.swiftmodule" \
  -emit-library -o "$out/build/libAmphoraKit.dylib" \
  -Xlinker -install_name -Xlinker "@rpath/libAmphoraKit.dylib" \
  -Xcc -fmodule-map-file="$out/bindings/AmphoraCoreFFI.modulemap" \
  -I "$out/bindings" \
  -L "$core_dir/target/release" -lamphora_core \
  -Xlinker -rpath -Xlinker "$core_dir/target/release" \
  "$out/bindings/AmphoraCore.swift" \
  "$macos_dir/AmphoraKit/RuntimeChannelClient.swift" \
  "$macos_dir/AmphoraKit/ResumableDownloader.swift" \
  "$macos_dir/AmphoraKit/MacRuntimeManager.swift" \
  "$macos_dir/AmphoraKit/MacSettingsManager.swift" \
  "$macos_dir/AmphoraKit/MacPluginHost.swift"

# 2. Build amphora-cli binary linking AmphoraKit
swiftc -swift-version 6 -warnings-as-errors -parse-as-library \
  -module-name AmphoraCli \
  -I "$out/build" -I "$out/bindings" \
  -Xcc -fmodule-map-file="$out/bindings/AmphoraCoreFFI.modulemap" \
  -L "$out/build" -lAmphoraKit \
  -L "$core_dir/target/release" -lamphora_core \
  -Xlinker -rpath -Xlinker "$out/build" \
  -Xlinker -rpath -Xlinker "$core_dir/target/release" \
  "$macos_dir/amphora-cli/main.swift" \
  -o "$out/build/amphora-cli"

# 3. Build AmphoraKit E2E test runner
swiftc -swift-version 6 -warnings-as-errors -parse-as-library \
  -module-name AmphoraKitTests \
  -I "$out/build" -I "$out/bindings" \
  -Xcc -fmodule-map-file="$out/bindings/AmphoraCoreFFI.modulemap" \
  -L "$out/build" -lAmphoraKit \
  -L "$core_dir/target/release" -lamphora_core \
  -Xlinker -rpath -Xlinker "$out/build" \
  -Xlinker -rpath -Xlinker "$core_dir/target/release" \
  "$macos_dir/tests/AmphoraKitTests.swift" \
  -o "$out/build/amphora-kit-tests"

# 4. Launch local HTTP test server (waits on port file, no arbitrary sleep)
port_file="$out/server.port"
python3 "$macos_dir/tests/mock_server.py" --root "$out/serve" --port-file "$port_file" &
server_pid=$!

for _ in $(seq 1 100); do
  if [[ -s "$port_file" ]]; then
    break
  fi
  python3 -c 'import time; time.sleep(0.05)'
done
if [[ ! -s "$port_file" ]]; then
  echo "mock_server.py failed to start" >&2
  exit 1
fi
port="$(tr -d '[:space:]' < "$port_file")"

# 5. Execute all 20 macOS AmphoraKit + amphora-cli S1+S2+T+P E2E tests
"$out/build/amphora-kit-tests" \
  "http://127.0.0.1:$port" \
  "$out/serve" \
  "$out/work" \
  "$out/build/amphora-cli" \
  "$itch_wasm"
