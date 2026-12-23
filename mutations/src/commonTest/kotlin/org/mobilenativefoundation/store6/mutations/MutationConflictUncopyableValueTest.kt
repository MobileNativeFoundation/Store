@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.seam.StoreResults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A conflict when the codec can't copy the server's current value. */
class MutationConflictUncopyableValueTest {
    @Test
    fun valueThatCannotBeEncoded_letsTheServerWinWithoutAMerge() = runTest {
        assertServerWins(EncodeFailingCodec)
    }

    @Test
    fun valueThatCannotBeDecoded_letsTheServerWinWithoutAMerge() = runTest {
        assertServerWins(DecodeFailingCodec)
    }

    @Test
    fun valueThatCannotBeEncoded_movesTheWriteToDeadLettersWithAMerge() = runTest {
        assertConflictedWriteParks(EncodeFailingCodec, message = ENCODE_FAILURE)
    }

    @Test
    fun valueThatCannotBeDecoded_movesTheWriteToDeadLettersWithAMerge() = runTest {
        assertConflictedWriteParks(DecodeFailingCodec, message = DECODE_FAILURE)
    }
}

private const val SERVER_VALUE: String = "theirs"
private const val ENCODE_FAILURE: String = "value can't be encoded"
private const val DECODE_FAILURE: String = "value can't be decoded"

private object EncodeFailingCodec : MutationCodec<String> by FixtureStringArgsCodec {
    override fun encode(value: String): ByteArray {
        check(value != SERVER_VALUE) { ENCODE_FAILURE }
        return FixtureStringArgsCodec.encode(value)
    }
}

private object DecodeFailingCodec : MutationCodec<String> by FixtureStringArgsCodec {
    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): String =
        FixtureStringArgsCodec.decode(version, bytes).also { value ->
            check(value != SERVER_VALUE) { DECODE_FAILURE }
        }
}

private suspend fun assertServerWins(codec: MutationCodec<String>) {
    val fixture = ConflictFixture()
    val store = fixture.open(codec)
    try {
        store.mutate(fixture.conflicted, fixture.set, "first")
        store.mutate(fixture.other, fixture.set, "second")

        store.drain(fixture.conflicted)
        store.drain(fixture.conflicted)
        store.drain()

        assertEquals(listOf("first", "second"), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        assertEquals(emptyList(), store.deadLetters())
        assertEquals(SERVER_VALUE, store.get(fixture.conflicted, Freshness.LocalOnly))
    } finally {
        store.close()
    }
}

/** The store never calls the merge, and the other write in the namespace is sent. */
private suspend fun assertConflictedWriteParks(
    codec: MutationCodec<String>,
    message: String,
) {
    val fixture = ConflictFixture()
    var merges = 0
    val store =
        fixture.open(codec) {
            merges += 1
            MutationConflictResolution.ServerWins
        }
    try {
        val conflictedId = store.mutate(fixture.conflicted, fixture.set, "first")
        store.mutate(fixture.other, fixture.set, "second")

        store.drain(fixture.conflicted)
        assertEquals(MutationPendingState.REFRESHING, store.pending(fixture.conflicted).single().state)
        store.drain(fixture.conflicted)
        store.drain()

        assertEquals(0, merges)
        assertEquals(listOf("first", "second"), fixture.backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        val letter = store.deadLetters().single()
        assertEquals(conflictedId, letter.mutationId)
        assertEquals(1, letter.generation)
        assertEquals(1, letter.attempts)
        assertEquals(MutationFailureKind.CODEC, letter.failure.kind)
        assertEquals("conflict-server-value-codec", letter.failure.detail)
        assertEquals(message, letter.failure.message)
        assertEquals(SERVER_VALUE, store.get(fixture.conflicted, Freshness.LocalOnly))
    } finally {
        store.close()
    }
}

private class ConflictFixture {
    val conflicted = MutationsTestKey("conflicted")
    val other = MutationsTestKey("other")
    val backend =
        FakeBackend().apply {
            pushBehavior = { key, value ->
                if (key.canonicalId() == conflicted.canonicalId()) {
                    throw StoreResults.exception(StoreResults.conflict(null, "conflict"), null)
                }
                MutationPresentAck(value, null, null)
            }
        }
    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    private val registry =
        mutatorRegistry<MutationsTestKey, String> {
            set =
                upsert(
                    id = "set",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { _, value -> MutationPresence.Present(value) }
        }

    fun open(
        codec: MutationCodec<String>,
        merge: (() -> MutationConflictResolution<String>)? = null,
    ): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver = MutationKeyResolver { identity -> MutationsTestKey(identity.canonicalId) },
            valueCodecVersion = 1,
            valueCodec = codec,
        ) {
            fetcher { SERVER_VALUE }
            if (merge != null) conflicts { merge { _, _, _ -> merge() } }
        }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
