# Migrating from Store 4

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/migration/from-store4

Markdown: https\://store.mobilenativefoundation.org/llms/store6/migration/from-store4.md

Source kind: site-authored; source path: content/docs/store6/migration/from-store4.mdx

> **Note**
>
> This guide covers the starting point and the mapping that applies to a Store 4 codebase. The full
> Store 4 to Store 6 migration guide ships with 6.0.0.

## Know where you start

Store 4 used `com.dropbox` packages. Store 5 still references one of them in the
`StoreReadRequest` KDoc: `com.dropbox.android.external.store4.impl.SourceOfTruth`.

Two Store 5 release notes make the Store 5 material apply to Store 4:

* The Store 5 multiplatform alpha release notes say concepts and usage are unchanged from Store 4.
* The Store 5 stable release notes describe its additions over Store 4 as having no breaking
  changes.

So the Store 5 to Store 6 component map applies to a Store 4 codebase. Skip the rows for features
that Store 5 added. You don't need to migrate to Store 5 first.

## Skip the rows for Store 5 features

Store 5 added `MutableStore`, `Validator`, fallback mechanisms, write conflict resolution, and
`NoNewData`. A Store 4 app has none of these to translate.

Per call freshness policies and the journaled mutation path are new in Store 6. Adopt them when you
need them. Use the [component map](https://store.mobilenativefoundation.org/llms/store6/migration/component-map.md) for the rows that remain:
Store, Fetcher, SourceOfTruth, and Converter.

## Map the remaining components

| Store 4 responsibility     | Store 6 path                                                                                        | Detail                                                                                                                                                                                                                                                     |
| -------------------------- | --------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Fetcher                    | `fetcher { }`, `fetcherOfResult { }`, or the experimental seam `Fetcher`                            | A fetcher is the only required Store 6 builder input. See [Fetchers](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md).                                                                                                             |
| Persister or SourceOfTruth | The two parameter persistence seam, or a Room or SQLDelight adapter                                 | See [Persistence](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md), [Room](https://store.mobilenativefoundation.org/llms/store6/room.md), and [SQLDelight](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md). |
| Converter                  | No direct Store 6 equivalent. Convert data in the fetcher and in the persistence adapter callbacks. | See the [component map](https://store.mobilenativefoundation.org/llms/store6/migration/component-map.md).                                                                                                                                                  |
| Read sites                 | `get(key, freshness)` for one value, or `stream(key, freshness)` for an ongoing result flow         | The request and response tables are in [Migrating from Store 5](https://store.mobilenativefoundation.org/llms/store6/migration/from-store5.md).                                                                                                            |

Store 5's KDoc keeps two Store 4 read calls: `store.fresh(key)` and
`store.cached(key, refresh = true)`. In Store 6:

* Replace `store.fresh(key)` with `get(key, Freshness.MustBeFresh)` when the caller needs one fresh
  value.
* Replace `store.cached(key, refresh = true)` with an ongoing `stream(key)`, and call
  `invalidate(key)` when the caller wants a refresh. This is not a direct rename.

Build the Store 6 side from the quickstart shape:

```kotlin
val users = store<UserKey, User> {
    fetcher { key -> FakeApi.getUser(key.id) }
}
```

Handle each result in the stream collector:

```kotlin
when (result) {
    is StoreResult.Loading -> println("Loading…")
    is StoreResult.Data -> println("Data(name=${result.value.name}, origin=${result.origin})")
    is StoreResult.Revalidated -> println("Revalidated(age=${result.age})")
    is StoreResult.Error -> println("Error(${result.error})")
}
```

## Add Store 6 next to Store 4

Store 6 artifacts use the group `org.mobilenativefoundation.store` and packages under
`org.mobilenativefoundation.store6.*`. 6.0.0-alpha01 is on Maven Central. See
[Install](https://store.mobilenativefoundation.org/docs/store6/quickstart#install) in the quickstart.

Store 6 makes no coexistence promise for Store 4. If your Store 4 dependency still resolves, keep
it while you add the `store6-*` artifacts, and move one complete screen at a time.

The coexistence promise starts with Store 5. Store 5 and Store 6 artifacts can sit side by side
for the whole 6.x major. The only interop artifact is `store5-interop`, which targets 6.0.0 and is
not in alpha01. There is no Store 4 interop artifact.

## Next steps

Continue with [Migrating from Store 5](https://store.mobilenativefoundation.org/llms/store6/migration/from-store5.md), the
[component map](https://store.mobilenativefoundation.org/llms/store6/migration/component-map.md), and the
[Store 6 quickstart](https://store.mobilenativefoundation.org/llms/store6/quickstart.md).
