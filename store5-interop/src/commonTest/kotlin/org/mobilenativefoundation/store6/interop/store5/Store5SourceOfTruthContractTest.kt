@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestResult
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.testing.MutationFaultInjector
import org.mobilenativefoundation.store6.testing.SourceOfTruthContractKit
import org.mobilenativefoundation.store6.testing.SourceOfTruthFaultFixture
import kotlin.test.Test
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth

/** Runs the contract kit with one adapter per namespace, because an adapter holds one namespace. */
internal abstract class Store5SourceOfTruthContractTest(
    private val source: UserTable.() -> Store5SourceOfTruth<Int, UserRow, String>,
) : SourceOfTruthContractKit<UserKey, String>() {
    override val keyA = UserKey(1)
    override val keyB = UserKey(2)
    override val keyOtherNamespace = UserKey(1, TEAMS)

    override fun value(index: Int): String = "value-$index"

    override fun createSourceOfTruth(): SourceOfTruth<UserKey, String> = create(MutationFaultInjector())

    private fun create(faults: MutationFaultInjector) =
        PerNamespace(
            users = UserTable(faults = faults).source().adapted(USERS),
            teams = UserTable().source().adapted(TEAMS),
        )

    private fun createFixture(): SourceOfTruthFaultFixture<UserKey, String> {
        val faults = MutationFaultInjector()
        return SourceOfTruthFaultFixture(create(faults), faults)
    }

    @Test
    fun cancelledCallerObeysOutcome(): TestResult = mutations_cancelledCaller_obeyOutcome()

    @Test
    fun failedMutationPreservesRows(): TestResult =
        mutations_throwBeforeCommit_preserveRowsAndNotifications(::createFixture)

    @Test
    fun cancellationAtCommitObeysOutcome(): TestResult =
        mutations_externalCancellationAtCommit_obeyOutcome(::createFixture)

    private companion object {
        val TEAMS = StoreNamespace("teams")
    }
}

internal class OneShotReaderContractTest : Store5SourceOfTruthContractTest({ oneShot() })

internal class LiveReaderContractTest : Store5SourceOfTruthContractTest({ live() })

internal class LateReaderContractTest : Store5SourceOfTruthContractTest({ live(latencyMillis = 10L) })

/** Like a query that runs again after every change to its table. */
internal class RepeatingReaderContractTest :
    Store5SourceOfTruthContractTest({ live { id -> rows.map { it[id] } } })

private class PerNamespace(
    private val users: SourceOfTruth<UserKey, String>,
    private val teams: SourceOfTruth<UserKey, String>,
) : SourceOfTruth<UserKey, String> {
    private fun of(key: UserKey) = if (key.namespace.value == USERS.value) users else teams

    override fun reader(key: UserKey): Flow<String?> = of(key).reader(key)

    override suspend fun write(
        key: UserKey,
        value: String,
    ) = of(key).write(key, value)

    override suspend fun delete(key: UserKey) = of(key).delete(key)

    override suspend fun deleteNamespace(namespace: StoreNamespace) {
        users.deleteNamespace(namespace)
        teams.deleteNamespace(namespace)
    }

    override suspend fun deleteAll() {
        users.deleteAll()
        teams.deleteAll()
    }
}
