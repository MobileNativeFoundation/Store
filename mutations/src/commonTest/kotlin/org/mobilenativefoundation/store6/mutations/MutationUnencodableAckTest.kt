@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase as StoredExecutionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** A server acknowledgement whose value the codec can't encode. */
class MutationUnencodableAckTest {
    @Test
    fun globalDrain_parksTheWriteAndContinuesWithLaterNamespaces() = runTest {
        assertGlobalDrainContinues(laterKey = key("good", namespace = "later"))
    }

    @Test
    fun globalDrain_parksTheWriteAndContinuesInTheSameNamespace() = runTest {
        assertGlobalDrainContinues(laterKey = key("good", namespace = BAD_NAMESPACE))
    }

    @Test
    fun keyedDrain_parksTheWriteAndSendsTheNextWriteForTheKey() = runTest {
        val fixture = UnencodableAckFixture()
        val store = fixture.open()
        try {
            val parkedId = store.mutate(fixture.bad, fixture.set, "first")
            store.mutate(fixture.bad, fixture.set, "second")

            store.drain(fixture.bad)

            assertEquals(listOf("first", "second"), fixture.backend.pushedValues)
            assertEquals(emptyList(), store.pendingWrites())
            store.assertDeadLetter(parkedId)
        } finally {
            store.close()
        }
    }

    @Test
    fun acknowledgedCanonicalKey_isNotRecorded() = runTest {
        val fixture = UnencodableAckFixture(canonicalKey = key("canonical", BAD_NAMESPACE))
        val store = fixture.open()
        try {
            val parkedId = store.mutate(fixture.bad, fixture.set, "first")
            store.mutate(fixture.bad, fixture.set, "second")

            store.drain(fixture.bad)

            assertEquals(
                listOf("entity", "entity"),
                fixture.backend.receivedPushes.map { push -> push.identity.canonicalId },
            )
            assertEquals(emptyList(), fixture.journal.transaction { it.aliases() })
            assertEquals(emptyList(), store.pendingWrites())
            store.assertDeadLetter(parkedId)
        } finally {
            store.close()
        }
    }

    @Test
    fun reopenedStore_keepsTheDeadLetterAndDoesNotSendTheWriteAgain() = runTest {
        val fixture = UnencodableAckFixture()
        val first = fixture.open()
        val parkedId = first.mutate(fixture.bad, fixture.set, "first")
        first.drain()
        first.close()

        val second = fixture.open()
        try {
            second.drain(overrideBackoff = true)

            assertEquals(listOf("first"), fixture.backend.pushedValues)
            assertEquals(emptyList(), second.pendingWrites())
            second.assertDeadLetter(parkedId)
        } finally {
            second.close()
        }
    }

    @Test
    fun processDeathBeforeThePark_repeatsThePushWithTheSameIdempotencyKey() = runTest {
        val fixture = UnencodableAckFixture()
        val first = fixture.open()
        val parkedId = first.mutate(fixture.bad, fixture.set, "first")
        fixture.journal.armKillBeforeCommit(
            { _, after -> after.phase == StoredExecutionPhase.PARKED },
        )
        assertFailsWith<FailPointProcessDeathException> { first.drain() }
        first.close()

        val second = fixture.open()
        try {
            second.drain()

            assertEquals(2, fixture.backend.receivedIdempotencyKeys.size)
            assertEquals(1, fixture.backend.receivedIdempotencyKeys.distinct().size)
            assertEquals(emptyList(), second.pendingWrites())
            second.assertDeadLetter(parkedId)
        } finally {
            second.close()
        }
    }
}

private const val BAD_NAMESPACE: String = "bad"
private const val UNENCODABLE: String = "unencodable"

private fun key(
    id: String,
    namespace: String,
): MutationsTestKey = MutationsTestKey(id, StoreNamespace(namespace))

private suspend fun TestScope.assertGlobalDrainContinues(laterKey: MutationsTestKey) {
    val fixture = UnencodableAckFixture()
    val store = fixture.open()
    val parked = mutableListOf<MutationParked>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        store.events.collect { event -> if (event is MutationParked) parked += event }
    }
    try {
        val parkedId = store.mutate(fixture.bad, fixture.set, "first")
        store.mutate(laterKey, fixture.set, "second")

        store.drain()
        store.drain(overrideBackoff = true)

        assertEquals(listOf("first", "second"), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        store.assertDeadLetter(parkedId)
        testScheduler.runCurrent()
        assertEquals(listOf(parkedId), parked.map(MutationParked::mutationId))
    } finally {
        store.close()
    }
}

private suspend fun MutationStore<MutationsTestKey, String>.assertDeadLetter(mutationId: String) {
    val letter = deadLetters().single()
    assertEquals(mutationId, letter.mutationId)
    assertEquals(BAD_NAMESPACE, letter.namespace)
    assertEquals("entity", letter.canonicalId)
    assertEquals(1, letter.generation)
    assertEquals(1, letter.attempts)
    assertEquals(MutationFailureKind.CODEC, letter.failure.kind)
    assertEquals("ack-value-encode", letter.failure.detail)
    assertEquals(
        "The server acknowledged the write, but the value codec can't encode the acknowledged " +
            "value: value can't be encoded",
        letter.failure.message,
    )
}

private object SelectiveEncodeCodec : MutationCodec<String> {
    override fun encode(value: String): ByteArray {
        check(value != UNENCODABLE) { "value can't be encoded" }
        return value.encodeToByteArray()
    }

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): String = bytes.decodeToString()
}

/** The backend answers the value "first" with a value that the codec can't encode. */
private class UnencodableAckFixture(
    canonicalKey: MutationsTestKey? = null,
) {
    val bad: MutationsTestKey = key("entity", BAD_NAMESPACE)
    val backend =
        FakeBackend().apply {
            pushBehavior = { _, value ->
                if (value == "first") {
                    MutationPresentAck(UNENCODABLE, null, canonicalKey)
                } else {
                    MutationPresentAck(value, null, null)
                }
            }
        }
    val journal = FailPointJournalStorage(InMemoryMutationJournalStorage())

    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    private val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            set =
                upsert(
                    id = "set",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { _, value -> MutationPresence.Present(value) }
        }

    fun open(): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver =
                MutationKeyResolver { identity -> key(identity.canonicalId, identity.namespace) },
            valueCodecVersion = 1,
            valueCodec = SelectiveEncodeCodec,
        ) {
            fetcher { "theirs" }
            journalStorage(journal)
        }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
