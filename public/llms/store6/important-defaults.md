# Important defaults

Canonical page: https\://store.mattramotar.dev/docs/store6/important-defaults

Markdown: https\://store.mattramotar.dev/llms/store6/important-defaults.md

Source kind: source-synced; source path: docs/store6/important-defaults.md

Source revision: 00b2c7f419ccb727f54e40e07f46426c699a2376

This page lists how a `store { fetcher { … } }` with no other configuration behaves (see the
[Quickstart](https://store.mattramotar.dev/llms/store6/quickstart.md)). Where an item names a test in parentheses, that conformance test
guarantees the behavior.

> **Info**
>
> **Zero configuration and explicit expert configuration are identical in behavior.** Setting
> the defaults by hand changes nothing observable. Both sides produce the same trace and the same
> fetch count (`zeroConfig_and_expertConfig_observeIdenticalDefaults`). The equivalence covers
> persistence, bookkeeper, freshness validator, idle cap, and dispatcher. It does not cover telemetry or
> overlay, which are unset on both sides.

## Freshness

See [Freshness policies](https://store.mattramotar.dev/llms/store6/concepts/freshness.md) for the complete policy contract for each call.

* **The default is `Freshness.CachedOrFetch`.** An absent key fetches. A resident fresh value is
  served without a second fetch (`defaultFreshness_isCachedOrFetch_zeroConfig`).
* **`MaxAge` within its bound serves the resident value without a second fetch**
  (`maxAgeWithinBoundServesResidentWithoutSecondFetch`).
* **An open `MaxAge` stream fetches again when its value passes the bound.** The stream emits
  `Loading`, fetches, and emits the new value (`valuePassesTheBound_streamFetchesAgain`). If the
  server answers that the value is not modified, the stream emits `Revalidated`, which does not
  carry the value (`serverConfirmsTheValue_boundCountsFromTheConfirmation`). If your UI hides the
  value on `Loading`, keep the last `Data` so that you can show its value again. If that fetch
  fails, the stream emits the error, withholds the old value, and tries again after one more bound
  (`refetchFails_streamShowsTheErrorAndTriesAgainAfterOneMoreBound`). The stream fetches about once
  per bound for as long as you collect it. For a bound shorter than one second, it fetches about
  once per second (`boundShorterThanOneSecond_fetchesOncePerSecond`). Stop collecting when the user
  can't see the data.
* **`MustBeFresh` always fetches**, even against a fresh resident value
  (`mustBeFreshRefetchesFreshResident`).
* **`LocalOnly` never fetches.** It serves the resident value
  (`localOnlyResidentIgnoresInvalidationForGetAndStream`), or the source of truth row when no value
  is resident. When neither exists, it fails with `Missing`, without a `Loading` frame and without
  calling the fetcher (`localOnlyWithoutResidentReportsMissingWithoutLoadingOrFetcherCall`).
* **`CachedOrFetch` serves a stale value while it revalidates.** Store serves the stale value
  immediately, and the refresh produces **exactly one** terminal outcome: one fresh `Data`, or one
  `Error` with the stale value already served, or one `Revalidated`. It never produces two
  (`ac1a_staleWhileRevalidate_successEmitsStaleThenExactlyOneFreshData`, and its
  `ac1b`/`ac1c`/`ac1d` siblings). A `get` on a stale resident value serves the stale value and
  refetches in the background (`getOnStaleResident_servesStaleThenRefetchesInBackground`).

## Retry

* **The engine does not retry your fetcher or back off.** A failed fetch schedules no background
  retry, whether the caller is a `get` or a live `stream` collector that survives the failure. A
  later call is new demand (`fetcherFailure_isNotRetried_zeroConfig`). A `MaxAge` stream whose value
  is too old is an exception: it tries again after one more bound, as described above. If you want
  retries, put them in your fetcher, where you control the policy.
* **A `CancellationException` from your fetcher is not a fetch failure.** It cancels every `get`
  call and `stream` collector that waits for the fetch, even when the caller's coroutine is still
  active. A `withTimeout` timeout in the fetcher has this effect. A `get` that starts after a clear
  and waits for a fetch from before the clear is an exception. See [Time out a
  fetch](https://store.mattramotar.dev/docs/store6/important-defaults#time-out-a-fetch).
* **The source of truth reader subscription heals itself.** If the reader pipeline drops, the engine
  subscribes again after a fixed internal delay. You cannot configure the delay, and it is not part
  of the contract.

### Time out a fetch

`withTimeout` throws `TimeoutCancellationException`, which is a `CancellationException`. If your
fetcher lets it through, every `get` and `collect` that waits for the fetch throws it, and the stream
ends without a `StoreResult.Error` (`fetcherTimeout_cancelsEveryWaiterWithoutErrorResult`).

* A stream that has already served a value also ends when its refresh times out
  (`fetcherTimeoutDuringRefresh_cancelsStreamThatServedValue`).
* A `get` that starts after a clear returned can wait for a fetch from before the clear. If that
  fetch times out, the `get` does not throw the exception. It fetches again
  (`olderFetchIsCancelledByItsFetcher_readFetchesAgain`).
* A `get` with `Freshness.StaleIfError` that waits for the fetch throws the exception. It does not
  fall back to the stale value.
* A `get` with `Freshness.CachedOrFetch` that finds a stale value still returns it, because it does
  not wait for the refresh.

To report the timeout as a fetch failure, catch `TimeoutCancellationException` in the fetcher and
throw an exception that is not a `CancellationException`:

```kotlin
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

val users = store<UserKey, User> {
    fetcher { key ->
        try {
            withTimeout(10.seconds) { api.getUser(key.id) }
        } catch (timeout: TimeoutCancellationException) {
            throw IllegalStateException("The user request timed out", timeout)
        }
    }
}
```

Store then handles the timeout like any other fetch failure. `stream` emits `StoreResult.Error`, and
`get` throws `StoreException` unless its freshness policy lets it return a stale value
(`fetcherTimeout_wrappedInOtherException_reportsFetchFailure`,
`staleIfErrorAfterInvalidationWaitsForFailureThenReturnsResident`).

In a `fetcherOfResult` fetcher, return `FetcherResult.Error` with the new exception. If you pass the
`TimeoutCancellationException` itself to `FetcherResult.Error`, Store cancels the waiting callers
(`fetcherResultError_cancellationIsEquivalentToThrowingCancellation`).

## Cache and memory

See [Memory and lifecycle](https://store.mattramotar.dev/llms/store6/concepts/memory-and-lifecycle.md) for guidance on eviction and
the store lifecycle.

* **By default, the source of truth and the bookkeeper are held in memory.** Nothing is written to
  disk until you install persistence.
* **Idle residency is capped at 128 keys.** An engine is quiescent when no collector, call, or fetch
  uses its key. Quiescent engines park in an idle set bounded by that cap, and the cap with zero
  configuration is the same as an explicit `maxIdleKeys(128)`
  (`defaultMaxIdleKeys_matchesExplicit128Cap`, `quiescentKeys_parkInIdle_boundedByMaxIdleKeys`).
* **Eviction touches only quiescent engines.** A key with an active collector or a fetch in flight
  is never evicted, and the number of idle engines stays within the cap
  (`churn10kKeyCycles_neverEvictsHeldEngines_andResidencyStaysBounded`,
  `activeCollector_pinsEngine_acrossChurn`,
  `inFlightFetch_pinsEngine_acrossWaiterCancellation_andCommits`).
* **Eviction does not lose staleness.** Destroying and recreating an engine preserves each key's
  stale mark and the namespace watermarks, and still triggers the refetch
  (`evictedEngine_recreation_semanticallyInvisible`). After an eviction, the first read reloads the
  value from the source of truth, so its origin is `SOT` and not `MEMORY`, and the next fetch sends
  no ETag.
* **Invalidation watermarks survive eviction.** A watermark is the bookkeeper's record of a
  namespace or global invalidation. It also covers keys that the store has never read
  (`invalidateNamespace_watermarkIsObservedForKeyUnseenByFreshStore`). The default bookkeeper is
  held in memory, so install a durable bookkeeper if watermarks must survive a process restart.
  Without one, a stored value that survives a restart has no freshness metadata and reads as stale.
* **Store keeps the memory cache equal to the source of truth for its own writes and clears**
  (`memoryCache_neverDivergesFromDurableTruth`). A change made outside the store reaches the memory
  cache through an active stream of that key, or when Store reloads the key after an eviction. Until
  then, `get` can return the older value.

## Dispatcher and lifetime

* **Fetches run on `Dispatchers.Default`** (`zeroConfig_fetchesOnDispatchersDefault`). To run them on
  another dispatcher, call `dispatcher(...)` in the builder. Work that a `get` or `stream` call does
  itself, such as loading a stored value that is not in memory, stays in the caller's coroutine
  context.
* **A store has no parent scope.** It stays open until you call `close()`. To close it when a scope is
  cancelled, pass that scope to `parentScope(...)` (`cancellingParentScope_closesStoreLikeClose`).
  The store does not take its dispatcher from the parent scope
  (`fetch_inheritsParentContextExceptDispatcher`).

## Deduplication and single flight

* **N concurrent callers share one fetch.** 50 getters and 50 collectors demanding the same key
  produce exactly one fetch, and all 100 observe its outcome
  (`ac2_fiftyGettersAndFiftyCollectorsShareOneFetch`).
* **A stream that arrives during a fetch in flight joins that fetch** and does not start a second one
  (same test, plus `cancelledWaiterDoesNotCancelSharedFetch`).
* **Cancelling a waiter does not cancel the shared fetch.** The work commits and the next caller
  reuses it (`cancelledWaiterDoesNotCancelSharedFetch`,
  `getAfterStreamCommitted_servesResidentValueWithoutRefetch`).
* **A fetch does not replace a later write.** If Store saves a write that the server accepted, such
  as an offline write, while an older fetch runs, it drops the answer of that fetch, because the
  answer can be older than the write (`olderAnswer_neverReplacesTheWrite`). A read or stream that
  still needs a fetched value then fetches again (`mustBeFreshGet_fetchesAgain`,
  `stream_fetchesAgain_whenTheKeyIsInvalidatedAfterTheWrite`). If a write overtakes that fetch too,
  `MustBeFresh` and `MaxAge` serve the written value, even if it is stale
  (`mustBeFreshGet_writesDuringTwoFetches_returnsTheLastWrite`,
  `streamThatWithholdsStaleValues_showsTheWritesAfterTwoDroppedAnswers`).

## Emission

See [the read contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md) for the complete semantics of result
kinds and origins.

* **Attribution reports the real origin.** A network commit is `Origin.FETCHER`
  (`preSubscribedCollectors_waitThroughQueuedAbsentThenDeliverWriterCurrentEcho`). An external
  durable change is `Origin.SOT` (`externalWriteReturned_whileGraceHasOldMemory_convergesMemoryThenSot`).
  An optimistic write is `Origin.OVERLAY` (`modifyingOverlay_stampsOverlayOrigin`). An `apply` echo
  from a write handle is attributed `Origin.SOT` with no additional fetch
  (`writeHandle_apply_emitsSotData_withoutFetch`).
* **A slow collector never blocks a fast one, or the engine**
  (`slowCollector_doesNotBlockFastCollector_orEngine_andIsBoundedPerCycle`).
* **Conflation is per result kind, and lifecycle signals are never dropped.** A newer value of the
  same kind supersedes an older queued one, but another kind never displaces a queued `Loading`,
  `Error`, or `Revalidated` (`slowCollector_getsLatestDataAndEveryLifecycleSignalBeforeCompletion`).
  Every collector eventually observes the latest row (`everyCollector_eventuallyObservesLatestRow`).
* **A `NotModified` response surfaces as exactly one `Revalidated(age)`** and clears staleness. It does not
  surface as a redundant `Data` frame (`conditionalRefetch_notModified_emitsOwnerRevalidatedAndClearsStaleness`).
  If the last value that the stream emitted differs from the confirmed one, for example because the source of
  truth reports the row of a save late, the stream emits `Data` with the confirmed value first
  (`ownNotModifiedAnswer_showsTheSavedValueFirst`). A `CachedOrFetch` or `StaleIfError` stream that shows
  no value also emits `Data` first. After a clear, it shows the value again
  (`streamsShowTheSameValueAgainAfterAClear`).
* **A stream reports the end of a fetch.** If the stream emitted `Data` with `refreshing = true` and
  another caller's fetch ends without a new value, for example because it failed, the stream emits the
  value again with `refreshing = false` (`otherCallersFetchWithoutANewValue_endsRefreshing`). If the
  stream's own fetch ends that way, it emits only `Error` or `Revalidated` (`ownFetch_isReportedOnce`).
  If the server answered that the value no longer exists, a stream without a pending write emits
  `Loading` instead of the value, also after its own fetch.
  A `MaxAge` or `MustBeFresh` stream that may no longer show the value emits `Loading` and fetches
  again.
* **A stream emits its value again after a reader error.** If the reader of the source of truth fails, an
  open stream emits `Error`. When the reader works again, the stream emits its current value, even if
  that value did not change (`unchangedValue_isEmittedAgain`). It does not do so if another result,
  such as a fetch error, came after the reader error
  (`fetchThatFailsDuringTheOutage_staysTheLastResult`).
* **A stream that starts after a clear starts absent or loading and never replays data from before the clear**
  (`clear_thenNewStreamEmitsLoadingNeverStaleReplay`,
  `clearNamespace_thenNewStreamEmitsLoadingNeverPreClearData`). A clear that races a fetch in flight
  cannot resurrect the discarded commit (`clearDuringInFlightFetch_commitDiscarded_noResurrection`).
* **Invalidation reaches live streams**, and survives a burst of 10,000 invalidations without losing the
  final staleness (`invalidate_activeStream_observesRefetchedData`,
  `invalidate_burstOf10k_convergesWithoutLosingFinalStaleness`).
* **A fetch that runs during an invalidation does not clear the stale mark.** One more fetch follows
  (`invalidateDuringInFlightFetch_isNotClearedByFetchSuccess`). See
  [Invalidate or clear](https://store.mattramotar.dev/docs/store6/invalidate-vs-clear#what-invalidate-does).

## Reader grace

Store keeps the source of truth reader open for a short time after the last collector leaves. A
collector that arrives within that time reuses the open reader. The length of the window is an
internal constant.

## What is *not* defaulted

* **A fetcher is required**, and installing a source of truth does not substitute for one.
  `store<K, V> { }` without `fetcher { }`, `fetcherOfResult { }`, or `fetcher(Fetcher)` throws
  `IllegalArgumentException` with a message that says so.
* **Telemetry is unset.** The engine makes no telemetry calls.
* **Overlay is unset.** With no overlay installed, nothing is projected onto reads.

***

*Every test named on this page lives under
[`core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/`](https://github.com/MobileNativeFoundation/Store/tree/store6/core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core).*
