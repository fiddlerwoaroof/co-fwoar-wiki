import SwiftUI
import XCTest

@testable import MoldableCore
@testable import MoldableSwiftUI
@testable import WikiKit

/// Link previews (parity step 5): a card of a page of the wiki where the pointer rests on
/// a link to it, drawn from the UI `preview`.
@MainActor
final class PreviewTests: XCTestCase {
    func testOnlyTheWikisOwnPagesPreview() throws {
        let wiki = try RecordedWiki()
        let reader = WikiReader(session: Session(transport: wiki, core: try wiki.makeCore()))
        let ctx = PaneContext(session: reader.session, manager: reader.manager)
        let preview = try XCTUnwrap(reader.manager.preview)
        XCTAssertNotNil(preview(["object": "example-concept", "type": "concept", "ns": "wiki"], ctx))
        XCTAssertNil(preview(["object": "wp:Reading", "type": "page", "ns": "wp"], ctx), "a federated page does not")
        XCTAssertNil(preview(["object": "nowhere", "type": "page", "ns": "wiki", "missing": true], ctx), "nor one that is missing")
    }

    func testTheCardIsThePagesBrief() async throws {
        let wiki = try RecordedWiki()
        let reader = WikiReader(session: Session(transport: wiki, core: try wiki.makeCore()))
        let root = try await wiki.panes(name: "preview", state: ["page": "example-concept"]).root
        let pane = try XCTUnwrap(root)
        XCTAssertEqual(pane.tag, "link-preview")
        XCTAssertEqual(pane["title"]?.string, "Slow reading (an example)")
        XCTAssertEqual(pane["meta"]?.array?.first?.string, "concept")
        XCTAssertNotNil(pane["summary"]?.string)
        XCTAssertEqual(pane["doc"]?.array?.first?.string, "doc", "its opening, as a document")

        let ctx = PaneContext(session: reader.session, manager: reader.manager)
        let card = LinkPreviewBody(pane: pane, ctx: ctx).frame(width: 420)
            .background(.white).environment(\.colorScheme, .light)
        let renderer = ImageRenderer(content: card)
        renderer.scale = 2
        let image = try XCTUnwrap(renderer.nsImage)
        if let dir = ProcessInfo.processInfo.environment["MOLDABLE_SNAPSHOTS"],
            let tiff = image.tiffRepresentation, let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
        {
            try png.write(to: URL(fileURLWithPath: dir).appendingPathComponent("wiki-link-preview.png"))
        }
    }

    /// Marking a run's links for previews leaves the text as it was drawn.
    func testMarkedLinksAreDrawnAsBefore() throws {
        var text = AttributedString("Read ")
        var link = AttributedString("Example concept")
        link.link = PresentationLink.url(for: ["object": "example-concept", "type": "concept", "ns": "wiki"])
        text += link
        text += AttributedString(" slowly, and again, until the line wraps over to a second one at this width.")
        func size(_ v: some View) -> CGSize {
            ImageRenderer(content: v.frame(width: 200).fixedSize(horizontal: false, vertical: true)).nsImage?.size ?? .zero
        }
        XCTAssertEqual(size(HoverPreviewText.marked(text)), size(Text(text)))
    }
}
