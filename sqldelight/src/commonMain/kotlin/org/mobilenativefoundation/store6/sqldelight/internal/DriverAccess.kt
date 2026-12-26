package org.mobilenativefoundation.store6.sqldelight.internal

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.InternalStoreApi
import org.mobilenativefoundation.store6.sqldelight.sqlDelightDriverLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Serializes access to a synchronous SQLDelight driver through [sqlDelightDriverLock]. A live
 * context lease makes same-driver adapter calls reentrant inside `withTransaction`, while job and
 * execution-thread identity prevent launched or concurrently resumed continuations from escaping
 * that lease.
 */
internal class DriverAccess private constructor(
    private val gate: Mutex,
) {
    /**
     * Runs [query] in [queryContext], and takes and releases the lock there. A blocked caller
     * thread therefore cannot keep the lock from other adapters.
     */
    suspend fun <R> withQueryAccess(
        queryContext: CoroutineContext,
        query: () -> R,
    ): R {
        val context = currentCoroutineContext()
        if (context[HeldDriverAccess]?.owns(gate, context[Job], currentExecutionThreadId()) == true) {
            context.ensureActive()
            return withContext(queryContext) { query() }
        }
        return withContext(queryContext) { gate.withLock { query() } }
    }

    suspend fun <R> withAccess(block: suspend () -> R): R {
        val context = currentCoroutineContext()
        val ownerJob = context[Job]
        val callingThreadId = currentExecutionThreadId()
        val heldAccess = context[HeldDriverAccess]
        if (heldAccess?.owns(gate, ownerJob, callingThreadId) == true) {
            context.ensureActive()
            return block()
        }

        gate.lock()
        val lease = Job()
        return try {
            context.ensureActive()
            val acquiredThreadId = currentExecutionThreadId()
            withContext(
                HeldDriverAccess(
                    gate = gate,
                    ownerJob = ownerJob,
                    ownerThreadId = acquiredThreadId,
                    lease = lease,
                    parent = heldAccess,
                ),
            ) {
                block()
            }
        } finally {
            lease.cancel()
            gate.unlock()
        }
    }

    suspend fun <R> withMutationAccess(block: suspend () -> R): R {
        val context = currentCoroutineContext()
        val heldAccess = context[HeldDriverAccess]
        if (heldAccess?.owns(gate, context[Job], currentExecutionThreadId()) == true) {
            context.ensureActive()
            return block()
        }

        gate.lock()
        val lease = Job()
        return try {
            context.ensureActive()
            val acquiredAccess = HeldDriverAccess(
                gate = gate,
                ownerJob = null,
                ownerThreadId = currentExecutionThreadId(),
                lease = lease,
                parent = heldAccess,
            )
            // Admission remains cancellable. Once admitted, commit and notification must return
            // through this same protected frame so cancellation cannot report a committed write as failed.
            withContext(NonCancellable + acquiredAccess) {
                acquiredAccess.bindOwner(currentCoroutineContext()[Job])
                block()
            }
        } finally {
            lease.cancel()
            gate.unlock()
        }
    }

    /** Whether the caller runs inside an access block of this gate, on that block's job and thread. */
    suspend fun isHeldByCaller(): Boolean {
        val context = currentCoroutineContext()
        return context[HeldDriverAccess]
            ?.owns(gate, context[Job], currentExecutionThreadId()) == true
    }

    companion object {
        @OptIn(InternalStoreApi::class)
        fun forDriver(driver: SqlDriver): DriverAccess = DriverAccess(sqlDelightDriverLock(driver))
    }
}

/** Rebinds live access leases to the child job used by a synchronous transaction block. */
internal fun CoroutineContext.rebindDriverAccessOwner(ownerJob: Job): CoroutineContext {
    val heldAccess = this[HeldDriverAccess] ?: return this
    return this + heldAccess.withOwner(ownerJob)
}

private class HeldDriverAccess(
    private val gate: Mutex,
    private var ownerJob: Job?,
    private val ownerThreadId: Long,
    private val lease: Job,
    private val parent: HeldDriverAccess?,
) : AbstractCoroutineContextElement(HeldDriverAccess) {
    fun bindOwner(ownerJob: Job?) {
        this.ownerJob = ownerJob
    }

    fun owns(
        candidateGate: Mutex,
        candidateOwnerJob: Job?,
        candidateThreadId: Long,
    ): Boolean {
        var candidate: HeldDriverAccess? = this
        while (candidate != null) {
            if (
                candidate.gate === candidateGate &&
                candidate.ownerJob === candidateOwnerJob &&
                candidate.ownerThreadId == candidateThreadId &&
                candidate.lease.isActive
            ) {
                return true
            }
            candidate = candidate.parent
        }
        return false
    }

    fun withOwner(ownerJob: Job): HeldDriverAccess =
        HeldDriverAccess(
            gate = gate,
            ownerJob = ownerJob,
            ownerThreadId = ownerThreadId,
            lease = lease,
            parent = parent?.withOwner(ownerJob),
        )

    companion object Key : CoroutineContext.Key<HeldDriverAccess>
}
