package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A status read fails after the first fetch of a MustBeFresh stream succeeded. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class LaterFetchFailureAfterStatusFailureTest {
    private val key = TestKey("1")

    @Test
    fun fetchAfterTheStatusFailure_failsWithoutEndingTheStream() =
        runTest {
            for (fetchMillis in listOf(0L, 5L, 2_000L)) {
                val run = Run(this, fetchMillis) { if (it == 1) success("v1") else error("offline") }
                run.invalidateWithFailingStatus()

                assertEquals("Fetch", run.results.last { it != "Persistence" }, "$fetchMillis ms: ${run.results}")
                run.assertFollowsWrites("$fetchMillis ms")
            }
        }

    @Test
    fun fetchAfterTheStatusFailure_showsItsAnswer() =
        runTest {
            for (fetchMillis in listOf(0L, 5L, 2_000L)) {
                val run = Run(this, fetchMillis) { success("v$it") }
                run.invalidateWithFailingStatus()

                assertEquals("v2", run.results.last(), "$fetchMillis ms: ${run.results}")
                run.assertFollowsWrites("$fetchMillis ms")
            }
        }

    @Test
    fun notModifiedAfterTheStatusFailure_isOneFetch() =
        runTest {
            val run =
                Run(this, fetchMillis = 5L) {
                    if (it == 1) FetcherResult.Success("v1", etag = "e") else FetcherResult.NotModified(etag = "e")
                }
            run.invalidateWithFailingStatus()

            assertEquals(2, run.fetches, "${run.results}")
        }

    /** The fetch starts after the second invalidation, so its answer covers it. */
    @Test
    fun invalidationBeforeTheNextFetchStarts_isOneFetch() =
        runTest {
            val run = Run(this, fetchMillis = 50L, statusMillis = 10L) { success("v$it") }
            run.invalidateWithFailingStatus(settle = 135L)
            run.store.invalidate(key)
            assertEquals(1, run.fetches, "${run.results}")
            advanceTimeBy(SETTLE)

            assertEquals(2, run.fetches, "${run.results}")
            assertEquals(listOf("Loading", "v2"), run.results.takeLast(2))
        }

    /** The status read fails before, during or just after the first fetch. */
    @Test
    fun onlyTheFirstFetch_endsTheStream() =
        runTest {
            for (failsAt in 0L..60L) {
                val succeeds =
                    Run(this, fetchMillis = 15L, statusMillis = 10L, statusFailsAt = failsAt) {
                        if (it == 1) success("v1") else error("offline")
                    }
                assertTrue("Persistence" in succeeds.results, "$failsAt ms: ${succeeds.results}")
                assertTrue(!succeeds.ended, "$failsAt ms: ${succeeds.results}")
                succeeds.store.close()

                val fails =
                    Run(this, fetchMillis = 15L, statusMillis = 10L, statusFailsAt = failsAt) { error("offline") }
                assertTrue(fails.ended, "$failsAt ms: ${fails.results}")
                assertEquals("Fetch", fails.results.last(), "$failsAt ms")
                assertEquals(1, fails.fetches, "$failsAt ms: ${fails.results}")
                fails.store.close()
            }
        }

    private inner class Run(
        private val scope: TestScope,
        fetchMillis: Long,
        private val statusMillis: Long = 0L,
        statusFailsAt: Long? = null,
        private val answer: (fetch: Int) -> FetcherResult<String>,
    ) {
        private val records = FailingStatusBookkeeper(statusMillis)
        var fetches = 0
            private set
        val results = mutableListOf<String>()
        var ended = false
        val store =
            store<TestKey, String> {
                dispatcher(StandardTestDispatcher(scope.testScheduler))
                bookkeeper(records)
                fetcherOfResult {
                    fetches++
                    delay(fetchMillis)
                    answer(fetches)
                }
            }

        init {
            scope.backgroundScope.launch {
                store.stream(key, Freshness.MustBeFresh).collect { result ->
                    results +=
                        when (result) {
                            is StoreResult.Data -> result.value
                            is StoreResult.Error -> assertNotNull(result.error::class.simpleName)
                            is StoreResult.Loading -> "Loading"
                            is StoreResult.Revalidated -> "Revalidated"
                        }
                }
                ended = true
            }
            if (statusFailsAt != null) {
                scope.advanceTimeBy(statusFailsAt)
                records.failsNext = true
            }
            scope.advanceTimeBy(SETTLE)
        }

        suspend fun invalidateWithFailingStatus(settle: Long = SETTLE) {
            assertEquals("v1", results.last())
            records.failsNext = true
            store.invalidate(key)
            scope.advanceTimeBy(settle)
            assertTrue("Persistence" in results, "$results")
        }

        suspend fun assertFollowsWrites(case: String) {
            assertNotNull(store.runtime()).writeHandle.apply(key, "written")
            scope.advanceTimeBy(SETTLE)
            assertTrue(!ended && "written" in results, "$case: $results")
            store.close()
        }
    }

    private class FailingStatusBookkeeper(
        private val statusMillis: Long,
        private val records: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by records {
        var failsNext = false

        override suspend fun status(key: StoreKey): KeyStatus? {
            val status = records.status(key)
            delay(statusMillis)
            if (failsNext) {
                failsNext = false
                error("The status can't be read.")
            }
            return status
        }
    }

    private fun success(value: String) = FetcherResult.Success(value)

    private companion object {
        /** Longer than the pause before the store reads the status again. */
        const val SETTLE = 10_000L
    }
}
