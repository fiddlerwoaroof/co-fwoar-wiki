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
    @AppStorage("serverRevision") private var revision = 0

    var body: some Scene {
        // a window opened on an object (Open in New Window, on an iPad) starts at its
        // address; every window opens again where it was, over a session of its own
        WindowGroup(for: String.self) { $start in
            if let address = WikiAddress(server) {
                WikiScene(address: address, revision: revision, start: start) { server = "" }
            } else {
                ServerForm(server: $server, revision: $revision)
            }
        }
        // the command table's menus: on an iPad, its keys too (held ⌘ lists them)
        .commands { WikiCommands() }
    }
}

/// One window's wiki: every window gets its own `WikiReader` and `Session` from
/// `WikiConnectionPool` over the wiki's shared transport and offline copy, so blank
/// windows opened via Stage Manager / App Exposé never mutate each other.
struct WikiScene: View {
    let address: WikiAddress
    let revision: Int
    let start: String?
    let changeWiki: () -> Void
    @State private var slot = WikiWindowSlot()
    @Environment(\.openWindow) private var openWindow
    @Environment(\.supportsMultipleWindows) private var multiple
    @Environment(\.scenePhase) private var scenePhase

    private var connectionKey: String { "\(address.text)#\(revision)" }

    var body: some View {
        Group {
            if let reader = slot.reader {
                WikiBrowser(reader: reader, start: start, changeWiki: changeWiki)
                    .id(slot.openedKey)
            } else if slot.openedKey != connectionKey {
                ProgressView("Connecting…")
            } else {
                ContentUnavailableView {
                    Label("No wiki", systemImage: "books.vertical")
                } description: {
                    Text("The wiki could not be opened.")
                } actions: {
                    Button("Try Again") {
                        Task { await slot.connect(key: connectionKey, address: address, openWindow: windowOpener(multiple)) }
                    }
                    Button("Change Wiki…", action: changeWiki)
                }
            }
        }
        .task(id: connectionKey) {
            await slot.connect(key: connectionKey, address: address, openWindow: windowOpener(multiple))
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active, slot.reader == nil {
                Task { await slot.connect(key: connectionKey, address: address, openWindow: windowOpener(multiple)) }
            }
        }
        .onChange(of: multiple) { _, many in slot.updateOpenWindow(windowOpener(many)) }
    }

    private func windowOpener(_ many: Bool) -> ((String) -> Void)? {
        guard many else { return nil }
        let open = openWindow
        return { target in open(value: target) }
    }
}

struct ServerForm: View {
    @Binding var server: String
    @Binding var revision: Int
    @State private var setup = ServerSetupModel(draft: "http://")
    @State private var scanning = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Button("Scan the code from `wiki pair`") { scanning = true }
                        .disabled(!DataScannerViewController.isSupported)
                    TextField("or paste the code", text: $setup.pairingCode, axis: .vertical)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .lineLimit(1...3)
                    Button("Pair") { pair(nil) }.disabled(setup.pairingCode.isEmpty || setup.isPairing)
                    if setup.isPairing { ProgressView() }
                    if let problem = setup.problem { Text(problem).foregroundStyle(.red).font(.footnote) }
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
                    if let id = setup.deviceID {
                        Text(id).font(.caption.monospaced()).textSelection(.enabled)
                    }
                } header: {
                    Text("This device")
                } footer: {
                    Text("Without a code: the wiki's operator runs `wiki device add` with this id; then open the server by its id below.")
                }
                Section {
                    TextField("http://host:8788, or a server's Iroh id", text: $setup.draft)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    SecureField("token (over HTTP, if the wiki asks for one)", text: $setup.token)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("Open") { open() }.disabled(setup.resolvedAddress() == nil)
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
        if let applied = setup.openServer() {
            applied.commit(server: &server, revision: &revision)
        }
    }

    private func pair(_ scanned: String?) {
        Task {
            if let applied = await setup.pair(from: scanned, deviceName: UIDevice.current.name) {
                applied.commit(server: &server, revision: &revision)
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
