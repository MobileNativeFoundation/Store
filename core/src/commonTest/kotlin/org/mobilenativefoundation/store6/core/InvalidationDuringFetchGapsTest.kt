@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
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

    @Test
    fun fetcherInvalidatingOwnNamespace_streamFetchesOnce() =
        streamFetchesOnce { store, key -> store.invalidateNamespace(key.namespace) }

    @Test
    fun fetcherInvalidatingEveryKey_streamFetchesOnce() =
        streamFetchesOnce { store, _ -> store.invalidateAll() }

    @Test
    fun fetcherInvalidatingOwnNamespaceAndEveryKey_streamFetchesOnce() =
        streamFetchesOnce { store, key ->
            store.invalidateNamespace(key.namespace)
            store.invalidateAll()
            store.invalidate(key)
        }

    @Test
    fun fetcherInvalidatingOwnNamespaceDuring304_streamFetchesTwice() = runTest {
        var calls = 0
        val key = TestKey("1")
        lateinit var store: Store<TestKey, String>
        store = store<TestKey, String> {
            fetcherOfResult {
                if (++calls == 1) {
                    FetcherResult.Success("v1", etag = "e1")
                } else {
                    store.invalidateNamespace(key.namespace)
                    FetcherResult.NotModified("e1")
                }
            }
        }

        try {
            val received = CompletableDeferred<Unit>()
            val collector =
                backgroundScope.launch(Dispatchers.Default) {
                    store.stream(key).collect { result ->
                        if (result is StoreResult.Data<String>) received.complete(Unit)
                    }
                }
            awaitFromDefault { withTimeout(3_000) { received.await() } }
            store.invalidate(key)
            awaitFromDefault { kotlinx.coroutines.delay(300) }
            collector.cancel()
            assertEquals(2, calls)
        } finally {
            store.closeAndSettleForTest()
        }
    }

    @Test
    fun namespaceInvalidationBeforeTheFetchersOwn_fetchesAgain() =
        otherCallersInvalidationFetchesAgain { others, own ->
            others()
            own()
        }

    @Test
    fun namespaceInvalidationAfterTheFetchersOwn_fetchesAgain() =
        otherCallersInvalidationFetchesAgain { others, own ->
            own()
            others()
        }

    @Test
    fun namespaceInvalidationThatHasNotSignaledTheKey_fetchesAgain() = runTest {
        var calls = 0
        val started = CompletableDeferred<Unit>()
        val answers = CompletableDeferred<Unit>()
        val holdStatus = MutableStateFlow(false)
        val statusHeld = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val records = InMemoryBookkeeper()
        lateinit var store: Store<TestKey, String>
        store = store {
            fetcherOfResult {
                val call = ++calls
                if (call == 1) {
                    started.complete(Unit)
                    answers.await()
                    store.invalidateNamespace(key.namespace)
                }
                FetcherResult.Success("v$call")
            }
            bookkeeper(
                object : Bookkeeper by records {
                    override suspend fun status(key: StoreKey): KeyStatus? {
                        if (holdStatus.value) {
                            statusHeld.complete(Unit)
                            holdStatus.first { !it }
                        }
                        return records.status(key)
                    }
                },
            )
        }

        try {
            val first = backgroundScope.async { store.get(key) }
            awaitFromDefault { started.await() }
            // The other caller has changed the freshness versions, and is cancelled before it
            // signals the key.
            holdStatus.value = true
            val other =
                backgroundScope.launch(Dispatchers.Default) { store.invalidateNamespace(key.namespace) }
            awaitFromDefault { statusHeld.await() }
            other.cancelAndJoin()
            holdStatus.value = false
            answers.complete(Unit)
            awaitFromDefault { first.await() }
            assertEquals("v2", awaitFromDefault { store.get(key, Freshness.MaxAge(1.hours)) })
            assertEquals(2, calls)
        } finally {
            holdStatus.value = false
            answers.complete(Unit)
            store.closeAndSettleForTest()
        }
    }

    @Test
    fun fetcherInvalidatingAnotherStore_keepsAnInvalidationOfItsOwnStore() = runTest {
        var calls = 0
        val started = CompletableDeferred<Unit>()
        val answers = CompletableDeferred<Unit>()
        val key = TestKey("1")
        val other = store<TestKey, String> { fetcher { "other" } }
        val store = store<TestKey, String> {
            fetcherOfResult {
                val call = ++calls
                if (call == 1) {
                    started.complete(Unit)
                    answers.await()
                }
                other.invalidateAll()
                FetcherResult.Success("v$call")
            }
        }

        try {
            val first = backgroundScope.async { store.get(key) }
            awaitFromDefault { started.await() }
            store.invalidateAll()
            answers.complete(Unit)
            awaitFromDefault { first.await() }
            assertEquals("v2", awaitFromDefault { store.get(key, Freshness.MaxAge(1.hours)) })
            assertEquals(2, calls)
        } finally {
            answers.complete(Unit)
            store.closeAndSettleForTest()
            other.closeAndSettleForTest()
        }
    }

    private fun streamFetchesOnce(invalidate: suspend (Store<TestKey, String>, TestKey) -> Unit) = runTest {
        var calls = 0
        val key = TestKey("1")
        lateinit var store: Store<TestKey, String>
        store = store {
            fetcherOfResult {
                calls++
                invalidate(store, key)
                FetcherResult.Success("v1")
            }
        }

        try {
            val received = CompletableDeferred<Unit>()
            val collector =
                backgroundScope.launch(Dispatchers.Default) {
                    store.stream(key).collect { result ->
                        if (result is StoreResult.Data<String>) received.complete(Unit)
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

    private fun otherCallersInvalidationFetchesAgain(
        order: suspend (others: suspend () -> Unit, own: suspend () -> Unit) -> Unit,
    ) = runTest {
        var calls = 0
        val started = CompletableDeferred<Unit>()
        val othersTurn = CompletableDeferred<Unit>()
        val othersDone = CompletableDeferred<Unit>()
        val key = TestKey("1")
        lateinit var store: Store<TestKey, String>
        store = store {
            fetcherOfResult {
                val call = ++calls
                if (call == 1) {
                    started.complete(Unit)
                    order(
                        {
                            othersTurn.complete(Unit)
                            othersDone.await()
                        },
                        { store.invalidateNamespace(key.namespace) },
                    )
                }
                FetcherResult.Success("v$call")
            }
        }

        try {
            val first = backgroundScope.async { store.get(key) }
            awaitFromDefault { started.await() }
            awaitFromDefault { othersTurn.await() }
            store.invalidateNamespace(key.namespace)
            othersDone.complete(Unit)
            awaitFromDefault { first.await() }
            assertEquals("v2", awaitFromDefault { store.get(key, Freshness.MaxAge(1.hours)) })
            assertEquals(2, calls)
        } finally {
            othersDone.complete(Unit)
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
