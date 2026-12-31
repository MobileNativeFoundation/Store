# Store 6 from Swift

Canonical page: https\://store.mattramotar.dev/docs/store6/guides/swift

Markdown: https\://store.mattramotar.dev/llms/store6/guides/swift.md

Source kind: site-authored; source path: content/docs/store6/guides/swift.mdx

A Swift app can use Store 6 in two ways. An app without Kotlin code adds the Swift package. An app
that has its own Kotlin framework calls Store's Kotlin API through that framework.

## Use the Swift package

The Swift package `Store6` is for iOS 15 and macOS 12 or later. It has its own Swift API: `Store`
keeps a server's values on the device, `MutationStore` also accepts changes while the device is
offline and sends them later, and `StoreReader` shows a value in SwiftUI. The first version with this
package is 6.0.0-alpha04.

Add it with Swift Package Manager:

```swift
.package(url: "https://github.com/MobileNativeFoundation/Store", exact: "6.0.0-alpha04")
```

Pin the exact version, because the API can change in each alpha. Mac apps need Apple silicon. The
[package's README](https://github.com/MobileNativeFoundation/Store/blob/v6.0.0-alpha04/store6-swift/README.md)
has the setup in Xcode, examples, and the limits.

If your app has its own Kotlin framework, the package can't use a store from it. Use the Kotlin API
instead. The rest of this page is about that API.

## Call the Kotlin API

The following sections describe the names, sealed type bridges, coroutine wrappers, and flattened
value types that Swift code sees through the Objective-C export and SKIE. The repository commits
generated dumps of both bridges.

> **Note**
>
> `store6-core` is on the stable track, but its API is not frozen until the beta01 freeze candidate.
> The seam package is a freeze candidate and is not frozen. Every public `store6-mutations` symbol is
> `@ExperimentalStoreApi`, including symbols visible through generated Swift. The Swift package is
> experimental too. See [Stability and compatibility](https://store.mattramotar.dev/llms/store6/stability.md) for the tiers.

## Switch on sealed hierarchies

SKIE generates a `@frozen __Sealed` enum and an `onEnum(of:)` function for each Kotlin sealed
hierarchy. The core dump contains these case sets:

| Kotlin hierarchy | Generated Swift cases                                                                 |
| ---------------- | ------------------------------------------------------------------------------------- |
| `StoreError`     | `conflict`, `conversion`, `fetch`, `freshnessUnsatisfiable`, `missing`, `persistence` |
| `StoreResult`    | `data`, `error`, `loading`, `revalidated`                                             |
| `Freshness`      | `cachedOrFetch`, `localOnly`, `maxAge`, `mustBeFresh`, `staleIfError`                 |
| `FetcherResult`  | `deleted`, `error`, `notModified`, `success`                                          |

Switch on the bridged value instead of downcasting the Kotlin protocol yourself. A `StoreResult`
switch has four cases and no default branch:

```swift
switch onEnum(of: result) {
case .data(let data):
    print("data: \(String(describing: data.value))")
case .error(let failure):
    print("error: \(failure.error)")
case .loading:
    print("loading")
case .revalidated:
    print("revalidated")
}
```

The six `StoreError` variants are frozen for the 6.x major. New failure kinds must fit an existing
category through structured detail payloads. The [error contract](https://store.mattramotar.dev/llms/store6/concepts/errors.md)
explains those categories, and the [read contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md) explains
the four result states.

The generated `@frozen` marker makes these switches exhaustive for the generated framework. It
doesn't move an API to a more stable tier. A generated enum from `store6-mutations` stays
experimental even when SKIE marks it `@frozen`.

## Call suspend functions and collect flows

Kotlin `Store` has suspend operations for `get`, invalidate, and clear, plus their namespace and
global forms. The plain Objective-C export presents each suspend operation as a method with a
completion handler, including:

* `get(key:freshness:completionHandler:)`
* `invalidate(key:completionHandler:)`, `invalidateNamespace(namespace:completionHandler:)`, and
  `invalidateAll(completionHandler:)`
* `clear(key:completionHandler:)`, `clearNamespace(namespace:completionHandler:)`, and
  `clearAll(completionHandler:)`

`close()` stays synchronous. In the Objective-C header, `stream(key:freshness:)` returns a Kotlin
`Flow`.

The exported suspend methods convert `CancellationException` to an `NSError`. Other uncaught Kotlin
exceptions are fatal. An `NSError` completion argument doesn't make every `StoreException`
recoverable through this export. If a plain Objective-C integration needs a different failure
contract, expose it through a Kotlin interop facade in your app.

SKIE adds Swift concurrency wrappers. It exposes Store's suspend operations as `async throws`,
including `get` and every invalidate and clear form. Its generated
`SkieSwiftFlowProtocol<Element>` conforms to `AsyncSequence`, and `SkieSwiftFlow` creates a
`SkieSwiftFlowIterator`, so you can consume a bridged `stream` with Swift async iteration. Scope
that iteration to the owning Swift task, so task cancellation also cancels collection.

## Convert Duration in Kotlin

The Objective-C export maps both Kotlin `Duration` and Kotlin `Long` to `int64_t`. These values
don't share a unit:

| Kotlin property                           | Exported type | Meaning                                            |
| ----------------------------------------- | ------------- | -------------------------------------------------- |
| `Freshness.MaxAge.notOlderThan: Duration` | `int64_t`     | The raw tagged representation of Kotlin `Duration` |
| `StoreResult.Data.age: Duration`          | `int64_t`     | The raw tagged representation of Kotlin `Duration` |
| `StoreResult.Revalidated.age: Duration`   | `int64_t`     | The raw tagged representation of Kotlin `Duration` |
| `StoreMeta.writtenAtEpochMillis: Long`    | `int64_t`     | Milliseconds since the Unix epoch                  |

With Kotlin 2.3.21, a raw `Duration` holds a unit tag and a value in nanoseconds or milliseconds.
It is not a number in one fixed unit. Passing `5_000` to `FreshnessMaxAge(notOlderThan:)` doesn't
mean five seconds, and you can't read an exported `age` as milliseconds. `writtenAtEpochMillis` is
different, because its Kotlin API defines it as Unix epoch milliseconds.

> **Tip**
>
> Don't encode Kotlin `Duration` by hand in Swift or Objective-C. Add an interop facade in shared
> Kotlin that takes and returns a value with a clear unit, such as `maxAgeMillis` or `ageMillis`, and
> converts to `Duration` on the Kotlin side.

The [freshness guide](https://store.mattramotar.dev/llms/store6/concepts/freshness.md) explains what the age bound means.

## Check targets for each module

Each artifact declares its own Kotlin Multiplatform targets. Depending on core from an Apple target
doesn't mean every adapter or tool publishes that target.

| Module                      | Targets                                                                               | Apple impact                                                                                                                                  |
| --------------------------- | ------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| `store6-core`               | All 12 targets                                                                        | Includes `iosX64`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `watchosArm64`, and `tvosArm64`                                             |
| `store6-room`               | 8 targets, without JS, WasmJS, `mingwX64`, and `iosX64`                               | `androidx.room3` publishes no `iosX64` variant. `iosArm64` and `iosSimulatorArm64` are present.                                               |
| `store6-sqldelight`         | All 12 targets                                                                        | Runs on Apple and other native targets with a driver. On JS and WasmJS it compiles but doesn't run, because it requires a synchronous driver. |
| `store6-devtools`           | All 12 targets                                                                        | Includes the same Apple targets as `store6-core`                                                                                              |
| `store6-devtools-inspector` | Android, JVM, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, JS, and WasmJS | No watchOS or tvOS target.                                                                                                                    |

Check each module before you add it to a shared source set. An x64 iOS simulator can't resolve
`store6-room`. Use another simulator target, or another persistence implementation for that build.
See [Platform targets](https://store.mattramotar.dev/llms/store6/platforms.md) for every library.

## Compare the generated Swift surface

The repository commits generated Objective-C and SKIE dumps under `core/api/swift` and
`mutations/api/swift`. To compare your local build with them, run this from the repository root:

```shell
./gradlew checkSwiftDumps
```

The dumps show surface changes. They don't test runtime behavior, and they don't change stability
tiers. The mutations dump shows the experimental surface for review but doesn't freeze it. For
mutation guidance, start with the [mutations overview](https://store.mattramotar.dev/llms/store6/mutations.md).
