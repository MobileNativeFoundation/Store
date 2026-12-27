import Foundation
import Store6

struct Note: Codable, Equatable, Sendable {
    var id = UUID()
    var notebookID = UUID()
    var title = "Trip"
    var text = "Tent"
    var isPinned = false

    var key: NoteKey { NoteKey(notebookID: notebookID, noteID: id) }
}

struct NoteKey: Codable, Hashable, Sendable {
    let notebookID: UUID
    let noteID: UUID
}

enum NoteChange: StoreMutation {
    case create(Note)
    case rename(String)
    case setText(from: String, to: String)
    case setPinned(Bool)
    case delete

    func apply(to note: Note?) throws -> Note? {
        switch self {
        case .create(let new):
            return note ?? new

        case .rename(let title):
            guard var note else { throw NoteNotFound() }
            note.title = title
            return note

        case .setText(let old, let new):
            guard var note else { throw NoteNotFound() }
            if note.text == old {
                note.text = new
            } else if !note.text.hasSuffix(new) {
                // Another device changed the text in the meantime. Keep both versions.
                note.text += "\n\n" + new
            }
            return note

        case .setPinned(let isPinned):
            // The user can pin a note from a list before its text is on the device.
            guard var note else { return nil }
            note.isPinned = isPinned
            return note

        case .delete:
            return nil
        }
    }
}

struct NoteNotFound: LocalizedError {
    var errorDescription: String? { "The note couldn't be found." }
}

typealias NoteStore = MutationStore<NoteKey, NoteChange>

extension MutationStore where Key == NoteKey, Mutation == NoteChange {
    convenience init(
        _ server: FakeServer,
        storage: StoreStorage = .memory,
        pushesAutomatically: Bool = false
    ) {
        self.init(
            storage: storage,
            pushesAutomatically: pushesAutomatically,
            fetch: { key, etag in try await server.fetch(key, etag: etag) },
            push: { request in try await server.push(request) }
        )
    }
}

extension MutationStore {
    var pending: [PendingWrite<Key, Mutation>] {
        get async { await first(pendingWrites()) ?? [] }
    }

    var failed: [FailedWrite<Key, Mutation>] {
        get async { await first(failedWrites()) ?? [] }
    }
}

/// A server with ETags, `If-Match` and receipts for idempotency keys.
actor FakeServer {
    struct Offline: Error {}
    struct Unauthorized: Error {}

    private struct Record {
        var note: Note
        var version: Int
        var etag: String { "v\(version)" }
    }

    /// How the server behaves. Without a change, it works.
    var fetchError: (any Error)?
    var pushError: (any Error)?
    var rejection: String?
    var alwaysConflicts = false
    /// Whether the answer to the next accepted request gets lost.
    var losesAnswer = false
    var remembersRequests = true
    var isSlow = false

    /// What the server saw.
    private(set) var requests: [PushRequest<NoteKey, NoteChange>] = []
    private(set) var fetchCount = 0
    private(set) var cancelledFetchCount = 0
    private(set) var cancelledPushCount = 0
    private(set) var mostPushesAtOnce = 0

    private var records: [NoteKey: Record] = [:]
    private var receipts: [String: PushResult<NoteKey, Note>] = [:]
    private var runningPushes = 0

    init(_ notes: Note...) {
        for note in notes { records[note.key] = Record(note: note, version: 1) }
    }

    func set(_ change: @Sendable (isolated FakeServer) -> Void) { change(self) }

    func store(_ note: Note) {
        records[note.key] = Record(note: note, version: (records[note.key]?.version ?? 0) + 1)
    }

    func remove(_ key: NoteKey) { records[key] = nil }

    func note(_ key: NoteKey) -> Note? { records[key]?.note }

    func fetch(_ key: NoteKey, etag: String?) async throws -> FetchResult<Note> {
        fetchCount += 1
        do { try await waitIfSlow() } catch {
            cancelledFetchCount += 1
            throw error
        }
        if let fetchError { throw fetchError }
        guard let record = records[key] else { return .missing }
        return record.etag == etag ? .notModified : .value(record.note, etag: record.etag)
    }

    func push(_ request: PushRequest<NoteKey, NoteChange>) async throws -> PushResult<NoteKey, Note> {
        requests.append(request)
        runningPushes += 1
        defer { runningPushes -= 1 }
        mostPushesAtOnce = max(mostPushesAtOnce, runningPushes)
        do { try await waitIfSlow() } catch {
            cancelledPushCount += 1
            throw error
        }
        if let pushError { throw pushError }
        if let rejection { return .rejected(reason: rejection) }
        if alwaysConflicts { return .conflict }
        if let receipt = receipts[request.idempotencyKey] { return receipt }
        let result = apply(request)
        if remembersRequests { receipts[request.idempotencyKey] = result }
        if losesAnswer, case .saved = result {
            losesAnswer = false
            throw Offline()
        }
        return result
    }

    /// Waits until the store cancels the request, or until the server is fast again.
    private func waitIfSlow() async throws {
        while isSlow { try await Task.sleep(nanoseconds: 2_000_000) }
    }

    private func apply(_ request: PushRequest<NoteKey, NoteChange>) -> PushResult<NoteKey, Note> {
        let record = records[request.key]
        if case .delete = request.mutation {
            records[request.key] = nil
            return .deleted
        }
        if let etag = request.etag, record?.etag != etag { return .conflict }
        guard var note = record?.note else {
            guard case .create(let new) = request.mutation else { return .conflict }
            store(new)
            return .saved(new, etag: records[request.key]?.etag)
        }
        switch request.mutation {
        case .create, .delete: break
        case .rename(let title): note.title = title
        case .setText: note.text = request.value?.text ?? note.text
        case .setPinned(let isPinned): note.isPinned = isPinned
        }
        store(note)
        return .saved(note, etag: records[request.key]?.etag)
    }
}
