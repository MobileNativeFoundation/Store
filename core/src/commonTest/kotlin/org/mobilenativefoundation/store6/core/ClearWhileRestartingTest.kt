package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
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
class ClearWhileRestartingTest {
    private val key = TestKey("1")

    @Test
    fun fetchAfterClearFails_streamFetchesOnce() = check(FetcherResult.Error(IllegalStateException("offline")))

    @Test
    fun valueIsDeletedAfterClear_streamFetchesOnce() = check(FetcherResult.Deleted)

    /** A failed status read restarts the stream, and the clear discards the fetch of the restart. */
    private fun check(resultAfterClear: FetcherResult<String>) = runTest {
        var fetches = 0
        var failNextRead = false
        val restartFetchStarted = CompletableDeferred<Unit>()
        val records = InMemoryBookkeeper()
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcherOfResult {
                when (++fetches) {
                    1 -> FetcherResult.Success("value")
                    2 -> {
                        restartFetchStarted.complete(Unit)
                        delay(10)
                        FetcherResult.Success("discarded")
                    }
                    else -> resultAfterClear
                }
            }
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey): KeyStatus? {
                    if (failNextRead) {
                        failNextRead = false
                        error("status")
                    }
                    return records.status(key)
                }
            })
        }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.MustBeFresh).collect { results += it } }
        delay(1_000)
        failNextRead = true
        store.invalidate(key)
        restartFetchStarted.await()
        store.clear(key)
        val resultsBefore = results.size
        delay(10_000)

        assertEquals(3, fetches)
        assertEquals(1, results.drop(resultsBefore).count { it is StoreResult.Error }, "$results")
        store.close()
    }
}
