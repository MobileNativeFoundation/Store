@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations.drain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.mutations.drain.internal.DrainPassLease
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class DrainPassProtectionTest {
    @Test
    fun successfulPass_releasesOnceAfterTheFollowUpIsSettled() = runTest {
        val harness = ProtectedHarness()
        try {
            harness.store.mutate(DrainTestKey("ok"), harness.fixture.appendRef, "+ok")

            assertIs<DrainPassOutcome.Cleared>(harness.coordinator.runActivation(STORE_NAME))

            assertEquals(
                listOf("schedule(users, 1h)", "acquire(users)", "cancel(users)", "release"),
                harness.log(),
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun failedPush_releasesOnceAfterTheFollowUpIsScheduled() = runTest {
        val harness = ProtectedHarness()
        harness.fixture.backend.offline = true
        try {
            harness.store.mutate(DrainTestKey("offline"), harness.fixture.appendRef, "+offline")

            assertIs<DrainPassOutcome.Remaining>(harness.coordinator.runActivation(STORE_NAME))

            assertEquals(
                listOf("schedule(users, 1h)", "acquire(users)", "schedule(users, 30s)", "release"),
                harness.log(),
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun closedStore_releasesOnce() = runTest {
        val harness = ProtectedHarness()
        try {
            harness.store.close()

            assertIs<DrainPassOutcome.Unavailable>(harness.coordinator.runActivation(STORE_NAME))

            assertEquals(1, harness.protection.releases)
        } finally {
            harness.close()
        }
    }

    @Test
    fun callerCancellation_releasesOnceAndPropagates() = runTest {
        val harness = ProtectedHarness()
        harness.fixture.backend.pushGate = CompletableDeferred()
        try {
            harness.store.mutate(DrainTestKey("cancel"), harness.fixture.appendRef, "+cancel")
            val pass = async { harness.coordinator.runActivation(STORE_NAME) }
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }
            assertEquals(0, harness.protection.releases)

            pass.cancelAndJoin()

            assertTrue(pass.isCancelled)
            assertEquals(
                listOf("schedule(users, 1h)", "acquire(users)", "release"),
                harness.log(),
            )
            assertEquals(1, harness.store.pendingWrites().size)
        } finally {
            harness.close()
        }
    }

    @Test
    fun expirationDuringAPush_stopsThePassAndALaterPassResumesTheSameWrite() = runTest {
        val harness = ProtectedHarness()
        harness.fixture.backend.pushGate = CompletableDeferred()
        val failures = mutableListOf<DrainPassFailed>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            harness.coordinator.events.filterIsInstance<DrainPassFailed>().collect(failures::add)
        }
        try {
            harness.store.mutate(DrainTestKey("expire"), harness.fixture.appendRef, "+expire")
            val pass = async { harness.coordinator.runActivation(STORE_NAME) }
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }

            harness.protection.expire()
            assertEquals(1, harness.protection.releases)

            val outcome = assertIs<DrainPassOutcome.Remaining>(pass.await())
            assertEquals(1, outcome.pendingIntents)
            assertEquals(Duration.ZERO, outcome.scheduledDelay)
            assertEquals(1, harness.protection.releases)
            assertEquals(emptyList(), harness.fixture.backend.receivedPushes)
            waitUntilCurrent { failures.isNotEmpty() }
            assertEquals(listOf("background time expired"), failures.map(DrainPassFailed::message))

            harness.fixture.backend.pushGate = null
            assertIs<DrainPassOutcome.Cleared>(harness.coordinator.runActivation(STORE_NAME))
            assertEquals(listOf("+expire"), harness.fixture.backend.receivedPushes)
            assertEquals(2, harness.fixture.backend.idempotencyKeys.size)
            assertEquals(1, harness.fixture.backend.idempotencyKeys.distinct().size)
        } finally {
            harness.close()
        }
    }

    @Test
    fun cancellationThrownByTheServer_isNotReportedAsExpiration() = runTest {
        val harness = ProtectedHarness()
        harness.fixture.backend.retireBehavior = { throw CancellationException("server cancelled") }
        try {
            harness.store.mutate(DrainTestKey("server"), harness.fixture.appendRef, "+server")

            assertFailsWith<CancellationException> {
                harness.coordinator.runActivation(STORE_NAME)
            }
            assertEquals(1, harness.protection.releases)
        } finally {
            harness.close()
        }
    }

    @Test
    fun expirationDuringTheRetirementCall_keepsAWakeUp() = runTest {
        val harness = ProtectedHarness()
        val retirementEntered = CompletableDeferred<Unit>()
        harness.fixture.backend.retireBehavior = {
            retirementEntered.complete(Unit)
            awaitCancellation()
        }
        try {
            harness.store.mutate(DrainTestKey("retire"), harness.fixture.appendRef, "+retire")
            val pass = async { harness.coordinator.runActivation(STORE_NAME) }
            waitUntilCurrent { retirementEntered.isCompleted }

            harness.protection.expire()

            val outcome = assertIs<DrainPassOutcome.Remaining>(pass.await())
            assertEquals(0, outcome.pendingIntents)
            assertEquals(
                listOf("schedule(users, 1h)", "acquire(users)", "release", "schedule(users, 30s)"),
                harness.log(),
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun callerWithoutAJob_runsThePass() = runTest {
        val harness = ProtectedHarness()
        val result = CompletableDeferred<DrainPassOutcome>()
        try {
            suspend { harness.coordinator.runActivation(STORE_NAME) }
                .startCoroutine(
                    Continuation(EmptyCoroutineContext) { outcome -> result.completeWith(outcome) },
                )

            assertIs<DrainPassOutcome.Cleared>(result.awaitFromDefaultContext())
            assertEquals(1, harness.protection.releases)
        } finally {
            harness.close()
        }
    }

    @Test
    fun expirationOfAPassStartedByAnEnqueue_persistsAWakeUpBeforeReleasing() = runTest {
        val harness = ProtectedHarness()
        val watch =
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                harness.coordinator.watch(STORE_NAME)
            }
        try {
            waitUntilCurrent { harness.log().lastOrNull() == "release" }
            harness.clearLog()
            harness.fixture.backend.pushGate = CompletableDeferred()
            harness.store.mutate(DrainTestKey("enqueue"), harness.fixture.appendRef, "+enqueue")
            waitUntilCurrent { harness.fixture.backend.pushEntered.isCompleted }
            assertEquals(listOf("acquire(users)"), harness.log())

            harness.protection.expire()

            assertEquals(
                listOf("acquire(users)", "schedule(users, 1h)", "release"),
                harness.log(),
            )
            waitUntilCurrent { harness.log().last() == "schedule(users, 0s)" }
            assertTrue(watch.isActive)
        } finally {
            watch.cancelAndJoin()
            harness.close()
        }
    }

    @Test
    fun expirationAfterAFailedReschedule_persistsAWakeUpBeforeReleasing() = runTest {
        val harness = ProtectedHarness()
        harness.fixture.backend.pushGate = CompletableDeferred()
        harness.scheduler.scheduleThrowsOnCall = 3
        harness.scheduler.scheduleThrows = { IllegalStateException("scheduler unavailable") }
        try {
            harness.store.mutate(DrainTestKey("reschedule"), harness.fixture.appendRef, "+pending")
            val first = async { harness.coordinator.runActivation(STORE_NAME) }
            waitUntilCurrent { harness.fixture.backend.idempotencyKeys.size == 1 }
            harness.protection.expire()
            assertIs<DrainPassOutcome.Remaining>(first.await())
            harness.clearLog()

            val second = async { harness.coordinator.runActivation(STORE_NAME) }
            waitUntilCurrent { harness.fixture.backend.idempotencyKeys.size == 2 }
            harness.protection.expire()

            assertEquals(
                listOf(
                    "schedule(users, 1h)",
                    "acquire(users)",
                    "schedule(users, 1h)",
                    "release",
                ),
                harness.log(),
            )
            assertIs<DrainPassOutcome.Remaining>(second.await())
        } finally {
            harness.close()
        }
    }

    @Test
    fun expirationBeforeAcquireReturns_releasesOnceAndSchedulesTheWork() = runTest {
        val harness = ProtectedHarness()
        harness.protection.expireDuringAcquire = true
        try {
            harness.store.mutate(DrainTestKey("early"), harness.fixture.appendRef, "+early")

            val outcome =
                assertIs<DrainPassOutcome.Remaining>(harness.coordinator.runActivation(STORE_NAME))

            assertEquals(Duration.ZERO, outcome.scheduledDelay)
            assertEquals(1, harness.protection.releases)
            assertEquals(emptyList(), harness.fixture.backend.receivedPushes)
        } finally {
            harness.close()
        }
    }

    @Test
    fun refusedProtection_stillRunsThePass() = runTest {
        val harness = ProtectedHarness()
        harness.protection.refuse = true
        try {
            harness.store.mutate(DrainTestKey("refused"), harness.fixture.appendRef, "+refused")

            assertIs<DrainPassOutcome.Cleared>(harness.coordinator.runActivation(STORE_NAME))

            assertEquals(listOf("+refused"), harness.fixture.backend.receivedPushes)
            assertEquals(0, harness.protection.releases)
        } finally {
            harness.close()
        }
    }

    @Test
    fun lease_releasesOnceInEitherOrder() {
        var releases = 0
        val completed = DrainPassLease()
        completed.hold { releases += 1 }
        completed.release()
        completed.release()
        assertEquals(1, releases)

        val expiredFirst = DrainPassLease()
        expiredFirst.release()
        expiredFirst.hold { releases += 1 }
        expiredFirst.release()
        assertEquals(2, releases)
    }
}

private const val STORE_NAME: String = "users"

private class FakePassProtection(
    private val log: MutableList<String>,
) : DrainPassProtection() {
    var refuse: Boolean = false
    var expireDuringAcquire: Boolean = false
    var releases: Int = 0
        private set
    private var onExpiration: () -> Unit = {}

    fun expire() = onExpiration()

    override suspend fun acquire(
        passName: String,
        onExpiration: () -> Unit,
        hold: (release: () -> Unit) -> Unit,
    ) {
        if (refuse) return
        log += "acquire($passName)"
        this.onExpiration = onExpiration
        if (expireDuringAcquire) onExpiration()
        hold {
            log += "release"
            releases += 1
        }
    }
}

private class ProtectedHarness {
    val fixture = DrainFixture()
    val store = fixture.openStore()
    val scheduler = RecordingDrainScheduler()
    val protection = FakePassProtection(scheduler.log)
    val coordinator = mutationDrainCoordinator(scheduler, fixture.clock, protection)

    init {
        coordinator.register(
            STORE_NAME,
            store,
            DrainPolicy(backoff = DrainBackoff(initialDelay = 30.seconds, maxDelay = 1.hours)),
        )
        clearLog()
    }

    fun log(): List<String> = scheduler.log.toList()

    fun clearLog() = scheduler.log.clear()

    fun close() {
        coordinator.close()
        store.close()
    }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
