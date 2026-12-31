# Devtools and the inspector

Canonical page: https\://store.mattramotar.dev/docs/store6/guides/devtools

Markdown: https\://store.mattramotar.dev/llms/store6/guides/devtools.md

Source kind: site-authored; source path: content/docs/store6/guides/devtools.mdx

`store6-devtools` observes Store's telemetry seam without reading Store internals. It provides a
structured logger, a monitor that keeps state in memory, and a composite sink.
`store6-devtools-inspector` renders the monitor's state inside a Compose app. Nothing leaves the
app process.

> **Note**
>
> `store6-devtools` and `store6-devtools-inspector` are experimental, so their public declarations can
> change or be removed in any release. See [API tiers](https://store.mattramotar.dev/llms/store6/concepts/api-tiers.md) for the opt in
> contract.

## Add the artifacts

Both artifacts are on Maven Central. The first release that has them is 6.0.0-alpha02. Import the
BOM to keep them on the same version as `store6-core`:

```kotlin
dependencies {
    implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha04"))
    implementation("org.mobilenativefoundation.store:store6-devtools")
    implementation("org.mobilenativefoundation.store:store6-devtools-inspector")
}
```

The logger and the monitor need only `store6-devtools`. Add `store6-devtools-inspector` for the
Compose UI.

## Install the logger

Opt in to `ExperimentalStoreApi`, import `StoreTelemetryLogger`, and add one line to the store
builder:

```kotlin
telemetry(StoreTelemetryLogger())
```

To log events and also keep state for the inspector, install both sinks together:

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

`storeTelemetryOf` calls its sinks in registration order. Each sink must follow the telemetry
contract. Handlers don't suspend, don't block, and never throw into Store.

`store6-devtools` targets all twelve Store 6 targets: Android, JVM, `iosArm64`,
`iosSimulatorArm64`, `iosX64`, `macosArm64`, `watchosArm64`, `tvosArm64`, JS, WasmJS, `linuxX64`,
and `mingwX64`.

## Read the v0 log line

`StoreTelemetryLogger` writes one line per event, with fields in this order:

```text
<label> v0 seq=<Long> t_ms=<Long> evt=<kind> ns=<String> key=<String> [origin=<Origin>] [fetch_ms=<Long>] [error=<StoreError variant>]
```

`seq` starts at 1 for each logger. `t_ms` is the whole number of monotonic milliseconds since the
logger was created. `ns` and `key` are the two parts of the `StoreKey` identity. Optional fields
keep the order `origin`, `fetch_ms`, then `error`, and each event writes only the fields that apply.

There are six event kinds:

| `evt`             | Additional fields   | Meaning                                                                                              |
| ----------------- | ------------------- | ---------------------------------------------------------------------------------------------------- |
| `fetch_started`   | none                | A fetch attempt started.                                                                             |
| `fetch_succeeded` | `fetch_ms`          | A fetch committed or revalidated successfully, or Store dropped its answer because of a later write. |
| `fetch_failed`    | `fetch_ms`, `error` | A fetch ended with an error.                                                                         |
| `serve`           | `origin`            | A public read served a visible value.                                                                |
| `invalidate`      | none                | Invalidation completed.                                                                              |
| `clear`           | none                | Clearing completed.                                                                                  |

`error` is one of `Fetch`, `Persistence`, `Conversion`, `FreshnessUnsatisfiable`, `Conflict`, or
`Missing`. The logger formats the line and calls its emitter synchronously on the handler's thread.
Concurrent handlers get unique sequence numbers, but delivery isn't serialized, so a higher
sequence can arrive first. Order events by `seq`, not by arrival. A custom emitter must return
quickly and be thread safe.

The label must not be blank, and it can't contain whitespace, control characters, `"`, `=`, or
`\`. The logger quotes and escapes identity values that contain delimiters or line breaks, so each
event stays on one line.

Logger lines and the inspector show identities and lifecycle facts. They never show stored values
or a `StoreError` message or cause. The monitor does keep the structured `StoreError` in memory, so
app code that reads `monitor.state` can see its message and cause.

> **Note**
>
> v0 is versioned and experimental. Its names and field order don't change within v0, but a later
> alpha can revise the vocabulary. It is not the Store 6.1 wire format, and a parser for one alpha
> might not work with another.

## Read the monitor state

`StoreDevtoolsMonitor.state` is a `StateFlow<DevtoolsSnapshot>`. Each snapshot contains key
summaries sorted by namespace and canonical key, the retained events from oldest to newest, the
number of events dropped from the bounded log, and the latest sequence number.

The monitor derives key state only from the events it observed:

| Observed event    | Derived state                                                   | Other changes                                                       |
| ----------------- | --------------------------------------------------------------- | ------------------------------------------------------------------- |
| `fetch_started`   | `FETCHING`                                                      | Increments the fetch count.                                         |
| `fetch_succeeded` | `FRESH`                                                         | Records the event time as the age anchor and clears the last error. |
| `fetch_failed`    | `ERROR`                                                         | Keeps the structured error.                                         |
| `invalidate`      | `STALE`                                                         | Keeps the other observed facts.                                     |
| `clear`           | `CLEARED`                                                       | Removes the age anchor.                                             |
| `serve`           | The current state, or `OBSERVED` for the first event of the key | Records the last origin and increments the serve count.             |

> **Note**
>
> `FRESH` doesn't mean the value is fresh by Store's rules. It means only that the monitor hasn't
> observed an invalidation, clear, or failure since the latest success. Staleness from a policy and
> `MaxAge` expiry emit no event, so they can't change this state. When an open `MaxAge` stream fetches
> again, the monitor sees that fetch. Age stays unknown until the monitor
> observes a successful fetch.

The monitor keeps 500 events by default. When the log is full, it drops the oldest event and
increments `droppedEvents`, and key summaries stay. `clearLog()` removes the retained events and
resets the drop count. It keeps key summaries and the latest sequence number.

## Show the inspector

The inspector has two Compose hosts:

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

Install the same `monitor` in the Store builder. `StoreInspector(monitor)` renders the inspector
directly. `StoreInspectorOverlay` wraps your app content with a floating toggle and a panel over the
lower half of the screen.

The inspector has three tabs:

* **Keys** shows the namespace, canonical key, derived state, last served origin, and the age since
  the last observed success.
* **Timeline** shows the events for one key in order, with each v0 event kind and the derived state
  after it. If the retained history starts with `serve`, that row is `OBSERVED`. The inspector
  doesn't reconstruct dropped history.
* **Events** shows retained events with the newest first, and reports how many older events were
  dropped.

The composables read the monitor's `StateFlow`. There are no sockets, host tools, or web panel.

The inspector targets eight platforms: Android, JVM, `iosArm64`, `iosSimulatorArm64`, `iosX64`,
`macosArm64`, JS, and WasmJS. JS runs on Node. WasmJS runs only in a browser, because the Compose
UI dependencies support only the browser there.

## Try the demo app

The repository includes `devtools-demo`, an unpublished app that installs the logger and monitor
together and wraps its content in `StoreInspectorOverlay`. Its fetcher has latency and failure
controls, and the screen can invalidate or clear one key. It runs on Android, JVM desktop,
`iosX64`, `iosArm64`, and `iosSimulatorArm64`.

### Desktop

From the repository root, run:

```shell
./gradlew :devtools-demo:run
```

A window titled `store6 devtools demo` opens.

### Android

Connect an emulator or device, then build, install, and launch on that device's serial:

```shell
adb devices
./gradlew :devtools-demo-android:assembleDebug
ANDROID_SERIAL=<serial> ./gradlew :devtools-demo-android:installDebug
adb -s <serial> shell am start -n org.mobilenativefoundation.store6.devtoolsdemo/.MainActivity
```

Replace `<serial>` with one `device` entry from `adb devices`.

### iOS

Build the Kotlin framework:

```shell
./gradlew :devtools-demo:linkDebugFrameworkIosSimulatorArm64
```

Open `devtools-demo/iosApp/iosApp.xcodeproj` in Xcode, select an iOS simulator, and run the
`iosApp` scheme. The app requires iOS 15. To build it from the command line, run this from the
repository root:

```shell
cd devtools-demo
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -sdk iphonesimulator build
```

### Use the inspector

On Android or iOS:

1. Launch the app and open the inspector with the floating action button.
2. Confirm the key shows `FRESH` and its age counts up.
3. Set latency to 3000 ms, tap **Invalidate**, and confirm `STALE`, then `FETCHING`, then the
   refreshed content.
4. Turn on failure, tap **Invalidate**, and confirm `ERROR` and `fetch_failed`.
5. Tap **Clear** and confirm `CLEARED`.
6. Confirm that logcat or the Xcode console shows v0 logger lines.

## Know the cost of telemetry

Each monitor event updates a `StateFlow` with compare and set and rebuilds an immutable snapshot of
the key summaries and bounded log. Each logger event formats one line and calls its emitter
synchronously, so the emitter's work adds to the cost.

With telemetry unset, the engine keeps its null path. Each call site checks for null and skips the
work, and the engine allocates no fetch duration mark. See the
[performance guide](https://store.mattramotar.dev/llms/store6/guides/performance.md) to measure the overhead.

## Next steps

* [Freshness policies](https://store.mattramotar.dev/llms/store6/concepts/freshness.md) explains when a value counts as stale.
* [Extending Store through the seam](https://store.mattramotar.dev/llms/store6/guides/extending.md) covers custom telemetry sinks.
* [Mutation inspection](https://store.mattramotar.dev/llms/store6/mutations/inspection.md) covers journal inspection and mutation
  events.
