# Store 6 roadmap

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/roadmap

Markdown: https\://store.mobilenativefoundation.org/llms/store6/roadmap.md

Source kind: source-synced; source path: ROADMAP.md

Source revision: 232eb2c08664f907276442957b58d531ebe25e90

This page lists what each Store 6 release contains and when it is planned. Dates are targets. For
API tiers, the deprecation cycle, and the release cadence, see [STABILITY.md](https://store.mobilenativefoundation.org/llms/store6/stability.md).

## Release train

| Release       | Target        | Contents                                                           |
| ------------- | ------------- | ------------------------------------------------------------------ |
| 6.0.0-alpha01 | Q4 2026       | The read core, mutations, and the first adapters and integrations. |
| 6.0.0-beta01  | Q1 to Q2 2027 | Core API freeze candidate, the Swift facade, and Store 5 interop.  |
| 6.0.0         | Q3 2027       | Stable core, testing, adapters, Store 5 interop, and BOM.          |
| 6.1           | After 6.0.0   | First review of mutations for graduation to stable.                |
| 6.3           | After 6.0.0   | Target for mutations graduation to stable.                         |

### 6.0.0-alpha01: target Q4 2026

| Artifact                                                  | Contents                                                                         |
| --------------------------------------------------------- | -------------------------------------------------------------------------------- |
| `store6-core`, `store6-testing`                           | The engine and its conformance kit.                                              |
| `store6-mutations`                                        | The write path: journal, drain, rebase, conflict stack, restart replay.          |
| `store6-mutations-sqldelight`, `store6-mutations-testing` | Journal storage backed by SQLDelight, and the journal and mutator contract kits. |
| `store6-mutations-conflicts`                              | A pack of conflict strategies.                                                   |
| `store6-sqldelight`, `store6-room`, `store6-compose`      | Persistence and UI adapters.                                                     |
| `store6-graphql`, `store6-realtime`                       | GraphQL fetcher integration and bindings from server messages onto stores.       |
| `store6-paging-androidx`                                  | Paging 3 interop.                                                                |
| `store6-opentelemetry`                                    | An OpenTelemetry sink for JVM and Android.                                       |
| `store6-ktor`                                             | A Ktor fetcher kit.                                                              |
| `store6-file`                                             | Persistence backed by files.                                                     |
| `store6-bom`                                              | Version alignment for the fifteen libraries.                                     |

Every artifact except `store6-core` and `store6-bom` is experimental. The
[stability table](https://store.mobilenativefoundation.org/llms/store6/stability.md) lists the tier of each artifact.

Not in alpha01: the devtools artifacts (`store6-devtools`, `store6-devtools-inspector`), the drain
scheduler (`store6-mutations-drain`, `store6-mutations-drain-meeseeks`), and the Swift facade.

### 6.0.0-beta01: target Q1 to Q2 2027

* beta01 is the core API freeze candidate. From beta01 forward, no core change breaks source
  compatibility without an RC reset.
* Atomicity on the mutation acknowledgement path.
* The Swift Package Manager facade.
* Store 5 interop with migration lint.

### 6.0.0: target Q3 2027

* Core, testing, the adapters, Store 5 interop, and the BOM are in the stable tier.
* Paging stays a supported experimental artifact.
* The migration guides from Store 5 and from Store 4 ship with 6.0.0.
* Store 5 moves to maintenance that ships only fixes. Its end of life date is published with 6.0.0.

### After 6.0.0

Mutations stay experimental past 6.0.0. The first graduation review is at 6.1, and the target for
graduation to stable is roughly 6.3. No date triggers graduation. For the criteria, see
[STABILITY.md](https://store.mobilenativefoundation.org/docs/store6/stability#mutations).

## Cadence

Alphas ship monthly from 6.0.0-alpha01. Each release's notes name the next release's target month.
For the full policy, see [STABILITY.md](https://store.mobilenativefoundation.org/docs/store6/stability#cadence).

## Contributing

* To report a behavior you did not expect, open an issue on this repository. The conformance suite under
  [`core/src/commonTest`](https://github.com/MobileNativeFoundation/Store/tree/store6/core/src/commonTest/kotlin/org/mobilenativefoundation/store6/core)
  specifies the behavior Store guarantees.
* To ask a question, use the [#store](https://kotlinlang.slack.com/archives/C06007Z01HU) channel on
  Kotlin Slack.
