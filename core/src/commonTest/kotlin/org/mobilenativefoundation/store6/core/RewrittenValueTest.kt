package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** A value is written again while the reader is still behind the earlier writes. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class RewrittenValueTest {
    private val key = TestKey("1")

    @Test
    fun rowOfTheFirstWriteDuringTheLastOne_neverBringsBackTheValueBetween() =
        runTest {
            // The reader delivers the row that it queried after the first write.
            rewrites { source, write -> source.duringWrite = { deliverRow(source) }; write() }
        }

    @Test
    fun rowOfTheFirstWriteAfterTheLastOne_neverBringsBackTheValueBetween() =
        runTest {
            rewrites { _, write -> write() }
        }

    private suspend fun TestScope.rewrites(lastWrite: suspend (SlowSource, suspend () -> Unit) -> Unit) {
        val source = SlowSource()
        val store =
            store<TestKey, String> {
                dispatcher(StandardTestDispatcher(testScheduler))
                persistence(source)
                fetcher { awaitCancellation() }
            }
        val handle = assertNotNull(store.runtime()).writeHandle
        val values = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(key, Freshness.LocalOnly).collect { if (it is StoreResult.Data) values += it.value }
        }
        // The stream queries the source once itself before it opens the shared reader.
        repeat(2) { deliverRow(source) }

        handle.apply(key, "x")
        runCurrent()
        handle.apply(key, "y")
        runCurrent()
        lastWrite(source) { handle.apply(key, "x") }
        source.duringWrite = {}
        val reads = mutableListOf(store.get(key, Freshness.LocalOnly))
        repeat(4) {
            deliverRow(source)
            reads += store.get(key, Freshness.LocalOnly)
        }

        assertEquals(setOf("x"), reads.toSet(), "$reads")
        assertEquals(listOf("x"), values)

        // The store still follows other writers after that.
        source.row.value = "z"
        repeat(4) { deliverRow(source) }
        assertEquals("z", store.get(key, Freshness.LocalOnly))
        assertEquals(listOf("x", "z"), values)
        store.close()
    }

    private fun TestScope.deliverRow(source: SlowSource) {
        runCurrent()
        source.deliveries.trySend(Unit)
        runCurrent()
    }

    /** Queries the row at once, and delivers each result only after a signal in [deliveries]. */
    private class SlowSource : SingleRowTestSourceOfTruth<String> {
        val row = MutableStateFlow<String?>(null)
        val deliveries = Channel<Unit>(Channel.CONFLATED)
        var duringWrite: () -> Unit = {}

        override fun reader(key: TestKey): Flow<String?> =
            flow {
                row.buffer(ROWS).collect { queried ->
                    deliveries.receive()
                    emit(queried)
                }
            }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            duringWrite()
            row.value = value
        }

        override suspend fun delete(key: TestKey) {
            row.value = null
        }
    }

    private companion object {
        const val ROWS = 100
    }
}
