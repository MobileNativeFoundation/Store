package org.mobilenativefoundation.store6.core

import app.cash.turbine.Event
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.AcknowledgementTransaction
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreWriteHandle
import org.mobilenativefoundation.store6.core.seam.TransactionParticipant
import org.mobilenativefoundation.store6.core.seam.TransactionalSourceOfTruth
import org.mobilenativefoundation.store6.core.seam.runtime

@OptIn(
    ExperimentalStoreApi::class,
    DelicateStoreApi::class,
    InternalStoreApi::class,
    ExperimentalCoroutinesApi::class,
)
class CommitAcknowledgementTest {
    private val key = TestKey("ack")
    private val log = mutableListOf<String>()
    private val source = JointSource(log)
    private val bookkeeper = JointBookkeeper(source.transactionOwner, log)

    @Test
    fun currentEvidence_commitsValueThenMetadataThenTransaction() = withHandle { store, handle ->
        val evidence = handle.captureFreshness(key)
        handle.commitAcknowledgement(key, "accepted", "etag", evidence, null, transaction())

        assertEquals(
            listOf("begin", "write accepted", "recordSuccess", "transaction", "commit", "onCommitted"),
            log,
        )
        assertEquals("accepted", store.get(key, Freshness.CachedOrFetch))
        assertEquals("etag", bookkeeper.status(key)?.meta?.etag)
        assertEquals(false, bookkeeper.status(key)?.durablyStale)
    }

    @Test
    fun missingEvidence_marksStaleBeforeTheTransaction_andRecordsNoSuccess() =
        withHandle { store, handle ->
            handle.commitAcknowledgement(key, "accepted", "etag", null, null, transaction())

            assertEquals(
                listOf("markStale", "begin", "write accepted", "transaction", "commit", "onCommitted"),
                log,
            )
            assertEquals("accepted", store.get(key, Freshness.LocalOnly))
            assertEquals(true, bookkeeper.status(key)?.durablyStale)
        }

    @Test
    fun nullValue_deletesTheValueAndItsMetadataInTheTransaction() = withHandle { store, handle ->
        handle.applyAcknowledgement(key, "before", "etag", handle.captureFreshness(key))
        log.clear()

        handle.commitAcknowledgement(key, null, null, null, null, transaction())

        assertEquals(
            listOf("begin", "delete", "forget", "transaction", "commit", "onCommitted"),
            log,
        )
        assertNull(source.row.value)
        assertNull(bookkeeper.status(key)?.meta)
        assertFailsWith<StoreException> { store.get(key, Freshness.LocalOnly) }
    }

    @Test
    fun transactionFailure_propagatesUnwrapped_andStreamsKeepTheOldValue() =
        withHandle { store, handle ->
            handle.applyAcknowledgement(key, "before", "etag", handle.captureFreshness(key))
            val failures = listOf(IllegalStateException("journal"), CancellationException("journal"))
            store.stream(key, Freshness.LocalOnly).test {
                assertEquals("before", assertIs<StoreResult.Data<String>>(awaitItem()).value)
                for (failure in failures) {
                    for (value in listOf("accepted", null)) {
                        log.clear()
                        val thrown =
                            runCatching {
                                handle.commitAcknowledgement(
                                    key,
                                    value,
                                    null,
                                    handle.captureFreshness(key),
                                    null,
                                    transaction { throw failure },
                                )
                            }.exceptionOrNull()
                        // Stack trace recovery can replace the failure with a copy.
                        assertTrue(thrown === failure || thrown?.cause === failure, "$thrown")
                        assertEquals(failure::class, thrown?.let { it::class })
                        assertEquals("rollback", log.last())
                        assertEquals("before", source.row.value)
                        assertEquals("before", store.get(key, Freshness.LocalOnly))
                    }
                }
                // The reader can replay the row that the stream already showed.
                for (event in cancelAndConsumeRemainingEvents()) {
                    val result = assertIs<Event.Item<StoreResult<String>>>(event).value
                    assertEquals("before", assertIs<StoreResult.Data<String>>(result).value)
                }
            }
        }

    @Test
    fun sourceFailure_isAPersistenceError_andSkipsTheTransaction() = withHandle { _, handle ->
        source.failure = IllegalStateException("disk")
        for (value in listOf("accepted", null)) {
            log.clear()
            val failure =
                assertFailsWith<StoreException> {
                    handle.commitAcknowledgement(
                        key,
                        value,
                        null,
                        handle.captureFreshness(key),
                        null,
                        transaction(),
                    )
                }
            assertIs<StoreError.Persistence>(failure.error)
            assertEquals(listOf("begin", "rollback"), log)
        }
        assertNull(source.row.value)
    }

    /** A source can fail at the commit, or after it, and the exception looks the same. */
    @Test
    fun failureAroundTheCommit_readsReturnWhatTheSourceHolds() = withHandle { store, handle ->
        for (committed in listOf(true, false)) {
            for (value in listOf("accepted", null)) {
                source.commitFailure = null
                handle.applyAcknowledgement(key, "before", "etag", handle.captureFreshness(key))
                assertEquals("before", store.get(key, Freshness.LocalOnly))
                log.clear()

                source.commitFailure = JointSource.CommitFailure(committed)
                assertFailsWith<StoreException> {
                    handle.commitAcknowledgement(
                        key,
                        value,
                        null,
                        handle.captureFreshness(key),
                        null,
                        transaction(),
                    )
                }

                assertTrue("onCommitted" !in log)
                val expected = if (committed) value else "before"
                assertEquals(expected, source.row.value)
                assertEquals(
                    expected,
                    runCatching { store.get(key, Freshness.LocalOnly) }.getOrNull(),
                    "committed=$committed value=$value",
                )
            }
        }
    }

    /** The open reader sees the committed row before the call throws. */
    @Test
    fun failureAfterTheCommit_openStreamShowsTheCommittedValue() = withHandle { store, handle ->
        handle.applyAcknowledgement(key, "before", "etag", handle.captureFreshness(key))
        store.stream(key, Freshness.LocalOnly).test {
            awaitValue("before")
            source.readerStarted.first { started -> started }
            source.commitFailure = JointSource.CommitFailure(committed = true)
            source.failAfterReaderDelivery = true

            assertFailsWith<StoreException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction(),
                )
            }

            awaitValue("accepted")
            assertEquals("accepted", store.get(key, Freshness.LocalOnly))
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** The first attempt commits and throws. Its row reaches the reader while the retry is active. */
    @Test
    fun retryThatRollsBack_openStreamShowsTheValueOfTheFirstAttempt() = withHandle { store, handle ->
        handle.applyAcknowledgement(key, "before", "etag", handle.captureFreshness(key))
        store.stream(key, Freshness.LocalOnly).test {
            awaitValue("before")
            source.readerStarted.first { started -> started }
            source.gates["accepted"] = CompletableDeferred()
            source.commitFailure = JointSource.CommitFailure(committed = true)
            assertFailsWith<StoreException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction(),
                )
            }

            source.commitFailure = null
            source.openInsideTransaction = "accepted"
            assertFailsWith<IllegalStateException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction { error("already saved") },
                )
            }

            awaitValue("accepted")
            assertEquals("accepted", store.get(key, Freshness.LocalOnly))
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** The reader loaded "accepted" before "newer" replaced it, and delivers it during the retry. */
    @Test
    fun retryThatRollsBack_doesNotBringBackAnOlderRow() = withHandle { store, handle ->
        suspend fun save(value: String) =
            handle.applyAcknowledgement(key, value, null, handle.captureFreshness(key))
        store.stream(key, Freshness.LocalOnly).test {
            // The store has seen that this source saves equal rows, so it doesn't read each one back.
            save("before")
            awaitValue("before")
            source.readerStarted.first { started -> started }
            source.gates["accepted"] = CompletableDeferred()
            source.gates["newer"] = CompletableDeferred()
            save("accepted")
            source.waiting.first { value -> value == "accepted" }
            save("newer")
            assertEquals("newer", store.get(key, Freshness.LocalOnly))

            val sessions = source.sessions.value
            source.openInsideTransaction = "accepted"
            assertFailsWith<IllegalStateException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction { error("already saved") },
                )
            }
            source.sessions.first { count -> count > sessions }
            source.waiting.first { value -> value == "newer" }
            assertEquals("newer", store.get(key, Freshness.LocalOnly))

            source.gates.getValue("newer").complete(Unit)
            save("last")
            while (true) {
                val value = (awaitItem() as? StoreResult.Data)?.value
                assertTrue(value != "accepted", "the older row came back")
                if (value == "last") break
            }
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** The reader outlives its last stream for a moment, and stops before the new row arrives. */
    @Test
    fun failureAfterTheCommit_whenTheReaderStopsBeforeItDelivers_readsLoadTheValue() =
        failThenStopTheReader()

    /** Confirming the old value keeps it, but gives it new metadata. */
    @Test
    fun failureAfterTheCommit_whenTheOldValueIsConfirmedAndTheReaderStops_readsLoadTheValue() =
        failThenStopTheReader { handle -> handle.confirmFresh(key, "etag") }

    private fun failThenStopTheReader(
        beforeTheStop: suspend (StoreWriteHandle<TestKey, String>) -> Unit = {},
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store =
            store<TestKey, String> {
                fetcher { error("unexpected fetch") }
                persistence(source)
                bookkeeper(bookkeeper)
                dispatcher(dispatcher)
            }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            handle.applyAcknowledgement(key, "before", null, handle.captureFreshness(key))
            store.stream(key, Freshness.LocalOnly).test {
                awaitValue("before")
                source.readerStarted.first { started -> started }
                cancelAndIgnoreRemainingEvents()
            }
            testScheduler.runCurrent()

            var readerEnded = false
            source.onReaderEnd = { readerEnded = true }
            source.gates["accepted"] = CompletableDeferred()
            source.commitFailure = JointSource.CommitFailure(committed = true)
            assertFailsWith<StoreException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction(),
                )
            }
            beforeTheStop(handle)
            assertTrue(!readerEnded, "the reader stopped before the write")
            testScheduler.advanceUntilIdle()
            assertTrue(readerEnded, "the reader did not stop")

            source.gates.clear()
            assertEquals("accepted", store.get(key, Freshness.LocalOnly))
        } finally {
            store.close()
        }
    }

    @Test
    fun failureAfterTheCommit_streamThatStartsAsTheReaderStops_showsAValueAtOnce() = runTest {
        // The reader can stop between two steps of the stream's start.
        val slowBookkeeper =
            object : Bookkeeper by bookkeeper, TransactionParticipant by bookkeeper {
                override suspend fun status(key: StoreKey): KeyStatus? {
                    delay(2)
                    return bookkeeper.status(key)
                }
            }
        for (startsAfterMillis in 0L..120L) {
            val store =
                store<TestKey, String> {
                    fetcher { error("unexpected fetch") }
                    persistence(source)
                    bookkeeper(slowBookkeeper)
                    dispatcher(StandardTestDispatcher(testScheduler))
                }
            val handle = assertNotNull(store.runtime()).writeHandle
            handle.applyAcknowledgement(key, "before", null, handle.captureFreshness(key))
            store.stream(key, Freshness.LocalOnly).test {
                awaitValue("before")
                source.readerStarted.first { started -> started }
                cancelAndIgnoreRemainingEvents()
            }
            source.readerStarted.value = false
            val gate = CompletableDeferred<Unit>()
            source.gates["accepted"] = gate
            source.commitFailure = JointSource.CommitFailure(committed = true)
            assertFailsWith<StoreException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction(),
                )
            }
            testScheduler.advanceTimeBy(startsAfterMillis)

            launch {
                delay(20)
                gate.complete(Unit)
            }
            val stream = store.stream(key, Freshness.LocalOnly).flowOn(StandardTestDispatcher(testScheduler))
            stream.test {
                do {
                    val item = awaitItem()
                    assertIs<StoreResult.Data<String>>(item, "after $startsAfterMillis ms")
                } while (item.value != "accepted")
                cancelAndIgnoreRemainingEvents()
            }
            source.gates.clear()
            store.close()
        }
    }

    /** A row of a failed write restarts the reader. The next write fails before it is open again. */
    @Test
    fun secondFailureWhileTheReaderRestarts_openStreamKeepsShowingAValue() = runTest {
        val dispatcher = HoldingDispatcher(StandardTestDispatcher(testScheduler))
        val store =
            store<TestKey, String> {
                fetcher { error("unexpected fetch") }
                persistence(source)
                bookkeeper(bookkeeper)
                dispatcher(dispatcher)
            }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            handle.applyAcknowledgement(key, "before", null, handle.captureFreshness(key))
            // Turbine collects unconfined, which would react to the stale mark before the write ends.
            val stream =
                store
                    .stream(key, Freshness.LocalOnly)
                    .flowOn(StandardTestDispatcher(testScheduler))
            stream.test {
                awaitValue("before")
                source.readerStarted.first { started -> started }
                source.commitFailure = JointSource.CommitFailure(committed = true)
                source.failAfterReaderDelivery = true
                source.onReaderEnd = { dispatcher.holding = true }
                assertFailsWith<StoreException> {
                    handle.commitAcknowledgement(
                        key,
                        "first",
                        null,
                        handle.captureFreshness(key),
                        null,
                        transaction(),
                    )
                }
                testScheduler.runCurrent()
                assertTrue(dispatcher.holding, "the reader did not restart")

                source.failAfterReaderDelivery = false
                source.onReaderEnd = {}
                assertFailsWith<StoreException> {
                    handle.commitAcknowledgement(key, "second", null, null, null, transaction())
                }
                // The stream reacts to the stale mark while no reader session is active.
                testScheduler.runCurrent()
                dispatcher.release()

                while (true) {
                    val item = awaitItem()
                    assertIs<StoreResult.Data<String>>(item)
                    if (item.value == "second") break
                }
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    /** The reader fails before the write does, so the restart finds a failure that nobody saw yet. */
    @Test
    fun failureAfterTheCommit_whileTheReaderFails_openStreamReportsTheReaderFailureOnce() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store =
            store<TestKey, String> {
                fetcher { error("unexpected fetch") }
                persistence(source)
                bookkeeper(bookkeeper)
                dispatcher(dispatcher)
            }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            handle.applyAcknowledgement(key, "before", null, handle.captureFreshness(key))
            store.stream(key, Freshness.LocalOnly).test {
                awaitValue("before")
                source.readerStarted.first { started -> started }
                testScheduler.runCurrent()
                source.readerFailure = IllegalStateException("reader outage")
                source.commitFailure = JointSource.CommitFailure(committed = true)
                source.failAfterReaderDelivery = true

                assertFailsWith<StoreException> {
                    handle.commitAcknowledgement(
                        key,
                        "accepted",
                        null,
                        handle.captureFreshness(key),
                        null,
                        transaction(),
                    )
                }
                testScheduler.advanceTimeBy(1_000)

                assertIs<StoreError.Persistence>(assertIs<StoreResult.Error>(awaitItem()).error)
                expectNoEvents()

                source.readerFailure = null
                testScheduler.advanceTimeBy(1_000)
                awaitValue("accepted")
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun deletionThatFailsAfterTheCommit_supersedesAnEarlierFetch() = runTest {
        val fetchStarted = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        val store =
            store<TestKey, String> {
                fetcher {
                    fetchStarted.complete(Unit)
                    releaseFetch.await()
                    "fetched before the deletion"
                }
                persistence(source)
                bookkeeper(bookkeeper)
            }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            handle.applyAcknowledgement(key, "before", "etag", handle.captureFreshness(key))
            val fetch = async { runCatching { store.get(key, Freshness.MustBeFresh) } }
            fetchStarted.await()

            source.commitFailure = JointSource.CommitFailure(committed = true)
            assertFailsWith<StoreException> {
                handle.commitAcknowledgement(key, null, null, null, null, transaction())
            }
            source.commitFailure = null
            releaseFetch.complete(Unit)
            fetch.await()

            assertNull(source.row.value)
        } finally {
            store.close()
        }
    }

    @Test
    fun writeThatFailsAfterTheCommit_dropsTheAnswerOfAnEarlierFetch() = runTest {
        val fetchStarted = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        var fetches = 0
        val store =
            store<TestKey, String> {
                fetcher {
                    if (++fetches == 1) {
                        fetchStarted.complete(Unit)
                        releaseFetch.await()
                        "fetched before the write"
                    } else {
                        "fetched after the write"
                    }
                }
                persistence(source)
                bookkeeper(bookkeeper)
            }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            handle.applyAcknowledgement(key, "before", "etag", handle.captureFreshness(key))
            val fetch = async { store.get(key, Freshness.MustBeFresh) }
            fetchStarted.await()

            source.commitFailure = JointSource.CommitFailure(committed = true)
            assertFailsWith<StoreException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction(),
                )
            }
            source.commitFailure = null
            log.clear()
            releaseFetch.complete(Unit)

            assertEquals("fetched after the write", fetch.await())
            assertTrue("write fetched before the write" !in log, "$log")
        } finally {
            store.close()
        }
    }

    @Test
    fun transactionThatRollsBack_keepsTheAnswerOfAnEarlierFetch() = runTest {
        val answers = mutableListOf<CompletableDeferred<String>>()
        val store = openWithGatedFetches(answers)
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            val read = async { store.get(key) }
            runCurrent()

            assertFailsWith<IllegalStateException> {
                handle.commitAcknowledgement(
                    key,
                    "accepted",
                    null,
                    handle.captureFreshness(key),
                    null,
                    transaction { error("journal") },
                )
            }
            answers.single().complete("fetched")

            assertEquals("fetched", read.await())
            assertEquals("fetched", source.row.value)
        } finally {
            store.close()
        }
    }

    /** Neither failed save left a value, so the value from before the read is still too old. */
    @Test
    fun savesThatFailDuringTwoFetches_neverMakeAnOldValueFresh() = runTest {
        for (freshness in listOf(Freshness.MustBeFresh, Freshness.MaxAge(1.minutes))) {
            for (streams in listOf(false, true)) {
                val answers = mutableListOf<CompletableDeferred<String>>()
                val clock = FakeWallClock(now = 0L)
                val store = openWithGatedFetches(answers) { wallClock(clock) }
                try {
                    val handle = assertNotNull(store.runtime()).writeHandle
                    handle.applyAcknowledgement(key, "an hour old", null, handle.captureFreshness(key))
                    clock.now += 1.hours.inWholeMilliseconds
                    // An open reader keeps the value in memory after a failed save.
                    backgroundScope.launch { store.stream(key, Freshness.LocalOnly).collect {} }
                    runCurrent()
                    val shown = mutableListOf<String>()
                    val reader =
                        launch {
                            if (streams) {
                                store.stream(key, freshness).collect { result ->
                                    if (result is StoreResult.Data) shown += result.value
                                }
                            } else {
                                shown += store.get(key, freshness)
                            }
                        }
                    runCurrent()

                    source.commitFailure = JointSource.CommitFailure(committed = false)
                    for (fetch in 0..1) {
                        assertFailsWith<StoreException> {
                            handle.commitAcknowledgement(
                                key,
                                "accepted",
                                null,
                                handle.captureFreshness(key),
                                null,
                                transaction(),
                            )
                        }
                        answers[fetch].complete("answer $fetch")
                        runCurrent()
                    }
                    source.commitFailure = null
                    answers[2].complete("fetched")
                    runCurrent()

                    assertEquals(listOf("fetched"), shown, "$freshness streams=$streams")
                    reader.cancel()
                } finally {
                    store.close()
                }
            }
        }
    }

    private fun TestScope.openWithGatedFetches(
        answers: MutableList<CompletableDeferred<String>>,
        configure: StoreBuilder<TestKey, String>.() -> Unit = {},
    ): Store<TestKey, String> =
        store {
            fetcher { CompletableDeferred<String>().also { answers += it }.await() }
            persistence(source)
            bookkeeper(bookkeeper)
            dispatcher(StandardTestDispatcher(testScheduler))
            configure()
        }

    private suspend fun ReceiveTurbine<StoreResult<String>>.awaitValue(expected: String) {
        while (true) {
            val result = awaitItem()
            if (result is StoreResult.Data && result.value == expected) return
        }
    }

    @Test
    fun adaptersThatDoNotShareAnOwner_failBeforeAnyWrite() = runTest {
        val plainSource = object : SourceOfTruth<TestKey, String> by source {}
        val setups =
            listOf(
                plainSource to bookkeeper,
                source to InMemoryBookkeeper(),
                source to JointBookkeeper(Any(), log),
                plainSource to InMemoryBookkeeper(),
            )
        for ((persistence, records) in setups) {
            val store =
                store<TestKey, String> {
                    fetcher { error("unexpected fetch") }
                    persistence(persistence)
                    bookkeeper(records)
                }
            try {
                val handle = assertNotNull(store.runtime()).writeHandle
                for (value in listOf("accepted", null)) {
                    assertFailsWith<IllegalStateException> {
                        handle.commitAcknowledgement(key, value, null, null, null, transaction())
                    }
                }
                assertEquals(emptyList(), log)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun defaultImplementation_isUnsupported() = runTest {
        val handle =
            object : StoreWriteHandle<TestKey, String> {
                override suspend fun apply(
                    key: TestKey,
                    value: String,
                ) = error("unexpected apply")

                override suspend fun markStale(key: TestKey) = error("unexpected markStale")

                override suspend fun confirmFresh(
                    key: TestKey,
                    etag: String?,
                ) = error("unexpected confirmFresh")
            }
        assertFailsWith<UnsupportedOperationException> {
            handle.commitAcknowledgement(key, "accepted", null, null, null, transaction())
        }
        assertTrue(log.isEmpty())
    }

    private fun transaction(write: () -> Unit = {}) =
        object : AcknowledgementTransaction {
            override fun write() {
                log += "transaction"
                write.invoke()
            }

            override fun onCommitted() {
                log += "onCommitted"
            }
        }

    private fun withHandle(
        block: suspend (Store<TestKey, String>, StoreWriteHandle<TestKey, String>) -> Unit,
    ) = runTest {
        val store =
            store<TestKey, String> {
                fetcher { error("unexpected fetch") }
                persistence(source)
                bookkeeper(bookkeeper)
            }
        try {
            block(store, assertNotNull(store.runtime()).writeHandle)
        } finally {
            store.close()
        }
    }
}

/** Keeps the store's tasks back while [holding] is set. Use it on one thread. */
private class HoldingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
    private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()
    var holding = false

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (holding) held += context to block else delegate.dispatch(context, block)
    }

    fun release() {
        holding = false
        held.forEach { (context, block) -> delegate.dispatch(context, block) }
        held.clear()
    }
}

/** One row whose transactions publish on commit and discard on failure. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, InternalStoreApi::class)
private class JointSource(
    private val log: MutableList<String>,
) : TransactionalSourceOfTruth<TestKey, String>, TransactionParticipant {
    private class Row(val value: String?)

    private val committed = MutableStateFlow(Row(null))
    private var staged: Row? = null
    private var inTransaction = false
    var failure: Throwable? = null
    var commitFailure: CommitFailure? = null

    /** Holds [commitFailure] back until an open reader has emitted the committed row. */
    var failAfterReaderDelivery = false
    val readerStarted = MutableStateFlow(false)

    /** Fails the open reader after its next row, and every new reader before its first row. */
    var readerFailure: Throwable? = null
    val sessions = MutableStateFlow(0)
    var onReaderEnd: () -> Unit = {}

    /** Holds the open reader back from emitting a row with this value until the gate completes. */
    val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** The value whose gate the reader reached last. */
    val waiting = MutableStateFlow<String?>(null)

    /** Opens the gate of this value in the next transaction, and waits for the reader's delivery. */
    var openInsideTransaction: String? = null
    private val delivered = MutableStateFlow<Row?>(null)

    /** Fails after the block, with the block's writes saved if [committed]. */
    class CommitFailure(val committed: Boolean) : RuntimeException("commit")

    val row: Snapshot
        get() = Snapshot(committed.value.value)

    class Snapshot(val value: String?)

    override val transactionOwner: Any = Any()

    override fun reader(key: TestKey): Flow<String?> =
        flow {
            sessions.update { count -> count + 1 }
            try {
                readerFailure?.let { throw it }
                committed.collect { row ->
                    gates[row.value]?.let { gate ->
                        waiting.value = row.value
                        gate.await()
                    }
                    emit(row.value)
                    delivered.value = row
                    readerStarted.value = true
                    readerFailure?.let { throw it }
                }
            } finally {
                onReaderEnd()
            }
        }

    override suspend fun write(
        key: TestKey,
        value: String,
    ) = save("write $value", value)

    override suspend fun delete(key: TestKey) = save("delete", null)

    override suspend fun deleteNamespace(namespace: StoreNamespace) = save("deleteNamespace", null)

    override suspend fun deleteAll() = save("deleteAll", null)

    private fun save(
        operation: String,
        value: String?,
    ) {
        failure?.let { throw it }
        log += operation
        if (inTransaction) staged = Row(value) else committed.value = Row(value)
    }

    override suspend fun <R> withTransaction(block: suspend () -> R): R {
        log += "begin"
        inTransaction = true
        try {
            openInsideTransaction?.let { value ->
                gates.getValue(value).complete(Unit)
                delivered.first { row -> row?.value == value }
            }
            val result = block()
            log += "commit"
            if (commitFailure?.committed != false) staged?.let { row -> committed.value = row }
            commitFailure?.let { failure ->
                if (failAfterReaderDelivery) delivered.first { row -> row === committed.value }
                throw failure
            }
            return result
        } catch (failure: Throwable) {
            log += "rollback"
            throw failure
        } finally {
            staged = null
            inTransaction = false
        }
    }
}

@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, InternalStoreApi::class)
private class JointBookkeeper(
    override val transactionOwner: Any,
    private val log: MutableList<String>,
    private val delegate: Bookkeeper = InMemoryBookkeeper(),
) : Bookkeeper by delegate, TransactionParticipant {
    override suspend fun recordSuccess(
        key: StoreKey,
        meta: StoreMeta,
    ) {
        log += "recordSuccess"
        delegate.recordSuccess(key, meta)
    }

    override suspend fun markStale(key: StoreKey) {
        log += "markStale"
        delegate.markStale(key)
    }

    override suspend fun forget(key: StoreKey) {
        log += "forget"
        delegate.forget(key)
    }
}
