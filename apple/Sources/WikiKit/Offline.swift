import CryptoKit
import Foundation
import MoldableCore

// Reading offline: the wiki's pages drawn on the device, the server out of reach, by
// the wiki's own core (wiki-core.js: wiki.native — the moldable native core with the
// wiki's objects, components and Markdown), so a page drawn here is the pane tree the
// server would have drawn. What it draws from is the server's copy (`OfflineCache`):
//
//   the graph, the components, the UIs     copied by `Session.sync()`
//   the namespaces (namespaces.json)       copied with them
//   the pages' texts                       each page's as it is read online: every pane
//                                          tree is asked for with texts=1, and comes
//                                          with the texts the server read to draw it
//
// The core asks for a text, and the namespaces, through its host object: answered
// here from the copy. A page never read online is drawn as it is wherever its text is
// not at hand.

extension WikiReader {
    /// The wiki's core, as WikiKit carries it (scripts/build-native.sh).
    nonisolated static func coreScript() throws -> String {
        guard let url = Bundle.module.url(forResource: "wiki-core", withExtension: "js") else {
            throw CocoaError(
                .fileNoSuchFile,
                userInfo: [NSLocalizedDescriptionKey: "the wiki's core is missing from WikiKit (run scripts/build-native.sh)"])
        }
        return try String(contentsOf: url, encoding: .utf8)
    }

    /// The wiki's core, answering what it asks from `cache` -> nil if it cannot start.
    static func core(reading cache: OfflineCache) -> Core? {
        guard let core = try? Core(script: try coreScript()) else { return nil }
        core.provide("text") { ref in ref.flatMap { cache.kept("texts", $0) } }
        core.provide("namespaces") { _ in cache.kept("wiki", "namespaces.json") }
        return core
    }

    /// A session over `transport`, keeping its copy in `cache`: each tree asked to come
    /// with the texts it was drawn from, and they kept.
    static func session(_ transport: HTTPTransport, cache: OfflineCache) -> Session? {
        guard let core = core(reading: cache) else { return nil }
        var transport = transport
        transport.panesQuery = [URLQueryItem(name: "texts", value: "1")]
        // a page's text held already is not sent again with its tree
        transport.panesQueryFor = { _, state in
            guard let ref = state["page"]?.string, let text = cache.kept("texts", ref) else { return [] }
            return [URLQueryItem(name: "texts-held", value: "\(ref):\(textVersion(text))")]
        }
        let session = Session(transport: transport, core: core, cache: cache)
        session.received = { _, tree in WikiReader.keepTexts(of: tree, in: cache) }
        return session
    }

    /// A text's version, as the server names it (`wiki.server/text-version`): the first
    /// 16 hex digits of the SHA-256 of its UTF-8.
    nonisolated static func textVersion(_ text: String) -> String {
        SHA256.hash(data: Data(text.utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    /// The texts a tree came with, kept to draw it again.
    nonisolated static func keepTexts(of tree: PaneTree, in cache: OfflineCache) {
        for (ref, text) in tree.extras["texts"]?.object ?? [:] {
            if let text = text.string { try? cache.keep("texts", ref, text) }
        }
    }

    /// How old a copy may be before opening the wiki copies it again.
    static let copyAge: TimeInterval = 60 * 60

    /// Copy the wiki to read offline: the graph, the components, the UIs and the
    /// namespaces (the pages' texts are kept as they are read) -> how many UIs.
    @discardableResult
    public func copyForOffline() async -> Int {
        let kept = await session.sync()
        await keepNamespaces(unlessKept: false)
        return kept
    }

    /// The wiki's namespaces (namespaces.json) kept in the copy (or in memory when
    /// `session.cache` is nil), from the server — unless already kept, when `unlessKept`.
    func keepNamespaces(unlessKept: Bool) async {
        if unlessKept, namespaces.json != nil || session.cache?.kept("wiki", "namespaces.json") != nil { return }
        guard let fetched = try? await session.transport.read("/namespaces.json", []) else { return }
        let text = fetched.serialized
        namespaces.json = text
        try? session.cache?.keep("wiki", "namespaces.json", text)
        if session.cache == nil {
            let store = namespaces
            session.provide("namespaces") { _ in store.json }
        }
    }

    /// The page a note is on: from the copy of the graph the core holds, else — the copy
    /// not made yet, or older than the note — from the server's graph -> nil where
    /// neither has it.
    static func annotationPage(_ id: String, in s: Session) async -> String? {
        if let page = s.offered("annotation-page", [id]) { return page }
        guard
            let args = WikiReader.wikiOffered("annotation-page-args", [id], in: s),
            let out = try? await s.transport.read(
                "/api/graph", [URLQueryItem(name: "fn", value: "q"), URLQueryItem(name: "args", value: args)])
        else { return nil }
        return (out["result"]?.array ?? []).compactMap(\.string).sorted().first
    }

    /// Copy the wiki unless a copy younger than `copyAge` is kept (when it was opened
    /// online).
    func copyIfOld() async {
        guard !session.offline, let cache = session.cache else { return }
        if let at = cache.syncedAt, Date().timeIntervalSince(at) < WikiReader.copyAge,
            cache.kept("wiki", "namespaces.json") != nil
        {
            return
        }
        await copyForOffline()
    }
}

extension OfflineCache {
    /// Where the answers a reader was sent are kept, to be asked for again by their
    /// version (`RevalidatingExchange`): beside the copy, and let go with it.
    var http: URL { directory.appendingPathComponent("http", isDirectory: true) }
}
