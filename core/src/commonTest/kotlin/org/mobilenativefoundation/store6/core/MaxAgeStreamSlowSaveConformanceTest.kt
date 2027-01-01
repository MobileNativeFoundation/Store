package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A [Freshness.MaxAge] stream whose fetched value takes longer to save than the bound. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class MaxAgeStreamSlowSaveConformanceTest {
    @Test
    fun rowIsVisibleBeforeItsWriteReturns_streamKeepsTheFetchedValue() =
        assertKeepsFetchedValue(sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = true))

    @Test
    fun rowIsVisibleAfterItsWriteReturns_streamKeepsTheFetchedValue() =
        assertKeepsFetchedValue(sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = false))

    @Test
    fun slowBookkeeper_streamKeepsTheFetchedValue() =
        assertKeepsFetchedValue(bookkeeper = SlowBookkeeper(SAVE))

    @Test
    fun slowWriteAndSlowBookkeeper_streamKeepsTheFetchedValue() =
        assertKeepsFetchedValue(
            sourceOfTruth = SlowSourceOfTruth(SAVE / 2, visibleDuringWrite = false),
            bookkeeper = SlowBookkeeper(SAVE / 2),
        )

    @Test
    fun slowBookkeeperAndOverlay_streamKeepsTheFetchedValue() =
        assertKeepsFetchedValue(bookkeeper = SlowBookkeeper(SAVE), overlay = IdentityOverlay)

    @Test
    fun storeWithOverlay_streamKeepsTheFetchedValue() =
        assertKeepsFetchedValue(
            sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = true),
            overlay = IdentityOverlay,
        )

    @Test
    fun zeroAndNegativeBounds_streamKeepsTheFetchedValue() = runTest {
        listOf(Duration.ZERO, (-1).seconds).forEach { bound ->
            val fixture =
                fixture(
                    sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = true),
                    bookkeeper = SlowBookkeeper(SAVE),
                )
            val results = collect(fixture.store, bound)
            advanceTimeBy(SAVE * 2 + 500.milliseconds)

            assertEquals(listOf("Loading", "FETCHER value-1"), results, "$bound")
            assertEquals(1, fixture.fetches(), "$bound")
            fixture.store.close()
        }
    }

    @Test
    fun notModifiedWithSlowBookkeeper_streamConfirmsTheValueOnce() = runTest {
        val bookkeeper = SlowBookkeeper(Duration.ZERO)
        val fixture = fixture(bookkeeper = bookkeeper, notModified = true)
        fixture.store.get(KEY)
        advanceTimeBy(BOUND + 1.milliseconds)
        bookkeeper.save = SAVE

        val results = collect(fixture.store)
        advanceTimeBy(SAVE + 1.milliseconds)
        runCurrent()

        assertEquals(listOf("Loading", "FETCHER value-1", "Revalidated"), results)
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun severalStreams_shareOneFetch() = runTest {
        val fixture =
            fixture(
                sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = false),
                fetchTime = 10.milliseconds,
            )
        val first = collect(fixture.store)
        val second = collect(fixture.store)
        advanceTimeBy(SAVE + 11.milliseconds)
        runCurrent()

        assertEquals(listOf("Loading", "FETCHER value-1"), first)
        assertEquals(listOf("Loading", "FETCHER value-1"), second)
        assertEquals(1, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun valueFetchedByAnotherCaller_isAlsoKept() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val fixture = fixture(sourceOfTruth = sourceOfTruth)
        val results = collect(fixture.store)
        assertEquals(1, fixture.fetches())
        sourceOfTruth.save = SAVE
        advanceTimeBy(BOUND / 2)

        backgroundScope.launch { fixture.store.get(KEY, Freshness.MustBeFresh) }
        advanceTimeBy(SAVE + 1.milliseconds)
        runCurrent()

        assertEquals("FETCHER value-2", results.last())
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun streamThatJoinsASaveInProgress_fetchesAgainOnce() = runTest {
        val fixture = fixture(sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = false))
        backgroundScope.launch { fixture.store.get(KEY) }
        runCurrent()
        advanceTimeBy(1.milliseconds)

        val results = collect(fixture.store)
        advanceTimeBy(SAVE * 2 + 1.milliseconds)
        runCurrent()

        assertEquals("FETCHER value-2", results.last())
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun saveOutlastsTheBoundBeforeTheStreamPlans_streamJoinsIt() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val bookkeeper = SlowBookkeeper(Duration.ZERO)
        val fixture = fixture(sourceOfTruth = sourceOfTruth, bookkeeper = bookkeeper)
        fixture.store.get(KEY)
        advanceTimeBy(BOUND + 1.milliseconds)
        sourceOfTruth.save = SAVE

        bookkeeper.statusTime = BOUND + 2.milliseconds
        val results = collect(fixture.store)
        bookkeeper.statusTime = Duration.ZERO
        backgroundScope.launch { fixture.store.get(KEY, Freshness.MustBeFresh) }
        advanceTimeBy(SAVE + 1.milliseconds)
        runCurrent()

        assertEquals(listOf("Loading", "FETCHER value-2"), results)
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun otherRowAppearsAfterASaveOutlastedTheBound_openStreamJoinsThatSave() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val fixture = fixture(sourceOfTruth = sourceOfTruth)
        val results = collect(fixture.store)
        advanceTimeBy(1.milliseconds)
        sourceOfTruth.save = SAVE
        backgroundScope.launch { fixture.store.get(KEY, Freshness.MustBeFresh) }
        advanceTimeBy(BOUND + 1.milliseconds)

        sourceOfTruth.report("external")
        advanceTimeBy(SAVE - BOUND)
        runCurrent()

        assertEquals("FETCHER value-2", results.last())
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun valueExpiresAfterASaveOutlastedTheBound_openStreamJoinsThatSave() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val fixture = fixture(sourceOfTruth = sourceOfTruth)
        // The stream accepts its value for one second, so the bound of the next save ends first.
        val results = collect(fixture.store, bound = 500.milliseconds)
        advanceTimeBy(100.milliseconds)
        sourceOfTruth.save = SAVE
        backgroundScope.launch { fixture.store.get(KEY, Freshness.MustBeFresh) }
        advanceTimeBy(SAVE + 1.milliseconds)
        runCurrent()

        assertEquals(listOf("Loading", "FETCHER value-1", "Loading", "FETCHER value-2"), results)
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun rowReportedAgainAfterTheBound_streamFetchesAgain() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = true)
        val fixture = fixture(sourceOfTruth = sourceOfTruth)
        val results = collect(fixture.store)
        advanceTimeBy(SAVE + 1.milliseconds)
        runCurrent()
        assertEquals(listOf("Loading", "FETCHER value-1"), results)

        sourceOfTruth.reportAgain()
        runCurrent()
        assertEquals(1, fixture.fetches(), "the bound counts from the end of a slow save")

        advanceTimeBy(BOUND)
        sourceOfTruth.reportAgain()
        runCurrent()
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun wallClockIsSetBackDuringTheFetch_streamKeepsTheFetchedValue() = runTest {
        val fixture =
            fixture(
                sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = true),
                fetchTime = 10.milliseconds,
            )
        val results = collect(fixture.store)
        fixture.clockOffset = -(1.hours)
        advanceTimeBy(SAVE + BOUND / 2)

        assertEquals(listOf("Loading", "FETCHER value-1"), results)
        assertEquals(1, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun quicklySavedValueReachesTheStreamAfterTheBound_streamFetchesAgain() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val fixture = fixture(sourceOfTruth = sourceOfTruth)
        val results = collect(fixture.store)
        sourceOfTruth.readerFails.value = true
        runCurrent()
        fixture.store.get(KEY, Freshness.MustBeFresh)
        fixture.fetchTime = BOUND * 2
        advanceTimeBy(BOUND * 2)

        sourceOfTruth.readerFails.value = false
        advanceTimeBy(BOUND * 3 / 2)

        assertEquals("FETCHER value-3", results.last())
        assertEquals(3, fixture.fetches())
        assertEquals(0, results.count { it == "FETCHER value-2" })
        fixture.store.close()
    }

    @Test
    fun valueExpiresDuringAnotherStreamsSave_laterStreamFetchesAgain() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val bookkeeper = SlowBookkeeper(Duration.ZERO)
        val fixture = fixture(sourceOfTruth = sourceOfTruth, bookkeeper = bookkeeper)
        fixture.store.get(KEY)
        advanceTimeBy(BOUND * 2)
        sourceOfTruth.save = BOUND * 3 / 4
        bookkeeper.save = BOUND * 3 / 4

        val first = collect(fixture.store)
        advanceTimeBy(BOUND / 4)
        val second = collect(fixture.store)
        advanceTimeBy(BOUND * 3)

        // The first stream accepts value-2 after its save. The second stream started during that
        // save, so it judges value-2 by its age, which passes the bound while bookkeeping runs.
        assertEquals("FETCHER value-3", first.last())
        assertEquals("FETCHER value-3", second.last())
        assertEquals(3, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun validatorWithAnEarlierLimit_streamDoesNotFetchAgainForTheSameValue() = runTest {
        val refreshAtHalfTheBound =
            object : FreshnessValidator {
                override fun plan(context: FreshnessContext): FetchPlan {
                    val writtenAt = context.meta?.writtenAtEpochMillis
                    return when {
                        writtenAt == null -> FetchPlan.Fetch(servesResidentWhileFetching = false)
                        context.nowEpochMillis - writtenAt > BOUND.inWholeMilliseconds / 2 ->
                            FetchPlan.Fetch(servesResidentWhileFetching = true)
                        else -> FetchPlan.Skip
                    }
                }
            }
        val fixture =
            fixture(
                bookkeeper = SlowBookkeeper(BOUND * 3 / 4),
                validator = refreshAtHalfTheBound,
                fetchTime = 10.milliseconds,
            )
        val results = collect(fixture.store)
        advanceTimeBy(BOUND + 100.milliseconds)

        assertEquals("FETCHER value-1", results.last())
        assertEquals(1, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun statusReadFailsDuringTheFetch_streamKeepsTheFetchedValue() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(SAVE, visibleDuringWrite = false)
        val bookkeeper = SlowBookkeeper(Duration.ZERO)
        val fixture =
            fixture(
                sourceOfTruth = sourceOfTruth,
                bookkeeper = bookkeeper,
                fetchTime = 50.milliseconds,
            )
        val results = collect(fixture.store)
        bookkeeper.statusFails = true
        sourceOfTruth.reportAgain()
        runCurrent()
        assertEquals(listOf("Loading", "Error Persistence"), results)
        bookkeeper.statusFails = false
        advanceTimeBy(SAVE + BOUND / 2)

        assertEquals("FETCHER value-1", results.last(), "$results")
        assertEquals(1, fixture.fetches(), "$results")
        fixture.store.close()
    }

    @Test
    fun shortBound_streamAcceptsAValueForOneSecondAfterItsSave() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val fixture = fixture(sourceOfTruth = sourceOfTruth)
        collect(fixture.store, bound = 100.milliseconds)

        advanceTimeBy(900.milliseconds)
        sourceOfTruth.reportAgain()
        runCurrent()
        assertEquals(1, fixture.fetches())

        advanceTimeBy(100.milliseconds)
        sourceOfTruth.reportAgain()
        runCurrent()
        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    @Test
    fun bookkeepingFailsAfterASlowSave_valueStillExpires() = runTest {
        val sourceOfTruth = SlowSourceOfTruth(Duration.ZERO, visibleDuringWrite = false)
        val bookkeeper = SlowBookkeeper(SAVE, recordFails = true)
        val fixture = fixture(sourceOfTruth = sourceOfTruth, bookkeeper = bookkeeper)
        collect(fixture.store)
        advanceTimeBy(SAVE + BOUND + 1.milliseconds)

        sourceOfTruth.reportAgain()
        runCurrent()

        assertEquals(2, fixture.fetches())
        fixture.store.close()
    }

    private fun assertKeepsFetchedValue(
        sourceOfTruth: SourceOfTruth<TestKey, String> = InMemorySourceOfTruth(),
        bookkeeper: Bookkeeper = InMemoryBookkeeper(),
        overlay: Overlay<TestKey, String>? = null,
    ) = runTest {
        val fixture = fixture(sourceOfTruth, bookkeeper, overlay)
        val results = collect(fixture.store)
        advanceTimeBy(SAVE + BOUND / 2)

        assertEquals(listOf("Loading", "FETCHER value-1"), results)
        assertEquals(1, fixture.fetches())
        fixture.store.close()
    }

    private class Fixture(
        val store: Store<TestKey, String>,
        val fetches: () -> Int,
    ) {
        var clockOffset = Duration.ZERO
        var fetchTime = Duration.ZERO
    }

    private fun TestScope.fixture(
        sourceOfTruth: SourceOfTruth<TestKey, String> = InMemorySourceOfTruth(),
        bookkeeper: Bookkeeper = InMemoryBookkeeper(),
        overlay: Overlay<TestKey, String>? = null,
        notModified: Boolean = false,
        fetchTime: Duration = Duration.ZERO,
        validator: FreshnessValidator? = null,
    ): Fixture {
        lateinit var fixture: Fixture
        var fetches = 0
        val scheduler = testScheduler
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(scheduler))
            wallClock(
                object : WallClock {
                    override fun nowEpochMillis(): Long =
                        scheduler.currentTime + fixture.clockOffset.inWholeMilliseconds
                },
            )
            fetcherOfResult {
                fetches += 1
                check(fetches < 50) { "endless fetches" }
                delay(fixture.fetchTime)
                if (notModified && fetches > 1) {
                    FetcherResult.NotModified()
                } else {
                    FetcherResult.Success("value-$fetches", etag = "etag")
                }
            }
            persistence(sourceOfTruth)
            bookkeeper(bookkeeper)
            overlay?.let { overlay(it) }
            validator?.let { freshnessValidator(it) }
        }
        fixture = Fixture(store) { fetches }
        fixture.fetchTime = fetchTime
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
                        is StoreResult.Data -> "${result.origin} ${result.value}"
                        is StoreResult.Revalidated -> "Revalidated"
                        is StoreResult.Error -> "Error ${result.error::class.simpleName}"
                    }
            }
        }
        runCurrent()
        return results
    }

    /** Takes [save] to write a value, which readers see before or after that time. */
    private class SlowSourceOfTruth(
        var save: Duration,
        private val visibleDuringWrite: Boolean,
    ) : SourceOfTruth<TestKey, String> {
        private class Row(val value: String?)

        private val row = MutableStateFlow(Row(null))
        val readerFails = MutableStateFlow(false)

        override fun reader(key: TestKey): Flow<String?> =
            combine(row, readerFails) { current, fails ->
                check(!fails) { "reader is down" }
                current.value
            }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            if (visibleDuringWrite) row.value = Row(value)
            delay(save)
            if (!visibleDuringWrite) row.value = Row(value)
        }

        override suspend fun delete(key: TestKey) {
            row.value = Row(null)
        }

        override suspend fun deleteNamespace(namespace: StoreNamespace) {
            row.value = Row(null)
        }

        override suspend fun deleteAll() {
            row.value = Row(null)
        }

        fun reportAgain() = report(row.value.value)

        fun report(value: String?) {
            row.value = Row(value)
        }
    }

    /** Takes [save] to record a success. */
    private class SlowBookkeeper(
        var save: Duration,
        private val recordFails: Boolean = false,
        private val delegate: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by delegate {
        var statusFails = false
        var statusTime = Duration.ZERO

        override suspend fun status(key: StoreKey): KeyStatus? {
            delay(statusTime)
            check(!statusFails) { "status is unavailable" }
            return delegate.status(key)
        }

        override suspend fun recordSuccess(
            key: StoreKey,
            meta: StoreMeta,
        ) {
            delay(save)
            check(!recordFails) { "success was not recorded" }
            delegate.recordSuccess(key, meta)
        }
    }

    private object IdentityOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base
    }

    private companion object {
        val KEY = TestKey("max-age-slow-save")
        val BOUND = 2.seconds
        val SAVE = 5.seconds
    }
}
