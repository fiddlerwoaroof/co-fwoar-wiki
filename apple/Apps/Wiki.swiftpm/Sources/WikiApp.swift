import SwiftUI
import WikiKit

/// The wiki's iOS app: a wiki's address (kept) and its token (kept in the Keychain,
/// never in defaults), then its pages.
@main
struct WikiApp: App {
    @AppStorage("server") private var server = ""

    var body: some Scene {
        WindowGroup {
            if let base = URL(string: server), base.host != nil, let reader = Readers.shared.reader(for: base) {
                WikiBrowser(reader: reader)
                    .safeAreaInset(edge: .bottom) {
                        Button("Change wiki") { server = "" }.font(.footnote).padding(.bottom, 4)
                    }
            } else {
                ServerForm(server: $server)
            }
        }
    }
}

/// One reader per wiki, made once.
@MainActor
final class Readers {
    static let shared = Readers()
    private var made: [URL: WikiReader] = [:]

    func reader(for base: URL) -> WikiReader? {
        if let r = made[base] { return r }
        let r = WikiReader.connect(to: base)
        made[base] = r
        return r
    }
}

struct ServerForm: View {
    @Binding var server: String
    @State private var typed = "http://"
    @State private var token = ""

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("http://host:8788", text: $typed)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    SecureField("token (if the wiki asks for one)", text: $token)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                } footer: {
                    Text("A wiki's server. The token is kept in this device's Keychain.")
                }
                Button("Open") { open() }.disabled(URL(string: typed)?.host == nil)
            }
            .navigationTitle("Wiki")
        }
    }

    private func open() {
        guard let base = URL(string: typed) else { return }
        if !token.isEmpty { TokenStore.save(token, for: base) }
        server = typed
    }
}
