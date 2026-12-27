import Foundation
import Store6
import XCTest

final class StorageTests: StoreTestCase {
    private let note = Note()

    func testValuesAndUnsentChangesSurviveARestart() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server, storage: disk())
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        await store.close()

        await server.set { $0.fetchError = FakeServer.Offline() }
        let next = NoteStore(server, storage: disk())
        check(try await next.get(note.key).title == "Camping")
        check(try await next.pushPendingWrites())
        check(await server.note(note.key)?.title == "Camping")
    }

    func testUnsentChangesAreSentWhenTheAppCreatesTheStore() async throws {
        let server = FakeServer()
        let store = NoteStore(server, storage: disk())
        try await store.mutate(note.key, .create(note))
        await store.close()
        await server.set { $0.pushError = FakeServer.Offline() }
        let next = NoteStore(server, storage: disk(), pushesAutomatically: true)
        try await waitUntil { await server.requests.first?.value == note }
        try await Task.sleep(nanoseconds: 100_000_000)
        check(await server.requests.count == 1, "The store waits before it tries again.")
        await next.close()
    }

    func testAStoreWaitsForTheValueOfOneKeyAndSendsTheChangesOfAnother() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server, storage: disk())
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        try await store.clear(note.key)
        await store.close()

        await server.set { $0.fetchError = FakeServer.Offline() }
        let next = NoteStore(server, storage: disk(), pushesAutomatically: true)
        try await waitUntil { await server.fetchCount == 2 }
        try await Task.sleep(nanoseconds: 20_000_000)
        let other = Note()
        try await next.mutate(other.key, .create(other))
        try await waitUntil { await server.note(other.key) == other }
        check(await server.requests.map(\.key) == [other.key])
        await next.close()
    }

    func testASecondStoreOnTheSameFileFailsUntilTheFirstOneCloses() async throws {
        let server = FakeServer()
        let store = NoteStore(server, storage: disk())
        try await store.mutate(note.key, .create(note))
        let link = folder.appendingPathComponent("link")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: folder)
        let second = NoteStore(server, storage: .disk("notes", directory: link))
        check(isStorageError(await error { try await second.get(note.key) }))
        var snapshots = second.stream(note.key, freshness: .localOnly).makeAsyncIterator()
        check(isStorageError(await snapshots.next()?.error))
        await store.close()
        check(try await second.get(note.key, freshness: .localOnly) == note)
        check(await snapshots.next()?.value == note)
    }

    func testAFailedRequestIsSentAgainUnchangedAfterARestart() async throws {
        let server = FakeServer(note)
        await server.set { $0.pushError = FakeServer.Offline() }
        let store = NoteStore(server, storage: disk())
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        check(try await store.pushPendingWrites() == false)
        var theirs = note
        theirs.text = "Changed on another device"
        await server.store(theirs)
        _ = try await store.get(note.key, freshness: .mustBeFresh)
        await store.close()

        let next = NoteStore(server, storage: disk())
        check(await next.pending.map(\.failedAttempts) == [1])
        check(try await next.pushPendingWrites() == false)
        let requests = await server.requests
        check(requests.map(\.attempt) == [1, 2])
        check(Set(requests.map(\.idempotencyKey)).count == 1)
        check(requests.allSatisfy { $0.base == note && $0.value == requests[0].value })
    }

    func testAConflictWhoseFetchFailsStopsTheOtherChangesAndRepeatsOnlyTheFetch() async throws {
        let other = Note()
        let server = FakeServer(note, other)
        let store = NoteStore(server, storage: disk())
        _ = try await store.get(note.key)
        _ = try await store.get(other.key)
        await server.store(note)
        await server.set { $0.fetchError = FakeServer.Offline() }
        try await store.mutate(note.key, .rename("Camping"))
        try await store.mutate(other.key, .rename("Hiking"))
        check(try await store.pushPendingWrites() == false)
        check(try await store.pushPendingWrites() == false)
        await store.close()
        let next = NoteStore(server, storage: disk())
        check(try await next.pushPendingWrites() == false)
        check(await server.requests.map(\.key) == [note.key])

        await server.remove(note.key)
        await server.set { $0.fetchError = nil }
        check(try await next.pushPendingWrites())
        check(await next.failed.map(\.reason) == [.notApplicable("The note couldn't be found.")])
        check(await server.requests.map(\.key) == [note.key, other.key])
    }

    func testAChangeThatANewVersionOfTheAppCantDecode() async throws {
        let old = MutationStore<NoteKey, OldChange>(storage: disk(), pushesAutomatically: false) { _ in
            nil
        } push: { _ in
            .deleted
        }
        try await old.mutate(note.key, .archive)
        await old.close()

        let store = NoteStore(FakeServer(), storage: disk())
        let writes = await store.failed
        check(writes.map(\.reason) == [.unreadable])
        check(writes.first?.mutation == nil && writes.first?.key == note.key)
        check(isStorageError(await error { try await store.retry(writes[0]) }))
        try await store.discard(writes[0])
        check(await store.failed.isEmpty)
    }

    func testAChangeWhoseKeyANewVersionOfTheAppCantDecode() async throws {
        let old = MutationStore<String, NoteChange>(storage: disk(), pushesAutomatically: false) { _ in
            nil
        } push: { _ in
            .deleted
        }
        try await old.mutate("trip", .create(note))
        await old.close()

        let server = FakeServer()
        let store = NoteStore(server, storage: disk())
        let writes = await store.failed
        check(writes.map(\.reason) == [.unreadable])
        check(writes.first?.key == nil && writes.first?.mutation != nil)
        check(isStorageError(await error { try await store.retry(writes[0]) }))
        try await store.mutate(note.key, .create(note))
        check(try await store.pushPendingWrites(), "The unreadable change doesn't stop the others.")
        check(await server.note(note.key) == note)
    }

    func testANewVersionOfTheAppWithAnotherValueType() async throws {
        let requests = Recorder<[String]>()
        let old = MutationStore<String, OldRename>(storage: disk(), pushesAutomatically: false) { _ in
            OldItem(title: "Trip")
        } push: { request in
            await requests.append([request.key, request.idempotencyKey])
            throw FakeServer.Offline()
        }
        _ = try await old.get("tried")
        _ = try await old.get("queued")
        try await old.mutate("tried", OldRename(title: "Camping"))
        try await old.mutate("queued", OldRename(title: "Hiking"))
        check(try await old.pushPendingWrites() == false)
        await old.close()

        let new = MutationStore<String, NewRename>(storage: disk(), pushesAutomatically: false) { _ in
            NewItem(title: "Trip", color: "red")
        } push: { request in
            await requests.append([request.key, request.idempotencyKey])
            check(request.base == NewItem(title: "Trip", color: "red"))
            return .saved(request.value!)
        }
        check(try await new.pushPendingWrites())
        check(try await new.get("queued") == NewItem(title: "Hiking", color: "red"))
        let writes = await new.failed
        check(writes.map(\.reason) == [.unreadable], "The request that was tried has old values.")
        check(writes.first?.mutation?.title == "Camping")
        try await new.retry(writes[0])
        check(try await new.pushPendingWrites())
        check(try await new.get("tried") == NewItem(title: "Camping", color: "red"))
        let list = await requests.list
        check(list.map(\.[0]) == ["tried", "queued", "tried"])
        check(list[0][1] != list[2][1])
    }

    func testDiscardingARequestThatTheServerMayHaveAcceptedMakesTheValueOutOfDate() async throws {
        let old = MutationStore<String, OldRename>(storage: disk(), pushesAutomatically: false) { _ in
            OldItem(title: "Trip")
        } push: { _ in
            throw FakeServer.Offline()
        }
        _ = try await old.get("item")
        try await old.mutate("item", OldRename(title: "Camping"))
        check(try await old.pushPendingWrites() == false)
        await old.close()

        let fetches = Recorder<String>()
        let new = MutationStore<String, NewRename>(storage: disk(), pushesAutomatically: false) { key in
            await fetches.append(key)
            return NewItem(title: "Camping", color: "red")
        } push: { _ in
            .deleted
        }
        _ = try await new.get("item")
        _ = try await new.get("item", freshness: .staleIfError)
        check(await fetches.list.count == 1)
        let writes = await new.failed
        check(writes.map(\.reason) == [.unreadable])
        try await new.discard(writes[0])
        _ = try await new.get("item", freshness: .staleIfError)
        check(await fetches.list.count == 2)
    }

    func testSavedChangesStayReadableWithNewCasesAndNewOptionalValues() async throws {
        let old = MutationStore<String, Change1>(storage: disk(), pushesAutomatically: false) { _ in
            nil
        } push: { _ in
            .deleted
        }
        try await old.mutate("item", .rename("Camping"))
        await old.close()
        let new = MutationStore<String, Change2>(storage: disk(), pushesAutomatically: false) { _ in
            nil
        } push: { _ in
            .deleted
        }
        check(await new.pending.map(\.mutation) == [.rename("Camping", emoji: nil)])
    }

    func testAPlainStoreKeepsTheQueueOfAMutationStore() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server, storage: disk())
        _ = try await store.get(note.key)
        try await store.mutate(note.key, .rename("Camping"))
        await store.close()
        let reader = Store<NoteKey, Note>(storage: disk()) { _ in nil }
        check(try await reader.get(note.key) == note)
        await reader.close()
        let next = NoteStore(server, storage: disk())
        check(try await next.get(note.key).title == "Camping")
        check(try await next.pushPendingWrites())
    }

    func testADamagedFileFailsUntilResetReplacesIt() async throws {
        let server = FakeServer(note)
        let file = folder.appendingPathComponent("notes/store.sqlite")
        try FileManager.default.createDirectory(
            at: file.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try Data(repeating: 7, count: 4096).write(to: file)
        let store = NoteStore(server, storage: disk())
        check(await error { try await store.get(note.key) } as? StoreError == .damaged)
        check(await error { try await store.mutate(note.key, .delete) } as? StoreError == .damaged)
        check(await error { try await store.pushPendingWrites() } as? StoreError == .damaged)
        let snapshot = await first(store.stream(note.key))
        check(snapshot?.error as? StoreError == .damaged)
        try await store.reset()
        check(try await store.get(note.key) == note)
    }

    func testAFolderThatCantBeCreated() async throws {
        try Data().write(to: folder)
        let store = NoteStore(FakeServer(), storage: disk())
        check(isStorageError(await error { try await store.get(note.key) }))
        check(isStorageError(await error { try await store.reset() }))
        try FileManager.default.removeItem(at: folder)
        check(await error { try await store.get(note.key) } as? StoreError == .missing)
    }

    func testResetDeletesValuesAndUnsentChanges() async throws {
        let server = FakeServer()
        let store = NoteStore(server, storage: disk())
        try await store.mutate(note.key, .create(note))
        var writes = store.pendingWrites().makeAsyncIterator()
        check(await writes.next()?.count == 1)
        try await store.reset()
        check(await writes.next()?.isEmpty == true)
        check(await store.pending.isEmpty)
        let failure = await error { try await store.get(note.key, freshness: .localOnly) }
        check(failure as? StoreError == .missing)
        check(try await store.pushPendingWrites())
        check(await server.requests.isEmpty)
    }

    func testResetAfterTheAppDeletedTheFolder() async throws {
        let store = NoteStore(FakeServer(note), storage: disk())
        _ = try await store.get(note.key)
        try FileManager.default.removeItem(at: folder.appendingPathComponent("notes"))
        try await store.reset()
        check(try await store.get(note.key) == note)
        await store.close()
    }

    func testResetCancelsRequestsAndChangesTheClientID() async throws {
        let server = FakeServer()
        await server.set { $0.isSlow = true }
        let store = NoteStore(server)
        try await store.mutate(note.key, .create(note))
        let push = Task { try await store.pushPendingWrites() }
        let read = Task { try await store.get(Note().key) }
        try await waitUntil {
            let isPushing = await server.requests.count == 1
            let isFetching = await server.fetchCount == 1
            return isPushing && isFetching
        }
        try await store.reset()
        _ = await push.result
        check(await error { try await read.value } as? StoreError == .missing)
        check(await server.cancelledPushCount == 1)
        check(await server.cancelledFetchCount == 1)
        await server.set { $0.isSlow = false }
        try await store.mutate(note.key, .create(note))
        check(try await store.pushPendingWrites())
        check(Set(await server.requests.map(\.idempotencyKey)).count == 2)
    }

    func testOpenStreamsStayEmptyAfterResetUntilTheAppUsesTheirKey() async throws {
        let server = FakeServer(note)
        let store = NoteStore(server)
        let key = note.key
        let functions: [() async throws -> Void] = [
            { _ = try await store.get(key) },
            { try await store.mutate(key, .setPinned(true)) },
            { try await store.invalidate(key) },
            { try await store.clear(key) },
            { try await store.invalidateAll() },
        ]
        var snapshots = store.stream(key).makeAsyncIterator()
        for function in functions {
            while let snapshot = await snapshots.next(), snapshot.value == nil {}
            let fetchCount = await server.fetchCount
            try await store.reset()
            let empty = await snapshots.next()
            check(empty?.value == nil && empty?.isFetching == false && empty?.isMissing == false)
            try await Task.sleep(nanoseconds: 20_000_000)
            check(await server.fetchCount == fetchCount)
            try await function()
        }
        while let snapshot = await snapshots.next(), snapshot.value == nil {}
    }
}

private enum OldChange: StoreMutation {
    case archive
    func apply(to value: Note?) -> Note? { value }
}

private struct OldItem: Codable, Equatable { var title: String }

private struct NewItem: Codable, Equatable {
    var title: String
    var color: String
}

private struct OldRename: StoreMutation {
    var title: String
    func apply(to item: OldItem?) throws -> OldItem? {
        guard item != nil else { throw NoteNotFound() }
        return OldItem(title: title)
    }
}

private struct NewRename: StoreMutation {
    var title: String
    func apply(to item: NewItem?) throws -> NewItem? {
        guard var item else { throw NoteNotFound() }
        item.title = title
        return item
    }
}

private enum Change1: StoreMutation, Equatable {
    case rename(String)
    func apply(to value: String?) -> String? { value }
}

private enum Change2: StoreMutation, Equatable {
    case rename(String, emoji: String?)
    case archive
    func apply(to value: String?) -> String? { value }
}
