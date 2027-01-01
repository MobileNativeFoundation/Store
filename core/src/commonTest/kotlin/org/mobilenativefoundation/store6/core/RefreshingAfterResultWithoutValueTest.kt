package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class RefreshingAfterResultWithoutValueTest {
    private val key = TestKey("1")

    @Test
    fun otherFetchConfirmsTheValue_streamStopsShowingRefreshing() =
        check(otherAnswer = null, expected = listOf("Loading", "value refreshing", "Revalidated", "value"))

    @Test
    fun otherFetchConfirmsTheValue_streamWithOverlayStopsShowingRefreshing() =
        check(
            otherAnswer = null,
            withOverlay = true,
            expected = listOf("Loading", "value refreshing", "Revalidated", "value"),
        )

    @Test
    fun otherFetchFails_streamStopsShowingRefreshing() =
        check(
            otherAnswer = FetcherResult.Error(IllegalStateException("offline")),
            expected = listOf("Loading", "value refreshing", "Revalidated", "value"),
        )

    @Test
    fun otherFetchReturnsANewValue_streamShowsItOnce() =
        check(
            otherAnswer = FetcherResult.Success("new value", "new etag"),
            expected = listOf("Loading", "value refreshing", "Revalidated", "new value"),
        )

    /**
     * The stream's own fetch gets "not modified". When the stream reports that, the fetch of a `get`
     * runs. It ends with [otherAnswer], or with "not modified" if that is `null`.
     */
    private fun check(
        otherAnswer: FetcherResult<String>?,
        expected: List<String>,
        withOverlay: Boolean = false,
    ) = runTest {
        val records = InMemoryBookkeeper()
        var fetches = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey) = records.status(key).also { delay(20) }
            })
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    if (++fetches == 3) {
                        delay(50)
                        if (otherAnswer != null) return otherAnswer
                    }
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
            if (withOverlay) {
                overlay(object : Overlay<TestKey, String> {
                    override val changes: Flow<StoreKey> = emptyFlow()
                    override fun apply(key: TestKey, base: String?) = base
                })
            }
        }
        store.get(key)
        delay(1_000)
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.MustBeFresh).collect { results += it } }
        backgroundScope.launch {
            delay(62)
            runCatching { store.get(key, Freshness.MustBeFresh) }
        }
        advanceTimeBy(5_000)

        assertEquals(expected, results.map { describe(it) })
        assertEquals(3, fetches)
        store.close()
    }

    /** The first fetch saves its value, but the stream reports its error while another fetch runs. */
    @Test
    fun ownFetchFailsWhileAnotherFetchRuns_streamStopsShowingRefreshing() = runTest {
        val rows = InMemorySourceOfTruth<TestKey, String>()
        val records = InMemoryBookkeeper()
        var recorded = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey) = records.status(key).also { delay(20) }
                override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                    delay(20)
                    if (++recorded == 1) error("The disk is full.")
                    records.recordSuccess(key, meta)
                }
            })
            persistence(object : SourceOfTruth<TestKey, String> by rows {
                override fun reader(key: TestKey) = rows.reader(key).onEach { delay(1) }
            })
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    delay(20)
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
        }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.StaleIfError).collect { results += it } }
        backgroundScope.launch {
            delay(1)
            store.invalidate(key)
        }
        for (start in listOf(48L, 56L)) {
            backgroundScope.launch {
                delay(start)
                runCatching { store.get(key, Freshness.MustBeFresh) }
            }
        }
        advanceTimeBy(5_000)

        assertEquals(listOf("Loading", "value refreshing", "Error", "value"), results.map { describe(it) })
        store.close()
    }

    @Test
    fun ownFetchFailsWhileAnotherFetchRuns_maxAgeStreamRepeatsTheValueOnce() = runTest {
        val rows = InMemorySourceOfTruth<TestKey, String>()
        val records = InMemoryBookkeeper()
        var failures = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey): KeyStatus? {
                    delay(5)
                    return records.status(key)
                }
                override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                    delay(2)
                    if (failures > 0) {
                        failures--
                        error("The disk is full.")
                    }
                    records.recordSuccess(key, meta)
                }
            })
            persistence(object : SourceOfTruth<TestKey, String> by rows {
                override suspend fun write(key: TestKey, value: String) {
                    delay(20)
                    rows.write(key, value)
                }
            })
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    delay(2)
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
        }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.MaxAge(1.hours)).collect { results += it } }
        for (start in listOf(4L, 10L)) {
            backgroundScope.launch {
                delay(start)
                store.invalidate(key)
            }
        }
        for (start in listOf(18L, 28L)) {
            backgroundScope.launch {
                delay(start)
                runCatching { store.get(key, Freshness.MustBeFresh) }
            }
        }
        for (start in listOf(25L, 27L, 36L)) {
            backgroundScope.launch {
                delay(start)
                failures++
            }
        }
        advanceTimeBy(5_000)

        assertEquals(listOf("Loading", "value refreshing", "Error", "value"), results.map { describe(it) })
        store.close()
    }

    private fun describe(result: StoreResult<String>): String? =
        if (result is StoreResult.Data) {
            if (result.refreshing) "${result.value} refreshing" else result.value
        } else {
            result::class.simpleName
        }
}
