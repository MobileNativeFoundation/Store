package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Several streams and reads of one key overlap while the server answers "not modified". Each answer
 * confirms the value for all of them, so the fetches must stop.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class NotModifiedFetchLoopTest {
    @Test
    fun streamAndRead_fetchesStop() =
        forEachPolicy { freshness -> streamAndRead(freshness) }

    @Test
    fun streamWithAHiddenValueAndRead_fetchesStop() =
        forEachPolicy { freshness -> streamAndRead(freshness, overlay = HidingOverlay) }

    @Test
    fun streamOfAValueFromAnEarlierRunAndRead_fetchesStop() =
        forEachPolicy { freshness -> streamAndRead(freshness, savedEarlier = true) }

    private suspend fun TestScope.streamAndRead(
        freshness: Freshness,
        overlay: Overlay<TestKey, String>? = null,
        savedEarlier: Boolean = false,
    ) {
        for (delays in listOf(Delays(5, 6, 8), Delays(2, 4, 8), Delays(0, 1, 2))) {
            for (gap in 0L..24L) {
                val fixture = fixture(delays, overlay, savedEarlier)
                backgroundScope.launch { fixture.store.stream(KEY, freshness).collect {} }
                advanceTimeBy(1.minutes)

                backgroundScope.launch { fixture.store.invalidate(KEY) }
                advanceTimeBy(gap)
                var read: String? = null
                backgroundScope.launch { read = fixture.store.get(KEY, Freshness.MustBeFresh) }
                advanceTimeBy(1.minutes)

                fixture.assertFetchesStopped("$freshness, $delays, $gap ms")
                assertEquals("value", read)
                fixture.store.close()
            }
        }
    }

    @Test
    fun severalReads_fetchesStop() = runTest {
        for (delays in listOf(Delays(0, 1, 2), Delays(5, 6, 8), Delays(10, 6, 8), Delays(0, 6, 9))) {
            for (gap in 1L..12L) {
                val fixture = fixture(delays)
                fixture.store.get(KEY)
                var reads = 0
                repeat(4) {
                    backgroundScope.launch {
                        fixture.store.get(KEY, Freshness.MustBeFresh)
                        reads++
                    }
                    advanceTimeBy(gap)
                }
                advanceTimeBy(1.minutes)

                fixture.assertFetchesStopped("$delays, $gap ms")
                assertEquals(4, reads)
                fixture.store.close()
            }
        }
    }

    @Test
    fun severalStreams_fetchesStop() =
        forEachPolicy { freshness -> severalStreams(freshness) }

    @Test
    fun severalStreamsWithAHiddenValue_fetchesStop() =
        forEachPolicy { freshness -> severalStreams(freshness, overlay = HidingOverlay) }

    @Test
    fun severalStreamsOfAValueFromAnEarlierRun_fetchesStop() =
        forEachPolicy { freshness -> severalStreams(freshness, savedEarlier = true) }

    private suspend fun TestScope.severalStreams(
        freshness: Freshness,
        overlay: Overlay<TestKey, String>? = null,
        savedEarlier: Boolean = false,
    ) {
        for (delays in listOf(Delays(0, 1, 2), Delays(5, 6, 8), Delays(10, 6, 8), Delays(1, 3, 1))) {
            for (gap in 0L..24L) {
                val fixture = fixture(delays, overlay, savedEarlier)
                backgroundScope.launch { fixture.store.stream(KEY, freshness).collect {} }
                advanceTimeBy(1.minutes)

                backgroundScope.launch { fixture.store.invalidate(KEY) }
                for (second in listOf(Freshness.MustBeFresh, Freshness.CachedOrFetch)) {
                    advanceTimeBy(gap)
                    backgroundScope.launch { fixture.store.stream(KEY, second).collect {} }
                }
                advanceTimeBy(1.minutes)

                fixture.assertFetchesStopped("$freshness, $delays, $gap ms")
                fixture.store.close()
            }
        }
    }

    @Test
    fun twoStreamsOfAValueFromAnEarlierRunStart_fetchesStop() =
        forEachPolicy { freshness ->
            for (delays in listOf(Delays(0, 1, 2), Delays(0, 6, 8))) {
                for (gap in 0L..12L) {
                    val fixture = fixture(delays, savedEarlier = true)
                    repeat(2) {
                        backgroundScope.launch { fixture.store.stream(KEY, freshness).collect {} }
                        advanceTimeBy(gap)
                    }
                    advanceTimeBy(1.minutes)

                    fixture.assertFetchesStopped("$freshness, $delays, $gap ms")
                    fixture.store.close()
                }
            }
        }

    @Test
    fun severalStreamsStartTogether_fetchesStop() = runTest {
        val fixture = fixture(Delays(0, 1, 4), rowDelay = 6)
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.CachedOrFetch, Freshness.MustBeFresh)) {
            backgroundScope.launch { fixture.store.stream(KEY, freshness).collect {} }
        }
        advanceTimeBy(1.minutes)

        fixture.assertFetchesStopped()
        fixture.store.close()
    }

    /** The bookkeeper contract asks to absorb a failure to record. The older stale mark then stays. */
    @Test
    fun readsWhoseSuccessIsNotRecorded_fetchesStop() = runTest {
        for (delays in listOf(Delays(0, 5, 5), Delays(1, 5, 5), Delays(5, 6, 8))) {
            for (gap in 0L..24L) {
                val fixture = fixture(delays)
                fixture.store.get(KEY)
                fixture.recordsSuccess = false
                fixture.store.invalidate(KEY)
                var reads = 0
                repeat(4) {
                    backgroundScope.launch {
                        fixture.store.get(KEY, Freshness.MustBeFresh)
                        reads++
                    }
                    advanceTimeBy(gap)
                }
                advanceTimeBy(1.minutes)

                fixture.assertFetchesStopped("$delays, $gap ms")
                assertEquals(4, reads, "$delays, $gap ms")
                fixture.store.close()
            }
        }
    }

    /**
     * The answer that the first read waits for is replaced by one that was invalidated during its
     * fetch. The first and the third read started before that `invalidate`, so they accept that
     * answer. The second read fetches again.
     */
    @Test
    fun readReplacedByALaterInvalidatedAnswer_returnsIt() = runTest {
        val fixture = fixture(Delays(0, 1, 8))
        fixture.store.get(KEY)
        val start = testScheduler.currentTime
        backgroundScope.launch {
            repeat(4) {
                fixture.store.invalidate(KEY)
                delay(9)
            }
        }
        val ends = mutableListOf<Long>()
        repeat(3) {
            backgroundScope.launch {
                fixture.store.get(KEY, Freshness.MustBeFresh)
                ends += testScheduler.currentTime - start
            }
            advanceTimeBy(4)
        }
        advanceTimeBy(1.minutes)

        assertEquals(3, ends.size)
        assertTrue(ends[1] < 20, "The reads returned after $ends ms")
        fixture.assertFetchesStopped()
        fixture.store.close()
    }

    /** The fetches are faster than the bookkeeper, so an answer is always being recorded. */
    @Test
    fun constantReads_allReturnAndStreamsGetAnAnswer() =
        forEachPolicy { freshness ->
            val fixture = fixture(Delays(fetch = 1, status = 5, record = 5))
            fixture.store.get(KEY)
            var started = 0
            var returned = 0
            val reads = backgroundScope.launch {
                while (true) {
                    launch {
                        started++
                        fixture.store.get(KEY, Freshness.MustBeFresh)
                        returned++
                    }
                    delay(7)
                }
            }
            advanceTimeBy(100)
            fixture.store.invalidate(KEY)
            val results = mutableListOf<StoreResult<String>>()
            backgroundScope.launch { fixture.store.stream(KEY, freshness).collect { results += it } }
            advanceTimeBy(3_000)

            assertTrue(started - returned < 10, "$freshness: $returned of $started reads returned")
            assertTrue(results.any { it !is StoreResult.Loading }, "$freshness: $results")
            reads.cancel()
            runCurrent()
            fixture.store.close()
        }

    private fun forEachPolicy(block: suspend TestScope.(Freshness) -> Unit) = runTest {
        block(Freshness.CachedOrFetch)
        block(Freshness.StaleIfError)
        block(Freshness.MustBeFresh)
        block(Freshness.MaxAge(1.hours))
    }

    private data class Delays(
        val fetch: Long,
        val status: Long,
        val record: Long,
    )

    private class Fixture {
        lateinit var store: Store<TestKey, String>
        var fetches = 0
        var recordsSuccess = true

        fun assertFetchesStopped(message: String = "") {
            assertTrue(fetches <= MOST_FETCHES, "$fetches fetches. $message")
        }
    }

    /** The server returns the value once and then answers "not modified". */
    private suspend fun TestScope.fixture(
        delays: Delays,
        overlay: Overlay<TestKey, String>? = null,
        savedEarlier: Boolean = false,
        rowDelay: Long = 0,
    ): Fixture {
        val fixture = Fixture()
        val rows = InMemorySourceOfTruth<TestKey, String>()
        val records = InMemoryBookkeeper()
        if (savedEarlier) {
            rows.write(KEY, "value")
            records.recordSuccess(KEY, SavedEarlier)
        }
        fixture.store =
            store {
                dispatcher(StandardTestDispatcher(testScheduler))
                fetcher(
                    object : Fetcher<TestKey, String> {
                        override suspend fun fetch(
                            key: TestKey,
                            etag: String?,
                        ): FetcherResult<String> {
                            fixture.fetches++
                            delay(delays.fetch)
                            return if (etag == null && !savedEarlier) {
                                FetcherResult.Success("value", "etag")
                            } else {
                                FetcherResult.NotModified("etag")
                            }
                        }
                    },
                )
                persistence(
                    object : SourceOfTruth<TestKey, String> by rows {
                        override fun reader(key: TestKey) = rows.reader(key).onEach { delay(rowDelay) }
                    },
                )
                bookkeeper(
                    object : Bookkeeper by records {
                        override suspend fun status(key: StoreKey) =
                            records.status(key).also { delay(delays.status) }

                        override suspend fun recordSuccess(
                            key: StoreKey,
                            meta: StoreMeta,
                        ) {
                            delay(delays.record)
                            if (fixture.recordsSuccess) records.recordSuccess(key, meta)
                        }
                    },
                )
                overlay?.let { overlay(it) }
            }
        return fixture
    }

    private object HidingOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = null
    }

    private object SavedEarlier : StoreMeta {
        override val writtenAtEpochMillis = 1L
        override val etag = "etag"
    }

    private companion object {
        val KEY = TestKey("not-modified")

        /** Each caller may need one or two fetches. */
        const val MOST_FETCHES = 8
    }
}
