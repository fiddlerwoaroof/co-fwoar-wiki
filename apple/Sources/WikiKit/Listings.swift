import MoldableCore
import MoldableSwiftUI
import SwiftUI

// A folder of sources or raw files, and what a search finds, drawn natively: each
// thing in them a link, followed through the session as the browser follows an href.

@MainActor
func registerListings(_ m: FrameManager) {
    m.register("folder") { p, c in AnyView(FolderPane(pane: p, ctx: c)) }
    m.register("search-results") { p, c in AnyView(SearchResultsPane(pane: p, ctx: c)) }
    m.register("source-title") { p, c in AnyView(SourceTitle(pane: p, ctx: c)) }
    m.register("facts") { p, c in AnyView(FactsPane(pane: p, ctx: c)) }
    m.register("wikitext") { p, c in AnyView(WikitextPane(pane: p, ctx: c)) }
    m.register("upload") { p, c in AnyView(UploadPane(pane: p, ctx: c)) }
    m.register("reply") { p, c in
        p["hidden"]?.bool == true ? AnyView(EmptyView()) : AnyView(FormView(form: p["form"] ?? .null, ctx: c))
    }
}

/// The path back through a folder's or a file's folders: a link to each.
private struct Crumbs: View {
    let crumbs: [JSON]
    let ctx: PaneContext

    var body: some View {
        HStack(spacing: 4) {
            ForEach(Array(crumbs.enumerated()), id: \.offset) { _, c in
                Followed(link: c, ctx: ctx)
                Text("/").foregroundStyle(.tertiary)
            }
        }
        .font(.callout.monospaced())
    }
}

/// The head of a source's or a raw file's page: the path back, where it is in a
/// folder, and its name.
struct SourceTitle: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let crumbs = pane["crumbs"]?.array, !crumbs.isEmpty { Crumbs(crumbs: crumbs, ctx: ctx) }
            Text(pane["title"]?.string ?? "")
                .font(.title.weight(.semibold))
                .textSelection(.enabled)
                .accessibilityAddTraits(.isHeader)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// A link of the core's ({"ref" "href" "title"}): followed through the session.
private struct Followed: View {
    let link: JSON
    let ctx: PaneContext
    var symbol: String?

    var body: some View {
        Button {
            if let href = link["href"]?.string { Task { _ = await ctx.session.follow(href) } }
        } label: {
            if let symbol {
                Label(link["title"]?.string ?? "", systemImage: symbol)
            } else {
                Text(link["title"]?.string ?? "")
            }
        }
        .buttonStyle(.plain)
        .foregroundStyle(Color.accentColor)
        .fingerSized()
    }
}

/// A folder: the path back, its name, and each thing in it, folders first.
struct FolderPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        if pane["waiting"] != nil {
            ProgressView().frame(maxWidth: .infinity)
        } else {
            VStack(alignment: .leading, spacing: 10) {
                Crumbs(crumbs: pane["crumbs"]?.array ?? [], ctx: ctx)
                Text(pane["title"]?.string ?? "").font(.title.weight(.semibold))
                let entries = pane["entries"]?.array ?? []
                if entries.isEmpty {
                    Text("empty directory").foregroundStyle(.secondary)
                } else {
                    VStack(alignment: .leading, spacing: 4) {
                        ForEach(Array(entries.enumerated()), id: \.offset) { _, e in
                            Followed(link: e, ctx: ctx, symbol: e["dir"]?.bool == true ? "folder" : "doc.text")
                        }
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

/// What a search finds: what was looked for, then a card for each hit — its title (a
/// link), where it is, how it ranked, and a stretch of it with the terms marked.
struct SearchResultsPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let head = pane["head"]?.string {
                (Text(head + " ") + Text(pane["query"]?.string ?? "").italic())
                    .font(.headline)
            }
            if let note = pane["note"]?.string {
                Text(note).font(.caption.monospaced()).foregroundStyle(.secondary)
            }
            if let empty = pane["empty"]?.string {
                Text(empty).foregroundStyle(.secondary)
            }
            let terms = (pane["terms"]?.array ?? []).compactMap(\.string)
            ForEach(Array((pane["hits"]?.array ?? []).enumerated()), id: \.offset) { _, hit in
                HitCard(hit: hit, terms: terms, ctx: ctx)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct HitCard: View {
    let hit: JSON
    let terms: [String]
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(alignment: .firstTextBaseline) {
                Followed(link: hit, ctx: ctx).font(.body.weight(.semibold))
                if let heading = hit["heading"]?.string {
                    Text("› " + heading).foregroundStyle(.secondary)
                }
                Spacer()
                Text(hit["score"]?.string ?? "").font(.caption.monospacedDigit()).foregroundStyle(.secondary)
            }
            HStack(spacing: 6) {
                Text(hit["path"]?.string ?? "")
                if let ranks = hit["ranks"]?.string, !ranks.isEmpty { Text(ranks).foregroundStyle(.tertiary) }
            }
            .font(.caption.monospaced()).foregroundStyle(.secondary)
            Text(marked(hit["text"]?.string ?? "", terms)).font(.callout)
        }
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 8).fill(.background.secondary))
        .accessibilityElement(children: .contain)
    }
}

/// The facts file (`facts.md`), drawn natively: each recorded prompt with its id
/// (matching `/facts#<id>` fragment arrival and `fact-<id>` anchors), timestamp,
/// and Markdown body.
struct FactsPane: View {
    let pane: JSON
    let ctx: PaneContext

    private struct Item: Identifiable {
        let id: String
        let fact: JSON
    }

    var body: some View {
        if pane["waiting"] != nil {
            ProgressView().frame(maxWidth: .infinity)
        } else {
            let items = (pane["facts"]?.array ?? []).enumerated().map { i, f in
                Item(id: f["id"]?.string.flatMap { $0.isEmpty ? nil : $0 } ?? "row-\(i)", fact: f)
            }
            VStack(alignment: .leading, spacing: 14) {
                Text(pane["title"]?.string ?? "Facts")
                    .font(.title.weight(.semibold))
                    .accessibilityAddTraits(.isHeader)
                if let note = pane["note"]?.string {
                    Text(note).font(.callout).foregroundStyle(.secondary)
                }
                LazyVStack(alignment: .leading, spacing: 12) {
                    ForEach(items) { item in
                        FactRow(fact: item.fact, ctx: ctx)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

private struct FactRow: View {
    let fact: JSON
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let anchor = fact["anchor"]?.string, !anchor.isEmpty {
                Color.clear.frame(height: 0).id(anchor)
            }
            HStack(spacing: 8) {
                Text(fact["cite"]?.string ?? "")
                    .fontWeight(.medium)
                Text(fact["time"]?.string ?? "")
                    .foregroundStyle(.secondary)
            }
            .font(.caption.monospaced())
            .textSelection(.enabled)
            if let doc = fact["doc"] {
                ctx.draw(["tag": "markdown", "kind": "control", "doc": doc])
                    .font(.callout)
            } else {
                Text(fact["text"]?.string ?? "")
                    .font(.callout)
                    .textSelection(.enabled)
            }
        }
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 8).fill(.background.secondary))
    }
}

/// A text with each word that holds one of the terms marked, as the browser's <mark>.
func marked(_ text: String, _ terms: [String]) -> AttributedString {
    var out = AttributedString(text)
    guard !terms.isEmpty else { return out }
    var start = text.startIndex
    while start < text.endIndex {
        guard let wordStart = text[start...].firstIndex(where: { $0.isLetter || $0.isNumber }) else { break }
        let wordEnd = text[wordStart...].firstIndex(where: { !($0.isLetter || $0.isNumber) }) ?? text.endIndex
        let word = text[wordStart..<wordEnd].lowercased()
        if terms.contains(where: { word.contains($0) }),
            let lo = AttributedString.Index(wordStart, within: out), let hi = AttributedString.Index(wordEnd, within: out)
        {
            out[lo..<hi].backgroundColor = .yellow.opacity(0.35)
            out[lo..<hi].font = .callout.weight(.semibold)
        }
        start = wordEnd
    }
    return out
}

/// A federated wiki's page: its title, where it came from and when, and its text —
/// the wikitext read as Markdown by the core, drawn as any page's is, its links
/// followed inside the same wiki.
struct WikitextPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        if pane["waiting"] != nil {
            ProgressView().frame(maxWidth: .infinity)
        } else {
            VStack(alignment: .leading, spacing: 12) {
                Text(pane["title"]?.string ?? "")
                    .font(.title.weight(.semibold))
                    .textSelection(.enabled)
                    .accessibilityAddTraits(.isHeader)
                VStack(alignment: .leading, spacing: 4) {
                    if let url = pane["url"]?.string, let address = URL(string: url), address.scheme != nil {
                        row("source") {
                            Link(url, destination: address).lineLimit(1).truncationMode(.middle)
                        }
                    }
                    row("revision") { Text(pane["revision"]?.string ?? "?") }
                    row("fetched") { Text(pane["fetched"]?.string ?? "?") }
                }
                .font(.caption.monospaced())
                .padding(10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(RoundedRectangle(cornerRadius: 6).fill(.quaternary.opacity(0.5)))
                if let doc = pane["doc"] {
                    ctx.draw(["tag": "markdown", "kind": "control", "doc": doc])
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func row(_ name: String, @ViewBuilder _ value: () -> some View) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Text(name).foregroundStyle(.secondary)
            value().textSelection(.enabled)
        }
    }
}

/// Where sources are given for ingest: its button asks for the files with the
/// port's own chooser (the browser's drop target has no counterpart here), and what
/// is chosen is uploaded as the bar's "Upload for Ingest" uploads it — the name and
/// the note asked for in a sheet.
struct UploadPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Choose files to file under raw/ and queue for ingest. Their name and a note are asked for next.")
                .font(.callout)
                .foregroundStyle(.secondary)
            if let upload = pane["upload"] {
                GadgetView(upload, label: "Choose Files…", ctx: ctx)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
