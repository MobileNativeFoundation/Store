# Background drain

**This file needs `6.0.0-alpha02` or later.** `store6-mutations-drain` and `store6-mutations-drain-meeseeks` were not published in `6.0.0-alpha01`. On that version, send writes from your own triggers, as [SKILL.md](../SKILL.md#send-queued-writes) describes.

## Choose a scheduler

| Host | Scheduler | Sends writes after the process ends |
| --- | --- | --- |
| Android, iOS | `MeeseeksDrainScheduler` | Yes, when the system starts the app. It uses WorkManager or BGTaskScheduler. |
| Desktop, server, browser, tests | `InProcessDrainScheduler(scope)` | No. The next launch sends them if the journal is durable. In a browser it is not. |

Both need a durable journal to send writes that were queued before a restart. See [journal.md](journal.md).

## Coordinator

One coordinator serves every mutation store in the app:

```kotlin
@OptIn(ExperimentalStoreApi::class)
fun startDraining(scope: CoroutineScope, users: MutationStore<UserKey, User>): MutationDrainCoordinator {
    val coordinator = mutationDrainCoordinator(InProcessDrainScheduler(scope))
    coordinator.register("com.example.users", users)
    scope.launch { coordinator.watch("com.example.users") }
    return coordinator
}
```

- `watch(name)` runs one pass at launch and one after each `mutate`. It never returns, so launch it in a scope that lives as long as the app, and not in a screen's scope.
- `runActivation(name)` runs one pass now. It skips a write whose backoff is still open. For a "Sync now" button, call `sendQueuedWrites(ignoreBackoff = true)` from [SKILL.md](../SKILL.md#send-queued-writes) instead.
- `register` takes an optional `DrainPolicy(constraints, backoff, drainOnEnqueue)`. The default requires a network. The constraints apply to scheduled passes, not to the passes that `watch` runs after `mutate`.
- **Never rename a registration.** The system stores the name and uses it after an app update. Use letters, digits, `.`, `_`, or `-`, up to 64 characters, and never put a user id or a build type in it.
- **Never call `runActivation` from a `MutationServer`, a `MutationKeyResolver`, a mutator, a merge, a source of truth, or a `watch` event handler.** It deadlocks.
- `close()` on the coordinator does not close the stores or cancel work that the system has already scheduled.
- One coordinator pass repeats `drain()`. When a write that failed before is accepted or moves to `deadLetters()`, the same pass continues with the other keys in its namespace. A write that fails again stays queued, and the coordinator schedules another pass. A new conflict usually waits for that pass too. On iOS, a pass after a reconnect or a return to the foreground usually resolves it at once.
- A finished pass does not prove that a write was sent. Check `pendingWrites()` and `deadLetters()`.

## Android

Add `store6-mutations-drain-meeseeks`. In the app module, set `compileSdk` to 35 or later, compile Java and Kotlin for Java 17, and enable core library desugaring:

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

Wire it in `Application`. `users` and `appScope` belong to the app, and `users` must exist before `register`:

```kotlin
@OptIn(ExperimentalStoreApi::class)
class App : Application(), Configuration.Provider {
    val drainScheduler = MeeseeksDrainScheduler(manager = { bgTaskManager })

    val bgTaskManager: BGTaskManager by lazy {
        Meeseeks.initialize(this) {
            register<StoreDrainPayload> { appContext -> StoreDrainWorker(appContext, drainScheduler) }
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
                object : WorkerFactory() {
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

- **Read `bgTaskManager` only inside `createWorker`.** If `workManagerConfiguration` reads it directly, `Meeseeks.initialize` and WorkManager call each other until the stack overflows.
- Register the stores in `Application.onCreate`, not in an activity. WorkManager can start the process without one.
- If the app already has a worker factory, put both in a `DelegatingWorkerFactory`.

Remove the default WorkManager initializer. If it stays, WorkManager ignores `workManagerConfiguration`. Add `xmlns:tools="http://schemas.android.com/tools"` to `<manifest>`, and put this inside `<application>`:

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

Android can delay work for hours on an idle device.

## iOS

Write this in an iOS source set. On iOS, the Meeseeks `AppContext` is an empty abstract class, so pass `object : AppContext() {}`:

```kotlin
@OptIn(ExperimentalStoreApi::class)
fun startCoordinator(appContext: AppContext, scope: CoroutineScope): MutationDrainCoordinator {
    lateinit var bgTaskManager: BGTaskManager
    val drainScheduler = MeeseeksDrainScheduler(manager = { bgTaskManager })
    bgTaskManager =
        Meeseeks.initialize(appContext) {
            register<StoreDrainPayload> { workerContext -> StoreDrainWorker(workerContext, drainScheduler) }
        }
    val coordinator =
        mutationDrainCoordinator(
            scheduler = drainScheduler,
            passProtection = backgroundTaskPassProtection(),
        )
    scope.launch { coordinator.watchForegroundReconnects() }
    return coordinator
}

@OptIn(ExperimentalStoreApi::class)
fun startDrainingUsers(
    coordinator: MutationDrainCoordinator,
    scope: CoroutineScope,
    users: MutationStore<UserKey, User>,
): Job {
    coordinator.register("com.example.users", users)
    return scope.launch {
        launch { users.sendQueuedWrites(ignoreBackoff = true) }
        coordinator.watch("com.example.users")
    }
}
```

Copy `sendQueuedWrites` from [SKILL.md](../SKILL.md#send-queued-writes). The call at the start also sends a write whose backoff is still open from an earlier run of the app.

Keep the job that `startDrainingUsers` returns. On [sign out](journal.md#sign-out), cancel it and wait for it before you close the store.

Call `startCoordinator` once, before the app finishes launching, and then `startDrainingUsers` as soon as the store exists. `Meeseeks.initialize` registers the BGTaskScheduler handlers, and iOS accepts them only until then. Add both identifiers to `Info.plist`, and enable the background modes for background fetch and background processing:

```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>dev.mattramotar.meeseeks.task.refresh</string>
    <string>dev.mattramotar.meeseeks.task.processing</string>
</array>
<key>UIBackgroundModes</key>
<array>
    <string>fetch</string>
    <string>processing</string>
</array>
```

- **`watchForegroundReconnects()`** runs a pass when the network returns while the app is open, and when the app returns to the foreground with a network. BGTaskScheduler does not run while the app is open, so without this a write waits for the next `mutate` or launch. Keep one call active for each coordinator.
- **While the app is open, iOS does not run the pass that the coordinator schedules.** A write that fails while the network stays available, or a conflict that a pass leaves, stays queued and holds back the other writes in its namespace. A reconnect or a return to the foreground tries it again. A later edit does too, but only after the backoff ends. So on iOS, also call `sendQueuedWrites(ignoreBackoff = false)` after each `mutate`. It tries to resolve a new conflict at once. It does not help a failed write whose backoff is still open.
- **`backgroundTaskPassProtection()`** asks iOS for extra time when the user leaves the app during a pass. iOS limits that time. A pass that runs out of time stops, and the rest stays in the journal.
- Both use `UIApplication`, so don't use them in an app extension.
- Don't block the main thread while you wait for a pass. The pass reads the app state on that thread, so it cannot start.
- After a force quit, iOS starts no background work until the user opens the app.

## Desktop, server, and browser

Use `InProcessDrainScheduler`. On the JVM, Meeseeks supports no constraints, so `register` throws for the default `DrainPolicy`. If the app already uses Meeseeks there, pass `DrainPolicy(DrainConstraints(requiresNetwork = false, requiresCharging = false))`. Don't use `MeeseeksDrainScheduler` on JS. Scheduling a drain with it throws, and `6.0.0-alpha04` is the last release that has it for JS.

## Check it on a device

1. Turn the network off, edit two different keys, and confirm that `pendingWrites()` has two entries.
2. Turn the network on without another edit, and confirm that the server receives both writes, each once.
3. Repeat step 1 and end the process before you turn the network on. On Android, use `adb shell am kill <package>`, which works only while the app is in the background. Don't use **Force stop**, because Android then runs no work until the user opens the app.
4. On iOS, run the app from Xcode, pause it, and start the task by hand in the debugger:

   ```
   e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchTask:@"dev.mattramotar.meeseeks.task.processing"]
   ```

   Then resume the app. To check that iOS really suspends the app, stop the debugger and open the app from the Home Screen.

---

Verified against commit `ac69c54d`, before `6.0.0-alpha02` was released.
