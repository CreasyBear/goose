// swift-tools-version:5.9
import PackageDescription

// Unified mobile Swift core graph (GooseCore) shared by iOS and Android (via NoopCore JNI).
// `NoopLocalAccess` remains a separate macOS-only package with its own lockfile.
// `NOOP_BENCH=1` compiles the `goose.benchSnapshot` latency operation into `NoopCore` and the `bench`
// subcommand into `NoopCoreCheck`; production builds leave it unset so `libgoose_core.so` carries no bench code.
let benchBuild: [SwiftSetting] = Context.environment["NOOP_BENCH"] == "1" ? [.define("NOOP_BENCH")] : []

let package = Package(
    name: "GooseCore",
    platforms: [.macOS(.v13), .iOS(.v17)],
    products: [
        .library(name: "GooseCore", targets: ["GooseCore"]),
        .library(name: "GooseFixtureSupport", targets: ["GooseFixtureSupport"]),
        .library(name: "NoopCore", type: .dynamic, targets: ["NoopCore"]),
        // Compatibility products retained only while active host/widget callers complete wave transfers.
        .library(name: "WhoopProtocol", targets: ["WhoopProtocol"]),
        .library(name: "WhoopStore", targets: ["WhoopStore"]),
        .library(name: "StrandAnalytics", targets: ["StrandAnalytics"]),
        .library(name: "StrandImport", targets: ["StrandImport"]),
        .library(name: "StrandCore", targets: ["StrandCore"]),
        .library(name: "GooseBiohack", targets: ["GooseBiohack"]),
        .library(name: "GooseBiohackParity", targets: ["GooseBiohackParity"]),
        .library(name: "GooseAppState", targets: ["GooseAppState"]),
        .executable(name: "NoopCoreCheck", targets: ["NoopCoreCheck"]),
        .executable(name: "whoop-decode", targets: ["whoop-decode"]),
        .executable(name: "whoop-optical-experiment", targets: ["whoop-optical-experiment"]),
        .executable(name: "whoop-re", targets: ["whoop-re"]),
    ],
    dependencies: [
        .package(url: "https://github.com/groue/GRDB.swift.git", exact: "6.29.3"),
        .package(url: "https://github.com/weichsel/ZIPFoundation.git", exact: "0.9.20"),
        .package(url: "https://github.com/apple/swift-crypto.git", exact: "4.5.2"),
    ],
    targets: [
        // MARK: - Protocol & Storage
        .target(
            name: "WhoopProtocol",
            path: "WhoopProtocol/Sources/WhoopProtocol",
            resources: [.process("Resources/whoop_protocol.json")],
            swiftSettings: [.unsafeFlags(["-O"]), .enableExperimentalFeature("StrictConcurrency")]
        ),
        .executableTarget(
            name: "whoop-decode",
            dependencies: ["WhoopProtocol"],
            path: "WhoopProtocol/Sources/whoop-decode"
        ),
        .executableTarget(
            name: "whoop-optical-experiment",
            dependencies: ["WhoopProtocol"],
            path: "WhoopProtocol/Sources/whoop-optical-experiment"
        ),
        .executableTarget(
            name: "whoop-re",
            dependencies: ["WhoopProtocol"],
            path: "WhoopProtocol/Sources/whoop-re"
        ),
        .testTarget(
            name: "WhoopProtocolTests",
            dependencies: ["WhoopProtocol"],
            path: "WhoopProtocol/Tests/WhoopProtocolTests",
            resources: [.process("Resources")]
        ),
        .target(
            name: "CWhoopZlib",
            path: "WhoopStore/Sources/CWhoopZlib",
            linkerSettings: [.linkedLibrary("z")]
        ),
        .target(
            name: "WhoopStore",
            dependencies: [
                "CWhoopZlib",
                .product(name: "GRDB", package: "GRDB.swift"),
                "WhoopProtocol",
            ],
            path: "WhoopStore/Sources/WhoopStore",
            swiftSettings: [.unsafeFlags(["-O"]), .enableExperimentalFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "WhoopStoreTests",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "WhoopProtocol",
                "WhoopStore",
            ],
            path: "WhoopStore/Tests/WhoopStoreTests",
            resources: [.process("Resources")]
        ),

        // MARK: - Analytics, Import & Domain Core
        .target(
            name: "StrandAnalytics",
            dependencies: ["WhoopProtocol", "WhoopStore"],
            path: "StrandAnalytics/Sources/StrandAnalytics",
            swiftSettings: [.unsafeFlags(["-O"]), .enableExperimentalFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "StrandAnalyticsTests",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "StrandAnalytics",
                "WhoopProtocol",
                "WhoopStore",
            ],
            path: "StrandAnalytics/Tests/StrandAnalyticsTests",
            resources: [.copy("Oracles")]
        ),
        .target(
            name: "StrandImport",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "WhoopProtocol",
                "WhoopStore",
                .product(name: "ZIPFoundation", package: "ZIPFoundation"),
            ],
            path: "StrandImport/Sources/StrandImport",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "StrandImportTests",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "StrandImport",
                "WhoopStore",
                .product(name: "ZIPFoundation", package: "ZIPFoundation"),
            ],
            path: "StrandImport/Tests/StrandImportTests",
            resources: [.copy("Resources")]
        ),
        .target(
            name: "StrandCore",
            dependencies: [
                .product(name: "Crypto", package: "swift-crypto"),
                .product(name: "GRDB", package: "GRDB.swift"),
                "StrandAnalytics",
                "StrandImport",
                "WhoopProtocol",
                "WhoopStore",
                .product(name: "ZIPFoundation", package: "ZIPFoundation"),
            ],
            path: "StrandCore/Sources/StrandCore",
            resources: [
                .copy("Resources/food-usda.tsv"),
                .copy("Resources/food-usda.json"),
                .copy("Resources/food-bls.tsv"),
                .copy("Resources/food-bls.json"),
            ],
            swiftSettings: [.unsafeFlags(["-O"]), .enableExperimentalFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "StrandCoreTests",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "StrandAnalytics",
                "StrandCore",
                "WhoopProtocol",
                "WhoopStore",
                .product(name: "ZIPFoundation", package: "ZIPFoundation"),
            ],
            path: "StrandCore/Tests/StrandCoreTests",
            exclude: ["Fixtures"]
        ),

        // MARK: - Biohack & App State
        .target(
            name: "GooseBiohack",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "StrandAnalytics",
                "StrandCore",
                "WhoopStore",
                .product(name: "ZIPFoundation", package: "ZIPFoundation"),
            ],
            path: "GooseBiohack/Sources/GooseBiohack",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .target(
            name: "GooseBiohackParity",
            dependencies: ["GooseBiohack"],
            path: "GooseBiohack/Sources/GooseBiohackParity",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "GooseBiohackTests",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "GooseBiohack",
                "GooseBiohackParity",
                "StrandCore",
                "StrandAnalytics",
                "WhoopStore",
                .product(name: "ZIPFoundation", package: "ZIPFoundation"),
            ],
            path: "GooseBiohack/Tests/GooseBiohackTests",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .target(
            name: "GooseAppState",
            dependencies: [
                "GooseBiohack",
                "StrandAnalytics",
                "StrandCore",
                "WhoopProtocol",
                "WhoopStore",
            ],
            path: "GooseAppState/Sources/GooseAppState",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "GooseAppStateTests",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "GooseAppState",
                "GooseBiohack",
                "StrandAnalytics",
                "StrandCore",
                "WhoopStore",
            ],
            path: "GooseAppState/Tests/GooseAppStateTests",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),

        // MARK: - Public Typed Facade & Test Fixtures
        .target(
            name: "GooseCore",
            dependencies: [
                "GooseAppState",
                "GooseBiohack",
                "StrandAnalytics",
                "StrandCore",
                "WhoopStore",
            ],
            path: "Sources/GooseCore",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .target(
            name: "GooseFixtureSupport",
            dependencies: [
                "GooseCore",
                "StrandCore",
                "WhoopStore",
            ],
            path: "Sources/GooseFixtureSupport",
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),

        // MARK: - Android JNI Bridge & Parity Harness
        .target(
            name: "CJNI",
            path: "NoopCoreJNI/Sources/CJNI",
            linkerSettings: [.linkedLibrary("android", .when(platforms: [.android]))]
        ),
        .target(
            name: "NoopCore",
            dependencies: [
                .target(name: "CJNI", condition: .when(platforms: [.android])),
                .product(name: "GRDB", package: "GRDB.swift"),
                "GooseAppState",
                "GooseBiohack",
                "GooseCore",
                "StrandAnalytics",
                "StrandCore",
                "StrandImport",
                "WhoopProtocol",
                "WhoopStore",
            ],
            path: "NoopCoreJNI/Sources/NoopCore",
            swiftSettings: [.define("NOOP_CORE"), .enableExperimentalFeature("StrictConcurrency")] + benchBuild
        ),
        .executableTarget(
            name: "NoopCoreCheck",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "GooseAppState",
                "GooseBiohack",
                "GooseBiohackParity",
                "NoopCore",
                "StrandAnalytics",
                "StrandCore",
                "StrandImport",
                "WhoopProtocol",
                "WhoopStore",
            ],
            path: "NoopCoreJNI/Sources/NoopCoreCheck",
            swiftSettings: benchBuild
        ),
        .testTarget(
            name: "NoopCoreTests",
            dependencies: [
                .product(name: "GRDB", package: "GRDB.swift"),
                "GooseAppState",
                "GooseBiohack",
                "NoopCore",
                "StrandAnalytics",
                "StrandCore",
                "WhoopProtocol",
                "WhoopStore",
            ],
            path: "NoopCoreJNI/Tests/NoopCoreTests",
            resources: [.copy("Fixtures")],
            swiftSettings: [.define("NOOP_CORE_TESTS")]
        ),
    ]
)
