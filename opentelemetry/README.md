# opentelemetry

An OpenTelemetry sink for Store6 over the Store telemetry seam. The single public class,
`OpenTelemetryStoreTelemetry`, records metrics for every telemetry hook. If you opt in, it also
synthesizes one span for each settled fetch. Every public entry point is `@ExperimentalStoreApi`.
The seam is a freeze candidate and is not frozen.

## Install

`store6-opentelemetry` is on Maven Central. Import the BOM to keep it on the same version as
`store6-core`:

```kotlin
repositories {
    mavenCentral()
    google()
}

dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
    implementation("org.mobilenativefoundation.store:store6-opentelemetry")
}
```

This module targets JVM and Android only.

Without the BOM, put the version on each artifact, for example `org.mobilenativefoundation.store:store6-opentelemetry:6.0.0-alpha01`.
For `6.0.0-SNAPSHOT` builds, see [Use snapshot builds](../docs/store6/quickstart.md#use-snapshot-builds) in the quickstart.

Opt in to `ExperimentalStoreApi`, construct the sink from the app's `OpenTelemetry`, and add
one builder line:

```kotlin
import org.mobilenativefoundation.store6.opentelemetry.OpenTelemetryStoreTelemetry

val users = store<UserKey, User> {
    fetcher(userFetcher)
    telemetry(OpenTelemetryStoreTelemetry(openTelemetry))
}
```

To install it beside the devtools sinks, compose with `storeTelemetryOf` from the `devtools`
artifact: `telemetry(storeTelemetryOf(logger, monitor, otelSink))`. Neither artifact depends
on the other.

Construction reads the meter and tracer providers once from the `OpenTelemetry` that you pass, so
construct the sink after the app's SDK is built. The sink accepts `OpenTelemetry.noop()` and
records nothing. There is no global lookup, and nothing detects a missing SDK at install time.

## Targets

The targets are `androidTarget` (minSdk 24, the Store6 convention) and `jvm` only, because the
sink builds on `opentelemetry-java`, which publishes JVM bytecode. The other Store6 targets keep
the telemetry seam and the devtools sinks. They gain an OpenTelemetry bridge when a multiplatform
OpenTelemetry API with stable metrics exists.

Android consumers inherit the requirements of `opentelemetry-java`: API level 23 or later with
core library desugaring (see `VERSIONING.md` in `opentelemetry-java`). For `minSdk` below 26, the
`opentelemetry-android` guidance also applies: enable `isCoreLibraryDesugaringEnabled`, depend on
a current `desugar_jdk_libs`, use AGP 8.3.0 or later, and set
`android.useFullClasspathForDexingTransform=true` in `gradle.properties`. This artifact uses
the OpenTelemetry API, not the SDK, and ships no R8 keep rules. The app's OpenTelemetry SDK carries its
own.

`opentelemetry-api` (Apache-2.0, like Store) arrives at `api` scope together with its
`opentelemetry-context` dependency. Apps that use an OpenTelemetry BOM should align versions
through the BOM. This artifact's pin is a floor, not a mandate.

## Signals

[SIGNALS.md](SIGNALS.md) defines the v0 vocabulary in full. The following table summarizes it:

| Signal | Name | Recorded on |
| --- | --- | --- |
| Counter `{attempt}` | `store6.fetch.attempts` | fetch start |
| Histogram `s` | `store6.fetch.duration` | fetch success/failure (`error.type` on failure) |
| Counter `{serve}` | `store6.serves` | every public serve (`store6.origin`) |
| Counter `{invalidation}` | `store6.invalidations` | invalidation |
| Counter `{clear}` | `store6.clears` | clear |
| Span (when you opt in) | `store6.fetch` | fetch success/failure |

The histogram unit is seconds, and the devtools v0 logger logs `fetch_ms` in milliseconds. Do not
mix them in one dashboard query.

Fetch spans are standalone. The sink synthesizes them after the fetch settles, so they never join
a caller trace and never become the parent of the fetcher's own HTTP spans. To inspect individual
fetches, enable spans with `emitSpans = true`. To attach `store6.key`, add
`keyAttributeOnSpans = true`. Keys never appear on metrics.

## Identity, values, and diagnostics

Stored values never cross the telemetry seam. This sink also never emits `StoreError` messages or
causes, and it never records exceptions on spans. Failures carry only the variant name in
`error.type`. Namespaces and, when you opt in, key canonical ids are the only identity that
leaves the process. If namespaces or keys embed tenant or user identifiers, treat span export
accordingly.

## Installed cost and the zero cost boundary

Each hook performs one concurrent map read (after a namespace's first event), one instrument
`add`/`record` into the app's SDK, and, for spans, one span build with two timestamps. The sink
interns one attribute set for each namespace, bounded by `maxNamespaces` (default 512). Beyond
that bound, further namespaces coalesce into `store6.namespace = "overflow"`. After construction,
hooks never throw. The sink discards failures inside the OpenTelemetry implementation.

Hooks stay nonblocking only if the SDK configuration is nonblocking. Samplers run inside span
start, and span processors run inside span end, synchronously on the calling thread. Use batching
span processors and prompt samplers. A synchronous exporter inside a span processor stalls Store
engine threads. Metric recording writes synchronously into the SDK's aggregation storage (bounded
work). Metric collection and export run on the reader's own schedule. To silence one instrument
(for example, `store6.serves` on a hot store), register a view when you build the meter provider:

```kotlin
SdkMeterProvider.builder()
    .registerView(
        InstrumentSelector.builder().setName("store6.serves").build(),
        View.builder().setAggregation(Aggregation.drop()).build(),
    )
```

Leaving `telemetry` unset preserves the core engine's null fast path.
