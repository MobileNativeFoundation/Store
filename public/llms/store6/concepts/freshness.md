# Freshness policies

Canonical page: https\://store.mattramotar.dev/docs/store6/concepts/freshness

Markdown: https\://store.mattramotar.dev/llms/store6/concepts/freshness.md

Source kind: site-authored; source path: content/docs/store6/concepts/freshness.mdx

The five Freshness policies, what triggers a fetch, serving stale values while revalidating, typed StoreMeta, and the read planning seam.

Freshness is a **parameter on each call**, not store configuration. Every `stream` and every `get`
takes a `Freshness` policy that says how fresh a value must be before Store serves it. Store plans
each read from resident availability, invalidation state, typed metadata, and that policy. A
resident value is one that Store holds in memory for the key. Both `stream` and `get` default to
`Freshness.CachedOrFetch`.

Because the policy travels with the call, two screens can read the same key with different needs
from one store. A list view can accept any resident value, and a checkout flow can require a fresh
fetch. Concurrent requests for one key still share one fetch, even when their policies differ.

## Choose one of five policies

`Freshness` is a sealed interface with five variants.

### `CachedOrFetch`: the default

Serve a locally available value immediately. Store serves invalidated values, and source of truth
rows without freshness metadata, as stale while one background revalidation runs. It fetches when
no local value exists. Every read behaves this way by default. See
[Serve stale values while revalidating](https://store.mattramotar.dev/docs/store6/concepts/freshness#serve-stale-values-while-revalidating).

### `MaxAge(notOlderThan)`

Serve a locally available value only when it has known freshness metadata, isn't invalidated, and
is no older than `notOlderThan`. Otherwise, withhold it and fetch a fresh value.

`MaxAge` **withholds** a row that an external writer wrote without freshness metadata, and the read
fetches. To serve such a row while it refreshes, use `CachedOrFetch`.

An open `MaxAge` stream fetches again each time its value gets older than the bound:

1. The stream emits `Loading`, which carries no value, and fetches.
2. It emits the new value. If the server answers that the value is not modified, it emits
   `Revalidated`, which doesn't carry the value either. Keep the last `Data` that you received so
   that you can show its value again.
3. If the fetch fails, the stream emits the error, withholds the old value, and tries again after
   one more bound.

The stream fetches about once per bound while you collect it, and at most about once per second.
Stop collecting when the user can't see the data. A stream can emit a value that is over the bound,
with `isStale` set, for example when saving the fetched value takes longer than the bound. The wait
doesn't count time while the device sleeps, so after a sleep the old value can stay visible until
the rest of the wait passes.

### `MustBeFresh`

Never serve a cached value. Wait until a fresh fetch succeeds, and fail when it doesn't. A source
of truth row without freshness metadata is also withheld.

`MustBeFresh` is the only policy where an `Error` ends a stream. A fetch or revalidation failure in
the initial cycle emits one error and completes the flow. After every other `Error`, the flow stays
live. A clear that discards the first fetch isn't a failure. The stream fetches again and stays
open. See the [read contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md) for the full rules.

### `StaleIfError`

Prefer fresh data after invalidation or when a local value has no freshness metadata, but fall
back to that stale value when the fetch fails. A local value with current known metadata is
served without fetching.

On `get`, `StaleIfError` differs from the default in when it returns. After invalidation,
`StaleIfError` waits and returns the resident value only when the refresh fails. `CachedOrFetch`
returns the resident value immediately and refreshes it in the background.

### `LocalOnly`

Never call the fetcher. Serve only locally available data, and report `StoreError.Missing` when
none exists. On a memory miss, Store reads the configured source of truth once, so an existing
persisted row counts as local data. When nothing is local, the read fails with `Missing`. It emits
no `Loading` frame and doesn't call the fetcher.

The builder still requires a fetcher, even if every read is `LocalOnly`. `store<K, V> { }` without
one fails at build time. `LocalOnly` changes what a read does, not what a store needs.

The policy goes at the call site:

**Freshness on each call**

```kotlin
val profile = users.get(UserKey("1"), Freshness.MaxAge(5.minutes))

users.stream(UserKey("1"), Freshness.LocalOnly).collect { result ->
  render(result)
}
```

## Know what triggers a fetch

| Read                                                                              | Fetches?                                                |
| --------------------------------------------------------------------------------- | ------------------------------------------------------- |
| Absent key, under any policy except `LocalOnly`                                   | Yes                                                     |
| `MustBeFresh`, even against a fresh resident value                                | Always                                                  |
| `MaxAge` with the resident value over its bound, invalidated, or without metadata | Yes                                                     |
| An open `MaxAge` stream whose value gets older than its bound                     | Yes, about once per bound                               |
| `StaleIfError` after invalidation, or with a local value without metadata         | Yes. The stale value is served only if the fetch fails. |
| Stale resident value under `CachedOrFetch`                                        | Yes, in the background, after serving the stale value   |
| Fresh resident value under `CachedOrFetch`                                        | No                                                      |
| `MaxAge` with the resident value within its bound                                 | No                                                      |
| `StaleIfError` with a local value whose metadata is current                       | No                                                      |
| `LocalOnly`                                                                       | Never                                                   |

[Important defaults](https://store.mattramotar.dev/llms/store6/important-defaults.md) specifies the default behaviors in this
table. The other rows restate the documented `Freshness` contract.

## Serve stale values while revalidating

Under `CachedOrFetch`, Store serves a stale resident value immediately and runs one refresh. That
refresh produces **one** final outcome: a fresh `Data`, an `Error` with `servedStale`, or a
`Revalidated`.

Offline, a user with a stale cache sees data and then one error frame, not a spinner. This is also
why `invalidate` is the safe call for pull to refresh. The resident value keeps rendering while the
refetch runs. See [Invalidate or clear](https://store.mattramotar.dev/llms/store6/invalidate-vs-clear.md) for the comparison.

The refresh doesn't retry. A failed fetcher call schedules nothing in the background, and a later
call is new demand. An open `MaxAge` stream is the exception, as described in
[MaxAge](https://store.mattramotar.dev/docs/store6/concepts/freshness#maxagenotolderthan). Put retries in your fetcher, where you control the policy. See
[Errors](https://store.mattramotar.dev/llms/store6/concepts/errors.md) for how failures surface and
[Fetchers](https://store.mattramotar.dev/llms/store6/guides/fetchers.md) for writing fetchers.

## Share one fetch across policies

Concurrent readers of one key share one fetch, and all of them observe its outcome. A stream that
arrives while a fetch is in flight joins it instead of starting a second one. This holds even when
the callers pass different `Freshness` policies. Cancelling one waiter doesn't cancel the shared
fetch. The work commits, and the next caller reuses it.

Two events during a fetch change what its answer counts for:

* **An invalidation.** Store saves the answer but keeps the stale mark, because the server can have
  read the data before your change. An open stream then fetches once more. If no stream is open, the next
  read fetches.
* **A write that the server accepted**, such as an offline write. Store drops the answer, because it
  can be older than the write. A read or stream that still needs a fetched value fetches again. If the
  server accepts another write during that second fetch, `MustBeFresh` and `MaxAge` serve the written
  value.

[Important defaults](https://store.mattramotar.dev/llms/store6/important-defaults.md) lists both rules.

## Read typed metadata with StoreMeta

The freshness and identity metadata is typed. Store has no untyped metadata channel.

```kotlin
public interface StoreMeta {
    /** The wall-clock time at which the value was written, in Unix epoch milliseconds. */
    public val writtenAtEpochMillis: Long

    /** The optional entity tag associated with the value. */
    public val etag: String?
}
```

`StoreResult.Data.age` and `MaxAge` derive from this metadata. Store uses milliseconds since the
Unix epoch because the minimum supported Kotlin version has no stable instant type for all platforms.

Read planning treats a resident value with null metadata as stale. That is why `CachedOrFetch`
serves a row without metadata and revalidates it in the background, while `MaxAge` and
`MustBeFresh`, which require *known* freshness, withhold it and fetch.

## Plan reads with the seam

> **Warning**
>
> **Experimental.** Everything in this section is `@ExperimentalStoreApi` and lives in the
> `seam` package, which is a freeze candidate and is not frozen. You opt in explicitly to implement
> a seam interface, and shapes can change in any release. See
> [the stability policy](https://store.mattramotar.dev/llms/store6/stability.md).

Start with the five policies. They cover the cases that needed custom validation in earlier Store
versions. Use this seam only for a read planning decision that the policies can't express.

A `FreshnessValidator` picks a fetch plan as a pure function of one consistent `FreshnessContext`.
The context holds resident availability, the resident value's recorded `StoreMeta` or null, epoch
staleness, the read's `Freshness` policy, the time at which to judge the value's age, and the
durable bookkeeping state:

```kotlin
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface FreshnessValidator {
    /** Plans whether and how the current read should fetch as a pure function of [context]. */
    public fun plan(context: FreshnessContext): FetchPlan
}
```

`FetchPlan` has three outcomes:

* **`Skip`**: no fetch. Skip with no resident value yields `StoreError.Missing` (`get` throws,
  `stream` emits `Error`).
* **`Fetch(servesResidentWhileFetching)`**: an unconditional fetch. It can serve the resident value
  while it runs.
* **`Conditional(etag, servesResidentWhileFetching)`**: a conditional fetch for the recorded
  ETag.

A `Conditional` plan is how ETags reach a seam fetcher. The fetcher receives the ETag that the plan
selected. A `FetcherResult.NotModified` response reaches collectors as one `Revalidated` frame
with the resident value's age, not a redundant `Data` frame, and it clears staleness. The
[fetchers guide](https://store.mattramotar.dev/llms/store6/guides/fetchers.md) covers conditional fetching.

## Move from Store 5

Store 5 asked you to supply a [Validator](https://store.mattramotar.dev/docs/concepts/store5/validator), a hook that decided
whether cached data was still good. Without one, all data was valid. Store 6 handles that job
itself. A policy on each call says how fresh the read must be, durable invalidation marks data
stale from the write side, and the `FreshnessValidator` seam covers custom cases.

| Store 5                                                          | Store 6                                                                                                                              |
| ---------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ |
| `Validator<Output>` supplied at build time, one answer per store | A `Freshness` policy on each call and durable `invalidate`, with the experimental `FreshnessValidator` seam for custom read planning |

Use [Migrating from Store 5](https://store.mattramotar.dev/llms/store6/migration/from-store5.md) for the full path and the
[component map](https://store.mattramotar.dev/llms/store6/migration/component-map.md) to translate each component.
