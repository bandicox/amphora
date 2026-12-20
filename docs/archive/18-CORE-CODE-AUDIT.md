# 18 · Amphora & DepotCore 四模块核心代码深度审计报告

> **已归档（2026-12-20）**：本文是 2026-12-09 的审计快照，不再维护。未闭环项已并入 [`../research/21-AUDIT-AND-PENDING-TRACKER.md`](../research/21-AUDIT-AND-PENDING-TRACKER.md)（如 `depotcore` N3）。

审计日期：2026-12-09  
审计基线：`amphora@db02252` · `proton-wine@c3440147ce2` · `depotcore@afab451`  
交叉核验：Devin CLI（`Claude Opus 5.5 High`）逐文件源码复核  
当前落地进度：
- **已完成（Batch 1 + SDK-1 / SDK-2）**：`amphora` `150802e`、`ada1b35`（已推送 `origin/main`）；`depotcore` `c93a4e2`、`35983ac`（本地已提交，待 `amphora-plugin-api:0.3.0-alpha.1` 发至 R2 后随版本升级一并推送）。
- **待推进**：Batch 2（生命周期与并发 P1）、Batch 3（`proton-wine` C 补丁，随下次 runtime 发布回归 `smoke.sh full`）、Batch 4（P2 积压）。

---

## 全局统计与优先级概览（初审基线）

| 模块 | P0 严重 | P1 高危 | P2 中等 | 核心风险画像 |
| :--- | :---: | :---: | :---: | :--- |
| **1. `:plugin-host` & `:plugin-api`** | **2** | **6** | 3 | `LaunchPlan.env` 未过滤可导致 `LD_PRELOAD` 跨沙箱任意代码执行；跨插件 `installId` 撞车劫持；全局锁持同步 Binder 死锁；`HostFileBroker` 并发/吊销 TOCTOU |
| **2. `depotcore`** | **3** | **6** | 2 | 导出 `SteamPluginService` 无调用方签名校验泄露 `refreshToken`；单块覆写不截断与多块重复 `chunkId` 断点续传静默坏档；恶意/损坏 chunk OOM；登录切 Tab 冻住 3 分钟 |
| **3. `:sdk` 核心层** | **2** | **7** | 2 | `SessionHost.exit()` 提前 280 ms 放锁导致重入误杀/双重结案；`begin()` 状态回退与孤儿 Wine；`observe()` 取消重复计游玩时长；非 ASCII `.exe` 触发全局 6h 云着色器熔断 |
| **4. `proton-wine` 自定义补丁** | **3** | **7** | 5 | `device.c` `EINTR` 未重试与大光标 `EMSGSIZE` 误杀 Wine；`bus_android.c` 非递归互斥锁自死锁；`dequeueBuffer` NULL 检查在注册之后；`present.c` 持锁阻塞收 AHB |
| **合计** | **10** | **26** | **12** | 经第五节 Devin 交叉核验后收敛为 **1 个唯一 P0 + 12 个必修 P1** |

> [!TIP]
> 审计确认以下历史模块**未发现内存或并发漏洞**：`wineaaudio.drv/aaudio.c`、`dnsapi/libresolv.c`、`iphlpapi/iphlpapi_main.c`、`nsiproxy.sys`、`server/fd.c`（COW store）、`server/fsync.c`、`dlls/winevulkan/make_vulkan`、`win32u` 自定义补丁。

---

## 一、`:plugin-host` & `:plugin-api`（IPC、并发与沙箱）

### P0 严重

1. **未过滤 `LaunchPlan.env` 可在 Amphora `:wine` 进程实现任意原生代码执行**（✅ 已修复于 `amphora` `150802e` & `ada1b35`）
   - **位置**：`plugin-host/.../PluginHost.kt`、`sdk/.../settings/EffectiveConfig.kt`、`sdk/.../internal/session/SessionPlanner.kt`
   - **机理**：`materializeLaunchPlan()` 原样放行 `plan.env`，而下游 `EffectiveConfig.build()` 仅保护 `engineEnv` 已设置的键，未拦 `LD_PRELOAD`、`LD_AUDIT`、`WINELOADER`、`WINESERVER`、`WINEDLLPATH`、`PATH`、`VK_ICD_FILENAMES`、`VK_LAYER_PATH`、`GST_PLUGIN_PATH_1_0` 及 Turnip 下的 `WRAPPER_CACHE_DIR`。恶意插件可借 `LD_PRELOAD=<plugin apk lib>.so` 注入 Amphora UID 进程，窃取全部游戏、前缀与凭证。
   - **最终修复**：按第五节交叉结论，在 `EffectiveConfig.build()` 中设无条件引擎保留前缀（`LD_`、`VK_`、`WINE_ANDROID_`、`GST_`、`WRAPPER_`、`ANDROID_`）+ 加载器/路径精确键集合并做键名/NUL 语法校验（命中进 `rejectedEnv` 而不误杀 `DXVK_HUD`/`PROTON_USE_WINED3D`/`SteamAppId`）；在 `PluginHost` 侧加键名正则、无 NUL、32 KiB 值长与 64 条数量上限校验。

2. **跨插件 `installId` 撞车可劫持/强杀其他插件的活跃安装**（✅ 已修复于 `amphora` `ada1b35`）
   - **位置**：`plugin-host/.../PluginHost.kt`
   - **机理**：`pending` / `tasks` / `_installs` 仅以不可信插件返回的裸 `installId` 为键。插件 B 返回与插件 A 相同的 ID（如 `"1"`）即可覆写 A 的记录并触发 `tasks.put(...)?.dispose()` 立即吊销 A 的 Broker。
   - **最终修复**：不改公开持久化 API 为复合键，改在 `mutex` 内遇到已存在 `installId` 直接拒绝并返回 `CODE_CORRUPT`，吊销新 Broker、关闭回调并尽力向冲突插件发 `CANCEL`。

### P1 高危

3. **`oneway` `HostInstallCallback` 使用无界 `Channel.UNLIMITED` 存在堆 OOM DoS**（✅ 已修复于 Batch 2）
   - **位置**：`plugin-host/.../internal/HostInstallCallback.kt`
   - **最终修复**：保留单 `UNLIMITED` 队列不丢 `DONE` 终态，仅用 `AtomicReference` + `pendingProgress` 合并 `InstallProgress`，`InstallState` 超 1000 条判插件异常并终止。
4. **全局 `connectMutex` / `installMutex` 持有无超时同步 Binder 调用，单个挂死插件拖死全宿主**（✅ 已修复于 Batch 2）
   - **位置**：`plugin-host/.../PluginHost.kt`、`plugin-host/.../PluginSession.kt`、`plugin-host/.../internal/AndroidPlatform.kt`
   - **修复**：拆为按 `pluginId` / `(pluginId, sourceGameId)` 细粒度锁；`onBindingDied` 立即 resume `cont(null)`；为握手/控制/启动增加看门狗超时解绑（`callWithWatchdog`）。
5. **`HostFileBroker` 并发大小写分裂、吊销 TOCTOU、`rename` 符号链接越狱与 `list()` 元数据泄露**（⏳ Batch 4 / P2）
   - **位置**：`plugin-host/.../internal/HostFileBroker.kt`、`plugin-host/.../internal/SandboxPath.kt`
   - **修复**：`HostFileBroker` 加 `ReentrantReadWriteLock`（`revoke`/`open(CREATE)`/`rename`/`delete` 持写锁）；`rename()` 拒绝 `Files.isSymbolicLink(from)`；`statOf()` 改用 `NOFOLLOW_LINKS`。
6. **`complete()` 与 `CANCEL`/`FORGET`/`uninstallManagedGame()`/`disable()` 状态机竞态**（✅ 已修复于 Batch 2）
   - **位置**：`plugin-host/.../PluginHost.kt`
   - **修复**：`complete()` 入口即吊销 Broker，落盘前在 `mutex` 下复核 `installId in pending && !task.ended`（若被取消则回滚新建的 `library.remove`）；`disable()` 先删 `registry` 再取消任务并清理 `runtimeDir`。
7. **协议状态重放绕过 `MAX_AUTO_RECONNECT_DEATHS` 熔断（无限闪退重连风暴）+ `attach` 并发竞争**（✅ 已修复于 Batch 2）
   - **位置**：`plugin-host/.../PluginHost.kt`
   - **修复**：仅在 `bytesDone`/`filesDone` 严格增长或进入终态时清零 `reconnectDeaths`；`onSessionDied` 仅重连 `onlyPluginIds = setOf(pluginId)`；按 `installId` 串行化 `attach()`。
8. **畸形 IPC 响应抛出未捕获 `NumberFormatException` / `NullPointerException` / 原始 `SecurityException`**（⏳ Batch 4 / P2）
   - **位置**：`plugin-api/.../PluginException.kt`、`plugin-host/.../PluginSession.kt`
   - **修复**：`code.toIntOrNull()`；对 `CatalogPage` 判空并转 `CODE_CORRUPT`；`materializeLaunchPlan` 捕获路径异常转 `CODE_CORRUPT`。

### P2 中等（⏳ Batch 4）

9. `prepareLaunch` 取消时未用 `NonCancellable` 删 `sessionDir` 且在吊销 Broker 前删除（`PluginHost.kt`）。
10. `TransactionTooLargeException` 误杀健康会话；`:plugin-api` `watches` 仅在 `FORGET` 清理且 `artworkExecutor` 无界（`PluginSession.kt`、`GameSourcePluginService.kt`）。
11. `PluginStore.read` 遇到瞬时 `IOException` 静默返回空并在下次写入覆盖历史持久化数据（`PluginStore.kt`）。

---

## 二、`depotcore`（下载引擎、账号与 Steam 运行时）

### P0 严重

1. **导出的 `SteamPluginService` 无调用方签名校验，任意 App 可窃取 Steam `refreshToken`**（✅ 已修复于 `depotcore` `35983ac`）
   - **位置**：`depotcore/app/src/main/AndroidManifest.xml`、`SteamPluginService.kt`、`SteamLaunchPreparer.kt`
   - **机理**：`SteamPluginService` 为 `exported="true"` 且无调用方权限/签名校验。默认 `ONLINE_DOCKHOST` 模式下，`prepareLaunch` 直接将 Keystore 中的长效 `refreshToken` 写入调用方提供的 `sessionDir`（`auth.bin`）。任意第三方 App 绑定调用即可窃取账号、游戏库、触发 `claimFreeLicense` 并踢掉 CM 会话。
   - **最终修复**：新增 `HostApprovals` 持久化 `(packageName, certSha256)` 授权表 + 同签名者自动信任 + 共享 UID 全包复核 + 30s 缓存（随包变更广播失效）；除 `onHandshake` 外全方法强制 `requireApprovedHost(callerUid)`（未授权握手返回 `STATE_NEEDS_SETUP` + `accountName = null` + `setupIntent`）；`SteamSetupActivity` 增加防遮挡审批卡片与撤销列表；`SteamLaunchPreparer` 异常分支删除 `auth.bin`。

2. **单块快路径覆写不截断 `.part` + 多块重复 `chunkId` 续传漏写导致静默文件损坏**（✅ DC-2① 已修复于 `depotcore` `c93a4e2`；⏳ DC-2② 归 Batch 4）
   - **位置**：`depotcore-core/.../SteamDepotDownloader.kt`、`DepotFileSink.kt`
   - **机理**：① 单块快路径写入既有 `.part` 时未截断，残留更大旧 `.part` 会留下尾部脏字节；② 多块续传 `doneChunks` 仅存 `cidHex` 未含 `chunk.offset`，遇到重复全零块时崩溃续传会跳过后续 offset（整文件 SHA-1 会兜底报错重下，浪费带宽）；③ `doneChunks` 为空或旧 `.part` 超出 `totalSize` 时未清理。
   - **修复**：单块写入前先 `createEmptyFile(partPath)` 截断；多块路径在 `doneChunks.isEmpty() || partStat.sizeBytes > filePlan.totalSize` 时删除旧 `.part`；`doneChunks` 键改 `"${chunk.offset}:$cidHex"` 归 Batch 4。

3. **畸形 VZstd / VZip / ZIP chunk 载荷触发无界内存分配 OOM**（⏳ Batch 4 / P2）
   - **位置**：`depotcore-core/.../SteamChunkCodec.kt`、`depotcore-steam/.../JavaSteamDepotSource.kt`
   - **修复**：强制 `expectedLength in 0..64 MiB`、校验解压大小后分配、为 `decompressZip` 加上限校验。

### P1 高危

4. **登录页切换扫码→密码或刷新二维码时冻结最多 3 分钟**（✅ 已修复于 `depotcore` `5ceeba4`）
   - **位置**：`depotcore-steam/.../SteamSessionManager.kt`
   - **机理**：单线程 `callbackExecutor` 被 `pollingWaitForResult().get(180, SECONDS)` 占死，`ActiveQrLogin.cancel()` 未取消底层轮询 Future 与任务。
   - **修复**：交互认证改用独立线程池 `authExecutor`，取消时同时中断当前 `begin`/`poll` Future 与提交任务。
5. **并发 `checkpoint()` 覆盖状态导致下载永久卡死 `PAUSED`/`WAITING_SINK`，且 `cancel()` 不等待 95s 重试线程退出**（✅ 已修复于 `depotcore` `5ceeba4`）
   - **位置**：`depotcore-core/.../SteamDepotDownloader.kt`、`SteamDepotSource.kt`
   - **修复**：改用单一 `baseStatus`（`QUEUED`/`RUNNING`/`VERIFYING`）；锁外回调 `listener.onStatus`；给 `downloadChunk` 传取消检查并在关闭 `writeSession` 前等待 worker 退出（`cancelAndDrain`）。
6. **无超时 `runBlocking { .await() }` 死锁下载池 + 重试复用已断连 `session` + HTTP 状态码正则误匹配**（✅ 已修复于 `depotcore` `5ceeba4`）
   - **位置**：`depotcore-steam/.../JavaSteamDepotSource.kt`
   - **修复**：所有 CM `.await()` 套 `withTimeout(CM_TIMEOUT_MS)`；重试与刷新 token 前刷新 `ensureLoggedIn()`；可取消分片等待与退避；收紧 `HTTP_CODE_REGEX` 要求 HTTP/status 上下文避免匹配端口号/长度数字。
7. **PICS `depotfromapp` 共享 `visitedApps` 静默丢弃同父 App 的第 2+ 个 depot**（✅ 已修复于 `depotcore` `c93a4e2`）
   - **位置**：`depotcore-steam/.../SteamAppInfoParser.kt`
   - **修复**：移除跨 depot 共享的 `visitedApps`，改为按 depot 独立判断 `fromApp > 0 && fromApp != appId`。
8. **`AmphoraInstallCoordinator` 竞态：并发 `attach()` 双开任务、`FORGET` 后 `onCancelled()` 幽灵复活、UIDT 启动顺序竞态、`LiveTask` 泄露**（✅ 已修复于 `depotcore` `5ceeba4`）
   - **位置**：`depotcore-amphora/.../AmphoraInstallCoordinator.kt`
   - **修复**：按 `(callerUid, installId)` 串行化 `start`/`attach`/`control`；先注册 `tasks[key]` 再启 downloader 与 anchor；标记 `forgotten` 阻止复活；终态及时清理 `tasks`。
9. **`SteamSessionManager` 僵尸 pump 线程、OkHttp 连接池泄露、陈旧 client 快照与 Keystore 瞬时错误清空凭证库**（✅ 已修复于 `depotcore` `5ceeba4`）
   - **位置**：`depotcore-steam/.../SteamSessionManager.kt`、`SteamCredentialStore.kt`
   - **修复**：每个 pump 独立 `AtomicBoolean`；回调校验 `client === c`；复用单一 `sharedHttpClient`；`ensureLoggedIn` 校验客户端一致；仅对永久加密/数据损坏异常清空 Keystore。

### P2 中等（⏳ Batch 4）

10. 磁盘 PICS 缓存永不随 `changeNumber` 失效（即便 `forceRefresh = true`）（`SteamCatalogRepository.kt`）。
11. `SteamRuntimeProvisioner` 流未关闭/`n <= 0` 误判 EOF/校验失败残留坏 DLL；`SteamLaunchPreparer` 并发写共享 `runtimeDir`；`SteamCryptoInit` 正式版全量打 JavaSteam `Log.d`；`LocalDirectoryFileSink` 缺 `..` 校验；`pendingGuardCode` 缺 `@Volatile`。

---

## 三、`:sdk` 核心层（会话生命周期、着色器云同步与安装器）

### P0 严重

1. **`SessionHost.exit()` 在杀 `:wine` 进程前提前 280 ms 释放 `sessionLock`（新会话被误杀 + 双重结案）**（✅ 已修复于 `amphora` `150802e`）
   - **位置**：`sdk/.../internal/session/SessionHost.kt`、`SessionActivity.kt`
   - **机理**：`exit()` 先 `sessionLock?.close()` 再 `delay(280)` 后 `killProcess(myPid())`。在这 280 ms 窗口内，宿主 `observe()` 误判进程已退出并允许立刻重新启动游戏，Android 把新 `SessionActivity` 投递进正在垂死的 `:wine` 进程后瞬间被 `killProcess` 杀掉。
   - **最终修复**：新增 `@Volatile exiting` 实现 `exit()` 幂等，移除提前 `sessionLock?.close()`，交由内核在 `killProcess(myPid())` 时原子释放 POSIX 锁。

2. **`SessionHost.begin()` 竞态导致状态回退与孤儿 Wine 进程**（✅ 已修复于 `amphora` `150802e`）
   - **位置**：`sdk/.../internal/session/SessionHost.kt`
   - **最终修复**：按交叉结论不直接 `Job.cancel()` 不可中断的 `ProcessBuilder.start()`，改 `stage()` 单调不可逆（永不覆盖 `Ending`/`Failed`）、`startWine` 前检查 `Ending`、捕获 `IllegalArgumentException`、返回后**先赋值 `wine = process`** 再复核 `Ending` → `destroyForcibly()`。

### P1 高危

3. **`FossilizeReplayer` 与 `ShaderCacheSync` 的 120 s 阻塞调用不响应取消，遗留孤儿进程并把 `SessionController` 卡死在 `Launching`**（✅ 已修复于 `amphora` `a10c78f`）
   - **位置**：`sdk/.../internal/session/FossilizeReplayer.kt`、`ShaderCacheSync.kt`、`ShaderCacheCoordinator.kt`
   - **修复**：200 ms 轮询 `waitFor` + `finally { destroyForcibly() }` 且不吞 `CancellationException`；为 `httpGetText`/`httpDownloadFoz` 注册取消时 `conn.disconnect()`，并将 `httpGetText` 响应限制在 64 KiB 以内（顺手闭合 #10）。
4. **`SessionController.observe()` 在结案中途被取消导致重复计入游玩时长与重复结案**（✅ 已修复于 `amphora` `150802e`）
   - **位置**：`sdk/.../session/SessionController.kt`
   - **修复**：确认 `!isAlive()` 后将 `finalizer.finalize(record)` + `records.delete()` + `removeSessionTask()` + `last.value = ended` 整体包进 `withContext(NonCancellable)`。
5. **`SessionController.end()` 与 `launch()` 并发竞态，`end()` 的 `sweepProcesses` 误杀新启动的 Wine**（✅ 已修复于 `amphora` `a10c78f`）
   - **位置**：`sdk/.../session/SessionController.kt`
   - **修复**：新增 `lifecycleLock` 串行化 `launch()` 与 `end()`（锁序 `lifecycleLock -> lock`），防止 `end()` 的 `sweepProcesses` 与新会话启动交错。
6. **非 ASCII `.exe` 文件名在 `X-Amphora-Exe` HTTP 头抛 `IllegalArgumentException` 并触发全局 6 小时云着色器熔断**（✅ 已修复于 `amphora` `150802e`）
   - **位置**：`sdk/.../internal/session/ShaderCacheSync.kt`
   - **修复**：新增 `sanitizeHeaderValue()`（可打印 ASCII `0x20..0x7e`，上限 96 字符，对齐 `amphora-cache/src/index.ts:170`）清洗 `X-Amphora-Exe`/`Runtime`/`Device`，客户端 `IllegalArgumentException`（`code = -3`）不计入全局熔断。
7. **`ShaderUploadJobService.onDestroy()` 刚发起 disconnect 就取消 `disconnectScope`，及取消/上传竞态**（✅ 已修复于 `amphora` `a10c78f`）
   - **位置**：`sdk/.../internal/session/ShaderUploadJobService.kt`、`ShaderCacheCoordinator.kt`、`ShaderCacheSync.kt`
   - **修复**：`onDestroy` 改用 `Dispatchers.IO.dispatch` 断连（不受 `scope.cancel()` 影响）；`running.remove(jobId, entry)`；`httpPostFile`（及 `httpGetText`/`httpDownloadFoz`）在 `activeConnection?.set(conn)` 后复核 `isCancelled()`。
8. **`MonoManager.remove()` 锁外查 `sessionBusy()`、`RuntimeManager.uninstall()` 无互斥锁、非 `IOException` 卡死安装态**（✅ 已修复于 `amphora` `a10c78f`）
   - **位置**：`sdk/.../engine/MonoManager.kt`、`RuntimeManager.kt`
   - **修复**：`sessionBusy()` 移入锁内；`RuntimeManager` 补 `uninstallMutex` + `uninstalling` 保护并在删目录前清空 `_state`；`runInstall` 捕获广义 `Exception`（保留 `CancellationException` 抛出）。
9. **`WineBoot.killServer()` 不升级 `-k9` 且不杀超时 helper，导致 `PrefixTemplates` 清理 `.building-*` 失败残留**（✅ 已修复于 `amphora` `a10c78f`）
   - **位置**：`sdk/.../internal/container/WineBoot.kt`
   - **修复**：超时强杀 `wineserver -k` 并升级 `wineserver -k9`。

### P2 中等（⏳ Batch 4）

10. `ShaderCacheSync.httpGetText()` 无读入上限（OOM 风险）；`ShaderUploadJobService` 用 `parentFile.isDirectory` 复活已清理日志。
11. `WineRegistry.applyLaunchEntries()` 跳过空值条目但仍提前创建了空注册表节。

---

## 四、`proton-wine` 自定义补丁（C 内存安全与并发，✅ 已强推 `amphora/exp-11.0-20261123b` `7026335d367c`、CI 发布并经 Y700 `smoke.sh full` 41/41 PASS 验收）

### P0 / 高危项（经交叉核验校准）

1. **`android_ioctl()` 未对 `EINTR` 重试且缺少 `MSG_NOSIGNAL`**（降级 P2：Wine 信号处理自带 `SA_RESTART` 且忽略 `SIGPIPE`，顺手加固）
   - **位置**：`proton-wine/dlls/wineandroid.drv/device.c`
2. **`handle_add_device_locked()` 错误路径对非递归互斥锁 `android_cs` 自死锁**（降级 P2：仅 `ENOMEM` 触发，Batch 3 顺手修）
   - **位置**：`proton-wine/dlls/winebus.sys/bus_android.c`
   - **修复**：错误路径先解锁再销毁，或直接释放资源而不重入 `android_device_destroy()`。
3. **`dequeueBuffer` 在检查 `if (!ahb)` 前调用 `register_buffer()` + 错误路径 BufferQueue 槽与 FD 泄露**（降级 P2，Batch 3 顺手修）
   - **位置**：`proton-wine/dlls/wineandroid.drv/device.c`
   - **修复**：先判 `if (!ahb)` 再 `register_buffer`；`socketpair`/`sendHandle` 失败时回滚槽位并 `cancelBuffer`；客户端早退前必关 `buffer_fd`。
4. **`handle_ioctl_message()` 持 `dispatch_ioctl_lock` 调用 JNI 回调**（交叉结论：**不放锁**，否则 `destroyWindow_ioctl` 引入 UAF；`WineDriver.kt` 全为 `main.post{}` 异步，改在 `register_native_window` 加 owner 断言 + 契约注释）。
5. **`presenter_thread` 持有 `presenter->lock` 阻塞接收 AHB socket，可卡死 Android 主线程与 SurfaceFlinger 回调**（**确认 P1**，Batch 3 必修）
   - **位置**：`proton-wine/dlls/wineandroid.drv/present.c`
   - **修复**：在获取 `presenter->lock` 前将 `msg->count` 个 AHB 句柄收至栈/局部数组；修正 `present_recv` `0`（`EAGAIN`）偶发循环误拆 presenter。
6. **`handle_ioctl_message()` 非阻塞 `sendmsg()` `EINTR`/`EAGAIN` 处理**（P2，Batch 3 顺手加固）。
7. **`WINE_ANDROID_VULKAN_LAYER` 链式加载缺少 `vkGetDeviceQueue`/`2` 的 `VkQueue` dispatch key 修正**（`vulkan.c`）。
8. **`android_vkCreateDevice()` 就地修改调用方 `const` `pNext` 链**（`vulkan.c`）。
9. **`vkGetSemaphoreFdKHR` 失败后 `device->present_done` 保持 signaled 状态**（`vulkan.c`）。
10. **`NewIntArray` 未判空 + 共享 `looper_env` 缺 `ExceptionCheck/Clear`**（P2，Batch 3 顺手加固）。

### P2 中等（⏳ Batch 4）

11. `gamepad_host.c` 控制消息忽略 `EAGAIN` 丢包 + ALooper FD 复用竞态；
12. `vulkan.c` `GetInstanceProcAddr`/`GetDeviceProcAddr` 未判 `name == NULL`，`DestroyDevice` 未判函数指针为空；
13. `winedmo/unix_demuxer.c` 未检查 `av_bsf_get_null_filter` 返回值；
14. `ntdll/unix/virtual.c` `remap_anon_exec` 未排除 `MAP_SHARED`。

---

## 五、Devin Opus 5.5 High 交叉核验结论与 4 批执行路线

> [!IMPORTANT]
> 经 Devin Opus 5.5 High 逐文件源码复核后，对初审报告做了精准校准——**排除了 3 项生产路径误报、拦住了 3 个照原样改会引入新 Bug 的方案、并额外挖出 3 项真 P1**。

### 1. 评级校准与新增 3 项 P1
- **唯一 P0**：**DC-1**（`SteamPluginService` 无调用方校验泄露 `refreshToken`、游戏库、触发 `claimFreeLicense` 并踢掉 CM 会话）— **已修复**。
- **新增 3 项 P1**：
  - **N1**（✅ 已修）：插件 `env` 键含 `=` / NUL 或值含 NUL 时 `ProcessBuilder.environment().put` 抛未捕获 `IllegalArgumentException` 崩 `:wine`。
  - **N2**（✅ 已修于 `proton-wine` `d776c42b2c`）：`device.c` `ioctl_set_cursor` 限制光标最大 128×128，`android_ioctl` 遇 `EMSGSIZE` 直接返回错误不再杀游戏。
  - **N3**（已记录于 `TRACKING.md` & `17-PLUGIN-ARCHITECTURE.md`）：`depotcore` `ONLINE_DOCKHOST` 暂将一次性 `auth.bin` 写至 Amphora `sessionDir` 偏离 `17 §1-9④`（中期演进为 `ParcelFileDescriptor`/memfd 零落盘）。

### 2. 被纠正的 5 条修复方案（切勿按初稿硬改）
1. **PH-1 `env` 过滤**：不封 `WINE*`/`PROTON_*`/`DXVK_*`/`VKD3D_*`/`MESA_*`/`FEX_*`；仅在 SDK `EffectiveConfig` 封加载器/引擎目录保留前缀（`LD_`、`VK_`、`WINE_ANDROID_`、`GST_`、`WRAPPER_`、`ANDROID_`）+ 精确键，命中进 `rejectedEnv` 不阻断启动。
2. **plugin-host #3 `HostInstallCallback`**：不把 `InstallState` 改有界 `Channel(32)`（会丢 `DONE`）；保留单 `UNLIMITED` 队列，仅用 `AtomicReference` + `pendingProgress` 合并 `Progress`，`State` 超 1000 条终止。
3. **proton #4 `dispatch_ioctl_lock`**：不放锁（防 `destroyWindow_ioctl` UAF）；改加 owner 断言与 `WineDriver.kt` 异步契约注释。
4. **SDK-2 `SessionHost.begin()`**：不直接 `Job.cancel()` 不可中断的 `ProcessBuilder.start()`；改单调 `stage()` + 先赋值 `wine = process` 再复核 `Ending` → `destroyForcibly()`。
5. **PH-2 `installId` 撞车**：不改公开 API 为复合键；改在 `mutex` 内直接拒绝重复 `installId` 并返回 `CODE_CORRUPT`。

### 3. 4 批执行状态总览
- **第一批 + SDK-1/SDK-2（✅ 已完成并过全量门禁）**：DC-1 `HostApprovals` + UI、SDK #4 `NonCancellable` 结案、DC-2① `.part` 截断/清理、depotcore #7 `depotfromapp`、PH-1 + N1 保留 env 与语法校验、PH-2 拒重 `installId`、SDK #6 ASCII header 与熔断隔离、SDK-1 `exit()` 锁与幂等、SDK-2 单调 `stage()` 与先赋值后销毁。
- **第二批（✅ 全部完成并通过全量门禁）**：`:sdk` #3/#5/#7/#8/#9（含 P2 #10 meta 上限，`amphora` `a10c78f`）、`:plugin-host` #3/#4/#6/#7（`amphora` `9ed6399`）、`depotcore` #4/#5/#6/#8/#9（`depotcore` `5ceeba4`）。
- **第三批（✅ 已合入、CI 发布并通过 Y700 `smoke.sh full` 41/41 PASS 回归）**：`amphora/exp-11.0-20261123b` 已整理为 26+2 共 28 个清晰分层 commit（旧基线留存标签 `archive/exp-11.0-20261123b-pre-reorg`），含 N2 / #5 / PW-1 / PW-2 / PW-3 / #6 / #7 / #9 / #10 / #12 全部加固，由 `amphora-engine` `f1d175c` CI 编译发布 `amphora-wine-11.0-7026335d367c-fex-727948a-gfx-bdbb31e8` 并钉入 `recipe.json` `2026.12-m3.25`，Y700 实机 `smoke.sh full` **41/41 PASS（0 failed，185 s）**。
- **第四批（✅ Kotlin 侧 P2 已于 2026-12-14 收口）**：
  - `amphora-steam`：`HostFileBroker` 读写锁 + 符号链接保护（#5）、`PluginException` 溢出防崩溃 + `PluginSession` 空页/防 `TransactionTooLargeException` 误杀 + `PluginHost` 取消先吊销 Broker + `GameSourcePluginService` 有界线程池与 `onDestroy` 清理 + `PluginStore` 不吞瞬时 `IOException`（#8/#9/#10/#11）、`ShaderUploadJobService` 不复活已删日志（#10）、`WineRegistry.applyLaunchEntries` 跳过空值不建空节（#11）。
  - `depotcore`（`211ac25`）：DC-2② `doneChunks` 改 `"${offset}:$cidHex"` 键、DC-3 `SteamChunkCodec` 64 MiB 解压上限、DC #10 `SteamPicsCache` + `picsGetChangesSince` 增量失效、DC #11 `SteamRuntimeProvisioner` EOF/损坏 DLL 清理 + `SteamLaunchPreparer` 共享写锁 + `SteamCryptoInit` 正式版关 Debug 日志 + `LocalDirectoryFileSink` 防 `..` 逃逸 + `@Volatile pendingGuardCode`。
  - 其余 4 项 `proton-wine` C 侧低危 P2（#11–#14）留待下次 runtime 版本窗口随上游补丁一并评估。
