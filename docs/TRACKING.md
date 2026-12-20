# 进度

> 只记当前活跃基线、近期里程碑与可复现证据；稳定心智模型与文档索引见 [`README.md`](README.md)，架构决策与理由见 [`research/12-REWRITE-DESIGN.md`](research/12-REWRITE-DESIGN.md)，待办队列见 [`research/21-AUDIT-AND-PENDING-TRACKER.md`](research/21-AUDIT-AND-PENDING-TRACKER.md)。  
> **`M0–m3.35`（2026-11-08 至 2026-12-16）全部早期里程碑、补丁清单与 FTL / UI 历史记录已归档至 [`archive/TRACKING-M0-M3.35.md`](archive/TRACKING-M0-M3.35.md)。**

## 当前基线（2026-12-20）

- **当前 Android 配方：`2026.12-m3.38`**（`amphora-wine-11.0-dce50f8c3ee4-fex-727948a-gfx-6f992c01`，`amphora-engine` `32faa4e` 纯 Nix Flake 构建，CI `50511333212`，bot 直推 `2b3000c`；`.tar.xz` `88,352,080 B` / `1,802` 文件 / 解包 `615,272,008 B` / sha256 `64af5ccd…`，首个无 `format` 统一 target manifest 产物；组件：`proton-wine` `dce50f8c3e`、FEX `727948a`、DXVK `v3.1.1-240`、vkd3d-proton `v3.1-90`、Mesa `26.3.1` Turnip + Vulkan Wrapper）。
  - **同期 macOS 产物**：`macos.yml` CI `50511333481` 在 `xcode-27` 产出首个无 `format` macOS Release `amphora-macos-arm64-wine-wine-12.0-rc2-a2dbe4e6354d-fex-8d41b19-gfx-1dc18224`（Wine 12.0-rc2 + FEX + KosmicKrisp + DXMT / Mullion）。
  - **纯 Nix 构建底座与前序 Nix 版本**：`amphora-engine` `main` 已全面切至纯 Nix Flake（`pins.json` 为上游版本单一真相；`plan` 探测 R2 签名二进制缓存，命中走免费 `ubuntu-24.04`、重型未命中走 Blacksmith 8 vCPU，外部 Fork PR 强制免费 runner；BuildStream 最后一版归档在 tag `archive/buildstream-last-m3.35`）。此前 `m3.36`（PR #1 `5a49aa5`，CI `50034754809`，bot `0efbe55`，sha256 `fc5766bc…`）与 `m3.37`（`5e13eb1`，B2.1–B2.3：R2 裁剪加固、Android ELF 零绝对 RPATH 门禁、暂存树哈希入 `gfx`）均已完成；2026-12-17 审计 Batch 1、B2.1–B2.3 与 8 项历史待定决策已全部落定（明细见 [`21`](research/21-AUDIT-AND-PENDING-TRACKER.md)）。
- **活跃组织与线上服务**：`amphora-build`（`amphora`、`amphora-engine`、`proton-wine`、`amphora-cache`、`amphora-plugin-itch`、`wrapper-bionic`、`panvk-bionic`；平级独立仓 `depotcore`；`amphora-dev` 冻结只读）。签名内容与着色器服务 `https://cache.amphora.build`（Ed25519 `keyId=amphora-cache-2026-12`，`amphora-channel-v1` 域分离 + 30 天 `expiresAt` 每周一/四自动续签，线上服务 `/v1/runtime/<target>/p1`、`/v1/fixes/v1` 与 14 个签名着色器池）。

## `amphora-core` 与 Wasm 插件运行时进展（S0 → E1）

- **`.apkg` Wasm 插件运行时、`.7z` 解压、`PrepareLaunch` 与 Android `:plugin-host` / FGS 落地（2026-12-20，`bdb3203`）**：
  - **纯 Rust `.7z` 与单文件 `.apkg` 分发**：`amphora-core::transfer` 引入纯 Rust `sevenz-rust2`（`0.28.0`，**0 C 依赖**）支持受限内存/条目安全 `.7z` 解压（含 `extract_prefix` / `extract_allowlist`）；`amphora-core::plugin` 落地单文件 Ed25519 签名 `.apkg` 插件包 `inspect` / `install`（校验发布者公钥与域名/密钥权限声明）。
  - **`PrepareLaunch` 与受控资源拉取**：新增 `CAP_LAUNCH_PREPARE = 32` 与 `PrepareLaunchEvent` / `PrepareLaunchResultEffect`（`amphora_plugin_v1.proto` 合计 **21 事件 + 23 效果 = 44**，精确压在 E1 判据 #4 `≤ 44` 门禁上限内），支持 PE 头 + AnyCPU `.NET` 架构探测、受保护启动环境变量过滤、运行期小配置文件原子落盘与受 `allowed_domains` 约束的 `fetch_allowed_url`。
  - **Android `:plugin-host` 双传输 + FGS + `:app` / macOS 接线**：`:plugin-host` 统一承载 **AIDL（Companion APK）+ Wasm（`.apkg`）双传输**（`:sdk` / `:plugin-api` / `:sample` 公开面零漂移，APK 含 **0 个 `.wasm`**）；新增 `WasmDownloadService`（`foregroundServiceType="dataSync"`，保障 Android 16 息屏长下载存活）；`:app` 商店 Tab 新增 `.apkg` 文件选择器与 Ed25519 公钥 / 网络域名 / 密钥读取权限信任确认框；macOS `amphora-cli` 补齐 `plugin install-bundle` 与 `plugin prepare-launch`（`./macos/smoke.sh` **20/20 Swift 6 PASS**）。
  - **Gemini Carbon 独立冷审**：检出 **6 High / 5 Medium / 2 Low**，已逐项裁决并修复闭环。
  - **`:sdk` / `:plugin-host` Wasm 桥接去重整固**：删除 `:sdk` 重复的 `WasmPluginBridge.kt`（`-491` 行生产代码净减），将 `WasmHostAdaptersTest`、`WasmPluginDebugActivity` 与 `StageE1Step0DeviceBenchmarkTest` 统一收口至 `:plugin-host`（单一来源 `WasmHostAdapters.kt`），`:sdk` / `:plugin-api` 公开面零漂移、`:sample` 零插件依赖。
  - **Y700 `HA262AAH` 实机端到端验收（无账号私有 E1 Wasm 商店插件）**：应用内安装 **214 KB `.apkg`** → 封面 **9/9** 缓存命中 → 经 `WasmDownloadService` FGS **跨息屏 179.5 s 完成 259 MiB 真实游戏安装** → 首次启动 **3.3 s** 完成冷态 `.7z` 离线启动运行期归档部署（`PrepareLaunch`）→ **6.0 s** 进入 Vulkan 3D 画面，实测 **120 Hz / 8.33 ms** 稳定帧步调；`tools/device/smoke.sh` **9/9 PASS（27 s）**。
- **Stage E1 传输接线与强杀收敛加固（2026-12-20，`a5a12ee`）**：
  - 打通 `RunTransferJob` 与宿主 `PluginWorkRunner` 并发驱动（Android / macOS 双端接线，`core` 零自建线程）；补齐禁止 HTTP 请求头黑名单（forbidden-header denylist）、大小写不敏感已提交路径收敛、稀疏/零分片文件处理与每 **4 MiB / 2 s** 周期性 checkpoint 刷盘。
  - **Y700 `HA262AAH` 实机验收**：真实下载中途执行 **20× `am force-stop` 强杀重启续传循环**，全量收敛且 **530 个文件逐字节一致性（byte-for-byte parity）通过**；`tools/device/smoke.sh` **9/9 PASS（28 s）**。
- **Stage E1 第 0 步：冻结契约 + Stage T T-1..T-4 修复 + `:sdk` OkHttp 5.3.2（2026-12-20，`714d3be`）**：
  - [`25`](research/25-E1-STEAM-EXPERIMENT-CONTRACT.md) 冻结 E1 七条判据、20+22 基线清单与沙箱限额（内存硬顶 `128 MiB`、事件/响应 `32 MiB`、fuel 默认 `2.5B` / 硬顶 `25B`、`wasm-release` `-O3`）；补齐协议版本协商（`HOST_PROTOCOL_VERSION = 1`）、确定性时钟/种子与 `allow_secret_read`。
  - Stage T 移除单文件 `sync_data()`，改为 v2 紧凑位图 checkpoint + `DirCaseCache` + 大文件优先（T-1）、429/503 重试与 `Retry-After`（T-3）、401/403 凭证刷新与 `url_query`（T-4）；Android `:sdk` 集成 `okhttp:5.3.2`（24 连接池 + HTTP/2 + 256 KiB JNA 合并写入，公开 ABI 零漂移）。
  - **Y700 `HA262AAH` 实测**：T-1 5,000 × 4 KiB 小文件 **`1,283–1,370 ms`（`3,651–3,898 files/s`，较 347 files/s 提升 10.5–11.2×）**；T-2 32 × 1 MiB **`164.3 ms`（`194.8 MiB/s`）**、JNA `write` 精确降为 **`128` 次（降 32×）**；Rust **50/50** + macOS **20/20** + Y700 `smoke.sh` **9/9 PASS（27 s）**；`libamphora_core.so` `3,494,160 B`。
- **Stage P：最小 `wasmi 2.0.6` 沙箱插件运行时 + `itch.io` 插件 + 双端接线（2026-12-20，`1732390`）**：
  - 新增 `core/amphora-plugin-proto`（`prost 0.14.6`，无 `protoc`）、`amphora-core::plugin`（`wasmi 2.0.6` 零 C 依赖、零宿主 import、fuel/内存/表限额、trap 自动重建、Ed25519 验签与发布者钉死、跨源 30x 剥离凭据头、全离线确定性 `replay_plugin_transcript`）、`core/plugins/itch`（`wasm32-unknown-unknown`）、Android `:sdk` `WasmPluginBridge` 与 macOS `MacPluginHost` + `amphora-cli plugin`。
  - Gemini Carbon 冷审（3 Blocker / 6 High / 3 Medium / 1 Low）全量闭环；Rust **47/47**、macOS **20/20**、三条远端 CI（`core` `50530589512`、`android` `50530589490`、`device-smoke` `50530589502` **44/44**）全绿；Fable 5.2 复盘 + Y700 真机 `wasmi` 基准实测 2.61 MiB / 50k 块清单 `-O3` 耗时 **`0.26 s` / `16.9 MiB` RAM**。
- **Stage T：纯 Rust 传输调度、5 段分片编解码与 `PluginHost` `opId`（2026-12-20，`58899d9`）**：
  - `amphora-core::transfer`（0 C 依赖）落地 5 段分片解码（AES-256-ECB+CBC → `VZip`/`VZstd`/`ZipSingle`/`Zlib`/`Zstd`/`Lzma`/`Raw` → SHA-1/SHA-256/MD5/CRC32/Adler32）、`download_file`、`run_archive_job` 与锁无关多 worker `TransferSession`；Android `Downloader.kt` 与 macOS `ResumableDownloader.swift` 收敛为薄 `ByteFetcher`；修复 `RuntimeManager.applyUpdate()` 取消竞态并落地 `PluginHost` `opId` 事前持久化 + `:plugin-api` `#7 opId`。Rust **39/39** + macOS **18/18** + Y700 `smoke.sh` **9/9 PASS（28 s）**；Gemini Carbon 2B/4H/3M/2L 冷审闭环。
- **S2：统一 `Recipe`、`SettingsCatalog`（54 项）与签名 Fixes 通道（2026-12-20，`6a58e6e`）**：
  - `amphora-core` 接管 `Recipe`（`target` + `fixesSeq` 鲜度下限）、全量 54 项 `SettingsCatalog` + D15 四层解析 + 平台门控、`amphora-channel-v1` Fixes 通道（单条容错、BOM/UTF-16 安全 INI 合并）与 macOS `MacSettingsManager` / `amphora-cli settings/fixes`；Fable 5.2 冷审（H1–H2 / M1–M7）闭环。Rust **32/32** + macOS **16/16** + `amphora-cache` 30 TS / 34 Py + Y700 `m3.38` `smoke.sh` **9/9 PASS（47 s）**。
- **S1：统一无 `format` 运行时通道、安装器与双宿主接线（2026-12-20，`f3305b2`）**：
  - 三仓同步去掉冗余 `format` 字段并统一 `target` 与常规文件统计口径；`amphora-core` 落地单信任根严格 Ed25519、Sans-I/O OTA 状态机、`DownloadTicket`、单 FD 流式校验解压、跨进程锁与 N-1 回滚；Android 删除 4 份 Kotlin 重复实现并闭环 `B3.1`；本仓落地 `macos/AmphoraKit` Swift 6 宿主库与 `amphora-cli`（**11/11 PASS**）；Fable 5.2 两轮冷审放行；Y700 `smoke.sh` **9/9 PASS（49 s）**。
- **S0：`amphora-core` go/no-go 门禁（2026-12-18，PR #4 → `7434b3d`）**：
  - 锁定 UniFFI 0.33 + JNA 5.19.1；Y700 `m3.37` A/B 实测 Rust 校验解压 **4,363–4,434 ms** vs Kotlin `TarXz` 10,933–11,319 ms（**~2.5×**，1,803 文件逐项一致）；`:app` Release APK 增量 **+885 KB**（< 1.5 MB 门禁），16 KB 页对齐含 RELRO 全绿；同步根治 `crash32` `run.sh log 120` 截断假失败（`a45e2b5` 新增 `run.sh log all`），`device-smoke` **44/44 PASS（301 s）** 合入 `main`。

## 设备验收与关键待决项

- **主力设备 Y700 `HA262AAH`（Adreno 830 / Android 16）**：当前运行纯净 CI `2026.12-m3.38`，最新 `tools/device/smoke.sh` **9/9 PASS（27 s）**；已完成 `.apkg` 应用内安装、9/9 封面缓存、259 MiB 息屏 FGS 下载（179.5 s）、20× `am force-stop` 530 文件逐字节一致性、3.3 s `.7z` 冷态运行期部署与 6.0 s Vulkan 3D 120 Hz / 8.33 ms 端到端验收。
- **双端与云端 CI 基线**：Rust `amphora-core`（含 `wasmi` + `sevenz-rust2` 0 C 依赖）、Swift 6 `macos/smoke.sh` **20/20 PASS**、Android 全量门禁 + `:sdk` / `:plugin-api` 零漂移 + 16 KB 对齐、云端 `device-smoke` **44/44** 均已验证；历史多厂商 FTL 矩阵（Galaxy S25 Ultra / S24 / S24 Exynos / S23 / Tab S8 Ultra / Pixel 9 / Pixel 11 / 小米 14 / razr+）见归档。
- **待决与已知未闭环项（精简）**：
  1. **Wasm 插件能力补齐与传输提速**：`PromptAuth`（表单/二维码）宿主 UI、通用来源重映射（`rebind`）、账号态在线流与 `CLOUD_SYNC` 待下一主线拍板；另实测 179.5 s / 259 MiB（`1.46 MiB/s`）瓶颈在慢 CDN 选源与 6 并发，已在 [`21`](research/21-AUDIT-AND-PENDING-TRACKER.md) 排入 `TransferSession` EWMA 自适应选源 + `10–12` 并发（不放开明文 HTTP，暂不做宿主 TLS 分片）。
  2. **已源码核实的跨端 Wine ARM64EC 缺陷**：`KiUserExceptionDispatcher` `0x1a0` 偏移错位（`aurora-steam-native#25`，`wine-arm64ec` 与 macOS `wine-12.0-rc2` 均命中）与 `TerminateThread` 杀持 `fd_cache_mutex` 线程退出死锁（`#30`），已归入 [`21`](research/21-AUDIT-AND-PENDING-TRACKER.md) §三 A。
  3. **平台层遗留缺陷队列**：`B3.2`（前缀恢复与 `resolveExeRewrite`）、`B3.3`（`SIGSTOP` 先 `SIGCONT` 与诊断脱敏）、`B3.4`（`CloudSaveFileBroker` / `SandboxPath` / JDK 21 workflow）、`B4.1`（`depotcore` 跨任务死锁）与 `B2.4–B2.5`（macOS 2 项 Wine 补丁），详见 [`21`](research/21-AUDIT-AND-PENDING-TRACKER.md)。
  4. **Android 底层性能深水区**：`FossilizeReplayer` 精准失效、`FexCacheManager` 去全树扫描、`fsync_wtab` 热路径剖析与 3A 内存归因（见 [`23`](research/23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md)）。
  5. **本地外设待补测**：实体蓝牙/USB 手柄与真实触摸软键盘拼音输入。

## 下一步候选主线（待用户拍板）

按 [`24`](research/24-ENGINEERING-CONTROL-AND-EXECUTION-PLAN.md) 一次只推进 1 条主线，当前 3 条候选路线待定：

1. **Wasm 认证 UI + `itch.apkg`**：在 `:app` / `:plugin-host` 补齐通用 `PromptAuth`（表单 + 二维码）交互并打包签名 `itch.apkg`，完成双端认证与下载实机闭环；
2. **极简 macOS 原生 SwiftUI App**：基于已双端验收的 `amphora-core` + `AmphoraKit`（20/20 Swift 6 smoke），构建最小可用原生桌面端；
3. **Android 底层运行时性能与稳定性**：按 [`23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md`](research/23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md) 推进快赢修复、同步热路径剖析、重型 3A 内存治理与平台层缺陷清零。

## 历史归档

- [`archive/TRACKING-M0-M3.35.md`](archive/TRACKING-M0-M3.35.md)：归档 `M1`（Bionic 构建与出画）、`M2`（FEX）、`M3`（图形栈 / AAudio / Android fsync / 原生手柄 / UBWC / OpenGL Zink / `present_wait` / 媒体解码 / 跨 GPU Fossilize / 云着色器 / Adreno 7xx UBWC 根治）、`M4`（SDK Maven 嵌入与 `:sample`）、`M6-Plugin` P0–P2、`m3.22`–`m3.35` 全站 UI 重构、多 GPU FTL 矩阵与 BuildStream 终版记录。
