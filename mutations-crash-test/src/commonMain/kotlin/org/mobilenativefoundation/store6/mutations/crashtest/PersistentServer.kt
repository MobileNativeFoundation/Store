@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.crashtest

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.SqlDriver
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer

/** The server moves each item with this prefix to another key. */
internal const val PROVISIONAL = "provisional-"

/**
 * Applies each write in one transaction, together with its answer. A process that is killed before
 * the answer arrives sends the write again, and gets the saved answer.
 *
 * It also keeps the records of the test, so that they don't share a file with the store.
 */
internal class PersistentServer(
    private val sql: SqlDriver,
) : TransacterImpl(sql), MutationServer<ItemKey, Int> {
    private val lock = Mutex()

    /** The number of writes that arrived since this process started. */
    val requestCount = MutableStateFlow(0)

    init {
        sql.run("CREATE TABLE IF NOT EXISTS item(id TEXT NOT NULL PRIMARY KEY, value INTEGER NOT NULL)")
        sql.run(
            "CREATE TABLE IF NOT EXISTS applied(" +
                "sequence INTEGER NOT NULL PRIMARY KEY, mutation_id TEXT NOT NULL UNIQUE, " +
                "idempotency_key TEXT NOT NULL, item TEXT NOT NULL, value INTEGER NOT NULL)",
        )
        sql.run("CREATE TABLE IF NOT EXISTS retired(through INTEGER NOT NULL)")
        sql.run("CREATE TABLE IF NOT EXISTS repeated(mutation_id TEXT NOT NULL)")
        sql.run("CREATE TABLE IF NOT EXISTS violation(message TEXT NOT NULL)")
        sql.run("CREATE TABLE IF NOT EXISTS app_start(phases TEXT NOT NULL)")
        sql.run("CREATE TABLE IF NOT EXISTS app_write(mutation_id TEXT NOT NULL)")
    }

    suspend fun fetch(key: ItemKey): FetcherResult<Int> =
        lock.withLock {
            val value = value(canonicalId(key))
            if (value == null) FetcherResult.Deleted else FetcherResult.Success(value)
        }

    override suspend fun push(request: MutationPush<ItemKey, Int>): MutationAck<ItemKey, Int> {
        requestCount.update { it + 1 }
        delay(Random.nextLong(5))
        val id = canonicalId(request.key)
        val value = lock.withLock { transactionWithResult { savedAnswer(request) ?: apply(id, request) } }
        // The app is often killed here, and then sends the write again.
        delay(Random.nextLong(20))
        return MutationPresentAck(value, value.toString(), ItemKey(id).takeIf { it != request.key })
    }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        lock.withLock {
            sql.run("INSERT INTO retired(through) VALUES (?)", request.retiredThroughSequence)
            MutationRetirementAck(request.retiredThroughSequence)
        }

    fun items(): Map<String, String> = sql.rows("SELECT id, value FROM item ORDER BY id").associate { it[0] to it[1] }

    fun appliedWrites(): List<String> = sql.rows("SELECT mutation_id FROM applied").map { it[0] }

    /** The number of requests for a write that was already applied. */
    fun repeatedRequests(): Int = sql.rows("SELECT mutation_id FROM repeated").size

    fun violations(): List<String> = sql.rows("SELECT message FROM violation").map { it[0] }

    suspend fun recordStart(waitingPhases: List<String>) =
        lock.withLock { sql.run("INSERT INTO app_start(phases) VALUES (?)", waitingPhases.joinToString(",")) }

    /** For each start of the app, the journal phases of the writes that waited. */
    fun starts(): List<String> = sql.rows("SELECT phases FROM app_start").map { it[0] }

    suspend fun recordWrite(mutationId: String) =
        lock.withLock { sql.run("INSERT INTO app_write(mutation_id) VALUES (?)", mutationId) }

    fun writes(): List<String> = sql.rows("SELECT mutation_id FROM app_write").map { it[0] }

    suspend fun recordFailure(failure: Throwable) =
        lock.withLock { report("The app failed: ${failure.stackTraceToString()}") }

    private fun savedAnswer(request: MutationPush<ItemKey, Int>): Int? {
        val (idempotencyKey, value) =
            sql.rows("SELECT idempotency_key, value FROM applied WHERE mutation_id = ?", request.mutationId)
                .singleOrNull() ?: return null
        if (idempotencyKey != request.idempotencyKey) {
            report("${request.mutationId} has a new idempotency key: ${request.idempotencyKey}")
        }
        sql.run("INSERT INTO repeated(mutation_id) VALUES (?)", request.mutationId)
        return value.toInt()
    }

    private fun apply(
        id: String,
        request: MutationPush<ItemKey, Int>,
    ): Int {
        val write = "${request.mutationId} to $id"
        val base = (request.base as? MutationPresence.Present)?.value
        val current = value(id)
        val new = (request.mine as MutationPresence.Present).value
        if (base != current) report("$write is based on $base, but the value is $current")
        if (new != (current ?: 0) + 1) report("$write changes $current to $new")
        val last = sql.rows("SELECT MAX(sequence) FROM applied WHERE item = ?", id).single().single()
        if (last.isNotEmpty() && last.toLong() > request.clientSequence) report("$write arrived after $last")
        val retired = sql.rows("SELECT MAX(through) FROM retired").single().single()
        if (retired.isNotEmpty() && retired.toLong() >= request.clientSequence) report("$write was retired")
        sql.run("INSERT OR REPLACE INTO item(id, value) VALUES (?, ?)", id, new.toLong())
        sql.run(
            "INSERT INTO applied(sequence, mutation_id, idempotency_key, item, value) VALUES (?, ?, ?, ?, ?)",
            request.clientSequence,
            request.mutationId,
            request.idempotencyKey,
            id,
            new.toLong(),
        )
        return new
    }

    private fun value(id: String): Int? =
        sql.rows("SELECT value FROM item WHERE id = ?", id).singleOrNull()?.single()?.toInt()

    private fun canonicalId(key: ItemKey): String = key.canonicalId().replace(PROVISIONAL, "canonical-")

    private fun report(message: String) = sql.run("INSERT INTO violation(message) VALUES (?)", message)
}
