@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5.mutations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.mobilenativefoundation.store.store5.Clear
import org.mobilenativefoundation.store.store5.MutableStore
import org.mobilenativefoundation.store.store5.StoreReadRequest
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store.store5.StoreWriteRequest
import org.mobilenativefoundation.store.store5.StoreWriteResponse
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.interop.store5.asStore5Store
import org.mobilenativefoundation.store6.mutations.MutationAttempted
import org.mobilenativefoundation.store6.mutations.MutationConflictObserved
import org.mobilenativefoundation.store6.mutations.MutationEvent
import org.mobilenativefoundation.store6.mutations.MutationFailed
import org.mobilenativefoundation.store6.mutations.MutationParked
import org.mobilenativefoundation.store6.mutations.MutationPendingState
import org.mobilenativefoundation.store6.mutations.MutationRetired
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.PendingIntent
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import org.mobilenativefoundation.store.core5.ExperimentalStoreApi as ExperimentalStore5Api

/**
 * Returns a Store 5 view of this store that can also write, so that code written for a Store 5
 * [MutableStore] can use Store 6.
 *
 * Reads work as described for [asStore5Store], with one addition. If the key has unsent writes, a read
 * first tries to send them, unless this view already sends a write in the same namespace. The read then
 * continues, also if sending failed.
 *
 * `write` queues the value with [MutationStore.mutate], sends it with [MutationStore.drain], and
 * returns when the server answered:
 *
 * - After the server accepted the write, the response is [StoreWriteResponse.Success.Untyped] with the
 *   value that the store then has for the key. This is the value of the server's acknowledgement unless
 *   another write or fetch replaced it. If the store has no value, it is the value of the request.
 * - If sending or saving failed, the response is an error. The write stays in the queue, reads show its
 *   value, and the next read or write of the key tries again.
 * - If the server refused the write with a
 *   [MutationRejectedException][org.mobilenativefoundation.store6.mutations.MutationRejectedException],
 *   the response is an error. The write moves to [MutationStore.deadLetters], and reads show the
 *   earlier value again.
 * - If the server reported a conflict and its own value won, the response is an error.
 *
 * Writes differ from Store 5 as follows:
 *
 * - The source of truth receives the value after the server accepted it. Until then, only reads
 *   through this store show the value. Store 5 saves it first.
 * - After the store starts to send a write, it sends no write of another key in the same namespace until
 *   the first one is accepted or refused. A blocked `write` therefore first tries to send all queued
 *   writes of this store. If the other write did not fail, `write` then tries again for up to 255
 *   milliseconds, plus the time that sending takes. After that, its response is an error, and the write
 *   stays in the queue.
 * - Each write is sent. Store 5 sends only the newest value if several writes of a key wait.
 * - If [MutationServer.push][org.mobilenativefoundation.store6.mutations.MutationServer.push] throws, the
 *   response is a [StoreWriteResponse.Error.Message], because the queue keeps only the first line of the
 *   message and not the exception. A timeout inside `push` is a [StoreWriteResponse.Error.Exception].
 * - The success callbacks of a request run only if its own `write` succeeds. Store 5 also runs them
 *   when a later call sends the write. An exception that a callback throws reaches the caller of
 *   `write`. Store 5 only logs it.
 * - `clear` removes the saved value but keeps unsent writes of the key, which Store 5 loses. As in
 *   Store 5, a cast to [Clear.All] gives a `clear` for all keys. In this view, it keeps unsent writes too.
 * - If `push` itself writes to this view, that write is only queued, and its response is an error. This
 *   works only for a `push` that this view started. In a `push` that other code started with
 *   [MutationStore.drain], a write to this view never returns, and a read of the key that is sent may
 *   never return.
 *
 * Create one view of each store and share it. The writes of one view take turns in each namespace. With
 * several views, the response of a `write` can in rare cases say that the write is still queued although
 * nothing failed.
 *
 * The view owns nothing, so close this store when neither side needs it.
 *
 * @param replace the mutator that replaces the whole value with its argument. Register it with
 * [upsert][org.mobilenativefoundation.store6.mutations.MutatorRegistryBuilder.upsert] in the registry
 * of this store.
 * @param toStoreKey maps a Store 5 key to the key of this store. Equal keys must map to keys with the
 * same namespace and canonical id.
 */
@ExperimentalStoreApi
@ExperimentalStore5Api
public fun <Key : Any, K : StoreKey, V : Any> MutationStore<K, V>.asStore5MutableStore(
    replace: MutatorRef<K, V, V>,
    toStoreKey: (Key) -> K,
): MutableStore<Key, V> = Store5MutableView(this, replace, toStoreKey)

@OptIn(ExperimentalStore5Api::class)
private class Store5MutableView<Key : Any, K : StoreKey, V : Any>(
    private val store: MutationStore<K, V>,
    private val replace: MutatorRef<K, V, V>,
    private val toStoreKey: (Key) -> K,
) : MutableStore<Key, V>,
    Clear.All {
    private val reads = store.asStore5Store(toStoreKey)
    private val turns = MutableStateFlow(emptyMap<String, Mutex>())

    override fun <Response : Any> stream(request: StoreReadRequest<Key>): Flow<StoreReadResponse<V>> =
        flow {
            val key = toStoreKey(request.key)
            // The write stays queued if this fails, and the read below reports a store that is broken.
            failureOf {
                if (store.pending(key).isNotEmpty()) sending(key, waitForTurn = false) { store.drain(key) }
            }
            emitAll(reads.stream(request))
        }

    override fun <Response : Any> stream(
        requestStream: Flow<StoreWriteRequest<Key, V, Response>>,
    ): Flow<StoreWriteResponse> = requestStream.map { write(it) }

    override suspend fun <Response : Any> write(request: StoreWriteRequest<Key, V, Response>): StoreWriteResponse {
        var response: StoreWriteResponse? = null
        val failure = failureOf { response = send(toStoreKey(request.key), request.value) }
        val result = response ?: StoreWriteResponse.Error.Exception(checkNotNull(failure))
        if (result is StoreWriteResponse.Success) {
            request.onCompletions?.forEach { it.onSuccess(result) }
        }
        return result
    }

    override suspend fun clear(key: Key) {
        store.clear(toStoreKey(key))
    }

    /** [MutableStore] does not declare this, but code can cast a store of Store 5 to [Clear.All]. */
    override suspend fun clear() {
        store.clearAll()
    }

    private suspend fun send(
        key: K,
        value: V,
    ): StoreWriteResponse =
        coroutineScope {
            val progress = SendProgress()
            // The store drops events if a collector is slow. This one does not wait for a dispatcher.
            val observer =
                launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    store.events.collect { progress.record(it) }
                }
            try {
                val id = store.mutate(key, replace, value)
                val queued = store.pending(key)
                val failure = failureOf { sending(key, waitForTurn = true) { sendQueued(key, id) } }
                response(key, value, id, queued, progress, failure)
            } finally {
                observer.cancel()
            }
        }

    /**
     * Runs [drain] for [key] unless this coroutine belongs to a send of this view. The server code then
     * writes to or reads from the view, and [drain] would wait for the send that waits for it.
     *
     * The store sends the writes of a namespace one after the other. Sends of this view therefore take turns,
     * so that one does not find the namespace in use by another. Without [waitForTurn], nothing is sent if
     * it is not the turn of the caller. A read uses that, because many slow sends can be before it.
     */
    private suspend fun sending(
        key: K,
        waitForTurn: Boolean,
        drain: suspend () -> Unit,
    ) {
        val outer = currentCoroutineContext()[Sending]
        if (outer?.isFor(store) == true) return
        val namespace = key.namespace.value
        val turns = turns.updateAndGet { if (namespace in it) it else it + (namespace to Mutex()) }
        val turn = turns.getValue(namespace)
        if (waitForTurn) turn.lock() else if (!turn.tryLock()) return
        try {
            withContext(Sending(store, outer)) { drain() }
        } finally {
            turn.unlock()
        }
    }

    /** Sends the queued writes of [key] up to write [id], until an attempt fails or nothing more can be sent. */
    private suspend fun sendQueued(
        key: K,
        id: String,
    ) {
        var passes = 0
        var blockedPasses = 0
        while (passes < MAX_PASSES) {
            val before = store.pending(key)
            if (before.none { it.mutationId == id }) return
            store.drain(key)
            // A write in conflict looks unchanged after it conflicts again, but it is never blocked.
            val inConflict = before.first().state == MutationPendingState.REFRESHING
            if (!inConflict && isUnchanged(key, before.first())) {
                // A write of another key blocks this one.
                val tried = triedWritesOfOtherKeys(key)
                if (blockedPasses > 0 && tried.any { !it.isAccepted() }) return
                // If the store cannot save an accepted write, each further pass would try that again.
                if (blockedPasses == 0 || tried.isEmpty()) store.drain(overrideBackoff = blockedPasses == 0)
                blockedPasses += 1
                // That pass can leave the writes that waited for the other one to the next pass. Other
                // code can also still hold the namespace for a moment after its write left the queue.
                if (isUnchanged(key, before.first())) {
                    if (blockedPasses > MAX_PAUSES) return
                    pauseAfterBlockedPass(blockedPasses)
                    continue
                }
            }
            passes += 1
            val pending = store.pending(key)
            if (pending.none { it.mutationId == id }) return
            when (pending.first().state) {
                // The write conflicted. The next pass asks the server for its value and settles the conflict.
                MutationPendingState.REFRESHING -> Unit
                // Another caller sends the write. The next pass waits for that.
                MutationPendingState.INFLIGHT -> Unit
                // An earlier write of this key was sent. The next pass sends the one after it.
                MutationPendingState.PENDING -> if (pending.first().attempt > 0) return
                else -> return
            }
        }
    }

    /** Nothing tells when the namespace is free. That is mostly as soon as other coroutines ran. */
    private suspend fun pauseAfterBlockedPass(blockedPasses: Int) {
        val delays = blockedPasses - YIELDS
        if (delays <= 0) yield() else delay(1L shl (delays - 1))
    }

    private suspend fun isUnchanged(
        key: K,
        oldest: PendingIntent,
    ): Boolean = store.pending(key).firstOrNull()?.isUnchangedSince(oldest) == true

    /**
     * Returns the queued writes of other keys in the namespace of [key] that the store tried to send. If the
     * server redirected [key], its writes are queued under another id than that of [key].
     */
    private suspend fun triedWritesOfOtherKeys(key: K): List<PendingIntent> {
        val own = store.pending(key).firstOrNull() ?: return emptyList()
        return store.pendingWrites().filter {
            it.attempt > 0 && it.namespace == own.namespace && it.canonicalId != own.canonicalId
        }
    }

    /** Returns whether the server accepted this write. It stays queued until the store saved it. */
    private fun PendingIntent.isAccepted(): Boolean =
        state == MutationPendingState.ADOPTING || state == MutationPendingState.APPLYING_EFFECTS

    private fun PendingIntent.isUnchangedSince(before: PendingIntent): Boolean =
        mutationId == before.mutationId && attempt == before.attempt && state == before.state

    private suspend fun response(
        key: K,
        value: V,
        id: String,
        queued: List<PendingIntent>,
        progress: SendProgress,
        failure: Throwable?,
    ): StoreWriteResponse {
        val pending = store.pending(key)
        if (pending.any { it.mutationId == id }) {
            if (failure != null) return StoreWriteResponse.Error.Exception(failure)
            val oldest = pending.first()
            // Without an attempt to send the oldest write, there is no event to wait for.
            val wasTried = queued.none { oldest.isUnchangedSince(it) }
            val reason =
                when {
                    oldest.state == MutationPendingState.REFRESHING -> "$CONFLICT."
                    !wasTried -> null
                    else -> progress.failureOf(oldest.mutationId)
                }
            return StoreWriteResponse.Error.Message(waitingMessage(reason, isOldest = oldest.mutationId == id))
        }
        val outcome = progress.outcomeOf(id)
        val refusal = outcome.refusal ?: store.deadLetters().firstOrNull { it.mutationId == id }?.failure?.message
        return when {
            refusal != null -> StoreWriteResponse.Error.Message(refusal)
            outcome.conflict -> StoreWriteResponse.Error.Message("$CONFLICT, which won.")
            else -> StoreWriteResponse.Success.Untyped(savedValue(key) ?: value)
        }
    }

    private fun waitingMessage(
        reason: String?,
        isOldest: Boolean,
    ): String =
        when {
            reason == null -> "The write is queued behind another write that is not sent yet."
            isOldest -> reason
            else -> "An earlier write of this key failed: $reason"
        }

    private suspend fun savedValue(key: K): V? =
        try {
            store.get(key, Freshness.LocalOnly)
        } catch (_: StoreException) {
            null
        }
}

/** Enough for four conflicts, or for three and one pass of another caller. */
private const val MAX_PASSES = 5

/** The number of pauses after a blocked pass that only let other coroutines run. */
private const val YIELDS = 5

/** The pauses after the first [YIELDS] double from 1 to 128 milliseconds. Together they are 255 ms long. */
private const val MAX_PAUSES = YIELDS + 8

private const val CONFLICT = "The write conflicted with the value on the server"

/** Marks the coroutines that run a send of the view of [store], inside those of [outer]. */
private class Sending(
    private val store: Any,
    private val outer: Sending?,
) : AbstractCoroutineContextElement(Sending) {
    fun isFor(store: Any): Boolean = this.store === store || outer?.isFor(store) == true

    companion object Key : CoroutineContext.Key<Sending>
}

/** What the events of a store say about one write. */
private data class Outcome(
    val failure: String? = null,
    val refusal: String? = null,
    val conflict: Boolean = false,
    val finished: Boolean = false,
)

/** Collects the events of a store by the id of the write. */
private class SendProgress {
    private val outcomes = MutableStateFlow(emptyMap<String, Outcome>())

    fun record(event: MutationEvent) {
        when (event) {
            is MutationFailed -> update(event.mutationId) { it.copy(failure = event.failure.message) }
            is MutationParked -> update(event.mutationId) { it.copy(refusal = event.failure.message) }
            is MutationConflictObserved -> update(event.mutationId) { it.copy(conflict = true) }
            is MutationAttempted -> update(event.mutationId) { it.copy(failure = null, conflict = false) }
            is MutationRetired -> update(event.mutationId) { it.copy(finished = true) }
            else -> Unit
        }
    }

    private fun update(
        id: String,
        change: (Outcome) -> Outcome,
    ) {
        outcomes.update { it + (id to change(it[id] ?: Outcome())) }
    }

    /** Returns what is known about write [id], which is no longer queued. */
    suspend fun outcomeOf(id: String): Outcome = await(id) { it.finished || it.refusal != null }

    /** Returns the failure of the last attempt to send write [id], which is still queued. */
    suspend fun failureOf(id: String): String? = await(id) { it.failure != null }.failure

    /** An event can arrive after the call that caused it returned. The store can also drop it. */
    private suspend fun await(
        id: String,
        isKnown: (Outcome) -> Boolean,
    ): Outcome {
        withTimeoutOrNull(EVENT_TIMEOUT_MILLIS) {
            outcomes.first { all -> all[id]?.let(isKnown) ?: false }
        }
        return outcomes.value[id] ?: Outcome()
    }

    private companion object {
        const val EVENT_TIMEOUT_MILLIS = 250L
    }
}

/**
 * Runs [block] and returns its failure, or `null`. A cancellation of the caller is thrown. A timeout
 * inside [block], for example in the code that sends a write, is a failure like any other.
 */
private suspend fun failureOf(block: suspend () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
        failure
    }
