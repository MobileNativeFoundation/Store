# Draining, offline, and restart

Canonical page: https\://store.mattramotar.dev/docs/store6/mutations/drain-and-restart

Markdown: https\://store.mattramotar.dev/llms/store6/mutations/drain-and-restart.md

Source kind: site-authored; source path: content/docs/store6/mutations/drain-and-restart.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` is a separate artifact, and every public symbol carries
> `@ExperimentalStoreApi`. Its shapes can change or be removed in any release before beta01. Read the [stability
> policy](https://store.mattramotar.dev/llms/store6/stability.md) before you adopt it.

> **Note**
>
> **A mutation endpoint must accept the same push twice.** Remote acceptance followed by process death
> before the local acknowledgement receipt commits leaves the intent `INFLIGHT`. Restart can replay
> the same immutable generation with the same idempotency key. Once the receipt is durable, restart
> can repeat adoption, effect application, or retirement finalization, but it doesn't push that
> generation again. The endpoint must treat a repeated `idempotencyKey` as the same request. The
> [server guide](https://store.mattramotar.dev/llms/store6/mutations/server.md) defines the full acknowledgement contract.

## What a drain is

`drain(key)` runs one idempotent foreground pass for the key's terminal canonical identity. It
captures the unprojected confirmed base, then pushes the pending prefix once in durable client
sequence FIFO order. The pass does not retry a failed push or wait for backoff. It fetches only to
resume an intent that is in conflict. See [Conflict resolution](https://store.mattramotar.dev/llms/store6/mutations/conflicts.md).

`drain()` is the global form. It takes a snapshot of the durable identities in the journal,
reconstructs each key through the resolver, and validates the returned namespace and canonical id.
If an identity cannot be resolved, Store records an `IDENTITY` failure. If the first pending intent
for that identity isn't acknowledged yet, Store durably parks it and continues with other
identities. If the confirmed value of a key can't be read, or the refresh of a write in conflict
fails, that write stays queued, `events` reports `MutationFailed`, and the pass continues with other
work. `drain(key)` throws the exception instead. Within an effective identity, processing is
deterministic by durable client sequence. There is no promised order across keys.

> **Note**
>
> The mutation engine does not schedule background work by itself. Call `drain(key)` or `drain()` from
> an app owned trigger, or connect the optional drain coordinator to a scheduler. Each drain is a
> bounded pass. Don't call `mutate` or a drain inside `runBlocking` on a thread that the store or its
> journal needs, because the call can deadlock. See [Background
> work](https://store.mattramotar.dev/llms/store6/mutations/background-work.md) for lifecycle and scheduling setup.

## Namespace ownership

Once transport becomes possible or its result is uncertain, that execution owns its
`(clientId, namespace)` lane until it parks or retires. A keyed drain for another key in the same
namespace returns without transport. Work in another namespace remains eligible to progress.

After cancellation, remote acceptance can be unknown once a generation is `INFLIGHT`. The next
explicit drain or restart must resend that exact immutable generation before a later key in the
same namespace can reach transport.

**Namespace ownership prevents leapfrogging**

An uncertain head generation in Namespace A blocks a later key, while an eligible head in Namespace B can push and retire.

* NAMESPACE A
* NAMESPACE B
* Head generation
* acceptance uncertain
* Later key
* blocked behind owner
* Eligible head
* Push and retire
* Lane owner
* Blocked work
* Eligible work

[Open full-size diagram](https://store.mattramotar.dev/diagrams/namespace-ownership.html)

The ordering unit is the durable client sequence within one effective identity. Namespace
ownership stops a later write from overtaking an earlier one after transport begins. It doesn't create a global order
between unrelated keys.

## Durable identity and the resolver

A key's durable identity is exactly `(namespace.value, canonicalId())`. Hashes, object identity,
and the key's Kotlin class are not durable identity. See [Designing keys](https://store.mattramotar.dev/llms/store6/key-design.md)
for the corresponding `StoreKey` contract.

`MutationKeyResolver<K>` is a required `mutationStore` input because a global drain after restart
must reconstruct an in process key from that pair. Its `resolve` function is suspending, can do
I/O, and is never invoked while the journal transaction is held. `CancellationException` is always
thrown again.

If you can rebuild a key from its identity pair, the resolver can be one expression. For an app owned catalog,
a map lookup returns `null` when the pair is unknown:

```kotlin
val reconstructible =
    MutationKeyResolver<UserKey> { identity -> UserKey(identity.canonicalId) }

val lookupBacked =
    MutationKeyResolver<UserKey> { identity ->
        knownKeys[identity.namespace to identity.canonicalId]
    }
```

Store compares both `resolved.namespace.value` and `resolved.canonicalId()` verbatim with the
requested pair before transport. A resolver that returns `null`, throws a non cancellation
exception, or returns either component incorrectly produces an `IDENTITY` failure. Do not
normalize, hash, or infer either component inside the resolver unless that transformation is
already the key's exact durable identity rule.

## Restart and hydration

Install durable journal storage before treating the queue as restart safe. Leaving
`journalStorage` unset creates an in memory journal owned by the mutation store, so pending work disappears with
the process. A replacement store must open the same durable storage or database. See
[Journal storage](https://store.mattramotar.dev/llms/store6/mutations/journal-storage.md) for the storage contract.

On first use, the replacement store reads one coherent durable snapshot and rebuilds its process
caches. Decode work happens after the storage transaction returns, and hydration itself emits no
overlay or alias revision. Pending work then remains available to an explicit drain.

Only one open store in a process can use a journal under a given client ID. A second store normally
fails with `IllegalStateException` on its first read or write. [Open one store for each
journal](https://store.mattramotar.dev/docs/store6/mutations/journal-storage#open-one-store-for-each-journal) names the cases
that Store doesn't detect. To replace a store, close it first, and give the new one the same
mutators and an equivalent key resolver. A drain moves a write to dead letters when the store can't
resolve its key or doesn't have its mutator.

After a restart, a drain replays an `INFLIGHT` generation and resumes the local steps of an `ACKED`
one, as the note at the top of this page describes.

The app can stop after the server accepted a write and before Store finished adopting it. The next
drain then does one of the following:

* **If the journal holds the server's answer**, the drain resumes the adoption. It keeps a newer value
  that the reopened store has fetched. It can still replace a value that was fetched before the app
  stopped.
* **If the journal doesn't hold the answer**, the drain sends the write again. The value that the
  server accepts can replace any value that was fetched in the meantime.

If a value was replaced this way, Store marks the key stale, and the next read with the default
freshness policy fetches it again. [Stability](https://store.mattramotar.dev/docs/store6/stability#mutations) lists the cases in
which Store records the accepted value as fresh instead. To get the server's value for certain, read
the key with `Freshness.MustBeFresh` after that drain. [One shared SQLDelight
driver](https://store.mattramotar.dev/docs/store6/mutations/journal-storage#save-an-accepted-write-in-one-transaction) makes the
time in which this can happen shorter.

## Backoff is internal

Mutation pacing uses an internal exponential backoff with jitter. You can't configure it. The engine
doesn't schedule a wake up by itself. A later app owned trigger still has to call a drain.

A keyed `drain(key)` bypasses the backoff wait. Each selected head in its captured
prefix gets at most one transport attempt. The global `drain()` sweep respects the internal
eligibility window and continues across other eligible identities. Neither form loops until a
failed push succeeds.

When you know that the cause of the failures is gone, for example because the network returned, call
`drain(overrideBackoff = true)`. It is the global sweep, but it also attempts writes whose backoff
is still open. While a write is failed, one drain sends only that write's key in its namespace, so
other keys wait for the next drain. Don't call it in a loop during an outage.

This differs from the core read engine, which gives a fetcher zero automatic retries and zero
backoff. A failed read is retried only by new demand, by policy inside your fetcher, or by an open
`MaxAge` stream. A mutation push is retried only when your code or a scheduler triggers another
drain. Internal pacing can delay its eligibility in a global sweep.

## Observing progress

Treat `pending(key)`, `pendingWrites()`, and `deadLetters()` as the durable record. The `events`
flow is an advisory lifecycle feed within the process. It has no replay and can drop old events
under pressure. It is not a settlement or retry protocol. See [Inspecting
mutations](https://store.mattramotar.dev/llms/store6/mutations/inspection.md) for the state and recovery surfaces.
