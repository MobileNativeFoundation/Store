@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations.drain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.mutations.MutationFailureKind
import org.mobilenativefoundation.store6.mutations.MutationPendingState
import org.mobilenativefoundation.store6.mutations.MutationRejectedException

/**
 * After a failed or conflicted write, one [org.mobilenativefoundation.store6.mutations.MutationStore.drain]
 * sends only that write's key in its namespace. A coordinator pass must also send the other keys.
 */
class DrainPassRepeatTest {
    @Test
    fun activationAfterAFailure_sendsEveryKeyInOnePass() = runTest {
        val harness = RepeatHarness(this)
        try {
            harness.queueOffline("first", "second", "third")
            harness.fixture.backend.offline = false
            harness.fixture.nowMillis = PAST_EVERY_BACKOFF

            val outcome = harness.coordinator.runActivation(NAME)

            assertIs<DrainPassOutcome.Cleared>(outcome)
            assertEquals(listOf("+first", "+second", "+third"), harness.fixture.backend.receivedPushes)
            assertEquals(1, harness.passes())
        } finally {
            harness.close()
        }
    }

    @Test
    fun activationWhenTheServerRefusesTheFailedWrite_sendsTheOtherKeysInOnePass() = runTest {
        val harness = RepeatHarness(this)
        try {
            harness.queueOffline("first", "second", "third")
            harness.fixture.backend.offline = false
            harness.fixture.backend.beforePush = { request ->
                if (request.identity.canonicalId == "first") {
                    throw MutationRejectedException("Not allowed")
                }
            }
            harness.fixture.nowMillis = PAST_EVERY_BACKOFF

            harness.coordinator.runActivation(NAME)

            assertEquals(listOf("+second", "+third"), harness.fixture.backend.receivedPushes)
            assertEquals(emptyList(), harness.store.pendingWrites())
            val letter = harness.store.deadLetters().single()
            assertEquals("first", letter.canonicalId)
            assertEquals(MutationFailureKind.REJECTED, letter.failure.kind)
            assertEquals(1, harness.passes())
        } finally {
            harness.close()
        }
    }

    @Test
    fun reconnectAfterAFailure_sendsEveryKeyInOnePass() = runTest {
        val harness = RepeatHarness(this)
        try {
            harness.queueOffline("first", "second", "third")
            harness.fixture.backend.offline = false

            harness.reconnect()

            waitUntilCurrent { harness.completedPasses() == 1 }
            assertEquals(listOf("+first", "+second", "+third"), harness.fixture.backend.receivedPushes)
            assertEquals(emptyList(), harness.store.pendingWrites())
        } finally {
            harness.close()
        }
    }

    @Test
    fun reconnectWithAConflict_resolvesItAndSendsTheOtherKeys() = runTest {
        val harness = RepeatHarness(this)
        try {
            harness.queueOffline("first", "second")
            harness.fixture.backend.offline = false
            harness.fixture.backend.conflictsRemaining = 1

            harness.reconnect()

            waitUntilCurrent { harness.completedPasses() == 1 }
            // The server wins the conflict on "first", so only "second" is accepted.
            assertEquals(listOf("+second"), harness.fixture.backend.receivedPushes)
            assertEquals(emptyList(), harness.store.pendingWrites())
        } finally {
            harness.close()
        }
    }

    @Test
    fun activationWithAConflict_leavesItForAPassAfterItsBackoff() = runTest {
        val harness = RepeatHarness(this)
        try {
            harness.store.mutate(DrainTestKey("first"), harness.fixture.appendRef, "+first")
            harness.fixture.backend.conflictsRemaining = 1

            harness.coordinator.runActivation(NAME)

            val pending = harness.store.pendingWrites().single()
            assertEquals(MutationPendingState.REFRESHING, pending.state)
            assertEquals(1, harness.fixture.backend.idempotencyKeys.size)
        } finally {
            harness.close()
        }
    }

    @Test
    fun conflictsInOneNamespace_dontRepeatAFailingPushInAnother() = runTest {
        val harness = RepeatHarness(this)
        val failing = DrainTestKey("failing", StoreNamespace("other"))
        try {
            harness.store.mutate(failing, harness.fixture.appendRef, "+failing")
            repeat(3) { index ->
                harness.store.mutate(DrainTestKey("$index"), harness.fixture.appendRef, "+$index")
            }
            val conflicted = mutableSetOf<String>()
            harness.fixture.backend.beforePush = { request ->
                val id = request.identity.canonicalId
                check(id != "failing") { "backend rejected the push" }
                if (conflicted.add(id)) {
                    throw StoreResults.exception(
                        StoreResults.conflict(serverMeta = null, message = "backend value changed"),
                    )
                }
            }

            harness.reconnect()

            waitUntilCurrent { harness.completedPasses() == 1 }
            assertEquals(1, harness.store.pending(failing).single().attempt)
        } finally {
            harness.close()
        }
    }

    @Test
    fun conflictsInOneNamespace_dontDeadLetterARetriedConflictInAnother() = runTest {
        val harness = RepeatHarness(this, retryConflicts = true)
        val stubborn = DrainTestKey("stubborn", StoreNamespace("other"))
        try {
            harness.store.mutate(stubborn, harness.fixture.appendRef, "+stubborn")
            repeat(4) { index ->
                harness.store.mutate(DrainTestKey("$index"), harness.fixture.appendRef, "+$index")
            }
            val conflicted = mutableSetOf<String>()
            var stubbornPushes = 0
            harness.fixture.backend.beforePush = { request ->
                // Keeps an earlier conflict inside its backoff window, whatever the jitter.
                harness.fixture.nowMillis -= 1L
                val id = request.identity.canonicalId
                if (id == "stubborn") stubbornPushes += 1
                if (id == "stubborn" || conflicted.add(id)) {
                    throw StoreResults.exception(
                        StoreResults.conflict(serverMeta = null, message = "backend value changed"),
                    )
                }
            }

            harness.reconnect()

            waitUntilCurrent { harness.completedPasses() == 1 }
            assertEquals(emptyList(), harness.store.deadLetters())
            assertEquals(2, stubbornPushes)
        } finally {
            harness.close()
        }
    }

    @Test
    fun writeQueuedDuringAPass_doesNotHideTheOtherKeys() = runTest {
        val harness = RepeatHarness(this)
        try {
            harness.queueOffline("first", "second")
            harness.fixture.backend.offline = false
            harness.fixture.backend.beforePush = { request ->
                if (request.identity.canonicalId == "first") {
                    harness.store.mutate(DrainTestKey("third"), harness.fixture.appendRef, "+third")
                }
            }

            harness.reconnect()

            waitUntilCurrent { harness.completedPasses() == 1 }
            assertEquals(
                setOf("+first", "+second", "+third"),
                harness.fixture.backend.receivedPushes.toSet(),
            )
            assertEquals(emptyList(), harness.store.pendingWrites())
        } finally {
            harness.close()
        }
    }

    @Test
    fun reconnectWhileTheServerStillFails_pushesOnce() = runTest {
        val harness = RepeatHarness(this)
        try {
            harness.queueOffline("first", "second")
            val pushesBefore = harness.fixture.backend.idempotencyKeys.size

            harness.reconnect()

            waitUntilCurrent { harness.completedPasses() == 1 }
            assertEquals(pushesBefore + 1, harness.fixture.backend.idempotencyKeys.size)
            assertEquals(2, harness.store.pendingWrites().size)
        } finally {
            harness.close()
        }
    }

    @Test
    fun storeUnregisteredDuringAPass_sendsNoFurtherKey() = runTest {
        val harness = RepeatHarness(this)
        val gate = CompletableDeferred<Unit>()
        try {
            harness.queueOffline("first", "second")
            harness.fixture.backend.offline = false
            harness.fixture.nowMillis = PAST_EVERY_BACKOFF
            val pushesBefore = harness.fixture.backend.idempotencyKeys.size
            harness.fixture.backend.pushGate = gate
            val pass = async { harness.coordinator.runActivation(NAME) }
            waitUntilCurrent { harness.fixture.backend.idempotencyKeys.size == pushesBefore + 1 }

            harness.coordinator.unregister(NAME)
            gate.complete(Unit)
            pass.await()

            assertEquals(listOf("+first"), harness.fixture.backend.receivedPushes)
            assertEquals("second", harness.store.pendingWrites().single().canonicalId)
        } finally {
            gate.complete(Unit)
            harness.close()
        }
    }
}

private const val NAME: String = "repeat"
private const val PAST_EVERY_BACKOFF: Long = 3_600_000L

private class RepeatHarness(
    private val scope: TestScope,
    retryConflicts: Boolean = false,
) {
    val fixture = DrainFixture()
    val store = fixture.openStore(retryConflicts = retryConflicts)
    val coordinator = mutationDrainCoordinator(RecordingDrainScheduler(), fixture.clock)
    private val events = mutableListOf<DrainSchedulerEvent>()

    init {
        coordinator.register(NAME, store)
        scope.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect(events::add)
        }
    }

    /** Queues one write for each key and fails the first one, which then blocks its namespace. */
    suspend fun queueOffline(vararg ids: String) {
        fixture.backend.offline = true
        ids.forEach { id -> store.mutate(DrainTestKey(id), fixture.appendRef, "+$id") }
        store.drain()
        assertEquals(1, fixture.backend.idempotencyKeys.size)
        // Any time before the failed attempt is inside its backoff window, whatever the jitter.
        fixture.nowMillis = -1L
    }

    fun reconnect() {
        scope.backgroundScope.launch {
            coordinator.watchReconnects(
                online = MutableStateFlow(true),
                foreground = MutableStateFlow(true),
            )
        }
    }

    fun passes(): Int = events.count { event -> event is DrainActivationStarted }

    fun completedPasses(): Int = events.count { event -> event is DrainPassCompleted }

    fun close() {
        coordinator.close()
        store.close()
    }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
