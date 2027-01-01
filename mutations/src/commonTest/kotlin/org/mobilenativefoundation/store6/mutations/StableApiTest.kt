@file:OptIn(org.mobilenativefoundation.store6.core.DelicateStoreApi::class)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Origin
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.core.seam.TransactionalSourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An app that uses the stable API of core and mutations, with its own implementation of each core type
 * that the builder takes.
 *
 * This file must not opt in to `ExperimentalStoreApi`. It fails to compile if one of these types or
 * functions needs that opt in.
 */
class StableApiTest {
    @Test
    fun app_sendsAWriteAndMergesAConflictWithoutTheExperimentalOptIn() =
        runTest {
            val server = NotesServer()
            val telemetry = CountingTelemetry()
            lateinit var rename: MutatorRef<NoteKey, String, String>
            val registry =
                mutatorRegistry<NoteKey, String> {
                    rename =
                        upsert(
                            id = "rename",
                            version = 1,
                            codec = TextCodec,
                            stales = { _, _ -> StaleSet(keys = emptySet(), namespaces = emptySet()) },
                        ) { _, title -> MutationPresence.Present(title) }
                }
            val notes =
                mutationStore(
                    registry = registry,
                    server = server,
                    keyResolver = MutationKeyResolver { identity -> NoteKey(identity.canonicalId) },
                    valueCodecVersion = 1,
                    valueCodec = TextCodec,
                ) {
                    fetcher(server)
                    persistence(MapSourceOfTruth())
                    bookkeeper(MapBookkeeper())
                    journalStorage(InMemoryMutationJournalStorage())
                    freshnessValidator(FetchWhenEmpty)
                    telemetry(telemetry)
                    wallClock(FixedClock)
                    conflicts {
                        merge { _, mine, _ -> MutationConflictResolution.Retry(mine) }
                    }
                }
            val key = NoteKey("1")
            assertEquals("old", notes.get(key))

            notes.mutate(key, rename, "new")
            val optimistic =
                notes
                    .stream(key)
                    .filterIsInstance<StoreResult.Data<String>>()
                    .first { data -> data.origin == Origin.OVERLAY }
            assertEquals("new", optimistic.value)
            assertEquals(MutationPendingState.PENDING, notes.pendingWrites().single().state)

            repeat(2) { notes.drain(key) }

            assertEquals(2, server.pushes)
            assertEquals("new", notes.get(key, Freshness.LocalOnly))
            assertEquals(emptyList(), notes.deadLetters())
            assertTrue(telemetry.fetches > 0)
            notes.close()
        }
}

private class NoteKey(
    private val id: String,
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("notes")

    override fun canonicalId(): String = id
}

private object TextCodec : MutationCodec<String> {
    override fun encode(value: String): ByteArray = value.encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): String = bytes.decodeToString()
}

private class NotesServer :
    MutationServer<NoteKey, String>,
    Fetcher<NoteKey, String> {
    var pushes = 0
    private var title = "old"

    override suspend fun fetch(
        key: NoteKey,
        etag: String?,
    ): FetcherResult<String> = FetcherResult.Success(title, etag = null)

    override suspend fun push(request: MutationPush<NoteKey, String>): MutationAck<NoteKey, String> {
        pushes += 1
        if (pushes == 1) throw MutationConflictException("The note changed.")
        title = (request.mine as MutationPresence.Present).value
        return MutationPresentAck(authoritative = title, etag = null, canonicalKey = null)
    }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(request.retiredThroughSequence)
}

private object FetchWhenEmpty : FreshnessValidator {
    override fun plan(context: FreshnessContext): FetchPlan =
        if (context.hasResidentValue && context.freshness != Freshness.MustBeFresh) {
            FetchPlan.Skip
        } else {
            FetchPlan.Fetch(servesResidentWhileFetching = false)
        }
}

private object FixedClock : WallClock {
    override fun nowEpochMillis(): Long = 1_000L
}

private class CountingTelemetry : StoreTelemetry {
    var fetches = 0

    override fun onFetchStarted(key: StoreKey) {
        fetches += 1
    }
}

private class MapSourceOfTruth : TransactionalSourceOfTruth<NoteKey, String> {
    private val rows = MutableStateFlow(emptyMap<String, String>())

    override fun reader(key: NoteKey): Flow<String?> = rows.map { it[key.canonicalId()] }

    override suspend fun write(
        key: NoteKey,
        value: String,
    ) {
        rows.update { it + (key.canonicalId() to value) }
    }

    override suspend fun delete(key: NoteKey) {
        rows.update { it - key.canonicalId() }
    }

    override suspend fun deleteNamespace(namespace: StoreNamespace) = deleteAll()

    override suspend fun deleteAll() {
        rows.value = emptyMap()
    }

    override suspend fun <R> withTransaction(block: suspend () -> R): R {
        val before = rows.value
        return try {
            block()
        } catch (failure: Throwable) {
            rows.value = before
            throw failure
        }
    }
}

private class MapBookkeeper : Bookkeeper {
    private val successes = mutableMapOf<String, StoreMeta>()

    override suspend fun recordSuccess(
        key: StoreKey,
        meta: StoreMeta,
    ) {
        successes[key.canonicalId()] = meta
    }

    override suspend fun recordFailure(
        key: StoreKey,
        atEpochMillis: Long,
    ) = Unit

    override suspend fun status(key: StoreKey): KeyStatus? =
        successes[key.canonicalId()]?.let { meta ->
            KeyStatus(
                meta = meta,
                lastSuccessSequence = null,
                lastFailureAtEpochMillis = null,
                consecutiveFailures = 0,
                durablyStale = false,
            )
        }

    override suspend fun forget(key: StoreKey) {
        successes.remove(key.canonicalId())
    }

    override suspend fun markStale(key: StoreKey) = Unit

    override suspend fun advanceStaleWatermark(namespace: StoreNamespace) = Unit

    override suspend fun advanceGlobalStaleWatermark() = Unit

    override suspend fun forgetNamespace(namespace: StoreNamespace) = successes.clear()

    override suspend fun forgetAll() = successes.clear()
}
