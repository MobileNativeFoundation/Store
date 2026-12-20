# Store 6 stability policy

## 1. What this document is

What each Store 6 artifact promises, how an API is allowed to change, how often we ship, and how
you can verify all of it from a released tag. Where a promise is not yet earned, this document says
so rather than rounding up.

It is also the standing answer to [#570][570] on binary compatibility and [#534][534] on a published
roadmap.

Scope: the Store 6 artifacts, effective with the 6.0.0-alpha01 release. Store 5 continues under
its own coordinates, and [§6](#6-migrating-from-store-5) covers living with both.

## 2. API tiers

<a id="tiers"></a>

Store 6 uses three opt-in markers. Each is a real annotation in `core`, and the meaning below
is the one carried in its own KDoc.

| Marker | Means |
|---|---|
| `@ExperimentalStoreApi` | API under active development that **may change or be removed in any release**. Experimental API ships in separate artifacts wherever possible; the marker exists for the cases where an experimental member must live beside stable API. |
| `@DelicateStoreApi` | API that is **stable but easy to misuse** — for example implementing `Store` directly instead of building one through the `store { }` DSL. Opting in asserts that you uphold the documented contract of the marked declaration. |
| `@InternalStoreApi` | API **internal to the Store libraries**. It may change or disappear without notice even in patch releases, and must never be used outside `org.mobilenativefoundation.store` artifacts. |

All three are `RequiresOptIn.Level.ERROR`: you cannot use them by accident. `Store` additionally
carries `@SubclassOptInRequired(DelicateStoreApi::class)`, so implementing the interface yourself is
a deliberate act, not a default.

**Experimental code lives in separate artifacts, never annotation-gated inside a stable one.** When
a capability needs its own release rhythm, it gets its own artifact, and the tier is stated on the
artifact rather than buried in an annotation on a member you have already depended on.

**SemVer is scoped to the stable tier.** A breaking change to an `@ExperimentalStoreApi` surface in
a minor release is not a SemVer violation, because that surface never claimed the guarantee. That is
the whole point of stating the tier on the tin.

## 3. Artifacts and tiers, as of 6.0.0-alpha01

Group coordinates are unchanged: `org.mobilenativefoundation.store`. Every artifact id starts with
`store6-`; Gradle project paths such as `:core` do not. Packages are `org.mobilenativefoundation.store6.*`.

| Artifact | Tier | In 6.0.0-alpha01 |
|---|---|---|
| `store6-core` | Stable-track. The API is **not frozen** until the beta01 freeze candidate. | alpha01 |
| `store6-testing` | Experimental (`@ExperimentalStoreApi`) — every public declaration in the artifact carries the marker today. | alpha01 |
| `store6-sqldelight` | Experimental adapter (`@ExperimentalStoreApi`). Graduates to stable at 6.0.0, having run the contract kit throughout the alpha line. | alpha01 |
| `store6-room` | Experimental adapter, same graduation. | alpha01 |
| `store6-compose` | Experimental adapter, same graduation. | alpha01 |
| `store6-graphql` | Experimental (`@ExperimentalStoreApi`). Fetcher integration for GraphQL operations. | alpha01 |
| `store6-realtime` | Experimental (`@ExperimentalStoreApi`). Server-message bindings onto stores. | alpha01 |
| `store6-mutations` | **Experimental, separate artifact — every public symbol is `@ExperimentalStoreApi`.** See [§8](#mutations). | alpha01 |
| `store6-mutations-sqldelight` | Experimental mutations-family artifact (`@ExperimentalStoreApi`). SQLDelight-backed durable journal storage. | alpha01 |
| `store6-mutations-testing` | Experimental mutations-family artifact (`@ExperimentalStoreApi`). Contract kits for journal storage and mutator purity, plus deterministic crash-test storage. | alpha01 |
| `store6-paging-androidx` | Experimental (`@ExperimentalStoreApi`). Paging 3 interop. The default refresh key restarts from the initial page unless the page closest to the anchor has a previous key. | alpha01 |
| `store6-opentelemetry` | Experimental (`@ExperimentalStoreApi`). Telemetry sink over the OpenTelemetry API; JVM and Android only. | alpha01 |
| `store6-ktor` | Experimental (`@ExperimentalStoreApi`). HTTP fetcher kit. A `304 Not Modified` is adopted only when the request carried exactly the validator the kit wrote; any other 304 is refused as an error. `204` and `205` responses are refused by default (previously they reached `decode`). | alpha01 |
| `store6-file` | Experimental (`@ExperimentalStoreApi`). Filesystem source of truth and bookkeeper. Malformed UTF-16 key components are rejected before any file or mirror change. | alpha01 |
| `store6-mutations-conflicts` | Experimental (`@ExperimentalStoreApi`). Canned conflict merge policies registered in the `conflicts { }` door of `mutationStore`. | alpha01 |
| `store6-bom` | Version alignment only; no API surface of its own. | alpha01 |
| `store6-devtools` | Experimental (`@ExperimentalStoreApi`). | alpha02 (target) |
| `store6-devtools-inspector` | Experimental (`@ExperimentalStoreApi`). | alpha02 (target) |
| `store6-mutations-drain` | Experimental (`@ExperimentalStoreApi`). | alpha02 (target) |
| `store6-mutations-drain-meeseeks` | Experimental (`@ExperimentalStoreApi`). Upstream JVM scheduling fixes and concurrent scheduling uniqueness verification remain required. | alpha02 (target) |
| `store6-swift` | Prerelease Swift facade and local XCFramework workflow. Undeclared Kotlin exceptions in maintenance and closed-store calls require bridge correction before distribution. | Deferred distribution; not an alpha01 Maven artifact. |

Inside `core`, the `org.mobilenativefoundation.store6.core.seam` package contains 15 files for
fetchers, persistence, bookkeeping, clocks, telemetry, overlays, and acknowledgement evidence.
It is a **freeze candidate, not frozen.** Today these types are `@ExperimentalStoreApi`, so
implementing one is an explicit opt-in; that is the exception §2 names, and it is why the seam sits
inside a stable-track artifact rather than shipping separately.

Recompile custom `StoreWriteHandle` and `Overlay` implementations against this version. The
new acknowledgement and adoption-aware projection methods have Kotlin source defaults, but the
JVM build emits abstract interface methods with `DefaultImpls`; previously compiled implementations
do not gain binary compatibility from those defaults. The default acknowledgement implementation
marks stale and applies without confirming freshness or supplying adoption proof.

The candidate-versus-frozen distinction is load-bearing and we state it in two stages deliberately.
A real producer has to exercise a seam end to end before we will call it a candidate. The
`Overlay` and `StoreWriteHandle` surfaces become frozen only once the ack-path atomicity work and
its test matrix are green; if that work misses beta01, those two ship `@ExperimentalStoreApi`
outside the frozen tier and the rest of core freezes on schedule. CI enforces the 15-file list on
every pull request, so the seam cannot grow quietly.

`store5-interop` targets 6.0.0 and is not in alpha01. Passing a module's build does not add it
to the release. A roster change must update the publication manifest, BOM constraints, and
this table together. Deferred artifacts have no alpha01 installation promise; a later release
must name their target and satisfy their validation requirements before distribution.

The [platform matrix](docs/store6/platforms.md) separates declared targets, executed local tests,
compile/artifact checks, independent consumers, and pending release verification.

## 4. Deprecation cycle

<a id="deprecation"></a>

Every removal from the stable tier goes through three stages:

1. **`WARNING` with `ReplaceWith`.** The replacement is mechanical wherever the shape allows it.
2. **`ERROR`, no earlier than two minor releases later.** You get at least two minors of warning
   before your build breaks.
3. **`HIDDEN` at the next major.** Binary compatibility is preserved until then.

**No silent capability drops.** A removed capability gets the same cycle and a migration note. You
should never find out a capability is gone by upgrading.

## 5. Release cadence

<a id="cadence"></a>

**Monthly alphas from 6.0.0-alpha01.** The governing rule is **cut scope, never cadence**: a slip
threatens a release's contents, never its date. If something is not ready, it ships in the next
alpha a month later and the release notes say so.

We will not repeat a 30-month alpha line, and we will not break API in beta again.

Each alpha closes at least one community issue with a link to the named guarantee that resolves it —
a conformance test, not a changelog line. The next alpha's target month is stated in each release's
notes. This document states the policy. Each release states the date.

The public roadmap is at [ROADMAP.md](./ROADMAP.md).

## 6. Migrating from Store 5

Store 5 and Store 6 artifacts live **side by side for the whole 6.x major** in
`org.mobilenativefoundation.store`. You can depend on both in one build and migrate a screen at a
time. There is no flag day.

`store5-interop` is supported for all of 6.x. The 5→6 and 4→6 migration guides are launch
gates for 6.0.0 — they block GA, they are not follow-ups.

## 7. How stability is verified

<a id="verification"></a>

Every claim in this document is checkable from a released tag.

- **`explicitApi()` strict** on every Store 6 library module. Nothing becomes public by omission.
- **Binary-compatibility-validator (0.17.0) with klib validation enabled.** Each module commits a
  JVM `.api` dump and a `.klib.api` dump — for example `core/api/jvm/core.api` and
  `core/api/core.klib.api`. The check runs as part of `build` on every pull request,
  so an unintended ABI change fails CI before review.
- **Generated-Swift dumps diffed on every pull request** across the supported bridges — Obj-C export
  and SKIE today (`core/api/swift/objc`, `core/api/swift/skie`). The bridge set follows
  the Swift Export disposition recorded at the alpha01 cut, so read this as a commitment to the
  mechanism rather than to a fixed list of lanes.
- **ABI dumps are committed at every released tag**, so the surface of any release is diffable from
  the repository without resolving artifacts.
- **The conformance suite is public documentation of what is guaranteed.** The behaviors this
  library promises are named tests you can read:
  [`core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/`](core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/)
  (`*ConformanceTest.kt`). When a release closes one of your issues, the notes link the test, not a
  bullet point.

## 8. Mutations at 6.0.0-alpha01

<a id="mutations"></a>

`store6-mutations` is in the alpha01 floor, not the may-slip list: an app that writes should not
have to wait for a later alpha. The subsections below state what it guarantees.

### (a) The tier

Experimental, in its own artifact, every public symbol `@ExperimentalStoreApi`. The written
graduation criteria are published alongside the 6.0.0-alpha01 release and linked from this section
then; the first review is at 6.1. The target window for graduation to stable is roughly 6.3, and it
is a target rather than a schedule: graduation requires the API unchanged across two consecutive
minors,
crash-matrix and soak lanes green in production-representative apps, and at least three external
production adopters reporting. If those are not met, it stays experimental and the review repeats.
Nothing graduates because a date arrived.

### (b) The durable acknowledgement posture

Every public mutation store has a journal storage, including the in-memory default, which does not
survive process restart. After the server returns an acknowledgement, Store records the receipt, any
pending alias or tombstone, and the `ACKED` execution phase in one journal transaction. Only after
it commits does Store adopt the result, apply effects, and finalize retirement.

If the server accepts a push before the local acknowledgement commits, the intent remains `INFLIGHT`;
a later drain can resend the same immutable generation and key. Durable storage preserves that replay.
This is the same conservative crash-window stance used for reads: prefer doing work twice over
losing it.

Once `ACKED` is committed, recovery resumes adoption, effects, and retirement without calling
`MutationServer.push` again for that generation. Those post-acknowledgement steps may repeat
conservatively after a failure, but the accepted write is not sent twice from that durable phase.

The consequence: design mutation endpoints to treat a repeated idempotency key as the same request.
This covers the remote-acceptance window before the local acknowledgement transaction commits.

### (c) The surface has been reviewed — and stays experimental

The mutations API review ran and ruled the surface (twenty rulings, 2026-08-01): the entry point
is the required-input `mutationStore` factory with an overlay-free builder, restart-safe key
recovery is a compile-time-required resolver, the value state is an explicit presence algebra,
and the persistence a caller installs is retained for the transactional ack-path decorator.
The module remains experimental — shapes can change in any release, and this document still
deliberately freezes no mutations signature into policy prose.

### (d) Parked work and retained history

A `PARKED` intent remains durable and appears in `MutationStore.deadLetters()`. It is not
automatically retried. Its client sequence can pin the retirement high-water mark, so later
completed work does not make all older history eligible for confirmed pruning. Storage can
continue growing behind that gap.

Inspect the dead letter and retain the codec versions needed to read existing history before
changing the application. Correcting future writes does not retire an already parked intent.
The alpha exposes no discard or requeue API for parked work. Recovery that requires changing
that intent needs an application-specific journal migration; normal drain retries do not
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
either reset the journal storage, or drain it and then set `MutationStoreBuilder.clientId` to an
app-supplied value that is unique per installation.

`MutationStoreBuilder.clientId` fixes the ID instead of adopting one. It is required when the
storage holds rows for more than one client ID (without it, the store's first read or write
fails), and setting it over storage that already has a row
for another ID creates that second row, so keep the setter in place from then on. Changing the ID
over storage that still holds pending mutations for the previous ID leaves those mutations
undrained.

A store built on the default in-memory journal storage starts with no client row, so each such
store instance generates a new ID.

## 9. Reading pending writes and staleness

Two affordances that look similar are not, and getting them backwards produces UI bugs that are
hard to trace.

- **A "pending write" affordance keys on `origin == OVERLAY`.**
- **A "stale cache" affordance keys on `isStale`.**

`isStale` is **never set on an `OVERLAY` frame.** Overlay frames are fresh by definition: they are
stamped `age = Duration.ZERO` and `isStale = false` unconditionally, because an optimistic value
genuinely is new — the user just wrote it. On an overlay frame, only `refreshing` is live. So a
spinner driven by `isStale` will never fire for a pending write, and that is intended. Drive the
pending-write indicator off the origin and narrate the `OVERLAY` → `SOT` flip.

**`Store.get` is unprojected.** Overlays apply only to `stream`, so an optimistic mutation is
invisible to `get`. This is a documented consequence of the read contract, not a defect: `get` is a
point read of committed truth. If you need to observe your own optimistic write, observe `stream`.

## 10. Kotlin floor

The `store6` line requires **Kotlin 2.3**, raised only in minor releases and with notice.

The floor is what the published artifacts actually imply, not an aspiration: every published
`core` variant — JVM, Android, JS, wasmJs, and each native target — declares
`org.jetbrains.kotlin:kotlin-stdlib:2.3.20`, and the build sets no `apiVersion` or `languageVersion`
compatibility pin that would lower it. Room 3 is what drove the toolchain here.

[570]: https://github.com/MobileNativeFoundation/Store/issues/570
[534]: https://github.com/MobileNativeFoundation/Store/issues/534
