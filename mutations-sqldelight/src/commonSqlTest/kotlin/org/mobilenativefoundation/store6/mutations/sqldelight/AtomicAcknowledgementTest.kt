@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.Query
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.mutations.MutationAdopted
import org.mobilenativefoundation.store6.mutations.MutationEvent
import org.mobilenativefoundation.store6.mutations.MutationRetired
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.sqldelight.SteppingDriver.Step
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase

/** Failures and concurrent work during one acknowledgement, without a restart. */
class AtomicAcknowledgementTest {
    @Test
    fun valueFailure_savesNothing_andTheNextDrainSavesOnce() =
        failureDuringTransaction { step -> step is Step.Statement && step.sql.changesItem() }

    @Test
    fun metadataFailure_savesNothing_andTheNextDrainSavesOnce() =
        failureDuringTransaction(afterValue = true) { step ->
            step is Step.Statement && step.sql.contains("store6_meta")
        }

    @Test
    fun journalStepFailure_savesNothing_andTheNextDrainSavesOnce() =
        failureDuringTransaction(afterValue = true) { step ->
            step is Step.Statement && step.sql.startsWith("UPDATE store6_mutation_execution")
        }

    @Test
    fun failureAfterTheLastStatement_savesNothing_andTheNextDrainSavesOnce() =
        failureDuringTransaction(afterValue = true) { step ->
            step is Step.StatementDone && step.sql.startsWith("UPDATE store6_mutation_execution")
        }

    private fun failureDuringTransaction(
        afterValue: Boolean = false,
        failsAt: (Step) -> Boolean,
    ) = ackTest {
        val rows = collectValues(WRITTEN_KEY)
        rows.await("base")
        store.mutate(WRITTEN_KEY, mutators.set, "mine")
        rows.await("mine")

        var valueSaved = false
        var failed = false
        onAcknowledgementStep { step ->
            if (!failed && (valueSaved || !afterValue) && failsAt(step)) {
                failed = true
                throw IllegalStateException("disk full")
            }
            if (step is Step.StatementDone && step.sql.changesItem()) valueSaved = true
        }
        runCatching { store.drain(WRITTEN_KEY) }
        assertTrue(failed, "the failure was never reached")

        assertEquals("base", database.value(WRITTEN_KEY))
        assertNull(database.status(WRITTEN_KEY)?.meta?.etag)
        assertEquals(listOf(MutationExecutionPhase.ACKED), database.phases())
        assertEquals(1, store.pending(WRITTEN_KEY).size)
        assertEquals(0, adoptions())

        store.drain(true)
        assertAdoptedOnce()
        rows.await("accepted-1")
        // The rolled back value was never shown, and neither was the value from before the write.
        assertEquals(listOf("base", "mine", "accepted-1"), rows.seen.distinctRuns())
    }

    @Test
    fun throwingQueryListener_keepsTheCommittedValue_andSavesItOnce() = ackTest {
        val rows = collectValues(WRITTEN_KEY)
        rows.await("base")
        store.mutate(WRITTEN_KEY, mutators.set, "mine")
        rows.await("mine")

        var itemWrites = 0
        var thrown = false
        onAcknowledgementStep { step ->
            if (step is Step.StatementDone && step.sql.changesItem()) itemWrites++
        }
        val listener =
            Query.Listener {
                if (!thrown) {
                    thrown = true
                    throw IllegalStateException("listener failed")
                }
            }
        driver.addListener("item", listener = listener)
        runCatching { store.drain(WRITTEN_KEY) }
        assertTrue(thrown)
        assertEquals("accepted-1", database.value(WRITTEN_KEY))
        assertEquals("accepted-etag", database.status(WRITTEN_KEY)?.meta?.etag)

        // Another writer replaces the value before the retry, which must not bring back the older one.
        database.sourceOfTruth.write(WRITTEN_KEY, "newer")
        store.drain(true)

        assertEquals("newer", database.value(WRITTEN_KEY))
        // The journal says that the first commit saved the value, so the retry doesn't write it.
        assertTrue(itemWrites in 1..2, "item writes: $itemWrites")
        assertEquals(1, server.pushes)
        assertEquals(1, adoptions())
        assertEquals(emptyList(), store.pending(WRITTEN_KEY))
        rows.await("newer")
    }

    @Test
    fun throwingQueryListener_withAStream_showsTheCommittedValue() = ackTest {
        val rows = collectValues(WRITTEN_KEY)
        rows.await("base")
        store.mutate(WRITTEN_KEY, mutators.set, "mine")
        rows.await("mine")
        var thrown = false
        driver.addListener(
            "item",
            listener =
                Query.Listener {
                    if (!thrown) {
                        thrown = true
                        throw IllegalStateException("listener failed")
                    }
                },
        )
        runCatching { store.drain(WRITTEN_KEY) }
        assertTrue(thrown)
        store.drain(true)

        rows.await("accepted-1")
        assertEquals("accepted-1", store.get(WRITTEN_KEY, Freshness.LocalOnly))
        assertEquals(emptyList(), store.pending(WRITTEN_KEY))
    }

    @Test
    fun throwingQueryListener_withoutAStream_readsReturnTheCommittedValue() {
        for (answer in listOf(ServerAnswer.SAME_KEY, ServerAnswer.DELETED)) {
            ackTest(answer) {
                store.mutate(WRITTEN_KEY, mutators.set, "mine")
                var thrown = false
                driver.addListener(
                    "item",
                    listener =
                        Query.Listener {
                            if (!thrown) {
                                thrown = true
                                throw IllegalStateException("listener failed")
                            }
                        },
                )
                runCatching { store.drain(WRITTEN_KEY) }
                assertTrue(thrown)
                assertReads(answer)
                store.drain(true)
                assertReads(answer)
                assertEquals(emptyList(), store.pending(WRITTEN_KEY))
            }
        }
    }

    private suspend fun AckTest.assertReads(answer: ServerAnswer) {
        if (answer == ServerAnswer.DELETED) {
            assertFailsWith<StoreException> { store.get(WRITTEN_KEY, Freshness.LocalOnly) }
        } else {
            assertEquals("accepted-1", store.get(WRITTEN_KEY, Freshness.LocalOnly))
        }
    }

    @Test
    fun cancelledCaller_leavesOneConsistentState_andTheNextDrainFinishes() = ackTest {
        for (point in listOf<(Step) -> Boolean>(
            { it is Step.Statement && it.sql.changesItem() },
            { it is Step.StatementDone && it.sql.changesItem() },
            { it is Step.StatementDone && it.sql.startsWith("UPDATE store6_mutation_execution") },
            { it is Step.ListenersNotified },
        )) {
            val before = adoptions()
            val previous = database.value(WRITTEN_KEY)
            store.mutate(WRITTEN_KEY, mutators.set, "mine")
            lateinit var drain: Deferred<Unit>
            var cancelled = false
            onAcknowledgementStep { step ->
                if (!cancelled && point(step)) {
                    cancelled = true
                    drain.cancel()
                }
            }
            drain =
                scope.async(start = CoroutineStart.LAZY) { store.drain(WRITTEN_KEY) }
            drain.join()
            assertTrue(cancelled)
            assertTrue(drain.isCancelled)

            val accepted = "accepted-${server.pushes}"
            val phase = database.phases().lastOrNull()
            val saved = database.value(WRITTEN_KEY)
            if (phase == MutationExecutionPhase.ACKED) {
                assertEquals(previous, saved)
                assertEquals(before, adoptions())
            } else {
                assertEquals(accepted, saved)
                assertEquals(before + 1, adoptions())
            }
            store.drain(true)
            assertEquals(accepted, database.value(WRITTEN_KEY))
            assertEquals(before + 1, adoptions())
            assertEquals(emptyList(), store.pending(WRITTEN_KEY))
        }
        assertEquals(4, server.pushes)
    }

    @Test
    fun storeClosedDuringTheTransaction_reopensToOneConsistentState() = ackTest {
        store.mutate(WRITTEN_KEY, mutators.set, "mine")
        var closed = false
        onAcknowledgementStep { step ->
            if (!closed && step is Step.StatementDone && step.sql.changesItem()) {
                closed = true
                store.close()
            }
        }
        runCatching { store.drain(WRITTEN_KEY) }
        assertTrue(closed)

        val committed = database.value(WRITTEN_KEY) == "accepted-1"
        assertEquals(committed, database.status(WRITTEN_KEY)?.meta?.etag == "accepted-etag")
        assertEquals(!committed, MutationExecutionPhase.ACKED in database.phases())

        val reopened = openAckStore(database, server, mutators, fetch = { "base" })
        try {
            reopened.drain(true)
            assertEquals("accepted-1", database.value(WRITTEN_KEY))
            assertEquals(emptyList(), reopened.pending(WRITTEN_KEY))
            assertEquals(1, server.pushes)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun invalidateDuringTheTransaction_marksTheAcceptedValueStale() =
        workDuringTransaction({ store.invalidate(WRITTEN_KEY) }) {
            assertEquals("accepted-1", database.value(WRITTEN_KEY))
            assertEquals(true, database.status(WRITTEN_KEY)?.durablyStale)
        }

    @Test
    fun invalidateNamespaceDuringTheTransaction_marksTheAcceptedValueStale() =
        workDuringTransaction({ store.invalidateNamespace(WRITTEN_KEY.namespace) }) {
            assertEquals("accepted-1", database.value(WRITTEN_KEY))
            assertEquals(true, database.status(WRITTEN_KEY)?.durablyStale)
        }

    @Test
    fun clearDuringTheTransaction_removesTheAcceptedValue() =
        workDuringTransaction({ store.clear(WRITTEN_KEY) }) {
            assertNull(database.value(WRITTEN_KEY))
            assertNull(database.status(WRITTEN_KEY)?.meta)
        }

    @Test
    fun clearNamespaceDuringTheTransaction_removesTheAcceptedValue() =
        workDuringTransaction({ store.clearNamespace(WRITTEN_KEY.namespace) }) {
            assertNull(database.value(WRITTEN_KEY))
            assertNull(database.status(WRITTEN_KEY)?.meta)
        }

    @Test
    fun mutateDuringTheTransaction_queuesBehindTheAcceptedWrite() =
        workDuringTransaction({ store.mutate(WRITTEN_KEY, mutators.set, "second") }) {
            store.drain(true)
            assertEquals("accepted-2", database.value(WRITTEN_KEY))
            assertEquals(2, server.pushes)
            assertEquals(2, adoptions())
        }

    private fun workDuringTransaction(
        work: suspend AckTest.() -> Unit,
        verify: suspend AckTest.() -> Unit,
    ) = ackTest {
        store.mutate(WRITTEN_KEY, mutators.set, "mine")
        var started: Deferred<Unit>? = null
        onAcknowledgementStep { step ->
            if (started == null && step is Step.StatementDone && step.sql.changesItem()) {
                started = CoroutineScope(Dispatchers.Default).async { work() }
            }
        }
        store.drain(WRITTEN_KEY)
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { assertNotNull(started).await() } }
        verify()
        assertEquals(emptyList(), store.pending(WRITTEN_KEY))
    }

    @Test
    fun queuedWrites_areAdoptedInOrder() = ackTest {
        store.mutate(WRITTEN_KEY, mutators.set, "first")
        store.mutate(WRITTEN_KEY, mutators.set, "second")

        store.drain(WRITTEN_KEY)
        store.drain(true)

        assertEquals("accepted-2", database.value(WRITTEN_KEY))
        assertEquals(2, server.pushes)
        assertEquals(2, adoptions())
        assertEquals(emptyList(), store.pending(WRITTEN_KEY))
    }

    @Test
    fun twoClientsOnOneJournal_adoptTheirOwnWrites() = ackTest {
        val otherServer = AckServer(ServerAnswer.SAME_KEY)
        val other =
            openAckStore(database, otherServer, mutators, fetch = { "base" }) { clientId("other") }
        try {
            store.mutate(WRITTEN_KEY, mutators.set, "mine")
            other.mutate(CANONICAL_KEY, mutators.set, "theirs")
            withContext(Dispatchers.Default) {
                withTimeout(10.seconds) {
                    val first = async { store.drain(true) }
                    val second = async { other.drain(true) }
                    first.await()
                    second.await()
                }
            }
            assertEquals("accepted-1", database.value(WRITTEN_KEY))
            assertEquals("accepted-1", database.value(CANONICAL_KEY))
            assertEquals(emptyList(), store.pending(WRITTEN_KEY))
            assertEquals(emptyList(), other.pending(CANONICAL_KEY))
            assertEquals(1, server.pushes)
            assertEquals(1, otherServer.pushes)
        } finally {
            other.close()
        }
    }

    @Test
    fun acceptedValue_replacesTheOptimisticValueWithoutAnOlderValueBetween() = ackTest {
        val rows = collectValues(WRITTEN_KEY)
        rows.await("base")
        store.mutate(WRITTEN_KEY, mutators.set, "mine")
        rows.await("mine")
        store.drain(WRITTEN_KEY)
        rows.await("accepted-1")

        assertEquals(listOf("base", "mine", "accepted-1"), rows.seen.distinctRuns())
        assertAdoptedOnce()
        val retired = events.indexOfFirst { event -> event is MutationRetired }
        val adopted = events.indexOfFirst { event -> event is MutationAdopted }
        assertTrue(adopted in 0 until retired, "adopted=$adopted retired=$retired")
    }

    @Test
    fun answerOfAnOlderFetch_doesNotReplaceTheAcceptedValue() = runTest(timeout = 25.seconds) {
        val driver = SteppingDriver(freshJournalHarness().driver)
        val database = AckDatabase(driver)
        val mutators = ackMutators()
        val fetchReadTheServer = CompletableDeferred<Unit>()
        val answerArrives = CompletableDeferred<Unit>()
        val store =
            openAckStore(
                database,
                AckServer(ServerAnswer.SAME_KEY),
                mutators,
                fetch = {
                    fetchReadTheServer.complete(Unit)
                    answerArrives.await()
                    "base"
                },
            )
        try {
            val read = async { store.get(WRITTEN_KEY) }
            fetchReadTheServer.await()
            store.mutate(WRITTEN_KEY, mutators.set, "mine")
            store.drain(true)
            answerArrives.complete(Unit)

            assertEquals("accepted-1", read.await())
            assertEquals("accepted-1", database.value(WRITTEN_KEY))
            assertEquals("accepted-etag", database.status(WRITTEN_KEY)?.meta?.etag)
        } finally {
            store.close()
            driver.close()
        }
    }

    /** An older store saves the value, its metadata, and the journal step separately. */
    @Test
    fun journalLeftBetweenSeparateSteps_isFinishedInOneTransaction() = runTest(timeout = 25.seconds) {
        val driver = SteppingDriver(freshJournalHarness().driver)
        val database = AckDatabase(driver)
        val server = AckServer(ServerAnswer.SAME_KEY)
        val mutators = ackMutators()
        try {
            val separate =
                openAckStore(
                    database,
                    server,
                    mutators,
                    fetch = { "base" },
                    requireAtomic = false,
                    bookkeeper = SeparateBookkeeper(database.bookkeeper),
                )
            separate.get(WRITTEN_KEY, Freshness.MustBeFresh)
            separate.mutate(WRITTEN_KEY, mutators.set, "mine")
            var saved = false
            driver.onStep = { step ->
                if (step is Step.StatementDone && step.sql.changesItem()) saved = true
                if (saved && step is Step.Statement &&
                    step.sql.startsWith("UPDATE store6_mutation_execution")
                ) {
                    throw IllegalStateException("stopped")
                }
            }
            runCatching { separate.drain(WRITTEN_KEY) }
            driver.onStep = {}
            separate.close()
            assertEquals("accepted-1", database.value(WRITTEN_KEY))
            assertEquals("accepted-etag", database.status(WRITTEN_KEY)?.meta?.etag)
            assertEquals(listOf(MutationExecutionPhase.ACKED), database.phases())

            val atomic = openAckStore(database, server, mutators, fetch = { "base" })
            try {
                atomic.drain(true)
                assertEquals("accepted-1", database.value(WRITTEN_KEY))
                // The older store already recorded a success after the server's answer, so the
                // answer no longer proves that the value is current.
                assertEquals(true, database.status(WRITTEN_KEY)?.durablyStale)
                assertEquals(emptyList(), atomic.pending(WRITTEN_KEY))
                assertEquals(1, server.pushes)
            } finally {
                atomic.close()
            }
        } finally {
            driver.close()
        }
    }

    @Test
    fun requireAtomicAcknowledgement_rejectsEverySetupThatCannotShareATransaction() {
        val database = AckDatabase(freshJournalHarness().driver)
        val other = AckDatabase(freshJournalHarness().driver)
        val server = AckServer(ServerAnswer.SAME_KEY)
        val mutators = ackMutators()
        try {
            val rejected =
                mapOf<String, () -> MutationStore<AckKey, String>>(
                    "another driver for the source" to {
                        openAckStore(database, server, mutators, sourceOfTruth = other.sourceOfTruth)
                    },
                    "another driver for the bookkeeper" to {
                        openAckStore(database, server, mutators, bookkeeper = other.bookkeeper)
                    },
                    "another driver for the journal" to {
                        openAckStore(database, server, mutators, journal = other.journal)
                    },
                    "a journal in memory" to {
                        openAckStore(database, server, mutators, journal = InMemoryMutationJournalStorage())
                    },
                    "a custom source" to {
                        openAckStore(
                            database,
                            server,
                            mutators,
                            sourceOfTruth =
                                object :
                                    SourceOfTruth<AckKey, String> by database.sourceOfTruth {},
                        )
                    },
                    "a custom bookkeeper" to {
                        openAckStore(
                            database,
                            server,
                            mutators,
                            bookkeeper = SeparateBookkeeper(database.bookkeeper),
                        )
                    },
                )
            rejected.forEach { (setup, open) ->
                val failure = assertFailsWith<IllegalArgumentException>(setup) { open().close() }
                assertTrue(
                    failure.message.orEmpty().contains("requireAtomicAcknowledgement()"),
                    "$setup: ${failure.message}",
                )
            }
            // A rejected setup releases the journal, so the correct one can open it.
            openAckStore(database, server, mutators).close()
        } finally {
            database.driver.close()
            other.driver.close()
        }
    }

    @Test
    fun separateDrivers_stillAcknowledgeWithoutTheRequirement() = runTest(timeout = 25.seconds) {
        val database = AckDatabase(freshJournalHarness().driver)
        val other = AckDatabase(freshJournalHarness().driver)
        val server = AckServer(ServerAnswer.SAME_KEY)
        val mutators = ackMutators()
        val store =
            openAckStore(
                database,
                server,
                mutators,
                requireAtomic = false,
                journal = other.journal,
            )
        try {
            store.mutate(WRITTEN_KEY, mutators.set, "mine")
            store.drain(WRITTEN_KEY)
            assertEquals("accepted-1", database.value(WRITTEN_KEY))
            assertEquals(emptyList(), store.pending(WRITTEN_KEY))
        } finally {
            store.close()
            database.driver.close()
            other.driver.close()
        }
    }

    @Test
    fun joinTransaction_withoutAnOpenTransaction_fails() {
        val database = AckDatabase(freshJournalHarness().driver)
        try {
            assertFailsWith<IllegalStateException> { database.journal.joinForTest { } }
        } finally {
            database.driver.close()
        }
    }
}

/** Hides the wrapped bookkeeper's ability to share a transaction. */
private class SeparateBookkeeper(
    delegate: Bookkeeper,
) : Bookkeeper by delegate

private class AckTest(
    val scope: TestScope,
    val driver: SteppingDriver,
    val database: AckDatabase,
    val server: AckServer,
    val mutators: AckMutators,
    val store: MutationStore<AckKey, String>,
    val events: MutableList<MutationEvent>,
) {
    /** Observes steps on the driver from the moment the server's answer is saved. */
    fun onAcknowledgementStep(observe: (Step) -> Unit) {
        var answerSaved = false
        driver.onStep = { step ->
            if (answerSaved) observe(step)
            if (step is Step.StatementDone && step.sql.startsWith("INSERT INTO store6_mutation_ack")) {
                answerSaved = true
            }
        }
    }

    fun adoptions(): Int {
        // The drain can return before the event collector runs.
        scope.testScheduler.runCurrent()
        return events.count { event -> event is MutationAdopted }
    }

    suspend fun assertAdoptedOnce() {
        assertEquals("accepted-1", database.value(WRITTEN_KEY))
        assertEquals("accepted-etag", database.status(WRITTEN_KEY)?.meta?.etag)
        assertEquals(false, database.status(WRITTEN_KEY)?.durablyStale)
        assertEquals(1, server.pushes)
        assertEquals(1, adoptions())
        assertEquals(emptyList(), store.pending(WRITTEN_KEY))
    }

    fun collectValues(key: AckKey): ValueRecorder {
        val recorder = ValueRecorder()
        scope.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.stream(key, Freshness.LocalOnly).collect { result ->
                if (result is StoreResult.Data) recorder.values.send(result.value)
            }
        }
        return recorder
    }
}

private class ValueRecorder {
    val values = Channel<String>(Channel.UNLIMITED)
    val seen = mutableListOf<String>()

    suspend fun await(expected: String) {
        while (seen.lastOrNull() != expected) seen += values.receive()
    }
}

private fun List<String>.distinctRuns(): List<String> =
    filterIndexed { index, value -> index == 0 || this[index - 1] != value }

private fun String.changesItem(): Boolean =
    startsWith("INSERT OR REPLACE INTO item") || startsWith("DELETE FROM item")

@OptIn(org.mobilenativefoundation.store6.core.InternalStoreApi::class)
private fun SqlDelightMutationJournalStorage.joinForTest(block: () -> Unit) =
    joinTransaction { block() }

private fun ackTest(
    answer: ServerAnswer = ServerAnswer.SAME_KEY,
    block: suspend AckTest.() -> Unit,
) =
    runTest(timeout = 25.seconds) {
        val driver = SteppingDriver(freshJournalHarness().driver)
        val database = AckDatabase(driver)
        val server = AckServer(answer)
        val mutators = ackMutators()
        val store = openAckStore(database, server, mutators)
        val events = mutableListOf<MutationEvent>()
        val collector =
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.events.collect { event -> events += event }
            }
        try {
            store.get(WRITTEN_KEY, Freshness.MustBeFresh)
            AckTest(this, driver, database, server, mutators, store, events).block()
        } finally {
            driver.onStep = {}
            collector.cancelAndJoin()
            store.close()
            driver.close()
        }
    }
