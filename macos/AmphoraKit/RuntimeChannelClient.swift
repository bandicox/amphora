import Foundation

/// Outcome of driving an `amphora-core` `RuntimeChannelSession` over `URLSession`.
public struct ChannelSyncOutcome: Sendable, Equatable {
    public let status: ChannelSyncStatus
    public let statusCode: String
    public let manifest: ChannelRuntimeManifest?

    public init(status: ChannelSyncStatus, manifest: ChannelRuntimeManifest?) {
        self.status = status
        self.statusCode = channelSyncStatusCode(status: status)
        self.manifest = manifest
    }
}

/// Outcome of driving an `amphora-core` `FixesChannelSession` over `URLSession`.
public struct FixesSyncOutcome: Sendable, Equatable {
    public let status: ChannelSyncStatus
    public let statusCode: String
    public let snapshot: FixesSnapshot?

    public init(status: ChannelSyncStatus, snapshot: FixesSnapshot?) {
        self.status = status
        self.statusCode = channelSyncStatusCode(status: status)
        self.snapshot = snapshot
    }
}

/// Thin macOS `URLSession` transport adapter that drives `amphora-core`'s
/// Sans-I/O `RuntimeChannelSession` with strict byte-ceiling enforcement.
public final class RuntimeChannelClient: Sendable {
    public static let defaultUserAgent = "AmphoraKit-macOS/0.3"
    public static let defaultTimeoutSeconds: TimeInterval = 10

    private let userAgent: String
    private let timeoutSeconds: TimeInterval

    public init(
        userAgent: String = RuntimeChannelClient.defaultUserAgent,
        timeoutSeconds: TimeInterval = RuntimeChannelClient.defaultTimeoutSeconds
    ) {
        self.userAgent = userAgent
        self.timeoutSeconds = timeoutSeconds
    }

    public func sync(
        baseUrl: String?,
        channelDir: String,
        target: RuntimeTarget = .macosArm64Darwin,
        protocolVersion: UInt32 = 1,
        trustedKeys: [TrustedPublicKey] = defaultTrustedPublicKeys(),
        force: Bool = true,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0)
    ) async -> ChannelSyncOutcome {
        let session = RuntimeChannelSession(
            config: ChannelSyncConfig(
                baseUrl: baseUrl,
                channelDir: channelDir,
                target: target,
                protocol: protocolVersion,
                trustedKeys: trustedKeys,
                force: force
            )
        )
        var step = session.begin(nowMs: nowMs)
        while case let .fetch(request) = step {
            do {
                let response = try await boundedGet(urlString: request.url, maxBytes: request.maxBytes)
                step = session.advance(response: response, nowMs: nowMs)
            } catch is CancellationError {
                // L13: never record an error backoff when the caller cancels sync.
                return ChannelSyncOutcome(status: .error(reason: "cancelled"), manifest: nil)
            } catch let urlError as URLError where urlError.code == .cancelled || Task.isCancelled {
                // N3: URLSession reports task cancellation as URLError(.cancelled).
                return ChannelSyncOutcome(status: .error(reason: "cancelled"), manifest: nil)
            } catch {
                if Task.isCancelled {
                    return ChannelSyncOutcome(status: .error(reason: "cancelled"), manifest: nil)
                }
                step = session.failTransport(reason: error.localizedDescription, nowMs: nowMs)
            }
        }
        guard case let .done(status, manifest) = step else {
            return ChannelSyncOutcome(status: .error(reason: "unexpected channel state"), manifest: nil)
        }
        return ChannelSyncOutcome(status: status, manifest: manifest)
    }

    public func syncFixes(
        baseUrl: String?,
        fixesDir: String,
        target: RuntimeTarget = .macosArm64Darwin,
        trustedKeys: [TrustedPublicKey] = defaultTrustedPublicKeys(),
        minChannelSeq: UInt32 = 0,
        force: Bool = false,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0)
    ) async -> FixesSyncOutcome {
        let session = FixesChannelSession(
            config: FixesSyncConfig(
                baseUrl: baseUrl,
                fixesDir: fixesDir,
                target: target,
                trustedKeys: trustedKeys,
                minChannelSeq: minChannelSeq,
                force: force
            )
        )
        var step = session.begin(nowMs: nowMs)
        while case let .fetch(request) = step {
            do {
                let response = try await boundedGet(urlString: request.url, maxBytes: request.maxBytes)
                step = session.advance(response: response, nowMs: nowMs)
            } catch is CancellationError {
                return FixesSyncOutcome(status: .error(reason: "cancelled"), snapshot: nil)
            } catch let urlError as URLError where urlError.code == .cancelled || Task.isCancelled {
                return FixesSyncOutcome(status: .error(reason: "cancelled"), snapshot: nil)
            } catch {
                if Task.isCancelled {
                    return FixesSyncOutcome(status: .error(reason: "cancelled"), snapshot: nil)
                }
                step = session.failTransport(reason: error.localizedDescription, nowMs: nowMs)
            }
        }
        guard case let .done(status, snapshot) = step else {
            return FixesSyncOutcome(status: .error(reason: "unexpected fixes channel state"), snapshot: nil)
        }
        return FixesSyncOutcome(status: status, snapshot: snapshot)
    }

    /// Performs an HTTP GET enforcing a hard `maxBytes` ceiling while streaming.
    public func boundedGet(urlString: String, maxBytes: UInt64) async throws -> HttpGetResponse {
        guard let url = URL(string: urlString) else {
            throw URLError(.badURL)
        }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeoutSeconds)
        request.httpMethod = "GET"
        request.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")

        let delegate = BoundedMemoryDelegate(maxBytes: maxBytes)
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeoutSeconds
        config.timeoutIntervalForResource = max(timeoutSeconds * 2, 20)
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        let urlSession = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
        defer { urlSession.finishTasksAndInvalidate() }

        return try await delegate.run(session: urlSession, request: request)
    }
}

private enum BoundedGetError: LocalizedError {
    case nonHttpResponse
    case responseTooLarge(limit: UInt64)

    var errorDescription: String? {
        switch self {
        case .nonHttpResponse:
            return "Expected HTTP response"
        case let .responseTooLarge(limit):
            return "Channel response exceeds \(limit) bytes"
        }
    }
}

private final class BoundedMemoryDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let maxBytes: UInt64
    private let lock = NSLock()
    private var continuation: CheckedContinuation<HttpGetResponse, Error>?
    private var activeTask: URLSessionDataTask?
    private var statusCode: UInt16 = 0
    private var buffer = Data()
    private var failedError: Error?
    private var finished = false

    init(maxBytes: UInt64) {
        self.maxBytes = maxBytes
    }

    func run(session: URLSession, request: URLRequest) async throws -> HttpGetResponse {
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
            // L8: capture local `task` directly so cancellation before continuation body runs still cancels.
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
            lock.lock()
            failedError = BoundedGetError.nonHttpResponse
            lock.unlock()
            completionHandler(.cancel)
            return
        }
        let expected = http.expectedContentLength
        if expected > 0 && UInt64(expected) > maxBytes {
            lock.lock()
            failedError = BoundedGetError.responseTooLarge(limit: maxBytes)
            lock.unlock()
            completionHandler(.cancel)
            return
        }
        lock.lock()
        statusCode = UInt16(clamping: http.statusCode)
        lock.unlock()
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        var exceeded = false
        lock.lock()
        if UInt64(buffer.count) + UInt64(data.count) > maxBytes {
            failedError = BoundedGetError.responseTooLarge(limit: maxBytes)
            exceeded = true
        } else {
            buffer.append(data)
        }
        lock.unlock()
        if exceeded {
            dataTask.cancel()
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
        let customErr = failedError
        let code = statusCode
        let body = buffer
        lock.unlock()

        if let customErr {
            cont.resume(throwing: customErr)
        } else if let error {
            cont.resume(throwing: error)
        } else {
            cont.resume(returning: HttpGetResponse(statusCode: code, body: body))
        }
    }
}
