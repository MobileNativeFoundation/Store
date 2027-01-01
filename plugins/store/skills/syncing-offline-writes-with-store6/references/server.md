# MutationServer

`MutationServer<K, V>` is the only network boundary for writes. Your app implements its two methods, `push` and `retire`.

## Example

`UserApi` is an app type. `save` and `delete` send the id, the idempotency key, and the precondition, and they return a `SaveResponse`. `PushTimeoutException` is an app class that extends `Exception` and not `CancellationException`.

```kotlin
@OptIn(ExperimentalStoreApi::class)
class UserServer(private val api: UserApi) : MutationServer<UserKey, User> {
    override suspend fun push(request: MutationPush<UserKey, User>): MutationAck<UserKey, User> {
        val response =
            withTimeoutOrNull(30.seconds) {
                when (val mine = request.mine) {
                    is MutationPresence.Present ->
                        api.save(
                            id = request.identity.canonicalId,
                            user = mine.value,
                            idempotencyKey = request.idempotencyKey,
                            base = request.base,
                            baseEtag = request.baseMeta?.etag,
                        )
                    MutationPresence.Absent ->
                        api.delete(
                            id = request.identity.canonicalId,
                            idempotencyKey = request.idempotencyKey,
                            base = request.base,
                            baseEtag = request.baseMeta?.etag,
                        )
                }
            } ?: throw PushTimeoutException()

        return when (response) {
            is SaveResponse.Saved ->
                MutationPresentAck(
                    authoritative = response.user,
                    etag = response.etag,
                    canonicalKey = null,
                )
            SaveResponse.Deleted -> MutationAbsentAck(etag = null)
            is SaveResponse.PreconditionFailed ->
                throw StoreResults.exception(
                    StoreResults.conflict(serverMeta = null, message = response.message),
                )
        }
    }

    override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
        MutationRetirementAck(confirmedThroughSequence = request.retiredThroughSequence)
}
```

## What the endpoint must do

- **Treat a repeated `idempotencyKey` as the same request.** Look the key up before you validate the request or check the precondition, because the first request already changed the record. If the server accepts a write and the app dies before it saves the acknowledgement, a later drain sends the same write with the same key. Store the result for each key, and return the same value, etag, and canonical key each time.
- **Select the record by `request.identity`.** `request.key` is rebuilt after a restart, and only its identity is guaranteed.
- **Check the precondition.** `request.base` is the confirmed value that the store had when it prepared this version of the write, and `request.baseMeta` is its metadata, when the store has it. A null `baseMeta` does not mean an unconditional write. The precondition is then `base` itself: the record still has that value, or still does not exist. So send both. Over HTTP, use `If-Match` when there is an etag, and `If-None-Match: *` when `base` is `Absent`. When `base` is `Present` without an etag, send the base value, or its version field, in the body for the server to compare.
- **Return the value that the server saved.** The store writes `authoritative` to the source of truth.

If the backend cannot do the first item, a retry can apply a write twice. Say so to the team before you ship the queue.

## Map the outcome

| Outcome | What `push` does | Result |
| --- | --- | --- |
| Saved | Return `MutationPresentAck` | The value is confirmed and the write leaves the queue. |
| Deleted | Return `MutationAbsentAck` | The value is cleared. |
| Precondition failed, for example HTTP 409 or 412 | Throw `StoreResults.exception(StoreResults.conflict(serverMeta, message))`. From `6.0.0-alpha05`, throw `MutationConflictException(message, serverMeta)` | A later drain resolves the conflict. |
| Temporary failure, for example offline, timed out, or HTTP 401, 408, 429, or 5xx | Let the exception through | The write stays queued, and a later drain sends it again with the same key. |
| Rejected for good, for example HTTP 422 | From `6.0.0-alpha04`, throw `MutationRejectedException(message)` | The write moves to `deadLetters()` and no longer blocks the later writes in its namespace. |

If you let a permanent rejection through as an ordinary exception, the store sends the write again without a limit, and the write blocks every later write in its namespace. Prevent the write before `mutate` when you can. If the server still rejects one:

- From `6.0.0-alpha04`, throw `MutationRejectedException`. Don't throw it for a temporary failure, because the store does not send the write again. Don't throw it if the server applied this request or an earlier one with the same `idempotencyKey`, because an app that requeues the write could then apply it twice. Return the stored result instead.
- Before `6.0.0-alpha04`, throw a conflict. With no merge policy, or a merge that returns `ServerWins`, a later drain then drops the write and keeps the server's value. With a merge that returns `Retry`, the write moves to `deadLetters()` after three identical conflicts, and the store does not send it again.

After the write is dropped or in `deadLetters()`, the store no longer shows the pending value, so tell the user that the edit was not saved. If the write is in `deadLetters()`, you can [discard](journal.md#dead-letters) it from `6.0.0-alpha03`, or requeue it if the reason for the rejection is gone.

Never catch `CancellationException` and turn it into a result.

## Values that the server does not have

Build every mutation store with `fetcherOfResult`, and return `FetcherResult.Deleted` when the server answers that the value does not exist. Three cases need it:

- A `MutationAbsentAck` promises that every later fetch reports the value as deleted.
- After a conflict on a `create`, the store fetches a value that the server never had.
- After a conflict on an `update`, someone else can have deleted the value.

In the last two cases, a fetcher that throws keeps the write in `REFRESHING`, and the write blocks its namespace.

```kotlin
@OptIn(ExperimentalStoreApi::class)
fun MutationStoreBuilder<UserKey, User>.userFetcher(api: UserApi) {
    fetcherOfResult { key ->
        val user = api.find(key.id)
        if (user == null) FetcherResult.Deleted else FetcherResult.Success(user)
    }
}
```

## Ids that the server assigns

1. Create a provisional id in the app, and pass it in both the key and the arguments of a `create` mutator.
2. In `push`, return `MutationPresentAck(authoritative, etag, canonicalKey = UserKey(serverId))`. The new key must have the same namespace.
3. Keep the same `stream` collection. It moves to the new key when the write finishes. Calls that use the provisional key also reach the new one.

Don't save the provisional id anywhere else, and don't use it in a deep link. A deletion cannot change a key.

## Retirement

`retire` tells the server how far this client has finished, so that the server can delete old idempotency results. Return the sequence that the server stored. It must not be lower than an earlier answer or higher than `retiredThroughSequence`. If the server keeps no such record, return `request.retiredThroughSequence`, as the example does, and expire stored results by age. Keep them longer than a device can stay offline with a queued write.
