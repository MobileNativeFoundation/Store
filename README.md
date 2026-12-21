<img src=".github/images/hero-light.svg" width="100%"/>

# Store6

[![codecov](https://codecov.io/gh/matt-ramotar/Store6/branch/store6/graph/badge.svg?token=OUZ4TB2VXW)](https://app.codecov.io/gh/matt-ramotar/Store6/tree/store6)

## Store 6

Store 6 is a Kotlin Multiplatform library for reading and writing data that lives in more than one
place: a network, a local database, and memory. You describe a key and a fetcher. Store shares one
fetch among concurrent requests for the same key, tracks staleness, handles invalidation, and bounds
engine residency with a `maxIdleKeys` LRU.

Every default behavior has a name and a conformance test that you can read. The default persistence
keeps its records in memory and is unbounded by design. Install a persistent source of truth and
bookkeeper when key cardinality can grow without limit.

Store 6 is the next major line. It uses `store6-core`, `store6-testing`, `store6-mutations`, and the
other Store 6 artifacts in the `org.mobilenativefoundation.store` group, and you can use it alongside
Store 5 for the whole 6.x major.

**Status: 6.0.0-alpha01, the first alpha.** The Store 6 artifacts are on Maven Central.

### Install

Add `store6-core` from Maven Central:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("org.mobilenativefoundation.store:store6-core:6.0.0-alpha01")
}
```

To use more than one Store 6 artifact, import `store6-bom` and leave the versions off. The BOM
pins all 15 Store 6 libraries of a release to the same version:

```kotlin
dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
    implementation("org.mobilenativefoundation.store:store6-core")
    implementation("org.mobilenativefoundation.store:store6-sqldelight")
    testImplementation("org.mobilenativefoundation.store:store6-testing")
}
```

The [quickstart](./docs/store6/quickstart.md#install) shows the same snippets for a Kotlin
Multiplatform `commonMain` source set, lists every artifact in the BOM, and explains how to use
`6.0.0-SNAPSHOT` builds.

Before you adopt the first alpha, note two things about mutations:

- **Mutations are experimental.** `store6-mutations` is a separate artifact, and every public symbol
  is `@ExperimentalStoreApi`. The experimental tier applies to the whole artifact. Mutation APIs
  never sit inside a stable artifact behind an annotation.
- **Mutations acknowledge in two durable steps.** The acknowledgement path is not transactional. It
  records `ACKED` durably before it adopts the server echo, and it retires the journal row last.
  Recovery after process death requires durable journal storage, and the default journal is in
  memory. Recovery from durable `ACKED` resumes adoption and effects without another push. If a
  crash happens before that receipt is durable, Store can send the push again with the same
  idempotency key, so endpoints must treat it as the same request. Atomic acknowledgement across
  the journal and the source is beta01 work.

[STABILITY.md](./STABILITY.md) has the full policy: API tiers, the deprecation cycle, the cadence
commitment, and how you can verify all of it from a released tag. The public roadmap is in
[ROADMAP.md](./ROADMAP.md), and the quickstart is in
[docs/store6/quickstart.md](./docs/store6/quickstart.md).
The [platform matrix](docs/store6/platforms.md) lists declared targets and the scope of completed
verification.
This alpha defers the Swift Package Manager facade. For local development instructions, see
[store6-swift/README.md](./store6-swift/README.md).

---

#### Documentation

Guides, tutorials, and the API reference are at [store.mobilenativefoundation.org](https://store.mobilenativefoundation.org).

#### Get started

1. To build your first Store, start with the [Quickstart](https://store.mobilenativefoundation.org/docs/quickstart).
2. To learn how Store works, read [Store Foundations](https://store.mobilenativefoundation.org/docs/concepts).
3. To support create, read, update, and delete operations, read the advanced guide [Handling CRUD](https://store.mobilenativefoundation.org/docs/use-cases/store5/setting-up-store-for-crud-operations).

#### Get help

Ask questions in the [#store](https://kotlinlang.slack.com/archives/C06007Z01HU) channel on the official Kotlin Slack.

#### Contribute

Store has a community of contributors, and contributions of all kinds are welcome. To get involved, see the [Contributing Guidelines](CONTRIBUTING.md).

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
