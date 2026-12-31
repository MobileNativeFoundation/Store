# Fetchers: results, errors, and conditional fetch

Canonical page: https\://store.mattramotar.dev/docs/store6/guides/fetchers

Markdown: https\://store.mattramotar.dev/llms/store6/guides/fetchers.md

Source kind: site-authored; source path: content/docs/store6/guides/fetchers.mdx

A fetcher connects Store to a backend. It takes a key and returns a value or a result that
describes the outcome. Store owns residence, persistence, freshness, and result delivery around
that call. Your fetcher owns the backend request and any retry or fallback policy.

## Register a fetcher

Every store must register a fetcher before it is built. Calling `store<K, V> { }` without one
throws `IllegalArgumentException` with this message:

`store<K, V> { } requires a fetcher { }, fetcherOfResult { }, or fetcher(Fetcher) block.`

Installing persistence doesn't replace the fetcher. A store needs one at build time even if it
reads only with [`Freshness.LocalOnly`](https://store.mattramotar.dev/llms/store6/concepts/freshness.md), which never calls the
fetcher. `LocalOnly` can read a resident value or the configured source of truth once. When no
local value exists, it reports `StoreError.Missing` without a fetch.

The [quickstart](https://store.mattramotar.dev/llms/store6/quickstart.md) uses the smallest form:

```kotlin
val users = store<UserKey, User> {
    fetcher { key -> FakeApi.getUser(key.id) }
}
```

## Choose one of three forms

`StoreBuilder` has three ways to install the store's fetcher:

* `fetcher { key -> value }` returns a value or throws. A returned value becomes
  `FetcherResult.Success`. A thrown exception becomes a fetch failure, except
  `CancellationException`. That exception cancels a waiting stream with no `Error`, and a waiting
  `get` throws it instead of `StoreException`. A `withTimeout` timeout is a `CancellationException`.
  To report a timeout as a fetch failure, catch `TimeoutCancellationException` in the fetcher and
  throw a different exception. See [Time out a
  fetch](https://store.mattramotar.dev/docs/store6/important-defaults#time-out-a-fetch).
* `fetcherOfResult { key -> result }` lets the lambda return any `FetcherResult`, which is an
  experimental type. Its name follows the Store 5 `Fetcher.ofResult` form.
* `fetcher(fetcher)` installs the `Fetcher<K, V>` seam interface. This overload is experimental,
  and it is the only form that receives an ETag for a conditional request.

Each form looks like this. The second and third forms need `@OptIn(ExperimentalStoreApi::class)`.
Put it on the declaration, as `conditionalUsers` does, or on the file:

```kotlin
val plainUsers = store<UserKey, User> {
    fetcher { key -> api.getUser(key.id) }
}

val resultUsers = store<UserKey, User> {
    fetcherOfResult { key ->
        FetcherResult.Success(api.getUser(key.id))
    }
}

@OptIn(ExperimentalStoreApi::class)
val conditionalUsers = store<UserKey, User> {
    fetcher(conditionalUserFetcher)
}
```

Each registration replaces the previous one. If a builder calls more than one form, only the last
one is installed. Registrations don't form a fallback chain.

> **Note**
>
> Only the lambda `fetcher` works without an opt in. `FetcherResult`, the interface overload, and
> `Fetcher` itself are `@ExperimentalStoreApi`, so the other two forms require the experimental opt in.
> Implementing `Fetcher` also requires the `DelicateStoreApi` subclass opt in. Read
> [API tiers](https://store.mattramotar.dev/llms/store6/concepts/api-tiers.md) and the [stability policy](https://store.mattramotar.dev/llms/store6/stability.md)
> before you adopt the seam.

`Fetcher` is a regular interface, not a `fun interface`. So a lambda passed to `fetcher(...)`
resolves to the stable lambda overload, not the experimental seam overload.

## Return a FetcherResult

`FetcherResult` is a sealed interface with four kinds:

| Result                 | Meaning                                                                                                                                         |
| ---------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------- |
| `Success(value, etag)` | A fetched value and an optional ETag. `etag` defaults to `null`.                                                                                |
| `NotModified(etag)`    | The resident value is still current. `etag` defaults to `null`, which keeps the previously recorded tag.                                        |
| `Error(cause)`         | The fetch failed. It is equivalent to throwing `cause` from the fetcher, so a `CancellationException` as the cause cancels the waiting callers. |
| `Deleted`              | The server reports that the value no longer exists.                                                                                             |

`FetcherResult` is `@ExperimentalStoreApi`. Code that uses it, including a `fetcherOfResult` lambda,
needs `@OptIn(ExperimentalStoreApi::class)`.

Fetch failures become `StoreError.Fetch` on the read paths. See
[Errors and failure handling](https://store.mattramotar.dev/llms/store6/concepts/errors.md) for how `stream` and `get` deliver that
error differently.

## Fetch conditionally with ETags

The seam fetcher is one suspend call with a nullable ETag:

```kotlin
public suspend fun fetch(
    key: K,
    etag: String?,
): FetcherResult<V>
```

Store passes a non null `etag` only when its freshness validator selected a conditional fetch
plan. Otherwise, the argument is `null`. Returning `FetcherResult.NotModified` tells Store that the
resident value is still current. Store refreshes its metadata and uses the returned ETag, or keeps
the recorded tag when `NotModified.etag` is `null`.

A not modified response emits one `StoreResult.Revalidated(age)` frame and clears durable
staleness. It doesn't emit a redundant `Data` frame, because no new value was fetched. A stream that
doesn't show the confirmed value yet emits `Data` first. If an invalidation arrived during the fetch,
the value stays stale and one more fetch follows. If there is no resident value to revalidate,
`NotModified` produces `StoreError.Missing`. The
[read contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md) explains why you handle `Revalidated` with
`Loading`, `Data`, and `Error`.

The two builder lambdas take only a key. Neither `fetcher { }` nor `fetcherOfResult { }` receives
the ETag that a conditional plan selected. Use the seam interface when the backend request needs
the ETag.

## Report a deletion with Deleted

Return `FetcherResult.Deleted` when the server says the value no longer exists. Store clears the
resident value, forgets its freshness metadata, and reports `StoreError.Missing` to streams and
waiters. The deletion doesn't schedule a refetch, unless the app invalidated the key while the fetch
ran. An open stream then fetches once more.

`Deleted` reports what the backend says. To remove a value from the caller, use `clear`. See
[Invalidate or clear](https://store.mattramotar.dev/llms/store6/invalidate-vs-clear.md) for its behavior.

## Put retry policy in the fetcher

The engine doesn't retry or back off, except that an open `MaxAge` stream whose value is too old
tries again after one more bound. Otherwise, a failed fetcher call schedules no background retry,
and a later Store call is new demand.

Put retries, backoff, circuit breaking, and fallback endpoints inside the fetcher body, as in this
example. It needs the experimental opt in because it returns `FetcherResult`. `BackendFailure` and
its `retryable` property are app types, not Store APIs. Keep
coroutine cancellation outside that exception hierarchy so it still propagates.

```kotlin
fetcherOfResult { key ->
    try {
        FetcherResult.Success(primaryApi.getUser(key.id))
    } catch (primaryFailure: BackendFailure) {
        if (!primaryFailure.retryable) {
            FetcherResult.Error(primaryFailure)
        } else {
            try {
                FetcherResult.Success(secondaryApi.getUser(key.id))
            } catch (terminalFailure: BackendFailure) {
                FetcherResult.Error(terminalFailure)
            }
        }
    }
}
```

To Store, that whole policy is still one fetcher call. Your app decides which backend failures to
retry, how long to wait, and when a fallback is safe.

## Respect fetcher boundaries

A fetcher must cooperate with coroutine cancellation. It must not write Store residence,
persistence, or bookkeeping directly. Return one `FetcherResult` from the suspend call, and let the
engine apply it.

Don't call `invalidate`, `invalidateNamespace`, or `invalidateAll` in a fetcher. If the fetch
succeeds, it still clears the stale mark that its own fetcher set for its own key. But with such a
call, open streams can fetch without a pause in these cases:

* The fetch fails.
* The call runs in another coroutine scope, such as an application scope or `runBlocking`.
* The fetchers of two or more keys make each other's keys stale.

A fetcher returns one result. If a push or streaming source produces later values, write them
through the configured source of truth instance. Its active readers observe changes made through
that instance, and the resulting `Data` has `Origin.SOT`. The
[persistence guide](https://store.mattramotar.dev/llms/store6/guides/persistence.md) covers the source of truth contract. Whether
readers see changes made through another source of truth instance depends on the implementation.

In tests, `FakeFetcher` records every call, including the nullable `etag` that the engine passed,
so you can assert on unconditional and conditional plans. The
[testing guide](https://store.mattramotar.dev/llms/store6/guides/testing.md) covers its scripted results and call records.

> **Tip**
>
> **Next:** [Mutations](https://store.mattramotar.dev/llms/store6/mutations.md) adds optimistic, durable writes on top of this fetch
> contract.
