<img src=".github/images/hero-light.svg" width="100%"/>

# Store6

[![codecov](https://codecov.io/gh/MobileNativeFoundation/Store/branch/main/graph/badge.svg)](https://app.codecov.io/gh/MobileNativeFoundation/Store/tree/main)

> **Store 6 is a prerelease.** The latest stable release is Store 5.1.0. Its code and README are on the
> [`5.1.x`](https://github.com/MobileNativeFoundation/Store/tree/5.1.x) branch.

## Store 6

Store 6 is a Kotlin Multiplatform library for reading and writing data that lives in more than one
place: a network, a local database, and memory. You describe a key and a fetcher. Store shares one
fetch among concurrent requests for the same key, tracks staleness, handles invalidation, and bounds
engine residency with a `maxIdleKeys` LRU.

The default persistence keeps its records in memory and is unbounded. Install a persistent source
of truth and bookkeeper when key cardinality can grow without limit.

Store 6 uses `store6-core`, `store6-testing`, `store6-mutations`, and the other Store 6 artifacts
in the `org.mobilenativefoundation.store` group. You can use it alongside Store 5 for the whole
6.x major.

**Status: 6.0.0-alpha04.** The Store 6 artifacts are on Maven Central.

### Install

Add `store6-core` from Maven Central:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("org.mobilenativefoundation.store:store6-core:6.0.0-alpha04")
}
```

To use more than one Store 6 artifact, import `store6-bom` and leave the versions off. The BOM
pins all 19 Store 6 libraries of a release to the same version:

```kotlin
dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha04"))
    implementation("org.mobilenativefoundation.store:store6-core")
    implementation("org.mobilenativefoundation.store:store6-sqldelight")
    testImplementation("org.mobilenativefoundation.store:store6-testing")
}
```

The [quickstart](./docs/store6/quickstart.md#install) shows the same snippets for a Kotlin
Multiplatform `commonMain` source set, lists every artifact in the BOM, and explains how to use
`6.0.0-SNAPSHOT` builds.

Before you adopt the alpha, note two things about mutations:

- **Mutations are experimental.** `store6-mutations` is a separate artifact, and every public symbol
  is `@ExperimentalStoreApi`.
- **Push endpoints must be idempotent.** Store records `ACKED` durably before it adopts the server
  echo. If a crash happens before that record is durable, Store can send the push again with the
  same idempotency key, so endpoints must treat it as the same request. Recovery after process
  death requires durable journal storage, and the default journal is in memory.

For API tiers, see [STABILITY.md](./STABILITY.md). For planned work, see [ROADMAP.md](./ROADMAP.md).
The [platform matrix](docs/store6/platforms.md) lists the targets of each artifact.

iOS and macOS apps without Kotlin code can use Store through the
[Swift package](./store6-swift/README.md). It is not on Maven Central. An app adds it with Swift
Package Manager, by the URL of this repository.

---

#### Documentation

The Store 6 guides and API reference are at [store.mattramotar.dev](https://store.mattramotar.dev/docs/store6/overview).
The Store 5 documentation is at [store.mobilenativefoundation.org](https://store.mobilenativefoundation.org).

#### Get started

1. To build your first Store, start with the [Quickstart](https://store.mattramotar.dev/docs/store6/quickstart).
2. To learn what `stream` and `get` return, read [the read contract](https://store.mattramotar.dev/docs/store6/concepts/read-contract).
3. To create, update, and delete data, read the [Mutations overview](https://store.mattramotar.dev/docs/store6/mutations).
4. To move an app from Store 5, read [Migrate from Store 5](https://store.mattramotar.dev/docs/store6/migration/from-store5).

#### Get help

Ask questions in the [#store](https://kotlinlang.slack.com/archives/C06007Z01HU) channel on the official Kotlin Slack.

#### Contribute

To contribute, see the [Contributing Guidelines](CONTRIBUTING.md).

#### Backed by

<div style="display: flex; align-items: center; gap: 20px;">
    <img src=".github/images/mobile-native-foundation.png" width="200"/>
    <img src=".github/images/kotlin-foundation.png" width="200"/>
</div>

#### License

```text
Copyright (c) 2024 Mobile Native Foundation.
Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
```
