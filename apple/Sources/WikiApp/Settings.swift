#if os(macOS)
import AppKit
import SwiftUI
import WikiKit

/// The app's Settings (⌘,): which wiki it reads, a token for a server that wants one,
/// and this Mac's pairing with a server over Iroh. Kept where the iOS app keeps them: the
/// wiki in the user defaults (`server`), a token in the Keychain (never in defaults).
struct WikiSettings: View {
    let startedWith: String?
    let defaultServer: String

    var body: some View {
        TabView {
            Tab("Wiki", systemImage: "books.vertical") {
                ServerSettings(startedWith: startedWith, defaultServer: defaultServer)
            }
            Tab("Iroh", systemImage: "point.3.connected.trianglepath.dotted") {
                PairingSettings()
            }
        }
        .frame(width: 520)
        .scenePadding()
    }
}

/// The wiki read: typed, checked, and used only when the button says so (a field bound to
/// the default would reconnect at every keystroke).
struct ServerSettings: View {
    let startedWith: String?
    let defaultServer: String
    @AppStorage("server") private var server = ""
    @AppStorage("serverRevision") private var revision = 0
    @State private var setup = ServerSetupModel()

    var address: WikiAddress? { setup.resolvedAddress(defaultServer: defaultServer) }

    var body: some View {
        Form {
            Section {
                TextField("Wiki", text: $setup.draft, prompt: Text(defaultServer))
                    .onSubmit(use)
                if case .http? = address {
                    SecureField(
                        "Token",
                        text: $setup.token,
                        prompt: Text(setup.hasSavedToken(defaultServer: defaultServer) ? "kept in the Keychain" : "none")
                    )
                }
            } footer: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(
                        "An address (http or https), or a server over Iroh: its ticket or endpoint id. "
                            + "A token only if the server grants an anonymous reader less than it needs."
                    )
                    if let startedWith {
                        Text("This time the app was started with “\(startedWith)”, which comes first.")
                            .foregroundStyle(.orange)
                    }
                    if let problem = setup.problem { Text(problem).foregroundStyle(.red) }
                    if let status = setup.status { Text(status) }
                }
                .font(.footnote).foregroundStyle(.secondary)
            }
            HStack {
                Spacer()
                Button("Use", action: use)
                    .keyboardShortcut(.defaultAction)
                    .disabled(address == nil)
            }
        }
        .onAppear { setup.draft = server }
    }

    func use() {
        if let applied = setup.openServer(defaultServer: defaultServer) {
            applied.commit(server: &server, revision: &revision)
        }
    }
}

/// This Mac over Iroh: its endpoint id (for `wiki device add`), or pairing with the code
/// `wiki pair` shows, pasted; a pairing that succeeds makes that server the wiki read and
/// bumps `serverRevision` so existing windows reconnect even when re-pairing the same server.
struct PairingSettings: View {
    @AppStorage("server") private var server = ""
    @AppStorage("serverRevision") private var revision = 0
    @State private var setup = ServerSetupModel()

    var body: some View {
        Form {
            Section("This Mac") {
                LabeledContent("Endpoint id") {
                    HStack {
                        Text(setup.deviceID ?? "no key: the Keychain refused one")
                            .font(.system(.footnote, design: .monospaced)).textSelection(.enabled)
                            .lineLimit(2)
                        if let id = setup.deviceID {
                            Button("Copy") {
                                NSPasteboard.general.clearContents()
                                NSPasteboard.general.setString(id, forType: .string)
                            }
                        }
                    }
                }
            }
            Section {
                TextField(
                    "Pairing code",
                    text: $setup.pairingCode,
                    prompt: Text("the text of the code `wiki pair` shows"),
                    axis: .vertical
                )
                .lineLimit(3...6)
                HStack {
                    if let problem = setup.problem {
                        Text(problem).font(.footnote).foregroundStyle(.red)
                    } else if let status = setup.status {
                        Text(status).font(.footnote).foregroundStyle(.secondary)
                    }
                    Spacer()
                    if setup.isPairing { ProgressView().controlSize(.small) }
                    Button("Pair", action: pair).disabled(setup.pairingCode.isEmpty || setup.isPairing)
                }
            } header: {
                Text("Pair")
            } footer: {
                Text("The code pairs this Mac once; after that the server knows it by its key, kept in the Keychain.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
        .task { setup.refreshDeviceID() }
    }

    func pair() {
        Task {
            if let applied = await setup.pair(deviceName: Host.current().localizedName ?? "Mac") {
                applied.commit(server: &server, revision: &revision)
            }
        }
    }
}
#endif
