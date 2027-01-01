@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase as StoredPhase
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * The process stops while a drain prepares a delete for `x`. Two earlier writes for `q` then make
 * the server redirect `q` to `x`, and `x` to `y`.
 */
class MutationPreparedWriteBehindRedirectTest {
    @Test
    fun writeInterruptedBeforeItWasSent_isSentForTheRedirectedKey() = runTest {
        val fixture = PreparedWriteFixture()
        val journal = FailPointJournalStorage(fixture.storage)
        val first = fixture.open(journal)
        fixture.enqueue(first)
        journal.armKillBeforeCommit(
            predicate = { before, after ->
                before.phase == StoredPhase.READY && after.phase == StoredPhase.INFLIGHT
            },
        )
        assertFailsWith<FailPointProcessDeathException> { first.drain(key("x")) }
        first.close()

        val second = fixture.open(journal)
        second.drain(key("q"))
        second.drain()

        assertEquals(listOf("q set", "x set", "y delete", "z set"), fixture.pushes)
        assertEquals(emptyList(), second.pendingWrites())
        assertEquals(emptyList(), second.deadLetters())
        second.close()
    }

    @Test
    fun preparedWrite_isSavedAsInflightInTheSameTransaction() = runTest {
        val fixture = PreparedWriteFixture()
        val journal = FailPointJournalStorage(fixture.storage)
        val first = fixture.open(journal)
        fixture.enqueue(first)
        journal.armKillAfterCommit(
            predicate = { before, after ->
                before.phase == StoredPhase.UNPREPARED && after.phase == StoredPhase.READY
            },
        )
        assertFailsWith<FailPointProcessDeathException> { first.drain(key("x")) }
        assertEquals(StoredPhase.INFLIGHT, fixture.deleteExecution().phase)
        first.close()

        // The delete owns the namespace, so the writes that would redirect its key wait for it.
        val second = fixture.open(journal)
        second.drain(key("q"))
        assertEquals(emptyList(), fixture.pushes)
        second.drain()
        second.drain()

        assertEquals(setOf("x delete", "z set", "q set", "x set"), fixture.pushes.toSet())
        assertEquals("x delete", fixture.pushes.first())
        assertEquals(emptyList(), second.pendingWrites())
        assertEquals(emptyList(), second.deadLetters())
        second.close()
    }

    @Test
    fun readyWriteFromAnEarlierVersion_parksAndUnblocksItsNamespace() = runTest {
        val fixture = PreparedWriteFixture()
        fixture.prepareDeleteLikeAnEarlierVersion()

        val store = fixture.open()
        store.drain(key("q"))

        assertDeleteIsParked(fixture, store)
        store.close()
    }

    @Test
    fun inflightWriteBlockedByAnEarlierVersion_parksAndUnblocksItsNamespace() = runTest {
        val fixture = PreparedWriteFixture()
        fixture.prepareDeleteLikeAnEarlierVersion()
        // An earlier version stopped here: it redirected the key, saved INFLIGHT, and threw.
        val stop = FailPointJournalStorage(fixture.storage)
        val first = fixture.open(stop)
        stop.armKillBeforeCommit(
            predicate = { _, after ->
                after.clientSequence == DELETE_SEQUENCE && after.phase == StoredPhase.PARKED
            },
        )
        assertFailsWith<FailPointProcessDeathException> { first.drain(key("q")) }
        first.close()
        fixture.storage.transaction { transaction ->
            val ready = transaction.deleteExecution()
            assertEquals(StoredPhase.READY, ready.phase)
            transaction.advanceExecution(
                MutationExecutionRecord(
                    clientId = ready.clientId,
                    clientSequence = ready.clientSequence,
                    phase = StoredPhase.INFLIGHT,
                    currentGeneration = ready.currentGeneration,
                    attempt = ready.attempt,
                    lastAttemptAt = ready.lastAttemptAt,
                    activeFailureId = null,
                    retiredAt = null,
                ),
            )
        }

        val second = fixture.open()
        second.drain()

        assertDeleteIsParked(fixture, second)
        second.close()
    }

    /** The delete was not sent, the other namespace drains, and a requeue sends the delete for `y`. */
    private suspend fun assertDeleteIsParked(
        fixture: PreparedWriteFixture,
        store: MutationStore<MutationsTestKey, String>,
    ) {
        store.drain()
        assertEquals(listOf("q set", "x set", "z set"), fixture.pushes)
        assertEquals(emptyList(), store.pendingWrites())
        val dead = store.deadLetters().single()
        assertEquals("y", dead.canonicalId)
        assertEquals(MutationFailureKind.IDENTITY, dead.failure.kind)
        assertEquals("attempt-key-redirected", dead.failure.detail)

        assertNotNull(store.requeueDeadLetter(dead.mutationId, allowDuplicate = true))
        store.drain()
        assertEquals("y delete", fixture.pushes.last())
        assertEquals(emptyList(), store.pendingWrites())
        assertEquals(emptyList(), store.deadLetters())
    }
}

private const val DELETE_SEQUENCE: Long = 3L

private class PreparedWriteFixture {
    val storage = InMemoryMutationJournalStorage()
    val pushes = mutableListOf<String>()

    private val redirects = mapOf("q" to "x", "x" to "y")
    private val backend = FakeBackend()
    private val server =
        object : MutationServer<MutationsTestKey, String> by backend {
            override suspend fun push(
                request: MutationPush<MutationsTestKey, String>,
            ): MutationAck<MutationsTestKey, String> {
                val kind = if (request.mine is MutationPresence.Present) "set" else "delete"
                pushes += "${request.key.canonicalId()} $kind"
                return backend.push(request)
            }
        }
    private lateinit var set: MutatorRef<MutationsTestKey, String, String>
    private lateinit var delete: MutatorRef<MutationsTestKey, String, Unit>
    private val registry =
        mutatorRegistry<MutationsTestKey, String> {
            set =
                upsert("set", 1, FixtureStringArgsCodec, noStales()) { _, value ->
                    MutationPresence.Present(value)
                }
            delete = delete(id = "delete", stales = noStales())
        }

    init {
        backend.pushBehavior = { pushed, value ->
            MutationPresentAck(value, null, redirects[pushed.canonicalId()]?.let { key(it) })
        }
    }

    fun open(journal: MutationJournalStorage = storage): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = server,
            keyResolver = MutationKeyResolver { key(it.canonicalId, it.namespace) },
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            fetcherOfResult(backend::loadResult)
            journalStorage(journal)
        }

    suspend fun enqueue(store: MutationStore<MutationsTestKey, String>) {
        store.mutate(key("q"), set, "a")
        store.mutate(key("q"), set, "b")
        store.mutate(key("x"), delete, Unit)
        store.mutate(key("z", namespace = "docs"), set, "unrelated")
    }

    /** Leaves the delete `READY`, as versions did that saved `READY` and `INFLIGHT` separately. */
    suspend fun prepareDeleteLikeAnEarlierVersion() {
        val store = open(StopAfterReadyJournalStorage(storage))
        enqueue(store)
        assertFailsWith<CancellationException> { store.drain(key("x")) }
        store.close()
        assertEquals(StoredPhase.READY, deleteExecution().phase)
    }

    suspend fun deleteExecution(): MutationExecutionRecord =
        storage.transaction { transaction -> transaction.deleteExecution() }
}

/** Commits `READY` without `INFLIGHT`, and then stops the drain. */
private class StopAfterReadyJournalStorage(
    private val delegate: MutationJournalStorage,
) : MutationJournalStorage {
    override suspend fun <R> transaction(block: (MutationJournalTransaction) -> R): R {
        var stopped = false
        val result =
            delegate.transaction { transaction ->
                block(
                    object : MutationJournalTransaction by transaction {
                        override fun advanceExecution(record: MutationExecutionRecord) {
                            if (record.phase == StoredPhase.INFLIGHT) {
                                stopped = true
                            } else {
                                transaction.advanceExecution(record)
                            }
                        }
                    },
                )
            }
        if (stopped) throw CancellationException("Stopped after READY was saved.")
        return result
    }
}

private fun MutationJournalTransaction.deleteExecution(): MutationExecutionRecord =
    clients().single().let { client ->
        executions(client.clientId).single { it.clientSequence == DELETE_SEQUENCE }
    }

private fun key(
    id: String,
    namespace: String = "notes",
): MutationsTestKey = MutationsTestKey(id, StoreNamespace(namespace))

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
