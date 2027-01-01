#if canImport(SwiftUI)
import Combine
import SwiftUI

/// Reads one key of a store and builds its content from the newest snapshot.
///
/// The view reads the key from its first update until SwiftUI removes it, also while another screen
/// covers it. If the key changes, the content starts again with an empty snapshot and new state.
@MainActor
public struct StoreReader<Key, Value, Content>: View
where Key: Codable & Hashable & Sendable, Value: Codable & Equatable & Sendable, Content: View {
    private let key: Key
    private let store: Store<Key, Value>
    private let freshness: Freshness
    private let content: (StoreSnapshot<Value>) -> Content

    public init(
        _ key: Key,
        in store: Store<Key, Value>,
        freshness: Freshness = .cachedOrFetch,
        @ViewBuilder content: @escaping (StoreSnapshot<Value>) -> Content
    ) {
        self.key = key
        self.store = store
        self.freshness = freshness
        self.content = content
    }

    public var body: some View {
        SnapshotView(snapshots: { store.stream(key, freshness: freshness) }, content: content)
            .id(Subject(store: ObjectIdentifier(store), key: key, freshness: freshness))
    }

    private struct Subject: Hashable {
        let store: ObjectIdentifier
        let key: Key
        let freshness: Freshness
    }
}

@MainActor
private struct SnapshotView<Value: Sendable, Content: View>: View {
    @StateObject private var observation: Observation<Value>
    private let content: (StoreSnapshot<Value>) -> Content

    init(
        snapshots: @escaping () -> AsyncStream<StoreSnapshot<Value>>,
        content: @escaping (StoreSnapshot<Value>) -> Content
    ) {
        _observation = StateObject(wrappedValue: Observation(snapshots()))
        self.content = content
    }

    var body: some View {
        content(observation.snapshot)
    }
}

/// Holds the newest snapshot. A `.task` modifier can't do this, because SwiftUI doesn't run the task
/// of a content that is empty at first.
@MainActor
private final class Observation<Value: Sendable>: ObservableObject {
    @Published private(set) var snapshot = StoreSnapshot<Value>()
    private var task: Task<Void, Never>?

    init(_ snapshots: AsyncStream<StoreSnapshot<Value>>) {
        task = Task { [weak self] in
            for await snapshot in snapshots {
                self?.snapshot = snapshot
            }
        }
    }

    deinit {
        task?.cancel()
    }
}
#endif
