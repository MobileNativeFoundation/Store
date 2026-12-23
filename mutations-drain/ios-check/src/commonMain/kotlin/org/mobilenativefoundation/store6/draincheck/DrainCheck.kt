@file:OptIn(ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.draincheck

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationKeyResolver
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.drain.DrainConstraints
import org.mobilenativefoundation.store6.mutations.drain.DrainPassCompleted
import org.mobilenativefoundation.store6.mutations.drain.DrainPassFailed
import org.mobilenativefoundation.store6.mutations.drain.DrainPassProtection
import org.mobilenativefoundation.store6.mutations.drain.DrainRequest
import org.mobilenativefoundation.store6.mutations.drain.DrainScheduler
import org.mobilenativefoundation.store6.mutations.drain.MutationDrainCoordinator
import org.mobilenativefoundation.store6.mutations.drain.mutationDrainCoordinator
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage

/**
 * One check. It queues [writes] writes at once. Its first push waits for [pushTicks] ticks of clock
 * time, then sends its request.
 */
enum class CheckKind(
    val title: String,
    val steps: String,
    val pushTicks: Int,
    val writes: Int = 1,
) {
    RECONNECT(
        title = "1. Reconnect in the foreground",
        steps =
            "Turn on Airplane Mode and turn off Wi-Fi in Control Center. Tap Start. " +
                "Then turn off Airplane Mode, turn on Wi-Fi, and stay in the app.",
        pushTicks = 0,
    ),
    BACKGROUND(
        title = "2. Finish in the background",
        steps = "Tap Start. Go to the Home Screen at once. Come back after 30 seconds.",
        pushTicks = 20,
    ),
    EXPIRY(
        title = "3. Run out of background time",
        steps = "Tap Start. Go to the Home Screen at once. Come back after 60 seconds.",
        pushTicks = 90,
    ),
    SEVERAL(
        title = "4. Send three writes after a reconnect",
        steps =
            "Turn on Airplane Mode and turn off Wi-Fi in Control Center. Tap Start. " +
                "Then turn off Airplane Mode, turn on Wi-Fi, and stay in the app until the result shows.",
        pushTicks = 0,
        writes = 3,
    ),
}

sealed interface CheckResult {
    data object Running : CheckResult

    data object Passed : CheckResult

    data class Failed(val reason: String) : CheckResult
}

data class CheckState(
    val results: Map<CheckKind, CheckResult> = emptyMap(),
    val log: List<String> = emptyList(),
) {
    val isRunning: Boolean get() = results.values.any { it == CheckResult.Running }
}

/** What happened to the write of the check in progress. */
private data class Run(
    val kind: CheckKind,
    val attempts: Int = 0,
    val failures: Int = 0,
    val sent: Int = 0,
    val leftForeground: Boolean = false,
    val expired: Boolean = false,
    val resumedInForeground: Boolean = false,
    val lastTickAt: Long = 0,
    val longestTickGap: Long = 0,
)

/**
 * Queues writes and reports how each one drained. The scheduler never fires, so a write that failed
 * offline can drain only through a reconnect pass.
 */
class DrainCheck(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val formatTime: (Long) -> String,
    private val sendRequest: suspend () -> Unit,
    protection: DrainPassProtection?,
    private val describeBackground: () -> String = { "background" },
    private val tickMillis: Long = 1_000,
) {
    private val mutableState = MutableStateFlow(CheckState())
    val state: StateFlow<CheckState> = mutableState

    private val run = MutableStateFlow<Run?>(null)
    private val backgroundSince = MutableStateFlow<Long?>(null)
    private var writes = 0

    private lateinit var setValue: MutatorRef<WriteKey, String, String>
    internal val store: MutationStore<WriteKey, String> = openStore()
    val coordinator: MutationDrainCoordinator =
        mutationDrainCoordinator(scheduler = SilentScheduler(), passProtection = protection)

    init {
        coordinator.register(STORE_NAME, store)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                if (event is DrainPassCompleted) onPassCompleted()
                if (event is DrainPassFailed) {
                    if (event.message == "background time expired") {
                        run.update { it?.copy(expired = true) }
                    }
                    log("Pass stopped: ${event.message}")
                }
            }
        }
        scope.launch { coordinator.watch(STORE_NAME) }
    }

    fun start(kind: CheckKind) {
        if (state.value.isRunning) return
        run.value = Run(kind)
        mutableState.update { it.copy(results = it.results + (kind to CheckResult.Running)) }
        log("Started check ${kind.title}")
        val keys = List(kind.writes) { WriteKey("write-${++writes}") }
        scope.launch { keys.forEach { key -> store.mutate(key, setValue, kind.name) } }
    }

    fun onEnterBackground() {
        backgroundSince.value = now()
        run.update { it?.copy(leftForeground = true) }
        log("App in the background")
    }

    fun onEnterForeground() {
        backgroundSince.value = null
        log("App in the foreground")
    }

    fun log(message: String) {
        val line = "${formatTime(now())}  $message"
        mutableState.update { it.copy(log = it.log + line) }
        println(line)
    }

    private suspend fun push(kind: CheckKind) {
        run.update { it?.copy(attempts = it.attempts + 1, lastTickAt = now()) }
        val attempt = run.value?.attempts ?: 0
        if (attempt == 2) {
            val inForeground = backgroundSince.value == null
            run.update { it?.copy(resumedInForeground = inForeground) }
        }
        log("Push $attempt started")
        try {
            if (attempt == 1) {
                val end = now() + kind.pushTicks * tickMillis
                var step = 0
                while (now() < end) {
                    delay(tickMillis)
                    step += 1
                    recordTick(step)
                }
            }
            if (attempt == 1) sendRequest() else sendRequestWithRetries()
        } catch (failure: CancellationException) {
            log("Push $attempt interrupted")
            throw failure
        } catch (failure: Throwable) {
            run.update { it?.copy(failures = it.failures + 1) }
            log("Push $attempt failed: ${failure.message}")
            throw failure
        }
        log("Push $attempt succeeded")
        run.update { it?.copy(sent = it.sent + 1) }
        if (run.value?.let { it.sent >= it.kind.writes } == true) finish()
    }

    // One pass must send every write. A second reconnect can send the writes that this pass left.
    internal fun onPassCompleted() {
        if ((run.value?.sent ?: 0) > 0) finish()
    }

    // The start of push 2 shows that the helper ran a pass. The network can need a moment longer.
    private suspend fun sendRequestWithRetries() {
        while (true) {
            try {
                return sendRequest()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                log("Request failed, trying again: ${failure.message}")
                delay(tickMillis)
            }
        }
    }

    private fun recordTick(tick: Int) {
        val time = now()
        val gap = time - (run.value?.lastTickAt ?: time)
        run.update {
            it?.copy(lastTickAt = time, longestTickGap = maxOf(it.longestTickGap, time - it.lastTickAt))
        }
        if (tick % 5 == 0 || gap > 2 * tickMillis) {
            val place = if (backgroundSince.value == null) "foreground" else describeBackground()
            log("Push at step $tick, $gap ms after the last step ($place)")
        }
    }

    private fun finish() {
        val finished = run.value ?: return
        val result = judge(finished)
        run.value = null
        mutableState.update { it.copy(results = it.results + (finished.kind to result)) }
        log(if (result is CheckResult.Failed) "Not passed: ${result.reason}" else "Passed")
    }

    private fun judge(run: Run): CheckResult {
        val inBackgroundFor = backgroundSince.value?.let { now() - it } ?: 0
        val problem =
            when (run.kind) {
                CheckKind.RECONNECT, CheckKind.SEVERAL ->
                    when {
                        run.failures == 0 -> "The phone was online. Turn on Airplane Mode and turn off Wi-Fi first."
                        run.leftForeground -> "The app left the screen. Use Control Center instead."
                        run.sent < run.kind.writes ->
                            "The pass sent only ${run.sent} of ${run.kind.writes} writes. " +
                                "Close the app before you start another check."
                        else -> null
                    }
                CheckKind.BACKGROUND ->
                    when {
                        run.attempts > 1 -> "The first push did not finish."
                        !run.leftForeground -> "The app stayed on the screen."
                        run.longestTickGap > 3 * tickMillis ->
                            "The push stalled for ${run.longestTickGap / 1_000} s."
                        inBackgroundFor < 10 * tickMillis ->
                            "The app was in the background for less than 10 s of the push."
                        else -> null
                    }
                CheckKind.EXPIRY ->
                    when {
                        !run.leftForeground -> "The app stayed on the screen."
                        !run.expired -> "iOS did not end the background time."
                        !run.resumedInForeground -> "The write was sent before the app came back."
                        else -> null
                    }
            }
        return if (problem == null) CheckResult.Passed else CheckResult.Failed(problem)
    }

    private fun openStore(): MutationStore<WriteKey, String> {
        val registry =
            mutatorRegistry<WriteKey, String> {
                setValue =
                    mutator(
                        id = "set-value",
                        version = 1,
                        codec = StringCodec,
                        stales = { _, _ -> StaleSet(keys = emptySet(), namespaces = emptySet()) },
                    ) { _, value -> MutationPresence.Present(value) }
            }
        return mutationStore(
            registry = registry,
            server = CheckServer(),
            keyResolver = MutationKeyResolver { identity -> WriteKey(identity.canonicalId) },
            valueCodecVersion = 1,
            valueCodec = StringCodec,
        ) {
            fetcher { "" }
            journalStorage(InMemoryMutationJournalStorage())
        }
    }

    private inner class CheckServer : MutationServer<WriteKey, String> {
        override suspend fun push(request: MutationPush<WriteKey, String>): MutationAck<WriteKey, String> {
            val mine = request.mine as MutationPresence.Present
            push(CheckKind.valueOf(mine.value))
            return MutationPresentAck(authoritative = mine.value, etag = null, canonicalKey = null)
        }

        override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
            MutationRetirementAck(confirmedThroughSequence = request.retiredThroughSequence)
    }

    private companion object {
        const val STORE_NAME = "check"
    }
}

internal class WriteKey(private val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("writes")

    override fun canonicalId(): String = id
}

private object StringCodec : MutationCodec<String> {
    override fun encode(value: String): ByteArray = value.encodeToByteArray()

    override fun decode(version: Int, bytes: ByteArray): String = bytes.decodeToString()
}

/** Accepts every request and never fires, like BGTaskScheduler while the app is in the foreground. */
private class SilentScheduler : DrainScheduler {
    override fun attach(coordinator: MutationDrainCoordinator) = Unit

    override fun validate(constraints: DrainConstraints) = Unit

    override fun schedule(request: DrainRequest) = Unit

    override fun cancel(storeName: String) = Unit
}
