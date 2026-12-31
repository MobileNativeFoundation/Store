@file:OptIn(ExperimentalCoroutinesApi::class)

package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The engine of one Swift store.
 *
 * Nothing here throws. Each completion is called once, and each observer gets null when its stream
 * ends. Both are called on a background thread.
 */
public class StoreEngine internal constructor(
    private val delegate: StoreDelegate,
    /** Null for a store in memory. */
    private val directory: StoreDirectory?,
    /** How long the automatic pushes wait after a failure, at first and at most. Null if there are none. */
    private val pauses: ClosedRange<Duration>?,
) {
    public constructor(delegate: StoreDelegate, directory: StoreDirectory?, pushesAutomatically: Boolean) :
        this(delegate, directory, (30.seconds..1.hours).takeIf { pushesAutomatically })

    /** Runs one coroutine at a time, so that they can share the state of the engine. */
    private val state = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + state)
    private val streams = Streams()

    /** Held while the database is opened or closed. */
    private val lifecycle = Mutex()
    private var store: OpenStore? = null
    private var isClosed = false

    /** The path of the folder that this engine has claimed. */
    private var folder: String? = null

    init {
        if (pauses != null) wake()
    }

    public fun stream(
        key: String,
        policy: ReadPolicy,
        observer: (EngineSnapshot?) -> Unit,
    ): Cancellation {
        val stream = ValueStream(key, policy, observer)
        scope.launch {
            if (isClosed) return@launch stream.end()
            streams.values += stream
            try {
                inStore({}) { observe(stream) }
            } catch (failure: Throwable) {
                if (stream in streams.values) stream.show(Shown(failure = failureOf(failure)))
            }
        }
        return Cancellation {
            scope.launch {
                streams.values -= stream
                stream.expiry?.cancel()
            }
        }
    }

    public fun get(
        key: String,
        policy: ReadPolicy,
        completion: (Any?, EngineFailure?) -> Unit,
    ): Cancellation =
        call(completion) {
            inStore({ throw StoreFailure(EngineFailureKind.MISSING, "The store was reset.") }) { get(key, policy) }
        }

    /** [fetchId] is the id from [StoreDelegate.fetch] if the app's function for that fetch calls this. */
    public fun invalidate(
        key: String,
        completion: (EngineFailure?) -> Unit,
        fetchId: Long = 0,
    ) {
        run(completion) { invalidate(key, fetchId) }
    }

    /** See [invalidate]. */
    public fun invalidateAll(
        completion: (EngineFailure?) -> Unit,
        fetchId: Long = 0,
    ) {
        run(completion) { invalidateAll(fetchId) }
    }

    public fun clear(
        key: String,
        completion: (EngineFailure?) -> Unit,
    ) {
        run(completion) { clear(key) }
    }

    public fun mutate(
        key: String,
        change: Any,
        json: String,
        completion: (EngineFailure?) -> Unit,
    ) {
        run(completion) { mutate(key, change, json) }
    }

    public fun pendingWrites(observer: (List<EnginePendingWrite>?) -> Unit): Cancellation =
        observe(
            streams.pendingWrites,
            WriteStream { writes ->
                observer(writes?.mapNotNull(SavedWrite::toPendingWrite))
            },
        ) { pendingWrites }

    public fun failedWrites(observer: (List<EngineFailedWrite>?) -> Unit): Cancellation =
        observe(
            streams.failedWrites,
            WriteStream { writes ->
                observer(writes?.map(SavedWrite::toFailedWrite))
            },
        ) { failedWrites }

    public fun retry(
        id: String,
        completion: (EngineFailure?) -> Unit,
    ) {
        run(completion) { retry(id) }
    }

    public fun discard(
        id: String,
        completion: (EngineFailure?) -> Unit,
    ) {
        run(completion) { discard(id) }
    }

    /** Completes with whether no pending write is left. */
    public fun pushPendingWrites(completion: (Boolean, EngineFailure?) -> Unit): Cancellation =
        call({ isDone, failure -> completion(isDone == true, failure) }) { inStore({ true }) { pushPendingWrites() } }

    /** Call this when the app came to the foreground or the network changed. */
    public fun wake() {
        scope.launch {
            store?.let { return@launch it.wake() }
            if (pauses == null) return@launch
            try {
                // The store sends its pending writes when it opens.
                open()
            } catch (_: StoreFailure) {
                // The next call that the app makes reports it.
            }
        }
    }

    public fun reset(completion: (EngineFailure?) -> Unit) {
        call<Unit>({ _, failure -> completion(failure) }) {
            lifecycle.withLock {
                checkNotClosed()
                claimFolder()
                shutDown()
                val failure = directory?.clear()?.let { EngineFailure(EngineFailureKind.STORAGE, it, null) }
                for (stream in streams.values) stream.show(Shown(failure = failure))
                if (failure != null) throw StoreFailure(failure)
                for (stream in streams.pendingWrites + streams.failedWrites) stream.show(emptyList())
                store = openStore()
            }
        }
    }

    public fun close(completion: () -> Unit) {
        call<Unit>({ _, _ -> completion() }) {
            isClosed = true
            for (stream in streams.values) stream.end()
            for (stream in streams.pendingWrites + streams.failedWrites) stream.end()
            streams.values.clear()
            streams.pendingWrites.clear()
            streams.failedWrites.clear()
            lifecycle.withLock {
                try {
                    shutDown()
                } finally {
                    releaseFolder()
                }
            }
        }
    }

    private fun observe(
        streams: MutableSet<WriteStream>,
        stream: WriteStream,
        writes: OpenStore.() -> List<SavedWrite>,
    ): Cancellation {
        scope.launch {
            if (isClosed) return@launch stream.end()
            streams += stream
            try {
                inStore({}) { stream.show(writes()) }
            } catch (_: StoreFailure) {
                // The list follows when the store can open its file.
            }
        }
        return Cancellation { scope.launch { streams -= stream } }
    }

    private fun run(
        completion: (EngineFailure?) -> Unit,
        operation: suspend OpenStore.() -> Unit,
    ) {
        call<Unit>({ _, failure -> completion(failure) }) { inStore({}, operation) }
    }

    private fun <Result> call(
        completion: (Result?, EngineFailure?) -> Unit,
        operation: suspend () -> Result,
    ): Cancellation {
        val call = scope.async { operation() }
        call.invokeOnCompletion { failure ->
            if (failure == null) completion(call.getCompleted(), null) else completion(null, failureOf(failure))
        }
        return Cancellation { call.cancel() }
    }

    /** Runs [operation] until a reset or a close cancels it. After a reset, the result is [afterReset]. */
    private suspend fun <Result> inStore(
        afterReset: () -> Result,
        operation: suspend OpenStore.() -> Result,
    ): Result {
        val store = open()
        var finished: List<Result> = emptyList()
        val call = store.scope.async { finished = listOf(store.operation()) }
        try {
            call.await()
        } catch (cancellation: CancellationException) {
            withContext(NonCancellable) { call.cancelAndJoin() }
            currentCoroutineContext().ensureActive()
            // An operation can end normally after it was cancelled.
            if (finished.isEmpty()) {
                checkNotClosed()
                return afterReset()
            }
        }
        return finished.single()
    }

    private suspend fun open(): OpenStore =
        lifecycle.withLock {
            checkNotClosed()
            store ?: withContext(NonCancellable) {
                claimFolder()
                try {
                    openStore()
                } catch (failure: Throwable) {
                    throw StoreFailure(failureOf(failure))
                }
            }.also { store = it }
        }

    private suspend fun openStore(): OpenStore = OpenStore.open(delegate, streams, state, folder, pauses)

    private suspend fun shutDown() {
        val old = store
        // Also if the old one can't close its file, the next call must open a new one.
        store = null
        try {
            old?.shutDown()
        } finally {
            for (stream in streams.values) stream.isIdle = true
        }
    }

    private fun checkNotClosed() {
        if (isClosed) throw StoreFailure(EngineFailureKind.CLOSED, "The store is closed.")
    }

    /** Two engines with the same file would miss each other's changes. */
    private fun claimFolder() {
        if (directory == null || folder != null) return
        val answer = directory.create()
        val path = answer.path ?: throw StoreFailure(EngineFailureKind.STORAGE, answer.problem.orEmpty())
        if (path in openFolders.getAndUpdate { it + path }) {
            throw StoreFailure(
                EngineFailureKind.STORAGE,
                "Another store already has \"$path\" open. Create one store and share it.",
            )
        }
        folder = path
    }

    private fun releaseFolder() {
        folder?.let { path -> openFolders.update { it - path } }
        folder = null
    }
}

/** The folders that the engines of this process have open. */
private val openFolders = MutableStateFlow(emptySet<String>())
