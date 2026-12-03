#if os(macOS)
import SwiftUI
import AppKit
import WikiKit

// The wiki's Mac app. Which wiki is its Settings' (⌘,: an address, an Iroh server's
// ticket or endpoint id, kept in the user defaults as `server`; a server's token in the
// Keychain), unless WIKI_SERVER or the first argument names one (default
// http://127.0.0.1:8788). WIKI_TOKEN, if the server grants an anonymous reader less than
// the whole graph and the Keychain has none for it. Over Iroh the device is paired first
// (in Settings, or here):
//   wiki-app --id            this device's endpoint id, for `wiki device add`
//   wiki-app --pair 'CODE'   pair with the code `wiki pair` shows (its text)
let arguments = Array(CommandLine.arguments.dropFirst())

/// The wiki named where the app was started (WIKI_SERVER, or an argument that is not
/// an option) -> nil when it was not, and Settings decides.
let startedWith: String? =
    ProcessInfo.processInfo.environment["WIKI_SERVER"]
    ?? arguments.first { !$0.hasPrefix("-") }

let defaultServer = "http://127.0.0.1:8788"

@MainActor
func makeReader(_ text: String) -> WikiReader? {
    switch WikiAddress(text) {
    case .http(let base): return WikiReader.connect(to: base, token: ProcessInfo.processInfo.environment["WIKI_TOKEN"])
    case let address?: return WikiReader.connect(address)
    case nil: return nil
    }
}

/// The window: the wiki chosen, reconnected when Settings chooses another.
struct WikiWindow: View {
    @AppStorage("server") private var server = ""
    @State private var reader: WikiReader?
    @State private var opened: String?

    var chosen: String { startedWith ?? (server.isEmpty ? defaultServer : server) }

    var body: some View {
        Group {
            if let reader {
                WikiBrowser(reader: reader).id(opened)
            } else if opened != nil {
                ContentUnavailableView {
                    Label("No wiki", systemImage: "books.vertical")
                } description: {
                    Text("“\(chosen)” is neither an address nor an Iroh server, or the core could not be started.")
                } actions: {
                    SettingsLink { Text("Settings…") }
                }
            }
        }
        .frame(minWidth: 640, minHeight: 480)
        .task(id: chosen) {
            guard opened != chosen else { return }
            reader = makeReader(chosen)
            opened = chosen
        }
    }
}

struct WikiApp: App {
    var body: some Scene {
        WindowGroup("Wiki") {
            WikiWindow()
        }
        Settings {
            WikiSettings(startedWith: startedWith, defaultServer: defaultServer)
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
