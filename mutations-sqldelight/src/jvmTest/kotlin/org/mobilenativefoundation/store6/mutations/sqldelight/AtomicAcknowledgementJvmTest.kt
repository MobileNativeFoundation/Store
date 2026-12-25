@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations.sqldelight

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.seam.TransactionalSourceOfTruth
import org.mobilenativefoundation.store6.mutations.sqldelight.SteppingDriver.Step
import org.mobilenativefoundation.store6.mutations.storage.MutationClientRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase

/** Ends a real process around the commit, where the stop matrix only simulates a stop. */
class AtomicAcknowledgementJvmTest {
    @Test
    fun processEndingAroundTheCommit_leavesAllOrNothing() = runTest(timeout = 90.seconds) {
        val cells =
            listOf(false, true).flatMap { writeAheadLog ->
                listOf(false, true).map { afterCommit -> Cell(writeAheadLog, afterCommit) }
            }
        cells.forEach { cell -> deleteDatabaseFile(cell.databaseName) }
        val children = cells.map { cell -> cell to startChild(cell) }
        try {
            for ((cell, child) in children) {
                assertTrue(child.waitFor(60, TimeUnit.SECONDS), "$cell: the child did not end")
                val output = child.inputStream.bufferedReader().readText()
                assertEquals(HALT_STATUS, child.exitValue(), "$cell: $output")
                verify(cell)
            }
        } finally {
            children.forEach { (cell, child) ->
                child.destroyForcibly().waitFor()
                deleteDatabaseFile(cell.databaseName)
            }
        }
    }

    /**
     * The in memory driver shares one transaction between threads. Without a shared lock, the
     * journal's write joins the source's transaction and disappears with its rollback.
     */
    @Test
    fun journalWriteDuringASourceTransactionThatRollsBack_isSaved() = runTest(timeout = 25.seconds) {
        val database = AckDatabase(freshJournalHarness().driver)
        val transactionOpen = CountDownLatch(1)
        val rollBack = CountDownLatch(1)
        try {
            val source = database.sourceOfTruth as TransactionalSourceOfTruth<AckKey, String>
            val rolledBack =
                async(Dispatchers.IO) {
                    runCatching<Unit> {
                        source.withTransaction {
                            transactionOpen.countDown()
                            rollBack.await(10, TimeUnit.SECONDS)
                            error("roll back")
                        }
                    }
                }
            assertTrue(transactionOpen.await(10, TimeUnit.SECONDS))
            val journalWrite =
                async(Dispatchers.Default) {
                    database.journal.transaction { transaction ->
                        transaction.insertClient(MutationClientRecord(1, "client", 0, 0, 0, 0))
                    }
                }
            // Gives a write that ignores the lock time to join the open transaction.
            withContext(Dispatchers.Default) { withTimeoutOrNull(500) { journalWrite.join() } }
            rollBack.countDown()
            assertTrue(rolledBack.await().isFailure)
            journalWrite.await()

            assertEquals(
                listOf("client"),
                database.journal.transaction { transaction ->
                    transaction.clients().map { client -> client.clientId }
                },
            )
        } finally {
            rollBack.countDown()
            database.driver.close()
        }
    }

    /** SQLite checks a deferred foreign key at the commit, after every statement succeeded. */
    @Test
    fun failedCommit_savesNothing_andAReopenedStoreFinishes() = runTest(timeout = 25.seconds) {
        val name = "store6-ack-failed-commit.db"
        val server = AckServer(ServerAnswer.SAME_KEY)
        val mutators = ackMutators()
        deleteDatabaseFile(name)
        try {
            val firstDriver = SteppingDriver(openFileDriver(name, false, foreignKeys = true))
            val first = AckDatabase(firstDriver)
            firstDriver.execute(null, "CREATE TABLE parent(id INTEGER PRIMARY KEY)", 0, null)
            firstDriver.execute(
                null,
                "CREATE TABLE child(id INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)",
                0,
                null,
            )
            val store = openAckStore(first, server, mutators)
            store.get(WRITTEN_KEY, Freshness.MustBeFresh)
            store.mutate(WRITTEN_KEY, mutators.set, "mine")
            var broken = false
            firstDriver.onStep = { step ->
                if (!broken && step is Step.StatementDone && step.sql.startsWith("INSERT OR REPLACE INTO item")) {
                    broken = true
                    firstDriver.execute(null, "INSERT INTO child VALUES (1)", 0, null)
                }
            }
            assertFailsWith<StoreException> { store.drain(WRITTEN_KEY) }
            assertTrue(broken)
            store.close()
            firstDriver.close()

            val secondDriver = openFileDriver(name, false)
            val second = AckDatabase(secondDriver)
            assertEquals("base", second.value(WRITTEN_KEY))
            assertEquals(null, second.status(WRITTEN_KEY)?.meta?.etag)
            assertEquals(listOf(MutationExecutionPhase.ACKED), second.phases())
            val reopened = openAckStore(second, server, mutators)
            reopened.drain(true)
            assertEquals("accepted-1", second.value(WRITTEN_KEY))
            assertEquals(emptyList(), reopened.pending(WRITTEN_KEY))
            assertEquals(1, server.pushes)
            reopened.close()
            secondDriver.close()
        } finally {
            deleteDatabaseFile(name)
        }
    }

    private suspend fun verify(cell: Cell) {
        val driver = openFileDriver(cell.databaseName, cell.writeAheadLog)
        try {
            val database = AckDatabase(driver)
            val phase =
                if (cell.afterCommit) {
                    MutationExecutionPhase.EFFECTS_PENDING
                } else {
                    MutationExecutionPhase.ACKED
                }
            assertEquals(listOf(phase), database.phases(), "$cell")
            assertEquals(
                if (cell.afterCommit) "accepted-1" else "base",
                database.value(WRITTEN_KEY),
                "$cell",
            )
            assertEquals(
                if (cell.afterCommit) "accepted-etag" else null,
                database.status(WRITTEN_KEY)?.meta?.etag,
                "$cell",
            )

            val server = AckServer(ServerAnswer.SAME_KEY)
            val store = openAckStore(database, server, ackMutators())
            try {
                store.drain(true)
                assertEquals("accepted-1", database.value(WRITTEN_KEY), "$cell")
                assertEquals(emptyList(), store.pending(WRITTEN_KEY), "$cell")
                assertEquals(0, server.pushes, "$cell")
            } finally {
                store.close()
            }
        } finally {
            driver.close()
        }
    }

    private fun startChild(cell: Cell): Process =
        ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}",
            "-cp",
            System.getProperty("java.class.path"),
            AcknowledgeThenHalt::class.java.name,
            cell.writeAheadLog.toString(),
            cell.afterCommit.toString(),
        ).redirectErrorStream(true).start()
}

private const val HALT_STATUS = 42

internal data class Cell(
    val writeAheadLog: Boolean,
    val afterCommit: Boolean,
) {
    val databaseName: String
        get() = "store6-ack-halt-$writeAheadLog-$afterCommit.db"
}

/** The child process. It drains one write, and halts just before or just after the commit. */
internal object AcknowledgeThenHalt {
    @JvmStatic
    fun main(args: Array<String>) {
        val cell = Cell(args[0].toBoolean(), args[1].toBoolean())
        runTest {
            val driver = SteppingDriver(openFileDriver(cell.databaseName, cell.writeAheadLog))
            val mutators = ackMutators()
            val store =
                openAckStore(AckDatabase(driver), AckServer(ServerAnswer.SAME_KEY), mutators)
            store.get(WRITTEN_KEY, Freshness.MustBeFresh)
            store.mutate(WRITTEN_KEY, mutators.set, "mine")
            var valueSaved = false
            var journalAdvanced = false
            driver.onStep = { step ->
                if (step is Step.StatementDone && step.sql.startsWith("INSERT OR REPLACE INTO item")) {
                    valueSaved = true
                }
                if (valueSaved && step is Step.StatementDone &&
                    step.sql.startsWith("UPDATE store6_mutation_execution")
                ) {
                    journalAdvanced = true
                    if (!cell.afterCommit) Runtime.getRuntime().halt(HALT_STATUS)
                }
                if (journalAdvanced && step == Step.ListenersNotified) {
                    Runtime.getRuntime().halt(HALT_STATUS)
                }
            }
            store.drain(WRITTEN_KEY)
        }
    }
}
