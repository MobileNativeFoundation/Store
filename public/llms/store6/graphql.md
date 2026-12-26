# graphql

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/graphql

Markdown: https\://store.mobilenativefoundation.org/llms/store6/graphql.md

Source kind: source-synced; source path: graphql/README.md

Source revision: d12bafa9f39d40e4af966a316dc1bd6ca444d4c1

A fetcher kit for GraphQL operations on Store 6. A store built with this module is a document
cache: each execution of one GraphQL operation, identified by operation name plus canonical
variables, caches one decoded response value. Everything here is `@ExperimentalStoreApi`.
The seam it consumes is a freeze candidate and is not frozen. See [STABILITY.md](https://store.mobilenativefoundation.org/llms/store6/stability.md).

The module has no dependency beyond `core` and ships the same Kotlin Multiplatform
target set as `core`. You bring the transport: a `GraphQlExecutor` that you implement on
your HTTP client owns JSON encoding of variables, decoding of response data, and
translation of the response `errors` array into `GraphQlError` values. The kit never parses
GraphQL documents and never normalizes responses into entities.

## Install

`store6-graphql` is on Maven Central. Import the BOM to keep it on the same version as
`store6-core`:

```kotlin
repositories {
    mavenCentral()
    google()
}

dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha03"))
    implementation("org.mobilenativefoundation.store:store6-graphql")
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-graphql:6.0.0-alpha03`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](https://store.mobilenativefoundation.org/docs/store6/quickstart#use-snapshot-builds) in the quickstart.

## First result

```kotlin
val getUser = GraphQlOperation(
    document = "query GetUser(\$id: ID!) { user(id: \$id) { id name } }",
    name = "GetUser",
)

val store = store<GraphQlOperationKey, User> {
    graphQlFetcher(getUser) { request ->
        // Your transport: encode request.variables, send request.operation.document,
        // decode response data to User and response errors to GraphQlError values.
        val response = api.execute(request.operation.document, request.variables)
        GraphQlExecutorResult.Data(data = response.user, errors = response.errors)
    }
}

val ada = store.get(getUser.key(graphQlVariables { put("id", "1") }))
```

A second `get` of the same key, in any variable insertion order, serves the cached response
without executing. Every Store read policy applies unchanged: `Freshness.MustBeFresh`
executes again, `Freshness.LocalOnly` never executes, and `store.invalidate(key)` marks one
variable set stale.

## Entry points

* `GraphQlOperation(document, name)`: an executable document plus the operation name.
  The document is opaque to Store and reaches the executor unparsed.
* `GraphQlOperation.key(variables)`: the `GraphQlOperationKey` for one execution.
* `graphQlVariables { }`: a builder for `GraphQlVariables` over the `GraphQlValue` model
  (`NullValue`, `BooleanValue`, `IntValue`, `FloatValue`, `StringValue`, `ListValue`,
  `ObjectValue`).
* `graphQlFetcher(operation, partialDataPolicy, executor)`: the seam `Fetcher`. You can also
  install it through the `StoreBuilder.graphQlFetcher(...)` extension.
* `GraphQlExecutor<V>`: `suspend execute(GraphQlRequest): GraphQlExecutorResult<V>`.
  Throw for transport failure. Return `Data(data, errors, etag)` for any response the
  server produced, or `NotModified(etag)` to answer a conditional request.
* `GraphQlOperationException(operationName, errors)`: the `StoreError.Fetch` cause when a
  response reports errors that the fetcher does not adopt.

## Cache identity

`GraphQlOperationKey.canonicalId()` is `<operationName>(<canonical variables>)`. The
variable rendering has the shape of JSON with no whitespace. Object keys sort in UTF-16 code unit
order at every nesting depth, list order is significant, strings use JSON escaping, and an
explicit `null` variable is a different identity than an absent one. Two keys with equal
variables are one cache entry regardless of insertion order.

`FloatValue` renders through the runtime's `Double.toString`, which differs across Kotlin
targets. Prefer int or string variables when canonical ids must match across runtimes, for
example in a shared persistent source of truth.

The default namespace is `graphql:<operationName>`, so
`store.invalidateNamespace(key.namespace)` marks every cached variable set of that one
operation stale. Pass a custom namespace to `GraphQlOperationKey` to partition differently.

## Response mapping

| Executor outcome                                           | Store outcome                                                                 |
| ---------------------------------------------------------- | ----------------------------------------------------------------------------- |
| `Data(data != null, no errors)`                            | `FetcherResult.Success(data, etag)`                                           |
| `Data(data != null, errors)` with `FailOnErrors` (default) | `FetcherResult.Error(GraphQlOperationException)`                              |
| `Data(data != null, errors)` with `AdoptPartialData`       | `FetcherResult.Success(data, etag)`                                           |
| `Data(data == null, errors)`                               | `FetcherResult.Error(GraphQlOperationException)`                              |
| `Data(data == null, no errors)`                            | `FetcherResult.Error` naming the protocol violation                           |
| `NotModified(etag)`                                        | `FetcherResult.NotModified(etag)`. Streams observe `StoreResult.Revalidated`. |
| thrown exception                                           | `FetcherResult.Error(cause)`. `CancellationException` propagates.             |
| key whose `operationName` is not the fetcher's operation   | `FetcherResult.Error` naming both operations, without executing               |

`GraphQlPartialDataPolicy.FailOnErrors` is the default so that a cached value never contains
nulls substituted for errors. Opt in to `AdoptPartialData` only when the decoded type tolerates
missing fields, because the store caches the partial value as if it were complete.

## Conditional requests

When the engine plans a conditional fetch for a key with a recorded ETag,
`GraphQlRequest.etag` is not null. An executor that can revalidate (for example, with HTTP
`If-None-Match` on an operation shaped like a GET) returns `NotModified` to confirm the cached
response. Executors without revalidation support ignore the ETag and execute normally.

## Sample

```shell
./gradlew :graphql-sample:run
```

The headless JVM sample asserts four scenes over a scripted executor that runs in the same
process: key identity across variable orders, a document cache serve without another execution,
the split between failing and adopting a partial response, and `NotModified` revalidation with
recorded ETags.

## Persisted numeric keys

GraphQL floats must be finite. `NaN` and infinities throw `IllegalArgumentException` at
construction. Signed zero normalizes to positive zero, and floats with whole number values retain
a decimal point or exponent so that their canonical identity differs from an integer with the same
magnitude.

Some `6.0.0-SNAPSHOT` builds before 6.0.0-alpha01 kept the sign of negative zero and, on targets
such as JavaScript, rendered a float with a whole number value without a decimal point or exponent.
If such a build persisted keys with those values, rotate the persisted GraphQL namespace or discard
the affected records before reuse. Rebuild keys only from the original typed variables: legacy
JavaScript keys for an integer and for a float with a whole number value can be identical, so
textual renaming cannot recover their types. Marking records stale alone does not remove those
aliases.
