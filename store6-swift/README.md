# Store for Swift

`Store6` is a Swift package for iOS 15 and macOS 12 or later. A `Store` keeps a server's values on the
device and fetches them when the app needs them. A `MutationStore` also accepts changes while the
device is offline, shows them at once, and sends them to the server later.

The app needs no Kotlin code. The package uses the Kotlin library [Store 6](../README.md) as a
compiled framework.

## Status

The package has no release yet, and you can't add it by this repository's URL. To try it, build the
framework on a Mac with Xcode and JDK 17:

    git clone --branch store6 https://github.com/MobileNativeFoundation/Store.git
    cd Store
    ./gradlew :store6-swift:assembleStore6KotlinDebugXCFramework

Then add the folder `store6-swift` to your Xcode project as a local package, and the library `Store6`
to your app's target. This is a debug build, so don't release an app with it.

## Read values

```swift
import Foundation
import Store6

struct Note: Codable, Equatable, Sendable {
    let id: UUID
    var title: String
}

// `api` is your app's own code for requests to its server.
let notes = Store<UUID, Note>(storage: .disk("notes")) { id in
    try await api.note(id)  // nil if the server has no such note
}

func printTitle(of id: UUID) async throws {
    print(try await notes.get(id).title)
}

func printChanges(of id: UUID) async {
    for await snapshot in notes.stream(id) {
        print(snapshot.value?.title ?? "No title", snapshot.isFetching ? "(loading)" : "")
    }
}
```

By default, `get` and `stream` use the value on the device, and fetch it only if there is none or if the
app marked it as out of date with `invalidate`. Pass a `Freshness`, such as `.maxAge(60)` or
`.mustBeFresh`, to ask for a newer value.

`get` returns the value. If the device has none that it may use, it waits for a fetch. If that fetch
fails, `get` throws the error of your closure. If the server has no such value, it throws
`StoreError.missing`.

`stream` yields a snapshot of the current state, and a new one after each change. A snapshot contains
the `value`, whether a fetch is running (`isFetching`), and whether the store knows that the value
doesn't exist (`isMissing`). A failed fetch doesn't end the stream. The snapshot's `error` then contains
the error of your closure.

If the server supports ETags, the closure can take the ETag of the value on the device as a second
argument. It then returns `.value(note, etag: newETag)`, `.notModified` or `.missing`.

Create one store for each kind of value when the app launches, for example in the initializer of your
`App` type, and share it. Swift creates a global variable like `notes` above only when the app first
uses it. While a store is open, a second store with the same name (`"notes"`) can't use the file. `get`
of the second one throws `StoreError.storage`, and its snapshots contain that error. A store closes when
you call `close()` or when nothing refers to it anymore.

A key can be any type that is `Codable`, `Hashable` and `Sendable`, but it must encode to the same JSON
each time, because the store finds a value by that JSON. So don't use a key with a `Set`, or with a
dictionary whose keys aren't strings or integers. If an update of the app renames a property of the key,
the store fetches the values again, and can't send the changes that the old version saved.

## Show a value in SwiftUI

```swift
import Store6
import SwiftUI

struct NoteView: View {
    let id: UUID
    let notes: Store<UUID, Note>

    var body: some View {
        StoreReader(id, in: notes) { snapshot in
            if let note = snapshot.value {
                Text(note.title)
            } else if snapshot.isMissing {
                Text("This note isn't available anymore.")
            } else if let error = snapshot.error {
                Text(error.localizedDescription)
            } else {
                ProgressView()
            }
        }
    }
}
```

## Change values

To change values, replace the `Store` above with a `MutationStore`. `MutationStore<UUID, NoteChange>` is
a subclass of `Store<UUID, Note>`, so everything above also works with it. Declare the changes as a
type:

```swift
enum NoteChange: StoreMutation {
    case rename(String)
    case delete

    func apply(to note: Note?) throws -> Note? {
        switch self {
        case .rename(let title):
            guard var note else { throw NoteNotFound() }
            note.title = title
            return note
        case .delete:
            return nil
        }
    }
}

struct NoteNotFound: Error {}

let notes = MutationStore<UUID, NoteChange>(storage: .disk("notes")) { id in
    try await api.note(id)
} push: { request in
    let answer = try await api.send(request.mutation, to: request.key, id: request.idempotencyKey)
    switch answer.status {
    case 200: return .saved(answer.note)
    case 204: return .deleted
    case 404, 409: return .conflict
    case 400, 403: return .rejected(reason: answer.message)
    default: throw URLError(.badServerResponse)
    }
}

func rename(_ id: UUID, to title: String) async throws {
    try await notes.mutate(id, .rename(title))
}
```

`mutate` returns when the change is saved on the device. Reads then include the change, and it
survives a restart of the app until the server has it. If `apply` throws, `mutate` throws the same
error and saves nothing.

The store sends changes when it is created, after each `mutate`, when the app comes to the
foreground, and when the network returns or changes. After a failed `push`, it waits for 30 seconds
before it tries again, and longer after each further failure, up to 1 hour. A new change doesn't end
this delay, but the foreground and the network do.

The store calls `push` for one change at a time. The result decides what happens to the change:

| `push` | What the store does |
| --- | --- |
| returns `.saved` or `.deleted` | Saves the server's answer. The change is done. |
| returns `.conflict` | Fetches the server's value and applies the change to it. If the value stays the same, the change is done. Otherwise, calls `push` again with the new value and a new `idempotencyKey`. If that fetch fails, or after five conflicts of one change in a row, waits like after a failed `push`. |
| returns `.rejected` | Gives up on the change. |
| throws an error | Sends the same request again later, and no other change until then. |

The store gives up on a change in four cases:

- `push` returns `.rejected`.
- `push` returns `.conflict` three times in a row, and the server's value (and its ETag, if `fetch`
  returns one) is the same each time.
- `apply` throws an error for a newer value of the server, or returns a value that can't be encoded.
- An update of the app can't decode the change or its key.

Reads no longer include such a change. `failedWrites()` returns an `AsyncStream` with the list of
failed changes. Show them to the user. Pass one to `retry` to send it again, or to `discard` to delete
it.

The app and its server have to do their part:

- Return `.rejected` for an error that another try can't fix. If `push` throws each time, the store
  never sends the other changes.
- Expect the same request twice, because the server's answer can get lost. The second request has the
  same `idempotencyKey`, so a server that remembers this key applies the change once. Without that, a
  change such as "add 1" can count twice. Answer the second request with the newest value, because the
  store shows that answer until the next fetch.

When the user signs out, call `reset()` on each store. It deletes all saved values and all unsent
changes. To send the changes first, call `pushPendingWrites()`. It returns `true` if none is left.

The closures `fetch` and `push` must not wait for `reset()`, `close()` or `pushPendingWrites()`. These
functions wait for the closures to end, so neither would ever return. If the server ends the user's
session, for example, start a new `Task` in the closure, call `reset()` there, and throw an error.

## Limits

- The package supports iOS devices, iOS simulators, and Macs with Apple silicon. It doesn't support
  tvOS, watchOS, or Mac apps on Intel processors.
- Two processes must not use the same store, and the store can't detect that. Don't open a store of
  the app in a widget or another app extension.
- Backups leave out the store's folder, so restoring a backup doesn't bring back unsent changes.
- The store can't start the app in the background. To send changes while the app is in the background,
  call `pushPendingWrites()` in a background task of the app.
- The package can't use a store that the app creates in its own Kotlin framework. For that,
  [call Store's Kotlin API from Swift](https://store.mattramotar.dev/docs/store6/guides/swift).

## Develop the package

`swift/` contains the public Swift API. It calls the Kotlin code in `src/` through the framework
`Store6Kotlin`, which isn't part of the public API. From the repository root, run the commands below.
Only the first one works without a Mac.

    ./gradlew :store6-swift:jvmTest
    ./gradlew :store6-swift:assembleStore6KotlinDebugXCFramework
    swift test --package-path store6-swift
