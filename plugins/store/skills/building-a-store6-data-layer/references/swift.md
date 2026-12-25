# Store 6 from Swift

Spellings from committed dumps `core/api/swift/skie/Store6CoreSkie.swift` and `core/api/swift/objc/Store6Core.h` at the `v6.0.0-alpha01` tag. If a name is not here, check those dumps or the Swift page in the [task map](task-map.md) before you use it.

## `onEnum(of:)` case sets

SKIE `@frozen __Sealed` enums. Switch with `onEnum(of:)`. An unknown sealed subtype hits `fatalError` inside `onEnum`. A `default` branch is not a safety net.

| Type | Cases |
| --- | --- |
| `StoreResult` | `data`, `error`, `loading`, `revalidated` |
| `Freshness` | `cachedOrFetch`, `localOnly`, `maxAge`, `mustBeFresh`, `staleIfError` |
| `StoreError` | `conflict`, `conversion`, `fetch`, `freshnessUnsatisfiable`, `missing`, `persistence` (frozen for 6.x) |
| `FetcherResult` | `deleted`, `error`, `notModified`, `success` |

```swift
switch onEnum(of: result) {
case .data(let data): /* data.value, .origin, .age, .isStale, .refreshing */
case .error(let failure): switch onEnum(of: failure.error) { /* six StoreError cases */ }
case .loading: break
case .revalidated(let frame): /* frame.age */
}
```

## Suspend ops, `close()`, `stream`

| Op | SKIE | ObjC |
| --- | --- | --- |
| `get(key:freshness:)` | `async throws -> Any` | `get(key:freshness:completionHandler:)` |
| `invalidate(key:)` / `invalidateNamespace(namespace:)` / `invalidateAll()` | `async throws` | matching `…(completionHandler:)` |
| `clear(key:)` / `clearNamespace(namespace:)` / `clearAll()` | `async throws` | matching `…(completionHandler:)` |
| `close()` | synchronous, with no async wrapper | `close()`, with no completion handler |
| `stream(key:freshness:)` | returns `Kotlinx_coroutines_coreFlow` | same, and not a completion handler op |

Store declares no `@Throws` on these operations. A `StoreException` from `get`, `invalidate*`, or `clear*` ends the process, and Swift `catch` does not receive it. Call them through Kotlin functions in your app that declare `@Throws(StoreException::class, CancellationException::class)`.

`stream` itself is not `AsyncSequence`. Wrap the returned `Kotlinx_coroutines_coreFlow` in `SkieSwiftFlow` (`SkieSwiftFlowProtocol` : `AsyncSequence`, and the public convenience init takes `SkieKotlinFlow<T>`). Iteration is scoped to the task, and cancellation is wired through the SKIE iterator. Flow elements are erased (`Any` / `AnyObject`). Do not invent a typed `StoreResult` generic if the dump does not give you one.

```swift
let flow = store.stream(key: key, freshness: freshness) // Kotlinx_coroutines_coreFlow
for await element in SkieSwiftFlow<AnyObject>(SkieKotlinFlow<AnyObject>(flow)) {
    guard let result = element as? StoreResult else { continue }
    switch onEnum(of: result) { /* four StoreResult cases */ }
}
```

## `int64_t` trap: `Duration` raw versus epoch millis

ObjC export flattens both Kotlin `Duration` and `Long` to `int64_t`. They are not the same unit. With Kotlin 2.3.20 and 2.3.21, a raw `Duration` holds a unit tag and a value in nanoseconds or milliseconds, so it is not a number in one fixed unit. Do not pass a bare integer like `5000` as if it were seconds or millis for a `Duration` field.

| Field | `int64_t` means |
| --- | --- |
| `Freshness.MaxAge.notOlderThan` | Kotlin `Duration` **raw representation** (not millis, not seconds) |
| `StoreResult.Data.age` | Kotlin `Duration` **raw representation** |
| `StoreResult.Revalidated.age` | Kotlin `Duration` **raw representation** |
| `StoreMeta.writtenAtEpochMillis` | Unix epoch **milliseconds** |
| `Bookkeeper.recordFailure` `atEpochMillis` | Unix epoch **milliseconds** |
| `WallClock.nowEpochMillis` | Unix epoch **milliseconds** |

Construct `Duration` in Kotlin. Read epoch millis fields as Unix milliseconds.

## Exception boundary

| Lane | Cancellation | Other uncaught Kotlin exceptions |
| --- | --- | --- |
| ObjC | `CancellationException` → `NSError` | **fatal**. `StoreException` from `get` is fatal, not an `NSError`. |
| SKIE | → `CancellationError` | **fatal** for suspend operations, including `StoreException` from `get`. Unexpected errors during flow `hasNext()` → `fatalError` |

## One failure channel

`stream` emits and never throws retrieval failures. `get` throws and never emits. From Swift, `get` needs the `@Throws` wrapper described under [Suspend ops](#suspend-ops-close-stream).
