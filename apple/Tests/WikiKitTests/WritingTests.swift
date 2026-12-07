import SwiftUI
import XCTest

@testable import MoldableCore
@testable import MoldableSwiftUI
@testable import WikiKit

/// Writing back (parity step 4) against a recorded wiki that records what is written.
@MainActor
final class WritingTests: XCTestCase {
    func reader() throws -> (WikiReader, RecordedWiki) {
        let wiki = try RecordedWiki()
        return (WikiReader(session: Session(transport: wiki, core: try wiki.makeCore())), wiki)
    }

    /// Writing back: each command asks for what it lacks (a sheet, a yes) through the
    /// core, and its effect files what it was given by the server's route.
    func testNotesAreWrittenBackThroughTheirCommands() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "example-concept")
        let s = reader.session

        // a passage annotated: the sheet asks for the passage and the note
        await reader.mark("annotate")
        let asking = try XCTUnwrap(s.asking)
        XCTAssertEqual(asking.command.array?.first?.string, "annotate")
        s.setLive("passage", "a passage")
        s.setLive("note", "a *note*")
        await s.acceptSheet()
        XCTAssertEqual(wiki.written.last?.0, "/api/annotate")
        XCTAssertEqual(wiki.written.last?.1["page"]?.string, "example-concept")
        XCTAssertEqual(wiki.written.last?.1["text"]?.string, "a passage")
        XCTAssertEqual(wiki.written.last?.1["note"]?.string, "a *note*")
        XCTAssertEqual(wiki.written.last?.1["kind"]?.string, "annotation")

        // highlighted: a passage and no note
        await reader.mark("highlight")
        s.setLive("passage", "another")
        await s.acceptSheet()
        XCTAssertEqual(wiki.written.last?.1["kind"]?.string, "highlight")
        XCTAssertEqual(wiki.written.last?.1["note"]?.string, "")

        // a note rewritten: what it says now proposed (including a leading '='), the new text filed
        await s.run(["note-rewrite", "example-concept--a-note", .value("=as it was")])
        XCTAssertEqual(s.live["text"], "=as it was", "proposed intact without stripping leading '='")
        s.setLive("text", "=as it is")
        await s.acceptSheet()
        XCTAssertEqual(wiki.written.last?.0, "/api/edit-annotation")
        XCTAssertEqual(wiki.written.last?.1, ["id": "example-concept--a-note", "note": "=as it is"])

        // trashed: asked first, filed on yes
        let before = wiki.written.count
        await s.run(["note-trash", "example-concept--a-note"])
        XCTAssertNotNil(s.confirming)
        XCTAssertEqual(wiki.written.count, before, "nothing done before yes")
        await s.confirm()
        XCTAssertEqual(wiki.written.last?.0, "/api/trash-annotation")

        // a reply: both its arguments reach the effect, and the native reply form gadget
        // sends what its live field holds and clears it on redraw
        XCTAssertTrue(reader.manager.draws("reply"))
        XCTAssertTrue(reader.manager.draws("facts"))
        let replySend = Gadget([
            "class": "push-button", "label": "Record answer",
            "activate": ["reply", "review:40e2afa3"],
            "submit": "form:reply:review:40e2afa3/text",
        ])
        await s.run(try XCTUnwrap(replySend.sending { s.live[$0] }))
        XCTAssertEqual(s.notice, "write a reply first")
        s.setLive("form:reply:review:40e2afa3/text", "well said")
        await s.run(try XCTUnwrap(replySend.sending { s.live[$0] }))
        XCTAssertEqual(wiki.written.last?.0, "/api/reply")
        XCTAssertEqual(wiki.written.last?.1, ["object": "review:40e2afa3", "text": "well said"])
        XCTAssertNil(s.live["form:reply:review:40e2afa3/text"], "form live state resets after redraw")

        // the passage a note marks: the block it is in, scrolled to
        await s.run(["note-mark", "example-concept--a-note"])
        XCTAssertEqual(s.fragment, "mark:example-concept--a-note")
        let ctx = PaneContext(session: s, manager: reader.manager)
        let mctx = MarkdownContext(pane: ctx, extensions: reader.manager.markdown, notes: [:])
        let para: [JSON] = ["see ", ["em", [:], ["ann-open", ["id": "n1"]], "this"], ["ann-close", ["id": "n1"]]]
        XCTAssertEqual(mctx.anchors(para), ["mark:n1"])
        let rendered = mctx.inline(para)
        XCTAssertEqual(String(rendered.characters), "see  ✎this")
        let attached = ProseSource.attributedWithAttachments(rendered)
        XCTAssertEqual(
            ProseSource.passage(in: attached, range: NSRange(location: 0, length: attached.length)),
            "see this",
            "synthetic ✎ markers are excluded from passage quotes by construction"
        )
    }

    /// The page's own writing: its source edited in a sheet and saved against what it
    /// was read with, a share link made and copied, files uploaded for ingest.
    func testAPageIsEditedSharedAndUploadedTo() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "example-concept")
        let s = reader.session
        var copied: [String] = []
        WikiReader.copy = { copied.append($0) }

        await s.run(["edit-current"])
        XCTAssertEqual(s.asking?.command.array?.first?.string, "page-save")
        XCTAssertEqual(s.live["text"], "# As read\n", "the source as read, proposed")
        s.setLive("text", "# As written\n")
        await s.acceptSheet()
        XCTAssertEqual(wiki.written.last?.0, "/api/save-page")
        XCTAssertEqual(wiki.written.last?.1["text"]?.string, "# As written\n")
        XCTAssertEqual(wiki.written.last?.1["base_mtime"]?.number, 1234.5, "saved against what it was read with")
        XCTAssertEqual(wiki.written.last?.1["materialized"], ["m1"])

        await s.run(["share-current"])
        XCTAssertEqual(s.asking?.command.array?.first?.string, "share-page")
        s.setLive("depth", "1")
        s.setLive("expires", "30d")
        await s.acceptSheet()
        XCTAssertEqual(wiki.written.last?.0, "/api/share")
        XCTAssertEqual(wiki.written.last?.1["depth"]?.number, 1)
        XCTAssertEqual(wiki.written.last?.1["expires"]?.string, "30d")
        XCTAssertEqual(copied, ["https://wiki.test/s/name/"])
        XCTAssertTrue(s.notice?.contains("2 pages") == true, s.notice ?? "no notice")

        // a page's own upload button names the upload command: here it asks for the files
        XCTAssertTrue(reader.manager.draws("upload"))
        XCTAssertTrue(reader.manager.draws("wikitext"))
        XCTAssertFalse(reader.choosingFiles)
        await s.run(["upload"])
        XCTAssertTrue(reader.choosingFiles, "the port's chooser is shown")
        reader.choosingFiles = false

        let file = FileManager.default.temporaryDirectory.appendingPathComponent("notes.txt")
        try Data("some notes".utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        await reader.choose([file])
        XCTAssertEqual(s.asking?.command.array?.first?.string, "upload-files")
        s.setLive("note", "about reading")
        await s.acceptSheet()
        XCTAssertEqual(wiki.uploaded.map(\.0), ["notes.txt"])
        XCTAssertEqual(wiki.uploaded.first?.1, 10)
        XCTAssertEqual(wiki.written.last?.0, "/api/ingest")
        XCTAssertEqual(wiki.written.last?.1["note"]?.string, "about reading")
        XCTAssertTrue(reader.held.isEmpty)
    }
}
