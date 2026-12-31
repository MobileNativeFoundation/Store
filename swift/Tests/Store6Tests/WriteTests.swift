import Foundation
import Store6
import XCTest

final class WriteTests: XCTestCase {
    private let note = Note()

    func testShowsAChangeAtOnceAndThenTheAcceptedValue() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        check(await first(store.stream(note.key)) { $0.hasPendingWrites }?.value?.title == "Camping")
        check(try await store.get(note.key).title == "Camping")
        check(await store.pending.map(\.failedAttempts) == [0])
        check(try await store.pushPendingWrites())
        check(await first(store.stream(note.key)) { !$0.hasPendingWrites }?.value?.title == "Camping")
        check(await server.note(note.key)?.title == "Camping")
        check(await server.requests.first?.etag == "v1")
        check(await server.requests.first?.base == note)
    }

    func testAnAcceptedChangeEndsTheErrorOfAFetch() async throws {
        let server = FakeServer()
        await server.set { $0.fetchError = FakeServer.Offline() }
        let store = NoteStore(server)
        let key = note.key
        check(await error { try await store.get(key) } is FakeServer.Offline)
        try await store.mutate(key, .create(note))
        check(await first(store.stream(key, freshness: .localOnly))?.error is FakeServer.Offline)
        check(try await store.pushPendingWrites())
        let snapshot = await first(store.stream(key, freshness: .localOnly))
        check(snapshot?.value == note && snapshot?.error == nil)
    }

    func testAnOpenStreamShowsAnAcceptedChangeAfterAFailedFetch() async throws {
        for freshness in [Freshness.maxAge(60), .mustBeFresh] {
            let server = FakeServer(note)
            let store = NoteStore(server)
            _ = try await store.get(note.key)
            await server.set { $0.fetchError = FakeServer.Offline() }
            try await store.invalidate(note.key)
            var snapshots = store.stream(note.key, freshness: freshness).makeAsyncIterator()
            var snapshot = await snapshots.next()
            try await store.mutate(note.key, .rename("Camping"))
            while let current = snapshot, current.isFetching || !current.hasPendingWrites {
                snapshot = await snapshots.next()
            }
            check(snapshot?.value == nil && snapshot?.error is FakeServer.Offline, "\(freshness)")

            await server.set { $0.fetchError = nil }
            check(try await store.pushPendingWrites())
            while let current = snapshot, current.value == nil { snapshot = await snapshots.next() }
            check(snapshot?.value?.title == "Camping", "\(freshness)")
            check(snapshot?.error == nil && snapshot?.hasPendingWrites == false, "\(freshness)")
        }
    }

    func testPushesAutomatically() async throws {
        let server = FakeServer()
        let store = NoteStore(server, pushesAutomatically: true)
        let note = note
        try await store.mutate(note.key, .create(note))
        _ = await first(store.stream(note.key)) { $0.value == note && !$0.hasPendingWrites }
        check(await server.note(note.key) == note)
    }

    func testSendsOneChangeAtATimeAndInOrder() async throws {
        let server = FakeServer()
        let other = Note()
        await server.set { $0.isSlow = true }
        let store = NoteStore(server, pushesAutomatically: true)
        try await store.mutate(note.key, .create(note))
        try await store.mutate(note.key, .rename("One"))
        try await store.mutate(other.key, .create(other))
        try await store.mutate(note.key, .rename("Two"))
        async let isDone = store.pushPendingWrites()
        await server.set { $0.isSlow = false }
        check(try await isDone)
        let titles = await server.requests.filter { $0.key == note.key }.map(\.value?.title)
        check(titles == ["Trip", "One", "Two"])
        check(await server.requests.count == 4)
        check(await server.mostPushesAtOnce == 1)
    }

    func testAChangeStartsFromTheValueThatTheOneBeforeLeft() async throws {
        for _ in 1...20 {
            let store = NoteStore(FakeServer(note))
            let key = note.key
            _ = try await store.get(key)
            async let deletion: Void = store.mutate(key, .delete)
            async let renaming: Void = store.mutate(key, .rename("Camping"))
            try await deletion
            _ = try? await renaming
            check(try await store.pushPendingWrites())
            check(await store.failed.isEmpty, "`mutate` must refuse to rename a deleted note.")
        }
    }

    func testACancelledTaskStillSavesItsChange() async throws {
        let store = NoteStore(FakeServer())
        let note = note
        let task = Task {
            while !Task.isCancelled { await Task.yield() }
            try await store.mutate(note.key, .create(note))
        }
        task.cancel()
        try await task.value
        check(await store.pending.count == 1)
    }

    func testAfterClearTheStoreFetchesTheValueBeforeItSendsTheChange() async throws {
        let server = FakeServer(note)
        let other = Note()
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        try await store.clear(note.key)
        check(await store.pending.count == 1)

        await server.set { $0.fetchError = FakeServer.Offline() }
        try await store.mutate(other.key, .create(other))
        check(try await store.pushPendingWrites() == false)
        check(await server.requests.map(\.key) == [other.key], "The other key doesn't wait.")

        await server.set { $0.fetchError = nil }
        check(try await store.pushPendingWrites())
        check(await server.requests.last?.base == note)
        check(await server.note(note.key)?.title == "Camping")
    }

    func testAThrownErrorSendsTheSameRequestAgainLater() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .setPinned(true))
        await server.set { $0.losesAnswer = true }
        check(try await store.pushPendingWrites() == false)
        check(await store.pending.map(\.failedAttempts) == [1])
        check(try await store.pushPendingWrites())
        let requests = await server.requests
        check(requests.map(\.attempt) == [1, 2])
        check(Set(requests.map(\.idempotencyKey)).count == 1)
    }

    func testALostAnswerIsHarmlessIfTheServerOnlyChecksETags() async throws {
        let server = FakeServer(note)
        await server.set { $0.remembersRequests = false }
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        var theirs = note
        theirs.text = "Theirs"
        await server.store(theirs)
        try await store.mutate(note.key, .setText(from: "Tent", to: "Mine"))
        await server.set { $0.losesAnswer = true }
        check(try await store.pushPendingWrites() == false)
        check(await server.note(note.key)?.text == "Theirs\n\nMine")
        check(try await store.pushPendingWrites())
        check(await server.note(note.key)?.text == "Theirs\n\nMine", "The texts aren't merged twice.")
        let snapshot = await first(store.stream(note.key)) { !$0.hasPendingWrites }
        check(snapshot?.value?.text == "Theirs\n\nMine")
    }

    func testAFailureStopsTheOtherChanges() async throws {
        let server = FakeServer()
        let store = NoteStore(server)
        let notes = [Note(), Note()]
        for note in notes { try await store.mutate(note.key, .create(note)) }
        await server.set { $0.pushError = FakeServer.Offline() }
        check(try await store.pushPendingWrites() == false)
        check(await server.requests.map(\.key) == [notes[0].key])
        await server.set { $0.pushError = nil }
        check(try await store.pushPendingWrites())
        check(await server.requests.map(\.key) == [notes[0].key, notes[0].key, notes[1].key])
    }

    func testCancellingPushPendingWritesCancelsPush() async throws {
        let server = FakeServer()
        await server.set { $0.isSlow = true }
        let store = NoteStore(server)
        try await store.mutate(note.key, .create(note))
        let task = Task { try await store.pushPendingWrites() }
        try await waitUntil { await server.requests.count == 1 }
        task.cancel()
        check(await error { try await task.value } is CancellationError)
        check(await server.cancelledPushCount == 1)
        check(await store.pending.map(\.failedAttempts) == [0], "A cancelled try isn't a failure.")
        await server.set { $0.isSlow = false }
        check(try await store.pushPendingWrites())
        check(Set(await server.requests.map(\.idempotencyKey)).count == 1)
    }

    func testAConflictAppliesTheChangeToTheServersValue() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        var theirs = note
        theirs.text = "Tent and stove"
        await server.store(theirs)
        try await store.mutate(note.key, .rename("Camping"))
        check(try await store.pushPendingWrites())
        let result = await server.note(note.key)
        check(result?.title == "Camping" && result?.text == "Tent and stove")
        let requests = await server.requests
        check(requests.map(\.base) == [note, theirs])
        check(requests.map(\.attempt) == [1, 1])
        check(Set(requests.map(\.idempotencyKey)).count == 2)
    }

    func testAConflictWithADeletedValue() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        await server.remove(note.key)
        try await store.mutate(note.key, .setText(from: "Tent", to: "Mine"))
        check(try await store.pushPendingWrites())
        let writes = await store.failed
        check(writes.map(\.reason) == [.notApplicable("The note couldn't be found.")])
        guard case .setText(_, to: "Mine")? = writes.first?.mutation else {
            return XCTFail("The failed write must contain the text.")
        }
    }

    func testANewServerValueToWhichTheChangeCantBeApplied() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        await server.remove(note.key)
        let failure = await error { try await store.get(note.key, freshness: .mustBeFresh) }
        check(failure as? StoreError == .missing)
        let snapshot = await first(store.stream(note.key, freshness: .localOnly))
        check(snapshot?.value == nil && snapshot?.isMissing == true)
        check(await store.pending.count == 1)
        check(try await store.pushPendingWrites())
        check(await store.failed.map(\.reason) == [.notApplicable("The note couldn't be found.")])
        check(await server.requests.isEmpty)
    }

    func testAConflictForAValueThatIsntOnTheDevice() async throws {
        let server = FakeServer(note)
        let store = MutationStore<NoteKey, NoteChange>(storage: .memory, pushesAutomatically: false) {
            key, etag in
            try await server.fetch(key, etag: etag)
        } push: { request in
            // The server applies the change, but the app can't decode the answer.
            _ = try await server.push(request)
            check(request.value == nil)
            return .conflict
        }
        try await store.mutate(note.key, .setPinned(true))
        check(try await store.pushPendingWrites())
        check(await server.requests.count == 1)
        check(await store.failed.isEmpty)
        check(try await store.get(note.key, freshness: .localOnly).isPinned)
    }

    func testEndlessConflicts() async throws {
        let server = FakeServer(note)
        await server.set { $0.alwaysConflicts = true }
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        check(try await store.pushPendingWrites())
        check(await store.failed.map(\.reason) == [.conflict])
        check(await server.requests.count == 3)
    }

    func testConflictsWithANewServerValueDontCount() async throws {
        for hasETags in [false, true] {
            let fetches = Recorder<String>()
            let pushes = Recorder<Double?>()
            let store = MutationStore<String, SetNumber>(storage: .memory, pushesAutomatically: false) {
                key, _ in
                await fetches.append(key)
                let count = await fetches.list.count
                return hasETags ? .value(0, etag: "\(count)") : .value(Double(count))
            } push: { request in
                await pushes.append(request.value)
                return await pushes.list.count < 8 ? .conflict : .saved(100)
            }
            try await store.mutate("a", SetNumber(number: 100))
            check(try await store.pushPendingWrites() == false, "The store waits after five conflicts.")
            check(await pushes.list.count == 5)
            check(try await store.pushPendingWrites())
            check(await store.failed.isEmpty)
            check(await pushes.list == Array(repeating: 100, count: 8))
        }
    }

    func testARetriedChangeIsSentAutomatically() async throws {
        let server = FakeServer(note)
        await server.set { $0.rejection = "Not now" }
        let store = NoteStore(server, pushesAutomatically: true)
        try await store.mutate(note.key, .setPinned(true))
        let writes = await first(store.failedWrites()) { !$0.isEmpty } ?? []
        await server.set { $0.rejection = nil }
        for write in writes { try await store.retry(write) }
        _ = await first(store.pendingWrites()) { $0.isEmpty }
        check(await server.note(note.key)?.isPinned == true)
    }

    func testARejectedChangeCanBeDiscardedOrRetried() async throws {
        let server = FakeServer(note)
        await server.set { $0.rejection = "Too long\nin line 2" }
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("One"))
        try await store.mutate(note.key, .rename("Two"))
        check(try await store.pushPendingWrites())
        let writes = await store.failed
        check(writes.map(\.reason) == [.rejected("Too long"), .rejected("Too long")])
        check(try await store.get(note.key) == note, "The value no longer has the changes.")
        try await store.discard(writes[0])
        _ = try await store.get(note.key, freshness: .staleIfError)
        check(await server.fetchCount == 1, "The old value is still right.")
        await server.set { $0.rejection = nil }
        try await store.retry(writes[1])
        check(await store.failed.isEmpty)
        check(try await store.pushPendingWrites())
        check(await server.note(note.key)?.title == "Two")
        check(Set(await server.requests.map(\.idempotencyKey)).count == 3)
    }

    func testApplyCanRefuseAChange() async throws {
        let store = NoteStore(FakeServer())
        check(await error { try await store.mutate(note.key, .rename("Camping")) } is NoteNotFound)
        check(await store.pending.isEmpty)
    }

    func testAChangeToAValueThatIsntOnTheDevice() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        try await store.mutate(note.key, .setPinned(true))
        check(try await store.pushPendingWrites())
        check(await server.note(note.key)?.isPinned == true)
        check(try await store.get(note.key, freshness: .localOnly).isPinned)
    }

    func testDelete() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .delete)
        check(await first(store.stream(note.key)) { $0.isMissing }?.hasPendingWrites == true)
        for freshness in [Freshness.cachedOrFetch, .mustBeFresh, .staleIfError, .localOnly] {
            let failure = await error { try await store.get(note.key, freshness: freshness) }
            check(failure as? StoreError == .missing, "\(freshness)")
        }
        check(try await store.pushPendingWrites())
        check(await first(store.stream(note.key)) { !$0.hasPendingWrites }?.isMissing == true)
    }

    func testMustBeFreshWaitsForAFetchAlsoIfOnlyAPendingWriteHasAValue() async throws {
        let server = FakeServer()
        await server.set { $0.fetchError = FakeServer.Offline() }
        let store = NoteStore(server)
        try await store.mutate(note.key, .create(note))
        check(try await store.get(note.key) == note)
        let failure = await error { try await store.get(note.key, freshness: .mustBeFresh) }
        check(failure is FakeServer.Offline)
        let hidden = await first(store.stream(note.key, freshness: .mustBeFresh)) {
            $0.error != nil && !$0.isFetching
        }
        check(hidden?.value == nil && hidden?.hasPendingWrites == true)
        await server.set { $0.fetchError = nil }
        check(try await store.get(note.key, freshness: .mustBeFresh) == note)
    }

    func testTheServerChoosesAnotherKey() async throws {
        let store = MutationStore<Int, SetNumber>(storage: .memory, pushesAutomatically: false) { key in
            key == 7 ? 70 : nil
        } push: { _ in
            .saved(70, key: 7)
        }
        let stream = store.stream(-1)
        try await store.mutate(-1, SetNumber(number: 5))
        check(try await store.pushPendingWrites())
        check(try await store.get(7, freshness: .localOnly) == 70)
        check(try await store.get(-1, freshness: .localOnly) == 70)
        check(await first(stream) { $0.value == 70 }?.hasPendingWrites == false)
    }

    func testTheServerChoosesAnotherKeyWhileTheStoreFetchesTheOldOne() async throws {
        let store = MutationStore<Int, SetNumber>(storage: .memory, pushesAutomatically: false) { key in
            if key == 7 { return 70 }
            try await Task.sleep(nanoseconds: 100_000_000)
            return nil
        } push: { _ in
            .saved(70, key: 7)
        }
        try await store.mutate(-1, SetNumber(number: 5))
        var snapshots = store.stream(-1, freshness: .mustBeFresh).makeAsyncIterator()
        check(await snapshots.next()?.isFetching == true)
        check(try await store.pushPendingWrites())
        while let snapshot = await snapshots.next(), snapshot.value != 70 {}
    }

    func testAnAnswerThatCantBeUsedStillCompletesTheWrite() async throws {
        let fetches = Recorder<String>()
        let store = MutationStore<String, SetNumber>(storage: .memory, pushesAutomatically: false) {
            await fetches.append($0)
            return 2
        } push: { request in
            switch request.key {
            case "unencodable": .saved(.nan)
            case "first": .saved(1, key: "second")
            default: .saved(1, key: "first")
            }
        }
        try await store.mutate("unencodable", SetNumber(number: 1))
        try await store.mutate("first", SetNumber(number: 1))
        check(try await store.pushPendingWrites())
        try await store.mutate("second", SetNumber(number: 1))
        check(try await store.pushPendingWrites(), "A key can't replace its own replacement.")
        check(await store.failed.isEmpty, "The server has the changes.")
        check(await fetches.list.isEmpty)
        check(try await store.get("unencodable") == 2)
        check(try await store.get("second", freshness: .staleIfError) == 2)
        check(await fetches.list == ["unencodable", "second"])
    }

    func testAChangedValueThatCantBeEncoded() async throws {
        let store = MutationStore<String, SetNumber>(storage: .memory, pushesAutomatically: false) { _ in
            nil
        } push: { _ in
            .deleted
        }
        check(isStorageError(await error { try await store.mutate("a", SetNumber(number: 1, divisor: 0)) }))
        check(await store.pending.isEmpty)
    }
}

private struct SetNumber: StoreMutation {
    var number: Double
    var divisor: Double = 1

    func apply(to value: Double?) -> Double? { number / divisor }
}
