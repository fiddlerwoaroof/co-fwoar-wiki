import MoldableCore
import MoldableSwiftUI
import Security
import SwiftUI

#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// A reader of one wiki: a MoldableKit session over the wiki's server with what the
/// wiki adds. A page is the `page` UI in the state {page: ref}; a link is followed
/// through the shell's route table (ui/shell.edn), by the core, so an address shows
/// here what it shows in the browser, and the addresses shown are the session's
/// history to go back and forward in.
@MainActor
@Observable
public final class WikiReader {
    public let session: Session
    public let manager: FrameManager
    /// Files chosen to upload, by name, until the command that uploads them runs.
    var held: [String: Data] = [:]

    /// Where a page lives, as the browser's kicker says it over the page: a wiki page's
    /// file, a source's or a raw file's path, a federated page's ref.
    public nonisolated static func kicker(_ ref: String) -> String {
        guard let colon = ref.firstIndex(of: ":") else { return "wiki/\(ref).md" }
        let rest = String(ref[ref.index(after: colon)...])
        switch ref[..<colon] {
        case "source": return "sources/" + rest
        case "raw": return "raw/" + rest
        default: return ref
        }
    }

    /// The page shown, when a page is.
    public var page: String? { session.name == "page" ? session.state["page"]?.string : nil }

    public init(session: Session) {
        self.session = session
        self.manager = WikiReader.manager()
        session.handle("show-page") { [weak self] s, arg in
            let ref = arg?.string ?? arg?["object"]?.string ?? ""
            await self?.open(ref.isEmpty ? "index" : ref, from: s)
            return true
        }
        session.handle("show-home") { [weak self] s, _ in
            await self?.open("index", from: s)
            return true
        }
        // /ui: the gallery of the wiki's UIs (a UI named: shown as the session shows one)
        session.handle("show-ui") { s, arg in
            let name = arg?.text ?? ""
            if name.isEmpty || name == "null" {
                if s.uis.isEmpty { await s.refreshListing() }
                s.present(PaneTree(["title": "UIs", "root": ["tag": "ui-gallery", "kind": "control"]]))
            } else {
                await s.show(name.hasPrefix("=") ? String(name.dropFirst()) : name)
            }
            return true
        }
        registerWriting()
        registerAsk()
        // a note brought to attention: its card, scrolled to
        session.handle("focus-note") { s, arg in
            if let id = arg?.text, !id.isEmpty { s.point(at: "ann:" + (id.hasPrefix("=") ? String(id.dropFirst()) : id)) }
            return false
        }
        // /graph: the browser's explorer (a script draws it), opened there
        session.handle("show-graph") { s, _ in
            guard let http = s.transport as? HTTPTransport, http.base.host != "iroh",
                let url = URL(string: "graph", relativeTo: http.base.appendingPathComponent("/"))
            else {
                s.say("the graph explorer is the browser's: open /graph on the wiki's own address")
                return true
            }
            WikiReader.openInBrowser(url.absoluteURL)
            return true
        }
    }

    /// A reader of the wiki served at `base`, with a token if the server grants an
    /// anonymous reader less than it needs (or the Keychain's for that server), keeping
    /// its copy to read offline per server -> nil if the core cannot be started.
    public static func connect(to base: URL, token: String? = nil) -> WikiReader? {
        guard let core = try? Core() else { return nil }
        let transport = HTTPTransport(base: base, token: token ?? TokenStore.token(for: base))
        return WikiReader(session: Session(transport: transport, core: core, cache: OfflineCache.forServer(base)))
    }

    /// Open an address in the system's browser.
    static func openInBrowser(_ url: URL) {
        #if os(macOS)
        NSWorkspace.shared.open(url)
        #else
        UIApplication.shared.open(url)
        #endif
    }

    /// The frame manager, with the wiki's own Markdown nodes drawn.
    public static func manager() -> FrameManager {
        let m = FrameManager.standard()
        // a wiki link: its label, the viewer's address; a page the graph does not have, marked
        // a page the graph has is presented: a tap is the select gesture on the page (open
        // it, or answer an argument that wants one)
        m.markdown.inline("wikilink") { node, ctx in
            let a = node.markdownAttrs
            var s = AttributedString(a["label"]?.string ?? a["ref"]?.string ?? "")
            if let url = ctx.link(a["presentation"], otherwise: a["href"]?.string) { s.link = url }
            if a["missing"]?.bool == true {
                s.foregroundColor = .orange
                s.underlineStyle = Text.LineStyle(pattern: .dot)
            }
            return s
        }
        // a note's mark: a marker that opens the note (its address, /ann:<id>); the span
        // it marks is not set apart yet
        m.markdown.inline("ann-open") { node, _ in
            var s = AttributedString("✎")
            s.font = .caption
            s.baselineOffset = 4
            if let id = node.markdownAttrs["id"]?.string, let url = URL(string: "/ann:" + id) { s.link = url }
            return s
        }
        m.markdown.inline("ann-close") { _, _ in AttributedString() }
        // the place a note marks, where its card's "show the passage" scrolls
        m.markdown.anchor("ann-open") { node in node.markdownAttrs["id"]?.string.map(WikiReader.markAnchor) }
        registerShell(m)
        registerAskPanes(m)
        return m
    }

    /// Ready the reader: the shell (its route table, and the frame a page is drawn in;
    /// from the copy when the server does not answer), then the first address.
    public func start(at address: String = "/") async {
        if session.frame == nil { await session.loadFrame("shell") }
        await session.refreshListing()
        if session.frame != nil {
            await session.follow(address)
        } else {
            // no route table, not even a copy: the index, as the page UI shows it
            await open("index", from: session)
        }
    }

    /// Show a page (what `show-page` does).
    public func open(_ ref: String, from session: Session) async {
        await session.show("page", state: ["page": .string(ref)])
    }
}

/// A wiki read natively: its pages, a way back, and its other UIs.
public struct WikiBrowser: View {
    let reader: WikiReader
    @State private var started = false
    @State private var choosing = false

    public init(reader: WikiReader) { self.reader = reader }

    public var body: some View {
        Group {
            if reader.session.frameTree?.root != nil {
                // the page in the shell, as the browser shows it: the sidebar beside it
                FramedView(session: reader.session, manager: reader.manager, otherwise: "article")
            } else {
                NavigationStack { MoldableView(session: reader.session, manager: reader.manager) }
            }
        }
        .navigationTitle(reader.page ?? reader.session.tree?.title ?? "Wiki")
        #if os(macOS)
        // the browser's kicker: where the page shown lives
        .navigationSubtitle(reader.page.map(WikiReader.kicker) ?? "")
        #endif
        .toolbar {
            ToolbarItemGroup(placement: .navigation) {
                Button {
                    Task { await reader.session.goBack() }
                } label: {
                    Label("Back", systemImage: "chevron.backward")
                }
                .keyboardShortcut("[", modifiers: .command)
                .disabled(reader.session.backList.isEmpty)
                Button {
                    Task { await reader.session.goForward() }
                } label: {
                    Label("Forward", systemImage: "chevron.forward")
                }
                .keyboardShortcut("]", modifiers: .command)
                .disabled(reader.session.forwardList.isEmpty)
            }
            if reader.page != nil {
                ToolbarItem {
                    // the page's writing: a passage marked (what is selected proposed)
                    Menu {
                        Button("Annotate a Passage…") { Task { await reader.mark("annotate") } }
                            .keyboardShortcut("m", modifiers: [.command, .shift])
                        Button("Highlight a Passage…") { Task { await reader.mark("highlight") } }
                            .keyboardShortcut("h", modifiers: [.command, .shift])
                        Divider()
                        // the browser's top bar: each its command, run through the table
                        Button("Edit Page…") { Task { await reader.session.run(["edit-current"]) } }
                            .keyboardShortcut("e", modifiers: .command)
                        Button("Share Page…") { Task { await reader.session.run(["share-current"]) } }
                        Button("Refine Page…") { Task { await reader.session.run(["refine-current"]) } }
                    } label: {
                        Label("Annotate", systemImage: "pencil.and.scribble")
                    }
                }
            }
            ToolbarItem {
                // a question for the wiki: asked, with the model to ask, in a sheet
                Button {
                    Task { await reader.session.run(["ask-model"]) }
                } label: {
                    Label("Ask", systemImage: "questionmark.bubble")
                }
                .keyboardShortcut("k", modifiers: .command)
            }
            ToolbarItem {
                Button {
                    choosing = true
                } label: {
                    Label("Upload for Ingest", systemImage: "square.and.arrow.up.on.square")
                }
            }
            ToolbarItem {
                Menu {
                    // through the route table, as a link would: each is an address
                    Button("Index") { Task { await reader.session.follow("/") } }
                    ForEach(reader.session.uis.filter { $0.name != "page" && $0.name != "shell" }) { ui in
                        Button(ui.title) { Task { await reader.session.follow("/ui/" + ui.name) } }
                    }
                } label: {
                    Label("Go to", systemImage: "list.bullet")
                }
            }
        }
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
            if case .success(let urls) = result { Task { await reader.choose(urls) } }
        }
        .task {
            guard !started else { return }
            started = true
            await reader.start()
        }
    }
}

/// A server's capability token, kept in the Keychain (never in defaults or a file).
public enum TokenStore {
    static func query(_ server: URL) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "wiki-token",
            kSecAttrAccount as String: server.absoluteString,
        ]
    }

    public static func token(for server: URL) -> String? {
        var q = query(server)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return nil }
        return String(decoding: data, as: UTF8.self)
    }

    public static func save(_ token: String?, for server: URL) {
        SecItemDelete(query(server) as CFDictionary)
        guard let token, !token.isEmpty else { return }
        var q = query(server)
        q[kSecValueData as String] = Data(token.utf8)
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(q as CFDictionary, nil)
    }
}
