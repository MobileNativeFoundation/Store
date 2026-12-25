# Durable journal

The default journal, `InMemoryMutationJournalStorage`, loses every queued write when the process ends. `SqlDelightMutationJournalStorage` keeps them in SQLite. Use it even if the app stores its values with Room. The journal then has its own SQLite file.

## All three parts must be durable

| Part | Without it, after a restart |
| --- | --- |
| Journal | Queued writes are gone. |
| Source of truth, through `persistence(...)` | An `update` that was not tried before the restart has no value to change. It stays queued, and it blocks later writes to that key until something fetches the value. |
| `bookkeeper(...)` | The confirmed value has no etag or age, so `request.baseMeta` is null for a write prepared after the restart. |

## Set up the journal

```kotlin
dependencies {
    implementation("org.mobilenativefoundation.store:store6-mutations-sqldelight") // version from store6-bom
    implementation("app.cash.sqldelight:android-driver:2.1.0") // iOS: native-driver, JVM: sqlite-driver
}
```

The storage takes a `SqlDriver` and a `Transacter` for the same database. The journal creates its own tables, so a database that holds only the journal needs an empty schema and no `.sq` files:

```kotlin
object JournalSchema : SqlSchema<QueryResult.Value<Unit>> {
    override val version: Long = 1
    override fun create(driver: SqlDriver): QueryResult.Value<Unit> = QueryResult.Unit
    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ): QueryResult.Value<Unit> = QueryResult.Unit
}

@OptIn(ExperimentalStoreApi::class)
fun journalStorage(driver: SqlDriver): MutationJournalStorage =
    SqlDelightMutationJournalStorage(
        driver = driver,
        transacter = object : TransacterImpl(driver) {},
    )
```

Create the driver in platform code:

| Platform | Driver |
| --- | --- |
| Android | `AndroidSqliteDriver(JournalSchema, context, "users-journal.db")` |
| iOS | `NativeSqliteDriver(JournalSchema, "users-journal.db")` |
| JVM | `JdbcSqliteDriver("jdbc:sqlite:$path")` |

On iOS, an app that doesn't apply the SQLDelight Gradle plugin links SQLite itself: add `-lsqlite3` to **Other Linker Flags** in Xcode.

Drivers for JS and Wasm are asynchronous, and this storage does not support them. The journal is in memory only on those targets, unless you implement `MutationJournalStorage`.

## Rules

- **One journal database for each mutation store.** On `6.0.0-alpha01`, `drain()` tries to send every write in its journal. If the journal also holds another store's writes, the resolver returns null for their keys, and they move to `deadLetters()` for good. From `6.0.0-alpha02`, the second open store throws `IllegalStateException` on its first read or write, and the first store's writes stay queued.
- **To replace a store, close it before you use the new one.** From `6.0.0-alpha02`, the new store throws `IllegalStateException` until the old one closes. Give the new store the same mutators and an equivalent key resolver.
- **One process for each journal.** Don't open it from an app extension or a second Android process.
- **Give the journal its own driver.** If other code must use the same driver, no other database work can overlap a journal transaction.
- **Construct the storage off the main thread when you can.** The constructor creates or checks the tables on the calling thread. If you register the store in `Application.onCreate`, as [background-drain.md](background-drain.md#android) shows, construct it there, on the main thread.
- **On `6.0.0-alpha01`, call the store off the main thread too.** Journal SQL runs on the thread that calls `mutate` or `drain`, or that starts to collect `stream`. From `6.0.0-alpha02`, it runs on `Dispatchers.IO`, or on the `transactionDispatcher` that you pass to the constructor.
- **Don't call the store in `runBlocking` on the main thread.** From `6.0.0-alpha02`, `mutate` and `drain` can deadlock there with another call on the same store. Until the store has read its journal once, `get`, `stream`, and `pending` can too.

Leave `clientId(...)` unset. The journal then creates a random id for the install and keeps it. A fixed id that every install shares makes the server treat all of them as one client.

## Dead letters

`6.0.0-alpha03` adds two functions that remove a write from `deadLetters()`. On an earlier version, a dead letter stays in the journal.

- `discardDeadLetter(mutationId)` deletes the write. It returns `false` if there is no dead letter with that id.
- `requeueDeadLetter(mutationId)` replaces the write with a new one that has the same mutator, arguments, and key. It returns the new mutation id, or `null` if there is no dead letter with that id. The new write goes to the end of the queue, behind newer writes to the same key, and it needs a drain like any other write.

A requeued write has a new `idempotencyKey`, so the server cannot recognize it as a repeat. Check `acceptance` on the dead letter first:

| `acceptance` | Meaning | `requeueDeadLetter` |
| --- | --- | --- |
| `NOT_ACCEPTED` | The write was never sent, or the server last answered it with a conflict. | Works. |
| `UNKNOWN` | The journal has neither an acknowledgement nor a conflict for the last attempt. | Throws `IllegalStateException` unless you pass `allowDuplicate = true`. Pass it only if applying the write twice is safe. |
| `ACCEPTED` | The server accepted the write, but the store could not use the acknowledgement. | Always throws `IllegalStateException`. Discard the write, and read the key with `Freshness.MustBeFresh`. |

```kotlin
@OptIn(ExperimentalStoreApi::class)
suspend fun retryDeadLetters(users: MutationStore<UserKey, User>) {
    users.deadLetters().forEach { letter ->
        when (letter.acceptance) {
            MutationAcceptance.NOT_ACCEPTED -> users.requeueDeadLetter(letter.mutationId)
            MutationAcceptance.UNKNOWN -> Unit // show it, and let the user decide
            MutationAcceptance.ACCEPTED -> users.discardDeadLetter(letter.mutationId)
        }
    }
}
```

`requeueDeadLetter` also throws `IllegalStateException` when the write's mutator is not registered or its codec cannot decode the stored arguments. The dead letter stays, so you can fix the app and call it again. Fix the cause of the failure before you requeue, because the new write can fail in the same way.

## Sign out

`clearAll()` removes values and keeps the journal. No API removes one queued write from `pendingWrites()`. Give each account its own journal file, for example `journal-<account id>.db`, and on sign out:

1. If `pendingWrites()` is not empty, try once more to send them, or ask the user whether to discard the changes.
2. Stop the triggers. With a coordinator, call `unregister(name)`. Then cancel every job that runs `watch` or `sendQueuedWrites`, and wait for it with `cancelAndJoin()`. A job that still uses the store after step 3 throws `IllegalStateException`.
3. Call `clearAll()`, then `close()` on the store, then close the driver.
4. To discard the unsent writes, delete that account's journal database, including its `-wal` and `-shm` files. To send them after the next sign in, keep it, and open it only for the same account. `clearAll()` removed the confirmed values that a queued `update` changes, so after that sign in, call `get` for each key in `pendingWrites()` before you drain. Ignore `StoreError.Missing`, which a queued `create` causes. With a coordinator, register the new store under the same name and start its jobs again.

## App updates

A queued write can come from an older version of the app.

- Never reuse or remove a mutator `id` while an install can still hold a write with it.
- When the shape of the arguments changes, increase `version` and keep reading the old one in `decode(version, bytes)`. Do the same for the value codec and `valueCodecVersion`.
- A write that cannot be decoded, or whose mutator is missing, moves to `deadLetters()` with the kind `CODEC`.
- From `6.0.0-alpha02`, a write also moves to `deadLetters()` with the kind `CODEC` when the value codec cannot encode the value that the server acknowledged. The failure's `detail` is `ack-value-encode`. The server accepted that write, so do not submit it again. From `6.0.0-alpha03`, its `acceptance` is `ACCEPTED`. The store still shows the value from before the write, and it does not invalidate the keys that the mutator's `stales` function returns. Read the key with `Freshness.MustBeFresh`, or call `invalidate(key)`, to show the server's value. Fix the codec too, because later writes to that key can move to `deadLetters()` until it can encode the server's value.
