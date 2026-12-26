# Persistence: the SourceOfTruth contract

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/guides/persistence

Markdown: https\://store.mobilenativefoundation.org/llms/store6/guides/persistence.md

Source kind: site-authored; source path: content/docs/store6/guides/persistence.mdx

`SourceOfTruth<K, V>` is Store's persistence seam for one nullable row per key. Install an
implementation with `persistence(sot)` on `StoreBuilder`. Without one, the builder installs an
internal source of truth that keeps values in memory, so Store doesn't write values to disk.

## Know how Store uses a source of truth

The engine reads `SourceOfTruth.reader`, writes successfully fetched values through
`SourceOfTruth.write`, and treats `SourceOfTruth.delete` as a removal from persistence. The
interface has five operations:

* `reader(key): Flow<V?>`
* `write(key, value)`
* `delete(key)`
* `deleteNamespace(namespace)`
* `deleteAll()`

The row type `V` is non null. `reader` emits `null` when the row is absent. The seam has no
`clearCache` operation, because clearing Store's memory doesn't change persistence.

The read path is:

**The persistence read path**

Memory can satisfy a read; otherwise SourceOfTruth.reader feeds stream emissions, and a policy-permitted fetch writes through SourceOfTruth so reader notifications can emit later values.

* READ THROUGH THE PERSISTENCE SEAM
* MISS
* OBSERVE
* ABSENT + POLICY FETCHES
* WRITE
* NOTIFY
* Read request
* Memory
* May satisfy read
* SourceOfTruth
* reader(key)
* Stream
* emissions
* Fetcher
* Successful value
* SourceOfTruth
* write(key, value)
* Persistence seam
* Stored value
* Notification can emit

[Open full-size diagram](https://store.mobilenativefoundation.org/diagrams/persistence-read-path.html)

Memory can satisfy a read before Store reads persistence. When Store collects the source of
truth, that reader flow feeds later stream emissions. A successful fetch is written through the
same seam, and the resulting reader notification can feed later emissions.

## Meet the reader contract

Every `reader(key)` implementation must follow these rules:

* Every collection first emits the current row, or `null` when the row is absent.
* While collected, it emits every later matching change made through that source of truth
  instance. This includes a write equal to the current value, and a matching `delete`,
  `deleteNamespace`, or `deleteAll`, which emits `null`. Emissions can be conflated.
* Collection never completes normally. A failure other than cancellation is allowed. Store retries
  the reader, and every new attempt starts again with the current row. Cancellation propagates.
* A change made while no reader is collected must appear in the next collection's first emission.
  Whether an active reader reacts to changes made through another source of truth instance is up
  to the implementation. Store's memory path can keep serving the previously observed value until
  that new collection begins.

This matters for database adapters. A database can hold a newer row without a signal that wakes the
active reader of an existing adapter instance. The next collection must still begin with that
newer row.

## Meet the write contract

`write`, `delete`, `deleteNamespace`, and `deleteAll` share one completion rule:

* **Normal return means applied.** A later reader collection begins with the applied row or
  absence. The change has also been published to every matching active collection, although
  downstream operators can still have it queued.
* **Throwing means not applied.** Completion is atomic for every `Throwable`, including
  `CancellationException`. The one exception is a failure in code that the app runs after the
  commit, such as a query listener. The change is then applied, and matching active collections must
  still receive its row or absence.

A write can publish intermediate rows, including `null`. Its notification of the final row or
absence must be the last one for that row before the write returns. So any later notification that
supersedes the write comes after it returns.

`deleteNamespace` and `deleteAll` remove matching persisted rows. Active readers receive `null`
and remain live for later writes.

## Detect transaction support

`TransactionalSourceOfTruth<K, V>` extends `SourceOfTruth<K, V>` with one operation:

```kotlin
public suspend fun <R> withTransaction(block: suspend () -> R): R
```

The block is atomic with respect to writes made through that source. Normal return means that every
write in the block committed. The capability is optional, and Store detects it by checking `sot is
TransactionalSourceOfTruth`. Store never assumes that a plain `SourceOfTruth` is transactional, and
the interface has no silent fallback that drops atomicity.

The capability alone doesn't promise that a separately installed `Bookkeeper` joins the same
transaction. That boundary depends on the adapter and how its row and metadata
operations share a database.

## Choose Room or SQLDelight

Both adapters implement the source of truth contract. Their durable atomicity, reader signaling,
and target coverage differ:

| Boundary        | Room                                                                                                                                                                                                                                                                                                                                              | SQLDelight                                                                                                                                                                                                                                                                                                                                                                                                    |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Atomicity       | `RoomSourceOfTruth` writes rows in a transaction. Store's value write and the separate `RoomBookkeeper` metadata write are two durable steps that are not atomic together. A crash, or a metadata write failure that the bookkeeper absorbs, can leave a value without freshness metadata. Store then treats the value as stale with unknown age. | Each row write and its matching metadata write commit in one `Transacter` transaction. The callbacks, transacter, bookkeeper, and adapter must share the same `SqlDriver`. A mutation journal on that driver can join the transaction. See [one transaction for an accepted write](https://store.mobilenativefoundation.org/docs/store6/mutations/journal-storage#save-an-accepted-write-in-one-transaction). |
| Reader behavior | The adapter tracks a generation for each write on top of Room's table level invalidation. For structural value types, a rewrite of an equal value through the instance emits once. A write to another row in the same table doesn't emit an unchanged value again.                                                                                | Signals belong to the instance. Writes through the instance notify matching active readers, including rewrites of an equal value. Direct SQL and commits through another instance don't wake an existing reader. A new collection reads those changes in its first emission.                                                                                                                                  |
| Targets         | Eight of core's twelve targets: Android, JVM, iosArm64, iosSimulatorArm64, macosArm64, watchosArm64, tvosArm64, and linuxX64. It has no js, wasmJs, mingwX64, or iosX64 target.                                                                                                                                                                   | All twelve core targets. On JS and Wasm it compiles but doesn't run, because it requires a synchronous driver.                                                                                                                                                                                                                                                                                                |

Use the [Room adapter](https://store.mobilenativefoundation.org/llms/store6/room.md) or
[SQLDelight adapter](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md) walkthrough for concrete schema and wiring steps.

## Record freshness with the Bookkeeper seam

`SourceOfTruth` owns rows. `Bookkeeper` owns successful `StoreMeta`, consecutive failures, and the
ordering that decides durable staleness. The builder installs a bookkeeper that keeps records in
memory by default, and `persistence(sot)` doesn't replace it. Install a database backed
implementation with `bookkeeper(...)` when metadata, stale marks, and watermarks must survive a
rebuild.

Every operation on a key identifies its record only by `(key.namespace.value, key.canonicalId())`.
The key object's identity and its concrete class don't matter. Namespace operations match only
`namespace.value`.

Recorded successes, stale marks for each key, namespace watermarks, and the global watermark share
one increasing sequence for the store. A key's status follows this rule:

```text
durablyStale = max(key mark, namespace watermark, global watermark) > (last success or 0)
```

This ordering has three consequences:

* A record with only failures isn't durably stale until a positive stale mark or watermark covers
  it.
* A success recorded after an earlier mark or watermark clears that earlier staleness.
* Forgetting records never resets namespace or global watermarks, and watermarks only advance.

`status(key)` returns `KeyStatus?`. A non null status carries the latest successful `StoreMeta`,
the latest success sequence, the latest failure time, the consecutive failure count, and
`durablyStale`. A watermark can produce a stale status for a key that has no record. When there is
neither a record nor a covering watermark, `status` returns `null`.

Routine updates and maintenance handle storage failures differently:

* `recordSuccess`, `recordFailure`, and `forget` for one key don't throw storage failures.
  Implementations absorb or report those failures themselves. Cancellation can still propagate. An
  implementation can also throw when the caller runs the operation inside `withTransaction` on the
  same database, as `SqlDelightBookkeeper` does. `recordSuccess` also clears the failure timestamp
  and count.
* `markStale`, `advanceStaleWatermark`, `advanceGlobalStaleWatermark`, `forgetNamespace`, and
  `forgetAll` can throw storage failures. Each is atomic for every `Throwable`, including
  cancellation. Normal return means the whole operation applied, and throwing means it had no
  effect.

The default bookkeeper keeps these records only while its instance exists. A new instance starts
with no records or watermarks. A persistent bookkeeper must durably retain the
same information. See
[Memory, eviction, and store lifecycle](https://store.mobilenativefoundation.org/llms/store6/concepts/memory-and-lifecycle.md) for the boundary
between engine residence and durable state.

## Certify a custom implementation

Extend `SourceOfTruthContractKit<K, V>` in your test source set and return a fresh implementation
from `createSourceOfTruth()`. This sample comes from the kit's KDoc:

```kotlin
class MySourceOfTruthContractTest : SourceOfTruthContractKit<MyKey, MyValue>() {
    override fun createSourceOfTruth() = MySourceOfTruth()
    override val keyA = MyKey("users", "a")
    override val keyB = MyKey("users", "b")
    override val keyOtherNamespace = MyKey("teams", "a")
    override fun value(index: Int) = MyValue("value-$index")
}
```

Every inherited `@Test` runs on every target you compile. For the source of truth kit, those tests
cover reader, write, and delete behavior. If your implementation also supplies a bookkeeper, add
`BookkeeperContractKit`. Its inherited tests cover canonical identity, failure state, success reset,
and watermark staleness.

Both kits also have public checks without `@Test`, which run only when you call them from your own
tests. In the source of truth kit, they cover cancellation and rollback. The
[testing guide](https://store.mobilenativefoundation.org/docs/store6/guides/testing#certify-custom-seams-with-contract-kits) shows how to
add them.

> **Note**
>
> `SourceOfTruth`, `TransactionalSourceOfTruth`, and `Bookkeeper` are `@ExperimentalStoreApi`.
> Implementing these seam interfaces requires the subclass opt in, and their shapes can change in
> any release. The seam package is a **freeze candidate and is not frozen**. See
> [API tiers](https://store.mobilenativefoundation.org/llms/store6/concepts/api-tiers.md) and the
> [stability policy](https://store.mobilenativefoundation.org/llms/store6/stability.md) before publishing an implementation.

## Next steps

* [Fetcher guide](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md): define the network side of read resolution.
* [Room adapter](https://store.mobilenativefoundation.org/llms/store6/room.md): wire an existing Room database.
* [SQLDelight adapter](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md): wire generated queries and one synchronous driver.
* [Testing guide](https://store.mobilenativefoundation.org/llms/store6/guides/testing.md): test stores, seams, and custom implementations.
