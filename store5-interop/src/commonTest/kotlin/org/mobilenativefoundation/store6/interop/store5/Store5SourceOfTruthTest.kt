@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.interop.store5

import app.cash.turbine.test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.StoreNamespace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth

class Store5SourceOfTruthTest {
    private val key = UserKey(1)

    @Test
    fun rowsFromStore5AreReadAndNewRowsAreConverted() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter = table.oneShot().adapted()

            assertEquals("old", adapter.reader(key).first())
            adapter.write(key, "new")
            assertEquals(mapOf(1 to "new"), table.rows.value)
        }

    @Test
    fun changeByOtherCodeReachesReadersOfAFlow() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))

            table.live().adapted().reader(key).test {
                assertEquals("old", awaitItem())
                table.rows.value = mapOf(1 to "from a DAO")
                assertEquals("from a DAO", awaitItem())
                table.rows.value = emptyMap()
                assertNull(awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun lateRowDoesNotReplaceANewerWrite() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val signals = MutableSharedFlow<String?>()
            var reads = 0
            // The first read stays open and reports what the test sends. Later reads see the table.
            val adapter =
                table
                    .live { id ->
                        flow {
                            reads += 1
                            emit(table.rows.value[id])
                            if (reads == 1) emitAll(signals)
                        }
                    }.adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                adapter.write(key, "new")
                assertEquals("new", awaitItem())

                signals.emit("old")
                runCurrent()

                expectNoEvents()
            }
        }

    @Test
    fun changeByOtherCodeDuringAFailedWriteIsEmitted() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        reader = { id -> table.rows.map { it[id] } },
                        writer = { _, _ ->
                            started.complete(Unit)
                            finish.await()
                            error("disk full")
                        },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                val write = launch { assertFailsWith<Store5SourceOfTruth.WriteException> { adapter.write(key, "new") } }
                started.await()
                table.rows.value = mapOf(1 to "from a DAO")
                runCurrent()
                expectNoEvents()

                finish.complete(Unit)
                write.join()

                assertEquals("from a DAO", awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun oneShotReaderThatStartsDuringAWriteReceivesTheWrite() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> table.rows.value[id] },
                        writer = { id, row ->
                            started.complete(Unit)
                            finish.await()
                            table.commit { it + (id to row.name) }
                        },
                    ).adapted()

            val write = launch { adapter.write(key, "new") }
            started.await()
            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                finish.complete(Unit)
                assertEquals("new", awaitItem())
                expectNoEvents()
            }
            write.join()
        }

    @Test
    fun cancelledCallerDoesNotStopAWriteThatStarted() =
        runTest {
            val table = UserTable()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> table.rows.value[id] },
                        writer = { id, row ->
                            started.complete(Unit)
                            finish.await()
                            table.commit { it + (id to row.name) }
                        },
                    ).adapted()
            var returned = false
            val write =
                launch {
                    adapter.write(key, "new")
                    returned = true
                }
            started.await()

            write.cancel()
            finish.complete(Unit)
            advanceUntilIdle()

            assertTrue(returned)
            assertEquals("new", adapter.reader(key).first())
        }

    @Test
    fun rowThatReadsBackDifferentFailsTheWrite() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter = table.live { id -> table.rows.map { it[id]?.plus(" + favorite") } }.adapted()

            adapter.reader(key).test {
                assertEquals("old + favorite", awaitItem())

                val failure = assertFailsWith<Store5SourceOfTruth.WriteException> { adapter.write(key, "new") }

                assertTrue(failure.cause?.message.orEmpty().contains("reads back different"), "${failure.cause}")
                runCurrent()
                expectNoEvents()

                table.rows.value = mapOf(1 to "from a DAO")
                assertEquals("from a DAO + favorite", awaitItem())
                expectNoEvents()
            }
        }

    /** Other code changes the row right after the write, so the write is rejected by mistake. */
    @Test
    fun laterChangesByOtherCodeAreShownAfterARejectedWrite() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        reader = { id -> table.rows.map { it[id] } },
                        writer = { id, _ -> table.commit { it + (id to "favorite on") } },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                assertFailsWith<Store5SourceOfTruth.WriteException> { adapter.write(key, "new") }
                runCurrent()
                expectNoEvents()

                for (row in listOf("favorite off", "favorite on", "new")) {
                    table.rows.value = mapOf(1 to row)
                    assertEquals(row, awaitItem())
                }
                expectNoEvents()
            }
        }

    /** The adapter reads twice to recognize a row of a rejected write. The delete starts between the reads. */
    @Test
    fun rowIsNotShownAfterADeleteThatStartedDuringTheSecondRead() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        reader = { id -> table.rows.map { it[id] }.onEach { delay(10) } },
                        writer = { id, _ -> table.commit { it + (id to "changed") } },
                        delete = { id -> table.commit { it - id } },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                assertFailsWith<Store5SourceOfTruth.WriteException> { adapter.write(key, "new") }
                advanceTimeBy(100)
                table.rows.value = mapOf(1 to "from a DAO")
                advanceTimeBy(25)

                adapter.delete(key)

                assertEquals(null, awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun timeoutInADeleteIsAFailure() =
        runTest {
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { null },
                        writer = { _, _ -> },
                        delete = { withTimeout<Unit>(5) { awaitCancellation() } },
                        deleteAll = { withTimeout<Unit>(5) { awaitCancellation() } },
                    ).adapted()

            for (delete in listOf(suspend { adapter.delete(key) }, suspend { adapter.deleteAll() })) {
                val failure = assertFailsWith<IllegalStateException> { delete() }
                assertFalse(failure is CancellationException, "$failure")
            }
        }

    @Test
    fun writeThatCommitsAndThenThrowsReachesOneShotReaders() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> table.rows.value[id] },
                        writer = { id, row ->
                            table.commit { it + (id to row.name) }
                            error("a query listener failed")
                        },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                assertFailsWith<Store5SourceOfTruth.WriteException> { adapter.write(key, "new") }
                assertEquals("new", awaitItem())
                expectNoEvents()
            }
        }

    /** Both mutations finish before the reader runs, so it sees their results as one change. */
    @Test
    fun failedWriteRightAfterAnotherWriteReachesOneShotReaders() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> table.rows.value[id] },
                        writer = { id, row ->
                            table.commit { it + (id to row.name) }
                            if (row.name == "second") error("a query listener failed")
                        },
                    ).adapted()
            val rows = mutableListOf<String?>()
            backgroundScope.launch { adapter.reader(key).collect { rows += it } }
            runCurrent()

            adapter.write(key, "first")
            assertFailsWith<Store5SourceOfTruth.WriteException> { adapter.write(key, "second") }
            runCurrent()

            assertEquals(listOf<String?>("old", "first", "second"), rows)
        }

    @Test
    fun timeoutInTheWriterIsAFailure() =
        runTest {
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { null },
                        writer = { _, _ -> withTimeout<Unit>(5) { awaitCancellation() } },
                    ).adapted()

            val failure = assertFailsWith<Store5SourceOfTruth.WriteException> { adapter.write(key, "new") }

            assertIs<TimeoutCancellationException>(failure.cause)
        }

    @Test
    fun readFailureAfterAWriteDoesNotFailTheWrite() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            var broken = false
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> if (broken) error("closed") else table.rows.value[id] },
                        writer = { id, row ->
                            table.commit { it + (id to row.name) }
                            broken = true
                        },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun readerThatEmitsNothingMeansNoRow() =
        runTest {
            val adapter = UserTable().live { emptyFlow() }.adapted()

            assertNull(adapter.reader(key).first())
        }

    @Test
    fun rowThatWasReadBeforeADeleteIsNotEmittedAfterIt() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter = table.live(latencyMillis = 10L).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                table.rows.value = mapOf(1 to "from a DAO")
                // The change arrives after 10 ms, and the adapter then reads for another 10 ms.
                testScheduler.advanceTimeBy(15)
                adapter.delete(key)

                assertNull(awaitItem())
                testScheduler.advanceTimeBy(100)
                expectNoEvents()
            }
        }

    @Test
    fun timeoutInTheReaderIsAFailure() =
        runTest {
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { withTimeout(5) { awaitCancellation() } },
                        writer = { _, _ -> },
                    ).adapted()

            adapter.reader(key).test {
                val failure = assertIs<Store5SourceOfTruth.ReadException>(awaitError())
                assertIs<TimeoutCancellationException>(failure.cause)
            }
        }

    @Test
    fun keyOfAnotherNamespaceFails() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter = table.live().adapted()
            val other = UserKey(1, StoreNamespace("teams"))

            assertFailsWith<IllegalArgumentException> { adapter.reader(other).first() }
            assertFailsWith<IllegalArgumentException> { adapter.write(other, "new") }
            assertFailsWith<IllegalArgumentException> { adapter.delete(other) }
            adapter.deleteNamespace(other.namespace)

            assertEquals(mapOf(1 to "old"), table.rows.value)
        }
}
