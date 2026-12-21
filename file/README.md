# Store6 file

`file` persists one file per canonical key for blob or text values, using `kotlinx-io`.

This artifact is experimental. Every public entry point is `@ExperimentalStoreApi`. The Store6
seam is a freeze candidate and is not frozen. See [STABILITY.md](../STABILITY.md).

## Install

`store6-file` is on Maven Central. Import the BOM to keep it on the same version as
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
            languageSettings.optIn(
                "org.mobilenativefoundation.store6.core.ExperimentalStoreApi",
            )
            dependencies {
                implementation(project.dependencies.platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
                implementation("org.mobilenativefoundation.store:store6-core")
                implementation("org.mobilenativefoundation.store:store6-file")
            }
        }
    }
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-file:6.0.0-alpha01`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds) in the quickstart.

Constructors take `kotlinx.io.files.Path`. Codecs take `kotlinx.io.Source` and `kotlinx.io.Sink`.
This artifact depends on `kotlinx-io` 0.9.1.

## Entry points

Construct `FileSourceOfTruth` and `FileBookkeeper`, then pass them to `store { }`. Construction
performs no filesystem IO. The first operation creates that instance's subtrees.

```kotlin
@file:OptIn(ExperimentalStoreApi::class)

val directory = Path("/data/store6")
val notes =
    store<NoteKey, String> {
        fetcher { key -> api.getNote(key.id) }
        persistence(
            FileSourceOfTruth(
                directory = directory,
                codec = Utf8StringFileCodec,
                corruptionPolicy = FileCorruptionPolicy.QUARANTINE,
                ioContext = Dispatchers.Default,
            ),
        )
        bookkeeper(
            FileBookkeeper(
                directory = directory,
                ioContext = Dispatchers.Default,
            ),
        )
    }
```

`Utf8StringFileCodec` encodes text. `ByteArrayFileCodec` encodes blobs. For
`kotlinx-serialization` values, use the codec recipe later on this page.

The same `directory` can back both classes. `FileSourceOfTruth` owns `values/`, `values-tmp/`, and
`values-trash/`. `FileBookkeeper` owns `bookkeeping/`, `bookkeeping-tmp/`, and `bookkeeping-trash/`.
The adapter strips any `Job` from `ioContext` so that a job from the caller cannot become the
parent of internal work. `ioContext` defaults to `Dispatchers.Default`. `corruptionPolicy` defaults to
`FileCorruptionPolicy.QUARANTINE`.

## Targets

The module uses the full Store6 convention of 12 targets: android, jvm, iosX64, iosArm64,
iosSimulatorArm64, macosArm64, watchosArm64, tvosArm64, linuxX64, mingwX64, js/Node, and
wasmJs/Node.

## Semantics and limits

**Durability.** Readers observe either the previous complete file or the new complete file, never
a mix (atomic visibility). A mutation that returned before a process crash is visible after
restart (durability across a process crash). This adapter does not fsync. After an OS crash or
power loss, a returned mutation can be undone: the previous complete row or absence reappears, or
the new file exists with damaged content. The adapter treats detected corruption as absence, and
the store refetches. An undone rename is undetectable and surfaces as the earlier committed state.

**One live instance per directory.** Concurrent `FileSourceOfTruth` instances over one directory
are unsupported, and the same rule applies to `FileBookkeeper`. Reader signals are scoped to one
instance, and nothing bridges signals between instances. Changes made through another instance
appear in a new collection's first emission and are not announced to a collection that is already
active. One
`FileSourceOfTruth` plus one `FileBookkeeper` on the same directory is supported because their
subtrees are disjoint.

**Key limits.** `namespace.value` and `canonicalId()` each must be at most 159 UTF-8 bytes.
A longer component throws an `IllegalArgumentException` that names the offending part, the limit,
and the actual length. Empty strings are valid. On disk, they use the `"0"` sentinel so that they
do not collapse onto a parent directory. A deep `directory` plus two encoded components can still
exceed Windows `MAX_PATH` (260 characters). Choose a shallow root on Windows. This adapter does
not detect that overflow.

Components must also be well formed UTF-16. A component that holds an unpaired surrogate throws an
`IllegalArgumentException` before any file or mirror change. The exception names the offending
part and the index of that surrogate. UTF-8 encoding replaces an unpaired surrogate with U+FFFD,
so distinct malformed strings would otherwise map to one name on disk while staying distinct Store
identities.

**Cold bookkeeping recovery.** `status` reads storage only during the recovery that its first
operation runs. A failed recovery propagates as a typed persistence failure, never as `null` or as
fresh metadata, and leaves the mirror uninitialized so that a later call retries.

**Absent paths.** A path that does not exist is absence, never an error and never corruption.

**Corruption handling.** Value files are a versioned envelope with a CRC32 of the payload. A
truncated file, wrong magic, unknown version, length mismatch, or CRC mismatch is structural
corruption. `FileCorruptionPolicy.QUARANTINE` (the default) moves the unreadable file aside as
`.corrupt` (best effort) and treats the row as absent. `FileCorruptionPolicy.PROPAGATE` throws
from the reading operation. Reader collections then follow the engine's retry contract.

**No `TransactionalSourceOfTruth`.** This adapter is not a `TransactionalSourceOfTruth`, so
integrations that engage only over that interface treat it as nontransactional. A store that
combines `mutations` with this source of truth has the same nontransactional posture as any
nontransactional source of truth.

**Android API 24 and 25.** `kotlinx-io` `atomicMove` is unsupported on API 24 and 25. The adapter
falls back to `android.system.Os.rename` (`rename(2)`).

**mingwX64.** The MinGW `kotlinx-io` implementation uses ANSI Win32 file APIs. A root from the
caller that contains characters outside the active code page can be encoded incorrectly. Names
that the adapter generates are ASCII.

**js/wasmJs.** On js/Node and wasmJs/Node, the Node filesystem calls in `kotlinx-io` are
synchronous. Each operation briefly blocks the event loop.

## `kotlinx-serialization` codec

This artifact does not ship a `kotlinx-serialization` codec. When you need JSON values, paste:

```kotlin
class JsonFileCodec<V : Any>(private val serializer: KSerializer<V>) : FileCodec<V> {
    override fun encode(value: V, sink: Sink) =
        sink.writeString(Json.encodeToString(serializer, value))
    override fun decode(source: Source): V =
        Json.decodeFromString(serializer, source.readString())
}
```

The recipe needs `kotlinx-serialization-json` on the classpath.

## Testing your wiring

Add `org.mobilenativefoundation.store:store6-testing` to the test source set, on the same version as `store6-file`. Extend
`SourceOfTruthContractKit<K, V>` for your `FileSourceOfTruth` fixture and `BookkeeperContractKit`
for your `FileBookkeeper` fixture. Return a fresh adapter backed by a directory from each factory
method.

The inherited suites cover 15 source of truth contracts and 6 bookkeeping contracts on every
target where you execute them. Their close and lifecycle semantics are final.

## Sample

```shell
./gradlew :file-sample:run
```

The program checks four observable behaviors and exits nonzero if any check fails:

1. The first fetch persists. The store serves a second read in the same process without another
   fetch.
2. A rebuilt store over the same directory serves that row from the source of truth without a
   refetch, because the value and bookkeeper metadata are on disk.
3. `invalidateNamespace` survives another rebuild and forces a refetch.
4. The store treats a structurally corrupt value file as absence and refetches.
