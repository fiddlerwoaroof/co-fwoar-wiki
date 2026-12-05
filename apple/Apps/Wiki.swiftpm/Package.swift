// swift-tools-version: 5.10
// The wiki's iOS app: a wiki's address and, if it needs one, a capability token (kept in
// the Keychain), or a server over Iroh, paired by scanning `wiki pair`'s code; then its
// pages, drawn natively. An app package: Xcode opens it, and
//   ../../swift.sh xcodebuild -scheme MoldableWiki -destination 'generic/platform=iOS Simulator' build
// builds it (from this directory).
//
// The team is given when it is built for a device, not here (Xcode, setting it in Signing
// & Capabilities, writes this file again and drops AppModule's dependency on WikiKit):
//   ../../swift.sh xcodebuild -scheme Wiki -destination 'generic/platform=iOS' \
//     -allowProvisioningUpdates DEVELOPMENT_TEAM=<team> archive -archivePath ../../.build/MoldableWiki.xcarchive

import AppleProductTypes
import PackageDescription

let package = Package(
    name: "MoldableWiki",
    platforms: [.iOS("26.0")],
    products: [
        .iOSApplication(
            name: "MoldableWiki",
            targets: ["AppModule"],
            bundleIdentifier: "co.fwoar.moldable.MoldableWiki",
            displayVersion: "0.1",
            bundleVersion: "1",
            // Sources/Assets.xcassets, rendered from the favicon by scripts/build-icons.sh
            appIcon: .asset("AppIcon"),
            accentColor: .presetColor(.teal),
            supportedDeviceFamilies: [.phone, .pad],
            supportedInterfaceOrientations: [
                .portrait, .landscapeRight, .landscapeLeft, .portraitUpsideDown(.when(deviceFamilies: [.pad])),
            ],
            appCategory: .productivity,
            additionalInfoPlistContentFilePath: "Info.plist"
        )
    ],
    dependencies: [.package(name: "WikiKit", path: "../..")],
    targets: [
        .executableTarget(
            name: "AppModule",
            dependencies: [.product(name: "WikiKit", package: "WikiKit")],
            path: "Sources")
    ]
)
