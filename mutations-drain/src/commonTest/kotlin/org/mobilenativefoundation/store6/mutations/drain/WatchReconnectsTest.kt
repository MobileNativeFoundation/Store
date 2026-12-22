@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations.drain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WatchReconnectsTest {
    @Test
    fun networkReturnsInForeground_pushesWriteWaitingForRetryBackoff() = runTest {
        val harness = ReconnectHarness(this)
        try {
            harness.online(false)
            harness.foreground(true)
            harness.fixture.backend.offline = true
            harness.store.mutate(DrainTestKey("queued"), harness.fixture.appendRef, "+queued")
            harness.coordinator.runActivation(FIRST)
            // Any time before the failed attempt is inside its backoff window, whatever the jitter.
            harness.fixture.nowMillis = -1L
            harness.coordinator.runActivation(FIRST)
            assertEquals(1, harness.store.pendingWrites().single().attempt)
            harness.fixture.backend.offline = false

            harness.online(true)

            waitUntilCurrent { harness.store.pendingWrites().isEmpty() }
            assertEquals(listOf("+queued"), harness.fixture.backend.receivedPushes)
        } finally {
            harness.close()
        }
    }

    @Test
    fun networkReturnsInBackground_waitsForForeground() = runTest {
        val harness = ReconnectHarness(this)
        try {
            harness.foreground(false)
            harness.online(false)
            harness.store.mutate(DrainTestKey("queued"), harness.fixture.appendRef, "+queued")

            harness.online(true)
            testScheduler.runCurrent()
            assertEquals(0, harness.passes())

            harness.foreground(true)
            waitUntilCurrent { harness.completedPasses() == 1 }
            assertEquals(emptyList(), harness.store.pendingWrites())
            assertEquals(1, harness.passes())
            assertEquals(
                listOf("schedule(first, 1h)", "cancel(first)"),
                harness.scheduler.log.filterNot { entry -> entry.startsWith("validate") },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun repeatedValuesWithoutATransition_runOnePass() = runTest {
        val harness = ReconnectHarness(this)
        try {
            harness.foreground(true)
            repeat(3) { harness.online(true) }
            repeat(3) { harness.foreground(true) }

            waitUntilCurrent { harness.completedPasses() == 1 }
            testScheduler.runCurrent()
            assertEquals(1, harness.passes())
        } finally {
            harness.close()
        }
    }

    @Test
    fun rapidNetworkChangesDuringAPass_runOneFurtherPassWithoutOverlap() = runTest {
        val harness = ReconnectHarness(this)
        val gate = CompletableDeferred<Unit>()
        harness.fixture.backend.pushGate = gate
        try {
            harness.store.mutate(DrainTestKey("queued"), harness.fixture.appendRef, "+queued")
            harness.foreground(true)
            harness.online(true)
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }

            repeat(5) {
                harness.online(false)
                harness.online(true)
            }
            testScheduler.runCurrent()
            assertEquals(1, harness.passes())

            gate.complete(Unit)
            waitUntilCurrent { harness.completedPasses() == 2 }
            testScheduler.runCurrent()
            assertEquals(2, harness.passes())
            assertEquals(1, harness.fixture.backend.maxConcurrentPushes)
        } finally {
            harness.close()
        }
    }

    @Test
    fun networkReturnsWhileAPassIsFailing_theFurtherPassPushesTheWrite() = runTest {
        val harness = ReconnectHarness(this)
        val gate = CompletableDeferred<Unit>()
        harness.fixture.backend.pushGate = gate
        harness.fixture.backend.failuresRemaining = 1
        try {
            harness.foreground(true)
            harness.online(false)
            harness.store.mutate(DrainTestKey("queued"), harness.fixture.appendRef, "+queued")
            val failing = launch { harness.coordinator.runActivation(FIRST) }
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }

            harness.online(true)
            testScheduler.runCurrent()
            gate.complete(Unit)
            failing.join()

            waitUntilCurrent { harness.store.pendingWrites().isEmpty() }
            assertEquals(listOf("+queued"), harness.fixture.backend.receivedPushes)
            assertEquals(2, harness.fixture.backend.idempotencyKeys.size)
        } finally {
            harness.close()
        }
    }

    @Test
    fun blockedStore_doesNotDelayAStoreRegisteredLater() = runTest {
        val harness = ReconnectHarness(this)
        val gate = CompletableDeferred<Unit>()
        harness.fixture.backend.pushGate = gate
        val other = DrainFixture()
        val otherStore = other.openStore()
        try {
            harness.store.mutate(DrainTestKey("blocked"), harness.fixture.appendRef, "+blocked")
            harness.foreground(true)
            harness.online(true)
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }
            harness.online(false)

            harness.coordinator.register(SECOND, otherStore)
            otherStore.mutate(DrainTestKey("free"), other.appendRef, "+free")
            harness.online(true)

            waitUntilCurrent { otherStore.pendingWrites().isEmpty() }
            assertEquals(1, harness.store.pendingWrites().size)
        } finally {
            gate.complete(Unit)
            harness.close()
            otherStore.close()
        }
    }

    @Test
    fun storeUnregisteredWhileAPassWaits_getsNoFurtherPass() = runTest {
        val harness = ReconnectHarness(this)
        val gate = CompletableDeferred<Unit>()
        harness.fixture.backend.pushGate = gate
        try {
            harness.store.mutate(DrainTestKey("queued"), harness.fixture.appendRef, "+queued")
            harness.foreground(true)
            harness.online(true)
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }
            harness.online(false)
            harness.online(true)
            testScheduler.runCurrent()

            harness.coordinator.unregister(FIRST)
            gate.complete(Unit)

            waitUntilCurrent { harness.completedPasses() == 1 }
            testScheduler.runCurrent()
            assertEquals(1, harness.passes())
        } finally {
            harness.close()
        }
    }

    @Test
    fun watchCancelledWhileAPassWaits_aNewWatchStillDrains() = runTest {
        val harness = ReconnectHarness(this)
        val gate = CompletableDeferred<Unit>()
        harness.fixture.backend.pushGate = gate
        val online = MutableStateFlow(true)
        val foreground = MutableStateFlow(true)
        try {
            harness.store.mutate(DrainTestKey("queued"), harness.fixture.appendRef, "+queued")
            val activation = launch { harness.coordinator.runActivation(FIRST) }
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }
            harness.foreground(true)
            harness.online(true)
            testScheduler.runCurrent()
            harness.watch.cancelAndJoin()

            val second =
                backgroundScope.launch {
                    harness.coordinator.watchReconnects(online, foreground)
                }
            testScheduler.runCurrent()
            gate.complete(Unit)
            activation.join()

            waitUntilCurrent { harness.completedPasses() == 2 }
            second.cancelAndJoin()
        } finally {
            harness.close()
        }
    }

    @Test
    fun oneStoreWithAnUnreadableJournal_doesNotEndTheWatch() = runTest {
        val harness = ReconnectHarness(this)
        val broken = DrainFixture()
        var unreadable = false
        val journal = broken.storage
        val brokenStore =
            broken.openStore(
                journal =
                    object : MutationJournalStorage by journal {
                        override suspend fun <R> transaction(
                            block: (MutationJournalTransaction) -> R,
                        ): R {
                            if (unreadable) throw UnsupportedOperationException("journal unreadable")
                            return journal.transaction(block)
                        }
                    },
            )
        try {
            unreadable = true
            harness.coordinator.register(SECOND, brokenStore)
            harness.foreground(true)
            harness.online(true)
            waitUntilCurrent { harness.failedPasses(SECOND) >= 2 && harness.completedPasses() == 1 }

            harness.online(false)
            harness.online(true)
            waitUntilCurrent { harness.completedPasses() == 2 }
            assertTrue(harness.watch.isActive)
        } finally {
            harness.close()
            brokenStore.close()
        }
    }

    @Test
    fun closingTheCoordinator_cancelsTheWatchAndRejectsANewOne() = runTest {
        val harness = ReconnectHarness(this)
        try {
            harness.coordinator.close()
            harness.watch.join()
            assertTrue(harness.watch.isCancelled)
            assertFailsWith<IllegalStateException> {
                harness.coordinator.watchReconnects(MutableSharedFlow(), MutableSharedFlow())
            }
        } finally {
            harness.close()
        }
    }
}

private const val FIRST: String = "first"
private const val SECOND: String = "second"

private class ReconnectHarness(
    scope: TestScope,
) {
    val fixture = DrainFixture()
    val store = fixture.openStore()
    val scheduler = RecordingDrainScheduler()
    val coordinator = mutationDrainCoordinator(scheduler, fixture.clock)
    private val onlineSignal = MutableSharedFlow<Boolean>(extraBufferCapacity = 64)
    private val foregroundSignal = MutableSharedFlow<Boolean>(extraBufferCapacity = 64)
    private val events = mutableListOf<DrainSchedulerEvent>()
    private val eventCollection: Job
    val watch: Job

    init {
        coordinator.register(FIRST, store)
        eventCollection =
            scope.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.events.collect(events::add)
            }
        watch =
            scope.backgroundScope.launch {
                coordinator.watchReconnects(onlineSignal, foregroundSignal)
            }
        scope.testScheduler.runCurrent()
    }

    fun online(value: Boolean) {
        check(onlineSignal.tryEmit(value))
    }

    fun foreground(value: Boolean) {
        check(foregroundSignal.tryEmit(value))
    }

    fun passes(): Int = events.count { event -> event is DrainActivationStarted }

    fun completedPasses(): Int = events.count { event -> event is DrainPassCompleted }

    fun failedPasses(name: String): Int =
        events.count { event -> event is DrainPassFailed && event.storeName == name }

    suspend fun close() {
        watch.cancelAndJoin()
        eventCollection.cancelAndJoin()
        coordinator.close()
        store.close()
    }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
