@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.Query
import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.MutationAbsentAck
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationConflictResolution
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.MutatorRegistry
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry
import org.mobilenativefoundation.store6.sqldelight.SqlDelightBookkeeper
import org.mobilenativefoundation.store6.sqldelight.SqlDelightSourceOfTruth

// The app whose journal ReleasedJournalUpgradeTest opens. tooling/journal-fixtures compiles this
// file against a published Store 6 version to write the journal, so use only API that the published
// version has too.

internal data class NoteKey(
    private val id: String,
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("notes")

    override fun canonicalId(): String = id
}

internal object NoteCodec : MutationCodec<String> {
    override fun encode(value: String): ByteArray = value.encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): String = bytes.decodeToString()
}

/** The write that [journalPhase] describes. The app stopped while it was in that phase. */
internal enum class ReleasedJournal(
    val journalPhase: String,
) {
    QUEUED("UNPREPARED"),
    FAILED("READY"),
    INFLIGHT("INFLIGHT"),
    CONFLICT("REFRESH_REQUIRED"),
    ACKED("ACKED"),
    EFFECTS("EFFECTS_PENDING"),
    ;

    val fileName: String
        get() = "${name.lowercase()}.db"
}

internal object NoteKeys {
    /** Written, sent, and retired. */
    val SENT = NoteKey("sent")

    /** Deleted on the server, which leaves a tombstone in the journal. */
    val DELETED = NoteKey("deleted")

    /** Created under this key. The server moved it to [CANONICAL]. */
    val PROVISIONAL = NoteKey("provisional")
    val CANONICAL = NoteKey("canonical")

    /** Its write is a dead letter, because the mutator threw. */
    val DEAD = NoteKey("dead")

    /** Its first write is in [ReleasedJournal.journalPhase]. A second one waits. */
    val STOPPED = NoteKey("stopped")

    /** Its write waits. */
    val WAITING = NoteKey("waiting")

    /** The first write to [STOPPED] marks this key stale. */
    val STALED = NoteKey("staled")

    /** What the server has before the app writes. */
    val INITIAL = mapOf(DELETED to "old", STALED to "old")
}

/** An argument that makes the mutator throw while [NoteMutators.rejectsBadNotes] is true. */
internal const val BAD_NOTE = "bad"

internal class NoteMutators(
    private val rejectsBadNotes: Boolean,
) {
    lateinit var append: MutatorRef<NoteKey, String, String>
        private set
    lateinit var delete: MutatorRef<NoteKey, String, Unit>
        private set

    val registry: MutatorRegistry<NoteKey, String> =
        mutatorRegistry {
            append =
                upsert(
                    id = "append",
                    version = 1,
                    codec = NoteCodec,
                    stales = { key, note ->
                        val isFirstWrite = key == NoteKeys.STOPPED && note == "1"
                        StaleSet(if (isFirstWrite) setOf(NoteKeys.STALED) else emptySet(), emptySet())
                    },
                ) { base, note ->
                    check(!(rejectsBadNotes && note == BAD_NOTE)) { "bad note" }
                    val previous = (base as? MutationPresence.Present)?.value.orEmpty()
                    MutationPresence.Present(previous + note)
                }
            delete = delete(id = "delete") { _, _ -> StaleSet(emptySet(), emptySet()) }
        }
}

/** Applies every write. [onPush] runs first and can throw or stop the process. */
internal class NoteServer(
    initial: Map<NoteKey, String> = emptyMap(),
    var onPush: (MutationPush<NoteKey, String>) -> Unit = {},
) : MutationServer<NoteKey, String> {
    private val values = initial.toMutableMap()
    val pushes = mutableListOf<MutationPush<NoteKey, String>>()

    fun fetch(key: NoteKey): String = values.getValue(key)

    override suspend fun push(request: MutationPush<NoteKey, String>): MutationAck<NoteKey, String> {
        onPush(request)
        pushes += request
        val canonical = NoteKeys.CANONICAL.takeIf { request.key == NoteKeys.PROVISIONAL }
        val key = canonical ?: request.key
        val etag = "etag-${pushes.size}"
        return when (val mine = request.mine) {
            is MutationPresence.Present -> {
                values[key] = mine.value
                MutationPresentAck(mine.value, etag, canonical)
            }
            MutationPresence.Absent -> {
                values -= key
                MutationAbsentAck(etag)
            }
        }
    }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(request.retiredThroughSequence)
}

/** A row table and Store's three SQLDelight adapters on one [driver]. */
internal class NoteDatabase(
    driver: SqlDriver,
) : TransacterImpl(driver) {
    init {
        driver.execute(
            null,
            "CREATE TABLE IF NOT EXISTS note(id TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)",
            0,
            null,
        ).value
    }

    fun value(key: NoteKey): String? = select(key.canonicalId()).executeAsOneOrNull()

    fun openStore(
        server: NoteServer,
        mutators: NoteMutators,
    ): MutationStore<NoteKey, String> =
        mutationStore(
            registry = mutators.registry,
            server = server,
            keyResolver = { identity -> NoteKey(identity.canonicalId) },
            valueCodecVersion = 1,
            valueCodec = NoteCodec,
        ) {
            fetcher { key -> server.fetch(key) }
            persistence(
                SqlDelightSourceOfTruth(
                    driver = driver,
                    transacter = this@NoteDatabase,
                    readQuery = { key: NoteKey -> select(key.canonicalId()) },
                    writeRow = { key, value -> upsert(key.canonicalId(), value) },
                    deleteRow = { key -> delete(key.canonicalId()) },
                    deleteNamespaceRows = { deleteAll() },
                    deleteAllRows = { deleteAll() },
                ),
            )
            bookkeeper(SqlDelightBookkeeper(driver, this@NoteDatabase))
            journalStorage(SqlDelightMutationJournalStorage(driver, this@NoteDatabase))
            conflicts {
                merge { _, mine, _ -> MutationConflictResolution.Retry(mine) }
            }
        }

    private fun select(id: String): Query<String> =
        object : Query<String>({ cursor -> cursor.getString(0)!! }) {
            override fun <R> execute(mapper: (SqlCursor) -> QueryResult<R>): QueryResult<R> =
                driver.executeQuery(null, "SELECT value FROM note WHERE id = ?", mapper, 1) {
                    bindString(0, id)
                }

            override fun addListener(listener: Listener) {
                driver.addListener("note", listener = listener)
            }

            override fun removeListener(listener: Listener) {
                driver.removeListener("note", listener = listener)
            }
        }

    private fun upsert(
        id: String,
        value: String,
    ) {
        driver.execute(null, "INSERT OR REPLACE INTO note(id, value) VALUES (?, ?)", 2) {
            bindString(0, id)
            bindString(1, value)
        }.value
        notifyQueries(1) { emit -> emit("note") }
    }

    private fun delete(id: String) {
        driver.execute(null, "DELETE FROM note WHERE id = ?", 1) { bindString(0, id) }.value
        notifyQueries(2) { emit -> emit("note") }
    }

    private fun deleteAll() {
        driver.execute(null, "DELETE FROM note", 0, null).value
        notifyQueries(3) { emit -> emit("note") }
    }
}
