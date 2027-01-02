// swift-tools-version:5.9
import PackageDescription

// Independent presentation package with a distinct SwiftPM identity.
// Exports only value-only screen contracts, design system components, and screen renderers.
// Zero core, store, GRDB, or transport dependencies.
let package = Package(
    name: "GoosePresentation",
    platforms: [.macOS(.v13), .iOS(.v17)],
    products: [
        .library(name: "GooseScreenInterfaces", targets: ["GooseScreenInterfaces"]),
        .library(name: "GooseDesignSystem", targets: ["GooseDesignSystem"]),
        .library(name: "GooseScreens", targets: ["GooseScreens"]),
    ],
    dependencies: [],
    targets: [
        .target(
            name: "GooseScreenInterfaces",
            dependencies: [],
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .target(
            name: "GooseDesignSystem",
            dependencies: ["GooseScreenInterfaces"],
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .target(
            name: "GooseScreens",
            dependencies: [
                "GooseDesignSystem",
                "GooseScreenInterfaces",
            ],
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
    ]
)
