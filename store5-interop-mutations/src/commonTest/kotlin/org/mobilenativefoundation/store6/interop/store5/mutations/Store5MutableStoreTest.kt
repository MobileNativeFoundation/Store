@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    org.mobilenativefoundation.store.core5.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.interop.store5.mutations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.mobilenativefoundation.store.store5.Clear
import org.mobilenativefoundation.store.store5.MutableStore
import org.mobilenativefoundation.store.store5.StoreReadRequest
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store.store5.StoreWriteRequest
import org.mobilenativefoundation.store.store5.StoreWriteResponse
import org.mobilenativefoundation.store.store5.impl.OnStoreWriteCompletion
import org.mobilenativefoundation.store6.mutations.MutationAbsentAck
import org.mobilenativefoundation.store6.mutations.MutationParked
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationRejectedException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Sends Store 5 writes to a Store 6 store, and to a real Store 5 store for comparison. */
class Store5MutableStoreTest {
    private suspend fun MutableStore<Int, String>.write(
        id: Int,
        value: String,
        onCompletions: List<OnStoreWriteCompletion>? = null,
    ): StoreWriteResponse = write<Unit>(StoreWriteRequest.of(id, value, onCompletions))

    private fun StoreWriteResponse.describe(): String =
        when (this) {
            is StoreWriteResponse.Success.Untyped -> "success $value"
            is StoreWriteResponse.Success.Typed<*> -> "success $value"
            is StoreWriteResponse.Error.Exception -> "error ${error.message}"
            is StoreWriteResponse.Error.Message -> "error $message"
        }

    /** The values that a read shows in one second. */
    private suspend fun TestScope.shown(
        store: MutableStore<Int, String>,
        request: StoreReadRequest<Int>,
    ): List<String> {
        val values = mutableListOf<String>()
        val collection =
            launch {
                store.stream<Unit>(request).collect { if (it is StoreReadResponse.Data) values += it.value }
            }
        advanceTimeBy(1_000)
        collection.cancel()
        return values.distinct()
    }

    /** Runs [scenario] on the view and on Store 5, which must behave the same. */
    private fun onBoth(scenario: suspend TestScope.(MutableStore<Int, String>, Backend) -> Unit) =
        runTest {
            Backend().let { scenario(view(this, it), it) }
            Backend().let { scenario(store5(this, it), it) }
        }

    @Test
    fun acceptedWriteIsSavedAndReturned() =
        onBoth { store, backend ->
            assertEquals("success a", store.write(1, "a").describe())

            assertEquals("a", backend.rows.value[1])
            assertEquals("a", backend.server[1])
            assertEquals(listOf("a"), shown(store, StoreReadRequest.cached(1, refresh = false)))
        }

    @Test
    fun failedWriteIsShownAndSentByTheNextRead() =
        onBoth { store, backend ->
            backend.server[1] = "old"
            store.write(1, "a")
            backend.failure = { IllegalArgumentException("down") }

            assertEquals("error down", store.write(1, "b").describe())
            assertEquals(listOf("b"), shown(store, StoreReadRequest.localOnly(1)))
            assertEquals("a", backend.server[1])

            backend.failure = { null }
            assertEquals(listOf("b"), shown(store, StoreReadRequest.cached(1, refresh = false)))
            assertEquals("b", backend.server[1])
        }

    @Test
    fun openStreamShowsAWriteBeforeTheServerAnswers() =
        onBoth { store, backend ->
            backend.server[1] = "old"
            val values = mutableListOf<String>()
            val collection =
                launch {
                    store.stream<Unit>(StoreReadRequest.cached(1, refresh = false)).collect {
                        if (it is StoreReadResponse.Data) values += it.value
                    }
                }
            advanceTimeBy(100)
            backend.gate = CompletableDeferred()
            val write = async { store.write(1, "new") }
            advanceTimeBy(100)

            assertTrue(write.isActive)
            assertEquals("new", values.last())

            backend.gate?.complete(Unit)
            assertEquals("success new", write.await().describe())
            advanceTimeBy(100)
            assertEquals(listOf("old", "new"), values.distinct())
            collection.cancel()
        }

    @Test
    fun writeStreamAnswersEachRequestInOrder() =
        onBoth { store, _ ->
            val requests =
                flowOf(
                    StoreWriteRequest.of<Int, String, Unit>(1, "a"),
                    StoreWriteRequest.of<Int, String, Unit>(2, "b"),
                    StoreWriteRequest.of<Int, String, Unit>(1, "c"),
                )

            val responses = store.stream<Unit>(requests).toList()

            assertEquals(listOf("success a", "success b", "success c"), responses.map { it.describe() })
        }

    @Test
    fun successCallbackRunsOnceWithTheResponse() =
        onBoth { store, backend ->
            val calls = mutableListOf<String>()
            val callbacks =
                listOf(OnStoreWriteCompletion({ calls += it.describe() }, { calls += it.describe() }))

            store.write(1, "a", callbacks)
            assertEquals(listOf("success a"), calls)

            backend.failure = { IllegalArgumentException("down") }
            store.write(1, "b", callbacks)
            assertEquals(listOf("success a"), calls)
        }

    @Test
    fun timeoutInTheServerCodeIsAFailure() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { withTimeout(5) { awaitCancellation() } }

            assertIs<StoreWriteResponse.Error.Exception>(store.write(1, "a"))
            assertEquals(listOf("1=a"), backend.posts)

            backend.failure = { null }
            assertEquals(listOf("a"), shown(store, StoreReadRequest.cached(1, refresh = false)))
            assertEquals("a", backend.server[1])
        }

    @Test
    fun timeoutOfAReadThatSendsDoesNotStopTheRead() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { withTimeout(5) { awaitCancellation() } }
            store.write(1, "a")

            assertEquals(listOf("a"), shown(store, StoreReadRequest.localOnly(1)))
        }

    @Test
    fun cancelledWriteStaysQueued() =
        onBoth { store, backend ->
            backend.gate = CompletableDeferred()

            var returned = false
            withTimeoutOrNull(50) {
                store.write(1, "a")
                returned = true
            }
            assertFalse(returned)
            backend.gate = null

            assertEquals(listOf("a"), shown(store, StoreReadRequest.cached(1, refresh = false)))
            assertEquals("a", backend.server[1])
        }

    @Test
    fun responseHasTheValueThatTheServerSaved() =
        runTest {
            val backend = Backend()
            backend.answer = { MutationPresentAck(it.uppercase(), null, null) }
            val store = view(this, backend)

            assertEquals("success A", store.write(1, "a").describe())
            assertEquals("A", backend.rows.value[1])
        }

    @Test
    fun responseHasTheSentValueIfTheServerDeletedTheRow() =
        runTest {
            val backend = Backend()
            backend.answer = { MutationAbsentAck(null) }

            assertEquals("success a", view(this, backend).write(1, "a").describe())
        }

    @Test
    fun refusedWriteIsAnErrorAndIsNotSentAgain() =
        runTest {
            val backend = Backend()
            val mutations = mutations(this, backend)
            val store = mutations.asStore5MutableStore(backend.replace, ::UserKey)
            store.write(1, "a")
            backend.failure = { MutationRejectedException("name is taken") }

            assertEquals("error name is taken", store.write(1, "b").describe())

            assertEquals(1, mutations.deadLetters().size)
            assertEquals(listOf("a"), shown(store, StoreReadRequest.localOnly(1)))
            backend.failure = { null }
            assertEquals("success c", store.write(2, "c").describe())
            assertEquals(listOf("1=a", "1=b", "2=c"), backend.posts)
        }

    /** The app removes the refused write as soon as it learns about it. */
    @Test
    fun refusedWriteThatTheAppDiscardsIsAnError() =
        runTest {
            val backend = Backend()
            val mutations = mutations(this, backend)
            val store = mutations.asStore5MutableStore(backend.replace, ::UserKey)
            backend.failure = { MutationRejectedException("name is taken") }
            backgroundScope.launch(Dispatchers.Unconfined) {
                mutations.events.collect { if (it is MutationParked) mutations.discardDeadLetter(it.mutationId) }
            }
            var succeeded = false
            val callbacks = listOf(OnStoreWriteCompletion({ succeeded = true }, {}))

            assertEquals("error name is taken", store.write(1, "a", callbacks).describe())

            assertFalse(succeeded)
            assertEquals(0, mutations.deadLetters().size)
        }

    /** Such a caller gets events only when it suspends. `Dispatchers.Main.immediate` behaves like this too. */
    @Test
    fun unconfinedCallerGetsTheSameResponses() =
        runTest {
            val backend = Backend()
            backend.latencyMillis = 0
            val store = view(this, backend, merge = { mine, theirs -> "$theirs+$mine" })
            val responses = mutableListOf<String>()

            launch(Dispatchers.Unconfined) {
                backend.failure = { IllegalArgumentException("down") }
                responses += store.write(1, "a").describe()
                responses += store.write(1, "b").describe()
                backend.failure = { null }
                responses += store.write(1, "c").describe()

                var conflicts = 1
                backend.server[1] = "theirs"
                backend.failure = { if (conflicts-- > 0) conflict() else null }
                responses += store.write(1, "d").describe()
                backend.failure = { MutationRejectedException("name is taken") }
                responses += store.write(1, "e").describe()
            }.join()

            assertEquals(
                listOf(
                    "error down",
                    "error An earlier write of this key failed: down",
                    "success c",
                    "success theirs+d",
                    "error name is taken",
                ),
                responses,
            )
            assertEquals(listOf("1=a", "1=a", "1=a", "1=b", "1=c", "1=d", "1=theirs+d", "1=e"), backend.posts)
        }

    @Test
    fun writeFromTheServerCodeIsQueued() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            val inner = mutableListOf<String>()
            backend.failure = { id ->
                if (id == 1) {
                    inner += store.write(2, "b").describe()
                    inner += store.write(1, "c").describe()
                    val values = store.stream<Unit>(StoreReadRequest.localOnly(1))
                    inner += values.first { it is StoreReadResponse.Data }.requireData()
                }
                null
            }

            assertEquals("success a", withTimeout(10_000) { store.write(1, "a") }.describe())

            assertEquals(
                listOf(
                    "error The write is queued behind another write that is not sent yet.",
                    "error The write is queued behind another write that is not sent yet.",
                    "c",
                ),
                inner,
            )
            backend.failure = { null }
            assertEquals("success d", store.write(2, "d").describe())
            assertEquals("d", backend.server[2])
        }

    @Test
    fun cancellationInTheServerCodeIsNotAResponse() =
        onBoth { store, backend ->
            backend.failure = { CancellationException("stopped") }

            assertFailsWith<CancellationException> { store.write(1, "a") }
        }

    @Test
    fun conflictThatRepeatsIsAnError() =
        runTest {
            val backend = Backend()
            val store = view(this, backend, merge = { mine, theirs -> "$theirs+$mine" })
            backend.server[1] = "theirs"
            var conflicts = 0L
            backend.failure = { conflict(conflicts++) }

            assertEquals("error The write conflicted with the value on the server.", store.write(1, "a").describe())
            assertEquals(5, backend.posts.size)
            assertEquals(
                "error An earlier write of this key failed: The write conflicted with the value on the server.",
                store.write(1, "b").describe(),
            )
            assertEquals(10, backend.posts.size)
        }

    @Test
    fun conflictThatTheServerWinsIsAnError() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            store.write(1, "a")
            backend.server[1] = "theirs"
            backend.failure = { conflict() }

            val response = store.write(1, "mine")

            assertEquals(
                "error The write conflicted with the value on the server, which won.",
                response.describe(),
            )
            assertEquals(listOf("theirs"), shown(store, StoreReadRequest.localOnly(1)))
        }

    @Test
    fun conflictThatAMergeResolvesIsASuccess() =
        runTest {
            val backend = Backend()
            val store = view(this, backend, merge = { mine, theirs -> "$theirs+$mine" })
            store.write(1, "a")
            backend.server[1] = "theirs"
            var conflicts = 1
            backend.failure = { if (conflicts-- > 0) conflict() else null }

            assertEquals("success theirs+mine", store.write(1, "mine").describe())
            assertEquals("theirs+mine", backend.server[1])
        }

    @Test
    fun acceptedWriteThatCannotBeSavedIsAnErrorAndIsSavedLater() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.beforeSave = { throw IllegalStateException("disk full") }

            assertIs<StoreWriteResponse.Error.Exception>(store.write(1, "a"))
            assertEquals("a", backend.server[1])
            assertEquals(null, backend.rows.value[1])

            backend.beforeSave = {}
            shown(store, StoreReadRequest.localOnly(1))
            assertEquals("a", backend.rows.value[1])
            assertEquals(listOf("1=a"), backend.posts)
        }

    @Test
    fun blockedWriteFirstSendsTheOtherQueuedWrites() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { IllegalArgumentException("down") }
            store.write(1, "a")
            backend.failure = { null }

            assertEquals("success b", store.write(2, "b").describe())

            assertEquals(mapOf(1 to "a", 2 to "b"), backend.server)
        }

    @Test
    fun writeBlockedByAnotherKeyIsAnError() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { key -> if (key == 1) IllegalArgumentException("down") else null }
            store.write(1, "a")

            assertEquals(
                "error The write is queued behind another write that is not sent yet.",
                store.write(2, "b").describe(),
            )

            assertEquals(listOf("b"), shown(store, StoreReadRequest.localOnly(2)))
            backend.failure = { null }
            assertEquals("success c", store.write(2, "c").describe())
            assertEquals(mapOf(1 to "a", 2 to "c"), backend.server)
        }

    @Test
    fun writeOfARedirectedKeyIsBlockedOnlyByOtherKeys() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.answer = { MutationPresentAck(it, null, UserKey(101)) }
            assertEquals("success a", store.write(1, "a").describe())
            backend.answer = { MutationPresentAck(it, null, null) }

            backend.failure = { IllegalArgumentException("down") }
            assertEquals("error down", store.write(1, "b").describe())
            backend.failure = { null }
            assertEquals("success c", store.write(1, "c").describe())
            assertEquals("c", backend.server[101])

            backend.failure = { key -> if (key == 2) IllegalArgumentException("down") else null }
            store.write(2, "d")
            assertEquals(
                "error The write is queued behind another write that is not sent yet.",
                store.write(1, "e").describe(),
            )
        }

    /** Writes of several keys at random times, partly while other code drains the store as a worker does. */
    @Test
    fun overlappingWritesOfOtherKeysAreEachSentOnceAndSucceed() =
        runTest {
            val random = Random(SEED)
            repeat(10) { round ->
                val backend = Backend()
                backend.latencyMillis = random.nextLong(6)
                backend.retireMillis = random.nextLong(6)
                val mutations = mutations(this, backend)
                val store = mutations.asStore5MutableStore(backend.replace, ::UserKey)
                val worker =
                    launch {
                        while (round % 2 == 0) {
                            delay(random.nextLong(1, 10))
                            mutations.drain()
                        }
                    }

                val responses =
                    (1..4)
                        .map { id ->
                            async {
                                delay(random.nextLong(10))
                                store.write(id, "a")
                            }
                        }.awaitAll()
                worker.cancel()
                mutations.close()

                assertEquals(List(4) { "success a" }, responses.map { it.describe() }, "round $round")
                assertEquals(listOf("1=a", "2=a", "3=a", "4=a"), backend.posts.sorted(), "round $round")
            }
        }

    @Test
    fun writeWaitsWhileOtherCodeStillHoldsTheNamespaceAfterItsWrite() =
        runTest {
            val backend = Backend()
            backend.retireMillis = 11
            val mutations = mutations(this, backend)
            val store = mutations.asStore5MutableStore(backend.replace, ::UserKey)

            // This write ends at 21 ms, 11 of them for the retirement.
            launch { store.write(2, "a") }
            // Other code sends the same key from 11 to 21 ms.
            launch {
                delay(11)
                mutations.mutate(UserKey(2), backend.replace, "b")
                mutations.drain(UserKey(2))
            }
            // This write waits for the first one.
            delay(1)

            assertEquals("success c", store.write(1, "c").describe())
        }

    /** Each round has 12 writes to 4 keys within 3 ms, while other code sends single keys in a loop. */
    @Test
    fun writesSucceedWhileOtherCodeSendsSingleKeys() =
        runTest {
            val random = Random(SEED)
            repeat(8) { round ->
                val backend = Backend()
                backend.latencyMillis = 0
                backend.failure = {
                    if (random.nextInt(3) == 0) delay(1)
                    null
                }
                val mutations = mutations(this, backend)
                val store = mutations.asStore5MutableStore(backend.replace, ::UserKey)
                val worker =
                    launch {
                        while (true) {
                            mutations.drain(UserKey(random.nextInt(1, 5)))
                            delay(1)
                        }
                    }

                val responses =
                    (0 until 12)
                        .map { write ->
                            async {
                                delay(random.nextLong(3))
                                store.write(write % 4 + 1, "a")
                            }
                        }.awaitAll()
                worker.cancel()
                mutations.close()

                assertEquals(List(12) { "success a" }, responses.map { it.describe() }, "round $round")
            }
        }

    @Test
    fun writeBehindAnAcceptedWriteThatCannotBeSavedIsAnError() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            var saves = 0
            backend.beforeSave = {
                saves += 1
                error("disk full")
            }
            store.write(1, "a")

            assertEquals(
                "error The write is queued behind another write that is not sent yet.",
                store.write(2, "b").describe(),
            )

            assertEquals(2, saves)
            assertTrue(currentTime < 1_000, "$currentTime ms")
        }

    @Test
    fun writeWaitsWhileOtherCodeSavesAnAcceptedWrite() =
        runTest {
            val backend = Backend()
            backend.latencyMillis = 0
            val mutations = mutations(this, backend)
            val store = mutations.asStore5MutableStore(backend.replace, ::UserKey)
            backend.beforeSave = { error("disk full") }
            store.write(1, "a")
            launch {
                delay(200)
                backend.beforeSave = {}
                mutations.drain(UserKey(1))
            }

            assertEquals("success b", store.write(2, "b").describe())
        }

    @Test
    fun failedWriteAmongConcurrentWritesOfOtherKeysIsSentOncePerCall() =
        runTest {
            for (failing in 1..3) {
                val backend = Backend()
                val store = view(this, backend)
                backend.failure = { id -> if (id == failing) IllegalArgumentException("down") else null }

                val responses = (1..3).map { id -> async { store.write(id, "a") } }.awaitAll()

                assertEquals("error down", responses[failing - 1].describe())
                // Each call also tries once to send the write that blocks it.
                val attempts = backend.posts.count { it == "$failing=a" }
                assertTrue(attempts <= 3, "$failing: ${backend.posts}")
            }
        }

    @Test
    fun readDoesNotWaitForWritesOfOtherKeys() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { IllegalArgumentException("down") }
            store.write(1, "a")
            store.write(2, "b")
            backend.gate = CompletableDeferred()
            val write = async { store.write(3, "c") }
            advanceTimeBy(100)

            assertEquals(listOf("b"), shown(store, StoreReadRequest.localOnly(2)))

            assertTrue(write.isActive)
            backend.gate?.complete(Unit)
            write.await()
        }

    @Test
    fun failureAfterAConflictIsReportedAsTheFailure() =
        runTest {
            val backend = Backend()
            backend.latencyMillis = 0
            val store = view(this, backend, merge = { mine, theirs -> "$theirs+$mine" })
            backend.server[1] = "theirs"
            var conflicts = 1
            backend.failure = { if (conflicts-- > 0) conflict() else IllegalArgumentException("down") }
            var response = ""

            launch(Dispatchers.Unconfined) { response = store.write(1, "a").describe() }.join()

            assertEquals("error down", response)
        }

    @Test
    fun blockedWriteThatThenFailsIsSentOnce() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { IllegalArgumentException("down") }
            store.write(1, "a")
            backend.failure = { key -> if (key == 2) IllegalArgumentException("still down") else null }
            backend.posts.clear()

            assertEquals("error still down", store.write(2, "b").describe())

            assertEquals(listOf("1=a", "2=b"), backend.posts)
        }

    @Test
    fun writeBehindAFailedWriteOfTheSameKeyNamesItsFailure() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { IllegalArgumentException("down") }
            store.write(1, "a")
            backend.posts.clear()

            assertEquals("error An earlier write of this key failed: down", store.write(1, "b").describe())

            assertEquals(listOf("1=a"), backend.posts)
        }

    @Test
    fun concurrentWritesOfOneKeyBothSucceed() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)

            val first = async { store.write(1, "a") }
            val second = async { store.write(1, "b") }

            assertIs<StoreWriteResponse.Success>(first.await())
            assertEquals("success b", second.await().describe())
            assertEquals("b", backend.server[1])
        }

    @Test
    fun clearRemovesTheSavedValue() =
        onBoth { store, backend ->
            store.write(1, "a")

            store.clear(1)
            runCurrent()

            assertEquals(null, backend.rows.value[1])
        }

    @Test
    fun clearOfAllKeysRemovesEverySavedValue() =
        onBoth { store, backend ->
            store.write(1, "a")
            store.write(2, "b")

            assertIs<Clear.All>(store).clear()
            runCurrent()

            assertEquals(emptyMap(), backend.rows.value)
        }

    @Test
    fun clearOfAllKeysKeepsAnUnsentWrite() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            store.write(1, "a")
            backend.failure = { IllegalArgumentException("down") }
            store.write(1, "b")

            assertIs<Clear.All>(store).clear()

            assertEquals(null, backend.rows.value[1])
            assertEquals(listOf("b"), shown(store, StoreReadRequest.localOnly(1)))
            backend.failure = { null }
            backend.posts.clear()
            assertEquals("success c", store.write(1, "c").describe())
            assertEquals(listOf("1=b", "1=c"), backend.posts)
        }

    @Test
    fun clearKeepsAnUnsentWrite() =
        runTest {
            val backend = Backend()
            val store = view(this, backend)
            backend.failure = { IllegalArgumentException("down") }
            store.write(1, "a")

            store.clear(1)

            assertEquals(listOf("a"), shown(store, StoreReadRequest.localOnly(1)))
        }

    @Test
    fun writeToAClosedStoreIsAnError() =
        runTest {
            val backend = Backend()
            val mutations = mutations(this, backend)
            val store = mutations.asStore5MutableStore(backend.replace, ::UserKey)
            mutations.close()

            assertIs<IllegalStateException>(
                assertIs<StoreWriteResponse.Error.Exception>(store.write(1, "a")).error,
            )
            assertFailsWith<IllegalStateException> {
                store.stream<Unit>(StoreReadRequest.cached(1, refresh = false)).collect {}
            }
        }

    private companion object {
        const val SEED = 834
    }
}
