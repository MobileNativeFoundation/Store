@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class MutationAliasStreamRaceTest {
    @Test
    fun localOnlyStream_showsNoAbsenceWhileCreateMovesToCanonicalKey() =
        runBlocking(Dispatchers.Default) {
            // The reroute races the old key's retired projection, so one round proves nothing.
            val rounds =
                withTimeout(60.seconds) {
                    (0 until ROUNDS).chunked(PARALLEL_ROUNDS).flatMap { chunk ->
                        chunk.map { round -> async { resultsWhileCreateMoves(round) } }.awaitAll()
                    }
                }

            val withAbsence = rounds.filter { results -> results.any { it !is StoreResult.Data } }
            assertEquals(emptyList(), withAbsence)
        }

    /** Every result from the optimistic value through the confirmed value under the new key. */
    private suspend fun resultsWhileCreateMoves(round: Int): List<StoreResult<String>> {
        lateinit var create: MutatorRef<MutationsTestKey, String, String>
        val registry =
            mutatorRegistry<MutationsTestKey, String> {
                create = create("create", 1, FixtureStringArgsCodec, noStales()) { it }
            }
        val store =
            mutationStore(
                registry,
                RekeyingServer,
                MutationsTestKeyResolver,
                1,
                FixtureStringArgsCodec,
            ) {
                fetcher { error("LocalOnly must not fetch") }
            }
        val key = MutationsTestKey("draft-$round")

        return try {
            store.mutate(key, create, "draft")
            coroutineScope {
                val optimisticSeen = Channel<Unit>(Channel.CONFLATED)
                launch {
                    optimisticSeen.receive()
                    store.drain()
                }
                store
                    .stream(key, Freshness.LocalOnly)
                    .transformWhile { result ->
                        emit(result)
                        optimisticSeen.trySend(Unit)
                        (result as? StoreResult.Data)?.value != "confirmed"
                    }.toList()
            }
        } finally {
            store.close()
        }
    }

    private object RekeyingServer : MutationServer<MutationsTestKey, String> {
        override suspend fun push(
            request: MutationPush<MutationsTestKey, String>,
        ): MutationAck<MutationsTestKey, String> =
            MutationPresentAck(
                authoritative = "confirmed",
                etag = null,
                canonicalKey = MutationsTestKey("server-${request.key.canonicalId()}"),
            )

        override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
            MutationRetirementAck(request.retiredThroughSequence)
    }

    private companion object {
        const val ROUNDS = 1_000
        const val PARALLEL_ROUNDS = 20
    }
}
