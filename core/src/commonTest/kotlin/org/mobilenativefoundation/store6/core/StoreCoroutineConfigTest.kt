package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.RealStore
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

/** Covers the dispatcher and parent scope that a caller sets on the builder. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreCoroutineConfigTest {
    @Test
    fun testDispatcher_drivesFetchInVirtualTime() =
        runTest(timeout = 60.seconds) {
            val store =
                store<TestKey, String> {
                    fetcher {
                        delay(10.minutes)
                        "value"
                    }
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }

            val request = async { store.get(TestKey("virtual-time")) }
            advanceTimeBy(10.minutes)
            assertFalse(request.isCompleted, "the fetch must still be waiting at 10 minutes")

            runCurrent()

            assertTrue(request.isCompleted, "the fetch must finish as soon as its delay ends")
            assertEquals("value", request.await())
            assertEquals(10.minutes.inWholeMilliseconds, currentTime)
        }

    @Test
    fun testDispatcher_drivesStreamRefetchInVirtualTime() =
        runTest(timeout = 60.seconds) {
            var fetches = 0
            val store =
                store<TestKey, String> {
                    fetcher {
                        delay(1.minutes)
                        "v${++fetches}"
                    }
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }
            val key = TestKey("virtual-stream")
            val refetched =
                async {
                    store.stream(key).filterIsInstance<StoreResult.Data<String>>()
                        .first { data -> data.value == "v2" }
                }
            advanceTimeBy(1.minutes)
            runCurrent()
            assertEquals(1, fetches)

            store.invalidate(key)

            assertEquals("v2", refetched.await().value)
            assertEquals(2.minutes.inWholeMilliseconds, currentTime)
        }

    @Test
    fun cancellingParentScope_closesStoreLikeClose() =
        runTest(timeout = 60.seconds) {
            val parent = CoroutineScope(Job())
            val fetchStarted = CompletableDeferred<Unit>()
            val fetchCancelled = CompletableDeferred<Unit>()
            val streamStarted = CompletableDeferred<Unit>()
            val store =
                store<TestKey, String> {
                    fetcher {
                        fetchStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            fetchCancelled.complete(Unit)
                        }
                    }
                    parentScope(parent)
                } as RealStore<TestKey, String>
            val key = TestKey("parent-cancelled")
            val request =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { store.get(key) }
                }
            val collector =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { store.stream(key).collect { streamStarted.complete(Unit) } }
                }
            fetchStarted.await()
            streamStarted.await()

            parent.cancel(CancellationException("The owner is gone."))

            for (operation in listOf(request, collector)) {
                val failure = assertIs<CancellationException>(operation.await().exceptionOrNull())
                assertEquals("Store is closed.", failure.message)
            }
            fetchCancelled.await()
            store.awaitTerminationForTest()
            assertEquals(0, store.residentEngineCountForTest())
            assertStoreClosed { store.get(key) }
            assertStoreClosed { store.stream(key) }
            assertStoreClosed { store.invalidate(key) }
            assertStoreClosed { store.clearAll() }
        }

    @Test
    fun storeBuiltWithCancelledParentScope_isClosed() =
        runTest(timeout = 60.seconds) {
            val parent = CoroutineScope(Job()).apply { cancel() }

            val store =
                store<TestKey, String> {
                    fetcher { "value" }
                    parentScope(parent)
                }

            assertStoreClosed { store.get(TestKey("already-cancelled")) }
        }

    @Test
    fun fetcherFailureAndClose_leaveParentScopeActive() =
        runTest(timeout = 60.seconds) {
            val parentJob = Job()
            val store =
                store<TestKey, String> {
                    fetcher { throw IllegalStateException("boom") }
                    parentScope(CoroutineScope(parentJob))
                } as RealStore<TestKey, String>

            assertFailsWith<StoreException> { store.get(TestKey("failure")) }
            assertTrue(parentJob.isActive, "a fetch failure must not cancel the parent scope")

            store.close()
            store.awaitTerminationForTest()

            assertTrue(parentJob.isActive, "closing the store must not cancel the parent scope")
            assertEquals(0, parentJob.children.count(), "a closed store must leave its parent")
        }

    @Test
    fun parentJob_completesOnlyAfterStoreCloses() =
        runTest(timeout = 60.seconds) {
            val parentJob = Job()
            val store =
                store<TestKey, String> {
                    fetcher { "value" }
                    parentScope(CoroutineScope(parentJob))
                }

            parentJob.complete()

            assertFalse(parentJob.isCompleted)
            assertEquals("value", store.get(TestKey("parent-completing")))

            store.close()
            parentJob.join()
        }

    @Test
    fun fetch_inheritsParentContextExceptDispatcher() =
        runTest(timeout = 60.seconds) {
            val parent =
                CoroutineScope(
                    Job() + CoroutineName("owner") + StandardTestDispatcher(testScheduler),
                )
            val onDefault =
                fetchContext {
                    parentScope(parent)
                }
            assertSame(Dispatchers.Default, onDefault[ContinuationInterceptor])
            assertEquals("owner", onDefault[CoroutineName]?.name)

            val single = Dispatchers.Default.limitedParallelism(1)
            for (configure in dispatcherAndScopeInEitherOrder(single, parent)) {
                val context = fetchContext(configure)
                assertSame(single, context[ContinuationInterceptor])
                assertEquals("owner", context[CoroutineName]?.name)
            }
            parent.cancel()
        }

    @Test
    fun zeroConfig_fetchesOnDispatchersDefault() =
        runTest(timeout = 60.seconds) {
            val context = fetchContext { }

            assertSame(Dispatchers.Default, context[ContinuationInterceptor])
            assertNull(context[CoroutineName])
        }

    private fun dispatcherAndScopeInEitherOrder(
        dispatcher: CoroutineDispatcher,
        parent: CoroutineScope,
    ): List<StoreBuilder<TestKey, String>.() -> Unit> =
        listOf(
            {
                dispatcher(dispatcher)
                parentScope(parent)
            },
            {
                parentScope(parent)
                dispatcher(dispatcher)
            },
        )

    /** Returns the coroutine context that a fetch observes in a store built with [configure]. */
    private suspend fun fetchContext(
        configure: StoreBuilder<TestKey, String>.() -> Unit,
    ): CoroutineContext {
        val observed = CompletableDeferred<CoroutineContext>()
        val store =
            store<TestKey, String> {
                fetcher {
                    observed.complete(currentCoroutineContext())
                    "value"
                }
                configure()
            }
        try {
            store.get(TestKey("context"))
            return observed.await()
        } finally {
            store.close()
        }
    }

    private suspend fun assertStoreClosed(operation: suspend () -> Unit) {
        val failure = assertFailsWith<IllegalStateException> { operation() }
        assertEquals("Store is closed.", failure.message)
    }
}
