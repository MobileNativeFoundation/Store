# Mutations: the journaled write path

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/mutations

Markdown: https\://store.mobilenativefoundation.org/llms/store6/mutations.md

Source kind: site-authored; source path: content/docs/store6/mutations/index.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` is a separate artifact, and every public symbol carries
> `@ExperimentalStoreApi`. Its shapes can change or be removed in any release.
> `store6-mutations-sqldelight` and `store6-mutations-testing` are experimental too, with
> `@ExperimentalStoreApi` on their public declarations. The SQLDelight adapter also opts in to
> `@DelicateStoreApi`, because it implements the mutation journal storage seam.
>
> The first graduation review is at 6.1, and the target for graduation is roughly 6.3. Graduation
> requires an unchanged API across two consecutive minors, passing crash matrix and soak tests in apps
> that represent production use, and reports from at least three external production adopters. See
> [Stability](https://store.mobilenativefoundation.org/llms/store6/stability.md) and the [roadmap](https://store.mobilenativefoundation.org/llms/store6/roadmap.md).

## Learn the terms

* **Intent**: one queued write.
* **Generation**: one immutable version of the push request for an intent.
* **`INFLIGHT`**: a push may have been sent, and the journal holds no acknowledgement.
* **`ACKED`**: the journal holds the acknowledgement.
* **Adoption**: Store applies the acknowledged result. It writes the acknowledged value, or clears
  the key when the server confirms a deletion.
* **Retirement**: the intent is finished and leaves the queue.

> **Note**
>
> **Server acceptance and a durable `ACKED` phase are separate.** If the server accepts a push but
> Store fails or dies before the local acknowledgement receipt commits, the last durable phase stays
> `INFLIGHT`. A later explicit drain can push the same generation and `idempotencyKey` again. To
> replay after process death, the journal storage must survive a restart. Once `ACKED` is durable,
> recovery can repeat adoption, invalidation effects, and retirement, but it never pushes that
> generation again. Your server endpoint must be idempotent.

## Use a MutationStore as a Store

`mutationStore(...)` returns a `MutationStore<K, V>`, which implements `Store<K, V>` by delegation.
Its `stream`, `get`, invalidation, clearing, and `close` behavior follows the core
[read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md).

The mutation facade adds:

* `mutate(key, ref, args)`, which appends a typed intent and returns its opaque mutation id.
* `drain(key)` and `drain()`, which run foreground passes over pending work.
* `pending(key)`, `pendingWrites()`, and `deadLetters()` for durable inspection.
* `discardDeadLetter(id)` and `requeueDeadLetter(id)` for writes that the store no longer sends.
* `poisoned`, `events`, and `keyEvents`, three advisory flows. In that order, they report
  projector and `stales` failures, mutation lifecycle events, and core Store writes, invalidations,
  and deletions.

The facade hides the raw engine write handle. `runtime()` on a `MutationStore` returns `null`, so
app writes can't bypass the journal.

The factory takes five required inputs. Optional core Store configuration goes in the builder. The
builder has no overlay option, because the mutation engine installs the Store's only overlay.

```kotlin
@OptIn(ExperimentalStoreApi::class)   // required: the whole module is experimental
val users = mutationStore(
    registry = registry,
    server = server,
    // Restart-safe key recovery is compile-time required. For keys reconstructible from the
    // identity pair, the resolver is one line:
    keyResolver = MutationKeyResolver { identity -> UserKey(identity.canonicalId) },
    valueCodecVersion = 1,
    valueCodec = userJsonCodec,
) {
    fetcher { key -> api.load(key) }
}

users.mutate(key, renameRef, Rename("new name"))   // journaled, the only write path
users.drain(key)                                   // push pending intents and adopt each ack
```

`mutate` appends but doesn't push. `drain(key)` runs one foreground pass for the effective key,
independent of any scheduler. It pushes the pending FIFO prefix once and doesn't retry or back off.

## Follow a write end to end

1. **Register typed intents.** Build a `MutatorRegistry` once. Every durable operation has a name,
   an argument codec, a projection, and an invalidation set. A closure at the call site never
   becomes a durable intent. See [Authoring mutators](https://store.mobilenativefoundation.org/llms/store6/mutations/mutators.md).
2. **Append to the journal.** `mutate` records the intent and returns its opaque id. The default
   `InMemoryMutationJournalStorage` doesn't survive a restart. Install the SQLDelight storage, or
   another conforming durable implementation, when queued writes must survive process death. See
   [Journal storage](https://store.mobilenativefoundation.org/llms/store6/mutations/journal-storage.md).
3. **Observe the optimistic value.** `stream` applies pending intents through the Store's only
   overlay. When the projection changes the value, the frame has `origin == Origin.OVERLAY`,
   `age = Duration.ZERO`, and `isStale = false`. `get` isn't projected, so collect `stream` when the
   UI must see its own write. See [Pending write UI](https://store.mobilenativefoundation.org/llms/store6/mutations/pending-write-ui.md).
4. **Push one foreground pass.** `drain(key)` sends pending work to the `MutationServer` that your
   app implements. Each attempt generation carries an idempotency key that stays the same across
   transport retries. See [Implementing a MutationServer](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md) and
   [Draining, offline, and restart](https://store.mobilenativefoundation.org/llms/store6/mutations/drain-and-restart.md).
5. **Record, adopt, apply effects, then retire.** Store records the complete acknowledgement receipt
   and the `ACKED` phase atomically, before local adoption. It then adopts the server's presence,
   completes the intent's invalidation effects, and retires the journal row. Recovery from `ACKED`
   or a later phase can repeat those local steps, but never the push. If the SQLDelight adapters
   share one driver, adoption [commits in one
   transaction](https://store.mobilenativefoundation.org/docs/store6/mutations/journal-storage#save-an-accepted-write-in-one-transaction)
   and isn't repeated after that. A later retirement checkpoint lets the server confirm how much
   history the journal can prune. After adoption, the server echo becomes the committed value. An
   active collector that observes the proven source adoption stops applying the acknowledged
   optimistic value, and later queued writes stay projected over the echo.

Conflict handling is optional. Without a registered merge, the server value wins, and you can't
remove that final step. With a merge, the policy can retry a new generation or accept the server
value. See [Conflict resolution](https://store.mobilenativefoundation.org/llms/store6/mutations/conflicts.md).

## Find each topic

The mutations section has eleven pages, in the order you adopt them:

| Page                                                                                                                  | Scope                                                                                                                                       |
| --------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| [Mutations quickstart](https://store.mobilenativefoundation.org/llms/store6/mutations/quickstart.md)                  | Configure the five required factory inputs, enqueue the first intent, and drain it.                                                         |
| [Authoring mutators](https://store.mobilenativefoundation.org/llms/store6/mutations/mutators.md)                      | Register the generic mutator and the typed update, create, delete, and upsert operations. Define presence, purity, and codec version rules. |
| [Pending write UI](https://store.mobilenativefoundation.org/llms/store6/mutations/pending-write-ui.md)                | Render `Origin.OVERLAY` state, and know the difference between `stream` and `get`.                                                          |
| [Implementing a MutationServer](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md)             | Implement push and retirement transport, idempotency, conflicts, and acknowledgements of presence or absence.                               |
| [Conflict resolution](https://store.mobilenativefoundation.org/llms/store6/mutations/conflicts.md)                    | Select preconditions, retry merged generations, and understand the final server value step.                                                 |
| [Aliases and canonical rekeying](https://store.mobilenativefoundation.org/llms/store6/mutations/aliases.md)           | Follow a provisional identity through its durable alias edge to the server's canonical identity.                                            |
| [Draining, offline, and restart](https://store.mobilenativefoundation.org/llms/store6/mutations/drain-and-restart.md) | Choose keyed or global drains, and rebuild durable identities after a restart.                                                              |
| [Background work](https://store.mobilenativefoundation.org/llms/store6/mutations/background-work.md)                  | Schedule pending mutation work across connectivity changes and app lifetimes.                                                               |
| [Journal storage](https://store.mobilenativefoundation.org/llms/store6/mutations/journal-storage.md)                  | Choose the default in memory storage, install SQLDelight storage, or implement the storage seam.                                            |
| [Inspection and observability](https://store.mobilenativefoundation.org/llms/store6/mutations/inspection.md)          | Read pending work, discard or requeue dead letters, and separate durable state from advisory flows.                                         |
| [Testing mutations](https://store.mobilenativefoundation.org/llms/store6/mutations/testing.md)                        | Certify storage behavior, and exercise projector purity and crash boundaries.                                                               |

> **Note**
>
> Base settlement logic on durable inspection, not telemetry. Read `pending`, `pendingWrites`, and
> `deadLetters` for the durable state. `events` is best effort, has no replay, and can drop older
> entries under pressure. The [inspection page](https://store.mobilenativefoundation.org/llms/store6/mutations/inspection.md) defines the
> inspection functions and the event flows.

## Move from Store 5 MutableStore

Store 6 replaces the Store 5 write setup with one factory and one journaled path:

| Store 5 responsibility                                            | Store 6 mutation path                                                       |
| ----------------------------------------------------------------- | --------------------------------------------------------------------------- |
| Write lambdas for each request on `MutableStore`                  | Named, typed intents registered once in a `MutatorRegistry`                 |
| Transport through `Updater.post`                                  | A `MutationServer` that your app implements, called by `drain`              |
| Bookkeeping or an outbox for failed syncs that you built yourself | The mutation journal, with `pendingWrites()` and `deadLetters()` inspection |

See [Migrating from Store 5](https://store.mobilenativefoundation.org/llms/store6/migration/from-store5.md) and the
[Store 5 component map](https://store.mobilenativefoundation.org/llms/store6/migration/component-map.md) for the steps. The mutation path is
experimental, even though it replaces a stable Store 5 write setup.

> **Tip**
>
> **Next:** the [Mutations quickstart](https://store.mobilenativefoundation.org/llms/store6/mutations/quickstart.md) builds a complete write path
> from intent registration through acknowledgement.
