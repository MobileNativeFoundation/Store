package org.mobilenativefoundation.store6.core.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.InternalStoreApi
import org.mobilenativefoundation.store6.core.Origin
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.seam.AcknowledgementTransaction
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessEvidence
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.KeyEvents
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceAdoption
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.core.seam.TransactionParticipant
import org.mobilenativefoundation.store6.core.seam.TransactionalSourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Emits every stale epoch that advanced beyond the snapshot used to plan a stream startup. */
internal fun Flow<KeyState>.staleEpochsAfter(planningEpoch: Long): Flow<Long> =
    map { it.staleEpoch }
        .distinctUntilChanged()
        .filter { observedEpoch -> observedEpoch > planningEpoch }

/**
 * Coordinates one canonical key around a single shared source-of-truth reader pipeline.
 *
 * [writeLock] serializes persistence mutations and ordered bookkeeping. [stateLock] protects the
 * immutable state snapshot, residence, and its monotone revision. When both locks are needed the
 * order is always writeLock then stateLock; no lock is held across fetcher I/O.
 */
@OptIn(ExperimentalStoreApi::class, ExperimentalCoroutinesApi::class)
internal class KeyEngine<K : StoreKey, V : Any>(
    internal val key: K,
    private val keyId: KeyId,
    private val fetcher: Fetcher<K, V>,
    private val sot: SourceOfTruth<K, V>,
    private val bookkeeper: Bookkeeper,
    private val validator: FreshnessValidator,
    private val wallClock: WallClock,
    private val engineScope: CoroutineScope,
    private val residencyHooks: EngineResidencyHooks = EngineResidencyHooks.Noop,
    /** Optional deterministic gate used only by direct engine tests before final initial recapture. */
    private val beforeInitialDeliveryTestGate: suspend () -> Unit = {},
    /** Optional direct-test gate after the initial planning snapshot, before outcome classification. */
    private val afterInitialPlanningSnapshotTestGate: suspend () -> Unit = {},
    /** Optional deterministic gate used only by direct engine tests after raw reader observation. */
    private val beforeReaderRecordMappingTestGate: suspend () -> Unit = {},
    /** Optional direct-test gate after mapping but before serialized reader delivery. */
    private val beforeReaderDeliveryLockTestGate: suspend (ReaderRecord<V>) -> Unit = {},
    /** Optional deterministic gate used only by direct engine tests inside serialized delivery. */
    private val beforeReaderDeliveryTestGate: suspend () -> Unit = {},
    /** Optional deterministic gate used only by direct engine tests before outcome delivery. */
    private val beforeTicketOutcomeDeliveryTestGate: suspend () -> Unit = {},
    /** Optional deterministic gate before first classification of a replacement disposition. */
    private val beforeReplacementDispositionClassificationTestGate: suspend () -> Unit = {},
    /** Optional deterministic gate used only by direct engine tests before fetch settlement. */
    private val beforeFetchSettlementTestGate: suspend () -> Unit = {},
    /** Store-local fence shared by RealStore; direct tests receive an isolated coordinator. */
    private val maintenanceCoordinator: MaintenanceCoordinator = MaintenanceCoordinator(),
    /** Serializes acknowledgements with watermarks without draining ordinary fetch commits. */
    private val acknowledgementCoordinator: MaintenanceCoordinator = MaintenanceCoordinator(),
    /** Null keeps every telemetry hook and fetch-duration allocation off the unconfigured path. */
    private val telemetry: StoreTelemetry? = null,
    /** Store-level advisory bus; direct engine tests receive an isolated equivalent by default. */
    private val events: MutableSharedFlow<KeyEvents> =
        MutableSharedFlow(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        ),
    /** Null preserves the direct-residence path without projection allocations. */
    private val overlay: Overlay<K, V>? = null,
    /** Deterministic direct-test gate after Pending and before invoking Overlay.apply. */
    private val beforeProjectionApplyTestGate: suspend (V?) -> Unit = {},
    /** Deterministic direct-test gate after Overlay.apply and before the commit recheck. */
    private val afterProjectionApplyTestGate: suspend (V?) -> Unit = {},
    /** Deterministic direct-test gate before serialized projection snapshot delivery. */
    private val beforeProjectionDeliveryLockTestGate: suspend () -> Unit = {},
    /** Deterministic direct-test gate inside serialized projection snapshot delivery. */
    private val beforeProjectionDeliveryTestGate: suspend () -> Unit = {},
    /** Deterministic direct-test gate after serialized projection snapshot delivery. */
    private val afterProjectionDeliveryTestGate: suspend () -> Unit = {},
    /** Deterministic direct-test gate before a readiness waiter suspends on both state flows. */
    private val beforeProjectionReadinessWaitTestGate: suspend () -> Unit = {},
    /** Deterministic direct-test gate after coherent base capture and before authorization. */
    private val beforeProjectionAuthorizationTestGate: suspend () -> Unit = {},
    /** Deterministic direct-test gate after adapter publication and before raw observation capture. */
    private val beforeRawReaderObservationTestGate: suspend (V?) -> Unit = {},
    /** Deterministic direct-test gate between the final initial snapshot and origin classification. */
    private val beforeInitialOriginClassificationTestGate: suspend () -> Unit = {},
) {
    private val stateLock = Mutex()
    private val writeLock = Mutex()

    /** Number of the last save that began. Written only while [writeLock] is held. */
    private val lastSaveNumber = MutableStateFlow(0L)

    /**
     * Counts the answers of fetches and the applied writes that the engine began to save. That includes
     * deletions, "not modified", and saves that fail. Acknowledgements don't count, and a clear raises
     * the stale epoch instead. Written while [writeLock] and [stateLock] are held, so it can't change
     * during a save.
     */
    private var changeSequence = 0L
    private val freshnessIdentity = Any()
    private val statusRecoveryRequired = MutableStateFlow(false)
    private val engineJob: Job = checkNotNull(engineScope.coroutineContext[Job])
    private val closeSignal: Job = Job(engineJob)

    private val mutableState = MutableStateFlow(KeyState.Initial)
    internal val state: StateFlow<KeyState> = mutableState.asStateFlow()

    private val residence = MutableStateFlow<ValueEnvelope<V>?>(null)

    /** Changed only by [replaceResidenceLocked] while stateLock is held. */
    private var residenceRevision: Long = 0L

    /**
     * The fetch whose slot settled at commit and whose source-of-truth write and success
     * bookkeeping have not yet returned. Residence and durable status still read as stale during
     * that tail, so fetch-requiring demand joins this ticket instead of launching another fetch,
     * except MustBeFresh and a MaxAge bound that the committing value already exceeds.
     * Read and written only while stateLock is held; cleared when the ticket settles.
     */
    private var committingFetch: FetchTicket? = null

    /**
     * The key state the committing ticket's value was stamped against. A clear or invalidate that
     * runs after the tail releases writeLock, but before the ticket settles, advances an epoch the
     * committed value does not reflect, so demand stops joining it. Read and written only while
     * stateLock is held.
     */
    private var committingFetchState: KeyState? = null

    /**
     * Namespace and global freshness versions current when the latest recorded success became
     * visible. A watermark can advance after a fetched value reaches collectors but before its
     * success sequence is assigned; durable status then reads fresh even though the watermark
     * followed the visible value. Read and written only while stateLock is held; null after a
     * clear.
     */
    private var successVisibility: Pair<Any?, Any>? = null

    private fun clearCommittingFetchLocked() {
        committingFetch = null
        committingFetchState = null
    }

    /** Exists only for configured engines and immediately obsoletes revision-bound waiters. */
    private val projectionResidence: MutableStateFlow<ProjectionResidence<V>>? =
        overlay?.let {
            MutableStateFlow(
                ProjectionResidence(
                    ProjectionBase(
                        envelope = null,
                        revision = residenceRevision,
                    ),
                ),
            )
        }

    /** Latest single-writer state; null is the allocation-free unconfigured path. */
    private val projectionSnapshot: MutableStateFlow<ProjectionSnapshot<V>>? =
        overlay?.let { MutableStateFlow(ProjectionSnapshot.Uninitialized) }

    /** Advanced only by the projection writer while publishing Pending or Terminal. */
    private var projectionGeneration: Long = 0L

    /** Lock-serialized source-order boundary for raw observations and active SoT writes. */
    private val writeObservationBoundary =
        MutableStateFlow(
            WriteObservationBoundary(
                readerGen = 0L,
                observedAttribution = null,
                activeAttribution = null,
                successfulSequence = 0L,
                latestRawSequence = 0L,
                activeRawPhase = ActiveRawPhase.Unobserved,
                readerSession = 0L,
                readerSessionActive = false,
                pendingWriteAttribution = null,
                pendingWriteFollowsUnreportedWrite = false,
            ),
        )

    /** Latest durable resolution of raw observations ordered before a successful write return. */
    private var rawCommitResolution: RawCommitResolution<V>? = null

    /**
     * The value of the last fetch if saving it threw. The source can hold it anyway, for example if
     * code that runs after the commit threw. A row with this value then keeps the metadata of the
     * fetch. Without that, a stream would find the row stale and fetch again, and if every save
     * throws, it would do so without end. Guarded by [stateLock].
     */
    private var fetchedValueOfFailedSave: AttributionTag? = null

    /** Completion fence for a destructive persistence mutation; guarded by [stateLock]. */
    private var destructiveMutationBarrier: CompletableDeferred<Unit>? = null

    /**
     * True while the source deletes a row because a fetch found it deleted. Guarded by [stateLock].
     */
    private var fetchedDeletionRuns = false

    /**
     * True from a store-scoped clear's supersede sweep until that clear ends. The sweep advances
     * the reader generation before the bulk source-of-truth delete; a reader session opened in
     * that window would observe the row the delete is about to remove and reinstall it as an
     * external row.
     */
    private val storeScopedClearReaderHold = MutableStateFlow(false)

    /**
     * True from the decision to restart the raw reader session until the next session opens. No
     * session is active in between, but the open reader still delivers the current row.
     */
    private val readerRestarting = MutableStateFlow(false)

    /**
     * Set when a write or delete throws, because the source can have saved it anyway. The resident
     * value then stays until the current row replaces it. That row comes from a reader session after
     * this one, or from the next read if no reader is open. Guarded by [stateLock].
     */
    private var failedWrite: FailedWrite? = null

    /**
     * The last save until another row replaces its value. The source can save a value as a row that is
     * not equal to it. Such a row keeps the metadata of the save. Without that, a stream would find
     * each such row stale and fetch again without end. Guarded by [stateLock].
     */
    private var lastSave: LastSave<V>? = null

    /**
     * True if reading a row back after a save returned the saved value. False if another row counted
     * as the row of a save. Null if neither is known, for example after another row replaced a saved
     * value although this was true, because another writer can have saved that row. Unless this is
     * true, each save is read back. Guarded by [stateLock].
     */
    private var savesEqualRows: Boolean? = null

    /**
     * The number of streams that are collected, also while they have not opened a reader. Guarded by
     * [stateLock].
     */
    private var openStreams = 0

    /** Counts the requests of [queryAgainLocked]. Written only while [stateLock] is held. */
    private val queryRequests = MutableStateFlow(0L)

    /**
     * One retrying adapter pipeline shared by every active collector for this key.
     *
     * Adapter invocation and collection failures are converted before engine mapping. A mapping
     * or transition defect therefore remains fatal instead of being mislabeled and retried as a
     * persistence outage.
     */
    private val readerRecords: SharedFlow<ReaderRecord<V>> =
        combine(state.map { it.readerGen }.distinctUntilChanged(), queryRequests) { readerGen, _ -> readerGen }
            .flatMapLatest { readerGen ->
                var failureReportedForEpisode = false
                flow {
                    storeScopedClearReaderHold.first { held -> !held }
                    // The state and the boundary change generation together under stateLock.
                    val readerSession =
                        stateLock.withLock { beginRawReaderSession(readerGen) }
                    try {
                        emitAll(sot.reader(key))
                    } finally {
                        endRawReaderSession(readerGen, readerSession)
                    }
                }
                    .map<V?, RawReaderEvent<V>> { value ->
                        failureReportedForEpisode = false
                        try {
                            beforeRawReaderObservationTestGate(value)
                            rawReaderRow(readerGen, value)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: Throwable) {
                            throw RawObservationFailure(failure)
                        }
                    }
                    .onCompletion { cause ->
                        if (cause == null) {
                            error(
                                "SourceOfTruth.reader completed normally for key " +
                                    "'${keyId.namespace}/${keyId.canonicalId}'.",
                            )
                        }
                    }
                    .retryWhen { failure, _ ->
                        if (failure is CancellationException) throw failure
                        if (failure is RawObservationFailure) throw failure.engineFailure
                        if (!failureReportedForEpisode) {
                            emit(RawReaderEvent.Failure(readerException(failure)))
                            failureReportedForEpisode = true
                        }
                        delay(READER_RETRY_DELAY_MILLIS)
                        true
                    }
                    // Retry above this buffer. A failure that crosses it cancels the mapping below,
                    // and `retryWhen` rethrows a failure that also stopped its own collector.
                    .conflate()
                    .transform { event ->
                        when (event) {
                            is RawReaderEvent.Row -> {
                                beforeReaderRecordMappingTestGate()
                                toRecord(readerGen, event)?.let { emit(it) }
                                event.forSecondWrite()
                                    ?.let { toRecord(readerGen, it) }
                                    ?.let { emit(it) }
                            }
                            is RawReaderEvent.Failure ->
                                readerFailureRecord(readerGen, event.exception)?.let { emit(it) }
                        }
                    }
                    .retryWhen { failure, _ ->
                        if (failure is RestartRawReaderSession) {
                            // The restart can drop a failure that was still in the buffer.
                            failureReportedForEpisode = false
                            true
                        } else {
                            throw failure
                        }
                    }
            }
            .onCompletion {
                withContext(NonCancellable) {
                    stateLock.withLock {
                        readerRestarting.value = false
                        forgetSaveLocked()
                    }
                }
            }
            .shareIn(
                scope = engineScope,
                started =
                    SharingStarted.WhileSubscribed(
                        stopTimeoutMillis = READER_PIPELINE_GRACE_MILLIS,
                        replayExpirationMillis = 0L,
                    ),
                replay = 1,
            )

    init {
        overlay?.let { configured ->
            engineScope.launch { runProjectionWriter(configured) }
        }
    }

    /** Quiescent for idling: no fetch owns the slot. All other work holds registry references. */
    internal fun isQuiescentForIdle(): Boolean = state.value.fetch is FetchSlot.Idle

    /** Destroys a quiescent, unreferenced engine; nothing user-visible is running by definition. */
    internal fun destroy() {
        engineScope.cancel(CancellationException(ENGINE_EVICTED_MESSAGE))
    }

    /** Assigns residence and advances its revision for every accepted observation or mutation. */
    private fun replaceResidenceLocked(
        envelope: ValueEnvelope<V>?,
        preserveProjectionAuthorizationLineage: Boolean = false,
    ): Long {
        val nextProjectionAuthorizationLineage =
            projectionResidence?.let { projection ->
                when {
                    envelope == null -> null
                    preserveProjectionAuthorizationLineage ->
                        checkNotNull(projection.value.base.authorizationLineage) {
                            "A metadata successor requires an existing projection lineage."
                        }
                    else -> ProjectionAuthorizationLineage()
                }
            }
        residence.value = envelope
        residenceRevision += 1L
        projectionResidence?.value =
            ProjectionResidence(
                ProjectionBase(
                    // A StateFlow keeps its old envelope when the new one is equal, and deliveries
                    // must match the projection base by identity.
                    envelope = residence.value,
                    revision = residenceRevision,
                    authorizationLineage = nextProjectionAuthorizationLineage,
                ),
            )
        return residenceRevision
    }

    /**
     * Records that a write threw, and makes an open reader query the source again. [byFetch] is true
     * for the write or delete of a fetched answer.
     */
    private fun rereadAfterFailedWriteLocked(byFetch: Boolean) {
        failedWrite =
            FailedWrite(
                readerSession = writeObservationBoundary.value.readerSession,
                byFetch = byFetch || failedWrite?.byFetch == true,
            )
        queryAgainLocked()
    }

    /** Remembers the save of [value]. Returns it if [readBack] has to read its row. */
    private fun rememberSaveLocked(value: V): LastSave<V>? {
        forgetSaveLocked()
        // Without a stream, the next row can be reported much later.
        if (openStreams == 0) return null
        return LastSave(value).also { lastSave = it }.takeUnless { savesEqualRows == true }
    }

    /**
     * Reads the row of [save] once. If it is equal to the saved value, a different row that is
     * reported later belongs to another writer.
     */
    private fun readBack(save: LastSave<V>) {
        save.read =
            engineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val row =
                    try {
                        sot.reader(key).first()
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Throwable) {
                        return@launch // An open reader reports its own failure.
                    }
                stateLock.withLock {
                    if (lastSave === save && row == save.value) {
                        savesEqualRows = true
                        forgetSaveLocked()
                    }
                }
            }
    }

    private fun forgetSaveLocked() {
        lastSave?.read?.cancel()
        lastSave = null
    }

    /** True if the source can hold another row than [residence], and no open reader will tell. */
    private fun residenceNeedsRereadLocked(): Boolean =
        failedWrite != null &&
            !readerRestarting.value &&
            !writeObservationBoundary.value.readerSessionActive

    /** Returns the configured projection base only when it names this exact residence snapshot. */
    private fun projectionBaseLocked(
        envelope: ValueEnvelope<V>?,
        revision: Long,
    ): ProjectionBase<V>? =
        projectionResidence?.value?.base?.takeIf { base ->
            base.envelope === envelope && base.revision == revision
        }

    /** Serially accepts residence and overlay triggers and computes outside every Store lock. */
    private suspend fun runProjectionWriter(configured: Overlay<K, V>) {
        val residenceTriggers = checkNotNull(projectionResidence).map { Unit }
        val overlayTriggers =
            configured.changes
                .filter { changed -> KeyId.from(changed) == keyId }
                .map { Unit }
                .catch { failure ->
                    // Downstream/parent cancellation stays transparent, preserving an apply failure.
                    if (failure is CancellationException && engineJob.isActive) {
                        throw ProjectionChangesFailure(failure)
                    }
                    throw failure
                }
        // A signal sent before the subscription can be lost. Subscribing before the first projection
        // is enough, because that projection includes every change made until then.
        val triggers =
            channelFlow {
                launch(start = CoroutineStart.UNDISPATCHED) { overlayTriggers.collect { send(it) } }
                residenceTriggers.collect { send(it) }
            }
        try {
            triggers.collect {
                val pending =
                    stateLock.withLock {
                        val base = checkNotNull(projectionResidence).value.base
                        projectionGeneration += 1L
                        ProjectionSnapshot.Pending(
                            base = base,
                            generation = projectionGeneration,
                        ).also { projection ->
                            checkNotNull(projectionSnapshot).value = projection
                        }
                    }
                val baseValue = pending.base.envelope?.value
                beforeProjectionApplyTestGate(baseValue)
                val output = configured.apply(key, baseValue, pending.base.envelope?.sourceAdoption)
                afterProjectionApplyTestGate(baseValue)
                val projection =
                    when {
                        pending.base.envelope != null &&
                            output == pending.base.envelope.value ->
                            Projection.Value(pending.base.envelope)

                        output == null -> Projection.Absent
                        else -> Projection.Overlaid(output)
                    }
                stateLock.withLock {
                    val currentResidence = checkNotNull(projectionResidence).value.base
                    val currentSnapshot = checkNotNull(projectionSnapshot).value
                    if (
                        currentResidence.matches(pending.base) &&
                        currentSnapshot is ProjectionSnapshot.Pending &&
                        currentSnapshot.generation == pending.generation
                    ) {
                        projectionSnapshot.value =
                            ProjectionSnapshot.Ready(
                                base = pending.base,
                                generation = pending.generation,
                                projection = projection,
                            )
                    }
                }
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException && !engineJob.isActive) throw failure
            val terminalFailure =
                (failure as? ProjectionChangesFailure)?.projectionCause ?: failure
            stateLock.withLock {
                projectionGeneration += 1L
                checkNotNull(projectionSnapshot).value =
                    ProjectionSnapshot.Terminal(
                        generation = projectionGeneration,
                        failure = terminalFailure,
                    )
            }
        }
    }

    private fun restartRawReaderSession(): Nothing {
        readerRestarting.value = true
        throw RestartRawReaderSession()
    }

    /** Replaces the active reader session, so the source reports its current row again. */
    private fun queryAgainLocked() {
        if (!writeObservationBoundary.value.readerSessionActive) return
        readerRestarting.value = true
        queryRequests.value += 1L
    }

    /** Opens one upstream reader session and retires any fence from a cancelled predecessor. */
    private fun beginRawReaderSession(readerGen: Long): Long {
        val opened =
            updateWriteObservationBoundary { current ->
                if (current.readerGen != readerGen) {
                    current
                } else {
                    val nextSession = current.readerSession + 1L
                    current.copy(
                        readerSession = nextSession,
                        readerSessionActive = true,
                        pendingWriteAttribution = null,
                    )
                }
            }
        readerRestarting.value = false
        return opened.readerSession
    }

    /** Retires only the matching session; a newer reader must keep its own boundary state. */
    private fun endRawReaderSession(
        readerGen: Long,
        readerSession: Long,
    ) {
        updateWriteObservationBoundary { current ->
            if (current.readerGen == readerGen && current.readerSession == readerSession) {
                current.copy(
                    readerSessionActive = false,
                    pendingWriteAttribution = null,
                )
            } else {
                current
            }
        }
    }

    /** Captures source order and active-write provenance under [stateLock] before conflation. */
    private suspend fun rawReaderRow(
        readerGen: Long,
        value: V?,
    ): RawReaderEvent.Row<V> =
        stateLock.withLock { captureRawReaderRowLocked(readerGen, value) }

    /** Allocates one raw token; the return-boundary CAS may race but mapping cannot. */
    private fun captureRawReaderRowLocked(
        readerGen: Long,
        value: V?,
    ): RawReaderEvent.Row<V> {
        while (true) {
            val current = writeObservationBoundary.value
            if (current.readerGen != readerGen) {
                return RawReaderEvent.Row(
                    value = value,
                    readerGen = readerGen,
                    rawObservationSequence = current.latestRawSequence,
                    attributionAtObservation = current.observedAttribution,
                    successfulWriteSequenceAtObservation = current.successfulSequence,
                    readerSession = current.readerSession,
                    activeWriteAttributionAtObservation = current.activeAttribution,
                    followedMatchingActiveWriteRow = false,
                    pendingCommitFenceAtObservation = false,
                )
            }

            val nextSequence = current.latestRawSequence + 1L
            // A live reader can have pre-return notifications queued upstream. The exact
            // writer-current closes that fence; observations after it are later authority.
            val pendingWriteAttribution = current.pendingWriteAttribution
            val activeWriteAttribution = current.activeAttribution
            val activeAttributionAtObservation =
                when {
                    pendingWriteAttribution == null -> activeWriteAttribution
                    value != null && pendingWriteAttribution.value == value ->
                        pendingWriteAttribution
                    value != null && activeWriteAttribution?.value == value ->
                        activeWriteAttribution
                    else -> pendingWriteAttribution
                }
            val observation =
                RawWriteObservation(
                    readerGen = readerGen,
                    rawSequence = nextSequence,
                    value = value,
                    attributionAtObservation = current.observedAttribution,
                    activeWriteAttributionAtObservation = activeAttributionAtObservation,
                    successfulWriteSequenceAtObservation = current.successfulSequence,
                )
            val activeObservation =
                if (activeAttributionAtObservation === activeWriteAttribution) {
                    observation
                } else {
                    observation.copy(
                        activeWriteAttributionAtObservation = activeWriteAttribution,
                    )
                }
            val matchingActiveAttribution = activeObservation.matchingWriterAttribution()
            val followedMatchingActiveWriteRow =
                activeWriteAttribution != null &&
                    matchingActiveAttribution == null &&
                    (current.activeRawPhase is ActiveRawPhase.Matching ||
                        current.activeRawPhase is ActiveRawPhase.OtherAfterMatching)
            val nextPhase =
                if (activeWriteAttribution == null) {
                    current.activeRawPhase
                } else if (matchingActiveAttribution != null) {
                    ActiveRawPhase.Matching(activeObservation, matchingActiveAttribution)
                } else {
                    when (current.activeRawPhase) {
                        is ActiveRawPhase.Matching ->
                            ActiveRawPhase.OtherAfterMatching(
                                matchingObservation = current.activeRawPhase.observation,
                                observation = activeObservation,
                            )

                        is ActiveRawPhase.OtherAfterMatching ->
                            ActiveRawPhase.OtherAfterMatching(
                                matchingObservation =
                                    current.activeRawPhase.matchingObservation,
                                observation = activeObservation,
                            )

                        ActiveRawPhase.Unobserved,
                        is ActiveRawPhase.OtherBeforeMatching,
                        -> ActiveRawPhase.OtherBeforeMatching(activeObservation)
                    }
                }
            // A row that matches only the active write leaves the fence in place, because an
            // earlier write can have saved the same value.
            val fenceEnds =
                value != null &&
                    pendingWriteAttribution?.value == value &&
                    !current.pendingWriteFollowsUnreportedWrite
            val updated =
                current.copy(
                    latestRawSequence = nextSequence,
                    activeRawPhase = nextPhase,
                    pendingWriteAttribution = pendingWriteAttribution.takeUnless { fenceEnds },
                )
            if (writeObservationBoundary.compareAndSet(current, updated)) {
                return RawReaderEvent.Row(
                    value = value,
                    readerGen = readerGen,
                    rawObservationSequence = nextSequence,
                    attributionAtObservation = observation.attributionAtObservation,
                    successfulWriteSequenceAtObservation =
                        observation.successfulWriteSequenceAtObservation,
                    readerSession = current.readerSession,
                    activeWriteAttributionAtObservation =
                        observation.activeWriteAttributionAtObservation,
                    followedMatchingActiveWriteRow = followedMatchingActiveWriteRow,
                    pendingCommitFenceAtObservation =
                        pendingWriteAttribution != null &&
                            activeAttributionAtObservation === pendingWriteAttribution,
                    secondWriteAtObservation =
                        matchingActiveAttribution.takeIf { it !== activeAttributionAtObservation },
                )
            }
        }
    }

    /** Mirrors lock-owned state into the source-order boundary while [stateLock] is held. */
    private fun syncObservedAttributionLocked(state: KeyState) {
        val generationChanged = writeObservationBoundary.value.readerGen != state.readerGen
        if (generationChanged) {
            rawCommitResolution = null
            fetchedValueOfFailedSave = null
            failedWrite = null
            forgetSaveLocked()
        }
        updateWriteObservationBoundary { current ->
            if (current.readerGen == state.readerGen) {
                current.copy(observedAttribution = state.attribution)
            } else {
                current.copy(
                    readerGen = state.readerGen,
                    observedAttribution = state.attribution,
                    activeAttribution = null,
                    activeRawPhase = ActiveRawPhase.Unobserved,
                    readerSessionActive = false,
                    pendingWriteAttribution = null,
                )
            }
        }
    }

    /** Applies one CAS-loop boundary update and preserves concurrent raw observations. */
    private inline fun updateWriteObservationBoundary(
        transform: (WriteObservationBoundary) -> WriteObservationBoundary,
    ): WriteObservationBoundary {
        while (true) {
            val current = writeObservationBoundary.value
            val updated = transform(current)
            if (writeObservationBoundary.compareAndSet(current, updated)) return updated
        }
    }

    /** Applies one pure event while serializing the state swap. */
    private suspend fun applyEvent(event: KeyEvent): KeyEffect =
        stateLock.withLock {
            val result = transition(mutableState.value, event)
            mutableState.value = result.state
            syncObservedAttributionLocked(result.state)
            result.effect
        }

    /** Maps a reader row only after any exact writer attribution becomes durably committed. */
    private suspend fun toRecord(
        readerGen: Long,
        event: RawReaderEvent.Row<V>,
    ): ReaderRecord<V>? {
        var prepared: PreparedReaderRow? = null
        var decided = false
        val immediate =
            stateLock.withLock {
                val snapshot = mutableState.value
                if (snapshot.readerGen != readerGen) return@withLock null
                if (isSupersededRawObservation(event)) {
                    decided = true
                    return@withLock null
                }
                if (predatesFailedWriteLocked(event)) {
                    decided = true
                    return@withLock null
                }
                rawCommitResolution
                    ?.takeIf {
                        it.readerGen == readerGen &&
                            event.rawObservationSequence <= it.rawCommitCutoff
                    }
                    ?.let { resolution ->
                        decided = true
                        return@withLock if (
                            event.rawObservationSequence ==
                            resolution.authoritativeRawSequence
                        ) {
                            recordFromConvergedRawLocked(event, resolution)
                                ?: recordForConfirmFreshAdvancedEnvelopeLocked(
                                    event = event,
                                    resolution = resolution,
                                    consumedAttributionOverride = null,
                                )
                        } else {
                            null
                        }
                    }
                // A fenced mismatch is ambiguous with a notification queued before the
                // writer-current. It cannot map directly; a committed owner replaces the reader
                // so that only the new session's current row can establish later authority.
                if (event.pendingCommitFenceAtObservation) {
                    val ownerAttribution =
                        checkNotNull(event.activeWriteAttributionAtObservation)
                    val matchingAttribution =
                        ownerAttribution.takeIf {
                            event.value != null && it.value == event.value
                        }
                    when (val disposition = ownerAttribution.owner.disposition.value) {
                        is FetchDisposition.Committed -> {
                            decided = true
                            return@withLock if (
                                matchingAttribution != null &&
                                disposition.attribution === ownerAttribution
                            ) {
                                recordForExactWriterEnvelopeLocked(
                                    event = event,
                                    attribution = ownerAttribution,
                                    consumedAttribution = null,
                                ) ?: recordForCurrentSameValueEnvelopeLocked(
                                    event = event,
                                    consumedAttribution = null,
                                )
                            } else {
                                if (
                                    matchingAttribution == null &&
                                    disposition.attribution === ownerAttribution &&
                                    pendingFenceStillActiveLocked(event, ownerAttribution)
                                ) {
                                    restartRawReaderSession()
                                }
                                null
                            }
                        }

                        FetchDisposition.InFlight,
                        is FetchDisposition.Committing,
                        -> {
                            prepared =
                                PreparedReaderRow(
                                    consumedAttribution = null,
                                    ownerAttribution = ownerAttribution,
                                    matchingAttribution = matchingAttribution,
                                    dropNonmatchingOnCommit = true,
                                )
                            return@withLock null
                        }

                        else -> {
                            decided = true
                            return@withLock null
                        }
                    }
                }

                val consumed =
                    transition(
                        snapshot,
                        KeyEvent.ConsumeAttribution(event.attributionAtObservation),
                    )
                mutableState.value = consumed.state
                syncObservedAttributionLocked(consumed.state)
                val tag = (consumed.effect as KeyEffect.Consumed).tag
                val value = event.value
                val matchingAttribution =
                    value?.let {
                        when {
                            tag?.value == value -> tag
                            tag == null &&
                                event.activeWriteAttributionAtObservation?.value == value ->
                                event.activeWriteAttributionAtObservation
                            else -> null
                        }
                    }
                val activeAttribution = event.activeWriteAttributionAtObservation
                val activeDisposition = activeAttribution?.owner?.disposition?.value
                // If the source saves other rows, this can be the row of the active write.
                val postReturnOrPostMatchProvisional =
                    matchingAttribution == null &&
                        activeDisposition is FetchDisposition.Committing &&
                        activeDisposition.attribution === activeAttribution &&
                        (event.successfulWriteSequenceAtObservation >
                            activeDisposition.successfulWriteSequenceAtStart ||
                            event.followedMatchingActiveWriteRow ||
                            (value != null && savesEqualRows == false))
                if (postReturnOrPostMatchProvisional) {
                    prepared =
                        PreparedReaderRow(
                            consumedAttribution = tag,
                            ownerAttribution = checkNotNull(activeAttribution),
                            matchingAttribution = null,
                            dropNonmatchingOnCommit = false,
                        )
                    null
                } else if (matchingAttribution == null) {
                    decided = true
                    mapReaderRowLocked(
                        readerGen = readerGen,
                        event = event,
                        tag = tag,
                        matchingAttribution = null,
                    )
                } else {
                    when (val disposition = matchingAttribution.owner.disposition.value) {
                        is FetchDisposition.Committed -> {
                            decided = true
                            if (disposition.attribution !== matchingAttribution) {
                                null
                            } else {
                                recordForExactWriterEnvelopeLocked(
                                    event = event,
                                    attribution = matchingAttribution,
                                    consumedAttribution = tag,
                                ) ?: recordForCurrentSameValueEnvelopeLocked(
                                    event = event,
                                    consumedAttribution = tag,
                                )
                            }
                        }

                        FetchDisposition.InFlight,
                        is FetchDisposition.Committing,
                        -> {
                            prepared =
                                PreparedReaderRow(
                                    consumedAttribution = tag,
                                    ownerAttribution = matchingAttribution,
                                    matchingAttribution = matchingAttribution,
                                    dropNonmatchingOnCommit = false,
                                )
                            null
                        }

                        // The write can have saved the row before it failed, or another writer can
                        // have saved the same value. The row can also be older than a newer save, so
                        // query the source again.
                        FetchDisposition.Failed,
                        FetchDisposition.Cancelled,
                        -> restartRawReaderSession()

                        else -> {
                            decided = true
                            null
                        }
                    }
                }
            }
        if (decided) return immediate
        val provisionalRow = prepared ?: return immediate

        val ownerAttribution = provisionalRow.ownerAttribution
        val owner = ownerAttribution.owner
        val disposition =
            when (val current = owner.disposition.value) {
                FetchDisposition.InFlight,
                is FetchDisposition.Committing,
                ->
                    owner.disposition.first { candidate ->
                        candidate !== FetchDisposition.InFlight &&
                            candidate !is FetchDisposition.Committing
                    }

                else -> current
            }
        val writeFailed =
            disposition === FetchDisposition.Failed ||
                disposition === FetchDisposition.Cancelled
        val matchingAttribution = provisionalRow.matchingAttribution.takeUnless { writeFailed }
        val committed = disposition as? FetchDisposition.Committed
        if (committed != null && committed.attribution !== ownerAttribution) {
            return null
        }
        val restartFencedMismatch =
            committed != null &&
                provisionalRow.dropNonmatchingOnCommit &&
                matchingAttribution == null
        if (committed == null && !writeFailed) return null
        // A terminal failed owner cannot lend its consumed tag to the resumed row. With no tag,
        // an equal live predecessor envelope stays unchanged while different content remains SOT.
        val retainedConsumedAttribution =
            provisionalRow.consumedAttribution.takeUnless { writeFailed }

        return stateLock.withLock {
            if (mutableState.value.readerGen != readerGen) return@withLock null
            if (isSupersededRawObservation(event)) return@withLock null
            rawCommitResolution
                ?.takeIf {
                    it.readerGen == readerGen &&
                        event.rawObservationSequence <= it.rawCommitCutoff
                }
                ?.let { resolution ->
                    return@withLock if (
                        event.rawObservationSequence == resolution.authoritativeRawSequence
                    ) {
                        recordFromConvergedRawLocked(
                            event = event,
                            resolution = resolution,
                            consumedAttributionOverride =
                                retainedConsumedAttribution,
                        ) ?: recordForConfirmFreshAdvancedEnvelopeLocked(
                            event = event,
                            resolution = resolution,
                            consumedAttributionOverride =
                                retainedConsumedAttribution,
                        )
                    } else {
                        null
                    }
                }
            if (writeFailed && provisionalRow.matchingAttribution != null) restartRawReaderSession()
            if (predatesFailedWriteLocked(event)) return@withLock null
            if (restartFencedMismatch) {
                if (pendingFenceStillActiveLocked(event, ownerAttribution)) {
                    restartRawReaderSession()
                }
                return@withLock null
            }
            if (matchingAttribution != null) {
                recordForExactWriterEnvelopeLocked(
                    event = event,
                    attribution = matchingAttribution,
                    consumedAttribution = retainedConsumedAttribution,
                ) ?: recordForCurrentSameValueEnvelopeLocked(
                    event = event,
                    consumedAttribution = retainedConsumedAttribution,
                )
            } else {
                mapReaderRowLocked(
                    readerGen = readerGen,
                    event = event,
                    tag = retainedConsumedAttribution,
                    matchingAttribution = null,
                )
            }
        }
    }

    /** True only while this event still belongs to the unresolved live-session fence. */
    private fun pendingFenceStillActiveLocked(
        event: RawReaderEvent.Row<V>,
        attribution: AttributionTag,
    ): Boolean {
        val boundary = writeObservationBoundary.value
        return boundary.readerGen == event.readerGen &&
            boundary.readerSessionActive &&
            boundary.pendingWriteAttribution === attribution
    }

    /**
     * True if the reader session of this row began before the last write that threw. The row can be
     * older than that write, and a later session or the next read gets the current row.
     */
    private fun predatesFailedWriteLocked(event: RawReaderEvent.Row<V>): Boolean =
        failedWrite?.let { event.readerSession <= it.readerSession } == true

    /** True when conflate has already observed a newer row/absence in this reader generation. */
    private fun isSupersededRawObservation(event: RawReaderEvent.Row<V>): Boolean {
        val boundary = writeObservationBoundary.value
        return boundary.readerGen == event.readerGen &&
            boundary.latestRawSequence > event.rawObservationSequence
    }

    /** Reuses commit-side convergence without mutating residence or advancing its revision. */
    private fun recordFromConvergedRawLocked(
        event: RawReaderEvent.Row<V>,
        resolution: RawCommitResolution<V>,
        consumedAttributionOverride: AttributionTag? = null,
    ): ReaderRecord<V>? {
        if (residenceRevision != resolution.residenceRevision) return null
        if (residence.value !== resolution.envelope) return null
        val value = event.value
        return if (value == null) {
            if (resolution.envelope != null) return null
            ReaderRecord.Absent(
                readerGen = event.readerGen,
                residenceRevision = residenceRevision,
                successfulWriteSequenceAtObservation =
                    event.successfulWriteSequenceAtObservation,
                consumedAttribution =
                    consumedAttributionOverride ?: resolution.consumedAttribution,
                activeWriteAttributionAtObservation =
                    event.activeWriteAttributionAtObservation,
                rawObservationSequence = event.rawObservationSequence,
            )
        } else {
            val envelope = resolution.envelope ?: return null
            if (envelope.value != value) return null
            ReaderRecord.Row(
                envelope = envelope,
                readerGen = event.readerGen,
                residenceRevision = residenceRevision,
                successfulWriteSequenceAtObservation =
                    event.successfulWriteSequenceAtObservation,
                consumedAttribution =
                    consumedAttributionOverride ?: resolution.consumedAttribution,
                activeWriteAttributionAtObservation =
                    event.activeWriteAttributionAtObservation,
                rawObservationSequence = event.rawObservationSequence,
            )
        }
    }

    /**
     * Reuses only an envelope advanced by confirmFresh or by a 304, for the exact committed raw
     * writer token.
     */
    private fun recordForConfirmFreshAdvancedEnvelopeLocked(
        event: RawReaderEvent.Row<V>,
        resolution: RawCommitResolution<V>,
        consumedAttributionOverride: AttributionTag?,
    ): ReaderRecord.Row<V>? {
        val value = event.value ?: return null
        val committedEnvelope = resolution.envelope ?: return null
        val currentEnvelope = residence.value ?: return null
        if (residenceRevision <= resolution.residenceRevision) return null
        if (currentEnvelope === committedEnvelope) return null

        val attribution = event.activeWriteAttributionAtObservation ?: return null
        val disposition =
            attribution.owner.disposition.value as? FetchDisposition.Committed ?: return null
        if (disposition.attribution !== attribution) return null
        if (!committedEnvelope.matchesWriterAttribution(value, attribution)) return null

        if (currentEnvelope.value != value) return null
        // A 304 changes the origin to FETCHER, and confirmFresh keeps the origin.
        if (
            currentEnvelope.origin != Origin.FETCHER &&
            currentEnvelope.origin != committedEnvelope.origin
        ) {
            return null
        }
        if (currentEnvelope.sourceAdoption !== committedEnvelope.sourceAdoption) return null
        if (currentEnvelope.meta == null || currentEnvelope.meta === committedEnvelope.meta) {
            return null
        }
        if (currentEnvelope.staleEpochAtCommit < committedEnvelope.staleEpochAtCommit) return null

        return ReaderRecord.Row(
            envelope = currentEnvelope,
            readerGen = event.readerGen,
            residenceRevision = residenceRevision,
            successfulWriteSequenceAtObservation =
                event.successfulWriteSequenceAtObservation,
            consumedAttribution =
                consumedAttributionOverride ?: resolution.consumedAttribution,
            activeWriteAttributionAtObservation =
                event.activeWriteAttributionAtObservation,
            rawObservationSequence = event.rawObservationSequence,
        )
    }

    /** Returns the exact already-installed writer envelope, avoiding a duplicate revision bump. */
    private fun recordForExactWriterEnvelopeLocked(
        event: RawReaderEvent.Row<V>,
        attribution: AttributionTag,
        consumedAttribution: AttributionTag?,
    ): ReaderRecord.Row<V>? {
        val value = event.value ?: return null
        val envelope = residence.value ?: return null
        if (!envelope.matchesWriterAttribution(value, attribution)) return null
        return ReaderRecord.Row(
            envelope = envelope,
            readerGen = event.readerGen,
            residenceRevision = residenceRevision,
            successfulWriteSequenceAtObservation =
                event.successfulWriteSequenceAtObservation,
            consumedAttribution = consumedAttribution,
            activeWriteAttributionAtObservation = event.activeWriteAttributionAtObservation,
            rawObservationSequence = event.rawObservationSequence,
        )
    }

    /** Reuses the live same-value envelope for an exact row after residence advancement. */
    private fun recordForCurrentSameValueEnvelopeLocked(
        event: RawReaderEvent.Row<V>,
        consumedAttribution: AttributionTag?,
    ): ReaderRecord.Row<V>? {
        val value = event.value ?: return null
        val envelope = residence.value ?: return null
        if (envelope.value != value) return null
        if (envelope.sourceAdoption != null &&
            envelope.sourceAdoption !== event.activeWriteAttributionAtObservation?.sourceAdoption
        ) return null
        return ReaderRecord.Row(
            envelope = envelope,
            readerGen = event.readerGen,
            residenceRevision = residenceRevision,
            successfulWriteSequenceAtObservation =
                event.successfulWriteSequenceAtObservation,
            consumedAttribution = consumedAttribution,
            activeWriteAttributionAtObservation = event.activeWriteAttributionAtObservation,
            rawObservationSequence = event.rawObservationSequence,
        )
    }

    private fun ValueEnvelope<V>.matchesWriterAttribution(
        value: Any,
        attribution: AttributionTag,
    ): Boolean =
        this.value == value && isSavedBy(attribution)

    /** True also if the source saved the written value as a row that is not equal to it. */
    private fun ValueEnvelope<V>.isSavedBy(attribution: AttributionTag): Boolean =
        origin == attribution.origin &&
            meta === attribution.meta &&
            staleEpochAtCommit == attribution.staleEpochAtCommit &&
            sourceAdoption === attribution.sourceAdoption &&
            directRevalidationOwner == null

    /** Installs one already-authorized adapter observation while [stateLock] is held. */
    private fun mapReaderRowLocked(
        readerGen: Long,
        event: RawReaderEvent.Row<V>,
        tag: AttributionTag?,
        matchingAttribution: AttributionTag?,
    ): ReaderRecord<V> {
        val value = event.value
        // Rows from before the failed write don't get here.
        val canBeRowOfFailedFetch = failedWrite?.byFetch == true || fetchedChangeRunsLocked(event)
        failedWrite = null
        val saved = lastSave?.value?.takeIf { value != null && it == residence.value?.value && it != value }
        if (value == null || value != lastSave?.value) forgetSaveLocked()
        val isRowOfSave = saved != null && savesEqualRows != true
        if (saved != null) savesEqualRows = if (isRowOfSave) false else null
        val record = if (value == null) {
            val revision = replaceResidenceLocked(null)
            ReaderRecord.Absent(
                readerGen = readerGen,
                residenceRevision = revision,
                successfulWriteSequenceAtObservation =
                    event.successfulWriteSequenceAtObservation,
                consumedAttribution = tag,
                activeWriteAttributionAtObservation =
                    event.activeWriteAttributionAtObservation,
                rawObservationSequence = event.rawObservationSequence,
            )
        } else {
            val current = residence.value
            val fetched = fetchedEnvelopeLocked(value)
            val envelope =
                when {
                    matchingAttribution != null ->
                        ValueEnvelope(
                            value = value,
                            origin = matchingAttribution.origin,
                            meta = matchingAttribution.meta,
                            staleEpochAtCommit = matchingAttribution.staleEpochAtCommit,
                            sourceAdoption = matchingAttribution.sourceAdoption,
                        )

                    fetched != null -> fetched

                    current != null && current.value == value ->
                        if (current.sourceAdoption == null) current else current.copy(sourceAdoption = null)

                    isRowOfSave -> checkNotNull(current).copy(value = value)

                    tag != null ->
                        ValueEnvelope(
                            value = value,
                            origin = Origin.SOT,
                            meta = null,
                            staleEpochAtCommit = mutableState.value.staleEpoch,
                            canBeRowOfFailedFetch = canBeRowOfFailedFetch,
                        )

                    else ->
                        ValueEnvelope(
                            value = value,
                            origin = Origin.SOT,
                            meta = null,
                            staleEpochAtCommit = mutableState.value.staleEpoch,
                            canBeRowOfFailedFetch = canBeRowOfFailedFetch,
                        )
                }
            val revision =
                replaceResidenceLocked(
                    envelope,
                    preserveProjectionAuthorizationLineage = current != null && envelope.value === current.value,
                )
            if (isRowOfSave) {
                rawCommitResolution =
                    rawCommitResolution?.copy(residenceRevision = revision, envelope = residence.value)
            }
            ReaderRecord.Row(
                envelope = envelope,
                readerGen = readerGen,
                residenceRevision = revision,
                successfulWriteSequenceAtObservation =
                    event.successfulWriteSequenceAtObservation,
                consumedAttribution = tag,
                activeWriteAttributionAtObservation =
                    event.activeWriteAttributionAtObservation,
                rawObservationSequence = event.rawObservationSequence,
            )
        }
        return record
    }

    /** True while the source saves a fetched value or a fetched deletion. That can still fail. */
    private fun fetchedChangeRunsLocked(event: RawReaderEvent.Row<V>): Boolean {
        if (fetchedDeletionRuns) return true
        val save = event.activeWriteAttributionAtObservation ?: return false
        return save.origin == Origin.FETCHER &&
            save.owner.disposition.value is FetchDisposition.Committing
    }

    /** Returns [row] with the metadata of the fetch that got it, if saving that answer threw. */
    private fun fetchedEnvelopeLocked(row: V): ValueEnvelope<V>? {
        val fetched = fetchedValueOfFailedSave?.takeIf { it.value == row } ?: return null
        fetchedValueOfFailedSave = null
        val current = residence.value
        if (current?.meta != null && current.value == row) return null
        return ValueEnvelope(
            value = row,
            origin = fetched.origin,
            meta = fetched.meta,
            staleEpochAtCommit = fetched.staleEpochAtCommit,
        )
    }

    /** Converts one adapter outage into a generation-bound record without changing residence. */
    private suspend fun readerFailureRecord(
        readerGen: Long,
        exception: StoreException,
    ): ReaderRecord<V>? =
        stateLock.withLock {
            if (mutableState.value.readerGen != readerGen) return@withLock null
            ReaderRecord.Failure(exception, readerGen, residenceRevision)
        }

    /** Waits out destructive mutation tails, then resolves a queued record against live state. */
    private suspend fun resolveCurrentRecord(record: ReaderRecord<V>): ReaderResolution<V>? {
        while (true) {
            val status = readStatus()
            var barrier: CompletableDeferred<Unit>? = null
            val resolved =
                stateLock.withLock {
                    barrier = destructiveMutationBarrier
                    if (barrier == null) {
                        resolveCurrentRecord(
                            record = record,
                            currentReaderGen = mutableState.value.readerGen,
                            currentResidence = residence.value,
                            currentResidenceRevision = residenceRevision,
                        )?.let { current ->
                            ReaderResolution(
                                record = current,
                                state = mutableState.value,
                                confirmedWriterEnvelope = rawCommitResolution?.envelope,
                                status = status,
                                nowEpochMillis = wallClock.nowEpochMillis(),
                                projectionBase =
                                    when (current) {
                                        is ReaderRecord.Row ->
                                            projectionBaseLocked(
                                                current.envelope,
                                                current.residenceRevision,
                                            )
                                        is ReaderRecord.Absent ->
                                            projectionBaseLocked(
                                                envelope = null,
                                                revision = current.residenceRevision,
                                            )
                                        is ReaderRecord.Failure -> null
                                    },
                            )
                        }
                    } else {
                        null
                    }
                }
            val pending = barrier ?: return resolved
            pending.await()
        }
    }

    /** Installs the fence that prevents reactive delivery from observing a delete mid-tail. */
    private suspend fun beginDestructiveMutation(byFetch: Boolean = false): CompletableDeferred<Unit> =
        stateLock.withLock {
            check(destructiveMutationBarrier == null) {
                "A destructive source-of-truth mutation is already active."
            }
            fetchedDeletionRuns = byFetch
            CompletableDeferred<Unit>().also { destructiveMutationBarrier = it }
        }

    /** Releases a destructive fence on every terminal path without stranding waiting readers. */
    private suspend fun finishDestructiveMutation(barrier: CompletableDeferred<Unit>) {
        try {
            stateLock.withLock {
                if (destructiveMutationBarrier === barrier) {
                    destructiveMutationBarrier = null
                }
            }
        } finally {
            barrier.complete(Unit)
        }
    }

    /** Plans one read against a coherent snapshot. */
    private fun planFor(
        freshness: Freshness,
        snapshot: KeyState,
        envelope: ValueEnvelope<V>?,
        nowEpochMillis: Long,
        status: KeyStatus?,
    ): FetchPlan {
        val unrecorded = isUnrecordedSuccess(envelope, snapshot, status)
        return validator.plan(
            FreshnessContext(
                hasResidentValue = envelope != null,
                meta = envelope?.meta,
                epochStale = statusRecoveryRequired.value ||
                    (envelope != null && envelope.staleEpochAtCommit < snapshot.staleEpoch),
                freshness = freshness,
                nowEpochMillis = nowEpochMillis,
                status = if (unrecorded) status?.withoutStaleMark() else status,
            ),
        )
    }

    /**
     * Returns whether [envelope] was fetched or confirmed after the last invalidation, but the
     * bookkeeper did not record that, because it threw or absorbed its own failure. The key can then
     * still have the stale mark that caused the fetch. A plan that trusted this mark would fetch
     * again after every fetch.
     *
     * Returns `false` if the key was marked stale after the value was saved. The one exception is a
     * mark that another process added to an existing one, because [KeyStatus] does not tell them
     * apart.
     */
    private fun isUnrecordedSuccess(
        envelope: ValueEnvelope<V>?,
        state: KeyState,
        status: KeyStatus?,
    ): Boolean {
        val meta = envelope?.meta as? EngineStoreMeta
        val success = meta?.save?.success?.value ?: return false
        val noSuccessSinceLaunch =
            status?.lastSuccessSequence == success.lastSuccessSequenceAtLaunch
        val isOldMark = noSuccessSinceLaunch && success.durablyStaleAtLaunch
        return (success.bookkeeperThrew || noSuccessSinceLaunch) &&
            (status?.durablyStale != true || isOldMark) &&
            success.freshnessVersions == currentFreshnessVersions() &&
            envelope.staleEpochAtCommit >= state.staleEpoch
    }

    private fun KeyStatus.withoutStaleMark(): KeyStatus =
        KeyStatus(
            meta = meta,
            lastSuccessSequence = lastSuccessSequence,
            lastFailureAtEpochMillis = lastFailureAtEpochMillis,
            consecutiveFailures = consecutiveFailures,
            durablyStale = false,
        )

    private fun planFor(
        freshness: Freshness,
        snapshot: ResidenceSnapshot<V>,
        envelope: ValueEnvelope<V>? = snapshot.envelope,
    ): FetchPlan =
        planFor(
            freshness = freshness,
            snapshot = snapshot.state,
            envelope = envelope,
            nowEpochMillis = snapshot.nowEpochMillis,
            status = snapshot.status,
        )

    /** Plans for one stream. A `MaxAge` stream judges the age of a value by its [ageLimit]. */
    private fun planForStream(
        freshness: Freshness,
        ageLimit: StreamAgeLimit?,
        snapshot: ResidenceSnapshot<V>,
        envelope: ValueEnvelope<V>?,
    ): FetchPlan {
        val meta = envelope?.meta
        val judgedAt =
            if (ageLimit == null || meta == null) {
                snapshot.nowEpochMillis
            } else {
                ageLimit.judgedAt(meta, snapshot.nowEpochMillis)
            }
        return planFor(
            freshness = freshness,
            snapshot = snapshot.copy(nowEpochMillis = judgedAt),
            envelope = envelope,
        )
    }

    private fun staleServingTolerated(freshness: Freshness): Boolean =
        freshness == Freshness.CachedOrFetch || freshness == Freshness.StaleIfError

    /** Recognizes both fetched envelopes and the exact envelope installed by a writer boundary. */
    private fun isEngineConfirmedEnvelope(
        envelope: ValueEnvelope<V>,
        confirmedWriterEnvelope: ValueEnvelope<V>?,
    ): Boolean =
        envelope.origin == Origin.FETCHER || confirmedWriterEnvelope === envelope

    /** Keeps synthetic-writer SOT provenance instead of re-stamping that exact envelope MEMORY. */
    private fun canRestampEngineMemoryOrigin(
        memoryEnvelope: ValueEnvelope<V>?,
        memoryRevision: Long,
        currentEnvelope: ValueEnvelope<V>?,
        currentRevision: Long,
        confirmedWriterEnvelope: ValueEnvelope<V>?,
    ): Boolean =
        canRestampMemoryOrigin(
            memoryEnvelope = memoryEnvelope,
            memoryRevision = memoryRevision,
            currentEnvelope = currentEnvelope,
            currentRevision = currentRevision,
        ) &&
            !(
                memoryEnvelope?.origin == Origin.SOT &&
                    confirmedWriterEnvelope === memoryEnvelope
            )

    private fun revalidatedSatisfiesDemand(
        freshness: Freshness,
        snapshot: ResidenceSnapshot<V>,
        plan: FetchPlan,
    ): Boolean =
        when (freshness) {
            Freshness.MustBeFresh ->
                snapshot.envelope?.let { envelope ->
                    isEngineConfirmedEnvelope(envelope, snapshot.confirmedWriterEnvelope) &&
                        envelope.meta != null &&
                        envelope.staleEpochAtCommit >= snapshot.state.staleEpoch &&
                        (
                            snapshot.status?.durablyStale != true ||
                                isUnrecordedSuccess(envelope, snapshot.state, snapshot.status)
                        )
                } == true

            Freshness.CachedOrFetch,
            Freshness.StaleIfError,
            Freshness.LocalOnly,
            is Freshness.MaxAge,
            -> plan is FetchPlan.Skip
        }

    /** Reserves joined/owned work and returns the exact residence/plan used under stateLock. */
    private suspend fun reserveFetch(
        freshness: Freshness,
        collectorEligibleResidence: ValueEnvelope<V>? = null,
        collectorEligibleRevision: Long? = null,
        enforceCollectorEligibility: Boolean = false,
        ageLimit: StreamAgeLimit? = null,
    ): FetchReservation<V>? {
        while (true) {
            var statusCommittingFetch: FetchTicket? = null
            val statusResidenceRevision =
                stateLock.withLock {
                    statusCommittingFetch = committingFetch
                    residenceRevision
                }
            val status = readStatus()
            var retryStaleStatus = false
            var pendingRevalidationOwner: FetchTicket? = null
            val planned =
                stateLock.withLock {
                    ensureOpen()
                    val now = wallClock.nowEpochMillis()
                    val snapshot = mutableState.value
                    val currentResidence = residence.value
                    // Success bookkeeping does not advance the residence revision, so a commit
                    // that settled after the status read is detected by its ticket instead.
                    if (
                        residenceRevision != statusResidenceRevision ||
                        (statusCommittingFetch != null && committingFetch !== statusCommittingFetch)
                    ) {
                        retryStaleStatus = true
                        return@withLock null
                    }
                    val directOwner = currentResidence?.directRevalidationOwner
                    val directDisposition =
                        directOwner?.disposition?.value as? FetchDisposition.Revalidated
                    if (
                        directOwner != null &&
                        directDisposition?.envelope === currentResidence &&
                        !directOwner.outcome.isCompleted
                    ) {
                        pendingRevalidationOwner = directOwner
                        return@withLock null
                    }
                    val planningResidence =
                        if (
                            enforceCollectorEligibility &&
                            currentResidence?.directRevalidationOwner != null &&
                            currentResidence !== collectorEligibleResidence
                        ) {
                            collectorEligibleResidence
                        } else {
                            currentResidence
                        }
                    val planningRevision =
                        if (planningResidence === currentResidence) {
                            residenceRevision
                        } else {
                            checkNotNull(collectorEligibleRevision) {
                                "A collector-owned historical residence requires its exact revision."
                            }
                        }
                    val plan = planFor(freshness, snapshot, planningResidence, now, status)
                    if (plan is FetchPlan.Skip) {
                        return@withLock null
                    }
                    val committing = committingFetch
                    val committingState = committingFetchState
                    // MustBeFresh shares a fetch only while its slot is in flight. A committing ticket
                    // has settled its slot and its value can already be visible to readers, so
                    // MustBeFresh reserves a new fetch. So does MaxAge once the committing value,
                    // whose age counts from before its write, exceeds the bound. A MaxAge stream
                    // judges that value by its [ageLimit].
                    if (
                        freshness != Freshness.MustBeFresh &&
                        committing != null &&
                        committingState != null &&
                        withinMaxAge(freshness, committingState.attribution?.meta, now, ageLimit) &&
                        snapshot.fetch is FetchSlot.Idle &&
                        snapshot.clearEpoch == committingState.clearEpoch &&
                        snapshot.staleEpoch == committingState.staleEpoch &&
                        committingState.attribution?.staleEpochAtCommit == snapshot.staleEpoch &&
                        !freshnessChangedSince(committing) &&
                        !committing.outcome.isCompleted
                    ) {
                        return@withLock PlannedFetchEffect(
                            effect = KeyEffect.Join(committing),
                            collectorEligibleResidence = planningResidence,
                            collectorEligibleRevision = planningRevision,
                            plan = plan,
                            joinedCommittingFetch = true,
                        )
                    }
                    val ticket =
                        FetchTicket(
                            outcome = CompletableDeferred(engineJob),
                            requestRevision = residenceRevision,
                            residenceRevisionAtLaunch =
                                currentResidence?.let { residenceRevision },
                            residenceEnvelopeAtLaunch = currentResidence,
                            staleEpochAtLaunch = snapshot.staleEpoch,
                            nowEpochMillisAtLaunch = now,
                            statusAtLaunch = status,
                            clearVersionsAtLaunch =
                                maintenanceCoordinator.clearVersions(keyId.namespace),
                            invalidationEpochAtLaunch = snapshot.invalidationEpoch,
                            freshnessVersionsAtLaunch = currentFreshnessVersions(),
                            lastSaveAtLaunch = lastSaveNumber.value,
                        )
                    val result = transition(snapshot, KeyEvent.EnsureFetch(ticket))
                    mutableState.value = result.state
                    PlannedFetchEffect(
                        effect = result.effect,
                        collectorEligibleResidence = planningResidence,
                        collectorEligibleRevision = planningRevision,
                        plan = plan,
                        joinedSupersededFetch =
                            result.effect is KeyEffect.Join && isFetchSupersededLocked(snapshot),
                        joinedInvalidatedFetch =
                            (result.effect as? KeyEffect.Join)?.ticket?.let { joined ->
                                snapshot.invalidatedSince(joined) || freshnessChangedSince(joined)
                            } == true,
                    )
                }

            if (retryStaleStatus) continue

            val owner = pendingRevalidationOwner
            if (owner != null) {
                owner.outcome.await()
                continue
            }

            val reservation = planned ?: return null
            val ticket =
                when (val effect = reservation.effect) {
                    is KeyEffect.Launch ->
                        effect.ticket.also { ticket ->
                            launchFetch(
                                ticket,
                                (reservation.plan as? FetchPlan.Conditional)?.etag,
                            )
                        }
                    is KeyEffect.Join -> effect.ticket
                    else -> error("Ensure-fetch transition produced an invalid effect: $effect")
                }
            return FetchReservation(
                ticket = ticket,
                collectorEligibleResidence = reservation.collectorEligibleResidence,
                collectorEligibleRevision = reservation.collectorEligibleRevision,
                plan = reservation.plan,
                joinedSupersededFetch = reservation.joinedSupersededFetch,
                joinedCommittingFetch = reservation.joinedCommittingFetch,
                joinedInvalidatedFetch = reservation.joinedInvalidatedFetch,
            )
        }
    }

    /** Returns whether a clear already superseded the fetch in [snapshot]'s slot. */
    private fun isFetchSupersededLocked(snapshot: KeyState): Boolean {
        val slot = snapshot.fetch as? FetchSlot.InFlight ?: return false
        return slot.clearEpochAtLaunch != snapshot.clearEpoch || isBulkClearedSinceLaunch(slot.ticket)
    }

    /**
     * False only when [freshness] is a [Freshness.MaxAge] bound that the age of [meta] exceeds. A
     * stream passes its [ageLimit], which can accept an older value.
     */
    private fun withinMaxAge(
        freshness: Freshness,
        meta: StoreMeta?,
        nowEpochMillis: Long,
        ageLimit: StreamAgeLimit? = null,
    ): Boolean =
        when {
            freshness !is Freshness.MaxAge -> true
            ageLimit != null && meta != null -> ageLimit.accepts(meta, nowEpochMillis)
            else -> elapsedAge(nowEpochMillis, meta) <= freshness.notOlderThan
        }

    /** Returns whether the save that produced this value is later than the save [number]. */
    private fun ValueEnvelope<V>.isSavedAfter(number: Long): Boolean {
        val save = (meta as? EngineStoreMeta)?.save ?: return false
        return save.number > number
    }

    /**
     * Returns [outcome], or the answer that replaced it if a later fetch confirmed the same value.
     * Returns `null` if anything else replaced it. A caller that ignored the later answer would fetch
     * again and replace it, and several callers could do that to each other without end.
     */
    private fun latestConfirmation(
        outcome: FetchOutcome.Revalidated,
        snapshot: ResidenceSnapshot<V>,
    ): FetchOutcome.Revalidated? {
        val current = snapshot.envelope ?: return null
        if (current === outcome.envelope) return outcome
        @Suppress("UNCHECKED_CAST")
        val confirmed = outcome.envelope as ValueEnvelope<V>
        val save = (confirmed.meta as? EngineStoreMeta)?.save ?: return null
        val isLaterConfirmation =
            current.directRevalidationOwner != null &&
                current.value == confirmed.value &&
                current.isSavedAfter(save.number)
        if (!isLaterConfirmation) return null
        val answer = current.directRevalidationOwner?.disposition?.value as? FetchDisposition.Revalidated
        return FetchOutcome.Revalidated(
            residenceRevision = snapshot.revision,
            envelope = current,
            age = outcome.age,
            keptInvalidationAtCommit = answer?.keptInvalidationAtCommit == true,
        )
    }

    /**
     * Returns the snapshot to judge [outcome] by. If a later confirmation replaced that answer, first
     * waits until its success is recorded or known to be missing if the status still has an older
     * stale mark. Each caller that fetched again for that mark would bring the next unrecorded
     * answer.
     */
    private suspend fun snapshotToJudge(outcome: FetchOutcome.Revalidated): ResidenceSnapshot<V> {
        while (true) {
            val snapshot = residenceSnapshot()
            if (snapshot.envelope === outcome.envelope) return snapshot
            if (latestConfirmation(outcome, snapshot) == null) return snapshot
            val later = snapshot.envelope?.directRevalidationOwner ?: return snapshot
            // Without this condition, confirmations that follow each other could keep it waiting.
            val canHaveOldMark =
                snapshot.status?.durablyStale == true || statusRecoveryRequired.value
            if (!canHaveOldMark || later.outcome.isCompleted) return snapshot
            later.outcome.join()
        }
    }

    /** Returns only the joined/owned identity for non-collector call sites. */
    private suspend fun ensureFetch(freshness: Freshness): FetchTicket? =
        reserveFetch(freshness)?.ticket

    /** Runs the owned fetch independently of any individual waiter. */
    private fun launchFetch(
        ticket: FetchTicket,
        etag: String?,
    ) {
        val fetchJob =
            engineScope.launch(RunningFetch(ticket, keyId.namespace), CoroutineStart.UNDISPATCHED) {
                var fetchRefHeld = false
                try {
                    val mark = if (telemetry == null) null else TimeSource.Monotonic.markNow()
                    telemetry?.onFetchStarted(key)
                    val outcome =
                        try {
                            residencyHooks.retainFetchRef()
                            fetchRefHeld = true
                            currentCoroutineContext().ensureActive()
                            yield()
                            val result = fetcher.fetch(key, etag)
                            currentCoroutineContext().ensureActive()
                            when (result) {
                                is FetcherResult.Success ->
                                    commitFetch(ticket, result.value, result.etag)

                                is FetcherResult.NotModified ->
                                    commitNotModified(ticket, result.etag)

                                is FetcherResult.Error -> {
                                    if (result.cause is CancellationException) throw result.cause
                                    FetchOutcome.Failed(
                                        exception = fetchResultException(result.cause),
                                        atEpochMillis = wallClock.nowEpochMillis(),
                                    )
                                }

                                FetcherResult.Deleted -> commitDeleted(ticket)
                            }
                        } catch (cancellation: CancellationException) {
                            // Settle first, so a waiter that fetches again never joins this ticket.
                            settleFetch(ticket)
                            ticket.outcome.cancel(cancellation)
                            throw cancellation
                        } catch (failure: Throwable) {
                            FetchOutcome.Failed(
                                exception = fetchException(failure),
                                atEpochMillis = wallClock.nowEpochMillis(),
                            )
                        }

                    finishFetch(ticket, outcome, mark)
                } finally {
                    if (fetchRefHeld) residencyHooks.releaseFetchRef()
                }
            }

        fetchJob.invokeOnCompletion { failure ->
            if (failure != null) ticket.outcome.cancel(storeClosedCancellation())
        }
    }

    /** Runs one save under [writeLock] and records its end, also when the save fails. */
    private suspend inline fun <T> withSaveLock(block: (ValueSave) -> T): T =
        writeLock.withLock {
            val save = ValueSave(lastSaveNumber.value + 1L)
            lastSaveNumber.value = save.number
            try {
                block(save)
            } finally {
                save.endedAtEpochMillis.value = wallClock.nowEpochMillis()
            }
        }

    /**
     * Supersedes [ticket] when a bulk clear covering this key finished after the fetch launched.
     * The clear's purge sweep supersedes only the keys in its registry snapshot, one at a time, so
     * a fetch can launch after its key was swept or for a key outside the snapshot. Call this with
     * commit admission held, so no bulk clear of this key overlaps the comparison.
     */
    private fun supersedeIfBulkClearedLocked(ticket: FetchTicket) {
        if (!isBulkClearedSinceLaunch(ticket)) return
        mutableState.value =
            transition(mutableState.value, KeyEvent.SupersedeFetch(ticket)).state
    }

    /**
     * Returns the fetch that can have read the server before it accepted a write that is saved now.
     * A fetch that launches after this call reads the write or a newer value. The fetch that makes
     * this call is not counted, because its fetcher must not return an older value.
     */
    private suspend fun fetchOlderThanWrite(): FetchTicket? {
        val running = (mutableState.value.fetch as? FetchSlot.InFlight)?.ticket
        return running.takeIf { it !== currentCoroutineContext()[RunningFetch]?.ticket }
    }

    /** Makes the engine drop the answer of [olderFetch] if that fetch still runs. */
    private fun overtakeFetchLocked(olderFetch: FetchTicket?) {
        if (olderFetch == null) return
        mutableState.value =
            transition(mutableState.value, KeyEvent.OvertakeFetch(olderFetch)).state
    }

    private fun isBulkClearedSinceLaunch(ticket: FetchTicket): Boolean {
        val launched = ticket.clearVersionsAtLaunch ?: return false
        return launched != maintenanceCoordinator.clearVersions(keyId.namespace)
    }

    private fun freshnessChangedSince(ticket: FetchTicket): Boolean =
        ticket.coveredFreshnessVersions?.let { it != currentFreshnessVersions() } == true

    /** Returns whether the caller runs inside the fetcher for this key's in-flight fetch. */
    private suspend fun inRunningFetcher(): Boolean {
        val running = currentCoroutineContext()[RunningFetch]?.ticket ?: return false
        return (mutableState.value.fetch as? FetchSlot.InFlight)?.ticket === running
    }

    /** Persists a value, closes raw source order at normal return, then converges the writer. */
    private suspend fun commitFetch(
        ticket: FetchTicket,
        value: V,
        etag: String?,
    ): FetchOutcome =
        maintenanceCoordinator.withCommit(keyId.namespace) {
            withSaveLock { save ->
                val successVisibility = currentFreshnessVersions()
                val meta = EngineStoreMeta(wallClock.nowEpochMillis(), etag, save)
                var attribution: AttributionTag? = null
                var freshnessChanged = false
                val effect =
                    stateLock.withLock {
                        supersedeIfBulkClearedLocked(ticket)
                        freshnessChanged = freshnessChangedSince(ticket)
                        val result =
                            transition(
                                mutableState.value,
                                KeyEvent.CommitFetch(
                                    ticket = ticket,
                                    value = value,
                                    meta = meta,
                                    freshnessChanged = freshnessChanged,
                                ),
                            )
                        attribution = result.state.attribution
                        if (result.effect == KeyEffect.Commit) {
                            changeSequence += 1L
                            val committedAttribution = checkNotNull(attribution)
                            mutableState.value = result.state
                            committingFetch = ticket
                            committingFetchState = result.state
                            ticket.disposition.value =
                                FetchDisposition.Committing(
                                    attribution = committedAttribution,
                                    successfulWriteSequenceAtStart =
                                        writeObservationBoundary.value.successfulSequence,
                                )
                            updateWriteObservationBoundary { current ->
                                current.copy(
                                    readerGen = result.state.readerGen,
                                    observedAttribution = committedAttribution,
                                    activeAttribution = committedAttribution,
                                    activeRawPhase = ActiveRawPhase.Unobserved,
                                )
                            }
                        } else {
                            mutableState.value = result.state
                        }
                        result.effect
                    }

                when (effect) {
                    KeyEffect.Superseded -> return@withSaveLock FetchOutcome.Superseded
                    KeyEffect.Overtaken -> return@withSaveLock FetchOutcome.Overtaken
                    KeyEffect.Commit -> Unit
                    else -> error("Commit-fetch transition produced an invalid effect: $effect")
                }

                val stamped = checkNotNull(attribution)
                try {
                    sot.write(key, value)
                } catch (cancellation: CancellationException) {
                    withContext(NonCancellable) {
                        stateLock.withLock {
                            terminalizeFailedWriteLocked(
                                stamped = stamped,
                                ticket = ticket,
                                disposition = FetchDisposition.Cancelled,
                            )
                            rereadAfterFailedWriteLocked(byFetch = true)
                        }
                    }
                    throw cancellation
                } catch (failure: Throwable) {
                    val exception = writeException(failure)
                    val atEpochMillis = wallClock.nowEpochMillis()
                    save.success.value =
                        SaveSuccess(
                            freshnessVersions = successVisibility,
                            lastSuccessSequenceAtLaunch = ticket.statusAtLaunch?.lastSuccessSequence,
                            durablyStaleAtLaunch = ticket.statusAtLaunch?.durablyStale == true,
                            bookkeeperThrew = true,
                        )
                    withContext(NonCancellable) {
                        stateLock.withLock {
                            fetchedValueOfFailedSave = stamped
                            terminalizeFailedWriteLocked(
                                stamped = stamped,
                                ticket = ticket,
                                disposition = FetchDisposition.Failed,
                            )
                            rereadAfterFailedWriteLocked(byFetch = true)
                        }
                    }
                    bookkeeper.recordFailure(key, atEpochMillis)
                    return@withSaveLock FetchOutcome.Failed(
                        exception = exception,
                        atEpochMillis = atEpochMillis,
                        bookkeepingRecorded = true,
                    )
                }

                // This CAS is the first instruction after normal write return. It separates every
                // mutation-era observation from later source authority without waiting for stateLock.
                val closedWriteBoundary = closeSuccessfulWriteBoundary()
                val committedWriteSequence = withContext(NonCancellable) {
                    var recordFreshSuccess = false
                    var unknownRow: LastSave<V>? = null
                    val sequence =
                        stateLock.withLock {
                            unknownRow = rememberSaveLocked(value)
                            val committed =
                                convergeSuccessfulWriteLocked(
                                    stamped = stamped,
                                    value = value,
                                    closed = closedWriteBoundary,
                                )
                            recordFreshSuccess =
                                !freshnessChanged && !mutableState.value.invalidatedSince(ticket)
                            ticket.disposition.value =
                                FetchDisposition.Committed(
                                    successfulWriteSequence = committed.successfulWriteSequence,
                                    attribution = stamped,
                                    rawReaderGen = committed.readerGen,
                                    rawCommitCutoff = committed.rawCommitCutoff,
                                    authoritativeRawSequence =
                                        committed.authoritativeRawSequence,
                                )
                            committed.successfulWriteSequence
                        }
                    unknownRow?.let(::readBack)
                    if (recordFreshSuccess) recordSuccess(meta, successVisibility, ticket)
                    sequence
                }
                val disposition =
                    ticket.disposition.value as? FetchDisposition.Committed
                        ?: error("A successful write did not publish Committed disposition.")
                FetchOutcome.Committed(
                    value = value,
                    successfulWriteSequence = committedWriteSequence,
                    attribution = stamped,
                    rawReaderGen = disposition.rawReaderGen,
                    rawCommitCutoff = disposition.rawCommitCutoff,
                    authoritativeRawSequence = disposition.authoritativeRawSequence,
                )
            }
        }

    /**
     * Commits an acknowledged source-of-truth value without fetching or recording success.
     *
     * A synthetic ticket participates only in the attribution/disposition handshake; it never
     * enters the fetch slot and never launches work.
     */
    internal suspend fun applyWrite(value: V) =
        commitWrite(
            value = value,
            etag = null,
            freshnessEvidence = null,
            adoption = null,
            olderFetch = fetchOlderThanWrite(),
            acknowledge = false,
        )

    private suspend fun commitWrite(
        value: V,
        etag: String?,
        freshnessEvidence: FreshnessEvidence?,
        adoption: SourceAdoption?,
        olderFetch: FetchTicket?,
        acknowledge: Boolean,
        joint: JointAcknowledgement? = null,
    ) {
        ensureOpen()
        val ticket = FetchTicket(CompletableDeferred())
        maintenanceCoordinator.withCommit(keyId.namespace) {
            withSaveLock { save ->
                val successVisibility = currentFreshnessVersions()
                val confirmsFresh =
                    acknowledge && stateLock.withLock { freshnessEvidenceIsCurrent(freshnessEvidence) }
                if (acknowledge && !confirmsFresh) {
                    try {
                        bookkeeper.markStale(key)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Throwable) {
                        throw maintenancePersistenceException("acknowledgement stale mark", failure)
                    }
                    // A committed durable mark must revoke earlier evidence even if its caller
                    // was cancelled before the matching state transition could acquire its lock.
                    // Only the running fetcher's own mark may be cleared by its answer.
                    withContext(NonCancellable) {
                        applyEvent(
                            if (inRunningFetcher()) {
                                KeyEvent.InvalidateForRecovery
                            } else {
                                KeyEvent.Invalidate
                            },
                        )
                    }
                    currentCoroutineContext().ensureActive()
                }
                val meta = EngineStoreMeta(wallClock.nowEpochMillis(), etag, save)
                val stamped =
                    stateLock.withLock {
                        val result =
                            transition(
                                mutableState.value,
                                KeyEvent.ApplyWrite(
                                    ticket = ticket,
                                    value = value,
                                    meta = meta,
                                    sourceAdoption = adoption,
                                    fresh = !acknowledge || confirmsFresh,
                                ),
                            )
                        check(result.effect == KeyEffect.CommitWrite) {
                            "Apply-write transition produced an invalid effect: ${result.effect}"
                        }
                        if (!acknowledge) changeSequence += 1L
                        mutableState.value = result.state
                        val attribution = checkNotNull(result.state.attribution)
                        ticket.disposition.value =
                            FetchDisposition.Committing(
                                attribution = attribution,
                                successfulWriteSequenceAtStart =
                                    writeObservationBoundary.value.successfulSequence,
                            )
                        updateWriteObservationBoundary { current ->
                            current.copy(
                                readerGen = result.state.readerGen,
                                observedAttribution = attribution,
                                activeAttribution = attribution,
                                activeRawPhase = ActiveRawPhase.Unobserved,
                            )
                        }
                        attribution
                    }

                try {
                    if (joint == null) {
                        sot.write(key, value)
                    } else {
                        joint.commit {
                            sot.write(key, value)
                            if (confirmsFresh) bookkeeper.recordSuccess(key, meta)
                        }
                    }
                } catch (cancellation: CancellationException) {
                    withContext(NonCancellable) {
                        stateLock.withLock {
                            terminalizeFailedWriteLocked(
                                stamped = stamped,
                                ticket = ticket,
                                disposition = FetchDisposition.Cancelled,
                            )
                            if (joint == null || joint.outcomeUnknown) {
                                rereadAfterFailedWriteLocked(byFetch = false)
                                overtakeFetchLocked(olderFetch)
                            }
                        }
                    }
                    throw joint?.transactionFailure ?: cancellation
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        stateLock.withLock {
                            terminalizeFailedWriteLocked(
                                stamped = stamped,
                                ticket = ticket,
                                disposition = FetchDisposition.Failed,
                            )
                            if (joint == null || joint.outcomeUnknown) {
                                rereadAfterFailedWriteLocked(byFetch = false)
                                overtakeFetchLocked(olderFetch)
                            }
                        }
                    }
                    throw joint?.transactionFailure
                        ?: writeHandleException(
                            failure = failure,
                            staleMarkApplied = acknowledge && !confirmsFresh,
                            outcomeUnknown = joint?.outcomeUnknown == true,
                        )
                }

                // This CAS must remain the first non-suspending instruction after normal return.
                val closedWriteBoundary = closeSuccessfulWriteBoundary()
                withContext(NonCancellable) {
                    var unknownRow: LastSave<V>? = null
                    stateLock.withLock {
                        unknownRow = rememberSaveLocked(value)
                        overtakeFetchLocked(olderFetch)
                        val committed =
                            convergeSuccessfulWriteLocked(
                                stamped = stamped,
                                value = value,
                                closed = closedWriteBoundary,
                            )
                        ticket.disposition.value =
                            FetchDisposition.Committed(
                                successfulWriteSequence = committed.successfulWriteSequence,
                                attribution = stamped,
                                rawReaderGen = committed.readerGen,
                                rawCommitCutoff = committed.rawCommitCutoff,
                                authoritativeRawSequence =
                                    committed.authoritativeRawSequence,
                            )
                    }
                    unknownRow?.let(::readBack)
                    if (confirmsFresh) {
                        recordSuccess(meta, successVisibility, alreadyDurable = joint != null)
                    }
                    joint?.onCommitted()
                }
            }
        }
        events.tryEmit(KeyEvents.Written(key, Origin.SOT))
    }

    internal suspend fun captureFreshness(): FreshnessEvidence {
        ensureOpen()
        return acknowledgementCoordinator.withCommit(keyId.namespace) {
            maintenanceCoordinator.withCommit(keyId.namespace) {
                writeLock.withLock {
                    stateLock.withLock {
                        val (namespaceVersion, globalVersion) =
                            acknowledgementCoordinator.freshnessVersions(keyId.namespace)
                        FreshnessEvidence(
                            engineIdentity = freshnessIdentity,
                            staleEpoch = mutableState.value.staleEpoch,
                            namespaceVersion = namespaceVersion,
                            globalVersion = globalVersion,
                            changeSequence = changeSequence,
                        )
                    }
                }
            }
        }
    }

    private fun freshnessEvidenceIsCurrent(evidence: FreshnessEvidence?): Boolean {
        if (evidence == null || evidence.engineIdentity !== freshnessIdentity) return false
        val (namespaceVersion, globalVersion) =
            acknowledgementCoordinator.freshnessVersions(keyId.namespace)
        return evidence.staleEpoch == mutableState.value.staleEpoch &&
            evidence.namespaceVersion === namespaceVersion && evidence.globalVersion === globalVersion &&
            evidence.changeSequence == changeSequence
    }

    internal suspend fun applyAcknowledgement(
        value: V,
        etag: String?,
        freshnessEvidence: FreshnessEvidence?,
        adoption: SourceAdoption?,
    ) {
        val olderFetch = fetchOlderThanWrite()
        acknowledgementCoordinator.withCommit(keyId.namespace) {
            commitWrite(value, etag, freshnessEvidence, adoption, olderFetch, acknowledge = true)
        }
    }

    /**
     * Commits an acknowledged value or deletion, its metadata, and [transaction] in one transaction
     * of the source of truth.
     */
    internal suspend fun commitAcknowledgement(
        value: V?,
        etag: String?,
        freshnessEvidence: FreshnessEvidence?,
        adoption: SourceAdoption?,
        transaction: AcknowledgementTransaction,
    ) {
        val joint = JointAcknowledgement(jointTransactionSource(), transaction)
        if (value == null) {
            clear(joint)
        } else {
            val olderFetch = fetchOlderThanWrite()
            acknowledgementCoordinator.withCommit(keyId.namespace) {
                commitWrite(
                    value,
                    etag,
                    freshnessEvidence,
                    adoption,
                    olderFetch,
                    acknowledge = true,
                    joint,
                )
            }
        }
    }

    @OptIn(InternalStoreApi::class)
    private fun jointTransactionSource(): TransactionalSourceOfTruth<K, V> {
        val source = sot as? TransactionalSourceOfTruth<K, V>
        val owner = (source as? TransactionParticipant)?.transactionOwner
        check(owner != null && owner === (bookkeeper as? TransactionParticipant)?.transactionOwner) {
            "commitAcknowledgement for key '${keyId.namespace}/${keyId.canonicalId}' needs a source " +
                "of truth and a bookkeeper that share one transaction. Nothing was written. " +
                "Construct both SQLDelight adapters with the same driver object, or use " +
                "applyAcknowledgement."
        }
        return checkNotNull(source)
    }

    /** One attempt to commit [transaction] together with the source's own writes. */
    private class JointAcknowledgement(
        private val source: TransactionalSourceOfTruth<*, *>,
        private val transaction: AcknowledgementTransaction,
    ) {
        /** The failure of [transaction], kept because crossing a coroutine can copy an exception. */
        var transactionFailure: Throwable? = null
            private set

        /**
         * True once every write succeeded. If [commit] still throws, either the commit failed, or
         * code that the app runs after the commit did, and the source doesn't say which.
         */
        var outcomeUnknown = false
            private set

        suspend fun commit(writes: suspend () -> Unit) {
            source.withTransaction {
                writes()
                try {
                    transaction.write()
                } catch (failure: Throwable) {
                    transactionFailure = failure
                    throw failure
                }
                outcomeUnknown = true
            }
        }

        fun onCommitted() = transaction.onCommitted()
    }

    /** Refreshes resident metadata and durable success without a fetch. */
    internal suspend fun confirmFresh(etag: String?) {
        ensureOpen()
        val confirmedAt = wallClock.nowEpochMillis()
        maintenanceCoordinator.withCommit(keyId.namespace) {
            withSaveLock { save ->
                val meta = EngineStoreMeta(confirmedAt, etag, save)
                val successVisibility = currentFreshnessVersions()
                var replaced = false
                stateLock.withLock state@{
                    val current = residence.value ?: return@state
                    replaceResidenceLocked(
                        ValueEnvelope(
                            value = current.value,
                            origin = current.origin,
                            meta = meta,
                            staleEpochAtCommit = mutableState.value.staleEpoch,
                            sourceAdoption = current.sourceAdoption,
                        ),
                        preserveProjectionAuthorizationLineage = true,
                    )
                    syncObservedAttributionLocked(mutableState.value)
                    replaced = true
                }
                if (replaced) {
                    withContext(NonCancellable) { recordSuccess(meta, successVisibility) }
                }
            }
        }
    }

    /** Closes raw source order and converges its durable winner before bookkeeping. */
    private fun convergeSuccessfulWriteLocked(
        stamped: AttributionTag,
        value: V,
        closed: ClosedWriteBoundary,
    ): DurableWriteResolution {
        val matchingObservation = closed.phase.matchingObservationOrNull()
        val authoritativeRawSequence =
            matchingObservation?.rawSequence

        fetchedValueOfFailedSave = null
        failedWrite = null
        // RYW makes the successful writer the winner over every pre-close intermediate. Only the
        // exact captured matching token may later reuse this installed FETCHER envelope.
        installWriterEnvelopeLocked(value, stamped)
        val consumed =
            transition(
                mutableState.value,
                KeyEvent.ConsumeAttribution(matchingObservation?.attributionAtObservation),
            )
        mutableState.value = consumed.state
        val consumedAttribution = (consumed.effect as KeyEffect.Consumed).tag
        val revoked = transition(consumed.state, KeyEvent.RevokeAttribution)
        mutableState.value = revoked.state

        syncObservedAttributionLocked(mutableState.value)
        updateWriteObservationBoundary { current ->
            if (current.activeAttribution === stamped) {
                current.copy(
                    activeAttribution = null,
                    activeRawPhase = ActiveRawPhase.Unobserved,
                )
            } else {
                current
            }
        }
        rawCommitResolution =
            RawCommitResolution(
                readerGen = closed.readerGen,
                rawCommitCutoff = closed.rawCommitCutoff,
                authoritativeRawSequence = authoritativeRawSequence,
                residenceRevision = residenceRevision,
                envelope = residence.value,
                consumedAttribution = consumedAttribution,
            )
        // Another writer can have saved the last reported row after this write, and the source then
        // reports nothing else. The row can also be older than this write, so query the source.
        if (closed.phase.endedWithOtherRow()) queryAgainLocked()
        return DurableWriteResolution(
            successfulWriteSequence = closed.successfulWriteSequence,
            readerGen = closed.readerGen,
            rawCommitCutoff = closed.rawCommitCutoff,
            authoritativeRawSequence = authoritativeRawSequence,
        )
    }

    private fun installWriterEnvelopeLocked(
        value: V,
        stamped: AttributionTag,
    ) {
        replaceResidenceLocked(
            ValueEnvelope(
                value = value,
                origin = stamped.origin,
                meta = stamped.meta,
                staleEpochAtCommit = stamped.staleEpochAtCommit,
                sourceAdoption = stamped.sourceAdoption,
            ),
        )
    }

    /** Atomically closes the raw phase and fences queued pre-return notifications. */
    private fun closeSuccessfulWriteBoundary(): ClosedWriteBoundary {
        while (true) {
            val current = writeObservationBoundary.value
            val nextSequence = current.successfulSequence + 1L
            val pending = current.pendingWriteAttribution
            val active = current.activeAttribution
            val fences =
                current.readerSessionActive &&
                    active != null &&
                    (pending != null || current.activeRawPhase !is ActiveRawPhase.Matching)
            val updated =
                current.copy(
                    successfulSequence = nextSequence,
                    activeRawPhase = ActiveRawPhase.Unobserved,
                    pendingWriteAttribution = if (fences) active else pending,
                    pendingWriteFollowsUnreportedWrite =
                        if (fences) {
                            pending != null &&
                                (current.pendingWriteFollowsUnreportedWrite ||
                                    pending.value != active.value)
                        } else {
                            current.pendingWriteFollowsUnreportedWrite
                        },
                )
            if (writeObservationBoundary.compareAndSet(current, updated)) {
                return ClosedWriteBoundary(
                    readerGen = current.readerGen,
                    rawCommitCutoff = current.latestRawSequence,
                    phase = current.activeRawPhase,
                    successfulWriteSequence = nextSequence,
                )
            }
        }
    }

    /** Atomically revokes failed-write provenance and wakes every captured provisional row. */
    private fun terminalizeFailedWriteLocked(
        stamped: AttributionTag,
        ticket: FetchTicket,
        disposition: FetchDisposition,
    ) {
        require(
            disposition === FetchDisposition.Failed || disposition === FetchDisposition.Cancelled,
        )
        if (committingFetch === ticket) clearCommittingFetchLocked()
        val revoked = transition(mutableState.value, KeyEvent.RevokeAttribution)
        mutableState.value = revoked.state
        syncObservedAttributionLocked(revoked.state)
        updateWriteObservationBoundary { current ->
            if (current.activeAttribution === stamped) {
                current.copy(
                    activeAttribution = null,
                    activeRawPhase = ActiveRawPhase.Unobserved,
                )
            } else {
                current
            }
        }
        ticket.disposition.value = disposition
    }

    /** Applies NotModified only when its launch baseline is still the live residence revision. */
    private suspend fun commitNotModified(
        ticket: FetchTicket,
        etag: String?,
    ): FetchOutcome =
        maintenanceCoordinator.withCommit(keyId.namespace) {
            withSaveLock { save ->
                val successVisibility = currentFreshnessVersions()
                val now = wallClock.nowEpochMillis()
                val baseline = ticket.residenceRevisionAtLaunch
                var refreshedMeta: StoreMeta? = null
                var recordRevalidationSuccess = false
                val outcome =
                    stateLock.withLock {
                        supersedeIfBulkClearedLocked(ticket)
                        val freshnessChanged = freshnessChangedSince(ticket)
                        val result =
                            transition(mutableState.value, KeyEvent.CommitRevalidated(ticket))
                        var settledState = result.state
                        val classified =
                            when (result.effect) {
                                KeyEffect.CommitRevalidation -> {
                                    val current = residence.value
                                    if (baseline == null && current == null) {
                                        FetchOutcome.Failed(
                                            exception = notModifiedWithoutValueException(),
                                            atEpochMillis = now,
                                        )
                                    } else if (
                                        baseline == null ||
                                        current == null ||
                                        residenceRevision != baseline
                                    ) {
                                        // A null launch baseline with residence present at commit
                                        // is an obsolete launch snapshot (residence hydrated
                                        // mid-flight), not an adapter-contract violation; only a
                                        // 304 with no value on either side is Failed.
                                        FetchOutcome.ObsoleteRevalidation
                                    } else {
                                        val age = elapsedAge(now, current.meta)
                                        val meta = EngineStoreMeta(now, etag ?: current.meta?.etag, save)
                                        refreshedMeta = meta
                                        val staleKept =
                                            freshnessChanged ||
                                                result.state.invalidatedSince(ticket)
                                        if (
                                            staleKept &&
                                            result.state.staleEpoch <= ticket.staleEpochAtLaunch
                                        ) {
                                            settledState =
                                                result.state.copy(
                                                    staleEpoch = result.state.staleEpoch + 1,
                                                )
                                        }
                                        recordRevalidationSuccess = !staleKept
                                        val refreshed =
                                            current.copy(
                                                origin = Origin.FETCHER,
                                                meta = meta,
                                                staleEpochAtCommit =
                                                    settledState.staleEpochAtCommitFor(
                                                        ticket,
                                                        freshnessChanged,
                                                    ),
                                                directRevalidationOwner = ticket,
                                            )
                                        changeSequence += 1L
                                        val revision =
                                            replaceResidenceLocked(
                                                refreshed,
                                                preserveProjectionAuthorizationLineage = true,
                                            )
                                        FetchOutcome.Revalidated(
                                            residenceRevision = revision,
                                            envelope = refreshed,
                                            age = age,
                                            keptInvalidationAtCommit = staleKept,
                                        )
                                    }
                                }

                                KeyEffect.Superseded -> FetchOutcome.Superseded
                                KeyEffect.Overtaken -> FetchOutcome.Overtaken
                                else -> error(
                                    "Commit-revalidated transition produced an invalid effect: " +
                                        result.effect,
                                    )
                            }
                        markDisposition(ticket, classified)
                        mutableState.value = settledState
                        syncObservedAttributionLocked(settledState)
                        classified
                    }
                if (recordRevalidationSuccess) {
                    refreshedMeta?.let { meta ->
                        withContext(NonCancellable) { recordSuccess(meta, successVisibility, ticket) }
                    }
                }
                outcome
            }
        }

    /** Applies a server deletion only after its ticket is still proven current. */
    private suspend fun commitDeleted(ticket: FetchTicket): FetchOutcome {
        val outcome = commitDeletedUnderFence(ticket)
        if (outcome is FetchOutcome.Deleted) {
            telemetry?.onCleared(key)
            events.tryEmit(KeyEvents.Deleted(key))
        }
        return outcome
    }

    /** Runs the destructive server-deletion transaction without invoking extension code. */
    private suspend fun commitDeletedUnderFence(ticket: FetchTicket): FetchOutcome =
        maintenanceCoordinator.withCommit(keyId.namespace) {
            writeLock.withLock {
                val droppedAs =
                    stateLock.withLock {
                        supersedeIfBulkClearedLocked(ticket)
                        val slot = mutableState.value.fetch as? FetchSlot.InFlight
                        when {
                            slot == null ||
                                slot.ticket !== ticket ||
                                slot.clearEpochAtLaunch != mutableState.value.clearEpoch ->
                                FetchOutcome.Superseded

                            slot.overtaken -> FetchOutcome.Overtaken
                            else -> {
                                changeSequence += 1L
                                null
                            }
                        }
                    }
                if (droppedAs != null) return@withLock droppedAs

                withContext(NonCancellable) {
                    val barrier = beginDestructiveMutation(byFetch = true)
                    try {
                        val deleteFailure =
                            try {
                                sot.delete(key)
                                null
                            } catch (failure: Throwable) {
                                stateLock.withLock {
                                    fetchedDeletionRuns = false
                                    rereadAfterFailedWriteLocked(byFetch = true)
                                }
                                if (failure is CancellationException) throw failure
                                FetchOutcome.Failed(
                                    exception = serverDeletePersistenceException(failure),
                                    atEpochMillis = wallClock.nowEpochMillis(),
                                )
                            }
                        if (deleteFailure != null) return@withContext deleteFailure

                        var invalidationKept = false
                        val absenceRevision = stateLock.withLock {
                            fetchedDeletionRuns = false
                            val freshnessChanged = freshnessChangedSince(ticket)
                            invalidationKept =
                                freshnessChanged || mutableState.value.invalidatedSince(ticket)
                            val result =
                                transition(
                                    mutableState.value,
                                    KeyEvent.CommitDeleted(
                                        ticket = ticket,
                                        freshnessChanged = freshnessChanged,
                                    ),
                                )
                            check(result.effect == KeyEffect.CommitDelete) {
                                "Commit-deleted transition produced an invalid effect: ${result.effect}"
                            }
                            ticket.disposition.value = FetchDisposition.Deleted
                            mutableState.value = result.state
                            syncObservedAttributionLocked(result.state)
                            replaceResidenceLocked(null)
                        }
                        try {
                            bookkeeper.forget(key)
                            if (invalidationKept) bookkeeper.markStale(key)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: Throwable) {
                            return@withContext FetchOutcome.Failed(
                                exception =
                                    maintenancePersistenceException(
                                        operation = "server deletion cleanup",
                                        failure = failure,
                                    ),
                                atEpochMillis = wallClock.nowEpochMillis(),
                            )
                        }
                        FetchOutcome.Deleted(
                            residenceRevision = absenceRevision,
                            invalidationKept = invalidationKept,
                        )
                    } finally {
                        finishDestructiveMutation(barrier)
                    }
                }
            }
        }

    private suspend fun settleFetch(ticket: FetchTicket) {
        withContext(NonCancellable) {
            stateLock.withLock {
                if (committingFetch === ticket) clearCommittingFetchLocked()
                val result = transition(mutableState.value, KeyEvent.SettleFetch(ticket))
                mutableState.value = result.state
            }
        }
    }

    private suspend fun finishFetch(
        ticket: FetchTicket,
        outcome: FetchOutcome,
        mark: TimeMark?,
    ) {
        if (outcome is FetchOutcome.Failed && !outcome.bookkeepingRecorded) {
            // Failure bookkeeping remains cancellable so engine cancellation releases the ordered
            // write/fence admission. Only the post-release publication tail is non-cancellable.
            val classified = finishFailedFetch(ticket, outcome)
            withContext(NonCancellable) {
                notifyFetchTerminal(classified, mark)
                notifyFetchEvent(classified)
                completeTicket(ticket, classified)
            }
        } else {
            withContext(NonCancellable) {
                val classified =
                    if (outcome is FetchOutcome.Failed) {
                        outcome
                    } else {
                        beforeFetchSettlementTestGate()
                        stateLock.withLock { classifySettledOutcome(ticket, outcome) }
                    }
                notifyFetchTerminal(classified, mark)
                notifyFetchEvent(classified)
                completeTicket(ticket, classified)
            }
        }
    }

    /** Runs the failed-fetch persistence tail and returns only after every engine lock is released. */
    private suspend fun finishFailedFetch(
        ticket: FetchTicket,
        outcome: FetchOutcome.Failed,
    ): FetchOutcome =
        try {
            maintenanceCoordinator.withCommit(keyId.namespace) {
                writeLock.withLock {
                    val classified =
                        stateLock.withLock {
                            supersedeIfBulkClearedLocked(ticket)
                            classifySettledOutcome(ticket, outcome)
                        }
                    if (classified is FetchOutcome.Failed) {
                        bookkeeper.recordFailure(key, classified.atEpochMillis)
                    }
                    classified
                }
            }
        } catch (cancellation: CancellationException) {
            // Settle first, so a waiter that fetches again never joins this ticket.
            settleFetch(ticket)
            ticket.outcome.cancel(cancellation)
            throw cancellation
        }

    /** Fires terminal telemetry after settlement and before any waiter observes ticket completion. */
    private fun notifyFetchTerminal(
        outcome: FetchOutcome,
        mark: TimeMark?,
    ) {
        val sink = telemetry ?: return
        when (outcome) {
            is FetchOutcome.Committed,
            is FetchOutcome.Revalidated,
            FetchOutcome.Overtaken,
            -> sink.onFetchSucceeded(key, checkNotNull(mark).elapsedNow())

            is FetchOutcome.Failed ->
                sink.onFetchFailed(key, outcome.exception.error, checkNotNull(mark).elapsedNow())

            is FetchOutcome.Deleted,
            FetchOutcome.ObsoleteRevalidation,
            FetchOutcome.Superseded,
            -> Unit
        }
    }

    /** Publishes successful fetch writes after classification and before ticket completion. */
    private fun notifyFetchEvent(outcome: FetchOutcome) {
        if (outcome is FetchOutcome.Committed) {
            events.tryEmit(KeyEvents.Written(key, Origin.FETCHER))
        }
    }

    private fun classifySettledOutcome(
        ticket: FetchTicket,
        outcome: FetchOutcome,
    ): FetchOutcome {
        if (committingFetch === ticket) clearCommittingFetchLocked()
        val result = transition(mutableState.value, KeyEvent.SettleFetch(ticket))
        val classified = when (result.effect) {
            KeyEffect.Superseded -> FetchOutcome.Superseded
            KeyEffect.Settled,
            KeyEffect.Ignored,
            -> outcome

            else -> error("Settle-fetch transition produced an invalid effect: ${result.effect}")
        }
        markDisposition(ticket, classified)
        mutableState.value = result.state
        return classified
    }

    private fun completeTicket(
        ticket: FetchTicket,
        outcome: FetchOutcome,
    ) {
        if (engineJob.isActive) {
            ticket.outcome.complete(outcome)
        } else {
            ticket.outcome.cancel(storeClosedCancellation())
        }
    }

    private fun markDisposition(
        ticket: FetchTicket,
        outcome: FetchOutcome,
    ) {
        ticket.disposition.value =
            when (outcome) {
                is FetchOutcome.Committed ->
                    FetchDisposition.Committed(
                        successfulWriteSequence = outcome.successfulWriteSequence,
                        attribution = outcome.attribution,
                        rawReaderGen = outcome.rawReaderGen,
                        rawCommitCutoff = outcome.rawCommitCutoff,
                        authoritativeRawSequence = outcome.authoritativeRawSequence,
                    )
                is FetchOutcome.Revalidated ->
                    FetchDisposition.Revalidated(
                        envelope = outcome.envelope,
                        keptInvalidationAtCommit = outcome.keptInvalidationAtCommit,
                    )
                is FetchOutcome.Deleted -> FetchDisposition.Deleted
                // If the bookkeeper threw after the write, the value is saved although the fetch
                // failed. Streams then still need the row of that value.
                is FetchOutcome.Failed ->
                    ticket.disposition.value as? FetchDisposition.Committed ?: FetchDisposition.Failed
                FetchOutcome.ObsoleteRevalidation -> FetchDisposition.ObsoleteRevalidation
                FetchOutcome.Overtaken -> FetchDisposition.Overtaken
                FetchOutcome.Superseded -> FetchDisposition.Superseded
            }
    }

    internal suspend fun invalidate() {
        maintenanceCoordinator.withCommit(keyId.namespace) {
            writeLock.withLock {
                try {
                    bookkeeper.markStale(key)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Throwable) {
                    throw maintenancePersistenceException("invalidate", failure)
                }
                // Durable staleness and its evidence revocation share the protected write tail.
                // A fetcher invalidating its own key cannot cause an endless refetch loop if the
                // fetch succeeds.
                withContext(NonCancellable) {
                    applyEvent(
                        if (inRunningFetcher()) {
                            KeyEvent.InvalidateForRecovery
                        } else {
                            KeyEvent.Invalidate
                        },
                    )
                }
            }
        }
        telemetry?.onInvalidated(key)
        events.tryEmit(KeyEvents.Invalidated(key))
    }

    /**
     * Signals resident demand while the advanced watermark covers the durable status, or when the
     * latest success covers a value that became visible before the watermark advanced.
     */
    internal suspend fun invalidateResident() {
        var invalidated = false
        maintenanceCoordinator.withCommit(keyId.namespace) {
            writeLock.withLock {
                val status =
                    try {
                        readStatus()
                    } catch (failure: StatusReadFailure) {
                        throw failure.exception
                    }
                val visibleBeforeWatermark =
                    status != null &&
                        stateLock.withLock { successVisibility }
                            ?.let { visibility -> visibility != currentFreshnessVersions() } == true
                // The answer of a fetch covers this watermark if the fetch launched after the freshness
                // advance, or if its own fetcher made the advance. Then mark resident values stale
                // without invalidating that in-flight fetch.
                val coveredByFreshFetch =
                    stateLock.withLock {
                        (mutableState.value.fetch as? FetchSlot.InFlight)?.ticket
                            ?.coveredFreshnessVersions == currentFreshnessVersions()
                    }
                if (status?.durablyStale == true) {
                    applyEvent(
                        if (coveredByFreshFetch) {
                            KeyEvent.InvalidateForRecovery
                        } else {
                            KeyEvent.Invalidate
                        },
                    )
                    invalidated = true
                } else if (visibleBeforeWatermark) {
                    // The success sequence postdates the watermark, but the value it covers was
                    // already visible when the watermark advanced. Restore durable staleness so
                    // status and resident demand agree that a refetch is due.
                    try {
                        bookkeeper.markStale(key)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Throwable) {
                        throw maintenancePersistenceException("invalidate", failure)
                    }
                    withContext(NonCancellable) {
                        applyEvent(
                            if (coveredByFreshFetch) {
                                KeyEvent.InvalidateForRecovery
                            } else {
                                KeyEvent.Invalidate
                            },
                        )
                    }
                    invalidated = true
                }
            }
        }
        if (invalidated) {
            telemetry?.onInvalidated(key)
            events.tryEmit(KeyEvents.Invalidated(key))
        }
    }

    /**
     * Deletes persistence first, then performs the irreversible state/bookkeeping tail. With
     * `joint`, one transaction deletes the row and its bookkeeping record before the tail.
     */
    internal suspend fun clear() = clear(joint = null)

    private suspend fun clear(joint: JointAcknowledgement?) {
        maintenanceCoordinator.withCommit(keyId.namespace) {
            writeLock.withLock {
                withContext(NonCancellable) {
                    val barrier = beginDestructiveMutation()
                    try {
                        try {
                            if (joint == null) {
                                sot.delete(key)
                            } else {
                                joint.commit {
                                    sot.delete(key)
                                    bookkeeper.forget(key)
                                }
                            }
                        } catch (failure: Throwable) {
                            if (joint == null) {
                                stateLock.withLock { rereadAfterFailedWriteLocked(byFetch = false) }
                            } else if (joint.outcomeUnknown) {
                                // The row may be gone, so supersede any fetch from before the deletion.
                                // If the commit failed, readers load the row again.
                                stateLock.withLock { applyClearTransitionLocked() }
                            }
                            throw joint?.transactionFailure
                                ?: failure as? CancellationException
                                ?: clearPersistenceException(failure)
                        }

                        stateLock.withLock { applyClearTransitionLocked() }
                        joint?.onCommitted()
                        try {
                            if (joint == null) bookkeeper.forget(key)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: Throwable) {
                            throw maintenancePersistenceException("clear", failure)
                        }
                    } finally {
                        finishDestructiveMutation(barrier)
                    }
                }
            }
        }
        telemetry?.onCleared(key)
        events.tryEmit(KeyEvents.Deleted(key))
    }

    /** Applies only the resident clear atom; store-scoped maintenance owns the durable fence. */
    internal suspend fun clearResident() {
        writeLock.withLock {
            withContext(NonCancellable) {
                val barrier = beginDestructiveMutation()
                try {
                    stateLock.withLock { applyClearTransitionLocked() }
                } finally {
                    finishDestructiveMutation(barrier)
                }
            }
        }
    }

    /**
     * Supersede-sweep form of [clearResident]: the restarted reader session stays unopened until
     * [releaseStoreScopedClearReaderHold], so it first observes the source of truth after the
     * bulk delete instead of rehydrating the row that delete removes.
     */
    internal suspend fun clearResidentHoldingReader() {
        storeScopedClearReaderHold.value = true
        clearResident()
    }

    /** Lets the reader session parked by [clearResidentHoldingReader] open; safe to repeat. */
    internal fun releaseStoreScopedClearReaderHold() {
        storeScopedClearReaderHold.value = false
    }

    /** Reports one completed store-scoped clear after its maintenance fence has been released. */
    internal fun notifyBulkClearCompleted() {
        telemetry?.onCleared(key)
        events.tryEmit(KeyEvents.Deleted(key))
    }

    /** Applies the clear transition while [stateLock] is held. */
    private fun applyClearTransitionLocked() {
        val result = transition(mutableState.value, KeyEvent.Clear)
        mutableState.value = result.state
        successVisibility = null
        syncObservedAttributionLocked(result.state)
        check(result.effect == KeyEffect.ClearResidence) {
            "Clear transition produced an invalid effect: ${result.effect}"
        }
        replaceResidenceLocked(null)
    }

    /**
     * Direct one-shot hydration used by get and stream startup on a memory miss or after a failed
     * write. After a failed write, the resident value stays if the source can't be read.
     */
    private suspend fun hydrateFromSot(): ResidenceSnapshot<V> =
        writeLock.withLock {
            val status = readStatus()
            val (capturedRevision, resident) =
                stateLock.withLock { residenceRevision to residence.value }
            var rowRead = true
            val row =
                try {
                    sot.reader(key).first()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Throwable) {
                    if (resident == null) throw readerException(failure)
                    rowRead = false
                    null
                }

            stateLock.withLock {
                val current = residence.value
                val replaces =
                    rowRead &&
                        residenceRevision == capturedRevision &&
                        (current == null || failedWrite != null)
                val canBeRowOfFailedFetch = failedWrite?.byFetch == true
                if (replaces) failedWrite = null
                val resolved =
                    when {
                        !replaces -> current

                        row == null -> {
                            if (current != null) replaceResidenceLocked(null)
                            null
                        }

                        else -> {
                            val currentEpoch = mutableState.value.staleEpoch
                            val staleEpochAtCommit =
                                if (status?.durablyStale == true || statusRecoveryRequired.value) {
                                    currentEpoch - 1L
                                } else {
                                    currentEpoch
                                }
                            val hydratedMeta =
                                status?.meta?.let { meta ->
                                    EngineStoreMeta(
                                        writtenAtEpochMillis = meta.writtenAtEpochMillis,
                                        etag = null,
                                    )
                                }
                            fetchedEnvelopeLocked(row)?.also(::replaceResidenceLocked)
                                ?: current?.takeIf { it.value == row }
                                ?: ValueEnvelope(
                                    value = row,
                                    origin = Origin.SOT,
                                    meta = hydratedMeta,
                                    staleEpochAtCommit = staleEpochAtCommit,
                                    canBeRowOfFailedFetch = canBeRowOfFailedFetch,
                                ).also(::replaceResidenceLocked)
                        }
                    }
                ResidenceSnapshot(
                    state = mutableState.value,
                    envelope = resolved,
                    confirmedWriterEnvelope = rawCommitResolution?.envelope,
                    revision = residenceRevision,
                    status = status,
                    nowEpochMillis = wallClock.nowEpochMillis(),
                    projectionBase = projectionBaseLocked(resolved, residenceRevision),
                )
            }
        }

    /** Coherent state/residence snapshot used at public delivery boundaries. */
    private suspend fun residenceSnapshot(): ResidenceSnapshot<V> {
        val status = readStatus()
        return stateLock.withLock { residenceSnapshotLocked(status) }
    }

    private fun residenceSnapshotLocked(status: KeyStatus?): ResidenceSnapshot<V> =
        ResidenceSnapshot(
            state = mutableState.value,
            envelope = residence.value,
            confirmedWriterEnvelope = rawCommitResolution?.envelope,
            revision = residenceRevision,
            status = status,
            nowEpochMillis = wallClock.nowEpochMillis(),
            projectionBase = projectionBaseLocked(residence.value, residenceRevision),
            needsReread = residenceNeedsRereadLocked(),
        )

    /** Distinguishes a newer semantic residence from a same-envelope reader replay. */
    @Suppress("UNCHECKED_CAST")
    private fun residenceAdvancedFrom(
        ticket: FetchTicket,
        snapshot: ResidenceSnapshot<V>,
    ): Boolean {
        val launchEnvelope = ticket.residenceEnvelopeAtLaunch as? ValueEnvelope<V>
        return snapshot.state.staleEpoch > ticket.staleEpochAtLaunch ||
            (
                snapshot.revision != ticket.requestRevision &&
                    snapshot.envelope != launchEnvelope
            )
    }

    /** Builds one live stream with a collector-local serialized delivery controller. */
    internal fun stream(freshness: Freshness): Flow<StoreResult<V>> {
        ensureOpen()
        // Every value exceeds a negative bound, even one that was just written.
        val streamFreshness =
            if (freshness is Freshness.MaxAge && freshness.notOlderThan.isNegative()) {
                Freshness.MaxAge(Duration.ZERO)
            } else {
                freshness
            }
        return flow {
            ensureOpen()
            val ageLimit =
                (streamFreshness as? Freshness.MaxAge)?.let { maxAge ->
                    StreamAgeLimit(
                        bound = maxAge.notOlderThan,
                        startedAfterSave = lastSaveNumber.value,
                    )
                }
            val startupDemand = StartupDemand()
            stateLock.withLock { openStreams += 1 }
            coroutineScope {
                val collection = this
                val closeHandle = closeSignal.invokeOnCompletion {
                    collection.cancel(storeClosedCancellation())
                }
                try {
                    while (true) {
                        var statusFailure: StatusReadFailure? = null
                        emitAll(
                            streamAttempt(streamFreshness, ageLimit, startupDemand) {
                                statusFailure = it
                            },
                        )
                        val failure = statusFailure ?: break
                        // The next attempt reports a startup fetch that already failed. That
                        // failure ends the stream, so it replaces this one.
                        if (startupDemand.ticket?.settledTerminalException() == null) {
                            emit(StoreResult.Error(failure.exception.error, servedStale = false))
                            delay(READER_RETRY_DELAY_MILLIS)
                        }
                    }
                } finally {
                    closeHandle.dispose()
                    withContext(NonCancellable) { closeStream() }
                }
            }
        }.conflateLatestData()
    }

    private suspend fun closeStream() =
        stateLock.withLock {
            openStreams -= 1
            if (openStreams == 0 && !writeObservationBoundary.value.readerSessionActive) forgetSaveLocked()
        }

    /** Completes after [onStatusFailure] when a status read fails, so the caller can try again. */
    private fun streamAttempt(
        freshness: Freshness,
        ageLimit: StreamAgeLimit?,
        startupDemand: StartupDemand,
        onStatusFailure: (StatusReadFailure) -> Unit,
    ): Flow<StoreResult<V>> =
        interruptibleChannelFlow(onStatusFailure) {
            val producer = this
            val trackStartup: (FetchTicket?) -> Unit = { ticket ->
                if (freshness == Freshness.MustBeFresh) startupDemand.track(ticket)
            }
            val closeHandle =
                closeSignal.invokeOnCompletion { producer.cancel(storeClosedCancellation()) }
            try {
                val interruptedDemand = startupDemand.ticket
                if (sendTerminalOutcome(interruptedDemand)) return@interruptibleChannelFlow
                if (interruptedDemand?.hasSucceeded() == true) startupDemand.finish()
                var memory = residenceSnapshot()
                var startupReaderFailure: StoreException? = null
                var hydrated: ResidenceSnapshot<V>? = null
                if (memory.envelope == null || memory.needsReread) {
                    try {
                        hydrated = hydrateFromSot()
                    } catch (failure: StoreException) {
                        startupReaderFailure = failure
                    }
                }
                // A value that the source no longer holds counts as a memory miss.
                if (hydrated != null && hydrated.envelope !== memory.envelope) {
                    memory = memory.copy(envelope = null)
                }

                var planning = hydrated ?: residenceSnapshot()
                var planningEpoch = planning.state.staleEpoch
                var planningEligibleEnvelope =
                    if (
                        planning.envelope?.directRevalidationOwner != null &&
                        planning.envelope !== memory.envelope
                    ) {
                        memory.envelope
                    } else {
                        planning.envelope
                    }
                var planningEligibleRevision =
                    if (planningEligibleEnvelope === memory.envelope) {
                        memory.revision
                    } else {
                        planning.revision
                    }
                var plan =
                    planForStream(
                        freshness = freshness,
                        ageLimit = ageLimit,
                        snapshot = planning,
                        envelope = planningEligibleEnvelope,
                    )
                val initialReservation =
                    if (plan is FetchPlan.Skip) {
                        null
                    } else {
                        reserveFetch(
                            freshness = freshness,
                            collectorEligibleResidence = planningEligibleEnvelope,
                            collectorEligibleRevision = planningEligibleRevision,
                            enforceCollectorEligibility =
                                planning.envelope?.directRevalidationOwner != null &&
                                    planning.envelope !== planningEligibleEnvelope,
                            ageLimit = ageLimit,
                        )
                    }
                // A different ticket means that the interrupted fetch already left its slot, because
                // MustBeFresh joins a fetch that is still there. Its bookkeeping or its write can
                // still be running, so wait for the outcome before a new fetch takes its place.
                if (interruptedDemand !== initialReservation?.ticket) {
                    interruptedDemand?.outcome?.join()
                    if (sendTerminalOutcome(interruptedDemand)) return@interruptibleChannelFlow
                    if (interruptedDemand?.hasSucceeded() == true) startupDemand.finish()
                }
                trackStartup(initialReservation?.ticket)
                val reservedCollectorEnvelope =
                    initialReservation?.collectorEligibleResidence ?: planningEligibleEnvelope
                val reservedCollectorRevision =
                    initialReservation?.collectorEligibleRevision ?: planningEligibleRevision
                val reservedPlan = initialReservation?.plan ?: plan
                var initialTicket = initialReservation?.ticket
                planning = residenceSnapshot()
                planningEligibleEnvelope =
                    if (
                        planning.envelope?.directRevalidationOwner != null &&
                        planning.envelope !== memory.envelope
                    ) {
                        memory.envelope
                    } else {
                        planning.envelope
                    }
                planningEligibleRevision =
                    if (planningEligibleEnvelope === memory.envelope) {
                        memory.revision
                    } else {
                        planning.revision
                    }
                plan =
                    planForStream(
                        freshness = freshness,
                        ageLimit = ageLimit,
                        snapshot = planning,
                        envelope = planningEligibleEnvelope,
                    )

                val delivery =
                    StreamDelivery(
                        producer = producer,
                        freshness = freshness,
                        startupReaderFailure = startupReaderFailure,
                        ageLimit = ageLimit,
                        onFetchReserved = trackStartup,
                    )
                beforeInitialDeliveryTestGate()
                val initialDelivery = delivery.deliverInitial(
                    memoryEnvelope = memory.envelope,
                    memoryRevision = memory.revision,
                    memoryConfirmedWriterEnvelope = memory.confirmedWriterEnvelope,
                    reservedCollectorEnvelope = reservedCollectorEnvelope,
                    reservedCollectorRevision = reservedCollectorRevision,
                    reservedPlan = reservedPlan,
                    ticket = initialTicket,
                )
                planning = initialDelivery.snapshot
                plan = initialDelivery.plan
                initialTicket = initialDelivery.ticket

                if (freshness == Freshness.MustBeFresh && initialTicket != null) {
                    // Set if the stream already had its startup fetch, so this failure doesn't end it.
                    var laterFailure: FetchTicket? = null
                    delivery.startProjectionObserver()
                    while (true) {
                        val ticket = initialTicket ?: break
                        trackStartup(ticket)
                        val outcome = ticket.outcome.await()
                        beforeTicketOutcomeDeliveryTestGate()
                        when (outcome) {
                            is FetchOutcome.Committed -> {
                                delivery.retainCommittedTicket(ticket, outcome)
                                break
                            }

                            is FetchOutcome.Revalidated -> {
                                delivery.clearInitialTicket(ticket)
                                when (val delivered = delivery.deliverRevalidated(outcome)) {
                                    RevalidatedDelivery.Delivered -> break
                                    RevalidatedDelivery.Obsolete -> {
                                        initialTicket = ensureFetch(freshness)
                                        if (initialTicket == null) break
                                    }

                                    is RevalidatedDelivery.Replacement ->
                                        initialTicket = delivered.ticket
                                }
                            }

                            FetchOutcome.ObsoleteRevalidation -> {
                                delivery.clearInitialTicket(ticket)
                                initialTicket = ensureFetch(freshness)
                                if (initialTicket == null) break
                            }

                            // The server can have accepted the write before this stream started, so
                            // the stream fetches again.
                            FetchOutcome.Overtaken -> {
                                delivery.clearInitialTicket(ticket)
                                if (delivery.startWithWrite(dropped = ticket)) break
                                initialTicket = ensureFetch(freshness)
                                val replacement = initialTicket ?: break
                                delivery.replaceDroppedFetch(dropped = ticket, by = replacement)
                            }

                            // A clear discards the result of the fetch, even a failure. The stream
                            // still needs a value, so it fetches again, as it does when it finds the
                            // discarded fetch before this wait.
                            FetchOutcome.Superseded -> {
                                delivery.clearInitialTicket(ticket)
                                initialTicket = ensureFetch(freshness)
                                if (initialTicket == null) break
                                // The projection reads the status, which can interrupt this attempt.
                                trackStartup(initialTicket)
                                delivery.projectClearedResidence()
                            }

                            is FetchOutcome.Failed -> {
                                if (startupDemand.isFinished) {
                                    laterFailure = ticket
                                    break
                                }
                                delivery.clearInitialTicket(ticket)
                                delivery.deliverTerminalOutcome(outcome)
                                close()
                                return@interruptibleChannelFlow
                            }

                            is FetchOutcome.Deleted -> {
                                if (startupDemand.isFinished) {
                                    laterFailure = ticket
                                    break
                                }
                                delivery.clearInitialTicket(ticket)
                                if (outcome.invalidationKept) {
                                    initialTicket = ensureFetch(freshness)
                                    if (initialTicket == null) break
                                } else {
                                    delivery.deliverTerminalOutcome(outcome)
                                    close()
                                    return@interruptibleChannelFlow
                                }
                            }
                        }
                    }
                    startupDemand.finish()
                    planning = residenceSnapshot()
                    planningEpoch =
                        maxOf(
                            planningEpoch,
                            planning.envelope?.staleEpochAtCommit ?: planningEpoch,
                        )
                    plan =
                        planFor(
                            freshness = freshness,
                            snapshot = planning,
                        )
                    initialTicket = laterFailure
                }

                startupDemand.finish()
                delivery.start(
                    planningEpoch = planningEpoch,
                    initialTicket = initialTicket,
                    initialPlan = plan,
                )
                awaitCancellation()
            } finally {
                closeHandle.dispose()
            }
        }

    /**
     * A `channelFlow` that completes normally when [block] or one of its children fails with a
     * [StatusReadFailure]. A failed `channelFlow` cancels the emission that its collector is still
     * handling, and a retry operator then throws the failure instead of retrying.
     */
    private fun <T> interruptibleChannelFlow(
        onStatusFailure: (StatusReadFailure) -> Unit,
        block: suspend ProducerScope<T>.() -> Unit,
    ): Flow<T> =
        channelFlow {
            val output = this
            try {
                coroutineScope { AttemptScope(this, output).block() }
            } catch (failure: StatusReadFailure) {
                onStatusFailure(failure)
            }
        }

    /** Launches in [scope] and sends to [output]. */
    private class AttemptScope<T>(
        scope: CoroutineScope,
        private val output: ProducerScope<T>,
    ) : ProducerScope<T>,
        CoroutineScope by scope,
        SendChannel<T> by output {
        override val channel: SendChannel<T> get() = output.channel
    }

    /**
     * Ends a stream whose startup fetch failed, or reported a deletion, before an earlier attempt
     * could deliver it. Reads no status, because a status read is what interrupted that attempt.
     */
    private suspend fun ProducerScope<StoreResult<V>>.sendTerminalOutcome(
        ticket: FetchTicket?,
    ): Boolean {
        val exception = ticket?.settledTerminalException() ?: return false
        send(StoreResult.Error(exception.error, servedStale = false))
        return true
    }

    /** Returns null while this fetch runs and when its answer was saved or dropped. */
    private suspend fun FetchTicket.settledTerminalException(): StoreException? {
        if (!outcome.isCompleted) return null
        return when (val settled = outcome.await()) {
            is FetchOutcome.Failed -> settled.exception
            is FetchOutcome.Deleted -> serverDeletedException()
            else -> null
        }
    }

    /** Returns whether the answer of this fetch was saved or confirmed the resident value. */
    private suspend fun FetchTicket.hasSucceeded(): Boolean {
        if (!outcome.isCompleted) return false
        val settled = outcome.await()
        return settled is FetchOutcome.Committed || settled is FetchOutcome.Revalidated
    }

    /** Collector-local sequencer. Every public send occurs while [mutex] is held. */
    private inner class StreamDelivery(
        private val producer: ProducerScope<StoreResult<V>>,
        private val freshness: Freshness,
        private val startupReaderFailure: StoreException?,
        private val ageLimit: StreamAgeLimit?,
        private val onFetchReserved: (FetchTicket) -> Unit,
    ) {
        private val mutex = Mutex()
        private var publicHasValue = false
        private var loadingVisible = false
        private var localOnlyMissingEmitted = false

        /**
         * Why the key has no confirmed value: the last plan skipped the fetch, or the last fetch
         * ended without a value. A withdrawn optimistic create leaves nothing to show and starts no
         * fetch, so the stream then reports this again. A confirmed value or a newly watched fetch
         * clears it. [renderAbsentLocked] ignores it while a watched fetch can still answer.
         */
        private var absenceAnswer: AbsenceAnswer? = null
        private var watchedTicket: FetchTicket? = null
        private var awaitingCommitted: CommittedReaderWait? = null
        private var handledCommittedTicket: FetchTicket? = null
        private var latestReaderRecord: ReaderRecord<V>? = null
        private var publicServedStale = false
        private var servedStaleForWatchedTicket = false
        private var lastRevalidationRequestedRevision: Long? = null
            set(value) {
                field = value
                satisfiedRevision = null
            }
        private var satisfiedRevision: Long? = null
        private var terminalFailedDemand: FetchTicket? = null

        /** The fetch whose error the stream reported last, until it shows an up to date value. */
        private val failedFetch = MutableStateFlow<FetchTicket?>(null)
        private var suppressMissingUntilReaderRecovery = startupReaderFailure != null
        private var serverDeletionObserved = false
        private var lastDataFingerprint: DataFingerprint<V>? = null

        /**
         * The last value, if it reported a fetch in flight and no later result told the collector
         * that the fetch has ended. A `Revalidated` or an `Error` does not tell that while a fetch runs.
         */
        private var lastRefreshingResult: RefreshingResult<V>? = null

        /** The last fetch for whose end this stream started to wait in [awaitFetchEndLocked]. */
        private var fetchWithAwaitedEnd: FetchTicket? = null

        /** Whether the last result is a reader's error. */
        private var readerErrorVisible = false
        private var lastResultIsLoading = false

        /** Whether the reader works again after that error, so an unchanged result is due again. */
        private var repeatResultAfterReaderError = false

        /** The value that the collector received last. */
        private var lastSentValue: V? = null

        /** Whether the collector still sees a value as stale. An `Error` does not change that. */
        private var showsStaleValue = false
        private var lastConfirmedRevision: Long? = null
        private var projectionAuthorization: ProjectionAuthorization<V>? = null
        private var projectionObserverStarted = false
        private var streamEnded = false
        private var replacementFetch: ReplacementFetch? = null
        private val pendingFailureHandoffs = ArrayDeque<SettledTicketHandoff>()
        private var ticketLaunchBaseline: TicketLaunchBaselineEntry<V>? = null

        /** The stale epoch at the launch of the newest fetch that this stream requested. */
        private var requestedEpoch = 0L

        private suspend fun sendLocked(result: StoreResult<V>) {
            producer.send(result)
            lastResultIsLoading = result is StoreResult.Loading
            lastRefreshingResult = null
            readerErrorVisible = false
            repeatResultAfterReaderError = false
            if (result is StoreResult.Data) lastSentValue = result.value
            when (result) {
                is StoreResult.Data -> showsStaleValue = result.isStale
                is StoreResult.Loading, is StoreResult.Revalidated -> showsStaleValue = false
                is StoreResult.Error -> Unit
            }
            val isUpToDate =
                result is StoreResult.Revalidated ||
                    (result is StoreResult.Data && !result.isStale && result.origin != Origin.OVERLAY)
            if (isUpToDate) failedFetch.value = null
        }

        /** Sends [data], which reports that [fetch] is in flight unless [fetch] is `null`. */
        private suspend fun sendDataLocked(
            data: StoreResult.Data<V>,
            fetch: FetchTicket?,
        ) {
            sendLocked(data)
            if (fetch != null) awaitFetchEndLocked(data, fetch)
        }

        /**
         * Sends [result], a `Revalidated` or an `Error`. It carries no value, so a collector can
         * still show the last value with `refreshing`. If a fetch that can change [envelope] still
         * runs, this keeps waiting for its end.
         */
        private suspend fun sendWithoutValueLocked(
            result: StoreResult<V>,
            envelope: ValueEnvelope<V>?,
        ) {
            val last = lastRefreshingResult
            sendLocked(result)
            if (last == null) return
            val runningFetch =
                last.fetch.takeUnless { it.outcome.isCompleted } ?: fetchReplacing(envelope)
            if (runningFetch != null) awaitFetchEndLocked(last.data, runningFetch)
        }

        private fun awaitFetchEndLocked(
            data: StoreResult.Data<V>,
            fetch: FetchTicket,
        ) {
            lastRefreshingResult = RefreshingResult(data, fetch)
            if (fetchWithAwaitedEnd === fetch) return
            fetchWithAwaitedEnd = fetch
            producer.launch {
                fetch.outcome.join()
                mutex.withLock { reportFetchEndLocked() }
            }
        }

        /**
         * Sends the visible value again without `refreshing` if the last value reported a fetch
         * that has ended since then, and no other fetch runs. This stream learns nothing else about
         * the end of a fetch that it doesn't wait for, or whose value an overlay hides. If the
         * policy withholds the value by now, first requests a fetch, and sends the value only if
         * that starts no fetch. [requested] tells that this was done.
         *
         * Does nothing while another result can follow, from a fetch that this stream waits for, a
         * reader row or a projection. The code that handles those calls this again.
         */
        private suspend fun reportFetchEndLocked(requested: Boolean = false) {
            val last = lastRefreshingResult ?: return
            val visible = lastDataFingerprint ?: return
            if (!last.fetch.outcome.isCompleted) return
            if (watchedTicket != null || awaitingCommitted != null) return
            val runningFetch = fetchReplacing(visible.envelope)
            if (runningFetch != null) {
                awaitFetchEndLocked(last.data, runningFetch)
                return
            }

            val saved = last.fetch.disposition.value as? FetchDisposition.Committed
            if (saved != null && !isRowDelivered(last.fetch, saved)) return
            val current = residence.value
            if (current?.value != visible.envelope?.value) return
            if (overlay != null && !isProjected(visible)) return
            if (!requested && !visible.isOverlaid && withholds(current)) {
                requestAndDeliverLocked(forceRequest = true)
                // A custom validator can keep the value. The request then sends nothing.
                reportFetchEndLocked(requested = true)
                return
            }
            val data =
                if (visible.isOverlaid || current == null) {
                    StoreResult.Data(
                        value = last.data.value,
                        origin = last.data.origin,
                        age = last.data.age,
                        isStale = last.data.isStale,
                        refreshing = false,
                    )
                } else {
                    // Another caller's 304 can have confirmed the value.
                    toData(
                        envelope = current,
                        freshness = freshness,
                        originOverride = last.data.origin,
                        refreshingOverride = false,
                    ).also { publicServedStale = it.isStale && staleServingTolerated(freshness) }
                }
            sendLocked(data)
            telemetry?.onServe(key, data.origin)
            publicHasValue = true
            loadingVisible = false
        }

        /** Returns whether the overlay still gives the [visible] value. */
        private fun isProjected(visible: DataFingerprint<V>): Boolean {
            val ready = projectionSnapshot?.value as? ProjectionSnapshot.Ready<V> ?: return false
            if (!ready.base.matches(checkNotNull(projectionResidence).value.base)) return false
            return when (val projection = ready.projection) {
                is Projection.Value -> !visible.isOverlaid
                is Projection.Overlaid ->
                    visible.isOverlaid && projection.value == visible.overlaidValue
                Projection.Absent -> false
            }
        }

        /**
         * Returns whether the policy hides [envelope], which this stream already shows. Doesn't
         * read the status, because the visible value could change during that.
         */
        private fun withholds(envelope: ValueEnvelope<V>?): Boolean {
            if (freshness !is Freshness.MaxAge && freshness != Freshness.MustBeFresh) return false
            val meta = envelope?.meta ?: return true
            return envelope.staleEpochAtCommit < state.value.staleEpoch ||
                ageLimit?.accepts(meta, wallClock.nowEpochMillis()) == false
        }

        /** Returns whether this stream has handled the reader row that [fetch] saved. */
        private fun isRowDelivered(
            fetch: FetchTicket,
            saved: FetchDisposition.Committed,
        ): Boolean =
            latestReaderRecord?.let { record ->
                isCausallyCurrent(
                    record,
                    CommittedReaderWait(
                        ticket = fetch,
                        successfulWriteSequenceAtOutcome = saved.successfulWriteSequence,
                        attribution = saved.attribution,
                        rawReaderGen = saved.rawReaderGen,
                        rawCommitCutoff = saved.rawCommitCutoff,
                        authoritativeRawSequence = saved.authoritativeRawSequence,
                    ),
                )
            } == true

        /** Propagates cooperative fetch cancellation to the owning public stream. */
        private suspend fun awaitTicketOutcome(ticket: FetchTicket): FetchOutcome =
            try {
                ticket.outcome.await()
            } catch (cancellation: CancellationException) {
                producer.cancel(cancellation)
                throw cancellation
            }

        /**
         * Plans with [ageLimit]. The launch plan of a ticket, from [reserveFetch] or
         * [launchBaselineFor], judges the real age.
         */
        private fun planFor(
            freshness: Freshness,
            snapshot: ResidenceSnapshot<V>,
            envelope: ValueEnvelope<V>? = snapshot.envelope,
        ): FetchPlan = planForStream(freshness, ageLimit, snapshot, envelope)

        /**
         * Records that the value at [revision] satisfies this stream, so that it does not request
         * a fetch for that revision again. For a `MaxAge` stream the record holds only while
         * [ageLimit] accepts the value, because the value gets too old without a new revision.
         */
        private fun demandSatisfiedAt(revision: Long) {
            terminalFailedDemand = null
            lastRevalidationRequestedRevision = revision
            satisfiedRevision = revision
        }

        /** Returns whether a request for [revision] was made or was not needed. */
        private fun requestCovers(
            revision: Long,
            meta: StoreMeta?,
            nowEpochMillis: Long,
        ): Boolean {
            if (lastRevalidationRequestedRevision != revision) return false
            if (satisfiedRevision != revision || ageLimit == null || meta == null) return true
            return ageLimit.accepts(meta, nowEpochMillis)
        }

        /** Plans only from residence this collector is authorized to observe. */
        private fun collectorPlanFor(
            snapshot: ResidenceSnapshot<V>,
            eligibleBaseline: ValueEnvelope<V>? =
                lastDataFingerprint?.envelope ?: projectionAuthorization?.base?.envelope,
            eligibleBaselineRevision: Long? =
                projectionAuthorization?.base?.revision ?: lastConfirmedRevision,
        ): CollectorFetchPlan<V> {
            val current = snapshot.envelope
            val currentIsForeignOwner =
                current?.directRevalidationOwner != null && current !== eligibleBaseline
            val eligibleEnvelope = if (currentIsForeignOwner) eligibleBaseline else current
            val eligibleRevision =
                if (currentIsForeignOwner) {
                    eligibleBaselineRevision ?: snapshot.revision
                } else {
                    snapshot.revision
                }
            val eligibleProjectionBase =
                if (currentIsForeignOwner) {
                    projectionAuthorization?.base?.takeIf { base ->
                        base.envelope === eligibleEnvelope && base.revision == eligibleRevision
                    }
                } else {
                    snapshot.projectionBase
                }
            val plan =
                planFor(
                    freshness = freshness,
                    snapshot = snapshot,
                    envelope = eligibleEnvelope,
                )
            return CollectorFetchPlan(
                eligibleEnvelope = eligibleEnvelope,
                eligibleRevision = eligibleRevision,
                plan = if (showsDuringReplacement(eligibleEnvelope)) plan.servingResident() else plan,
                currentIsForeignOwner = currentIsForeignOwner,
                eligibleProjectionBase = eligibleProjectionBase,
            )
        }

        /** Returns whether this stream shows [envelope] while its [replacementFetch] runs. */
        private fun showsDuringReplacement(envelope: ValueEnvelope<V>?): Boolean {
            val replacement = replacementFetch?.takeIf { it.ticket === watchedTicket } ?: return false
            val showsSavesAfter = replacement.showsSavesAfter ?: return false
            return envelope?.isSavedAfter(showsSavesAfter) == true
        }

        suspend fun replaceDroppedFetch(
            dropped: FetchTicket,
            by: FetchTicket,
        ) = mutex.withLock { replaceDroppedFetchLocked(dropped, by) }

        /** Records that the fetch [by] replaces [dropped], whose answer a write made obsolete. */
        private fun replaceDroppedFetchLocked(
            dropped: FetchTicket,
            by: FetchTicket,
        ) {
            val previous = replacementFetch?.takeIf { it.ticket === dropped }
            replacementFetch =
                ReplacementFetch(
                    ticket = by,
                    showsSavesAfter = previous?.let { it.showsSavesAfter ?: dropped.lastSaveAtLaunch },
                )
        }

        /**
         * Starts a `MustBeFresh` stream with the value of a write that overtook [dropped], and
         * returns `true`, also if an overlay hides that value. Returns `false` if the stream has to
         * wait for another fetch first, because [dropped] is the first fetch whose answer was
         * dropped or because no write was saved.
         */
        suspend fun startWithWrite(dropped: FetchTicket): Boolean =
            mutex.withLock {
                fun writeIsSaved() = residence.value?.isSavedAfter(dropped.lastSaveAtLaunch) == true
                if (replacementFetch?.ticket !== dropped || !writeIsSaved()) return false
                deliverOvertakenLocked(dropped)
                // A clear can remove the value before the stream shows it.
                val started = publicHasValue || writeIsSaved()
                if (!started) watchedTicket = null
                started
            }

        private fun collectorPlanFor(
            snapshot: ResidenceSnapshot<V>,
            eligibleBaseline: EligibleBaseline<V>,
        ): CollectorFetchPlan<V> =
            collectorPlanFor(
                snapshot = snapshot,
                eligibleBaseline = eligibleBaseline.envelope,
                eligibleBaselineRevision = eligibleBaseline.revision,
            )

        /** Rechecks collector demand under stateLock without changing the ticket's live baseline. */
        private suspend fun ensureFetchForCollector(
            collectorPlan: CollectorFetchPlan<V>,
        ): FetchTicket? {
            val reservation = reserveFetch(
                freshness = freshness,
                collectorEligibleResidence = collectorPlan.eligibleEnvelope,
                collectorEligibleRevision = collectorPlan.eligibleRevision,
                enforceCollectorEligibility = collectorPlan.currentIsForeignOwner,
                ageLimit = ageLimit,
            ) ?: return null
            onFetchReserved(reservation.ticket)
            rememberTicketLaunchBaseline(
                reservation.ticket,
                TicketLaunchBaseline(
                    reservation.collectorEligibleResidence,
                    reservation.collectorEligibleRevision,
                    reservation.plan,
                ),
            )
            return reservation.ticket
        }

        private fun rememberTicketLaunchBaseline(
            ticket: FetchTicket,
            baseline: TicketLaunchBaseline<V>,
        ) {
            ticketLaunchBaseline = TicketLaunchBaselineEntry(ticket, baseline)
            requestedEpoch = maxOf(requestedEpoch, ticket.staleEpochAtLaunch)
        }

        /**
         * Keeps a mapped SoT value eligible when a later 304 owns only its refreshed metadata. A
         * stream that already shows a newer confirmation of that value keeps that one. With the
         * older metadata the value could seem stale or too old, and callers that confirm the value
         * for each other would fetch without end.
         */
        private fun readerEligibleBaseline(
            notification: ReaderRecord<V>,
            current: ValueEnvelope<V>?,
        ): EligibleBaseline<V> {
            // The overlay can hide a value that this stream has accepted.
            val visible = lastDataFingerprint?.envelope ?: projectionAuthorization?.base?.envelope
            val row = notification as? ReaderRecord.Row<V>
            if (current != null && current === visible) {
                return EligibleBaseline(current, row?.residenceRevision ?: checkNotNull(lastConfirmedRevision))
            }
            val mapped = row?.envelope

            fun isCurrentValue(value: V?): Boolean =
                if (overlay == null) value == current?.value else value === current?.value
            val sameValue = mapped != null && isCurrentValue(mapped.value)
            return if (
                current?.directRevalidationOwner != null &&
                    mapped?.directRevalidationOwner == null &&
                    sameValue &&
                    !visible.confirmsLaterThan(mapped)
            ) {
                EligibleBaseline(mapped, row.residenceRevision)
            } else if (
                row != null && current?.directRevalidationOwner != null && !isCurrentValue(visible?.value)
            ) {
                // The row of a save can arrive after a 304 has confirmed the saved value.
                EligibleBaseline(current, row.residenceRevision)
            } else {
                EligibleBaseline(
                    envelope = visible,
                    revision = projectionAuthorization?.base?.revision ?: lastConfirmedRevision ?: 0L,
                )
            }
        }

        /** Only values that this store saved or confirmed have a save number. */
        private fun ValueEnvelope<V>?.confirmsLaterThan(mapped: ValueEnvelope<V>?): Boolean {
            if (this == null || mapped == null || value != mapped.value) return false
            val shown = (meta as? EngineStoreMeta)?.save ?: return false
            val saved = (mapped.meta as? EngineStoreMeta)?.save ?: return true
            return shown.number > saved.number
        }

        /** Reconstructs the policy posture that was eligible when [ticket] reserved demand. */
        private fun launchBaselineFor(
            ticket: FetchTicket,
            snapshot: ResidenceSnapshot<V>,
        ): TicketLaunchBaseline<V> {
            val remembered = ticketLaunchBaseline?.takeIf { it.ticket === ticket }?.baseline
            @Suppress("UNCHECKED_CAST")
            val launchBaseline =
                remembered ?: run {
                    val envelope = ticket.residenceEnvelopeAtLaunch as? ValueEnvelope<V>
                    TicketLaunchBaseline(
                        envelope = envelope,
                        revision = ticket.requestRevision,
                        plan =
                            validator.plan(
                                FreshnessContext(
                                    hasResidentValue = envelope != null,
                                    meta = envelope?.meta,
                                    epochStale =
                                        envelope != null &&
                                            envelope.staleEpochAtCommit <
                                            ticket.staleEpochAtLaunch,
                                    freshness = freshness,
                                    nowEpochMillis = ticket.nowEpochMillisAtLaunch,
                                    status = ticket.statusAtLaunch,
                                ),
                            ),
                    )
                }
            val currentPlan =
                planFor(
                    freshness = freshness,
                    snapshot = snapshot,
                    envelope = launchBaseline.envelope,
                )
            return TicketLaunchBaseline(
                envelope = launchBaseline.envelope,
                revision = launchBaseline.revision,
                plan =
                    if (launchBaseline.plan.servesResident) {
                        currentPlan
                    } else {
                        launchBaseline.plan
                    },
            )
        }

        suspend fun deliverInitial(
            memoryEnvelope: ValueEnvelope<V>?,
            memoryRevision: Long,
            memoryConfirmedWriterEnvelope: ValueEnvelope<V>?,
            reservedCollectorEnvelope: ValueEnvelope<V>?,
            reservedCollectorRevision: Long,
            reservedPlan: FetchPlan,
            ticket: FetchTicket?,
        ): InitialDelivery<V> =
            mutex.withLock {
                if (ticket != null) {
                    rememberTicketLaunchBaseline(
                        ticket,
                        TicketLaunchBaseline(
                            reservedCollectorEnvelope,
                            reservedCollectorRevision,
                            reservedPlan,
                        ),
                    )
                }
                if (
                    overlay != null &&
                    reservedCollectorEnvelope == null &&
                    reservedPlan !is FetchPlan.Skip &&
                    startupReaderFailure == null
                ) {
                    emitLoadingLocked()
                }
                var snapshot = residenceSnapshot()
                var collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                var plan = collectorPlan.plan
                var effectiveTicket = ticket
                if (plan !is FetchPlan.Skip && effectiveTicket == null) {
                    effectiveTicket = ensureFetchForCollector(collectorPlan)
                    snapshot = residenceSnapshot()
                    collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                    plan = collectorPlan.plan
                }
                afterInitialPlanningSnapshotTestGate()
                // A reader can re-observe the reserved row while the joined write is still in
                // persistence. That observation advances the revision, and can re-envelope the
                // row, without changing the value this collector reserved.
                val reservedValueStillEligible = { current: CollectorFetchPlan<V> ->
                    reservedCollectorEnvelope != null &&
                        current.eligibleEnvelope != null &&
                        current.eligibleEnvelope.value == reservedCollectorEnvelope.value
                }
                val pendingSettledTailAtRecapture =
                    effectiveTicket != null &&
                        !effectiveTicket.outcome.isCompleted &&
                        (snapshot.state.fetch as? FetchSlot.InFlight)?.ticket !== effectiveTicket &&
                        effectiveTicket.requestRevision != snapshot.revision &&
                        !(
                            effectiveTicket === ticket &&
                                effectiveTicket.disposition.value is FetchDisposition.Committing &&
                                (
                                    reservedCollectorRevision == snapshot.revision ||
                                        reservedValueStillEligible(collectorPlan)
                                )
                        )
                val pendingExactRevalidation =
                    pendingSettledTailAtRecapture &&
                        (effectiveTicket.disposition.value as? FetchDisposition.Revalidated)
                            ?.envelope === snapshot.envelope
                if (pendingExactRevalidation) {
                    if (
                        reservedCollectorEnvelope != null &&
                        reservedPlan.servesResident &&
                        plan.servesResident
                    ) {
                        deliverDataLocked(
                            reservedCollectorEnvelope,
                            revision = reservedCollectorRevision,
                            authority = DataDeliveryAuthority.CollectorBaseline,
                        )
                    } else {
                        emitLoadingLocked()
                    }
                } else if (
                    pendingSettledTailAtRecapture &&
                    (snapshot.envelope == null || !plan.servesResident)
                ) {
                    emitLoadingLocked()
                }
                val observedOuterOutcome =
                    when {
                        effectiveTicket == null -> null
                        effectiveTicket.outcome.isCompleted -> awaitTicketOutcome(effectiveTicket)
                        pendingSettledTailAtRecapture -> awaitTicketOutcome(effectiveTicket)
                        else -> null
                    }
                if (pendingSettledTailAtRecapture) {
                    snapshot = residenceSnapshot()
                    collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                    plan = collectorPlan.plan
                }
                val completedOuterOutcome =
                    observedOuterOutcome?.takeIf { outcome ->
                        freshness != Freshness.MustBeFresh &&
                            effectiveTicket?.let { ticket ->
                                if (outcome is FetchOutcome.Failed) {
                                    residenceAdvancedFrom(ticket, snapshot)
                                } else {
                                    ticket.requestRevision != snapshot.revision
                                }
                            } == true
                    }
                val completedExactRevalidation =
                    (completedOuterOutcome as? FetchOutcome.Revalidated)
                        ?.takeIf { snapshot.envelope === it.envelope }
                var completedExactRevalidationDelivery: RevalidatedDelivery? = null
                if (
                    completedExactRevalidation != null &&
                    !revalidatedSatisfiesDemand(
                        snapshot,
                        planFor(
                            freshness = freshness,
                            snapshot = snapshot,
                        ),
                    )
                ) {
                    val revalidationDelivery =
                        deliverRevalidatedLocked(
                            settledOutcome = completedExactRevalidation,
                            watchReplacement = false,
                        )
                    completedExactRevalidationDelivery = revalidationDelivery
                    effectiveTicket =
                        when (val delivery = revalidationDelivery) {
                            is RevalidatedDelivery.Replacement -> delivery.ticket
                            RevalidatedDelivery.Delivered -> null
                            RevalidatedDelivery.Obsolete -> {
                                snapshot = residenceSnapshot()
                                collectorPlan =
                                    collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                                plan = collectorPlan.plan
                                if (plan is FetchPlan.Skip) {
                                    null
                                } else {
                                    ensureFetchForCollector(collectorPlan)
                                }
                            }
                        }
                    snapshot = residenceSnapshot()
                    collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                    plan = collectorPlan.plan
                }
                if (completedOuterOutcome is FetchOutcome.Committed) {
                    installCommittedWaitLocked(
                        checkNotNull(effectiveTicket),
                        completedOuterOutcome,
                    )
                } else if (
                    completedOuterOutcome != null &&
                    completedExactRevalidation == null &&
                    (completedOuterOutcome !is FetchOutcome.Deleted || snapshot.envelope != null)
                ) {
                    // The outer ticket no longer covers the final residence. Hand ownership to
                    // its replacement before the first public send, then surface the old outcome
                    // with its pre-handoff served-stale state.
                    val outerTicket = checkNotNull(effectiveTicket)
                    if (completedOuterOutcome is FetchOutcome.Deleted) {
                        handleOutcomeLocked(outerTicket, completedOuterOutcome, false)
                        serverDeletionObserved = false
                        effectiveTicket = null
                    }
                    val needsFetch =
                        if (completedOuterOutcome is FetchOutcome.Failed) {
                            needsFetchAfterFailureLocked(snapshot, plan)
                        } else {
                            plan !is FetchPlan.Skip
                        }
                    val replacement =
                        if (needsFetch) ensureFetchForCollector(collectorPlan) else null
                    if (replacement != null) {
                        if (completedOuterOutcome is FetchOutcome.Failed) {
                            enqueueFailureHandoff(
                                SettledTicketHandoff(
                                    ticket = outerTicket,
                                    outcome = completedOuterOutcome,
                                    servedStale = false,
                                ),
                            )
                        }
                        effectiveTicket = replacement
                    }
                    snapshot = residenceSnapshot()
                    collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                    plan = collectorPlan.plan
                }
                var initialPublicDeliveryCompleted =
                    completedExactRevalidationDelivery == RevalidatedDelivery.Delivered ||
                        (completedExactRevalidationDelivery is RevalidatedDelivery.Replacement &&
                            completedExactRevalidationDelivery.publicDeliveryCompleted)
                if (
                    effectiveTicket != null &&
                    (effectiveTicket !== ticket || observedOuterOutcome == null)
                ) {
                    beforeReplacementDispositionClassificationTestGate()
                }
                val classifiedReplacementTickets = mutableSetOf<FetchTicket>()
                var replacementClassifications = 0
                var replacementClassificationCapped = false
                var replacementCommitRetainedServableRow = false
                var replacementCommittingTailRetained = false
                replacementClassification@ while (!initialPublicDeliveryCompleted) {
                    val candidate = effectiveTicket ?: break
                    if (candidate === ticket && observedOuterOutcome != null) break
                    val status = readStatus()
                    // Under one lock, so that no commit can land between the two reads.
                    val disposition =
                        stateLock.withLock {
                            snapshot = residenceSnapshotLocked(status)
                            candidate.disposition.value
                        }
                    collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                    plan = collectorPlan.plan
                    if (disposition is FetchDisposition.InFlight) break
                    val originalServableBaseline =
                        candidate === ticket &&
                            reservedCollectorEnvelope != null &&
                            reservedPlan.servesResident &&
                            collectorPlan.plan.servesResident &&
                            (
                                collectorPlan.eligibleEnvelope == reservedCollectorEnvelope ||
                                    (
                                        disposition is FetchDisposition.Committing &&
                                            reservedValueStillEligible(collectorPlan)
                                    )
                            )
                    if (disposition is FetchDisposition.Committing) {
                        if (originalServableBaseline) {
                            // A projection is authorized only against the current residence, so
                            // once a reader has re-observed the reserved value an overlay collector
                            // delivers the re-observed row that carries it. A reserved row that is
                            // still current stays the baseline even when eligibility falls back to
                            // the startup memory row.
                            val reservedIsCurrent =
                                reservedCollectorEnvelope === snapshot.envelope &&
                                    reservedCollectorRevision == snapshot.revision
                            val reobservedBaseline =
                                collectorPlan.eligibleEnvelope?.takeIf { eligible ->
                                    overlay != null &&
                                        !reservedIsCurrent &&
                                        eligible === snapshot.envelope &&
                                        collectorPlan.eligibleRevision == snapshot.revision
                                }
                            deliverDataLocked(
                                envelope =
                                    reobservedBaseline ?: checkNotNull(reservedCollectorEnvelope),
                                revision =
                                    if (reobservedBaseline != null) {
                                        collectorPlan.eligibleRevision
                                    } else {
                                        reservedCollectorRevision
                                    },
                                projectionBase =
                                    if (reobservedBaseline != null) {
                                        collectorPlan.eligibleProjectionBase
                                    } else {
                                        null
                                    },
                                originOverride =
                                    if (
                                        canRestampEngineMemoryOrigin(
                                            memoryEnvelope = memoryEnvelope,
                                            memoryRevision = memoryRevision,
                                            currentEnvelope = snapshot.envelope,
                                            currentRevision = snapshot.revision,
                                            confirmedWriterEnvelope = memoryConfirmedWriterEnvelope,
                                        )
                                    ) {
                                        Origin.MEMORY
                                    } else {
                                        null
                                    },
                                authority = DataDeliveryAuthority.CollectorBaseline,
                            )
                        } else if (
                            collectorPlan.eligibleEnvelope == null ||
                            !collectorPlan.plan.servesResident ||
                            collectorPlan.eligibleEnvelope.value == disposition.attribution.value
                        ) {
                            emitLoadingLocked()
                        }
                        replacementCommittingTailRetained = true
                        break@replacementClassification
                    }
                    if (++replacementClassifications > 32) {
                        if (
                            collectorPlan.eligibleEnvelope == null ||
                            !collectorPlan.plan.servesResident
                        ) {
                            emitLoadingLocked()
                        }
                        replacementClassificationCapped = true
                        break@replacementClassification
                    }
                    if (!classifiedReplacementTickets.add(candidate)) {
                        break@replacementClassification
                    }
                    var revalidationReplacementReservedBeforeTail: FetchTicket? = null
                    when (disposition) {
                        is FetchDisposition.Committed -> {
                            if (
                                candidate === ticket ||
                                collectorPlan.eligibleEnvelope == null ||
                                !collectorPlan.plan.servesResident ||
                                collectorPlan.eligibleEnvelope.value ==
                                disposition.attribution.value
                            ) {
                                emitLoadingLocked()
                            } else {
                                replacementCommitRetainedServableRow = true
                            }
                        }

                        is FetchDisposition.Revalidated -> {
                            if (snapshot.envelope === disposition.envelope) {
                                val baseline = launchBaselineFor(candidate, snapshot)
                                val currentPlan =
                                    planFor(
                                        freshness = freshness,
                                        snapshot = snapshot,
                                    )
                                val currentSatisfiesDemand =
                                    revalidatedSatisfiesDemand(snapshot, currentPlan)
                                // Revalidated publishes before its bookkeeping/outcome tail. The
                                // old durable status cannot supersede an owner covering this epoch.
                                val exactOwnerCoversCurrentEpoch =
                                    disposition.envelope.staleEpochAtCommit >=
                                        snapshot.state.staleEpoch
                                val replacement =
                                    if (currentSatisfiesDemand || exactOwnerCoversCurrentEpoch) {
                                        null
                                    } else {
                                        ensureFetchForCollector(
                                            CollectorFetchPlan(
                                                eligibleEnvelope = baseline.envelope,
                                                eligibleRevision = baseline.revision,
                                                plan = baseline.plan,
                                                currentIsForeignOwner =
                                                    snapshot.envelope
                                                        ?.directRevalidationOwner != null &&
                                                        snapshot.envelope !== baseline.envelope,
                                            ),
                                        )
                                    }
                                revalidationReplacementReservedBeforeTail = replacement
                                if (
                                    currentSatisfiesDemand ||
                                    exactOwnerCoversCurrentEpoch ||
                                    replacement != null
                                ) {
                                    if (
                                        baseline.envelope != null &&
                                        baseline.plan.servesResident
                                    ) {
                                        deliverDataLocked(
                                            baseline.envelope,
                                            revision = baseline.revision,
                                            authority = DataDeliveryAuthority.CollectorBaseline,
                                        )
                                    } else {
                                        emitLoadingLocked()
                                    }
                                }
                            } else if (
                                collectorPlan.eligibleEnvelope == null ||
                                !collectorPlan.plan.servesResident
                            ) {
                                emitLoadingLocked()
                            }
                        }

                        else -> {
                            if (
                                collectorPlan.eligibleEnvelope == null ||
                                !collectorPlan.plan.servesResident
                            ) {
                                emitLoadingLocked()
                            }
                        }
                    }

                    val outcome = candidate.outcome.await()
                    snapshot = residenceSnapshot()
                    collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                    plan = collectorPlan.plan
                    when (outcome) {
                        is FetchOutcome.Committed -> {
                            installCommittedWaitLocked(candidate, outcome)
                            break@replacementClassification
                        }

                        is FetchOutcome.Revalidated -> {
                            if (revalidationReplacementReservedBeforeTail != null) {
                                effectiveTicket = revalidationReplacementReservedBeforeTail
                                initialPublicDeliveryCompleted = true
                                continue@replacementClassification
                            }
                            if (latestConfirmation(outcome, snapshot) == null) {
                                effectiveTicket =
                                    if (plan is FetchPlan.Skip) {
                                        null
                                    } else {
                                        ensureFetchForCollector(collectorPlan)
                                    }
                                continue@replacementClassification
                            }
                            when (
                                val delivery =
                                    deliverRevalidatedLocked(
                                        settledOutcome = outcome,
                                        watchReplacement = false,
                                    )
                            ) {
                                RevalidatedDelivery.Delivered -> {
                                    effectiveTicket = null
                                    initialPublicDeliveryCompleted = true
                                }

                                RevalidatedDelivery.Obsolete -> {
                                    snapshot = residenceSnapshot()
                                    collectorPlan =
                                        collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                                    plan = collectorPlan.plan
                                    effectiveTicket =
                                        if (plan is FetchPlan.Skip) {
                                            null
                                        } else {
                                            ensureFetchForCollector(collectorPlan)
                                        }
                                }

                                is RevalidatedDelivery.Replacement -> {
                                    effectiveTicket = delivery.ticket
                                    initialPublicDeliveryCompleted =
                                        delivery.publicDeliveryCompleted
                                }
                            }
                        }

                        is FetchOutcome.Failed -> {
                            // Keep the ticket, so streamAttempt handles the outcome, as it does for
                            // a fetch that settles later.
                            if (freshness == Freshness.MustBeFresh) break@replacementClassification
                            if (residenceAdvancedFrom(candidate, snapshot)) {
                                enqueueFailureHandoff(
                                    SettledTicketHandoff(
                                        ticket = candidate,
                                        outcome = outcome,
                                        servedStale = publicServedStale,
                                    ),
                                )
                                effectiveTicket =
                                    if (needsFetchAfterFailureLocked(snapshot, plan)) {
                                        ensureFetchForCollector(collectorPlan)
                                    } else {
                                        null
                                    }
                                continue@replacementClassification
                            }
                            break@replacementClassification
                        }

                        is FetchOutcome.Deleted -> {
                            // Keep the ticket, as for a failure.
                            if (freshness == Freshness.MustBeFresh) break@replacementClassification
                            handleOutcomeLocked(candidate, outcome, false)
                            effectiveTicket = null
                            initialPublicDeliveryCompleted = true
                        }

                        FetchOutcome.ObsoleteRevalidation,
                        FetchOutcome.Overtaken,
                        FetchOutcome.Superseded,
                        -> {
                            effectiveTicket =
                                if (plan is FetchPlan.Skip) {
                                    null
                                } else {
                                    ensureFetchForCollector(collectorPlan)
                                }
                        }
                    }
                }
                snapshot = residenceSnapshot()
                collectorPlan = collectorPlanFor(snapshot, memoryEnvelope, memoryRevision)
                plan = collectorPlan.plan
                // A commit can land after the earlier outcome snapshot. Recognize only this
                // ticket's exact writer envelope before generic residence delivery so an absent
                // start keeps its Loading -> causally observed Data contract.
                val finalCommittedDisposition =
                    effectiveTicket?.disposition?.value as? FetchDisposition.Committed
                if (
                    awaitingCommitted == null &&
                    finalCommittedDisposition != null &&
                    snapshot.envelope?.isSavedBy(finalCommittedDisposition.attribution) == true
                ) {
                    installCommittedWaitLocked(
                        checkNotNull(effectiveTicket),
                        finalCommittedDisposition,
                    )
                }
                val currentResidencePlan =
                    planFor(
                        freshness = freshness,
                        snapshot = snapshot,
                    )
                val reservedBaselineCurrentPlan =
                    planFor(
                        freshness = freshness,
                        snapshot = snapshot,
                        envelope = reservedCollectorEnvelope,
                    )
                beforeInitialOriginClassificationTestGate()
                val memoryOverride =
                    canRestampEngineMemoryOrigin(
                        memoryEnvelope = memoryEnvelope,
                        memoryRevision = memoryRevision,
                        currentEnvelope = snapshot.envelope,
                        currentRevision = snapshot.revision,
                        confirmedWriterEnvelope = memoryConfirmedWriterEnvelope,
                    )
                if (effectiveTicket != null) {
                    if (watchedTicket !== effectiveTicket) {
                        watchedTicket = effectiveTicket
                        servedStaleForWatchedTicket = publicServedStale
                    }
                    lastRevalidationRequestedRevision = effectiveTicket.requestRevision
                } else if (awaitingCommitted == null) {
                    watchedTicket = null
                }
                when {
                    initialPublicDeliveryCompleted -> Unit

                    replacementCommittingTailRetained -> Unit

                    // The loop already emitted Loading when the final residence was absent or
                    // withheld. A policy-servable different row stays silent here until the
                    // retained effective-ticket watcher classifies its ordered tail.
                    replacementClassificationCapped -> Unit

                    pendingSettledTailAtRecapture &&
                        awaitingCommitted != null &&
                        snapshot.envelope != null &&
                        plan !is FetchPlan.Skip &&
                        plan.servesResident -> Unit

                    completedExactRevalidation != null &&
                        completedExactRevalidationDelivery == null &&
                        reservedPlan.servesResident &&
                        reservedBaselineCurrentPlan.servesResident &&
                        reservedCollectorEnvelope != null &&
                        ticket?.residenceRevisionAtLaunch == ticket?.requestRevision &&
                        revalidatedSatisfiesDemand(snapshot, currentResidencePlan) ->
                        deliverDataLocked(
                            envelope = reservedCollectorEnvelope,
                            revision = reservedCollectorRevision,
                            originOverride =
                                if (
                                    canRestampEngineMemoryOrigin(
                                        memoryEnvelope = memoryEnvelope,
                                        memoryRevision = memoryRevision,
                                        currentEnvelope = reservedCollectorEnvelope,
                                        currentRevision = reservedCollectorRevision,
                                        confirmedWriterEnvelope = memoryConfirmedWriterEnvelope,
                                    )
                                ) {
                                    Origin.MEMORY
                                } else {
                                    null
                                },
                            authority = DataDeliveryAuthority.CollectorBaseline,
                        )

                    replacementCommitRetainedServableRow && awaitingCommitted != null -> Unit

                    awaitingCommitted != null ||
                        (completedExactRevalidation != null &&
                            completedExactRevalidationDelivery == null) ->
                        emitLoadingLocked()

                    collectorPlan.currentIsForeignOwner &&
                        collectorPlan.eligibleEnvelope != null &&
                        plan.servesResident ->
                        deliverDataLocked(
                            envelope = collectorPlan.eligibleEnvelope,
                            revision = collectorPlan.eligibleRevision,
                            projectionBase = collectorPlan.eligibleProjectionBase,
                            originOverride =
                                if (collectorPlan.eligibleEnvelope === memoryEnvelope) {
                                    Origin.MEMORY
                                } else {
                                    null
                                },
                            authority = DataDeliveryAuthority.CollectorBaseline,
                        )

                    collectorPlan.currentIsForeignOwner -> emitLoadingLocked()

                    freshness == Freshness.LocalOnly && collectorPlan.eligibleEnvelope == null -> {
                        if (startupReaderFailure == null) {
                            if (snapshot.envelope == null) {
                                deliverAbsenceLocked(snapshot.revision) {
                                    emitLocalOnlyMissingLocked()
                                }
                            } else {
                                emitLocalOnlyMissingLocked()
                            }
                        }
                    }

                    collectorPlan.eligibleEnvelope != null && plan.servesResident ->
                        deliverDataLocked(
                            envelope = collectorPlan.eligibleEnvelope,
                            revision = collectorPlan.eligibleRevision,
                            projectionBase = collectorPlan.eligibleProjectionBase,
                            originOverride = if (memoryOverride) Origin.MEMORY else null,
                            authority =
                                if (
                                    memoryOverride ||
                                    collectorPlan.eligibleEnvelope.directRevalidationOwner != null
                                ) {
                                    DataDeliveryAuthority.CollectorBaseline
                                } else {
                                    DataDeliveryAuthority.Generic
                                },
                        )

                    else -> {
                        if (snapshot.envelope == null && startupReaderFailure == null) {
                            deliverAbsenceLocked(snapshot.revision) { emitLoadingLocked() }
                        } else {
                            emitLoadingLocked()
                        }
                    }
                }
                startupReaderFailure?.let { emitErrorLocked(it, fromReader = true) }
                if (
                    !replacementClassificationCapped &&
                    !replacementCommittingTailRetained &&
                    awaitingCommitted == null &&
                    effectiveTicket?.disposition?.value !is FetchDisposition.Revalidated &&
                    effectiveTicket?.disposition?.value !is FetchDisposition.Committing &&
                    effectiveTicket?.disposition?.value !is FetchDisposition.Committed
                ) {
                    flushPendingFailureHandoffsLocked()
                }
                InitialDelivery(snapshot, plan, effectiveTicket)
            }

        suspend fun deliverRevalidated(
            outcome: FetchOutcome.Revalidated,
        ): RevalidatedDelivery =
            mutex.withLock {
                deliverRevalidatedLocked(outcome, watchReplacement = false)
            }

        /** Rechecks policy after a 304 because epochs and wall-clock age may advance meanwhile. */
        private suspend fun deliverRevalidatedLocked(
            settledOutcome: FetchOutcome.Revalidated,
            watchReplacement: Boolean,
        ): RevalidatedDelivery {
            var snapshot = snapshotToJudge(settledOutcome)
            val outcome =
                latestConfirmation(settledOutcome, snapshot) ?: return RevalidatedDelivery.Obsolete
            var plan =
                planFor(
                    freshness = freshness,
                    snapshot = snapshot,
                )
            var demandSatisfied = revalidatedSatisfiesDemand(snapshot, plan)

            var replacement: FetchTicket? = null
            if (!demandSatisfied) {
                replacement =
                    ensureFetchForCollector(
                        CollectorFetchPlan(
                            eligibleEnvelope = snapshot.envelope,
                            eligibleRevision = snapshot.revision,
                            plan = plan,
                            currentIsForeignOwner = false,
                        ),
                    )
                if (replacement != null) {
                    if (watchReplacement) {
                        watchTicketLocked(replacement)
                    } else {
                        watchedTicket = replacement
                        servedStaleForWatchedTicket = publicServedStale
                        lastRevalidationRequestedRevision = replacement.requestRevision
                    }
                }
                snapshot = residenceSnapshot()
                if (snapshot.envelope !== outcome.envelope) {
                    return replacement?.let {
                        RevalidatedDelivery.Replacement(
                            ticket = it,
                            publicDeliveryCompleted = false,
                        )
                    }
                        ?: RevalidatedDelivery.Obsolete
                }
                plan =
                    planFor(
                        freshness = freshness,
                        snapshot = snapshot,
                    )
                demandSatisfied = revalidatedSatisfiesDemand(snapshot, plan)
            }

            if (
                replacement != null &&
                replacement.disposition.value !is FetchDisposition.InFlight
            ) {
                return RevalidatedDelivery.Replacement(
                    ticket = replacement,
                    publicDeliveryCompleted = false,
                )
            }

            serverDeletionObserved = false
            val envelope = checkNotNull(snapshot.envelope)
            when {
                demandSatisfied ->
                    if (
                        !emitRevalidatedLocked(
                            outcome = outcome,
                            envelope = envelope,
                            projectionBase =
                                snapshot.projectionBase?.takeIf { captured ->
                                    captured.envelope === outcome.envelope &&
                                        captured.revision == outcome.residenceRevision
                                },
                        )
                    ) {
                        return RevalidatedDelivery.Obsolete
                    }

                plan.servesResident ->
                    deliverDataLocked(
                        envelope,
                        revision = outcome.residenceRevision,
                        projectionBase =
                            snapshot.projectionBase?.takeIf { captured ->
                                captured.envelope === outcome.envelope &&
                                    captured.revision == outcome.residenceRevision
                            },
                        authority = DataDeliveryAuthority.OwnerOutcome,
                    )
                else -> emitLoadingLocked()
            }
            return replacement?.let {
                RevalidatedDelivery.Replacement(
                    ticket = it,
                    publicDeliveryCompleted = true,
                )
            }
                ?: RevalidatedDelivery.Delivered
        }

        /** Publishes the exact owner's 304 as a lifecycle signal and adopts its fresh envelope. */
        private suspend fun emitRevalidatedLocked(
            outcome: FetchOutcome.Revalidated,
            envelope: ValueEnvelope<V>,
            projectionBase: ProjectionBase<V>?,
        ): Boolean {
            if (overlay == null) {
                // The 304 can confirm a value that this stream has not sent: a value that its policy
                // withheld until now, or a saved value whose row it skipped or has not received yet.
                // A stream that shows stale values also repeats a value that it no longer shows.
                if (
                    lastSentValue != envelope.value ||
                    (!publicHasValue && staleServingTolerated(freshness))
                ) {
                    deliverConfirmedDataLocked(
                        envelope = envelope,
                        revision = outcome.residenceRevision,
                        authority = DataDeliveryAuthority.OwnerOutcome,
                    )
                }
                sendWithoutValueLocked(StoreResult.Revalidated(outcome.age), envelope)
                telemetry?.onServe(key, envelope.origin)
                lastDataFingerprint = DataFingerprint(envelope)
                lastConfirmedRevision = outcome.residenceRevision
                publicHasValue = true
                loadingVisible = false
                localOnlyMissingEmitted = false
                absenceAnswer = null
                publicServedStale = false
                servedStaleForWatchedTicket = false
                demandSatisfiedAt(outcome.residenceRevision)
                return true
            }

            beforeProjectionAuthorizationTestGate()
            val authorizationBase =
                projectionBase?.also { captured ->
                    check(
                        captured.envelope === envelope &&
                            captured.revision == outcome.residenceRevision,
                    ) {
                        "A captured projection base must name the revalidated residence."
                    }
                } ?: ProjectionBase(envelope, outcome.residenceRevision)
            val authorization =
                projectionAuthorization(
                    base = authorizationBase,
                    originOverride = null,
                    authority = DataDeliveryAuthority.OwnerOutcome,
                )
            val previousAuthorization = projectionAuthorization
            projectionAuthorization = authorization
            val readiness = awaitProjectionReadiness(authorization)
            if (readiness is ProjectionReadiness.Obsolete) {
                revokeObsoleteProjectionAuthorization(authorization, previousAuthorization)
                return false
            }
            val projection = (readiness as ProjectionReadiness.Ready).projection
            val revalidatedOrigin =
                when (projection) {
                    is Projection.Value -> {
                        val previousValue =
                            lastDataFingerprint?.let { fingerprint ->
                                if (fingerprint.isOverlaid) {
                                    fingerprint.overlaidValue
                                } else {
                                    fingerprint.envelope?.value
                                }
                            }
                        if (!publicHasValue || previousValue != envelope.value) {
                            deliverConfirmedDataLocked(
                                envelope = envelope,
                                revision = outcome.residenceRevision,
                                authority = DataDeliveryAuthority.OwnerOutcome,
                            )
                        } else {
                            lastDataFingerprint = DataFingerprint(envelope)
                            lastConfirmedRevision = outcome.residenceRevision
                            publicHasValue = true
                            loadingVisible = false
                            localOnlyMissingEmitted = false
                            absenceAnswer = null
                            publicServedStale = false
                            servedStaleForWatchedTicket = false
                        }
                        envelope.origin
                    }

                    is Projection.Overlaid -> {
                        renderOverlaidLocked(authorization, projection.value)
                        Origin.OVERLAY
                    }

                    Projection.Absent -> {
                        emitLoadingLocked(preserveProjectionAuthorization = true)
                        null
                    }
                }
            revalidatedOrigin?.let { telemetry?.onServe(key, it) }
            demandSatisfiedAt(outcome.residenceRevision)
            sendWithoutValueLocked(StoreResult.Revalidated(outcome.age), envelope)
            return true
        }

        private fun revalidatedSatisfiesDemand(
            snapshot: ResidenceSnapshot<V>,
            plan: FetchPlan,
        ): Boolean = this@KeyEngine.revalidatedSatisfiesDemand(freshness, snapshot, plan)

        private fun ReaderRecord.Row<V>.snapshot(
            resolution: ReaderResolution<V>,
        ): ResidenceSnapshot<V> =
            ResidenceSnapshot(
                state = resolution.state,
                envelope = envelope,
                confirmedWriterEnvelope = resolution.confirmedWriterEnvelope,
                revision = residenceRevision,
                status = resolution.status,
                nowEpochMillis = resolution.nowEpochMillis,
                projectionBase = resolution.projectionBase,
            )

        /** Keeps an equal late reader replay inside the demand already settled by a failure. */
        private fun failedDemandStillCovers(snapshot: ResidenceSnapshot<V>): Boolean {
            val failedTicket = terminalFailedDemand ?: return false
            if (residenceAdvancedFrom(failedTicket, snapshot)) {
                terminalFailedDemand = null
                return false
            }
            lastRevalidationRequestedRevision = snapshot.revision
            return true
        }

        suspend fun clearInitialTicket(ticket: FetchTicket) {
            mutex.withLock {
                if (watchedTicket === ticket) watchedTicket = null
                if (awaitingCommitted?.ticket === ticket) awaitingCommitted = null
                if (handledCommittedTicket === ticket) handledCommittedTicket = null
            }
        }

        suspend fun retainCommittedTicket(
            ticket: FetchTicket,
            outcome: FetchOutcome.Committed,
        ) {
            mutex.withLock { retainCommittedTicketLocked(ticket, outcome) }
        }

        suspend fun deliverTerminalOutcome(outcome: FetchOutcome) {
            mutex.withLock {
                surfaceTerminalOutcomeLocked(
                    outcome,
                    servedStaleForTicket = false,
                    endsStream = true,
                )
                streamEnded = true
            }
        }

        /**
         * Authorizes the overlay to project over the absence that a clear left. Without this, the
         * stream ignores overlay changes until its next fetch settles: its authorization names the
         * residence from before the clear, or it has none because it started over a withheld value.
         * Does nothing while a value is present or after a failed reader start.
         */
        suspend fun projectClearedResidence() {
            if (overlay == null) return
            mutex.withLock {
                while (true) {
                    val snapshot = residenceSnapshot()
                    if (snapshot.envelope != null || suppressMissingUntilReaderRecovery) return
                    val decision = deliverAbsenceLocked(snapshot.revision) { emitLoadingLocked() }
                    if (decision != DataDeliveryDecision.ObsoleteProjection) return
                }
            }
        }

        /** Starts the configured projection observer once, including before a MustBeFresh wait. */
        fun startProjectionObserver() {
            val snapshots = projectionSnapshot ?: return
            if (projectionObserverStarted) return
            projectionObserverStarted = true
            producer.launch {
                snapshots.collect { snapshot ->
                    if (
                        snapshot is ProjectionSnapshot.Ready ||
                        snapshot is ProjectionSnapshot.Terminal
                    ) {
                        beforeProjectionDeliveryLockTestGate()
                        mutex.withLock {
                            beforeProjectionDeliveryTestGate()
                            deliverProjectionSnapshotLocked(snapshot)
                            reportFetchEndLocked()
                            afterProjectionDeliveryTestGate()
                        }
                    }
                }
            }
        }

        fun start(
            planningEpoch: Long,
            initialTicket: FetchTicket?,
            initialPlan: FetchPlan,
        ) {
            if (initialTicket != null) {
                watchedTicket = initialTicket
                requestedEpoch = maxOf(requestedEpoch, initialTicket.staleEpochAtLaunch)
                if (initialPlan !is FetchPlan.Skip) {
                    lastRevalidationRequestedRevision = initialTicket.requestRevision
                }
                observeCommittedDisposition(initialTicket)
            }

            producer.launch {
                readerRecords.collect { record -> deliverRecord(record) }
            }
            startProjectionObserver()
            ageLimit?.let { limit -> producer.launch { refetchExpiredValues(limit) } }
            if (ageLimit == null && freshness != Freshness.LocalOnly) {
                producer.launch { reportLaterConfirmations() }
            }
            producer.launch {
                initialTicket?.let { ticket ->
                    val outcome = awaitTicketOutcome(ticket)
                    beforeTicketOutcomeDeliveryTestGate()
                    mutex.withLock {
                        deliverWatchedOutcomeLocked(ticket, outcome)
                        reportFetchEndLocked()
                    }
                }
                state.staleEpochsAfter(planningEpoch).collect { epoch ->
                    mutex.withLock {
                        // The last fetch has ended. If it began after the invalidation, it answered it.
                        if (watchedTicket == null && epoch <= requestedEpoch) return@withLock
                        serverDeletionObserved = false
                        requestAndDeliverLocked(
                            forceRequest = true,
                            suppressResidentIfVisible = true,
                        )
                    }
                }
            }
        }

        /**
         * After a failed fetch, reports that another caller's later fetch has confirmed the value.
         * The source reports no row for a "not modified" answer, so without this the error would
         * stay the last result. A `MaxAge` stream does this in [refetchExpiredValues].
         */
        private suspend fun reportLaterConfirmations() {
            failedFetch.collectLatest { failed ->
                if (failed != null) residence.collectLatest { reportConfirmation(it, failed) }
            }
        }

        private suspend fun reportConfirmation(envelope: ValueEnvelope<V>?, failed: FetchTicket) {
            val confirmed = envelope?.directRevalidationOwner ?: return
            if (!envelope.isSavedAfter(failed.lastSaveAtLaunch)) return
            confirmed.outcome.join()
            if (confirmed.outcome.isCancelled) return
            if (confirmed.outcome.await() !is FetchOutcome.Revalidated) return
            mutex.withLock {
                if (failedFetch.value !== failed || residence.value !== envelope) return@withLock
                if (publicHasValue && lastDataFingerprint?.envelope === envelope) return@withLock
                // The error can have replaced the value, so the collector needs it again.
                if (!publicHasValue) lastSentValue = null
                watchEndedFetchLocked(envelope)
            }
        }

        /**
         * Fetches again when the value of a `MaxAge` stream gets too old. If the value is still the
         * same after the fetch, because it failed, tries again after [StreamAgeLimit.retryMillis].
         * A value without freshness metadata counts as too old, because its age is unknown.
         */
        private suspend fun refetchExpiredValues(limit: StreamAgeLimit) {
            var sawValue = false
            var seen: StoreMeta? = null
            var requested = false
            while (true) {
                val meta = checkNotNull(residence.first { it != null }).meta
                val expiresAt = meta?.let { limit.expiresAt(it) } ?: Long.MIN_VALUE
                val isNew = !sawValue || meta !== seen
                if (isNew) {
                    sawValue = true
                    seen = meta
                    // The plan that found a value too old has usually requested its replacement. If
                    // not, the next request follows after one retry wait.
                    requested = wallClock.nowEpochMillis() >= expiresAt ||
                        !mutex.withLock { showsValueLocked() || showConfirmedValueLocked() }
                    if (requested) mutex.withLock { watchedTicket }?.outcome?.join()
                }
                val waitMillis =
                    when {
                        requested -> limit.retryMillis.takeIf { it != Long.MAX_VALUE }
                        expiresAt == Long.MAX_VALUE -> null
                        isNew -> maxOf(millisUntil(expiresAt), limit.minFirstWaitMillis)
                        else -> maxOf(millisUntil(expiresAt), CLOCK_CHECK_MILLIS)
                    }
                if (isReplacedWithin(meta, waitMillis)) continue
                // The wall clock can be behind the delay, for example after it was set back.
                if (!requested && wallClock.nowEpochMillis() < expiresAt) continue
                requested = true
                mutex
                    .withLock {
                        requestReplacementLocked(meta)
                        watchedTicket
                    }?.outcome
                    ?.join()
            }
        }

        /** Returns whether this stream shows a value or will show the outcome of a fetch. */
        private fun showsValueLocked(): Boolean =
            publicHasValue || projectionAuthorization != null ||
                watchedTicket != null || awaitingCommitted != null

        /**
         * Shows the current value of the key if this `MaxAge` stream accepts its age. The stream
         * needs this for a confirmation that another caller received, because that produces no
         * reader row. Returns `false` if the stream needs a fetch of its own.
         */
        private suspend fun showConfirmedValueLocked(): Boolean {
            if (ageLimit == null) return false
            repeat(MAX_PROJECTION_ATTEMPTS) {
                val snapshot = residenceSnapshot()
                val envelope = snapshot.envelope
                if (envelope?.meta == null) return false
                val owner = envelope.directRevalidationOwner
                if (owner?.disposition?.value is FetchDisposition.Failed) return false
                if (planFor(freshness, snapshot) !is FetchPlan.Skip) return false
                if (showsValueLocked()) return true
                val decision =
                    deliverDataLocked(
                        envelope = envelope,
                        revision = snapshot.revision,
                        projectionBase = snapshot.projectionBase,
                        authority = DataDeliveryAuthority.CollectorBaseline,
                    )
                if (decision != DataDeliveryDecision.ObsoleteProjection) return true
            }
            return false
        }

        /** Shows the value of the write that overtook [ticket], or fetches again. */
        private suspend fun deliverOvertakenLocked(ticket: FetchTicket) {
            if (!showSatisfyingValueLocked(ticket)) {
                requestAndDeliverLocked(forceRequest = true, dropped = ticket)
            }
        }

        /**
         * Shows the saved value if it satisfies this stream without another fetch after the answer
         * of [dropped] was dropped. Returns `false` if the stream needs one.
         *
         * If the last value reported a fetch in flight and none runs any more, sends the value
         * again, because the dropped answer of the fetch sends no result.
         */
        private suspend fun showSatisfyingValueLocked(dropped: FetchTicket): Boolean {
            repeat(MAX_PROJECTION_ATTEMPTS) {
                val snapshot = residenceSnapshot()
                val collectorPlan = collectorPlanFor(snapshot)
                val envelope = collectorPlan.eligibleEnvelope ?: return false
                if (!satisfiesWithoutFetch(envelope, snapshot, collectorPlan.plan, dropped)) return false
                demandSatisfiedAt(snapshot.revision)
                val visible = lastDataFingerprint
                // Without a fingerprint, rendering an unchanged value emits it again.
                if (lastRefreshingResult != null && snapshot.state.fetch !is FetchSlot.InFlight) {
                    lastDataFingerprint = null
                }
                val decision =
                    deliverDataLocked(
                        envelope = envelope,
                        revision = collectorPlan.eligibleRevision,
                        projectionBase = collectorPlan.eligibleProjectionBase,
                        authority =
                            if (envelope.directRevalidationOwner != null) {
                                DataDeliveryAuthority.CollectorBaseline
                            } else {
                                DataDeliveryAuthority.Generic
                            },
                    )
                if (decision != DataDeliveryDecision.ObsoleteProjection) return true
                lastDataFingerprint = visible
            }
            return false
        }

        /**
         * Returns whether this stream needs no other fetch for [envelope] after the answer of
         * [dropped] was dropped. No plan skips the fetch for [Freshness.MustBeFresh], so that policy
         * accepts a later confirmed write that is fresh under the default policy.
         */
        private fun satisfiesWithoutFetch(
            envelope: ValueEnvelope<V>?,
            snapshot: ResidenceSnapshot<V>,
            plan: FetchPlan,
            dropped: FetchTicket,
        ): Boolean =
            plan is FetchPlan.Skip ||
                (
                    freshness == Freshness.MustBeFresh &&
                        envelope?.isSavedAfter(dropped.lastSaveAtLaunch) == true &&
                        planFor(Freshness.CachedOrFetch, snapshot, envelope) is FetchPlan.Skip &&
                        envelopeSatisfiesDemand(
                            envelope,
                            snapshot.state,
                            plan,
                            snapshot.confirmedWriterEnvelope,
                        )
                )

        /**
         * Returns the fetch in flight that can still replace [envelope]. The answer of an overtaken
         * fetch is dropped, so that fetch counts only if this stream waits for it and then needs
         * another one.
         */
        private suspend fun fetchReplacing(envelope: ValueEnvelope<V>?): FetchTicket? {
            val slot = state.value.fetch as? FetchSlot.InFlight ?: return null
            if (!slot.overtaken) return slot.ticket
            if (watchedTicket !== slot.ticket) return null
            val snapshot = residenceSnapshot()
            val plan = planFor(freshness, snapshot, envelope)
            return slot.ticket.takeUnless {
                satisfiesWithoutFetch(envelope, snapshot, plan, dropped = it)
            }
        }

        private suspend fun requestReplacementLocked(expired: StoreMeta?) {
            val snapshot = residenceSnapshot()
            val envelope = snapshot.envelope ?: return
            if (envelope.meta !== expired) return
            if (collectorPlanFor(snapshot).plan is FetchPlan.Skip) return
            requestAndDeliverLocked(forceRequest = true, suppressResidentIfVisible = true)
        }

        /**
         * Waits on the store's dispatcher, so that the collector's dispatcher runs no timer. Waits
         * without a limit if [timeoutMillis] is `null`.
         */
        private suspend fun isReplacedWithin(
            meta: StoreMeta?,
            timeoutMillis: Long?,
        ): Boolean =
            withContext(engineScope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext) {
                if (timeoutMillis == null) {
                    residence.first { it == null || it.meta !== meta }
                    true
                } else {
                    withTimeoutOrNull(timeoutMillis) {
                        residence.first { it == null || it.meta !== meta }
                        true
                    } ?: false
                }
            }

        private fun millisUntil(epochMillis: Long): Long {
            val now = wallClock.nowEpochMillis()
            val millis = epochMillis - now
            return if (epochMillis > now && millis < 0L) Long.MAX_VALUE else millis
        }

        /**
         * Ignores the change that [ticket] made itself for a `MaxAge` stream. A 304 confirms the
         * value before its bookkeeping, so a fetch whose bookkeeping failed would otherwise look
         * like news and start the next fetch at once.
         *
         * Also ignores a row that the source reported while it saved a fetched value or a fetched
         * deletion, or after that failed. The source can have saved another row than the fetched one.
         * If every save fails that way, the stream would otherwise fetch without end.
         */
        private fun residenceAdvancedFrom(
            ticket: FetchTicket,
            snapshot: ResidenceSnapshot<V>,
        ): Boolean {
            val confirmedByTicket =
                freshness is Freshness.MaxAge &&
                    snapshot.envelope?.directRevalidationOwner === ticket &&
                    snapshot.state.staleEpoch <= ticket.staleEpochAtLaunch
            val canBeRowOfFailedFetch =
                snapshot.envelope?.canBeRowOfFailedFetch == true &&
                    snapshot.state.staleEpoch <= ticket.staleEpochAtLaunch
            return !confirmedByTicket &&
                !canBeRowOfFailedFetch &&
                this@KeyEngine.residenceAdvancedFrom(ticket, snapshot)
        }

        private suspend fun deliverRecord(record: ReaderRecord<V>) {
            beforeReaderDeliveryLockTestGate(record)
            mutex.withLock {
                beforeReaderDeliveryTestGate()
                if (record !is ReaderRecord.Failure) {
                    latestReaderRecord = record
                    repeatResultAfterReaderError = readerErrorVisible
                }
                val loadingWasVisible = loadingVisible
                deliverReaderRecordLocked(record)
                if (lastResultIsLoading && !loadingWasVisible) repeatFailureLocked()
                reportFetchEndLocked()
            }
        }

        /**
         * Emits the error of the last fetch again after a late row or absence led to `Loading`, if that
         * failure still answers the request of this stream. This stream starts no other fetch then.
         */
        private suspend fun repeatFailureLocked() {
            val failed = terminalFailedDemand ?: return
            if (watchedTicket != null || awaitingCommitted != null) return
            val outcome = awaitTicketOutcome(failed) as? FetchOutcome.Failed ?: return
            surfaceTerminalOutcomeLocked(outcome, servedStaleForTicket = false)
        }

        /** Resolves and delivers one pipeline notification without leaving the delivery mutex. */
        private suspend fun deliverReaderRecordLocked(record: ReaderRecord<V>) {
            val resolution = resolveCurrentRecord(record) ?: return
            when (val resolved = resolution.record) {
                is ReaderRecord.Failure -> emitErrorLocked(resolved.exception, fromReader = true)
                is ReaderRecord.Row ->
                    deliverRowLocked(
                        notification = record,
                        initialResolution = resolution,
                    )

                is ReaderRecord.Absent ->
                    deliverAbsentLocked(record as ReaderRecord.Absent)
            }
        }

        /** Plans a current row, reserving work before delivery and rechecking after suspension. */
        private suspend fun deliverRowLocked(
            notification: ReaderRecord<V>,
            initialResolution: ReaderResolution<V>,
        ) {
            installCompletedCommittedWaitIfNeededLocked()
            var resolution = initialResolution
            var row = resolution.record as ReaderRecord.Row<V>
            suppressMissingUntilReaderRecovery = false
            serverDeletionObserved = false

            val committedWait = awaitingCommitted
            if (committedWait != null && !isCausallyCurrent(notification, committedWait)) return
            val authorizedByCommittedWait = committedWait != null
            if (committedWait != null) clearCommittedWaitLocked(committedWait)

            val observedTicket = watchedTicket
            val observedOutcome =
                observedTicket
                    ?.takeIf { it.outcome.isCompleted }
                    ?.let { awaitTicketOutcome(it) }
            if (
                observedTicket != null &&
                row.envelope.directRevalidationOwner === observedTicket &&
                (notification as? ReaderRecord.Row<V>)?.envelope?.value == row.envelope.value
            ) {
                // A replay mapped before this collector's 304 must not replace its exact fresh
                // owner while the ordered watcher is still responsible for direct delivery.
                return
            }
            var collectorPlan =
                collectorPlanFor(
                    snapshot = row.snapshot(resolution),
                    eligibleBaseline = readerEligibleBaseline(notification, row.envelope),
                )
            var rowPlan = collectorPlan.plan
            var demandSatisfied =
                envelopeSatisfiesDemand(
                    collectorPlan.eligibleEnvelope,
                    resolution.state,
                    rowPlan,
                    resolution.confirmedWriterEnvelope,
                )
            if (demandSatisfied) {
                demandSatisfiedAt(row.residenceRevision)
            } else {
                failedDemandStillCovers(row.snapshot(resolution))
            }

            val settledTicket = observedTicket
            val completedSettledOutcome =
                observedOutcome?.takeIf { outcome ->
                    settledTicket?.let { ticket ->
                        if (outcome is FetchOutcome.Failed) {
                            residenceAdvancedFrom(
                                ticket,
                                row.snapshot(resolution),
                            )
                        } else {
                            ticket.requestRevision != row.residenceRevision
                        }
                    } == true
                }
            if (completedSettledOutcome is FetchOutcome.Deleted) {
                if (watchedTicket === settledTicket) watchedTicket = null
                handleOutcomeLocked(
                    checkNotNull(settledTicket),
                    completedSettledOutcome,
                    servedStaleForWatchedTicket,
                )
                serverDeletionObserved = false
            }

            val pendingTicket = watchedTicket
            val pendingSlot = resolution.state.fetch as? FetchSlot.InFlight
            val durableWriterRowReady =
                demandSatisfied &&
                    (
                        authorizedByCommittedWait ||
                            pendingTicket?.let {
                                isOwnDurablyCommittedRow(notification, it)
                            } == true
                    )
            if (
                pendingTicket != null &&
                pendingTicket === settledTicket &&
                observedOutcome == null &&
                pendingSlot?.ticket !== pendingTicket &&
                !durableWriterRowReady
            ) {
                // Slot settlement can precede ordered persistence/bookkeeping tails. Retain every
                // other row until the exact outcome can install its causal or replacement handoff.
                return
            }

            if (
                rowPlan !is FetchPlan.Skip &&
                !demandSatisfied &&
                settledTicket != null &&
                completedSettledOutcome != null &&
                completedSettledOutcome !is FetchOutcome.Deleted &&
                (
                    completedSettledOutcome !is FetchOutcome.Failed ||
                        needsFetchAfterFailureLocked(row.snapshot(resolution), rowPlan)
                )
            ) {
                val outcome = completedSettledOutcome
                if (outcome !is FetchOutcome.Committed) {
                    val oldServedStale = servedStaleForWatchedTicket
                    if (outcome is FetchOutcome.Failed) {
                        enqueueFailureHandoff(
                            SettledTicketHandoff(
                                ticket = settledTicket,
                                outcome = outcome,
                                servedStale = oldServedStale,
                            ),
                        )
                    }
                    val replacement = ensureFetchForCollector(collectorPlan)
                    if (replacement != null) {
                        watchTicketLocked(replacement)
                        if (outcome == FetchOutcome.Overtaken) {
                            replaceDroppedFetchLocked(settledTicket, replacement)
                        }
                    } else if (watchedTicket === settledTicket) {
                        watchedTicket = null
                    }

                    // The replacement reservation can suspend. Only the exact row that caused
                    // the handoff may now be served as refreshing.
                    val current = resolveCurrentRecord(notification)
                    val currentRow = current?.record as? ReaderRecord.Row<V>
                    if (current == null || currentRow == null || !isSameResolvedRow(row, currentRow)) {
                        deliverConfirmedRowLocked(notification, current)
                        return
                    }
                    resolution = current
                    row = currentRow
                    collectorPlan =
                        collectorPlanFor(
                            snapshot = row.snapshot(resolution),
                            eligibleBaseline = readerEligibleBaseline(notification, row.envelope),
                        )
                    rowPlan = collectorPlan.plan
                    demandSatisfied =
                        envelopeSatisfiesDemand(
                            collectorPlan.eligibleEnvelope,
                            resolution.state,
                            rowPlan,
                            resolution.confirmedWriterEnvelope,
                        )
                    if (demandSatisfied) {
                        demandSatisfiedAt(row.residenceRevision)
                    } else {
                        failedDemandStillCovers(row.snapshot(resolution))
                    }
                }
            }

            if (
                rowPlan !is FetchPlan.Skip &&
                !demandSatisfied &&
                watchedTicket == null &&
                !requestCovers(
                    revision = row.residenceRevision,
                    meta = collectorPlan.eligibleEnvelope?.meta,
                    nowEpochMillis = resolution.nowEpochMillis,
                )
            ) {
                ensureFetchForCollector(collectorPlan)?.let(::watchTicketLocked)

                // ensureFetch can suspend while another observation wins. The original row is
                // only deliverable if generation, residence revision, and content all survived.
                val current = resolveCurrentRecord(notification) ?: return
                val currentRow = current.record as? ReaderRecord.Row<V> ?: return
                if (!isSameResolvedRow(row, currentRow)) {
                    deliverConfirmedRowLocked(notification, current)
                    return
                }
                resolution = current
                row = currentRow
                collectorPlan =
                    collectorPlanFor(
                        snapshot = row.snapshot(resolution),
                        eligibleBaseline = readerEligibleBaseline(notification, row.envelope),
                    )
                rowPlan = collectorPlan.plan
                demandSatisfied =
                    envelopeSatisfiesDemand(
                        collectorPlan.eligibleEnvelope,
                        resolution.state,
                        rowPlan,
                        resolution.confirmedWriterEnvelope,
                    )
                if (demandSatisfied) {
                    demandSatisfiedAt(row.residenceRevision)
                } else {
                    failedDemandStillCovers(row.snapshot(resolution))
                }
            }

            val eligibleEnvelope = collectorPlan.eligibleEnvelope
            when {
                demandSatisfied && eligibleEnvelope != null ->
                    deliverDataLocked(
                        eligibleEnvelope,
                        revision = collectorPlan.eligibleRevision,
                        projectionBase = collectorPlan.eligibleProjectionBase,
                        authority =
                            if (eligibleEnvelope.directRevalidationOwner != null) {
                                DataDeliveryAuthority.CollectorBaseline
                            } else {
                                DataDeliveryAuthority.Generic
                            },
                    )

                rowPlan.servesResident && eligibleEnvelope != null ->
                    deliverDataLocked(
                        eligibleEnvelope,
                        revision = collectorPlan.eligibleRevision,
                        projectionBase = collectorPlan.eligibleProjectionBase,
                        authority =
                            if (eligibleEnvelope.directRevalidationOwner != null) {
                                DataDeliveryAuthority.CollectorBaseline
                            } else {
                                DataDeliveryAuthority.Generic
                            },
                    )
                else -> emitLoadingLocked()
            }
            flushPendingFailureHandoffsLocked()
        }

        /**
         * Delivers [notification] with its current metadata after another caller's "not modified"
         * answer replaced that. The source reports no row for such an answer, so without this a
         * stream that needs no fetch of its own would never show the value.
         */
        private suspend fun deliverConfirmedRowLocked(
            notification: ReaderRecord<V>,
            current: ReaderResolution<V>?,
        ) {
            val row = notification as? ReaderRecord.Row<V> ?: return
            val confirmed = current?.record as? ReaderRecord.Row<V> ?: return
            if (watchedTicket != null || confirmed.envelope.directRevalidationOwner == null) return
            if (lastDataFingerprint?.envelope?.value == confirmed.envelope.value) {
                replaceStaleValueLocked(confirmed.envelope)
                return
            }
            deliverRowLocked(
                notification =
                    ReaderRecord.Row(
                        envelope = confirmed.envelope,
                        readerGen = row.readerGen,
                        residenceRevision = confirmed.residenceRevision,
                        successfulWriteSequenceAtObservation =
                            row.successfulWriteSequenceAtObservation,
                        consumedAttribution = row.consumedAttribution,
                        activeWriteAttributionAtObservation =
                            row.activeWriteAttributionAtObservation,
                        rawObservationSequence = row.rawObservationSequence,
                    ),
                initialResolution = current,
            )
        }

        /** Defers an absence already owned by an in-flight commit or authoritative delete outcome. */
        private suspend fun deliverAbsentLocked(notification: ReaderRecord.Absent) {
            val pendingTicket = watchedTicket
            // The authoritative Deleted outcome owns exact-absence projection and its terminal
            // Missing error. A restarted reader can observe the committed null first; letting that
            // record replan here would insert Loading between the optimistic projection and error.
            if (pendingTicket?.disposition?.value == FetchDisposition.Deleted) return
            if (pendingTicket != null && !pendingTicket.outcome.isCompleted) {
                val committing =
                    pendingTicket.disposition.value as? FetchDisposition.Committing
                if (
                    committing != null &&
                    notification.consumedAttribution !== committing.attribution &&
                    notification.activeWriteAttributionAtObservation !== committing.attribution
                ) {
                    return
                }
            }
            installCompletedCommittedWaitIfNeededLocked()
            val committedWait = awaitingCommitted
            if (committedWait != null && !isCausallyCurrent(notification, committedWait)) return
            if (committedWait != null) clearCommittedWaitLocked(committedWait)
            suppressMissingUntilReaderRecovery = false
            // The replan below decides again whether this absence skips the fetch.
            if (absenceAnswer == AbsenceAnswer.FetchSkipped) absenceAnswer = null
            if (publicHasValue || freshness != Freshness.LocalOnly) {
                deliverAbsenceLocked(notification.residenceRevision) { emitLoadingLocked() }
            }
            if (pendingFailureHandoffs.isNotEmpty()) {
                flushPendingFailureHandoffsLocked()
            }
            failedDemandStillCovers(residenceSnapshot())
            requestAndDeliverLocked(forceRequest = false)
            flushPendingFailureHandoffsLocked()
        }

        private fun enqueueFailureHandoff(handoff: SettledTicketHandoff) {
            if (pendingFailureHandoffs.none { it.ticket === handoff.ticket }) {
                pendingFailureHandoffs.addLast(handoff)
            }
        }

        private suspend fun flushPendingFailureHandoffsLocked() {
            while (pendingFailureHandoffs.isNotEmpty()) {
                val handoff = pendingFailureHandoffs.removeFirst()
                surfaceTerminalOutcomeLocked(handoff.outcome, handoff.servedStale)
                failedFetch.value = handoff.ticket
            }
        }

        private suspend fun deliverCurrentPlanStateLocked() {
            while (true) {
                val snapshot = residenceSnapshot()
                val collectorPlan = collectorPlanFor(snapshot)
                val eligibleEnvelope = collectorPlan.eligibleEnvelope
                val decision =
                    if (eligibleEnvelope != null && collectorPlan.plan.servesResident) {
                        deliverDataLocked(
                            eligibleEnvelope,
                            revision = collectorPlan.eligibleRevision,
                            projectionBase = collectorPlan.eligibleProjectionBase,
                            authority =
                                if (eligibleEnvelope.directRevalidationOwner != null) {
                                    DataDeliveryAuthority.CollectorBaseline
                                } else {
                                    DataDeliveryAuthority.Generic
                                },
                        )
                    } else if (snapshot.envelope == null && !suppressMissingUntilReaderRecovery) {
                        deliverAbsenceLocked(snapshot.revision) { emitLoadingLocked() }
                    } else {
                        emitLoadingLocked()
                        return
                    }
                if (decision != DataDeliveryDecision.ObsoleteProjection) return
                // The same residence gives the same decision, so try again only after it changed.
                if (residenceSnapshot().revision == snapshot.revision) return
            }
        }

        private fun envelopeSatisfiesDemand(
            envelope: ValueEnvelope<V>?,
            state: KeyState,
            plan: FetchPlan,
            confirmedWriterEnvelope: ValueEnvelope<V>?,
        ): Boolean {
            if (envelope == null) return false
            return when (freshness) {
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.MustBeFresh,
                ->
                    isEngineConfirmedEnvelope(envelope, confirmedWriterEnvelope) &&
                        envelope.meta != null &&
                        envelope.staleEpochAtCommit >= state.staleEpoch

                Freshness.LocalOnly,
                is Freshness.MaxAge,
                -> plan is FetchPlan.Skip
            }
        }

        /**
         * Returns whether this stream has to fetch again after a fetch failed. If the bookkeeper
         * failed to record the current value, another fetch would only fail again. [plan] can ask for
         * one anyway: a `MustBeFresh` plan always does, and this stream can plan from an older value
         * because it does not show a "not modified" answer that failed.
         *
         * Another caller can be saving the current value. Whether that succeeds is known when the save
         * ends, so this waits for it.
         */
        private suspend fun needsFetchAfterFailureLocked(
            snapshot: ResidenceSnapshot<V>,
            plan: FetchPlan,
        ): Boolean {
            if (plan is FetchPlan.Skip) return false
            (snapshot.envelope?.meta as? EngineStoreMeta)?.save?.endedAtEpochMillis?.first { it != null }
            return !isUnrecordedSuccess(snapshot.envelope, snapshot.state, snapshot.status)
        }

        /** Authorizes only the exact writer row after durable return, never a CAS fallback. */
        private fun isOwnDurablyCommittedRow(
            notification: ReaderRecord<V>,
            ticket: FetchTicket,
        ): Boolean {
            val row = notification as? ReaderRecord.Row<V> ?: return false
            val disposition = ticket.disposition.value as? FetchDisposition.Committed
                ?: return false
            if (row.envelope.value != disposition.attribution.value) {
                return row.envelope.isSavedBy(disposition.attribution)
            }
            return row.consumedAttribution === disposition.attribution ||
                row.activeWriteAttributionAtObservation === disposition.attribution
        }

        /** Installs a completed commit before the current reader notification is classified. */
        private suspend fun installCompletedCommittedWaitIfNeededLocked() {
            val ticket = watchedTicket ?: return
            if (handledCommittedTicket === ticket) return
            if (!ticket.outcome.isCompleted) return
            val outcome = awaitTicketOutcome(ticket)
            if (outcome !is FetchOutcome.Committed) return

            installCommittedWaitLocked(ticket, outcome)
        }

        /** True only when this raw observation belongs at or after the completed write. */
        private fun isCausallyCurrent(
            notification: ReaderRecord<V>,
            wait: CommittedReaderWait,
        ): Boolean {
            val rawSequence =
                when (notification) {
                    is ReaderRecord.Row -> notification.rawObservationSequence
                    is ReaderRecord.Absent -> notification.rawObservationSequence
                    is ReaderRecord.Failure -> return false
                }
            if (
                notification.readerGen == wait.rawReaderGen &&
                rawSequence <= wait.rawCommitCutoff
            ) {
                return wait.authoritativeRawSequence != null &&
                    rawSequence == wait.authoritativeRawSequence
            }
            return when (notification) {
                is ReaderRecord.Row -> notification.successfulWriteSequenceAtObservation >=
                    wait.successfulWriteSequenceAtOutcome

                is ReaderRecord.Absent -> notification.successfulWriteSequenceAtObservation >=
                    wait.successfulWriteSequenceAtOutcome

                is ReaderRecord.Failure -> false
            }
        }

        private suspend fun installCommittedWaitLocked(
            ticket: FetchTicket,
            outcome: FetchOutcome.Committed,
        ) {
            installCommittedWaitLocked(
                ticket = ticket,
                successfulWriteSequence = outcome.successfulWriteSequence,
                attribution = outcome.attribution,
                rawReaderGen = outcome.rawReaderGen,
                rawCommitCutoff = outcome.rawCommitCutoff,
                authoritativeRawSequence = outcome.authoritativeRawSequence,
            )
        }

        private suspend fun installCommittedWaitLocked(
            ticket: FetchTicket,
            disposition: FetchDisposition.Committed,
        ) {
            installCommittedWaitLocked(
                ticket = ticket,
                successfulWriteSequence = disposition.successfulWriteSequence,
                attribution = disposition.attribution,
                rawReaderGen = disposition.rawReaderGen,
                rawCommitCutoff = disposition.rawCommitCutoff,
                authoritativeRawSequence = disposition.authoritativeRawSequence,
            )
        }

        private fun installCommittedWaitLocked(
            ticket: FetchTicket,
            successfulWriteSequence: Long,
            attribution: AttributionTag,
            rawReaderGen: Long,
            rawCommitCutoff: Long,
            authoritativeRawSequence: Long?,
        ) {
            handledCommittedTicket = ticket
            awaitingCommitted =
                CommittedReaderWait(
                    ticket = ticket,
                    successfulWriteSequenceAtOutcome = successfulWriteSequence,
                    attribution = attribution,
                    rawReaderGen = rawReaderGen,
                    rawCommitCutoff = rawCommitCutoff,
                    authoritativeRawSequence = authoritativeRawSequence,
                )
        }

        private suspend fun retainCommittedTicketLocked(
            ticket: FetchTicket,
            outcome: FetchOutcome.Committed,
        ) {
            if (watchedTicket !== ticket) return
            installCommittedWaitLocked(ticket, outcome)
            when (val latest = latestReaderRecord) {
                is ReaderRecord.Row,
                is ReaderRecord.Absent,
                -> deliverReaderRecordLocked(latest)

                null,
                is ReaderRecord.Failure,
                -> Unit
            }
        }

        private suspend fun reprocessLatestReaderRecordLocked() {
            when (val latest = latestReaderRecord) {
                is ReaderRecord.Row,
                is ReaderRecord.Absent,
                -> deliverReaderRecordLocked(latest)

                null,
                is ReaderRecord.Failure,
                -> Unit
            }
        }

        private suspend fun clearCommittedWaitLocked(wait: CommittedReaderWait) {
            if (awaitingCommitted === wait) awaitingCommitted = null
            // A fetch can fail after its value was saved. The stream still has to report that.
            if (wait.ticket.outcome.isCompleted && awaitTicketOutcome(wait.ticket) !is FetchOutcome.Failed) {
                if (watchedTicket === wait.ticket) watchedTicket = null
                if (handledCommittedTicket === wait.ticket) handledCommittedTicket = null
            }
        }

        private suspend fun requestAndDeliverLocked(
            forceRequest: Boolean,
            suppressResidentIfVisible: Boolean = false,
            dropped: FetchTicket? = null,
        ) {
            if (awaitingCommitted != null) return
            val observedTicket = watchedTicket
            val observedOutcome =
                observedTicket
                    ?.takeIf { it.outcome.isCompleted }
                    ?.let { awaitTicketOutcome(it) }
            if (observedOutcome != null) {
                if (observedOutcome is FetchOutcome.Committed) {
                    retainCommittedTicketLocked(checkNotNull(observedTicket), observedOutcome)
                    if (awaitingCommitted != null) return
                } else {
                    return
                }
            }
            var snapshot = residenceSnapshot()
            var collectorPlan = collectorPlanFor(snapshot)
            var plan = collectorPlan.plan
            if (forceRequest) {
                terminalFailedDemand = null
            } else if (
                plan is FetchPlan.Skip ||
                envelopeSatisfiesDemand(
                    collectorPlan.eligibleEnvelope,
                    snapshot.state,
                    plan,
                    snapshot.confirmedWriterEnvelope,
                )
            ) {
                terminalFailedDemand = null
            } else {
                failedDemandStillCovers(snapshot)
            }

            if (freshness == Freshness.LocalOnly) {
                val envelope = collectorPlan.eligibleEnvelope
                if (envelope != null) {
                    deliverDataLocked(
                        envelope,
                        revision = collectorPlan.eligibleRevision,
                        projectionBase = collectorPlan.eligibleProjectionBase,
                        authority =
                            if (envelope.directRevalidationOwner != null) {
                                DataDeliveryAuthority.CollectorBaseline
                            } else {
                                DataDeliveryAuthority.Generic
                            },
                    )
                } else if (!suppressMissingUntilReaderRecovery) {
                    if (overlay != null && snapshot.envelope == null) {
                        deliverAbsenceLocked(snapshot.revision) {
                            if (publicHasValue) emitLoadingLocked()
                            emitLocalOnlyMissingLocked()
                        }
                    } else {
                        if (publicHasValue) emitLoadingLocked()
                        emitLocalOnlyMissingLocked()
                    }
                }
                return
            }

            var ticket: FetchTicket? = null
            if (
                plan !is FetchPlan.Skip &&
                watchedTicket == null &&
                !(serverDeletionObserved && snapshot.envelope == null) &&
                (
                    forceRequest ||
                        !requestCovers(
                            revision = snapshot.revision,
                            meta = collectorPlan.eligibleEnvelope?.meta,
                            nowEpochMillis = snapshot.nowEpochMillis,
                        )
                )
            ) {
                ticket = ensureFetchForCollector(collectorPlan)
                ticket?.let(::watchTicketLocked)
                if (dropped != null && ticket != null) replaceDroppedFetchLocked(dropped, ticket)
                snapshot = residenceSnapshot()
                collectorPlan = collectorPlanFor(snapshot)
                plan = collectorPlan.plan
            }

            val eligibleEnvelope = collectorPlan.eligibleEnvelope
            val currentTicket = watchedTicket
            val committed = currentTicket?.disposition?.value as? FetchDisposition.Committed
            if (
                currentTicket != null &&
                handledCommittedTicket !== currentTicket &&
                committed != null &&
                eligibleEnvelope?.isSavedBy(committed.attribution) == true
            ) {
                // A writer may commit during the replan while its observer waits on this mutex.
                // Preserve reader authorization before generic residence can publish that value.
                installCommittedWaitLocked(currentTicket, committed)
                reprocessLatestReaderRecordLocked()
                return
            }
            // The plan of MustBeFresh never skips the fetch, also if the value satisfies this stream.
            val isAnswered =
                !forceRequest && currentTicket == null &&
                    envelopeSatisfiesDemand(
                        eligibleEnvelope,
                        snapshot.state,
                        plan,
                        snapshot.confirmedWriterEnvelope,
                    )
            when {
                eligibleEnvelope != null && plan.servesResident -> {
                    val sameResidenceAlreadyVisible =
                        publicHasValue &&
                            lastDataFingerprint == DataFingerprint(eligibleEnvelope)
                    if (!suppressResidentIfVisible || !sameResidenceAlreadyVisible) {
                        deliverDataLocked(
                            eligibleEnvelope,
                            revision = collectorPlan.eligibleRevision,
                            projectionBase = collectorPlan.eligibleProjectionBase,
                            authority =
                                if (eligibleEnvelope.directRevalidationOwner != null) {
                                    DataDeliveryAuthority.CollectorBaseline
                                } else {
                                    DataDeliveryAuthority.Generic
                                },
                        )
                    } else {
                        refreshVisibleStaleOwnershipLocked()
                    }
                }

                eligibleEnvelope != null && (plan is FetchPlan.Skip || isAnswered) ->
                    deliverDataLocked(
                        eligibleEnvelope,
                        revision = collectorPlan.eligibleRevision,
                        projectionBase = collectorPlan.eligibleProjectionBase,
                        authority =
                            if (eligibleEnvelope.directRevalidationOwner != null) {
                                DataDeliveryAuthority.CollectorBaseline
                            } else {
                                DataDeliveryAuthority.Generic
                            },
                    )

                plan !is FetchPlan.Skip ->
                    if (
                        overlay != null &&
                        snapshot.envelope == null &&
                        !suppressMissingUntilReaderRecovery
                    ) {
                        // Confirmed absence can still project an optimistic create.
                        deliverAbsenceLocked(snapshot.revision) { emitLoadingLocked() }
                    } else {
                        emitLoadingLocked()
                        if (collectorPlan.currentIsForeignOwner) watchEndedFetchLocked(snapshot.envelope)
                    }

                overlay != null &&
                    snapshot.envelope == null &&
                    !suppressMissingUntilReaderRecovery -> {
                    // Confirmed absence can still project an optimistic create.
                    absenceAnswer = AbsenceAnswer.FetchSkipped
                    deliverAbsenceLocked(snapshot.revision) { emitLocalOnlyMissingLocked() }
                }

                else -> emitLocalOnlyMissingLocked()
            }

            ticket?.let(::watchTicketLocked)
            if (collectorPlan.currentIsForeignOwner) replaceStaleValueLocked(snapshot.envelope)
        }

        /**
         * Reports the outcome of another caller's fetch that confirmed the value in [envelope] and
         * ended before this stream could join it. Without this, no result follows `Loading` or a stale
         * value, because the confirmed value starts no other fetch. Ignores a cancelled fetch,
         * because waiting for one cancels the stream.
         */
        private fun watchEndedFetchLocked(envelope: ValueEnvelope<V>?) {
            val fetch = envelope?.directRevalidationOwner ?: return
            if (watchedTicket == null && !fetch.outcome.isCancelled) watchTicketLocked(fetch)
        }

        /** Reports that [confirmed] is up to date if this stream still shows it as stale. */
        private fun replaceStaleValueLocked(confirmed: ValueEnvelope<V>?) {
            if (!showsStaleValue || confirmed == null) return
            if (confirmed.staleEpochAtCommit < state.value.staleEpoch) return
            watchEndedFetchLocked(confirmed)
        }

        private fun watchTicketLocked(ticket: FetchTicket) {
            // ensureFetch may join work launched against an older residence. Associate this
            // collector with the actual ticket boundary so a newer revision can replan later.
            terminalFailedDemand = null
            lastRevalidationRequestedRevision = ticket.requestRevision
            absenceAnswer = null
            if (watchedTicket === ticket) return
            watchedTicket = ticket
            servedStaleForWatchedTicket = publicServedStale
            observeCommittedDisposition(ticket)
            producer.launch {
                val outcome = awaitTicketOutcome(ticket)
                beforeTicketOutcomeDeliveryTestGate()
                mutex.withLock {
                    deliverWatchedOutcomeLocked(ticket, outcome)
                    reportFetchEndLocked()
                }
            }
        }

        /** Wakes a retained writer row at durable return, before ordered bookkeeping completes. */
        private fun observeCommittedDisposition(ticket: FetchTicket) {
            producer.launch {
                val terminal =
                    ticket.disposition.first {
                        it !is FetchDisposition.InFlight &&
                            it !is FetchDisposition.Committing
                    }
                val committed = terminal as? FetchDisposition.Committed ?: return@launch
                mutex.withLock {
                    if (
                        watchedTicket === ticket &&
                        handledCommittedTicket !== ticket
                    ) {
                        installCommittedWaitLocked(ticket, committed)
                        reprocessLatestReaderRecordLocked()
                    }
                }
            }
        }

        private suspend fun deliverWatchedOutcomeLocked(
            ticket: FetchTicket,
            outcome: FetchOutcome,
        ) {
            if (watchedTicket !== ticket) return
            if (
                outcome is FetchOutcome.Committed &&
                handledCommittedTicket === ticket
            ) {
                if (awaitingCommitted?.ticket === ticket) return
                watchedTicket = null
                reprocessLatestReaderRecordLocked()
                if (handledCommittedTicket === ticket) handledCommittedTicket = null
                return
            }
            var servedStaleForTicket = servedStaleForWatchedTicket
            if (outcome is FetchOutcome.Failed) {
                val advancedResidence = residenceAdvancedFrom(ticket, residenceSnapshot())
                if (advancedResidence) {
                    enqueueFailureHandoff(
                        SettledTicketHandoff(
                            ticket = ticket,
                            outcome = outcome,
                            servedStale = servedStaleForTicket,
                        ),
                    )
                }
                reprocessLatestReaderRecordLocked()
                if (watchedTicket !== ticket) return
                if (advancedResidence) {
                    watchedTicket = null
                    val snapshot = residenceSnapshot()
                    val collectorPlan = collectorPlanFor(snapshot)
                    if (needsFetchAfterFailureLocked(snapshot, collectorPlan.plan)) {
                        val replacement = ensureFetchForCollector(collectorPlan)
                        replacement?.let(::watchTicketLocked)
                        if (replacement == null) {
                            deliverCurrentPlanStateLocked()
                            flushPendingFailureHandoffsLocked()
                        }
                    } else {
                        flushPendingFailureHandoffsLocked()
                    }
                    return
                }
                if (pendingFailureHandoffs.isNotEmpty()) {
                    deliverCurrentPlanStateLocked()
                    flushPendingFailureHandoffsLocked()
                    servedStaleForTicket = servedStaleForWatchedTicket
                }
            }
            if (outcome !is FetchOutcome.Committed) watchedTicket = null
            handleOutcomeLocked(ticket, outcome, servedStaleForTicket)
            if (
                outcome !is FetchOutcome.Committed &&
                outcome !is FetchOutcome.Failed
            ) {
                reprocessLatestReaderRecordLocked()
                flushPendingFailureHandoffsLocked()
            }
        }

        private suspend fun handleOutcomeLocked(
            ticket: FetchTicket,
            outcome: FetchOutcome,
            servedStaleForTicket: Boolean,
        ) {
            when (outcome) {
                is FetchOutcome.Committed ->
                    retainCommittedTicketLocked(ticket, outcome)

                is FetchOutcome.Revalidated -> {
                    if (
                        deliverRevalidatedLocked(outcome, watchReplacement = true) ==
                        RevalidatedDelivery.Obsolete &&
                        !showConfirmedValueLocked()
                    ) {
                        requestAndDeliverLocked(forceRequest = true)
                    }
                }

                FetchOutcome.ObsoleteRevalidation ->
                    if (!showConfirmedValueLocked()) requestAndDeliverLocked(forceRequest = true)

                FetchOutcome.Overtaken -> deliverOvertakenLocked(ticket)

                is FetchOutcome.Failed -> {
                    surfaceTerminalOutcomeLocked(outcome, servedStaleForTicket)
                    failedFetch.value = ticket
                    val snapshot = residenceSnapshot()
                    if (residenceAdvancedFrom(ticket, snapshot)) {
                        requestAndDeliverLocked(forceRequest = false)
                    } else {
                        terminalFailedDemand = ticket
                    }
                }

                is FetchOutcome.Deleted -> {
                    if (outcome.invalidationKept) {
                        serverDeletionObserved = false
                        requestAndDeliverLocked(forceRequest = true)
                    } else {
                        serverDeletionObserved = true
                        surfaceTerminalOutcomeLocked(outcome, servedStaleForTicket)
                    }
                }

                FetchOutcome.Superseded -> requestAndDeliverLocked(forceRequest = true)
            }
        }

        private suspend fun surfaceTerminalOutcomeLocked(
            outcome: FetchOutcome,
            servedStaleForTicket: Boolean,
            endsStream: Boolean = false,
        ) {
            when (outcome) {
                is FetchOutcome.Failed -> {
                    if (overlay != null) {
                        deliverCurrentPlanStateLocked()
                    }
                    rememberFetchEndedLocked(outcome.exception)
                    emitErrorLocked(
                        outcome.exception,
                        servedStaleOverride =
                            if (overlay == null) servedStaleForTicket else publicServedStale,
                        endsStream = endsStream,
                    )
                    // The error withholds a confirmed value, so a later confirmation has to show it
                    // again. An optimistic create stays visible.
                    if (ageLimit != null && lastDataFingerprint?.envelope != null) {
                        publicHasValue = false
                    }
                }

                is FetchOutcome.Deleted -> {
                    // The server confirmed the absence that a failed reader could not.
                    suppressMissingUntilReaderRecovery = false
                    if (overlay == null) {
                        emitLoadingLocked()
                    } else {
                        val rendered =
                            deliverAbsenceLocked(outcome.residenceRevision) {
                                emitLoadingLocked()
                            }
                        if (rendered == DataDeliveryDecision.ObsoleteProjection) {
                            deliverCurrentPlanStateLocked()
                        }
                    }
                    val exception = serverDeletedException()
                    rememberFetchEndedLocked(exception)
                    emitErrorLocked(
                        exception,
                        servedStaleOverride = false,
                        endsStream = endsStream,
                    )
                }

                else -> error("Only terminal outcomes can be surfaced by this helper: $outcome")
            }
        }

        /**
         * Remembers the answer only when the key has no confirmed value. Removing a confirmed value
         * asks for a new fetch.
         */
        private fun rememberFetchEndedLocked(exception: StoreException) {
            absenceAnswer =
                AbsenceAnswer.FetchEnded(exception.error)
                    .takeIf { projectionAuthorization?.base?.envelope == null }
        }

        private suspend fun deliverDataLocked(
            envelope: ValueEnvelope<V>,
            revision: Long,
            projectionBase: ProjectionBase<V>? = null,
            originOverride: Origin? = null,
            authority: DataDeliveryAuthority = DataDeliveryAuthority.Generic,
        ): DataDeliveryDecision {
            if (overlay == null) {
                return deliverConfirmedDataLocked(
                    envelope = envelope,
                    revision = revision,
                    originOverride = originOverride,
                    authority = authority,
                )
            }
            val existingAuthorization = projectionAuthorization
            if (
                envelope.directRevalidationOwner != null &&
                authority == DataDeliveryAuthority.Generic &&
                !(
                    publicHasValue &&
                        existingAuthorization?.base?.envelope === envelope &&
                        existingAuthorization.base.revision == revision
                )
            ) {
                refreshVisibleStaleOwnershipLocked()
                return DataDeliveryDecision.ForeignDirectRevalidation
            }

            beforeProjectionAuthorizationTestGate()
            val authorizationBase =
                projectionBase?.also { captured ->
                    check(captured.envelope === envelope && captured.revision == revision) {
                        "A captured projection base must name the delivered residence."
                    }
                } ?: ProjectionBase(envelope, revision, lineageOf(envelope))
            val authorization =
                projectionAuthorization(
                    base = authorizationBase,
                    originOverride = originOverride,
                    authority = authority,
                )
            val previousAuthorization = projectionAuthorization
            projectionAuthorization = authorization
            return when (val readiness = awaitProjectionReadiness(authorization)) {
                is ProjectionReadiness.Ready ->
                    renderProjectionLocked(
                        authorization = authorization,
                        projection = readiness.projection,
                    )

                ProjectionReadiness.Obsolete -> {
                    revokeObsoleteProjectionAuthorization(authorization, previousAuthorization)
                    DataDeliveryDecision.ObsoleteProjection
                }
            }
        }

        /** Landed confirmed-value renderer, also used by pass-through projection intent. */
        private suspend fun deliverConfirmedDataLocked(
            envelope: ValueEnvelope<V>,
            revision: Long,
            originOverride: Origin? = null,
            authority: DataDeliveryAuthority = DataDeliveryAuthority.Generic,
        ): DataDeliveryDecision {
            val fingerprint =
                DataFingerprint(
                    envelope = envelope,
                )
            if (
                envelope.directRevalidationOwner != null &&
                authority == DataDeliveryAuthority.Generic &&
                !(publicHasValue && lastDataFingerprint == fingerprint)
            ) {
                refreshVisibleStaleOwnershipLocked()
                return DataDeliveryDecision.ForeignDirectRevalidation
            }
            val fetch = fetchReplacing(envelope)
            val data =
                toData(
                    envelope = envelope,
                    freshness = freshness,
                    originOverride = originOverride,
                    refreshingOverride = fetch != null,
                )
            if (
                lastDataFingerprint == fingerprint &&
                publicHasValue &&
                !repeatResultAfterReaderError
            ) {
                lastConfirmedRevision = revision
                publicServedStale = data.isStale && staleServingTolerated(freshness)
                if (watchedTicket != null) {
                    servedStaleForWatchedTicket = publicServedStale
                }
                return DataDeliveryDecision.AlreadyVisible
            }
            sendDataLocked(data, fetch)
            telemetry?.onServe(key, data.origin)
            lastDataFingerprint = fingerprint
            lastConfirmedRevision = revision
            publicHasValue = true
            loadingVisible = false
            localOnlyMissingEmitted = false
            absenceAnswer = null
            publicServedStale = data.isStale && staleServingTolerated(freshness)
            if (watchedTicket != null) {
                servedStaleForWatchedTicket = publicServedStale
            }
            return DataDeliveryDecision.Delivered
        }

        /** Authorizes exact confirmed absence and renders only its matching ready projection. */
        private suspend fun deliverAbsenceLocked(
            revision: Long,
            absent: suspend () -> Unit,
        ): DataDeliveryDecision {
            if (overlay == null) {
                absent()
                return DataDeliveryDecision.Absent
            }
            val authorization =
                projectionAuthorization(
                    base = ProjectionBase(envelope = null, revision = revision),
                    originOverride = null,
                    authority = DataDeliveryAuthority.Generic,
                )
            val previousAuthorization = projectionAuthorization
            projectionAuthorization = authorization
            return when (val readiness = awaitProjectionReadiness(authorization)) {
                is ProjectionReadiness.Ready ->
                    renderProjectionLocked(
                        authorization = authorization,
                        projection = readiness.projection,
                    )

                ProjectionReadiness.Obsolete -> {
                    revokeObsoleteProjectionAuthorization(authorization, previousAuthorization)
                    DataDeliveryDecision.ObsoleteProjection
                }
            }
        }

        /** The lineage of the live value if [envelope] carries that value. */
        private fun lineageOf(envelope: ValueEnvelope<V>): ProjectionAuthorizationLineage? =
            checkNotNull(projectionResidence).value.base
                .takeIf { it.envelope?.value === envelope.value }
                ?.authorizationLineage

        /** Builds an exact authorization and targets any already-accepted matching generation. */
        private fun projectionAuthorization(
            base: ProjectionBase<V>,
            originOverride: Origin?,
            authority: DataDeliveryAuthority,
        ): ProjectionAuthorization<V> {
            val currentBase = checkNotNull(projectionResidence).value.base
            val authorizedBase = currentBase.takeIf { it.matches(base) } ?: base
            val snapshot = checkNotNull(projectionSnapshot).value
            val targetGeneration =
                when (snapshot) {
                    is ProjectionSnapshot.Pending ->
                        snapshot.generation.takeIf { snapshot.base.matches(authorizedBase) }

                    is ProjectionSnapshot.Ready ->
                        snapshot.generation.takeIf { snapshot.base.matches(authorizedBase) }

                    is ProjectionSnapshot.Terminal -> snapshot.generation
                    ProjectionSnapshot.Uninitialized -> null
                } ?: 0L
            return ProjectionAuthorization(
                base = authorizedBase,
                originOverride = originOverride,
                authority = authority,
                targetGeneration = targetGeneration,
            )
        }

        /**
         * Waits on snapshot and residence flows only; no engine lock is reacquired. After another
         * caller's 304, the projection of the refreshed envelope also serves the authorized one,
         * because both carry the same value.
         */
        private suspend fun awaitProjectionReadiness(
            authorization: ProjectionAuthorization<V>,
        ): ProjectionReadiness<V> {
            val snapshots = checkNotNull(projectionSnapshot)
            val residences = checkNotNull(projectionResidence)
            while (true) {
                val residence = residences.value
                if (!residence.base.projectsFor(authorization.base)) {
                    return ProjectionReadiness.Obsolete
                }
                val snapshot = snapshots.value
                when (snapshot) {
                    is ProjectionSnapshot.Terminal ->
                        throw OverlayProjectionException(snapshot.failure)

                    is ProjectionSnapshot.Pending ->
                        if (snapshot.base.matches(residence.base)) {
                            authorization.targetGeneration =
                                maxOf(authorization.targetGeneration, snapshot.generation)
                        }

                    is ProjectionSnapshot.Ready ->
                        if (
                            snapshot.base.matches(residence.base) &&
                            snapshot.generation >= authorization.targetGeneration
                        ) {
                            authorization.targetGeneration =
                                maxOf(authorization.targetGeneration, snapshot.generation)
                            return ProjectionReadiness.Ready(snapshot.projection)
                        }

                    ProjectionSnapshot.Uninitialized -> Unit
                }

                val observedSnapshot = snapshot
                val observedResidence = residence
                beforeProjectionReadinessWaitTestGate()
                combine(snapshots, residences) { nextSnapshot, nextResidence ->
                    nextSnapshot to nextResidence
                }.first { (nextSnapshot, nextResidence) ->
                    nextSnapshot !== observedSnapshot || nextResidence !== observedResidence
                }
            }
        }

        /** Applies one projection through the collector's retained policy/render context. */
        private suspend fun renderProjectionLocked(
            authorization: ProjectionAuthorization<V>,
            projection: Projection<V>,
        ): DataDeliveryDecision =
            when (projection) {
                is Projection.Value ->
                    deliverConfirmedDataLocked(
                        envelope = checkNotNull(authorization.base.envelope),
                        revision = authorization.base.revision,
                        originOverride = authorization.originOverride,
                        authority = authorization.authority,
                    )

                is Projection.Overlaid -> renderOverlaidLocked(authorization, projection.value)
                Projection.Absent -> {
                    renderAbsentLocked(authorization)
                    DataDeliveryDecision.Absent
                }
            }

        /**
         * Renders an absent projection. Over a confirmed value it is an optimistic delete, which
         * stays Loading.
         */
        private suspend fun renderAbsentLocked(authorization: ProjectionAuthorization<V>) {
            val hidesConfirmedValue = authorization.base.envelope != null
            if (hidesConfirmedValue) {
                absenceAnswer = null
                if (repeatResultAfterReaderError) loadingVisible = false
            }
            val fetchCanAnswer =
                watchedTicket?.outcome?.isCompleted == false || awaitingCommitted != null
            val answer =
                when {
                    hidesConfirmedValue -> null
                    // A LocalOnly stream never fetches, so confirmed absence is its final answer.
                    freshness == Freshness.LocalOnly -> AbsenceAnswer.FetchSkipped
                    fetchCanAnswer -> null
                    else -> absenceAnswer
                }
            val withdrawsValue = publicHasValue
            if (withdrawsValue || answer == null) {
                emitLoadingLocked(preserveProjectionAuthorization = true)
            }
            when (answer) {
                AbsenceAnswer.FetchSkipped -> emitLocalOnlyMissingLocked()
                is AbsenceAnswer.FetchEnded ->
                    if (withdrawsValue) {
                        sendLocked(StoreResult.Error(answer.error, servedStale = false))
                    }
                null -> Unit
            }
        }

        /** Renders overlay-created data and derives stale-error posture from the authorized base. */
        private suspend fun renderOverlaidLocked(
            authorization: ProjectionAuthorization<V>,
            value: V,
        ): DataDeliveryDecision {
            if (authorization.base.envelope != null) absenceAnswer = null
            val fingerprint =
                DataFingerprint(
                    envelope = authorization.base.envelope,
                    overlaidValue = value,
                    isOverlaid = true,
                )
            val baseServedStale =
                authorization.base.envelope?.let { envelope ->
                    toData(
                        envelope = envelope,
                        freshness = freshness,
                        originOverride = authorization.originOverride,
                    ).isStale && staleServingTolerated(freshness)
                } == true
            val samePublicProjection =
                publicHasValue &&
                    !repeatResultAfterReaderError &&
                    lastDataFingerprint?.isOverlaid == true &&
                    lastDataFingerprint?.overlaidValue == value
            if (samePublicProjection) {
                lastDataFingerprint = fingerprint
                lastConfirmedRevision = authorization.base.revision
                publicServedStale = baseServedStale
                if (watchedTicket != null) servedStaleForWatchedTicket = publicServedStale
                return DataDeliveryDecision.AlreadyVisible
            }
            val fetch = fetchReplacing(authorization.base.envelope)
            val data =
                StoreResult.Data(
                    value = value,
                    origin = Origin.OVERLAY,
                    age = Duration.ZERO,
                    isStale = false,
                    refreshing = fetch != null,
                )
            sendDataLocked(data, fetch)
            telemetry?.onServe(key, Origin.OVERLAY)
            lastDataFingerprint = fingerprint
            lastConfirmedRevision = authorization.base.revision
            publicHasValue = true
            loadingVisible = false
            localOnlyMissingEmitted = false
            publicServedStale = baseServedStale
            if (watchedTicket != null) servedStaleForWatchedTicket = publicServedStale
            return DataDeliveryDecision.Delivered
        }

        /** Reprojects an active authorization or applies the referential foreign-owner exception. */
        private suspend fun deliverProjectionSnapshotLocked(snapshot: ProjectionSnapshot<V>) {
            // The producer is closed after its terminal error, so another send would throw.
            if (streamEnded) return
            if (checkNotNull(projectionSnapshot).value !== snapshot) return
            if (snapshot is ProjectionSnapshot.Terminal) {
                throw OverlayProjectionException(snapshot.failure)
            }
            val ready = snapshot as? ProjectionSnapshot.Ready<V> ?: return
            val authorization = projectionAuthorization ?: return
            val currentBase = checkNotNull(projectionResidence).value.base
            if (!ready.base.matches(currentBase)) return
            if (ready.generation < authorization.targetGeneration) return
            when {
                ready.base.matches(authorization.base) ->
                    renderProjectionLocked(authorization, ready.projection)

                ready.base.isConfirmFreshAuthorizationSuccessorOf(authorization.base) -> {
                    val successorAuthorization =
                        ProjectionAuthorization(
                            base = ready.base,
                            originOverride = authorization.originOverride,
                            authority = authorization.authority,
                            targetGeneration =
                                maxOf(authorization.targetGeneration, ready.generation),
                        )
                    projectionAuthorization = successorAuthorization
                    renderProjectionLocked(successorAuthorization, ready.projection)
                }

                // The overlay can stop hiding a value that this stream accepts.
                ready.base.projectsFor(authorization.base) -> {
                    val showsValueAgain =
                        ready.projection is Projection.Value &&
                            (!publicHasValue || lastDataFingerprint?.isOverlaid == true)
                    val current =
                        if (showsValueAgain) {
                            ProjectionAuthorization(
                                base = ready.base,
                                originOverride = authorization.originOverride,
                                authority = DataDeliveryAuthority.CollectorBaseline,
                                targetGeneration =
                                    maxOf(authorization.targetGeneration, ready.generation),
                            ).also { projectionAuthorization = it }
                        } else {
                            authorization
                        }
                    renderProjectionLocked(current, ready.projection)
                }
            }
        }

        private fun revokeObsoleteProjectionAuthorization(
            authorization: ProjectionAuthorization<V>,
            previousAuthorization: ProjectionAuthorization<V>?,
        ) {
            if (projectionAuthorization !== authorization) return
            val currentBase = checkNotNull(projectionResidence).value.base
            if (currentBase.isConfirmFreshAuthorizationSuccessorOf(authorization.base)) return
            val current = currentBase.envelope
            projectionAuthorization =
                previousAuthorization?.takeIf { previous ->
                    current?.directRevalidationOwner != null &&
                        publicHasValue &&
                        lastDataFingerprint?.envelope === previous.base.envelope &&
                        lastConfirmedRevision == previous.base.revision
                }
        }

        private fun refreshVisibleStaleOwnershipLocked() {
            val visibleEnvelope = lastDataFingerprint?.envelope
            publicServedStale =
                publicHasValue &&
                    visibleEnvelope != null &&
                    toData(
                        envelope = visibleEnvelope,
                        freshness = freshness,
                    ).isStale &&
                    staleServingTolerated(freshness)
            if (watchedTicket != null) {
                servedStaleForWatchedTicket = publicServedStale
            }
        }

        private suspend fun emitLoadingLocked(
            preserveProjectionAuthorization: Boolean = false,
        ) {
            if (!preserveProjectionAuthorization) projectionAuthorization = null
            if (loadingVisible) return
            sendLocked(StoreResult.Loading())
            loadingVisible = true
            localOnlyMissingEmitted = false
            publicHasValue = false
            publicServedStale = false
            servedStaleForWatchedTicket = false
            lastDataFingerprint = null
        }

        private suspend fun emitLocalOnlyMissingLocked() {
            if (localOnlyMissingEmitted && !repeatResultAfterReaderError) return
            sendLocked(
                StoreResult.Error(
                    error = localOnlyMissingException().error,
                    servedStale = false,
                ),
            )
            localOnlyMissingEmitted = true
            publicHasValue = false
            loadingVisible = false
            publicServedStale = false
            servedStaleForWatchedTicket = false
            lastDataFingerprint = null
        }

        /**
         * Emits [exception]. If an optimistic create was visible, the stream stays open, and the key
         * still has no confirmed value, then renders the current projection again.
         *
         * An optimistic create has no confirmed value, so its error reports `servedStale = false`
         * and does not tell the collector to keep the value.
         *
         * After an error [fromReader], the stream sends its current result again when the reader
         * works, even if that result did not change.
         */
        private suspend fun emitErrorLocked(
            exception: StoreException,
            servedStaleOverride: Boolean? = null,
            endsStream: Boolean = false,
            fromReader: Boolean = false,
        ) {
            val result =
                StoreResult.Error(
                    error = exception.error,
                    servedStale = servedStaleOverride ?: publicServedStale,
                )
            if (endsStream || fromReader) {
                sendLocked(result)
            } else {
                sendWithoutValueLocked(result, lastDataFingerprint?.envelope)
            }
            readerErrorVisible = fromReader
            if (endsStream || !publicHasValue) return
            val visible = lastDataFingerprint ?: return
            if (!visible.isOverlaid || visible.envelope != null) return
            // Without a fingerprint, rendering an unchanged projection emits it again.
            lastDataFingerprint = null
            val snapshot = residenceSnapshot()
            if (snapshot.envelope == null) {
                deliverAbsenceLocked(snapshot.revision) { emitLoadingLocked() }
            }
        }
    }

    /** Returns a value according to policy, hydrating persistence before planning on a miss. */
    internal suspend fun get(freshness: Freshness): V =
        try {
            getValue(freshness)
        } catch (failure: StatusReadFailure) {
            throw failure.exception
        }

    private suspend fun getValue(freshness: Freshness): V {
        ensureOpen()
        var rejectedJoinedValue = false
        var rejectedInvalidatedAnswer = false
        var overtakenBefore = false
        while (true) {
            var snapshot = residenceSnapshot()
            if (snapshot.envelope == null || snapshot.needsReread) snapshot = hydrateFromSot()
            val envelope = snapshot.envelope
            val plan = planFor(freshness, snapshot)

            if (plan is FetchPlan.Skip) {
                return envelope?.let { serve(it.value, it.origin) }
                    ?: throw localOnlyMissingException()
            }

            if (
                envelope != null &&
                plan.servesResident &&
                freshness != Freshness.StaleIfError
            ) {
                ensureFetch(freshness)
                return serve(envelope.value, envelope.origin)
            }

            val reservation = reserveFetch(freshness) ?: continue
            val ticket = reservation.ticket
            val outcome = awaitOutcome(reservation)
            beforeTicketOutcomeDeliveryTestGate()
            when (outcome) {
                is FetchOutcome.Committed -> {
                    // A demand that joined a fetch already invalidated must not accept that older
                    // answer under a policy that requires fresh data. Reject at most one answer,
                    // because the next fetch starts after this demand did.
                    if (
                        reservation.joinedInvalidatedFetch &&
                        !rejectedInvalidatedAnswer &&
                        (freshness == Freshness.MustBeFresh || freshness is Freshness.MaxAge)
                    ) {
                        rejectedInvalidatedAnswer = true
                        continue
                    }
                    // A committing value was stamped before this demand joined it, so its age can
                    // pass a MaxAge bound during the rest of the save. At most one such value is
                    // rejected, because every later fetch starts after that join. Later values are
                    // accepted however long their save takes. Otherwise saves slower than the bound
                    // would make this loop endless.
                    if (
                        rejectedJoinedValue ||
                        !reservation.joinedCommittingFetch ||
                        withinMaxAge(
                            freshness = freshness,
                            meta = outcome.attribution.meta,
                            nowEpochMillis = wallClock.nowEpochMillis(),
                        )
                    ) {
                        return serve(committedValue(outcome), outcome.attribution.origin)
                    }
                    rejectedJoinedValue = true
                }

                is FetchOutcome.Revalidated -> {
                    val snapshot = snapshotToJudge(outcome)
                    val confirmation = latestConfirmation(outcome, snapshot)
                    if (confirmation != null) {
                        val freshPolicy =
                            freshness == Freshness.MustBeFresh || freshness is Freshness.MaxAge
                        val rejectsJoinedInvalidated =
                            confirmation.keptInvalidationAtCommit &&
                                reservation.joinedInvalidatedFetch &&
                                !rejectedInvalidatedAnswer &&
                                freshPolicy
                        if (rejectsJoinedInvalidated) {
                            rejectedInvalidatedAnswer = true
                        } else if (freshness == Freshness.StaleIfError) {
                            // StaleIfError may return a stale value.
                            snapshot.envelope?.let { return serve(it.value, it.origin) }
                        } else if (confirmation.keptInvalidationAtCommit && freshPolicy) {
                            // A demand that started before the invalidation keeps the 304 answer;
                            // otherwise every invalidated 304 would make this loop endless.
                            snapshot.envelope?.let { return serve(it.value, it.origin) }
                        } else {
                            // Demand joins a revalidation before it is stamped, so its age is
                            // judged at the stamp and a save slower than a MaxAge bound does not
                            // reject it.
                            val stampedAt = snapshot.envelope?.meta?.writtenAtEpochMillis
                            val plan =
                                planFor(
                                    freshness = freshness,
                                    snapshot =
                                        snapshot.copy(
                                            nowEpochMillis =
                                                stampedAt ?: snapshot.nowEpochMillis,
                                        ),
                                )
                            if (revalidatedSatisfiesDemand(freshness, snapshot, plan)) {
                                snapshot.envelope?.let { return serve(it.value, it.origin) }
                            }
                        }
                    }
                }

                FetchOutcome.ObsoleteRevalidation -> Unit

                // The read plans again, because the saved value can satisfy the policy. If it needs
                // another fetch and a write overtakes that one too, it serves the value of that
                // write. Otherwise writes that are faster than the fetches would keep it waiting.
                FetchOutcome.Overtaken -> {
                    if (overtakenBefore) {
                        residenceSnapshot().envelope
                            ?.takeIf { it.isSavedAfter(ticket.lastSaveAtLaunch) }
                            ?.let { return serve(it.value, it.origin) }
                    }
                    overtakenBefore = true
                }

                is FetchOutcome.Failed -> {
                    // A write that committed while this fetch was in flight outranks the fetch's
                    // failure for policies that tolerate residence: serve the newer committed
                    // value instead of the pre-await snapshot or an exception.
                    val snapshot = residenceSnapshot()
                    val resident = snapshot.envelope
                    if (
                        resident != null &&
                        residenceAdvancedFrom(ticket, snapshot) &&
                        staleServingTolerated(freshness)
                    ) {
                        return serve(resident.value, resident.origin)
                    }
                    if (freshness == Freshness.StaleIfError && envelope != null) {
                        return serve(envelope.value, envelope.origin)
                    } else {
                        throw outcome.exception
                    }
                }

                // Only a clear that supersedes the fetch while this read waits fails the read. If the
                // fetch was already superseded when the read joined it, the read fetches again.
                FetchOutcome.Superseded ->
                    if (!reservation.joinedSupersededFetch) throw supersededException()

                is FetchOutcome.Deleted -> {
                    if (
                        reservation.joinedInvalidatedFetch &&
                        !rejectedInvalidatedAnswer &&
                        (freshness == Freshness.MustBeFresh || freshness is Freshness.MaxAge)
                    ) {
                        rejectedInvalidatedAnswer = true
                        continue
                    }
                    throw serverDeletedException()
                }
            }
        }
    }

    /**
     * Awaits the reserved fetch. If a clear superseded that fetch before this demand joined it, its
     * cancellation counts as superseded and does not cancel the waiting read.
     */
    private suspend fun awaitOutcome(reservation: FetchReservation<V>): FetchOutcome =
        try {
            reservation.ticket.outcome.await()
        } catch (cancellation: CancellationException) {
            if (!reservation.joinedSupersededFetch || !engineJob.isActive) throw cancellation
            currentCoroutineContext().ensureActive()
            FetchOutcome.Superseded
        }

    @Suppress("UNCHECKED_CAST")
    private fun committedValue(outcome: FetchOutcome.Committed): V = outcome.value as V

    /** Reports one successful caller-context serve without altering the returned value. */
    private fun serve(
        value: V,
        origin: Origin,
    ): V {
        telemetry?.onServe(key, origin)
        return value
    }

    /** Renders nullable metadata conservatively while retaining saturating age behavior. */
    private fun toData(
        envelope: ValueEnvelope<V>,
        freshness: Freshness,
        originOverride: Origin? = null,
        refreshingOverride: Boolean? = null,
    ): StoreResult.Data<V> {
        val snapshot = state.value
        val meta = envelope.meta
        val age = elapsedAge(wallClock.nowEpochMillis(), meta)
        val epochStale = envelope.staleEpochAtCommit < snapshot.staleEpoch
        val ageStale = freshness is Freshness.MaxAge && meta != null && age > freshness.notOlderThan
        return StoreResult.Data(
            value = envelope.value,
            origin = originOverride ?: envelope.origin,
            age = age,
            isStale = meta == null || epochStale || ageStale,
            refreshing = refreshingOverride ?: (snapshot.fetch is FetchSlot.InFlight),
        )
    }

    private fun fetchException(failure: Throwable): StoreException {
        val message =
            "Fetch failed for key '${keyId.namespace}/${keyId.canonicalId}': ${failure.message}. " +
                "The fetcher threw; inspect the cause for the underlying failure."
        return StoreException(StoreError.Fetch(message, failure), failure)
    }

    private fun fetchResultException(failure: Throwable): StoreException {
        val message =
            "Fetch failed for key '${keyId.namespace}/${keyId.canonicalId}': ${failure.message}. " +
                "The fetcher returned FetcherResult.Error; inspect the cause for the " +
                "underlying failure."
        return StoreException(StoreError.Fetch(message, failure), failure)
    }

    private suspend fun readStatus(): KeyStatus? {
        val status =
            try {
                bookkeeper.status(key)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                stateLock.withLock {
                    statusRecoveryRequired.value = true
                    val invalidated = transition(mutableState.value, KeyEvent.InvalidateForRecovery)
                    mutableState.value = invalidated.state
                }
                val message =
                    "Reading bookkeeping status failed for key " +
                        "'${keyId.namespace}/${keyId.canonicalId}': ${failure.message}. " +
                        "Freshness remains conservative until successful revalidation."
                throw StatusReadFailure(
                    StoreException(StoreError.Persistence(message, failure), failure),
                )
            }
        return status
    }

    /**
     * Records durable success for a value that became visible while [visibility] was current. The
     * versions let a later resident invalidation recognize a watermark that advanced after the
     * value was visible but before its success sequence was assigned. [ticket] is the fetch that
     * confirmed the value, if there was one. [alreadyDurable] means that the transaction that saved
     * the value also saved the success.
     */
    private suspend fun recordSuccess(
        meta: StoreMeta,
        visibility: Pair<Any?, Any>,
        ticket: FetchTicket? = null,
        alreadyDurable: Boolean = false,
    ) {
        val coveredEpoch = stateLock.withLock {
            residence.value?.takeIf { it.meta === meta }?.staleEpochAtCommit
        }
        val success = (meta as? EngineStoreMeta)?.save?.success
        val sequenceAtLaunch = ticket?.statusAtLaunch?.lastSuccessSequence
        val staleAtLaunch = ticket?.statusAtLaunch?.durablyStale == true
        try {
            if (!alreadyDurable) bookkeeper.recordSuccess(key, meta)
        } catch (failure: Throwable) {
            success?.value =
                SaveSuccess(visibility, sequenceAtLaunch, staleAtLaunch, bookkeeperThrew = true)
            stateLock.withLock { endStatusRecoveryLocked(coveredEpoch) }
            throw failure
        }
        success?.value = SaveSuccess(visibility, sequenceAtLaunch, staleAtLaunch)
        stateLock.withLock {
            successVisibility = visibility
            endStatusRecoveryLocked(coveredEpoch)
        }
    }

    /** The value of [coveredEpoch] was fetched or confirmed after the status read failed. */
    private fun endStatusRecoveryLocked(coveredEpoch: Long?) {
        if (coveredEpoch != null && mutableState.value.staleEpoch == coveredEpoch) {
            statusRecoveryRequired.value = false
        }
    }

    private fun currentFreshnessVersions(): Pair<Any?, Any> =
        acknowledgementCoordinator.freshnessVersions(keyId.namespace)

    /**
     * The fetch that decides whether a MustBeFresh stream ends, kept across the attempts of one
     * collection. A failed status read restarts the attempt, and the new attempt must not replace a
     * startup fetch that failed in the meantime. After a startup fetch succeeded, a new attempt still
     * waits for its own first fetch, but a failure of that fetch doesn't end the stream.
     */
    private class StartupDemand {
        private val current = MutableStateFlow<FetchTicket?>(null)
        private val finished = MutableStateFlow(false)
        val ticket: FetchTicket? get() = current.value
        val isFinished: Boolean get() = finished.value

        fun track(ticket: FetchTicket?) {
            if (!finished.value) current.value = ticket
        }

        /** The startup fetch succeeded, so the stream stays open when a later fetch fails. */
        fun finish() {
            finished.value = true
            current.value = null
        }
    }

    private class StatusReadFailure(
        val exception: StoreException,
    ) : RuntimeException(exception)

    private fun readerException(failure: Throwable): StoreException {
        val message =
            "Reading the source of truth failed for key " +
                "'${keyId.namespace}/${keyId.canonicalId}': ${failure.message}. " +
                "Durable data could not be observed; inspect the cause and retry the read."
        return StoreException(StoreError.Persistence(message, failure), failure)
    }

    private fun writeException(failure: Throwable): StoreException {
        val message =
            "Persisting the fetched value failed for key " +
                "'${keyId.namespace}/${keyId.canonicalId}': ${failure.message}. " +
                "The fetch succeeded but the source of truth rejected the write; inspect the " +
                "cause and retry the read."
        return StoreException(StoreError.Persistence(message, failure), failure)
    }

    private fun writeHandleException(
        failure: Throwable,
        staleMarkApplied: Boolean = false,
        outcomeUnknown: Boolean = false,
    ): StoreException {
        val outcome =
            if (outcomeUnknown) {
                "The transaction failed at the commit or after it, so the value may be saved."
            } else {
                "The source of truth rejected the write."
            }
        val consequence =
            when {
                staleMarkApplied -> "The completed stale mark remains applied."
                outcomeUnknown -> "If it was saved, reads and streams show it once the reader delivers it."
                else -> "State is unchanged."
            }
        val message =
            "Write-handle apply failed for key '${keyId.namespace}/${keyId.canonicalId}': " +
                "${failure.message}. $outcome $consequence Inspect the cause and retry."
        return StoreException(
            error = StoreError.Persistence(message = message, cause = failure),
            cause = failure,
        )
    }

    private fun clearPersistenceException(failure: Throwable): StoreException {
        val message =
            "clear() failed for key '${keyId.namespace}/${keyId.canonicalId}': the source of " +
                "truth delete threw: ${failure.message}. The row may still exist; inspect the " +
                "cause and retry clear()."
        return StoreException(StoreError.Persistence(message, failure), failure)
    }

    /** Wraps a durable per-key maintenance failure with typed persistence context. */
    private fun maintenancePersistenceException(
        operation: String,
        failure: Throwable,
    ): StoreException {
        val message =
            "Durable $operation failed for key '${keyId.namespace}/${keyId.canonicalId}': " +
                "${failure.message}. The operation did not complete; retry it and inspect the " +
                "cause for the underlying persistence failure."
        return StoreException(
            error = StoreError.Persistence(message = message, cause = failure),
            cause = failure,
        )
    }

    private fun serverDeletePersistenceException(failure: Throwable): StoreException {
        val message =
            "Applying the server-side deletion failed for key " +
                "'${keyId.namespace}/${keyId.canonicalId}': the source of truth delete threw: " +
                "${failure.message}. The row may still exist; the deletion was not applied — " +
                "retry the read."
        return StoreException(StoreError.Persistence(message, failure), failure)
    }

    private fun supersededException(): StoreException {
        val message =
            "Could not return a value for key '${keyId.namespace}/${keyId.canonicalId}': a clear " +
                "removed the key while its fetch was in flight, so the fetched value was " +
                "discarded. The value is currently missing; retry the read to trigger a fresh " +
                "fetch."
        return StoreException(StoreError.Missing(key, message))
    }

    private fun serverDeletedException(): StoreException {
        val message =
            "Could not return a value for key '${keyId.namespace}/${keyId.canonicalId}': the " +
                "fetcher reported that the server deleted this value, so the local copy was " +
                "removed. Recreate the value upstream or treat Missing as the empty state."
        return StoreException(StoreError.Missing(key, message))
    }

    private fun localOnlyMissingException(): StoreException {
        val message =
            "Could not return a value for key '${keyId.namespace}/${keyId.canonicalId}': " +
                "Freshness.LocalOnly forbids fetching and no local value exists. Seed the key " +
                "with another policy first or handle StoreError.Missing as the empty state."
        return StoreException(StoreError.Missing(key, message))
    }

    private fun notModifiedWithoutValueException(): StoreException {
        val message =
            "Could not return a value for key '${keyId.namespace}/${keyId.canonicalId}': the " +
                "fetcher returned FetcherResult.NotModified but no local value exists to " +
                "revalidate. Return FetcherResult.Success with a full value when the client has " +
                "no cached copy."
        return StoreException(StoreError.Missing(key, message))
    }

    private fun ensureOpen() {
        if (!engineJob.isActive) throw storeClosedException()
    }

    private data class ResidenceSnapshot<V : Any>(
        val state: KeyState,
        val envelope: ValueEnvelope<V>?,
        val confirmedWriterEnvelope: ValueEnvelope<V>?,
        val revision: Long,
        val status: KeyStatus?,
        val nowEpochMillis: Long,
        val projectionBase: ProjectionBase<V>?,
        /** True if a read must query the source, although [envelope] can hold a value. */
        val needsReread: Boolean = false,
    )

    private data class PlannedFetchEffect<V : Any>(
        val effect: KeyEffect,
        val collectorEligibleResidence: ValueEnvelope<V>?,
        val collectorEligibleRevision: Long,
        val plan: FetchPlan,
        val joinedSupersededFetch: Boolean = false,
        val joinedCommittingFetch: Boolean = false,
        val joinedInvalidatedFetch: Boolean = false,
    )

    private data class FetchReservation<V : Any>(
        val ticket: FetchTicket,
        val collectorEligibleResidence: ValueEnvelope<V>?,
        val collectorEligibleRevision: Long,
        val plan: FetchPlan,
        /** True when a clear had already superseded [ticket] before this demand joined it. */
        val joinedSupersededFetch: Boolean,
        /** True when [ticket] had already stamped its value before this demand joined it. */
        val joinedCommittingFetch: Boolean,
        /** True when an invalidation arrived after [ticket] launched and before this demand joined it. */
        val joinedInvalidatedFetch: Boolean = false,
    )

    /** Marks an engine-side raw-stamping defect so the adapter retry boundary rethrows it. */
    private class RawObservationFailure(
        val engineFailure: Throwable,
    ) : RuntimeException(engineFailure)

    /**
     * Restarts the sole reader after it discarded a row that may not be current: an unresolved
     * committed-fence mismatch, or a row that matches a failed write.
     */
    private class RestartRawReaderSession : RuntimeException()

    /** Converts self-originated flow cancellation into a terminal no-failure-contract breach. */
    private class ProjectionChangesFailure(
        val projectionCause: CancellationException,
    ) : RuntimeException(projectionCause)

    /** Raw observations made while one exact SoT write is active. */
    private sealed interface ActiveRawPhase {
        data object Unobserved : ActiveRawPhase

        class OtherBeforeMatching(
            val observation: RawWriteObservation,
        ) : ActiveRawPhase

        class Matching(
            val observation: RawWriteObservation,
            val attribution: AttributionTag,
        ) : ActiveRawPhase

        class OtherAfterMatching(
            val matchingObservation: RawWriteObservation,
            val observation: RawWriteObservation,
        ) : ActiveRawPhase
    }

    /** One source-ordered nullable adapter row captured before pipeline conflation. */
    private data class RawWriteObservation(
        val readerGen: Long,
        val rawSequence: Long,
        val value: Any?,
        val attributionAtObservation: AttributionTag?,
        val activeWriteAttributionAtObservation: AttributionTag?,
        val successfulWriteSequenceAtObservation: Long,
    ) {
        /** Returns only the exact active writer tag under the value-bound fallback rule. */
        fun matchingWriterAttribution(): AttributionTag? {
            val active = activeWriteAttributionAtObservation ?: return null
            val observed = attributionAtObservation
            return when {
                value == null -> null
                observed != null ->
                    active.takeIf { observed === active && observed.value == value }
                active.value == value -> active
                else -> null
            }
        }
    }

    private fun ActiveRawPhase.matchingObservationOrNull(): RawWriteObservation? =
        when (this) {
            ActiveRawPhase.Unobserved -> null
            is ActiveRawPhase.OtherBeforeMatching -> null
            is ActiveRawPhase.Matching -> observation
            is ActiveRawPhase.OtherAfterMatching -> matchingObservation
        }

    private fun ActiveRawPhase.endedWithOtherRow(): Boolean =
        this is ActiveRawPhase.OtherBeforeMatching || this is ActiveRawPhase.OtherAfterMatching

    /** A write or delete that threw while [readerSession] was the last reader session. */
    private class FailedWrite(
        val readerSession: Long,
        val byFetch: Boolean,
    )

    private data class WriteObservationBoundary(
        val readerGen: Long,
        val observedAttribution: AttributionTag?,
        val activeAttribution: AttributionTag?,
        val successfulSequence: Long,
        val latestRawSequence: Long,
        val activeRawPhase: ActiveRawPhase,
        val readerSession: Long,
        val readerSessionActive: Boolean,
        /** The last write, until the reader reports its row. Rows before it can be outdated. */
        val pendingWriteAttribution: AttributionTag?,
        /**
         * True if the reader had not reported the row of an earlier write with another value when
         * [pendingWriteAttribution] was saved. A row that matches can then belong to a still
         * earlier write with the same value, so it does not end the fence. A new session does.
         */
        val pendingWriteFollowsUnreportedWrite: Boolean,
    )

    private class LastSave<V : Any>(
        val value: V,
        var read: Job? = null,
    )

    private data class ClosedWriteBoundary(
        val readerGen: Long,
        val rawCommitCutoff: Long,
        val phase: ActiveRawPhase,
        val successfulWriteSequence: Long,
    )

    private data class DurableWriteResolution(
        val successfulWriteSequence: Long,
        val readerGen: Long,
        val rawCommitCutoff: Long,
        val authoritativeRawSequence: Long?,
    )

    private data class RawCommitResolution<V : Any>(
        val readerGen: Long,
        val rawCommitCutoff: Long,
        val authoritativeRawSequence: Long?,
        val residenceRevision: Long,
        val envelope: ValueEnvelope<V>?,
        val consumedAttribution: AttributionTag?,
    )

    private data class PreparedReaderRow(
        val consumedAttribution: AttributionTag?,
        val ownerAttribution: AttributionTag,
        val matchingAttribution: AttributionTag?,
        val dropNonmatchingOnCommit: Boolean,
    )

    private data class ReaderResolution<V : Any>(
        val record: ReaderRecord<V>,
        val state: KeyState,
        val confirmedWriterEnvelope: ValueEnvelope<V>?,
        val status: KeyStatus?,
        val nowEpochMillis: Long,
        val projectionBase: ProjectionBase<V>?,
    )

    private data class InitialDelivery<V : Any>(
        val snapshot: ResidenceSnapshot<V>,
        val plan: FetchPlan,
        val ticket: FetchTicket?,
    )

    private data class CollectorFetchPlan<V : Any>(
        val eligibleEnvelope: ValueEnvelope<V>?,
        val eligibleRevision: Long,
        val plan: FetchPlan,
        val currentIsForeignOwner: Boolean,
        val eligibleProjectionBase: ProjectionBase<V>? = null,
    )

    private data class TicketLaunchBaseline<V : Any>(
        val envelope: ValueEnvelope<V>?,
        val revision: Long,
        val plan: FetchPlan,
    )

    private data class EligibleBaseline<V : Any>(
        val envelope: ValueEnvelope<V>?,
        val revision: Long,
    )

    private class ProjectionAuthorization<V : Any>(
        val base: ProjectionBase<V>,
        val originOverride: Origin?,
        val authority: DataDeliveryAuthority,
        var targetGeneration: Long,
    )

    private sealed interface AbsenceAnswer {
        /** The plan skipped the fetch, so the key is missing. */
        data object FetchSkipped : AbsenceAnswer

        /** The last fetch failed or reported a deletion. */
        class FetchEnded(val error: StoreError) : AbsenceAnswer
    }

    /**
     * The fetch that a stream waits for instead of one whose answer a write made obsolete.
     *
     * [showsSavesAfter] is set if [ticket] replaces such a replacement. While [ticket] runs, the
     * stream then shows the values of saves after that number, even if its policy withholds them.
     * Otherwise writes that are faster than the fetches would keep the stream without a value.
     */
    private class ReplacementFetch(
        val ticket: FetchTicket,
        val showsSavesAfter: Long?,
    )

    private data class TicketLaunchBaselineEntry<V : Any>(
        val ticket: FetchTicket,
        val baseline: TicketLaunchBaseline<V>,
    )

    private enum class DataDeliveryAuthority {
        Generic,
        CollectorBaseline,
        OwnerOutcome,
    }

    private enum class DataDeliveryDecision {
        Delivered,
        AlreadyVisible,
        ForeignDirectRevalidation,
        Absent,
        ObsoleteProjection,
    }

    private sealed interface ProjectionReadiness<out V : Any> {
        class Ready<V : Any>(
            val projection: Projection<V>,
        ) : ProjectionReadiness<V>

        data object Obsolete : ProjectionReadiness<Nothing>
    }

    private sealed interface RevalidatedDelivery {
        data object Delivered : RevalidatedDelivery

        data object Obsolete : RevalidatedDelivery

        data class Replacement(
            val ticket: FetchTicket,
            val publicDeliveryCompleted: Boolean,
        ) : RevalidatedDelivery
    }

    private data class SettledTicketHandoff(
        val ticket: FetchTicket,
        val outcome: FetchOutcome,
        val servedStale: Boolean,
    )

    private class RefreshingResult<V : Any>(
        val data: StoreResult.Data<V>,
        val fetch: FetchTicket,
    )

    private data class CommittedReaderWait(
        val ticket: FetchTicket,
        val successfulWriteSequenceAtOutcome: Long,
        val attribution: AttributionTag,
        val rawReaderGen: Long,
        val rawCommitCutoff: Long,
        val authoritativeRawSequence: Long?,
    )

    private data class DataFingerprint<V : Any>(
        val envelope: ValueEnvelope<V>?,
        val overlaidValue: V? = null,
        val isOverlaid: Boolean = false,
    )
}

/** Opaque causal identity preserved only across metadata-only residence successors. */
private class ProjectionAuthorizationLineage

/** Exact residence identity and revision used by one projection attempt. */
private class ProjectionBase<V : Any>(
    val envelope: ValueEnvelope<V>?,
    val revision: Long,
    val authorizationLineage: ProjectionAuthorizationLineage? = null,
) {
    fun matches(other: ProjectionBase<V>): Boolean =
        envelope === other.envelope && revision == other.revision

    /**
     * True for [other] itself, for a 304 refresh of the value that [other] carries, and if neither
     * has a value. A reader raises the revision each time it reports that the row is absent.
     */
    fun projectsFor(other: ProjectionBase<V>): Boolean =
        matches(other) ||
            (envelope == null && other.envelope == null) ||
            (envelope?.directRevalidationOwner != null &&
                other.envelope != null &&
                envelope.value === other.envelope.value)

    fun isConfirmFreshAuthorizationSuccessorOf(previous: ProjectionBase<V>): Boolean {
        val currentEnvelope = envelope ?: return false
        val previousEnvelope = previous.envelope ?: return false
        val lineage = authorizationLineage ?: return false
        if (lineage !== previous.authorizationLineage) return false
        if (currentEnvelope === previousEnvelope) return false
        if (revision <= previous.revision) return false
        if (currentEnvelope.value != previousEnvelope.value) return false
        // A 304 between the two changes the origin to FETCHER.
        if (
            currentEnvelope.origin != previousEnvelope.origin &&
            currentEnvelope.origin != Origin.FETCHER
        ) {
            return false
        }
        if (currentEnvelope.meta == null || currentEnvelope.meta === previousEnvelope.meta) {
            return false
        }
        if (currentEnvelope.staleEpochAtCommit < previousEnvelope.staleEpochAtCommit) return false
        return currentEnvelope.directRevalidationOwner == null
    }
}

/** Immediate latest-residence signal used to obsolete readiness waits without an engine lock. */
private class ProjectionResidence<V : Any>(
    val base: ProjectionBase<V>,
)

/** Latest state of the one engine-owned projection writer. */
private sealed interface ProjectionSnapshot<out V : Any> {
    data object Uninitialized : ProjectionSnapshot<Nothing>

    class Pending<V : Any>(
        val base: ProjectionBase<V>,
        val generation: Long,
    ) : ProjectionSnapshot<V>

    class Ready<V : Any>(
        val base: ProjectionBase<V>,
        val generation: Long,
        val projection: Projection<V>,
    ) : ProjectionSnapshot<V>

    class Terminal(
        val generation: Long,
        val failure: Throwable,
    ) : ProjectionSnapshot<Nothing>
}

/** MEMORY is honest only while the exact envelope and its monotone revision remain current. */
internal fun <V : Any> canRestampMemoryOrigin(
    memoryEnvelope: ValueEnvelope<V>?,
    memoryRevision: Long,
    currentEnvelope: ValueEnvelope<V>?,
    currentRevision: Long,
): Boolean =
    memoryEnvelope != null &&
        currentEnvelope === memoryEnvelope &&
        currentRevision == memoryRevision
