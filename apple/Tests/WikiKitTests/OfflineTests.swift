import MoldableCore
import XCTest

@testable import WikiKit

/// A server that never answers: every request fails as an unreachable one does.
struct Unreachable: HTTPExchange {
    struct Down: Error {}
    func send(_ request: URLRequest) async throws -> (status: Int, body: Data) { throw Down() }
    func lines(_ request: URLRequest) async throws -> (status: Int, lines: AsyncThrowingStream<String, Error>) {
        throw Down()
    }
}

/// Reading offline: a page drawn on the device by the wiki's core (wiki-core.js) from the
/// copy WikiKit keeps, the server out of reach — the tree the server drew over the same
/// copy (Fixtures/offline-copy.json, written by `clojure -M:test -m wiki.native-fixtures`).
@MainActor
final class OfflineTests: XCTestCase {
    var directory: URL!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("wiki-offline-\(UUID().uuidString)")
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: directory)
    }

    func fixture() throws -> JSON {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "Fixtures", withExtension: nil))
        return try JSON.parse(Data(contentsOf: url.appendingPathComponent("offline-copy.json")))
    }

    /// An offline copy, as WikiKit keeps one, filled from the fixture (`texts`: whether
    /// the pages' texts are kept).
    func copy(_ f: JSON, texts: Bool = true) throws -> OfflineCache {
        let cache = OfflineCache(directory: directory)
        try cache.saveSnapshot(try XCTUnwrap(f["snapshot"]).serialized)
        try cache.saveLibrary(try XCTUnwrap(f["library"]?.object).compactMapValues(\.string))
        for (name, source) in f["documents"]?.object ?? [:] { try cache.saveSource(name, try XCTUnwrap(source.string)) }
        try cache.keep("wiki", "namespaces.json", try XCTUnwrap(f["namespaces"]?.string))
        if texts {
            WikiReader.keepTexts(of: PaneTree(["texts": try XCTUnwrap(f["texts"])]), in: cache)
        }
        return cache
    }

    func reader(_ cache: OfflineCache) throws -> WikiReader {
        let transport = HTTPTransport(base: URL(string: "http://wiki.invalid")!, exchange: Unreachable())
        return WikiReader(session: try XCTUnwrap(WikiReader.session(transport, cache: cache)))
    }

    func testAPageIsDrawnFromTheCopyAsTheServerDrewIt() async throws {
        let f = try fixture()
        let reader = try reader(try copy(f))
        XCTAssertTrue(reader.session.hasGraph, "the copy's graph is loaded")
        for ref in ["example-concept", "example-author"] {
            await reader.open(ref, from: reader.session)
            let s = reader.session
            XCTAssertTrue(s.offline, "drawn from the copy: \(s.notice ?? "")")
            let expected = PaneTree(try XCTUnwrap(f["expected"]?["page \(ref)"]))
            XCTAssertEqual(s.tree?.title, expected.title)
            XCTAssertEqual(s.tree?.root, expected.root, "the page \(ref) as the server drew it")
            XCTAssertEqual(s.tree?.table, expected.table)
        }
    }

    func testALinksPreviewIsDrawnFromTheCopy() async throws {
        let f = try fixture()
        let reader = try reader(try copy(f))
        let card = try await reader.session.panes("preview", state: ["page": "example-concept"])
        XCTAssertEqual(card.root, PaneTree(try XCTUnwrap(f["expected"]?["preview example-concept"])).root)
    }

    func testAPageNeverReadIsDrawnWithoutItsText() async throws {
        let f = try fixture()
        let reader = try reader(try copy(f, texts: false))
        await reader.open("example-concept", from: reader.session)
        XCTAssertTrue(reader.session.offline)
        XCTAssertNotNil(reader.session.tree?.root, "the page's place in the graph is still drawn")
        XCTAssertNotEqual(
            reader.session.tree?.root, PaneTree(try XCTUnwrap(f["expected"]?["page example-concept"])).root,
            "but not its text")
    }

    /// Each tree the server sends comes with the texts it was drawn from, and they are
    /// kept; the tree is asked for with texts=1.
    func testTheTextsATreeCameWithAreKept() throws {
        let cache = OfflineCache(directory: directory)
        WikiReader.keepTexts(of: PaneTree(["root": [:], "texts": ["source:a/b.md": "# B\n"]]), in: cache)
        XCTAssertEqual(cache.kept("texts", "source:a/b.md"), "# B\n", "a ref with a slash is one file")
        XCTAssertNil(cache.kept("texts", "nothing"))
        let reader = try reader(cache)
        let transport = try XCTUnwrap(reader.session.transport as? HTTPTransport)
        XCTAssertEqual(transport.panesQuery, [URLQueryItem(name: "texts", value: "1")])
    }

    /// A page's text held already is named by its version with the tree asked for, so the
    /// server leaves it out; a page whose text is not held is asked for plainly.
    func testATextHeldIsNamedByItsVersion() throws {
        XCTAssertEqual(WikiReader.textVersion("alpha"), "8ed3f6ad685b959e", "the server's text-version")
        let cache = OfflineCache(directory: directory)
        try cache.keep("texts", "iroh", "alpha")
        let transport = try XCTUnwrap(try reader(cache).session.transport as? HTTPTransport)
        let asking = try XCTUnwrap(transport.panesQueryFor)
        XCTAssertEqual(asking("page", ["page": "iroh"]), [URLQueryItem(name: "texts-held", value: "iroh:8ed3f6ad685b959e")])
        XCTAssertEqual(asking("page", ["page": "elsewhere"]), [])
        XCTAssertEqual(asking("graph", [:]), [])
    }
}
