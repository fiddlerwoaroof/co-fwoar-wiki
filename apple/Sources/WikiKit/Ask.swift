import MoldableCore
import MoldableSwiftUI
import Observation
import SwiftUI

// Ask (parity step 5): a question put to the wiki, the model it goes to chosen in the
// sheet of the command that asks (`ask-model`, or `refine-page` for a page refined) —
// nothing asks a model before the person has seen the models and chosen one. The answer
// streams (`POST /api/ask`, Server-Sent Events) into a view of its own; when it is
// done it is drawn as a page's Markdown is (`POST /api/ui-panes`, the UI `answer`), and
// can be saved to the wiki (`ask-file`, its name proposed).

/// One question being answered: what has come back so far.
@MainActor @Observable
public final class AskRun {
    public let question: String
    public let model: String
    /// The page a refine rewrites: its name is proposed when the answer is saved.
    public let draftRef: String?
    public internal(set) var modelUsed: String?
    public internal(set) var seeds: [JSON] = []
    public internal(set) var read: [String] = []
    public internal(set) var reasoning = ""
    public internal(set) var answer = ""
    public internal(set) var commentary = ""
    public internal(set) var notice: String?
    public internal(set) var error: String?
    public internal(set) var done = false
    /// The answer drawn (a pane), once it is all in.
    public internal(set) var drawn: JSON?

    init(question: String, model: String, draftRef: String? = nil) {
        self.question = question
        self.model = model
        self.draftRef = draftRef
    }

    /// One event of the stream, taken in.
    func take(_ event: JSON) {
        switch event["type"]?.string {
        case "meta":
            modelUsed = event["model"]?.string
            seeds = event["candidates"]?.array ?? []
        case "reasoning": reasoning += event["text"]?.string ?? ""
        case "answer": answer += event["text"]?.string ?? ""
        case "commentary": commentary += event["text"]?.string ?? ""
        case "tool_call":
            let args = event["arguments"]
            let what = args?["ref"]?.string ?? args?["query"]?.string ?? ""
            let verb = ["read_page": "read", "search_wiki": "search"][event["name"]?.string ?? ""] ?? event["name"]?.string ?? ""
            read.append("\(verb) \(what)")
        case "notice": notice = event["message"]?.string
        case "error": error = event["message"]?.string
        case "done":
            // a reviewer that never submitted an answer left it in its notes
            if answer.isEmpty, !commentary.isEmpty { answer = commentary }
        default: break
        }
    }

    /// The name proposed for the answer as a page: the page refined, else the question's.
    var proposedName: String {
        if let draftRef { return draftRef }
        let words = question.lowercased().split { !$0.isLetter && !$0.isNumber }.prefix(8)
        return words.joined(separator: "-")
    }
}

extension WikiReader {
    func registerAsk() {
        session.handle(arguments: "ask-with") { [weak self] s, args in
            let question = WikiReader.text(args).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !question.isEmpty else {
                s.say("ask a question first")
                return false
            }
            let model = WikiReader.text(args, 1).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !model.isEmpty else {
                s.say("no model is available to ask")
                return false
            }
            self?.ask(AskRun(question: question, model: model), ["q": .string(question)])
            return true
        }
        // a page refined: its source handed to the model chosen as a draft to improve
        session.handle(arguments: "refine") { [weak self] s, args in
            let page = WikiReader.text(args)
            let model = WikiReader.text(args, 1).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !model.isEmpty else {
                s.say("no model is available to refine with")
                return false
            }
            do {
                let src = try await s.transport.read("/api/page-src", [URLQueryItem(name: "ref", value: page)])
                let question = "Rewrite and improve the wiki page [[\(page)]]"
                self?.ask(
                    AskRun(question: question, model: model, draftRef: page),
                    [
                        "q": .string(question), "draft": src["text"] ?? "", "draft_ref": .string(page),
                        "instruction": .string(WikiReader.text(args, 2)),
                    ])
                return true
            } catch {
                s.say("Couldn't refine this page. \(plainly(error))")
                return false
            }
        }
        session.handle("refine-current") { [weak self] s, _ in
            if let page = self?.page { await s.run(["refine-page", .string(page)]) }
            return false
        }
        // the answer in hand saved as a page, then shown
        session.handle(arguments: "ask-file") { [weak self] s, args in
            guard let self, let run = s.customModel(as: AskRun.self), run.done, !run.answer.isEmpty else { return false }
            let ref = WikiReader.text(args).trimmingCharacters(in: .whitespaces)
            guard !ref.isEmpty else { return false }
            let title = ref.replacingOccurrences(of: "-", with: " ")
            do {
                let out = try await s.transport.write(
                    "/api/file-answer",
                    [
                        "ref": .string(ref), "title": .string(title.prefix(1).uppercased() + title.dropFirst()),
                        "question": .string(run.question), "answer": .string(run.answer),
                        "model": .string(run.modelUsed ?? run.model), "overwrite": .bool(ref == run.draftRef),
                    ])
                await self.open(out["ref"]?.string ?? ref, from: s)
                return true
            } catch {
                s.say("Not saved. \(plainly(error))")
                return false
            }
        }
    }

    /// Put a question (the body of `POST /api/ask`, its model added) and show its answer
    /// coming in.
    func ask(_ run: AskRun, _ body: JSON) {
        let s = session
        // (with the commands of what it replaces: what is done with the answer is one of them)
        s.present(
            PaneTree([
                "title": "Ask", "root": ["tag": "ask-run", "kind": "control"],
            ]),
            model: run
        )
        var body = body.object ?? [:]
        body["model"] = .string(run.model)
        let request = JSON.object(body)
        Task { @MainActor in
            do {
                for try await event in try await s.transport.stream("/api/ask", request) { run.take(event) }
            } catch {
                run.error = plainly(error)
            }
            if !run.answer.isEmpty,
                let tree = try? await s.transport.write(
                    "/api/ui-panes", ["name": "answer", "state": ["text": .slotValue(run.answer)]])
            {
                run.drawn = tree["root"]
            }
            run.done = true
        }
    }
}

@MainActor
func registerAskPanes(_ m: FrameManager) {
    m.register("ask-run") { _, c in AnyView(AskPane(ctx: c)) }
}

/// The question asked in this window, and its answer as it comes in.
struct AskPane: View {
    let ctx: PaneContext

    var body: some View {
        if let run = ctx.session.customModel(as: AskRun.self) {
            AskRunView(run: run, ctx: ctx)
        } else {
            Text("Nothing has been asked.").foregroundStyle(.secondary)
        }
    }
}

struct AskRunView: View {
    let run: AskRun
    let ctx: PaneContext

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(run.question).font(.title2.weight(.semibold)).textSelection(.enabled)
            HStack(spacing: 8) {
                Text(run.modelUsed ?? run.model).font(.caption.monospaced()).foregroundStyle(.secondary)
                if !run.done {
                    ProgressView().controlSize(.small)
                    Text(run.answer.isEmpty ? "reading the wiki…" : "answering…").font(.caption).foregroundStyle(.secondary)
                }
            }
            if !run.seeds.isEmpty {
                // where the reading began: each a page to open
                // as many to a line as fit (a phone's width holds few)
                FlowLayout(spacing: 6) {
                    Text("seeded from").font(.caption.smallCaps()).foregroundStyle(.secondary).fingerSized(alignment: .leading)
                    ForEach(Array(run.seeds.prefix(6).enumerated()), id: \.offset) { _, seed in
                        let ref = seed["ref"]?.string ?? ""
                        Button(seed["title"]?.string ?? ref) { Task { await ctx.session.follow("/" + ref) } }
                            .buttonStyle(.plain).foregroundStyle(.tint).font(.caption)
                            .fingerSized()
                    }
                }
            }
            if !run.read.isEmpty {
                DisclosureGroup("consulted (\(run.read.count))") {
                    VStack(alignment: .leading, spacing: 2) {
                        ForEach(Array(run.read.enumerated()), id: \.offset) { _, line in
                            Text(line).font(.caption.monospaced()).foregroundStyle(.secondary)
                        }
                    }
                }
            }
            if !run.reasoning.isEmpty {
                DisclosureGroup("reasoning") {
                    Text(run.reasoning).font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
                }
            }
            if let drawn = run.drawn {
                ctx.draw(drawn)
            } else if !run.answer.isEmpty {
                Text(run.answer).textSelection(.enabled)
            }
            if let notice = run.notice { Text(notice).font(.callout).foregroundStyle(.secondary) }
            if let error = run.error { Label(error, systemImage: "xmark.octagon").foregroundStyle(.red) }
            if run.done, !run.answer.isEmpty {
                Button("Save to the Wiki…") { ctx.run(["ask-file", .value(run.proposedName)]) }
            }
        }
        .frame(maxWidth: 760, alignment: .leading)
        .padding()
    }
}
