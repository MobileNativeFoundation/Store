# devtools-inspector

A Compose Multiplatform inspector for a `StoreDevtoolsMonitor` that runs inside your app's process.
The published artifact is `@ExperimentalStoreApi`. It reads the monitor's `StateFlow`, which the
monitor derives from events, and it does not inspect Store internals.

## Dependency

`store6-devtools-inspector` is deferred from 6.0.0-alpha01 and is not on Maven Central. See the
artifact table in [STABILITY.md](../STABILITY.md). The following coordinates resolve only from a
local publication of `store6`.

```kotlin
kotlin {
    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(
                    "org.mobilenativefoundation.store:store6-devtools-inspector:6.0.0-SNAPSHOT",
                )
            }
        }
    }
}
```

## Entry points

```kotlin
import androidx.compose.runtime.Composable
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.devtools.StoreDevtoolsMonitor
import org.mobilenativefoundation.store6.devtools.compose.StoreInspector
import org.mobilenativefoundation.store6.devtools.compose.StoreInspectorOverlay

@OptIn(ExperimentalStoreApi::class)
@Composable
fun InspectorOnly(monitor: StoreDevtoolsMonitor) {
    StoreInspector(monitor)
}

@OptIn(ExperimentalStoreApi::class)
@Composable
fun AppWithInspector(
    monitor: StoreDevtoolsMonitor,
    content: @Composable () -> Unit,
) {
    StoreInspectorOverlay(monitor = monitor, content = content)
}
```

Install the same `monitor` in the Store builder with `telemetry(monitor)`, or combine it with
another sink through `storeTelemetryOf(...)`. `StoreInspector` renders the inspector directly.
`StoreInspectorOverlay` wraps application content with a floating toggle and an inspector panel
that covers the lower half. The two examples are alternative hosts.

The final target subset is Android, JVM, `iosArm64`, `iosSimulatorArm64`, `iosX64`,
`macosArm64`, JS, and WasmJS. JS uses Node. WasmJS uses a browser test/runtime because the Compose
UI dependency graph supports only the browser on this toolchain. This artifact publishes no other
Store6 targets.

## What it shows

The current tabs are:

- **Keys:** namespace, canonical key, derived state, last served origin, and age since the last
  observed success.
- **Timeline:** chronological rows for one key. Each row is labelled with the derived state after
  that event, the exact v0 event kind, and the elapsed offset. The header shows the key's current
  derived state and age. A served event retains the prior row's state. When retained history
  begins with a serve, its row is `OBSERVED` because the inspector does not reconstruct dropped
  history.
- **Events:** the retained event log, newest first, with a count of dropped events.

The timeline is a table of rows derived from telemetry. It is not a freshness chart, and it cannot
infer policy staleness or events that were never observed. The tab model leaves room for a future
Outbox view, which is not implemented here. Everything stays in process: there are no sockets,
host tools, or web panel.
