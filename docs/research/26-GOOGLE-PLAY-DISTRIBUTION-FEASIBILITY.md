# 26 · Google Play 合规分发可行性与 Carbon 红队审校备档

日期：2026-12-20  
生命周期：`DESIGN OPTION / REFERENCE`（**当前产品仍坚持直接分发，见 [`12-REWRITE-DESIGN.md`](12-REWRITE-DESIGN.md) D19；本文仅归档已验证的技术蓝图与源码级坑位，避免未来若评估 Play 入口时重复踩坑**）  
来源：2026-12-20 Google Play 合规路径调研 + Gemini Carbon 红队源码复核（核查范围：`amphora`、`amphora-engine`、`wine-arm64ec`）。

---

## 一、核心结论与定位

- **为什么调研**：Google Play 对非折腾用户的信任成本最低（免开启未知来源、免 Play Protect 拦截、免费 CDN 增量分发），且可合法接入 **15% 服务费**的纯赞助内购（Google Play Billing 小开发者档位）作为入口与可持续发展选项。
- **为什么暂不启动**：Play 禁止从站外下载可执行代码（包括 ARM64EC PE DLL 与外部热更 `.wasm`），会冻结 runtime 独立 OTA 更新节奏，且需在 `wine-arm64ec` 与 `:sdk` 做专项适配；当前项目仍处于纯内部开发期，优先聚焦主线能力。
- **架构策略**：未来若开启 Play 入口，保持同一套 `:sdk` 与 `core/`，新增独立 `play` flavor 与 GitHub 直装版并行。

---

## 二、Carbon 红队审校后的 3 项核心架构纠偏

### 1. 砍掉 Play Feature Delivery（PFD），原生 ELF 直接进 Base APK `jniLibs/arm64-v8a/`
- **为什么 PFD `on-demand` 会踩死坑**：动态模块下载后，`SplitCompat` 在应用用户态将 `.so` 解压到 `files/splitcompat/...`，文件的 SELinux 上下文是 **`app_data_file`** 而非 `apk_data_file`；在 `targetSdk = 36` 下直接 `execve` 会触发 SELinux **`EACCES`**。同时 `:wine` 运行在独立子进程，双进程并发初始化 `SplitCompat` 极易竞态。
- **更优方案**：当前整个 Android runtime 中的原生 ELF（含 `wine`、`wineserver`、`fossilize-replay` 与各类 `.so`）压缩后约 **35–50 MB**，直接打入 Base APK 的 `jniLibs/arm64-v8a/`（开启 `useLegacyPackaging = true` / `extractNativeLibs = true`），总 Base 下载约 50–60 MB（远低于 Play 200 MB 警告线）。由系统 `installd` 在安装期直接解压至正统 `apk_data_file` 的 `nativeLibraryDir`，零 `SplitCompat`、零多进程竞态、首启零等待。
- **为什么不强行关 `extractNativeLibs`**：虽然独立可执行 bin 只有 3 个（`wine`、`wineserver`、`fossilize-replay`），但关闭解压会连带破坏 Wine `aarch64-unix/*.so` 的 `stat`/`dlopen` 路径检查、GStreamer `opendir`/`readdir` 插件扫描与 Vulkan 层 JSON `access()` 校验，改造成本远大于节省的几十 MB 空间。

### 2. Play Asset Delivery（PAD）必须走 `fast-follow` + `on-demand`，禁用 `install-time`
- **硬限制**：PAD `install-time` 资源包**不解压为真实磁盘目录**（`getPackLocation()` 返回 `null`，仅能经 `AssetManager` 流式读），Wine 的 POSIX `open`/`mmap` 无法原地读取，会被迫二次拷贝 ~450 MB 进 `files/`。
- **正确划分**：
  - **`fast-follow`（`runtime_assets`）**：放 Windows PE DLL、DXVK、vkd3d-proton、字体与 `share/`；App 安装后后台自动拉取并解压为只读物理目录，Wine 原地读取 **0 冗余**。
  - **`on-demand`（`wine-mono`）**：仅运行 .NET 游戏时按需拉取，替代当前 `recipe.json` 指向 `dl.winehq.org` 的外部下载。
  - **为什么 PE 不走自建 CDN**：`aarch64-windows/*.dll` 与 DXVK/vkd3d 是 ARM64EC/ARM64X 原生机器码且属于引擎本体，从站外下载同样触碰 Play 可执行代码红线；自建 R2 CDN 仅保留纯静态数据（`fixes/*.json`、Fossilize 着色器池）。

### 3. 本地游戏目录用 `DocumentsProvider`，不走 SAF 全量拷贝
- **硬伤**：Play 版无法申请 `MANAGE_EXTERNAL_STORAGE`；`targetSdk = 36` 下去掉该权限后，Wine 无法直接 POSIX `open("/sdcard/...")`，而普通 SAF 只给 `content://` URI，会迫使几十 GB 游戏整份拷入私有目录（双倍空间）。
- **更优解**：实现自定义 `android.provider.DocumentsProvider`，把 App 私有目录 `files/games/` 暴露到系统「文件」App 左侧栏，用户直接移动/解压游戏进去——**免全盘权限、0 双倍拷贝、满速 ext4/f2fs POSIX I/O**，且兼容目录 `FS_CASEFOLD_FL` 大小写折叠。

---

## 三、已核实的 4 处源码级真坑

1. **`wine-arm64ec` 4 处 `realpath()` 穿透导致软链目录树与 COW 崩溃**
   - 虽然 `wine-arm64ec` 已避开 `/proc/self/exe` 改走 `argv[0]`，但 `wine` loader、`ntdll` 路径初始化、`wineserver` 查找 `../share/wine/nls/l_intl.nls` 以及 `WINE_COW_STORE` 写时复制仍调 `realpath()`：软链穿透回扁平 `nativeLibraryDir` 或只读 PAD 目录后，相对路径查找和 `WINE_COW_STORE` 前缀匹配均失效（游戏写系统文件报 `EACCES`/`EROFS`）。
   - **修法**：在 `wine-arm64ec` 增加 `AMPHORA_RUNTIME_ROOT` 逻辑根锚定，并令 `WINE_COW_STORE` 支持多物理根（`nativeLibraryDir:padAssetsPath`）。
2. **静默 600 MB 空间爆炸与 `amphora-core` 拒认软链**
   - `sdk/src/main/kotlin/build/amphora/sdk/internal/container/PrefixTemplates.kt` 构建薄前缀索引时，若 `files/runtime` 变为软链树且遍历不跟随软链，会零报错退化为每前缀全量硬拷贝 ~600 MB；
   - `core/amphora-core/src/runtime/manifest.rs` 与 `store.rs` 当前对 Android 目标硬编码 `allow_symlinks() = false`，需为 Play 拆分形态增加受控软链白名单校验模式。
3. **App 每次更新都会轮换 `nativeLibraryDir` 路径，且误触发全量前缀重建**
   - Android 11+ 每次更新 App 都会更换 `/data/app/~~<hash>/.../lib/arm64` 路径，因此前缀绝不能直连 `nativeLibraryDir` 或 PAD，必须保留 `files/runtime/` 稳定中转层，按 `PackageInfo.lastUpdateTime` 在启动期原子刷新软链（< 20 ms）；
   - `PrefixTemplates.kt:54-55` 当前 `runtimeStamp()` 取 `share/wine/wine.inf` 的 `lastModified()`，PAD 随更新重装改动 `mtime` 会误触发所有游戏前缀重建，应改用 `amphora-runtime.json` 的版本/哈希。
4. **残留进程清理名称匹配**
   - `sdk/src/main/kotlin/build/amphora/sdk/internal/session/WineProcesses.kt` 需同步识别 `jniLibs` 命名规则下的可执行进程名（如 `libamphora_exec_*`），防止兜底清理漏杀。

---

## 四、Google Play 审核与许可证合规清单

1. **必须剥离的 3 条外部可执行下载链（仅 `play` flavor）**：
   - `RuntimeManager` 的 R2 运行时 OTA 轮询与 UI 内 `adb push` 侧载提示；
   - `MonoManager` 直连 `dl.winehq.org` 下载 `wine-mono`（改走 PAD `on-demand`）；
   - `RedistCatalog` 直连外部下载并静默执行运行库 `.exe`（Play 版仅保留用户本地安装器导入）。
2. **`FOREGROUND_SERVICE_SPECIAL_USE`（`sdk/src/main/AndroidManifest.xml:10`）**：`targetSdk = 36` 下属强制人工审核与演示视频高退回项，提审前需准备合规申报视频或评估挂起策略。
3. **插件与纯赞助内购（15% 服务费）**：
   - 若外部商店插件未同步上架 Play，主导航不得展示空商店页或诱导侧载；随包分发的 `.wasm` 插件可行，但 Play 版不得远程热更 `.wasm`。
   - 纯赞助 IAP 使用 Google Play Billing，文案写明“支持开发者 / Tip Jar，不解锁额外功能”，**禁用“捐赠 / Donate”字眼**，清干净 App 内所有外链打赏入口；并**提供本地纪念性质的“支持者铭牌/致谢卡”状态变化**，避免测试支付无反馈被按 *fails to deliver purchased item* 拒审。
   - 商业前提：Play Console 主动报名 15% 小开发者计划、提交 W-8BEN/W-8BEN-E 税务表、收款主体需在 Google Play 支持的商家地区。
4. **许可证与 `.so` 命名细节**：`amphora-engine/scripts/runtime.sh:61` 当前包含 `libgmp.so`、`libnettle.so.8`、`libhogweed.so.6`、`libgnutls.so`（LGPLv3，且 `.so.8`/`.so.6` 带版本号后缀不符合 Android `jniLibs` `lib*.so` 规范）；中长期若将 Android Wine TLS 后端切至 BoringSSL/OpenSSL（Apache-2.0），可同时净化许可证并消除版本号后缀冲突。

---

## 五、分期行动边界（已录入 [`21-AUDIT-AND-PENDING-TRACKER.md`](21-AUDIT-AND-PENDING-TRACKER.md)）

- **现在就能顺手做、对 GitHub 直装版同样受益的通用小债**：
  1. `PrefixTemplates.kt` `runtimeStamp()` 改用 `amphora-runtime.json` 哈希而非 `wine.inf` `mtime`；
  2. 评估给 `files/games/` 增加 `DocumentsProvider`（兼顾无全盘权限场景与全速 POSIX）；
  3. 长期评估消灭 `libnettle.so.8` / `libhogweed.so.6` 版本后缀与 LGPLv3 加密栈。
- **真正启动 Play 上架时再集中做**：
  - Base `jniLibs` + PAD（`fast-follow`/`on-demand`）重打包、`wine-arm64ec` `AMPHORA_RUNTIME_ROOT` + 多根 `WINE_COW_STORE`、`play` flavor 剥离外部可执行下载链与 `MANAGE_EXTERNAL_STORAGE`、`bundletool` + `tools/check-16k.py --relro` 门禁实测。
