# Implementing a MutationServer

Canonical page: https\://store.mattramotar.dev/docs/store6/mutations/server

Markdown: https\://store.mattramotar.dev/llms/store6/mutations/server.md

Source kind: site-authored; source path: content/docs/store6/mutations/server.mdx

> **Note**
>
> **Experimental tier.** `store6-mutations` is a separate artifact, and every public symbol carries
> `@ExperimentalStoreApi`. Its shapes can change or be removed in any release before beta01. Read
> the [stability policy](https://store.mattramotar.dev/llms/store6/stability.md) before you adopt it. The transport contract is part
> of that experimental surface, so expect backend integrations to need changes.

> **Note**
>
> **Server acceptance isn't a durable acknowledgement yet.** If Store fails or dies before the local
> acknowledgement receipt commits, the last durable phase stays `INFLIGHT`. A later explicit drain
> can push the same generation and `idempotencyKey` again. To replay after process death, the journal
> storage must survive a restart. Once `ACKED` is durable, recovery can repeat adoption, effects, and
> retirement, but it never pushes that generation again. So every mutation endpoint must be
> idempotent. For one `idempotencyKey`, which stays the same within a generation, a repeated success
> must return the same authoritative presence, value, etag, and canonical target.

## Implement two methods

`MutationServer<K, V>` is the transport boundary that your app implements:

```kotlin
@ExperimentalStoreApi
public interface MutationServer<K : StoreKey, V : Any> {
    /**
     * Pushes one immutable attempt generation and returns the backend's acknowledgement.
     *
     * Retries of one [MutationPush.idempotencyKey] must be idempotent: a duplicate success must
     * return the same authoritative presence, value, etag, and canonical target. A thrown
     * `CancellationException` is rethrown by the library and leaves the in-flight generation
     * intact for exact replay. A thrown [MutationRejectedException] parks the intent. After any
     * other exception that is not a conflict, a later drain pushes the same generation again.
     *
     * Backend coherence obligation for confirmed deletion, certified by returning
     * [MutationAbsentAck]: Every fetch begun after an Absent acknowledgement returns
     * `FetcherResult.Deleted`. Tombstones stop journal replay; they do not mask a backend that
     * violates this contract.
     */
    @ExperimentalStoreApi
    public suspend fun push(request: MutationPush<K, V>): MutationAck<K, V>

    /**
     * Confirms a monotonic retirement checkpoint so the backend can bound idempotency-receipt
     * retention.
     *
     * The returned [MutationRetirementAck.confirmedThroughSequence] must be monotonic and cannot
     * exceed [MutationRetirement.retiredThroughSequence]; the library validates both properties
     * and treats a violation as a protocol failure. The request/ack protocol is idempotent: a
     * later pass may resend the same or a greater prefix. A thrown `CancellationException` is
     * rethrown, leaves the server-confirmed prefix unchanged, and prunes nothing.
     */
    @ExperimentalStoreApi
    public suspend fun retire(request: MutationRetirement): MutationRetirementAck
}
```

Store builds the request objects. Your implementation owns their deterministic wire encoding, the
backend call, and the conversion from a response into one of the public acknowledgement types.

This skeleton leaves HTTP details to a client in your app. That client must encode the fields
described below, and must not serialize the `key` from the current process as the backend
identity. It must also let `CancellationException` through. Neither layer should turn cancellation
into a response or another failure.

```kotlin
@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.mutations.MutationAbsentAck
import org.mobilenativefoundation.store6.mutations.MutationAck
import org.mobilenativefoundation.store6.mutations.MutationPresentAck
import org.mobilenativefoundation.store6.mutations.MutationPush
import org.mobilenativefoundation.store6.mutations.MutationRetirement
import org.mobilenativefoundation.store6.mutations.MutationRetirementAck
import org.mobilenativefoundation.store6.mutations.MutationServer

private class HttpUserKey(private val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")
    override fun canonicalId(): String = id
}

private data class HttpUser(val id: String, val name: String)

private sealed interface PushResponse {
    data class Present(
        val authoritative: HttpUser,
        val etag: String?,
        val canonicalId: String?,
    ) : PushResponse

    data class Absent(val etag: String?) : PushResponse

    data class Conflict(
        val serverMeta: StoreMeta?,
        val message: String,
        val cause: Throwable? = null,
    ) : PushResponse
}

private interface UserMutationHttpClient {
    // Deterministically encode the documented carrier fields and route only by request.identity.
    suspend fun push(request: MutationPush<HttpUserKey, HttpUser>): PushResponse

    suspend fun retire(request: MutationRetirement): Long
}

private class HttpUserMutationServer(
    private val http: UserMutationHttpClient,
) : MutationServer<HttpUserKey, HttpUser> {
    override suspend fun push(
        request: MutationPush<HttpUserKey, HttpUser>,
    ): MutationAck<HttpUserKey, HttpUser> =
        when (val response = http.push(request)) {
            is PushResponse.Present ->
                MutationPresentAck(
                    authoritative = response.authoritative,
                    etag = response.etag,
                    canonicalKey = response.canonicalId?.let(::HttpUserKey),
                )

            is PushResponse.Absent ->
                MutationAbsentAck(etag = response.etag)

            is PushResponse.Conflict ->
                throw StoreResults.exception(
                    StoreResults.conflict(response.serverMeta, response.message),
                    response.cause,
                )
        }

    override suspend fun retire(
        request: MutationRetirement,
    ): MutationRetirementAck =
        MutationRetirementAck(
            confirmedThroughSequence = http.retire(request),
        )
}
```

The example has no catch block. A `CancellationException` propagates unchanged. Other exceptions
also propagate, so Store can classify transport failures correctly.

## Encode the push

Store builds an immutable `MutationPush<K, V>` for each semantic generation. Encode each field
deterministically:

| Field                    | Wire contract                                                                                                                                                    |
| ------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `identity`               | The exact pair of namespace and canonical id. Only this field selects the backend entity, and it feeds preconditions and idempotency.                            |
| `key`                    | Adapter context from the current process. Fields beyond its validated identity aren't authoritative and can differ after a restart.                              |
| `clientId`               | The stable installation or journal identity issuing the push.                                                                                                    |
| `clientSequence`         | The intent's durable position in the client's FIFO, also used for watermarks.                                                                                    |
| `retiredThroughSequence` | The contiguous retired prefix, sent when available so the backend can clean up receipts.                                                                         |
| `mutationId`             | The opaque public id used to correlate this push with inspection and events.                                                                                     |
| `generation`             | The semantic attempt generation. The first generation is `1`. A merge persists `g + 1` instead of editing `g`.                                                   |
| `idempotencyKey`         | The same across every transport retry of this generation. A new semantic generation gets a new key.                                                              |
| `valueCodecVersion`      | The value codec version for this generation's frozen `base` and `mine`.                                                                                          |
| `base`                   | The frozen confirmed presence captured for the generation. It is always an existence or value precondition.                                                      |
| `mine`                   | The frozen locally projected presence to apply.                                                                                                                  |
| `baseMeta`               | Optional frozen metadata that strengthens the precondition. `null` selects the existence or value precondition in `base`. It never means an unconditional write. |

A retry of the same generation carries the same rebuilt copies of `base`, `mine`, and `baseMeta`,
the same retired prefix, and the same `idempotencyKey`. Route by `identity`. Don't let another field
on the rebuilt `key` change which backend entity you select.

## Stay idempotent across a crash

After a crash, a later drain can push an `INFLIGHT` generation again with the same `idempotencyKey`.
For each `idempotencyKey`, keep enough of the successful result to return the same acknowledgement
for a repeated request. The acknowledgement type, the authoritative value when present, the etag,
and the canonical target must all match. A changed payload isn't a retry. Conflict resolution
persists generation `g + 1` and its new idempotency key before sending it.

An app can also requeue a write that the store gave up on. The new intent has a new idempotency key,
so your backend can't recognize it as a repeat. See [Discard or requeue a dead
letter](https://store.mattramotar.dev/docs/store6/mutations/inspection#discard-or-requeue-a-dead-letter).

**Backend acceptance or precondition conflict**

MutationServer sends a deterministic request for generation g and idempotency key k, returns a Present or Absent acknowledgement after backend acceptance, or throws a sanctioned StoreResults.conflict after a precondition conflict.

* ALT
* \[backend accepts]
* \[precondition conflict]
* push(generation g,
* idempotencyKey k)
* deterministic request
* for g and k
* authoritative result
* Present or Absent
* acknowledgement
* conflict response
* sanctioned throw:
* StoreResults.conflict
* Mutation engine
* MutationServer
* Backend
* Call / local work
* Acknowledgement / return
* Sanctioned throw

[Open full-size diagram](https://store.mattramotar.dev/diagrams/server-outcomes.html)

**Recovery after backend acceptance**

A committed receipt and ACKED phase prevent another push of generation g; failure before that transaction commits leaves INFLIGHT, so a later drain replays g and k, receives the same result, persists the receipt, and resumes local work.

* ALT
* \[receipt and ACKED transaction commits]
* \[failure or death before commit]
* persist complete receipt
* and ACKED
* adopt echo, apply effects,
* retire intent
* Recovery may repeat local work,
* never push g
* Last durable phase remains INFLIGHT
* later drain replays
* generation g and key k
* duplicate request
* for g and k
* same authoritative result
* same acknowledgement
* persist complete receipt
* and ACKED
* resume adoption, effects,
* and retirement
* Mutation engine
* MutationServer
* Backend
* Call / local work
* Acknowledgement / return

[Open full-size diagram](https://store.mattramotar.dev/diagrams/server-recovery.html)

A cancelled transport isn't a failed generation. Once `push` is `INFLIGHT`, Store rethrows
`CancellationException` and keeps the generation, because Store can't know whether the server
accepted it. A later explicit drain sends the exact same generation. After process death, that
requires journal storage that survived the restart and another explicit drain after reopening.
Until it parks or retires, that uncertain generation stops later keys in the same client namespace
from starting transport. Keys in other namespaces can still push.

## Signal a conflict

> **Note**
>
> **Signal a precondition conflict in one way only.** Throw it through the core `StoreResults`
> factory:
>
> ```kotlin
> throw StoreResults.exception(
>     StoreResults.conflict(serverMeta, message),
>     cause,
> )
> ```

For an HTTP integration, translate only the backend response that means “the frozen precondition
didn't hold” into that exception. Any other throw from `push`, except cancellation and
[`MutationRejectedException`](https://store.mattramotar.dev/docs/store6/mutations/server#refuse-a-write-for-good), is a `TRANSPORT` failure, not a conflict. The
write stays queued, and a later drain sends it again. See [Conflict resolution](https://store.mattramotar.dev/llms/store6/mutations/conflicts.md) for
conflict policy, merged generations, and the final server value step.

## Refuse a write for good

If the server would refuse the same write again, for example with HTTP 422, throw
`MutationRejectedException` from `push`:

```kotlin
throw MutationRejectedException("The name is too long.")
```

Store moves the write to `deadLetters()` with the failure kind `REJECTED` and doesn't send it again.
The write no longer blocks later writes in its namespace. If you throw another exception for a write
that the server always refuses, Store sends it again in later drains without a limit, and the
write blocks the namespace.

Don't throw `MutationRejectedException` in these cases:

* **The failure is temporary**, such as an expired sign in or HTTP 429. Throw any other exception
  that isn't a conflict.
* **The server already applied the write**, in this attempt or in an earlier one with the same
  `idempotencyKey`. Return the stored acknowledgement. Otherwise an app that requeues the dead letter
  can apply the write twice.

After the write moves to `deadLetters()`, streams no longer show its optimistic value. Tell the user
that the edit wasn't saved. The app can then [discard or requeue
it](https://store.mattramotar.dev/docs/store6/mutations/inspection#discard-or-requeue-a-dead-letter).

## Acknowledge Present or Absent

`MutationAck<K, V>` is sealed. Only `MutationPresentAck` can carry a canonical key, so the current
API can't express a canonical target for confirmed absence.

### Present acknowledgements

Return `MutationPresentAck(authoritative, etag, canonicalKey)` when the entity exists after the
push.

* `authoritative` is the backend's value, which Store writes into its source of truth.
* `etag` is optional, and freshness bookkeeping records it.
* `canonicalKey` is an optional redirect within the same namespace. `null` keeps the pushed
  identity.

The canonical target is part of the idempotent result. Replaying one generation's key must return
the same target, or Store parks the intent as a protocol violation. See
[Aliases and canonical rekeying](https://store.mattramotar.dev/llms/store6/mutations/aliases.md) for the redirect lifecycle.

### Absent acknowledgements

Return `MutationAbsentAck(etag)` when the entity was deleted. Store adopts that result through its
`clear` path. This type has no canonical key, so a deletion can't rekey.

An Absent acknowledgement commits your backend to one rule: every fetch that starts after the
acknowledgement returns `FetcherResult.Deleted`. Store's tombstones stop journal replay, but
they do not hide a backend that later serves the deleted entity. The
[fetcher guide](https://store.mattramotar.dev/llms/store6/guides/fetchers.md) defines `FetcherResult.Deleted` on the read path.

## Confirm retirement checkpoints

`retire` is a second idempotent protocol. Store sends a
`MutationRetirement(clientId, retiredThroughSequence)` that it builds, and the backend returns
`MutationRetirementAck(confirmedThroughSequence)`.

The offered sequence is the contiguous prefix that is retired locally. It never moves past parked or
active work. The prefix can include sequences that your backend never received, because an app can
discard or requeue an intent that was never sent. The confirmation tells Store the largest client
sequence that the backend durably confirmed as retired, so the backend can limit how long it keeps
idempotency receipts.

For every acknowledgement:

* `confirmedThroughSequence` must be greater than or equal to the previously persisted confirmed
  prefix.
* It must be less than or equal to the request's `retiredThroughSequence`.

Store checks both rules before it persists the new prefix. A smaller value, or a value above the
offered prefix, is a `PROTOCOL` failure. A later pass can resend the same prefix or offer a greater
one.

If `retire` throws `CancellationException`, Store rethrows it, keeps the prefix the server
confirmed, and prunes nothing. Any other throw is a `TRANSPORT` failure.
