# 25 · Stage E1（Steam 七条判据硬实验）冻结契约与止损预算

- 生效日期：2026-12-20（Stage P `1732390` 三条 CI 全绿 + Fable 5.2 独立复盘与 Y700 真机探针完成之后）
- 当前状态（2026-12-20）：**无账号 Wasm 商店实验轨道（Account-Free E1）已全部验证完成并落地生产宿主（`714d3be` / `a5a12ee` / `bdb3203`）**；**账号态在线流（长连接扫码/重登/心跳/断网恢复、宿主 Wasm 认证 UI、`depotcore` 交替吞吐 A/B 与账号录制回放）延后至下一主线拍板**（见 [`24`](24-ENGINEERING-CONTROL-AND-EXECUTION-PLAN.md)）。
- 依据文档：[`2026-12-19-fable-deep-architecture-review.md`](../conversations/2026-12-19-fable-deep-architecture-review.md)（§3.10、§5.4、P1–P5）、[`2026-12-20-fable-stage-p-and-e1-review.md`](../conversations/2026-12-20-fable-stage-p-and-e1-review.md)
- 目标：用硬实测回答「复杂商店下载与启动准备是否应进入 `wasmi` 零导入沙箱插件体系」，并决定长期架构归宿。

---

## 一、止损预算（标准档，开工前锁定，超限不延期）

- **总预算上限**：**12 个代理工作会话** 或 **7 个日历日（2026-12-20 至 2026-12-27）**，以先到为准。
- **中途检查点**：
  1. **第 1 步结束**：core 非阻塞事件投递驱动器 + 通用 WebSocket / Timer + macOS 跑通 Steam 会话（扫码登录、令牌入槽、重登、10 分钟心跳、断网恢复）。若被迫引入同步宿主导入（推翻 P2）或超出冻结清单 > 2 种，立即按不通过止损。
  2. **第 3 步结束**：macOS 端完整下载测试游戏，并与 Y700 `depotcore` 目录树逐文件 SHA-256 比对一致；同步评估手写逻辑代码量走势是否触发判据 #6 上限。
- **当前进度**：2026-12-20，**无账号 Wasm 商店实验轨道已完成并实机闭环**（`714d3be` + `a5a12ee` + `bdb3203`）：已验证 `:sdk` / `:plugin-api` / `:sample` 零漂移、协议分支 `44 <= 44`、核心 0 C 依赖、APK 0 `.wasm`、Y700 20× `am force-stop` 530 文件逐字节一致性与 259 MiB 息屏 FGS 安装 + 120 FPS Vulkan 实机启动。账号态在线流与 Wasm 认证 UI（`PromptAuth`）已延后至下一主线决策。

---

## 二、范围边界（E1 明确包含 / 不包含）

- **包含**：
  - 第 0 步：修复 Stage T 数据面瓶颈（T-1..T-4）+ 补齐 `:sdk` OkHttp 5.3.2（256 KiB 聚合过桥 + HTTP/2 连接池 + WebSocket 能力基础）+ 冻结 20 事件 / 22 效果契约与重标定沙箱限额 + 建立 Android 真机调试入口 + Y700 `depotcore` 基线测量。
  - 第 1–5 步：甲（长连接会话/扫码/重登/10 分钟心跳/断网恢复）、乙（清单获取/解密/解析/产出分块作业 + 大清单只解析不下载探针）、丙（core 分块搬运完整个游戏）、丁（与 `depotcore` 逐文件哈希对照）、戊（20 次随机强杀重启续传收敛）、己（甲+乙录制并在无网 CI 确定性回放）。
- **明确不包含（留待 E1 通过后的迁移阶段）**：
  - 账号密码登录、完整游戏库与搜索、Steam Cloud 云存档、启动期资产（`auth.bin` / 启动前断连）、增量更新与旧文件清理、App 正式 UI 接线、修改旧外部 `depotcore` / `amphora-plugin-itch` APK 仓库。

---

## 三、冻结的插件事件 / 效果清单（判据 #4 基线：20 事件 + 22 效果 = 42）

开工前锁定于 `core/amphora-plugin-proto/proto/amphora_plugin_v1.proto` 并由单测强制校验分支数：

- **Host → Plugin 事件（20 种）**：
  - Stage P 既有（15 种）：`Init`、`KvValue`、`SecretStatus`、`StartAuth`、`AuthSubmitted`、`SignOut`、`ListGames`、`SearchGames`、`ListFeedGames`、`GetGame`、`StartInstall`、`CancelOperation`、`HttpResponse`、`TransferDone`、`SourceAuthExpired`。
  - Stage E1 冻结新增（5 种，对应 §3.10）：`WsOpened`、`WsMessage`、`WsClosed`、`TimerFired`、`SecretValue`。
- **Plugin → Host 效果（22 种）**：
  - Stage P 既有（15 种）：`SetPluginStatus`、`KvGet`、`KvPut`、`KvDelete`、`SecretCheck`、`SecretDelete`、`HttpRequest`、`PromptAuth`、`CatalogPageResult`、`GameDetailResult`、`RunArchiveJob`、`UpdateTransferSource`、`InstallComplete`、`OpComplete`、`OpFailed`。
  - Stage E1 冻结新增（7 种，对应 §3.10）：`WsConnect`、`WsSend`、`WsClose`、`SetTimer`（`delay_ms == 0` 表示撤销）、`SecretPut`、`SecretGet`、`RunTransferJob`（紧凑 T-5 编码：作业级密钥 + 原始 20 字节哈希 + URL 模板）。
- **Stage E1 实测追加（`bdb3203`，精确压线至判据 #4 上限 44）**：
  - 事件 +1（#21）：`PrepareLaunchEvent`（配 `CAP_LAUNCH_PREPARE = 32`、PE + AnyCPU `.NET` 架构探测与持久 `runtime_files` 列表）
  - 效果 +1（#23）：`PrepareLaunchResultEffect`（受保护启动环境变量过滤、运行期配置原子写删；另复用 `RunArchiveJobEffect` 支持纯 Rust `.7z` 解压至插件 `runtime_dir`）
  - 合计：**21 事件 + 23 效果 = 44**，由 `amphora-plugin-proto` 单测强制断言 `<= 44`。
- **不计入新种类的字段追加**：
  - `PluginEvent.now_epoch_ms`（宿主确定性时钟，P-6）
  - `InitEvent.host_protocol_version`（协议版本协商，P-5）与 `InitEvent.rng_seed`（确定性 32 字节随机种子，P-6）
  - `PromptAuthEffect.qr_url`、`PromptAuthEffect.allow_updates`（二维码展示与轮换刷新）
  - `UpdateTransferSourceEffect.url_query`（CDN 查询串令牌后缀，T-4）
  - `PluginPackageManifest.min_host_protocol_version`（P-5）与 `PluginPackageManifest.allow_secret_read`（P-4，安装时显式告知用户）

---

## 四、七条硬判据与通过线（全部通过才算 E1 通过）

| # | 判据（已定稿） | 测量方法 | 通过线 |
|---|---|---|---|
| 1 | Y700 同游戏同网络，新路径吞吐 ≥ `depotcore` 90% | `tools/device/e1-throughput.sh <appId>`，旧-新交替各 3 轮，清空安装目录、插电、同 Wi-Fi，量端到端墙钟时间 | 新路径中位数耗时 ≤ 旧路径中位数 ÷ 0.9 |
| 2 | 目录树逐文件 SHA-256 完全一致；20 次随机强杀全收敛 | 双端目录树 `sha256sum` `diff`；Android `am force-stop` / macOS `kill -9` 随机强杀 20 次重启续传 | `diff` 为空；20/20 收敛；累计下载字节 ≤ 游戏体积 × 1.15 |
| 3 | 宿主与 core 源码零 Steam 域名/消息名 | 区分大小写 `rg` 扫描 `core/amphora-core/src`、`core/amphora-plugin-proto`、`sdk/src/main`、`macos/AmphoraKit`、`macos/amphora-cli`、`plugin-host/src/main`、`plugin-api/src/main`、`app/src/main`、`ui/src/main` | 0 命中（准入通用解码器名与既有兼容库字段 `steam_app_id` 除外） |
| 4 | 超出冻结清单的事件/效果种类 ≤ 2 | `amphora-plugin-proto` 单测解析 `.proto` 统计 `oneof payload` 分支数 | 事件 + 效果合计 ≤ 44（基线 42） |
| 5 | 插件包 ≤ 2 MiB；登录解释器 CPU < 1 s；E1 清单处理在 Y700 < 2 s | `stat` 查 `steam.wasm` 字节数；会话统计记录解释器墙钟累计耗时 | 三项全部满足；大清单探针（CS2 AppID `730`）实测数如实报告 |
| 6 | 插件「会话 + 清单」手写逻辑代码量 ≤ 3,500 行 | 统计 `core/plugins/steam/src/{session,auth,content,manifest}*.rs`（排除测试模块与手写 protobuf 消息定义文件） | ≤ 3,500 行 |
| 7 | 甲 + 乙录制在无网络 CI 确定性回放通过 | `amphora-cli plugin replay --wasm steam.wasm --transcript ...` 接入 `core.yml` | 退出码 0，逐字节一致；录制后立即登出吊销令牌 |

---

## 五、实测标的与权限记录

- **大清单解析探针（只拉清单，不下载游戏）**：CS2（AppID `730`）。
- **完整下载与吞吐 A/B 游戏（3–8 GB、建议 5,000+ 文件免费游戏）**：待第 0 步真机基线前由用户指定名称或 AppID。
- **测试账号与令牌录制**：用户已确认按浏览器模型允许 Steam 插件在安装时显式授权读写自己保存的刷新令牌原值；录制样本录完立即登出吊销；账号安排（测试小号 / 主号）待真实扫码前与用户确认。
- **Android 网络栈**：`:sdk` 引入 `com.squareup.okhttp3:okhttp:5.3.2`（对齐 `depotcore`，同步提供 WebSocket 与 HTTP/2 连接池，不改变 `:sdk` 公开 Kotlin API 表面）。
- **沙箱限额重标定（E1）**：内存硬顶 `128 MiB`（默认 `8 MiB`）、事件/单批效果/HTTP 响应上限 `32 MiB`、单次 fuel 默认 `2_500_000_000`（Y700 ≈ 0.5 s）硬顶 `25_000_000_000`（Y700 ≈ 5 s）、`wasm-release` 切换 `opt-level = 3`。

---

## 六、触发止损时的降级路径

- 第 0 步修完 Stage T 后合成负载仍明显慢 → 按 C4 将循环上移宿主，推迟 E1。
- 第 1 步模型撑不住或被迫同步导入 → Steam 在 Android 长期保持 APK，驱动器改造若已惠及 `itch` 则保留，沙箱服务轻插件。
- 仅 #1 不过 → 给一次 Stage T 定向修复重测；仍不过按 C4 退路。
- 仅 #6 不过 → 向用户汇报实际行数，决定接受并迁移或 Android 保持 APK + 桌面端将已写 Rust 状态机编成原生子进程。
- 任何结果下，Stage T T-1..T-4 修复、OkHttp + 256 KiB 聚合过桥、限额重标定与协议版本协商均长期保留。

---

## 七、实测记录（随步骤递增）

### 第 0 步（2026-12-20，会话 1 / 12）
- **Y700 `HA262AAH`（Android 16 / f2fs）**：
  - T-1 5,000 × 4 KiB 小文件（100 目录，8 worker）：**`1,283–1,370 ms`（`3,651–3,898 files/s`）**（修复前基线 `347 files/s`，提升 **10.5–11.2×**）。
  - T-2 OkHttp 5.3.2 + 256 KiB JNA 合并（32 × 1 MiB，8 KiB TCP 分片，8 worker）：**`164.3 ms`（`194.8 MiB/s`）**，`jna_writes = 128`（修复前 4,096，下降 **32×**）。
  - ARM64 `wasmi 2.0.6` + Keystore AES-256-GCM + `WasmPluginDebugActivity` `selftest`：全部 PASS；`smoke.sh` **9/9 PASS（27 s）**。
- **M4 Pro（macOS）**：
  - T-1 2,000 小文件（debug，8 worker）：**`143 ms`（`13,986 files/s`）**（修复前 `81 files/s`，提升 ~172×）。
  - `amphora-core` **45/45** + `amphora-plugin-itch` **3/3** + `amphora-plugin-proto` **2/2** + `macos/smoke.sh` **20/20** PASS；`amphora_plugin_itch.wasm`（`-O3`）`374,180 B`；`libamphora_core.so`（arm64-v8a stripped）`3,494,160 B`；判据 #3 零 Steam 泄漏；Release APK 0 `.wasm` & 0 `WasmPluginDebugActivity`。
- **待补项（随账号态轨道延后）**：用户决定是否启动账号态在线流后，再采集 Y700 `depotcore` 3 轮同游戏吞吐 A/B（判据 #1）与账号录制无网回放（判据 #7）。

### 无账号 Wasm 商店实验闭环（2026-12-20，`a5a12ee` + `bdb3203`）

- **架构与门禁硬指标（全部通过）**：
  - **接口零漂移与 APK 洁净度**：`:sdk` / `:plugin-api` / `:sample` 公开面零漂移；Debug/Release APK 含 **0 个 `.wasm`**；`amphora-core` 保持 **0 C 构建依赖**（含新增纯 Rust `sevenz-rust2` 0.28.0 `.7z` 抽提）；
  - **判据 #3（零私有商店/协议泄漏）**：宿主与 `amphora-core` / `amphora-plugin-proto` 零私有插件名、非官方运行期名或第三方镜像域名；
  - **判据 #4（协议分支预算 ≤ 44）**：追加 `PrepareLaunchEvent` + `PrepareLaunchResultEffect`（`CAP_LAUNCH_PREPARE = 32`）后合计 **21 + 23 = 44**，`amphora-plugin-proto` 单测强制锁死上限 `≤ 44`；
  - **判据 #5（体积）**：无账号私有 E1 Wasm 商店插件 `.apkg` 整包 **`214 KB`**（远低于 2 MiB 门禁）；
  - **代码评审**：Gemini Carbon 独立冷审 **6 High / 5 Medium / 2 Low** 全部裁决并修复闭环；macOS `amphora-cli` 新增 `install-bundle` / `prepare-launch`，`./macos/smoke.sh` **20/20 Swift 6 PASS**。
- **判据 #2 实测（`a5a12ee` — 并发传输与强杀收敛）**：
  - 接入 `RunTransferJob` + 双宿主 `PluginWorkRunner`、禁止头黑名单、大小写不敏感已提交路径收敛、稀疏/零分片处理与每 4 MiB / 2 s checkpoint 刷盘；
  - Y700 `HA262AAH` 实机下载中途执行 **20× `am force-stop`** 强杀重启续传循环，全部收敛且 **530 个文件逐字节一致性（byte-for-byte parity）通过**；`tools/device/smoke.sh` **9/9 PASS（28 s）**。
- **Android 生产化与 Y700 端到端实测（`bdb3203`）**：
  - `:plugin-host` 落地 **AIDL + Wasm 双传输** 与 `WasmDownloadService`（`dataSync` 前台服务，保障 Android 16 息屏下载存活）；`:app` 商店 Tab 落地 `.apkg` 选择器与 Ed25519 公钥 / 网络域名 / 密钥读取确认弹窗；`fetch_allowed_url` 统一走 `allowed_domains` 校验；
  - **Y700 `HA262AAH` 全链路实测（私有 E1 无账号 Wasm 商店插件）**：应用内安装 **214 KB `.apkg`** → 封面 **9/9** 缓存命中 → 经 FGS **跨息屏 179.5 s 完整安装 259 MiB 真实游戏** → 首次启动 **3.3 s** 完成冷态 `.7z` 离线启动运行期归档部署（`PrepareLaunch` + PE/AnyCPU `.NET` 探测 + 受保护 env 过滤）→ **6.0 s** 进入 Vulkan 3D 画面，稳跑 **120 Hz / 8.33 ms** 帧步调；`tools/device/smoke.sh` **9/9 PASS（27 s）**。
- **下载吞吐诊断与后续收敛（2026-12-20）**：
  - 针对上述 259 MiB 耗时 179.5 s（均速 `1.46 MiB/s`）做真机逐节点探测，确认瓶颈不在本地写盘或 Wasm 解释器，而在 **单区域慢 CDN 选源（实测 `0.55–0.76 MiB/s`）+ 无运行时按速降权 + 默认 `WASM_INSTALL_WORKERS = 6` 偏低**；同步验证放开明文 HTTP 收益很小（不放开），亦暂不在宿主引入 TLS `ClientHello` Socket 分片。
  - 已将 ~50 行 `TransferSession` **EWMA 吞吐自适应选源**与 `WASM_INSTALL_WORKERS` 提至 `10–12` 记入 [`21`](21-AUDIT-AND-PENDING-TRACKER.md)，作为启动正式判据 #1（与 `depotcore` 交替吞吐 A/B）前的直接前置项。
- **明确延后项（归入下一主线三选一决策）**：
  - 账号态在线 Steam 协议流（WebSocket 扫码登录、10 分钟心跳、断网恢复、判据 #7 账号录制回放）、宿主通用 Wasm 认证 UI（`PromptAuth` 表单/二维码）、以及与 `depotcore` 同游戏 3 轮交替吞吐对比（判据 #1）暂不继续投入，待用户拍板下一主线后再决定是否启动。
