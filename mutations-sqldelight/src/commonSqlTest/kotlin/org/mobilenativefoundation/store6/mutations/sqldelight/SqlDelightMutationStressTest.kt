@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.mutations.MutationAbsentAck
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationConflictResolution
import org.mobilenativefoundation.store6.mutations.MutationFailureKind
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRejectedException
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.MutationStoreBuilder
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry

/**
 * Writes for a long time against an unreliable server and an unreliable database, and closes the
 * store again and again while it sends. In the end, the server must have applied each write that it
 * did not refuse exactly once and in order, and must know that all writes are finished. The database
 * must hold the server's values, and the journal must hold no write.
 *
 * The environment variable `STORE6_MUTATION_STRESS_SECONDS` sets how long the test writes.
 */
class SqlDelightMutationStressTest {
    @Test
    fun manyWritesFailuresAndRestarts_applyEachWriteOnceAndEmptyTheJournal(): TestResult {
        val duration = (environmentVariable("STORE6_MUTATION_STRESS_SECONDS")?.toInt() ?: 15).seconds
        return runTest(timeout = duration + 180.seconds) {
            withContext(Dispatchers.Default) {
                val name = "store6-mutation-stress.db"
                deleteDatabaseFile(name)
                try {
                    val run = StressRun(name)
                    val start = TimeSource.Monotonic.markNow()
                    var round = 0
                    while (start.elapsedNow() < duration) {
                        run.writeWithOneDriver(firstRound = round)
                        round += ROUNDS_PER_DRIVER
                    }
                    run.finish()
                    println("Store 6 mutation stress: $round rounds, ${run.server.appliedCount} writes applied")
                } finally {
                    deleteDatabaseFile(name)
                }
            }
        }
    }
}

private const val WRITERS = 4
private const val WRITES_PER_ROUND = 25
private const val MAX_QUEUED_WRITES = 20

/** An app can close a store and open the next one on the same driver. A restarted app opens a new driver. */
private const val ROUNDS_PER_DRIVER = 3

/** A provisional key is written for this many rounds. Then a new one replaces it. */
private const val ROUNDS_PER_PROVISIONAL_KEY = 4

private class StressRun(
    private val databaseName: String,
) {
    private val random = Random(1)
    val server = UnreliableServer(Random(2))
    private val mutators = StressMutators()

    /** For each key, the IDs that `mutate` and `requeueDeadLetter` returned, in order. */
    private val written = mutableMapOf<AckKey, MutableList<String>>()
    private val writtenLock = Mutex()

    /**
     * Opens the database and uses it for [ROUNDS_PER_DRIVER] rounds. Each round after the first
     * opens a store while the closed store of the round before can still finish a save.
     */
    suspend fun writeWithOneDriver(firstRound: Int) {
        val file = openFileDriver(databaseName, writeAheadLog = true)
        val driver = UnreliableDriver(file, Random(firstRound))
        val lifetime = Job()
        try {
            repeat(ROUNDS_PER_DRIVER) { writeAndStop(driver, lifetime, firstRound + it) }
            // Stores on two drivers do not wait for each other. A save on this driver can make a save on
            // the next driver fail with SQLITE_BUSY.
            lifetime.children.toList().joinAll()
        } finally {
            file.close()
        }
    }

    /** Writes, drains, and reads at the same time, then closes the store while it still works. */
    private suspend fun writeAndStop(
        driver: UnreliableDriver,
        lifetime: Job,
        round: Int,
    ) {
        driver.isReliable = true
        val store = openStore(driver) { parentScope(CoroutineScope(lifetime)) }
        resolveDeadLetters(store)
        driver.isReliable = false
        coroutineScope {
            val writers = List(WRITERS) { writer -> launch { write(store, round, writer) } }
            val others =
                listOf(
                    launch { repeatUntilClosed { store.drain(overrideBackoff = true) } },
                    launch { repeatUntilClosed { store.drain(keysOf(0, round).first()) } },
                    launch { repeatUntilClosed { store.stream(keysOf(1, round).first()).collect {} } },
                )
            // In every fourth round, the app stops while it still writes.
            if (round % 4 == 3) delay(random.nextLong(5, 100)) else writers.joinAll()
            store.close()
            others.joinAll()
        }
    }

    suspend fun finish() {
        server.isReliable = true
        val driver = openFileDriver(databaseName, writeAheadLog = true)
        try {
            val store = openStore(driver)
            try {
                drainCompletely(store)
                resolveDeadLetters(store)
                drainCompletely(store)

                assertEquals(emptyList(), store.deadLetters().map { it.failure.message })
                assertEquals(emptyList(), store.pendingWrites().map { it.mutationId })
                assertEquals(emptyList(), server.violations)
                written.forEach { (key, ids) ->
                    val applied = server.applied(key)
                    assertEquals(applied.distinct(), applied, "$key: a write was applied twice")
                    assertEquals(ids - server.rejected, applied, "$key: writes")
                }
                val database = AckDatabase(driver)
                val expected = server.values()
                assertEquals(emptySet(), expected.keys - written.keys, "keys that no writer used")
                assertTrue(expected.isNotEmpty())
                assertEquals(expected, expected.mapValues { (key, _) -> database.value(key) })
                assertEquals(
                    database.journal.transaction { it.clients().single().lastAllocatedSequence },
                    server.retiredThrough,
                    "the last finished write that the server knows",
                )
                JOURNAL_TABLES.forEach { table ->
                    assertEquals(0, rowCount(driver, table), "$table: rows left")
                }
            } finally {
                store.close()
            }
        } finally {
            driver.close()
        }
    }

    private suspend fun resolveDeadLetters(store: MutationStore<AckKey, String>) {
        store.deadLetters().forEach { deadLetter ->
            assertEquals(MutationFailureKind.REJECTED, deadLetter.failure.kind, deadLetter.failure.message)
            if (random.nextBoolean()) {
                store.discardDeadLetter(deadLetter.mutationId)
            } else {
                val id = checkNotNull(store.requeueDeadLetter(deadLetter.mutationId))
                remember(AckKey(deadLetter.canonicalId, deadLetter.namespace), id)
            }
        }
    }

    private suspend fun remember(
        key: AckKey,
        id: String,
    ) = writtenLock.withLock { written.getOrPut(server.canonical(key)) { mutableListOf() } += id }

    private suspend fun drainCompletely(store: MutationStore<AckKey, String>) {
        repeat(10 * MAX_QUEUED_WRITES) {
            if (store.pendingWrites().isNotEmpty()) store.drain(overrideBackoff = true)
        }
        // Reports the last finished writes to the server, which then lets the journal delete them.
        store.drain()
    }

    private suspend fun write(
        store: MutationStore<AckKey, String>,
        round: Int,
        writer: Int,
    ) {
        val random = Random(round * WRITERS + writer)
        var writes = 0
        repeatUntilClosed {
            if (writes == WRITES_PER_ROUND) return
            if (store.pendingWrites().size < MAX_QUEUED_WRITES) {
                writes++
                val key = keysOf(writer, round).random(random)
                val mutator = if (random.nextInt(10) == 0) mutators.delete else mutators.count
                remember(key, store.mutate(key, mutator, Unit))
            }
        }
    }

    /** Repeats [step], also after a simulated failure, until the store is closed. */
    private suspend inline fun repeatUntilClosed(step: () -> Unit) {
        while (true) {
            try {
                step()
            } catch (_: CancellationException) {
                return
            } catch (failure: Exception) {
                if (failure.message == "Store is closed.") return
                if (generateSequence<Throwable>(failure) { it.cause }.none { it is SimulatedFailure }) throw failure
            }
            delay(1)
        }
    }

    /** Each key has one writer, so that writer knows the order of the writes to it. */
    private fun keysOf(
        writer: Int,
        round: Int,
    ): List<AckKey> =
        listOf(
            AckKey("$writer-a", "first"),
            AckKey("$writer-b", "second"),
            AckKey("$PROVISIONAL$writer-${round / ROUNDS_PER_PROVISIONAL_KEY}", "first"),
        )

    private fun openStore(
        driver: SqlDriver,
        configure: MutationStoreBuilder<AckKey, String>.() -> Unit = {},
    ): MutationStore<AckKey, String> {
        val database = AckDatabase(driver)
        return mutationStore(
            registry = mutators.registry,
            server = server,
            keyResolver = { identity ->
                AckKey(identity.canonicalId, identity.namespace)
            },
            valueCodecVersion = 1,
            valueCodec = AckStringCodec,
        ) {
            fetcherOfResult { key -> server.fetch(key) }
            persistence(database.sourceOfTruth)
            bookkeeper(database.bookkeeper)
            journalStorage(database.journal)
            requireAtomicAcknowledgement()
            configure()
            conflicts {
                merge { base, mine, theirs ->
                    MutationConflictResolution.Retry(
                        when (mine) {
                            is MutationPresence.Present ->
                                MutationPresence.Present(
                                    (theirs.count() + mine.count() - base.count()).toString(),
                                )
                            MutationPresence.Absent -> mine
                        },
                    )
                }
            }
        }
    }

    private fun rowCount(
        driver: SqlDriver,
        table: String,
    ): Long =
        driver.executeQuery(
            null,
            "SELECT COUNT(*) FROM $table",
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0)!! else -1) },
            0,
        ).value
}

private const val PROVISIONAL = "provisional-"

private val JOURNAL_TABLES =
    listOf(
        "store6_mutation_intent",
        "store6_mutation_execution",
        "store6_mutation_attempt",
        "store6_mutation_ack",
        "store6_mutation_failure",
        "store6_mutation_effect",
    )

/** Values are numbers. One mutator adds 1, and the other deletes the value. */
private class StressMutators {
    lateinit var count: MutatorRef<AckKey, String, Unit>
        private set
    lateinit var delete: MutatorRef<AckKey, String, Unit>
        private set

    val registry =
        mutatorRegistry<AckKey, String> {
            count =
                upsert(
                    id = "count",
                    version = 1,
                    codec = UnitCodec,
                    stales = { key, _ ->
                        StaleSet(setOf(AckKey("${key.canonicalId()}-list", key.namespace.value)), emptySet())
                    },
                ) { base, _ -> MutationPresence.Present((base.count() + 1).toString()) }
            delete = delete(id = "delete") { _, _ -> StaleSet(emptySet(), emptySet()) }
        }
}

private object UnitCodec : MutationCodec<Unit> {
    override fun encode(value: Unit): ByteArray = ByteArray(0)

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ) = Unit
}

private fun MutationPresence<String>.count(): Int =
    (this as? MutationPresence.Present)?.value?.toInt() ?: 0

private class SimulatedFailure(
    message: String,
) : Exception(message)

/** Fails before a statement or a transaction now and then. */
private class UnreliableDriver(
    private val delegate: SqlDriver,
    private val random: Random,
) : SqlDriver by delegate {
    @Volatile
    var isReliable = true

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        failSometimes()
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        failSometimes()
        return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun newTransaction(): QueryResult<Transacter.Transaction> {
        failSometimes()
        return delegate.newTransaction()
    }

    private fun failSometimes() {
        if (!isReliable && random.nextInt(1_000) == 0) throw SimulatedFailure("The database failed.")
    }
}

/**
 * Applies a write if its base is the current value. It loses requests and answers, refuses some
 * writes, changes values by itself, and moves each provisional key to another key.
 */
private class UnreliableServer(
    private val random: Random,
) : MutationServer<AckKey, String> {
    private class Entry(
        var value: String? = null,
        var revision: Int = 0,
        val applied: MutableList<String> = mutableListOf(),
        var lastSequence: Long = 0,
    )

    private val lock = Mutex()
    private val entries = mutableMapOf<AckKey, Entry>()
    private val answers = mutableMapOf<String, MutationAck<AckKey, String>>()
    private val sequences = mutableMapOf<String, Long>()
    var retiredThrough = 0L
        private set

    val violations = mutableListOf<String>()
    val rejected = mutableSetOf<String>()
    var isReliable = false
    var appliedCount = 0
        private set

    fun canonical(key: AckKey): AckKey =
        if (key.canonicalId().startsWith(PROVISIONAL)) {
            AckKey("canonical-${key.canonicalId().removePrefix(PROVISIONAL)}", key.namespace.value)
        } else {
            key
        }

    fun applied(key: AckKey): List<String> = entries[key]?.applied.orEmpty()

    fun values(): Map<AckKey, String?> = entries.mapValues { (_, entry) -> entry.value }

    suspend fun fetch(key: AckKey): FetcherResult<String> =
        lock.withLock {
            loseSometimes("request")
            val value = entries[canonical(key)]?.value
            if (value == null) FetcherResult.Deleted else FetcherResult.Success(value)
        }

    override suspend fun push(request: MutationPush<AckKey, String>): MutationAck<AckKey, String> =
        lock.withLock {
            loseSometimes("request")
            if (request.clientSequence <= retiredThrough) {
                violations += "${request.mutationId} was sent after its retirement"
            }
            if (request.mutationId in rejected) throw MutationRejectedException("Refused.")
            val answer = answers[request.idempotencyKey] ?: apply(request)
            loseSometimes("answer")
            answer
        }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        lock.withLock {
            loseSometimes("request")
            retiredThrough = maxOf(retiredThrough, request.retiredThroughSequence)
            sequences.entries.removeAll { (key, sequence) ->
                (sequence <= retiredThrough).also { retired -> if (retired) answers -= key }
            }
            MutationRetirementAck(retiredThrough)
        }

    private fun apply(request: MutationPush<AckKey, String>): MutationAck<AckKey, String> {
        val key = canonical(request.key)
        val entry = entries.getOrPut(key) { Entry() }
        if (!isReliable && entry.value != null && random.nextInt(10) == 0) {
            entry.value = (entry.value!!.toInt() + 1000).toString()
            entry.revision++
        }
        val base = (request.base as? MutationPresence.Present)?.value
        if (base != entry.value) {
            throw StoreResults.exception(
                StoreResults.conflict(RevisionMeta(entry.revision), "The value changed."),
            )
        }
        // Refuses only a write with a current base. If the store could not save an earlier conflict, it
        // would keep the older value, because it doesn't fetch after a refusal.
        if (!isReliable && random.nextInt(50) == 0) {
            rejected += request.mutationId
            throw MutationRejectedException("Refused.")
        }
        val mine = (request.mine as? MutationPresence.Present)?.value
        if (mine != null && mine.toInt() != (base?.toInt() ?: 0) + 1) {
            violations += "${request.mutationId} changed $base to $mine"
        }
        if (request.clientSequence <= entry.lastSequence) {
            violations += "${request.mutationId} was applied after ${entry.lastSequence}"
        }
        entry.lastSequence = request.clientSequence
        entry.applied += request.mutationId
        appliedCount++
        entry.revision++
        val etag = entry.revision.toString()
        entry.value = mine
        val answer =
            if (mine == null) {
                MutationAbsentAck(etag)
            } else {
                MutationPresentAck(mine, etag, key.takeIf { it != request.key })
            }
        answers[request.idempotencyKey] = answer
        sequences[request.idempotencyKey] = request.clientSequence
        return answer
    }

    private fun loseSometimes(what: String) {
        if (!isReliable && random.nextInt(10) == 0) throw SimulatedFailure("The $what was lost.")
    }

    private class RevisionMeta(
        revision: Int,
    ) : StoreMeta {
        override val writtenAtEpochMillis: Long = revision.toLong()
        override val etag: String = revision.toString()
    }
}
