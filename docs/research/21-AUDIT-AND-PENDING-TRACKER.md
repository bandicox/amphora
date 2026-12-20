# 21 · 待办池（唯一可执行队列）

日期：2026-12-17（最后更新：2026-12-20）  
范围：`amphora`（`amphora-steam`）、`amphora-engine`、`amphora-cache`、`depotcore`、`wine-arm64ec`、`wrapper-bionic`、`amphora-plugin-itch`（及独立外部插件）。  
推进纪律：**一次只推进 1 个主题，先充分调研与对齐再改动，不跨仓并发铺摊子。** 本文只放没做完的事：完成项压成一行（或删去），实测证据写进 [`TRACKING.md`](../TRACKING.md)，拍板的决策写进 [`12`](12-REWRITE-DESIGN.md)。已完成项的完整交付清单见 git 历史（整理前版本 `2550dc8`）。  
2026-12-17 转向：D20 `amphora-core` 立即启动（[`12`](12-REWRITE-DESIGN.md) D19–D21 与 §3.8）。被 core 取代的 Kotlin / 旧原型修补项标「→ 并入 core」，不再在旧实现里修；留在平台层的真问题照常推进。

---

## 〇、下一主线（待用户拍板，三选一）

1. **Wasm 认证 UI + `itch.apkg`**：在 `:app` / `:plugin-host` 补齐通用 `PromptAuth`（表单 + 二维码）宿主 UI，把 `core/plugins/itch` 打包为正式 Ed25519 签名 `itch.apkg`，跑通双端应用内认证与安装闭环（同时为账号态 Wasm 插件铺路）。
2. **极简 macOS 原生 SwiftUI App**：基于已双端验收的 `amphora-core` + `AmphoraKit`，先起最小可用桌面界面（游戏库、运行时/设置管理、`.apkg` 插件与游戏启动）。前提见下方「macOS 发布前门槛」。
3. **Android 底层运行时性能与稳定性**：按 [`23`](23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md) §五 推进，每项先立基线与推翻条件再做 ABBA：快赢（`FossilizeReplayer` 精准失效、`FexCacheManager` 去全树扫描、`win32u/vulkan.c` 递归隐患）+ `fsync_wtab` 热路径剖析（合并戴森球死锁）→ 重型 3A 内存归因与 WSI 队列延迟 + 10–20 款商业游戏压测 + 真 16 KB host page 内核实测 → 三个限时实验 → 清完 `B3.2` / `B3.3` / `B4.1` / `B2.4–B2.5`。

可随任一主线顺手闭环的高回报小项：§一「下载传输按速自适应提速」与 §三 A 的两个双端 Wine ARM64EC 正确性缺陷（`#25` / `#30`）。

---

## 一、`amphora-core` 切片（D20）

**已完成**（证据见 [`TRACKING.md`](../TRACKING.md)）：S0 go/no-go（`7434b3d`）→ S1 运行时通道与安装（`f3305b2`，闭环 `B3.1` / `B4.3`）→ S2 设置与 Fixes（`6a58e6e`）→ Stage T 传输调度与解码（`58899d9`）→ Stage P `wasmi` 沙箱插件运行时（`1732390`）→ E1 无账号 Wasm 商店实验与 `.apkg` / `PrepareLaunch` / `:plugin-host` 生产化（`714d3be` / `a5a12ee` / `bdb3203`）。旧外部 `amphora-plugin-itch` / `depotcore` APK 仍保持未动。

- [ ] **下载传输按速自适应提速（高回报跨端小项，2026-12-20 实测收敛）**：`amphora-core::transfer` `TransferSession` 补 ~50 行极简 EWMA 吞吐自适应选源（仅用 `>= 64 KiB` 分片更新实测吞吐，快源自动吃满、慢源降权、`403`/报错冷却跳过），并将 `:plugin-host` `PluginHost.kt` `WASM_INSTALL_WORKERS` 从 `6` 提至 `10–12`（实测 `1.46 MiB/s` 瓶颈是死磕慢节点 + 低并发；明文 HTTP 实测收益小，不放开）。这也是 E1 判据 #1 吞吐 A/B 的前置项。
- [ ] **Wasm 生态补齐与来源重映射（待下一主线拍板）**：① `:app`/`:plugin-host` 通用 `PromptAuth`（表单 + 二维码）认证 UI 与正式签名 `itch.apkg`；② `WasmPluginBackend` 补齐非封面图（`icon`/`hero`/`logo`）；③ `:plugin-host` + `:app` 通用来源重映射（`ManagedGameRecord` `rebind` + SHA-1/chunk `verify = true` 刷齐正版 + 清单外额外文件可选清理 + Auto-Cloud/`ISteamRemoteStorage` 存档路径迁移，见 [`17`](17-PLUGIN-ARCHITECTURE.md) §八）；④ 延后的账号态在线流（WebSocket/Timer + 扫码/心跳）、`CLOUD_SYNC` 与完整 `PrepareLaunch`（注册表/临时 `sessionDir`/退出回调，见 [`25`](25-E1-STEAM-EXPERIMENT-CONTRACT.md)）。
- [ ] **macOS 通道接入（S1 遗留）**：macOS 入库 `recipe.json` 与自动通道发布 workflow，等首个 macOS recipe 钉版后接入（S1 已交付消费端与 `amphora-engine` macOS Release 发布）。
- [ ] **S3+ · 注册表、存档、启动意图**：`WineRegistry`、`GameBackup` v2（处理 Android SAF 不可 seek 流、「wineserver 已停」前置凭证）、规范化启动意图（core 只产出跨端共享的 `ResolvedLaunch`）。
- [ ] **macOS 发布前门槛（铺开 SwiftUI 前）**：`AmphoraKit` CLI 跑稳商业游戏后再开工 SwiftUI；对外分发前再开通付费 Apple 账号（$99/年）完成正式 Provisioning Profile（4K 页 + 硬件 TSO）与 Developer ID 签名公证（开发期保持 `amfi-allow` + 正式内层 `.app` 布局）。
- 按需再调：运行时包多线程 `xz` 解压（包内已按 24 MiB 独立块压缩，单线程 Rust 已比 Kotlin 快 ~2.5×）与 `opt-level`。

---

## 二、代码缺陷队列（2026-12-17 深度审计，4 批串行）

**已闭环**：Batch 1 全部 4 项（B1.1 `amphora-cache` `repository_dispatch` 信任边界、B1.2 `amphora-engine` Fork PR 逃逸 Blacksmith、B1.3 存档恢复崩溃安全、B1.4 `depotcore` Steam Cloud 路径键归一化）；B2.1–B2.3（R2 缓存回收并发安全、Android 构建门禁、CI workflow 收口）；B3.1 与 B4.3（并入 core S1）。

### Batch 2 · `amphora-engine` macOS 剩余项
- [ ] **B2.4 / B2.5（已收敛为 2 件小事；旧 `amphora-mac` 已于 `57dd4db` 删除）**：
  - `patches/macos/wine/0007-winemac-dxmt-metal-view-bridge.patch`：DXMT/Mullion 桥接 `get_win_data` 判空；并发懒初始化不得误删胜出的活画面 `old`；持 `win_data_mutex` 切主线程（`OnMainThread`）改为原子计数，消除 ABBA 死锁。
  - `patches/macos/wine/0004-darwin-inproc-sync-fsync-wtab.patch`：超时 `u64 * 100ULL` 乘法溢出 4 行修补。
  - **明确不做**：Darwin 同步层 4096 槽位重构（ABA / `waiters` 下溢 / 超额释放泄漏 / `TerminateThread` 槽泄漏）与 FEX `MadviseHandler` 真清零翻译——实验阶段未撞到、维护债大，待 Proton 12 对齐时再看。
  - 未重新排期：`relocate-macho.py` 清理 `/private/tmp/` RPATH 并校验 `@rpath` 目标存在（engine 打包层）。

### Batch 3 · `amphora-steam` Android SDK / App 健壮性
B3.2、B3.3 是留在平台层的真问题，优先；B3.4 优先级较低。
- [ ] **B3.2 前缀恢复与游戏修复链**：`PrefixBuilder.kt` `recoverStagingFiles()` 防止冲突永久锁死前缀；`syncCloudSavesNow()` / `installRedist()` 持 `reserveSaves()`；`GameFixActions.resolveExeRewrite()` 修复裸文件名目录拼接。（`GameFixSync` 单调 `channelSeq` 防降级已随 core S2 闭环。）
- [ ] **B3.3 会话生命周期与诊断脱敏**：`SessionController.end()` / `WineProcesses.sweep()` 对 `SIGSTOP` 进程先发 `SIGCONT` 防丢注册表落盘；`SessionHost.begin()` 锁前失败防卡死 `:wine`；`SessionController.kt` `finalize` 幂等防重复落盘；`DiagnosticBundleBuilder` 脱敏 `session.log`/`report.md` 并补全敏感正则。
- [ ] **B3.4 插件宿主安全隔离与 CI 修复**：`CloudSaveFileBroker.kt` 补 `ReentrantReadWriteLock`、`rename()` 符号链接/受保护目录校验、`list()` `NOFOLLOW_LINKS`；`SandboxPath.kt` 改先真实路径解析再防穿越；补全 `PluginHost` 吊销与锁边界；`sync-upstream-fixes.yml:66` 升级 JDK 21。

### Batch 4 · `depotcore` 并发可靠性
B4.1 优先；B4.2 优先级较低。
- [ ] **B4.1 下载器防死锁与资源隔离**：`SteamDepotDownloader.kt` 修复跨任务共享 `writeSemaphore`/`verifyExecutor`/`chunkExecutor` 在 `changed.await()` 导致的死锁，封堵终态后 zombie `verifyExecutor` 写盘/回调。
- [ ] **B4.2 云存档与会话加固**：Steam Cloud 改为流式传输防 OOM 并补 429/5xx 重试；`AmphoraInstallCoordinator.attach()` 去 TOCTOU；`SteamSessionManager` 隔离单调用中断与 `LOGON_STALL_MS`；`JavaSteamDepotSource` 修 429 风暴与 `CancellationException` 误重试；修 delta 更新多 depot 覆盖优先级；`sharedVault()` 改为真单例；`amphora-cache` 补 `Cache-Control: no-cache`、`merge-inbox.py` 禁无私钥静默降级、Worker 校验 `?sha=` 返回 `409`。

---

## 三、中期技术债与功能 Backlog（按序推进）

### A. 底层与安全补漏
- [ ] **Wine ARM64EC `KiUserExceptionDispatcher` 异常帧偏移错位 `0x1a0` 字节（`aurora-steam-native#25`，双端已源码核实）**：`wine-arm64ec/dlls/ntdll/signal_x86_64.c:86` 的 `EXP+#KiUserExceptionDispatcher` 仍写 `0x30+0x3b0+0x4d0(%rsp)`，而 `signal_arm64ec.c:1445–1448` 已扩至 `0x670`（macOS `wine-12.0-rc2` 同样命中），会破坏 hook 异常分发器的商业游戏保护壳。
- [ ] **Wine `TerminateThread` / `wineserver` 断连杀持锁线程导致退出永久死锁（`aurora-steam-native#30`，双端已源码核实）**：`dlls/ntdll/unix/server.c`（`wine-arm64ec` 行 `242/271/988/1043` 与 macOS `wine-12.0-rc2`）直接 `abort_thread(0)`，若目标线程正持 `fd_cache_mutex` 处于 `NtClose` 不可中断区则永久锁死。
- [ ] `wine-arm64ec/dlls/wineandroid.drv/device.c:1504`：自然退出 `_exit(0)` 导致 `killProcessGroup` 抢杀 `wineserver` 注册表落盘竞态的底座根修。
- [ ] `llvm-mingw 20260721`（LLVM 22.1.8）：核查 ARM64EC 变参 exit-thunk 缺陷（`llvm#208453`）影响面。
- [ ] `wine-arm64ec` 遗留缺陷：`win32u/vulkan.c:4903` 非 `STATUS_NOT_IMPLEMENTED` 失败无限递归爆栈、`WS_EX_LAYERED` 锁竞争（`196c273026`）、清理泄漏至通用层的 Android 假定。
- [ ] **通用架构小债（来源：[`26`](26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md) 红队审校，对 GitHub 直装版亦有益）**：① `PrefixTemplates.kt:54-55` `runtimeStamp()` 从 `wine.inf` `mtime` 改用 `amphora-runtime.json` 版本/哈希；② 评估 `DocumentsProvider` 暴露 `files/games/`（免全盘权限且保 0 双倍拷贝全速 POSIX）；③ 中长期评估清理 `amphora-engine/scripts/runtime.sh` 的 LGPLv3 `gmp`/`nettle`/`gnutls` 与 `.so.8`/`.so.6` 后缀（切换 BoringSSL/OpenSSL）。
- [ ] `depotcore` N3：`auth.bin` 改为 `ParcelFileDescriptor`/`memfd` 零落盘（见 [`archive/18`](../archive/18-CORE-CODE-AUDIT.md)）。
- [ ] 戴森球计划「继续游戏」`GameMain.End()` `futex` 死锁 A/B（不切虚拟手柄 / 关 `WINEFSYNC`）。
- [ ] 插件协议变动时的跨仓消费者构建校验：`amphora-plugin-itch` / `depotcore` 覆盖 `amphora.pluginApiVersion` 编译验证（原 24 阶段 1.3 遗留）。

### B. [`20`](20-IDROID-COMPARISON-AND-BACKLOG.md) 剩余 7 项（P0 #1–#5 已合入）
- [ ] P0 #6：ABBA 防热降频基准框架（`profile.sh latency` 的 128 帧窗口与长帧丢弃已于 2026-12-19 改走共享 `tools/device/frame_pacing.py` 修复）。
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
- [ ] Wine 12 macOS 热路径与外设：先在 `xnu_probe.c` 实测 `cntvct_el0` 再评估用户态 QPC、`__wine_syscall_dispatcher` 懒保存 FP/NEON、seqlock 缓存 `RtlLookupFunctionEntry`/`NtQueryVirtualMemory`、`0004-darwin-inproc-sync` 128 B 槽位对齐防伪共享；`winebus.sys` 手柄震动、`winecoreaudio` 蓝牙保护、VideoToolbox 过场硬解验证。（`winemac.drv` 经 `crossover-sources-26.3.0` 源码 diff 已确认非阻塞：基线 `wine-12.0-rc2` 的窗口/`cocoa_gcmouse`/IME 反而更新一代，仅按需挑“权限弹窗退出独占全屏”与个别焦点小修。）
- [ ] 跨平台前置：`fixes/` 分平台过滤（`target/os/arch/driver`）、着色器池容量扩容、`GameLibrary` 4 层 ID。

### C2. 平台层架构 backlog（未排期）
- [ ] 会话主干重构：`SessionHost` 每局独立实例 + 单一状态机 + bound Service `linkToDeath` 监听 `:wine` 进程（Opus 冷评审建议）。

### D. Android 体验与兼容长尾（按真实游戏需求触发）
- [ ] 触屏 KBM 浮层二期（自定义单键 / `1–6` 编队条、`toggleSwitch` 锁定键、无操作自动淡出）。
- [ ] 10–20 款商业游戏 Y700 + 主流旗舰批测扩充 `fixes/` 与 `.foz`；`.foz` `steamAppId` 兜底；Mod 代理 DLL 自动 `n,b`；`Ludusavi`/`AreWeAntiCheatYet`/`UMU-Database`；10-bit HDR；补跑 Mali FP16 真 `dxc` SM 6.2、`wineaaudio` `SIGSTOP/SIGCONT`、Steam Cloud `siblings` 真账号测试。
- [ ] 本地外设补测：实体蓝牙/USB 手柄与真实触摸软键盘拼音输入。

---

## 四、明确延后 / 暂不做（现阶段不投入）

- **Google Play 上架**：保持直接分发与 runtime 独立 OTA；`play` flavor 蓝图与 15% 纯赞助方案归档在 [`26`](26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md)，需要入口时再启动。
- **Linux 桌面产品与独立 Linux 宿主库**：暂不做（`core/` 纯 Rust 单测仍跑 Linux CI）。
- **macOS 原生 SwiftUI App 与付费 Apple 账号正式签名公证**：见 §一「macOS 发布前门槛」（`com.apple.developer.cross-architecture-support` 为付费账号后台自助勾选）。
- **宿主侧 TLS `ClientHello` Socket 分片 / macOS loopback 代理**：下载提速先靠 `TransferSession` EWMA + 10–12 并发；以后若做纯国内无代理优化，先拿无代理手机流量真机实测真实卡点再对症补。
- **Android 编译器级完整 Vulkan-on-Vulkan 翻译器**：`wrapper-bionic` 只守甜点区兼容，不硬冲 MoltenVK/KosmicKrisp 式完整翻译器（单人维护半个闭源驱动的 ROI 陷阱）；闭源 Mali 驱动微调与 PanVK Tier 2 放开按上游修复触发。
- **`Zagrios/Obelisk`（GPL-3.0，XNU 上 Linux syscall 翻译跑 ARM64 Proton）**：因协议限制不拆解源码，只作 Darwin Wine 路线撞到天花板时的第三备选参照。
- Android + macOS Wine 统一收敛到 Valve Proton 12（待 ~2027-04 上游发布）。
- 实体 Mac mini 自托管 GPU 冒烟机（暂由 M4 Pro 手测 + `xcode-27` CI 承担）。
- 跨进程 `MediaCodec` 硬解桥接（按真实瓶颈触发）。
- 性能 Run Record JSON 落盘（原 24 阶段 1 遗留，按需再做）。
