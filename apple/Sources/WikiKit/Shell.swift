import Foundation
import MoldableCore
import MoldableSwiftUI
import SwiftUI

// The wiki's shell drawn natively (ui/shell.edn): the wordmark, the search, the
// catalog's drawers. Its other parts are the browser's — the catalog's toggle (the
// sidebar has its own) and the page's buttons (refine, share, edit: not here yet).

@MainActor
func registerShell(_ m: FrameManager) {
    m.register("wordmark") { p, c in AnyView(Wordmark(pane: p, ctx: c)) }
    m.registerSidebarTitle("wordmark") { p in p["title"]?.string ?? "Wiki" }
    m.register("search-box") { p, c in AnyView(SearchBox(pane: p, ctx: c)) }
    m.registerSidebarSearch("search-box") { p in
        SidebarSearch(placeholder: p["placeholder"]?.string ?? "Search") { query, ctx in
            try await searchWiki(query: query, in: ctx)
        }
    }
    m.registerSidebar("links") { p in
        let items: [SidebarItem] = (p.props["items"]?.array ?? []).compactMap { entry in
            guard let label = entry[0]?.string, let address = entry[1]?.string else { return nil }
            let route = entry[2]?.string ?? ""
            return SidebarItem(
                title: AttributedString(label),
                systemImage: wikiLinkSymbol(route: route, address: address),
                address: address,
                alternates: address == "/index" ? ["/"] : [],
                prefixes: address == "/ui" ? ["/ui/"] : []
            )
        }
        return items.isEmpty ? [] : [SidebarSection(title: "", items: items)]
    }
    m.register("catalog-drawers") { p, c in AnyView(CatalogDrawers(pane: p, ctx: c)) }
    // in the sidebar: a section for each drawer, a row for each page
    m.registerSidebar("catalog-drawers") { p in
        (p["drawers"]?.array ?? []).map { drawer in
            SidebarSection(
                title: drawer["label"]?.string ?? "",
                items: (drawer["pages"]?.array ?? []).compactMap { page in
                    guard let href = page["href"]?.string else { return nil }
                    return SidebarItem(title: inlineMarkdown(page["title"]?.string ?? page["ref"]?.string ?? ""), address: href)
                }
            )
        }
    }
    m.register("catalog-toggle") { _, _ in AnyView(EmptyView()) }
    m.registerSidebar("catalog-toggle") { _ in [] }
    m.register("doc-actions") { _, _ in AnyView(EmptyView()) }
    m.register("ui-gallery") { p, c in AnyView(UIGallery(pane: p, ctx: c)) }
    registerRail(m)
    registerListings(m)
    registerRawFrame(m)
}

private struct OfflineSearchError: LocalizedError {
    var errorDescription: String? { "Search needs the server: this device is reading the offline copy." }
}

@MainActor
private func searchWiki(query: String, in ctx: PaneContext) async throws -> [SidebarSearchHit] {
    guard let http = ctx.session.transport as? HTTPTransport else {
        throw OfflineSearchError()
    }
    do {
        let found = try await http.get(
            "/api/search",
            [URLQueryItem(name: "q", value: query), URLQueryItem(name: "n", value: "16")]
        )
        return (found["hits"]?.array ?? []).compactMap { hit in
            guard let ref = hit["ref"]?.string else { return nil }
            let heading = hit["chunk"]?["heading"]?.string
            return SidebarSearchHit(
                title: hit["title"]?.string ?? ref,
                subtitle: (heading?.isEmpty == false) ? heading : nil,
                address: "/" + ref
            )
        }
    } catch {
        if ctx.session.offline { throw OfflineSearchError() }
        throw error
    }
}

private func wikiLinkSymbol(route: String, address: String) -> String {
    switch route {
    case "route:index": return "books.vertical"
    case "route:log": return "clock"
    case "route:facts": return "quote.bubble"
    case "route:graph": return "point.3.connected.trianglepath.dotted"
    case "route:ui": return "rectangle.grid.2x2"
    case "route:ingest": return "tray.and.arrow.down"
    default:
        switch address {
        case "/", "/index": return "books.vertical"
        case "/log": return "clock"
        case "/facts": return "quote.bubble"
        case "/graph": return "point.3.connected.trianglepath.dotted"
        case "/ui": return "rectangle.grid.2x2"
        default: return "link"
        }
    }
}

/// The wiki's UIs, each opened by its address (what /ui shows in the browser).
struct UIGallery: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        let listed = ctx.session.uis.filter { $0.name != "shell" }
        let primary = listed.filter { !$0.isInternal }
        let templates = listed.filter(\.isInternal)
        VStack(alignment: .leading, spacing: 10) {
            Text("UIs").font(.largeTitle.bold())
            ForEach(primary) { row($0) }
            if !templates.isEmpty {
                DisclosureGroup("Templates & views (\(templates.count))") {
                    VStack(alignment: .leading, spacing: 10) {
                        ForEach(templates) { row($0) }
                    }
                    .padding(.top, 6)
                }
            }
        }
    }

    private func row(_ ui: UIEntry) -> some View {
        Button {
            Task { _ = await ctx.session.follow("/ui/" + ui.name) }
        } label: {
            VStack(alignment: .leading, spacing: 2) {
                Text(ui.title).font(.headline)
                if !ui.doc.isEmpty { Text(ui.doc).font(.callout).foregroundStyle(.secondary).lineLimit(2) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .fingerSized()
    }
}

/// The wordmark: a link home, over the line saying what this is.
struct Wordmark: View {
    let pane: JSON
    let ctx: PaneContext
    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Button {
                Task { _ = await ctx.session.follow(pane["href"]?.string ?? "/") }
            } label: {
                Text(pane["title"]?.string ?? "wiki").font(.title2.weight(.semibold))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if let sub = pane["sub"]?.string {
                Text(sub).font(.caption).foregroundStyle(.secondary)
            }
        }
    }
}

/// The search: what is typed is looked for on Enter (the server's GET /api/search,
/// within what this reader may read); a hit opens its page.
struct SearchBox: View {
    let pane: JSON
    let ctx: PaneContext
    @State private var query = ""
    @State private var hits: [JSON] = []
    @State private var problem: String?
    @State private var searching = false
    /// What was last looked for (what "no results" is about).
    @State private var searched: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            // the platform's search field: a magnifier, a clear button, Search on the keyboard
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                TextField(pane["placeholder"]?.string ?? "Search", text: $query)
                    .autocorrectionDisabled()
                    #if os(iOS)
                .textInputAutocapitalization(.never)
                    #endif
                    .submitLabel(.search)
                    .onSubmit { Task { await search() } }
                    .onChange(of: query) { _, q in if q.isEmpty { hits = []; problem = nil; searched = nil } }
                if searching {
                    ProgressView().controlSize(.small)
                } else if !query.isEmpty {
                    Button {
                        query = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Clear")
                }
            }
            .padding(.horizontal, 8).padding(.vertical, 7)
            .background(.quaternary.opacity(0.6), in: RoundedRectangle(cornerRadius: 10))
            if let problem {
                Label(problem, systemImage: "exclamationmark.triangle").font(.footnote).foregroundStyle(.secondary)
            } else if let searched, hits.isEmpty, !searching {
                Text("No results for “\(searched)”").font(.footnote).foregroundStyle(.secondary)
            }
            ForEach(Array(hits.enumerated()), id: \.offset) { _, hit in
                Button {
                    if let ref = hit["ref"]?.string { Task { _ = await ctx.session.follow("/" + ref) } }
                } label: {
                    VStack(alignment: .leading, spacing: 1) {
                        Text(hit["title"]?.string ?? hit["ref"]?.string ?? "")
                        if let heading = hit["chunk"]?["heading"]?.string, !heading.isEmpty {
                            Text(heading).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .fingerSized()
            }
        }
    }

    func search() async {
        let q = query.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty, let http = ctx.session.transport as? HTTPTransport else { return }
        searching = true
        defer { searching = false }
        do {
            let found = try await http.get("/api/search", [URLQueryItem(name: "q", value: q), URLQueryItem(name: "n", value: "12")])
            hits = found["hits"]?.array ?? []
            problem = nil
        } catch {
            hits = []
            problem = ctx.session.offline ? "Search needs the server: this device is reading the offline copy." : plainly(error)
        }
        searched = q
    }
}

/// The catalog: a drawer for each category, its pages by title; the page shown marked.
struct CatalogDrawers: View {
    let pane: JSON
    let ctx: PaneContext
    @State private var closed: Set<String> = []

    var body: some View {
        let shown = ctx.session.tree?.state["page"]?.string
        VStack(alignment: .leading, spacing: 10) {
            ForEach(Array((pane["drawers"]?.array ?? []).enumerated()), id: \.offset) { _, drawer in
                let label = drawer["label"]?.string ?? ""
                DisclosureGroup(
                    isExpanded: Binding(
                        get: { !closed.contains(label) },
                        set: { open in if open { closed.remove(label) } else { closed.insert(label) } })
                ) {
                    // (not lazy: a lazy stack in a scroll view that is not lays its rows
                    // out apart from where they are hit)
                    VStack(alignment: .leading, spacing: 1) {
                        ForEach(Array((drawer["pages"]?.array ?? []).enumerated()), id: \.offset) { _, page in
                            CatalogLink(page: page, shown: shown, ctx: ctx)
                        }
                    }
                    .padding(.leading, 4)
                } label: {
                    Text(label.uppercased()).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                }
            }
        }
    }
}

/// One page in the catalog: its title, followed to its address; marked if it is shown.
struct CatalogLink: View {
    let page: JSON
    let shown: String?
    let ctx: PaneContext
    var body: some View {
        let ref = page["ref"]?.string
        let current = ref != nil && ref == shown
        Button {
            if let href = page["href"]?.string { Task { _ = await ctx.session.follow(href) } }
        } label: {
            // the whole row is the target, not only the strokes of its title; a title's
            // own Markdown (emphasis, code) drawn, not shown
            Text(inlineMarkdown(page["title"]?.string ?? ref ?? ""))
                .foregroundStyle(current ? Color.accentColor : Color.primary)
                .fontWeight(current ? .semibold : .regular)
                .padding(.vertical, 2)
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .fingerSized()
    }
}

/// A line of inline Markdown as attributed text (a title's emphasis); as it is where it
/// does not read.
func inlineMarkdown(_ text: String) -> AttributedString {
    (try? AttributedString(markdown: text, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace))) ?? AttributedString(text)
}

/// The menu bar's menus made from the command table of the window in front (the
/// framework's `MoldableCommands`): `.commands { WikiCommands() }` in an app's scene.
public typealias WikiCommands = MoldableCommands
