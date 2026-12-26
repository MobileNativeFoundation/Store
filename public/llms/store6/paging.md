# Paging: androidx PagingSource and RemoteMediator

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/paging

Markdown: https\://store.mobilenativefoundation.org/llms/store6/paging.md

Source kind: site-authored; source path: content/docs/store6/paging.mdx

`store6-paging-androidx` is the androidx paging adapter for Store 6. It maps one Store key per
page onto `PagingSource` or `RemoteMediator` loads. Everything here is `@ExperimentalStoreApi`.
The Store seams it uses are freeze candidates and are not frozen. See
[STABILITY.md](https://store.mobilenativefoundation.org/llms/store6/stability.md).

The artifact ships every Store 6 target except `iosX64`, because androidx paging dropped Intel
targets at 3.4.0-rc01.

## Install

`store6-paging-androidx` is on Maven Central. Import the BOM to keep it
on the same version as `store6-core`:

```kotlin
repositories {
    mavenCentral()
    google()
}

dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha03"))
    implementation("org.mobilenativefoundation.store:store6-paging-androidx")
}
```

The adapter depends on `androidx.paging:paging-common`. Types from that artifact
(`PagingSource`, `LoadParams`, `LoadResult`, `PagingState`, `InvalidatingPagingSourceFactory`,
`RemoteMediator`) appear in public signatures.

## Choose an integration

You can drive androidx paging from a Store in two ways. A `Pager` can use either or both.

| Path                            | What it is                                                            | How it reads Store                                                                                                                              |
| ------------------------------- | --------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------- |
| `Store.pagingSourceFactory { }` | An `InvalidatingPagingSourceFactory` over `Store.stream`              | Each load uses the first stream result that isn't `Loading`. Values projected by an overlay stay visible, because loads never call `Store.get`. |
| `StoreRemoteMediator`           | A `RemoteMediator` that drives freshness from paging boundary signals | Refresh invalidates the initial page key, then `Store.get`. Append and prepend `get` under `Freshness.CachedOrFetch`.                           |

`pagingSourceFactory` keeps a generation's stream collectors alive, so later Store writes
invalidate the pager. `StoreRemoteMediator` treats paging as a boundary that asks Store for a
value, and your local `PagingSource` owns the item list.

## Configure pagingSourceFactory

`Store.pagingSourceFactory { }` is an extension on `Store<K, V>`. The builder has three required
functions. Omitting one throws `IllegalStateException` when you construct the factory:

* `pageKey { paginationKey, loadSize -> K }` maps a pagination key and load size to the Store
  key for that page. A `null` pagination key is the initial refresh. Page parameters belong in
  the returned key's canonical ID.
* `items { value -> List<Item> }` extracts the page's items from the Store value.
* `nextKey { key, value -> PK? }` extracts the next pagination key, or `null` at the last page.

Optional functions and their defaults:

* `prevKey { key, value -> PK? }` sets the previous pagination key. The default returns `null`,
  which pages forward only.
* `freshness { loadType -> Freshness }` sets Store freshness for each `LoadType`. The default is
  `Freshness.CachedOrFetch` for every load type.
* `refreshKey { state -> PK? }` sets the refresh key from the current `PagingState`. The
  default returns the previous key of the page closest to the anchor. It returns `null` when that
  page has no previous key, or when the state has no anchor or closest page. A `null` key restarts
  paging from the initial page.
* `itemsBefore` and `itemsAfter` set unloaded item counts. Both default to
  `PagingSource.LoadResult.Page.COUNT_UNDEFINED`.

The sample wires a `Pager` like this:

```kotlin
Pager(
    PagingConfig(
        pageSize = PAGE_SIZE,
        initialLoadSize = PAGE_SIZE,
        enablePlaceholders = false,
    ),
    pagingSourceFactory =
        pagingSourceFactory {
            pageKey { paginationKey, loadSize ->
                PageKey(index = paginationKey ?: 0, limit = loadSize)
            }
            items { value -> value.items }
            nextKey { _, value -> value.next }
            prevKey { _, value -> value.prev }
            freshness { loadType ->
                when (loadType) {
                    LoadType.APPEND -> appendFreshness
                    LoadType.PREPEND,
                    LoadType.REFRESH,
                    -> Freshness.CachedOrFetch
                }
            }
        },
)
```

`PageKey` is a `StoreKey` whose canonical ID includes both the page index and the load size, so
a refresh that asks for a different `initialLoadSize` is a different Store identity than an
append of `pageSize`.

## Invalidate pages

Each load uses the first result from `Store.stream` that isn't `Loading`. After a page is ready,
that generation keeps the same stream collection active. Any later `Data` frame, including an equal
or stale rewrite, and any `Loading` for a missing value invalidates the paging source. `Revalidated`
and `Error` frames don't. Neither does a repeat of the optimistic page that the load returned, which
the stream emits after an error when the page has no confirmed value.

Calling `invalidate()` on the returned factory invalidates every paging source previously
created by that factory. When the pager is no longer used, call `invalidate()` on the factory or
close the Store. Either releases the generation's active stream collectors.

`Store.invalidate(key)` on a page that a generation watches triggers that invalidation. A namespace
watermark also covers pages that the generation never fetched. `invalidateNamespace` marks those
keys stale, so the next append loads them with `stream` under the configured freshness, which treats
an old local row as stale. Under `CachedOrFetch`, the append returns the stale row, and the
refetched `Data` then invalidates the generation. Under `MaxAge` or `MustBeFresh`, the append waits
for the fetch. A watermark is the durable record of a namespace or global invalidation.

Jumping isn't supported, so `PagingSource.jumpingSupported` is `false`.

## Subclass StoreRemoteMediator

`StoreRemoteMediator` is an abstract `RemoteMediator` that you subclass. Three members describe the
pages, and one selects refresh freshness:

* `pageKey(paginationKey, loadSize)` is required. A `null` pagination key is the initial refresh.
  Refresh receives `PagingConfig.initialLoadSize`, and append and prepend receive
  `PagingConfig.pageSize`.
* `nextKey(key, value)` is required. `null` marks the last page.
* `prevKey(key, value)` is optional. The default returns `null`, which pages forward only.
* `refreshFreshness()` is optional. The default is `Freshness.MustBeFresh`.

A refresh invalidates the mapped initial page key, then reads it with `Store.get` under
`refreshFreshness()`. Append and prepend read the boundary page with `get` under
`Freshness.CachedOrFetch`. A `null` key in the load direction ends pagination without reading the
Store.

A refresh invalidates only the mapped initial page key. To invalidate the whole query, call
`Store.invalidateNamespace` before you trigger a paging refresh. `StoreException` failures become
`RemoteMediator.MediatorResult.Error`.

This path uses `Store.get`, so the mediator doesn't see pending writes that an overlay projects.
The `pagingSourceFactory` path sees `Origin.OVERLAY` frames, because it collects `stream`.

## Choose freshness

The defaults reflect the two load boundaries:

* `pagingSourceFactory` defaults every `LoadType` to `Freshness.CachedOrFetch`. A cold pager
  serves resident pages without refetching, and a later `Data` frame still invalidates the
  generation so the pager reloads.
* `StoreRemoteMediator` defaults refresh to `Freshness.MustBeFresh` and uses
  `Freshness.CachedOrFetch` for append and prepend. A refresh confirms with the network. Scrolling
  onto a page that was already fetched doesn't.

Override `freshness { }` on the factory, or `refreshFreshness()` on the mediator, when a screen
needs a different split. The [freshness contract](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md) stays the same.
These adapters pick a `Freshness` for each load and don't add a paging policy of their own.

With `Freshness.MaxAge` on the factory, a loaded page that gets older than the bound invalidates the
paging source, and the pager loads again. While you collect the pager, this can happen about once
per bound for each loaded page, and at most about once per second for each page. If that load fails,
the pager reports the error and doesn't load again by itself.

## Run the sample

`./gradlew :paging-androidx-sample:run` runs a JVM sample with no UI against a backend in the same
process. It checks four scenes:

* A cold page 0, then an append of page 1.
* Invalidation of one key, which regenerates page 0.
* A namespace watermark that covers page 2 before its first load. The sample appends under
  `Freshness.MaxAge`, so page 2 fetches instead of serving an older local row.
* A `MutationStore` pager that observes an `Origin.OVERLAY` frame, then adoption from the source of
  truth with no fetch on the acknowledgement path.

## Next steps

* [Fetcher guide](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md): the network side of each page load.
* [Persistence guide](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md): the source of truth contract that page
  values pass through.
* [Room adapter](https://store.mobilenativefoundation.org/llms/store6/room.md): persist pages in an existing Room database.
* [SQLDelight adapter](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md): persist pages with generated queries and one
  synchronous driver.
