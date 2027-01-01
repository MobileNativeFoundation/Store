@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.testing.FakeSourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** Runs concurrent drains on several threads, which virtual time cannot interleave. */
class MutationConcurrentDrainTest {
    @Test
    fun parallelKeyedDrains_doNotFailEachOther() =
        assertParallelDrainsComplete(globalDrains = 0)

    @Test
    fun parallelKeyedAndGlobalDrains_doNotFailEachOther() =
        assertParallelDrainsComplete(globalDrains = 2)

    @Test
    fun globalDrain_continuesWhenAKeyedDrainFinishesTheWriteThatFailedLocally() =
        runBlocking(Dispatchers.Default) {
            withTimeout(2.minutes) {
                repeat(LOCAL_FAILURE_ROUNDS) { assertGlobalDrainOutlivesKeyedRecovery() }
            }
        }
}

/**
 * The first local write for one key fails after a keyed drain of that key has started, so the
 * keyed drain can finish the write before the global drain handles the failure.
 */
private suspend fun assertGlobalDrainOutlivesKeyedRecovery(): Unit =
    coroutineScope {
        val mutations = ConcurrentDrainMutations()
        val backend = ConcurrentDrainServer()
        val failing = MutationsTestKey("entity", StoreNamespace("a"))
        val later = MutationsTestKey("entity", StoreNamespace("b"))
        val saved = FakeSourceOfTruth<MutationsTestKey, String>()
        val scope = this
        var keyed: Job? = null
        lateinit var store: MutationStore<MutationsTestKey, String>
        store =
            mutationStore(
                registry = mutations.registry,
                server = backend,
                keyResolver = concurrentDrainKeyResolver(),
                valueCodecVersion = 1,
                valueCodec = FixtureStringArgsCodec,
            ) {
                fetcher { error("concurrent drains never fetch") }
                persistence(
                    object : SourceOfTruth<MutationsTestKey, String> by saved {
                        override suspend fun write(key: MutationsTestKey, value: String) {
                            if (key == failing && keyed == null) {
                                keyed = scope.launch(Dispatchers.Unconfined) { store.drain(failing) }
                                error("local write failed")
                            }
                            saved.write(key, value)
                        }
                    },
                )
            }
        try {
            store.mutate(failing, mutations.set, "value")
            store.mutate(later, mutations.set, "value")

            store.drain()
            checkNotNull(keyed).join()

            assertEquals(emptyList(), store.pendingWrites().map(PendingIntent::mutationId))
        } finally {
            store.close()
        }
    }

private fun assertParallelDrainsComplete(globalDrains: Int): Unit =
    runBlocking(Dispatchers.Default) {
        withTimeout(2.minutes) {
            repeat(ROUNDS) {
                val mutations = ConcurrentDrainMutations()
                val backend = ConcurrentDrainServer()
                val store =
                    mutationStore(
                        registry = mutations.registry,
                        server = backend,
                        keyResolver = concurrentDrainKeyResolver(),
                        valueCodecVersion = 1,
                        valueCodec = FixtureStringArgsCodec,
                    ) {
                        fetcher { error("concurrent drains never fetch") }
                    }
                try {
                    val keys =
                        List(NAMESPACES) { index ->
                            MutationsTestKey("entity", StoreNamespace("namespace-$index"))
                        }
                    keys.forEach { key -> store.mutate(key, mutations.set, "value") }

                    val keyed = keys.map { key -> async { runCatching { store.drain(key) } } }
                    val global = List(globalDrains) { async { runCatching { store.drain() } } }

                    val failures = (keyed + global).awaitAll().mapNotNull { it.exceptionOrNull() }
                    assertEquals(emptyList(), failures.map(Throwable::toString))
                    store.drain()
                    assertEquals(emptyList(), store.pendingWrites().map(PendingIntent::mutationId))
                } finally {
                    store.close()
                }
            }
        }
    }

private const val NAMESPACES: Int = 8
private const val ROUNDS: Int = 3_000
private const val LOCAL_FAILURE_ROUNDS: Int = 50

private fun concurrentDrainKeyResolver(): MutationKeyResolver<MutationsTestKey> =
    MutationKeyResolver { identity ->
        MutationsTestKey(identity.canonicalId, StoreNamespace(identity.namespace))
    }

private class ConcurrentDrainMutations {
    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            set =
                create(
                    id = "set",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { value -> value }
        }
}

private class ConcurrentDrainServer : MutationServer<MutationsTestKey, String> {
    override suspend fun push(
        request: MutationPush<MutationsTestKey, String>,
    ): MutationAck<MutationsTestKey, String> =
        MutationPresentAck(
            authoritative = (request.mine as MutationPresence.Present).value,
            etag = null,
            canonicalKey = null,
        )

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(request.retiredThroughSequence)
}
