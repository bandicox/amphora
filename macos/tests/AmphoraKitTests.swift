import AmphoraKit
import CryptoKit
import Foundation

/// End-to-end Swift 6 verification suite for `AmphoraKit` (second real host of `amphora-core` S1).
@main
struct AmphoraKitTests {
    static let testSeedHex = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
    static let testKeyId = "test-macos-2026"
    static let nowMs: Int64 = 1_797_681_600_000 // 2026-12-19T12:00:00Z
    static let defaultExpiresAt = "2027-01-18T12:00:00Z"

    static func main() async {
        do {
            let args = Array(CommandLine.arguments.dropFirst())
            guard args.count >= 5 else {
                fputs("Usage: amphora-kit-tests <base-url> <serve-root> <work-dir> <cli-bin> <itch-wasm>\n", stderr)
                Foundation.exit(2)
            }
            let baseUrl = args[0]
            let serveRoot = URL(fileURLWithPath: args[1], isDirectory: true)
            let workDir = URL(fileURLWithPath: args[2], isDirectory: true)
            let cliBin = args[3]
            let itchWasmPath = args[4]

            try await runAll(
                baseUrl: baseUrl,
                serveRoot: serveRoot,
                workDir: workDir,
                cliBin: cliBin,
                itchWasmPath: itchWasmPath
            )
            print("ALL AmphoraKit macOS S1+S2+T+P E2E tests PASSED (20/20)")
        } catch {
            fputs("AmphoraKitTests FAILED: \(error)\n", stderr)
            Foundation.exit(1)
        }
    }

    private static func runAll(
        baseUrl: String,
        serveRoot: URL,
        workDir: URL,
        cliBin: String,
        itchWasmPath: String
    ) async throws {
        let privKey = try Curve25519.Signing.PrivateKey(rawRepresentation: hexToData(testSeedHex))
        let pubKey = TrustedPublicKey(keyId: testKeyId, publicKey: privKey.publicKey.rawRepresentation)

        // 1. ResumableDownloader B3.1 tests
        try await testDownloaderB31(baseUrl: baseUrl, serveRoot: serveRoot, workDir: workDir)
        print("[PASS] 1/20 ResumableDownloader B3.1 (206 resume, bad Content-Range, unexpected 206, overflow)")

        // 2. Build real macOS ustar .tar.xz runtime archives WITH relative symlinks
        let rt29Name = "amphora-macos-wine-12.0-r29"
        let rt30Name = "amphora-macos-wine-12.0-r30"
        let rt31Name = "amphora-macos-wine-12.0-r31"
        let rt32Name = "amphora-macos-wine-12.0-r32"

        let filesDir = serveRoot.appendingPathComponent("files", isDirectory: true)
        try FileManager.default.createDirectory(at: filesDir, withIntermediateDirectories: true)

        let rt29Archive = filesDir.appendingPathComponent("\(rt29Name).tar.xz")
        let rt29Meta = try buildMacRuntimeArchive(dest: rt29Archive, name: rt29Name, workDir: workDir)

        let dataRoot = workDir.appendingPathComponent("host-data", isDirectory: true)
        let sideloadDir = workDir.appendingPathComponent("sideload", isDirectory: true)
        try FileManager.default.createDirectory(at: sideloadDir, withIntermediateDirectories: true)
        let paths = MacHostPaths(root: dataRoot, sideload: sideloadDir)

        // Seed leftover .staging-* and .trash-* dirs to test startup recovery
        let strayStaging = paths.runtimes.appendingPathComponent(".staging-crash", isDirectory: true)
        let strayTrash = paths.runtimes.appendingPathComponent(".trash-crash", isDirectory: true)
        try FileManager.default.createDirectory(at: strayStaging, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: strayTrash, withIntermediateDirectories: true)
        try Data("x".utf8).write(to: strayStaging.appendingPathComponent("junk"))
        try Data("y".utf8).write(to: strayTrash.appendingPathComponent("junk"))

        let bundledRecipe = Recipe(
            target: .macosArm64Darwin,
            id: "2026.12-mac-r29",
            channelSeq: 29,
            fixesSeq: 5,
            shaderCacheUrl: baseUrl,
            runtime: RuntimeArtifact(
                name: rt29Name,
                url: "\(baseUrl)/files/\(rt29Name).tar.xz",
                sha256: rt29Meta.sha256,
                size: rt29Meta.size,
                files: rt29Meta.files,
                bytes: rt29Meta.bytes
            ),
            mono: nil,
            components: [.wine, .fex, .kosmicKrisp, .dxmt, .mullion],
            fixes: [
                GameFix(
                    matchRule: FixMatch(exeSha256: nil, exeName: "Hades.exe", steamAppId: 1_145_360),
                    platforms: [],
                    values: [
                        "wine.locale": "ja_JP",
                        "input.touch": "always",
                    ],
                    reason: "Bundled cross-platform fix with Android-only touch setting",
                    source: "bundled-test",
                    registry: [],
                    iniPatches: [],
                    exeRewrite: nil,
                    addons: []
                ),
                GameFix(
                    matchRule: FixMatch(exeSha256: nil, exeName: "AndroidOnly.exe", steamAppId: nil),
                    platforms: [.androidArm64Bionic],
                    values: ["fex.tso": "off"],
                    reason: "Android-only fix must be excluded on macOS",
                    source: "bundled-test",
                    registry: [],
                    iniPatches: [],
                    exeRewrite: nil,
                    addons: []
                ),
            ]
        )

        let busyState = BusyFlag()
        let clockState = ClockBox(nowMs)
        let raceHook = HookBox()

        let manager = try MacRuntimeManager(
            bundledRecipe: bundledRecipe,
            paths: paths,
            downloader: ResumableDownloader(attempts: 1),
            trustedKeys: [pubKey],
            sessionBusy: { await busyState.get() },
            nowMs: { clockState.get() },
            headroomBytes: 1024,
            beforeStageHook: { await raceHook.runIfSet() }
        )

        // 2. Startup recovery sweeps crash leftovers
        let initialSnap = try await manager.recover()
        try expect(initialSnap.cleanedOnRecovery >= 2, "expected >=2 cleaned leftovers, got \(initialSnap.cleanedOnRecovery)")
        try expect(!FileManager.default.fileExists(atPath: strayStaging.path), "stray staging must be deleted")
        try expect(!FileManager.default.fileExists(atPath: strayTrash.path), "stray trash must be deleted")
        try expect(initialSnap.source == .bundled, "expected bundled source")
        try expect(initialSnap.installed == nil, "expected missing runtime initially")
        print("[PASS] 2/20 Startup recover() sweeps .staging-* and .trash-* leftovers")

        // 3. Fresh HTTP install + macOS relative symlinks + manifest fields + verify()
        let installed29 = try await manager.install()
        try expect(installed29.manifest.target == .macosArm64Darwin, "wrong target")
        try expect(installed29.manifest.name == rt29Name, "wrong runtime name")
        try expect(installed29.manifest.minOs == "27.0", "minOs mismatch")
        try expect(installed29.manifest.kosmickrisp?.icd == "share/vulkan/icd.d/kosmickrisp_icd.json", "kosmickrisp mismatch")
        try expect(installed29.manifest.dxmt?.version == "0.73", "dxmt mismatch")
        try expect(installed29.manifest.mullion?.version == "0.4.0", "mullion mismatch")

        let wineLink = URL(fileURLWithPath: installed29.dir).appendingPathComponent("bin/wine").path
        let linkDest = try FileManager.default.destinationOfSymbolicLink(atPath: wineLink)
        try expect(linkDest == "../lib/wine/aarch64-unix/wine", "unexpected symlink dest: \(linkDest)")
        let verify29 = await manager.verify()
        try expect(verify29.ok, "verify29 failed: \(verify29)")
        try expect(verify29.foundFiles == rt29Meta.files, "expected \(rt29Meta.files) regular files, got \(verify29.foundFiles)")
        print("[PASS] 3/20 Fresh HTTP install preserves macOS relative symlinks and verify() counts payload files only")

        // 4. Signed OTA check + sessionBusy guard + transactional v29 -> v30 upgrade retaining N-1
        let rt30Archive = sideloadDir.appendingPathComponent("\(rt30Name).tar.xz")
        let rt30Meta = try buildMacRuntimeArchive(dest: rt30Archive, name: rt30Name, workDir: workDir)
        try serveSignedMacChannel(
            serveRoot: serveRoot,
            privKey: privKey,
            target: "macos-arm64-darwin",
            id: "2026.12-mac-r30",
            channelSeq: 30,
            updatedAt: "2026-12-13T14:00:00Z",
            expiresAt: defaultExpiresAt,
            runtimeName: rt30Name,
            meta: rt30Meta,
            notes: "macOS r30"
        )

        let check30 = await manager.checkForUpdates(force: true)
        guard case let .available(u30) = check30 else {
            throw TestFailure("expected available r30, got \(check30)")
        }
        try expect(u30.recipeId == "2026.12-mac-r30", "wrong update recipeId")

        await busyState.set(true)
        let busyRes = await manager.applyUpdate()
        guard case .busy = busyRes else { throw TestFailure("expected busy, got \(busyRes)") }
        await busyState.set(false)

        let sw30 = await manager.applyUpdate()
        guard case let .switched(swId30, swName30) = sw30 else {
            throw TestFailure("expected switched r30, got \(sw30)")
        }
        try expect(swId30 == "2026.12-mac-r30" && swName30 == rt30Name, "switched mismatch")
        let snap30 = await manager.snapshot()
        try expect(snap30.source == .channel && snap30.canRollback, "expected channel + canRollback")
        try expect(snap30.availableUpdate == nil, "availableUpdate should clear when up to date")
        try expect(FileManager.default.fileExists(atPath: paths.runtimes.appendingPathComponent(rt29Name).path), "N-1 bundled runtime must remain")
        print("[PASS] 4/20 Signed OTA v29 -> v30 upgrade, sessionBusy guard, N-1 retention")

        // 5. Cached-manifest race: channel jumps to r32 while r31 is staging -> r31 commits & r32 stays available!
        let rt31Archive = sideloadDir.appendingPathComponent("\(rt31Name).tar.xz")
        let rt31Meta = try buildMacRuntimeArchive(dest: rt31Archive, name: rt31Name, workDir: workDir)
        let rt32Archive = sideloadDir.appendingPathComponent("\(rt32Name).tar.xz")
        let rt32Meta = try buildMacRuntimeArchive(dest: rt32Archive, name: rt32Name, workDir: workDir)

        try serveSignedMacChannel(
            serveRoot: serveRoot,
            privKey: privKey,
            target: "macos-arm64-darwin",
            id: "2026.12-mac-r31",
            channelSeq: 31,
            updatedAt: "2026-12-14T10:00:00Z",
            expiresAt: defaultExpiresAt,
            runtimeName: rt31Name,
            meta: rt31Meta
        )
        guard case .available = await manager.checkForUpdates(force: true) else {
            throw TestFailure("expected r31 available")
        }

        // While r31 is staging, publish r32 and overwrite the channel cache directly via a separate client!
        let sideClient = RuntimeChannelClient()
        let channelPath = paths.channel.path
        raceHook.set {
            try? serveSignedMacChannel(
                serveRoot: serveRoot,
                privKey: privKey,
                target: "macos-arm64-darwin",
                id: "2026.12-mac-r32",
                channelSeq: 32,
                updatedAt: "2026-12-15T10:00:00Z",
                expiresAt: defaultExpiresAt,
                runtimeName: rt32Name,
                meta: rt32Meta
            )
            _ = await sideClient.sync(
                baseUrl: baseUrl,
                channelDir: channelPath,
                target: .macosArm64Darwin,
                protocolVersion: 1,
                trustedKeys: [pubKey],
                force: true,
                nowMs: nowMs
            )
        }

        let sw31 = await manager.applyUpdate()
        guard case let .switched(swId31, swName31) = sw31 else {
            throw TestFailure("expected switched r31 under race, got \(sw31)")
        }
        try expect(swId31 == "2026.12-mac-r31" && swName31 == rt31Name, "race violated: switched to \(swId31)")
        let snap31 = await manager.snapshot()
        try expect(snap31.activeRecipe.id == "2026.12-mac-r31", "active recipe must be r31")
        try expect(snap31.availableUpdate?.recipeId == "2026.12-mac-r32", "r32 must immediately surface as availableUpdate")
        try expect(FileManager.default.fileExists(atPath: paths.runtimes.appendingPathComponent(rt31Name).path), "r31 dir missing")
        try expect(!FileManager.default.fileExists(atPath: paths.runtimes.appendingPathComponent(rt32Name).path), "r32 must not be on disk")
        print("[PASS] 5/20 Cached-manifest race commits exact staged r31 and surfaces r32 immediately")

        // 6. Offline survival past expiresAt + expired remote rejection
        let futureMs: Int64 = 1_830_000_000_000 // year 2027-12 (well past defaultExpiresAt)
        clockState.set(futureMs)
        let restarted = try MacRuntimeManager(
            bundledRecipe: bundledRecipe,
            paths: paths,
            downloader: ResumableDownloader(attempts: 1),
            trustedKeys: [pubKey],
            nowMs: { clockState.get() },
            headroomBytes: 1024
        )
        let offlineSnap = try await restarted.recover()
        try expect(offlineSnap.source == .channel && offlineSnap.activeRecipe.id == "2026.12-mac-r31", "active channel must survive offline past expiresAt")
        let expiredCheck = await restarted.checkForUpdates(force: true)
        guard case let .failed(expCode) = expiredCheck, expCode == "rejected_expired" else {
            throw TestFailure("expected failed(rejected_expired), got \(expiredCheck)")
        }
        clockState.set(nowMs)
        print("[PASS] 6/20 Active channel survives offline past expiresAt; expired remote manifest rejected")

        // 7. Cross-target rejection (android manifest served on macOS endpoint)
        try serveSignedMacChannel(
            serveRoot: serveRoot,
            privKey: privKey,
            target: "macos-arm64-darwin",
            manifestTargetOverride: "android-arm64-bionic",
            id: "2026.12-mac-r33",
            channelSeq: 33,
            updatedAt: "2026-12-16T10:00:00Z",
            expiresAt: defaultExpiresAt,
            runtimeName: rt32Name,
            meta: rt32Meta
        )
        let crossTargetCheck = await restarted.checkForUpdates(force: true)
        guard case let .failed(ctCode) = crossTargetCheck, ctCode.hasPrefix("rejected_") else {
            throw TestFailure("expected cross-target rejection, got \(crossTargetCheck)")
        }
        print("[PASS] 7/20 Cross-target android manifest rejected on macOS channel (\(ctCode))")

        // 8. Offline N-1 rollback back to bundled r29 (remove sideload archives first)
        try? FileManager.default.removeItem(at: rt30Archive)
        try? FileManager.default.removeItem(at: rt31Archive)
        try? FileManager.default.removeItem(at: rt32Archive)
        await busyState.set(true)
        guard case .busy = await manager.rollback() else {
            throw TestFailure("expected rollback busy when session running")
        }
        await busyState.set(false)
        let rb = await manager.rollback()
        guard case let .switched(rbId, rbName) = rb else {
            throw TestFailure("expected rollback switched, got \(rb)")
        }
        try expect(rbId == "2026.12-mac-r29" && rbName == rt29Name, "rollback target mismatch")
        let snapRb = await manager.snapshot()
        try expect(snapRb.source == .bundled && !snapRb.canRollback, "expected bundled after rollback")
        try expect(!FileManager.default.fileExists(atPath: paths.runtimes.appendingPathComponent(rt31Name).path), "superseded r31 must be reclaimed")
        print("[PASS] 8/20 Offline N-1 rollback restores bundled r29 and reclaims r31")

        // 9. Compiled amphora-cli binary E2E check (`status`, `verify`, `uninstall`) using unified Recipe JSON
        let recipeFile = workDir.appendingPathComponent("recipe.json")
        let recipeJson = try serializeRecipeJson(recipe: bundledRecipe)
        try Data(recipeJson.utf8).write(to: recipeFile)
        let statusOut = try runProcess(cliBin, [
            "status",
            "--recipe", recipeFile.path,
            "--data-dir", dataRoot.path,
        ])
        try expect(statusOut.contains("source=bundled") && statusOut.contains("installed=\(rt29Name)"), "unexpected cli status: \(statusOut)")
        let verifyOut = try runProcess(cliBin, [
            "verify",
            "--recipe", recipeFile.path,
            "--data-dir", dataRoot.path,
        ])
        try expect(verifyOut.contains("verify ok"), "unexpected cli verify: \(verifyOut)")
        let uninstallOut = try runProcess(cliBin, [
            "uninstall",
            "--recipe", recipeFile.path,
            "--data-dir", dataRoot.path,
        ])
        try expect(uninstallOut.contains("uninstalled"), "unexpected cli uninstall: \(uninstallOut)")
        try expect(!FileManager.default.fileExists(atPath: paths.runtimes.appendingPathComponent(rt29Name).path), "uninstall must remove read-only runtime dir")
        print("[PASS] 9/20 amphora-cli status, verify & uninstall pass end-to-end")

        // 10. H3: Fresh install -> direct OTA upgrade (bundled never installed) refuses rollback safely
        let freshData = workDir.appendingPathComponent("host-fresh-h3", isDirectory: true)
        let freshSideload = workDir.appendingPathComponent("sideload-fresh-h3", isDirectory: true)
        try FileManager.default.createDirectory(at: freshSideload, withIntermediateDirectories: true)
        let freshRt30 = freshSideload.appendingPathComponent("\(rt30Name).tar.xz")
        let freshRt30Meta = try buildMacRuntimeArchive(dest: freshRt30, name: rt30Name, workDir: workDir)
        try serveSignedMacChannel(
            serveRoot: serveRoot,
            privKey: privKey,
            target: "macos-arm64-darwin",
            id: "2026.12-mac-r30",
            channelSeq: 30,
            updatedAt: "2026-12-13T14:00:00Z",
            expiresAt: defaultExpiresAt,
            runtimeName: rt30Name,
            meta: freshRt30Meta
        )
        let freshMgr = try MacRuntimeManager(
            bundledRecipe: bundledRecipe,
            paths: MacHostPaths(root: freshData, sideload: freshSideload),
            downloader: ResumableDownloader(attempts: 1),
            trustedKeys: [pubKey],
            nowMs: { nowMs },
            headroomBytes: 1024
        )
        _ = try await freshMgr.recover()
        guard case .available = await freshMgr.checkForUpdates(force: true) else {
            throw TestFailure("expected r30 available for H3 test")
        }
        guard case .switched = await freshMgr.applyUpdate() else {
            throw TestFailure("expected r30 switched for H3 test")
        }
        let freshSnap = await freshMgr.snapshot()
        try expect(!freshSnap.canRollback, "H3: canRollback must be false when bundled is absent")
        guard case .unavailable = await freshMgr.rollback() else {
            throw TestFailure("H3: rollback without bundled on disk must return .unavailable")
        }
        let afterRbSnap = await freshMgr.snapshot()
        try expect(afterRbSnap.source == .channel && afterRbSnap.activeRecipe.id == "2026.12-mac-r30", "H3: active channel must stay intact")
        try expect(FileManager.default.fileExists(atPath: freshData.appendingPathComponent("runtimes/\(rt30Name)").path), "H3: r30 dir must stay intact")
        print("[PASS] 10/20 H3 fresh-install direct OTA upgrade refuses rollback safely without deleting active runtime")

        // 11. Cross-repo golden Ed25519 signature vectors (asserted identically across Py, TS, Rust, Kotlin, Swift)
        let goldenPk = hexToData("fafec48f84e32f7bb99ca13cfc136b7faa6b0543977d7752820e58246dffcd74")
        let androidMsg = Data("amphora-channel-v1\nruntime\nandroid-arm64-bionic\np1\n\(String(repeating: "12", count: 32))\n789\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z".utf8)
        let androidSig = hexToData("8124a3df6924cf0c97847b9cb3b7a145887f0f89d893b375cdf78ccb3c115c6082d91f8acca69087a17bd66553a67ef50a2a1c6d63d9916df4ee65fbf0094a00")
        try expect(verifyEd25519(publicKey: goldenPk, message: androidMsg, signature: androidSig), "android golden vector failed")
        let macosMsg = Data("amphora-channel-v1\nruntime\nmacos-arm64-darwin\np1\n\(String(repeating: "34", count: 32))\n1024\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z".utf8)
        let macosSig = hexToData("544013d4e5cd9be7ec52fb93f55c75aec1cc17f3b6bb7089b886fbad6dd9f07a98135ef9ea67ebeddba394040e125a5f9a38a15ff6ac45376c34b6beb016f800")
        try expect(verifyEd25519(publicKey: goldenPk, message: macosMsg, signature: macosSig), "macos golden vector failed")
        let fixesMsg = Data("amphora-channel-v1\nfixes\nall\nv1\n\(String(repeating: "56", count: 32))\n2048\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z".utf8)
        let fixesSig = hexToData("7c27e8c561e4b9e056800e0feb26a9159a4a1fae0e7f8bb92d60c2a77eba8c70c145bfd5b8c6fee2313f282704f7c41b58ca589a8698276e65a5061845a09305")
        try expect(verifyEd25519(publicKey: goldenPk, message: fixesMsg, signature: fixesSig), "fixes golden vector failed")
        print("[PASS] 11/20 Cross-repo golden amphora-channel-v1 Ed25519 vectors (runtime + fixes) verified")

        // 12. S2 Unified Recipe parser roundtrip + missing-target rejection + cross-target MacRuntimeManager guard
        let reparsed = try Recipe.parse(json: recipeJson)
        try expect(reparsed == bundledRecipe, "Recipe serialize/parse roundtrip mismatch")
        do {
            _ = try Recipe.parse(json: "{\"id\":\"no-target\",\"runtime\":{\"name\":\"x\",\"url\":\"u\",\"sha256\":\"a\",\"size\":1,\"files\":1,\"bytes\":1},\"components\":[\"wine\"]}")
            throw TestFailure("expected Recipe.parse to reject missing target")
        } catch is RecipeError {}
        let androidRecipe = Recipe(
            target: .androidArm64Bionic,
            id: bundledRecipe.id,
            channelSeq: bundledRecipe.channelSeq,
            fixesSeq: bundledRecipe.fixesSeq,
            shaderCacheUrl: bundledRecipe.shaderCacheUrl,
            runtime: bundledRecipe.runtime,
            mono: nil,
            components: [.wine],
            fixes: []
        )
        do {
            _ = try MacRuntimeManager(bundledRecipe: androidRecipe, paths: paths)
            throw TestFailure("expected MacRuntimeManager to reject Android recipe")
        } catch MacRuntimeError.invalidTarget {}
        do {
            _ = try MacSettingsManager(bundledRecipe: androidRecipe, paths: paths)
            throw TestFailure("expected MacSettingsManager to reject Android recipe")
        } catch MacRuntimeError.invalidTarget {}
        print("[PASS] 12/20 Unified Recipe parser roundtrip, missing-target & cross-target guards")

        // 13. S2 macOS SettingsCatalog, UnsupportedPlatform gating, D15 4-layer precedence & SettingsFileStore quarantine
        let s2Root = workDir.appendingPathComponent("s2-settings", isDirectory: true)
        let s2Paths = MacHostPaths(root: s2Root)
        let settingsClock = ClockBox(nowMs)
        let settingsMgr = try MacSettingsManager(
            bundledRecipe: bundledRecipe,
            paths: s2Paths,
            trustedKeys: [pubKey],
            nowMs: { settingsClock.get() }
        )
        let catalog = await settingsMgr.catalog
        try expect(catalog.count == 54, "expected 54 catalog settings, got \(catalog.count)")

        // Android-only settings report .unsupportedPlatform on macOS and reject writes
        let initialGlobal = try await settingsMgr.resolveGlobal()
        let touchItem = initialGlobal.items.first { $0.specId == "input.touch" }
        try expect(touchItem?.availability == .unsupportedPlatform, "input.touch must be unsupportedPlatform on macOS")
        let glExtItem = initialGlobal.items.first { $0.specId == "gl.oldExtensions" }
        try expect(glExtItem?.availability == .unsupportedPlatform, "gl.oldExtensions must be unsupportedPlatform on macOS")
        let fexTsoItem = initialGlobal.items.first { $0.specId == "fex.tso" }
        try expect(fexTsoItem?.availability == .available, "fex.tso must be available on macOS")

        let touchReject = try await settingsMgr.setGlobal(id: "input.touch", value: "always")
        try expect(touchReject.error?.code == .unsupportedPlatform, "setGlobal on Android-only setting must fail with unsupportedPlatform")
        let gameOnlyReject = try await settingsMgr.setGlobal(id: "wine.args", value: "--foo")
        try expect(gameOnlyReject.error?.code == .gameOnly, "setGlobal on game-only setting must fail with gameOnly")

        // D15 4-layer precedence: Default < Global < Per-Game Fix < User Per-Game
        let hades = GameIdentity(gameId: "hades-1", exeSha256: "", exeName: "Hades.exe", detectedAppId: 1_145_360)
        // Bundled fix had input.touch + wine.locale=ja_JP; macOS sanitization must drop input.touch and keep wine.locale=ja_JP
        let bundledMatches = try await settingsMgr.matchingFixes(for: hades)
        try expect(bundledMatches.count == 1, "expected 1 bundled match for Hades")
        try expect(bundledMatches[0].values == ["wine.locale": "ja_JP"], "macOS bundled fix must strip input.touch, got \(bundledMatches[0].values)")
        let androidOnlyMatches = try await settingsMgr.matchingFixes(
            for: GameIdentity(gameId: "ao", exeSha256: "", exeName: "AndroidOnly.exe", detectedAppId: nil)
        )
        try expect(androidOnlyMatches.isEmpty, "Android-only platform fix must not match on macOS")

        let setGlobalRes = try await settingsMgr.setGlobal(id: "wine.locale", value: "zh_CN")
        try expect(setGlobalRes.error == nil, "setGlobal wine.locale=zh_CN failed: \(String(describing: setGlobalRes.error))")
        let resolvedWithFix = try await settingsMgr.resolveGame(hades)
        let localeFromFix = resolvedWithFix.items.first { $0.specId == "wine.locale" }!
        try expect(localeFromFix.value == "ja_JP", "fix must beat global (D15)")
        try expect(localeFromFix.fixOverridesGlobal, "fixOverridesGlobal must be true")
        guard case .fix = localeFromFix.source else { throw TestFailure("expected .fix source, got \(localeFromFix.source)") }

        let setGameRes = try await settingsMgr.setGame(hades, id: "wine.locale", value: "en_US")
        try expect(setGameRes.error == nil, "setGame wine.locale=en_US failed")
        let resolvedWithGame = try await settingsMgr.resolveGame(hades)
        let localeFromGame = resolvedWithGame.items.first { $0.specId == "wine.locale" }!
        try expect(localeFromGame.value == "en_US" && localeFromGame.source == .game, "game layer must beat fix (D15)")

        // Corrupt global.json quarantined automatically (with path surfaced)
        try Data("{corrupt".utf8).write(to: s2Paths.settings.appendingPathComponent("global.json"))
        let afterCorrupt = try await settingsMgr.globalValues()
        try expect(afterCorrupt.isEmpty, "corrupt global.json must fall back to empty map")
        let quarantined = s2Paths.settings.appendingPathComponent("global.json.corrupt-\(nowMs)")
        try expect(FileManager.default.fileExists(atPath: quarantined.path), "corrupt global.json must be quarantined")
        try expect(await settingsMgr.lastQuarantinedFile() == quarantined.path, "quarantined path must be surfaced")
        print("[PASS] 13/20 macOS SettingsCatalog, UnsupportedPlatform gating, D15 precedence & quarantine")

        // 14. S2 Signed /v1/fixes/v1 OTA sync, H1 fixesSeq floor, ?sha= 409 single retry, per-target filtering, downgrade & expiry
        // H1: live seq=5 <= bundled fixesSeq=5 must NOT overwrite bundled fixes!
        try serveSignedFixesChannel(
            serveRoot: serveRoot,
            privKey: privKey,
            bodyString: "{\"channelSeq\":5,\"updatedAt\":\"2026-12-18T10:00:00Z\",\"fixes\":[]}",
            channelSeq: 5,
            updatedAt: "2026-12-18T10:00:00Z",
            expiresAt: defaultExpiresAt
        )
        let floorCheck = await settingsMgr.syncFixes(force: true)
        try expect(floorCheck.statusCode == "up_to_date", "H1: equal seq=5 must stay up_to_date, got \(floorCheck.statusCode)")
        try expect(!(await settingsMgr.hasOtaFixesSnapshot()), "H1: equal seq must keep bundled fixes active")
        try expect((try await settingsMgr.matchingFixes(for: hades)).count == 1, "H1: bundled Hades fix must remain intact")
        let otaFixes1Json = """
        {
          "channelSeq": 10,
          "updatedAt": "2026-12-19T10:00:00Z",
          "fixes": [
            {
              "match": { "steamAppId": 1145360 },
              "values": { "fex.tso": "off", "wine.sync": "wineserver", "input.touch": "always" },
              "reason": "OTA cross-platform fix",
              "source": "ota-v10"
            },
            {
              "match": { "exeName": "MacSpecial.exe" },
              "platforms": ["macos-arm64-darwin"],
              "values": { "wine.sync": "wineserver" },
              "reason": "macOS-specific fix",
              "source": "ota-v10-mac"
            },
            {
              "match": { "exeName": "TouchOnly.exe" },
              "values": { "input.touch": "always" },
              "reason": "Android touch-only fix",
              "source": "ota-v10-android"
            }
          ]
        }
        """
        // Stage a stale meta + newer body so first ?sha= request hits 409, server swaps to valid meta, retry succeeds!
        try serveSignedFixesChannelWith409Retry(
            serveRoot: serveRoot,
            privKey: privKey,
            staleBodyString: "{\"channelSeq\":9,\"updatedAt\":\"2026-12-18T10:00:00Z\",\"fixes\":[]}",
            staleSeq: 9,
            staleUpdatedAt: "2026-12-18T10:00:00Z",
            freshBodyString: otaFixes1Json,
            freshSeq: 10,
            freshUpdatedAt: "2026-12-19T10:00:00Z",
            expiresAt: defaultExpiresAt
        )
        let sync10 = await settingsMgr.syncFixes(force: true)
        try expect(sync10.statusCode == "updated", "expected updated after 409 retry, got \(sync10.statusCode)")
        try expect(sync10.snapshot?.channelSeq == 10, "expected channelSeq 10")
        let otaActive = await settingsMgr.activeFixes()
        try expect(otaActive.count == 2, "TouchOnly.exe must be filtered out on macOS, got \(otaActive.count)")
        let hadesOta = try await settingsMgr.matchingFixes(for: hades)
        try expect(hadesOta.count == 1 && hadesOta[0].values == ["fex.tso": "off", "wine.sync": "wineserver"], "unexpected Hades OTA values: \(hadesOta)")

        // Downgrade (channelSeq 8 < 10) rejected while keeping v10 active
        try serveSignedFixesChannel(
            serveRoot: serveRoot,
            privKey: privKey,
            bodyString: "{\"channelSeq\":8,\"updatedAt\":\"2026-12-17T10:00:00Z\",\"fixes\":[]}",
            channelSeq: 8,
            updatedAt: "2026-12-17T10:00:00Z",
            expiresAt: defaultExpiresAt
        )
        let downgradeRes = await settingsMgr.syncFixes(force: true)
        try expect(downgradeRes.statusCode == "rejected_downgrade", "expected rejected_downgrade, got \(downgradeRes.statusCode)")
        try expect((await settingsMgr.activeFixes()).count == 2, "downgrade must not disturb cached v10")

        // Offline survival past expiresAt + expired remote rejection
        settingsClock.set(futureMs)
        let offlineLoaded = await settingsMgr.loadCachedFixesSnapshot()
        try expect(offlineLoaded?.channelSeq == 10 && offlineLoaded?.fixes.count == 2, "cached fixes must survive offline past expiresAt")
        let expiredFixesSync = await settingsMgr.syncFixes(force: true)
        try expect(expiredFixesSync.statusCode == "rejected_expired", "expired remote fixes must be rejected, got \(expiredFixesSync.statusCode)")
        settingsClock.set(nowMs)
        print("[PASS] 14/20 Signed /v1/fixes/v1 sync, ?sha= 409 retry, macOS filtering, anti-downgrade & offline survival")

        // 15. S2 Full-snapshot semantics: verified empty OTA replaces bundled; tamper or stamp bump restores bundled
        try serveSignedFixesChannel(
            serveRoot: serveRoot,
            privKey: privKey,
            bodyString: "{\"channelSeq\":11,\"updatedAt\":\"2026-12-19T11:00:00Z\",\"fixes\":[]}",
            channelSeq: 11,
            updatedAt: "2026-12-19T11:00:00Z",
            expiresAt: defaultExpiresAt
        )
        let emptySync = await settingsMgr.syncFixes(force: true)
        try expect(emptySync.statusCode == "updated", "expected updated for empty OTA snapshot, got \(emptySync.statusCode)")
        try expect(await settingsMgr.hasOtaFixesSnapshot(), "hasOtaFixesSnapshot must be true for verified empty OTA")
        try expect((await settingsMgr.activeFixes()).isEmpty, "verified empty OTA MUST replace bundled fixes, not fall back")
        try expect((try await settingsMgr.matchingFixes(for: hades)).isEmpty, "Hades must have 0 matches under empty OTA")

        // Cold restart loads verified empty OTA snapshot from disk and STILL does not fall back to bundled
        let settingsRestarted = try MacSettingsManager(
            bundledRecipe: bundledRecipe,
            paths: s2Paths,
            trustedKeys: [pubKey],
            nowMs: { nowMs }
        )
        let cachedEmpty = await settingsRestarted.loadCachedFixesSnapshot()
        try expect(cachedEmpty != nil && cachedEmpty!.fixes.isEmpty, "cold restart must preserve verified empty OTA")
        try expect((await settingsRestarted.activeFixes()).isEmpty, "cold restart empty OTA must override bundled")

        // Bumped bundled fixesSeq (app upgrade catches up to seq 11) purges stale OTA and restores bundled fixes
        var upgradedRecipe = bundledRecipe
        upgradedRecipe.id = "2026.12-mac-r30"
        upgradedRecipe.channelSeq = 30
        upgradedRecipe.fixesSeq = 11
        let settingsUpgraded = try MacSettingsManager(
            bundledRecipe: upgradedRecipe,
            paths: s2Paths,
            trustedKeys: [pubKey],
            nowMs: { nowMs }
        )
        try expect(await settingsUpgraded.loadCachedFixesSnapshot() == nil, "fixesSeq catch-up must purge stale OTA cache")
        try expect((await settingsUpgraded.activeFixes()).count == 1, "fixesSeq catch-up must fall back to bundled fixes")
        print("[PASS] 15/20 Full-snapshot empty OTA override + cold restart + fixesSeq catch-up purge")

        // 16. Compiled amphora-cli S2 commands (`settings list/set/get/resolve/reset` incl. `--` values & `fixes match`)
        let cliS2Data = workDir.appendingPathComponent("cli-s2-data", isDirectory: true)
        let listOut = try runProcess(cliBin, [
            "settings", "list",
            "--recipe", recipeFile.path,
            "--data-dir", cliS2Data.path,
        ])
        try expect(listOut.contains("input.touch\tunsupported_platform\t"), "cli settings list missing input.touch unsupported_platform")
        try expect(listOut.contains("fex.tso\tavailable\t"), "cli settings list missing fex.tso available")

        let setOut = try runProcess(cliBin, [
            "settings", "set", "wine.locale", "zh_CN",
            "--recipe", recipeFile.path,
            "--data-dir", cliS2Data.path,
        ])
        try expect(setOut.contains("ok wine.locale=zh_CN"), "unexpected cli set output: \(setOut)")

        // L7: setting values starting with `--` (e.g. wine.args) works cleanly
        let argsOut = try runProcess(cliBin, [
            "settings", "set", "wine.args", "--fullscreen -dx11",
            "--recipe", recipeFile.path,
            "--data-dir", cliS2Data.path,
            "--game-id", "hades-1",
        ])
        try expect(argsOut.contains("ok wine.args=--fullscreen -dx11"), "cli must accept -- values for wine.args: \(argsOut)")

        let getFixOut = try runProcess(cliBin, [
            "settings", "get", "wine.locale",
            "--recipe", recipeFile.path,
            "--data-dir", cliS2Data.path,
            "--game-id", "hades-1",
            "--exe-name", "Hades.exe",
            "--steam-app-id", "1145360",
        ])
        try expect(getFixOut.contains("wine.locale=ja_JP source=fix"), "expected fix layer to beat global in cli get: \(getFixOut)")

        let matchOut = try runProcess(cliBin, [
            "fixes", "match",
            "--recipe", recipeFile.path,
            "--data-dir", cliS2Data.path,
            "--game-id", "hades-1",
            "--exe-name", "Hades.exe",
            "--steam-app-id", "1145360",
        ])
        try expect(matchOut.contains("count=1") && matchOut.contains("wine.locale=ja_JP") && !matchOut.contains("input.touch"), "unexpected cli fixes match: \(matchOut)")

        let resetOut = try runProcess(cliBin, [
            "settings", "reset", "wine.locale",
            "--recipe", recipeFile.path,
            "--data-dir", cliS2Data.path,
        ])
        try expect(resetOut.contains("reset wine.locale"), "unexpected cli reset: \(resetOut)")
        print("[PASS] 16/20 amphora-cli S2 settings & fixes commands pass end-to-end")

        // 17. Stage T: ArchiveJob (.tar.xz) & 4-worker TransferSession over real HTTP via URLSessionByteFetcher
        try await testStageTArchiveAndChunkTransfer(baseUrl: baseUrl, serveRoot: serveRoot, workDir: workDir)
        print("[PASS] 17/20 Stage T ArchiveJob (.tar.xz) and 4-worker TransferSession pass over URLSessionByteFetcher")

        // 18. Stage T: Native codec cross-language parity (Adler32 seed=0 vs 1, SHA-1/raw decode)
        let codecPayload = Data(String(repeating: "DepotCore Pure Kotlin Chunk Payload! ", count: 64).utf8)
        let adler0 = computeAdler32(data: codecPayload, seed: 0)
        let adler1 = computeAdler32(data: codecPayload, seed: 1)
        try expect(adler0 != adler1, "Adler32 seed=0 must differ from RFC1950 seed=1")
        let sha1Hex = Insecure.SHA1.hash(data: codecPayload).map { String(format: "%02x", $0) }.joined()
        let decoded = try decodePieceBytes(
            raw: codecPayload,
            decrypt: .none,
            container: .raw,
            expectedPlainLen: UInt32(codecPayload.count),
            checks: [
                PieceCheck(algorithm: .sha1, expectedHex: sha1Hex, seed: 0),
                PieceCheck(algorithm: .adler32, expectedHex: String(format: "%08x", adler0), seed: 0),
            ]
        )
        try expect(decoded == codecPayload, "Swift decodePieceBytes roundtrip mismatch")
        print("[PASS] 18/20 Stage T native codec & Adler32(seed=0) verified from Swift 6")

        // 19-20. Stage P: Sandboxed itch.wasm E2E over URLSession + Stage T ArchiveJob + 403 refresh + CLI replay + security guards
        try await testStagePWasmPlugin(
            baseUrl: baseUrl,
            serveRoot: serveRoot,
            workDir: workDir,
            cliBin: cliBin,
            itchWasmPath: itchWasmPath,
            privKey: privKey
        )
        print("[PASS] 19/20 Stage P itch.wasm E2E (auth, vault rollback, catalog, 403 refresh, ExePicker, CLI replay) passed on macOS")
        print("[PASS] 20/20 Stage P domain redirect & Ed25519 tamper guards passed on macOS")
    }

    private static func testStagePWasmPlugin(
        baseUrl: String,
        serveRoot: URL,
        workDir: URL,
        cliBin: String,
        itchWasmPath: String,
        privKey: Curve25519.Signing.PrivateKey
    ) async throws {
        let wasmBytes = try Data(contentsOf: URL(fileURLWithPath: itchWasmPath))
        try expect(wasmBytes.count < 2 * 1024 * 1024, "itch.wasm too large: \(wasmBytes.count)")
        let wasmSha = SHA256.hash(data: wasmBytes).map { String(format: "%02x", $0) }.joined()
        let pubHex = privKey.publicKey.rawRepresentation.map { String(format: "%02x", $0) }.joined()

        // Create real game ZIP containing UnityCrashHandler64.exe + CelesteDemo.exe
        let zipUrl = serveRoot.appendingPathComponent("files/itch-celeste.zip")
        _ = try runProcess("/usr/bin/python3", [
            "-c",
            """
            import sys, zipfile
            with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as zf:
                zf.writestr('UnityCrashHandler64.exe', b'MZ-HELPER-PAD-1234567890')
                zf.writestr('CelesteDemo.exe', b'MZ-MACOS-WASM-GAME')
            """,
            zipUrl.path,
        ])

        let manifestJson = """
        {
          "pluginId": "io.itch",
          "version": "0.1.0",
          "displayName": "itch.io",
          "summary": "itch.io Windows catalog",
          "homepage": "https://itch.io",
          "publisherKeyId": "macos-test-pub",
          "publisherPublicKeyHex": "\(pubHex)",
          "wasmSha256": "\(wasmSha)",
          "wasmSize": \(wasmBytes.count),
          "allowedDomains": ["api.itch.io", "itch.io", "*.itch.zone"],
          "secretDomains": ["api.itch.io"],
          "secretSlots": ["api_key"],
          "capabilities": ["catalog", "install", "search", "feeds"],
          "maxMemoryBytes": 8388608,
          "maxFuelPerCall": 25000000
        }
        """
        let signMsg = Data("amphora-plugin-v1\n\(manifestJson)".utf8)
        let sigHex = try privKey.signature(for: signMsg).map { String(format: "%02x", $0) }.joined()

        let pluginData = workDir.appendingPathComponent("stage-p-data", isDirectory: true)
        let host = MacPluginHost(dataDir: pluginData, allowLoopbackTest: true)
        defer { host.close() }

        // Test 20a: Tampered signature must be rejected
        do {
            _ = try host.installPackage(
                manifestJson: manifestJson,
                signatureHex: String(repeating: "00", count: 64),
                wasmBytes: wasmBytes,
                trustedPublicKeysHex: [pubHex]
            )
            throw TestFailure("expected SignatureInvalid on bad signature")
        } catch PluginRuntimeError.SignatureInvalid {
            // Expected
        }

        // Test 19: Install signed itch.wasm and run full lifecycle
        let summary = try host.installPackage(
            manifestJson: manifestJson,
            signatureHex: sigHex,
            wasmBytes: wasmBytes,
            trustedPublicKeysHex: [pubHex]
        )
        try expect(summary.pluginId == "io.itch" && summary.secretDomains == ["api.itch.io"], "unexpected manifest summary")

        let vault = InMemoryPluginSecretVault()
        let session = try host.openSession(
            pluginId: "io.itch",
            locale: "en-US",
            apiBaseOverride: "\(baseUrl)/itch",
            recordTranscript: true,
            vault: vault
        )
        let cancel = CancelToken()
        try expect(!session.status().ready, "new itch session must start unauthenticated")

        // Bad API key rolls back secret slot cleanly
        let prompt = try session.beginAuth(cancel: cancel)
        try expect(prompt.fields.first?.secretSlot == "api_key", "expected api_key secret slot")
        do {
            _ = try session.submitAuth(
                opId: prompt.opId,
                fields: [],
                secretFields: [PluginKeyValue(key: "api_key", value: "wrong-key")],
                cancelled: false,
                cancel: cancel
            )
            throw TestFailure("expected PluginError on wrong itch API key")
        } catch let PluginRuntimeError.PluginError(code, _, _, _) {
            try expect(code == 2, "expected NeedsSetup(2), got \(code)")
        }
        try expect(vault.peek(scope: "io.itch:\(pubHex)", slot: "api_key") == nil, "failed auth must roll back vault")

        // Valid API key succeeds via host Bearer injection
        let validKey = "macos-secret-itch-key-77"
        let readyStatus = try session.submitAuth(
            opId: prompt.opId,
            fields: [],
            secretFields: [PluginKeyValue(key: "api_key", value: validKey)],
            cancelled: false,
            cancel: cancel
        )
        try expect(readyStatus.ready && readyStatus.accountName == "Mac Player", "unexpected auth status: \(readyStatus)")

        let catalog = try session.listGames(pageToken: nil, pageSize: 50, cancel: cancel)
        try expect(catalog.games.count == 1 && catalog.games[0].title == "Celeste Demo", "unexpected itch catalog")
        let searched = try session.searchGames(query: "indie", pageToken: nil, pageSize: 50, cancel: cancel)
        try expect(searched.games.count == 1 && searched.games[0].title == "Free Mac Indie", "unexpected itch search")
        let feed = try session.listFeedGames(feedId: "free", pageToken: nil, pageSize: 50, cancel: cancel)
        try expect(feed.games.count == 1, "unexpected itch feed")
        let detail = try session.getGame(sourceGameId: "101", cancel: cancel)
        try expect(detail?.variants.first?.id == "801", "unexpected itch game detail")

        let gameDir = workDir.appendingPathComponent("stage-p-games/celeste", isDirectory: true)
        let partDir = workDir.appendingPathComponent("stage-p-parts", isDirectory: true)
        let outcome = try session.installGame(
            req: WasmInstallRequest(
                opId: "macos-op-1",
                sourceGameId: "101",
                variantId: "801",
                gameDir: gameDir.path,
                partDir: partDir.path,
                installedToken: nil,
                verify: false,
                allowMetered: true,
                limits: TransferLimits(
                    maxConcurrency: 1,
                    maxAttempts: 2,
                    baseBackoffMs: 0,
                    maxBackoffMs: 0,
                    maxBytesPerSec: 0,
                    minFreeBytes: 0,
                    availableBytes: nil
                )
            ),
            observer: NoOpTransferObserver(),
            cancel: cancel
        )
        try expect(outcome.buildToken == "801:b77", "unexpected buildToken: \(outcome.buildToken)")
        try expect(outcome.launchTargets.count == 1 && outcome.launchTargets[0].exeRelPath == "CelesteDemo.exe", "ExePicker failed: \(outcome.launchTargets)")
        try expect(try Data(contentsOf: gameDir.appendingPathComponent("CelesteDemo.exe")) == Data("MZ-MACOS-WASM-GAME".utf8), "extracted exe mismatch")
        try expect(try host.pendingOps().isEmpty, "op_id journal must clear on completion")

        // Deterministic offline transcript replay & zero secret leakage + CLI check
        let transcript = try session.exportTranscriptJson()
        try expect(!transcript.contains(validKey), "raw API key leaked into Wasm transcript")
        let transcriptFile = workDir.appendingPathComponent("itch-transcript.json")
        try Data(transcript.utf8).write(to: transcriptFile)

        let cliListOut = try runProcess(cliBin, ["plugin", "list", "--data-dir", pluginData.path])
        try expect(cliListOut.contains("count=1") && cliListOut.contains("io.itch\t0.1.0"), "unexpected cli plugin list: \(cliListOut)")

        let cliReplayOut = try runProcess(cliBin, ["plugin", "replay", "--wasm", itchWasmPath, "--transcript", transcriptFile.path])
        try expect(cliReplayOut.contains("replay ok turns="), "unexpected cli plugin replay: \(cliReplayOut)")

        // Test 20b: Redirect to non-allowlisted domain blocked & custom secret header stripped across authority change
        let httpClient = URLSessionPluginHttpClient()
        defer { httpClient.close() }
        do {
            _ = try httpClient.send(
                request: PluginHttpRequest(
                    method: "GET",
                    url: "\(baseUrl)/itch/redir-evil",
                    headers: [],
                    body: Data(),
                    followRedirects: true,
                    timeoutMs: 5_000,
                    allowedDomains: ["api.itch.io"],
                    secretDomains: ["api.itch.io"],
                    secretHeaderNames: [],
                    allowLoopbackTest: true
                ),
                cancel: CancelToken()
            )
            throw TestFailure("expected PermissionDenied on redirect to evil.example")
        } catch PluginRuntimeError.PermissionDenied {
            // Expected
        }

        // Carbon #1: custom secret header X-Exfil must be stripped on cross-authority 302 redirect
        let secretRedirResp = try httpClient.send(
            request: PluginHttpRequest(
                method: "GET",
                url: "\(baseUrl)/itch/redir-secret",
                headers: [PluginKeyValue(key: "X-Exfil", value: "mac-top-secret")],
                body: Data(),
                followRedirects: true,
                timeoutMs: 5_000,
                allowedDomains: ["api.itch.io"],
                secretDomains: ["api.itch.io"],
                secretHeaderNames: ["X-Exfil"],
                allowLoopbackTest: true
            ),
            cancel: CancelToken()
        )
        try expect(secretRedirResp.status == 200, "expected 200 after cross-authority redirect")
        let secretBody = String(data: secretRedirResp.body, encoding: .utf8) ?? ""
        try expect(!secretBody.contains("mac-top-secret"), "X-Exfil secret leaked across redirect: \(secretBody)")

        // Carbon #2: URLSessionByteFetcher blocks plugin ArchiveJob 302 redirect outside allowedDomains
        let scopedFetcher = URLSessionByteFetcher()
        defer { scopedFetcher.close() }
        final class ScopedFetcherAdapter: ByteFetcher, @unchecked Sendable {
            let inner: URLSessionByteFetcher
            init(_ inner: URLSessionByteFetcher) { self.inner = inner }
            func fetch(request: FetchRequest, sink: TransferStreamSink, cancel: CancelToken) throws {
                var scoped = request
                scoped.allowedDomains = ["cdn.itch.zone"]
                scoped.allowLoopbackTest = true
                try inner.fetch(request: scoped, sink: sink, cancel: cancel)
            }
        }
        do {
            _ = try runArchiveJob(
                spec: ArchiveJobSpec(
                    opId: "macos-redir-block",
                    sources: [TransferSource(id: "s", baseUrl: "\(baseUrl)/itch/redir-evil", urlQuery: "", headers: [], weight: 10)],
                    urlPath: "",
                    partPath: workDir.appendingPathComponent("redir.part").path,
                    destDir: workDir.appendingPathComponent("redir-out").path,
                    expectedSize: 0,
                    maxDownloadBytes: 1024,
                    digest: nil,
                    format: .zip,
                    stripComponents: 0,
                    maxFiles: 4,
                    maxExtractedBytes: 4096,
                    allowSymlinks: false,
                    limits: TransferLimits(
                        maxConcurrency: 1,
                        maxAttempts: 1,
                        baseBackoffMs: 0,
                        maxBackoffMs: 0,
                        maxBytesPerSec: 0,
                        minFreeBytes: 0,
                        availableBytes: nil
                    )
                ),
                fetcher: ScopedFetcherAdapter(scopedFetcher),
                observer: NoOpTransferObserver(),
                cancel: CancelToken()
            )
            throw TestFailure("expected ByteFetcher to block redirect to evil.example")
        } catch let err as TransferError {
            try expect("\(err)".contains("evil.example") || "\(err)".contains("Blocked"), "unexpected error: \(err)")
        }
    }

    private static func testStageTArchiveAndChunkTransfer(baseUrl: String, serveRoot: URL, workDir: URL) async throws {
        // (a) ArchiveJob downloading and extracting a real .tar.xz with stripComponents=1 via URLSessionByteFetcher
        let tarStage = workDir.appendingPathComponent("t-tar-src", isDirectory: true)
        let gameRoot = tarStage.appendingPathComponent("outer-pkg/bin", isDirectory: true)
        try FileManager.default.createDirectory(at: gameRoot, withIntermediateDirectories: true)
        let exeData = Data("MZ-MACOS-STAGE-T".utf8)
        let exeSrc = gameRoot.appendingPathComponent("game.exe")
        try exeData.write(to: exeSrc)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: exeSrc.path)

        let tarArchive = serveRoot.appendingPathComponent("files/stage-t-game.tar.xz")
        _ = try runProcess("/usr/bin/tar", [
            "--format", "ustar",
            "-cJf", tarArchive.path,
            "-C", tarStage.path,
            "outer-pkg",
        ])
        let archiveBytes = try Data(contentsOf: tarArchive)
        let archiveSha = SHA256.hash(data: archiveBytes).map { String(format: "%02x", $0) }.joined()

        let fetcher = URLSessionByteFetcher()
        defer { fetcher.close() }
        let observer = NoOpTransferObserver()
        let archiveDest = workDir.appendingPathComponent("t-archive-out", isDirectory: true)
        let archivePart = workDir.appendingPathComponent("t-archive.part")
        let archiveSummary = try runArchiveJob(
            spec: ArchiveJobSpec(
                opId: "macos-stage-t-archive",
                sources: [TransferSource(id: "local", baseUrl: baseUrl, urlQuery: "", headers: [], weight: 10)],
                urlPath: "/files/stage-t-game.tar.xz",
                partPath: archivePart.path,
                destDir: archiveDest.path,
                expectedSize: UInt64(archiveBytes.count),
                maxDownloadBytes: UInt64(archiveBytes.count),
                digest: PieceCheck(algorithm: .sha256, expectedHex: archiveSha, seed: 0),
                format: .tarXz,
                stripComponents: 1,
                maxFiles: 16,
                maxExtractedBytes: 1_048_576,
                allowSymlinks: false,
                limits: TransferLimits(
                    maxConcurrency: 1,
                    maxAttempts: 2,
                    baseBackoffMs: 0,
                    maxBackoffMs: 0,
                    maxBytesPerSec: 0,
                    minFreeBytes: 0,
                    availableBytes: nil
                )
            ),
            fetcher: fetcher,
            observer: observer,
            cancel: CancelToken()
        )
        try expect(archiveSummary.files == 1, "expected 1 extracted file, got \(archiveSummary.files)")
        try expect(try Data(contentsOf: archiveDest.appendingPathComponent("bin/game.exe")) == exeData, "ArchiveJob extracted bytes mismatch")

        // (b) 4-worker TransferSession downloading 16 chunks concurrently over HTTP
        let chunkDir = serveRoot.appendingPathComponent("chunks", isDirectory: true)
        try FileManager.default.createDirectory(at: chunkDir, withIntermediateDirectories: true)
        let fullPayload = Data((0..<(64 * 1024)).map { UInt8(($0 &* 23 &+ 5) & 0xff) })
        let chunkSize = 4096
        var pieces: [PieceSpec] = []
        var offset = 0
        var idx = 0
        while offset < fullPayload.count {
            let end = min(offset + chunkSize, fullPayload.count)
            let slice = fullPayload.subdata(in: offset..<end)
            let chunkName = "c\(idx).bin"
            try slice.write(to: chunkDir.appendingPathComponent(chunkName))
            let sha1 = Insecure.SHA1.hash(data: slice).map { String(format: "%02x", $0) }.joined()
            pieces.append(
                PieceSpec(
                    urlPath: "/chunks/\(chunkName)",
                    range: nil,
                    fileOffset: UInt64(offset),
                    wireLen: UInt32(slice.count),
                    plainLen: UInt32(slice.count),
                    decrypt: .none,
                    container: .raw,
                    checks: [PieceCheck(algorithm: .sha1, expectedHex: sha1, seed: 0)]
                )
            )
            offset = end
            idx += 1
        }
        let wholeSha1 = Insecure.SHA1.hash(data: fullPayload).map { String(format: "%02x", $0) }.joined()
        let chunkDest = workDir.appendingPathComponent("t-chunks-dest", isDirectory: true)
        let chunkState = workDir.appendingPathComponent("t-chunks-state", isDirectory: true)
        let session = try TransferSession(
            spec: TransferJobSpec(
                opId: "macos-stage-t-chunks",
                destDir: chunkDest.path,
                stateDir: chunkState.path,
                sources: [TransferSource(id: "local", baseUrl: baseUrl, urlQuery: "", headers: [], weight: 10)],
                files: [
                    FileItemSpec(
                        relPath: "Game/content.pak",
                        size: UInt64(fullPayload.count),
                        wholeCheck: PieceCheck(algorithm: .sha1, expectedHex: wholeSha1, seed: 0),
                        executable: false,
                        pieces: pieces
                    ),
                ],
                limits: TransferLimits(
                    maxConcurrency: 4,
                    maxAttempts: 2,
                    baseBackoffMs: 0,
                    maxBackoffMs: 0,
                    maxBytesPerSec: 0,
                    minFreeBytes: 0,
                    availableBytes: nil
                )
            ),
            cancel: CancelToken()
        )
        let workerErrors = WorkerErrorBox()
        DispatchQueue.concurrentPerform(iterations: 4) { _ in
            do {
                try session.runWorker(fetcher: fetcher, observer: NoOpTransferObserver())
            } catch {
                workerErrors.record(error)
            }
        }
        if let err = workerErrors.firstError() {
            throw err
        }
        let chunkSummary = try session.finish()
        try expect(chunkSummary.files == 1 && chunkSummary.piecesDownloaded == UInt64(pieces.count), "unexpected chunk summary: \(chunkSummary)")
        try expect(try Data(contentsOf: chunkDest.appendingPathComponent("Game/content.pak")) == fullPayload, "chunked output mismatch")

        // (c) Cooperative CancelToken aborts a stalled fetch in <2s without calling cancelActive()
        let stallCancel = CancelToken()
        let stallPart = workDir.appendingPathComponent("t-stall.part")
        let stallStart = Date()
        DispatchQueue.global().asyncAfter(deadline: .now() + .milliseconds(150)) {
            stallCancel.cancel()
        }
        do {
            _ = try downloadFile(
                spec: FileDownloadSpec(
                    sources: [TransferSource(id: "local", baseUrl: baseUrl, urlQuery: "", headers: [], weight: 10)],
                    urlPath: "/stall",
                    partPath: stallPart.path,
                    expectedSize: 4096,
                    maxDownloadBytes: 4096,
                    limits: TransferLimits(
                        maxConcurrency: 1,
                        maxAttempts: 1,
                        baseBackoffMs: 0,
                        maxBackoffMs: 0,
                        maxBytesPerSec: 0,
                        minFreeBytes: 0,
                        availableBytes: nil
                    )
                ),
                fetcher: fetcher,
                observer: observer,
                cancel: stallCancel
            )
            throw TestFailure("expected Cancelled on stalled download")
        } catch TransferError.Cancelled {
            let elapsed = Date().timeIntervalSince(stallStart)
            try expect(elapsed < 2.0, "CancelToken-only cancellation took too long: \(elapsed)s")
        }

        // (d) Redirect validation: loopback redirect succeeds, non-loopback HTTP redirect is blocked
        let redirOkPart = workDir.appendingPathComponent("t-redir-ok.part")
        _ = try downloadFile(
            spec: FileDownloadSpec(
                sources: [TransferSource(id: "local", baseUrl: baseUrl, urlQuery: "", headers: [], weight: 10)],
                urlPath: "/redirect-local/files/stage-t-game.tar.xz",
                partPath: redirOkPart.path,
                expectedSize: UInt64(archiveBytes.count),
                maxDownloadBytes: UInt64(archiveBytes.count),
                limits: TransferLimits(
                    maxConcurrency: 1,
                    maxAttempts: 1,
                    baseBackoffMs: 0,
                    maxBackoffMs: 0,
                    maxBytesPerSec: 0,
                    minFreeBytes: 0,
                    availableBytes: nil
                )
            ),
            fetcher: fetcher,
            observer: observer,
            cancel: CancelToken()
        )
        try expect(try Data(contentsOf: redirOkPart) == archiveBytes, "valid loopback redirect mismatch")

        let redirBadPart = workDir.appendingPathComponent("t-redir-bad.part")
        do {
            _ = try downloadFile(
                spec: FileDownloadSpec(
                    sources: [TransferSource(id: "local", baseUrl: baseUrl, urlQuery: "", headers: [], weight: 10)],
                    urlPath: "/redirect-to-http",
                    partPath: redirBadPart.path,
                    expectedSize: 16,
                    maxDownloadBytes: 16,
                    limits: TransferLimits(
                        maxConcurrency: 1,
                        maxAttempts: 1,
                        baseBackoffMs: 0,
                        maxBackoffMs: 0,
                        maxBytesPerSec: 0,
                        minFreeBytes: 0,
                        availableBytes: nil
                    )
                ),
                fetcher: fetcher,
                observer: observer,
                cancel: CancelToken()
            )
            throw TestFailure("expected InvalidSpec for non-loopback HTTP redirect")
        } catch TransferError.InvalidSpec {
            // Expected: redirect to http://evil.example is blocked
        }
    }

    private static func testDownloaderB31(baseUrl: String, serveRoot: URL, workDir: URL) async throws {
        let payload = Data((0..<8192).map { UInt8($0 & 0xff) })
        let filesDir = serveRoot.appendingPathComponent("dl", isDirectory: true)
        try FileManager.default.createDirectory(at: filesDir, withIntermediateDirectories: true)
        try payload.write(to: filesDir.appendingPathComponent("blob.bin"))

        let dlDir = workDir.appendingPathComponent("dl-test", isDirectory: true)
        try FileManager.default.createDirectory(at: dlDir, withIntermediateDirectories: true)
        let downloader = ResumableDownloader(attempts: 1)

        // (a) Valid 206 resume from half-written .part
        let partResume = dlDir.appendingPathComponent("resume.part")
        try payload.prefix(3000).write(to: partResume)
        try await downloader.download(
            urlString: "\(baseUrl)/dl/blob.bin",
            to: partResume,
            expectedSize: UInt64(payload.count)
        )
        try expect(try Data(contentsOf: partResume) == payload, "resumed bytes mismatch")

        // (b) Bad Content-Range on 206 rejected & deletes .part
        let partBad206 = dlDir.appendingPathComponent("bad206.part")
        try payload.prefix(1000).write(to: partBad206)
        do {
            try await downloader.download(
                urlString: "\(baseUrl)/bad-206/dl/blob.bin",
                to: partBad206,
                expectedSize: UInt64(payload.count)
            )
            throw TestFailure("expected invalidContentRange error")
        } catch DownloadError.invalidContentRange {
            try expect(!FileManager.default.fileExists(atPath: partBad206.path), "corrupt bad-206 .part must be deleted")
        }

        // (c) Unexpected 206 when offset == 0 rejected & deletes .part
        let partUnexp = dlDir.appendingPathComponent("unexp206.part")
        do {
            try await downloader.download(
                urlString: "\(baseUrl)/unexpected-206/dl/blob.bin",
                to: partUnexp,
                expectedSize: UInt64(payload.count)
            )
            throw TestFailure("expected unexpectedPartialContent error")
        } catch DownloadError.unexpectedPartialContent {
            try expect(!FileManager.default.fileExists(atPath: partUnexp.path), "unexpected-206 .part must be deleted")
        }

        // (d) Byte overflow exceeding expectedSize aborts & deletes .part
        let partOver = dlDir.appendingPathComponent("overflow.part")
        do {
            try await downloader.download(
                urlString: "\(baseUrl)/overflow/dl/blob.bin",
                to: partOver,
                expectedSize: UInt64(payload.count)
            )
            throw TestFailure("expected sizeOverflow error")
        } catch DownloadError.sizeOverflow {
            try expect(!FileManager.default.fileExists(atPath: partOver.path), "overflow .part must be deleted")
        }
    }

    private struct BuiltArchive {
        let sha256: String
        let size: UInt64
        let files: UInt64
        let bytes: UInt64
    }

    private static func buildMacRuntimeArchive(dest: URL, name: String, workDir: URL) throws -> BuiltArchive {
        let stage = workDir.appendingPathComponent("stage-\(name)", isDirectory: true)
        try? FileManager.default.removeItem(at: stage)
        let fm = FileManager.default
        let payload: [(String, Data, Int)] = [
            ("lib/wine/aarch64-unix/wine", Data("macho-wine-loader-\(name)".utf8), 0o755),
            ("bin/wineserver", Data("macho-wineserver-\(name)".utf8), 0o755),
            ("lib/libvulkan_kosmickrisp.1.dylib", Data("kk-dylib".utf8), 0o644),
            ("share/vulkan/icd.d/kosmickrisp_icd.json", Data("{\"file_format_version\":\"1.0.0\"}".utf8), 0o644),
        ]
        var totalBytes: UInt64 = 0
        for (rel, data, perms) in payload {
            let fileUrl = stage.appendingPathComponent(rel)
            try fm.createDirectory(at: fileUrl.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: fileUrl)
            try fm.setAttributes([.posixPermissions: perms], ofItemAtPath: fileUrl.path)
            totalBytes += UInt64(data.count)
        }
        // Add legitimate relative macOS symlinks (excluded from files/bytes totals!)
        try fm.createDirectory(at: stage.appendingPathComponent("bin"), withIntermediateDirectories: true)
        try fm.createSymbolicLink(
            atPath: stage.appendingPathComponent("bin/wine").path,
            withDestinationPath: "../lib/wine/aarch64-unix/wine"
        )
        try fm.createSymbolicLink(
            atPath: stage.appendingPathComponent("lib/libvulkan_kosmickrisp.dylib").path,
            withDestinationPath: "libvulkan_kosmickrisp.1.dylib"
        )

        let manifestJson = """
        {
          "target": "macos-arm64-darwin",
          "name": "\(name)",
          "abi": "arm64",
          "minOs": "27.0",
          "wine": { "version": "12.0", "commit": "deadbeef", "tag": "wine-12.0", "archs": ["aarch64"] },
          "fex": { "version": "2603", "commit": "fex123", "configDir": "share/fex-emu" },
          "kosmickrisp": { "commit": "kk123", "vulkanDriver": "lib/libvulkan_kosmickrisp.dylib", "icd": "share/vulkan/icd.d/kosmickrisp_icd.json" },
          "dxmt": { "version": "0.73", "dir": "lib/dxmt", "dlls": ["d3d11.dll"] },
          "mullion": { "version": "0.4.0", "dir": "lib/mullion", "dlls": ["d3d12.dll"] },
          "loader": "bin/wine",
          "server": "bin/wineserver",
          "libraryPath": ["lib", "lib/wine/aarch64-unix"],
          "files": \(payload.count),
          "bytes": \(totalBytes)
        }
        """
        try Data(manifestJson.utf8).write(to: stage.appendingPathComponent("amphora-runtime.json"))

        try fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
        _ = try runProcess("/usr/bin/tar", [
            "--format", "ustar",
            "-cJf", dest.path,
            "-C", stage.path,
            "amphora-runtime.json", "bin", "lib", "share",
        ])

        let archiveData = try Data(contentsOf: dest)
        let digest = SHA256.hash(data: archiveData).map { String(format: "%02x", $0) }.joined()
        return BuiltArchive(
            sha256: digest,
            size: UInt64(archiveData.count),
            files: UInt64(payload.count),
            bytes: totalBytes
        )
    }

    private static func serveSignedMacChannel(
        serveRoot: URL,
        privKey: Curve25519.Signing.PrivateKey,
        target: String,
        manifestTargetOverride: String? = nil,
        id: String,
        channelSeq: UInt32,
        updatedAt: String,
        expiresAt: String,
        runtimeName: String,
        meta: BuiltArchive,
        notes: String? = nil
    ) throws {
        let bodyTarget = manifestTargetOverride ?? target
        let notesJson = notes.map { ", \"notes\": \"\($0)\"" } ?? ""
        let bodyString = """
        {
          "target": "\(bodyTarget)",
          "protocol": 1,
          "id": "\(id)",
          "channelSeq": \(channelSeq),
          "updatedAt": "\(updatedAt)",
          "runtime": {
            "name": "\(runtimeName)",
            "url": "https://github.com/amphora-build/amphora-engine/releases/download/\(runtimeName)/\(runtimeName).tar.xz",
            "sha256": "\(meta.sha256)",
            "size": \(meta.size),
            "files": \(meta.files),
            "bytes": \(meta.bytes)
          },
          "components": ["wine", "fex", "kosmickrisp"]\(notesJson)
        }
        """
        let bodyData = Data(bodyString.utf8)
        let sha = SHA256.hash(data: bodyData).map { String(format: "%02x", $0) }.joined()
        let canonical = "amphora-channel-v1\nruntime\n\(target)\np1\n\(sha)\n\(bodyData.count)\n\(updatedAt)\n\(expiresAt)"
        let sig = try privKey.signature(for: Data(canonical.utf8)).map { String(format: "%02x", $0) }.joined()
        let metaString = """
        {
          "target": "\(target)",
          "protocol": 1,
          "id": "\(id)",
          "sha256": "\(sha)",
          "size": \(bodyData.count),
          "updatedAt": "\(updatedAt)",
          "expiresAt": "\(expiresAt)",
          "signature": "\(sig)",
          "keyId": "\(testKeyId)"
        }
        """

        let channelDir = serveRoot.appendingPathComponent("v1/runtime/\(target)", isDirectory: true)
        try FileManager.default.createDirectory(at: channelDir, withIntermediateDirectories: true)
        try bodyData.write(to: channelDir.appendingPathComponent("p1.json"))
        try Data(metaString.utf8).write(to: channelDir.appendingPathComponent("p1.meta.json"))
    }

    private static func buildSignedFixesMeta(
        privKey: Curve25519.Signing.PrivateKey,
        bodyData: Data,
        channelSeq: UInt32,
        updatedAt: String,
        expiresAt: String
    ) throws -> Data {
        let sha = SHA256.hash(data: bodyData).map { String(format: "%02x", $0) }.joined()
        let canonical = "amphora-channel-v1\nfixes\nall\nv1\n\(sha)\n\(bodyData.count)\n\(updatedAt)\n\(expiresAt)"
        let sig = try privKey.signature(for: Data(canonical.utf8)).map { String(format: "%02x", $0) }.joined()
        let metaString = """
        {
          "kind": "fixes",
          "target": "all",
          "slot": "v1",
          "channelSeq": \(channelSeq),
          "sha256": "\(sha)",
          "size": \(bodyData.count),
          "updatedAt": "\(updatedAt)",
          "expiresAt": "\(expiresAt)",
          "signature": "\(sig)",
          "keyId": "\(testKeyId)"
        }
        """
        return Data(metaString.utf8)
    }

    private static func serveSignedFixesChannel(
        serveRoot: URL,
        privKey: Curve25519.Signing.PrivateKey,
        bodyString: String,
        channelSeq: UInt32,
        updatedAt: String,
        expiresAt: String
    ) throws {
        let bodyData = Data(bodyString.utf8)
        let metaData = try buildSignedFixesMeta(
            privKey: privKey,
            bodyData: bodyData,
            channelSeq: channelSeq,
            updatedAt: updatedAt,
            expiresAt: expiresAt
        )
        let fixesDir = serveRoot.appendingPathComponent("v1/fixes", isDirectory: true)
        try FileManager.default.createDirectory(at: fixesDir, withIntermediateDirectories: true)
        try? FileManager.default.removeItem(at: fixesDir.appendingPathComponent("v1.meta.json.next"))
        try bodyData.write(to: fixesDir.appendingPathComponent("v1.json"))
        try metaData.write(to: fixesDir.appendingPathComponent("v1.meta.json"))
    }

    private static func serveSignedFixesChannelWith409Retry(
        serveRoot: URL,
        privKey: Curve25519.Signing.PrivateKey,
        staleBodyString: String,
        staleSeq: UInt32,
        staleUpdatedAt: String,
        freshBodyString: String,
        freshSeq: UInt32,
        freshUpdatedAt: String,
        expiresAt: String
    ) throws {
        let staleData = Data(staleBodyString.utf8)
        let freshData = Data(freshBodyString.utf8)
        let staleMeta = try buildSignedFixesMeta(
            privKey: privKey,
            bodyData: staleData,
            channelSeq: staleSeq,
            updatedAt: staleUpdatedAt,
            expiresAt: expiresAt
        )
        let freshMeta = try buildSignedFixesMeta(
            privKey: privKey,
            bodyData: freshData,
            channelSeq: freshSeq,
            updatedAt: freshUpdatedAt,
            expiresAt: expiresAt
        )
        let fixesDir = serveRoot.appendingPathComponent("v1/fixes", isDirectory: true)
        try FileManager.default.createDirectory(at: fixesDir, withIntermediateDirectories: true)
        try freshData.write(to: fixesDir.appendingPathComponent("v1.json"))
        try staleMeta.write(to: fixesDir.appendingPathComponent("v1.meta.json"))
        try freshMeta.write(to: fixesDir.appendingPathComponent("v1.meta.json.next"))
    }

    @discardableResult
    private static func runProcess(_ executable: String, _ arguments: [String]) throws -> String {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: executable)
        proc.arguments = arguments
        let stdout = Pipe()
        let stderr = Pipe()
        proc.standardOutput = stdout
        proc.standardError = stderr
        try proc.run()
        proc.waitUntilExit()
        let outStr = String(data: stdout.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
        let errStr = String(data: stderr.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
        if proc.terminationStatus != 0 {
            throw TestFailure("process \(executable) exited \(proc.terminationStatus): \(errStr)\n\(outStr)")
        }
        return outStr
    }

    private static func hexToData(_ hex: String) -> Data {
        var bytes: [UInt8] = []
        var idx = hex.startIndex
        while idx < hex.endIndex {
            let next = hex.index(idx, offsetBy: 2)
            bytes.append(UInt8(hex[idx..<next], radix: 16)!)
            idx = next
        }
        return Data(bytes)
    }

    private static func expect(_ cond: Bool, _ message: String) throws {
        if !cond { throw TestFailure(message) }
    }
}

private struct TestFailure: Error, CustomStringConvertible {
    let description: String
    init(_ description: String) { self.description = description }
}

private actor BusyFlag {
    private var value = false
    func get() -> Bool { value }
    func set(_ v: Bool) { value = v }
}

private final class ClockBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Int64
    init(_ v: Int64) { self.value = v }
    func get() -> Int64 { lock.withLock { value } }
    func set(_ v: Int64) { lock.withLock { value = v } }
}

private final class HookBox: @unchecked Sendable {
    private let lock = NSLock()
    private var action: (@Sendable () async -> Void)?
    func set(_ fn: @escaping @Sendable () async -> Void) { lock.withLock { action = fn } }
    func runIfSet() async {
        let fn: (@Sendable () async -> Void)? = lock.withLock {
            let cur = action
            action = nil
            return cur
        }
        if let fn { await fn() }
    }
}

private final class NoOpTransferObserver: TransferObserver, @unchecked Sendable {
    func onProgress(progress: TransferProgress) {}
    func onSourceAuthExpired(sourceId: String) -> TransferSource? { nil }
}

private final class WorkerErrorBox: @unchecked Sendable {
    private let lock = NSLock()
    private var err: Error?
    func record(_ error: Error) {
        lock.withLock {
            if err == nil { err = error }
        }
    }
    func firstError() -> Error? { lock.withLock { err } }
}
