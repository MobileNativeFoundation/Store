# Introduction

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/overview

Markdown: https\://store.mobilenativefoundation.org/llms/store6/overview\.md

Source kind: site-authored; source path: content/docs/store6/overview\.mdx

Typed Kotlin Multiplatform reads with explicit origins, freshness, and failure states.

[Build your first store](https://store.mobilenativefoundation.org/llms/store6/quickstart.md)

[Review Important Defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md)

Store 6 coordinates network, persistence, and memory through one read contract. Start with a fetcher, then add only the persistence and projections your application needs.

**Store with a fetcher**

```kotlin
val users = store<UserKey, User> {
  fetcher { key -> FakeApi.getUser(key.id) }
}
```

## Why Store 6?

Data that lives in a network, a local database, and memory needs coordination. Your app has to
know which copy is fresh, which boundary failed, and what a screen renders while a fetch is in
flight. Store 6 puts that coordination behind one typed read contract, so you don't rebuild it for
every endpoint.

You describe a key and a fetcher. Store shares one fetch among concurrent requests for the same
key, tracks staleness, handles invalidation, and bounds idle engines. The `store6-*` artifacts can sit
next to Store 5 for the whole 6.x major, so you can migrate one screen at a time.

Store 6 has these primary areas:

* **Core reads** (`store6-core`): the `stream` and `get` read contract, with explicit
  [origins, freshness, and failure states](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md).
* **Mutations** (`store6-mutations`, experimental): the
  [journaled write path](https://store.mobilenativefoundation.org/llms/store6/mutations.md) with optimistic overlays and acknowledgements.
* **Integrations**: [Room](https://store.mobilenativefoundation.org/llms/store6/room.md) and [SQLDelight](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md)
  persistence adapters, and the [Compose](https://store.mobilenativefoundation.org/llms/store6/compose.md) extensions.
* **Migration**: [move from Store 5 one screen at a time](https://store.mobilenativefoundation.org/llms/store6/migration/from-store5.md)
  while both versions coexist.

## Start here

Choose the guide for what you need to add next.

* **Build your first store**

  Build a Store with a fetcher and make the first read.

  [Quickstart](https://store.mobilenativefoundation.org/llms/store6/quickstart.md)

* **Important Defaults**

  See the freshness and failure behavior you get with zero configuration.

  [Important Defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md)

* **Read contract**

  Choose stream or point reads and interpret origins and lifecycle state.

  [Read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md)

* **Fetchers and persistence**

  Add the two seams most applications need after the first store.

  [Fetchers](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md) · [Persistence](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md)

* **Mutations** (Experimental)

  Adopt the journaled write path and its acknowledgement contract.

  [Mutations](https://store.mobilenativefoundation.org/llms/store6/mutations.md)

* **Migrate from Store 5**

  Move one Store 5 screen at a time while both major lines coexist.

  [Migration guide](https://store.mobilenativefoundation.org/llms/store6/migration/from-store5.md)

## Modules and targets

API tier and target coverage are separate. An experimental module can publish many targets. An
adapter runs only where its database runtime is available.

Read the [Stability](https://store.mobilenativefoundation.org/llms/store6/stability.md) policy and [API tiers](https://store.mobilenativefoundation.org/llms/store6/concepts/api-tiers.md) guidance for these classifications.

| Module                      | API tier     | Release          | Targets                                                                                                                                | Notes                                                    |
| --------------------------- | ------------ | ---------------- | -------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------- |
| `store6-core`               | Stable track | alpha01          | Canonical 12                                                                                                                           | The API is not frozen until the beta01 freeze candidate. |
| `store6-testing`            | Experimental | alpha01          | Canonical 12                                                                                                                           |                                                          |
| `store6-mutations`          | Experimental | alpha01          | Canonical 12                                                                                                                           |                                                          |
| `store6-compose`            | Experimental | alpha01          | Canonical 12                                                                                                                           |                                                          |
| `store6-sqldelight`         | Experimental | alpha01          | Canonical 12 artifacts. Drivers run on Android, JVM, Apple, Linux, and Windows. On JS and Wasm, the adapter compiles but does not run. |                                                          |
| `store6-room`               | Experimental | alpha01          | Android, JVM, iosArm64, iosSimulatorArm64, macosArm64, watchosArm64, tvosArm64, and linuxX64.                                          |                                                          |
| `store6-devtools`           | Experimental | alpha02 (target) | Canonical 12                                                                                                                           |                                                          |
| `store6-devtools-inspector` | Experimental | alpha02 (target) | Inspector 8                                                                                                                            |                                                          |

Canonical 12: Android, JVM, iosArm64, iosSimulatorArm64, iosX64, macosArm64, watchosArm64, tvosArm64, JS, WasmJS, linuxX64, and mingwX64.

Inspector 8: Android, JVM, iosArm64, iosSimulatorArm64, iosX64, macosArm64, JS, and WasmJS.

Browse the [store6-core API reference](https://store.mobilenativefoundation.org/reference/store6-core/index.html) for the core surface.

## Community

* [Community resources](https://store.mobilenativefoundation.org/docs/community/overview): talks and interviews about Store.
* [GitHub](https://github.com/MobileNativeFoundation/Store): issues and discussions.

## llms.txt

[/llms.txt](https://store.mobilenativefoundation.org/llms.txt) indexes the Store 6 documentation. Each page also has a Markdown version,
and [/llms-full.txt](https://store.mobilenativefoundation.org/llms-full.txt) holds every guide in one file. To choose context or install
the Store 6 skills, see [Agents and LLMs](https://store.mobilenativefoundation.org/llms/store6/agents/overview.md).
