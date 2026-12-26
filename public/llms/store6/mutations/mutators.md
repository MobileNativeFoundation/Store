# Authoring mutators

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/mutations/mutators

Markdown: https\://store.mobilenativefoundation.org/llms/store6/mutations/mutators.md

Source kind: site-authored; source path: content/docs/store6/mutations/mutators.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` is a separate artifact, and every public symbol carries
> `@ExperimentalStoreApi`. Its shapes can change or be removed in any release. Read
> the [stability policy](https://store.mobilenativefoundation.org/llms/store6/stability.md) before you adopt it.

## Register named operations

Build a `MutatorRegistry<K, V>` once with `mutatorRegistry { }`. Each operation has a stable `id`, a
typed argument shape, a projector, and a declarative invalidation function. The journal stores the
registered id, the argument version, and the encoded arguments. It never stores a closure from the
`mutate` call site.

The durable registration identity is the id plus the argument version. Duplicate ids and versions
below `1` fail at registration. After the builder produces its registry, it rejects further
registrations. When `mutate` receives a ref, Store validates that the ref belongs to that exact
registry before appending anything to the journal.

## Choose one of five shapes

This example keeps the typed ref that each registration returns. The four codec values are app
implementations of `MutationCodec<UserCommand>`, `MutationCodec<Rename>`,
`MutationCodec<NewUser>`, and `MutationCodec<User>` respectively.

```kotlin
@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.MutationCodec
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutatorRef
import org.mobilenativefoundation.store6.mutations.MutatorRegistry
import org.mobilenativefoundation.store6.mutations.StaleSet
import org.mobilenativefoundation.store6.mutations.mutatorRegistry

private class UserKey(private val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")
    override fun canonicalId(): String = id
}

private data class User(val id: String, val name: String)
private data class Rename(val name: String)
private data class NewUser(val id: String, val name: String)

private sealed interface UserCommand {
    data class Replace(val user: User) : UserCommand
    data object Delete : UserCommand
    data object Decline : UserCommand
}

private data class UserMutators(
    val registry: MutatorRegistry<UserKey, User>,
    val genericRef: MutatorRef<UserKey, User, UserCommand>,
    val updateRef: MutatorRef<UserKey, User, Rename>,
    val createRef: MutatorRef<UserKey, User, NewUser>,
    val deleteRef: MutatorRef<UserKey, User, Unit>,
    val upsertRef: MutatorRef<UserKey, User, User>,
)

private fun noStales(): StaleSet<UserKey> =
    StaleSet(keys = emptySet(), namespaces = emptySet())

private fun buildUserMutators(
    userCommandCodec: MutationCodec<UserCommand>,
    renameCodec: MutationCodec<Rename>,
    newUserCodec: MutationCodec<NewUser>,
    userCodec: MutationCodec<User>,
): UserMutators {
    lateinit var genericRef: MutatorRef<UserKey, User, UserCommand>
    lateinit var updateRef: MutatorRef<UserKey, User, Rename>
    lateinit var createRef: MutatorRef<UserKey, User, NewUser>
    lateinit var deleteRef: MutatorRef<UserKey, User, Unit>
    lateinit var upsertRef: MutatorRef<UserKey, User, User>

    val registry =
        mutatorRegistry<UserKey, User> {
            genericRef =
                mutator(
                    id = "user-command",
                    version = 1,
                    codec = userCommandCodec,
                    stales = { _, _ -> noStales() },
                    project = { _, command ->
                        when (command) {
                            is UserCommand.Replace -> MutationPresence.Present(command.user)
                            UserCommand.Delete -> MutationPresence.Absent
                            UserCommand.Decline -> null
                        }
                    },
                )

            updateRef =
                update(
                    id = "rename-user",
                    version = 1,
                    codec = renameCodec,
                    stales = { _, _ -> noStales() },
                    project = { user, rename -> user.copy(name = rename.name) },
                )

            createRef =
                create(
                    id = "create-user",
                    version = 1,
                    codec = newUserCodec,
                    stales = { _, _ -> noStales() },
                    project = { args -> User(id = args.id, name = args.name) },
                )

            deleteRef =
                delete(
                    id = "delete-user",
                    stales = { _, _ -> noStales() },
                )

            upsertRef =
                upsert(
                    id = "put-user",
                    version = 1,
                    codec = userCodec,
                    stales = { _, _ -> noStales() },
                    project = { _, user -> MutationPresence.Present(user) },
                )
        }

    return UserMutators(
        registry = registry,
        genericRef = genericRef,
        updateRef = updateRef,
        createRef = createRef,
        deleteRef = deleteRef,
        upsertRef = upsertRef,
    )
}
```

### `mutator`

The generic shape accepts
`project: (MutationPresence<V>, A) -> MutationPresence<V>?` with `stales`. It can produce a present
value, project absence, or decline. Use it when the narrower helpers can't express the operation.

### `update`

`update` transforms an existing `V`. If the confirmed base is `Absent`, the helper returns `null`
and declines the intent. Your projector never has to invent a missing value.

### `create`

`create` builds a `V` from its arguments alone. It ignores the confirmed base and wraps the result
in `Present`.

### `delete`

`delete` always projects `Absent`, so it can always drain. It takes no version and no codec. Store
owns its fixed `Unit` codec at version 1, which encodes to zero bytes. A durable delete row with
another argument version or any argument bytes is a normalized `CODEC` failure.

### `upsert`

`upsert` receives the confirmed `MutationPresence<V>` and must return a `MutationPresence<V>` that
isn't null. It can project `Present` or `Absent`, but it can't decline.

## Express presence explicitly

Mutation values don't use a nullable `V`. The base, the optimistic value, and the adopted value are
each `Present` or `Absent`. A projector can return either state, or `null`:

| Projector result                  | Meaning                                          |
| --------------------------------- | ------------------------------------------------ |
| `MutationPresence.Present(value)` | The entity should exist with `value`.            |
| `MutationPresence.Absent`         | The entity should not exist. This is a deletion. |
| `null`                            | Decline this intent without applying it.         |

A declined intent at the head of the queue stays pending and blocks only the later intents for the
same effective key. It isn't a delete, and Store doesn't skip it to reach later work for that key.
As a base, `Absent` is also a precondition. It means apply only while the entity is still absent,
not write unconditionally.

## Keep projectors pure

`project` runs synchronously while the mutation engine applies its overlay. Store can call it
repeatedly, or at the same time for different keys. So it must be a pure, deterministic function of
`(base, args)` that doesn't block. Don't read clocks, random generators, or mutable shared state,
don't perform I/O, and don't call back into Store.

> **Note**
>
> **A projector or `stales` function that throws parks the intent.** Store reports the exact throwable
> through `MutationStore.poisoned`, records a normalized durable `PROJECTION` failure, and never sends
> that intent again. The throwable itself doesn't survive a restart. Read the durable dead letter, and
> [discard or requeue it](https://store.mobilenativefoundation.org/docs/store6/mutations/inspection#discard-or-requeue-a-dead-letter) after
> you fix the function.

The core `Overlay` contract has its own safeguard. If its `apply` or `changes` contract is broken,
projection ends for that key, and projected streams fail with an internal exception. Store never
falls back to an unprojected value.

## Declare invalidation with `stales`

`stales(key, args)` returns data. It isn't an effect callback. It must be pure, so equal inputs
produce structurally equal `StaleSet` values. Before the intent's first push, Store copies the
result, normalizes keys to their full durable identity pairs, removes duplicates, sorts them, and
persists immutable effect records. Return the keys whose confirmed values become stale and any whole namespaces that
must be invalidated after adoption.

## Keep refs with their registry

`MutatorRef<K, V, A>` binds the key, value, and argument types at the Kotlin call site. It also
carries an internal ownership token. Passing a ref from another registry instance to `mutate`
throws `IllegalArgumentException` before the journal append, even if that registry has the same id.
Ownership follows the registry instance, not the id string.

Keep the registry and its refs together, as the example's `UserMutators` does. Rebuilding an
equivalent registry creates new ownership, so its refs don't work with the registry that built the
`MutationStore`.

## Version argument codecs

Every registration except `delete` supplies a positive argument version and a `MutationCodec<A>`.
Encoding and decoding must be pure and deterministic for a given version. Store copies encoded
output before it keeps it, and passes a fresh copy of the bytes into every decode. So codec code
can't change a stored retry generation through a shared array.

Only add codec versions. Never remove one early. `decode(version, bytes)` receives the version
persisted with the row, which can be older than the registered version. Add a new format version,
and keep every older decoder until all rows that use it have retired and been pruned.

`decode` must read every array that `encode` returns. If a codec can't decode the stored
arguments of a queued write, Store moves the write to `deadLetters()` with the kind `CODEC` and
doesn't send it.

## Prove purity

The [`MutatorPurityContractKit`](https://store.mobilenativefoundation.org/llms/store6/mutations/testing.md) registers the exact projector under
test and runs it against fresh representative samples. Its inherited checks cover repeated
determinism, matching independent replays of two steps, independence from call count, changes to
named shared state, and input mutation. The two step check doesn't require idempotence. Append and
increment projectors pass when both independent replays agree.

The kit can't discover arbitrary shared state. Supply a probe for each external value the projector
could read, and make the production projector and the registered test subject the same function.
