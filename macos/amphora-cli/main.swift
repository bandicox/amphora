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
          plugin install --data-dir <dir> --manifest <manifest.json> --sig <hex> --wasm <plugin.wasm> [--trust-key <hex>]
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
        var sigHex: String?
        var wasmPath: String?
        var transcriptPath: String?
        var trustKeys: [String] = []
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
            case "--sig":
                sigHex = try requireValue("--sig")
            case "--wasm":
                wasmPath = try requireValue("--wasm")
            case "--transcript":
                transcriptPath = try requireValue("--transcript")
            case "--trust-key":
                trustKeys.append(try requireValue("--trust-key"))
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
                sigHex: sigHex,
                wasmPath: wasmPath,
                transcriptPath: transcriptPath,
                trustKeys: trustKeys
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
        sigHex: String?,
        wasmPath: String?,
        transcriptPath: String?,
        trustKeys: [String]
    ) throws {
        guard let sub = positionals.first else {
            throw CliError("Missing plugin subcommand (list|install|replay)")
        }
        switch sub {
        case "list":
            guard let dataDirPath else { throw CliError("plugin list requires --data-dir") }
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true))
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
            let wasmBytes = try Data(contentsOf: URL(fileURLWithPath: wasmPath))
            let host = MacPluginHost(dataDir: URL(fileURLWithPath: dataDirPath, isDirectory: true))
            defer { host.close() }
            let summary = try host.installPackage(
                manifestJson: manifestJson,
                signatureHex: sigHex,
                wasmBytes: wasmBytes,
                trustedPublicKeysHex: trustKeys
            )
            print("installed=\(summary.pluginId) version=\(summary.version) wasmBytes=\(summary.wasmSize)")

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

private struct CliError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}
