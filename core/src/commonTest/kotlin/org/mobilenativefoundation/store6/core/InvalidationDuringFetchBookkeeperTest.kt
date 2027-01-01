@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.core

import app.cash.turbine.test
import app.cash.turbine.withTurbineTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

open class InvalidationDuringFetchBookkeeperTest : SourceOfTruthSubstitutionTest() {
    // An invalidation while a fetch is in flight is not cleared by that fetch's success.
    @Test
    fun invalidateDuringInFlightFetch_isNotClearedByFetchSuccess() = runTest {
        var calls = 0
        val refetchStarted = CompletableDeferred<Unit>()
        val refetchGate = CompletableDeferred<Unit>()
        val followUpGate = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val bookkeeper = InMemoryBookkeeper()
        val store = testStoreWith<TestKey, String>(bookkeeper = bookkeeper) {
            fetcher {
                when (++calls) {
                    1 -> "v1"
                    2 -> {
                        refetchStarted.complete(Unit)
                        refetchGate.await()
                        "v2"
                    }
                    3 -> {
                        followUpGate.await()
                        "v3"
                    }
                    else -> error("unexpected fetch call $calls")
                }
            }
        }

        try {
            val seedReader =
                store.awaitLocalOnlyMissingReaderBarrier(key, backgroundScope)
            assertEquals(0, calls)
            awaitCurrentReaderFirstDelivery(key)

            store.stream(key).test {
                assertIs<StoreResult.Loading>(awaitItem())
                val initial = assertIs<StoreResult.Data<String>>(awaitItem())
                assertEquals("v1", initial.value)
                assertFalse(initial.isStale)
                assertFalse(initial.refreshing)
                seedReader.cancel()

                store.invalidate(key)
                refetchStarted.awaitFromDefault()
                store.invalidate(key)
                store.invalidate(key)
                refetchGate.complete(Unit)

                var item = awaitItem()
                while (item !is StoreResult.Data<String> || item.value != "v3") {
                    if (item is StoreResult.Data<String> && item.value == "v2") {
                        assertTrue(item.isStale)
                        assertEquals(true, bookkeeper.status(key)?.durablyStale)
                        followUpGate.complete(Unit)
                    }
                    item = awaitItem()
                }
                val fresh = assertIs<StoreResult.Data<String>>(item)
                assertEquals("v3", fresh.value)
                assertFalse(fresh.isStale)
                assertFalse(fresh.refreshing)
                awaitUntil { bookkeeper.status(key)?.durablyStale == false }
                assertEquals(3, calls)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            refetchGate.complete(Unit)
            followUpGate.complete(Unit)
            store.closeAndSettleForTest()
        }
    }

    // An invalidation during a conditional revalidation is not cleared by its 304.
    @Test
    fun invalidateDuringConditionalRevalidation_isNotClearedByRevalidated() = runTest {
        var calls = 0
        val revalidationStarted = CompletableDeferred<Unit>()
        val revalidationGate = CompletableDeferred<Unit>()
        val followUpStarted = CompletableDeferred<Unit>()
        val followUpGate = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val bookkeeper = InMemoryBookkeeper()
        val store = testStoreWith<TestKey, String>(bookkeeper = bookkeeper) {
            fetcherOfResult {
                when (++calls) {
                    1 -> FetcherResult.Success("v1", etag = "e1")
                    2 -> {
                        revalidationStarted.complete(Unit)
                        revalidationGate.await()
                        FetcherResult.NotModified("e1")
                    }
                    3 -> {
                        followUpStarted.complete(Unit)
                        followUpGate.await()
                        FetcherResult.Success("v2", etag = "e2")
                    }
                    else -> error("unexpected fetch call $calls")
                }
            }
        }

        try {
            store.stream(key).test {
                assertIs<StoreResult.Loading>(awaitItem())
                assertEquals("v1", assertIs<StoreResult.Data<String>>(awaitItem()).value)

                store.invalidate(key)
                revalidationStarted.awaitFromDefault()
                store.invalidate(key)
                revalidationGate.complete(Unit)

                followUpStarted.awaitFromDefault()
                assertEquals(true, bookkeeper.status(key)?.durablyStale)
                followUpGate.complete(Unit)

                var item = awaitItem()
                while (item !is StoreResult.Data<String> || item.value != "v2") {
                    item = awaitItem()
                }
                val fresh = assertIs<StoreResult.Data<String>>(item)
                assertEquals("v2", fresh.value)
                assertFalse(fresh.isStale)
                assertFalse(fresh.refreshing)
                awaitUntil { bookkeeper.status(key)?.durablyStale == false }
                assertEquals(3, calls)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            revalidationGate.complete(Unit)
            followUpGate.complete(Unit)
            store.closeAndSettleForTest()
        }
    }
}

private val TEST_TIMEOUT = 25.seconds
private val TURBINE_DEADLINE = 30.seconds // strictly > TEST_TIMEOUT: the shadow must fire first

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = TEST_TIMEOUT) {
        val scope = this
        withTurbineTimeout(TURBINE_DEADLINE) { scope.testBody() }
    }

private suspend fun <K : StoreKey> Store<K, String>.awaitLocalOnlyMissingReaderBarrier(
    key: K,
    scope: kotlinx.coroutines.CoroutineScope,
): ReceiveChannel<StoreResult<String>> {
    val collector = stream(key, Freshness.LocalOnly).produceIn(scope)
    val missing = assertIs<StoreResult.Error>(collector.receive())
    assertIs<StoreError.Missing>(missing.error)
    assertFalse(missing.servedStale)
    return collector
}

private suspend fun <T> CompletableDeferred<T>.awaitFromDefault(): T =
    withContext(Dispatchers.Default) {
        await()
    }
