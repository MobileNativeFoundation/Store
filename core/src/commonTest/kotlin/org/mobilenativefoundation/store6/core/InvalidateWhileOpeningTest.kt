package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class InvalidateWhileOpeningTest {
    private val key = TestKey("1")

    @Test
    fun fetchFails_streamFetchesOnce() = check(FetcherResult.Error(IllegalStateException("offline")))

    @Test
    fun valueIsDeleted_streamFetchesOnce() = check(FetcherResult.Deleted)

    private fun check(secondResult: FetcherResult<String>) = runTest {
        for (millis in 0L..20L) {
            var fetches = 0
            val records = InMemoryBookkeeper()
            val store = store<TestKey, String> {
                dispatcher(StandardTestDispatcher(testScheduler))
                fetcherOfResult { if (++fetches == 1) FetcherResult.Success("value") else secondResult }
                bookkeeper(object : Bookkeeper by records {
                    override suspend fun status(key: StoreKey): KeyStatus? =
                        records.status(key).also { delay(5) }
                })
            }
            store.get(key)
            val results = mutableListOf<StoreResult<String>>()
            backgroundScope.launch { store.stream(key).collect { results += it } }
            delay(millis)
            store.invalidate(key)
            delay(10_000)

            assertEquals(2, fetches, "invalidate after $millis ms")
            assertEquals(1, results.count { it is StoreResult.Error }, "invalidate after $millis ms")
            store.close()
        }
    }
}
