// swift-tools-version:5.9
import PackageDescription

// Everything in 360 Call that needs no Apple framework beyond Foundation: how it talks to the
// server, the view maths, the chat's bookkeeping. Kept apart so that it can be tested by itself,
// with "swift test" on a Mac or on Linux.
let package = Package(
    name: "CallCore",
    platforms: [.iOS(.v17), .macOS(.v13)],
    products: [.library(name: "CallCore", targets: ["CallCore"])],
    targets: [
        .target(name: "CallCore"),
        .testTarget(name: "CallCoreTests", dependencies: ["CallCore"]),
    ]
)
