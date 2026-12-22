# compose

Every spelling below is verified against the `v6.0.0-alpha01` tag. Package `org.mobilenativefoundation.store6.compose`. Callers need `@OptIn(ExperimentalStoreApi::class)`.

## Entry points

All four are `@ExperimentalStoreApi` and `@Composable`, compiled in `commonMain`.

| Receiver | Signature | Returns |
| --- | --- | --- |
| `Store<K, V>` | `collectAsState(key, freshness = Freshness.CachedOrFetch, valueEquivalence = { a, b -> a == b })` | `State<StoreResult<V>>` |
| `Flow<StoreResult<V>>` | `collectAsStoreState(initial = StoreResults.loading(), valueEquivalence = { a, b -> a == b })` | `State<StoreResult<V>>` |
| `Store<K, V>` | `collectAsStateWithLifecycle(key, freshness = Freshness.CachedOrFetch, lifecycleOwner = LocalLifecycleOwner.current, minActiveState = Lifecycle.State.STARTED, valueEquivalence = { a, b -> a == b })` | `State<StoreResult<V>>` |
| `Flow<StoreResult<V>>` | `collectAsStoreStateWithLifecycle(initial = StoreResults.loading(), lifecycleOwner = LocalLifecycleOwner.current, minActiveState = Lifecycle.State.STARTED, valueEquivalence = { a, b -> a == b })` | `State<StoreResult<V>>` |

On targets without a UI host that populates `LocalLifecycleOwner`, pass `lifecycleOwner` explicitly (or use `collectAsState` / `collectAsStoreState`).

```kotlin
val result by store.collectAsState(key)
val result by store.collectAsStateWithLifecycle(key)
```

## UI for the four kinds

Never merge kinds. Handle every `StoreResult` kind. `Success`, `Failure`, and `ReadResult` do not exist.

| Kind | Fields | UI |
| --- | --- | --- |
| `Loading` | none | no servable value yet |
| `Data` | `value`, `origin`, `age`, `isStale`, `refreshing` | render the value |
| `Revalidated` | `age` | keep the value on screen |
| `Error` | `error`, `servedStale` | show the error over the value, or alone if there is none |

```kotlin
when (result) {
    is StoreResult.Loading -> { /* placeholder */ }
    is StoreResult.Data -> { /* value, origin, isStale, refreshing */ }
    is StoreResult.Revalidated -> { /* keep the value on screen */ }
    is StoreResult.Error -> { /* error, servedStale */ }
}
```

A `State` can drop frames, so do not remember the last `Data` from it. An `Error` that arrives in the same UI frame as `Data` hides that `Data`, and a quick failure after a clear hides the `Loading` that removed the value. Fold the `Flow` into your own UI state with `runningFold`, build that flow once in a view model or in `remember`, and collect it:

- `Data`: keep the value and clear any error.
- `Loading`: forget the value. The policy withholds it or it was removed, and the result does not say which.
- `Revalidated`: keep the value and clear any error. It confirms the current value and does not carry it. If you hold no value, because `MaxAge` or `MustBeFresh` withheld it, read it with `get(key, Freshness.LocalOnly)`. Treat a `StoreException` from that call as no value. Skip this read in a mutation store, where no value means a pending delete.
- `Error`: keep the value and show the error over it. If you hold no value, show the error alone.

## Skipping equal `Data`

`StoreResult` types have identity equality (no `equals` override). These two `@ExperimentalStoreApi` helpers apply the same structural rule:

| API | Role |
| --- | --- |
| `Flow<StoreResult<V>>.skipEqualData(valueEquivalence = { a, b -> a == b })` | drops only consecutive `Data` frames that are structurally equal |
| `storeResultMutationPolicy(valueEquivalence = { a, b -> a == b })` | the same rule for Compose `State` (`SnapshotMutationPolicy<StoreResult<V>>`) |

The structural comparison on `Data` covers `origin`, `isStale`, `refreshing`, and `value`. It excludes `age`. `Loading` / `Revalidated` / `Error` always pass.

## Stability conf

Copy the shipped snippet (`compose/stability/store6-stability.conf`) into the app module as `store6-stability.conf`:

```
org.mobilenativefoundation.store6.core.*
org.mobilenativefoundation.store6.core.seam.*
```

```kotlin
composeCompiler {
    stabilityConfigurationFiles.add(
        layout.projectDirectory.file("store6-stability.conf"),
    )
}
```

What it changes: the Compose compiler treats those types as stable, for example when strong skipping is off. `StoreResult` keeps identity equality, so a composable that receives one still skips only for the same instance. Strong skipping works without the snippet.

## Flow vs State

A `State` is a conflated container and can drop events. Code that handles `Revalidated` / `Error` as events must collect the `Flow` (optionally with `skipEqualData`):

```kotlin
store.stream(key)
    .skipEqualData()
    .collect { result -> /* four-kind when */ }
```
