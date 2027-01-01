@file:OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class)

package org.mobilenativefoundation.store6.swift

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.mutations.MutationAbsentAck
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationConflictResolution
import org.mobilenativefoundation.store6.mutations.MutationFailureKind
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRejectedException
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * One open database, with its fetches and its queue. A reset replaces it.
 *
 * Its state belongs to [state], which runs one coroutine at a time. The Kotlin store calls the
 * functions of [AppFunctions] on other threads.
 */
internal class OpenStore private constructor(
    private val delegate: StoreDelegate,
    private val streams: Streams,
    private val state: CoroutineDispatcher,
    private val driver: SqlDriver,
) : AppFunctions {
    private val job = SupervisorJob()
    private val storeJob = SupervisorJob()

    /** Everything that this class does runs here. */
    val scope = CoroutineScope(job + state)
    private val database = Database(driver, delegate, this, CoroutineScope(storeJob + Dispatchers.Default))

    @Volatile
    private var content = Content(emptyMap(), emptyMap(), emptyList(), emptyList(), commit = -1)

    /** The keys that have no value on the server, as far as the store knows. */
    @Volatile
    private var missing = emptySet<String>()

    /** The fetches that run. The Kotlin store saves their answers on other threads. */
    @Volatile
    private var fetches = emptyMap<String, Fetch>()
    private val fetchErrors = mutableMapOf<String, FetchError>()

    /**
     * The changes that the app has sent, by the id of the write, until their answers are saved. The Kotlin
     * store does that on other threads.
     */
    @Volatile
    private var pushes = emptyMap<String, Push>()
    private var storageFailure: EngineFailure? = null
    private val projections = mutableMapOf<String, Projection>()

    /** The writes that deleted the value on the server, until the database shows that. */
    private val deletions = mutableSetOf<String>()
    private val loading = Mutex()
    private val clearing = Mutex()
    private val mutating = Mutex()
    private val pushing = Mutex()

    /** Tells the automatic pushes that there can be another write that the store can send. */
    private val newWrites = Channel<Unit>(Channel.CONFLATED)

    /** Tells the automatic pushes to try again now. */
    private val wakeUps = Channel<Unit>(Channel.CONFLATED)

    /** How often `push` has thrown an error, and how often it has returned a result. */
    private var pushFailures = 0
    private var pushAnswers = 0

    /** How often `push` has returned a conflict for each write, since the store began to send the queue. */
    private val conflicts = mutableMapOf<String, Int>()

    // Lifetime

    private suspend fun start(pauses: ClosedRange<Duration>?) {
        database.parkUnreadableWrites()
        load()
        for (write in content.pending) {
            if (write.phase == MutationExecutionPhase.UNPREPARED) continue
            pushes += write.id to Push(write.key, isFromEarlierLaunch = true)
        }
        settleAcceptedWrites()
        scope.launch {
            database.commits.collect { commit ->
                try {
                    if (commit > content.commit) load()
                } catch (_: StoreFailure) {
                    // The streams show it.
                }
            }
        }
        if (pauses != null) scope.launch { pushAutomatically(pauses) }
    }

    /** Cancels all requests, and returns when they have ended and the file is closed. */
    suspend fun shutDown() {
        withContext(NonCancellable) {
            job.cancelAndJoin()
            database.closeStore()
            storeJob.cancelAndJoin()
            database.closeDriver()
        }
    }

    /** Call this when the app came to the foreground or the network changed. */
    fun wake() {
        wakeUps.trySend(Unit)
        // A timer stops while the device sleeps.
        streams.values.forEach(::watchAge)
    }

    // Reads

    suspend fun observe(stream: ValueStream) {
        load()
        stream.key = content.newest(stream.key)
        resume(stream.key)
    }

    suspend fun get(
        key: String,
        policy: ReadPolicy,
    ): Any {
        load(key)
        resume(key)
        val current = content.newest(key)
        val value = projected(current)
        if (needsFetch(current, policy)) {
            val fetch = startFetch(current)
            val waits =
                withholds(current, policy) ||
                    policy == ReadPolicy.StaleIfError ||
                    (content.value(current) == null && value == null)
            if (waits) {
                val failure = fetch.result.await()
                load(key)
                val newValue = projected(content.newest(key))
                val hidesFailure = policy == ReadPolicy.StaleIfError && newValue != null
                if (failure != null && !hidesFailure) throw StoreFailure(failure)
                return newValue.orMissing()
            }
        }
        return value.orMissing()
    }

    /** [fetchId] is the fetch whose app function made this call, or 0. */
    suspend fun invalidate(
        key: String,
        fetchId: Long,
    ) {
        load(key)
        markOutdated(content.newest(key), fetchId)
        resume(key)
    }

    /** [fetchId] is the fetch whose app function made this call, or 0. */
    suspend fun invalidateAll(fetchId: Long) {
        fetches.values.forEach { it.markOutdated(fetchId) }
        pushes.values.forEach { it.markOutdated(key = null) }
        database.invalidate(key = null)
        load()
        missing = emptySet()
        for (key in streams.values.map { it.key }.distinct()) refreshOpenStreams(key)
        resume(key = null)
    }

    suspend fun clear(key: String) {
        load(key)
        val current = content.newest(key)
        val fetch = fetches[current]
        fetches -= current
        try {
            clearing.withLock { database.clear(current) }
            // The Kotlin store ignores the answer from now on, but doesn't cancel the app's function.
            fetch?.call?.cancel()
            fetch?.end(null)
            missing -= current
            load(key)
            // The queue can have waited for this value.
            signalNewWrites(current)
        } catch (failure: Throwable) {
            fetch?.end(failureOf(failure))
            throw failure
        } finally {
            refreshOpenStreams(current)
        }
        resume(key)
    }

    private suspend fun markOutdated(
        key: String,
        fetchId: Long = 0,
    ) {
        // The answers that the app is waiting for must not remove the mark that the database gets now.
        fetches[key]?.markOutdated(fetchId)
        pushes.values.forEach { it.markOutdated(key) }
        database.invalidate(key)
        missing -= key
        load()
        // The server's answer to a change can have replaced the key meanwhile.
        val newest = content.newest(key)
        if (newest == key) refreshOpenStreams(key) else markOutdated(newest, fetchId)
    }

    /**
     * Fetches the value again if a stream that isn't idle shows it. If [hidesValue] is false, the streams
     * keep showing the value until the fetch returns, whatever their policy is.
     */
    private fun refreshOpenStreams(
        key: String,
        hidesValue: Boolean = true,
    ) {
        val open = streams.values.filter { it.key == key && !it.isIdle && it.policy != ReadPolicy.LocalOnly }
        if (hidesValue) for (stream in open) stream.waitsForFetch = withholds(key, stream.policy)
        if (open.isNotEmpty()) startFetch(key)
        publish(key)
    }

    /**
     * Starts the idle streams of a key, or of all keys if [key] is null. Also fetches again for a
     * [ReadPolicy.MustBeFresh] stream whose fetch failed.
     */
    private fun resume(key: String?) {
        val current = key?.let(content::newest)
        for (stream in streams.values.toList()) {
            if (stream.key !in content.values || (current != null && current != stream.key)) continue
            val hasFailed = stream.policy == ReadPolicy.MustBeFresh && stream.waitsForFetch && stream.key !in fetches
            if (!stream.isIdle && !hasFailed) continue
            stream.isIdle = false
            stream.waitsForFetch = withholds(stream.key, stream.policy)
            if (needsFetch(stream.key, stream.policy)) startFetch(stream.key)
            publish(stream.key)
        }
    }

    private fun needsFetch(
        key: String,
        policy: ReadPolicy,
    ): Boolean {
        val saved = content.value(key)
        return when (policy) {
            ReadPolicy.LocalOnly -> false
            ReadPolicy.MustBeFresh -> true
            ReadPolicy.CachedOrFetch, ReadPolicy.StaleIfError -> saved == null || saved.isInvalidated
            is ReadPolicy.MaxAge ->
                saved == null || saved.isInvalidated || now() - saved.fetchedAt >= policy.seconds * 1000
        }
    }

    /** Whether the policy hides the saved value until a fetch has succeeded. */
    private fun withholds(
        key: String,
        policy: ReadPolicy,
    ): Boolean =
        when (policy) {
            ReadPolicy.MustBeFresh -> true
            is ReadPolicy.MaxAge -> content.value(key) != null && needsFetch(key, policy)
            else -> false
        }

    /** Applies the pending writes to the server's value. Leaves out a write that can't be applied. */
    private fun projected(key: String): SwiftValue? {
        val saved = content.value(key)?.value
        val writes = content.pending.filter { it.key == key }
        val ids = writes.map { it.id }
        val known = projections[key]
        if (known != null && known.saved === saved && known.writes == ids) return known.value
        val value =
            writes.fold(saved) { value, write ->
                try {
                    write.change.appliedTo(value)
                } catch (_: StoreFailure) {
                    value
                }
            }
        projections[key] = Projection(saved, ids, value)
        return value
    }

    private fun SwiftValue?.orMissing(): Any =
        this?.swift ?: throw StoreFailure(EngineFailureKind.MISSING, "The value does not exist.")

    // State

    /** Brings [content] up to date, with the values of [key] and of all streams. */
    private suspend fun load(key: String? = null) {
        loading.withLock {
            val keys = streams.values.mapTo(mutableSetOf()) { it.key }
            if (key != null) keys += key
            val isCurrent = storageFailure == null && content.commit == database.commits.value
            if (isCurrent && keys.all { content.newest(it) in content.values }) return
            // The database reports each change only once, so a cancellation must not lose the result.
            withContext(NonCancellable) {
                try {
                    val next = database.read(keys, content.values)
                    storageFailure = null
                    accept(next)
                } catch (failure: Throwable) {
                    val engineFailure = failureOf(failure)
                    storageFailure = engineFailure
                    publish()
                    throw StoreFailure(engineFailure)
                }
            }
        }
    }

    private fun accept(next: Content) {
        val unfinished = (next.pending + next.failed).map { it.id }.toSet()
        val finished = content.pending.filterNot { it.id in unfinished }
        content = next
        val pushes = pushes
        for (write in finished) {
            val key = next.newest(write.key)
            fetchErrors -= key
            // An answer that is out of date doesn't tell whether the value exists now.
            val isCurrent = pushes[write.id]?.isOutdated == false
            if (deletions.remove(write.id) && isCurrent) missing += key
        }
        this.pushes = pushes.filterKeys { id -> next.pending.any { it.id == id } }
        missing = missing.filterTo(mutableSetOf()) { next.values[it] == null }
        projections.keys.retainAll(next.values.keys)
        for (stream in streams.values) {
            stream.key = next.newest(stream.key)
            // An accepted write can renew a value that was too old.
            if (stream.waitsForFetch) stream.waitsForFetch = withholds(stream.key, stream.policy)
        }
        for (write in finished) {
            val key = next.newest(write.key)
            // The saved answer can be older than the last `invalidate` or the last fetch.
            if (next.values[key]?.isInvalidated == true) {
                refreshOpenStreams(key, hidesValue = pushes[write.id]?.isInvalidated == true)
            }
        }
        publish()
        streams.pendingWrites.forEach { it.show(pendingWrites) }
        streams.failedWrites.forEach { it.show(failedWrites) }
    }

    val pendingWrites: List<SavedWrite> get() = content.pending

    val failedWrites: List<SavedWrite> get() = content.failed.filterNot { it.isAccepted }

    /**
     * Shows the streams of a key, or all streams if [key] is null, what changed. Starts a fetch if a
     * stream has neither a value nor a reason why there is none.
     */
    private fun publish(key: String? = null) {
        for (stream in streams.values) {
            if (stream.isIdle || (key != null && key != stream.key)) continue
            // The value and the end of its fetch belong together.
            if (fetches[stream.key]?.answer != null) continue
            val next = shown(stream)
            if (next.isUnexplained) {
                startFetch(stream.key)
            } else if (stream.show(next)) {
                watchAge(stream)
            }
        }
    }

    private fun shown(stream: ValueStream): Shown {
        val saved = content.value(stream.key)
        val value = if (stream.waitsForFetch) null else projected(stream.key)
        val isKnown = saved != null || stream.key in missing || stream.policy == ReadPolicy.LocalOnly
        return Shown(
            value = value,
            isMissing = value == null && !stream.waitsForFetch && isKnown,
            isFetching = stream.key in fetches,
            hasPendingWrites = content.pending.any { it.key == stream.key },
            fetchedAt = saved?.fetchedAt,
            failure = storageFailure ?: fetchErrors[stream.key]?.failure,
        )
    }

    /**
     * Fetches again when the value of a [ReadPolicy.MaxAge] stream reaches the limit. After a failed
     * fetch, the time counts from the failure.
     */
    private fun watchAge(stream: ValueStream) {
        stream.expiry?.cancel()
        val policy = stream.policy as? ReadPolicy.MaxAge ?: return
        if (stream.isIdle || stream.key in fetches) return
        val saved = content.value(stream.key).takeUnless { stream.waitsForFetch }
        val start = saved?.fetchedAt ?: fetchErrors[stream.key]?.time ?: return
        val due = start + maxOf(policy.seconds, 1.0) * 1000
        stream.expiry =
            scope.launch {
                delay((due - now()).toLong())
                if (!needsFetch(stream.key, policy)) return@launch watchAge(stream)
                stream.waitsForFetch = withholds(stream.key, policy)
                startFetch(stream.key)
                publish(stream.key)
            }
    }

    // Fetches

    /**
     * Starts a fetch if none is running. If the value was invalidated after the running one began, another
     * one starts when that one has ended.
     */
    private fun startFetch(key: String): Fetch {
        val running = fetches[key] ?: return Fetch(job).also { run(key, it) }
        if (!running.isOutdated) return running
        return running.next ?: Fetch(job).also { running.next = it }
    }

    private fun run(
        key: String,
        fetch: Fetch,
    ) {
        fetches += key to fetch
        publish(key)
        scope.launch {
            // A clear that is running would end the fetch.
            clearing.withLock {}
            if (fetches[key] !== fetch) return@launch
            // The server can have replaced the key meanwhile.
            if (content.newest(key) != key) return@launch startOver(key, fetch)
            val failure =
                try {
                    database.fetch(key)
                    null
                } catch (failure: Throwable) {
                    currentCoroutineContext().ensureActive()
                    failureOf(failure).takeUnless { it.kind == EngineFailureKind.MISSING }
                }
            finish(key, fetch, failure)
        }
    }

    /** Gets the value with another fetch, under its newest key. [fetch] ends when that one ends. */
    private fun startOver(
        key: String,
        fetch: Fetch,
    ) {
        fetches -= key
        val other = startFetch(content.newest(key))
        scope.launch { fetch.end(other.result.await()) }
    }

    /** Follows a fetch that the queue started after a conflict. Returns null for any other fetch. */
    private fun follow(
        key: String,
        fetchJob: Job,
    ): Fetch? {
        if (content.pending.none { it.key == key && it.phase == MutationExecutionPhase.REFRESH_REQUIRED }) return null
        val fetch = Fetch(job).apply { isForQueue = true }
        fetches += key to fetch
        publish(key)
        fetchJob.invokeOnCompletion { scope.launch { finish(key, fetch) } }
        return fetch
    }

    private suspend fun finish(
        key: String,
        fetch: Fetch,
        readFailure: EngineFailure? = null,
    ) {
        // The queue can ask the app again while this fetch comes to its end.
        val request = fetch.request
        request?.job?.join()
        if (fetches[key] !== fetch) return
        val fetchFailure = readFailure ?: fetch.failure
        var isDropped = false
        val failure =
            try {
                val confirmed = request?.value?.takeIf { fetch.answer == FetchAnswer.NotModified }
                if (fetchFailure == null && confirmed != null) database.confirm(key, confirmed)
                load(key)
                val newest = content.newest(key)
                if (newest != key && fetchFailure == null && fetch.answer is FetchAnswer.Value) {
                    // The server replaced the key meanwhile, so nothing reads the value that this fetch saved.
                    database.invalidate(newest)
                    load(newest)
                    refreshOpenStreams(newest, hidesValue = false)
                }
                val answered =
                    if (fetchFailure == null) {
                        request
                    } else {
                        // A value that was saved after the last request is newer than the earlier answer.
                        fetch.earlierRequest.takeIf { content.values[key]?.value == request?.savedBefore }
                    }
                isDropped = newest == key && answered?.hasAnswer == true && hasDropped(key, answered)
                if (isDropped) {
                    database.invalidate(key)
                    missing -= key
                    load(key)
                }
                fetchFailure ?: decodingFailure(key)
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                failureOf(failure)
            }
        if (fetches[key] !== fetch) return
        if (fetch.request !== request) return finish(key, fetch)
        if (failure == null && !isDropped && isOverwritten(key, fetch)) return startOver(key, fetch)
        fetches -= key
        if (failure == null) {
            fetchErrors -= key
            val isMissing = fetch.answer == FetchAnswer.Missing && content.values[key] == null
            if (isMissing && !fetch.isOutdated) missing += key
            for (stream in streams.values) {
                if (stream.key == key) stream.waitsForFetch = fetch.isOutdated && withholds(key, stream.policy)
            }
            // The queue can have given up on this value before.
            if (!fetch.isForQueue) signalNewWrites(key)
        } else {
            fetchErrors[key] = FetchError(failure, now())
        }
        val next = fetch.next
        when {
            next != null -> run(key, next)
            // The reads that wait for this fetch end now. Otherwise fast changes could keep them waiting.
            isDropped && failure == null -> refreshOpenStreams(content.newest(key), hidesValue = false)
            else -> publish(key)
        }
        fetch.result.complete(failure)
    }

    /**
     * Whether the Kotlin store ignored the answer to [request], so that the saved value seems to be up to
     * date. It does that if the server accepted a change after the app was asked. The answer can be newer.
     */
    private fun hasDropped(
        key: String,
        request: FetchRequest,
    ): Boolean {
        val saved = content.values[key] ?: return request.value != null && key in missing
        return !saved.isInvalidated && saved.value != request.value
    }

    /** Whether the store has saved an answer to a change that is out of date after the fetched value. */
    private fun isOverwritten(
        key: String,
        fetch: Fetch,
    ): Boolean {
        val newest = content.newest(key)
        val saved = content.values[newest] ?: return fetch.answer is FetchAnswer.Value && newest !in missing
        return saved.isInvalidated && !fetch.isOutdated
    }

    /** Returns a failure if the app can't decode the JSON that it encoded for the server's value. */
    private fun decodingFailure(key: String): EngineFailure? {
        val saved = content.values[content.newest(key)]
        if (saved == null || saved.isReadable) return null
        val message = "The app can't decode the fetched value from its own JSON."
        return EngineFailure(EngineFailureKind.STORAGE, message, null)
    }

    override suspend fun fetch(
        key: SwiftKey,
        etag: String?,
    ): FetcherResult<SwiftValue> {
        val fetchJob = currentCoroutineContext().job
        val (answer, value) =
            withContext(state) {
                load(key.json)
                // Nothing may suspend between these two calls. Otherwise the fetch can end first.
                val fetch = fetches[key.json] ?: follow(key.json, fetchJob)
                val request = FetchRequest(fetchJob).also { fetch?.start(it) }
                val saved = content.values[key.json]?.value
                request.savedBefore = saved
                val answer =
                    callApp<FetchAnswer>({ fetch?.call = it }) { delegate.fetch(key.json, etag, request.id, it) }
                // Without an ETag, the store has no value that the server could have confirmed.
                val result = if (answer == FetchAnswer.NotModified && etag == null) FetchAnswer.Missing else answer
                val value =
                    when (result) {
                        is FetchAnswer.Value -> SwiftValue.ofSwift(result.value, delegate)
                        FetchAnswer.NotModified -> saved
                        else -> null
                    }
                fetch?.answer = result
                request.value = value
                if (result !is FetchAnswer.Failed) {
                    request.hasAnswer = true
                    pushes.values.forEach { it.noteFetch(key.json, hasFound = result != FetchAnswer.Missing) }
                }
                result to value
            }
        return when (answer) {
            // Encoding fails here, and not in the transaction that saves the value.
            is FetchAnswer.Value -> FetcherResult.Success(checkNotNull(value).also { it.json }, answer.etag)
            FetchAnswer.NotModified -> FetcherResult.NotModified(null)
            FetchAnswer.Missing -> FetcherResult.Deleted
            is FetchAnswer.Failed -> throw StoreFailure(answer.failure)
        }
    }

    override fun isOutdated(
        key: String,
        value: SwiftValue,
    ): Boolean {
        val request = fetches[key]?.request
        val push = pushes.values.firstOrNull { it.acceptedKey == key }
        return when {
            request?.value === value -> request.isOutdated
            push != null -> push.isOutdated
            // Nobody knows how old this answer is. The store noted it before the app ended, or the server
            // replaced the key just before the app was asked, or the queue has asked the app again.
            else -> true
        }
    }

    override fun onFetchFailed(
        key: StoreKey,
        error: StoreError,
        duration: Duration,
    ) {
        val cause =
            when (error) {
                is StoreError.Fetch -> error.cause
                is StoreError.Persistence -> error.cause
                is StoreError.Conversion -> error.cause
                else -> null
            }
        val failure = failureOf(StoreResults.exception(error, cause))
        scope.launch { fetches[key.canonicalId()]?.failure = failure }
    }

    /** Calls a function of the app. If this is cancelled, it cancels the function and waits for its end. */
    private suspend fun <Answer : Any> callApp(
        onStart: (Cancellation) -> Unit = {},
        start: (answer: (Answer) -> Unit) -> Cancellation,
    ): Answer {
        val answer = CompletableDeferred<Answer>()
        val call = start { answer.complete(it) }
        onStart(call)
        try {
            return answer.await()
        } catch (cancellation: CancellationException) {
            call.cancel()
            withContext(NonCancellable) { answer.await() }
            throw cancellation
        }
    }

    // Writes

    suspend fun mutate(
        key: String,
        change: Any,
        json: String,
    ) {
        withContext(NonCancellable) {
            mutating.withLock {
                load(key)
                resume(key)
                val current = content.newest(key)
                val value = projected(current)
                val write = SwiftChange(delegate, startedFromValue = value != null, current, change, json)
                // Fails if the change doesn't fit the value or if the store can't save the result.
                write.appliedTo(value)?.json
                database.mutate(current, write)
                try {
                    load()
                } catch (_: StoreFailure) {
                    // The change is saved. An app that repeats a failed call would save it twice.
                }
            }
        }
        newWrites.trySend(Unit)
    }

    suspend fun retry(id: String) {
        val write = failedWrite(id) ?: return
        if (!delegate.canDecodeKey(write.key) || write.change.swift == null) {
            throw StoreFailure(EngineFailureKind.STORAGE, UNREADABLE_CHANGE)
        }
        mutating.withLock { database.requeue(id) }
        load()
        newWrites.trySend(Unit)
    }

    suspend fun discard(id: String) {
        val write = failedWrite(id) ?: return
        if (database.mayBeAccepted(id)) markOutdated(write.key)
        database.discard(id)
        load()
    }

    /**
     * Returns the failed write with this ID, or null if there is none. The database contains it a moment
     * before the Kotlin store can retry or discard it, so this waits until the Kotlin store knows it.
     */
    private suspend fun failedWrite(id: String): SavedWrite? {
        load()
        while (true) {
            val write = failedWrites.find { it.id == id } ?: return null
            if (database.isDeadLetter(id)) return write
            delay(1.milliseconds)
            load()
        }
    }

    /** Sends the pending writes. Returns whether none is left. */
    suspend fun pushPendingWrites(): Boolean {
        val queue =
            try {
                sendPendingWrites()
            } catch (failure: Throwable) {
                // This can have fetched a value that the automatic pushes wait for.
                newWrites.trySend(Unit)
                throw failure
            }
        // This ends the pause after an earlier failure, so that the next write doesn't wait for it.
        if (queue != Queue.BLOCKED) wakeUps.trySend(Unit)
        return queue == Queue.EMPTY
    }

    private suspend fun sendPendingWrites(): Queue {
        pushing.withLock {
            conflicts.clear()
            load()
            val failedKeys = mutableSetOf<String>()
            var tries = 0
            while (true) {
                // The database contains a new change a moment before the Kotlin store can send it.
                val before = mutating.withLock { content.pending.map { it.id } }
                val answersBefore = pushAnswers
                val failuresBefore = pushFailures
                database.drain()
                load()
                settleAcceptedWrites()
                val pending = content.pending.map { it.id }
                when {
                    pending.isEmpty() -> return Queue.EMPTY
                    pushFailures > failuresBefore -> return Queue.BLOCKED
                    pending.any { conflicts.getOrElse(it) { 0 } >= CONFLICT_LIMIT } -> return Queue.BLOCKED
                    pushAnswers > answersBefore || !pending.containsAll(before) -> tries = 0
                    // The store couldn't fetch the server's value after a conflict.
                    content.pending.any { it.phase == MutationExecutionPhase.REFRESH_REQUIRED } -> return Queue.BLOCKED
                    // A change arrived after the store had looked for changes to send.
                    !before.containsAll(pending) -> continue
                    // The app can clear a value before the store has sent the change.
                    ++tries > TRY_LIMIT || !fetchMissingValues(failedKeys) -> return Queue.WAITS_FOR_VALUES
                }
            }
        }
    }

    /**
     * Fetches the values that pending writes wait for. Returns whether the store should try again to send
     * the queue. Doesn't fetch the values of [failedKeys] again, and adds each key whose fetch fails.
     */
    private suspend fun fetchMissingValues(failedKeys: MutableSet<String>): Boolean {
        var canContinue = false
        for (key in content.pending.filter { it.change.startedFromValue }.map { it.key }.distinct()) {
            load(key)
            // Another reader can have fetched the value just now.
            val isKnown = content.value(key) != null || key in missing
            when {
                isKnown -> canContinue = true
                key in failedKeys -> continue
                startFetch(key).apply { isForQueue = true }.result.await() == null -> canContinue = true
                else -> failedKeys += key
            }
        }
        return canContinue
    }

    /** Lets the automatic pushes look at the queue again if it has writes of this key. */
    private fun signalNewWrites(key: String) {
        if (content.pending.any { it.key == key }) newWrites.trySend(Unit)
    }

    /**
     * Finishes the writes that the server accepted with an answer that the store can't use. The next
     * fetch gets the value.
     */
    private suspend fun settleAcceptedWrites() {
        for (write in content.failed.filter { it.isAccepted }) {
            markOutdated(write.key)
            database.discard(write.id)
        }
        load()
    }

    private suspend fun pushAutomatically(pauses: ClosedRange<Duration>) {
        var pause = pauses.start
        while (true) {
            // What happened before now needs no other try.
            newWrites.tryReceive()
            wakeUps.tryReceive()
            // The system would suspend the app during a push if the app moved to the background.
            val activity = delegate.beginActivity()
            val queue =
                try {
                    sendPendingWrites()
                } catch (_: Throwable) {
                    currentCoroutineContext().ensureActive()
                    Queue.BLOCKED
                } finally {
                    activity.cancel()
                }
            val signal =
                withTimeoutOrNull(if (queue == Queue.EMPTY) Duration.INFINITE else pause) {
                    select {
                        wakeUps.onReceive {}
                        if (queue != Queue.BLOCKED) newWrites.onReceive {}
                    }
                }
            pause = if (signal == null) minOf(pause * 2, pauses.endInclusive) else pauses.start
        }
    }

    override suspend fun push(request: MutationPush<SwiftKey, SwiftValue>): MutationAck<SwiftKey, SwiftValue> {
        val base = request.base.orNull()
        val etag = request.baseMeta?.etag
        val answer =
            withContext(state) {
                load()
                val write = content.pending.first { it.id == request.mutationId }
                val engineRequest =
                    EngineRequest(
                        key = request.key.json,
                        change = write.change.decoded(),
                        base = base?.swift,
                        value = request.mine.orNull()?.swift,
                        etag = etag,
                        idempotencyKey = request.idempotencyKey,
                        attempt = write.failedAttempts + 1,
                    )
                // If the app sends a change again after an error, the server can have accepted it before.
                val push = pushes[write.id] ?: Push(request.key.json).also { pushes += write.id to it }
                callApp<PushAnswer> { delegate.push(engineRequest, it) }.also { answer ->
                    if (answer is PushAnswer.Failed) pushFailures++ else pushAnswers++
                    if (answer is PushAnswer.Saved) push.acceptedKey = content.newest(answer.key?.json ?: push.key)
                    if (answer == PushAnswer.Deleted) deletions += write.id
                    if (answer == PushAnswer.Conflict) {
                        conflicts[write.id] = (conflicts[write.id] ?: 0) + 1
                        pushes -= write.id
                    }
                }
            }
        return when (answer) {
            is PushAnswer.Saved -> {
                val key = answer.key
                val value =
                    if (key != null && key.json == null) {
                        SwiftValue.unusable(key, delegate)
                    } else {
                        SwiftValue.ofSwift(answer.value, delegate)
                    }
                MutationPresentAck(value, answer.etag, key?.json?.takeIf { it != request.key.json }?.let(::SwiftKey))
            }
            PushAnswer.Deleted -> MutationAbsentAck(null)
            PushAnswer.Conflict -> {
                val conflict = StoreResults.conflict(BaseMeta(base, etag), "The server's value has changed.")
                throw StoreResults.exception(conflict)
            }
            is PushAnswer.Rejected -> throw MutationRejectedException(answer.reason)
            is PushAnswer.Failed -> throw StoreFailure(answer.failure)
        }
    }

    /** Swift apps have no function for this. A server that remembers requests decides itself how long. */
    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(request.retiredThroughSequence)

    override fun project(
        change: SwiftChange,
        value: SwiftValue?,
    ): MutationPresence<SwiftValue>? {
        val current = value?.takeIf { it.swift != null }
        // The app cleared the value, or this version of the app can't decode it.
        if (current == null && change.startedFromValue && content.newest(change.key) !in missing) return null
        return presence(change.appliedTo(current))
    }

    override fun resolveConflict(serverValue: SwiftValue?): MutationConflictResolution<SwiftValue> {
        val write = content.pending.first { it.phase == MutationExecutionPhase.REFRESH_REQUIRED }
        val result = write.change.appliedTo(serverValue?.takeIf { it.swift != null })
        return if (result == serverValue) {
            MutationConflictResolution.ServerWins
        } else {
            MutationConflictResolution.Retry(presence(result))
        }
    }

    companion object {
        /** After so many conflicts of one write, the store waits like after a failure. */
        private const val CONFLICT_LIMIT = 5

        /** A push gives up after it has fetched missing values so many times in a row without sending a change. */
        private const val TRY_LIMIT = 5

        /** Opens the database in [directory], or a new one in memory. */
        suspend fun open(
            delegate: StoreDelegate,
            streams: Streams,
            state: CoroutineDispatcher,
            directory: String?,
            pauses: ClosedRange<Duration>?,
        ): OpenStore {
            val store =
                withContext(Dispatchers.Default) {
                    val driver = openDriver(directory)
                    try {
                        OpenStore(delegate, streams, state, driver)
                    } catch (failure: Throwable) {
                        driver.close()
                        throw failure
                    }
                }
            try {
                store.start(pauses)
            } catch (failure: Throwable) {
                store.shutDown()
                throw failure
            }
            return store
        }
    }
}

/** A fetch that runs. */
private class Fetch(
    parent: Job,
) {
    /** The app's function. */
    var call: Cancellation? = null

    /** The last request to the app. */
    @Volatile
    var request: FetchRequest? = null
        private set

    /** The last request before [request] that the app answered without an error. */
    var earlierRequest: FetchRequest? = null
        private set

    /** What the app answered. The store saves it before the fetch ends. */
    var answer: FetchAnswer? = null

    /** Whether the value was invalidated after the app was asked for it, so that the answer can be older. */
    val isOutdated: Boolean
        get() = request?.isOutdated == true

    /** The fetch that starts when this one has ended. */
    var next: Fetch? = null

    /** Why the store couldn't fetch or save the value. */
    var failure: EngineFailure? = null

    /** Whether the queue asked for this fetch. The automatic pushes then need no signal when it ends. */
    var isForQueue = false

    /** Completes with the failure, or with null. */
    val result = CompletableDeferred<EngineFailure?>(parent)

    /** Call this when the Kotlin store asks the app for the value. */
    fun start(request: FetchRequest) {
        this.request?.let { if (it.hasAnswer) earlierRequest = it }
        // The answer will be newer than each `invalidate` until now.
        this.request = request
        answer = null
        failure = null
    }

    /**
     * Call this when the value was invalidated. [fetchId] is the fetch whose app function did that, or 0.
     * Does nothing if that is this fetch and it has no answer yet, because then each fetch would start
     * the next one.
     */
    fun markOutdated(fetchId: Long) {
        request?.let { if (it.id != fetchId || answer != null) it.isOutdated = true }
    }

    /** Ends this fetch, and with it the one that would follow. */
    fun end(failure: EngineFailure?) {
        result.complete(failure)
        next?.result?.complete(failure)
    }
}

/** One call of the app's function that fetches a value. The Kotlin store saves the answer on other threads. */
private class FetchRequest(
    /** The job of the Kotlin store that asked the app. It ends when the answer is saved. */
    val job: Job,
) {
    /** Differs from the ids in the other stores of the app too. */
    val id = Random.nextLong()

    /** The value that was saved when the app was asked, or null. */
    var savedBefore: SwiftValue? = null

    /** The value to save or confirm. Null if the server has none or if the app has not returned one. */
    @Volatile
    var value: SwiftValue? = null

    /** Whether the app has answered without an error. */
    var hasAnswer = false

    /** Whether the value was invalidated after the app was asked for it. */
    @Volatile
    var isOutdated = false
}

/** A change that the app has sent. */
private class Push(
    val key: String,
    /** Whether the app can have sent it before the store was opened. Nobody knows what happened since then. */
    private val isFromEarlierLaunch: Boolean = false,
) {
    /** The keys that were invalidated after the app was asked. Null stands for all keys. */
    @Volatile
    private var invalidatedKeys: Set<String>? = emptySet()

    /** The keys that were fetched after the app was asked, and whether the server had a value. */
    @Volatile
    private var fetchedKeys = emptyMap<String, Boolean>()

    /** The key of the value that the server answered with. The store saves this value next. */
    @Volatile
    var acceptedKey: String? = null

    /** Whether the server's answer can be older than the last `invalidate`. */
    val isInvalidated: Boolean
        get() = invalidatedKeys.let { it == null || key in it || acceptedKey in it }

    /** Whether the server's answer can be older than the last `invalidate` or the last fetch. */
    val isOutdated: Boolean
        get() = isFromEarlierLaunch || isInvalidated || isOvertaken

    /** If the server had no value under a key that it has replaced, that says nothing about the new key. */
    private val isOvertaken: Boolean
        get() = fetchedKeys.let { it[key] == true || (acceptedKey ?: key) in it }

    /** Call this when a value was invalidated, or all values if [key] is null. */
    fun markOutdated(key: String?) {
        invalidatedKeys = key?.let { invalidatedKeys?.plus(it) }
    }

    /** Call this when the app has fetched a value, before the Kotlin store saves it. */
    fun noteFetch(
        key: String,
        hasFound: Boolean,
    ) {
        fetchedKeys += key to (hasFound || fetchedKeys[key] == true)
    }
}

private class FetchError(
    val failure: EngineFailure,
    val time: Long,
)

/** The value of a key with its pending writes applied. */
private class Projection(
    val saved: SwiftValue?,
    val writes: List<String>,
    val value: SwiftValue?,
)

/** The pending writes after the store has sent those that it could send. */
private enum class Queue {
    EMPTY,

    /** The store can't fetch the values that the writes start from. It can still send new writes. */
    WAITS_FOR_VALUES,

    /** The next write failed. The store sends no other one before it. */
    BLOCKED,
}

/**
 * The Kotlin store gives up after three conflicts with equal metadata. Swift's `conflict` has none, so
 * this identifies the value that the refused request started from.
 */
private class BaseMeta(
    base: SwiftValue?,
    baseEtag: String?,
) : StoreMeta {
    override val writtenAtEpochMillis: Long = 0
    override val etag: String = "$baseEtag ${base?.json.hashCode()}"
}

/** Whether the server accepted the write with an answer that the store can't use. */
private val SavedWrite.isAccepted: Boolean
    get() = failure?.kind == MutationFailureKind.PROTOCOL || failure?.detail == "ack-value-encode"
