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
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class InvalidateAfterErrorTest {
    private val key = TestKey("1")
    private val offline = FetcherResult.Error(IllegalStateException("offline"))

    @Test
    fun maxAge_showsLoadingDuringTheNextFetch() =
        check(
            freshness = Freshness.MaxAge(1.hours),
            nextFetch = FetcherResult.Success("new"),
            expected = listOf("Loading", "Data", "Error(false)", "Loading", "Data"),
        )

    @Test
    fun cachedOrFetch_nextErrorSaysThatTheValueIsStale() =
        check(
            freshness = Freshness.CachedOrFetch,
            nextFetch = offline,
            expected = listOf("Loading", "Data", "Error(false)", "Error(true)"),
        )

    /** A write is saved during the first fetch, which fails. The collector then invalidates. */
    private fun check(
        freshness: Freshness,
        nextFetch: FetcherResult<String>,
        expected: List<String?>,
    ) = runTest {
        for (statusMillis in listOf(0L, 1L, 5L)) {
            var fetches = 0
            val records = InMemoryBookkeeper()
            val store = store<TestKey, String> {
                dispatcher(StandardTestDispatcher(testScheduler))
                fetcherOfResult {
                    val number = ++fetches
                    delay(100)
                    if (number == 1) offline else nextFetch
                }
                bookkeeper(object : Bookkeeper by records {
                    override suspend fun status(key: StoreKey): KeyStatus? =
                        records.status(key).also { delay(statusMillis) }
                })
            }
            val results = mutableListOf<String?>()
            backgroundScope.launch {
                store.stream(key, freshness).collect { result ->
                    results += result.name()
                    if (result is StoreResult.Error && fetches == 1) launch { store.invalidate(key) }
                }
            }
            delay(50)
            val writer = checkNotNull(store.runtime()).writeHandle
            writer.applyAcknowledgement(key, "saved", null, writer.captureFreshness(key))
            delay(10_000)

            assertEquals(expected, results, "status takes $statusMillis ms")
            store.close()
        }
    }

    private fun StoreResult<String>.name() =
        if (this is StoreResult.Error) "Error($servedStale)" else this::class.simpleName
}
