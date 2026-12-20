# 12 · 从零重写：已定决策与下一步

> 状态：设计基线。2026-11-08：第 3 轮的 P1–P3 已拍板（D12–D14），设置覆盖层级已定（D15）；D1 改为接口按需加，D5 改为不留 Box64 接口，新增 D11（不再建设旧代码）。2026-11-29：新增 D16（Android fsync 进程内同步）与 D17（原生 `winebus` 手柄与 `ClipCursor` 相对鼠标），完成 `2026.11-m3.5` 与 `2026.11-m3.6`。2026-12-05：§2.2 按实际实现改写嵌入单元并补嵌入约定；D8 落地 Maven 发布与 `:sample` 第二宿主；D11 补已发布版本之间的用户数据迁移边界。2026-12-11：完成四模块审计 Batch 1–3、`m3.26` 底座补齐（时区/真实高刷/剪贴板/inotify/`FS_CASEFOLD_FL`/后台冻结/CPU 拓扑/`d3dcompiler_47`）及 `SessionPerformance`（`GameManager` + 热控 + DX12 步调），记录 ADPF 跨 TGID、DXVK `gplasync` 与 `tso_enable="0"` 实证结论及 Phase 3 路线。2026-12-17：修订 D19–D21（`amphora-core` 立即启动，monorepo `core/`，新增 §3.8 边界与切片）。2026-12-19：收敛 D19–D21（聚焦 Android + macOS 双端、暂不做 Linux、不上 Google Play、macOS 开发期继续用 `amfi-allow` + 正式内层 `.app` 布局、S1 删冗余 `format` 改为 `/v1/runtime/<target>/p<N>` + `expiresAt`、`AmphoraKit` Swift 宿主库随 `core/` 双端验收、D20 后续传输调度与标准解码收进 `core/`、插件终局定单一 Wasm 沙箱包北极星并同步更新 [`17`](17-PLUGIN-ARCHITECTURE.md)）。2026-12-20：`amphora-core` S1/S2/Stage T/Stage P 及 `.apkg` 沙箱 Wasm 插件运行时落地，Android `:plugin-host` 正式成为 **AIDL Companion APK + `.apkg` Wasm 双传输宿主**（含 `CAP_LAUNCH_PREPARE`、纯 Rust `.7z` 抽提与 Android 16 息屏保活 `WasmDownloadService`，`:sdk` / `:plugin-api` / `:sample` 公开面零漂移）。设置清单见 [`13-SETTINGS-CATALOG.md`](13-SETTINGS-CATALOG.md)。
> 整理自 dsh 会话 `session-5cc99402`（2026-11-07 23:04–23:54）及其引用的 Cursor 对话 `87e95aeb`，以及之后的 Claude Code 会话；对话记录只留在本地，不入库。
> 本文取代本仓库旧 `README.md` 里「Steam 客户端 + proot + pressure-vessel」的立项方案（那是 `amphora_old` 的 `docs/research/11-STEAM-ENGINE-PLAN.md` 路线）。

## 1. 已定（用户拍板）

| #   | 事项           | 决定                                                                                                                                                                                   | 出处        |
| --- | -------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------- |
| D1  | 产品形态       | **单一最佳配方、零折腾默认**：一套**固定的最佳组合**，开箱即用。代码按模块分清，但**接口等真有第二种实现时再加**（2026-11-08 改，原为"每一层都留接口"；和 D5 同一个原则：不做的事不留抽象） | dsh 第 2 轮；2026-11-08 |
| D2  | 目标           | 以学习为主；同时按 **SDK** 设计，我们自己的 App 是 SDK 的一个标准使用者（标准窗口）                                                                                                    | dsh 第 2 轮 |
| D3  | Steam          | 现在**不接** Steam；以后单独实现 Steam 相关接口（只下载需要的部分，不做完整 Steam 客户端），到时再加需要的扩展点（§2.2）                                                                               | dsh 第 2 轮 |
| D4  | 设备           | **默认只承诺 Adreno 7xx/8xx + Turnip**（6T / A630 不再支持；开发期主保 Y700/8xx 与已验 7xx）。**2026-12-07 补充**：保持用户侧“零驱动下拉框、自动路由”的零折腾默认原则不变，但 `:sdk` 与引擎路由为独立 PanVK / Mali 后端及实验性 HAL/Layer Addon 留出受控挂载与测试覆盖口，不再为验证新 GPU/驱动去硬改 `EngineEnv.kt` 源码（最新 Mali PanVK 进展见 [`14-MALI-GPU-EVALUATION.md`](14-MALI-GPU-EVALUATION.md)） | dsh 第 2 轮；2026-12-07 |
| D5  | Box64          | **彻底删掉，也不留接口**（2026-11-08 改：原来要留的 `Runtime` 扩展点去掉）。x86 翻译只做 FEX 这一条路；Box64 的 32 位 `wowbox64.dll` 也不做（§3.5） | dsh 第 2 轮；2026-11-08 |
| D6  | 图形与兼容设置 | App 里**要有，而且要详细**。每个设置都要有分组和说明，写明默认值以及选它的理由，让用户敢改、能自定义；默认配置要保证开箱体验好。（这一条否决了第 2 轮"界面上没有图形/兼容设置"的提议） | dsh 第 3 轮 |
| D7  | 仓库           | 用新仓库 `amphora-dev/amphora`，本地目录 `~/co/github/amphora-steam`。旧仓库已改名为 `amphora-dev/amphora_old`，只作参考；配套仓库 proton-wine、content_manifest、buildstream-sdk 继续用。构建从 imagefs 分出到新仓库 `amphora-engine`，imagefs 冻结（2026-11-08 改：原为继续用 imagefs）。2026-12-05：活跃开发整体迁至 `amphora-build/*`（`amphora`、`amphora-engine`、`proton-wine`、`amphora-cache`、`buildstream-sdk`）；`amphora-dev/*` 作为竞赛提交快照冻结只读。2026-12-17：`amphora-engine` 切纯 Nix Flake 后 `buildstream-sdk` 不再使用 | dsh 第 3 轮；2026-11-08；2026-12-05；2026-12-17 |
| D8  | SDK 形式       | 先只出 **AAR**，暂不做 C ABI；内部协议头保持带版本号，方便以后加。2026-12-05：`publishToMavenLocal` 发布 `build.amphora:amphora-sdk` / `amphora-ui`（AAR + POM + sources），`:sample` 只依赖 `:sdk` 验证第二宿主，二者都进 CI；CI 另以 `-Pamphora.sample.useMavenLocal=true` 让 `:sample` 消费 `~/.m2` 里的 AAR 构建，并已在 FTL 物理 Galaxy S24 跑通 E2E（`20261205-071626-sample-aar`，1/1 PASS） | dsh 第 3 轮；2026-12-05 |
| D9  | 测试设备       | 暂时就用现有设备：Y700 `HA262AAH`（A830）                                                                                                                                              | dsh 第 3 轮 |
| D10 | 设计文档       | 写在新仓库（即本文）。旧仓库的文档改动只留在本地，不推送（2026-11-08 改）                                                                                                              | dsh 第 3 轮；2026-11-08 |
| D11 | 旧代码         | **不再建设旧代码。** 配套的基础建设项目（proton-wine、amphora-engine、content_manifest、Turnip 构建）不用考虑对旧代码的兼容，全按新设计改；验证也在新实现上做，旧仓库只看记录、不再跑。旧 App 在线读 content_manifest main 上的清单，改了就会坏，这一点接受，不打快照。**边界（2026-12-05 补）**：零兼容只针对旧实现（`amphora_old`、`imagefs`）和它们的数据；Amphora 自己发布过的版本（v0.1.x 起）之间，用户数据（`userdata/` 即 `C:\users`、游戏库、用户设置）必须有明确的迁移策略，不能静默丢；缓存（着色器、FEX 代码缓存）和可重建的东西（runtime、模板、前缀里的非用户部分）可以按版本作废重建，但要明确写在发布说明里 | 2026-11-08；2026-12-05 |
| D12 | Wine 版本      | 按平台锁版本：Android 跟 **Proton Experimental** 具体 tag（当前 `experimental-11.0-20261123b`，原 P1，§3.2）；macOS 在 Apple Silicon 阶段使用上游 Wine 12（原生支持 Cross-Arch / ARM64EC），不手工往 Proton 11 回移 21 个高冲突 commit，待 Valve 发布 Proton 12 Experimental（预计 2027-04）再评估双端收敛 | 2026-11-08；2026-12-02；2026-12-17 |
| D13 | 前缀           | 每个游戏一个**薄前缀**：内容寻址只读仓库 + 符号链接 + wineserver 写时复制；M1 的写时复制测试不通过就退回 Proton 式整份复制（原 P2，§3.3） | 2026-11-08 |
| D14 | 出画           | 保留每 HWND 一层；交换链**重写**进 `wineandroid.drv`，宿主用 ASurfaceTransaction 送显，不移植旧的 BufferQueue 代理（原 P3，§3.1） | 2026-11-08 |
| D15 | 设置覆盖层级   | 配方默认 < 用户全局 < 我们维护的按游戏修正 < 用户按游戏；修正盖过全局时界面要提示原因（13 §2）                                                                                     | 2026-11-08 |
| D16 | 进程内同步     | 启用原生 Proton 11 **fsync** + 双 `memfd_create`（`SCM_RIGHTS` 传递）+ 净室无锁位图多路等待表（`include/wine/fsync_wtab.h`，LGPL-2.1）；不用已删除的 esync，也不用依赖 robust mutex 与 LGPL-3.0/Rust 的用户态 ntsync；`wine.sync=wineserver` 可随时回退服务端同步 | 2026-11-29 |
| D17 | 输入与手柄     | 手柄在 `winebus.sys` 新增原生 `bus_android.c`，复用 `WINE_ANDROID_SOCKET` 由宿主经 `SCM_RIGHTS` 为每手柄发 `memfd`（单写者 seqlock）+ `eventfd`，同时打通 XInput/DInput8 与非阻塞震动（虚拟手柄共通道）；相对鼠标在 `wineandroid.drv` 实现 `pClipCursor`（沿用 `winewayland` 隐藏光标+限域锁定规则），宿主用 `View.requestPointerCapture()` 发相对 `MOUSEEVENTF_MOVE` 产生 `WM_INPUT`；不走假 SDL2 或 `LD_PRELOAD libfakeinput.so` | 2026-11-29 |
| D18 | 本机发现与可见性模型 | 全站统一三个动词：**隐藏**（非破坏，不删文件与存档）、**恢复**（回到原位）、**移除/卸载**（唯一删数据动作，沉入详情页 `⋯` 最底并在确认框首推「改为隐藏」）。**2026-12-11 微调**：把「隐藏项目」与「扫描范围」拆成正交概念——库内隐藏游戏与发现页隐藏/移除项目统一收进两段式 **「已隐藏」**（`游戏库 │ 新发现`）；「不扫描的目录」统一用词为 **不扫描**，直接内联在添加游戏页的 **「扫描目录」侧边抽屉** 里就地管理与恢复扫描，避免与游戏隐藏概念重叠；首页过滤已隐藏游戏，但搜索框仍可搜到（变暗标「已隐藏」）。发现结果永不自动入库；整台设备扫描开关、固定目录、不扫描目录、发现隐藏清单及自动封面均属 `:app` 宿主 UI 偏好（不入 `:sdk` `SettingsCatalog`，D6 仅约束参与 D15 四层覆盖的引擎运行参数） | 2026-12-11 |
| D19 | Android + macOS 双端开源原生产品与统一 Nix 构建引擎 | 当前聚焦 **Android（Kotlin/Compose）+ macOS Apple Silicon（`AmphoraKit` Swift 宿主库 + 原生 SwiftUI）**双端直接分发，**当前暂不上 Google Play**（保证 runtime 独立 OTA 更新不与商店政策冲突；未来若开启 Play 入口与 15% 纯赞助，已完成 Carbon 红队审校的 `play` flavor 蓝图归档见 [`26`](26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md)）；**Linux 桌面产品与独立宿主库暂不做**（复杂度与市场暂不划算；`core/` 纯 Rust 单测仍跑 Linux CI）。runtime 与 fixes 保持**独立于 App 发版的签名 OTA 更新能力**。`amphora-engine` 只做纯运行时构建工厂，`main` 已是纯 Nix Flake：`pins.json` 为上游版本单一真相；Android CI 由 `plan` 探测 R2 缓存按需路由 Blacksmith，macOS 由独立 `macos.yml` 在免费 `xcode-27` 构建并发布 Release。运行时按平台锁栈：Android 按 D12 锁 Proton Experimental tag 与 Bionic 栈；macOS **仅支持 macOS 26/27+（放弃 14–15 / MoltenVK）**，完整 XNU 4K 页 + 硬件 x86-TSO；开发期暂不开付费 Apple Developer 账号（已确认公开发布满血 4K 页 + 硬件 TSO 需 $99/年付费账号正式 Provisioning Profile，`com.apple.developer.cross-architecture-support` 为后台自助勾选），继续沿用 `amfi-allow` 开发 patch 但保持内层 `.app` 加载器布局与正式签名一致。**双端并行门禁**：宿主库（Android `:sdk` + macOS `AmphoraKit` + 极简 CLI 验收工具）与 `amphora-core` 每个切片同步推进并双端验收；**macOS SwiftUI 界面排队，等 CLI 能列出游戏库并跑起真实游戏后再开工** | 2026-12-16；2026-12-17；2026-12-19；2026-12-20 |
| D20 | 共享控制面 `amphora-core` | **已落地 S0–S2 / Stage T / Stage P 与 `.apkg` Wasm 运行时**。Rust + UniFFI（Apache-2.0），monorepo 放在本仓库（`amphora-build/amphora`）根目录 `core/`（Cargo workspace），不单独建仓（旧 `amphora-engine/tools/amphora-mac` 已于 `57dd4db` 删除，改由本仓 `macos/` `AmphoraKit` 消费 `core/`）。**进共核**：跨端一致的数据契约、本地文件事务与纯逻辑（runtime / fixes 清单与严格 Ed25519 验签、Sans-I/O OTA 检查、内容绑定 `DownloadTicket`、校验解压与 N-1 回滚、D15 设置解析、`WineRegistry` / `GameBackup`；Stage T 并发传输调度、断点续传记账、重试策略与纯 Rust 零 C 依赖解码含 AES/LZMA/zstd/SHA/zip/tar/`.7z`；Stage P/E1 `wasmi` 零导入沙箱插件运行时、`.apkg` 验签安装与 `PrepareLaunch`），宿主只提供按 URL/Range 取字节与工作线程池。**坚决不进**：进程拉起与生死监控、窗口 / 送显、输入手柄、文件系统 COW、各平台 GPU 路由、Android `SessionHost` / `wineandroid`、底层系统 HTTP/TLS 套接字。Rust 内不放 tokio、不碰网络、无全局可变状态，对外同步函数由宿主放后台线程调用；短请求走 Sans-I/O 状态机；第一刀不引数据库。边界、跨端约束与切片见 §3.8，执行清单见 [`21`](21-AUDIT-AND-PENDING-TRACKER.md) | 2026-12-16；2026-12-17；2026-12-19；2026-12-20 |
| D21 | 跨平台统一数据契约（存档、注册表与 Manifest） | 项目尚处无外部线上用户的纯开发期，不为未发布格式保留双版本过渡兜底：`GameBackup` v2 统一强制 `USER=steamuser` / `WINEUSERNAME=steamuser` 与完整 `WINE REGISTRY Version 2` 语义，并用双端 Golden Fixture 纳入 CI 单测门禁；`amphora-runtime.json` 与 `amphora-cache` runtime 通道**去掉冗余 `format` 字段**（清单结构变更直接升通道路径版本），强制必填 `target`（`android-arm64-bionic` / `macos-arm64-darwin`）与统一 `files` / `bytes` 统计口径（常规文件、不含 `amphora-runtime.json`），**并入 `amphora-core` S1 实现**（解析与校验只在 core 里一份）；`amphora-cache` runtime 签名通道切至 `/v1/runtime/<target>/p<N>.{meta.json,json}`，签名串统一为 `amphora-channel-v1\n<kind>\n<target>\np<protocol>\n<sha256>\n<size>\n<updatedAt>\n<expiresAt>`（`kind=runtime`，未来插件包直接复用同套签名通道） | 2026-12-16；2026-12-17；2026-12-19 |

## 2. 第 2 轮提出的方案（用户没有反对，作为当前基线）

### 2.1 配方（Recipe）

- 只有一套带版本号的配方，比如 `amphora-2026.11`；版本一变就重建前缀，符合"不做兼容"的原则（用户数据不在前缀里，见 §3.3）。
- 按游戏的差异写成数据（参照 Proton 按 appid 打修复的做法）。
- 跟着 Proton tag 走，Android 特有的部分单独列一张差异清单：Bionic 适配补丁、`wineandroid.drv`（含交换链）、`wineaaudio.drv`（AAudio 回调音频）、Android fsync（`memfd_create` + 无锁位图多路等待表，D16）、Turnip 的 KGSL 后端、前缀写时复制（§3.3）。

| 层          | 选择                                                                                               |
| ----------- | -------------------------------------------------------------------------------------------------- |
| Wine        | Proton tag（建议 Experimental，见 §3.2），原生 aarch64 + arm64ec，用 Bionic 构建；继续用 `wineandroid.drv` |
| x86 翻译    | FEX 作为 Wine 里的 DLL：`libarm64ecfex`（64 位）、`libwow64fex`（32 位）                           |
| D3D8–11     | DXVK，版本按 tag 的 pin；打开 GPL、不用 async；不带 gplasync，也不带 Sarek                          |
| D3D12       | vkd3d-proton，版本按 tag 的 pin                                                                    |
| Vulkan 驱动 | Turnip（固定 Mesa 版本，KGSL 后端）；按 Android 的 Vulkan HAL 模块构建，由 `wineandroid.drv` 直接打开，不经系统 loader、wrapper 或 adrenotools（M3 已做，§3.1 末尾） |
| OpenGL      | Zink 跑在 Turnip 上（沿用已经接上的 Mesa WGL）                                                     |
| 出画        | 每个 HWND 一个 SurfaceControl；交换链收进 `wineandroid.drv`，宿主用 ASurfaceTransaction 送显（§3.1） |
| 音频        | Wine 原生 `wineaaudio.drv`（AAudio 回调模式直接输出，无 PulseAudio daemon、无第三方音频 `.so`）；宿主只管 `AudioFocus` 与耳机拔出通知 |
| 前缀        | 每个游戏一个"薄前缀"：内容寻址只读仓库 + 符号链接 + wineserver 写时复制（§3.3）                    |
| 媒体        | Wine Mono、Gecko、GStreamer 配齐                                                                   |
| 缓存        | 每个游戏单独一个目录，Mesa、vkd3d、FEX 代码缓存都放在里面；游戏身份 = exe 哈希 + 可选 Steam AppID  |

### 2.2 SDK 边界

```
amphora-sdk（AAR + native）
├── Engine        设备检查、配方、内容安装与校验
├── Container     前缀生命周期（PrefixStore：仓库、模板、建/重建/删）
├── Session       启动 / 进程管理 / 退出
├── Session 窗口  SessionActivity（`:wine` 进程）：Surface 送显、输入、手柄、音频、会话菜单与 HUD
└── Settings      设置目录（13）、覆盖层级、生效配置
app    = 只依赖 SDK 公开 API 的薄壳（用 Gradle 模块可见性强制）
sample = 第二宿主：只依赖 :sdk（不依赖 :ui），纯 View
```

**嵌入单元是 SDK 自带的 `SessionActivity`，不是可以放进宿主布局的 `GameSurface` View**（2026-12-05 按实现改写）。原因：wineandroid 驱动占有整个进程（`wine_init()` 绑定设备 socket 直到进程结束，桌面消失时 `_exit()`），所以游戏窗口必须单独跑在 `:wine` 进程里，宿主进程里不可能有一个"游戏 View"。宿主只做三件事：用 `AmphoraSdk` 管 runtime / 游戏库 / 设置，调 `sessions.launch()`，观察 `sessions.state`。

现有的定制点只有两类，都不是新接口：

- `SessionController.launch(target, LaunchPresentation(...))`：满屏底色衔接宿主转场（`floodColor`）、和宿主同任务（`hostActivity`，SDK 只持弱引用，准备期间宿主被销毁就退回独立任务）、等宿主转场盖满屏幕（`awaitReadyToPresent`）、会话计时起点（`launchStartedAt`）。全部可省，默认独立任务加 SDK 的进入动画。
- Android 资源覆盖：宿主用同名资源覆盖 `Theme.Amphora.Session`、`amphora_*` 字符串和动画。

会话里的菜单、HUD（`SessionOverlay` / `SessionHudOverlay`）仍由 SDK 画、依赖 `:ui`，暂不拆出（D1）：等 `:sample` 或真实第二宿主证明需要换掉它们时再定接口。

**嵌入约定**（宿主必须接受，`:sample` 的合并清单可直接看到）：

| 项 | 约定 |
|---|---|
| `:wine` 进程 | SDK 清单声明 `SessionActivity`、`SessionService`、`SessionWarmup` 都在 `android:process=":wine"`。宿主不要给自己的组件用同名进程；宿主的 `Application` 也会在 `:wine` 里创建，`onCreate` 里不能构造 `AmphoraSdk`（`:app` 的 `AmphoraApp` 是懒加载） |
| 前台服务 | `SessionService` 是 `foregroundServiceType="specialUse"`（带 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 说明），让游戏切到后台时不被冻结、不断网。上架 Google Play 需要按 specialUse 填声明 |
| 合并权限 | `INTERNET`、`ACCESS_NETWORK_STATE`（runtime 下载、DNS）、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`、`POST_NOTIFICATIONS`、`VIBRATE`（手柄震动）。`POST_NOTIFICATIONS` 的运行时请求由宿主做，不授权时服务照常运行、只是通知不显示 |
| 宿主自己的权限 | 游戏在共享存储里时宿主要声明并引导授予 `MANAGE_EXTERNAL_STORAGE`（Wine 要真实路径，D: 映射游戏目录）；SDK 不声明 |
| 其他清单项 | `ShaderUploadJobService`（JobScheduler）和 `LogFileProvider`（authority `${applicationId}.amphora.logs`，按应用 ID 区分，不会冲突） |
| JobScheduler ID | 预编译着色器上传走 `ShaderUploadJobService`：API 34+ 用命名空间 `amphora_shader_upload`，job ID 是 gameId 哈希全 32 位；API 31–33 落在保留段 `0x414D0000..0x414DFFFF`（`'A''M' << 16`），宿主自己的 job 不得使用该段 |
| 传递依赖与体积 | `amphora-sdk` 的 POM 传递依赖 `amphora-ui` 与 Compose（会话内菜单/HUD/虚拟手柄由 SDK 画，暂不拆出，D1）：宿主继承 `Theme.Amphora.Session` 与 Compose 运行时体积 |
| 设备与 ABI | 只有 `arm64-v8a`，`minSdk 31`，Adreno 7xx/8xx（D4）；同时只有一个会话（wineandroid 驱动每台设备绑一个 socket） |
| 备份 | runtime 和前缀以 GB 计，宿主应排除备份（`:app` 和 `:sample` 都用 `data_extraction_rules.xml` 全部排除） |
| `appCategory` | 宿主 `<application>` 应声明 `android:appCategory="game"`；否则 Android 13+ `GameManager.setGameState` 与部分 OEM 游戏高刷/提频通道会静默失效（`:app` 与 `:sample` 均已声明，`SessionPerformance.start()` 缺失时会记录警告） |

**可选插件宿主层（`:plugin-host`，2026-12-20 更新）**：`:plugin-host` 叠在 `:sdk` 公开 API 之上（`:app` 依赖、`:sample` 不依赖），现已作为**双传输一等宿主**同时承载 **AIDL Companion APK 插件**与经 `amphora-core` 运行的 **`.apkg` Ed25519 签名沙箱 Wasm 插件**（支持 `CAP_LAUNCH_PREPARE = 32` 启动准备、纯 Rust `sevenz-rust2` `.7z` 抽提、受域名白名单约束的 `fetch_allowed_url`，以及保障 Android 16 息屏长下载存活的 `WasmDownloadService` `dataSync` 前台服务），全程保持 **`:sdk` / `:plugin-api` / `:sample` 公开面零漂移**且 APK 含 0 个 `.wasm`。转向 `.apkg` 单文件插件同时规避了 Google Android Developer Verification（2026-09 四国生效、2027 全球铺开，要求站外侧载 APK 亦须实名登记包名与签名）给第三方插件作者带来的分发摩擦（详见 [`17`](17-PLUGIN-ARCHITECTURE.md) §八）。

现在**不设扩展点（SPI）**（D1、D5）：每样东西只有一种实现，接口等第二种实现真要做时再定，免得现在猜错。以后可能要加的，记在这里备忘：

| 以后可能的扩展点    | 现在                | 什么时候再定                                   |
| ------------------- | ------------------- | ---------------------------------------------- |
| 游戏身份            | 本地 exe 哈希 + 可选的 Steam AppID（13 §2） | 接 Steam 时（M6）                              |
| 着色器缓存来源      | 只用本地缓存        | 接 Steam 共享缓存或做 CI 预编译时              |
| 内容来源            | 我们 pin 的内容清单 | 接 Steam depot（部分下载）时                   |
| 游戏库              | 本机发现/手动添加 + 插件安装，支持无损换主程序与非破坏隐藏（D18） | 扩展点按需再定 |

GPU 驱动也不是扩展点：只有 Turnip，随 runtime 一起发。M3 前半段先用系统的 `libvulkan.so`（高通驱动）把交换链做通，之后换成 Turnip，系统驱动不再用，也不留开关（2026-11-22，原因见 13 §4）。

### 2.3 里程碑顺序

1. 风险最大的先做：Proton tag（§3.2）用 Bionic 构建成 aarch64 + arm64ec，带上 `wineandroid.drv`，在 Y700 上跑通记事本和 GDI 窗口。
2. 把 FEX 接进 Wine：先 64 位 hello，再 32 位（WoW64），再打开 FEX 磁盘缓存。
3. DXVK、vkd3d、Turnip、交换链（§3.1）：AIO 图形矩阵和旧仓库记录的结果一致，只拿记录对比，不再跑旧 App（D11）。旧仓库记录的 Y700 基线（vk 832 / dx11 926 / dx12 1140 / dx9-32 431 fps，不锁帧）是在**高通系统驱动**上测的。原计划先在系统驱动上比新旧实现、再比两个驱动；实际只有 vk 一项做了同驱动对比（M3 前半段），之后 runtime 只用 Turnip（2026-11-22），其余几项是新实现加 Turnip 对旧实现加系统驱动，数字见 TRACKING。
4. 定下 SDK 接口，App 改成薄壳。
5. 按游戏的缓存目录，加上 Fossilize 本地录制和回放。
6. 之后再做 Steam。

## 3. 第 3 轮结论（2026-11-08，已拍板）

dsh 第 3 轮在助手回复前被中断，之后的 Claude Code 接续会话 `1f141d91` 回复时被拦截；本节是 2026-11-08 续做的结果。P1–P3 当天都按建议拍板，记为 D12–D14。证据来源：Y700 上 DroidDeck 装的三套 ARM64 Proton、ValveSoftware/Proton 的 tag、`proton` 启动脚本、本地 proton-wine 源码、两台设备上的实测。

| #   | 建议                                                                                         | 理由（一句话）                                                                                               |
| --- | -------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------ |
| P1  | Recipe 跟 **Proton Experimental**，锁定到具体 tag（现在是 `experimental-11.0-20261027b`）    | Valve 的 ARM64 支持在 Experimental 里推进：DXVK 3.1.1+、vkd3d-proton 约 3.1、FEX 2610、DLL 是 ARM64X        |
| P2  | 每个游戏一个**薄前缀**：内容寻址只读仓库 + 符号链接 + wineserver 写时复制                    | Android 应用只能用符号链接；照 Proton 原样做每个前缀约 400 MiB，薄前缀约 14 MiB                              |
| P3  | **保留每 HWND 一层**；交换链收进 `wineandroid.drv`，宿主改用 ASurfaceTransaction 送显         | 方向是对的，路径已经最短；换成 arm64ec 后实现可以大幅简化，还能补上 present wait 和帧节奏                    |

### 3.1 Q1 出画：每 HWND 一个 SurfaceControl + AHB 导入交换链

**结论：方向对，保留。** 这是 Android 上从游戏到屏幕最短的路：游戏直接画进 SurfaceFlinger 要显示的 buffer，中间没有我们自己的合成器；全屏游戏层还能走 HWC 硬件叠加，由显示控制器直接扫描输出，GPU 不再做一次合成。

| 方案                                         | 每帧拷贝 | 谁合成               | 代表                          |
| -------------------------------------------- | -------- | -------------------- | ----------------------------- |
| 每 HWND 一层 + AHB 导入（现在）              | 0        | SurfaceFlinger / HWC | Amphora                       |
| Wayland / gamescope 合成到一个 Android Surface | ≥ 1 次 blit（DroidDeck 自测：Adreno 750 上 Vulkan / D3D12 慢约 20%） | 自己的合成器 + SF | DroidDeck；GameNative 1.4 在 Adreno 上默认 |
| X server + GL / Vulkan 合成                  | ≥ 1      | 自己的合成器         | Winlator 一系                 |
| 单个 SurfaceView，宿主自己合成所有窗口       | 1        | 自己                 | —                             |

**改进空间在实现上**，按价值排序：

1. **交换链收进 `wineandroid.drv`（重写里最大的简化）。** 旧实现拆在三处：LD_PRELOAD 进 Box64 进程的 `libamphora_wsi.so`、win32u、wineandroid.drv，中间靠同进程的 `wsi-sc` socket（op 4–9）通信；另外还要隐式层 `VK_LAYER_AMPHORA_wsi` 和 `VK_LOADER_DISABLE_INST_EXT_FILTER=1`，给 Linux 版 Khronos loader 补 Android surface（旧仓库 `05` §2）。这些都是因为 Wine 的 unix 侧是 x86_64、跑在 Box64 里，要绕过 Box64 才调得到 arm64 的 Android 图形库。换成 arm64ec 后 Wine 的 unix 侧本身就是 aarch64 Bionic，AHB 导入、acquire / present、fence 都可以直接写在 wineandroid.drv / win32u 的 Vulkan 路径里。可以删掉：LD_PRELOAD、`wsi-sc` 协议、隐式层、loader 过滤开关。wrapper / adrenotools 也可以去掉：现在的 Turnip 打成 adrenotools 包，经 wrapper ICD 加载（imagefs `build-turnip`），而 Turnip 走 KGSL、不依赖厂商 HAL，改按普通 Vulkan ICD 构建后 loader 就能直接加载（M3 确认）。跨进程协议只剩"宿主 ⇄ Wine 进程"一条。
2. **宿主送显改用 ASurfaceTransaction，不再代理 BufferQueue。** 现在宿主替 Wine 进程跑 BufferQueue：宿主 dequeue，把 AHB 和 fence 发给 Wine，Wine 画完回 fence，宿主再 queue。所以要先把每个槽位 dequeue 一遍再 cancel，重建时 `API_DISCONNECT` / `API_CONNECT` 加 generation，受 `MIN_UNDEQUEUED` 约束，也出过"resize 后新 buffer 落在同一地址"那类 buffer id 的问题（旧仓库 `04` §3.1）。改成：Wine 侧自己分配交换链 AHB（数量、格式自己定），建链时把句柄一次性发给宿主（`AHardwareBuffer_sendHandleToUnixSocket`）；每帧只发"第几张 + acquire fence"，宿主在该 HWND 的 SurfaceControl 上 `ASurfaceTransaction_setBuffer`，release fence 从 `setOnComplete` 的统计里取回。好处：
   - BufferQueue 的槽位规则整个不要了；FIFO / MAILBOX / IMMEDIATE 的语义由我们自己的队列实现。
   - 拿得到 latch 时间和 present fence，可以真正实现 `VK_KHR_present_wait` / present id，而不是像现在这样把扩展从设备里摘掉（旧仓库 `05` §2.4）。DXVK 的帧节奏和低延迟逻辑要用它。
   - 帧节奏：`ASurfaceTransaction_setFrameTimeline` 配 AChoreographer 的 vsync id，固定帧率不用在交换链里 sleep（旧的 `ahb_sc_pace`）；按层 `setFrameRate` 让系统选刷新率档位。
   - 窗口移动 / 缩放和新内容可以放进同一个事务一起生效。现在几何走 Kotlin 的 `syncLayers()` 事务，内容走 BufferQueue，两者不同步。
   - GDI 窗口也能走同一条路（CPU 可映射的 AHB），宿主只剩一种送显方式。

   这不是绕开系统：Android 12 起 SurfaceView 的 BufferQueue 本来就由应用进程里的 BLASTBufferQueue 转成事务提交给 SurfaceFlinger，这里只是去掉中间一层。API 要求：ASurfaceTransaction 29，`setFrameRate` 30，`setFrameTimeline` 33；Y700 是 36。
3. **只给需要的窗口分配层。** 旧仓库 `04` §2 的写法是每个 HWND 一层（含子窗口）。应改成：顶层窗口和带 client surface（Vulkan / GL）的窗口各一层，普通子窗口画进顶层窗口的 surface（Wine 默认就这样）。层越少，越容易全部走 HWC。
4. **把 HWC 和带宽量出来，作为 M3 验收项。**
   - 全屏游戏层是 DEVICE 合成（HWC 叠加）还是 CLIENT 合成（GPU 合成）：`dumpsys SurfaceFlinger` 的 HWC 层表。
   - 交换链 AHB 有没有用上 UBWC 压缩，Turnip 是否按 gralloc 的 UBWC 布局渲染。UBWC 主要省内存带宽，影响功耗和发热。
   - 同一场景的电流（`/sys/class/power_supply/battery/current_now`），对比旧实现。

保留不动的：每 HWND 一层、宿主显式层序、按层几何做铺满缩放（HWC 缩放不花 GPU）、切后台 park、Frame rate 设置的语义。

**落地（2026-11-22，Y700 实测见 TRACKING 里程碑 3）。** 上面第 1、2 条按原样做了，具体做法和几处当时没想到的：

- **接在哪。** win32u 和 winevulkan 的每个宿主函数都是经 `vkGetInstanceProcAddr` / `vkGetDeviceProcAddr` 取的。驱动在这两个指针被用之前把它们包起来（`vulkan_driver_funcs` 多一个可选回调 `p_wrap_host_proc_addr`，win32u 只改这一处），按名字回答 surface、交换链、扩展枚举、建 device 这些入口，其余转给宿主。驱动因此是进程内的一层 WSI，宿主有没有自己的 `VK_KHR_swapchain` 都一样；以后直接加载 Turnip 的 ICD（它不带交换链）不用再改。
- **不用平台的交换链。** 试算过"先用 `VK_KHR_android_surface` 加现有的 ANativeWindow 代理出画"：Android 16 的平台交换链会对窗口做十来种代理没实现的 perform（带输出指针的也有），失败就报 surface lost；每帧的 dequeue / queue 还要经宿主主线程。补完也是要扔的，所以没走。
- **通道。** 每个 Vulkan surface 一对 SEQPACKET socket（经原有的 `\Device\WineAndroid` 通道建立），宿主里一个线程读它。消息四种：建交换链（后面跟每张 AHB）、一帧（下标 + 渲染完成的 sync fd）、销毁、释放（宿主发回，带合成器的 release fence）。帧不经宿主主线程，也不经 Java。
- **渲染完成的 fence。** present 时在程序的队列上做一次空提交：等程序交来的信号量，signal 一个可导出的信号量，导出成 sync fd，交给 `ASurfaceTransaction_setBuffer`。CPU 不等 GPU。
- **acquire。** 取一张宿主还回来的图像，把它带的 release fence 导入程序给的信号量 / fence（`SYNC_FD`、`TEMPORARY`；-1 就是已经可用）。没有空闲图像就等 socket。
- **FIFO 和不限帧。** 事务默认不排队：前一张还没上屏就交新的，前一张会被丢掉。FIFO 用 `ASurfaceTransaction_setEnableBackPressure`（API 31）让合成器每张都显示，图像用完时程序自然被挡住。MAILBOX / IMMEDIATE 由宿主把关：合成器手里最多一个事务，等它的时候新帧覆盖旧帧，被覆盖的图像带着自己的渲染 fence 立刻还给程序，所以帧率不受刷新率限制，也不会每秒向合成器发几千个事务。
- **宿主的层。** client 视图从 TextureView 换成 SurfaceView，原生端用 `ASurfaceControl_createFromWindow` 在它里面建子层（API 29，不需要 Kotlin 侧的 `setBuffer`，那个要 API 33 而且没法从 fd 造 `SyncFence`）。SurfaceView 跟着桌面视图一起被缩放，子层继承，实测位置和大小都对。SurfaceView 靠在 App 窗口上"打洞"显示，所以 client 组提到窗口整体视图之上；它不收输入，触摸落到下面的整体视图。`:sdk` 仍然没有 native 代码，宿主端的原生逻辑在 `wineandroid.so` 里。
- **没有层的时候**（切后台、视图还没有 Surface）：帧先扣在宿主，每 100 ms 还一帧，程序不会空转；层回来时把最新的一帧放上去。
- **还没做的**：第 2 条里的 `setFrameTimeline` 固定帧率（2026-12-05 判决暂不做，见下文"决策结论"）、GDI 窗口走同一条路（`VK_KHR_present_id{,2}` / `present_wait{,2}` 已在 `2026.11-m3.11` 落地）；第 3 条（只给需要的窗口分配层）现在是原样沿用上游的视图树；第 4 条里 HWC `DEVICE` 合成与高通 UBWC 直扫（`2026.11-m3.7`）均已验证，剩电流测量。

**驱动和 Direct3D 的落地（2026-11-22，同一天稍后）。**

- **Turnip 怎么加载。** Mesa 按 Android 构建（`-Dplatforms=android`，只带 KGSL），才有 `VK_ANDROID_external_memory_android_hardware_buffer`，交换链要靠它导入 AHB。这样构建出来的是 Android 的 Vulkan HAL 模块：唯一导出的符号是 `HMI`，打开它的 `vk0` 设备得到 `vkGetInstanceProcAddr`。`wineandroid.drv` 在包装宿主入口的那个回调里（上面"接在哪"）直接 `dlopen` 它，把它的入口换给 win32u；路径由 `WINE_ANDROID_VULKAN_HAL` 给，SDK 每次启动都设成 runtime 里的 `lib/libvulkan_freedreno.so`。中间没有 loader：系统的 `libvulkan.so` 只会加载系统镜像里的驱动，Khronos 的 loader 在 Android 上不是受支持的用法，而我们只有一个驱动、不用层，loader 做的事（找驱动、层、它自己的 WSI）一件也用不上。打不开时不回退到系统驱动，直接没有 Vulkan，免得测的不是想测的那个驱动。
- **没有 loader 要自己补的两处。** 一是实例级的 `VK_KHR_surface`、`VK_KHR_get_surface_capabilities2` 本来由 loader 提供，现在由驱动自己报（设备级的 `VK_KHR_swapchain` 本来就是）。二是 loader 对 Vulkan 1.0 的实例也返回 1.1 才进核心的函数名，Mesa 自己不返回：win32u 有一处用了不带 KHR 后缀的 `vkGetPhysicalDeviceProperties2`，32 位程序建 1.0 实例时调到空指针（AIO 的 32 位 vk 和 dx12 就这样崩），改成带 KHR 的名字。
- **32 位。** Turnip 有 `VK_EXT_map_memory_placed`，win32u 能把映射放到 4 GiB 以下，高通驱动上做不了的 32 位 Vulkan / DXVK / vkd3d-proton 都能跑了。
- **DXVK、vkd3d-proton。** 按 Proton tag 的子模块提交、照它的 `Makefile.in` 构建，放在 runtime 的 `lib/wine/dxvk`、`lib/wine/vkd3d-proton`（布局同 Proton）。Proton 每次启动把它们复制进前缀的 `system32` / `syswow64` 并设 `WINEDLLOVERRIDES=…=n`；我们在建模板时把这几个名字的链接指过去（薄前缀里它们和别的系统文件一样是链接），引擎每次启动设同样的覆盖。选 WineD3D 时设成 `b`，Wine 从 runtime 加载自己的那份，不看前缀里是什么。
- **和 tag 的一处差别：ARM64EC，不是 ARM64X。** tag 里 64 位的 DXVK / vkd3d-proton 用 `-marm64x` 链成 ARM64X。那需要 Valve 自己构建的 llvm-mingw：同一个版本加 13 个 LLVM 补丁，C 运行库也按 ARM64X 重编（Proton 的 `docker/`）；上游发布版的 C 运行库只有 ARM64EC 一半，链接时报缺原生的 `DllMainCRTStartup`。所以我们的是 ARM64EC，和 Proton 11.0 稳定版的 ARM64 构建一样。x86_64 游戏两种都按原生代码加载；只有本身是 ARM64 的 Windows 程序加载不了这几个 DLL。要对齐就得在 `amphora-engine` 的 Nix 工具链（`nix/toolchains/llvm-mingw.nix`）里照 Proton 的 Dockerfile 从源码构建那套工具链。
- **`setFrameTimeline` 决策结论（2026-12-05）：暂不做。** 3 台物理机 FTL `PowerPacingTest`（S23 A740 / S24 A750 / S25 Ultra A830，Heaven DX11 720p，`20261205-065123-pacing` 与 `20261205-070848-single`）证实 60 / 45 / 30 档在 `DXVK_FRAME_RATE` + `WINE_ANDROID_FRAME_RATE` + `RefreshRateVote` 下 `p95` 抖动仅 `0.11–1.05 ms`（45 档原先的 `40 Hz` 量化是刷新率投票问题，修 `RefreshRateVote` 后 S25 Ultra 抖动 `4.83 → 0.23 ms`，与 `setFrameTimeline` 无关）。除非未来真机在整数分频档出现 `p99 > 1.5×` 或 `jitter p95 > 0.25×` 目标帧间隔，否则不引入。
- **帧率设置。** `WINE_ANDROID_FRAME_RATE`：`screen` 时不管程序要什么呈现模式都按 FIFO（每帧都显示），`unlimited` 时都按只显示最新一帧，数字是 FIFO 再加 present 之间至少隔 1/N 秒，`game` 按程序要的。数字的节拍现在是驱动里按单调时钟睡到下一拍（DXVK 和 vkd3d-proton 自己的限帧器拿到同一个数，轮到驱动时基本不用睡）；第 2 条设想的 `setFrameTimeline` 还没做。宿主对层的刷新率投票：数字时投这个数，否则投最高。

### 3.2 Q2 DXVK 跟哪个版本：Steam 现在发的是什么

Y700 上 DroidDeck 存着 Steam 下载的两套 Valve ARM64 Proton 原包，外加 DroidDeck 自己的构建。从包里读出的版本：

| 构建                                      | DXVK                                               | vkd3d-proton                              | FEX                       | `aarch64-windows` DLL |
| ----------------------------------------- | -------------------------------------------------- | ----------------------------------------- | ------------------------- | --------------------- |
| Proton 11.0 ARM64 `proton-11.0-2e`        | `v2.7.1-498-ga6764047e`（DXVK 的 `proton-11` 分支） | `vkd3d-1.1-5153-g212991fc2`（v3.0 后 253 个提交，`proton-11` 分支） | 包里没有版本名（tag 的子模块是 `1cc4b93e7a71`） | ARM64EC（PE 头 AMD64 + CHPE） |
| Proton Experimental ARM64 `experimental-11.0-20261027b` | `v3.1.1-97-ga78a467ca`（master，2026-10-14）      | `vkd3d-1.1-5679-gcae2e003b`（v3.1 tag 前 7 个提交） | `FEX-2610-101-g1c4f04b`   | ARM64X（PE 头 ARM64 + CHPE） |
| DroidDeck-Proton 11-12.3                  | `v3.1.1-174-gf863776`（2026-11-01）                | v3.1 后 1 个提交（`8293130`）             | `FEX-2610-116-g02e24ca`   | ARM64X                |

- **tag 就是完整的 pin。** ValveSoftware/Proton 的 tag 里，`dxvk`、`vkd3d-proton`、`FEX` 子模块的提交和上面二进制里的版本逐一对上（Experimental：`a78a467cadb2` / `cae2e003bb82` / `1c4f04b71a4d`；稳定版：`a6764047e587` / `212991fc2c26` / `1cc4b93e7a71`）。Wine 本体：稳定版 `e60892cc2398`，Experimental `7b3ceaf8644b`（相对稳定版多 453 个、少 1 个提交）。所以"按 tag 生成所有组件 pin"可以直接做。
- 第 2 轮担心的"DXVK 3 要等 Valve 跟进"已经不成立：Experimental 发的就是 DXVK 3.1.1 之后的 master。稳定版还停在 DXVK 2.7.1 的 proton 分支。
- Steam 的共享着色器缓存按 DXVK **大版本**分桶（`fossilize_engine_filters.json`）；Fallout Shelter 实测下载到的管线来自 DXVK 3.x。以后接 `ShaderCacheSource` 时，跟 DXVK 3 才用得上。

**建议（P1）**：Recipe 跟 Experimental，锁定到具体 tag，换 tag 要过全矩阵（沿用旧仓库"发 pin 才跑全矩阵"的规则）。Experimental 大约每周一个 tag，回归风险靠锁 tag 和矩阵门禁兜住；真遇到 Experimental 回归，可以退到上一个 Experimental tag，而不是退回稳定版。

### 3.3 Q3 前缀：不给每个游戏一份完整副本

**Android 上能用什么**（Y700：Android 16 / API 36 / 内核 6.6；6T：Android 15 / API 35；`/data` 都是 f2fs）：

| 手段                 | 结果                                                                                                     |
| -------------------- | -------------------------------------------------------------------------------------------------------- |
| 符号链接             | 可以                                                                                                     |
| 硬链接               | 不行。两台都被 SELinux 拒绝：`avc: denied { link } … tcontext=u:object_r:app_data_file`（run-as 下实测） |
| reflink              | 不行。`/data` 的 f2fs 特性只有 encryption、extra_attr、projquota、quota_ino、verity、casefold、pin_file   |
| overlayfs、FUSE、bind mount | 不行，需要特权                                                                                    |
| proot 式路径翻译     | 不考虑：每个路径类系统调用多 15–60 µs（DroidDeck 自测），我们本来就是要避开 proot                       |

**Proton 自己怎么做**（`proton` 脚本，Experimental 和稳定版相同，前缀版本 `11.0-100`）：从 `default_pfx` 建前缀时，指向 Wine 内置 DLL 的条目建成指向 Proton 安装目录的绝对符号链接；`PROTON_DLL_COPY` 名单里的 DLL（DirectX / VC++ 运行库那一批、`comctl32`、`ntdll`、`vulkan-1` 等）改为复制，因为游戏的安装程序会覆盖它们；DXVK / vkd3d-proton 和 Steam 客户端 DLL 也是复制。

**实测这样做有多大**：Y700 上 Fallout Shelter 的前缀（Valve ARM64 Proton，经 DroidDeck）有 663 个实体文件共 398.8 MiB，另有 1336 个符号链接：

| 类别                         | 文件数 | 大小       |
| ---------------------------- | ------ | ---------- |
| `PROTON_DLL_COPY` 复制的运行库 | 253    | 204.7 MiB  |
| DXVK / vkd3d-proton 复制      | 16     | 60.9 MiB   |
| Steam / VR 客户端复制         | 14     | 57.8 MiB   |
| winsxs 复制                  | 38     | 21.4 MiB   |
| 注册表（含 `.reg.old`）       | 4      | 7.8 MiB    |
| 其他                         | 338    | 46.2 MiB   |

另一个前缀（1568590）是 416 MiB。ARM64X 的 DLL 很胖，单个 `d3dx9_*.dll` 约 1.9 MiB、`msvcp*.dll` 2.3–2.7 MiB。也就是说，每个前缀约 400 MiB 里，绝大部分是和安装目录逐字节相同的副本。

**建议（P2）：薄前缀。**

```
files/
├── store/ab/abcdef…            内容寻址，按 sha256 存；文件 0444、目录 0555；跨 Recipe 版本、跨游戏共享
├── templates/<recipe>.json     模板：路径 → sha256 / 目录 / 链接。CI 里用 wineboot 生成，pin 进 content_manifest
├── prefixes/<prefix-id>/
│   ├── system.reg user.reg userdef.reg        实体文件（wineserver 整份重写）
│   ├── drive_c/windows/system32/*.dll  →  store/…   其余文件全是符号链接
│   ├── drive_c/windows/system32/ntdll.dll     实体副本（Proton 也复制；对路径敏感的少数文件）
│   └── .amphora/                              模板版本、我们放置的文件清单
└── userdata/<game-id>/         drive_c/users/<用户> 链到这里；重建前缀不丢存档
```

- **写时复制放在 wineserver。** Wine 在服务端 `open_fd()`（`server/fd.c`）里用普通 `open()` 打开文件（跟随链接），并把 `fd->unix_name` 设成 `realpath()` 的结果（fd.c:2031）；之后的删除（fd.c:1117 `unlink( fd->unix_name )`）和改名（fd.c:2962）作用在**链接目标**上。`DeleteFileW` 虽然带了 `FILE_OPEN_REPARSE_POINT`，服务端并不处理这个标志。所以在 Proton 的布局里，游戏删除或改名一个链接过去的内置 DLL，改的是 Proton 安装目录；在我们的布局里就是共享仓库。规则：`open_fd()` 在打开前，如果请求了写数据、写属性、`DELETE`、`WRITE_DAC` / `WRITE_OWNER`，或者是截断类打开，并且该路径是指向仓库的符号链接，就先把它变成本前缀自己的实体文件（截断类打开直接换成空文件，不用拷贝），再照常打开。只改这一个函数，约 60 行。读和执行不触发，多个前缀共享同一份页缓存。
- **兜底**：仓库文件 0444、目录 0555，绕过写时复制的写入会直接失败，而不会悄悄改坏仓库。f2fs 支持 fs-verity，以后可以再加一层不可变和完整性校验。
- **代价**：f2fs 上每个符号链接约 4.6 KiB（Y700 实测：建 20000 个链接，占用 23044 个 4 KiB 块，删掉后空间回收）。一个前缀约 2200 个条目，约 10 MiB；加上约 4 MiB 注册表，每个前缀约 14 MiB，比 Proton 的布局小约 28 倍。建前缀只是建目录、建链接、复制注册表，不用每个游戏跑 wineboot。
- **Recipe 升级**：按"不做兼容"直接从新模板重建前缀；存档在 `userdata/`，不受影响。游戏自己装的运行库会丢，开发阶段可以接受。2026-12-05：陈旧前缀自动重建已保留游戏写入的 `Software\...`（含 `Wow6432Node`）注册表键——纯 Kotlin 三方差异重放（`WineRegistry.kt`，`.reg` v2 解析；旧模板 vs 旧前缀 vs 新模板，排除 Wine / OS 自有子树）；手动 `PrefixStore.reset()` 仍是全清。
- **以后可加**：后台"整理存储"，把各前缀里游戏自己装的相同文件（比如同一版 VC++ 运行库）收进仓库、换成链接。有写时复制兜着，这一步是安全的。
- **SDK 落点**：`Container` 模块的 `PrefixStore`；前缀 ID 和游戏 ID 分开，允许多个游戏共用一个前缀（比如以后的启动器）。

没选的方案：所有游戏共用一个前缀（Winlator / GameNative 的做法，最省空间，但游戏之间的注册表和运行库会互相影响，也不能单独重置一个游戏）；照抄 Proton 的布局（每个前缀约 400 MiB）。

**M1 验证结果（2026-11-08，Y700，`tools/cowtest/`）**：

- 不做写时复制、仓库可写时，读代码的判断成立，而且更糟：`DeleteFile` 删掉了仓库文件（前缀里留下断链），`MoveFileEx` 把仓库文件搬进了前缀，`CREATE_ALWAYS`、截断、覆盖写、可写映射都直接改了仓库文件。
- 仓库只读（文件 0444、目录 0555）时仓库保住了，但这些操作全部 `ACCESS_DENIED`，游戏会坏。所以兜底不能代替写时复制。
- 加上 wineserver 写时复制（`WINE_COW_STORE`）后，8 种操作全部成功，仓库文件内容、权限、xattr 都不变，前缀里的结果符合 Windows 语义（覆盖写保留尾部、删除和改名作用在前缀自己的副本上），只读访问的文件仍是链接。
- 测出一个漏洞并已修：Wine 的 `SetFileAttributesW` 只带 `SYNCHRONIZE` 打开，服务端看不出要改文件，属性经链接改到了仓库文件的权限和 xattr；改成和 Windows 一样带 `FILE_WRITE_ATTRIBUTES`。另外也说明"0444 兜底"挡不住 chmod 和 xattr（同一个 uid 总能 chmod）。

**落地（2026-11-15，`:sdk` 的 `PrefixStore`）**：思路不变（链接 + wineserver 写时复制 + 只读兜底 + `userdata/` 在前缀外），有两处和上面的方案不同：

- **没有单独的 `store/`，链接直接指向已安装的 runtime 目录**，`WINE_COW_STORE` 设成 runtime 目录。实测一个完整前缀 897 个文件里有 864 个（684.8 MiB / 687 MiB）和 runtime 里的文件逐字节相同；Android 上没有硬链接和 reflink，另建内容寻址仓库就得把这约 690 MiB 再存一份。代价是"跨 Recipe 版本共享"没有了：换 runtime 时前缀本来就要重建（D11），所以没有损失。runtime 文件 0444、目录装好后改成只读。
- **模板在设备上生成，不在 CI 里。** CI 构建沙箱是 x86_64（当时 BuildStream，现 Nix），跑不了 aarch64 Bionic 的 wineboot。每个装好的 runtime 第一次启动时在 App 进程里跑一次无界面的 `wineboot --init`（Y700 上 7.3 秒），把和 runtime 文件相同的文件换成相对链接，存成 `templates/<recipe>/`（目录树 + `template.json`）；之后每个前缀都是这棵树的副本，不再跑 wineboot。前缀记下 runtime 的 `wine.inf` 时间戳（Wine 自己拿它和 `.update-timestamp` 比），和模板不一致就在下次启动时重建。
- 实测一个前缀 866 个链接 + 34 个实体文件，`du` 2.9 MiB（这批链接在 f2fs 上不占数据块，比上面按 4.6 KiB 估的小），主要是 2.4 MiB 的 `system.reg`。`ntdll.dll` 没有单独留实体副本：它也是链接，要改时由写时复制处理。

### 3.4 Q4 图形与兼容设置清单

见 [`13-SETTINGS-CATALOG.md`](13-SETTINGS-CATALOG.md)。

### 3.5 Box64 能不能走 WoW64（2026-11-08 定：只做 FEX）

用户的问题（2026-11-08）：Wine 的 unix 侧变成原生 aarch64 后，Box64 是不是就直接不要了？只做 FEX，还是 Box64 能做 WoW64 的方案？

**Box64 现在有两个 PE 形式的子项目**，和 FEX 的两个 DLL 一一对应，插在同一个 arm64ec Wine 里，不需要 x86_64 Wine：

| 用途 | FEX | Box64 | Box64 的状态（ptitSeb/box64，2026-11-08） |
| --- | --- | --- | --- |
| 32 位 x86（WoW64） | `libwow64fex.dll` | `wowbox64.dll`（`-DWOW64=ON`） | v0.3.6（2025-06）起提供，最初给 Hangover 用；官方文档仍称"实验性"；最近的修复是 2026-10 的"4 GB 以上 JIT 代码的异常" |
| 64 位 x64（ARM64EC） | `libarm64ecfex.dll` | `box64ec`（`-DARM64EC=ON`） | 开发中：CMake 选项写着"no emulation yet"；2026-10-05 能跑解释器，2026-11-05 才开始编 dynarec |

**Wine 怎么选 32 位翻译 DLL**（Valve Wine Experimental `7b3ceaf8644b`，`dlls/wow64/syscall.c` 的 `get_cpu_dll_name`）：读注册表 `HKLM\Software\Microsoft\Wow64\x86` 的默认值，没有就在 ARM64 上用 `libwow64fex.dll`。换成 Box64 只要把 `wowbox64.dll` 放进 `system32`、改这一个注册表值，不用改 Wine，也不用 SDK 接口。WinNative 就是这么做的：arm64ec 容器里 64 位固定 FEX，32 位可选 FEX 或 wowbox64。

**结论**（用户选了"只做 FEX"）：

- D5 的"不留接口"不受影响。以前要留 `Runtime` 扩展点，是因为 Box64 要在 Wine 外面跑整个 x86_64 Wine；Box64 走 WoW64 DLL 后，它和 FEX 是同一个插槽，用不着运行时一级的抽象。
- 配方里只放 FEX。理由：64 位只有 FEX 能用，32 位也用 FEX 才是一套翻译器、一套代码缓存、一套设置（TSO / Multiblock）；这也和 Valve 在 Steam 上发的 ARM64 Proton 一致。
- wowbox64 也不做开发者对比项。真要对比时，实现就是"放一个 DLL + 写一个注册表值"，随时能加。
- box64ec 能用之前不考虑 64 位的 Box64。

### 3.6 进程内同步（D16：Android fsync，2026-11-29 已拍板并落地）

FFXIV Dawntrail Benchmark 在 `2026.11-m3.4`（纯 `wineserver` 同步）上实测 `wineserver` 单线程 CPU 飙至 **42.8%**，证实真实商业 DX11 引擎迫切需要进程内同步。Android 16 应用沙箱的约束：内核没有 `/dev/ntsync`，app seccomp 直接 `SIGSYS` 杀掉 `futex_waitv`（449）、`set_robust_list` 和 `io_uring`，Bionic 也没有 `shm_open`、`pthread_mutexattr_setrobust` 与 `pthread_mutex_consistent`。

对比三条社区路线后，**选定方案 C（原生 Proton 11 fsync + 双 `memfd_create` + 净室无锁位图多路等待表）**：

| 路线 | 结论 | 核心理由 |
|---|---|---|
| 方案 A：复活并移植经典 `esync` 到 Proton 11 | 淘汰 | 需复活维护 ~1,300 行 Valve 已删除代码，跨 `inproc_sync`/`sync.c`/`protocol.def` rebase 成本高；每同步对象耗 1 个 `eventfd`（Y700 `RLIMIT_NOFILE=32768` 隐雷），且每次无竞争操作也要进内核 `read`/`write` |
| 方案 B：GameNative `ntsync-android`（Rust / LGPL-3.0） | 淘汰 | 不仅有 LGPL-3.0 嵌入风险，还有纯技术硬伤：AOSP Bionic 没有 `pthread_mutexattr_setrobust`/`pthread_mutex_consistent`，其 `dlsym` 静默退化为空函数导致全局 region lock 无崩溃恢复能力，Wine 自身发 `SIGQUIT`/`SIGKILL` 持锁即全前缀永久死锁；其 shm 落磁盘文件 `$TMPDIR/ntsync_userspace.v10.shm` 导致死锁持久化且触发 f2fs 写回；其 `WAIT_ALL` 本身也非原子；对象上限 16,384 反而更低 |
| **方案 C：原生 Proton 11 fsync + 双 `memfd` + 净室等待表（D16）** | **采纳** | 直接复用树里已有的上游 `server/fsync.c` + `dlls/ntdll/unix/fsync.c`，净室纯 C（LGPL-2.1）约 300 行，`server/protocol.def` 与 `server/inproc_sync.c` **0 改动**；0 跨进程互斥锁（杀线程/杀进程绝不死锁）、0 `eventfd`（每进程固定 2 个 `memfd`）、无竞争 0 系统调用 CAS、单对象等待直走标准 `FUTEX_WAIT_BITSET`；保留上游 `/dev/ntsync` 优先探测顺序，未来 Android 17+ 提供 `/dev/ntsync` 可零改动平滑升级 |

**落地关键不变量**（代码：`include/wine/fsync_wtab.h`、`server/fsync.{h,c}`、`server/thread.c`、`dlls/ntdll/unix/{fsync.h,fsync.c,server.c,thread.c,sync.c}`）：

- **绝不触发 `SIGSYS`**：屏蔽 Android 上对 `__NR_futex_waitv` 的探测；等待端固定用 `FUTEX_WAIT_BITSET | FUTEX_BITSET_MATCH_ANY`（不加 `FUTEX_PRIVATE_FLAG`，仅在 `CLOCK_REALTIME` 绝对超时时加 `FUTEX_CLOCK_REALTIME`）。
- **双 `memfd_create(MFD_CLOEXEC)` + `SCM_RIGHTS`**：`wineserver` 创建状态区与等待表两个 `memfd`，经 `init_first_thread` 用两个不同 token 传给子进程，`shm_cleanup` 只 `close` 不 `unlink`。
- **640 KiB 无锁位图等待表与 ARM64 Dekker 内存序**：`2048` 槽 × `2048` 桶（`idx & 2047`），栈上 `dummy_futex` 禁止入表；等待者先 `load_acquire(seq0)` → 各去重桶 `fetch_or(SEQ_CST)` → `thread_fence(SEQ_CST)` → 复核所有目标值 → `FUTEX_WAIT_BITSET`；唤醒者在全部 9 处 wake 点（含 `wait_all` 回滚 3 处）执行写状态 → `FUTEX_WAKE` 原字 → `thread_fence(SEQ_CST)` → 扫桶递增槽序号并唤醒。
- **双路径无 ABA 回收**：每线程懒分配 1 槽（`owner = (win_pid<<32 | tid)`），禁止第三方抢占活槽；线程正常退出或 `TerminateThread`（`SIGQUIT`）在 `pthread_exit_wrapper` 清位释放，强杀进程（`SIGKILL`/`ExitProcess`）由 `wineserver` 在 `process_destroy` 按 `pid` 扫清全部桶并归零；槽满或重入安全退化为 1 ms 限时轮询。
- **已知差异**：多对象 `PulseEvent` 在用户态等待表下错过 pulse 的概率略高于内核 `futex_waitv`（与桌面 fsync 同级）。实测验收（Y700 FFXIV `wineserver` CPU `42.8% → 0.0%–3.8%`、分数 `+104.5%`，64 线程跨进程压测零失败）见 TRACKING。

### 3.7 输入与手柄（D17：`winebus/bus_android.c` + `ClipCursor` 相对鼠标，2026-11-29 已落地）

淘汰两条社区路线：① GameNative 假 SDL2（仅限 Xbox 布局、按游戏 hack 多、同步震动卡游戏线程）；② WinNative / DroidDeck `LD_PRELOAD libfakeinput.so`（伪造 `/dev/input`、传输竞态与死锁多）。

**采纳方案**：

- **手柄通道（`include/wine/android_gamepad.h`、`dlls/wineandroid.drv/gamepad_host.c`、`dlls/winebus.sys/bus_android.c`、`SessionGamepad.kt`）**：
  - 复用 `WINE_ANDROID_SOCKET` 新增 `IOCTL_GAMEPAD_CONNECT`，宿主为 `winedevice.exe` 里的 `winebus.sys` 建一对 `SOCK_SEQPACKET` 控制信道（继承已有的 `SO_PEERCRED` 鉴权；无宿主如 `wineboot --init` 时安静退回 `STATUS_NOT_SUPPORTED`）。
  - 宿主为每个物理/虚拟手柄分配 1 页 `memfd`（单写者 ARM64 release/acquire seqlock 快照）+ `eventfd`，经 `SCM_RIGHTS` 发给 `bus_android.c`；`bus_android.c` 只读 `mmap` 并用 `poll()` 监听控制信道与所有手柄 `eventfd`，零 `libandroid.so` 依赖。
  - `desc.is_gamepad = TRUE` + `hid_device_add_gamepad` + `hid_device_add_haptics`，一次同时打通 XInput（含 Y 轴向上 `+32767` 约定与 D-pad hatswitch）与 DirectInput 8。
  - 震动反向通路：`bus_android.c` 用 `MSG_DONTWAIT` 发 16 字节 `ANDROID_GP_MSG_RUMBLE`（队列满直接丢弃，绝不阻塞游戏线程），宿主在主线程合并防抖后走 API 31+ `VibratorManager`（支持双马达并行）/ API 30 `Vibrator`。
  - 虚拟手柄与调试注入共享完全相同的 `memfd`+`eventfd` 通道；二期 USB DS4/DualSense 透传可复用控制信道直通 `raw_device_vtbl`。
- **相对鼠标与指针捕获（`dlls/wineandroid.drv/window.c`、`WindowTree.kt`、`SessionActivity.kt`）**：
  - 沿用 Wine 自有 LGPL `winewayland.drv` 规则：`ANDROID_SetCursor` 检测 `NULL` 光标或全透明位图判定光标隐藏，`ANDROID_ClipCursor` 判定限域，两者同时成立即经 `IOCTL_SET_POINTER_CAPTURE` 通知宿主（客户端断开时宿主自动释放捕获）。
  - 宿主仅在前台、有焦点且无覆盖菜单时调用 `View.requestPointerCapture()`，`WineView.onCapturedPointerEvent` 用子像素累加器将相对位移经 `wine_relative_motion_event` 发给 Wine（不带 `MOUSEEVENTF_ABSOLUTE`），由 `win32u`/`wineserver` 自动生成 `WM_INPUT`（`RIM_TYPEMOUSE` / `MOUSE_MOVE_RELATIVE`）。

### 3.8 `amphora-core` 边界与切片（D20，2026-12-17 拍板）

结论：共享控制面现在就抽，放本仓库 `core/`；Rust 只做纯逻辑与本地文件事务，I/O 调度、网络、UI 全留在各端原生。

- **为什么现在抽**：Android 与 macOS 同步推进，runtime manifest、Ed25519 验签、OTA 通道、设置、`WineRegistry`、`GameBackup` 必须在两宿主间只有一份真相（旧 `amphora-mac` 原型已在 `amphora-engine` `57dd4db` 删除，改由本仓 `macos/` `AmphoraKit` 消费 `core/`）。
- **线程与 I/O 模型**：Rust 内不放 tokio、不放 HTTP/TLS、不碰网络；进程内无全局可变状态，对外是同步函数，宿主自己放后台线程调。并发传输调度、断点续传记账、重试策略与纯 Rust 零 C 依赖解码（AES/LZMA/zstd/SHA/zip/tar/`.7z`）已随 Stage T 与 `bdb3203` 收进 `core/`，宿主只留专用工作线程上的 `ByteFetcher` 与 `PluginWorkRunner` 同步回调（不阻塞 UI 线程或 Swift 协作线程池）。
- **短请求编排用 Sans-I/O 状态机**：OTA 检查、TTL 退避、验签、过期校验（新鲜检查与未激活缓存强制 `now < expiresAt`，已激活运行时离线启动不因过期失效）、防降级由 Rust 暴露 `begin_check` / `advance_check` 一类接口，宿主把 `now` 与 HTTP 响应喂进去，Rust 返回「发这个请求 / 结束」。**不用同步 HTTP 回调**：Swift 协作线程池里阻塞回调会死锁，Kotlin 取消打不断 JNA 阻塞调用。
- **大包下载交接用持久化 `DownloadTicket`**：绑定产物内容（`sha256` + `size` + `target` + `channelSeq` + 已验签信封快照），不绑 URL / 临时路径，使 CDN 镜像、FTL 预置、侧载、正式 OTA 走同一套验签提交；debug 候选包用 debug 专属公钥，不开免签后门。顺带根治「下载 A 途中刷到清单 B，提交时把 B 写成 active 而磁盘是 A」的竞态。
- **提交**：Rust 同步做流式哈希校验 + 防穿越解压（Android 零符号链接；macOS 仅在常规文件全部落盘后创建经词法校验的相对根内符号链接）+ 原子切换 + 保留 N-1 回滚槽位 + 启动 `recover()` 清理中断残留；进度回调与取消标志可安全回滚。
- **持久化**：第一刀不引数据库。「所有状态塞进单个 `state.json`」已否决（爆炸半径大、锁竞争，且 Java `FileChannel.lock` 与 Rust `flock` 不互斥）；「按领域拆小 JSON + 单写者」还是 `rusqlite`，留到做游戏库 / 设置 / Ticket / 槽位联动事务那一刀，结合实测 AAR 体积再定。
- **跨端约束三道锁**：① API 形状把编排收进 Rust，宿主只当哑管道；② 跨端 Golden Fixture + Android/macOS 双宿主验收；③ 单向依赖红线——宿主禁止直接读写 core 数据目录、禁止自己解析 recipe / `.reg` / 备份 ZIP、禁止第二份 Ed25519 或设置合并实现，后续用 lint 机械拦截。
- **切片**（2026-12-17 双评审 + 2026-12-19 Fable 深度评审收敛，2026-12-20 进度回写，执行清单见 [`21`](21-AUDIT-AND-PENDING-TRACKER.md)）：**S0**（已完成）→ **S1** 统一无 `format` target manifest + `/v1/runtime/<target>/p<N>` + Sans-I/O OTA + `DownloadTicket` + 双宿主接线（已完成）→ **S2** `SettingsCatalog` 54 项 + D15 + Fixes 签名通道（已完成）→ **Stage T** 并发传输调度与纯 Rust 5 段编解码（已完成）→ **Stage P & E1 无账号 `.apkg` 闭环** `wasmi 2.0.6` 零导入沙箱插件运行时 + `itch.wasm` + `RunTransferJob`/`PluginWorkRunner` + 纯 Rust `.7z` + `.apkg` 验签安装 + `CAP_LAUNCH_PREPARE` + Android `:plugin-host` 双传输（AIDL + Wasm）与 `WasmDownloadService` FGS + macOS `amphora-cli` 接线（已完成，Y700 实机 120 Hz Vulkan 启动与 20× 强杀一致性通过；账号态在线流与 Wasm 认证 UI 留待下一主线拍板）→ **S3+** `WineRegistry`、`GameBackup` v2、规范化启动意图（core 只产出跨端共享的 `ResolvedLaunch`）。
- **绑定（S0 定案，2026-12-18）**：UniFFI 0.33 + JNA 5.19.1。kotlin-jni 落选：Rust 线程回调在 Android 上 `FindClass` 找不到应用类直接崩（`mozilla/uniffi-rs#3116`），且胶水写死在顶层 `uniffi` 包，嵌入 SDK 会与宿主里的其他 UniFFI 库撞类。BoltFFI 落选：Swift 6 模式编译失败（`boltffi#1066`，0.33.0 仍在），打包时用自己的链接命令重链我们的 `.so`（16 KB、导出、strip 都要经它的配置），项目仍在密集修生命周期类 bug。JNA 的代价是约 +390 KB 与 4 行 R8 规则。约束：**回调只在调用线程发出**，Rust 不自起线程回调宿主——既是 Sans-I/O 模型本身，也保住日后在同一套宏上换 kotlin-jni（上游修好 #3116 并可配包名）而 Rust / Swift 不动的路。复评时点：kotlin-jni 修稳时、S2 开工前。
- **Android 打包**：生成的 Kotlin 不满足 `-Xexplicit-api=strict`，所以绑定 + `libamphora_core.so` 单独成模块 `:core`（目录 `core/android`，Maven `amphora-core`），`:sdk` 以 `implementation` 依赖，不进 SDK 公开 API；`hostNative` 配置把宿主机构建的库与桌面 JNA 交给任意模块的 JVM 单测，单测调的是真 Rust。
- **macOS 推进门槛**：开发期沿用 `amfi-allow` 与正式内层 `.app` 布局，等 `AmphoraKit` CLI 稳跑真实游戏后再铺开 SwiftUI，公开发布前再开通付费 Apple 账号完成正式签名公证。

## 4. 背景事实（来自 Cursor 对话 `87e95aeb` 和 dsh 第 1 轮）

- **市场**：重的有 DroidDeck（真 Steam 客户端 + proot + gamescope，约 3 GB，Adreno 730+）；中等的有 GameNative（Steam/Epic/GOG 游戏库、云存档、Bionic arm64ec Proton）；轻的有 Winlator、WinNative、GameHub、盖世。Valve 的 Steam Frame 走的就是 Proton + FEX。结论：做给玩家的 App 很难打出差异化；有价值的方向是学习，以及可复现、和 Proton 对齐的 SDK 或引擎。
- **"贴近 SteamOS"分三层**：直接用 Valve 的二进制（不做，需要 glibc 和合成器）；照 Proton 源码构建（做）；照搬机制（最有价值，做：按游戏缓存、Fossilize、FEX 磁盘缓存、`SteamGameId`、媒体解码器、Turnip GPL）。
- **旧仓库和 Proton 的差距**：Wine 基线落后约 4 个月；缺 Wine Mono/Gecko；GStreamer 只有 base；`SteamGameId=0` 写死，47 个文件里 68 处按游戏的修复没有生效；`DXVK_STATE_CACHE_PATH` 在 DXVK 3.x 已失效。
- **着色器缓存**：DXVK 在 Steam 上的分桶不看 GPU 厂商，vkd3d 按厂商分；gplasync 会让 Turnip 上的 GPL 用不上，所以 Turnip 上用 `DXVK_ASYNC=0`。
- **Fallout Shelter 实测**（Y700 上的 DroidDeck）：本地 200 条管线里有 68% 命中 Steam 共享缓存，但 Steam 下载的 2661 条里只有约 5% 这台机器用得上；DroidDeck 拦掉了 `d3ddriverquery64.exe`，所以 Steam 下载的是错误的通用分桶。
- **许可**：如果走"给别人嵌入"的路线，不能移植 DroidDeck 的 GPL-3 代码。

## 5. 下一步（按顺序）

1. **里程碑 1 已完成**（进度见 [`../TRACKING.md`](../TRACKING.md)）：出画、写时复制、桌面尺寸、DPI 设置（非 100% 时任务栏不跟着变，见 TRACKING）、薄前缀（2026-11-15，落地时的两处改动见 §3.3 末尾）。Wine 分支已推到 `amphora-dev/proton-wine`（历史快照，现为 `amphora-build/proton-wine`），构建已在 amphora-engine 的 CI 上（2026-11-08）。
2. **设置清单**：按 [`13`](13-SETTINGS-CATALOG.md) 的结构定稿，先把"默认值来自 Recipe、四层覆盖（D15）"的数据模型落进 SDK。数据模型和四层解析已在 `:sdk`（`SettingsCatalog`，2026-11-12）；App 也已提前改成只用 SDK 公开 API 的壳（§2.3 第 4 步的 App 部分），SDK 接口还没定型。
3. **M2：FEX**（进度见 TRACKING）：64 位和 32 位 x86 已在 Y700 上跑通（2026-11-15）；FEX 用 Proton tag 里钉的提交（`1c4f04b`，FEX-2610-101），正式 runtime 由 CI 发布（`…-fex-1c4f04b`），在设备上从 Release 下载安装后两个都通过。中间（2026-11-15 到 11-22）用过 FEX-2611.1 加一个上游修复：那是预防性的升级，没有设备上测到的问题作依据，tag 的版本当时就是通过的，所以改了回来。**规则：组件的版本跟 tag；要偏离（更新的版本、额外的上游修复），得先在设备上测到它修的问题，并把这个问题记进 TRACKING。**这样出了问题才能直接和 Steam 上的表现对照。FEX 磁盘缓存默认开，按 FEX 构建分目录，旧构建的由 FEX 自己清掉。M2 完成。
4. **M3：图形栈**（进度见 TRACKING）：Wine 带 Vulkan、交换链、Turnip、DXVK、vkd3d-proton、帧率设置都已在 Y700 上跑通，runtime 由 CI 发布（2026-11-22，§3.1 末尾两段"落地"）；后续在 `m3.7`–`m3.11` 又陆续补齐了 720p UBWC 硬件直扫、性能 HUD、OpenGL（Zink）与 `VK_KHR_present_wait{,2}`。仍未做的：DXVK 和 vkd3d-proton 的 ARM64X 构建（要 Valve 的 llvm-mingw）、`setFrameTimeline` 与电流测量，见 TRACKING。
5. **M3.3–M3.9：音频、TLS/DNS/字体、前台保活、Android fsync、P0/P1 修复、输入/手柄、UBWC 直扫与产品化（已完成，2026-11-29–30）**：原生 `wineaaudio.drv` + `SessionAudio`、GnuTLS 3.8.11 + Conscrypt CA、原生 Android `dnsapi.so` + 宿主 `SessionNetwork` 实时 `resolv.conf` + `nsiproxy` `/proc/net/route` 回退（零 `libandroid.so`）、静态 TrueType CJK TTC（对齐微软雅黑纵向度量）、每游戏着色器缓存、多级目录 `D:`、前台服务 `SessionService`、H6 平台库碰撞检查、D16 Android fsync、COW `MoveFileEx(REPLACE_EXISTING)`、4 项 P0 与 3 项 P1 Wine 修复、D17 原生手柄与 `ANDROID_ClipCursor` 相对鼠标、高通 UBWC 硬件旋转直扫（修复 720p HWC `CLIENT` 退化）、FEX 安装器自动关 `X87ReducedPrecision`、`ndis` `getifaddrs()` 回退、分层透明点击穿透、以及 `dxvk.conf`/性能 HUD/触控板/虚拟手柄/双语 AAR 均已落地。
6. **下一步（按证据驱动推进）**：
   - **P0 OpenGL（Zink）+ DirectDraw / D3D1–7（`2026.11-m3.10` 发布，已于 Y700 Turnip `2026.12-m3.22` 41/41 复测闭环）**：`amphora-engine` `5a3dbe4`（CI `46654581150`）已发布 `amphora-wine-11.0-4ceb8b9e7f42-fex-1c4f04b-gfx-d22d5684`（Mesa 26.3.1 ARM64EC + i386 PE `opengl32.dll` + `libgallium_wgl.dll`，优先 `R8G8B8{X,A}8_UNORM` 匹配 Android AHB 交换链，零 `libandroid.so`、零 `proton-wine` 补丁）；`recipe.json` 已升至 `2026.11-m3.10` 并加入 `"opengl"` 组件，放开 `gl.*` 与 `wined3d` 选项。2026-12-05 Y700（Adreno 830 / Turnip / `m3.22`）`smoke.sh full` **41/41 全绿**（`aio64-gl` 6,398 / `aio64-dx7` 5,118 / `aio32-gl` 5,662 / `aio32-dx7` 4,541 fps），且 `d3d.ddraw` 已定稿删除（WineD3D→Zink 统一覆盖）。
   - **P1 帧同步、媒体与辅助库**：
     - **`VK_KHR_present_id{,2}` + `VK_KHR_present_wait{,2}`（`2026.11-m3.11` 已完成，2026-12-01）**：宿主 `present.c` 在 `OnComplete` 经 `ASurfaceTransactionStats_getPresentFenceFd`（API 29）回传 `PRESENT_COMPLETE` + 展示 fence，`vulkan.c` 用 leader-follower `cond` + `eventfd` 消除并发等待竞态并在 `IMMEDIATE`/`unlimited` 下按 GPU render fence 立即完成保住不限帧跑分；消除 `vkd3d-proton` 延迟警告（日志已启用 `Ensure maximum latency of 3 frames with KHR_present_wait.`），零 `libandroid.so`、零 `win32u`/`winevulkan`/`:sdk` 改动。剩余 **`ASurfaceTransaction_setDesiredPresentTime` / `setFrameTimeline` + 电流实测**。
     - **`wine.windowsVersion`（已完成，2026-12-01）**：无界面 `winecfg.exe /v <ver>` + `<prefix>/.amphora/winver` 标记已落地并经云端验收。
     - **`winegstreamer` + `winedmo` 媒体解码（`2026.11-m3.12` 已完成，2026-12-02）**：`amphora-engine` 新增 `libs/media.bst`（Bionic GLib 2.82.4 静态链 `libiconv`/`libffi`/`pcre2`/`proxy-libintl` + 复用 NDK `libz.so`、共享 LGPL FFmpeg 7.1.1 含 ARM64 NEON 与静态 `dav1d`、GStreamer 1.26.1 `core/base/good/bad/ugly(asfdemux)/libav`，精简为 24 个 `.so` + 28 个插件，全 16 KB 页对齐并通过 H6 平台库碰撞门禁）；`proton-wine` `222564058ef4` 适配 Android 跳过 X11/EGL `GstGL`、按 `MEDIACONV_*` 门控 `media_converter_init()` 防抢占 `avdec_wmav*` 并兼容 FFmpeg 7 `winedmo`；`:sdk` 新增 `MediaInfo` / `Component.Media` 并自动注入 `GST_PLUGIN_SYSTEM_PATH_1_0` 与 `WINE_GST_REGISTRY_DIR`。`mediatest64/32`（MP4 H.264+AAC、WMV2、MP3、`wmvcore` WMV2+WMAv2）均 18/18 PASS。`d3dcompiler_47` SM 5.1 resource array 缺口经核实源于 Wine 内置 `vkd3d 1.18`（上游 Wine master 的 `vkd3d 2.2` 亦未实现），沿用 `wine.dllOverrides` 逃生口；`d3d.ddraw` 已于 2026-12-05 定稿删除：WineD3D→Zink 覆盖 DX1–7，不打包替代 wrapper（13 §4）。
   - **P2 演进与 SDK 定型**：
     - **Proton Experimental 新 tag rebase（`2026.12-m3.13` 已完成，2026-12-02）**：从 `experimental-11.0-20261027b` 升级至 `experimental-11.0-20261123b`（Wine `7b3ceaf8644b` → `4c5e47d409a8` +98 提交、FEX `1c4f04b` → `727948a` / `FEX-2611-79` +154 提交、DXVK `a78a467` → `9e57fa0` / `v3.1.1-240` +143 提交、vkd3d-proton `cae2e00` → `30b0eb9` / `v3.1-90` +97 提交）；88 个 Android 补丁零冲突 rebase（其中 `alert_fd` 已入上游自动丢弃，剩 87 个干净提交），证明补丁栈低维护成本；同步为 `amphora-engine` 接入按需自动开机的 22 核 GCP Spot 自建 runner（仅 `main` 大构建自动启用，编完回写 GitHub 热缓存并 15 分钟空闲关机，Spot 缺货自动回退 `ubuntu-24.04`，`pull_request` 锁定托管 runner）。
     - **M5 着色器与 FEX 缓存架构（`2026.12-m3.20` 已完成，2026-12-04）**：
       - **Mesa 磁盘缓存选型**：默认启用 `MESA_DISK_CACHE_DATABASE=1`（50 分片有界数据库），替代默认 256 子目录碎片并自动清理旧 `mesa_shader_cache/`。不选 `MESA_DISK_CACHE_SINGLE_FILE=1`：实查 Mesa 实现该模式不执行 `MESA_SHADER_CACHE_MAX_SIZE` 淘汰，长期使用会无限膨胀；而 Mesa-DB 既紧凑又保留容量淘汰，且可直接被 `fossilize-replay` 离线预热。
       - **为何跨机共享必须走 Fossilize 而非 Mesa FOZ / DXVK 缓存**：FTL 云真机 Step 0 实证，Y700（Adreno 830）的只读 Mesa FOZ 与 `.dxvk.bin` 仅在同代 S25 Ultra（Adreno 830）100% 命中（`566,143 B → 16 B`），在跨代 S24（Adreno 750）上 Mesa FOZ 0% 命中（全量重编 `565,580 B`）且 `.dxvk.bin` 翻倍至 `921 KB`（机器码强绑定 GPU 代际与驱动构建）。因此跨机预热必须交换 GPU 无关的 Fossilize `.foz`（SPIR-V + 管线描述），再由目标机启动前用本机 Turnip 离线重放。
       - **无 Loader Fossilize 录制与 Android 多进程重放**：`wineandroid.drv/vulkan.c` 保持零 Khronos Loader 与零 `libandroid.so`，在 `WINE_ANDROID_VULKAN_LAYER` + `FOSSILIZE_DUMP_PATH` 同时存在时直接在 Turnip HAL 之上串联 `libVkLayer_fossilize.so`（独立 dispatch key，避免 Turnip `ICD_LOADER_MAGIC` 碰撞）；`amphora-engine` 以 16 KB 对齐构建 `fossilize-replay`，用 `SYS_memfd_create` 替代 Bionic 缺失的 `shm_open`（含控制块与 `export_metadata_to_os_handle`）、通过 `WINE_ANDROID_VULKAN_HAL` 直连 Turnip、`FOSSILIZE_REPLAY_SELF` 经 `/system/bin/linker64` 拉起多进程容错重放（隔离单条驱动异常管线，非致命不阻塞启动）。`:sdk` `FossilizeReplayer` 通过 `driver.stamp` / `pool.stamp` 仅在驱动/runtime 升级或 `pool/*.foz` 变更时触发预热，常规二次启动 0 ms 跳过；实测单份 Y700 1.1 MB `.foz` 在 Y700（A830，803 ms）、S24（A750，1,105 ms）、Tab S8 Ultra（A730，1,517 ms）三代不同 GPU 均达成 **0 B 实跑新增编译（100% 命中）**。
       - **云端众包共享池（`amphora-build/amphora-cache`，原 `amphora-dev/amphora-cache` 已冻结）**：采用 Cloudflare Worker（`https://cache.amphora.build`，原 `amphora-cache.512.pub` 为历史快照）+ R2（免费 10 GB / 出口流量永久 $0）+ GitHub Actions 定时跑 Valve `fossilize-merge-db` 合并去重；按 `(exeSha256, dxvk/vkd3d 大版本)` 分池，不按手机型号或 Turnip 版本分池。客户端经 `cache.shaderCloud`（`sync` / `download` / `off`，安全默认 `download`）可随时彻底关闭远程同步（零网络请求）；2026-12-05 起池清单经离线 Ed25519 签名（`keyId=amphora-cache-2026-12`，线上 14 个签名池）、`:sdk` 验签后才落盘，计费网络下限 4 MiB；后续 M6 接入 Steam 登录后，可将 Steam 官方 `Shader.GetBucketManifest` 下发的 `.foz` 并行落入同一 `fossilize/pool/` 目录。
       - **FEX 缓存路线**：实测 FEX DiskCache 单游戏 50–321 MiB 且强绑定 CPU/SoC 微架构与 FEX 构建哈希，社区（如 GameNative PR `#2416`）已证实云端分发预编 FEX 二进制缓存体积过大且跨芯片失效率高，故**不做 FEX 云端预编缓存**。本阶段通过 `FEX_DISKCACHEPATH=Z:\...\cache\amphora\games\<id>\fex-emu\`（末尾反斜杠必填）归口至每游戏缓存目录并自动迁移旧 `userdata` 缓存，让清缓存可回收空间；后续若需加速冷启动，再对齐 Steam/FEX 路线引入轻量 Code Maps + 本机 `FEXOfflineCompiler` 离线编译。
      - **M4 SDK 公开 API 审计**（评估 `:sdk` 与会话 UI 边界）→ **M6 轻量 Steam 接口**（调研见 [`15-STEAM-INTEGRATION-RESEARCH.md`](15-STEAM-INTEGRATION-RESEARCH.md)、协议见 [`17-PLUGIN-ARCHITECTURE.md`](17-PLUGIN-ARCHITECTURE.md)）；ARM64X 工具链按需再做。
      - **`2026.12-m3.25`–`m3.26` 底座收口与性能/温控定型（2026-12-10 ~ 12-11 已完成）**：
        - **底座补齐**：`proton-wine` 整理为 28 个四层提交并补齐 Android `TZ` 直查注册表、`WINE_ANDROID_DISPLAY_HZ` + 虚拟桌面刷新率透传、双向 UTF-16 `memfd` 剪贴板、`--with-inotify`；`:sdk` 收口公共 `SignedChannelStore`、`RedistManager` 落盘保留与官方 `d3dcompiler_47` CAB、新建目录内核 `FS_CASEFOLD_FL`、切后台 1.5 s `SIGSTOP`/`SIGCONT` 低功耗挂起（`wine.backgroundPause`）及 `WINE_CPU_TOPOLOGY`（`wine.cpuTopology`）。
        - **性能与热控结论（为何用 `GameManager` + 热控取代 ADPF）**：实核 AOSP `PerformanceHintManager` 严格校验同 TGID，`:wine` 宿主进程无法把子进程 `game.exe` 渲染线程纳入 HintSession，且上报含 VSync 睡眠的帧间隔会误导降频/拉频；同时按 H6 禁止 `game.exe` 加载 `libandroid.so`。因此移除 `SessionAdpf`，定型为 UID 级 `SessionPerformance`（Android 13+ `GameManager.setGameState` Loading/Playing/Paused + `PowerManager` 热状态/裕度监听 + HUD 仅在 `MODERATE`/`SEVERE+` 显示 `WARM`/`THROTTLE` + `GAME_MODE_BATTERY` D15 Layer-1 软化至 60 FPS / 2 编译线程），并补齐 `VKD3D_FRAME_RATE` 与 `VKD3D_SWAPCHAIN_LATENCY_FRAMES` 实现 DXVK/vkd3d-proton 双端帧步调对齐。
        - **已实证证伪项（避免误踩坑）**：① **不用 `dxvk-gplasync`**：Y700 Turnip 26.3.1 日志实证完整启用原生 GPL 与 `present_wait`，`gplasync` 会绕过 GPL 并跳过绘制；② **严禁按 `steam_frame_compatibility.configuration.tso_enable == "0"` 关闭 FEX TSO**：抽样 13 款实时 Steam AppInfo（含 Cyberpunk 2077、Elden Ring、Witcher 3）证实该字段全量默认 `"0"`，意为“未强制勾选”而非“已验证可关 TSO”；③ **不自研端侧 AI 实时翻译 / 超分（2026-12-12 复核定论）**：否决端侧 2B–3B VLM 实时画面翻译、自训 ArtCNN 与通用 Present SGSR v2（显存/算力/延迟与游戏抢资源且画质不可控）；游戏自带 FSR 2/3 直接可用，汉化优先走基于 `LocalGameFingerprint` 的离线汉化包，若日后评估轻量后处理超分（SGSR v1 / FSR1 / CAS）须先跑 2 周可证伪 benchmark。
      - **下一阶段路线（Phase 3 & 积压，2026-12-11 起按步推进）**：
        1. **Phase 3-A/B/C（Steam 生态元数据与智能操控）**：以只追加方式扩展 `SourceGame.aidl`（兼容评级 `compatTier` / 说明 `compatNote` / 手柄支持 `controllerSupport` / 绝对鼠标提示），在 `depotcore` 与独立外部 Steam 插件解析 `common.steam_frame_compatibility`（`category` + `tests` 含 ARM64 反作弊）与 `common.controller_support` / `extended.absolutemousecoordinates`，在 `:app` 展示 ARM64 兼容性徽标并按元数据决定开箱默认触屏/手柄提示；
        2. **Steam Cloud 云存档闭环（`ufs.savefiles`）**：基于 `17 §6.3` 无状态 `CLOUD_SYNC` 契约，打通 PC ↔ 平板存档同步与冲突二选一；
        3. **热门商业 Steam 游戏真机硬测**：10–20 款商业游戏 Y700 全链路实测，驱动下一批真机规则与 `.foz` 云池；
        4. **审计 Batch 4（P2）与 N3 零落盘**：Kotlin 侧 Batch 4 P2 已于 2026-12-14 全量收口（`amphora` `09d2090`、`depotcore` `211ac25`），仅余 `N3`（`auth.bin` PFD/memfd 零落盘迁移）及 4 项低危 Wine C 侧 P2（随下次 runtime 窗口评估）。
    - **明确不抄的社区反模式**：`LD_PRELOAD` 伪造 `/dev/input` 或 `sysvshm`；全局塞 `TU_DEBUG=noconform,sysmem` / `DXVK_ASYNC=1` / 全局谎报 D3D12 `12_2`（已改为 `recipe.json` 按游戏修正 GravityMark）；写死 `8.8.4.4` DNS；DLL 内按 `.exe` 名硬编码游戏 hack；在 Wine 进程里 `dlopen(libandroid.so)`；对全部 PE 映像强制 `force_anon=TRUE`（保留现有仅 `execmod` 被拒才搬匿名页的做法）；凭 `tso_enable="0"` 盲关 FEX 软件 TSO；盲目套用跨进程失效的 ADPF HintSession。

## 6. 注意事项

- Y700 上装着 DroidDeck（`com.droiddeck.launcher`），只用来对照实验；调试开关用完要关掉。
- 本次从 Y700 拉下的 Proton 原包在本机 `/tmp/pexp/`（Experimental）、`/tmp/pexp-dl/{stable,ddp}/`，解包在 `/tmp/pexp-x/`；不入库。
