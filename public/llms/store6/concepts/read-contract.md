# The read contract: stream, get, and origins

Canonical page: https\://store.mattramotar.dev/docs/store6/concepts/read-contract

Markdown: https\://store.mattramotar.dev/llms/store6/concepts/read-contract.md

Source kind: site-authored; source path: content/docs/store6/concepts/read-contract.mdx

One failure rule, four result kinds, accurate origins, and the lifecycle of a Store stream.

A Store has two read operations, `stream` and `get`, and one failure rule. `stream` emits failures
as values and never throws them at your collector. `get` returns a value or throws, and never
emits partial states. This page describes the contract of the `Store` interface in `store6-core`.
It holds for every store you build, from a small store that keeps values only in memory to one
backed by persistence and optimistic writes.

```kotlin
public fun stream(key: K, freshness: Freshness = Freshness.CachedOrFetch): Flow<StoreResult<V>>

public suspend fun get(key: K, freshness: Freshness = Freshness.CachedOrFetch): V
```

> **Note**
>
> `store6-core` is on the stable track, but the API is **not frozen** until the beta01 freeze
> candidate. Nothing on this page needs an experimental opt in. `stream`, `get`, `close`,
> `StoreResult`, and `Origin` are public API. To implement `Store` yourself, you opt in to
> `DelicateStoreApi`, because your implementation must uphold every rule on this page.

## Follow the failure rule

**`stream` never throws retrieval failures.** When retrieving a key, fetcher and source of truth
failures arrive as `StoreResult.Error` values instead of exceptions. Your collector receives the
failure as data, decides how to render it, and keeps collecting a live flow, with one exception
covered below.

**`get` never emits.** It returns the value or throws `StoreException`. `get` throws in these
cases:

* Fetching or source of truth access failed.
* A `clear`, `clearNamespace`, or `clearAll` discarded the fetch that the call was waiting for.
* `Freshness.LocalOnly` found no local value.
* The server reported a deletion.
* `FetcherResult.NotModified` or `FetchPlan.Skip` applied with no resident value.

Both operations throw `IllegalStateException` with the message `Store is closed.` when the store is
closed. That is a bug in the caller, which kept a reference after `close()`, not a retrieval
failure. See [Errors and failure handling](https://store.mattramotar.dev/llms/store6/concepts/errors.md) for the structured error
vocabulary behind `StoreResult.Error` and `StoreException`.

## Handle the four result kinds

`StoreResult` is a sealed interface with four kinds, so an exhaustive `when` covers every case:

* **`Loading`**: the store has no resident value it can serve under the policy in effect. A resident
  value is one that Store holds in memory for the key. When `Freshness.MustBeFresh` withholds a
  resident value, the stream emits `Loading`.
* **`Data(value, origin, age, isStale, refreshing)`**: a value, with its source, the time since it
  was committed, whether it is stale, and whether a fetch was in flight for the key when Store
  emitted the result. If Store will drop the answer of that fetch because of a later write,
  `refreshing` is `true` only if the stream then fetches again. A value is stale when it is invalidated, past the age bound of the policy, or
  missing freshness metadata.
* **`Revalidated(age)`**: the not modified result of a conditional fetch. The server confirmed that
  the current value is still fresh, and Store refreshed its metadata. `age` is the time since the
  last commit, measured at revalidation. Store emits no new `Data` frame, because there is no new
  value. If the last value that the stream emitted differs from the confirmed one, or if a
  `CachedOrFetch` or `StaleIfError` stream shows no value, the stream emits `Data` first.
* **`Error(error, servedStale)`**: a retrieval failure, with a structured `StoreError` and whether
  Store served a stale value with it.

A collector that handles only `Loading`, `Data`, and `Error` misses the signal that nothing
changed. After a conditional fetch returns not modified, the store emits one `Revalidated`, not a
redundant `Data`. Handle all four, as the quickstart program does:

```kotlin
users.stream(UserKey("1")).take(2).collect { result ->
    when (result) {
        is StoreResult.Loading -> println("Loading…")
        is StoreResult.Data -> println("Data(name=${result.value.name}, origin=${result.origin})")
        is StoreResult.Revalidated -> println("Revalidated(age=${result.age})")
        is StoreResult.Error -> println("Error(${result.error})")
    }
}
```

After a `Data` frame with `refreshing = true`, the stream always reports the end of that fetch. If
the stream's own fetch brings no new value, it emits `Error` or `Revalidated`. If a fetch of another
caller brings no new value, the stream emits the same value again with `refreshing = false`. So you
can use `refreshing` for a loading indicator. [Important defaults](https://store.mattramotar.dev/llms/store6/important-defaults.md)
describes the cases in which the stream emits `Loading` instead.

## Read the origin

Every `Data` frame names its source. `Origin` is an enum with four values:

| Origin    | Meaning                                                     |
| --------- | ----------------------------------------------------------- |
| `MEMORY`  | The value came from resident state in memory.               |
| `SOT`     | The value came from the store's persistent source of truth. |
| `FETCHER` | The store's configured fetcher produced the value.          |
| `OVERLAY` | The value reflects an overlay applied above stored data.    |

The origin is part of the contract. A network commit is `FETCHER`, an external durable change is
`SOT`, and an optimistic write is `OVERLAY`. [Important defaults](https://store.mattramotar.dev/llms/store6/important-defaults.md)
lists these guarantees.

Two rules apply to `OVERLAY` frames:

* **Overlay frames are always fresh.** Store sets `age = Duration.ZERO` and `isStale = false` on
  every overlay frame, because the user just wrote the value. Only `refreshing` changes on an
  overlay frame. Drive a pending write indicator from `origin == Origin.OVERLAY`, not from
  `isStale`. An indicator driven by `isStale` never shows for a pending write. See
  [the stability policy](https://store.mattramotar.dev/docs/store6/stability#9-reading-pending-writes-and-staleness) and the
  [pending write UI guide](https://store.mattramotar.dev/llms/store6/mutations/pending-write-ui.md).
* **A configured overlay never projects `get`.** Overlays apply only to `stream`, so `get` doesn't
  see an optimistic write. It reads committed data. To observe your own optimistic write, collect
  `stream`.

## Rely on conflation to keep lifecycle signals

A slow collector never blocks a fast one or the engine. When a collector falls behind, the store
conflates results **by kind**:

* A newer `Data` replaces an older queued `Data`. The slow collector skips intermediate values and
  observes the latest row.
* **Another kind never replaces** a queued `Loading`, `Error`, or `Revalidated`. Only a newer
  signal of the same kind can replace an older queued one, so the kind itself is never lost.

In UI code, you might not see every intermediate value. You always see that a load started, a
fetch failed, or the server confirmed freshness, and every collector eventually observes the
latest row. [Important defaults](https://store.mattramotar.dev/llms/store6/important-defaults.md) lists these guarantees.

## Render servedStale errors

`StoreResult.Error` carries `servedStale`. It is `true` when a refresh or a source of truth read
fails while Store is serving a stale resident value under `Freshness.CachedOrFetch` or
`Freshness.StaleIfError`. Otherwise it is `false`.

When `servedStale` is `true`, the user still sees usable content, because the stale value was
emitted before the failure. Show the error over that content, and don't blank the screen. When
`servedStale` is `false`, a value can still be on screen, such as an optimistic value or the last
value before a source of truth read failed. Show a full error state only when no value is on screen.
See [Errors and failure handling](https://store.mattramotar.dev/llms/store6/concepts/errors.md) for the `StoreError` vocabulary that
says *what* failed.

## Failure trace: invalidated persisted data

This trace applies under four conditions: the first cold subscription after restart, a durably
invalidated persisted row, the default freshness validator, and `Freshness.CachedOrFetch`.
Wall clock age alone does not trigger this fetch. A custom `FreshnessValidator` can plan differently.

1. Store loads the persisted row into resident state and requests an unconditional fetch with
   `etag=null`. The durable record may still retain its stored ETag.
2. The first public result is `Data(origin=Origin.SOT, isStale=true, refreshing=true)`.
3. A queued stale `Data` replay can occur before the error, without an intervening `Loading`.
4. `Bookkeeper.recordFailure` completes before Store emits the public error.
5. The failed refresh produces `Error(StoreError.Fetch, servedStale=true)`, and the stream remains
   live.

After hydration populates memory, a later resident replay can carry `Origin.MEMORY`.

## Know when a stream ends on failure

One failure completes a stream: a fetch or revalidation failure in the initial cycle of
`Freshness.MustBeFresh`. It emits one `Error` and completes the flow. `MustBeFresh` never serves a
resident value, so when the fresh fetch fails, the stream has nothing left to do. Every other
failure, under every other policy, leaves the flow live. The error arrives as a value, and
collection continues.

> **Tip**
>
> Don't wrap stream collection in `try` and `catch` to handle retrieval errors. Errors arrive as
> `StoreResult.Error` values, and the stream stays live after one, except when the initial cycle of
> `Freshness.MustBeFresh` fails. If you handle failures in a `catch` block, your UI never renders
> those values. A `catch` block around `collect` sees the `IllegalStateException` of a closed store,
> cancellation, and an exception from a custom `Overlay`, `FreshnessValidator`, or `StoreTelemetry`. A
> fetcher that throws `CancellationException`, which includes a `withTimeout` timeout, cancels the
> stream and emits no `Error`.

## Expect streams to stay open

A stream has no natural end. The flow stays active until its collector is cancelled, the store is
closed, or a fetch that it waits for throws a `CancellationException`. It keeps reporting later
values:

* **Refetches after invalidation.** After `invalidate(key)`, an active stream observes the
  refetched data. If a fetch was already running, Store saves its answer, the value stays stale, and
  one more fetch follows.
* **The missing value after a clear.** After `clear(key)`, an active stream observes `Loading`,
  because the value is gone, and then the refetched data.
* **Refetches of an old value.** With `Freshness.MaxAge`, an active stream fetches again each time
  its value gets older than the bound. See [Freshness
  policies](https://store.mattramotar.dev/docs/store6/concepts/freshness#maxagenotolderthan).

See [Invalidate or clear](https://store.mattramotar.dev/llms/store6/invalidate-vs-clear.md) for what each maintenance call makes
streams observe.

Concurrent collectors and callers for one key share one fetch, and all of them observe its
outcome. See [Memory, eviction, and store lifecycle](https://store.mattramotar.dev/llms/store6/concepts/memory-and-lifecycle.md)
for how sharing, eviction, and collector lifecycle interact.

## Close the store

`close()` releases the resources the store owns and cancels its work in flight. Collectors and
value requests that wait on that work are cancelled. Every later call to any operation fails with
`IllegalStateException` and the message `Store is closed.` Calling `close()` again has no effect.

## Resolve reads at a glance

Every data result names the boundary that supplied the value. Origin and freshness are separate.
Read `origin` for the source, then read `isStale` and `refreshing` for lifecycle state.

| Origin           | Resolution boundary | Meaning                                                                         |
| ---------------- | ------------------- | ------------------------------------------------------------------------------- |
| `Origin.MEMORY`  | Resident replay     | The collector receives a value already resident in this engine.                 |
| `Origin.SOT`     | Source of truth     | A read from or write to the source of truth supplied the confirmed value.       |
| `Origin.FETCHER` | Fetcher             | The configured fetcher produced or revalidated the authoritative value.         |
| `Origin.OVERLAY` | Stream projection   | An overlay projected over confirmed residence or confirmed absence for streams. |

> **Info: Important default**
>
> With Store 6's default freshness validator, wall clock age alone never makes` Freshness.CachedOrFetch` fetch. It fetches when no resident value exists, freshness metadata is missing, the resident is invalidated, or durable status marks it stale. Use `Freshness.MaxAge` when elapsed age should participate. A custom` FreshnessValidator` may plan differently, and` Freshness.MustBeFresh` follows different serving and failure rules.

With Store 6's default freshness validator and` Freshness.CachedOrFetch`, the first cold stream after restart serves a durably invalidated persisted row as` Data(origin=Origin.SOT, isStale=true, refreshing=true)`. If its refresh fails, the stream emits `Error(StoreError.Fetch, servedStale=true)` without an intervening `Loading`, and the stream stays live.

`Bookkeeper.recordFailure` completes before that fetch error is emitted. Hydrated resident metadata does not reuse the persisted ETag, so a fetch planned from that state sees `etag=null`. After the first hydrated emission, a later resident emission may use `Origin.MEMORY`.

Read the [read contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md) for the complete stream and point read semantics. Use the [freshness policies](https://store.mattramotar.dev/llms/store6/concepts/freshness.md) to choose when a fetch participates.

## Next steps

* [Freshness policies](https://store.mattramotar.dev/llms/store6/concepts/freshness.md): how Store plans each read and what
  triggers a fetch.
* [Errors and failure handling](https://store.mattramotar.dev/llms/store6/concepts/errors.md): the structured `StoreError`
  vocabulary behind `Error` and `StoreException`.
* [Invalidate or clear](https://store.mattramotar.dev/llms/store6/invalidate-vs-clear.md): what streams observe after each
  maintenance call.
* [Compose integration](https://store.mattramotar.dev/llms/store6/compose.md): collecting this contract in UI.
* [Quickstart](https://store.mattramotar.dev/llms/store6/quickstart.md): the full program that this page's snippet comes from.
