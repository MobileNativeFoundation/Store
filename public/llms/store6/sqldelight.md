# Store 6 SQLDelight adapter

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/sqldelight

Markdown: https\://store.mobilenativefoundation.org/llms/store6/sqldelight.md

Source kind: source-synced; source path: sqldelight/README.md

Source revision: d12bafa9f39d40e4af966a316dc1bd6ca444d4c1

`sqldelight` persists Store 6 values and durable freshness metadata in one SQLDelight database. The adapter leaves your generated schema unchanged and creates its own four `store6_meta*` sidecar tables when it is constructed.

The Store 6 seam is a freeze candidate and is not frozen. See [STABILITY.md](https://store.mobilenativefoundation.org/llms/store6/stability.md).

## Add Store 6 to an existing schema

### 0. Prerequisites

Use Kotlin 2.3, SQLDelight 2.1.0, a JDK supported by your build, and a synchronous SQLDelight driver. This repository's executable sample uses JDK 11 bytecode and the JDBC SQLite driver.

On Linux, native executables also require the SQLite development package and `pkg-config`.

### 1. Add the adapter

Keep the SQLDelight plugin and the driver for your platform, then add the Store 6 adapter from Maven Central. The BOM keeps it on the same version as `store6-core`:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha03"))
    implementation("org.mobilenativefoundation.store:store6-sqldelight")
    implementation("app.cash.sqldelight:sqlite-driver:2.1.0") // JVM sample
}
```

Without the BOM, write the version on the adapter instead:
`org.mobilenativefoundation.store:store6-sqldelight:6.0.0-alpha03`. For `6.0.0-SNAPSHOT`
builds, see [Use snapshot builds](https://store.mobilenativefoundation.org/docs/store6/quickstart#use-snapshot-builds) in the quickstart.

### 2. Keep your existing schema

No Store 6 columns, queries, or migrations belong in your `.sq` files. The sample starts with this ordinary user table:

```sql
CREATE TABLE user (
  id TEXT NOT NULL PRIMARY KEY,
  name TEXT NOT NULL,
  email TEXT NOT NULL
);

selectById:
SELECT * FROM user WHERE id = ?;

upsert:
INSERT OR REPLACE INTO user(id, name, email) VALUES (?, ?, ?);

deleteById:
DELETE FROM user WHERE id = ?;

deleteAll:
DELETE FROM user;
```

Create or migrate that schema as usual, then construct the adapter. It idempotently creates `store6_meta_schema`, `store6_meta_sequence`, `store6_meta`, and `store6_meta_watermark` itself. The executable sample probes `sqlite_master` and calls `SampleDatabase.Schema.create(driver)` only for a new database.

### 3. Wire generated queries to Store 6

For this schema, `UserKey` implements `StoreKey`, uses `StoreNamespace("users")`, and returns its `id` from `canonicalId()`. `fakeApi` represents your network source, and `fetches` is only a counter for the restart demonstration.

```kotlin
val sot = SqlDelightSourceOfTruth<UserKey, User>(
    driver = driver, transacter = db,
    readQuery = { key -> db.userQueries.selectById(key.id) { id, name, email -> User(id, name, email) } },
    writeRow = { _, user -> db.userQueries.upsert(user.id, user.name, user.email) },
    deleteRow = { key -> db.userQueries.deleteById(key.id) },
    deleteNamespaceRows = { ns -> if (ns.value == "users") db.userQueries.deleteAll() },
    deleteAllRows = { db.userQueries.deleteAll() },
)
val store = store<UserKey, User> {
    fetcher { key -> fakeApi.user(key.id).also { fetches++ } }
    persistence(sot)
    bookkeeper(SqlDelightBookkeeper(driver, db))
}
```

Follow four rules:

1. **Round trip:** after `writeRow(key, value)` returns, `readQuery(key)` must return the equivalent `value`.
2. **One driver:** `driver`, `transacter`, every generated query, every mutation callback, and `SqlDelightBookkeeper` must address the same database through the same `SqlDriver`. Sharing one driver is what makes each update of a value and its metadata atomic. Construct both adapters before you expose the driver to concurrent work, because sidecar schema setup is synchronous. Afterward, adapter reads and transactions that share that driver are serialized. In a mutation store, you can also construct `SqlDelightMutationJournalStorage` with the same `SqlDriver` object. Store then saves an accepted value, its metadata, and the journal's record of that save in one transaction. If the app already has a journal in another database, its queued writes stay there, so send them before you change the driver. See [the stability policy](https://store.mobilenativefoundation.org/docs/store6/stability#atomic-acknowledgement).
3. **Synchronous transactions:** `withTransaction` is for statements on the same database that complete without suspension and remain on the calling thread. Do network calls, delays, dispatcher changes, and other asynchronous work before or after it. A block that actually suspends throws `IllegalStateException`, cancels its child job, and rolls the transaction back. Noncooperative suspension is unsupported.
4. **Let failures propagate:** don't catch the failure of a nested transaction, or of a Store call, inside `withTransaction` or a mutation callback. SQLDelight can still roll the whole transaction back, and the outer `withTransaction`, `write`, or delete call on `SqlDelightSourceOfTruth` then throws `IllegalStateException`. Store reports that failure as `StoreError.Persistence`. If another nested transaction succeeds after the failure, SQLDelight commits instead, and also saves the rows that the failed transaction wrote before it failed. If your code opened the outer transaction with SQLDelight, that transaction can still roll back and return normally. Inside `withTransaction`, `recordSuccess`, `recordFailure` and `forget` on `SqlDelightBookkeeper` throw their storage failures. Outside it, they return normally when the storage fails.

Writes and deletes that the adapter owns notify matching active readers after commit, including rewrites of an equal value. Reader signals are scoped to one instance: direct SQL inside `withTransaction` and commits made through another adapter instance do not wake a reader that is already active. A new collection still reads those external changes from the database.

Use one logical Store per database and namespace set. Instances that share a database also share the sidecar's monotone sequence and watermarks.

### 4. Run twice

The included sample stores its database at `build/sample.db`. Reset it for the first process, then run the same binary again without resetting:

```shell
./gradlew :sqldelight-sample:run --args=--reset
./gradlew :sqldelight-sample:run
```

The first process fetches once and atomically persists the user plus durable metadata. The output of the second process includes:

```text
served from SQLDelight without a refetch (durable meta survived the restart): fetches=0
```

Call `close()` when the Store is no longer needed. It is synchronous and idempotent, cancels active collectors, and makes every later operation fail immediately with `IllegalStateException("Store is closed.")`. A Store retains at most `maxIdleKeys` quiescent key engines (default 128). Active collectors and work in flight remain resident until they become quiescent. The sample uses one key.

## Drivers and current limitations

| Platform              | SQLDelight dependency                         | Typical driver                   | Status                                                                  |
| --------------------- | --------------------------------------------- | -------------------------------- | ----------------------------------------------------------------------- |
| Android               | `app.cash.sqldelight:android-driver:2.1.0`    | `AndroidSqliteDriver`            | Supported                                                               |
| Apple, Linux, Windows | `app.cash.sqldelight:native-driver:2.1.0`     | native driver / `inMemoryDriver` | Supported                                                               |
| JVM desktop/server    | `app.cash.sqldelight:sqlite-driver:2.1.0`     | `JdbcSqliteDriver`               | Supported                                                               |
| JS and Wasm           | `app.cash.sqldelight:web-worker-driver:2.1.0` | web worker driver                | Not yet supported. This adapter currently requires synchronous drivers. |

The published KMP artifact covers the canonical Store 6 targets, but it runs only on targets for which SQLDelight provides a synchronous driver. On JS and Wasm, this adapter compiles but does not run.

Each write to the source of truth stamps the sidecar's write time and clears its stored ETag. The next successful fetch records the new ETag. Store does not reload an ETag from the sidecar, so the first fetch of a key after a restart or an eviction is not conditional.
