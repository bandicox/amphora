# 23 · Android 运行时瓶颈重审、Target 边界与非 root 完全体路线

日期：2026-12-18  
评审来源：本轮跨仓源码盘点 + Codex（`gpt-6.3-astra`, `high`）只读源码交叉评审 + 主仓二次源码复核。  
核查基线：`amphora` `main`（`b4d76c2`）/ `origin/core-s0`（`c6a28d3`）、`amphora-engine`（`50b6f5d`）、`proton-wine` `origin/amphora/exp-11.0-20261123b`（`dce50f8c3ee`）、`wrapper-bionic`（`b83b056`，runtime pin `df05ac7`）。  
关联文档：[`12-REWRITE-DESIGN.md`](12-REWRITE-DESIGN.md)（D4/D5/D16/D19–D21）、[`14-MALI-GPU-EVALUATION.md`](14-MALI-GPU-EVALUATION.md)、[`20-IDROID-COMPARISON-AND-BACKLOG.md`](20-IDROID-COMPARISON-AND-BACKLOG.md)、[`21-AUDIT-AND-PENDING-TRACKER.md`](21-AUDIT-AND-PENDING-TRACKER.md)。

---

## 一、核心总评与优先级重排

Amphora 在非 root Android 上已具备第一梯队技术底座（纯 Bionic + 零 `libandroid.so`、ARM64EC Proton/FEX、无锁用户态 Android `fsync`、无 Loader 直连 Turnip + 全速 UBWC、Ed25519 签名云端 Fossilize `.foz` 池、纯 Nix 确定性构建、过 S0 门禁的 Rust `amphora-core`）。

经本轮源码核验与 Codex 交叉挑刺，对原有优化方向做 **「两刀升 P0、三刀降级」** 重排：

| 方向 | 评级 | 核心判断 |
|---|---|---|
| 连续帧时间取证（修 `profile.sh`）、WSI 队列延迟 | **P0** | 现有基准既受限于 128 帧窗口，还静默丢弃 `≥500 ms` 长帧，必须先立准尺子 |
| Turnip / DXVK / vkd3d / FEX 统一内存治理 | **P0** | 决定重型 3A 能否持续不 OOM，不能继续靠无效的 `d3d.vram` |
| Android `fsync_wtab` 热路径剖析与优化 | **P0** | 源码实锤每次 `fsync_wake()` 无条件 `SEQ_CST` + 全桶扫 256 B；与戴森球 futex 死锁合并闭环 |
| Fossilize 精准失效与分阶段预热 | **P0** | `stampKey` 绑死完整 runtime 名，改字体或无关模块会触发整池重放 |
| FEX TSO（`EVMD`）、SMC / `remap_anon_exec`、JIT 失效 | **P1** | 特定高 tick 模拟与 32 位高 draw-call 游戏仍可能受限于 CPU/TSO，不能凭戴森球加载一概排除 |
| 跨进程 ADPF + `presenter_thread` 优先级 | **P1（限时实验）** | 同 UID 跨进程可行，但须重写耗时上报口径，且对撬开 OEM 硬限频降低预期（3–5 天定生死） |
| Turnip `-march=armv8.2-a` / ThinLTO 编译矩阵 | **P1（限时实验）** | NDK r29 默认已开 `+outline-atomics`，收益仅为内联 LSE helper（2–3 天定生死） |
| KGSL `wait_many` & `OPAQUE_FD` timeline | **P2（先验可达性）** | `win32u/vulkan.c` 实锤需先导出 `OPAQUE_FD` 才启 `signaller_worker`，Turnip KGSL 返回 0，目标线程可能未启动 |
| `userfaultfd` + `PAGEMAP_SCAN` / `MediaCodec` / `AAudio EXCLUSIVE` | **P2（条件触发）** | `virtual.c` 存在静默漏报脏页风险且不能加速 FEX SMC；媒体/独占音频待真游戏瓶颈触发 |
| ARM64X D3D / ARM64EC PE LTO | **P3** | LLD COFF 易破坏 `ExtraRFETable`，常规 x64 游戏收益极小 |

---

## 二、四个关键架构判断与已澄清结论

### 1. TSO 不是当前全局最大卡点，但不能凭戴森球加载直接证伪
- **全局定位**：相对 Apple Silicon 硬件 TSO，软件 TSO 是 Android 最显眼的理论短板；但放到 Amphora 真实游戏体验里，**非高通 GPU 驱动、OEM 低温锁频（ZUI `TGAME` 锁大核 45%–52%）、内存/OOM 与冷启动编译** 往往更先撞墙。
- **两处需要纠正的简化认知**：
  1. `amphora-engine/scripts/runtime.sh:99–109` 里的 `HalfBarrierTSOEnabled=1` 在 FEX 中主要控制**未对齐访存触发异常后的指令回补策略**，不等于常规标量访存只剩一半屏障；`MemcpySetTSOEnabled=0` 也主要覆盖 `REP MOVS/STOS`。
  2. **32 位游戏的 DXVK / vkd3d-proton 是 `i386` PE（`d3d.sh:7–10`），全程经 FEX 翻译**，只有 64 位才是 ARM64EC 原生。戴森球 A/B（`61.57 s` vs `61.42 s`）仅证明了热缓存加载阶段不卡 TSO，不能直接外推到 **Factorio 后期存档、戴森球大型工厂稳态 UPS、RimWorld、32 位高频 draw-call DX9/Source 游戏、以及 Unity Mono 动态生成代码**。
- **行动策略**：不维护激进弱内存模型 fork，也不盲按 Steam `tso_enable="0"` 关 TSO；下一步将 **FEX `EVMD`（ExtendedVolatileMetadata，按二进制哈希/模块/代码区间精细控制 TSO）** 与非对齐原子 fault/split-lock 统计纳入 P1 专项。

### 2. Target 边界：保留 32 位，收紧非高通闭源承诺，补齐 16 KB 内核页真测
- **32 位（i386 / WoW64）必须保留并作为正式回归目标**：Turnip 26.3.1 原生支持 `VK_EXT_map_memory_placed` + `VK_KHR_map_memory2`（`memoryMapPlaced` + `memoryUnmapReserve`），且 Steam 大量经典游戏、启动器与安装器强依赖 32 位。但要清醒认识到 32 位仍有低地址碎片化、i386 图形 DLL 翻译与 ABI 持续维护成本，回归队列应固定覆盖 32 位安装器、32→64 启动器、32 位 DX9 高频提交、32 位 DX11 大纹理与 32 位 crash/unwind。
- **非高通闭源 GPU 坚决收紧投入**：此前 `EXT_map_memory_placed` 模拟与对齐怪癖（如 Xclipse 64 KB padding、旧 Mali r38/r53 问题）消耗了大量精力。严格守住 D4 分层承诺：
  - **Tier 1 主力**：Adreno 8xx / 7xx + Turnip（一等公民，性能与重型游戏主战场）；
  - **兜底兼容**：Mali / Immortalis 维持现有 `wrapper-bionic` 已验证基线（`exp/bcn-etc2` 继续封存）；Xclipse / PowerVR 保证可启动、可诊断、失败可解释，不再为闭源怪癖持续堆 hack；
  - **PanVK 定位**：仅作实验 Addon，过既有门禁再升级（且 PanVK 只覆盖 Arm Mali，不代表 Xclipse/PowerVR 路线）。
- **Android API 底线与 16 KB 内核页**：ELF 维持 API 30、SDK 维持 API 31、性能验收聚焦 API 34–37。**比抬高 API 底线更重要的是补齐真正 16 KB host page 内核上的实测**——不仅验证 APK/ELF 偏移对齐，更要覆盖 Wine 4 KB guest 页权限（`virtual.c:502,1269`）、PE 重定位、JIT、SMC、WoW64 与 WriteWatch。
- **三端节奏**：坚持 D19/D20（Linux 继续冻结 UI，Android 与 macOS 共享 `amphora-core` S1 控制面，平台执行热路径留在原生层，避免跨端重构吞掉 Android 底层性能预算）。

### 3. 明确不采用的外部路径（避免日后重复讨论）
- **不提取微软 Prism（`xtajit64.dll`）**：强耦合真 Windows `ntdll` / `ntoskrnl` 未文档化内部契约（`TEB`/`PEB` 偏移、异常分发、SMC 页通知与内核硬件 TSO），脱离真 Windows 内核优势大减、遇 Android 沙箱 bug 无法修复，且存在闭源专有分发法律红线。正确用法是在 Apple Silicon Mac 上用原生 **Win11 ARM（ARM64EC + Prism）作差分测试标准答案（Oracle）** 对拍 Wine/FEX 语义。
- **不用 Box86 / Box64（含 `wowbox64.dll`）**：
  1. Box86 是 32 位 ARM（AArch32）程序，骁龙 8 Elite / 8 Gen 3 / Pixel 9+ 等纯 64 位旗舰机硬件已删 AArch32，根本无法运行；
  2. Amphora 的整个 Wine Unix 侧（`ntdll.so`/`win32u.so`/`wineandroid.so`）与 Turnip 驱动本就是 100% 原生 ARM64 Bionic，32 位游戏经 WoW64 Vulkan thunk 已原生直连 Turnip，比旧式 Box64 包裹 x86 Wine 更彻底；
  3. 替换 `libwow64fex.dll` 为 `wowbox64.dll` 并不会让 32 位 DXVK 变原生 ARM64，只会平白引入双翻译器、双缓存与额外兼容风险（符合 D5）。
- **不做 32 位 CHPE**：微软从未向第三方公开 32 位 CHPE 编译器与完整规范；在 AArch64 上模拟 ILP32 指针、x86 结构体对齐、5 种调用约定与 x87/SEH 工程量极大，而重度游戏早已 64 位化（吃 ARM64EC 红利），连 Valve ARM64 Proton 也采用与我们一致的 32 位 `i386` DXVK + `libwow64fex.dll`。

### 4. 非 root Android 的 4 道物理天花板（与 Win11 ARM / Apple Silicon 对比）
1. **硬件 TSO（`PR_SET_MEM_MODEL`）与非对齐原子**：非 root 消费机内核未暴露，只能靠 FEX `LRCPC` 软模拟 + 静态消除 / `EVMD`。
2. **内核 `ntsync` / `futex_waitv`**：`futex_waitv` 在 Android `untrusted_app` seccomp 下直接 `SIGSYS`，无 `/dev/ntsync`；我们的无锁用户态 `fsync_wtab` 已接近非 root 理论上限，重点转向消除其热路径冗余开销。
3. **16 KB 内核页 vs Windows 4 KB 两阶段 `VirtualAlloc`**：Linux 无 `MEM_RESERVE`/`MEM_COMMIT` 原语，用户态模拟与子页保护转换成本固有存在。
4. **内核级反作弊与 6–10 W 持续散热 / `lmkd` 强杀**：非 root 无法加载内核反作弊驱动，物理功耗与内存红线只能靠压低无效开销来推迟撞墙。

---

## 三、本轮新挖出的 4 个源码级 P0 突破口

### P0-1 · 立即修复测量标尺：`tools/device/profile.sh`
- **源码问题**（`tools/device/profile.sh:262–295`）：
  1. 清缓冲 → `sleep N` → 单次读取 `dumpsys SurfaceFlinger --latency`，受限于 128 帧环形缓冲（120 Hz 下仅剩末尾 ~1.07 s）；
  2. **第 281 行 `deltas = [d for d in deltas if 0.5 < d < 500.0]` 直接静默过滤了所有 `≥500 ms` 的大卡顿**（shader 编译、GC、锁冻结全从指标里消失）；
  3. 未拆出 `ready → shown` 合成排队耗时，且固定 `>25 ms` jank 阈值无法横向比较 30/60/90/120 FPS。
- **修复目标**：周期性重叠采样拼接突破 128 帧（支持 10–15 分钟连续采集）；保留并单列 `>50 / >100 / >500 ms` 长帧及时间戳（切后台/暂停单标）；统一输出 TTFF、P50/P95/P99/P99.9、实际显示 vs 应用提交 FPS、CPU 频率/热状态与 RSS/PSS/VMA/KGSL 峰值；所有底层优化强制走多轮 **ABBA**（median + fastest 双门槛，冷热缓存分测）。

### P0-2 · Android `fsync_wtab` 热路径剖析与优化（合并戴森球死锁）
- **源码实锤**（`proton-wine` `dlls/ntdll/unix/fsync.c:339–345` + `include/wine/fsync_wtab.h:28–76`）：
  - 每次 `fsync_wake()`（包括高频纯单对象唤醒）都无条件调用 `fsync_wt_wake_bucket(wtab, shm_idx)`；
  - 每次进入都会执行一次 `__atomic_thread_fence(__ATOMIC_SEQ_CST)` 并**扫描该桶全部 32 个 `uint64_t`（256 字节 / 4 条缓存行）**，哪怕桶内有 0 个多对象等待者；另 `fsync.c:217` fallback 存在 1 ms 等待。
- **推进方案**：
  - 统计各桶空扫描占比、单/多对象等待比例、无效 wake syscall 与 fallback 命中；
  - 在**严守 Dekker 内存序保证（绝不盲删 `SEQ_CST` fence）**前提下，评估分层非空摘要位图减少空桶缓存行扫描，并检查 slot 分布与缓存行竞争；
  - 与 `21-AUDIT-AND-PENDING-TRACKER.md` 挂起的**戴森球 `GameMain.End()` futex 死锁**合并排查闭环。

### P0-3 · `FossilizeReplayer` 失效粒度收紧与分阶段预热
- **源码实锤**（`sdk/src/main/kotlin/build/amphora/sdk/internal/session/FossilizeReplayer.kt:126–129`）：
  - `stampKey = if (isWrapper) "${runtime.manifest.name}:wrapper" else runtime.manifest.name`，而 `runtime.sh:398–406` 的 `manifest.name` 含全量 stage hash——**改字体、改无关 Wine/FEX 模块都会触发整个着色器池全量重放**（FFXV 一次预热 6.5 s）。
- **推进方案**：
  - 失效键改为实际 **GPU 标识 + HAL 构建指纹 + pipeline cache UUID + 关键图形配置 + 池内容摘要**，把 runtime 升级与 GPU 缓存失效彻底解耦；
  - 区分启动关键路径子集与空闲后台补齐，按可用核心/频率/内存压力动态调节 DXVK 编译线程数（继续坚持原生 GPL，不碰 `gplasync`）；
  - 顺手优化 `FexCacheManager.kt:41–45`（当前每次启动遍历所有游戏 `fex-emu` 目录执行 `measureTree()`，游戏库大时产生多余元数据 IO，改为配额索引 + 低频校准）。

### P0-4 · 统一内存归因治理 + Android WSI 端到端队列延迟
- **统一内存治理**：
  - 不再把 OOM 笼统归因于显存，也不要把 `TRACKING.md` 的 RSS 与 KGSL GPU private 简单相加（存在共享映射重叠），且不再寄望已证伪的 `d3d.vram`；
  - 分账追踪：FEX JIT（含旗舰大内存机评估开启 FEX L2 lookup cache 换稳帧）、Wine PE 私有页与 `remap_anon_exec`（`virtual.c:2029–2081`，含 `execmod` 触发频率及与 FEX SMC 失效粒度的联合剖析）、DXVK/vkd3d 缓冲与驻留、Turnip BO/NIR（已有 LTO NIR 序列化与 oversized CS BO 释放两项补丁）、Android PSS/RSS/VMA/swap，区分物理内存耗尽与 VMA 耗尽。
- **Android WSI 排队延迟**（`proton-wine/dlls/wineandroid.drv/vulkan.c:1855,2263–2270`）：
  - 量化每帧额外 `present_done` `QueueSubmit`（+ 设备级 `present_lock` + `vkGetSemaphoreFdKHR`）的 CPU/KGSL ioctl 成本；
  - 评估非 FIFO 模式默认 6 张 swapchain 图像（1600p RGBA8 裸数据约 93.8 MiB）的真实 acquire 阻塞、release fence 年龄与弃帧率，不拍脑袋砍到 3 张，先拿端到端七段耗时（生成 → 提交 → GPU 完成 → Host 收到 → SurfaceControl → 实际显示 → 回收）再调优。

---

## 四、纠偏与降级项（避坑要点 + 限时实验）

1. **Turnip / FEX / Wine 编译参数（限时 2–3 天实验）**
   - `turnip.sh:45–62` 使用 NDK r29（LLVM 21），Android 目标默认开启 `compiler-rt` + **`+outline-atomics`**，运行期大概率已动态派发 LSE；改 `-march=armv8.2-a` 的收益主要是内联 `__aarch64_*` helper（**不要强加 `+fp16+dotprod`**，系统驱动几乎用不到且在 2018–2019 非高通大小核上有 `SIGILL` 风险）。
   - 做 5 组小矩阵（基线 / `+lse` / `armv8.2-a` / 仅 `ThinLTO` / `armv8.2-a + ThinLTO`），重点看原子热点、CPU submit 与 shader compile 耗时，无明显收益即结束。
   - `fex.sh:39` 的 `ENABLE_FEXCORE_PROFILER=True` 仅编入框架（运行期关闭，且 Android 已把 FEXTop shm 置 `ENOSYS`），可顺手测关掉的体积/冷启收益；ARM64EC PE LTO 暂缓（P3）。
2. **跨进程 ADPF + `presenter_thread nice -8`（限时 3–5 天实验）**
   - `SessionPerformance.kt:23–27` 写“强制同 TGID”已过时，AOSP `HintManagerService.checkTidValid` 放行同 UID 跨进程线程，可在 `:wine` 纳管 `game.exe` 3–6 个核心线程（工程上限 `≤32` TID）。
   - **关键纠偏**：不可直接用 `20-IDROID` 提议的 `PRESENT_FRAME → render fence` 作为工作时长（若 fence 到达时已 signaled，上报值近 0 会诱发降频），必须拆开帧开始/CPU/GPU 打点并单独处理加载期。
   - 在 Y700 跑 **ZUI 均衡/狂暴 × ADPF 开/关** 四组对照；若无法突破 ZUI 均衡档硬锁频，立即止损，产品侧继续强化 OEM 限频识别与性能模式引导。
3. **Turnip KGSL `wait_many` & `OPAQUE_FD` timeline（降为 P2，1–2 天探针先行）**
   - `Mesa 26.3.1 tu_knl_kgsl.cc` 已有二值 `vk_kgsl_sync_wait_many`，缺的是模拟 `vk_sync_timeline` 的多对象等待；
   - 但 `proton-wine/dlls/win32u/vulkan.c:4200–4257` 实锤：仅当 D3D12 shared fence **先成功导出 `OPAQUE_FD`** 后才会调 `register_sem_poll()` 启动 `signaller_worker`，而 Turnip KGSL 实测 `OPAQUE_FD timeline = 0`，普通 DX12 游戏很可能压根没起该线程；且 `win32u/vulkan.c:4358–4407` 的跨进程 fence 指针状态本身存在 `FIXME` 审计点。
   - 先用探针统计 `register_sem_poll()` 与 `__vk_sync_wait_many` 实际命中率；若为零直接关闭专项，保留已过 200 轮测试的 DXVK KMT fallback。
4. **`userfaultfd` + `PAGEMAP_SCAN`（降为 P2）**
   - 严禁只删 `virtual.c:86` 的 `!defined(__ANDROID__)`：`virtual.c:439,517–527` 在 `PAGEMAP_SCAN` 失败时会清零 `count` 直接返回导致**静默漏报脏页**；且异步扫描不能通用加速 FEX SMC。仅当真实游戏证实 `MEM_WRITE_WATCH` 成热点时，才经独立子进程完整语义探针（注册 → 写入 → 读脏页 → reset → 二次写入）门控启用。
5. **其余降级与顺手修复项**
   - **FEX Code Maps**：先按模块统计现有 `FEX_DISKCACHE=1` 真实命中率与拒绝/失效原因，证实仍存在明显冷启重复翻译后再上 Code Maps + 本机空闲离线编译；
   - **多线程 `xz`**：`runtime.sh:477–482` 已按 24 MiB 独立块压缩，`amphora-core` S1 先把现有单线程 Rust 解压（已比 Kotlin 快 2.5×）接入正式安装路径，再视需要试双线程有界解压；
   - **`MediaCodec` / `AAudio EXCLUSIVE`**：P2，按真游戏瓶颈触发；
   - **顺手关闭已知稳定性隐患**：`win32u/vulkan.c:4814–4903` 懒加载驱动失败无限递归风险（`21` 已记）优先于 PE LTO 处理。

---

## 五、1–3 个月推进顺序（BDFL 校准版）

严格遵循「一次只打穿 1 个主题」纪律，与 `amphora-core` 主线衔接推进：

> 2026-12-20 进度：第 1 步已完成（PR #4 于 `7434b3d` 合入；P0-1 的 128 帧窗口与长帧丢弃已改走共享 `tools/device/frame_pacing.py`，ABBA 框架仍待做）。其余各步的排期以 [`21`](21-AUDIT-AND-PENDING-TRACKER.md) §〇 候选主线 3 为准。

1. **前置收口（当下）**：合入 `core-s0`（PR #4）防分支腐烂，同步推进 `amphora-core` S1 核心骨架；同时立刻启动 **P0-1（`profile.sh` 连续长帧 + ABBA 基准）** 作为后续全部性能工作的唯一标尺。
2. **第一波快赢 + 同步核心（第 2–4 周）**：落地 **P0-3（`FossilizeReplayer` 精准失效 + `FexCacheManager` 降 IO）**、关闭 `win32u/vulkan.c` 递归隐患，集中攻坚 **P0-2（`fsync_wtab` 热路径剖析与分层摘要优化 + 戴森球 futex 死锁）**。
3. **第二波重型 3A 生死线（第 4–7 周）**：落地 **P0-4（Turnip/DXVK/vkd3d/FEX 统一内存归因与压力控制 + WSI 端到端排队延迟量化）**，配合 10–20 款真实商业游戏压测（同步扩充签名 `.foz` 池与 `fixes/`）。
4. **穿插 3 个限时小实验（不拖泥带水）**：Turnip 编译矩阵（2–3 天）、跨进程 ADPF 四组对照（3–5 天）、KGSL `signaller_worker` 可达性探针（1–2 天）。
5. **第三波深水区（第 7–12 周）**：**FEX SMC / `remap_anon_exec` 失效粒度 + `EVMD` 游戏级精细 TSO + FEX DiskCache 命中率实测/Code Maps**，并持续推进 `amphora-engine/docs/UPSTREAM.md` 5 个补丁包上游化与 macOS CLI 商业游戏验证。
