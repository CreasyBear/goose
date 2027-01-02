// swift-tools-version:5.9
import PackageDescription

// Isolated compiler-wall verification client for renderer isolation (`DC-OWN-3648..3662`, `DC-OWN-3670`).
// Resolves `GoosePresentation` alone with zero core, store, GRDB, or friend search paths.
let package = Package(
    name: "ScreenProbe",
    platforms: [.macOS(.v13), .iOS(.v17)],
    products: [
        .library(name: "ScreenProbe", targets: ["ScreenProbe"]),
    ],
    dependencies: [
        .package(path: "../GoosePresentation"),
    ],
    targets: [
        .target(
            name: "ScreenProbe",
            dependencies: [
                .product(name: "GooseScreenInterfaces", package: "GoosePresentation"),
            ],
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
    ]
)
