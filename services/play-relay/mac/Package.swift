// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "Magikita",
    platforms: [.macOS(.v14)],
    targets: [
        .executableTarget(name: "Magikita"),
        .testTarget(name: "MagikitaTests", dependencies: ["Magikita"]),
    ]
)
