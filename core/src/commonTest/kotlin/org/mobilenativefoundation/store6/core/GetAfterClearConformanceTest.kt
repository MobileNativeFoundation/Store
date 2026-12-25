package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/** Reads that start after `clear` returned, while a fetch from before the clear still runs. */
@OptIn(ExperimentalCoroutinesApi::class)
class GetAfterClearConformanceTest {
    @Test
    fun olderFetchReturnsValue_readFetchesAgain() = runTest {
        withFetchHeldAcrossClear { store, fetches ->
            val read = read(store)
            assertEquals(1, fetches.size, "the read must wait for the fetch that still runs")

            fetches[0].complete("discarded")
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete("current")

            assertEquals("current", read.await().getOrThrow())
            assertEquals("current", store.get(KEY, Freshness.LocalOnly))
        }
    }

    @Test
    fun olderFetchFails_readFetchesAgain() = runTest {
        withFetchHeldAcrossClear { store, fetches ->
            val read = read(store)

            fetches[0].completeExceptionally(IllegalStateException("offline"))
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete("current")

            assertEquals("current", read.await().getOrThrow())
        }
    }

    @Test
    fun olderFetchIsCancelledByItsFetcher_readFetchesAgain() = runTest {
        withFetchHeldAcrossClear(
            assertReadBeforeClear = { assertIs<CancellationException>(it.exceptionOrNull()) },
        ) { store, fetches ->
            val read = read(store)

            fetches[0].completeExceptionally(CancellationException("timed out"))
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete("current")

            assertEquals("current", read.await().getOrThrow())
        }
    }

    /** An unconfined read resumes inside the cancellation, so it sees whether the slot is free. */
    @Test
    fun olderFetchIsCancelled_unconfinedReadFetchesAgain() = runTest {
        withFetchHeldAcrossClear(
            assertReadBeforeClear = { assertIs<CancellationException>(it.exceptionOrNull()) },
        ) { store, fetches ->
            val read =
                backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
                    runCatching { store.get(KEY) }
                }

            fetches[0].completeExceptionally(CancellationException("timed out"))
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete("current")

            assertEquals("current", read.await().getOrThrow())
        }
    }

    @Test
    fun storeClosesWhileReadWaitsForOlderFetch_readIsCancelled() = runTest {
        withFetchHeldAcrossClear(
            assertReadBeforeClear = { assertIs<CancellationException>(it.exceptionOrNull()) },
        ) { store, fetches ->
            val read = read(store)

            store.close()

            assertIs<CancellationException>(read.await().exceptionOrNull())
            assertEquals(1, fetches.size)
        }
    }

    @Test
    fun everyFetchingPolicy_readFetchesAgain() = runTest {
        listOf(Freshness.MaxAge(1.minutes), Freshness.MustBeFresh, Freshness.StaleIfError)
            .forEach { freshness ->
                withFetchHeldAcrossClear { store, fetches ->
                    val read = read(store, freshness)

                    fetches[0].complete("discarded")
                    runCurrent()
                    assertEquals(2, fetches.size, "$freshness")
                    fetches[1].complete("current")

                    assertEquals("current", read.await().getOrThrow(), "$freshness")
                }
            }
    }

    @Test
    fun concurrentReadsShareTheNextFetch() = runTest {
        withFetchHeldAcrossClear { store, fetches ->
            val reads = List(3) { read(store) }

            fetches[0].complete("discarded")
            runCurrent()
            assertEquals(2, fetches.size)
            fetches[1].complete("current")

            reads.forEach { assertEquals("current", it.await().getOrThrow()) }
            assertEquals(2, fetches.size)
        }
    }

    @Test
    fun secondClearDuringTheNextFetch_readObservesMissing() = runTest {
        withFetchHeldAcrossClear { store, fetches ->
            val read = read(store)
            fetches[0].complete("discarded")
            runCurrent()
            assertEquals(2, fetches.size)

            store.clear(KEY)
            fetches[1].complete("discarded")

            assertMissing(read.await())
            assertEquals(2, fetches.size)
        }
    }

    /** Runs [block] after a clear that returned while the first fetch was still running. */
    private suspend fun TestScope.withFetchHeldAcrossClear(
        assertReadBeforeClear: (Result<String>) -> Unit = ::assertMissing,
        block: suspend (Store<TestKey, String>, List<CompletableDeferred<String>>) -> Unit,
    ) {
        val fetches = mutableListOf<CompletableDeferred<String>>()
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher { CompletableDeferred<String>().also(fetches::add).await() }
        }
        try {
            val readBeforeClear = read(store)
            assertEquals(1, fetches.size)
            store.clear(KEY)

            block(store, fetches)

            assertReadBeforeClear(readBeforeClear.await())
        } finally {
            store.close()
        }
    }

    private fun TestScope.read(
        store: Store<TestKey, String>,
        freshness: Freshness = Freshness.CachedOrFetch,
    ): Deferred<Result<String>> =
        backgroundScope.async { runCatching { store.get(KEY, freshness) } }.also { runCurrent() }

    private fun assertMissing(result: Result<String>) {
        assertIs<StoreError.Missing>(assertIs<StoreException>(result.exceptionOrNull()).error)
    }

    private companion object {
        val KEY = TestKey("1")
    }
}
