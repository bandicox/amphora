# Amphora 动态与远端内容分发总览

> 统一说明 Amphora 生态里所有远端/动态内容的归属、签名校验、缓存路径、熔断与发布流程，避免多处清单语义交叉。

## 1. 总体模型：3 个平行签名频道 + 插件自治

宿主侧所有动态内容统一经由 **`https://cache.amphora.build`**（`amphora-build/amphora-cache`，Cloudflare Worker + R2）分发，共用同一对 **Ed25519 密钥（`amphora-cache-2026-12`）** 与全局熔断开关（`REMOTE_DISABLED`）；每个频道通过独立的签名域和兼容边界彼此解耦。

| 频道 | 路径 | R2 对象前缀 | Ed25519 签名域与 Canonical Payload | 兼容保护 | 更新节奏 |
|---|---|---|---|---|---|
| **1. Runtime 频道**（Wine/FEX/DXVK/vkd3d/Turnip + Mono，按 target 隔离） | `GET /v1/runtime/<target>/p<N>.meta.json`<br>`GET /v1/runtime/<target>/p<N>.json` | `runtime/<target>/p<N>.{meta.json,json}` | `amphora-channel-v1\nruntime\n{target}\np{protocol}\n{sha256_lower}\n{size}\n{updatedAt}\n{expiresAt}` | 按 `target`（`android-arm64-bionic` / `macos-arm64-darwin`）与协议号 `p<N>` 隔离；30 天签名 TTL + 每周两次自动续签；强制正 `channelSeq`；`?sha=` 不匹配返回 `409`；内嵌 `recipe.json` 兜底 | 按周/按需（可独立于 App 升级底层组件） |
| **2. Fixes 频道**（按游戏兼容规则，D15 Layer 3 + 声明式动作） | `GET /v1/fixes/v1.meta.json`<br>`GET /v1/fixes/v1.json` | `fixes/v1.{meta.json,json}` | `amphora-fixes-v1\n{format}\n{sha256_lower}\n{size}\n{updatedAt}` | `values` 按 `SettingsCatalog` 白名单逐键校验；可选声明式动作 `registry` / `iniPatches` / `exeRewrite` / `addons` 由 `GameFixActions` 沙箱执行，旧 SDK 自动 `ignoreUnknownKeys` 向前兼容；优先级 `内置 recipe.fixes < 签名远端 fixes < 用户单游戏设置` | 随时（测好一款游戏即可发布） |
| **3. Shader 频道**（众包 Fossilize `.foz`） | `GET /v1/foz/:bucket/index.json`<br>`GET /v1/foz/:bucket/:gameId.meta.json`<br>`GET /v1/foz/:bucket/:gameId.foz`<br>`POST /v1/foz/:bucket/:gameId/submit` | `pool/foz/:bucket/...`<br>`inbox/foz/:bucket/...` | `amphora-foz-v1\n{bucket}\n{gameId}\n{sha256_lower}\n{size}\n{updatedAt}` | 按翻译层大版本分桶（如 `dxvk3-vkd3d3`），端侧本地 `fossilize-replay` 编译到当前 GPU | 每 6 小时自动合并 |

### 插件自治（不进宿主内容面）
游戏来源插件（`depotcore`、`amphora-plugin-itch` 等）自行管理其业务所需的远端内容（商店目录、Depot 下载、运行时辅助清单等），宿主仅提供插件协议与存储代理，不接管插件的依赖分发。

---

## 2. 端侧落盘与防篡改规则（`:sdk`）

| 频道 | SDK 模块 | 本地目录 | TTL / 退避 | 离线与防篡改策略 |
|---|---|---|---|---|
| **Runtime** | `amphora-core` `RuntimeStore` + `RuntimeManager`（Android）/ `MacRuntimeManager`（macOS） | `files/amphora/runtime-channel/<target>-p1.{envelope.json,checked}`<br>`<target>-p1.active.json` | 成功/404: 6h；错误: 30m；503: 6h | 读取与同步均由 `amphora-core` 校验严格 Ed25519 + `expiresAt` + SHA-256 + HTTPS URL + 单调递增 `channelSeq`/`updatedAt` 防降级；内容绑定 `DownloadTicket` 校验安装后原子切换 `<target>-p1.active.json`，保留 N-1 内置运行时支持离线回退；篡改即清除并回退内置 `recipe.json` |
| **Fixes** | `GameFixSync` | `files/amphora/fixes/v1.{meta.json,json,checked}` | 成功/404: 6h；错误: 30m；503: 6h | 启动时立即可读本地已验签缓存，后台非阻塞拉取更新并响应式推送到 `SettingsRepository` |
| **Shader** | `ShaderCacheSync` | `cache/amphora/games/<id>/fossilize/pool/cloud.{foz,sha256,...}` | 命中 6h；未命中 10m；503: 6h | 验签 + SHA-256 + `\x81FOSSILIZEDB` 魔数校验；计量网络限制 ≤ 4 MiB；不阻塞启动 |

> 说明：APK 内的 `sdk/src/main/assets/amphora/recipe.json` 字段 `shaderCacheUrl` 目前指向 `https://cache.amphora.build`（三个频道复用同一个动态内容基地址，后续可在 `:sdk` `0.3.x` 演进时按需整理为更语义化的字段名）。

---

## 3. 事件驱动发布（可复用 GitHub Action / Workflow，无定时轮询）

`amphora-build/amphora-cache` 提供两套可复用的 GitHub Actions（其他项目或第三方宿主也可直接调用）：

- **Composite Actions**（适合任何仓库直接在自己的 `push` job 里调用）：
  - `amphora-build/amphora-cache/.github/actions/publish-fixes@main`（传 `fixes-dir` 或 `bundle`）
  - `amphora-build/amphora-cache/.github/actions/publish-runtime@main`（传 `recipe` 或 `manifest`）
- **Reusable Workflows（`workflow_call`）**与 **`repository_dispatch`**：
  - `amphora-build/amphora-cache/.github/workflows/publish-fixes.yml@main`
  - `amphora-build/amphora-cache/.github/workflows/publish-runtime.yml@main`

`amphora` 仓库的 `.github/workflows/publish-content.yml` 监听 `main` 上 `fixes/**` 与 `recipe.json` 的变更，按密钥配置自动走两种模式之一：
1. 若在组织/仓库配置了 `SIGNING_PRIVATE_KEY` + `MERGE_TOKEN`，直接调用上述 Composite Action 签名发布；
2. 若希望私钥仅留在 `amphora-cache`，在 `amphora` 配置最小权限 `AMPHORA_CACHE_DISPATCH_TOKEN` 触发 `repository_dispatch`（或在 `amphora-cache` 手动点 `workflow_dispatch`）。

1. **发布一条新的按游戏修复（Fixes 频道）**
   - 在 `amphora` 仓库新增/修改 `fixes/<id>.json`（必须写明 `reason` 和验证 `source`）。
   - 运行 `python3 tools/sync-fixes.py --sync` 同步进 `recipe.json`，并过 CI（`sync-fixes.py --check` + `RecipeTest` 强校验 `SettingsCatalog`）。
   - 合并进 `main` 后由 `publish-content.yml` 事件触发，自动校验、Ed25519 签名并发布到 `/v1/fixes/`。

2. **发布兼容的 Runtime 频道更新（Runtime 频道）**
   - `amphora-engine` CI 发布新 Runtime Release 后，由 `build.yml`（配 `AMPHORA_PR_TOKEN` 时）自动调用 `ci/open-recipe-pr.py`，以 token 所属账号的身份（`<id>+<login>@users.noreply.github.com`）把 `sdk/src/main/assets/amphora/recipe.json` 的更新（含递增 `id` 与 `channelSeq`）直接推到 `amphora` 的 `main`，不再开 PR（未改宿主↔`wineandroid.drv` JNI/socket 协议时仍属 `protocol = 1`）。
   - 审核并真机验收合并进 `main` 后，由 `publish-content.yml` 自动导出 `p1.json`、Ed25519 签名并发布到 `/v1/runtime/android-arm64-bionic/p1.*`（`amphora-cache` 每周一/四 03:17 UTC 自动定时巡检，临近过期前 10 天自动重签）。

3. **紧急熔断**
   - 在 Cloudflare Dashboard 将 `amphora-cache` Worker 环境变量 `REMOTE_DISABLED` 设为 `"true"`，所有 `/v1/*` 立即返回 `503`，端侧自动退避 6 小时并无缝回退本地已验签缓存或 APK 内置 `recipe.json`。

---

## 4. `fixes/*.json` 声明式动作与 Steam `891390` 边界

- **声明式动作字段**（全部可选，旧版 `:sdk` 0.2.x 通过 `ignoreUnknownKeys` 向前兼容，由内部 `GameFixActions` 执行）：
  - `values`：映射到 `SettingsCatalog` 的单游戏设置（含 `wine.args` / `wine.env` / `wine.dllOverrides` 等）；若一条规则仅含动作，也须保留 `"values": {}`。
  - `registry`：启动前经 `WineRegistry.applyLaunchEntries` 幂等写入允许范围（`Software\<vendor>`）内的 `HKCU` / `HKLM` 键值。
  - `iniPatches`：启动前在沙箱根（`game:` / `prefix:` / `users:`，禁止 `..` 越界）内按节/键安全合并 `.ini`，默认 `onlyIfMissing: true` 不覆盖用户自调参数。
  - `exeRewrite`：`{ "from": "Launcher.exe", "to": "Binaries/Game.exe" }`，仅在目标相对路径实际存在于游戏目录且未被外部覆盖时跳过坏启动器。
  - `addons`：声明按需运行库包名（如 `["d3dcompiler_47", "vcrun2022"]`，供后续 Common Redist Addon 机制消费）。
- **Steam 官方 `891390`（`Steam Play 2.0 Manifests`）**：
  - 实测 Steam CM 对 `891390` 标注 `section_type = ownersonly`，匿名连接会返回 `app_denied_tokens`。
  - **禁止在 Cloudflare Worker 上存放 Steam 账号实时代理请求**；正确边界是：由已登录 Steam 的端侧插件（如 DepotCore）在用户合法 CM 会话中读取并缓存 `891390`，而 `cache.amphora.build` 始终只做静态 R2 分发与 Ed25519 验签。
