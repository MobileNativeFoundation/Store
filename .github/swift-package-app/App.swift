import Foundation
import Store6

struct Note: Codable, Equatable, Sendable {
    var title: String
}

enum NoteChange: StoreMutation {
    case rename(String)

    func apply(to note: Note?) -> Note? {
        switch self {
        case .rename(let title): return Note(title: title)
        }
    }
}

@main
enum App {
    static func main() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let notes = MutationStore<Int, NoteChange>(storage: .disk("notes", directory: folder)) { _ in
            Note(title: "Fetched")
        } push: { request in
            .saved(request.value ?? Note(title: "Deleted"))
        }
        let fetched = try await notes.get(1)
        try await notes.mutate(1, .rename("Renamed"))
        let sent = try await notes.pushPendingWrites()
        let renamed = try await notes.get(1)
        guard fetched.title == "Fetched", sent, renamed.title == "Renamed" else {
            fatalError("Fetched \(fetched), sent: \(sent), then read \(renamed).")
        }
        await notes.close()
        try FileManager.default.removeItem(at: folder)
        print("The app fetched, changed, and sent a value.")
    }
}
