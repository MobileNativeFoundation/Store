# Store 6 stability policy

Canonical page: https\://store.mattramotar.dev/docs/store6/stability

Markdown: https\://store.mattramotar.dev/llms/store6/stability.md

Source kind: source-synced; source path: STABILITY.md

Source revision: 00b2c7f419ccb727f54e40e07f46426c699a2376

## 1. What this document is

This document states what each Store 6 artifact promises, how an API is allowed to change, and how
often releases ship.

This policy covers the Store 6 artifacts and takes effect with the 6.0.0-alpha01 release. Store 5 continues under
its own coordinates, and [section 6](https://store.mattramotar.dev/docs/store6/stability#6-migrating-from-store-5) covers how to use both.

## 2. API tiers

<a id="tiers"></a>

Store 6 uses three markers that require you to opt in. Each is an annotation in `core`, and the table
gives the meaning that the annotation's own KDoc states.

| Marker                  | Means                                                                                                                                                                                                                                   |
| ----------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `@ExperimentalStoreApi` | API under active development that can change or be removed in any release. Experimental API ships in separate artifacts wherever possible. The marker exists for the cases where an experimental member must live beside stable API.    |
| `@DelicateStoreApi`     | API that is stable but easy to misuse. One example is implementing `Store` directly instead of building one through the `store { }` DSL. When you opt in, you assert that you uphold the documented contract of the marked declaration. |
| `@InternalStoreApi`     | API internal to the Store libraries. It can change or disappear without notice, even in patch releases. Never use it outside `org.mobilenativefoundation.store` artifacts.                                                              |

All three are `RequiresOptIn.Level.ERROR`, so you cannot use them by accident. `Store` also
carries `@SubclassOptInRequired(DelicateStoreApi::class)`, so you must opt in explicitly to implement
the interface yourself.

**SemVer is scoped to the stable tier.** A breaking change to an `@ExperimentalStoreApi` surface in
a minor release is not a SemVer violation.

## 3. Artifacts and tiers

The group coordinates are unchanged: `org.mobilenativefoundation.store`. Every artifact ID starts with
`store6-`. Gradle project paths such as `:core` do not. Packages are `org.mobilenativefoundation.store6.*`.

| Artifact                          | Tier                                                                                                                                                                                                                                                                                                                                                                                                                                                  | First release |
| --------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------- |
| `store6-core`                     | Stable track. The API is **not frozen** until the beta01 freeze candidate.                                                                                                                                                                                                                                                                                                                                                                            | alpha01       |
| `store6-testing`                  | Experimental (`@ExperimentalStoreApi`). Every public declaration in the artifact carries the marker. Graduates to stable at 6.0.0.                                                                                                                                                                                                                                                                                                                    | alpha01       |
| `store6-sqldelight`               | Experimental adapter (`@ExperimentalStoreApi`). Graduates to stable at 6.0.0.                                                                                                                                                                                                                                                                                                                                                                         | alpha01       |
| `store6-room`                     | Experimental adapter, same graduation.                                                                                                                                                                                                                                                                                                                                                                                                                | alpha01       |
| `store6-compose`                  | Experimental adapter, same graduation.                                                                                                                                                                                                                                                                                                                                                                                                                | alpha01       |
| `store6-graphql`                  | Experimental (`@ExperimentalStoreApi`). Fetcher integration for GraphQL operations.                                                                                                                                                                                                                                                                                                                                                                   | alpha01       |
| `store6-realtime`                 | Experimental (`@ExperimentalStoreApi`). Bindings from server messages onto stores.                                                                                                                                                                                                                                                                                                                                                                    | alpha01       |
| `store6-mutations`                | Experimental, separate artifact. Every public symbol is `@ExperimentalStoreApi`. Graduates to stable at 6.0.0 under the conditions in [section 8](https://store.mattramotar.dev/docs/store6/stability#mutations).                                                                                                                                                                                                                                     | alpha01       |
| `store6-mutations-sqldelight`     | Experimental artifact in the mutations family (`@ExperimentalStoreApi`). Durable journal storage backed by SQLDelight. Same graduation as `store6-mutations`.                                                                                                                                                                                                                                                                                         | alpha01       |
| `store6-mutations-testing`        | Experimental artifact in the mutations family (`@ExperimentalStoreApi`). Contract kits for journal storage and mutator purity, plus deterministic storage for crash tests. Stays experimental in 6.0.0.                                                                                                                                                                                                                                               | alpha01       |
| `store6-paging-androidx`          | Experimental (`@ExperimentalStoreApi`). Paging 3 interop.                                                                                                                                                                                                                                                                                                                                                                                             | alpha01       |
| `store6-opentelemetry`            | Experimental (`@ExperimentalStoreApi`). Telemetry sink over the OpenTelemetry API. JVM and Android only.                                                                                                                                                                                                                                                                                                                                              | alpha01       |
| `store6-ktor`                     | Experimental (`@ExperimentalStoreApi`). HTTP fetcher kit.                                                                                                                                                                                                                                                                                                                                                                                             | alpha01       |
| `store6-file`                     | Experimental (`@ExperimentalStoreApi`). Filesystem source of truth and bookkeeper.                                                                                                                                                                                                                                                                                                                                                                    | alpha01       |
| `store6-mutations-conflicts`      | Experimental (`@ExperimentalStoreApi`). Ready made conflict merge policies for the `conflicts { }` block of `mutationStore`. Same graduation as `store6-mutations`.                                                                                                                                                                                                                                                                                   | alpha01       |
| `store6-bom`                      | Version alignment only. No API surface of its own.                                                                                                                                                                                                                                                                                                                                                                                                    | alpha01       |
| `store6-devtools`                 | Experimental (`@ExperimentalStoreApi`). Telemetry logger, and a monitor that keeps its state in memory.                                                                                                                                                                                                                                                                                                                                               | alpha02       |
| `store6-devtools-inspector`       | Experimental (`@ExperimentalStoreApi`). Compose Multiplatform inspector for the monitor.                                                                                                                                                                                                                                                                                                                                                              | alpha02       |
| `store6-mutations-drain`          | Experimental artifact in the mutations family (`@ExperimentalStoreApi`). Drains queued writes on a new write or a scheduler activation, with two optional helpers for iOS. Same graduation as `store6-mutations`.                                                                                                                                                                                                                                     | alpha02       |
| `store6-mutations-drain-meeseeks` | Experimental artifact in the mutations family (`@ExperimentalStoreApi`). Schedules drains through Meeseeks. Android, iOS, JVM, and JS only. Graduates to stable at 6.0.0 if [#831](https://github.com/MobileNativeFoundation/Store/issues/831) and [#891](https://github.com/MobileNativeFoundation/Store/issues/891) are fixed and a test shows that it can schedule a drain on JS. Otherwise it stays experimental, and 6.0.0 does not wait for it. | alpha02       |
| `store6-swift`                    | Experimental. Swift package for iOS and macOS apps, published on GitHub and not on Maven Central.                                                                                                                                                                                                                                                                                                                                                     | alpha04       |

`store5-interop` targets 6.0.0-alpha05 and is not in alpha04.

Inside `core`, the `org.mobilenativefoundation.store6.core.seam` package holds the extension points
for fetchers, persistence, bookkeeping, clocks, telemetry, overlays, and acknowledgement evidence.
These types are `@ExperimentalStoreApi`, so you must opt in explicitly to implement one. The package
is a **freeze candidate and is not frozen.** One type in it is different: `TransactionParticipant`
is `@InternalStoreApi`, and only the adapters that ship with Store may implement it.

The atomicity work on the acknowledgement path shipped in 6.0.0-alpha03, so `Overlay` and
`StoreWriteHandle` can freeze with the rest of core at beta01. Their final shapes are planned for
6.0.0-alpha05.

Recompile custom `StoreWriteHandle` and `Overlay` implementations against this version. The new
acknowledgement methods and the projection methods that take adoption into account have Kotlin
source defaults, but the JVM build emits abstract interface methods with `DefaultImpls`. Previously
compiled implementations do not gain binary compatibility from those defaults. The default
`StoreWriteHandle.applyAcknowledgement` marks stale and applies without confirming freshness or
supplying adoption proof. The default `StoreWriteHandle.commitAcknowledgement` throws
`UnsupportedOperationException`.

For the supported targets, see the [platform matrix](https://store.mattramotar.dev/llms/store6/platforms.md).

## 4. Deprecation cycle

<a id="deprecation"></a>

Every removal from the stable tier goes through three stages:

1. **`WARNING` with `ReplaceWith`.** The replacement is mechanical wherever the shape allows it.
2. **`ERROR`, no earlier than two minor releases later.** You get at least two minor releases of warning
   before your build breaks.
3. **`HIDDEN` at the next major.** Binary compatibility is preserved until then.

A removed capability gets the same cycle and a migration note.

## 5. Release cadence

<a id="cadence"></a>

**Alphas ship at least monthly from 6.0.0-alpha01.** Unfinished work does not postpone an alpha. It
ships in a later alpha, and the release notes say so.

Each release's notes state the next release's target month. Each alpha closes at least one community
issue, and its release notes link the conformance test that resolves it.

The public roadmap is at [ROADMAP.md](https://store.mattramotar.dev/llms/store6/roadmap.md).

## 6. Migrating from Store 5

Store 5 and Store 6 artifacts live **side by side for the whole 6.x major** in
`org.mobilenativefoundation.store`. You can depend on both in one build and migrate one screen at a
time.

`store5-interop` is supported for all of 6.x. The migration guides from Store 5 and from Store 4
ship with 6.0.0.

## 7. How stability is verified

<a id="verification"></a>

You can check the public API of any release from its tag.

* **`explicitApi()` is strict** on every Store 6 library module. Nothing becomes public by omission.
* **ABI dumps are committed at every released tag** and checked on every pull request. Each module
  commits a JVM `.api` dump and a `.klib.api` dump, for example `core/api/jvm/core.api` and
  `core/api/core.klib.api`. You can diff the surface of any release from the repository without
  resolving artifacts.
* **Generated Swift dumps are committed** for the Objective-C export and SKIE bridges
  (`core/api/swift/objc`, `core/api/swift/skie`) and diffed on every pull request.
* **The conformance suite documents what is guaranteed.** The behaviors this library promises are
  named tests you can read:
  [`core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/`](https://github.com/MobileNativeFoundation/Store/tree/store6/core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core)
  (`*ConformanceTest.kt`).

## 8. Mutations at 6.0.0-alpha04

<a id="mutations"></a>

The following subsections state what `store6-mutations` guarantees in 6.0.0-alpha04.

### (a) The tier

The module is experimental and ships in its own artifact, and every public symbol is
`@ExperimentalStoreApi`. Shapes can change in any release before beta01.

Graduation to stable is planned for 6.0.0. The date of 6.0.0 is a target and not a schedule. Graduation
requires all of the following:

* The API of `store6-core` and `store6-mutations` is unchanged for two weeks, from beta01 to 6.0.0. If
  a change breaks source compatibility, the two weeks start again.
* The crash matrix and soak tests pass on real devices, in one Android app and one iOS app that
  represent production use.
* Two apps, one on Android and one on iOS, send offline writes on real devices during those two weeks.
  The two apps can belong to Store's maintainers.

No outside app is required. Reports from outside apps are welcome. If the conditions are not met, 6.0.0
waits.

### (b) The durable acknowledgement posture

Every mutation store writes to journal storage. The default journal storage is held in memory and
does not survive a process restart. After the server returns an acknowledgement, Store records the
receipt, any pending alias or tombstone, and the `ACKED` execution phase in one journal transaction.
Only after it commits does Store adopt the result, apply effects, and finalize retirement.

If the server accepts a push before the local acknowledgement commits, the intent remains `INFLIGHT`.
A later drain can resend the same immutable generation and key. Durable storage preserves that replay.
The exception is an acknowledged value that the value codec can't encode. Store parks that intent.

Once `ACKED` is committed, recovery resumes adoption, effects, and retirement without calling
`MutationServer.push` again for that generation. After a failure, adoption, effects, and retirement
can repeat, except for [adoption in one transaction](https://store.mattramotar.dev/docs/store6/stability#atomic-acknowledgement).

As a result, design mutation endpoints to treat a repeated idempotency key as the same request. A
repeat can arrive when the server accepted the write but the local acknowledgement transaction did
not commit.

<a id="atomic-acknowledgement"></a>

From 6.0.0-alpha03, adoption is one transaction when `SqlDelightSourceOfTruth`,
`SqlDelightBookkeeper`, and `SqlDelightMutationJournalStorage` are constructed with the same
`SqlDriver` object. The transaction saves the accepted value, its metadata, and the journal's record
that adoption is done. After a crash, either all three are saved or none of them is, and adoption
does not repeat after its commit. Effects and retirement run after that commit and can still repeat.
Every other configuration saves the three in separate steps, and a crash can fall between them.
`requireAtomicAcknowledgement()` on the builder makes `mutationStore` throw
`IllegalArgumentException` if the configuration needs separate steps. If you move to a shared
driver, the contents of the existing journal stay in the old database. Before you move, send its
pending writes and handle its dead letters.

Adoption does not always follow the receipt. The save or the journal step can fail, the drain can be
cancelled, or the app can stop. The next drain then resumes adoption. From 6.0.0-alpha04, it keeps a
newer value that a fetch has saved in the meantime:

* If a fetch started after the server's answer arrived, and Store saved the result of that fetch,
  the drain does not save the accepted value or deletion. After a restart, this applies to fetches
  that start once the reopened store has read its journal. Every read through the store does that
  first.
* Otherwise, if the store that received the answer already saved the accepted value or deletion, it
  does not save it again.
* Otherwise, if Store can't tell whether a saved value is newer, the drain saves the accepted value
  and marks the key stale. An accepted deletion deletes the row. This happens after a restart. It
  also happens if a fetch started after the answer arrived and then failed, or if a fetch that
  started earlier saved its value between the push and adoption.

These rules assume that a fetch returns the server's current value. An HTTP cache or a read replica
can return an older one. The drain can also still replace or delete a newer value as follows:

* The first answer to a write never reached the store. A fetch then saved a newer value, and the
  store sent the write again. If the app did not restart in between, the accepted value is recorded
  as fresh.
* The app stopped after a fetch had saved the value and before the journal recorded the adoption.
  The accepted value is then marked stale. A deletion removes the row and its metadata. In both
  cases, the next read with the default freshness policy fetches the key.
* A fetch saves its value after the drain has checked for one and before the drain saves the
  accepted value or deletion. The accepted value can then be recorded as fresh.
* A fetch that started after the answer found that the server had deleted the key, and Store had no
  recorded success for the key. The accepted value comes back, marked stale.

If a fetch that started after the answer failed and the app then cleared the key, the drain does not
save the accepted value, and the next read fetches it. If Store had no recorded success for the key
when that fetch started, the accepted value comes back, marked stale.

Store saves a durable stale mark before the transaction when it can't prove that the accepted value
is still current. Examples are an answer with a different canonical key, an invalidation after the
push, a restart between the receipt and adoption, and a key that Store evicted from memory. The
value then stays marked stale until a later fetch or revalidation succeeds.

### (c) The API surface

The entry point is the `mutationStore` factory. It requires a `MutationKeyResolver`, so that a store
can rebuild its keys from the journal after a restart. Its builder has no overlay option, because
the mutation engine installs the only overlay.

### (d) Parked work and retained history

A `PARKED` intent remains durable and appears in `MutationStore.deadLetters()`. The store never
sends it again. Until you remove it, its client sequence can pin the retirement high water mark, so
later completed work does not make all older history eligible for confirmed pruning. Storage can
continue growing behind that gap.

From 6.0.0-alpha04, `MutationServer.push` can throw `MutationRejectedException` for a write that the
server would refuse again. The intent is then `PARKED` with a `REJECTED` failure, and it no longer
blocks the later intents in its namespace. After any other exception that is not a conflict, the
intent stays queued and a later drain pushes it again.

You can remove a parked intent in two ways:

* `discardDeadLetter(mutationId)` deletes it from the journal.
* `requeueDeadLetter(mutationId)` replaces it with a new intent that has the same mutator, stored
  arguments, and key, in one journal transaction. The new intent goes to the end of the queue with a
  new mutation ID and a new idempotency key, so the server can't recognize it as a repeat.

`DeadLetter.acceptance` says whether the server accepted the parked intent:

* `NOT_ACCEPTED`: the intent was never sent, or the server answered its last generation with a
  conflict or refused it. You can requeue it.
* `UNKNOWN`: the store prepared the intent's last generation for sending, and the journal has no
  acknowledgement, conflict, or refusal for it. The server can have accepted it.
  `requeueDeadLetter` throws unless you pass `allowDuplicate = true`, and the server can then apply
  the write twice.
* `ACCEPTED`: the server acknowledged the intent, and the store could not use the acknowledgement. An
  example is a failure whose detail is `ack-value-encode`. `requeueDeadLetter` always throws.

Requeuing needs the intent's mutator and a codec that can decode its stored arguments, so retain the
mutators and codec versions that existing history uses. Correcting future writes does not change an
already parked intent. An `ACKED` adoption failure is a different state: recovery resumes its stored
acknowledgement without pushing that generation again.

### (e) Installation identity

Every push carries a client ID, `MutationPush.clientId`, and every idempotency key starts with it,
followed by the intent's client sequence. Retirement checkpoints carry the same ID. Servers should
scope deduplication and retirement watermarks to that ID.

The journal owns the ID. On first use, a store adopts the single client row already in its journal
storage. When the storage holds no client row, the store generates a random UUID and writes its
client row in the same transaction, so every later store opened over that storage adopts it.

Only one open store in a process can use a journal under a given client ID. A second store fails
with `IllegalStateException` on its first read or write until the first store closes. Give each
store its own journal. To replace a store, close it and open the new one on its journal, with the
same mutators and an equivalent key resolver. `drain()` moves a write to dead letters when the store
can't resolve its key or doesn't have its mutator.

Stores with different `MutationStoreBuilder.clientId` values can share a journal only if they never
use the same key, even after one of them closes. Two keys are the same when they have the same
namespace and canonical ID. This includes the keys that the server redirects writes to. The journal
keeps one record of deleted and redirected keys for all of its stores. If the server redirects a key
that two stores use, the second store can send its write to the first store's target key, or stop
sending every write in that namespace.

Store does not detect a second process. It also does not detect two storage objects over one
database when both stores set the same `clientId`, or when the journal has the ID `client-0`. Pass
the same storage object to both stores to detect those two cases.

`close()` also ends the store's access to the journal. A journal transaction that is already in
progress can still commit, and the store rejects every later one. If the server accepts a write
after the store closes, the store does not record the acknowledgement. The next store on that
journal sends the write again with the same idempotency key. If you reopen the database with a new
driver, first wait for the `mutate` and `drain` calls on the old store to finish.

A journal created by an earlier snapshot holds a row for the fixed ID `client-0` and keeps using
it, so its queued work drains under the ID it was written with. Nothing removes a client row, so
such a journal shares `client-0` with every other upgraded installation indefinitely. To leave it,
either reset the journal storage, or drain it and then set `MutationStoreBuilder.clientId` to a
value that the app supplies and that is unique per installation.

`MutationStoreBuilder.clientId` fixes the ID instead of adopting one. It is required when the
storage holds rows for more than one client ID (without it, the store's first read or write
fails), and setting it over storage that already has a row
for another ID creates that second row, so keep the setter in place from then on. Changing the ID
over storage that still holds pending mutations for the previous ID leaves those mutations
undrained.

A store built on the default journal storage, which is held in memory, starts with no client row, so each such
store instance generates a new ID.

## 9. Reading pending writes and staleness

Two affordances look similar but are different.

* **A "pending write" affordance keys on `origin == OVERLAY`.**
* **A "stale cache" affordance keys on `isStale`.**

`isStale` is **never set on an `OVERLAY` frame.** Overlay frames are stamped `age = Duration.ZERO`
and `isStale = false` unconditionally. On an overlay frame, only `refreshing` is live. A spinner
driven by `isStale` never fires for a pending write. Show the indicator for a pending write while
the origin is `OVERLAY`, and hide it on any other origin. When the last pending write for a key
ends, the origin of the next `Data` depends on how it ended. After an adopted acknowledgement, it is
`SOT`. After a conflict that the server wins or a parked intent, it is the origin of the value that
remains, such as `FETCHER` or `SOT`.

**`Store.get` is unprojected.** Overlays apply only to `stream`, so an optimistic mutation is
invisible to `get`. `get` reads the committed value. To observe your own optimistic write, observe
`stream`. The Swift package differs: its `get` includes pending writes, like its `stream`.

## 10. Kotlin floor

The `store6` line requires **Kotlin 2.3**. The floor is raised only in minor releases and with notice.

Every published `core` variant (JVM, Android, JS, wasmJs, and each native target) declares
`org.jetbrains.kotlin:kotlin-stdlib:2.3.21`.
