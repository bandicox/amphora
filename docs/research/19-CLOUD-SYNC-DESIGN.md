# 19. 云存档（`CLOUD_SYNC`）与离线 SteamID 设计方案

> 结论先行：
> 1. **边界**：`:sdk` 保持零商店协议与零账号概念；`:plugin-api` 严格只追加无状态 `CLOUD_SYNC` 契约；`:plugin-host` 提供受控多根 `CloudSaveFileBroker`、覆盖前快照保护与生命周期编排；Steam Cloud 协议全部落在独立插件 `depotcore`（走 JavaSteam `1.8.0` Batch Cloud API 直连 Valve，零中转）。
> 2. **覆盖面**：同时支持 **Auto-Cloud（`ufs.savefiles`）** 与 **`ISteamRemoteStorage`（`root=0`）**，覆盖 `ONLINE_DOCKHOST`、`OFFLINE_COLDCLIENT`、`DIRECT` 三种模式。已实测 Y700 上 `dockhost-x86_64.exe` 与 `valve-steam/logs/cloud_log.txt`，确认 `dockhost` 自身**不做**游戏云同步（仅对游戏执行 `init`），由插件统一接管不会产生双写冲突。
> 3. **SteamID 归属**：`depotcore` 登录后已自动写入真账号 `steamId64`（与 PC 存档头和云存档路径一致）；无账号离线插件默认回退固定占位 ID（`76561197960287930`），需提供用户可配置 SteamID64 以便导入 PC 绑定 ID 的存档。

---

## 一、硬性不变式（先定红线，防止复杂度失控）

云存档一旦写坏或误删，用户损失不可逆。以下 6 条为设计硬约束，任何阶段不得妥协：

| # | 不变式 | 落地机制 |
|---|---|---|
| **I1** | **永不静默丢档** | 严格三方对比（Base / Local / Remote）；双端均有改动或首次同步本地非空且 SHA-1 不同，一律返回 `CONFLICT` 交给用户二选一。 |
| **I2** | **覆写前必有本地逃生舱** | 选 `KEEP_REMOTE` 或云端将覆写本地已有文件前，宿主自动备份受影响文件至 `userdata/<prefix>/.amphora-cloud-conflict/<ts>/`（保留最近 3 份）。 |
| **I3** | **原子落盘、零半截文件** | 下载先写同目录 `.amphora-sync.part`，校验 SHA-1 通过后再原子 `rename`；`cloud-state/<appId>.json` 采用临时文件 + 原子替换。 |
| **I4** | **严格沙箱与防篡改** | 宿主侧 `CloudSaveFileBroker` 用 `SandboxPath` 防 `..`/符号链接逃逸；`game/` 根**禁止**写/删可执行与脚本后缀（`.exe/.dll/.so/.sys/.bat/.cmd/.ps1/.msi`）；同步结束立刻吊销 Broker。 |
| **I5** | **身份与路径同源** | 游戏中 `GetSteamID()` 看到的 ID 必须与 `ufs.savefiles` 路径变量（`{64BitSteamID}` / `{Steam3AccountID}`）展开的 ID 严格一致；若用户在高级设置手动覆写了不同 ID，须显式告警并阻止串号同步。 |
| **I6** | **离线与异常绝不阻断游玩** | 无网、CM 断连、超时或非冲突错误均降级为可跳过/后台补传（记 `pendingUpload`），不卡死游戏启动；用户可随时在同步进度条点击「跳过」。 |

---

## 二、GBE SteamID 现状与可配置策略

### 2.1 为什么游戏会看 SteamID
1. **目录绑定**：大量游戏与 Steam Auto-Cloud 规则在路径中嵌入 `{64BitSteamID}`（17 位，如 `76561198...`）或 `{Steam3AccountID}`（32 位，如 `1142443950`）。
2. **存档头校验**：FromSoft（Elden Ring / Dark Souls / Sekiro）、Capcom（Monster Hunter 系列）等在存档文件头内嵌/校验 `ISteamUser::GetSteamID()`，ID 不匹配会直接报“存档损坏 / 无法读取”。
3. **`ISteamRemoteStorage` 分桶**：`ONLINE_DOCKHOST` 下真 `steamclient64.dll` 按 `Steam3AccountID` 落盘到 `valve-steam/userdata/<accountId>/<appId>/remote/`。

### 2.2 现有代码核实与配置设计

| 插件 | 当前写入的 `account_steamid` | 问题 | 设计方案 |
|---|---|---|---|
| **`depotcore`**（已登录） | `SteamPluginService.kt:318-325` 已自动传入**真实登录账号 `steamId64`**（及昵称） | 已与 PC 一致；不需要普通用户手动填写 | **默认自动跟随登录账号**。在 `SteamSetupActivity` 离线模式高级区提供可选「自定义离线 SteamID64」（默认空 = 跟随账号）；若填写了与登录账号不同的 ID，给出强提醒并对该游戏停用自动云同步以防串号。 |
| **`depotcore`**（未登录） | 回退 `76561197960287930`（`Player`） | 若未登录但导入 PC 存档，ID 会对不上 | 同上，未登录时可填自定义 SteamID64。 |
| **无账号离线插件**（第三方） | 无参默认回退 `76561197960287930`（`Player`） | 无法直接读取从 PC 导入的绑定 SteamID 的存档 | 在插件设置页提供「离线 SteamID64 / 玩家昵称」（默认 `76561197960287930` / `Player`，校验合法 Individual SteamID64 范围 `76561197960265728..76561202255233023`）。 |

> **边界守约**：SteamID 属于商店插件身份，不进入 Amphora `:sdk` 的 `SettingsCatalog`；修改自定义 SteamID 时只影响后续启动，不自动迁移或删除旧目录存档。

---

## 三、两条云存档机制 × 三种启动模式映射

### 3.1 `dockhost` 实机实证结论
已实测 Y700 上 `files/amphora/plugin-host/runtime/io.github.depotcore.steam/valve-steam/logs/cloud_log.txt` 与 `dockhost-x86_64.exe` 符号：
- `steamclient64.dll` 仅对 Steam 自身 `AppID 7`（`sharedconfig.vdf`）跑了 `init → eval → down`；
- 对游戏（如 `AppID 588430`）只跑到 `Starting sync (init,)` / `Init cache request complete`，无 `eval` / `down` / `up`；`dockhost` 监听到 `launch-game-ended` 后直接 `shutdown`。
- **结论**：三种启动模式（`ONLINE_DOCKHOST` / `OFFLINE_COLDCLIENT` / `DIRECT`）统一由 `depotcore` 的 `CLOUD_SYNC` 负责启动前拉取与退出后上传，**不会双写打架**。

### 3.2 路径映射表（宿主 `CloudSaveFileBroker` 虚拟根）
Y700 实测 Wine 前缀外 `userdata/<prefix>/` 固定使用用户名 `steamuser` 与 `Public`。`:plugin-host` 暴露 **8 个通用虚拟根**（零 Steam 专属逻辑）：

| 虚拟根（插件可见） | 宿主真实目录 | 对应 Steam Cloud `root` |
|---|---|---|
| `documents/` | `<userdata>/steamuser/Documents/` | `WinMyDocuments`（及 `MacDocuments` 经 Windows override） |
| `appdata_local/` | `<userdata>/steamuser/AppData/Local/` | `WinAppDataLocal` |
| `appdata_locallow/` | `<userdata>/steamuser/AppData/LocalLow/` | `WinAppDataLocalLow` |
| `appdata_roaming/` | `<userdata>/steamuser/AppData/Roaming/` | `WinAppDataRoaming` |
| `saved_games/` | `<userdata>/steamuser/Saved Games/` | `WinSavedGames` |
| `public_documents/` | `<userdata>/Public/Documents/` | `WinPublicDocuments` |
| `game/` | `<gameDir>/`（禁写/删可执行后缀） | `gameinstall` |
| `runtime/` | `plugin-host/runtime/<pluginId>/`（插件自有持久目录） | 仅用于 `ONLINE_DOCKHOST` 下的 `ISteamRemoteStorage` |

### 3.3 `ISteamRemoteStorage`（`root = 0`，云端无 `%...%` 前缀）按启动模式落盘
因为 `:plugin-host` 提供了通用的 `appdata_roaming/` 和 `runtime/`，**路径分流完全留在 `depotcore` 内部**：

| 启动模式 | `root = 0` 本地映射路径（相对 `CloudSaveFileBroker`） | 额外处理 |
|---|---|---|
| **`ONLINE_DOCKHOST`** | `runtime/valve-steam/userdata/<steam3Id>/<appId>/remote/` | 启动前下载写入 `remote/` 后，删除陈旧 `runtime/valve-steam/userdata/<steam3Id>/<appId>/remotecache.vdf`，让 `steamclient64.dll` 重新 `init` 索引新文件；退出后扫描 `remote/` 上传。 |
| **`OFFLINE_COLDCLIENT`** | `appdata_roaming/GSE Saves/<appId>/remote/` | `gbe_fork` 原生读写此目录，天然在前缀外 `userdata/` 中，重建前缀不丢。 |
| **`DIRECT`** | 不映射（无 Steamworks API 宿主） | 仅同步 Auto-Cloud 规则；若云端存在 `root=0` 文件，记录为未映射提示，不强行落盘也不误删。 |

> **模式切换自动迁移**：当玩家把某游戏从 `OFFLINE_COLDCLIENT` 切到 `ONLINE_DOCKHOST`（或反向），只要上次退出已上传云端，下次启动前会自动按新模式目录拉取，天然跨模式同步。

---

## 四、`:plugin-api` 协议扩展（严格只追加，向后兼容 v1.0 / v1.1）

### 4.1 能力位与方法
- `Capability.CLOUD_SYNC = 16`（已预留于 `17 §6.3`）。
- 在 `IGameSourcePlugin.aidl` 末尾追加方法 #12（不改动既有编号）：
  ```aidl
  SyncResult syncSaves(
      in SyncRequest req,
      IFileBroker saves,
      @nullable ISyncProgress progress
  );
  ```
- 配套轻量 `oneway` 进度接口（解决 50–300 MB 大存档如《戴森球计划》同步时无进度感的问题）：
  ```aidl
  oneway interface ISyncProgress {
      void onProgress(int phase, int doneFiles, int totalFiles,
                      long doneBytes, long totalBytes, @nullable String currentFile);
  }
  ```
- **零新方法取消机制**：`SyncRequest` 携带宿主创建的只读端 `ParcelFileDescriptor cancelSignal`（与 `openArtwork` 管道取消同构）；用户点「跳过」时宿主关闭写端 + 吊销 `saves` Broker，插件在每个文件/分块边界轮询即刻安全中止。

### 4.2 Parcelable 结构（零 `Bundle`，严格 `< 64 KB`）
- **`SyncRequest`**：
  - `String sourceGameId`
  - `int direction`：`DIRECTION_DOWNLOAD = 1`（启动前）/ `DIRECTION_UPLOAD = 2`（退出后）/ `DIRECTION_MANUAL = 3`（双向手动）
  - `int resolution`：`RESOLUTION_AUTO = 0` / `RESOLUTION_KEEP_LOCAL = 1` / `RESOLUTION_KEEP_REMOTE = 2`
  - `boolean allowMetered`（对齐计费网络保护）
  - `@nullable ParcelFileDescriptor cancelSignal`
- **`SyncResult`**：
  - `int status`：`STATUS_UP_TO_DATE = 0` / `STATUS_SYNCED = 1` / `STATUS_CONFLICT = 2` / `STATUS_SKIPPED_OFFLINE = 3` / `STATUS_SKIPPED_UNSUPPORTED = 4` / `STATUS_SKIPPED_CANCELLED = 5` / `STATUS_PENDING_UPLOAD = 6` / `STATUS_ERROR = 7`
  - `int downloadedFiles`, `int uploadedFiles`, `int deletedFiles`, `long bytesTransferred`
  - `long syncedAtEpochMs`
  - `@nullable String message`（展示用简短错误/原因）
  - `SyncSideSummary localSummary` / `SyncSideSummary remoteSummary`（冲突时展示：文件数、总字节、最新修改时间、来源设备名 `machineName`）
  - `List<SyncConflictItem> conflicts`（最多返回前 16 条差异路径摘要：`relPath`、`localBytes`、`localMtimeMs`、`remoteBytes`、`remoteMtimeMs`）

### 4.3 信号量隔离
`:plugin-host` 为 `syncSaves` 使用**独立的按 `gameId` 互斥锁 + 独立同步并发槽（上限 2）**，绝不与目录浏览/封面管道争抢 4 并发信号量，且会话运行中拒绝同一游戏的同步调用。

---

## 五、`depotcore` 同步引擎与 Valve Batch Cloud 协议

### 5.1 模块拆分（纯 Kotlin 核 + 薄 IO 壳）
1. **`:depotcore-core`（纯 JVM，零 Android/网络依赖，100% 单测覆盖）**：
   - `SteamCloudConfig`：补齐 `ufs.quota`、`ufs.maxnumfiles`、`ufs.savefiles[]`（含 `rootoverrides`、`platforms`）。
   - `SteamCloudPathMapper`：
     - 展开 `{64BitSteamID}`、`{Steam3AccountID}`、正反斜杠归一化、大小写不敏感匹配与 glob（`*` / `?` / `recursive`）。
     - 双向互转 **Valve 云端路径**（如 `%WinAppDataLocalLow%Youthcat Studio/Dyson Sphere Program/Save/slot1.dsv` 或无前缀 `save0.sav`）↔ **Broker 虚拟路径**（`appdata_locallow/Youthcat Studio/...` 或 `remote` 对应目录）。
   - `CloudSyncPlanner`（纯函数三方状态机）：输入 `(base: CloudSyncState?, local: List<LocalFileEntry>, remote: RemoteChangelist, direction, resolution)`，输出确定性 `SyncPlan(downloads, uploads, remoteDeletes, localDeletes, conflicts)`。
2. **`:depotcore-steam`（JavaSteam `1.8.0` `in.dragonbra.javasteam.rpc.service.Cloud`）**：
   - **拉取清单**：`getAppFileChangelist(appId, syncedChangeNumber = 0)`（全量快照避免服务端 delta 截断；若 `current_change_number == base.changeNumber` 且本地无变更，0 下载直接 `UP_TO_DATE`）。过滤 `platforms_to_sync`（Windows / All）与 `persist_state`（`Persisted` vs `Deleted`/`Forgotten`）。
   - **下载单文件**：`clientFileDownload(appId, filename)` → OkHttp GET（附带 `request_headers`）→ 若 `encrypted == true` 调用 `getClientEncryptionKey()`（会话内缓存）并用 JavaSteam 内置 `CryptoHelper.symmetricDecrypt` 解密 → 若 `file_size != raw_file_size`（或 gzip/zip 魔数）解压还原 → 校验 **SHA-1 == `sha_file`** → 写 `.part` + 原子 `rename`。
   - **上传批次（Batch API）**：
     1. 校验配额（`clientGetAppQuotaUsage` / `ufs.quota`），超额立即返回明确提示而不破坏云端；
     2. `beginAppUploadBatch(appId, machineName, filesToUpload, filesToDelete, clientId, appBuildId)` 获取 `batch_id` 与新 `app_change_number`；
     3. 逐个执行 `clientDeleteFile(..., uploadBatchId = batchId)`（仅针对 Base 中存在且本次明确删除的文件）；
     4. 逐个执行 `clientBeginFileUpload(..., canEncrypt = false, uploadBatchId = batchId)` → 按 `block_requests[]` 顺序执行 HTTP PUT/POST（完整支持 `block_offset`/`block_length` 与 `explicit_body_data`，兼容 AWS S3 / Azure Blob / Cloudflare R2）→ `clientCommitFileUpload(transferSucceeded = true)`；
     5. **`finally` 必调 `completeAppUploadBatchBlocking(appId, batchId, batchEresult)`**：成功传 `EResult.OK`，失败传错误码关闭批次，防止服务端锁住 batch；
     6. 成功后原子落盘 `cloud-state/<appId>.json`（更新 `lastChangeNumber` 与每个文件的 `sha1/size/mtime`，清 `pendingUpload`）。

### 5.2 三方对比真值表（`CloudSyncPlanner`）

| 场景 | `remoteChanged` (`remoteCN > baseCN`) | `localChanged` (相对 Base 有增改删) | `DIRECTION_DOWNLOAD`（启动前） | `DIRECTION_UPLOAD`（退出后） |
|---|---|---|---|---|
| 均无变化 | 否 | 否 | `UP_TO_DATE`（秒过） | `UP_TO_DATE` |
| 仅云端有更新 | 是 | 否 | 静默下载（含同步云端显式删除） | 返回 `CONFLICT`（极少见：游玩期间另一台设备也传了档） |
| 仅本地有更新（含 `pendingUpload`） | 否 | 是 | 若有 `pendingUpload` 先静默补传；否则不覆盖本地直接放行 | 静默上传（含本地删除） |
| **双端均有改动** | 是 | 是 | **按文件合并检查**：若仅改了互不重叠文件且均无删除可安全合并？**v1 保守策略：整游戏弹 `CONFLICT`**，零合并破坏关联多文件存档的风险！ | 弹/记 `CONFLICT`（保留 `pendingUpload`，下次启动前解决） |
| **首次同步（`base == null`）** | 云端非空 | 本地为空 | 静默下载 | — |
| **首次同步（`base == null`）** | 云端非空 | 本地非空且 SHA-1 不同 | **`CONFLICT`**（让用户选保留本机还是用云端） | **`CONFLICT`** |
| **首次同步（`base == null`）** | 云端非空 | 本地非空且 SHA-1 全同 | 静默建立 Base 基线（`UP_TO_DATE`） | 静默建立 Base 基线 |

> **关键设计取舍（多文件原子性）**：许多游戏的存档由 `save.dat` + `meta.bin` + `world.db` 多个关联文件组成，按单文件自动合并极易拼出前后不一致的坏档。**v1 严格按整游戏维度做冲突二选一（与桌面 Steam 客户端行为完全一致）**，彻底消除多文件撕裂风险。

---

## 六、时序集成与 `:app` 用户体验

### 6.1 精确启动/退出时序（与 `ONLINE_DOCKHOST` 无缝衔接）
```
用户点击启动
  │
  ├─ 1. [若开启云同步 & 插件支持 CLOUD_SYNC]
  │     PluginHost.syncGameSaves(game, DIRECTION_DOWNLOAD, AUTO)
  │     ├─ UP_TO_DATE (< 300ms) / SYNCED / SKIPPED_OFFLINE ─▶ 继续
  │     └─ CONFLICT ─▶ 暂停启动，弹二选一对话框（本地 vs 云端[设备名+时间]）
  │                    ├─ 选本地 ─▶ syncSaves(DOWNLOAD, KEEP_LOCAL) 覆盖云端/推进基线 ─▶ 继续
  │                    ├─ 选云端 ─▶ 宿主备份本地冲突快照 ─▶ syncSaves(DOWNLOAD, KEEP_REMOTE) ─▶ 继续
  │                    └─ 取消 ─▶ 中止启动
  │
  ├─ 2. PluginHost.prepareLaunch(game)
  │     └─ (ONLINE_DOCKHOST 在此时才断开 JavaSteam CM，交给 dockhost)
  │
  ├─ 3. sdk.sessions.launch(...)  ← 游戏运行（期间拒绝任何云同步）
  │
  ├─ 4. SessionFinalizer 确认 wineserver 退出并刷盘完毕
  │
  ├─ 5. PluginHost.cleanupLaunch(prepared)  (删 sessionDir + notifySessionEnded)
  │
  └─ 6. [后台静默] PluginHost.syncGameSaves(game, DIRECTION_UPLOAD, AUTO)
        ├─ SYNCED / UP_TO_DATE ─▶ 更新游戏详情页“上次同步时间”
        ├─ CONFLICT ─▶ 标记状态为“待解决冲突”，下次启动或手动同步处理
        └─ 离线/失败 ─▶ 写 pendingUpload 标记 + 轻提示一次
```

### 6.2 `:app` UI 最小改动面
1. **启动同步提示**：复用 `Launcher` 现有准备阶段展示轻量进度文案（如「正在同步云存档 2/5 · 14.2 MB」）+ 「跳过」按钮；无变更 `< 300 ms` 不闪烁弹窗。
2. **冲突二选一对话框**：对齐现有 `Dialogs.kt` 风格，清晰列出「本机存档（修改时间、文件数、大小）」vs「云端存档（修改时间、来源设备、文件数、大小）」，高亮较新者，底部小字提示「选择云端前会自动备份本机存档」。
3. **游戏详情页（`GameScreen.kt`）**：在「存档」分组（与现有「导出/导入本地备份」相邻）增加「云存档」条目：显示状态（已同步时间 / 待上传 / 冲突 / 未支持）、「立即同步」按钮与该游戏「自动同步」开关（默认开）。

---

## 七、分阶段落地计划与验收门禁

| 阶段 | 仓库与范围 | 验收门禁 |
|---|---|---|
| **阶段 0：离线 SteamID 整理** | `depotcore` 核实登录态自动透传 + 离线高级自定义覆写与防串号守卫（其他离线插件按需补齐 17 位 SteamID64 / 昵称设置项） | JVM 单测 + Lint 全绿 |
| **阶段 1：协议与宿主基座** | `amphora` `:plugin-api`（追加 `CLOUD_SYNC`、`syncSaves`、`ISyncProgress` + `check-plugin-api.sh --update`）、`:plugin-host`（`CloudSaveFileBroker` 8 虚拟根 + 防可执行文件覆盖 + `.amphora-cloud-conflict/` 快照 + 并发锁）、`:plugin-fixture` / `:plugin-tck` 补齐契约测试 | `check-sdk-api.sh` **哈希零变化**；`:sample` 零改动；`:plugin-host` 安全/路径/备份单测全绿；Y700 `plugin-tck.sh` 全绿 |
| **阶段 2：`depotcore` 云引擎** | `:depotcore-core`（`ufs` 完整解析 + `SteamCloudPathMapper` + `CloudSyncPlanner` 三方状态机）；`:depotcore-steam`（JavaSteam `1.8.0` Batch Cloud RPC + AES/gzip + 多块上传 + `cloud-state.json`）；`:app` 实现 `onSyncSaves` + `HostApprovals` 鉴权 | 全分支 JVM 单测（无变更/下载/上传/删除 tombstone/首次冲突/双端冲突/多块上传/AES+gzip/离线 `pendingUpload`/取消中断）全绿 |
| **阶段 3：`:app` 交互接入** | `Launcher` 启动前与退出后挂钩、同步进度与跳过、冲突二选一弹窗、`GameScreen` 云存档状态与手动同步/开关、计费网络保护 | 全量 Gradle CI 门禁绿灯；非 Steam 游戏与未支持插件零感知无回退 |
| **阶段 4：Y700 真账号端到端实测** | Y700 装新版 `:app` + `depotcore`（官方纯净 `m3.27` runtime），挑真实 Steam 游戏（至少 1 款 Auto-Cloud + 1 款 `ISteamRemoteStorage`）测 `ONLINE_DOCKHOST` 与 `OFFLINE_COLDCLIENT` | ① 拉取云端真档进游戏可见进度；② 游玩改档退出自动上传且 `GetAppFileChangelist` `change_number` 前进；③ 清本地前缀再启动完整恢复；④ 人造冲突弹出二选一，选云端后验证 `.amphora-cloud-conflict/` 备份完整；⑤ 断网启动不卡死，联网后补传成功 |
