import MoldableCore
import MoldableSwiftUI
import Observation
import SwiftUI

// The graph explorer natively (parity step 5): a Datalog query written out, run against
// the wiki's graph (`GET /api/graph?fn=cells`: an entity comes as its presentation), its
// result a table or a graph — the browser's /graph, whose script draws it there. Opened
// at /graph (`show-graph`, the presets offered) or with a query to explore (`explore`,
// as the graph panel's "explore neighbourhood" issues it).

/// A query being explored, and what it gave.
@MainActor @Observable
public final class Explorer {
    public var query: String
    public var input: String
    public var asGraph: Bool
    public internal(set) var columns: [String] = []
    public internal(set) var rows: [[JSON]] = []
    public internal(set) var error: String?
    public internal(set) var running = false
    public internal(set) var presets: [JSON] = []

    init(query: String = "", input: String = "", asGraph: Bool = true) {
        self.query = query
        self.input = input
        self.asGraph = asGraph
    }

    /// Run the query as written, with its input (if it takes one).
    func run(_ transport: Transport) async {
        running = true
        defer { running = false }
        let args: JSON = [.string(query), .array(input.isEmpty ? [] : [.string(input)])]
        do {
            let out = try await transport.read(
                "/api/graph", [URLQueryItem(name: "fn", value: "cells"), URLQueryItem(name: "args", value: args.serialized)])
            let result = out["result"]
            columns = (result?["columns"]?.array ?? []).compactMap(\.string)
            rows = (result?["rows"]?.array ?? []).map { $0.array ?? [] }
            error = nil
        } catch {
            self.error = plainly(error)
            rows = []
        }
    }

    /// The result as a graph: each entity a node (the input's first), a row's entities
    /// joined in order, labelled with the plain value between them (an attribute).
    var graph: (nodes: [JSON], edges: [JSON]) {
        var nodes: [JSON] = []
        var index: [String: Int] = [:]
        func node(_ cell: JSON) -> Int? {
            guard cell.isPresentation, let key = cell["eid"].map({ $0.serialized }) ?? cell["object"]?.string else { return nil }
            if let i = index[key] { return i }
            index[key] = nodes.count
            nodes.append(cell)
            return nodes.count - 1
        }
        if !input.isEmpty, let first = rows.lazy.flatMap({ $0 }).first(where: { $0["object"]?.string == input }) {
            _ = node(first)
        }
        var edges: [JSON] = []
        var seen: Set<String> = []
        for row in rows {
            var last: Int?
            var label = ""
            for cell in row {
                if let i = node(cell) {
                    if let from = last, from != i, seen.insert("\(from) \(i) \(label)").inserted {
                        edges.append(["from": .number(Double(from)), "to": .number(Double(i)), "label": .string(label)])
                    }
                    last = i
                    label = ""
                } else if let text = cell.string {
                    label = text
                }
            }
        }
        return (nodes, edges)
    }
}

extension WikiReader {
    func registerExplorer() {
        // /graph: the explorer, its examples offered; with a query in the address
        // (/graph?q=…&in=…, as the browser writes it), that query run
        session.handle("show-graph") { [weak self] s, _ in
            // (drawn as the browser draws an address's query: a table unless view=graph)
            let q = s.query["q"] ?? ""
            let explorer =
                q.isEmpty ? Explorer() : Explorer(query: q, input: s.query["in"] ?? "", asGraph: s.query["view"] == "graph")
            self?.explore(explorer)
            if !q.isEmpty { await explorer.run(s.transport) }
            if let out = try? await s.transport.read("/api/graph", [URLQueryItem(name: "fn", value: "presets")]) {
                explorer.presets = out["result"]?.array ?? []
            }
            return true
        }
        // the framework's `:moldable/explore` of one object (a presentation): its
        // neighbourhood as the wiki explores it (the core's `explore-object`)
        session.handle("moldable/explore") { [weak self] s, arg in
            guard let ref = arg?["object"]?.string ?? arg?.string, !ref.isEmpty else { return false }
            guard let found = s.offered("explore-object", [ref]).flatMap({ try? JSON.parse(Data($0.utf8)) }),
                let query = found["query"]?.string
            else {
                s.say("There's nothing about \(ref) in this wiki's graph to explore.")
                return false
            }
            let input = found["inputs"]?.array?.first?.text ?? ref
            let explorer = Explorer(query: query, input: input)
            self?.explore(explorer)
            await explorer.run(s.transport)
            return true
        }
        // the wiki's `:wiki/explore-query`: a Datalog query and its input, from the graph panel
        session.handle(arguments: "wiki/explore-query") { [weak self] s, args in
            let query = WikiReader.plain(args.first)
            let input = WikiReader.plain(args.dropFirst().first)
            let explorer = Explorer(query: query, input: input)
            self?.explore(explorer)
            await explorer.run(s.transport)
            return true
        }
    }

    func explore(_ explorer: Explorer) {
        session.present(
            PaneTree([
                "title": "Graph", "root": ["tag": "graph-explorer", "kind": "control"],
            ]),
            model: explorer
        )
    }
}

@MainActor
func registerExplorerPanes(_ m: FrameManager) {
    m.register("graph-explorer") { _, c in
        AnyView(
            Group {
                if let e = c.session.customModel(as: Explorer.self) {
                    ExplorerView(explorer: e, ctx: c)
                } else {
                    Text("Nothing is being explored.").foregroundStyle(.secondary)
                }
            })
    }
}

struct ExplorerView: View {
    @Bindable var explorer: Explorer
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("Graph explorer").font(.title2.weight(.semibold))
                Spacer()
                if !explorer.presets.isEmpty {
                    Menu("Examples") {
                        ForEach(Array(explorer.presets.enumerated()), id: \.offset) { _, preset in
                            Button(preset["name"]?.string ?? "") {
                                explorer.query = preset["q"]?.string ?? ""
                                explorer.input = ""
                                Task { await explorer.run(ctx.session.transport) }
                            }
                        }
                    }
                    .fixedSize()
                }
            }
            TextEditor(text: $explorer.query)
                .font(.callout.monospaced())
                .frame(minHeight: 110, maxHeight: 200)
                .overlay(RoundedRectangle(cornerRadius: 6).stroke(.separator))
                .accessibilityLabel("the query")
            let input = TextField("input (a page's ref, for ?page)", text: $explorer.input)
                .textFieldStyle(.roundedBorder).font(.callout.monospaced())
            let show = Picker("Show", selection: $explorer.asGraph) {
                Text("Graph").tag(true)
                Text("Table").tag(false)
            }
            .pickerStyle(.segmented).fixedSize()
            let run = Button("Run") { Task { await explorer.run(ctx.session.transport) } }
                .buttonStyle(.borderedProminent)
                .keyboardShortcut(.return, modifiers: .command)
                .disabled(explorer.running || explorer.query.isEmpty)
            // on one line where it fits; on a phone the field on a line of its own
            ViewThatFits(in: .horizontal) {
                HStack {
                    input.frame(minWidth: 220); show; run
                }
                VStack(alignment: .leading) {
                    input
                    HStack {
                        show; Spacer(); run
                    }
                }
            }
            if let error = explorer.error {
                Label(error, systemImage: "xmark.octagon").foregroundStyle(.red).font(.callout)
            } else if explorer.running {
                ProgressView().controlSize(.small)
            } else if !explorer.columns.isEmpty {
                Text("\(explorer.rows.count) rows").font(.caption.monospaced()).foregroundStyle(.secondary)
                if explorer.asGraph {
                    let g = explorer.graph
                    if g.nodes.count > 1 {
                        NeighbourhoodView(nodes: g.nodes, edges: g.edges, ctx: ctx).frame(minHeight: 420)
                    } else {
                        Text("No entities to draw: shown as a table.").font(.callout).foregroundStyle(.secondary)
                        ResultTable(explorer: explorer, ctx: ctx)
                    }
                } else {
                    ResultTable(explorer: explorer, ctx: ctx)
                }
            }
        }
        .padding()
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// The result row by row: an entity presented, a value as itself.
private struct ResultTable: View {
    let explorer: Explorer
    let ctx: PaneContext

    var body: some View {
        // wider than the screen scrolls sideways, as a table does, rather than crushing its columns
        ScrollView(.horizontal) { grid }
    }

    var grid: some View {
        Grid(alignment: .leadingFirstTextBaseline, horizontalSpacing: 16, verticalSpacing: 4) {
            GridRow {
                ForEach(explorer.columns, id: \.self) { c in
                    Text(c).font(.caption.monospaced()).foregroundStyle(.secondary)
                }
            }
            Divider()
            ForEach(Array(explorer.rows.prefix(500).enumerated()), id: \.offset) { _, row in
                GridRow {
                    ForEach(Array(row.enumerated()), id: \.offset) { _, cell in
                        if cell.isPresentation {
                            PresentationView(cell, ctx: ctx)
                        } else {
                            Text(cell.string ?? cell.serialized).font(.callout).textSelection(.enabled)
                        }
                    }
                }
            }
        }
    }
}
