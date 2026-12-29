@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest as coroutineRunTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class InvalidationDuringFetchGapsTest {
    @Test
    fun mustBeFreshGetAfterAnInvalidation_doesNotReturnTheOlderAnswer() = runTest {
        var calls = 0
        val secondStarted = CompletableDeferred<Unit>()
        val secondAnswers = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val store = store<TestKey, String> {
            fetcherOfResult {
                when (++calls) {
                    1 -> FetcherResult.Success("v1")
                    2 -> {
                        secondStarted.complete(Unit)
                        secondAnswers.await()
                        FetcherResult.Success("v2")
                    }

                    else -> FetcherResult.Success("v3")
                }
            }
        }

        try {
            assertEquals("v1", store.get(key))
            val first = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
            awaitFromDefault { secondStarted.await() }
            store.invalidate(key)
            val second = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
            testScheduler.runCurrent()
            secondAnswers.complete(Unit)
            assertEquals("v2", awaitFromDefault { first.await() })
            assertEquals("v3", awaitFromDefault { second.await() })
            assertEquals(3, calls)
        } finally {
            secondAnswers.complete(Unit)
            store.closeAndSettleForTest()
        }
    }

    @Test
    fun invalidationDuringAFetchThatAnswersDeleted_isNotLost() = runTest {
        var calls = 0
        val secondStarted = CompletableDeferred<Unit>()
        val secondAnswers = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val store = store<TestKey, String> {
            fetcherOfResult {
                when (++calls) {
                    1 -> FetcherResult.Success("v1")
                    2 -> {
                        secondStarted.complete(Unit)
                        secondAnswers.await()
                        FetcherResult.Deleted
                    }

                    else -> FetcherResult.Success("v3")
                }
            }
        }

        try {
            assertEquals("v1", store.get(key))
            val shown = MutableStateFlow<String?>(null)
            val reachedV3 = CompletableDeferred<String>()
            val reader =
                backgroundScope.launch(Dispatchers.Default) {
                    store.stream(key).collect { result ->
                        if (result is StoreResult.Data) {
                            shown.value = result.value
                            if (result.value == "v3") reachedV3.complete(result.value)
                        }
                    }
                }
            try {
                awaitFromDefault { shown.first { it != null } }
                store.invalidate(key)
                awaitFromDefault { secondStarted.await() }
                store.invalidate(key)
                secondAnswers.complete(Unit)
                assertEquals(
                    "v3",
                    awaitFromDefault { withTimeout(3_000) { reachedV3.await() } },
                )
                assertEquals(3, calls)
            } finally {
                reader.cancel()
            }
        } finally {
            secondAnswers.complete(Unit)
            store.closeAndSettleForTest()
        }
    }

    @Test
    fun mustBeFreshGetWithInvalidated304_doesNotLoopForever() = runTest {
        var calls = 0
        val secondStarted = CompletableDeferred<Unit>()
        val secondAnswers = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val store = store<TestKey, String> {
            fetcherOfResult {
                when (++calls) {
                    1 -> FetcherResult.Success("v1", etag = "e1")
                    2 -> {
                        secondStarted.complete(Unit)
                        secondAnswers.await()
                        FetcherResult.NotModified("e1")
                    }

                    else -> FetcherResult.NotModified("e1")
                }
            }
        }

        try {
            assertEquals("v1", store.get(key))
            val read = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
            awaitFromDefault { secondStarted.await() }
            store.invalidate(key)
            secondAnswers.complete(Unit)
            assertEquals("v1", awaitFromDefault { read.await() })
            assertEquals(2, calls)
        } finally {
            secondAnswers.complete(Unit)
            store.closeAndSettleForTest()
        }
    }

    @Test
    fun mustBeFreshGetJoinedToInvalidated304_rejectsThatAnswerOnce() = runTest {
        var calls = 0
        val secondStarted = CompletableDeferred<Unit>()
        val secondAnswers = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val store = store<TestKey, String> {
            fetcherOfResult {
                when (++calls) {
                    1 -> FetcherResult.Success("v1", etag = "e1")
                    2 -> {
                        secondStarted.complete(Unit)
                        secondAnswers.await()
                        FetcherResult.NotModified("e1")
                    }

                    else -> FetcherResult.NotModified("e1")
                }
            }
        }

        try {
            assertEquals("v1", store.get(key))
            val first = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
            awaitFromDefault { secondStarted.await() }
            store.invalidate(key)
            val second = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
            testScheduler.runCurrent()
            secondAnswers.complete(Unit)
            assertEquals("v1", awaitFromDefault { first.await() })
            assertEquals("v1", awaitFromDefault { second.await() })
            assertEquals(3, calls)
        } finally {
            secondAnswers.complete(Unit)
            store.closeAndSettleForTest()
        }
    }

    @Test
    fun mustBeFreshGetAfterInvalidation_doesNotThrowWhenJoinedDeletedFetchWasInvalidated() =
        runTest {
            var calls = 0
            val secondStarted = CompletableDeferred<Unit>()
            val secondAnswers = CompletableDeferred<Unit>()
            val key = TestKey("1")
            val store = store<TestKey, String> {
                fetcherOfResult {
                    when (++calls) {
                        1 -> FetcherResult.Success("v1")
                        2 -> {
                            secondStarted.complete(Unit)
                            secondAnswers.await()
                            FetcherResult.Deleted
                        }

                        else -> FetcherResult.Success("v3")
                    }
                }
            }

            try {
                assertEquals("v1", store.get(key))
                val refreshing = backgroundScope.async { runCatching { store.get(key, Freshness.MustBeFresh) } }
                awaitFromDefault { secondStarted.await() }
                store.invalidate(key) // server recreated the item
                val read = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
                testScheduler.runCurrent()
                secondAnswers.complete(Unit)
                awaitFromDefault { refreshing.await() }
                assertEquals("v3", awaitFromDefault { read.await() })
                assertEquals(3, calls)
            } finally {
                secondAnswers.complete(Unit)
                store.closeAndSettleForTest()
            }
        }

    @Test
    fun fetcherInvalidatingOwnKeyDuring304_doesNotFetchForever() = runTest {
        var calls = 0
        val key = TestKey("1")
        lateinit var store: Store<TestKey, String>
        store = store<TestKey, String> {
            fetcherOfResult {
                when (++calls) {
                    1 -> FetcherResult.Success("v1", etag = "e1")

                    else -> {
                        store.invalidate(key)
                        FetcherResult.NotModified("e1")
                    }
                }
            }
        }

        try {
            assertEquals("v1", store.get(key))
            val read = backgroundScope.async { store.get(key, Freshness.MustBeFresh) }
            assertEquals(
                "v1",
                awaitFromDefault { withTimeout(3_000) { read.await() } },
            )
            assertEquals(2, calls)
        } finally {
            store.closeAndSettleForTest()
        }
    }

    @Test
    fun fetcherInvalidatingOwnKey_streamDoesNotRefetchForever() = runTest {
        var calls = 0
        val key = TestKey("1")
        lateinit var store: Store<TestKey, String>
        store = store {
            fetcherOfResult {
                calls++
                store.invalidate(key)
                FetcherResult.Success("v1")
            }
        }

        try {
            val received = CompletableDeferred<StoreResult.Data<String>>()
            val collector =
                backgroundScope.launch(Dispatchers.Default) {
                    store.stream(key).collect { result ->
                        if (result is StoreResult.Data<String> && result.value == "v1" && !received.isCompleted) {
                            received.complete(result)
                        }
                    }
                }
            awaitFromDefault { withTimeout(3_000) { received.await() } }
            awaitFromDefault { kotlinx.coroutines.delay(200) }
            collector.cancel()
            assertEquals(1, calls)
        } finally {
            store.closeAndSettleForTest()
        }
    }

    private suspend fun <T> awaitFromDefault(block: suspend () -> T): T =
        withContext(Dispatchers.Default) {
            block()
        }
}

// Preserve the real-time Default-dispatch hop (never virtual time) and let the suite-level
// runTest bound own cancellation.
private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
