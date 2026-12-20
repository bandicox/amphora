import Foundation
import Security

/// Thin macOS `URLSession` adapter implementing `amphora-core`'s `PluginHttpClient`
/// for Stage P sandboxed Wasm plugins.
///
/// Shares a single ephemeral `URLSession`, enforces `request.allowedDomains` (plus
/// `request.allowLoopbackTest` in tests) on initial URLs and every 30x redirect hop,
/// strips `Authorization`/`Proxy-Authorization`/`Cookie` on cross-authority redirects,
/// respects `request.followRedirects == false`, caps response bodies at 32 MiB, and
/// cooperatively polls `CancelToken` every 50 ms.
public final class URLSessionPluginHttpClient: PluginHttpClient, @unchecked Sendable {
    private let defaultUserAgent: String
    private let router = PluginHttpRouterDelegate()
    private let session: URLSession
    private let lock = NSLock()
    private var activeTasks: [Int: URLSessionDataTask] = [:]
    private var closed = false

    public init(defaultUserAgent: String = "AmphoraKit-macOS/0.3") {
        self.defaultUserAgent = defaultUserAgent
        let config = URLSessionConfiguration.ephemeral
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.httpMaximumConnectionsPerHost = 8
        self.session = URLSession(configuration: config, delegate: router, delegateQueue: nil)
    }

    deinit {
        session.invalidateAndCancel()
    }

    public func close() {
        lock.lock()
        let alreadyClosed = closed
        closed = true
        let tasks = Array(activeTasks.values)
        activeTasks.removeAll()
        lock.unlock()
        for task in tasks {
            task.cancel()
        }
        if !alreadyClosed {
            session.invalidateAndCancel()
        }
    }

    public func send(request: PluginHttpRequest, cancel: CancelToken) throws -> PluginHttpResponse {
        if cancel.isCancelled() {
            throw PluginRuntimeError.Cancelled
        }
        guard let url = URL(string: request.url) else {
            throw PluginRuntimeError.PermissionDenied(reason: "Invalid plugin URL: \(request.url)")
        }
        guard PluginHttpRouterDelegate.isAllowedURL(
            url,
            previousScheme: nil,
            allowedDomains: request.allowedDomains,
            allowLoopbackTest: request.allowLoopbackTest
        ) else {
            throw PluginRuntimeError.PermissionDenied(reason: "Domain not in allowedDomains: \(request.url)")
        }

        let timeoutSec = TimeInterval(max(1_000, min(request.timeoutMs, 60_000))) / 1000.0
        var urlRequest = URLRequest(
            url: url,
            cachePolicy: .reloadIgnoringLocalCacheData,
            timeoutInterval: timeoutSec
        )
        urlRequest.httpMethod = request.method
        var hasUserAgent = false
        for h in request.headers {
            let lower = h.key.lowercased()
            if MacPluginHost.forbiddenPluginHeaders.contains(lower) {
                continue
            }
            if lower == "user-agent" {
                hasUserAgent = true
            }
            urlRequest.setValue(h.value, forHTTPHeaderField: h.key)
        }
        if !hasUserAgent {
            urlRequest.setValue(defaultUserAgent, forHTTPHeaderField: "User-Agent")
        }
        urlRequest.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if !request.body.isEmpty {
            urlRequest.httpBody = request.body
        }

        lock.lock()
        let isClosed = closed
        lock.unlock()
        if isClosed {
            throw PluginRuntimeError.Cancelled
        }

        let task = session.dataTask(with: urlRequest)
        let taskId = task.taskIdentifier
        let ctx = PluginHttpTaskContext(
            cancel: cancel,
            followRedirects: request.followRedirects,
            allowedDomains: request.allowedDomains,
            secretDomains: request.secretDomains,
            secretHeaderNames: Set(request.secretHeaderNames.map { $0.lowercased() }),
            allowLoopbackTest: request.allowLoopbackTest
        )
        router.register(taskId: taskId, context: ctx)
        lock.lock()
        let closedDuringCreate = closed
        if !closedDuringCreate {
            activeTasks[taskId] = task
        }
        lock.unlock()
        defer {
            lock.lock()
            activeTasks.removeValue(forKey: taskId)
            lock.unlock()
            router.unregister(taskId: taskId)
        }

        if closedDuringCreate || cancel.isCancelled() {
            task.cancel()
            throw PluginRuntimeError.Cancelled
        }
        task.resume()
        return try ctx.waitForCompletion(task: task)
    }
}

/// macOS Keychain-backed `PluginSecretVault` scoped by Rust's `(pluginId, publisherPubKey)`.
public final class MacKeychainPluginVault: PluginSecretVault, @unchecked Sendable {
    private let servicePrefix: String

    public init(servicePrefix: String = "build.amphora.plugin.") {
        self.servicePrefix = servicePrefix
    }

    public func getSecret(scope: String, slot: String) throws -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: servicePrefix + scope,
            kSecAttrAccount as String: slot,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound {
            return nil
        }
        guard status == errSecSuccess, let data = result as? Data else {
            throw PluginRuntimeError.Io(reason: "Keychain read failed (OSStatus \(status))")
        }
        return String(data: data, encoding: .utf8)
    }

    public func setSecret(scope: String, slot: String, value: String) throws {
        let service = servicePrefix + scope
        let data = Data(value.utf8)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: slot,
        ]
        let update: [String: Any] = [
            kSecValueData as String: data,
        ]
        let status = SecItemUpdate(query as CFDictionary, update as CFDictionary)
        if status == errSecItemNotFound {
            var addQuery = query
            addQuery[kSecValueData as String] = data
            addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
            guard addStatus == errSecSuccess else {
                throw PluginRuntimeError.Io(reason: "Keychain add failed (OSStatus \(addStatus))")
            }
            return
        }
        guard status == errSecSuccess else {
            throw PluginRuntimeError.Io(reason: "Keychain update failed (OSStatus \(status))")
        }
    }

    public func deleteSecret(scope: String, slot: String) throws {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: servicePrefix + scope,
            kSecAttrAccount as String: slot,
        ]
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw PluginRuntimeError.Io(reason: "Keychain delete failed (OSStatus \(status))")
        }
    }
}

/// Hermetic in-memory `PluginSecretVault` for headless CI and E2E tests.
public final class InMemoryPluginSecretVault: PluginSecretVault, @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [String: String] = [:]

    public init() {}

    public func peek(scope: String, slot: String) -> String? {
        lock.lock()
        let v = entries["\(scope)\u{0}\(slot)"]
        lock.unlock()
        return v
    }

    public func getSecret(scope: String, slot: String) throws -> String? {
        peek(scope: scope, slot: slot)
    }

    public func setSecret(scope: String, slot: String, value: String) throws {
        lock.lock()
        entries["\(scope)\u{0}\(slot)"] = value
        lock.unlock()
    }

    public func deleteSecret(scope: String, slot: String) throws {
        lock.lock()
        entries.removeValue(forKey: "\(scope)\u{0}\(slot)")
        lock.unlock()
    }
}

/// Host-owned macOS thread runner implementing `amphora-core`'s `PluginWorkRunner`
/// (D20 / Fable §4.3 Shape 2). Spawns native Foundation threads so I/O concurrency
/// matches `workerCount` without saturating libdispatch's CPU-bound width cap.
public final class DispatchPluginWorkRunner: PluginWorkRunner, @unchecked Sendable {
    public init() {}

    public func runParallel(workerCount: UInt32, work: PluginTransferWork) {
        let count = max(1, min(Int(workerCount), 24))
        if count <= 1 {
            work.runWorker()
            return
        }
        let group = DispatchGroup()
        for _ in 1..<count {
            group.enter()
            Thread.detachNewThread {
                defer { group.leave() }
                work.runWorker()
            }
        }
        work.runWorker()
        group.wait()
    }
}

/// High-level macOS host wrapper around `amphora-core`'s Stage P `WasmPluginRuntime`.
public final class MacPluginHost: Sendable {
    static let forbiddenPluginHeaders: Set<String> = [
        "host",
        "connection",
        "keep-alive",
        "transfer-encoding",
        "te",
        "trailer",
        "upgrade",
        "content-length",
        "proxy-authorization",
        "proxy-connection",
        "proxy-authenticate",
        "accept-encoding",
    ]

    private let runtime: WasmPluginRuntime
    private let httpClient: URLSessionPluginHttpClient
    private let byteFetcher: URLSessionByteFetcher
    private let workRunner: DispatchPluginWorkRunner

    public init(dataDir: URL, allowLoopbackTest: Bool = false) {
        self.runtime = WasmPluginRuntime(dataDir: dataDir.path, allowLoopbackTest: allowLoopbackTest)
        self.httpClient = URLSessionPluginHttpClient()
        self.byteFetcher = URLSessionByteFetcher()
        self.workRunner = DispatchPluginWorkRunner()
    }

    deinit {
        httpClient.close()
        byteFetcher.close()
    }

    public func close() {
        httpClient.close()
        byteFetcher.close()
    }

    public func installPackage(
        manifestJson: String,
        signatureHex: String,
        wasmBytes: Data,
        trustedPublicKeysHex: [String] = []
    ) throws -> InstalledPluginSummary {
        try runtime.installPackage(
            manifestJson: manifestJson,
            signatureHex: signatureHex,
            wasmBytes: wasmBytes,
            trustedPublicKeysHex: trustedPublicKeysHex
        )
    }

    public func inspectPackageBundle(bundleZipBytes: Data) throws -> InstalledPluginSummary {
        try runtime.inspectPackageBundle(bundleZipBytes: bundleZipBytes)
    }

    public func installPackageBundle(
        bundleZipBytes: Data,
        trustedPublicKeysHex: [String] = []
    ) throws -> InstalledPluginSummary {
        try runtime.installPackageBundle(
            bundleZipBytes: bundleZipBytes,
            trustedPublicKeysHex: trustedPublicKeysHex
        )
    }

    public func listInstalled() throws -> [InstalledPluginSummary] {
        try runtime.listInstalled()
    }

    public func pendingOps() throws -> [PluginOpRecord] {
        try runtime.pendingOps()
    }

    public func removePlugin(pluginId: String, vault: PluginSecretVault) throws {
        try runtime.removePlugin(pluginId: pluginId, vault: vault)
    }

    public func openSession(
        pluginId: String,
        locale: String = "en-US",
        apiBaseOverride: String? = nil,
        recordTranscript: Bool = false,
        vault: PluginSecretVault
    ) throws -> WasmPluginSession {
        try runtime.openSession(
            config: PluginSessionConfig(
                pluginId: pluginId,
                locale: locale,
                apiBaseOverride: apiBaseOverride,
                recordTranscript: recordTranscript
            ),
            http: httpClient,
            vault: vault,
            fetcher: byteFetcher,
            workRunner: workRunner
        )
    }
}

private final class PluginHttpTaskContext: @unchecked Sendable {
    static let maxResponseBytes = 32 * 1024 * 1024
    static let maxRedirects = 5

    let cancel: CancelToken
    let followRedirects: Bool
    let allowedDomains: [String]
    let secretDomains: [String]
    let secretHeaderNames: Set<String>
    let allowLoopbackTest: Bool

    private let semaphore = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var status: UInt32 = 0
    private var headers: [PluginKeyValue] = []
    private var body = Data()
    private var recordedError: Error?
    private var finished = false
    private var redirects = 0

    init(
        cancel: CancelToken,
        followRedirects: Bool,
        allowedDomains: [String],
        secretDomains: [String],
        secretHeaderNames: Set<String>,
        allowLoopbackTest: Bool
    ) {
        self.cancel = cancel
        self.followRedirects = followRedirects
        self.allowedDomains = allowedDomains
        self.secretDomains = secretDomains
        self.secretHeaderNames = secretHeaderNames
        self.allowLoopbackTest = allowLoopbackTest
    }

    func incrementRedirects() -> Int {
        lock.lock()
        redirects += 1
        let c = redirects
        lock.unlock()
        return c
    }

    func recordIfNil(_ err: Error) {
        lock.lock()
        if recordedError == nil {
            recordedError = err
        }
        lock.unlock()
    }

    func hasError() -> Bool {
        lock.lock()
        let h = recordedError != nil
        lock.unlock()
        return h
    }

    func setResponse(status: UInt32, headers: [PluginKeyValue]) {
        lock.lock()
        self.status = status
        self.headers = headers
        lock.unlock()
    }

    func appendBody(_ chunk: Data) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if body.count + chunk.count > Self.maxResponseBytes {
            if recordedError == nil {
                recordedError = PluginRuntimeError.ProtocolError(
                    reason: "HTTP response exceeded \(Self.maxResponseBytes) bytes"
                )
            }
            return false
        }
        body.append(chunk)
        return true
    }

    func finish(withError error: Error?) {
        lock.lock()
        if recordedError == nil, let error {
            if cancel.isCancelled() || (error as? URLError)?.code == .cancelled {
                recordedError = PluginRuntimeError.Cancelled
            } else {
                status = 0
                headers = []
                body = Data()
                recordedError = TransportErrorWrapper(message: error.localizedDescription)
            }
        }
        let shouldSignal = !finished
        finished = true
        lock.unlock()
        if shouldSignal {
            semaphore.signal()
        }
    }

    func waitForCompletion(task: URLSessionDataTask) throws -> PluginHttpResponse {
        while true {
            if semaphore.wait(timeout: .now() + .milliseconds(50)) == .success {
                break
            }
            if cancel.isCancelled() {
                recordIfNil(PluginRuntimeError.Cancelled)
                task.cancel()
                _ = semaphore.wait(timeout: .now() + .milliseconds(200))
                throw PluginRuntimeError.Cancelled
            }
        }
        lock.lock()
        let err = recordedError
        let outStatus = status
        let outHeaders = headers
        let outBody = body
        lock.unlock()

        if let transport = err as? TransportErrorWrapper {
            return PluginHttpResponse(status: 0, headers: [], body: Data(), error: transport.message)
        }
        if let err {
            throw err
        }
        return PluginHttpResponse(status: outStatus, headers: outHeaders, body: outBody, error: nil)
    }
}

private struct TransportErrorWrapper: Error {
    let message: String
}

private final class PluginHttpRouterDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var contexts: [Int: PluginHttpTaskContext] = [:]

    func register(taskId: Int, context: PluginHttpTaskContext) {
        lock.lock()
        contexts[taskId] = context
        lock.unlock()
    }

    func unregister(taskId: Int) {
        lock.lock()
        contexts.removeValue(forKey: taskId)
        lock.unlock()
    }

    private func context(for task: URLSessionTask) -> PluginHttpTaskContext? {
        lock.lock()
        let ctx = contexts[task.taskIdentifier]
        lock.unlock()
        return ctx
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let ctx = context(for: task) else {
            completionHandler(nil)
            return
        }
        if ctx.cancel.isCancelled() {
            ctx.recordIfNil(PluginRuntimeError.Cancelled)
            completionHandler(nil)
            task.cancel()
            return
        }
        if !ctx.followRedirects {
            completionHandler(nil)
            return
        }
        if ctx.incrementRedirects() > PluginHttpTaskContext.maxRedirects {
            ctx.recordIfNil(TransportErrorWrapper(message: "Too many redirects (>\(PluginHttpTaskContext.maxRedirects))"))
            completionHandler(nil)
            task.cancel()
            return
        }
        let prevUrl = response.url ?? task.currentRequest?.url ?? task.originalRequest?.url
        guard let nextUrl = request.url,
              Self.isAllowedURL(
                  nextUrl,
                  previousScheme: prevUrl?.scheme,
                  allowedDomains: ctx.allowedDomains,
                  allowLoopbackTest: ctx.allowLoopbackTest
              )
        else {
            let desc = request.url?.absoluteString ?? "<nil>"
            ctx.recordIfNil(PluginRuntimeError.PermissionDenied(reason: "Blocked redirect URL: \(desc)"))
            completionHandler(nil)
            task.cancel()
            return
        }
        var nextReq = request
        let nextHost = nextUrl.host?.lowercased() ?? ""
        let targetAllowsSecrets = (ctx.allowLoopbackTest && Self.isLoopbackHost(nextHost))
            || ctx.secretDomains.contains { $0.lowercased() == nextHost }
        let sameAuth = prevUrl.map { Self.sameAuthority($0, nextUrl) } ?? false
        if !sameAuth || !targetAllowsSecrets {
            let sensitive: Set<String> = ["authorization", "proxy-authorization", "cookie"]
            let toStrip = sensitive.union(ctx.secretHeaderNames)
            if let existing = nextReq.allHTTPHeaderFields {
                for key in existing.keys where toStrip.contains(key.lowercased()) {
                    nextReq.setValue(nil, forHTTPHeaderField: key)
                }
            }
            for name in toStrip {
                nextReq.setValue(nil, forHTTPHeaderField: name)
            }
        }
        completionHandler(nextReq)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let ctx = context(for: dataTask) else {
            completionHandler(.cancel)
            return
        }
        if ctx.hasError() {
            completionHandler(.cancel)
            return
        }
        guard let http = response as? HTTPURLResponse else {
            ctx.recordIfNil(TransportErrorWrapper(message: "Non-HTTP response"))
            completionHandler(.cancel)
            return
        }
        let safeResponseHeaders: Set<String> = [
            "location",
            "content-type",
            "content-length",
            "retry-after",
            "etag",
            "last-modified",
            "cache-control",
            "link",
        ]
        var headers: [PluginKeyValue] = []
        for (rawKey, rawVal) in http.allHeaderFields {
            guard let key = rawKey as? String else { continue }
            let lower = key.lowercased()
            if lower == "set-cookie" || lower == "set-cookie2" { continue }
            if safeResponseHeaders.contains(lower) || lower.hasPrefix("x-ratelimit-") {
                let value = String(describing: rawVal)
                if !value.isEmpty {
                    headers.append(PluginKeyValue(key: key, value: value))
                }
            }
        }
        ctx.setResponse(status: UInt32(max(0, http.statusCode)), headers: headers)
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let ctx = context(for: dataTask) else {
            dataTask.cancel()
            return
        }
        if ctx.cancel.isCancelled() {
            ctx.recordIfNil(PluginRuntimeError.Cancelled)
            dataTask.cancel()
            return
        }
        if !ctx.appendBody(data) {
            dataTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        context(for: task)?.finish(withError: error)
    }

    static func isLoopbackHost(_ host: String) -> Bool {
        host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
    }

    static func isAllowedURL(
        _ url: URL,
        previousScheme: String?,
        allowedDomains: [String],
        allowLoopbackTest: Bool
    ) -> Bool {
        if url.absoluteString.contains("\\") || url.user != nil || url.password != nil {
            return false
        }
        guard let scheme = url.scheme?.lowercased(), let host = url.host?.lowercased(), !host.isEmpty, !host.hasSuffix(".") else {
            return false
        }
        if previousScheme?.lowercased() == "https", scheme != "https" {
            return false
        }
        let isLoopback = isLoopbackHost(host)
        switch scheme {
        case "https":
            return (allowLoopbackTest && isLoopback) || allowedDomains.contains { domainMatches(host: host, pattern: $0) }
        case "http":
            return allowLoopbackTest && isLoopback
        default:
            return false
        }
    }

    static func domainMatches(host: String, pattern: String) -> Bool {
        let h = host.lowercased()
        let p = pattern.lowercased()
        if p.hasPrefix("*.") {
            let suffix = String(p.dropFirst(2))
            return h.count > suffix.count + 1 && h.hasSuffix("." + suffix)
        }
        return h == p
    }

    private static func sameAuthority(_ a: URL, _ b: URL) -> Bool {
        let aScheme = a.scheme?.lowercased()
        let bScheme = b.scheme?.lowercased()
        let aHost = a.host?.lowercased()
        let bHost = b.host?.lowercased()
        let aPort = a.port ?? (aScheme == "https" ? 443 : 80)
        let bPort = b.port ?? (bScheme == "https" ? 443 : 80)
        return aScheme == bScheme && aHost == bHost && aPort == bPort
    }
}
