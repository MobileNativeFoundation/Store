# Mutations quickstart

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/mutations/quickstart

Markdown: https\://store.mobilenativefoundation.org/llms/store6/mutations/quickstart.md

Source kind: site-authored; source path: content/docs/store6/mutations/quickstart.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` is a separate artifact, and every public symbol carries
> `@ExperimentalStoreApi`. Its shapes can change or be removed in any release. Read
> the [stability policy](https://store.mobilenativefoundation.org/llms/store6/stability.md) before you adopt it.

> **Note**
>
> **Your mutation endpoint must handle a repeated push.** If the server accepts a push but Store fails
> or dies before the local acknowledgement receipt commits, the last durable phase stays `INFLIGHT`. A
> later explicit drain can push the same generation and `idempotencyKey` again. To replay after
> process death, the journal storage must survive a restart, and the default in memory journal on this
> page doesn't. Once `ACKED` is durable, recovery can repeat adoption, invalidation effects, and
> retirement, but never the push. Keep the endpoint idempotent. See [the
> terms](https://store.mobilenativefoundation.org/docs/store6/mutations#learn-the-terms) and the acknowledgement contract in the [server
> guide](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md).

## Know what you build

A `MutationStore` keeps the usual Store 6 reads and maintenance operations, and sends every app
write through one journaled path. You enqueue a typed intent with `mutate`, observe its optimistic
value on `stream`, and push pending work explicitly with `drain`.

This walkthrough uses the default in memory journal. It queues work while the process is alive, but
it doesn't survive a restart. Install durable journal storage before you rely on replay after
process death. If the read path is new to you, start with the
[Store 6 quickstart](https://store.mobilenativefoundation.org/llms/store6/quickstart.md).

## Provide the five required inputs

The factory shape is
`mutationStore(registry, server, keyResolver, valueCodecVersion, valueCodec) { configure }`. All
five values are factory parameters, not builder options.

| Input               | Contract                                                                                                    |
| ------------------- | ----------------------------------------------------------------------------------------------------------- |
| `registry`          | A `MutatorRegistry<K, V>` containing the named, typed intents this store accepts.                           |
| `server`            | The `MutationServer<K, V>` that your app implements, with `push` and `retire`.                              |
| `keyResolver`       | A `MutationKeyResolver<K>` that rebuilds a key in the current process from the exact durable identity pair. |
| `valueCodecVersion` | The positive schema version used for persisted `V` values. Values below `1` fail before construction.       |
| `valueCodec`        | A pure, deterministic `MutationCodec<V>` that encodes values and decodes the persisted version it receives. |

### Build a minimal registry

`mutatorRegistry` returns a registry, and each registration returns its typed `MutatorRef`. The
example uses `update(id, version, codec, stales, project)`. `project` receives an existing value and
the typed arguments, and `stales` declares the keys or namespaces to invalidate after adoption. The
[mutators guide](https://store.mobilenativefoundation.org/llms/store6/mutations/mutators.md) covers the other registration shapes, presence
rules, and codec evolution.

### Build a minimal server

`MutationServer.push` receives one immutable `MutationPush` generation and returns a `MutationAck`.
`retire` confirms a retirement checkpoint that only moves forward. The example server keeps a
receipt for each `request.idempotencyKey`, so a repeated generation returns the same
acknowledgement without applying the rename twice. A production backend must make the receipt
lookup and the effect atomic.

### Write the resolver and codecs

For a key that you can rebuild from its durable identity, the resolver is one expression:
`MutationKeyResolver { identity -> UserKey(identity.canonicalId) }`. The resolver is required,
because a drain after a restart can't rebuild a `K` without it. Store checks the returned key's
namespace and canonical id against the requested pair before transport.

The mutator argument codec and the value codec both receive the version persisted with their
bytes. When a format changes, keep old decoders until every row that uses them has retired and been
pruned.

## Configure the builder

The lambda must install one fetcher with `fetcher { }`, `fetcherOfResult { }`, or
`fetcher(Fetcher)`. The last registration wins. Omitting all three fails with
`IllegalArgumentException`.

It can also configure these options:

* Core Store options: `persistence`, `bookkeeper`, `telemetry`, `wallClock`,
  `freshnessValidator`, `dispatcher`, `parentScope`, and `maxIdleKeys`, whose default is `128`.
* Mutation options: `conflicts { }`, `journalStorage(...)`, `requireAtomicAcknowledgement()`, and
  `clientId(...)`. `requireAtomicAcknowledgement()` makes the factory fail unless Store can save an
  accepted write [in one
  transaction](https://store.mobilenativefoundation.org/docs/store6/mutations/journal-storage#save-an-accepted-write-in-one-transaction). By
  default the store adopts the client ID in its journal storage, or generates and persists one. Read
  [installation identity](https://store.mobilenativefoundation.org/docs/store6/stability#e-installation-identity) before you set it.

There is no `overlay` option. The mutation engine installs the store's only projection layer. When
`persistence` or `bookkeeper` is unset, the builder creates an in memory default and passes that
same instance to both the delegated Store and the mutation engine. When `journalStorage` is unset,
the builder creates an in memory journal that doesn't survive a process restart. See
[Journal storage](https://store.mobilenativefoundation.org/llms/store6/mutations/journal-storage.md) before taking this path offline.

## Mutate and drain

This program uses the registry, server, resolver, codec, factory, `mutate`, and `drain`. The server
runs in the same process. Its receipt map models the required endpoint behavior, but it doesn't
replace an atomic backend transaction.

```kotlin
@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.mobilenativefoundation.store6.core.Origin
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationKeyResolver
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutationStore
import org.mobilenativefoundation.store6.mutations.mutatorRegistry

private class UserKey(val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")
    override fun canonicalId(): String = id
}

private data class User(val id: String, val name: String)
private data class Rename(val name: String)

private object RenameCodec : MutationCodec<Rename> {
    override fun encode(value: Rename): ByteArray = value.name.encodeToByteArray()

    override fun decode(version: Int, bytes: ByteArray): Rename {
        require(version == 1) { "Unsupported Rename version: $version" }
        return Rename(bytes.decodeToString())
    }
}

private object UserCodec : MutationCodec<User> {
    override fun encode(value: User): ByteArray =
        "${value.id}\n${value.name}".encodeToByteArray()

    override fun decode(version: Int, bytes: ByteArray): User {
        require(version == 1) { "Unsupported User version: $version" }
        val fields = bytes.decodeToString().split('\n', limit = 2)
        require(fields.size == 2) { "Malformed User payload" }
        return User(id = fields[0], name = fields[1])
    }
}

private object UserServer : MutationServer<UserKey, User> {
    private val rows = mutableMapOf("42" to User("42", "Ada"))
    private val receipts = mutableMapOf<String, MutationAck<UserKey, User>>()

    fun load(key: UserKey): User = checkNotNull(rows[key.id])

    override suspend fun push(request: MutationPush<UserKey, User>): MutationAck<UserKey, User> =
        receipts.getOrPut(request.idempotencyKey) {
            when (val mine = request.mine) {
                is MutationPresence.Present -> {
                    rows[request.identity.canonicalId] = mine.value
                    MutationPresentAck<UserKey, User>(
                        authoritative = mine.value,
                        etag = null,
                        canonicalKey = null,
                    )
                }
                MutationPresence.Absent -> error("This example registers no delete mutator.")
            }
        }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(
            confirmedThroughSequence = request.retiredThroughSequence,
        )
}

public fun main(): Unit =
    runBlocking {
        lateinit var renameRef: MutatorRef<UserKey, User, Rename>
        val registry =
            mutatorRegistry<UserKey, User> {
                renameRef =
                    update(
                        id = "rename",
                        version = 1,
                        codec = RenameCodec,
                        stales = { _, _ ->
                            StaleSet(keys = emptySet(), namespaces = emptySet())
                        },
                        project = { user, rename -> user.copy(name = rename.name) },
                    )
            }

        val users =
            mutationStore(
                registry = registry,
                server = UserServer,
                keyResolver = MutationKeyResolver { identity -> UserKey(identity.canonicalId) },
                valueCodecVersion = 1,
                valueCodec = UserCodec,
            ) {
                fetcher { key -> UserServer.load(key) }
            }

        try {
            val key = UserKey("42")
            println("base=${users.get(key).name}")

            val mutationId = users.mutate(key, renameRef, Rename("Grace"))
            val optimistic =
                users.stream(key)
                    .filterIsInstance<StoreResult.Data<User>>()
                    .first { data -> data.origin == Origin.OVERLAY }
            println("mutation=$mutationId optimistic=${optimistic.value.name}")

            // get() reads committed truth, so it still returns Ada before drain.
            println("committed-before-drain=${users.get(key).name}")

            users.drain(key)

            // A new stream after acknowledgement reads the committed echo. An active collector that
            // observes proven source adoption also stops applying the acknowledged optimistic head.
            val confirmed =
                users.stream(key)
                    .filterIsInstance<StoreResult.Data<User>>()
                    .first { data -> data.origin == Origin.SOT || data.origin == Origin.MEMORY }
            println("confirmed=${confirmed.value.name} origin=${confirmed.origin}")
        } finally {
            users.close()
        }
    }
```

`mutate` appends one intent, returns its opaque mutation id, and pushes nothing. `drain(key)` then
runs one idempotent foreground pass for the effective key, independent of any scheduler. It pushes
the pending FIFO prefix once and doesn't retry or back off. It fetches only to resume an intent that
is in conflict.

## Watch OVERLAY become confirmed

The example loads a committed base before it enqueues the update. After `mutate`, a new
`stream(key)` collection observes the projected value with `origin == Origin.OVERLAY`. The point
read right after it still returns `Ada`, because `get` isn't projected.

After `drain(key)` adopts the acknowledgement, the example opens another stream. That collection
sees the server echo with `Origin.SOT` or `Origin.MEMORY`. A collector that is already active stops
applying the acknowledged optimistic value once it observes the proven source adoption. The
[pending write UI guide](https://store.mobilenativefoundation.org/llms/store6/mutations/pending-write-ui.md) covers rendering.

## Next steps

* [Authoring mutators](https://store.mobilenativefoundation.org/llms/store6/mutations/mutators.md) for registration shapes, projection rules,
  and codec evolution.
* [Implementing a MutationServer](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md) for idempotency, acknowledgements,
  and retirement checkpoints.
* [Draining, offline, and restart](https://store.mobilenativefoundation.org/llms/store6/mutations/drain-and-restart.md) for keyed and global
  passes and rebuilding after a restart.
* [Journal storage](https://store.mobilenativefoundation.org/llms/store6/mutations/journal-storage.md) for durable queues across process death.

For Store 6, this page replaces the Store 5
[setup walkthrough](https://store.mobilenativefoundation.org/docs/use-cases/store5/setting-up-store-for-crud-operations) and
[implementation walkthrough](https://store.mobilenativefoundation.org/docs/use-cases/store5/implementing-crud-operations-in-store). Those
pages still cover Store 5.
