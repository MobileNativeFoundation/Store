package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class LoadingAfterErrorTest {
    private val key = TestKey("1")

    @Test
    fun ownFetchFailsAndAnotherFetchConfirmsTheValue_streamDoesNotReturnToLoading() = runTest {
        val rows = InMemorySourceOfTruth<TestKey, String>()
        val records = InMemoryBookkeeper()
        var fetches = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    val number = ++fetches
                    delay(2)
                    if (number == 3) error("offline")
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
            persistence(object : SourceOfTruth<TestKey, String> by rows {
                override fun reader(key: TestKey) = rows.reader(key).onEach { delay(2) }
            })
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey) = records.status(key).also { delay(2) }
                override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                    delay(20)
                    records.recordSuccess(key, meta)
                }
            })
        }
        store.get(key)
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, Freshness.MustBeFresh).collect { results += it } }
        delay(500)
        val before = results.size
        backgroundScope.launch {
            delay(34)
            store.invalidate(key)
        }
        for (time in listOf(35L, 37L)) {
            backgroundScope.launch {
                delay(time)
                runCatching { store.get(key, Freshness.MustBeFresh) }
            }
        }
        advanceTimeBy(10_000)

        assertEquals(
            listOf("Loading", "Data", "Error"),
            results.drop(before).map { checkNotNull(it::class.simpleName) },
        )
        store.close()
    }
}
