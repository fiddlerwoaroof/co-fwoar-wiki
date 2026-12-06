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
        let conn = WikiConnectionPool.httpConnection(base: base, token: token)
        return session(conn.transport, cache: conn.cache).map(WikiReader.init(session:))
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
            // at the text's size, not a superscript: a target a finger can find; marked
            // synthetic so passage selection omits it by construction
            var s = AttributedString(" ✎")
            s[SourceTextAttribute.self] = ""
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
        // the listing (the other UIs) beside the first page, not before it: the page does
        // not need it
        async let listed: Void = session.refreshListing()
        if session.frame != nil {
            await session.follow(address)
        } else {
            // no route table, not even a copy: the index, as the page UI shows it
            await open("index", from: session)
        }
        await listed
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
    @Environment(\.scenePhase) private var phase

    public init(reader: WikiReader, start: String? = nil, changeWiki: (() -> Void)? = nil) {
        self.reader = reader
        self.start = start
        self.changeWiki = changeWiki
    }

    var title: String { reader.pageTitle ?? reader.session.tree?.title ?? "Wiki" }
    var subtitle: String { reader.shownRef.map(WikiReader.kicker) ?? (reader.session.offline ? "Offline" : "") }

    public var body: some View {
        FramedView(
            session: reader.session,
            manager: reader.manager,
            otherwise: "article",
            title: title,
            subtitle: subtitle,
            bar: barItems(compact:)
        )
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
        // back in the foreground: the connection made again now if it was let go (iOS
        // closes a suspended app's sockets), not by the next tap
        .onChange(of: phase) { _, now in
            if now == .active { Task { await reader.session.transport.warm() } }
        }
    }

    @MainActor
    func barItems(compact: Bool) -> [BarItem] {
        let historyPlacement: BarItem.Placement = compact ? .bottom : .navigation
        let reader = self.reader
        var items: [BarItem] = [
            .button(
                id: "wiki.back",
                title: "Back",
                systemImage: "chevron.backward",
                placement: historyPlacement,
                enabled: !reader.session.backList.isEmpty,
                key: BarShortcut("[")
            ) { Task { await reader.session.goBack() } },
            .button(
                id: "wiki.forward",
                title: "Forward",
                systemImage: "chevron.forward",
                placement: historyPlacement,
                enabled: !reader.session.forwardList.isEmpty,
                key: BarShortcut("]")
            ) { Task { await reader.session.goForward() } },
            .button(
                id: "wiki.ask",
                title: "Ask",
                systemImage: "questionmark.bubble",
                placement: .primary,
                key: BarShortcut("k")
            ) { Task { await reader.session.run(["ask-model"]) } },
        ]
        let writing = pageActionEntries()
        if compact {
            var more: [BarMenuEntry] = []
            if !writing.isEmpty {
                more.append(contentsOf: writing)
                more.append(.divider)
            }
            more.append(goToSubmenu())
            more.append(.divider)
            more.append(contentsOf: wikiActionEntries(includeUpload: true))
            items.append(.menu(id: "wiki.more", title: "More", systemImage: "ellipsis.circle", items: more))
        } else {
            if !writing.isEmpty {
                items.append(
                    .menu(id: "wiki.annotate", title: "Annotate", systemImage: "pencil.and.scribble", items: writing)
                )
            }
            items.append(
                .button(id: "wiki.upload", title: "Upload for Ingest", systemImage: "square.and.arrow.up.on.square") {
                    choosing = true
                }
            )
            var goMenu: [BarMenuEntry] = [goToSubmenu(), .divider]
            goMenu.append(contentsOf: wikiActionEntries(includeUpload: false))
            items.append(.menu(id: "wiki.goto", title: "Go to", systemImage: "list.bullet", items: goMenu))
        }
        return items
    }

    @MainActor
    private func pageActionEntries() -> [BarMenuEntry] {
        let reader = self.reader
        var entries: [BarMenuEntry] = []
        if reader.annotatable != nil {
            entries.append(
                .button(
                    title: "Annotate a Passage…",
                    systemImage: "pencil.and.scribble",
                    key: BarShortcut("m", modifiers: [.command, .shift])
                ) { Task { await reader.mark("annotate") } }
            )
            entries.append(
                .button(
                    title: "Highlight a Passage…",
                    systemImage: "highlighter",
                    key: BarShortcut("h", modifiers: [.command, .shift])
                ) { Task { await reader.mark("highlight") } }
            )
        }
        if reader.page != nil {
            if !entries.isEmpty { entries.append(.divider) }
            entries.append(
                .button(title: "Edit Page…", systemImage: "square.and.pencil", key: BarShortcut("e")) {
                    Task { await reader.session.run(["edit-current"]) }
                }
            )
            entries.append(
                .button(title: "Share Page…", systemImage: "square.and.arrow.up") {
                    Task { await reader.session.run(["share-current"]) }
                }
            )
            entries.append(
                .button(title: "Refine Page…", systemImage: "wand.and.stars") {
                    Task { await reader.session.run(["refine-current"]) }
                }
            )
        }
        return entries
    }

    @MainActor
    private func goToSubmenu() -> BarMenuEntry {
        let reader = self.reader
        var destinations: [BarMenuEntry] = [
            .button(title: "Index") { Task { await reader.session.follow("/") } }
        ]
        for ui in reader.session.uis where ui.name != "page" && ui.name != "shell" {
            let name = ui.name
            destinations.append(.button(title: ui.title) { Task { await reader.session.follow("/ui/" + name) } })
        }
        return .submenu(title: "Go To", systemImage: "list.bullet", items: destinations)
    }

    @MainActor
    private func wikiActionEntries(includeUpload: Bool) -> [BarMenuEntry] {
        let reader = self.reader
        var entries: [BarMenuEntry] = []
        if includeUpload {
            entries.append(
                .button(title: "Upload for Ingest…", systemImage: "square.and.arrow.up.on.square") { choosing = true }
            )
        }
        entries.append(
            .button(
                title: "Copy for Offline",
                systemImage: "arrow.down.circle",
                enabled: !reader.session.offline
            ) { Task { await reader.copyForOffline() } }
        )
        if changeWiki != nil {
            entries.append(.button(title: "Change Wiki…", systemImage: "server.rack") { leaving = true })
        }
        return entries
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
