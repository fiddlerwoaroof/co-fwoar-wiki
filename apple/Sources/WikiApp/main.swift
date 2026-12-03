#if os(macOS)
import SwiftUI
import AppKit
import WikiKit

// The wiki's Mac app. WIKI_SERVER (or the first argument) is the wiki: an address
// (default http://127.0.0.1:8788), with WIKI_TOKEN if the server grants an anonymous
// reader less than the whole graph (or the Keychain's token for that server); or a
// server over Iroh, by its ticket or endpoint id. Over Iroh the device is paired first:
//   wiki-app --id            this device's endpoint id, for `wiki device add`
//   wiki-app --pair 'CODE'   pair with the code `wiki pair` shows (its text)
let arguments = Array(CommandLine.arguments.dropFirst())

@MainActor
func makeReader() -> WikiReader? {
    let env = ProcessInfo.processInfo.environment
    let text = env["WIKI_SERVER"] ?? arguments.first ?? "http://127.0.0.1:8788"
    switch WikiAddress(text) {
    case .http(let base): return WikiReader.connect(to: base, token: env["WIKI_TOKEN"])
    case let address?: return WikiReader.connect(address)
    case nil: return nil
    }
}

struct WikiApp: App {
    @State private var reader = makeReader()
    var body: some Scene {
        WindowGroup("Wiki") {
            if let reader {
                WikiBrowser(reader: reader).frame(minWidth: 640, minHeight: 480)
            } else {
                Text("No wiki: WIKI_SERVER is neither an address nor an Iroh server, or the core could not be started.").padding()
            }
        }
    }
}

switch arguments.first {
case "--id":
    print(WikiReader.deviceID() ?? "this device has no key: the Keychain refused one")
case "--pair":
    guard arguments.count > 1, let code = try? PairingCode(arguments[1]) else {
        print("usage: wiki-app --pair 'CODE' (the text of the code `wiki pair` shows)")
        exit(2)
    }
    let done = DispatchSemaphore(value: 0)
    Task {
        do {
            let recorded = try await WikiReader.pair(code, name: Host.current().localizedName ?? "Mac")
            print("paired:", recorded.serialized)
            print("open it with WIKI_SERVER=\(code.server.text)")
        } catch {
            print("not paired:", error)
        }
        done.signal()
    }
    done.wait()
default:
    NSApplication.shared.setActivationPolicy(.regular)
    WikiApp.main()
}
#else
print("wiki-app runs on macOS; the iOS app is Apps/Wiki.swiftpm")
#endif
