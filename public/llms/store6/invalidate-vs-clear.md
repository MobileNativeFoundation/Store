# Invalidate or clear

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/invalidate-vs-clear

Markdown: https\://store.mobilenativefoundation.org/llms/store6/invalidate-vs-clear.md

Source kind: source-synced; source path: docs/store6/invalidate-vs-clear.md

Source revision: 232eb2c08664f907276442957b58d531ebe25e90

Both make a value go away. They are not interchangeable, and picking the wrong one produces one of
two bugs: a spinner where the user expected content, or stale content where the user expected a
spinner.

In short:

* **`invalidate` marks stale.** The value stays, keeps being served, and gets refreshed.
* **`clear` removes.** The value is gone, and the next read starts from nothing.

## What invalidate does

`invalidate(key)` marks the value stale without removing it. On return, active streams of that key
have been signaled and then observe refetched data, and the resident value keeps being served as
stale in the meantime.

Three properties make it safe to call:

* **The stale mark is durable.** It survives process restart until a later successful fetch or
  revalidation clears it.
* **It is level triggered monotone state**, so a signal issued during any race window is never lost.
  You do not have to reason about whether a fetch was in flight when you called it.
* **A live collector observes the refetch**, not a gap. This holds under load: a burst of 10,000
  invalidations converges without losing the final staleness.

What the user sees: the content stays on screen and updates in place when the fetch lands. That is
the stale while revalidate shape, and it is what you want for pull to refresh, for a "data changed"
push, and for any case where showing the previous answer is better than showing nothing.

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

// The screen's collector needs no special case. It receives the stale value with
// isStale = true and refreshing = true, then the fresh one.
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

* **A fetch in flight that started before the clear can no longer commit.** Its waiters observe
  `StoreError.Missing`. A clear that races a fetch cannot resurrect the discarded value.
* **A stream that starts after a clear never replays data from before the clear.** It starts absent or loading. This
  guarantee makes clear safe for signing out.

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

| You want to say                         | Use                   | The user sees                            |
| --------------------------------------- | --------------------- | ---------------------------------------- |
| "This might be out of date, go check"   | `invalidate`          | Content stays, updates in place          |
| "This is no longer valid to show"       | `clear`               | Content disappears, then loads           |
| "Everything for this tenant is suspect" | `invalidateNamespace` | Each affected screen refreshes in place  |
| "Everything for this tenant is revoked" | `clearNamespace`      | Each affected screen empties, then loads |
| "Sign out"                              | `clearAll`            | Everything empties                       |

The deciding test: **would showing the old value for another few hundred milliseconds be
wrong, or merely imperfect?** Wrong means clear. Imperfect means invalidate.

## The stale while revalidate consequence

After `invalidate`, the next read serves the stale resident value **immediately** and refreshes in
the background. The refresh produces exactly one terminal outcome: one fresh `Data`, or one `Error`
with the stale value already served if the fetch fails, or one `Revalidated(age)` if the server says nothing
changed. It never produces two. If the fetch fails, the user still has the old content and an error, and does not
see an empty screen.

After `clear`, there is nothing to serve. The next read is a cold read: `Loading`, then whatever the
fetcher returns. If the fetch fails, the user has an empty screen and an error.

That asymmetry decides the choice. `invalidate` keeps the old content on screen when the network is bad.
`clear` cannot, because you told it the old value was not safe to show.
