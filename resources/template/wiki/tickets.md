# Tickets

The work on a knowledge base and on its tool, tracked in the knowledge base itself: what is
to be done, what is being done, and what was done and why. The operator suggested it: use
the wiki for its own project management (the author's instruction).

A ticket is the [[review-queue]]'s pattern turned the other way. A review item is a
question the LLM puts to the operator; a ticket is work the operator (or the LLM) puts on
the list. Both are records in the graph, shown by a [[moldable-ui]] document, and both turn
what the operator says about them into facts.

## A ticket is a graph entity

Each ticket is one committed file, `graph/tickets/<id>.json`: a single entity map in the
graph's vocabulary. The id is a hash of the title, so the same work filed twice is one
ticket.

| Attribute | Holds |
|---|---|
| `:node/ref` | `ticket:<id>` — a ticket has no page; its namespace is its type, `ticket` (a `record`) |
| `:node/title` | the title, one line |
| `:ticket/detail` | what it asks for |
| `:ticket/kind` | `feature`, `bug`, `chore` or `idea` |
| `:ticket/status` | `open` → `doing` → `done`, or `dropped`; reopened, `open` again |
| `:ticket/about` | the pages (or other things) the work concerns |
| `:ticket/after` | the tickets it waits on |
| `:ticket/part-of` | the larger ticket it is a part of |
| `:ticket/cites` | the facts it was asked for in: its ground truth |
| `:ticket/note` | the facts the operator stated about it since |
| `:ticket/assignee` | who is doing it: the agent or person that started it (kept when it closes, as who did it) |
| `:ticket/opened`, `:ticket/started`, `:ticket/closed` | the days |
| `:ticket/outcome` | what was done (its commits, the pages changed), or why it was dropped |

The pipeline loads them (its "tickets" transaction, built by the same code as the review
queue's), so the board is a query: `[?t :entity/isa "open-ticket"]`, `"active-ticket"`
and `"closed-ticket"` are computed types declared in `graph/types.json`. A ticket is never
deleted: closed, it is the record of why the work was done.

## The command

```
bin/wiki ticket                       # open and doing
bin/wiki ticket add "title" [--kind K] [--about REF]... [--after ID]... [--part-of ID]
                  [--cites facts#ID]... [--detail T]
bin/wiki ticket start ID --as NAME    # take it; refused if it is already assigned
bin/wiki ticket stop ID --as NAME     # give it back: open again, no assignee (--force: whoever has it)
bin/wiki ticket done ID "what was done"
bin/wiki ticket drop ID "why"
bin/wiki ticket reopen ID
bin/wiki ticket list --all | --open | --doing | --done
bin/wiki ticket show ID
```

Work asked for that outlasts a session is filed with `--cites` naming the fact that asked
for it; closing it names the commits. `--help` (or `-h`) at any subcommand prints the usage
line without writing a ticket, and unknown `-` flags fail with usage rather than being taken
as a title (`ticket:d5ca1cc9`, part of `ticket:f09e6a1e`).

## A ticket is a lock

Agents working on the same knowledge base keep out of each other's way through tickets
(the author's instruction). Starting a ticket names who takes it (`--as NAME`, required) and is
refused — with who has it, and since when — when the ticket already has an assignee, when it
is marked `doing` without one (from before there were assignees), or when it is closed
(`reopen` it first). So of two agents that go for the same work, one gets it and the other
is told to find something else.

- `stop ID --as NAME` gives a ticket back: open again, its assignee and start day cleared.
  Only who has it may give it back; `--force` does so whoever has it — for a ticket left by
  an agent that is gone, and only on the operator's word.
- `reopen` clears the assignee too; `done` and `drop` keep it, as the record of who did the
  work.
- The check and the write are one step, under a lock on the tickets' directory
  (`graph/tickets/.lock`, a file lock, ignored by git): it holds between processes as well
  as threads, so two `wiki ticket start` run at the same moment in one checkout cannot both
  succeed (the tests race eight threads; two separate processes were raced by hand). Filing
  (`add`) and noting take the same lock, so neither writes over a start. Checkouts on
  different branches are not covered: they meet only when merged, and a merge of two
  assignees is a conflict in the ticket's file, settled by hand.

## The board

`/ui/tickets` is the document `tickets` (the program's, `libs/wiki/resources/wiki/ui/`): what is being done, what is open, and a button to file a
ticket, with an inspector beside them; below, what was done or dropped. A click on a ticket
opens it in the inspector through two views of the type `ticket`:

- `ticket-brief` — its status, kind and day, the work, what it is about, what it waits on
  (with their statuses) and what it is part of. Useful by itself.
- `ticket-card` — the brief view, then what it asks for, its parts, the operator's words it
  was asked in, the notes since, a box to add a note in, and what was done.

**Filing from the board.** The button names the global `file-ticket` command with no
arguments, so the command asks for its title and detail in a sheet (in the browser and in
the native apps alike). Its effect posts to `POST /api/ticket` (the `annotate` operation):
the server records the operator's words as a fact (`Ticket: <title> — <detail>`), files the
ticket citing it, waits for the graph and the board is drawn again.

**Moving a ticket from a view.** A ticket's status is an attribute a view may change
(`":graph/writable": true` in the schema, its values `open`, `doing`, `done`, `dropped`), and
the schema says which status follows which — its *moves* (`:graph/moves`; [[moldable-ui]],
"Moves declared in the schema"; `ticket:e55c0e87`, the author's instruction). They are what
`bin/wiki ticket` allows:

| Move | From | To | Asks for |
|---|---|---|---|
| Start | `open` | `doing` | who takes it (`:ticket/assignee`) |
| Done | `open`, `doing` | `done` | what was done (`:ticket/outcome`) |
| Drop | `open`, `doing` | `dropped` | why not (`:ticket/outcome`) |
| Give back | `doing` | `open` | — |
| Reopen | `done`, `dropped` | `open` | — |

The moves are entities of the graph (`:move/*`, one per value a move goes from), and the
ticket's view, `ticket-card`, offers those that go from where the ticket stands, under its
brief — the framework's `object-moves`, which names no attribute: an open ticket shows
*Start…*, *Done…* and *Drop…*, one being done *Done…*, *Drop…* and *Give back*, a closed one
*Reopen*. A move that asks for nothing is the framework's `change` command, one attribute
from the value the view saw to another ([[moldable-ui]], "A view changes the object it
presents"; `ticket:01b79c6b`); one that asks is its `move` command, which asks for the value
in a sheet and sends it with the change. Both need the `change` operation on the ticket
(`POST /api/change`, the token narrowed to it), so a session that may not change anything
is drawn them disabled.

Each is a compare-and-set, and the server holds it to the moves: "Start" on a ticket that
is not open is refused and the view says what the ticket's status is instead; a change of
the status that is no move (open to done with nothing said) is refused too. The wiki's
writer for tickets (`wiki.tickets/change!`) sets what follows, as the command line does: to
`doing`, the day and the assignee (who the move was told takes it); to `done` or `dropped`,
the day closed and the outcome; to `open`, nothing of a start or a closing is left. It
compares once more under the tickets' lock, and, as `start` does, a ticket someone has does
not start (409).

This knowledge base's own board (`ui/tickets.edn`) and its `subticket-view` offer the same
moves. The view's row of kind, ref and status has a menu labelled *Status* where a menu of
the statuses was (the author's instruction): the moves gadget drawn as a menu
(`[:object-moves {:object [:prop :object] :control "menu" :label "Status"}]`,
`ticket:761c71d4`, the author's instruction). It shows the status the ticket holds and offers
only the moves from it, labelled as the moves are — *Start…*, *Done…*, *Drop…* on an open
ticket, *Done…*, *Drop…*, *Give back* on one being done, *Reopen* on a closed one — and
choosing one makes that move: one that asks for something asks in its sheet (cancelled,
the menu is back on the status held), one that asks nothing changes the status at once
([[moldable-ui]], "Or a menu of them"). A plain menu of every status, as there was, could
not ask what a move asks for; for a while (`ticket:e55c0e87`) the view had the moves as
buttons in its place, which the operator had not asked for. The board's buttons over the
view are gone, its own `start`, `done` and `drop` commands and their three sheets with them
(`ticket:e55c0e87`).

**Starting, closing and dropping from this knowledge base's board.** *(Before the moves: no board has these now.)* Over the ticket
being read the board has three buttons — *Start…*, *Done…*, *Drop…* — for the moves that say something a
change of one attribute cannot: who takes the ticket, what was done, why not
(`ticket:70d62a9f`, the author's instruction). They are commands of the document `tickets`
(`:ui/commands`: `start`, `done`, `drop`):

```edn
:start {:doc "Start this ticket: take it, saying who you are"
        :args [[:ticket :ticket {:slot :ticket}] [:who :any]]
        :do [[:start-ticket :ticket :who]]
        :ops ["change"]
        :when {:query [:find ?t . :in $ ?t :where [?t :ticket/status "open"]]
               :inputs [[:state :ticket]]}}

[:button {:command [:start [:state :ticket]] :label "Start…"}]
```

- **Each says when it applies** ([[moldable-ui]], "When a command is enabled"): it needs
  the `change` operation, and its `:when` asks about the ticket in the board's slot —
  `start` an open one, `done` and `drop` one that is open or being done. So with no
  ticket being read the three are drawn disabled; on a ticket someone has, *Start…* is;
  on a closed one, all three. Nothing shows or hides them by hand.
- **Each asks for what it lacks in a sheet.** The button gives the command the ticket
  being read (run with nothing given — the palette — it takes the ticket from the
  board's slot: `{:slot :ticket}`, `ticket:44fe1cd9`); the value it was not given —
  who, what was done, why — is asked for in a sheet that is a view of its own
  (`ticket-start-values`, `ticket-done-values`, `ticket-drop-values`: the ticket's
  title over one labelled field; each `:accepts {:command … :ui :tickets}`,
  `ticket:6c3b73bb`; [[moldable-ui]], "A view accepts a document's own command").
- **Each ends in a route of the server's**, which does what the command line does and
  refuses as it does: `POST /api/ticket-start`, `/api/ticket-done`, `/api/ticket-drop`,
  each `{object, text}` — the ticket's ref and what was said. `start` is
  `wiki.tickets/start!` with the name given: **the lock holds** — a ticket that has an
  assignee, or is being done, does not start (409, saying who has it and since when),
  and who takes it must be said. `done` and `drop` need their words, and, asked from a
  page, refuse a ticket that is closed already (409): the page may show it as it was.
  A refusal is said in a sheet; otherwise the graph is waited for and the board drawn
  again. The effects are `start-ticket`, `finish-ticket` and `drop-ticket`
  (`wiki.ui`'s table; `wiki.ui.shell` in the browser, WikiKit's `Writing.swift` in the
  apps).
- **The operation is `change`, on that ticket.** The routes ask what `POST /api/change`
  asks: the request's token narrowed to the object the body names
  (`wiki.server/authorize-change!`, `wiki.cap/scoped?`), never the token as it came. A
  `Moldable-Scope` header, where one is sent, must name the same object.
- **Why these are not the `change` command.** A view writes to the graph only by
  `change`: one attribute, from the value it saw to another. Starting a ticket for
  someone named, or closing it with what was done, writes two things that belong
  together (the status and the assignee; the status and the outcome), and the first
  must be refused by who has the ticket, not by what its status was. So they are
  commands of the document with routes of their own, as filing a ticket is.
- **Give back and Reopen were buttons of the program's board** (`ticket:6c3b73bb`; the
  ticket's moves have taken their place, `ticket:e55c0e87`).
  Giving a ticket back and opening a closed one again say nothing more than the new
  status, so each is one `change` of it, from where the ticket must stand to `open`:
  the commands `give-back` (from `doing`), `reopen` (from `done`) and `reopen-dropped`
  (from `dropped` — two commands, since the value a `change` moves from is written in
  the command). Each needs `change` and is enabled only for a ticket that stands so
  (a `:when` about the ticket it is given). `wiki.tickets/change!` writes what follows
  from the status, as for the status menu: opened again, a ticket has no assignee and
  no day it was started or closed. From the page, giving back does not ask who has the
  ticket; `bin/wiki ticket stop` does.
- This knowledge base's own board (`ui/tickets.edn`, which takes the program's place
  here) had the first three commands and buttons, over its `subticket-view`; it offers
  the moves now, in the view's Status menu (`ticket:761c71d4`).

*Not done.* None takes a place in the toolbar. From a page, giving a ticket back does not
ask who has it (`bin/wiki ticket stop` does), and `done` and `drop` are not refused by who
has the ticket.

**A note** is the `:reply` gadget, as a review item's answer is: `POST /api/reply` with a
ticket's ref appends `About ticket:<id> (<title>): <text>` to the facts and links the fact
from the ticket.

**The board shows the graph, the command the files.** `bin/wiki ticket list` reads `graph/tickets/*.json` as they are; the board (in the browser and in the native apps) reads the built graph. A ticket filed from the board is in the graph at once, since the server rebuilds it after its own writes; one filed, started or closed from the command line is written to its file and nothing else, so a running server notices: before it answers anything read from the graph it compares the time of `graph/tickets/` and `graph/review/` (each write moves a file into place, which stamps the directory) with when the graph was last built or a rebuild last asked for, and starts a rebuild if either is newer. The request is not kept waiting for it (the author's instruction): it is answered from the graph as it was, the answer says a rebuild is under way, and the browser draws the board again when it has ended ([[viewer]], "A rebuild under way"), so the board follows the command line by as long as a rebuild takes; with no server running the graph is brought up to date by the next `bin/wiki build-index`, as before (`ticket:c1030246`, the author's instruction).

## In a new knowledge base

`wiki init` ships only the tickets a view names as its example, when they are about Meta
pages alone — the rest of the work is this knowledge base's — and without the facts they
cite, which are this knowledge base's too. So the views' invented example (`ticket:c01fe636`,
about [[example-recipe]]; `ticket:11b3e692`) is there in a new knowledge base, and nothing of
this knowledge base's own work.

## Where it fits

- The code is `wiki.tickets` (`libs/wiki/src/wiki/tickets.clj`); the endpoints are in
  `wiki.server`, the global command (`file-ticket`) and the effects in `wiki.ui` and
  `wiki.ui.shell`, and in the apps in WikiKit's `Writing.swift`; the board's own
  commands are in the document.

## See also

- [[review-queue]] — the questions the other way; the same pattern
- [[graph-store]] — the graph the tickets live in
- [[command-reference]] — every command

## Sources

- `libs/wiki/src/wiki/tickets.clj`; the documents `tickets`, `ticket-brief` and `ticket-card` in `libs/wiki/resources/wiki/ui/`
- `graph/schema.json` (`:ticket/status`'s `:graph/moves`)
- [[facts#f9185601]] (this documentation came with the tool)
