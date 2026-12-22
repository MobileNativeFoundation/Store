# Extending Store through the seam

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/guides/extending

Markdown: https\://store.mobilenativefoundation.org/llms/store6/guides/extending.md

Source kind: site-authored; source path: content/docs/store6/guides/extending.mdx

Store exposes a small set of extension seams for decorators, telemetry, advisory events,
projection, time, and acknowledgement through the engine. With these APIs, an extension stays
outside the engine and keeps Store's public contracts.

> **Note**
>
> Every seam type on this page is `@ExperimentalStoreApi`. Implementing `Store` or a seam interface
> also requires the `DelicateStoreApi` subclass opt in. The seam package is a freeze candidate and
> is not frozen. Read [API tiers](https://store.mobilenativefoundation.org/llms/store6/concepts/api-tiers.md) and the
> [stability policy](https://store.mobilenativefoundation.org/llms/store6/stability.md) before you publish an extension against it.

## Use the reference module

The patterns below come from `extension-probe`, an unpublished module in the Store repository. It
shows that the public Store API and the seam package are enough to build these extensions without
engine access.

Copy the pattern you need into your own extension, and keep your public surface narrower than the
engine capabilities it uses.

## Write a delegating decorator

A Store decorator can use Kotlin delegation and override only the behavior it owns. The probe's
`LoggingStore` intercepts `stream`, logs all four `StoreResult` kinds, and delegates every other
Store operation:

```kotlin
/** A public-API decorator whose `runtime()` is null because it exposes its own affordances. */
@OptIn(DelicateStoreApi::class)
public class LoggingStore<K : StoreKey, V : Any>(
    private val delegate: Store<K, V>,
    private val log: (String) -> Unit,
) : Store<K, V> by delegate {
    override fun stream(
        key: K,
        freshness: Freshness,
    ): Flow<StoreResult<V>> =
        delegate.stream(key, freshness).onEach { result ->
            log(
                when (result) {
                    is StoreResult.Loading -> "loading(${key.canonicalId()})"
                    is StoreResult.Data -> "data(${key.canonicalId()}, ${result.origin})"
                    is StoreResult.Revalidated -> "revalidated(${key.canonicalId()})"
                    is StoreResult.Error -> "error(${key.canonicalId()})"
                },
            )
        }
}
```

Calling `runtime()` on this decorator returns `null`. The runtime extension recognizes a Store
backed by the engine, not a wrapper that delegates to one. So a decorator exposes only its own
capabilities and doesn't leak its delegate's raw ones.

The [mutation facade](https://store.mobilenativefoundation.org/llms/store6/mutations.md) follows the same narrowing pattern. It delegates Store
reads and maintenance but leaves `runtime()` null so its raw write handle stays hidden.

## Collect metrics with telemetry

`MetricsTelemetry` shows that lifecycle metrics don't need an engine subclass or downcast. It
implements only `StoreTelemetry` and counts fetch starts, fetch successes, fetch failures, serves,
invalidations, and clears.

None of the six handlers suspend. An implementation must return quickly, must not block, and must
not throw. The engine doesn't call a telemetry handler while it holds its state lock or write lock.
Install one sink with `telemetry(sink)`. When telemetry is unset, the sink is null and the engine
skips telemetry work.

See [Devtools and the inspector](https://store.mobilenativefoundation.org/llms/store6/guides/devtools.md) for the provided telemetry sinks and
`storeTelemetryOf(...)`, which combines several sinks into the one telemetry slot.

## Consume KeyEvents

`StoreRuntime.keyEvents` is an advisory event flow. `KeyEvents` is open, not sealed, and its
constructors are internal because only the engine produces events. Keep an `else` branch so a new
event type in a minor release doesn't break your `when` expressions.

The probe uses this complete consumer shape:

```kotlin
public fun describeKeyEvent(event: KeyEvents): String =
    when (event) {
        is KeyEvents.Written -> "written(${event.key.canonicalId()}, ${event.origin})"
        is KeyEvents.Invalidated -> "invalidated(${event.key.canonicalId()})"
        is KeyEvents.Deleted -> "deleted(${event.key.canonicalId()})"
        else -> "unknown(${event.key.canonicalId()})"
    }
```

Delivery is best effort. The hot flow has replay `0` and a bounded buffer of `64`. When the buffer
overflows, it drops the oldest event. Don't make correctness depend on receiving every event.
Durable facts stay in Store state and bookkeeping.

The flow never completes, even after `Store.close()`. Scope collection to the extension's own
lifecycle and cancel it there. Purge sweeps, watermarks that cover keys that aren't resident,
external source of truth changes, and superseded fetches emit no key event.

## Write through StoreRuntime and StoreWriteHandle

`store.runtime()` returns a nullable `StoreRuntime<K, V>`. A Store backed by the engine exposes
three capabilities without a downcast:

* `writeHandle` is the acknowledgement and freshness path.
* `keyEvents` is the best effort event flow described above.
* `telemetry` is the exact sink configured at build time, or `null` when none was installed.

Other stores, fakes, and decorators return `null`. Check the result at the extension boundary
instead of assuming that every `Store` implementation has an engine runtime.

`StoreWriteHandle.apply(key, value)` writes through the configured source of truth under the
engine write lock. Streams observe the committed value as `Data(origin = SOT)`. It doesn't fetch,
call the network, or record bookkeeping success. A persistence failure other than cancellation
throws a `StoreException` with `StoreError.Persistence`, keeps the cause, and leaves engine state
unchanged.

`markStale(key)` behaves like `Store.invalidate(key)`, including the key event and the
invalidation telemetry callback. `confirmFresh(key, etag)` records bookkeeping success when a
resident value exists, clears durable staleness like a `304 Not Modified`, and refreshes resident
metadata without fetching. It does nothing without a resident value. It isn't a way to observe
data, and it doesn't tie freshness to an earlier writer or request.

To adopt an acknowledged value, call `captureFreshness(key)` before you send the request, then pass
the returned evidence to `applyAcknowledgement(key, value, etag, freshnessEvidence, adoption)`.
That call commits the value and its ETag under one engine commit fence. Current evidence records
bookkeeping success and clears earlier stale marks. Missing or expired evidence marks the key
durably stale first and then writes the value without recording success. The default
implementation marks the key stale and calls `apply`, so it never confirms freshness or supplies
adoption proof. A custom write handle that needs those guarantees must override it.

> **Info**
>
> `StoreWriteHandle` is the acknowledgement path for extensions, not a general write API for apps.
> App writes go through the [journaled mutation path](https://store.mobilenativefoundation.org/llms/store6/mutations.md).

## Project streams with an overlay

`Overlay<K, V>` is the core projection seam for streams. Install one with
`StoreBuilder.overlay(overlay)`. The last registration wins. Without an overlay, streams read
resident values directly, and Store allocates no projection writer or readiness state.

The public interface is:

```kotlin
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface Overlay<K : StoreKey, V : Any> {
    /** Computes the current projected value for [key] from confirmed [base] or absence. */
    public fun apply(
        key: K,
        base: V?,
    ): V?

    /**
     * Projects [base] with optional proof that its observation includes one source adoption.
     *
     * A non-null [adoption] identifies an exact committed source observation, including its
     * metadata-only successors. Null supplies no adoption proof. The default delegates to [apply]
     * without inspecting identity. Implementations must satisfy the same purity and failure
     * contract as the two-argument overload.
     */
    public fun apply(
        key: K,
        base: V?,
        adoption: SourceAdoption?,
    ): V? = apply(key, base)

    /** Signals keys whose projection inputs changed without changing confirmed residence. */
    public val changes: Flow<StoreKey>
}
```

`apply` receives the latest confirmed value, or `null` for confirmed absence. Its return value
affects the stream like this:

| Confirmed base | `apply` result            | Stream projection                                                                |
| -------------- | ------------------------- | -------------------------------------------------------------------------------- |
| not null       | equal value               | Keep the confirmed envelope, including origin, age, staleness, and refresh state |
| not null       | different value, not null | Emit overlay data with zero age and no staleness                                 |
| not null       | `null`                    | Expose absence, which is an optimistic delete                                    |
| `null`         | value, not null           | Emit overlay data, which is an optimistic create                                 |
| `null`         | `null`                    | Preserve confirmed absence                                                       |

For an overlay value, `refreshing` reflects the live fetch slot. Overlays never project
`Store.get`. They affect only `stream`.

The three argument overload adds `adoption`, a `SourceAdoption` identity. The engine passes an
identity only for a source observation proven to include the commit that `applyAcknowledgement`
made with that identity. Successors that change only metadata keep it. Unrelated writes and
unproven raw observations pass `null`. An overlay can use the identity to stop projecting the
acknowledged optimistic prefix. Create a new identity for each acknowledgement generation. The
identity lives only in memory, so it isn't durable adoption proof after a journal reopens. The
default implementation ignores `adoption` and calls the two argument overload. Recompile custom
overlays against this version. The JVM build emits the new overload as an abstract interface
method with `DefaultImpls`, so an implementation compiled earlier doesn't gain binary
compatibility from the default.

The engine calls `apply` once for each accepted residence revision or matching `changes` emission,
however many collectors there are. `apply` must be pure, must not block or throw, and must not call
back into Store. It runs outside Store locks. Emit a key from `changes` after that key's projection
input changes. The engine filters those signals by canonical key identity. The flow can complete
normally but must not fail.

If `apply` or `changes` breaks these rules, projection ends for that key. Current and future
projected streams fail with an internal exception that keeps the original cause. The engine never
falls back to unprojected data. The mutation extension emits projection change signals after
confirmed commit and retirement. The [mutations overview](https://store.mobilenativefoundation.org/llms/store6/mutations.md) explains that lifecycle.

## Supply time with WallClock

`WallClock` supplies wall time for age and freshness bound calculations only. Its interface is one
function that doesn't suspend:

```kotlin
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface WallClock {
    /** Returns the current wall-clock time in milliseconds since the Unix epoch. */
    public fun nowEpochMillis(): Long
}
```

`nowEpochMillis()` returns milliseconds since the Unix epoch. Implementations must be cheap and must
not block. Don't use this clock to order events. Store orders successes, stale marks, and
watermarks with its own increasing sequence, not wall time.

If you don't call `wallClock(...)`, `StoreBuilder` uses an internal system clock backed by each
platform's wall clock. Install a custom clock only when the Store needs a different time source for
age and bounds. In tests, use `TestWallClock` from `store6-testing`. The
[testing guide](https://store.mobilenativefoundation.org/llms/store6/guides/testing.md) covers its controls.

## Study a transactional acknowledgement

`CoordinatedTransactionalSourceOfTruth` is a reference implementation of one hard extension
boundary. It wraps a `TransactionalSourceOfTruth` and exposes a paired overlay. During
`acknowledge`, each active reader collection has its own gate and generation for each key.

The sequence is:

**Transactional acknowledgement: success**

Open the transaction, coalesce retirement signals, commit, apply and confirmFresh, restart collection, recapture the authoritative first row, deliver it, then release one retirement signal.

* SUCCESS / FOLLOW STEPS 01–08
* 01
* Transaction
* open
* 02
* Retirement signal
* coalesced
* 03
* Commit
* 04
* apply +
* confirmFresh
* 05
* Collection
* restart
* 06
* Authoritative
* first-row recapture
* 07
* Row delivery
* 08
* One retirement
* signal
* Ordered operation
* Commit and recapture boundaries

[Open full-size diagram](https://store.mobilenativefoundation.org/diagrams/extension-lifecycle.html)

**Transactional acknowledgement: rollback**

After transaction rollback, restart collection, recapture the authoritative first row, and discard retirement signals; confirmFresh is not an observation step.

* Transaction rollback
* Collection restart
* Authoritative
* first-row recapture
* Discard retirement signals
* confirmFresh is not an observation step
* Ordered operation
* Authoritative recapture

[Open full-size diagram](https://store.mobilenativefoundation.org/diagrams/extension-lifecycle-rollback.html)

1. Close the key's gate and open the source of truth transaction.
2. Write the confirmed echo, which is the value that the server returned, and retire the journal
   entry in that transaction. Retirement signals sent while the gate is closed are combined into one.
3. After the transaction commits, adopt the echo with `StoreWriteHandle.apply`, then call
   `confirmFresh` with its ETag.
4. Restart each active source of truth collection. Its first row, which the contract requires
   immediately, captures the current committed state, and older generations are ignored.
5. Deliver those rows before releasing the one combined retirement signal.

The journal storage that the retirement callback uses must join the delegate's transaction. The
callback type can't enforce this. If the transaction rolls back, the wrapper captures the current
state the same way, discards the retirement signals, and doesn't use `confirmFresh` to observe
data.

> **Note**
>
> This coordinator is an unpublished reference, not a general journal implementation. Use it to
> study the ordering boundary, not as a dependency or a ready write system. The
> [persistence guide](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md) defines the transaction and reader contracts
> that make step 4 possible.
