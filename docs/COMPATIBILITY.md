# 兼容性矩阵（按引擎）

> 结论（历史矩阵基线 2026-12-05，插件复测同步至 2026-12-20）：Y700（Adreno 830）上已实测 **15+ 款**真游戏 / 真负载基准（另有 AIO 合成测试）；下面的队列再补 12 款，覆盖 Unity、Unreal Engine 5、RE Engine、Godot 4（C#）、.NET、商业 DX11/DX12 与 DDraw / D3D9 / OpenGL。**唯一的引擎级阻塞是 .NET Framework 程序缺 Wine Mono**（经典 osu!），已由按需组件 Wine Mono `10.4.1` 解决：FTL Galaxy S24（`20261205-072922-mono-msi-fix`）全链路通过 WineHQ 下载 / SHA-256 / `@LongLink` 解包 / 符号链接 / `winemono-support.msi` 注册（`mscorlib.dll` 桩 + `.NETFramework` + `XNA\Framework\v4.0`）与卸载，待经典 osu! 实机复测。其余问题都限于单个游戏，有按游戏修正（`recipe.json` `fixes`）或已在 runtime 修掉。
>
> 早期 `m3.4`–`m3.35` 实测证据已归档至 [`archive/TRACKING-M0-M3.35.md`](archive/TRACKING-M0-M3.35.md)，近期 `m3.38` + `.apkg` Wasm 插件实测记录见 [`TRACKING.md`](TRACKING.md)；这里只做按引擎的归档，不新增证据。新结果先进 `TRACKING.md`，再同步到这里。

**列说明**：配方 = 当时的 `recipe.json` `id`；GPU 默认 Y700 Adreno 830（`HA262AAH`），其他设备另注；FPS 为原文数字（分辨率 / 画质见备注）；**修正 / 阻塞** 写需要的设置或剩下的问题；**`.foz` 池** = `https://cache.amphora.build/v1/foz/dxvk3-vkd3d3/index.json` 云端合并着色器池状态（`ShaderCacheSync`，Ed25519 `keyId=amphora-cache-2026-12`）。线上共 **14 个已签名池**：除下表 4 款外，还有 `ULTRAKILL.exe`（292 KiB）与合成基准 `AIO`、`vktest`、`presentwait` 等。

| 状态 | 含义 |
|---|---|
| ✅ | 开箱可玩 / 完整跑分 |
| 🟡 | 能跑，但要按游戏修正，或有已知小问题 |
| ⛔ | 进不去，原因已定位 |

## Unity

| 游戏 | 版本 / API | 配方 | 结果 | 修正 / 阻塞 | `.foz` 池 |
|---|---|---|---|---|---|
| ✅ YARG v0.15.0 | Unity `6000.3.5f2` + MonoBleedingEdge + BASS，DX11 | `2026.12-m3.30`（Y700 + FTL S24） | FTL Galaxy S24（A750）**115.5 FPS**（`698 presents`）；Y700 内部存储 **82.2 FPS**（`142 presents`，`p50=8.40 ms`）；此前 5 s 在 `Initializing BASS...` 退出系 `wineaaudio.so` 被 `dlclose` 析构 `libaudioclient`，已于 `m3.30` 加 `-z nodelete` 根治 | `-force-d3d12` 需 `d3d12.featureLevel=12_1`（未进配方）；放 `/sdcard` FUSE 启动较慢 | 无 |
| ✅ The Supper（`1171370`） | 32 位 Unity，DX11（第三方插件端到端） | `2026.12-m3.30` | Y700 **119.4 FPS**（`2,092 presents`，`p50=8.34 ms`，0 err） | 无 | 无 |

Unity 自带 Mono（MonoBleedingEdge），**不依赖** Wine Mono。

## Unreal Engine

| 游戏 | 版本 / API | 配方 | 结果 | 修正 / 阻塞 | `.foz` 池 |
|---|---|---|---|---|---|
| ✅ OdinUnrealSample v2.1.0（2.9 GB） | UE `5.7.4`，DX12（vkd3d-proton + Agility SDK + Lumen） | `2026.12-m3.18` | 开箱直进大厅，识别 `Adreno 830v1 / FL 12_0 / SM 6.7`；10-bit `RGBA_1010102_UBWC` `DEVICE` 直出，0 欠载；未记 FPS | 无；`Game.inferRoot()` 已跳过 `Binaries/Win64/` | 无 |

## RE Engine

| 游戏 | 版本 / API | 配方 | 结果 | 修正 / 阻塞 | `.foz` 池 |
|---|---|---|---|---|---|
| ✅ Street Fighter 6 Benchmark Tool | DX12，1280×720 Normal，Borderless | `2026.12-m3.21` | 总分 **60/100**：Fighting Ground **54.99** / Battle Hub **40.76** / World Tour **34.63 FPS**；`DEVICE` + UBWC | 无 | **已签名发布**：`StreetFighter6.exe` 83.68 MiB / `87,740,636 B` |

## Godot

| 游戏 | 版本 / API | 配方 | 结果 | 修正 / 阻塞 | `.foz` 池 |
|---|---|---|---|---|---|
| 🟡 Thrive 1.9.0 | Godot 4.7 + C# `.NET 8` + Vulkan 1.4 | `2026.12-m3.17` | 进 3D 场景 **72.34 FPS**，HTTPS 正常，0 欠载 | SDK 自动 `icu=`；NLS 缺 `tok` 语种；CoreCLR / FEX 偶发启动异常（未根治） | 无 |
| ✅ Psychopomp（`2771670`） | Godot 4 3D（第三方插件端到端） | `2026.12-m3.30` / `m3.38` | Y700 **115.0 FPS**（`1,391 presents`，`p50=8.33 ms`，0 err）；`m3.38` `.apkg` Wasm 插件端到端复测 **120 Hz / 8.33 ms** 稳帧（`bdb3203`） | 无 | 无 |
| ✅ DOGWALK（`3775050`） | Godot 4 3D（2025，1.4 GB，第三方插件端到端） | `2026.12-m3.30` | Y700 热启 **52.2 FPS**（`1,769 presents`，`0 stalls500ms`，0 err） | 无 | 无 |

## .NET / XNA / FNA

| 游戏 | 版本 / API | 配方 | 结果 | 修正 / 阻塞 | `.foz` 池 |
|---|---|---|---|---|---|
| 🟡 经典 osu! | 32 位 `.NET Framework 4.x` | `2026.12-m3.17` → `m3.22` + Wine Mono `10.4.1` | 装 Wine Mono `10.4.1` 后自解压并起 CLR/WinForms/TLS（零 `MissingMono`）；FTL S24（`20261205-080250` → `081510`）借此挖出并修复上游 Wine `iphlpapi` 4-DNS 栈溢出（`SessionNetwork.MAX_SERVERS=3` + `wine-arm64ec` `5bd1d72eabc`），随后停于经典 `osu!.exe` 在 Wine Mono 下的已知混淆壳 DEP 执行限制（`0x012cf8e0`） | 按需 Wine Mono `10.4.1` 已解 `MissingMono` 与网络栈崩溃；经典 `osu!.exe` 需原生 `.NET 4.8` 或改用 `osu!lazer`（桌面 Wine Mono 同样限制） | 无 |
| ✅ OpenRA 20250330 | x64 `.NET 6` + ANGLE / DXVK + OpenAL | `2026.12-m3.17`；FTL `m3.22` | **118.11 FPS**（GPU 14%），游戏内 HTTPS 下载正常；FTL 4-GPU `2026.12-m3.22` 全过（`20261205-074331-multigame-4gpu`）：A830 **119.8** / A750 **119.5** / A740 **119.4** / A730 **118.8 FPS**（p99 `10.4`–`18.1 ms`） | runtime 缺 `icuuc68.dll` → SDK 自动 `icu=` | 无 |

`.NET 5+`（OpenRA、Thrive）自带 CoreCLR，不需要 Wine Mono；只有 `.NET Framework 1.x–4.x` 与 XNA 4 程序需要。Wine Mono 怎么接进前缀见 `PrefixStore.applyMono`：`C:\windows\mono\mono-2.0` 链接到 `files/amphora/addons/mono/10.4.1/`（mscoree `get_mono_path_local`，首选路径），每个前缀第一次见到时装一次 `support\winemono-support.msi`（`.NET` 注册表、`Microsoft.NET\Framework*` 桩文件、`XNA\Framework\v4.0`）。

## 商业 / 自研引擎 DX11 · DX12 · Vulkan

| 游戏 | 版本 / API | 配方 | 结果 | 修正 / 阻塞 | `.foz` 池 |
|---|---|---|---|---|---|
| ✅ 最终幻想 XIV：Dawntrail Benchmark v1.1 | 商业 DX11，1280×720 最高品質 + FSR | `2026.11-m3.4`（+ `m3.5` fsync 复测） | 120 s 零崩溃，`SCORE` 65 s `222` → 120 s `1168`；日文 UI 正常；fsync 后 `wineserver` CPU `42.8%` → `0.0–3.8%` | 无 | **已签名发布**：`ffxiv_dx11.exe` 68.87 MiB / `72,219,641 B` |
| ✅ 最终幻想 XV Benchmark | DX11，720p Lite | `2026.12-m3.22`（`dev/push.sh` 换 `wineandroid.drv`） | **57.7–59.0 FPS** | 曾被 `WinVerifyTrust`（加载未签名 `ntoskrnl.exe`）1 秒退出，`wine-arm64ec` `18f8c8b0dbe` 已修 | **已签名发布**：`ffxv.exe` 7.18 MiB / `7,530,914 B` |
| ✅ Factorio 2.1.23 Demo | MSVC x64 DX11（DXVK）+ WASAPI | `2026.12-m3.17` | 最高画质 + 16K 图集稳 **59.9–60.0 FPS** | 无 | 无 |
| 🟡 GravityMark 1.89 | Vulkan / D3D12 / D3D11，1280×720 + TAA | `2026.11-m3.4` | Vulkan **30.58** / D3D12 **28.62** / D3D11 **26.41 FPS**（均衡档 2.0 / 2.25 GHz） | D3D12 需 `d3d12.featureLevel=12_2`：**已进配方修正**（按 exe sha256） | 无 |
| ✅ Unigine Heaven 4.0（64 位） | DX11，1280×720 High / Tess Normal | `2026.12-m3.18` | 热机 **70.31 / 71.97 FPS**、冷机 **75.58 FPS**（同场 DroidDeck 56.45、WinNative 45.63、GameNative 44.52）；FTL：小米 14（A750）40.6、Galaxy S23（A740，`m3.21`）46.4 | A740 UBWC 花屏已在 `m3.21` Turnip 补丁根治 | **已签名发布**：`Heaven.exe` 1.06 MiB / `1,107,222 B`（FTL S24 / S25 Ultra / S23 实测 Ed25519 验签下载 + 0 B 新增编译） |
| 🟡 Unigine Superposition 1.1 | DX11 vs OpenGL（Zink） | `2026.12-m3.17` | DX11 **35.91** / GL **34.92 FPS**（GL PSS +41.5%） | 两侧同现棋盘格阴影：Turnip 26.3.1 / A830 问题，未修 | 无 |
| 🟡 Veloren | Rust + `wgpu`，Vulkan / DX12 | `2026.11-m3.4` | Vulkan ✅ 完整 3D 场景 | DX12 ⛔：Wine 内置 `d3dcompiler_47` 不支持 SM 5.1+ resource array（`E5017`），与 vkd3d-proton 无关 | 无 |
| ✅ SuperTuxKart 1.5 | 原生 Vulkan / OpenGL（Zink） | `2026.12-m3.17` | Vulkan **120.00 FPS** 满帧（1% Low 120）；GL **66.96 FPS** | 无；暴露的 `D:` 挂载问题已改为 `PrefixDrives` | 无 |

## 老 API：D3D9 · DirectDraw · 32 位

| 游戏 | 版本 / API | 配方 | 结果 | 修正 / 阻塞 | `.foz` 池 |
|---|---|---|---|---|---|
| ✅ Cave Story | 32 位 WoW64，DDraw → Zink + DirectSound | `2026.12-m3.17`；FTL `m3.22` | **50.07 FPS**（原生 50 Hz 锁帧），0 欠载；FTL 4-GPU `2026.12-m3.22` 全过（`20261205-074331-multigame-4gpu`）：A830 **50.0** / A750 **50.0** / A740 **50.1** / A730 **50.0 FPS** | 无 | 无 |
| ✅ Unigine Heaven 4.0（32 位） | WoW64 DX11 / DX9，Inno Setup 6 安装器 | `2026.11-m3.4`；x87 A/B 于 `m3.17` | DX11（曲面细分）与 DX9 均出画；`X87ReducedPrecision=on` **38.57** vs `off` **9.41 FPS** | 安装器需 `x87ReducedPrecision=off`：FEX 安装器自动覆写（`m3.7`）；游戏本体必须保持 `on` | 无 |
| ✅ AIO 合成测试（`tools/device/aio.sh`） | 32 位 DX9 / 64 位 DX11 | `2026.11-m3.4` | 32 位 DX9 **6,720 FPS**、64 位 DX11 **6,023–6,108 FPS**（狂暴模式） | 合成负载，只作回归基线 | — |

## 下一批测试队列（目标 20–30 款）

优先补引擎 / API 空白，尽量选免费或有 Demo 的版本；每项记录配方、FPS、修正与 `.foz` 池上传。

| # | 游戏 | 引擎 / API | 验证目的 |
|---|---|---|---|
| 1 | 经典 osu!（复测） | .NET Framework 4.x | 装 Wine Mono 后能否进主菜单；`.amphora/mono` 记录 support MSI 结果 |
| 2 | Terraria 1.4（Windows） | XNA 4.0 / .NET Framework 4 | Wine Mono 内置 FNA 代替 XNA；`HKLM\Software\Microsoft\XNA\Framework\v4.0` |
| 3 | Celeste | XNA（Windows 版）/ FNA | 同上，另比 FNA + SDL2 路径 |
| 4 | Stardew Valley 1.6 | MonoGame / `.NET 6` 自包含 | 对照：不需要 Wine Mono |
| 5 | Hollow Knight | Unity 2020（Mono），DX11 | 老版 Unity |
| 6 | Cuphead | Unity（Mono），DX11 | 2D 高分辨率素材 + 音频 |
| 7 | 一款 UE4 Demo | UE 4.2x，DX11 / DX12 | UE4 与 UE5 对照 |
| 8 | Resident Evil Village / RE4 Demo | RE Engine DX12 | 第二款 RE Engine，验证 SF6 之外的着色器池 |
| 9 | Brotato | Godot 3（GLES3 → Zink） | Godot 老渲染器 |
| 10 | Hades | 自研 DX11（Forge） | 无引擎商业 2D/3D |
| 11 | Half-Life 2 / Portal 2 | Source，D3D9 → DXVK | 经典 D3D9 3D |
| 12 | Dead Cells | HashLink + SDL2 / OpenGL | OpenGL 2D |
