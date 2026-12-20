import Foundation

/// Errors raised by `ResumableDownloader`.
public enum DownloadError: Error, LocalizedError, Equatable, Sendable {
    case invalidUrl(String)
    case httpStatus(Int)
    case invalidContentRange(String)
    case unexpectedPartialContent
    case sizeOverflow(expected: UInt64, actual: UInt64)
    case incompleteTransfer(expected: UInt64, actual: UInt64)
    case io(String)

    public var errorDescription: String? {
        switch self {
        case let .invalidUrl(u): return "Invalid download URL: \(u)"
        case let .httpStatus(code): return "Server returned HTTP \(code)"
        case let .invalidContentRange(detail): return "Invalid Content-Range header: \(detail)"
        case .unexpectedPartialContent: return "Server returned HTTP 206 without a Range request"
        case let .sizeOverflow(expected, actual):
            return "Download exceeded expected size (\(actual) > \(expected) bytes)"
        case let .incompleteTransfer(expected, actual):
            return "Incomplete download (\(actual) of \(expected) bytes)"
        case let .io(reason): return reason
        }
    }
}

/// Thin macOS `URLSession` host adapter over `amphora-core` Stage T (`downloadFile`).
///
/// All HTTP 206 `Content-Range` parsing, written-byte ceiling enforcement, `.part`
/// resume accounting, retry/backoff, and source failover live in `amphora-core`.
public final class ResumableDownloader: Sendable {
    public static let defaultUserAgent = "AmphoraKit-macOS/0.3"

    private let userAgent: String
    private let attempts: Int
    private let timeoutSeconds: TimeInterval
    private let baseBackoffMs: UInt64

    public init(
        userAgent: String = ResumableDownloader.defaultUserAgent,
        attempts: Int = 3,
        timeoutSeconds: TimeInterval = 30,
        baseBackoffMs: UInt64 = 500
    ) {
        self.userAgent = userAgent
        self.attempts = max(1, attempts)
        self.timeoutSeconds = timeoutSeconds
        self.baseBackoffMs = baseBackoffMs
    }

    public func download(
        urlString: String,
        to partUrl: URL,
        expectedSize: UInt64,
        onProgress: @escaping @Sendable (UInt64) -> Void = { _ in }
    ) async throws {
        guard URL(string: urlString) != nil else {
            throw DownloadError.invalidUrl(urlString)
        }
        try Task.checkCancellation()
        if expectedSize == 0 {
            try FileManager.default.createDirectory(
                at: partUrl.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try Data().write(to: partUrl)
            onProgress(0)
            return
        }

        let cancelToken = CancelToken()
        let fetcher = URLSessionByteFetcher(userAgent: userAgent, timeoutSeconds: timeoutSeconds)
        defer { fetcher.close() }
        let observer = ProgressTransferObserver(onProgress: onProgress)
        let spec = FileDownloadSpec(
            sources: [TransferSource(id: "primary", baseUrl: "", urlQuery: "", headers: [], weight: 1)],
            urlPath: urlString,
            partPath: partUrl.path,
            expectedSize: expectedSize,
            maxDownloadBytes: expectedSize,
            limits: TransferLimits(
                maxConcurrency: 1,
                maxAttempts: UInt32(attempts),
                baseBackoffMs: baseBackoffMs,
                maxBackoffMs: 8_000,
                maxBytesPerSec: 0,
                minFreeBytes: 0,
                availableBytes: nil
            )
        )

        do {
            try await withTaskCancellationHandler {
                _ = try await Task.detached(priority: .userInitiated) {
                    try downloadFile(spec: spec, fetcher: fetcher, observer: observer, cancel: cancelToken)
                }.value
            } onCancel: {
                cancelToken.cancel()
                fetcher.cancelActive()
            }
        } catch let err as TransferError {
            throw mapTransferError(err)
        }
    }

    private func mapTransferError(_ error: TransferError) -> Error {
        switch error {
        case .Cancelled:
            return CancellationError()
        case let .InvalidSpec(reason):
            return DownloadError.invalidUrl(reason)
        case let .HttpStatus(status, _, _, _):
            return DownloadError.httpStatus(Int(status))
        case let .InvalidContentRange(detail):
            return DownloadError.invalidContentRange(detail)
        case .UnexpectedPartialContent:
            return DownloadError.unexpectedPartialContent
        case let .SizeOverflow(expected, actual):
            return DownloadError.sizeOverflow(expected: expected, actual: actual)
        case let .IncompleteTransfer(expected, actual):
            return DownloadError.incompleteTransfer(expected: expected, actual: actual)
        default:
            return DownloadError.io(error.localizedDescription)
        }
    }
}

/// Pure macOS `URLSession` implementation of `amphora-core`'s `ByteFetcher`.
///
/// Shares a single ephemeral `URLSession` across requests for HTTP keep-alive and TLS
/// session reuse, multiplexing concurrent worker calls (e.g. `TransferSession.runWorker`)
/// by `task.taskIdentifier`. Validates every redirect against HTTPS / strict loopback HTTP
/// and cooperatively polls `CancelToken` so stalled fetches abort promptly.
public final class URLSessionByteFetcher: ByteFetcher, @unchecked Sendable {
    static let forbiddenTransferHeaders: Set<String> = [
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
        "range",
    ]
    private let userAgent: String
    private let timeoutSeconds: TimeInterval
    private let router = SessionRouterDelegate()
    private let session: URLSession
    private let lock = NSLock()
    private var activeTasks: [Int: URLSessionDataTask] = [:]
    private var closed = false

    public init(
        userAgent: String = ResumableDownloader.defaultUserAgent,
        timeoutSeconds: TimeInterval = 30
    ) {
        self.userAgent = userAgent
        self.timeoutSeconds = timeoutSeconds
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeoutSeconds
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.httpMaximumConnectionsPerHost = 24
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

    public func cancelActive() {
        lock.lock()
        let tasks = Array(activeTasks.values)
        lock.unlock()
        for task in tasks {
            task.cancel()
        }
    }

    public func fetch(request: FetchRequest, sink: TransferStreamSink, cancel: CancelToken) throws {
        if cancel.isCancelled() {
            throw TransferError.Cancelled
        }
        guard let url = URL(string: request.url) else {
            throw TransferError.InvalidSpec(reason: "Invalid URL: \(request.url)")
        }
        guard SessionRouterDelegate.isAllowedTransferURL(
            url,
            previousScheme: nil,
            allowedDomains: request.allowedDomains,
            allowLoopbackTest: request.allowLoopbackTest
        ) else {
            throw TransferError.InvalidSpec(reason: "Blocked transfer URL outside allowed domains: \(request.url)")
        }

        var urlRequest = URLRequest(
            url: url,
            cachePolicy: .reloadIgnoringLocalCacheData,
            timeoutInterval: timeoutSeconds
        )
        urlRequest.httpMethod = "GET"
        urlRequest.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        for header in request.headers {
            let lower = header.name.lowercased()
            if URLSessionByteFetcher.forbiddenTransferHeaders.contains(lower) {
                continue
            }
            urlRequest.setValue(header.value, forHTTPHeaderField: header.name)
        }
        urlRequest.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if let range = request.range {
            let endPart = range.endInclusive.map(String.init) ?? ""
            urlRequest.setValue("bytes=\(range.start)-\(endPart)", forHTTPHeaderField: "Range")
        }

        lock.lock()
        let isClosed = closed
        lock.unlock()
        if isClosed {
            throw TransferError.Cancelled
        }

        let task = session.dataTask(with: urlRequest)
        let taskId = task.taskIdentifier
        let context = TaskStreamContext(
            sink: sink,
            cancel: cancel,
            allowedDomains: request.allowedDomains,
            allowLoopbackTest: request.allowLoopbackTest
        )
        router.register(taskId: taskId, context: context)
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
            throw TransferError.Cancelled
        }
        task.resume()
        try context.waitForCompletion(task: task)
    }
}

private final class ProgressTransferObserver: TransferObserver, @unchecked Sendable {
    private let onProgressCallback: @Sendable (UInt64) -> Void

    init(onProgress: @escaping @Sendable (UInt64) -> Void) {
        self.onProgressCallback = onProgress
    }

    func onProgress(progress: TransferProgress) {
        onProgressCallback(progress.bytesDone)
    }

    func onSourceAuthExpired(sourceId: String) -> TransferSource? {
        nil
    }
}

private final class TaskStreamContext: @unchecked Sendable {
    let sink: TransferStreamSink
    let cancel: CancelToken
    let allowedDomains: [String]?
    let allowLoopbackTest: Bool
    private let semaphore = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var recordedError: Error?
    private var finished = false
    private var redirectCount = 0

    init(sink: TransferStreamSink, cancel: CancelToken, allowedDomains: [String]?, allowLoopbackTest: Bool) {
        self.sink = sink
        self.cancel = cancel
        self.allowedDomains = allowedDomains
        self.allowLoopbackTest = allowLoopbackTest
    }

    func incrementRedirects() -> Int {
        lock.lock()
        redirectCount += 1
        let count = redirectCount
        lock.unlock()
        return count
    }

    func recordIfNil(_ error: Error) {
        lock.lock()
        if recordedError == nil {
            recordedError = error
        }
        lock.unlock()
    }

    func hasRecordedError() -> Bool {
        lock.lock()
        let has = recordedError != nil
        lock.unlock()
        return has
    }

    func finish(withError error: Error?) {
        lock.lock()
        if recordedError == nil, let error {
            if cancel.isCancelled() || (error as? URLError)?.code == .cancelled {
                recordedError = TransferError.Cancelled
            } else {
                recordedError = TransferError.Io(reason: error.localizedDescription)
            }
        }
        let shouldSignal = !finished
        finished = true
        lock.unlock()
        if shouldSignal {
            semaphore.signal()
        }
    }

    func waitForCompletion(task: URLSessionDataTask) throws {
        while true {
            if semaphore.wait(timeout: .now() + .milliseconds(50)) == .success {
                break
            }
            if cancel.isCancelled() {
                recordIfNil(TransferError.Cancelled)
                task.cancel()
                _ = semaphore.wait(timeout: .now() + .milliseconds(200))
                throw TransferError.Cancelled
            }
        }
        lock.lock()
        let err = recordedError
        lock.unlock()
        if let err {
            throw err
        }
    }
}

private final class SessionRouterDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private static let maxRedirects = 5
    private let lock = NSLock()
    private var contexts: [Int: TaskStreamContext] = [:]

    func register(taskId: Int, context: TaskStreamContext) {
        lock.lock()
        contexts[taskId] = context
        lock.unlock()
    }

    func unregister(taskId: Int) {
        lock.lock()
        contexts.removeValue(forKey: taskId)
        lock.unlock()
    }

    private func context(for task: URLSessionTask) -> TaskStreamContext? {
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
            ctx.recordIfNil(TransferError.Cancelled)
            completionHandler(nil)
            task.cancel()
            return
        }
        if ctx.incrementRedirects() > Self.maxRedirects {
            ctx.recordIfNil(TransferError.Io(reason: "Too many redirects (>\(Self.maxRedirects))"))
            completionHandler(nil)
            task.cancel()
            return
        }
        let previousUrl = response.url ?? task.currentRequest?.url ?? task.originalRequest?.url
        guard let nextUrl = request.url,
              Self.isAllowedTransferURL(
                  nextUrl,
                  previousScheme: previousUrl?.scheme,
                  allowedDomains: ctx.allowedDomains,
                  allowLoopbackTest: ctx.allowLoopbackTest
              )
        else {
            let desc = request.url?.absoluteString ?? "<nil>"
            ctx.recordIfNil(TransferError.InvalidSpec(reason: "Blocked redirect URL: \(desc)"))
            completionHandler(nil)
            task.cancel()
            return
        }
        var nextRequest = request
        if let prev = previousUrl, !Self.sameAuthority(prev, nextUrl) {
            nextRequest.setValue(nil, forHTTPHeaderField: "Authorization")
            nextRequest.setValue(nil, forHTTPHeaderField: "Proxy-Authorization")
            nextRequest.setValue(nil, forHTTPHeaderField: "Cookie")
        }
        completionHandler(nextRequest)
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
        if ctx.hasRecordedError() {
            completionHandler(.cancel)
            return
        }
        guard let http = response as? HTTPURLResponse else {
            ctx.recordIfNil(TransferError.Io(reason: "Non-HTTP response"))
            completionHandler(.cancel)
            return
        }
        let status = UInt16(clamping: http.statusCode)
        let contentLength: UInt64? = http.expectedContentLength >= 0 ? UInt64(http.expectedContentLength) : nil
        let contentRange = http.value(forHTTPHeaderField: "Content-Range")
        let retryAfterSecs: UInt32? = http
            .value(forHTTPHeaderField: "Retry-After")
            .flatMap { UInt32($0.trimmingCharacters(in: .whitespacesAndNewlines)) }
        do {
            try ctx.sink.onResponse(
                status: status,
                contentLength: contentLength,
                contentRange: contentRange,
                retryAfterSecs: retryAfterSecs
            )
            completionHandler(.allow)
        } catch {
            ctx.recordIfNil(error)
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let ctx = context(for: dataTask) else {
            dataTask.cancel()
            return
        }
        if ctx.cancel.isCancelled() {
            ctx.recordIfNil(TransferError.Cancelled)
            dataTask.cancel()
            return
        }
        do {
            try ctx.sink.write(chunk: data)
        } catch {
            ctx.recordIfNil(error)
            dataTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        context(for: task)?.finish(withError: error)
    }

    static func isAllowedTransferURL(
        _ url: URL,
        previousScheme: String?,
        allowedDomains: [String]?,
        allowLoopbackTest: Bool
    ) -> Bool {
        if url.absoluteString.contains("\\") || url.user != nil || url.password != nil {
            return false
        }
        guard let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased(),
              !host.isEmpty,
              !host.hasSuffix(".")
        else {
            return false
        }
        if previousScheme?.lowercased() == "https", scheme != "https" {
            return false
        }
        let isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
        if let allowedDomains {
            switch scheme {
            case "https":
                return (allowLoopbackTest && isLoopback)
                    || allowedDomains.contains { domainMatches(host: host, pattern: $0) }
            case "http":
                return allowLoopbackTest && isLoopback
            default:
                return false
            }
        }
        switch scheme {
        case "https":
            return true
        case "http":
            return isLoopback
        default:
            return false
        }
    }

    private static func domainMatches(host: String, pattern: String) -> Bool {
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
