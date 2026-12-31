#if canImport(Darwin)
import Store6
import SwiftUI
import XCTest

#if canImport(UIKit)
import UIKit
#else
import AppKit
#endif

/// Tests of what only exists on Apple platforms.
final class PlatformTests: StoreTestCase {
    private let note = Note()

    func testTheFolderIsExcludedFromBackupsAlsoAfterReset() async throws {
        let store = NoteStore(FakeServer(), storage: disk())
        for _ in 1...2 {
            try await store.reset()
            // A new URL, because a URL keeps the values that it has read.
            let values = try folder.appendingPathComponent("notes")
                .resourceValues(forKeys: [.isExcludedFromBackupKey])
            check(values.isExcludedFromBackup == true)
        }
    }

    func testTheDefaultFolder() async throws {
        var parent = try XCTUnwrap(
            FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
        )
        #if os(macOS)
        parent.appendPathComponent(Bundle.main.bundleIdentifier ?? ProcessInfo.processInfo.processName)
        #endif
        let name = "test-\(UUID())"
        let folder = parent.appendingPathComponent("Store6/\(name)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = NoteStore(FakeServer(note), storage: .disk(name))
        check(try await store.get(note.key) == note)
        check(FileManager.default.fileExists(atPath: folder.appendingPathComponent("store.sqlite").path))
        await store.close()
    }

    @MainActor
    func testTheForegroundEndsTheDelayAfterAFailure() async throws {
        let server = FakeServer()
        await server.set { $0.pushError = FakeServer.Offline() }
        let store = NoteStore(server, pushesAutomatically: true)
        try await store.mutate(note.key, .create(note))
        try await waitUntil { await server.requests.count == 1 }
        await server.set { $0.pushError = nil }
        #if canImport(UIKit)
        let foreground = UIApplication.willEnterForegroundNotification
        #else
        let foreground = NSApplication.didBecomeActiveNotification
        #endif
        NotificationCenter.default.post(name: foreground, object: nil)
        _ = await first(store.pendingWrites()) { $0.isEmpty }
        check(await server.note(note.key) == note)
    }

    #if os(macOS)
    @MainActor
    func testAStoreReaderShowsItsKeyAndStartsAgainForAnother() async throws {
        let other = Note(title: "Party")
        let store = NoteStore(FakeServer(note, other))
        var titles: [String?] = []
        func reader(_ key: NoteKey) -> some View {
            StoreReader(key, in: store) { snapshot in
                let _ = titles.append(snapshot.value?.title)
                Text(snapshot.value?.title ?? "")
            }
        }
        let view = NSHostingView(rootView: reader(note.key))
        view.frame.size = CGSize(width: 100, height: 100)
        func waitForTitle(_ title: String) async throws {
            try await waitUntil {
                view.layoutSubtreeIfNeeded()
                return titles.last == title
            }
        }

        try await waitForTitle("Trip")
        check(titles.first == .some(nil))
        try await store.mutate(note.key, .rename("Camping"))
        try await waitForTitle("Camping")

        titles = []
        view.rootView = reader(other.key)
        try await waitForTitle("Party")
        check(!titles.contains("Camping"), "The content must not show the old value for the new key.")
    }
    #endif
}
#endif
