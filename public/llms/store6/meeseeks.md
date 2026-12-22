# Meeseeks

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/meeseeks

Markdown: https\://store.mobilenativefoundation.org/llms/store6/meeseeks.md

Source kind: site-authored; source path: content/docs/store6/meeseeks.mdx

Connect Store 6 mutation drains to Meeseeks scheduling.

A mutation drain needs chances to run after the call that recorded the mutation, for example after
the user leaves the app. The [background work guide](https://store.mobilenativefoundation.org/llms/store6/mutations/background-work.md)
explains why. `mutations-drain-meeseeks` connects those chances to Meeseeks. The Store 6 mutation
journal stays the record of what must be pushed and what has been acknowledged.

Take one offline profile edit. `mutate` appends the edit to a durable journal, and the UI shows the
optimistic value. The user leaves the app. Later, the host or the OS lets a Meeseeks worker run the
coordinator, which drains the journal and adopts the server acknowledgement. When the app opens
again, the UI reads the pending state from the journal and the confirmed value. A finished worker
alone doesn't prove that the mutation was acknowledged.

> **Warning**
>
> `store6-mutations-drain-meeseeks` is experimental, is not in 6.0.0-alpha01, and is not on Maven
> Central. Its target release is alpha02. On the JVM, Meeseeks 1.1.1 doesn't run scheduled tasks, so
> desktop hosts use `InProcessDrainScheduler` until upstream fixes ship.

## Prepare the host

Prepare these pieces before you add the adapter:

* A `MutationStore` built as in the [mutations quickstart](https://store.mobilenativefoundation.org/llms/store6/mutations/quickstart.md), with
  [journal storage](https://store.mobilenativefoundation.org/llms/store6/mutations/journal-storage.md) that survives process death. The
  default journal is in memory and loses pending intent when the process ends.
* One stable coordinator registration name, such as `com.example.users`. Meeseeks persists that
  name in `StoreDrainPayload`, so the host must register the rebuilt store under the same name on a
  later launch.
* A `CoroutineScope` that your app owns and that lives as long as the coordinator watch.
* One Meeseeks `BGTaskManager` that your app owns. Reuse the manager your app already initialized
  instead of creating one for the adapter.
* The Android or iOS host configuration described below.

The artifact publishes Android, JVM, `iosArm64`, `iosSimulatorArm64`, `iosX64`, and JS. A
`commonMain` that declares all 12 targets can't resolve the targets it doesn't publish. On the JVM,
you need Java 17, because Meeseeks 1.1.1 publishes Java 17 bytecode and a public inline API. The
artifact id is `store6-mutations-drain-meeseeks` in the `org.mobilenativefoundation.store` group.

## Understand the adapter

The adapter maps a scheduled activation to a bounded mutation drain:

1. The host or the OS gives Meeseeks a chance to run.
2. Meeseeks dispatches `StoreDrainWorker` with a `StoreDrainPayload` that holds the store name.
3. The worker passes that name through `MeeseeksDrainScheduler` to its attached
   `MutationDrainCoordinator`.
4. The coordinator runs a bounded `MutationStore.drain` pass for the registered store.
5. The mutation engine writes acknowledgement progress and remaining intent to the journal. The
   coordinator then decides from that journal state whether another activation is needed.

The adapter never initializes Meeseeks, and it doesn't own the mutation transport or connectivity
monitoring. Your host owns those. Store 6 owns mutation state in its journal, and Meeseeks owns
scheduling state. A successful worker result means that no pending intent remains, or that the
remaining work already has a follow up scheduled. Dead letters are terminal and can still exist.
Inspect the journal to decide whether the edit settled.

## Wire the host

Construct `MeeseeksDrainScheduler` before you initialize Meeseeks, and return the same
`BGTaskManager` from its `manager` lambda for the scheduler's whole lifetime. In your one
`Meeseeks.initialize` block, register `StoreDrainPayload` with `StoreDrainWorker`. If your app
already has a manager and other workers, add this registration to the existing block.

This JVM wiring expects `appContext`, the built `users` store, and `scope` from the host. The
[source file](https://github.com/MobileNativeFoundation/Store/blob/v6.0.0-alpha01/mutations-drain-meeseeks/src/jvmTest/kotlin/org/mobilenativefoundation/store6/mutations/drain/meeseeks/docs/MeeseeksWiringDocsSnippet.kt)
has the full imports. Add `@OptIn(ExperimentalStoreApi::class)` to the enclosing function, or
`@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)` to the file. The
annotation inside the snippet applies only to the declaration after it.

```kotlin
@OptIn(ExperimentalStoreApi::class)   // required: the whole module is experimental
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

Both constraint flags are `false`, because Meeseeks doesn't support network or charging constraints
on the JVM. The last launch stands for an activation from your host, such as app start or a
reconnect. It is separate from `watch`, so a reconnect in the foreground can retry pending work
even when no new mutation was enqueued.

On the JVM, Meeseeks 1.1.1 initializes, but scheduled tasks don't run with its bundled Quartz
store. A recovery scan also fails when the Meeseeks database holds a payload type that the current
process didn't register. Use `InProcessDrainScheduler` on the JVM until these upstream issues are
fixed.

## Set up Android

Keep the manager and coordinator at application scope. Your `Application` initializes Meeseeks,
registers `StoreDrainPayload`, implements WorkManager's `Configuration.Provider`, and adds
`MeeseeksWorkerFactory` to a `DelegatingWorkerFactory`. Register the rebuilt mutation store before
you start its coordinator watch.

See the
[Android host example](https://github.com/MobileNativeFoundation/Store/blob/v6.0.0-alpha01/mutations-drain-meeseeks/README.md#android)
and the
[Meeseeks 1.1.1 Android guide](https://github.com/matt-ramotar/meeseeks/blob/171c1a1301f7486b53b881cdcfaac6767c273276/docs/platforms/android.md).
Android supports the `requiresNetwork` and `requiresCharging` constraints. WorkManager can still
defer an eligible request under Doze, App Standby, or other background restrictions. The durable
mutation journal lets a later run resume from the same pending intent.

## Set up iOS

Initialize one manager at application scope and register `StoreDrainPayload`, as in the
[iOS host example](https://github.com/MobileNativeFoundation/Store/blob/v6.0.0-alpha01/mutations-drain-meeseeks/README.md#ios).
Complete the host configuration in the
[Meeseeks 1.1.1 iOS guide](https://github.com/matt-ramotar/meeseeks/blob/171c1a1301f7486b53b881cdcfaac6767c273276/docs/platforms/ios.md),
including the app refresh and processing background modes. Add both Meeseeks identifiers to
`BGTaskSchedulerPermittedIdentifiers`:

```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>dev.mattramotar.meeseeks.task.refresh</string>
    <string>dev.mattramotar.meeseeks.task.processing</string>
</array>
```

iOS supports the network and charging constraints, but `BGTaskScheduler` decides when an eligible
task runs. These grants are best effort, and a force quit can suppress them until the user opens
the app again. Background activations also don't run while the app is in the foreground. Connect an
app active or reachability signal to `coordinator.runActivation("com.example.users")`, so a
reconnect without a new edit can make progress. On the next app open, rebuild the durable store,
register the same name, and then start the watch or run reconciliation.

## Compare platform behavior

| Platform | Scheduler         | Constraint handling                                    | What to expect                                                                                                                                     |
| -------- | ----------------- | ------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| Android  | WorkManager       | Supports `requiresNetwork` and `requiresCharging`.     | WorkManager defers work until constraints and the system's background policy allow it. Doze and app restrictions can extend the delay.             |
| iOS      | `BGTaskScheduler` | Supports `requiresNetwork` and `requiresCharging`.     | The OS grants runs on a best effort basis. A reconnect in the foreground and recovery after a force quit need a host trigger or the next app open. |
| JVM      | Quartz            | Network and charging constraints fail at registration. | Meeseeks 1.1.1 doesn't run scheduled tasks and can't recover with unknown payload types. Use `InProcessDrainScheduler`.                            |
| JS       | Meeseeks runner   | Network and charging constraints fail at registration. | Nothing runs beyond the live page or process. Use `InProcessDrainScheduler`.                                                                       |

The adapter forwards the two properties of `DrainConstraints`. It doesn't expose every Meeseeks
precondition or scheduling option. Each activation is delivered at least once, and passes are
idempotent, so replays and overlapping activations are safe. Your mutation endpoint must still be
idempotent. The [server guide](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md) defines that contract.

## Troubleshoot

### The worker reports an unknown registration

Rebuild the `MutationStore`, construct the scheduler, and initialize Meeseeks with
`register<StoreDrainPayload>`. Then attach the coordinator and register the store under the
persisted name before you start `watch`. Without the payload registration, Meeseeks can't dispatch
`StoreDrainWorker`. After the coordinator is attached, a worker that arrives before store
registration receives `DrainPassOutcome.Unavailable`, which maps to `TaskResult.Failure.Transient`.
An activation before the coordinator is attached fails, because the scheduler isn't attached.
Finish rebuilding the host before you accept activations, and keep the journal for a later attempt.

### An old task no longer finds its store

`StoreDrainPayload` persists the registration name. Keep the name stable across releases. A rename
doesn't rewrite scheduler payloads that were already persisted.

### A reconnect in the foreground does nothing

`watch` reacts to a new `MutationEnqueued` event. A reconnect without another edit needs an
explicit `runActivation` call from your app active or reachability hook. Don't call it from
`MutationServer`, mutator, conflict policy, source of truth, or watch handler code, because the
drain path holds a mutex for each store that doesn't allow reentry.

### Registration rejects the default constraints

`DrainConstraints` defaults `requiresNetwork` to `true`. The JVM and JS reject that constraint in
`coordinator.register` instead of dropping it. Set both flags to `false` only when that is correct
for your host, or use `InProcessDrainScheduler`.

### Pending work disappears after a restart

The default mutation journal is in memory. Install durable journal storage before you rely on a
process restart, a reboot, or a later OS grant. Meeseeks can't recreate mutation intent that Store
didn't persist.

### JVM recovery fails while listing tasks

When the Meeseeks database holds a payload type that the current process didn't register,
`listTasks` throws `IllegalArgumentException` with `Unknown payload type id`. The adapter's
recovery scan then can't reach its task. Use `InProcessDrainScheduler` on the JVM.

### The worker succeeds while work remains

`TaskResult.Success` can mean that the drain cleared, or that the coordinator already scheduled a
later pass for the remaining work. It can also come with dead letters, because dead letters are
terminal. Read `pendingWrites()` and `deadLetters()` for the mutation state. A worker result is not
a server receipt or a settlement signal.

### Scheduling looks duplicated

The scheduler tracks one pending slot for each store name, but recovery can find several platform
tasks for that name. Keep the server idempotent, and inspect the journal after each pass.

## Test your host

Run the full user journey in the app that owns the manager and the mutation store:

1. Turn off connectivity, enqueue an edit, and confirm that `pendingWrites()` holds the durable
   intent before you end the process.
2. Restore connectivity with the app in the foreground, without a new edit. Trigger the app active
   or reachability hook, and confirm that the existing intent drains.
3. Make another offline edit, leave the app, and reopen it. Confirm that the rebuilt store uses the
   same journal and registration name before the first activation.
4. Cancel or unregister while an activation is pending, then inspect its durable phase,
   `pendingWrites()`, and `deadLetters()`. Register and activate again, and confirm that the intent
   recovers. A pass in flight can advance the journal before the cancellation.
5. On a real Android or iOS device, wait for a background run under the network and charging
   conditions you intend. A simulator command doesn't show that the OS grants background time in
   production.
6. After every activation, inspect `pendingWrites()` and `deadLetters()`. Backend receipts and the
   confirmed UI value should match the journal.

Use [Inspection](https://store.mobilenativefoundation.org/llms/store6/mutations/inspection.md) to check the journal state last.
