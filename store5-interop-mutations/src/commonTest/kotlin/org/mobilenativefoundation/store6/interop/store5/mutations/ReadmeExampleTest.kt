@file:OptIn(
    org.mobilenativefoundation.store.core5.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.interop.store5.mutations

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store.store5.Fetcher
import org.mobilenativefoundation.store.store5.MutableStore
import org.mobilenativefoundation.store.store5.SourceOfTruth
import org.mobilenativefoundation.store.store5.StoreWriteRequest
import org.mobilenativefoundation.store.store5.StoreWriteResponse
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.interop.store5.asStore6Fetcher
import org.mobilenativefoundation.store6.interop.store5.asStore6SourceOfTruth
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRejectedException
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import kotlin.test.Test
import kotlin.test.assertEquals

/** Compiles and runs the example in the README of this module. */
class ReadmeExampleTest {
    private data class User(
        val name: String,
    )

    private data class UserKey(
        val id: Int,
    ) : StoreKey {
        override val namespace = StoreNamespace("users")

        override fun canonicalId() = id.toString()
    }

    private object UserCodec : MutationCodec<User> {
        override fun encode(value: User) = value.name.encodeToByteArray()

        override fun decode(
            version: Int,
            bytes: ByteArray,
        ) = User(bytes.decodeToString())
    }

    private class UserApi {
        val users = mutableMapOf<Int, User>()

        fun save(
            id: Int,
            user: User,
            requestId: String,
        ): Int {
            check(requestId.isNotEmpty())
            if (user.name.isEmpty()) return 422
            users[id] = user
            return 200
        }
    }

    private class UserServer(
        private val api: UserApi,
    ) : MutationServer<UserKey, User> {
        override suspend fun push(request: MutationPush<UserKey, User>): MutationAck<UserKey, User> {
            val user = (request.mine as MutationPresence.Present).value
            val status = api.save(request.key.id, user, requestId = request.idempotencyKey)
            if (status == 422) throw MutationRejectedException("The server refused the user.")
            check(status == 200) { "HTTP $status" }
            return MutationPresentAck(user, null, null)
        }

        override suspend fun retire(request: MutationRetirement) =
            MutationRetirementAck(request.retiredThroughSequence)
    }

    @Test
    fun moveAMutableStore() =
        runTest {
            val api = UserApi()
            val rows = mutableMapOf<Int, User>()
            val userFetcher = Fetcher.of { id: Int -> api.users.getValue(id) }
            val userTable =
                SourceOfTruth.of(
                    nonFlowReader = { id: Int -> rows[id] },
                    writer = { id: Int, user: User -> rows[id] = user },
                    delete = { id: Int -> rows.remove(id) },
                    deleteAll = { rows.clear() },
                )
            val journal = InMemoryMutationJournalStorage()

            lateinit var replaceUser: MutatorRef<UserKey, User, User>
            val mutators =
                mutatorRegistry<UserKey, User> {
                    replaceUser =
                        upsert(
                            id = "replace-user",
                            version = 1,
                            codec = UserCodec,
                            stales = { _, _ -> StaleSet(emptySet(), emptySet()) },
                            project = { _, user -> MutationPresence.Present(user) },
                        )
                }
            val users =
                mutationStore(
                    registry = mutators,
                    server = UserServer(api),
                    keyResolver = { identity -> UserKey(identity.canonicalId.toInt()) },
                    valueCodecVersion = 1,
                    valueCodec = UserCodec,
                ) {
                    fetcher(userFetcher.asStore6Fetcher(key = UserKey::id, value = { it }))
                    persistence(
                        userTable.asStore6SourceOfTruth(
                            namespace = StoreNamespace("users"),
                            key = UserKey::id,
                            local = { it },
                        ),
                    )
                    journalStorage(journal)
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }
            val oldUsers: MutableStore<Int, User> =
                users.asStore5MutableStore(replace = replaceUser, toStoreKey = ::UserKey)

            val response = oldUsers.write<Unit>(StoreWriteRequest.of(1, User("Ada")))
            assertEquals(StoreWriteResponse.Success.Untyped(User("Ada")), response)
            assertEquals(User("Ada"), api.users[1])
            assertEquals(User("Ada"), rows[1])

            assertEquals(
                StoreWriteResponse.Error.Message("The server refused the user."),
                oldUsers.write<Unit>(StoreWriteRequest.of(1, User(""))),
            )
        }
}
