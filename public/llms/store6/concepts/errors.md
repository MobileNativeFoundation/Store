# Errors and failure handling

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/concepts/errors

Markdown: https\://store.mobilenativefoundation.org/llms/store6/concepts/errors.md

Source kind: site-authored; source path: content/docs/store6/concepts/errors.mdx

The six StoreError variants, the StoreException get path, rendering failures over stale values, and why retries belong in your fetcher.

Store has one failure vocabulary and two ways to deliver it. `stream` never throws retrieval
failures. They arrive in the flow as `StoreResult.Error` values that carry a structured
`StoreError`. `get` throws a `StoreException` that wraps the same `StoreError`. This is the failure
rule of [the read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md): `stream` emits retrieval failures,
and `get` throws them. The maintenance operations (`invalidate`, `clear`, and their namespace and
global forms) throw the same exception for their own persistence failures.

## Match the six variants

`StoreError` is a sealed class with six variants:

| Variant                  | When you see it                                                   |
| ------------------------ | ----------------------------------------------------------------- |
| `Fetch`                  | The configured fetcher failed to produce a value.                 |
| `Persistence`            | A persistence operation against the store's durable state failed. |
| `Conversion`             | A value could not be converted between representations.           |
| `FreshnessUnsatisfiable` | The requested freshness policy could not be satisfied.            |
| `Conflict`               | A write conflicted with authoritative server state.               |
| `Missing`                | No value exists for the key and none could be produced.           |

The variant set is frozen for the 6.x major. New failure kinds map into these categories through
their structured detail payloads, not new subclasses, so the hierarchy can bridge to an exhaustive
Swift enum. You can write an exhaustive `when` over `StoreError` with no `else` branch, in Kotlin
and in Swift. The [Swift bridge guide](https://store.mobilenativefoundation.org/llms/store6/guides/swift.md) covers the Swift side.

```kotlin
users.stream(UserKey("42")).collect { result ->
    when (result) {
        is StoreResult.Loading -> showSpinner()
        is StoreResult.Data -> render(result.value)
        is StoreResult.Revalidated -> markFresh(result.age)
        is StoreResult.Error -> when (val error = result.error) {
            is StoreError.Fetch -> showRetry(error.message)
            is StoreError.Persistence -> showRetry(error.message)
            is StoreError.Conversion -> reportBug(error.message, error.cause)
            is StoreError.FreshnessUnsatisfiable -> showRetry(error.message)
            is StoreError.Conflict -> showConflict(error.message, error.serverMeta)
            is StoreError.Missing -> showEmpty(error.key)
        }
    }
}
```

The compiler checks that both matches cover every case. Because the variant set is frozen, a 6.x
upgrade doesn't break them.

An `Error` frame ends the observed flow only in the initial cycle of `Freshness.MustBeFresh`. After
every other `Error`, the flow stays live, and later results, including a successful refetch after
invalidation, keep arriving. See [Freshness policies](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md).

## Read the message

Every `StoreError` message states three things: what was attempted, for which key or namespace,
and the likely fix. The API documentation of the hierarchy defines this contract, so you can act on
a message in your logs without reproducing the failure.

Two variants carry structure beyond the message:

* `Conflict.serverMeta` is the server's `StoreMeta` for the conflicting state, or `null` when the
  server didn't provide one.
* `Missing.key` is the `StoreKey` for which no value exists.

Match on those properties instead of parsing message text.

## Catch StoreException from get

`StoreException` is a `RuntimeException`. Its message is the wrapped error's message, and its
`error` property exposes the structured `StoreError`. Catch it and match on `.error` instead of
parsing strings.

```kotlin
try {
    render(users.get(UserKey("42"), Freshness.MustBeFresh))
} catch (e: StoreException) {
    when (val error = e.error) {
        is StoreError.Missing -> showEmpty(error.key)
        else -> showRetry(e.message)
    }
}
```

`get` throws `StoreException` in these cases:

* Fetching or source of truth access failed.
* A `clear`, `clearNamespace`, or `clearAll` discarded the fetch that the call was waiting for
  (`StoreError.Missing`).
* `Freshness.LocalOnly` found no local value.
* The server reported a deletion (`StoreError.Missing`).
* `FetcherResult.NotModified` or `FetchPlan.Skip` applied with no resident value
  (`StoreError.Missing`).

Calling any operation on a closed store fails with `IllegalStateException` and the message
`Store is closed.`, not a `StoreError`. A closed store is a lifecycle bug in the caller, not a data
failure. See [Memory, eviction, and store lifecycle](https://store.mobilenativefoundation.org/llms/store6/concepts/memory-and-lifecycle.md).

## Know where Missing comes from

`StoreError.Missing` has five sources:

1. **`Freshness.LocalOnly` with nothing local.** `LocalOnly` never calls the fetcher. When no
   value is resident and the source of truth finds nothing, the read fails with `Missing`. It
   emits no `Loading` frame and doesn't call the fetcher.
2. **A clear during a fetch.** After `clear`, `clearNamespace`, or `clearAll` returns, a fetch that
   started before the clear can't commit. A `get` that was already waiting for that fetch fails with
   `Missing`. A `get` that starts later, or a `stream`, fetches again.
3. **A fetcher that returns `FetcherResult.Deleted`.** The remote value was deleted. Store clears
   the resident value and forgets its freshness, and streams and waiters receive `Missing`. The
   deletion doesn't trigger a refetch.
4. **A fetcher that returns `FetcherResult.NotModified` with no resident value.** There is no value
   to revalidate, so the read fails with `Missing`.
5. **A custom validator that returns `Skip` with no resident value.** If you install a custom
   `FreshnessValidator` through the experimental seam, a `FetchPlan.Skip` decision with no
   resident value yields `Missing`. `get` throws, and `stream` emits `Error`.

In every case, `Missing` means that the read has no value to return. After a clear, a new read can
still fetch one.

## Render servedStale errors

`StoreResult.Error` carries a second field, `servedStale`. It is `true` when a refresh or a source
of truth read fails while Store is serving a stale resident value under `Freshness.CachedOrFetch` or
`Freshness.StaleIfError`. Otherwise it is `false`. `Freshness.MaxAge` withholds a value that is over
its bound, so an error under that policy has `servedStale = false`.

`servedStale = true` means your user still has usable content on screen. Show the error over that
content, for example as a banner, a toast, or a retry chip. Don't blank the screen.

```kotlin
// The Error branch of the collect above:
is StoreResult.Error -> {
    if (result.servedStale) {
        // The last-good value is still on screen. Layer the failure over it.
        showErrorBanner(result.error)
    } else {
        // A value can still be on screen. If one is, keep it and show the banner instead.
        showErrorState(result.error)
    }
}
```

After `invalidate`, a failed refresh under the default policy leaves the old content and an error.
After `clear`, it leaves an empty screen and an error, because you marked the old value as unsafe to
show. See [Invalidate or clear](https://store.mobilenativefoundation.org/llms/store6/invalidate-vs-clear.md) to choose between them.

## Put retries in your fetcher

The engine doesn't retry your fetcher or back off. A failed fetcher call schedules no background
retry. A later call is new demand. The exception is an open `MaxAge` stream whose value is too old.
It tries again after one more bound. See [Important defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md).

To retry with backoff, jitter, or a circuit breaker, build it inside your fetcher. There you control
the policy and can see the transport failure, which Store doesn't interpret. To the engine, a
fetcher that retries is still one fetch, so shared fetches work the same way. The [fetchers
guide](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md) collects retry patterns.

## Construct errors in tests and extensions

> **Note**
>
> The constructors of `StoreError`, `StoreResult`, and `StoreException` are `internal`. Construct
> them through the seam's `StoreResults` object, which is `@ExperimentalStoreApi`. For tests,
> `store6-testing` wraps it in `TestStoreResults` with defaults suited to tests. See [API tiers](https://store.mobilenativefoundation.org/llms/store6/concepts/api-tiers.md) for what the experimental marker
> commits to.

```kotlin
val error = TestStoreResults.fetchError(
    message = "GET /users/42 failed: HTTP 503. Check connectivity and retry.",
    cause = Exception("HTTP 503"),
)
val result = TestStoreResults.error(error, servedStale = false)
```

Both objects cover every `StoreResult` state and every `StoreError` variant: `loading()`,
`data(...)`, `revalidated(...)`, `error(...)`, and `exception(...)`, plus one factory per error
variant (`fetchError`, `persistenceError`, `conversionError`, `freshnessUnsatisfiable`,
`conflict`, and `missing`). The [testing guide](https://store.mobilenativefoundation.org/llms/store6/guides/testing.md) shows them with the
fakes and contract kits.
