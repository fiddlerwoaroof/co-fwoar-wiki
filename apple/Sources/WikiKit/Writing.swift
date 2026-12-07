import MoldableCore
import SwiftUI

#if os(macOS)
import AppKit
#else
import UIKit
#endif

// Writing back (parity step 4): the effects of the wiki's commands that file something
// — a note made, rewritten or trashed, a reply — done by the server's routes, as the
// browser's are. What each command asks for (a passage, a note, a yes) the core has
// asked already, in a sheet; these only file what they are given.

extension WikiReader {
    /// Read the plain text or object ref of bound argument `index`, with no `'='` mark.
    static func text(_ args: [BoundArg], _ index: Int = 0) -> String {
        args.indices.contains(index) ? args[index].text : ""
    }

    func registerWriting() {
        // a note's mark: the block it is in, scrolled to
        session.handle("show-mark") { s, arg in
            let id = arg?.text ?? ""
            if !id.isEmpty { s.point(at: WikiReader.markAnchor(id)) }
            return false
        }
        session.handle(arguments: "trash-and-reload") { s, args in
            await WikiReader.file(s, "/api/trash-annotation", ["id": .string(WikiReader.text(args))])
        }
        session.handle(arguments: "rewrite-note") { s, args in
            await WikiReader.file(
                s, "/api/edit-annotation",
                ["id": .string(WikiReader.text(args)), "note": .string(WikiReader.text(args, 1))])
        }
        session.handle(arguments: "annotate") { s, args in
            await WikiReader.annotate(s, args, kind: "annotation")
        }
        session.handle(arguments: "highlight") { s, args in
            await WikiReader.annotate(s, args, kind: "highlight")
        }
        session.handle(arguments: "reply") { s, args in
            let text = WikiReader.text(args, 1)
            guard !text.isEmpty else {
                s.say("write a reply first")
                return false
            }
            return await WikiReader.file(s, "/api/reply", ["object": .string(WikiReader.text(args)), "text": .string(text)])
        }
        // a ticket filed from its sheet: its title and what it asks for
        session.handle(arguments: "file-ticket") { s, args in
            let title = WikiReader.text(args)
            guard !title.isEmpty else {
                s.say("give the ticket a title")
                return false
            }
            return await WikiReader.file(
                s, "/api/ticket", ["title": .string(title), "detail": .string(WikiReader.text(args, 1))])
        }
        registerPageWriting()
    }

    /// The page's own writing: its source edited, a share link made, files uploaded.
    func registerPageWriting() {
        // the top bar's buttons, with the page shown: each issues the command that asks
        session.handle("edit-current") { [weak self] s, _ in
            guard let page = self?.page else { return false }
            do {
                let src = try await s.transport.read("/api/page-src", [URLQueryItem(name: "ref", value: page)])
                let base: JSON = ["mtime": src["mtime"] ?? .null, "materialized": src["materialized"] ?? []]
                await s.run(["page-save", .string(page), .value(src["text"]?.string ?? ""), .value(base.serialized)])
            } catch {
                s.say("Couldn't open this page to edit. \(plainly(error))")
            }
            return false
        }
        session.handle("share-current") { [weak self] s, _ in
            if let page = self?.page { await s.run(["share-page", .string(page)]) }
            return false
        }
        session.handle(arguments: "save-page") { s, args in
            let base = (try? JSON.parse(Data(WikiReader.text(args, 2).utf8))) ?? [:]
            return await WikiReader.file(
                s, "/api/save-page",
                [
                    "ref": .string(WikiReader.text(args)), "text": .string(WikiReader.text(args, 1)),
                    "base_mtime": base["mtime"] ?? .null, "materialized": base["materialized"] ?? [],
                ])
        }
        session.handle(arguments: "share-page") { s, args in
            let text = args.map(\.text)
            do {
                let made = try await s.transport.write(
                    "/api/share",
                    [
                        "ref": .string(text.first ?? ""), "depth": .number(Double(text.dropFirst().first ?? "") ?? 0),
                        "expires": .string(text.dropFirst(2).first ?? ""), "note": .string(text.dropFirst(3).first ?? ""),
                    ])
                let link = (made["base"]?.string ?? "") + (made["path"]?.string ?? "")
                WikiReader.copy(link)
                let n = made["pages"]?.array?.count ?? 1
                s.say("a link to \(n) page\(n == 1 ? "" : "s") is copied: whoever has it reads \(n == 1 ? "it" : "them")")
            } catch {
                s.say("Not shared. \(plainly(error))")
            }
            return false
        }
        // a page's own upload button: the files are asked for here, by the port's chooser,
        // and what is chosen is uploaded as the bar's button uploads it (`choose`)
        session.handle("upload") { [weak self] _, _ in
            self?.choosingFiles = true
            return false
        }
        session.handle(arguments: "upload-files") { [weak self] s, args in
            guard let self else { return false }
            let names = WikiReader.text(args).split(separator: "\n").map(String.init).filter { self.held[$0] != nil }
            guard !names.isEmpty else {
                s.say("choose a file first")
                return false
            }
            let batch = (0..<16).map { _ in String(Int.random(in: 0..<16), radix: 16) }.joined()
            do {
                for name in names {
                    _ = try await s.transport.upload(
                        "/api/ingest-file", [URLQueryItem(name: "batch", value: batch), URLQueryItem(name: "file", value: name)],
                        self.held[name] ?? Data())
                }
                let out = try await s.transport.write(
                    "/api/ingest",
                    [
                        "batch": .string(batch), "name": .string(WikiReader.text(args, 1)),
                        "note": .string(WikiReader.text(args, 2)),
                    ])
                self.held = [:]
                let paths = (out["paths"]?.array ?? []).compactMap(\.string).joined(separator: ", ")
                s.say("filed \(paths) — queued for ingest")
            } catch {
                s.say("Not filed. \(plainly(error))")
            }
            return false
        }
    }

    /// Files chosen to upload: read now (a chosen file may be readable only while it is
    /// being chosen), held, and the command that uploads them run, asking the rest.
    func choose(_ urls: [URL]) async {
        var names: [String] = []
        for url in urls {
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let data = try? Data(contentsOf: url) {
                held[url.lastPathComponent] = data
                names.append(url.lastPathComponent)
            }
        }
        guard !names.isEmpty else {
            session.say("nothing could be read from what was chosen")
            return
        }
        await session.run(["upload-files", .value(names.joined(separator: "\n"))])
    }

    /// Put text on the pasteboard (a test puts it elsewhere).
    static var copy: @MainActor (String) -> Void = { text in
        #if os(macOS)
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
        #else
        UIPasteboard.general.string = text
        #endif
    }

    /// The id a note's mark is scrolled to by (`show-mark`); its card's is `ann:<id>`.
    static func markAnchor(_ id: String) -> String { "mark:" + id }

    /// A passage marked: on the page named, its words found by the server (a wiki page's
    /// first match; on a page annotated by quotation, the first occurrence).
    static func annotate(_ s: Session, _ args: [BoundArg], kind: String) async -> Bool {
        let page = text(args, 0)
        let passage = text(args, 1)
        let note = kind == "highlight" ? "" : text(args, 2)
        return await file(
            s, "/api/annotate",
            [
                "page": .string(page), "text": .string(passage), "note": .string(note),
                "occurrence": 1, "kind": .string(kind),
            ])
    }

    /// Post to one of the server's writing routes, then draw the UI again over what it
    /// wrote -> whether a tree was drawn. What the server refuses is said under the UI.
    @discardableResult
    static func file(_ s: Session, _ path: String, _ body: JSON) async -> Bool {
        do {
            _ = try await s.transport.write(path, body)
            await s.redraw()
            return true
        } catch {
            s.say("Not filed. \(plainly(error))")
            return false
        }
    }

    /// Mark a passage of the page or source shown: the command, with what is selected
    /// in the window proposed (the Mac's), the rest asked for in its sheet.
    func mark(_ command: String) async {
        guard let page = annotatable else { return }
        var cmd: [JSON] = [.string(command), .string(page)]
        if let selected = WikiReader.selectedText(), !selected.isEmpty { cmd.append(.value(selected)) }
        await session.run(.array(cmd))
    }

    /// The text selected in the window, read by asking the first responder to copy it
    /// and putting back what the pasteboard held -> nil where nothing is selected (or on
    /// iOS, where a selection in text is not the app's to read).
    static func selectedText() -> String? {
        #if os(macOS)
        let board = NSPasteboard.general
        let kept = (board.pasteboardItems ?? []).map { item in
            item.types.compactMap { type in item.data(forType: type).map { (type, $0) } }
        }
        let before = board.changeCount
        // (no application, as in a test: nothing selected)
        guard let app = NSApp as NSApplication?, app.sendAction(#selector(NSText.copy(_:)), to: nil, from: nil),
            board.changeCount != before
        else {
            return nil
        }
        let text = board.string(forType: .string)?.trimmingCharacters(in: .whitespacesAndNewlines)
        board.clearContents()
        board.writeObjects(
            kept.map { pairs in
                let item = NSPasteboardItem()
                for (type, data) in pairs { item.setData(data, forType: type) }
                return item
            })
        return text
        #else
        return nil
        #endif
    }
}
