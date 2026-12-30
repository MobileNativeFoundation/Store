# mutations-drain

This artifact maps OS scheduler activations onto `MutationStore.drain()` passes. It owns no
transport. On iOS, it also has two optional helpers: one drains when the network returns while the
app is in the foreground, and one keeps a pass running when the app moves to the background.

From 6.0.0-alpha05, no entry point needs an opt in to `@ExperimentalStoreApi`. In earlier releases,
every public entry point does. See [STABILITY.md](../STABILITY.md).

## Install

`store6-mutations-drain` is on Maven Central starting with 6.0.0-alpha02. Import the BOM to keep it
on the same version as `store6-core`:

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
            implementation("org.mobilenativefoundation.store:store6-mutations-drain")
        }
    }
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-mutations-drain:6.0.0-alpha03`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds) in the quickstart.

The module uses the full Store6 convention of 12 targets: Android, JVM, `iosArm64`,
`iosSimulatorArm64`, `iosX64`, `macosArm64`, `watchosArm64`, `tvosArm64`, JS, WasmJS,
`linuxX64`, and `mingwX64`.

## Entry points

- `mutationDrainCoordinator(scheduler)`: creates a coordinator and attaches it to
  `scheduler`. An optional `wallClock` timestamps advisory events. The default clock reads
  system time. An optional `passProtection` asks the platform to keep the process running during
  each pass. See [Drain on iOS](#drain-on-ios).
- `MutationDrainCoordinator.register(name, store, policy)`: registers one
  `MutationStore` under `name`. Names must match `[A-Za-z0-9._-]{1,64}`.
- `watch(name)`: collects enqueue events for one registration. Collection starts before
  an unconditional launch pass. This function never returns normally. Launch it on a
  `CoroutineScope`. Removing the registration or closing the coordinator completes it with
  `CancellationException`.
- `runActivation(storeName)`: runs one activation pass. This function is the manual trigger,
  and it is the host hook for a reachability signal or a signal that the app is active. Do not
  call it from a `MutationServer`, `MutationKeyResolver`, mutator, conflict policy, or
  `SourceOfTruth` implementation, or from a watch event handler. Those call sites sit on the drain
  stack and deadlock. The pass skips a write whose retry backoff is still open.
- `reconcile()`: runs one unconditional pass for each registered store, and skips a store that
  is already in the middle of a pass. It is safe to call repeatedly or concurrently with
  activation passes.
- `InProcessDrainScheduler(scope)`: a scheduler based on delays, for hosts without an OS
  scheduler and for tests. It does not evaluate constraints. Activations fire after their
  requested delay.
- `watchForegroundReconnects()` (iOS): runs one pass for each registered store when the network
  becomes available in the foreground. See [Drain on iOS](#drain-on-ios).
- `backgroundTaskPassProtection()` (iOS): returns the `passProtection` that holds a
  `UIApplication` background task during each pass. See [Drain on iOS](#drain-on-ios).

After a failed write, one `MutationStore.drain()` call sends only that write's key in its namespace.
A coordinator pass therefore drains again each time it finishes a queued write, so one pass can send
the other keys too.

Closing the coordinator completes active `watch` and `watchForegroundReconnects` calls with
`CancellationException` and does not close registered stores. It does not cancel pending scheduler
activations.

## Minimal example

```kotlin
    @OptIn(ExperimentalStoreApi::class)   // only needed before 6.0.0-alpha05
    val coordinator = mutationDrainCoordinator(InProcessDrainScheduler(scope))
    coordinator.register("com.example.users", users)
    val watch = scope.launch { coordinator.watch("com.example.users") }
    coordinator.runActivation("com.example.users")
```

`users` is a `MutationStore`. `scope` is the `CoroutineScope` that runs the activation
delays inside the process. To stop collection, cancel `watch` or close the coordinator.

## Drain on iOS

Both helpers are optional, and you call them from an iOS source set. They use `UIApplication`, so
don't use them in an app extension.

```kotlin
val coordinator =
    mutationDrainCoordinator(
        scheduler = drainScheduler,
        passProtection = backgroundTaskPassProtection(),
    )
coordinator.register("com.example.users", users)
scope.launch { coordinator.watch("com.example.users") }
scope.launch { coordinator.watchForegroundReconnects() }
```

`drainScheduler` is the `DrainScheduler` that your app uses, such as `MeeseeksDrainScheduler`.
Keep at most one `watchForegroundReconnects()` call active for each coordinator.

### Drain when the network returns

iOS does not run BGTaskScheduler work while the app is in the foreground.
`watchForegroundReconnects()` monitors the network path and the app state. It runs one pass for each
registered store when both of these conditions become true:

- The system reports a usable network path.
- The app is in the foreground.

The pass also attempts writes whose retry backoff is still open, because their earlier attempts can
have failed only for lack of a network. If the server reports a conflict, the same pass tries to
resolve it, unless another write in the store is waiting for its retry backoff. Passes for one store
never overlap. Network changes during a pass cause at most one further pass.

If a pass fails while the network stays available, the helper does not repeat it. The helper runs
another pass the next time the network returns or the app enters the foreground. While `watch`
runs with `drainOnEnqueue = true`, a new write also starts a pass, but that pass skips a write
whose retry backoff is still open.

The helper does not evaluate `DrainPolicy.constraints`. A store that requires charging also drains
on battery when the network returns.

### Keep a pass running in the background

`backgroundTaskPassProtection()` holds a `UIApplication` background task for each pass that starts
in the foreground. The background task ends when the pass succeeds, fails, is cancelled, or runs out
of time.

iOS limits the extra time and does not guarantee any amount. When the time runs out:

1. The coordinator schedules an activation if none is pending, stops the pass, and ends the
   background task.
2. The remaining writes stay in the journal, and a later pass sends them. If a push was interrupted,
   or its acknowledgement was not saved, the later pass can send the same write again with the same
   idempotency key.

A pass that starts in the background gets no background task. It runs in the time that iOS gave the
launch that started it.

Each pass reads the app state on the main thread before it drains. Do not block the main thread
while you wait for a pass, because the pass then cannot start.

## Registration names

Names persist inside OS payloads across app updates. Pick stable names that look like package
names, such as `com.example.users`. Do not derive a name from a build flavor or user state.

Renaming a registration orphans old payloads. An activation for the old name resolves as
unavailable. Launch reconciliation under the new name (`watch` or `reconcile()`) recovers
the work. A scheduler backed by the OS can retry that unavailable activation for a bounded
period, and then it stops.

## Process death and platform gaps

- The default `journalStorage` is in memory. Scheduling works while the process lives.
  After process death, the journal is empty. Durable draining requires durable
  `journalStorage` (`mutations-sqldelight`).
- On iOS, a force quit suppresses background launches until the user opens the app again. The
  first foreground `watch` or `reconcile()` recovers pending work.
- OS scheduling does not cover an iOS foreground reconnect without a new write. Launch
  `watchForegroundReconnects()` to cover it. The next background grant or launch pass also
  drains.
- Android Doze and App Standby can defer work whose constraints are met for hours on idle
  devices. When the journal is durable, that delay is latency and not loss.
- Access to one journal from more than one process is unsupported. Use one process per journal.
- Each activation is delivered at least once. Passes are idempotent. Replays and overlapping
  activations are safe.

## Schedule with the OS

`store6-mutations-drain-meeseeks` maps this artifact onto WorkManager, BGTaskScheduler, Quartz,
and JS through Meeseeks. Use it when activations must outlive the process.
