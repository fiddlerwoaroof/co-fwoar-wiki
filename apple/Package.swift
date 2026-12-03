// swift-tools-version: 5.10
// The wiki's app: MoldableKit (libs/moldable-native) with what the wiki adds — its
// Markdown's own nodes drawn natively (a wiki link, a note's mark), its pages shown as
// the `page` UI, and its shell's route table followed for every link (README.md).
//
//   WikiKit    what the wiki adds, for macOS and iOS
//   wiki-app   the Mac app: WIKI_SERVER (default http://127.0.0.1:8788, or a server's Iroh
//              ticket or id), WIKI_TOKEN; `wiki-app --id` shows this device's endpoint id
//   Apps/Wiki.swiftpm   the iOS app (an app package, which Xcode builds)
//
// Built with Xcode's toolchain: ./swift.sh build | test | run wiki-app
//
// It names MoldableKit by path, beside it in this repository. (Split out, a package
// must name another by a repository whose root holds its Package.swift: to settle when
// the libraries are split.)
import PackageDescription

let package = Package(
    name: "WikiKit",
    platforms: [.macOS("14.5"), .iOS("17.5")],
    products: [
        .library(name: "WikiKit", targets: ["WikiKit"]),
        .executable(name: "wiki-app", targets: ["WikiApp"]),
    ],
    dependencies: [.package(name: "MoldableKit", path: "../../moldable-native/swift"),
                   // the server reached over Iroh (brings IrohLib)
                   .package(name: "MoldableIroh", path: "../../moldable-native/swift-iroh")],
    targets: [
        .target(name: "WikiKit", dependencies: [.product(name: "MoldableCore", package: "MoldableKit"),
                                                .product(name: "MoldableSwiftUI", package: "MoldableKit"),
                                                .product(name: "MoldableIroh", package: "MoldableIroh")]),
        .executableTarget(name: "WikiApp", dependencies: ["WikiKit"]),
        .testTarget(name: "WikiKitTests", dependencies: ["WikiKit"], resources: [.copy("Fixtures")]),
    ]
)
