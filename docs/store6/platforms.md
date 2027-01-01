# Platform targets

This page lists the Kotlin targets of each Store 6 library and the platform limitations that affect
how you use them. For the 6.0.0-alpha04 coordinates, see the [quickstart](./quickstart.md#install).
For API tiers, see the [stability policy](../../STABILITY.md).

## Library targets

The **full set** contains 12 Kotlin targets: `android`, `jvm`, `iosX64`, `iosArm64`,
`iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64`, `mingwX64`,
`js`, and `wasmJs`. Seven libraries declare smaller sets.

| Library | First release | Targets |
| --- | --- | --- |
| [core](../../core/build.gradle.kts) | alpha01 | Full set |
| [testing](../../testing/build.gradle.kts) | alpha01 | Full set |
| [sqldelight](../../sqldelight/build.gradle.kts) | alpha01 | Full set |
| [room](../../room/build.gradle.kts) | alpha01 | `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64` |
| [compose](../../compose/build.gradle.kts) | alpha01 | Full set |
| [graphql](../../graphql/build.gradle.kts) | alpha01 | Full set |
| [realtime](../../realtime/build.gradle.kts) | alpha01 | Full set |
| [mutations](../../mutations/build.gradle.kts) | alpha01 | Full set |
| [mutations-testing](../../mutations-testing/build.gradle.kts) | alpha01 | Full set |
| [mutations-sqldelight](../../mutations-sqldelight/build.gradle.kts) | alpha01 | Full set |
| [devtools](../../devtools/build.gradle.kts) | alpha02 | Full set |
| [devtools-inspector](../../devtools-inspector/build.gradle.kts) | alpha02 | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `js` (Node), `wasmJs` (browser) |
| [mutations-drain](../../mutations-drain/build.gradle.kts) | alpha02 | Full set |
| [mutations-drain-meeseeks](../../mutations-drain-meeseeks/build.gradle.kts) | alpha02 | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64` |
| [mutations-conflicts](../../mutations-conflicts/build.gradle.kts) | alpha01 | Full set |
| [paging-androidx](../../paging-androidx/build.gradle.kts) | alpha01 | Full set except `iosX64` |
| [file](../../file/build.gradle.kts) | alpha01 | Full set |
| [ktor](../../ktor/build.gradle.kts) | alpha01 | Full set |
| [opentelemetry](../../opentelemetry/build.gradle.kts) | alpha01 | `android`, `jvm` |
| [store5-interop](../../store5-interop/build.gradle.kts) | alpha05 | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `linuxX64`, `js`, `wasmJs` |
| [store5-interop-mutations](../../store5-interop-mutations/build.gradle.kts) | alpha05 | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `linuxX64`, `js`, `wasmJs` |

Starting with 6.0.0-alpha02, the [BOM](../../bom/build.gradle.kts) constrains the libraries in
this table from their first release on. The BOM has no target of its own.

## Limitations

- `watchosArm64` and `tvosArm64` are device targets. No watchOS or tvOS simulator target is
  declared.
- `room` has no `iosX64`, `mingwX64`, `js`, or `wasmJs` target.
- `sqldelight` and `mutations-sqldelight` require a synchronous SQLDelight driver. On `js` and
  `wasmJs`, they compile but do not run. See the [SQLDelight adapter](../../sqldelight/README.md).
- On `wasmJs`, `devtools-inspector` supports only the browser.

## Toolchain

The libraries are built with Kotlin 2.3.21. The Android artifacts use `minSdk = 24` and Java 11
bytecode. `mutations-drain-meeseeks` requires a Java 17 toolchain on the JVM because of its
Meeseeks dependency. An Android app that uses it also needs `compileSdk` 35 or later, `jvmTarget` 17
or later, and core library desugaring. See its
[install section](../../mutations-drain-meeseeks/README.md#install).

## Swift

The [Swift package](../../store6-swift/README.md) is for iOS and macOS apps without Kotlin code.
Releases include it from 6.0.0-alpha04 on. It supports iOS 15 and macOS 12 or later. Its XCFramework
contains `iosArm64`, `iosSimulatorArm64`, `iosX64`, and `macosArm64`. It has no watchOS or tvOS
product. See its [limits](../../store6-swift/README.md#limits).

An app can also call Store's Kotlin API from Swift, through its own Kotlin framework. Store's
functions declare no `@Throws`, so an exception such as `StoreException` can then terminate the
process, and Swift `async throws` alone does not make it catchable. Call them through Kotlin
functions of the app that declare `@Throws`. The Swift package reports such failures as Swift errors.
