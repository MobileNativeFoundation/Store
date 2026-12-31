package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** The source of truth reports a row that is not equal to the value that the store wrote. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class RowThatReadsBackDifferentTest {
    private val key = TestKey("1")

    @Test
    fun stream_fetchesOnce_andShowsTheRowOfTheSource() = runTest {
        for (freshness in POLICIES) {
            for (reportMillis in REPORT_MILLIS) {
                for (writeMillis in WRITE_MILLIS) {
                    val source = RoundingSource(reportMillis, writeMillis)
                    var fetches = 0
                    val store = open(source) { "v${++fetches}.123" }
                    val results = collect(store, freshness)

                    val case = "$freshness, report $reportMillis, write $writeMillis: $results"
                    assertEquals(1, fetches, case)
                    assertEquals("v1", results.last(), case)
                    store.close()
                }
            }
        }
    }

    @Test
    fun invalidate_fetchesOnce_andShowsTheNewRow() = runTest {
        for (freshness in POLICIES) {
            for (reportMillis in REPORT_MILLIS) {
                for (writeMillis in WRITE_MILLIS) {
                    val source = RoundingSource(reportMillis, writeMillis)
                    var fetches = 0
                    val store = open(source) { "v${++fetches}.123" }
                    val results = collect(store, freshness)

                    store.invalidate(key)
                    advanceTimeBy(SETTLE)

                    val case = "$freshness, report $reportMillis, write $writeMillis: $results"
                    assertEquals(2, fetches, case)
                    assertEquals("v2", results.last { it != "Loading" }, case)
                    store.close()
                }
            }
        }
    }

    @Test
    fun rowIsReportedInTwoSteps_fetchesOnce() = runTest {
        for (freshness in POLICIES) {
            val source = RoundingSource(reportsWrittenValueFirst = true)
            var fetches = 0
            val store = open(source) { "v${++fetches}.123" }
            val results = collect(store, freshness)

            assertEquals(1, fetches, "$freshness: $results")
            assertEquals("v1", results.last(), "$freshness: $results")
            store.close()
        }
    }

    /** The source saved an equal row before, so the first different row looks like another writer's. */
    @Test
    fun firstDifferentRowAfterAnEqualOne_fetchesAtMostOnceMore() = runTest {
        for (freshness in POLICIES) {
            val source = RoundingSource()
            var fetches = 0
            val store = open(source) { if (++fetches == 1) "v1" else "v$fetches.123" }
            val results = collect(store, freshness)
            assertEquals("v1", results.last())

            store.invalidate(key)
            advanceTimeBy(SETTLE)
            assertTrue(fetches <= 3, "$freshness: $results")
            val before = fetches
            store.invalidate(key)
            advanceTimeBy(SETTLE)

            assertEquals(before + 1, fetches, "$freshness: $results")
            assertEquals("v$fetches", results.last { it.startsWith("v") }, "$freshness: $results")
            store.close()
        }
    }

    @Test
    fun rowWithoutEquals_isFetchedOnce() = runTest {
        for (freshness in POLICIES) {
            val row = MutableStateFlow<Pair<Int, String?>>(0 to null)
            val source =
                object : SingleRowTestSourceOfTruth<NoEquals> {
                    override fun reader(key: TestKey): Flow<NoEquals?> = row.map { it.second?.let(::NoEquals) }

                    override suspend fun write(
                        key: TestKey,
                        value: NoEquals,
                    ) = row.update { it.first + 1 to value.text }

                    override suspend fun delete(key: TestKey) = row.update { it.first + 1 to null }
                }
            var fetches = 0
            val store =
                store<TestKey, NoEquals> {
                    dispatcher(StandardTestDispatcher(testScheduler))
                    persistence(source)
                    fetcher {
                        delay(100)
                        NoEquals("v${++fetches}")
                    }
                }
            val results = mutableListOf<StoreResult<NoEquals>>()
            backgroundScope.launch { store.stream(key, freshness).collect { results += it } }
            advanceTimeBy(SETTLE)

            assertEquals(1, fetches, "$freshness")
            assertEquals("v1", assertIs<StoreResult.Data<NoEquals>>(results.last()).value.text)
            store.close()
        }
    }

    @Test
    fun rowOfAnotherWriter_isStale() = runTest {
        val source = RoundingSource()
        var fetches = 0
        val store = open(source) { if (++fetches == 1) "v1.123" else awaitCancellation() }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.CachedOrFetch).collect { results += it } }
        advanceTimeBy(SETTLE)
        val saved = assertIs<StoreResult.Data<String>>(results.last())
        assertEquals("v1", saved.value)
        assertFalse(saved.isStale)

        source.save("other")
        advanceTimeBy(SETTLE)

        val other = assertIs<StoreResult.Data<String>>(results.last())
        assertEquals("other", other.value)
        assertEquals(Origin.SOT, other.origin)
        assertTrue(other.isStale)
        assertEquals(2, fetches)
        store.close()
    }

    /** The source saves equal rows. Another writer saves twice, the second time after a write. */
    @Test
    fun rowOfAnotherWriterAfterAnEqualRow_isStale() = runTest {
        val source = RoundingSource()
        val store = open(source) { awaitCancellation() }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.CachedOrFetch).collect { results += it } }
        val handle = assertNotNull(store.runtime()).writeHandle
        for (number in 1..3) {
            handle.apply(key, "written$number")
            advanceTimeBy(1)
            source.save("other$number")
            advanceTimeBy(1)

            val other = assertIs<StoreResult.Data<String>>(results.last())
            assertEquals("other$number", other.value)
            assertTrue(other.isStale, "number $number")
        }
        store.close()
    }

    @Test
    fun severalStreams_fetchOnce() = runTest {
        for (overlay in listOf(null, PassThroughOverlay)) {
            val source = RoundingSource(reportMillis = 10)
            var fetches = 0
            val store = open(source, overlay) { "v${++fetches}.123" }
            val all = POLICIES.map { freshness -> freshness to collect(store, freshness, settle = 0L) }
            advanceTimeBy(SETTLE)

            for ((freshness, results) in all) {
                assertEquals("v1", results.last(), "$freshness, overlay = ${overlay != null}: $results")
            }
            assertEquals(1, fetches)
            store.close()
        }
    }

    /** No reader is open during the save, so the store can't tell whose row it is. */
    @Test
    fun streamAfterAGet_fetchesAtMostOnceMore() = runTest {
        for (freshness in POLICIES) {
            var fetches = 0
            val store = open(RoundingSource()) { "v${++fetches}.123" }
            store.get(key, Freshness.MustBeFresh)

            val results = collect(store, freshness)

            assertTrue(fetches <= 2, "$freshness: $results")
            assertEquals("v$fetches", results.last { it.startsWith("v") }, "$freshness: $results")
            store.close()
        }
    }

    @Test
    fun confirmedWrite_isShownAsTheSourceSavedIt() = runTest {
        for (freshness in POLICIES) {
            var fetches = 0
            val store = open(RoundingSource()) { "v${++fetches}.123" }
            val results = collect(store, freshness)

            assertNotNull(store.runtime()).writeHandle.apply(key, "w.123")
            advanceTimeBy(SETTLE)

            assertEquals(1, fetches, "$freshness: $results")
            assertEquals("w", results.last(), "$freshness: $results")
            store.close()
        }
    }

    @Test
    fun streamsThatOpenAtDifferentTimes_fetchOnceEach() = runTest {
        for (freshness in POLICIES) {
            for (writeMillis in WRITE_MILLIS) {
                var fetches = 0
                val store = open(RoundingSource(writeMillis = writeMillis)) { "v${++fetches}.123" }
                val first = collect(store, freshness)
                val second = collect(store, freshness)

                val case = "$freshness, write $writeMillis: ${first.take(9)} ${second.take(9)}"
                assertTrue(fetches <= 2, "$fetches fetches, $case")
                assertEquals("v$fetches", first.last(), case)
                assertEquals("v$fetches", second.last(), case)
                store.close()
            }
        }
    }

    @Test
    fun confirmedWrites_causeNoFetch() = runTest {
        for (freshness in POLICIES) {
            for (writeMillis in WRITE_MILLIS) {
                var fetches = 0
                val store = open(RoundingSource(writeMillis = writeMillis)) { "v${++fetches}.123" }
                val results = collect(store, freshness)
                repeat(5) {
                    assertNotNull(store.runtime()).writeHandle.apply(key, "w$it.123")
                    advanceTimeBy(SETTLE)
                }
                assertEquals(1, fetches, "$freshness, write $writeMillis: $results")
                store.close()
            }
        }
    }

    private fun TestScope.open(
        source: RoundingSource,
        overlay: Overlay<TestKey, String>? = null,
        fetch: suspend () -> String,
    ): Store<TestKey, String> =
        store {
            dispatcher(StandardTestDispatcher(testScheduler))
            persistence(source)
            overlay?.let { overlay(it) }
            fetcher {
                delay(100)
                fetch()
            }
        }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
        settle: Long = SETTLE,
    ): MutableList<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch { store.stream(key, freshness).collect { results += name(it) } }
        advanceTimeBy(settle)
        return results
    }

    private fun name(result: StoreResult<String>): String =
        when (result) {
            is StoreResult.Data -> result.value
            is StoreResult.Error -> assertNotNull(result.error::class.simpleName)
            is StoreResult.Loading -> "Loading"
            is StoreResult.Revalidated -> "Revalidated"
        }

    /** One row, saved without the part after the dot. Every save is reported, also an equal one. */
    private class RoundingSource(
        private val reportMillis: Long = 0L,
        private val writeMillis: Long = 0L,
        private val reportsWrittenValueFirst: Boolean = false,
    ) : SingleRowTestSourceOfTruth<String> {
        private val rows = MutableStateFlow<Pair<Int, String?>>(0 to null)

        fun save(value: String?) = rows.update { it.first + 1 to value }

        override fun reader(key: TestKey): Flow<String?> =
            rows.map { it.second }.onEach { delay(reportMillis) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            if (reportsWrittenValueFirst) {
                save(value)
                delay(1)
            }
            save(value.substringBefore('.'))
            delay(writeMillis)
        }

        override suspend fun delete(key: TestKey) = save(null)
    }

    private class NoEquals(val text: String)

    private object PassThroughOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base
    }

    private companion object {
        const val SETTLE = 10_000L
        val REPORT_MILLIS = listOf(0L, 10L)
        val WRITE_MILLIS = listOf(0L, 1L, 20L)
        val POLICIES =
            listOf(
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.MustBeFresh,
                Freshness.MaxAge(1.hours),
            )
    }
}
