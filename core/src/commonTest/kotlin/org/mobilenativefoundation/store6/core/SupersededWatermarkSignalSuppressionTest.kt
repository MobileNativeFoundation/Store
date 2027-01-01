package org.mobilenativefoundation.store6.core

import app.cash.turbine.test
import app.cash.turbine.withTurbineTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest as coroutineRunTest
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyEvents
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class)
class SupersededWatermarkSignalSuppressionTest {
    @Test
    fun invalidateAll_withWatermarkSupersededByLaterCommit_emitsNoInvalidatedSignalForThatKey() = runTest {
        val sweepEntered = CompletableDeferred<StoreKey>()
        val releaseSweep = CompletableDeferred<Unit>()
        val durableBookkeeper = InMemoryBookkeeper()
        var watermarkAdvanced = false
        var gateSweep = true
        val bookkeeper = object : Bookkeeper by durableBookkeeper {
            override suspend fun advanceGlobalStaleWatermark() {
                durableBookkeeper.advanceGlobalStaleWatermark()
                watermarkAdvanced = true
            }

            override suspend fun status(key: StoreKey): KeyStatus? {
                if (watermarkAdvanced && gateSweep) {
                    gateSweep = false
                    sweepEntered.complete(key)
                    releaseSweep.await()
                }
                return durableBookkeeper.status(key)
            }
        }
        val telemetry = RecordingTelemetry()
        val calls = mutableMapOf<String, Int>()
        val store = store<TestKey, String> {
            fetcherOfResult { key ->
                val id = key.canonicalId()
                val call = calls.getOrElse(id) { 0 } + 1
                calls[id] = call
                FetcherResult.Success("$id-v$call", etag = "e$call")
            }
            bookkeeper(bookkeeper)
            telemetry(telemetry)
        }
        val runtime = assertNotNull(store.runtime())
        val keys = listOf(TestKey("1"), TestKey("2"))

        runtime.keyEvents.test {
            keys.forEach { key ->
                assertEquals("${key.canonicalId()}-v1", store.get(key))
                assertIs<KeyEvents.Written>(awaitItem())
            }

            val invalidation = backgroundScope.async { store.invalidateAll() }
            testScheduler.runCurrent()
            // The resident sweep is parked on its first status read, after the watermark and its
            // freshness version advanced. The other key has not been swept yet.
            val sweptFirst = awaitFromDefault { sweepEntered.await() }
            val sweptLater = keys.single { it.canonicalId() != sweptFirst.canonicalId() }
            assertEquals(
                "${sweptLater.canonicalId()}-v2",
                awaitFromDefault { store.get(sweptLater, Freshness.MustBeFresh) },
            )
            assertSame(sweptLater, assertIs<KeyEvents.Written>(awaitItem()).key)
            releaseSweep.complete(Unit)
            awaitFromDefault { invalidation.await() }

            // The commit that began after the watermark superseded it: the resident sweep skips
            // that key, so only the key whose value predates the watermark is signaled.
            assertEquals(
                sweptFirst.canonicalId(),
                assertIs<KeyEvents.Invalidated>(awaitItem()).key.canonicalId(),
            )
            expectNoEvents()

            // Positive control: a covered resident still signals on a real invalidation.
            store.invalidate(sweptLater)
            assertSame(sweptLater, assertIs<KeyEvents.Invalidated>(awaitItem()).key)
            cancelAndIgnoreRemainingEvents()
        }
        store.close()
        assertEquals(
            listOf(
                "start",
                "success",
                "serve:FETCHER",
                "start",
                "success",
                "serve:FETCHER",
                "start",
                "success",
                "serve:FETCHER",
                "invalidated",
                "invalidated",
            ),
            telemetry.events,
        )
    }

    @Test
    fun invalidateAll_withWatermarkDuringSuccessBookkeeping_emitsInvalidatedSignal() = runTest {
        val successEntered = CompletableDeferred<Unit>()
        val releaseSuccess = CompletableDeferred<Unit>()
        val durableBookkeeper = RecordingBookkeeper()
        val telemetry = RecordingTelemetry()
        var calls = 0
        val store = store<TestKey, String> {
            fetcherOfResult { FetcherResult.Success("v${++calls}", etag = "e$calls") }
            bookkeeper(durableBookkeeper)
            telemetry(telemetry)
        }
        val runtime = assertNotNull(store.runtime())
        val key = TestKey("1")

        runtime.keyEvents.test {
            assertEquals("v1", store.get(key))
            assertIs<KeyEvents.Written>(awaitItem())
            durableBookkeeper.successEntered = successEntered
            durableBookkeeper.releaseSuccess = releaseSuccess

            val gatedSuccess = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
            testScheduler.runCurrent()
            awaitFromDefault { successEntered.await() }
            val invalidation = backgroundScope.async { store.invalidateAll() }
            testScheduler.runCurrent()
            assertTrue(
                durableBookkeeper.log.contains("advanceGlobalStaleWatermark"),
                "watermark must advance before resident status is rechecked",
            )
            durableBookkeeper.successEntered = null
            durableBookkeeper.releaseSuccess = null
            releaseSuccess.complete(Unit)
            awaitFromDefault { gatedSuccess.await() }
            awaitFromDefault { invalidation.await() }

            // The gated value was written before the watermark advanced, so its later success
            // sequence does not supersede the watermark. The commit's Written signal and the
            // sweep's Invalidated signal are emitted by different coroutines in either order.
            val signals = listOf(awaitItem(), awaitItem())
            assertEquals(1, signals.count { it is KeyEvents.Written })
            assertEquals(1, signals.count { it is KeyEvents.Invalidated })
            cancelAndIgnoreRemainingEvents()
        }
        store.close()
        assertTrue("invalidated" in telemetry.events)
    }

    private class RecordingTelemetry : StoreTelemetry {
        // The fetch and the invalidation sweep report from different threads, so appends are atomic.
        private val recorded = MutableStateFlow(emptyList<String>())
        val events: List<String> get() = recorded.value

        override fun onFetchStarted(key: StoreKey) {
            record("start")
        }

        override fun onFetchSucceeded(
            key: StoreKey,
            duration: Duration,
        ) {
            record("success")
        }

        override fun onFetchFailed(
            key: StoreKey,
            error: StoreError,
            duration: Duration,
        ) {
            record("failure")
        }

        override fun onServe(
            key: StoreKey,
            origin: Origin,
        ) {
            record("serve:$origin")
        }

        override fun onInvalidated(key: StoreKey) {
            record("invalidated")
        }

        override fun onCleared(key: StoreKey) {
            record("cleared")
        }

        private fun record(event: String) {
            recorded.update { it + event }
        }
    }

    // Preserve the real-time Default-dispatch hop (never virtual time) and let the suite-level
    // runTest bound own cancellation.
    private suspend fun <T> awaitFromDefault(block: suspend () -> T): T =
        withContext(Dispatchers.Default) {
            block()
        }
}

// Turbine's 3s default would nest inside the 25s shadow. Raising the Turbine deadline above
// the shadow makes runTest the only effective timeout.
private val TEST_TIMEOUT = 25.seconds
private val TURBINE_DEADLINE = 30.seconds // strictly > TEST_TIMEOUT: the shadow must fire first

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = TEST_TIMEOUT) {
        val scope = this
        withTurbineTimeout(TURBINE_DEADLINE) { scope.testBody() }
    }
