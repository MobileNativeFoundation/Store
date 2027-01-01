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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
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

    /** A copy of the rows of [table] that is 5 ms behind them. */
    private fun TestScope.lateCache(table: UserTable): StateFlow<Map<Int, String>> {
        val cache = MutableStateFlow(table.rows.value)
        backgroundScope.launch {
            table.rows.collect {
                delay(5)
                cache.value = it
            }
        }
        return cache
    }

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
    fun rowThatReadsBackDifferentIsShownAfterTheWrite() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                table
                    .live { id -> table.rows.map { it[id]?.plus(" + favorite") } }
                    .asStore6SourceOfTruth(USERS, UserKey::id) { UserRow(it.removeSuffix(" + favorite")) }

            adapter.reader(key).test {
                assertEquals("old + favorite", awaitItem())

                for (name in listOf("new", "new")) {
                    adapter.write(key, name)
                    assertEquals(name, awaitItem())
                    assertEquals("$name + favorite", awaitItem())
                }
                assertEquals(0L, currentTime)
                table.rows.value = mapOf(1 to "from a DAO")
                assertEquals("from a DAO + favorite", awaitItem())
                expectNoEvents()
            }
        }

    /** Like a query of Room, the reader emits again after each change of the table. */
    @Test
    fun rowWithoutEqualityIsEmittedOnlyAfterAChange() =
        runTest {
            class Plain(
                val name: String,
            )
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, Plain>(
                        reader = { id -> table.rows.map { rows -> rows[id]?.let(::Plain) } },
                        writer = { id, row -> table.commit { it + (id to row.name) } },
                    ).asStore6SourceOfTruth(USERS, UserKey::id) { UserRow(it.name) }

            adapter.reader(key).test {
                assertEquals("old", awaitItem()?.name)

                adapter.write(UserKey(2), Plain("other key"))
                runCurrent()
                expectNoEvents()

                table.rows.update { it + (1 to "from a DAO") }
                assertEquals("from a DAO", awaitItem()?.name)
                // The written value and the saved row, which can have more data.
                adapter.write(key, Plain("new"))
                assertEquals("new", awaitItem()?.name)
                assertEquals("new", awaitItem()?.name)
                advanceTimeBy(1_000)
                expectNoEvents()
            }
        }

    @Test
    fun changeOfAnotherTableIsEmittedAfterTheNextWriteForARowWithoutEquality() =
        runTest {
            class Plain(
                val name: String,
                val favorite: Boolean,
            )
            val table = UserTable(mapOf(1 to "old"))
            val favorite = MutableStateFlow(false)
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, Plain>(
                        reader = { id ->
                            combine(table.rows, favorite) { rows, favorite -> rows[id]?.let { Plain(it, favorite) } }
                        },
                        writer = { id, row -> table.commit { it + (id to row.name) } },
                    ).asStore6SourceOfTruth(USERS, UserKey::id) { UserRow(it.name) }

            adapter.reader(key).test {
                assertEquals(false, awaitItem()?.favorite)
                favorite.value = true
                advanceTimeBy(1_000)
                expectNoEvents()

                adapter.write(key, Plain("new", favorite = false))
                assertEquals(false, awaitItem()?.favorite)
                assertEquals(true, awaitItem()?.favorite)
                expectNoEvents()
            }
        }

    /** The adapter reads twice to recognize the row of a write. The delete starts between the reads. */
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
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                advanceTimeBy(15)

                adapter.delete(key)

                assertEquals(null, awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun laterDeletionByOtherCodeIsEmittedIfACacheWasLate() =
        runTest {
            val table = UserTable()
            val cache = lateCache(table)
            val adapter = table.live { id -> cache.map { it[id] } }.adapted()

            adapter.reader(key).test {
                assertEquals(null, awaitItem())
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                advanceTimeBy(1_000)
                expectNoEvents()

                table.rows.value = emptyMap()
                assertEquals(null, awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun oldRowIsShownWhileOtherKeysAreWritten() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> table.rows.value[id] },
                        writer = { id, row -> if (id != 1) table.commit { it + (id to row.name) } },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                repeat(10) {
                    adapter.write(UserKey(2), "other $it")
                    advanceTimeBy(50)
                }
                assertEquals("old", expectMostRecentItem())
            }
        }

    @Test
    fun changeOfAnotherTableIsEmitted() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val suffix = MutableStateFlow("")
            val adapter =
                table
                    .live { id -> combine(table.rows, suffix) { rows, suffix -> rows[id]?.plus(suffix) } }
                    .asStore6SourceOfTruth(USERS, UserKey::id) { UserRow(it.removeSuffix(" + favorite")) }

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                suffix.value = " + favorite"
                assertEquals("old + favorite", awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun failedReadAfterAChangeIsReported() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            var reads = 0
            val adapter =
                table
                    .live { id ->
                        reads += 1
                        if (reads > 1) error("closed")
                        table.rows.map { it[id] }
                    }.adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                table.rows.value = mapOf(1 to "from a DAO")
                assertIs<Store5SourceOfTruth.ReadException>(awaitError())
            }
        }

    @Test
    fun oldRowOfALateCacheIsNotShownAfterTwoWrites() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val cache = lateCache(table)
            val adapter = table.live { id -> cache.map { it[id] } }.adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                adapter.write(key, "new")
                adapter.write(key, "newer")
                advanceTimeBy(1_000)
                assertEquals(listOf("new", "newer"), List(2) { awaitItem() })
                expectNoEvents()
            }
        }

    @Test
    fun oldRowOfALateCacheIsNotShownAfterAWriteBeforeTheFirstRow() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val cache = lateCache(table)
            val adapter = table.live { id -> cache.map { it[id] }.onStart { delay(3) } }.adapted()

            adapter.reader(key).test {
                runCurrent()
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                advanceTimeBy(1_000)
                expectNoEvents()
            }
        }

    @Test
    fun firstOfTwoWritesIsNotShownAfterTheSecondIfTheCollectorIsSlow() =
        runTest {
            val cache = MutableStateFlow(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        reader = { id -> cache.map { it[id] } },
                        writer = { _, _ -> },
                    ).adapted()
            val collected = mutableListOf<String?>()
            backgroundScope.launch {
                adapter.reader(key).collect {
                    collected += it
                    delay(10)
                }
            }
            runCurrent()

            adapter.write(key, "new")
            adapter.write(key, "newer")
            cache.value = mapOf(1 to "new")
            advanceTimeBy(50)
            cache.value = mapOf(1 to "newer")
            advanceTimeBy(1_000)

            assertEquals(listOf<String?>("old", "newer"), collected)
        }

    @Test
    fun valueWrittenDuringASlowFirstReadIsShown() =
        runTest {
            val table = UserTable()
            val adapter = table.live { id -> table.rows.map { it[id] }.onStart { delay(20) } }.adapted()

            adapter.reader(key).test {
                runCurrent()
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun valueWrittenBeforeTheFirstRowIsNotTakenForTheRow() =
        runTest {
            val table = UserTable()
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        reader = { id -> table.rows.map { it[id] }.onStart { delay(20) } },
                        writer = { id, row -> table.commit { it + (id to row.name.uppercase()) } },
                    ).adapted()

            adapter.reader(key).test {
                runCurrent()
                adapter.write(key, "new")
                assertEquals("NEW", awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun oneShotReaderShowsTheFirstRowOfALateCache() =
        runTest {
            val table = UserTable()
            val cache = lateCache(table)
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> cache.value[id] },
                        writer = { id, row -> table.commit { it + (id to row.name.uppercase()) } },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals(null, awaitItem())
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                assertEquals("NEW", awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun failedReadRightAfterAWriteIsTriedAgain() =
        runTest {
            val table = UserTable()
            var failNextRead = false
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id ->
                            if (failNextRead) {
                                failNextRead = false
                                error("closed")
                            }
                            table.rows.value[id]
                        },
                        writer = { id, row ->
                            table.commit { it + (id to row.name.uppercase()) }
                            failNextRead = true
                        },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals(null, awaitItem())
                adapter.write(key, "new")
                assertEquals("new", awaitItem())
                assertEquals("NEW", awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun rowThatADeleteLeavesIsShownAgain() =
        runTest {
            val table = UserTable(mapOf(1 to "old"))
            val adapter =
                Store5SourceOfTruth
                    .of<Int, UserRow, String>(
                        nonFlowReader = { id -> table.rows.value[id] },
                        writer = { _, _ -> },
                        delete = { },
                    ).adapted()

            adapter.reader(key).test {
                assertEquals("old", awaitItem())
                adapter.delete(key)
                assertEquals(null, awaitItem())
                assertEquals("old", awaitItem())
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
