# Store 5 component to Store 6 map

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/migration/component-map

Markdown: https\://store.mobilenativefoundation.org/llms/store6/migration/component-map.md

Source kind: site-authored; source path: content/docs/store6/migration/component-map.mdx

Store 5 documents a Store, Fetcher, SourceOfTruth, Converter, Validator, and, for writes,
MutableStore, Updater, and Bookkeeper. Store 6 keeps some names, absorbs some jobs into the engine,
and replaces the write setup with one journaled path. The seven rows below cover all eight Store 5
components, because `MutableStore` and `Updater` move together.

## Read this map

A Store 6 core store requires one input: a fetcher. Persistence and the advanced extension points
are optional seams. Freshness, shared fetches, bounded idle residency, and invalidation are engine
behavior.

> **Note**
>
> The `org.mobilenativefoundation.store6.core.seam` package is a freeze candidate and is not frozen.
> To implement its fetcher, persistence, bookkeeping, clock, telemetry, or overlay seams, you opt in
> to the experimental API. `FetcherResult`, which the `fetcherOfResult` lambda returns, needs the same
> opt in. The mutation rows are in the separate experimental `store6-mutations` artifact, where every
> public symbol is experimental.

| Store 5 component             | Store 6 replacement                                                                                                                                                                                         | Learn it here                                                                                                                                                                                                                                     |
| ----------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `Store`                       | `Store<K, V>` with `stream(key, freshness)`, suspending `get`, invalidation and clear by namespace, and explicit `close()`                                                                                  | [Read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md), [invalidate or clear](https://store.mobilenativefoundation.org/llms/store6/invalidate-vs-clear.md)                                               |
| `Fetcher`                     | `fetcher { }`, `fetcherOfResult { }`, or the experimental seam `Fetcher`                                                                                                                                    | [Fetchers](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md)                                                                                                                                                               |
| `SourceOfTruth`               | The two parameter persistence seam, or a Room or SQLDelight adapter                                                                                                                                         | [Persistence](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md), [Room](https://store.mobilenativefoundation.org/llms/store6/room.md), [SQLDelight](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md) |
| `Converter`                   | **No direct equivalent.** Map data in fetcher and persistence callbacks.                                                                                                                                    | [Fetchers](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md), [Persistence](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md)                                                                    |
| `Validator`                   | A native `Freshness` policy on each call, durable invalidation, and the advanced `FreshnessValidator` seam that plans reads                                                                                 | [Freshness](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md), [Important defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md)                                                         |
| `MutableStore` + `Updater`    | `MutableStore` becomes `mutationStore` plus typed `mutate`. **Updater has no direct equivalent.** Its transport job moves to a `MutationServer` that your app implements and that foreground `drain` calls. | [Mutations](https://store.mobilenativefoundation.org/llms/store6/mutations.md), [MutationServer](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md)                                                                        |
| `Bookkeeper` for failed syncs | **No direct equivalent.** Durable mutation journal records and inspection replace the job. Store 6 core has a different `Bookkeeper` for freshness.                                                         | [Journal storage](https://store.mobilenativefoundation.org/llms/store6/mutations/journal-storage.md), [Inspection](https://store.mobilenativefoundation.org/llms/store6/mutations/inspection.md)                                                  |

## Store to Store

Store 5 centers reads on `stream(StoreReadRequest)`. Store 6 uses
`stream(key, freshness)` and adds suspending `get(key, freshness)`. Each reports failures in one
way:

* `stream` emits `StoreResult.Error` and doesn't throw retrieval failures. A
  `Freshness.MustBeFresh` failure in the initial cycle emits one error and completes the flow.
* `get` returns a value or throws `StoreException`. It never returns a result wrapper.

Store 5's `clear(key)` and `clearAll()` become two families of operations, each with key,
namespace, and global forms. `invalidate*` marks data stale and keeps it. `clear*` removes values
and their freshness records for each key. Clearing doesn't reset namespace and global watermarks.
Store 6 also makes the lifecycle explicit through `close()` and `parentScope(...)`.

The request and response translation tables are in
[Migrating from Store 5](https://store.mobilenativefoundation.org/llms/store6/migration/from-store5.md).

## Fetcher to fetcher, fetcherOfResult, or the seam Fetcher

Store 6 has three fetcher installation points. The last registration wins across all three:

* `fetcher { key -> value }` returns a value or throws.
* `fetcherOfResult { key -> FetcherResult }` exposes every result type.
* `fetcher(fetcher)` installs the experimental `Fetcher` seam interface. Its suspend function
  receives the ETag selected for a conditional request.

Store 5's `FetcherResult.Data` and three error shapes become Store 6
`FetcherResult.Success(value, etag)` and `FetcherResult.Error(cause)`. Store 6 adds
`NotModified`, which produces one `StoreResult.Revalidated` frame, and `Deleted`, which clears the
resident value without an automatic refetch.

The engine has no replacement for a Store 5 fallback fetcher chain. Store 6 doesn't fall back, and
it doesn't retry. The exception is an open `MaxAge` stream whose value is too old, which fetches
again after one more bound. Put retry, backoff, or fallback endpoints inside your fetcher.

## SourceOfTruth to the persistence seam

Store 5's `SourceOfTruth<Key, Local, Output>` separates the `Local` value written to persistence
from the `Output` value emitted by its reader. The fetcher's `Network` type is separate. A
`Converter` maps `Network` into `Local` when the two differ. Store 6's seam is
`SourceOfTruth<K, V>`, with one value type and a reader that emits a nullable row.

A Store 6 implementation must do the following:

* Emit the current row or `null` immediately as the first value.
* Keep the reader live.
* Publish changes made through that instance.
* Make a write visible to its own reader once the write returns normally.
* Make each write atomic when it throws, including on cancellation.

`deleteNamespace` is new.

Use the contract kit in `store6-testing` when implementing the seam. The Room and SQLDelight
adapters implement it over an existing application database.

## Converter to callbacks

Store 5's `Converter<Network, Local, Output>` defines `fromNetworkToLocal` and
`fromOutputToLocal`. Store 6 has no converter seam and no direct replacement component. A Store 6
store is typed on one value type `V`.

Map the network payload to `V` inside the fetcher before returning it. Map `V` to and from database
rows inside the persistence adapter's callbacks. For example, `SqlDelightSourceOfTruth` takes
`readQuery`, `writeRow`, and delete callbacks over generated queries. The conversion still exists.
It lives at the boundary where the representation changes, not in a Store component.

## Validator to native freshness

Store 5's optional `Validator.isValid(item)` asks one question about each item. Store 6 moves the
common job into policies on each call and durable state. A read is planned from resident availability,
freshness metadata, durable staleness, and one of five policies:

* `CachedOrFetch`
* `MaxAge`
* `MustBeFresh`
* `StaleIfError`
* `LocalOnly`

Every `StoreResult.Data` reports `isStale`, and `invalidate`, `invalidateNamespace`, and
`invalidateAll` record staleness directly.

The seam still contains a `FreshnessValidator`, but it doesn't check each item the way a Store 5
validator does. Its pure `plan(context)` function returns one of the `FetchPlan` outcomes `Skip`,
`Fetch`, or `Conditional` for one coherent read snapshot. Use the native policies unless they can't
express your read planning decision.

## MutableStore and Updater to mutationStore, mutate, and drain

> **Note**
>
> This row is experimental. `store6-mutations` is a separate artifact, and every public symbol is
> `@ExperimentalStoreApi`.

Store 6 has no standalone `Updater`. Store 5's `MutableStore.write(...)` and `Updater.post(...)`
move into one journaled path:

1. Register named, typed write shapes in a `MutatorRegistry`.
2. Enqueue one with `mutate(key, ref, args)`.
3. Push a foreground pass with `drain(key)` or `drain()`.
4. Implement the `MutationServer` transport contract in your app. It has two methods:
   `push(request): MutationAck` and `retire(request): MutationRetirementAck`.

The Store 5 write queue for each key becomes a durable FIFO ordered by client sequence. Its current
state is inspectable through `pending(key)`, `pendingWrites()`, and `deadLetters()`.

Conflict handling moves into an optional `conflicts { precondition(...); merge(...) }` block.
Without a registered merge, the server value wins, and you can't remove that final step. Register
each write shape once with `mutator`, `update`, `create`, `delete`, or `upsert`. A closure at the
call site never becomes a durable intent. `update` declines when the confirmed base is absent,
`delete` always applies `MutationPresence.Absent`, and `upsert` can't decline.

The remote endpoint must treat a repeated idempotency key as the same request. If the server
accepts a push before the local acknowledgement receipt commits, the durable phase stays
`INFLIGHT`, and a later drain can push the same generation again. Once `ACKED` is durable,
recovery can repeat local adoption, effects, and retirement, but it never calls
`MutationServer.push` again for that generation.

Continue with [Authoring mutators](https://store.mobilenativefoundation.org/llms/store6/mutations/mutators.md),
[Implementing a MutationServer](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md),
[Conflict resolution](https://store.mobilenativefoundation.org/llms/store6/mutations/conflicts.md), and
[Draining and restart](https://store.mobilenativefoundation.org/llms/store6/mutations/drain-and-restart.md).

## Bookkeeper to the journal, with a name collision

Store 5's `Bookkeeper` records the time of each failed sync for each key so later reads can detect unsynced
local changes and resolve conflicts. There is no direct Store 6 component with that job.

The mutation journal is the replacement system. It records durable intents, attempt generations,
acknowledgement progress, normalized failures, and retirement. Inspect it with `pending(key)`,
`pendingWrites()`, and `deadLetters()`. An app can discard or requeue a dead letter. The default
journal is in memory. Use the SQLDelight adapter or another conforming durable implementation when
queued work must survive a process restart.

> **Note**
>
> Store 6 core also has a type named `Bookkeeper`, but it performs a different job. It records
> freshness metadata, failures, stale marks for each key, and namespace and global watermarks with
> one increasing sequence. A key is durably stale exactly when
> `max(mark/ns/global) > (success ?: 0)`. Store installs an in memory implementation by default. It
> does not track failed write synchronization.

## Not in the map

Store 5 memory cache configuration doesn't become another component. Store 6 uses `maxIdleKeys`,
default 128, to bound how many idle per key engines stay resident. Eviction discards derived
engine state, not durable rows, metadata, stale marks, or watermarks.

Store 5's builder `scope(...)` becomes `parentScope(...)`, which closes the store when the scope is
cancelled. It doesn't set the dispatcher. `dispatcher(...)` does. Without a parent scope, a store
runs until you call `close()`.

Read [Memory and lifecycle](https://store.mobilenativefoundation.org/llms/store6/concepts/memory-and-lifecycle.md) for both boundaries.
