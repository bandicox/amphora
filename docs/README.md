# Amphora 文档总览与稳定心智模型

> 本页是 `docs/` 的稳定入口，**不手写易过期的版本号、提交 SHA 或实时计数**。当前基线与实测证据见 [`TRACKING.md`](TRACKING.md)，唯一可执行待办池见 [`research/21-AUDIT-AND-PENDING-TRACKER.md`](research/21-AUDIT-AND-PENDING-TRACKER.md)，即时多仓状态用 `python3 tools/amphora.py status` 机械拉取。

---

## 一、推荐阅读顺序

1. [`../AGENTS.md`](../AGENTS.md)：仓库边界、硬门禁命令与跨仓红线；
2. **本页**：三张稳定心智图、D1–D21 速查、文档分工与清单；
3. [`TRACKING.md`](TRACKING.md)：当前活跃基线、近期里程碑与真机验收状态；
4. [`research/12-REWRITE-DESIGN.md`](research/12-REWRITE-DESIGN.md)：已拍板架构决策（D1–D21）与设计理由；
5. [`research/21-AUDIT-AND-PENDING-TRACKER.md`](research/21-AUDIT-AND-PENDING-TRACKER.md)：下一主线候选、未闭环切片、代码缺陷与技术债。

改哪块再读哪块的专题文档（§五）。

---

## 二、三张稳定心智图

### 图 A · 产品运行因果链（按症状切第一刀）

```text
游戏来源（本机发现 / 外部 AIDL 插件 / .apkg 沙箱 Wasm 插件）
  → 宿主壳（Android :app / macOS AmphoraKit）+ 插件宿主（:plugin-host / MacPluginHost）
  → 共享控制面 amphora-core（Recipe · Fixes · Settings D15 / Runtime OTA · 校验解压 · 回滚 / 并发传输与纯 Rust 解码 / wasmi 沙箱）
  → 平台宿主引擎层（Android :sdk SessionPlanner · PrefixStore · SessionHost / macOS 启动会话）
  → Wine ARM64EC + WoW64（FEX 翻译 / NTDLL · 进程内同步 / Audio · HID · Network）
  → 图形转译（Android: DXVK · vkd3d-proton · Zink / macOS: DXMT · Mullion · KosmicKrisp）
  → 送显栈（Android: wineandroid.drv WSI → Turnip/Wrapper → AHB · SurfaceControl → SurfaceFlinger/HWC）
```

### 图 B · 运行时交付身份链（回答“改的那行底层代码到底有没有跑到真机”）

```text
上游源码与补丁（proton-wine / FEX / DXVK / vkd3d / Mesa / wrapper）
  → amphora-engine/pins.json（上游版本单一真相）
  → Nix Flake Derivation → runtime.env → GitHub Release（含目标架构与哈希）
  → sdk/src/main/assets/amphora/recipe.json（内置配方） / cache.amphora.build（Ed25519 签名通道）
  → DownloadTicket（内容绑定验签）→ cached → staged → active（保留 N-1 回滚槽）
  → Session 实际加载目录
```

### 图 C · 状态所有权与故障边界

| 状态域 | 唯一拥有者 | 合法写者 | 丢失/损坏恢复策略 |
|---|---|---|---|
| 运行时内容与 Active 槽位 | `amphora-core` `RuntimeStore` | `amphora-core`（跨进程锁） | 可重建；启动 `recover()` 清理脏暂存，支持前置校验 N-1 离线回滚 |
| 游戏前缀（`prefixes/<id>`） | 平台 `PrefixStore` | 宿主启动准备 / `wineserver`（COW） | 可从模板重建；保留注册表三方差异，用户存档不存前缀内 |
| 玩家存档（`userdata/<id>`） | 宿主 `GameLibrary` / `GameBackup` | 游戏进程 / 两阶段导入 / 云同步 | **不可丢失**：前缀重建免疫；导入两阶段提交并保留 `.prev-*` 扶正；云冲突先备份 `.amphora-cloud-conflict/` |
| 全局与按游戏设置（D15） | `amphora-core` `SettingsFileStore` | `amphora-core` 原子写入 | 仅解析失败时隔离损坏文件；遵循 `Recipe < 全局 < Fixes < 单游戏` 四层覆盖 |
| 外部插件凭据与沙箱状态 | 宿主 Vault + `amphora-core::plugin` | Keystore / Keychain + `ScopedKvStore` | 按 `(pluginId, publisherPubKey)` 严格隔离；凭据原值永不进日志与回放录制 |
| 着色器与 FEX 代码缓存 | 每游戏独立缓存目录 | Turnip / Fossilize / FEX | 可随时清空重建；跨机预热只共享 GPU 无关 Fossilize `.foz` |

---

## 三、D1–D21 决策速查（完整理由见 [`12-REWRITE-DESIGN.md`](research/12-REWRITE-DESIGN.md)）

| 组别 | 决策编号 | 一句话核心约定 |
|---|---|---|
| 产品与边界 | **D1–D2, D6, D8, D11, D18** | 单一最佳配方、接口按需加；`:sdk` AAR 独立可嵌入（`:sample` 零 `:ui` 门禁）；详细设置与说明；零兼容旧仓库 `amphora_old`/`imagefs`；三动词非破坏可见性模型 |
| 引擎与图形 | **D4–D5, D12–D14, D16–D17** | GPU 自动路由为默认，并支持逐游戏选择内置或导入的实验性 Vulkan HAL（导入格式见 VULKAN-DRIVER-IMPORT.md）；只用 FEX 不用 Box64；Android 锁 Proton Experimental、macOS 用上游 Wine 12；薄前缀 + `wineserver` COW；每 HWND 一层 + `ASurfaceTransaction`；原生 Android fsync 无锁位图等待表；`winebus` `memfd` 手柄 + `ClipCursor` 相对鼠标 |
| 多平台与控制面 | **D7, D19–D21** | Android + macOS Apple Silicon 双端直接分发（暂不做 Linux 桌面、暂不上 Play）；纯 Nix Flake 构建工厂；`core/`（Rust + UniFFI + `wasmi`）托管跨端纯逻辑、文件事务、传输调度解码与沙箱插件运行时，平台层只保留进程/窗口/输入/COW/GPU/原生网络；跨端统一无 `format` target manifest 与 `amphora-channel-v1` 签名通道 |
| 商店与设置 | **D3, D15** | 核心仓库零第三方商店协议与账号逻辑；D15 四层设置覆盖与界面覆盖提示 |

---

## 四、文档分工：每类事实只写一处

同一件事写在多处，迟早互相矛盾。新增内容先按下表找唯一归属，其他地方只放一句话加链接。

| 内容 | 唯一归属 | 不要写进 |
|---|---|---|
| 已拍板的决策与理由、实证过的取舍和反模式 | [`research/12`](research/12-REWRITE-DESIGN.md) | TRACKING、21 |
| 实测数字、验收证据、当前基线、已知问题清单 | [`TRACKING.md`](TRACKING.md)（M0–m3.35 在 [`archive/`](archive/TRACKING-M0-M3.35.md)） | 12、21、24 |
| 没做完的事：下一主线候选、切片、缺陷、技术债、延后项 | [`research/21`](research/21-AUDIT-AND-PENDING-TRACKER.md)（完成后压成一行） | TRACKING、24 |
| 怎么工作：评审节奏、门禁分层、并发红线 | [`research/24`](research/24-ENGINEERING-CONTROL-AND-EXECUTION-PLAN.md) | 21 |
| 契约与规格：设置、插件协议、远端内容、UI 组件 | 13 / 17 / `DYNAMIC-CONTENT.md` / `UI-DESIGN-SYSTEM.md` | — |
| 一次性调研、审计、实验报告 | 带日期与核查基线的编号文档；闭环后移入 `archive/` | — |

新开编号文档从 27 接着编；编号是跨仓与代码注释里的引用身份（如 `doc 17 §3.2`），不重排。

---

## 五、文档清单与生命周期

| 生命周期 | 文档 | 定位 |
|---|---|---|
| `ACTIVE` | [`TRACKING.md`](TRACKING.md) | 当前基线、近期里程碑与可复现证据 |
| `ACTIVE` | [`research/12-REWRITE-DESIGN.md`](research/12-REWRITE-DESIGN.md) | 已拍板架构决策（D1–D21）与设计理由 |
| `ACTIVE` | [`research/13-SETTINGS-CATALOG.md`](research/13-SETTINGS-CATALOG.md) | 全部用户可见设置项、默认值、理由与 D15 覆盖契约 |
| `ACTIVE` | [`research/17-PLUGIN-ARCHITECTURE.md`](research/17-PLUGIN-ARCHITECTURE.md) | 插件体系契约：AIDL v1.0、`.apkg` Wasm 沙箱终局方向、缺口与来源重映射 |
| `ACTIVE` | [`research/21-AUDIT-AND-PENDING-TRACKER.md`](research/21-AUDIT-AND-PENDING-TRACKER.md) | **唯一可执行待办池** |
| `ACTIVE` | [`research/24-ENGINEERING-CONTROL-AND-EXECUTION-PLAN.md`](research/24-ENGINEERING-CONTROL-AND-EXECUTION-PLAN.md) | 工程治理规则（单人 + 多 Agent） |
| `ACTIVE` | [`research/25-E1-STEAM-EXPERIMENT-CONTRACT.md`](research/25-E1-STEAM-EXPERIMENT-CONTRACT.md) | Stage E1 冻结契约、七条判据与判据状态（账号态轨道待启动） |
| `ACTIVE` | [`UI-DESIGN-SYSTEM.md`](UI-DESIGN-SYSTEM.md) | `:ui` 组件、Token、动效、顶栏预算与输入法焦点契约 |
| `ACTIVE` | [`DYNAMIC-CONTENT.md`](DYNAMIC-CONTENT.md) | 三个签名频道（Runtime / Fixes / Shader）的路径、签名域、落盘与发布流程 |
| `ACTIVE` | [`COMPATIBILITY.md`](COMPATIBILITY.md) | 按引擎归档的真游戏兼容矩阵（数据来自 TRACKING） |
| `ACTIVE` | [`VULKAN-DRIVER-IMPORT.md`](VULKAN-DRIVER-IMPORT.md) | 手动 Vulkan HAL 导入包格式、校验边界与逐游戏选择 |
| `PLAYBOOK` | [`research/22-MACOS-AMFI-SIP-DEV-GUIDE.md`](research/22-MACOS-AMFI-SIP-DEV-GUIDE.md) | macOS Apple Silicon 开发期 SIP / AMFI / 4K 页实操手册 |
| `PLAN / HYPOTHESIS` | [`research/23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md`](research/23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md) | Android 底层瓶颈重审与限时实验设计（候选主线 3 的依据） |
| `DESIGN OPTION` | [`research/26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md`](research/26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md) | Google Play `play` flavor 合规蓝图（当前未启用） |
| `REFERENCE` | [`research/14-MALI-GPU-EVALUATION.md`](research/14-MALI-GPU-EVALUATION.md) | Mali / PanVK / Vulkan Wrapper 实测与三级自动路由来由 |
| `REFERENCE` | [`research/15-STEAM-INTEGRATION-RESEARCH.md`](research/15-STEAM-INTEGRATION-RESEARCH.md) | Steam 协议与运行期依赖调研（`:steam` 模块设想已被独立插件取代） |
| `REFERENCE` | [`research/19-CLOUD-SYNC-DESIGN.md`](research/19-CLOUD-SYNC-DESIGN.md) | 云存档同步不变式与冲突安全设计（`depotcore` 实现依据） |
| `REFERENCE` | [`research/20-IDROID-COMPARISON-AND-BACKLOG.md`](research/20-IDROID-COMPARISON-AND-BACKLOG.md) | iDroid 对照与 12 项 backlog 的来由（剩余项已并入 21） |
| `ARCHIVE` | [`archive/TRACKING-M0-M3.35.md`](archive/TRACKING-M0-M3.35.md) | M0–m3.35 里程碑与实测记录 |
| `ARCHIVE` | [`archive/16-SDK-PUBLIC-API-AUDIT.md`](archive/16-SDK-PUBLIC-API-AUDIT.md) | `:sdk` 0.2.0 公开 API 审计（门禁 G1 已关） |
| `ARCHIVE` | [`archive/18-CORE-CODE-AUDIT.md`](archive/18-CORE-CODE-AUDIT.md) | 2026-12-09 四模块代码审计（剩余项已并入 21） |

`assets/` 放品牌与博客图片；`conversations/` 是本地 AI 对话归档（`.gitignore`，不入库，文档里只按文件名引用）。

---

## 六、关联仓库分工

| 仓库（本地目录） | 职责边界 |
|---|---|
| `amphora-build/amphora`（`amphora-steam`） | Android `:sdk` / `:ui` / `:app` / `:sample` / `:plugin-*`、`core/`（`amphora-core`）、`macos/`（`AmphoraKit` + `amphora-cli`）、文档与测试工具 |
| `amphora-build/amphora-engine`（`amphora-engine`） | 纯 Nix Flake 跨平台运行时构建工厂（Android Bionic + macOS Apple Silicon），`pins.json` 锁全量上游 |
| `amphora-build/amphora-cache`（`amphora-cache`） | Cloudflare Worker + R2 Ed25519 签名通道（Runtime / Fixes / Fossilize 着色器云） |
| `amphora-build/proton-wine`（`wine-arm64ec`） | Android ARM64EC Wine 源码分支（`amphora/exp-11.0-20261123b`） |
| `amphora-build/wrapper-bionic`（`wrapper-bionic`） | 非 Adreno 设备 Vulkan Wrapper 甜点区实现 |
| `amphora-build/amphora-plugin-itch` / `depotcore/depotcore` | 独立外部商店 Companion APK 插件仓库 |
