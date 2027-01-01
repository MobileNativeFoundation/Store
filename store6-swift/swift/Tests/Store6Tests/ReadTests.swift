import Foundation
import Store6
import XCTest

final class ReadTests: XCTestCase {
    private let note = Note()

    func testFetchesOnceAndThenUsesTheSavedValue() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        check(try await store.get(note.key) == note)
        check(try await store.get(note.key) == note)
        check(await server.fetchCount == 1)
        check(try await store.get(note.key, freshness: .mustBeFresh) == note)
        check(await server.fetchCount == 2)
    }

    func testAllReadersOfAKeyShareOneFetch() async throws {
        let server = FakeServer(note)
        await server.set { $0.isSlow = true }
        let store = NoteStore(server)
        let key = note.key
        async let one = store.get(key)
        async let two = store.get(key)
        async let three = first(store.stream(key)) { $0.value != nil }
        try await Task.sleep(nanoseconds: 20_000_000)
        await server.set { $0.isSlow = false }
        let values = try await [one, two, three?.value]
        check(values == [note, note, note])
        check(await server.fetchCount == 1)
    }

    func testRepeatsAFailedFetchOnlyWhenTheAppAsksForTheValue() async throws {
        let server = FakeServer(note)
        await server.set { $0.fetchError = FakeServer.Offline() }
        let store = NoteStore(server)
        var snapshots = store.stream(note.key).makeAsyncIterator()
        while let snapshot = await snapshots.next(), snapshot.error == nil {}
        await server.set { $0.fetchError = nil }
        try await Task.sleep(nanoseconds: 50_000_000)
        check(await server.fetchCount == 1)
        check(try await store.get(note.key) == note)
        while let snapshot = await snapshots.next(), snapshot.value == nil {}
        check(await server.fetchCount == 2)
    }

    func testAnInvalidationDuringAFetchLeadsToAnotherFetch() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        let key = note.key
        _ = try await store.get(key)
        await server.set { $0.isSlow = true }
        async let fresh = store.get(key, freshness: .mustBeFresh)
        try await waitUntil { await server.fetchCount == 2 }
        try await store.invalidate(key)
        await server.set { $0.isSlow = false }
        _ = try await fresh
        _ = try await store.get(key)
        try await waitUntil { await server.fetchCount == 3 }
        try await Task.sleep(nanoseconds: 50_000_000)
        _ = try await store.get(key)
        check(await server.fetchCount == 3)
    }

    func testAFetchThatInvalidatesItsOwnValueIsNotRepeated() async throws {
        let server = FakeServer(note)
        let holder = StoreHolder()
        let store = Store<NoteKey, Note>(storage: .memory) { key, etag in
            let store = await holder.store
            try await store?.invalidate(key)
            try await store?.invalidateAll()
            return try await server.fetch(key, etag: etag)
        }
        await holder.set(store)
        _ = await first(store.stream(note.key)) { $0.value != nil && !$0.isFetching }
        try await Task.sleep(nanoseconds: 100_000_000)
        check(await server.fetchCount == 1)
        await holder.set(nil)
    }

    func testShowsARunningFetch() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        await server.set { $0.isSlow = true }
        var snapshots = store.stream(note.key).makeAsyncIterator()
        let current = await snapshots.next()
        check(current?.value == note && current?.isFetching == false)
        try await store.invalidate(note.key)
        let refreshing = await snapshots.next()
        check(refreshing?.value == note && refreshing?.isFetching == true)
        await server.set { $0.isSlow = false }
        let refreshed = await snapshots.next()
        check(refreshed?.value == note && refreshed?.isFetching == false)
    }

    func testTheErrorOfFetchReachesTheAppUnchanged() async throws {
        let server = FakeServer()
        await server.set { $0.fetchError = FakeServer.Unauthorized() }
        let store = NoteStore(server)
        check(await error { try await store.get(note.key) } is FakeServer.Unauthorized)
        let snapshot = await first(store.stream(Note().key)) { $0.error != nil }
        check(snapshot?.error is FakeServer.Unauthorized)
        check(snapshot?.isFetching == false)
    }

    func testAMissingValue() async throws {
        let store = NoteStore(FakeServer())
        check(await error { try await store.get(note.key) } as? StoreError == .missing)
        let snapshot = await first(store.stream(Note().key)) { $0.isMissing }
        check(snapshot?.error == nil)
    }

    func testAfterAnInvalidationTheStoreDoesntKnowIfTheValueExists() async throws {
        let server = FakeServer()
        let store = NoteStore(server)
        let key = note.key
        let functions: [() async throws -> Void] = [
            { try await store.invalidate(key) },
            { try await store.invalidateAll() },
            { try await store.clear(key) },
        ]
        for function in functions {
            _ = await first(store.stream(key)) { $0.isMissing && !$0.isFetching }
            await server.set { $0.isSlow = true }
            try await function()
            let snapshot = await first(store.stream(key))
            check(snapshot?.isMissing == false && snapshot?.isFetching == true)
            await server.set { $0.isSlow = false }
        }
    }

    func testConditionalRequests() async throws {
        let etags = Recorder<String?>()
        let store = Store<String, String>(storage: .memory) { key, etag in
            await etags.append(etag)
            if etag == nil, key == "a" { return .value("Hello", etag: "1") }
            return .notModified
        }
        _ = try await store.get("a")
        let before = await first(store.stream("a", freshness: .localOnly))?.fetchedAt
        try await Task.sleep(nanoseconds: 5_000_000)
        check(try await store.get("a", freshness: .mustBeFresh) == "Hello")
        let after = await first(store.stream("a", freshness: .localOnly))?.fetchedAt
        check(before! < after!, "The server confirmed the value.")
        check(await etags.list == [nil, "1"])

        let missing = await error { try await store.get("b") }
        check(missing as? StoreError == .missing, "There is no value that isn't modified.")
        _ = await first(store.stream("c")) { $0.isMissing }
    }

    func testKeepsTheValueWhenARefreshFails() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        await server.set { $0.fetchError = FakeServer.Offline() }
        let stream = store.stream(note.key)
        try await store.invalidate(note.key)
        check(await first(stream) { $0.error != nil }?.value == note)
        await server.set { $0.fetchError = nil }
        try await store.invalidate(note.key)
        check(await first(store.stream(note.key)) { $0.error == nil && !$0.isFetching }?.value == note)
    }

    func testMaxAgeHidesAnOldValueUntilAFetchSucceeds() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        await server.set { $0.fetchError = FakeServer.Offline() }
        let snapshot = await first(store.stream(note.key, freshness: .maxAge(0))) { $0.error != nil }
        check(snapshot?.value == nil && snapshot?.isMissing == false)
        let failure = await error { try await store.get(note.key, freshness: .maxAge(0)) }
        check(failure is FakeServer.Offline)
        check(try await store.get(note.key, freshness: .maxAge(60)) == note)
        try await store.invalidate(note.key)
        let outdated = await error { try await store.get(note.key, freshness: .maxAge(60)) }
        check(outdated is FakeServer.Offline)
    }

    func testAnOpenMaxAgeStreamFetchesAgainWhenItsValueReachesTheLimit() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        var snapshots = store.stream(note.key, freshness: .maxAge(1)).makeAsyncIterator()
        while let snapshot = await snapshots.next(), snapshot.value == nil {}
        var others = store.stream(note.key, freshness: .mustBeFresh).makeAsyncIterator()
        while let snapshot = await others.next(), snapshot.value == nil {}
        while let snapshot = await snapshots.next(), snapshot.isFetching {}
        await server.set { $0.isSlow = true }
        let expired = await snapshots.next()
        check(expired?.value == nil && expired?.isFetching == true && expired?.isMissing == false)
        let other = await others.next()
        check(other?.value == note && other?.isFetching == true, "This stream has no limit.")
        await server.set { $0.isSlow = false }
        check(await snapshots.next()?.value == note)
    }

    func testAnOpenStreamWithMaxAgeZeroDoesntFetchWithoutAPause() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        var snapshots = store.stream(note.key, freshness: .maxAge(0)).makeAsyncIterator()
        while let snapshot = await snapshots.next(), snapshot.value == nil {}
        try await Task.sleep(nanoseconds: 100_000_000)
        check(await server.fetchCount < 5)
    }

    func testAnInvalidationLastsUntilTheNextFetchOfThatKey() async throws {
        let other = Note()
        let server = FakeServer(note, other)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        _ = try await store.get(other.key)
        try await store.invalidate(note.key)
        _ = try await store.get(other.key, freshness: .staleIfError)
        check(await server.fetchCount == 2)
        for _ in 1...2 {
            _ = try await store.get(note.key, freshness: .staleIfError)
            check(await server.fetchCount == 3, "The server confirmed the value.")
        }
    }

    func testStaleIfErrorReturnsTheOldValueOnlyIfTheFetchFails() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        await server.set { $0.fetchError = FakeServer.Offline() }
        try await store.invalidate(note.key)
        check(try await store.get(note.key, freshness: .staleIfError) == note)
        var newer = note
        newer.text = "Newer"
        await server.store(newer)
        await server.set { $0.fetchError = nil }
        check(try await store.get(note.key, freshness: .staleIfError) == newer)
    }

    func testAMustBeFreshStreamFetchesAgainWhenTheAppReadsItsKeyAfterAFailure() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        await server.set { $0.fetchError = FakeServer.Offline() }
        var snapshots = store.stream(note.key, freshness: .mustBeFresh).makeAsyncIterator()
        var snapshot = await snapshots.next()
        while let current = snapshot, current.error == nil { snapshot = await snapshots.next() }
        check(snapshot?.value == nil)
        var newer = note
        newer.text = "Newer"
        await server.store(newer)
        await server.set { $0.fetchError = nil }
        check(try await store.get(note.key) == note)
        while let current = snapshot, current.value == nil { snapshot = await snapshots.next() }
        check(snapshot?.value == newer && snapshot?.error == nil)
    }

    func testCancellingGetDoesntCancelTheFetch() async throws {
        let server = FakeServer(note)
        await server.set { $0.isSlow = true }
        let store = NoteStore(server)
        let key = note.key
        let task = Task { try await store.get(key) }
        try await waitUntil { await server.fetchCount == 1 }
        task.cancel()
        check(await error { try await task.value } is CancellationError)
        await server.set { $0.isSlow = false }
        check(try await store.get(key) == note)
        check(await server.fetchCount == 1)
    }

    func testClearMakesAnOpenStreamFetchAgain() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        var snapshots = store.stream(note.key).makeAsyncIterator()
        while let snapshot = await snapshots.next(), snapshot.value == nil {}
        await server.set { $0.isSlow = true }
        try await store.clear(note.key)
        let empty = await snapshots.next()
        check(empty?.value == nil && empty?.isFetching == true)
        await server.set { $0.isSlow = false }
        check(await snapshots.next()?.value == note)
    }

    func testClearEndsAWaitingGet() async throws {
        let server = FakeServer(note)
        await server.set { $0.isSlow = true }
        let store = NoteStore(server)
        let key = note.key
        let task = Task { try await store.get(key) }
        try await waitUntil { await server.fetchCount == 1 }
        try await store.clear(key)
        check(await error { try await task.value } as? StoreError == .missing)
        try await waitUntil { await server.cancelledFetchCount == 1 }
    }

    func testCloseEndsStreamsAndCancelsRequests() async throws {
        let server = FakeServer()
        await server.set { $0.isSlow = true }
        let store = NoteStore(server)
        var snapshots = store.stream(note.key).makeAsyncIterator()
        var writes = store.pendingWrites().makeAsyncIterator()
        check(await snapshots.next()?.isFetching == true)
        check(await writes.next()?.isEmpty == true)
        try await store.mutate(note.key, .create(note))
        let push = Task { try await store.pushPendingWrites() }
        try await waitUntil { await server.requests.count == 1 }
        await store.close()
        while await snapshots.next() != nil {}
        while await writes.next() != nil {}
        check(await server.cancelledFetchCount == 1)
        check(await server.cancelledPushCount == 1)
        check(await error { try await push.value } as? StoreError == .closed)
        check(await error { try await store.get(note.key) } as? StoreError == .closed)
        var closed = store.stream(note.key).makeAsyncIterator()
        check(await closed.next() == nil)
    }

    func testAStoreClosesWhenItsLastReferenceGoesAway() async throws {
        let server = FakeServer(note)
        var store: NoteStore? = NoteStore(server)
        var snapshots = store!.stream(note.key).makeAsyncIterator()
        while let snapshot = await snapshots.next(), snapshot.value == nil {}
        store = nil
        while await snapshots.next() != nil {}
    }

    @MainActor
    func testTheAppsFunctionsDontRunOnTheMainActor() async throws {
        let names = MainQueueRecorder.shared
        check(names.isMainQueue)
        let store = MutationStore<String, Probe>(storage: .memory, pushesAutomatically: false) { _ in
            names.record("fetch")
            return 0
        } push: { request in
            names.record("push")
            return .saved(request.value ?? 0)
        }
        _ = try await store.get("key")
        try await store.mutate("key", Probe())
        check(try await store.pushPendingWrites())
        check(names.recorded.isEmpty, "\(names.recorded)")
    }

    func testAKeyThatCantBeEncoded() async throws {
        let store = Store<Double, String>(storage: .memory) { _ in "value" }
        check(isStorageError(await error { try await store.get(.nan) }))
        var snapshots = store.stream(.nan).makeAsyncIterator()
        check(isStorageError(await snapshots.next()?.error))
        await store.close()
        check(await snapshots.next() == nil)
    }

    func testAValueThatCantBeEncoded() async throws {
        let store = Store<String, Double>(storage: .memory) { _ in .infinity }
        check(isStorageError(await error { try await store.get("a") }))
        let snapshot = await first(store.stream("b")) { !$0.isFetching && $0.error != nil }
        check(isStorageError(snapshot?.error))
    }
}

private struct Probe: StoreMutation {
    func apply(to value: Int?) -> Int? {
        MainQueueRecorder.shared.record("apply")
        return (value ?? 0) + 1
    }
}

/// Remembers which functions ran on the main queue. The main actor uses that queue.
private final class MainQueueRecorder: @unchecked Sendable {
    static let shared = MainQueueRecorder()
    private let key = DispatchSpecificKey<Bool>()
    private let lock = NSLock()
    private var names: Set<String> = []

    private init() { DispatchQueue.main.setSpecific(key: key, value: true) }

    var isMainQueue: Bool { DispatchQueue.getSpecific(key: key) == true }
    var recorded: Set<String> { lock.withLock { names } }

    func record(_ name: String) {
        guard isMainQueue else { return }
        lock.withLock { _ = names.insert(name) }
    }
}

/// Lets a `fetch` closure use the store that calls it.
private actor StoreHolder {
    private(set) var store: Store<NoteKey, Note>?

    func set(_ store: Store<NoteKey, Note>?) { self.store = store }
}
