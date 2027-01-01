package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A write saves its row and then throws, for example because a query listener throws. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class RereadAfterFailedWriteTest {
    private val key = TestKey("1")
    private val source = UnreportedSource("old")

    @Test
    fun rowThatTheSourceDoesNotReport_isShownByAnOpenStreamAndGet() = runTest {
        val writes: List<suspend (Store<TestKey, String>) -> Unit> =
            listOf(
                { it.get(key, Freshness.MustBeFresh) },
                { assertNotNull(it.runtime()).writeHandle.apply(key, "new") },
            )
        for (write in writes) {
            source.row = "old"
            val store = open { "new" }
            val results = collect(store, Freshness.LocalOnly)
            advanceTimeBy(SETTLE)

            assertFailsWith<StoreException> { write(store) }
            advanceTimeBy(SETTLE)

            assertEquals("new", store.get(key, Freshness.LocalOnly))
            assertEquals(listOf("old", "new"), results)
            store.close()
        }
    }

    @Test
    fun rowSavedWithoutAnOpenStream_isShownByTheNextRead() = runTest {
        for (read in listOf<suspend (Store<TestKey, String>) -> String>(
            { it.get(key, Freshness.LocalOnly) },
            { collect(it, Freshness.LocalOnly).also { runCurrent() }.single() },
        )) {
            source.row = "old"
            val store = open { "new" }
            assertEquals("old", store.get(key, Freshness.LocalOnly))

            assertFailsWith<StoreException> { store.get(key, Freshness.MustBeFresh) }

            assertEquals("new", read(store))
            store.close()
        }
    }

    @Test
    fun rowDeletedByAClearThatThrows_isMissingInTheNextRead() = runTest {
        val store = open { awaitCancellation() }
        assertEquals("old", store.get(key, Freshness.LocalOnly))

        assertFailsWith<StoreException> { store.clear(key) }

        val failure = assertFailsWith<StoreException> { store.get(key, Freshness.LocalOnly) }
        assertIs<StoreError.Missing>(failure.error)
        store.close()
    }

    @Test
    fun rowDeletedBecauseTheServerDeletedIt_isMissingAfterTheDeletionThrows() = runTest {
        for (streams in listOf(false, true)) {
            source.row = "old"
            val store = openWithResult { FetcherResult.Deleted }
            val results = if (streams) collect(store, Freshness.LocalOnly) else emptyList()
            advanceTimeBy(SETTLE)
            assertEquals("old", store.get(key, Freshness.LocalOnly))

            assertFailsWith<StoreException> { store.get(key, Freshness.MustBeFresh) }
            advanceTimeBy(SETTLE)

            val failure = assertFailsWith<StoreException> { store.get(key, Freshness.LocalOnly) }
            assertIs<StoreError.Missing>(failure.error)
            if (streams) assertEquals("Missing", results.last())
            store.close()
        }
    }

    @Test
    fun readerThatStopsAfterAnOlderRow_doesNotLeaveThatRowInMemory() = runTest {
        val store = open { awaitCancellation() }
        val handle = assertNotNull(store.runtime()).writeHandle
        val stream = backgroundScope.launch { store.stream(key, Freshness.LocalOnly).collect {} }
        advanceTimeBy(SETTLE)
        stream.cancel()
        source.holdsNextReader = CompletableDeferred()

        source.report("older")
        assertFailsWith<StoreException> { handle.apply(key, "new") }
        advanceTimeBy(SETTLE)
        source.holdsNextReader = null

        assertEquals("new", store.get(key, Freshness.LocalOnly))
        store.close()
    }

    @Test
    fun streamThatStartsAsTheReaderStops_showsAValueAtOnce() = runTest {
        for (freshness in listOf(Freshness.LocalOnly, Freshness.CachedOrFetch)) {
            for (startsAfter in 0L..200L step 10L) {
                source.row = "old"
                val store = open { awaitCancellation() }
                val handle = assertNotNull(store.runtime()).writeHandle
                val first = backgroundScope.launch { store.stream(key, Freshness.LocalOnly).collect {} }
                advanceTimeBy(SETTLE)
                val hold = CompletableDeferred<Unit>()
                source.holdsNextReader = hold
                assertFailsWith<StoreException> { handle.apply(key, "new") }
                first.cancel()
                advanceTimeBy(startsAfter)
                source.holdsNextReader = null

                val results = collect(store, freshness)
                runCurrent()
                hold.complete(Unit)
                advanceTimeBy(SETTLE)

                val case = "$freshness after $startsAfter ms: $results"
                assertEquals("new", results.last(), case)
                assertEquals(emptyList(), results - setOf("old", "new"), case)
                store.close()
            }
        }
    }

    /** Every save throws, and the reader still delivers the row of the save before it. */
    @Test
    fun rowFromBeforeTheFailedWrite_startsNoEndlessFetches() = runTest {
        for (gap in 0L..25L) {
            var fetches = 0
            val store =
                store<TestKey, String> {
                    dispatcher(StandardTestDispatcher(testScheduler))
                    persistence(SlowReportingSource("old"))
                    fetcher {
                        if (++fetches > 100) awaitCancellation()
                        "v$fetches"
                    }
                }
            val results = collect(store, Freshness.CachedOrFetch)
            advanceTimeBy(SETTLE)

            store.invalidate(key)
            advanceTimeBy(gap)
            store.invalidate(key)
            advanceTimeBy(SETTLE)

            assertTrue(fetches <= 4, "$gap ms: $fetches fetches")
            assertEquals("v$fetches", results.last { it.startsWith("v") }, "$gap ms: $results")
            store.close()
        }
    }

    /** The write did not save anything, and the source can't be read either. */
    @Test
    fun sourceThatCannotBeRead_keepsTheValue() = runTest {
        val store = open { awaitCancellation() }
        assertEquals("old", store.get(key, Freshness.LocalOnly))
        source.failsWithoutSaving = true
        source.readFailure = IllegalStateException("The source can't be read.")

        assertFailsWith<StoreException> { assertNotNull(store.runtime()).writeHandle.apply(key, "new") }
        assertEquals("old", store.get(key, Freshness.LocalOnly))

        source.readFailure = null
        source.row = "current"
        assertEquals("current", store.get(key, Freshness.LocalOnly))
        store.close()
    }

    private fun TestScope.open(fetch: suspend () -> String): Store<TestKey, String> =
        openWithResult { FetcherResult.Success(fetch()) }

    private fun TestScope.openWithResult(
        fetch: suspend () -> FetcherResult<String>,
    ): Store<TestKey, String> =
        store {
            dispatcher(StandardTestDispatcher(testScheduler))
            persistence(source)
            fetcherOfResult { fetch() }
        }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
    ): List<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(key, freshness).collect {
                results +=
                    when (it) {
                        is StoreResult.Data -> it.value
                        is StoreResult.Error -> assertNotNull(it.error::class.simpleName)
                        else -> assertNotNull(it::class.simpleName)
                    }
            }
        }
        return results
    }

    /** One row. Each write throws after it saves the row, and no reader hears about it. */
    private class UnreportedSource(var row: String?) : SingleRowTestSourceOfTruth<String> {
        private val changes = MutableSharedFlow<String?>()
        var holdsNextReader: CompletableDeferred<Unit>? = null
        var failsWithoutSaving = false
        var readFailure: Throwable? = null

        suspend fun report(value: String) = changes.emit(value)

        override fun reader(key: TestKey): Flow<String?> =
            changes.onSubscription {
                holdsNextReader?.await()
                readFailure?.let { throw it }
                emit(row)
            }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            if (!failsWithoutSaving) row = value
            error("The write failed.")
        }

        override suspend fun delete(key: TestKey) {
            row = null
            error("The deletion failed.")
        }
    }

    /** One row. Each write takes as long as the reader needs to deliver a row, and then throws. */
    private class SlowReportingSource(private var row: String?) : SingleRowTestSourceOfTruth<String> {
        private val changes = MutableSharedFlow<String?>(extraBufferCapacity = 200)

        override fun reader(key: TestKey): Flow<String?> =
            changes.onSubscription { emit(row) }.onEach { delay(10) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            delay(10)
            row = value
            changes.emit(value)
            error("The write failed.")
        }

        override suspend fun delete(key: TestKey) {
            row = null
            changes.emit(null)
        }
    }

    private companion object {
        const val SETTLE = 10_000L
    }
}
