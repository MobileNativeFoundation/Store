package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A [Freshness.MaxAge] stream that stays open while its value gets too old. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class MaxAgeStreamRefetchConformanceTest {
    @Test
    fun valuePassesTheBound_streamFetchesAgain() = runTest {
        val fixture = fixture()
        val results = collect(fixture.store)

        advanceTimeBy(BOUND + 1.milliseconds)
        assertEquals(listOf("Loading", "value-1"), results)

        runCurrent()
        assertEquals(listOf("Loading", "value-1", "Loading", "value-2"), results)
        assertEquals(2, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun streamStaysOpen_fetchesOncePerBound() = runTest {
        val fixture = fixture()
        val results = collect(fixture.store)

        advanceTimeBy(BOUND * 10 + 20.milliseconds)

        assertEquals(11, fixture.fetches)
        assertEquals("value-11", results.last())
        fixture.store.close()
    }

    @Test
    fun valueFromBeforeTheCollection_isFetchedAgainWhenItPassesTheBound() = runTest {
        val fixture = fixture()
        fixture.store.get(KEY)
        advanceTimeBy(BOUND * 3 / 4)

        val results = collect(fixture.store)
        advanceTimeBy(BOUND / 4)
        assertEquals(listOf("value-1"), results)

        advanceTimeBy(2.milliseconds)
        assertEquals(listOf("value-1", "Loading", "value-2"), results)
        assertEquals(2, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun refetchFails_streamShowsTheErrorAndTriesAgainAfterOneMoreBound() = runTest {
        val fixture = fixture()
        val results = collect(fixture.store)
        fixture.fails = true

        advanceTimeBy(BOUND + 2.milliseconds)
        assertEquals(listOf("Loading", "value-1", "Loading", "Error Fetch"), results)
        assertEquals(2, fixture.fetches)

        fixture.fails = false
        advanceTimeBy(BOUND - 1.milliseconds)
        assertEquals(2, fixture.fetches)

        advanceTimeBy(1.milliseconds)
        assertEquals(3, fixture.fetches)
        assertEquals("value-3", results.last())
        fixture.store.close()
    }

    @Test
    fun refetchKeepsFailing_fetchesOncePerBound() = runTest {
        val fixture = fixture()
        collect(fixture.store)
        fixture.fails = true

        advanceTimeBy(BOUND * 10 + 20.milliseconds)

        assertEquals(11, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun refetchFailsAfterMoreThanOneBound_nextTryCountsFromTheFailure() = runTest {
        val fixture = fixture()
        collect(fixture.store)
        fixture.fails = true
        fixture.fetchTime = BOUND * 3

        advanceTimeBy(BOUND * 4 + 2.milliseconds)
        assertEquals(2, fixture.fetches)

        advanceTimeBy(BOUND - 1.milliseconds)
        assertEquals(2, fixture.fetches)

        advanceTimeBy(1.milliseconds)
        assertEquals(3, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun valueIsTooOldAtTheStartAndTheFetchFails_streamTriesAgainAfterOneBound() = runTest {
        val fixture = fixture()
        fixture.store.get(KEY)
        advanceTimeBy(BOUND * 2)
        fixture.fails = true
        fixture.fetchTime = BOUND / 2

        val results = collect(fixture.store)
        advanceTimeBy(BOUND / 2 + BOUND)
        assertEquals(listOf("Loading", "Error Fetch"), results)
        assertEquals(2, fixture.fetches)

        fixture.fails = false
        advanceTimeBy(BOUND / 2 + 1.milliseconds)
        assertEquals("value-3", results.last())
        assertEquals(3, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun boundShorterThanOneSecond_fetchesOncePerSecond() = runTest {
        listOf((-1).seconds, Duration.ZERO, 1.milliseconds, 999.milliseconds).forEach { bound ->
            listOf(false, true).forEach { fails ->
                val fixture = fixture()
                collect(fixture.store, bound)
                fixture.fails = fails

                advanceTimeBy(10.seconds + 20.milliseconds)

                assertEquals(11, fixture.fetches, "bound = $bound, fails = $fails")
                fixture.store.close()
            }
        }
    }

    @Test
    fun infiniteBound_neverFetchesAgain() = runTest {
        val fixture = fixture()
        collect(fixture.store, Duration.INFINITE)

        advanceTimeBy(1000.days)
        assertEquals(1, fixture.fetches)

        // This call does not return while a timer runs.
        val collector =
            launch { fixture.store.stream(KEY, Freshness.MaxAge(Duration.INFINITE)).collect {} }
        advanceUntilIdle()
        collector.cancel()
        fixture.store.close()
    }

    @Test
    fun severalStreamsOfOneKey_shareEachRefetch() = runTest {
        val fixture = fixture()
        fixture.fetchTime = 10.milliseconds
        val all = List(5) { collect(fixture.store) }

        advanceTimeBy((BOUND + 11.milliseconds) * 5 + 11.milliseconds)
        assertEquals(6, fixture.fetches)

        fixture.fails = true
        advanceTimeBy((BOUND + 11.milliseconds) * 5)
        assertEquals(11, fixture.fetches)
        all.forEach { assertEquals(all.first(), it) }
        fixture.store.close()
    }

    @Test
    fun anotherCallerRefreshesTheValue_boundCountsFromThatRefresh() = runTest {
        val fixture = fixture()
        val results = collect(fixture.store)
        advanceTimeBy(BOUND / 2)
        fixture.store.get(KEY, Freshness.MustBeFresh)

        advanceTimeBy(BOUND + 1.milliseconds)
        assertEquals(listOf("Loading", "value-1", "value-2"), results)
        assertEquals(2, fixture.fetches)

        runCurrent()
        assertEquals(3, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun fetchByAnotherCallerIsInProgressAtTheBound_streamJoinsIt() = runTest {
        val fixture = fixture()
        val results = collect(fixture.store)
        fixture.fetchTime = BOUND
        advanceTimeBy(BOUND / 2)
        backgroundScope.launch { fixture.store.get(KEY, Freshness.MustBeFresh) }

        advanceTimeBy(BOUND / 2 + 2.milliseconds)
        assertEquals(listOf("Loading", "value-1", "Loading"), results)

        advanceTimeBy(BOUND / 2)
        assertEquals("value-2", results.last())
        assertEquals(2, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun serverConfirmsTheValue_boundCountsFromTheConfirmation() = runTest {
        val fixture = fixture()
        fixture.notModified = true
        val results = collect(fixture.store)

        advanceTimeBy(BOUND * 3 + 20.milliseconds)

        assertEquals(4, fixture.fetches)
        assertEquals(
            listOf("Loading", "value-1") + List(3) { listOf("Loading", "Revalidated") }.flatten(),
            results,
        )
        fixture.store.close()
    }

    @Test
    fun anotherCallerConfirmsTheValueAfterAFailedRefetch_streamShowsTheValue() = runTest {
        listOf(null, IdentityOverlay).forEach { overlay ->
            val fixture = fixture(overlay)
            val results = collect(fixture.store)
            fixture.fails = true
            advanceTimeBy(BOUND + 2.milliseconds)
            assertEquals("Error Fetch", results.last())

            fixture.fails = false
            fixture.notModified = true
            fixture.store.get(KEY, Freshness.MustBeFresh)
            runCurrent()

            assertEquals(listOf("Loading", "value-1", "Loading", "Error Fetch", "value-1"), results)
            assertEquals(3, fixture.fetches)
            fixture.store.close()
        }
    }

    @Test
    fun streamWithAShorterBoundKeepsConfirmingTheValue_otherStreamRecoversToo() = runTest {
        val fixture = fixture()
        fixture.notModified = true
        val long = collect(fixture.store, bound = BOUND * 5)
        fixture.fails = true
        collect(fixture.store, bound = BOUND)
        advanceTimeBy(BOUND * 5 + 2.milliseconds)
        assertEquals("Error Fetch", long.last())

        fixture.fails = false
        advanceTimeBy(BOUND * 2)

        assertEquals("value-1", long.last())
        fixture.store.close()
    }

    @Test
    fun serverConfirmsTheValueButBookkeepingFails_fetchesOncePerBound() = runTest {
        val bookkeeper = FailingBookkeeper()
        val fixture = fixture(bookkeeper = bookkeeper)
        fixture.fetchTime = 10.milliseconds
        fixture.notModified = true
        collect(fixture.store)
        advanceTimeBy(11.milliseconds)
        bookkeeper.fails = true

        advanceTimeBy(BOUND * 10)

        assertTrue(fixture.fetches in 9..11, "fetches = ${fixture.fetches}")
        fixture.store.close()
    }

    @Test
    fun valueHasNoFreshnessMetadataAndTheFetchFails_streamTriesAgainAfterOneBound() = runTest {
        val sourceOfTruth = InMemorySourceOfTruth<TestKey, String>()
        sourceOfTruth.write(KEY, "stored")
        val fixture = fixture(sourceOfTruth = sourceOfTruth)
        fixture.fails = true
        val results = collect(fixture.store)

        advanceTimeBy(BOUND)
        assertEquals(1, fixture.fetches)
        assertEquals("Error Fetch", results.last())

        fixture.fails = false
        advanceTimeBy(1.seconds)
        assertEquals(2, fixture.fetches)
        assertEquals("value-2", results.last())
        fixture.store.close()
    }

    @Test
    fun rowArrivesAfterTheServerConfirmsTheValueForAnotherStream_streamDoesNotFetch() = runTest {
        val fixture = fixture(IdentityOverlay, SlowStatusBookkeeper())
        fixture.fetchTime = 10.milliseconds
        fixture.notModified = true
        collect(fixture.store, bound = 1.seconds)
        advanceTimeBy(40.milliseconds)
        collect(fixture.store, bound = Duration.ZERO)

        advanceTimeBy(10.seconds)

        assertTrue(fixture.fetches <= 21, "fetches = ${fixture.fetches}")
        fixture.store.close()
    }

    @Test
    fun valueFromBeforeTheCollectionAndShortBound_streamWaitsOneSecond() = runTest {
        val fixture = fixture()
        fixture.store.get(KEY)
        advanceTimeBy(50.milliseconds)
        collect(fixture.store, bound = 100.milliseconds)

        advanceTimeBy(1.seconds)
        assertEquals(1, fixture.fetches)

        runCurrent()
        assertEquals(2, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun collectorIsCancelled_leavesNoTimer() = runTest {
        val fixture = fixture()
        val collector: Job = launch { fixture.store.stream(KEY, Freshness.MaxAge(BOUND)).collect {} }
        runCurrent()
        collector.cancel()

        // This call does not return while a timer runs.
        advanceUntilIdle()

        assertEquals(1, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun otherPolicies_doNotFetchAgain() = runTest {
        listOf(
            Freshness.CachedOrFetch,
            Freshness.StaleIfError,
            Freshness.MustBeFresh,
            Freshness.LocalOnly,
        ).forEach { freshness ->
            val fixture = fixture()
            fixture.store.get(KEY)
            backgroundScope.launch { fixture.store.stream(KEY, freshness).collect {} }
            runCurrent()
            val fetches = fixture.fetches

            advanceTimeBy(1.hours)

            assertEquals(fetches, fixture.fetches, "$freshness")
            fixture.store.close()
        }
    }

    @Test
    fun overlayHidesTheConfirmedValue_streamStillFetchesOncePerBound() = runTest {
        val fixture = fixture(overlay = AppendingOverlay)
        val results = collect(fixture.store)

        advanceTimeBy(BOUND * 3 + 20.milliseconds)

        assertEquals(4, fixture.fetches)
        assertEquals("value-4+", results.last())
        fixture.store.close()
    }

    @Test
    fun overlayDeletesTheConfirmedValue_streamStillFetchesOncePerBound() = runTest {
        val fixture = fixture(overlay = DeletingOverlay)
        collect(fixture.store)

        advanceTimeBy(BOUND * 3 + 20.milliseconds)

        assertEquals(4, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun wallClockIsSetBack_streamFetchesWhenTheValueIsTooOldByThatClock() = runTest {
        val fixture = fixture()
        collect(fixture.store)
        fixture.clockOffset = -BOUND / 2

        advanceTimeBy(BOUND * 3 / 2 + 1.milliseconds)
        assertEquals(1, fixture.fetches)

        runCurrent()
        assertEquals(2, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun keyHasNoValue_streamDoesNotFetchAgain() = runTest {
        val fixture = fixture()
        fixture.fails = true
        val results = collect(fixture.store)

        advanceTimeBy(1.hours)

        assertEquals(listOf("Loading", "Error Fetch"), results)
        assertEquals(1, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun valueIsCleared_boundCountsFromTheNextValue() = runTest {
        val fixture = fixture()
        val results = collect(fixture.store)
        advanceTimeBy(BOUND / 2)
        fixture.store.clear(KEY)
        runCurrent()
        assertEquals(listOf("Loading", "value-1", "Loading", "value-2"), results)

        advanceTimeBy(BOUND + 1.milliseconds)
        assertEquals(2, fixture.fetches)

        runCurrent()
        assertEquals(3, fixture.fetches)
        assertEquals("value-3", results.last())
        fixture.store.close()
    }

    @Test
    fun overlayDeletesTheConfirmedValueAndTheServerConfirmsIt_streamFetchesOncePerBound() = runTest {
        val fixture = fixture(DeletingOverlay)
        fixture.notModified = true
        collect(fixture.store)

        advanceTimeBy(BOUND * 10 + 20.milliseconds)

        assertEquals(11, fixture.fetches)
        fixture.store.close()
    }

    @Test
    fun overlayStopsHidingAValueThatAnotherStreamConfirmed_streamShowsTheValue() = runTest {
        val overlay = SwitchableOverlay()
        val fixture = fixture(overlay)
        fixture.notModified = true
        val long = collect(fixture.store, bound = BOUND * 5)
        collect(fixture.store, bound = BOUND)
        advanceTimeBy(BOUND * 3 / 2)
        overlay.setHides(true)
        runCurrent()
        assertEquals("Loading", long.last())

        advanceTimeBy(BOUND / 4)
        overlay.setHides(false)
        runCurrent()

        assertEquals("value-1", long.last())
        fixture.store.close()
    }

    @Test
    fun bookkeepingFailsOnceAndAnotherStreamConfirmsTheValue_streamShowsTheValue() = runTest {
        val bookkeeper = FailingBookkeeper(recordTime = 5.milliseconds)
        bookkeeper.fails = true
        val fixture = fixture(bookkeeper = bookkeeper)
        fixture.notModified = true
        val long = collect(fixture.store, bound = BOUND * 5)
        collect(fixture.store, bound = BOUND)
        advanceTimeBy(BOUND / 2)
        assertEquals(listOf("Loading", "value-1", "Error Fetch"), long)

        bookkeeper.fails = false
        advanceTimeBy(BOUND * 2)

        assertEquals("value-1", long.last())
        fixture.store.close()
    }

    @Test
    fun fetchFailsWhileAnOptimisticCreateIsVisible_streamShowsItOnceAfterTheError() = runTest {
        val fixture = fixture(CreatingOverlay)
        fixture.fails = true

        val results = collect(fixture.store)

        assertEquals(listOf("Loading", "created", "Error Fetch", "created"), results)
        fixture.store.close()
    }

    private class Fixture {
        lateinit var store: Store<TestKey, String>
        var fetches = 0
        var fails = false
        var notModified = false
        var fetchTime = Duration.ZERO
        var clockOffset = Duration.ZERO
    }

    private fun TestScope.fixture(
        overlay: Overlay<TestKey, String>? = null,
        bookkeeper: Bookkeeper = InMemoryBookkeeper(),
        sourceOfTruth: SourceOfTruth<TestKey, String> = InMemorySourceOfTruth(),
    ): Fixture {
        val fixture = Fixture()
        val scheduler = testScheduler
        fixture.store = store {
            dispatcher(StandardTestDispatcher(scheduler))
            wallClock(
                object : WallClock {
                    override fun nowEpochMillis(): Long =
                        scheduler.currentTime + fixture.clockOffset.inWholeMilliseconds
                },
            )
            fetcherOfResult {
                val fetch = ++fixture.fetches
                check(fetch < 50) { "endless fetches" }
                delay(fixture.fetchTime)
                check(!fixture.fails) { "fetch $fetch failed" }
                if (fixture.notModified && fetch > 1) {
                    FetcherResult.NotModified()
                } else {
                    FetcherResult.Success("value-$fetch", etag = "etag")
                }
            }
            persistence(sourceOfTruth)
            bookkeeper(bookkeeper)
            overlay?.let { overlay(it) }
        }
        return fixture
    }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        bound: Duration = BOUND,
    ): List<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(KEY, Freshness.MaxAge(bound)).collect { result ->
                results +=
                    when (result) {
                        is StoreResult.Loading -> "Loading"
                        is StoreResult.Data -> result.value
                        is StoreResult.Revalidated -> "Revalidated"
                        is StoreResult.Error -> "Error ${result.error::class.simpleName}"
                    }
            }
        }
        runCurrent()
        return results
    }

    private class FailingBookkeeper(
        private val recordTime: Duration = Duration.ZERO,
        private val delegate: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by delegate {
        var fails = false

        override suspend fun recordSuccess(
            key: StoreKey,
            meta: StoreMeta,
        ) {
            delay(recordTime)
            check(!fails) { "success was not recorded" }
            delegate.recordSuccess(key, meta)
        }
    }

    private class SlowStatusBookkeeper(
        private val delegate: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by delegate {
        override suspend fun status(key: StoreKey): KeyStatus? {
            delay(20.milliseconds)
            return delegate.status(key)
        }
    }

    private object IdentityOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base
    }

    private object AppendingOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base?.plus("+")
    }

    private object DeletingOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = null
    }

    private object CreatingOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String = base ?: "created"
    }

    private class SwitchableOverlay : Overlay<TestKey, String> {
        private var hides = false
        override val changes = MutableSharedFlow<StoreKey>(extraBufferCapacity = 1)

        fun setHides(value: Boolean) {
            hides = value
            check(changes.tryEmit(KEY))
        }

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base.takeUnless { hides }
    }

    private companion object {
        val KEY = TestKey("max-age-refetch")
        val BOUND = 2.seconds
    }
}
