# Platform targets

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/platforms

Markdown: https\://store.mobilenativefoundation.org/llms/store6/platforms.md

Source kind: source-synced; source path: docs/store6/platforms.md

Source revision: 232eb2c08664f907276442957b58d531ebe25e90

This page lists the Kotlin targets of each Store 6 library and the platform limitations that affect
how you use them. For the 6.0.0-alpha01 coordinates, see the [quickstart](https://store.mobilenativefoundation.org/docs/store6/quickstart#install).
For API tiers, see the [stability policy](https://store.mobilenativefoundation.org/llms/store6/stability.md).

## Library targets

The **full set** contains 12 Kotlin targets: `android`, `jvm`, `iosX64`, `iosArm64`,
`iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64`, `mingwX64`,
`js`, and `wasmJs`. Five libraries declare smaller sets.

| Library                                                                                                                           | 6.0.0-alpha01 | Targets                                                                                                    |
| --------------------------------------------------------------------------------------------------------------------------------- | ------------- | ---------------------------------------------------------------------------------------------------------- |
| [core](https://github.com/MobileNativeFoundation/Store/blob/store6/core/build.gradle.kts)                                         | Included      | Full set                                                                                                   |
| [testing](https://github.com/MobileNativeFoundation/Store/blob/store6/testing/build.gradle.kts)                                   | Included      | Full set                                                                                                   |
| [sqldelight](https://github.com/MobileNativeFoundation/Store/blob/store6/sqldelight/build.gradle.kts)                             | Included      | Full set                                                                                                   |
| [room](https://github.com/MobileNativeFoundation/Store/blob/store6/room/build.gradle.kts)                                         | Included      | `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64`   |
| [compose](https://github.com/MobileNativeFoundation/Store/blob/store6/compose/build.gradle.kts)                                   | Included      | Full set                                                                                                   |
| [graphql](https://github.com/MobileNativeFoundation/Store/blob/store6/graphql/build.gradle.kts)                                   | Included      | Full set                                                                                                   |
| [realtime](https://github.com/MobileNativeFoundation/Store/blob/store6/realtime/build.gradle.kts)                                 | Included      | Full set                                                                                                   |
| [mutations](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations/build.gradle.kts)                               | Included      | Full set                                                                                                   |
| [mutations-testing](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-testing/build.gradle.kts)               | Included      | Full set                                                                                                   |
| [mutations-sqldelight](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-sqldelight/build.gradle.kts)         | Included      | Full set                                                                                                   |
| [devtools](https://github.com/MobileNativeFoundation/Store/blob/store6/devtools/build.gradle.kts)                                 | Deferred      | Full set                                                                                                   |
| [devtools-inspector](https://github.com/MobileNativeFoundation/Store/blob/store6/devtools-inspector/build.gradle.kts)             | Deferred      | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `js` (Node), `wasmJs` (browser) |
| [mutations-drain](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-drain/build.gradle.kts)                   | Deferred      | Full set                                                                                                   |
| [mutations-drain-meeseeks](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-drain-meeseeks/build.gradle.kts) | Deferred      | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `js` (Node)                                   |
| [mutations-conflicts](https://github.com/MobileNativeFoundation/Store/blob/store6/mutations-conflicts/build.gradle.kts)           | Included      | Full set                                                                                                   |
| [paging-androidx](https://github.com/MobileNativeFoundation/Store/blob/store6/paging-androidx/build.gradle.kts)                   | Included      | Full set except `iosX64`                                                                                   |
| [file](https://github.com/MobileNativeFoundation/Store/blob/store6/file/build.gradle.kts)                                         | Included      | Full set                                                                                                   |
| [ktor](https://github.com/MobileNativeFoundation/Store/blob/store6/ktor/build.gradle.kts)                                         | Included      | Full set                                                                                                   |
| [opentelemetry](https://github.com/MobileNativeFoundation/Store/blob/store6/opentelemetry/build.gradle.kts)                       | Included      | `android`, `jvm`                                                                                           |

The [BOM](https://github.com/MobileNativeFoundation/Store/blob/store6/bom/build.gradle.kts) constrains the 15 included libraries and has no target of its
own. The four deferred libraries are not on Maven Central.

## Limitations

* `watchosArm64` and `tvosArm64` are device targets. No watchOS or tvOS simulator target is
  declared.
* `room` has no `iosX64`, `mingwX64`, `js`, or `wasmJs` target.
* `sqldelight` and `mutations-sqldelight` require a synchronous SQLDelight driver. On `js` and
  `wasmJs`, they compile but do not run. See the [SQLDelight adapter](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md).
* On `wasmJs`, `devtools-inspector` supports only the browser.

## Toolchain

The libraries are built with Kotlin 2.3.20. The Android artifacts use `minSdk = 24` and Java 11
bytecode. `mutations-drain-meeseeks` requires a Java 17 toolchain on the JVM because of its
Meeseeks dependency.

## Swift

6.0.0-alpha01 does not include the [Swift facade](https://github.com/MobileNativeFoundation/Store/blob/store6/store6-swift/README.md). Its local
XCFramework declares `iosArm64`, `iosSimulatorArm64`, `iosX64`, and `macosArm64`. The
[Swift package](https://github.com/MobileNativeFoundation/Store/blob/store6/store6-swift/Package.swift) supports iOS 15 and macOS 12 or later. It declares no watchOS
or tvOS product.

Some raw Kotlin maintenance failures, acknowledgement/status failures, and failures on a closed
Store lack declared Swift error conversion and can terminate the process. Swift `async throws`
alone does not make them catchable. See the facade's
[boundaries](https://github.com/MobileNativeFoundation/Store/blob/store6/store6-swift/README.md#boundaries).
