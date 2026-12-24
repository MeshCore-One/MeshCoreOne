// swift-tools-version: 6.0
import PackageDescription

let package = Package(
  name: "MC1FFIContractTests",
  platforms: [
    .macOS(.v15),
    .iOS(.v18),
  ],
  targets: [
    .binaryTarget(
      name: "MC1FFI",
      path: "../../../../target/ios/MC1FFI.xcframework"
    ),
    .target(
      name: "MC1FFIBindings",
      dependencies: ["MC1FFI"],
      path: "GeneratedSources",
      swiftSettings: [
        .swiftLanguageMode(.v6),
      ]
    ),
    .testTarget(
      name: "MC1FFIContractTests",
      dependencies: ["MC1FFIBindings"],
      swiftSettings: [
        .swiftLanguageMode(.v6),
      ]
    ),
  ]
)
