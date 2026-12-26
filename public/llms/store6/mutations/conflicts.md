# Conflict resolution

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/mutations/conflicts

Markdown: https\://store.mobilenativefoundation.org/llms/store6/mutations/conflicts.md

Source kind: site-authored; source path: content/docs/store6/mutations/conflicts.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` is a separate artifact, and every public symbol carries
> `@ExperimentalStoreApi`. Its shapes can change or be removed in any release. Read the [stability
> policy](https://store.mobilenativefoundation.org/llms/store6/stability.md) before you adopt it.

## Know the default: the server wins

Without a registered merge policy, a conflict that the server signals ends with the server value. Store
recaptures the authoritative server state, retires the intent, and sends no further push for it.
This outcome is always available, and no builder setter can remove it.

> **Note**
>
> **A merge policy adds a retry choice. It doesn't remove the server wins outcome.** A merge must return either
> `MutationConflictResolution.Retry` or `MutationConflictResolution.ServerWins` explicitly.

Without a merge policy, the server wins even when the value codec can't encode the server's value or
decode the encoded bytes.

When the server wins, Store also settles the intent's invalidation effects. Every durable effect still pending is
marked `SKIPPED`, not applied, before the intent retires. The conflict does not trigger another
invalidation through those effects.

> **Note**
>
> **The server signals a conflict in one way only.** The
> [server guide](https://store.mobilenativefoundation.org/llms/store6/mutations/server.md) shows the required `StoreResults.conflict` exception
> shape. Other transport failures are not conflict signals.

## Register a conflicts block

Register optional policy on the mutation store builder with `conflicts { }`. A later `conflicts { }`
call replaces an earlier one. Inside one block, `precondition` and `merge` can each be registered at
most once. A duplicate registration fails immediately with `IllegalArgumentException`.

This builder helper retries a local display name edit only when the server didn't change that same
field. It keeps the server's other fields and lets the server win for every other shape:

```kotlin
@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.mutations.MutationConflictResolution
import org.mobilenativefoundation.store6.mutations.MutationPresence
import org.mobilenativefoundation.store6.mutations.MutationStoreBuilder

data class Profile(
    val displayName: String,
    val avatarUrl: String,
)

fun <K : StoreKey> MutationStoreBuilder<K, Profile>.installProfileConflicts() {
    conflicts {
        precondition { candidate ->
            candidate.capturedMeta?.takeIf { it.etag != null }
        }

        merge { base, mine, theirs ->
            if (
                base is MutationPresence.Present &&
                mine is MutationPresence.Present &&
                theirs is MutationPresence.Present &&
                theirs.value.displayName == base.value.displayName
            ) {
                MutationConflictResolution.Retry(
                    MutationPresence.Present(
                        theirs.value.copy(displayName = mine.value.displayName),
                    ),
                )
            } else {
                MutationConflictResolution.ServerWins
            }
        }
    }
}
```

Call `installProfileConflicts()` inside the `mutationStore { }` builder. Both callbacks are pure
policy functions. Keep transport in `MutationServer`.

## Select a precondition

`precondition` receives one library owned `MutationPreconditionCandidate`. It contains the durable
identity, in process key, mutation id, generation, captured `base`, projected `mine`, and captured
`StoreMeta`. It is not a `MutationPush` and can't send anything.

The selector runs exactly once when Store prepares a new semantic generation and never on a
transport retry. A retry of the same generation reuses the frozen selection. If a merge returns
`Retry`, Store invokes the selector once for the new generation before sending it.

Returning `null` selects an existence/value precondition without metadata. It does not make the
write unconditional: the candidate's `base` remains the precondition. When no selector is installed,
Store selects the candidate's captured metadata. Store snapshots the selected metadata before
retaining it, so later changes to the returned object do not affect the prepared generation.

An exception from the selector, other than cancellation, parks the intent as a normalized `CONFLICT` failure
before that generation is sent.

## Write a merge policy

An ordinary conflict receipt from the server first leaves the current generation unchanged, persists the
execution as `REFRESH_REQUIRED`, and ends that drain before any fresh read or merge. On a later
explicit drain, Store completes a fresh read barrier and recaptures the current authoritative state
as `theirs`.
It then invokes the installed merge policy, or chooses `ServerWins` when no merge is installed. The
merge receives the immutable generation's `base` and `mine` along with that recaptured `theirs`. All
three values use `MutationPresence`, so deletion is `MutationPresence.Absent`, never a nullable
value.

The merge result chooses the terminal or retry path:

| Merge result                  | Durable transition                                                                       | Transport and effects                                                                   |
| ----------------------------- | ---------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------- |
| `Retry(presence)`             | Persist generation `g + 1` as ready before sending it. Generation `g` remains unchanged. | The new generation has a new idempotency key and can be pushed during that later drain. |
| `ServerWins`                  | Retire the intent against the recaptured authoritative state.                            | Send no further push and mark every pending invalidation effect `SKIPPED`.              |
| Throw other than cancellation | Park the intent with a normalized `CONFLICT` failure.                                    | Send no merged generation.                                                              |

The value codec can stop a merge in two ways:

* It can't encode the server's current value or decode the encoded bytes. Store parks the intent
  with a `CODEC` failure and doesn't call the merge.
* It can't encode or decode the value in `Retry`. The intent stays in `REFRESHING`, and a later
  drain runs the merge again.

With or without a merge policy, later writes for the same key also move to `deadLetters()` while the
codec can't encode and decode the server's current value.

Transport retries within one generation keep that generation's immutable payload, precondition,
and idempotency key. A merge retry is different: even when it chooses the same presence, it creates
`g + 1` and a new idempotency key before the first send. A `CancellationException` from the merge is
rethrown and leaves the current conflict generation available for a later explicit drain.

## Know the repeat bound

Merge retries cannot repeat the same server receipt forever. Store tracks the trailing run of
conflict receipts by the optional `StoreMeta` that the server reports: `writtenAtEpochMillis` and `etag`, or
the absence of metadata. On the third consecutive receipt with identical metadata, it durably parks
the intent with failure kind `CONFLICT` instead of invoking the merge or preparing another
generation. A different metadata receipt resets that trailing run. Changing only the conflict
message does not.

Store never sends a parked intent again. Use [`deadLetters()`
inspection](https://store.mobilenativefoundation.org/llms/store6/mutations/inspection.md) to find the normalized failure and the generation at
which it parked. To send the write again, call `requeueDeadLetter`. To drop it, call
`discardDeadLetter`.

## Observe conflicts

Durable inspection and advisory events answer different questions:

* `pending(key)` and `pendingWrites()` report current nonterminal state. After an ordinary conflict
  receipt, the public state is `REFRESHING` until a later explicit drain resumes the intent.
* `deadLetters()` is the durable source for a conflict that ended by a policy failure or the repeat
  bound. Its `MutationFailure.kind` is `CONFLICT`.
* `events` can emit `MutationConflictObserved` with the conflicted generation and the server's
  `StoreMeta`, when present. When the server wins, `events` can also emit `MutationEffectSkipped`
  and `MutationRetired` lifecycle events.

The event stream is advisory and lossy: replay `0`, extra buffer capacity `64`, and oldest dropped
on overflow. It doesn't prove settlement and cannot replace inspection. See [Inspection and
observability](https://store.mobilenativefoundation.org/llms/store6/mutations/inspection.md) for the complete boundary.
