@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.crashtest

import app.cash.sqldelight.db.SqlDriver
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry
import org.mobilenativefoundation.store6.mutations.sqldelight.SqlDelightMutationJournalStorage
import org.mobilenativefoundation.store6.sqldelight.SqlDelightBookkeeper
import org.mobilenativefoundation.store6.sqldelight.SqlDelightSourceOfTruth

/**
 * An app that queues and sends writes until its process is killed. A test starts it again and again
 * on the same files, and then calls [finish] to check that no write was lost or applied twice.
 *
 * The server is part of the process, so [serverDriver] opens a file of its own.
 */
class CrashTestApp(
    private val driver: SqlDriver,
    serverDriver: SqlDriver,
) {
    private val database = AppDatabase(driver)
    private val server = PersistentServer(serverDriver)
    private lateinit var addOne: MutatorRef<ItemKey, Int, Unit>
    private val store = openStore()

    /**
     * Calls [onSending] after between 1 and 10 writes reached the server, so that a slow device also
     * makes progress before the test kills it. Returns only if the app fails, which [finish] reports.
     */
    suspend fun writeUntilKilled(onSending: () -> Unit) {
        try {
            withContext(Dispatchers.Default) {
                server.recordStart(waitingPhases = database.journalPhases().filter { it != "RETIRED" })
                val start = server.starts().size
                launch {
                    val enough = Random.nextInt(1, 11)
                    server.requestCount.first { it >= enough }
                    onSending()
                }
                launch {
                    while (true) {
                        store.drain(overrideBackoff = true)
                        delay(1)
                    }
                }
                while (true) {
                    if (store.pendingWrites().size < MAX_WAITING_WRITES) {
                        val key = ItemKey(if (Random.nextInt(4) == 0) "$PROVISIONAL$start" else "item-${Random.nextInt(4)}")
                        server.recordWrite(store.mutate(key, addOne, Unit))
                    }
                    delay(1)
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            failure.printStackTrace()
            withContext(NonCancellable) { server.recordFailure(failure) }
        }
    }

    /**
     * Sends the writes that still wait, and checks the server and the database after [starts] calls
     * of [writeUntilKilled]. Returns a summary, or throws if a check fails.
     */
    suspend fun finish(starts: Int): String =
        withContext(Dispatchers.Default) {
            withTimeout(2.minutes) {
                while (store.pendingWrites().isNotEmpty()) store.drain(overrideBackoff = true)
            }
            // Tells the server which writes are finished. Then the journal can delete them.
            store.drain()

            checkEmpty("Violations", server.violations())
            checkEmpty("Dead letters", store.deadLetters().map { "${it.mutationId}: ${it.failure.message}" })
            checkEmpty("Rows left in the journal", database.journalPhases())
            val written = server.writes()
            val applied = server.appliedWrites()
            checkEmpty("Lost writes", written - applied.toSet())
            // The process can end after the store saved a write and before the app recorded its ID.
            val unrecorded = applied - written.toSet()
            check(unrecorded.size <= starts) { "The app didn't make these writes: ${unrecorded.take(5)}" }
            val expected = server.items()
            check(database.items() == expected) { "The app has ${database.items()}, the server has $expected" }

            val waiting = server.starts()
            check(waiting.size == starts) { "The app started ${waiting.size} times, not $starts" }
            val restartsWithWrites = waiting.count { it.isNotEmpty() }
            check(restartsWithWrites > starts / 4) { "Only $restartsWithWrites of $starts starts found waiting writes" }
            check(written.size >= starts) { "Only ${written.size} writes in $starts starts" }
            val repeated = server.repeatedRequests()
            // With fewer starts, it can happen that no process ends while a request waits for its answer.
            check(repeated > 0 || starts < 50) { "The app never sent a write again" }
            val phases = waiting.flatMap { it.split(",") }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
            store.close()
            "Passed: $starts starts, $restartsWithWrites with waiting writes, ${written.size} writes, " +
                "$repeated sent again, phases $phases"
        }

    private fun checkEmpty(
        title: String,
        rows: List<String>,
    ) = check(rows.isEmpty()) { "$title: ${rows.size}, ${rows.take(5)}" }

    private fun openStore(): MutationStore<ItemKey, Int> =
        mutationStore(
            registry =
                mutatorRegistry {
                    addOne =
                        upsert(
                            id = "addOne",
                            version = 1,
                            codec = UnitCodec,
                            stales = { _, _ -> StaleSet(setOf(ItemKey("total")), emptySet()) },
                        ) { base, _ ->
                            MutationPresence.Present(((base as? MutationPresence.Present)?.value ?: 0) + 1)
                        }
                },
            server = server,
            keyResolver = { identity -> ItemKey(identity.canonicalId) },
            valueCodecVersion = 1,
            valueCodec = IntCodec,
        ) {
            fetcherOfResult { key -> server.fetch(key) }
            persistence(
                SqlDelightSourceOfTruth(
                    driver = driver,
                    transacter = database,
                    readQuery = { key -> database.item(key.canonicalId()) },
                    writeRow = { key, value -> database.saveItem(key.canonicalId(), value) },
                    deleteRow = { key -> database.deleteItem(key.canonicalId()) },
                    deleteNamespaceRows = { database.deleteItems() },
                    deleteAllRows = { database.deleteItems() },
                ),
            )
            bookkeeper(SqlDelightBookkeeper(driver, database))
            journalStorage(SqlDelightMutationJournalStorage(driver, database))
            requireAtomicAcknowledgement()
        }
}

private const val MAX_WAITING_WRITES = 20

internal data class ItemKey(
    private val id: String,
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("items")

    override fun canonicalId(): String = id
}

private object IntCodec : MutationCodec<Int> {
    override fun encode(value: Int): ByteArray = value.toString().encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): Int = bytes.decodeToString().toInt()
}

private object UnitCodec : MutationCodec<Unit> {
    override fun encode(value: Unit): ByteArray = ByteArray(0)

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ) = Unit
}
