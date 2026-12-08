import IrohLib
import SwiftUI
import XCTest

@testable import MoldableCore
@testable import MoldableSwiftUI
@testable import WikiKit

/// A wiki server as recorded: the `page` UI's pane trees for the example pages the
/// program ships (drawn on the JVM, `bin/wiki ui page --panes --state …`), and the
/// shell the program comes with (its route table).
final class RecordedWiki: Transport, @unchecked Sendable {
    let pages: [String: JSON]
    let shell: String
    let namespaces: String
    var asked: [String] = []
    /// What was written: each route posted to, with its body.
    var written: [(String, JSON)] = []
    /// How long a page's answer takes (to answer an earlier request after a later one).
    var delays: [String: Duration] = [:]

    init() throws {
        let fixtures = try XCTUnwrap(Bundle.module.url(forResource: "Fixtures", withExtension: nil))
        var pages: [String: JSON] = [:]
        for ref in ["example-concept", "example-author"] {
            pages[ref] = try JSON.parse(Data(contentsOf: fixtures.appendingPathComponent("page-\(ref).json")))
        }
        self.pages = pages
        preview = try JSON.parse(Data(contentsOf: fixtures.appendingPathComponent("preview-example-concept.json")))
        let offline = try JSON.parse(Data(contentsOf: fixtures.appendingPathComponent("offline-copy.json")))
        namespaces = try XCTUnwrap(offline["namespaces"]?.string)
        // the shell the program comes with (libs/wiki/resources/wiki/ui), as a knowledge base
        // without one of its own has it
        let shipped = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("resources/wiki/ui/shell.edn")
        shell = try String(contentsOf: shipped, encoding: .utf8)
    }

    func makeCore() throws -> Core {
        let core = try Core(script: WikiReader.coreScript())
        let ns = namespaces
        core.provide("namespaces") { _ in ns }
        return core
    }

    /// A link's preview (the UI `preview`), as the server draws it for example-concept.
    let preview: JSON

    func listing() async throws -> [UIEntry] {
        [UIEntry(name: "page", title: "Page", isInternal: true), UIEntry(name: "browse", title: "Browse")]
    }

    func panes(name: String, state: JSON) async throws -> PaneTree {
        asked.append(name == "page" ? "page:\(state["page"]?.string ?? "")" : name)
        // the shell carries the command table every UI's does (its router's commands)
        if name == "shell" {
            return PaneTree(["title": "Shell", "source": .string(shell), "table": pages["example-concept"]?["table"] ?? [:]])
        }
        if name == "preview" { return PaneTree(preview) }
        if name == "describe" {
            return PaneTree(["title": "Describe", "root": ["tag": "facts-of", "kind": "control", "object": state["object"] ?? ""]])
        }
        guard name == "page", let ref = state["page"]?.string, let tree = pages[ref] else {
            struct NotRecorded: Error {}
            throw NotRecorded()
        }
        if let delay = delays[ref] { try await Task.sleep(for: delay) }
        return PaneTree(tree)
    }

    func snapshot() async throws -> String { throw URLError(.unsupportedURL) }
    func library() async throws -> [String: String] { [:] }
    func write(_ path: String, _ body: JSON) async throws -> JSON {
        written.append((path, body))
        switch path {
        case "/api/share": return ["base": "https://wiki.test", "path": "/s/name/", "pages": ["example-concept", "example-work"]]
        case "/api/ingest": return ["paths": ["raw/notes.txt"]]
        case "/api/ui-panes":
            let text = body["state"]?["text"]?.string ?? ""
            return ["root": ["tag": "markdown", "kind": "control", "doc": ["doc", [:], ["p", [:], .string(String(text.dropFirst()))]]]]
        case "/api/file-answer": return ["ref": body["ref"] ?? ""]
        default: return ["id": "x"]
        }
    }
    /// The graph functions called (`/api/graph`): each one's name and arguments.
    var graphCalls: [(String, String)] = []
    func read(_ path: String, _ query: [URLQueryItem]) async throws -> JSON {
        asked.append(path)
        if path == "/namespaces.json" {
            return try JSON.parse(Data(namespaces.utf8))
        }
        guard path == "/api/graph" else {
            return ["ref": "example-concept", "text": "# As read\n", "mtime": .number(1234.5), "materialized": ["m1"]]
        }
        let fn = query.first { $0.name == "fn" }?.value ?? ""
        graphCalls.append((fn, query.first { $0.name == "args" }?.value ?? ""))
        let concept: JSON = ["eid": 1, "type": "concept", "title": "Example concept", "object": "example-concept"]
        let work: JSON = ["eid": 2, "type": "work", "title": "Example work", "object": "example-work"]
        let author: JSON = ["eid": 3, "type": "person", "title": "Example author", "object": "example-author"]
        switch fn {
        case "presets": return ["result": [["name": "Typed relations", "q": "[:find ?a ?rel ?b :where [?a ?rel ?b]]"]]]
        // a note's page (show-annotation, with no copy of the graph): one note on example-concept
        case "q":
            let args = query.first { $0.name == "args" }?.value ?? ""
            if args.contains("\"ann:on-turing\"") { return ["result": ["wp:Alan Turing"]] }
            return ["result": args.contains("\"ann:on-concept\"") ? ["example-concept"] : []]
        default:
            return [
                "result": [
                    "columns": ["?a", "?rel", "?b"],
                    "rows": [[work, ":rel/about", concept], [work, ":work/author", author], [work, ":rel/about", concept]],
                ]
            ]
        }
    }
    /// What was asked of a model (each `/api/ask` body), and the events it answers with.
    var asks: [JSON] = []
    var answers: [JSON] = [
        ["type": "meta", "model": "haiku", "candidates": [["ref": "example-concept", "title": "Example concept"]]],
        ["type": "tool_call", "id": "1", "name": "read_page", "arguments": ["ref": "example-concept"]],
        ["type": "reasoning", "text": "thinking"],
        ["type": "answer", "text": "It is "],
        ["type": "answer", "text": "an example."],
        ["type": "done"],
    ]
    func stream(_ path: String, _ body: JSON) async throws -> AsyncThrowingStream<JSON, Error> {
        asks.append(body)
        let events = answers
        return AsyncThrowingStream { c in
            for e in events { c.yield(e) }
            c.finish()
        }
    }
    /// Bytes uploaded: each file named in its query, with how long it was.
    var uploaded: [(String, Int)] = []
    func upload(_ path: String, _ query: [URLQueryItem], _ bytes: Data) async throws -> JSON {
        uploaded.append((query.first { $0.name == "file" }?.value ?? "", bytes.count))
        return ["file": "x", "size": .number(Double(bytes.count))]
    }
}

@MainActor
final class WikiTests: XCTestCase {
    func reader() throws -> (WikiReader, RecordedWiki) {
        let wiki = try RecordedWiki()
        // the wiki's own core, as the app runs it: what it offers (shown-by, a note's page)
        // answered as on the device
        return (WikiReader(session: Session(transport: wiki, core: try wiki.makeCore())), wiki)
    }

    func markdown(_ p: JSON?) -> JSON? {
        guard let p else { return nil }
        if p.tag == "markdown" { return p }
        return p.children.lazy.compactMap { self.markdown($0) }.first
    }

    /// A note's own address: its page, found in the server's graph where there is no copy
    /// of it here, at the note — the page not drawn again where it is the one shown; a note
    /// not there leaves the address as it was.
    func testANotesAddressIsItsPageAtTheNote() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "/example-concept")
        let drawn = wiki.asked.filter { $0 == "page:example-concept" }.count
        await reader.session.follow("/ann:on-concept")
        XCTAssertEqual(reader.session.address, "/example-concept#ann:on-concept")
        XCTAssertEqual(reader.session.fragment, "ann:on-concept")
        XCTAssertEqual(wiki.asked.filter { $0 == "page:example-concept" }.count, drawn, "the page shown is not drawn again")
        XCTAssertEqual(reader.session.backList, ["/example-concept"])
        await reader.session.follow("/ann:nowhere")
        XCTAssertEqual(reader.session.address, "/example-concept#ann:on-concept", "no step to a note not there")
        XCTAssertEqual(reader.session.backList, ["/example-concept"])
        XCTAssertNotNil(reader.session.notice)
    }

    /// A ref is shown by the UI the server would show it in, as the wiki's core says
    /// (`shown-by`): the index by the document UI, a source by the source UI.
    func testARefIsShownByTheUIOfItsKind() async throws {
        let (reader, wiki) = try reader()
        XCTAssertEqual(reader.session.offered("shown-by", ["index"]), "document")
        XCTAssertEqual(reader.session.offered("shown-by", ["source:scan.txt"]), "source")
        XCTAssertEqual(reader.session.offered("shown-by", ["raw:notes"]), "folder")
        await reader.start(at: "/source:scan.txt")
        XCTAssertTrue(wiki.asked.contains("source"), "asked for the source UI, not a page")
        XCTAssertFalse(wiki.asked.contains("page:source:scan.txt"))
    }

    /// What is shown for a ref that is not a page is called by what it is, not by its
    /// UI's title ("Document", "Source", "Folder").
    func testWhatIsNotAPageIsCalledByWhatItIs() throws {
        let (reader, _) = try reader()
        let s = reader.session
        XCTAssertEqual(WikiReader.title(of: "index", in: s), "Index")
        XCTAssertEqual(WikiReader.title(of: "log", in: s), "Log")
        XCTAssertEqual(WikiReader.title(of: "facts", in: s), "Facts")
        XCTAssertEqual(WikiReader.title(of: "my_wiki_page", in: s), "my_wiki_page")
        XCTAssertEqual(WikiReader.title(of: "source:notes/2024/scan_one.txt", in: s), "scan one.txt")
        XCTAssertEqual(WikiReader.title(of: "raw:notes/2024", in: s), "2024")
        XCTAssertEqual(WikiReader.title(of: "raw:notes/my_raw_file.txt", in: s), "my_raw_file.txt")
        XCTAssertEqual(WikiReader.title(of: "wp:Ada_Lovelace", in: s), "Ada Lovelace")
    }

    func testAPageIsReadAndALinkFollowedThroughTheShellsRoutes() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "/example-concept")
        XCTAssertNotNil(reader.session.frame, "the shell's route table")
        XCTAssertEqual(reader.page, "example-concept")
        XCTAssertEqual(reader.session.address, "/example-concept")
        let pane = try XCTUnwrap(markdown(reader.session.tree?.root))
        XCTAssertNil(pane.html, "a page's Markdown is drawn natively, not as an island")
        XCTAssertEqual(pane["doc"]?.markdownTag, "doc")

        // a wiki link, as the page has it: through the route table to show-page, to the page
        await reader.session.follow("/example-author")
        XCTAssertEqual(reader.page, "example-author")
        XCTAssertEqual(reader.session.address, "/example-author")
        XCTAssertEqual(reader.session.backList, ["/example-concept"])
        XCTAssertEqual(markdown(reader.session.tree?.root)?["object"], "example-author")
        await reader.session.goBack()
        XCTAssertEqual(reader.page, "example-concept")
        XCTAssertEqual(reader.session.forwardList, ["/example-author"])
        await reader.session.goForward()
        XCTAssertEqual(reader.page, "example-author")
        XCTAssertEqual(reader.session.backList, ["/example-concept"])
        XCTAssertEqual(
            wiki.asked,
            ["/namespaces.json", "shell", "page:example-concept", "page:example-author", "page:example-concept", "page:example-author"])

        // a command run on the page (not a link) is shown at its address, as the browser's is
        await reader.session.run(["show-page", "example-concept"])
        XCTAssertEqual(reader.session.address, "/example-concept")
        XCTAssertEqual(reader.session.backList, ["/example-concept", "/example-author"])

        // a heading's address is pointed at; a place on the page is pointed at, nothing run,
        // and pointed at again scrolls again
        await reader.session.follow("/example-concept#sources")
        XCTAssertEqual(reader.session.fragment, "sources")
        let asked = wiki.asked.count
        let pointings = reader.session.pointings
        await reader.session.follow("#sources")
        await reader.session.follow("#sources")
        XCTAssertEqual(reader.session.pointings, pointings + 2)
        XCTAssertEqual(wiki.asked.count, asked, "a place on the page runs nothing")
        XCTAssertEqual(reader.page, "example-concept")

        // /ui: the gallery of the wiki's UIs, drawn natively
        await reader.session.follow("/ui")
        XCTAssertEqual(reader.session.tree?.title, "UIs")
        XCTAssertEqual(reader.session.tree?.root?.tag, "ui-gallery")
        XCTAssertEqual(reader.session.address, "/ui")
        XCTAssertTrue(reader.manager.draws("ui-gallery"))
    }

    /// A wiki link presents the page it names: a tap on it is the select gesture on the
    /// page, whose translator opens it — where the link goes.
    func testAWikiLinkIsThePageItNames() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "/example-concept")
        var links: [JSON] = []
        func walk(_ x: JSON) {
            if x.markdownTag == "wikilink", let p = x.markdownAttrs["presentation"] { links.append(p) }
            x.array?.forEach(walk)
        }
        walk(try XCTUnwrap(markdown(reader.session.tree?.root)?["doc"]))
        let work = try XCTUnwrap(links.first { $0["object"] == "example-work" })
        XCTAssertNotNil(work["eid"], "the page itself, as the graph has it")
        XCTAssertEqual(reader.session.hit("select", on: work)?["command"], ["open", "object"])
        XCTAssertFalse(reader.session.menu(for: work).isEmpty, "and what else can be done with a page")
        // (the recording has no such page to show: it is asked for, by its address)
        await reader.session.gesture("select", on: work)
        XCTAssertEqual(wiki.asked.last, "page:example-work")
    }

    func testALaterPageIsNotOverwrittenByAnEarliersSlowAnswer() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "/example-concept")
        wiki.delays["example-author"] = .milliseconds(400)
        // the slow page asked for first, the quick one after: the quick one stays shown
        let slow = Task { await reader.session.follow("/example-author") }
        try await Task.sleep(for: .milliseconds(50))
        await reader.session.follow("/example-concept")
        await slow.value
        XCTAssertEqual(reader.page, "example-concept")
        XCTAssertEqual(markdown(reader.session.tree?.root)?["object"], "example-concept")
        XCTAssertFalse(reader.session.loading)
    }

    func testWithTheServerDownTheShellComesFromTheCopy() async throws {
        let (reader, _) = try reader()
        await reader.start(at: "/example-concept")
        XCTAssertNotNil(reader.session.frame)
        // a session that could not reach the shell tries again when a link is followed
        let wiki = try RecordedWiki()
        let session = Session(transport: wiki, core: try Core())
        let loaded = await session.loadFrame("nowhere")
        XCTAssertFalse(loaded, "no such frame, and no copy")
        XCTAssertNotNil(session.notice)
    }

    func testTheWikisNodesAreDrawn() async throws {
        let (reader, _) = try reader()
        await reader.start(at: "example-concept")
        let ctx = PaneContext(session: reader.session, manager: reader.manager)
        let mctx = MarkdownContext(pane: ctx, extensions: reader.manager.markdown, notes: [:])
        let link: JSON = ["wikilink", ["ref": "example-work", "label": "Example work", "href": "/example-work", "missing": false]]
        let drawn = mctx.inline(link)
        XCTAssertEqual(String(drawn.characters), "Example work")
        XCTAssertEqual(drawn.runs.first?.link?.relativeString, "/example-work")
        let missing: JSON = ["wikilink", ["ref": "nowhere", "label": "nowhere", "href": "/nowhere", "missing": true]]
        XCTAssertEqual(mctx.inline(missing).runs.first?.foregroundColor, .orange)
        let mark: JSON = ["ann-open", ["id": "example-concept--a-note"]]
        XCTAssertEqual(mctx.inline(mark).runs.first?.link?.relativeString, "/ann:example-concept--a-note")

        let pane = try XCTUnwrap(markdown(reader.session.tree?.root))
        for (width, name) in [(760.0, "wiki-page"), (390.0, "wiki-page-phone")] {
            let view = reader.manager.view(for: pane, in: ctx).padding().frame(width: width)
                .background(.white).environment(\.colorScheme, .light)
            let renderer = ImageRenderer(content: view)
            renderer.scale = 2
            let image = try XCTUnwrap(renderer.nsImage)
            XCTAssertGreaterThan(image.size.height, 200)
            if let dir = ProcessInfo.processInfo.environment["MOLDABLE_SNAPSHOTS"],
                let tiff = image.tiffRepresentation, let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
            {
                try png.write(to: URL(fileURLWithPath: dir).appendingPathComponent("\(name).png"))
            }
        }
    }

    /// The page's rail and panels are drawn natively: the citing pages as presentations,
    /// a note brought to attention scrolled to, where the page lives said.
    func testThePagesRailIsDrawnNatively() async throws {
        let (reader, _) = try reader()
        await reader.start(at: "example-concept")
        for tag in ["contents", "note-index", "margin-notes", "backlinks"] {
            XCTAssertTrue(reader.manager.draws(tag), "no native pane for \(tag)")
        }
        func find(_ tag: String, in pane: JSON?) -> JSON? {
            guard let pane else { return nil }
            if pane.tag == tag { return pane }
            return pane.children.lazy.compactMap { find(tag, in: $0) }.first
        }
        let backlinks = try XCTUnwrap(find("backlinks", in: reader.session.tree?.root))
        XCTAssertTrue((backlinks["pages"]?.array ?? []).allSatisfy(\.isPresentation))
        XCTAssertFalse((backlinks["pages"]?.array ?? []).isEmpty)

        await reader.session.run(["focus-note", .value("example-concept--a-note")])
        XCTAssertEqual(reader.session.fragment, "ann:example-concept--a-note")

        XCTAssertEqual(WikiReader.kicker("example-concept", in: reader.session), "wiki/example-concept.md")
        XCTAssertEqual(WikiReader.kicker("source:a/b.txt", in: reader.session), "sources/a/b.txt")
        XCTAssertEqual(WikiReader.kicker("raw:x.pdf", in: reader.session), "raw/x.pdf")
        XCTAssertEqual(WikiReader.kicker("wp:Alan_Turing", in: reader.session), "wikipedia/Alan_Turing.wikitext")

        // A session whose core lacks namespaces.json reports an error notice instead of falling back:
        let bareSession = Session(transport: try RecordedWiki(), core: try Core(script: WikiReader.coreScript()))
        _ = WikiReader.describeRef("example-concept", in: bareSession)
        XCTAssertNotNil(bareSession.notice)

        // drawn: a rail as a page with headings and a note has it
        let ctx = PaneContext(session: reader.session, manager: reader.manager)
        let rail: JSON = [
            "tag": "stack", "kind": "container",
            "children": [
                [
                    "tag": "contents", "kind": "view", "follows": "scroll/reading",
                    "headings": [
                        ["level": 2, "id": "one", "text": "The first part", "command": ["scroll-to", "one"]],
                        ["level": 3, "id": "two", "text": "A part of it", "command": ["scroll-to", "two"]],
                    ],
                ],
                [
                    "tag": "note-index", "kind": "view",
                    "notes": [
                        [
                            "id": "a", "kind": "highlight", "text": "a passage marked", "orphan": false,
                            "command": ["focus-note", "a"],
                        ]
                    ],
                ],
                [
                    "tag": "margin-notes", "kind": "view",
                    "notes": [
                        [
                            "id": "a", "kind": "annotation", "orphan": false, "command": ["note-mark", "a"],
                            "tools": [
                                ["label": "edit this note", "symbol": "pencil", "command": ["note-rewrite", "a", .value("a *note*")]],
                                ["label": "move to trash", "symbol": "trash", "command": ["note-trash", "a"]],
                            ],
                            "doc": ["doc", [:], ["p", [:], "a ", ["em", [:], "note"]]],
                        ]
                    ],
                ],
                backlinks,
            ],
        ]
        let view = reader.manager.view(for: rail, in: ctx).padding().frame(width: 300)
            .background(.white).environment(\.colorScheme, .light)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 2
        let image = try XCTUnwrap(renderer.nsImage)
        XCTAssertGreaterThan(image.size.height, 150)
        if let dir = ProcessInfo.processInfo.environment["MOLDABLE_SNAPSHOTS"],
            let tiff = image.tiffRepresentation, let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
        {
            try png.write(to: URL(fileURLWithPath: dir).appendingPathComponent("wiki-rail.png"))
        }
    }

    /// The gallery of UIs is a tree the app makes: from it, and from a UI chosen in it,
    /// every address can still be followed (its table inherits the frame's).
    func testTheGalleryKeepsTheWayOut() async throws {
        let (reader, wiki) = try reader()
        await reader.start(at: "example-concept")
        let s = reader.session
        await s.follow("/ui")
        XCTAssertEqual(s.tree?.root?.tag, "ui-gallery")
        XCTAssertEqual(s.tree?.table, [:], "a tree the app makes has no table of its own")
        XCTAssertNotNil(s.commandTable?["commands"]?["show-page"], "the router's commands, inherited from the frame")
        await s.follow("/ui/browse")
        XCTAssertTrue(wiki.asked.contains("browse"), "the UI chosen is asked for")
        XCTAssertFalse(s.notice?.hasPrefix("no command") == true, s.notice ?? "")
        await s.follow("/ui")
        await s.follow("/example-author")
        XCTAssertFalse(s.notice?.hasPrefix("no command") == true, s.notice ?? "")
        XCTAssertEqual(s.tree?.state["page"]?.string, "example-author", "a page gone to from the gallery")
    }

    func testTheTokenIsKeptInTheKeychain() {
        let server = URL(string: "http://wiki-tests.invalid:1/\(UUID().uuidString)")!
        XCTAssertNil(TokenStore.token(for: server))
        TokenStore.save("wk1_test-not-a-real-token", for: server)
        XCTAssertEqual(TokenStore.token(for: server), "wk1_test-not-a-real-token")
        TokenStore.save(nil, for: server)
        XCTAssertNil(TokenStore.token(for: server))
    }
}

final class AddressTests: XCTestCase {
    /// A window's address is kept with the wiki it is in: a window that comes back
    /// reading another wiki opens at that wiki's start.
    func testAWindowsAddressIsKeptWithItsWiki() {
        let kept = Kept.text("/example-concept#x", in: "host-8788")
        XCTAssertEqual(Kept.address(kept, in: "host-8788"), "/example-concept#x")
        XCTAssertNil(Kept.address(kept, in: "iroh-abc"), "another wiki's address")
        XCTAssertNil(Kept.address("", in: "host-8788"))
        XCTAssertEqual(Kept.address("/old", in: "host-8788"), "/old", "one kept before the wiki was")
        XCTAssertNil(Kept.address(Kept.text("", in: "host-8788"), in: "host-8788"))
    }

    func testAWikiIsAnAddressOrAnIrohServer() throws {
        XCTAssertEqual(WikiAddress("http://127.0.0.1:8788"), .http(URL(string: "http://127.0.0.1:8788")!))
        XCTAssertEqual(WikiAddress(" https://wiki.example/ \n")?.text, "https://wiki.example/")
        // (an id is an ed25519 public key: not any 64 hexadecimal characters)
        let id = SecretKey.generate().public().description
        guard case .iroh(let server)? = WikiAddress(id) else { return XCTFail("an endpoint id is an Iroh server") }
        XCTAssertEqual(server.id, id)
        XCTAssertEqual(WikiAddress(id)?.text, id)
        XCTAssertNil(WikiAddress("http://"))
        XCTAssertNil(WikiAddress("ftp://wiki.example"))
        XCTAssertNil(WikiAddress("not a wiki"))
    }
}

extension WikiTests {
    /// The bar says what the page is called (its first heading), not its ref.
    func testThePageIsCalledByItsHeading() async throws {
        let (reader, _) = try reader()
        await reader.start(at: "example-concept")
        XCTAssertEqual(reader.pageTitle, "Slow reading (an example)")
    }

    /// Federated annotation redirects use `_` for spaces (not `%20`), and any UI document
    /// declaring `[:annotate-selection]` is annotatable without hardcoding UI names.
    func testFederatedAnnotationAddressAndBehaviourDrivenAnnotatability() async throws {
        let (reader, _) = try reader()
        await reader.start(at: "/example-concept")
        XCTAssertEqual(reader.annotatable, "example-concept")

        // Custom UI document declaring [:annotate-selection] is annotatable by construction:
        reader.session.present(
            PaneTree([
                "title": "Custom",
                "state": ["target": "source:custom.md"],
                "root": [
                    "tag": "stack", "kind": "container",
                    "children": [
                        [
                            "tag": "annotate-selection", "kind": "behaviour",
                            "props": ["object": ["state", "target"]],
                            "object": "source:custom.md",
                        ]
                    ],
                ],
            ])
        )
        XCTAssertEqual(reader.annotatable, "source:custom.md")
        let ctx = PaneContext(session: reader.session, manager: reader.manager)
        let defaultActions = reader.manager.selectionActions(in: ctx)
        XCTAssertEqual(defaultActions.map(\.title), ["Annotate", "Highlight"])
        XCTAssertTrue(defaultActions.allSatisfy { $0.isEnabled(ctx) })

        // A document's own command table overriding `:annotate` updates the selection menu:
        reader.session.present(
            PaneTree([
                "title": "Custom Override",
                "state": ["target": "source:custom.md"],
                "table": [
                    "commands": [
                        "annotate": [
                            "doc": "Mark a passage", "args": [["page", "entity"], ["passage", "any"]],
                            "toolbar": "annotate", "label": "Mark a Passage", "short-label": "Mark",
                            "symbol": "bookmark", "order": 10,
                        ]
                    ]
                ],
                "root": [
                    "tag": "stack", "kind": "container",
                    "children": [
                        [
                            "tag": "annotate-selection", "kind": "behaviour",
                            "props": ["object": ["state", "target"]],
                            "object": "source:custom.md",
                        ]
                    ],
                ],
            ])
        )
        XCTAssertEqual(reader.manager.selectionActions(in: ctx).map(\.title), ["Mark", "Highlight"])
        XCTAssertEqual(reader.manager.selectionActions(in: ctx).first?.systemImage, "bookmark")

        // A screen without [:annotate-selection] disables selection actions:
        reader.session.present(PaneTree(["title": "Gallery", "root": ["tag": "ui-gallery", "kind": "control"]]))
        XCTAssertNil(reader.annotatable)
        XCTAssertTrue(reader.manager.selectionActions(in: ctx).isEmpty)

        // `shownDescription` caches `describe-ref` for `shownRef`:
        await reader.session.follow("/example-concept")
        let firstDesc = reader.shownDescription
        XCTAssertEqual(firstDesc?.ref, "example-concept")
        XCTAssertEqual(firstDesc, reader.shownDescription)

        // Federated note redirect encodes spaces as `_` (`views/href`), never `%20`:
        await reader.session.follow("/ann:on-turing")
        XCTAssertEqual(reader.session.address, "/wp:Alan_Turing#ann:on-turing")
    }
}
