import MoldableCore
import XCTest

@testable import WikiKit

/// A raw file drawn natively: its bytes asked of the server by the path the pane names
/// (decoded once, so the transport encodes it once), kept, and read from the copy when
/// the server is out of reach.
@MainActor
final class RawFrameTests: XCTestCase {
    /// A server holding one file, which says what it was asked for.
    final class Files: HTTPExchange, @unchecked Sendable {
        var asked: [String] = []
        var up = true
        func send(_ request: URLRequest) async throws -> (status: Int, body: Data) {
            asked.append(request.url?.absoluteString ?? "")
            guard up else { throw Unreachable.Down() }
            return (200, Data("%PDF-1.4 a file".utf8))
        }
        func lines(_ request: URLRequest) async throws -> (status: Int, lines: AsyncThrowingStream<String, Error>) {
            throw Unreachable.Down()
        }
    }

    func testAPageIsNamedAsABrowsersPDFViewerReadsIt() {
        XCTAssertEqual(pdfPage(fragment: "page=3"), 3)
        XCTAssertEqual(pdfPage(fragment: "zoom=2&page=12"), 12)
        XCTAssertNil(pdfPage(fragment: "page=0"))
        XCTAssertNil(pdfPage(fragment: "intro"))
        XCTAssertNil(pdfPage(fragment: nil))
    }

    func testAFileIsFetchedKeptAndReadAgainWithoutTheServer() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("raw-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let files = Files()
        let cache = OfflineCache(directory: dir)
        let transport = HTTPTransport(base: URL(string: "http://wiki.test")!, exchange: files)
        let session = Session(transport: transport, core: try Core(), cache: cache)

        let file = RawFile()
        await file.load("/raw/papers/A%20b.pdf", ref: "raw:papers/A b.pdf", session: session)
        XCTAssertEqual(files.asked, ["http://wiki.test/raw/papers/A%20b.pdf"], "encoded once, not twice")
        guard case .loaded(let data) = file.state else { return XCTFail("not loaded: \(file.state)") }
        XCTAssertEqual(data, Data("%PDF-1.4 a file".utf8))
        XCTAssertEqual(cache.keptData("raw", "raw:papers/A b.pdf"), data)

        files.up = false
        let again = RawFile()
        await again.load("/raw/papers/A%20b.pdf", ref: "raw:papers/A b.pdf", session: session)
        guard case .loaded(let kept) = again.state else { return XCTFail("the copy not read: \(again.state)") }
        XCTAssertEqual(kept, data)

        let never = RawFile()
        await never.load("/raw/other.pdf", ref: "raw:other.pdf", session: session)
        guard case .failed = never.state else { return XCTFail("a file never fetched, offline, is said to have failed") }
    }
}
