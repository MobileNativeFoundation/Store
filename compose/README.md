# compose

This module integrates Store 6 with Compose Multiplatform. Everything here is `@ExperimentalStoreApi`.
The seam it consumes is a freeze candidate and is not frozen. See [STABILITY.md](../STABILITY.md).

## Entry points

- `Store.collectAsState(key, freshness)` returns `State<StoreResult<V>>`. It starts at `Loading`,
  restarts only when structural identity (namespace/canonicalId/freshness) changes, and is on all targets.
- `Flow<StoreResult<V>>.collectAsStoreState(initial)` is the variant for a flow.
- `Store.collectAsStateWithLifecycle(...)` and `collectAsStoreStateWithLifecycle(...)` gate
  collection on the lifecycle through `repeatOnLifecycle`, on all targets. They need a `LifecycleOwner`. On
  targets with no UI host that populates `LocalLifecycleOwner`, pass one explicitly.
- `skipEqualData()` and `storeResultMutationPolicy()` provide structural skipping for stateIn/ViewModel
  flows and custom state holders.

## Recomposition discipline

`StoreResult` types deliberately have identity equality. This module skips recomposition by
comparing the value/origin/isStale/refreshing of `Data` structurally. It excludes `age`, which
advances every emission. It never merges results across kinds. That mirrors the engine's
`conflateLatestData` rule, where the latest result of a kind wins and results never merge across
kinds. `Revalidated` is a lifecycle signal: `conflateLatestData` never conflates it away in
favor of another kind. For a blocked collector, a newer `Revalidated` supersedes an older queued
one, so the kind itself is never lost. This module is stricter. `Loading`, `Revalidated`, and
`Error` always pass, and the module drops only consecutive `Data` frames that are structurally equal.
To consume `Revalidated` or `Error` as events, collect the Flow, not a State.

## Stability configuration for consumers

Strong skipping (default since Kotlin 2.0.20) compares unstable parameters by instance. This
module's state holders keep instances stable across equal frames, so skipping works with no extra
setup. To make store types compare as stable values instead, which lets the compiler skip
on equal *content* instead of equal *instance*, add the shipped snippet
(`stability/store6-stability.conf`, reproduced below) to your app module:

    composeCompiler {
        stabilityConfigurationFiles.add(
            layout.projectDirectory.file("store6-stability.conf"),
        )
    }

    // store6-stability.conf  (mirror of the shipped file)
    org.mobilenativefoundation.store6.core.*
    org.mobilenativefoundation.store6.core.seam.*

CI verifies this exact snippet against a tiered probe of core public types on every PR. With the
snippet applied, every probed core type resolves as stable. That includes the types declared as
interfaces (`StoreResult`, `Freshness`, `StoreKey`, `StoreMeta`, `StoreError`) and the generic
`StoreResult.Data<V>`. Without the snippet, they resolve as `unstable` and the CI gate fails.

The Compose compiler plugin does not register `composeCompiler.stabilityConfigurationFiles` as a
Gradle task input, and the stability reports it emits are an undeclared output. This module's build
scripts compensate with `inputs.file(...)` and by opting the demo compilations out of the build
cache, so that editing the conf always emits a matching report again. If you rely on your own
checks that read the reports, do the same.

## Demo

`./gradlew :compose-demo:run` runs the demo. It shows a refreshing spinner over content, a STALE
badge, and an error shown with stale data, against a fake fetcher whose latency and failure you
can toggle.

## Install

`store6-compose` is on Maven Central. Import the BOM to keep it on the same version as
`store6-core`:

```kotlin
repositories {
    mavenCentral()
    google()
}
```

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
            implementation("org.mobilenativefoundation.store:store6-compose")
        }
    }
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-compose:6.0.0-alpha01`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds) in the quickstart.
