# Quickstart

> Store 6 is in alpha. The latest release is **6.0.0-alpha01**, on Maven Central. This page
> describes the API as it stands on `store6`. Shapes can change before the beta01 freeze candidate.

Store needs two things from you: a key that identifies what you want, and a fetcher that knows how
to fetch it. Store shares requests that are in flight, serves resident values, and tracks
staleness. `maxIdleKeys` bounds idle engine residency. The default source of truth and bookkeeper
keep their entries in memory, and they retain the entries for distinct keys for the lifetime of the
Store. Configure persistent implementations when key cardinality can grow without limit.

## Install

Store 6 artifacts use the group `org.mobilenativefoundation.store` and are on Maven Central. Add
`store6-core`:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("org.mobilenativefoundation.store:store6-core:6.0.0-alpha01")
}
```

In a Kotlin Multiplatform module, declare it in `commonMain`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("org.mobilenativefoundation.store:store6-core:6.0.0-alpha01")
        }
    }
}
```

### Align versions with the BOM

When you use more than one Store 6 artifact, import `store6-bom` and leave the versions off. The
BOM pins every Store 6 library of a release to the same version:

```kotlin
dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
    implementation("org.mobilenativefoundation.store:store6-core")
    implementation("org.mobilenativefoundation.store:store6-sqldelight")
    testImplementation("org.mobilenativefoundation.store:store6-testing")
}
```

In a Kotlin Multiplatform module, import the BOM through `project.dependencies.platform`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
            implementation("org.mobilenativefoundation.store:store6-core")
        }
        commonTest.dependencies {
            implementation("org.mobilenativefoundation.store:store6-testing")
        }
    }
}
```

The 6.0.0-alpha01 BOM covers these 15 libraries. The artifact table in
[STABILITY.md](../../STABILITY.md) gives the tier of each one.

| Artifact | What it is |
|---|---|
| `store6-core` | The read engine: `store { }`, `Store`, `StoreResult`, freshness, and invalidation. |
| `store6-testing` | Contract kits and test doubles for your sources of truth and bookkeepers. |
| `store6-sqldelight` | SQLDelight source of truth and bookkeeper. |
| `store6-room` | Room source of truth and bookkeeper. |
| `store6-compose` | Compose Multiplatform state holders. |
| `store6-graphql` | Fetcher kit for GraphQL operations. |
| `store6-realtime` | Bindings from server messages onto stores. |
| `store6-mutations` | The write path: journal, optimistic overlays, and push. |
| `store6-mutations-testing` | Contract kits for journal storage and mutator purity. |
| `store6-mutations-sqldelight` | SQLDelight storage for the durable mutation journal. |
| `store6-mutations-conflicts` | Canned conflict merge policies. |
| `store6-paging-androidx` | AndroidX Paging 3 interop. |
| `store6-opentelemetry` | OpenTelemetry telemetry sink (JVM and Android). |
| `store6-ktor` | Ktor HTTP fetcher kit. |
| `store6-file` | Filesystem source of truth and bookkeeper. |

`store6-core` is on the stable track, and its API is not frozen until the beta01 freeze candidate.
Every other library is experimental. Opt in to `@ExperimentalStoreApi` where you use one.

### Use snapshot builds

Between releases, a maintainer can publish a build of `store6` as `6.0.0-SNAPSHOT` to the Maven
Central snapshot repository by dispatching the publishing workflow. Nothing publishes snapshots
automatically, so there might be no current snapshot. A snapshot can change or disappear at any time,
and it has no tag, GitHub Release, or changelog entry. To try one, add the repository and use
`6.0.0-SNAPSHOT` as the version:

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/")
}
```

## Create a store in five lines

The following five lines show the whole idea.

<!-- display: store block verbatim from quickstart/src/main/kotlin/org/mobilenativefoundation/store6/quickstart/Main.kt:50-52, dedent 8 (parity-checked); the stream and get lines are display forms, shapes from Main.kt:55-65, NOT parity-checked -->

```kotlin
val users = store<UserKey, User> {
    fetcher { key -> FakeApi.getUser(key.id) }
}

users.stream(UserKey("1")).collect { result -> render(result) }
val user = users.get(UserKey("2"))
```

The `store { }` block is copied verbatim from a module that this repository compiles and runs in
CI. The last two lines use their simplest form to show the shape of the calls. The next section
shows the exact program that CI runs, with the real `stream` and `get` call sites.

## The whole program

This exact program compiles and runs on every pull request. It is the `quickstart` module, and the
`./gradlew :quickstart:run` step in
[`.github/workflows/store6.yml`](../../.github/workflows/store6.yml) runs it. If the program
breaks, the pull request fails.

The supporting declarations are the key, the model, and a fake service:

<!-- verbatim: quickstart/src/main/kotlin/org/mobilenativefoundation/store6/quickstart/Main.kt:1-39, dedent 0 (parity-checked) -->

```kotlin
package org.mobilenativefoundation.store6.quickstart

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.store

/** Identifies a user by the stable identifier used by the example service. */
private class UserKey(
    /** The user identifier passed to the example service. */
    val id: String,
) : StoreKey {
    /** The namespace shared by user records in the example store. */
    override val namespace: StoreNamespace = StoreNamespace("users")

    /** Returns the service identifier used to distinguish this user from other users. */
    override fun canonicalId(): String = id
}

/** A user record returned by the example service. */
private class User(
    /** The stable identifier assigned to this user. */
    val id: String,

    /** The display name returned by the example service. */
    val name: String,
)

/** Provides deterministic user data for the executable example. */
private object FakeApi {
    /** Returns a user after simulating an asynchronous service call. */
    suspend fun getUser(id: String): User {
        delay(100)
        return User(id, "User $id")
    }
}
```

A `StoreKey` gives Store two things: a `namespace`, which groups related records so you can
invalidate or clear them together, and a `canonicalId()`, which distinguishes one record from
another inside that namespace. Key design is the one skill Store asks you to learn, and it has its
own guide: [Keys and Namespaces](key-design.md).

The `main` function builds the store, collects two results, and reads one value:

<!-- verbatim: quickstart/src/main/kotlin/org/mobilenativefoundation/store6/quickstart/Main.kt:47-67, dedent 0, omit docs:snippet marker comments (parity-checked) -->

```kotlin
public fun main(): Unit =
    runBlocking {
        val users = store<UserKey, User> {
            fetcher { key -> FakeApi.getUser(key.id) }
        }

        users.stream(UserKey("1")).take(2).collect { result ->
            when (result) {
                is StoreResult.Loading -> println("Loading…")
                is StoreResult.Data -> println("Data(name=${result.value.name}, origin=${result.origin})")
                is StoreResult.Revalidated -> println("Revalidated(age=${result.age})")
                is StoreResult.Error -> println("Error(${result.error})")
            }
        }
        println("get: ${users.get(UserKey("2")).name}")
        users.close()
    }
```

## Reading the output

`stream` emits `StoreResult` values, and there are exactly four kinds. When you handle all four,
you handle every case:

- `Loading`: Store has registered demand, and no value is available yet.
- `Data`: a value. It tells you where the value came from through its `origin` (`FETCHER`, `SOT`,
  `MEMORY`, or `OVERLAY`), and whether the value is stale or refreshing. The example prints the
  origin because accurate attribution is part of the contract.
- `Revalidated`: the server reported that nothing changed. Store emits this result with the age of
  the resident value instead of a redundant `Data` frame.
- `Error`: a fetch or persistence operation failed. The read policy and the available freshness
  evidence determine whether Store serves a resident value before the error.

The `take(2)` call is what ends this program. `stream` is an unbounded flow that stays live for as
long as you collect it. The example takes the first two frames, `Loading` and then `Data`, and
stops. In an app, you collect for the lifetime of the screen instead, and you call `close()` on the
store when you are done with it.

Continue with [the read contract](/docs/store6/concepts/read-contract) for result and failure
semantics, then [freshness policies](/docs/store6/concepts/freshness) for choosing how each read
uses resident and fetched data.

## Write path (experimental)

> **Experimental.** `store6-mutations` is a separate artifact, and every public symbol is
> `@ExperimentalStoreApi`. Add `org.mobilenativefoundation.store:store6-mutations`, on its own or
> through the BOM in [Install](#install).
>
> The following snippet uses the current API surface and matches the implementation. The module is
> still experimental, so shapes can change in any release.

Optimistic writes go through a journal, and Store can queue them while the device is offline. The
default journal is in memory. Recovery after process death requires durable journal storage, such
as [`mutations-sqldelight`](../../mutations-sqldelight/). A mutation store implements `Store`, so
the read operations from the earlier sections still work.

<!-- Source anchors: MutationStore.kt (mutationStore factory), MutatorRegistry.kt (sugars),
MutationsWalkingSkeletonTest.kt (the end-to-end tracer). -->

```kotlin
@OptIn(ExperimentalStoreApi::class)   // required: the whole module is experimental
val users = mutationStore(
    registry = registry,
    server = server,
    // Restart-safe key recovery is compile-time required. For keys reconstructible from the
    // identity pair, the resolver is one line:
    keyResolver = MutationKeyResolver { identity -> UserKey(identity.canonicalId) },
    valueCodecVersion = 1,
    valueCodec = userJsonCodec,
) {
    fetcher { key -> api.load(key) }
}

users.mutate(key, renameRef, Rename("new name"))   // journalled — the only write path
users.drain(key)                                   // push pending intents and adopt each ack
```

A write moves through four stages:

1. **Enqueue offline.** `mutate` appends one intent and returns a mutation id. It pushes nothing.
2. **Show the optimistic value.** `stream(key)` emits `Data(value = optimistic, origin = OVERLAY)`.
3. **Reconnect and acknowledge.** `drain(key)` pushes the pending intents and adopts each
   acknowledgement. For background draining that the OS schedules, see
   [`mutations-drain`](../../mutations-drain/README.md).
4. **Confirm.** The server's echo becomes the committed value. An active collector that observes
   proven source adoption stops applying the acknowledged optimistic head. Later writes that are
   still queued remain projected over the echo. The journal retains recovery data until
   retirement. Adoption does not fetch the echo again. Later invalidations, or freshness evidence
   lost after a restart, an eviction, or a change of canonical key, can still cause the read policy
   to refresh.

Two properties of a mutation store are deliberate design decisions:

- **`runtime()` returns `null` on a mutation store.** The `null` withholds the raw write handle,
  which is the way the library lets you write around the journal. Every consumer write stays
  journalled, and no second path can commit a value that the journal never saw.
- **A pending write has `origin == OVERLAY`, and `isStale` is not set.** Store never sets `isStale`
  on an overlay frame, because an optimistic value is new. Drive a "saving…" indicator from the
  origin, and narrate the change from `OVERLAY` to `SOT`. For the full consumer guidance, see
  [the stability policy](../../STABILITY.md#9-reading-pending-writes-and-staleness). Also,
  `get` is unprojected: overlays apply only to `stream`.

The alpha records `ACKED` durably before it adopts the server echo, and then it retires the journal
row after adoption and effects. Recovery from durable `ACKED` resumes those steps without another
push. If a crash happens before the acknowledgement receipt is durable, Store can send the same
idempotency key again. This recovery after process death requires durable journal storage. See
[the stability policy](../../STABILITY.md#mutations).

---

The runnable examples live in this checkout's `quickstart` and `mutations-quickstart` modules.
