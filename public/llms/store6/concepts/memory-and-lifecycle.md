# Memory, eviction, and store lifecycle

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/concepts/memory-and-lifecycle

Markdown: https\://store.mobilenativefoundation.org/llms/store6/concepts/memory-and-lifecycle.md

Source kind: site-authored; source path: content/docs/store6/concepts/memory-and-lifecycle.mdx

What keeps a per key engine alive, how maxIdleKeys bounds the idle ones, and why eviction never changes what a read returns.

A store keeps one engine for each active key. The engine tracks demand, runs the fetch pipeline,
and feeds collectors for the key. Active work keeps an engine resident, `maxIdleKeys` bounds idle
engines, eviction preserves read behavior, and `close()` ends the store.

## Know what keeps an engine resident

An engine whose key has active collectors, work in flight, or a fetch in flight stays resident and
is never evicted. Eviction considers only idle engines, which are keys that nobody is watching or
fetching.

This holds when demand moves across many keys. Store never evicts an engine in use, and the number
of idle engines stays bounded. [Important defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md) lists this and
the other memory defaults on this page.

## Bound idle keys with maxIdleKeys

When a key goes idle, its engine moves to an LRU idle set that holds at most `count` engines.
Store destroys the oldest idle engine beyond the bound. The default is 128, and leaving it unset
behaves the same as `maxIdleKeys(128)`. Passing `0` destroys every engine as soon as it goes idle.
The count must be `>= 0`. A negative count fails at configuration time with
`IllegalArgumentException`.

```kotlin
val users = store<UserKey, User> {
    fetcher { key -> api.getUser(key.id) }
    maxIdleKeys(256)
}
```

`maxIdleKeys` is the only stable builder option besides the fetcher. It needs no experimental opt
in. Every other builder option installs an `@ExperimentalStoreApi` seam. See the note below.

## Rely on eviction to keep reads the same

Eviction discards only derived state in memory. Durable rows, freshness metadata, stale marks, and
invalidation watermarks live in the source of truth and the bookkeeper, not in the engine. A
watermark is the durable record of a namespace or global invalidation. A later read of an evicted
key behaves the same as if it had never been evicted. Destroying and recreating an engine keeps the
stale marks for each key and the namespace watermarks, and still triggers the refetch you would have
gotten.

Invalidation watermarks also survive a restart when the bookkeeper is durable. A namespace or
global invalidation applies even to a key that a new store has never read.

This has two consequences:

* **`maxIdleKeys(0)` doesn't disable caching.** It destroys each engine when its key goes idle,
  but the value stays in the source of truth and its freshness record stays in the bookkeeper. The
  next read rebuilds an engine over the same data.
* **Eviction doesn't lose invalidation state.** A stale mark or watermark is durable state, not
  engine state. Evicting a key you just invalidated doesn't change what happens when you read it
  next.

## Know what durable means with zero configuration

The defaults are an in memory source of truth and an in memory bookkeeper. Nothing is written to
disk until you install `persistence(...)`. The default source of truth keeps one cell for each
distinct key read or written, and the default bookkeeper keeps one record for each distinct key touched, for
the lifetime of the store. `maxIdleKeys` doesn't bound either one. Install persistent
implementations when the number of keys can grow without limit.

With zero configuration, durable means outside the engine. That state survives eviction but not
process death. To keep values and freshness bookkeeping across restarts, install a
[persistence adapter](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md), such as
[store6-sqldelight](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md) or [store6-room](https://store.mobilenativefoundation.org/llms/store6/room.md).

> **Note**
>
> `persistence`, `bookkeeper`, `telemetry`, `overlay`, `wallClock`, and `freshnessValidator`
> install `@ExperimentalStoreApi` seams. The zero configuration path, a fetcher plus `maxIdleKeys`,
> needs no opt in. [API tiers](https://store.mobilenativefoundation.org/llms/store6/concepts/api-tiers.md) explains what the experimental tier
> promises.

## Share one fetch for concurrent demand

Concurrent demand for one key shares one fetch, and every caller observes its outcome. A stream
that arrives while a fetch is in flight joins it instead of starting a second one.

Cancelling a waiter doesn't cancel the shared fetch. The work commits, and the next caller reuses
the committed value instead of refetching. A fetch in flight also keeps its engine resident until
the work resolves, so eviction never strands a fetch that callers wait on.

## Keep the pipeline through brief gaps

When the last collector for a key leaves, the pipeline doesn't stop right away. If a collector
subscribes again within a short window, it resumes the existing pipeline instead of starting over
with a new `Loading` frame. A recomposition or a quick navigation round trip doesn't flash a
loading state over a value the store already has.

The window length is internal and not part of the contract. Don't design or test against a
specific value. If your UI collects through a lifecycle aware entry point, such as the
lifecycle gated collection in [store6-compose](https://store.mobilenativefoundation.org/llms/store6/compose.md), this window covers the gap
between stop and restart.

## End the store with close()

`close()` releases the resources the store owns and cancels its work in flight. Collectors and
value requests that wait on that work are cancelled. Every later operation fails with
`IllegalStateException` and the message `Store is closed.` Calling `close()` again has no effect.

Scope a store to a lifecycle you own, such as the application, a user session, or a dependency
injection scope, and close it when that lifecycle ends. Nothing else ends it. A `stream` flow
stays active until its collector is cancelled or the store is closed, as the
[read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md) describes. If a store you expect to live long
throws `IllegalStateException`, something closed it early. If streams outlive the screen that
started them, something collects outside the lifecycle it belongs to.

## Next steps

* [Important defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md): every zero configuration default this
  page describes.
* [The read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md): what `stream` and `get` promise,
  including how `close()` ends them.
* [store6-compose](https://store.mobilenativefoundation.org/llms/store6/compose.md): lifecycle gated collection in Compose UIs.
* [store6-sqldelight](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md): persistence that survives process death.
