# Store for Swift

`Store6` is a Swift library for iOS 15 and macOS 12 or later. A `Store` keeps a server's values on the
device and fetches them when the app needs them. A `MutationStore` also accepts changes while the
device is offline, shows them at once, and sends them to the server later.

The app needs no Kotlin code. The package uses the Kotlin library
[Store 6](https://github.com/MobileNativeFoundation/Store/tree/store6) as a compiled framework, and makes
the app about 4 MB bigger.

## Add the package

The first version with this package is 6.0.0-alpha04. If it isn't in the
[list of releases](https://github.com/MobileNativeFoundation/Store/releases) yet, you can
[build the package yourself](#develop-the-package). To add it to an app in Xcode:

1. Choose **File > Add Package Dependencies** and enter
   `https://github.com/MobileNativeFoundation/Store`.
2. Choose the dependency rule **Exact Version** and enter `6.0.0-alpha04`. Don't use a range of
   versions, because the API can change in each alpha.
3. Add the library `Store6` to your app's target.
4. For a Mac app, set the build setting **Architectures** (`ARCHS`) of the target to `arm64`. By
   default, a release build is also made for Intel processors, which the package doesn't support.

In a `Package.swift`, add the package and its library like this. The platform versions can't be older
than these:

```swift
platforms: [.iOS(.v15), .macOS(.v12)],
dependencies: [
    .package(url: "https://github.com/MobileNativeFoundation/Store", exact: "6.0.0-alpha04"),
],
targets: [
    .target(name: "MyLibrary", dependencies: [.product(name: "Store6", package: "Store")]),
]
```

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

The store calls this closure, the parameter `fetch`, to get a value from the server. By default, `get`
and `stream` use the value on the device, and fetch it only if there is none or if it is out of date.
A value is out of date if the app called `invalidate`, or if the store saved the answer of a push and
can't tell whether an earlier fetch was newer. To ask for a newer value, pass a `Freshness`. For example,
`notes.get(id, freshness: .maxAge(60))` fetches the value if it is older than 60 seconds, and
`.mustBeFresh` always waits for a fetch.

`get` returns the value. If the device has none, or only one that is too old for the `Freshness`, `get`
waits for a fetch. If that fetch fails, `get` throws the error of your closure, or returns the old value
if you pass `.staleIfError`. If the server has no such value, `get` throws `StoreError.missing`.

`stream` yields a snapshot of the current state, and a new one after each change. A snapshot contains
the `value`, whether a fetch is running (`isFetching`), and whether the store knows that the value
doesn't exist (`isMissing`). A failed fetch doesn't end the stream. The snapshot's `error` then contains
the error of your closure.

If the server supports ETags, the closure can take the ETag of the value on the device as a second
argument. It then returns `.value(note, etag: newETag)`, `.notModified` or `.missing`.

Create one store for each kind of value when the app launches, for example in the initializer of your
`App` type, and share it. Swift creates a global variable like `notes` above only when the app first
uses it, and a store can't send changes from the last launch before that. While a store is open, the
app can't use a second one with the same name (`"notes"`): `get` of the second one throws
`StoreError.storage`, and its snapshots contain that error. A store closes when you call `close()` or
when nothing refers to it anymore.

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

`StoreReader` uses `stream` until SwiftUI removes the view. It takes a `freshness` too.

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
    case 400, 403, 413, 422: return .rejected(reason: answer.message)
    default: throw URLError(.badServerResponse)
    }
}

func rename(_ id: UUID, to title: String) async throws {
    try await notes.mutate(id, .rename(title))
}
```

`apply` gets the value on the device, or `nil` if there is none, and returns the value after the change.
If it returns `nil`, the change deletes the value. In `push`, the `request` contains the `key`, the change
(`mutation`), the server's value that it starts from (`base`) and its `etag`, the `value` after the
change, and an `idempotencyKey`.

`mutate` returns when the change is saved on the device. Reads then include the change, and it
survives a restart of the app until the server has it. If `apply` throws, `mutate` throws the same
error and saves nothing.

The store sends changes when it is created, after each `mutate`, when the app comes to the
foreground, and when the network returns or changes. If `push` throws an error, the store waits for 30
seconds before it tries again, and longer after each further error, up to 1 hour. A new change doesn't end
this delay, but the foreground and the network do. `pushPendingWrites()` doesn't wait for it.

The store calls `push` for one change at a time. The result decides what happens to the change:

| `push` | What the store does |
| --- | --- |
| returns `.saved` or `.deleted`, because the server accepted the change | Saves the server's answer. The change is done. |
| returns `.conflict`, because the server's value is no longer `base` | Fetches the server's value and applies the change to it. If this doesn't alter the value, the change is done. Otherwise, calls `push` again with the new value and a new `idempotencyKey`. If the fetch fails, or after five conflicts in a row because the server's value keeps changing, waits like after an error. |
| returns `.rejected`, because the server never accepts the change | Gives up on the change. |
| throws an error | Sends the same request again later. Until then, sends no other change. |

The store gives up on a change in four cases:

- `push` returns `.rejected`.
- `push` returns `.conflict` three times in a row, and the server's value (and its ETag, if `fetch`
  returns one) is the same each time.
- `apply` throws an error for a newer value of the server, or returns a value that can't be encoded.
- An update of the app can't decode the change or its key.

Reads no longer include such a change. `failedWrites()` returns an `AsyncStream` with the list of
failed changes. Show them to the user. Pass one to `retry` to send it again, or to `discard` to delete
it. A change that the app can't decode can only be deleted.

The app and its server have to do their part:

- Return `.rejected` for an error that another try can't fix. If `push` throws each time, the store
  never sends the other changes.
- Expect the same request twice, because the server's answer can get lost. The second request has the
  same `idempotencyKey`, so a server that remembers this key applies the change once. Without that, a
  change such as "add 1" can count twice. Answer the second request with the newest value, because the
  store shows that answer until the next fetch.

When the user signs out, call `reset()` on each store. It deletes all saved values and all changes that
the server doesn't have. To send the changes first, call `pushPendingWrites()`. It returns `true` if none
is left to send.

The closures `fetch` and `push` must not wait for `reset()`, `close()` or `pushPendingWrites()`. These
functions wait for the closures to end, so neither would ever return. If the server has ended the user's
session, for example, start a new `Task` that calls `reset()`, and then throw an error in the closure.

## Limits

- The package supports iOS devices, iOS simulators (also on a Mac with an Intel processor), and Mac
  apps on Apple silicon. It doesn't support Mac apps on Intel processors, Mac Catalyst, tvOS, visionOS,
  or watchOS.
- Two processes must not use the same store, and the store can't detect that. Don't open a store of
  the app in a widget or another app extension.
- Backups leave out the store's folder, so restoring a backup doesn't bring back unsent changes.
- The store can't start the app in the background. To send changes while the app is in the background,
  call `pushPendingWrites()` in a background task of the app.
- If the app has its own Kotlin framework, the package can't use a store from it. For that,
  [call Store's Kotlin API from Swift](https://store.mattramotar.dev/docs/store6/guides/swift).

## Develop the package

The source is in the folder
[`store6-swift`](https://github.com/MobileNativeFoundation/Store/tree/store6/store6-swift) on the branch
`store6`. `swift/` contains the public Swift API. It calls the Kotlin code in `src/` through the
framework `Store6Kotlin`, which isn't part of the public API.

Run these commands in the root folder of that branch. They need Java (JDK 17), and all except the first
one also need a Mac with Apple silicon and Xcode.

```shell
# Test the Kotlin code.
./gradlew :store6-swift:jvmTest
# Build the framework, then test the Swift code with it.
./gradlew :store6-swift:assembleStore6KotlinReleaseXCFramework
swift test --package-path store6-swift
```

To use this build in an app, add the folder `store6-swift` to its Xcode project as a local package. If
the app has the package from the URL, remove that one first, because an app can't use both.
