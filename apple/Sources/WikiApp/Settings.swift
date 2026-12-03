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
    @State private var draft = ""
    @State private var token = ""
    @State private var said: String?

    var address: WikiAddress? { WikiAddress(draft.isEmpty ? defaultServer : draft) }

    var body: some View {
        Form {
            Section {
                TextField("Wiki", text: $draft, prompt: Text(defaultServer))
                    .onSubmit(use)
                if case .http? = address {
                    SecureField("Token", text: $token, prompt: Text(hasToken ? "kept in the Keychain" : "none"))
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
                    if let said { Text(said) }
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
        .onAppear { draft = server }
    }

    var hasToken: Bool {
        if case .http(let base)? = address { return TokenStore.token(for: base) != nil }
        return false
    }

    func use() {
        guard let address else {
            said = "Neither an address nor an Iroh server."
            return
        }
        if case .http(let base) = address, !token.isEmpty {
            TokenStore.save(token, for: base)
            token = ""
            // the window connects again, with it, even when the wiki is the one open
            revision += 1
        }
        server = draft.isEmpty ? "" : address.text
        said = "Reading \(draft.isEmpty ? defaultServer : address.text)."
    }
}

/// This Mac over Iroh: its endpoint id (for `wiki device add`), or pairing with the code
/// `wiki pair` shows, pasted; a pairing that succeeds makes that server the wiki read.
struct PairingSettings: View {
    @AppStorage("server") private var server = ""
    @State private var code = ""
    @State private var pairing = false
    @State private var said: String?
    @State private var id: String?

    var body: some View {
        Form {
            Section("This Mac") {
                LabeledContent("Endpoint id") {
                    HStack {
                        Text(id ?? "no key: the Keychain refused one")
                            .font(.system(.footnote, design: .monospaced)).textSelection(.enabled)
                            .lineLimit(2)
                        if let id {
                            Button("Copy") {
                                NSPasteboard.general.clearContents()
                                NSPasteboard.general.setString(id, forType: .string)
                            }
                        }
                    }
                }
            }
            Section {
                TextField("Pairing code", text: $code, prompt: Text("the text of the code `wiki pair` shows"), axis: .vertical)
                    .lineLimit(3...6)
                HStack {
                    if let said { Text(said).font(.footnote).foregroundStyle(.secondary) }
                    Spacer()
                    if pairing { ProgressView().controlSize(.small) }
                    Button("Pair", action: pair).disabled(code.isEmpty || pairing)
                }
            } header: {
                Text("Pair")
            } footer: {
                Text("The code pairs this Mac once; after that the server knows it by its key, kept in the Keychain.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
        .task { id = WikiReader.deviceID() }
    }

    func pair() {
        guard let parsed = try? PairingCode(code) else {
            said = "Not a pairing code."
            return
        }
        pairing = true
        Task {
            do {
                _ = try await WikiReader.pair(parsed, name: Host.current().localizedName ?? "Mac")
                server = parsed.server.text
                code = ""
                said = "Paired; reading it."
            } catch {
                said = "Not paired: \(error.localizedDescription)"
            }
            pairing = false
        }
    }
}
#endif
