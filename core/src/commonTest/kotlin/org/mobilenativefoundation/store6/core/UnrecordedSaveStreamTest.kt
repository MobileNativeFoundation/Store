package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Open streams of a key whose value is saved although the bookkeeper can't record its success. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class UnrecordedSaveStreamTest {
    @Test
    fun bookkeepingFailsDuringAClear_cachedOrFetchStreamFetchesAfterInvalidate() =
        bookkeepingFailsDuringAClear(Freshness.CachedOrFetch)

    @Test
    fun bookkeepingFailsDuringAClear_staleIfErrorStreamFetchesAfterInvalidate() =
        bookkeepingFailsDuringAClear(Freshness.StaleIfError)

    @Test
    fun bookkeepingFailsDuringAClear_maxAgeStreamFetchesAfterInvalidate() =
        bookkeepingFailsDuringAClear(Freshness.MaxAge(1.hours))

    @Test
    fun bookkeepingFailsDuringAClear_mustBeFreshStreamFetchesAfterInvalidate() =
        bookkeepingFailsDuringAClear(Freshness.MustBeFresh)

    @Test
    fun bookkeepingFailsDuringAClear_streamWithOverlayFetchesAfterInvalidate() =
        bookkeepingFailsDuringAClear(Freshness.CachedOrFetch, IdentityOverlay)

    private fun bookkeepingFailsDuringAClear(
        freshness: Freshness,
        overlay: Overlay<TestKey, String>? = null,
    ) = runTest {
        val fixture = fixture(writeTime = 1_500.milliseconds, statusTime = 20.milliseconds, overlay = overlay)
        val results = collect(fixture.store, freshness)
        advanceTimeBy(5.seconds)

        // The clear waits until the save of the next value ends, and that save can't be recorded.
        backgroundScope.launch { fixture.store.invalidate(KEY) }
        advanceTimeBy(200.milliseconds)
        fixture.bookkeeper.fails = true
        backgroundScope.launch { fixture.store.clear(KEY) }
        advanceTimeBy(15.seconds)
        fixture.bookkeeper.fails = false

        assertFetchesAfterInvalidate(fixture, results)
    }

    @Test
    fun rowIsLaterThanTheBookkeepingFailure_cachedOrFetchStreamFetchesAfterInvalidate() =
        rowIsLaterThanTheBookkeepingFailure(Freshness.CachedOrFetch)

    @Test
    fun rowIsLaterThanTheBookkeepingFailure_staleIfErrorStreamFetchesAfterInvalidate() =
        rowIsLaterThanTheBookkeepingFailure(Freshness.StaleIfError)

    @Test
    fun rowIsLaterThanTheBookkeepingFailure_maxAgeStreamFetchesAfterInvalidate() =
        rowIsLaterThanTheBookkeepingFailure(Freshness.MaxAge(1.hours))

    private fun rowIsLaterThanTheBookkeepingFailure(freshness: Freshness) = runTest {
        val fixture =
            fixture(
                writeTime = 10.milliseconds,
                readTime = 50.milliseconds,
                recordTime = 10.milliseconds,
            )
        fixture.bookkeeper.fails = true
        val results = collect(fixture.store, freshness)
        advanceTimeBy(5.seconds)
        fixture.bookkeeper.fails = false

        assertFetchesAfterInvalidate(fixture, results)
    }

    @Test
    fun savedValueIsReplacedBeforeItsRow_cachedOrFetchStreamFetchesAfterInvalidate() =
        savedValueIsReplacedBeforeItsRow(Freshness.CachedOrFetch)

    @Test
    fun savedValueIsReplacedBeforeItsRow_maxAgeStreamFetchesAfterInvalidate() =
        savedValueIsReplacedBeforeItsRow(Freshness.MaxAge(1.hours))

    @Test
    fun savedValueIsReplacedBeforeItsRow_mustBeFreshStreamFetchesAfterInvalidate() =
        savedValueIsReplacedBeforeItsRow(Freshness.MustBeFresh)

    private fun savedValueIsReplacedBeforeItsRow(freshness: Freshness) = runTest {
        val fixture =
            fixture(
                writeTime = 10.milliseconds,
                readTime = 50.milliseconds,
                recordTime = 10.milliseconds,
            )
        val results = collect(fixture.store, freshness)
        advanceTimeBy(5.seconds)

        // The stream waits for the row of value-2. Another caller replaces it with value-3, whose
        // save can't be recorded.
        fixture.store.invalidate(KEY)
        advanceTimeBy(25.milliseconds)
        backgroundScope.launch {
            assertFailsWith<StoreException> { fixture.store.get(KEY, Freshness.MustBeFresh) }
        }
        advanceTimeBy(10.milliseconds)
        fixture.bookkeeper.fails = true
        advanceTimeBy(5.seconds)
        fixture.bookkeeper.fails = false
        assertEquals("value-3", results.last())

        assertFetchesAfterInvalidate(fixture, results)
    }

    @Test
    fun firstFetchIsNotRecorded_streamShowsTheSavedValueAndTheError() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError, Freshness.MaxAge(1.hours))) {
            for (recordTime in listOf(Duration.ZERO, 5.milliseconds)) {
                val fixture = fixture(recordTime = recordTime)
                fixture.bookkeeper.fails = true
                val results = collect(fixture.store, freshness)
                advanceTimeBy(10.seconds)

                // The value and the error can come in either order.
                assertEquals(setOf("Loading", "value-1", "Error"), results.toSet(), "$freshness: $results")
                assertEquals(1, fixture.fetches)
                fixture.store.close()
            }
        }
    }

    @Test
    fun bookkeepingEndsWhileTheStreamReadsTheRow_streamReportsTheError() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError, Freshness.MaxAge(1.hours))) {
            for (statusTime in listOf(1.milliseconds, 5.milliseconds)) {
                val fixture =
                    fixture(
                        writeTime = 10.milliseconds,
                        failureTime = 1.milliseconds,
                        statusTime = statusTime,
                    )
                fixture.bookkeeper.fails = true
                val results = collect(fixture.store, freshness)
                advanceTimeBy(10.seconds)

                assertEquals(setOf("Loading", "value-1", "Error"), results.toSet(), "$freshness: $results")
                assertEquals(1, fixture.fetches)
                fixture.store.close()
            }
        }
    }

    @Test
    fun fetchOfAnotherCallerIsNotRecorded_streamShowsTheSavedValue() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.MaxAge(1.hours), Freshness.MustBeFresh)) {
            val fixture = fixture()
            val results = collect(fixture.store, freshness)
            advanceTimeBy(1.seconds)
            fixture.bookkeeper.fails = true
            assertFailsWith<StoreException> { fixture.store.get(KEY, Freshness.MustBeFresh) }
            advanceTimeBy(1.seconds)

            assertEquals("value-2", results.last(), "$freshness: $results")
            fixture.store.close()
        }
    }

    private suspend fun TestScope.assertFetchesAfterInvalidate(
        fixture: Fixture,
        results: List<String>,
    ) {
        val fetchesBefore = fixture.fetches
        fixture.store.invalidate(KEY)
        advanceTimeBy(1.minutes)

        assertEquals(fetchesBefore + 1, fixture.fetches)
        assertEquals("value-${fixture.fetches}", results.last())
        fixture.store.close()
    }

    private class Fixture(
        val bookkeeper: FailingBookkeeper,
    ) {
        lateinit var store: Store<TestKey, String>
        var fetches = 0
    }

    private fun TestScope.fixture(
        writeTime: Duration = Duration.ZERO,
        readTime: Duration = Duration.ZERO,
        recordTime: Duration = Duration.ZERO,
        failureTime: Duration = Duration.ZERO,
        statusTime: Duration = Duration.ZERO,
        overlay: Overlay<TestKey, String>? = null,
    ): Fixture {
        val fixture = Fixture(FailingBookkeeper(recordTime, failureTime, statusTime))
        fixture.store =
            store {
                dispatcher(StandardTestDispatcher(testScheduler))
                fetcher {
                    delay(10.milliseconds)
                    check(++fixture.fetches < 50) { "endless fetches" }
                    "value-${fixture.fetches}"
                }
                persistence(SlowSourceOfTruth(writeTime, readTime))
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
                        is StoreResult.Data -> result.value
                        is StoreResult.Error -> "Error"
                        is StoreResult.Loading -> "Loading"
                        is StoreResult.Revalidated -> "Revalidated"
                    }
            }
        }
        return results
    }

    private class SlowSourceOfTruth(
        private val writeTime: Duration,
        private val readTime: Duration,
    ) : SingleRowTestSourceOfTruth<String> {
        private val row = MutableStateFlow<String?>(null)

        override fun reader(key: TestKey): Flow<String?> = row.onEach { delay(readTime) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            delay(writeTime)
            row.value = value
        }

        override suspend fun delete(key: TestKey) {
            row.value = null
        }
    }

    private class FailingBookkeeper(
        private val recordTime: Duration,
        private val failureTime: Duration,
        private val statusTime: Duration,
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

        override suspend fun recordFailure(
            key: StoreKey,
            atEpochMillis: Long,
        ) {
            delay(failureTime)
            delegate.recordFailure(key, atEpochMillis)
        }

        override suspend fun status(key: StoreKey): KeyStatus? {
            delay(statusTime)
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
        val KEY = TestKey("unrecorded-save")
    }
}
