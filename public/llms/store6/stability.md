# Store 6 stability policy

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/stability

Markdown: https\://store.mobilenativefoundation.org/llms/store6/stability.md

Source kind: source-synced; source path: STABILITY.md

Source revision: 232eb2c08664f907276442957b58d531ebe25e90

## 1. What this document is

This document states what each Store 6 artifact promises, how an API is allowed to change, and how
often releases ship.

This policy covers the Store 6 artifacts and takes effect with the 6.0.0-alpha01 release. Store 5 continues under
its own coordinates, and [section 6](https://store.mobilenativefoundation.org/docs/store6/stability#6-migrating-from-store-5) covers how to use both.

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

## 3. Artifacts and tiers, as of 6.0.0-alpha01

The group coordinates are unchanged: `org.mobilenativefoundation.store`. Every artifact ID starts with
`store6-`. Gradle project paths such as `:core` do not. Packages are `org.mobilenativefoundation.store6.*`.

| Artifact                          | Tier                                                                                                                                                                        | In 6.0.0-alpha01                                      |
| --------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------- |
| `store6-core`                     | Stable track. The API is **not frozen** until the beta01 freeze candidate.                                                                                                  | alpha01                                               |
| `store6-testing`                  | Experimental (`@ExperimentalStoreApi`). Every public declaration in the artifact carries the marker.                                                                        | alpha01                                               |
| `store6-sqldelight`               | Experimental adapter (`@ExperimentalStoreApi`). Graduates to stable at 6.0.0.                                                                                               | alpha01                                               |
| `store6-room`                     | Experimental adapter, same graduation.                                                                                                                                      | alpha01                                               |
| `store6-compose`                  | Experimental adapter, same graduation.                                                                                                                                      | alpha01                                               |
| `store6-graphql`                  | Experimental (`@ExperimentalStoreApi`). Fetcher integration for GraphQL operations.                                                                                         | alpha01                                               |
| `store6-realtime`                 | Experimental (`@ExperimentalStoreApi`). Bindings from server messages onto stores.                                                                                          | alpha01                                               |
| `store6-mutations`                | Experimental, separate artifact. Every public symbol is `@ExperimentalStoreApi`. See [section 8](https://store.mobilenativefoundation.org/docs/store6/stability#mutations). | alpha01                                               |
| `store6-mutations-sqldelight`     | Experimental artifact in the mutations family (`@ExperimentalStoreApi`). Durable journal storage backed by SQLDelight.                                                      | alpha01                                               |
| `store6-mutations-testing`        | Experimental artifact in the mutations family (`@ExperimentalStoreApi`). Contract kits for journal storage and mutator purity, plus deterministic storage for crash tests.  | alpha01                                               |
| `store6-paging-androidx`          | Experimental (`@ExperimentalStoreApi`). Paging 3 interop.                                                                                                                   | alpha01                                               |
| `store6-opentelemetry`            | Experimental (`@ExperimentalStoreApi`). Telemetry sink over the OpenTelemetry API. JVM and Android only.                                                                    | alpha01                                               |
| `store6-ktor`                     | Experimental (`@ExperimentalStoreApi`). HTTP fetcher kit.                                                                                                                   | alpha01                                               |
| `store6-file`                     | Experimental (`@ExperimentalStoreApi`). Filesystem source of truth and bookkeeper.                                                                                          | alpha01                                               |
| `store6-mutations-conflicts`      | Experimental (`@ExperimentalStoreApi`). Canned conflict merge policies registered in the `conflicts { }` door of `mutationStore`.                                           | alpha01                                               |
| `store6-bom`                      | Version alignment only. No API surface of its own.                                                                                                                          | alpha01                                               |
| `store6-devtools`                 | Experimental (`@ExperimentalStoreApi`).                                                                                                                                     | alpha02 (target)                                      |
| `store6-devtools-inspector`       | Experimental (`@ExperimentalStoreApi`).                                                                                                                                     | alpha02 (target)                                      |
| `store6-mutations-drain`          | Experimental (`@ExperimentalStoreApi`).                                                                                                                                     | alpha02 (target)                                      |
| `store6-mutations-drain-meeseeks` | Experimental (`@ExperimentalStoreApi`).                                                                                                                                     | alpha02 (target)                                      |
| `store6-swift`                    | Prerelease Swift facade. You build the XCFramework locally.                                                                                                                 | Distribution deferred. Not an alpha01 Maven artifact. |

`store5-interop` targets 6.0.0 and is not in alpha01.

Inside `core`, the `org.mobilenativefoundation.store6.core.seam` package holds the extension points for
fetchers, persistence, bookkeeping, clocks, telemetry, overlays, and acknowledgement evidence.
These types are `@ExperimentalStoreApi`, so you must opt in explicitly to implement one. The package
is a **freeze candidate and is not frozen.**

The `Overlay` and `StoreWriteHandle` surfaces become frozen only after the atomicity work on the
acknowledgement path is complete. If that work is not complete at beta01, those two ship
`@ExperimentalStoreApi` outside the frozen tier and the rest of core freezes.

Recompile custom `StoreWriteHandle` and `Overlay` implementations against this version. The new
acknowledgement methods and the projection methods that take adoption into account have Kotlin source defaults, but the
JVM build emits abstract interface methods with `DefaultImpls`. Previously compiled implementations
do not gain binary compatibility from those defaults. The default acknowledgement implementation
marks stale and applies without confirming freshness or supplying adoption proof.

For the supported targets, see the [platform matrix](https://store.mobilenativefoundation.org/llms/store6/platforms.md).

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

**Alphas ship monthly from 6.0.0-alpha01.** A delay changes a release's contents, never its date. If
something is not ready, it ships in the next alpha a month later and the release notes say so.

Each release's notes state the next alpha's target month. Each alpha closes at least one community
issue, and its release notes link the conformance test that resolves it.

The public roadmap is at [ROADMAP.md](https://store.mobilenativefoundation.org/llms/store6/roadmap.md).

## 6. Migrating from Store 5

Store 5 and Store 6 artifacts live **side by side for the whole 6.x major** in
`org.mobilenativefoundation.store`. You can depend on both in one build and migrate one screen at a
time.

`store5-interop` is supported for all of 6.x. The 5→6 and 4→6 migration guides ship with 6.0.0.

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

## 8. Mutations at 6.0.0-alpha01

<a id="mutations"></a>

`store6-mutations` ships in 6.0.0-alpha01. The following subsections state what it guarantees.

### (a) The tier

The module is experimental and ships in its own artifact, and every public symbol is
`@ExperimentalStoreApi`. Shapes can change in any release.

The first graduation review is at 6.1. The target for graduation to stable is roughly 6.3. That is
a target and not a schedule. Graduation requires all of the following:

* The API is unchanged across two consecutive minors.
* The crash matrix and soak tests pass in apps that represent production use.
* At least three external production adopters report.

If those are not met, the module stays experimental and the review repeats.

### (b) The durable acknowledgement posture

Every public mutation store has a journal storage. That includes the default, which is held in memory and does not
survive process restart. After the server returns an acknowledgement, Store records the receipt, any
pending alias or tombstone, and the `ACKED` execution phase in one journal transaction. Only after
it commits does Store adopt the result, apply effects, and finalize retirement.

If the server accepts a push before the local acknowledgement commits, the intent remains `INFLIGHT`.
A later drain can resend the same immutable generation and key. Durable storage preserves that replay.

Once `ACKED` is committed, recovery resumes adoption, effects, and retirement without calling
`MutationServer.push` again for that generation. The steps after the acknowledgement can repeat
conservatively after a failure, but the accepted write is not sent twice from that durable phase.

As a result, design mutation endpoints to treat a repeated idempotency key as the same request.
This covers the window after the remote accepts the write and before the local acknowledgement transaction commits.

### (c) The API surface

The entry point is the `mutationStore` factory, which takes required inputs and has a builder
without an overlay. Key recovery that is safe across restarts is a resolver required at compile
time.

### (d) Parked work and retained history

A `PARKED` intent remains durable and appears in `MutationStore.deadLetters()`. It is not
automatically retried. Its client sequence can pin the retirement high water mark, so later
completed work does not make all older history eligible for confirmed pruning. Storage can
continue growing behind that gap.

Inspect the dead letter and retain the codec versions needed to read existing history before
changing the application. Correcting future writes does not retire an already parked intent.
The alpha exposes no discard or requeue API for parked work. Recovery that requires changing
that intent needs a journal migration specific to the application. Normal drain retries do not
provide it. An `ACKED` adoption failure is a different state: recovery resumes its stored
acknowledgement without pushing that generation again.

### (e) Installation identity

Every push carries a client ID, `MutationPush.clientId`, and every idempotency key starts with it,
followed by the intent's client sequence. Retirement checkpoints carry the same ID. Servers should
scope deduplication and retirement watermarks to that ID.

The journal owns the ID. On first use, a store adopts the single client row already in its journal
storage. When the storage holds no client row, the store generates a random UUID and writes its
client row in the same transaction, so every later store opened over that storage adopts it.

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
and `isStale = false` unconditionally. On an overlay frame, only `refreshing` is live. A
spinner driven by `isStale` never fires for a pending write. Drive the
indicator for a pending write off the origin and narrate the `OVERLAY` → `SOT` flip.

**`Store.get` is unprojected.** Overlays apply only to `stream`, so an optimistic mutation is
invisible to `get`. `get` is a point read of committed truth. To observe your own optimistic write,
observe `stream`.

## 10. Kotlin floor

The `store6` line requires **Kotlin 2.3**. The floor is raised only in minor releases and with notice.

Every published `core` variant (JVM, Android, JS, wasmJs, and each native target) declares
`org.jetbrains.kotlin:kotlin-stdlib:2.3.20`.
