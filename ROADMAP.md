# Store 6 roadmap

This page lists what each Store 6 release contains and when it is planned. Dates are targets, except
for a release marked as released. For API tiers, the deprecation cycle, and the release cadence, see
[STABILITY.md](./STABILITY.md).

## Release train

| Release | Target | Contents |
|---|---|---|
| 6.0.0-alpha01 | Released 2026-12-21 | The read core, mutations, and the first adapters and integrations. |
| 6.0.0-alpha02 | Released 2026-12-24 | The devtools and the drain scheduler. |
| 6.0.0-alpha03 | Released 2026-12-26 | Ways to discard or requeue a write that the store no longer sends, one transaction for an accepted write, and refetching for open `MaxAge` streams. |
| 6.0.0-alpha04 | January 2027 | The Swift package for iOS and macOS apps, with reads and offline writes. |
| 6.0.0-beta01 | Q1 to Q2 2027 | Core API freeze candidate and Store 5 interop. |
| 6.0.0 | Q3 2027 | Stable core, testing, adapters, Store 5 interop, and BOM. |
| 6.1 | After 6.0.0 | First review of mutations for graduation to stable. |
| 6.3 | After 6.0.0 | Target for mutations graduation to stable. |

### 6.0.0-alpha01: released 2026-12-21

| Artifact | Contents |
|---|---|
| `store6-core`, `store6-testing` | The engine and its conformance kit. |
| `store6-mutations` | The write path: journal, drain, rebase, conflict stack, restart replay. |
| `store6-mutations-sqldelight`, `store6-mutations-testing` | Journal storage backed by SQLDelight, and the journal and mutator contract kits. |
| `store6-mutations-conflicts` | Ready made conflict merge policies. |
| `store6-sqldelight`, `store6-room`, `store6-compose` | Persistence and UI adapters. |
| `store6-graphql`, `store6-realtime` | GraphQL fetcher integration and bindings from server messages onto stores. |
| `store6-paging-androidx` | Paging 3 interop. |
| `store6-opentelemetry` | An OpenTelemetry sink for JVM and Android. |
| `store6-ktor` | A Ktor fetcher kit. |
| `store6-file` | Persistence backed by files. |
| `store6-bom` | Version alignment for the fifteen libraries. |

Every artifact except `store6-core` and `store6-bom` is experimental. The
[stability table](STABILITY.md) lists the tier of each artifact.

Not in alpha01: the devtools artifacts (`store6-devtools`, `store6-devtools-inspector`), the drain
scheduler (`store6-mutations-drain`, `store6-mutations-drain-meeseeks`), and the Swift package.

### 6.0.0-alpha02: released 2026-12-24

This release adds four experimental artifacts to the alpha01 artifacts:

| Artifact | Contents |
|---|---|
| `store6-devtools` | A telemetry logger, and a monitor that keeps its state in memory. |
| `store6-devtools-inspector` | A Compose Multiplatform inspector for the monitor. |
| `store6-mutations-drain` | The drain coordinator, a scheduler that runs while the process is alive, and optional iOS helpers. |
| `store6-mutations-drain-meeseeks` | A drain scheduler for Android, iOS, JVM, and JS that uses Meeseeks. |

`store6-bom` aligns the versions of all nineteen libraries. For the full list of changes, see the
[changelog](CHANGELOG.md).

Not in alpha02: the Swift package and Store 5 interop.

### 6.0.0-alpha03: released 2026-12-26

This release adds no artifacts. It changes the alpha02 artifacts:

- An app can discard or requeue a write that is in `deadLetters()`.
- An app can set the dispatcher and the parent scope of a mutation store.
- A mutation store saves an accepted value, its metadata, and the journal's record of that save in
  one transaction when the SQLDelight adapters share a driver.
- An open stream with `Freshness.MaxAge` fetches again when its value gets older than the bound.

For the full list of changes, see the [changelog](CHANGELOG.md).

Not in alpha03: the Swift package and Store 5 interop.

### 6.0.0-alpha04: target January 2027

This release adds the [Swift package](store6-swift/README.md) for iOS and macOS apps, with reads and
offline writes. An app adds it with Swift Package Manager, by the URL of this repository.

Not in alpha04: Store 5 interop.

### 6.0.0-beta01: target Q1 to Q2 2027

- beta01 is the core API freeze candidate. From beta01 forward, no core change breaks source
  compatibility without an RC reset.
- Atomicity on the mutation acknowledgement path.
- Store 5 interop with migration lint.

### 6.0.0: target Q3 2027

- Core, testing, the adapters, Store 5 interop, and the BOM are in the stable tier.
- Paging stays a supported experimental artifact.
- The migration guides from Store 5 and from Store 4 ship with 6.0.0.
- Store 5 moves to maintenance that ships only fixes. Its end of life date is published with 6.0.0.

### After 6.0.0

Mutations stay experimental past 6.0.0. The first graduation review is at 6.1, and the target for
graduation to stable is roughly 6.3. No date triggers graduation. For the criteria, see
[STABILITY.md](STABILITY.md#mutations).

## Cadence

Alphas ship at least monthly from 6.0.0-alpha01. Each release's notes name the next release's target
month. For the full policy, see [STABILITY.md](./STABILITY.md#cadence).

## Contributing

- To report a behavior you did not expect, open an issue on this repository. The conformance suite under
  [`core/src/commonTest`](core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core/)
  specifies the behavior Store guarantees.
- To ask a question, use the [#store](https://kotlinlang.slack.com/archives/C06007Z01HU) channel on
  Kotlin Slack.
