@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.testing.MutationFaultInjector
import org.mobilenativefoundation.store6.testing.MutationFaultPoint
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth

internal val USERS = StoreNamespace("users")

internal data class UserKey(
    val id: Int,
    override val namespace: StoreNamespace = USERS,
) : StoreKey {
    override fun canonicalId(): String = id.toString()
}

/** The value that the database stores, so that the tests also cover the conversion. */
internal data class UserRow(
    val name: String,
)

/** A database table in memory. Changes made directly to [rows] stand for changes by other code. */
internal class UserTable(
    initial: Map<Int, String> = emptyMap(),
    private val faults: MutationFaultInjector = MutationFaultInjector(),
) {
    val rows = MutableStateFlow(initial)

    fun commit(change: (Map<Int, String>) -> Map<Int, String>) {
        val changed = change(rows.value)
        faults.reach(MutationFaultPoint.BeforeCommit)
        rows.value = changed
        faults.reach(MutationFaultPoint.AfterCommit)
    }

    /** A reader that returns the row once, like a `suspend` DAO query. */
    fun oneShot(): Store5SourceOfTruth<Int, UserRow, String> =
        Store5SourceOfTruth.of(
            nonFlowReader = { id -> rows.value[id] },
            writer = { id, row -> commit { it + (id to row.name) } },
            delete = { id -> commit { it - id } },
            deleteAll = { commit { emptyMap() } },
        )

    /** A reader that emits each distinct row, [latencyMillis] after the change. */
    fun live(latencyMillis: Long = 0L): Store5SourceOfTruth<Int, UserRow, String> =
        live { id -> rows.map { it[id] }.distinctUntilChanged().onEach { delay(latencyMillis) } }

    fun live(reader: (Int) -> Flow<String?>): Store5SourceOfTruth<Int, UserRow, String> =
        Store5SourceOfTruth.of(
            reader = reader,
            writer = { id, row -> commit { it + (id to row.name) } },
            delete = { id -> commit { it - id } },
            deleteAll = { commit { emptyMap() } },
        )
}

internal fun Store5SourceOfTruth<Int, UserRow, String>.adapted(
    namespace: StoreNamespace = USERS,
): SourceOfTruth<UserKey, String> = asStore6SourceOfTruth(namespace, UserKey::id, ::UserRow)
