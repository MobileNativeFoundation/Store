---
name: syncing-offline-writes-with-store6
description: Use when an app writes data through Store 6 (org.mobilenativefoundation.store6.mutations). This includes offline edits, optimistic UI, a write queue that survives a restart, a MutationServer or idempotent endpoint, conflict handling, sending queued writes in the background on Android or iOS, or being unsure whether a Store 6 mutation API exists. For reads, keys, and persistence, use building-a-store6-data-layer. To port MutableStore or Updater, start with migrating-to-store6.
---

# Syncing offline writes with Store 6

## Overview

A mutation store records each write in a journal, shows it in `stream` at once, and sends it to your server when something calls `drain`. **Nothing sends a write by itself.** Your app owns the journal storage, the server call, and the trigger.

Store 6 is in alpha, and the mutation API is experimental in every release up to `6.0.0-alpha04`. From `6.0.0-alpha05`, it needs almost no opt in, but it can still change until `6.0.0-beta01`. Confirm that the team accepts an API that can change in any release. **If a spelling is not in this skill, its references, the linked pages, or Store 6 source that you can check, assume it does not exist and say so.**

## Ground truth

- **Artifacts:** all are in the group `org.mobilenativefoundation.store`. Keep the version that the project already declares, and import `store6-bom` so that every Store 6 artifact has the same one.

  | Artifact | Use | First release |
  | --- | --- | --- |
  | `store6-mutations` | `mutationStore`, mutators, `MutationServer` | `6.0.0-alpha01` |
  | `store6-mutations-sqldelight` | a journal that survives a restart | `6.0.0-alpha01` |
  | `store6-mutations-conflicts` | ready made merge policies | `6.0.0-alpha01` |
  | `store6-mutations-drain` | a coordinator that runs drain passes | `6.0.0-alpha02` |
  | `store6-mutations-drain-meeseeks` | drain passes that WorkManager or BGTaskScheduler starts | `6.0.0-alpha02` |

  Before you add a drain artifact, check that [Maven Central](https://repo1.maven.org/maven2/org/mobilenativefoundation/store/store6-bom/maven-metadata.xml) lists `6.0.0-alpha02` or later.
- **Packages:** `org.mobilenativefoundation.store6.mutations`, `.mutations.sqldelight`, `.mutations.conflicts`, `.mutations.drain`, and `.mutations.drain.meeseeks`. `MutationJournalStorage` and `InMemoryMutationJournalStorage` are in `.mutations.storage`. `StoreResults`, `FetcherResult`, `SourceOfTruth`, and `Bookkeeper` are in `org.mobilenativefoundation.store6.core.seam`. `StoreResult`, `Origin`, `Freshness`, and `ExperimentalStoreApi` are in `org.mobilenativefoundation.store6.core`.
- **Opting in:** up to `6.0.0-alpha04`, every declaration needs `@OptIn(ExperimentalStoreApi::class)`. From `6.0.0-alpha05`, `mutationStore` and the types that it takes do not. `StoreResults`, `keyEvents`, `store6-mutations-drain-meeseeks`, `store6-mutations-testing`, your own journal storage, and the sources of truth and bookkeepers from `store6-sqldelight`, `store6-room`, and `store6-file` still need it.
- **Factory:** `mutationStore(registry, server, keyResolver, valueCodecVersion, valueCodec) { fetcherOfResult { } }` returns a `MutationStore<K, V>`, which is also a `Store<K, V>`. The block also takes `persistence`, `bookkeeper`, `journalStorage`, `conflicts`, `clientId`, `freshnessValidator`, `telemetry`, `wallClock`, and `maxIdleKeys`. From `6.0.0-alpha03`, it also takes `dispatcher(...)`, which sets where fetches run, and `parentScope(...)`, which closes the store when the scope is cancelled.
- **Writing:** `mutate(key, ref, args)` adds one write to the journal and returns its mutation id. It does not send it. `MutableStore`, `Updater`, and `store.write(...)` do not exist in Store 6.
- **Sending:** a drain is one pass, and it does not loop until a push succeeds.
  - `drain()` looks at every key and skips a write whose retry backoff is still open.
  - `drain(key)` looks at one key and ignores backoff.
  - `drain(overrideBackoff = true)` looks at every key and ignores backoff. It needs `6.0.0-alpha02`.
  - The backoff has no public setting. After repeated failures it can last up to 5 minutes. It also delays the next step of a conflict.
- **One stuck write blocks its namespace.** A write that failed or met a conflict owns its namespace until it leaves the queue or moves to `deadLetters()`. While it does, `drain(otherKey)` sends nothing, and each `drain()` sends only the owner's key in that namespace, even in the pass that confirms the owner or moves it to `deadLetters()`. The other keys need another pass. See [Send queued writes](#send-queued-writes).
- **Inspecting:** `pending(key)`, `pendingWrites()`, and `deadLetters()` read the journal. `events` can drop entries and does not replay them, so use it for logs and never to decide that a write was sent.

## Workflow

1. **Define the writes.** Register each kind of write once in a `mutatorRegistry` with `update`, `create`, `delete`, `upsert`, or the general `mutator`. `delete(id, stales)` takes no version or codec, and its argument in `mutate` is `Unit`. Keep the refs with the registry that made them, because `mutate` rejects a ref from another registry. A projector must be pure: no clock, random value, or I/O. Pass a timestamp or a new id in the arguments. `stales` names the other keys and namespaces to invalidate after the server accepts the write.
2. **Implement `MutationServer`.** The endpoint must be idempotent on `idempotencyKey`, because a write can arrive twice. See [references/server.md](references/server.md).
3. **Choose what happens on a conflict.** The server wins by default. See [references/conflicts.md](references/conflicts.md).
4. **Make the queue survive a restart.** The default journal is in memory. A durable queue needs a durable journal, a durable source of truth, and its bookkeeper. Give each mutation store its own journal database. See [references/journal.md](references/journal.md).
5. **Show pending writes.** See [Show pending writes](#show-pending-writes).
6. **Trigger drains.** From `6.0.0-alpha02`, use the coordinator in [references/background-drain.md](references/background-drain.md). On `6.0.0-alpha01`, call the function in [Send queued writes](#send-queued-writes) from an app scope at launch, when the app returns to the foreground, when the network returns, and after `mutate`.
7. **Handle writes that cannot be sent.** The store never sends a write in `deadLetters()` again. Show it or log it. From `6.0.0-alpha03`, call `requeueDeadLetter` to queue it again as a new write, or `discardDeadLetter` to remove it. Check its `acceptance` first, because the server may have accepted it. See [Dead letters](references/journal.md#dead-letters). On an earlier version, submit a new write if the user still wants it, but not if the failure's `detail` is `ack-value-encode`, because the server accepted that write.
8. **Plan sign out.** `clearAll()` does not empty the journal. A write that is still queued can go out later, under the next account. See [Sign out](references/journal.md#sign-out).
9. **Test it.** Cover at least an offline write, two keys in one namespace, a restart, a repeated push, and a conflict. The `testing-store6-code` skill has examples. If it is not installed, read [guides/testing](https://store.mattramotar.dev/llms/store6/guides/testing.md) and [mutations/testing](https://store.mattramotar.dev/llms/store6/mutations/testing.md).

## Example

`User`, `UserKey`, `Rename`, their codecs, and `UserApi` are app types. A codec is a `MutationCodec<T>` with `encode(value): ByteArray` and `decode(version, bytes): T`.

```kotlin
@OptIn(ExperimentalStoreApi::class)
class UserMutators {
    lateinit var rename: MutatorRef<UserKey, User, Rename>
        private set

    val registry: MutatorRegistry<UserKey, User> =
        mutatorRegistry {
            rename =
                update(
                    id = "rename-user",
                    version = 1,
                    codec = RenameCodec,
                    stales = { _, _ -> StaleSet(keys = emptySet(), namespaces = emptySet()) },
                    project = { user, args -> user.copy(name = args.name) },
                )
        }
}

@OptIn(ExperimentalStoreApi::class)
fun userStore(
    mutators: UserMutators,
    api: UserApi,
    server: MutationServer<UserKey, User>,
    sourceOfTruth: SourceOfTruth<UserKey, User>, // RoomSourceOfTruth or SqlDelightSourceOfTruth
    bookkeeper: Bookkeeper, // RoomBookkeeper or SqlDelightBookkeeper
    journal: MutationJournalStorage, // SqlDelightMutationJournalStorage
): MutationStore<UserKey, User> =
    mutationStore(
        registry = mutators.registry,
        server = server,
        keyResolver = MutationKeyResolver { identity ->
            if (identity.namespace == "users") UserKey(identity.canonicalId) else null
        },
        valueCodecVersion = 1,
        valueCodec = UserCodec,
    ) {
        fetcherOfResult { key ->
            val user = api.find(key.id) // null when the server answers 404
            if (user == null) FetcherResult.Deleted else FetcherResult.Success(user)
        }
        persistence(sourceOfTruth)
        bookkeeper(bookkeeper)
        journalStorage(journal)
    }

@OptIn(ExperimentalStoreApi::class)
suspend fun rename(users: MutationStore<UserKey, User>, mutators: UserMutators) {
    users.mutate(UserKey("42"), mutators.rename, Rename("Grace")) // queued and visible in stream
    users.sendQueuedWrites(ignoreBackoff = false) // defined in the next section
}
```

`keyResolver` rebuilds a key from its stored namespace and canonical id after a restart. The rebuilt key must have exactly those two values.

Use `fetcherOfResult`, and return `FetcherResult.Deleted` for a value that the server does not have. After a conflict, the store fetches the value again. If the fetcher throws for a missing value, that write never finishes, and it blocks its namespace.

## Send queued writes

On `6.0.0-alpha01`, call this function for each trigger. Pass `ignoreBackoff = true` at launch, when the app returns to the foreground, and when the network returns. Pass `false` after `mutate`:

```kotlin
@OptIn(ExperimentalStoreApi::class)
suspend fun MutationStore<UserKey, User>.sendQueuedWrites(ignoreBackoff: Boolean) {
    val seenConflicts = pendingWrites().conflictIds().toMutableSet()
    do {
        val before = pendingWrites()
        before
            .distinctBy { it.namespace to it.canonicalId }
            .filter { ignoreBackoff || it.attempt == 0 || it.state == MutationPendingState.REFRESHING }
            .forEach { write -> attempt { drain(UserKey(write.canonicalId)) } }
        attempt { drain() }
        val after = pendingWrites()
        val newConflict = seenConflicts.addAll(after.conflictIds())
    } while (newConflict || after.size in 1 until before.size)
}

@OptIn(ExperimentalStoreApi::class)
private fun List<PendingIntent>.conflictIds(): List<String> =
    filter { it.state == MutationPendingState.REFRESHING }.map { it.mutationId }

private suspend fun attempt(send: suspend () -> Unit) {
    try {
        send()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("Drain failed, the journal keeps the write: $e") // use the app's logger
    }
}
```

- It runs another pass only while the queue gets shorter or a new conflict appears, so it stops when the device is offline.
- **`drain` can throw.** A failed push does not throw. `drain(key)` throws when the fetch after a conflict fails, or when the source of truth can't read the key's current value. On `6.0.0-alpha01`, `drain()` throws in both cases too. A failed journal read or write can make either one throw. An uncaught exception in `appScope.launch { users.drain() }` crashes an Android app.
- An exception ends a `drain()` pass before it reaches the remaining writes. With `ignoreBackoff = true`, the function calls `drain(key)` for each key first, which still reaches them. With `false`, a write that failed before can wait for the next call that passes `true`.
- If the store has keys in more than one namespace, build each key with the same code as the `keyResolver`.
- The store must stay open until the function returns. Before you close it, cancel the job that runs the function and wait for the job to end.

## Show pending writes

- Collect `stream`. A pending write appears there as `StoreResult.Data` with `origin == Origin.OVERLAY`. The origin stays the confirmed one when the pending value equals the confirmed value. Show "Saving" from that origin and never from `isStale`, which is `false` on such a frame.
- Don't use `Freshness.MaxAge` for a stream that must show pending writes. It hides a value that is older than the bound, and the pending updates of that value, until a fetch succeeds. From `6.0.0-alpha03`, that also happens while the stream is open.
- `get` returns only the confirmed value. It never includes a pending write.
- An optimistic delete of a confirmed value appears as `Loading`, not as an error. Remove the value from the screen. In a mutation store, don't keep the old value on `Loading`. After the server confirms the delete, the default policy fetches again and emits `Error` with `StoreError.Missing`. Show that as a deleted value and not as a failure.
- For a value that exists only on this device, collect `stream(key, Freshness.LocalOnly)`. With the default policy, the store also asks the server for the value. When the server answers that it does not exist, or the fetch fails, the stream emits `Error`. From `6.0.0-alpha02`, the stream then emits the optimistic value again, so render the latest result and don't treat that `Error` as a failed create. On `6.0.0-alpha01`, the last result is `Error` or `Loading` while the create is still queued.
- A `LocalOnly` stream never fetches. From `6.0.0-alpha02`, it emits `Error` with `StoreError.Missing` when the key has no confirmed value and no optimistic value. That includes a value after the server confirms its delete, and a queued create that a queued delete undoes. On `6.0.0-alpha01`, the last result in those cases is `Loading`.
- For counts or a list of unsent changes, read `pendingWrites()` again after each change. It is a snapshot and not a flow.

## Common mistakes

| Mistake | Reality |
| --- | --- |
| Calling `mutate` and expecting the write to be sent | `mutate` only queues. Something must call `drain`, or run a coordinator. |
| `while (pendingWrites().isNotEmpty()) drain()` | A failed write stays queued and `drain()` skips it during backoff, so this loop spins. Use [`sendQueuedWrites`](#send-queued-writes), which stops when a pass makes no progress. |
| One `drain()` for each trigger | After a failure, one pass sends one key in the namespace, and the other keys wait for the next trigger. |
| A durable journal without a durable source of truth | After a restart, `update` finds no value to change. The write stays queued and blocks later writes to that key until something fetches the value. |
| One journal shared by two mutation stores | On `6.0.0-alpha01`, a global drain in one store moves the other store's writes to `deadLetters()`. From `6.0.0-alpha02`, the second open store throws `IllegalStateException` on its first read or write. Use one database for each store. |
| Creating a new store on a journal without closing the old store | From `6.0.0-alpha02`, the new store throws `IllegalStateException` until the old one closes. Keep one store for each journal, and call `close()` before you replace it. |
| `withTimeout` inside `push` | Its timeout is a `CancellationException`, so it cancels the whole drain. Use `withTimeoutOrNull` and throw another exception on `null`. |
| Throwing any exception for HTTP 409 or 412 | Only `StoreResults.exception(StoreResults.conflict(...))` is a conflict, and from `6.0.0-alpha05` also `MutationConflictException`. After any other exception except `MutationRejectedException`, the store sends the same write again. |
| Expecting one drain to resolve a conflict | The first pass records it and stops. A later pass fetches the server's value and then merges. `drain()` waits for the backoff first, and `drain(key)` does not. |
| Treating a write that the server rejects as a failed request | The store sends it again without a limit, and it blocks every other write in the namespace. Throw `MutationRejectedException` for it, or a conflict before `6.0.0-alpha04`. |
| Reading a clock in a projector | The projector runs many times. Put the timestamp in the arguments. |
| Removing a mutator or an old codec version in an app update | A queued write that needs it becomes a dead letter. Keep it until no install can still have such a write. |
| `clearAll()` on sign out and nothing else | The journal keeps the queued writes. |

## References

- [references/server.md](references/server.md): `MutationServer`, idempotency, timeouts, deletes, and ids that the server assigns
- [references/conflicts.md](references/conflicts.md): preconditions, ready made merge policies, and custom merges
- [references/journal.md](references/journal.md): SQLDelight journal setup, threads, sign out, and app updates
- [references/background-drain.md](references/background-drain.md): the drain coordinator, WorkManager, and BGTaskScheduler

## Documentation pages

The pages describe the release that the [quickstart](https://store.mattramotar.dev/llms/store6/quickstart.md) names. For another version, check each spelling against the API dump at that version's tag, for example <https://raw.githubusercontent.com/MobileNativeFoundation/Store/v6.0.0-alpha01/mutations/api/jvm/mutations.api>.

[mutations](https://store.mattramotar.dev/llms/store6/mutations.md), [quickstart](https://store.mattramotar.dev/llms/store6/mutations/quickstart.md), [mutators](https://store.mattramotar.dev/llms/store6/mutations/mutators.md), [pending-write-ui](https://store.mattramotar.dev/llms/store6/mutations/pending-write-ui.md), [server](https://store.mattramotar.dev/llms/store6/mutations/server.md), [conflicts](https://store.mattramotar.dev/llms/store6/mutations/conflicts.md), [aliases](https://store.mattramotar.dev/llms/store6/mutations/aliases.md), [drain-and-restart](https://store.mattramotar.dev/llms/store6/mutations/drain-and-restart.md), [journal-storage](https://store.mattramotar.dev/llms/store6/mutations/journal-storage.md), [inspection](https://store.mattramotar.dev/llms/store6/mutations/inspection.md), [background-work](https://store.mattramotar.dev/llms/store6/mutations/background-work.md), [meeseeks](https://store.mattramotar.dev/llms/store6/meeseeks.md)

---

Last verified against the `v6.0.0-alpha01` tag (`232eb2c0`). Parts marked `6.0.0-alpha02` were verified before that release: what `stream` emits after an error against commit `31c5ac2c` with the fix for that behavior applied, when a `LocalOnly` stream reports a missing value against commit `ac658ead` with the fix for that behavior applied, the limit of one open store for each journal against commit `6e162eda`, an acknowledged value that the codec cannot encode against commit `ac658ead` with the fix for it applied, and the rest against commit `ac69c54d`. Parts marked `6.0.0-alpha03` were verified before that release: `dispatcher` and `parentScope` with the change that adds them applied, saving an accepted write in one transaction with the change that adds it applied, what an open `MaxAge` stream hides against commit `7ae0d20d`, the actions on dead letters against commit `06545290` with the change that adds them applied, and what a conflict does when the codec cannot copy the server's value against commit `06545290` with the fix for it applied. Parts marked `6.0.0-alpha04` were verified before that release, against commit `3a546a63` with the change that adds them applied. Verify spellings again if you target another release.
