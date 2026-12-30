@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.InternalStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreBuilder
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.core.seam.TransactionParticipant
import org.mobilenativefoundation.store6.core.seam.TransactionalSourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction

/**
 * Configuration receiver for the [mutationStore] creation DSL.
 *
 * Mirrors the optional core [StoreBuilder] doors a mutation store may configure and deliberately
 * exposes no `overlay` door: the mutation engine's overlay is a mutation store's sole projection
 * layer and is installed by the factory. The required mutation inputs — registry, server, key
 * resolver, and value codec/version — are [mutationStore] factory parameters, never builder
 * doors.
 *
 * The builder retains the exact selected-or-default [SourceOfTruth] and [Bookkeeper] so the
 * factory forwards the same instances to both the delegated core Store and the mutation engine.
 * When either seam is left unset, a mutations-owned contract-certified default is created for it
 * and that same instance is passed to both sides; core's inaccessible internal defaults are never
 * silently substituted.
 */
@ExperimentalStoreApi
public class MutationStoreBuilder<K : StoreKey, V : Any> internal constructor() {
    private var installFetcher: InstallFetcher<K, V>? = null
    private var sot: SourceOfTruth<K, V>? = null
    private var bookkeeper: Bookkeeper? = null
    private var telemetry: StoreTelemetry? = null
    private var wallClock: WallClock? = null
    private var validator: FreshnessValidator? = null
    private var maxIdleKeys: Int? = null
    private var conflicts: MutationConflictRegistration<K, V>? = null
    private var journalStorage: MutationJournalStorage? = null
    private var clientId: String? = null
    private var requiresAtomicAcknowledgement = false
    private var dispatcher: CoroutineDispatcher? = null
    private var parentScope: CoroutineScope? = null
    private var snapshot: MutationStoreConfiguration<K, V>? = null

    /**
     * Configures the suspending function used to retrieve a value for a key.
     *
     * Success-or-throw sugar forwarded to the core builder's identical door. The last registration
     * wins across this function, [fetcherOfResult], and the regular-interface [fetcher] overload.
     *
     * @param fetch the function that retrieves and returns a value for the supplied key
     */
    @ExperimentalStoreApi
    public fun fetcher(fetch: suspend (K) -> V) {
        installFetcher = { builder, onFetchStarted ->
            builder.fetcher { key ->
                onFetchStarted(key)
                fetch(key)
            }
        }
    }

    /**
     * Configures a fetcher that returns the full [FetcherResult] vocabulary.
     *
     * Forwarded to the core builder's identical door. The last registration wins across all three
     * fetcher install points.
     *
     * @param fetch the function that returns a rich result for the supplied key
     */
    @ExperimentalStoreApi
    public fun fetcherOfResult(fetch: suspend (K) -> FetcherResult<V>) {
        installFetcher = { builder, onFetchStarted ->
            builder.fetcherOfResult { key ->
                onFetchStarted(key)
                fetch(key)
            }
        }
    }

    /**
     * Installs a regular-interface [Fetcher] that can receive conditional-request ETags.
     *
     * Forwarded to the core builder's identical door. The last registration wins across all three
     * fetcher install points.
     *
     * @param fetcher the fetch source installed for this store
     */
    @ExperimentalStoreApi
    public fun fetcher(fetcher: Fetcher<K, V>) {
        installFetcher = { builder, onFetchStarted ->
            builder.fetcher(
                @OptIn(DelicateStoreApi::class)
                object : Fetcher<K, V> {
                    override suspend fun fetch(
                        key: K,
                        etag: String?,
                    ): FetcherResult<V> {
                        onFetchStarted(key)
                        return fetcher.fetch(key, etag)
                    }
                },
            )
        }
    }

    /**
     * Selects the persistence seam for this mutation store.
     *
     * The exact instance is retained and forwarded to both the delegated core Store and the
     * mutation engine; leaving this unset installs one mutations-owned in-memory default on both
     * sides. Custom implementations should be validated with the source-of-truth contract kit.
     *
     * @param sot the source of truth used by the store and retained for the mutation engine
     */
    @ExperimentalStoreApi
    public fun persistence(sot: SourceOfTruth<K, V>) {
        this.sot = sot
    }

    /**
     * Installs the durable freshness bookkeeping implementation used by this mutation store.
     *
     * The exact instance is retained and forwarded to both the delegated core Store and the
     * mutation engine, so mutation metadata capture reads the same authority the Store updates.
     * Leaving this unset installs one mutations-owned in-memory default on both sides.
     *
     * @param bookkeeper the bookkeeper used by the store and retained for the mutation engine
     */
    @ExperimentalStoreApi
    public fun bookkeeper(bookkeeper: Bookkeeper) {
        this.bookkeeper = bookkeeper
    }

    /** Installs a non-blocking lifecycle observer; leaving it unset preserves the null fast path. */
    @ExperimentalStoreApi
    public fun telemetry(telemetry: StoreTelemetry) {
        this.telemetry = telemetry
    }

    /** Installs the wall clock used for age and freshness-bound calculations. */
    @ExperimentalStoreApi
    public fun wallClock(wallClock: WallClock) {
        this.wallClock = wallClock
    }

    /** Installs the policy planner used to select a fetch plan for each coherent read snapshot. */
    @ExperimentalStoreApi
    public fun freshnessValidator(validator: FreshnessValidator) {
        this.validator = validator
    }

    /**
     * Bounds quiescent per-key engine residency, forwarded to the core builder's identical door.
     *
     * @param count the maximum number of quiescent engines retained; must be >= 0. Default 128.
     */
    @ExperimentalStoreApi
    public fun maxIdleKeys(count: Int) {
        require(count >= 0) { "maxIdleKeys must be >= 0, was $count." }
        maxIdleKeys = count
    }

    /**
     * Sets the dispatcher that runs this store's fetches and other background work.
     *
     * The dispatcher also runs the shared source of truth reader and the projection of pending
     * writes onto [MutationStore.stream]. Work that a call does itself stays in the caller's
     * coroutine context. That includes the [MutationServer], [MutationKeyResolver], and
     * [MutationJournalStorage] calls that `mutate` and `drain` make. The last call wins.
     *
     * Don't block a thread that [dispatcher] needs while waiting for the store. For example, if you
     * block the only thread of [dispatcher] until `store.mutate(...)` or `store.drain()` returns, the
     * call can deadlock. Each can wait for a projection that runs on [dispatcher], and `drain` can
     * also wait for a fetch.
     *
     * In a test, pass a dispatcher that shares the test's scheduler to run fetches in virtual time.
     * Value ages and retry backoff still come from the wall clock. To control them, call [wallClock].
     *
     * @param dispatcher the dispatcher for background work. Default [Dispatchers.Default].
     */
    @ExperimentalStoreApi
    public fun dispatcher(dispatcher: CoroutineDispatcher) {
        this.dispatcher = dispatcher
    }

    /**
     * Ties this store's lifetime to [scope].
     *
     * Cancelling [scope] closes the store, with the same effect as [MutationStore.close]. The store
     * also releases its [journalStorage], so another store can use that journal. Queued writes stay
     * in the journal. Closing the store, or a failure inside it, does not cancel [scope]. A store
     * built with a cancelled scope is already closed.
     *
     * A `drain` call runs in its caller's coroutine, so cancelling [scope] does not cancel a
     * [MutationServer.push] that is in flight. To cancel the push too, cancel that coroutine.
     *
     * The store adds children to the scope's [kotlinx.coroutines.Job], so that job does not complete
     * until the store closes. Don't pass the receiver of a `coroutineScope` or `runTest` block unless
     * you close the store inside the block.
     *
     * Background work inherits the scope's coroutine context except its dispatcher, so a scope that
     * runs on the main thread does not move fetches there. Call [dispatcher] to change the
     * dispatcher. The last call wins. Without this call, the store has no parent and stays open until
     * [MutationStore.close].
     *
     * In a test, pass `backgroundScope`, which `runTest` cancels when the test ends. For virtual time,
     * also call [dispatcher] with a dispatcher that shares the test's scheduler. Fetches then count as
     * background work, so `advanceUntilIdle` does not wait for them. Await the result or call
     * `advanceTimeBy` instead.
     *
     * @param scope the scope whose cancellation closes the store
     */
    @ExperimentalStoreApi
    public fun parentScope(scope: CoroutineScope) {
        this.parentScope = scope
    }

    /**
     * Registers the conflict policy for this mutation store.
     *
     * Without a registered merge, server-wins is the non-removable terminal. The last
     * registration of this door wins, mirroring every other builder door; within one
     * [MutationConflictBuilder] block each policy registers at most once.
     *
     * @param configure conflict policy registration applied before the store is created
     */
    @ExperimentalStoreApi
    public fun conflicts(configure: MutationConflictBuilder<K, V>.() -> Unit) {
        conflicts = MutationConflictBuilder<K, V>().apply(configure).build()
    }

    /**
     * Selects the durable mutation-journal storage for this store.
     *
     * The exact instance is retained by the mutation engine. Leaving this door unset creates one
     * mutations-owned [InMemoryMutationJournalStorage], so the journal stays in memory.
     * Reopening a store over the same durable instance enables restart hydration.
     *
     * A journal serves one open store for each client ID. While a store is open, a second store in
     * the process that uses the same journal and client ID fails on its first read or write with
     * [IllegalStateException]. Two stores that both leave [clientId] unset have the same client
     * ID, because the second adopts the ID of the first. Give each store its own journal.
     *
     * Stores with different client IDs can share a journal only if they never use the same key,
     * even after one of them closes. Two keys are the same when they have the same namespace and
     * canonical ID. This includes the keys that the server redirects writes to. The journal keeps
     * one record of deleted and redirected keys for all of its stores, so a write to a shared key
     * can go to the other store's target key or block every later write in its namespace.
     *
     * To replace a store, close it before you use the new one. The new store needs the same
     * mutators and an equivalent key resolver, because a drain moves a write to dead letters when
     * the store can't resolve its key or doesn't have its mutator.
     *
     * Two storage objects over one database are not recognized as one journal when both stores set
     * the same [clientId], or when the journal has the ID `client-0` from an early snapshot. Pass
     * one storage object to both stores to detect that.
     *
     * @param storage the journal storage instance owned by this mutation store
     */
    @ExperimentalStoreApi
    public fun journalStorage(storage: MutationJournalStorage) {
        journalStorage = storage
    }

    /**
     * Fixes this store's mutation client ID: the installation identity sent as
     * [MutationPush.clientId] and [MutationRetirement.clientId] and used as the prefix of every
     * idempotency key.
     *
     * Leave this unset to let the journal own the identity. An unset store adopts the single
     * client row already in its journal storage. Over storage with no client row it generates a
     * random UUID and writes its client row on first use, in the same transaction, so every later
     * store opened over that storage adopts it. Only one of those stores can be open at a time, as
     * [journalStorage] describes. A journal that holds rows for more than one client
     * ID requires this door; without it, the store's first read or write fails.
     *
     * The ID must be unique per installation: a server that honors the idempotency contract
     * treats two installations that share an ID as one client. Changing the ID over storage that
     * still holds pending mutations for the previous ID leaves those mutations undrained.
     *
     * @param clientId 1 to 128 characters, none of them `:`, whitespace, or a control character
     * @throws IllegalArgumentException if [clientId] violates those bounds
     */
    @ExperimentalStoreApi
    public fun clientId(clientId: String) {
        requireValidMutationClientId(clientId)
        this.clientId = clientId
    }

    /**
     * Makes [mutationStore] fail unless acknowledgements can use one transaction.
     *
     * After the server accepts a write, the store saves the accepted value, its metadata, and the
     * journal's progress. In one transaction, a crash saves all three or none of them. In separate
     * steps, a crash between them makes the next drain save the accepted value again, which can
     * replace a newer value.
     *
     * The store uses one transaction when [persistence], [bookkeeper], and [journalStorage] are the
     * SQLDelight adapters and all three were constructed with the same `SqlDriver` object. With any
     * other configuration, it uses separate steps and doesn't report it. Call this function to get
     * an [IllegalArgumentException] from [mutationStore] instead.
     */
    @ExperimentalStoreApi
    public fun requireAtomicAcknowledgement() {
        requiresAtomicAcknowledgement = true
    }

    /**
     * Materializes the retained configuration exactly once.
     *
     * The first call creates the mutations-owned defaults for any unset seam; every later call
     * returns the same snapshot, so the factory and any verification path observe identical
     * retained instances.
     */
    internal fun snapshot(): MutationStoreConfiguration<K, V> {
        snapshot?.let { return it }
        val installFetcher = requireNotNull(installFetcher) {
            "mutationStore<K, V> { } requires a fetcher { }, fetcherOfResult { }, or " +
                "fetcher(Fetcher) door."
        }
        return MutationStoreConfiguration(
            installFetcher = installFetcher,
            sourceOfTruth = sot ?: MutationSourceOfTruth<K, V>(),
            bookkeeper = bookkeeper ?: MutationBookkeeper(),
            telemetry = telemetry,
            wallClock = wallClock,
            freshnessValidator = validator,
            maxIdleKeys = maxIdleKeys,
            conflicts = conflicts,
            journalStorage = journalStorage ?: InMemoryMutationJournalStorage(),
            journalLease =
                journalStorage?.let { selected ->
                    MutationJournalLease(delegate = selected, adoptsClientId = clientId == null)
                },
            clientId = clientId,
            dispatcher = dispatcher,
            parentScope = parentScope,
        ).also { configuration ->
            require(!requiresAtomicAcknowledgement || configuration.acknowledgementJournal != null) {
                "requireAtomicAcknowledgement() needs persistence, bookkeeper, and journalStorage " +
                    "adapters that share one transaction. Pass SqlDelightSourceOfTruth, " +
                    "SqlDelightBookkeeper, and SqlDelightMutationJournalStorage, and construct all " +
                    "three with the same SqlDriver object."
            }
            snapshot = configuration
        }
    }
}

/**
 * Registers the conflict policy surface.
 *
 * Registration is validated as it happens: each policy registers at most once per block. There is
 * deliberately no terminal setter: server-wins is always present.
 */
@ExperimentalStoreApi
public class MutationConflictBuilder<K : StoreKey, V : Any> internal constructor() {
    private var precondition: ((MutationPreconditionCandidate<K, V>) -> StoreMeta?)? = null
    private var merge: (
        (
            base: MutationPresence<V>,
            mine: MutationPresence<V>,
            theirs: MutationPresence<V>,
        ) -> MutationConflictResolution<V>
    )? = null

    /**
     * Registers the pure precondition metadata selector.
     *
     * The selector receives only the library-owned [MutationPreconditionCandidate]; it never
     * receives or mutates a final push. Returning null deliberately selects an existence/value
     * precondition without metadata — it never removes the base precondition. Without a selector,
     * Store6 selects the candidate's captured metadata. The selector runs once per newly prepared
     * semantic generation, never on a transport retry.
     *
     * @param select the pure selector applied to each prepared generation's candidate
     */
    @ExperimentalStoreApi
    public fun precondition(select: (MutationPreconditionCandidate<K, V>) -> StoreMeta?) {
        require(this.precondition == null) {
            "conflicts { } already registered a precondition selector."
        }
        this.precondition = select
    }

    /**
     * Registers the pure merge policy consulted on a server-signaled conflict.
     *
     * The merge returns [MutationConflictResolution.Retry] or
     * [MutationConflictResolution.ServerWins] explicitly. When no merge is installed, server-wins
     * is the non-removable terminal.
     *
     * Retrying is bounded: on the third consecutive conflict receipt carrying identical server
     * metadata, the intent parks with a normalized `CONFLICT` failure instead of preparing
     * another generation. A merge that throws parks the intent as well. If the value codec can't
     * encode the recaptured authoritative value and decode the result, the intent parks with a
     * `CODEC` failure, and the merge isn't called. If the value codec can't encode and decode the
     * value of a [MutationConflictResolution.Retry], the intent stays in
     * [MutationPendingState.REFRESHING], and a later pass runs the merge again.
     *
     * @param merge the pure policy applied to the captured base, this client's value, and the
     * recaptured authoritative value
     */
    @ExperimentalStoreApi
    public fun merge(
        merge: (
            base: MutationPresence<V>,
            mine: MutationPresence<V>,
            theirs: MutationPresence<V>,
        ) -> MutationConflictResolution<V>,
    ) {
        require(this.merge == null) {
            "conflicts { } already registered a merge policy."
        }
        this.merge = merge
    }

    internal fun build(): MutationConflictRegistration<K, V> =
        MutationConflictRegistration(
            precondition = precondition,
            merge = merge,
        )
}

/** Writes to the journal inside the transaction that saves an acknowledged value. */
internal fun interface AcknowledgementJournal {
    fun join(write: (MutationJournalTransaction) -> Unit)
}

/** The validated conflict policy retained for the engine's conflict pipeline. */
internal class MutationConflictRegistration<K : StoreKey, V : Any>(
    internal val precondition: ((MutationPreconditionCandidate<K, V>) -> StoreMeta?)?,
    internal val merge: (
        (
            base: MutationPresence<V>,
            mine: MutationPresence<V>,
            theirs: MutationPresence<V>,
        ) -> MutationConflictResolution<V>
    )?,
)

/** Installs the app's fetcher so that each fetch first calls the given function. */
private typealias InstallFetcher<K, V> = (StoreBuilder<K, V>, onFetchStarted: suspend (K) -> Unit) -> Unit

/**
 * One immutable snapshot of a [MutationStoreBuilder]'s retained configuration.
 *
 * [sourceOfTruth] and [bookkeeper] are the exact selected-or-default instances forwarded to both
 * the delegated core Store and the mutation engine. [applyCoreConfiguration] replays every
 * configured core door onto the factory's core builder; unset optional doors are not replayed, so
 * core keeps its own defaults for them, while persistence and bookkeeping always install the
 * retained instances. [wallClock] is additionally read by the factory so the engine's enqueue
 * and failure stamps share the configured clock; when unset, core keeps its internal default and
 * the engine uses the mutations-owned system clock.
 */
internal class MutationStoreConfiguration<K : StoreKey, V : Any>(
    private val installFetcher: InstallFetcher<K, V>,
    internal val sourceOfTruth: SourceOfTruth<K, V>,
    internal val bookkeeper: Bookkeeper,
    private val telemetry: StoreTelemetry?,
    internal val wallClock: WallClock?,
    private val freshnessValidator: FreshnessValidator?,
    private val maxIdleKeys: Int?,
    internal val conflicts: MutationConflictRegistration<K, V>?,
    internal val journalStorage: MutationJournalStorage,
    /** Null when the builder created [journalStorage], which no other store can reach. */
    internal val journalLease: MutationJournalLease?,
    internal val clientId: String?,
    private val dispatcher: CoroutineDispatcher?,
    internal val parentScope: CoroutineScope?,
) {
    /**
     * The journal, when an acknowledged value, its metadata, and the journal's progress can commit
     * in one transaction. Null when the three adapters don't share one.
     */
    internal val acknowledgementJournal: AcknowledgementJournal? =
        journalLease?.transactional?.takeIf { journal ->
            sourceOfTruth is TransactionalSourceOfTruth<*, *> &&
                sourceOfTruth is TransactionParticipant &&
                bookkeeper is TransactionParticipant &&
                sourceOfTruth.transactionOwner === journal.transactionOwner &&
                bookkeeper.transactionOwner === journal.transactionOwner
        }?.let { journal -> AcknowledgementJournal { write -> journal.joinTransaction(write) } }

    /** [onFetchStarted] runs in each fetch, before the app's fetcher reads the server. */
    internal fun applyCoreConfiguration(
        builder: StoreBuilder<K, V>,
        onFetchStarted: suspend (K) -> Unit,
    ) {
        installFetcher(builder, onFetchStarted)
        builder.persistence(sourceOfTruth)
        builder.bookkeeper(bookkeeper)
        telemetry?.let(builder::telemetry)
        wallClock?.let(builder::wallClock)
        freshnessValidator?.let(builder::freshnessValidator)
        maxIdleKeys?.let(builder::maxIdleKeys)
        dispatcher?.let(builder::dispatcher)
        parentScope?.let(builder::parentScope)
    }
}
