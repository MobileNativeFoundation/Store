# MutableStore and Updater → the journaled mutation path

`store6-mutations` is a separate artifact. Up to `6.0.0-alpha04`, its public API carries `@ExperimentalStoreApi`. Its API can change in any release before `6.0.0-beta01`. Confirm the consuming team has accepted that before porting writes. Reads can migrate to core first.

This file covers the translation from Store 5. For the `MutationServer`, a durable journal, conflict policies, and background sending, use the `syncing-offline-writes-with-store6` skill, or the mutation pages in the [task map](task-map.md) if it is not installed.

`mutationStore(...)` returns a `MutationStore`, which implements `Store`, so read, freshness, invalidation, clear, and close behavior follows the core read contract.

## The write vocabulary

Store 5's `MutableStore.write(...)` and `Updater.post(...)` move into one journaled path:

1. Register named, typed write shapes once in a `MutatorRegistry` (`mutator`, `update`, `create`, `delete`, or `upsert`). No closure at a call site becomes a durable intent. `update` declines when the confirmed base is absent, `delete` always applies absence, and `upsert` cannot decline.
2. Enqueue with `mutate(key, ref, args)`. It returns an opaque mutation id and does not push.
3. Push one foreground pass with `drain(key)` or `drain()`. A pass attempts each selected write at most once and does not wait for backoff. `drain()` skips writes whose backoff window is still open, and `drain(key)` does not. A pass fetches only to resume a write in conflict.
4. Implement the `MutationServer` transport contract, which the app owns: exactly two methods, `push(request): MutationAck` and `retire(request): MutationRetirementAck`.
5. Inspect durable truth with `pending(key)`, `pendingWrites()`, and `deadLetters()`.

Key recovery that is safe across restarts is required at compile time. The registry, server, key resolver, and value codec/version are factory inputs:

```kotlin
@OptIn(ExperimentalStoreApi::class)   // not needed from 6.0.0-alpha05
val users = mutationStore(
    registry = registry,
    server = server,
    keyResolver = MutationKeyResolver { identity -> UserKey(identity.canonicalId) },
    valueCodecVersion = 1,
    valueCodec = userJsonCodec,
) {
    fetcher { key -> api.load(key) }
}

users.mutate(key, renameRef, Rename("new name"))   // journaled, the only write path
users.drain(key)                                   // push pending intents and adopt each ack
```

## Contract points that differ from Store 5

- Optimistic values appear only on `stream`, with `origin == Origin.OVERLAY`, `age = Duration.ZERO`, and `isStale = false`. `get` remains a point read of committed truth. Drive UI for pending writes from the origin, never from `isStale`.
- `runtime()` on a mutation store returns `null`: consumer writes cannot bypass the journal through the raw engine write handle.
- Conflict handling is an optional `conflicts { precondition(...); merge(...) }` block. Without a registered merge, server wins is the terminal, and you cannot remove it.
- The write queue for each key becomes a durable FIFO ordered by client sequence.
- The default journal is in memory. Use the SQLDelight journal adapter (or another conforming durable implementation) when queued work must survive process restart.
- The server contract requires idempotency: a repeated idempotency key must be treated as the same request. If remote acceptance lands before the local acknowledgement receipt commits, the durable phase stays `INFLIGHT` and a later drain can replay the same immutable generation. Once `ACKED` is durable, recovery can repeat local adoption, effects, and retirement, but never calls `MutationServer.push` again for that generation.

## Store 5 Bookkeeper users

The journal's durable records and the inspection surfaces above replace the `Bookkeeper` job for failed sync. No component with the same name replaces it. See the note on the name collision in [component-map.md](component-map.md).
