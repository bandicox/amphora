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
            guard args.count >= 4 else {
                fputs("Usage: amphora-kit-tests <base-url> <serve-root> <work-dir> <cli-bin>\n", stderr)
                Foundation.exit(2)
            }
            let baseUrl = args[0]
            let serveRoot = URL(fileURLWithPath: args[1], isDirectory: true)
            let workDir = URL(fileURLWithPath: args[2], isDirectory: true)
            let cliBin = args[3]

            try await runAll(baseUrl: baseUrl, serveRoot: serveRoot, workDir: workDir, cliBin: cliBin)
            print("ALL AmphoraKit macOS S1 E2E tests PASSED (11/11)")
        } catch {
            fputs("AmphoraKitTests FAILED: \(error)\n", stderr)
            Foundation.exit(1)
        }
    }

    private static func runAll(baseUrl: String, serveRoot: URL, workDir: URL, cliBin: String) async throws {
        let privKey = try Curve25519.Signing.PrivateKey(rawRepresentation: hexToData(testSeedHex))
        let pubKey = TrustedPublicKey(keyId: testKeyId, publicKey: privKey.publicKey.rawRepresentation)

        // 1. ResumableDownloader B3.1 tests
        try await testDownloaderB31(baseUrl: baseUrl, serveRoot: serveRoot, workDir: workDir)
        print("[PASS] 1/9 ResumableDownloader B3.1 (206 resume, bad Content-Range, unexpected 206, overflow)")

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

        let bundledRecipe = MacRecipe(
            id: "2026.12-mac-r29",
            channelSeq: 29,
            channelBaseUrl: baseUrl,
            runtime: MacRuntimeArtifact(
                name: rt29Name,
                url: "\(baseUrl)/files/\(rt29Name).tar.xz",
                sha256: rt29Meta.sha256,
                size: rt29Meta.size,
                files: rt29Meta.files,
                bytes: rt29Meta.bytes
            ),
            components: ["wine", "fex", "kosmickrisp", "dxmt", "mullion"]
        )

        let busyState = BusyFlag()
        let clockState = ClockBox(nowMs)
        let raceHook = HookBox()

        let manager = MacRuntimeManager(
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
        print("[PASS] 2/9 Startup recover() sweeps .staging-* and .trash-* leftovers")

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
        print("[PASS] 3/9 Fresh HTTP install preserves macOS relative symlinks and verify() counts payload files only")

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
        print("[PASS] 4/9 Signed OTA v29 -> v30 upgrade, sessionBusy guard, N-1 retention")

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
        print("[PASS] 5/9 Cached-manifest race commits exact staged r31 and surfaces r32 immediately")

        // 6. Offline survival past expiresAt + expired remote rejection
        let futureMs: Int64 = 1_830_000_000_000 // year 2027-12 (well past defaultExpiresAt)
        clockState.set(futureMs)
        let restarted = MacRuntimeManager(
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
        print("[PASS] 6/9 Active channel survives offline past expiresAt; expired remote manifest rejected")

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
        print("[PASS] 7/9 Cross-target android manifest rejected on macOS channel (\(ctCode))")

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
        print("[PASS] 8/9 Offline N-1 rollback restores bundled r29 and reclaims r31")

        // 9. Compiled amphora-cli binary E2E check (`status` & `verify`)
        let recipeFile = workDir.appendingPathComponent("recipe.json")
        try JSONEncoder().encode(bundledRecipe).write(to: recipeFile)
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
        print("[PASS] 9/11 amphora-cli status, verify & uninstall pass end-to-end")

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
        let freshMgr = MacRuntimeManager(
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
        print("[PASS] 10/11 H3 fresh-install direct OTA upgrade refuses rollback safely without deleting active runtime")

        // 11. Cross-repo golden Ed25519 signature vectors (asserted identically across Py, TS, Rust, Kotlin, Swift)
        let goldenPk = hexToData("fafec48f84e32f7bb99ca13cfc136b7faa6b0543977d7752820e58246dffcd74")
        let androidMsg = Data("amphora-channel-v1\nruntime\nandroid-arm64-bionic\np1\n\(String(repeating: "12", count: 32))\n789\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z".utf8)
        let androidSig = hexToData("8124a3df6924cf0c97847b9cb3b7a145887f0f89d893b375cdf78ccb3c115c6082d91f8acca69087a17bd66553a67ef50a2a1c6d63d9916df4ee65fbf0094a00")
        try expect(verifyEd25519(publicKey: goldenPk, message: androidMsg, signature: androidSig), "android golden vector failed")
        let macosMsg = Data("amphora-channel-v1\nruntime\nmacos-arm64-darwin\np1\n\(String(repeating: "34", count: 32))\n1024\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z".utf8)
        let macosSig = hexToData("544013d4e5cd9be7ec52fb93f55c75aec1cc17f3b6bb7089b886fbad6dd9f07a98135ef9ea67ebeddba394040e125a5f9a38a15ff6ac45376c34b6beb016f800")
        try expect(verifyEd25519(publicKey: goldenPk, message: macosMsg, signature: macosSig), "macos golden vector failed")
        print("[PASS] 11/11 Cross-repo golden amphora-channel-v1 Ed25519 vectors verified")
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
