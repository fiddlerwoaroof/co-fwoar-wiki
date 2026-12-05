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

/// A reader of the wiki `text` names, its secret read from the Keychain off the main
/// thread (`WikiReader.opening`: a rebuilt app may be asked whether to allow it).
@MainActor
func makeReader(_ text: String) async -> WikiReader? {
    guard let address = WikiAddress(text) else { return nil }
    // WIKI_TOKEN is for the wiki the app was started with, and no other (a server
    // chosen in Settings has the Keychain's token for it)
    let token = text == startedWith ? ProcessInfo.processInfo.environment["WIKI_TOKEN"] : nil
    return await WikiReader.opening(address, token: token)
}

/// The window: the wiki chosen, reconnected when Settings chooses another. A window
/// opened on an object (Open in New Window) starts at its address; every window opens
/// again where it was (`WikiBrowser` keeps it with the window).
struct WikiWindow: View {
    /// Where the window opens, if it was opened on something.
    var start: String?
    @Environment(\.openWindow) private var openWindow
    @AppStorage("server") private var server = ""
    /// Raised by Settings when what the wiki is opened with changes but not which
    /// wiki (a token saved for it): the window connects again.
    @AppStorage("serverRevision") private var revision = 0
    @State private var reader: WikiReader?
    @State private var opened: String?

    var chosen: String { startedWith ?? (server.isEmpty ? defaultServer : server) }
    var connection: String { "\(chosen)#\(revision)" }

    var body: some View {
        Group {
            if let reader {
                WikiBrowser(reader: reader, start: start).id(opened)
            } else if opened != connection {
                // the Keychain asked for the wiki's secret: it may be waiting on the
                // system's prompt to allow it
                ProgressView("Connecting…")
            } else {
                ContentUnavailableView {
                    Label("No wiki", systemImage: "books.vertical")
                } description: {
                    Text(
                        "“\(chosen)” is neither an address nor an Iroh server, the Keychain was not allowed to "
                            + "give its secret, or the core could not be started."
                    )
                } actions: {
                    SettingsLink { Text("Settings…") }
                }
            }
        }
        .frame(minWidth: 640, minHeight: 480)
        .task(id: connection) {
            guard opened != connection else { return }
            reader = nil
            let made = await makeReader(chosen)
            reader = made
            // an object opened in a new window: a window of this group, at its address
            reader?.session.openWindow = { [openWindow] address in openWindow(value: address) }
            opened = connection
        }
    }
}

struct WikiApp: App {
    var body: some Scene {
        WindowGroup("Wiki", for: String.self) { $start in
            WikiWindow(start: start)
        }
        .commands { WikiCommands() }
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
