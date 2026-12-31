# Journal storage

Canonical page: https\://store.mattramotar.dev/docs/store6/mutations/journal-storage

Markdown: https\://store.mattramotar.dev/llms/store6/mutations/journal-storage.md

Source kind: site-authored; source path: content/docs/store6/mutations/journal-storage.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` and `store6-mutations-sqldelight` are separate
> experimental artifacts. Their public declarations carry `@ExperimentalStoreApi` and can change or be
> removed in any release before beta01. The SQLDelight artifact has one public type:
> `SqlDelightMutationJournalStorage`. Read the [stability policy](https://store.mattramotar.dev/llms/store6/stability.md) before
> adopting either artifact.

> **Note**
>
> **Durable storage does not make remote acceptance and local acknowledgement receipt atomic.** Remote
> acceptance followed by process death before the local acknowledgement receipt commits leaves the
> intent `INFLIGHT`. Restart can replay the same immutable generation with the same idempotency key.
> Once the receipt is durable, restart can repeat adoption, effect application, or retirement
> finalization, but it doesn't push that generation again. The endpoint must treat a repeated
> `idempotencyKey` as the same request.

## The default is in memory

If you leave `journalStorage(...)` unset, `MutationStoreBuilder` creates one
`InMemoryMutationJournalStorage`. Its journal remains available only for the lifetime of that
instance. Reusing the same object can model a reopen while the process is alive, but process death
loses every queued record. Real restart hydration requires a persistent implementation reopened
over the same durable store.

Each in memory transaction takes one mutex and works on a private snapshot. A normal return
validates and commits the whole snapshot. Any thrown `Throwable` discards it. This makes the default
useful for optimistic UI and queued work within one process run, not for a durable offline queue.
Use durable storage before depending on replay after process death. The
[drain and restart guide](https://store.mattramotar.dev/llms/store6/mutations/drain-and-restart.md) covers the hydration and replay
contract.

## The SQLDelight journal

`SqlDelightMutationJournalStorage(driver, transacter)` persists the journal in SQLite. The
`SqlDriver` and `Transacter` must address the same connection and database authority. Store cannot
verify that pairing. The constructor creates or validates the journal tables on the calling thread,
so construct the adapter on a thread that can do disk I/O.

> **Note**
>
> **Treat the driver and transacter as one authority.** A mismatched pair breaks transaction and
> local ID guarantees. Construct the adapter before exposing the driver to concurrent work.
> Store's SQLDelight adapters take turns on a driver that they share. They can't coordinate with SQL
> that your app runs on that driver. To make your SQL take its turn, run it inside
> `SqlDelightSourceOfTruth.withTransaction`.

The adapter supports synchronous drivers whose raw operations return `QueryResult.Value`. Async web
drivers are not supported. All of Store's SQLDelight adapters on one driver use the same lock, so
their transactions run one at a time. The lock is one of 64 that Store picks by the driver's hash,
so unrelated drivers can share one.

Each journal transaction runs on the third constructor parameter, `transactionDispatcher`. The one
exception is the [shared transaction](https://store.mattramotar.dev/docs/store6/mutations/journal-storage#save-an-accepted-write-in-one-transaction). The default
dispatcher is `Dispatchers.IO` on JVM, Android, and native targets. If you pass a dispatcher with a
single thread, don't block that thread while you wait for the store, because the journal then waits
for it. Keep the dispatcher open while the storage is in use.

Construction installs a separate schema that the adapter owns. Its `store6_mutation_*`,
`store6_key_alias`, and `store6_key_tombstone` tables are separate from your generated schema, and
SQLite `user_version` remains yours. This schema keeps its own `store6_mutation_schema` version row.
The current version is 2. Construction can migrate version 1 to version 2 when durable mutation
namespaces are quiescent. If they are not, construction fails with instructions to drain or park
and retire the remaining work before retrying the upgrade.

Given an existing `SqlDriver`, its matching generated database or other `Transacter`, and the
required mutation store inputs, install the adapter through the builder:

```kotlin
@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.sqldelight.SqlDelightMutationJournalStorage

val journal =
    SqlDelightMutationJournalStorage(
        driver = driver,
        transacter = database,
    )

val store =
    mutationStore(
        registry = registry,
        server = server,
        keyResolver = keyResolver,
        valueCodecVersion = 1,
        valueCodec = valueCodec,
    ) {
        fetcher(networkFetcher)
        journalStorage(journal)
    }
```

## Save an accepted write in one transaction

After the server accepts a write, Store saves the accepted value, its freshness metadata, and the
journal's progress. By default these are separate steps. If the app stops between them, the next
drain can save the accepted value again. It keeps a value that the store fetched after the restart.
It can replace a value that was fetched before the app stopped, and then marks the key stale.

Store saves all three in one transaction when `persistence`, `bookkeeper`, and `journalStorage` are
the SQLDelight adapters and all three were constructed with the same `SqlDriver` object. The
[Store SQLDelight adapter](https://store.mattramotar.dev/llms/store6/sqldelight.md) is a separate artifact that has the first two.
Two drivers over the same database file don't count as the same object.

With any other configuration, Store uses separate steps and doesn't report it. Call
`requireAtomicAcknowledgement()` in the builder to make `mutationStore` throw
`IllegalArgumentException` instead.

One transaction doesn't remove every repeat. If the app stops, the drain is cancelled, or the
transaction fails before the commit, the next drain still saves the accepted value, unless the store
has fetched a newer one in the meantime. [Stability](https://store.mattramotar.dev/docs/store6/stability#mutations) has the exact
rules.

The transaction runs in the coroutine context that called `drain`, not on `transactionDispatcher`.
Don't call `drain` on a thread that must not do disk I/O.

To move an existing journal to the shared driver, first send its pending writes and handle its
dead letters. Store doesn't copy the old journal, so anything left in it stays in the old database.

## Open one store for each journal

A journal serves one open store for each client ID, which identifies the installation to the server.
By default the store generates the ID and the journal keeps it. The `clientId(...)` builder option
sets it. While a store is open, a second store in the process that uses the same journal and client
ID fails with `IllegalStateException` on its first read or write. Two stores that both leave
`clientId` unset count as the same client. Give each store its own journal, and close a store before
you use its replacement.

Store doesn't detect this mistake when each store has its own storage object over one database, and
either both stores set the same `clientId` or the journal has the ID `client-0` from an early
snapshot. If both stores receive the same storage object, Store detects it. Don't open one journal
from more than one process.

Stores with different client IDs can share a journal only if they never use the same key, even after
one of them closes. This includes the keys that the server redirects writes to. Otherwise a write to
the shared key can go to the other store's target key, or block every later write in its namespace.

## Implementing custom storage

> **Note**
>
> **Custom storage requires an extra opt in.** Both `MutationJournalStorage` and
> `MutationJournalTransaction` use `@SubclassOptInRequired(DelicateStoreApi::class)`. An implementation
> must explicitly accept that opt in in addition to the experimental API tier.

The interface has one transaction method:

```kotlin
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface MutationJournalStorage {
    /** Runs [block] as one serializable, exception-atomic unit of work. */
    public suspend fun <R> transaction(block: (MutationJournalTransaction) -> R): R
}
```

Treat each callback as one serializable unit that is atomic on exceptions. A normal return commits every
operation. Any thrown `Throwable`, including cancellation, commits nothing and propagates unchanged.
The outer function is suspending, but the callback is not. Codec, resolver, transport, and policy
work cannot suspend while the transaction is held. The `MutationJournalTransaction` handle becomes
invalid as soon as the callback returns.

Storage implementations must also preserve these representation rules:

* Persist enum names, never ordinals.
* Store every time as Unix epoch milliseconds.
* Copy every byte array on entry and again on delivery.
* Allocate local IDs for intents and failure evidence through the interface's insertion methods.
* Return records in the contract's deterministic orders:
  * Clients: client ID.
  * Intents and executions: client sequence.
  * Attempts and acknowledgements: client sequence, then generation.
  * Failures: local failure ID.
  * Effects: client sequence, then effect index.
  * Aliases and tombstones: deterministic source or generation identity.

`MutationJournalTransaction.removeParkedIntent` deletes a parked intent with its execution,
attempts, acknowledgements, failures, and effects. The client's sequences don't change. The deleted
sequence is never allocated again, and it counts as retired. A storage implementation written for
6.0.0-alpha02 or earlier must add this function.

### The nine journal records

The storage package defines nine logical records as the implementation contract.
Preserve their roles and their constructor invariants.

| Record                       | Role                                                             | Key invariants                                                                                                                                                                                                                                             |
| ---------------------------- | ---------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `MutationClientRecord`       | Allocation and retirement high water state for one client        | `recordVersion` is positive. `0 <= serverConfirmedRetiredThroughSequence <= retiredThroughSequence <= lastAllocatedSequence`.                                                                                                                              |
| `MutationIntentRecord`       | Immutable encoded mutation intent                                | `recordVersion`, `clientSequence`, and `mutatorVersion` are positive. `argsBlob` is copied on construction and every read.                                                                                                                                 |
| `MutationExecutionRecord`    | Current durable execution state for one intent                   | Sequence is positive. Generation and attempt are zero or greater. `lastAttemptAt` exists exactly after an attempt. `activeFailureId` exists exactly in `PARKED`, and `retiredAt` exactly in `RETIRED`. Prepared phases reference a positive generation.    |
| `MutationAttemptRecord`      | Immutable semantic generation with a write once conflict receipt | Sequence, generation, and codec version are positive. Advertised retirement is zero or greater. Base and optimistic blob presence matches the corresponding presence enum. Metadata and conflict receipt fields are internally complete. Blobs are copied. |
| `MutationAckRecord`          | Write once acknowledgement for one exact generation              | Sequence, generation, and codec version are positive. Authoritative blob presence matches its presence enum. Canonical target fields are both absent or both present, and a target requires an authoritative present value. The blob is copied.            |
| `MutationFailureRecord`      | Append only normalized failure evidence                          | Sequence is positive and generation is zero or greater. `detail` is at most 128 UTF-8 bytes and `message` at most 1,024 UTF-8 bytes.                                                                                                                       |
| `MutationEffectRecord`       | One durable key or namespace invalidation                        | Sequence is positive and effect index is zero or greater. `canonicalId` exists exactly for `KEY`. `completedAt` is null exactly while disposition is `PENDING`.                                                                                            |
| `MutationKeyAliasRecord`     | Redirect edge within one namespace                               | Creator sequence is positive. Source and target namespaces match. Source and target IDs differ. `activatedAt` exists exactly for `ACTIVE`.                                                                                                                 |
| `MutationKeyTombstoneRecord` | One absence generation for an effective identity                 | Creator sequence is positive. Successor identity fields are paired, and any successor sequence is positive. Pending, active, and superseded states carry exactly their required activation and supersession fields.                                        |

### Pruning

`prune(clientId, serverConfirmedRetiredThroughSequence)` can remove eligible rows only at or below
the client's persisted retirement prefix that the server confirmed. The supplied prefix must not exceed that
persisted value. Ordinary pruning never removes alias redirects or active or pending tombstone
generations.

A superseded tombstone becomes eligible only when its creator is within the supplied prefix and its
superseding intent is also within the persisted prefix, confirmed by the server, of the client that owns that
intent. Keep these checks inside the same transaction as the deletions.

## Certifying an implementation

Extend `MutationJournalStorageContractKit` in a consumer test source set. Implement
`createStorage()` with a fresh journal and `reopenStorage(previous)` with a new adapter over the same
durable store, then run every inherited test on every supported target. The kit also includes
crash scenarios on both sides of the commit boundaries for retirement finalization and pruning. The
[mutations testing guide](https://store.mattramotar.dev/llms/store6/mutations/testing.md) shows the contract kit setup.
