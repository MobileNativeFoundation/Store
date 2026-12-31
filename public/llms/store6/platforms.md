# Platform targets

Canonical page: https\://store.mattramotar.dev/docs/store6/platforms

Markdown: https\://store.mattramotar.dev/llms/store6/platforms.md

Source kind: source-synced; source path: docs/store6/platforms.md

Source revision: 00b2c7f419ccb727f54e40e07f46426c699a2376

This page lists the Kotlin targets of each Store 6 library and the platform limitations that affect
how you use them. For the 6.0.0-alpha04 coordinates, see the [quickstart](https://store.mattramotar.dev/docs/store6/quickstart#install).
For API tiers, see the [stability policy](https://store.mattramotar.dev/llms/store6/stability.md).

## Library targets

The **full set** contains 12 Kotlin targets: `android`, `jvm`, `iosX64`, `iosArm64`,
`iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64`, `mingwX64`,
`js`, and `wasmJs`. Five libraries declare smaller sets.

| Library                                                                                                                           | First release | Targets                                                                                                    |
| --------------------------------------------------------------------------------------------------------------------------------- | ------------- | ---------------------------------------------------------------------------------------------------------- |
| [core](https://github.com/MobileNativeFoundation/Store/blob/store6/core/build.gradle.kts)                                         | alpha01       | Full set                                                                                                   |
| [testing](https://github.com/MobileNativeFoundation/Store/blob/store6/testing/build.gradle.kts)                                   | alpha01       | Full set                                                                                                   |
| [sqldelight](https://github.com/MobileNativeFoundation/Store/blob/store6/sqldelight/build.gradle.kts)                             | alpha01       | Full set                                                                                                   |
| [room](https://github.com/MobileNativeFoundation/Store/blob/store6/room/build.gradle.kts)                                         | alpha01       | `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64`   |
| [compose](https://github.com/MobileNativeFoundation/Store/blob/store6/compose/build.gradle.kts)                                   | alpha01       | Full set                                                                                                   |
| [graphql](https://github.com/MobileNativeFoundation/Store/blob/store6/graphql/build.gradle.kts)                                   | alpha01       | Full set                                                                                                   |
| [realtime](https://github.com/MobileNativeFoundation/Store/blob/store6/realtime/build.gradle.kts)                                 | alpha01       | Full set                                                                                                   |
| [mutations](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations/build.gradle.kts)                               | alpha01       | Full set                                                                                                   |
| [mutations-testing](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-testing/build.gradle.kts)               | alpha01       | Full set                                                                                                   |
| [mutations-sqldelight](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-sqldelight/build.gradle.kts)         | alpha01       | Full set                                                                                                   |
| [devtools](https://github.com/MobileNativeFoundation/Store/blob/store6/devtools/build.gradle.kts)                                 | alpha02       | Full set                                                                                                   |
| [devtools-inspector](https://github.com/MobileNativeFoundation/Store/blob/store6/devtools-inspector/build.gradle.kts)             | alpha02       | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `js` (Node), `wasmJs` (browser) |
| [mutations-drain](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-drain/build.gradle.kts)                   | alpha02       | Full set                                                                                                   |
| [mutations-drain-meeseeks](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-drain-meeseeks/build.gradle.kts) | alpha02       | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `js` (Node)                                   |
| [mutations-conflicts](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-conflicts/build.gradle.kts)           | alpha01       | Full set                                                                                                   |
| [paging-androidx](https://github.com/MobileNativeFoundation/Store/blob/store6/paging-androidx/build.gradle.kts)                   | alpha01       | Full set except `iosX64`                                                                                   |
| [file](https://github.com/MobileNativeFoundation/Store/blob/store6/file/build.gradle.kts)                                         | alpha01       | Full set                                                                                                   |
| [ktor](https://github.com/MobileNativeFoundation/Store/blob/store6/ktor/build.gradle.kts)                                         | alpha01       | Full set                                                                                                   |
| [opentelemetry](https://github.com/MobileNativeFoundation/Store/blob/store6/opentelemetry/build.gradle.kts)                       | alpha01       | `android`, `jvm`                                                                                           |

Starting with 6.0.0-alpha02, the [BOM](https://github.com/MobileNativeFoundation/Store/blob/store6/bom/build.gradle.kts) constrains the 19 libraries in
this table. The BOM has no target of its own.

## Limitations

* `watchosArm64` and `tvosArm64` are device targets. No watchOS or tvOS simulator target is
  declared.
* `room` has no `iosX64`, `mingwX64`, `js`, or `wasmJs` target.
* `sqldelight` and `mutations-sqldelight` require a synchronous SQLDelight driver. On `js` and
  `wasmJs`, they compile but do not run. See the [SQLDelight adapter](https://store.mattramotar.dev/llms/store6/sqldelight.md).
* On `wasmJs`, `devtools-inspector` supports only the browser.

## Toolchain

The libraries are built with Kotlin 2.3.21. The Android artifacts use `minSdk = 24` and Java 11
bytecode. `mutations-drain-meeseeks` requires a Java 17 toolchain on the JVM because of its
Meeseeks dependency. An Android app that uses it also needs `compileSdk` 35 or later, `jvmTarget` 17
or later, and core library desugaring. See its
[install section](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-drain-meeseeks/README.md#install).

## Swift

The [Swift package](https://github.com/MobileNativeFoundation/Store/blob/store6/store6-swift/README.md) is for iOS and macOS apps without Kotlin code.
Releases include it from 6.0.0-alpha04 on. It supports iOS 15 and macOS 12 or later. Its XCFramework
contains `iosArm64`, `iosSimulatorArm64`, `iosX64`, and `macosArm64`. It has no watchOS or tvOS
product. See its [limits](https://github.com/MobileNativeFoundation/Store/blob/store6/store6-swift/README.md#limits).

An app can also call Store's Kotlin API from Swift, through its own Kotlin framework. Store's
functions declare no `@Throws`, so an exception such as `StoreException` can then terminate the
process, and Swift `async throws` alone does not make it catchable. Call them through Kotlin
functions of the app that declare `@Throws`. The Swift package reports such failures as Swift errors.
