// swift-tools-version: 5.10
// The wiki's iOS app: a wiki's address and, if it needs one, a capability token (kept in
// the Keychain), or a server over Iroh, paired by scanning `wiki pair`'s code; then its
// pages, drawn natively. An app package: Xcode opens it, and
//   ../../swift.sh xcodebuild -scheme Wiki -destination 'generic/platform=iOS Simulator' build
// builds it (from this directory).
//
// The bundle identifier and team are placeholders: set your own to sign it for a device.

import AppleProductTypes
import PackageDescription

let package = Package(
    name: "Wiki",
    platforms: [.iOS("17.5")],
    products: [
        .iOSApplication(
            name: "Wiki",
            targets: ["AppModule"],
            bundleIdentifier: "com.example.Wiki",
            displayVersion: "0.1",
            bundleVersion: "1",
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
