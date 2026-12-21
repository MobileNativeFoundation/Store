# devtools

Development telemetry for Store6, with no UI. This published artifact provides a structured logger,
a monitor that keeps its state in memory, and a composite sink over the Store telemetry seam. Every
public entry point is `@ExperimentalStoreApi`. The seam is a freeze candidate and is not frozen.

## Install

`store6-devtools` is deferred from 6.0.0-alpha01 and is not on Maven Central. See the
artifact table in [STABILITY.md](../STABILITY.md). The following coordinates resolve only from a
local publication of `store6`.

```kotlin
kotlin {
    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(
                    "org.mobilenativefoundation.store:store6-devtools:6.0.0-SNAPSHOT",
                )
            }
        }
    }
}
```

Opt in to `ExperimentalStoreApi`, import
`org.mobilenativefoundation.store6.devtools.StoreTelemetryLogger`, and add this one builder line:

```kotlin
telemetry(StoreTelemetryLogger())
```

To install a logger and monitor together:

```kotlin
import org.mobilenativefoundation.store6.devtools.StoreDevtoolsMonitor
import org.mobilenativefoundation.store6.devtools.StoreTelemetryLogger
import org.mobilenativefoundation.store6.devtools.storeTelemetryOf

val logger = StoreTelemetryLogger()
val monitor = StoreDevtoolsMonitor()

val users = store<UserKey, User> {
    fetcher(userFetcher)
    telemetry(storeTelemetryOf(logger, monitor))
}
```

The module uses the full Store6 convention of 12 targets: Android, JVM, `iosArm64`,
`iosSimulatorArm64`, `iosX64`, `macosArm64`, `watchosArm64`, `tvosArm64`, JS, WasmJS,
`linuxX64`, and `mingwX64`.

## Monitor projection

`StoreDevtoolsMonitor.state` is a `StateFlow<DevtoolsSnapshot>`. A snapshot contains key summaries
sorted by namespace and canonical key, retained events from oldest to newest, the number of events
dropped from the bounded log, and the latest assigned sequence. `clearLog()` removes retained
events and resets the drop count. It preserves key summaries and the high water mark of the
sequence.

The monitor derives the key summary only from observed telemetry:

- `fetch_started` → `FETCHING`
- `fetch_succeeded` → `FRESH`, records the event time as the age anchor, and clears the last error
- `fetch_failed` → `ERROR` and records the structured error
- `invalidate` → `STALE`
- `clear` → `CLEARED` and removes the age anchor
- `serve` preserves the current state. When it is the first event for a key, the state is
  `OBSERVED`

The projection is not cache contents or engine truth. `FRESH` means only that the monitor has
observed no invalidation, clear, or failure since the latest success. It does not mean an engine
freshness policy would accept the value. `MaxAge` expiry emits no event, so it cannot change the projection. Age is
unknown until an observed successful fetch supplies an anchor.

## Installed cost and the zero cost boundary

Each monitor event performs a `StateFlow` compare and set update and rebuilds an immutable snapshot
over the current key summaries plus the event log, which has a bounded capacity. Capacity defaults
to 500. Overflow drops the oldest retained event and increments `droppedEvents`. Each logger event
allocates one formatted line and invokes its emitter synchronously. Installed telemetry therefore
has nonzero cost. Leaving telemetry unset preserves the core engine's unchanged null fast path.

`benchmarks` `TelemetryOverheadBenchmark` reports these JMH timings in µs/op
(score ± 99.9% score error):

| Path | Unset | Configured sink that does nothing |
| --- | ---: | ---: |
| `fetchGet` | 9.85882 ± 0.95009 | 8.76580 ± 0.09741 |
| `residentServe` | 0.206781 ± 0.002764 | 0.199851 ± 0.002588 |
| `streamEmissions` | 84.6412 ± 3.4787 | 82.2187 ± 1.4784 |

The benchmark resolved no positive timing overhead for a configured sink that does nothing. The
negative point estimates do not prove that such a sink is faster. The structure of the code
establishes the unset fast path, which a null check guards, but these comparisons do not prove
literal zero cost. Separate optional evidence from the GC profiler, run directly through JMH on
JDK 17, found resident allocations indistinguishable and fetch/stream allocation deltas within
uncertainty.

## Event vocabulary

[EVENTS.md](EVENTS.md) defines the v0 logger fields, event kinds, escaping, and rules for derived
state. Those fields and their order are fixed for a given published artifact version. Because v0 is
experimental, a later alpha can revise v0, and that change is recorded. Parser compatibility across
alphas is not guaranteed. v0 is not the Store 6.1 wire format. That decision remains open.
