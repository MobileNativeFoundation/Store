# Task map

This map lists the Store 6 documentation pages for each task. Pick the row that fits, read its pages, then write code. The other references in this skill cover Room, SQLDelight, Compose, and Swift without network access.

## Check the version first

The linked pages describe one release at a time, and the [quickstart](https://store.mattramotar.dev/llms/store6/quickstart.md) names it. Before you rely on a page:

1. Find the Store 6 version that the project resolves. Look in the version catalog, build files, and lockfiles.
2. If it differs from the release that the quickstart names, check every spelling against the public API dump at the tag for the project's version. For `store6-core` at `6.0.0-alpha01`, the dump is <https://raw.githubusercontent.com/MobileNativeFoundation/Store/v6.0.0-alpha01/core/api/jvm/core.api>. For another artifact, drop `store6-` from the artifact id to get the module name, and use `<module>/api/jvm/<module>.api`. For declarations that are not on the JVM, use `<module>/api/<module>.klib.api`.
3. A `SNAPSHOT` version has no tag. Use the `store6` branch, which can be newer than the snapshot.

If a link inside a page returns 404 on `store.mobilenativefoundation.org`, keep the path and change the host to `store.mattramotar.dev`.

## Pages by task

| Task | Pages |
| --- | --- |
| First store | [quickstart](https://store.mattramotar.dev/llms/store6/quickstart.md), [important-defaults](https://store.mattramotar.dev/llms/store6/important-defaults.md), [key-design](https://store.mattramotar.dev/llms/store6/key-design.md), [concepts/read-contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md) |
| Keys, freshness, and invalidation | [key-design](https://store.mattramotar.dev/llms/store6/key-design.md), [concepts/freshness](https://store.mattramotar.dev/llms/store6/concepts/freshness.md), [invalidate-vs-clear](https://store.mattramotar.dev/llms/store6/invalidate-vs-clear.md) |
| Fetchers, retries, and conditional requests | [guides/fetchers](https://store.mattramotar.dev/llms/store6/guides/fetchers.md), [concepts/errors](https://store.mattramotar.dev/llms/store6/concepts/errors.md) |
| Persistence | [guides/persistence](https://store.mattramotar.dev/llms/store6/guides/persistence.md), [room](https://store.mattramotar.dev/llms/store6/room.md) or [sqldelight](https://store.mattramotar.dev/llms/store6/sqldelight.md) |
| UI collection and store lifetime | [compose](https://store.mattramotar.dev/llms/store6/compose.md), [concepts/memory-and-lifecycle](https://store.mattramotar.dev/llms/store6/concepts/memory-and-lifecycle.md), [guides/swift](https://store.mattramotar.dev/llms/store6/guides/swift.md) for iOS |
| Paging | [paging](https://store.mattramotar.dev/llms/store6/paging.md) |
| GraphQL operations or server push | [graphql](https://store.mattramotar.dev/llms/store6/graphql.md), [realtime](https://store.mattramotar.dev/llms/store6/realtime.md) |
| Mutation setup | [mutations](https://store.mattramotar.dev/llms/store6/mutations.md), [mutations/quickstart](https://store.mattramotar.dev/llms/store6/mutations/quickstart.md), [mutations/mutators](https://store.mattramotar.dev/llms/store6/mutations/mutators.md), [mutations/server](https://store.mattramotar.dev/llms/store6/mutations/server.md) |
| Pending writes in the UI, conflicts, and provisional ids | [mutations/pending-write-ui](https://store.mattramotar.dev/llms/store6/mutations/pending-write-ui.md), [mutations/conflicts](https://store.mattramotar.dev/llms/store6/mutations/conflicts.md), [mutations/aliases](https://store.mattramotar.dev/llms/store6/mutations/aliases.md) |
| Writes that survive a restart | [mutations/journal-storage](https://store.mattramotar.dev/llms/store6/mutations/journal-storage.md), [mutations/drain-and-restart](https://store.mattramotar.dev/llms/store6/mutations/drain-and-restart.md), [mutations/inspection](https://store.mattramotar.dev/llms/store6/mutations/inspection.md) |
| Writes sent in the background | [mutations/background-work](https://store.mattramotar.dev/llms/store6/mutations/background-work.md), [meeseeks](https://store.mattramotar.dev/llms/store6/meeseeks.md) |
| Tests | [guides/testing](https://store.mattramotar.dev/llms/store6/guides/testing.md), [mutations/testing](https://store.mattramotar.dev/llms/store6/mutations/testing.md) for mutations |
| Logging, inspection, and custom extensions | [guides/devtools](https://store.mattramotar.dev/llms/store6/guides/devtools.md), [guides/extending](https://store.mattramotar.dev/llms/store6/guides/extending.md) |
| API tiers and supported targets | [stability](https://store.mattramotar.dev/llms/store6/stability.md), [concepts/api-tiers](https://store.mattramotar.dev/llms/store6/concepts/api-tiers.md), [platforms](https://store.mattramotar.dev/llms/store6/platforms.md) |

`store6-devtools`, `store6-devtools-inspector`, `store6-mutations-drain`, and `store6-mutations-drain-meeseeks` need `6.0.0-alpha02` or later. Their API dumps also exist at the `v6.0.0-alpha01` tag, so check that Maven Central has the artifact before you add it.
