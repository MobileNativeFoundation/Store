# Store6 Room

`room` connects Store6 to an existing Room database. Your DAO remains the
source of truth for application values. The adapter adds two sidecar tables for
freshness metadata and durable invalidation.

The Store6 seam is a **freeze candidate, not frozen** — see [STABILITY.md](../STABILITY.md).

## 15-minute existing-database walkthrough

The runnable sample starts with a version-1 database that contains only a
`users` table. It seeds a row and closes the database before Store6 is added.

### 1. Add the dependencies (2 minutes)

Store6 is on Maven Central. Import the BOM so `core`, `room`, and `testing` stay on one
version:

```kotlin
plugins {
    kotlin("jvm") version "2.3.20"
    id("com.google.devtools.ksp") version "2.3.10"
    id("androidx.room3") version "3.0.0"
}

kotlin {
    sourceSets {
        getByName("main")
            .languageSettings
            .optIn("org.mobilenativefoundation.store6.core.ExperimentalStoreApi")
    }
}

dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
    implementation("org.mobilenativefoundation.store:store6-core")
    implementation("org.mobilenativefoundation.store:store6-room")
    implementation("androidx.room3:room3-runtime:3.0.0")
    implementation("androidx.sqlite:sqlite-bundled:2.7.0")
    ksp("androidx.room3:room3-compiler:3.0.0")
}
```

The `androidx.room3` Gradle plugin registers its extension as `room3` (not Room 2's `room`),
so a schema directory is declared with `room3 { schemaDirectory(...) }`. This release line also
requires Kotlin ≥2.3 and, on Android, AGP ≥8.10.

Use the corresponding source set if your database is in a multiplatform
module. This source-set opt-in also covers Room's generated DAO implementation;
a file-level opt-in covers only the file that declares it.

The sample module uses project dependencies, so it is runnable directly from
this checkout.

### 2. Make the three-declaration database diff (3 minutes)

Keep every existing entity and DAO. Add the two adapter entities and one DAO
accessor:

```kotlin
@Database(
    entities = [
        UserEntity::class,
        Store6BookkeepingEntity::class,
        Store6WatermarkEntity::class,
    ],
    version = 2,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun store6BookkeeperDao(): Store6BookkeeperDao
}
```

This is the precise schema claim: Store6 changes no columns or constraints in
your tables. It adds two sidecar tables, which requires one database-version
bump and one migration.

### 3. Add the migration (2 minutes)

```kotlin
val addStore6Tables =
    object : Migration(1, 2) {
        // androidx.room3 Migration.migrate is suspend. Store6RoomSchema.createTables is not:
        // androidx.sqlite 2.7.0's execSQL is synchronous, so it is called directly.
        override suspend fun migrate(connection: SQLiteConnection) =
            Store6RoomSchema.createTables(connection)
    }

Room.databaseBuilder<AppDatabase>(name = databasePath)
    .addMigrations(addStore6Tables)
```

`Store6RoomSchema.createTables` creates `store6_bookkeeping` and
`store6_watermarks`. It does not alter `users`.

### 4. Wire Store6 to your DAO (5 minutes)

```kotlin
@file:OptIn(ExperimentalStoreApi::class)

val dao = database.userDao()
val users =
    store<UserKey, User> {
        fetcher { key -> api.getUser(key.id) }
        persistence(
            RoomSourceOfTruth(
                database = database,
                rowReader = { key ->
                    dao.user(key.id).map { row -> row?.toUser() }
                },
                rowWriter = { _, user -> dao.upsert(user.toEntity()) },
                rowDeleter = { key -> dao.delete(key.id) },
                namespaceDeleter = { _ -> dao.deleteAll() },
                allDeleter = { dao.deleteAll() },
            ),
        )
        bookkeeper(
            RoomBookkeeper(
                database = database,
                dao = database.store6BookkeeperDao(),
            ),
        )
    }
```

The adapter needs the same `RoomDatabase` for the source of truth and
bookkeeper so their operations use the same database lifecycle.

### 5. Run and inspect the walkthrough (3 minutes)

```shell
./gradlew :room-sample:run
```

The program checks four observable behaviors and exits nonzero if any check
fails:

1. The legacy row is served from the source of truth with no fetch.
2. A cold key emits `Loading`, then `Data` from the fetcher.
3. A new Store and Room instance over the same file serves that row fresh and
   non-refreshing from the source of truth, without another fetch, because its
   metadata is durable.
4. Namespace invalidation survives another rebuild and forces a refetch.

Durability lives in your Room rows plus the adapter sidecar tables, not in
retained Store engines. Quiescent engine residency is bounded by `maxIdleKeys`
(128 by default). `close()` is synchronous and idempotent, cancels active Store
work, and releases engine residence. An operation started after close fails
immediately with `IllegalStateException("Store is closed.")`.

### Honest timing checklist

Run this against a real existing Room project before calling the 15-minute
claim verified:

- [ ] Start a timer before editing.
- [ ] By 2:00, add the five dependency lines and source-set opt-in.
- [ ] By 5:00, add the two entities and DAO accessor.
- [ ] By 7:00, add and register the migration.
- [ ] By 12:00, map the existing DAO into `RoomSourceOfTruth` and add
      `RoomBookkeeper`.
- [ ] By 15:00, run one legacy read, one cold fetch, one rebuild, and one
      invalidation/rebuild.
- [ ] Record the date, machine, starting project, elapsed time, and any
      corrections: `________________________________________`.

## Testing your wiring

Add `org.mobilenativefoundation.store:store6-testing` (the BOM sets its version) to the test
source set. Extend `SourceOfTruthContractKit<K, V>` for your
`RoomSourceOfTruth` fixture and `BookkeeperContractKit` for your
`RoomBookkeeper` fixture. Return a fresh database-backed adapter from each
factory method.

The inherited suites cover 15 source-of-truth contracts and 6 bookkeeping
contracts on every target where you execute them. Their close and lifecycle
semantics are final.

## Compatibility statement

room targets **androidx.room3 3.0.0** (Room's KMP-first line),
pinned with Kotlin **2.3.20** and androidx.sqlite **2.7.0**. These versions are
KLIB-ABI locked and Renovate-frozen; they move only with the repository's
toolchain.

Supported targets:

- android
- jvm
- iosArm64
- iosSimulatorArm64
- macosArm64
- watchosArm64
- tvosArm64
- linuxX64

**Gaps vs `core`'s 12 targets: js, wasmJs, mingwX64, and iosX64.**
`androidx.room3` publishes no iosX64 variant. js and wasmJs *are* supported by that release line and are planned
as a follow-up — they require a suspend schema API and async SQLite integration.
Use `sqldelight` or a custom source of truth on those targets meanwhile.

Android consumers need **compileSdk 34+** — the floor room3's AAR metadata
declares — and **minSdk 24+**. This repository builds the AAR at compileSdk 36.
An AAR built at minSdk 24 cannot be consumed by an application with a lower
minimum.

**Room 2.x is not supported by this artifact.** room launched on the `androidx.room3` line;
it never shipped a Room 2 release. That line uses new coordinates, packages, and
type identity, and its native KLIBs require Kotlin ≥2.3 with AGP ≥8.10 — it is
gated on both a toolchain move and a migration, not one or the other. Room 2
applications should migrate the app database to `androidx.room3` (Google documents 2.x/3.x
coexistence) or use `sqldelight`.

Tests execute on jvm, linuxX64, iosSimulatorArm64, and macosArm64. Android,
iosArm64, watchosArm64, and tvosArm64 are compile-only in this repository. CI
also exercises cross-module Room code generation, where user databases reference
adapter entities and DAO types from a dependency KLIB.

Cancellation while suspended waiting for source-of-truth database admission aborts the operation.
After admission, the root source transaction and its commit-critical notification or rollback
settlement run under `NonCancellable`. An explicit cancellation exception thrown inside a source
mutation rolls back and propagates. See `RoomSourceOfTruth` KDoc for notification and backpressure.

Bookkeeping transactions reject an already-cancelled caller at entry and protect connection and
transaction settlement after admission. Maintenance failures roll back and propagate. Operational
`recordSuccess`, `recordFailure`, and `forget` retain the Bookkeeper contract's storage-failure
containment; an internally thrown cancellation exception can be absorbed while the caller remains
active. Status reads are fallible and remain cancellable.
