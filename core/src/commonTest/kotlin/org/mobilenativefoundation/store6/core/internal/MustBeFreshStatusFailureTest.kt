package org.mobilenativefoundation.store6.core.internal

import app.cash.turbine.Event
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.FakeWallClock
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Origin
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.TestKey
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** `MustBeFresh` streams whose bookkeeper throws while the first fetch runs or right after it. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class MustBeFreshStatusFailureTest {
    @Test
    fun statusThrowsAfterFirstFetchFailed_streamReportsTheFetchFailureAndCompletes() = runTest {
        val fixture = Fixture(this)
        fixture.initialDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            fixture.initialDelivery.awaitEntered()
            fixture.settleFetch(0, FetcherResult.Error(IllegalStateException("offline")))
            fixture.bookkeeper.failure = IllegalStateException("status failed")
            fixture.initialDelivery.release()

            assertIs<StoreError.Fetch>(awaitStoreError())
            awaitComplete()
        }
        assertEquals(1, fixture.fetches)
    }

    @Test
    fun statusThrowsAfterFirstFetchReturnedDeleted_streamReportsMissingAndCompletes() = runTest {
        val fixture = Fixture(this)
        fixture.initialDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            fixture.initialDelivery.awaitEntered()
            fixture.settleFetch(0, FetcherResult.Deleted)
            fixture.bookkeeper.failure = IllegalStateException("status failed")
            fixture.initialDelivery.release()

            assertIs<StoreError.Missing>(awaitStoreError())
            awaitComplete()
        }
        assertEquals(1, fixture.fetches)
    }

    @Test
    fun statusThrowsAfterFirstFetchWasCancelled_streamIsCancelled() = runTest {
        val fixture = Fixture(this)
        fixture.initialDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            fixture.initialDelivery.awaitEntered()
            fixture.settleFetch(0, FetcherResult.Error(CancellationException("timed out")))
            fixture.bookkeeper.failure = IllegalStateException("status failed")
            fixture.initialDelivery.release()

            assertIs<CancellationException>(awaitError())
        }
        assertEquals(1, fixture.fetches)
    }

    @Test
    fun statusThrowsWhileFailureIsRendered_streamReportsTheFetchFailureAndCompletes() = runTest {
        val fixture = Fixture(this, overlay = CreateOverlay)
        fixture.outcomeDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            assertIs<StoreResult.Loading>(awaitItem())
            assertEquals(Origin.OVERLAY, assertIs<StoreResult.Data<String>>(awaitItem()).origin)
            fixture.settleFetch(0, FetcherResult.Error(IllegalStateException("offline")))
            fixture.outcomeDelivery.awaitEntered()
            fixture.bookkeeper.failure = IllegalStateException("status failed")
            fixture.outcomeDelivery.release()

            assertIs<StoreError.Fetch>(awaitStoreError())
            awaitComplete()
        }
        assertEquals(1, fixture.fetches)
    }

    @Test
    fun statusThrowsWhileLoadingIsDelivered_streamReportsTheFetchFailureAndCompletes() = runTest {
        val fixture = Fixture(this, overlay = CreateOverlay)
        fixture.initialDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            fixture.initialDelivery.awaitEntered()
            fixture.settleFetch(0, FetcherResult.Error(IllegalStateException("offline")))
            fixture.bookkeeper.beforeStatus = {
                // Lets the collector take Loading, and then fails while it handles that result.
                yield()
                fixture.bookkeeper.failure = IllegalStateException("status failed")
            }
            fixture.initialDelivery.release()

            assertIs<StoreResult.Loading>(awaitItem())
            assertIs<StoreError.Fetch>(awaitStoreError())
            awaitComplete()
        }
        assertEquals(1, fixture.fetches)
    }

    @Test
    fun fetchFailsBeforeStreamRetries_streamReportsBothFailuresAndCompletes() = runTest {
        val fixture = Fixture(this)
        fixture.initialDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            interruptWhileFirstFetchRuns(fixture)
            fixture.settleFetch(0, FetcherResult.Error(IllegalStateException("offline")))
            advanceTimeBy(RETRY_DELAY_MILLIS)

            assertIs<StoreError.Fetch>(awaitStoreError())
            awaitComplete()
        }
        assertEquals(1, fixture.fetches)
    }

    @Test
    fun fetchFailsWhileRetryPlans_streamReportsTheFetchFailureAndCompletes() = runTest {
        val fixture = Fixture(this)
        fixture.initialDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            interruptWhileFirstFetchRuns(fixture)
            fixture.bookkeeper.beforeStatus = {
                fixture.bookkeeper.beforeStatus = {}
                fixture.settleFetch(0, FetcherResult.Error(IllegalStateException("offline")))
            }
            advanceTimeBy(RETRY_DELAY_MILLIS)

            assertIs<StoreError.Fetch>(awaitStoreError())
            awaitComplete()
        }
    }

    @Test
    fun statusThrowsAfterReplacementFetchFailed_streamReportsTheFetchFailureAndCompletes() = runTest {
        val fixture = Fixture(this)
        seedValue(fixture)
        fixture.outcomeDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            assertIs<StoreResult.Loading>(awaitItem())
            fixture.settleFetch(1, FetcherResult.NotModified())
            fixture.outcomeDelivery.awaitEntered()
            fixture.engine.invalidate()
            fixture.bookkeeper.beforeStatus = {
                if (fixture.engine.state.value.fetch is FetchSlot.InFlight) {
                    fixture.bookkeeper.beforeStatus = {}
                    fixture.settleFetch(2, FetcherResult.Error(IllegalStateException("offline")))
                    fixture.bookkeeper.failure = IllegalStateException("status failed")
                }
            }
            fixture.outcomeDelivery.release()

            assertIs<StoreError.Fetch>(awaitStoreError())
            awaitComplete()
        }
        assertEquals(3, fixture.fetches)
    }

    @Test
    fun statusThrowsAfterFetchForReplacedValueFailed_streamReportsTheFetchFailure() = runTest {
        val fixture = Fixture(this, overlay = CreateOverlay)
        seedValue(fixture)
        fixture.outcomeDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            runCurrent()
            fixture.settleFetch(1, FetcherResult.NotModified())
            fixture.outcomeDelivery.awaitEntered()
            // The server confirmed a value that is no longer the local one.
            fixture.engine.clear()
            runCurrent()
            val confirmation = fixture.outcomeDelivery
            fixture.outcomeDelivery = Gate().apply { arm() }
            confirmation.release()
            runCurrent()
            fixture.settleFetch(2, FetcherResult.Error(IllegalStateException("offline")))
            fixture.outcomeDelivery.awaitEntered()
            fixture.bookkeeper.failure = IllegalStateException("status failed")
            fixture.outcomeDelivery.release()

            assertIs<StoreError.Fetch>(awaitErrorsUntilCompletion().single())
        }
        assertEquals(3, fixture.fetches)
    }

    @Test
    fun statusThrowsAfterTheFetchThatFollowsAClearFailed_streamReportsTheFetchFailure() = runTest {
        val fixture = Fixture(this, overlay = CreateOverlay)
        fixture.outcomeDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            runCurrent()
            fixture.engine.clear()
            fixture.settleFetch(0, FetcherResult.Success("discarded"))
            fixture.outcomeDelivery.awaitEntered()
            fixture.bookkeeper.beforeStatus = {
                if (fixture.engine.state.value.fetch is FetchSlot.InFlight) {
                    fixture.bookkeeper.beforeStatus = {}
                    fixture.settleFetch(1, FetcherResult.Error(IllegalStateException("offline")))
                    fixture.bookkeeper.failure = IllegalStateException("status failed")
                }
            }
            fixture.outcomeDelivery.release()

            assertIs<StoreError.Fetch>(awaitErrorsUntilCompletion().single())
        }
        assertEquals(2, fixture.fetches)
    }

    @Test
    fun fetchFailureIsStillBeingRecordedWhenStreamRetries_streamReportsItAndCompletes() = runTest {
        val fixture = Fixture(this)
        seedValue(fixture)
        fixture.initialDelivery.arm()
        fixture.bookkeeper.recordFailureGate.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            interruptWhileFirstFetchRuns(fixture)
            fixture.failFetch(1)
            fixture.bookkeeper.recordFailureGate.awaitEntered()
            advanceTimeBy(RETRY_DELAY_MILLIS)
            runCurrent()
            fixture.bookkeeper.recordFailureGate.release()

            assertIs<StoreError.Fetch>(awaitStoreError())
            awaitComplete()
        }
    }

    @Test
    fun fetchSucceedsAfterStreamRetries_streamServesItsValueAndStaysOpen() = runTest {
        val fixture = Fixture(this)
        fixture.initialDelivery.arm()

        fixture.engine.stream(Freshness.MustBeFresh).test {
            interruptWhileFirstFetchRuns(fixture)
            advanceTimeBy(RETRY_DELAY_MILLIS)
            assertIs<StoreResult.Loading>(awaitItem())
            fixture.settleFetch(0, FetcherResult.Success("v1"))

            assertEquals("v1", assertIs<StoreResult.Data<String>>(awaitItem()).value)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(1, fixture.fetches)
    }

    @Test
    fun statusThrowsAfterLaterRefreshFailed_streamStaysOpen() = runTest {
        val fixture = Fixture(this)

        fixture.engine.stream(Freshness.MustBeFresh).test {
            assertIs<StoreResult.Loading>(awaitItem())
            fixture.settleFetch(0, FetcherResult.Success("v1"))
            assertEquals("v1", assertIs<StoreResult.Data<String>>(awaitItem()).value)
            fixture.engine.invalidate()
            runCurrent()
            fixture.settleFetch(1, FetcherResult.Error(IllegalStateException("offline")))
            while (awaitItem() !is StoreResult.Error) Unit

            fixture.bookkeeper.failure = IllegalStateException("status failed")
            fixture.sourceOfTruth.write(KEY, "external")
            runCurrent()
            assertIs<StoreError.Persistence>(awaitStoreError())
            fixture.bookkeeper.failure = null
            advanceTimeBy(RETRY_DELAY_MILLIS)
            fixture.settleFetch(2, FetcherResult.Success("v3"))

            var item = awaitItem()
            while (item !is StoreResult.Data) item = awaitItem()
            assertEquals("v3", item.value)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** Gives the key a local value through a first fetch, so the next fetch has index 1. */
    private suspend fun TestScope.seedValue(fixture: Fixture) {
        val seed = backgroundScope.launch { fixture.engine.get(Freshness.CachedOrFetch) }
        runCurrent()
        fixture.settleFetch(0, FetcherResult.Success("v1"))
        seed.join()
    }

    /** Makes the stream report a status failure while its first fetch is still running. */
    private suspend fun ReceiveTurbine<StoreResult<String>>.interruptWhileFirstFetchRuns(
        fixture: Fixture,
    ) {
        fixture.initialDelivery.awaitEntered()
        fixture.bookkeeper.failure = IllegalStateException("status failed")
        fixture.initialDelivery.release()
        assertIs<StoreError.Persistence>(awaitStoreError())
        fixture.bookkeeper.failure = null
    }

    private suspend fun ReceiveTurbine<StoreResult<String>>.awaitErrorsUntilCompletion(): List<StoreError> {
        val errors = mutableListOf<StoreError>()
        while (true) {
            when (val event = awaitEvent()) {
                is Event.Item -> (event.value as? StoreResult.Error)?.let { errors += it.error }
                is Event.Complete -> return errors
                is Event.Error -> throw event.throwable
            }
        }
    }

    private suspend fun ReceiveTurbine<StoreResult<String>>.awaitStoreError(): StoreError =
        assertIs<StoreResult.Error>(awaitItem()).error

    private companion object {
        val KEY = TestKey("must-be-fresh")
        const val RETRY_DELAY_MILLIS = READER_RETRY_DELAY_MILLIS + 1
    }

    private class Fixture(
        scope: TestScope,
        overlay: Overlay<TestKey, String>? = null,
    ) {
        private val results = List(3) { CompletableDeferred<FetcherResult<String>>() }
        var fetches = 0
            private set
        val bookkeeper = ThrowingStatusBookkeeper()
        val sourceOfTruth = InMemorySourceOfTruth<TestKey, String>()
        val initialDelivery = Gate()
        var outcomeDelivery = Gate()
        val engine =
            KeyEngine(
                key = KEY,
                keyId = KeyId.from(KEY),
                fetcher = ResultFetcher { results[fetches++].await() },
                sot = sourceOfTruth,
                bookkeeper = bookkeeper,
                validator = DefaultFreshnessValidator,
                wallClock = FakeWallClock(now = 0L),
                engineScope = scope.backgroundScope,
                overlay = overlay,
                beforeInitialDeliveryTestGate = initialDelivery::pass,
                beforeTicketOutcomeDeliveryTestGate = { outcomeDelivery.pass() },
            )

        /** Fails the fetch without waiting for the engine to settle it. */
        fun failFetch(index: Int) {
            results[index].complete(FetcherResult.Error(IllegalStateException("offline")))
        }

        /** Returns after the engine settled the fetch, so the caller controls what happens next. */
        suspend fun settleFetch(
            index: Int,
            result: FetcherResult<String>,
        ) {
            val ticket = assertIs<FetchSlot.InFlight>(engine.state.value.fetch).ticket
            results[index].complete(result)
            ticket.outcome.join()
        }
    }

    /** Holds the first caller of [pass] after [arm]. */
    private class Gate {
        private var armed = false
        private val entered = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()

        fun arm() {
            armed = true
        }

        suspend fun pass() {
            if (!armed) return
            armed = false
            entered.complete(Unit)
            released.await()
        }

        suspend fun awaitEntered() = entered.await()

        fun release() {
            released.complete(Unit)
        }
    }

    private class ThrowingStatusBookkeeper(
        private val delegate: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by delegate {
        var failure: Throwable? = null
        val recordFailureGate = Gate()
        var beforeStatus: suspend () -> Unit = {}

        override suspend fun status(key: StoreKey): KeyStatus? {
            beforeStatus()
            failure?.let { throw it }
            return delegate.status(key)
        }

        override suspend fun recordFailure(
            key: StoreKey,
            atEpochMillis: Long,
        ) {
            recordFailureGate.pass()
            delegate.recordFailure(key, atEpochMillis)
        }
    }

    private object CreateOverlay : Overlay<TestKey, String> {
        override fun apply(
            key: TestKey,
            base: String?,
        ): String = base ?: "create"

        override val changes: Flow<StoreKey> = emptyFlow()
    }
}
