// swift-tools-version:5.9
import PackageDescription

// Isolated compiler-wall verification client for host facade access (`DC-OWN-3663`).
// Exposes only the `GooseCore` facade product via the parent directory's `Packages` local identity.
let package = Package(
    name: "HostProbe",
    platforms: [.macOS(.v13), .iOS(.v17)],
    products: [
        .library(name: "HostProbe", targets: ["HostProbe"]),
    ],
    dependencies: [
        .package(path: ".."),
    ],
    targets: [
        .target(
            name: "HostProbe",
            dependencies: [
                .product(name: "GooseCore", package: "Packages"),
            ],
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
    ]
)
