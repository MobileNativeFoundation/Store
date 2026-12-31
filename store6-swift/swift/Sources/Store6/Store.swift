import Foundation

/// Values that a server owns, kept on the device and fetched when they are needed.
///
/// Create one store for each kind of value and share it, because only one open store can use a
/// file. Every function can be called from any actor.
///
/// The store finds a value by the JSON of its key, so a key must encode to the same JSON each time. A
/// `Set` doesn't, and neither does a dictionary whose keys aren't strings or integers. If an update of
/// the app renames a property of the key, the store fetches the values again, and queued changes become
/// ``FailedWrite/Reason/unreadable``.
public class Store<Key, Value>: @unchecked Sendable
where Key: Codable & Hashable & Sendable, Value: Codable & Equatable & Sendable {
    let engine: Engine

    init(engine: Engine) {
        self.engine = engine
    }

    deinit {
        engine.release()
    }

    /// Creates a store. This doesn't read or write files. The store opens its file later, off the
    /// calling thread, and reports a failure as a ``StoreError``.
    ///
    /// - Parameters:
    ///   - storage: Where the store saves its values.
    ///   - fetch: Returns the server's value for a key, or `nil` if the server has no such value. If
    ///     it throws, the store calls it again only when a read or ``invalidate(_:)`` asks for the
    ///     value, or when an open ``Freshness/maxAge(_:)`` stream reaches its limit again. It must not
    ///     wait for ``reset()`` or ``close()``, because they wait for `fetch` to end. It must not
    ///     invalidate other values each time it runs. If their fetches do the same, the store fetches
    ///     without end. If it invalidates its own value, it must wait for that call.
    public convenience init(
        storage: StoreStorage,
        fetch: @escaping @Sendable (_ key: Key) async throws -> Value?
    ) {
        self.init(storage: storage) { key, _ in
            try await fetch(key).map { .value($0) } ?? .missing
        }
    }

    /// Creates a store that sends conditional requests.
    ///
    /// - Parameters:
    ///   - storage: Where the store saves its values.
    ///   - fetch: Asks the server for a value. `etag` is the ETag of the value on the device. It is
    ///     `nil` if the store has no value or doesn't know its ETag, for example after a restart.
    public convenience init(
        storage: StoreStorage,
        fetch: @escaping @Sendable (_ key: Key, _ etag: String?) async throws -> FetchResult<Value>
    ) {
        // The file can contain changes of a `MutationStore`. This store never sends them.
        let app = AppFunctions<Key, NoMutation<Value>>(fetch: fetch, push: { _ in throw StoreError.closed })
        self.init(engine: Engine(app: app, storage: storage, pushesAutomatically: false))
    }

    /// Observes a key, and fetches its value if `freshness` asks for that.
    ///
    /// The stream starts with the current state and yields a complete snapshot after each change. A
    /// consumer that falls behind receives only the newest snapshot. Each call returns a stream for
    /// one consumer.
    ///
    /// Failures appear in ``StoreSnapshot/error`` and don't end the stream. It ends when its task is
    /// cancelled or the store closes.
    public func stream(
        _ key: Key,
        freshness: Freshness = .cachedOrFetch
    ) -> AsyncStream<StoreSnapshot<Value>> {
        engine.stream(key, freshness)
    }

    /// Returns the value of a key, including changes that the server doesn't have yet.
    ///
    /// With ``Freshness/cachedOrFetch``, a saved value is returned at once. If it is out of date, the
    /// store also starts a fetch.
    ///
    /// Cancelling the calling task doesn't cancel the fetch. The store still saves its result.
    ///
    /// - Throws: The error that `fetch` threw, ``StoreError``, or `CancellationError`.
    public func get(_ key: Key, freshness: Freshness = .cachedOrFetch) async throws -> Value {
        try await engine.get(key, freshness)
    }

    /// Marks the value of a key as out of date.
    ///
    /// If a stream of the key is open, the store fetches a new value. The stream shows the old one until
    /// then, unless its ``Freshness`` hides old values. Without an open stream, the next read fetches.
    ///
    /// If the app is fetching the value or sending a change of it during this call, the server's answer
    /// can be older than the call. The store saves that answer, but counts it as out of date too. This
    /// doesn't apply to a fetch whose own closure calls this and waits until it returns. The closure must
    /// not leave the call to a `Task` that it doesn't wait for, because the store can then fetch without
    /// end.
    ///
    /// Returns when the mark is saved, without waiting for the fetch. The mark survives a restart.
    ///
    /// - Throws: ``StoreError``.
    public func invalidate(_ key: Key) async throws {
        try await engine.invalidate(key)
    }

    /// Marks every value as out of date. See ``invalidate(_:)``.
    ///
    /// - Throws: ``StoreError``.
    public func invalidateAll() async throws {
        try await engine.invalidateAll()
    }

    /// Deletes the value of a key from the device. Open streams stop showing it and fetch again.
    ///
    /// Queued writes to the key stay in the queue. The store fetches the value again before it sends a
    /// change of the deleted value for the first time. A ``get(_:freshness:)`` that is waiting for a
    /// fetch throws ``StoreError/missing``.
    ///
    /// - Throws: ``StoreError``.
    public func clear(_ key: Key) async throws {
        try await engine.clear(key)
    }

    /// Deletes everything that the store has saved, including writes that were never sent. Call it
    /// when the user signs out.
    ///
    /// The store first cancels its running requests, and stays usable afterwards. Open streams become
    /// empty. They fetch again only when the app uses their key again or calls ``invalidateAll()``.
    ///
    /// This function waits until the running `fetch` and `push` have ended. If one of them has to call it,
    /// for example because the server ended the user's session, it must do that in a new `Task`.
    ///
    /// This also replaces a damaged file.
    ///
    /// - Throws: ``StoreError``.
    public func reset() async throws {
        try await engine.reset()
    }

    /// Closes the store and returns when another store can open the file.
    ///
    /// Streams end, and later calls throw ``StoreError/closed``. Queued writes stay on the device. A
    /// store also closes when its last reference goes away.
    ///
    /// The store cancels its running requests, and this function waits until they have ended. `fetch` and
    /// `push` must therefore not wait for it.
    public func close() async {
        await engine.close()
    }
}

/// Where a store saves its values and queued writes.
public struct StoreStorage: Sendable {
    let name: String?
    let directory: URL?

    /// Saves in a SQLite database, in a folder that belongs to this store alone.
    ///
    /// The folder is excluded from backups. Its files can be read while the device is locked, once
    /// the user has unlocked the device after a restart.
    ///
    /// - Parameters:
    ///   - name: The name of the folder. It has 1 to 64 letters, digits, dots, hyphens or underscores,
    ///     and starts with a letter or a digit. Any other name stops the app.
    ///   - directory: Where the folder is created. The default is `Store6` in Application Support. On
    ///     macOS, where apps can share that folder, it is `Store6` in a folder there that is named after
    ///     the app's bundle identifier.
    public static func disk(_ name: String, directory: URL? = nil) -> StoreStorage {
        precondition(isValid(name), "\"\(name)\" is not a valid store name.")
        return StoreStorage(name: name, directory: directory)
    }

    /// Saves nothing on disk. For tests and previews.
    public static let memory = StoreStorage(name: nil, directory: nil)

    private static func isValid(_ name: String) -> Bool {
        func isLetterOrDigit(_ byte: UInt8) -> Bool {
            switch byte {
            case UInt8(ascii: "a")...UInt8(ascii: "z"),
                UInt8(ascii: "A")...UInt8(ascii: "Z"),
                UInt8(ascii: "0")...UInt8(ascii: "9"):
                return true
            default:
                return false
            }
        }
        guard let first = name.utf8.first, isLetterOrDigit(first) else { return false }
        return name.utf8.count <= 64
            && name.utf8.allSatisfy { isLetterOrDigit($0) || ".-_".utf8.contains($0) }
    }
}

/// How current a value must be for one read.
///
/// A value is out of date after `invalidate`. It is also out of date if the store saved the answer of a
/// push and can't tell whether an earlier fetch was newer.
public enum Freshness: Hashable, Sendable {
    /// Uses the value on the device. Fetches if there is none or it is out of date. An outdated
    /// value is shown until the fetch succeeds.
    case cachedOrFetch

    /// Uses the value on the device only if the server returned or confirmed it at most this many
    /// seconds ago and it isn't out of date. Otherwise hides it until a fetch succeeds. An open
    /// stream also does this when its value reaches the limit. It keeps showing the answer of a push if
    /// only an earlier fetch can be newer.
    case maxAge(TimeInterval)

    /// Always waits for a fetch, and hides the value on the device until the fetch succeeds. A fetch that
    /// is already running counts, unless the value was invalidated after it began. So the result can be
    /// older than the call.
    case mustBeFresh

    /// Like ``cachedOrFetch``, but `get` waits for the fetch of an outdated value, and returns the
    /// old value only if that fetch fails.
    case staleIfError

    /// Never fetches.
    case localOnly
}

/// The server's answer to a conditional fetch.
public enum FetchResult<Value: Sendable>: Sendable {
    /// The server returned a value.
    case value(Value, etag: String? = nil)

    /// The value on the device is still current (HTTP 304). Return this only if `etag` wasn't `nil`.
    /// Otherwise the value counts as missing.
    case notModified

    /// The server has no such value (HTTP 404 or 410). The store deletes its copy.
    case missing
}

/// Everything that is known about one key at one moment.
public struct StoreSnapshot<Value: Sendable>: Sendable {
    /// The value to show, with pending writes applied. A failed refresh doesn't remove it, unless the
    /// ``Freshness`` of the read hides old values.
    public var value: Value?

    /// Whether the value is known not to exist, because the server has none or a pending write deletes
    /// it. With ``Freshness/localOnly``, whether the device has none.
    public var isMissing: Bool

    /// Whether a fetch of this key is running.
    public var isFetching: Bool

    /// Whether changes to this key wait for the server. Failed writes don't count.
    public var hasPendingWrites: Bool

    /// When the server last returned or confirmed the value.
    public var fetchedAt: Date?

    /// Why the last fetch of this key failed, or why the store can't use its file. It stays until the
    /// server returns or accepts a value for this key, or until the file works again. This is the
    /// error that `fetch` threw, or a ``StoreError``.
    public var error: (any Error)?

    /// Creates a snapshot. Without arguments, it is the state before anything is known.
    public init(
        value: Value? = nil,
        isMissing: Bool = false,
        isFetching: Bool = false,
        hasPendingWrites: Bool = false,
        fetchedAt: Date? = nil,
        error: (any Error)? = nil
    ) {
        self.value = value
        self.isMissing = isMissing
        self.isFetching = isFetching
        self.hasPendingWrites = hasPendingWrites
        self.fetchedAt = fetchedAt
        self.error = error
    }
}

/// A failure of the store itself. Errors of `fetch`, and of ``StoreMutation/apply(to:)`` in
/// ``MutationStore/mutate(_:_:)``, are passed on unchanged.
public enum StoreError: Error, Equatable, Sendable {
    /// There is no value for the key.
    case missing

    /// The store's file is damaged. Every call fails until ``Store/reset()``, which also deletes the
    /// changes that the server doesn't have.
    case damaged

    /// The store couldn't open, read or write its file for another reason, or couldn't encode or decode
    /// a key, a value or a change. The text is for logs.
    case storage(String)

    /// The store is closed.
    case closed
}

extension StoreError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .missing: "The value does not exist."
        case .damaged: "The saved data is damaged."
        case .storage(let message): message
        case .closed: "The store is closed."
        }
    }
}
