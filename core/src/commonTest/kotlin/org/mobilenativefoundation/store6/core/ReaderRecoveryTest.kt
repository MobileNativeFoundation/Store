package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

/** The source of truth's reader fails under an open stream, and then reports the same row again. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class ReaderRecoveryTest {
    private val key = TestKey("1")
    private val source = UnreliableSourceOfTruth()

    @Test
    fun unchangedValue_isEmittedAgain() =
        forEachStream { freshness, overlay ->
            val store = open(overlay) { success("v1") }
            store.get(key)
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            assertEquals("v1", results.last())
            results.clear()

            source.fails.value = true
            advanceTimeBy(SETTLE)
            assertEquals(listOf("Persistence"), results)
            source.fails.value = false
            advanceTimeBy(SETTLE)

            assertEquals(listOf("Persistence", "v1"), results)
            store.close()
        }

    @Test
    fun eachOutage_emitsOneErrorAndOneValue() =
        forEachStream { freshness, overlay ->
            val store = open(overlay) { success("v1") }
            store.get(key)
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            results.clear()

            repeat(2) {
                source.fails.value = true
                advanceTimeBy(SETTLE)
                source.fails.value = false
                advanceTimeBy(SETTLE)
            }

            assertEquals(listOf("Persistence", "v1", "Persistence", "v1"), results)
            store.close()
        }

    @Test
    fun streamThatStartsInTheOutage_emitsTheValueAgain() =
        forEachStream(POLICIES - Freshness.MustBeFresh) { freshness, overlay ->
            val store = open(overlay) { success("v1") }
            store.get(key)
            source.fails.value = true
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            assertEquals(listOf("v1", "Persistence"), results)
            source.fails.value = false
            advanceTimeBy(SETTLE)

            assertEquals(listOf("v1", "Persistence", "v1"), results)
            store.close()
        }

    @Test
    fun changedValue_isEmittedWithoutTheOldOne() =
        forEachStream { freshness, overlay ->
            val store = open(overlay) { success(source.row ?: "v1") }
            store.get(key)
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            results.clear()

            source.fails.value = true
            advanceTimeBy(SETTLE)
            source.row = "v2"
            source.fails.value = false
            advanceTimeBy(SETTLE)

            // Some policies fetch for a row that the store did not write.
            assertEquals("Persistence", results.first())
            assertEquals(setOf("v2"), results.drop(1).toSet() - "Loading")
            assertEquals("v2", results.last())
            store.close()
        }

    @Test
    fun missing_isEmittedAgain() =
        forEachStream(listOf(Freshness.LocalOnly)) { freshness, overlay ->
            val store = open(overlay) { error("LocalOnly does not fetch") }
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            source.fails.value = true
            advanceTimeBy(SETTLE)
            source.fails.value = false
            advanceTimeBy(SETTLE)

            assertEquals(listOf("Missing", "Persistence", "Missing"), results)
            store.close()
        }

    @Test
    fun optimisticValue_isEmittedAgain() =
        forEachStream(overlays = listOf(OptimisticOverlay { "queued" })) { freshness, overlay ->
            val store = open(overlay) { success("v1") }
            store.get(key)
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            assertEquals("queued", results.last())
            results.clear()

            source.fails.value = true
            advanceTimeBy(SETTLE)
            source.fails.value = false
            advanceTimeBy(SETTLE)

            assertEquals(listOf("Persistence", "queued"), results)
            store.close()
        }

    @Test
    fun optimisticDelete_emitsLoadingAgain() =
        forEachStream(overlays = listOf(OptimisticOverlay { null })) { freshness, overlay ->
            val store = open(overlay) { success("v1") }
            store.get(key)
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            assertEquals("Loading", results.last())
            results.clear()

            source.fails.value = true
            advanceTimeBy(SETTLE)
            source.fails.value = false
            advanceTimeBy(SETTLE)

            assertEquals(listOf("Persistence", "Loading"), results)
            store.close()
        }

    @Test
    fun fetchThatFailsAfterTheRecovery_followsTheValue() =
        forEachStream(listOf(Freshness.CachedOrFetch, Freshness.StaleIfError)) { freshness, overlay ->
            var fetches = 0
            val store =
                open(overlay) {
                    if (++fetches == 1) {
                        success("v1")
                    } else {
                        delay(2 * SETTLE)
                        FetcherResult.Error(IllegalStateException("offline"))
                    }
                }
            store.get(key)
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            source.fails.value = true
            advanceTimeBy(SETTLE)
            results.clear()
            store.invalidate(key)
            source.fails.value = false
            advanceTimeBy(SETTLE)
            assertEquals("v1", results.last())
            assertEquals(1, results.count { it == "v1" })
            advanceTimeBy(2 * SETTLE)

            assertEquals(listOf("v1", "Fetch"), results.takeLast(2))
            store.close()
        }

    @Test
    fun fetchThatFailsDuringTheOutage_staysTheLastResult() =
        forEachStream(listOf(Freshness.CachedOrFetch, Freshness.StaleIfError)) { freshness, overlay ->
            var fetches = 0
            val store =
                open(overlay) {
                    if (++fetches == 1) success("v1") else FetcherResult.Error(IllegalStateException("offline"))
                }
            store.get(key)
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            results.clear()

            source.fails.value = true
            advanceTimeBy(SETTLE)
            store.invalidate(key)
            advanceTimeBy(SETTLE)
            source.fails.value = false
            advanceTimeBy(SETTLE)

            assertEquals(listOf("Persistence", "Fetch"), results)
            store.close()
        }

    /** Runs [test] for each policy, without an overlay and with each of [overlays]. */
    private fun forEachStream(
        policies: List<Freshness> = POLICIES,
        overlays: List<Overlay<TestKey, String>?> = listOf(null, OptimisticOverlay { it }),
        test: suspend TestScope.(Freshness, Overlay<TestKey, String>?) -> Unit,
    ) = runTest {
        for (freshness in policies) {
            for (overlay in overlays) {
                source.row = null
                try {
                    test(freshness, overlay)
                } catch (failure: AssertionError) {
                    throw AssertionError("$freshness, overlay = ${overlay != null}: ${failure.message}", failure)
                }
            }
        }
    }

    private fun TestScope.open(
        overlay: Overlay<TestKey, String>?,
        answer: suspend () -> FetcherResult<String>,
    ): Store<TestKey, String> =
        store {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcherOfResult { answer() }
            persistence(source)
            overlay?.let { overlay(it) }
        }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
    ): MutableList<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(key, freshness).collect { results += name(it) }
        }
        return results
    }

    private fun name(result: StoreResult<String>): String =
        when (result) {
            is StoreResult.Data -> result.value
            is StoreResult.Loading -> "Loading"
            is StoreResult.Revalidated -> "Revalidated"
            is StoreResult.Error ->
                when (result.error) {
                    is StoreError.Persistence -> "Persistence"
                    is StoreError.Missing -> "Missing"
                    else -> "Fetch"
                }
        }

    private fun success(value: String) = FetcherResult.Success(value)

    private class UnreliableSourceOfTruth : SingleRowTestSourceOfTruth<String> {
        private val rows = MutableStateFlow(Row(null))
        var row: String?
            get() = rows.value.value
            set(value) {
                rows.value = Row(value)
            }
        val fails = MutableStateFlow(false)

        override fun reader(key: TestKey): Flow<String?> =
            combine(rows, fails) { row, fails ->
                check(!fails) { "reader outage" }
                row.value
            }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            row = value
        }

        override suspend fun delete(key: TestKey) {
            row = null
        }

        /** Has no `equals`, so the reader also reports a row that repeats the last value. */
        private class Row(val value: String?)
    }

    private class OptimisticOverlay(
        private val project: (String?) -> String?,
    ) : Overlay<TestKey, String> {
        override val changes = MutableSharedFlow<StoreKey>()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = project(base)
    }

    private companion object {
        /** Longer than the time after which the store reads a failed reader again. */
        const val SETTLE = 1_000L

        val POLICIES =
            listOf(
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.LocalOnly,
                Freshness.MustBeFresh,
                Freshness.MaxAge(1.hours),
            )
    }
}
