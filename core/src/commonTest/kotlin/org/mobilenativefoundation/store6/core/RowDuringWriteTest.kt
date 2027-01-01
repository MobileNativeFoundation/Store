package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** The reader reports rows while a write of the store still runs. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class RowDuringWriteTest {
    private val key = TestKey("1")

    @Test
    fun anotherWritersRowBeforeTheWriteReturns_isShown() = runTest {
        val source = ReportingSource("old")
        val store = open(source) { awaitCancellation() }
        val results = collect(store, Freshness.LocalOnly)
        source.onWrite = { written ->
            source.save(written)
            source.save("newer")
            delay(1)
        }

        write(store, "written")
        advanceTimeBy(SETTLE)

        assertEquals("newer", store.get(key, Freshness.LocalOnly))
        assertEquals("newer", results.last())
        store.close()
    }

    @Test
    fun anotherWritersDeletionBeforeTheWriteReturns_isShown() = runTest {
        val source = ReportingSource("old")
        val store = open(source) { awaitCancellation() }
        val results = collect(store, Freshness.LocalOnly)
        source.onWrite = { written ->
            source.save(written)
            source.save(null)
            delay(1)
        }

        write(store, "written")
        advanceTimeBy(SETTLE)

        assertEquals("Missing", results.last())
        store.close()
    }

    /** The source reports only the last of several quick changes. */
    @Test
    fun anotherWriterRestoresTheValueOfThePreviousWrite_isShown() = runTest {
        val source = ReportingSource("old")
        val store = open(source) { awaitCancellation() }
        val results = collect(store, Freshness.LocalOnly)
        source.onWrite = { source.saveWithoutReport(it) }
        write(store, "first")
        source.onWrite = { written ->
            source.saveWithoutReport(written)
            source.save("first")
            delay(1)
        }

        write(store, "second")
        advanceTimeBy(SETTLE)

        assertEquals("first", store.get(key, Freshness.LocalOnly))
        assertEquals("first", results.last())
        store.close()
    }

    @Test
    fun olderRowDuringTheWrite_doesNotReplaceTheWrittenValue() = runTest {
        val source = ReportingSource("old")
        val store = open(source) { awaitCancellation() }
        val results = collect(store, Freshness.LocalOnly)
        source.onWrite = { written ->
            source.save("older")
            delay(1)
            source.saveWithoutReport(written)
        }

        write(store, "written")
        assertEquals("written", store.get(key, Freshness.LocalOnly))
        advanceTimeBy(SETTLE)

        assertEquals("written", store.get(key, Freshness.LocalOnly))
        assertEquals("written", results.last())
        store.close()
    }

    @Test
    fun rowOfAWriteThatThrows_isShown() = runTest {
        for (reportsBeforeItThrows in listOf(true, false)) {
            val source = ReportingSource("old")
            val store = open(source) { awaitCancellation() }
            val results = collect(store, Freshness.LocalOnly)
            source.onWrite = { written ->
                source.save(written)
                if (reportsBeforeItThrows) delay(1)
                error("The write failed after the commit.")
            }

            runCatching { write(store, "newer") }
            advanceTimeBy(SETTLE)

            assertEquals("newer", store.get(key, Freshness.LocalOnly))
            assertEquals("newer", results.last())
            store.close()
        }
    }

    /** The server's answer changes each time, so a refetch for the saved row would never end. */
    @Test
    fun rowOfAFetchWhoseSaveThrows_isShownWithoutAnotherFetch() = runTest {
        val policies =
            listOf(
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.MustBeFresh,
                Freshness.MaxAge(1.hours),
            )
        for (freshness in policies) {
            for (reportsBeforeItThrows in listOf(true, false)) {
                var fetches = 0
                val source = ReportingSource(null)
                val store = open(source) { "v${++fetches}" }
                val results = collect(store, freshness)
                assertEquals("v1", results.last())
                results.clear()
                source.onWrite = { written ->
                    source.save(written)
                    if (reportsBeforeItThrows) delay(1)
                    error("The write failed after the commit.")
                }

                store.invalidate(key)
                advanceTimeBy(SETTLE)

                val case = "$freshness, reportsBeforeItThrows = $reportsBeforeItThrows: $results"
                assertEquals(2, fetches, case)
                assertEquals(listOf("Persistence", "v2"), results.filter { it != "Loading" && it != "v1" }.sorted(), case)
                assertEquals("v2", store.get(key, Freshness.LocalOnly), case)
                store.close()
            }
        }
    }

    /** Every save throws after it saved the row, and the source reports each row 10 ms late. */
    @Test
    fun invalidationsWhileEverySaveThrows_endWithoutAnotherFetch() = runTest {
        for (reports in listOf(true, false)) {
            var fetches = 0
            val source = ReportingSource("old", reportMillis = 10L)
            val store =
                open(source) {
                    val fetch = ++fetches
                    if (fetch > 100) awaitCancellation()
                    delay(1)
                    "v$fetch"
                }
            val results = collect(store, Freshness.CachedOrFetch)
            source.onWrite = { written ->
                delay(5)
                if (reports) source.save(written) else source.saveWithoutReport(written)
                delay(5)
                error("The write failed after the commit.")
            }

            backgroundScope.launch { store.invalidate(key) }
            advanceTimeBy(3)
            store.invalidate(key)
            advanceTimeBy(SETTLE)

            assertTrue(fetches <= 4, "reports = $reports: $fetches fetches")
            if (reports) assertEquals("v$fetches", results.last { it.startsWith("v") })
            store.close()
        }
    }

    private fun TestScope.open(
        source: ReportingSource,
        fetch: suspend () -> String,
    ): Store<TestKey, String> =
        store {
            dispatcher(StandardTestDispatcher(testScheduler))
            persistence(source)
            fetcher { fetch() }
        }

    private suspend fun write(
        store: Store<TestKey, String>,
        value: String,
    ) = assertNotNull(store.runtime()).writeHandle.apply(key, value)

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
    ): MutableList<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch { store.stream(key, freshness).collect { results += name(it) } }
        advanceTimeBy(SETTLE)
        return results
    }

    private fun name(result: StoreResult<String>): String =
        when (result) {
            is StoreResult.Data -> result.value
            is StoreResult.Error -> assertNotNull(result.error::class.simpleName)
            is StoreResult.Loading -> "Loading"
            is StoreResult.Revalidated -> "Revalidated"
        }

    /** One row. A new reader starts with the current row. */
    private class ReportingSource(
        first: String?,
        private val reportMillis: Long = 0L,
    ) : SingleRowTestSourceOfTruth<String> {
        private var row = first
        private val changes = MutableSharedFlow<String?>(extraBufferCapacity = 64)
        var onWrite: suspend (String) -> Unit = { save(it) }

        suspend fun save(value: String?) {
            row = value
            changes.emit(value)
        }

        fun saveWithoutReport(value: String) {
            row = value
        }

        override fun reader(key: TestKey): Flow<String?> = changes.onSubscription { emit(row) }.onEach { delay(reportMillis) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) = onWrite(value)

        override suspend fun delete(key: TestKey) = save(null)
    }

    private companion object {
        const val SETTLE = 10_000L
    }
}
