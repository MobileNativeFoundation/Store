package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class StaleAfterConfirmationTest {
    private val key = TestKey("1")

    @Test
    fun fetchEndsWhileTheStreamReadsTheStatus_streamReportsTheConfirmation() = runTest {
        val store = slowStore(Delays(fetch = 0, status = 2, record = 20, row = 5, write = 10))
        val results = collect(store)
        at(21) { store.invalidate(key) }
        at(25) { store.get(key, Freshness.MustBeFresh) }
        at(36) { store.get(key, Freshness.MustBeFresh) }
        advanceTimeBy(10_000)

        assertEquals(listOf("Loading", "Data refreshing", "Data stale", "Revalidated"), results)
        store.close()
    }

    @Test
    fun fetchEndsWhileTheStreamHandlesARow_streamReportsTheConfirmation() = runTest {
        val store =
            slowStore(Delays(fetch = 2, status = 5, record = 20, row = 10, write = 10, statusAfterDelay = true))
        store.get(key)
        val results = collect(store)
        at(23) { store.invalidate(key) }
        at(33) { store.get(key, Freshness.MustBeFresh) }
        advanceTimeBy(10_000)

        assertEquals("Revalidated", results.last())
        assertEquals(1, results.count { it == "Revalidated" })
        store.close()
    }

    @Test
    fun valueNeverShownAsStale_streamStaysQuiet() = runTest {
        val store = slowStore(Delays(fetch = 1, status = 10, record = 0, row = 10, write = 0))
        val results = collect(store)
        at(490) { store.get(key, Freshness.MustBeFresh) }
        at(500) { store.invalidate(key) }
        advanceTimeBy(10_000)

        assertEquals(listOf("Loading", "Data"), results)
        store.close()
    }

    /** The validator lets the stream keep a stale value without a fetch. */
    @Test
    fun invalidateAfterTheConfirmation_isNotReportedAsRevalidated() = runTest {
        val store =
            slowStore(Delays(fetch = 1, status = 0, record = 0, row = 0, write = 0), validator = KeepStaleValues)
        store.get(key)
        store.invalidate(key)
        val results = collect(store)
        delay(100)
        store.get(key, Freshness.MustBeFresh)
        delay(100)
        val before = results.size
        store.invalidate(key)
        delay(1_000)

        assertEquals(emptyList(), results.drop(before))
        store.close()
    }

    private fun TestScope.collect(store: Store<TestKey, String>): List<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(key).collect { result ->
                results +=
                    if (result is StoreResult.Data) {
                        listOfNotNull(
                            "Data",
                            "stale".takeIf { result.isStale },
                            "refreshing".takeIf { result.refreshing },
                        ).joinToString(" ")
                    } else {
                        checkNotNull(result::class.simpleName)
                    }
            }
        }
        return results
    }

    private fun TestScope.at(
        millis: Long,
        action: suspend () -> Unit,
    ) {
        backgroundScope.launch {
            delay(millis)
            action()
        }
    }

    /** Milliseconds. With [statusAfterDelay], the status is read at the end of its delay. */
    private class Delays(
        val fetch: Long,
        val status: Long,
        val record: Long,
        val row: Long,
        val write: Long,
        val statusAfterDelay: Boolean = false,
    )

    private fun TestScope.slowStore(
        delays: Delays,
        validator: FreshnessValidator? = null,
    ): Store<TestKey, String> {
        val rows = InMemorySourceOfTruth<TestKey, String>()
        val records = InMemoryBookkeeper()
        return store {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    delay(delays.fetch)
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
            persistence(object : SourceOfTruth<TestKey, String> by rows {
                override fun reader(key: TestKey) = rows.reader(key).onEach { delay(delays.row) }
                override suspend fun write(key: TestKey, value: String) {
                    delay(delays.write)
                    rows.write(key, value)
                }
            })
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey): KeyStatus? {
                    if (delays.statusAfterDelay) delay(delays.status)
                    val status = records.status(key)
                    if (!delays.statusAfterDelay) delay(delays.status)
                    return status
                }
                override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                    delay(delays.record)
                    records.recordSuccess(key, meta)
                }
            })
            validator?.let { freshnessValidator(it) }
        }
    }

    private object KeepStaleValues : FreshnessValidator {
        override fun plan(context: FreshnessContext): FetchPlan {
            val etag = context.meta?.etag
            return when {
                context.hasResidentValue && context.freshness != Freshness.MustBeFresh -> FetchPlan.Skip
                etag != null -> FetchPlan.Conditional(etag, servesResidentWhileFetching = false)
                else -> FetchPlan.Fetch(servesResidentWhileFetching = false)
            }
        }
    }
}
