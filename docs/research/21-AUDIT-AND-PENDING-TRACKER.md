# 21 · 全仓深度审计与待定项推进清单

日期：2026-12-17（最后更新：2026-12-20）  
范围：`amphora`（`amphora-steam`）、`amphora-engine`、`amphora-cache`、`depotcore`、`wine-arm64ec`、`wrapper-bionic`、`amphora-plugin-itch`（及独立外部插件）。  
推进纪律：**一次只推进 1 个主题，先充分调研与对齐再改动，不跨仓并发铺摊子；每项完成后勾选并附验证证据。**  
2026-12-17 转向：D20 `amphora-core` 立即启动（见 [`12`](12-REWRITE-DESIGN.md) D19–D21 与 §3.8）。凡被 core 第一刀取代的 Kotlin / 旧原型修补项标「→ 并入 core S1」，不再在旧实现里修；留在平台层的真问题照常推进。

---

## 〇、`amphora-core` 切片计划（D20，主线）

来源：2026-12-17 Opus 5.5 与 Codex GPT-6.3 双评审共识。位置：本仓库根 `core/`（Cargo workspace，Rust + UniFFI）。

- [x] **S0 · go/no-go 门禁（2026-12-18，绑定定 UniFFI 0.33 + JNA 5.19.1，理由见 12 §3.8）**：`core/` workspace（Rust 1.100.1 锁定）+ `extract_archive`（先整包 size/sha256 校验再解压；严格 ustar，只收目录与普通文件，拒链接/pax/GNU 长名/穿越/重复项；只读 + 保留执行位；回调只在调用线程；取消与任何错误都删掉输出）；`:core` 模块（`core/android`）+ `amphora.android.rust-library` 约定插件；JVM 单测调真 Rust 并与 `TarXz` 逐项对照；Swift 6 冒烟（`core/swift/smoke.sh`）；`tools/check-16k.py` 进 CI；新 `core.yml`（fmt/clippy/test + `xcode-27` Swift 冒烟）。实测数据见 `TRACKING.md`。遗留：CI 耗时待首个 PR 实测；opt-level / 多线程 xz（runtime 包 25 个独立块）留 S1 按需调。
- [x] **S1 · 运行时通道与安装（2026-12-19，三仓落地 + Fable 5.2 冷评审及复修通过）**：统一无 `format` target manifest（D21：必填 `target` + 统一 `files`/`bytes` 常规文件口径）+ `amphora-cache` `/v1/runtime/<target>/p<N>` 签名通道（含 `expiresAt`、`amphora-channel-v1` 产物域前缀、每周两次定时重签防 30 天过期、强制正 `channelSeq` 与跨 target 防误发）+ 严格 Ed25519 单信任根（消灭 Kotlin 第二份实现与重复公钥）+ Sans-I/O OTA 检查（含单调防降级与未来时钟钳位）+ 内容绑定 `DownloadTicket` + 单 FD 流式校验/防穿越解压（Android 零链接；macOS 延迟校验防链式/APFS 大小写逃逸 + canonicalize 终验）、跨进程文件锁、原子切换与前置校验 N-1 离线回滚 + 启动 `recover()`；接入 Android（删除 Kotlin 侧 4 份重复实现、补齐 `B3.1` 下载上限/206 校验/瞬时取消接线/会话互斥与跨重启 OTA 分片保留）；同期落地本仓 `macos/` `AmphoraKit` Swift 6 宿主库 + `amphora-cli` 与 11 项 E2E 测试。**边界说明**：本阶段 macOS 交付范围包含消费端（`amphora-core` + `AmphoraKit` + `amphora-cli`）与 `amphora-engine` macOS GitHub Release 发布（draft-then-publish）；macOS 入库 `recipe.json` 与自动通道发布 workflow 留待首个 macOS recipe 钉版后接入。不碰玩家存档，不引数据库。
- [x] **S2 · 设置与 Fixes（2026-12-20，三仓落地 + Fable 5.2 独立冷审发现 H1–H2 / M1–M7 后逐项闭环）**：统一跨端 `Recipe` 解析与严格校验（必填 `target`、`fixesSeq` 鲜度下限、`deny_unknown_fields`、`parse_recipe_json_for_target`、确定性排序序列化，删除 Swift 侧重复 `MacRecipe`/`MacRuntimeArtifact`）；全量 54 项 `SettingsCatalog` 数据化入共核 + D15 四层解析 + `UnsupportedPlatform` 平台门控与写保护 + `plan_set_global`/`plan_set_game`/`plan_replace_game` 原子去重 + `SettingsFileStore` 仅在解析失败时隔离损坏文件并限额裁剪（Android `SettingsStore` `NonCancellable` 写盘防状态漂移）；Fixes 频道迁移至 `amphora-channel-v1`（`kind=fixes, target=all, slot=v1`、`expiresAt` 30 天 TTL + 每周两次同 seq 原地续签、`?sha=` 409 重试、空快照显式 `--allow-empty`/`X-Amphora-Allow-Empty` 护栏、服务端同 seq 防改内容 + 防撕裂跳过检查、单条容错解析与未知平台隔离、`u32` DWORD、`channelSeq > recipe.fixesSeq` 鲜度下限、`.fixes.lock` 落盘复检与篡改清 `.checked`、字节级 BOM/UTF-16 安全 INI 合并）；Android 启动延迟闸门消除冷启动与 `SessionPlanner` 双读竞态，macOS 新增 `MacSettingsManager` + `RuntimeChannelClient.syncFixes` + `amphora-cli settings/fixes`（`./macos/smoke.sh` **16/16 PASS**）。
- [x] **T · 共核传输调度、5 段标准解码与 `PluginHost` `opId` 闭环（2026-12-20，双端接入 + Gemini Carbon 冷审 2 Blocker / 4 High / 3 Medium / 2 Low 全部闭环）**：`amphora-core::transfer` 零 C 依赖纯 Rust 落地 5 段原生分片解码（AES-256-ECB(IV)+CBC → Valve `VZip`/`VZstd`/`ZipSingle` 及 `Zlib`/`Zstd`/`Lzma`/`Raw` → SHA-1/SHA-256/MD5/CRC32/Adler32(seed)）、单文件续传下载器（`download_file`，统一 HTTP 206 `Content-Range`/`Content-Length`/字节上限/416 重置/403 续签/镜像切换/限速/瞬时取消保 `.part`）、整包作业（`run_archive_job`，复用 S0 tar 解包 + 安全 ZIP 限额与大小写折叠）及多线程锁无关分块调度（`TransferSession`，核心不启线程、`write_all_at`、先 `sync_data` 再落盘 `checkpoint.json`、校验失配隔离脏分片）；Android `Downloader.kt` 与 macOS `ResumableDownloader.swift`（单共享 `URLSession` 多路复用 + 50 ms 轮询 `CancelToken` + HTTPS/loopback 重定向护栏）收敛为薄 `ByteFetcher`；同步修复 `RuntimeManager.applyUpdate` 取消竞态与 `PluginHost` `opId` 事前持久化 + `:plugin-api` 追加字段 `#7` `InstallRequest.opId` + `:plugin-fixture` 按 `(uid, opId)` 去重（现有 `depotcore`/`amphora-plugin-itch` APK 暂不动，待 P/E1 推进）。本地 Rust **39/39**、Swift 6 macOS **18/18**、Android 全量门禁 + 16 KB 对齐、Y700 `smoke.sh` **9/9（28 s）** 全绿。
- [x] **P · 最小 Wasm 沙箱插件运行时（`wasmi 2.0.6` + Protobuf v3 + 浏览器凭证模型）+ 真实 `itch.io` Wasm 插件 + Android/macOS 双端接线（2026-12-20，Gemini Carbon 独立冷审 3 Blocker / 6 High / 3 Medium / 1 Low 全量闭环）**：
  - **纯 Rust 零 C 依赖沙箱与契约**：新增 `core/amphora-plugin-proto`（`prost 0.14.6`，无 `protoc`）与 `amphora-core::plugin`（`wasmi 2.0.6`，`stable/std/validate/auto-dispatch`，禁用 `multi-memory`/`memory64`/`custom-page-sizes`，强制零宿主 import、严格导出签名校验、单线性内存 `max_memory_bytes` + `table_elements(4096)` + 单次 fuel 上限 + `dealloc` 独立 fuel 补给、trap/fuel 耗尽自动标毒并重建干净实例）；严格 Ed25519 manifest 验签（`amphora-plugin-v1\n` 域分离）与跨升级发布者公钥钉死、`allowed_domains`（含 `ByteFetcher` 整包下载重定向链路透传）/ 精确 `secret_domains` / `secret_slots` 隔离（跨源 30x 重定向清除全部 `secret_header_names` + RFC 9110 头部字符校验 + 错误信息脱敏，原始凭证永不进 Wasm 线性内存与录制回放）、文件锁保护的 `ops.json` 事前持久化 + `ScopedKvStore` + Stage T `ArchiveJob`（保留已有 `game_dir` inode 与 `ext4 +F` casefold）与 403 `SourceAuthExpired` 回调桥、全离线确定性 `replay_plugin_transcript`。
  - **真实 `itch.io` Wasm 插件与双宿主**：`core/plugins/itch` 编译至 `wasm32-unknown-unknown`（`wasm-release` **`271,975 B` / `265.6 KiB`**，零 import），覆盖 API Key 鉴权、已购/收藏/创作者库、搜索、6 个浏览频道（无依赖 HTML 解析与 `page:offset` 分页）、详情、butler 构建下载、收敛快路径、403 续签与 `ExePicker`；Android `:sdk` 落地 `WasmPluginBridge.kt`（`HttpUrlConnectionPluginHttpClient` 50 ms 取消轮询 + `AndroidKeystorePluginVault` 密钥失效自愈，`.wasm` 仅进测试 `hostNativeJar`，APK 零 `.wasm`）与 JVM E2E；macOS `AmphoraKit` 落地 `MacPluginHost.swift` + `amphora-cli plugin {list,install,replay}`（`./macos/smoke.sh` **20/20 PASS**）。
  - **实测体量与验收**：`cargo tree -p amphora-core -e build` 零 C 构建依赖；`libamphora_core.so`（AGP strip 后，含 S0+S1+S2+T+P）**`3,453,424 B`（`3.29 MiB`）**（其中 Stage P `.text` 约 **`1.02 MiB`**：`wasmi*` 631 KiB + `wasmparser` 138 KiB + `plugin` 275 KiB + `prost/proto` 3 KiB），`app-release.apk` **`9,624,836 B`（`9.18 MiB`）**，16 KB 页对齐含 RELRO 全绿；Rust **47/47**（`AMPHORA_REQUIRE_WASM_E2E=1`）、Swift 6 **20/20**、Android 全量门禁与 API 快照全绿；Y700 `HA262AAH` 实机装包跑 `smoke.sh` **9/9（28 s）** 零回归，且随后于 E1 阶段完成 Y700 `wasmi` 真机基准与全链路实测。旧外部 `amphora-plugin-itch`/`depotcore` APK 保持未动（P3）。
- [x] **E1 无账号 Wasm 商店实验与 `.apkg` / `PrepareLaunch` / Android `:plugin-host` 生产化闭环（2026-12-20，`714d3be` / `a5a12ee` / `bdb3203` + Gemini Carbon 冷审 6 High / 5 Medium / 2 Low 全量闭环）**：
  - **第 0 步（`714d3be`）**：[`25`](25-E1-STEAM-EXPERIMENT-CONTRACT.md) 冻结契约与限额、Stage T T-1..T-4 瓶颈修复（Y700 小文件 `3,651–3,898 files/s` 提升 10.5–11.2×；OkHttp 5.3.2 + 256 KiB JNA 合并 `194.8 MiB/s`、JNA `write` 降 32×）。
  - **并发传输与强杀收敛（`a5a12ee`）**：`RunTransferJob` 接入共核 + 双宿主 `PluginWorkRunner`、禁止头黑名单、大小写不敏感已提交路径收敛、稀疏/零分片处理、4 MiB / 2 s checkpoint 刷盘；Y700 实机 **20× `am force-stop`** 强杀重启续传收敛 + **530 文件逐字节一致性**通过，`smoke.sh` **9/9（28 s）**。
  - **`.apkg` 运行时、`.7z`、`PrepareLaunch` 与 Android FGS（`bdb3203`）**：纯 Rust `sevenz-rust2`（0.28.0，0 C 依赖）`.7z` 安全解压；单文件 Ed25519 `.apkg` 包 `inspect`/`install`；`CAP_LAUNCH_PREPARE = 32` + `PrepareLaunch`（proto 合计 **21 事件 + 23 效果 = 44**，压线满足 `≤ 44`）、PE + AnyCPU `.NET` 架构探测、受保护启动 env 过滤、`fetch_allowed_url`；Android `:plugin-host` 落地 **AIDL + Wasm 双传输**（`:sdk` / `:plugin-api` / `:sample` 零漂移，APK 0 `.wasm`）+ `WasmDownloadService`（`dataSync` FGS 保障 Android 16 息屏存活）；`:app` 商店 Tab 新增 `.apkg` 选择器与 Ed25519 公钥/域名/密钥读取确认框；macOS `amphora-cli` 补齐 `install-bundle` / `prepare-launch`（**20/20 Swift 6 PASS**）；Y700 实机装入 **214 KB `.apkg`** → **9/9** 封面缓存 → 跨息屏 **179.5 s** 安装 **259 MiB** 游戏 → **3.3 s** 冷态 `.7z` 离线运行期归档部署 → **6.0 s** 进 Vulkan 3D **120 Hz / 8.33 ms**，`smoke.sh` **9/9（27 s）**。
- [ ] **下载传输按速自适应提速（高回报跨端小项，2026-12-20 实测收敛）**：`amphora-core::transfer` `TransferSession` 补 ~50 行极简 EWMA 吞吐自适应选源（仅用 `>= 64 KiB` 分片更新实测吞吐，快源自动吃满、慢源降权、`403`/报错冷却跳过），并将 `:plugin-host` `PluginHost.kt` `WASM_INSTALL_WORKERS` 从 `6` 提至 `10–12`（实测 `1.46 MiB/s` 瓶颈系死磕慢节点 + 低并发，明文 HTTP 实测收益小不放开）。
- [ ] **Wasm 生态补齐与来源重映射（待下一主线拍板）**：① `:app`/`:plugin-host` 通用 `PromptAuth`（表单 + 二维码）认证 UI 与正式签名 `itch.apkg`；② `WasmPluginBackend` 补齐非封面图（`icon`/`hero`/`logo`）；③ `:plugin-host` + `:app` 通用来源重映射（`ManagedGameRecord` `rebind` + SHA-1/chunk `verify = true` 刷齐正版 + 清单外额外文件可选清理 + Auto-Cloud/`ISteamRemoteStorage` 存档路径迁移，见 [`17`](17-PLUGIN-ARCHITECTURE.md) §八）；④ 延后的账号态在线流（WebSocket/Timer + 扫码/心跳）、`CLOUD_SYNC` 与完整 `PrepareLaunch`（注册表/临时 `sessionDir`/退出回调，见 [`25`](25-E1-STEAM-EXPERIMENT-CONTRACT.md)）。
- [ ] **S3+ · 注册表、存档、启动意图**：`WineRegistry`、`GameBackup` v2（处理 Android SAF 不可 seek 流、「wineserver 已停」前置凭证）、规范化启动意图（core 只产出跨端共享的 `ResolvedLaunch`）。
- [ ] **macOS 发布前门槛（铺开 SwiftUI 前）**：`AmphoraKit` CLI 跑稳商业游戏后再开工 SwiftUI；对外分发前再开通付费 Apple 账号（$99/年）完成正式 Provisioning Profile（4K 页 + 硬件 TSO）与 Developer ID 签名公证（开发期保持 `amfi-allow` + 正式内层 `.app` 布局）。

---

## 一、深度审计 4 批串行修复队列（代码缺陷）

### Batch 1 · 高危止血包（安全 + 删数据 P0，4 项）
- [x] **B1.1 `amphora-cache` `repository_dispatch` 信任边界加固**：已轻量收口（删私钥前执行外部 `sync-fixes.py`、dispatch 锁定 `amphora-build/amphora` + 固定路径 + `main` 祖先 SHA 校验、`permissions: contents: read`）。
- [x] **B1.2 `amphora-engine` Fork PR 逃逸 Blacksmith 算力封口**：已轻量收口（`build.yml`/`lavapipe.yml` `plan` 顶层加原生 `if:` 拦截 Fork PR、下游强制回落 `ubuntu-24.04`、`macos_runner` 锁 `choice: [xcode-27]`、收紧 4 个 workflow `permissions`）。
- [x] **B1.3 `amphora-steam` 存档恢复崩溃安全闭环**：已完整修透（`GameBackup.beginImport()` 两阶段提交/回滚 + `sweepStaging()` 缺失 `userdata/<id>` 时按数值时间戳自动扶正 `.prev-*` + 启动等待清理完毕 + `PrefixBuilder.importRegistry()` 预校验双 hive + `SettingsRepository.replaceGame()` 优先处理 `wine.steamAppId` 单次原子落盘 + 9 条回归单测）。
- [x] **B1.4 `depotcore` Steam Cloud 路径键归一化**：已完整修透（`SteamCloudPathMapper.normalizeKey()` 规范化 root 别名/展开 `{64BitSteamID}` 与 `{Steam3AccountID}` + `CloudSyncPlanner` 按 `brokerRelPath` 禁止同轮下载后误删且上传复用 Valve 原路径防重复副本 + `SteamCloudSyncManager` 执行期底线守卫 + `SteamCloudStateStore` 按 `steamId64` 归一化 + 跨模块回归单测）。

### Batch 2 · `amphora-engine` 构建底座、R2 缓存与 macOS 底层崩溃
- [x] **B2.1 R2 缓存回收与并发安全**：`ci/nix/prune-r2-cache.py` 校验 `DeleteObjects` `"Errors"`、兄弟 `roots/*.json` 异常即中止（fail-closed）、先列桶再读 root 防并发反转、保护宽限期内 `.narinfo` 引用的旧共享 NAR、宽限期拉至 24h，并补 6 条单测且接入 `lint.yml`。
- [x] **B2.2 Android 构建门禁补齐**：`wrapper` 补 `pkgs.patchelf` + `patchShebangs` + `--page-size 16384`；`runtime.sh` 增最终 ELF 零绝对路径 RPATH 门禁并将 `$STAGE` 全量内容哈希入 `$graphics` 防同名 Release 撞车；`lavapipe.sh` 补 `--page-size 16384` 与双 `.so` 16 KB/`SONAME` 校验；`pcre2` 迁至 `mkAndroidAutotools` 并彻底删除无二号用户的 `mkAndroidCmake`。
- [x] **B2.3 CI Workflow 收口**：`lavapipe.yml` `main` 禁 `cancel-in-progress`；`macos.yml` 补全 6 个缺失 `paths:` 并在 PR 上独立跑 `.#amphora-mac` Rust 单测；`nix/macos/fex.nix` 经 `amphora_ccache_wrap` 真正接通 ccache；`build.yml` 保留直推 `amphora/main` 但去掉 `continue-on-error: true` 吞错并统一命名。
- [ ] **B2.4 / B2.5 macOS 剩余项（已收敛为 2 件小事；旧 `amphora-mac` 已于 `57dd4db` 删除）**：
  - `patches/macos/wine/0007-winemac-dxmt-metal-view-bridge.patch`：DXMT/Mullion 桥接 `get_win_data` 判空；并发懒初始化不得误删胜出的活画面 `old`；持 `win_data_mutex` 切主线程（`OnMainThread`）改为原子计数，消除 ABBA 死锁。
  - `patches/macos/wine/0004-darwin-inproc-sync-fsync-wtab.patch`：超时 `u64 * 100ULL` 乘法溢出 4 行修补。
  - **明确不做**：Darwin 同步层 4096 槽位重构（ABA / `waiters` 下溢 / 超额释放泄漏 / `TerminateThread` 槽泄漏）与 FEX `MadviseHandler` 真清零翻译——实验阶段未撞到、维护债大，待 Proton 12 对齐时再看。
  - **→ 并入 core S1**：`macos/runtime.nix` 去掉 `format`、修计数差 1、统一常规文件统计口径、`runtimeName` 纳入 DXMT/Mullion/DXVK/vkd3d/stage 哈希、确定性 `ustar + xz`。
  - 未重新排期：`relocate-macho.py` 清理 `/private/tmp/` RPATH 并校验 `@rpath` 目标存在（属 engine 打包层，留原计划）。

### Batch 3 · `amphora-steam` Android SDK / App 健壮性
B3.2、B3.3 是留在平台层的真问题，优先；B3.4 保留但优先级较低。
- [x] **B3.1 Runtime OTA 并发与下载校验（2026-12-19 并入 core S1 已闭环）**：迁移至 `amphora-core` `RuntimeStore` + `DownloadTicket` + `lifecycleMutex` + 共享 `sessionGuardLock` + `NonCancellable` 提交/回滚 + `withImmediateCancelHook` 瞬时取消 + 跨重启 OTA `.part` 保留；`Downloader.kt` 强制写入字节上限、校验 HTTP 206 `Content-Range` 与 408/429/5xx 退避重试。
- [ ] **B3.2 前缀恢复与游戏修复链（部分已由 S2 闭环）**：`PrefixBuilder.kt` `recoverStagingFiles()` 防止冲突永久锁死前缀；`syncCloudSavesNow()` / `installRedist()` 持 `reserveSaves()`；`GameFixActions.resolveExeRewrite()` 修复裸文件名目录拼接。（`GameFixSync` 单调 `channelSeq` 防降级已随 core S2 迁移至 `FixesChannelSession` 闭环。）
- [ ] **B3.3 会话生命周期与诊断脱敏**：`SessionController.end()` / `WineProcesses.sweep()` 对 `SIGSTOP` 进程先发 `SIGCONT` 防丢注册表落盘；`SessionHost.begin()` 锁前失败防卡死 `:wine`；`SessionController.kt` `finalize` 幂等防重复落盘；`DiagnosticBundleBuilder` 脱敏 `session.log`/`report.md` 并补全敏感正则。
- [ ] **B3.4 插件宿主安全隔离与 CI 修复**：`CloudSaveFileBroker.kt` 补 `ReentrantReadWriteLock`、`rename()` 符号链接/受保护目录校验、`list()` `NOFOLLOW_LINKS`；`SandboxPath.kt` 改先真实路径解析再防穿越；补全 `PluginHost` 吊销与锁边界；`sync-upstream-fixes.yml:66` 升级 JDK 21。

### Batch 4 · `depotcore` 并发可靠性 + 跨仓 D21 统一
B4.1 留在平台层，优先；B4.2 保留但优先级较低。
- [ ] **B4.1 `depotcore` 下载器防死锁与资源隔离**：`SteamDepotDownloader.kt` 修复跨任务共享 `writeSemaphore`/`verifyExecutor`/`chunkExecutor` 在 `changed.await()` 导致的死锁，封堵终态后 zombie `verifyExecutor` 写盘/回调。
- [ ] **B4.2 `depotcore` 云存档与会话加固**：Steam Cloud 改为流式传输防 OOM 并补 429/5xx 重试；`AmphoraInstallCoordinator.attach()` 去 TOCTOU；`SteamSessionManager` 隔离单调用中断与 `LOGON_STALL_MS`；`JavaSteamDepotSource` 修 429 风暴与 `CancellationException` 误重试；修 delta 更新多 depot 覆盖优先级；`sharedVault()` 改为真单例；`amphora-cache` 补 `Cache-Control: no-cache`、`merge-inbox.py` 禁无私钥静默降级、Worker 校验 `?sha=` 返回 `409`。
- [x] **B4.3 跨仓 D21 统一 `amphora-runtime.json`（2026-12-19 并入 core S1 已闭环）**：三仓同步去掉冗余 `format` 字段 + 必填 `target`（`android-arm64-bionic` / `macos-arm64-darwin`）+ 统一常规文件 `files`/`bytes` 计数（同步修复 `nix/macos/runtime.nix` 计数字段差 1、stage/gfx 哈希与确定性 `ustar + xz`；Android 与 macOS `AmphoraKit` 共用 `amphora-core`）。

---

## 二、8 项历史待定决策（2026-12-17 已全部拍板）

- [x] **D-Pending 1 · 插件仓固定 `debug.keystore` + Release 签名**：**已落地**——为 `depotcore`、`amphora-plugin-itch` 及外部插件仓生成并固定公开密码 `app/debug.keystore`，同步补齐 Release 签名与 `amphora.requireReleaseSigning` 校验。
- [x] **D-Pending 2 · `docs/multiplatform-plan` 分支与 `stash@{0}` 处置**：**已落地**——抽出 SIP/AMFI 4 层矩阵与 macOS 27.2.1 实证落成 `docs/research/22-MACOS-AMFI-SIP-DEV-GUIDE.md`，已删除 `docs/multiplatform-plan`（本地+远端）、`stash@{0}`、旧本地分支与 `amphora-engine-nix` worktree。
- [x] **D-Pending 3 · Wine Gecko (`mshtml`) 策略 + 无运行时 UX**：**已落地**——`EngineEnv.kt` 默认禁用 `mshtml=` 抑制 Wine Gecko 明文 HTTP 弹窗，`GameScreen.kt` 缺运行时时主按钮直接切换为一键「安装运行时」并展示实时进度（`msg_runtime_update_started` 核实此前已修）。
- [x] **D-Pending 4 · Android 下一主线排序**：**已拍板**——审计 Batch 2–4 清完后，以 **10–20 款真实商业游戏压测驱动** 优先（撞到真问题再修）；iDroid 剩余 7 项与底层微调降为按需触发。
- [x] **D-Pending 5 · 不插电默认帧率与 `SEVERE` 温控降帧**：**已拍板**——保持现状（默认跟屏幕高刷、`SEVERE` 仅 HUD 提示不强降），避免替玩家擅自锁帧。
- [x] **D-Pending 6 · macOS 对外口径三项**：**已拍板**——仅支持 macOS 26/27+（正式放弃 macOS 14–15 / MoltenVK）+ D12 写明按平台锁版本待 Valve Proton 12 收敛（已写入 `12-REWRITE-DESIGN.md`）；面对 `amphoraformac.com` 的对外命名待公开发布前再定。
- [x] **D-Pending 7 · `wrapper-bionic` `exp/bcn-etc2`（`4019e2d`）去留**：**已拍板**——彻底封存归档，不再继续微调闭源 Mali 驱动，等上游 PanVK 成熟接管。
- [x] **D-Pending 8 · OCI Always Free（10 TB/月流量）定位**：**已拍板**——暂不折腾，仅作 R2 逼近 10 GB 免费上限时的溢出备选。

---

## 三、已记录的中期技术债与功能 Backlog（按序推进）

### A. 底层与安全补漏（排在 Batch 1–4 之后）
- [ ] **Wine ARM64EC `KiUserExceptionDispatcher` 异常帧偏移错位 `0x1a0` 字节（`aurora-steam-native#25`，双端已源码核实）**：`wine-arm64ec/dlls/ntdll/signal_x86_64.c:86` 的 `EXP+#KiUserExceptionDispatcher` 仍写 `0x30+0x3b0+0x4d0(%rsp)`，而 `signal_arm64ec.c:1445–1448` 已扩至 `0x670`（macOS `wine-12.0-rc2` 同样命中），会破坏 hook 异常分发器的商业游戏保护壳。
- [ ] **Wine `TerminateThread` / `wineserver` 断连杀持锁线程导致退出永久死锁（`aurora-steam-native#30`，双端已源码核实）**：`dlls/ntdll/unix/server.c`（`wine-arm64ec` 行 `242/271/988/1043` 与 macOS `wine-12.0-rc2`）直接 `abort_thread(0)`，若目标线程正持 `fd_cache_mutex` 处于 `NtClose` 不可中断区则永久锁死。
- [ ] `wine-arm64ec/dlls/wineandroid.drv/device.c:1504`：自然退出 `_exit(0)` 导致 `killProcessGroup` 抢杀 `wineserver` 注册表落盘竞态的底座根修。
- [ ] `llvm-mingw 20260721`（LLVM 22.1.8）：核查 ARM64EC 变参 exit-thunk 缺陷（`llvm#208453`）影响面。
- [ ] `wine-arm64ec` 遗留缺陷：`win32u/vulkan.c:4903` 非 `STATUS_NOT_IMPLEMENTED` 失败无限递归爆栈、`WS_EX_LAYERED` 锁竞争（`196c273026`）、清理泄漏至通用层的 Android 假定。
- [ ] **通用架构小债（来源：[`26`](26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md) 红队审校，对 GitHub 直装版亦有益）**：① `PrefixTemplates.kt:54-55` `runtimeStamp()` 从 `wine.inf` `mtime` 改用 `amphora-runtime.json` 版本/哈希；② 评估 `DocumentsProvider` 暴露 `files/games/`（免全盘权限且保 0 双倍拷贝全速 POSIX）；③ 中长期评估清理 `amphora-engine/scripts/runtime.sh` 的 LGPLv3 `gmp`/`nettle`/`gnutls` 与 `.so.8`/`.so.6` 后缀（切换 BoringSSL/OpenSSL）。
- [ ] `depotcore` N3：`auth.bin` 改为 `ParcelFileDescriptor`/`memfd` 零落盘（见 `18-CORE-CODE-AUDIT.md`）。
- [ ] 戴森球计划「继续游戏」`GameMain.End()` `futex` 死锁 A/B（不切虚拟手柄 / 关 `WINEFSYNC`）。

### B. `20-IDROID-COMPARISON-AND-BACKLOG.md` 剩余 7 项（P0 #1–#5 已合入）
- [ ] P0 #6：`tools/device/profile.sh latency` 突破 128 帧 + ABBA 防热降频基准框架。
- [ ] P1 #7：跨进程 ADPF（`:wine` 纳管 `≤32` 个 `game.exe` TID）Y700 ZUI ABBA 实证。
- [ ] P1 #8：D3D12 `signaller_worker` KGSL `WAIT_ANY` 自旋 `simpleperf` 取证与 Mesa `wait_many` 根修。
- [ ] P1 #9：Win11 ARM Oracle 差分测试 + FTL 离线 GPU 夹具 + 向上游提交 `amphora-engine/docs/UPSTREAM.md` 5 个补丁包（优先 `CP_REG_RMW` 与 FEX 死锁）。
- [ ] P1 #10：CI 治理（无诊断包自动挂起、SPDX 许可证分区门禁、自动生成 `THIRD_PARTY_NOTICES`）。
- [ ] P2 #11：USB-C 外接显示器 `Presentation` 原生分辨率输出 + 等距触控板/控制器。
- [ ] P2 #12：`WindowTree.kt` API 31+ `CHANGE_FRAME_RATE_ALWAYS` + `presenter_thread` `nice -8`。
- [ ] 附：FTL PanVK `VK_DRIVER_ID_MESA_PANVK` 断言；Wave 3 PowerVR（Pixel 10/11）DXVK 3.2 纯色屏修复。

### C. macOS CLI 商业游戏达标缺口（进入 SwiftUI 阶段前）
- [ ] 真实重度商业 Steam 游戏（UE5/DX11/DX12）与 32 位离线启动加载器在 `MAP_JIT`/FEX 下端到端验证。
- [ ] 图形与着色器缓存：`keyedmutex64`（KosmicKrisp `VK_KHR_external_memory_fd`）、Mullion D3D11 Tessellation `exit=5`、动态 `LoadLibrary("d3d12.dll")` 路由、是否跟进 `vkd3d-proton + KosmicKrisp`、~50% VRAM 上限、云端 Fossilize `.foz` 跨进程 Metal Pipeline Archive 命中，以及补齐 **DXMT / Mullion 的 Metal `MTLBinaryArchive` / PSO 缓存**（Fossilize 仅覆盖 KosmicKrisp）。
- [ ] FEX ARM64EC 后半程优化（参考 Aurora 实测）：高频纯叶子直调 + 硬件 RAS 平衡（`fex#85/#91/#97`）、Apple Silicon 128 B 缓存行对齐消除锁争用与非可执行内存绕锁（`#96/#111`）、L3 NoFP 快路径（`#99`）、CodeBuffer 满后换代停顿修复（`#110`，646 ms → 8 ms）、`SuspendAllThreads` 退出死锁（`#90`）、保住 Unity/.NET 硬件 TSO（`#82`）、L1 统计去 `steady_clock`（`#35`），以及 `FEX_DISKCACHE` 容量淘汰、`MAP_JIT`/SMC race/64 KB segmented commit。
- [ ] Wine 12 macOS 热路径与外设：先在 `xnu_probe.c` 实测 `cntvct_el0` 再评估用户态 QPC、`__wine_syscall_dispatcher` 懒保存 FP/NEON、seqlock 缓存 `RtlLookupFunctionEntry`/`NtQueryVirtualMemory`、`0004-darwin-inproc-sync` 128 B 槽位对齐防伪共享；`winebus.sys` 手柄震动、`winecoreaudio` 蓝牙保护、VideoToolbox 过场硬解验证。（**注**：`winemac.drv` 经 `crossover-sources-26.3.0` 源码 diff 已确认非阻塞项——基线 `wine-12.0-rc2` 的底层窗口/`cocoa_gcmouse`/IME 反而更新一代，仅按需挑“权限弹窗退出独占全屏”与个别焦点小修。）
- [ ] 跨平台前置：`fixes/` 分平台过滤（`target/os/arch/driver`）、着色器池容量扩容、`GameLibrary` 4 层 ID。（`amphora-cache` 分 `target` 签名通道 → 并入 core S1；绑定选型 → core S0 已定 UniFFI+JNA。）

### C2. 平台层架构 backlog（未排期）
- [ ] 会话主干重构：`SessionHost` 每局独立实例 + 单一状态机 + bound Service `linkToDeath` 监听 `:wine` 进程（Opus 冷评审建议）。

### D. Android 体验与兼容长尾（按真实游戏需求触发）
- [ ] 触屏 KBM 浮层二期（自定义单键 / `1–6` 编队条、`toggleSwitch` 锁定键、无操作自动淡出）。
- [ ] 10–20 款商业游戏 Y700 + 主流旗舰批测扩充 `fixes/` 与 `.foz`；`.foz` `steamAppId` 兜底；Mod 代理 DLL 自动 `n,b`；`Ludusavi`/`AreWeAntiCheatYet`/`UMU-Database`；10-bit HDR；补跑 Mali FP16 真 `dxc` SM 6.2、`wineaaudio` `SIGSTOP/SIGCONT`、Steam Cloud `siblings` 真账号测试。

---

## 四、明确延后 / 暂不做（现阶段不投入）

- **Google Play 上架**：当前保持直接分发与 runtime 独立 OTA 自由；已完成 Carbon 红队审校的 `play` flavor 蓝图与 15% 纯赞助方案归档在 [`26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md`](26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md)，未来需要入口时再启动。
- **Linux 桌面产品与独立 Linux 宿主库**：暂不做（复杂度与市场暂不划算；`core/` 纯 Rust 单测仍跑 Linux CI）。
- **macOS 原生 SwiftUI App 与付费 Apple 账号正式签名公证**：等 `AmphoraKit` CLI 跑稳商业游戏后再起 SwiftUI；已确认满血 4K 页 + 硬件 TSO 公开发布需 $99/年付费账号正式 Provisioning Profile（`com.apple.developer.cross-architecture-support` 后台自助勾选），对外发布前再开通（开发期沿用 `amfi-allow` + 正式内层 `.app` 布局）。
- **宿主侧 TLS `ClientHello` Socket 分片 / macOS loopback 代理**：先不提前堆复杂网络绕过；下载提速优先靠 `TransferSession` EWMA + 10–12 并发，未来若做纯国内无代理优化先拿无代理手机流量真机实测真实卡点再对症补。
- **Android 编译器级完整 Vulkan-on-Vulkan 翻译器**：`wrapper-bionic` 仅守甜点区兼容，不硬冲 MoltenVK/KosmicKrisp 式完整编译器翻译器（单人维护半个闭源驱动的 ROI 陷阱）；闭源 Mali 驱动微调与 PanVK Tier 2 放开继续按上游修复触发。
- **`Zagrios/Obelisk`（GPL-3.0，XNU 上 Linux syscall 翻译跑 ARM64 Proton）**：因协议限制暂未拆解源码，仅留作 Darwin Wine 路线遇到不可逾越天花板时的第三备选参照。
- Android + macOS Wine 统一收敛到 Valve Proton 12（待 ~2027-04 上游发布）。
- 实体 Mac mini 自托管 GPU 冒烟机（暂由 M4 Pro 手测 + `xcode-27` CI 承担）。
- 跨进程 `MediaCodec` 硬解桥接（按真实瓶颈触发）。
