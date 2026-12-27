@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Origin
import kotlin.test.Test
import kotlin.test.assertEquals

/** The server accepts a write while a fetch runs that read the server before it. */
class MutationDuringFetchTest {
    private val key = MutationsTestKey("note")
    private val backend = FakeBackend(fallbackValue = "old")
    private val fetchReadTheServer = CompletableDeferred<Unit>()
    private val answerArrives = CompletableDeferred<Unit>()

    @Test
    fun get_returnsTheAcceptedValue() = withStore { store, set ->
        val read = async { store.get(key) }
        fetchReadTheServer.await()
        store.mutate(key, set, "new")
        store.drain()
        answerArrives.complete(Unit)

        assertEquals("new", read.await())
        assertEquals("new", store.get(key, Freshness.LocalOnly))
        assertEquals(1, backend.fetchCount)
    }

    @Test
    fun stream_neverShowsTheOlderValue() = withStore { store, set ->
        store.stream(key).test {
            fetchReadTheServer.await()
            store.mutate(key, set, "new")
            assertEquals("new", awaitData().value)
            store.drain()
            val accepted = awaitConfirmed()
            assertEquals("new", accepted.value)
            assertEquals(Origin.SOT, accepted.origin)
            assertEquals(false, accepted.refreshing)

            backend.seed(key, "newer")
            answerArrives.complete(Unit)
            // The next value is the newer one, so the stream did not show the older one.
            assertEquals("newer", store.get(key, Freshness.MustBeFresh))
            assertEquals("newer", awaitConfirmed().value)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun withStore(
        block: suspend TestScope.(
            MutationStore<MutationsTestKey, String>,
            MutatorRef<MutationsTestKey, String, String>,
        ) -> Unit,
    ) = runTest {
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
        backend.loadGate = {
            fetchReadTheServer.complete(Unit)
            answerArrives.await()
        }
        val store =
            mutationStore(
                registry = registry,
                server = backend,
                keyResolver = MutationsTestKeyResolver,
                valueCodecVersion = 1,
                valueCodec = FixtureStringArgsCodec,
            ) {
                fetcherOfResult { backend.loadResult(it) }
            }
        try {
            block(store, set)
        } finally {
            answerArrives.complete(Unit)
            store.close()
        }
    }
}
