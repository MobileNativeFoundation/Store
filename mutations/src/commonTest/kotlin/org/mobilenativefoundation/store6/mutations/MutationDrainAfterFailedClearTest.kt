@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.testing.TestWallClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** Drains after a clear that deleted the value but could not delete its bookkeeping record. */
class MutationDrainAfterFailedClearTest {
    @Test
    fun clear_drainPushesTheWriteWithAnAbsentBase() = runTest {
        assertDrainPushesAbsentBase { clear(KEY) }
    }

    @Test
    fun clearNamespace_drainPushesTheWriteWithAnAbsentBase() = runTest {
        assertDrainPushesAbsentBase { clearNamespace(KEY.namespace) }
    }

    @Test
    fun clearAll_drainPushesTheWriteWithAnAbsentBase() = runTest {
        assertDrainPushesAbsentBase { clearAll() }
    }

    @Test
    fun clearDuringConflictRefresh_drainReturns() = runTest {
        val clock = TestWallClock(100L)
        val backend = FakeBackend()
        backend.pushBehavior = { _, _ ->
            throw StoreResults.exception(
                StoreResults.conflict(null, "conflict"),
                IllegalStateException("conflict"),
            )
        }
        var fetches = 0
        lateinit var set: MutatorRef<MutationsTestKey, String, String>
        lateinit var store: MutationStore<MutationsTestKey, String>
        store =
            store(backend, { set = it }) {
                wallClock(clock)
                fetcher {
                    // The second fetch refreshes the conflicted write.
                    if (++fetches == 2) assertFailsWith<StoreException> { store.clear(KEY) }
                    "server"
                }
            }

        try {
            store.get(KEY)
            store.mutate(KEY, set, "mine")
            store.drain(KEY)
            clock.advanceBy(2.seconds)

            store.drain(KEY)
            assertEquals(2, fetches)
            assertEquals(0, store.pending(KEY).size)
        } finally {
            store.close()
        }
    }

    private suspend fun assertDrainPushesAbsentBase(
        clear: suspend MutationStore<MutationsTestKey, String>.() -> Unit,
    ) {
        val backend = FakeBackend()
        lateinit var set: MutatorRef<MutationsTestKey, String, String>
        val store = store(backend, { set = it }) { fetcher { "server" } }

        try {
            store.get(KEY)
            assertFailsWith<StoreException> { store.clear() }
            store.mutate(KEY, set, "mine")
            store.drain(KEY)

            val push = backend.receivedPushes.single()
            assertSame(MutationPresence.Absent, push.base)
            assertNull(push.baseMeta)
            assertEquals(0, store.pending(KEY).size)
        } finally {
            store.close()
        }
    }

    private fun store(
        backend: FakeBackend,
        registered: (MutatorRef<MutationsTestKey, String, String>) -> Unit,
        configure: MutationStoreBuilder<MutationsTestKey, String>.() -> Unit,
    ): MutationStore<MutationsTestKey, String> =
        mutationStore(
            registry =
                mutatorRegistry {
                    registered(
                        upsert(
                            id = "set",
                            version = 1,
                            codec = FixtureStringArgsCodec,
                            stales = noStales(),
                        ) { _, value -> MutationPresence.Present(value) },
                    )
                },
            server = backend,
            keyResolver = MutationsTestKeyResolver,
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            bookkeeper(FailingForgetBookkeeper())
            configure()
        }

    /** Never deletes a record. Fails a drain that reads the status without end. */
    private class FailingForgetBookkeeper(
        private val records: Bookkeeper = MutationBookkeeper(),
    ) : Bookkeeper by records {
        private var statusReads = 0

        override suspend fun status(key: StoreKey): KeyStatus? {
            check(++statusReads <= 100) { "The status was read more than 100 times." }
            return records.status(key)
        }

        override suspend fun forget(key: StoreKey) = error("forget failed")

        override suspend fun forgetNamespace(namespace: StoreNamespace) = error("forget failed")

        override suspend fun forgetAll() = error("forget failed")
    }

    private companion object {
        val KEY = MutationsTestKey("failed-clear")
    }
}
