# 17 · 游戏来源插件协议（Game Source Plugin Protocol v1.0）

日期：2026-12-05（**2026-12-19 终局方向修订**：见文末 §八与新加的「终局方向」说明；本文 §一–§七 仍为当前运行中 Android Companion APK v1.0/v1.1 的现行协议契约）
范围：在 **`:sdk` 冻结 `0.2.0`（16 §5 P5，公开面哈希 `7edaf748…`）、D1（接口等第二实现）、D3（不做完整 Steam 客户端）** 不变的前提下，定义一套让社区**以独立 Companion APK** 实现 Steam / itch.io / GOG / Epic / NAS 等"游戏来源"的协议。本文为 Android APK v1.0/v1.1 现行基线（经 v1.0 API 品味收口：18 方法压至 **7 方法**）；2026-12-19 经三端架构与沙箱实测评审，确立**跨端单一 Wasm 沙箱插件包**为终局北极星（在 Steam 硬实验 E1 通过前，现有 `amphora-plugin-itch` 与 `depotcore` APK 保持不动，不做 AIDL 换 protobuf 的过渡改动）。

---

## 一、核心原则（架构之眼）

> **崩溃是常态：宿主持有全部真相，插件是随时可被杀的无状态翻译器，每个调用都能原样重放并收敛回正确状态。**

Android 跨进程协议 5 年后腐烂，99% 不是功能不够，而是**进程被杀后会话断链**。由此推导出 v1.0 的 10 条硬设计：

1. **形态**：插件 = 独立签名、独立 UID、无桌面图标的 **Companion APK**，经 Android **Bound Service + 结构化 AIDL** 与宿主通信；**不做**进程内 DEX/`.so` 加载。理由在 §二：Keystore 按 UID 硬隔离（Amphora 在技术上无法接触 token）、崩溃隔离、原生库自由（JavaSteam / Go `butler` / Rust 任意）、Android 14+ DCL 只读限制与 Play 政策、以及 AIDL 事务级兼容远比类级二进制兼容稳定。
2. **协议分发**：`build.amphora:amphora-plugin-api`（轻量 AAR，仅含 `.aidl`、生成的桩、`GameSourcePluginService` 基类与 `FileBroker` 包装，零 `:sdk` / `:ui` / Compose / coroutines 依赖，目标 `< 150 KB`），社区一行 Gradle 即可上手；另配 `amphora-plugin-tck`（合规测试套件）与 `plugin-fixture`（`< 200` 行本地 HTTP 示例插件）。
3. **v1.0 极简接口面：仅 7 个方法**：
   - `handshake(HostInfo)` — 可重入，**统一返回状态、账号展示名与 `@nullable PendingIntent setupIntent`**（一次吃掉审批宿主、登录账号、NAS 配置，零 BAL 违规，删掉 4 个 `AUTH` 方法）；
   - `listGames(pageToken, pageSize)` — 同步分页，**单页 ≤ 64 KB**（保护 1 MB 进程全局共享 Binder 缓冲）；
   - `getGame(sourceGameId)` — 详情才填 `variants[]`（列表轻、详情全）；
   - `openArtwork(sourceGameId, kind)` — 立即返回 `ParcelFileDescriptor.createReliablePipe()` 读端，宿主 `close(fd)` 即取消；
   - `startInstall(req, sink, cb)` — **收敛语义**：新装 / 差分更新 / 校验修复三合一幂等入口（删掉 `checkUpdate`；宿主保存并回传 `installedToken`，插件对已装游戏零持久状态）；
   - `attachInstall(installId, sink, cb)` — 重放当前进度**或终态**（防止宿主死亡期间错过 `DONE`/`FAILED`，删掉 `getInstallState`）；
   - `controlInstall(installId, action)` — `PAUSE | RESUME | CANCEL | FORGET`（目录归宿主删，插件只需 `FORGET` 清日志，删掉 `uninstall`）；
   - `searchGames(query, pageToken, pageSize)` — 可选远程全站搜索（`Capability.SEARCH = 4`；未声明该能力位时宿主同一搜索框自动退回本地库内筛选）；
   - `listFeedGames(feedId, pageToken, pageSize)` — 可选多页频道浏览（`Capability.FEEDS = 8`，频道清单在 `PluginInfo.feeds` 声明，使 `listGames` 保持纯净的"我的库"语义）。`SourceGame` 另带 `@nullable summary`（简介）与 `@nullable storeUrl`（浏览器查看/购买链接）。
4. **零 `Bundle extras`**：传输采用 **AIDL 接口 + 结构化（structured）AIDL Parcelable**（带长度前缀，方法与字段**只追加不删改不重排**）。**所有 DTO 均不带 `Bundle extras/options/filter`**——结构化 AIDL 本身即可安全追加类型字段，`Bundle` 只是多余的第二套扩展机制与跨进程反序列化攻击面。
5. **严守 D1：`1.0` 只冻结 `handshake + CATALOG + INSTALL`**：`LAUNCH_PREPARE`（Epic 瞬时 exchange code）、`CLOUD_SYNC`、`REDIST_HINTS` 与模式 B（`OWN_MEDIA_DIR`）全部延至真有消费者的 `1.1` 再以追加方法 + 新能力位引入（§六.3 给出无状态演进蓝图）。
6. **零拷贝文件交接（`IFileBroker`）**：游戏目录归宿主所有（默认 app-private `files/amphora/games/<pluginId>/<gameId>/`，直走 ext4/f2fs 无 FUSE 损耗；可选 `/sdcard/Amphora/Games`），插件经 `IFileBroker.open(relPath, mode)` 拿 `ParcelFileDescriptor` 直接 `pwrite`——**零拷贝、插件零存储权限、宿主零新增权限**。两条硬语义：
   - **`open(MODE_CREATE)` 隐含 `mkdir -p`**（省去 1/3 IPC 往返）；
   - **保留大小写、匹配不区分大小写**（防止 Windows depot 里的 `Data/` 与 `data/` 在 Linux ext4 上裂成两个目录导致 Wine 随机命中）。
7. **长下载全归插件**：API 34+ 走 **User-Initiated Data Transfer Job**（无 Android 14/15 `dataSync` 6 小时上限，可 `setPersisted` 跨重启），API 31–33 退回 `dataSync` FGS。宿主经 `oneway IInstallCallback`（`onProgress` ≤ 4 Hz + `onState`）观察，取消长任务直接撤销交出去的 `Broker` 能力对象（不造 `ICancelHandle`）。
8. **多宿主隔离**：插件侧按 `Binder.getCallingUid()` 隔离 `installId` 命名空间与宿主批准态，防宿主 B 操控宿主 A 的任务。宿主侧对每插件的数据面并发加信号量（≤ 4），给 15 个 Binder 线程留足控制面。
9. **安全口径讲真话（物理隔离优先，不搞伪拦截）**：`:wine` 执行的 exe 本就以宿主 UID 运行，`IFileBroker` 的定位是**防 Bug 与路径逃逸隔离**（不做无意义的 JNI `openat` 表演）；真正的安全边界是：① 启用前用户显式确认包名 + 签名 **SHA-256** 并**钉住证书**（每次绑定用 `hasSigningCertificate` 复核）；② 所有 Broker / 回调校验 `Binder.getCallingUid() == pluginUid`；③ 宿主启动 `setupIntent` 前硬校验 **`setupIntent.creatorUid == pluginUid`**（防恶意插件借宿主前台拉起第三方 Activity）；④ **分档凭据边界**：默认 v1.0（浏览/下载）凭据完全不出插件 UID，协议 DTO 无持久 token 字段；若 v1.1 运行期能力（如无头商店客户端 `RUNTIME_HELPER`）确需在 `:wine` 进程内完成官方鉴权，允许在用户显式授权后经**一次性只读 `ParcelFileDescriptor` / `memfd`** 直交 `:wine`（阅后即焚，宿主永不落盘、永不写日志）。Amphora 核心的底线是**物理与代码隔离**（本体零商店代码、零第三方二进制），不对用户主动启用的独立社区伴生插件做额外协议审查。
10. **与 `:sdk 0.2.0` 零耦合**：新增可选模块 **`:plugin-host`** 叠在 `:sdk` 之上，`:app` 依赖它，`:sample` 不依赖（保持"零插件宿主"门禁）。**整个 P0–P2 阶段 `:sdk 0.2.0` 零改动**（`tools/check-sdk-api.sh` 哈希纹丝不动）。D1 由同阶段交付的 `plugin-fixture`（`< 200` 行本地 HTTP 目录插件）与独立仓库 `amphora-plugin-itch`（官方公开 API，无 TOS 风险）双实现验证。

---

## 二、为什么是进程外 Companion APK，而不是进程内 DEX

PC 游戏商店不像漫画源有几百个，全球主流仅 **4–5 个**（Steam、itch.io、GOG、Epic、外加局域网 NAS），绝大多数玩家只需安装 **1–2 个无桌面图标的伴生 APK**，换来的是内核级隔离与 5 年零依赖冲突：

| 维度 | 进程内 DEX / `.so` 加载 | 进程外 Companion APK（AIDL） | 判定 |
|---|---|---|---|
| **凭据隔离** | 同 UID：插件可读宿主全部私有目录与 Keystore 密钥，Amphora 事实上持有用户登录态 | 独立 UID：Keystore、Cookie、网络栈物理隔离；Amphora **在技术上无法**接触 token | 进程外 |
| **崩溃隔离** | 插件崩溃直接杀宿主进程，丢失会话观察者 | 宿主收到 `DeathRecipient`，UI 提示"插件已停止"，游戏库与已运行会话无损 | 进程外 |
| **原生库自由** | 与宿主共享 Bionic 命名空间、符号冲突、Go/Rust 运行时互殴 | 插件自带任意 ABI 库或子进程（JavaSteam / Go `butler` / Rust），各自负责 16 KB 对齐 | 进程外 |
| **Android 14–16 政策** | Android 14+ `DexClassLoader` 强制只读；Play 禁止下载可执行代码 | 普通 APK，标准 `<queries>` + 显式 `exported` + UIDT Job，全部是公开稳定规则 | 进程外 |
| **长期演进** | 类级二进制兼容脆弱（Kotlin 内联 / coroutines / serialization 版本绑定） | AIDL 事务级兼容：宿主与插件各自独立升级 Kotlin、AGP、minSdk | 进程外 |
| **大数据 I/O** | 内存直传 | 控制面 Binder（~50–100 µs），**游戏文件与封面全部走 `ParcelFileDescriptor` 零拷贝** | 进程外 |

---

## 三、发现、版本与传输约定

### 3.1 清单约定

插件侧（无 Launcher 图标）：

```xml
<manifest>
  <uses-permission android:name="android.permission.INTERNET"/>
  <uses-permission android:name="android.permission.RUN_USER_INITIATED_JOBS"/>        <!-- API 34+ -->
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC"/>   <!-- API 31–33 -->
  <uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>

  <application>
    <service android:name=".ItchPluginService"
             android:exported="true"
             android:process=":plugin">
      <intent-filter>
        <action android:name="build.amphora.action.GAME_SOURCE_PLUGIN"/>
      </intent-filter>
      <meta-data android:name="build.amphora.plugin.api_version"  android:value="1"/>
      <meta-data android:name="build.amphora.plugin.plugin_id"    android:value="io.itch"/>
      <meta-data android:name="build.amphora.plugin.display_name" android:resource="@string/plugin_name"/>
      <meta-data android:name="build.amphora.plugin.homepage"     android:value="https://github.com/…"/>
    </service>
  </application>
</manifest>
```

宿主侧声明包可见性（Android 11+）：

```xml
<queries>
  <intent><action android:name="build.amphora.action.GAME_SOURCE_PLUGIN"/></intent>
</queries>
```

发现 = `packageManager.queryIntentServices(Intent(ACTION), MATCH_ALL or GET_META_DATA)`；绑定一律用**显式 `ComponentName`**。两个包声明相同 `plugin_id` 时宿主拒绝第二个并提示。

### 3.2 兼容硬规则（写进 `plugin-api` 与 TCK）

1. **接口方法只追加到末尾**：AIDL 事务码按声明顺序分配，永不删除、重排或改签名。
2. **结构化 Parcelable 字段只追加到末尾并给默认值**：带 `dataSize` 长度前缀，旧读者跳过新尾部，新读者缺省补零。
3. **语义变化 = 新方法 + 新 capability 位**，绝不暗改旧方法行为。
4. **零 `Bundle`**：任何字段必须有强类型定义；不引入 `Bundle extras/options/filter`。
5. **`api_version` 是主版本**：仅当破坏性变更不可避免时 +1，宿主同时支持 N 与 N-1。

### 3.3 并发与超时契约

- 同步调用（`handshake`、`listGames`、`getGame`、`openArtwork`、`controlInstall`）：TCK 限 **≤ 10 s** 返回；宿主侧用每插件信号量限制数据面并发 **≤ 4**，防止占满 Android 15 个 Binder 线程导致控制面饿死。
- `listGames` 单页大小硬上限 **≤ 64 KB**（`pageSize` 建议 50，硬上限 100；绝不放大到 512 KB 撞 1 MB 进程全局共享 Binder 缓冲）。
- `openArtwork` 必须在 **< 50 ms** 内返回 `ParcelFileDescriptor.createReliablePipe()` 读端（并在插件后台线程把图片写入写端，随后关写端）；宿主关闭读端即取消传输，插件收到 `EPIPE` 立刻停止下载。

### 3.4 语义契约（C1–C7，1.0 冻结，不动 AIDL）

- **C1 大小口径**：`SourceGame.sizeBytes` 与 `GameVariant.sizeBytes` 一律表示**安装后的磁盘字节数**（下载体积若需要另行追加字段）。
- **C2 终态封闭**：`InstallState` 终态集合永久封闭为 `{DONE, FAILED, CANCELLED}`；未知 `status` 按进行中处理，未知 `PluginError.code` 按 `CODE_UNKNOWN` 并保留 `retryable`，未知 `PluginInfo.state` 按 `STATE_NEEDS_SETUP` 处理。
- **C3 授权失效口径**：授权/凭据失效时，插件同步调用须抛 `CODE_NEEDS_SETUP`，安装中须报 `FAILED(CODE_NEEDS_SETUP, retryable=true)`，**不得报成 `CODE_NETWORK`**；宿主未来若做自动重握手，须仅响应**插件抛出**的 `CODE_NEEDS_SETUP`（不得与宿主自身 `unavailable()` 混淆）。
- **C4 稳定标识**：`pluginId` 与 `sourceGameId` 永不改变；`buildToken` 对宿主不透明，只做相等比较、禁止解析。
- **C5 常驻设置入口**：插件**应当**在 `STATE_READY` 状态下也返回 `setupIntent`（切换账号 / 设置入口）；宿主在 `READY` 展示入口并在返回后重新 `handshake()`。
- **C6 `LaunchTargetSpec` 1.0 行为**：1.0 宿主只执行主目标的 `exeRelPath`，`args`、`workingDirRel` 与次要目标在 `:sdk 0.3` 之前忽略。
- **C7 `InstallAction` 兼容与基类冻结**：旧插件收到新 `InstallAction` 由基类抛 `IllegalArgumentException`，宿主按"不支持"处理；1.0 发布后 `GameSourcePluginService` 基类不再增加策略性逻辑。
- **更新防丢档红线**：收敛更新若主 exe 改名，宿主**不得**调用 `GameLibrary.remove(previous)`（会连带清空 Wine 前缀与 `C:\users` 存档）；在 `:sdk 0.3` 增加 `GameLibrary.retarget` 之前，旧条目作为孤儿保留（存档不被删除，但不自动继承）。

---

## 四、v1.0 完整协议契约（7 方法 AIDL + Kotlin）

### 4.1 AIDL（`plugin-api/src/main/aidl/build/amphora/plugin/`）

```aidl
// IGameSourcePlugin.aidl —— v1.0（7 方法；后续版本只追加）
package build.amphora.plugin;

import android.app.PendingIntent;
import android.os.ParcelFileDescriptor;
import build.amphora.plugin.*;

interface IGameSourcePlugin {
    /** 1. 可重入握手：协商版本、回报当前状态（READY | NEEDS_SETUP）与 setupIntent（批准宿主 / 登录 / 配置合一）。 */
    PluginInfo handshake(in HostInfo host);

    /** 2. 枚举游戏目录（同步分页，单页 <= 64 KB）；列表中 variants 可为空。 */
    CatalogPage listGames(@nullable String pageToken, int pageSize);

    /** 3. 获取单个游戏详情（含完整 variants[]，供选择版本/分支与比对 buildToken 更新）。 */
    @nullable SourceGame getGame(String sourceGameId);

    /** 4. 流式封面/图标：立即返回 createReliablePipe() 读端；宿主 close(fd) 即取消。kind: "cover" | "icon" | "hero"。 */
    @nullable ParcelFileDescriptor openArtwork(String sourceGameId, String kind);

    /**
     * 5. 收敛式安装：把 sink 目录收敛到目标 variantId 构建（新装 / 差分更新 / 校验修复三合一）。
     * 返回在本 callingUid 下唯一的 installId；插件在后台（UIDT Job / dataSync FGS）执行并经 cb 推送进度与终态。
     */
    String startInstall(in InstallRequest req, IFileBroker sink, IInstallCallback cb);

    /**
     * 6. 重连既有任务：宿主进程重启后调用；插件立即重放当前状态或已缓存的终态（DONE / FAILED / CANCELLED），
     * 保证宿主死亡期间绝不丢失完成事件。
     */
    void attachInstall(String installId, IFileBroker sink, IInstallCallback cb);

    /** 7. 控制任务：PAUSE=1 | RESUME=2 | CANCEL=3 | FORGET=4（宿主删完游戏目录后调 FORGET 清插件任务记录）。 */
    void controlInstall(String installId, int action);
}
```

```aidl
// IFileBroker.aidl —— 宿主实现并传给插件；插件只见相对路径
package build.amphora.plugin;

import android.os.ParcelFileDescriptor;
import build.amphora.plugin.FileStat;
import build.amphora.plugin.FileListPage;

interface IFileBroker {
    /**
     * 打开相对路径文件。
     * 硬语义：
     * 1) 拒绝绝对路径、".."、NUL 与符号链接逃逸；
     * 2) mode 含 MODE_CREATE 时隐含递归创建父目录（mkdir -p）；
     * 3) 保留大小写、匹配不区分大小写（避免 Windows depot 在 ext4 产生 Data/ 与 data/ 双目录）。
     */
    ParcelFileDescriptor open(String relPath, int mode);

    /** 同根内原子改名（常用于 .part -> 终名）；目标父目录不存在时隐含 mkdir -p；同样不区分大小写匹配。 */
    boolean rename(String fromRel, String toRel);

    /** 删除相对路径文件或目录（recursive=true 时递归删除）。 */
    boolean delete(String relPath, boolean recursive);

    /** 查询元数据；不存在返回 null。 */
    @nullable FileStat stat(String relPath);

    /** 分页列目录（单页 <= 64 KB）。 */
    FileListPage list(String relPath, @nullable String pageToken, int pageSize);

    /** 宿主目标卷可用配额字节数（StorageManager.getAllocatableBytes）。 */
    long allocatableBytes();
}
```

```aidl
// IInstallCallback.aidl —— oneway，宿主不得阻塞插件；仅 2 个方法
package build.amphora.plugin;

import build.amphora.plugin.InstallProgress;
import build.amphora.plugin.InstallState;

oneway interface IInstallCallback {
    /** 节流 <= 4 Hz。 */
    void onProgress(in InstallProgress p);

    /**
     * 状态迁移与终态回报：
     * QUEUED(0), RUNNING(1), VERIFYING(2), PAUSED(3),
     * WAITING_NETWORK(4), WAITING_STORAGE(5), WAITING_HOST(6),
     * DONE(7, result 非空), FAILED(8, error 非空), CANCELLED(9)。
     */
    void onState(in InstallState s);
}
```

```aidl
// 结构化 Parcelable DTO（全部零 Bundle；字段只追加）
package build.amphora.plugin;

parcelable HostInfo {
    String hostPackage;
    int hostApiVersion = 1;
    int hostMinApiVersion = 1;
    String locale;                    // BCP-47，如 "zh-CN" / "en-US"
}

parcelable PluginInfo {
    const int STATE_READY = 0;
    const int STATE_NEEDS_SETUP = 1;  // 未批准宿主 / 未登录 / 未配置均归此态

    String pluginId;                  // 反向域名，如 "io.itch"
    String displayName;
    int apiVersion = 1;
    String implVersion;
    int capabilities = 0;             // 位掩码：CATALOG=1, INSTALL=2, SEARCH=4, FEEDS=8（1.1 起追加 CLOUD_SYNC=16, LAUNCH_PREPARE=32, REDIST_HINTS=64）
    int state = 0;                    // STATE_READY | STATE_NEEDS_SETUP
    @nullable String accountName;     // 展示用昵称，非凭据
    @nullable String setupHint;       // NEEDS_SETUP 时的本地化引导文案
    @nullable PendingIntent setupIntent; // 宿主前台 startIntentSender；宿主硬验 creatorUid == pluginUid
}

parcelable CatalogPage {
    List<SourceGame> games;
    @nullable String nextPageToken;
}

parcelable SourceGame {
    String sourceGameId;              // 来源内稳定不透明 ID
    String title;
    @nullable String developer;
    long steamAppId = 0;              // >0 时喂 GameLibrary.add(detectedAppId=)；非 Steam 来源可通过 umu 映射填
    long sizeBytes = 0;
    @nullable String version;
    @nullable String unsupportedReason; // 非空则灰显不可装（如反作弊 / 非 Windows）
    List<GameVariant> variants;       // listGames 可空，getGame 必填至少 1 项（可装游戏）
}

parcelable GameVariant {
    String id;                        // 如 "windows-x64" / "public" / "beta"
    String label;                     // 本地化展示名
    long sizeBytes = 0;
    String buildToken;                // 不透明版本令牌（manifestId / uploadId+md5 / mtime+size），宿主比对即可知有无更新
    boolean isDefault = false;
}

parcelable InstallRequest {
    String sourceGameId;
    String variantId;
    @nullable String installedToken;  // 非空 = 从该 buildToken 差分更新；空 = 新装
    boolean verify = false;           // true = 校验修复已有文件
    String locale;
    boolean allowMetered = false;
}

parcelable LaunchTargetSpec {
    String exeRelPath;
    @nullable String workingDirRel;
    String[] args;                    // 静态启动参数，原样追加，不经 shell
    String label;
    boolean primary = false;
}

parcelable InstallProgress {
    String installId;
    long bytesDone = 0;
    long bytesTotal = 0;
    int filesDone = 0;
    int filesTotal = 0;
    long speedBps = 0;
    int etaSeconds = -1;
}

parcelable InstallResult {
    String installId;
    String sourceGameId;
    String variantId;
    String buildToken;                // 宿主持久化，下次作为 installedToken 回传
    long steamAppId = 0;
    long sizeBytes = 0;
    List<LaunchTargetSpec> launchTargets;
}

parcelable PluginError {
    const int CODE_UNKNOWN = 0;
    const int CODE_UNSUPPORTED = 1;
    const int CODE_NEEDS_SETUP = 2;
    const int CODE_NETWORK = 3;
    const int CODE_STORAGE = 4;
    const int CODE_NOT_FOUND = 5;
    const int CODE_IO = 6;
    const int CODE_CORRUPT = 7;

    int code = 0;
    String userMessage;               // 本地化、可直接展示
    @nullable String debugMessage;
    boolean retryable = false;
}

parcelable InstallState {
    const int STATUS_QUEUED = 0;
    const int STATUS_RUNNING = 1;
    const int STATUS_VERIFYING = 2;
    const int STATUS_PAUSED = 3;
    const int STATUS_WAITING_NETWORK = 4;
    const int STATUS_WAITING_STORAGE = 5;
    const int STATUS_WAITING_HOST = 6;
    const int STATUS_DONE = 7;
    const int STATUS_FAILED = 8;
    const int STATUS_CANCELLED = 9;

    String installId;
    int status = 0;
    @nullable InstallResult result;   // 仅 STATUS_DONE 非空
    @nullable PluginError error;      // 仅 STATUS_FAILED 非空
}

parcelable FileStat {
    String relPath;
    long sizeBytes = 0;
    long mtimeMs = 0;
    boolean isDir = false;
}

parcelable FileListPage {
    List<FileStat> entries;
    @nullable String nextPageToken;
}
```

### 4.2 插件侧基类（Kotlin，`amphora-plugin-api`）

```kotlin
public abstract class GameSourcePluginService : Service() {
    protected abstract val pluginId: String
    protected abstract val displayName: String
    protected abstract val implVersion: String
    protected abstract val capabilities: Int

    /** 子类按需覆写；基类自动处理 callingUid 隔离、版本区间校验、回调节流（<= 4 Hz）与 DeathRecipient。 */
    protected abstract fun onHandshake(callerUid: Int, host: HostInfo): PluginInfo
    protected open fun onListGames(callerUid: Int, pageToken: String?, pageSize: Int): CatalogPage = unsupported()
    protected open fun onGetGame(callerUid: Int, sourceGameId: String): SourceGame? = unsupported()
    protected open fun onOpenArtwork(callerUid: Int, sourceGameId: String, kind: String): ParcelFileDescriptor? = null
    protected open fun onStartInstall(callerUid: Int, req: InstallRequest, sink: FileBroker, cb: InstallCallback): String = unsupported()
    protected open fun onAttachInstall(callerUid: Int, installId: String, sink: FileBroker, cb: InstallCallback): Unit = unsupported()
    protected open fun onControlInstall(callerUid: Int, installId: String, action: Int): Unit = unsupported()
    protected open fun onHostDisconnected(callerUid: Int, installId: String): Unit = Unit

    public final override fun onBind(intent: Intent): IBinder = binder
}
```

`FileBroker`（Kotlin 包装）提供 `openChannel(relPath, mode): FileChannel`、`writeAt(relPath, offset, buf)`、`rename(from, to)`、`delete(rel, recursive)`、`stat(rel)`、`list(rel)`、`allocatableBytes()`——任何商店的流式解压或按 chunk 乱序写入都在标准 `FileChannel` 上完成。

**同步调用的错误语义（P0-a 实现定稿）**：`ServiceSpecificException` 不在公开 SDK 中，插件无法构造。处理器抛出的 `PluginException(PluginError)` 由基类转成 Binder 原生可传的 `UnsupportedOperationException`（`CODE_UNSUPPORTED`）或 `IllegalStateException`，消息编码为 `[plugin-error:<code>:<retryable>] <userMessage>`，宿主用 `PluginException.fromRemote(e)` 还原（`debugMessage` 留在插件侧）。`pageSize < 1` 与未知 `action` 抛 `IllegalArgumentException`。`DeathRecipient` 按 `(callerUid, installId)` 登记，`attachInstall` 换新回调时先解除旧的登记，`FORGET` 后也解除。

---

## 五、核心工程细节与多商店压测

### 5.1 `IFileBroker` 的大小写不敏感匹配与路径规范

Windows 游戏 depot 经常同时包含 `Data/foo.pak` 与 `data/bar.pak`。在 Android ext4/f2fs（默认区分大小写）上，如果不处理会裂成两个目录，Wine 读文件时行为随机。

宿主侧 `HostFileBroker` 强制以下不变式：
1. **根隔离**：逐段校验 `relPath`（拒绝空段、`.`、`..`、NUL、绝对路径、符号链接逃逸），且每个方法首行校验 `Binder.getCallingUid() == pluginUid`。
2. **保留大小写、匹配不区分大小写**：逐级解析目录时，若精确名称存在则命中；否则在同级目录扫描 `equals(segment, ignoreCase = true)`，命中则复用既有目录/文件名（首次创建的路径保留原始大小写）。
3. **隐含 `mkdir -p`**：`open(relPath, mode)` 在 `mode` 含 `MODE_CREATE` 时（以及 `rename` 目标父目录）自动逐级创建不存在的父目录，无需独立 `mkdirs` IPC。
4. **默认存放位置**：`files/amphora/games/<pluginId>/<gameId>/`（app-private，ext4/f2fs 无 FUSE 损耗，插件与宿主均零新增存储权限）；可选配置到 `/sdcard/Amphora/Games/<pluginId>/<gameId>/`（供极少数要求 `D:` 盘符或外部 SD 卡的场景）。
5. **取消语义**：取消安装时，宿主在 `controlInstall(CANCEL)` 的同时直接**吊销**（revoke）该次任务对应的 `HostFileBroker` 实例，后续任何 `open/rename/delete` 立即抛 `SecurityException`，无需 `ICancelHandle`。

### 5.2 50 GB 后台下载与进程死亡恢复

- **下载归插件**：API 34+ 用 **User-Initiated Data Transfer Job**（无 6 小时上限、`setPersisted(true)` 跨重启、系统原生进度通知）；API 31–33 退回 `FOREGROUND_SERVICE_TYPE_DATA_SYNC`。
- **宿主被杀**：插件手里已打开的 fd 仍然有效；需要打开新文件时 `IFileBroker` 抛 `DeadObjectException` → 插件进入 `STATUS_WAITING_HOST` 并持久化进度；宿主重启后对所有未终结 `installId` 调 `attachInstall(installId, 新 Broker, 新 cb)`，插件立即无缝继续；若期间已完成则 `attachInstall` 直接重放 `STATUS_DONE(result)`，**零事件丢失**。
- **插件被杀**：宿主收到 `DeathRecipient` → 自动重连后调 `attachInstall` 恢复观察；若连续 3 次在重连 / `attachInstall` 阶段未回报任何进度或状态即崩溃，则停止自动重连并展示重试入口（正常收到进度或状态后计数清零）。
- **卸载**：目录归宿主所有，卸载游戏 = 宿主 `deleteRecursively(gameDir)` + 移除 `GameLibrary` 条目（`GameLibrary.remove` 会**一并删除该游戏的 Wine 前缀与 `C:\users` 存档**）+ 调 `controlInstall(installId, FORGET)` 通知插件清理任务记录。

### 5.3 安全边界（实事求是）

| 威胁面 | 防护措施 | 说明 |
|---|---|---|
| 恶意/冒充插件 | 默认全部禁用；启用页展示包名 + 签名 **SHA-256**，启用即**钉住证书**；每次绑定前 `hasSigningCertificate` 复核，签名变化自动禁用 | 防包名替换攻击 |
| 跨宿主越权 | 插件侧按 `Binder.getCallingUid()` 隔离 `installId` 与宿主批准态；宿主侧 Broker 每次校验 `getCallingUid() == pluginUid` | 宿主 B 不能暂停宿主 A 的下载 |
| `setupIntent` 钓鱼劫持 | 宿主调用 `startIntentSender` 前硬校验 **`setupIntent.creatorUid == pluginUid`** | 防止插件塞入第三方应用的 `PendingIntent` 借宿主前台启动 |
| 凭据外泄 | 登录/配置全部在插件自己的 Activity 完成；默认 v1.0（目录/安装）凭据不出插件 UID、DTO 无持久 token 字段；仅当插件声明并经用户启用 v1.1 运行期能力时，才允许通过一次性只读 fd/`memfd` 把会话令牌直交 `:wine` 内存（宿主不落盘、不写日志） | Keystore 按 UID 物理隔离，同时不阻断官方 `steamclient` 等运行期方案 |
| 路径逃逸 / 目录污染 | `HostFileBroker` 仅允许操作本游戏根目录下的规范相对路径，且不暴露任何宿主绝对路径；安装完成校验只对主启动目标 fail-closed，异常次要目标丢弃并记告警 | 定位为防 Bug 隔离（`:wine` 运行的 exe 本身以宿主 UID 执行，信任在启用插件时由用户给出） |

### 5.4 五类商店 7 方法压测

| 商店 | `handshake` | `listGames` / `getGame` | `startInstall`（收敛） | 备注 |
|---|---|---|---|---|
| **itch.io**（参考插件） | 未配 API key → `NEEDS_SETUP` + 登录/粘贴 key Activity | `owned-keys` 分页；`getGame` 列 `p_windows` uploads 为 `variants[]`（`buildToken = uploadId:md5`） | Range 下载 + 插件内流式 `ZipInputStream` 写 `Broker`；`onState(DONE)` 报顶层 `.exe` | 零 TOS 风险，约 400 行 |
| **Steam**（社区插件） | 未登录 → `NEEDS_SETUP` + JavaSteam QR Activity | PICS 读库；`steamAppId = appid`；`variants[]` = 分支/语言组合，`buildToken = manifestId` | CM 拉 manifest → 按 chunk 乱序 `writeAt(.part)` → 位图续传 → `rename`；`installedToken != null` 自动做 chunk 差分 | `SteamAppId` 由 `:sdk` 自动注入，插件零特权 |
| **GOG**（社区插件） | OAuth WebView Activity | `getFilteredProducts`；`steamAppId` 可填 umu 映射；`variants[]` = builds | content-system v2 chunk 写 `Broker` 或离线安装器 | 零 Steam 假设 |
| **Epic**（社区插件） | OAuth Activity | 资产目录；`variants[]` = buildVersion | CDN chunk 写 `Broker` | 启动时瞬时 exchange code 走 `1.1` `LAUNCH_PREPARE` |
| **本地 NAS / fixture** | 未配 URL/SMB → `NEEDS_SETUP` + 配置页；配好即 `READY` | 枚举共享目录；`buildToken = mtime:size` | 流式复制到 `Broker` | `< 200` 行完整跑通 |

---

## 六、与 `:sdk 0.2.0` 的边界、D1 守约与 `1.1` 演进

### 6.1 模块布局（P0–P2 对 `:sdk` 零改动）

```
:sdk            冻结 0.2.0，零插件概念（tools/check-sdk-api.sh 哈希 7edaf748… 不变即门禁）
:plugin-api     build.amphora:amphora-plugin-api   7 方法 AIDL + DTO + GameSourcePluginService + FileBroker（零 :sdk/Compose 依赖）
:plugin-host    build.amphora:amphora-plugin-host  依赖 :sdk 公开 API + :plugin-api；发现、钉扎、信号量、HostFileBroker、games.json
:plugin-fixture in-tree 示例插件 APK（< 200 行，本地 HTTP 静态索引），兼 TCK 夹具
:plugin-tck     build.amphora:amphora-plugin-tck   自动化合规测试套件
:app            依赖 :plugin-host；"插件"页与安装任务 UI
:sample         不变：只依赖 :sdk，继续守护"零插件可嵌入"门禁
amphora-plugin-itch  独立仓库参考插件 APK（消费发布的 plugin-api 坐标），物理证明 Amphora 不内置商店代码
```

`:plugin-host` 自行维护 `plugin-host/registry.json`（已启用包名 + 钉住 SHA-256）与 `plugin-host/games.json`（`Game.id ↔ (pluginId, sourceGameId, variantId, buildToken, installId, gameDir)`），**不修改 `Game` 数据类**，安装完成直接调 `:sdk 0.2.0` 的 `GameLibrary.add(exe, rootDir, detectedAppId = steamAppId.takeIf { it > 0 })`。

### 6.2 D1 守约

v1.0 的 7 个方法全部由 **in-tree `:plugin-fixture`** 与 **独立仓库 `amphora-plugin-itch`** 两个真实实现 + TCK 100% 消费，零闲置方法、零"为以后预留"的空壳。

### 6.3 `1.1` 演进蓝图（按需追加，面向真实运行期场景放宽）

> **2026-12-07 边界校准**：用户启用并钉住插件证书后，`:wine` 内的游戏本就以宿主 UID 运行；协议层禁止受控的业务环境变量、注册表片段或运行期辅助文件防不住恶意插件，反而会卡死 Steam 无头 `steamclient(64).dll`、`installscript.vdf`、Epic 瞬时登录等合法运行期需求。因此 1.1 按“**本体物理隔离 + 能力位显式授权 + 引擎核心变量保护**”的实用口径开放通用挂接点：

- **`LAUNCH_PREPARE` / `RUNTIME_HELPER`（`capabilities |= 32`）**：`LaunchContribution prepareLaunch(in LaunchRequest req)`（同步 ≤ 10 s）。允许插件按需提供：
  - 静态/瞬时 `args[]`（日志默认打码）与 `workingDirRel`；
  - **非引擎保护的业务 `env`**（复用 `:sdk` `EffectiveConfig` 的无条件引擎保留集——屏蔽 `LD_*` / `VK_*` / `WINE_ANDROID_*` / `GST_*` / `WRAPPER_*` / `ANDROID_*` 及核心路径/加载器精确键，同时放行 `SteamAppId` / `DXVK_HUD` / `PROTON_USE_WINED3D` 等业务/游戏开关；`:plugin-host` 侧额外强制键名正则 `^[A-Za-z_][A-Za-z0-9_]*$`、无 NUL、单值 ≤ 32 KiB、总数 ≤ 64）；
  - **声明式注册表片段**（由宿主通过纯 Kotlin `WineRegistry.applyLaunchEntries()` 写入前缀，限定在游戏与商店子树，排除 `Software\Wine` 与 OS 核心键）；
  - **受控辅助运行时与启动包装器**（如只读共享辅件目录或经 `FileBroker` 提供的 helper exe/DLL，例如社区插件在用户设备上拉取的官方 `steamclient(64).dll` + `dockhost.exe` 或其他运行期桥接件）；
  - **一次性只读 fd / `memfd` 凭据交接**（目标态：仅在用户启用该运行期能力后直交 `:wine` 内存，阅后即焚、永不进日志与磁盘；注：早期 `depotcore` `dockhost` 过渡期暂通过临时 `sessionDir/auth.bin` 交接并在宿主 `cleanupLaunch` 清理，受插件侧双向宿主授权保护，中期迁移至 PFD/memfd）；
  - **插件侧双向宿主授权（伴生安全建议）**：`exported="true"` 且持有账号/凭据的插件（如 `depotcore`）应对除 `onHandshake` 外的全部 Binder 接口校验调用方 UID（按 `(packageName, certSha256)` 持久用户授权表 + `hasSigningCertificate(..., SHA256)` + 同签名者自动信任，共享 UID 要求全部包均已授权；未授权握手返回 `STATE_NEEDS_SETUP` 且不暴露 `accountName`）。
  配合 `:sdk 0.3.0` 的 `launch(target, presentation, extras: LaunchExtras = LaunchExtras())`。
- **`CLOUD_SYNC`（`capabilities |= 16`）**：`SyncResult syncSaves(in SyncRequest req, IFileBroker saves)`（同步或短任务）。**无状态冲突处理**（参考 Heroic `CloudSyncResult` 与 Playnite `OnGameStopped` 结束触发）：冲突时直接返回 `STATUS_CONFLICT` + 文件摘要，由宿主弹二选一后带 `resolution = KEEP_LOCAL | KEEP_REMOTE` 重调一次 `syncSaves()`，消灭有状态回调！限定根严格映射到 `PrefixInfo.userdata` 的标准子目录（`WinMyDocuments`/`WinAppData*`/`WinSavedGames`）与本游戏目录。
- **`REDIST_HINTS`（`capabilities |= 64`）**：`List<RedistHint> getRedistHints(String sourceGameId)`，待 G4 `AddonManager` 落地时接入（宿主侧维护共享池，参考 Heroic `gog-redist`）。
- **`SourceGame` 元数据只追加演进（2026-12-11）**：在 `SourceGame.aidl` 末尾只追加 `compatTier`（`CompatTier.UNKNOWN..VERIFIED`，对齐 ARM64 / Steam Frame 评级）、`compatNote`（可选简短说明/反作弊原因）、`controllerSupport`（`ControllerSupport.UNKNOWN..FULL`）与 `preferDirectTouch`（绝对指针/触屏直点提示，如 `extended.absolutemousecoordinates`），默认值分别为 `0`/`null`/`0`/`false`，与既有 1.0/1.1 插件双向兼容；`:plugin-host` 将其随安装持久化至 `ManagedGameRecord` 并在检查更新时刷新。

### 6.4 延后项与触发条件（不进 1.0，撞上真实痛点再做）

| 延后项 | 触发条件 | 参考 / 实现注意 |
|---|---|---|
| `GameLibrary.retarget` / `remove(keepPrefix)` | `:sdk 0.3` 落地 | Heroic `shouldRemovePrefix`、GOG `/KEEPSAVES` |
| 宿主自动重握手（拦截插件 `CODE_NEEDS_SETUP`） | 首个会话中途过期的 OAuth 插件（Steam / GOG / Epic） | Venera `retryZone`；须按 C3 区分宿主 `unavailable()` |
| 落盘并执行完整 `LaunchTargetSpec` | `:sdk 0.3 LaunchExtras` 落地或首个返回 `args` 的插件 | GOG `playTasks`、Playnite `GameAction` |
| 同步 Binder 看门狗 | 真机观测到插件同步调用卡死 | Heroic butlerd；阻塞 Binder 不响应协程取消，`withContext(io)` 直接套 `withTimeout` 无效且不释放按 `pluginId` 共享的信号量 |
| `PACKAGE_*` 包变更实时广播 | **已落地**（`:app` `AppGraph.startPlugins()`，装/卸插件无需手动刷新；`RECEIVER_NOT_EXPORTED` + 按已知插件/`queryIntentServices` 过滤 + 仅已知插件 `REPLACED` 且有待完成安装时单插件重连） | Mihon `ExtensionInstallReceiver`（串行 `Channel` 防卸载/安装乱序） |
| 目录与封面磁盘缓存 | 出现离线浏览或千级大库实测慢 | Heroic `loadFromCache()` + ETag |
| 安装前存储空间预检 | **已落地**（`:app` `CatalogViewModel.install()`，仅全新安装校验 `StatFs.availableBytes < variantBytes`，跳过修复与更新） | Heroic；用 C1 `sizeBytes` 对照可用空间 |

---

## 七、分期路线（M6-Plugin）

| 阶段 | 范围 | 验收门禁 | `:sdk` 改动 |
|---|---|---|---|
| **P0 协议、宿主与夹具** | ① **P0-a `:plugin-api`**：7 方法 AIDL + 13 个零 `Bundle` 结构化 Parcelable + `GameSourcePluginService` 基类 + `FileBroker` + 单测 + `publishToMavenLocal`；② **P0-b `:plugin-host`**：发现（`<queries>`）+ 证书钉扎 + `setupIntent.creatorUid` 校验 + 并发信号量（≤ 4）+ 大小写不敏感 `HostFileBroker`（含隐含 `mkdir -p` 与吊销）+ `registry.json`/`games.json` + 单测；③ **P0-c `:plugin-fixture` + `:plugin-tck`**：`< 200` 行本地 HTTP 静态索引插件 APK + TCK（发现/握手/64 KB 分页/管道封面/收敛安装/大小写 Broker/多宿主 UID 隔离） | 本地 Y700 安装 `:app` + `:plugin-fixture` → 发现并展示 SHA-256 → 启用 → 浏览目录 → 流式下载解压一个 Windows 测试包 → `GameLibrary.add` → Wine 出画；TCK 100%；`tools/check-sdk-api.sh` 哈希不变；`:sample` 不变 | **0** |
| **P1 独立 `itch.io` 参考插件 + 断点续传加固** | 独立仓库 `amphora-plugin-itch`（仅依赖 `build.amphora:amphora-plugin-api`）：API key / OAuth `setupIntent`、owned-keys 目录、UIDT Job（API 34+）+ `dataSync` 回退、流式解压；`:app` 完善插件管理页与安装任务页 | Y700 真机：`itch.io` 免费 Windows 游戏 **配置 → 目录 → 下载 → 出画**；下载中 `am kill` 插件进程与宿主进程均经 `attachInstall` 无缝续传；卸载清空目录并 `FORGET` | **0** |
| **P2 安全加固与 `1.0.0` 发布** | 路径逃逸与大小写碰撞 fuzz、签名变更自动禁用 Y700 实测、发布 `amphora-plugin-api:1.0.0` / `amphora-plugin-host:1.0.0` / `amphora-plugin-tck:1.0.0` + 插件开发模板仓库与文档 | 全套威胁用例绿灯；社区按模板 `< 1 小时` 写出通过 TCK 的新插件 | **0** |
| **P3 `1.1` 扩展（按需）** | 真有 Steam/Epic 插件消费时追加 `LAUNCH_PREPARE` / `CLOUD_SYNC` / `REDIST_HINTS` 与 `:sdk 0.3.0` `LaunchExtras` | Epic 式瞬时参数日志打码；无状态云存档往返与冲突解决；`:sample` 零改动通过 | **1 处** |

---

## 八、明确不做与 2026-12-19 终局方向修订（仅守真实架构底线）

- **宿主进程内非受控代码注入**：不做进程内 DEX / `.so` 动态加载、任意 `Bundle extras`，也不开放宿主侧 `dlopen` / `LD_PRELOAD` 与引擎核心变量覆写（如 `WINEPREFIX`、`LD_LIBRARY_PATH`、`WINE_COW_STORE`）。
- **Amphora 本体与第三方商店协议解耦（2026-12-19 精准收窄）**：Amphora 核心仓库与 `amphora-core` **零商店网络协议、零账号逻辑、零第三方商店二进制**，不为独立社区插件背书。纯字节公开容器格式解码器（如 Steam 分块信封 `VZip` / `VZstd`）可按以下 4 条准入规则实名进入 `amphora-core` 数据面（替代让游戏文件字节穿沙箱）：
  1. 严格「字节进、字节出」纯函数；
  2. 不联网、不读账号、不含任何商店服务器地址或凭据标识；
  3. 格式有公开规范或至少两个独立开源实现；
  4. 具备来自真实数据的金标准测试向量。
- **跨端插件终局方向（2026-12-19 拍板，2026-12-20 生产化更新）**：
  - **北极星与外部动因**：单一 Ed25519 签名 `.apkg` Wasm 沙箱插件包（`wasmi` 解释器，单导出函数、零导入、event-in / effect-out Protobuf 字节）、应用内安装、Android 与 macOS 共用同一份；数据面（下载调度、解密/拆封/解压/校验/写盘）常驻 `amphora-core` 原生速度执行，长连接与定时器归宿主、协议状态机归插件。Google Android Developer Verification（2026-09 起四国立地、2027 全球铺开，要求所有 GMS 设备站外侧载 APK 均须实名登记包名与签名）进一步提高了独立第三方 APK 插件的分发摩擦，验证了 `.apkg` 路线的长期优势。
  - **已落地现状（`bdb3203` / `3a36e29`）**：Android `:plugin-host` 已正式成为 **AIDL + `.apkg` Wasm 双传输宿主**（含 `WasmHostAdapters.kt`、`WasmDownloadService` `dataSync` FGS、`CAP_LAUNCH_PREPARE = 32` 与纯 Rust `.7z` 抽提）；`:app` 商店 Tab 支持应用内 `.apkg` 导入与公钥/域名/密钥读取信任确认框；macOS `amphora-cli` 同步支持 `install-bundle` / `prepare-launch`。
  - **浏览器凭据模型（取代 §一.9 与 §二 中"Amphora 技术上无法接触 token"的表述——在线 Steam 模式写 `auth.bin` 实际早已突破该表述）**：① 密钥槽按 `(pluginId, publisherPubKey)` 严格隔离，Android 用 Keystore 加密落盘、macOS 用钥匙串并排除 Wine 加载器；② 联网按插件清单声明的域名白名单逐次校验；③ 标准 OAuth 由宿主代跑，令牌不暴露给插件；④ 宿主代码不解析任何商店消息；⑤ 日志永不记录密钥槽内容与鉴权头。
  - **Wasm 体系相对现有 AIDL 插件生态的剩余 4 项硬差距（2026-12-20 盘点）**：
    1. **宿主通用认证 UI（`PromptAuth`）**：核心与 proto 已支持表单与二维码，但 Android `:app`/`:plugin-host` 与 macOS 尚未接 UI，登录型 `.apkg`（如 `itch.apkg`）暂无法在应用内登录；
    2. **账号态长连接会话**：proto 已预留 `WsConnect`/`WsSend`/`SetTimer`，但宿主非阻塞长连接驱动器、扫码轮询与账号态 Steam Wasm 插件尚未落地；
    3. **云存档同步（`CLOUD_SYNC`）**：AIDL 侧 `CloudSaveFileBroker` + 冲突备份全链路已通，Wasm proto 与 `WasmPluginBackend` 尚未接入；
    4. **完整 `PrepareLaunch` 与媒体扩展**：Wasm 侧 `PrepareLaunchResultEffect` 尚缺注册表写入（`registryEntries`）、独立临时 `sessionDir` 符号链接与 `notifySessionEnded` 退出回调（在线宿主运行期需要），Android `WasmPluginBackend` 当前亦仅取 `cover`（未补 `icon`/`hero`/`logo`）。
  - **跨来源重映射（Source Rebind）设计约定（2026-12-20 评估，零协议改动）**：
    - `Game.id`（前缀 `prefixId`、本地存档 `userdata/<prefixId>`、设置、时长、封面）与 `plugin-host/games.json` 的 `ManagedGameRecord` 天然解耦，且各插件的启动注入文件均隔离在各自 `runtimeDir` / 临时 `sessionDir` 内不污染游戏目录；因此支持在 `:plugin-host` + `:app` 直接实现通用来源重绑定（例如将无账号/外部来源托管的游戏重绑到已购正版账号来源享受官方校验与云存档），**无需修改 `:sdk`、`:plugin-api` 或 Wasm Proto**。
    - 重绑后对同一游戏目录触发 `verify = true`：下载器按官方清单执行 SHA-1 与分块复用校验（完好文件 0 下载、被改/缺损文件覆盖补齐，复用率接近 Windows 客户端校验）。
    - **落地必须兜底的 3 处边界**：① **存档路径迁移**：Auto-Cloud 游戏保留同一 `prefixId` 即触发 [`19`](19-CLOUD-SYNC-DESIGN.md) 冲突二选一并先备份；`ISteamRemoteStorage`（`root = 0`）游戏在离线模拟目录与在线客户端 `userdata/<steam3Id>/<appId>/remote/` 间切换时需显式迁移/校验；② **清单外多余文件**：校验完成后向用户列出不在官方清单中的额外文件（尤其高亮额外 `.dll`/`.ini`）供可选清理，避免残留文件干扰正版启动；③ **目录归属**：应用私有 `files/amphora/games/` 同分区下支持毫秒级零拷贝切换；外部 `/sdcard/` 目录须明确区分“原地托管（卸载仅解绑）”与“迁入私有目录后再校验”。
  - **迁移与实验门禁**：现有 `amphora-plugin-itch` 与 `depotcore` APK 在账号态 E1 全部判据通过前保持不动（`PluginHost` `opId` 事前持久化已于 Stage T 补齐），不做"AIDL 换 protobuf"的过渡改造。
