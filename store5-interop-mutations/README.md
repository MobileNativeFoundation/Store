# store5-interop-mutations

This module, published as `store6-store5-interop-mutations`, lets code that writes to a Store 5
`MutableStore` use a Store 6 store. Old screens keep calling `write`, and Store 6 queues and sends the
writes. If your screens only read, use [store5-interop](../store5-interop/README.md) alone.

Every public declaration is `@ExperimentalStoreApi`. See [STABILITY.md](../STABILITY.md).

## Install

`store6-store5-interop-mutations` is planned for 6.0.0-alpha05. Until that release, use the
`6.0.0-SNAPSHOT` version. See [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds).

```kotlin
implementation("org.mobilenativefoundation.store:store6-store5-interop-mutations:6.0.0-SNAPSHOT")
```

The artifact brings `store6-store5-interop` and `store6-mutations` with it. It supports the same
targets as [store5-interop](../store5-interop/README.md#install).

## Move a store

First read [Move a store](../store5-interop/README.md#move-a-store) and
[Check the source of truth first](../store5-interop/README.md#check-the-source-of-truth-first) in the
README of `store5-interop`. This example reuses its `UserKey`, with a fetcher and a source of truth
whose values are all of type `User`. `UserCodec` is your `MutationCodec<User>`, which turns a user into
bytes and back.

A `MutationServer` replaces the Store 5 `Updater`. It can call the same network code.

```kotlin
class UserServer(private val api: UserApi) : MutationServer<UserKey, User> {
    override suspend fun push(request: MutationPush<UserKey, User>): MutationAck<UserKey, User> {
        val user = (request.mine as MutationPresence.Present).value
        val status = api.save(request.key.id, user, requestId = request.idempotencyKey)
        if (status == 422) throw MutationRejectedException("The server refused the user.")
        check(status == 200) { "HTTP $status" }
        return MutationPresentAck(user, null, null)
    }

    override suspend fun retire(request: MutationRetirement) =
        MutationRetirementAck(request.retiredThroughSequence)
}
```

Then register one mutator that replaces the whole value, build the store, and wrap it:

```kotlin
lateinit var replaceUser: MutatorRef<UserKey, User, User>
val mutators = mutatorRegistry<UserKey, User> {
    replaceUser = upsert(
        id = "replace-user",
        version = 1,
        codec = UserCodec,
        stales = { _, _ -> StaleSet(emptySet(), emptySet()) },
        project = { _, user -> MutationPresence.Present(user) },
    )
}
val users = mutationStore(
    registry = mutators,
    server = UserServer(api),
    keyResolver = { identity -> UserKey(identity.canonicalId.toInt()) },
    valueCodecVersion = 1,
    valueCodec = UserCodec,
) {
    fetcher(userFetcher.asStore6Fetcher(key = UserKey::id, value = { it }))
    persistence(
        userTable.asStore6SourceOfTruth(
            namespace = StoreNamespace("users"),
            key = UserKey::id,
            local = { it },
        ),
    )
    journalStorage(journal)
}

// Pass this to the code that still uses Store 5.
val oldUsers: MutableStore<Int, User> = users.asStore5MutableStore(replace = replaceUser, toStoreKey = ::UserKey)
```

Create one such view of each store and share it. The writes of one view take turns, but those of two
views do not. With several views, `write` can in rare cases return an error that says that the write is
still queued although nothing failed.

`journal` is the storage for unsent writes. Without it, unsent writes are lost when the app stops.
The `store6-mutations-sqldelight` artifact has one that saves them. The journal replaces the Store 5
`Bookkeeper`.

### Send the writes that Store 5 did not deliver

A user can update your app while a write is unsent. Store 5 records such a write only in your
`Bookkeeper`, which cannot list its keys. When the new version starts, do this for each key that your app
knows, before anything reads that key. Otherwise, the first fetch replaces the row.

1. Call `getLastFailedSync(key)` on the old `Bookkeeper`. If it returns `null`, skip the key.
2. Read the row from your table and pass it to `write`.
3. Call `clear(key)` on the old `Bookkeeper`. Do this also if sending failed, because the write is now in
   the queue. Without this call, the next start sends the row again and can replace a newer value on
   the server.

## Differences from Store 5

Reads differ as described in
[Differences from Store 5](../store5-interop/README.md#differences-from-store-5). For writes:

- The table gets the new value after the server accepted it. Until then, only reads through the store
  show it. Store 5 saves it first, so code that reads the table directly sees it earlier.
- If `push` throws, `write` returns `StoreWriteResponse.Error.Message` with the first line of the
  message, not the exception. For a timeout, it returns `StoreWriteResponse.Error.Exception`. The
  value stays visible and queued. The next read or write of the key sends it again, and so does
  `drain` on the Store 6 store. A read skips this while `oldUsers` already sends another write in the
  namespace. Store 5 sends it again only if it has a `Bookkeeper`.
- After Store 6 starts to send a write, it sends no write of another key in the same namespace until
  the first one is accepted or refused. A blocked `write` first tries to send every queued write of
  the store, and returns an error if its own write is still blocked.
- For a write that the server will never accept, throw `MutationRejectedException`, as in the example.
  `write` then returns an error, reads show the earlier value again, and later writes are not blocked.
  The refused write stays in `deadLetters()` of the Store 6 store until you call `discardDeadLetter`.
- If the server reports a conflict and its own value wins, `write` returns an error.
- `write` returns `StoreWriteResponse.Success.Untyped` with the value that the store then has. It does
  not return the response of your server, so replace code that reads `Success.Typed`.
- If several writes of a key wait, Store 6 sends each of them. Store 5 sends only the newest value.
- The `onSuccess` function of a request runs only if its own `write` succeeds. Store 5 also runs it
  when a later call sends the write. As in Store 5, `onFailure` never runs. An exception that
  `onSuccess` throws reaches the caller of `write`. Store 5 only logs it.
- If your `push` itself calls `write` on `oldUsers`, that write is only queued, and `write` returns an
  error. This works only for a `push` that `oldUsers` started. In a `push` that other code started
  with `drain`, a `write` to `oldUsers` never returns, and a read of the key that this
  `push` sends may never return. Let `push` use only your server.
- `clear` removes the saved value but keeps unsent writes. On logout, send the writes first. To drop
  them instead, close the store and delete the journal.
