package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class StaleAfterStatusFailureTest {
    private val key = TestKey("1")

    @Test
    fun cachedOrFetch_newValueIsUpToDate() = checkFirstFetch(Freshness.CachedOrFetch)

    @Test
    fun staleIfError_newValueIsUpToDate() = checkFirstFetch(Freshness.StaleIfError)

    @Test
    fun mustBeFresh_newValueIsUpToDate() = checkFirstFetch(Freshness.MustBeFresh)

    @Test
    fun cachedOrFetch_onlyTheOldValueIsStale() = checkInvalidate(Freshness.CachedOrFetch)

    @Test
    fun staleIfError_onlyTheOldValueIsStale() = checkInvalidate(Freshness.StaleIfError)

    /** The status read fails when the stream opens. */
    private fun checkFirstFetch(policy: Freshness) = runTest {
        val records = FailingStatus()
        val store = store(records)
        records.statusFails = true
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, policy).collect { results += it } }
        delay(10_000)

        assertEquals(listOf("value1 stale=false"), results.data())
        store.close()
    }

    /** The status read fails after an invalidation, while the stream shows a value. */
    private fun checkInvalidate(policy: Freshness) = runTest {
        val records = FailingStatus()
        val store = store(records)
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, policy).collect { results += it } }
        delay(100)
        records.statusFails = true
        store.invalidate(key)
        delay(10_000)

        assertEquals(
            listOf("value1 stale=false", "value1 stale=true", "value2 stale=false"),
            results.data(),
        )
        store.close()
    }

    @Test
    fun statusReadFailsDuringTheFetch_newValueIsUpToDate() = runTest {
        val records = FailingStatus()
        val store = store(records)
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.CachedOrFetch).collect { results += it } }
        delay(5)
        records.statusFails = true
        assertFailsWith<StoreException> { store.get(key) }
        delay(10_000)

        assertEquals(listOf("value1 stale=false"), results.data())
        store.close()
    }

    private fun List<StoreResult<String>>.data() =
        filterIsInstance<StoreResult.Data<String>>().map { "${it.value} stale=${it.isStale}" }

    private fun TestScope.store(records: Bookkeeper): Store<TestKey, String> {
        var fetches = 0
        return store {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher {
                delay(10)
                "value${++fetches}"
            }
            bookkeeper(records)
        }
    }

    private class FailingStatus(
        private val records: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by records {
        var statusFails = false

        override suspend fun status(key: StoreKey): KeyStatus? {
            if (statusFails) {
                statusFails = false
                error("The disk is busy.")
            }
            return records.status(key)
        }

        /** The stream gets the value before this returns. */
        override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
            delay(5)
            records.recordSuccess(key, meta)
        }
    }
}
