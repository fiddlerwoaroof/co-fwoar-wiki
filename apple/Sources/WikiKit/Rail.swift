import MoldableCore
import MoldableSwiftUI
import SwiftUI

// A page's rail and panels drawn natively (ui/page.edn's :contents, :note-index,
// :margin-notes, :backlinks): each pane carries its rows as data, with the command a
// click on a row issues, run through the one loop as the browser's gadgets are. The
// rail itself is the frame's complementary part, which the port draws beside the page
// (the window's inspector).

@MainActor
func registerRail(_ m: FrameManager) {
    m.register("contents") { p, c in AnyView(ContentsPane(pane: p, ctx: c)) }
    m.register("note-index") { p, c in AnyView(NoteIndexPane(pane: p, ctx: c)) }
    m.register("margin-notes") { p, c in AnyView(MarginNotesPane(pane: p, ctx: c)) }
    m.register("backlinks") { p, c in AnyView(BacklinksPane(pane: p, ctx: c)) }
}

/// A label over a part of the rail, with how many where that is said.
private struct RailLabel: View {
    let title: String
    var count: Int?
    var body: some View {
        HStack(spacing: 6) {
            Text(title)
            if let count { Text("\(count)").monospacedDigit().foregroundStyle(.tertiary) }
        }
        .font(.caption.smallCaps())
        .foregroundStyle(.secondary)
        .accessibilityAddTraits(.isHeader)
    }
}

/// The heading index: a row per heading, indented by its level, the one being read
/// marked (`Session.reading`, where the pane follows the reading); a click goes to it.
struct ContentsPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        let headings = pane["headings"]?.array ?? []
        if !headings.isEmpty {
            let reading = pane["follows"] == nil ? nil : ctx.session.reading
            VStack(alignment: .leading, spacing: 4) {
                RailLabel(title: "On this page")
                ForEach(Array(headings.enumerated()), id: \.offset) { _, heading in
                    let id = heading["id"]?.string ?? ""
                    let level = Int(heading["level"]?.number ?? 2)
                    let here = id == reading
                    Button {
                        if let command = heading["command"] { ctx.run(command) }
                    } label: {
                        Text(heading["text"]?.string ?? id)
                            .font(.callout.weight(here ? .semibold : .regular))
                            .foregroundStyle(here ? AnyShapeStyle(.tint) : AnyShapeStyle(.primary))
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.leading, CGFloat(max(0, level - 2)) * 12)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .fingerSized(alignment: .leading)
                    .accessibilityAddTraits(here ? .isSelected : [])
                }
            }
        }
    }
}

/// The index of a page's notes and highlights: a glyph by kind, the text it marks; a
/// click brings the note to attention.
struct NoteIndexPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        let notes = pane["notes"]?.array ?? []
        if !notes.isEmpty {
            VStack(alignment: .leading, spacing: 4) {
                RailLabel(title: "Notes", count: notes.count)
                ForEach(Array(notes.enumerated()), id: \.offset) { _, note in
                    Button {
                        if let command = note["command"] { ctx.run(command) }
                    } label: {
                        Label {
                            Text(note["text"]?.string ?? "").lineLimit(2)
                        } icon: {
                            Image(systemName: NoteGlyph.symbol(note))
                        }
                        .font(.callout)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .fingerSized(alignment: .leading)
                }
            }
        }
    }
}

/// A note's glyph: a quote not found, a highlight, a note.
enum NoteGlyph {
    static func symbol(_ note: JSON) -> String {
        if note["orphan"]?.bool == true { return "exclamationmark.triangle" }
        return note["kind"]?.string == "highlight" ? "highlighter" : "pencil"
    }
}

/// A page's notes as cards: its kind, the note drawn as any Markdown is. Each card is
/// where `focus-note` points (`ann:<id>`); a click on it issues its command.
struct MarginNotesPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        let notes = pane["notes"]?.array ?? []
        if !notes.isEmpty {
            VStack(alignment: .leading, spacing: 10) {
                ForEach(Array(notes.enumerated()), id: \.offset) { _, note in
                    let id = note["id"]?.string ?? ""
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Label(
                                note["orphan"]?.bool == true ? "quote not found on this page" : (note["kind"]?.string ?? "note"),
                                systemImage: NoteGlyph.symbol(note)
                            )
                            .font(.caption.smallCaps())
                            .foregroundStyle(.secondary)
                            Spacer()
                            NoteTools(note: note, ctx: ctx)
                        }
                        if note["missing"]?.bool == true {
                            Text("annotation file missing").italic().foregroundStyle(.secondary)
                        } else if let doc = note["doc"] {
                            ctx.draw(["tag": "markdown", "kind": "control", "doc": doc])
                        }
                    }
                    .padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
                    .id("ann:" + id)
                    .accessibilityElement(children: .contain)
                }
            }
        }
    }
}

/// A card's tools, visible (a finger has no hover): the passage it marks shown, and the
/// note's own (rewrite, trash), each issuing its command.
struct NoteTools: View {
    let note: JSON
    let ctx: PaneContext

    var body: some View {
        HStack(spacing: 2) {
            if note["orphan"]?.bool != true, let command = note["command"] {
                tool("show the passage", "text.magnifyingglass", command)
            }
            ForEach(Array((note["tools"]?.array ?? []).enumerated()), id: \.offset) { _, t in
                if let command = t["command"] {
                    tool(t["label"]?.string ?? "", t["symbol"]?.string ?? "ellipsis", command)
                }
            }
        }
        .buttonStyle(.plain)
        .foregroundStyle(.secondary)
        .imageScale(.medium)
    }

    func tool(_ label: String, _ symbol: String, _ command: JSON) -> some View {
        Button {
            ctx.run(command)
        } label: {
            Label(label, systemImage: symbol).labelStyle(.iconOnly)
        }
        .help(label)
        .fingerSized()
    }
}

/// The pages that cite this one, each a presentation of the page (its own gestures and
/// menu).
struct BacklinksPane: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        let pages = pane["pages"]?.array ?? []
        if !pages.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                Divider()
                RailLabel(title: "cited by")
                ForEach(Array(pages.enumerated()), id: \.offset) { _, page in
                    PresentationView(page, ctx: ctx)
                }
            }
        }
    }
}
