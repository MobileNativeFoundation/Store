# Important defaults

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/important-defaults

Markdown: https\://store.mobilenativefoundation.org/llms/store6/important-defaults.md

Source kind: source-synced; source path: docs/store6/important-defaults.md

Source revision: 232eb2c08664f907276442957b58d531ebe25e90

A `store { fetcher { … } }` with no other configuration (see the [Quickstart](https://store.mobilenativefoundation.org/llms/store6/quickstart.md)) already makes many
decisions for you. This page names each of them. Each item ends with the conformance test that
guarantees it.

> **Info**
>
> **Zero configuration and explicit expert configuration are identical in behavior.** Setting
> the defaults by hand changes nothing observable. Both sides produce the same trace and the same
> fetch count (`zeroConfig_and_expertConfig_observeIdenticalDefaults`). The equivalence covers
> persistence, bookkeeper, freshness validator, and idle cap. It does not cover telemetry or
> overlay, which are unset on both sides.

## Freshness

See [Freshness policies](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md) for the complete policy contract for each call.

* **The default is `Freshness.CachedOrFetch`.** An absent key fetches. A resident fresh value is
  served without a second fetch (`defaultFreshness_isCachedOrFetch_zeroConfig`).
* **`MaxAge` within its bound serves the resident value without a second fetch**
  (`maxAgeWithinBoundServesResidentWithoutSecondFetch`).
* **`MustBeFresh` always fetches**, even against a fresh resident value
  (`mustBeFreshRefetchesFreshResident`).
* **`LocalOnly` never fetches.** It serves what is resident
  (`localOnlyResidentIgnoresInvalidationForGetAndStream`), and when nothing is resident it fails
  `Missing` without a `Loading` frame and without calling the fetcher
  (`localOnlyWithoutResidentReportsMissingWithoutLoadingOrFetcherCall`).
* **Every refresh has the stale while revalidate shape.** A stale value is served immediately and
  the refresh produces **exactly one** terminal outcome: one fresh `Data`, or one `Error` with the
  stale value already served, or one `Revalidated`. It never produces two
  (`ac1a_staleWhileRevalidate_successEmitsStaleThenExactlyOneFreshData`, and its `ac1b`/`ac1c`/`ac1d`
  siblings). A `get` on a stale resident value serves the stale value and refetches in the
  background (`getOnStaleResident_servesStaleThenRefetchesInBackground`).

## Retry

* **The engine does not retry your fetcher. With zero configuration, there are zero retries and zero backoff.** One
  demand cycle invokes the fetcher exactly once, and a failure schedules no background retry. That holds on
  the terminalizing `get` path and on a live `stream` collector that survives the failure. A later
  call is new demand and does not continue the failed one
  (`fetcherFailure_isNotRetried_zeroConfig`, which pins all three). If you want retries, put them
  in your fetcher, where you control the policy.
* **The source of truth reader subscription heals itself.** If the reader pipeline drops, the engine
  subscribes again after a fixed internal delay. You cannot configure this behavior. The delay is internal and not part
  of the contract.

## Cache and memory

See [Memory and lifecycle](https://store.mobilenativefoundation.org/llms/store6/concepts/memory-and-lifecycle.md) for guidance on eviction and
the store lifecycle.

* **By default, the source of truth and the bookkeeper are held in memory.** Nothing is written to disk
  until you install persistence.
* **Idle residency is capped at 128 keys.** Quiescent engines park in an idle set bounded by that
  cap, and the cap with zero configuration is the same as an explicit `maxIdleKeys(128)`
  (`defaultMaxIdleKeys_matchesExplicit128Cap`, `quiescentKeys_parkInIdle_boundedByMaxIdleKeys`).
* **Eviction touches only quiescent engines.** A key with an active collector or a fetch in flight
  is never evicted, and residency stays bounded under churn
  (`churn10kKeyCycles_neverEvictsHeldEngines_andResidencyStaysBounded`,
  `activeCollector_pinsEngine_acrossChurn`).
* **Eviction is semantically invisible.** Destroying and recreating an engine preserves each key's
  stale mark and the namespace watermarks, and still drives the refetch you would have gotten
  (`evictedEngine_recreation_semanticallyInvisible`).
* **Invalidation watermarks survive restart and eviction.** A namespace or global invalidation is
  observed by a key a fresh store has never seen
  (`invalidateNamespace_watermarkIsObservedForKeyUnseenByFreshStore`).
* **The memory cache never diverges from durable truth** (`memoryCache_neverDivergesFromDurableTruth`).

## Deduplication and single flight

* **N concurrent callers share one fetch.** 50 getters and 50 collectors demanding the same key
  produce exactly one fetch, and all 100 observe its outcome
  (`ac2_fiftyGettersAndFiftyCollectorsShareOneFetch`).
* **A stream that arrives during a fetch in flight joins that fetch** and does not start a second one
  (same test, plus `cancelledWaiterDoesNotCancelSharedFetch`).
* **Cancelling a waiter does not cancel the shared fetch.** The work commits and the next caller
  reuses it (`cancelledWaiterDoesNotCancelSharedFetch`,
  `getAfterStreamCommitted_servesResidentValueWithoutRefetch`).

## Emission

See [the read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md) for the complete semantics of result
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
* **A stream that starts after a clear starts absent or loading and never replays data from before the clear**
  (`clear_thenNewStreamEmitsLoadingNeverStaleReplay`,
  `clearNamespace_thenNewStreamEmitsLoadingNeverPreClearData`). A clear that races a fetch in flight
  cannot resurrect the discarded commit (`clearDuringInFlightFetch_commitDiscarded_noResurrection`).
* **Invalidation reaches live streams**, and survives a burst of 10,000 invalidations without losing the
  final staleness (`invalidate_activeStream_observesRefetchedData`,
  `invalidate_burstOf10k_convergesWithoutLosingFinalStaleness`).

## Reader grace

If you subscribe again within a short window after the last collector leaves, the existing pipeline resumes
and does not start over with a fresh `Loading` frame. The length of the window is an internal
constant.

## What is *not* defaulted

* **A fetcher is required**, and installing a source of truth does not substitute for one.
  `store<K, V> { }` without `fetcher { }`, `fetcherOfResult { }`, or `fetcher(Fetcher)` fails at
  build time with a message that says so.
* **Telemetry is unset**, and the engine takes a null fast path and does not pay for a sink that does nothing.
* **Overlay is unset.** With no overlay installed, nothing is projected onto reads.

***

*Every test named on this page lives under
[`core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/`](https://github.com/MobileNativeFoundation/Store/tree/store6/core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core).*
