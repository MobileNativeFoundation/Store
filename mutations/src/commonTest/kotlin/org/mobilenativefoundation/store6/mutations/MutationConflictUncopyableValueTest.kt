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

/** A conflict without a merge policy, when the codec can't copy the server's current value. */
class MutationConflictUncopyableValueTest {
    @Test
    fun valueThatCannotBeEncoded_letsTheServerWin() = runTest {
        assertServerWins(
            object : MutationCodec<String> by FixtureStringArgsCodec {
                override fun encode(value: String): ByteArray {
                    check(value != SERVER_VALUE) { "value can't be encoded" }
                    return FixtureStringArgsCodec.encode(value)
                }
            },
        )
    }

    @Test
    fun valueThatCannotBeDecoded_letsTheServerWin() = runTest {
        assertServerWins(
            object : MutationCodec<String> by FixtureStringArgsCodec {
                override fun decode(
                    version: Int,
                    bytes: ByteArray,
                ): String =
                    FixtureStringArgsCodec.decode(version, bytes).also { value ->
                        check(value != SERVER_VALUE) { "value can't be decoded" }
                    }
            },
        )
    }
}

private const val SERVER_VALUE: String = "theirs"

private suspend fun assertServerWins(codec: MutationCodec<String>) {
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
    val registry =
        mutatorRegistry<MutationsTestKey, String> {
            set =
                upsert(
                    id = "set",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { _, value -> MutationPresence.Present(value) }
        }
    val store =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver = MutationKeyResolver { identity -> MutationsTestKey(identity.canonicalId) },
            valueCodecVersion = 1,
            valueCodec = codec,
        ) {
            fetcher { SERVER_VALUE }
        }
    try {
        store.mutate(conflicted, set, "first")
        store.mutate(other, set, "second")

        store.drain(conflicted)
        store.drain(conflicted)
        store.drain()

        assertEquals(listOf("first", "second"), backend.pushedValues)
        assertEquals(emptyList(), store.pendingWrites())
        assertEquals(emptyList(), store.deadLetters())
        assertEquals(SERVER_VALUE, store.get(conflicted, Freshness.LocalOnly))
    } finally {
        store.close()
    }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
