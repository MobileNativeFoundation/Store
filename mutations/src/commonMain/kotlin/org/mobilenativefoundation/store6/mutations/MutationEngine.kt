@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.AcknowledgementTransaction
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FreshnessEvidence
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceAdoption
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.core.seam.StoreWriteHandle
import org.mobilenativefoundation.store6.core.seam.WallClock
import org.mobilenativefoundation.store6.mutations.storage.MutationAckRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationAttemptRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationClientRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationEffectDisposition
import org.mobilenativefoundation.store6.mutations.storage.MutationEffectKind
import org.mobilenativefoundation.store6.mutations.storage.MutationEffectRecord as StoredEffectRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase as StoredExecutionPhase
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationFailureRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationIntentRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction
import org.mobilenativefoundation.store6.mutations.storage.MutationKeyAliasRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationKeyTombstoneRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationTombstoneState

private const val FAILURE_DETAIL_VALUE_PRE_ACK: String = "value-codec-pre-ack"
private const val HYDRATION_FAILURE_DETAIL_VALUE_ACKED: String = "value-codec-acked"
private const val HYDRATION_FAILURE_DETAIL_MUTATOR_MISSING: String = "mutator-missing"
private const val HYDRATION_FAILURE_DETAIL_ARGS: String = "args-codec"

/** The single attempt generation the codec-less path transmits; it never prepares a merge. */
private const val IN_MEMORY_GENERATION: Int = 1

/** The internal default exponential-backoff constants; no public policy door exists. */
private const val BACKOFF_BASE_MILLIS: Long = 1_000L
private const val BACKOFF_CAP_MILLIS: Long = 300_000L

/** The trailing unchanged-conflict receipt bound. */
private const val CONFLICT_UNCHANGED_BOUND: Int = 3

/** Reads of one conflicted key's server value in one pass before overlapping clears fail it. */
internal const val MAX_CONFLICT_THEIRS_READS: Int = 3

/** Stable machine detail for a resolver that returned null during global drain. */
internal const val DRAIN_FAILURE_DETAIL_RESOLVER_NULL: String = "resolver-null"

/** Stable machine detail for a resolver whose returned pair mismatched the request. */
internal const val DRAIN_FAILURE_DETAIL_IDENTITY_MISMATCH: String = "resolver-identity-mismatch"

/** Stable machine detail for a resolver that threw a non-cancellation failure. */
internal const val DRAIN_FAILURE_DETAIL_RESOLVER_THROW: String = "resolver-throw"

/** Stable machine detail for a saved attempt whose key the server has since redirected. */
internal const val DRAIN_FAILURE_DETAIL_REDIRECTED_ATTEMPT: String = "attempt-key-redirected"

/** Stable machine detail for a mutator projection that threw before transport. */
internal const val DRAIN_FAILURE_DETAIL_PROJECTION_THROW: String = "projection-throw"

/** Stable machine detail for a mutator stales function that threw before transport. */
internal const val DRAIN_FAILURE_DETAIL_STALES_THROW: String = "stales-throw"

/** Stable machine detail for a failed read of the confirmed base of a new attempt. */
internal const val DRAIN_FAILURE_DETAIL_BASE_READ: String = "base-read-failed"

/** Stable machine detail for an acknowledged value that the codec can't encode. */
internal const val DRAIN_FAILURE_DETAIL_ACK_ENCODE: String = "ack-value-encode"

/** Stable machine detail for a write that the server refused. */
internal const val DRAIN_FAILURE_DETAIL_PUSH_REJECTED: String = "push-rejected"

/** Stable machine detail for a failed freshness read of a conflicted key. */
internal const val DRAIN_FAILURE_DETAIL_CONFLICT_REFRESH: String = "conflict-refresh-failed"

/** Stable machine detail for a conflicted key that could not be read back after its refresh. */
internal const val DRAIN_FAILURE_DETAIL_CONFLICT_RECAPTURE: String = "conflict-recapture-failed"

/** Stable machine detail for a server value that the codec can't copy for the merge. */
internal const val DRAIN_FAILURE_DETAIL_CONFLICT_SERVER_VALUE: String = "conflict-server-value-codec"

/** Stable machine detail for a merged value that the codec can't encode and decode. */
internal const val DRAIN_FAILURE_DETAIL_CONFLICT_MERGED_VALUE: String = "conflict-merged-value-codec"

/** Stable machine detail for a keyed drain whose aliased terminal key failed to resolve. */
internal const val DRAIN_FAILURE_DETAIL_KEYED_TERMINAL_UNRESOLVED: String =
    "keyed-terminal-unresolved"

/**
 * Mutations-owned production clock used when the builder's `wallClock` door is unset. Core's
 * own default (`SystemWallClock`) is internal to core and cannot be threaded from this
 * module; `kotlin.time.Clock` has been stable stdlib API since Kotlin 2.3.
 */
internal val MutationsSystemWallClock: WallClock =
    object : WallClock {
        override fun nowEpochMillis(): Long = Clock.System.now().toEpochMilliseconds()
    }

/**
 * The outcome of one terminal-identity resolution attempt for a facade entry point.
 *
 * [Resolved] carries the terminal `K` and its identity. [Failed] carries the attempted terminal
 * identity plus the sanctioned conversion message/cause pair: resolver null and identity
 * mismatch have `cause == null`; a thrown non-cancellation failure retains its original cause
 * only in this immediate carrier, never in durable state.
 */
internal sealed interface TerminalKeyResolution<out K : StoreKey> {
    val identity: KeyIdentity

    class Resolved<K : StoreKey>(
        val key: K,
        override val identity: KeyIdentity,
    ) : TerminalKeyResolution<K>

    class Failed(
        override val identity: KeyIdentity,
        val detail: String,
        val message: String,
        val cause: Throwable?,
    ) : TerminalKeyResolution<Nothing>
}

internal class FacadeSignalSnapshot(
    val terminalIdentity: KeyIdentity,
    val aliasRevisions: StateFlow<Long>,
    val aliasRevisionBaseline: Long,
    val resolutionPulses: StateFlow<Long>,
    val resolutionPulseBaseline: Long,
    val requiredProjectionStamp: Long,
    val targetAppliedProjectionStamps: StateFlow<Long>,
)

internal class MutationEngine<K : StoreKey, V : Any>(
    private val registry: MutatorRegistry<K, V>,
    private val server: MutationServer<K, V>,
    private val journal: StorageBackedMutationJournal<V> = InMemoryMutationJournal(),
    // The exact Bookkeeper/SourceOfTruth instances installed in the delegated Store are
    // retained here; ordered base capture reads [bookkeeper].
    internal val bookkeeper: Bookkeeper = MutationBookkeeper(),
    internal val sourceOfTruth: SourceOfTruth<K, V> = MutationSourceOfTruth(),
    // Retained factory inputs. The resolver is the global-drain correctness path; the value
    // codec/version isolate every push and adoption behind defensive blob copies; conflicts is
    // stored for the conflict pipeline. Defaults exist only for direct engine construction in
    // module tests.
    internal val keyResolver: MutationKeyResolver<K> = MutationKeyResolver { null },
    internal val valueCodecVersion: Int = 1,
    internal val valueCodec: MutationCodec<V>? = null,
    internal val conflicts: MutationConflictRegistration<K, V>? = null,
    // The factory binds the delegated Store's LocalOnly read and clear door through these
    // lambdas after the delegate exists; direct engine tests bind their own.
    private val baseReader: suspend (K) -> V? = { null },
    private val freshnessBarrier: suspend (K) -> Unit = {},
    private val absentAdoption: suspend (K) -> Unit = {},
    // Stamps journal enqueue times and normalized failure times. The factory threads the
    // builder-retained clock or the mutations-owned system default.
    private val wallClock: WallClock = MutationsSystemWallClock,
    // An internal-only deterministic seam. The default preserves production behavior; the
    // focused backoff tests supply a seeded generator before eligibility policy is materialized.
    private val backoffRandom: Random = Random.Default,
    private val namespaceInvalidation: suspend (StoreNamespace) -> Unit = {},
    // Non-null when the source of truth, the bookkeeper, and the journal share one transaction.
    private val acknowledgementJournal: AcknowledgementJournal? = null,
    // Sees every clear that an app requests through the store that owns this engine.
    private val clearTracker: MutationClearTracker = MutationClearTracker(),
) {
    // The stable installation identity: owned by [journal], persisted on the durable client row,
    // and stamped into every push, attempt, and failure. A journal without a fixed ID resolves it
    // during hydration. Every reader below either runs after hydration or compares it only
    // against durable rows, which are empty until hydration completes.
    internal val clientId: String
        get() = journal.clientId

    private val mutations = Mutex()
    private val durableAckAdmission = Mutex()
    private val hydration = Mutex()
    private val globalDrainPass = Mutex()
    private val retirementPass = Mutex()
    private val aliasPublicationMutex = Mutex()
    private val drainScheduler = IdentityDrainScheduler()
    private val namespaceDrainScheduler = NamespaceDrainScheduler()
    private val durableJournal =
        journal.takeIf { candidate -> candidate.hydrateOnFirstUse && valueCodec != null }
    private var hydrated = durableJournal == null
    private var nextMutationSequence = 0L
    private val signalSink = MutableSharedFlow<StoreKey>(replay = 1)
    private val poisonSink =
        MutableSharedFlow<PoisonedIntent>(
            replay = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    private lateinit var handle: StoreWriteHandle<K, V>

    // In-memory effect snapshots captured before first push; execution reads the durable rows.
    private val effectSnapshots = AtomicMutableMap<String, List<MutationEffectRecord>>()
    private val durableEffectRows = AtomicMutableMap<String, List<StoredEffectRecord>>()
    private val hydratedTombstones = AtomicMutableList<MutationKeyTombstoneRecord>()

    // In-memory execution bookkeeping for truthful inspection. On a hydrated engine it is
    // rebuilt from the durable records.
    private val phases = AtomicMutableMap<String, MutationExecutionPhase>()
    private val completedAttempts = AtomicMutableMap<String, Int>()
    private val drainFailures = AtomicMutableList<MutationFailure>()
    private val durableExecutions = AtomicMutableMap<String, MutationExecutionRecord>()
    private val durableAttempts = AtomicMutableMap<String, MutationAttemptRecord>()
    private val durableAcks = AtomicMutableMap<String, MutationAckRecord>()
    private val acceptedIntentIdentities = AtomicMutableMap<String, KeyIdentity>()
    private val deadLettersByMutationId = AtomicMutableMap<String, DeadLetter>()
    private val codecBlockedMutationIds = AtomicMutableSet<String>()
    private val preAckParkCandidates = AtomicMutableMap<String, PreAckParkCandidate>()
    private val preparedAcknowledgements = AtomicMutableMap<String, PreparedAcknowledgement<V>>()
    private val acknowledgedProjections = AtomicMutableMap<String, PreparedAcknowledgement<V>>()
    private val legacyPendingPresentAcks =
        AtomicMutableMap<String, LegacyPendingPresentAck<K, V>>()

    // One watch for each acknowledged result that the journal does not yet record as adopted.
    private val adoptionWatches = MutableStateFlow<Map<String, AdoptionWatch>>(emptyMap())

    // An ack target must remain stable even when the first legal receipt transaction rolls back.
    // This process-local guard is read and written only while [mutations] is held; durable ACKED
    // generations never consult it because they are never retransmitted.
    private val ackEffectiveTargetsByIdempotencyKey = mutableMapOf<String, KeyIdentity>()

    // Guarded by [mutations]. A just-committed enqueue cannot drain until its revision and
    // MutationEnqueued publication complete in the same non-cancellable handoff. The event is
    // emitted while [mutations] is held, so a drain that reacts to it finds the write ready.
    private val pendingEnqueuePublications = mutableSetOf<String>()

    // The live key map is CACHE ONLY. Global drain's correctness path is the durable journal
    // identity plus the resolver; every cache hit is revalidated against the exact pair before
    // reuse and a drifted entry is discarded. Facade terminal-alias resolution shares this
    // cache under the same revalidation rule: path compression may be cached but never
    // replaces durable edges.
    private val liveKeys = MutableStateFlow<Map<KeyIdentity, K>>(emptyMap())

    // The in-memory normalized alias table fronting the durable edges: same-namespace
    // full-pair redirects with PENDING/ACTIVE states plus generation-idempotency receipts.
    private val aliasRouter =
        InMemoryAliasRouter(
            storage = journal.storage,
            runtimeState = journal.runtimeState,
        )

    // Lost-wakeup-free per-identity signals, all mutation-owned stateful monotonic counters:
    // - [aliasRevisionSignals] advances only inside the NonCancellable retirement/activation
    //   handoff of a redirect's source identity; a live facade stream re-resolves on a strictly
    //   newer value and swaps delegates.
    // - [resolutionPulseSignals] advances on every activation AND on every explicit non-stream
    //   facade/drain resolution attempt-or-success for an identity; a facade stream waiting
    //   after a resolver failure retries on a strictly newer value. A stream's own resolution
    //   attempt never advances either alias-routing signal.
    // - [emittedProjectionStampSignals] advances for the terminal target before a durable alias
    //   retirement emits Overlay.changes.
    // - [appliedProjectionStampSignals] catches up monotonically for the actual writer identity
    //   after successful projection.
    private val aliasRevisionSignals =
        MutableStateFlow<Map<KeyIdentity, MutableStateFlow<Long>>>(emptyMap())
    private val resolutionPulseSignals =
        MutableStateFlow<Map<KeyIdentity, MutableStateFlow<Long>>>(emptyMap())
    private val emittedProjectionStampSignals =
        MutableStateFlow<Map<KeyIdentity, MutableStateFlow<Long>>>(emptyMap())
    private val appliedProjectionStampSignals =
        MutableStateFlow<Map<KeyIdentity, MutableStateFlow<Long>>>(emptyMap())

    // The contiguous locally retired prefix, in-memory form, advertised on pushes.
    private val retirementState = MutableStateFlow(RetirementState())
    private var retiredThroughSequence: Long
        get() = retirementState.value.retiredThroughSequence
        set(value) {
            retirementState.update { current -> current.copy(retiredThroughSequence = value) }
        }
    private var serverConfirmedRetiredThroughSequence: Long
        get() = retirementState.value.serverConfirmedRetiredThroughSequence
        set(value) {
            retirementState.update { current ->
                current.copy(serverConfirmedRetiredThroughSequence = value)
            }
        }
    private val retiredSequences = AtomicMutableSet<Long>()

    internal val changes: SharedFlow<StoreKey> = signalSink.asSharedFlow()
    internal val poisoned: SharedFlow<PoisonedIntent> = poisonSink.asSharedFlow()

    /** The advisory lifecycle bus republished by the facade. */
    internal val eventBus = MutationEventBus()

    /**
     * Projects confirmed residence through the current pending intents. An acknowledged head
     * uses observed residence when its exact source-adoption identity is present, or when the
     * journal says that its result is already saved under this key. Otherwise its immutable
     * attempted result remains the pending projection basis, including after restart or engine
     * eviction. Queued siblings still project over that basis.
     *
     * Store stamps a changed projection with `OVERLAY` origin, zero age, and no staleness.
     * `OVERLAY` is therefore the pending-write affordance; staleness is not. The shared [changes]
     * stream remains live and never completes or fails.
     *
     * The facade-internal applied-stamp write records the actual writer key and is a deliberate
     * exception to [Overlay.apply]'s pure contract. It remains non-blocking and occurs once per
     * successfully accepted trigger.
     */
    internal val overlay: Overlay<K, V> =
        object : Overlay<K, V> {
            override fun apply(
                key: K,
                base: V?,
            ): V? = apply(key, base, adoption = null)

            override fun apply(
                key: K,
                base: V?,
                adoption: SourceAdoption?,
            ): V? {
                val writer = key.identity()
                val terminal = terminalIdentityOf(writer)
                val observedAtEntry = emittedProjectionStampSignal(terminal).value
                val projected = projectAll(key, base, adoption)
                appliedProjectionStampSignal(writer).update { current ->
                    maxOf(current, observedAtEntry)
                }
                return projected
            }

            override val changes: Flow<StoreKey> = this@MutationEngine.changes
        }

    /**
     * Rebuilds every process cache from one coherent durable snapshot. Codec work runs only after
     * the storage transaction has returned; hydration never emits an overlay or alias revision.
     */
    internal suspend fun ensureHydrated() {
        val durable = durableJournal ?: return
        hydration.withLock {
            if (hydrated) return
            val snapshot = durable.readDurableSnapshot(wallClock.nowEpochMillis())
            val hydratedAliases = snapshot.aliases.toAliasEdgesBySource()
            val activeTombstoneWatermarks =
                snapshot.tombstones
                    .asSequence()
                    .filter { tombstone ->
                        tombstone.createdByClientId == clientId &&
                            tombstone.state == MutationTombstoneState.ACTIVE
                    }
                    .groupBy { tombstone ->
                        terminalIdentity(tombstone.identity(), hydratedAliases)
                    }
                    .mapValues { (_, tombstones) ->
                        tombstones.maxOf { tombstone -> tombstone.createdBySequence }
                    }
            val executionsBySequence = snapshot.executions.associateBy { it.clientSequence }
            val attemptsByIdentity =
                snapshot.attempts.associateBy { it.clientSequence to it.generation }
            validateUniqueDurableNamespaceOwners(snapshot.executions, attemptsByIdentity)
            hydratedTombstones.clear()
            hydratedTombstones.addAll(snapshot.tombstones)
            val failuresById = snapshot.failures.associateBy(MutationFailureRecord::failureId)
            val effectsBySequence = snapshot.effects.groupBy { it.clientSequence }
            val entriesByIdentity = linkedMapOf<KeyIdentity, MutableList<JournalEntry<V>>>()
            val existingCodecFailures =
                snapshot.failures
                    .asSequence()
                    .filter { failure -> failure.kind == MutationFailureKind.CODEC }
                    .map { failure ->
                        Triple(failure.clientSequence, failure.generation, failure.detail)
                    }
                    .toMutableSet()

            phases.clear()
            completedAttempts.clear()
            durableExecutions.clear()
            durableAttempts.clear()
            durableAcks.clear()
            acceptedIntentIdentities.clear()
            deadLettersByMutationId.clear()
            codecBlockedMutationIds.clear()
            preAckParkCandidates.clear()
            legacyPendingPresentAcks.clear()
            preparedAcknowledgements.clear()
            acknowledgedProjections.clear()
            adoptionWatches.value = emptyMap()
            effectSnapshots.clear()
            durableEffectRows.clear()
            drainFailures.clear()
            retiredSequences.clear()

            val client = snapshot.client
            if (client == null) {
                durable.installHydratedState(emptyMap(), hydratedAliases)
                aliasRouter.resetAfterHydration()
                nextMutationSequence = 0L
                retiredThroughSequence = 0L
                serverConfirmedRetiredThroughSequence = 0L
                hydrated = true
                return
            }

            for (failure in snapshot.failures) {
                drainFailures += failure.toPublicFailure()
            }
            for (ack in snapshot.acks) {
                val intent = snapshot.intents.firstOrNull { it.clientSequence == ack.clientSequence }
                if (intent != null) durableAcks[intent.mutationId] = ack
            }

            // A removed dead letter leaves an allocated sequence without an intent row.
            val storedSequences = snapshot.intents.mapTo(mutableSetOf()) { it.clientSequence }
            for (sequence in client.retiredThroughSequence + 1L..client.lastAllocatedSequence) {
                if (sequence !in storedSequences) retiredSequences += sequence
            }

            for (intent in snapshot.intents.sortedBy { it.clientSequence }) {
                val execution = executionsBySequence[intent.clientSequence] ?: continue
                val phase = execution.phase.toEnginePhase()
                durableExecutions[intent.mutationId] = execution
                phases[intent.mutationId] = phase
                completedAttempts[intent.mutationId] = execution.attempt
                if (execution.currentGeneration > 0) {
                    attemptsByIdentity[intent.clientSequence to execution.currentGeneration]?.let {
                        durableAttempts[intent.mutationId] = it
                    }
                }
                effectSnapshots[intent.mutationId] =
                    effectsBySequence[intent.clientSequence]
                        .orEmpty()
                        .sortedBy { it.effectIndex }
                        .map { effect ->
                            MutationEffectRecord(
                                kind =
                                    when (effect.kind) {
                                        MutationEffectKind.KEY -> MutationEffectRecordKind.KEY
                                        MutationEffectKind.NAMESPACE -> MutationEffectRecordKind.NAMESPACE
                                    },
                                namespace = effect.namespace,
                                canonicalId = effect.canonicalId,
                            )
                        }
                durableEffectRows[intent.mutationId] =
                    effectsBySequence[intent.clientSequence]
                        .orEmpty()
                        .sortedBy { it.effectIndex }

                val attemptedIdentity =
                    durableAttempts[intent.mutationId]?.let { attempt ->
                        KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId)
                    } ?: KeyIdentity(intent.namespace, intent.canonicalId)
                val effectiveIdentity = terminalIdentity(attemptedIdentity, hydratedAliases)

                if (phase == MutationExecutionPhase.PARKED) {
                    val failure = execution.activeFailureId?.let(failuresById::get) ?: continue
                    deadLettersByMutationId[intent.mutationId] =
                        DeadLetter(
                            namespace = effectiveIdentity.namespace,
                            canonicalId = effectiveIdentity.canonicalId,
                            mutationId = intent.mutationId,
                            mutatorId = intent.mutatorId,
                            generation = execution.currentGeneration,
                            attempts = execution.attempt,
                            failure = failure.toPublicFailure(),
                            parkedAtEpochMillis = failure.occurredAt,
                            acceptance =
                                acceptanceOf(failure, durableAttempts[intent.mutationId]),
                        )
                    continue
                }
                if (phase == MutationExecutionPhase.RETIRED) {
                    if (intent.clientSequence > client.retiredThroughSequence) {
                        retiredSequences += intent.clientSequence
                    }
                    releaseCompletedEntry(intent.mutationId)
                    continue
                }
                if (
                    intent.clientSequence <=
                    (activeTombstoneWatermarks[effectiveIdentity] ?: 0L)
                ) {
                    continue
                }
                if (
                    execution.currentGeneration == 0 &&
                    execution.phase == StoredExecutionPhase.UNPREPARED
                ) {
                    acceptedIntentIdentities[intent.mutationId] =
                        KeyIdentity(intent.namespace, intent.canonicalId)
                }

                var blocked = false
                val preAck =
                    phase == MutationExecutionPhase.UNPREPARED ||
                        phase == MutationExecutionPhase.READY ||
                        phase == MutationExecutionPhase.INFLIGHT ||
                        phase == MutationExecutionPhase.REFRESH_REQUIRED
                val parkOnDrain = phase.permitsPreAckParking(MutationFailureKind.CODEC)
                val registration = registry.registrations[intent.mutatorId]
                val args =
                    if (registration == null) {
                        if (preAck) {
                            classifyHydrationCodecFailure(
                                intent = intent,
                                generation = execution.currentGeneration,
                                detail = HYDRATION_FAILURE_DETAIL_MUTATOR_MISSING,
                                message =
                                    "No mutator '${intent.mutatorId}' is registered for durable " +
                                        "hydration.",
                                parkOnDrain = parkOnDrain,
                                existing = existingCodecFailures,
                            )
                            blocked = true
                        }
                        UnavailableMutationArgs
                    } else {
                        try {
                            registration.decodeArgs(intent.mutatorVersion, intent.argsBlob)
                        } catch (failure: Throwable) {
                            if (failure is CancellationException) throw failure
                            if (preAck) {
                                classifyHydrationCodecFailure(
                                    intent = intent,
                                    generation = execution.currentGeneration,
                                    detail = HYDRATION_FAILURE_DETAIL_ARGS,
                                    message =
                                        failure.message
                                            ?: "Mutation args codec failed without a message.",
                                parkOnDrain = parkOnDrain,
                                    existing = existingCodecFailures,
                                )
                                blocked = true
                            }
                            UnavailableMutationArgs
                        }
                    }

                if (!blocked) {
                    try {
                        when (phase) {
                            MutationExecutionPhase.READY,
                            MutationExecutionPhase.INFLIGHT,
                            MutationExecutionPhase.REFRESH_REQUIRED,
                            -> {
                                val attempt = requireNotNull(durableAttempts[intent.mutationId])
                                val codec = checkNotNull(valueCodec)
                                attempt.decodeBase(codec)
                                attempt.decodeMine(codec)
                            }

                            MutationExecutionPhase.ACKED -> {
                                val ack = requireNotNull(durableAcks[intent.mutationId])
                                if (ack.authoritativePresence == MutationPresenceState.PRESENT) {
                                    checkNotNull(valueCodec).decodeCopied(
                                        ack.valueCodecVersion,
                                        checkNotNull(ack.authoritativeBlob),
                                    )
                                }
                            }

                            MutationExecutionPhase.UNPREPARED,
                            MutationExecutionPhase.EFFECTS_PENDING,
                            MutationExecutionPhase.PARKED,
                            MutationExecutionPhase.RETIRED,
                            -> Unit
                        }
                    } catch (failure: Throwable) {
                        if (failure is CancellationException) throw failure
                        val postAck = phase == MutationExecutionPhase.ACKED
                        classifyHydrationCodecFailure(
                            intent = intent,
                            generation = execution.currentGeneration,
                            detail =
                                if (postAck) {
                                    HYDRATION_FAILURE_DETAIL_VALUE_ACKED
                                } else {
                                    FAILURE_DETAIL_VALUE_PRE_ACK
                                },
                            message =
                                failure.message
                                    ?: "Mutation value codec failed without a message.",
                            parkOnDrain = parkOnDrain,
                            existing = existingCodecFailures,
                        )
                        blocked = true
                    }
                }
                if (blocked) codecBlockedMutationIds += intent.mutationId
                durableAttempts[intent.mutationId]?.let { attempt ->
                    // A reopened generation cannot recover the authority of its original send.
                    val prepared = restoredAcknowledgement(attempt)
                    preparedAcknowledgements[intent.mutationId] = prepared
                    if (
                        (phase == MutationExecutionPhase.ACKED || phase == MutationExecutionPhase.EFFECTS_PENDING) &&
                        durableAcks[intent.mutationId]?.authoritativePresence == MutationPresenceState.PRESENT
                    ) {
                        acknowledgedProjections[intent.mutationId] = prepared
                    }
                    if (phase == MutationExecutionPhase.ACKED) {
                        savedIdentity(attempt, durableAcks[intent.mutationId])?.let { target ->
                            watchForNewerFetch(
                                mutationId = intent.mutationId,
                                generation = attempt.generation,
                                target = terminalIdentity(target, hydratedAliases),
                                successBeforePush = null,
                            )
                        }
                    }
                }
                entriesByIdentity
                    .getOrPut(effectiveIdentity) { mutableListOf() }
                    .add(
                        JournalEntry(
                            mutationId = intent.mutationId,
                            mutatorId = intent.mutatorId,
                            args = args,
                            clientSequence = intent.clientSequence,
                            createdAtEpochMillis = intent.createdAt,
                            durableClientSequence = intent.clientSequence,
                        ),
                    )
            }

            durable.installHydratedState(entriesByIdentity, hydratedAliases)
            aliasRouter.resetAfterHydration()
            nextMutationSequence = client.lastAllocatedSequence
            retiredThroughSequence = client.retiredThroughSequence
            serverConfirmedRetiredThroughSequence = client.serverConfirmedRetiredThroughSequence
            hydrated = true
        }
    }

    /** Rejects ambiguous restart authority before any hydrated runtime state is published. */
    private fun validateUniqueDurableNamespaceOwners(
        executions: List<MutationExecutionRecord>,
        attemptsByIdentity: Map<Pair<Long, Int>, MutationAttemptRecord>,
    ) {
        val ownersByNamespace = linkedMapOf<String, Long>()
        executions
            .asSequence()
            .filter { execution -> execution.ownsNamespaceAuthority() }
            .sortedBy { execution -> execution.clientSequence }
            .forEach { execution ->
                val attempt =
                    requireNotNull(
                        attemptsByIdentity[
                            execution.clientSequence to execution.currentGeneration
                        ],
                    ) {
                        "Namespace authority owner ${execution.clientSequence} has no current " +
                            "generation ${execution.currentGeneration} attempt."
                    }
                val previous =
                    ownersByNamespace.put(
                        attempt.effectiveNamespace,
                        execution.clientSequence,
                    )
                check(previous == null) {
                    "Durable mutation journal has multiple authority owners for client " +
                        "'$clientId' namespace '${attempt.effectiveNamespace}': sequences " +
                        "$previous and ${execution.clientSequence}."
                }
            }
    }

    private suspend fun classifyHydrationCodecFailure(
        intent: MutationIntentRecord,
        generation: Int,
        detail: String,
        message: String,
        parkOnDrain: Boolean,
        existing: MutableSet<Triple<Long, Int, String>>,
    ) {
        codecBlockedMutationIds += intent.mutationId
        if (parkOnDrain) {
            preAckParkCandidates[intent.mutationId] =
                PreAckParkCandidate(
                    kind = MutationFailureKind.CODEC,
                    detail = detail,
                    message = message,
                )
            return
        }
        if (!existing.add(Triple(intent.clientSequence, generation, detail))) return
        val durable = requireNotNull(durableJournal)
        val occurredAt = wallClock.nowEpochMillis()
        val normalized =
            sanitizedMutationFailure(
                kind = MutationFailureKind.CODEC,
                detail = detail,
                message = message,
                occurredAtEpochMillis = occurredAt,
            )
        durable.storage.transaction { transaction ->
            transaction.appendFailure(
                clientId = clientId,
                clientSequence = intent.clientSequence,
                generation = generation,
                kind = normalized.kind,
                detail = normalized.detail,
                message = normalized.message,
                occurredAt = occurredAt,
            )
        }
        drainFailures += normalized
    }

    internal suspend fun <A : Any> mutate(
        key: K,
        ref: MutatorRef<K, V, A>,
        args: A,
    ): String {
        ensureHydrated()
        require(ref.ownership === registry.ownership) {
            "MutatorRef '${ref.id}' belongs to a different MutatorRegistry."
        }
        // Consumer resolution may suspend or re-enter this store, so it must remain outside the
        // global enqueue/activation gate. It still gets exactly one resolution attempt.
        val resolvedKey = requireTerminalKey(key)
        val originalIdentity = key.identity()
        val (mutationId, effectiveKey, enqueuedEvent) =
            mutations.withLock {
                // Revalidate only the immutable routing cache under the gate. If activation won
                // after the one consumer resolution above, it published its exact target K under
                // this same gate, so no second resolver attempt is needed.
                val terminal = aliasRouter.terminalOf(originalIdentity)
                val appendKey =
                    if (resolvedKey.identity() == terminal) {
                        resolvedKey
                    } else {
                        checkNotNull(cachedLiveKey(terminal)) {
                            "Alias activation published terminal identity $terminal without its " +
                                "exact canonical key."
                        }
                    }
                val identity = appendKey.identity()
                val sequence = nextMutationSequence + 1L
                val nextId = "mutation-$sequence"
                val createdAt = wallClock.nowEpochMillis()
                journal.append(
                    identity,
                    JournalEntry(
                        mutationId = nextId,
                        mutatorId = ref.id,
                        args = args,
                        clientSequence = sequence,
                        createdAtEpochMillis = createdAt,
                    ),
                )
                nextMutationSequence = sequence
                cacheLiveKey(identity, appendKey)
                if (durableJournal != null) acceptedIntentIdentities[nextId] = identity
                pendingEnqueuePublications += nextId
                phases[nextId] = MutationExecutionPhase.UNPREPARED
                durableExecutions[nextId] =
                    MutationExecutionRecord(
                        clientId = clientId,
                        clientSequence = sequence,
                        phase = StoredExecutionPhase.UNPREPARED,
                        currentGeneration = 0,
                        attempt = 0,
                        lastAttemptAt = null,
                        activeFailureId = null,
                        retiredAt = null,
                    )
                Triple(
                    nextId,
                    appendKey,
                    MutationEnqueued(
                        mutationId = nextId,
                        identity = identity.toEventIdentity(),
                        occurredAtEpochMillis = createdAt,
                        clientSequence = sequence,
                        mutatorId = ref.id,
                    ),
                )
            }
        withContext(NonCancellable) {
            signalSink.emit(effectiveKey)
            mutations.withLock {
                eventBus.tryEmit(enqueuedEvent)
                check(pendingEnqueuePublications.remove(mutationId)) {
                    "Enqueue publication barrier was not retained for '$mutationId'."
                }
            }
        }
        return mutationId
    }

    /** Gives up this store's exclusive use of its journal rows. The store accepts no later calls. */
    internal fun releaseJournal() {
        journal.releaseLease()
    }

    internal fun bind(handle: StoreWriteHandle<K, V>) {
        check(!this::handle.isInitialized) {
            "Mutation engine is already bound."
        }
        this.handle = handle
    }

    /**
     * One idempotent keyed foreground pass: captures the unprojected confirmed base through the
     * ordered `status -> LocalOnly` loop, then pushes the pending FIFO prefix once with no retry
     * or backoff. A pre-ack codec/projection failure parks that head and continues its same-key
     * suffix. A key without pending work is a no-op that reads nothing. The facade resolves the
     * terminal alias identity before calling this; a mid-pass activation re-homes the pass to
     * the canonical key and continues the sequence-merged prefix there.
     */
    internal suspend fun drain(
        key: K,
        ensureOpen: () -> Unit = {},
    ) {
        var retainedFailure: RetainedOwnerFailure? = null
        try {
            ensureHydrated()
            drainFromStep(
                requestedIdentity = key.identity(),
                start = DrainCursor(processingKey = key, lockKey = key),
                capturedSequenceBound = null,
                overrideBackoff = true,
                ensureOpen = ensureOpen,
                resolveKey = ::resolveForDrain,
            )
        } catch (failure: RetainedOwnerFailure) {
            // A read also fails when the store closes. Report that and skip the checkpoint.
            if (failure is RetryableReadFailure) ensureOpen()
            retainedFailure = failure
        }
        flushRetirementCheckpoint()
        retainedFailure?.let { failure -> throw failure.exposed }
    }

    /**
     * One idempotent global foreground pass: enumerates durable identities from the journal,
     * reconstructs each `K` through the retained resolver with exact-pair validation, and
     * continues past identities that fail to resolve after parking exactly one owned durable
     * pre-ack head (or retaining the precursor carrier when no such head exists). A sanctioned
     * retryable post-ack failure or a failed conflict refresh retains its owner and does not block
     * another namespace in this captured pass. A failed base read leaves its intent unprepared and
     * without namespace authority, so it blocks only its own key. Processing is deterministic by
     * durable client sequence within an identity and enumerates a captured identity snapshot in
     * first-enqueue order; no cross-key order is promised. [overrideBackoff] makes every retryable
     * head eligible regardless of its backoff window, as the keyed pass does.
     */
    internal suspend fun drain(
        overrideBackoff: Boolean = false,
        ensureOpen: () -> Unit = {},
    ) {
        ensureHydrated()
        globalDrainPass.lock()
        var ownsGlobalPass = true
        // The resolver can start another global drain, so the pass lock is released while it runs.
        // No lease is held at that point, so two passes still never contend for a lease.
        val resolveKey: suspend (KeyIdentity) -> TerminalKeyResolution<K> = { identity ->
            globalDrainPass.unlock()
            ownsGlobalPass = false
            val resolution = resolveForDrain(identity)
            globalDrainPass.lock()
            ownsGlobalPass = true
            resolution
        }
        try {
            val sequenceBound = mutations.withLock { nextMutationSequence }
            val identities = orderedGlobalDrainIdentities(journal.identities().toList())
            for (initialIdentity in identities) {
                try {
                    drainGlobalIdentity(
                        initialIdentity = initialIdentity,
                        sequenceBound = sequenceBound,
                        overrideBackoff = overrideBackoff,
                        ensureOpen = ensureOpen,
                        resolveKey = resolveKey,
                    )
                } catch (_: RetainedOwnerFailure) {
                    // The intent is retryable, or another pass has advanced it since. A closed store
                    // also causes these failures, and that must end the pass.
                    ensureOpen()
                }
            }
        } finally {
            if (ownsGlobalPass) globalDrainPass.unlock()
        }
        flushRetirementCheckpoint()
    }

    /**
     * Flushes the current contiguous local retirement prefix without holding a mutation,
     * identity, namespace, runtime-cache, or retirement lock across consumer transport.
     * Confirmation commits before a separate prune transaction. Non-cancellation failures are
     * advisory client-scoped events only; they never create an intent failure row.
     */
    private suspend fun flushRetirementCheckpoint() {
        val durable = durableJournal ?: return
        val beforeRequest = retirementState.value
        val requestedThrough = beforeRequest.retiredThroughSequence
        if (requestedThrough == 0L) return
        val request =
            MutationRetirement(
                clientId = clientId,
                retiredThroughSequence = requestedThrough,
            )

        val validatedConfirmation =
            if (requestedThrough > beforeRequest.serverConfirmedRetiredThroughSequence) {
                val ack =
                    try {
                        server.retire(request)
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Throwable) {
                        emitCheckpointFailure(
                            request = request,
                            kind = MutationFailureKind.TRANSPORT,
                            detail = "retire-failed",
                            failure = failure,
                        )
                        return
                    }
                try {
                    validateRetirementAck(
                        request = request,
                        ack = ack,
                        previousConfirmedThroughSequence =
                            beforeRequest.serverConfirmedRetiredThroughSequence,
                    )
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Throwable) {
                    emitCheckpointFailure(
                        request = request,
                        kind = MutationFailureKind.PROTOCOL,
                        detail = "retire-ack-invalid",
                        failure = failure,
                    )
                    return
                }
            } else {
                null
            }

        retirementPass.withLock {
            val currentConfirmed = serverConfirmedRetiredThroughSequence
            if (validatedConfirmation != null && validatedConfirmation > currentConfirmed) {
                val persisted =
                    try {
                        durable.storage.transaction { transaction ->
                            transaction.confirmRetiredThrough(
                                clientId = clientId,
                                requestedThroughSequence = request.retiredThroughSequence,
                                serverConfirmedThroughSequence = validatedConfirmation,
                            )
                        }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Throwable) {
                        emitCheckpointFailure(
                            request = request,
                            kind = MutationFailureKind.PERSISTENCE,
                            detail = "retire-confirmation-failed",
                            failure = failure,
                        )
                        return@withLock
                    }
                serverConfirmedRetiredThroughSequence =
                    persisted.serverConfirmedRetiredThroughSequence
                eventBus.tryEmit(
                    MutationCheckpointConfirmed(
                        occurredAtEpochMillis = wallClock.nowEpochMillis(),
                        clientId = clientId,
                        requestedThroughSequence = request.retiredThroughSequence,
                        confirmedThroughSequence =
                            persisted.serverConfirmedRetiredThroughSequence,
                    ),
                )
            }

            val persistedConfirmed = serverConfirmedRetiredThroughSequence
            if (persistedConfirmed == 0L) return@withLock
            try {
                durable.storage.transaction { transaction ->
                    transaction.prune(
                        clientId = clientId,
                        serverConfirmedRetiredThroughSequence = persistedConfirmed,
                    )
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                emitCheckpointFailure(
                    request = request,
                    kind = MutationFailureKind.PERSISTENCE,
                    detail = "retire-prune-failed",
                    failure = failure,
                )
            }
        }
    }

    /** Emits one sanitized ephemeral checkpoint failure; no intent or durable row is invented. */
    private fun emitCheckpointFailure(
        request: MutationRetirement,
        kind: MutationFailureKind,
        detail: String,
        failure: Throwable,
    ) {
        val occurredAt = wallClock.nowEpochMillis()
        val normalized =
            sanitizedMutationFailure(
                kind = kind,
                detail = detail,
                message = failure.message ?: "Retirement checkpoint failed without a message.",
                occurredAtEpochMillis = occurredAt,
            )
        eventBus.tryEmit(
            MutationCheckpointFailed(
                occurredAtEpochMillis = occurredAt,
                clientId = clientId,
                requestedThroughSequence = request.retiredThroughSequence,
                failure = normalized,
            ),
        )
    }

    /** Drops every cached resolution so the next global drain must reconstruct. */
    internal fun clearLiveKeyCache() {
        liveKeys.value = emptyMap()
    }

    /**
     * The normalized in-memory drain failure carriers recorded so far: resolver `IDENTITY`
     * failures, alias `PROTOCOL` failures, and hydrated `CODEC` evidence. No original
     * `Throwable` or `StoreError` is retained.
     */
    internal fun drainFailuresForInspection(): List<MutationFailure> = drainFailures.toList()

    internal suspend fun pending(key: K): List<PendingIntent> {
        ensureHydrated()
        return pendingForIdentity(key.identity())
    }

    /** Snapshot terminal routing and rows together in durable client-sequence order. */
    internal fun pendingForIdentity(identity: KeyIdentity): List<PendingIntent> {
        val tombstones = hydratedTombstones.toList()
        val snapshot = journal.runtimeSnapshot()
        val aliases = snapshot.aliases
        val terminal = terminalIdentity(identity, aliases)
        val entries = snapshot.entries[terminal].orEmpty()
        return replayableEntries(
            identity = terminal,
            entries = entries,
            aliases = aliases,
            tombstones = tombstones,
        )
            .sortedBy { entry -> entry.clientSequence }
            .map { entry -> pendingRow(terminal, entry) }
    }

    /**
     * Snapshot rows for every durable identity in durable client-sequence order: the
     * per-client sequence is the FIFO and watermark unit, so the global view sorts by it.
     */
    internal suspend fun pendingWrites(): List<PendingIntent> {
        ensureHydrated()
        val tombstones = hydratedTombstones.toList()
        val snapshot = journal.runtimeSnapshot()
        val entriesByIdentity = snapshot.entries
        val aliases = snapshot.aliases
        return entriesByIdentity
            .flatMap { (identity, entries) ->
                replayableEntries(identity, entries, aliases, tombstones).map { entry ->
                    entry.clientSequence to pendingRow(identity, entry)
                }
            }
            .sortedBy { (clientSequence, _) -> clientSequence }
            .map { (_, row) -> row }
    }

    /**
     * Durably parked intents only, ordered by park time. The in-memory failure carriers are
     * exposed by [drainFailuresForInspection].
     */
    internal suspend fun deadLetters(): List<DeadLetter> {
        ensureHydrated()
        return deadLettersByMutationId.values.sortedBy { it.parkedAtEpochMillis }
    }

    /** Deletes a dead letter's journal rows and releases its sequence to the retirement prefix. */
    internal suspend fun discardDeadLetter(mutationId: String): Boolean {
        ensureHydrated()
        if (deadLettersByMutationId[mutationId] == null) return false
        return withContext(NonCancellable) {
            val discarded =
                retirementPass.withLock {
                    val execution =
                        durableExecutions[mutationId]
                            ?.takeIf { deadLettersByMutationId[mutationId] != null }
                            ?: return@withLock null
                    val commit =
                        requireNotNull(durableJournal).storage.transaction { transaction ->
                            removeDeadLetterIn(transaction, execution.clientSequence)
                        }
                    publishDeadLetterRemovalLocked(mutationId, execution, commit, requeuedAs = null)
                } ?: return@withContext false
            eventBus.tryEmit(discarded)
            true
        }
    }

    /**
     * Replaces a dead letter with a new intent at the terminal identity of its key. PARKED stays
     * terminal: the parked sequence is removed, and the new intent has its own sequence and
     * idempotency root.
     */
    internal suspend fun requeueDeadLetter(
        mutationId: String,
        allowDuplicate: Boolean,
    ): String? {
        ensureHydrated()
        val letter = deadLettersByMutationId[mutationId] ?: return null
        when (letter.acceptance) {
            MutationAcceptance.NOT_ACCEPTED -> Unit
            MutationAcceptance.UNKNOWN ->
                check(allowDuplicate) {
                    "The server can have accepted '$mutationId'. Requeue it with " +
                        "allowDuplicate = true only if applying it twice is safe."
                }
            MutationAcceptance.ACCEPTED ->
                error("The server accepted '$mutationId', so it can't be requeued. Discard it.")
        }
        val durable = requireNotNull(durableJournal)
        val parkedSequence = durableExecutions[mutationId]?.clientSequence ?: return null
        val parked =
            durable.storage.transaction { transaction ->
                transaction.intents(clientId).firstOrNull { it.clientSequence == parkedSequence }
            } ?: return null
        // Codec work runs outside the storage transaction and the engine locks.
        val args = decodeRequeuedArgs(parked)
        return withContext(NonCancellable) {
            val requeued =
                retirementPass.withLock {
                    mutations.withLock {
                        requeueDeadLetterLocked(durable, letter, parked, args)
                    }
                } ?: return@withContext null
            signalSink.emit(ProjectionRevisionKey(requeued.identity))
            mutations.withLock {
                eventBus.tryEmit(requeued.discarded)
                eventBus.tryEmit(requeued.enqueued)
                pendingEnqueuePublications.remove(requeued.enqueued.mutationId)
            }
            requeued.enqueued.mutationId
        }
    }

    private fun decodeRequeuedArgs(parked: MutationIntentRecord): Any {
        val registration =
            checkNotNull(registry.registrations[parked.mutatorId]) {
                "No mutator '${parked.mutatorId}' is registered, so '${parked.mutationId}' can't be " +
                    "requeued."
            }
        return try {
            registration.decodeArgs(parked.mutatorVersion, parked.argsBlob)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            throw IllegalStateException(
                "The args codec of mutator '${parked.mutatorId}' can't decode the stored arguments " +
                    "of '${parked.mutationId}', so it can't be requeued.",
                failure,
            )
        }
    }

    /** Runs under [retirementPass] and [mutations]. Null means that another call won. */
    private suspend fun requeueDeadLetterLocked(
        durable: StorageBackedMutationJournal<V>,
        letter: DeadLetter,
        parked: MutationIntentRecord,
        args: Any,
    ): RequeuedDeadLetter? {
        if (deadLettersByMutationId[parked.mutationId] == null) return null
        val parkedExecution = requireNotNull(durableExecutions[parked.mutationId])
        val identity = aliasRouter.terminalOf(KeyIdentity(letter.namespace, letter.canonicalId))
        val sequence = nextMutationSequence + 1L
        val newId = "mutation-$sequence"
        val createdAt = wallClock.nowEpochMillis()
        val execution =
            MutationExecutionRecord(
                clientId = clientId,
                clientSequence = sequence,
                phase = StoredExecutionPhase.UNPREPARED,
                currentGeneration = 0,
                attempt = 0,
                lastAttemptAt = null,
                activeFailureId = null,
                retiredAt = null,
            )
        val commit =
            durable.storage.transaction { transaction ->
                val removal =
                    removeDeadLetterIn(
                        transaction = transaction,
                        clientSequence = parked.clientSequence,
                        allocatedSequence = sequence,
                    )
                transaction.insertIntent(
                    recordVersion = parked.recordVersion,
                    clientId = clientId,
                    clientSequence = sequence,
                    mutationId = newId,
                    namespace = identity.namespace,
                    canonicalId = identity.canonicalId,
                    mutatorId = parked.mutatorId,
                    mutatorVersion = parked.mutatorVersion,
                    argsBlob = parked.argsBlob,
                    idempotencyRoot = "$clientId:$sequence",
                    createdAt = createdAt,
                )
                transaction.insertExecution(execution)
                removal
            }
        nextMutationSequence = sequence
        acceptedIntentIdentities[newId] = identity
        pendingEnqueuePublications += newId
        phases[newId] = MutationExecutionPhase.UNPREPARED
        durableExecutions[newId] = execution
        val discarded =
            publishDeadLetterRemovalLocked(
                mutationId = parked.mutationId,
                execution = parkedExecution,
                commit = commit,
                requeuedAs = newId,
            )
        durable.publishCommitted(
            identity,
            JournalEntry(
                mutationId = newId,
                mutatorId = parked.mutatorId,
                args = args,
                clientSequence = sequence,
                createdAtEpochMillis = createdAt,
                durableClientSequence = sequence,
            ),
        )
        return RequeuedDeadLetter(
            identity = identity,
            discarded = discarded,
            enqueued =
                MutationEnqueued(
                    mutationId = newId,
                    identity = identity.toEventIdentity(),
                    occurredAtEpochMillis = createdAt,
                    clientSequence = sequence,
                    mutatorId = parked.mutatorId,
                ),
        )
    }

    /** Removes the parked rows and advances the prefix over the removed sequence. */
    private fun removeDeadLetterIn(
        transaction: MutationJournalTransaction,
        clientSequence: Long,
        allocatedSequence: Long? = null,
    ): DeadLetterRemovalCommit {
        val intent = transaction.intents(clientId).single { it.clientSequence == clientSequence }
        val client = requireNotNull(transaction.client(clientId))
        transaction.removeParkedIntent(clientId, clientSequence)
        val gaps = retiredSequences.toMutableSet().apply { add(clientSequence) }
        var prefix = client.retiredThroughSequence
        while (gaps.remove(prefix + 1L)) prefix += 1L
        transaction.advanceClient(
            MutationClientRecord(
                recordVersion = client.recordVersion,
                clientId = client.clientId,
                lastAllocatedSequence = allocatedSequence ?: client.lastAllocatedSequence,
                retiredThroughSequence = prefix,
                serverConfirmedRetiredThroughSequence =
                    client.serverConfirmedRetiredThroughSequence,
                createdAt = client.createdAt,
            ),
        )
        return DeadLetterRemovalCommit(
            acceptedIdentity = KeyIdentity(intent.namespace, intent.canonicalId),
            retiredThroughSequence = prefix,
        )
    }

    /** Publishes the runtime half of a committed removal. Runs under [retirementPass]. */
    private fun publishDeadLetterRemovalLocked(
        mutationId: String,
        execution: MutationExecutionRecord,
        commit: DeadLetterRemovalCommit,
        requeuedAs: String?,
    ): MutationDiscarded {
        val identity =
            durableAttempts[mutationId]?.toEventIdentity()
                ?: commit.acceptedIdentity.toEventIdentity()
        deadLettersByMutationId.remove(mutationId)
        releaseEntryCaches(mutationId)
        retiredSequences += execution.clientSequence
        while (retiredSequences.remove(retiredThroughSequence + 1L)) {
            retiredThroughSequence += 1L
        }
        check(retiredThroughSequence == commit.retiredThroughSequence)
        return MutationDiscarded(
            mutationId = mutationId,
            identity = identity,
            occurredAtEpochMillis = wallClock.nowEpochMillis(),
            generation = execution.currentGeneration,
            requeuedAs = requeuedAs,
        )
    }

    internal fun projectAll(
        key: K,
        base: V?,
        adoption: SourceAdoption? = null,
    ): V? {
        val identity = key.identity()
        val tombstones = hydratedTombstones.toList()
        // Retirement removes journal membership before releasing its projection snapshot, and
        // before it advances the execution past EFFECTS_PENDING.
        val executions = durableExecutions.snapshot()
        val attempts = durableAttempts.snapshot()
        val acks = durableAcks.snapshot()
        val acknowledged = acknowledgedProjections.snapshot()
        val snapshot = journal.runtimeSnapshot()
        val entries = snapshot.entries[identity].orEmpty()
        val pending =
            orderedPending(identity, entries, snapshot.aliases, tombstones)
                .filterNot { entry ->
                    executions[entry.mutationId]?.phase == StoredExecutionPhase.EFFECTS_PENDING &&
                        savedIdentity(attempts[entry.mutationId], acks[entry.mutationId]) == identity
                }
        val head =
            pending.firstOrNull { entry ->
                adoption != null && acknowledged[entry.mutationId]?.adoption === adoption
            } ?: pending.firstOrNull { entry -> entry.mutationId in acknowledged }
        val headProjection = head?.let { acknowledged[it.mutationId] }
        var projected =
            if (headProjection == null || headProjection.adoption === adoption) {
                presenceOf(base)
            } else {
                try {
                    headProjection.readPending()
                } catch (_: Throwable) {
                    // Undecodable pending bytes cannot authorize replay against ambiguous residence.
                    return null
                }
            }
        for (entry in pending) {
            if (entry.mutationId != head?.mutationId) {
                projected = project(projected, entry).value
            }
        }
        return (projected as? MutationPresence.Present)?.value
    }

    /** The key whose source row receives an acknowledged result. A redirect names another key. */
    private fun savedIdentity(
        attempt: MutationAttemptRecord?,
        ack: MutationAckRecord?,
    ): KeyIdentity? {
        if (attempt == null || ack == null) return null
        return KeyIdentity(
            ack.canonicalTargetNamespace ?: attempt.effectiveNamespace,
            ack.canonicalTargetId ?: attempt.effectiveCanonicalId,
        )
    }

    // -----------------------------------------------------------------------------------------
    // Canonical alias routing doors used by the facade.
    // -----------------------------------------------------------------------------------------

    /** The terminal identity for [identity] under the active alias edges. */
    internal fun terminalIdentityOf(identity: KeyIdentity): KeyIdentity =
        aliasRouter.terminalOf(identity)

    /**
     * The mutation-owned stateful alias revision for [identity]. It advances synchronously
     * inside the NonCancellable retirement/activation handoff of a redirect whose source is
     * [identity]; a live facade stream re-resolves on a strictly newer value.
     */
    internal fun aliasRevision(identity: KeyIdentity): StateFlow<Long> =
        aliasRevisionSignal(identity)

    /**
     * The mutation-owned stateful resolution pulse for [identity]. It advances on alias
     * activation and on every explicit non-stream facade/drain resolution attempt-or-success;
     * a facade stream waiting after a resolver failure retries on a strictly newer value and a
     * stream's own attempt never advances it.
     */
    internal fun resolutionPulse(identity: KeyIdentity): StateFlow<Long> =
        resolutionPulseSignal(identity)

    internal fun emittedProjectionStamp(identity: KeyIdentity): StateFlow<Long> =
        emittedProjectionStampSignal(identity)

    internal fun appliedProjectionStamp(identity: KeyIdentity): StateFlow<Long> =
        appliedProjectionStampSignal(identity)

    internal suspend fun facadeSignalSnapshot(identity: KeyIdentity): FacadeSignalSnapshot =
        aliasPublicationMutex.withLock {
            val terminal = terminalIdentityOf(identity)
            val aliasRevisions = aliasRevisionSignal(terminal)
            val resolutionPulses = resolutionPulseSignal(terminal)
            FacadeSignalSnapshot(
                terminalIdentity = terminal,
                aliasRevisions = aliasRevisions,
                aliasRevisionBaseline = aliasRevisions.value,
                resolutionPulses = resolutionPulses,
                resolutionPulseBaseline = resolutionPulses.value,
                requiredProjectionStamp = emittedProjectionStampSignal(terminal).value,
                targetAppliedProjectionStamps = appliedProjectionStampSignal(terminal),
            )
        }

    /** Active subscriptions on [identity]'s resolution pulse; release-verification test door. */
    internal fun resolutionPulseSubscriptions(identity: KeyIdentity): Int =
        resolutionPulseSignal(identity).subscriptionCount.value

    /**
     * One terminal-identity resolution attempt for a facade entry point: the given
     * key IS the terminal key when no active alias redirects its identity — the resolver is
     * never consulted on that happy path. An aliased identity reuses the exact-pair-revalidated
     * live cache or reconstructs the terminal `K` through the retained resolver with
     * [requireResolvedKey]. This attempt never advances any signal; `CancellationException` is
     * always rethrown.
     */
    internal suspend fun resolveTerminalKey(key: K): TerminalKeyResolution<K> {
        ensureHydrated()
        val terminal = aliasRouter.terminalOf(key.identity())
        if (terminal == key.identity()) {
            return TerminalKeyResolution.Resolved(key, terminal)
        }
        cachedLiveKey(terminal)?.let { cached ->
            return TerminalKeyResolution.Resolved(cached, terminal)
        }
        val requested = MutationKeyIdentity(terminal.namespace, terminal.canonicalId)
        val resolved =
            try {
                keyResolver.resolve(requested)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                return TerminalKeyResolution.Failed(
                    identity = terminal,
                    detail = DRAIN_FAILURE_DETAIL_RESOLVER_THROW,
                    message =
                        failure.message
                            ?: "MutationKeyResolver threw without a message for " +
                                "(${terminal.namespace}, ${terminal.canonicalId}).",
                    cause = failure,
                )
            }
        return try {
            TerminalKeyResolution.Resolved(
                key =
                    requireResolvedKey(requested, resolved).also { validated ->
                        cacheLiveKey(terminal, validated)
                    },
                identity = terminal,
            )
        } catch (failure: IllegalStateException) {
            TerminalKeyResolution.Failed(
                identity = terminal,
                detail =
                    if (resolved == null) {
                        DRAIN_FAILURE_DETAIL_RESOLVER_NULL
                    } else {
                        DRAIN_FAILURE_DETAIL_IDENTITY_MISMATCH
                    },
                message = failure.message.orEmpty(),
                cause = null,
            )
        }
    }

    /**
     * The suspending-facade resolution door: one attempt, then the sanctioned
     * `StoreResults.exception(StoreResults.conversionError(message, cause), cause)` on failure.
     * The attempt-or-success advances the identity's resolution pulse so live streams waiting on
     * that identity wake and retry.
     */
    internal suspend fun requireTerminalKey(key: K): K {
        val resolution = resolveTerminalKey(key)
        bumpResolutionPulse(resolution.identity)
        return when (resolution) {
            is TerminalKeyResolution.Resolved -> resolution.key
            is TerminalKeyResolution.Failed ->
                throw StoreResults.exception(
                    StoreResults.conversionError(resolution.message, resolution.cause),
                    resolution.cause,
                )
        }
    }

    /**
     * The keyed-drain resolution door: a failed terminal resolution parks one owned durable
     * pre-ack head and returns normally. A codec-less engine, a missing head, or a later-owned head
     * preserves the normalized precursor carrier. The attempt-or-success advances the identity's
     * resolution pulse exactly like every non-stream facade attempt.
     */
    internal suspend fun drainKeyResolvedOrRecord(
        key: K,
        ensureOpen: () -> Unit = {},
    ) {
        var retainedFailure: RetainedOwnerFailure? = null
        try {
            ensureHydrated()
            drainTerminalKey(key, ensureOpen)
        } catch (failure: RetainedOwnerFailure) {
            // A read also fails when the store closes. Report that and skip the checkpoint.
            if (failure is RetryableReadFailure) ensureOpen()
            retainedFailure = failure
        }
        flushRetirementCheckpoint()
        retainedFailure?.let { failure -> throw failure.exposed }
    }

    /**
     * Selects the terminal identity under its leases and drains it. An aliased terminal without a
     * live key needs the resolver, so the pass releases every lease, resolves once, and selects
     * again.
     */
    private suspend fun drainTerminalKey(
        key: K,
        ensureOpen: () -> Unit,
    ) {
        val requestedIdentity = key.identity()
        var sequenceBound: Long? = null
        var lockIdentity = requestedIdentity
        var attempted: TerminalKeyResolution<K>? = null
        var resuming = false
        while (true) {
            var activeTerminal: KeyIdentity? = null
            var needsResolution = false
            var nextStep: DrainStep<K, V>? = null
            withDurableNamespaceLease(requestedIdentity, resuming) {
                val passBound =
                    sequenceBound
                        ?: mutations.withLock { nextMutationSequence }.also { sequenceBound = it }
                drainScheduler.withIdentity(lockIdentity) {
                    ensureOpen()
                    val terminal = aliasRouter.terminalOf(lockIdentity)
                    if (terminal != lockIdentity) {
                        activeTerminal = terminal
                        return@withIdentity
                    }

                    val liveKey =
                        if (lockIdentity == requestedIdentity) key else cachedLiveKey(lockIdentity)
                    val resolution = liveResolution(liveKey, lockIdentity) ?: attempted
                    if (resolution == null) {
                        needsResolution = true
                        return@withIdentity
                    }
                    if (resolution !== attempted) bumpResolutionPulse(lockIdentity)
                    when (resolution) {
                        is TerminalKeyResolution.Resolved -> {
                            nextStep =
                                drainIdentityLocked(
                                    cursor =
                                        DrainCursor(
                                            processingKey = resolution.key,
                                            lockKey = resolution.key,
                                        ),
                                    sequenceBound = passBound,
                                    overrideBackoff = true,
                                )
                        }
                        is TerminalKeyResolution.Failed -> {
                            val head =
                                nextEligibleHead(
                                    identity = resolution.identity,
                                    sequenceBound = passBound,
                                    overrideBackoff = true,
                                )
                            val entry = head?.entry
                            val phase = head?.phase
                            if (
                                durableJournal != null &&
                                entry != null &&
                                (phase ?: MutationExecutionPhase.UNPREPARED)
                                    .permitsPreAckParking(MutationFailureKind.IDENTITY)
                            ) {
                                parkDurablePreAck(
                                    identity = resolution.identity,
                                    entry = entry,
                                    kind = MutationFailureKind.IDENTITY,
                                    detail = resolution.detail,
                                    message = resolution.message,
                                )
                            } else {
                                // Keep the no-head/later-owned posture. Only an affected executable
                                // pre-ack row may create a durable terminal failure.
                                recordNormalizedFailure(
                                    kind = MutationFailureKind.IDENTITY,
                                    detail = DRAIN_FAILURE_DETAIL_KEYED_TERMINAL_UNRESOLVED,
                                    message = resolution.message,
                                )
                            }
                        }
                    }
                }
            }
            resuming = true
            val terminal = activeTerminal
            if (terminal != null) {
                lockIdentity = terminal
                attempted = null
                continue
            }
            if (needsResolution) {
                val resolution = resolveTerminalKey(key)
                bumpResolutionPulse(resolution.identity)
                lockIdentity = resolution.identity
                attempted = resolution
                continue
            }
            nextStep?.let { next ->
                drainFromStep(
                    requestedIdentity = requestedIdentity,
                    start = next,
                    capturedSequenceBound = sequenceBound,
                    overrideBackoff = true,
                    ensureOpen = ensureOpen,
                    resolveKey = ::resolveForDrain,
                )
            }
            return
        }
    }

    private fun aliasRevisionSignal(identity: KeyIdentity): MutableStateFlow<Long> =
        signalFor(aliasRevisionSignals, identity)

    private fun resolutionPulseSignal(identity: KeyIdentity): MutableStateFlow<Long> =
        signalFor(resolutionPulseSignals, identity)

    private fun emittedProjectionStampSignal(identity: KeyIdentity): MutableStateFlow<Long> =
        signalFor(emittedProjectionStampSignals, identity)

    private fun appliedProjectionStampSignal(identity: KeyIdentity): MutableStateFlow<Long> =
        signalFor(appliedProjectionStampSignals, identity)

    private fun signalFor(
        signals: MutableStateFlow<Map<KeyIdentity, MutableStateFlow<Long>>>,
        identity: KeyIdentity,
    ): MutableStateFlow<Long> {
        signals.value[identity]?.let { return it }
        val candidate = MutableStateFlow(0L)
        signals.update { current ->
            if (identity in current) current else current + (identity to candidate)
        }
        return checkNotNull(signals.value[identity])
    }

    private fun bumpResolutionPulse(identity: KeyIdentity) {
        resolutionPulseSignal(identity).update { revision -> revision + 1L }
    }

    private fun cachedLiveKey(identity: KeyIdentity): K? {
        val cached = liveKeys.value[identity] ?: return null
        if (
            cached.namespace.value == identity.namespace &&
            cached.canonicalId() == identity.canonicalId
        ) {
            return cached
        }
        liveKeys.update { current ->
            if (current[identity] === cached) current - identity else current
        }
        return null
    }

    private fun cacheLiveKey(
        identity: KeyIdentity,
        key: K,
    ) {
        check(
            key.namespace.value == identity.namespace &&
                key.canonicalId() == identity.canonicalId,
        ) {
            "Live key (${key.namespace.value}, ${key.canonicalId()}) does not match cache " +
                "identity (${identity.namespace}, ${identity.canonicalId})."
        }
        liveKeys.update { current -> current + (identity to key) }
    }

    private fun orderedPending(
        identity: KeyIdentity,
        entries: List<JournalEntry<V>>,
        aliases: Map<KeyIdentity, AliasEdge>,
        tombstones: List<MutationKeyTombstoneRecord>,
    ): List<JournalEntry<V>> =
        replayableEntries(identity, entries, aliases, tombstones)
            .sortedBy { entry -> entry.clientSequence }

    private fun replayableEntries(
        identity: KeyIdentity,
        entries: List<JournalEntry<V>>,
        aliases: Map<KeyIdentity, AliasEdge>,
        tombstones: List<MutationKeyTombstoneRecord>,
    ): List<JournalEntry<V>> {
        val terminal = terminalIdentity(identity, aliases)
        val watermark =
            tombstones
                .filter { tombstone ->
                    tombstone.createdByClientId == clientId &&
                        tombstone.state == MutationTombstoneState.ACTIVE &&
                        terminalIdentity(tombstone.identity(), aliases) == terminal
                }.maxOfOrNull { tombstone -> tombstone.createdBySequence }
                ?: return entries
        return entries.filter { entry -> entry.clientSequence > watermark }
    }

    private fun pendingRow(
        identity: KeyIdentity,
        entry: JournalEntry<V>,
    ): PendingIntent =
        PendingIntent(
            namespace = identity.namespace,
            canonicalId = identity.canonicalId,
            mutationId = entry.mutationId,
            mutatorId = entry.mutatorId,
            state = publicStateOf(entry.mutationId),
            attempt = completedAttempts[entry.mutationId] ?: 0,
            createdAtEpochMillis = entry.createdAtEpochMillis,
        )

    private fun publicStateOf(mutationId: String): MutationPendingState =
        (phases[mutationId] ?: MutationExecutionPhase.UNPREPARED).toPendingStateOrNull()
            // A journaled row can never be PARKED or RETIRED; PENDING is the total mapping's
            // only legal fallback for an unobserved phase.
            ?: MutationPendingState.PENDING

    /**
     * Wraps [liveKey] behind the interface type. Keep this in a function. If a caller creates the
     * resolved value inline and falls back to a captured variable, a debug build with
     * Kotlin/Native 2.3.20 or 2.3.21 takes a failed value in that variable for a resolved one.
     */
    private fun liveResolution(
        liveKey: K?,
        identity: KeyIdentity,
    ): TerminalKeyResolution<K>? =
        liveKey?.let { live -> TerminalKeyResolution.Resolved(live, identity) }

    /**
     * The exact-pair resolution for global drain. Cache hits are revalidated verbatim before
     * reuse; non-cancellation failures return a structured normalized carrier so the caller can
     * park an owned durable pre-ack head or preserve the in-memory precursor. The original
     * throwable is never persisted. `CancellationException` is always rethrown.
     */
    private suspend fun resolveForDrain(identity: KeyIdentity): TerminalKeyResolution<K> {
        cachedLiveKey(identity)?.let { cached ->
            return TerminalKeyResolution.Resolved(cached, identity)
        }
        val requested = MutationKeyIdentity(identity.namespace, identity.canonicalId)
        val resolved =
            try {
                keyResolver.resolve(requested)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                return TerminalKeyResolution.Failed(
                    identity = identity,
                    detail = DRAIN_FAILURE_DETAIL_RESOLVER_THROW,
                    message = failure.message ?: "MutationKeyResolver threw without a message.",
                    cause = failure,
                )
            }
        return try {
            TerminalKeyResolution.Resolved(
                key =
                    requireResolvedKey(requested, resolved).also { validated ->
                        cacheLiveKey(identity, validated)
                    },
                identity = identity,
            )
        } catch (failure: IllegalStateException) {
            TerminalKeyResolution.Failed(
                identity = identity,
                detail =
                    if (resolved == null) {
                        DRAIN_FAILURE_DETAIL_RESOLVER_NULL
                    } else {
                        DRAIN_FAILURE_DETAIL_IDENTITY_MISMATCH
                    },
                message = failure.message.orEmpty(),
                cause = null,
            )
        }
    }

    private fun recordNormalizedFailure(
        kind: MutationFailureKind,
        detail: String,
        message: String,
    ) {
        drainFailures +=
            sanitizedMutationFailure(
                kind = kind,
                detail = detail,
                message = message,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
            )
    }

    /**
     * Captures C8's causal owner order for one global pass. Namespaces that already have an
     * owner contribute only that owner's residence; their independent nonowners wait for the
     * next trigger even when the owner retires during this pass. Other namespaces retain the
     * journal's captured first-enqueue order.
     */
    private fun orderedGlobalDrainIdentities(
        captured: List<KeyIdentity>,
    ): List<KeyIdentity> {
        val owners = durableNamespaceOwners().values.sortedBy { owner -> owner.clientSequence }
        if (owners.isEmpty()) return captured
        val ownedNamespaces = owners.mapTo(mutableSetOf()) { owner -> owner.identity.namespace }
        return (owners.map { owner -> owner.identity } +
            captured.filter { identity -> identity.namespace !in ownedNamespaces })
            .distinct()
    }

    /**
     * Runs one durable namespace pass when its process lease is unowned or belongs to the same
     * effective identity. Same-effective contenders reserve and wait; distinct contenders return
     * without resolving consumer code or beginning transport. A pass that released the lease to
     * resolve a key sets [resuming] and waits for any holder, so that a contender which ran in
     * between cannot make it drop its remaining work. Durable ownership is rechecked after the
     * lease is acquired.
     */
    private suspend fun withDurableNamespaceLease(
        requestedIdentity: KeyIdentity,
        resuming: Boolean,
        block: suspend () -> Unit,
    ) {
        val durable = durableJournal
        if (durable == null) {
            block()
            return
        }
        namespaceDrainScheduler.tryWithNamespace(
            requestedIdentity = requestedIdentity,
            waitForAnyHolder = resuming,
            sameEffectiveIdentity = { leasedIdentity, contenderIdentity ->
                val aliases = durable.runtimeState.aliasesSnapshot()
                terminalIdentity(leasedIdentity, aliases) ==
                    terminalIdentity(contenderIdentity, aliases)
            },
        ) {
            val owner = durableNamespaceOwners()[requestedIdentity.namespace]
            if (
                owner != null &&
                owner.identity != aliasRouter.terminalOf(requestedIdentity)
            ) {
                return@tryWithNamespace
            }
            block()
        }
    }

    /** Derives the one owner per namespace exclusively from existing execution/attempt rows. */
    private fun durableNamespaceOwners(): Map<String, DurableNamespaceOwner> {
        if (durableJournal == null) return emptyMap()
        // Other passes can change both maps between two reads. After hydration, an owner's attempt
        // is stored before its execution and removed after it, so attempts read while the
        // executions stay the same include the attempt of every owner.
        var executions: Map<String, MutationExecutionRecord>
        var attempts: Map<String, MutationAttemptRecord>
        do {
            executions = durableExecutions.snapshot()
            attempts = durableAttempts.snapshot()
        } while (durableExecutions.snapshot() !== executions)
        val attemptsBySequence =
            attempts.values.associateBy { attempt -> attempt.clientSequence }
        val owners = linkedMapOf<String, DurableNamespaceOwner>()
        executions.values
            .asSequence()
            .filter { execution -> execution.ownsNamespaceAuthority() }
            .sortedBy { execution -> execution.clientSequence }
            .forEach { execution ->
                val attempt =
                    requireNotNull(attemptsBySequence[execution.clientSequence]) {
                        "Namespace authority owner ${execution.clientSequence} has no current " +
                            "attempt."
                    }
                val identity =
                    aliasRouter.terminalOf(
                        KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
                    )
                val owner =
                    DurableNamespaceOwner(
                        clientSequence = execution.clientSequence,
                        identity = identity,
                    )
                val previous = owners.put(attempt.effectiveNamespace, owner)
                check(previous == null) {
                    "Durable mutation journal has multiple authority owners for client " +
                        "'$clientId' namespace '${attempt.effectiveNamespace}': sequences " +
                        "${previous?.clientSequence} and ${execution.clientSequence}."
                }
            }
        return owners
    }

    /**
     * The keyed foreground pass. The base is captured once through the ordered loop; after each
     * in-pass adoption the acknowledged authoritative presence becomes the next entry's base and
     * its metadata is re-read from the retained bookkeeper, where confirmation has already been
     * recorded and therefore cannot lead the adopted value.
     *
     * Alias interaction: the pass drains the durable-client-sequence prefix that existed
     * when it started, selecting the lowest pending sequence at the CURRENT effective identity
     * each step. When a Present acknowledgement's redirect activates mid-pass, the pass re-homes
     * to the canonical key and continues the sequence-merged siblings there. An acknowledgement
     * that fails alias-protocol validation performs no adoption. A durable engine parks the intent
     * with one normalized `PROTOCOL` failure. An engine without a value codec returns it
     * to `READY`, counts the attempt, and halts this key's pass.
     */
    private suspend fun drainGlobalIdentity(
        initialIdentity: KeyIdentity,
        sequenceBound: Long,
        overrideBackoff: Boolean,
        ensureOpen: () -> Unit,
        resolveKey: suspend (KeyIdentity) -> TerminalKeyResolution<K>,
    ) {
        var lockIdentity = initialIdentity
        var selectedEntry: JournalEntry<V>? = null
        var selectedExecution: MutationExecutionRecord? = null
        var attempted: TerminalKeyResolution<K>? = null
        var resuming = false
        while (true) {
            var activeTerminal: KeyIdentity? = null
            var needsResolution = false
            var nextStep: DrainStep<K, V>? = null
            withDurableNamespaceLease(initialIdentity, resuming) {
                drainScheduler.withIdentity(lockIdentity) {
                    ensureOpen()
                    val terminal = aliasRouter.terminalOf(lockIdentity)
                    if (terminal != lockIdentity) {
                        activeTerminal = terminal
                        return@withIdentity
                    }

                    // Eligibility is checked while holding the effective-identity lease and
                    // before resolver work. The selected entry carries this pass's single jitter
                    // draw into the resolved path, unless another pass changed its execution while
                    // the resolver ran.
                    val head =
                        nextEligibleHead(
                            identity = lockIdentity,
                            sequenceBound = sequenceBound,
                            overrideBackoff = overrideBackoff,
                            initialEntry =
                                selectedEntry?.takeIf { selected ->
                                    durableExecutions[selected.mutationId] === selectedExecution
                                },
                        ) ?: return@withIdentity
                    val entry = head.entry
                    val resolution =
                        liveResolution(cachedLiveKey(lockIdentity), lockIdentity) ?: attempted
                    when (resolution) {
                        null -> {
                            selectedEntry = entry
                            selectedExecution = durableExecutions[entry.mutationId]
                            needsResolution = true
                        }
                        is TerminalKeyResolution.Resolved -> {
                            nextStep =
                                drainIdentityLocked(
                                    cursor =
                                        DrainCursor(
                                            processingKey = resolution.key,
                                            lockKey = resolution.key,
                                            entry = entry,
                                        ),
                                    sequenceBound = sequenceBound,
                                    overrideBackoff = overrideBackoff,
                                )
                        }
                        is TerminalKeyResolution.Failed -> {
                            if (
                                durableJournal != null &&
                                    head.phase.permitsPreAckParking(MutationFailureKind.IDENTITY)
                            ) {
                                parkDurablePreAck(
                                    identity = lockIdentity,
                                    entry = entry,
                                    kind = MutationFailureKind.IDENTITY,
                                    detail = resolution.detail,
                                    message = resolution.message,
                                )
                            } else {
                                // Preserve the codec-less precursor and later-owned refresh/post-ack
                                // posture while continuing independent identities.
                                recordNormalizedFailure(
                                    kind = MutationFailureKind.IDENTITY,
                                    detail = resolution.detail,
                                    message = resolution.message,
                                )
                            }
                        }
                    }
                }
            }
            resuming = true
            val terminal = activeTerminal
            if (terminal != null) {
                lockIdentity = terminal
                selectedEntry = null
                selectedExecution = null
                attempted = null
                continue
            }
            if (needsResolution) {
                attempted = resolveKey(lockIdentity)
                continue
            }
            nextStep?.let { next ->
                drainFromStep(
                    requestedIdentity = initialIdentity,
                    start = next,
                    capturedSequenceBound = sequenceBound,
                    overrideBackoff = overrideBackoff,
                    ensureOpen = ensureOpen,
                    resolveKey = resolveKey,
                )
            }
            return
        }
    }

    /**
     * Runs a pass from [start]. Each iteration holds the namespace lease and the ordered source
     * and target identity leases, and releases all of them before it calls [resolveKey], because
     * resolution is consumer code that may suspend or call drain. A durable post-ack owner
     * keeps its namespace authority while no lease is held. A null [capturedSequenceBound] is
     * captured under the first lease.
     */
    private suspend fun drainFromStep(
        requestedIdentity: KeyIdentity,
        start: DrainStep<K, V>,
        capturedSequenceBound: Long?,
        overrideBackoff: Boolean,
        ensureOpen: () -> Unit,
        resolveKey: suspend (KeyIdentity) -> TerminalKeyResolution<K>,
    ) {
        var sequenceBound = capturedSequenceBound
        var step = start
        // Only a cursor starts a pass. Every other step comes from one that already held the lease.
        var resuming = start !is DrainCursor
        while (true) {
            val cursor = cursorFor(step, requestedIdentity, resolveKey) ?: return
            var nextStep: DrainStep<K, V>? = null
            withDurableNamespaceLease(requestedIdentity, resuming) {
                val passBound =
                    sequenceBound
                        ?: mutations.withLock { nextMutationSequence }.also { sequenceBound = it }
                val processingIdentity = cursor.processingKey.identity()
                val lockIdentity = cursor.lockKey.identity()
                drainScheduler.withIdentities(setOf(processingIdentity, lockIdentity)) {
                    ensureOpen()
                    val terminal = aliasRouter.terminalOf(lockIdentity)
                    if (terminal != lockIdentity) {
                        nextStep = DrainRetarget(cursor, terminal)
                        return@withIdentities
                    }
                    var leasedCursor = cursor
                    if (processingIdentity != lockIdentity) {
                        val processingTerminal = aliasRouter.terminalOf(processingIdentity)
                        if (processingTerminal == lockIdentity) {
                            // Another continuation completed this source cursor while this pass held
                            // no lease. Continue the captured pass at the target suffix instead of
                            // replaying a retired source row.
                            leasedCursor =
                                DrainCursor(
                                    processingKey = cursor.lockKey,
                                    lockKey = cursor.lockKey,
                                )
                        } else if (processingTerminal != processingIdentity) {
                            nextStep = DrainRetarget(cursor, processingTerminal)
                            return@withIdentities
                        }
                    }
                    nextStep = drainIdentityLocked(leasedCursor, passBound, overrideBackoff)
                }
            }
            step = nextStep ?: return
            resuming = true
        }
    }

    /**
     * Resolves the keys that [step] needs. The caller holds no lease. Returns null when another
     * pass has already finished the post-ack work that needed an unresolvable key.
     */
    private suspend fun cursorFor(
        step: DrainStep<K, V>,
        requestedIdentity: KeyIdentity,
        resolveKey: suspend (KeyIdentity) -> TerminalKeyResolution<K>,
    ): DrainCursor<K, V>? =
        when (step) {
            is DrainCursor -> step
            is DrainRehome ->
                resolveDrainTarget(
                    targetIdentity = step.targetIdentity,
                    processingIdentity = step.processingKey.identity(),
                    postAckEntry = step.entry,
                    requestedIdentity = requestedIdentity,
                    resolveKey = resolveKey,
                )?.let { target ->
                    DrainCursor(
                        processingKey = step.processingKey,
                        lockKey = target,
                        entry = step.entry,
                    )
                }
            is DrainRetarget -> {
                val cursor = step.cursor
                resolveDrainTarget(
                    targetIdentity = step.targetIdentity,
                    processingIdentity = cursor.processingKey.identity(),
                    postAckEntry = cursor.entry,
                    requestedIdentity = requestedIdentity,
                    resolveKey = resolveKey,
                )?.let { target ->
                    if (cursor.processingKey.identity() == cursor.lockKey.identity()) {
                        DrainCursor(processingKey = target, lockKey = target)
                    } else {
                        DrainCursor(
                            processingKey = cursor.processingKey,
                            lockKey = target,
                            entry = cursor.entry,
                        )
                    }
                }
            }
            is DrainEffectTargets ->
                DrainCursor(
                    processingKey = step.processingKey,
                    lockKey = step.lockKey,
                    entry = step.entry,
                    effectTargets =
                        step.unresolved.associateWith { identity -> resolveKey(identity) },
                )
        }

    /**
     * Resolves the key of a canonical drain target. When a durable [postAckEntry] waits on the
     * target, a failed resolution records evidence for that owner under its leases.
     */
    private suspend fun resolveDrainTarget(
        targetIdentity: KeyIdentity,
        processingIdentity: KeyIdentity,
        postAckEntry: JournalEntry<V>?,
        requestedIdentity: KeyIdentity,
        resolveKey: suspend (KeyIdentity) -> TerminalKeyResolution<K>,
    ): K? {
        val terminal = aliasRouter.terminalOf(targetIdentity)
        cachedLiveKey(terminal)?.let { live -> return live }
        when (val resolution = resolveKey(terminal)) {
            is TerminalKeyResolution.Resolved -> return resolution.key
            is TerminalKeyResolution.Failed -> {
                cachedLiveKey(terminal)?.let { live -> return live }
                if (durableJournal == null || postAckEntry == null) {
                    resolution.cause?.let { throw it }
                    throw IllegalStateException(resolution.message)
                }
                withDurableNamespaceLease(requestedIdentity, resuming = true) {
                    drainScheduler.withIdentity(processingIdentity) {
                        when (durableExecutions[postAckEntry.mutationId]?.phase) {
                            StoredExecutionPhase.ACKED,
                            StoredExecutionPhase.EFFECTS_PENDING,
                            -> throwPostAckResolutionFailure(postAckEntry, resolution)
                            else -> Unit
                        }
                    }
                }
                return null
            }
        }
    }

    private suspend fun throwPostAckResolutionFailure(
        entry: JournalEntry<V>,
        resolution: TerminalKeyResolution.Failed,
    ): Nothing =
        throwPostAckFailureWithEvidence(
            primary =
                StoreResults.exception(
                    StoreResults.conversionError(resolution.message, resolution.cause),
                    resolution.cause,
                ),
            entry = entry,
            kind = MutationFailureKind.IDENTITY,
            detail = resolution.detail,
            message = resolution.message,
        )

    /** Drains under the caller's leases. A non-null result needs work outside them. */
    private suspend fun drainIdentityLocked(
        cursor: DrainCursor<K, V>,
        sequenceBound: Long,
        overrideBackoff: Boolean,
    ): DrainStep<K, V>? =
        if (durableJournal == null) {
            drainIdentityLegacy(
                key = cursor.processingKey,
                lockKey = cursor.lockKey,
                sequenceBound = sequenceBound,
                overrideBackoff = overrideBackoff,
                initialEntry = cursor.entry,
            )
        } else {
            var adopted: JournalEntry<V>? = null
            try {
                drainIdentityDurable(
                    key = cursor.processingKey,
                    lockKey = cursor.lockKey,
                    sequenceBound = sequenceBound,
                    overrideBackoff = overrideBackoff,
                    initialEntry = cursor.entry,
                    effectTargets = cursor.effectTargets,
                    onAdoption = { entry -> adopted = entry },
                )
            } finally {
                adopted?.let { entry -> signalUnretiredAdoption(entry) }
            }
        }

    /**
     * Refreshes the overlay of a saved write that this pass did not retire. A source row can arrive
     * before the phase advances, and only retirement signals the overlay after that.
     */
    private suspend fun signalUnretiredAdoption(entry: JournalEntry<V>) {
        if (durableExecutions[entry.mutationId]?.phase != StoredExecutionPhase.EFFECTS_PENDING) return
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        withContext(NonCancellable) {
            signalSink.emit(
                ProjectionRevisionKey(KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId)),
            )
        }
    }

    /** The path taken by direct, codec-less engine constructions in module tests. */
    private suspend fun drainIdentityLegacy(
        key: K,
        lockKey: K,
        sequenceBound: Long,
        overrideBackoff: Boolean,
        initialEntry: JournalEntry<V>?,
    ): DrainRehome<K, V>? {
        val lockIdentity = lockKey.identity()
        var currentKey = key
        // No durable owner protects an acknowledged entry here, so resume its adoption first.
        var entry =
            initialEntry?.takeIf { it.mutationId in legacyPendingPresentAcks.snapshot() }
                ?: nextEligibleHead(
                    identity = currentKey.identity(),
                    sequenceBound = sequenceBound,
                    overrideBackoff = overrideBackoff,
                    initialEntry = initialEntry,
                )?.entry
                ?: return null
        var captured: CapturedBase<V>? = null
        while (true) {
            val pendingAck = legacyPendingPresentAcks[entry.mutationId]
            if (pendingAck != null) {
                val terminalTarget = aliasRouter.terminalOf(pendingAck.targetKey.identity())
                if (terminalTarget != lockIdentity) {
                    return DrainRehome(
                        processingKey = pendingAck.sourceKey,
                        targetIdentity = terminalTarget,
                        entry = entry,
                    )
                }
                val normalizedPending =
                    if (lockKey === pendingAck.targetKey) {
                        pendingAck
                    } else {
                        LegacyPendingPresentAck(
                            sourceKey = pendingAck.sourceKey,
                            targetKey = lockKey,
                            authoritative = pendingAck.authoritative,
                            etag = pendingAck.etag,
                        ).also { normalized ->
                            legacyPendingPresentAcks[entry.mutationId] = normalized
                        }
                    }
                val adoption = resumeLegacyPresentAck(entry, normalizedPending)
                currentKey = adoption.effectiveKey
                val next =
                    nextEligibleHead(
                        currentKey.identity(),
                        sequenceBound,
                        overrideBackoff,
                    )?.entry ?: return null
                captured =
                    CapturedBase(
                        presence = MutationPresence.Present(adoption.adopted),
                        meta = snapshotMeta(bookkeeper.status(currentKey)?.meta),
                    )
                entry = next
                continue
            }

            val currentBase = captured ?: captureBase(currentKey).also { captured = it }
            val outcome = project(currentBase.presence, entry)
            if (!outcome.advanced) return null
            val mine = outcome.value
            if (!captureEffects(currentKey, entry)) return null
            val push =
                buildPush(
                    currentKey,
                    entry,
                    currentBase.presence,
                    mine,
                    currentBase.meta,
                )
            if (preparedAcknowledgements[entry.mutationId]?.idempotencyKey != push.idempotencyKey) {
                val pending = copiedPresence(mine)
                prepareAcknowledgement(currentKey, entry, push.idempotencyKey) { copiedPresence(pending) }
            }
            phases[entry.mutationId] = MutationExecutionPhase.INFLIGHT
            val ack =
                try {
                    server.push(push)
                } catch (failure: Throwable) {
                    // Transport cancellation is not failure: INFLIGHT stays intact and the next
                    // pass replays the same immutable generation. Only a non-cancellation
                    // failure records a completed-attempt fact and returns to READY.
                    if (failure is CancellationException) throw failure
                    completedAttempts[entry.mutationId] =
                        (completedAttempts[entry.mutationId] ?: 0) + 1
                    phases[entry.mutationId] = MutationExecutionPhase.READY
                    return null
                }
            when (ack) {
                is MutationPresentAck -> {
                    val staged =
                        stageLegacyPresentAck(currentKey, entry, push.idempotencyKey, ack)
                            ?: return null
                    withContext(NonCancellable) { signalChange(currentKey) }
                    val terminalTarget = aliasRouter.terminalOf(staged.targetKey.identity())
                    if (terminalTarget != lockIdentity) {
                        return DrainRehome(
                            processingKey = staged.sourceKey,
                            targetIdentity = terminalTarget,
                            entry = entry,
                        )
                    }
                    val normalizedStaged =
                        if (lockKey === staged.targetKey) {
                            staged
                        } else {
                            LegacyPendingPresentAck(
                                sourceKey = staged.sourceKey,
                                targetKey = lockKey,
                                authoritative = staged.authoritative,
                                etag = staged.etag,
                            ).also { normalized ->
                                legacyPendingPresentAcks[entry.mutationId] = normalized
                            }
                        }
                    val adoption = resumeLegacyPresentAck(entry, normalizedStaged)
                    currentKey = adoption.effectiveKey
                    val next =
                        nextEligibleHead(
                            currentKey.identity(),
                            sequenceBound,
                            overrideBackoff,
                        )?.entry ?: return null
                    captured =
                        CapturedBase(
                            presence = MutationPresence.Present(adoption.adopted),
                            meta = snapshotMeta(bookkeeper.status(currentKey)?.meta),
                        )
                    entry = next
                    continue
                }
                is MutationAbsentAck -> {
                    adoptAbsent(currentKey, entry)
                    captured = CapturedBase(MutationPresence.Absent, null)
                    entry =
                        nextEligibleHead(
                            currentKey.identity(),
                            sequenceBound,
                            overrideBackoff,
                        )?.entry ?: return null
                    continue
                }
            }
        }
    }

    /**
     * Durable foreground pass. Phase dispatch happens before any consumer callback: READY and
     * INFLIGHT replay their immutable attempt, ACKED resumes adoption, EFFECTS_PENDING resumes
     * only retirement finalization, and only UNPREPARED may capture/project/prepare a generation.
     */
    private suspend fun drainIdentityDurable(
        key: K,
        lockKey: K,
        sequenceBound: Long,
        overrideBackoff: Boolean,
        initialEntry: JournalEntry<V>?,
        effectTargets: Map<KeyIdentity, TerminalKeyResolution<K>>,
        onAdoption: (JournalEntry<V>) -> Unit,
    ): DrainStep<K, V>? {
        val lockIdentity = lockKey.identity()
        var currentKey = key
        var entryHint = initialEntry
        while (true) {
            val head =
                nextEligibleHead(
                    identity = currentKey.identity(),
                    sequenceBound = sequenceBound,
                    overrideBackoff = overrideBackoff,
                    initialEntry = entryHint,
                ) ?: return null
            val entry = head.entry
            val phase = head.phase
            entryHint = null
            val parkCandidate = preAckParkCandidates[entry.mutationId]
            if (parkCandidate != null) {
                // The candidate's failure kind determines which pre-ack phases may park.
                if (!phase.permitsPreAckParking(parkCandidate.kind)) return null
                parkDurablePreAck(
                    identity = currentKey.identity(),
                    entry = entry,
                    kind = parkCandidate.kind,
                    detail = parkCandidate.detail,
                    message = parkCandidate.message,
                )
                continue
            }
            if (entry.mutationId in codecBlockedMutationIds) {
                if (phase != MutationExecutionPhase.ACKED) return null
                if (!probeDurableAckCodec(entry)) {
                    emitAdoptionBlockedSignal(entry.mutationId)
                    return null
                }
                codecBlockedMutationIds.remove(entry.mutationId)
            }
            when (phase) {
                MutationExecutionPhase.UNPREPARED -> {
                    when (prepareDurableAttempt(currentKey, entry)) {
                        DurablePreparationOutcome.BLOCKED -> return null
                        DurablePreparationOutcome.PARKED -> continue
                        DurablePreparationOutcome.PREPARED -> Unit
                    }
                }

                MutationExecutionPhase.READY -> {
                    if (parkRedirectedAttempt(currentKey, entry)) continue
                    markDurableInflight(entry)
                }

                MutationExecutionPhase.INFLIGHT -> {
                    if (parkRedirectedAttempt(currentKey, entry)) continue
                }

                MutationExecutionPhase.REFRESH_REQUIRED -> {
                    val attempt = requireNotNull(durableAttempts[entry.mutationId])
                    when (resumeDurableConflict(currentKey, entry, attempt)) {
                        DurableConflictOutcome.RETRY_PREPARED -> markDurableInflight(entry)
                        DurableConflictOutcome.PARKED,
                        DurableConflictOutcome.RETIRED,
                        -> continue
                    }
                }

                MutationExecutionPhase.ACKED -> {
                    val effectiveIdentity = durableAckEffectiveIdentity(currentKey, entry)
                    if (effectiveIdentity != lockIdentity) {
                        return DrainRehome(
                            processingKey = currentKey,
                            targetIdentity = effectiveIdentity,
                            entry = entry,
                        )
                    }
                    val effectiveKey =
                        if (effectiveIdentity == currentKey.identity()) currentKey else lockKey
                    onAdoption(entry)
                    resumeDurableAck(currentKey, effectiveKey, entry)
                    entryHint = entry
                    continue
                }

                MutationExecutionPhase.EFFECTS_PENDING -> {
                    val effectiveIdentity = durableAckEffectiveIdentity(currentKey, entry)
                    if (effectiveIdentity != lockIdentity) {
                        return DrainRehome(
                            processingKey = currentKey,
                            targetIdentity = effectiveIdentity,
                            entry = entry,
                        )
                    }
                    val effectiveKey =
                        if (effectiveIdentity == currentKey.identity()) currentKey else lockKey
                    when (
                        val outcome =
                            resumeDurableEffectsPending(
                                key = currentKey,
                                effectiveKey = effectiveKey,
                                entry = entry,
                                effectTargets = effectTargets,
                            )
                    ) {
                        is DurableEffectsOutcome.Retired -> currentKey = outcome.effectiveKey
                        is DurableEffectsOutcome.Unresolved ->
                            return DrainEffectTargets(
                                processingKey = currentKey,
                                lockKey = lockKey,
                                entry = entry,
                                unresolved = outcome.identities,
                            )
                        DurableEffectsOutcome.Held -> return null
                    }
                    continue
                }

                MutationExecutionPhase.PARKED,
                MutationExecutionPhase.RETIRED,
                -> return null
            }

            val attempt = requireNotNull(durableAttempts[entry.mutationId])
            val presences = decodeAttemptOrPark(currentKey, entry, attempt) ?: continue
            val push = buildPushFromDurableAttempt(currentKey, entry, attempt, presences)
            prepareAcknowledgement(currentKey, entry, push.idempotencyKey) {
                attempt.decodeMine(checkNotNull(valueCodec))
            }
            val execution = requireNotNull(durableExecutions[entry.mutationId])
            // Completed durable attempts + 1; an INFLIGHT replay re-emits the same ordinal.
            eventBus.tryEmit(
                MutationAttempted(
                    mutationId = push.mutationId,
                    identity = push.identity,
                    occurredAtEpochMillis = wallClock.nowEpochMillis(),
                    generation = push.generation,
                    attempt = execution.attempt + 1,
                ),
            )
            val successBeforePush = latestSuccessOrNull(currentKey)
            val ack =
                try {
                    server.push(push)
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    if (failure is MutationRejectedException) {
                        parkRejectedPush(entry, attempt, failure)
                        continue
                    }
                    val conflict = failure.asConflict()
                    if (conflict == null) {
                        recordDurableTransportFailure(entry, failure)
                        return null
                    }
                    when (recordDurableConflict(entry, attempt, conflict)) {
                        DurableConflictReceiptOutcome.REFRESH_REQUIRED -> return null
                        DurableConflictReceiptOutcome.PARKED -> continue
                    }
                }
            when (ack) {
                is MutationPresentAck -> {
                    when (recordDurableAckReceipt(currentKey, entry, attempt, ack, successBeforePush)) {
                        DurableAckReceiptOutcome.ACKED -> Unit
                        DurableAckReceiptOutcome.PARKED -> continue
                    }
                }
                is MutationAbsentAck -> {
                    when (recordDurableAckReceipt(currentKey, entry, attempt, ack, successBeforePush)) {
                        DurableAckReceiptOutcome.ACKED -> Unit
                        DurableAckReceiptOutcome.PARKED -> continue
                    }
                }
            }
            // ACK persistence is the handoff point. Dispatching the persisted phase on the next
            // loop iteration either adopts under this lease or requests a canonical re-home.
            entryHint = entry
        }
    }

    /**
     * Prepares generation 1 and saves it as `INFLIGHT` in the same transaction, so the intent owns
     * its namespace from the moment its key is fixed. A prepared intent that owned nothing would let
     * another write redirect that key, and the saved attempt can't move to a new one.
     */
    private suspend fun prepareDurableAttempt(
        key: K,
        entry: JournalEntry<V>,
    ): DurablePreparationOutcome {
        val durable = requireNotNull(durableJournal)
        val captured =
            publishingReadFailure(
                entry = entry,
                kind = MutationFailureKind.PERSISTENCE,
                detail = DRAIN_FAILURE_DETAIL_BASE_READ,
                fallbackMessage = "Mutation base read failed without a message.",
                state = MutationPendingState.PENDING,
                generation = 0,
                identity = key.identity().toEventIdentity(),
            ) {
                captureBase(key)
            }
        val projected = project(captured.presence, entry)
        projected.failure?.let { failure ->
            parkDurablePreAck(
                identity = key.identity(),
                entry = entry,
                kind = MutationFailureKind.PROJECTION,
                detail = DRAIN_FAILURE_DETAIL_PROJECTION_THROW,
                message = failure.message ?: "Mutation projection failed without a message.",
            )
            return DurablePreparationOutcome.PARKED
        }
        if (!projected.advanced) return DurablePreparationOutcome.BLOCKED
        val preconditionMeta =
            when (
                val selection =
                    selectPreconditionMeta(
                        key = key,
                        entry = entry,
                        generation = 1,
                        base = captured.presence,
                        mine = projected.value,
                        capturedMeta = captured.meta,
                    )
            ) {
                is PreconditionSelection.Selected -> selection.meta
                is PreconditionSelection.CodecFailed -> {
                    parkPreparationCodecFailure(key, entry, selection.failure)
                    return DurablePreparationOutcome.PARKED
                }
                is PreconditionSelection.Failed -> {
                    parkDurableConflictFailure(
                        identity = key.identity(),
                        entry = entry,
                        detail = "selector-failed",
                        message =
                            selection.failure.message
                                ?: "Mutation precondition selector failed without a message.",
                    )
                    return DurablePreparationOutcome.PARKED
                }
            }
        val effects =
            when (val evaluated = evaluateEffectsOrFailure(key, entry)) {
                null -> return DurablePreparationOutcome.BLOCKED
                is EffectsEvaluation.Threw -> {
                    // A throwing stales function is terminal exactly like a throwing projector:
                    // the intent parks durably instead of silently blocking this key's FIFO.
                    parkDurablePreAck(
                        identity = key.identity(),
                        entry = entry,
                        kind = MutationFailureKind.PROJECTION,
                        detail = DRAIN_FAILURE_DETAIL_STALES_THROW,
                        message =
                            evaluated.failure.message
                                ?: "Mutation stales function failed without a message.",
                    )
                    return DurablePreparationOutcome.PARKED
                }
                is EffectsEvaluation.Effects -> evaluated.effects
            }
        val preparedAt = wallClock.nowEpochMillis()
        val encoded = encodeAttemptPresences(key, entry, captured.presence, projected.value)
            ?: return DurablePreparationOutcome.PARKED
        val attempt =
            buildDurableAttempt(
                key = key,
                entry = entry,
                generation = 1,
                base = captured.presence,
                mine = projected.value,
                preconditionMeta = preconditionMeta,
                preparedAt = preparedAt,
                encoded = encoded,
            )
        val storedEffects =
            effects.mapIndexed { index, effect ->
                StoredEffectRecord(
                    clientId = clientId,
                    clientSequence = entry.durableClientSequence,
                    effectIndex = index,
                    kind =
                        when (effect.kind) {
                            MutationEffectRecordKind.KEY -> MutationEffectKind.KEY
                            MutationEffectRecordKind.NAMESPACE -> MutationEffectKind.NAMESPACE
                        },
                    namespace = effect.namespace,
                    canonicalId = effect.canonicalId,
                    createdAt = preparedAt,
                    disposition = MutationEffectDisposition.PENDING,
                    completedAt = null,
                )
            }
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        val ready =
            previous.copyExecution(
                phase = StoredExecutionPhase.READY,
                currentGeneration = 1,
                attempt = 0,
                lastAttemptAt = null,
            )
        val inflight = ready.copyExecution(phase = StoredExecutionPhase.INFLIGHT)
        durable.storage.transaction { transaction ->
            transaction.insertAttempt(attempt)
            storedEffects.forEach(transaction::insertEffect)
            // The storage contract has no direct edge from UNPREPARED to INFLIGHT.
            transaction.advanceExecution(ready)
            transaction.advanceExecution(inflight)
        }
        effectSnapshots[entry.mutationId] = effects
        durableEffectRows[entry.mutationId] = storedEffects
        durableAttempts[entry.mutationId] = attempt
        acceptedIntentIdentities.remove(entry.mutationId)
        durableExecutions[entry.mutationId] = inflight
        phases[entry.mutationId] = MutationExecutionPhase.INFLIGHT
        completedAttempts[entry.mutationId] = 0
        return DurablePreparationOutcome.PREPARED
    }

    /** Selects and freezes metadata once for a newly prepared semantic generation. */
    private fun selectPreconditionMeta(
        key: K,
        entry: JournalEntry<V>,
        generation: Int,
        base: MutationPresence<V>,
        mine: MutationPresence<V>,
        capturedMeta: StoreMeta?,
    ): PreconditionSelection {
        val selector = conflicts?.precondition
            ?: return PreconditionSelection.Selected(snapshotMeta(capturedMeta))
        val copied =
            try {
                copiedPresence(base) to copiedPresence(mine)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                return PreconditionSelection.CodecFailed(failure)
            }
        val candidate =
            MutationPreconditionCandidate(
                identity = MutationKeyIdentity(key.namespace.value, key.canonicalId()),
                key = key,
                mutationId = entry.mutationId,
                generation = generation,
                base = copied.first,
                mine = copied.second,
                capturedMeta = snapshotMeta(capturedMeta),
            )
        return try {
            PreconditionSelection.Selected(snapshotMeta(selector(candidate)))
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            PreconditionSelection.Failed(failure)
        }
    }

    /** Builds one immutable attempt row; all consumer-owned values and metadata are copied. */
    private fun buildDurableAttempt(
        key: K,
        entry: JournalEntry<V>,
        generation: Int,
        base: MutationPresence<V>,
        mine: MutationPresence<V>,
        preconditionMeta: StoreMeta?,
        preparedAt: Long,
        encoded: Pair<ByteArray?, ByteArray?>,
    ): MutationAttemptRecord {
        return MutationAttemptRecord(
            clientId = clientId,
            clientSequence = entry.durableClientSequence,
            generation = generation,
            effectiveNamespace = key.namespace.value,
            effectiveCanonicalId = key.canonicalId(),
            valueCodecVersion = valueCodecVersion,
            basePresence = base.toPresenceState(),
            baseBlob = encoded.first,
            minePresence = mine.toPresenceState(),
            mineBlob = encoded.second,
            preconditionMetaPresent = preconditionMeta != null,
            preconditionWrittenAt = preconditionMeta?.writtenAtEpochMillis,
            preconditionEtag = preconditionMeta?.etag,
            advertisedRetiredThroughSequence = retiredThroughSequence,
            generationIdempotencyKey =
                "$clientId:${entry.durableClientSequence}:g$generation",
            preparedAt = preparedAt,
            conflictMetaPresent = null,
            conflictWrittenAt = null,
            conflictEtag = null,
            conflictReceivedAt = null,
        )
    }

    private suspend fun encodeAttemptPresences(
        key: K,
        entry: JournalEntry<V>,
        base: MutationPresence<V>,
        mine: MutationPresence<V>,
    ): Pair<ByteArray?, ByteArray?>? {
        val codec = checkNotNull(valueCodec)
        return try {
            base.encodePresentOrNull(codec) to mine.encodePresentOrNull(codec)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            parkPreparationCodecFailure(key, entry, failure)
            null
        }
    }

    private suspend fun parkPreparationCodecFailure(
        key: K,
        entry: JournalEntry<V>,
        failure: Throwable,
    ) {
        parkDurablePreAck(
            identity = key.identity(),
            entry = entry,
            kind = MutationFailureKind.CODEC,
            detail = "value-codec-preparation",
            message = failure.message ?: "Mutation value codec failed without a message.",
        )
    }

    /**
     * Decodes the stored base and pending value of [attempt], or parks the intent and returns null
     * when the codec throws. An attempt that hydration can't decode parks the same way on the next
     * drain.
     */
    private suspend fun decodeAttemptOrPark(
        key: K,
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
    ): Pair<MutationPresence<V>, MutationPresence<V>>? {
        val codec = checkNotNull(valueCodec)
        return try {
            attempt.decodeBase(codec) to attempt.decodeMine(codec)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            parkDurablePreAck(
                identity = key.identity(),
                entry = entry,
                kind = MutationFailureKind.CODEC,
                detail = FAILURE_DETAIL_VALUE_PRE_ACK,
                message = failure.message ?: "Mutation value codec failed without a message.",
            )
            null
        }
    }

    /**
     * Parks [entry] if its saved attempt names another key than [key], and returns whether it did.
     *
     * [prepareDurableAttempt] prevents this state for the writes of one client. Earlier versions
     * saved the prepared attempt and `INFLIGHT` in two transactions. If the process stopped between
     * them, another write could redirect the key. A store with another client ID on the same journal
     * can also redirect it. The attempt can't be sent for [key], because its values and
     * precondition belong to the old key.
     */
    private suspend fun parkRedirectedAttempt(
        key: K,
        entry: JournalEntry<V>,
    ): Boolean {
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        if (
            key.namespace.value == attempt.effectiveNamespace &&
            key.canonicalId() == attempt.effectiveCanonicalId
        ) {
            return false
        }
        parkDurablePreAck(
            identity = key.identity(),
            entry = entry,
            kind = MutationFailureKind.IDENTITY,
            detail = DRAIN_FAILURE_DETAIL_REDIRECTED_ATTEMPT,
            message =
                "The write was prepared for key '${attempt.effectiveCanonicalId}', which the server " +
                    "has since redirected to '${key.canonicalId()}'.",
        )
        return true
    }

    private suspend fun markDurableInflight(entry: JournalEntry<V>) {
        val durable = requireNotNull(durableJournal)
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        val inflight = previous.copyExecution(phase = StoredExecutionPhase.INFLIGHT)
        durable.storage.transaction { it.advanceExecution(inflight) }
        durableExecutions[entry.mutationId] = inflight
        phases[entry.mutationId] = MutationExecutionPhase.INFLIGHT
    }

    private suspend fun recordDurableTransportFailure(
        entry: JournalEntry<V>,
        failure: Throwable,
    ) {
        val durable = requireNotNull(durableJournal)
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        val occurredAt = wallClock.nowEpochMillis()
        val normalized =
            sanitizedMutationFailure(
                kind = MutationFailureKind.TRANSPORT,
                detail = "push-failed",
                message = failure.message ?: "Mutation transport failed without a message.",
                occurredAtEpochMillis = occurredAt,
            )
        val ready =
            previous.copyExecution(
                phase = StoredExecutionPhase.READY,
                attempt = previous.attempt + 1,
                lastAttemptAt = occurredAt,
            )
        durable.storage.transaction { transaction ->
            transaction.appendFailure(
                clientId = clientId,
                clientSequence = entry.durableClientSequence,
                generation = previous.currentGeneration,
                kind = normalized.kind,
                detail = normalized.detail,
                message = normalized.message,
                occurredAt = occurredAt,
            )
            transaction.advanceExecution(ready)
        }
        drainFailures += normalized
        durableExecutions[entry.mutationId] = ready
        phases[entry.mutationId] = MutationExecutionPhase.READY
        completedAttempts[entry.mutationId] = ready.attempt
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        eventBus.tryEmit(
            MutationFailed(
                mutationId = entry.mutationId,
                identity = attempt.toEventIdentity(),
                occurredAtEpochMillis = occurredAt,
                generation = ready.currentGeneration,
                state = MutationPendingState.PENDING,
                failure = normalized,
            ),
        )
    }

    /**
     * Records one completed server conflict. Ordinary receipts advance to REFRESH_REQUIRED with no
     * failure row. The trailing unchanged run is derived from immutable attempts after this
     * receipt is visible in the same transaction, and parks atomically on the third unchanged
     * pair.
     */
    private suspend fun recordDurableConflict(
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
        conflict: StoreError.Conflict,
    ): DurableConflictReceiptOutcome =
        withContext(NonCancellable) {
            val durable = requireNotNull(durableJournal)
            val previous = requireNotNull(durableExecutions[entry.mutationId])
            require(previous.phase == StoredExecutionPhase.INFLIGHT) {
                "A conflict receipt requires INFLIGHT, but was ${previous.phase}."
            }
            require(previous.currentGeneration == attempt.generation) {
                "A conflict receipt must target the current immutable generation."
            }

            val serverMeta = conflict.serverMeta
            val conflictMetaPresent = serverMeta != null
            val conflictWrittenAt = serverMeta?.writtenAtEpochMillis
            val conflictEtag = serverMeta?.etag
            val receivedAt = wallClock.nowEpochMillis()
            val receivedAttempt =
                attempt.withConflictReceipt(
                    conflictMetaPresent = conflictMetaPresent,
                    conflictWrittenAt = conflictWrittenAt,
                    conflictEtag = conflictEtag,
                    conflictReceivedAt = receivedAt,
                )
            val normalizedBoundFailure =
                sanitizedMutationFailure(
                    kind = MutationFailureKind.CONFLICT,
                    detail = "conflict-unchanged-bound",
                    message = conflict.message,
                    occurredAtEpochMillis = receivedAt,
                )

            val commit =
                durable.storage.transaction { transaction ->
                    transaction.recordConflictReceipt(receivedAttempt)
                    val trailingUnchanged =
                        transaction
                            .attempts(clientId)
                            .filter { candidate ->
                                candidate.clientSequence == entry.durableClientSequence &&
                                    candidate.generation <= receivedAttempt.generation
                            }
                            .asReversed()
                            .takeWhile { candidate ->
                                candidate.conflictMetaPresent != null &&
                                    candidate.conflictEtag == receivedAttempt.conflictEtag &&
                                    candidate.conflictWrittenAt == receivedAttempt.conflictWrittenAt
                            }.size
                    if (trailingUnchanged >= CONFLICT_UNCHANGED_BOUND) {
                        val failure =
                            transaction.appendFailure(
                                clientId = clientId,
                                clientSequence = entry.durableClientSequence,
                                generation = previous.currentGeneration,
                                kind = normalizedBoundFailure.kind,
                                detail = normalizedBoundFailure.detail,
                                message = normalizedBoundFailure.message,
                                occurredAt = receivedAt,
                            )
                        val parked =
                            previous.copyExecution(
                                phase = StoredExecutionPhase.PARKED,
                                attempt = previous.attempt + 1,
                                lastAttemptAt = receivedAt,
                                activeFailureId = failure.failureId,
                            )
                        transaction.advanceExecution(parked)
                        DurableConflictCommit(
                            attempt = receivedAttempt,
                            execution = parked,
                            failure = failure,
                        )
                    } else {
                        val refreshRequired =
                            previous.copyExecution(
                                phase = StoredExecutionPhase.REFRESH_REQUIRED,
                                attempt = previous.attempt + 1,
                                lastAttemptAt = receivedAt,
                            )
                        transaction.advanceExecution(refreshRequired)
                        DurableConflictCommit(
                            attempt = receivedAttempt,
                            execution = refreshRequired,
                            failure = null,
                        )
                    }
            }

            durableAttempts[entry.mutationId] = commit.attempt
            val conflictEvent =
                MutationConflictObserved(
                    mutationId = entry.mutationId,
                    identity = commit.attempt.toEventIdentity(),
                    occurredAtEpochMillis = checkNotNull(commit.attempt.conflictReceivedAt),
                    generation = commit.attempt.generation,
                    serverMeta = commit.attempt.conflictMetaOrNull(),
                )
            val parkedFailure = commit.failure
            if (parkedFailure == null) {
                durableExecutions[entry.mutationId] = commit.execution
                phases[entry.mutationId] = MutationExecutionPhase.REFRESH_REQUIRED
                completedAttempts[entry.mutationId] = commit.execution.attempt
                eventBus.tryEmit(conflictEvent)
                DurableConflictReceiptOutcome.REFRESH_REQUIRED
            } else {
                eventBus.tryEmit(conflictEvent)
                publishDurablePark(
                    identity = KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
                    entry = entry,
                    commit = DurableParkCommit(parkedFailure, commit.execution),
                )
                DurableConflictReceiptOutcome.PARKED
            }
        }

    /**
     * A conflict MustBeFresh read is a completion barrier only. `theirs` is recaptured afterward
     * by the same `status -> LocalOnly` algorithm. StoreError.Missing means authoritative Absent,
     * unless a clear overlapped the read; see [readConflictTheirs]. Any other barrier or recapture
     * failure is published and preserves the phase, generation, and backoff state for a later pass.
     * A merged value that the codec can't copy does the same. If a merge is registered and the codec
     * can't copy `theirs` for it, the intent parks instead.
     */
    private suspend fun resumeDurableConflict(
        key: K,
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
    ): DurableConflictOutcome {
        val recaptured = readConflictTheirs(key, entry, attempt)
        val (base, mine) =
            decodeAttemptOrPark(key, entry, attempt) ?: return DurableConflictOutcome.PARKED
        val merge = conflicts?.merge
        if (merge == null) {
            // Nothing reads the value without a merge, so the server wins even if the codec can't
            // copy the value.
            retireDurableServerWins(
                identity = KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
                entry = entry,
            )
            return DurableConflictOutcome.RETIRED
        }
        // The merge gets its own copy, so it can't change the value that a retry stores as its base.
        val (theirs, mergeInput) =
            try {
                val copied = copiedPresence(recaptured.presence)
                CapturedBase(copied, recaptured.meta) to copiedPresence(copied)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                parkDurablePreAck(
                    identity = key.identity(),
                    entry = entry,
                    kind = MutationFailureKind.CODEC,
                    detail = DRAIN_FAILURE_DETAIL_CONFLICT_SERVER_VALUE,
                    message = failure.message ?: "Mutation value codec failed without a message.",
                )
                return DurableConflictOutcome.PARKED
            }
        val resolution: MutationConflictResolution<V> =
            try {
                merge(base, mine, mergeInput)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                parkDurableConflictFailure(
                    identity = KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
                    entry = entry,
                    detail = "merge-failed",
                    message = failure.message ?: "Mutation conflict merge failed without a message.",
                )
                return DurableConflictOutcome.PARKED
            }
        return when (resolution) {
            is MutationConflictResolution.Retry -> {
                val merged =
                    publishingReadFailure(
                        entry = entry,
                        kind = MutationFailureKind.CODEC,
                        detail = DRAIN_FAILURE_DETAIL_CONFLICT_MERGED_VALUE,
                        fallbackMessage = "Mutation value codec failed without a message.",
                        state = MutationPendingState.REFRESHING,
                        generation = attempt.generation,
                        identity = attempt.toEventIdentity(),
                    ) {
                        copiedPresence(resolution.value)
                    }
                when (
                    prepareDurableRetryAttempt(
                        key = key,
                        entry = entry,
                        previousAttempt = attempt,
                        theirs = theirs,
                        mine = merged,
                    )
                ) {
                    DurablePreparationOutcome.PREPARED -> DurableConflictOutcome.RETRY_PREPARED
                    DurablePreparationOutcome.PARKED -> DurableConflictOutcome.PARKED
                    DurablePreparationOutcome.BLOCKED -> error("A conflict retry cannot be blocked.")
                }
            }

            MutationConflictResolution.ServerWins -> {
                retireDurableServerWins(
                    identity = KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
                    entry = entry,
                )
                DurableConflictOutcome.RETIRED
            }
        }
    }

    /**
     * Reads the server value for a merge policy. A read that found no value while a clear overlapped
     * it runs again, because the clear can have discarded a value that the server has, or left an
     * old row in storage. After [MAX_CONFLICT_THEIRS_READS] such reads the refresh fails, and a
     * later pass starts over. Without a merge policy nothing uses the value, so one read is enough.
     */
    private suspend fun readConflictTheirs(
        key: K,
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
    ): CapturedBase<V> {
        val needsServerValue = conflicts?.merge != null
        repeat(MAX_CONFLICT_THEIRS_READS) {
            val theirs =
                clearTracker.reading(key.identity()) { clearOverlapped ->
                    val refreshed =
                        retainingConflictRefreshOwner(entry, attempt, DRAIN_FAILURE_DETAIL_CONFLICT_REFRESH) {
                            completesFreshnessBarrier(key)
                        }
                    if (needsServerValue && !refreshed && clearOverlapped()) {
                        null
                    } else {
                        retainingConflictRefreshOwner(
                            entry,
                            attempt,
                            DRAIN_FAILURE_DETAIL_CONFLICT_RECAPTURE,
                        ) {
                            captureBase(key)
                        }.takeUnless {
                            needsServerValue &&
                                it.presence is MutationPresence.Absent &&
                                clearOverlapped()
                        }
                    }
                }
            if (theirs != null) return theirs
        }
        return retainingConflictRefreshOwner(entry, attempt, DRAIN_FAILURE_DETAIL_CONFLICT_REFRESH) {
            throw StoreResults.exception(
                StoreResults.freshnessUnsatisfiable(
                    "MustBeFresh could not read the server value for conflicted key " +
                        "'${key.namespace.value}/${key.canonicalId()}', because clears overlapped " +
                        "$MAX_CONFLICT_THEIRS_READS reads. The write stays queued. Drain again " +
                        "after the clears finish.",
                ),
            )
        }
    }

    /** Returns false when the barrier read found no value; every other failure propagates. */
    private suspend fun completesFreshnessBarrier(key: K): Boolean =
        try {
            freshnessBarrier(key)
            true
        } catch (failure: StoreException) {
            if (failure.error !is StoreError.Missing) throw failure
            false
        }

    /** Reads for a REFRESH_REQUIRED owner under [publishingReadFailure]. */
    private suspend fun <R> retainingConflictRefreshOwner(
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
        detail: String,
        refresh: suspend () -> R,
    ): R =
        publishingReadFailure(
            entry = entry,
            kind = MutationFailureKind.TRANSPORT,
            detail = detail,
            fallbackMessage = "Mutation conflict refresh failed without a message.",
            state = MutationPendingState.REFRESHING,
            generation = attempt.generation,
            identity = attempt.toEventIdentity(),
            read = refresh,
        )

    /**
     * Publishes a [read] failure other than a cancellation and leaves every durable fact of [entry]
     * unchanged, so a later pass runs the read again. Copying a merged value counts as a read.
     */
    private suspend fun <R> publishingReadFailure(
        entry: JournalEntry<V>,
        kind: MutationFailureKind,
        detail: String,
        fallbackMessage: String,
        state: MutationPendingState,
        generation: Int,
        identity: MutationKeyIdentity,
        read: suspend () -> R,
    ): R =
        try {
            read()
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            val occurredAt = wallClock.nowEpochMillis()
            val normalized =
                sanitizedMutationFailure(
                    kind = kind,
                    detail = detail,
                    message = failure.message ?: fallbackMessage,
                    occurredAtEpochMillis = occurredAt,
                )
            drainFailures += normalized
            eventBus.tryEmit(
                MutationFailed(
                    mutationId = entry.mutationId,
                    identity = identity,
                    occurredAtEpochMillis = occurredAt,
                    generation = generation,
                    state = state,
                    failure = normalized,
                ),
            )
            throw RetryableReadFailure(failure)
        }

    /** Persists g+1 and READY atomically before the caller may mark it INFLIGHT or send it. */
    private suspend fun prepareDurableRetryAttempt(
        key: K,
        entry: JournalEntry<V>,
        previousAttempt: MutationAttemptRecord,
        theirs: CapturedBase<V>,
        mine: MutationPresence<V>,
    ): DurablePreparationOutcome {
        require(
            key.namespace.value == previousAttempt.effectiveNamespace &&
                key.canonicalId() == previousAttempt.effectiveCanonicalId,
        ) { "A conflict retry cannot change the durable effective identity." }
        val generation = previousAttempt.generation + 1
        val preconditionMeta =
            when (
                val selection =
                    selectPreconditionMeta(
                        key = key,
                        entry = entry,
                        generation = generation,
                        base = theirs.presence,
                        mine = mine,
                        capturedMeta = theirs.meta,
                    )
            ) {
                is PreconditionSelection.Selected -> selection.meta
                is PreconditionSelection.CodecFailed -> {
                    parkPreparationCodecFailure(key, entry, selection.failure)
                    return DurablePreparationOutcome.PARKED
                }
                is PreconditionSelection.Failed -> {
                    parkDurableConflictFailure(
                        identity =
                            KeyIdentity(
                                previousAttempt.effectiveNamespace,
                                previousAttempt.effectiveCanonicalId,
                            ),
                        entry = entry,
                        detail = "selector-failed",
                        message =
                            selection.failure.message
                                ?: "Mutation precondition selector failed without a message.",
                    )
                    return DurablePreparationOutcome.PARKED
                }
            }
        val preparedAt = wallClock.nowEpochMillis()
        val encoded = encodeAttemptPresences(key, entry, theirs.presence, mine)
            ?: return DurablePreparationOutcome.PARKED
        val nextAttempt =
            buildDurableAttempt(
                key = key,
                entry = entry,
                generation = generation,
                base = theirs.presence,
                mine = mine,
                preconditionMeta = preconditionMeta,
                preparedAt = preparedAt,
                encoded = encoded,
            )
        val durable = requireNotNull(durableJournal)
        val previousExecution = requireNotNull(durableExecutions[entry.mutationId])
        require(
            previousExecution.phase == StoredExecutionPhase.REFRESH_REQUIRED &&
                previousExecution.currentGeneration == previousAttempt.generation,
        ) { "A conflict retry requires the current REFRESH_REQUIRED generation." }
        val ready =
            previousExecution.copyExecution(
                phase = StoredExecutionPhase.READY,
                currentGeneration = generation,
                attempt = 0,
                lastAttemptAt = null,
            )
        durable.storage.transaction { transaction ->
            transaction.insertAttempt(nextAttempt)
            transaction.advanceExecution(ready)
        }
        durableAttempts[entry.mutationId] = nextAttempt
        durableExecutions[entry.mutationId] = ready
        phases[entry.mutationId] = MutationExecutionPhase.READY
        completedAttempts[entry.mutationId] = 0
        return DurablePreparationOutcome.PREPARED
    }

    /**
     * Rows 4a/4b: atomically records one normalized pre-ack failure and makes it the terminal
     * PARKED reason, then removes the row from executable projection and publishes that rebase as
     * one cancellation-safe accepted-state handoff.
     */
    private suspend fun parkDurablePreAck(
        identity: KeyIdentity,
        entry: JournalEntry<V>,
        kind: MutationFailureKind,
        detail: String,
        message: String,
    ) {
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        require(previous.phase.toEnginePhase().permitsPreAckParking(kind)) {
            "Pre-ack failure $kind may not park ${entry.mutationId} from ${previous.phase}."
        }
        if (previous.phase == StoredExecutionPhase.INFLIGHT) {
            require(kind == MutationFailureKind.IDENTITY || kind == MutationFailureKind.CODEC) {
                "An abandoned INFLIGHT replay may preserve attempt facts only for IDENTITY/CODEC."
            }
        }
        parkDurableFailure(identity, entry, previous, kind, detail, message)
    }

    /** Selector and merge failures retain their conflict-owned phase guard. */
    private suspend fun parkDurableConflictFailure(
        identity: KeyIdentity,
        entry: JournalEntry<V>,
        detail: String,
        message: String,
    ) {
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        require(
            previous.phase == StoredExecutionPhase.UNPREPARED ||
                previous.phase == StoredExecutionPhase.REFRESH_REQUIRED,
        ) {
            "A selector/merge conflict may park only from UNPREPARED or REFRESH_REQUIRED; " +
                "${entry.mutationId} was ${previous.phase}."
        }
        parkDurableFailure(
            identity = identity,
            entry = entry,
            previous = previous,
            kind = MutationFailureKind.CONFLICT,
            detail = detail,
            message = message,
        )
    }

    private suspend fun parkDurableFailure(
        identity: KeyIdentity,
        entry: JournalEntry<V>,
        previous: MutationExecutionRecord,
        kind: MutationFailureKind,
        detail: String,
        message: String,
    ) {
        val durable = requireNotNull(durableJournal)
        val occurredAt = wallClock.nowEpochMillis()
        val normalized =
            sanitizedMutationFailure(
                kind = kind,
                detail = detail,
                message = message,
                occurredAtEpochMillis = occurredAt,
            )

        withContext(NonCancellable) {
            val commit =
                durable.storage.transaction { transaction ->
                    val failure =
                        transaction.appendFailure(
                            clientId = clientId,
                            clientSequence = entry.durableClientSequence,
                            generation = previous.currentGeneration,
                            kind = normalized.kind,
                            detail = normalized.detail,
                            message = normalized.message,
                            occurredAt = occurredAt,
                        )
                    val parked =
                        previous.copyExecution(
                            phase = StoredExecutionPhase.PARKED,
                            activeFailureId = failure.failureId,
                        )
                    transaction.advanceExecution(parked)
                    DurableParkCommit(failure = failure, execution = parked)
                }
            publishDurablePark(identity, entry, commit)
        }
    }

    /**
     * Publishes the runtime half of a committed PARKED accepted-state handoff. A dead letter can be
     * removed as soon as it is visible. A removal takes [retirementPass], so holding it here keeps
     * the removal and its event after the state change and [MutationParked]. The overlay signal
     * comes last, outside the lock, because a slow collector can suspend it.
     */
    private suspend fun publishDurablePark(
        identity: KeyIdentity,
        entry: JournalEntry<V>,
        commit: DurableParkCommit,
    ) {
        val publicFailure = commit.failure.toPublicFailure()
        retirementPass.withLock {
            val attempt = durableAttempts[entry.mutationId]
            durableExecutions[entry.mutationId] = commit.execution
            phases[entry.mutationId] = MutationExecutionPhase.PARKED
            completedAttempts[entry.mutationId] = commit.execution.attempt
            drainFailures += publicFailure
            deadLettersByMutationId[entry.mutationId] =
                DeadLetter(
                    namespace = identity.namespace,
                    canonicalId = identity.canonicalId,
                    mutationId = entry.mutationId,
                    mutatorId = entry.mutatorId,
                    generation = commit.execution.currentGeneration,
                    attempts = commit.execution.attempt,
                    failure = publicFailure,
                    parkedAtEpochMillis = commit.failure.occurredAt,
                    acceptance = acceptanceOf(commit.failure, attempt),
                )
            preAckParkCandidates.remove(entry.mutationId)
            codecBlockedMutationIds.remove(entry.mutationId)
            journal.retire(identity, entry.mutationId)
            releaseAcknowledgement(entry.mutationId)
            val eventIdentity =
                attempt?.toEventIdentity()
                    ?: requireNotNull(acceptedIntentIdentities[entry.mutationId]).toEventIdentity()
            eventBus.tryEmit(
                MutationParked(
                    mutationId = entry.mutationId,
                    identity = eventIdentity,
                    occurredAtEpochMillis = commit.failure.occurredAt,
                    generation = commit.execution.currentGeneration,
                    failure = publicFailure,
                ),
            )
            acceptedIntentIdentities.remove(entry.mutationId)
        }
        signalSink.emit(ProjectionRevisionKey(identity))
    }

    private fun buildPushFromDurableAttempt(
        key: K,
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
        presences: Pair<MutationPresence<V>, MutationPresence<V>>,
    ): MutationPush<K, V> {
        require(key.namespace.value == attempt.effectiveNamespace) {
            "Resolved mutation key namespace does not match durable attempt identity."
        }
        require(key.canonicalId() == attempt.effectiveCanonicalId) {
            "Resolved mutation key canonical id does not match durable attempt identity."
        }
        return MutationPush(
            identity = MutationKeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
            key = key,
            clientId = clientId,
            clientSequence = entry.durableClientSequence,
            retiredThroughSequence = attempt.advertisedRetiredThroughSequence,
            mutationId = entry.mutationId,
            generation = attempt.generation,
            idempotencyKey = attempt.generationIdempotencyKey,
            valueCodecVersion = attempt.valueCodecVersion,
            base = presences.first,
            mine = presences.second,
            baseMeta = attempt.preconditionMetaOrNull(),
        )
    }

    /**
     * Validates one acknowledgement target and persists the complete ACKED receipt while the
     * source lease is held. The engine-local target receipt is deliberately remembered before
     * persistence: a rolled-back first receipt still pins an exact-generation retry target. An
     * acknowledged value that the codec can't encode has no receipt, so the intent parks.
     */
    private suspend fun recordDurableAckReceipt(
        key: K,
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
        ack: MutationAck<K, V>,
        successBeforePush: LatestSuccess?,
    ): DurableAckReceiptOutcome {
        // Watch before anything suspends, so that a fetch which starts from now on is known to be newer.
        val acknowledgedKey = (ack as? MutationPresentAck)?.canonicalKey ?: key
        val target = aliasRouter.terminalOf(acknowledgedKey.identity())
        watchForNewerFetch(
            mutationId = entry.mutationId,
            generation = attempt.generation,
            target = target,
            successBeforePush = successBeforePush.takeIf { target == key.identity() },
        )
        val receipt:
            Pair<DurableAckReceiptDecision.Reject?, MutationAcknowledged?> =
            durableAckAdmission.withLock {
                val decision =
                    mutations.withLock {
                        decideDurableAckReceipt(entry, attempt, ack)
                    }
                when (decision) {
                    is DurableAckReceiptDecision.Commit -> {
                        val authoritativeBlob =
                            try {
                                encodeAcknowledgedValue(ack)
                            } catch (failure: Throwable) {
                                if (failure is CancellationException) throw failure
                                return@withLock rejectUnencodableAck(attempt, decision, failure) to null
                            }
                        val record =
                            recordDurableAck(
                                entry = entry,
                                attempt = attempt,
                                ack = ack,
                                authoritativeBlob = authoritativeBlob,
                                aliasAdmission = decision.aliasAdmission,
                            )
                        if (ack is MutationPresentAck) {
                            ack.canonicalKey?.let { canonical ->
                                cacheLiveKey(canonical.identity(), canonical)
                            }
                        }
                        clearDurableAckTargetReceipt(decision)
                        null to
                            MutationAcknowledged(
                                mutationId = entry.mutationId,
                                identity = attempt.toEventIdentity(),
                                occurredAtEpochMillis = record.receivedAt,
                                generation = record.generation,
                                presence = record.authoritativePresence,
                            )
                    }
                    is DurableAckReceiptDecision.Reject -> decision to null
                }
            }
        val rejection = receipt.first
        if (rejection == null) {
            eventBus.tryEmit(checkNotNull(receipt.second))
            return DurableAckReceiptOutcome.ACKED
        }

        // Rejections never retain the ack admission gate across persistence or publication.
        // A rejection is terminal, because a retry can't change the server's answer. No ack row is
        // written, the durable phase never becomes ACKED, and the store doesn't push the accepted
        // generation again. Without the park, the intent would return to READY under backoff
        // forever.
        parkCompletedAttempt(
            identity = rejection.source,
            entry = entry,
            kind = rejection.kind,
            detail = rejection.detail,
            message = rejection.message,
        )
        clearDurableAckTargetReceipt(rejection)
        return DurableAckReceiptOutcome.PARKED
    }

    private fun encodeAcknowledgedValue(ack: MutationAck<K, V>): ByteArray? =
        when (ack) {
            is MutationPresentAck -> checkNotNull(valueCodec).encodeCopied(ack.authoritative)
            is MutationAbsentAck -> null
        }

    private fun rejectUnencodableAck(
        attempt: MutationAttemptRecord,
        decision: DurableAckReceiptDecision.Commit,
        failure: Throwable,
    ): DurableAckReceiptDecision.Reject =
        DurableAckReceiptDecision.Reject(
            source = KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
            kind = MutationFailureKind.CODEC,
            detail = DRAIN_FAILURE_DETAIL_ACK_ENCODE,
            message =
                "The server acknowledged the write, but the value codec can't encode the " +
                    "acknowledged value: ${failure.message ?: "no message"}",
            idempotencyKey = decision.idempotencyKey,
            pinnedTarget = decision.pinnedTarget,
        )

    /** Admission and the process-local replay pin are the only work done under [mutations]. */
    private suspend fun decideDurableAckReceipt(
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
        ack: MutationAck<K, V>,
    ): DurableAckReceiptDecision {
        val source = KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId)
        val idempotencyKey = attempt.generationIdempotencyKey
        val admission =
            when (ack) {
                is MutationPresentAck ->
                    aliasRouter.admit(
                        source = source,
                        claimed = ack.canonicalKey?.identity(),
                        idempotencyKey = idempotencyKey,
                        createdByClientId = clientId,
                        createdBySequence = entry.durableClientSequence,
                        createdAt = wallClock.nowEpochMillis(),
                    )
                is MutationAbsentAck -> null
            }
        if (admission is AliasAdmission.Rejected) {
            return DurableAckReceiptDecision.Reject(
                source = source,
                kind = MutationFailureKind.PROTOCOL,
                detail = admission.detail,
                message = admission.message,
                idempotencyKey = idempotencyKey,
                pinnedTarget = ackEffectiveTargetsByIdempotencyKey[idempotencyKey],
            )
        }
        val admitted = admission as? AliasAdmission.Admitted
        val effectiveTarget = admitted?.effectiveTarget ?: source
        val previousTarget = ackEffectiveTargetsByIdempotencyKey[idempotencyKey]
        if (previousTarget != null && previousTarget != effectiveTarget) {
            return DurableAckReceiptDecision.Reject(
                source = source,
                kind = MutationFailureKind.PROTOCOL,
                detail = ALIAS_FAILURE_DETAIL_RETRY_TARGET_MISMATCH,
                message =
                    "Retry of idempotency key '$idempotencyKey' acknowledged canonical " +
                        "target (${effectiveTarget.namespace}, " +
                        "${effectiveTarget.canonicalId}) but " +
                        "(${previousTarget.namespace}, ${previousTarget.canonicalId}) " +
                        "was previously acknowledged.",
                idempotencyKey = idempotencyKey,
                pinnedTarget = previousTarget,
            )
        }
        ackEffectiveTargetsByIdempotencyKey[idempotencyKey] = effectiveTarget
        return DurableAckReceiptDecision.Commit(
            aliasAdmission = admitted,
            idempotencyKey = idempotencyKey,
            pinnedTarget = effectiveTarget,
        )
    }

    /** A terminal receipt outcome cannot retain the process-local replay pin. */
    private suspend fun clearDurableAckTargetReceipt(decision: DurableAckReceiptDecision) {
        val pinnedTarget = decision.pinnedTarget ?: return
        withContext(NonCancellable) {
            mutations.withLock {
                if (
                    ackEffectiveTargetsByIdempotencyKey[decision.idempotencyKey] == pinnedTarget
                ) {
                    ackEffectiveTargetsByIdempotencyKey.remove(decision.idempotencyKey)
                }
            }
        }
    }

    /** A refusal is terminal, because the server would refuse every later attempt too. */
    private suspend fun parkRejectedPush(
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
        rejection: MutationRejectedException,
    ) {
        parkCompletedAttempt(
            identity = KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId),
            entry = entry,
            kind = MutationFailureKind.REJECTED,
            detail = DRAIN_FAILURE_DETAIL_PUSH_REJECTED,
            message =
                rejection.message?.lineSequence()?.firstOrNull(String::isNotBlank)
                    ?: "The server refused the write without a message.",
        )
    }

    /** The failure and the completed INFLIGHT attempt park atomically. */
    private suspend fun parkCompletedAttempt(
        identity: KeyIdentity,
        entry: JournalEntry<V>,
        kind: MutationFailureKind,
        detail: String,
        message: String,
    ) {
        val durable = requireNotNull(durableJournal)
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        require(previous.phase == StoredExecutionPhase.INFLIGHT) {
            "Parking a completed attempt requires INFLIGHT, but was ${previous.phase}."
        }
        val occurredAt = wallClock.nowEpochMillis()
        val normalized =
            sanitizedMutationFailure(
                kind = kind,
                detail = detail,
                message = message,
                occurredAtEpochMillis = occurredAt,
            )
        withContext(NonCancellable) {
            val commit =
                durable.storage.transaction { transaction ->
                    val failure =
                        transaction.appendFailure(
                            clientId = clientId,
                            clientSequence = entry.durableClientSequence,
                            generation = previous.currentGeneration,
                            kind = normalized.kind,
                            detail = normalized.detail,
                            message = normalized.message,
                            occurredAt = occurredAt,
                        )
                    val parked =
                        previous.copyExecution(
                            phase = StoredExecutionPhase.PARKED,
                            attempt = previous.attempt + 1,
                            lastAttemptAt = occurredAt,
                            activeFailureId = failure.failureId,
                        )
                    transaction.advanceExecution(parked)
                    DurableParkCommit(failure = failure, execution = parked)
                }
            publishDurablePark(identity, entry, commit)
        }
    }

    private suspend fun recordDurableAck(
        entry: JournalEntry<V>,
        attempt: MutationAttemptRecord,
        ack: MutationAck<K, V>,
        authoritativeBlob: ByteArray?,
        aliasAdmission: AliasAdmission.Admitted?,
    ): MutationAckRecord {
        val durable = requireNotNull(durableJournal)
        val receivedAt = wallClock.nowEpochMillis()
        val record =
            when (ack) {
                is MutationPresentAck ->
                    MutationAckRecord(
                        clientId,
                        entry.durableClientSequence,
                        attempt.generation,
                        MutationPresenceState.PRESENT,
                        authoritativeBlob,
                        valueCodecVersion,
                        ack.etag,
                        ack.canonicalKey?.namespace?.value,
                        ack.canonicalKey?.canonicalId(),
                        receivedAt,
                    )
                is MutationAbsentAck ->
                    MutationAckRecord(
                        clientId,
                        entry.durableClientSequence,
                        attempt.generation,
                        MutationPresenceState.ABSENT,
                        null,
                        valueCodecVersion,
                        ack.etag,
                        null,
                        null,
                        receivedAt,
                    )
            }
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        val acknowledged =
            previous.copyExecution(
                phase = StoredExecutionPhase.ACKED,
                attempt = previous.attempt + 1,
                lastAttemptAt = receivedAt,
            )
        val tombstone =
            if (ack is MutationAbsentAck) {
                MutationKeyTombstoneRecord(
                    namespace = attempt.effectiveNamespace,
                    canonicalId = attempt.effectiveCanonicalId,
                    createdByClientId = clientId,
                    createdBySequence = entry.durableClientSequence,
                    state = MutationTombstoneState.PENDING,
                    createdAt = receivedAt,
                    activatedAt = null,
                    supersededByClientId = null,
                    supersededBySequence = null,
                    supersededAt = null,
                )
            } else {
                null
            }
        durable.storage.transaction { transaction ->
            aliasAdmission?.pendingRecord?.let(transaction::insertAlias)
            tombstone?.let(transaction::insertTombstone)
            transaction.insertAck(record)
            transaction.advanceExecution(acknowledged)
        }
        if (aliasAdmission != null) {
            publishDurableAliasAdmission(aliasAdmission)
        }
        if (ack is MutationPresentAck) {
            acknowledgedProjections[entry.mutationId] =
                requireNotNull(preparedAcknowledgements[entry.mutationId])
        }
        durableAcks[entry.mutationId] = record
        durableExecutions[entry.mutationId] = acknowledged
        phases[entry.mutationId] = MutationExecutionPhase.ACKED
        completedAttempts[entry.mutationId] = acknowledged.attempt
        tombstone?.let { hydratedTombstones += it }
        if (ack is MutationPresentAck) {
            withContext(NonCancellable) {
                signalSink.emit(
                    ProjectionRevisionKey(KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId)),
                )
            }
        }
        return record
    }

    /** Publishes only the pending edge; durable retry receipts are owned by the engine map. */
    private fun publishDurableAliasAdmission(admission: AliasAdmission.Admitted) {
        val durable = requireNotNull(durableJournal)
        durable.runtimeState.updateAliases { edges ->
            admission.pendingRecord?.let { record ->
                edges +
                    (KeyIdentity(record.sourceNamespace, record.sourceCanonicalId) to
                        checkNotNull(admission.redirect))
            } ?: edges
        }
    }

    private fun durableAckEffectiveIdentity(
        key: K,
        entry: JournalEntry<V>,
    ): KeyIdentity {
        val ack = requireNotNull(durableAcks[entry.mutationId])
        return if (
            ack.authoritativePresence == MutationPresenceState.PRESENT &&
            ack.canonicalTargetNamespace != null
        ) {
            aliasRouter.terminalOf(
                KeyIdentity(
                    ack.canonicalTargetNamespace,
                    checkNotNull(ack.canonicalTargetId),
                ),
            )
        } else {
            key.identity()
        }
    }

    /** Probes a hydration-blocked ACKED value without duplicating CODEC evidence. */
    private fun probeDurableAckCodec(entry: JournalEntry<V>): Boolean {
        val ack = requireNotNull(durableAcks[entry.mutationId])
        if (ack.authoritativePresence == MutationPresenceState.ABSENT) return true
        return try {
            checkNotNull(valueCodec).decodeCopied(
                ack.valueCodecVersion,
                checkNotNull(ack.authoritativeBlob),
            )
            true
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            false
        }
    }

    /**
     * Publishes the recurring advisory signal for a post-ack codec wedge, once per blocked drain
     * pass. The execution stays ACKED — retaining an old decoder remains a consumer obligation —
     * and no generation is re-pushed; the durable CODEC evidence row stays queryable through
     * drain-failure inspection.
     */
    private fun emitAdoptionBlockedSignal(mutationId: String) {
        val attempt = requireNotNull(durableAttempts[mutationId])
        val occurredAt = wallClock.nowEpochMillis()
        eventBus.tryEmit(
            MutationFailed(
                mutationId = mutationId,
                identity = attempt.toEventIdentity(),
                occurredAtEpochMillis = occurredAt,
                generation = requireNotNull(durableExecutions[mutationId]).currentGeneration,
                state = MutationPendingState.ADOPTING,
                failure =
                    sanitizedMutationFailure(
                        kind = MutationFailureKind.CODEC,
                        detail = HYDRATION_FAILURE_DETAIL_VALUE_ACKED,
                        message =
                            "Acknowledged value bytes are not decodable by any retained codec " +
                                "version; adoption is held without a re-push.",
                        occurredAtEpochMillis = occurredAt,
                    ),
            ),
        )
    }

    /**
     * Records that a fetch of [key] starts to read the server. The baseline is the latest success at
     * that time, so that a later success shows that this fetch, or one after it, was saved.
     */
    internal suspend fun onFetchStarted(key: K) {
        val identity = key.identity()
        while (true) {
            // Mark the watches first. Until the baseline is known, a drain can't tell whether the
            // answer of this fetch was saved.
            val started = NewerFetch(successAtStart = null)
            adoptionWatches.update { watches ->
                watches.mapValues { (_, watch) ->
                    if (watch.target == identity && watch.newerFetch?.successAtStart == null) {
                        watch.copy(newerFetch = started)
                    } else {
                        watch
                    }
                }
            }
            if (adoptionWatches.value.values.none { watch -> watch.newerFetch === started }) return
            // Core lets a fetch start while the answer of an older one is still being saved. The
            // success of the older one has to be part of the baseline.
            if (!awaitRunningSave(key)) return
            val success = latestSuccessOrNull(key) ?: return
            adoptionWatches.update { watches ->
                watches.mapValues { (_, watch) ->
                    if (watch.newerFetch === started) {
                        watch.copy(newerFetch = NewerFetch(success))
                    } else {
                        watch
                    }
                }
            }
            // The server can have answered another write in the meantime. Look again.
        }
    }

    /**
     * Watches [target], which no active alias redirects, for fetches that start after the server's
     * answer. If the store could not record the answer, it sends the same generation again and gets
     * the same answer, so a fetch that started after the first answer stays newer.
     */
    private fun watchForNewerFetch(
        mutationId: String,
        generation: Int,
        target: KeyIdentity,
        successBeforePush: LatestSuccess?,
    ) {
        adoptionWatches.update { watches ->
            val current = watches[mutationId]
            if (current?.target == target && current.generation == generation) {
                watches
            } else {
                watches + (mutationId to AdoptionWatch(target, generation, successBeforePush))
            }
        }
    }

    /**
     * Returns whether the store saved the answer of a fetch that started after the server's answer.
     * Null means that it can't tell. That includes a success since the push of a fetch that started
     * before the server's answer arrived. That fetch can have read the server before the write.
     *
     * Once such a fetch has started, a success that was removed counts as saved too. The fetch found
     * the key deleted, or the app cleared the key. There is no row then, and the next read fetches.
     */
    private suspend fun savedNewerFetch(
        key: K,
        entry: JournalEntry<V>,
    ): Boolean? {
        if (!awaitRunningSave(key)) return null
        val watch = adoptionWatches.value[entry.mutationId] ?: return null
        if (watch.target != key.identity()) return null
        val newerFetch = watch.newerFetch
        val before =
            (if (newerFetch == null) watch.successBeforePush else newerFetch.successAtStart)
                ?: return null
        val now = latestSuccessOrNull(key) ?: return null
        val isSuccessChanged = now != before
        return if (newerFetch == null) false.takeUnless { isSuccessChanged } else true.takeIf { isSuccessChanged }
    }

    /** Waits until no save of [key] runs. Returns false if that is unknown. */
    private suspend fun awaitRunningSave(key: K): Boolean =
        try {
            // Capturing freshness takes the key's write lock.
            handle.captureFreshness(key)
            true
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            false
        }

    /** The latest success that the bookkeeper has for [key], or null if it can't be read. */
    private suspend fun latestSuccessOrNull(key: K): LatestSuccess? =
        try {
            LatestSuccess(bookkeeper.status(key)?.lastSuccessSequence)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            null
        }

    /**
     * Adopts one acknowledged presence and advances its owner to EFFECTS_PENDING.
     *
     * The result must not replace a newer value, so adoption does not save it if [savedNewerFetch]
     * is true. If that is unknown, adoption saves the result without freshness evidence, which marks
     * the key stale. If an earlier attempt already saved the result, only the journal step is
     * repeated.
     */
    private suspend fun resumeDurableAck(
        key: K,
        effectiveKey: K,
        entry: JournalEntry<V>,
    ) {
        val ack = requireNotNull(durableAcks[entry.mutationId])
        val targetKey =
            when (ack.authoritativePresence) {
                MutationPresenceState.PRESENT -> effectiveKey
                MutationPresenceState.ABSENT -> key
            }
        val savedNewerFetch = savedNewerFetch(targetKey, entry)
        val watch =
            adoptionWatches.value[entry.mutationId]?.takeIf { candidate ->
                candidate.target == targetKey.identity()
            }
        if (
            savedNewerFetch == true ||
            watch?.resultSaved == true ||
            (watch?.attempted == true && isAdoptionCommitted(entry))
        ) {
            persistDurableEffectsPending(entry)
            return
        }
        val authoritative =
            when (ack.authoritativePresence) {
                MutationPresenceState.PRESENT -> decodeAcknowledgedValue(entry, ack)
                MutationPresenceState.ABSENT -> null
            }
        val prepared =
            if (authoritative == null) null else requireNotNull(acknowledgedProjections[entry.mutationId])
        val freshnessEvidence = if (savedNewerFetch == false) prepared?.freshnessEvidence else null
        val advance = acknowledgementJournal?.let { journal -> AdoptionAdvance(entry, journal) }
        updateWatch(entry) { current -> current.copy(attempted = true) }
        try {
            when {
                advance != null ->
                    handle.commitAcknowledgement(
                        key = targetKey,
                        value = authoritative,
                        etag = ack.etag,
                        freshnessEvidence = freshnessEvidence,
                        adoption = prepared?.adoption,
                        transaction = advance,
                    )
                authoritative == null -> absentAdoption(targetKey)
                else ->
                    handle.applyAcknowledgement(
                        targetKey,
                        authoritative,
                        ack.etag,
                        freshnessEvidence,
                        checkNotNull(prepared).adoption,
                    )
            }
        } catch (failure: Throwable) {
            val journalFailure = advance?.failure
            if (journalFailure is AlreadyAdoptedException) {
                publishDurableEffectsPending(entry, journalFailure.saved)
                return
            }
            if (failure is CancellationException) throw failure
            if (journalFailure != null) throw retryablePostAckFailure(entry, journalFailure)
            throwPostAckFailureWithEvidence(
                primary = failure,
                entry = entry,
                kind = MutationFailureKind.ADOPTION,
                detail = "adoption-failed",
                message = failure.message ?: "Mutation adoption failed without a message.",
            )
        }
        if (advance == null) {
            updateWatch(entry) { current ->
                current.copy(resultSaved = current.target == targetKey.identity())
            }
            persistDurableEffectsPending(entry)
        }
    }

    private fun updateWatch(
        entry: JournalEntry<V>,
        change: (AdoptionWatch) -> AdoptionWatch,
    ) {
        adoptionWatches.update { watches ->
            val watch = watches[entry.mutationId] ?: return@update watches
            watches + (entry.mutationId to change(watch))
        }
    }

    /**
     * Returns whether the transaction of a failed attempt committed. A commit can succeed and still
     * throw, for example from a query listener.
     */
    private suspend fun isAdoptionCommitted(entry: JournalEntry<V>): Boolean {
        if (acknowledgementJournal == null) return false
        val durable = requireNotNull(durableJournal)
        return retryablePostAckPersistence(entry) {
            durable.storage.transaction { transaction ->
                transaction.executions(clientId).single { execution ->
                    execution.clientSequence == entry.durableClientSequence
                }.phase == StoredExecutionPhase.EFFECTS_PENDING
            }
        }
    }

    private suspend fun decodeAcknowledgedValue(
        entry: JournalEntry<V>,
        ack: MutationAckRecord,
    ): V =
        try {
            checkNotNull(valueCodec).decodeCopied(
                ack.valueCodecVersion,
                checkNotNull(ack.authoritativeBlob),
            )
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            throwPostAckFailureWithEvidence(
                primary = failure,
                entry = entry,
                kind = MutationFailureKind.CODEC,
                detail = HYDRATION_FAILURE_DETAIL_VALUE_ACKED,
                message =
                    failure.message ?: "Acknowledged value decoding failed without a message.",
            )
        }

    /**
     * Advances [entry] to EFFECTS_PENDING in the transaction that saves its acknowledged value.
     *
     * A commit can succeed and still throw, for example from a query listener. The next attempt then
     * finds EFFECTS_PENDING saved while memory still says ACKED. It rolls back with
     * [AlreadyAdoptedException], so the acknowledged value cannot replace a newer one.
     */
    private inner class AdoptionAdvance(
        private val entry: JournalEntry<V>,
        private val journal: AcknowledgementJournal,
    ) : AcknowledgementTransaction {
        private val advanced = adoptedExecution(entry)

        var failure: Throwable? = null
            private set

        override fun write() {
            try {
                journal.join { transaction ->
                    val saved =
                        transaction.executions(clientId).single { execution ->
                            execution.clientSequence == entry.durableClientSequence
                        }
                    if (saved.phase == StoredExecutionPhase.EFFECTS_PENDING) {
                        throw AlreadyAdoptedException(saved)
                    }
                    check(saved.phase == StoredExecutionPhase.ACKED) {
                        "Durable adoption advance requires a saved ACKED, but was ${saved.phase}."
                    }
                    transaction.advanceExecution(advanced)
                }
            } catch (failure: Throwable) {
                this.failure = failure
                throw failure
            }
        }

        override fun onCommitted() = publishDurableEffectsPending(entry, advanced)
    }

    private class AlreadyAdoptedException(
        val saved: MutationExecutionRecord,
    ) : RuntimeException("The acknowledged value was already saved.")

    /**
     * Executes one stable pending-effect snapshot before attempting retirement finalization. No
     * effect runs until every key target has a live key or an entry in [effectTargets].
     */
    private suspend fun resumeDurableEffectsPending(
        key: K,
        effectiveKey: K,
        entry: JournalEntry<V>,
        effectTargets: Map<KeyIdentity, TerminalKeyResolution<K>>,
    ): DurableEffectsOutcome<K> {
        val pendingEffects =
            durableEffectRows[entry.mutationId]
                .orEmpty()
                .filter { effect -> effect.disposition == MutationEffectDisposition.PENDING }
                .sortedBy { effect -> effect.effectIndex }
        val unresolved = linkedSetOf<KeyIdentity>()
        for (effect in pendingEffects) {
            if (effect.kind != MutationEffectKind.KEY) continue
            val target = effectTargetIdentity(effect, entry)
            if (effectTargetResolution(target, effectTargets) == null) unresolved += target
        }
        if (unresolved.isNotEmpty()) return DurableEffectsOutcome.Unresolved(unresolved)
        var firstFailure: RetryablePostAckFailure? = null
        for (effect in pendingEffects) {
            try {
                when (effect.kind) {
                    MutationEffectKind.KEY -> {
                        val target = effectTargetIdentity(effect, entry)
                        when (val resolution = effectTargetResolution(target, effectTargets)) {
                            null -> {
                                // An alias activation moved the target after the check above.
                                unresolved += target
                                continue
                            }
                            is TerminalKeyResolution.Failed ->
                                throwPostAckResolutionFailure(entry, resolution)
                            is TerminalKeyResolution.Resolved ->
                                executeDurableEffectTarget(entry) {
                                    handle.markStale(resolution.key)
                                }
                        }
                    }

                    MutationEffectKind.NAMESPACE ->
                        executeDurableEffectTarget(entry) {
                            namespaceInvalidation(StoreNamespace(effect.namespace))
                        }
                }
                persistDurableEffectApplied(entry, effect)
            } catch (failure: RetryablePostAckFailure) {
                val retained = firstFailure
                if (retained == null) {
                    firstFailure = failure
                } else if (retained.exposed !== failure.exposed) {
                    retained.exposed.addSuppressed(failure.exposed)
                }
            }
        }
        firstFailure?.let { failure -> throw failure }
        if (unresolved.isNotEmpty()) return DurableEffectsOutcome.Unresolved(unresolved)
        val retired =
            if (effectiveKey.identity() == key.identity()) {
                finalizeDurableRetirement(key, entry)
            } else {
                finalizeDurableAliasRetirement(key, effectiveKey, entry)
            }
        return if (retired) {
            DurableEffectsOutcome.Retired(effectiveKey)
        } else {
            DurableEffectsOutcome.Held
        }
    }

    private fun effectTargetResolution(
        target: KeyIdentity,
        effectTargets: Map<KeyIdentity, TerminalKeyResolution<K>>,
    ): TerminalKeyResolution<K>? =
        cachedLiveKey(target)?.let { live -> TerminalKeyResolution.Resolved(live, target) }
            ?: effectTargets[target]

    /** Active routing plus this acknowledgement's private PENDING redirect for effect work. */
    private fun effectTargetIdentity(
        effect: StoredEffectRecord,
        entry: JournalEntry<V>,
    ): KeyIdentity {
        val declared = KeyIdentity(effect.namespace, checkNotNull(effect.canonicalId))
        val activeTerminal = aliasRouter.terminalOf(declared)
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        val acknowledgementSource =
            KeyIdentity(attempt.effectiveNamespace, attempt.effectiveCanonicalId)
        if (activeTerminal != acknowledgementSource) return activeTerminal
        val pending = aliasRouter.edgeFor(acknowledgementSource)
        return if (
            pending != null &&
            pending.state == AliasEdgeState.PENDING &&
            pending.createdByClientId == clientId &&
            pending.createdBySequence == entry.durableClientSequence
        ) {
            aliasRouter.terminalOf(pending.target)
        } else {
            activeTerminal
        }
    }

    /** Target failures stay replayable and surface through Store's sanctioned persistence form. */
    private suspend fun executeDurableEffectTarget(
        entry: JournalEntry<V>,
        target: suspend () -> Unit,
    ) {
        try {
            target()
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            val message = failure.message ?: "Mutation effect target failed without a message."
            val primary =
                if (failure is StoreException) {
                    failure
                } else {
                    StoreResults.exception(
                        StoreResults.persistenceError(message, failure),
                        failure,
                    )
                }
            throwPostAckFailureWithEvidence(
                primary = primary,
                entry = entry,
                kind = MutationFailureKind.EFFECT,
                detail = "effect-target-failed",
                message = message,
            )
        }
    }

    /** Marks one externally completed effect APPLIED; cache publication follows commit. */
    private suspend fun persistDurableEffectApplied(
        entry: JournalEntry<V>,
        effect: StoredEffectRecord,
    ) {
        val durable = requireNotNull(durableJournal)
        val applied = effect.appliedAt(wallClock.nowEpochMillis())
        retryablePostAckPersistence(entry) {
            durable.storage.transaction { transaction ->
                transaction.advanceEffect(applied)
            }
        }
        durableEffectRows[entry.mutationId] =
            durableEffectRows[entry.mutationId]
                .orEmpty()
                .map { current ->
                    if (current.effectIndex == applied.effectIndex) applied else current
                }
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        eventBus.tryEmit(
            MutationEffectApplied(
                mutationId = entry.mutationId,
                identity = attempt.toEventIdentity(),
                occurredAtEpochMillis = checkNotNull(applied.completedAt),
                generation = attempt.generation,
                effectIndex = applied.effectIndex,
            ),
        )
    }

    /** Evidence failure is secondary; only cancellation may replace the triggering failure. */
    private suspend fun throwPostAckFailureWithEvidence(
        primary: Throwable,
        entry: JournalEntry<V>,
        kind: MutationFailureKind,
        detail: String,
        message: String,
    ): Nothing {
        try {
            appendPostAckEvidence(entry, kind, detail, message)
        } catch (evidenceFailure: Throwable) {
            if (evidenceFailure is CancellationException) throw evidenceFailure
            if (evidenceFailure !== primary) primary.addSuppressed(evidenceFailure)
        }
        throw retryablePostAckFailure(entry, primary)
    }

    /** Marks only a known external or persistence failure at a retained post-ack owner. */
    private fun retryablePostAckFailure(
        entry: JournalEntry<V>,
        exposed: Throwable,
    ): RetryablePostAckFailure {
        if (exposed is CancellationException) throw exposed
        if (exposed is RetryablePostAckFailure) throw exposed
        val execution = requireNotNull(durableExecutions[entry.mutationId])
        require(
            execution.phase == StoredExecutionPhase.ACKED ||
                execution.phase == StoredExecutionPhase.EFFECTS_PENDING,
        ) {
            "Retryable post-ack failure requires ACKED or EFFECTS_PENDING, but was " +
                "${execution.phase}."
        }
        require(execution.activeFailureId == null) {
            "Retryable post-ack failure cannot retain an active parked failure."
        }
        return RetryablePostAckFailure(exposed)
    }

    /** Wraps only the storage transaction, never postcommit publication or invariants around it. */
    private suspend fun <R> retryablePostAckPersistence(
        entry: JournalEntry<V>,
        transaction: suspend () -> R,
    ): R =
        try {
            transaction()
        } catch (failure: NonRetryablePostAckInvariantFailure) {
            throw failure.exposed
        } catch (failure: Throwable) {
            throw retryablePostAckFailure(entry, failure)
        }

    /** Distinguishes pure durable-shape/programming failures from adapter persistence failures. */
    private fun <R> nonRetryablePostAckInvariant(invariant: () -> R): R =
        try {
            invariant()
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            if (failure is NonRetryablePostAckInvariantFailure) throw failure
            throw NonRetryablePostAckInvariantFailure(failure)
        }

    /**
     * Appends post-ack evidence without changing execution, attempts, routing, or membership.
     * The inspection carrier is published only after the evidence transaction commits.
     */
    private suspend fun appendPostAckEvidence(
        entry: JournalEntry<V>,
        kind: MutationFailureKind,
        detail: String,
        message: String,
    ) {
        require(
            kind == MutationFailureKind.IDENTITY ||
                kind == MutationFailureKind.CODEC ||
                kind == MutationFailureKind.ADOPTION ||
                kind == MutationFailureKind.EFFECT,
        ) { "Post-ack evidence cannot record $kind." }
        val durable = requireNotNull(durableJournal)
        val execution = requireNotNull(durableExecutions[entry.mutationId])
        require(
            execution.phase == StoredExecutionPhase.ACKED ||
                execution.phase == StoredExecutionPhase.EFFECTS_PENDING,
        ) { "Post-ack evidence requires ACKED or EFFECTS_PENDING, but was ${execution.phase}." }
        val occurredAt = wallClock.nowEpochMillis()
        val normalized =
            sanitizedMutationFailure(
                kind = kind,
                detail = detail,
                message = message,
                occurredAtEpochMillis = occurredAt,
            )
        durable.storage.transaction { transaction ->
            transaction.appendFailure(
                clientId = clientId,
                clientSequence = entry.durableClientSequence,
                generation = execution.currentGeneration,
                kind = normalized.kind,
                detail = normalized.detail,
                message = normalized.message,
                occurredAt = occurredAt,
            )
        }
        drainFailures += normalized
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        val publicState =
            when (execution.phase) {
                StoredExecutionPhase.ACKED -> MutationPendingState.ADOPTING
                StoredExecutionPhase.EFFECTS_PENDING ->
                    MutationPendingState.APPLYING_EFFECTS
                else -> error("Post-ack evidence published from ${execution.phase}.")
            }
        eventBus.tryEmit(
            MutationFailed(
                mutationId = entry.mutationId,
                identity = attempt.toEventIdentity(),
                occurredAtEpochMillis = occurredAt,
                generation = execution.currentGeneration,
                state = publicState,
                failure = normalized,
            ),
        )
    }

    /**
     * Atomically skips every pending effect, retires from REFRESH_REQUIRED, and advances
     * the contiguous local prefix. The durable commit and complete projection handoff are one
     * cancellation-safe operation; no acknowledgement, alias, tombstone, or invalidation runs.
     */
    private suspend fun retireDurableServerWins(
        identity: KeyIdentity,
        entry: JournalEntry<V>,
    ) {
        withContext(NonCancellable) {
            val commit =
                retirementPass.withLock {
                    val durable = requireNotNull(durableJournal)
                    val sequence = entry.durableClientSequence
                    val previous = requireNotNull(durableExecutions[entry.mutationId])
                    require(previous.phase == StoredExecutionPhase.REFRESH_REQUIRED) {
                        "ServerWins requires REFRESH_REQUIRED, but was ${previous.phase}."
                    }
                    val retiredAt = wallClock.nowEpochMillis()
                    val committed =
                        durable.storage.transaction { transaction ->
                            val skippedEffects = mutableListOf<StoredEffectRecord>()
                            val effects =
                                transaction
                                    .effects(clientId)
                                    .filter { effect -> effect.clientSequence == sequence }
                                    .sortedBy { effect -> effect.effectIndex }
                                    .map { effect ->
                                        if (
                                            effect.disposition ==
                                            MutationEffectDisposition.PENDING
                                        ) {
                                            effect.skippedAt(retiredAt).also { skipped ->
                                                transaction.advanceEffect(skipped)
                                                skippedEffects += skipped
                                            }
                                        } else {
                                            effect
                                        }
                                    }
                            val retired =
                                previous.copyExecution(
                                    phase = StoredExecutionPhase.RETIRED,
                                    retiredAt = retiredAt,
                                )
                            transaction.advanceExecution(retired)
                            val client = requireNotNull(transaction.client(clientId))
                            val gaps = retiredSequences.toMutableSet().apply { add(sequence) }
                            var prefix = client.retiredThroughSequence
                            while (gaps.remove(prefix + 1L)) prefix += 1L
                            transaction.advanceClient(
                                MutationClientRecord(
                                    recordVersion = client.recordVersion,
                                    clientId = client.clientId,
                                    lastAllocatedSequence = client.lastAllocatedSequence,
                                    retiredThroughSequence = prefix,
                                    serverConfirmedRetiredThroughSequence =
                                        client.serverConfirmedRetiredThroughSequence,
                                    createdAt = client.createdAt,
                                ),
                            )
                            DurableServerWinsCommit(
                                execution = retired,
                                effects = effects,
                                skippedEffects = skippedEffects,
                                retiredThroughSequence = prefix,
                                serverConfirmedRetiredThroughSequence =
                                    client.serverConfirmedRetiredThroughSequence,
                            )
                        }

                    // Durable release precedes runtime membership removal. The namespace process
                    // lease remains held by the enclosing pass until cleanup and signaling finish.
                    journal.retire(identity, entry.mutationId)
                    durableExecutions[entry.mutationId] = committed.execution
                    durableEffectRows[entry.mutationId] = committed.effects
                    retiredSequences += sequence
                    while (retiredSequences.remove(retiredThroughSequence + 1L)) {
                        retiredThroughSequence += 1L
                    }
                    check(retiredThroughSequence == committed.retiredThroughSequence)
                    serverConfirmedRetiredThroughSequence =
                        committed.serverConfirmedRetiredThroughSequence
                    phases.remove(entry.mutationId)
                    completedAttempts.remove(entry.mutationId)
                    committed
                }
            signalSink.emit(ProjectionRevisionKey(identity))
            val attempt = requireNotNull(durableAttempts[entry.mutationId])
            commit.skippedEffects.forEach { effect ->
                eventBus.tryEmit(
                    MutationEffectSkipped(
                        mutationId = entry.mutationId,
                        identity = attempt.toEventIdentity(),
                        occurredAtEpochMillis = checkNotNull(effect.completedAt),
                        generation = attempt.generation,
                        effectIndex = effect.effectIndex,
                    ),
                )
            }
            eventBus.tryEmit(
                MutationRetired(
                    mutationId = entry.mutationId,
                    identity = attempt.toEventIdentity(),
                    occurredAtEpochMillis = checkNotNull(commit.execution.retiredAt),
                    generation = commit.execution.currentGeneration,
                    retiredThroughSequence = commit.retiredThroughSequence,
                ),
            )
            releaseCompletedEntry(entry.mutationId)
        }
    }

    private suspend fun finalizeDurableRetirement(
        key: K,
        entry: JournalEntry<V>,
    ): Boolean =
        withContext(NonCancellable) {
            val commit =
                retirementPass.withLock {
                    val commit =
                        persistDurableRetirementLocked(
                            entry = entry,
                            effectiveIdentity = key.identity(),
                            aliasActivation = null,
                        ) ?: return@withLock null
                    journal.retire(key.identity(), entry.mutationId)
                    publishDurableTombstoneReplacements(commit)
                    publishDurableRetirementAccounting(entry, commit)
                    phases.remove(entry.mutationId)
                    completedAttempts.remove(entry.mutationId)
                    commit
                }
            if (commit == null) {
                return@withContext false
            }
            signalSink.emit(key)
            publishRetiredEvent(entry, commit)
            releaseCompletedEntry(entry.mutationId)
            true
        }

    private suspend fun finalizeDurableAliasRetirement(
        sourceKey: K,
        targetKey: K,
        entry: JournalEntry<V>,
    ): Boolean {
        val source = sourceKey.identity()
        val target = targetKey.identity()
        return withContext(NonCancellable) {
            val commit =
                retirementPass.withLock {
                    val activation = aliasRouter.activationRecord(source, wallClock.nowEpochMillis())
                    val commit =
                        persistDurableRetirementLocked(
                            entry = entry,
                            effectiveIdentity = target,
                            aliasActivation = activation,
                        ) ?: return@withLock null
                    val aliasPublication = requireNotNull(commit.aliasPublication)
                    mutations.withLock {
                        aliasPublicationMutex.withLock {
                            requireNotNull(durableJournal).publishAliasRetirement(
                                source = aliasPublication.source,
                                terminalTarget = aliasPublication.terminalTarget,
                                retiredMutationId = entry.mutationId,
                            )
                            publishDurableTombstoneReplacements(commit)
                            publishDurableRetirementAccounting(entry, commit)
                            cacheLiveKey(aliasPublication.terminalTarget, targetKey)
                            phases.remove(entry.mutationId)
                            completedAttempts.remove(entry.mutationId)
                            emittedProjectionStampSignal(aliasPublication.terminalTarget).update { stamp ->
                                stamp + 1L
                            }
                            aliasRevisionSignal(aliasPublication.source).update { revision ->
                                revision + 1L
                            }
                            bumpResolutionPulse(aliasPublication.source)
                            bumpResolutionPulse(aliasPublication.terminalTarget)
                        }
                    }
                    commit
                }
            if (commit == null) return@withContext false
            signalSink.emit(sourceKey)
            signalSink.emit(targetKey)
            publishRetiredEvent(entry, commit)
            releaseCompletedEntry(entry.mutationId)
            true
        }
    }

    /** Commits the adoption advance independently of retirement finalization. */
    private suspend fun persistDurableEffectsPending(entry: JournalEntry<V>) {
        val durable = requireNotNull(durableJournal)
        val effectsPending = adoptedExecution(entry)
        retryablePostAckPersistence(entry) {
            durable.storage.transaction { transaction ->
                transaction.advanceExecution(effectsPending)
            }
        }
        publishDurableEffectsPending(entry, effectsPending)
    }

    private fun adoptedExecution(entry: JournalEntry<V>): MutationExecutionRecord {
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        require(previous.phase == StoredExecutionPhase.ACKED) {
            "Durable adoption advance requires ACKED, but was ${previous.phase}."
        }
        return previous.copyExecution(phase = StoredExecutionPhase.EFFECTS_PENDING)
    }

    /** Publishes the runtime half of a committed adoption advance. */
    private fun publishDurableEffectsPending(
        entry: JournalEntry<V>,
        effectsPending: MutationExecutionRecord,
    ) {
        durableExecutions[entry.mutationId] = effectsPending
        phases[entry.mutationId] = MutationExecutionPhase.EFFECTS_PENDING
        adoptionWatches.update { watches -> watches - entry.mutationId }
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        val ack = requireNotNull(durableAcks[entry.mutationId])
        eventBus.tryEmit(
            MutationAdopted(
                mutationId = entry.mutationId,
                identity = attempt.toEventIdentity(),
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
                generation = effectsPending.currentGeneration,
                presence = ack.authoritativePresence,
            ),
        )
    }

    private suspend fun persistDurableRetirementLocked(
        entry: JournalEntry<V>,
        effectiveIdentity: KeyIdentity,
        aliasActivation: MutationKeyAliasRecord?,
    ): DurableRetirementCommit? {
        val durable = requireNotNull(durableJournal)
        val sequence = entry.durableClientSequence
        val previous = requireNotNull(durableExecutions[entry.mutationId])
        require(previous.phase == StoredExecutionPhase.EFFECTS_PENDING) {
            "Durable retirement finalization requires EFFECTS_PENDING, but was ${previous.phase}."
        }
        val retiredAt = wallClock.nowEpochMillis()
        var commit: DurableRetirementCommit? = null
        retryablePostAckPersistence(entry) {
            durable.storage.transaction { transaction ->
                val effectsPending =
                    transaction.effects(clientId).any { effect ->
                        effect.clientSequence == sequence &&
                            effect.disposition ==
                            org.mobilenativefoundation.store6.mutations.storage.MutationEffectDisposition.PENDING
                    }
                if (effectsPending) return@transaction
                aliasActivation?.let(transaction::advanceAlias)
                val aliases = transaction.aliases()
                val tombstones = transaction.tombstones()
                val client = transaction.client(clientId)
                val (proposedCommit, advancedClient) =
                    nonRetryablePostAckInvariant {
                        val aliasesBySource = aliases.toAliasEdgesBySource()
                        val tombstoneActivation =
                            tombstones
                                .singleOrNull { tombstone ->
                                    tombstone.createdByClientId == clientId &&
                                        tombstone.createdBySequence == sequence &&
                                        tombstone.state == MutationTombstoneState.PENDING
                                }?.activatedAt(retiredAt)
                        val supersededTombstones =
                            tombstones
                                .filter { tombstone ->
                                    tombstone.state == MutationTombstoneState.ACTIVE &&
                                        terminalIdentity(
                                            tombstone.identity(),
                                            aliasesBySource,
                                        ) == effectiveIdentity
                                }
                                .map { tombstone ->
                                    tombstone.supersededBy(
                                        successorClientId = clientId,
                                        successorSequence = sequence,
                                        supersededAt = retiredAt,
                                    )
                                }
                        val currentClient = requireNotNull(client)
                        val gaps = retiredSequences.toMutableSet().apply { add(sequence) }
                        var prefix = currentClient.retiredThroughSequence
                        while (gaps.remove(prefix + 1L)) prefix += 1L
                        val retiredRecord =
                            previous.copyExecution(
                                phase = StoredExecutionPhase.RETIRED,
                                retiredAt = retiredAt,
                            )
                        DurableRetirementCommit(
                            execution = retiredRecord,
                            retiredThroughSequence = prefix,
                            serverConfirmedRetiredThroughSequence =
                                currentClient.serverConfirmedRetiredThroughSequence,
                            tombstoneReplacements =
                                supersededTombstones + listOfNotNull(tombstoneActivation),
                            aliasPublication =
                                aliasActivation?.let { committedAlias ->
                                    DurableAliasPublication(
                                        activation = committedAlias,
                                        terminalTarget = effectiveIdentity,
                                    )
                                },
                        ) to
                            MutationClientRecord(
                                recordVersion = currentClient.recordVersion,
                                clientId = currentClient.clientId,
                                lastAllocatedSequence = currentClient.lastAllocatedSequence,
                                retiredThroughSequence = prefix,
                                serverConfirmedRetiredThroughSequence =
                                    currentClient.serverConfirmedRetiredThroughSequence,
                                createdAt = currentClient.createdAt,
                            )
                    }
                proposedCommit.tombstoneReplacements.forEach(transaction::advanceTombstone)
                transaction.advanceExecution(proposedCommit.execution)
                transaction.advanceClient(advancedClient)
                commit = proposedCommit
            }
        }
        return commit
    }

    /** One cache replacement, only after routing/membership is coherent. */
    private fun publishDurableTombstoneReplacements(commit: DurableRetirementCommit) {
        if (commit.tombstoneReplacements.isNotEmpty()) {
            hydratedTombstones.replaceAllBy(
                replacements = commit.tombstoneReplacements,
                sameRecord = { current, replacement ->
                    current.sameGenerationAs(replacement)
                },
            )
        }
    }

    /** Process bookkeeping follows routing and tombstone publication. */
    private fun publishDurableRetirementAccounting(
        entry: JournalEntry<V>,
        commit: DurableRetirementCommit,
    ) {
        durableExecutions[entry.mutationId] = commit.execution
        retiredSequences += entry.durableClientSequence
        while (retiredSequences.remove(retiredThroughSequence + 1L)) {
            retiredThroughSequence += 1L
        }
        check(retiredThroughSequence == commit.retiredThroughSequence)
        serverConfirmedRetiredThroughSequence = commit.serverConfirmedRetiredThroughSequence
    }

    /** Publishes one completed retirement only after membership, routing, and signals cohere. */
    private fun publishRetiredEvent(
        entry: JournalEntry<V>,
        commit: DurableRetirementCommit,
    ) {
        val attempt = requireNotNull(durableAttempts[entry.mutationId])
        eventBus.tryEmit(
            MutationRetired(
                mutationId = entry.mutationId,
                identity = attempt.toEventIdentity(),
                occurredAtEpochMillis = checkNotNull(commit.execution.retiredAt),
                generation = commit.execution.currentGeneration,
                retiredThroughSequence = commit.retiredThroughSequence,
            ),
        )
    }

    /**
     * Releases completed payloads after retirement publication, or when hydrating retired
     * history whose events are not replayed. Retirement prefixes and gaps remain independent
     * of these caches. Remove executions before attempts because owner enumeration must
     * never observe an owner whose attempt has been removed.
     */
    private fun releaseCompletedEntry(mutationId: String) {
        check(durableExecutions[mutationId]?.phase == StoredExecutionPhase.RETIRED) {
            "Only a retired mutation may release its completed payloads."
        }
        releaseEntryCaches(mutationId)
    }

    private fun releaseEntryCaches(mutationId: String) {
        durableExecutions.remove(mutationId)
        durableAttempts.remove(mutationId)
        durableAcks.remove(mutationId)
        durableEffectRows.remove(mutationId)
        effectSnapshots.remove(mutationId)
        phases.remove(mutationId)
        completedAttempts.remove(mutationId)
        releaseAcknowledgement(mutationId)
    }

    /**
     * The lowest pending durable client sequence at [identity] within this pass's enqueue bound:
     * the pass drains the prefix that existed when it started and never chases intents enqueued
     * behind it. Ties (direct journal appends in module tests use the default sequence)
     * keep first-append order. [initialEntry] has already passed the backoff check in this pass. It
     * never changes which entry is selected, because an alias activation can merge an older entry.
     */
    private suspend fun nextEligibleHead(
        identity: KeyIdentity,
        sequenceBound: Long,
        overrideBackoff: Boolean,
        initialEntry: JournalEntry<V>? = null,
    ): DrainHead<V>? =
        mutations.withLock {
            val tombstones = hydratedTombstones.toList()
            val snapshot = journal.runtimeSnapshot()
            val entries = snapshot.entries[identity].orEmpty()
            val aliases = snapshot.aliases
            val owner = durableNamespaceOwners()[identity.namespace]
            if (owner != null && owner.identity != terminalIdentity(identity, aliases)) {
                return@withLock null
            }
            val pending =
                replayableEntries(identity, entries, aliases, tombstones)
                    .filter { entry -> entry.clientSequence <= sequenceBound }
            val entry =
                if (owner != null) {
                    pending.singleOrNull { row ->
                        row.durableClientSequence == owner.clientSequence
                    } ?: return@withLock null
                } else {
                    pending.minByOrNull { row -> row.clientSequence } ?: return@withLock null
                }
            if (entry.mutationId in pendingEnqueuePublications) return@withLock null
            val alreadyEligible = overrideBackoff || entry.mutationId == initialEntry?.mutationId
            if (!alreadyEligible && !isBackoffEligible(entry)) return@withLock null
            DrainHead(
                entry = entry,
                phase = phases[entry.mutationId] ?: MutationExecutionPhase.UNPREPARED,
            )
        }

    /**
     * Eligibility derived only from durable facts at pass time. READY and REFRESH_REQUIRED
     * share the same schedule; every other phase is immediately eligible.
     * Jitter is uniform over the inclusive `[0, computed]` interval, drawn once by the caller's
     * entry selection for this pass, and never persisted.
     */
    private fun isBackoffEligible(entry: JournalEntry<V>): Boolean {
        val execution = durableExecutions[entry.mutationId] ?: return true
        if (
            execution.phase != StoredExecutionPhase.READY &&
            execution.phase != StoredExecutionPhase.REFRESH_REQUIRED
        ) {
            return true
        }
        if (execution.attempt == 0) return true
        val lastAttemptAt = checkNotNull(execution.lastAttemptAt) {
            "A retryable execution with completed attempts must retain lastAttemptAt."
        }
        val computed = backoffWindowMillis(execution.attempt)
        val jitter = backoffRandom.nextLong(computed + 1L)
        val eligibleAt =
            if (lastAttemptAt > Long.MAX_VALUE - jitter) Long.MAX_VALUE else lastAttemptAt + jitter
        return wallClock.nowEpochMillis() >= eligibleAt
    }

    private fun backoffWindowMillis(attempt: Int): Long {
        require(attempt >= 1)
        var computed = BACKOFF_BASE_MILLIS
        repeat(attempt - 1) {
            computed = minOf(BACKOFF_CAP_MILLIS, computed * 2L)
        }
        return computed
    }

    /**
     * The ordered base-capture loop. A present value accepts the first (pre-value) status
     * metadata, which may match or lag but cannot lead the value under Store's commit ordering.
     * On a missing value, status is read again and absence is accepted only when BOTH bracketing
     * statuses carry no metadata, or BOTH carry the same success. The store reads storage while it
     * holds the key's write lock, so no write, clear, or fetch deletion of this one key is partly
     * done at that read. A record that remains without a value is left over. For example, a clear
     * or a fetch deletion failed to remove it, or a bulk clear has not removed it yet. Waiting for
     * its removal might never end. A bulk clear (a namespace or all keys) does not hold the lock.
     * If the source of truth shows null during a bulk delete that then fails and rolls back, the
     * loop can accept an absence that was never committed. Different successes, or a success on
     * only one side, mean that a write or a removal ran around the read, and the loop retries. The
     * loop, not any single bracket, is the correctness mechanism.
     */
    private suspend fun captureBase(key: K): CapturedBase<V> {
        while (true) {
            val leading = bookkeeper.status(key)
            val confirmed = baseReader(key)
            if (confirmed != null) {
                return CapturedBase(
                    presence = MutationPresence.Present(confirmed),
                    meta = snapshotMeta(leading?.meta),
                )
            }
            val trailing = bookkeeper.status(key)
            if (hasSameSuccess(leading, trailing)) {
                return CapturedBase(presence = MutationPresence.Absent, meta = null)
            }
        }
    }

    /** Returns whether both statuses carry the same success metadata, or neither carries any. */
    private fun hasSameSuccess(
        first: KeyStatus?,
        second: KeyStatus?,
    ): Boolean {
        val firstMeta = first?.meta
        val secondMeta = second?.meta
        if (firstMeta == null || secondMeta == null) return firstMeta == null && secondMeta == null
        return first.lastSuccessSequence == second.lastSuccessSequence &&
            firstMeta.writtenAtEpochMillis == secondMeta.writtenAtEpochMillis &&
            firstMeta.etag == secondMeta.etag
    }

    private fun project(
        base: MutationPresence<V>,
        entry: JournalEntry<V>,
    ): ProjectionOutcome<V> {
        if (entry.mutationId in codecBlockedMutationIds || entry.args === UnavailableMutationArgs) {
            return ProjectionOutcome(value = base, advanced = false, failure = null)
        }
        val registration =
            registry.registrations[entry.mutatorId]
                ?: return ProjectionOutcome(value = base, advanced = false, failure = null)
        return try {
            val result = registration.project(base, entry.args)
            if (result == null) {
                // A null projector result means decline only — passthrough in projection,
                // halt of the same-key suffix in drain, never a deletion.
                ProjectionOutcome(value = base, advanced = false, failure = null)
            } else {
                ProjectionOutcome(value = result, advanced = true, failure = null)
            }
        } catch (failure: Throwable) {
            // Containment swallows everything including CancellationException: a rethrow out of
            // Overlay.apply terminalizes the key's projected streams permanently.
            poisonSink.tryEmit(
                PoisonedIntent(
                    mutationId = entry.mutationId,
                    mutatorId = entry.mutatorId,
                    failure = failure,
                ),
            )
            ProjectionOutcome(value = base, advanced = false, failure = failure)
        }
    }

    /**
     * Builds the immutable in-memory attempt generation: stable client identity and
     * sequence, the advertised contiguous retired prefix, generation-scoped deterministic
     * idempotency key, the retained value-codec version, and base/mine rebuilt through the
     * codec's defensive-copy boundaries so a mutating server cannot alter reconstruction.
     */
    private fun buildPush(
        key: K,
        entry: JournalEntry<V>,
        base: MutationPresence<V>,
        mine: MutationPresence<V>,
        baseMeta: StoreMeta?,
    ): MutationPush<K, V> =
        MutationPush(
            identity = MutationKeyIdentity(key.namespace.value, key.canonicalId()),
            key = key,
            clientId = clientId,
            clientSequence = entry.clientSequence,
            retiredThroughSequence = retiredThroughSequence,
            mutationId = entry.mutationId,
            generation = IN_MEMORY_GENERATION,
            idempotencyKey = "$clientId:${entry.clientSequence}:g$IN_MEMORY_GENERATION",
            valueCodecVersion = valueCodecVersion,
            base = copiedPresence(base),
            mine = copiedPresence(mine),
            baseMeta = baseMeta,
        )

    /**
     * The in-memory present adoption: validate the acknowledgement and its optional canonical
     * target, then adopt value and metadata under one Store commit fence at that key, then retire.
     * A redirect activates its alias inside the same `NonCancellable` accepted-state handoff that
     * advances the mutation-owned alias revision.
     *
     * The authoritative value is rebuilt through the codec's copy boundaries before adoption so a
     * server retaining its acknowledged object cannot mutate adopted state or the echo-forward
     * base. Adoption failure propagates; the intent stays pending. An alias-protocol violation
     * (cross-namespace target, retarget, cycle, or a generation retry acknowledging a different
     * canonical target) records one normalized `PROTOCOL` carrier, returns the intent to `READY`,
     * performs no adoption, and returns null so the pass halts.
     */
    private suspend fun stageLegacyPresentAck(
        key: K,
        entry: JournalEntry<V>,
        idempotencyKey: String,
        ack: MutationPresentAck<K, V>,
    ): LegacyPendingPresentAck<K, V>? =
        mutations.withLock {
            val source = key.identity()
            val admission =
                aliasRouter.admit(
                    source = source,
                    claimed = ack.canonicalKey?.identity(),
                    idempotencyKey = idempotencyKey,
                    createdByClientId = clientId,
                    createdBySequence = entry.durableClientSequence,
                    createdAt = wallClock.nowEpochMillis(),
                )
            when (admission) {
                is AliasAdmission.Rejected -> {
                    recordNormalizedFailure(
                        kind = MutationFailureKind.PROTOCOL,
                        detail = admission.detail,
                        message = admission.message,
                    )
                    completedAttempts[entry.mutationId] =
                        (completedAttempts[entry.mutationId] ?: 0) + 1
                    phases[entry.mutationId] = MutationExecutionPhase.READY
                    null
                }
                is AliasAdmission.Admitted -> {
                    aliasRouter.commitAdmission(admission)
                    val targetKey = admission.redirect?.let { checkNotNull(ack.canonicalKey) } ?: key
                    cacheLiveKey(targetKey.identity(), targetKey)
                    val pending =
                        LegacyPendingPresentAck(
                            sourceKey = key,
                            targetKey = targetKey,
                            authoritative = copiedValue(ack.authoritative),
                            etag = ack.etag,
                        )
                    acknowledgedProjections[entry.mutationId] =
                        requireNotNull(preparedAcknowledgements[entry.mutationId])
                    phases[entry.mutationId] = MutationExecutionPhase.ACKED
                    legacyPendingPresentAcks[entry.mutationId] = pending
                    pending
                }
            }
        }

    private suspend fun resumeLegacyPresentAck(
        entry: JournalEntry<V>,
        pending: LegacyPendingPresentAck<K, V>,
    ): PresentAdoption<K, V> {
        try {
            val prepared = requireNotNull(acknowledgedProjections[entry.mutationId])
            handle.applyAcknowledgement(
                pending.targetKey,
                pending.authoritative,
                pending.etag,
                prepared.freshnessEvidence,
                prepared.adoption,
            )
            if (pending.sourceKey.identity() == pending.targetKey.identity()) {
                retire(pending.sourceKey, entry)
            } else {
                retireAndActivateAlias(
                    sourceKey = pending.sourceKey,
                    targetKey = pending.targetKey,
                    entry = entry,
                )
            }
        } catch (failure: Throwable) {
            // The codec-less path retries by retransmitting the same generation. Retain
            // the alias receipt, but discard only this in-process adoption cursor so the next
            // foreground pass reaches the server and revalidates the acknowledged target.
            legacyPendingPresentAcks.remove(entry.mutationId)
            throw failure
        }
        legacyPendingPresentAcks.remove(entry.mutationId)
        return PresentAdoption(
            adopted = pending.authoritative,
            effectiveKey = pending.targetKey,
        )
    }

    /**
     * The absent adoption: the acknowledged state is recorded, confirmed absence is adopted
     * through the bound `Store.clear` door, and only then does the intent retire and signal.
     * The sealed [MutationAbsentAck] carries no canonical key, so rekey-on-deletion is
     * unrepresentable.
     */
    private suspend fun adoptAbsent(
        key: K,
        entry: JournalEntry<V>,
    ) {
        phases[entry.mutationId] = MutationExecutionPhase.ACKED
        absentAdoption(key)
        retire(key, entry)
    }

    private suspend fun retire(
        key: K,
        entry: JournalEntry<V>,
    ) {
        journal.retire(key.identity(), entry.mutationId)
        releaseAcknowledgement(entry.mutationId)
        phases.remove(entry.mutationId)
        completedAttempts.remove(entry.mutationId)
        recordRetiredSequence(entry.clientSequence)
        signalChange(key)
    }

    /**
     * One accepted-state handoff: inside a single `NonCancellable` block the intent retires, the
     * redirect activates, the source's queued siblings re-home to the canonical identity (merged
     * by durable client sequence — selection is sequence-ordered, so physical order is not
     * authority), the canonical `K` is cached, and the mutation-owned alias revision and
     * resolution pulses advance synchronously BEFORE the compatibility `Overlay.changes` signals
     * are emitted. Caller cancellation after the in-memory commit therefore cannot strand a live
     * provisional stream.
     */
    private suspend fun retireAndActivateAlias(
        sourceKey: K,
        targetKey: K,
        entry: JournalEntry<V>,
    ) {
        val source = sourceKey.identity()
        val target = targetKey.identity()
        withContext(NonCancellable) {
            mutations.withLock {
                val activation = aliasRouter.activationRecord(source, wallClock.nowEpochMillis())
                activation?.let { record -> aliasRouter.persistActivation(record) }
                journal.publishAliasRetirement(
                    source = source,
                    terminalTarget = target,
                    retiredMutationId = entry.mutationId,
                )
                cacheLiveKey(target, targetKey)
                releaseAcknowledgement(entry.mutationId)
                phases.remove(entry.mutationId)
                completedAttempts.remove(entry.mutationId)
                recordRetiredSequence(entry.clientSequence)
                // The synchronous stateful revision handoff: no cancellable suspension may
                // separate the in-memory commit above from these advances.
                aliasRevisionSignal(source).update { revision -> revision + 1L }
                bumpResolutionPulse(source)
                bumpResolutionPulse(target)
            }
            signalSink.emit(sourceKey)
            signalSink.emit(targetKey)
        }
    }

    /** Advances the in-memory contiguous retired prefix; gaps hold the high-water. */
    private suspend fun recordRetiredSequence(clientSequence: Long) {
        retirementPass.withLock {
            if (clientSequence <= retiredThroughSequence) return@withLock
            retiredSequences += clientSequence
            while (retiredSequences.remove(retiredThroughSequence + 1)) {
                retiredThroughSequence += 1
            }
        }
    }

    /**
     * Captures the intent's normalized invalidation-effect snapshot before its first push on the
     * codec-less in-memory path. A throwing `stales` function is contained exactly like a
     * throwing projector — ephemeral poison, no transport — and halts this key's pass; the
     * durable preparation path parks the intent instead.
     */
    private fun captureEffects(
        key: K,
        entry: JournalEntry<V>,
    ): Boolean {
        val evaluated = evaluateEffectsOrFailure(key, entry)
        val effects = (evaluated as? EffectsEvaluation.Effects)?.effects ?: return false
        effectSnapshots[entry.mutationId] = effects
        return true
    }

    private fun evaluateEffectsOrFailure(
        key: K,
        entry: JournalEntry<V>,
    ): EffectsEvaluation? {
        val registration = registry.registrations[entry.mutatorId] ?: return null
        return try {
            EffectsEvaluation.Effects(normalizedMutationEffects(registration.stales(key, entry.args)))
        } catch (failure: Throwable) {
            poisonSink.tryEmit(
                PoisonedIntent(
                    mutationId = entry.mutationId,
                    mutatorId = entry.mutatorId,
                    failure = failure,
                ),
            )
            EffectsEvaluation.Threw(failure)
        }
    }

    /** The captured in-memory effect snapshot; the durable rows are [durableEffectsSnapshot]. */
    internal fun capturedEffectsSnapshot(mutationId: String): List<MutationEffectRecord>? =
        effectSnapshots[mutationId]

    internal fun durableEffectsSnapshot(mutationId: String): List<StoredEffectRecord> =
        durableEffectRows[mutationId].orEmpty()

    internal fun tombstoneSnapshot(identity: KeyIdentity): List<MutationKeyTombstoneRecord> =
        hydratedTombstones.filter { row ->
            row.namespace == identity.namespace && row.canonicalId == identity.canonicalId
        }

    /** Transport and adoption retries retain the first send's authority for this generation. */
    private suspend fun prepareAcknowledgement(
        key: K,
        entry: JournalEntry<V>,
        idempotencyKey: String,
        readPending: () -> MutationPresence<V>,
    ): PreparedAcknowledgement<V> {
        val previous = preparedAcknowledgements[entry.mutationId]
        if (previous?.idempotencyKey == idempotencyKey) return previous
        val prepared =
            PreparedAcknowledgement(
                idempotencyKey = idempotencyKey,
                freshnessEvidence = handle.captureFreshness(key),
                readPending = readPending,
            )
        preparedAcknowledgements[entry.mutationId] = prepared
        return prepared
    }

    private fun restoredAcknowledgement(attempt: MutationAttemptRecord): PreparedAcknowledgement<V> =
        PreparedAcknowledgement(
            idempotencyKey = attempt.generationIdempotencyKey,
            freshnessEvidence = null,
            readPending = { attempt.decodeMine(checkNotNull(valueCodec)) },
        )

    private fun releaseAcknowledgement(mutationId: String) {
        acknowledgedProjections.remove(mutationId)
        preparedAcknowledgements.remove(mutationId)
        adoptionWatches.update { watches -> watches - mutationId }
    }

    private fun copiedPresence(presence: MutationPresence<V>): MutationPresence<V> =
        when (presence) {
            is MutationPresence.Present -> MutationPresence.Present(copiedValue(presence.value))
            MutationPresence.Absent -> MutationPresence.Absent
        }

    /**
     * The library-side defensive-copy boundary for values crossing the transport seam: encode
     * then decode through the retained codec so the consumer-visible object is never the
     * engine's stored/projected instance. Direct engine constructions without a codec pass the
     * value through — the factory always retains one.
     */
    private fun copiedValue(value: V): V {
        val codec = valueCodec ?: return value
        return codec.decodeCopied(valueCodecVersion, codec.encodeCopied(value))
    }

    /** A library-owned immutable snapshot of captured metadata fields. */
    private fun snapshotMeta(meta: StoreMeta?): StoreMeta? =
        meta?.let { captured ->
            CapturedMetaSnapshot(
                writtenAtEpochMillis = captured.writtenAtEpochMillis,
                etag = captured.etag,
            )
        }

    private fun presenceOf(value: V?): MutationPresence<V> =
        if (value == null) MutationPresence.Absent else MutationPresence.Present(value)

    private suspend fun signalChange(key: K) {
        // Once a journal transition completes, caller cancellation cannot discard its accepted
        // key-change handoff and strand a different key behind SharedFlow replay backpressure.
        withContext(NonCancellable) {
            signalSink.emit(key)
        }
    }
}

private class CapturedBase<V : Any>(
    val presence: MutationPresence<V>,
    val meta: StoreMeta?,
)

private class CapturedMetaSnapshot(
    override val writtenAtEpochMillis: Long,
    override val etag: String?,
) : StoreMeta

private class ProjectionOutcome<V : Any>(
    val value: MutationPresence<V>,
    val advanced: Boolean,
    val failure: Throwable?,
)

/** The outcome of one normalized effect-snapshot evaluation; `null` means no registration. */
private sealed interface EffectsEvaluation {
    class Effects(
        val effects: List<MutationEffectRecord>,
    ) : EffectsEvaluation

    class Threw(
        val failure: Throwable,
    ) : EffectsEvaluation
}

private enum class DurablePreparationOutcome {
    PREPARED,
    BLOCKED,
    PARKED,
}

private sealed interface PreconditionSelection {
    class Selected(
        val meta: StoreMeta?,
    ) : PreconditionSelection

    class Failed(
        val failure: Throwable,
    ) : PreconditionSelection

    class CodecFailed(
        val failure: Throwable,
    ) : PreconditionSelection
}

private enum class DurableConflictOutcome {
    RETRY_PREPARED,
    PARKED,
    RETIRED,
}

private enum class DurableConflictReceiptOutcome {
    REFRESH_REQUIRED,
    PARKED,
}

private enum class DurableAckReceiptOutcome {
    ACKED,
    PARKED,
}

private sealed interface DurableAckReceiptDecision {
    val idempotencyKey: String
    val pinnedTarget: KeyIdentity?

    class Commit(
        val aliasAdmission: AliasAdmission.Admitted?,
        override val idempotencyKey: String,
        override val pinnedTarget: KeyIdentity,
    ) : DurableAckReceiptDecision

    class Reject(
        val source: KeyIdentity,
        val kind: MutationFailureKind,
        val detail: String,
        val message: String,
        override val idempotencyKey: String,
        override val pinnedTarget: KeyIdentity?,
    ) : DurableAckReceiptDecision
}

private class DurableConflictCommit(
    val attempt: MutationAttemptRecord,
    val execution: MutationExecutionRecord,
    val failure: MutationFailureRecord?,
)

private class DurableServerWinsCommit(
    val execution: MutationExecutionRecord,
    val effects: List<StoredEffectRecord>,
    val skippedEffects: List<StoredEffectRecord>,
    val retiredThroughSequence: Long,
    val serverConfirmedRetiredThroughSequence: Long,
)

/** Private postcommit carrier keeping durable truth ahead of every runtime publication. */
private class DurableRetirementCommit(
    val execution: MutationExecutionRecord,
    val retiredThroughSequence: Long,
    val serverConfirmedRetiredThroughSequence: Long,
    val tombstoneReplacements: List<MutationKeyTombstoneRecord>,
    val aliasPublication: DurableAliasPublication?,
)

private class DurableAliasPublication(
    val activation: MutationKeyAliasRecord,
    val terminalTarget: KeyIdentity,
) {
    val source: KeyIdentity =
        KeyIdentity(
            namespace = activation.sourceNamespace,
            canonicalId = activation.sourceCanonicalId,
        )
}

private class PreAckParkCandidate(
    val kind: MutationFailureKind,
    val detail: String,
    val message: String,
)

private class DurableParkCommit(
    val failure: MutationFailureRecord,
    val execution: MutationExecutionRecord,
)

private class DeadLetterRemovalCommit(
    val acceptedIdentity: KeyIdentity,
    val retiredThroughSequence: Long,
)

private class RequeuedDeadLetter(
    val identity: KeyIdentity,
    val discarded: MutationDiscarded,
    val enqueued: MutationEnqueued,
)

/** Signal-only key: core matches Overlay.changes solely by namespace/canonical identity. */
private class ProjectionRevisionKey(
    identity: KeyIdentity,
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace(identity.namespace)
    private val canonicalId: String = identity.canonicalId

    override fun canonicalId(): String = canonicalId
}

private object UnavailableMutationArgs

/** Returns the conflict that [MutationServer.push] signalled with this failure, or null for any other failure. */
private fun Throwable.asConflict(): StoreError.Conflict? =
    when (this) {
        is MutationConflictException -> StoreResults.conflict(serverMeta, message.orEmpty())
        is StoreException -> error as? StoreError.Conflict
        else -> null
    }

private fun MutationFailureRecord.toPublicFailure(): MutationFailure =
    MutationFailure(
        kind = kind,
        detail = detail,
        message = message,
        occurredAtEpochMillis = occurredAt,
    )

/**
 * Derives a parked intent's acceptance from its failure and its current attempt, which is null
 * before the first preparation. An intent reaches a new generation only after the server answered
 * the previous one with a conflict, so the current attempt decides.
 */
private fun acceptanceOf(
    failure: MutationFailureRecord,
    attempt: MutationAttemptRecord?,
): MutationAcceptance =
    when {
        failure.kind == MutationFailureKind.PROTOCOL ||
            failure.detail == DRAIN_FAILURE_DETAIL_ACK_ENCODE -> MutationAcceptance.ACCEPTED
        failure.kind == MutationFailureKind.REJECTED -> MutationAcceptance.NOT_ACCEPTED
        attempt == null || attempt.conflictMetaPresent != null -> MutationAcceptance.NOT_ACCEPTED
        else -> MutationAcceptance.UNKNOWN
    }

private fun StoredExecutionPhase.toEnginePhase(): MutationExecutionPhase =
    when (this) {
        StoredExecutionPhase.UNPREPARED -> MutationExecutionPhase.UNPREPARED
        StoredExecutionPhase.READY -> MutationExecutionPhase.READY
        StoredExecutionPhase.INFLIGHT -> MutationExecutionPhase.INFLIGHT
        StoredExecutionPhase.REFRESH_REQUIRED -> MutationExecutionPhase.REFRESH_REQUIRED
        StoredExecutionPhase.ACKED -> MutationExecutionPhase.ACKED
        StoredExecutionPhase.EFFECTS_PENDING -> MutationExecutionPhase.EFFECTS_PENDING
        StoredExecutionPhase.PARKED -> MutationExecutionPhase.PARKED
        StoredExecutionPhase.RETIRED -> MutationExecutionPhase.RETIRED
    }

/** C8's complete derived durable owner predicate; no separate owner row is persisted. */
private fun MutationExecutionRecord.ownsNamespaceAuthority(): Boolean =
    when (phase) {
        StoredExecutionPhase.INFLIGHT,
        StoredExecutionPhase.REFRESH_REQUIRED,
        StoredExecutionPhase.ACKED,
        StoredExecutionPhase.EFFECTS_PENDING,
        -> true

        StoredExecutionPhase.READY -> attempt > 0 || currentGeneration > 1

        StoredExecutionPhase.UNPREPARED,
        StoredExecutionPhase.PARKED,
        StoredExecutionPhase.RETIRED,
        -> false
    }

private fun MutationExecutionPhase.permitsPreAckParking(kind: MutationFailureKind): Boolean =
    when (this) {
        MutationExecutionPhase.UNPREPARED,
        MutationExecutionPhase.READY,
        ->
            kind == MutationFailureKind.IDENTITY ||
                kind == MutationFailureKind.CODEC ||
                kind == MutationFailureKind.PROJECTION

        MutationExecutionPhase.INFLIGHT,
        MutationExecutionPhase.REFRESH_REQUIRED,
        -> kind == MutationFailureKind.IDENTITY || kind == MutationFailureKind.CODEC

        MutationExecutionPhase.ACKED,
        MutationExecutionPhase.EFFECTS_PENDING,
        MutationExecutionPhase.PARKED,
        MutationExecutionPhase.RETIRED,
        -> false
    }

private fun MutationExecutionRecord.copyExecution(
    phase: StoredExecutionPhase = this.phase,
    currentGeneration: Int = this.currentGeneration,
    attempt: Int = this.attempt,
    lastAttemptAt: Long? = this.lastAttemptAt,
    activeFailureId: Long? = this.activeFailureId,
    retiredAt: Long? = this.retiredAt,
): MutationExecutionRecord =
    MutationExecutionRecord(
        clientId = clientId,
        clientSequence = clientSequence,
        phase = phase,
        currentGeneration = currentGeneration,
        attempt = attempt,
        lastAttemptAt = lastAttemptAt,
        activeFailureId = activeFailureId,
        retiredAt = retiredAt,
    )

private fun MutationAttemptRecord.withConflictReceipt(
    conflictMetaPresent: Boolean,
    conflictWrittenAt: Long?,
    conflictEtag: String?,
    conflictReceivedAt: Long,
): MutationAttemptRecord =
    MutationAttemptRecord(
        clientId = clientId,
        clientSequence = clientSequence,
        generation = generation,
        effectiveNamespace = effectiveNamespace,
        effectiveCanonicalId = effectiveCanonicalId,
        valueCodecVersion = valueCodecVersion,
        basePresence = basePresence,
        baseBlob = baseBlob,
        minePresence = minePresence,
        mineBlob = mineBlob,
        preconditionMetaPresent = preconditionMetaPresent,
        preconditionWrittenAt = preconditionWrittenAt,
        preconditionEtag = preconditionEtag,
        advertisedRetiredThroughSequence = advertisedRetiredThroughSequence,
        generationIdempotencyKey = generationIdempotencyKey,
        preparedAt = preparedAt,
        conflictMetaPresent = conflictMetaPresent,
        conflictWrittenAt = conflictWrittenAt,
        conflictEtag = conflictEtag,
        conflictReceivedAt = conflictReceivedAt,
    )

private fun StoredEffectRecord.skippedAt(completedAt: Long): StoredEffectRecord =
    StoredEffectRecord(
        clientId = clientId,
        clientSequence = clientSequence,
        effectIndex = effectIndex,
        kind = kind,
        namespace = namespace,
        canonicalId = canonicalId,
        createdAt = createdAt,
        disposition = MutationEffectDisposition.SKIPPED,
        completedAt = completedAt,
    )

private fun StoredEffectRecord.appliedAt(completedAt: Long): StoredEffectRecord =
    StoredEffectRecord(
        clientId = clientId,
        clientSequence = clientSequence,
        effectIndex = effectIndex,
        kind = kind,
        namespace = namespace,
        canonicalId = canonicalId,
        createdAt = createdAt,
        disposition = MutationEffectDisposition.APPLIED,
        completedAt = completedAt,
    )

private fun MutationKeyTombstoneRecord.activatedAt(
    activatedAt: Long,
): MutationKeyTombstoneRecord =
    MutationKeyTombstoneRecord(
        namespace = namespace,
        canonicalId = canonicalId,
        createdByClientId = createdByClientId,
        createdBySequence = createdBySequence,
        state = MutationTombstoneState.ACTIVE,
        createdAt = createdAt,
        activatedAt = activatedAt,
        supersededByClientId = null,
        supersededBySequence = null,
        supersededAt = null,
    )

private fun MutationKeyTombstoneRecord.supersededBy(
    successorClientId: String,
    successorSequence: Long,
    supersededAt: Long,
): MutationKeyTombstoneRecord =
    MutationKeyTombstoneRecord(
        namespace = namespace,
        canonicalId = canonicalId,
        createdByClientId = createdByClientId,
        createdBySequence = createdBySequence,
        state = MutationTombstoneState.SUPERSEDED,
        createdAt = createdAt,
        activatedAt = checkNotNull(activatedAt),
        supersededByClientId = successorClientId,
        supersededBySequence = successorSequence,
        supersededAt = supersededAt,
    )

private fun MutationKeyTombstoneRecord.identity(): KeyIdentity =
    KeyIdentity(namespace, canonicalId)

private fun MutationKeyTombstoneRecord.sameGenerationAs(
    other: MutationKeyTombstoneRecord,
): Boolean =
    namespace == other.namespace &&
        canonicalId == other.canonicalId &&
        createdByClientId == other.createdByClientId &&
        createdBySequence == other.createdBySequence

private fun <V : Any> MutationPresence<V>.toPresenceState(): MutationPresenceState =
    when (this) {
        is MutationPresence.Present -> MutationPresenceState.PRESENT
        MutationPresence.Absent -> MutationPresenceState.ABSENT
    }

private fun <V : Any> MutationPresence<V>.encodePresentOrNull(
    codec: MutationCodec<V>,
): ByteArray? =
    when (this) {
        is MutationPresence.Present -> codec.encodeCopied(value)
        MutationPresence.Absent -> null
    }

private fun <V : Any> MutationAttemptRecord.decodeBase(
    codec: MutationCodec<V>,
): MutationPresence<V> =
    when (basePresence) {
        MutationPresenceState.PRESENT ->
            MutationPresence.Present(codec.decodeCopied(valueCodecVersion, checkNotNull(baseBlob)))
        MutationPresenceState.ABSENT -> MutationPresence.Absent
    }

private fun <V : Any> MutationAttemptRecord.decodeMine(
    codec: MutationCodec<V>,
): MutationPresence<V> =
    when (minePresence) {
        MutationPresenceState.PRESENT ->
            MutationPresence.Present(codec.decodeCopied(valueCodecVersion, checkNotNull(mineBlob)))
        MutationPresenceState.ABSENT -> MutationPresence.Absent
    }

private fun MutationAttemptRecord.preconditionMetaOrNull(): StoreMeta? =
    if (preconditionMetaPresent) {
        CapturedMetaSnapshot(
            writtenAtEpochMillis = checkNotNull(preconditionWrittenAt),
            etag = preconditionEtag,
        )
    } else {
        null
    }

private fun MutationAttemptRecord.conflictMetaOrNull(): StoreMeta? =
    if (conflictMetaPresent == true) {
        CapturedMetaSnapshot(
            writtenAtEpochMillis = checkNotNull(conflictWrittenAt),
            etag = conflictEtag,
        )
    } else {
        null
    }

private fun KeyIdentity.toEventIdentity(): MutationKeyIdentity =
    MutationKeyIdentity(namespace, canonicalId)

private fun MutationAttemptRecord.toEventIdentity(): MutationKeyIdentity =
    MutationKeyIdentity(effectiveNamespace, effectiveCanonicalId)

/** One completed present adoption: the adopted value and the effective (possibly rekeyed) key. */
private class PresentAdoption<K : StoreKey, V : Any>(
    val adopted: V,
    val effectiveKey: K,
)

/** Copy-on-write map used by cross-identity drain bookkeeping in common code. */
private class AtomicMutableMap<K, V> {
    private val state = MutableStateFlow<Map<K, V>>(emptyMap())

    operator fun get(key: K): V? = state.value[key]

    operator fun set(
        key: K,
        value: V,
    ) {
        state.update { current -> current + (key to value) }
    }

    fun remove(key: K): V? {
        val previous = state.value[key]
        state.update { current -> current - key }
        return previous
    }

    fun clear() {
        state.value = emptyMap()
    }

    val values: Collection<V>
        get() = state.value.values

    fun snapshot(): Map<K, V> = state.value
}

/** Copy-on-write list used by cross-identity drain bookkeeping in common code. */
private class AtomicMutableList<T> {
    private val state = MutableStateFlow<List<T>>(emptyList())

    operator fun plusAssign(value: T) {
        state.update { current -> current + value }
    }

    fun addAll(values: Iterable<T>) {
        state.update { current -> current + values }
    }

    fun clear() {
        state.value = emptyList()
    }

    fun replaceAllBy(
        replacements: List<T>,
        sameRecord: (T, T) -> Boolean,
    ) {
        state.update { current ->
            current.filterNot { existing ->
                replacements.any { replacement -> sameRecord(existing, replacement) }
            } + replacements
        }
    }

    fun toList(): List<T> = state.value

    fun filter(predicate: (T) -> Boolean): List<T> = state.value.filter(predicate)
}

/** Copy-on-write set used by cross-identity drain bookkeeping in common code. */
private class AtomicMutableSet<T> {
    private val state = MutableStateFlow<Set<T>>(emptySet())

    operator fun contains(value: T): Boolean = value in state.value

    operator fun plusAssign(value: T) {
        state.update { current -> current + value }
    }

    fun remove(value: T): Boolean {
        val contained = value in state.value
        state.update { current -> current - value }
        return contained
    }

    fun clear() {
        state.value = emptySet()
    }

    fun toMutableSet(): MutableSet<T> = state.value.toMutableSet()
}

private data class RetirementState(
    val retiredThroughSequence: Long = 0L,
    val serverConfirmedRetiredThroughSequence: Long = 0L,
)

private class PreparedAcknowledgement<V : Any>(
    val idempotencyKey: String,
    val freshnessEvidence: FreshnessEvidence?,
    val readPending: () -> MutationPresence<V>,
) {
    val adoption = SourceAdoption()
}

/** What the engine knows about an acknowledged result that it still has to adopt under [target]. */
private data class AdoptionWatch(
    val target: KeyIdentity,
    val generation: Int,
    /** The latest success before the write was sent, or null if that is unknown. */
    val successBeforePush: LatestSuccess?,
    /** The first fetch of [target] that started after the server's answer arrived, or null. */
    val newerFetch: NewerFetch? = null,
    /** Whether a drain has started to save the result. */
    val attempted: Boolean = false,
    /** Whether the result is saved, so that only the journal step is left. */
    val resultSaved: Boolean = false,
)

/** [successAtStart] is the latest success when the fetch started, or null if that is unknown. */
private class NewerFetch(val successAtStart: LatestSuccess?)

/** [sequence] is null if the bookkeeper has no success for the key. */
private data class LatestSuccess(val sequence: Long?)

private class LegacyPendingPresentAck<K : StoreKey, V : Any>(
    val sourceKey: K,
    val targetKey: K,
    val authoritative: V,
    val etag: String?,
)

/** The next thing a pass needs. Only a [DrainCursor] can run under leases. */
private sealed interface DrainStep<K : StoreKey, V : Any>

private class DrainCursor<K : StoreKey, V : Any>(
    val processingKey: K,
    val lockKey: K,
    val entry: JournalEntry<V>? = null,
    val effectTargets: Map<KeyIdentity, TerminalKeyResolution<K>> = emptyMap(),
) : DrainStep<K, V>

/** An acknowledgement at [processingKey] continues under a lease that includes its target. */
private class DrainRehome<K : StoreKey, V : Any>(
    val processingKey: K,
    val targetIdentity: KeyIdentity,
    val entry: JournalEntry<V>,
) : DrainStep<K, V>

/** Alias activation moved [cursor] to [targetIdentity] before the pass acquired its leases. */
private class DrainRetarget<K : StoreKey, V : Any>(
    val cursor: DrainCursor<K, V>,
    val targetIdentity: KeyIdentity,
) : DrainStep<K, V>

/** Effect targets of [entry] have no live key. */
private class DrainEffectTargets<K : StoreKey, V : Any>(
    val processingKey: K,
    val lockKey: K,
    val entry: JournalEntry<V>,
    val unresolved: Set<KeyIdentity>,
) : DrainStep<K, V>

private sealed interface DurableEffectsOutcome<out K : StoreKey> {
    class Retired<K : StoreKey>(
        val effectiveKey: K,
    ) : DurableEffectsOutcome<K>

    class Unresolved(
        val identities: Set<KeyIdentity>,
    ) : DurableEffectsOutcome<Nothing>

    /** The entry keeps its post-ack owner for a later pass. */
    object Held : DurableEffectsOutcome<Nothing>
}

private class DrainHead<V : Any>(
    val entry: JournalEntry<V>,
    val phase: MutationExecutionPhase,
)

/**
 * Private control-flow marker for a published failure that leaves its intent to a later pass.
 * Keyed callers receive [exposed] verbatim, unless this is a [RetryableReadFailure] and the store
 * is closed.
 */
private sealed class RetainedOwnerFailure(
    val exposed: Throwable,
) : RuntimeException(exposed.message, exposed)

private class RetryablePostAckFailure(
    exposed: Throwable,
) : RetainedOwnerFailure(exposed)

/** A read failed, or the codec can't copy a merged value. */
private class RetryableReadFailure(
    exposed: Throwable,
) : RetainedOwnerFailure(exposed)

/** Rolls back a storage callback while preserving a raw durability/programming invariant. */
private class NonRetryablePostAckInvariantFailure(
    val exposed: Throwable,
) : RuntimeException(exposed.message, exposed)

private class DurableNamespaceOwner(
    val clientSequence: Long,
    val identity: KeyIdentity,
)

/**
 * One identity-aware, ref-counted process lease per namespace for this engine's fixed client id.
 * Equal-effective contenders reserve and wait. Distinct contenders return immediately, unless they
 * wait for any holder. Durable rows decide authority, and cleanup remains cancellation-safe
 * through the complete pass handoff.
 */
private class NamespaceDrainScheduler {
    private val guard = Mutex()
    private val slots = mutableMapOf<String, NamespaceDrainSlot>()

    suspend fun tryWithNamespace(
        requestedIdentity: KeyIdentity,
        waitForAnyHolder: Boolean,
        sameEffectiveIdentity: (KeyIdentity, KeyIdentity) -> Boolean,
        block: suspend () -> Unit,
    ): Boolean {
        val namespace = requestedIdentity.namespace
        var acquired = false
        val slot =
            guard.withLock {
                val existing = slots[namespace]
                when {
                    existing == null -> {
                        NamespaceDrainSlot(requestedIdentity).also { created ->
                            slots[namespace] = created
                            acquired = true
                        }
                    }

                    // A match with a waiter must not wait. The holder can be running consumer code
                    // that made this request.
                    waitForAnyHolder ||
                        sameEffectiveIdentity(existing.holder, requestedIdentity) -> {
                        existing.users += 1
                        existing
                    }

                    else -> null
                }
            } ?: return false
        try {
            if (!acquired) {
                slot.mutex.lock()
                acquired = true
                guard.withLock { slot.holder = requestedIdentity }
            }
            block()
            return true
        } finally {
            withContext(NonCancellable) {
                if (acquired) {
                    slot.mutex.unlock()
                }
                guard.withLock {
                    check(slot.users > 0)
                    slot.users -= 1
                    if (slot.users == 0) {
                        check(slots[namespace] === slot)
                        slots.remove(namespace)
                    }
                }
            }
        }
    }
}

private class NamespaceDrainSlot(
    var holder: KeyIdentity,
    val mutex: Mutex = Mutex(locked = true),
    var users: Int = 1,
)

/**
 * Ref-counted per-effective-identity mutex registry. A slot remains reachable while either a
 * holder or waiter references it and is removed immediately after its final user exits.
 */
private class IdentityDrainScheduler {
    private val guard = Mutex()
    private val slots = mutableMapOf<KeyIdentity, IdentityDrainSlot>()

    suspend fun <T> withIdentity(
        identity: KeyIdentity,
        block: suspend () -> T,
    ): T = withIdentities(listOf(identity), block)

    suspend fun <T> withIdentities(
        identities: Collection<KeyIdentity>,
        block: suspend () -> T,
    ): T {
        val orderedIdentities =
            identities
                .distinct()
                .sortedWith(compareBy<KeyIdentity>({ it.namespace }, { it.canonicalId }))
        require(orderedIdentities.isNotEmpty())
        val reserved =
            guard.withLock {
                orderedIdentities.map { identity ->
                    identity to
                        slots.getOrPut(identity) { IdentityDrainSlot() }.also { current ->
                            current.users += 1
                        }
                }
            }
        val acquired = mutableListOf<Pair<KeyIdentity, IdentityDrainSlot>>()
        try {
            for (reservation in reserved) {
                reservation.second.mutex.lock()
                acquired += reservation
            }
            return block()
        } finally {
            withContext(NonCancellable) {
                for ((_, slot) in acquired.asReversed()) {
                    slot.mutex.unlock()
                }
                guard.withLock {
                    for ((identity, slot) in reserved) {
                        slot.users -= 1
                        check(slot.users >= 0)
                        if (slot.users == 0) {
                            check(slots[identity] === slot)
                            slots.remove(identity)
                        }
                    }
                }
            }
        }
    }
}

private class IdentityDrainSlot(
    val mutex: Mutex = Mutex(),
    var users: Int = 0,
)
