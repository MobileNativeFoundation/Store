@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest as coroutineRunTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Origin
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase as StoredExecutionPhase
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `discardDeadLetter`, `requeueDeadLetter`, and `DeadLetter.acceptance`. */
class MutationDeadLetterActionsTest {
    @Test
    fun discard_removesTheWriteAndReleasesTheRetirementPrefix() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture)
        store.mutate(fixture.key, fixture.set, "second")
        store.drain()
        assertEquals(emptyList(), fixture.backend.retirementRequests)

        assertTrue(store.discardDeadLetter(parkedId))

        assertEquals(emptyList(), store.deadLetters())
        assertEquals(listOf("second"), fixture.backend.pushedValues)
        store.drain()
        assertEquals(
            listOf(2L),
            fixture.backend.retirementRequests.map(MutationRetirement::retiredThroughSequence),
        )
        fixture.journal.transaction { transaction ->
            assertEquals(emptyList(), transaction.intents(DIRECT_CONSTRUCTION_CLIENT_ID))
            assertEquals(emptyList(), transaction.executions(DIRECT_CONSTRUCTION_CLIENT_ID))
            assertEquals(emptyList(), transaction.failures(DIRECT_CONSTRUCTION_CLIENT_ID))
        }
        store.close()

        val reopened = fixture.open()
        assertEquals(emptyList(), reopened.deadLetters())
        assertEquals(emptyList(), reopened.pendingWrites())
        reopened.close()
    }

    @Test
    fun discardBehindAnEarlierWrite_releasesThePrefixAfterReopen() = runTest {
        val fixture = DeadLetterFixture()
        val first = fixture.open()
        val earlier = key("earlier", namespace = "other")
        fixture.backend.offline = true
        first.mutate(earlier, fixture.set, "earlier")
        val parkedId = first.parkBeforeSending(fixture)
        assertTrue(first.discardDeadLetter(parkedId))
        first.close()

        val second = fixture.open()
        fixture.backend.offline = false
        second.drain(overrideBackoff = true)

        assertEquals(listOf("earlier"), fixture.backend.pushedValues)
        assertEquals(
            listOf(2L),
            fixture.backend.retirementRequests.map(MutationRetirement::retiredThroughSequence),
        )
        second.close()
    }

    @Test
    fun actionsOnAnIdWithoutADeadLetter_changeNothing() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val queuedId = store.mutate(fixture.key, fixture.set, "queued")
        val parkedId = store.parkBeforeSending(fixture, key("other"))

        assertFalse(store.discardDeadLetter("mutation-99"))
        assertNull(store.requeueDeadLetter("mutation-99"))
        assertFalse(store.discardDeadLetter(queuedId))
        assertNull(store.requeueDeadLetter(queuedId))
        assertEquals(listOf(queuedId), store.pendingWrites().map(PendingIntent::mutationId))

        assertTrue(store.discardDeadLetter(parkedId))
        assertFalse(store.discardDeadLetter(parkedId))
        assertNull(store.requeueDeadLetter(parkedId))
        store.close()
    }

    @Test
    fun requeue_sendsAWriteThatWasNeverSentAfterNewerWrites() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture, value = "old")
        assertEquals(
            MutationAcceptance.NOT_ACCEPTED,
            store.deadLetters().single().acceptance,
        )
        val newerId = store.mutate(fixture.key, fixture.set, "newer")

        val requeuedId = assertNotNull(store.requeueDeadLetter(parkedId))

        assertNotEquals(parkedId, requeuedId)
        assertEquals(emptyList(), store.deadLetters())
        assertEquals(
            listOf(newerId, requeuedId),
            store.pending(fixture.key).map(PendingIntent::mutationId),
        )
        store.drain()
        assertEquals(listOf("newer", "old"), fixture.backend.pushedValues)
        assertEquals(
            listOf("client-0:2:g1", "client-0:3:g1"),
            fixture.backend.receivedIdempotencyKeys,
        )
        assertEquals(emptyList(), store.pendingWrites())
        assertEquals(3L, fixture.backend.retirementRequests.last().retiredThroughSequence)
        store.close()
    }

    @Test
    fun drainThatReactsToTheEnqueueEvent_sendsTheRequeuedWrite() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture, value = "old")
        val drain =
            backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
                store.events.first { event -> event is MutationEnqueued }
                store.drain()
            }

        assertNotNull(store.requeueDeadLetter(parkedId))
        drain.await()

        assertEquals(listOf("old"), fixture.backend.pushedValues)
        store.close()
    }

    @Test
    fun requeuedWrite_showsItsOptimisticValueAgain() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture, value = "optimistic")
        val emissions = Channel<StoreResult<String>>(Channel.UNLIMITED)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.stream(fixture.key, Freshness.LocalOnly).collect(emissions::send)
        }
        store.mutate(fixture.key, fixture.set, "newer")
        assertEquals("newer", emissions.receiveOverlayValue())
        // The stream works on another dispatcher. Real time lets it settle, so that only the
        // requeue can make it show the old write.
        withContext(Dispatchers.Default) { delay(100) }

        store.requeueDeadLetter(parkedId)

        assertEquals("optimistic", emissions.receiveOverlayValue())
        store.close()
    }

    @Test
    fun requeuedWrite_survivesReopen() = runTest {
        val fixture = DeadLetterFixture()
        val first = fixture.open()
        val parkedId = first.parkBeforeSending(fixture, value = "old")
        val requeuedId = first.requeueDeadLetter(parkedId)
        first.close()

        val second = fixture.open()
        assertEquals(emptyList(), second.deadLetters())
        assertEquals(listOf(requeuedId), second.pendingWrites().map(PendingIntent::mutationId))
        second.drain()
        assertEquals(listOf("old"), fixture.backend.pushedValues)
        assertEquals(2L, fixture.backend.retirementRequests.last().retiredThroughSequence)
        second.close()
    }

    @Test
    fun repeatedConflicts_areNotAcceptedAndCanBeRequeued() = runTest {
        val fixture = DeadLetterFixture()
        fixture.backend.pushBehavior = { _, _ ->
            throw StoreResults.exception(StoreResults.conflict(null, "conflict"), null)
        }
        val store = fixture.open()
        val parkedId = store.mutate(fixture.key, fixture.set, "mine")
        repeat(3) { store.drain(fixture.key) }
        val letter = store.deadLetters().single()
        assertEquals("conflict-unchanged-bound", letter.failure.detail)
        assertEquals(3, letter.generation)
        assertEquals(MutationAcceptance.NOT_ACCEPTED, letter.acceptance)
        fixture.backend.pushBehavior = { _, value -> MutationPresentAck(value, null, null) }

        assertNotNull(store.requeueDeadLetter(parkedId))
        store.drain()

        val push = fixture.backend.receivedPushes.last()
        assertEquals("client-0:2:g1", push.idempotencyKey)
        assertEquals(1, push.generation)
        assertEquals(emptyList(), store.pendingWrites())
        assertEquals(emptyList(), store.deadLetters())
        store.close()
    }

    @Test
    fun acceptedWrite_isNeverRequeued() = runTest {
        val fixture = DeadLetterFixture()
        fixture.backend.pushBehavior = { _, _ -> MutationPresentAck(UNENCODABLE, null, null) }
        val store = fixture.open()
        val parkedId = store.mutate(fixture.key, fixture.set, "value")
        store.drain()
        assertEquals(MutationAcceptance.ACCEPTED, store.deadLetters().single().acceptance)

        assertFailsWith<IllegalStateException> { store.requeueDeadLetter(parkedId) }
        assertFailsWith<IllegalStateException> {
            store.requeueDeadLetter(parkedId, allowDuplicate = true)
        }

        assertEquals(parkedId, store.deadLetters().single().mutationId)
        assertEquals(emptyList(), store.pendingWrites())
        assertTrue(store.discardDeadLetter(parkedId))
        store.close()
    }

    @Test
    fun rejectedRedirect_isAccepted() = runTest {
        val fixture = DeadLetterFixture()
        fixture.backend.pushBehavior = { _, value ->
            MutationPresentAck(value, null, key("entity", namespace = "elsewhere"))
        }
        val store = fixture.open()
        store.mutate(fixture.key, fixture.set, "value")
        store.drain()

        val letter = store.deadLetters().single()
        assertEquals(MutationFailureKind.PROTOCOL, letter.failure.kind)
        assertEquals(MutationAcceptance.ACCEPTED, letter.acceptance)
        store.close()
    }

    @Test
    fun writeWithoutAnAnswer_isRequeuedOnlyWhenDuplicatesAreAllowed() = runTest {
        val fixture = DeadLetterFixture()
        val first = fixture.open()
        val parkedId = first.mutate(fixture.key, fixture.set, "value")
        fixture.backend.offline = true
        first.drain()
        fixture.backend.offline = false
        fixture.undecodable = "value"
        first.drain(overrideBackoff = true)
        assertEquals(MutationAcceptance.UNKNOWN, first.deadLetters().single().acceptance)
        first.close()

        val second = fixture.open()
        assertEquals(MutationAcceptance.UNKNOWN, second.deadLetters().single().acceptance)
        assertFailsWith<IllegalStateException> { second.requeueDeadLetter(parkedId) }
        assertEquals(parkedId, second.deadLetters().single().mutationId)
        fixture.undecodable = null

        assertNotNull(second.requeueDeadLetter(parkedId, allowDuplicate = true))
        second.drain()

        assertEquals(listOf("value"), fixture.backend.pushedValues)
        assertEquals(emptyList(), second.deadLetters())
        assertEquals(emptyList(), second.pendingWrites())
        second.close()
    }

    @Test
    fun requeueWithoutTheMutator_failsUntilTheMutatorReturns() = runTest {
        val fixture = DeadLetterFixture()
        val first = fixture.open()
        val parkedId = first.mutate(fixture.key, fixture.set, "value")
        first.close()

        val withoutMutator = fixture.open(registry = mutatorRegistry {})
        withoutMutator.drain()
        assertEquals(
            MutationAcceptance.NOT_ACCEPTED,
            withoutMutator.deadLetters().single().acceptance,
        )
        assertFailsWith<IllegalStateException> { withoutMutator.requeueDeadLetter(parkedId) }
        assertEquals(parkedId, withoutMutator.deadLetters().single().mutationId)
        withoutMutator.close()

        val restored = fixture.open()
        assertNotNull(restored.requeueDeadLetter(parkedId))
        restored.drain()
        assertEquals(listOf("value"), fixture.backend.pushedValues)
        restored.close()
    }

    @Test
    fun requeueWithUndecodableArguments_failsAndKeepsTheDeadLetter() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture, value = "value")
        fixture.undecodableArgs = "value"

        val failure = assertFailsWith<IllegalStateException> { store.requeueDeadLetter(parkedId) }

        assertEquals("args can't be decoded", failure.cause?.message)
        assertEquals(parkedId, store.deadLetters().single().mutationId)
        assertEquals(emptyList(), store.pendingWrites())
        store.close()
    }

    @Test
    fun requeue_followsARedirectOfItsKey() = runTest {
        val fixture = DeadLetterFixture()
        val provisional = key("provisional")
        val canonical = key("canonical")
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture, provisional, value = "old")
        fixture.backend.pushBehavior = { pushed, value ->
            MutationPresentAck(
                value,
                null,
                canonical.takeIf { pushed.canonicalId() == "provisional" },
            )
        }
        store.mutate(provisional, fixture.set, "newer")
        store.drain()

        store.requeueDeadLetter(parkedId)
        store.drain()

        assertEquals(
            listOf("provisional", "canonical"),
            fixture.backend.receivedPushes.map { push -> push.identity.canonicalId },
        )
        assertEquals(emptyList(), store.pendingWrites())
        store.close()
    }

    @Test
    fun requeue_appliesAfterTheKeyWasDeleted() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture, value = "old")
        store.mutate(fixture.key, fixture.delete, Unit)
        store.drain()

        store.requeueDeadLetter(parkedId)
        store.drain()

        assertEquals(listOf("old"), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        assertEquals("old", store.get(fixture.key, Freshness.LocalOnly))
        store.close()
    }

    @Test
    fun failedTransaction_leavesTheDeadLetterAndTheQueueUnchanged() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture, value = "value")

        fixture.journal.failNextRemoval = true
        assertFailsWith<RemovalFailure> { store.requeueDeadLetter(parkedId) }
        fixture.journal.failNextRemoval = true
        assertFailsWith<RemovalFailure> { store.discardDeadLetter(parkedId) }
        assertEquals(parkedId, store.deadLetters().single().mutationId)
        assertEquals(emptyList(), store.pendingWrites())

        assertNotNull(store.requeueDeadLetter(parkedId))
        store.drain()
        assertEquals(listOf("value"), fixture.backend.pushedValues)
        store.close()
    }

    @Test
    fun concurrentActions_haveOneWinner() = runTest {
        val requeues = List(3) { true }
        val discards = List(3) { false }
        for (actions in listOf(requeues, discards, requeues + discards)) {
            val fixture = DeadLetterFixture()
            val store = fixture.open()
            val parkedId = store.parkBeforeSending(fixture)

            val outcomes =
                actions.map { requeue ->
                    async {
                        if (requeue) {
                            store.requeueDeadLetter(parkedId) != null
                        } else {
                            store.discardDeadLetter(parkedId)
                        }
                    }
                }.awaitAll()

            assertEquals(1, outcomes.count { it })
            assertEquals(emptyList(), store.deadLetters())
            val requeueWon = actions[outcomes.indexOf(true)]
            assertEquals(if (requeueWon) 1 else 0, store.pendingWrites().size)
            store.close()
        }
    }

    @Test
    fun cancelledRequeue_isCompleteOrLeavesTheDeadLetter() = runTest {
        repeat(8) { steps ->
            val fixture = DeadLetterFixture()
            val store = fixture.open()
            val parkedId = store.parkBeforeSending(fixture)

            val requeue = launch(start = CoroutineStart.UNDISPATCHED) { store.requeueDeadLetter(parkedId) }
            repeat(steps) { yield() }
            requeue.cancelAndJoin()

            assertEquals(1, store.deadLetters().size + store.pendingWrites().size)
            store.close()
        }
    }

    @Test
    fun actions_publishEvents() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val events = mutableListOf<MutationEvent>()
        val requeueFirst = store.parkBeforeSending(fixture)
        val discardSecond = store.parkBeforeSending(fixture)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.events.collect { event -> events += event }
        }

        val requeuedId = store.requeueDeadLetter(requeueFirst)
        store.discardDeadLetter(discardSecond)
        testScheduler.runCurrent()

        assertEquals(3, events.size)
        val replaced = events[0] as MutationDiscarded
        assertEquals(requeueFirst, replaced.mutationId)
        assertEquals(requeuedId, replaced.requeuedAs)
        assertEquals("entity", replaced.identity.canonicalId)
        assertEquals(0, replaced.generation)
        val enqueued = events[1] as MutationEnqueued
        assertEquals(requeuedId, enqueued.mutationId)
        assertEquals(3L, enqueued.clientSequence)
        val discarded = events[2] as MutationDiscarded
        assertEquals(discardSecond, discarded.mutationId)
        assertNull(discarded.requeuedAs)
        store.close()
    }

    @Test
    fun closedStore_rejectsBothActions() = runTest {
        val fixture = DeadLetterFixture()
        val store = fixture.open()
        val parkedId = store.parkBeforeSending(fixture)
        store.close()

        assertFailsWith<IllegalStateException> { store.discardDeadLetter(parkedId) }
        assertFailsWith<IllegalStateException> { store.requeueDeadLetter(parkedId) }
        val executions =
            fixture.journal.transaction { it.executions(DIRECT_CONSTRUCTION_CLIENT_ID) }
        assertEquals(
            listOf(StoredExecutionPhase.PARKED),
            executions.map(MutationExecutionRecord::phase),
        )
    }
}

private const val UNENCODABLE: String = "unencodable"

private fun key(
    id: String,
    namespace: String = "mutations",
): MutationsTestKey = MutationsTestKey(id, StoreNamespace(namespace))

/** Parks one write with a projection that throws before the first push. */
private suspend fun MutationStore<MutationsTestKey, String>.parkBeforeSending(
    fixture: DeadLetterFixture,
    key: MutationsTestKey = fixture.key,
    value: String = "value",
): String {
    val mutationId = mutate(key, fixture.set, value)
    fixture.projectionFails = true
    drain(key)
    fixture.projectionFails = false
    assertTrue(deadLetters().any { letter -> letter.mutationId == mutationId })
    return mutationId
}

private suspend fun Channel<StoreResult<String>>.receiveOverlayValue(): String {
    while (true) {
        val result = receive()
        if (result is StoreResult.Data && result.origin == Origin.OVERLAY) return result.value
    }
}

private class RemovalFailure : Exception("removal failed")

/** Suspends before each transaction, and can fail one after it has removed a parked intent. */
private class RemovalFailingStorage : MutationJournalStorage {
    private val delegate = InMemoryMutationJournalStorage()
    var failNextRemoval: Boolean = false

    override suspend fun <R> transaction(block: (MutationJournalTransaction) -> R): R {
        yield()
        return delegate.transaction { transaction ->
            var removed = false
            val result =
                block(
                    object : MutationJournalTransaction by transaction {
                        override fun removeParkedIntent(
                            clientId: String,
                            clientSequence: Long,
                        ) {
                            transaction.removeParkedIntent(clientId, clientSequence)
                            removed = true
                        }
                    },
                )
            if (removed && failNextRemoval) {
                failNextRemoval = false
                throw RemovalFailure()
            }
            result
        }
    }
}

private class DeadLetterFixture {
    val key: MutationsTestKey = key("entity")
    val backend = FakeBackend()
    val journal = RemovalFailingStorage()
    var projectionFails: Boolean = false
    var undecodable: String? = null
    var undecodableArgs: String? = null

    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    lateinit var delete: MutatorRef<MutationsTestKey, String, Unit>

    private val argsCodec =
        object : MutationCodec<String> {
            override fun encode(value: String): ByteArray = value.encodeToByteArray()

            override fun decode(
                version: Int,
                bytes: ByteArray,
            ): String =
                bytes.decodeToString().also { value ->
                    check(value != undecodableArgs) { "args can't be decoded" }
                }
        }
    private val valueCodec =
        object : MutationCodec<String> {
            override fun encode(value: String): ByteArray {
                check(value != UNENCODABLE) { "value can't be encoded" }
                return value.encodeToByteArray()
            }

            override fun decode(
                version: Int,
                bytes: ByteArray,
            ): String =
                bytes.decodeToString().also { value ->
                    check(value != undecodable) { "value can't be decoded" }
                }
        }
    private val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            set =
                upsert(
                    id = "set",
                    version = 1,
                    codec = argsCodec,
                    stales = noStales(),
                ) { _, value ->
                    check(!projectionFails) { "projection failed" }
                    MutationPresence.Present(value)
                }
            delete = delete(id = "delete", stales = noStales())
        }

    fun open(
        registry: MutatorRegistry<MutationsTestKey, String> = this.registry,
    ): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver =
                MutationKeyResolver { identity -> key(identity.canonicalId, identity.namespace) },
            valueCodecVersion = 1,
            valueCodec = valueCodec,
        ) {
            clientId(DIRECT_CONSTRUCTION_CLIENT_ID)
            fetcherOfResult(backend::loadResult)
            journalStorage(journal)
            conflicts { merge { _, mine, _ -> MutationConflictResolution.Retry(mine) } }
        }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
