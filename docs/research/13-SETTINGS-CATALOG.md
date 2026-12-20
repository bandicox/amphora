# 13 · 设置目录（图形与兼容）

> 状态：已落地，代码里的数据是 `core/amphora-core/src/settings/catalog.rs`（跨端，54 项，S2 起）与 Android `sdk/src/main/kotlin/build/amphora/sdk/settings/Catalog*.kt`；本文最后一次逐项对表是 2026-12-11，与代码不一致时以代码为准。落实 [`12`](12-REWRITE-DESIGN.md) 的 D6：App 里要有详细的图形与兼容设置，每项有分组、说明、默认值和理由；默认配置保证开箱体验。
> 默认值以 12 的 D12（Proton Experimental tag）、D13（薄前缀）、D14（出画）、D16（Android fsync）为前提；覆盖层级已定（D15）。标"待验证"的默认值要在对应里程碑用数据定。

## 1. 原则

- **一项设置 = SDK 里的一条数据**（`SettingSpec`）。设置页、本文、启动时的生效逻辑都从它生成，三者不会对不上。
- 每条都写清楚：做什么（一句话）、选项、默认值、**为什么是这个默认值**、作用范围（全局 / 按游戏）、什么时候生效（下次启动 / 立即）、落到哪里（环境变量、`dxvk.conf`、注册表、FEX 配置）、怎么确认生效（HUD、日志）。
- **默认值来自 Recipe**。能按设备能力自动决定的，写进默认值本身（"自动：…"），不另加开关。
- **每个值都标来源**：配方默认 / 你的全局设置 / 本游戏内置修正（附原因）/ 你为本游戏设置。改过的项有标记，每项、每组、每个游戏都能一键恢复默认。
- **分三级**：基础（默认展开）、高级（折叠）、开发者（打开开发者模式才显示）。三级都写说明和理由，区别只是默认是否可见。
- **不做的选项也写出来**（§4），说明为什么不给选，免得用户以为漏了。

## 2. 覆盖层级（2026-11-08 已定，12 D15）

从低到高，后面的覆盖前面的：

1. **Recipe 默认**：随配方版本发布。
2. **用户全局**：设置页里改的。
3. **Recipe 按游戏修正**：我们维护的数据，按游戏身份匹配，每条带原因和出处。格式参照 Proton 脚本里的按 appid 表（`default_compat_config`、`fex_application_profiles`）。
4. **用户按游戏**：游戏详情页里改的。

按游戏修正放在用户全局之上，因为它更具体：比如某个游戏必须限 60 帧，否则物理出错，这条应该压过用户"全局不限帧"的偏好。界面上要明确提示"本游戏的内置修正覆盖了你的全局设置：原因 …"，用户仍可以在第 4 层再改回来。

**按游戏修正从哪来**：

| 来源 | 怎么匹配游戏 | 谁维护 | 生效方式 |
|---|---|---|---|
| DXVK 内置配置 | exe 名 | DXVK 上游 | 组件自带，不经我们的层级；用户在第 2、4 层设了同一项时以用户为准 |
| vkd3d-proton 内置配置 | exe 名 | vkd3d-proton 上游 | 同上 |
| Wine 里按游戏的修正 | `SteamGameId`（Steam AppID） | Valve | 需要知道 AppID；旧仓库写死 `SteamGameId=0`，全部失效 |
| Proton 启动脚本里的表（`default_compat_config`、`fex_application_profiles` 等） | Steam AppID | Valve | 换 Recipe 时从对应 tag 的脚本导入，挑出和 Android 有关的条目，进第 3 层 |
| 我们自己的条目 | exe 哈希或 AppID | 我们 | 测试中发现的 Android / Turnip / FEX 特有问题，进第 3 层，每条写原因和出处 |

**游戏身份**：不接 Steam，就没有 AppID，后面三种来源里按 AppID 的条目都用不上。所以游戏身份 = 本地 exe 哈希 + 可选的 Steam AppID。AppID 由我们维护的"exe 名 / 哈希 → AppID"小表自动匹配（只收测过的游戏），匹配不上时用户可以在游戏详情页手动填。填了 AppID 才设 `SteamGameId`。

每个游戏有一页**生效配置**：列出这次启动最终用到的环境变量、`dxvk.conf`、DLL 覆盖、FEX 配置，可以复制，用于反馈问题。

```kotlin
// SDK 里的形状（示意）
data class SettingSpec<T>(
    val id: String,                    // "display.frameRate"
    val group: Group, val level: Level, // 基础 / 高级 / 开发者
    val type: SettingType<T>,          // 枚举、开关、数值范围、列表
    val default: (DeviceCaps) -> T,    // 来自 Recipe，可按设备能力决定
    val scope: Scope,                  // 全局、按游戏、两者
    val mapping: Mapping,              // env / dxvk.conf / 注册表 / FEX 配置
    val doc: SettingDoc,               // 标题、说明、默认值理由、怎么确认
)
```

## 3. 目录

列说明：**范围**里"全 / 游"表示可在全局设、可按游戏设。**落到**是生效时写到哪里。

### 3.1 显示与帧率

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| 帧率 | 跟随屏幕 / 跟随游戏 / 不限 / 30、45、60、90、120 | 跟随屏幕（系统 `GAME_MODE_BATTERY` 下 Layer-1 默认软化至 60） | SurfaceFlinger 只锁存整帧，开不开垂直同步都不撕裂；跟随屏幕不会渲染看不到的帧，省电、少发热、节奏稳。"不限"只用于跑分，多出的帧会被丢掉；Android 13+ 系统切换至省电游戏模式时仅在未显式覆写（`ValueSource.Default`）时自动收敛到 60 档与 2 编译线程，严格遵守 D15 不覆盖用户设置 | 全 / 游 | `WINE_ANDROID_FRAME_RATE`（`screen` / `game` / `unlimited` / 数字）、`WINE_ANDROID_DISPLAY_HZ`（向游戏报告真实或目标刷新率）、`DXVK_FRAME_RATE` 与 `VKD3D_FRAME_RATE`（数字时同步下发 DXVK 与 vkd3d-proton 限帧器）；宿主按层 `setFrameRate`：数字时投这个数，否则投屏幕最高刷新率（且保持 ≥59 Hz 避开 LTPO 误降频） |
| 游戏看到的分辨率 | 1280×720 / 1600×900 / 1920×1080 / 1920×1200 / 按屏幕比例 / 自定义 | 1280×720 | 旧仓库的默认，7xx 到 8xx 性能跨度大，720p 是稳妥的起点；放大由 HWC 做，不花 GPU；性能有余的机器按游戏调高（含 16:10 平板常用 1920×1200）。M3 用实测帧率复核 | 全 / 游 | Wine 显示模式列表（`wineandroid.drv` 与虚拟桌面暴露标准分辨率列表与实时刷新率） |
| 缩放 | 等比（留黑边）/ 拉伸 / 整数倍 | 等比 | 不变形；缩放走层几何，HWC 完成 | 全 / 游 | 宿主层几何 |
| 性能浮层 | 关 / 迷你 / 帧率 / 详细 | 关 | 默认不遮挡画面。"迷你"/"帧率"由宿主按真实上屏帧计数（12 §3.1 的事务统计），所有 API 都有；"帧率"/"详细"另标最后上屏交换链的图形 API 与转译层（`DX11 · DXVK`、`DX12 · VKD3D-Proton`、`OpenGL · Zink`、`DDraw · WineD3D`、`Vulkan`；"详细"带版本号；由 `wineandroid.drv` 读 `VkApplicationInfo` 判定，同 MangoHud）；"详细"再加帧时间曲线、内存与温度，D3D9–11 另开 DXVK HUD；仅当系统热状态进入 `MODERATE` / `SEVERE+` 时在条/图浮层额外显示 `WARM` / `THROTTLE` 预警 | 全 / 游 | 宿主浮层（`SessionHudOverlay` + `SessionPerformance`）；`DXVK_HUD` |
| Windows 缩放（DPI） | 100% / 125% / 150%（高级） | 100%（96 DPI） | 游戏基本不看 DPI；非 96 时不少老程序界面错位。放大交给宿主缩放 | 全 / 游 | 注册表 `LogPixels` |

### 3.2 Direct3D（DXVK / vkd3d-proton）

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| D3D9 / 10 / 11 实现 | DXVK / WineD3D | DXVK | Proton 的默认；Vulkan 上最快。WineD3D 要经 OpenGL → Zink 两层，只作按游戏的退路 | 全 / 游 | DLL 覆盖（`d3d9`、`d3d10core`、`d3d11`、`dxgi`）；对应 Proton 的 `PROTON_USE_WINED3D` |
| D3D8 实现 | DXVK / WineD3D | DXVK | Proton 默认把 D3D8 交给 WineD3D（`dxvkd3d8` 修正才用 DXVK）；我们这里 WineD3D 要多走一层 Zink，Y700 Turnip 上 64/32 位 DX8 经 DXVK 已全部验证通过 | 全 / 游 | DLL 覆盖 `d3d8` |
| 着色器编译线程数（高级） | 4（均衡）/ 2（低温）/ 6 / 自动（DXVK 默认） | 4（均衡） | 在 8 核移动 SoC 上，DXVK 默认会开 9 个编译线程打满全部核心（FFXIV 冷缓存实测 696% CPU），引发温控降频并饿死渲染与音频线程；默认限 4 线程通过 `DXVK_CONFIG` 注入（不屏蔽游戏目录自带 `dxvk.conf`），显著降低 CPU 争抢与温升 | 全 / 游 | `DXVK_CONFIG`: `dxvk.numCompilerThreads` |
| 各向异性过滤 | 游戏决定 / 2× / 4× / 8× / 16× | 游戏决定 | 强制高倍数在移动 GPU 上吃带宽；需要时按游戏开 | 全 / 游 | `d3d9.samplerAnisotropy`、`d3d11.samplerAnisotropy` |
| 最大帧延迟（高级） | 自动 / 1 / 2 / 3 | 自动 | 由 DXVK / vkd3d-proton 按交换链与 `VK_KHR_present_wait` 决定；1 降低输入延迟但可能掉帧 | 游 | `dxgi.maxFrameLatency`、`d3d9.maxFrameLatency`、`VKD3D_SWAPCHAIN_LATENCY_FRAMES` |
| 向游戏报告的显卡（高级） | 真实（Qualcomm Adreno）/ AMD / NVIDIA | 真实 | 伪装成 NVIDIA 会让游戏走 NVAPI / DLSS 路径，伪装成 AMD 会走厂商专用路径；只给拒绝未知厂商的游戏按游戏伪装 | 游 | `dxgi.customVendorId` / `customDeviceId` |
| 报告的显存（高级） | 自动 / 2 / 4 / 6 / 8 GB | 自动 | Y700（14.80 GB RAM）实测 Turnip 26.3.1 上报 `Heap 0: 11.9 GiB`（GravityMark 读到 `11.10 GB`）并启用 `VK_EXT_memory_budget`，FFXIV 运行时 DXVK 动态追踪 Android 实时预算（约 5.0–5.4 GB）；默认「自动」安全可用，个别过度分配的游戏按游戏下调上限 | 游 | `dxgi.maxDeviceMemory`、`dxgi.maxSharedMemory` |
| D3D12 特性级别（高级） | 自动 / 11_0 / 12_0 / 12_1 / 12_2 | 自动（真的不设） | vkd3d-proton 按设备能力报告；个别游戏在高级别下出错时按游戏降（Proton 也这样做）。旧仓库的"自动"其实固定成 12_1（§6.2） | 游 | `VKD3D_FEATURE_LEVEL` |
| D3D12 着色器模型（高级） | 自动 / 6_0 … 6_9 | 自动 | 由 vkd3d-proton 按驱动能力决定；强制驱动不支持的版本，游戏可能起不来 | 游 | `VKD3D_SHADER_MODEL` |
| D3D12 光线追踪（高级） | 自动 / 关 / 强制 | 自动 | vkd3d-proton 自己判断驱动是否安全支持 DXR；强制会跳过它的检查 | 游 | `VKD3D_CONFIG`（`nodxr` / `dxr`） |

### 3.3 OpenGL

`gl.*` 依赖配方组件 `opengl`（`Component.OpenGl`，由 `2026.11-m3.10` 起 runtime 的 Mesa WGL / Zink `opengl32.dll` + `libgallium_wgl.dll` 提供，已解锁并同步开放 `d3d.d3d11` / `d3d.d3d8` 的 `WineD3D` 退路）：

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| OpenGL 实现 | Zink（只读） | Zink | 只支持 Adreno + Turnip，Zink 跑在 Turnip 上是唯一的硬件路径；SDK 同时设 `GALLIUM_DRIVER=zink` 与 `opengl32=n` | — | Mesa WGL（`opengl32`）|
| 旧版扩展字符串（高级） | 开 / 关 | 关 | 只给扩展字符串过长就崩溃的老游戏开（Proton 的 `oldglstr`） | 游 | `MESA_EXTENSION_MAX_YEAR=2003` |
| 报告的 GL 版本（高级） | 自动 / 手填 | 自动 | 只给检查版本号过严的游戏改 | 游 | `MESA_GL_VERSION_OVERRIDE` |

### 3.4 x86 翻译（FEX）

Valve 在 Proton ARM64 里给 FEX 的全局默认（Y700 上 Experimental 和 11.0 两个包的 `share/fex-emu/Config.json` 相同）：`TSOEnabled=1`、`VectorTSOEnabled=0`、`MemcpySetTSOEnabled=0`、`HalfBarrierTSOEnabled=1`、`X87ReducedPrecision=1`、`Multiblock=1`、`MaxInst=500`。Steam 只把 **TSO** 和 **Multiblock** 两项开放给用户按游戏改（`STEAM_COMPAT_FEX_CONFIG`），每个游戏的默认值来自 Steam 的 appinfo（`STEAM_FEX_TSOENABLED`、`STEAM_FEX_MULTIBLOCK`）。我们照这个分法：

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| x86 内存序模拟（TSO） | 开 / 关 | 开 | 和 Valve 一致。关掉更快，但多线程游戏可能随机崩溃或数据错乱；只对确认没问题的游戏关 | 全 / 游 | FEX `TSOEnabled` |
| 多块编译（Multiblock） | 开 / 关 | 开 | 和 Valve 一致。一次翻译更大的代码块，运行更快；个别游戏卡顿或出错时关 | 全 / 游 | FEX `Multiblock` |
| x87 降精度（高级） | 开 / 关 | 开 | 和 Valve 一致：80 位浮点改用 64 位算，快很多；安装程序（`*.tmp` / `setup*.exe` / `unins*.exe` / `*install*.exe`）由 runtime `share/fex-emu/Config.json` 的 `AppOverrides` 自动关闭（默认时不发 `FEX_*` 环境变量避免覆盖），其余依赖精确 x87 的程序可按游戏手动关 | 游 | FEX `X87ReducedPrecision` |
| 其余 TSO 细项（开发者） | — | 照 Valve | 只用于排查 | 游 | `VectorTSOEnabled`、`MemcpySetTSOEnabled`、`HalfBarrierTSOEnabled` |

FEX 代码缓存见 §3.7。按游戏的 FEX 修正用 FEX 自己的按应用配置格式（Proton 的 `FEX_APP_CONFIG` / `AppConfig`）。

### 3.5 Windows 环境（Wine）

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| 游戏身份（Steam AppID） | 自动 / 手填 / 无 | 自动：有 `steam_appid.txt` 就用 | 打开 Wine、DXVK、vkd3d-proton 里按 `SteamGameId` 的修正，以及我们的按游戏修正 | 游 | `SteamGameId`、`SteamAppId` |
| Windows 版本 | Windows 10 / 7 / XP | Windows 10 | 和 Proton 一致；老游戏个别需要 XP / 7。会话准备前缀时对比 `<prefix>/.amphora/winver` 标记，仅在版本变化或重建后无界面执行 `winecfg.exe /v <ver>` + `wineserver -w`，默认不变时零开销 | 游 | 前缀注册表（`winecfg /v` + `.amphora/winver`） |
| Windows 语言（区域） | 自动 / 日语 / 简体中文 / 繁体中文 / 英语 | 自动：跟随系统语言，不在列表里的用英语 | 决定老游戏 ANSI 文本的代码页和字体替换，日文、中文老游戏乱码多半是它。Android 上 Wine 的 `ntdll/unix/env.c` 直接读 `LC_ALL` / `LANG`（绕过 Bionic `setlocale` 恒返 `C.UTF-8`），Wine 启动时自动据此更新 PEB 代码页、注册表和字体链接，SDK 不写注册表 | 全 / 游 | `LC_ALL`、`LANG` |
| 同步方式（高级） | 自动 / wineserver | 自动 | 自动开启原生 Proton 11 Android fsync（`memfd_create` + 净室无锁位图多路等待表，D16）：绕过被 Android app seccomp 杀掉的 `futex_waitv`，零跨进程互斥锁、零 `eventfd` 消耗、无竞争 0 系统调用；FFXIV 实测 `wineserver` CPU 从 42.8% 降至 0–3.8%、120 秒分数翻倍。选 wineserver 可强制退回服务端同步排错 | 全 / 游 | `WINEFSYNC`、`PROTON_NO_FSYNC` |
| 大地址感知（高级） | 强制开 / 自动 / 关 | 强制开 | 对齐 Valve Proton 默认（`forcelgadd`），防止 32 位游戏 2 GB 地址空间耗尽崩溃；仅对不兼容 >2 GB 指针的老游戏切关（`noforcelgadd`） | 游 | `WINE_LARGE_ADDRESS_AWARE` |
| 堆调试开关（高级） | 延迟释放、清零分配、自顶向下 | 全关 | 只给有内存使用错误的游戏开（Proton 的 `heapdelayfree` / `heapzeromemory` / `heaptopdown`） | 游 | `WINE_HEAP_DELAY_FREE` 等 |
| 隐藏 D3D11 / D3D10（高级） | 开 / 关 | 关 | 让游戏退回 D3D9 路径（Proton 的 `nod3d11` / `nod3d10`） | 游 | DLL 覆盖 |
| DLL 覆盖（高级） | 列表 | 由 Recipe 生成 | 逃生口；改了会在生效配置页标出 | 游 | `WINEDLLOVERRIDES` |
| 启动参数 / 环境变量（高级） | 文本 | 空 | 逃生口 | 游 | 命令行 / 环境 |
| 后台暂停（`wine.backgroundPause`） | 开 / 关 | 开 | 切后台或息屏 1.5 秒后向 Wine 游戏进程树发 `SIGSTOP` 冻结、返回前台立即 `SIGCONT` 恢复，待机功耗近零；需后台挂机/联网保活的游戏可关 | 全 / 游 | 宿主会话（`SessionHost` 进程树暂停控制） |
| CPU 核心拓扑（`wine.cpuTopology`）（高级） | 自动 / 性能核（`p`）/ 4 / 6 / 8 | 自动 | 限制暴露给游戏的逻辑核数（优先大核/超大核），兼容在 8+ 异构移动核上卡顿或崩溃的老游戏 | 游 | `WINE_CPU_TOPOLOGY` |

注：以下底座能力默认无感生效、不设开关——Android `TZ` 绕过 `/usr/share/zoneinfo` 直查注册表时区、Wine `inotify` 文件变更监听、Android↔Windows 双向 UTF-16 `memfd` 剪贴板、新建前缀 `drive_c`/`userdata` 与插件游戏目录内核 `FS_CASEFOLD_FL`、以及按需官方运行库安装器 `sdk.redist`（含微软官方 `d3dcompiler_47` CAB、VC++、DirectX 等）。

### 3.6 音频与输入

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| 音频缓冲（`audio.buffer`） | 自动 / 低延迟 / 稳定 | 自动 | 低延迟（2 burst）在负载高时容易爆音；自动（4 burst，出现 XRun 时调大）兼顾延迟与稳定；稳定走系统默认缓冲 | 全 / 游 | `WINE_AAUDIO_BUFFER` |
| 触控方式（`input.touch`） | 直接点击 / 触控板 / 建造 / RTS | 直接点击 | 全模式支持双指右键与三指软键盘、外接鼠标直通；`rts` 增加双指捏合锚点滚轮缩放与双指平移中键 `REL_MOVE` 旋转/平移视角（120 ms 稳定窗 + 1.5× 比值 + 100 ms 重分类） | 全 / 游 | 宿主输入（`DirectTouchPointer` / `TrackpadPointer` / `RtsTouchPointer`） |
| 键鼠操控方案（`input.kbmPreset`） | 自动 / 建造 RTS 通用 / 戴森球计划 / 异星工厂 / 环世界 / 经典 RTS | 自动 | `auto` 不主动弹键鼠浮层；命中每游戏 `fixes/` 预设（如 `1366540` 戴森球、`427520` 异星工厂、`294100` 环世界、`RedAlert.exe`）或用户指定时，无实体手柄自动启用左右边缘 `VirtualKbmOverlay`（浮动 WASD + 三态 Shift/Ctrl + 中键转视角垫 + 8 向径向轮盘），接入实体手柄自动隐藏并共享同一预设 | 全 / 游 | 宿主输入（`VirtualKbmOverlay` / `GamepadToKbmEngine`） |
| 实体手柄模式（`input.gamepadMode`） | 自动 / 原生手柄 / 模拟键鼠 | 自动 | `auto` 默认走原生 `winebus` XInput/DirectInput；当游戏启用了键鼠预设时自动切至 `Choreographer` 帧同步手柄模拟键鼠（断开 XInput 防双触发），亦可在会话控制菜单实时切换 | 全 / 游 | 宿主输入（`SessionGamepad` / `GamepadToKbmEngine`） |

### 3.7 存储与缓存

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| 着色器缓存上限 | 256 MB / 512 MB / 1 GB / 2 GB | 1 GB（每游戏） | 每个游戏单独目录，互不挤占；引擎默认启用 `MESA_DISK_CACHE_DATABASE=1`（50 分片有界数据库，支持上限淘汰）并挂载 `fossilize/{record,pool}` 录制与驱动升级/跨机离线重放；Steam 允许每游戏约 5 GB，手机存储更紧 | 全 / 游 | `MESA_SHADER_CACHE_DIR`、`MESA_DISK_CACHE_DATABASE=1`、`MESA_SHADER_CACHE_MAX_SIZE`、`DXVK_SHADER_CACHE_PATH`、`VKD3D_SHADER_CACHE_PATH`、`FOSSILIZE_DUMP_PATH` |
| 共享着色器缓存 | 下载并共享 / 仅下载 / 关 | 仅下载（`download`） | 启动前按 `(exeSha256, dxvk/vkd3d 大版本)` 拉取 GPU 无关的 Fossilize `.foz` 并本机预热：`meta.json` 须带内置可信密钥（`keyId`）的 Ed25519 签名（覆盖 `amphora-foz-v1` 规范串：bucket、gameId、sha256、size、updatedAt），验签通过才下载，`.foz` 落盘前再核对签名内的 sha256 与 size，未验签的旧 `cloud.foz` 直接清除；计费网络下跳过 > 4 MiB 的池。默认仅下载：SDK 嵌入方不会在用户不知情时于后台上报 exe 文件名与设备型号；`下载并共享`（`sync`）需用户或宿主 App 主动开启，退出后 Wi-Fi 下经 `JobScheduler` 后台上传新录制增量（仅含 SPIR-V、管线状态、exe 名与 `X-Amphora-Device` 设备型号，不含存档/账号）；设为 `关`（`off`）彻底关闭远程拉取与上报（零网络请求） | 全 / 游 | `cache.shaderCloud`（`ShaderCacheSync` + `Fossilize`） |
| FEX 代码缓存 | 开 / 关 | 开 | Proton 在 aarch64 上默认开（`FEX_DISKCACHE=1`）；第二次启动少翻译、少卡顿。`m3.20` 起经 `FEX_DISKCACHEPATH` 归口至每游戏 `cache/amphora/games/<id>/fex-emu/`（清缓存可回收，自动迁移旧 `userdata` 缓存）；不做跨机云端 FEX 二进制共享（强绑定 SoC、50–321 MB/游戏） | 全 / 游 | `FEX_DISKCACHE`、`FEX_DISKCACHEPATH` |
| 盘符映射（高级） | 自动 / 手动 | 自动：游戏所在目录一个盘符，下载目录、设备存储、SD 卡依次往后（旧仓库是 D: 下载、F: 设备存储、G: 起 SD 卡） | 游戏和存档放哪由用户决定，不复制进前缀 | 游 | 前缀 `dosdevices/` |
| 前缀信息 | 只读：大小、模板版本、实体文件数 | — | 薄前缀（12 §3.3）应在十几 MiB；变大说明游戏装了东西 | 游 | — |
| 操作 | 清缓存 / 重建前缀（保留存档）/ 删除游戏数据 | — | 清缓存一并回收 Mesa-DB、DXVK/vkd3d、Fossilize 与 FEX 代码缓存；重建前缀不动 `userdata/` | 游 | — |

### 3.8 调试（开发者）

| 设置 | 选项 | 默认 | 默认值理由 | 范围 | 落到 |
|---|---|---|---|---|---|
| Wine 日志 | 关 / 错误 / 错误和警告 / 自定义 | 关 | 日志拖慢运行；默认仅保底 `module`/`mscoree`/`vulkan`/`seh` 四条零开销致命错误通道（`err+seh` 同时启用未捕获崩溃的 `winedbg --auto` 输出），排查时按游戏开全量 | 全 / 游 | `WINEDEBUG`：`-all,err+module,err+mscoree,err+vulkan,err+seh` / `-all,err+all` / `-all,err+all,warn+all`（旧仓库写成 `+err,+warn`，见 §6.2） |
| 着色器缓存开关 | 开 / 关 | 开 | 只在怀疑缓存损坏导致画面错误时关 | 游 | `MESA_SHADER_CACHE_DISABLE` |
| DXVK / vkd3d-proton 日志 | none / error / info / debug | none | 同上 | 游 | `DXVK_LOG_LEVEL`、`VKD3D_DEBUG` |
| FEX 日志 | 关 / 开 | 关 | 同上 | 游 | FEX `SilentLog` |
| Turnip 调试标志 | 文本 | 空 | 只用于排查驱动问题 | 游 | `TU_DEBUG` |

## 4. 不提供的选项（以及原因）

| 不给选的 | 原因 |
|---|---|
| DXVK async / gplasync | Y700 Turnip 26.3.1 实机日志已证实完整支持 GPL（`VK_EXT_graphics_pipeline_library=1`、`VK_KHR_pipeline_library=1`、`VK_KHR_present_wait=1`、`Graphics pipeline libraries supported`），官方 DXVK 3.1.1 在加载期异步编译、绘制期微秒级 fast-link；`gplasync` 会在 GPL 之前截走管线并跳过 draw call 造成画面残缺且偏离 Proton tag；非 Adreno 驱动缺 GPL 时由 Fossilize 云着色器池（`-wrapper` 桶）+ 持久化 `VkPipelineCache` 无损兜底 |
| DXVK 版本 / Wine 版本 / 驱动版本切换 | 一套配方一套组合（D1）。换版本是换 Recipe，不是设置项 |
| GPU 驱动（Turnip / 高通系统驱动 / Wrapper） | 保持“零手动驱动下拉框”的零折腾默认原则（D4）：Adreno 7xx/8xx 由 `VulkanDriverRouter` 自动走内置 Turnip，非高通 GPU 自动走内置 `wrapper-bionic` 并隔离 `-wrapper` 云端池；高通系统驱动早已移除（32 位内存映射与 DX8/9 固定功能管线不可用） |
| Box64 / 其他翻译器 | D5：只做 FEX，不留接口。Box64 的 32 位 `wowbox64.dll` 也不做（12 §3.5） |
| DirectDraw / D3D1–7 替代转译器（d7vk / DxWrapper / cnc-ddraw） | WineD3D → Zink 已覆盖 DX1–7（Y700 Turnip 实测 64/32 位 DX7 达 5,483 / 4,762 fps），与 Proton 同为 Wine 内置路径，不额外打包 32 位 wrapper；`d3d.ddraw` 已于 2026-12-05 删除 |
| 音频后端（PulseAudio / ALSA 切换） | 只用 Wine 原生 `wineaaudio.drv`（AAudio 回调模式），不跑常驻 daemon、不带第三方音频 `.so`，符合 D1 |
| 手动 ADPF / 频率锁开关 | AOSP `PerformanceHintManager` 强制校验同 TGID，`:wine` 宿主进程无法将子进程 `game.exe` 线程纳入 HintSession，上报含 VSync 休眠的帧间隔反而诱发错误拉频；改为进程无感 `GameManager.setGameState`（加载/游玩/暂停）+ `PowerManager` 热状态/裕度监测与 `GAME_MODE_BATTERY` 联动 |
| NPU 超分 / 自研 DLSS / FSR 4 / 大画质滤镜菜单 | 游戏原生 FSR 2/3 直接可用；NPU / ANF / FSR 4 存在拷贝开销、格式与维护成本，等待上游 Turnip `VK_KHR_cooperative_matrix` + Proton 直接承接，不自研截胡 |
| `DXVK_STATE_CACHE_PATH` | DXVK 3.x 已没有这个状态缓存，设置了也不生效 |

## 5. 待定

- 带"待验证"的默认值：目前没有。（Windows 组件 `wine.components` 已于 2026-12-05 删除，按游戏换原生 `d3dcompiler_47` 等 DLL 走 `wine.dllOverrides`，见 §6.1；同步方式已在 `2026.11-m3.5` / D16 定为 `自动` 开启 Android fsync；D3D8 已在 M3 验证默认 `DXVK`；`wine.windowsVersion` 与 `gl.*` / `WineD3D` 选项已在 `2026.11-m3.10` 落地；`d3d.vram` 与 `d3d.compilerThreads` 已在 `2026.12-m3.15` 经 Y700 Turnip 实测拍板；`d3d.ddraw` 已于 2026-12-05 删除，见 §4。）
- 输入组的完整清单（触控板、RTS 手势、手柄映射与相对鼠标/指针捕获，随 `m3.6`–`m3.8` 逐步落地，RTS 仍待补齐）。音频已落地为原生 `wineaaudio.drv` 与 `audio.buffer`。
- 按游戏修正的数据内容（导入 Proton 脚本里与 Android 相关的表，以及已实测条目：如 GravityMark `d3d12.featureLevel=12_2`、安装器 `fex.x87ReducedPrecision=off`）。

## 6. 旧仓库的设置怎么处理

依据：对 `amphora_old` main `40fc4f7e` 的代码盘点（2026-11-08）。旧仓库有 20 个持久化设置，全部是全局的，存在一个 SharedPreferences（`amphora_graphics`）里，没有按游戏的一层；"按游戏"只来自第三方：Box64 rc 文件（12 个 exe）、cnc-ddraw 的 `ddraw.ini`（287 个游戏）。

### 6.1 逐项去留

| 旧设置（键） | 处理 | 新位置 / 原因 |
|---|---|---|
| 分辨率（`display_resolution`，默认 1280×720） | 保留 | §3.1，加按游戏 |
| GPU 驱动（`adrenotools_driver_id`：wrapper / Turnip / Leegao / System） | 删 | 只用 Turnip（D4），不留系统驱动的开关（§4） |
| D3D8–11 翻译（`dxvk_flavor`：自动 / DXVK 3.0.2 / Sarek），及其 guest 探针和 D3D8/9 拆到 DXVK 2.6.2 | 删 | 版本由 Recipe 定；Sarek 和拆分都是为 6T 和高通系统驱动准备的。"重新检测 GPU 能力"按钮随探针一起删，改成启动时的设备检查 |
| Windows 语言（`wine_locale`） | 保留 | §3.5 |
| DirectDraw 层（`directdraw_wrapper_id`，默认 DxWrapper） | 删（2026-12-05） | 对应新项 `d3d.ddraw` 已删除：WineD3D → Zink 覆盖 DX1–7，不打包替代 wrapper（§4） |
| Box64 翻译档位（`advanced_box64_preset`） | 删 | D5；对应的新项是 FEX 的 TSO / Multiblock（§3.4） |
| 音频后端（`advanced_audio_driver`：PulseAudio / ALSA） | 删 | 只用原生 `wineaaudio.drv`（§4），不再沿用旧仓库的 PulseAudio / ALSA |
| DXVK 异步管线（`advanced_dxvk_async`） | 删 | §4 |
| 帧率（`advanced_frame_rate_mode`） | 保留 | §3.1，语义不变；固定帧率的实现从交换链里 sleep 改成事务帧时间线（12 §3.1） |
| D3D12 特性级别 / 着色器模型 / 光线追踪 | 保留 | §3.2；修正"自动" |
| BC 纹理处理（`advanced_bcn_mode` → `WRAPPER_EMULATE_BCN`） | 删 | wrapper 专有；Turnip 原生支持 BC 纹理 |
| 宿主性能浮层、DXVK HUD | 合并 | §3.1 性能浮层 |
| 着色器缓存开关 / 上限（全局共享一个目录，上限 512 MB） | 保留，改成每游戏 | 开关进开发者（§3.8）；上限默认每游戏 1 GB（§3.7） |
| Wine 日志（`advanced_wine_debug`） | 保留 | §3.8，修正取值 |
| 自定义环境变量（`advanced_custom_env`） | 保留，改成按游戏 | §3.5；见 §6.2 最后一条 |
| Windows 组件（`windows_components`） | 删（2026-12-05） | 新目录里的 `wine.components` 只有"全部内置"一个选项、从未落地（`planned`），已从目录删除。默认就是 Wine 内置实现（和 Proton 一致），原生运行库由游戏自己的安装程序装；需要按游戏切原生 DLL 时用 §3.5 的 DLL 覆盖（`wine.dllOverrides`），例如 Veloren DX12 缺 HLSL SM 5.1 resource array 时换原生 `d3dcompiler_47.dll` |
| 清理着色器缓存 / 恢复默认 | 保留 | 改成按游戏、每项 / 每组 / 每游戏恢复 |
| 只能手动设的 `refresh_rate_override`、Box64 日志开关 | 删 | 刷新率由帧率设置按层决定 |

### 6.2 旧实现里的坑（新实现别重犯）

- **默认值有两份。** DXVK 异步那一行 UI 默认 `false`，ViewModel 和"恢复默认"按 `true`，实际生效也是开：新装就显示"已修改"，单项恢复写进去的是 `false`。新实现默认值只有 `SettingSpec` 一处。
- **"自动"不自动。** D3D12 特性级别选"自动"时不写变量，但启动准备阶段固定写了 `VKD3D_FEATURE_LEVEL=12_1`，所以实际是 12_1。新实现里"自动"必须真的不设，生效配置页能看出来。
- **日志取值写错。** "错误和警告"写的是 `WINEDEBUG=+err,+warn`，这打开的是名叫 `err`、`warn` 的通道，不是错误、警告这两类输出；正确写法是 `err+all`、`warn+all`。
- **死配置。** 容器的 `DEFAULT_ENV_VARS`（`TU_DEBUG=noconform,sysmem`、`ZINK_DESCRIPTORS=lazy`、`mesa_glthread=true` 等）在 `5909b50c` 删掉读取方之后再没进过会话；`DXVK_STATE_CACHE_PATH` 在 DXVK 3.x 无效；`SteamGameId=0` 写死，Wine 里按游戏的修正全部失效。新实现从 `SettingSpec` 生成环境，没有映射的值进不了会话。
- **保护名单不全。** 自定义环境变量号称不能覆盖引擎变量，但只拦了 15 个名字，`VK_LAYER_PATH`、`ADRENOTOOLS_*` 等照样能改。新实现的保护名单从"引擎生成的变量"自动得出，被覆盖的项在生效配置页标红。

