import Foundation

/// A change to one value. Declare one type per store, usually an enum with a case for each change.
///
/// The store saves unsent changes with `Codable`, so an app update must still be able to decode the
/// changes that an older version queued.
public protocol StoreMutation: Codable, Sendable {
    associatedtype Value: Codable & Equatable & Sendable

    /// Returns the value after this change.
    ///
    /// The store calls this function to show the change before the server has it, and again each time
    /// it fetches a new value. It must depend only on its input, and it must be fast.
    ///
    /// - Parameter value: The current value, or `nil` if the server has none or the device hasn't
    ///   loaded it. It can already contain this change if the server's answer hasn't arrived.
    /// - Returns: The new value, or `nil` to delete it. If `value` is `nil` too, nothing changes on the
    ///   device. The store sends the change in every case, except that after a conflict, a result that
    ///   equals the server's value ends the write.
    /// - Throws: An error if the change can't be applied to this value. In
    ///   ``MutationStore/mutate(_:_:)``, the change isn't queued then. For a new server value, the store
    ///   shows that value without the change, and the write fails when it is due to be sent.
    func apply(to value: Value?) throws -> Value?
}

/// A ``Store`` that also accepts changes, shows them immediately and sends them to the server.
///
/// Unsent changes stay on the device across restarts. The store sends the changes of one key in
/// order. It promises no order between keys.
public final class MutationStore<Key, Mutation>: Store<Key, Mutation.Value>, @unchecked Sendable
where Key: Codable & Hashable & Sendable, Mutation: StoreMutation {
    /// This initializer isn't an override, so that the class doesn't inherit those without `push`.
    private init(sendingChangesWith engine: Engine) {
        super.init(engine: engine)
    }

    /// Creates a store for values that the app can change.
    ///
    /// - Parameters:
    ///   - storage: Where the store saves its values and unsent changes.
    ///   - pushesAutomatically: Whether the store sends changes by itself: when it is created, after
    ///     each ``mutate(_:_:)``, when the app comes to the foreground, and when the network returns or
    ///     changes. After a failure, it waits for 30 seconds before it tries again, and longer after
    ///     each further failure, up to 1 hour. Five conflicts of one change in a row count as a failure.
    ///     A new change doesn't end this delay. If `false`, the store sends only in
    ///     ``pushPendingWrites()``.
    ///   - fetch: Returns the server's value for a key, or `nil` if the server has no such value or the
    ///     user can't read it anymore. After a conflict, the store sends no other change until `fetch`
    ///     succeeds.
    ///   - push: Sends one change. The store calls it for one change at a time. Throw an error if the
    ///     change must be sent again later. Until then, the store sends no other change.
    ///
    /// `fetch` and `push` must not wait for ``pushPendingWrites()``, ``Store/reset()`` or
    /// ``Store/close()``, because these functions wait for them to end.
    public convenience init(
        storage: StoreStorage,
        pushesAutomatically: Bool = true,
        fetch: @escaping @Sendable (_ key: Key) async throws -> Mutation.Value?,
        push: @escaping @Sendable (PushRequest<Key, Mutation>) async throws
            -> PushResult<Key, Mutation.Value>
    ) {
        self.init(
            storage: storage,
            pushesAutomatically: pushesAutomatically,
            fetch: { key, _ in try await fetch(key).map { .value($0) } ?? .missing },
            push: push
        )
    }

    /// Creates a store for values that the app can change, with conditional fetches.
    ///
    /// `fetch` receives the ETag of the value on the device. See ``Store/init(storage:fetch:)``.
    public convenience init(
        storage: StoreStorage,
        pushesAutomatically: Bool = true,
        fetch: @escaping @Sendable (_ key: Key, _ etag: String?) async throws
            -> FetchResult<Mutation.Value>,
        push: @escaping @Sendable (PushRequest<Key, Mutation>) async throws
            -> PushResult<Key, Mutation.Value>
    ) {
        let app = AppFunctions<Key, Mutation>(fetch: fetch, push: push)
        self.init(
            sendingChangesWith: Engine(app: app, storage: storage, pushesAutomatically: pushesAutomatically)
        )
    }

    /// Changes a value on the device and queues the change for the server.
    ///
    /// Returns when the change is saved on the device. Cancelling the task doesn't undo it.
    ///
    /// - Throws: The error that ``StoreMutation/apply(to:)`` threw, or ``StoreError``. The change
    ///   isn't queued then.
    public func mutate(_ key: Key, _ mutation: Mutation) async throws {
        try await engine.mutate(key, mutation)
    }

    /// Observes the changes that the server hasn't accepted yet, oldest first.
    ///
    /// The stream starts with the current list. It yields nothing while the store can't open its
    /// file.
    public func pendingWrites() -> AsyncStream<[PendingWrite<Key, Mutation>]> {
        engine.pendingWrites()
    }

    /// Observes the changes that the store gave up on, oldest first.
    ///
    /// Values no longer include these changes. They stay on the device until ``retry(_:)``,
    /// ``discard(_:)`` or ``Store/reset()``. The stream works like ``pendingWrites()``.
    public func failedWrites() -> AsyncStream<[FailedWrite<Key, Mutation>]> {
        engine.failedWrites()
    }

    /// Queues a failed write again, after all pending ones. The server receives it with a new
    /// idempotency key.
    ///
    /// A write that failed as ``FailedWrite/Reason/unreadable`` can have reached the server before. The
    /// server then applies it twice.
    ///
    /// - Throws: ``StoreError``, also if the write's `key` or `mutation` is `nil`.
    public func retry(_ write: FailedWrite<Key, Mutation>) async throws {
        try await engine.retry(write.id)
    }

    /// Deletes a failed write. If the server may have accepted the change, this also marks the value as
    /// out of date.
    ///
    /// - Throws: ``StoreError``.
    public func discard(_ write: FailedWrite<Key, Mutation>) async throws {
        try await engine.discard(write.id)
    }

    /// Sends the pending writes now, also if a delay after a failure isn't over. Stops when none is
    /// left, when `push` throws an error, after five conflicts of one change in a row, or when the store
    /// can't fetch the values that the remaining writes need.
    ///
    /// Call it for a "Sync now" button or in the app's own background task. Cancelling the task
    /// cancels the running `push`, and the store sends that change again later.
    ///
    /// - Returns: Whether no pending writes are left. Failed writes don't count.
    /// - Throws: ``StoreError`` or `CancellationError`. The error of `push` isn't thrown here.
    @discardableResult
    public func pushPendingWrites() async throws -> Bool {
        try await engine.pushPendingWrites()
    }
}

/// One change for the app's `push` function to send.
public struct PushRequest<Key: Sendable, Mutation: StoreMutation>: Sendable {
    /// The key to change.
    public let key: Key

    /// The change.
    public let mutation: Mutation

    /// The server's value that the change starts from: the newest one that the device had when the store
    /// sent this request for the first time. `nil` if it had none.
    public let base: Mutation.Value?

    /// The value after the change, or `nil` if there is none.
    public let value: Mutation.Value?

    /// The ETag of `base`, for an `If-Match` header. `nil` if the server's answer had none.
    public let etag: String?

    /// Identifies this request. It is the same each time the store sends this request again, so a
    /// server that remembers it can apply the change once. After a conflict, the store sends a new
    /// request with a new key.
    public let idempotencyKey: String

    /// 1 plus the number of times that sending this request has failed. Tries without a network
    /// count. A try that was cancelled, or that ended with the app, doesn't. After a conflict, the
    /// store sends a new request.
    public let attempt: Int

    public init(
        key: Key,
        mutation: Mutation,
        base: Mutation.Value?,
        value: Mutation.Value?,
        etag: String? = nil,
        idempotencyKey: String,
        attempt: Int = 1
    ) {
        self.key = key
        self.mutation = mutation
        self.base = base
        self.value = value
        self.etag = etag
        self.idempotencyKey = idempotencyKey
        self.attempt = attempt
    }
}

/// The server's answer to a change.
public enum PushResult<Key: Sendable, Value: Sendable>: Sendable {
    /// The server accepted the change and has this value now.
    ///
    /// Set `key` if the server gave a new value its own key. The store then uses that key for reads
    /// and queued writes of the old one.
    ///
    /// If the store can't encode the value or use the key, the write is done all the same, and the
    /// store marks its own value as out of date.
    case saved(Value, etag: String? = nil, key: Key? = nil)

    /// The server accepted the change, and the value no longer exists. Every later fetch of the key
    /// must report that it is missing, unless another client creates the value again.
    case deleted

    /// The server's value is no longer `base`. It is newer, or it was deleted (HTTP 404, 409, 410 or
    /// 412).
    ///
    /// The store fetches the server's value, applies the change to it and sends the result. If the
    /// server already has the change, the write is done.
    case conflict

    /// The server will never accept the change. It moves to ``MutationStore/failedWrites()``, with
    /// the first line of `reason`, up to 1,024 bytes.
    case rejected(reason: String)
}

/// A change that the server hasn't accepted yet.
public struct PendingWrite<Key: Sendable, Mutation: StoreMutation>: Identifiable, Sendable {
    public let id: String
    public let key: Key
    public let mutation: Mutation
    public let createdAt: Date

    /// How often sending the current request has failed. 0 again after a conflict.
    public let failedAttempts: Int

    public init(id: String, key: Key, mutation: Mutation, createdAt: Date, failedAttempts: Int = 0) {
        self.id = id
        self.key = key
        self.mutation = mutation
        self.createdAt = createdAt
        self.failedAttempts = failedAttempts
    }
}

/// A change that the store gave up on.
public struct FailedWrite<Key: Sendable, Mutation: StoreMutation>: Identifiable, Sendable {
    public let id: String

    /// The key, or `nil` if this version of the app can't decode it.
    public let key: Key?

    /// The change, or `nil` if this version of the app can't decode it.
    public let mutation: Mutation?

    public let createdAt: Date
    public let failedAt: Date
    public let reason: Reason

    public enum Reason: Equatable, Sendable {
        /// `push` returned ``PushResult/rejected(reason:)``.
        case rejected(String)

        /// `push` returned ``PushResult/conflict`` three times in a row for the same server value with
        /// the same ETag.
        case conflict

        /// ``StoreMutation/apply(to:)`` threw an error for a newer server value, or returned a value that
        /// can't be encoded. The text is the first line of the error's description.
        case notApplicable(String)

        /// This version of the app can't decode the key, the change, or a value of the request that it
        /// already tried to send. In the last case, `key` and `mutation` aren't `nil`, and
        /// ``MutationStore/retry(_:)`` sends the change as a new request.
        case unreadable
    }

    public init(
        id: String,
        key: Key?,
        mutation: Mutation?,
        createdAt: Date,
        failedAt: Date,
        reason: Reason
    ) {
        self.id = id
        self.key = key
        self.mutation = mutation
        self.createdAt = createdAt
        self.failedAt = failedAt
        self.reason = reason
    }
}
