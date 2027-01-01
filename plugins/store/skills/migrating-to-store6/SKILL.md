---
name: migrating-to-store6
description: Use when migrating Kotlin code from Store 4 or Store 5 (org.mobilenativefoundation.store) to Store 6, when Store 5 spellings like StoreBuilder.from, Fetcher.of, SourceOfTruth.of, StoreReadRequest, StoreReadResponse, MutableStore, Validator, or store.fresh appear in code that should target Store 6, or when writing Store 6 code and unsure whether an API exists.
---

# Migrating to Store 6

## Overview

Store 6 is a redesigned API, not a renamed Store 5. **The Store 5 builder, request, and response vocabulary does not exist in Store 6.** A port that only renames packages cannot compile. Migrate by translating with the tables in [references/store5-to-store6.md](references/store5-to-store6.md), one complete screen at a time.

**Never invent a Store 6 API.** If a spelling is not in this skill, its references, the documentation pages in the [task map](references/task-map.md), or Store 6 source that you can check, assume it does not exist and say so instead of guessing. "Store 6 is mostly a rename" is false regardless of who says it.

## Ground truth

- **Packages:** `org.mobilenativefoundation.store6.core` (core) and `org.mobilenativefoundation.store6.mutations` (writes). Types are not directly under `org.mobilenativefoundation.store6`.
- **Publishing:** Store 6 is on Maven Central from `6.0.0-alpha01`, in the group `org.mobilenativefoundation.store`. Every artifact id starts with `store6-`, for example `store6-core`. Keep the version that the project already declares. For a new dependency, read the published versions from <https://repo1.maven.org/maven2/org/mobilenativefoundation/store/store6-bom/maven-metadata.xml>, import `platform("org.mobilenativefoundation.store:store6-bom:<version>")`, and leave the version off the other Store 6 artifacts. In a Kotlin Multiplatform source set, write `project.dependencies.platform(...)`. Without network access, use `6.0.0-alpha01` and say that you did not check for a newer release. Store 5 coordinates stay published for the whole 6.x major, so both can coexist in one build.
- **Builder:** `store<K, V> { fetcher { key -> value } }`. A fetcher block is the one required input, and building without one throws `IllegalArgumentException`. `fetcherOfResult { }` also needs `@OptIn(ExperimentalStoreApi::class)` up to `6.0.0-alpha04`, because its lambda returns `FetcherResult`. `StoreBuilder.from`, `Fetcher.of`, `SourceOfTruth.of`, `Validator.by`, `.validator(...)`, `.scope(...)`, and `.cachePolicy(...)` do not exist. For `.scope(...)`, use `parentScope(...)` and `dispatcher(...)`, which `6.0.0-alpha02` adds.
- **Keys:** every key implements `StoreKey` (`namespace: StoreNamespace`, `canonicalId(): String`). A key type that does not implement `StoreKey`, such as a plain `String`, does not satisfy the `K : StoreKey` bound.
- **Reads:** freshness is per call: `stream(key, freshness)` and suspending `get(key, freshness)`, default `Freshness.CachedOrFetch`. `StoreReadRequest` does not exist. Exactly five policies: `CachedOrFetch`, `MaxAge(notOlderThan)`, `MustBeFresh`, `StaleIfError`, `LocalOnly`. Age alone triggers a fetch only under `MaxAge`.
- **Results:** `StoreResult` has exactly four kinds: `Loading`, `Data(value, origin, age, isStale, refreshing)`, `Revalidated(age)`, `Error(error, servedStale)`. `StoreReadResponse`, `Initial`, `NoNewData`, `requireData()`, and `dataOrNull()` do not exist. One failure channel: `stream` emits errors and never throws retrieval failures. `get` returns a value or throws `StoreException`.
- **Persistence:** the seam `SourceOfTruth<K, V>` is installed through `persistence(...)`. Both are `@ExperimentalStoreApi` up to `6.0.0-alpha04`, and implementing the interface additionally requires that you opt in to `DelicateStoreApi`. Prefer the `store6-room` or `store6-sqldelight` adapters. Validate custom implementations with the `store6-testing` contract kit.
- **Maintenance:** `invalidate`/`invalidateNamespace`/`invalidateAll` mark data stale and keep it. `clear`/`clearNamespace`/`clearAll` destructively remove it. Decision test: clear when the value is wrong to show, invalidate when it is merely old. Lifecycle is explicit: release a store with `close()`, or from `6.0.0-alpha02` tie it to a scope with `parentScope(...)`.
- **Engine behavior you no longer build:** single flight fetch deduplication per key, stale while revalidate, invalidation (stale marks survive a restart only with a durable bookkeeper), and a bound on quiescent idle keys (`maxIdleKeys`, default 128). Store performs no retries and no fallback chain. The one exception, from `6.0.0-alpha03`, is an open `MaxAge` stream: after a failed refetch, it tries again after one more bound. Retry, backoff, and fallback policy belong inside your fetcher.

## Workflow: one screen at a time

1. Keep the Store 5 dependency and its working screens in place. Add Store 6 alongside.
2. Design the `StoreKey`. The namespace is what you invalidate together, and `canonicalId()` includes everything that can change the returned value.
3. Port the fetcher. Move retry, backoff, and fallback policy inside it. A `withTimeout` timeout is a `CancellationException`. It cancels the read and produces no `StoreResult.Error`. Use `withTimeoutOrNull` instead, and throw a different exception when it returns null.
4. Wire persistence through an adapter or the seam. Also install a durable `bookkeeper(...)`, such as `RoomBookkeeper` or `SqlDelightBookkeeper`. Without one, a persisted row has no recorded age after a restart, so `MaxAge` withholds it even when it is recent, and a `MaxAge` read fails offline. Rows that Store 5 wrote have no record in either case, so `MaxAge` withholds them until the first Store 6 fetch.
5. Translate read sites and result handling with [references/store5-to-store6.md](references/store5-to-store6.md).
6. Translate maintenance calls (invalidate versus clear) and give the store an owner that calls `close()` or cancels its `parentScope`.
7. Delete that screen's Store 5 store, then repeat. Until a Store 5 interop artifact ships, the two versions do not share cache state. Move whole screens. Never split one screen's fetch, persist, and read sites across versions.

## Common mistakes

| Mistake | Reality |
| --- | --- |
| Port by renaming imports ("it's mostly a rename") | The renamed spellings do not exist, so the port cannot compile. Translate with the tables instead. |
| `store.fresh(id)` or `impl.extensions` imports | `get(key, Freshness.MustBeFresh)` |
| Treating `StoreReadRequest.cached(key, refresh = true)` as one call | No single equivalent: collect the default `stream(key)` and call `invalidate(key)` when the caller asks to refresh |
| `when` over only Loading/Data/Error | `Revalidated` is a fourth kind. It confirms the current value and does not carry it. Keep the value that is on screen. If no value is on screen, `MaxAge` or `MustBeFresh` withheld it, even if this collector received `Data` earlier. Read it with `get(key, Freshness.LocalOnly)`. Do not do this in a mutation store, where no value means a pending delete |
| Passing a `String` key | Implement `StoreKey` |
| Carrying `Validator` over | `Freshness` on each call (usually `MaxAge`) plus `invalidate*` |
| Assuming that you never need to opt in | Up to `6.0.0-alpha04`, persistence, seams, `fetcherOfResult`, and all of mutations require `@OptIn(ExperimentalStoreApi::class)`. From `6.0.0-alpha05`, implementing a seam still requires `DelicateStoreApi`, and artifacts such as `store6-file` and `store6-paging-androidx` still require `ExperimentalStoreApi` |
| Translating `NoNewData` | No analog: a Store 6 fetcher has no outcome for an empty flow |
| Adding TTL cache config or retry wrappers around the store | No cache policy knob exists (`maxIdleKeys` bounds idle engines, not data lifetime). Retries live inside the fetcher |

## Red flags: stop and open the tables

About to type `StoreBuilder`, `Fetcher.of`, `SourceOfTruth.of`, `StoreReadRequest`, `StoreReadResponse`, `Validator`, `store.fresh(`, or a bare `String` key against Store 6? Those are Store 5 spellings. Open [references/store5-to-store6.md](references/store5-to-store6.md) before writing the line.

## References

- [references/task-map.md](references/task-map.md): documentation pages for each task, and how to check a spelling against a release
- [references/store5-to-store6.md](references/store5-to-store6.md): full translation tables and a worked before/after port
- [references/component-map.md](references/component-map.md): all eight Store 5 components, row by row
- [references/from-store4.md](references/from-store4.md): the Store 4 starting point and which rows to skip
- [references/mutations.md](references/mutations.md): `MutableStore`/`Updater` to the journaled mutation path

---

Last verified against the `v6.0.0-alpha01` tag (`232eb2c0`), except `parentScope` and `dispatcher`, which `6.0.0-alpha02` adds, and the retry of an open `MaxAge` stream, which was verified against commit `7ae0d20d` before `6.0.0-alpha03` was released, and the effect of `invalidate` during a fetch, which was verified against commit `99f31f22` before `6.0.0-alpha04` was released. Verify spellings again if you target another release.
