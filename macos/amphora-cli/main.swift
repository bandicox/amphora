import AmphoraKit
import Foundation

/// Minimal permanent macOS CLI harness consuming `AmphoraKit` (D19, D20).
@main
struct AmphoraCli {
    static func main() async {
        do {
            try await run(args: Array(CommandLine.arguments.dropFirst()))
        } catch {
            fputs("amphora-cli error: \(error.localizedDescription)\n", stderr)
            Foundation.exit(1)
        }
    }

    private static func usage() -> String {
        """
        Usage: amphora-cli <command> --recipe <recipe.json> --data-dir <dir> [--sideload-dir <dir>] [--channel-url <url>]

        Runtime commands:
          status     Inspect active runtime status without mutating staging files
          check      Check signed runtime channel for updates (--force to bypass 6h TTL)
          install    Install active runtime (sideload or resumable HTTP download)
          update     Apply cached verified OTA update (transactional, retains N-1)
          rollback   Roll back from channel override to bundled runtime offline
          verify     Verify installed runtime files and total bytes on disk
          uninstall  Remove installed runtimes and partial downloads

        Settings & fixes commands:
          settings list
          settings get <id> [--game-id <id> --exe-name <name> --exe-sha256 <sha> --steam-app-id <id>]
          settings set <id> <value> [--game-id <id> --exe-name <name> --exe-sha256 <sha> --steam-app-id <id>]
          settings reset <id> [--game-id <id> --exe-name <name> --exe-sha256 <sha> --steam-app-id <id>]
          settings resolve [--game-id <id> --exe-name <name> --exe-sha256 <sha> --steam-app-id <id>]
          fixes sync [--force]
          fixes match --game-id <id> [--exe-name <name> --exe-sha256 <sha> --steam-app-id <id>]

        Sandboxed Wasm plugin commands:
          plugin list --data-dir <dir>
          plugin install --data-dir <dir> --manifest <manifest.json> --sig <hex|file> --wasm <plugin.wasm> [--trust-key <hex>]
          plugin install-bundle --data-dir <dir> --bundle <plugin.apkg> [--trust-key <hex>]
          plugin remove --data-dir <dir> <plugin-id>
          plugin status --data-dir <dir> <plugin-id> [--locale <tag>]
          plugin games --data-dir <dir> <plugin-id> [--locale <tag>] [--page-token <tok>] [--page-size <n>]
          plugin feed --data-dir <dir> <plugin-id> <feed-id> [--locale <tag>] [--page-token <tok>] [--page-size <n>]
          plugin search --data-dir <dir> <plugin-id> <query> [--locale <tag>] [--page-token <tok>] [--page-size <n>]
          plugin detail --data-dir <dir> <plugin-id> <source-game-id> [--locale <tag>] [--record-transcript <path>]
          plugin install-game --data-dir <dir> <plugin-id> <source-game-id> --game-dir <dir> [--part-dir <dir>] [--variant <id>] [--op-id <id>] [--concurrency <n>] [--locale <tag>] [--record-transcript <path>]
          plugin prepare-launch --data-dir <dir> <plugin-id> <source-game-id> --game-dir <dir> --exe <rel-path> [--runtime-dir <dir>] [--variant <id>] [--locale <tag>]
          plugin replay --wasm <plugin.wasm> --transcript <transcript.json>
        """
    }

    private static func run(args: [String]) async throws {
        guard let command = args.first, command != "-h", command != "--help" else {
            print(usage())
            return
        }

        var recipePath: String?
        var dataDirPath: String?
        var sideloadPath: String?
        var channelUrlOverride: String?
        var force = false
        var gameId: String?
        var exeName = ""
        var exeSha256 = ""
        var steamAppId: UInt64?
        var manifestPath: String?
        var bundlePath: String?
        var sigHex: String?
        var wasmPath: String?
        var transcriptPath: String?
        var recordTranscriptPath: String?
        var trustKeys: [String] = []
        var localeTag = "en-US"
        var pageToken: String?
        var pageSize: UInt32 = 25
        var gameDirPath: String?
        var partDirPath: String?
        var runtimeDirPath: String?
        var exeRelPath: String?
        var variantId = ""
        var opIdOverride: String?
        var apiBaseOverride: String?
        var allowLoopback = false
        var concurrency: UInt32 = 12
        var positionals: [String] = []

        var i = 1
        var afterDoubleDash = false
        func requireValue(_ flag: String) throws -> String {
            i += 1
            guard i < args.count else {
                throw CliError("Missing value for \(flag)")
            }
            return args[i]
        }

        while i < args.count {
            let arg = args[i]
            if afterDoubleDash {
                positionals.append(arg)
                i += 1
                continue
            }
            if arg == "--" {
                afterDoubleDash = true
                i += 1
                continue
            }
            switch arg {
            case "--recipe":
                recipePath = try requireValue("--recipe")
            case "--data-dir":
                dataDirPath = try requireValue("--data-dir")
            case "--sideload-dir":
                sideloadPath = try requireValue("--sideload-dir")
            case "--channel-url":
                channelUrlOverride = try requireValue("--channel-url")
            case "--force":
                force = true
            case "--game-id":
                gameId = try requireValue("--game-id")
            case "--exe-name":
                exeName = try requireValue("--exe-name")
            case "--exe-sha256":
                exeSha256 = try requireValue("--exe-sha256")
            case "--steam-app-id":
                let raw = try requireValue("--steam-app-id")
                guard let parsed = UInt64(raw) else {
                    throw CliError("Invalid --steam-app-id: \(raw)")
                }
                steamAppId = parsed
            case "--manifest":
                manifestPath = try requireValue("--manifest")
            case "--bundle":
                bundlePath = try requireValue("--bundle")
            case "--sig":
                sigHex = try requireValue("--sig")
            case "--wasm":
                wasmPath = try requireValue("--wasm")
            case "--runtime-dir":
                runtimeDirPath = try requireValue("--runtime-dir")
            case "--exe":
                exeRelPath = try requireValue("--exe")
            case "--transcript":
                transcriptPath = try requireValue("--transcript")
            case "--record-transcript":
                recordTranscriptPath = try requireValue("--record-transcript")
            case "--trust-key":
                trustKeys.append(try requireValue("--trust-key"))
            case "--locale":
                localeTag = try requireValue("--locale")
            case "--page-token":
                pageToken = try requireValue("--page-token")
            case "--page-size":
                let raw = try requireValue("--page-size")
                guard let parsed = UInt32(raw), parsed > 0 else {
                    throw CliError("Invalid --page-size: \(raw)")
                }
                pageSize = parsed
            case "--game-dir":
                gameDirPath = try requireValue("--game-dir")
            case "--part-dir":
                partDirPath = try requireValue("--part-dir")
            case "--variant":
                variantId = try requireValue("--variant")
            case "--op-id":
                opIdOverride = try requireValue("--op-id")
            case "--api-base":
                apiBaseOverride = try requireValue("--api-base")
            case "--allow-loopback":
                allowLoopback = true
            case "--concurrency":
                let raw = try requireValue("--concurrency")
                guard let parsed = UInt32(raw), parsed > 0 else {
                    throw CliError("Invalid --concurrency: \(raw)")
                }
                concurrency = parsed
            default:
                // Allow unknown `--...` tokens only as the <value> of `settings set <id> <value>` (e.g. `wine.args`).
                if arg.hasPrefix("--") && !(command == "settings" && positionals.count == 2 && positionals.first == "set") {
                    throw CliError("Unknown argument: \(arg)")
                }
                positionals.append(arg)
            }
            i += 1
        }

        if command == "plugin" {
            try runPluginCommand(
                positionals: positionals,
                dataDirPath: dataDirPath,
                manifestPath: manifestPath,
                bundlePath: bundlePath,
                sigHex: sigHex,
                wasmPath: wasmPath,
                transcriptPath: transcriptPath,
                recordTranscriptPath: recordTranscriptPath,
                trustKeys: trustKeys,
                localeTag: localeTag,
                pageToken: pageToken,
                pageSize: pageSize,
                gameDirPath: gameDirPath,
                partDirPath: partDirPath,
                runtimeDirPath: runtimeDirPath,
                exeRelPath: exeRelPath,
                variantId: variantId,
                opIdOverride: opIdOverride,
                apiBaseOverride: apiBaseOverride,
                allowLoopback: allowLoopback,
                concurrency: concurrency
            )
            return
        }

        guard let recipePath, let dataDirPath else {
            throw CliError("Missing required --recipe or --data-dir\n\(usage())")
        }

        let recipeData = try Data(contentsOf: URL(fileURLWithPath: recipePath))
        var recipe = try Recipe.parse(data: recipeData)
        if let channelUrlOverride {
            recipe.shaderCacheUrl = channelUrlOverride
        }

        let paths = MacHostPaths(
            root: URL(fileURLWithPath: dataDirPath, isDirectory: true),
            sideload: sideloadPath.map { URL(fileURLWithPath: $0, isDirectory: true) }
        )
        let manager = try MacRuntimeManager(bundledRecipe: recipe, paths: paths)

        if command == "settings" || command == "fixes" {
            let snap = await manager.inspectState()
            let settingsMgr = try MacSettingsManager(bundledRecipe: recipe, paths: paths)
            await settingsMgr.setActiveComponents(snap.activeRecipe.components)
            _ = await settingsMgr.loadCachedFixesSnapshot()
            let game = gameId.map {
                GameIdentity(gameId: $0, exeSha256: exeSha256, exeName: exeName, detectedAppId: steamAppId)
            }
            if command == "settings" {
                try await runSettingsCommand(positionals: positionals, game: game, manager: settingsMgr)
            } else {
                try await runFixesCommand(positionals: positionals, force: force, game: game, manager: settingsMgr)
            }
            return
        }

        // M5: read-only commands (`status`, `verify`) inspect without sweeping another process's staging/pending.
        let snap: MacRuntimeSnapshot
        if command == "status" || command == "verify" {
            snap = await manager.inspectState()
        } else {
            snap = try await manager.recover()
        }

        switch command {
        case "status":
            let src = snap.source == .channel ? "channel" : "bundled"
            let installedName = snap.installed?.manifest.name ?? "missing"
            let installedDir = snap.installed?.dir ?? "-"
            let updateId = snap.availableUpdate?.recipeId ?? "none"
            print("source=\(src) recipe=\(snap.activeRecipe.id) seq=\(snap.activeRecipe.channelSeq) installed=\(installedName) dir=\(installedDir) rollback=\(snap.canRollback) update=\(updateId)")

        case "check":
            switch await manager.checkForUpdates(force: force) {
            case let .available(u):
                print("available recipe=\(u.recipeId) seq=\(u.channelSeq) runtime=\(u.runtime.name)")
            case .upToDate:
                print("up-to-date")
            case let .failed(status):
                throw CliError("channel check failed: \(status)")
            }

        case "install":
            let installed = try await manager.install { progress in
                if progress.phase == .finalizing {
                    fputs("finalizing...\n", stderr)
                }
            }
            print("installed=\(installed.manifest.name) dir=\(installed.dir) files=\(installed.manifest.files)")

        case "update":
            switch await manager.applyUpdate() {
            case let .switched(recipeId, runtimeName):
                print("switched recipe=\(recipeId) runtime=\(runtimeName)")
            case let .busy(msg):
                throw CliError("busy: \(msg)")
            case let .unavailable(msg):
                throw CliError("unavailable: \(msg)")
            case let .failed(msg):
                throw CliError("failed: \(msg)")
            }

        case "rollback":
            switch await manager.rollback() {
            case let .switched(recipeId, runtimeName):
                print("rolled-back recipe=\(recipeId) runtime=\(runtimeName)")
            case let .busy(msg):
                throw CliError("busy: \(msg)")
            case let .unavailable(msg):
                throw CliError("unavailable: \(msg)")
            case let .failed(msg):
                throw CliError("failed: \(msg)")
            }

        case "verify":
            let report = await manager.verify()
            if report.ok {
                print("verify ok files=\(report.foundFiles) bytes=\(report.foundBytes)")
            } else {
                let reason = report.reason ?? "unknown"
                throw CliError(
                    "verify failed reason=\(reason) files=\(report.foundFiles)/\(report.expectedFiles) bytes=\(report.foundBytes)/\(report.expectedBytes)"
                )
            }

        case "uninstall":
            try await manager.uninstall()
            print("uninstalled")

        default:
            throw CliError("Unknown command: \(command)\n\(usage())")
        }
    }

    private static func runSettingsCommand(
        positionals: [String],
        game: GameIdentity?,
        manager: MacSettingsManager
    ) async throws {
        guard let sub = positionals.first else {
            throw CliError("Missing settings subcommand (list|get|set|reset|resolve)")
        }
        switch sub {
        case "list":
            let resolved = try await manager.resolveGlobal()
            for item in resolved.items {
                print("\(item.specId)\t\(availabilityLabel(item.availability))\t\(item.value)")
            }

        case "get":
            guard positionals.count >= 2 else { throw CliError("Usage: settings get <id>") }
            let id = positionals[1]
            let resolved: ResolvedSettings
            if let game {
                resolved = try await manager.resolveGame(game)
            } else {
                resolved = try await manager.resolveGlobal()
            }
            guard let item = resolved.items.first(where: { $0.specId == id }) else {
                throw CliError("Unknown setting: \(id)")
            }
            print("\(item.specId)=\(item.value) source=\(sourceLabel(item.source)) availability=\(availabilityLabel(item.availability))")

        case "set":
            guard positionals.count == 3 else { throw CliError("Usage: settings set <id> <value>") }
            let id = positionals[1]
            let value = positionals[2]
            let res: SettingsMutationResult
            if let game {
                res = try await manager.setGame(game, id: id, value: value)
            } else {
                res = try await manager.setGlobal(id: id, value: value)
            }
            if let err = res.error {
                throw CliError("\(err.code): \(err.detail)")
            }
            print("ok \(id)=\(value)")

        case "reset":
            guard positionals.count >= 2 else { throw CliError("Usage: settings reset <id>") }
            let id = positionals[1]
            let res: SettingsMutationResult
            if let game {
                res = try await manager.setGame(game, id: id, value: nil)
            } else {
                res = try await manager.setGlobal(id: id, value: nil)
            }
            if let err = res.error {
                throw CliError("\(err.code): \(err.detail)")
            }
            print("reset \(id)")

        case "resolve":
            let resolved: ResolvedSettings
            if let game {
                resolved = try await manager.resolveGame(game)
            } else {
                resolved = try await manager.resolveGlobal()
            }
            for item in resolved.items where item.modified {
                print("\(item.specId)=\(item.value) source=\(sourceLabel(item.source))")
            }

        default:
            throw CliError("Unknown settings subcommand: \(sub)")
        }
    }

    private static func runFixesCommand(
        positionals: [String],
        force: Bool,
        game: GameIdentity?,
        manager: MacSettingsManager
    ) async throws {
        guard let sub = positionals.first else {
            throw CliError("Missing fixes subcommand (sync|match)")
        }
        switch sub {
        case "sync":
            let outcome = await manager.syncFixes(force: force)
            switch outcome.status {
            case .updated, .upToDate, .ttlSkip, .notFound:
                let fixes = await manager.activeFixes()
                let src = await manager.hasOtaFixesSnapshot() ? "ota" : "bundled"
                print("status=\(outcome.statusCode) count=\(fixes.count) source=\(src)")
            default:
                throw CliError("fixes sync failed: \(outcome.statusCode)")
            }

        case "match":
            guard let game else { throw CliError("fixes match requires --game-id <id>") }
            let matched = try await manager.matchingFixes(for: game)
            print("count=\(matched.count)")
            for fix in matched {
                let kv = fix.values.keys.sorted().map { "\($0)=\(fix.values[$0] ?? "")" }.joined(separator: ",")
                print("source=\(fix.source) reason=\(fix.reason) values=\(kv)")
            }

        default:
            throw CliError("Unknown fixes subcommand: \(sub)")
        }
    }

    private static func runPluginCommand(
        positionals: [String],
        dataDirPath: String?,
        manifestPath: String?,
        bundlePath: String?,
        sigHex: String?,
        wasmPath: String?,
        transcriptPath: String?,
        recordTranscriptPath: String?,
        trustKeys: [String],
        localeTag: String,
        pageToken: String?,
        pageSize: UInt32,
        gameDirPath: String?,
        partDirPath: String?,
        runtimeDirPath: String?,
        exeRelPath: String?,
        variantId: String,
        opIdOverride: String?,
        apiBaseOverride: String?,
        allowLoopback: Bool,
        concurrency: UInt32
    ) throws {
        guard let sub = positionals.first else {
            throw CliError("Missing plugin subcommand (list|install|install-bundle|remove|status|games|feed|search|detail|install-game|prepare-launch|replay)")
        }
        switch sub {
        case "list":
            guard let dataDirPath else { throw CliError("plugin list requires --data-dir") }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let installed = try host.listInstalled()
            print("count=\(installed.count)")
            for p in installed {
                print("\(p.pluginId)\t\(p.version)\t\(p.displayName)\tdomains=\(p.allowedDomains.joined(separator: ","))")
            }

        case "install":
            guard let dataDirPath, let manifestPath, let sigHex, let wasmPath else {
                throw CliError("plugin install requires --data-dir, --manifest, --sig, and --wasm")
            }
            let manifestJson = try String(contentsOfFile: manifestPath, encoding: .utf8)
            let resolvedSig: String
            if FileManager.default.fileExists(atPath: sigHex) {
                resolvedSig = try String(contentsOfFile: sigHex, encoding: .utf8)
                    .trimmingCharacters(in: .whitespacesAndNewlines)
            } else {
                resolvedSig = sigHex.trimmingCharacters(in: .whitespacesAndNewlines)
            }
            let wasmBytes = try Data(contentsOf: URL(fileURLWithPath: wasmPath))
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let summary = try host.installPackage(
                manifestJson: manifestJson,
                signatureHex: resolvedSig,
                wasmBytes: wasmBytes,
                trustedPublicKeysHex: trustKeys
            )
            print("installed=\(summary.pluginId) version=\(summary.version) wasmBytes=\(summary.wasmSize)")

        case "install-bundle":
            guard let dataDirPath, let bundlePath else {
                throw CliError("plugin install-bundle requires --data-dir and --bundle")
            }
            let bundleBytes = try Data(contentsOf: URL(fileURLWithPath: bundlePath))
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let summary = try host.installPackageBundle(bundleZipBytes: bundleBytes, trustedPublicKeysHex: trustKeys)
            print("installed=\(summary.pluginId) version=\(summary.version) wasmBytes=\(summary.wasmSize)")

        case "prepare-launch":
            guard let dataDirPath, let gameDirPath, let exeRelPath, positionals.count >= 3 else {
                throw CliError("plugin prepare-launch requires --data-dir, --game-dir, --exe, <plugin-id>, and <source-game-id>")
            }
            let resolvedRtDir = runtimeDirPath ?? URL(fileURLWithPath: dataDirPath, isDirectory: true)
                .appendingPathComponent("plugin-runtimes/\(positionals[1])").path
            let gameCanon = URL(fileURLWithPath: gameDirPath, isDirectory: true).standardizedFileURL.path
            let rtCanon = URL(fileURLWithPath: resolvedRtDir, isDirectory: true).standardizedFileURL.path
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let session = try host.openSession(
                pluginId: positionals[1],
                locale: localeTag,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscriptPath != nil,
                vault: InMemoryPluginSecretVault()
            )
            let observer = CliTransferObserver()
            let t0 = DispatchTime.now().uptimeNanoseconds
            let plan = try session.prepareLaunch(
                req: WasmLaunchPrepareRequest(
                    opId: opIdOverride,
                    sourceGameId: positionals[2],
                    variantId: variantId,
                    buildToken: "",
                    exeRelPath: exeRelPath,
                    workingDirRel: nil,
                    gameDir: gameCanon,
                    gameDosDir: "Z:\(gameCanon.replacingOccurrences(of: "/", with: "\\"))",
                    runtimeDir: rtCanon,
                    runtimeDosDir: "Z:\(rtCanon.replacingOccurrences(of: "/", with: "\\"))",
                    locale: localeTag,
                    limits: TransferLimits(
                        maxConcurrency: 4,
                        maxAttempts: 4,
                        baseBackoffMs: 400,
                        maxBackoffMs: 5_000,
                        maxBytesPerSec: 0,
                        minFreeBytes: 0,
                        availableBytes: nil
                    )
                ),
                observer: observer,
                cancel: CancelToken()
            )
            let elapsedMs = (DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000
            if let plan {
                print("prepared exe=\(plan.executablePath) cwd=\(plan.workingDir) args=\(plan.args.count) env=\(plan.env.count) elapsedMs=\(elapsedMs)")
                for e in plan.env {
                    print("  env\t\(e.name)=\(e.redacted ? "<redacted>" : e.value)")
                }
            } else {
                print("prepared=direct elapsedMs=\(elapsedMs)")
            }
            try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)

        case "remove":
            guard let dataDirPath, positionals.count >= 2 else {
                throw CliError("plugin remove requires --data-dir and <plugin-id>")
            }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            try host.removePlugin(pluginId: positionals[1], vault: InMemoryPluginSecretVault())
            print("removed=\(positionals[1])")

        case "status":
            guard let dataDirPath, positionals.count >= 2 else {
                throw CliError("plugin status requires --data-dir and <plugin-id>")
            }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let session = try host.openSession(
                pluginId: positionals[1],
                locale: localeTag,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscriptPath != nil,
                vault: InMemoryPluginSecretVault()
            )
            let st = session.status()
            let feeds = st.feeds.map { "\($0.id):\($0.label)" }.joined(separator: ",")
            print("ready=\(st.ready) caps=\(st.capabilities) account=\(st.accountName ?? "-") feeds=\(feeds)")
            try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)

        case "games":
            guard let dataDirPath, positionals.count >= 2 else {
                throw CliError("plugin games requires --data-dir and <plugin-id>")
            }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let session = try host.openSession(
                pluginId: positionals[1],
                locale: localeTag,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscriptPath != nil,
                vault: InMemoryPluginSecretVault()
            )
            let page = try session.listGames(pageToken: pageToken, pageSize: pageSize, cancel: CancelToken())
            printCatalogPage(page)
            try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)

        case "feed":
            guard let dataDirPath, positionals.count >= 3 else {
                throw CliError("plugin feed requires --data-dir, <plugin-id>, and <feed-id>")
            }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let session = try host.openSession(
                pluginId: positionals[1],
                locale: localeTag,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscriptPath != nil,
                vault: InMemoryPluginSecretVault()
            )
            let page = try session.listFeedGames(
                feedId: positionals[2],
                pageToken: pageToken,
                pageSize: pageSize,
                cancel: CancelToken()
            )
            printCatalogPage(page)
            try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)

        case "search":
            guard let dataDirPath, positionals.count >= 3 else {
                throw CliError("plugin search requires --data-dir, <plugin-id>, and <query>")
            }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let session = try host.openSession(
                pluginId: positionals[1],
                locale: localeTag,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscriptPath != nil,
                vault: InMemoryPluginSecretVault()
            )
            let page = try session.searchGames(
                query: positionals[2],
                pageToken: pageToken,
                pageSize: pageSize,
                cancel: CancelToken()
            )
            printCatalogPage(page)
            try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)

        case "detail":
            guard let dataDirPath, positionals.count >= 3 else {
                throw CliError("plugin detail requires --data-dir, <plugin-id>, and <source-game-id>")
            }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let session = try host.openSession(
                pluginId: positionals[1],
                locale: localeTag,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscriptPath != nil,
                vault: InMemoryPluginSecretVault()
            )
            let t0 = DispatchTime.now().uptimeNanoseconds
            guard let g = try session.getGame(sourceGameId: positionals[2], cancel: CancelToken()) else {
                print("found=false")
                try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)
                return
            }
            let elapsedMs = (DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000
            let stats = session.stats()
            print("found=true id=\(g.sourceGameId) title=\(g.title) dev=\(g.developer ?? "-") size=\(g.sizeBytes) unsupported=\(g.unsupportedReason ?? "-") variants=\(g.variants.count) elapsedMs=\(elapsedMs) calls=\(stats.calls) fuel=\(stats.totalFuelUsed)")
            for v in g.variants {
                print("  variant\tid=\(v.id)\tdefault=\(v.isDefault)\tsize=\(v.sizeBytes)\tbuild=\(v.buildToken)\tlabel=\(v.label)")
            }
            try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)

        case "install-game":
            guard let dataDirPath, let gameDirPath, positionals.count >= 3 else {
                throw CliError("plugin install-game requires --data-dir, --game-dir, <plugin-id>, and <source-game-id>")
            }
            let resolvedPartDir = partDirPath ?? URL(fileURLWithPath: dataDirPath, isDirectory: true).appendingPathComponent("parts").path
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true), allowLoopbackTest: allowLoopback)
            defer { host.close() }
            let session = try host.openSession(
                pluginId: positionals[1],
                locale: localeTag,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscriptPath != nil,
                vault: InMemoryPluginSecretVault()
            )
            let observer = CliTransferObserver()
            let t0 = DispatchTime.now().uptimeNanoseconds
            let outcome: WasmInstallOutcome
            do {
                outcome = try session.installGame(
                    req: WasmInstallRequest(
                        opId: opIdOverride,
                        sourceGameId: positionals[2],
                        variantId: variantId,
                        gameDir: gameDirPath,
                        partDir: resolvedPartDir,
                        installedToken: nil,
                        verify: false,
                        allowMetered: true,
                        limits: TransferLimits(
                            maxConcurrency: concurrency,
                            maxAttempts: 8,
                            baseBackoffMs: 400,
                            maxBackoffMs: 8_000,
                            maxBytesPerSec: 0,
                            minFreeBytes: 0,
                            availableBytes: nil
                        )
                    ),
                    observer: observer,
                    cancel: CancelToken()
                )
            } catch {
                try? writeTranscriptIfRequested(session: session, path: recordTranscriptPath)
                throw error
            }
            let elapsedMs = (DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000
            let stats = session.stats()
            print("installed op=\(outcome.opId) game=\(outcome.sourceGameId) variant=\(outcome.variantId) build=\(outcome.buildToken) bytes=\(outcome.sizeBytes) targets=\(outcome.launchTargets.count) elapsedMs=\(elapsedMs) calls=\(stats.calls) fuel=\(stats.totalFuelUsed)")
            for t in outcome.launchTargets {
                print("  target\tprimary=\(t.primary)\texe=\(t.exeRelPath)\tcwd=\(t.workingDirRel ?? "-")\tlabel=\(t.label)")
            }
            try writeTranscriptIfRequested(session: session, path: recordTranscriptPath)

        case "replay":
            guard let wasmPath, let transcriptPath else {
                throw CliError("plugin replay requires --wasm and --transcript")
            }
            let wasmBytes = try Data(contentsOf: URL(fileURLWithPath: wasmPath))
            let transcriptJson = try String(contentsOfFile: transcriptPath, encoding: .utf8)
            let report = try replayPluginTranscript(
                wasmBytes: wasmBytes,
                transcriptJson: transcriptJson,
                maxMemoryBytes: 0,
                maxFuelPerCall: 0
            )
            print("replay ok turns=\(report.turns) fuel=\(report.totalFuelUsed) elapsedMs=\(report.elapsedMs)")

        default:
            throw CliError("Unknown plugin subcommand: \(sub)")
        }
    }

    private static func printCatalogPage(_ page: PluginCatalogPage) {
        print("count=\(page.games.count) next=\(page.nextPageToken ?? "-")")
        for g in page.games {
            print("\(g.sourceGameId)\t\(g.title)\tprice=\(g.priceLabel ?? "free")\town=\(g.owned)\tunsupported=\(g.unsupportedReason ?? "-")")
        }
    }

    private static func writeTranscriptIfRequested(session: WasmPluginSession, path: String?) throws {
        guard let path else { return }
        let json = try session.exportTranscriptJson()
        let url = URL(fileURLWithPath: path)
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(json.utf8).write(to: url, options: .atomic)
        fputs("transcript written: \(path) (\(json.utf8.count) bytes)\n", stderr)
    }

    private static func sourceLabel(_ source: ValueSource) -> String {
        switch source {
        case .default: return "default"
        case .global: return "global"
        case .fix: return "fix"
        case .game: return "game"
        }
    }

    private static func availabilityLabel(_ availability: SettingAvailability) -> String {
        switch availability {
        case .available: return "available"
        case .unsupportedPlatform: return "unsupported_platform"
        case let .needsComponent(component): return "needs_\(componentSlug(component: component))"
        case .planned: return "planned"
        }
    }
}

private final class CliTransferObserver: TransferObserver, @unchecked Sendable {
    private let lock = NSLock()
    private let startedNs = DispatchTime.now().uptimeNanoseconds
    private var lastLogNs: UInt64 = 0

    func onProgress(progress: TransferProgress) {
        let now = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        let shouldLog = now - lastLogNs >= 1_000_000_000
        if shouldLog {
            lastLogNs = now
        }
        lock.unlock()
        guard shouldLog else { return }
        let elapsedSec = max(Double(now - startedNs) / 1e9, 0.001)
        let mib = Double(progress.bytesDone) / (1024.0 * 1024.0)
        let totalMib = Double(progress.bytesTotal) / (1024.0 * 1024.0)
        let speed = mib / elapsedSec
        fputs(
            String(
                format: "progress phase=%@ %.1f/%.1f MiB files=%llu/%llu pieces=%llu/%llu avg=%.2f MiB/s\n",
                String(describing: progress.phase),
                mib,
                totalMib,
                progress.filesDone,
                progress.filesTotal,
                progress.piecesDone,
                progress.piecesTotal,
                speed
            ),
            stderr
        )
    }

    func onSourceAuthExpired(sourceId: String) -> TransferSource? {
        nil
    }
}

private struct CliError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}
