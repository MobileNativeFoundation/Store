@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.mutations.MutationAcceptance
import org.mobilenativefoundation.store6.mutations.MutationFailureKind
import org.mobilenativefoundation.store6.mutations.MutationPresence

/**
 * Opens journals that published versions of Store 6 wrote, and sends what they hold.
 *
 * Each journal comes from an app process that ended while a write was in one execution phase. The
 * files are in `src/jvmTest/resources/released-journals`, one zip file for each version.
 * `tooling/journal-fixtures` writes them.
 */
class ReleasedJournalUpgradeTest {
    @Test
    fun queuedWrite_isSent() = upgradeFromEveryRelease(ReleasedJournal.QUEUED)

    @Test
    fun writeWithAFailedPush_isSentAgainUnderItsKey() = upgradeFromEveryRelease(ReleasedJournal.FAILED)

    @Test
    fun writeWithoutAnAnswer_isSentAgainUnderItsKey() = upgradeFromEveryRelease(ReleasedJournal.INFLIGHT)

    @Test
    fun writeInConflict_isMergedAndSent() = upgradeFromEveryRelease(ReleasedJournal.CONFLICT)

    @Test
    fun acknowledgedWrite_isSavedAndNotSentAgain() = upgradeFromEveryRelease(ReleasedJournal.ACKED)

    @Test
    fun writeWithPendingEffects_appliesThemAndIsNotSentAgain() = upgradeFromEveryRelease(ReleasedJournal.EFFECTS)

    private fun upgradeFromEveryRelease(journal: ReleasedJournal) =
        runTest(timeout = 60.seconds) {
            val releases =
                File(assertNotNull(javaClass.getResource("/released-journals")).toURI())
                    .listFiles().orEmpty().sorted()
            for (version in listOf("6.0.0-alpha01", "6.0.0-alpha02", "6.0.0-alpha03", "6.0.0-alpha04")) {
                assertContains(releases.map { it.name }, "$version.zip")
            }
            for (release in releases) {
                val database = Files.createTempFile("released-journal-", ".db").toFile()
                try {
                    ZipFile(release).use { zip ->
                        database.writeBytes(zip.getInputStream(zip.getEntry(journal.fileName)).readBytes())
                    }
                    upgrade(journal, database, label = "${release.name} $journal")
                } finally {
                    database.delete()
                }
            }
        }

    private suspend fun upgrade(
        journal: ReleasedJournal,
        database: File,
        label: String,
    ) {
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.path}")
        val stored = StoredJournal(driver)
        assertEquals(
            listOf("PARKED", journal.journalPhase) + List(4) { "UNPREPARED" },
            stored.phases,
            label,
        )
        val stoppedWrite = stored.mutationIds[1]
        val accepted = journal == ReleasedJournal.ACKED || journal == ReleasedJournal.EFFECTS
        val notes = NoteDatabase(driver)
        val mutators = NoteMutators(rejectsBadNotes = false)
        val server =
            NoteServer(
                buildMap {
                    put(NoteKeys.SENT, "sent")
                    put(NoteKeys.CANONICAL, "created")
                    put(NoteKeys.STALED, "new")
                    if (accepted) put(NoteKeys.STOPPED, "1")
                    if (journal == ReleasedJournal.CONFLICT) put(NoteKeys.STOPPED, "theirs")
                },
            )
        val store = notes.openStore(server, mutators)

        assertEquals(stored.mutationIds.drop(1), store.pendingWrites().map { it.mutationId }, label)
        val deadLetter = store.deadLetters().single()
        assertEquals(stored.mutationIds.first(), deadLetter.mutationId, label)
        assertEquals(MutationFailureKind.PROJECTION, deadLetter.failure.kind, label)
        assertEquals(MutationAcceptance.NOT_ACCEPTED, deadLetter.acceptance, label)

        store.drain(overrideBackoff = true)
        // The write that was already sent owns the namespace, so other keys wait for the next pass.
        store.drain()

        assertEquals(emptyList(), store.pendingWrites().map { it.mutationId }, label)
        assertEquals(
            stored.mutationIds.drop(if (accepted) 2 else 1).toSet(),
            server.pushes.map { it.mutationId }.toSet(),
            label,
        )
        assertEquals(server.pushes.size, server.pushes.distinctBy { it.mutationId }.size, label)
        assertEquals(setOf(stored.clientId), server.pushes.map { it.clientId }.toSet(), label)
        server.pushes.singleOrNull { it.mutationId == stoppedWrite }?.let { push ->
            assertEquals("1", (push.mine as MutationPresence.Present).value, label)
            when (journal) {
                ReleasedJournal.CONFLICT -> assertEquals(2, push.generation, label)
                ReleasedJournal.QUEUED -> assertEquals(null, stored.idempotencyKey, label)
                else -> assertEquals(stored.idempotencyKey, push.idempotencyKey, label)
            }
        }
        val sent =
            mapOf(
                NoteKeys.SENT to "sent",
                NoteKeys.STOPPED to "12",
                NoteKeys.WAITING to "waiting",
                NoteKeys.CANONICAL to "created, edited",
                NoteKeys.DELETED to "again",
            )
        assertEquals(sent, sent.mapValues { (key, _) -> notes.value(key) }, label)
        assertEquals("created, edited", store.get(NoteKeys.PROVISIONAL), label)
        assertEquals("old", notes.value(NoteKeys.STALED), label)
        // The new value arrives only if the store marked the saved one as stale.
        store.stream(NoteKeys.STALED).first { it is StoreResult.Data && it.value == "new" }

        assertNotNull(store.requeueDeadLetter(deadLetter.mutationId), label)
        store.mutate(NoteKeys.WAITING, mutators.append, ", new")
        store.drain()
        assertEquals(BAD_NOTE, notes.value(NoteKeys.DEAD), label)
        assertEquals("waiting, new", notes.value(NoteKeys.WAITING), label)
        assertEquals(
            setOf(stored.lastSequence + 1, stored.lastSequence + 2),
            server.pushes.takeLast(2).map { it.clientSequence }.toSet(),
            label,
        )
        store.close()
        driver.close()

        val reopenedDriver = JdbcSqliteDriver("jdbc:sqlite:${database.path}")
        assertEquals(emptyList(), StoredJournal(reopenedDriver).mutationIds, label)
        val reopened = NoteDatabase(reopenedDriver).openStore(server, NoteMutators(rejectsBadNotes = false))
        assertEquals(emptyList(), reopened.pendingWrites().map { it.mutationId }, label)
        assertEquals(emptyList(), reopened.deadLetters().map { it.mutationId }, label)
        reopened.close()
        reopenedDriver.close()
    }
}

/** What the journal's tables hold before a store opens them. */
private class StoredJournal(
    private val driver: SqlDriver,
) {
    val mutationIds: List<String> =
        strings("SELECT mutation_id FROM store6_mutation_intent ORDER BY client_sequence")
    val phases: List<String> =
        strings("SELECT phase FROM store6_mutation_execution ORDER BY client_sequence")
    val clientId: String = strings("SELECT client_id FROM store6_mutation_client").single()
    val lastSequence: Long =
        strings("SELECT CAST(last_allocated_sequence AS TEXT) FROM store6_mutation_client").single().toLong()

    /** The key of the only write that was prepared for sending, or null. */
    val idempotencyKey: String? =
        strings("SELECT generation_idempotency_key FROM store6_mutation_attempt").singleOrNull()

    private fun strings(sql: String): List<String> =
        driver.executeQuery(
            null,
            sql,
            { cursor ->
                val values = mutableListOf<String>()
                while (cursor.next().value) values += checkNotNull(cursor.getString(0))
                QueryResult.Value(values.toList())
            },
            0,
        ).value
}
