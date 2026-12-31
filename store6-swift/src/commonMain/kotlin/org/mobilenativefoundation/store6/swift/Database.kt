@file:OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class)

package org.mobilenativefoundation.store6.swift

import app.cash.sqldelight.Query
import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.mutations.MutationAcceptance
import org.mobilenativefoundation.store6.mutations.MutationConflictResolution
import org.mobilenativefoundation.store6.mutations.MutationFailureKind
import org.mobilenativefoundation.store6.mutations.MutationKeyResolver
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationServer
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry
import org.mobilenativefoundation.store6.mutations.sqldelight.SqlDelightMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationAliasState
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationFailureRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction
import org.mobilenativefoundation.store6.sqldelight.SqlDelightBookkeeper
import org.mobilenativefoundation.store6.sqldelight.SqlDelightSourceOfTruth

/** The saved value of one key. */
internal class SavedValue(
    val value: SwiftValue,
    /** In milliseconds since 1970. */
    val fetchedAt: Long,
    val isInvalidated: Boolean,
) {
    /** Whether this version of the app can decode the value. */
    val isReadable: Boolean get() = value.swift != null
}

/** A change that the server hasn't accepted. */
internal class SavedWrite(
    val id: String,
    /** The newest key of the value, which can differ from the key in [change]. */
    val key: String,
    val change: SwiftChange,
    val createdAt: Long,
    val failedAttempts: Int,
    val phase: MutationExecutionPhase,
    /** Why the store gave up on the change, or null. */
    val failure: MutationFailureRecord?,
)

/** What the database held at one moment. */
internal data class Content(
    /** For each key that was asked for. Null if nothing is saved. */
    val values: Map<String, SavedValue?>,
    /** The newer key of each key that the server replaced. */
    val aliases: Map<String, String>,
    val pending: List<SavedWrite>,
    val failed: List<SavedWrite>,
    /** The number of commits until then. */
    val commit: Long,
) {
    fun newest(key: String): String = aliases.newest(key)

    /** Returns null if there is no value that this version of the app can decode. */
    fun value(key: String): SavedValue? = values[key]?.takeIf { it.isReadable }
}

private tailrec fun Map<String, String>.newest(key: String): String = newest(this[key] ?: return key)

/** What the Kotlin store needs from the app. */
internal interface AppFunctions :
    Fetcher<SwiftKey, SwiftValue>,
    MutationServer<SwiftKey, SwiftValue>,
    StoreTelemetry {
    /** Returns null if the change must wait until the store knows the server's value. */
    fun project(
        change: SwiftChange,
        value: SwiftValue?,
    ): MutationPresence<SwiftValue>?

    fun resolveConflict(serverValue: SwiftValue?): MutationConflictResolution<SwiftValue>
}

/** The SQLite database of one store, and the Kotlin store that works on it. */
internal class Database(
    driver: SqlDriver,
    private val delegate: StoreDelegate,
    app: AppFunctions,
    scope: CoroutineScope,
) {
    private val driver = ObservedDriver(driver)
    private val transacter = object : TransacterImpl(this.driver) {}

    /** The keys whose rows changed after the last [read]. Null stands for all keys. */
    private val changedKeys = MutableStateFlow<Set<String>?>(emptySet())
    private var knownChanges = emptyMap<String, SwiftChange>()
    private var knownAliases = emptyMap<String, String>()
    private var settledWrites = -1L

    /** Tells which answers of pushes are out of date. */
    val pushes = PushLog()

    init {
        this.driver.run(
            "CREATE TABLE IF NOT EXISTS $VALUES (" +
                "id TEXT NOT NULL PRIMARY KEY, " +
                "payload TEXT NOT NULL, " +
                "fetched_at INTEGER NOT NULL, " +
                "is_invalidated INTEGER NOT NULL)",
        )
    }

    private val source =
        SqlDelightSourceOfTruth<SwiftKey, SwiftValue>(
            driver = this.driver,
            transacter = transacter,
            readQuery = { key -> ValueQuery(this.driver, key.json, delegate) },
            writeRow = { key, value ->
                noteChange(key.json)
                val isInvalidated = !value.isFetched && pushes.isAnswerOutdated(key.json) { hasRow(key.json) }
                this.driver.run(
                    "INSERT OR REPLACE INTO $VALUES VALUES (?, ?, ?, ?)",
                    key.json,
                    value.json,
                    now(),
                    if (isInvalidated) 1L else 0L,
                )
            },
            deleteRow = { key ->
                noteChange(key.json)
                this.driver.run("DELETE FROM $VALUES WHERE id = ?", key.json)
            },
            deleteNamespaceRows = { deleteValues() },
            deleteAllRows = { deleteValues() },
        )
    private val journal = SqlDelightMutationJournalStorage(this.driver, transacter)
    private lateinit var change: MutatorRef<SwiftKey, SwiftValue, SwiftChange>
    private val store: MutationStore<SwiftKey, SwiftValue> =
        mutationStore(
            registry =
                mutatorRegistry {
                    change =
                        mutator(
                            id = "swift",
                            version = 1,
                            codec = SwiftChangeCodec(delegate),
                            stales = { _, _ -> StaleSet(emptySet(), emptySet()) },
                            project = { base, change -> app.project(change, base.orNull()) },
                        )
                },
            server = app,
            keyResolver = MutationKeyResolver { SwiftKey(it.canonicalId) },
            valueCodecVersion = 1,
            valueCodec = SwiftValueCodec(delegate),
        ) {
            fetcher(app)
            telemetry(app)
            persistence(source)
            bookkeeper(SqlDelightBookkeeper(this@Database.driver, transacter))
            journalStorage(journal)
            requireAtomicAcknowledgement()
            conflicts { merge { _, _, theirs -> app.resolveConflict(theirs.orNull()) } }
            parentScope(scope)
        }

    /** Counts the commits, so that a reader can tell whether it has seen the newest one. */
    val commits: StateFlow<Long> get() = driver.commits

    /**
     * Reads the values of [keys] and all writes in one transaction. Takes a value from [known] if its
     * row hasn't changed since the last call. Only one call can run at a time.
     */
    suspend fun read(
        keys: Set<String>,
        known: Map<String, SavedValue?>,
    ): Content {
        var changed: Set<String>? = emptySet()
        try {
            return journal.transaction { journal ->
                // The transaction holds the driver's lock, so both belong to the state that it reads.
                val commit = commits.value
                changed = changedKeys.getAndUpdate { emptySet() }
                val writes = journal.readWrites()
                Content(
                    values =
                        keys.map(knownAliases::newest).distinct().associateWith { key ->
                            val isUnchanged = key in known && changed?.contains(key) == false
                            if (isUnchanged) known[key] else readValue(key, known[key]?.value)
                        },
                    aliases = knownAliases,
                    pending = writes.filter { it.phase in pendingPhases },
                    failed = writes.filter { it.phase == MutationExecutionPhase.PARKED },
                    commit = commit,
                )
            }
        } catch (failure: Throwable) {
            changedKeys.update { newer -> changed?.let { newer?.plus(it) } }
            throw failure
        }
    }

    /** Doesn't decode the value, because the app's code must not run while the transaction holds the lock. */
    private fun readValue(
        key: String,
        known: SwiftValue?,
    ): SavedValue? =
        driver.executeQuery(
            identifier = null,
            sql = "SELECT payload, fetched_at, is_invalidated FROM $VALUES WHERE id = ?",
            mapper = { cursor ->
                QueryResult.Value(
                    if (cursor.next().value) {
                        val json = cursor.getString(0)!!
                        SavedValue(
                            value = known?.takeIf { it.json == json } ?: SwiftValue.ofJson(json, delegate),
                            fetchedAt = cursor.getLong(1)!!,
                            isInvalidated = cursor.getLong(2) != 0L,
                        )
                    } else {
                        null
                    },
                )
            },
            parameters = 1,
        ) { bindString(0, key) }.value

    /** Returns the writes that aren't done, oldest first. */
    private fun MutationJournalTransaction.readWrites(): List<SavedWrite> {
        val clients = clients()
        val unsettled =
            clients.flatMap { client ->
                val executions = executions(client.clientId).associateBy { it.clientSequence }
                intents(client.clientId).mapNotNull { intent ->
                    val execution = executions.getValue(intent.clientSequence)
                    val isOpen = execution.phase in pendingPhases || execution.phase == MutationExecutionPhase.PARKED
                    if (isOpen) intent to execution else null
                }
            }
        val pending = unsettled.filter { (_, execution) -> execution.phase in pendingPhases }
        // The table of aliases only grows, so read it only after a write has left the queue.
        val settled = clients.sumOf { it.lastAllocatedSequence } - pending.size
        if (settled != settledWrites) {
            val ids = pending.map { (intent, _) -> intent.clientId to intent.clientSequence }.toSet()
            // The value is saved under the new key before the alias is active.
            knownAliases =
                aliases()
                    .filter {
                        it.state == MutationAliasState.ACTIVE || it.createdByClientId to it.createdBySequence !in ids
                    }.associate { it.sourceCanonicalId to it.targetCanonicalId }
            settledWrites = settled
        }
        val failures = clients.flatMap { failures(it.clientId) }.associateBy { it.failureId }
        val writes =
            unsettled.map { (intent, execution) ->
                SavedWrite(
                    id = intent.mutationId,
                    key = knownAliases.newest(intent.canonicalId),
                    change =
                        knownChanges[intent.mutationId]
                            ?: SwiftChange.decode(intent.argsBlob.decodeToString(), delegate),
                    createdAt = intent.createdAt,
                    // After a conflict, the store makes a new request.
                    failedAttempts =
                        if (execution.phase == MutationExecutionPhase.REFRESH_REQUIRED) 0 else execution.attempt,
                    phase = execution.phase,
                    failure = execution.activeFailureId?.let(failures::getValue),
                )
            }
        knownChanges = writes.associate { it.id to it.change }
        return writes
    }

    /**
     * Gives up on the writes that this version of the app can't decode, so that they don't hold up the
     * others. Call this before the Kotlin store reads the queue.
     */
    suspend fun parkUnreadableWrites() {
        journal.transaction { journal ->
            for (client in journal.clients()) {
                val intents = journal.intents(client.clientId).associateBy { it.clientSequence }
                val attempts = journal.attempts(client.clientId).associateBy { it.clientSequence to it.generation }
                for (execution in journal.executions(client.clientId)) {
                    if (execution.phase !in pendingPhases || execution.phase == MutationExecutionPhase.ACKED) continue
                    val intent = intents.getValue(execution.clientSequence)
                    val attempt = attempts[execution.clientSequence to execution.currentGeneration]
                    val values = listOfNotNull(attempt?.baseBlob, attempt?.mineBlob).map { it.decodeToString() }
                    val change = SwiftChange.decode(intent.argsBlob.decodeToString(), delegate)
                    when {
                        !delegate.canDecodeKey(intent.canonicalId) ->
                            journal.park(execution, MutationFailureKind.IDENTITY, "key-codec")
                        change.swift == null ->
                            journal.park(execution, MutationFailureKind.CODEC, "args-codec")
                        values.any { delegate.decodeValue(it) == null } ->
                            journal.park(execution, MutationFailureKind.CODEC, "value-codec-pre-ack")
                    }
                }
            }
        }
    }

    /** Fetches the value, or waits for a fetch that is already running. */
    suspend fun fetch(key: String) {
        store.get(SwiftKey(key), Freshness.MustBeFresh)
    }

    /**
     * Notes that the server confirmed this value, which the Kotlin store saves only in its own table. Does
     * nothing if the answer of a push has replaced the value.
     */
    suspend fun confirm(
        key: String,
        value: SwiftValue,
    ) {
        source.withTransaction {
            noteChange(key)
            driver.run(
                "UPDATE $VALUES SET fetched_at = ?, is_invalidated = 0 WHERE id = ? AND payload = ?",
                now(),
                key,
                value.json,
            )
        }
    }

    /**
     * Marks one value as out of date, or all values if [key] is null. If a push waits for its answer, that
     * answer is out of date too.
     */
    suspend fun invalidate(key: String?) {
        pushes.noteInvalidation(key)
        source.withTransaction {
            noteChange(key)
            if (key == null) {
                driver.run("UPDATE $VALUES SET is_invalidated = 1")
            } else {
                driver.run("UPDATE $VALUES SET is_invalidated = 1 WHERE id = ?", key)
            }
        }
    }

    suspend fun clear(key: String) {
        store.clear(SwiftKey(key))
    }

    suspend fun mutate(
        key: String,
        change: SwiftChange,
    ) {
        store.mutate(SwiftKey(key), this.change, change)
    }

    /** Sends the pending writes that can be sent. */
    suspend fun drain() {
        store.drain(overrideBackoff = true)
    }

    /** Returns whether the Kotlin store knows that it gave up on this write. */
    suspend fun isDeadLetter(id: String): Boolean = store.deadLetters().any { it.mutationId == id }

    /** Returns whether the server may have accepted a failed write. */
    suspend fun mayBeAccepted(id: String): Boolean =
        store.deadLetters().any { it.mutationId == id && it.acceptance != MutationAcceptance.NOT_ACCEPTED }

    suspend fun discard(id: String) {
        store.discardDeadLetter(id)
        pushes.end(id)
    }

    suspend fun requeue(id: String) {
        store.requeueDeadLetter(id, allowDuplicate = true)
    }

    fun closeStore() {
        store.close()
    }

    /** Call this when nothing uses the store anymore. */
    fun closeDriver() {
        driver.close()
    }

    private fun hasRow(key: String): Boolean =
        driver
            .executeQuery(
                identifier = null,
                sql = "SELECT 1 FROM $VALUES WHERE id = ?",
                mapper = { cursor -> cursor.next() },
                parameters = 1,
            ) { bindString(0, key) }
            .value

    private fun deleteValues() {
        noteChange(null)
        driver.run("DELETE FROM $VALUES")
    }

    /** Makes the next [read] read this row again, or all rows if [key] is null. Call this in the transaction. */
    private fun noteChange(key: String?) {
        checkNotNull(driver.currentTransaction()).afterCommit {
            changedKeys.update { keys -> key?.let { keys?.plus(it) } }
            driver.noteCommit()
        }
    }
}

private const val VALUES = "store6_swift_value"

private val pendingPhases =
    setOf(
        MutationExecutionPhase.UNPREPARED,
        MutationExecutionPhase.READY,
        MutationExecutionPhase.INFLIGHT,
        MutationExecutionPhase.REFRESH_REQUIRED,
        MutationExecutionPhase.ACKED,
    )

private fun MutationJournalTransaction.park(
    execution: MutationExecutionRecord,
    kind: MutationFailureKind,
    detail: String,
) {
    val failure =
        appendFailure(
            clientId = execution.clientId,
            clientSequence = execution.clientSequence,
            generation = execution.currentGeneration,
            kind = kind,
            detail = detail,
            message = UNREADABLE_CHANGE,
            occurredAt = now(),
        )
    advanceExecution(
        MutationExecutionRecord(
            clientId = execution.clientId,
            clientSequence = execution.clientSequence,
            phase = MutationExecutionPhase.PARKED,
            currentGeneration = execution.currentGeneration,
            attempt = execution.attempt,
            lastAttemptAt = execution.lastAttemptAt,
            activeFailureId = failure.failureId,
            retiredAt = null,
        ),
    )
}

internal fun MutationPresence<SwiftValue>.orNull(): SwiftValue? =
    (this as? MutationPresence.Present)?.value

/** Encodes the result of a change. Throws [StoreFailure] if that fails, so that the write fails. */
internal fun presence(value: SwiftValue?): MutationPresence<SwiftValue> =
    if (value == null) MutationPresence.Absent else MutationPresence.Present(value.also { it.json })

/**
 * Knows for each push whether something newer than its answer can have arrived since it began: the answer
 * of a fetch, or a call of `invalidate`. The answer of the push is then out of date.
 */
internal class PushLog {
    private enum class State {
        CURRENT,

        /** The server has just given the value this key. */
        NEW_KEY,

        /** A fetch found no value. */
        NOT_FOUND,
        OUTDATED,
    }

    private class Push(
        val writeId: String,
        val state: State,
    )

    /** The newest push of each key. */
    private val pushes = MutableStateFlow(emptyMap<String, Push>())

    /**
     * Call this before each push. If the store pushes a write again after an error, this keeps what is
     * known since the first try, because the server can have applied the write then.
     */
    fun begin(
        writeId: String,
        key: String,
    ) {
        pushes.update { if (it[key]?.writeId == writeId) it else it + (key to Push(writeId, State.CURRENT)) }
    }

    /** Call this for a push that can have begun before the store was opened. */
    fun continueFromEarlierLaunch(
        writeId: String,
        key: String,
    ) {
        pushes.update { it + (key to Push(writeId, State.OUTDATED)) }
    }

    /** Call this when a fetch has returned an answer, before the Kotlin store saves it. */
    fun noteFetch(
        key: String,
        hasFound: Boolean,
    ) {
        if (hasFound) return noteNewerValue(key)
        pushes.update { pushes ->
            val push = pushes[key]
            if (push == null || push.state == State.OUTDATED) return@update pushes
            pushes + (key to Push(push.writeId, State.NOT_FOUND))
        }
    }

    /** Call this if the app marks a value as out of date, or all values if [key] is null. */
    fun noteInvalidation(key: String?) = noteNewerValue(key)

    private fun noteNewerValue(key: String?) {
        pushes.update { pushes ->
            // This includes the new key if the server has just given the value one.
            val writeId = key?.let(pushes::get)?.writeId
            pushes.mapValues { (_, push) ->
                if (key == null || push.writeId == writeId) Push(push.writeId, State.OUTDATED) else push
            }
        }
    }

    /** Call this if the server gives a value a new key, before the Kotlin store saves the value. */
    fun noteNewKey(
        writeId: String,
        key: String,
    ) {
        pushes.update { pushes ->
            // The server can have a value with the new key even if a fetch with the old key found none.
            val isOutdated = pushes.values.any { it.writeId == writeId && it.state == State.OUTDATED }
            pushes + (key to Push(writeId, if (isOutdated) State.OUTDATED else State.NEW_KEY))
        }
    }

    /** Whether the answer of the newest push of this key is out of date. That of an unknown push can be. */
    fun isAnswerOutdated(
        key: String,
        hasRow: () -> Boolean,
    ): Boolean =
        when (pushes.value[key]?.state) {
            State.CURRENT -> false
            // Without a row, nothing has saved a newer value with this key yet.
            State.NEW_KEY -> hasRow()
            State.NOT_FOUND, State.OUTDATED, null -> true
        }

    /** Whether the answer of this deletion is out of date. That of an unknown push can be. */
    fun isDeletionOutdated(writeId: String): Boolean =
        pushes.value.values
            .firstOrNull { it.writeId == writeId }
            ?.state != State.CURRENT

    /** Call this when the store saved the answer or discarded the write, or if the server changed nothing. */
    fun end(writeId: String) {
        pushes.update { pushes -> pushes.filterValues { it.writeId != writeId } }
    }
}

/** Counts the commits of a driver. */
private class ObservedDriver(
    private val driver: SqlDriver,
) : SqlDriver by driver {
    private val commitCount = MutableStateFlow(0L)
    val commits: StateFlow<Long> get() = commitCount

    fun noteCommit() {
        commitCount.update { it + 1 }
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> =
        driver.execute(identifier, sql, parameters, binders).also {
            currentTransaction()?.afterCommit(::noteCommit) ?: noteCommit()
        }
}

private fun SqlDriver.run(
    sql: String,
    vararg arguments: Any,
) {
    execute(null, sql, arguments.size) {
        arguments.forEachIndexed { index, argument ->
            if (argument is Long) bindLong(index, argument) else bindString(index, argument.toString())
        }
    }.value
}

private class ValueQuery(
    private val driver: SqlDriver,
    private val key: String,
    delegate: StoreDelegate,
) : Query<SwiftValue>({ cursor -> SwiftValue.ofJson(cursor.getString(0)!!, delegate) }) {
    override fun <R> execute(mapper: (SqlCursor) -> QueryResult<R>): QueryResult<R> =
        driver.executeQuery(null, "SELECT payload FROM $VALUES WHERE id = ?", mapper, 1) { bindString(0, key) }

    // The Kotlin store observes its own writes, and nothing else writes to the table.
    override fun addListener(listener: Listener) = Unit

    override fun removeListener(listener: Listener) = Unit
}
