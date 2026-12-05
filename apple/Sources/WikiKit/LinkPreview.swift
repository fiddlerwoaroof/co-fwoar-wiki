import MoldableCore
import MoldableSwiftUI
import SwiftUI

// Link previews (parity step 5): where the pointer rests on a link to a page of the
// wiki, a card of it — its kind, category and date, its title, its summary in the
// catalog, its opening paragraphs — as the browser's link cards show. The card is the
// UI `preview` (ui/preview.edn), drawn by the server as a pane tree. Only the wiki's
// own pages that exist preview, as in the browser; a tap still follows the link.

@MainActor
func registerLinkPreviews(_ m: FrameManager) {
    m.preview = { presentation, ctx in
        guard presentation["ns"]?.string == "wiki", presentation["missing"]?.bool != true,
            let ref = presentation["object"]?.string
        else { return nil }
        return AnyView(LinkPreview(ref: ref, ctx: ctx))
    }
    m.register("link-preview") { p, c in AnyView(LinkPreviewCard(pane: p, ctx: c)) }
}

/// A page's card, asked for when it is shown.
struct LinkPreview: View {
    let ref: String
    let ctx: PaneContext
    @State private var root: JSON?

    var body: some View {
        Group {
            if let root {
                ctx.draw(root)
            } else {
                ProgressView().controlSize(.small).padding()
            }
        }
        // a card's width, or the screen's where that is narrower (a phone)
        .frame(idealWidth: 420, maxWidth: 420)
        .frame(maxHeight: 360)
        .task(id: ref) {
            root = try? await ctx.session.panes("preview", state: ["page": .string(ref)]).root
        }
    }
}

/// The card itself, scrolled where it is long.
struct LinkPreviewCard: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        ScrollView { LinkPreviewBody(pane: pane, ctx: ctx) }
    }
}

/// What the `link-preview` pane carries, drawn.
struct LinkPreviewBody: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            let meta = (pane["meta"]?.array ?? []).compactMap(\.string)
            if !meta.isEmpty {
                Text(meta.joined(separator: " · ")).font(.caption.monospaced()).foregroundStyle(.secondary)
            }
            Text(pane["title"]?.string ?? "").font(.headline)
            if let summary = pane["summary"]?.string {
                Text(summary).font(.callout).foregroundStyle(.secondary)
            }
            if let doc = pane["doc"] {
                ctx.draw(["tag": "markdown", "kind": "control", "doc": doc]).font(.callout)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
