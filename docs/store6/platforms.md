# Platform targets

This page lists the Kotlin targets of each Store 6 library and the platform limitations that affect
how you use them. For the 6.0.0-alpha01 coordinates, see the [quickstart](./quickstart.md#install).
For API tiers, see the [stability policy](../../STABILITY.md).

## Library targets

The **full set** contains 12 Kotlin targets: `android`, `jvm`, `iosX64`, `iosArm64`,
`iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64`, `mingwX64`,
`js`, and `wasmJs`. Five libraries declare smaller sets.

| Library | 6.0.0-alpha01 | Targets |
| --- | --- | --- |
| [core](../../core/build.gradle.kts) | Included | Full set |
| [testing](../../testing/build.gradle.kts) | Included | Full set |
| [sqldelight](../../sqldelight/build.gradle.kts) | Included | Full set |
| [room](../../room/build.gradle.kts) | Included | `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `watchosArm64`, `tvosArm64`, `linuxX64` |
| [compose](../../compose/build.gradle.kts) | Included | Full set |
| [graphql](../../graphql/build.gradle.kts) | Included | Full set |
| [realtime](../../realtime/build.gradle.kts) | Included | Full set |
| [mutations](../../mutations/build.gradle.kts) | Included | Full set |
| [mutations-testing](../../mutations-testing/build.gradle.kts) | Included | Full set |
| [mutations-sqldelight](../../mutations-sqldelight/build.gradle.kts) | Included | Full set |
| [devtools](../../devtools/build.gradle.kts) | Deferred | Full set |
| [devtools-inspector](../../devtools-inspector/build.gradle.kts) | Deferred | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `js` (Node), `wasmJs` (browser) |
| [mutations-drain](../../mutations-drain/build.gradle.kts) | Deferred | Full set |
| [mutations-drain-meeseeks](../../mutations-drain-meeseeks/build.gradle.kts) | Deferred | `android`, `jvm`, `iosX64`, `iosArm64`, `iosSimulatorArm64`, `js` (Node) |
| [mutations-conflicts](../../mutations-conflicts/build.gradle.kts) | Included | Full set |
| [paging-androidx](../../paging-androidx/build.gradle.kts) | Included | Full set except `iosX64` |
| [file](../../file/build.gradle.kts) | Included | Full set |
| [ktor](../../ktor/build.gradle.kts) | Included | Full set |
| [opentelemetry](../../opentelemetry/build.gradle.kts) | Included | `android`, `jvm` |

The [BOM](../../bom/build.gradle.kts) constrains the 15 included libraries and has no target of its
own. The four deferred libraries are not on Maven Central.

## Limitations

- `watchosArm64` and `tvosArm64` are device targets. No watchOS or tvOS simulator target is
  declared.
- `room` has no `iosX64`, `mingwX64`, `js`, or `wasmJs` target.
- `sqldelight` and `mutations-sqldelight` require a synchronous SQLDelight driver. On `js` and
  `wasmJs`, they compile but do not run. See the [SQLDelight adapter](../../sqldelight/README.md).
- On `wasmJs`, `devtools-inspector` supports only the browser.

## Toolchain

The libraries are built with Kotlin 2.3.20. The Android artifacts use `minSdk = 24` and Java 11
bytecode. `mutations-drain-meeseeks` requires a Java 17 toolchain on the JVM because of its
Meeseeks dependency.

## Swift

6.0.0-alpha01 does not include the [Swift facade](../../store6-swift/README.md). Its local
XCFramework declares `iosArm64`, `iosSimulatorArm64`, `iosX64`, and `macosArm64`. The
[Swift package](../../store6-swift/Package.swift) supports iOS 15 and macOS 12 or later. It declares no watchOS
or tvOS product.

Some raw Kotlin maintenance failures, acknowledgement/status failures, and failures on a closed
Store lack declared Swift error conversion and can terminate the process. Swift `async throws`
alone does not make them catchable. See the facade's
[boundaries](../../store6-swift/README.md#boundaries).
