import SwiftUI
import VisionKit
import WikiKit

/// The wiki's iOS app: a wiki — an address over HTTP(S), with its token (kept in the
/// Keychain, never in defaults), or a server over Iroh, paired by scanning the code
/// `wiki pair` shows — then its pages.
@main
struct WikiApp: App {
    @AppStorage("server") private var server = ""

    var body: some Scene {
        WindowGroup {
            if let address = WikiAddress(server), let reader = Readers.shared.reader(for: address) {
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
    private var made: [WikiAddress: WikiReader] = [:]

    func reader(for address: WikiAddress) -> WikiReader? {
        if let r = made[address] { return r }
        let r = WikiReader.connect(address)
        made[address] = r
        return r
    }
}

struct ServerForm: View {
    @Binding var server: String
    @State private var typed = "http://"
    @State private var token = ""
    @State private var scanning = false
    @State private var pasted = ""
    @State private var pairing = false
    @State private var problem: String?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Button("Scan the code from `wiki pair`") { scanning = true }
                        .disabled(!DataScannerViewController.isSupported)
                    TextField("or paste the code", text: $pasted, axis: .vertical)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .lineLimit(1...3)
                    Button("Pair") { pair(pasted) }.disabled(pasted.isEmpty || pairing)
                    if pairing { ProgressView() }
                    if let problem { Text(problem).foregroundStyle(.red).font(.footnote) }
                } header: {
                    Text("Over Iroh")
                } footer: {
                    Text(
                        "Reaches the wiki's server wherever it is. The code pairs this device once; after that the server "
                            + "knows it by its key, kept in this device's Keychain, and no token is kept here."
                    )
                }
                Section {
                    if let id = WikiReader.deviceID() {
                        Text(id).font(.caption.monospaced()).textSelection(.enabled)
                    }
                } header: {
                    Text("This device")
                } footer: {
                    Text("Without a code: the wiki's operator runs `wiki device add` with this id; then open the server by its id below.")
                }
                Section {
                    TextField("http://host:8788, or a server's Iroh id", text: $typed)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    SecureField("token (over HTTP, if the wiki asks for one)", text: $token)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("Open") { open() }.disabled(WikiAddress(typed) == nil)
                } header: {
                    Text("Open a wiki")
                } footer: {
                    Text("A token is kept in this device's Keychain.")
                }
            }
            .navigationTitle("Wiki")
            .sheet(isPresented: $scanning) {
                CodeScanner { text in
                    scanning = false
                    pair(text)
                }
                .ignoresSafeArea()
            }
        }
    }

    private func open() {
        guard let address = WikiAddress(typed) else { return }
        if case .http(let base) = address, !token.isEmpty { TokenStore.save(token, for: base) }
        server = address.text
    }

    private func pair(_ text: String) {
        problem = nil
        guard let code = try? PairingCode(text) else {
            problem = "That is not a code from `wiki pair`."
            return
        }
        pairing = true
        Task {
            defer { pairing = false }
            do {
                _ = try await WikiReader.pair(code, name: UIDevice.current.name)
                server = code.server.text
            } catch {
                problem = "The server did not pair this device: \(error)"
            }
        }
    }
}

/// The camera, reading a QR code: the first one recognized is the answer.
struct CodeScanner: UIViewControllerRepresentable {
    var found: (String) -> Void

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(
            recognizedDataTypes: [.barcode(symbologies: [.qr])],
            qualityLevel: .balanced, isHighlightingEnabled: true)
        scanner.delegate = context.coordinator
        try? scanner.startScanning()
        return scanner
    }

    func updateUIViewController(_ controller: DataScannerViewController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(found: found) }

    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let found: (String) -> Void
        private var done = false
        init(found: @escaping (String) -> Void) { self.found = found }

        func dataScanner(
            _ scanner: DataScannerViewController, didAdd items: [RecognizedItem],
            allItems: [RecognizedItem]
        ) {
            for case .barcode(let code) in items {
                if let text = code.payloadStringValue, !done {
                    done = true
                    scanner.stopScanning()
                    found(text)
                }
            }
        }
    }
}
