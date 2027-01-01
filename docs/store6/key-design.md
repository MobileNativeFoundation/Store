# Keys and namespaces

You design the key for each store, because only you know how your data is shaped.

A `StoreKey` does two jobs: identity and bulk operations.

## The two jobs

<!-- provenance: core/src/commonMain/kotlin/org/mobilenativefoundation/store6/core/StoreKey.kt:9-19 — the landed public interface, declarations only (KDoc elided; not a copy-paste recipe) -->

```kotlin
public interface StoreKey {
    public val namespace: StoreNamespace
    public fun canonicalId(): String
}
```

**`canonicalId()` is identity.** Two keys with the same namespace and the same canonical ID are the
same key: they share one fetch in flight, one resident value, and one stale mark. Two keys with
different canonical IDs share nothing. The canonical ID therefore controls deduplication. If it
includes too much, Store fetches the same thing twice under two IDs. If it includes too little, two
different things share one cache entry.

**`namespace` is the unit of bulk operations.** `invalidateNamespace` and `clearNamespace` act on
it. `invalidateNamespace` also covers keys that the store has never read.

Because identity is a `String`, the rule is: **the canonical ID must be stable for the lifetime of
the key, and within its namespace it must contain everything that makes the result different.** If
two requests in one namespace would return different data, their canonical IDs must differ.

## The smallest correct key

<!-- recipe: shapes from quickstart/src/main/kotlin/org/mobilenativefoundation/store6/quickstart/Main.kt:11-21 (the landed key implementation CI compiles and runs) -->

```kotlin
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace

class UserKey(val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")

    override fun canonicalId(): String = id
}
```

Use one namespace per record type and the record's own identifier as the canonical ID. Start here,
and add to the ID only for the case in the next section.

## When the ID needs more than an identifier

If the same record can come back differently depending on the request, the difference belongs in the
canonical ID. A user record fetched with expanded relationships is not the same value as the same
user fetched without them, and it must not overwrite that value.

<!-- recipe: derived from the same StoreKey contract as above; the composite-id shape follows canonicalId()'s "unique within the key's namespace" contract in StoreKey.kt -->

```kotlin
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace

class UserKey(
    val id: String,
    val includeOrganization: Boolean = false,
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")

    override fun canonicalId(): String =
        if (includeOrganization) "$id+org" else id
}
```

Avoid two things here. Do not put anything in the canonical ID that changes between two requests you
*want* deduplicated, such as a timestamp, a request ID, or a nonce. Do not put a secret in it,
because your source of truth and bookkeeper can write the canonical ID to disk.

## Choosing namespaces

Use one namespace per record type as the default. Split further when you want a bulk invalidation to
affect fewer keys.

Ask which records you want to invalidate together. A pull to refresh on a user's profile screen
should invalidate the user, not everything. Signing out should clear everything. A "this
organization's data changed" push notification is the case for a namespace per organization, because
it lets one call invalidate the right subset and not all of it.

<!-- recipe: shapes from core/src/commonMain/kotlin/org/mobilenativefoundation/store6/core/Store.kt:84-147 (the landed invalidate/clear signatures); namespace-watermark behavior per StoreInvalidationConformanceTest and StoreDurableMaintenanceConformanceTest -->

```kotlin
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace

class Document(val id: String, val title: String)

class DocumentKey(
    val organizationId: String,
    val documentId: String,
) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("documents:$organizationId")

    override fun canonicalId(): String = documentId
}

suspend fun onOrganizationChanged(
    store: Store<DocumentKey, Document>,
    organizationId: String,
) {
    store.invalidateNamespace(StoreNamespace("documents:$organizationId"))
}
```

## Invalidate and clear a namespace

With keys designed this way, you can use these operations:

- `invalidate(key)` and `invalidateNamespace(namespace)` mark values stale without removing them.
  Active streams are signaled on return and observe refetched data. Under the default
  `CachedOrFetch` policy, the resident value keeps serving in the meantime.
- `clear(key)`, `clearNamespace(namespace)`, and `clearAll()` destructively remove values.
- The bookkeeper records a namespace or global invalidation as a watermark, which covers keys that
  are not currently resident. With a durable bookkeeper, watermarks also survive a process restart.
  If you invalidate a namespace while a key is not in memory, the next read of that key treats its
  stored value as stale.

Whether you want invalidate or clear is a separate decision with its own guide:
[Invalidate or Clear](invalidate-vs-clear.md).

## Namespace equality

Store's internal key registry derives the namespace component of key identity from
`namespace.value`. The `Bookkeeper` contract likewise normalizes that component, and namespace
operations, by the same value. `StoreNamespace` does not override `equals`, so direct equality
between instances remains reference equality. Do not use that result to infer registry or
bookkeeping matches: independently constructed namespaces with the same `.value` address the same
namespace in both.

## One store or many

Namespaces limit which keys a bulk operation affects within one store. Use them when records share a
typed Store boundary but need separate `invalidateNamespace` or `clearNamespace` scopes.

Freshness does not depend on store topology. Each `stream` or `get` call selects its own `Freshness`
policy, so callers using one store can make different read decisions.

Use separate stores when domains need independent typed value, failure, and lifecycle boundaries.
This separation does not make operations across stores atomic. No transaction across stores is part
of the `Store` contract.
