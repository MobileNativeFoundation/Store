# Store6 OpenTelemetry vocabulary v0

This vocabulary is versioned but **EXPERIMENTAL**. Its names are stable within v0. It is an
instrumentation vocabulary for the OpenTelemetry API. The app's SDK owns exporters, sampling,
temporality, and transport. This vocabulary is **not** the Store 6.1 wire format.

The sink observes identities and lifecycle facts only. Stored values never cross the
telemetry seam. `StoreError` messages and causes are never exported. Failures carry only the
variant name.

## Instruments

| Instrument | Kind | Unit | Recorded on | Attributes |
| --- | --- | --- | --- | --- |
| `store6.fetch.attempts` | Counter | `{attempt}` | start of the fetch coroutine | `store6.namespace` |
| `store6.fetch.duration` | Histogram | `s` | fetch success or terminal failure | `store6.namespace`, and `error.type` on failure only |
| `store6.serves` | Counter | `{serve}` | every successful public serve | `store6.namespace`, `store6.origin` |
| `store6.invalidations` | Counter | `{invalidation}` | successful invalidation | `store6.namespace` |
| `store6.clears` | Counter | `{clear}` | successful clear | `store6.namespace` |

The histogram sets explicit bucket boundaries advice
`[0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0]` (the
semantic conventions' HTTP client duration boundaries). Advice is a hint: the SDK honors it
under the default aggregation, and a registered view overrides it.

The histogram unit is **seconds**. The devtools v0 logger emits `fetch_ms` in milliseconds.

## Attributes

| Attribute | Values |
| --- | --- |
| `store6.namespace` | `StoreKey.namespace.value`, verbatim, subject to the cardinality bound described in the next section. `overflow` is a reserved value. |
| `store6.origin` | `MEMORY`, `SOT`, `FETCHER`, `OVERLAY`. These are the `Origin` enum names, and they match `EVENTS.md`. |
| `error.type` | Exactly one of `Fetch`, `Persistence`, `Conversion`, `FreshnessUnsatisfiable`, `Conflict`, `Missing`. These are the `StoreError` variant names, which are frozen for the 6.x major and identical to the v0 error names in `EVENTS.md`. Present only on failures. |
| `store6.key` | `StoreKey.canonicalId()`. Spans only, only with `keyAttributeOnSpans = true`. Never on metrics. |

Constructor `extraAttributes` are merged into every metric point and span. The sink overwrites an
entry that collides with an attribute name that the sink owns.

## Cardinality bound

Store's key design guidance allows dynamic namespaces (one per organization, for example), so
the sink bounds namespace cardinality itself. Attribute sets are interned per namespace. After
`maxNamespaces` (default 512) distinct namespaces have been interned, later namespaces record
under `store6.namespace = "overflow"`. Under concurrent first observations the interned count
can exceed the bound by the number of racing namespaces. The bound is a memory and cardinality
guard, not an exact quota. There is no eviction. Analysis per entity belongs on spans with
`keyAttributeOnSpans`, not on metrics. The SDK's own cardinality limits per instrument remain
the backstop.

## Fetch span (optional, `emitSpans = true`)

| Field | Value |
| --- | --- |
| Name | `store6.fetch`, a constant. The namespace is an attribute. |
| Kind | `INTERNAL` |
| Parent | None. The span never joins a caller trace. |
| Timestamps | End is the wall clock at the terminal hook. Start is end minus the duration that the engine measured, clamped at zero. The span duration equals the engine's measured duration exactly whenever the clamp does not engage, and durations that the engine produces cannot engage it. |
| Attributes | `store6.namespace`, `error.type` on failure, `store6.key` when you opt in, plus `extraAttributes` |
| Status | Unset on success. `ERROR` without description on failure (`error.type` carries the variant). |

The sink emits one span per settled fetch. Superseded fetches have no terminal hook and therefore no span
and no `store6.fetch.duration` point. See the next section. A span that is started and then abandoned
cannot occur, because the span is created complete at terminal time. Durations that are negative or not finite
(impossible from the engine, possible through direct hook calls) are dropped entirely, from
both the histogram and the span.

## Attempts versus settlements

`store6.fetch.attempts` counts fetch starts. The `store6.fetch.duration` histogram counts
settlements. Consider one sink instance over its lifetime, with hooks that the engine produces
and an SDK that does not throw when it records. In that case, attempts minus settlements equals superseded fetches plus
fetches currently in flight. A partially failing SDK or direct hook calls with invalid
durations can decouple the two instruments. After export, the arithmetic also
survives only under cumulative temporality with lossless collection. Delta temporality,
process restarts, and dropped points all break it. Treat the subtraction as a
heuristic for one process lifetime, not an invariant.

## Instrumentation scope

Meter and tracer use the scope name `org.mobilenativefoundation.store6.opentelemetry` with
the artifact version as the scope version.

## Change policy

As an experimental vocabulary, v0 can still change at an alpha boundary. The alpha release notes
record any v0 change to an instrument, attribute, value, or span shape. Compatibility for dashboards
across alphas is not guaranteed.
