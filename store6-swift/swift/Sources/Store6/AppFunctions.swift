import Foundation
@preconcurrency import Store6Kotlin

/// Calls the app's functions for the Kotlin engine, and encodes the app's types.
final class AppFunctions<Key, Mutation>: NSObject, StoreDelegate, @unchecked Sendable
where Key: Codable & Hashable & Sendable, Mutation: StoreMutation {
    typealias Value = Mutation.Value
    typealias Fetch = @Sendable (Key, String?) async throws -> FetchResult<Value>
    typealias Push = @Sendable (PushRequest<Key, Mutation>) async throws -> PushResult<Key, Value>

    private let fetchValue: Fetch
    private let pushChange: Push

    init(fetch: @escaping Fetch, push: @escaping Push) {
        fetchValue = fetch
        pushChange = push
    }

    func fetch(
        key: String,
        etag: String?,
        fetchId: Int64,
        completion: @escaping (FetchAnswer) -> Void
    ) -> any Cancellation {
        answer(completion) { [fetchValue] in
            do {
                let key: Key = try decode(key)
                let result = try await RunningFetch.$id.withValue(fetchId) { try await fetchValue(key, etag) }
                switch result {
                case .value(let value, let etag): return FetchAnswer.Value(value: Box(value), etag: etag)
                case .notModified: return FetchAnswer.NotModified.shared
                case .missing: return FetchAnswer.Missing.shared
                }
            } catch {
                return FetchAnswer.Failed(failure: EngineFailure(error))
            }
        }
    }

    func push(
        request: EngineRequest,
        completion: @escaping (PushAnswer) -> Void
    ) -> any Cancellation {
        answer(completion) { [pushChange] in
            do {
                let request = PushRequest<Key, Mutation>(
                    key: try decode(request.key),
                    mutation: unboxed(request.change),
                    base: request.base.map(unboxed),
                    value: request.value.map(unboxed),
                    etag: request.etag,
                    idempotencyKey: request.idempotencyKey,
                    attempt: Int(request.attempt)
                )
                switch try await pushChange(request) {
                case .saved(let value, let etag, let key):
                    let key = key.map { key in EncodingAnswer { try KeyEncoder.json(key) } }
                    return PushAnswer.Saved(value: Box(value), etag: etag, key: key)
                case .deleted: return PushAnswer.Deleted.shared
                case .conflict: return PushAnswer.Conflict.shared
                case .rejected(let reason): return PushAnswer.Rejected(reason: reason)
                }
            } catch {
                return PushAnswer.Failed(failure: EngineFailure(error))
            }
        }
    }

    func canDecodeKey(json: String) -> Bool { (try? decode(json) as Key) != nil }

    func encodeValue(value: Any) -> EncodingAnswer {
        EncodingAnswer { try encode(unboxed(value) as Value) }
    }

    func decodeValue(json: String) -> Any? { (try? decode(json) as Value).map(Box.init) }

    func areEqual(first: Any, second: Any) -> Bool { unboxed(first) as Value == unboxed(second) }

    func decodeChange(json: String) -> Any? { (try? decode(json) as Mutation).map(Box.init) }

    func apply(change: Any, value: Any?) -> ApplyAnswer {
        do {
            let result = try (unboxed(change) as Mutation).apply(to: value.map(unboxed))
            return ApplyAnswer(value: result.map(Box.init), failure: nil)
        } catch {
            return ApplyAnswer(value: nil, failure: EngineFailure(error))
        }
    }

    func beginActivity() -> any Cancellation { BackgroundActivity() }
}

/// The mutation type of a store that accepts no changes.
struct NoMutation<Value>: StoreMutation where Value: Codable & Equatable & Sendable {
    private init() {}

    func apply(to value: Value?) -> Value? { value }
}

/// Carries a Swift value through Kotlin, which would convert some types to its own.
final class Box<Content>: NSObject, @unchecked Sendable {
    let content: Content

    init(_ content: Content) { self.content = content }
}

func unboxed<Content>(_ object: Any) -> Content { (object as! Box<Content>).content }

func encode(_ value: some Encodable) throws -> String {
    let encoder = JSONEncoder()
    // The engine compares values as text before it decodes them.
    encoder.outputFormatting = .sortedKeys
    return String(decoding: try encoder.encode(value), as: UTF8.self)
}

func decode<Value: Decodable>(_ json: String) throws -> Value {
    try JSONDecoder().decode(Value.self, from: Data(json.utf8))
}

/// The fetch whose closure the current task runs. Lets the store recognize a closure that invalidates the
/// value that it fetches.
enum RunningFetch {
    /// The id from Kotlin, or 0 outside a `fetch` closure.
    @TaskLocal static var id: Int64 = 0
}

/// Calls a function of the app in a new task, and hands its answer to Kotlin.
private func answer<Answer>(
    _ completion: @escaping (Answer) -> Void,
    _ function: @escaping @Sendable () async -> Answer
) -> any Cancellation {
    let completion = Box(completion)
    return RunningTask(Task { completion.content(await function()) })
}

private final class RunningTask: NSObject, Cancellation {
    private let task: Task<Void, Never>

    init(_ task: Task<Void, Never>) { self.task = task }

    func cancel() { task.cancel() }
}

extension EncodingAnswer {
    convenience init(_ encode: () throws -> String) {
        do {
            self.init(json: try encode(), problem: nil)
        } catch {
            self.init(json: nil, problem: String(describing: error))
        }
    }
}

extension EngineFailure {
    /// Describes an error of the app.
    convenience init(_ error: any Error) {
        self.init(kind: .app, message: error.localizedDescription, error: Box(error))
    }

    /// The error that the app receives.
    var swiftError: any Error {
        switch kind {
        case .app: return unboxed(error!)
        case .missing: return StoreError.missing
        case .damaged: return StoreError.damaged
        case .closed: return StoreError.closed
        case .cancelled: return CancellationError()
        default: return StoreError.storage(message)
        }
    }
}
