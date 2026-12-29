// swift-tools-version: 6.0
import PackageDescription

let package = Package(
  name: "MC1Services",
  defaultLocalization: "en",
  platforms: [.iOS(.v18), .macOS(.v15)],
  products: [
    .library(name: "MC1Services", targets: ["MC1Services"]),
    .library(name: "MC1LegacyMigration", targets: ["MC1LegacyMigration"]),
    .library(name: "MC1TestSupport", targets: ["MC1TestSupport"])
  ],
  targets: [
    .binaryTarget(
      name: "MC1FFI",
      path: "../target/ios/MC1FFI.xcframework"
    ),
    .target(
      name: "MC1FFIBindings",
      dependencies: ["MC1FFI"],
      path: "Sources/MC1FFIBindings/GeneratedSources"
    ),
    .target(
      name: "MC1LegacyMigration",
      dependencies: ["MC1FFIBindings"],
      path: "Sources/MC1LegacyMigration"
    ),
    .target(
      name: "MC1Services",
      dependencies: ["MC1FFIBindings"],
      resources: [
        .process("MECP/Languages")
      ]
    ),
    .target(
      name: "MC1TestSupport",
      dependencies: [
        "MC1Services",
        "MC1FFIBindings"
      ]
    ),
    .testTarget(
      name: "MC1ServicesTests",
      dependencies: [
        "MC1Services",
        "MC1FFIBindings",
        "MC1LegacyMigration",
        "MC1TestSupport"
      ],
      resources: [
        .process("MECP")
      ]
    )
  ]
)
