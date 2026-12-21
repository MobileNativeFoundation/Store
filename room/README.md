# Store6 Room

`room` connects Store6 to an existing Room database. Your DAO remains the
source of truth for application values. The adapter adds two sidecar tables for
freshness metadata and durable invalidation.

The Store6 seam is a freeze candidate and is not frozen. See [STABILITY.md](../STABILITY.md).

## Add Store6 to an existing database in 15 minutes

The runnable sample starts with a database at version 1 that contains only a
`users` table. It seeds a row and closes the database before it adds Store6.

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

The `androidx.room3` Gradle plugin registers its extension as `room3` (Room 2 uses `room`),
so you declare a schema directory with `room3 { schemaDirectory(...) }`. This release line also
requires Kotlin 2.3 or later and, on Android, AGP 8.10 or later.

Use the corresponding source set if your database is in a multiplatform
module. Opting in on the source set also covers Room's generated DAO implementation.
Opting in at the file level covers only the file that declares it.

The sample module uses project dependencies, so you can run it directly from
this checkout.

### 2. Add three declarations to the database (3 minutes)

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

The precise schema claim is that Store6 changes no columns or constraints in
your tables. It adds two sidecar tables, which requires one bump of the database
version and one migration.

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

1. The source of truth serves the legacy row with no fetch.
2. A cold key emits `Loading`, then `Data` from the fetcher.
3. A new Store and Room instance over the same file serves that row from the
   source of truth as fresh and not refreshing, without another fetch, because
   its metadata is durable.
4. Namespace invalidation survives another rebuild and forces a refetch.

Durability lives in your Room rows plus the adapter sidecar tables, not in
retained Store engines. `maxIdleKeys` (128 by default) bounds quiescent engine
residency. `close()` is synchronous and idempotent, cancels active Store
work, and releases engine residence. An operation started after close fails
immediately with `IllegalStateException("Store is closed.")`.

### Timing checklist

Run this checklist against a real existing Room project before you call the
15 minute claim verified:

- [ ] Start a timer before editing.
- [ ] By 2:00, add the five dependency lines and opt in on the source set.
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
`RoomBookkeeper` fixture. Return a fresh adapter backed by a database from each
factory method.

The inherited suites cover 15 source of truth contracts and 6 bookkeeping
contracts on every target where you execute them. Their close and lifecycle
semantics are final.

## Compatibility statement

`room` targets `androidx.room3` 3.0.0, the Room line that puts KMP first,
pinned with Kotlin 2.3.20 and `androidx.sqlite` 2.7.0. These versions are
locked by the KLIB ABI and frozen in Renovate. They move only with the
repository's toolchain.

Supported targets:

- android
- jvm
- iosArm64
- iosSimulatorArm64
- macosArm64
- watchosArm64
- tvosArm64
- linuxX64

Compared with the 12 targets of `core`, the gaps are js, wasmJs, mingwX64, and iosX64.
`androidx.room3` publishes no iosX64 variant. That release line does support js and wasmJs, and
support for them in this artifact is planned as later work. They require a suspend schema API and
async SQLite integration. Until then, use `sqldelight` or a custom source of truth on those
targets.

Android consumers need compileSdk 34 or later, which is the floor that the room3 AAR metadata
declares, and minSdk 24 or later. This repository builds the AAR at compileSdk 36.
An application with a lower minimum cannot consume an AAR built at minSdk 24.

**This artifact does not support Room 2.x.** `room` launched on the `androidx.room3` line and
never shipped a Room 2 release. That line uses new coordinates, packages, and
type identity, and its native KLIBs require Kotlin 2.3 or later with AGP 8.10 or later. Adoption
therefore requires both a toolchain move and a migration. Room 2
applications should migrate the app database to `androidx.room3` (Google documents 2.x/3.x
coexistence) or use `sqldelight`.

Tests execute on jvm, linuxX64, iosSimulatorArm64, and macosArm64. This repository compiles but does not run tests for
Android, iosArm64, watchosArm64, and tvosArm64. CI also exercises Room code generation across
modules, where user databases reference adapter entities and DAO types from a dependency KLIB.

Cancellation aborts an operation that is suspended while it waits for admission to the
source of truth database. After admission, the root source transaction runs under `NonCancellable`,
together with the notification that is critical to its commit or the settlement of its rollback. An explicit cancellation
exception thrown inside a source mutation rolls back and propagates. See the `RoomSourceOfTruth`
KDoc for notification and backpressure.

Bookkeeping transactions reject a caller that is already cancelled at entry, and they protect
connection and transaction settlement after admission. Maintenance failures roll back and
propagate. The operational calls `recordSuccess`, `recordFailure`, and `forget` retain the
containment of storage failures that the Bookkeeper contract defines. They can absorb a
cancellation exception thrown internally while the caller remains active. Status reads are
fallible and remain cancellable.
