# ktor

A Ktor HTTP fetcher kit for Store 6. It builds a Store fetcher from an `HttpClient` that the
caller owns, a request configuration for each key, and a response decoder. It maps HTTP
validators onto Store's conditional fetch seam and maps HTTP outcomes onto
`FetcherResult`. Everything here is `@ExperimentalStoreApi`.
The seam it consumes is a freeze candidate and is not frozen. See [STABILITY.md](../STABILITY.md).

The kit does not create or close the client, install `ContentNegotiation`, or select a
serialization format. Configure those concerns on the client, and decode each adopted
response in the `decode` function that you supply.

**In alpha01, conditional revalidation is scoped to residence.** A validator saves a round trip
only while its value stays resident. A cold start issues one unconditional request per key
even with durable persistence, because core does not restore the durable ETag into resident
metadata on hydration. See [Validator lifetime](#validator-lifetime).

## Install

`store6-ktor` is on Maven Central. Import the BOM to keep it on the same version as
`store6-core`:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
    implementation("org.mobilenativefoundation.store:store6-ktor")
}
```

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-ktor:6.0.0-alpha01`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds) in the quickstart.

## First result

```kotlin
val itemStore = store<ItemKey, String> {
    ktorFetcher(
        client = client,
        decode = { response -> response.bodyAsText() },
        configureRequest = { key ->
            url("https://example.test/items/${key.canonicalId()}")
        },
    )
}

val item = itemStore.get(ItemKey("1"))
```

`configureRequest` sets the method, URL, headers, and body for a key. The default Ktor
request method is GET. `decode` runs only when the default mapping adopts a 2xx response, which
excludes 204, 205, and 206: none of them carries a representation, so an empty body never
replaces a resident value.

## Entry points

The standalone factory and `StoreBuilder` extension have the same configuration:

```kotlin
@ExperimentalStoreApi
public fun <K : StoreKey, V : Any> ktorFetcher(
    client: HttpClient,
    notFoundPolicy: KtorNotFoundPolicy = KtorNotFoundPolicy.Error,
    lastModifiedFallback: Boolean = true,
    errorMapper: KtorErrorMapper = KtorErrorMapper.Default,
    allowHttpCache: Boolean = false,
    decode: suspend (HttpResponse) -> V,
    configureRequest: HttpRequestBuilder.(K) -> Unit,
): Fetcher<K, V>

@ExperimentalStoreApi
public fun <K : StoreKey, V : Any> StoreBuilder<K, V>.ktorFetcher(
    client: HttpClient,
    notFoundPolicy: KtorNotFoundPolicy = KtorNotFoundPolicy.Error,
    lastModifiedFallback: Boolean = true,
    errorMapper: KtorErrorMapper = KtorErrorMapper.Default,
    allowHttpCache: Boolean = false,
    decode: suspend (HttpResponse) -> V,
    configureRequest: HttpRequestBuilder.(K) -> Unit,
)
```

- `KtorNotFoundPolicy.Error` maps 404 and 410 to a typed error.
  `KtorNotFoundPolicy.Delete` maps them to `FetcherResult.Deleted`.
- `KtorErrorMapper.map(exchange)` runs on every completed response before `decode`.
  Return `KtorOutcome.Defer` to use the default table. `KtorOutcome.Fail`,
  `KtorOutcome.Delete`, and `KtorOutcome.NotModified` override it. No outcome adopts a
  body: only the default 2xx branch produces `Success`.
- The kit accepts `KtorOutcome.NotModified` only when `exchange.conditional` is true. The
  outcome refreshes freshness metadata without the kit comparing a validator. If you return it
  for an exchange that sent no `If-None-Match` or `If-Modified-Since`, the kit rejects it with
  `Error(KtorFetchException)` and does not mark a stale value fresh.
- `KtorExchange` exposes `status`, `method`, `url`, whether the kit sent a conditional
  header, and the live `response`. Read the response only during `map`.
- `KtorFetchException(status, method, url, message, cause = null)` is the
  `StoreError.Fetch.cause` for an HTTP status the kit does not adopt. Transport and decode
  failures retain their original exception types.

## Response mapping

This table applies when `KtorErrorMapper` returns `KtorOutcome.Defer`.

| HTTP outcome | `FetcherResult` | Behavior |
| --- | --- | --- |
| 2xx other than 204, 205, and 206 with a body accepted by `decode` | `Success(value, validatorToken)` | `decode` runs. The Conditional requests section describes the validator selection. |
| `206 Partial Content` | `Error(KtorFetchException)` | The kit does not adopt a partial body as a complete representation. |
| `204 No Content` or `205 Reset Content` | `Error(KtorFetchException)` | Neither status carries a representation, so `decode` never runs. Handle them in a `KtorErrorMapper`. |
| `304 Not Modified` after a conditional request | `NotModified(newEtagOrNull)` | The kit adopts it only when the request carried exactly the validator that the kit wrote. A response ETag then replaces the recorded token, and null keeps the previous token. Otherwise, the kit refuses with an `Error(KtorFetchException)` that names the validators it did not set. |
| `304 Not Modified` without a conditional request | `Error(KtorFetchException)` | The kit treats the status as a protocol anomaly. |
| `KtorOutcome.NotModified` from a mapper without a conditional request | `Error(KtorFetchException)` | A mapper cannot refresh freshness for an exchange that sent no validator. |
| 404 or 410 with `KtorNotFoundPolicy.Error` | `Error(KtorFetchException)` | This policy is the nondestructive default. |
| 404 or 410 with `KtorNotFoundPolicy.Delete` | `Deleted` | This policy clears the resident value and its freshness metadata. |
| Other 4xx or 5xx | `Error(KtorFetchException)` | The exception retains the HTTP status, method, and URL. |
| Transport or I/O failure | `Error(originalException)` | `CancellationException` propagates instead. |
| `decode` throws | `Error(originalException)` | The kit retains the original decoder exception. |

The kit sets `expectSuccess = false` for its request so that the default mapping receives raw
statuses. A custom `HttpResponseValidator` can still throw, and the kit returns that exception
unchanged as `FetcherResult.Error`. If a 3xx other than 304 reaches the kit, it maps to
`Error(KtorFetchException)`.

## Conditional requests

For a GET or HEAD with a recorded validator, the kit sends one conditional header:

- The kit stores and sends an ETag verbatim, including quotes and a weak `W/` marker. The ETag
  becomes `If-None-Match`.
- When a successful 2xx has no ETag, the kit stores `Last-Modified` as `LM:<HTTP-date>`, and it
  becomes `If-Modified-Since` on the next conditional request.
- When both response headers are present, ETag wins.
- To ignore `Last-Modified`, set `lastModifiedFallback = false`. A previously stored `LM:`
  token also produces no conditional header while this option is false.

Core treats the validator token as opaque, but a persistent source of truth stores it in
its ETag field. A value backed by `Last-Modified` therefore has the `LM:` prefix visible in the
durable ETag column and to custom freshness validation or telemetry. ETags must be
well formed HTTP entity tags. The kit interprets a bare value that begins with the reserved
`LM:` prefix as `Last-Modified`.

On 304, the kit adopts a replacement token only when the response contains an ETag. A 304
with only `Last-Modified` returns `NotModified(null)`, which keeps the previous token. This
rule prevents a request based on an ETag from switching to `Last-Modified` after revalidation.

## Caveats

### Validator lifetime

Validators are scoped to residence. The first fetch after idle eviction, process restart with
a durable source of truth, or any hydration of a nonresident value is unconditional
because core does not restore the durable ETag into resident metadata. A successful
response that supplies a validator establishes conditional revalidation again for that
residence lifetime. The integration suite pins both the unconditional hydration request after
eviction and resident revalidation after a fetch that returns a validator.

### `HttpCache`

Ktor's `HttpCache` plugin conflicts with this kit's conditional path. It can add its own
conditional headers and replace a received 304 with a cached 2xx response, so Store would
observe `Success` instead of `NotModified`. The factory detects an installed `HttpCache`
and throws `IllegalArgumentException` by default.

`allowHttpCache = true` disables that guard, which runs at construction. It does not make the two
mechanisms compatible. Use it only when the client's cache cannot affect these requests or
when the changed 304 behavior is acceptable.

If `HttpCache` does contribute a conditional header, the request carries the `HttpCache` header
beside the kit's own, instead of exactly the one header that the kit wrote. The foreign validator
guard in [Methods and conditional headers](#methods-and-conditional-headers) then refuses every
304 that results. The cost of `allowHttpCache = true` is therefore larger than an occasional
incorrect `Success`: it costs successful revalidation entirely.

### Methods and conditional headers

The kit sends conditional headers only for GET and HEAD. Other methods fetch
unconditionally. Do not set `If-None-Match` or `If-Modified-Since` anywhere on these
requests: not in `configureRequest`, and not in the client's `defaultRequest` or any
client plugin. The kit removes both headers and then sets the one represented by its
recorded validator, or sets neither when no applicable validator exists.

That removal is scoped to the request builder, so it reaches `configureRequest` and
nothing later. A header that `defaultRequest` or another plugin contributes is added after the
builder runs, and it survives. The suite pins both outcomes on Ktor 3.5.2:

- With no recorded validator, the plugin's header reaches the server while the kit still
  regards the request as unconditional. On every fetch, the kit maps a 304 to
  `Error(KtorFetchException)` with the message "304 Not Modified was received without a
  conditional request".
- With a recorded validator, the plugin's header survives beside the kit's: a second
  entity tag appended to `If-None-Match`, or the other conditional header added outright.
  The kit refuses such a 304 and does not trust it. It refuses even when the plugin's header
  duplicates the kit's own value byte for byte, because the guard requires the request to
  carry exactly one conditional header. A header whose value matches is not enough. On every
  304 for a request that it made conditional, the kit compares the conditional headers that the
  request carried against the single header and value that it wrote. It maps any difference to
  `Error(KtorFetchException)` with the message "the conditional request carried validators the
  kit did not set". It reads those headers from `HttpResponse.request`, the one place where a
  plugin's contribution is visible to the kit. That visibility ends at Ktor's own plugin
  pipeline. The guard sees the request after Ktor's plugins ran and before the engine sends it.
  A header that an interceptor native to the engine injects there, such as an OkHttp
  interceptor or a Darwin session header, is invisible to the guard, and the kit would still
  trust it. Such interceptors must not add conditional headers either.

The refusal is the only way the kit can tell a 304 that answers its own validator from
one that answers a foreign one, so it runs before `KtorErrorMapper`: the exchange is
uninterpretable, and no mapper can recover which validator the server compared. Requests
that the kit did not make conditional, and every response other than 304, are unaffected. To
fix the refusal, stop contributing conditional headers from a plugin. Do not map the refusal
away.

### Representation identity

The `StoreKey` identity must determine the selected representation. Fold every
input that selects a representation into the key, including URL, `Accept`, `Accept-Language`,
locale, authorization scope, and other `Vary` axes. Reusing one key across variants can
send a validator for one representation while fetching another.

### Redirects

Ktor redirect handling carries conditional headers across redirects. Disable redirects for
these requests, or make sure that every redirect target selects the same representation as the
original request.

### Retry

The kit performs no retries. For retries at the transport level, compose Ktor's
`HttpRequestRetry` plugin on the client that the caller owns. For retries at the fetcher level,
compose the Store retry/backoff policy pack.

## Sample

```shell
./gradlew :ktor-sample:run
```

The headless JVM sample in [`ktor/sample`](sample) uses `MockEngine` to assert four scenes:
a 200 with an ETag followed by conditional 304 revalidation, a 500 surfaced through
`KtorFetchException`, the 404 policy choice between Error and Delete, and a `Last-Modified`
round trip through `If-Modified-Since`.
