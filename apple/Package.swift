// swift-tools-version: 5.10
// The wiki's app: MoldableKit (libs/moldable-native) with what the wiki adds — its
// Markdown's own nodes drawn natively (a wiki link, a note's mark), its pages shown as
// the `page` UI, and its shell's route table followed for every link (README.md).
//
//   WikiKit    what the wiki adds, for macOS and iOS
//   wiki-app   the Mac app: WIKI_SERVER (default http://127.0.0.1:8788), WIKI_TOKEN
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
    platforms: [.macOS(.v14), .iOS(.v17)],
    products: [
        .library(name: "WikiKit", targets: ["WikiKit"]),
        .executable(name: "wiki-app", targets: ["WikiApp"]),
    ],
    dependencies: [.package(name: "MoldableKit", path: "../../moldable-native/swift")],
    targets: [
        .target(name: "WikiKit", dependencies: [.product(name: "MoldableCore", package: "MoldableKit"),
                                                .product(name: "MoldableSwiftUI", package: "MoldableKit")]),
        .executableTarget(name: "WikiApp", dependencies: ["WikiKit"]),
        .testTarget(name: "WikiKitTests", dependencies: ["WikiKit"], resources: [.copy("Fixtures")]),
    ]
)
