# Amphora 文档总览与稳定心智模型

> 本页是 `docs/` 的稳定入口，**不手写易过期的版本号、提交 SHA 或实时计数**；当前基线与实测证据见 [`TRACKING.md`](TRACKING.md)，唯一可执行待办池见 [`research/21-AUDIT-AND-PENDING-TRACKER.md`](research/21-AUDIT-AND-PENDING-TRACKER.md)，即时多仓状态用 `python3 tools/amphora.py status` 机械拉取。

---

## 一、推荐阅读顺序

1. [`../AGENTS.md`](../AGENTS.md)：仓库边界、硬门禁命令与跨仓红线；
2. **本页**：三张稳定心智图、D1–D21 决策速查与文档生命周期表；
3. [`TRACKING.md`](TRACKING.md)：当前活跃基线、近期里程碑与真机验收状态；
4. [`research/12-REWRITE-DESIGN.md`](research/12-REWRITE-DESIGN.md)：已拍板架构决策（D1–D21）与底层设计理由；
5. [`research/21-AUDIT-AND-PENDING-TRACKER.md`](research/21-AUDIT-AND-PENDING-TRACKER.md)：当前全部未闭环切片、代码缺陷与技术债。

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
| 引擎与图形 | **D4–D5, D12–D14, D16–D17** | 无手动驱动下拉框（Adreno Turnip 主保 + 非 Adreno Wrapper/实验挂载口）；只用 FEX 不用 Box64；Android 锁 Proton Experimental、macOS 用上游 Wine 12；薄前缀 + `wineserver` COW；每 HWND 一层 + `ASurfaceTransaction`；原生 Android fsync 无锁位图等待表；`winebus` `memfd` 手柄 + `ClipCursor` 相对鼠标 |
| 多平台与控制面 | **D7, D19–D21** | Android + macOS Apple Silicon 双端直接分发（暂不做 Linux 桌面、暂不上 Play）；纯 Nix Flake 构建工厂；`core/`（Rust + UniFFI + `wasmi`）托管跨端纯逻辑、文件事务、传输调度解码与沙箱插件运行时，平台层只保留进程/窗口/输入/COW/GPU/原生网络；跨端统一无 `format` target manifest 与 `amphora-channel-v1` 签名通道 |
| 商店与设置 | **D3, D15** | 核心仓库零第三方商店协议与账号逻辑；D15 四层设置覆盖与界面覆盖提示 |

---

## 四、`docs/research/` 文档生命周期表

| 生命周期 | 文档 | 定位与职责 |
|---|---|---|
| `ACTIVE` | [`12-REWRITE-DESIGN.md`](research/12-REWRITE-DESIGN.md) | 已拍板架构决策（D1–D21）与底层机制理由 |
| `ACTIVE` | [`13-SETTINGS-CATALOG.md`](research/13-SETTINGS-CATALOG.md) | 全部用户可见设置项、默认值、理由与 D15 覆盖契约 |
| `ACTIVE` | [`17-PLUGIN-ARCHITECTURE.md`](research/17-PLUGIN-ARCHITECTURE.md) | 插件体系契约：AIDL v1.0、`.apkg` Wasm 沙箱终局方向、缺口与来源重映射 |
| `ACTIVE` | [`21-AUDIT-AND-PENDING-TRACKER.md`](research/21-AUDIT-AND-PENDING-TRACKER.md) | **唯一可执行待办池**：`amphora-core` 切片、代码缺陷队列与中期技术债 |
| `ACTIVE` | [`24-ENGINEERING-CONTROL-AND-EXECUTION-PLAN.md`](research/24-ENGINEERING-CONTROL-AND-EXECUTION-PLAN.md) | Vibe Coding 工程治理、多模型评审节奏与分阶段路线 |
| `ACTIVE` | [`25-E1-STEAM-EXPERIMENT-CONTRACT.md`](research/25-E1-STEAM-EXPERIMENT-CONTRACT.md) | Stage E1 冻结契约、七条硬判据与实测记录 |
| `ACTIVE` | [`UI-DESIGN-SYSTEM.md`](UI-DESIGN-SYSTEM.md) | `:ui` 组件、Token、动效、顶栏预算与输入法焦点契约 |
| `PLAYBOOK` | [`22-MACOS-AMFI-SIP-DEV-GUIDE.md`](research/22-MACOS-AMFI-SIP-DEV-GUIDE.md) | macOS Apple Silicon 开发期 SIP / AMFI / 4K 页实操手册 |
| `DESIGN OPTION` | [`26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md`](research/26-GOOGLE-PLAY-DISTRIBUTION-FEASIBILITY.md) | Google Play `play` flavor 合规架构、15% 纯赞助与 Carbon 红队审校备档（当前未启用） |
| `REFERENCE` | [`14-MALI-GPU-EVALUATION.md`](research/14-MALI-GPU-EVALUATION.md) | Mali / PanVK / Vulkan Wrapper 实测记录与翻译器投入边界 |
| `REFERENCE` | [`15-STEAM-INTEGRATION-RESEARCH.md`](research/15-STEAM-INTEGRATION-RESEARCH.md) | 外部游戏库与 Steam 集成协议调研参考 |
| `REFERENCE` | [`16-SDK-PUBLIC-API-AUDIT.md`](research/16-SDK-PUBLIC-API-AUDIT.md) | `:sdk` 公开 API 审计基线（门禁 G1 闭环快照） |
| `REFERENCE` | [`18-CORE-CODE-AUDIT.md`](research/18-CORE-CODE-AUDIT.md) | 早期四模块代码深度审计快照 |
| `REFERENCE` | [`19-CLOUD-SYNC-DESIGN.md`](research/19-CLOUD-SYNC-DESIGN.md) | 无状态云存档同步与冲突安全设计 |
| `REFERENCE` | [`20-IDROID-COMPARISON-AND-BACKLOG.md`](research/20-IDROID-COMPARISON-AND-BACKLOG.md) | 竞品对比与底层增强项清单 |
| `AUDIT / HYPOTHESIS` | [`23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md`](research/23-ANDROID-RUNTIME-OPTIMIZATION-AUDIT.md) | Android 底层运行时瓶颈重审、Target 边界与限时实验设计 |

---

## 五、关联仓库分工

| 仓库（本地目录） | 职责边界 |
|---|---|
| `amphora-build/amphora`（`amphora-steam`） | Android `:sdk` / `:ui` / `:app` / `:sample` / `:plugin-*`、`core/`（`amphora-core`）、`macos/`（`AmphoraKit` + `amphora-cli`）、文档与测试工具 |
| `amphora-build/amphora-engine`（`amphora-engine`） | 纯 Nix Flake 跨平台运行时构建工厂（Android Bionic + macOS Apple Silicon），`pins.json` 锁全量上游 |
| `amphora-build/amphora-cache`（`amphora-cache`） | Cloudflare Worker + R2 Ed25519 签名通道（Runtime / Fixes / Fossilize 着色器云） |
| `amphora-build/proton-wine`（`wine-arm64ec`） | Android ARM64EC Wine 源码分支（`amphora/exp-11.0-20261123b`） |
| `amphora-build/wrapper-bionic`（`wrapper-bionic`） | 非 Adreno 设备 Vulkan Wrapper 甜点区实现 |
| `amphora-build/amphora-plugin-itch` / `depotcore/depotcore` | 独立外部商店 Companion APK 插件仓库 |
