package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class LoadingAfterFetchEndedTest {
    private val key = TestKey("1")

    @Test
    fun recordOfTheConfirmationFails_streamReportsTheError() =
        check(
            policy = Freshness.MaxAge(1.hours),
            failingRecord = 2,
            expected = listOf("Loading", "Data", "Loading", "Error"),
        )

    @Test
    fun recordOfTheConfirmationFails_streamWithOverlayReportsTheError() =
        check(
            policy = Freshness.MaxAge(1.hours),
            failingRecord = 2,
            withOverlay = true,
            expected = listOf("Loading", "Data", "Loading", "Error"),
        )

    @Test
    fun validatorWithholdsStaleValues_streamShowsTheConfirmedValue() =
        check(
            policy = Freshness.CachedOrFetch,
            validator = WithholdStaleValues,
            expected = listOf("Loading", "Data", "Loading", "Data", "Revalidated"),
        )

    @Test
    fun validatorWithholdsStaleValues_streamWithOverlayShowsTheConfirmedValue() =
        check(
            policy = Freshness.CachedOrFetch,
            validator = WithholdStaleValues,
            withOverlay = true,
            expected = listOf("Loading", "Data", "Loading", "Data", "Revalidated"),
        )

    /** The other `get` fails with a cancellation, but this stream did not wait for that fetch. */
    @Test
    fun recordOfTheConfirmationTimesOut_streamStaysOpenAndShowsTheValue() =
        check(
            policy = Freshness.MaxAge(1.hours),
            failingRecord = 2,
            recordTimesOut = true,
            expected = listOf("Loading", "Data", "Loading", "Data"),
        )

    /** Another caller's fetch gets "not modified" and ends while the stream reads the status. */
    private fun check(
        policy: Freshness,
        expected: List<String>,
        failingRecord: Int = 0,
        validator: FreshnessValidator? = null,
        recordTimesOut: Boolean = false,
        withOverlay: Boolean = false,
    ) = runTest {
        val rows = InMemorySourceOfTruth<TestKey, String>()
        val records = InMemoryBookkeeper()
        var recorded = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher(object : Fetcher<TestKey, String> {
                override suspend fun fetch(key: TestKey, etag: String?): FetcherResult<String> {
                    delay(1)
                    return if (etag == null) FetcherResult.Success("value", "etag") else FetcherResult.NotModified(etag)
                }
            })
            persistence(object : SourceOfTruth<TestKey, String> by rows {
                override fun reader(key: TestKey) = rows.reader(key).onEach { delay(10) }
            })
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey) = records.status(key).also { delay(10) }
                override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                    if (++recorded == failingRecord) {
                        if (recordTimesOut) withTimeout(1) { awaitCancellation() }
                        error("The disk is full.")
                    }
                    records.recordSuccess(key, meta)
                }
            })
            validator?.let { freshnessValidator(it) }
            if (withOverlay) {
                overlay(object : Overlay<TestKey, String> {
                    override val changes: Flow<StoreKey> = emptyFlow()
                    override fun apply(key: TestKey, base: String?) = base
                })
            }
        }
        val results = mutableListOf<StoreResult<String>>()
        val stream = backgroundScope.launch { store.stream(key, policy).collect { results += it } }
        backgroundScope.launch { delay(490); runCatching { store.get(key, Freshness.MustBeFresh) } }
        backgroundScope.launch { delay(500); store.invalidate(key) }
        advanceTimeBy(10_000)

        assertEquals(expected, results.map { checkNotNull(it::class.simpleName) })
        assertTrue(results.filterIsInstance<StoreResult.Data<String>>().all { it.value == "value" && !it.isStale })
        assertTrue(stream.isActive)
        store.close()
    }

    private object WithholdStaleValues : FreshnessValidator {
        override fun plan(context: FreshnessContext): FetchPlan {
            val etag = context.meta?.etag
            val stale = context.epochStale || context.status?.durablyStale == true
            return when {
                context.hasResidentValue && !stale && context.freshness != Freshness.MustBeFresh -> FetchPlan.Skip
                etag != null -> FetchPlan.Conditional(etag, servesResidentWhileFetching = false)
                else -> FetchPlan.Fetch(servesResidentWhileFetching = false)
            }
        }
    }
}
