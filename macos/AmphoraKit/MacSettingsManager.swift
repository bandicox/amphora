import Foundation

/// Headless macOS settings & per-game fixes manager consuming `amphora-core` S2
/// (`SettingsCatalog`, D15 4-layer resolver, `SettingsFileStore`, `FixesChannelSession`,
/// and `loadCachedFixes`) over UniFFI Swift 6 bindings.
///
/// Full-snapshot semantics for OTA fixes match Android `SettingsRepository`:
/// - `otaFixes == nil`: no verified OTA snapshot cached (or purged on tamper /
///   `fixesSeq` catch-up) -> uses recipe-bundled fixes.
/// - `otaFixes == []`: verified empty OTA snapshot explicitly clears all fixes ->
///   replaces bundled fixes rather than falling back.
public actor MacSettingsManager {
    public let target: RuntimeTarget = .macosArm64Darwin
    public let paths: MacHostPaths
    public let bundledRecipe: Recipe
    public let catalog: [SettingSpec]

    private let store: SettingsFileStore
    private let channelClient: RuntimeChannelClient
    private let trustedKeys: [TrustedPublicKey]
    private let nowMs: @Sendable () -> Int64
    private let bundledFixes: [GameFix]
    private let minChannelSeq: UInt32

    private var activeComponents: [Component]
    private var otaFixes: [GameFix]?
    private var lastQuarantinedPath: String?

    public init(
        bundledRecipe: Recipe,
        paths: MacHostPaths,
        channelClient: RuntimeChannelClient = RuntimeChannelClient(),
        trustedKeys: [TrustedPublicKey] = defaultTrustedPublicKeys(),
        nowMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) }
    ) throws {
        guard bundledRecipe.target == .macosArm64Darwin else {
            throw MacRuntimeError.invalidTarget(
                expected: .macosArm64Darwin,
                actual: bundledRecipe.target
            )
        }
        self.bundledRecipe = bundledRecipe
        self.paths = paths
        self.channelClient = channelClient
        self.trustedKeys = trustedKeys
        self.nowMs = nowMs
        self.catalog = defaultSettingsCatalog()
        self.store = SettingsFileStore(settingsDir: paths.settings.path)
        self.bundledFixes = sanitizeFixesForTarget(fixes: bundledRecipe.fixes, target: .macosArm64Darwin)
        self.minChannelSeq = bundledRecipe.fixesSeq
        self.activeComponents = bundledRecipe.components
        self.otaFixes = nil
    }

    public func lastQuarantinedFile() -> String? {
        lastQuarantinedPath
    }

    /// Updates the active component list (e.g. after `MacRuntimeManager` switches OTA runtimes).
    public func setActiveComponents(_ components: [Component]) {
        activeComponents = components
    }

    /// Currently active target-sanitized per-game fixes (OTA full snapshot when present,
    /// otherwise bundled fixes).
    public func activeFixes() -> [GameFix] {
        otaFixes ?? bundledFixes
    }

    /// Returns whether an OTA fixes snapshot is currently overriding bundled fixes.
    public func hasOtaFixesSnapshot() -> Bool {
        otaFixes != nil
    }

    /// Loads any locally verified OTA fixes snapshot newer than `bundledRecipe.fixesSeq`
    /// from disk (offline-safe past `expiresAt`). Purges stale cache automatically when
    /// `bundledRecipe.fixesSeq` catches up or on tamper.
    @discardableResult
    public func loadCachedFixesSnapshot() -> FixesSnapshot? {
        let cached = loadCachedFixes(
            fixesDir: paths.fixes.path,
            target: target,
            trustedKeys: trustedKeys,
            minChannelSeq: minChannelSeq
        )
        otaFixes = cached?.fixes
        return cached
    }

    /// Synchronizes `/v1/fixes/v1.{meta.json,json}` through `amphora-core`'s Sans-I/O
    /// `FixesChannelSession` and updates the in-memory active fixes layer with full-snapshot semantics.
    @discardableResult
    public func syncFixes(force: Bool = false) async -> FixesSyncOutcome {
        let outcome = await channelClient.syncFixes(
            baseUrl: bundledRecipe.shaderCacheUrl,
            fixesDir: paths.fixes.path,
            target: target,
            trustedKeys: trustedKeys,
            minChannelSeq: minChannelSeq,
            force: force,
            nowMs: nowMs()
        )
        if let snap = outcome.snapshot {
            otaFixes = snap.fixes
        } else {
            _ = loadCachedFixesSnapshot()
        }
        return outcome
    }

    public func globalValues() throws -> [String: String] {
        let res = try store.readGlobal(nowMs: nowMs())
        if let q = res.quarantinedPath { lastQuarantinedPath = q }
        return res.values
    }

    public func gameValues(gameId: String) throws -> [String: String] {
        let res = try store.readGame(gameId: gameId, nowMs: nowMs())
        if let q = res.quarantinedPath { lastQuarantinedPath = q }
        return res.values
    }

    public func resolveGlobal() throws -> ResolvedSettings {
        resolveCatalogSettings(
            target: target,
            components: activeComponents,
            global: try globalValues(),
            game: nil
        )
    }

    public func matchingFixes(for game: GameIdentity) throws -> [GameFix] {
        let gameVals = try gameValues(gameId: game.gameId)
        let effAppId = effectiveSteamAppId(setting: gameVals["wine.steamAppId"] ?? "", detected: game.detectedAppId)
        return AmphoraKit.matchingFixes(
            fixes: activeFixes(),
            target: target,
            exeSha256: game.exeSha256,
            exeName: game.exeName,
            resolvedAppId: effAppId
        )
    }

    public func resolveGame(_ game: GameIdentity) throws -> ResolvedSettings {
        let globalVals = try globalValues()
        let gameVals = try gameValues(gameId: game.gameId)
        let effAppId = effectiveSteamAppId(setting: gameVals["wine.steamAppId"] ?? "", detected: game.detectedAppId)
        let matched = AmphoraKit.matchingFixes(
            fixes: activeFixes(),
            target: target,
            exeSha256: game.exeSha256,
            exeName: game.exeName,
            resolvedAppId: effAppId
        )
        return resolveCatalogSettings(
            target: target,
            components: activeComponents,
            global: globalVals,
            game: GameSettingsLayer(gameId: game.gameId, values: gameVals, fixes: matched)
        )
    }

    public func setGlobal(id: String, value: String?) throws -> SettingsMutationResult {
        let current = try globalValues()
        let planned = planSetGlobal(
            target: target,
            currentGlobal: current,
            id: id,
            value: value
        )
        if planned.error == nil {
            try store.writeGlobal(values: planned.values)
        }
        return planned
    }

    public func setGame(_ game: GameIdentity, id: String, value: String?) throws -> SettingsMutationResult {
        let globalVals = try globalValues()
        let gameVals = try gameValues(gameId: game.gameId)
        let planned = planSetGame(
            target: target,
            components: activeComponents,
            currentGlobal: globalVals,
            currentGame: gameVals,
            game: game,
            fixes: activeFixes(),
            id: id,
            value: value
        )
        if planned.error == nil {
            try store.writeGame(gameId: game.gameId, values: planned.values)
        }
        return planned
    }

    public func replaceGame(_ game: GameIdentity, values: [String: String]) throws -> SettingsMutationResult {
        let globalVals = try globalValues()
        let planned = planReplaceGame(
            target: target,
            components: activeComponents,
            currentGlobal: globalVals,
            game: game,
            fixes: activeFixes(),
            incomingValues: values
        )
        if planned.error == nil {
            try store.writeGame(gameId: game.gameId, values: planned.values)
        }
        return planned
    }

    public func resetGame(gameId: String) throws {
        try store.deleteGame(gameId: gameId)
    }
}
