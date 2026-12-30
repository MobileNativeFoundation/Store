---
name: building-a-store6-data-layer
description: Use when adding Store 6 (org.mobilenativefoundation.store6) to an app or KMP module with no Store 4 or Store 5 code to migrate. This includes designing a data layer or offline cache, modeling StoreKeys, choosing Freshness, wiring Room or SQLDelight persistence, consuming a store from Compose or Swift, or being unsure whether a Store 6 API exists. For code that already uses Store 4 or Store 5, use migrating-to-store6.
---

# Building a Store 6 data layer

## Overview

Store 6 is in alpha, and its API can change between releases. Assume that your training data does not cover it. **If a spelling is not in this skill, its references, the documentation pages in the [task map](references/task-map.md), or Store 6 source that you can check, assume it does not exist and say so.** "Store 6 is Store 5 with a tidier builder" is false regardless of who says it.

Route: if legacy Store 4 or Store 5 code is present, use `migrating-to-store6`. If that skill is not installed, follow [migration/from-store5](https://store.mattramotar.dev/llms/store6/migration/from-store5.md) or [migration/from-store4](https://store.mattramotar.dev/llms/store6/migration/from-store4.md). For writes, offline sync, or conflicts, use `syncing-offline-writes-with-store6`. For tests, use `testing-store6-code`. If one of those skills is not installed, or for another task that the references do not cover, such as paging, open the pages that the [task map](references/task-map.md) lists.

## Ground truth

- **Packages:** `org.mobilenativefoundation.store6.core` (core), `.core.seam` (expert seams), `.room`, `.sqldelight`, `.compose`. Types are not directly under `org.mobilenativefoundation.store6`.
- **Publishing:** Store 6 is on Maven Central from `6.0.0-alpha01`, in the group `org.mobilenativefoundation.store`. Every artifact id starts with `store6-`, for example `store6-core`. Keep the version that the project already declares. For a new dependency, read the published versions from <https://repo1.maven.org/maven2/org/mobilenativefoundation/store/store6-bom/maven-metadata.xml>, import `platform("org.mobilenativefoundation.store:store6-bom:<version>")`, and leave the version off the other Store 6 artifacts. In a Kotlin Multiplatform source set, write `project.dependencies.platform(...)`. Without network access, use `6.0.0-alpha01` and say that you did not check for a newer release.
- **Builder:** `store<K, V> { fetcher { key -> value } }`. A fetcher block is required. Building without one throws `IllegalArgumentException`. `fetcherOfResult { }` also needs `@OptIn(ExperimentalStoreApi::class)` up to `6.0.0-alpha04`, because its lambda returns `FetcherResult`. Optional: `persistence(...)`, `bookkeeper(...)`. `Store.Builder`, `StoreBuilder.from`, `Fetcher.of`, `SourceOfTruth.of`, `Validator`, `.cachePolicy(...)`, `.memory(...)`, `.freshness(...)` on the builder, `RetryPolicy`, `MemoryPolicy`, `RoomPersister`, and `Read`/`ReadResult` do not exist.
- **Keys:** every key implements `StoreKey` (`namespace: StoreNamespace`, `canonicalId(): String`). `StoreNamespace` is a class: `StoreNamespace("users")` exposes `.value`. The canonical id is the identity and the deduplication key. The namespace is the unit of bulk operations. A bare `String` or a type that does not implement `StoreKey` does not satisfy `K : StoreKey`.
- **Reads:** freshness is per call: `stream(key, freshness)` and `get(key, freshness)`, default `Freshness.CachedOrFetch`. Exactly five policies: `CachedOrFetch`, `MaxAge(notOlderThan)`, `MustBeFresh`, `StaleIfError`, `LocalOnly`. Age alone triggers a fetch only under `MaxAge`.
- **Results:** `StoreResult` has exactly four kinds: `Loading`, `Data(value, origin, age, isStale, refreshing)`, `Revalidated(age)`, `Error(error: StoreError, servedStale)`. `StoreError` is six frozen kinds (`Fetch`, `Persistence`, `Conversion`, `FreshnessUnsatisfiable`, `Conflict`, `Missing`). `stream` emits errors and never throws retrieval failures. `get` returns a value or throws `StoreException`.
- **Persistence:** seam `SourceOfTruth<K, V>` through `persistence(...)`. Both are `@ExperimentalStoreApi` up to `6.0.0-alpha04`. Implementing the interface also needs `DelicateStoreApi`. Prefer the `store6-room` or `store6-sqldelight` adapters. Validate custom seams with `store6-testing`.
- **Maintenance:** `invalidate*` marks stale and keeps. `clear*` destroys. Decision test: clear when the value is wrong to show, invalidate when it is merely old. Maintenance operations suspend and can throw `StoreException`. `close()` is a plain function.
- **Engine behavior you do not build:** single flight deduplication per key, stale while revalidate, invalidation (stale marks survive a restart only with a durable bookkeeper), `maxIdleKeys` default 128 (a bound on idle engines, not a cap on data lifetime or row count). The engine retries the fetcher zero times and has no TTL or cache policy knob. The one exception, from `6.0.0-alpha03`, is an open `MaxAge` stream: after a failed refetch, it tries again after one more bound. Retry, backoff, and fallback belong inside the fetcher.

## Workflow: design decisions in order

1. **Model keys.** One namespace per record type. `canonicalId()` contains everything that changes the returned bytes.
2. **Write the fetcher.** Put retry, backoff, and fallback policy inside it. The engine will not retry for you. A `withTimeout` timeout is a `CancellationException`. It cancels the read and produces no `StoreResult.Error`. Use `withTimeoutOrNull` instead, and throw a different exception when it returns null.
3. **Choose persistence.** The default is in memory. The alternatives are `store6-room`, `store6-sqldelight`, or a custom seam validated with the `store6-testing` contract kit. With any of these alternatives, also install a durable `bookkeeper(...)`, such as `RoomBookkeeper` or `SqlDelightBookkeeper`. Without one, a persisted row has no recorded age after a restart, so `MaxAge` withholds it even when it is recent, and a `MaxAge` read fails offline. Check the target too. `store6-room` has no iosX64, js, wasmJs, or mingwX64 artifact, and `store6-sqldelight` compiles on JS and Wasm but does not run there.
4. **Choose `Freshness` for each read at its call site.** Offline first → default `CachedOrFetch`. Bounded trust → `MaxAge`. Refresh forced by the user → `MustBeFresh`. Tolerance of a flaky network → `StaleIfError`. Never fetch → `LocalOnly`.
5. **Place the code.** Keys, models, and the `store { }` definition live in the shared module's `commonMain`. Inject the inputs that the platform constructs (Room database instance, SQLDelight driver) from platform source sets. Android and iOS share one store instance. Room 3 KMP: common `@Database` + `@ConstructedBy` + platform `Room.databaseBuilder` actuals.
6. **Wire consumption** per platform. See [references/compose.md](references/compose.md) and [references/swift.md](references/swift.md).
7. **Assign a lifecycle owner** that calls `close()`. From `6.0.0-alpha02`, you can instead pass `parentScope(scope)` to the builder, and cancelling the scope closes the store.
8. **Wire maintenance.** Stale but not wrong → `invalidate*`. Wrong to show → `clear*`. Sign out → `clearAll()`. Staleness driven by push → `invalidate(key)`.

## Common mistakes

| Mistake | Reality |
| --- | --- |
| `Store.Builder` / `StoreBuilder.from` / `Fetcher.of` / builder `.freshness` / `Validator` / `.cachePolicy` | `store { fetcher { } }` (the DSL receiver is `StoreBuilder`, not a Store 5 factory). TTL is `MaxAge` on each read plus `invalidate*`. |
| `RetryPolicy` / retry wrapper around the store | Retries live in the fetcher body. The engine retries zero times, except on an open `MaxAge` stream from `6.0.0-alpha03`. |
| `MemoryPolicy(maxSize = 50)` or any cap on row count | No knob that caps data exists. `maxIdleKeys` (default 128) bounds idle engines, not rows. Say so honestly. |
| Bare `String` / data class key without `StoreKey` | Implement `StoreKey` (`namespace` + `canonicalId()`). Distinct record types get distinct namespaces. |
| Sign out through `invalidateAll` / `Store.clear()` | `clearAll()`. Staleness driven by push is `invalidate(key)`, not an `isStale` column on a user table. |
| `RoomPersister` / mutating user columns for Store metadata | `RoomSourceOfTruth` + `RoomBookkeeper`. Add sidecar entities and leave user tables untouched. |
| `Read` / `ReadResult` / a `when` over three kinds | `stream(key, freshness)` / `get(key, freshness)` and four `StoreResult` kinds including `Revalidated`. |
| Forgetting to opt in or to call `close()` | The adapters need `@OptIn(ExperimentalStoreApi::class)`, and `persistence(...)` needs it up to `6.0.0-alpha04`. Someone must call `close()` or cancel the store's `parentScope`. |

## Red flags: stop and open a reference

About to type `StoreBuilder.from`, `Store.Builder`, `Fetcher.of`, `SourceOfTruth.of`, `Validator`, `.cachePolicy`, `.ttl`, `.freshness(` on the builder, `RetryPolicy`, `MemoryPolicy`, `RoomPersister`, `Read.`/`ReadResult`, a retry or backoff argument on the builder, a bare `String` key, or any `room` / `sqldelight` / compose / Swift name not in the references? Stop. Open the matching reference, or the matching page in the [task map](references/task-map.md), before writing the line.

## References

- [references/task-map.md](references/task-map.md): documentation pages for each task, and how to check a spelling against a release
- [references/room.md](references/room.md): Room 3 sidecar schema, migration, `RoomSourceOfTruth` / `RoomBookkeeper`
- [references/sqldelight.md](references/sqldelight.md): wiring of generated queries, `store6_meta*` sidecars, three boundary rules
- [references/compose.md](references/compose.md): `collectAsState` / lifecycle variants, UI for the four kinds, skipping equal `Data`
- [references/swift.md](references/swift.md): SKIE `onEnum` case sets, `async throws` versus ObjC, `Duration`/`int64_t` trap

---

Last verified against the `v6.0.0-alpha01` tag (`232eb2c0`), except `parentScope`, which `6.0.0-alpha02` adds, and the retry of an open `MaxAge` stream, which was verified against commit `7ae0d20d` before `6.0.0-alpha03` was released. Verify spellings again if you target another release.
