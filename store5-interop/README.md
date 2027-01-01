# store5-interop

This module, published as `store6-store5-interop`, lets an app move from Store 5 to Store 6 one screen
at a time. A Store 6 store can reuse the fetcher and the source of truth that you wrote for Store 5,
and code that expects a Store 5 `Store` can read from the Store 6 store.

Every public declaration is `@ExperimentalStoreApi`. See [STABILITY.md](../STABILITY.md).

## Install

`store6-store5-interop` is planned for 6.0.0-alpha05. Until that release, use the `6.0.0-SNAPSHOT`
version. See [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds).

```kotlin
implementation("org.mobilenativefoundation.store:store6-store5-interop:6.0.0-SNAPSHOT")
```

The artifact needs Store 5.1.0 or later, and Gradle upgrades an older Store 5 version to it. It
supports the targets of Store 5: Android, JVM, `iosArm64`, `iosSimulatorArm64`, `iosX64`, `linuxX64`,
JS, and WasmJS.

## Move a store

In this example, `userFetcher` is a Store 5 `Fetcher<Int, NetworkUser>`, and `userTable` is a Store 5
`SourceOfTruth<Int, UserRow, User>`.

```kotlin
data class UserKey(val id: Int) : StoreKey {
    override val namespace = StoreNamespace("users")
    override fun canonicalId() = id.toString()
}

val users: Store<UserKey, User> = store {
    fetcher(userFetcher.asStore6Fetcher(key = UserKey::id, value = { network -> User(network.name) }))
    persistence(
        userTable.asStore6SourceOfTruth(
            namespace = StoreNamespace("users"),
            key = UserKey::id,
            local = { user -> UserRow(user.name) },
        ),
    )
}

// Pass this to the code that still uses Store 5.
val oldUsers: org.mobilenativefoundation.store.store5.Store<Int, User> = users.asStore5Store(::UserKey)
```

Replace the Store 5 store with `oldUsers` and delete its `StoreBuilder` code. Do not keep both stores.
Each has its own memory, so a value that one store fetches would not reach the memory of the other.

`asStore5Store` returns a `Store`, which has no write functions. For code that needs a Store 5
`MutableStore`, use [store5-interop-mutations](../store5-interop-mutations/README.md).

## Check the source of truth first

The source of truth must meet these requirements:

- Rows are equal if their content is equal, as in a data class. If two reads of an unchanged row are not
  equal, for example because the class has an array field, the adapter compares the results of `local`. An
  open stream then shows a change in a field that `local` drops only after the next write of the key. If
  the results of `local` are not equal either, the store can fetch again after each emission of the reader.
- Saving one key does not change the rows of other keys. A column that shows the last write of the whole
  table does that, and two open streams then fetch again and again.
- Only one Store 6 store uses the source of truth. Open streams of the same key in two such stores can
  fetch again and again.
- If the reader returns rows from a cache, the cache is updated within 100 milliseconds of a write.
  Otherwise an open stream can fetch again and again.
- The reader emits `null` if there is no row.
- `delete` and `deleteAll` are passed to `SourceOfTruth.of`. Store 5 ignores a delete without them, and
  the row comes back with the next read.
- It holds the rows of one namespace. A key of another namespace fails with `IllegalArgumentException`.

A row can read back different from the value that was written, for example because a column rounds a
field or because the reader adds data from another table. An open stream can then show the written value
for a moment before it shows the row. If the row is the same as before the write, or if the key is written
again within that time, it shows the written value until about 100 milliseconds after the last write.

If the reader returns no row after a write, for example because its query hides it, the stream keeps the
written value. It can therefore also miss a deletion by other code in the first 100 milliseconds after a
write. If the data in the other table changes later, the stream shows that and also starts a fetch, as
after every change by other code.

Do not add a value to the row that changes without a write, such as the current time. Each time the reader
emits a row with another time, the store can fetch again.

The adapter runs one write or delete at a time.

## Differences from Store 5

For code that reads through `asStore5Store`:

- Store 6 does not know the age of a row that Store 5 saved. The first read of such a row returns it
  and also starts a fetch. By default, Store 6 keeps ages in memory only, so this happens again after
  each start of the app. To prevent that, pass a bookkeeper that saves them to `bookkeeper` in the
  `store` block. The [Room](../room/README.md), [SQLDelight](../sqldelight/README.md) and
  [file](../file/README.md) modules each have one.
- If other code changes a row while a stream of its key is open, the stream emits the change and also
  starts a fetch. The fetched value then replaces the change. Store 5 does not fetch in this case.
- `cached(key, refresh = true)` marks the value as stale for every reader. Other open streams of the
  key therefore refresh too. If the fetch fails, the next read fetches again. If the request starts
  while a fetch of the key runs, Store 6 fetches once more after it.
- After `clear`, every open stream that is allowed to fetch does so again and saves the new value. In
  Store 5, a stream that already fetched does not. On logout, cancel the streams before you call
  `clear`.
- A request made with `StoreReadRequest.skipMemory` can still return a value from memory, because
  Store 6 always reads through its memory.
- When a value is in memory, a cached read of Store 5 emits it from memory and again from the source of
  truth. Store 6 emits it once.
- If the Store 5 fetcher emits nothing, `fresh(key)` emits the local value with the origin `Fetcher`
  and then `NoNewData`. Store 5 emits `NoNewData` first, and then the value with the origin `Cache` or
  `SourceOfTruth`.
- `StoreReadResponseOrigin.Fetcher.name` is always `null`.
- `clear` throws `StoreException` if the source of truth fails. Its `cause` is the exception of
  the source of truth, or an `IllegalStateException` if the source of truth timed out.

For the fetcher:

- Each fetch uses the first result of the Store 5 fetcher and stops collecting its flow. If your
  fetcher emits a series of values, such as messages from a socket, use
  [realtime](../realtime/README.md) for them.
- The Store 5 `Validator` is not adapted. In code that you move to Store 6, pass `Freshness.MaxAge` to
  `stream` or `get` to limit the age of a value.

## Find the remaining Store 5 calls

The Android artifact adds checks to Android lint that report Store 5 calls and name what replaces
them in Store 6. They need Android Gradle plugin 8.11 or later. With versions 8.7 to 8.10, lint does
not report `get` and `fresh`, and it can miss a `write`. With older versions, lint runs none of the
checks and reports `ObsoleteLintCustomCheck` instead. If that fails your build, disable that ID.

| Lint ID | Reported calls |
| --- | --- |
| `Store5Build` | `StoreBuilder.from`, `MutableStoreBuilder.from`, `SourceOfTruth.of`, `Validator.by`, and the functions of `Fetcher` that create one, such as `Fetcher.of` |
| `Store5Read` | `get`, `fresh`, and the functions that create a `StoreReadRequest`, such as `StoreReadRequest.cached` |
| `Store5Write` | `write` on a `MutableStore`, and `stream` with write requests |

Lint does not report other uses of Store 5, such as code that handles a `StoreReadResponse`, or
references to these functions, such as `StoreReadRequest.Companion::localOnly`.

The checks report information, not warnings, so they do not fail a build that sets
`warningsAsErrors`. To make lint stricter for a part that you have moved, or to turn a check off, set
its severity:

```kotlin
android {
    lint {
        error += "Store5Build"
        disable += "Store5Write"
    }
}
```

In a Kotlin Multiplatform module, apply the `com.android.kotlin.multiplatform.library` and
`com.android.lint` plugins. Lint then checks `commonMain` and `androidMain`, but not the source sets
that Android does not compile, such as `iosMain`. In a module with the older `com.android.library`
plugin, lint checks `androidMain` and not `commonMain`.

With `com.android.kotlin.multiplatform.library`, the `lint` block for these checks belongs inside
`kotlin { android { } }`. In Android Gradle plugin 8.11, the inner block is named `androidLibrary`. A
`lint` block at the top level of the file has no effect on them.
