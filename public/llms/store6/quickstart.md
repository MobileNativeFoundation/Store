# Quickstart

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/quickstart

Markdown: https\://store.mobilenativefoundation.org/llms/store6/quickstart.md

Source kind: source-synced; source path: docs/store6/quickstart.md

Source revision: d12bafa9f39d40e4af966a316dc1bd6ca444d4c1

> Store 6 is in alpha. The latest release is **6.0.0-alpha03**, on Maven Central. APIs can change
> before the beta01 freeze candidate.

Store needs two things from you: a key that identifies what you want, and a fetcher that knows how
to fetch it. Store shares requests that are in flight, serves resident values, and tracks staleness.
`maxIdleKeys` bounds idle engine residency. The default source of truth and bookkeeper keep their
entries in memory, and they retain the entries for distinct keys for the lifetime of the Store.
Configure persistent implementations when the number of distinct keys can grow without limit.

## Install

Store 6 artifacts use the group `org.mobilenativefoundation.store` and are on Maven Central. Add
`store6-core`:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("org.mobilenativefoundation.store:store6-core:6.0.0-alpha03")
}
```

In a Kotlin Multiplatform module, declare it in `commonMain`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("org.mobilenativefoundation.store:store6-core:6.0.0-alpha03")
        }
    }
}
```

### Align versions with the BOM

When you use more than one Store 6 artifact, import `store6-bom` and leave the versions off. The
BOM pins every Store 6 library of a release to the same version:

```kotlin
dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha03"))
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
            implementation(project.dependencies.platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha03"))
            implementation("org.mobilenativefoundation.store:store6-core")
        }
        commonTest.dependencies {
            implementation("org.mobilenativefoundation.store:store6-testing")
        }
    }
}
```

The 6.0.0-alpha03 BOM covers these 19 libraries. The artifact table in
[STABILITY.md](https://store.mobilenativefoundation.org/llms/store6/stability.md) gives the tier of each one.

| Artifact                          | What it is                                                                         |
| --------------------------------- | ---------------------------------------------------------------------------------- |
| `store6-core`                     | The read engine: `store { }`, `Store`, `StoreResult`, freshness, and invalidation. |
| `store6-testing`                  | Contract kits and test doubles for your sources of truth and bookkeepers.          |
| `store6-sqldelight`               | SQLDelight source of truth and bookkeeper.                                         |
| `store6-room`                     | Room source of truth and bookkeeper.                                               |
| `store6-compose`                  | Compose Multiplatform state holders.                                               |
| `store6-graphql`                  | Fetcher kit for GraphQL operations.                                                |
| `store6-realtime`                 | Bindings from server messages onto stores.                                         |
| `store6-mutations`                | The write path: journal, optimistic overlays, and push.                            |
| `store6-mutations-testing`        | Contract kits for journal storage and mutator purity.                              |
| `store6-mutations-sqldelight`     | SQLDelight storage for the durable mutation journal.                               |
| `store6-mutations-conflicts`      | Ready made conflict merge policies.                                                |
| `store6-paging-androidx`          | AndroidX Paging 3 interop.                                                         |
| `store6-opentelemetry`            | OpenTelemetry telemetry sink (JVM and Android).                                    |
| `store6-ktor`                     | Ktor HTTP fetcher kit.                                                             |
| `store6-file`                     | Filesystem source of truth and bookkeeper.                                         |
| `store6-devtools`                 | Telemetry logger, and a monitor that keeps its state in memory.                    |
| `store6-devtools-inspector`       | Compose Multiplatform inspector for the monitor.                                   |
| `store6-mutations-drain`          | Drains queued writes on a new write or a scheduler activation.                     |
| `store6-mutations-drain-meeseeks` | Schedules drains through Meeseeks (Android, iOS, JVM, and JS).                     |

`store6-core` is on the stable track, and its API is not frozen until the beta01 freeze candidate.
Every other library is experimental. Opt in to `@ExperimentalStoreApi` where you use one.

### Use snapshot builds

Between releases, maintainers can publish a `6.0.0-SNAPSHOT` build to the Maven Central snapshot
repository. Snapshots are not published automatically, so a current snapshot might not exist. A
snapshot can change or disappear at any time. To try one, add the repository and use
`6.0.0-SNAPSHOT` as the version:

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/")
}
```

## Create a store in five lines

These five lines create a store and read from it.

```kotlin
val users = store<UserKey, User> {
    fetcher { key -> FakeApi.getUser(key.id) }
}

users.stream(UserKey("1")).collect { result -> render(result) }
val user = users.get(UserKey("2"))
```

The last two lines show the calls in their simplest form. The next section has a complete program
with the full `stream` and `get` call sites.

## The whole program

This program is the `quickstart` module of the repository. To run it from a checkout, use
`./gradlew :quickstart:run`.

The supporting declarations are the key, the model, and a fake service:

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
another inside that namespace. For key design, see [Keys and Namespaces](https://store.mobilenativefoundation.org/llms/store6/key-design.md).

The `main` function builds the store, collects two results, and reads one value:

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

* `Loading`: Store has no value yet that it can serve under the read policy.
* `Data`: a value. Its `origin` (`FETCHER`, `SOT`, `MEMORY`, or `OVERLAY`) tells you where the value
  came from. `Data` also tells you whether the value is stale or refreshing.
* `Revalidated`: the server reported that nothing changed. Store emits this result with the age of
  the resident value instead of a redundant `Data` frame.
* `Error`: Store could not produce or refresh a value, for example because a fetch or a persistence
  operation failed. `servedStale` tells you whether Store served a stale value before the error.

The `take(2)` call is what ends this program. `stream` is an unbounded flow that stays live for as
long as you collect it. The example takes the first two frames, `Loading` and then `Data`, and
stops. In an app, you collect for the lifetime of the screen instead, and you call `close()` on the
store when you are done with it.

Continue with [the read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md) for result and failure
semantics, then [freshness policies](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md) for choosing how each read
uses resident and fetched data.

## Write path (experimental)

> **Warning**
>
> **Experimental.** `store6-mutations` is a separate artifact, and every public symbol is
> `@ExperimentalStoreApi`. Add `org.mobilenativefoundation.store:store6-mutations`, on its own or
> through the BOM in [Install](https://store.mobilenativefoundation.org/docs/store6/quickstart#install).
>
> The API of this module can change in any release.

Optimistic writes go through a journal, and Store can queue them while the device is offline. The
default journal is in memory. Recovery after process death requires durable journal storage, such
as [`mutations-sqldelight`](https://github.com/MobileNativeFoundation/Store/tree/store6/mutations-sqldelight). A mutation store implements `Store`, so
the read operations from the earlier sections still work.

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

users.mutate(key, renameRef, Rename("new name"))   // journaled, the only write path
users.drain(key)                                   // push pending intents and adopt each ack
```

A write moves through four stages:

1. **Enqueue offline.** `mutate` appends one intent and returns a mutation id. It pushes nothing.
2. **Show the optimistic value.** `stream(key)` emits `Data(value = optimistic, origin = OVERLAY)`.
3. **Reconnect and acknowledge.** `drain(key)` pushes the pending intents and adopts each
   acknowledgement. For background draining that the OS schedules, see
   [`mutations-drain`](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-drain/README.md).
4. **Confirm.** The server's echo becomes the committed value. An active collector that observes
   proven source adoption stops applying the acknowledged optimistic head. If the app restarts after
   a durable journal recorded that the echo was saved, `stream` shows the value that a durable
   source of truth holds. If the app restarts before that, or if the server answered with a
   different key, `stream` on the original key shows the optimistic value from the durable journal
   until a drain finishes that write. Later writes that are still queued remain projected over the
   confirmed value. The journal retains recovery data until retirement. Adoption does not fetch the
   echo again. Later invalidations, or freshness evidence lost after a restart, an eviction, or a
   change of canonical key, can still cause the read policy to refresh.

Two properties of a mutation store affect how you use it:

* **`runtime()` returns `null` on a mutation store.** A mutation store withholds the raw write
  handle, so every write goes through the journal.
* **A pending write has `origin == OVERLAY`, and `isStale` is not set.** Store never sets `isStale`
  on an overlay frame. Show a "saving…" indicator while the origin is `OVERLAY`, and hide it on any
  other origin. A pending delete emits `Loading` instead of `Data`. See [the stability
  policy](https://store.mobilenativefoundation.org/docs/store6/stability#9-reading-pending-writes-and-staleness). Also, `get` is unprojected:
  overlays apply only to `stream`.

Store records `ACKED` durably before it adopts the server echo, and then it retires the journal
row after adoption and effects. Recovery from durable `ACKED` resumes those steps without another
push. If a crash happens before the acknowledgement receipt is durable, Store can send the same
idempotency key again. This recovery after process death requires durable journal storage. To adopt
the echo and advance the journal in one transaction, see
[the stability policy](https://store.mobilenativefoundation.org/docs/store6/stability#atomic-acknowledgement).

***

The runnable examples are in the `quickstart` and `mutations-quickstart` modules of the repository.
