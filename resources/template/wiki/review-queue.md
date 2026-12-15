# Review queue

Questions the LLM could not settle from the sources, put to the operator, who answers in
words that become facts (the author's instruction).

Linting or ingesting, the LLM meets things it must not decide by itself: a claim no source
in the knowledge base supports, two sources that disagree, a transcription that looks
wrong, a gap only the operator can fill. Guessing would put an unsourced claim on a page;
a line in the log is never read again. So it files an **item**, and the items are a queue
the operator works through at `/ui/review`.

## An item is a graph entity

Each item is one committed file, `graph/review/<id>.json`: a single entity map in the
graph's vocabulary, like a page summary ([[graph-store]]). The id is a hash of the
question, so the same question filed twice is one item.

| Attribute | Holds |
|---|---|
| `:node/ref` | `review:<id>` — an item has no page; its namespace is its type, `review` (a `record`) |
| `:review/question` | the question, one line |
| `:review/detail` | what was found, and where |
| `:review/kind` | `unsourced`, `contradiction`, `transcription`, `gap`, `question`, `promotion` or `stereotype` |
| `:review/promotion` | of a promotion only: the proposal, as JSON (see "Promotions" below) |
| `:review/revises` | of a promotion only: the promotion sent back that this one revises |
| `:review/about` | the pages (or other things) concerned |
| `:review/status` | `open` → `answered` → `resolved` |
| `:review/raised`, `:review/resolved` | the days |
| `:review/answer` | the fact(s) the operator stated in reply |
| `:review/critique` | of a promotion sent back: the answer's fact, a critique for the generalizer |
| `:review/resolution` | what was done about it |

The pipeline loads them (its "review queue" transaction), so the queue is a query:
`[?r :entity/isa "open-review"]` finds what waits for the operator and
`"answered-review"` what waits for the LLM — two computed types declared in
`graph/types.json`. An item is never deleted: with its answer it is the record of why a
page says what it says.

## Answering is stating a fact

The operator's answer is a fact like any other the operator states. Recording it appends
a line to the facts — `In reply to review:<id> (<the question>): <the answer>` — so it has
an id and can be cited, links that fact from the item, and marks the item `answered`. The
LLM then does what the answer says (corrects the page, citing `[[facts#<id>]]`) and marks
the item `resolved`, saying what was done.

```
bin/wiki review                      # open and answered items
bin/wiki review add "question" --about REF [--about REF]... --kind K --detail "what was found"
bin/wiki review reply ID "answer"    # the operator's answer, from the command line
bin/wiki review resolve ID "what was done"
bin/wiki review list --all | --open | --answered | --resolved
bin/wiki review show ID
```

## Promotions

An item of kind `promotion` asks the operator whether to change a stereotype of the frame
harness as a generalizer world proposed (frame-store-harness-for-llm-agents, "A
stereotype changes through promotion"; ticket:dc107616; the author's instruction). Only `frame
write --apply` of that world files one, with the proposal on the item
(`:review/promotion`): the stereotype, what it was composed against (its commit and
fingerprint), the exact tx-data, the worlds it rests on and the world that proposed it.
`review add --kind promotion` refuses, since such an item would hold no proposal. The detail
shows what would change, slot by slot, and the worlds it rests on.

The operator answers as for any item. **An answer whose first word is `accept` (or `yes`)
accepts the promotion; one whose first word is `reject` (or `no`) rejects it;** anything
after the first word is the operator's reason, kept in the fact. Then `bin/wiki frame promote
ID --apply` acts on the answer. An accepted promotion has its tx-data staged, citing the
answer's fact, for `stage commit`, unless the stereotype has changed since the proposal was
composed: then it is refused, and the generalizer runs again over the stereotype as it now
is. A rejected one stages nothing. Either way the item is resolved, saying what was done.

**An answer that begins with neither word is a critique of the proposal, and goes back to
the generalizer** (the author's instruction, ticket:a189d573). `frame promote ID --apply` records
the answer's fact on the item as its critique (`:review/critique`), stages nothing, and
resolves the item as sent back to the generalizer. It prints the command that runs the
generalizer again: `bin/wiki frame run generalize-frames "…" --data <each world the
promotion rested on> --data review:<id> --model ID`. The model is left for the operator to
name, and nothing runs a model on its own. Given as data, the item is a document for the new
world: what to do with it, the question and detail, the operator's words and the proposal as
filed. Its token may read the item, because review items are not kept from a world. If the world proposes again, its
promotion names the item it revises (`"revises": "review:<id>"`). The built-in validator
`revises` holds it to an item that is among its task's data, is a promotion of the same
stereotype, and was sent back with a critique. `frame write --apply` files the revised
promotion as a new item. That item cites the old one (`:review/revises`, also among what it
is about), its detail says which item it revises, and it is held to the same gate as any
promotion, independence included.

## Stereotypes that keep failing

An item of kind `stereotype` is filed by the cleanup `cleanup-validators` for each finding
of the health check `failing-validators`: a stereotype whose worlds keep failing one of its
validators, 3 of the last 5 that it judged (frame-store-harness-for-llm-agents, "The
workers are cleanup stereotypes"; ticket:2e328aca). The item is about the stereotype, the
validator and the worlds, and asks whether the stereotype, the validator or the worlds are
at fault. Answering it changes nothing by itself. A change to the stereotype that follows is
a promotion, and goes through the gate above.

## The page

`/ui/review` is a [[moldable-ui]] document, `review` (one the program comes with): three tables (waiting for
you; answered, waiting for the LLM; resolved) and an inspector beside them. A click on a
question opens it there through two views of the type `review`:

- `review-brief` — the question, its kind and status, what it is about. Useful by itself
  (a tab of the inspector anywhere an item appears).
- `review-card` — the brief view, then what was found, the answers so far, and a box to
  answer in.

The card is built from the brief view, as the wine card is built from the wine summary:
larger views are composed of smaller ones that are useful standing alone
(the author's instruction).

The box is the `:reply` gadget. Its button names the global `reply` command, and the
command loop adds what was typed as the last argument; the command's one effect,
`[:reply object text]`, posts to `POST /api/reply`, which needs the `annotate` operation
(a reply is the operator's note on something shown). The server records the fact, waits
for the graph to be rebuilt, and the page is redrawn: the question has moved to
"answered" and shows the fact. A reply to anything that is not a review item is recorded
too: of a ticket, as a note on it ([[tickets]]); of anything else, as a fact that names it
(`About [[ref]]: …`).

**Resolving from the page.** Over the question being read is a button, *Resolve…*: the
document's command `resolve` (`ticket:70d62a9f`, the author's instruction), as the tickets
board has its three ([[tickets]], "Starting, closing and dropping from the board"). It
needs the `change` operation and applies while the question in the slot is not
resolved (`:when`), so with none being read, or on a resolved one, it is drawn
disabled. The button gives it the question (run with nothing given, it takes the one in
the slot); what was done about it is asked for in a sheet, which is the view
`review-resolve-values` — the question over one labelled field (`ticket:6c3b73bb`;
[[moldable-ui]], "A view accepts a document's own command"). Its effect, `resolve-review`, posts `{object, text}` to `POST
/api/review-resolve`, which asks `change` of the request's token narrowed to that item
and does what `bin/wiki review resolve` does — refusing an empty resolution and, asked
from a page, an item resolved already (409). The status is not an attribute a view may
`change`: a resolution is the status and what was done, together.

**Answering stays the operator's.** Nothing was added for it: the answer is the `:reply`
box, the `annotate` operation, and an agent never records one.

## Where it fits

- **Lint and ingest** file an item instead of leaving an unresolved finding in the log.
  The first fifteen came from the lint of 2026-11-27.
- **At the start of a session** the LLM runs `bin/wiki review list --answered` and acts
  on what the operator has answered.
- The code is `wiki.review` (`libs/wiki/src/wiki/review.clj`); the endpoint and its operation are in
  `wiki.server`; the gadget and effect in `wiki.ui` and `wiki.ui.client`.

## See also

- [[tickets]] — the work the other way: the same pattern
- [[graph-store]] — the graph the items live in; `graph/summaries/` is the same pattern
- [[moldable-ui]] — documents, views found by type, gadgets and commands
- [[command-reference]] — every command

## Sources

- [[facts#f9185601]] (this documentation came with the tool)
