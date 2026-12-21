# mutations-drain

This artifact maps OS scheduler activations onto `MutationStore.drain()` passes. It owns no
transport and no connectivity monitor.

Every public entry point is `@ExperimentalStoreApi`.

## Install

`store6-mutations-drain` is deferred from 6.0.0-alpha01 and is not on Maven Central. See the
artifact table in [STABILITY.md](../STABILITY.md). The following coordinates resolve only from a
local publication of `store6`.

```kotlin
kotlin {
    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(
                    "org.mobilenativefoundation.store:store6-mutations-drain:6.0.0-SNAPSHOT",
                )
            }
        }
    }
}
```

The module uses the full Store6 convention of 12 targets: Android, JVM, `iosArm64`,
`iosSimulatorArm64`, `iosX64`, `macosArm64`, `watchosArm64`, `tvosArm64`, JS, WasmJS,
`linuxX64`, and `mingwX64`.

## Entry points

- `mutationDrainCoordinator(scheduler)`: creates a coordinator and attaches it to
  `scheduler`. An optional `wallClock` timestamps advisory events. The default clock reads
  system time.
- `MutationDrainCoordinator.register(name, store, policy)`: registers one
  `MutationStore` under `name`. Names must match `[A-Za-z0-9._-]{1,64}`.
- `watch(name)`: collects enqueue events for one registration. Collection starts before
  an unconditional launch pass. This function never returns normally. Launch it on a
  `CoroutineScope`. Removing the registration or closing the coordinator completes it with
  `CancellationException`.
- `runActivation(storeName)`: runs one activation pass. This function is the manual trigger,
  and it is the host hook for a reachability signal or a signal that the app is active. Do not
  call it from a `MutationServer`, mutator, conflict policy, or `SourceOfTruth` implementation,
  or from a watch event handler. Those call sites sit on the drain stack and deadlock.
- `reconcile()`: runs one unconditional pass for each registered store, and skips a store that
  is already in the middle of a pass. It is safe to call repeatedly or concurrently with
  activation passes.
- `InProcessDrainScheduler(scope)`: a scheduler based on delays, for hosts without an OS
  scheduler and for tests. It does not evaluate constraints. Activations fire after their
  requested delay.

Closing the coordinator completes active `watch` calls with `CancellationException` and
does not close registered stores. It does not cancel pending scheduler activations.

## Minimal example

```kotlin
    @OptIn(ExperimentalStoreApi::class)   // required: the whole module is experimental
    val coordinator = mutationDrainCoordinator(InProcessDrainScheduler(scope))
    coordinator.register("com.example.users", users)
    val watch = scope.launch { coordinator.watch("com.example.users") }
    coordinator.runActivation("com.example.users")
```

`users` is a `MutationStore`. `scope` is the `CoroutineScope` that runs the activation
delays inside the process. To stop collection, cancel `watch` or close the coordinator.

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
- OS scheduling does not cover an iOS foreground reconnect without a new write. Call
  `runActivation(storeName)` on the signal that the app is active. That call is the host hook.
  The next background grant, enqueue, or launch pass also drains.
- Android Doze and App Standby can defer work whose constraints are met for hours on idle
  devices. When the journal is durable, that delay is latency and not loss.
- Access to one journal from more than one process is unsupported. Use one process per journal.
- Each activation is delivered at least once. Passes are idempotent. Replays and overlapping
  activations are safe.

## Schedule with the OS

`store6-mutations-drain-meeseeks` maps this artifact onto WorkManager, BGTaskScheduler, Quartz,
and JS through Meeseeks. Use it when activations must outlive the process.
