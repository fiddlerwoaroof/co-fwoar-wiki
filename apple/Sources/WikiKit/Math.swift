import MoldableCore
import MoldableSwiftUI
import SwiftUI

// The wiki's math ($…$ in a paragraph, $$…$$ on its own lines), drawn natively: KaTeX,
// in the wiki's core (wiki.math, offered as `mathml`), reads the TeX as the browser
// does; the framework lays the MathML out (MathFigure). A formula KaTeX cannot read is
// drawn as the framework draws math it has no drawing for: its TeX.

@MainActor
func registerMath(_ m: FrameManager) {
    m.markdown.inline("math") { node, ctx in
        figure(node, display: false, ctx)?.run
    }
    m.markdown.block("math-block") { node, ctx in
        figure(node, display: true, ctx).map { AnyView(FigureView($0)) }
    }
}

@MainActor
private func figure(_ node: JSON, display: Bool, _ ctx: MarkdownContext) -> InlineFigure? {
    let tex = node.markdownText.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !tex.isEmpty, let mathml = ctx.pane.session.offered("mathml", [tex, display ? "block" : "inline"]) else { return nil }
    return MathFigure.figure(mathml: mathml, size: MathFigure.bodySize(for: ctx.typeSize) * (display ? 1.1 : 1))
}
