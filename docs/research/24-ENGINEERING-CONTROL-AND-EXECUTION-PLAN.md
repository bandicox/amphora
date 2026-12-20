# 24 · Vibe Coding 项目掌控体系与分阶段推进计划

日期：2026-12-19（更新：2026-12-20）  
来源：2026-12-18–19 跨仓现状盘点 + Devin（`gpt-6-3-astra-high`, `complex-seeker`）全仓只读诊断 + 主控独立源码复核。  
核查基线：`amphora` `main`（`f986f8d`）/ `origin/core-s0`（PR #4 `c6a28d3`）、`amphora-engine`（`50b6f5d`，Release pin `5e13eb1`）、`amphora-cache`（`f41357d`）、`proton-wine`（远端 `dce50f8c3ee4`）、`wrapper-bionic`（`b83b056`，与 pin `df05ac7` 树等价）、`amphora-plugin-itch`（`f5ccdb3`）、`depotcore`（`b4c11d6`）。  
关联文档：[`12-REWRITE-DESIGN.md`](12-REWRITE-DESIGN.md)、[`21-AUDIT-AND-PENDING-TRACKER.md`](21-AUDIT-AND-PENDING-TRACKER.md)、[`23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md`](23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md)。  
文档生命周期：`ACTIVE`（跨机接力与工程治理执行基线）。

---

## 一、核心结论：Vibe Coding 下什么才叫「掌握整个项目」

Amphora 当前最大的风险，**不是代码量超过人脑阅读上限，而是项目产生事实的速度已经超过了维持事实一致性的能力**——版本身份、Agent 指令、分支文档、性能测量尺子与 CI 信号都在发生漂移。

单人创始人 + 多 AI Agent 协同下的「掌握」，不是记住 100% 实现代码，而是做到三件事：
1. **一条命令知道自己正在开发、发布和测试哪个 Amphora**；
2. **每一个重要技术结论都能追溯到对应代码版本、原始证据和可推翻它的实验**；
3. **每一个重大 PR 都必须让创始人增加一条能独立预测系统行为的因果知识**。

总原则：**人维护因果模型与决策，Git 维护历史，代码维护契约，机器维护当前事实，真机提供最终裁决。** 不再让 Markdown 手工同时承担这五个职责。

### 创始人精力分配（L1–L4 掌握分层）

| 层级 | 定义 | Amphora 对应领域 |
|---|---|---|
| **L4 实现级** | 不依赖 AI 也能拍板设计与核心边界 | 产品定位与 SDK 边界、跨平台控制面与数据契约（`amphora-core`） |
| **L3 调试级** | 能设计实验、隔离变量、独立定根因 | 性能测量与瓶颈归因、构建/发布/运行时身份、会话/前缀/存档恢复、Wine Android WSI 送显链 |
| **L2 因果级** | 懂边界/配置/变量隔离，热点按需升 L3 | FEX 翻译器内部、DXVK / vkd3d 内部、Mesa 编译器与 GPU 微架构 |
| **L1 导航级** | 知道存在与位置即可 | Nix、Cloudflare Worker、Gradle 的具体语法细节 |

---

## 二、已源码复核的 5 个现状失控病灶

1. **五层版本身份脱节，没有单一可指认的「当前 Amphora」**
   - `本地源码 HEAD ≠ Engine 构建 pin（pins.json） ≠ APK 内置 recipe.json ≠ CDN 已发布 ≠ 真机 Active OTA`（`RuntimeChannelSync.kt:264–282` 启动时会解析已激活 OTA override）。
   - 核查现场：旧本机 `proton-wine` 曾滞留重排前 `+108/-43`（与实际 pin `dce50f8c3ee4` 差 19 个文件、2,067 行；旧基线保留在 tag `archive/exp-11.0-20261123b-pre-reorg`）；`wrapper-bionic` HEAD `b83b056` 与 pin `df05ac7` 的 Git tree 实际等价。
2. **多套互相矛盾的「最高指令」同时在线**
   - `amphora` `main` 上的 `AGENTS.md`（L8–17）仍写 `D1–D18` 与 `BuildStream`，`.kiro/skills/buildstream-runtime-release/SKILL.md` 与 `.kiro/agents/recipe-auditor.json` 仍会被 Agent 自动加载旧体系；`amphora-engine/README_ZH.md` 也仍写 BuildStream。
   - **关键定位**：其中约 **70% 的分裂卡在尚未合入的 `PR #4 (core-s0)`**（`e1dad59` 已在 `core-s0` 更新了 `AGENTS.md`、删除了旧 BuildStream skill 并更新了 `TRACKING.md` / `21`）。
3. **多分支形成平行现实，存在多 Agent 互相抵消风险**
   - `main` 上的 `docs/TRACKING.md` 仍停在 `m3.35`，`21-AUDIT-AND-PENDING-TRACKER.md` 的 `B3.1` 写着在 Kotlin 修 OTA；而 `origin/core-s0` 上已更新为 `m3.37` 且 `B3.1 → 并入 core S1，不再在 Kotlin 里修`。同时在两个分支开会话会产出互相作废的 PR。
4. **项目自带 3 套互相打架的帧时间尺子（已源码与模拟数据实锤）**
   - `tools/device/profile.sh:281`：过滤 `0.5 < d < 500.0`（丢弃 `≥500 ms` 长帧，且仅单次读取 128 帧窗口）；
   - `tools/mcp/amphora_mcp.py:401–405`：过滤 `< 2_000_000_000`（丢弃 `≥2000 ms`）；
   - `FramePacingTracker.kt`：稳态统计排除 `>500 ms`，但独立记录 stall。
   - **实测反差**：同一份 `16ms×6 → 800ms 卡顿 → 16ms×6` 的 SurfaceFlinger 输入，`profile.sh` 输出 **62.5 FPS / `jank(>25ms)=0`**，而 MCP 输出 **13.1 FPS / 1% Low 1.25 FPS**。工具本身在向 Agent 输出互相矛盾的结论。
5. **门禁可信度退化与跨仓覆盖盲区**
   - 最近 6 次 `main` 的云端 `device-smoke` 挂了 5 次（4 次 `crash32`、1 次 `aio32-dx9 no swapchain`），`PR #4` 同样仅 `device-smoke` 失败（`Android`/`Rust`/`Swift` 全绿），导致红灯易被习惯性视作“已知抖动”而失去阻断力；
   - `tools/device/cloud-smoke.sh:264–285` 将 Turnip 换成了 Lavapipe 并移除了 Wrapper，因此云端 44/44 PASS ≠ 真机 Turnip/Wrapper/性能正常；
   - 插件依赖当前跨仓并存多个版本（Host `0.3.0` / `amphora-plugin-itch` `0.2.0` / `depotcore` `0.3.0-alpha.3`），仅跑主仓 API 快照无法证明真实消费者兼容。

---

## 三、最佳掌控方案（轻量、反腐烂、不造大管理系统）

> 决策拍板（2026-12-19）：**直接删除独立的 `amphora-reports` Web 原型站**（已删，释放 652 MB），不再额外维护前端/Worker 报告系统；坚持 CLI + 结构化 JSON + 精简 Markdown。

### 1. 人脑长期只守 3 张稳定图（绝不手写会过期的动态版本号）

- **图 A · 产品运行因果图**：`游戏来源（本地 / itch / depotcore）→ App / PluginHost → SDK（Recipe·Fixes·Settings / Runtime·Prefix·Backup / SessionPlanner / SessionHost）→ Wine ARM64EC·WoW64（+ FEX / NTDLL·fsync / Audio·HID·Network）→ DXVK·vkd3d·Zink → Wine Vulkan·Android WSI → Turnip·Wrapper → AHB·SurfaceControl → SurfaceFlinger/HWC`。核心价值是按症状切第一刀（启动即退 / 黑屏 / 高 FPS 但卡顿 / 更新后变慢 / 仅 Steam 异常 / 仅 Mali 异常）。
- **图 B · 交付身份链图**：`上游源码与补丁 → pins.json → Nix Derivation → runtime.env → GitHub Release → recipe.json → APK bundled / amphora-cache Signed Channel → cached → staged → active → Session 实际加载`。回答「改的那行底层代码到底有没有真跑在设备上」。
- **图 C · 状态所有权图**（防删数据与并发冲突）：明确每个状态（Runtime 内容身份、Active Runtime、前缀、用户存档、Steam Cloud、设置生效值、Shader/FEX 缓存、会话生命周期）的**唯一拥有者、合法写者、失败恢复手段**，随时回答两件事：**① 丢了能否重建，还是用户永久损失？② 会不会被两个执行者并发写？**

### 2. 把「理解与把关」直接焊进日常 PR（取消单独开学习课）

1. **开工前 6 行世界坐标**：所有 Agent 启动任务前先报 `TASK / BASE / RUNTIME / SCOPE / CONTRACT / CONFLICT / PROOF`，确认没有进错分支或撞车旧路线。
2. **架构 4 问（替代逐行 Review）**：
   - ① **什么证据能证明这个改动根本没解决它声称解决的问题？**（首要防伪优化）
   - ② 改变了哪条契约 / 数据流 / 状态所有权？
   - ③ 引入了什么新的静默失败模式？
   - ④ 一个月后若路线证伪，如何干净删除？
3. **双模型独立反证与分级评审节奏（2026-12-20 拍板）**：模型 A 定位并实现；模型 B **只看症状、基线与复现条件（不喂 A 的根因结论）** 独立审计或设计反例；创始人按证据裁决。日常阶段交付与代码冷审优先用 **Gemini Carbon (High)**；仅在重大架构拐点、多路线取舍或没有充分把握时再拉 **Fable 5.2**，避免高频重型评审拖慢节奏。
4. **验收前 3 分钟「预测-验证」**：重大 PR 验收前，创始人先写「预期变什么 / 绝不能变什么 / 失败从哪看」。结果符合预测且证据扎实就不必逐行读代码；**一旦预测落空，立刻深挖——掌控力长在预测落空的瞬间**。
5. **合并前 6 行 PR 结案摘要**：`WHY / BOUNDARY / CHANGE / PROOF / LIMIT / REMOVE`（性能改动追加 `FALSIFY`）。

### 3. 门禁分层与多 Agent 并发红线

- **门禁按三类治理（保护契约意图，不冻结当前实现）**：
  - *确定性正确性（硬阻断）*：16 KB 对齐、ARM64EC unwind、签名、ABI、存档事务一致性；
  - *运行行为（先可靠再阻断）*：`crash32`、`fsyncstress`、实际出画、插件跨仓 TCK；
  - *性能判断（固定基线 + 配对重复性）*：TTFF、P99、长帧、功耗（ABBA 仅用于声明性能改善或高风险热路径，判据看配对差异、噪声与长帧，不迷信单轮最快值）。
- **多 Agent 并发红线**：限制同时改变同一核心假设的写者数量——核心架构迁移同一契约只允许 1 个主实现、Y700 真机同一时间只允许 1 个实验控制者；调研、反证、单测与独立 worktree UI 可并行。
- **文档按生命周期管理**（总览表见 [`docs/README.md`](../README.md)）：
  - `ACTIVE`（随代码保持准确）：`AGENTS.md`、`docs/README.md`、`12`（决策基线）、`13`（设置契约）、`17`（插件协议）、`21`（唯一可执行任务队列）、`24`（本文）、`25`（E1 契约与实测）；
  - `PLAYBOOK`：`22`（macOS SIP/AMFI 手册）；
  - `DESIGN OPTION`：`26`（Google Play 合规分发备档，当前未启用）；
  - `REFERENCE / AUDIT / HYPOTHESIS`（冻结快照，标明 SHA，不强求常新）：`14–16`、`18–20`、`23`；
  - `TRACKING.md`：历史 200 KB 已归档至 `docs/archive/TRACKING-M0-M3.35.md`，首页只保留当前活跃基线、近期里程碑与最多 5 项关键问题。

---

## 四、分阶段执行计划（另一台电脑直接从阶段 0 接手）

严格遵守「一次只推进 1 个主题」纪律，按以下 4 个阶段串行推进：

### 阶段 0：恢复事实一致性（半天～1 天，**已完成，2026-12-19**）
- [x] **0.1 查透 `crash32` 失败根因并合入 `PR #4 (core-s0)`**
  - 经定向云端探针 `50445458816`（`crash64 crash32×3`）实锤：`crash32` SEH 与 `winedbg --auto` 本身正常，32 位 WoW64 因完整输出 `Modules:`/`Threads:`/`System information:`（~120+ 行），将 `starting debugger...` 挤出 `smoke.sh:395` 的 `run.sh log 120` 窗口（而 `crash64` 因 `winedbg` 内部崩溃仅输出 34 行，反而不触发截断）；SDK 侧 `SessionProblemDetector` 读末 512 KB 不受影响。
  - `a45e2b5` 为 `run.sh` 增加 `log all`、`crash_test()` 改读全量日志并在失败时落盘 `/tmp/smoke-fail-<name>.log`；PR #4 重跑 `android` / `core`（Rust+Swift）/ `device-smoke`（`50446380286` **44/44 PASS, 301 s**）全绿并合入 `main`（`7434b3d`），远程 `core-s0` 与本机漂移分支已清理。
- [x] **0.2 清理残留漂移与本地分支对齐**
  - `amphora-engine` 推送 `b96099a` + `aa9e2da`（`README.md` / `README_ZH.md` / `docs/CACHE.md` / `docs/UPSTREAM.md` / `docs/FROM-IMAGEFS.md` 全面切换 Nix Flake，明确 `buildstream-sdk` 归档与 `panvk-bionic` 实验定位，`lint` `50446463085` 绿灯），并同步更新仓库描述与 `amphora` 双语 `README`；
  - 确认本机 `wine-arm64ec` 已对齐 `origin/amphora/exp-11.0-20261123b`（`dce50f8c3ee4`），`amphora` 本机 `main` 已 fast-forward 至 `origin/main`（注：另一台开发机若仍保留 `docs/multiplatform-plan` 或滞后分支，拉取 `origin/main` 后自行删除即可）。

### 阶段 1：最小只读驾驶舱 + 统一测量尺子（核心两项已完成，2026-12-19；其余轻文档/杂活按需延后）
- [x] **1.1 只读驾驶舱 `tools/amphora.py status`**（纯 Python，复用 `tools/mcp/amphora_mcp.py`，零数据库/零服务端）
  - 已落地 `tools/amphora.py status`（支持 `--offline` / `--no-adb` / `--json` / `--strict`）：并发查 5 层发布身份链、各仓 `git status` / `rev-list` / `^{tree}` 等价检查、活动 PR、近期 `device-smoke` 绿灯率、目录/指令漂移（同步升级 `inspect_tracking_evidence` 去掉硬编码 `2026` 年），配 `tools/test_amphora.py` 接入 CI。
- [x] **1.2 统一帧时间尺子（不造第四套口径）**
  - 已抽取共享模块 `tools/device/frame_pacing.py` 供 `tools/device/profile.sh`（0.5s 周期重叠采样突破 128 帧窗口 + 环形缓冲断点识别 + `ready -> shown` + `50/100/500 ms` 卡顿计数与时间戳）与 `tools/mcp/amphora_mcp.py` 共用；
  - 用同一份 `tools/device/frame_pacing_golden.json` 黄金测试向量在 Python（`test_frame_pacing.py`）与 Kotlin（`FramePacingTrackerTest.kt`）双端锁死数值一致；
  - `TRACKING.md` 首页瘦身与 `M0–m3.35` 归档（[`docs/archive/TRACKING-M0-M3.35.md`](../archive/TRACKING-M0-M3.35.md)）已于 2026-12-20 完成；其余 Run Record JSON 落盘按需延后，不阻塞主线。
- [ ] **1.3 轻导航与跨仓插件契约闭环**（轻导航已完成，跨仓构建校验按需延后）
  - [x] 已在 [`docs/README.md`](../README.md) 收口 1 页不写动态数字的稳定入口（3 张稳定图 + D1–D21 索引 + `research/` 12–26 生命周期表）；
  - [ ] 补全插件协议变动时的跨仓消费者构建校验（`amphora-plugin-itch` / `depotcore` 覆盖 `amphora.pluginApiVersion` 编译验证）。

### 阶段 2：主线 1 — 用 `amphora-core` S1 做实战掌控训练（**已完成，2026-12-20**）
- [x] 推进 `21` 定义的 **S1（运行时通道与安装）**：统一无 `format` 跨端 `amphora-runtime.json`（D21：必填 `target` + 统一常规文件计数）+ `amphora-cache` `/v1/runtime/<target>/p<N>` 签名通道（含 `expiresAt`、`amphora-channel-v1` 域前缀与每周两次自动续签）+ 严格 Ed25519 + Sans-I/O OTA 检查 + 内容绑定 `DownloadTicket` + 单 FD 流式校验复算解压、原子切换、N-1 回滚与 `recover()`。
- [x] 接入 Android 并**删除 Kotlin 侧重复的通道 / 安装器 / tar-xz / Ed25519 代码**（归零 `B3.1` / `B4.3`），同期在本仓落地 `macos/` `AmphoraKit`（Swift 6 宿主库 + `amphora-cli` + 11 项 E2E 测试）实现 Android + macOS 双宿主验收（旧 `amphora-mac` 已删，Linux 暂不做，不上 Play）；待 S1 接入正式路径后再按需评估双线程有界 `xz` 解压。
- [x] **掌控交付门槛**：死守「最终 commit 身份 == 刚校验安装身份」（消除 `RuntimeManager.kt` 重读 cached manifest 风险），Y700 真机 `m3.37` 安装 + `smoke.sh` **9/9 PASS（49 s）**，并经 Fable 5.2 两轮独立冷审与增量复核放行（含 H1–H4、M1–M8 与 N1–N5 闭环）。

### 阶段 2 扩展：`amphora-core` S2 → Stage T → Stage P → E1 无账号 `.apkg` 闭环（**已完成，2026-12-20**）
- [x] **S2（`6a58e6e`）**：统一 `Recipe`（`target` + `fixesSeq`）、全量 54 项 `SettingsCatalog` + D15 解析与平台门控、`amphora-channel-v1` Fixes 签名通道与双宿主接线（Fable 5.2 冷审闭环，Y700 `m3.38` `smoke.sh` 9/9）。
- [x] **Stage T（`58899d9`）**：纯 Rust 零 C 依赖 5 段分片解码与并发传输核心、Android/macOS 薄 `ByteFetcher`、`RuntimeManager.applyUpdate()` 取消竞态修复与 `PluginHost` `opId`（Gemini Carbon 冷审闭环）。
- [x] **Stage P（`1732390`）**：`wasmi 2.0.6` 零导入沙箱插件运行时 + `amphora-plugin-proto` + `itch.wasm` + Android `WasmPluginBridge` / macOS `MacPluginHost`（Gemini Carbon 3B/6H/3M/1L 冷审 + 三条远端 CI 全绿 + Fable 5.2 复盘）。
- [x] **E1 无账号 Wasm 商店实验与 Android `:plugin-host` 生产化（`714d3be` / `a5a12ee` / `bdb3203`）**：Stage T 瓶颈修复与 `:sdk` OkHttp 5.3.2 256 KiB JNA 合并、`RunTransferJob` + `PluginWorkRunner`（Y700 20× `am force-stop` 530 文件逐字节一致）、纯 Rust `sevenz-rust2` `.7z` 抽提 + 单文件 Ed25519 `.apkg` + `PrepareLaunch`（44 分支压线满足 `≤ 44`）+ Android `:plugin-host` 双传输（AIDL + Wasm）与 `WasmDownloadService`（Android 16 息屏存活）+ `:app` `.apkg` 信任安装流 + macOS `amphora-cli` 20/20 Swift 6 + Y700 实机 259 MiB 跨息屏安装 / 3.3 s `.7z` 部署 / 6.0 s Vulkan 3D 120 Hz 验证 + Gemini Carbon 6H/5M/2L 冷审闭环。

### 下一主线候选（三选一，待用户拍板，2026-12-20）

阶段 2 扩展已收口，严格遵守「一次只推进 1 个主题」，以下 3 条候选路线待用户拍板后再启动（另有两个跨主线高回报小项已排入 [`21`](21-AUDIT-AND-PENDING-TRACKER.md) 可随对应主线顺手闭环：**① 下载传输 `TransferSession` EWMA 自适应 + `10–12` 并发；② 2 项已核实的双端 Wine ARM64EC 正确性 Bug `#25`/`#30`**）：

1. **候选 1 · Wasm 认证 UI + `itch.apkg`**：在 `:app` / `:plugin-host` 补齐通用 `PromptAuth`（表单 + 二维码）宿主 UI，并将 `core/plugins/itch` 打包为正式 Ed25519 签名 `itch.apkg` 跑通双端应用内认证与安装闭环（同时为后续账号态 Wasm 插件铺路）。
2. **候选 2 · 极简 macOS 原生 SwiftUI App**：基于已双端验收的 `amphora-core` + `AmphoraKit`（20/20 Swift 6 smoke），先起最小可用 macOS 原生桌面界面（游戏库、运行时/设置管理、`.apkg` 插件与游戏启动）。
3. **候选 3 · Android 底层运行时性能与稳定性（下方阶段 3 / [Doc 23](23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md)）**：先立基线与推翻条件，推进快赢项、`fsync_wtab` 热路径剖析、重型 3A 内存归因、限时小实验与平台层剩余缺陷清零。

### 阶段 3（对应候选 3）：按 [Doc 23](23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md) 推进底层硬核性能与稳定性
每项先立基线与推翻条件，再用阶段 1 的准尺子做 ABBA 验收：
- [ ] **3.1 快赢 + 同步核心**：`FossilizeReplayer.kt:126–129` 精准失效（按 GPU + HAL 构建 + pipeline cache UUID + 池摘要解耦，同步更新仅保护契约意图的单测）+ `FexCacheManager.kt:41–45` 去启动全树 `measureTree()` IO + 关闭 `win32u/vulkan.c:4814–4903` 懒加载递归隐患 + **`fsync_wtab` 热路径量化剖析与分层非空摘要评估**（先测调用频次与空桶率，严守 Dekker 序，合并闭环戴森球 `GameMain.End()` futex 死锁）。
- [ ] **3.2 重型 3A 生死线**：Turnip / DXVK / vkd3d / FEX 统一内存归因治理（含旗舰大内存机评估 FEX L2 lookup cache）+ Android WSI 每帧额外 `present_done` submit 与 6 张 swapchain 队列深度量化 + 10–20 款真实商业游戏 Y700/FTL 压测 + **真正 16 KB host page 内核实测**。
- [ ] **3.3 三个限时小实验（到点即决）**：Turnip 编译矩阵（2–3 天）、跨进程 ADPF 四组对照（3–5 天，重写帧开始/CPU/GPU 打点口径）、KGSL `signaller_worker` 可达性探针（1–2 天）。
- [ ] **3.4 平台层剩余缺陷与中期深水区**：串行清完 `B3.2` / `B3.3` / `B4.1` / `B2.4–B2.5`；推进 FEX SMC / `remap_anon_exec` 联合剖析、`EVMD` 游戏级精细 TSO、DiskCache 命中率实测/Code Maps、`amphora-engine/docs/UPSTREAM.md` 5 个补丁包上游化与 macOS CLI 商业游戏验证。
