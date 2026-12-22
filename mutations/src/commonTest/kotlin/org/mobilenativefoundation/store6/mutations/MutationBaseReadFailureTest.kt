@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.testing.FakeSourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A failed read of the confirmed value that a new attempt starts from. */
class MutationBaseReadFailureTest {
    @Test
    fun globalDrain_continuesWithLaterNamespaces() = runTest {
        assertGlobalDrainContinues(laterKey = key("good", namespace = "later"))
    }

    @Test
    fun globalDrain_continuesWithLaterKeysInTheSameNamespace() = runTest {
        assertGlobalDrainContinues(laterKey = key("good", namespace = UNREADABLE_NAMESPACE))
    }

    @Test
    fun keyedDrain_publishesTheFailureAndThrowsIt() = runTest {
        val fixture = BaseReadFixture()
        val events = collectFailures(fixture.store)
        try {
            val mutationId = fixture.store.mutate(fixture.unreadable, fixture.set, "value")

            val exposed =
                assertFailsWith<StoreException> { fixture.store.drain(fixture.unreadable) }

            assertTrue(assertNotNull(exposed.message).contains(READ_FAILURE), exposed.message)
            fixture.assertStillPending(mutationId)
            testScheduler.runCurrent()
            assertBaseReadFailure(events.single(), mutationId)
        } finally {
            fixture.store.close()
        }
    }

    @Test
    fun globalDrain_propagatesCancellationWithoutPublishingFailure() = runTest {
        val fixture = BaseReadFixture()
        val events = collectFailures(fixture.store)
        fixture.readFailure = CancellationException("read cancelled")
        try {
            val mutationId = fixture.store.mutate(fixture.unreadable, fixture.set, "value")

            assertFailsWith<CancellationException> { fixture.store.drain() }

            fixture.assertStillPending(mutationId)
            testScheduler.runCurrent()
            assertEquals(emptyList(), events)
        } finally {
            fixture.store.close()
        }
    }

    @Test
    fun drain_throwsWhenTheStoreClosesDuringTheRead() = runTest {
        val drains =
            listOf<suspend (BaseReadFixture) -> Unit>(
                { fixture -> fixture.store.drain() },
                { fixture -> fixture.store.drain(fixture.unreadable) },
            )
        for (drain in drains) {
            val fixture = BaseReadFixture()
            fixture.onUnreadableRead = { fixture.store.close() }
            fixture.store.mutate(fixture.unreadable, fixture.set, "value")

            val failure = assertFailsWith<IllegalStateException> { drain(fixture) }

            assertEquals("Store is closed.", failure.message)
            assertEquals(emptyList(), fixture.backend.pushedValues)
        }
    }
}

private const val UNREADABLE_NAMESPACE: String = "unreadable"
private const val READ_FAILURE: String = "disk read failed"

private fun key(
    id: String,
    namespace: String,
): MutationsTestKey = MutationsTestKey(id, StoreNamespace(namespace))

private suspend fun TestScope.assertGlobalDrainContinues(laterKey: MutationsTestKey) {
    val fixture = BaseReadFixture()
    val events = collectFailures(fixture.store)
    try {
        val unreadableId = fixture.store.mutate(fixture.unreadable, fixture.set, "first")
        fixture.store.mutate(laterKey, fixture.set, "second")

        fixture.store.drain()

        assertEquals(listOf("second"), fixture.backend.pushedValues)
        fixture.assertStillPending(unreadableId)
        testScheduler.runCurrent()
        assertBaseReadFailure(events.single(), unreadableId)

        fixture.readFailure = null
        fixture.store.drain()

        assertEquals(listOf("second", "first"), fixture.backend.pushedValues)
        assertEquals(emptyList(), fixture.store.pendingWrites())
    } finally {
        fixture.store.close()
    }
}

private fun TestScope.collectFailures(
    store: MutationStore<MutationsTestKey, String>,
): List<MutationFailed> {
    val failures = mutableListOf<MutationFailed>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        store.events.collect { event -> if (event is MutationFailed) failures += event }
    }
    return failures
}

private fun assertBaseReadFailure(
    event: MutationFailed,
    mutationId: String,
) {
    assertEquals(mutationId, event.mutationId)
    assertEquals(UNREADABLE_NAMESPACE, event.identity.namespace)
    assertEquals("bad", event.identity.canonicalId)
    assertEquals(0, event.generation)
    assertEquals(MutationPendingState.PENDING, event.state)
    assertEquals(MutationFailureKind.PERSISTENCE, event.failure.kind)
    assertEquals("base-read-failed", event.failure.detail)
    assertTrue(event.failure.message.contains(READ_FAILURE), event.failure.message)
}

private class BaseReadFixture {
    val unreadable: MutationsTestKey = key("bad", UNREADABLE_NAMESPACE)
    val backend = FakeBackend()
    var readFailure: Throwable? = IllegalStateException(READ_FAILURE)
    var onUnreadableRead: () -> Unit = {}

    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    private val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            set =
                create(
                    id = "set",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { value -> value }
        }
    private val saved = FakeSourceOfTruth<MutationsTestKey, String>()

    val store: MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry = registry,
            server = backend,
            keyResolver =
                MutationKeyResolver { identity -> key(identity.canonicalId, identity.namespace) },
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            fetcher { error("base read scenarios never fetch") }
            persistence(
                object : SourceOfTruth<MutationsTestKey, String> by saved {
                    override fun reader(key: MutationsTestKey): Flow<String?> {
                        val source = saved.reader(key)
                        if (key.identity() != unreadable.identity()) return source
                        return flow {
                            onUnreadableRead()
                            readFailure?.let { failure -> throw failure }
                            source.collect { value -> emit(value) }
                        }
                    }
                },
            )
        }

    suspend fun assertStillPending(mutationId: String) {
        val pending = store.pendingWrites().single()
        assertEquals(mutationId, pending.mutationId)
        assertEquals(MutationPendingState.PENDING, pending.state)
        assertEquals(0, pending.attempt)
        assertEquals(emptyList(), store.deadLetters())
    }
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
