@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Covers the dispatcher and parent scope that a caller sets on the mutation store builder. */
class MutationStoreCoroutineConfigTest {
    private val key = MutationsTestKey("coroutine-config")

    @Test
    fun testDispatcher_drivesFetchInVirtualTime() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val store =
                fixture.open {
                    fetcher {
                        delay(10.minutes)
                        "value"
                    }
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }

            val request = async { store.get(key) }
            advanceTimeBy(10.minutes)
            assertFalse(request.isCompleted, "the fetch must still be waiting at 10 minutes")

            runCurrent()

            assertTrue(request.isCompleted, "the fetch must finish as soon as its delay ends")
            assertEquals("value", request.await())
            assertEquals(10.minutes.inWholeMilliseconds, currentTime)
        }

    @Test
    fun cancellingParentScope_closesMutationStoreLikeClose() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val parent = CoroutineScope(Job())
            val fetchStarted = CompletableDeferred<Unit>()
            val fetchCancelled = CompletableDeferred<Unit>()
            val store =
                fixture.open {
                    fetcher {
                        fetchStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            fetchCancelled.complete(Unit)
                        }
                    }
                    parentScope(parent)
                }
            val request =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { store.get(key) }
                }
            fetchStarted.await()

            parent.cancel(CancellationException("The owner is gone."))

            val failure = assertIs<CancellationException>(request.await().exceptionOrNull())
            assertEquals("Store is closed.", failure.message)
            fetchCancelled.await()
            assertStoreClosed(store, fixture)
        }

    @Test
    fun cancellingParentScope_endsAnActiveStream() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val parent = CoroutineScope(Job())
            val store =
                fixture.open {
                    fetcher { "value" }
                    parentScope(parent)
                }
            val received = CompletableDeferred<Unit>()
            val collector =
                async {
                    runCatching {
                        store.stream(key).collect { result ->
                            if (result is StoreResult.Data) received.complete(Unit)
                        }
                    }
                }
            received.await()

            parent.cancel()

            val failure = assertIs<CancellationException>(collector.await().exceptionOrNull())
            assertEquals("Store is closed.", failure.message)
        }

    @Test
    fun cancellingParentScope_closesTheMutationStoreBeforeItCancelsAFetch() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val parent = CoroutineScope(Job())
            val fetchStarted = CompletableDeferred<Unit>()
            val duringCancellation = CompletableDeferred<Result<List<PendingIntent>>>()
            lateinit var store: MutationStore<MutationsTestKey, String>
            store =
                fixture.open {
                    fetcher {
                        fetchStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            duringCancellation.complete(runCatching { store.pendingWrites() })
                        }
                    }
                    // Runs the fetch's cleanup inside cancel(), before the scope reaches its next child.
                    dispatcher(Dispatchers.Unconfined)
                    parentScope(parent)
                }
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runCatching { store.get(key) }
            }
            fetchStarted.await()

            parent.cancel()

            assertEquals(
                "Store is closed.",
                duringCancellation.await().exceptionOrNull()?.message,
            )
        }

    @Test
    fun cancellingParentScope_releasesTheJournalToTheNextStore() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val journal = InMemoryMutationJournalStorage()
            val parent = CoroutineScope(Job())
            val first = fixture.open(journal) { parentScope(parent) }
            val mutationId = first.mutate(key, fixture.append, "+queued")

            parent.cancel()

            val second = fixture.open(journal)
            try {
                assertEquals(
                    listOf(mutationId),
                    second.pendingWrites().map(PendingIntent::mutationId),
                )
                second.drain()
                assertEquals(emptyList(), second.pendingWrites())
                assertEquals(1, fixture.server.receivedPushes.size)
            } finally {
                second.close()
            }
        }

    @Test
    fun parentScopeCancelledDuringPush_leavesTheWriteToTheNextStore() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val journal = InMemoryMutationJournalStorage()
            val parent = CoroutineScope(Job())
            val pushStarted = CompletableDeferred<Unit>()
            val pushGate = CompletableDeferred<Unit>()
            fixture.server.pushBehavior = { _, value ->
                pushStarted.complete(Unit)
                pushGate.await()
                MutationPresentAck(authoritative = value, etag = null, canonicalKey = null)
            }
            val first = fixture.open(journal) { parentScope(parent) }
            first.mutate(key, fixture.append, "+queued")
            val interrupted = async { runCatching { first.drain() } }
            pushStarted.await()

            parent.cancel()
            testScheduler.runCurrent()
            assertFalse(interrupted.isCompleted, "the push must keep running in its caller")
            pushGate.complete(Unit)

            assertEquals("Store is closed.", interrupted.await().exceptionOrNull()?.message)
            val second = fixture.open(journal)
            try {
                assertEquals(1, second.pendingWrites().size)
                second.drain()
                assertEquals(emptyList(), second.pendingWrites())
                assertEquals(emptyList(), second.deadLetters())
            } finally {
                second.close()
            }
            assertEquals(1, fixture.server.receivedIdempotencyKeys.toSet().size)
        }

    @Test
    fun storeBuiltWithCancelledParentScope_isClosedAndLeavesTheJournalFree() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val journal = InMemoryMutationJournalStorage()
            val parent = CoroutineScope(Job()).apply { cancel() }

            val closed = fixture.open(journal) { parentScope(parent) }

            assertStoreClosed(closed, fixture)
            val open = fixture.open(journal)
            try {
                assertEquals(emptyList(), open.pendingWrites())
            } finally {
                open.close()
            }
        }

    @Test
    fun fetcherFailureAndClose_leaveParentScopeActive() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val parentJob = Job()
            val store =
                fixture.open {
                    fetcher { throw IllegalStateException("boom") }
                    parentScope(CoroutineScope(parentJob))
                }

            assertFailsWith<StoreException> { store.get(key) }
            assertTrue(parentJob.isActive, "a fetch failure must not cancel the parent scope")

            store.close()
            assertTrue(parentJob.complete(), "closing the store must not cancel the parent scope")
            parentJob.join()
            assertFalse(parentJob.isCancelled, "closing the store must not cancel the parent scope")
        }

    @Test
    fun parentJob_completesOnlyAfterStoreCloses() =
        runTest(timeout = 25.seconds) {
            val fixture = ConfigFixture()
            val parentJob = Job()
            val store = fixture.open { parentScope(CoroutineScope(parentJob)) }

            parentJob.complete()

            assertFalse(parentJob.isCompleted)
            store.mutate(key, fixture.append, "+queued")
            assertEquals(1, store.pendingWrites().size)

            store.close()
            parentJob.join()
        }

    @Test
    fun fetch_inheritsParentContextExceptDispatcher() =
        runTest(timeout = 25.seconds) {
            val parent =
                CoroutineScope(
                    Job() + CoroutineName("owner") + StandardTestDispatcher(testScheduler),
                )
            val onDefault = fetchContext { parentScope(parent) }
            assertSame(Dispatchers.Default, onDefault[ContinuationInterceptor])
            assertEquals("owner", onDefault[CoroutineName]?.name)

            val single = Dispatchers.Default.limitedParallelism(1)
            val onSingle =
                fetchContext {
                    dispatcher(single)
                    parentScope(parent)
                }
            assertSame(single, onSingle[ContinuationInterceptor])
            assertEquals("owner", onSingle[CoroutineName]?.name)
            parent.cancel()
        }

    @Test
    fun zeroConfig_fetchesOnDispatchersDefault() =
        runTest(timeout = 25.seconds) {
            val context = fetchContext { }

            assertSame(Dispatchers.Default, context[ContinuationInterceptor])
            assertNull(context[CoroutineName])
        }

    /** Returns the coroutine context that a fetch observes in a store built with [configure]. */
    private suspend fun fetchContext(
        configure: MutationStoreBuilder<MutationsTestKey, String>.() -> Unit,
    ): CoroutineContext {
        val observed = CompletableDeferred<CoroutineContext>()
        val store =
            ConfigFixture().open {
                fetcher {
                    observed.complete(currentCoroutineContext())
                    "value"
                }
                configure()
            }
        try {
            store.get(key)
            return observed.await()
        } finally {
            store.close()
        }
    }

    private suspend fun assertStoreClosed(
        store: MutationStore<MutationsTestKey, String>,
        fixture: ConfigFixture,
    ) {
        val operations: Map<String, suspend () -> Unit> =
            mapOf(
                "mutate" to { store.mutate(key, fixture.append, "+late") },
                "drain" to { store.drain() },
                "drain(key)" to { store.drain(key) },
                "drain(overrideBackoff)" to { store.drain(overrideBackoff = true) },
                "pending" to { store.pending(key) },
                "pendingWrites" to { store.pendingWrites() },
                "deadLetters" to { store.deadLetters() },
                "get" to { store.get(key) },
                "stream" to { store.stream(key).collect() },
                "invalidate" to { store.invalidate(key) },
                "invalidateNamespace" to { store.invalidateNamespace(key.namespace) },
                "invalidateAll" to { store.invalidateAll() },
                "clear" to { store.clear(key) },
                "clearNamespace" to { store.clearNamespace(StoreNamespace("other")) },
                "clearAll" to { store.clearAll() },
            )
        for ((name, operation) in operations) {
            val failure = assertFailsWith<IllegalStateException>(name) { operation() }
            assertEquals("Store is closed.", failure.message, name)
        }
    }
}

private class ConfigFixture {
    val server = FakeBackend()
    lateinit var append: MutatorRef<MutationsTestKey, String, String>
    private val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            append =
                upsert(
                    id = "append",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { base, suffix ->
                    val value = (base as? MutationPresence.Present)?.value.orEmpty()
                    MutationPresence.Present(value + suffix)
                }
        }

    fun open(
        journal: MutationJournalStorage = InMemoryMutationJournalStorage(),
        configure: MutationStoreBuilder<MutationsTestKey, String>.() -> Unit = {},
    ): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = server,
            keyResolver = MutationsTestKeyResolver,
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            fetcher { key -> server.load(key) }
            journalStorage(journal)
            configure()
        }
}
