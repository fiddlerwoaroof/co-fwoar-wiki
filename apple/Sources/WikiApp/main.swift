#if os(macOS)
import SwiftUI
import AppKit
import WikiKit

// The wiki's Mac app: WIKI_SERVER (default http://127.0.0.1:8788), and WIKI_TOKEN if
// the server grants an anonymous reader less than the whole graph (or the Keychain's
// token for that server).
@MainActor
func makeReader() -> WikiReader? {
    let env = ProcessInfo.processInfo.environment
    guard let base = URL(string: env["WIKI_SERVER"] ?? CommandLine.arguments.dropFirst().first ?? "http://127.0.0.1:8788")
    else { return nil }
    return WikiReader.connect(to: base, token: env["WIKI_TOKEN"])
}

struct WikiApp: App {
    @State private var reader = makeReader()
    var body: some Scene {
        WindowGroup("Wiki") {
            if let reader {
                WikiBrowser(reader: reader).frame(minWidth: 640, minHeight: 480)
            } else {
                Text("The core could not be started.").padding()
            }
        }
    }
}

NSApplication.shared.setActivationPolicy(.regular)
WikiApp.main()
#else
print("wiki-app runs on macOS; the iOS app is Apps/Wiki.swiftpm")
#endif
