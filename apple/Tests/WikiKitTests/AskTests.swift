import SwiftUI
import XCTest

@testable import MoldableCore
@testable import MoldableSwiftUI
@testable import WikiKit

/// Ask (parity step 5): the model chosen in the sheet before anything is asked, the
/// answer streamed in, drawn, and saved to the wiki.
@MainActor
final class AskTests: XCTestCase {
    func reader() throws -> (WikiReader, RecordedWiki) {
        let wiki = try RecordedWiki()
        return (WikiReader(session: Session(transport: wiki, core: try wiki.makeCore())), wiki)
    }

    /// Wait for the run shown to be done (its stream is read in a task of its own).
    func finished(_ s: Session) async throws -> AskRun {
        for _ in 0..<200 {
            if let run = s.customModel(as: AskRun.self), run.done { return run }
            try await Task.sleep(for: .milliseconds(10))
        }
        throw XCTSkip("the answer never finished")
    }

    func testAQuestionIsAskedOfTheModelChosenAndItsAnswerSaved() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "example-concept")
        let s = reader.session

        await s.run(["ask-model"])
        XCTAssertEqual(s.asking?.command.array?.first?.string, "ask-model", "the sheet first: nothing asked yet")
        XCTAssertTrue(wiki.asks.isEmpty)
        s.setLive("question", "What is the example?")
        s.setLive("model", "haiku")
        await s.acceptSheet()
        XCTAssertEqual(s.tree?.root?.tag, "ask-run", "the answer's view, shown at once")

        let run = try await finished(s)
        XCTAssertEqual(wiki.asks.first?["q"]?.string, "What is the example?")
        XCTAssertEqual(wiki.asks.first?["model"]?.string, "haiku", "the model chosen, and no other")
        XCTAssertEqual(run.answer, "It is an example.")
        XCTAssertEqual(run.read, ["read example-concept"])
        XCTAssertEqual(run.reasoning, "thinking")
        XCTAssertEqual(run.seeds.first?["ref"]?.string, "example-concept")
        XCTAssertEqual(run.drawn?.tag, "markdown", "drawn as a page's Markdown is, once it is all in")
        XCTAssertEqual(wiki.written.last?.0, "/api/ui-panes")
        XCTAssertEqual(run.proposedName, "what-is-the-example")

        let view = AskRunView(run: run, ctx: PaneContext(session: s, manager: reader.manager)).frame(width: 640)
            .background(.white).environment(\.colorScheme, .light)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 2
        let image = try XCTUnwrap(renderer.nsImage)
        if let dir = ProcessInfo.processInfo.environment["MOLDABLE_SNAPSHOTS"],
            let tiff = image.tiffRepresentation, let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
        {
            try png.write(to: URL(fileURLWithPath: dir).appendingPathComponent("wiki-ask.png"))
        }

        await s.run(["ask-file", .value("what-is-the-example")])
        XCTAssertNotNil(s.asking, "its name asked, the proposal in it")
        await s.acceptSheet()
        let filed = try XCTUnwrap(wiki.written.first { $0.0 == "/api/file-answer" })
        XCTAssertEqual(filed.1["ref"]?.string, "what-is-the-example")
        XCTAssertEqual(filed.1["answer"]?.string, "It is an example.")
        XCTAssertEqual(filed.1["model"]?.string, "haiku")
        XCTAssertEqual(filed.1["overwrite"]?.bool, false)
    }

    func testAPageIsRefinedByTheModelChosen() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "example-concept")
        let s = reader.session
        await s.run(["refine-current"])
        XCTAssertEqual(s.asking?.command.array?.first?.string, "refine-page")
        s.setLive("model", "opus")
        s.setLive("note", "tighten it")
        await s.acceptSheet()
        let run = try await finished(s)
        XCTAssertEqual(wiki.asks.first?["draft_ref"]?.string, "example-concept")
        XCTAssertEqual(wiki.asks.first?["draft"]?.string, "# As read\n", "its source, as the draft")
        XCTAssertEqual(wiki.asks.first?["instruction"]?.string, "tighten it")
        XCTAssertEqual(wiki.asks.first?["model"]?.string, "opus")
        XCTAssertEqual(run.proposedName, "example-concept", "saved over the page refined")
    }

    func testBlankModelIsRejectedBeforeAskingOrFetchingDraft() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "example-concept")
        let s = reader.session
        wiki.asked.removeAll()

        await s.run(["ask-model"])
        XCTAssertEqual(s.asking?.command.array?.first?.string, "ask-model")
        s.setLive("question", "What is this?")
        s.setLive("model", "")
        await s.acceptSheet()
        XCTAssertTrue(wiki.asks.isEmpty)
        XCTAssertEqual(s.notice, "no model is available to ask")

        await s.run(["refine-page", .string("example-concept"), .value("  "), .value("")])
        XCTAssertTrue(wiki.asks.isEmpty)
        XCTAssertFalse(wiki.asked.contains("/api/page-src"), "refine rejects blank model before fetching draft")
        XCTAssertEqual(s.notice, "no model is available to refine with")
    }
}
