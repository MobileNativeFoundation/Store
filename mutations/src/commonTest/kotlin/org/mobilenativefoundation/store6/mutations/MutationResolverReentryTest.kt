@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest as coroutineRunTest
import kotlinx.coroutines.withTimeoutOrNull
import org.mobilenativefoundation.store6.core.seam.StoreWriteHandle
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.testing.TestWallClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A key resolver is consumer code, so it can call drain on the store that is resolving a key.
 * Each test re-enters drain once from the resolver. A drain that calls the resolver while it holds
 * a lock never returns, and virtual time then ends the wait.
 */
class MutationResolverReentryTest {
    @Test
    fun globalDrain_resolverReentersKeyedDrainOfSameKey() = runTest {
        val fixture = ReentryFixture()
        val key = MutationsTestKey("entity")
        fixture.engine.mutate(key, fixture.set, "value")
        fixture.engine.clearLiveKeyCache()
        fixture.onResolve = { fixture.engine.drain(key) }

        fixture.assertCompletes { fixture.engine.drain() }

        assertEquals(listOf("entity"), fixture.resolved)
        assertEquals(listOf("value"), fixture.backend.pushedValues)
        assertEquals(emptyList(), fixture.engine.pendingWrites())
    }

    @Test
    fun globalDrain_resolverReentersKeyedDrainOfOtherKeyInNamespace() = runTest {
        val fixture = ReentryFixture()
        val other = MutationsTestKey("other")
        fixture.engine.mutate(MutationsTestKey("entity"), fixture.set, "value")
        fixture.engine.mutate(other, fixture.set, "other-value")
        fixture.engine.clearLiveKeyCache()
        fixture.onResolve = { fixture.engine.drain(other) }

        fixture.assertCompletes { fixture.engine.drain() }

        assertEquals(listOf("other-value", "value"), fixture.backend.pushedValues)
        assertEquals(emptyList(), fixture.engine.pendingWrites())
    }

    @Test
    fun globalDrain_waitsForKeyThatTookNamespaceDuringResolution() = runTest {
        val fixture = ReentryFixture()
        val other = MutationsTestKey("other")
        fixture.engine.mutate(MutationsTestKey("entity"), fixture.set, "value")
        fixture.engine.mutate(other, fixture.set, "other-value")
        fixture.engine.clearLiveKeyCache()
        val releaseOther = CompletableDeferred<Unit>()
        fixture.backend.pushBehavior = { key, value ->
            if (key.identity() == other.identity()) releaseOther.await()
            MutationPresentAck(value, "etag", null)
        }
        fixture.onResolve = {
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                fixture.engine.drain(other)
            }
        }

        val globalPass = backgroundScope.launch { fixture.engine.drain() }
        testScheduler.runCurrent()
        assertEquals(listOf("other-value"), fixture.backend.pushedValues)
        assertTrue(globalPass.isActive)
        releaseOther.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(globalPass.isCompleted)
        assertEquals(listOf("other-value", "value"), fixture.backend.pushedValues)
        assertEquals(emptyList(), fixture.engine.pendingWrites())
    }

    @Test
    fun globalDrain_resolverReentersGlobalDrain() = runTest {
        val fixture = ReentryFixture()
        fixture.engine.mutate(MutationsTestKey("entity"), fixture.set, "value")
        fixture.engine.clearLiveKeyCache()
        fixture.onResolve = { fixture.engine.drain() }

        fixture.assertCompletes { fixture.engine.drain() }

        assertEquals(listOf("value"), fixture.backend.pushedValues)
        assertEquals(emptyList(), fixture.engine.pendingWrites())
    }

    @Test
    fun keyedDrainThroughAlias_resolverReentersDrainOfSameKey() = runTest {
        val fixture = ReentryFixture()
        val provisional = MutationsTestKey("provisional")
        fixture.redirect(from = "provisional", to = "canonical")
        fixture.engine.mutate(provisional, fixture.set, "created")
        fixture.engine.drain(provisional)
        fixture.engine.mutate(MutationsTestKey("canonical"), fixture.set, "updated")
        fixture.engine.clearLiveKeyCache()
        fixture.onResolve = { fixture.engine.drainKeyResolvedOrRecord(provisional) }

        fixture.assertCompletes { fixture.engine.drainKeyResolvedOrRecord(provisional) }

        assertEquals(listOf("created", "updated"), fixture.backend.pushedValues)
        assertEquals(emptyList(), fixture.engine.pendingWrites())
    }

    @Test
    fun acknowledgedRedirect_resolverReentersDrainOfSameKey() = runTest {
        val fixture = ReentryFixture()
        val provisional = MutationsTestKey("provisional")
        fixture.redirect(from = "provisional", to = "canonical")
        fixture.engine.mutate(provisional, fixture.set, "created")
        fixture.handle.beforeApply = {
            fixture.handle.beforeApply = null
            error("adoption offline")
        }
        assertNotNull(runCatching { fixture.engine.drain(provisional) }.exceptionOrNull())
        fixture.engine.clearLiveKeyCache()
        fixture.onResolve = { fixture.engine.drain(provisional) }

        fixture.assertCompletes { fixture.engine.drain(provisional) }

        assertEquals("canonical", fixture.resolved.first())
        assertEquals(listOf("created"), fixture.backend.pushedValues)
        assertEquals(listOf("canonical"), fixture.handle.applied)
        assertEquals(emptyList(), fixture.engine.pendingWrites())
    }

    @Test
    fun effectTarget_resolverReentersDrainOfSameKey() = runTest {
        val fixture = ReentryFixture(staleKeys = setOf(MutationsTestKey("list")))
        val key = MutationsTestKey("entity")
        fixture.engine.mutate(key, fixture.set, "value")
        fixture.onResolve = { fixture.engine.drain(key) }

        fixture.assertCompletes { fixture.engine.drain(key) }

        assertEquals("list", fixture.resolved.first())
        assertEquals(listOf("value"), fixture.backend.pushedValues)
        assertEquals(listOf("entity", "list"), fixture.handle.markedStale)
        assertEquals(emptyList(), fixture.engine.pendingWrites())
    }
}

private class ReentryFixture(
    staleKeys: Set<MutationsTestKey> = emptySet(),
) {
    lateinit var set: MutatorRef<MutationsTestKey, String, String>
    val backend = FakeBackend()
    val handle = ReentryHandle()
    val resolved = mutableListOf<String>()

    /** Runs inside the first resolver call only. */
    var onResolve: (suspend () -> Unit)? = null

    private val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            set =
                mutator(
                    id = "set",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = typedStales(keys = staleKeys),
                ) { _, value -> MutationPresence.Present(value) }
        }

    val engine: MutationEngine<MutationsTestKey, String> =
        MutationEngine(
            registry = registry,
            server = backend,
            journal =
                StorageBackedMutationJournal<String>(
                    storage = InMemoryMutationJournalStorage(),
                    registrations = registry.registrations,
                    hydrateOnFirstUse = true,
                ),
            keyResolver =
                MutationKeyResolver { identity ->
                    resolved += identity.canonicalId
                    val reenter = onResolve
                    onResolve = null
                    reenter?.invoke()
                    MutationsTestKeyResolver.resolve(identity)
                },
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
            baseReader = { "base" },
            wallClock = TestWallClock(100L),
        ).also { it.bind(handle) }

    fun redirect(
        from: String,
        to: String,
    ) {
        backend.pushBehavior = { key, value ->
            MutationPresentAck(value, "etag", MutationsTestKey(to).takeIf { key.canonicalId() == from })
        }
    }

    suspend fun assertCompletes(drain: suspend () -> Unit) {
        assertNotNull(
            withTimeoutOrNull(5.seconds) { drain() },
            "drain never returned after its resolver re-entered drain",
        )
    }
}

private class ReentryHandle : StoreWriteHandle<MutationsTestKey, String> {
    var beforeApply: (() -> Unit)? = null
    val applied = mutableListOf<String>()
    val markedStale = mutableListOf<String>()

    override suspend fun apply(
        key: MutationsTestKey,
        value: String,
    ) {
        beforeApply?.invoke()
        applied += key.canonicalId()
    }

    override suspend fun markStale(key: MutationsTestKey) {
        markedStale += key.canonicalId()
    }

    override suspend fun confirmFresh(
        key: MutationsTestKey,
        etag: String?,
    ) = Unit
}

private fun runTest(testBody: suspend TestScope.() -> Unit): TestResult =
    coroutineRunTest(timeout = 25.seconds, testBody = testBody)
