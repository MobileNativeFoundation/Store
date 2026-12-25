package org.mobilenativefoundation.store6.core

import app.cash.turbine.turbineScope
import app.cash.turbine.withTurbineTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.core.internal.DefaultFreshnessValidator
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.internal.KeyEngine
import org.mobilenativefoundation.store6.core.internal.KeyId
import org.mobilenativefoundation.store6.core.internal.ResultFetcher
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** [Freshness.MaxAge] demand that meets a fetch whose save takes longer than the bound. */
@OptIn(DelicateStoreApi::class, ExperimentalStoreApi::class)
class MaxAgeCommitTailConformanceTest {
    private val key = TestKey("max-age-commit-tail")
    private val bound = Freshness.MaxAge(100.milliseconds)

    @Test
    fun getAfterBoundPassedDuringSave_fetchesAgain() = runTest {
        withSaveHeld { fixture ->
            fixture.clock.now += 200L
            val arriving =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.store.get(key, bound)
                }
            fixture.releaseSave()

            assertEquals("fetched-3", arriving.await())
            assertEquals("fetched-2", fixture.saving.await())
            assertEquals(3, fixture.fetches())
        }
    }

    @Test
    fun getAfterBoundPassedDuringSave_startsItsFetchBeforeTheSaveEnds() = runTest {
        withSaveHeld { fixture ->
            fixture.clock.now += 200L
            val arriving =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.store.get(key, bound)
                }

            awaitUntil { fixture.fetches() == 3 }
            assertFalse(fixture.saving.isCompleted)
            fixture.releaseSave()

            assertEquals("fetched-3", arriving.await())
        }
    }

    @Test
    fun getJoiningSaveThatOutlastsBound_fetchesAgain() = runTest {
        withSaveHeld { fixture ->
            val arriving =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.store.get(key, bound)
                }
            assertEquals(2, fixture.fetches(), "a value within the bound must be joined")
            fixture.clock.now += 200L
            fixture.releaseSave()

            assertEquals("fetched-3", arriving.await())
            assertEquals("fetched-2", fixture.saving.await())
            assertEquals(3, fixture.fetches())
        }
    }

    @Test
    fun getJoiningSaveWithinBound_sharesTheFetch() = runTest {
        withSaveHeld { fixture ->
            fixture.clock.now += 50L
            val arriving =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.store.get(key, bound)
                }
            fixture.clock.now += 50L
            fixture.releaseSave()

            assertEquals("fetched-2", arriving.await())
            assertEquals("fetched-2", fixture.saving.await())
            assertEquals(2, fixture.fetches())
        }
    }

    @Test
    fun getRevalidatedBySaveThatOutlastsBound_returnsTheValue() = runTest {
        withSaveHeld(
            fetch = { call ->
                if (call < 3) {
                    FetcherResult.Success("fetched-$call", etag = "e$call")
                } else {
                    FetcherResult.NotModified(etag = "e2")
                }
            },
            millisPerLaterSave = 200L,
        ) { fixture ->
            val arriving =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.store.get(key, bound)
                }
            fixture.clock.now += 200L
            fixture.releaseSave()

            assertEquals("fetched-2", arriving.await())
            assertEquals(3, fixture.fetches())
        }
    }

    /** Every save outlasts the bound, so a request that rejected its own fetch would never end. */
    @Test
    fun getWhoseOwnSaveOutlastsBound_returnsItsFetch() = runTest {
        val clock = FakeWallClock(now = 1_000L)
        var calls = 0
        val store = storeWith<TestKey, String>(clock = clock) {
            persistence(ClockAdvancingSourceOfTruth(InMemorySourceOfTruth(), clock))
            fetcher { "fetched-${++calls}" }
        }
        try {
            assertEquals("fetched-1", store.get(key, bound))
            assertEquals("fetched-2", store.get(key, bound))
            assertEquals(2, calls)
        } finally {
            store.close()
        }
    }

    /**
     * Other demand keeps saves running back to back, so the request can join one after another.
     * Virtual time drives the saves and the clock.
     */
    @Test
    fun getMeetingBackToBackSavesThatOutlastBound_rejectsOnlyOne() = runTest {
        var calls = 0
        val engine =
            KeyEngine(
                key = key,
                keyId = KeyId.from(key),
                fetcher = ResultFetcher { FetcherResult.Success("fetched-${++calls}") },
                sot = DelayingWriteSourceOfTruth(InMemorySourceOfTruth(), delayMillis = 200L),
                bookkeeper = InMemoryBookkeeper(),
                validator = DefaultFreshnessValidator,
                wallClock =
                    object : WallClock {
                        override fun nowEpochMillis(): Long = testScheduler.currentTime
                    },
                engineScope = backgroundScope,
            )
        engine.get(Freshness.MustBeFresh)
        delay(1_000L)
        backgroundScope.launch {
            repeat(40) {
                launch { engine.get(Freshness.MustBeFresh) }
                delay(150L)
            }
        }
        delay(50L)

        val startedAt = testScheduler.currentTime
        engine.get(bound)

        val elapsed = testScheduler.currentTime - startedAt
        assertTrue(elapsed < 1_000L, "get took $elapsed ms of virtual time")
    }

    @Test
    fun streamAfterBoundPassedDuringSave_neverEmitsTheOlderValue() = runTest {
        withSaveHeld { fixture ->
            fixture.clock.now += 200L
            withTurbineTimeout(TURBINE_DEADLINE) {
                turbineScope {
                    val collector = fixture.store.stream(key, bound).testIn(backgroundScope)
                    assertIs<StoreResult.Loading>(collector.awaitItem())
                    fixture.releaseSave()

                    var frame = collector.awaitItem()
                    while (frame is StoreResult.Loading) frame = collector.awaitItem()
                    assertEquals("fetched-3", assertIs<StoreResult.Data<String>>(frame).value)
                    assertEquals(3, fixture.fetches())
                    collector.cancelAndIgnoreRemainingEvents()
                }
            }
        }
    }

    /**
     * Seeds and invalidates a value, then holds the bookkeeping of the fetch that replaces it. That
     * fetch has written its value, whose age starts at the current clock reading. Durable status
     * reads as stale until the bookkeeping returns, so demand within the bound has to join.
     */
    private suspend fun TestScope.withSaveHeld(
        fetch: (call: Int) -> FetcherResult<String> = { FetcherResult.Success("fetched-$it") },
        millisPerLaterSave: Long = 0L,
        block: suspend (SaveFixture) -> Unit,
    ) {
        val clock = FakeWallClock(now = 1_000L)
        val saveEntered = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val durable = InMemoryBookkeeper()
        var saves = 0
        val gated = object : Bookkeeper by durable {
            override suspend fun recordSuccess(
                key: StoreKey,
                meta: StoreMeta,
            ) {
                saves += 1
                if (saves == 2) {
                    saveEntered.complete(Unit)
                    releaseSave.await()
                }
                if (saves > 2) clock.now += millisPerLaterSave
                durable.recordSuccess(key, meta)
            }
        }
        val calls = MutableStateFlow(0)
        val store = storeWith<TestKey, String>(clock = clock, bookkeeper = gated) {
            fetcherOfResult { fetch(calls.updateAndGet { it + 1 }) }
        }
        try {
            assertEquals("fetched-1", store.get(key, bound))
            store.invalidate(key)
            val saving =
                backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { store.get(key, bound) }
            saveEntered.await()
            block(
                SaveFixture(
                    store = store,
                    clock = clock,
                    saving = saving,
                    fetches = { calls.value },
                    releaseSave = { releaseSave.complete(Unit) },
                ),
            )
        } finally {
            releaseSave.complete(Unit)
            store.close()
        }
    }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)

// Strictly above the 25s runTest bound so runTest stays the only effective timeout.
private val TURBINE_DEADLINE = 30.seconds

private class SaveFixture(
    val store: Store<TestKey, String>,
    val clock: FakeWallClock,
    val saving: Deferred<String>,
    val fetches: () -> Int,
    val releaseSave: () -> Unit,
)

/** Moves [clock] past any bound under test before each write returns. */
@OptIn(DelicateStoreApi::class, ExperimentalStoreApi::class)
private class ClockAdvancingSourceOfTruth<K : StoreKey, V : Any>(
    private val delegate: SourceOfTruth<K, V>,
    private val clock: FakeWallClock,
) : SourceOfTruth<K, V> by delegate {
    override suspend fun write(
        key: K,
        value: V,
    ) {
        delegate.write(key, value)
        clock.now += 200L
    }
}

/** Holds each write for [delayMillis] after it reached [delegate]. */
@OptIn(DelicateStoreApi::class, ExperimentalStoreApi::class)
private class DelayingWriteSourceOfTruth<K : StoreKey, V : Any>(
    private val delegate: SourceOfTruth<K, V>,
    private val delayMillis: Long,
) : SourceOfTruth<K, V> by delegate {
    override suspend fun write(
        key: K,
        value: V,
    ) {
        delegate.write(key, value)
        delay(delayMillis)
    }
}
