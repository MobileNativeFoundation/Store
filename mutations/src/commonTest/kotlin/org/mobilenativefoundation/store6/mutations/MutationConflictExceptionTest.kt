@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.seam.StoreResults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** [MutationServer.push] throws a [MutationConflictException]. */
class MutationConflictExceptionTest {
    @Test
    fun conflict_isMergedAndSentAgain() =
        runTest {
            val fixture = ConflictExceptionFixture(this)
            fixture.backend.pushBehavior = { _, value ->
                if (fixture.backend.receivedPushes.size == 1) throw MutationConflictException("changed", ServerMeta)
                MutationPresentAck(value, null, null)
            }
            val store = fixture.open()
            val observed = mutableListOf<MutationConflictObserved>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.events.collect { event -> if (event is MutationConflictObserved) observed += event }
            }
            store.mutate(fixture.key, fixture.set, "mine")

            repeat(2) { store.drain(fixture.key) }
            testScheduler.runCurrent()

            assertEquals(listOf("mine", "merged mine"), fixture.backend.pushedValues)
            assertEquals(emptyList(), store.pendingWrites())
            assertEquals(emptyList(), store.deadLetters())
            assertEquals("etag", observed.single().serverMeta?.etag)
            assertEquals(7L, observed.single().serverMeta?.writtenAtEpochMillis)
            store.close()
        }

    @Test
    fun conflictThrownInAnotherContext_keepsTheServerMetadata() =
        runTest {
            val fixture = ConflictExceptionFixture(this)
            fixture.backend.pushBehavior = { _, _ ->
                withContext(Dispatchers.Default) { throw MutationConflictException("changed", ServerMeta) }
            }
            val store = fixture.open()
            val observed = mutableListOf<MutationConflictObserved>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.events.collect { event -> if (event is MutationConflictObserved) observed += event }
            }
            store.mutate(fixture.key, fixture.set, "mine")

            store.drain(fixture.key)
            testScheduler.runCurrent()

            assertEquals("etag", observed.single().serverMeta?.etag)
            store.close()
        }

    @Test
    fun repeatedConflict_endsLikeOneFromStoreResults() =
        runTest {
            val message = "changed on the server\nat the second line"
            val fromException = repeatedConflict(this) { throw MutationConflictException(message) }
            val fromStoreResults =
                repeatedConflict(this) { throw StoreResults.exception(StoreResults.conflict(null, message)) }

            for (letter in listOf(fromException, fromStoreResults)) {
                assertEquals(MutationFailureKind.CONFLICT, letter.failure.kind)
                assertEquals("changed on the server", letter.failure.message)
                assertEquals(3, letter.generation)
                assertEquals(MutationAcceptance.NOT_ACCEPTED, letter.acceptance)
            }
        }

    @Test
    fun exception_carriesItsArguments() {
        val cause = IllegalStateException("HTTP 412")
        val full = MutationConflictException("changed", ServerMeta, cause)

        assertEquals("changed", full.message)
        assertSame(ServerMeta, full.serverMeta)
        assertSame(cause, full.cause)
        assertNull(MutationConflictException("changed").serverMeta)
    }

    private suspend fun repeatedConflict(
        scope: TestScope,
        signal: () -> Nothing,
    ): DeadLetter {
        val fixture = ConflictExceptionFixture(scope)
        fixture.backend.pushBehavior = { _, _ -> signal() }
        val store = fixture.open()
        store.mutate(fixture.key, fixture.set, "mine")
        repeat(3) { store.drain(fixture.key) }
        return store.deadLetters().single().also { store.close() }
    }

    private object ServerMeta : StoreMeta {
        override val writtenAtEpochMillis: Long = 7L
        override val etag: String = "etag"
    }
}

private class ConflictExceptionFixture(
    private val scope: TestScope,
) {
    val key: MutationsTestKey = MutationsTestKey("entity")
    val backend = FakeBackend()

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
            keyResolver = MutationsTestKeyResolver,
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            dispatcher(StandardTestDispatcher(scope.testScheduler))
            fetcherOfResult(backend::loadResult)
            conflicts {
                merge { _, mine, _ ->
                    val value = (mine as MutationPresence.Present).value
                    MutationConflictResolution.Retry(MutationPresence.Present("merged $value"))
                }
            }
        }
}
