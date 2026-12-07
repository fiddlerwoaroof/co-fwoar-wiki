import AppKit
import SwiftUI
import XCTest

@testable import MoldableCore
@testable import MoldableSwiftUI
@testable import WikiKit

/// The wiki's math drawn natively: KaTeX in the wiki's core reads the TeX, the framework
/// lays out the MathML, and a formula is a figure in its paragraph or on its own line.
@MainActor
final class MathTests: XCTestCase {
    func reader() throws -> WikiReader {
        let wiki = try RecordedWiki()
        return WikiReader(session: Session(transport: wiki, core: try wiki.makeCore()))
    }

    func testAFormulaIsAFigureInItsParagraph() throws {
        let reader = try reader()
        let ctx = PaneContext(session: reader.session, manager: reader.manager)
        let mctx = MarkdownContext(pane: ctx, extensions: reader.manager.markdown, notes: [:])
        let math: JSON = ["math", [:], "x^2"]
        let run = mctx.inline(math)
        let figure = try XCTUnwrap(run.runs.first?.attributes[InlineFigureAttribute.self], "a figure, not its TeX")
        XCTAssertEqual(String(run.characters), "x^2", "its words are its source")
        XCTAssertGreaterThan(figure.width, 8)

        // a fraction stands taller than a letter, and reaches below the baseline
        let frac: JSON = ["math", [:], "\\frac{a}{b}"]
        let fraction = try XCTUnwrap(mctx.inline(frac).runs.first?.attributes[InlineFigureAttribute.self])
        XCTAssertGreaterThan(fraction.height, figure.height)
        XCTAssertGreaterThan(fraction.descent, figure.descent)

        // what KaTeX cannot read is drawn as the framework draws math: its TeX
        let unreadable: JSON = ["math", [:], "\\frac{"]
        let broken = mctx.inline(unreadable)
        XCTAssertNil(broken.runs.first?.attributes[InlineFigureAttribute.self])
        XCTAssertEqual(String(broken.characters), "\\frac{")
    }

    func testFormulasAreDrawn() throws {
        let reader = try reader()
        let ctx = PaneContext(session: reader.session, manager: reader.manager)
        let mctx = MarkdownContext(pane: ctx, extensions: reader.manager.markdown, notes: [:])
        let p: (String, String) -> JSON = { before, tex in ["p", [:], .string(before), ["math", [:], .string(tex)], " and so on."] }
        let nodes: [JSON] = [
            p("Attention weights are ", "\\alpha_{ij} = \\frac{\\exp(e_{ij})}{\\sum_k \\exp(e_{ik})}"),
            p("A root ", "\\sqrt{d_k}"), p("a set ", "x \\in \\mathbb{R}^n"),
            p("an accent ", "\\hat{y} \\cdot \\vec{v} + \\bar{x}"), p("a judgement ", "\\Gamma \\vdash e : \\tau"),
            ["math-block", [:], "\\operatorname{Attention}(Q,K,V) = \\operatorname{softmax}\\left(\\frac{QK^\\top}{\\sqrt{d_k}}\\right)V"],
            ["math-block", [:], "\\int_0^\\infty e^{-x^2}\\,dx = \\frac{\\sqrt{\\pi}}{2} \\qquad \\sum_{i=1}^{n} i = \\frac{n(n+1)}{2}"],
            ["math-block", [:], "\\begin{aligned} f(x) &= (x+1)^2 \\\\ &= x^2 + 2x + 1 \\end{aligned}"],
        ]
        for (scheme, name) in [(ColorScheme.light, "math"), (.dark, "math-dark")] {
            let view = mctx.blocks(nodes).padding().frame(width: 520)
                .background(scheme == .light ? Color.white : Color.black).environment(\.colorScheme, scheme)
            let renderer = ImageRenderer(content: view)
            renderer.scale = 2
            let image = try XCTUnwrap(renderer.nsImage)
            XCTAssertGreaterThan(image.size.height, 300)
            if let dir = ProcessInfo.processInfo.environment["MOLDABLE_SNAPSHOTS"],
                let tiff = image.tiffRepresentation, let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
            {
                try png.write(to: URL(fileURLWithPath: dir).appendingPathComponent("\(name).png"))
            }
        }
    }
}
