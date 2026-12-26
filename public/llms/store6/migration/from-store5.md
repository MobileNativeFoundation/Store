# Migrating from Store 5

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/migration/from-store5

Markdown: https\://store.mobilenativefoundation.org/llms/store6/migration/from-store5.md

Source kind: site-authored; source path: content/docs/store6/migration/from-store5.mdx

You can adopt Store 6 gradually. Keep Store 5 in the app, move one complete screen to Store 6, and
repeat. This guide maps the Store 5 read, persistence, and write vocabulary to Store 6, and it
calls out where the behavior differs.

## Run both versions side by side

Store 5 and Store 6 artifacts can sit side by side for the whole 6.x major. You can depend on both
in one build and migrate one screen at a time.

Store 5 stays available throughout 6.x. At 6.0.0, Store 5 moves to maintenance that ships only
fixes, and its end of life date is published then.

`store5-interop` is supported for all of 6.x. It targets 6.0.0 and is not in alpha03. Until it
ships, treat the two stores as separate caches of the same backend data. Move a complete screen
instead of splitting one screen's fetch, persistence, and read sites across the two versions.

> **Note**
>
> This guide covers Kotlin callers that use the coroutine APIs. It doesn't cover RxJava (`rx2`) or
> Java callers. The `rx2` module stays on Store 5, which remains published for the whole 6.x major.

## Keep what still holds

Store 5 models read failures as `StoreReadResponse.Error` values, so a flow can keep observing its
source of truth. Store 6 keeps that split. `stream` emits `StoreResult.Error` and doesn't throw
retrieval failures to the collector. A `Freshness.MustBeFresh` failure in the initial cycle emits
one error and completes the flow. Other retrieval failures leave the flow live.

The round trip from fetcher to persistence also remains. When persistence is installed, Store
writes fetched values through it and delivers them to collectors through its reader. The Store 6
persistence contract is stricter, and the source of truth is still the observable local authority.

Concurrent callers for one key share one fetch that is in flight. This holds even when the callers
use different Store 6 freshness policies.

## Translate the builder

The builder changes from `StoreBuilder.from(...).build()` to the Store 6 DSL. A Store 5 store looks
like this:

```kotlin
val store5Users = StoreBuilder
    .from(fetcher = store5Fetcher, sourceOfTruth = store5SourceOfTruth)
    .build()
```

The Store 6 quickstart store looks like this:

```kotlin
val users = store<UserKey, User> {
    fetcher { key -> FakeApi.getUser(key.id) }
}
```

These two stores behave differently. The Store 5 store installs a source of truth, and the Store 6
store uses its in memory default. Compare them for syntax only.

A fetcher is the only required Store 6 builder input. Building without `fetcher { }`,
`fetcherOfResult { }`, or `fetcher(Fetcher)` throws `IllegalArgumentException`. A source of truth
doesn't replace the fetcher.

The other builder options are `maxIdleKeys`, `dispatcher`, and `parentScope`, which need no opt in,
and six seams that are `@ExperimentalStoreApi`: persistence, durable freshness bookkeeping,
telemetry, overlay projection, a wall clock, and a custom freshness validator.

These Store 5 builder settings work differently or have no direct replacement:

| Store 5                                | Store 6                                                                                                                                                                                                                                                                   |
| -------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `scope(...)`                           | `parentScope(...)` closes the store when the scope is cancelled. It doesn't set the dispatcher. Call `dispatcher(...)` for that. Without a parent scope, release the store with `close()`. After close, operations fail with `IllegalStateException("Store is closed.")`. |
| `cachePolicy(...)` or `disableCache()` | No TTL cache policy. `maxIdleKeys` bounds how many idle per key engines stay resident. The default is 128, and `0` destroys each engine when it goes idle. Durable rows, stale marks, and watermarks survive engine eviction.                                             |
| `validator(...)`                       | Use a `Freshness` policy on each call plus durable invalidation. The experimental `FreshnessValidator` seam plans reads. It doesn't check each item.                                                                                                                      |

Keys change shape too. Store 5 accepts any non null key. A Store 6 key implements `StoreKey` and
supplies a `namespace` and `canonicalId()`. Together they form the durable identity. Read
[Keys and namespaces](https://store.mobilenativefoundation.org/llms/store6/key-design.md) before you move persisted data or invalidation
rules.

## Translate StoreReadRequest to Freshness

Store 5 puts cache and fetch choices in `StoreReadRequest`. Store 6 takes a `Freshness` policy on
each `stream` or `get` call. Calls with different policies still share one fetch for the same key.
The sealed policy has five variants: `CachedOrFetch`, `MaxAge`, `MustBeFresh`, `StaleIfError`, and
`LocalOnly`.

| Store 5 request                                               | Store 6 translation                                                                                                                                                                                                                                                                                                                                  |
| ------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `StoreReadRequest.cached(key, refresh = false)`               | Closest match: `stream(key)` or `get(key)` with the default `Freshness.CachedOrFetch`. It fetches when nothing is local. It can also serve an invalidated local value, or one without freshness metadata, and revalidate it in the background.                                                                                                       |
| `StoreReadRequest.fresh(key)`                                 | Closest match: `Freshness.MustBeFresh`. It doesn't serve a resident value and waits for a fresh fetch. Store 5 can emit `NoNewData` when its fetcher flow is empty. Store 6 has no empty fetcher outcome. A failed `MustBeFresh` read emits `StoreResult.Error` with a structured `StoreError` from `stream`, or throws `StoreException` from `get`. |
| `StoreReadRequest.localOnly(key)`                             | `Freshness.LocalOnly`. It never calls the fetcher, reads persistence once on a memory miss, and reports `StoreError.Missing` when nothing is local.                                                                                                                                                                                                  |
| `StoreReadRequest.fresh(key, fallBackToSourceOfTruth = true)` | Closest policy: `Freshness.StaleIfError`. It prefers a fresh result and returns the stale local value if the fetch fails. The behavior is not identical.                                                                                                                                                                                             |
| `StoreReadRequest.cached(key, refresh = true)`                | No single policy. For pull to refresh, call `invalidate(key)` and keep collecting the default stream, which serves the stale value while it revalidates.                                                                                                                                                                                             |
| `StoreReadRequest.skipMemory(key, refresh)`                   | No equivalent. Store 6 doesn't let a call skip individual storage layers.                                                                                                                                                                                                                                                                            |

The [freshness guide](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md) defines all five policies and when each one
fetches. [Invalidate or clear](https://store.mobilenativefoundation.org/llms/store6/invalidate-vs-clear.md) covers refreshes that the caller
starts.

## Translate StoreReadResponse to StoreResult

Store 5 exposes `Initial`, `Loading`, `Data`, `NoNewData`, and three error shapes. Store 6 has four
result kinds:

| Store 5                                            | Store 6                                                                                                                      |
| -------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------- |
| `Initial` or `Loading`                             | `Loading`, when demand exists and no value can be served. There is no separate `Initial` kind.                               |
| `Data(value, origin)`                              | `Data(value, origin, age, isStale, refreshing)`.                                                                             |
| `NoNewData`                                        | No direct equivalent. In Store 5 it means a fetcher flow completed without data.                                             |
| `Error.Exception`, `Error.Message`, `Error.Custom` | `Error(error: StoreError, servedStale)`, with six structured `StoreError` variants.                                          |
| No Store 5 equivalent                              | `Revalidated(age)`, the not modified result of a conditional fetch. It clears staleness without emitting a redundant `Data`. |

Origins translate as follows:

| Store 5 origin       | Store 6 origin                                           |
| -------------------- | -------------------------------------------------------- |
| `Cache`              | `MEMORY`                                                 |
| `SourceOfTruth`      | `SOT`                                                    |
| `Fetcher(name)`      | `FETCHER`                                                |
| No direct equivalent | `OVERLAY`, an optimistic projection above committed data |

`StoreResult.Data` adds `age`, `isStale`, and `refreshing`. Your UI can tell residence, staleness,
and an active refresh apart without inferring them from emission order. `StoreResult.Error` adds
`servedStale`. It is true when Store served a stale resident value and the refresh then failed under
`CachedOrFetch` or `StaleIfError`.

Store 5 helpers such as `requireData()`, `dataOrNull()`, and `throwIfError()` don't carry over. In
Store 6, `get` returns a value or throws `StoreException`, and `stream` emits results and doesn't
throw retrieval failures.

Handle all four stream result kinds:

```kotlin
when (result) {
    is StoreResult.Loading -> println("Loading…")
    is StoreResult.Data -> println("Data(name=${result.value.name}, origin=${result.origin})")
    is StoreResult.Revalidated -> println("Revalidated(age=${result.age})")
    is StoreResult.Error -> println("Error(${result.error})")
}
```

See the [read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md) and
[error handling](https://store.mobilenativefoundation.org/llms/store6/concepts/errors.md) for completion and failure behavior.

## Rely on the new defaults

The default Store 6 engine behaves as follows:

* Setting the defaults by hand behaves the same as leaving them unset. This covers persistence, the
  bookkeeper, the freshness validator, the idle cap, and the dispatcher. Telemetry and the overlay
  are unset in both cases.
* Native freshness planning covers validity checks based on age or invalidation, so you don't need a
  custom `Validator` for them. Under the default policy, an invalidated value stays visible while
  one background revalidation runs.
* Store doesn't retry, back off, or fall back after a failed fetcher call. The exception is an open
  `MaxAge` stream whose value is too old, which fetches again after one more bound. Put those
  policies inside your fetcher.
* Store keeps at most 128 idle engines by default. It never evicts active collectors or work in
  flight.
* Durable invalidation tracks stale marks for each key plus namespace and global watermarks. This
  includes keys that a new Store instance hasn't read yet.

Read [Important defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md) for the full list and
[Memory and lifecycle](https://store.mobilenativefoundation.org/llms/store6/concepts/memory-and-lifecycle.md) for eviction.

## Replace clear calls

Store 5 exposes `clear(key)` and `clearAll()` for removal. Store 6 splits maintenance into two
families:

* `invalidate`, `invalidateNamespace`, and `invalidateAll` mark data stale, keep it resident, and
  signal live streams to refresh.
* `clear`, `clearNamespace`, and `clearAll` remove values and their freshness records for each key.
  They don't reset namespace and global watermarks. A stream that starts after a clear never
  replays data from before the clear.

If the value is wrong to show, clear it. If it is only old, invalidate it.

## Move MutableStore code

> **Note**
>
> `store6-mutations` is a separate experimental artifact. Every public symbol is
> `@ExperimentalStoreApi`, so its shapes can change in any release. The first graduation review is at
> 6.1, and the target for graduation is roughly 6.3. See [Stability](https://store.mobilenativefoundation.org/llms/store6/stability.md) for the
> criteria before you adopt it.

`mutationStore(...)` returns a `MutationStore`, which implements `Store`. Its read, freshness,
invalidation, clear, and close behavior follows the Store 6 read contract.

The write vocabulary is different:

* Register each named, typed intent shape once in a `MutatorRegistry`.
* Enqueue an intent with `mutate(key, ref, args)`. It returns an opaque mutation id and doesn't
  push.
* Push pending intents in the foreground with `drain(key)` or `drain()`.
* Inspect durable state with `pending(key)`, `pendingWrites()`, and `deadLetters()`.
* Handle a write that the store no longer sends with `discardDeadLetter(id)` or
  `requeueDeadLetter(id)`.

```kotlin
@OptIn(ExperimentalStoreApi::class)   // required: the whole module is experimental
val users = mutationStore(
    registry = registry,
    server = server,
    // Restart-safe key recovery is compile-time required. For keys reconstructible from the
    // identity pair, the resolver is one line:
    keyResolver = MutationKeyResolver { identity -> UserKey(identity.canonicalId) },
    valueCodecVersion = 1,
    valueCodec = userJsonCodec,
) {
    fetcher { key -> api.load(key) }
}

users.mutate(key, renameRef, Rename("new name"))   // journaled, the only write path
users.drain(key)                                   // push pending intents and adopt each ack
```

Optimistic values appear only on `stream`, with `origin == Origin.OVERLAY`, `age = Duration.ZERO`,
and `isStale = false`. `get` still reads committed data. Drive pending write UI from the origin,
not from `isStale`. `runtime()` on a mutation store returns `null`, so app code can't bypass the
journal through the raw engine write handle.

Your server must handle repeated pushes. If the server accepts a push before the local
acknowledgement receipt commits, the durable phase stays `INFLIGHT`, and a later drain can push the
same generation and idempotency key again. Once `ACKED` is durable, recovery can repeat local
adoption, effects, and retirement, but it never calls `MutationServer.push` again for that
generation.

Start with [Mutations](https://store.mobilenativefoundation.org/llms/store6/mutations.md), the
[mutations quickstart](https://store.mobilenativefoundation.org/llms/store6/mutations/quickstart.md), and the
[pending write UI guide](https://store.mobilenativefoundation.org/llms/store6/mutations/pending-write-ui.md). The
[component map](https://store.mobilenativefoundation.org/llms/store6/migration/component-map.md) maps the Store 5 write setup row by row.

## Migrate one screen

1. Keep the Store 5 dependency and the working screen in place.
2. Add the Store 6 dependencies that one screen needs.
3. Design its `StoreKey`. The namespace is what you invalidate together. `canonicalId()` includes
   everything that can change the returned data. See [Keys and namespaces](https://store.mobilenativefoundation.org/llms/store6/key-design.md).
4. Port the fetcher. Put retries and fallback policy inside it. See
   [Fetchers](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md).
5. Wire persistence through the seam or an adapter. See
   [Persistence](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md), [Room](https://store.mobilenativefoundation.org/llms/store6/room.md), and
   [SQLDelight](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md).
6. Translate collection and point read sites with the request and result tables above.
7. Delete that screen's Store 5 store, and repeat for the next screen.

Until `store5-interop` ships, the Store 5 and Store 6 instances don't share cache state. Both can
use the same backend, but invalidation and residence in one version don't update the other.

**Migrate one complete screen at a time**

Store 5 screens and one migrated Store 6 screen live in one app, with independent caches connected to the same backend.

* ONE APP
* N screens
* Store 5 cache
* One migrated screen
* Store 6 cache
* Same backend
* Store 5 screens
* Migrated screen
* Shared backend

[Open full-size diagram](https://store.mobilenativefoundation.org/diagrams/store5-migration.html)

## Next steps

* [Store 5 component to Store 6 map](https://store.mobilenativefoundation.org/llms/store6/migration/component-map.md)
* [Migrating from Store 4](https://store.mobilenativefoundation.org/llms/store6/migration/from-store4.md)
* [Read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md)
* [Freshness policies](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md)
* [Testing Store](https://store.mobilenativefoundation.org/llms/store6/guides/testing.md)
