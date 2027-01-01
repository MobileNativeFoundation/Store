# Conflicts

A conflict starts only when `push` throws `StoreResults.exception(StoreResults.conflict(serverMeta, message))`. From `6.0.0-alpha05`, throw `MutationConflictException(message, serverMeta)` instead, which needs no opt in. The first form still works. See [server.md](server.md#map-the-outcome).

## How a conflict resolves

1. The pass that receives the conflict records it and stops. `pending(key)` shows the write as `REFRESHING`.
2. A later drain fetches the server's current value. `drain()` waits for the retry backoff first, and `drain(key)` does not. If the fetch fails, `drain(key)` throws. On `6.0.0-alpha01`, `drain()` throws too, and it then skips the remaining keys in every namespace. Until the conflict is resolved, no other key in the namespace is sent.
3. With no merge policy, the server wins. The write leaves the queue without being sent again, and nothing appears in `deadLetters()`.
4. With a merge policy, the result is either `ServerWins` or `Retry(value)`. `Retry` sends a new version of the write with a new idempotency key, in the same pass.
5. From `6.0.0-alpha03`, a value codec that cannot encode the server's current value and decode it again no longer blocks the namespace. With no merge policy, the server wins. With one, `serverWins()` included, the write moves to `deadLetters()` with the kind `CODEC`, and the store does not call the policy. Fix the codec, because later writes to that key also move to `deadLetters()` until it can encode and decode the value.

The coordinator in [background-drain.md](background-drain.md) schedules the later pass. iOS does not run that pass while the app is open, so follow the [iOS](background-drain.md#ios) section there. Without the coordinator, use the function in [SKILL.md](../SKILL.md#send-queued-writes).

If a merge returns `Retry` and the server reports three conflicts in a row with the same metadata, the write moves to `deadLetters()`. Pass the server's current metadata in `serverMeta` when you have it, so that a real change resets the count. `StoreMeta` is an interface with `writtenAtEpochMillis` and `etag`, and your app implements it. Take both from the server's record. If you use the time of the response, every conflict looks new, and the limit is never reached.

A lost edit is silent under "server wins". Collect `events` for `MutationConflictObserved` if you want to log conflicts.

## Choose a policy

| Need | Policy |
| --- | --- |
| The server is always right | None, or `serverWins()` |
| The last edit wins, by timestamp | `lastWriteWins { it.updatedAtEpochMillis }` |
| Two users edit different fields | `mergeFields { }` |
| You merge the whole value | `threeWayMerge { base, mine, theirs -> }` |
| This device always wins | `clientWins()` |

These functions are in `store6-mutations-conflicts`, in the package `org.mobilenativefoundation.store6.mutations.conflicts`. Call one inside `conflicts { }` in the `mutationStore` block. Register at most one merge.

```kotlin
@OptIn(ExperimentalStoreApi::class)
fun MutationStoreBuilder<NoteKey, Note>.mergeNotes() {
    conflicts {
        mergeFields {
            field(get = Note::title, set = { note, title -> note.copy(title = title) })
            field(
                get = Note::body,
                set = { note, body -> note.copy(body = body) },
                combine = { _, mine, theirs -> "$mine\n$theirs" },
            )
        }
    }
}
```

- **`mergeFields`** takes the server's value for every field that you don't register. Register each field that a mutator can change, or its edit is lost. When both sides changed a field and it has no `combine`, the server's value wins.
- **`lastWriteWins`** needs a new timestamp in each local write. If the projector only copies the old one, the server wins every conflict. Pass the time in the arguments. A tie goes to the server.
- **Deletes:** when one side deleted the value, `lastWriteWins`, `threeWayMerge`, and `mergeFields` keep the server's side by default. `onMineAbsent` and `onTheirsAbsent` change that. Each takes `MutationConflictBias.MINE` or `MutationConflictBias.THEIRS`.

## Write your own merge

All three values are `MutationPresence`, so handle `Absent`. This example keeps a local title change only when the server did not change the title:

```kotlin
@OptIn(ExperimentalStoreApi::class)
fun MutationStoreBuilder<NoteKey, Note>.keepTitleEdit() {
    conflicts {
        merge { base, mine, theirs ->
            if (
                base is MutationPresence.Present &&
                mine is MutationPresence.Present &&
                theirs is MutationPresence.Present &&
                theirs.value.title == base.value.title
            ) {
                MutationConflictResolution.Retry(
                    MutationPresence.Present(theirs.value.copy(title = mine.value.title)),
                )
            } else {
                MutationConflictResolution.ServerWins
            }
        }
    }
}
```

A merge must be pure, because it can run again for the same conflict. A merge that throws moves the write to `deadLetters()`. From `6.0.0-alpha03`, you can [requeue or discard](journal.md#dead-letters) that write.

`conflicts { precondition { } }` selects which metadata goes into `request.baseMeta`. Without it, the store sends the metadata that it saved with the confirmed value, including the etag. Most apps don't need it.
