package org.mobilenativefoundation.store6.core.internal

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private const val REENTRY_MESSAGE =
    "MaintenanceCoordinator callbacks cannot re-enter the same coordinator."

private class MaintenanceCallbackContext(
    val coordinator: MaintenanceCoordinator,
    val parent: MaintenanceCallbackContext?,
) : AbstractCoroutineContextElement(Key) {
    fun contains(candidate: MaintenanceCoordinator): Boolean {
        var current: MaintenanceCallbackContext? = this
        while (current != null) {
            if (current.coordinator === candidate) return true
            current = current.parent
        }
        return false
    }

    companion object Key : CoroutineContext.Key<MaintenanceCallbackContext>
}

internal class MaintenanceCoordinator {
    private val stateMutex = Mutex()
    private val maintenanceMutex = Mutex()
    private val wakeVersion = MutableStateFlow(0L)
    private val activeCommits = mutableMapOf<String, Int>()
    private val blockedNamespaces = mutableSetOf<String>()
    private var globalMaintenance = false
    private val freshnessVersions = MutableStateFlow(ScopeVersions())
    private val clearVersions = MutableStateFlow(ScopeVersions())

    /** Identity tokens replaced by the latest maintenance of one namespace and of every namespace. */
    private data class ScopeVersions(
        val namespaces: Map<String, Any> = emptyMap(),
        val global: Any = Any(),
    )

    fun freshnessVersions(namespace: String): Pair<Any?, Any> =
        freshnessVersions.value.let { it.namespaces[namespace] to it.global }

    /** Called after a durable watermark while its matching maintenance fence is held. */
    fun advanceNamespaceFreshness(namespace: String) {
        freshnessVersions.update { it.copy(namespaces = it.namespaces + (namespace to Any())) }
    }

    /** Called after a durable watermark while the global maintenance fence is held. */
    fun advanceGlobalFreshness() {
        freshnessVersions.update { it.copy(global = Any()) }
    }

    /**
     * Versions that change when a bulk clear covering [namespace] finishes. A fetch captures them
     * at launch and compares them after admission through [withCommit], which no bulk clear of the
     * same scope overlaps. Demand that joins a fetch compares them without admission, so it can
     * miss only a clear that has not returned yet.
     */
    fun clearVersions(namespace: String): Pair<Any?, Any> =
        clearVersions.value.let { it.namespaces[namespace] to it.global }

    /** Called as the last step of a namespace clear while its maintenance fence is held. */
    fun advanceNamespaceClear(namespace: String) {
        clearVersions.update { it.copy(namespaces = it.namespaces + (namespace to Any())) }
    }

    /** Called as the last step of a store clear while the global maintenance fence is held. */
    fun advanceGlobalClear() {
        clearVersions.update { it.copy(global = Any()) }
    }

    suspend fun <T> withCommit(
        namespace: String,
        block: suspend () -> T,
    ): T {
        val callbackContext = callbackContextForEntry()
        acquireCommit(namespace)
        try {
            return withContext(callbackContext) { block() }
        } finally {
            withContext(NonCancellable) {
                releaseCommit(namespace)
            }
        }
    }

    suspend fun <T> withNamespaceMaintenance(
        namespace: String,
        block: suspend () -> T,
    ): T =
        withMaintenance(
            namespace = namespace,
            callbackContext = callbackContextForEntry(),
            block = block,
        )

    suspend fun <T> withGlobalMaintenance(block: suspend () -> T): T =
        withMaintenance(
            namespace = null,
            callbackContext = callbackContextForEntry(),
            block = block,
        )

    private suspend fun callbackContextForEntry(): MaintenanceCallbackContext {
        val parent = currentCoroutineContext()[MaintenanceCallbackContext]
        check(parent?.contains(this) != true) { REENTRY_MESSAGE }
        return MaintenanceCallbackContext(coordinator = this, parent = parent)
    }

    private suspend fun acquireCommit(namespace: String) {
        while (true) {
            var admitted = false
            val observedVersion =
                stateMutex.withLock {
                    if (!globalMaintenance && namespace !in blockedNamespaces) {
                        activeCommits[namespace] = activeCommits.getOrElse(namespace) { 0 } + 1
                        advanceVersion()
                        admitted = true
                    }
                    wakeVersion.value
                }
            if (admitted) return
            wakeVersion.first { it != observedVersion }
        }
    }

    private suspend fun releaseCommit(namespace: String) {
        stateMutex.withLock {
            val active = checkNotNull(activeCommits[namespace])
            if (active == 1) {
                activeCommits.remove(namespace)
            } else {
                activeCommits[namespace] = active - 1
            }
            advanceVersion()
        }
    }

    private suspend fun <T> withMaintenance(
        namespace: String?,
        callbackContext: MaintenanceCallbackContext,
        block: suspend () -> T,
    ): T {
        maintenanceMutex.lock()
        var scopeBlocked = false
        try {
            blockScope(namespace)
            scopeBlocked = true
            awaitDrain(namespace)
            return withContext(callbackContext) { block() }
        } finally {
            withContext(NonCancellable) {
                if (scopeBlocked) {
                    unblockScope(namespace)
                }
                maintenanceMutex.unlock()
            }
        }
    }

    private suspend fun blockScope(namespace: String?) {
        stateMutex.withLock {
            if (namespace == null) {
                globalMaintenance = true
            } else {
                check(blockedNamespaces.add(namespace))
            }
            advanceVersion()
        }
    }

    private suspend fun awaitDrain(namespace: String?) {
        while (true) {
            val observedVersion =
                stateMutex.withLock {
                    val drained =
                        if (namespace == null) {
                            activeCommits.isEmpty()
                        } else {
                            namespace !in activeCommits
                        }
                    if (drained) null else wakeVersion.value
                }
            if (observedVersion == null) return
            wakeVersion.first { it != observedVersion }
        }
    }

    private suspend fun unblockScope(namespace: String?) {
        stateMutex.withLock {
            if (namespace == null) {
                globalMaintenance = false
            } else {
                check(blockedNamespaces.remove(namespace))
            }
            advanceVersion()
        }
    }

    private fun advanceVersion() {
        wakeVersion.value += 1L
    }
}
