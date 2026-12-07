import MoldableCore
import MoldableSwiftUI
import SwiftUI

// The graph natively (parity step 5): a page's place in the graph under it (the
// :graph-panel pane — its facts, its typed relations as presentations, its statistics,
// its history, its neighbourhood as nodes and edges this port lays out), and the graph
// explorer (`Explorer.swift`).

@MainActor
func registerGraphPanes(_ m: FrameManager) {
    m.register("graph-panel") { p, c in AnyView(GraphPanel(pane: p, ctx: c)) }
}

/// How many of a relation's entities show before the rest fold away (as the browser's).
private let chipsShown = 10

/// What the graph says of a page; nothing where the graph has no such node.
struct GraphPanel: View {
    let pane: JSON
    let ctx: PaneContext

    var body: some View {
        if pane["stats"] != nil {
            VStack(alignment: .leading, spacing: 10) {
                Divider()
                Text("in the graph").font(.caption.smallCaps()).foregroundStyle(.secondary)
                    .accessibilityAddTraits(.isHeader)
                facts
                relations
                Text((pane["stats"]?.array ?? []).compactMap(\.string).joined(separator: " · "))
                    .font(.caption.monospaced()).foregroundStyle(.secondary)
                history
                let nodes = pane["ego"]?["nodes"]?.array ?? []
                if nodes.count > 1 {
                    NeighbourhoodView(nodes: nodes, edges: pane["ego"]?["edges"]?.array ?? [], ctx: ctx)
                        .frame(height: 300)
                }
                if let explore = pane["explore"] {
                    Button("explore neighbourhood →") { ctx.run(explore) }
                        .buttonStyle(.plain).foregroundStyle(.tint).font(.caption.monospaced()).fingerSized()
                }
            }
            .frame(maxWidth: 720, alignment: .leading)
        }
    }

    /// Its type, roles, years and aliases on one line.
    @ViewBuilder var facts: some View {
        let facts = pane["facts"]?.array ?? []
        if !facts.isEmpty {
            // wrapped where the line is narrower than they are (a phone)
            FlowLayout(spacing: 8) {
                ForEach(Array(facts.enumerated()), id: \.offset) { i, fact in
                    if i > 0 { Text("·").foregroundStyle(.tertiary) }
                    let text = Text(fact["text"]?.string ?? "")
                    switch fact["kind"]?.string {
                    case "type":
                        text.font(.caption.weight(.semibold)).padding(.horizontal, 6).padding(.vertical, 2)
                            .background(.tint.opacity(0.15), in: Capsule())
                    case "aliases": text.italic()
                    default: text
                    }
                }
            }
            .font(.callout)
        }
    }

    /// Its typed relations by label: each entity a presentation, a long group's rest folded.
    @ViewBuilder var relations: some View {
        let groups = pane["groups"]?.array ?? []
        if groups.isEmpty {
            Text("No typed relations yet — the LLM layer hasn't described this page (graph/llm/).")
                .font(.callout).foregroundStyle(.secondary)
        } else {
            Grid(alignment: .leadingFirstTextBaseline, horizontalSpacing: 12, verticalSpacing: 6) {
                ForEach(Array(groups.enumerated()), id: \.offset) { _, group in
                    GridRow {
                        Text(group["label"]?.string ?? "").font(.callout).foregroundStyle(.secondary)
                            .gridColumnAlignment(.trailing)
                        RelationChips(entities: group["entities"]?.array ?? [], ctx: ctx)
                    }
                }
            }
        }
    }

    @ViewBuilder var history: some View {
        let lines = pane["history"]?.array ?? []
        if !lines.isEmpty {
            VStack(alignment: .leading, spacing: 2) {
                ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                    let date = Text(line["date"]?.string ?? "").foregroundStyle(.secondary)
                    Text("\(date) \(line["op"]?.string ?? "") · \(line["title"]?.string ?? "")")
                        .font(.caption.monospaced())
                }
            }
        }
    }
}

/// A relation's entities, each presented; past a few the rest behind "+N more".
private struct RelationChips: View {
    let entities: [JSON]
    let ctx: PaneContext
    @State private var open = false

    var body: some View {
        let folded = entities.count > chipsShown + 2 && !open
        FlowLayout(spacing: 8) {
            ForEach(Array((folded ? Array(entities.prefix(chipsShown)) : entities).enumerated()), id: \.offset) { _, e in
                PresentationView(e, ctx: ctx)
            }
            if folded {
                Button("+\(entities.count - chipsShown) more") { open = true }
                    .buttonStyle(.plain).foregroundStyle(.tint).font(.caption.monospaced())
                    .fingerSized()
                    .accessibilityLabel("Show \(entities.count - chipsShown) more")
            }
        }
    }
}

/// Views laid out left to right, wrapping to the next line where they do not fit.
struct FlowLayout: Layout {
    var spacing: CGFloat = 8

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let rows = arrange(width: proposal.width ?? .infinity, subviews)
        let width = rows.map { $0.reduce(0) { $0 + $1.width } + spacing * CGFloat(max(0, $0.count - 1)) }.max() ?? 0
        let height = rows.map { $0.map(\.height).max() ?? 0 }.reduce(0, +) + spacing * CGFloat(max(0, rows.count - 1))
        return CGSize(width: min(width, proposal.width ?? width), height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        var i = 0
        for row in arrange(width: bounds.width, subviews) {
            var x = bounds.minX
            let height = row.map(\.height).max() ?? 0
            for size in row {
                subviews[i].place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
                x += size.width + spacing
                i += 1
            }
            y += height + spacing
        }
    }

    private func arrange(width: CGFloat, _ subviews: Subviews) -> [[CGSize]] {
        var rows: [[CGSize]] = [[]]
        var x: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x > 0, x + size.width > width {
                rows.append([])
                x = 0
            }
            rows[rows.count - 1].append(size)
            x += size.width + spacing
        }
        return rows
    }
}

/// Where a neighbourhood's nodes go: a force layout (springs along the edges, every
/// pair pushed apart), the first node — the page — held at the centre. Deterministic:
/// the same graph is laid out the same way every time. Positions are in the unit
/// square.
enum NeighbourhoodLayout {
    static func positions(count n: Int, edges: [(Int, Int)], iterations: Int = 300) -> [CGPoint] {
        guard n > 1 else { return n == 1 ? [CGPoint(x: 0.5, y: 0.5)] : [] }
        var p = (0..<n).map { i -> CGPoint in
            if i == 0 { return .zero }
            let a = Double(i) * 2.399963  // the golden angle: spread, never stacked
            let r = 0.3 + 0.7 * Double(i) / Double(n)
            return CGPoint(x: r * cos(a), y: r * sin(a))
        }
        let k = 1.6 / sqrt(Double(n))
        var t = 0.1
        for _ in 0..<iterations {
            var d = [CGPoint](repeating: .zero, count: n)
            for i in 0..<n {
                for j in (i + 1)..<n {
                    var dx = p[i].x - p[j].x
                    var dy = p[i].y - p[j].y
                    var dist = sqrt(dx * dx + dy * dy)
                    if dist < 1e-4 {
                        dx = 1e-3 * Double(i - j)
                        dy = 1e-3
                        dist = 1e-3
                    }
                    let f = k * k / dist
                    d[i].x += dx / dist * f
                    d[i].y += dy / dist * f
                    d[j].x -= dx / dist * f
                    d[j].y -= dy / dist * f
                }
            }
            for (a, b) in edges where a != b && a < n && b < n {
                let dx = p[a].x - p[b].x
                let dy = p[a].y - p[b].y
                let dist = max(sqrt(dx * dx + dy * dy), 1e-4)
                let f = dist * dist / k
                d[a].x -= dx / dist * f
                d[a].y -= dy / dist * f
                d[b].x += dx / dist * f
                d[b].y += dy / dist * f
            }
            for i in 1..<n {
                let len = max(sqrt(d[i].x * d[i].x + d[i].y * d[i].y), 1e-9)
                p[i].x += d[i].x / len * min(len, t)
                p[i].y += d[i].y / len * min(len, t)
            }
            t = max(0.002, t * 0.985)
        }
        // into the unit square, each way filled, the page still at its centre
        let wide = max(p.map { abs($0.x) }.max() ?? 1, 1e-6)
        let tall = max(p.map { abs($0.y) }.max() ?? 1, 1e-6)
        return p.map { CGPoint(x: 0.5 + 0.5 * $0.x / wide, y: 0.5 + 0.5 * $0.y / tall) }
    }

    static func chipLayout(unit: CGPoint, in size: CGSize) -> (point: CGPoint, maxLabelWidth: CGFloat) {
        let maxLabelWidth = min(160, max(76, floor((size.width - 16) * 0.42)))
        let insetX = min(max(40, maxLabelWidth * 0.5 + 8), max(8, size.width * 0.5 - 8))
        let insetY: CGFloat = min(24, max(8, size.height * 0.15))
        let x = insetX + unit.x * max(0, size.width - 2 * insetX)
        let y = insetY + unit.y * max(0, size.height - 2 * insetY)
        return (CGPoint(x: x, y: y), maxLabelWidth)
    }
}

/// A neighbourhood drawn: its edges as lines, its nodes as presentations where the
/// layout puts them (each with its translators: a tap opens it), the page set apart.
struct NeighbourhoodView: View {
    let nodes: [JSON]
    let edges: [JSON]
    let ctx: PaneContext

    var body: some View {
        let pairs = edges.compactMap { e -> (Int, Int)? in
            guard let a = e["from"]?.number, let b = e["to"]?.number else { return nil }
            return (Int(a), Int(b))
        }
        let at = NeighbourhoodLayout.positions(count: nodes.count, edges: pairs)
        GeometryReader { geo in
            let placed = at.map { NeighbourhoodLayout.chipLayout(unit: $0, in: geo.size) }
            ZStack {
                Canvas { g, _ in
                    var path = Path()
                    for (a, b) in pairs where a < placed.count && b < placed.count {
                        path.move(to: placed[a].point)
                        path.addLine(to: placed[b].point)
                    }
                    g.stroke(path, with: .color(.secondary.opacity(0.35)), lineWidth: 1)
                }
                ForEach(Array(nodes.enumerated()), id: \.offset) { i, node in
                    PresentationView(node, ctx: ctx, alignment: .center)
                        .font(i == 0 ? .callout.weight(.semibold) : .caption)
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .padding(.horizontal, 4)
                        .background(.background.opacity(0.85), in: RoundedRectangle(cornerRadius: 4))
                        .frame(maxWidth: placed[i].maxLabelWidth)
                        .position(placed[i].point)
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel("the page's neighbourhood in the graph")
    }
}
