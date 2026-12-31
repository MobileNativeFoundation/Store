@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlin.concurrent.Volatile
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.mutations.MutationAbsentAck
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.MutationStoreBuilder
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.sqldelight.SqlDelightBookkeeper
import org.mobilenativefoundation.store6.sqldelight.SqlDelightSourceOfTruth

/** Opens a database file that survives closing its driver. */
internal expect fun openFileDriver(
    name: String,
    writeAheadLog: Boolean,
): SqlDriver

internal expect fun deleteDatabaseFile(name: String)

internal data class AckKey(
    private val id: String,
    private val namespaceName: String = "items",
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace(namespaceName)

    override fun canonicalId(): String = id
}

internal object AckStringCodec : MutationCodec<String> {
    override fun encode(value: String): ByteArray = value.encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): String = bytes.decodeToString()
}

/** What the server answers when it accepts a write. */
internal enum class ServerAnswer {
    SAME_KEY,
    DIFFERENT_KEY,
    DELETED,
}

internal class AckServer(
    private val answer: ServerAnswer,
) : MutationServer<AckKey, String> {
    var pushes: Int = 0

    override suspend fun push(request: MutationPush<AckKey, String>): MutationAck<AckKey, String> {
        pushes++
        return when (answer) {
            ServerAnswer.SAME_KEY -> MutationPresentAck("accepted-$pushes", "accepted-etag", null)
            ServerAnswer.DIFFERENT_KEY ->
                MutationPresentAck("accepted-$pushes", "accepted-etag", CANONICAL_KEY)
            ServerAnswer.DELETED -> MutationAbsentAck("accepted-etag")
        }
    }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(request.retiredThroughSequence)
}

internal val WRITTEN_KEY = AckKey("written")
internal val CANONICAL_KEY = AckKey("canonical")
internal val STALED_KEY = AckKey("staled")

/** The app's row table and the three SQLDelight adapters, all on [driver]. */
internal class AckDatabase(
    val driver: SqlDriver,
) {
    private val rows = RowTransacter(driver)

    val transacter: Transacter
        get() = rows

    init {
        driver.execute(
            null,
            "CREATE TABLE IF NOT EXISTS item(id TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)",
            0,
            null,
        ).value
    }

    val bookkeeper: Bookkeeper = SqlDelightBookkeeper(driver, rows)
    val journal = SqlDelightMutationJournalStorage(driver, rows)
    val sourceOfTruth: SourceOfTruth<AckKey, String> =
        SqlDelightSourceOfTruth(
            driver = driver,
            transacter = rows,
            readQuery = { key -> rows.select(key.canonicalId()) },
            writeRow = { key, value -> rows.upsert(key.canonicalId(), value) },
            deleteRow = { key -> rows.delete(key.canonicalId()) },
            deleteNamespaceRows = { rows.deleteAll() },
            deleteAllRows = { rows.deleteAll() },
        )

    fun select(key: AckKey): Query<String> = rows.select(key.canonicalId())

    fun value(key: AckKey): String? = select(key).executeAsOneOrNull()

    suspend fun status(key: AckKey): KeyStatus? = bookkeeper.status(key)

    suspend fun phases(): List<MutationExecutionPhase> =
        journal.transaction { transaction ->
            transaction.clients().flatMap { client -> transaction.executions(client.clientId) }
        }.map { execution -> execution.phase }
}

private class RowTransacter(
    driver: SqlDriver,
) : TransacterImpl(driver) {
    fun select(id: String): Query<String> =
        object : Query<String>({ cursor -> cursor.getString(0)!! }) {
            override fun <R> execute(mapper: (SqlCursor) -> QueryResult<R>): QueryResult<R> =
                driver.executeQuery(null, "SELECT value FROM item WHERE id = ?", mapper, 1) {
                    bindString(0, id)
                }

            override fun addListener(listener: Listener) {
                driver.addListener("item", listener = listener)
            }

            override fun removeListener(listener: Listener) {
                driver.removeListener("item", listener = listener)
            }
        }

    fun upsert(
        id: String,
        value: String,
    ) {
        driver.execute(null, "INSERT OR REPLACE INTO item(id, value) VALUES (?, ?)", 2) {
            bindString(0, id)
            bindString(1, value)
        }.value
        notifyItem(1)
    }

    fun delete(id: String) {
        driver.execute(null, "DELETE FROM item WHERE id = ?", 1) { bindString(0, id) }.value
        notifyItem(2)
    }

    fun deleteAll() {
        driver.execute(null, "DELETE FROM item", 0, null).value
        notifyItem(3)
    }

    private fun notifyItem(identifier: Int) = notifyQueries(identifier) { emit -> emit("item") }
}

/** Reports each step to [onStep] before it runs, or after it for [Step.StatementDone]. */
internal class SteppingDriver(
    private val delegate: SqlDriver,
) : SqlDriver by delegate {
    sealed interface Step {
        data object Begin : Step

        data class Statement(val sql: String) : Step

        data class StatementDone(val sql: String) : Step

        /** SQLDelight notifies query listeners after the outermost commit. */
        data object ListenersNotified : Step
    }

    @Volatile
    var onStep: (Step) -> Unit = {}

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        onStep(Step.Statement(sql))
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
            .also { onStep(Step.StatementDone(sql)) }
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        onStep(Step.Statement(sql))
        return delegate.execute(identifier, sql, parameters, binders)
            .also { onStep(Step.StatementDone(sql)) }
    }

    override fun newTransaction(): QueryResult<Transacter.Transaction> {
        if (delegate.currentTransaction() == null) onStep(Step.Begin)
        return delegate.newTransaction()
    }

    override fun notifyListeners(vararg queryKeys: String) {
        onStep(Step.ListenersNotified)
        delegate.notifyListeners(*queryKeys)
    }
}

internal class AckMutators(
    val registry: org.mobilenativefoundation.store6.mutations.MutatorRegistry<AckKey, String>,
    val set: MutatorRef<AckKey, String, String>,
)

/** A mutator that replaces the value, and marks [stales] stale once the write is adopted. */
internal fun ackMutators(stales: Set<AckKey> = emptySet()): AckMutators {
    lateinit var set: MutatorRef<AckKey, String, String>
    val registry =
        mutatorRegistry<AckKey, String> {
            set =
                upsert(
                    id = "set",
                    version = 1,
                    codec = AckStringCodec,
                    stales = { _, _ -> StaleSet(stales, emptySet()) },
                ) { _, value -> MutationPresence.Present(value) }
        }
    return AckMutators(registry, set)
}

internal fun openAckStore(
    database: AckDatabase,
    server: MutationServer<AckKey, String>,
    mutators: AckMutators,
    fetch: suspend (AckKey) -> String = { "base" },
    requireAtomic: Boolean = true,
    sourceOfTruth: SourceOfTruth<AckKey, String> = database.sourceOfTruth,
    bookkeeper: Bookkeeper = database.bookkeeper,
    journal: MutationJournalStorage = database.journal,
    configure: MutationStoreBuilder<AckKey, String>.() -> Unit = {},
): MutationStore<AckKey, String> =
    mutationStore(
        registry = mutators.registry,
        server = server,
        keyResolver = { identity -> AckKey(identity.canonicalId) },
        valueCodecVersion = 1,
        valueCodec = AckStringCodec,
    ) {
        fetcher(fetch)
        persistence(sourceOfTruth)
        bookkeeper(bookkeeper)
        journalStorage(journal)
        if (requireAtomic) requireAtomicAcknowledgement()
        configure()
    }
