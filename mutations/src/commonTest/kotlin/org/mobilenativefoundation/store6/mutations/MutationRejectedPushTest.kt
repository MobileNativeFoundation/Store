@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import app.cash.turbine.test
import app.cash.turbine.withTurbineTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase as StoredExecutionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/** [MutationServer.push] throws a [MutationRejectedException]. */
class MutationRejectedPushTest {
    @Test
    fun oneDrain_parksTheWriteAndSendsTheLaterWritesInTheNamespace() = runTest {
        val fixture = RejectedPushFixture(this)
        val store = fixture.open()
        val events = mutableListOf<MutationEvent>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.events.collect { event -> events += event }
        }
        val parkedId = store.mutate(fixture.key, fixture.set, REFUSED)
        store.mutate(fixture.key, fixture.set, "second")
        store.mutate(MutationsTestKey("other"), fixture.set, "third")

        store.drain()

        assertEquals(listOf(REFUSED, "second", "third"), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        store.assertDeadLetter(parkedId)
        testScheduler.runCurrent()
        val parked = events.filterIsInstance<MutationParked>().single()
        assertEquals(parkedId, parked.mutationId)
        assertEquals(MutationFailureKind.REJECTED, parked.failure.kind)
        assertEquals(emptyList(), events.filterIsInstance<MutationFailed>())
        store.close()
    }

    @Test
    fun refusedWrite_isNoLongerShown() = runTest {
        val fixture = RejectedPushFixture(this)
        val store = fixture.open()
        store.stream(fixture.key).test {
            assertEquals("base", awaitConfirmed().value)
            store.mutate(fixture.key, fixture.set, REFUSED)
            assertEquals(REFUSED, awaitData().value)

            store.drain()

            assertEquals("base", awaitData().value)
            cancelAndIgnoreRemainingEvents()
        }
        store.close()
    }

    @Test
    fun refusedDelete_keepsTheValue() = runTest {
        val fixture = RejectedPushFixture(this)
        fixture.backend.absentPushBehavior = { throw refusal() }
        val store = fixture.open()
        store.get(fixture.key)
        val parkedId = store.mutate(fixture.key, fixture.delete, Unit)

        store.drain()

        store.assertDeadLetter(parkedId)
        assertEquals("base", store.get(fixture.key, Freshness.LocalOnly))
        store.close()
    }

    @Test
    fun refusalAfterAFailedAttempt_isNotAccepted() = runTest {
        val fixture = RejectedPushFixture(this)
        val store = fixture.open()
        val parkedId = store.mutate(fixture.key, fixture.set, REFUSED)
        fixture.backend.offline = true
        store.drain()
        fixture.backend.offline = false

        store.drain(overrideBackoff = true)

        store.assertDeadLetter(parkedId, attempts = 2)
        store.close()
    }

    @Test
    fun refusalOfAWriteThatBlockedItsNamespace_freesTheOtherKeysForTheNextDrain() = runTest {
        val fixture = RejectedPushFixture(this)
        val store = fixture.open()
        val parkedId = store.mutate(fixture.key, fixture.set, REFUSED)
        store.mutate(MutationsTestKey("other"), fixture.set, "other")
        fixture.backend.offline = true
        store.drain()
        fixture.backend.offline = false

        store.drain(overrideBackoff = true)
        assertEquals(listOf(REFUSED), fixture.backend.pushedValues)

        store.drain()
        assertEquals(listOf(REFUSED, "other"), fixture.backend.pushedValues)
        store.assertDeadLetter(parkedId, attempts = 2)
        store.close()
    }

    @Test
    fun refusalOnARedirectedKey_parksTheWriteUnderTheNewKey() = runTest {
        val fixture = RejectedPushFixture(this)
        val target = MutationsTestKey("canonical")
        fixture.backend.pushBehavior = { key, value ->
            if (value == REFUSED) throw refusal()
            MutationPresentAck(value, null, target.takeIf { key.canonicalId() == "entity" })
        }
        val store = fixture.open()
        store.mutate(fixture.key, fixture.set, "first")
        store.drain()
        val parkedId = store.mutate(fixture.key, fixture.set, REFUSED)
        store.mutate(fixture.key, fixture.set, "third")

        store.drain()

        assertEquals(listOf("first", REFUSED, "third"), fixture.backend.pushedValues)
        store.assertDeadLetter(parkedId, canonicalId = target.canonicalId())
        assertEquals("third", store.get(target, Freshness.LocalOnly))
        store.close()
    }

    @Test
    fun cancelledDrain_keepsTheRefusal() = runTest {
        val fixture = RejectedPushFixture(this)
        val pushing = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        fixture.backend.pushBehavior = { _, _ ->
            pushing.complete(Unit)
            withContext(NonCancellable) { cancelled.await() }
            throw refusal()
        }
        val store = fixture.open()
        val parkedId = store.mutate(fixture.key, fixture.set, REFUSED)
        val drain = launch { store.drain() }
        pushing.await()

        drain.cancel()
        cancelled.complete(Unit)
        drain.join()

        store.assertDeadLetter(parkedId)
        store.close()
    }

    @Test
    fun refusalAfterAConflict_parksTheNewGeneration() = runTest {
        val fixture = RejectedPushFixture(this)
        fixture.backend.pushBehavior = { _, _ ->
            if (fixture.backend.receivedPushes.size == 1) {
                throw StoreResults.exception(StoreResults.conflict(null, "changed"), null)
            }
            throw refusal()
        }
        val store = fixture.open()
        val parkedId = store.mutate(fixture.key, fixture.set, REFUSED)

        store.drain(fixture.key)
        store.drain(fixture.key)

        store.assertDeadLetter(parkedId, generation = 2)
        store.close()
    }

    @Test
    fun refusalThrownInAnotherContext_keepsItsKindAndMessage() = runTest {
        val fixture = RejectedPushFixture(this)
        fixture.backend.pushBehavior = { _, _ ->
            withContext(Dispatchers.Default) { throw refusal() }
        }
        val store = fixture.open()
        val parkedId = store.mutate(fixture.key, fixture.set, REFUSED)

        store.drain()

        store.assertDeadLetter(parkedId)
        store.close()
    }

    @Test
    fun failureMessage_isTheFirstLineThatIsNotBlank() = runTest {
        val fixture = RejectedPushFixture(this)
        val messages = ArrayDeque(listOf("\n \nNot allowed\nat the second line", " \n"))
        fixture.backend.pushBehavior = { _, _ ->
            throw MutationRejectedException(messages.removeFirst())
        }
        val store = fixture.open()
        repeat(2) { store.mutate(fixture.key, fixture.set, REFUSED) }

        store.drain()

        assertEquals(
            listOf("Not allowed", "The server refused the write without a message."),
            store.deadLetters().map { letter -> letter.failure.message },
        )
        store.close()
    }

    @Test
    fun reopenedStore_doesNotSendTheWriteAgainAndCanRequeueIt() = runTest {
        val fixture = RejectedPushFixture(this)
        val first = fixture.open()
        val parkedId = first.mutate(fixture.key, fixture.set, REFUSED)
        first.drain()
        first.close()

        val second = fixture.open()
        second.drain(overrideBackoff = true)
        assertEquals(1, fixture.backend.receivedPushes.size)
        second.assertDeadLetter(parkedId)

        fixture.backend.pushBehavior = { _, value -> MutationPresentAck(value, null, null) }
        assertNotNull(second.requeueDeadLetter(parkedId))
        second.drain()

        assertEquals(2, fixture.backend.receivedIdempotencyKeys.distinct().size)
        assertEquals(emptyList(), second.deadLetters())
        assertEquals(emptyList(), second.pendingWrites())
        second.close()
    }

    @Test
    fun processDeathBeforeThePark_repeatsThePushWithTheSameIdempotencyKey() = runTest {
        val fixture = RejectedPushFixture(this)
        val first = fixture.open()
        val parkedId = first.mutate(fixture.key, fixture.set, REFUSED)
        fixture.journal.armKillBeforeCommit(
            { _, after -> after.phase == StoredExecutionPhase.PARKED },
        )
        assertFailsWith<FailPointProcessDeathException> { first.drain() }
        first.close()

        val second = fixture.open()
        second.drain()

        assertEquals(2, fixture.backend.receivedIdempotencyKeys.size)
        assertEquals(1, fixture.backend.receivedIdempotencyKeys.distinct().size)
        second.assertDeadLetter(parkedId)
        second.close()
    }
}

private const val REFUSED: String = "refused"

private fun refusal(): MutationRejectedException =
    MutationRejectedException("Not allowed\nat the second line", IllegalStateException("HTTP 422"))

private suspend fun MutationStore<MutationsTestKey, String>.assertDeadLetter(
    mutationId: String,
    generation: Int = 1,
    attempts: Int = 1,
    canonicalId: String = "entity",
) {
    assertEquals(emptyList(), pendingWrites())
    val letter = deadLetters().single()
    assertEquals(mutationId, letter.mutationId)
    assertEquals(canonicalId, letter.canonicalId)
    assertEquals(generation, letter.generation)
    assertEquals(attempts, letter.attempts)
    assertEquals(MutationFailureKind.REJECTED, letter.failure.kind)
    assertEquals("push-rejected", letter.failure.detail)
    assertEquals("Not allowed", letter.failure.message)
    assertEquals(MutationAcceptance.NOT_ACCEPTED, letter.acceptance)
}

/** The backend refuses the value [REFUSED] and accepts every other value. */
private class RejectedPushFixture(
    private val scope: TestScope,
) {
    val key: MutationsTestKey = MutationsTestKey("entity")
    val backend =
        FakeBackend().apply {
            pushBehavior = { _, value ->
                if (value == REFUSED) throw refusal()
                MutationPresentAck(value, null, null)
            }
        }
    val journal = FailPointJournalStorage(InMemoryMutationJournalStorage())

    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    lateinit var delete: MutatorRef<MutationsTestKey, String, Unit>

    private val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            set =
                upsert(
                    id = "set",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { _, value -> MutationPresence.Present(value) }
            delete = delete(id = "delete", stales = noStales())
        }

    fun open(): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver = MutationsTestKeyResolver,
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            clientId(DIRECT_CONSTRUCTION_CLIENT_ID)
            dispatcher(StandardTestDispatcher(scope.testScheduler))
            fetcherOfResult(backend::loadResult)
            journalStorage(journal)
            conflicts { merge { _, mine, _ -> MutationConflictResolution.Retry(mine) } }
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
