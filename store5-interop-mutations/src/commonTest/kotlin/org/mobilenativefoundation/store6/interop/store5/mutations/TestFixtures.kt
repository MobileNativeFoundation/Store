@file:OptIn(
    org.mobilenativefoundation.store.core5.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.interop.store5.mutations

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.mobilenativefoundation.store.store5.Bookkeeper
import org.mobilenativefoundation.store.store5.Converter
import org.mobilenativefoundation.store.store5.Fetcher
import org.mobilenativefoundation.store.store5.MutableStore
import org.mobilenativefoundation.store.store5.MutableStoreBuilder
import org.mobilenativefoundation.store.store5.SourceOfTruth
import org.mobilenativefoundation.store.store5.Updater
import org.mobilenativefoundation.store.store5.UpdaterResult
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.interop.store5.asStore6Fetcher
import org.mobilenativefoundation.store6.interop.store5.asStore6SourceOfTruth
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
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry

internal val USERS = StoreNamespace("users")

internal data class UserKey(
    val id: Int,
) : StoreKey {
    override val namespace: StoreNamespace = USERS

    override fun canonicalId(): String = id.toString()
}

private object StringCodec : MutationCodec<String> {
    override fun encode(value: String): ByteArray = value.encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): String = bytes.decodeToString()
}

/** A server and a database table in memory. One instance belongs to one store. */
internal class Backend {
    val rows = MutableStateFlow(emptyMap<Int, String>())
    val server = mutableMapOf<Int, String>()

    /** Every value that arrived at the server, as `id=value`. */
    val posts = mutableListOf<String>()

    var latencyMillis = 10L
    var retireMillis = 0L

    /** The server answers when this completes. */
    var gate: CompletableDeferred<Unit>? = null

    /** The failure of a write with this id, or `null` if the server accepts it. */
    var failure: suspend (Int) -> Throwable? = { null }
    var answer: (String) -> MutationAck<UserKey, String> = { MutationPresentAck(it, null, null) }

    var beforeSave: () -> Unit = {}

    private lateinit var replaceRef: MutatorRef<UserKey, String, String>
    val replace: MutatorRef<UserKey, String, String> get() = replaceRef

    val registry =
        mutatorRegistry<UserKey, String> {
            replaceRef =
                upsert("replace", 1, StringCodec, { _, _ -> StaleSet(emptySet(), emptySet()) }) { _, value ->
                    MutationPresence.Present(value)
                }
        }

    val fetcher: Fetcher<Int, String> =
        Fetcher.of { id: Int ->
            delay(10)
            server[id] ?: throw NoSuchElementException("no user $id")
        }

    val table: SourceOfTruth<Int, String, String> =
        SourceOfTruth.of(
            reader = { id: Int -> rows.map { it[id] }.distinctUntilChanged() },
            writer = { id: Int, name: String ->
                beforeSave()
                rows.update { it + (id to name) }
            },
            delete = { id: Int -> rows.update { it - id } },
            deleteAll = { rows.value = emptyMap() },
        )

    /** Throws the failure of this write, or saves the value on the server. */
    suspend fun post(
        id: Int,
        value: String,
    ) {
        if (latencyMillis > 0) delay(latencyMillis)
        gate?.await()
        posts += "$id=$value"
        failure(id)?.let { throw it }
        server[id] = value
    }
}

private class ServerVersion(
    override val writtenAtEpochMillis: Long,
    override val etag: String,
) : StoreMeta

/** Conflicts with the same [version] are the same answer again. */
internal fun conflict(version: Long = 0): Throwable =
    StoreResults.exception(StoreResults.conflict(ServerVersion(version, "v$version"), "changed on the server"))

internal fun mutations(
    scope: TestScope,
    backend: Backend,
    merge: ((mine: String, theirs: String) -> String)? = null,
): MutationStore<UserKey, String> {
    val server =
        object : MutationServer<UserKey, String> {
            override suspend fun push(request: MutationPush<UserKey, String>): MutationAck<UserKey, String> {
                val value = (request.mine as MutationPresence.Present).value
                backend.post(request.key.id, value)
                return backend.answer(value)
            }

            override suspend fun retire(request: MutationRetirement): MutationRetirementAck {
                if (backend.retireMillis > 0) delay(backend.retireMillis)
                return MutationRetirementAck(request.retiredThroughSequence)
            }
        }
    return mutationStore(
        registry = backend.registry,
        server = server,
        keyResolver = { UserKey(it.canonicalId.toInt()) },
        valueCodecVersion = 1,
        valueCodec = StringCodec,
    ) {
        fetcher(backend.fetcher.asStore6Fetcher(UserKey::id) { it })
        persistence(backend.table.asStore6SourceOfTruth(USERS, UserKey::id) { it })
        dispatcher(StandardTestDispatcher(scope.testScheduler))
        parentScope(scope.backgroundScope)
        if (merge != null) {
            conflicts {
                merge { _, mine, theirs ->
                    val value =
                        merge(
                            (mine as MutationPresence.Present).value,
                            (theirs as MutationPresence.Present).value,
                        )
                    MutationConflictResolution.Retry(MutationPresence.Present(value))
                }
            }
        }
    }
}

internal fun view(
    scope: TestScope,
    backend: Backend,
    merge: ((mine: String, theirs: String) -> String)? = null,
): MutableStore<Int, String> = mutations(scope, backend, merge).asStore5MutableStore(backend.replace, ::UserKey)

internal fun store5(
    scope: TestScope,
    backend: Backend,
): MutableStore<Int, String> {
    val failed = mutableMapOf<Int, Long>()
    return MutableStoreBuilder
        .from(
            fetcher = backend.fetcher,
            sourceOfTruth = backend.table,
            converter =
                Converter
                    .Builder<String, String, String>()
                    .fromOutputToLocal { it }
                    .fromNetworkToLocal { it }
                    .build(),
        ).scope(scope.backgroundScope)
        .build(
            updater =
                Updater.by<Int, String, String>(
                    post = { id, value ->
                        try {
                            backend.post(id, value)
                            UpdaterResult.Success.Typed(value)
                        } catch (failure: IllegalArgumentException) {
                            UpdaterResult.Error.Exception(failure)
                        }
                    },
                ),
            bookkeeper =
                Bookkeeper.by(
                    getLastFailedSync = { failed[it] },
                    setLastFailedSync = { id, time ->
                        failed[id] = time
                        true
                    },
                    clear = {
                        failed.remove(it)
                        true
                    },
                    clearAll = {
                        failed.clear()
                        true
                    },
                ),
        )
}
