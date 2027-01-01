package org.mobilenativefoundation.store6.core.internal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.mobilenativefoundation.store6.core.StoreMeta
import kotlin.time.Duration

/**
 * One save in this engine, which commits a value or confirms the resident one.
 *
 * Saves are numbered in commit order, because wall clock times can't order them when the clock is
 * set back. A save ends when its source of truth write and its bookkeeping have returned.
 */
internal class ValueSave(val number: Long) {
    /** Wall clock time at which the save ended, or `null` while it is in progress. */
    val endedAtEpochMillis = MutableStateFlow<Long?>(null)

    /**
     * Set after the bookkeeper was asked to record this save as a success, or after a fetched value
     * could not be saved. It stays `null` for a save that does not prove its value fresh.
     */
    val success = MutableStateFlow<SaveSuccess?>(null)
}

/**
 * The success of a save that began under [freshnessVersions]. The other values describe the
 * bookkeeping of the key when the fetch of the saved value began.
 */
internal class SaveSuccess(
    val freshnessVersions: Pair<Any?, Any>,
    val lastSuccessSequenceAtLaunch: Long?,
    val durablyStaleAtLaunch: Boolean,
    val bookkeeperThrew: Boolean = false,
)

/**
 * Decides when the values of one `MaxAge` stream are too old for it.
 *
 * The age of a value counts from before its save. If the save outlasts the bound, the value is too
 * old as soon as it is saved, and a stream that judged only that age would fetch without end or
 * withdraw the value that it just fetched. A stream therefore accepts a value whose save began
 * after the collection started until that save ends, and for some time after that. It judges every
 * other value by its age.
 *
 * @param startedAfterSave the number of the last save that began before the collection started
 */
internal class StreamAgeLimit(
    bound: Duration,
    private val startedAfterSave: Long,
) {
    private val boundMillis = bound.inWholeMilliseconds.coerceAtLeast(0L)

    /** How long the stream waits before it requests the same value again. */
    val retryMillis: Long = maxOf(boundMillis, MIN_ACCEPTED_MILLIS)

    /**
     * How long the stream waits at least before it first requests a replacement for a value. Short
     * bounds need this for a value from before the collection, which can be about to expire. A pager
     * collects a new stream after each refetch, so it would otherwise fetch without a pause.
     */
    val minFirstWaitMillis: Long =
        if (boundMillis < MIN_ACCEPTED_MILLIS) MIN_ACCEPTED_MILLIS else 0L

    /** Returns the time at which to judge the age of the value that [meta] describes. */
    fun judgedAt(
        meta: StoreMeta,
        now: Long,
    ): Long {
        val acceptedUntil = acceptedUntil(meta) ?: return now
        return if (now < acceptedUntil) {
            minOf(now, meta.writtenAtEpochMillis.saturatingPlus(boundMillis))
        } else {
            now
        }
    }

    /** Returns whether the value that [meta] describes is not too old at [now]. */
    fun accepts(
        meta: StoreMeta,
        now: Long,
    ): Boolean = judgedAt(meta, now) <= meta.writtenAtEpochMillis.saturatingPlus(boundMillis)

    /**
     * Waits until the save of the value that [meta] describes has ended, and returns the first time
     * at which the value is too old. Returns [Long.MAX_VALUE] if it never gets too old.
     */
    suspend fun expiresAt(meta: StoreMeta): Long {
        (meta as? EngineStoreMeta)?.save?.endedAtEpochMillis?.first { it != null }
        return acceptedUntil(meta)
            ?: meta.writtenAtEpochMillis.saturatingPlus(boundMillis).saturatingPlus(1L)
    }

    /** Returns when a value saved during the collection gets too old, or `null` for any other. */
    private fun acceptedUntil(meta: StoreMeta): Long? {
        val save = (meta as? EngineStoreMeta)?.save ?: return null
        if (save.number <= startedAfterSave) return null
        val savedAt = save.endedAtEpochMillis.value ?: return Long.MAX_VALUE
        val boundEnd = meta.writtenAtEpochMillis.saturatingPlus(boundMillis)
        return if (savedAt > boundEnd) {
            savedAt.saturatingPlus(retryMillis)
        } else {
            maxOf(boundEnd.saturatingPlus(1L), savedAt.saturatingPlus(MIN_ACCEPTED_MILLIS))
        }
    }

    private fun Long.saturatingPlus(other: Long): Long {
        val sum = this + other
        return if (sum < this) Long.MAX_VALUE else sum
    }

    internal companion object {
        /** Keeps a very short bound from starting one fetch directly after another. */
        const val MIN_ACCEPTED_MILLIS: Long = 1_000L
    }
}
