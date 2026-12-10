// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "BitwigGroovePool",
    platforms: [.macOS(.v14)],
    products: [.executable(name: "GroovePool", targets: ["GroovePool"])],
    targets: [
        .target(name: "GrooveCore"),
        .executableTarget(name: "GroovePool", dependencies: ["GrooveCore"]),
        .testTarget(name: "GrooveCoreTests", dependencies: ["GrooveCore"])
    ]
)
