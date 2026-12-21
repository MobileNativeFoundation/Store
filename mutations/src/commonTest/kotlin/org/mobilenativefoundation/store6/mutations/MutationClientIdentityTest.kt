@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationClientRecord
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.testing.FakeSourceOfTruth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MutationClientIdentityTest {
    @Test
    fun freshJournals_generateDistinctClientIdsAndIdempotencyKeys() =
        runTest(timeout = 25.seconds) {
            val fixture = IdentityFixture()
            val firstServer = IdentityServer()
            val secondServer = IdentityServer()

            fixture.open(InMemoryMutationJournalStorage(), firstServer).use { store ->
                store.mutate(fixture.key, fixture.append, "+a")
                store.drain(fixture.key)
            }
            fixture.open(InMemoryMutationJournalStorage(), secondServer).use { store ->
                store.mutate(fixture.key, fixture.append, "+a")
                store.drain(fixture.key)
            }

            val first = firstServer.pushes.single()
            val second = secondServer.pushes.single()
            assertEquals(1L, first.clientSequence)
            assertEquals(1L, second.clientSequence)
            assertNotEquals(first.clientId, second.clientId)
            assertNotEquals(first.idempotencyKey, second.idempotencyKey)
            for (push in listOf(first, second)) {
                assertNotEquals(DIRECT_CONSTRUCTION_CLIENT_ID, push.clientId)
                assertTrue(UUID_PATTERN.matches(push.clientId), push.clientId)
                assertTrue(push.idempotencyKey.startsWith("${push.clientId}:1:"))
            }
        }

    @Test
    fun oneJournal_keepsItsGeneratedClientIdAcrossRestart() =
        runTest(timeout = 25.seconds) {
            val fixture = IdentityFixture()
            val storage = InMemoryMutationJournalStorage()
            val server = IdentityServer(online = false)

            fixture.open(storage, server).use { store ->
                store.mutate(fixture.key, fixture.append, "+offline")
                store.drain(fixture.key)
            }
            val beforeRestart = server.pushes.single()
            val persisted = storage.transaction { it.clients() }.single()
            assertEquals(beforeRestart.clientId, persisted.clientId)

            server.online = true
            fixture.open(storage, server).use { store ->
                store.mutate(fixture.key, fixture.append, "+online")
                store.drain(fixture.key)
                assertEquals(emptyList(), store.pending(fixture.key))
            }

            assertEquals(3, server.pushes.size)
            assertEquals(setOf(beforeRestart.clientId), server.pushes.map { it.clientId }.toSet())
            assertTrue(server.pushes[1].idempotencyKey.startsWith("${beforeRestart.clientId}:1:"))
            assertEquals(listOf(1L, 1L, 2L), server.pushes.map { it.clientSequence })
            assertEquals(
                listOf(beforeRestart.clientId),
                storage.transaction { it.clients() }.map(MutationClientRecord::clientId),
            )
        }

    @Test
    fun twoStoresOpenedOverOneFreshJournal_shareOneGeneratedClientRow() =
        runTest(timeout = 25.seconds) {
            val fixture = IdentityFixture()
            val storage = InMemoryMutationJournalStorage()
            val server = IdentityServer()

            val first = fixture.open(storage, server)
            val second = fixture.open(storage, server)
            try {
                assertEquals(emptyList(), first.pending(fixture.key))
                assertEquals(emptyList(), second.pending(fixture.key))
            } finally {
                first.close()
                second.close()
            }
            val generated = storage.transaction { it.clients() }.single().clientId
            assertTrue(UUID_PATTERN.matches(generated), generated)

            fixture.open(storage, server).use { store ->
                store.mutate(fixture.key, fixture.append, "+after")
                store.drain(fixture.key)
            }
            assertEquals(generated, server.pushes.single().clientId)
            assertEquals(
                listOf(generated),
                storage.transaction { it.clients() }.map(MutationClientRecord::clientId),
            )
        }

    @Test
    fun existingLegacyClientRow_isAdoptedWithoutConfiguration() =
        runTest(timeout = 25.seconds) {
            val fixture = IdentityFixture()
            val storage = InMemoryMutationJournalStorage()
            storage.insertClientRow(LEGACY_CLIENT_ID)
            val server = IdentityServer()

            fixture.open(storage, server).use { store ->
                store.mutate(fixture.key, fixture.append, "+legacy")
                store.drain(fixture.key)
            }

            val push = server.pushes.single()
            assertEquals(LEGACY_CLIENT_ID, push.clientId)
            assertTrue(push.idempotencyKey.startsWith("$LEGACY_CLIENT_ID:1:"))
            assertEquals(
                listOf(LEGACY_CLIENT_ID),
                storage.transaction { it.clients() }.map(MutationClientRecord::clientId),
            )
        }

    @Test
    fun drainedLegacyJournal_canMoveToAConfiguredIdThatMustStaySet() =
        runTest(timeout = 25.seconds) {
            val fixture = IdentityFixture()
            val storage = InMemoryMutationJournalStorage()
            storage.insertClientRow(LEGACY_CLIENT_ID)
            val server = IdentityServer()

            fixture.open(storage, server).use { store ->
                store.mutate(fixture.key, fixture.append, "+legacy")
                store.drain(fixture.key)
                assertEquals(emptyList(), store.pending(fixture.key))
            }
            fixture.open(storage, server, clientId = "install-x").use { store ->
                store.mutate(fixture.key, fixture.append, "+moved")
                store.drain(fixture.key)
                assertEquals(emptyList(), store.pending(fixture.key))
            }

            assertEquals(listOf(LEGACY_CLIENT_ID, "install-x"), server.pushes.map { it.clientId })
            assertTrue(server.pushes[0].idempotencyKey.startsWith("$LEGACY_CLIENT_ID:1:"))
            assertTrue(server.pushes[1].idempotencyKey.startsWith("install-x:1:"))
            assertEquals(
                listOf(LEGACY_CLIENT_ID, "install-x"),
                storage.transaction { it.clients() }.map(MutationClientRecord::clientId),
            )

            fixture.open(storage, server).use { store ->
                val failure = assertFails { store.pending(fixture.key) }
                assertTrue(failure.causeChainMentions("clientId"), failure.toString())
            }
        }

    @Test
    fun builderClientId_isStampedIntoPushesAndRows() =
        runTest(timeout = 25.seconds) {
            val fixture = IdentityFixture()
            val storage = InMemoryMutationJournalStorage()
            val server = IdentityServer()

            fixture.open(storage, server, clientId = "install-42").use { store ->
                store.mutate(fixture.key, fixture.append, "+configured")
                store.drain(fixture.key)
            }

            val push = server.pushes.single()
            assertEquals("install-42", push.clientId)
            assertTrue(push.idempotencyKey.startsWith("install-42:1:"))
            assertEquals(
                listOf("install-42"),
                storage.transaction { it.clients() }.map(MutationClientRecord::clientId),
            )
        }

    @Test
    fun ambiguousStorage_requiresAConfiguredClientId() =
        runTest(timeout = 25.seconds) {
            val fixture = IdentityFixture()
            val storage = InMemoryMutationJournalStorage()
            storage.insertClientRow("install-a")
            storage.insertClientRow("install-b")
            val server = IdentityServer()

            fixture.open(storage, server).use { store ->
                val failure =
                    assertFails {
                        store.mutate(fixture.key, fixture.append, "+ambiguous")
                    }
                assertTrue(failure.causeChainMentions("clientId"), failure.toString())
            }
            assertEquals(emptyList(), server.pushes)

            fixture.open(storage, server, clientId = "install-b").use { store ->
                store.mutate(fixture.key, fixture.append, "+selected")
                store.drain(fixture.key)
            }
            assertEquals("install-b", server.pushes.single().clientId)
        }

    @Test
    fun builderClientId_rejectsUnusableValues() {
        val builder = MutationStoreBuilder<MutationsTestKey, String>()
        for (invalid in listOf("", "a:b", "has space", "tab\t", "x".repeat(129))) {
            assertFailsWith<IllegalArgumentException>(invalid) { builder.clientId(invalid) }
        }
        builder.clientId("x".repeat(128))
        builder.clientId(DIRECT_CONSTRUCTION_CLIENT_ID)
    }
}

private fun Throwable.causeChainMentions(text: String): Boolean =
    generateSequence(this) { it.cause }.any { it.message.orEmpty().contains(text) }

// The fixed ID earlier snapshots wrote for every journal; pinned literally as an upgrade contract.
private const val LEGACY_CLIENT_ID: String = "client-0"

private val UUID_PATTERN =
    Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

private suspend fun MutationJournalStorage.insertClientRow(clientId: String) {
    transaction { transaction ->
        transaction.insertClient(
            MutationClientRecord(
                recordVersion = 1,
                clientId = clientId,
                lastAllocatedSequence = 0L,
                retiredThroughSequence = 0L,
                serverConfirmedRetiredThroughSequence = 0L,
                createdAt = 1L,
            ),
        )
    }
}

private class IdentityFixture {
    val key: MutationsTestKey = MutationsTestKey("client-identity")
    lateinit var append: MutatorRef<MutationsTestKey, String, String>
    val registry: MutatorRegistry<MutationsTestKey, String> =
        mutatorRegistry {
            append =
                upsert(
                    id = "append",
                    version = 1,
                    codec = FixtureStringArgsCodec,
                    stales = noStales(),
                ) { base, suffix ->
                    val value = (base as? MutationPresence.Present)?.value.orEmpty()
                    MutationPresence.Present(value + suffix)
                }
        }

    suspend fun open(
        storage: MutationJournalStorage,
        server: MutationServer<MutationsTestKey, String>,
        clientId: String? = null,
    ): MutationStore<MutationsTestKey, String> {
        val sourceOfTruth = FakeSourceOfTruth<MutationsTestKey, String>()
        sourceOfTruth.write(key, "base")
        return mutationStore(
            registry = registry,
            server = server,
            keyResolver = MutationsTestKeyResolver,
            valueCodecVersion = 1,
            valueCodec = FixtureStringArgsCodec,
        ) {
            fetcher { error("client identity scenarios read LocalOnly") }
            persistence(sourceOfTruth)
            journalStorage(storage)
            if (clientId != null) clientId(clientId)
        }
    }
}

private class IdentityServer(
    var online: Boolean = true,
) : MutationServer<MutationsTestKey, String> {
    val pushes: MutableList<MutationPush<MutationsTestKey, String>> = mutableListOf()

    override suspend fun push(
        request: MutationPush<MutationsTestKey, String>,
    ): MutationAck<MutationsTestKey, String> {
        pushes += request
        check(online) { "server is offline" }
        val mine = (request.mine as MutationPresence.Present).value
        return MutationPresentAck(
            authoritative = mine,
            etag = "etag-${request.clientSequence}",
            canonicalKey = null,
        )
    }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(request.retiredThroughSequence)
}

private inline fun <K : org.mobilenativefoundation.store6.core.StoreKey, V : Any, R>
    MutationStore<K, V>.use(block: (MutationStore<K, V>) -> R): R =
    try {
        block(this)
    } finally {
        close()
    }
