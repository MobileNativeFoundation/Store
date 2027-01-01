package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class ErrorAfterConfirmationTest {
    private val key = TestKey("1")

    @Test
    fun cachedOrFetch_reportsTheConfirmation() =
        check(Freshness.CachedOrFetch, listOf("Error", "Revalidated"))

    @Test
    fun staleIfError_reportsTheConfirmation() =
        check(Freshness.StaleIfError, listOf("Error", "Revalidated"))

    @Test
    fun mustBeFresh_showsTheValueAgain() =
        check(Freshness.MustBeFresh, listOf("Loading", "Error", "Data", "Revalidated"))

    @Test
    fun maxAge_showsTheValueAgain() =
        check(Freshness.MaxAge(1.hours), listOf("Loading", "Error", "Data"))

    @Test
    fun cachedOrFetchWithOverlay_reportsTheConfirmation() =
        check(Freshness.CachedOrFetch, listOf("Error", "Revalidated"), withOverlay = true)

    @Test
    fun mustBeFreshWithOverlay_showsTheValueAgain() =
        check(Freshness.MustBeFresh, listOf("Loading", "Error", "Data", "Revalidated"), withOverlay = true)

    @Test
    fun confirmationIsNotRecorded_streamKeepsItsError() =
        check(Freshness.CachedOrFetch, listOf("Error"), failingRecord = 2)

    @Test
    fun ownConfirmationIsNotRecorded_streamReportsTheLaterConfirmation() =
        check(
            policy = Freshness.CachedOrFetch,
            expected = listOf("Error", "Revalidated"),
            failingFetch = 0,
            failingRecord = 2,
        )

    /** The value was confirmed before the stream opened, so that does not answer the failed fetch. */
    @Test
    fun valueConfirmedBeforeTheFailedFetch_streamFetchesAndFailsOnce() = runTest {
        for (policy in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError)) {
            var offline = false
            var fetches = 0
            val store = store<TestKey, String> {
                dispatcher(StandardTestDispatcher(testScheduler))
                fetcher(object : Fetcher<TestKey, String> {
                    override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                        fetches++
                        if (offline) error("offline")
                        return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                    }
                })
            }
            store.get(key)
            store.get(key, Freshness.MustBeFresh)
            store.invalidate(key)
            offline = true
            val results = mutableListOf<StoreResult<String>>()
            backgroundScope.launch { store.stream(key, policy).collect { results += it } }
            delay(1_000)

            assertEquals(listOf("Data", "Error"), results.map { checkNotNull(it::class.simpleName) })
            assertEquals(3, fetches)
            store.close()
        }
    }

    @Test
    fun ownFetchConfirmedTheValueBeforeTheFailedFetch_streamFetchesAndFailsOnce() = runTest {
        var offline = false
        var fetches = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    fetches++
                    if (offline) error("offline")
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
        }
        store.get(key)
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.MustBeFresh).collect { results += it } }
        delay(100)
        val before = results.size
        offline = true
        store.invalidate(key)
        delay(1_000)

        assertEquals(listOf("Loading", "Error"), results.drop(before).map { checkNotNull(it::class.simpleName) })
        assertEquals(3, fetches)
        store.close()
    }

    @Test
    fun overlayValueAfterTheError_streamReportsTheLaterConfirmation() = runTest {
        for (policy in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError)) {
            var offline = false
            var optimistic: String? = null
            val overlayChanges = MutableSharedFlow<StoreKey>()
            val store = store<TestKey, String> {
                dispatcher(StandardTestDispatcher(testScheduler))
                fetcher(object : Fetcher<TestKey, String> {
                    override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                        if (offline) error("offline")
                        return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                    }
                })
                overlay(object : Overlay<TestKey, String> {
                    override val changes: Flow<StoreKey> = overlayChanges
                    override fun apply(key: TestKey, base: String?) = optimistic ?: base
                })
            }
            val results = mutableListOf<StoreResult<String>>()
            backgroundScope.launch { store.stream(key, policy).collect { results += it } }
            delay(100)
            offline = true
            store.invalidate(key)
            delay(100)
            for (value in listOf("optimistic", null)) {
                optimistic = value
                overlayChanges.emit(key)
                delay(100)
            }
            val before = results.size
            offline = false
            store.get(key, Freshness.MustBeFresh)
            delay(100)

            assertEquals(listOf("Revalidated"), results.drop(before).map { checkNotNull(it::class.simpleName) })
            store.close()
        }
    }

    /** The fetch after an invalidation fails. Later, the fetch of a `get` confirms the value. */
    private fun check(
        policy: Freshness,
        expected: List<String>,
        withOverlay: Boolean = false,
        failingFetch: Int = 2,
        failingRecord: Int = 0,
    ) = runTest {
        val records = InMemoryBookkeeper()
        var fetches = 0
        var recorded = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    val number = ++fetches
                    delay(5)
                    if (number == failingFetch) error("offline")
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
            bookkeeper(object : Bookkeeper by records {
                override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                    if (++recorded == failingRecord) error("The disk is full.")
                    records.recordSuccess(key, meta)
                }
            })
            if (withOverlay) {
                overlay(object : Overlay<TestKey, String> {
                    override val changes: Flow<StoreKey> = emptyFlow()
                    override fun apply(key: TestKey, base: String?) = base
                })
            }
        }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, policy).collect { results += it } }
        delay(100)
        val before = results.size
        store.invalidate(key)
        delay(100)
        runCatching { store.get(key, Freshness.MustBeFresh) }
        delay(10_000)

        assertEquals(expected, results.drop(before).map { checkNotNull(it::class.simpleName) })
        assertEquals(3, fetches)
        store.close()
    }
}
