@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import org.mobilenativefoundation.store6.core.seam.StoreResults

private const val STOPPED_STATUS = 42

/** Writes one zip file that contains a database for every [ReleasedJournal]. */
fun main(args: Array<String>) {
    val target = File(args.single())
    check(!target.exists()) { "$target already exists" }
    val directory = Files.createTempDirectory("released-journals").toFile()
    try {
        ReleasedJournal.entries.forEach { journal ->
            val file = directory.resolve(journal.fileName)
            val child =
                ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    "-cp",
                    System.getProperty("java.class.path"),
                    StopTheApp::class.java.name,
                    journal.name,
                    file.path,
                ).inheritIO().start()
            check(child.waitFor() == STOPPED_STATUS) { "$journal: the app did not stop where it should" }
            // SQLite deletes its rollback journal at the end of each transaction.
            check(directory.list().orEmpty().none { it.startsWith("${journal.fileName}-") }) {
                "$journal: the app stopped inside a transaction"
            }
        }
        target.parentFile.mkdirs()
        ZipOutputStream(target.outputStream()).use { zip ->
            ReleasedJournal.entries.forEach { journal ->
                zip.putNextEntry(ZipEntry(journal.fileName).apply { time = 0 })
                zip.write(directory.resolve(journal.fileName).readBytes())
                zip.closeEntry()
            }
        }
    } finally {
        directory.deleteRecursively()
    }
}

/** The app. It ends its process while its write to [NoteKeys.STOPPED] is in the given phase. */
internal object StopTheApp {
    @JvmStatic
    fun main(args: Array<String>) {
        val journal = ReleasedJournal.valueOf(args[0])
        val driver = StoppingDriver(JdbcSqliteDriver("jdbc:sqlite:${args[1]}"))
        val server = NoteServer(initial = NoteKeys.INITIAL)
        val mutators = NoteMutators(rejectsBadNotes = true)
        val store = NoteDatabase(driver).openStore(server, mutators)
        runBlocking {
            store.get(NoteKeys.STALED)
            store.get(NoteKeys.DELETED)
            store.mutate(NoteKeys.SENT, mutators.append, "sent")
            store.mutate(NoteKeys.DELETED, mutators.delete, Unit)
            store.mutate(NoteKeys.PROVISIONAL, mutators.append, "created")
            store.drain()
            store.mutate(NoteKeys.DEAD, mutators.append, BAD_NOTE)
            store.drain()

            store.mutate(NoteKeys.STOPPED, mutators.append, "1")
            store.mutate(NoteKeys.STOPPED, mutators.append, "2")
            store.mutate(NoteKeys.WAITING, mutators.append, "waiting")
            store.mutate(NoteKeys.PROVISIONAL, mutators.append, ", edited")
            store.mutate(NoteKeys.DELETED, mutators.append, "again")
            when (journal) {
                ReleasedJournal.QUEUED -> stop()
                ReleasedJournal.FAILED -> server.onPush = { error("no network") }
                ReleasedJournal.INFLIGHT -> server.onPush = { stop() }
                ReleasedJournal.CONFLICT -> {
                    server.onPush = {
                        throw StoreResults.exception(StoreResults.conflict(null, "conflict"))
                    }
                    driver.stopAt = journal.journalPhase
                }
                ReleasedJournal.ACKED,
                ReleasedJournal.EFFECTS,
                -> driver.stopAt = journal.journalPhase
            }
            store.drain(NoteKeys.STOPPED)
            if (journal == ReleasedJournal.FAILED) stop()
        }
        exitProcess(1)
    }
}

private fun stop(): Nothing {
    Runtime.getRuntime().halt(STOPPED_STATUS)
    error("unreachable")
}

/** Ends the process at the first transaction after a write is saved with the phase [stopAt]. */
private class StoppingDriver(
    private val delegate: SqlDriver,
) : SqlDriver by delegate {
    @Volatile
    var stopAt: String? = null

    override fun newTransaction(): QueryResult<Transacter.Transaction> {
        val phase = stopAt
        if (phase != null && delegate.currentTransaction() == null && hasWriteIn(phase)) stop()
        return delegate.newTransaction()
    }

    private fun hasWriteIn(phase: String): Boolean =
        delegate.executeQuery(
            null,
            "SELECT 1 FROM store6_mutation_execution WHERE phase = ?",
            { cursor -> cursor.next() },
            1,
        ) { bindString(0, phase) }.value
}
