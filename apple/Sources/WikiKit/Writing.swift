import MoldableCore
import SwiftUI

#if os(macOS)
import AppKit
#endif

// Writing back (parity step 4): the effects of the wiki's commands that file something
// — a note made, rewritten or trashed, a reply — done by the server's routes, as the
// browser's are. What each command asks for (a passage, a note, a yes) the core has
// asked already, in a sheet; these only file what they are given.

extension WikiReader {
    /// A value as the core binds it for an effect: plain text (a mark `=` dropped), or
    /// the object a presentation is of.
    static func plain(_ value: JSON?) -> String {
        let text = value?["object"]?.string ?? value?.string ?? ""
        return text.hasPrefix("=") ? String(text.dropFirst()) : text
    }

    func registerWriting() {
        // a note's mark: the block it is in, scrolled to
        session.handle("show-mark") { s, arg in
            let id = WikiReader.plain(arg)
            if !id.isEmpty { s.point(at: WikiReader.markAnchor(id)) }
            return false
        }
        session.handle(arguments: "trash-and-reload") { s, args in
            await WikiReader.file(s, "/api/trash-annotation", ["id": .string(WikiReader.plain(args.first))])
        }
        session.handle(arguments: "rewrite-note") { s, args in
            await WikiReader.file(
                s, "/api/edit-annotation",
                ["id": .string(WikiReader.plain(args.first)), "note": .string(WikiReader.plain(args.dropFirst().first))])
        }
        session.handle(arguments: "annotate") { s, args in
            await WikiReader.annotate(s, args, kind: "annotation")
        }
        session.handle(arguments: "highlight") { s, args in
            await WikiReader.annotate(s, args, kind: "highlight")
        }
        session.handle(arguments: "reply") { s, args in
            let text = WikiReader.plain(args.dropFirst().first)
            guard !text.isEmpty else {
                s.say("write a reply first")
                return false
            }
            return await WikiReader.file(s, "/api/reply", ["object": .string(WikiReader.plain(args.first)), "text": .string(text)])
        }
    }

    /// The id a note's mark is scrolled to by (`show-mark`); its card's is `ann:<id>`.
    static func markAnchor(_ id: String) -> String { "mark:" + id }

    /// A passage marked: on the page named, its words found by the server (a wiki page's
    /// first match; on a page annotated by quotation, the first occurrence).
    static func annotate(_ s: Session, _ args: [JSON], kind: String) async -> Bool {
        let page = plain(args.first)
        let passage = plain(args.dropFirst().first)
        let note = kind == "highlight" ? "" : plain(args.dropFirst(2).first)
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
            s.say("not filed: \(error)")
            return false
        }
    }

    /// Mark a passage of the page shown: the command, with what is selected in the
    /// window proposed (the Mac's), the rest asked for in its sheet.
    func mark(_ command: String) async {
        guard let page else { return }
        var cmd: [JSON] = [.string(command), .string(page)]
        if let selected = WikiReader.selectedText(), !selected.isEmpty { cmd.append(.string("=" + selected)) }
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
