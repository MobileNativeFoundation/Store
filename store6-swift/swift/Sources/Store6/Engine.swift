import Foundation
@preconcurrency import Store6Kotlin

/// Calls the Kotlin engine with Swift's types and Swift's concurrency.
final class Engine: @unchecked Sendable {
    private let kotlin: StoreEngine
    private let signals: Signals

    init(app: any StoreDelegate, storage: StoreStorage, pushesAutomatically: Bool) {
        let kotlin = StoreEngine(
            delegate: app,
            directory: storage.name.map { StoreFolder(name: $0, parent: storage.directory) },
            pushesAutomatically: pushesAutomatically
        )
        self.kotlin = kotlin
        signals = Signals(watchesNetwork: pushesAutomatically) { kotlin.wake() }
    }

    func stream<Key: Encodable, Value>(
        _ key: Key,
        _ freshness: Freshness
    ) -> AsyncStream<StoreSnapshot<Value>> {
        observe { observer in
            do {
                return kotlin.stream(key: try json(of: key), policy: freshness.policy) {
                    observer($0.map(StoreSnapshot.init))
                }
            } catch {
                observer(StoreSnapshot(error: error))
                // This ends the stream when the store closes.
                return kotlin.pendingWrites { if $0 == nil { observer(nil) } }
            }
        }
    }

    func get<Key: Encodable, Value: Sendable>(_ key: Key, _ freshness: Freshness) async throws -> Value {
        let json = try json(of: key)
        return try await result { finish in
            kotlin.get(key: json, policy: freshness.policy) { value, failure in
                finish(failure.map { .failure($0.swiftError) } ?? .success(unboxed(value!)))
            }
        }
    }

    func invalidate(_ key: some Encodable) async throws {
        let json = try json(of: key)
        try await completion { kotlin.invalidate(key: json, completion: $0, fetchId: RunningFetch.id) }
    }

    func invalidateAll() async throws {
        try await completion { kotlin.invalidateAll(completion: $0, fetchId: RunningFetch.id) }
    }

    func clear(_ key: some Encodable) async throws {
        let json = try json(of: key)
        try await completion { kotlin.clear(key: json, completion: $0) }
    }

    func mutate(_ key: some Encodable, _ mutation: some StoreMutation) async throws {
        let json = try json(of: key)
        let change = EncodingAnswer { try encode(mutation) }
        guard let changeJSON = change.json else { throw StoreError.storage(change.problem ?? "") }
        try await completion {
            kotlin.mutate(key: json, change: Box(mutation), json: changeJSON, completion: $0)
        }
    }

    func pendingWrites<Key, Mutation>() -> AsyncStream<[PendingWrite<Key, Mutation>]>
    where Key: Decodable {
        observe { observer in
            kotlin.pendingWrites { writes in observer(writes?.compactMap(PendingWrite.init)) }
        }
    }

    func failedWrites<Key, Mutation>() -> AsyncStream<[FailedWrite<Key, Mutation>]>
    where Key: Decodable {
        observe { observer in
            kotlin.failedWrites { writes in observer(writes?.map(FailedWrite.init)) }
        }
    }

    func retry(_ id: String) async throws {
        try await completion { kotlin.retry(id: id, completion: $0) }
    }

    func discard(_ id: String) async throws {
        try await completion { kotlin.discard(id: id, completion: $0) }
    }

    func pushPendingWrites() async throws -> Bool {
        try await result { finish in
            kotlin.pushPendingWrites { isDone, failure in
                finish(failure.map { .failure($0.swiftError) } ?? .success(isDone.boolValue))
            }
        }
    }

    func reset() async throws {
        try await completion { kotlin.reset(completion: $0) }
    }

    func close() async {
        await withCheckedContinuation { continuation in
            kotlin.close { continuation.resume() }
        }
    }

    /// Closes the store without waiting for the end.
    func release() {
        kotlin.close {}
    }

    /// Returns a stream that ends when Kotlin sends nil, and stops observing when the app ends it.
    private func observe<Element: Sendable>(
        _ start: (_ observer: @escaping (Element?) -> Void) -> any Cancellation
    ) -> AsyncStream<Element> {
        AsyncStream(bufferingPolicy: .bufferingNewest(1)) { continuation in
            let observation = start { element in
                if let element { continuation.yield(element) } else { continuation.finish() }
            }
            continuation.onTermination = { _ in observation.cancel() }
        }
    }

    /// Waits for a call, and cancels it when the calling task is cancelled.
    private func result<Value: Sendable>(
        of start: (_ finish: @escaping (Result<Value, any Error>) -> Void) -> any Cancellation
    ) async throws -> Value {
        let call = Call()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                call.didStart(start { continuation.resume(with: $0) })
            }
        } onCancel: {
            call.cancel()
        }
    }

    /// Waits for a call, also if the calling task is cancelled.
    private func completion(
        of start: (_ finish: @escaping @Sendable (EngineFailure?) -> Void) -> Void
    ) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            start { failure in
                continuation.resume(with: failure.map { .failure($0.swiftError) } ?? .success(()))
            }
        }
    }
}

/// A call that can be cancelled before Kotlin has returned from starting it.
private final class Call: @unchecked Sendable {
    private let lock = NSLock()
    private var cancellation: (any Cancellation)?
    private var isCancelled = false

    func didStart(_ cancellation: any Cancellation) {
        let isCancelled = lock.withLock {
            self.cancellation = cancellation
            return self.isCancelled
        }
        if isCancelled { cancellation.cancel() }
    }

    func cancel() {
        let cancellation = lock.withLock {
            isCancelled = true
            return self.cancellation
        }
        cancellation?.cancel()
    }
}

private func json(of key: some Encodable) throws -> String {
    let answer = EncodingAnswer { try KeyEncoder.json(key) }
    guard let json = answer.json else { throw StoreError.storage(answer.problem ?? "") }
    return json
}

extension Freshness {
    fileprivate var policy: ReadPolicy {
        switch self {
        case .cachedOrFetch: return ReadPolicy.CachedOrFetch.shared
        case .maxAge(let seconds): return ReadPolicy.MaxAge(seconds: seconds)
        case .mustBeFresh: return ReadPolicy.MustBeFresh.shared
        case .staleIfError: return ReadPolicy.StaleIfError.shared
        case .localOnly: return ReadPolicy.LocalOnly.shared
        }
    }
}

extension StoreSnapshot {
    fileprivate init(_ snapshot: EngineSnapshot) {
        self.init(
            value: snapshot.value.map(unboxed),
            isMissing: snapshot.isMissing,
            isFetching: snapshot.isFetching,
            hasPendingWrites: snapshot.hasPendingWrites,
            fetchedAt: snapshot.fetchedAt.map { Date(milliseconds: $0.int64Value) },
            error: snapshot.failure?.swiftError
        )
    }
}

extension PendingWrite where Key: Decodable {
    fileprivate init?(_ write: EnginePendingWrite) {
        guard let key: Key = try? decode(write.key) else { return nil }
        self.init(
            id: write.id,
            key: key,
            mutation: unboxed(write.change),
            createdAt: Date(milliseconds: write.createdAt),
            failedAttempts: Int(write.failedAttempts)
        )
    }
}

extension FailedWrite where Key: Decodable {
    fileprivate init(_ write: EngineFailedWrite) {
        let reason: Reason
        switch write.reason {
        case .rejected: reason = .rejected(write.message)
        case .conflict: reason = .conflict
        case .notApplicable: reason = .notApplicable(write.message)
        default: reason = .unreadable
        }
        self.init(
            id: write.id,
            key: try? decode(write.key),
            mutation: write.change.map(unboxed),
            createdAt: Date(milliseconds: write.createdAt),
            failedAt: Date(milliseconds: write.failedAt),
            reason: reason
        )
    }
}

extension Date {
    /// Counts from 1970.
    fileprivate init(milliseconds: Int64) {
        self.init(timeIntervalSince1970: TimeInterval(milliseconds) / 1000)
    }
}
