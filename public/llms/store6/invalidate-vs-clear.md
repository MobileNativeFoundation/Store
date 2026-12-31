# Invalidate or clear

Canonical page: https\://store.mattramotar.dev/docs/store6/invalidate-vs-clear

Markdown: https\://store.mattramotar.dev/llms/store6/invalidate-vs-clear.md

Source kind: source-synced; source path: docs/store6/invalidate-vs-clear.md

Source revision: 00b2c7f419ccb727f54e40e07f46426c699a2376

* **`invalidate` marks a value stale.** Store keeps the value and refetches it for active streams,
  or on the next read.
* **`clear` removes a value.** The next read starts from nothing.

If you invalidate when you need to clear, the user sees content that is wrong to show. If you clear
when you need to invalidate, the user sees a loading state where content could have stayed.

This page describes the default `CachedOrFetch` policy, which serves the stale value until the
refetch completes. `MaxAge` and `MustBeFresh` do not serve an invalidated value. Their streams emit
`Loading`, and their `get` calls wait for the fetch.

## What invalidate does

`invalidate(key)` marks the value stale without removing it. On return, active streams of that key
have been signaled and then observe refetched data, and the resident value keeps being served as
stale in the meantime.

Three properties matter here:

* **The stale mark lasts until a later successful fetch or revalidation clears it.** The bookkeeper
  holds the mark. With a durable bookkeeper, the mark also survives a process restart. The default
  bookkeeper is held in memory.
* **A fetch in flight does not satisfy an invalidation.** The server can have read the data before
  your change, so Store saves the answer of that fetch but keeps the stale mark. Active streams then
  fetch once more, and without an active stream the next read does. More `invalidate` calls during the
  same fetch still lead to one more fetch in total. The value also stays stale if that fetch fails, or
  if Store drops its answer because of a later write. Don't call
  `invalidate`, `invalidateNamespace`, or `invalidateAll` in a fetcher. If the fetch succeeds, it still
  clears the stale mark that its own fetcher set for its own key. But active streams can fetch without
  a pause if the fetch fails, if the call runs in another coroutine scope, such as an application scope
  or `runBlocking`, or if the fetchers of two or more keys make each other's keys stale.
* **A live collector observes the refetch**, not a gap. A burst of 10,000 invalidations converges
  without losing the final staleness.

What the user sees: the content stays on screen and updates in place when the fetch lands. Use it
for pull to refresh, for a "data changed" push, and wherever showing the previous value is better
than showing nothing.

```kotlin
import kotlinx.coroutines.flow.Flow
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult

class User(val id: String, val name: String)

class UserKey(val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")

    override fun canonicalId(): String = id
}

// Pull-to-refresh: the current value stays on screen while the refresh runs.
suspend fun onPullToRefresh(
    store: Store<UserKey, User>,
    key: UserKey,
) {
    store.invalidate(key)
}

// The screen's collector needs no special case. The value it shows stays on screen, and the
// collector receives the fresh value when the refetch completes. A collector that starts during
// the refetch first receives the stale value with isStale = true and refreshing = true.
fun observeUser(
    store: Store<UserKey, User>,
    key: UserKey,
): Flow<StoreResult<User>> = store.stream(key)
```

## What clear does

`clear(key)` destructively removes the value. On return, the resident value is gone. Active streams
observe the transition to an absent value (a `Loading` frame) and then refetched data. While the call is
in flight, an active collector might receive one queued duplicate data frame. Under a fast refetch,
that frame might carry the refetched value and interleave with the `Loading` transition. Removal
includes the configured source of truth row and its freshness bookkeeping.

Two properties matter here:

* **A fetch in flight that started before the clear can no longer commit.** A `get` that was already
  waiting for that fetch fails with `StoreError.Missing`. A `get` that starts after the clear
  returns and needs a fetch waits for the older fetch to end, then fetches again. An active stream
  that waits for the older fetch also fetches again when that fetch returns or fails. If the fetcher
  throws a `CancellationException`, the stream and a `get` that was already waiting end with it. A
  clear that races a fetch cannot resurrect the discarded value.
* **A stream that starts after a clear never replays data from before the clear.** It starts absent
  or loading, so `clear` is safe for signing out.

What the user sees: the content disappears and a loading state appears. That is correct when the old
value is *wrong to show* and not merely outdated: a different user's data, data the current session is
no longer entitled to, or a record the server says no longer exists.

```kotlin
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace

class User(val id: String, val name: String)

class UserKey(val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")

    override fun canonicalId(): String = id
}

class Document(val id: String, val title: String)

class DocumentKey(
    val organizationId: String,
    val documentId: String,
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("documents:$organizationId")

    override fun canonicalId(): String = documentId
}

// Sign-out: the previous session's data must not be shown again, ever.
suspend fun onSignOut(store: Store<UserKey, User>) {
    store.clearAll()
}

// A record the server reported as deleted: remove it rather than refreshing it.
suspend fun onRecordDeleted(
    store: Store<UserKey, User>,
    key: UserKey,
) {
    store.clear(key)
}

// One tenant's data is no longer valid, the rest is fine.
suspend fun onOrganizationRevoked(
    store: Store<DocumentKey, Document>,
    organizationId: String,
) {
    store.clearNamespace(StoreNamespace("documents:$organizationId"))
}
```

## Choosing

| You want to say                         | Use                   | The user sees                                          |
| --------------------------------------- | --------------------- | ------------------------------------------------------ |
| "This might be out of date, go check"   | `invalidate`          | Content stays, updates in place                        |
| "This is no longer valid to show"       | `clear`               | Content disappears, then loads                         |
| "Everything for this tenant is suspect" | `invalidateNamespace` | Each affected screen refreshes in place                |
| "Everything for this tenant is revoked" | `clearNamespace`      | Each affected screen empties, then loads               |
| "Sign out"                              | `clearAll`            | Every screen that reads this store empties, then loads |

To decide, ask whether it is wrong to show the old value until the refetch completes. If it is
wrong, clear. If the value is only out of date, invalidate.

## The stale while revalidate consequence

After `invalidate`, the next read under the default `CachedOrFetch` policy serves the stale resident
value **immediately** and refreshes in the background. The refresh produces exactly one terminal
outcome: one fresh `Data`, or one `Error` with the stale value already served if the fetch fails, or
one `Revalidated(age)` if the server says nothing changed. It never produces two. If the fetch
fails, the user still has the old content and an error, and does not see an empty screen.

After `clear`, there is nothing to serve. The next read is a cold read: `Loading`, then whatever the
fetcher returns. If the fetch fails, the user has an empty screen and an error.
