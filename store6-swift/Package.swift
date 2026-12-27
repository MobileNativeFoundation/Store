// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "Store6",
    platforms: [
        .iOS(.v15),
        .macOS(.v12),
    ],
    products: [
        .library(name: "Store6", targets: ["Store6"]),
    ],
    targets: [
        // Built by `./gradlew :store6-swift:assembleStore6KotlinReleaseXCFramework`.
        // Switched to a url/checksum release asset when the package ships in a release.
        // SwiftPM reads a remote package's manifest only from the repository root, so keeping
        // this manifest in store6-swift/ stops a git tag from resolving as a package whose
        // binary target is an uncommitted local build output. Distribution moves it to the root.
        // Don't use the debug build: it refers to two SQLite functions that Apple's SQLite
        // doesn't have.
        .binaryTarget(
            name: "Store6Kotlin",
            path: "build/XCFrameworks/release/Store6Kotlin.xcframework"
        ),
        .target(
            name: "Store6",
            dependencies: ["Store6Kotlin"],
            path: "swift/Sources/Store6",
            linkerSettings: [.linkedLibrary("sqlite3")]
        ),
        .testTarget(
            name: "Store6Tests",
            dependencies: ["Store6"],
            path: "swift/Tests/Store6Tests"
        ),
    ]
)
