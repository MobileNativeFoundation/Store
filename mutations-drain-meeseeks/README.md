# mutations-drain-meeseeks

This artifact maps [`mutations-drain`](../mutations-drain/README.md) activations onto WorkManager,
BGTaskScheduler, and Quartz through [Meeseeks](https://github.com/matt-ramotar/meeseeks) 1.2.0
(`dev.mattramotar.meeseeks:runtime:1.2.0`).

This artifact never calls `Meeseeks.initialize`. The host owns the manager, the
`register<StoreDrainPayload>` worker line, the WorkManager factory and manifest entry, and the iOS
Info.plist identifiers.

From 6.0.0-alpha05, no entry point needs an opt in to `@ExperimentalStoreApi`. In earlier releases,
every public entry point does. See [STABILITY.md](../STABILITY.md).

## Install

`store6-mutations-drain-meeseeks` is on Maven Central starting with 6.0.0-alpha02. Import the BOM
to keep it on the same version as `store6-core`:

```kotlin
repositories {
    mavenCentral()
    google()
}
```

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha03"))
            implementation("org.mobilenativefoundation.store:store6-mutations-drain-meeseeks")
        }
    }
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-mutations-drain-meeseeks:6.0.0-alpha03`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds) in the quickstart.

This artifact publishes Android, JVM, `iosArm64`, `iosSimulatorArm64`, and `iosX64`.
Depend on it from a source set that participates in that matrix. A `commonMain` that declares
all 12 targets cannot resolve the missing targets.

Meeseeks publishes Java 17 bytecode and a public inline API. JVM compilation and
tests that consume this artifact require a Java 17 toolchain. This module sets
`jvmToolchain(17)`.

An Android app that includes this artifact, directly or through a library module, needs these
settings:

- Set `compileSdk` to 35 or later. WorkManager 2.10.0, which Meeseeks depends on, requires it.
- Compile Java and Kotlin for Java 17 or later in the module that calls
  `register<StoreDrainPayload>`. The call doesn't compile with a lower Kotlin `jvmTarget`.
- Enable core library desugaring with `desugar_jdk_libs` 2.1.3 or later. Meeseeks requires it at any
  `minSdk`.

```kotlin
android {
    compileSdk = 36
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
```

## Host wiring

Create one `MeeseeksDrainScheduler` whose `manager` lambda returns the same `BGTaskManager`
for the scheduler's lifetime. `mutationDrainCoordinator(drainScheduler)` attaches the
coordinator. Call `register`, and then launch `watch`. `watch` subscribes before it runs the
unconditional launch pass.

An app that already initializes Meeseeks adds one `register<StoreDrainPayload>` line to
that existing block and shares the manager.

### JVM

Default `DrainConstraints` set `requiresNetwork = true`. Meeseeks rejects that setting on the
JVM, so the snippet registers both flags as `false`. Before 6.0.0-alpha05, put
`@OptIn(ExperimentalStoreApi::class)` on the function that contains this code.

```kotlin
    lateinit var bgTaskManager: BGTaskManager
    val drainScheduler = MeeseeksDrainScheduler(manager = { bgTaskManager })
    bgTaskManager =
        Meeseeks.initialize(appContext) {
            register<StoreDrainPayload> { workerContext ->
                StoreDrainWorker(workerContext, drainScheduler)
            }
        }
    val coordinator = mutationDrainCoordinator(drainScheduler)
    coordinator.register(
        "com.example.users",
        users,
        DrainPolicy(
            constraints = DrainConstraints(
                requiresNetwork = false,
                requiresCharging = false,
            ),
        ),
    )
    val watch = scope.launch { coordinator.watch("com.example.users") }
    scope.launch { coordinator.runActivation("com.example.users") }
```

Desktop hosts that do not already run Meeseeks should use `InProcessDrainScheduler` from
`mutations-drain` instead.

### Android

On Android, the Meeseeks `AppContext` is `Context`. Android supports network and charging
constraints, so the default `DrainPolicy` is valid.

`Meeseeks.initialize` calls `WorkManager.getInstance`, which reads `workManagerConfiguration` if
WorkManager isn't initialized yet. Don't read `bgTaskManager` while you build that configuration,
because the two calls then repeat until the stack overflows. The worker factory in this block reads
it only when WorkManager creates a worker. If your app has its own worker factory, add both to a
`DelegatingWorkerFactory`.

```kotlin
@OptIn(ExperimentalStoreApi::class)   // only needed before 6.0.0-alpha05
class App : Application(), Configuration.Provider {
    val drainScheduler = MeeseeksDrainScheduler(manager = { bgTaskManager })

    val bgTaskManager: BGTaskManager by lazy {
        Meeseeks.initialize(this) {
            register<StoreDrainPayload> { appContext ->
                StoreDrainWorker(appContext, drainScheduler)
            }
        }
    }

    val coordinator = mutationDrainCoordinator(drainScheduler)

    override fun onCreate() {
        super.onCreate()
        coordinator.register("com.example.users", users)
        appScope.launch { coordinator.watch("com.example.users") }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(
                object : androidx.work.WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker? =
                        MeeseeksWorkerFactory(bgTaskManager)
                            .createWorker(appContext, workerClassName, workerParameters)
                },
            )
            .build()
}
```

Remove the default WorkManager initializer in `AndroidManifest.xml`. Otherwise WorkManager starts
with its default configuration and ignores `workManagerConfiguration`. Put this entry inside
`<application>`, and declare `xmlns:tools="http://schemas.android.com/tools"` on `<manifest>`.

```xml
<provider
    android:name="androidx.startup.InitializationProvider"
    android:authorities="${applicationId}.androidx-startup"
    tools:node="merge">
    <meta-data
        android:name="androidx.work.WorkManagerInitializer"
        tools:node="remove" />
</provider>
```

### iOS

This block is adapted from the Meeseeks
[iOS guide](https://github.com/matt-ramotar/meeseeks/blob/main/docs/platforms/ios.md).
Supply the host `AppContext` as that guide specifies. iOS supports network and charging
constraints.

```kotlin
lateinit var bgTaskManager: BGTaskManager
val drainScheduler = MeeseeksDrainScheduler(manager = { bgTaskManager })
bgTaskManager =
    Meeseeks.initialize(appContext) {
        register<StoreDrainPayload> { workerContext ->
            StoreDrainWorker(workerContext, drainScheduler)
        }
    }
val coordinator =
    mutationDrainCoordinator(
        scheduler = drainScheduler,
        passProtection = backgroundTaskPassProtection(),
    )
coordinator.register("com.example.users", users)
scope.launch { coordinator.watch("com.example.users") }
scope.launch { coordinator.watchForegroundReconnects() }
```

List the two Meeseeks identifiers under `BGTaskSchedulerPermittedIdentifiers`. This artifact
adds none of its own.

```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>dev.mattramotar.meeseeks.task.refresh</string>
    <string>dev.mattramotar.meeseeks.task.processing</string>
</array>
```

BGTask activations do not run while the app is in the foreground. `watchForegroundReconnects()`
drains when the network returns in the foreground. `backgroundTaskPassProtection()` keeps a pass
running for a limited time after the app moves to the background. Both are optional. For their
behavior and limits, see
[Drain on iOS](../mutations-drain/README.md#drain-on-ios).

## Platform behavior

| Platform | Mechanism | Constraint support | Behavior notes |
|---|---|---|---|
| Android | WorkManager (`BGTaskCoroutineWorker` and `MeeseeksWorkerFactory`) | network, charging | Work whose constraints are met runs in the foreground or background, subject to Doze, App Standby buckets, and background restrictions. Deferral by hours is possible on idle devices. The adapter does not request expedited dispatch. Requests survive process death and reboot in WorkManager's store. |
| iOS | BGTaskScheduler (`BGAppRefreshTask` or `BGProcessingTask` under the Meeseeks identifiers) | network, charging | The OS manages wakes, and they are best effort. Activations do not fire while the app is in the foreground. A force quit suppresses launches until the user next opens the app. Meeseeks states that its database is the source of truth and that platform task requests are hints to the OS. The mutation journal is the drain source of truth. |
| JVM | Quartz | none (Meeseeks fails fast on constraints) | Registration with default constraints fails at `validate`. The message names the fix: `DrainConstraints(requiresNetwork = false, requiresCharging = false)` or `InProcessDrainScheduler`. Scheduled drains run while the process is alive. See [JVM scheduling](#jvm-scheduling). |

This artifact has no JS target. Browser and Node hosts use `InProcessDrainScheduler` from
`mutations-drain`. Releases from 6.0.0-alpha02 to 6.0.0-alpha04 have a JS target, but scheduling a
drain with it throws an exception.

## Constraint validation

Meeseeks rejects unsupported preconditions at schedule time with `IllegalArgumentException`
and no silent downgrade. The adapter surfaces that failure at `register` through
`DrainScheduler.validate`. The exception names the platform and the unsupported keys
(`requiresNetwork`, `requiresCharging`). The fix strings are
`DrainConstraints(requiresNetwork = false, requiresCharging = false)` or
`InProcessDrainScheduler`.

## JVM scheduling

Meeseeks saves tasks in SQLite files in the working directory of the process. A task that is pending
when the process exits runs after the next `Meeseeks.initialize` from the same directory. Nothing
runs while the process is down.

## Tasks from other workers

The Meeseeks database can hold tasks whose payload type the current process hasn't registered, for
example after an app update removes a worker. The adapter ignores those tasks when it looks for a
drain that is already scheduled.

## Finished tasks

Drain activations add tasks to the Meeseeks database. Meeseeks keeps the 1,000 tasks that
finished or were cancelled last, and deletes older ones. To change this limit, call
`maxFinishedTasks(count)` in the `Meeseeks.initialize` block. The limit covers all tasks of the app,
not only drains.

`store6-mutations-drain-meeseeks` 6.0.0-alpha04 and earlier use Meeseeks 1.1.2, which keeps every
finished task. The first start with a newer version deletes the old ones in the background.

## Delivery and platform gaps

Each activation is delivered at least once. Passes are idempotent. Replays and overlapping
activations are safe.

The caveats in
[`mutations-drain`](../mutations-drain/README.md#process-death-and-platform-gaps) also apply to
this adapter.

## Manual platform verification

To check OS scheduled draining, run these recipes in a host app that wires this adapter. This
repository does not ship a sample backed by an OS scheduler.

### Android

1. Install a host app that wires `MeeseeksDrainScheduler` as in [Host wiring](#host-wiring).
2. Enqueue a mutation that should drain when network is available.
3. Toggle the network with `adb shell svc wifi disable/enable` and `svc data`:

   ```
   adb shell svc wifi disable
   adb shell svc wifi enable
   adb shell svc data disable
   adb shell svc data enable
   ```

4. Observe the drain that the constraint gates through `coordinator.events`
   (`DrainActivationStarted`, `DrainPassCompleted`) or through backend logs.

### iOS

1. Run the host app in Xcode.
2. Pause execution.
3. At the LLDB prompt, run:

   ```
   e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchTask:@"dev.mattramotar.meeseeks.task.processing"]
   ```

4. Resume.
5. Observe the drain through `coordinator.events` or backend logs.
