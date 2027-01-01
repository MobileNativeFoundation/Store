@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations.drain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * With `drainOnEnqueue = false`, a write is queued after a pass has read the queue and before the
 * pass cancels or replaces the scheduled activation.
 */
class EnqueueDuringFinishingPassTest {
    @Test
    fun passThatEmptiedTheQueue_doesNotCancelTheScheduleOfANewWrite() = runTest {
        val harness = FinishingPassHarness()
        // Unconfined runs the write and the watcher before cancel continues.
        val watch = backgroundScope.launch(Dispatchers.Unconfined) { harness.coordinator.watch(STORE_NAME) }
        try {
            waitUntilCurrent { harness.scheduler.cancelled.isNotEmpty() }
            harness.scheduler.log.clear()
            var enqueued = false
            harness.scheduler.beforeCancel = {
                if (!enqueued) {
                    enqueued = true
                    backgroundScope.launch(Dispatchers.Unconfined) { harness.enqueue("late") }
                }
            }

            assertIs<DrainPassOutcome.Cleared>(harness.coordinator.runActivation(STORE_NAME))

            waitUntilCurrent { "schedule(users, 0s)" in harness.scheduler.log }
            assertEquals(
                listOf("schedule(users, 1h)", "cancel(users)", "schedule(users, 0s)"),
                harness.scheduler.log,
            )
            assertEquals(1, harness.store.pendingWrites().size)
        } finally {
            watch.cancelAndJoin()
            harness.close()
        }
    }

    @Test
    fun passThatSchedulesARetry_doesNotReplaceTheScheduleOfANewWrite() = runTest {
        val harness = FinishingPassHarness()
        val watch = backgroundScope.launch(Dispatchers.Unconfined) { harness.coordinator.watch(STORE_NAME) }
        try {
            waitUntilCurrent { harness.scheduler.cancelled.isNotEmpty() }
            harness.fixture.backend.offline = true
            harness.enqueue("failing")
            waitUntilCurrent { harness.scheduler.log.last() == "schedule(users, 0s)" }
            harness.scheduler.log.clear()
            harness.scheduler.beforeSchedule = { request ->
                if (request.earliestDelay == 30.seconds) {
                    backgroundScope.launch(Dispatchers.Unconfined) { harness.enqueue("late") }
                }
            }

            assertIs<DrainPassOutcome.Remaining>(harness.coordinator.runActivation(STORE_NAME))

            waitUntilCurrent { "schedule(users, 0s)" in harness.scheduler.log }
            assertEquals(
                listOf("schedule(users, 1h)", "schedule(users, 30s)", "schedule(users, 0s)"),
                harness.scheduler.log,
            )
            assertEquals(2, harness.store.pendingWrites().size)
        } finally {
            watch.cancelAndJoin()
            harness.close()
        }
    }

    @Test
    fun severalWritesDuringOnePass_scheduleOneActivation() = runTest {
        val harness = FinishingPassHarness()
        val watch = backgroundScope.launch(Dispatchers.Unconfined) { harness.coordinator.watch(STORE_NAME) }
        try {
            waitUntilCurrent { harness.scheduler.cancelled.isNotEmpty() }
            harness.enqueue("first")
            waitUntilCurrent { harness.scheduler.log.last() == "schedule(users, 0s)" }
            harness.scheduler.log.clear()
            val gate = CompletableDeferred<Unit>()
            harness.fixture.backend.pushGate = gate
            val pass = async { harness.coordinator.runActivation(STORE_NAME) }
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }
            repeat(3) { index -> harness.enqueue("late-$index") }
            assertEquals(listOf("schedule(users, 1h)"), harness.scheduler.log)

            gate.complete(Unit)
            pass.await()
            waitUntilCurrent { harness.scheduler.log.last() == "schedule(users, 0s)" }
            testScheduler.runCurrent()

            val afterThePass = harness.scheduler.log.drop(2)
            assertEquals(listOf("schedule(users, 0s)"), afterThePass)
        } finally {
            watch.cancelAndJoin()
            harness.close()
        }
    }

    @Test
    fun reconcileOfAStoreRemovedDuringTheWait_schedulesNothing() = runTest {
        val harness = FinishingPassHarness()
        val watch = backgroundScope.launch { harness.coordinator.watch(STORE_NAME) }
        try {
            waitUntilCurrent { harness.scheduler.cancelled.isNotEmpty() }
            val reconciled = CompletableDeferred<Unit>()
            harness.scheduler.beforeSchedule = { request ->
                if (request.earliestDelay == Duration.ZERO) {
                    backgroundScope.launch(Dispatchers.Unconfined) {
                        harness.coordinator.reconcile()
                        reconciled.complete(Unit)
                    }
                    harness.scheduler.log.clear()
                    harness.coordinator.unregister(STORE_NAME)
                }
            }

            harness.enqueue("first")
            waitUntilCurrent { reconciled.isCompleted }

            assertEquals(listOf("cancel(users)", "schedule(users, 0s)"), harness.scheduler.log)
        } finally {
            watch.cancelAndJoin()
            harness.close()
        }
    }

    @Test
    fun reconcileWhileWatchSchedules_stillRunsAPass() = runTest {
        val harness = FinishingPassHarness()
        val watch = backgroundScope.launch { harness.coordinator.watch(STORE_NAME) }
        try {
            waitUntilCurrent { harness.scheduler.cancelled.isNotEmpty() }
            val reconciled = CompletableDeferred<Unit>()
            harness.scheduler.beforeSchedule = { request ->
                if (request.earliestDelay == Duration.ZERO) {
                    // Unconfined runs reconcile up to its first suspension while schedule runs.
                    backgroundScope.launch(Dispatchers.Unconfined) {
                        harness.coordinator.reconcile()
                        reconciled.complete(Unit)
                    }
                }
            }

            harness.enqueue("first")
            waitUntilCurrent { reconciled.isCompleted }

            assertEquals(listOf("+first"), harness.fixture.backend.receivedPushes)
        } finally {
            watch.cancelAndJoin()
            harness.close()
        }
    }
}

private const val STORE_NAME: String = "users"

private class FinishingPassHarness {
    val fixture = DrainFixture()
    val store = fixture.openStore()
    val scheduler = RecordingDrainScheduler()
    val coordinator = mutationDrainCoordinator(scheduler, fixture.clock)

    init {
        coordinator.register(
            STORE_NAME,
            store,
            DrainPolicy(
                backoff = DrainBackoff(initialDelay = 30.seconds, maxDelay = 1.hours),
                drainOnEnqueue = false,
            ),
        )
    }

    suspend fun enqueue(id: String) {
        store.mutate(DrainTestKey(id), fixture.appendRef, "+$id")
    }

    fun close() {
        coordinator.close()
        store.close()
    }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
