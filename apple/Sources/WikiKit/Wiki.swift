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
    /// An object described (`describe`), shown in a sheet until it is closed.
    public var described: Described?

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

    /// Which wiki this reads: the name of its offline copy's directory, one per server.
    public var wiki: String { session.cache?.directory.lastPathComponent ?? "" }

    /// The page shown, when a page is.
    public var page: String? { session.name == "page" ? session.state["page"]?.string : nil }

    /// What is shown for a ref (`shown-by`'s UIs: a page, a source, a folder, the index,
    /// a federated page …): its ref.
    public var shownRef: String? { session.state["page"]?.string }

    /// What a passage can be marked in: a page, or a source's text (annotated stand-off,
    /// as in the browser).
    public var annotatable: String? { ["page", "source"].contains(session.name ?? "") ? shownRef : nil }

    /// What a ref is called where nothing shown says: the index, the log and the facts
    /// by name, a file or a folder by its own name, a federated page by its title.
    nonisolated static func title(of ref: String) -> String {
        switch ref {
        case "index": return "Index"
        case "log": return "Log"
        case "facts": return "Facts"
        default: break
        }
        let path = ref.split(separator: ":", maxSplits: 1).last.map(String.init) ?? ref
        let name = path.split(separator: "/").last.map(String.init) ?? path
        return name.replacingOccurrences(of: "_", with: " ")
    }

    /// What the thing shown is called: its document's first heading (a heading presents
    /// the page, and says its title), else what its ref is called.
    public var pageTitle: String? {
        guard let page = shownRef else { return nil }
        func heading(_ x: JSON) -> String? {
            switch x {
            case .array(let a):
                if a.first?.string == "h", a.count > 1, a[1]["level"]?.number == 1 {
                    return a[1]["presentation"]?["title"]?.string
                        ?? a.dropFirst(2).compactMap(\.string).joined().trimmingCharacters(in: .whitespaces)
                }
                return a.lazy.compactMap(heading).first
            case .object(let o):
                if let doc = o["doc"], let found = heading(doc) { return found }
                return o.keys.sorted().lazy.compactMap { o[$0].flatMap(heading) }.first
            default: return nil
            }
        }
        return session.tree?.root.flatMap(heading).flatMap { $0.isEmpty ? nil : $0 } ?? WikiReader.title(of: page)
    }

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
                await s.show(name.hasPrefix("=") ? String(name.dropFirst()) : name, state: s.queryState)
            }
            return true
        }
        registerWriting()
        registerAsk()
        // a note's own address (/ann:<id>): the page it is on, at the note — the address
        // becomes the page's, with no step of its own in the history (as the browser has it)
        session.handle("show-annotation") { [weak self] s, arg in
            let raw = arg?.text ?? ""
            let id = raw.hasPrefix("=") ? String(raw.dropFirst()) : raw
            let mine = s.navigation
            guard !id.isEmpty, let page = await WikiReader.annotationPage(id, in: s) else {
                // nothing to show: the address stays the one shown, no step to /ann:<id>
                if let here = s.address { s.shown(at: here) }
                s.say("That note isn't in this wiki's graph (ann:\(id)).")
                return true
            }
            guard mine == s.navigation else { return true }  // overtaken: the later one is shown
            // its page drawn unless it is the one shown (the note is then pointed at)
            if s.state["page"]?.string != page { await self?.open(page, from: s) }
            guard mine == s.navigation else { return true }
            let fragment = "ann:" + id
            let path = page.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? page
            s.shown(at: "/" + path + "#" + (fragment.addingPercentEncoding(withAllowedCharacters: .urlFragmentAllowed) ?? fragment))
            return true
        }
        // a note brought to attention: its card, scrolled to
        session.handle("focus-note") { s, arg in
            if let id = arg?.text, !id.isEmpty { s.point(at: "ann:" + (id.hasPrefix("=") ? String(id.dropFirst()) : id)) }
            return false
        }
        registerExplorer()
        registerDescribe()
    }

    /// Another reader of the same wiki, for a window of its own: a session of its own
    /// (what it shows, its way back) over this one's connection and offline copy -> nil
    /// if the core cannot be started.
    public func another() -> WikiReader? {
        guard let transport = session.transport as? HTTPTransport, let cache = session.cache else { return nil }
        return WikiReader.session(transport, cache: cache).map(WikiReader.init(session:))
    }

    /// A reader of the wiki served at `base`, with a token if the server grants an
    /// anonymous reader less than it needs (or the Keychain's for that server), keeping
    /// its copy to read offline per server -> nil if the core cannot be started.
    public static func connect(to base: URL, token: String? = nil) -> WikiReader? {
        reader(at: base, token: token ?? TokenStore.token(for: base))
    }

    /// A reader of the wiki served at `base`, with the token given (nil: none).
    static func reader(at base: URL, token: String?) -> WikiReader? {
        let transport = HTTPTransport(base: base, token: token)
        return session(transport, cache: OfflineCache.forServer(base)).map(WikiReader.init(session:))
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
            // at the text's size, not a superscript: a target a finger can find
            var s = AttributedString(" ✎")
            if let id = node.markdownAttrs["id"]?.string, let url = URL(string: "/ann:" + id) { s.link = url }
            return s
        }
        m.markdown.inline("ann-close") { _, _ in AttributedString() }
        // the place a note marks, where its card's "show the passage" scrolls
        m.markdown.anchor("ann-open") { node in node.markdownAttrs["id"]?.string.map(WikiReader.markAnchor) }
        // a passage selected on the page: annotated or highlighted, as the toolbar's menu
        // does with what is selected (the page's commands, the passage proposed)
        m.selectionActions = ["annotate": "pencil.and.scribble", "highlight": "highlighter"].sorted { $0.key < $1.key }
            .map { command, symbol in
                SelectionAction(command == "annotate" ? "Annotate" : "Highlight", systemImage: symbol) { passage, ctx in
                    // a page, or a source's text (annotated stand-off, as in the browser)
                    guard ["page", "source"].contains(ctx.session.name ?? ""), let page = ctx.session.state["page"]?.string
                    else { return }
                    ctx.run([.string(command), .string(page), .string("=" + passage)])
                }
            }
        registerShell(m)
        registerAskPanes(m)
        registerGraphPanes(m)
        registerExplorerPanes(m)
        registerLinkPreviews(m)
        registerMath(m)
        return m
    }

    /// Ready the reader: the shell (its route table, and the frame a page is drawn in;
    /// from the copy when the server does not answer), then the first address.
    public func start(at address: String = "/") async {
        if session.frame == nil { await session.loadFrame("shell") }
        // the namespaces before anything is followed: which kind of page a ref is (a
        // federated wiki's) is read from them, and the copy that brings them may not be
        // made yet
        await keepNamespaces(unlessKept: true)
        await session.refreshListing()
        if session.frame != nil {
            await session.follow(address)
        } else {
            // no route table, not even a copy: the index, as the page UI shows it
            await open("index", from: session)
        }
        // opened online: the copy to read offline made, or made again when it is old
        await copyIfOld()
    }

    /// Show a page (what `show-page` does), by the UI document that shows its kind — a
    /// source, a folder, the facts, the index or the log, a federated page, a frame — as
    /// the server chooses it (`wiki.views/shown-by`, asked of the wiki's core).
    public func open(_ ref: String, from session: Session) async {
        let ui = session.offered("shown-by", [ref]) ?? "page"
        await session.show(ui, state: ["page": .string(ref)])
    }
}

/// A wiki read natively: its pages, a way back, and its other UIs.
///
/// Its toolbar is the platform's: on a Mac or an iPad every action in the top bar; on a
/// phone, whose top bar has room for few, the way back and forward in the bottom bar (as
/// Safari has it), Ask at the top, and the rest in one menu.
public struct WikiBrowser: View {
    let reader: WikiReader
    /// Leave this wiki for another (the app's: offered in the menu, confirmed first).
    let changeWiki: (() -> Void)?
    /// Where a new window opens (an object opened in one); nil: home.
    let start: String?
    /// Where this window was, kept with the window: it opens there again — in the same
    /// wiki only (`Kept`: the wiki's identity and the address in it).
    @SceneStorage("wiki.address") private var kept = ""
    @State private var started = false
    @State private var choosing = false
    @State private var leaving = false
    @Environment(\.horizontalSizeClass) private var sizeClass

    public init(reader: WikiReader, start: String? = nil, changeWiki: (() -> Void)? = nil) {
        self.reader = reader
        self.start = start
        self.changeWiki = changeWiki
    }

    var compact: Bool { sizeClass == .compact }
    var title: String { reader.pageTitle ?? reader.session.tree?.title ?? "Wiki" }

    public var body: some View {
        Group {
            if reader.session.frameTree?.root != nil {
                // the page in the shell, as the browser shows it: the sidebar beside it
                FramedView(session: reader.session, manager: reader.manager, otherwise: "article", title: title) {
                    bar
                }
            } else {
                NavigationStack {
                    MoldableView(session: reader.session, manager: reader.manager)
                        .navigationTitle(title)
                        .toolbar { bar }
                }
            }
        }
        .describing(reader)
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
            if case .success(let urls) = result { Task { await reader.choose(urls) } }
        }
        .confirmationDialog("Open another wiki?", isPresented: $leaving, titleVisibility: .visible) {
            Button("Change Wiki") { changeWiki?() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("This wiki's offline copy is kept on this device.")
        }
        .task {
            guard !started else { return }
            started = true
            await reader.start(at: Kept.address(kept, in: reader.wiki) ?? start ?? "/")
        }
        .onChange(of: reader.session.address) { _, now in
            if let now { kept = Kept.text(now, in: reader.wiki) }
        }
    }

    @ToolbarContentBuilder var bar: some ToolbarContent {
        ToolbarItemGroup(placement: historyPlacement) {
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
        ToolbarItem(placement: .primaryAction) {
            // a question for the wiki: asked, with the model to ask, in a sheet
            Button {
                Task { await reader.session.run(["ask-model"]) }
            } label: {
                Label("Ask", systemImage: "questionmark.bubble")
            }
            .keyboardShortcut("k", modifiers: .command)
        }
        if compact {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    if reader.annotatable != nil { pageActions }
                    Divider()
                    goTo
                    Divider()
                    wikiActions
                } label: {
                    Label("More", systemImage: "ellipsis.circle")
                }
            }
        } else {
            if reader.annotatable != nil {
                ToolbarItem {
                    Menu {
                        pageActions
                    } label: {
                        Label("Annotate", systemImage: "pencil.and.scribble")
                    }
                }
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
                    goTo
                    Divider()
                    Button("Copy for Offline", systemImage: "arrow.down.circle") { Task { await reader.copyForOffline() } }
                        .disabled(reader.session.offline)
                    if changeWiki != nil { Button("Change Wiki…", systemImage: "server.rack") { leaving = true } }
                } label: {
                    Label("Go to", systemImage: "list.bullet")
                }
            }
        }
    }

    var historyPlacement: ToolbarItemPlacement {
        #if os(iOS)
        compact ? .bottomBar : .navigation
        #else
        .navigation
        #endif
    }

    /// The page's writing: a passage marked (what is selected proposed), and the browser's
    /// top bar — each its command, run through the table.
    @ViewBuilder var pageActions: some View {
        if reader.annotatable != nil {
            Button("Annotate a Passage…", systemImage: "pencil.and.scribble") { Task { await reader.mark("annotate") } }
                .keyboardShortcut("m", modifiers: [.command, .shift])
            Button("Highlight a Passage…", systemImage: "highlighter") { Task { await reader.mark("highlight") } }
                .keyboardShortcut("h", modifiers: [.command, .shift])
        }
        // a wiki page's own: its text edited, shared, refined
        if reader.page != nil {
            if reader.annotatable != nil { Divider() }
            Button("Edit Page…", systemImage: "square.and.pencil") { Task { await reader.session.run(["edit-current"]) } }
                .keyboardShortcut("e", modifiers: .command)
            Button("Share Page…", systemImage: "square.and.arrow.up") { Task { await reader.session.run(["share-current"]) } }
            Button("Refine Page…", systemImage: "wand.and.stars") { Task { await reader.session.run(["refine-current"]) } }
        }
    }

    /// The wiki's places, through the route table, as a link would: each is an address.
    @ViewBuilder var goTo: some View {
        Menu("Go To", systemImage: "list.bullet") {
            Button("Index") { Task { await reader.session.follow("/") } }
            ForEach(reader.session.uis.filter { $0.name != "page" && $0.name != "shell" }) { ui in
                Button(ui.title) { Task { await reader.session.follow("/ui/" + ui.name) } }
            }
        }
    }

    /// What is done to the wiki rather than a page (a phone's menu).
    @ViewBuilder var wikiActions: some View {
        Button("Upload for Ingest…", systemImage: "square.and.arrow.up.on.square") { choosing = true }
        Button("Copy for Offline", systemImage: "arrow.down.circle") { Task { await reader.copyForOffline() } }
            .disabled(reader.session.offline)
        if changeWiki != nil { Button("Change Wiki…", systemImage: "server.rack") { leaving = true } }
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

/// A window's address as it is kept (`@SceneStorage`, per window): with the wiki it is
/// in, so a window that comes back reading another wiki (the wiki changed) opens at that
/// wiki's start, not at a path of the last one.
enum Kept {
    static func text(_ address: String, in wiki: String) -> String { wiki + "\n" + address }

    /// The address kept for this wiki -> nil where none is, or it was another wiki's. One
    /// kept before the wiki was (no line break) is taken as this wiki's.
    static func address(_ kept: String, in wiki: String) -> String? {
        guard !kept.isEmpty else { return nil }
        guard let cut = kept.firstIndex(of: "\n") else { return kept }
        let address = String(kept[kept.index(after: cut)...])
        return kept[..<cut] == wiki && !address.isEmpty ? address : nil
    }
}
