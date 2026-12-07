import SwiftUI
import XCTest

@testable import MoldableCore
@testable import MoldableSwiftUI
@testable import WikiKit

/// The graph natively (parity step 5): a page's place in the graph under it, its
/// neighbourhood laid out here, and the explorer.
@MainActor
final class GraphTests: XCTestCase {
    func testANeighbourhoodIsLaidOutTheSameWayEveryTime() {
        let edges = [(0, 1), (0, 2), (0, 3), (1, 2), (3, 4)]
        let p = NeighbourhoodLayout.positions(count: 5, edges: edges)
        XCTAssertEqual(p, NeighbourhoodLayout.positions(count: 5, edges: edges), "deterministic")
        XCTAssertEqual(p[0], CGPoint(x: 0.5, y: 0.5), "the page at the centre")
        XCTAssertTrue(p.allSatisfy { (0...1).contains($0.x) && (0...1).contains($0.y) })
        for i in 0..<5 {
            for j in (i + 1)..<5 {
                XCTAssertGreaterThan(hypot(p[i].x - p[j].x, p[i].y - p[j].y), 0.05, "nodes \(i) and \(j) apart")
            }
        }
        let chipLeft = NeighbourhoodLayout.chipLayout(unit: CGPoint(x: 0, y: 0.5), in: CGSize(width: 320, height: 200))
        let chipRight = NeighbourhoodLayout.chipLayout(unit: CGPoint(x: 1, y: 0.5), in: CGSize(width: 320, height: 200))
        XCTAssertGreaterThanOrEqual(chipLeft.point.x - chipLeft.maxLabelWidth / 2, 8)
        XCTAssertLessThanOrEqual(chipRight.point.x + chipRight.maxLabelWidth / 2, 312)
    }

    func testThePagesPlaceInTheGraphIsDrawnAndExplored() async throws {
        let wiki = try RecordedWiki()
        let reader = WikiReader(session: Session(transport: wiki, core: try wiki.makeCore()))
        await reader.start(at: "example-concept")
        let s = reader.session
        let panel = try XCTUnwrap(s.tree?.root.flatMap { first(tag: "graph-panel", in: $0) })
        XCTAssertEqual(panel["facts"]?[0]?["text"]?.string, "concept")
        XCTAssertEqual(panel["groups"]?[0]?["entities"]?[0]?["object"]?.string, "example-broader-concept", "a presentation")
        XCTAssertEqual(panel["ego"]?["nodes"]?[0]?["object"]?.string, "example-concept", "the page first")

        let view = GraphPanel(pane: panel, ctx: PaneContext(session: s, manager: reader.manager)).frame(width: 640)
            .padding().background(.white).environment(\.colorScheme, .light)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 2
        let image = try XCTUnwrap(renderer.nsImage)
        if let dir = ProcessInfo.processInfo.environment["MOLDABLE_SNAPSHOTS"],
            let tiff = image.tiffRepresentation, let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
        {
            try png.write(to: URL(fileURLWithPath: dir).appendingPathComponent("wiki-graph-panel.png"))
        }

        // "explore neighbourhood": the query and the page, run in the explorer
        await s.run(try XCTUnwrap(panel["explore"]))
        XCTAssertEqual(s.tree?.root?.tag, "graph-explorer")
        let explorer = try XCTUnwrap(s.customModel(as: Explorer.self))
        XCTAssertEqual(explorer.input, "example-concept")
        XCTAssertTrue(explorer.query.hasPrefix("[:find ?a ?rel ?b"))
        XCTAssertEqual(wiki.graphCalls.last?.0, "cells")
        XCTAssertTrue(wiki.graphCalls.last?.1.contains("example-concept") == true, "run with the page")
        XCTAssertEqual(explorer.rows.count, 3)
        let g = explorer.graph
        XCTAssertEqual(g.nodes.map { $0["object"]?.string }, ["example-concept", "example-work", "example-author"], "the input first")
        XCTAssertEqual(g.edges.count, 2, "a row repeated is one edge")
        XCTAssertEqual(g.edges.first?["label"]?.string, ":rel/about")

        // /graph: the explorer, its examples offered
        await s.follow("/graph")
        weak var weakExplorer: Explorer?
        do {
            let fresh = try XCTUnwrap(s.customModel(as: Explorer.self))
            XCTAssertTrue(fresh.query.isEmpty)
            XCTAssertEqual(fresh.presets.first?["name"]?.string, "Typed relations")
            weakExplorer = fresh
        }

        // Navigating back to a document atomically drops the custom Explorer model.
        await s.follow("/example-concept")
        XCTAssertNil(s.customModel(as: Explorer.self))
        XCTAssertNil(weakExplorer, "custom screen models are released when another screen replaces them")
    }

    private func first(tag: String, in pane: JSON) -> JSON? {
        if pane.tag == tag { return pane }
        for c in pane.children { if let f = first(tag: tag, in: c) { return f } }
        return nil
    }
}
