import MoldableCore
import MoldableSwiftUI
import PDFKit
import SwiftUI
import WebKit

// A raw file that is not text, drawn natively: a PDF by PDFKit (Quartz), a saved web
// page in a web view with no scripts, anything else named. Its bytes come through the
// session's transport — HTTPS or Iroh alike, the token presented as for any request —
// and are kept with the offline copy, so a file once read is read again without the
// server.

@MainActor
func registerRawFrame(_ m: FrameManager) {
    m.register("raw-frame") { p, c in AnyView(RawFramePane(pane: p, ctx: c)) }
}

/// The page a fragment names (`page=N`, as a browser's PDF viewer reads it), from 1.
func pdfPage(fragment: String?) -> Int? {
    guard let fragment else { return nil }
    for part in fragment.split(separator: "&") {
        let kv = part.split(separator: "=", maxSplits: 1)
        if kv.count == 2, kv[0] == "page", let n = Int(kv[1]), n > 0 { return n }
    }
    return nil
}

/// A raw file's bytes: the copy kept first, then the server's (asked again by its
/// version where the exchange keeps one), kept in turn.
@MainActor
@Observable
final class RawFile {
    enum State {
        case loading
        case loaded(Data)
        case failed(String)
    }

    private(set) var state: State = .loading
    private var asked: String?

    func load(_ path: String, ref: String, session: Session) async {
        guard asked != path else { return }
        asked = path
        if let kept = session.cache?.keptData("raw", ref) { state = .loaded(kept) }
        do {
            let fresh = try await session.transport.bytes(path.removingPercentEncoding ?? path, [])
            guard asked == path else { return }
            if case .loaded(let held) = state, held == fresh { return }
            state = .loaded(fresh)
            try? session.cache?.keep("raw", ref, data: fresh)
        } catch {
            guard asked == path else { return }
            if case .loaded = state { return }
            state = .failed(plainly(error))
        }
    }
}

struct RawFramePane: View {
    let pane: JSON
    let ctx: PaneContext
    @State private var file = RawFile()

    var body: some View {
        let path = pane["path"]?.string ?? ""
        let ref = pane["ref"]?.string ?? path
        VStack(alignment: .leading, spacing: 10) {
            SourceTitle(pane: pane, ctx: ctx)
            content
                .containerRelativeFrame(.vertical) { h, _ in max(360, h - 140) }
        }
        .task(id: path) { await file.load(path, ref: ref, session: ctx.session) }
    }

    @ViewBuilder
    private var content: some View {
        switch file.state {
        case .loading:
            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
        case .failed(let why):
            ContentUnavailableView("Couldn't open the file", systemImage: "doc.questionmark", description: Text(why))
        case .loaded(let data):
            switch pane["kind"]?.string {
            case "pdf":
                if let document = PDFDocument(data: data) {
                    PDFReader(document: document, page: pdfPage(fragment: ctx.session.fragment))
                } else {
                    ContentUnavailableView("Not a PDF that can be read", systemImage: "doc.questionmark")
                }
            case "html":
                SavedPage(html: String(decoding: data, as: UTF8.self))
            default:
                ContentUnavailableView(
                    pane["title"]?.string ?? "A file", systemImage: "doc",
                    description: Text(ByteCountFormatter.string(fromByteCount: Int64(data.count), countStyle: .file)))
            }
        }
    }
}

/// A PDF read: its pages, an outline to go by where it has one, and a search.
struct PDFReader: View {
    let document: PDFDocument
    let page: Int?
    @State private var target: PDFTarget?
    @State private var query = ""
    @State private var found: [PDFSelection] = []
    @State private var at = 0

    var body: some View {
        VStack(spacing: 6) {
            HStack(spacing: 8) {
                if let outline = document.outlineRoot, outline.numberOfChildren > 0 {
                    Menu {
                        OutlineItems(item: outline, depth: 0) { target = .destination($0) }
                    } label: {
                        Label("Contents", systemImage: "list.bullet.indent")
                    }
                    .fixedSize()
                }
                TextField("Find in PDF", text: $query)
                    .textFieldStyle(.roundedBorder)
                    .onSubmit(find)
                    .frame(maxWidth: 260)
                if !found.isEmpty {
                    Text("\(at + 1) of \(found.count)").font(.caption).foregroundStyle(.secondary).monospacedDigit()
                    Button("Next", systemImage: "chevron.down") { step(1) }.labelStyle(.iconOnly)
                    Button("Previous", systemImage: "chevron.up") { step(-1) }.labelStyle(.iconOnly)
                }
                Spacer()
                Text("\(document.pageCount) pages").font(.caption).foregroundStyle(.secondary)
            }
            PDFKitView(document: document, target: target)
        }
        .onAppear {
            if let page, page <= document.pageCount, let p = document.page(at: page - 1) { target = .page(p) }
        }
        .onChange(of: query) {
            found = []
            at = 0
        }
    }

    private func find() {
        found = query.isEmpty ? [] : document.findString(query, withOptions: [.caseInsensitive, .diacriticInsensitive])
        at = 0
        if let first = found.first { target = .selection(first) }
    }

    private func step(_ by: Int) {
        guard !found.isEmpty else { return }
        at = (at + by + found.count) % found.count
        target = .selection(found[at])
    }
}

/// Where a PDF view is asked to go.
enum PDFTarget: Equatable {
    case page(PDFPage)
    case destination(PDFDestination)
    case selection(PDFSelection)
}

/// An outline's entries, nested as a menu's.
private struct OutlineItems: View {
    let item: PDFOutline
    let depth: Int
    let go: (PDFDestination) -> Void

    var body: some View {
        ForEach(0..<item.numberOfChildren, id: \.self) { i in
            if let child = item.child(at: i) {
                if child.numberOfChildren > 0 && depth < 2 {
                    Menu(child.label ?? "—") {
                        if let d = child.destination { Button(child.label ?? "—") { go(d) } }
                        OutlineItems(item: child, depth: depth + 1, go: go)
                    }
                } else if let d = child.destination {
                    Button(child.label ?? "—") { go(d) }
                }
            }
        }
    }
}

#if os(macOS)
typealias PlatformRepresentable = NSViewRepresentable
#else
typealias PlatformRepresentable = UIViewRepresentable
#endif

/// PDFKit's own view: its pages scrolled, with thumbnails of them along the bottom.
struct PDFKitView: PlatformRepresentable {
    let document: PDFDocument
    let target: PDFTarget?

    final class Holder {
        let pdf = PDFView()
        let thumbs = PDFThumbnailView()
        var gone: PDFTarget?
    }

    func makeCoordinator() -> Holder { Holder() }

    #if os(macOS)
    func makeNSView(context: Context) -> NSView { make(context.coordinator) }
    func updateNSView(_ view: NSView, context: Context) { update(context.coordinator) }
    #else
    func makeUIView(context: Context) -> UIView { make(context.coordinator) }
    func updateUIView(_ view: UIView, context: Context) { update(context.coordinator) }
    #endif

    #if os(macOS)
    private func make(_ h: Holder) -> NSView { stack(h, NSView()) }
    #else
    private func make(_ h: Holder) -> UIView { stack(h, UIView()) }
    #endif

    private func stack<V>(_ h: Holder, _ box: V) -> V where V: PlatformView {
        h.pdf.autoScales = true
        h.pdf.displayMode = .singlePageContinuous
        h.pdf.displaysPageBreaks = true
        #if os(iOS)
        h.pdf.isFindInteractionEnabled = true
        #endif
        h.thumbs.pdfView = h.pdf
        h.thumbs.thumbnailSize = CGSize(width: 40, height: 52)
        #if os(macOS)
        h.thumbs.maximumNumberOfColumns = 0
        #else
        h.thumbs.layoutMode = .horizontal
        #endif
        for v in [h.pdf, h.thumbs] as [PlatformView] {
            v.translatesAutoresizingMaskIntoConstraints = false
            box.addSubview(v)
        }
        NSLayoutConstraint.activate([
            h.pdf.topAnchor.constraint(equalTo: box.topAnchor),
            h.pdf.leadingAnchor.constraint(equalTo: box.leadingAnchor),
            h.pdf.trailingAnchor.constraint(equalTo: box.trailingAnchor),
            h.thumbs.topAnchor.constraint(equalTo: h.pdf.bottomAnchor, constant: 4),
            h.thumbs.leadingAnchor.constraint(equalTo: box.leadingAnchor),
            h.thumbs.trailingAnchor.constraint(equalTo: box.trailingAnchor),
            h.thumbs.bottomAnchor.constraint(equalTo: box.bottomAnchor),
            h.thumbs.heightAnchor.constraint(equalToConstant: 64),
        ])
        update(h)
        return box
    }

    private func update(_ h: Holder) {
        if h.pdf.document !== document { h.pdf.document = document }
        guard let target, target != h.gone else { return }
        h.gone = target
        switch target {
        case .page(let p): h.pdf.go(to: p)
        case .destination(let d): h.pdf.go(to: d)
        case .selection(let s):
            h.pdf.setCurrentSelection(s, animate: true)
            h.pdf.go(to: s)
        }
    }
}

#if os(macOS)
typealias PlatformView = NSView
#else
typealias PlatformView = UIView
#endif

/// A saved web page, drawn as it was saved: no scripts run, nothing it links followed
/// inside the frame (as the browser's sandboxed frame).
struct SavedPage: PlatformRepresentable {
    let html: String

    private func made() -> WKWebView {
        let config = WKWebViewConfiguration()
        config.defaultWebpagePreferences.allowsContentJavaScript = false
        let view = WKWebView(frame: .zero, configuration: config)
        view.loadHTMLString(html, baseURL: nil)
        return view
    }

    #if os(macOS)
    func makeNSView(context: Context) -> WKWebView { made() }
    func updateNSView(_ view: WKWebView, context: Context) {}
    #else
    func makeUIView(context: Context) -> WKWebView { made() }
    func updateUIView(_ view: WKWebView, context: Context) {}
    #endif
}
