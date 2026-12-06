import MoldableCore
import MoldableSwiftUI
import SwiftUI

// An object described — the framework's `describe`: every fact the graph holds of it, what
// it points at and what points at it. The browser draws it in a sheet of its own; here it
// is the UI `describe` (the wiki's Facts view of any object, `entity-facts`), drawn by the
// server or from the offline copy as any UI is, in a sheet over what is shown. It routes
// nowhere: describe is not in the route table, so the address, the history and what a
// phone shows stay as they are.

/// An object described: what it is, and its facts drawn.
public struct Described: Identifiable {
    public let object: String
    public let title: String
    public let root: JSON
    public var id: String { object }
}

extension WikiReader {
    func registerDescribe() {
        session.handle("describe") { [weak self] s, arg in
            let raw = arg?["object"]?.string ?? arg?.text ?? ""
            let object = raw.hasPrefix("=") ? String(raw.dropFirst()) : raw
            guard !object.isEmpty else { return false }
            do {
                let tree = try await s.panes("describe", state: ["object": .string(object)])
                guard let root = tree.root else { return false }
                self?.described = Described(
                    object: object, title: arg?["title"]?.string ?? WikiReader.title(of: object, in: s), root: root)
            } catch {
                s.say("Couldn't describe \(object). \(plainly(error))")
            }
            // nothing of what is shown was drawn again
            return false
        }
    }
}

extension View {
    /// The sheet an object described is shown in, closed by Done.
    func describing(_ reader: WikiReader) -> some View {
        sheet(item: Binding(get: { reader.described }, set: { reader.described = $0 })) { described in
            NavigationStack {
                ScrollView {
                    PaneContext(session: reader.session, manager: reader.manager).draw(described.root)
                        .padding()
                }
                .navigationTitle(described.title)
                #if os(iOS)
                .navigationBarTitleDisplayMode(.inline)
                #endif
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") { reader.described = nil }
                    }
                }
            }
            #if os(macOS)
            .frame(minWidth: 420, minHeight: 360)
            #endif
        }
    }
}
