import AVFoundation
import MoldableCore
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
        // a window opened on an object (Open in New Window, on an iPad) starts at its
        // address; every window opens again where it was
        WindowGroup(for: String.self) { $start in
            if let address = WikiAddress(server) {
                WikiScene(address: address, start: start) { server = "" }
            } else {
                ServerForm(server: $server)
            }
        }
        // the command table's menus: on an iPad, its keys too (held ⌘ lists them)
        .commands { WikiCommands() }
    }
}

/// One window's wiki: the first window reads with the wiki's reader; a window opened on
/// an object has a session of its own over the same connection, so what each shows and
/// its way back are its own. Where there are several windows (an iPad), an object
/// opened in a new window gets one.
struct WikiScene: View {
    let address: WikiAddress
    let start: String?
    let changeWiki: () -> Void
    /// This window's reader, made once for the window.
    @State private var box = ReaderBox()
    @Environment(\.openWindow) private var openWindow
    @Environment(\.supportsMultipleWindows) private var multiple

    var body: some View {
        let reader = box.reader(for: address, start: start)
        Group {
            if let reader {
                WikiBrowser(reader: reader, start: start, changeWiki: changeWiki)
            } else {
                ContentUnavailableView(
                    "No wiki", systemImage: "books.vertical", description: Text("The wiki could not be opened."))
            }
        }
        .onChange(of: multiple, initial: true) { _, many in wire(reader, many) }
    }

    /// Where several windows can be open, an object opened in a new window gets one.
    private func wire(_ reader: WikiReader?, _ many: Bool) {
        guard let session = reader?.session else { return }
        if many {
            let open = openWindow
            session.openWindow = { address in open(value: address) }
        } else {
            session.openWindow = nil
        }
    }
}

/// A window's reader, made the first time it is asked for: the wiki's own for the first
/// window, another over its connection for a window opened on an object.
@MainActor
final class ReaderBox {
    private var made: WikiReader?

    func reader(for address: WikiAddress, start: String?) -> WikiReader? {
        if let made { return made }
        guard let shared = Readers.shared.reader(for: address) else { return nil }
        made = start == nil ? shared : (shared.another() ?? shared)
        return made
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

    /// Connect afresh next time: what the wiki is opened with changed (a token saved, the
    /// device paired again), not which wiki.
    func forget(_ address: WikiAddress) { made[address] = nil }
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
                    if DataScannerViewController.isSupported {
                        Text(
                            "Reaches the wiki's server wherever it is. The code pairs this device once; after that the server "
                                + "knows it by its key, kept in this device's Keychain, and no token is kept here."
                        )
                    } else {
                        Text("This device has no camera that can read a code: paste the code instead.")
                    }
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
                ScannerSheet { text in
                    scanning = false
                    pair(text)
                }
            }
        }
    }

    private func open() {
        guard let address = WikiAddress(typed) else { return }
        if case .http(let base) = address, !token.isEmpty {
            TokenStore.save(token, for: base)
            Readers.shared.forget(address)
        }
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
                Readers.shared.forget(.iroh(code.server))
                server = code.server.text
            } catch {
                problem = "The server didn't pair this device. \(plainly(error))"
            }
        }
    }
}

/// The scanner, in a sheet with a way out: the camera asked for here, where what it is for
/// is plain; where it is refused, what to do about it.
struct ScannerSheet: View {
    var found: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var access = AVCaptureDevice.authorizationStatus(for: .video)
    @State private var failure: String?

    var body: some View {
        NavigationStack {
            Group {
                switch access {
                case .authorized:
                    if let failure {
                        ContentUnavailableView(
                            "The camera could not start", systemImage: "camera.badge.exclamationmark",
                            description: Text(failure))
                    } else {
                        CodeScanner(found: found) { failure = $0 }
                            .ignoresSafeArea(edges: .bottom)
                            .overlay(alignment: .bottom) {
                                Text("Point the camera at the code `wiki pair` shows.")
                                    .font(.callout)
                                    .padding(.horizontal, 16).padding(.vertical, 10)
                                    .background(.regularMaterial, in: Capsule())
                                    .padding(.bottom, 24)
                            }
                    }
                case .notDetermined:
                    ProgressView()
                default:
                    ContentUnavailableView {
                        Label("Camera access is off", systemImage: "camera")
                    } description: {
                        Text("Allow the camera in Settings to scan the code, or paste the code instead.")
                    } actions: {
                        Button("Open Settings") {
                            if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                        }
                        .buttonStyle(.borderedProminent)
                    }
                }
            }
            .navigationTitle("Scan the Code")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
        }
        .task {
            if access == .notDetermined {
                _ = await AVCaptureDevice.requestAccess(for: .video)
                access = AVCaptureDevice.authorizationStatus(for: .video)
            }
        }
    }
}

/// The camera, reading a QR code: the first one recognized is the answer.
struct CodeScanner: UIViewControllerRepresentable {
    var found: (String) -> Void
    /// Told why the camera could not start.
    var failed: (String) -> Void = { _ in }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(
            recognizedDataTypes: [.barcode(symbologies: [.qr])],
            qualityLevel: .balanced, isHighlightingEnabled: true)
        scanner.delegate = context.coordinator
        do {
            try scanner.startScanning()
        } catch {
            let why = (error as? DataScannerViewController.ScanningUnavailable).map { "\($0)" } ?? error.localizedDescription
            Task { @MainActor in failed("The scanner is unavailable (\(why)). Paste the code instead.") }
        }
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
