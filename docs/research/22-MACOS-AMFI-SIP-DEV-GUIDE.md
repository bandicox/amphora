# 22 · macOS Apple Silicon 开发门禁：SIP / AMFI / Authenticated Root

日期：2026-12-17（整理自 2026-12-16 本机实证）  
适用范围：`amphora-engine` macOS Apple Silicon 运行时（Wine 12 + FEX 硬件 x86-TSO + KosmicKrisp + DXMT/Mullion，macOS 26/27+）在**无付费 Apple Developer 账号**阶段的内测开发与验证。  
关联文档：[`12-REWRITE-DESIGN.md`](12-REWRITE-DESIGN.md)（D19–D21）。

---

## 一、核心结论

- 内部开发阶段不需要付费 Apple Developer 账号，也不做「零 entitlement 妥协」（坚持完整 XNU 4K 页 + 硬件 x86-TSO；**2026-12-19 确认**：`com.apple.developer.cross-architecture-support` 为付费 Apple Developer 账号后台自助勾选能力，支持 Developer ID 分发、无需特批；对外公开发布前再开通付费账号换正式签名，开发期保持内层 `wine.app` 布局与正式版一致）。
- 本机拦截点是 **AMFI 拒绝 ad-hoc 签名的受限 entitlement**，不是 SIP 本身。
- **推荐最小配置**：`csrutil enable --without debug` + [`amfi-allow`](https://github.com/Lakr233/amfi-allow) 仅对 `wine.app` 内 loader 放行 cdhash 白名单。
  - 全关 SIP（`csrutil disable`）是超集、也能跑，但不是目标态（若机器已全关，不必为了工具专门进 Recovery 切回）。
  - **Authenticated Root 保持开启**；**FileVault 不需要动**。
  - **不要在日用机上全局关 AMFI**（`nvram boot-args="amfi_get_out_of_my_way=1"`）：Apple Silicon 上还需 Permissive + 关闭 boot-args 过滤才生效，且会改变 Mach 端口守卫导致 Chromium/Electron 触发 `EXC_GUARD`（需额外 `ipc_control_port_options=0`）。

---

## 二、四层安全机制对照

| 层 | 职责 | 开发机要求 | 说明 |
|---|---|---|---|
| **SIP** | 调试 / 文件系统 / kext / NVRAM 等开关集合 | 最小只需 `csrutil enable --without debug` | 关闭调试限制以允许 `task_for_pid(amfid)` 成功；全关 SIP 多放开了文件系统/kext/NVRAM，`amfi-allow` 用不到 |
| **AMFI** | 运行期签名与 **受限 entitlement** 校验 | 保持全局开启；仅对 `wine.app` 用 `amfi-allow` | `amfi-allow` 只改 `amfid` 堆上 1 字节 + `/Library/Preferences/com.apple.security.coderequirements.plist` cdhash 白名单，其余进程 AMFI 照常 |
| **Authenticated Root** | 开机校验 Signed System Volume（APFS 快照封印） | **保持开启** | 与 SIP 独立，`csrutil disable` 不会自动关闭它 |
| **FileVault** | 用登录密码封装卷密钥 | 不需要改动 | Apple Silicon 默认已有硬件级静态加密，与 FileVault 开关独立 |

---

## 三、机制与本机实证

4K 页、`posix_spawnattr_set_4k_page_size_np`、低 4 GiB 地址空间、硬件 x86-TSO / `x18` 自定义 ABI 均挂在受限 entitlement `com.apple.developer.cross-architecture-support` 上。Wine 11.23+ / 12 ARM64 loader 只要采用 ad-hoc 签名并声称该 entitlement，AMFI 就会直接 `SIGKILL`（`Adhoc signed app with restricted entitlements`）。免费 Apple 账号的 `…-unmanaged` 无法签出该权限（Apple DTS Quinn: [forums/845976](https://developer.apple.com/forums/thread/845976)）；付费账号 + Provisioning Profile 是正式分发路径（[Wine-devel 2026-08](https://list.winehq.org/hyperkitty/list/wine-devel@list.winehq.org/thread/CKG5CEN2BE5VRXZ7O7NX4YUSBH3247WH/)）。

**实证记录（macOS 27.2.1 `26B131` / Darwin 27.2.0 `RELEASE_ARM64_T6041`，`vm.cs_system_enforcement=1`）**：
1. `amfi-allow` 以 `arm64e` ad-hoc 编译通过；`status` 可解析 `AMFIRequirementsManager` 与 stock requirement（无 root 时 `task_for_pid(amfid)` 失败，符合预期）。
2. 最小 `.app` 声称 `com.apple.developer.cross-architecture-support` → 退出码 **137**，系统日志 `AMFI: bailing out because of restricted entitlements`。
3. `sudo amfi-allow allow <bundle 内二进制>` → `amfid` adopt 该 cdhash（`_isRunningInternalBuild=1`），同一探针正常运行 **exit 0**。
4. `amfi-allow off` 后以**新 vnode** 重跑 → 再次 **exit 137**（内核按 vnode 缓存旧校验结果，旧文件本身仍可活）。

参考对照：[wine-darwin-nix `docs/amfi-debugging.md`](https://github.com/fractuscontext/wine-darwin-nix/blob/main/docs/amfi-debugging.md)。

---

## 四、本机操作步骤

每次重启或重新签名 `wine.app` 后执行一次（必须指向 `.app` bundle 内 loader，不能指向拷出的裸二进制）：

```bash
# Recovery 模式下推荐最小 SIP 配置（已全关的机器可先保持）
# csrutil enable --without debug

git clone https://github.com/Lakr233/amfi-allow.git && make -C amfi-allow
sudo ./amfi-allow/amfi-allow allow /path/to/wine.app/Contents/MacOS/wine
sudo ./amfi-allow/amfi-allow status
```

> **虚拟机说明**：VirtualBuddy / UTM Apple 后端 / Pomme 客机可独立实验 SIP/AMFI，但半虚拟化 Metal 不具备完整 Metal 3/4 能力，不适合作为 3D 性能与帧时间验证机（与 GitHub `xcode-27` 虚拟化 runner 同理）。
