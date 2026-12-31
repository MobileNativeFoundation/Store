# Inspection and observability

Canonical page: https\://store.mattramotar.dev/docs/store6/mutations/inspection

Markdown: https\://store.mattramotar.dev/llms/store6/mutations/inspection.md

Source kind: site-authored; source path: content/docs/store6/mutations/inspection.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` is a separate artifact, and every public symbol carries
> `@ExperimentalStoreApi`. Its shapes can change or be removed in any release before beta01. Read the [stability
> policy](https://store.mattramotar.dev/llms/store6/stability.md) before you adopt it.

> **Note**
>
> **An acknowledgement event is not settlement.** Remote acceptance followed by process death before
> the local acknowledgement receipt commits leaves the intent `INFLIGHT`. Restart can replay the same
> immutable generation with the same idempotency key. Once the receipt is durable and
> `MutationAcknowledged` can be emitted, restart can repeat adoption, effect application, or
> retirement finalization, but it doesn't push that generation again. The endpoint must treat a
> repeated `idempotencyKey` as the same request. The [server guide](https://store.mattramotar.dev/llms/store6/mutations/server.md)
> defines this contract.

## Two kinds of observability

Mutation inspection separates facts read from the journal from best effort signals:

| Surface                                            | Lifetime                                                                                                       | Use                                                                   |
| -------------------------------------------------- | -------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------- |
| `pending(key)`, `pendingWrites()`, `deadLetters()` | Truthful snapshots reconstructed from the journal. With durable journal storage, they survive process restart. | Reconciliation, recovery, and settlement decisions.                   |
| `events`                                           | Mutation lifecycle telemetry within the process, with no replay and a bounded buffer.                          | Logging, diagnostics, and live UI hints.                              |
| `poisoned`                                         | Reports within the process that carry the exact throwable, with a replay window of 16.                         | Diagnose a projector or `stales` function that violated its contract. |
| `keyEvents`                                        | Core writer notifications within the process, with no replay and a bounded buffer.                             | Observe delegated Store writes, invalidations, and deletions.         |

The default in memory journal does not survive process death. Install durable storage before
depending on inspection after restart. See [Journal storage](https://store.mattramotar.dev/llms/store6/mutations/journal-storage.md).

> **Note**
>
> **Never build settlement logic on `events`, `poisoned`, or `keyEvents`.** Signals can be dropped,
> collectors can start too late, and restart supplies no completed history. A flow is never a drain,
> acknowledgement, retry, or settlement protocol. Read the journal through the inspection functions.

## Durable inspection

### `pending(key)`

`pending(key)` returns the current nonterminal intents for the key's terminal identity in durable
client sequence FIFO order. Alias traversal uses durable identity pairs only. Inspection never
reconstructs a `K`, never calls the resolver, and therefore cannot fail because a canonical key is
unresolvable.

### `pendingWrites()`

`pendingWrites()` returns every nonterminal active intent across all durable identities in durable
client sequence order. It is a snapshot, not a subscription. Retired history never appears.

### `deadLetters()`

`deadLetters()` returns only durably `PARKED` intents. Parking is legal only before a successful
acknowledgement is durably recorded. Once parked, that client sequence never reenters the
executable FIFO. Retired history and work after acknowledgement don't appear here.

`DeadLetter.acceptance` shows what the journal knows about the server's answer:

| Acceptance     | Meaning                                                                                                              |
| -------------- | -------------------------------------------------------------------------------------------------------------------- |
| `NOT_ACCEPTED` | The intent was never sent, or the server answered its last generation with a conflict or refused it.                 |
| `UNKNOWN`      | The last generation was prepared for sending, and the journal has no answer for it. The server can have accepted it. |
| `ACCEPTED`     | The server acknowledged the intent, but Store could not use the acknowledgement and did not record it as successful. |

### Discard or requeue a dead letter

Store never resumes a dead letter. Read its `failure`, fix the cause, and then choose one of these
calls. Neither calls the server or the key resolver.

* `discardDeadLetter(mutationId)` permanently removes the dead letter and its journal rows. It
  doesn't change the value in the store. If the acceptance isn't `NOT_ACCEPTED`, read the key with
  `Freshness.MustBeFresh` to get the server's value. The call returns `false` if there is no such
  dead letter.
* `requeueDeadLetter(mutationId)` replaces the dead letter with a new intent that has the same key,
  mutator, and arguments, at the end of the queue. If the server redirected the key, the new intent
  uses the redirected key. The call returns the new mutation ID, or `null` if
  there is no such dead letter. A later drain runs the mutator on the confirmed value at that time.

The new intent has a new idempotency key, so the server can't recognize it as a repeat. Requeueing
therefore depends on the acceptance:

* `NOT_ACCEPTED` can be requeued.
* `UNKNOWN` needs `requeueDeadLetter(mutationId, allowDuplicate = true)`. The server can then apply
  the write twice.
* `ACCEPTED` can't be requeued.

If the acceptance doesn't permit the requeue, the mutator isn't registered, or its codec can't
decode the stored arguments, the call throws `IllegalStateException` and the dead letter stays.

### The five public pending states

Five public states cover the six nonterminal durable execution phases:

| Public state       | Durable phase           |
| ------------------ | ----------------------- |
| `PENDING`          | `UNPREPARED` or `READY` |
| `INFLIGHT`         | `INFLIGHT`              |
| `REFRESHING`       | `REFRESH_REQUIRED`      |
| `ADOPTING`         | `ACKED`                 |
| `APPLYING_EFFECTS` | `EFFECTS_PENDING`       |

A parked execution appears only in `deadLetters()`. A retired execution appears in neither
pending inspection nor dead letters.

### `PendingIntent` fields

| Field                  | Meaning                                                |
| ---------------------- | ------------------------------------------------------ |
| `namespace`            | Verbatim effective namespace.                          |
| `canonicalId`          | Verbatim effective canonical id.                       |
| `mutationId`           | Opaque public id assigned at enqueue.                  |
| `mutatorId`            | Registered mutator storage identity.                   |
| `state`                | Public mapping of the current active execution phase.  |
| `attempt`              | Completed network attempts for the current generation. |
| `createdAtEpochMillis` | Durable enqueue time in Unix epoch milliseconds.       |

## The failure taxonomy

`MutationFailureKind` is an append only classification with ten broad kinds:

| Kind          | Meaning                                                                                                                                                                                                                         |
| ------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `IDENTITY`    | The key resolver returned `null`, threw, or returned a mismatched identity pair.                                                                                                                                                |
| `CODEC`       | The codec could not encode a value or decode stored bytes, or the stored mutator is not registered. If `detail` is `ack-value-encode`, the server accepted the write and the codec could not encode the value that it returned. |
| `PROJECTION`  | A registered projector or `stales` function threw before transport.                                                                                                                                                             |
| `PROTOCOL`    | The backend violated the acknowledgement, alias, or retirement checkpoint protocol.                                                                                                                                             |
| `CONFLICT`    | A precondition conflict ended the intent because policy threw or the repeat bound was reached.                                                                                                                                  |
| `REJECTED`    | The server refused the write for good. `MutationServer.push` threw `MutationRejectedException`.                                                                                                                                 |
| `TRANSPORT`   | `MutationServer.push` threw an exception that is not a conflict, a refusal, or a cancellation, `MutationServer.retire` threw a non cancellation failure, or the refresh that a conflicted intent needs failed.                  |
| `ADOPTION`    | Writing a durable acknowledgement into Store failed.                                                                                                                                                                            |
| `EFFECT`      | Applying a durable invalidation effect to its target failed.                                                                                                                                                                    |
| `PERSISTENCE` | A journal storage operation failed, or Store could not read the confirmed value before the first push of an intent.                                                                                                             |

6.0.0-alpha04 adds `REJECTED`. An earlier version of Store can't use a journal that holds a write with
this failure. Before an app goes back to an earlier version, discard those writes with
`discardDeadLetter`.

`MutationFailure` is normalized and restart safe. A raw `StoreError` or `Throwable` is never
persisted or carried by it. Store removes stack trace lines and remaining ISO control characters,
then truncates at a Unicode code point boundary. `detail` is at most 128 UTF-8 bytes and `message`
is at most 1,024 UTF-8 bytes. `occurredAtEpochMillis` records Unix epoch milliseconds.

## Advisory events

`events` is a read only `SharedFlow<MutationEvent>` with replay `0`, extra buffer capacity `64`,
and `DROP_OLDEST` overflow. Store emits with nonblocking `tryEmit` only. A new collector receives
no history, restart replays nothing, and no event carries a raw `Throwable` or `StoreError`.

Events scoped to an intent carry a `mutationId` and durable identity pair:

| Event                      | Observation                                                                                                 |
| -------------------------- | ----------------------------------------------------------------------------------------------------------- |
| `MutationEnqueued`         | The intent durably entered the journal.                                                                     |
| `MutationAttempted`        | A transport invocation began after `INFLIGHT` became durable.                                               |
| `MutationConflictObserved` | The backend reported a precondition conflict.                                                               |
| `MutationAcknowledged`     | A successful acknowledgement became durable.                                                                |
| `MutationAdopted`          | The durable acknowledgement was adopted into Store.                                                         |
| `MutationEffectApplied`    | An invalidation effect reached `APPLIED`.                                                                   |
| `MutationEffectSkipped`    | Conflict server wins moved an invalidation effect to `SKIPPED`.                                             |
| `MutationFailed`           | A retryable failure retained an active intent instead of parking it.                                        |
| `MutationParked`           | The intent durably parked and left the executable FIFO.                                                     |
| `MutationDiscarded`        | A dead letter was discarded or requeued. `requeuedAs` holds the new mutation ID, or `null` after a discard. |
| `MutationRetired`          | The intent retired and advanced the contiguous local high water.                                            |

A later release can add events, so keep an `else` branch in a `when` over `MutationEvent`.

Checkpoint events are scoped to a client and don't include a mutation identity or generation:

| Event                         | Observation                                                                                                                      |
| ----------------------------- | -------------------------------------------------------------------------------------------------------------------------------- |
| `MutationCheckpointConfirmed` | A validated retirement checkpoint receipt was persisted.                                                                         |
| `MutationCheckpointFailed`    | A non cancellation checkpoint transport, protocol, or persistence failure occurred without creating a failure row for an intent. |

Collect for a lifetime your application owns. This example stops after 30 seconds and treats the
output only as diagnostics:

```kotlin
withTimeoutOrNull(30_000L) {
    mutations.events.collect { event ->
        println(event::class.simpleName ?: "MutationEvent")
    }
}
// Dropped events are expected under pressure. Reconcile with durable inspection.
```

## The poisoned flow

`poisoned` reports a throw from a projector or a `stales` function as a `PoisonedIntent` containing
the exact local `Throwable`. For the durable execution path, the throw also parks the row with a
normalized `PROJECTION` failure. The exact throwable is never persisted and does not cross restart.

The flow replays up to 16 reports within the process and drops the oldest under pressure. Fix the
function rather than treating the report as retry policy. See
[Authoring mutators](https://store.mattramotar.dev/llms/store6/mutations/mutators.md).

## KeyEvents

`MutationStore.keyEvents` republishes the delegated core Store's writer event flow. The mutations
facade returns `null` from `runtime()`, while keeping this advisory flow available as a
public member.

`KeyEvents` is open rather than sealed. Its current variants are `Written`,
`Invalidated`, and `Deleted`. Keep an `else` branch when matching so a variant added in a future minor
version doesn't break the consumer. `Written` covers fetch commits and write handle adoption,
`Invalidated` covers successful stale marks, and `Deleted` covers successful destructive removals.
There is no `Rekeyed` variant. Canonical key changes are observed through the stream swap and
inspection described in [Aliases and canonical rekeying](https://store.mattramotar.dev/llms/store6/mutations/aliases.md).

Delivery is a best effort hot flow with replay `0` and a buffer of `64` that drops the oldest
event. It never completes, including after `Store.close`, so scope collection to an application
lifecycle. Purge sweeps, nonresident watermark coverage, external source of truth changes, and
superseded fetches emit no key event. The [extension guide](https://store.mattramotar.dev/llms/store6/guides/extending.md) covers
the open hierarchy in more detail.

## Relationship to Store telemetry

`telemetry(...)` in the mutation store configure lambda installs `StoreTelemetry` on the delegated
core Store. Its callbacks observe fetches, public serves, invalidations, and clears. Store's
behavior doesn't depend on them. The mutation store's `events` flow is a separate vocabulary for the
journaled write lifecycle, while `keyEvents` remains the core writer event stream.

Use [Devtools and the inspector](https://store.mattramotar.dev/llms/store6/guides/devtools.md) for telemetry sinks and
live inspection. None of these advisory surfaces replaces mutation inspection.
