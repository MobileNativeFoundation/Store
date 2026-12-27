@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.store
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyEvents
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.core.seam.runtime
import org.mobilenativefoundation.store6.mutations.storage.MutationEffectRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationKeyTombstoneRecord

/**
 * Narrows a [Store] to journaled mutation writes while preserving Store reads and maintenance,
 * and routes every key-taking operation through the canonical alias table.
 *
 * This facade deliberately withholds the raw engine write handle. Calling `runtime()` on it
 * returns `null`; `keyEvents` is re-published so advisory access survives that narrowing, and it
 * gains no `Rekeyed` variant. [close] marks the facade closed before closing its delegate, and
 * mutation operations then fail with Store's exact closed-store contract.
 *
 * Canonical routing: every key-taking method resolves the terminal identity of its key before
 * delegating — a key whose identity no active alias redirects IS terminal and is used as given,
 * without consulting the resolver. For an aliased identity the retained
 * [MutationKeyResolver] reconstructs the canonical `K` (exact-pair validated); the suspending
 * methods make ONE resolution attempt and throw a `StoreResults.conversionError`-backed
 * [StoreException] on failure, while [stream] emits the sanctioned conversion error and stays
 * live. Raw [Store] references and foreign graphs do not follow the alias guarantee.
 */
@ExperimentalStoreApi
public class MutationStore<K : StoreKey, V : Any> internal constructor(
    private val delegate: Store<K, V>,
    private val engine: MutationEngine<K, V>,

    /** The exact advisory event flow captured from the delegate runtime during construction. */
    @ExperimentalStoreApi
    public val keyEvents: Flow<KeyEvents>,

    /** Completes when the store closes. If it has a parent, cancelling the parent closes the store. */
    private val lifetime: CompletableJob = Job(),
) : Store<K, V> by delegate {
    private val closed = MutableStateFlow(false)

    init {
        lifetime.invokeOnCompletion { closeEverything() }
    }

    /**
     * Observes retrieval state and values for the terminal canonical identity of [key].
     *
     * Alias liveness contract: before resolving, the stream snapshots the mutation-owned
     * stateful revision for the terminal identity. On resolver null, throw, or identity mismatch
     * it emits exactly one `StoreResults.error(StoreResults.conversionError(message, cause),
     * servedStale = false)`, never delegates to the stale source key, never completes, and
     * suspends until a strictly newer revision for that identity — a later alias activation or a
     * non-stream facade resolution attempt — then retries; its own attempt never advances the
     * revision, and a new collection attempts resolution immediately. On success it collects the
     * terminal delegate stream and, after a later activation redirects the identity, re-resolves
     * and swaps to the new canonical delegate stream. If the delegate stream ends with an
     * exception, such as the cancellation of its fetch, the collector ends with it too, unless an
     * activation has redirected the identity. [close] ends every active collector with a
     * [CancellationException].
     */
    override fun stream(
        key: K,
        freshness: Freshness,
    ): Flow<StoreResult<V>> =
        flow {
            if (closed.value) throw IllegalStateException("Store is closed.")
            cancelOnClose { engine.ensureHydrated() }
            while (true) {
                if (closed.value) throw CancellationException("Store is closed.")
                // Snapshot the mutation-owned stateful signals BEFORE resolving so an
                // activation or facade attempt landing mid-resolution can never be lost.
                val signalSnapshot = facadeSignalSnapshot(key.identity())
                val terminal = signalSnapshot.terminalIdentity
                val aliasRevisions = signalSnapshot.aliasRevisions
                val resolutionPulses = signalSnapshot.resolutionPulses
                val aliasSnapshot = signalSnapshot.aliasRevisionBaseline
                val pulseSnapshot = signalSnapshot.resolutionPulseBaseline
                val resolution = cancelOnClose { engine.resolveTerminalKey(key) }
                if (resolution.identity != terminal) {
                    // An activation moved the terminal between the snapshot and the attempt;
                    // the snapshots guard the wrong identity, so re-attempt immediately.
                    continue
                }
                when (resolution) {
                    is TerminalKeyResolution.Failed -> {
                        emit(
                            StoreResults.error(
                                StoreResults.conversionError(
                                    resolution.message,
                                    resolution.cause,
                                ),
                                servedStale = false,
                            ),
                        )
                        val woke =
                            merge(
                                resolutionPulses
                                    .filter { revision -> revision > pulseSnapshot }
                                    .map { true },
                                closed.filter { it }.map { false },
                            ).first()
                        if (!woke) throw CancellationException("Store is closed.")
                    }
                    is TerminalKeyResolution.Resolved -> {
                        when (
                            awaitProjectionFence(
                                key = resolution.key,
                                requiredProjectionStamp =
                                    signalSnapshot.requiredProjectionStamp,
                                appliedProjectionStamps =
                                    signalSnapshot.targetAppliedProjectionStamps,
                                aliasRevisions = aliasRevisions,
                                aliasSnapshot = aliasSnapshot,
                            )
                        ) {
                            ProjectionFenceOutcome.Applied -> Unit
                            ProjectionFenceOutcome.Rerouted -> continue
                            ProjectionFenceOutcome.Closed ->
                                throw CancellationException("Store is closed.")
                        }
                        var completedNormally = false
                        var rerouted = false
                        val guarded =
                            merge(
                                // merge ignores a flow that ends with a cancellation, so the
                                // failure travels as an element. Closing the store or cancelling
                                // a fetch ends the delegate stream that way.
                                flow<FacadeStreamElement<V>> {
                                    delegate.stream(resolution.key, freshness).collect { result ->
                                        emit(FacadeStreamElement.Emission(result))
                                    }
                                    emit(FacadeStreamElement.Completed)
                                }.catch { failure -> emit(FacadeStreamElement.Failed(failure)) },
                                aliasRevisions
                                    .filter { revision -> revision > aliasSnapshot }
                                    .map<Long, FacadeStreamElement<V>> {
                                        FacadeStreamElement.Rerouted
                                    },
                            )
                        emitAll(
                            guarded.transformWhile { element ->
                                when (element) {
                                    is FacadeStreamElement.Emission ->
                                        // An alias activation retires the old identity's pending
                                        // write in the same step. The old delegate stream can
                                        // render that absence before the reroute arrives.
                                        if (engine.terminalIdentityOf(terminal) != terminal) {
                                            rerouted = true
                                            false
                                        } else {
                                            emit(element.result)
                                            true
                                        }
                                    FacadeStreamElement.Completed -> {
                                        completedNormally = true
                                        false
                                    }
                                    FacadeStreamElement.Rerouted -> {
                                        rerouted = true
                                        false
                                    }
                                    is FacadeStreamElement.Failed ->
                                        if (engine.terminalIdentityOf(terminal) != terminal) {
                                            rerouted = true
                                            false
                                        } else {
                                            throw closeAsCancellation(element.failure)
                                        }
                                }
                            },
                        )
                        if (completedNormally) return@flow
                        check(rerouted) {
                            "Alias-guarded stream stopped without completion or reroute."
                        }
                        // Rerouted: loop, re-resolve the strictly newer terminal, and swap to
                        // the canonical delegate stream.
                    }
                }
            }
        }

    /**
     * Returns the value for the terminal canonical identity of [key]; one resolution attempt,
     * throwing a `StoreResults.conversionError`-backed [StoreException] on failure. This read
     * is never projected by the overlay; overlays apply only to [stream].
     */
    override suspend fun get(
        key: K,
        freshness: Freshness,
    ): V {
        checkOpen()
        return delegate.get(engine.requireTerminalKey(key), freshness)
    }

    /**
     * Marks the terminal canonical identity of [key] stale; one resolution attempt, throwing a
     * `StoreResults.conversionError`-backed [StoreException] on failure.
     */
    override suspend fun invalidate(key: K) {
        checkOpen()
        delegate.invalidate(engine.requireTerminalKey(key))
    }

    /**
     * Destructively removes the value for the terminal canonical identity of [key]; one resolution
     * attempt, throwing a `StoreResults.conversionError`-backed [StoreException] on failure.
     */
    override suspend fun clear(key: K) {
        checkOpen()
        delegate.clear(engine.requireTerminalKey(key))
    }

    // invalidateNamespace, invalidateAll, clearNamespace, and clearAll need no key and delegate
    // directly through `Store by delegate`.

    /**
     * Appends one typed intent to the journal and signals optimistic reprojection.
     *
     * The terminal canonical identity is resolved BEFORE the append: the intent is journaled
     * at the effective identity so queued siblings merge by durable client sequence,
     * and a resolution failure throws the sanctioned `StoreResults.conversionError`-backed
     * [StoreException] without creating any intent.
     *
     * @return the opaque mutation id assigned at enqueue, correlating this intent with
     * [pending], [pendingWrites], [deadLetters], and its [MutationIntentEvent]s
     * @throws IllegalArgumentException if [ref] does not belong to the [MutatorRegistry] this
     * store was created with
     */
    @ExperimentalStoreApi
    public suspend fun <A : Any> mutate(
        key: K,
        ref: MutatorRef<K, V, A>,
        args: A,
    ): String {
        checkOpen()
        return engine.mutate(key, ref, args)
    }

    /**
     * Runs one idempotent, scheduler-agnostic foreground pass for the terminal canonical
     * identity of [key]: the engine captures the unprojected confirmed base through the ordered
     * `status -> LocalOnly` loop and pushes the pending FIFO prefix once, with no
     * retry or backoff. This pass fetches only to resume an intent in conflict, through a
     * `MustBeFresh` read of its key. A terminal pre-transport identity, codec, or
     * projection failure durably parks and removes the affected head. An acknowledged value that
     * the codec can't encode also parks the intent, with a `CODEC` failure. After a conflict, so
     * does a server value that the codec can't encode and decode, if a merge is registered. A push
     * that throws a [MutationRejectedException] parks the intent with a `REJECTED` failure. Any
     * other push failure remains
     * retryable and stops normally; adoption failure propagates, as does a failed read of the
     * confirmed base or a failed `MustBeFresh` read of an intent in conflict, and both leave the
     * intent retryable. With a merge policy, that `MustBeFresh` read runs again when it finds no
     * value while a clear of the key overlaps it, and fails after three such reads. An
     * alias-protocol violation parks the intent with a `PROTOCOL` failure. Terminal resolution makes one attempt and returns
     * normally after parking an affected pre-ack head. Once transport becomes possible or
     * uncertain, that durable execution owns its client namespace until it parks or retires: a
     * keyed drain for another key in that namespace returns without transport. Different
     * namespaces remain eligible to progress, and alias activation re-homes the owning pass before
     * canonical adoption continues.
     */
    @ExperimentalStoreApi
    public suspend fun drain(key: K) {
        checkOpen()
        engine.drainKeyResolvedOrRecord(key) { checkOpen() }
    }

    /**
     * Runs one idempotent, scheduler-agnostic global foreground pass: every durable identity
     * is enumerated from the journal and reconstructed through the required
     * [MutationKeyResolver] with exact-pair validation. An identity that fails to resolve
     * parks its affected pre-ack head and does not block the others. An intent whose confirmed
     * value cannot be read stays pending, emits [MutationFailed], and blocks only its own key. An
     * intent in conflict stays retryable, emits [MutationFailed], and does not block other
     * namespaces when its refresh fails or when the codec can't encode and decode the value that
     * its merge returns. It parks when a merge is registered and the codec can't encode and decode
     * the server's current value. An intent parks with a `REJECTED` failure when its push throws a
     * [MutationRejectedException]. A cancellation, including a `withTimeout` that expires inside a read
     * or a push, ends the pass.
     * Global processing is
     * deterministic by durable client sequence within an effective identity and does not promise
     * cross-key order. A post-transport owner resumes before another key in its client namespace;
     * those nonowners wait for a later trigger, while every eligible different namespace remains
     * able to progress. Without an owner, independent keys acquire authority by execution rather
     * than by durable sequence.
     */
    @ExperimentalStoreApi
    public suspend fun drain() {
        checkOpen()
        engine.drain { checkOpen() }
    }

    /**
     * Runs the same global pass as [drain] and optionally ignores the retry backoff that earlier
     * failed attempts left behind.
     *
     * With [overrideBackoff] `false`, this function is equivalent to [drain]. An intent whose
     * backoff window is still open is skipped without transport. With [overrideBackoff] `true`,
     * the pass attempts every retryable intent that [drain] would skip for that reason alone. Use
     * `true` when the cause of the earlier failures is known to be gone, for example when the
     * network returns. Calling it in a loop during an outage defeats the backoff.
     */
    @ExperimentalStoreApi
    public suspend fun drain(overrideBackoff: Boolean) {
        checkOpen()
        engine.drain(overrideBackoff = overrideBackoff) { checkOpen() }
    }

    /**
     * Returns the current pending intents for the terminal canonical identity of [key] in
     * durable client-sequence FIFO order.
     *
     * Aliases are followed as durable identity pairs only: this inspection never
     * reconstructs a `K`, never consults the resolver, and therefore cannot fail on an
     * unresolvable canonical key.
     */
    @ExperimentalStoreApi
    public suspend fun pending(key: K): List<PendingIntent> {
        checkOpen()
        engine.ensureHydrated()
        return engine.pendingForIdentity(key.identity())
    }

    /**
     * Returns a truthful snapshot of every nonterminal active intent across all durable
     * identities, in durable client-sequence order. Retired history never appears.
     */
    @ExperimentalStoreApi
    public suspend fun pendingWrites(): List<PendingIntent> {
        checkOpen()
        return engine.pendingWrites()
    }

    /**
     * Returns the durably parked intents. Dead letters contain only `PARKED` entries, and retired
     * history never appears. An intent never parks after its acknowledgement is durably recorded.
     * The server can still have accepted a parked intent. [DeadLetter.acceptance] shows what the
     * journal knows.
     */
    @ExperimentalStoreApi
    public suspend fun deadLetters(): List<DeadLetter> {
        checkOpen()
        return engine.deadLetters()
    }

    /**
     * Permanently removes the dead letter [mutationId] and its journal rows.
     *
     * The removed intent no longer holds back the retirement prefix, so a later drain can report a
     * greater prefix to [MutationServer.retire] and prune completed history. This function calls
     * neither the server nor the key resolver, and it does not change the value in the store. If
     * [DeadLetter.acceptance] is not [MutationAcceptance.NOT_ACCEPTED], read the key with
     * [Freshness.MustBeFresh] to get the server's value.
     *
     * @return false if [deadLetters] has no entry for [mutationId]
     */
    @ExperimentalStoreApi
    public suspend fun discardDeadLetter(mutationId: String): Boolean {
        checkOpen()
        return engine.discardDeadLetter(mutationId)
    }

    /**
     * Requeues a dead letter that the server did not accept. Equivalent to
     * [requeueDeadLetter] with `allowDuplicate = false`.
     */
    @ExperimentalStoreApi
    public suspend fun requeueDeadLetter(mutationId: String): String? =
        requeueDeadLetter(mutationId, allowDuplicate = false)

    /**
     * Replaces the dead letter [mutationId] with a new intent that has the same mutator, stored
     * arguments, and key, in one journal transaction.
     *
     * The new intent goes to the end of the queue, after every intent already queued for the key,
     * with a new mutation ID and a new idempotency key. If the server redirected the key since the
     * original [mutate] call, the new intent uses the redirected key. A later drain runs the
     * mutator on the confirmed value at that time, so the stored values of the dead letter are not
     * used. This function calls neither the server nor the key resolver.
     *
     * Because the idempotency key is new, the server can't recognize the intent as a repeat. A dead
     * letter whose [DeadLetter.acceptance] is [MutationAcceptance.UNKNOWN] is requeued only if
     * [allowDuplicate] is true, and the server can then apply the write twice. A dead letter whose
     * acceptance is [MutationAcceptance.ACCEPTED] is never requeued.
     *
     * @return the new mutation ID, or null if [deadLetters] has no entry for [mutationId]
     * @throws IllegalStateException if the acceptance does not permit the requeue, if the mutator is
     * not registered, or if its codec can't decode the stored arguments. The dead letter stays.
     */
    @ExperimentalStoreApi
    public suspend fun requeueDeadLetter(
        mutationId: String,
        allowDuplicate: Boolean,
    ): String? {
        checkOpen()
        return engine.requeueDeadLetter(mutationId, allowDuplicate)
    }

    /** The replay-buffered projection-failure containment stream owned by the mutation engine. */
    @ExperimentalStoreApi
    public val poisoned: SharedFlow<PoisonedIntent>
        get() = engine.poisoned

    /**
     * Read-only, in-process advisory lifecycle events: replay `0`, extra buffer capacity
     * `64`, overflow `DROP_OLDEST`, non-blocking emission. Never a drain, acknowledgement, retry,
     * or settlement protocol; durable truth remains inspection.
     */
    @ExperimentalStoreApi
    public val events: SharedFlow<MutationEvent>
        get() = engine.eventBus.events

    /** The exact Bookkeeper the engine retained; the verification door for retention tests. */
    internal val bookkeeperRetainedByEngine: Bookkeeper
        get() = engine.bookkeeper

    /** The exact SourceOfTruth the engine retained; the verification door for retention tests. */
    internal val sourceOfTruthRetainedByEngine: SourceOfTruth<K, V>
        get() = engine.sourceOfTruth

    internal fun emittedProjectionStamp(identity: KeyIdentity): StateFlow<Long> =
        engine.emittedProjectionStamp(identity)

    internal fun appliedProjectionStamp(identity: KeyIdentity): StateFlow<Long> =
        engine.appliedProjectionStamp(identity)

    internal fun durableEffectsForInspection(mutationId: String): List<MutationEffectRecord> =
        engine.durableEffectsSnapshot(mutationId)

    internal fun tombstonesForInspection(
        namespace: String,
        canonicalId: String,
    ): List<MutationKeyTombstoneRecord> =
        engine.tombstoneSnapshot(KeyIdentity(namespace, canonicalId))

    override fun close() {
        // Closing here, and not only from the completion handler, keeps close() from returning while
        // a concurrent parent cancellation is still running that handler.
        closeEverything()
        lifetime.complete()
    }

    /** Every step is idempotent, so [close] and the end of [lifetime] can both run this. */
    private fun closeEverything() {
        // The stateful transition wakes any stream suspended on hydration, key resolution, the
        // projection fence, or a resolver-retry subscription: the waiter observes the closed
        // signal, cancels promptly, and its `first` releases the retry subscription. Closing the
        // delegate ends the other streams.
        closed.value = true
        delegate.close()
        engine.releaseJournal()
    }

    private fun checkOpen() {
        if (closed.value) {
            throw IllegalStateException("Store is closed.")
        }
    }

    /**
     * Runs [block], or cancels it when the store closes so that a stream doesn't wait for it. Its
     * failure goes through [closeAsCancellation].
     */
    private suspend fun <T> cancelOnClose(block: suspend () -> T): T =
        try {
            coroutineScope {
                val work = this
                val watcher =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        closed.first { it }
                        work.cancel(CancellationException("Store is closed."))
                    }
                block().also { watcher.cancel() }
            }
        } catch (failure: IllegalStateException) {
            throw closeAsCancellation(failure)
        }

    /**
     * Returns the failure that an active collector receives for [failure]. An operation that starts
     * after [close] fails with [IllegalStateException], but a collector that started earlier ends
     * with a cancellation.
     */
    private fun closeAsCancellation(failure: Throwable): Throwable =
        if (
            closed.value && failure is IllegalStateException && failure !is CancellationException
        ) {
            CancellationException("Store is closed.", failure)
        } else {
            failure
        }

    private suspend fun facadeSignalSnapshot(identity: KeyIdentity): FacadeSignalSnapshot {
        val snapshot =
            merge(
                flow<FacadeSignalSnapshot?> {
                    emit(engine.facadeSignalSnapshot(identity))
                },
                closed
                    .filter { it }
                    .map<Boolean, FacadeSignalSnapshot?> { null },
            ).first()
        if (closed.value || snapshot == null) {
            throw CancellationException("Store is closed.")
        }
        return snapshot
    }

    private suspend fun awaitProjectionFence(
        key: K,
        requiredProjectionStamp: Long,
        appliedProjectionStamps: StateFlow<Long>,
        aliasRevisions: StateFlow<Long>,
        aliasSnapshot: Long,
    ): ProjectionFenceOutcome =
        coroutineScope {
            val pin =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        delegate.stream(key, Freshness.LocalOnly).collect {}
                    } catch (failure: Throwable) {
                        if (!closed.value) throw failure
                    }
                }
            try {
                readyProjectionFenceOutcome(
                    requiredProjectionStamp = requiredProjectionStamp,
                    appliedProjectionStamps = appliedProjectionStamps,
                    aliasRevisions = aliasRevisions,
                    aliasSnapshot = aliasSnapshot,
                ) ?: run {
                    merge(
                        appliedProjectionStamps
                            .filter { stamp -> stamp >= requiredProjectionStamp }
                            .map { ProjectionFenceOutcome.Applied },
                        aliasRevisions
                            .filter { revision -> revision > aliasSnapshot }
                            .map { ProjectionFenceOutcome.Rerouted },
                        closed.filter { it }.map { ProjectionFenceOutcome.Closed },
                    ).first()
                    checkNotNull(
                        readyProjectionFenceOutcome(
                            requiredProjectionStamp = requiredProjectionStamp,
                            appliedProjectionStamps = appliedProjectionStamps,
                            aliasRevisions = aliasRevisions,
                            aliasSnapshot = aliasSnapshot,
                        ),
                    ) {
                        "Projection fence woke without a satisfied outcome."
                    }
                }
            } finally {
                pin.cancelAndJoin()
            }
        }

    private fun readyProjectionFenceOutcome(
        requiredProjectionStamp: Long,
        appliedProjectionStamps: StateFlow<Long>,
        aliasRevisions: StateFlow<Long>,
        aliasSnapshot: Long,
    ): ProjectionFenceOutcome? {
        if (closed.value) return ProjectionFenceOutcome.Closed
        if (aliasRevisions.value > aliasSnapshot) return ProjectionFenceOutcome.Rerouted
        if (appliedProjectionStamps.value < requiredProjectionStamp) return null
        if (closed.value) return ProjectionFenceOutcome.Closed
        if (aliasRevisions.value > aliasSnapshot) return ProjectionFenceOutcome.Rerouted
        return ProjectionFenceOutcome.Applied
    }
}

private enum class ProjectionFenceOutcome {
    Applied,
    Rerouted,
    Closed,
}

/** One element of the alias-guarded facade stream: an emission, or a marker that ends the flow. */
private sealed interface FacadeStreamElement<out V> {
    class Emission<V>(
        val result: StoreResult<V>,
    ) : FacadeStreamElement<V>

    object Completed : FacadeStreamElement<Nothing>

    object Rerouted : FacadeStreamElement<Nothing>

    class Failed(
        val failure: Throwable,
    ) : FacadeStreamElement<Nothing>
}

/**
 * Builds a Store whose sole overlay is the mutation engine and returns its narrowed facade.
 *
 * This is the entry point: restart behavior is compile-time required — the registry, server,
 * key resolver, and value codec/version are factory inputs, and optional Store configuration
 * lives on [MutationStoreBuilder], which exposes no overlay door. The retained
 * [SourceOfTruth]/[Bookkeeper] selections (or mutations-owned defaults) are installed in the
 * delegated Store AND retained by the engine, so the selection is never an inaccessible core
 * default. The delegate runtime is captured exactly once, its write handle is bound privately,
 * and neither runtime nor handle is exposed. The engine's confirmed-base reader and
 * confirmed-absence adoption door close over the delegate through the same construction cycle
 * the write handle uses: the overlay must be installed at build time, so both lambdas are bound
 * before the delegate exists and first run only after it does.
 *
 * @throws IllegalArgumentException if [valueCodecVersion] is not positive, or if [configure]
 * installs no `fetcher { }`, `fetcherOfResult { }`, or `fetcher(Fetcher)` door, or if [configure]
 * calls [MutationStoreBuilder.requireAtomicAcknowledgement] with adapters that don't share one
 * transaction
 */
@ExperimentalStoreApi
public fun <K : StoreKey, V : Any> mutationStore(
    registry: MutatorRegistry<K, V>,
    server: MutationServer<K, V>,
    keyResolver: MutationKeyResolver<K>,
    valueCodecVersion: Int,
    valueCodec: MutationCodec<V>,
    configure: MutationStoreBuilder<K, V>.() -> Unit,
): MutationStore<K, V> {
    require(valueCodecVersion >= 1) {
        "valueCodecVersion must be positive."
    }
    val configuration = MutationStoreBuilder<K, V>().apply(configure).snapshot()
    var boundDelegate: Store<K, V>? = null
    val clearTracker = MutationClearTracker()
    val engine =
        MutationEngine(
            registry = registry,
            server = server,
            journal =
                StorageBackedMutationJournal(
                    storage = configuration.journalLease ?: configuration.journalStorage,
                    registrations = registry.registrations,
                    clientId = configuration.clientId,
                    hydrateOnFirstUse = true,
                    lease = configuration.journalLease,
                ),
            keyResolver = keyResolver,
            valueCodecVersion = valueCodecVersion,
            valueCodec = valueCodec,
            conflicts = configuration.conflicts,
            bookkeeper = configuration.bookkeeper,
            sourceOfTruth = configuration.sourceOfTruth,
            baseReader = { key -> checkNotNull(boundDelegate).confirmedBaseOrNull(key) },
            freshnessBarrier = { key -> checkNotNull(boundDelegate).get(key, Freshness.MustBeFresh) },
            absentAdoption = { key -> checkNotNull(boundDelegate).clear(key) },
            namespaceInvalidation = { namespace ->
                checkNotNull(boundDelegate).invalidateNamespace(namespace)
            },
            wallClock = configuration.wallClock ?: MutationsSystemWallClock,
            acknowledgementJournal = configuration.acknowledgementJournal,
            clearTracker = clearTracker,
        )
    // A parent cancels its children in the order they were added, so this job comes before the
    // delegate's. The facade is then closed before the delegate cancels its work, as in close().
    val lifetime = Job(configuration.parentScope?.coroutineContext?.get(Job))
    val delegate =
        store<K, V> {
            configuration.applyCoreConfiguration(this, engine::onFetchStarted)
            overlay(engine.overlay)
        }
    boundDelegate = delegate
    val runtime = checkNotNull(delegate.runtime())
    engine.bind(runtime.writeHandle)
    return MutationStore(
        delegate = ClearTrackingStore(delegate, clearTracker),
        engine = engine,
        keyEvents = runtime.keyEvents,
        lifetime = lifetime,
    )
}

/**
 * Reads the unprojected confirmed base with [Freshness.LocalOnly]; a missing value becomes
 * `null` for the engine's ordered capture loop. This read never fetches.
 */
private suspend fun <K : StoreKey, V : Any> Store<K, V>.confirmedBaseOrNull(key: K): V? =
    try {
        get(key, Freshness.LocalOnly)
    } catch (failure: StoreException) {
        if (failure.error is StoreError.Missing) {
            null
        } else {
            throw failure
        }
    }
