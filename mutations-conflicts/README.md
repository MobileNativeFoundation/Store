# mutations-conflicts

This artifact provides canned conflict merge policies. You register each policy with one line
inside the existing `conflicts { }` block of `mutationStore`.

From 6.0.0-alpha05, no entry point needs an opt in. In earlier releases, every public entry point is
`@ExperimentalStoreApi`. See [STABILITY.md](../STABILITY.md).

## Install

`store6-mutations-conflicts` is on Maven Central. Import the BOM to keep it on the same version as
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
        val commonMain by getting {
            dependencies {
                implementation(project.dependencies.platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha03"))
                implementation("org.mobilenativefoundation.store:store6-mutations-conflicts")
            }
        }
    }
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-mutations-conflicts:6.0.0-alpha03`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds) in the quickstart.

The module uses the full Store6 convention of 12 targets: Android, JVM, `iosArm64`,
`iosSimulatorArm64`, `iosX64`, `macosArm64`, `watchosArm64`, `tvosArm64`, JS, WasmJS,
`linuxX64`, and `mingwX64`.

The following examples use a `Note` type that the application defines, with `title`, `body`, and
`updatedAtEpochMillis` fields.

## `serverWins`

`serverWins()` keeps the recaptured authoritative state for every conflict that it resolves. The
resolution is the same as with no merge policy. Only a policy needs a copy of the authoritative
value, so the two differ when the store can't make that copy:

- The value codec can't encode the authoritative value and decode it again. With `serverWins()`, as
  with every policy, the intent moves to `deadLetters()`. With no merge policy, the server wins.
  With or without a policy, later writes for that key move to `deadLetters()` while the codec can't
  encode and decode the stored value.
- A clear of the key overlaps the refresh, which is the read that recaptures the authoritative
  value, and the refresh finds no value. With `serverWins()`, as with every policy, the store reads
  again. After three such reads in one drain, the refresh fails and the intent remains retryable in
  `REFRESH_REQUIRED`. With no merge policy, the server wins after one read.

| base | mine | theirs | Resolution |
| --- | --- | --- | --- |
| any | any | any | `ServerWins` |

```kotlin
private fun <K : StoreKey> MutationStoreBuilder<K, Note>.installServerWins() {
    conflicts {
        serverWins()
    }
}
```

## `clientWins`

`clientWins()` reasserts the same local presence after every conflict, including
`Retry(Absent)` for a deletion.

| base | mine | theirs | Resolution |
| --- | --- | --- | --- |
| any | P | any | `Retry(mine)` |
| any | A | any | `Retry(Absent)` |

A retry converges when the next generation's precondition, built from the recapture after the
barrier, matches server state at the next push. Repeated conflicts remain subject to the bound on
unchanged conflicts described under [Shared semantics](#shared-semantics).

```kotlin
private fun <K : StoreKey> MutationStoreBuilder<K, Note>.installClientWins() {
    conflicts {
        clientWins()
    }
}
```

## `lastWriteWins`

`lastWriteWins()` compares the stamps returned by `writtenAt` when both sides are present.
`base` does not participate. The biases for an absent side default to `THEIRS`.

| mine | theirs | Resolution |
| --- | --- | --- |
| P | P | `writtenAt(mine) > writtenAt(theirs)` resolves `Retry(mine)`. Otherwise, the resolution is `ServerWins`. Ties go to the server. |
| A | P | `onMineAbsent`: `THEIRS` resolves `ServerWins`. `MINE` resolves `Retry(Absent)`, which pushes the deletion again. |
| P | A | `onTheirsAbsent`: `THEIRS` resolves `ServerWins`, and the entity stays deleted. `MINE` resolves `Retry(mine)`, which recreates the entity. |
| A | A | `ServerWins`. There is nothing to contend. |

With a bare `lastWriteWins { ... }` call, the last write wins when both sides are present, and
the server wins otherwise.

> **Warning:** Assign a fresh stamp in every projector for a local write. A projector that copies
> the base's stamp produces stamps that never exceed the server's, and `mine` must be strictly
> newer to win, so the policy silently degrades and the server wins every conflict.

The following projector shows what to avoid. It copies the base's stamp through the routine
`copy(title = ...)` shape:

```kotlin
update(
    id = "rename-note",
    version = 1,
    codec = RenameNoteCodec,
    stales = { key, _ -> StaleSet(keys = setOf(key), namespaces = emptySet()) },
) { note, rename ->
    note.copy(title = rename.title)
}
```

The following registration writes the fresh stamp that the caller supplies into each projected
value.

```kotlin
private fun <K : StoreKey> noteMutators(): MutatorRegistry<K, Note> =
    mutatorRegistry {
        update(
            id = "rename-note",
            version = 1,
            codec = RenameNoteCodec,
            stales = { key, _ ->
                StaleSet(keys = setOf(key), namespaces = emptySet())
            },
        ) { note, rename ->
            note.copy(
                title = rename.title,
                updatedAtEpochMillis = rename.freshStampEpochMillis,
            )
        }
    }

private fun <K : StoreKey> MutationStoreBuilder<K, Note>.installLastWriteWins() {
    conflicts {
        lastWriteWins { note -> note.updatedAtEpochMillis }
    }
}
```

## `threeWayMerge`

`threeWayMerge()` owns the presence matrix. When both sides are present, it delegates the value
merge to the function that you supply. The biases for an absent side default to `THEIRS`.

| base | mine | theirs | Resolution |
| --- | --- | --- | --- |
| any | P | P | `Retry(Present(merge(baseOrNull, mine, theirs)))`, where `baseOrNull` is the base value when base is `Present`, or `null` when base is `Absent` (both sides created independently). |
| any | A | P | `onMineAbsent`: `THEIRS` resolves `ServerWins`. `MINE` resolves `Retry(Absent)`. |
| any | P | A | `onTheirsAbsent`: `THEIRS` resolves `ServerWins`. `MINE` resolves `Retry(mine)`. |
| any | A | A | `ServerWins`. There is nothing to contend. |

```kotlin
private fun <K : StoreKey> MutationStoreBuilder<K, Note>.installThreeWayMerge() {
    conflicts {
        threeWayMerge { base, mine, theirs ->
            theirs.copy(
                title = if (base == null || mine.title != base.title) mine.title else theirs.title,
                body = if (base == null || mine.body != base.body) mine.body else theirs.body,
                updatedAtEpochMillis =
                    maxOf(mine.updatedAtEpochMillis, theirs.updatedAtEpochMillis),
            )
        }
    }
}
```

## `mergeFields`

`mergeFields()` applies a three way merge of selected fields when both sides are present. The
biases for an absent side and `onBothChanged` default to `THEIRS`.

| base | mine | theirs | Resolution |
| --- | --- | --- | --- |
| any | P | P | Merge registered fields and resolve `Retry(Present(canvas))`. |
| any | A | P | `onMineAbsent`: `THEIRS` resolves `ServerWins`. `MINE` resolves `Retry(Absent)`. |
| any | P | A | `onTheirsAbsent`: `THEIRS` resolves `ServerWins`. `MINE` resolves `Retry(mine)`. |
| any | A | A | `ServerWins`. There is nothing to contend. |

For each registered field, `m = get(mine)`, `t = get(theirs)`, and `b = get(base)` when
base is P:

| base | Field comparison | Resolution |
| --- | --- | --- |
| P | `m == b` | Keep `t`. |
| P | `m != b && t == b` | Apply `set(canvas, m)`. |
| P | `m != b && t != b && m == t` | Keep `t`. |
| P | `m != b && t != b && m != t` | The field is contested. |
| A | `m == t` | Keep `t`. |
| A | `m != t` | The field is contested. |
| any | Contested with a field combiner | Apply `set(canvas, combine(baseOrNull, m, t))`. |
| any | Contested without a field combiner | `onBothChanged`: `THEIRS` keeps `t`. `MINE` applies `set(canvas, m)`. |

> **Warning:** Register every field that the application mutates locally. `mergeFields` resolves
> every unregistered field to `theirs`. If you omit a locally mutated field, the merge silently
> surrenders that field's local edit.

The following registration shows what to avoid. It registers `title` but omits the locally
mutated `body` field:

```kotlin
mergeFields {
    field(
        get = Note::title,
        set = { note, title -> note.copy(title = title) },
    )
}
```

```kotlin
private fun <K : StoreKey> MutationStoreBuilder<K, Note>.installFieldMerge() {
    conflicts {
        mergeFields {
            field(
                get = Note::title,
                set = { note, title -> note.copy(title = title) },
            )
            field(
                get = Note::body,
                set = { note, body -> note.copy(body = body) },
                combine = { _, mine, theirs -> "$mine\n$theirs" },
            )
            field(
                get = Note::updatedAtEpochMillis,
                set = { note, stamp -> note.copy(updatedAtEpochMillis = stamp) },
                combine = { _, mine, theirs -> maxOf(mine, theirs) },
            )
        }
    }
}
```

## Shared semantics

- Policies, and the `writtenAt`, `merge`, `get`, `set`, and `combine` functions that you supply,
  must be pure and deterministic. A merge can execute again for the same conflict after a
  crash or after a retry transaction rolls back.
- On round one, `base` is the initial frozen capture and `mine` is the projector's outcome.
  On later rounds, `base` is the recapture from the previous `Retry` and `mine` is that
  resolution's value. `theirs` is each round's fresh recapture after the barrier.
- A policy that produces `Retry` parks after three consecutive conflicted generations with the
  same server timestamp/ETag pair. Receipts with `serverMeta = null` compare equal. A server
  whose conflict metadata changes every time never trips this bound. A `ServerWins` result
  does not push again and does not contribute another receipt.
- `ServerWins` retires the intent and terminally marks its pending invalidation effects
  `SKIPPED` (`MutationEffectSkipped`).
- An affirmative `Retry` remains a `Retry` even when its merged value equals `theirs`.
- A policy that throws parks the intent with kind `CONFLICT` and detail `"merge-failed"`.
- The authoritative value must survive a round trip through the registered value codec,
  because `theirs` is a copy. If it doesn't, the store doesn't call the policy, and it parks the
  intent with kind `CODEC` and detail `"conflict-server-value-codec"`.
- Every returned `Retry` value must survive a round trip through the registered value codec. If
  the codec rejects it, the intent remains retryable in `REFRESH_REQUIRED`, and the store emits
  `MutationFailed` with the kind `CODEC`. `drain(key)` also throws the failure. `drain()` continues
  with other namespaces.
- Do not mutate policy inputs or returned values. Inputs are engine copies, and returned
  values are encoded into the durable attempt and later decoded as equivalent copies.

## Observability

The pack adds no conflict callback. Collect the mutation store's existing advisory events and
select `MutationConflictObserved`:

```kotlin
store.events.collect { event ->
    if (event is MutationConflictObserved) {
        println("${event.mutationId}: generation ${event.generation}")
    }
}
```

Events are advisory and best effort. They can drop under buffer pressure, and they replay no
history to new collectors or after restart. For the durable inspection record, use
`pendingWrites()` for active intents and `deadLetters()` for parked intents. Do not treat events
as an audit log.
