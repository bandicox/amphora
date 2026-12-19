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

        Commands:
          status     Recover store and print active runtime status
          check      Check signed runtime channel for updates (--force to bypass 6h TTL)
          install    Install active runtime (sideload or resumable HTTP download)
          update     Apply cached verified OTA update (transactional, retains N-1)
          rollback   Roll back from channel override to bundled runtime offline
          verify     Verify installed runtime files and total bytes on disk
          uninstall  Remove installed runtimes and partial downloads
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

        var i = 1
        while i < args.count {
            switch args[i] {
            case "--recipe":
                i += 1
                recipePath = i < args.count ? args[i] : nil
            case "--data-dir":
                i += 1
                dataDirPath = i < args.count ? args[i] : nil
            case "--sideload-dir":
                i += 1
                sideloadPath = i < args.count ? args[i] : nil
            case "--channel-url":
                i += 1
                channelUrlOverride = i < args.count ? args[i] : nil
            case "--force":
                force = true
            default:
                throw CliError("Unknown argument: \(args[i])")
            }
            i += 1
        }

        guard let recipePath, let dataDirPath else {
            throw CliError("Missing required --recipe or --data-dir\n\(usage())")
        }

        let recipeData = try Data(contentsOf: URL(fileURLWithPath: recipePath))
        var recipe = try JSONDecoder().decode(MacRecipe.self, from: recipeData)
        if let channelUrlOverride {
            recipe.channelBaseUrl = channelUrlOverride
        }

        let paths = MacHostPaths(
            root: URL(fileURLWithPath: dataDirPath, isDirectory: true),
            sideload: sideloadPath.map { URL(fileURLWithPath: $0, isDirectory: true) }
        )
        let manager = MacRuntimeManager(bundledRecipe: recipe, paths: paths)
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
}

private struct CliError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}
