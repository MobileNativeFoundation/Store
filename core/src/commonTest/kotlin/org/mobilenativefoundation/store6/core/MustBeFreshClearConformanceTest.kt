package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A clear discards the first fetch of a `MustBeFresh` stream while the stream waits for it. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class MustBeFreshClearConformanceTest {
    @Test
    fun clearDuringFirstFetch_streamFetchesAgainAndStaysOpen() =
        runClearDuringFirstFetch { clear(KEY) }

    @Test
    fun clearNamespaceDuringFirstFetch_streamFetchesAgainAndStaysOpen() =
        runClearDuringFirstFetch { clearNamespace(KEY.namespace) }

    @Test
    fun clearAllDuringFirstFetch_streamFetchesAgainAndStaysOpen() =
        runClearDuringFirstFetch { clearAll() }

    @Test
    fun clearDuringFirstFetchOverResident_streamNeverShowsTheOldValue() = runTest {
        withStore { store, fetches ->
            val seed = backgroundScope.launch { store.get(KEY) }
            runCurrent()
            fetches.single().complete(success("old"))
            seed.join()
            val stream = collect(store)
            assertEquals(2, fetches.size)

            store.clear(KEY)
            fetches[1].complete(success("discarded"))
            runCurrent()
            assertEquals(3, fetches.size)
            fetches[2].complete(success("current"))
            runCurrent()

            assertEquals(listOf("Loading", "FETCHER current"), stream.results)
            assertTrue(stream.job.isActive)
        }
    }

    @Test
    fun discardedFetchFailsOrReturnsDeleted_streamFetchesAgain() = runTest {
        listOf<FetcherResult<String>>(
            FetcherResult.Error(IllegalStateException("offline")),
            FetcherResult.Deleted,
        ).forEach { discarded ->
            withStore { store, fetches ->
                val stream = collect(store)

                store.clear(KEY)
                fetches[0].complete(discarded)
                runCurrent()
                assertEquals(2, fetches.size, "$discarded")
                fetches[1].complete(success("current"))
                runCurrent()

                assertEquals(listOf("Loading", "FETCHER current"), stream.results, "$discarded")
                assertTrue(stream.job.isActive, "$discarded")
            }
        }
    }

    @Test
    fun everyClearDuringTheFirstCycle_costsOneFetch() = runTest {
        withStore { store, fetches ->
            val stream = collect(store)

            repeat(3) { round ->
                store.clear(KEY)
                fetches[round].complete(success("discarded"))
                runCurrent()
                assertEquals(round + 2, fetches.size)
            }
            fetches.last().complete(success("current"))
            runCurrent()

            assertEquals(listOf("Loading", "FETCHER current"), stream.results)
            assertEquals(4, fetches.size)
            assertTrue(stream.job.isActive)
        }
    }

    @Test
    fun nextFetchFails_streamEndsWithThatFailure() = runTest {
        withStore { store, fetches ->
            val stream = collect(store)
            store.clear(KEY)
            fetches[0].complete(success("discarded"))
            runCurrent()
            assertEquals(2, fetches.size)

            fetches[1].complete(FetcherResult.Error(IllegalStateException("offline")))
            runCurrent()

            assertEquals(listOf("Loading", "Error Fetch"), stream.results)
            assertFalse(stream.job.isActive)
            assertEquals(2, fetches.size)
        }
    }

    @Test
    fun streamThatStartsAfterTheClear_waitsForTheOlderFetchThenFetchesAgain() = runTest {
        withStore { store, fetches ->
            val olderRead = backgroundScope.launch { runCatching { store.get(KEY) } }
            runCurrent()
            store.clear(KEY)

            val stream = collect(store)
            assertEquals(1, fetches.size)
            fetches[0].complete(success("discarded"))
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete(success("current"))
            runCurrent()

            assertEquals(listOf("Loading", "FETCHER current"), stream.results)
            assertTrue(stream.job.isActive)
            olderRead.join()
        }
    }

    @Test
    fun optimisticCreate_staysVisibleWhileTheStreamFetchesAgain() = runTest {
        withStore(overlay = CreateOverlay(create = "create")) { store, fetches ->
            val stream = collect(store)
            assertEquals(listOf("Loading", "OVERLAY create"), stream.results)

            store.clear(KEY)
            fetches[0].complete(success("discarded"))
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete(success("current"))
            runCurrent()

            assertEquals(listOf("Loading", "OVERLAY create", "FETCHER current"), stream.results)
            assertTrue(stream.job.isActive)
        }
    }

    @Test
    fun createDuringTheNextFetch_isShown() = runTest {
        val overlay = CreateOverlay()
        withStore(overlay) { store, fetches ->
            val stream = collect(store)
            store.clear(KEY)
            fetches[0].complete(success("discarded"))
            runCurrent()
            assertEquals(2, fetches.size)

            overlay.set("create")
            runCurrent()

            assertEquals(listOf("Loading", "OVERLAY create"), stream.results)
        }
    }

    @Test
    fun createWithdrawnDuringTheNextFetch_isRemoved() = runTest {
        val overlay = CreateOverlay(create = "create")
        withStore(overlay) { store, fetches ->
            val stream = collect(store)
            store.clear(KEY)
            fetches[0].complete(success("discarded"))
            runCurrent()
            assertEquals(2, fetches.size)

            overlay.set(null)
            runCurrent()

            assertEquals(listOf("Loading", "OVERLAY create", "Loading"), stream.results)
        }
    }

    private fun runClearDuringFirstFetch(
        clear: suspend Store<TestKey, String>.() -> Unit,
    ): TestResult = runTest {
        withStore { store, fetches ->
            val stream = collect(store)
            assertEquals(1, fetches.size)

            store.clear()
            fetches[0].complete(success("discarded"))
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete(success("current"))
            runCurrent()

            assertEquals(listOf("Loading", "FETCHER current"), stream.results)
            assertTrue(stream.job.isActive)

            store.invalidate(KEY)
            runCurrent()
            assertEquals(3, fetches.size, "an open stream must refetch an invalidated value")
            fetches[2].complete(success("next"))
            runCurrent()
            assertEquals("FETCHER next", stream.results.last())
        }
    }

    private suspend fun TestScope.withStore(
        overlay: Overlay<TestKey, String>? = null,
        block: suspend (
            Store<TestKey, String>,
            List<CompletableDeferred<FetcherResult<String>>>,
        ) -> Unit,
    ) {
        val fetches = mutableListOf<CompletableDeferred<FetcherResult<String>>>()
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcherOfResult {
                CompletableDeferred<FetcherResult<String>>().also(fetches::add).await()
            }
            overlay?.let { overlay(it) }
        }
        try {
            block(store, fetches)
        } finally {
            store.close()
        }
    }

    private class CollectedStream(
        val job: Job,
        val results: List<String>,
    )

    private fun TestScope.collect(store: Store<TestKey, String>): CollectedStream {
        val results = mutableListOf<String>()
        val job =
            backgroundScope.launch {
                store.stream(KEY, Freshness.MustBeFresh).collect { results += it.describe() }
            }
        runCurrent()
        return CollectedStream(job, results)
    }

    private fun StoreResult<String>.describe(): String =
        when (this) {
            is StoreResult.Loading -> "Loading"
            is StoreResult.Data -> "$origin $value"
            is StoreResult.Revalidated -> "Revalidated"
            is StoreResult.Error -> "Error ${error::class.simpleName}"
        }

    /** Shows [create] while the key has no confirmed value. */
    private class CreateOverlay(
        private var create: String? = null,
    ) : Overlay<TestKey, String> {
        override val changes = MutableSharedFlow<StoreKey>(extraBufferCapacity = 1)

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base ?: create

        fun set(value: String?) {
            create = value
            assertTrue(changes.tryEmit(KEY))
        }
    }

    private companion object {
        val KEY = TestKey("1")

        fun success(value: String): FetcherResult<String> = FetcherResult.Success(value)
    }
}
