# API tiers and opt in annotations

Canonical page: https\://store.mattramotar.dev/docs/store6/concepts/api-tiers

Markdown: https\://store.mattramotar.dev/llms/store6/concepts/api-tiers.md

Source kind: site-authored; source path: content/docs/store6/concepts/api-tiers.mdx

What @ExperimentalStoreApi, @DelicateStoreApi, and @InternalStoreApi mean, and where the stability tiers live.

When the compiler rejects an API and names an annotation, it is enforcing a stability tier. Store 6
marks every API that has less than the full stable guarantee with one of three opt in markers. All
three are declared at `RequiresOptIn.Level.ERROR`, so using a marked API without opting in is a
compile error, not a warning.

The markers are annotations in `store6-core`, in the `org.mobilenativefoundation.store6.core`
package. Each one's KDoc defines its meaning. The sections below restate them and show where you
meet each one. See the [store6-core API reference](https://store.mattramotar.dev/reference/store6-core/index.html) for the full
surface.

## `@ExperimentalStoreApi`: can change in any release

Marks API that is under active development and **can change or be removed in any release**.
Experimental API ships in separate artifacts where possible. This marker covers the cases where an
experimental member must live next to stable API. The compiler says:

> This Store API is experimental and may change or be removed in any release.

Inside `store6-core`, you meet it in two places:

* **Every type in the seam package except one.** These are the interfaces you implement to plug in
  your own infrastructure, and the types they exchange, such as `FetcherResult`. The exception is
  `TransactionParticipant`, which is internal.
* **Every advanced builder option.** These are the interface overload `fetcher(Fetcher)`,
  `persistence`, `telemetry`, `overlay`, `bookkeeper`, `wallClock`, and `freshnessValidator`.

The zero configuration path needs no opt in. `store { }`, the lambda `fetcher { }`, `maxIdleKeys`,
`dispatcher`, and `parentScope` are on the stable track. You can build and run a complete store
without an annotation. `fetcherOfResult` has no annotation of its own, but its lambda returns the
experimental `FetcherResult` type, so you opt in to call it. The opt in appears when you go past the
defaults:

```kotlin
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.store

@OptIn(ExperimentalStoreApi::class)
val users = store<UserKey, User> {
    fetcher { key -> api.getUser(key.id) }  // needs no opt in
    persistence(userSourceOfTruth)          // experimental option that needs @OptIn
}
```

Prefer `@OptIn(...)` at the use site. Kotlin also accepts the compiler argument
`-opt-in=org.mobilenativefoundation.store6.core.ExperimentalStoreApi` for a whole module. That
argument covers every file in the module and hides which call sites depend on experimental API.
Keep the opt in next to the code that needs it.

## `@DelicateStoreApi`: stable but easy to misuse

Marks API that is **stable but easy to misuse**. This is not a stability warning, and the shape
won't change. By opting in, you state that you uphold the documented contract of the marked
declaration. The compiler says:

```text
This is a delicate Store API. Read the contract documentation of the declaration before opting in; implementations must uphold every documented semantic.
```

The main case is implementing `Store` directly instead of building one with the `store { }` DSL:

```kotlin
@SubclassOptInRequired(DelicateStoreApi::class)
public interface Store<K : StoreKey, out V : Any>
```

`@SubclassOptInRequired` gates implementation only, not use. Calling `stream` or `get` on a store
that you built with the DSL needs no opt in. Writing `class MyStore : Store<K, V>` does. Your
implementation must honor every rule in the interface's KDoc, including the failure reporting rule
in [the read contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md).

The seam interfaces carry the same subclass gate. For example, `FreshnessValidator` is
`@ExperimentalStoreApi` on the type and `@SubclassOptInRequired(DelicateStoreApi::class)` on
implementation. To plug in your own seam implementation, you opt in twice. The seam is
experimental because it isn't frozen, and it is delicate because you own the contract.

## `@InternalStoreApi`: not for app code

Marks API that is **internal to the Store libraries**. It can change or disappear without notice,
even in patch releases, and you must not use it outside `org.mobilenativefoundation.store`
artifacts. The compiler says:

> This API is internal to Store and must not be used outside Store artifacts.

Don't opt in to this marker. If you want an internal type to change how fetching, persistence,
freshness, or observation works, use the seam instead. The
[extending guide](https://store.mattramotar.dev/llms/store6/guides/extending.md) covers it.

## Find the tier on the artifact

**Experimental code ships in separate artifacts where possible.** The seam package and the builder
options that install seams are the exceptions in `store6-core`. A capability that needs its own
release rhythm gets its own artifact. The artifact you depend on states the tier.

The artifact sets the scope of the compatibility promise. **SemVer applies to the stable tier.** A
breaking change to an `@ExperimentalStoreApi` surface in a minor release doesn't violate SemVer,
because that surface never had the guarantee.

In 6.0.0-alpha04, the split is:

* **`store6-core`** is on the stable track. The API is **not frozen** until the beta01 freeze
  candidate.
* **Every other artifact with an API surface** is experimental (`@ExperimentalStoreApi`). This
  includes `store6-testing`, the `store6-sqldelight`, `store6-room`, and `store6-compose` adapters,
  `store6-mutations`, and the devtools and drain artifacts. Every public symbol in
  `store6-mutations` carries the marker. Its graduation to stable is planned for 6.0.0. See the
  [conditions in the stability policy](https://store.mattramotar.dev/docs/store6/stability#mutations), and the [mutations
  overview](https://store.mattramotar.dev/llms/store6/mutations.md) for its journaled write model.
* **The [Swift package](https://store.mattramotar.dev/docs/store6/guides/swift#use-the-swift-package)** is experimental. It is
  published on GitHub and not on Maven Central.

The [stability policy](https://store.mattramotar.dev/llms/store6/stability.md) has the full artifact table, release targets, and
the deprecation cycle.

## Know the seam status

Inside `store6-core`, the `org.mobilenativefoundation.store6.core.seam` package holds the extension
points for fetchers, persistence, bookkeeping, clocks, telemetry, overlays, and acknowledgement
evidence. It is a **freeze candidate and is not frozen**. Its types are `@ExperimentalStoreApi`, so
you opt in explicitly to implement one. `TransactionParticipant` is `@InternalStoreApi`, and only
the adapters that ship with Store may implement it. The seam is the exception to the separate
artifacts rule above, which is why it sits inside an artifact on the stable track.

The atomicity work on the acknowledgement path shipped in 6.0.0-alpha03, so `Overlay` and
`StoreWriteHandle` can freeze with the rest of core at beta01. Their final shapes are planned for
6.0.0-alpha05. See the [roadmap](https://store.mattramotar.dev/llms/store6/roadmap.md) for the freeze timeline.

`FetcherResult` is also in the seam package and carries the same marker. Any code that names it needs
the opt in, including a `fetcherOfResult` lambda.

## Know what opting in commits you to

**`@ExperimentalStoreApi`**: expect shapes to change between alphas and in minor releases, and pin
your versions.

**`@DelicateStoreApi`**: read the contract KDoc of the declaration, and uphold every documented
rule. The KDoc on these declarations is the contract. Run the contract kits in `store6-testing`
(`SourceOfTruthContractKit`, `BookkeeperContractKit`) against custom source of truth and bookkeeper
implementations. The [testing guide](https://store.mattramotar.dev/llms/store6/guides/testing.md) and
[extending guide](https://store.mattramotar.dev/llms/store6/guides/extending.md) cover that workflow.
