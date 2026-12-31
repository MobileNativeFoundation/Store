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
        .binaryTarget(
            name: "Store6Kotlin",
            url: "https://github.com/MobileNativeFoundation/Store/releases/download/v6.0.0-alpha04/Store6Kotlin.xcframework.zip",
            checksum: "c944390d5b22a106f85b75390c324681a720fb2ed1b19861a308a6277cefcb3b"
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
