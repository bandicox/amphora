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

/// Resumable HTTP downloader enforcing the same B3.1 invariants as Android's `Downloader.kt`:
/// - Strict HTTP 206 `Content-Range` validation (`bytes <offset>-<end>/<expectedSize>`).
/// - Rejects unexpected HTTP 206 when no `Range` header was sent.
/// - Enforces an absolute written-byte ceiling (`<= expectedSize`), aborting and deleting
///   the corrupt `.part` file immediately if a server sends excess bytes.
/// - Preserves valid `.part` files on cancellation for clean resume.
public final class ResumableDownloader: Sendable {
    public static let defaultUserAgent = "AmphoraKit-macOS/0.3"

    private let userAgent: String
    private let attempts: Int
    private let timeoutSeconds: TimeInterval

    public init(
        userAgent: String = ResumableDownloader.defaultUserAgent,
        attempts: Int = 3,
        timeoutSeconds: TimeInterval = 30
    ) {
        self.userAgent = userAgent
        self.attempts = max(1, attempts)
        self.timeoutSeconds = timeoutSeconds
    }

    public func download(
        urlString: String,
        to partUrl: URL,
        expectedSize: UInt64,
        onProgress: @escaping @Sendable (UInt64) -> Void = { _ in }
    ) async throws {
        guard let url = URL(string: urlString) else {
            throw DownloadError.invalidUrl(urlString)
        }
        try FileManager.default.createDirectory(
            at: partUrl.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )

        var lastError: Error?
        for attempt in 0..<attempts {
            try Task.checkCancellation()
            let existing = fileSize(partUrl)
            if existing == expectedSize && expectedSize > 0 {
                onProgress(expectedSize)
                return
            }
            if existing > expectedSize {
                try? FileManager.default.removeItem(at: partUrl)
            }
            let offset = fileSize(partUrl)

            do {
                try await attemptDownload(
                    url: url,
                    to: partUrl,
                    offset: offset,
                    expectedSize: expectedSize,
                    onProgress: onProgress
                )
                return
            } catch is CancellationError {
                throw CancellationError()
            } catch let err as DownloadError {
                // Non-retryable protocol / integrity / client errors fail immediately.
                switch err {
                case .invalidUrl, .invalidContentRange, .unexpectedPartialContent, .sizeOverflow:
                    throw err
                case let .httpStatus(code) where code >= 400 && code < 500 && code != 408 && code != 416 && code != 429:
                    throw err
                case let .httpStatus(code) where code == 416:
                    try? FileManager.default.removeItem(at: partUrl)
                    lastError = err
                default:
                    lastError = err
                }
            } catch {
                if (error as? URLError)?.code == .cancelled {
                    throw CancellationError()
                }
                lastError = error
            }

            if attempt + 1 < attempts {
                let delayNs = UInt64(1 << attempt) * 500_000_000
                try await Task.sleep(nanoseconds: delayNs)
            }
        }
        throw lastError ?? DownloadError.io("Download failed")
    }

    private func attemptDownload(
        url: URL,
        to partUrl: URL,
        offset: UInt64,
        expectedSize: UInt64,
        onProgress: @escaping @Sendable (UInt64) -> Void
    ) async throws {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeoutSeconds)
        request.httpMethod = "GET"
        request.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if offset > 0 {
            request.setValue("bytes=\(offset)-", forHTTPHeaderField: "Range")
        }

        let delegate = StreamingFileDelegate(
            partUrl: partUrl,
            requestedOffset: offset,
            expectedSize: expectedSize,
            onProgress: onProgress
        )
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeoutSeconds
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        let urlSession = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
        defer { urlSession.finishTasksAndInvalidate() }

        try await delegate.run(session: urlSession, request: request)
    }

    private func fileSize(_ url: URL) -> UInt64 {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = attrs[.size] as? NSNumber else {
            return 0
        }
        return size.uint64Value
    }
}

/// Validates HTTP 206 `Content-Range: bytes <start>-<end>/<total>` strictly against
/// `requestedOffset` and `expectedSize`.
internal func parseAndValidateContentRange(
    _ header: String?,
    requestedOffset: UInt64,
    expectedSize: UInt64
) throws {
    guard let raw = header?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
        throw DownloadError.invalidContentRange("missing Content-Range on HTTP 206")
    }
    // Format: bytes <start>-<end>/<total>
    guard raw.hasPrefix("bytes ") else {
        throw DownloadError.invalidContentRange(raw)
    }
    let rest = raw.dropFirst("bytes ".count)
    let slashParts = rest.split(separator: "/", omittingEmptySubsequences: false)
    guard slashParts.count == 2 else {
        throw DownloadError.invalidContentRange(raw)
    }
    let rangeParts = slashParts[0].split(separator: "-", omittingEmptySubsequences: false)
    guard rangeParts.count == 2,
          let start = UInt64(rangeParts[0]),
          let end = UInt64(rangeParts[1]),
          let total = UInt64(slashParts[1]) else {
        throw DownloadError.invalidContentRange(raw)
    }
    if start != requestedOffset {
        throw DownloadError.invalidContentRange("range start \(start) != requested offset \(requestedOffset)")
    }
    if end < start {
        throw DownloadError.invalidContentRange("range end \(end) < start \(start)")
    }
    if expectedSize > 0 {
        if total != expectedSize {
            throw DownloadError.invalidContentRange("range total \(total) != expected \(expectedSize)")
        }
        if end != expectedSize - 1 {
            throw DownloadError.invalidContentRange("range end \(end) != expected \(expectedSize - 1)")
        }
    }
}

private final class StreamingFileDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let partUrl: URL
    private let requestedOffset: UInt64
    private let expectedSize: UInt64
    private let onProgress: @Sendable (UInt64) -> Void

    private let lock = NSLock()
    private var continuation: CheckedContinuation<Void, Error>?
    private var activeTask: URLSessionDataTask?
    private var fileHandle: FileHandle?
    private var written: UInt64 = 0
    private var failedError: Error?
    private var deletePartOnError = false
    private var finished = false

    init(
        partUrl: URL,
        requestedOffset: UInt64,
        expectedSize: UInt64,
        onProgress: @escaping @Sendable (UInt64) -> Void
    ) {
        self.partUrl = partUrl
        self.requestedOffset = requestedOffset
        self.expectedSize = expectedSize
        self.onProgress = onProgress
    }

    func run(session: URLSession, request: URLRequest) async throws {
        let task = session.dataTask(with: request)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { cont in
                lock.lock()
                self.continuation = cont
                self.activeTask = task
                lock.unlock()
                if Task.isCancelled {
                    task.cancel()
                } else {
                    task.resume()
                }
            }
        } onCancel: {
            // L8: capture local `task` directly so pre-cancelled tasks cannot leak.
            task.cancel()
        }
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse else {
            failEarly(DownloadError.io("Non-HTTP response"), deletePart: false)
            completionHandler(.cancel)
            return
        }

        let code = http.statusCode
        let append: Bool
        if code == 206 {
            if requestedOffset == 0 {
                failEarly(DownloadError.unexpectedPartialContent, deletePart: true)
                completionHandler(.cancel)
                return
            }
            let contentRange = http.value(forHTTPHeaderField: "Content-Range")
            do {
                try parseAndValidateContentRange(
                    contentRange,
                    requestedOffset: requestedOffset,
                    expectedSize: expectedSize
                )
            } catch {
                failEarly(error, deletePart: true)
                completionHandler(.cancel)
                return
            }
            append = true
        } else if code == 200 {
            append = false
        } else {
            failEarly(DownloadError.httpStatus(code), deletePart: false)
            completionHandler(.cancel)
            return
        }

        let startOffset = append ? requestedOffset : 0
        if expectedSize > 0 && http.expectedContentLength > 0 {
            let remaining = expectedSize >= startOffset ? (expectedSize - startOffset) : 0
            if UInt64(http.expectedContentLength) > remaining {
                failEarly(
                    DownloadError.sizeOverflow(
                        expected: expectedSize,
                        actual: startOffset + UInt64(http.expectedContentLength)
                    ),
                    deletePart: true
                )
                completionHandler(.cancel)
                return
            }
        }

        do {
            let handle = try openFileHandle(append: append, offset: startOffset)
            lock.lock()
            self.fileHandle = handle
            self.written = startOffset
            lock.unlock()
            onProgress(startOffset)
            completionHandler(.allow)
        } catch {
            failEarly(DownloadError.io(error.localizedDescription), deletePart: false)
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        var abort = false
        var newWritten: UInt64 = 0
        lock.lock()
        if failedError != nil {
            lock.unlock()
            return
        }
        let nextTotal = written + UInt64(data.count)
        if expectedSize > 0 && nextTotal > expectedSize {
            failedError = DownloadError.sizeOverflow(expected: expectedSize, actual: nextTotal)
            deletePartOnError = true
            abort = true
        } else if let handle = fileHandle {
            do {
                try handle.write(contentsOf: data)
                written = nextTotal
                newWritten = nextTotal
            } catch {
                failedError = DownloadError.io(error.localizedDescription)
                abort = true
            }
        }
        lock.unlock()

        if abort {
            dataTask.cancel()
        } else {
            onProgress(newWritten)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        guard !finished, let cont = continuation else {
            lock.unlock()
            return
        }
        finished = true
        continuation = nil
        activeTask = nil
        let handle = fileHandle
        fileHandle = nil
        let customErr = failedError
        let shouldDelete = deletePartOnError
        let finalWritten = written
        lock.unlock()

        try? handle?.synchronize()
        try? handle?.close()
        if shouldDelete {
            try? FileManager.default.removeItem(at: partUrl)
        }

        if let customErr {
            cont.resume(throwing: customErr)
        } else if let error {
            cont.resume(throwing: error)
        } else if expectedSize > 0 && finalWritten != expectedSize {
            cont.resume(throwing: DownloadError.incompleteTransfer(expected: expectedSize, actual: finalWritten))
        } else {
            cont.resume(returning: ())
        }
    }

    private func failEarly(_ error: Error, deletePart: Bool) {
        lock.lock()
        if failedError == nil {
            failedError = error
            deletePartOnError = deletePart
        }
        lock.unlock()
    }

    private func openFileHandle(append: Bool, offset: UInt64) throws -> FileHandle {
        let fm = FileManager.default
        if !append || !fm.fileExists(atPath: partUrl.path) {
            fm.createFile(atPath: partUrl.path, contents: nil)
        }
        let handle = try FileHandle(forWritingTo: partUrl)
        if append {
            try handle.truncate(atOffset: offset)
            try handle.seek(toOffset: offset)
        } else {
            try handle.truncate(atOffset: 0)
            try handle.seek(toOffset: 0)
        }
        return handle
    }
}
