import Foundation

/// Recipe pinned by the macOS host app or CLI (mirrors Android `Recipe` without Android-only fields).
public struct MacRecipe: Codable, Sendable, Equatable {
    public var id: String
    public var channelSeq: UInt32
    public var channelBaseUrl: String?
    public var runtime: MacRuntimeArtifact
    public var components: [String]

    public init(
        id: String,
        channelSeq: UInt32 = 0,
        channelBaseUrl: String? = nil,
        runtime: MacRuntimeArtifact,
        components: [String] = ["wine"]
    ) {
        self.id = id
        self.channelSeq = channelSeq
        self.channelBaseUrl = channelBaseUrl
        self.runtime = runtime
        self.components = components
    }

    public func toCoreBundledRef() -> BundledRuntimeRef {
        BundledRuntimeRef(
            recipeId: id,
            channelSeq: channelSeq,
            artifact: runtime.toCore()
        )
    }
}

/// JSON-codable mirror of `amphora-core`'s `RuntimeArtifact`.
public struct MacRuntimeArtifact: Codable, Sendable, Equatable {
    public var name: String
    public var url: String
    public var sha256: String
    public var size: UInt64
    public var files: UInt64
    public var bytes: UInt64

    public init(name: String, url: String, sha256: String, size: UInt64, files: UInt64, bytes: UInt64) {
        self.name = name
        self.url = url
        self.sha256 = sha256
        self.size = size
        self.files = files
        self.bytes = bytes
    }

    public var archiveName: String { "\(name).tar.xz" }

    public func toCore() -> RuntimeArtifact {
        RuntimeArtifact(name: name, url: url, sha256: sha256, size: size, files: files, bytes: bytes)
    }

    public init(core: RuntimeArtifact) {
        self.name = core.name
        self.url = core.url
        self.sha256 = core.sha256
        self.size = core.size
        self.files = core.files
        self.bytes = core.bytes
    }
}

/// Verified, protocol-compatible update discovered on the macOS runtime channel.
public struct MacRuntimeUpdate: Sendable, Equatable {
    public let recipeId: String
    public let channelSeq: UInt32
    public let runtime: MacRuntimeArtifact
    public let updatedAt: String
    public let notes: String?
}

public enum MacUpdateCheckResult: Sendable, Equatable {
    case available(MacRuntimeUpdate)
    case upToDate
    case failed(String)
}

public enum MacRuntimeSwitchResult: Sendable, Equatable {
    case switched(recipeId: String, runtimeName: String)
    case busy(String)
    case unavailable(String)
    case failed(String)
}

public enum MacInstallPhase: String, Sendable, Equatable {
    case downloading
    case verifying
    case extracting
    case finalizing
}

public struct MacInstallProgress: Sendable, Equatable {
    public let phase: MacInstallPhase
    public let done: UInt64
    public let total: UInt64
}

public struct MacRuntimeSnapshot: Sendable, Equatable {
    public let activeRecipe: MacRecipe
    public let source: RuntimeSourceKind
    public let installed: InstalledRuntimeInfo?
    public let canRollback: Bool
    public let availableUpdate: MacRuntimeUpdate?
    public let cleanedOnRecovery: UInt32
}

/// Directory layout for a macOS `AmphoraKit` host instance.
public struct MacHostPaths: Sendable, Equatable {
    public let root: URL
    public let runtimes: URL
    public let channel: URL
    public let downloads: URL
    public let sideload: URL?

    public init(root: URL, sideload: URL? = nil) {
        self.root = root
        self.runtimes = root.appendingPathComponent("runtimes", isDirectory: true)
        self.channel = root.appendingPathComponent("runtime-channel", isDirectory: true)
        self.downloads = root.appendingPathComponent("downloads", isDirectory: true)
        self.sideload = sideload
    }
}

public enum MacRuntimeError: Error, LocalizedError, Sendable {
    case insufficientSpace(needed: UInt64, available: UInt64)
    case sessionBusy(String)
    case store(String)

    public var errorDescription: String? {
        switch self {
        case let .insufficientSpace(needed, available):
            return "Insufficient disk space (need \(needed) B, available \(available) B)"
        case let .sessionBusy(reason):
            return reason
        case let .store(reason):
            return reason
        }
    }
}

/// Headless macOS runtime manager — the second real host consuming `amphora-core` S1
/// (`RuntimeStore` + `RuntimeChannelSession`) over UniFFI Swift 6 bindings.
public actor MacRuntimeManager {
    public static let protocolVersion: UInt32 = 1
    public static let defaultHeadroomBytes: UInt64 = 512 * 1024 * 1024

    public let paths: MacHostPaths
    public let bundledRecipe: MacRecipe

    private let store: RuntimeStore
    private let channelClient: RuntimeChannelClient
    private let downloader: ResumableDownloader
    private let trustedKeys: [TrustedPublicKey]
    private let sessionBusy: @Sendable () async -> Bool
    private let freeSpace: @Sendable (URL) -> UInt64
    private let nowMs: @Sendable () -> Int64
    private let beforeStageHook: (@Sendable () async -> Void)?
    private let headroomBytes: UInt64

    private var activeRecipe: MacRecipe
    private var source: RuntimeSourceKind = .bundled
    private var installed: InstalledRuntimeInfo?
    private var canRollback: Bool = false
    private var availableUpdate: MacRuntimeUpdate?
    private var cleanedOnRecovery: UInt32 = 0
    private var lifecycleBusy: Bool = false

    public init(
        bundledRecipe: MacRecipe,
        paths: MacHostPaths,
        channelClient: RuntimeChannelClient = RuntimeChannelClient(),
        downloader: ResumableDownloader = ResumableDownloader(),
        trustedKeys: [TrustedPublicKey] = defaultTrustedPublicKeys(),
        sessionBusy: @escaping @Sendable () async -> Bool = { false },
        freeSpace: @escaping @Sendable (URL) -> UInt64 = MacRuntimeManager.systemAvailableBytes,
        nowMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) },
        headroomBytes: UInt64 = MacRuntimeManager.defaultHeadroomBytes,
        beforeStageHook: (@Sendable () async -> Void)? = nil
    ) {
        self.bundledRecipe = bundledRecipe
        self.activeRecipe = bundledRecipe
        self.paths = paths
        self.channelClient = channelClient
        self.downloader = downloader
        self.trustedKeys = trustedKeys
        self.sessionBusy = sessionBusy
        self.freeSpace = freeSpace
        self.nowMs = nowMs
        self.headroomBytes = headroomBytes
        self.beforeStageHook = beforeStageHook
        self.store = RuntimeStore(
            config: RuntimeStoreConfig(
                runtimesDir: paths.runtimes.path,
                channelDir: paths.channel.path,
                target: .macosArm64Darwin,
                protocol: MacRuntimeManager.protocolVersion,
                bundled: bundledRecipe.toCoreBundledRef(),
                trustedKeys: trustedKeys
            )
        )
    }

    public func snapshot() -> MacRuntimeSnapshot {
        MacRuntimeSnapshot(
            activeRecipe: activeRecipe,
            source: source,
            installed: installed,
            canRollback: canRollback,
            availableUpdate: availableUpdate,
            cleanedOnRecovery: cleanedOnRecovery
        )
    }

    /// Read-only inspection of current disk state without sweeping staging/pending files.
    /// Safe for read-only CLI commands (`status`, `verify`) even while another process is upgrading.
    public func inspectState() -> MacRuntimeSnapshot {
        if let activeChannel = store.loadActiveChannel(),
           isNewer(activeChannel, than: bundledRecipe) {
            activeRecipe = recipeFromChannel(activeChannel)
            source = .channel
            canRollback = store.inspectInstalled(artifact: bundledRecipe.runtime.toCore()) != nil
        } else {
            activeRecipe = bundledRecipe
            source = .bundled
            canRollback = false
        }
        installed = store.inspectInstalled(artifact: activeRecipe.runtime.toCore())
        recomputeAvailableUpdate()
        return snapshot()
    }

    /// Runs `amphora-core` startup recovery: sweeps `.staging-*`/`.trash-*`/`.pending.*.json`,
    /// resolves the active runtime (bundled vs. verified channel override), and loads any cached update.
    @discardableResult
    public func recover() throws -> MacRuntimeSnapshot {
        if lifecycleBusy {
            throw MacRuntimeError.sessionBusy("Cannot run recovery while a runtime operation is in progress")
        }
        try FileManager.default.createDirectory(at: paths.root, withIntermediateDirectories: true)
        let recovery = try store.recover()
        cleanedOnRecovery = recovery.cleanedEntries
        if recovery.source == .channel, let activeChannel = recovery.activeChannel {
            activeRecipe = recipeFromChannel(activeChannel)
            source = .channel
            canRollback = recovery.canRollback
        } else {
            activeRecipe = bundledRecipe
            source = .bundled
            canRollback = false
        }
        installed = recovery.installed
        recomputeAvailableUpdate()
        return snapshot()
    }

    /// Synchronizes `/v1/runtime/macos-arm64-darwin/p1.{meta.json,json}` through `amphora-core`.
    public func checkForUpdates(force: Bool = true) async -> MacUpdateCheckResult {
        let now = nowMs()
        let outcome = await channelClient.sync(
            baseUrl: bundledRecipe.channelBaseUrl,
            channelDir: paths.channel.path,
            target: .macosArm64Darwin,
            protocolVersion: MacRuntimeManager.protocolVersion,
            trustedKeys: trustedKeys,
            force: force,
            nowMs: now
        )
        let cached = outcome.manifest ?? store.loadCachedChannel(nowMs: now)
        let update = cached.flatMap { isNewer($0, than: activeRecipe) ? toUpdate($0) : nil }
        availableUpdate = update
        if let update {
            return .available(update)
        }
        switch outcome.status {
        case .updated, .upToDate, .ttlSkip, .notFound:
            return .upToDate
        default:
            return .failed(outcome.statusCode)
        }
    }

    /// Installs the currently active recipe's runtime (from sideload or resumable HTTP download).
    @discardableResult
    public func install(
        onProgress: @escaping @Sendable (MacInstallProgress) -> Void = { _ in }
    ) async throws -> InstalledRuntimeInfo {
        if lifecycleBusy {
            throw MacRuntimeError.sessionBusy("Another runtime operation is already in progress")
        }
        lifecycleBusy = true
        defer { lifecycleBusy = false }

        let current = activeRecipe
        let ticket = store.ticketForArtifact(
            recipeId: current.id,
            channelSeq: current.channelSeq,
            artifact: current.runtime.toCore()
        )
        let info = try await installTicket(ticket, keepExtra: [], onProgress: onProgress)
        installed = info
        return info
    }

    /// Transactionally stages and commits a verified OTA update pinned by a content-bound `DownloadTicket`.
    /// Any concurrent channel refresh, failure, cancellation, or active session leaves the previous runtime intact.
    public func applyUpdate(
        onProgress: @escaping @Sendable (MacInstallProgress) -> Void = { _ in }
    ) async -> MacRuntimeSwitchResult {
        if lifecycleBusy {
            return .busy("Another runtime operation is already in progress")
        }
        lifecycleBusy = true
        defer { lifecycleBusy = false }

        if await sessionBusy() {
            return .busy("Cannot switch runtime while a session is running")
        }

        let current = activeRecipe
        let ticket: DownloadTicket
        do {
            ticket = try store.prepareChannelUpdate(
                currentSeq: current.channelSeq,
                currentId: current.id,
                currentRuntimeName: current.runtime.name,
                nowMs: nowMs()
            )
        } catch RuntimeStoreError.NoUpdateAvailable {
            availableUpdate = nil
            return .unavailable("No newer compatible runtime update is available")
        } catch {
            return .failed(error.localizedDescription)
        }

        let keepDuringStage = [current.runtime.name, bundledRecipe.runtime.name]
        let staged: InstalledRuntimeInfo
        do {
            if let existing = store.inspectInstalled(artifact: ticket.artifact) {
                staged = existing
            } else {
                staged = try await installTicket(ticket, keepExtra: keepDuringStage, onProgress: onProgress)
            }
        } catch {
            store.discardTicket(ticket: ticket)
            installed = store.inspectInstalled(artifact: activeRecipe.runtime.toCore())
            return .failed(error.localizedDescription)
        }

        if await sessionBusy() {
            store.discardTicket(ticket: ticket)
            installed = store.inspectInstalled(artifact: activeRecipe.runtime.toCore())
            return .busy("Cannot switch runtime while a session is running")
        }

        do {
            let promoted = try store.commitChannelTicket(ticket: ticket, keepExtra: [])
            let nextRecipe = recipeFromChannel(promoted)
            activeRecipe = nextRecipe
            source = .channel
            canRollback = store.inspectInstalled(artifact: bundledRecipe.runtime.toCore()) != nil
            installed = staged
            cleanDownloadParts(keepPartName: "\(nextRecipe.runtime.archiveName).part")
            recomputeAvailableUpdate()
            return .switched(recipeId: nextRecipe.id, runtimeName: nextRecipe.runtime.name)
        } catch RuntimeStoreError.Busy {
            store.discardTicket(ticket: ticket)
            installed = store.inspectInstalled(artifact: activeRecipe.runtime.toCore())
            return .busy("Another runtime store operation is already in progress")
        } catch {
            store.discardTicket(ticket: ticket)
            installed = store.inspectInstalled(artifact: activeRecipe.runtime.toCore())
            return .failed(error.localizedDescription)
        }
    }

    /// Reverts from a channel override back to the bundled recipe offline using the retained N-1 slot.
    public func rollback() async -> MacRuntimeSwitchResult {
        if lifecycleBusy {
            return .busy("Another runtime operation is already in progress")
        }
        lifecycleBusy = true
        defer { lifecycleBusy = false }

        if await sessionBusy() {
            return .busy("Cannot switch runtime while a session is running")
        }
        if source != .channel {
            return .unavailable("Already using the bundled runtime")
        }
        do {
            let restored = try store.rollbackToBundled()
            activeRecipe = bundledRecipe
            source = .bundled
            canRollback = false
            installed = restored
            cleanDownloadParts(keepPartName: "\(bundledRecipe.runtime.archiveName).part")
            recomputeAvailableUpdate()
            return .switched(recipeId: bundledRecipe.id, runtimeName: bundledRecipe.runtime.name)
        } catch RuntimeStoreError.AlreadyBundled {
            return .unavailable("Already using the bundled runtime")
        } catch RuntimeStoreError.BundledNotInstalled {
            canRollback = false
            return .unavailable("Bundled runtime is not installed on disk; cannot roll back offline")
        } catch RuntimeStoreError.Busy {
            return .busy("Another runtime store operation is already in progress")
        } catch {
            return .failed(error.localizedDescription)
        }
    }

    /// Verifies the active runtime directory on disk (regular payload files only, excluding manifest & symlinks).
    public func verify() -> VerifyReport {
        store.verifyInstalled(artifact: activeRecipe.runtime.toCore())
    }

    /// Removes all installed runtimes, clears active channel override, and deletes partial downloads.
    public func uninstall() async throws {
        if lifecycleBusy {
            throw MacRuntimeError.sessionBusy("Another runtime operation is already in progress")
        }
        lifecycleBusy = true
        defer { lifecycleBusy = false }

        if await sessionBusy() {
            throw MacRuntimeError.sessionBusy("Cannot uninstall runtime while a session is running")
        }
        try store.clearActiveAndRemoveAll()
        try? FileManager.default.removeItem(at: paths.downloads)
        activeRecipe = bundledRecipe
        source = .bundled
        canRollback = false
        installed = nil
        recomputeAvailableUpdate()
    }

    private func installTicket(
        _ ticket: DownloadTicket,
        keepExtra: [String],
        onProgress: @escaping @Sendable (MacInstallProgress) -> Void
    ) async throws -> InstalledRuntimeInfo {
        if let existing = store.inspectInstalled(artifact: ticket.artifact) {
            return existing
        }

        if let hook = beforeStageHook {
            await hook()
        }

        let target = MacRuntimeArtifact(core: ticket.artifact)
        let local = sideloadedArchive(for: target)
        let part = partialFile(for: target)
        cleanStale(targetName: target.name, keepExtra: keepExtra, keepPartName: part.lastPathComponent)

        let existingPartSize = fileSize(part)
        let remaining = existingPartSize <= target.size ? (target.size - existingPartSize) : target.size
        let needed = target.bytes + (local == nil ? remaining : 0) + headroomBytes
        try FileManager.default.createDirectory(at: paths.root, withIntermediateDirectories: true)
        let available = freeSpace(paths.root)
        if available < needed {
            throw MacRuntimeError.insufficientSpace(needed: needed, available: available)
        }

        let archiveUrl: URL
        if let local {
            archiveUrl = local
        } else {
            onProgress(MacInstallProgress(phase: .downloading, done: existingPartSize, total: target.size))
            try await downloader.download(urlString: target.url, to: part, expectedSize: target.size) { done in
                onProgress(MacInstallProgress(phase: .downloading, done: done, total: target.size))
            }
            archiveUrl = part
        }

        let cancelToken = CancelToken()
        let observer = ProgressBridge(totalSize: target.size, callback: onProgress)
        let storeRef = self.store
        do {
            let info: InstalledRuntimeInfo = try await withTaskCancellationHandler {
                try await Task.detached(priority: .userInitiated) {
                    try storeRef.installTicket(
                        ticket: ticket,
                        archivePath: archiveUrl.path,
                        observer: observer,
                        cancel: cancelToken
                    )
                }.value
            } onCancel: {
                cancelToken.cancel()
            }

            onProgress(MacInstallProgress(phase: .finalizing, done: 1, total: 1))
            try? FileManager.default.removeItem(at: part)
            cleanStale(targetName: target.name, keepExtra: keepExtra, keepPartName: part.lastPathComponent)
            return info
        } catch RuntimeStoreError.DigestMismatch {
            if local == nil {
                try? FileManager.default.removeItem(at: part)
            }
            throw MacRuntimeError.store("Archive SHA-256 mismatch")
        } catch RuntimeStoreError.SizeMismatch {
            if local == nil {
                try? FileManager.default.removeItem(at: part)
            }
            throw MacRuntimeError.store("Archive size mismatch")
        }
    }

    private func cleanStale(targetName: String, keepExtra: [String], keepPartName: String?) {
        var keep = Set<String>([targetName])
        keep.formUnion(keepExtra)
        if source == .channel && store.inspectInstalled(artifact: bundledRecipe.runtime.toCore()) != nil {
            keep.insert(bundledRecipe.runtime.name)
        }
        _ = try? store.cleanStale(keepNames: Array(keep))
        cleanDownloadParts(keepPartName: keepPartName)
    }

    private func cleanDownloadParts(keepPartName: String?) {
        let pendingOtaPart = store.loadCachedChannel(nowMs: nowMs()).map { "\($0.runtime.name).tar.xz.part" }
        guard let entries = try? FileManager.default.contentsOfDirectory(
            at: paths.downloads,
            includingPropertiesForKeys: nil
        ) else {
            return
        }
        for entry in entries where entry.lastPathComponent != keepPartName && entry.lastPathComponent != pendingOtaPart {
            try? FileManager.default.removeItem(at: entry)
        }
    }

    private func sideloadedArchive(for target: MacRuntimeArtifact) -> URL? {
        guard let dir = paths.sideload else { return nil }
        let candidate = dir.appendingPathComponent(target.archiveName)
        guard FileManager.default.fileExists(atPath: candidate.path),
              fileSize(candidate) == target.size else {
            return nil
        }
        return candidate
    }

    private func partialFile(for target: MacRuntimeArtifact) -> URL {
        paths.downloads.appendingPathComponent("\(target.archiveName).part")
    }

    private func fileSize(_ url: URL) -> UInt64 {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = attrs[.size] as? NSNumber else {
            return 0
        }
        return size.uint64Value
    }

    private func recomputeAvailableUpdate() {
        let cached = store.loadCachedChannel(nowMs: nowMs())
        availableUpdate = cached.flatMap { isNewer($0, than: activeRecipe) ? toUpdate($0) : nil }
    }

    private func isNewer(_ candidate: ChannelRuntimeManifest, than current: MacRecipe) -> Bool {
        isRuntimeUpdateNewer(
            candidateSeq: candidate.channelSeq,
            candidateId: candidate.id,
            candidateRuntimeName: candidate.runtime.name,
            currentSeq: current.channelSeq,
            currentId: current.id,
            currentRuntimeName: current.runtime.name
        )
    }

    private func recipeFromChannel(_ channel: ChannelRuntimeManifest) -> MacRecipe {
        MacRecipe(
            id: channel.id,
            channelSeq: channel.channelSeq,
            channelBaseUrl: bundledRecipe.channelBaseUrl,
            runtime: MacRuntimeArtifact(core: channel.runtime),
            components: channel.components
        )
    }

    private func toUpdate(_ channel: ChannelRuntimeManifest) -> MacRuntimeUpdate {
        MacRuntimeUpdate(
            recipeId: channel.id,
            channelSeq: channel.channelSeq,
            runtime: MacRuntimeArtifact(core: channel.runtime),
            updatedAt: channel.updatedAt,
            notes: channel.notes
        )
    }

    public static func systemAvailableBytes(at url: URL) -> UInt64 {
        let keys: Set<URLResourceKey> = [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey]
        guard let values = try? url.resourceValues(forKeys: keys) else {
            return 0
        }
        if let important = values.volumeAvailableCapacityForImportantUsage, important > 0 {
            return UInt64(important)
        }
        if let regular = values.volumeAvailableCapacity, regular > 0 {
            return UInt64(regular)
        }
        return 0
    }
}

private final class ProgressBridge: ExtractObserver, @unchecked Sendable {
    private let totalSize: UInt64
    private let callback: @Sendable (MacInstallProgress) -> Void

    init(totalSize: UInt64, callback: @escaping @Sendable (MacInstallProgress) -> Void) {
        self.totalSize = totalSize
        self.callback = callback
    }

    func onProgress(progress: ExtractProgress) {
        let phase: MacInstallPhase = progress.phase == .verify ? .verifying : .extracting
        let total = progress.total > 0 ? progress.total : totalSize
        callback(MacInstallProgress(phase: phase, done: progress.done, total: total))
    }
}
