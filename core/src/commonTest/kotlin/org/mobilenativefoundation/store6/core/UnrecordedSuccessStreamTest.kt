package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Fetches that streams request after the bookkeeper failed to record the success of a save. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class UnrecordedSuccessStreamTest {
    @Test
    fun afterInvalidate_cachedOrFetchStreamFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.CachedOrFetch)

    @Test
    fun afterInvalidate_staleIfErrorStreamFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.StaleIfError)

    @Test
    fun afterInvalidate_maxAgeStreamFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.MaxAge(1.hours))

    @Test
    fun afterInvalidate_mustBeFreshStreamFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.MustBeFresh)

    @Test
    fun afterInvalidate_cachedOrFetchStreamWithOverlayFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.CachedOrFetch, overlay = IdentityOverlay)

    @Test
    fun afterInvalidate_maxAgeStreamWithOverlayFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.MaxAge(1.hours), overlay = IdentityOverlay)

    @Test
    fun afterInvalidate_mustBeFreshStreamWithOverlayFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.MustBeFresh, overlay = IdentityOverlay)

    @Test
    fun afterInvalidate_bookkeepingFailsAfterTheRowArrives_streamFetchesOnce() =
        fetchesOnceAfterInvalidate(Freshness.CachedOrFetch, recordTime = 5.milliseconds)

    @Test
    fun afterInvalidate_bookkeepingEndsWhileTheStreamReadsTheRow_streamFetchesOnce() =
        fetchesOnceAfterInvalidate(
            freshness = Freshness.CachedOrFetch,
            failureTime = 1.milliseconds,
            statusTime = 5.milliseconds,
        )

    private fun fetchesOnceAfterInvalidate(
        freshness: Freshness,
        overlay: Overlay<TestKey, String>? = null,
        recordTime: Duration = Duration.ZERO,
        failureTime: Duration = Duration.ZERO,
        statusTime: Duration = Duration.ZERO,
    ) = runTest {
        val fixture =
            fixture(
                recordTime = recordTime,
                failureTime = failureTime,
                statusTime = statusTime,
                overlay = overlay,
            )
        val results = collect(fixture.store, freshness)
        advanceTimeBy(1.seconds)

        fixture.bookkeeper.fails = true
        fixture.store.invalidate(KEY)
        advanceTimeBy(10.seconds)
        assertEquals(2, fixture.fetches)
        assertTrue(results.containsAll(listOf("value-2", "Error")), "$results")

        fixture.bookkeeper.fails = false
        fixture.store.invalidate(KEY)
        advanceTimeBy(10.seconds)
        assertEquals(3, fixture.fetches)
        assertEquals("value-3", results.last())
        fixture.store.close()
    }

    @Test
    fun serverConfirmsTheValueAfterInvalidate_cachedOrFetchStreamFetchesOnce() =
        fetchesOnceWhenTheServerConfirmsTheValue(Freshness.CachedOrFetch)

    @Test
    fun serverConfirmsTheValueAfterInvalidate_mustBeFreshStreamFetchesOnce() =
        fetchesOnceWhenTheServerConfirmsTheValue(Freshness.MustBeFresh)

    @Test
    fun serverConfirmsTheValueAfterInvalidate_streamWithOverlayFetchesOnce() =
        fetchesOnceWhenTheServerConfirmsTheValue(Freshness.CachedOrFetch, IdentityOverlay)

    private fun fetchesOnceWhenTheServerConfirmsTheValue(
        freshness: Freshness,
        overlay: Overlay<TestKey, String>? = null,
    ) = runTest {
        val fixture = fixture(notModified = true, overlay = overlay)
        val results = collect(fixture.store, freshness)
        advanceTimeBy(1.seconds)

        fixture.bookkeeper.fails = true
        fixture.store.invalidate(KEY)
        advanceTimeBy(10.seconds)
        assertEquals(2, fixture.fetches)
        assertEquals("Error", results.last())

        fixture.bookkeeper.fails = false
        fixture.store.invalidate(KEY)
        advanceTimeBy(10.seconds)
        assertEquals(3, fixture.fetches)
        assertEquals("Revalidated", results.last())
        fixture.store.close()
    }

    @Test
    fun clockStandsStill_streamFetchesOnceAfterInvalidate() = runTest {
        for (absorbsFailure in listOf(false, true)) {
            for (notModified in listOf(false, true)) {
                for (freshness in ALL_POLICIES) {
                    val fixture = fixture(notModified = notModified, clock = { 0L })
                    collect(fixture.store, freshness)
                    advanceTimeBy(1.seconds)
                    fixture.bookkeeper.absorbsFailure = absorbsFailure
                    fixture.bookkeeper.fails = true
                    fixture.store.invalidate(KEY)
                    advanceTimeBy(10.seconds)

                    assertEquals(2, fixture.fetches)
                    fixture.store.close()
                }
            }
        }
    }

    @Test
    fun bookkeeperAbsorbsItsFailure_streamFetchesOnceAfterInvalidate() = runTest {
        for (notModified in listOf(false, true)) {
            for (freshness in ALL_POLICIES) {
                val fixture = fixture(notModified = notModified)
                val results = collect(fixture.store, freshness)
                advanceTimeBy(1.seconds)

                fixture.bookkeeper.absorbsFailure = true
                fixture.bookkeeper.fails = true
                fixture.store.invalidate(KEY)
                advanceTimeBy(10.seconds)
                assertEquals(2, fixture.fetches)
                assertEquals(if (notModified) "Revalidated" else "value-2", results.last())

                fixture.bookkeeper.fails = false
                fixture.store.invalidate(KEY)
                advanceTimeBy(10.seconds)
                assertEquals(3, fixture.fetches)
                assertEquals(if (notModified) "Revalidated" else "value-3", results.last())
                fixture.store.close()
            }
        }
    }

    @Test
    fun bookkeeperThrowsAfterItRecordedTheSuccess_streamFetchesOnceAfterInvalidate() = runTest {
        for (freshness in ALL_POLICIES) {
            val fixture = fixture()
            collect(fixture.store, freshness)
            advanceTimeBy(1.seconds)
            fixture.bookkeeper.recordsBeforeFailure = true
            fixture.bookkeeper.fails = true
            fixture.store.invalidate(KEY)
            advanceTimeBy(10.seconds)

            assertEquals(2, fixture.fetches, "$freshness")
            fixture.store.close()
        }
    }

    @Test
    fun streamsStartAtDifferentTimes_doNotFetchForEachOther() =
        doNotFetchForEachOther(notModified = false)

    @Test
    fun streamsStartAtDifferentTimesAndTheServerConfirmsTheValue_doNotFetchForEachOther() =
        doNotFetchForEachOther(notModified = true)

    private fun doNotFetchForEachOther(notModified: Boolean) = runTest {
        for (second in listOf(Freshness.CachedOrFetch, Freshness.MaxAge(1.hours))) {
            for (offset in 1..80 step 3) {
                val fixture =
                    fixture(
                        fetchTime = 15.milliseconds,
                        recordTime = 12.milliseconds,
                        statusTime = 9.milliseconds,
                        notModified = notModified,
                    )
                collect(fixture.store, Freshness.MaxAge(1.hours))
                collect(fixture.store, Freshness.MustBeFresh)
                advanceTimeBy(1.seconds)

                fixture.bookkeeper.fails = true
                backgroundScope.launch { fixture.store.invalidate(KEY) }
                advanceTimeBy(offset.milliseconds)
                collect(fixture.store, second)
                advanceTimeBy(10.seconds)

                // One fetch at the start, one after the invalidation and one for the new stream. If
                // the server confirms the value, each older stream can add one of its own.
                val expected = if (notModified) 5 else 3
                assertTrue(fixture.fetches <= expected, "$second after $offset ms: ${fixture.fetches} fetches")
                fixture.store.close()
            }
        }
    }

    @Test
    fun streamStartsShortlyBeforeAnotherInvalidate_doesNotFetchWithoutEnd() = runTest {
        for (gap in 6..34 step 4) {
            val fixture =
                fixture(
                    fetchTime = Duration.ZERO,
                    statusTime = 6.milliseconds,
                    readTime = 10.milliseconds,
                    notModified = true,
                )
            collect(fixture.store, Freshness.CachedOrFetch)
            advanceTimeBy(1.seconds)
            fixture.bookkeeper.fails = true
            fixture.store.invalidate(KEY)
            advanceTimeBy(1.seconds)

            collect(fixture.store, Freshness.CachedOrFetch)
            advanceTimeBy(gap.milliseconds)
            fixture.store.invalidate(KEY)
            advanceTimeBy(10.seconds)

            assertTrue(fixture.fetches <= 6, "after $gap ms: ${fixture.fetches} fetches")
            fixture.store.close()
        }
    }

    @Test
    fun newRead_returnsTheSavedValueWithoutAFetch() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.MaxAge(1.hours))) {
            val fixture = fixture()
            fixture.store.get(KEY)
            fixture.bookkeeper.fails = true
            fixture.store.invalidate(KEY)
            assertFailsWith<StoreException> { fixture.store.get(KEY, Freshness.MustBeFresh) }

            assertEquals("value-2", fixture.store.get(KEY, freshness))
            assertEquals(2, fixture.fetches)
            fixture.store.close()
        }
    }

    @Test
    fun statusReadAndBookkeepingFail_streamFetchesOnce() = runTest {
        for (freshness in ALL_POLICIES) {
            val fixture = fixture()
            val results = collect(fixture.store, freshness)
            advanceTimeBy(1.seconds)
            fixture.bookkeeper.fails = true
            fixture.bookkeeper.failingStatusReads = 1
            assertFailsWith<StoreException> { fixture.store.get(KEY) }
            advanceTimeBy(10.seconds)

            assertEquals(2, fixture.fetches)
            assertEquals("value-2", results.last(), "$freshness: $results")
            val saved = fixture.store.stream(KEY, Freshness.LocalOnly).first { it is StoreResult.Data }
            assertFalse(assertIs<StoreResult.Data<String>>(saved).isStale)
            fixture.store.close()
        }
    }

    @Test
    fun anotherProcessInvalidatesTheKeyAfterAnUnrecordedSave_readFetchesAgain() = runTest {
        for (absorbsFailure in listOf(false, true)) {
            for (otherProcessSavesFirst in listOf(false, true)) {
                val fixture = fixture()
                fixture.bookkeeper.absorbsFailure = absorbsFailure
                fixture.bookkeeper.fails = true
                collect(fixture.store, Freshness.CachedOrFetch)
                advanceTimeBy(1.seconds)
                fixture.bookkeeper.fails = false

                if (otherProcessSavesFirst) fixture.bookkeeper.recordSuccess(KEY, metaWrittenAt(2_000))
                fixture.bookkeeper.markStale(KEY)

                assertEquals("value-2", fixture.store.get(KEY, Freshness.MaxAge(1.hours)))
                fixture.store.close()
            }
        }
    }

    @Test
    fun anotherProcessSavesAndInvalidatesTheKeyAfterAnUnrecordedRefresh_readFetchesAgain() = runTest {
        for (absorbsFailure in listOf(false, true)) {
            val fixture = fixture()
            collect(fixture.store, Freshness.CachedOrFetch)
            advanceTimeBy(1.seconds)
            fixture.bookkeeper.absorbsFailure = absorbsFailure
            fixture.bookkeeper.fails = true
            fixture.store.invalidate(KEY)
            advanceTimeBy(1.seconds)
            fixture.bookkeeper.fails = false

            fixture.bookkeeper.recordSuccess(KEY, metaWrittenAt(3_000))
            fixture.bookkeeper.markStale(KEY)

            assertEquals("value-3", fixture.store.get(KEY, Freshness.MaxAge(1.hours)))
            fixture.store.close()
        }
    }

    @Test
    fun anotherProcessSavesWithAnEarlierTimeAndInvalidatesTheKey_readFetchesAgain() = runTest {
        val fixture = fixture(clock = { 10_000 })
        fixture.store.get(KEY)

        // The save of the other process began earlier and ended later than the save of this store.
        fixture.bookkeeper.recordSuccess(KEY, metaWrittenAt(5_000))
        fixture.bookkeeper.markStale(KEY)

        assertEquals("value-2", fixture.store.get(KEY, Freshness.MaxAge(1.hours)))
        fixture.store.close()
    }

    @Test
    fun keyIsInvalidatedAgainBeforeTheBookkeepingFails_streamFetchesAgain() = runTest {
        for (notModified in listOf(false, true)) {
            for (freshness in ALL_POLICIES) {
                val fixture = fixture(recordTime = 10.milliseconds, notModified = notModified)
                collect(fixture.store, freshness)
                advanceTimeBy(1.seconds)
                fixture.bookkeeper.fails = true
                fixture.store.invalidate(KEY)
                // The new value is saved, and the bookkeeper is still working on it.
                advanceTimeBy(15.milliseconds)
                fixture.store.invalidate(KEY)
                advanceTimeBy(10.seconds)

                assertEquals(3, fixture.fetches, "$freshness, not modified: $notModified")
                fixture.store.close()
            }
        }
    }

    @Test
    fun namespaceIsInvalidatedAfterTheSave_newMaxAgeStreamDoesNotShowTheSavedValue() = runTest {
        val fixture = fixture()
        fixture.store.get(KEY)
        fixture.bookkeeper.fails = true
        fixture.store.invalidate(KEY)
        assertFailsWith<StoreException> { fixture.store.get(KEY, Freshness.MustBeFresh) }
        fixture.bookkeeper.fails = false

        // The invalidation reaches KEY only after the save of the other key has ended.
        fixture.bookkeeper.slowKey = OTHER_KEY
        backgroundScope.launch { fixture.store.get(OTHER_KEY) }
        advanceTimeBy(100.milliseconds)
        val invalidation = backgroundScope.launch { fixture.store.invalidateNamespace(KEY.namespace) }
        advanceTimeBy(100.milliseconds)
        assertTrue(invalidation.isActive)
        val results = collect(fixture.store, Freshness.MaxAge(1.hours))
        advanceTimeBy(100.milliseconds)

        assertEquals(listOf("Loading", "value-4"), results)
        fixture.store.close()
    }

    @Test
    fun fetchFailsAfterAnotherProcessInvalidatedTheKey_streamFetchesAgain() = runTest {
        for (freshness in ALL_POLICIES) {
            val fixture = fixture(fetchTime = 100.milliseconds)
            val results = collect(fixture.store, freshness)
            advanceTimeBy(1.seconds)

            fixture.serverFails = true
            fixture.store.invalidate(KEY)
            advanceTimeBy(30.milliseconds)
            val writes = checkNotNull(fixture.store.runtime()).writeHandle
            writes.applyAcknowledgement(KEY, "written", "etag", writes.captureFreshness(KEY))
            fixture.bookkeeper.markStale(KEY)
            advanceTimeBy(65.milliseconds)
            fixture.serverFails = false
            advanceTimeBy(1.seconds)

            assertEquals(3, fixture.fetches)
            assertEquals("value-3", results.last(), "$freshness: $results")
            fixture.store.close()
        }
    }

    @Test
    fun valueIsConfirmedWhileAFetchFails_mustBeFreshStreamFetchesAgain() = runTest {
        val fixture = fixture(fetchTime = 100.milliseconds)
        val results = collect(fixture.store, Freshness.MustBeFresh)
        advanceTimeBy(1.seconds)

        fixture.serverFails = true
        fixture.store.invalidate(KEY)
        advanceTimeBy(50.milliseconds)
        checkNotNull(fixture.store.runtime()).writeHandle.confirmFresh(KEY, "etag")
        fixture.serverFails = false
        advanceTimeBy(1.seconds)

        assertEquals(3, fixture.fetches)
        assertEquals("value-3", results.last())
        fixture.store.close()
    }

    @Test
    fun valueGetsTooOldWhileBookkeepingFails_maxAgeStreamFetchesOncePerBound() = runTest {
        val fixture = fixture()
        collect(fixture.store, Freshness.MaxAge(2.seconds))
        advanceTimeBy(1.seconds)
        fixture.bookkeeper.fails = true
        fixture.store.invalidate(KEY)
        advanceTimeBy(10.seconds)

        assertTrue(fixture.fetches in 5..7, "${fixture.fetches} fetches")
        fixture.store.close()
    }

    private fun metaWrittenAt(epochMillis: Long): StoreMeta =
        object : StoreMeta {
            override val writtenAtEpochMillis = epochMillis
            override val etag: String? = null
        }

    private class Fixture(
        val bookkeeper: FailingBookkeeper,
    ) {
        lateinit var store: Store<TestKey, String>
        var fetches = 0
        var serverFails = false
    }

    private fun TestScope.fixture(
        fetchTime: Duration = 10.milliseconds,
        recordTime: Duration = Duration.ZERO,
        failureTime: Duration = Duration.ZERO,
        statusTime: Duration = Duration.ZERO,
        readTime: Duration = Duration.ZERO,
        notModified: Boolean = false,
        overlay: Overlay<TestKey, String>? = null,
        clock: () -> Long = { testScheduler.currentTime },
    ): Fixture {
        val fixture = Fixture(FailingBookkeeper(recordTime, failureTime, statusTime))
        val scheduler = testScheduler
        fixture.store = store {
            dispatcher(StandardTestDispatcher(scheduler))
            wallClock(
                object : WallClock {
                    override fun nowEpochMillis(): Long = clock()
                },
            )
            fetcherOfResult {
                val fetch = ++fixture.fetches
                check(fetch < 50) { "endless fetches" }
                val fails = fixture.serverFails
                delay(fetchTime)
                check(!fails) { "server failure" }
                if (notModified && fetch > 1) {
                    FetcherResult.NotModified()
                } else {
                    FetcherResult.Success("value-$fetch", etag = "etag")
                }
            }
            persistence(SlowSourceOfTruth(readTime))
            bookkeeper(fixture.bookkeeper)
            overlay?.let { overlay(it) }
        }
        return fixture
    }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
    ): List<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(KEY, freshness).collect { result ->
                results +=
                    when (result) {
                        is StoreResult.Loading -> "Loading"
                        is StoreResult.Data -> result.value
                        is StoreResult.Revalidated -> "Revalidated"
                        is StoreResult.Error -> "Error"
                    }
            }
        }
        return results
    }

    private class SlowSourceOfTruth(
        private val readTime: Duration,
        private val delegate: SourceOfTruth<TestKey, String> = InMemorySourceOfTruth(),
    ) : SourceOfTruth<TestKey, String> by delegate {
        override fun reader(key: TestKey): Flow<String?> =
            delegate.reader(key).onEach { if (readTime > Duration.ZERO) delay(readTime) }
    }

    private class FailingBookkeeper(
        private val recordTime: Duration,
        private val failureTime: Duration,
        private val statusTime: Duration,
        private val delegate: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by delegate {
        var fails = false
        var absorbsFailure = false
        var recordsBeforeFailure = false
        var failingStatusReads = 0
        var slowKey: StoreKey? = null

        override suspend fun recordSuccess(
            key: StoreKey,
            meta: StoreMeta,
        ) {
            delay(if (key === slowKey) 3.seconds else recordTime)
            if (fails && absorbsFailure) return
            if (recordsBeforeFailure) delegate.recordSuccess(key, meta)
            check(!fails) { "success was not recorded" }
            delegate.recordSuccess(key, meta)
        }

        override suspend fun recordFailure(
            key: StoreKey,
            atEpochMillis: Long,
        ) {
            delay(failureTime)
            delegate.recordFailure(key, atEpochMillis)
        }

        override suspend fun status(key: StoreKey): KeyStatus? {
            delay(statusTime)
            if (failingStatusReads > 0) {
                failingStatusReads--
                error("status was not read")
            }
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

    private companion object {
        val KEY = TestKey("unrecorded-success")
        val OTHER_KEY = TestKey("other")
        val ALL_POLICIES =
            listOf(
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.MaxAge(1.hours),
                Freshness.MustBeFresh,
            )
    }
}
