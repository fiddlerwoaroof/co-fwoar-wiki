import MoldableCore
import XCTest

@testable import MoldableSwiftUI
@testable import WikiKit

@MainActor
final class ShellBarTests: XCTestCase {
    func testWikiBrowserBuildsCompactAndRegularBarsFromSessionState() async throws {
        let wiki = try RecordedWiki()
        let core = try wiki.makeCore()
        let reader = WikiReader(session: Session(transport: wiki, core: core))
        await reader.start(at: "/example-concept")

        let browser = WikiBrowser(reader: reader, changeWiki: {})
        XCTAssertEqual(browser.subtitle, "wiki/example-concept.md")

        let compact = browser.barItems(compact: true)
        XCTAssertEqual(compact.map(\.id), ["wiki.back", "wiki.forward", "wiki.ask", "wiki.more"])
        XCTAssertEqual(compact[0].placement, .bottom)
        XCTAssertEqual(compact[1].placement, .bottom)
        XCTAssertFalse(compact[0].enabled, "no way back at the first page")
        XCTAssertFalse(compact[1].enabled)

        let regular = browser.barItems(compact: false)
        XCTAssertEqual(
            regular.map(\.id),
            ["wiki.back", "wiki.forward", "wiki.ask", "wiki.annotate", "wiki.upload", "moldable.html", "wiki.goto"]
        )
        XCTAssertEqual(regular[0].placement, .navigation)
        XCTAssertEqual(regular[1].placement, .navigation)

        // Draw the shipped `ui/shell.edn` with the wiki's core and verify its `<aside>`
        // maps 100% into native sidebar chrome with zero fallback web panes:
        let fixtures = try XCTUnwrap(Bundle.module.url(forResource: "Fixtures", withExtension: nil))
        let offline = try JSON.parse(Data(contentsOf: fixtures.appendingPathComponent("offline-copy.json")))
        let shellCore = try wiki.makeCore()
        try shellCore.load(snapshot: try XCTUnwrap(offline["snapshot"]).serialized)
        try shellCore.setLibrary(try XCTUnwrap(offline["library"]?.object).compactMapValues(\.string))
        let shellTree = try shellCore.panes(source: wiki.shell)
        let shellRoot = try XCTUnwrap(shellTree.root)
        let aside = try XCTUnwrap(FrameParts.parts(shellRoot).aside)
        let extracted = ExtractedSidebar.extract(from: aside, manager: reader.manager)
        XCTAssertNotNil(extracted.title)
        XCTAssertNotNil(extracted.search)
        XCTAssertFalse(
            extracted.blocks.contains {
                if case .panes = $0 { return true }
                return false
            },
            "every part of ui/shell.edn's aside renders as native platform chrome"
        )
        if case .sections(let topSections)? = extracted.blocks.first, let indexItem = topSections.first?.items.first {
            XCTAssertEqual(indexItem.systemImage, "books.vertical")
            XCTAssertTrue(indexItem.matches("/"))
            XCTAssertTrue(indexItem.matches("/index"))
        } else {
            XCTFail("expected top-level destination items with SF Symbols")
        }

        await reader.session.follow("/example-author")
        XCTAssertTrue(browser.barItems(compact: true)[0].enabled)
        await reader.session.goBack()
        XCTAssertTrue(browser.barItems(compact: true)[1].enabled)

        await reader.session.follow("/ui")
        let galleryRegular = browser.barItems(compact: false)
        XCTAssertFalse(galleryRegular.map(\.id).contains("wiki.annotate"), "UIs gallery is not an annotatable page")

        // Verify menu bar and toolbar page actions share one Clojure command table with zero shortcut collisions:
        await reader.session.follow("/example-concept")
        let pageMenu = TableCommand.menus(in: reader.session.commandTable).first { $0.menu == "Page" }
        XCTAssertEqual(pageMenu?.items.map(\.menuTitle), ["Edit Page…", "Share Page…", "Refine Page…"])
        XCTAssertEqual(pageMenu?.items.first?.barShortcut, BarShortcut("e", modifiers: .command))
        let annotateCmds = TableCommand.toolbarGroup("annotate", in: reader.session.commandTable)
        XCTAssertEqual(
            annotateCmds.map(\.barShortcut),
            [
                BarShortcut("m", modifiers: [.command, .shift]),
                BarShortcut("l", modifiers: [.command, .shift]),
            ])
        // each chord bound once: what a menu holds, the toolbar binds no key for
        var chords: [String: [String]] = [:]
        for menu in TableCommand.menus(in: reader.session.commandTable) {
            for c in menu.items { if let k = c.barShortcut { chords["\(k)", default: []].append("menu \(c.name)") } }
        }
        for group in ["primary", "page", "annotate"] {
            for c in TableCommand.toolbarGroup(group, in: reader.session.commandTable) {
                if let k = c.toolbarShortcut { chords["\(k)", default: []].append("toolbar \(c.name)") }
            }
        }
        XCTAssertEqual(chords.filter { $0.value.count > 1 }, [:])
        XCTAssertNil(
            TableCommand.toolbarGroup("primary", in: reader.session.commandTable).first { $0.name == "ask-model" }?
                .toolbarShortcut)
    }

    func testGoToIncludesShellTopLinksAndOmitsInternalTemplates() async throws {
        let wiki = try RecordedWiki()
        let core = try wiki.makeCore()
        let reader = WikiReader(session: Session(transport: wiki, core: core))
        await reader.start(at: "/example-concept")
        let browser = WikiBrowser(reader: reader, changeWiki: {})

        let labels: ([BarMenuEntry]) -> [String] = { entries in
            entries.map { entry in
                switch entry {
                case .button(let title, _, _, _, _): title
                case .submenu(let title, _, _): title
                case .divider: "---"
                }
            }
        }
        XCTAssertEqual(labels(browser.goToEntries()), ["Index", "---", "Browse"])

        let fixtures = try XCTUnwrap(Bundle.module.url(forResource: "Fixtures", withExtension: nil))
        let offline = try JSON.parse(Data(contentsOf: fixtures.appendingPathComponent("offline-copy.json")))
        let shellCore = try wiki.makeCore()
        try shellCore.load(snapshot: try XCTUnwrap(offline["snapshot"]).serialized)
        try shellCore.setLibrary(try XCTUnwrap(offline["library"]?.object).compactMapValues(\.string))
        reader.session.frameTree = try shellCore.panes(source: wiki.shell)

        let goWithFrame = labels(browser.goToEntries())
        XCTAssertEqual(goWithFrame, ["Index", "Log", "Facts", "Graph", "UIs", "In", "---", "Browse"])
        XCTAssertFalse(goWithFrame.contains("Page"), "internal template UIs are omitted from Go To")
    }
}
