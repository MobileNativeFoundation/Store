# Changelog

### Thank you to all our wonderful contributors and users

## [6.0.0-alpha05] (unreleased)

This release targets January 2027.

## [6.0.0-alpha04] (2026-12-31)

This release adds a Swift package for iOS and macOS apps, lets a server refuse a write for good, and
fetches again if an app calls `invalidate` while a fetch runs. It also fixes bugs in `store6-core`,
`store6-mutations`, and `store6-mutations-sqldelight`. It adds no Maven artifacts. To upgrade, change
the version of `store6-bom`, or of each Store 6 artifact, to `6.0.0-alpha04`. If you have an
exhaustive `when` over `MutationFailureKind`, a custom `MutationJournalStorage`, or a fetcher that
calls `invalidate`, read **Behavior** first.

The next alpha, `6.0.0-alpha05`, targets January 2027. [STABILITY.md](STABILITY.md#cadence)
describes the release cadence.

**New features**

* The [Swift package](store6-swift/README.md) `Store6` is for iOS 15 and macOS 12 or later, and for
  apps without Kotlin code. `Store` keeps a server's values on the device. `MutationStore` also
  accepts changes while the device is offline and sends them later. `StoreReader` shows a value in
  SwiftUI. An app adds the package with Swift Package Manager, by the URL of this repository and the
  exact version `6.0.0-alpha04`. Mac apps need Apple silicon. ([#835](https://github.com/MobileNativeFoundation/Store/issues/835))
* `MutationServer.push` can throw `MutationRejectedException` for a write that the server refuses for
  good, for example with HTTP 422. The store moves the write to `deadLetters()` with the new failure
  kind `MutationFailureKind.REJECTED`, and the write no longer blocks later writes in its namespace.
  Before, the store sent such a write again without a limit.

**Behavior**

* If you call `invalidate`, `invalidateNamespace`, or `invalidateAll` while a fetch of the key runs,
  the answer of that fetch no longer clears the stale mark. Open streams fetch once more after it, and
  without an open stream the next read does. More calls during one fetch still lead to one more fetch
  in total. Before, the store could keep a value that is older than the call.
  Don't call these functions in a fetcher. If the fetch succeeds, it still clears the stale mark that
  its own fetcher set for its own key. But open streams can fetch without a pause if the fetch fails,
  if the call runs in another coroutine scope, such as an application scope or `runBlocking`, or if the
  fetchers of two or more keys make each other's keys stale.
  Thanks to [arminazimi](https://github.com/arminazimi) for this fix.
  ([#900](https://github.com/MobileNativeFoundation/Store/issues/900))
* A stream that emitted a value with `refreshing = true` now always reports when that fetch ends. If
  the stream's own fetch fails or is answered "not modified", the stream emits `Error` or
  `Revalidated`, as before. If the server answered that the value no longer exists, a stream without
  a pending write emits `Loading`, as before. In the other cases without a new value, it emits the same
  value with `refreshing = false`. Before, it could emit nothing in these cases, for example if a fetch
  of another caller failed, was cancelled, or returned "not modified". A `MaxAge` or `MustBeFresh`
  stream whose value was invalidated or got too old in the meantime emits `Loading` and fetches again.
  ([#911](https://github.com/MobileNativeFoundation/Store/issues/911))
* Breaking: `MutationFailureKind` has a new value, `REJECTED`, so an exhaustive `when` over it needs a
  branch. An earlier version of Store can't use a journal that holds a write with this failure. Before
  an app goes back to an earlier version, it must discard those writes with `discardDeadLetter`.
* `MutationJournalStorageContractKit` has a new test,
  `causalLowerSuccessor_retiresWhileAnEarlierWriteHoldsThePrefix`. If your custom
  `MutationJournalStorage` requires the retirement prefix to advance when a write with a lower sequence
  replaces a tombstone, allow the prefix to stay the same.

**Bug fixes**

* A fetch that is running when the store saves an accepted write no longer replaces the written value.
  The store drops the answer of that fetch, and fetches again if a read or stream still needs a fetched
  value. This applies to offline writes that the server accepted, to `RealtimeMessage.Upsert`, and to
  direct calls of `StoreWriteHandle`.
  ([#893](https://github.com/MobileNativeFoundation/Store/issues/893))
* When a drain resumes a write that the server already accepted, it no longer replaces or deletes a
  newer value from a fetch that started after the server's answer arrived. After an app restart, this
  applies to values that the reopened store fetched. If the store can't tell whether a fetched value is
  newer, it saves the accepted value and marks the key stale.
  ([#839](https://github.com/MobileNativeFoundation/Store/issues/839))
* A write that the server redirects to a deleted key no longer blocks its namespace while an earlier
  write in any namespace is queued or is in `deadLetters()`. A journal that is already blocked recovers
  at the next `drain()`. ([#848](https://github.com/MobileNativeFoundation/Store/issues/848))
* If the server answers "not modified" to two or more callers of the same key at almost the same time,
  the callers no longer keep each other fetching without a pause.
  ([#918](https://github.com/MobileNativeFoundation/Store/issues/918))
* A stream no longer stays on `Loading` after another caller's fetch is answered "not modified". If a
  `CachedOrFetch` or `StaleIfError` stream shows no value when such an answer arrives, it emits `Data`
  before `Revalidated`. ([#929](https://github.com/MobileNativeFoundation/Store/issues/929))
* An open stream shows a saved value that the source of truth reports only after a fetch was answered
  "not modified". ([#884](https://github.com/MobileNativeFoundation/Store/issues/884))
* An open stream emits its value again when the reader of the source of truth works again after a
  failure, even if the value did not change. Before, `Error` stayed the last result.
  ([#874](https://github.com/MobileNativeFoundation/Store/issues/874))
* If a custom `Bookkeeper` throws in `recordSuccess`, an open stream no longer stops for good, and it
  shows the saved value in addition to the error.
  ([#871](https://github.com/MobileNativeFoundation/Store/issues/871),
  [#873](https://github.com/MobileNativeFoundation/Store/issues/873))
* If the bookkeeper can't record a successful fetch, an open stream no longer fetches without a pause
  after `invalidate`. The bookkeepers for SQLDelight and Room were affected too, for example when the
  database was busy. ([#872](https://github.com/MobileNativeFoundation/Store/issues/872))
* An open stream no longer misses queued writes after two saves of the same value that run close
  together, for example a fetch and an accepted write.
  ([#903](https://github.com/MobileNativeFoundation/Store/issues/903))
* A stream of a mutation store that is starting no longer misses a write that is queued for its key
  when a write for another key is queued right after it.
  ([#887](https://github.com/MobileNativeFoundation/Store/issues/887))

**Not in this release**

* Store 5 interop targets 6.0.0-alpha05.

**Known limitations**

* The known limitations in the release notes of
  [6.0.0-alpha01](https://github.com/MobileNativeFoundation/Store/releases/tag/v6.0.0-alpha01),
  [6.0.0-alpha02](https://github.com/MobileNativeFoundation/Store/releases/tag/v6.0.0-alpha02), and
  [6.0.0-alpha03](https://github.com/MobileNativeFoundation/Store/releases/tag/v6.0.0-alpha03) still
  apply, except those that the alpha03 notes list as fixed and these, which this release fixes: #848,
  #871, #872, #874, #884, and #893. The limitation about an accepted write that a drain saves again
  (#839) is fixed for a fetch that starts after the server's answer. The cases that remain are in
  [STABILITY.md](STABILITY.md#mutations).
* A `MaxAge` or `MustBeFresh` stream that gets a "not modified" answer before it has emitted a value can
  emit `Revalidated` without the value.
  ([#920](https://github.com/MobileNativeFoundation/Store/issues/920))
* In rare timings, a stream can still miss a saved value after a "not modified" answer.
  ([#921](https://github.com/MobileNativeFoundation/Store/issues/921))
* If an app calls `invalidate` on one key every few milliseconds while other callers keep fetching that
  key, a new stream can stay on `Loading` until the calls pause. The fix for #918 makes this more
  frequent for `CachedOrFetch` and `StaleIfError` streams.
* If the app stops after the store prepared a write and before it sent the write, and the server then
  redirects the key of that write, the write can block its namespace for good.
  Each `drain()` then throws and does not reach the other namespaces.
  ([#919](https://github.com/MobileNativeFoundation/Store/issues/919))
* If a row reads back from the source of truth different from the value that the store wrote, an open
  stream fetches without a pause.
  ([#948](https://github.com/MobileNativeFoundation/Store/issues/948))
* The Meeseeks drain scheduler does not work on JS. Use `InProcessDrainScheduler` from
  `store6-mutations-drain` there.
  ([#942](https://github.com/MobileNativeFoundation/Store/issues/942))

**Community issues**

* Closes [#541](https://github.com/MobileNativeFoundation/Store/issues/541). In Store 6, an open stream
  emits a value that the app writes through `StoreWriteHandle`, and a fetch that was already running
  does not replace it. The tests are `writeHandle_apply_emitsSotData_withoutFetch` in
  [StoreRuntimeTest](core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/StoreRuntimeTest.kt)
  and `olderAnswer_neverReplacesTheWrite` in
  [WriteDuringFetchConformanceTest](core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/WriteDuringFetchConformanceTest.kt). Store 5 is
  unchanged.

## [6.0.0-alpha03] (2026-12-26)

This release lets an app discard or requeue a write that can't be sent, saves an accepted write in
one transaction when the SQLDelight adapters share a driver, and refetches an open `MaxAge` stream
when its value gets too old. It also fixes bugs in `store6-core`, `store6-mutations`, and
`store6-sqldelight`. It adds no artifacts. To upgrade, change the version of `store6-bom`, or of
each Store 6 artifact, to `6.0.0-alpha03`. If you collect a stream with `Freshness.MaxAge` or have a
custom `MutationJournalStorage`, read **Behavior** first.

The next alpha, `6.0.0-alpha04`, targets January 2027. [STABILITY.md](STABILITY.md#cadence)
describes the release cadence.

**New features**

* `MutationStoreBuilder.dispatcher(...)` sets the dispatcher that runs a mutation store's fetches
  and other background work. The default is still `Dispatchers.Default`. `mutate` and `drain` run in
  the caller's coroutine, as before.
* `MutationStoreBuilder.parentScope(...)` closes a mutation store when the scope you pass is
  cancelled. Another store can then open its journal. Queued writes stay in the journal. The store
  does not take its dispatcher from that scope. Without a parent scope, a mutation store stays open
  until you call `close()`, as before.
* `MutationStore.discardDeadLetter(mutationId)` removes a write from `deadLetters()`, the list of
  writes that the store no longer sends, and from the journal.
  `MutationStore.requeueDeadLetter(mutationId)` replaces it with a new write at the end of the
  queue. `DeadLetter.acceptance` shows whether the server accepted the write. You can't requeue a
  write that the server accepted. If the store doesn't know whether the server accepted it,
  requeueing needs `allowDuplicate = true`.
* A mutation store now saves an accepted write, its metadata, and the journal's progress in one
  transaction when the SQLDelight source of truth, bookkeeper, and journal share one `SqlDriver`.
  Call `requireAtomicAcknowledgement()` on the builder to make other configurations fail when the
  store is built. To move an existing journal to the shared driver, first send its pending writes,
  because they stay in the old database.
* `StoreWriteHandle.commitAcknowledgement(...)` lets code that writes through the handle save a
  value, its metadata, and its own rows in one transaction. It needs `SqlDelightSourceOfTruth` and
  `SqlDelightBookkeeper` on one `SqlDriver`, and throws `IllegalStateException` otherwise.

**Behavior**

* An open `stream` with `Freshness.MaxAge` fetches again each time its value gets older than the
  bound. The stream emits `Loading`, which carries no value, and then emits the new value. If the
  server answers `NotModified`, the stream emits `Revalidated`, which confirms the old value but
  does not carry it, so keep the last value that you received. The stream fetches about once per
  bound while it is collected, and at most about once per second. If the fetch fails, the stream
  emits the error, holds back the old value until a fetch succeeds, and tries again after one more
  bound. While the fetch runs, and after a failed fetch until one succeeds, the stream also does not
  show optimistic updates of that value. Those writes stay queued.
  ([#830](https://github.com/MobileNativeFoundation/Store/issues/830))
* In `store6-paging-androidx`, a page loaded with `Freshness.MaxAge` that gets older than the bound
  invalidates its paging source, and the pager loads again. If that load fails, the pager reports
  the error and does not load again by itself.
* Breaking: `MutationJournalTransaction` has a new function, `removeParkedIntent`, that a custom
  journal storage must implement. It deletes a write in `deadLetters()` with all of its rows.
  `MutationIntentEvent` has a new subtype, `MutationDiscarded`, so an exhaustive `when` over
  `MutationEvent` or `MutationIntentEvent` needs a branch for it.
* `SqlDelightMutationJournalStorage` uses the same lock as the other SQLDelight adapters on its
  driver. A caller that blocks a thread with `runBlocking` on one store can now also block every
  other store that uses the same driver.
* `SqlDelightSourceOfTruth` now throws `IllegalStateException` when SQLDelight rolls back a
  transaction that the adapter opened. Before, `withTransaction`, `write`, and the delete calls
  could return normally with nothing saved. The `SqlDelightBookkeeper` functions `recordSuccess`,
  `recordFailure`, and `forget` now throw storage failures when you call them inside
  `withTransaction`. Outside it, they still hide them.
* The libraries are built with Kotlin 2.3.21 and depend on `kotlin-stdlib` 2.3.21.
* The Android artifact of `store6-mutations-drain-meeseeks` now contains Java 11 bytecode, as
  [platforms.md](docs/store6/platforms.md) states. In alpha02 it contained Java 17 bytecode.

**Bug fixes**

The entries that name an overlay apply to every `MutationStore`, and to every other store that you
build with `overlay(...)`.

* A fetch that starts while `clearNamespace` or `clearAll` runs no longer writes its value after the
  clear. A `get` that waits for that fetch fails with `StoreError.Missing`, and a stream fetches
  again. ([#828](https://github.com/MobileNativeFoundation/Store/issues/828))
* A `get` that starts after a clear returned no longer fails with `StoreError.Missing` because a
  fetch from before the clear is still running. It waits for that fetch to end and then fetches
  again, also when that fetch ends with a `CancellationException`.
  ([#853](https://github.com/MobileNativeFoundation/Store/issues/853))
* A `get` with `Freshness.MaxAge` can start while another fetch saves its value. If the value is
  older than the bound when the save ends, `get` now fetches again and does not return it. It also
  no longer fetches without end when the server answers `NotModified` and each save takes longer
  than the bound. ([#829](https://github.com/MobileNativeFoundation/Store/issues/829))
* A `stream` with `Freshness.MaxAge` no longer fetches without end or stays on `Loading` when saving
  the fetched value takes longer than the bound. It emits the value and accepts it for one more
  bound after the save. ([#854](https://github.com/MobileNativeFoundation/Store/issues/854))
* A `MustBeFresh` stream no longer ends with `StoreError.Missing` when `clear`, `clearNamespace`, or
  `clearAll` runs during its first fetch. It fetches again and stays open.
  ([#842](https://github.com/MobileNativeFoundation/Store/issues/842))
* If the first fetch of a `MustBeFresh` stream fails and `Bookkeeper.status()` also throws, the
  stream now ends with the error of that fetch. Before, it could fetch again and stay open. A stream
  also no longer throws an internal exception when a status read fails while the collector handles a
  result. ([#843](https://github.com/MobileNativeFoundation/Store/issues/843))
* A stream of a store with an overlay no longer ends on `Loading` when a `FreshnessValidator` skips
  the fetch for a key that has no value. It emits `Error` with `StoreError.Missing`, as a plain
  store does. If the fetch failed and an optimistic create is then withdrawn, the stream emits the
  fetch error again. ([#844](https://github.com/MobileNativeFoundation/Store/issues/844))
* Streams of a store with an overlay no longer stop showing changes for a key after a failed write
  to the source of truth. This happened when the reader of the source of truth delivered the current
  row again, unchanged, while that write was running.
  ([#879](https://github.com/MobileNativeFoundation/Store/issues/879))
* Streams of a store with an overlay no longer loop without end after another caller gets a "not
  modified" answer and a later fetch fails. They also no longer miss a value that their own fetch
  saved when another caller gets such an answer just after the save.
  ([#880](https://github.com/MobileNativeFoundation/Store/issues/880),
  [#870](https://github.com/MobileNativeFoundation/Store/issues/870))
* If the reader of the source of truth throws while a write of the same key is running, the store
  now restarts the reader, and open streams of that key show later changes. If the reader still
  fails when the write ends, the streams also emit the error. Before, the exception could reach the
  uncaught exception handler, and those streams got neither that error nor any later row.
  ([#895](https://github.com/MobileNativeFoundation/Store/issues/895))
* Closing a mutation store now ends its active `stream` collectors with a `CancellationException`,
  as closing a plain store does. Before, they stayed active without results until something else
  cancelled them. ([#837](https://github.com/MobileNativeFoundation/Store/issues/837))
* A mutation store's `stream` now ends with the `CancellationException` that its fetcher throws, for
  example from `withTimeout`, as on a plain store. Before, the stream stayed open without results.
* A write that meets a conflict no longer blocks its namespace when the value codec can't copy the
  server's current value. With no merge policy, the server wins. With one, the write moves to
  `deadLetters()` with the kind `CODEC`. In both cases, later writes for the same key move to
  `deadLetters()` while the codec can't copy that value.
  ([#836](https://github.com/MobileNativeFoundation/Store/issues/836))
* With a merge policy, when `clear`, `clearNamespace`, or `clearAll` runs while a mutation store
  refreshes a conflicted write, the store reads the server value again. Before, `merge` could
  receive `Absent` although the server still had the value. In one drain, the store reads at most
  three times for each conflicted write. If a clear overlaps each of those reads, the refresh fails
  and the write stays queued. ([#855](https://github.com/MobileNativeFoundation/Store/issues/855))
* `MutationStore.drain` no longer runs without end after `clear`, `clearNamespace`, or `clearAll`
  deleted a value but failed to delete its bookkeeping record.
  ([#857](https://github.com/MobileNativeFoundation/Store/issues/857))
* If the app restarts after a mutation store saved an accepted write and recorded the save in the
  journal, but before a drain finished that write, `stream` now shows the value in the source of
  truth. Before, it showed the optimistic value of that write until the next `drain()`. If the
  server redirected the write to another key, the old key still shows the optimistic value until the
  next `drain()`.

**Not in this release**

* The Swift package (`store6-swift`) is not distributed in alpha03. See
  [STABILITY.md](STABILITY.md).
* `store5-interop` targets 6.0.0 and is not in alpha03.

**Known limitations**

* The known limitations in the [6.0.0-alpha01 release
  notes](https://github.com/MobileNativeFoundation/Store/releases/tag/v6.0.0-alpha01) and the
  [6.0.0-alpha02 release
  notes](https://github.com/MobileNativeFoundation/Store/releases/tag/v6.0.0-alpha02) still apply,
  except these, which this release fixes:
  * From alpha01: a `MaxAge` request that joins a fetch with an older value, a read that starts
    while `clearNamespace` or `clearAll` runs, and an open `stream(MaxAge)` that doesn't refetch.
  * From alpha02: a conflicted write that the codec can't copy (#836), a stream that stays open
    after its mutation store closes (#837), and a stream that ends on `Loading` when a
    `FreshnessValidator` skips the fetch (#844).
* The alpha02 limitation about `withTransaction`
  ([#838](https://github.com/MobileNativeFoundation/Store/issues/838)) is fixed only in part. The
  call now throws after a rollback. SQLDelight does not always roll back: if your code catches the
  failure of a nested transaction and a later nested transaction succeeds, SQLDelight commits, and
  the rows that the failed one wrote are saved too. A transaction that your code opened with
  SQLDelight can still roll back and return normally. Don't catch the failure of a nested
  transaction.
* The alpha02 limitation about an accepted write that a drain saves again
  ([#839](https://github.com/MobileNativeFoundation/Store/issues/839)) is narrower when the
  SQLDelight adapters share one driver. It then occurs only if one of these happens before the
  transaction commits: the app stops, the drain is cancelled, or the transaction fails.
* If the server accepts a queued write while an open `stream(MaxAge)` refetches, and that refetch
  then fails, the stream shows the accepted value and then the error. After that, it does not show
  the value again until a fetch succeeds.
* A `stream(MaxAge)` waits with a coroutine delay, which does not count time while a device sleeps.
  After a sleep, the stream can show a value older than its bound until the rest of the wait has
  passed.
* If the server redirects a write to another key while an earlier write in the same namespace is
  still queued or is in `deadLetters()`, the store can stop sending writes in that namespace. If the
  earlier write is in `deadLetters()`, call `requeueDeadLetter` to send it again or
  `discardDeadLetter` to drop it. See
  [#848](https://github.com/MobileNativeFoundation/Store/issues/848).
* After `invalidate`, an open stream fetches again without a pause for as long as the bookkeeper's
  `recordSuccess` throws. See [#872](https://github.com/MobileNativeFoundation/Store/issues/872).
* An open stream can still miss a value if the source of truth reports the saved row late, and
  another caller gets a "not modified" answer between the save and the report. The stream then keeps
  the old value. See [#884](https://github.com/MobileNativeFoundation/Store/issues/884).
* If a fetch reads the server before a queued write and finishes after the server accepts that
  write, the store can show the value from before the write. The server keeps the new value, and the
  next fetch corrects the store. See
  [#893](https://github.com/MobileNativeFoundation/Store/issues/893).
* If `clear` runs while a fetched value is being saved and the bookkeeper's `recordSuccess` then
  fails, an open stream can stop. It stays on `Error`, and `invalidate` no longer makes it fetch.
  See [#871](https://github.com/MobileNativeFoundation/Store/issues/871).
* If the reader of the source of truth fails and then works again with the same value, an open
  stream does not emit the value again, so its last result is still the error. See
  [#874](https://github.com/MobileNativeFoundation/Store/issues/874).

**Community issues**

* Closes [#678](https://github.com/MobileNativeFoundation/Store/issues/678). In Store 6, a
  conflicted write follows the merge policy that you set in the `conflicts { }` block. The policy
  can keep the server's value or send the write again. With no policy, the server's value wins. An
  app can also cancel a write that is in `deadLetters()`. The tests are
  `serverWinsSkipsEffectsAndRetiresWithoutAnotherPush` and
  `retryPersistsGenerationPlusOneAndNewIdempotencyKeyBeforePush` in
  [MutationConflictTest](mutations/src/commonTest/kotlin/org/mobilenativefoundation/store6/mutations/MutationConflictTest.kt),
  and `discard_removesTheWriteAndReleasesTheRetirementPrefix` in
  [MutationDeadLetterActionsTest](mutations/src/commonTest/kotlin/org/mobilenativefoundation/store6/mutations/MutationDeadLetterActionsTest.kt).
  Store 5 is unchanged.

## [6.0.0-alpha02] (2026-12-24)

This release adds four artifacts, for devtools and for draining queued writes. It adds builder
options for a store's dispatcher and parent scope. It also fixes bugs in `store6-core`,
`store6-mutations`, `store6-room`, and `store6-paging-androidx`. To upgrade, change the version of
`store6-bom`, or of each Store 6 artifact, to `6.0.0-alpha02`. If you set `journalStorage` on a
mutation store or use `RoomSourceOfTruth`, read **Behavior** first.

The next alpha, `6.0.0-alpha03`, targets December 2026. [STABILITY.md](STABILITY.md#cadence)
describes the release cadence.

**New features**

* `store6-devtools` is on Maven Central. `StoreTelemetryLogger` logs Store events,
  `StoreDevtoolsMonitor` keeps an observable summary of each key in memory, and `storeTelemetryOf`
  combines several telemetry sinks into one. The artifact is experimental. See the
  [devtools README](devtools/README.md).
* `store6-devtools-inspector` is on Maven Central. It shows the keys, timeline, and events of a
  `StoreDevtoolsMonitor` in a Compose Multiplatform UI inside your app. The artifact is
  experimental. See the [devtools-inspector README](devtools-inspector/README.md).
* `store6-mutations-drain` is on Maven Central. Register a store and launch `watch`, and the
  coordinator runs a drain pass when a new write arrives or when a scheduler activates it.
  `InProcessDrainScheduler` schedules passes while the process is alive. The artifact is
  experimental. See the [mutations-drain README](mutations-drain/README.md).
* `store6-mutations-drain` has two optional iOS helpers. `watchForegroundReconnects()` runs a drain
  pass for each registered store when the network returns while the app is in the foreground.
  `backgroundTaskPassProtection()` holds a background task for each pass that starts in the
  foreground, so the pass can continue when the app moves to the background. iOS limits that time.
* `store6-mutations-drain-meeseeks` is on Maven Central. It schedules drain passes through
  [Meeseeks](https://github.com/matt-ramotar/meeseeks), which uses WorkManager on Android and
  BGTaskScheduler on iOS. It also has JVM and JS targets. Scheduling on JS is not verified. The
  artifact is experimental. See the
  [mutations-drain-meeseeks README](mutations-drain-meeseeks/README.md).
* `store6-bom` also pins `store6-devtools`, `store6-devtools-inspector`, `store6-mutations-drain`,
  and `store6-mutations-drain-meeseeks`, for a total of 19 libraries.
* `StoreBuilder.dispatcher(...)` sets the dispatcher that runs a store's fetches and other background
  work. The default is still `Dispatchers.Default`. In a test, pass a dispatcher that shares the
  `runTest` scheduler to run fetches in virtual time.
* `StoreBuilder.parentScope(...)` closes a store when the scope you pass is cancelled. The store does
  not take its dispatcher from that scope. Without a parent scope, a store stays open until you call
  `close()`, as before. `mutationStore` doesn't have `dispatcher` or `parentScope`.
* `MutationStore.drain(overrideBackoff = true)` also attempts writes whose retry backoff is still
  open. `drain()` still skips those writes.

**Behavior**

* `SqlDelightMutationJournalStorage` runs journal transactions on `Dispatchers.IO` on JVM, Android,
  and native targets. In alpha01, transactions ran on the caller's thread, so a `mutate` or `drain`
  call from the main thread did disk I/O on that thread. The constructor still creates or validates
  the journal tables on the calling thread, so construct the storage off the main thread.
* To run journal transactions on a different dispatcher, pass `transactionDispatcher` to the
  `SqlDelightMutationJournalStorage` constructor. If other code uses the same driver, pass the
  single thread dispatcher that runs all of that code. Otherwise a journal transaction can overlap
  a transaction in that code and roll back with it. The new parameter has a default value.
  Recompile code that calls the constructor.
* With `SqlDelightMutationJournalStorage`, `mutate` and `drain` now suspend while journal SQL runs.
  Don't call them inside `runBlocking` on the main thread. That call can deadlock with another
  pending call on the same store. The first call on a store also reads the journal. Until that
  read finishes, this applies to `get`, `stream`, and `pending` too.
* Two open mutation stores can no longer use the same journal with the same client ID. The second
  store fails with `IllegalStateException` on its first read or write. In alpha01, `drain()` on one
  store could move the other store's writes to dead letters, and those writes never reached the
  server. Stores that don't set `clientId` share the ID in the journal, so give each store its own
  journal. A different `clientId` for each store is safe only in the case that `STABILITY.md`
  describes. A store with a new journal or a new `clientId` does not send writes that are already
  queued. To send those first, open one store at a time on the old journal and call `drain(key)` for
  each of that store's own keys. Close it when `pending(key)` is empty for each of them. Until every
  store has done this, don't set a new `clientId` on the old journal, and don't call `drain()`
  there, because it moves the other stores' writes to dead letters.
* If your app replaces a store that uses `journalStorage`, close the old store before you use the new
  one. Store detects a second open store only in the same process. `STABILITY.md` lists the other
  cases that it misses.
* After `close()`, a `MutationStore` that sets `journalStorage` starts no more journal transactions.
  A `mutate` or `drain` call that is in progress at that time can throw `IllegalStateException`. If
  the server accepts a write after the store closes, the next store on that journal sends the write
  again with the same idempotency key.
* `RoomSourceOfTruth` collects the flow from `rowReader` again when a query result differs from the
  last emitted value, which costs a second query. Every collection of that flow must first emit the
  current row.

**Bug fixes**

* `RoomSourceOfTruth` readers in `store6-room` no longer emit a deleted or replaced value when a
  query result arrives after a later write or delete.
* `RoomSourceOfTruth` readers no longer miss a database change made outside the adapter
  when it arrives while a write or delete for the same key is in progress.
* `MutationStore.drain()` now continues with other namespaces when it can't refresh a write that is
  in conflict. In alpha01, the exception ended the pass before it reached the remaining keys. The
  write stays pending for a later pass, and the store emits `MutationFailed` with the kind
  `TRANSPORT`. `drain(key)` still throws the exception.
* `MutationStore.drain()` now continues with the remaining keys when it can't read the current value
  of a key from the source of truth. In alpha01, the exception ended the pass, so a key that always
  failed to read kept later keys from being sent. The write stays pending for a later pass, and the
  store emits `MutationFailed` with the kind `PERSISTENCE`. `drain(key)` still throws the exception.
* A `MutationKeyResolver` can now call `drain` on the same store. In alpha01, that call could
  deadlock when a drain pass invoked the resolver. That call can invoke the resolver again, so a
  resolver that calls `drain` every time can recurse without end.
* A `MustBeFresh` stream no longer stays open after it emits `Error` because its first fetch failed
  or returned `FetcherResult.Deleted`. In alpha01, this happened at random when the fetch finished
  while the stream was starting. After a failure, the stream could also fetch again.
* A `MustBeFresh` stream of a store with an overlay, such as a `MutationStore`, no longer throws
  `ClosedSendChannelException` at random when a pending write changes just after the first fetch
  fails or returns `FetcherResult.Deleted`.
* `drain()` and `drain(key)` no longer throw `Namespace authority owner N has no current attempt` at
  random when another `drain` call runs on the same store. No write was lost when they did.
* If the value codec can't encode the value that the server acknowledged, the write now moves to
  `deadLetters()` with the kind `CODEC` and the detail `ack-value-encode`, and the drain continues.
  The server accepted a write with that detail, so don't submit it again. The store still shows the
  value from before the write. Read the key with `Freshness.MustBeFresh` to get the server's value.
  In alpha01, `drain()` threw the codec's exception, did not send the remaining keys, and sent the
  same write again on every call.
* `drain()` no longer throws when it can't finish an acknowledged write that a concurrent
  `drain(key)` call then completes. The exception ended the pass before it reached the remaining
  namespaces.
* If the store can't decode a value that the server acknowledged, the failure kind is now `CODEC`.
  In alpha01, the kind was `ADOPTION` unless the store found the problem while it loaded the journal.
* If the value codec can't decode a queued write's stored value, or the confirmed value that the
  store saved with the write, the write now moves to `deadLetters()` with the kind `CODEC`, and the
  drain continues. In alpha01, `drain()` threw the codec's exception and did not send the remaining
  keys, unless the store found the problem while it loaded the journal or copied the values for a
  `precondition` selector.
* `MutationStore.drain()` now continues with other namespaces when the value codec rejects a value
  that a conflict merge returns. The write still stays in the queue, and the store emits
  `MutationFailed` with the kind `CODEC`. `drain(key)` still throws the exception.
* A stream that shows an optimistic create now keeps showing it when a fetch or a source of truth
  read fails, or when the fetcher returns `FetcherResult.Deleted`. The stream emits `Error` and then
  the `OVERLAY` value again. In alpha01, the last result was `Error` or `Loading` while the create
  was still queued. A refetch no longer replaces the value with `Loading`. A `MustBeFresh` stream
  whose first fetch fails or returns `FetcherResult.Deleted` still ends with `Error`. Code that
  starts a refetch on every `Data` can loop when the refetch fails.
* A `LocalOnly` stream of a `MutationStore` now emits `Error` with `StoreError.Missing` when the key
  has no confirmed value and no optimistic value, as a plain store does. In alpha01, the last result
  was `Loading`, also after `clear` or after the server confirmed a delete. A pending delete of a
  confirmed value still appears as `Loading`.
* If a paging source from `store6-paging-androidx` uses `LocalOnly` with a `MutationStore`, loading a
  page that has no confirmed value and no optimistic value now returns `LoadResult.Error`. In
  alpha01, that load never returned. Loading a page with a pending delete of a confirmed value still
  does not return.
* If a `FreshnessValidator` skips the fetch for a key that has no value, a stream of a store without
  an overlay now emits `Error` with `StoreError.Missing` again after `clear`. In alpha01, the last
  result was `Loading`.
* When the server moves an optimistic create to another key, a stream no longer emits the old key's
  `Loading` at random between the optimistic value and the confirmed value.
* A paging source from `store6-paging-androidx` no longer refetches without end when a page has only
  an optimistic value and the fetcher returns `FetcherResult.Deleted`.

**Not in this release**

* The Swift package (`store6-swift`) is not distributed in alpha02. See [STABILITY.md](STABILITY.md).
* `store5-interop` targets 6.0.0 and is not in alpha02.

**Known limitations**

* The known limitations in the
  [6.0.0-alpha01 release notes](https://github.com/MobileNativeFoundation/Store/releases/tag/v6.0.0-alpha01)
  still apply.
* If a fetcher throws a `CancellationException`, every `get` and `stream` that waits for that fetch
  throws it too, and the stream emits no `Error` first. `withTimeout` throws one when it times out.
  Inside the fetcher, catch `TimeoutCancellationException` and throw a different exception, so that
  callers receive a fetch error. See
  [Time out a fetch](docs/store6/important-defaults.md#time-out-a-fetch).
* If a drain pass that `watchForegroundReconnects()` started fails while the network stays
  available, the helper doesn't repeat the pass. The next network return, the next time the app
  enters the foreground, or a later activation starts another one.
* `store6-mutations-drain-meeseeks` adds rows to the Meeseeks database for drain activations, and
  Meeseeks keeps the row of every finished or cancelled task. The database grows over the life of
  an installation. See [#831](https://github.com/MobileNativeFoundation/Store/issues/831).
* If the value codec can't encode the server's current value, or can't decode the result, a write
  that meets a conflict stays queued, with or without a merge policy. The store then sends no other
  write in that namespace. Use a codec that can encode every value the server returns and decode the
  result. See [#836](https://github.com/MobileNativeFoundation/Store/issues/836).
* If you set `drainOnEnqueue = false`, a drain pass that is finishing can cancel the drain that a new
  write scheduled. The write stays queued until another pass starts. See
  [#832](https://github.com/MobileNativeFoundation/Store/issues/832).
* Closing a mutation store doesn't end a stream that is being collected. The collector gets no new
  results and stays active until you cancel it. When you close a mutation store, also cancel the
  coroutines that collect its streams. See
  [#837](https://github.com/MobileNativeFoundation/Store/issues/837).
* On a store with an overlay, such as a `MutationStore`, the last result of a stream can be
  `Loading` when the key has no value and a custom `FreshnessValidator` skips the fetch. The stream
  can emit `Error` with `StoreError.Missing` and then `Loading`, although no fetch is running. A
  `LocalOnly` stream isn't affected. See
  [#844](https://github.com/MobileNativeFoundation/Store/issues/844).
* After the server accepts a write, a drain saves the accepted value and then updates the journal.
  If one of these steps fails, or the drain is cancelled or the app stops before both finish, the
  next drain saves the accepted value again. It can replace a newer value that was fetched in
  between, or delete that value if the server accepted a delete. The store can record the older value
  as fresh, so a read with the default `Freshness.CachedOrFetch` doesn't fetch the key again. After
  that drain, read the key with `Freshness.MustBeFresh` to get the server's value. See
  [#839](https://github.com/MobileNativeFoundation/Store/issues/839).
* `SqlDelightSourceOfTruth.withTransaction` can return normally after its transaction rolled back, so
  the rows that the block wrote are not saved. This can happen when the block catches the failure of
  a nested transaction, or when `recordSuccess`, `recordFailure`, or `forget` of a
  `SqlDelightBookkeeper` meets a storage error in the block, because these functions hide the error.
  If a later nested transaction succeeds, the transaction commits instead, and rows that the failed
  one wrote are saved too. `write`, `delete`, `deleteNamespace`, and `deleteAll` can also return
  normally after a rollback when a callback that you supply catches the failure of a nested
  transaction. Don't catch that failure in the block or in a callback. See
  [#838](https://github.com/MobileNativeFoundation/Store/issues/838).

**Community issues**

* Closes [#638](https://github.com/MobileNativeFoundation/Store/issues/638). `StoreTelemetryLogger`
  writes one structured line for each fetch start, fetch success, fetch failure, serve,
  invalidation, and clear: `formatsEveryEventKindWithMonotonicSequenceAndExactFieldOrder` in
  [StoreTelemetryLoggerTest](devtools/src/commonTest/kotlin/org/mobilenativefoundation/store6/devtools/StoreTelemetryLoggerTest.kt).
  To turn it on, add `telemetry(StoreTelemetryLogger())` to the Store builder.
* Closes [#731](https://github.com/MobileNativeFoundation/Store/issues/731). In Store 6, a
  stream whose last result is `Data` emits `Loading` after `clear` or `clearAll`, unless a queued
  write still gives the key a value. It also fetches again, unless it uses `Freshness.LocalOnly` or
  its `FreshnessValidator` skips the fetch. If that fetch finishes at once, the stream can emit the
  new `Data` without `Loading`. The tests are
  `clear_activeStream_emitsLoadingThenRefetchedData` and
  `clearAll_activeStream_emitsLoadingThenRefetchedData` in
  [StoreInvalidationConformanceTest](core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/StoreInvalidationConformanceTest.kt).
  6.0.0-alpha01 behaves the same way for a key with no queued write. Store 5 is unchanged.

## [6.0.0-alpha01] (2026-12-21)

This is the first Store 6 alpha. Store 6 is the next major line. It is a Kotlin Multiplatform
library for reading and writing data that lives in more than one place, such as a network, a local
database, and memory. [STABILITY.md](./STABILITY.md) states the stability policy and the tier of
each artifact.

The next alpha, `6.0.0-alpha02`, targets January 2027. That is one month after this release, per
the monthly cadence in [STABILITY.md](STABILITY.md#cadence).

**Installation**

Store 6 artifacts are published to Maven Central in the `org.mobilenativefoundation.store` group.
Every artifact id starts with `store6-`:

```kotlin
dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
    implementation("org.mobilenativefoundation.store:store6-core")
}
```

`store6-bom` pins the 15 libraries in the alpha roster below to `6.0.0-alpha01`. In a Kotlin
Multiplatform build, declare the dependencies in `commonMain.dependencies` and wrap the BOM
coordinate in `project.dependencies.platform(...)`. If you don't use the BOM, state the version on
each artifact, for example `org.mobilenativefoundation.store:store6-core:6.0.0-alpha01`. Store 5
artifacts keep their existing ids, and you can use them in the same build.

**New features**

* The alpha roster has 15 libraries plus `store6-bom` for version alignment. `store6-core` is on
  the stable track. These libraries are experimental: `store6-testing`, `store6-mutations`,
  `store6-mutations-sqldelight`, `store6-mutations-testing`, `store6-mutations-conflicts`,
  `store6-sqldelight`, `store6-room`, `store6-compose`, `store6-graphql`, `store6-realtime`,
  `store6-file`, `store6-ktor`, `store6-opentelemetry`, and `store6-paging-androidx`.
* The constructor of `KtorExchange` is public, so you can unit test a `KtorErrorMapper` without
  driving a fetch.
* The build generates the OpenTelemetry instrumentation scope version from the build version, so
  the scope reports the version that was published.
* With durable journal storage, recovery from a committed `ACKED` receipt resumes source adoption,
  effects, and retirement without another push. A crash before that receipt commits can resend
  the same generation. Endpoints must treat a repeated idempotency key as the same request. The
  default journal is in memory and does not survive process death.
* A conformance suite under `core/src/commonTest` names each behavior of the default
  configuration as a readable test. It covers single flight, freshness policy, overlay
  projection, invalidation, and engine eviction.

**Not in this release**

* The Swift package (`store6-swift`) is not distributed in alpha01. Its Swift facade and local
  XCFramework workflow are still prerelease. See [STABILITY.md](STABILITY.md).
* `store5-interop` targets 6.0.0 and is not in alpha01.
* `store6-devtools`, `store6-devtools-inspector`, `store6-mutations-drain`, and
  `store6-mutations-drain-meeseeks` target alpha02. [STABILITY.md](STABILITY.md) lists the status
  of each artifact.

**Changes for `6.0.0-SNAPSHOT` users**

These changes affect builds that depended on `6.0.0-SNAPSHOT` before this release.

* Artifact ids now start with `store6-`, for example
  `org.mobilenativefoundation.store:store6-core`. Snapshot builds published before this change used
  ids without the prefix, such as `core`, `paging-androidx`, and `room`. Those ids receive no more
  snapshots, so update your dependencies to the `store6-` ids. Gradle project paths and the
  `org.mobilenativefoundation.store6.*` packages are unchanged.
* Each mutation journal has its own client ID. Snapshot builds sent every push under the shared
  `client-0`, so two installations sent the same idempotency keys. A server that honors the
  idempotency contract could drop the writes of one installation as duplicates. A store now
  adopts the single client row in its journal storage. If there is no client row, the store
  generates a random UUID and persists its client row. `MutationStoreBuilder.clientId` sets the
  ID explicitly, and you must set it when the storage holds rows for more than one ID. A journal
  that already holds a `client-0` row keeps using `client-0` so that its pending work still
  drains. That journal shares the ID with other upgraded installations until the app resets the
  journal, or until the app drains it and sets a `clientId` for each installation. Once an
  installation sets `clientId`, the app must keep it set. `MutationJournalTransaction` gains
  `clients()`, which custom journal storages must implement.
* A `get` or a new collector that arrives while a successful fetch is still writing its value and
  bookkeeping now joins that fetch. Snapshot builds could launch a second, redundant fetch in that
  window, and in `store6-paging-androidx` the failure of that fetch could become the refresh
  result. If a `clear` or `invalidate` runs during the same window, later demand starts a new fetch
  and does not join the committing one. A request with `Freshness.MustBeFresh` never joins a
  committing fetch, because readers can already see its value. It starts a new fetch.
* The default paging refresh key is the previous key of the page closest to the anchor. A source
  that only pages forward restarts from the initial page. Snapshot builds resumed at the next
  page, which skipped the anchored content.

**Behavior**

* When the caller is cancelled, admitted SQLDelight mutations and their reader notifications
  settle before the call returns. Explicit failures before commit still roll back.
* Value codec failures during initial mutation preparation and precondition copies park the
  mutation without counting a push attempt. Completed execution caches are released after safe
  retirement.
* Closing a Store cancels suspended `Store.get` work.
* Store reports bookkeeping read failures through its typed persistence errors. Freshness stays
  conservative until revalidation succeeds. SQLDelight and Room status reads keep storage failures
  and don't treat them as fresh metadata.
* Admitted Room bookkeeping transactions settle when the caller is cancelled.
* Acknowledgement content and metadata are bound to the same writer. Invalidations after the first
  push are kept. Freshness stays conservative when earlier evidence is unavailable.
* An acknowledged optimistic prefix is excluded only after source adoption is proven. Queued
  suffixes and durable recovery records stay available.
* A committed fetch stays behind its causal source reader observation when a suspended absence
  replan resumes during the bookkeeping tail.
* A captured writer keeps its source origin when a later writer changes reader resolution.
* `store6-graphql` rejects GraphQL floats that are not finite, normalizes signed zero, and keeps
  integer and float canonical identities distinct. See the
  [persisted key migration note](graphql/README.md#persisted-numeric-keys).
* When a joined fetch fails after a concurrent write already committed a fresher value,
  `Store.get` serves the resident value and not the failure.
* Invalidation telemetry and key events fire only for invalidations that signal. An invalidation
  that is superseded before it signals emits neither.
* When a mutation `stales` function throws, the intent parks durably with a dead letter row. It
  does not block the queue of its key.
* When an acknowledgement names a canonical key in another namespace, the alias rejection is
  terminal. The accepted generation is never pushed again after parking.
* Codec blocks after acknowledgement are visible through the event stream. The execution stays
  `ACKED` and is not pushed again.
* Nested writes across different Room databases fail fast at admission with an exception that
  names both databases. Nesting in opposite orders could otherwise invert stripe acquisition and
  deadlock writers on both databases.
* Adapter bookkeepers propagate `OutOfMemoryError` and other VM failures and don't treat those
  failures as stale.
* The default journal storage, which is in memory, truncates UTF-8 in a single pass.
* The default mapping of the Ktor kit refuses `204 No Content` and `205 Reset Content`. Neither
  status carries a representation, so an empty body never replaces a resident value. Handle those
  statuses in a `KtorErrorMapper`.
* The Ktor kit refuses a `KtorOutcome.NotModified` that a mapper returns for an exchange that sent
  no validator. An unconditional request can't refresh freshness.
* The Ktor kit refuses a `304 Not Modified` whose request carried a validator header that the kit
  did not set. The kit can't tell which validator the server compared, so it fails closed and
  doesn't trust the response.
* `store6-file` rejects a namespace or canonical id that holds an unpaired surrogate before any
  file or mirror change. UTF-8 encoding replaces an unpaired surrogate with U+FFFD, so distinct
  malformed keys would otherwise map to one name on disk.

**Known limitations**

* The default source of truth and bookkeeper keep data in memory. They retain one entry for each
  distinct key for the lifetime of the store, and `maxIdleKeys` doesn't bound them. Install
  persistent implementations when key cardinality can grow without limit. Bounded defaults are
  tracked for the beta line.
* A request with a `Freshness.MaxAge` bound can join a committing fetch even when the committed
  value is already older than that bound. This happens only when the commit takes longer than the
  bound.
* A `clearNamespace` or `clearAll` call can race demand that starts during the sweep. That demand
  can commit into the cleared namespace after the call returns. A fix is tracked for beta01.
* When a `stream(MaxAge)` collection starts against fresh data and stays open, nothing replans
  when the value ages past the window. The replan waits until another event touches the key. If
  this matters, drive refreshes from your own timer.
* The `refreshing` bit of an overlay frame can lag one projection cycle behind a fetch that started
  after the identical overlay value became visible. It corrects itself on the next distinct frame.
* Room echo publication applies backpressure to writers behind a stopped collector. It doesn't drop
  the mutation, so one wedged collector freezes writes to its database. The adapter documents this
  tradeoff.

**Community issues**

* Closes [#402](https://github.com/MobileNativeFoundation/Store/issues/402). `Freshness.MustBeFresh`
  refetches even when the resident value is fresh: `mustBeFreshRefetchesFreshResident` in
  [FreshnessPolicyConformanceTest](core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/FreshnessPolicyConformanceTest.kt).
* Closes [#536](https://github.com/MobileNativeFoundation/Store/issues/536). `Freshness.LocalOnly`
  serves a source of truth that already holds data, without calling the fetcher:
  `localOnly_prePopulatedSot_getServesWithoutFetcher` in
  [SourceOfTruthConformanceTest](core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/SourceOfTruthConformanceTest.kt).
* Closes [#702](https://github.com/MobileNativeFoundation/Store/issues/702) and
  [#602](https://github.com/MobileNativeFoundation/Store/issues/602). `store6-paging-androidx` builds
  an androidx `PagingSource` and a `RemoteMediator` over any Store: `refreshLoad_mapsFirstDataFrameToPage`
  and `appendLoad_usesPageKeyFromParams` in
  [StorePagingSourceTest](paging-androidx/src/commonTest/kotlin/org/mobilenativefoundation/store6/paging/StorePagingSourceTest.kt),
  and `mediatorRefresh_invalidatesThenGetsFresh` and `mediatorAppend_getsCachedOrFetch` in
  [StoreRemoteMediatorTest](paging-androidx/src/commonTest/kotlin/org/mobilenativefoundation/store6/paging/StoreRemoteMediatorTest.kt).
* Answers [#534](https://github.com/MobileNativeFoundation/Store/issues/534) with the published
  roadmap, [ROADMAP.md](ROADMAP.md).
* Answers [#570](https://github.com/MobileNativeFoundation/Store/issues/570) with the committed
  JVM and KLIB ABI dumps described in [STABILITY.md](STABILITY.md#verification). The dumps are
  committed at every released tag and checked on every pull request.
* Answers [#722](https://github.com/MobileNativeFoundation/Store/issues/722) and
  [#578](https://github.com/MobileNativeFoundation/Store/issues/578) with the mutations floor in
  this alpha, which is `store6-mutations`, `store6-mutations-sqldelight`, and
  `store6-mutations-testing`. [STABILITY.md](STABILITY.md#mutations) describes it.

## [5.1.0] (2026-12-30)

The first and only planned stable release of Store 5.1. The library code is the same as in 5.1.0-beta01. For the changes since 5.0.0, see the entries from 5.1.0-alpha01 to 5.1.0-beta01.

## [5.1.0-beta01] (2026-09-08)

**Bug Fixes**

* Fix MutableStore synchronization so a successful server update acknowledges only its captured batch, preserving newer pending writes and excluding failed local writes [#762](https://github.com/MobileNativeFoundation/Store/pull/762)
* Propagate cancellation, retain admitted pending writes in memory until acknowledgement, and unblock SourceOfTruth readers after a cancelled write [#762](https://github.com/MobileNativeFoundation/Store/pull/762)
* Run success callbacks after releasing synchronization locks so they can reenter the store, and continue delivering callbacks if an earlier callback fails [#762](https://github.com/MobileNativeFoundation/Store/pull/762)
* Detect recursive adapter calls into the same store and key through inherited coroutine context and fail before reentry can deadlock [#762](https://github.com/MobileNativeFoundation/Store/pull/762)

**Improvements**

* Serialize MutableStore updater calls per key while allowing newer writes to persist locally during an earlier update [#762](https://github.com/MobileNativeFoundation/Store/pull/762)
* Align the Rx2 artifact's publication version with the shared Store release version

## [5.1.0-alpha11] (2026-08-28)

**Bug Fixes**

* Stop Store from reconfiguring the host app's global Kermit logger [#750](https://github.com/MobileNativeFoundation/Store/pull/750)

**Improvements**

* Build modernization: Gradle 9.5, AGP 9.2, Kotlin 2.3, and tooling updates [#736](https://github.com/MobileNativeFoundation/Store/pull/736)

## [5.1.0-alpha10] (2026-07-13)

**Bug Fixes**

* Fix multicaster race that leaves a new downstream without a producer [#740](https://github.com/MobileNativeFoundation/Store/pull/740)

## [5.1.0-alpha09] (2026-06-10)

**Bug Fixes**

* Fix RealMutableStore write-queue data race (inverted lock polarity) [#735](https://github.com/MobileNativeFoundation/Store/pull/735)

**Improvements**

* Fix CI checkout and coverage upload for fork PRs [#737](https://github.com/MobileNativeFoundation/Store/pull/737)

## [5.1.0-alpha08] (2026-01-11)

**Bug Fixes**

* Propagate converter exceptions instead of hanging indefinitely [#728](https://github.com/MobileNativeFoundation/Store/pull/728)
* Fix MutableStore.write() ignoring SourceOfTruth write failures [#727](https://github.com/MobileNativeFoundation/Store/pull/727)

## [5.1.0-alpha07] (2025-09-20)

* Remove Kotlinx Datetime dependency [#706](https://github.com/MobileNativeFoundation/Store/pull/706)

## [5.1.0-alpha06] (2025-02-27)

**New Features**

* Add WasmJS targeting capability [#646](https://github.com/MobileNativeFoundation/Store/pull/646)

**Bug Fixes**

* Fix eager conflict resolution deadlock in mutable Store operations [#679](https://github.com/MobileNativeFoundation/Store/pull/679)

**Improvements**

* Migrate test suite to Turbine testing library [#672](https://github.com/MobileNativeFoundation/Store/pull/672)
* Remove deprecated BroadcastChannel usage [#659](https://github.com/MobileNativeFoundation/Store/pull/659)
* Document extension functions in store.kt [#669](https://github.com/MobileNativeFoundation/Store/pull/669)
* Update README with links to store.mobilenativefoundation.org [#670](https://github.com/MobileNativeFoundation/Store/pull/670)
* Remove first paging iteration [#671](https://github.com/MobileNativeFoundation/Store/pull/671)
* Update Kover to 0.9.0-RC and consolidate CI workflows [#673](https://github.com/MobileNativeFoundation/Store/pull/673)

**Dependencies**

* Update Kermit to 2.0.5 [#683](https://github.com/MobileNativeFoundation/Store/pull/683)
* Update JaCoCo to 0.8.12 [#684](https://github.com/MobileNativeFoundation/Store/pull/684)
* Update Dokka to 1.9.20 [#687](https://github.com/MobileNativeFoundation/Store/pull/687)
* Update kotlinx-datetime to 0.6.2 [#688](https://github.com/MobileNativeFoundation/Store/pull/688)
* Configure Renovate for automated dependency management [#676](https://github.com/MobileNativeFoundation/Store/pull/676)

## [5.1.0-alpha05] (2025-10-18)

**Bug Fixes**

* Fix potential deadlock in RealMutableStore [#658](https://github.com/MobileNativeFoundation/Store/pull/658)
* Fix failing Node.js tests [#665](https://github.com/MobileNativeFoundation/Store/pull/665)
* Fix typo in RealStore.kt [#662](https://github.com/MobileNativeFoundation/Store/pull/662)

**Dependencies**

* Update Kermit to 2.0.4 [#655](https://github.com/MobileNativeFoundation/Store/pull/655)

## [5.1.0-alpha04] (2025-07-07)

**Important:** This release corrects the unintentional minimum SDK increase from alpha03.

**New Features**

* Add wasmJS target to Cache module [#605](https://github.com/MobileNativeFoundation/Store/pull/605)
* Add Cache.getAllPresent() [#609](https://github.com/MobileNativeFoundation/Store/pull/609)

**Improvements**

* Add binary compatibility validator and convention plugins [#645](https://github.com/MobileNativeFoundation/Store/pull/645)
* Lower JVM target to Java 11 [#648](https://github.com/MobileNativeFoundation/Store/pull/648)
* Use Java 11 everywhere [#649](https://github.com/MobileNativeFoundation/Store/pull/649)

**Bug Fixes**

* Fix failing CI tests [#641](https://github.com/MobileNativeFoundation/Store/pull/641)
* Update ChannelManager.kt [#637](https://github.com/MobileNativeFoundation/Store/pull/637)

## [5.1.0-alpha02] (2025-01-28)

* Release paging and core modules [#600](https://github.com/MobileNativeFoundation/Store/pull/600)

## [5.1.0-alpha01] (2025-01-26)

**New Features**

* Support Paging [#550](https://github.com/MobileNativeFoundation/Store/pull/550)
* Support custom error types [#583](https://github.com/MobileNativeFoundation/Store/pull/583)
* Add cacheOnly option to StoreReadRequest [#586](https://github.com/MobileNativeFoundation/Store/pull/586)
* Expose converter via StoreBuilder.from() function [#594](https://github.com/MobileNativeFoundation/Store/pull/594)

**Documentation**

* Update CONTRIBUTING.md [#589](https://github.com/MobileNativeFoundation/Store/pull/589)
* Update pull_request_template.md [#590](https://github.com/MobileNativeFoundation/Store/pull/590)

## [5.0.0] (2023-09-14 ) 
### Stable release of Store 5, major additions since Store 4 (no breaking changes)
* MutableStore
* Validator
* Fallback Mechanism
* KMP support
* Conflict Resolution for store writes
* Removal of experimental duration APIs
* StoreResult.NoNewData

## [5.0.0-beta03] (2023-08-11)

* Fix validator regression https://github.com/MobileNativeFoundation/Store/pull/573

## [5.0.0-beta02] (2023-07-21)

* Fix breaking changes with Source of
  Truth [#560](https://github.com/MobileNativeFoundation/Store/pull/560)

## [5.0.0-beta01] (2023-05-19)

* Delegate memory cache implementation and provide a hybrid cache with automatic list decomposition
  as a separate
  artifact [#548](https://github.com/MobileNativeFoundation/Store/pull/548)

## [5.0.0-alpha06] (2023-05-08)

* Separate MutableStoreBuilder from
  StoreBuilder [#542](https://github.com/MobileNativeFoundation/Store/commit/e050a15afc21c22ffea10a6a7d5f1b436ee34a6a)
* Support
  Rx2 [#531](https://github.com/MobileNativeFoundation/Store/commit/7d73f08cc07294d00b176325af792b51874dfeff)
* Introduce Fallback
  Mechanisms [#545](https://github.com/MobileNativeFoundation/Store/commit/d1e46a9d02703c798738bc5fb645344fefb90dd4)

## [5.0.0-alpha05] (2023-03-15)

* Target iOS Simulator
* Target Linux
* Make Bookkeeper optional

## [5.0.0-alpha04] (2023-02-24)

* Introduce MutableStore
* Implement RealMutableStore with Store delegate
* Extract Store and MutableStore methods to use cases

## [5.0.0-alpha03] (2022-12-18)

This release adds support for Store on iOS, JVM, and JS. Concepts and usage are unchanged from
Store4. In a future release we will reintroduce support for local and remote writes with conflict
resolution based on Google's offline first guidance.

* Target Android, iOS, JVM, JS
* Remove concept of Market
* Remove support for local and remote writes (temporary)

## [5.0.0-alpha02] (2022-12-04)

* Target iOS and JS
* Rename packages

## [5.0.0-alpha1] (2022-12-04)

* Introduce Market
* Support local and remote writes with conflict resolution based on Google's offline-first guidance
* Target Android and JVM

## [4.0.5] (2021-03-30)

* Update to Kotlin 1.6.10
    * Store `4.0.4-KT15` is the last version supporting Kotlin 1.5
    * Store `4.0.1` is the last version supporting Kotlin 1.4

## [4.0.4-KT15] (2021-12-08)

* Bug fixes and documentation updates

## [4.0.3-KT15] (2021-11-18)

* Update to Kotlin 1.5.31 and Coroutines 1.5.2
* Bug fixes and documentation updates

## [4.0.2-KT15] (2021-05-06)

**Kotlin 1.5 introduced breaking changes in the experimental Duration apis we used**
**4.0.2-KT15 is a duplicate of 4.0.1 but compiled for kotlin 1.5**
**Version 4.0.1 is the last version compatible with Kotlin 1.4**

* Fire off kotlin 1.5 compatible snapshot (#273)

## [4.0.1] (2021-05-06)

* Fix issues when upgrading to kotlin 1.5 (Deprecated duration api)
* Add piggyback to all stores

## [4.0.0] (2020-11-30)

* Update coroutines to 1.4.0, kotlin to 1.4.10 [#242](https://github.com/dropbox/Store/pull/242)

## [4.0.0-beta] (2020-09-21)

**API change**

* Remove need for generics with `Error` type (#220)

**Bug Fixes and Stability Improvements**

* Revert cache implementation to guava, rather than rolling our own (#200)
* Sample App improvements (#227)

## [4.0.0-alpha07] (2020-08-19)

**New Features**

* Add `StoreResult.NoNewData` to represent when a fetcher didn't return data. (#194)
* Move `Fetcher`-factories into `Companion` of `Fetcher` interface (#168)

**Bug Fixes and Stability Improvements**

* Fix a leak of non-global coroutine contexts. (#199)
* Update to Kotlin 1.4.0 and Coroutines 1.3.9 (#195)
* Update to Coroutines 1.3.5 and remove `@FlowPreview` and `@ExperimentalCoroutinesApi`
  annotations. (#166)

## [4.0.0-alpha06] (2020-04-29)

**Major API change!** (#123)

This release introduces a major change to `StoreBuilder`'s API. This should be the LAST major API
change to store before
we'll move to beta.

* The typealias `Fetcher` was added to standardize the input type for a `StoreBuilder`
* `SourceOfTruth` in now a top level interface and part of `Store`'s public API
* `StoreBuilder` can now only be created using a `Fetcher` and optionally a `SourceOfTruth`
* All the overloads for creating a `StoreBuilder` were moved to `Fetcher` and `SourceOfTruth` as
  appropriate.
* Rx artifacts were updated accordingly to match main artifacts.

## [4.0.0-alpha05] (2020-04-03)

**Bug Fixes and Stability Improvements**

* Contain @ExperimentalStdlibApi within relevant scope. (#154)
* Use AtomicFu to replace Java's AtomicBoolean and ReentrantLock (#147)
* migrate Multicast to Kotlin Test (#146)
* Remove Collections.unmodifiableMap (#145)
* Update AGP version (#143)
* Remove some unneeded java.util packages (#141)

## [4.0.0-alpha04] (2020-04-03)

**New Features**

* Add `asMap` function to Cache for backward compat (#136)
* Migrate filesystem library to use kotlin.time APIs (#133)
* Rx get fresh bindings (#130)
* Migrate cache library to use kotlin.time APIs (#129)
* Update sample app (#117)

**Bug Fixes and Stability Improvements**

* Use Kotlin version of ArrayDeque in ChannelManager (#134)
* Kotlin 1.3.70 and other dependencies updates (#125)
* Make SharedFlowProducer APIs safe (#121)
* Ensure network starts after disk is established (#115)
* Update to Gradle 6.2 (#111)

## [4.0.0-alpha03] (2020-02-13)

**New Features**

* Added Rx bindings, available as store-rx2 artifact (#93)
* Bug fixes (#90)
* Add ability to delete all entries in the store (#79)

## [4.0.0-alpha02] (2020-01-29)

**New Features**

* Introduce piggyback only downstreams to multicaster and fix #59 (#75)
* Change flow collection util to drain the flow (#64)
* Readme improvements (#70, #72)
* Avoid illegal cast in RealStore.stream (#69)
* Added docs to MemoryPolicy.setMemorySize (#67) (#68)

## [4.0.0-alpha01] (2020-01-08)

**New Features**

* Store has been rewritten using Kotlin Coroutines instead of RxJava

## [3.1.0] (2018-06-07)

**New Features**

* (#319) Store can now be used in Java (non-Android) projects
* (#338) Room integration for Store

**Bug Fixes and Stability Improvements**

* (#315) Add missing reading of expire-after-policy when creating a NoopPersister
* (#311) Update Kotlin & AGP versions
* (#328) Fix memory policy default size
* (#329) Adding docs to README for setting 1.8 compatibility
* (#273) Adds comments to the sample app
* (#336) Fixes errors in README

## [3.0.1] (2018-03-20)

**Bug Fixes and Stability Improvements**

* (#311) Update Kotlin & AGP versions
* (#314) Fix issues occured from RxJava1 dependency

## [3.0.0] (2018-02-01)

**New Features**

* (#275) Add ParsingFetcher that wraps Raw type Parser and Fetcher

**Bug Fixes and Stability Improvements**

* (#267) Kotlin 1.1.4 for store-kotlin
* (#290) Remove @Experimental from store-kotlin API
* (#283) Update build tools to 26.0.2
* (#259, #261, #272, #289, #303) README + documentation updates
* (#310) Sample app fixes

## [3.0.0-beta] (2017-07-26)

**New Features**

* (#229) Add store-kotlin module
* (#254) Add readAll / clearAll operations for a particular BarCode type
* (#250) Return object with meta data
* Create Code of Conduct

**Bug Fixes and Stability Improvements**

* (#239) Fix NoClassDefFoundError for StandardCharsets GsonBufferedSourceAdapter
* (#243) Update README for Rx2
* (#247) Remove intermediate streams
* (#246) Update to Moshi 1.5.0
* (#252) Fix stream for a single barcode

## [3.0.0-alpha] (2017-05-23)

This is a first alpha release of Store ported to RxJava 2.

**New Features**

* (#155) Port to RxJava 2
* (#220) Packages have been renamed to store3 to allow use of this artifact alongside the original
  Store
* (#185) Return Single/Maybe where appropriate
* (#189) Add lambdas to Store and Filesystem modules
* (#214) expireAfterAccess added to MemoryPolicy
* (#214) Deprecate setExpireAfter and getExpireAfter -- use new expireAfterWrite or
  expireAfterAccess, see #199 for
  MemoryPolicy changes
* (#214) Add Raw to BufferedSource transformer

**Bug Fixes and Stability Improvements**

* (#214) Fix networkBeforeStale on cold start with no connectivity
* (#214) Add a missing source.close() call
* (#164) FileSystemPersister.persisterIsStale() should return false if record is missing or policy
  is unspecified
* (#166) Remove apt dependency and use annotationProcessor instead
* (#214) Standardize store.stream() to emit only new items
* (#214) Fix typos
* (#214) Close source after write to filesystem

## [1.x]

* The change log for Store version 1.x can be
  found [here](https://github.com/NYTimes/Store/blob/develop/CHANGELOG.md).

[Unreleased]: https://github.com/MobileNativeFoundation/Store/compare/5.1.0...HEAD

[5.1.0]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0

[5.1.0-beta01]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-beta01

[5.1.0-alpha11]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha11

[5.1.0-alpha10]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha10

[5.1.0-alpha09]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha09

[5.1.0-alpha08]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha08

[5.1.0-alpha07]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha07

[5.1.0-alpha06]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha06

[5.1.0-alpha05]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha05

[5.1.0-alpha04]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha04

[5.1.0-alpha02]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha02

[5.1.0-alpha01]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.1.0-alpha01

[5.0.0-beta02]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-beta02

[5.0.0-beta01]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-beta01

[5.0.0-alpha06]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-alpha06

[5.0.0-alpha05]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-alpha05

[5.0.0-alpha04]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-alpha04

[5.0.0-alpha03]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-alpha03

[5.0.0-alpha02]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-alpha02

[5.0.0-alpha1]: https://github.com/MobileNativeFoundation/Store/releases/tag/5.0.0-alpha1

[4.0.5]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.5

[4.0.4-KT15]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.4-KT15

[4.0.3-KT15]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.3-KT15

[4.0.2-KT15]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.2-KT15

[4.0.1]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.1

[4.0.0]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0

[4.0.0-beta]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-beta

[4.0.0-alpha07]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-alpha07

[4.0.0-alpha06]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-alpha06

[4.0.0-alpha05]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-alpha05

[4.0.0-alpha04]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-alpha04

[4.0.0-alpha03]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-alpha03

[4.0.0-alpha02]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-alpha02

[4.0.0-alpha01]: https://github.com/MobileNativeFoundation/Store/releases/tag/4.0.0-alpha01

[3.1.0]: https://github.com/MobileNativeFoundation/Store/releases/tag/3.1.0

[3.0.1]: https://github.com/MobileNativeFoundation/Store/releases/tag/3.0.1

[3.0.0]: https://github.com/MobileNativeFoundation/Store/releases/tag/3.0.0

[3.0.0-beta]: https://github.com/MobileNativeFoundation/Store/releases/tag/3.0.0-beta

[3.0.0-alpha]: https://github.com/MobileNativeFoundation/Store/releases/tag/3.0.0-alpha

[1.x]: https://github.com/NYTimes/Store/blob/develop/CHANGELOG.md
