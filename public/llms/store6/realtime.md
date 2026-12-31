# realtime

Canonical page: https\://store.mattramotar.dev/docs/store6/realtime

Markdown: https\://store.mattramotar.dev/llms/store6/realtime.md

Source kind: source-synced; source path: realtime/README.md

Source revision: 00b2c7f419ccb727f54e40e07f46426c699a2376

This artifact maps realtime frames that the application owns onto Store operations. The
application supplies a `Flow<RealtimeMessage<K, V>>` or calls `apply` for each frame. This artifact
does not open a WebSocket or SSE connection and does not choose a wire format.

Every public entry point is `@ExperimentalStoreApi`. The Store seams it consumes
(`StoreWriteHandle`, `Store.runtime()`, `Store.invalidate*`, `Store.clear`) are freeze
candidates and are not frozen. See [STABILITY.md](https://store.mattramotar.dev/llms/store6/stability.md).

## Install

`store6-realtime` is on Maven Central. Import the BOM to keep it on the same version as
`store6-core`:

```kotlin
repositories {
    mavenCentral()
    google()
}
```

```kotlin
kotlin {
    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project.dependencies.platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha04"))
                implementation("org.mobilenativefoundation.store:store6-realtime")
            }
        }
    }
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-realtime:6.0.0-alpha04`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](https://store.mattramotar.dev/docs/store6/quickstart#use-snapshot-builds) in the quickstart.

The module supports the same 12 targets as `core`: Android, JVM, `iosArm64`, `iosSimulatorArm64`,
`iosX64`, `macosArm64`, `watchosArm64`, `tvosArm64`, JS, WasmJS, `linuxX64`, and `mingwX64`.

## Entry points

* `realtimeBinding(store)`: adopting mode. It requires `store.runtime()`. `Upsert` commits
  through `StoreWriteHandle.applyAcknowledgement` with captured freshness evidence.
  `Unchanged` calls `confirmFresh`.
* `invalidatingRealtimeBinding(store)`: works on any `Store`, including `FakeStore` and
  `MutationStore`. `Upsert` becomes `Store.invalidate(key)`. The binding ignores `Unchanged`.
* `RealtimeBinding.apply(message)`: applies one frame. Each binding applies its frames one at a time.
* `RealtimeBinding.consume(messages)`: makes a sequential pass until the flow completes.

`realtimeBinding` throws `IllegalArgumentException` when `store.runtime()` is `null`:

```text
realtimeBinding requires an engine-backed Store. store.runtime() is null for FakeStore, decorators, and MutationStore. Use invalidatingRealtimeBinding(store) when adoption is unavailable.
```

`RealtimeBinding` owns no `CoroutineScope` and has nothing to close. Close the bound Store
when the store itself should stop.

## Vocabulary

| Message                       | Adopting binding                                            | Invalidating binding        |
| ----------------------------- | ----------------------------------------------------------- | --------------------------- |
| `Upsert(key, value, etag)`    | `writeHandle.captureFreshness`, then `applyAcknowledgement` | `Store.invalidate(key)`     |
| `Unchanged(key, etag)`        | `writeHandle.confirmFresh`                                  | Does nothing                |
| `Changed(key)`                | `writeHandle.markStale` (`Store.invalidate`)                | `Store.invalidate(key)`     |
| `ChangedNamespace(namespace)` | `Store.invalidateNamespace`                                 | `Store.invalidateNamespace` |
| `ChangedAll`                  | `Store.invalidateAll`                                       | `Store.invalidateAll`       |
| `Deleted(key)`                | `Store.clear(key)`                                          | `Store.clear(key)`          |

The binding writes `etag` as the new resident tag, including `null`. `confirmFresh` without a
resident value does nothing.

## Minimal example

```kotlin
val users = store<UserKey, User> {
    fetcher(userFetcher)
}
val pushes = realtimeBinding(users)

pushes.consume(incoming) // Flow<RealtimeMessage<UserKey, User>> from the app transport
```

To run the executable sample, use `./gradlew :realtime-sample:run`.

## Transport, reconnect, and gaps

Reconnect, backoff, and connectivity are host policy. After a gap in which the host might have
missed frames, apply `ChangedAll` or `ChangedNamespace` for the affected space before you resume
messages for individual keys. The binding does not detect gaps.

`consume` applies messages in arrival order and backpressures the flow while a Store
operation is in flight. It preserves order across keys. Failures propagate as a thrown
`StoreException` or `IllegalStateException` (`Store is closed.`). Messages that the binding
already applied stay applied.

An adopting `Upsert` commits the value and resident ETag under one engine writer lock. Freshness
depends on evidence captured before that operation. A key, namespace, or global invalidation that
arrives after that capture leaves the value stale. The binding does not cancel a fetch that is
already in flight, but Store drops the answer of that fetch, because it can be older than the
adopted value. If a read or stream still needs a fetched value, Store fetches again. A dropped
answer can also contain a change that the server made after the one in the `Upsert`. Store shows that
change after its message arrives or after the next fetch.

A custom write handle that inherits the default `applyAcknowledgement` marks the key stale and
applies the value without claiming freshness. Implementations need their own writer and freshness
fences to provide the engine's stronger acknowledgement behavior.

## MutationStore

`MutationStore` withholds `store.runtime()`, so `realtimeBinding` cannot adopt through the
write handle. Use `invalidatingRealtimeBinding(mutationStore)`. On reconnect, the host still
calls `MutationStore.drain()` or `drain(key)` to flush the mutation journal. Those are
separate passes.

## Telemetry

`Store.invalidate*` and `Store.clear` produce `KeyEvents` and, when telemetry is configured,
`StoreTelemetry` callbacks. Engine `StoreWriteHandle.applyAcknowledgement` emits
`KeyEvents.Written(origin = SOT)`.
`confirmFresh` emits no events. An active stream that emits again after either one fires
`StoreTelemetry.onServe` when telemetry is configured. This artifact adds no event vocabulary
and does not decide a wire format.
