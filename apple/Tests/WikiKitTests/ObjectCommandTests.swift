import MoldableCore
import XCTest

@testable import WikiKit

extension WikiTests {
    /// The framework's object commands with nowhere of their own to go: describing one
    /// shows its facts in a sheet, and exploring one opens the explorer on its
    /// neighbourhood where the graph has it (else says so, the Datalog box untouched) —
    /// neither routes anywhere.
    func testAnObjectIsDescribedAndExploredWithoutRouting() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "/example-concept")
        let at = (reader.session.address, reader.session.backList, reader.session.navigation)
        let concept: JSON = ["object": "example-concept", "title": "Example concept", "eid": 1, "type": "concept"]
        await reader.session.run(["describe", "object"], given: ["object": concept])
        XCTAssertEqual(reader.described?.object, "example-concept")
        XCTAssertEqual(reader.described?.title, "Example concept")
        XCTAssertEqual(reader.described?.root["tag"]?.string, "facts-of")
        XCTAssertTrue(wiki.asked.contains("describe"))
        await reader.session.run(["explore", "object"], given: ["object": concept])
        XCTAssertNotNil(reader.session.notice, "no graph loaded here: said, not a query of its ref")
        XCTAssertNil(Explorer.shown[ObjectIdentifier(reader.session)].map(\.query).flatMap { $0 == "example-concept" ? $0 : nil })
        XCTAssertEqual(reader.session.address, at.0)
        XCTAssertEqual(reader.session.backList, at.1)
        XCTAssertEqual(reader.session.navigation, at.2, "neither is routing")
    }
}
