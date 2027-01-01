# Test mutations

Use the production function that builds the `mutationStore`, and replace only the server, the storage, and the clock. No fake exists for `MutationStore`.

The examples use the app types `User`, `UserKey`, and `Rename`, a `UserMutators` class that holds the registry and its `rename` ref, the app's `sendQueuedWrites` function, and this factory. The `syncing-offline-writes-with-store6` skill has a `sendQueuedWrites` to copy.

```kotlin
@OptIn(ExperimentalStoreApi::class)
fun userStore(
    mutators: UserMutators,
    server: FakeUserServer,
    sourceOfTruth: SourceOfTruth<UserKey, User>,
    bookkeeper: Bookkeeper,
    journal: MutationJournalStorage,
): MutationStore<UserKey, User> =
    mutationStore(
        registry = mutators.registry,
        server = server,
        keyResolver = MutationKeyResolver { identity -> UserKey(identity.canonicalId) },
        valueCodecVersion = 1,
        valueCodec = UserCodec,
    ) {
        fetcherOfResult { key -> server.load(key) }
        persistence(sourceOfTruth)
        bookkeeper(bookkeeper)
        journalStorage(journal)
    }
```

## Fake server

It keeps one result for each idempotency key, as the real endpoint must:

```kotlin
@OptIn(ExperimentalStoreApi::class)
class FakeUserServer : MutationServer<UserKey, User> {
    val users = mutableMapOf("42" to User("42", "Ada"), "7" to User("7", "Alan"))
    val receivedKeys = mutableListOf<String>()
    var applied = 0
    var offline = false
    var loseNextResponse = false
    var conflictOnce = false
    private val results = mutableMapOf<String, MutationAck<UserKey, User>>()

    fun load(key: UserKey): FetcherResult<User> {
        check(!offline) { "offline" }
        val user = users[key.canonicalId()] ?: return FetcherResult.Deleted
        return FetcherResult.Success(user)
    }

    override suspend fun push(request: MutationPush<UserKey, User>): MutationAck<UserKey, User> {
        check(!offline) { "offline" }
        receivedKeys += request.idempotencyKey
        if (conflictOnce) {
            conflictOnce = false
            throw StoreResults.exception(StoreResults.conflict(serverMeta = null, message = "changed"))
        }
        val result =
            results.getOrPut(request.idempotencyKey) {
                applied += 1
                val id = request.identity.canonicalId
                when (val mine = request.mine) {
                    is MutationPresence.Present -> {
                        users[id] = mine.value
                        MutationPresentAck(authoritative = mine.value, etag = null, canonicalKey = null)
                    }
                    MutationPresence.Absent -> {
                        users.remove(id)
                        MutationAbsentAck(etag = null)
                    }
                }
            }
        if (loseNextResponse) {
            loseNextResponse = false
            error("connection lost after the server saved the write")
        }
        return result
    }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(confirmedThroughSequence = request.retiredThroughSequence)
}
```

## The five tests to write first

```kotlin
@OptIn(ExperimentalStoreApi::class)
class UserWritesTest {
    private val key = UserKey("42")
    private val mutators = UserMutators()
    private val server = FakeUserServer()
    private val sourceOfTruth = FakeSourceOfTruth<UserKey, User>()
    private val bookkeeper = FakeBookkeeper()
    private val journal = InMemoryMutationJournalStorage()

    private fun openStore() = userStore(mutators, server, sourceOfTruth, bookkeeper, journal)

    @Test
    fun offlineEditIsVisibleAndStaysQueued() = runTest {
        val users = openStore()
        users.get(key)
        server.offline = true

        users.mutate(key, mutators.rename, Rename("Grace"))
        users.drain(key)

        val shown =
            users.stream(key)
                .filterIsInstance<StoreResult.Data<User>>()
                .first { it.origin == Origin.OVERLAY }
        assertEquals("Grace", shown.value.name)
        assertEquals("Ada", users.get(key).name)
        assertEquals(1, users.pendingWrites().size)
        users.close()
    }

    @Test
    fun everyKeyIsSentWhenTheNetworkReturns() = runTest {
        val users = openStore()
        val other = UserKey("7")
        users.get(key)
        users.get(other)
        server.offline = true
        users.mutate(key, mutators.rename, Rename("Grace"))
        users.mutate(other, mutators.rename, Rename("Edsger"))
        users.sendQueuedWrites(ignoreBackoff = false)
        assertEquals(2, users.pendingWrites().size)

        server.offline = false
        users.sendQueuedWrites(ignoreBackoff = true)

        assertEquals("Grace", server.users.getValue("42").name)
        assertEquals("Edsger", server.users.getValue("7").name)
        assertEquals(emptyList(), users.pendingWrites())
        users.close()
    }

    @Test
    fun queuedEditIsSentAfterARestart() = runTest {
        val first = openStore()
        first.get(key)
        first.mutate(key, mutators.rename, Rename("Grace"))
        first.close()

        val second = openStore()
        second.drain()

        assertEquals("Grace", server.users.getValue("42").name)
        assertEquals(emptyList(), second.pendingWrites())
        assertEquals(emptyList(), second.deadLetters())
        second.close()
    }

    @Test
    fun repeatedPushIsAppliedOnce() = runTest {
        val users = openStore()
        users.get(key)
        users.mutate(key, mutators.rename, Rename("Grace"))
        server.loseNextResponse = true

        users.drain(key)
        users.drain(key)

        assertEquals(2, server.receivedKeys.size)
        assertEquals(1, server.receivedKeys.distinct().size)
        assertEquals(1, server.applied)
        users.close()
    }

    @Test
    fun serverWinsAConflictOnTheSecondDrain() = runTest {
        val users = openStore()
        users.get(key)
        users.mutate(key, mutators.rename, Rename("Grace"))
        server.users["42"] = User("42", "Edith")
        server.conflictOnce = true

        users.drain(key)
        assertEquals(MutationPendingState.REFRESHING, users.pending(key).single().state)
        users.drain(key)

        assertEquals("Edith", users.get(key).name)
        assertEquals(emptyList(), users.pendingWrites())
        users.close()
    }
}
```

If the store has a merge policy, change the last test to expect the merged value.

- **Wait for the overlay in `stream`.** A new collector can receive the confirmed value first, so a test that takes the first `Data` fails now and then.
- **Use `drain(key)` to retry in a test.** `drain()` skips a write whose backoff is open, so a second `drain()` right after a failure or a conflict can do nothing.
- **Use two keys in one namespace in the reconnect test.** A failed write blocks the other keys in its namespace, so a test with one key cannot show that the app sends the rest.
- **A second store over the same `InMemoryMutationJournalStorage` object is only a simulated restart.** To test the real file, open `SqlDelightMutationJournalStorage` twice over one database file. Close the first store before you use the second one. From `6.0.0-alpha02`, the second store throws `IllegalStateException` while the first is open.
- **Assert on `pendingWrites()` and `deadLetters()`**, not on `events`. Events can be dropped.
- **Test each merge policy as a plain function too**, for example `MutationMerges.lastWriteWins { it.updatedAtEpochMillis }`, including the cases where one side is `MutationPresence.Absent`.

## Drain coordinator

This needs `6.0.0-alpha02` or later. Pass `backgroundScope` to `InProcessDrainScheduler`, so that its delays use virtual time and end with the test:

```kotlin
@OptIn(ExperimentalStoreApi::class)
class UserDrainTest {
    @Test
    fun activationSendsTheQueuedEdit() = runTest {
        val key = UserKey("42")
        val mutators = UserMutators()
        val server = FakeUserServer()
        val users =
            userStore(mutators, server, FakeSourceOfTruth(), FakeBookkeeper(), InMemoryMutationJournalStorage())
        users.get(key)
        users.mutate(key, mutators.rename, Rename("Grace"))
        val coordinator = mutationDrainCoordinator(InProcessDrainScheduler(backgroundScope))
        coordinator.register("com.example.users", users)

        val outcome = coordinator.runActivation("com.example.users")

        assertIs<DrainPassOutcome.Cleared>(outcome)
        assertEquals("Grace", server.users.getValue("42").name)
        coordinator.close()
        users.close()
    }
}
```

`runActivation` returns after the pass, so the test needs no waiting. `Cleared` means that no write is queued, but `deadLetters()` can still have entries.

A unit test cannot show that WorkManager or BGTaskScheduler starts a pass. Check that on a device.
