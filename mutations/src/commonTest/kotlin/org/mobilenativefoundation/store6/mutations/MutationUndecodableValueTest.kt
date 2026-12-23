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
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.testing.FakeSourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** A queued write whose value the codec encodes but can't decode. */
class MutationUndecodableValueTest {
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
        val fixture = UndecodableFixture()
        val store = fixture.open()
        try {
            val undecodableId = store.mutate(fixture.bad, fixture.set, UNDECODABLE)
            store.mutate(fixture.bad, fixture.set, "second")

            store.drain(fixture.bad)

            assertEquals(listOf("second"), fixture.backend.pushedValues)
            assertEquals(emptyList(), store.pendingWrites())
            store.assertDeadLetter(undecodableId, generation = 1, attempts = 0)
        } finally {
            store.close()
        }
    }

    @Test
    fun reopenedStore_parksAWriteThatWasNeverPrepared() = runTest {
        val fixture = UndecodableFixture()
        val first = fixture.open()
        val undecodableId = first.mutate(fixture.bad, fixture.set, UNDECODABLE)
        first.mutate(fixture.bad, fixture.set, "second")
        first.close()

        val second = fixture.open()
        try {
            second.drain()

            assertEquals(listOf("second"), fixture.backend.pushedValues)
            assertEquals(emptyList(), second.pendingWrites())
            second.assertDeadLetter(undecodableId, generation = 1, attempts = 0)
        } finally {
            second.close()
        }
    }

    @Test
    fun undecodableConfirmedValue_parksTheWrite() = runTest {
        val fixture = UndecodableFixture()
        fixture.saved.write(fixture.bad, UNDECODABLE)
        val store = fixture.open()
        try {
            val mutationId = store.mutate(fixture.bad, fixture.set, "value")

            store.drain()

            assertEquals(emptyList(), fixture.backend.pushedValues)
            store.assertDeadLetter(mutationId, generation = 1, attempts = 0)
        } finally {
            store.close()
        }
    }

    @Test
    fun undecodableMergedValue_keepsTheConflictedWriteAndContinuesWithLaterNamespaces() = runTest {
        assertConflictedWriteIsRetained(
            fixture = UndecodableFixture(),
            merge = { UNDECODABLE },
            kind = MutationFailureKind.CODEC,
            detail = "conflict-merged-value-codec",
            resent = UNDECODABLE,
        )
    }

    @Test
    fun undecodableServerValue_keepsTheConflictedWriteAndContinuesWithLaterNamespaces() = runTest {
        assertConflictedWriteIsRetained(
            fixture = UndecodableFixture(fetched = UNDECODABLE),
            merge = { "merged" },
            kind = MutationFailureKind.TRANSPORT,
            detail = "conflict-recapture-failed",
            resent = "merged",
        )
    }

    @Test
    fun retryAfterTransportFailure_parksAWriteThatNoLongerDecodes() = runTest {
        val fixture = UndecodableFixture()
        val store = fixture.open()
        try {
            val retriedId = store.mutate(fixture.bad, fixture.set, "first")
            fixture.backend.pushBehavior = { _, _ -> error("offline") }
            store.drain(fixture.bad)
            fixture.backend.pushBehavior = { _, value -> MutationPresentAck(value, null, null) }
            fixture.codec.undecodable = "first"
            store.mutate(fixture.bad, fixture.set, "second")

            store.drain(fixture.bad)

            assertEquals(listOf("first", "second"), fixture.backend.pushedValues)
            assertEquals(emptyList(), store.pendingWrites())
            store.assertDeadLetter(retriedId, generation = 1, attempts = 1)
        } finally {
            store.close()
        }
    }
}

private const val BAD_NAMESPACE: String = "bad"
private const val UNDECODABLE: String = "undecodable"
private const val DECODE_FAILURE: String = "value can't be decoded"

private fun key(
    id: String,
    namespace: String,
): MutationsTestKey = MutationsTestKey(id, StoreNamespace(namespace))

private suspend fun TestScope.assertGlobalDrainContinues(laterKey: MutationsTestKey) {
    val fixture = UndecodableFixture()
    val store = fixture.open()
    val parked = mutableListOf<MutationParked>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        store.events.collect { event -> if (event is MutationParked) parked += event }
    }
    try {
        val undecodableId = store.mutate(fixture.bad, fixture.set, UNDECODABLE)
        store.mutate(laterKey, fixture.set, "second")

        store.drain()

        assertEquals(listOf("second"), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        store.assertDeadLetter(undecodableId, generation = 1, attempts = 0)
        testScheduler.runCurrent()
        assertEquals(listOf(undecodableId), parked.map(MutationParked::mutationId))
    } finally {
        store.close()
    }
}

/** The write stays queued through both kinds of drain and is sent once the codec can decode. */
private suspend fun TestScope.assertConflictedWriteIsRetained(
    fixture: UndecodableFixture,
    merge: () -> String,
    kind: MutationFailureKind,
    detail: String,
    resent: String,
) {
    val store = fixture.open(merge)
    val failed = mutableListOf<MutationFailed>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        store.events.collect { event -> if (event is MutationFailed) failed += event }
    }
    try {
        val conflictedId = store.mutate(fixture.bad, fixture.set, "mine")
        fixture.backend.pushBehavior = { _, _ ->
            throw StoreResults.exception(StoreResults.conflict(serverMeta = null, message = "conflict"))
        }
        store.drain(fixture.bad)
        fixture.backend.pushBehavior = { _, value -> MutationPresentAck(value, null, null) }
        store.mutate(key("good", namespace = "later"), fixture.set, "second")

        store.drain(overrideBackoff = true)

        assertEquals(listOf("mine", "second"), fixture.backend.pushedValues)
        val pending = store.pendingWrites().single()
        assertEquals(conflictedId, pending.mutationId)
        assertEquals(MutationPendingState.REFRESHING, pending.state)
        assertEquals(1, pending.attempt)
        assertEquals(emptyList(), store.deadLetters())
        testScheduler.runCurrent()
        val failure = failed.single()
        assertEquals(conflictedId, failure.mutationId)
        assertEquals(kind, failure.failure.kind)
        assertEquals(detail, failure.failure.detail)

        val thrown = assertFailsWith<IllegalStateException> { store.drain(fixture.bad) }
        assertEquals(DECODE_FAILURE, thrown.message)
        testScheduler.runCurrent()
        assertEquals(listOf(detail, detail), failed.map { event -> event.failure.detail })

        fixture.codec.undecodable = null
        store.drain(fixture.bad)

        assertEquals(listOf("mine", "second", resent), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
    } finally {
        store.close()
    }
}

private suspend fun MutationStore<MutationsTestKey, String>.assertDeadLetter(
    mutationId: String,
    generation: Int,
    attempts: Int,
) {
    val letter = deadLetters().single()
    assertEquals(mutationId, letter.mutationId)
    assertEquals(BAD_NAMESPACE, letter.namespace)
    assertEquals(generation, letter.generation)
    assertEquals(attempts, letter.attempts)
    assertEquals(MutationFailureKind.CODEC, letter.failure.kind)
    assertEquals("value-codec-pre-ack", letter.failure.detail)
    assertEquals(DECODE_FAILURE, letter.failure.message)
}

private class SelectiveDecodeCodec : MutationCodec<String> {
    var undecodable: String? = UNDECODABLE

    override fun encode(value: String): ByteArray = value.encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): String =
        bytes.decodeToString().also { value -> check(value != undecodable) { DECODE_FAILURE } }
}

private class UndecodableFixture(
    private val fetched: String = "theirs",
) {
    val codec = SelectiveDecodeCodec()
    val bad: MutationsTestKey = key("entity", BAD_NAMESPACE)
    val backend = FakeBackend()
    val saved = FakeSourceOfTruth<MutationsTestKey, String>()
    private val journal = InMemoryMutationJournalStorage()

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

    fun open(merge: (() -> String)? = null): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver =
                MutationKeyResolver { identity -> key(identity.canonicalId, identity.namespace) },
            valueCodecVersion = 1,
            valueCodec = codec,
        ) {
            fetcherOfResult { FetcherResult.Success(fetched) }
            persistence(saved)
            journalStorage(journal)
            if (merge != null) {
                conflicts {
                    merge { _, _, _ ->
                        MutationConflictResolution.Retry(MutationPresence.Present(merge()))
                    }
                }
            }
        }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
