@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The server redirects a write to a key that a later write has already deleted, while an earlier
 * write still holds back the client's retirement prefix.
 */
class MutationRedirectBehindEarlierWriteTest {
    @Test
    fun redirectedWrite_settlesWhileAnEarlierWriteIsQueued() = runTest {
        val fixture = RedirectFixture()
        val store = fixture.open()
        store.mutate(fixture.other, fixture.set, "first")
        store.mutate(fixture.provisional, fixture.set, "second")
        store.mutate(fixture.canonical, fixture.delete, Unit)
        store.drain(fixture.canonical)

        store.drain(fixture.provisional)

        assertEquals(listOf("mutation-1"), store.pendingWrites().map(PendingIntent::mutationId))
        assertEquals("second", store.get(fixture.canonical))
        store.drain()
        assertEquals(listOf("second", "first"), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        assertEquals(3L, fixture.backend.retirementRequests.last().retiredThroughSequence)
        store.close()
    }

    @Test
    fun redirectedWrite_settlesWhileAnEarlierWriteIsADeadLetter() = runTest {
        val fixture = RedirectFixture()
        val store = fixture.open()
        val parkedId = store.mutate(fixture.other, fixture.fail, "first")
        store.drain(fixture.other)
        assertEquals(listOf(parkedId), store.deadLetters().map(DeadLetter::mutationId))
        store.mutate(fixture.provisional, fixture.set, "second")
        store.mutate(fixture.canonical, fixture.delete, Unit)
        store.drain(fixture.canonical)

        store.drain(fixture.provisional)

        assertEquals(emptyList(), store.pendingWrites())
        assertTrue(store.discardDeadLetter(parkedId))
        store.drain()
        assertEquals(3L, fixture.backend.retirementRequests.last().retiredThroughSequence)
        store.close()
    }

    @Test
    fun redirectedWriteThatStoppedBeforeRetirement_settlesAfterReopen() = runTest {
        val fixture = RedirectFixture()
        val first = fixture.open()
        first.mutate(fixture.other, fixture.set, "first")
        first.mutate(fixture.provisional, fixture.set, "second")
        first.mutate(fixture.canonical, fixture.delete, Unit)
        first.drain(fixture.canonical)
        fixture.journal.armKillBeforeCommit(JournalFailPointBoundary.FINALIZATION)
        assertFailsWith<FailPointProcessDeathException> { first.drain(fixture.provisional) }
        assertEquals(
            listOf(MutationPendingState.PENDING, MutationPendingState.APPLYING_EFFECTS),
            first.pendingWrites().map(PendingIntent::state),
        )
        first.close()

        val second = fixture.open()
        second.drain()
        assertEquals(listOf("mutation-1"), second.pendingWrites().map(PendingIntent::mutationId))

        // The pass that resumes the unfinished write leaves its namespace's other keys to the next.
        second.drain()
        assertEquals(listOf("second", "first"), fixture.backend.pushedValues)
        assertEquals(emptyList(), second.pendingWrites())
        assertEquals(3L, fixture.backend.retirementRequests.last().retiredThroughSequence)
        second.close()
    }
}

private class RedirectFixture {
    val other = key("other")
    val provisional = key("provisional")
    val canonical = key("canonical")
    val journal = FailPointJournalStorage(InMemoryMutationJournalStorage())
    val backend =
        FakeBackend().apply {
            pushBehavior = { pushed, value ->
                MutationPresentAck(
                    authoritative = value,
                    etag = null,
                    canonicalKey =
                        canonical.takeIf { pushed.canonicalId() == provisional.canonicalId() },
                )
            }
        }

    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    lateinit var fail: MutatorRef<MutationsTestKey, String, String>
    lateinit var delete: MutatorRef<MutationsTestKey, String, Unit>

    private val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            set =
                upsert("set", 1, FixtureStringArgsCodec, noStales()) { _, value ->
                    MutationPresence.Present(value)
                }
            fail =
                upsert("fail", 1, FixtureStringArgsCodec, noStales()) { _, _ ->
                    error("projection failed")
                }
            delete = delete(id = "delete", stales = noStales())
        }

    fun open(): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver = MutationKeyResolver { identity -> key(identity.canonicalId) },
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            clientId(DIRECT_CONSTRUCTION_CLIENT_ID)
            fetcherOfResult(backend::loadResult)
            journalStorage(journal)
        }
}

private fun key(id: String): MutationsTestKey = MutationsTestKey(id, StoreNamespace("notes"))

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
