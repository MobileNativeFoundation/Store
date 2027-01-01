@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.drain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.seam.WallClock
import org.mobilenativefoundation.store6.mutations.MutationCheckpointFailed
import org.mobilenativefoundation.store6.mutations.MutationEnqueued
import org.mobilenativefoundation.store6.mutations.MutationPendingState
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.PendingIntent
import org.mobilenativefoundation.store6.mutations.drain.internal.DrainPassLease
import org.mobilenativefoundation.store6.mutations.drain.internal.DrainRegistration
import org.mobilenativefoundation.store6.mutations.drain.internal.DrainRegistry
import org.mobilenativefoundation.store6.mutations.drain.internal.deriveFollowUp
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration

/**
 * Coordinates registered mutation stores with a constraint-gated [DrainScheduler]. Each pass
 * drains one store, and drains it again while queued writes finish. It then derives remaining work
 * from journal inspection, and replaces or cancels the tracked activation.
 */
@ExperimentalStoreApi
public class MutationDrainCoordinator internal constructor(
    private val scheduler: DrainScheduler,
    private val wallClock: WallClock,
    private val passProtection: DrainPassProtection? = null,
) {
    private val registry = DrainRegistry()
    private val eventSink =
        MutableSharedFlow<DrainSchedulerEvent>(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    /**
     * Registers [store] under [name] after validating [policy]'s constraints with the scheduler.
     * Names are persisted in scheduler payloads, must remain stable across launches, and must match
     * `[A-Za-z0-9._-]{1,64}`. Each registration receives a fresh epoch, so an in-flight pass cannot
     * schedule a follow-up after its registration is removed.
     *
     * @throws IllegalArgumentException if the name is invalid or duplicated, the store is already
     * registered under another name, or the scheduler does not support the constraints
     * @throws IllegalStateException if this coordinator is closed
     */
    @ExperimentalStoreApi
    public fun <K : StoreKey, V : Any> register(
        name: String,
        store: MutationStore<K, V>,
        policy: DrainPolicy = DrainPolicy(),
    ): Unit {
        scheduler.validate(policy.constraints)
        registry.register(name, store, policy)
    }

    /**
     * Removes [name], completes its active [watch] with [CancellationException], cancels its tracked
     * pending activation, and suppresses follow-up scheduling from an in-flight pass of the removed
     * epoch. An unknown name is a no-op.
     *
     * @throws IllegalStateException if this coordinator is closed
     */
    @ExperimentalStoreApi
    public fun unregister(name: String): Unit {
        val registration = registry.unregister(name) ?: return
        registration.trackedActivation.value = false
        scheduler.cancel(registration.name)
        emitActivationCancelled(registration.name)
    }

    /**
     * Runs one unconditional pass for each registered store, skipping a store that is already
     * mid-pass. The unconditional drain also retries retirement-checkpoint work, which is not
     * visible through pending-write inspection. It is safe to call this repeatedly or concurrently
     * with activation passes.
     *
     * @throws IllegalStateException if this coordinator is closed
     */
    @ExperimentalStoreApi
    public suspend fun reconcile(): Unit {
        check(!registry.isClosed) { "Drain coordinator is closed." }
        registry.snapshot().forEach { registration ->
            if (!registration.passMutex.tryLock()) {
                if (registration.passRunning.value) return@forEach
                // The holder can be watch, which only schedules an activation and sends nothing.
                registration.passMutex.lock()
            }
            try {
                if (!registration.isCurrent()) return@forEach
                runPassLocked(registration, persistSafety = true)
            } finally {
                registration.passMutex.unlock()
            }
        }
    }

    /**
     * Watches one registered store for mutation enqueues. Collection starts before an
     * unconditional launch pass, so pending intents and retirement-checkpoint work that predates
     * the subscription are retried. Later enqueues run an in-process pass when
     * `drainOnEnqueue` is true, or schedule an activation with [Duration.ZERO] delay when it is
     * false. Other mutation events are ignored. Enqueues arriving during a pass are conflated and
     * cause at most one further pass, or one activation that is scheduled when the pass ends.
     *
     * This function never returns normally. Removing the registration or closing the coordinator
     * completes it with [CancellationException].
     *
     * @throws IllegalArgumentException if [name] is not registered
     * @throws IllegalStateException if this coordinator is closed
     */
    @ExperimentalStoreApi
    public suspend fun watch(name: String): Nothing {
        val registration = requireRegistrationForWatch(name)
        coroutineScope {
            val watchJob = coroutineContext.job
            val handle = registration.job.invokeOnCompletion { watchJob.cancel() }
            try {
                val kicks = MutableStateFlow(0L)
                val subscription =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        registration.store.events.collect { event ->
                            if (event is MutationEnqueued) kicks.update { it + 1 }
                        }
                    }
                var acknowledgedKicks = kicks.value
                runPass(registration, persistSafety = true)
                while (true) {
                    acknowledgedKicks = kicks.first { it != acknowledgedKicks }
                    if (registration.policy.drainOnEnqueue) {
                        runPass(registration, persistSafety = false)
                    } else {
                        // A pass in progress may have read the queue before this write. When it
                        // ends, it cancels or replaces the scheduled activation, so wait for it.
                        registration.passMutex.withLock {
                            // One activation covers every write queued during the wait.
                            acknowledgedKicks = kicks.value
                            scheduleZero(registration)
                        }
                    }
                }
            } finally {
                handle.dispose()
            }
        }
        error("watch exited without cancellation")
    }

    /**
     * Runs one activation pass for [storeName]. Before draining, this persists a safety activation
     * at the policy's maximum delay. A scheduling failure emits [DrainScheduleFailed] but does not
     * prevent the pass. After draining, the safety activation is replaced by the derived follow-up
     * or cancelled when no work remains. Cancellation from the pass propagates, leaving a
     * successfully persisted safety activation as the wake-up hint.
     *
     * Passes for one name use a non-reentrant mutex. Never call this function from code already on
     * the drain stack, including `MutationServer`, `MutationKeyResolver`, mutator, conflict-policy,
     * or `SourceOfTruth` implementations, or from a watch event handler. Doing so deadlocks.
     *
     * An unknown name, a closed store, or a closed coordinator returns
     * [DrainPassOutcome.Unavailable] and emits [DrainPassFailed] instead of throwing.
     */
    @ExperimentalStoreApi
    public suspend fun runActivation(storeName: String): DrainPassOutcome {
        val registration = registry.get(storeName)
        if (registration == null) {
            val reason =
                if (registry.isClosed) {
                    "coordinator closed"
                } else {
                    "name not registered"
                }
            emitPassFailed(storeName, reason)
            return DrainPassOutcome.Unavailable(storeName = storeName, reason = reason)
        }
        return runPass(registration, persistSafety = true)
    }

    /**
     * Closes the coordinator and completes active [watch] calls, and active foreground reconnect
     * watches on iOS, with [CancellationException]. Later calls to [register], [unregister],
     * [reconcile], and [watch] throw [IllegalStateException], while [runActivation] returns
     * [DrainPassOutcome.Unavailable]. Pending scheduler activations are deliberately not cancelled
     * because they may outlive the current process. Registered stores are not closed.
     */
    @ExperimentalStoreApi
    public fun close(): Unit {
        registry.close()
    }

    /**
     * Advisory scheduler lifecycle events with replay `0`, extra buffer capacity `64`, and
     * drop-oldest overflow. Emission never suspends. These events are not a scheduling or
     * settlement protocol; journal inspection remains the durable source of truth.
     */
    @ExperimentalStoreApi
    public val events: SharedFlow<DrainSchedulerEvent> = eventSink.asSharedFlow()

    internal suspend fun runPass(
        registration: DrainRegistration,
        persistSafety: Boolean,
    ): DrainPassOutcome {
        if (persistSafety) {
            persistSafetyActivation(registration)
        }
        return registration.passMutex.withLock {
            runPassLocked(registration)
        }
    }

    /**
     * Runs one pass for each registered store each time the app becomes both online and in the
     * foreground. Both signals start as false, so the first pass runs as soon as both are true.
     * A pass ignores the retry backoff left by earlier failures, because those attempts can have
     * failed only for lack of a network.
     */
    internal suspend fun watchReconnects(
        online: Flow<Boolean>,
        foreground: Flow<Boolean>,
    ): Nothing {
        check(!registry.isClosed) { "Drain coordinator is closed." }
        coroutineScope {
            val watchJob = coroutineContext.job
            val handle = registry.job.invokeOnCompletion { watchJob.cancel() }
            try {
                var signals = ReconnectSignals(online = false, foreground = false)
                // merge delivers every value. A conflating operator could hide a short outage.
                merge(
                    online.map { value -> ReconnectSignals::withOnline to value },
                    foreground.map { value -> ReconnectSignals::withForeground to value },
                ).collect { (update, value) ->
                    val previous = signals
                    signals = update(previous, value)
                    if (signals.canDrain && !previous.canDrain) {
                        registry.snapshot().forEach { registration ->
                            launch { runReconnectPass(registration) }
                        }
                    }
                }
                awaitCancellation()
            } finally {
                handle.dispose()
            }
        }
    }

    /**
     * Runs one pass after any pass in progress. The pass in progress can already have failed a
     * push, so a reconnect must not be dropped because of it. At most one reconnect pass waits for
     * each registration. A waiting pass starts after every signal that found it waiting.
     */
    private suspend fun runReconnectPass(registration: DrainRegistration) {
        if (!registration.reconnectPassQueued.compareAndSet(expect = false, update = true)) return
        var queued = true
        try {
            registration.passMutex.withLock {
                registration.reconnectPassQueued.value = false
                queued = false
                if (!registration.isCurrent()) return
                runPassLocked(registration, overrideBackoff = true, persistSafety = true)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            // One store's journal failure must not stop reconnect passes for the others.
            emitPassFailed(registration.name, failure.messageOrString())
        } finally {
            if (queued) registration.reconnectPassQueued.value = false
        }
    }

    internal suspend fun runPassLocked(
        registration: DrainRegistration,
        overrideBackoff: Boolean = false,
        persistSafety: Boolean = false,
    ): DrainPassOutcome {
        registration.passRunning.value = true
        try {
            if (persistSafety) {
                persistSafetyActivation(registration)
            }
            return runProtectedPass(registration, overrideBackoff)
        } finally {
            registration.passRunning.value = false
        }
    }

    private suspend fun runProtectedPass(
        registration: DrainRegistration,
        overrideBackoff: Boolean,
    ): DrainPassOutcome {
        val protection =
            passProtection ?: return drainAndScheduleFollowUp(registration, overrideBackoff, null)
        // Swift can start a suspend function through the Objective-C bridge with no Job.
        val expiration = Job(coroutineContext[Job])
        val lease = DrainPassLease()
        try {
            protection.acquire(
                passName = registration.name,
                onExpiration = {
                    // The process can be suspended as soon as the lease is released. A pass that
                    // an enqueue started has no safety activation yet, so persist one first.
                    if (!registration.trackedActivation.value && registration.isCurrent()) {
                        persistSafetyActivation(registration)
                    }
                    expiration.cancel()
                    lease.release()
                },
                hold = lease::hold,
            )
            return drainAndScheduleFollowUp(registration, overrideBackoff, expiration)
        } finally {
            lease.release()
            expiration.cancel()
        }
    }

    private suspend fun drainAndScheduleFollowUp(
        registration: DrainRegistration,
        overrideBackoff: Boolean,
        expiration: Job?,
    ): DrainPassOutcome {
        emitActivationStarted(registration.name)

        val checkpointFailures = MutableStateFlow(false)
        try {
            withContext(expiration ?: EmptyCoroutineContext) {
                val observer =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        registration.store.events
                            .filterIsInstance<MutationCheckpointFailed>()
                            .collect { checkpointFailures.value = true }
                    }
                try {
                    drainWhileProgressing(registration, overrideBackoff)
                } finally {
                    yield() // best-effort post-pass barrier for an already-buffered emission
                    observer.cancelAndJoin()
                }
            }
        } catch (failure: CancellationException) {
            coroutineContext.ensureActive()
            if (expiration?.isCancelled != true) throw failure
            // Expiration can interrupt the retirement call after the last write is acknowledged.
            // Pending writes can't show that work, so report it like a failed retirement.
            checkpointFailures.value = true
            emitPassFailed(registration.name, "background time expired")
        } catch (failure: Throwable) {
            emitPassFailed(registration.name, failure.messageOrString())
        }
        val checkpointFailed = checkpointFailures.value

        val inspection =
            try {
                registration.store.pendingWrites() to registration.store.deadLetters().size
            } catch (failure: IllegalStateException) {
                val reason = "store closed: ${failure.messageOrString()}"
                emitPassFailed(registration.name, reason)
                return DrainPassOutcome.Unavailable(
                    storeName = registration.name,
                    reason = reason,
                )
            }
        val rows = inspection.first
        val deadLetters = inspection.second
        val derived =
            deriveFollowUp(
                rows = rows,
                checkpointFailed = checkpointFailed,
                backoff = registration.policy.backoff,
                state = registration.derivationState,
            )
        registration.derivationState = derived.nextState

        val delay = derived.delay
        if (delay == null) {
            if (registration.trackedActivation.value) {
                scheduler.cancel(registration.name)
                emitActivationCancelled(registration.name)
                registration.trackedActivation.value = false
            }
            emitPassCompleted(
                storeName = registration.name,
                pendingIntents = derived.pendingIntents,
                deadLetters = deadLetters,
            )
            return DrainPassOutcome.Cleared()
        }

        if (!registration.isCurrent()) {
            emitPassCompleted(
                storeName = registration.name,
                pendingIntents = derived.pendingIntents,
                deadLetters = deadLetters,
            )
            return DrainPassOutcome.Remaining(
                pendingIntents = derived.pendingIntents,
                scheduledDelay = null,
            )
        }

        try {
            scheduler.schedule(
                DrainRequest(
                    storeName = registration.name,
                    constraints = registration.policy.constraints,
                    earliestDelay = delay,
                ),
            )
            registration.trackedActivation.value = true
        } catch (failure: Throwable) {
            registration.trackedActivation.value = false
            emitScheduleFailed(registration.name, failure.messageOrString())
            emitPassCompleted(
                storeName = registration.name,
                pendingIntents = derived.pendingIntents,
                deadLetters = deadLetters,
            )
            return DrainPassOutcome.Remaining(
                pendingIntents = derived.pendingIntents,
                scheduledDelay = null,
            )
        }
        eventSink.tryEmit(
            DrainActivationScheduled(
                storeName = registration.name,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
                delayMillis = delay.inWholeMilliseconds,
            ),
        )
        emitPassCompleted(
            storeName = registration.name,
            pendingIntents = derived.pendingIntents,
            deadLetters = deadLetters,
        )
        return DrainPassOutcome.Remaining(
            pendingIntents = derived.pendingIntents,
            scheduledDelay = delay,
        )
    }

    /**
     * Drains again while a drain finishes writes that were queued when the pass started. After a
     * failed write, one drain sends only that write's key in its namespace, even when the write
     * succeeds. The other keys need another drain, and a scheduled follow-up can't run it on iOS
     * while the app is in the foreground.
     *
     * With [overrideBackoff], the next drain also tries to resolve a conflict that a drain found.
     * It doesn't if that would push another write that already failed, or fetch for another
     * unresolved conflict again. Every other repeat respects retry backoff.
     */
    private suspend fun drainWhileProgressing(
        registration: DrainRegistration,
        overrideBackoff: Boolean,
    ) {
        val initial = registration.store.pendingWrites()
        val queuedAtStart = initial.mapTo(mutableSetOf()) { intent -> intent.mutationId }
        val seenConflicts =
            initial.filter { intent -> intent.isInConflict() }
                .mapTo(mutableSetOf()) { intent -> intent.mutationId }
        var ignoreBackoff = overrideBackoff
        do {
            registration.store.drain(overrideBackoff = ignoreBackoff)
            // Don't start another push after background time expired.
            coroutineContext.ensureActive()
            val pending = registration.store.pendingWrites()
            val newConflicts =
                pending.filter { intent ->
                    intent.isInConflict() && seenConflicts.add(intent.mutationId)
                }
            val waitsForBackoff =
                pending.any { intent ->
                    intent !in newConflicts && intent.attempt > 0 &&
                        (intent.state == MutationPendingState.PENDING || intent.isInConflict())
                }
            ignoreBackoff = overrideBackoff && newConflicts.isNotEmpty() && !waitsForBackoff
            // Compares ids and not sizes, because a write can be queued during the pass.
            val pendingIds = pending.mapTo(mutableSetOf()) { intent -> intent.mutationId }
            val finishedAWrite = queuedAtStart.retainAll(pendingIds)
        } while (
            registration.isCurrent() && pending.isNotEmpty() && (ignoreBackoff || finishedAWrite)
        )
    }

    private fun PendingIntent.isInConflict(): Boolean = state == MutationPendingState.REFRESHING

    private fun DrainRegistration.isCurrent(): Boolean = registry.get(name)?.epoch == epoch

    private fun persistSafetyActivation(registration: DrainRegistration) {
        try {
            scheduler.schedule(
                DrainRequest(
                    storeName = registration.name,
                    constraints = registration.policy.constraints,
                    earliestDelay = registration.policy.backoff.maxDelay,
                ),
            )
            registration.trackedActivation.value = true
        } catch (failure: Throwable) {
            registration.trackedActivation.value = false
            emitScheduleFailed(registration.name, failure.messageOrString())
        }
    }

    private fun requireRegistrationForWatch(name: String): DrainRegistration {
        check(!registry.isClosed) { "Drain coordinator is closed." }
        registry.get(name)?.let { return it }
        check(!registry.isClosed) { "Drain coordinator is closed." }
        throw IllegalArgumentException("Drain registration name is not registered: $name")
    }

    private fun scheduleZero(registration: DrainRegistration) {
        try {
            scheduler.schedule(
                DrainRequest(
                    storeName = registration.name,
                    constraints = registration.policy.constraints,
                    earliestDelay = Duration.ZERO,
                ),
            )
            registration.trackedActivation.value = true
        } catch (failure: Throwable) {
            registration.trackedActivation.value = false
            emitScheduleFailed(registration.name, failure.messageOrString())
            return
        }
        eventSink.tryEmit(
            DrainActivationScheduled(
                storeName = registration.name,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
                delayMillis = 0L,
            ),
        )
    }

    private fun emitActivationStarted(storeName: String) {
        eventSink.tryEmit(
            DrainActivationStarted(
                storeName = storeName,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
            ),
        )
    }

    private fun emitActivationCancelled(storeName: String) {
        eventSink.tryEmit(
            DrainActivationCancelled(
                storeName = storeName,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
            ),
        )
    }

    private fun emitPassCompleted(
        storeName: String,
        pendingIntents: Int,
        deadLetters: Int,
    ) {
        eventSink.tryEmit(
            DrainPassCompleted(
                storeName = storeName,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
                pendingIntents = pendingIntents,
                deadLetters = deadLetters,
            ),
        )
    }

    private fun emitPassFailed(
        storeName: String,
        message: String,
    ) {
        eventSink.tryEmit(
            DrainPassFailed(
                storeName = storeName,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
                message = message,
            ),
        )
    }

    private fun emitScheduleFailed(
        storeName: String,
        message: String,
    ) {
        eventSink.tryEmit(
            DrainScheduleFailed(
                storeName = storeName,
                occurredAtEpochMillis = wallClock.nowEpochMillis(),
                message = message,
            ),
        )
    }
}

private data class ReconnectSignals(
    val online: Boolean,
    val foreground: Boolean,
) {
    val canDrain: Boolean get() = online && foreground

    fun withOnline(value: Boolean): ReconnectSignals = copy(online = value)

    fun withForeground(value: Boolean): ReconnectSignals = copy(foreground = value)
}

/**
 * Creates a coordinator, attaches it to [scheduler], and uses [wallClock] to timestamp advisory
 * events. The default clock reads system time. [passProtection] asks the platform to keep the
 * process running during each pass. With the default `null`, no request is made.
 */
@ExperimentalStoreApi
public fun mutationDrainCoordinator(
    scheduler: DrainScheduler,
    wallClock: WallClock = DrainSystemWallClock,
    passProtection: DrainPassProtection? = null,
): MutationDrainCoordinator {
    val coordinator =
        MutationDrainCoordinator(
            scheduler = scheduler,
            wallClock = wallClock,
            passProtection = passProtection,
        )
    scheduler.attach(coordinator)
    return coordinator
}

private fun Throwable.messageOrString(): String = message ?: toString()
