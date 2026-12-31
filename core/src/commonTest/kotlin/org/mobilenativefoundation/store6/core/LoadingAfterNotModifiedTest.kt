package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A stream opens while the key is invalidated and another caller fetches. The server answers "not
 * modified", for which the source of truth reports no new row, and the stream must still show the
 * value.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class LoadingAfterNotModifiedTest {
    @Test
    fun cachedOrFetchStream_showsTheValueThatAReadConfirmed() =
        streamShowsTheValue(Freshness.CachedOrFetch) { store ->
            store.get(KEY, Freshness.MustBeFresh)
        }

    @Test
    fun staleIfErrorStream_showsTheValueThatAReadConfirmed() =
        streamShowsTheValue(Freshness.StaleIfError) { store ->
            store.get(KEY, Freshness.MustBeFresh)
        }

    @Test
    fun cachedOrFetchStream_showsTheValueThatAnotherStreamConfirmed() =
        streamShowsTheValue(Freshness.CachedOrFetch) { store ->
            store.stream(KEY, Freshness.MustBeFresh).collect {}
        }

    @Test
    fun staleIfErrorStream_showsTheValueThatAnotherStreamConfirmed() =
        streamShowsTheValue(Freshness.StaleIfError) { store ->
            store.stream(KEY, Freshness.MustBeFresh).collect {}
        }

    /** The server returns the value that the stream showed before the clear. */
    @Test
    fun streamsShowTheSameValueAgainAfterAClear() = runTest {
        val failures = mutableListOf<String>()
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError)) {
            for (calledAt in 0L..8L) {
                for (invalidatedAt in 40L..80L) {
                    val store = store()
                    val results = mutableListOf<StoreResult<String>>()
                    backgroundScope.launch {
                        store.stream(KEY, freshness).collect { results += it }
                    }
                    advanceTimeBy(1_000)
                    results.clear()
                    backgroundScope.launch { store.clear(KEY) }
                    backgroundScope.launch {
                        delay(calledAt)
                        store.get(KEY, Freshness.MustBeFresh)
                    }
                    backgroundScope.launch {
                        delay(invalidatedAt)
                        store.invalidate(KEY)
                    }
                    advanceTimeBy(1_000)
                    store.close()
                    val lastLoading = results.indexOfLast { it is StoreResult.Loading }
                    val lastValue = results.indexOfLast { it is StoreResult.Data }
                    if (lastValue < lastLoading) {
                        failures += "$freshness, $calledAt, $invalidatedAt: " +
                            "${results.map { it::class.simpleName }}"
                    }
                }
            }
        }
        assertEquals(emptyList(), failures)
    }

    private fun streamShowsTheValue(
        freshness: Freshness,
        otherCaller: suspend CoroutineScope.(Store<TestKey, String>) -> Unit,
    ): TestResult = runTest {
        val failures = mutableListOf<String>()
        for (invalidatedAt in 40L..55L) {
            for (calledAt in 40L..80L) {
                val store = store()
                val results = mutableListOf<StoreResult<String>>()
                backgroundScope.launch { store.stream(KEY, freshness).collect { results += it } }
                backgroundScope.launch {
                    delay(invalidatedAt)
                    store.invalidate(KEY)
                }
                backgroundScope.launch {
                    delay(calledAt)
                    otherCaller(store)
                }
                advanceTimeBy(1_000)
                store.close()
                val values = results.filterIsInstance<StoreResult.Data<String>>().map { it.value }
                if ("value" !in values) {
                    failures += "$invalidatedAt, $calledAt: ${results.map { it::class.simpleName }}"
                }
            }
        }
        assertEquals(emptyList(), failures)
    }

    /** The source reports a row after 20 ms, and the bookkeeper answers after 5 ms. */
    private fun TestScope.store(): Store<TestKey, String> {
        val rows = InMemorySourceOfTruth<TestKey, String>()
        val records = InMemoryBookkeeper()
        return store {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher(
                object : Fetcher<TestKey, String> {
                    override suspend fun fetch(
                        key: TestKey,
                        etag: String?,
                    ): FetcherResult<String> {
                        delay(1)
                        return if (etag == null) {
                            FetcherResult.Success("value", "etag")
                        } else {
                            FetcherResult.NotModified(etag)
                        }
                    }
                },
            )
            persistence(
                object : SourceOfTruth<TestKey, String> by rows {
                    override fun reader(key: TestKey) = rows.reader(key).onEach { delay(20) }
                },
            )
            bookkeeper(
                object : Bookkeeper by records {
                    override suspend fun status(key: StoreKey) =
                        records.status(key).also { delay(5) }
                },
            )
        }
    }

    private companion object {
        val KEY = TestKey("1")
    }
}
