@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.mutations.sqldelight.SteppingDriver.Step
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase

/**
 * Stops the app at each point of an acknowledgement, reopens the database file, and drains. The
 * value, its metadata, and the journal must all be old or all be new. In half of the cells, the
 * reopened store fetches a newer value first, which the drain must keep.
 */
class AtomicAcknowledgementStopMatrixTest {
    @Test
    fun valueOnTheSameKey_isSavedWithItsMetadataAndJournalStepOrNotAtAll() =
        runMatrix(ServerAnswer.SAME_KEY)

    @Test
    fun valueOnADifferentKey_isSavedWithItsJournalStepOrNotAtAll() =
        runMatrix(ServerAnswer.DIFFERENT_KEY)

    @Test
    fun deletion_isSavedWithItsMetadataAndJournalStepOrNotAtAll() =
        runMatrix(ServerAnswer.DELETED)

    private fun runMatrix(answer: ServerAnswer) =
        runTest(timeout = 60.seconds) {
            for (writeAheadLog in listOf(false, true)) {
                for (point in StopPoint.entries) {
                    // The stale mark of a different key is saved before the transaction, so this
                    // answer has no metadata step.
                    if (answer == ServerAnswer.DIFFERENT_KEY && point == StopPoint.AFTER_METADATA) {
                        continue
                    }
                    for (fetchesNewerValue in listOf(false, true)) {
                        runCell(answer, point, writeAheadLog, fetchesNewerValue)
                    }
                }
            }
        }

    private suspend fun runCell(
        answer: ServerAnswer,
        point: StopPoint,
        writeAheadLog: Boolean,
        fetchesNewerValue: Boolean,
    ) {
        val cell = "$answer $point writeAheadLog=$writeAheadLog newer=$fetchesNewerValue"
        val name = "store6-ack-$answer-$point-$writeAheadLog.db"
        val adoptedKey = if (answer == ServerAnswer.DIFFERENT_KEY) CANONICAL_KEY else WRITTEN_KEY
        val server = AckServer(answer)
        val mutators = ackMutators(stales = setOf(STALED_KEY))
        var remote = "base"
        deleteDatabaseFile(name)
        try {
            val stop = StopTrigger(point)
            val firstDriver = SteppingDriver(openFileDriver(name, writeAheadLog))
            try {
                val database = AckDatabase(firstDriver)
                val store = openAckStore(database, server, mutators, fetch = { remote })
                try {
                    store.get(adoptedKey, Freshness.MustBeFresh)
                    store.mutate(WRITTEN_KEY, mutators.set, "mine")
                    firstDriver.onStep = stop::onStep
                    runCatching { store.drain(WRITTEN_KEY) }
                    assertTrue(stop.stopped, "$cell: the app never reached the stop")
                } finally {
                    store.close()
                }
            } finally {
                firstDriver.close()
            }

            val secondDriver = openFileDriver(name, writeAheadLog)
            try {
                val database = AckDatabase(secondDriver)
                database.assertAllOldOrAllNew(cell, answer, adoptedKey, committed = point.committed)

                remote = "newer"
                val store = openAckStore(database, server, mutators, fetch = { remote })
                try {
                    if (fetchesNewerValue) {
                        store.get(adoptedKey, Freshness.MustBeFresh)
                        assertEquals("newer", database.value(adoptedKey), "$cell: newer fetch")
                    }
                    store.drain(WRITTEN_KEY)

                    val expected =
                        when {
                            fetchesNewerValue -> "newer"
                            answer == ServerAnswer.DELETED -> null
                            else -> "accepted-1"
                        }
                    assertEquals(expected, database.value(adoptedKey), "$cell: value after drain")
                    if (fetchesNewerValue) {
                        assertEquals(
                            false,
                            database.status(adoptedKey)?.durablyStale,
                            "$cell: stale mark after drain",
                        )
                    }
                    assertEquals(emptyList(), store.pending(WRITTEN_KEY), "$cell: pending")
                    assertEquals(1, server.pushes, "$cell: pushes")
                } finally {
                    store.close()
                }
            } finally {
                secondDriver.close()
            }
        } finally {
            deleteDatabaseFile(name)
        }
    }

    private suspend fun AckDatabase.assertAllOldOrAllNew(
        cell: String,
        answer: ServerAnswer,
        adoptedKey: AckKey,
        committed: Boolean,
    ) {
        val phase =
            if (committed) MutationExecutionPhase.EFFECTS_PENDING else MutationExecutionPhase.ACKED
        assertEquals(listOf(phase), phases(), "$cell: phase after reopening")
        val value =
            when {
                !committed -> "base"
                answer == ServerAnswer.DELETED -> null
                else -> "accepted-1"
            }
        assertEquals(value, value(adoptedKey), "$cell: value after reopening")

        val status = status(adoptedKey)
        when (answer) {
            ServerAnswer.SAME_KEY -> {
                assertEquals(false, status?.durablyStale, "$cell: stale mark")
                assertEquals(
                    if (committed) "accepted-etag" else null,
                    status?.meta?.etag,
                    "$cell: etag",
                )
            }
            ServerAnswer.DIFFERENT_KEY ->
                assertEquals(true, status?.durablyStale, "$cell: stale mark")
            ServerAnswer.DELETED ->
                assertEquals(!committed, status?.meta != null, "$cell: metadata present")
        }
    }
}

private enum class StopPoint(
    val committed: Boolean,
) {
    BEFORE_TRANSACTION(committed = false),
    AFTER_VALUE(committed = false),
    AFTER_METADATA(committed = false),
    AFTER_JOURNAL_STEP(committed = false),
    AFTER_COMMIT(committed = true),
    AFTER_MEMORY_UPDATE(committed = true),
    BEFORE_RETIREMENT(committed = true),
}

private class AppStoppedException : RuntimeException("The app stopped.")

/** Fails the step at [point], and every step after it, so the stopped app saves nothing more. */
private class StopTrigger(
    private val point: StopPoint,
) {
    var stopped = false
        private set
    private var acknowledged = false
    private var valueSaved = false
    private var journalAdvanced = false
    private var committed = false
    private var beginsAfterCommit = 0

    fun onStep(step: Step) {
        if (!stopped && reached(step)) stopped = true
        if (stopped) throw AppStoppedException()
    }

    private fun reached(step: Step): Boolean =
        when (step) {
            is Step.Statement ->
                when {
                    !valueSaved && acknowledged && step.changesItem ->
                        point == StopPoint.BEFORE_TRANSACTION
                    valueSaved && !journalAdvanced && step.readsExecutions ->
                        point == StopPoint.AFTER_METADATA
                    committed && step.changesExecution -> point == StopPoint.BEFORE_RETIREMENT
                    else -> false
                }
            is Step.StatementDone ->
                when {
                    step.sql.startsWith("INSERT INTO store6_mutation_ack") -> {
                        acknowledged = true
                        false
                    }
                    acknowledged && !valueSaved && step.sql.changesItem() -> {
                        valueSaved = true
                        point == StopPoint.AFTER_VALUE
                    }
                    valueSaved && !journalAdvanced && step.sql.changesExecution() -> {
                        journalAdvanced = true
                        point == StopPoint.AFTER_JOURNAL_STEP
                    }
                    else -> false
                }
            Step.ListenersNotified ->
                if (journalAdvanced && !committed) {
                    committed = true
                    point == StopPoint.AFTER_COMMIT
                } else {
                    false
                }
            Step.Begin -> {
                if (committed) beginsAfterCommit++
                point == StopPoint.AFTER_MEMORY_UPDATE && beginsAfterCommit == 1
            }
        }

    private val Step.Statement.changesItem: Boolean
        get() = sql.changesItem()
    private val Step.Statement.changesExecution: Boolean
        get() = sql.changesExecution()
    private val Step.Statement.readsExecutions: Boolean
        get() = sql.contains("FROM store6_mutation_execution")

    private fun String.changesItem(): Boolean =
        startsWith("INSERT OR REPLACE INTO item") || startsWith("DELETE FROM item")

    private fun String.changesExecution(): Boolean = startsWith("UPDATE store6_mutation_execution")
}
