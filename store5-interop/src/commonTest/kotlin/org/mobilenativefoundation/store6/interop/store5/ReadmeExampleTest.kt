@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store.store5.impl.extensions.fresh
import org.mobilenativefoundation.store.store5.impl.extensions.get
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.store
import kotlin.test.Test
import kotlin.test.assertEquals
import org.mobilenativefoundation.store.store5.Fetcher as Store5Fetcher
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth

/** Compiles and runs the example in the README of this module. */
class ReadmeExampleTest {
    private data class NetworkUser(
        val name: String,
    )

    private data class UserRow(
        val name: String,
    )

    private data class User(
        val name: String,
    )

    private data class UserKey(
        val id: Int,
    ) : StoreKey {
        override val namespace = StoreNamespace("users")

        override fun canonicalId() = id.toString()
    }

    @Test
    fun moveAStore() =
        runTest {
            val rows = mutableMapOf(1 to UserRow("saved by Store 5"))
            val userFetcher = Store5Fetcher.of { id: Int -> NetworkUser("fetched $id") }
            val userTable =
                Store5SourceOfTruth.of(
                    nonFlowReader = { id: Int -> rows[id]?.let { User(it.name) } },
                    writer = { id: Int, row: UserRow -> rows[id] = row },
                    delete = { id: Int -> rows.remove(id) },
                    deleteAll = { rows.clear() },
                )

            val users: Store<UserKey, User> =
                store {
                    fetcher(userFetcher.asStore6Fetcher(key = UserKey::id, value = { network -> User(network.name) }))
                    persistence(
                        userTable.asStore6SourceOfTruth(
                            namespace = StoreNamespace("users"),
                            key = UserKey::id,
                            local = { user -> UserRow(user.name) },
                        ),
                    )
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }
            val oldUsers: org.mobilenativefoundation.store.store5.Store<Int, User> = users.asStore5Store(::UserKey)

            assertEquals(User("saved by Store 5"), oldUsers.get(1))
            assertEquals(User("fetched 1"), oldUsers.fresh(1))
            assertEquals(User("fetched 1"), users.get(UserKey(1)))
            assertEquals(UserRow("fetched 1"), rows[1])
        }
}
