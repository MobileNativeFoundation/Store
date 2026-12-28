package org.mobilenativefoundation.store6.core

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.DefaultFreshnessValidator
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A stream that reported a fetch in flight also reports that the fetch ended. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class FetchEndConformanceTest {
    private val key = TestKey("1")
    private val fetches = GatedFetcher()
    private val servingPolicies =
        listOf(
            Freshness.CachedOrFetch,
            Freshness.StaleIfError,
            Freshness.LocalOnly,
            Freshness.MaxAge(1.hours),
        )

    @Test
    fun otherCallersFetchWithoutANewValue_endsRefreshing() = runTest {
        val answers =
            listOf(
                FetcherResult.NotModified(etag = "first-etag"),
                FetcherResult.Error(IllegalStateException("offline")),
                FetcherResult.Error(CancellationException("cancelled")),
            )
        for (answer in answers) {
            for (freshness in servingPolicies) {
                val fetches = GatedFetcher()
                withFirstValue(open(fetches), fetches) { store ->
                    fetchFor(store)
                    store.observe(freshness) {
                        awaitData("first", refreshing = true)
                        fetches.answer(2, answer)
                        awaitData("first", refreshing = false, isStale = false)
                        runCurrent()
                        expectNoEvents()
                    }
                }
            }
        }
    }

    @Test
    fun otherCallersFetchWithAValue_emitsOnlyThatValue() = runTest {
        for (value in listOf("second", "first")) {
            for (freshness in servingPolicies) {
                val fetches = GatedFetcher()
                withFirstValue(open(fetches), fetches) { store ->
                    fetchFor(store)
                    store.observe(freshness) {
                        awaitData("first", refreshing = true)
                        fetches.answer(2, FetcherResult.Success(value, etag = "second-etag"))
                        awaitData(value, refreshing = false)
                        runCurrent()
                        expectNoEvents()
                    }
                }
            }
        }
    }

    @Test
    fun otherCallersFetchThatCannotBeSaved_endsRefreshing() = runTest {
        val saved = InMemorySourceOfTruth<TestKey, String>()
        val source =
            object : SourceOfTruth<TestKey, String> by saved {
                override suspend fun write(
                    key: TestKey,
                    value: String,
                ) {
                    check(value != "second") { "disk full" }
                    saved.write(key, value)
                }
            }
        withFirstValue(open { persistence(source) }) { store ->
            fetchFor(store)
            store.observe(Freshness.CachedOrFetch) {
                awaitData("first", refreshing = true)
                fetches.answer(2, FetcherResult.Success("second"))
                awaitData("first", refreshing = false)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun valueEmittedDuringOtherCallersFetch_isEmittedAgainWhenTheFetchEnds() = runTest {
        val source = InMemorySourceOfTruth<TestKey, String>()
        withFirstValue(open { persistence(source) }) { store ->
            store.observe(Freshness.LocalOnly) {
                awaitData("first", refreshing = false)
                fetchFor(store)
                runCurrent()
                expectNoEvents()

                source.write(key, "second")
                awaitData("second", refreshing = true)
                source.write(key, "third")
                awaitData("third", refreshing = true)

                fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                awaitData("third", refreshing = false)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun staleValueConfirmedForOtherCaller_isNoLongerStale() = runTest {
        withFirstValue(open()) { store ->
            store.invalidate(key)
            fetchFor(store)
            store.observe(Freshness.LocalOnly) {
                awaitData("first", refreshing = true, isStale = true)
                fetches.answer(2, FetcherResult.NotModified(etag = "first-etag"))
                awaitData("first", refreshing = false, isStale = false)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun staleValueAfterOtherCallersFailure_staysStale() = runTest {
        withFirstValue(open()) { store ->
            store.invalidate(key)
            fetchFor(store)
            store.observe(Freshness.LocalOnly) {
                awaitData("first", refreshing = true, isStale = true)
                fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                awaitData("first", refreshing = false, isStale = true)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun eachFetchOfOtherCallers_isReportedOnlyToStreamsThatShowedIt() = runTest {
        withFirstValue(open()) { store ->
            fetchFor(store)
            store.observe(Freshness.CachedOrFetch) {
                awaitData("first", refreshing = true)
                fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                awaitData("first", refreshing = false)

                fetchFor(store)
                fetches.answer(3, FetcherResult.Error(IllegalStateException("offline")))
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun consecutiveFetchesOfOtherCallers_areReportedOnceAfterTheLastOne() = runTest {
        withFirstValue(open()) { store ->
            backgroundScope.launch {
                repeat(3) { runCatching { store.get(key, Freshness.MustBeFresh) } }
            }
            runCurrent()
            store.observe(Freshness.LocalOnly) {
                awaitData("first", refreshing = true)
                for (number in 2..3) {
                    fetches.answer(number, FetcherResult.Error(IllegalStateException("offline")))
                    runCurrent()
                    expectNoEvents()
                }
                fetches.answer(4, FetcherResult.Error(IllegalStateException("offline")))
                awaitData("first", refreshing = false)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun valueInvalidatedWhenOtherCallersFetchFails_isNotEmittedAgainIfThePolicyHidesIt() = runTest {
        withFirstValue(open()) { store ->
            backgroundScope.launch {
                runCatching { store.get(key, Freshness.MustBeFresh) }
                store.invalidate(key)
            }
            runCurrent()
            store.observe(Freshness.MaxAge(1.hours)) {
                awaitData("first", refreshing = true)
                fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                assertIs<StoreResult.Loading>(awaitItem())
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun invalidatedValueThatACustomValidatorKeeps_isEmittedAgain() = runTest {
        val keepsEveryValue =
            object : FreshnessValidator {
                override fun plan(context: FreshnessContext): FetchPlan =
                    if (context.hasResidentValue && context.freshness is Freshness.MaxAge) {
                        FetchPlan.Skip
                    } else {
                        DefaultFreshnessValidator.plan(context)
                    }
            }
        withFirstValue(open { freshnessValidator(keepsEveryValue) }) { store ->
            backgroundScope.launch {
                runCatching { store.get(key, Freshness.MustBeFresh) }
                store.invalidate(key)
            }
            runCurrent()
            store.observe(Freshness.MaxAge(1.hours)) {
                awaitData("first", refreshing = true)
                fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                awaitData("first", refreshing = false, isStale = true)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun valueThatGotTooOldDuringOtherCallersFetch_isFetchedAgain() = runTest {
        val clock = FakeWallClock(now = 0)
        withFirstValue(open { wallClock(clock) }) { store ->
            fetchFor(store)
            store.observe(Freshness.MaxAge(1.hours)) {
                awaitData("first", refreshing = true)
                clock.now += 8.hours.inWholeMilliseconds
                fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                assertIs<StoreResult.Loading>(awaitItem())
                runCurrent()
                fetches.answer(3, FetcherResult.Success("second"))
                awaitData("second", refreshing = false)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    /** The visible value could change while the stream waits for the status. */
    @Test
    fun endOfOtherCallersFetch_isReportedWithoutWaitingForTheStatus() = runTest {
        var statusDelay = Duration.ZERO
        val saved = InMemoryBookkeeper()
        val bookkeeper =
            object : Bookkeeper by saved {
                override suspend fun status(key: StoreKey): KeyStatus? {
                    delay(statusDelay)
                    return saved.status(key)
                }
            }
        for (freshness in servingPolicies) {
            val fetches = GatedFetcher()
            statusDelay = Duration.ZERO
            withFirstValue(open(fetches) { bookkeeper(bookkeeper) }, fetches) { store ->
                fetchFor(store)
                store.observe(freshness) {
                    awaitData("first", refreshing = true)
                    statusDelay = 1.seconds
                    val endedAt = testScheduler.currentTime
                    fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                    awaitData("first", refreshing = false)
                    assertEquals(endedAt, testScheduler.currentTime)
                }
            }
        }
    }

    @Test
    fun rowThatArrivesAfterALaterFetch_doesNotDelayTheReport() = runTest {
        var rowDelay = Duration.ZERO
        val saved = InMemorySourceOfTruth<TestKey, String>()
        val source =
            object : SourceOfTruth<TestKey, String> by saved {
                override fun reader(key: TestKey): Flow<String?> =
                    saved.reader(key).onEach { delay(rowDelay) }
            }
        withFirstValue(open { persistence(source) }) { store ->
            backgroundScope.launch {
                repeat(2) { runCatching { store.get(key, Freshness.MustBeFresh) } }
            }
            runCurrent()
            store.observe(Freshness.LocalOnly) {
                awaitData("first", refreshing = true)
                rowDelay = 1.seconds
                fetches.answer(2, FetcherResult.Success("first", etag = "second-etag"))
                runCurrent()
                val endedAt = testScheduler.currentTime
                fetches.answer(3, FetcherResult.NotModified(etag = "second-etag"))
                awaitData("first", refreshing = false)
                assertEquals(endedAt, testScheduler.currentTime)
                delay(1.minutes)
                expectNoEvents()
            }
        }
    }

    @Test
    fun optimisticValueWithdrawnWhenOtherCallersFetchEnds_isNotEmittedAgain() = runTest {
        var draft: String? = "draft"
        val changes = MutableSharedFlow<StoreKey>(replay = 1)
        val overlay =
            object : Overlay<TestKey, String> {
                override fun apply(
                    key: TestKey,
                    base: String?,
                ): String? = draft ?: base

                override val changes: Flow<StoreKey> = changes
            }
        withFirstValue(open { overlay(overlay) }) { store ->
            fetchFor(store)
            store.observe(Freshness.CachedOrFetch) {
                awaitData("draft", refreshing = true)
                draft = null
                changes.emit(key)
                fetches.answer(2, FetcherResult.Error(IllegalStateException("offline")))
                val results = mutableListOf<StoreResult.Data<String>>()
                do {
                    results += assertIs<StoreResult.Data<String>>(awaitItem())
                } while (results.last().refreshing)
                assertEquals(List(results.size) { "first" }, results.map { it.value })
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun clearDuringOtherCallersFetch_doesNotShowTheClearedValueAgain() = runTest {
        withFirstValue(open()) { store ->
            fetchFor(store)
            store.observe(Freshness.LocalOnly) {
                awaitData("first", refreshing = true)
                store.clear(key)
                fetches.answer(2, FetcherResult.NotModified(etag = "first-etag"))
                runCurrent()
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                runCurrent()
                expectNoEvents()
            }
        }
    }

    @Test
    fun ownFetch_isReportedOnce() = runTest {
        val answers =
            listOf(
                FetcherResult.NotModified(etag = "first-etag"),
                FetcherResult.Error(IllegalStateException("offline")),
            )
        for (answer in answers) {
            val fetches = GatedFetcher()
            withFirstValue(open(fetches), fetches) { store ->
                store.invalidate(key)
                store.observe(Freshness.CachedOrFetch) {
                    awaitData("first", refreshing = true, isStale = true)
                    fetches.answer(2, answer)
                    if (answer is FetcherResult.NotModified) {
                        assertIs<StoreResult.Revalidated>(awaitItem())
                    } else {
                        assertEquals(true, assertIs<StoreResult.Error>(awaitItem()).servedStale)
                    }
                    runCurrent()
                    expectNoEvents()
                }
            }
        }
    }

    @Test
    fun optimisticValue_isEmittedAgainWhenOtherCallersFetchEnds() = runTest {
        val answers =
            listOf(
                FetcherResult.Success("second", etag = "second-etag"),
                FetcherResult.NotModified(etag = "first-etag"),
                FetcherResult.Deleted,
                FetcherResult.Error(IllegalStateException("offline")),
            )
        for (answer in answers) {
            for (freshness in servingPolicies) {
                val fetches = GatedFetcher()
                withFirstValue(open(fetches) { overlay(AlwaysDraft) }, fetches) { store ->
                    fetchFor(store)
                    store.observe(freshness) {
                        awaitData("draft", refreshing = true)
                        fetches.answer(2, answer)
                        // Removing the confirmed value makes the other policies fetch again.
                        if (answer !is FetcherResult.Deleted || freshness == Freshness.LocalOnly) {
                            awaitData("draft", refreshing = false)
                        }
                        runCurrent()
                        expectNoEvents()
                    }
                }
            }
        }
    }

    @Test
    fun optimisticValue_isEmittedAgainWhenOwnFetchEnds() = runTest {
        val store = open { overlay(AlwaysDraft) }
        try {
            store.observe(Freshness.CachedOrFetch) {
                assertIs<StoreResult.Loading>(awaitItem())
                awaitData("draft", refreshing = true)
                fetches.answer(1, FetcherResult.Success("first"))
                awaitData("draft", refreshing = false)
                runCurrent()
                expectNoEvents()
            }
        } finally {
            store.close()
        }
    }

    /** Overlays a value on every row and on its absence. */
    private object AlwaysDraft : Overlay<TestKey, String> {
        override fun apply(
            key: TestKey,
            base: String?,
        ): String = "draft"

        override val changes: Flow<StoreKey> = emptyFlow()
    }

    /** Starts a fetch that no stream waits for. */
    private fun TestScope.fetchFor(store: Store<TestKey, String>) {
        backgroundScope.launch { runCatching { store.get(key, Freshness.MustBeFresh) } }
        runCurrent()
    }

    private suspend fun TestScope.withFirstValue(
        store: Store<TestKey, String>,
        fetches: GatedFetcher = this@FetchEndConformanceTest.fetches,
        block: suspend TestScope.(Store<TestKey, String>) -> Unit,
    ) {
        try {
            fetchFor(store)
            fetches.answer(1, FetcherResult.Success("first", etag = "first-etag"))
            runCurrent()
            block(store)
        } finally {
            store.close()
        }
    }

    /** Collects on a queued dispatcher, because Turbine's own one would change the task order. */
    private suspend fun Store<TestKey, String>.observe(
        freshness: Freshness,
        validate: suspend ReceiveTurbine<StoreResult<String>>.() -> Unit,
    ) {
        val queued = StandardTestDispatcher(checkNotNull(currentCoroutineContext()[TestCoroutineScheduler]))
        stream(key, freshness).flowOn(queued).test {
            validate()
            cancelAndIgnoreRemainingEvents()
        }
    }

    private suspend fun ReceiveTurbine<StoreResult<String>>.awaitData(
        value: String,
        refreshing: Boolean,
        isStale: Boolean? = null,
    ) {
        val data = assertIs<StoreResult.Data<String>>(awaitItem())
        assertEquals(value, data.value)
        assertEquals(refreshing, data.refreshing, "refreshing of '$value'")
        if (isStale != null) assertEquals(isStale, data.isStale, "isStale of '$value'")
    }

    private fun TestScope.open(
        fetcher: Fetcher<TestKey, String> = fetches,
        configure: StoreBuilder<TestKey, String>.() -> Unit = {},
    ): Store<TestKey, String> {
        return store {
            fetcher(fetcher)
            dispatcher(StandardTestDispatcher(testScheduler))
            configure()
        }
    }

    /** Each fetch waits until the test answers it. */
    private class GatedFetcher : Fetcher<TestKey, String> {
        private val answers = mutableListOf<CompletableDeferred<FetcherResult<String>>>()

        override suspend fun fetch(
            key: TestKey,
            etag: String?,
        ): FetcherResult<String> {
            val answer = CompletableDeferred<FetcherResult<String>>()
            answers += answer
            return answer.await()
        }

        fun answer(
            number: Int,
            result: FetcherResult<String>,
        ) {
            answers[number - 1].complete(result)
        }
    }
}
