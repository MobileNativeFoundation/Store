# Store 5 components → Store 6, row by row

Store 5 documents eight components: Store, Fetcher, SourceOfTruth, Converter, Validator, MutableStore, Updater, and Bookkeeper. Seven rows cover them because `MutableStore` and `Updater` move together.

| Store 5 component | Store 6 replacement |
| --- | --- |
| `Store` | `Store<K, V>` with `stream(key, freshness)`, suspending `get(key, freshness)`, `invalidate*`/`clear*` operations that are aware of namespaces, and explicit `close()` |
| `Fetcher` | `fetcher { }`, `fetcherOfResult { }`, or the experimental seam `Fetcher` (receives ETags for conditional requests). Last registration wins across all three. Only the `fetcher { }` lambda works without `@OptIn(ExperimentalStoreApi::class)`. |
| `SourceOfTruth` | The seam `SourceOfTruth<K, V>` installed through `persistence(...)`, or a `room`/`sqldelight` adapter |
| `Converter` | **No direct analog.** Mapping lives in fetcher and persistence callbacks. |
| `Validator` | Native `Freshness` on each call, `invalidate*`, and the expert `FreshnessValidator` seam for read planning |
| `MutableStore` + `Updater` | `mutationStore` plus typed `mutate`. **Updater has no direct analog:** its transport job moves to a `MutationServer` that the app owns and that foreground `drain` invokes. See [mutations.md](mutations.md). |
| `Bookkeeper` for failed sync | **No direct analog.** Durable mutation journal records and inspection replace the job. |

## Store → Store

Store 5 centers reads on `stream(StoreReadRequest)`. Store 6 uses `stream(key, freshness)` and adds suspending `get(key, freshness)`. One failure channel: `stream` emits `StoreResult.Error` and never throws retrieval failures (a `MustBeFresh` failure in the initial cycle emits one error and completes the flow). `get` returns a value or throws `StoreException` and never emits a wrapper.

`clear(key)`/`clearAll()` become two families. `invalidate*` marks stale and preserves values. `clear*` destructively removes values and the freshness records for each key. Namespace and global stale watermarks are conservative, and clear operations do not reset them.

## Fetcher → fetcher, fetcherOfResult, or the seam

Store 5's `FetcherResult.Data` and three error shapes become `FetcherResult.Success(value, etag)` and `FetcherResult.Error(cause)`. Store 6 adds `NotModified(etag)`, which produces one `StoreResult.Revalidated` (or `StoreError.Missing` when there is no local value), and `Deleted`, which clears the resident value without an automatic refetch.

The engine has no fallback chain. Store performs zero retries. The one exception, from `6.0.0-alpha03`, is an open `MaxAge` stream: after a failed refetch, it tries again after one more bound. Compose retry, backoff, or fallback endpoints inside your fetcher.

## SourceOfTruth → the persistence seam

Store 5's `SourceOfTruth<Key, Local, Output>` had separate local and output types, with a `Converter` bridging the fetcher's network type. The Store 6 seam is `SourceOfTruth<K, V>` with one value type and a reader of nullable rows.

The contract: `reader(key)` immediately emits the current row or `null` as its first emission, stays live, and publishes changes made through that instance. After a mutation returns normally, reads see its write. Mutations are atomic under exceptions, including cancellation. `deleteNamespace` is new. Validate implementations with the `testing` contract kit.

## Converter → callbacks

No converter seam exists. A store is typed on one value `V`: map network payloads to `V` inside the fetcher, and map `V` to and from database rows inside the persistence adapter's callbacks. The conversion still exists. The boundary where the representation changes owns it.

## Validator → native freshness

Store 5's `Validator.isValid(item)` asked one question for each item. Store 6 plans each read from resident availability, freshness metadata, durable staleness, and one of five policies chosen on each call (`CachedOrFetch`, `MaxAge`, `MustBeFresh`, `StaleIfError`, `LocalOnly`). Every `StoreResult.Data` reports `isStale`, and `invalidate*` records staleness directly.

The experimental `FreshnessValidator` seam is not a validity hook for each item. Its pure `plan(context)` returns a fetch plan (`Skip`, `Fetch`, or `Conditional`) for one coherent read snapshot. Most applications should use the native policies.

## Bookkeeper → the journal, with a name collision

Store 5's `Bookkeeper` recorded timestamps of failed syncs so later reads could detect unsynced local changes. No Store 6 component has that job. The mutation journal replaces the system with durable intents, attempt generations, acknowledgement progress, normalized failures, and retirement, inspected through `pending(key)`, `pendingWrites()`, and `deadLetters()`.

Name collision: Store 6 core also has a type named `Bookkeeper`, but it records freshness metadata, stale marks for each key, and namespace and global watermarks. It does not track failed write synchronization.

## Not components in Store 6

Memory cache configuration: `maxIdleKeys` (default 128) bounds quiescent engine residency for each key. Eviction discards derived engine state, never durable rows, metadata, stale marks, or watermarks. Builder `scope(...)`: from `6.0.0-alpha02`, `parentScope(scope)` closes the store when the scope is cancelled, and `dispatcher(dispatcher)` sets where fetches run. In `6.0.0-alpha01` there is no counterpart, and `close()` releases the store.
