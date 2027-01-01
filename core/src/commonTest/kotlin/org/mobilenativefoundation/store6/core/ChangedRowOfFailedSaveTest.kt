package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** Every save throws, although the source saved the value as a row that is not equal to it. */
@OptIn(ExperimentalStoreApi::class, ExperimentalCoroutinesApi::class)
class ChangedRowOfFailedSaveTest {
    private val key = TestKey("1")
    private var fetches = 0

    @Test
    fun openStreams_showTheErrorAndTheRowAndDoNotFetchAgain() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError)) {
            forEachSource { source, case ->
                val before = source.row.value ?: "Loading"
                val store = open(source)
                val streams = List(2) { collect(store, freshness, startsAt = it.toLong()) }
                advanceTimeBy(SETTLE)

                assertEquals(1, fetches, "$freshness, $case")
                val results = setOf(listOf(before, "Error", "v1 changed"), listOf(before, "v1 changed", "Error"))
                streams.forEach { assertTrue(it in results, "$freshness, $case: $it") }
                store.close()
            }
        }
    }

    @Test
    fun streamsThatShowNoStaleValue_reportTheErrorAndDoNotFetchAgain() = runTest {
        for (freshness in listOf(Freshness.MustBeFresh, Freshness.MaxAge(1.hours))) {
            forEachSource { source, case ->
                val store = open(source)
                val streams = List(2) { collect(store, freshness, startsAt = it.toLong()) }
                advanceTimeBy(SETTLE)

                assertEquals(1, fetches, "$freshness, $case")
                streams.forEach { assertEquals(listOf("Loading", "Error"), it, "$freshness, $case") }
                store.close()
            }
        }
    }

    @Test
    fun laterChangeByAnotherWriterOrInvalidation_startsOneFetch() = runTest {
        val changes =
            listOf<suspend (Store<TestKey, String>, ChangingSource) -> Unit>(
                { _, source -> source.row.value = "from another writer" },
                { store, _ -> store.invalidate(key) },
            )
        for ((index, change) in changes.withIndex()) {
            forEachSource { source, case ->
                val store = open(source)
                val results = collect(store, Freshness.CachedOrFetch)
                advanceTimeBy(SETTLE)

                change(store, source)
                advanceTimeBy(SETTLE)

                assertEquals(2, fetches, "Change $index, $case")
                assertEquals("v2 changed", results.last { it != "Error" }, "Change $index, $case")
                store.close()
            }
        }
    }

    /** The server reports a deletion, and the source changes the row instead and throws. */
    @Test
    fun rowAfterADeletionThatThrows_startsNoOtherFetch() = runTest {
        forEachSource { source, case ->
            val store =
                store<TestKey, String> {
                    dispatcher(StandardTestDispatcher(testScheduler))
                    persistence(source)
                    fetcherOfResult {
                        delay(10)
                        fetches += 1
                        FetcherResult.Deleted
                    }
                }
            collect(store, Freshness.CachedOrFetch)
            advanceTimeBy(SETTLE)

            assertEquals(1, fetches, case)
            store.close()
        }
    }

    private suspend fun forEachSource(check: suspend (ChangingSource, String) -> Unit) {
        for (row in listOf(null, "old")) {
            for (reportMillis in listOf(0L, 10L)) {
                for (throwMillis in listOf(0L, 1L, 20L)) {
                    fetches = 0
                    check(
                        ChangingSource(row, reportMillis, throwMillis),
                        "first row $row, reported after $reportMillis ms, throws after $throwMillis ms",
                    )
                }
            }
        }
    }

    private fun TestScope.open(source: ChangingSource): Store<TestKey, String> =
        store {
            dispatcher(StandardTestDispatcher(testScheduler))
            persistence(source)
            fetcher {
                delay(10)
                fetches += 1
                "v$fetches"
            }
        }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
        startsAt: Long = 0L,
    ): List<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            delay(startsAt)
            store.stream(key, freshness).collect {
                results += (it as? StoreResult.Data)?.value ?: checkNotNull(it::class.simpleName)
            }
        }
        return results
    }

    private class ChangingSource(
        firstRow: String?,
        private val reportMillis: Long,
        private val throwMillis: Long,
    ) : SingleRowTestSourceOfTruth<String> {
        val row = MutableStateFlow(firstRow)
        private var deletions = 0

        override fun reader(key: TestKey): Flow<String?> = row.onEach { delay(reportMillis) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            row.value = "$value changed"
            delay(throwMillis)
            error("The write failed.")
        }

        override suspend fun delete(key: TestKey) {
            deletions += 1
            row.value = "deleted $deletions"
            delay(throwMillis)
            error("The deletion failed.")
        }
    }

    private companion object {
        const val SETTLE = 2_000L
    }
}
