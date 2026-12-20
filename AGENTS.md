# AGENTS.md

Amphora: an engine for running Windows games, designed as an embeddable SDK. Long term it is a native three-platform product (Android, macOS, Linux; D19). This repository (`amphora-build/amphora`) contains the Android SDK and App, and becomes the monorepo for the shared Rust control plane `core/` (D20).

## Read First

1. `docs/TRACKING.md`: current milestone status, device evidence, and known issues.
2. `docs/research/12-REWRITE-DESIGN.md`: settled architectural decisions D1–D21. Ask the user before proposing or implementing any change that conflicts with them.
3. `docs/research/13-SETTINGS-CATALOG.md`: settings catalog and precedence layers.
4. `docs/UI-DESIGN-SYSTEM.md`: `:ui` component catalog, tokens, motion rules, header budget, and IME focus contract (read before changing any UI).
5. `docs/README.md`: doc map, which document owns which kind of fact, and lifecycle of every doc; open work lives only in `docs/research/21-AUDIT-AND-PENDING-TRACKER.md`.

## Related Repositories (local directories under `~/co/github/`)

| Local Dir (`GitHub repo`) | Role |
|---|---|
| `amphora-steam` (`amphora-build/amphora`, this repo) | `:sdk`, `:ui`, `:app`, `:sample` (`:sdk`-only second host), `:plugin-{api,host,fixture,tck}` (doc 17), `core/` (`amphora-core`, D20), docs, `tools/` |
| `amphora-engine` (`amphora-build/amphora-engine`) | Pure Nix Flake runtime factory (Android Bionic + Apple Silicon macOS: Wine, FEX, DXVK, vkd3d-proton, Turnip, Wrapper, …); `pins.json` pins every upstream; CI publishes runtime Releases on `main` and pushes the `recipe.json` bump here |
| `amphora-cache` (`amphora-build/amphora-cache`) | Cloudflare Worker + R2 Ed25519-signed CDN for Runtime / Fixes / Fossilize Shader Cloud + reusable publish Actions |
| `amphora-plugin-itch` (`amphora-build/amphora-plugin-itch`) | Standalone itch.io game-source plugin APK (`build.amphora.plugin.itch`, consumes `build.amphora:amphora-plugin-api`) |
| `wine-arm64ec` (`amphora-build/proton-wine`) | Active Wine source on `amphora/exp-11.0-20261123b` (do **not** edit legacy `~/co/github/proton-wine` or `~/co/github/amphora`) |
| `depotcore` (`depotcore/depotcore`) | Standalone Steam depot library (`:depotcore-core`, `:depotcore-steam`) and companion plugin APK (`io.github.depotcore.amphora`) |

## Commands

```bash
./gradlew spotlessApply
./gradlew spotlessCheck lint testDebugUnitTest assembleDebug   # CI gate (.github/workflows/android.yml)
./gradlew :sample:assembleDebug :ui:publishToMavenLocal :sdk:publishToMavenLocal && tools/check-sdk-api.sh
adb -s HA262AAH install -r app/build/outputs/apk/debug/app-debug.apk   # Package: build.amphora
tools/device/smoke.sh            # Engine regression guard (~25-45s; runtime/driver/SessionHost changes ONLY, NOT UI-only edits); `smoke.sh full` runs full 45-item suite
tools/device/plugin-tck.sh       # 7-test Plugin Protocol v1.0 TCK (`PLUGIN_PKG=...` for external plugins)
(cd core && cargo fmt --check && cargo clippy --locked --all-targets -- -D warnings && cargo test --locked)   # core gate (.github/workflows/core.yml)
core/swift/smoke.sh              # Swift 6 smoke test of the UniFFI bindings (macOS)
tools/check-16k.py app/build/outputs/apk/release/app-release.apk   # 16 KB page gate (--relro for libraries we link)
```

Any Gradle build compiles `core/` through `:core` (`core/android`), so it needs rustup; the toolchain is pinned in `core/rust-toolchain.toml`.

After editing Kotlin, run `spotlessCheck` and relevant `testDebugUnitTest`. Match device verification to what actually changed:
- **UI / app / settings / interaction-only changes**: verify the changed screen/flow directly on Y700; **do NOT run `smoke.sh` as a ritual** (it runs headless `RunActivity` engine probes and has zero coverage of app UI or interactive flows).
- **Runtime / Wine / FEX / GPU driver / `:sdk` launch-pipeline (`SessionHost`, `SessionPlanner`, `PrefixStore`) changes**: get a pure runtime from `amphora-engine` GitHub Actions CI (free runner or Blacksmith + R2 cache; never compile official Android runtimes locally on Mac/VM) when engine binaries change, then install and run `smoke.sh` once to guard against low-level regressions.
- **Game compatibility & cross-GPU checks**: use real games (Steam/local) and GCP FTL (`tools/device/ftl-matrix.sh`) rather than treating synthetic smoke probes as compatibility proof. Test scripts wait on real completion/first-frame events—never add `sleep N`.

## Conventions

- `:app` may only consume `:sdk`'s public API; keep engine internals in `build.amphora.sdk.internal` marked `internal`. `:sample` must never depend on `:ui`: it proves a non-Amphora-themed host can embed `:sdk`.
- `:sdk` is in active `0.x` development (`SDK_VERSION = 0.3.0`): **public API is NOT frozen**. Evolve `:sdk`'s public API cleanly whenever a feature belongs in the SDK (never duplicate shadow types in `internal/` or push SDK capabilities into `:app` just to keep the snapshot hash unchanged), then refresh the accidental-drift guard via `tools/check-sdk-api.sh --update`.
- `:ui` is the single source of truth for reusable UI controls (`SearchField`, `TextInput`, `Segmented`, `Chip`, `GameCover`, `Modifier.pressScale`, etc.) per `docs/UI-DESIGN-SYSTEM.md`; never duplicate `BasicTextField`, search bars, card press animations, or cover placeholders inside `:app`.
- `:plugin-api` (AIDL contract, doc 17) depends on nothing but the Android SDK and Kotlin stdlib: no `:sdk`, `:ui`, Compose or coroutines (its build script strips the convention's coroutines dependency); never use `Bundle`. There are no external third-party plugins yet—prefer append-only evolution (`tools/check-plugin-api.sh --update`) to avoid unnecessary churn across installed APKs, and feel free to make clean breaking protocol improvements coordinated across our first-party plugins (`amphora-plugin-itch`, `depotcore`) using `tools/check-plugin-api.sh --update --force-breaking`.
- `core/` (`amphora-core`, Rust + UniFFI Cargo workspace, D20 / 12 §3.8) holds cross-platform contracts and pure logic only: no tokio, no HTTP/TLS, no global mutable state, synchronous APIs driven by the host (Sans-I/O for network flows). Process lifecycle, windowing/presentation, input, filesystem COW, GPU routing and `SessionHost`/`wineandroid` stay native. Hosts must not read/write core data directories, parse recipe/`.reg`/backup ZIPs, or reimplement Ed25519/settings merging.
- Do not add speculative extension points or interfaces until a second implementation exists (D1). Do not add Box64 or leave an interface for it (D5).
- Every user-facing setting belongs in `SettingsCatalog` with group, description, default, and rationale (D6); override precedence is `Recipe Default < User Global < Maintained Per-Game Fix < User Per-Game` (D15).
- **Pre-release / zero external users**: Amphora is still in pure internal development with **zero live external users**. Do not keep backwards-compatibility shims, multi-version schema fallbacks, or migration code for unreleased formats (manifests, recipes, backups, plugin protocols, `:sdk` APIs)—converge directly on one clean schema and update our repos in lockstep. Zero backwards compatibility with legacy implementations (`amphora_old`, `imagefs`); treat them as read-only reference (D11).
- Keep the user-facing experience free of manual GPU driver pickers (D4, 13 §4); engine-level automatic routing (Adreno Turnip vs. non-Adreno Vulkan Wrapper / experimental backend mounts per D4's 2026-12-07 revision) lives inside `:sdk`.
- Pin upstream component *versions* (Wine/FEX/DXVK/vkd3d-proton/Turnip) to the Valve Proton tag (version deviations need a device-reproduced issue in `TRACKING.md`, 12 §5.3); our own `proton-wine` / `wineandroid.drv` patches, `fixes/`, and `:sdk` evolve freely—fix gaps at the right layer instead of working around Wine in Kotlin just to skip a rebuild.
- Commit messages: `<scope>: <lowercase summary>`, e.g. `sdk`, `app`, `ui`, `docs`, `recipe 2026.11-m2`, `M2`.
- Keep docs concise and lead with conclusions (Chinese for internal design/tracking docs); `TRACKING.md` records only status and reproducible evidence, decisions and rationale belong in `12-REWRITE-DESIGN.md`, and open work belongs in `21-AUDIT-AND-PENDING-TRACKER.md` (collapse finished items to one line); write each fact once and link to it elsewhere (`docs/README.md` §四). Closed audits and reports move to `docs/archive/`.
- When syncing plans or conclusions with the user, explain the story and core mechanism (why it broke, which behavior or parameter is stuck; 1–2 key parameters are fine) instead of file/line lists, large code dumps or fixed templates; lay out both "worth fixing now" and "why not yet". Trim audit/sub-agent findings by project stage and the real threat model before presenting them.
- `docs/conversations/` holds local AI chat archives (`.gitignore`d, never committed).

## Runtime & Recipe

- `sdk/src/main/assets/amphora/recipe.json` pins the CI-published runtime (`name`, `url`, `sha256`, `size`, `files`, `bytes` from `runtime.env`; bump `id` and sync `components`).
- **Only install CI-published runtimes** from `amphora-engine` GitHub Actions (change `pins.json` → same-repo PR builds it → merge to `main` publishes the Release and auto-pushes the `recipe.json` bump); never compile official Android runtimes locally on Mac/VM.

## Device

- Primary reference device: Lenovo Legion Y700 `HA262AAH` (Adreno 830); test binaries live under `/sdcard/Download/amphora-test/` (see `tools/README.md`).
- DroidDeck (`com.droiddeck.launcher`) on the tablet is for controlled A/B comparisons only; turn off its debug switches afterwards.
