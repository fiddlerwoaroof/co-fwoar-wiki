# Moldable native

**Status: plan, 2026-12-02; revised the same day to CLIM's vocabulary and to the captured
Iroh documentation. Phase 1 begun the same day (the author's instruction): the pane tree is built
and served (see [[moldable-ui]]). Then `libs/moldable-native` was made, with
the core compiled for a JavaScript engine and the conformance tests: the core's pane trees
equal the server's for the framework's documents, and the browser's equal the server's for
all of this knowledge base's. Then the framework's region, input, menu,
inspector and columns were given native panes. Then phase 2 was built: the
`MoldableKit` Swift package, with the SwiftUI port drawing the framework's UIs on the Mac
over HTTP. Then phase 3: the Mac app copies a server's graph, components and
UIs and reads them offline, and answers the documents' tested translators on the device.
Then phase 4 was begun: the port on iOS, with phone layouts, and the generic
iOS app; and finished with Markdown drawn natively and the wiki's own app,
for the Mac and iOS. Then phase 5 was begun: the server's side of Iroh —
HTTP over an in-JVM endpoint, the `endpoint` and `once` caveats, the device registry and
pairing; and continued with the apps' side: MoldableIroh, the device's key
in the Keychain, and pairing by scanning the code. Then (the author's instruction) the wiki's app was
made to read offline: the wiki's pages drawn on the device by the wiki's own core, from a
copy kept per server. Next: a run against the operator's own server.** The plan covers a native iOS app for the wiki, and a
native macOS renderer, that draw [[moldable-ui]] documents with the platform's own controls
instead of a web view. The app reaches the wiki's server over iroh, a peer-to-peer QUIC
transport that dials a machine by its key. The renderers become a fifth library under `libs/`,
`libs/moldable-native` (`co.fwoar.moldable-native`), to be split out later like the other
four (the author's instruction).

The design is told in CLIM's terms (the author's instruction, the author's instruction). A
document becomes a **pane tree** that no platform owns. A **frame manager** decides, for each
abstract pane, which concrete one a platform draws. A **port** draws on one platform: HTML,
SwiftUI or AppKit. The moldable UI framework already takes its interaction model from CLIM
(presentations, translators, the command loop); this plan carries that through to its
output.

## Where we start from

- A UI is an EDN document: sources (Datalog queries), a layout of components, state, commands
  and translators. `co.fwoar.moldable.ui/render` draws it as a pure function of
  (document, library, state, snapshot). The `:render` function of each registered component
  **returns an HTML string** ([[moldable-ui]]). In CLIM's terms there is one port, fused into
  the components themselves, and nothing between the document and the HTML that another port
  could take. That gap is the main thing this plan has to fill.
- The portable core (`ui.cljc`, `views.cljc`, `interact.cljc`, `graph.cljc`, `api.cljc`)
  already runs in two places: the JVM, and the browser through `wiki.ui.local`. In the browser
  it loads `graph/db.json` into datascript and answers each capability (`:text`, `:listing`,
  `:search`) from an address a reader may fetch. A share link draws its views this way
  ([[share-edge-mirror]]).
- Interaction is CLIM's and is data: presentations with types, a command table, gestures
  resolved by `co.fwoar.moldable.interact`. That namespace is portable and already tested on
  the JVM.
- The wiki has met these terms before. The JavaScript CLIM port narrows a port "from a
  display-server connection" to a factory for DOM elements (clim-js-spec-mapping,
  DEV-001). In CLIM an abstract gadget (`push-button`) resolves to a concrete one
  (`push-button-pane`) through the frame manager (clim-gadgets).
- Access is by macaroon capability tokens. A new caveat belongs in `co.fwoar.moldable.cap`,
  never in an app ([[clojure-backend]]).

## The CLIM mapping

| CLIM | Here |
|---|---|
| application frame and its panes, abstract | the **pane tree**: the document expanded, its sources bound, as data |
| output records with presentations | the rows and presentations inside a view's pane |
| abstract gadgets (`push-button`, `text-field`) | a control pane's **gadget**: its class and callbacks, each a command (below) |
| frame manager: abstract → concrete pane | each port's **frame manager**, a registry from tag to concrete drawing, with the HTML island as its fallback |
| port, graft, medium | a **port**: HTML (`render` today), SwiftUI (iOS and macOS), AppKit (macOS) |
| command loop, command tables, translators | `co.fwoar.moldable.interact` and `ui/table`, the same on every port |
| input context, pointer documentation | the applicability test, run by the core whichever port asks |
| a port's gestures (pointer buttons, modifiers) | each port's **table of events to gestures**; the core says them in the port's words |

### Gadgets and gestures

How native controls become CLIM gadgets and how a platform's events reach the translators
(the author's instruction):

- **A gadget is data.** A control pane carries `"gadget"`, made by
  `co.fwoar.moldable.ui/gadget`: a class and callbacks, each a command, named as the browser's
  markup names them. `push-button` has `activate`, run as it is (`data-command`).
  `text-field`, `text-area` and `option-pane` have `value-changed`, run with the new value
  last (`data-value-command`), marked as a plain value (`=…`) where `plain` says so. A gadget
  also holds what it shows (`label`, `value`, `options`, `none`, `placeholder`, `lines`).
  `:button` is a push-button, `:input` a text field or area, `:choose` an option pane. The
  clear and close buttons of `:value`, `:inspector` and `:columns` are push-buttons. A port
  draws each class once (`GadgetView`, `DismissGadget` in `MoldableSwiftUI/Gadget.swift`) and
  runs its callbacks through the one command loop. No pane knows its command except through
  its gadget, so choosing "—" now sends what the browser sends (the empty value), where the
  Swift port used to send a `clear-slot` of its own.
- **Events to gestures are one table per port**, in `PresentationView`:

  | event | gesture |
  |---|---|
  | a click or a tap | `select` |
  | ⌥-click (Mac) | `describe` |
  | a right click or a long press | `menu`: the context menu |
  | a click where `select` does nothing | `menu`, as a popover: a finger's route |
  | hover (Mac) | the pointer's line, as the tooltip |

  The menu's entries are also the presentation's accessibility actions.
- **The core says the gestures in the port's words.** `menu` and `pointerDoc` take
  `{gesture words}` (`interact`'s env `:labels`; without it, the browser's "click",
  "alt-click", "right-click"). The Mac says click, ⌥-click and right-click. A touch screen
  says tap and long press and has no word for describe, so the pointer's line leaves describe
  out and its commands stay in the menu.
- **The input context.** When `run` answers `"wanting"`, the session holds the argument
  (`Session.wanted`):
  - **An object is pointed at.** `accepting` names its type and the core's `gesture` and
    `menu` are asked in that context, so only what answers the argument is sensitive. A
    gesture answers with the translator's result and runs no command of its own. A banner
    says the core's `acceptPrompt`, with Cancel (Escape).
    - **Or it is named** (`ticket:0db4d0d2`, the author's instruction). Pointing cannot reach an
      object that is not on the screen. The core's `"wanting"` carries `"naming"`: what to
      ask in a sheet of one field (an `"asking"` that names no command, so the sheet is
      the argument's own — the view that accepts its type, else a field completing among
      the type's objects, [[moldable-ui]]). The banner has **Name It…** (the key `/`)
      beside Cancel: `Session.nameWanted()` shows that sheet as any other
      (`Session.asking`, marked as naming), and accepted, the core's `named` turns what
      its field holds into the object, which is given as one pointed at is
      (`give`). Cancelled or left empty, the object is still wanted and pointed at.
    - **Or the one offered is taken** (`ticket:16b77f7a`, the author's instruction). The loop
      keeps a **history of presentations** — what was last pointed at, the newest first
      ([[moldable-ui]]) — and `"wanting"` carries `"default"`: the last of them that can
      be of the argument's type. The loop is a function, so the history is held where
      it is called: the core keeps it (`co.fwoar.moldable-native.api`, for as long as it
      runs, shared by every frame) and `run` both adds to it (`loop/pointed`: the
      presentations the command was given — a translator's `"object"`, a drop's
      `"target"`, what answered an argument) and reads it. **No port keeps a history or
      decides what fits.** The banner shows **Use ‹its title›** (Return) when there is
      one: `Session.takeOffered()` gives it as an object pointed at is. A sheet's field
      for an object the command lacks is proposed the same (`"asking"`'s `"value"`).
- **Every command by name: the palette** (`ticket:16b77f7a`). The command
  `command-palette` is in every table, with a place in the menu bar (*Go ▸ Commands…*,
  ⇧⌘P) and in a toolbar (`:toolbar "primary"`, the symbol `command`). Its effect,
  `palette`, is the host's: the session opens the palette (`Session.paletteOpen`), a
  sheet with a field and the list the core gives for what is typed (`Core.palette`,
  the loop's `palette`: the same list, in the same order, as the browser's — given the session's `tested`
  answers, so a command that is not enabled is not in it). A command
  chosen (`Session.runFromPalette`), or Return for the row selected (`acceptPalette`:
  the first of what was typed, until an arrow key moves the selection —
  `Session.paletteStep`, the core's `paletteStep`, which steps as the browser's
  arrow keys do; `ticket:c033c876`), is run
  by `Session.run` with nothing given, as its menu item runs it: what it lacks is
  asked for as above. It does not open while an object is pointed at or a sheet asks.
  A command bound to several chords (`:keys` a vector) takes the first as its menu
  item's shortcut.
- **A key pressed with no modifier is the loop's too** (the author's instruction). A command's `:key` is one character or a key the framework names
  (`co.fwoar.moldable.interact/named-keys`: `Home`, `End`, `PageUp`, `PageDown`, as the
  web's `KeyboardEvent.key` calls them). A port's key monitor must say whether a press is
  its own before it could ask, so the core works out with the table in force which keys
  run what (`interact/bare-keys`, the loop's `bare-keys`, `moldableCore.bareKeys`;
  `Session.command(forKey:)`, beside the commands that are disabled) and the port names
  the key pressed and reads it (`Session.press`). On the Mac a local key-down monitor of
  the window does so (`KeyPress.name`), unless an editable text view or a field has the
  keyboard — a key pressed there is the field's — and a press that runs nothing is left
  to the platform; on iOS (an iPad with a keyboard) the named keys are `UIKeyCommand`s,
  under the system's text behaviour. A chord is still the menu bar's and the toolbar's.
  The wiki's frame binds the four keys in the table of its main column, `:main`, which
  `:page` inherits ([[viewer]]): `scroll-top`, `scroll-bottom`, `scroll-page-up`,
  `scroll-page-down`, each the framework's `[:scroll where]` effect. The session records
  it (`scrollAsked`, `scrollings`) and the main scroll moves its platform scroll view —
  the one the SwiftUI `ScrollView` is drawn in (`mainScroll`, `MainScroll.swift`): to the
  top, the end, or a page as the platform pages one (all of what is in view but a strip).
  - **A value is asked for in a sheet of all the command's arguments**, as the browser asks
    (the author's instruction). The core's `run` answers `"asking"` when a value (type `any`) is lacking, or
    the command always asks (`:sheet`), and it has not been asked yet. The answer lists
    every argument with what the command already has for it.
    - The session (`Session.asking`) shows the view that `:accepts` the command. It comes
      from the server (`/api/ui-accept?format=panes`), or is drawn by the core over the copy
      of the graph when the server cannot be reached (`acceptPanes`). Where no view
      accepts it, the sheet has a field for each argument.
    - An argument that says its kind (`"is"` in what the core answers, from a spec
      `[name :any "kind"]`) is asked for through the view that `:edits` that kind, where
      that view is made of gadgets a port draws: it stands in the sheet in the field's
      place and its gadget holds the value under the argument's own live name
      (`ticket:ce39652f`, the author's instruction; [[moldable-ui]]). `Core.specs(of:)` sends
      the kind with the signature; `Core.editPanes(kind:value:)` is such a view by itself.
      A value of the attribute another argument names says `{"of": argument}` as its
      `"is"` (the `change` command's new value): `Core.specs(of:)` sends it whole, and
      the sheet's maker reads what it is from that attribute (`ticket:47fddf90`).
    - A value edited in place (an `:edit` pane, `ticket:47b81678`; [[moldable-ui]]): the
      pane says the live name its child's gadget holds the value under (`"edits"`), the
      command a new value runs (`"changed"`) and the value as drawn. `EditPane` draws the
      child and a button *Set*; `Session.commit(live:)` runs the command with what is
      held, last, as a plain value, and lets it go (`Session.editing(live:)` finds the
      pane, `uncommitted(live:)` says whether there is anything to give). A menu's
      choice is given as it is made, a field's text on Return. Where the value is
      read from a source (`:current`, `ticket:dce27dd6`) the pane's `"value"` is what
      the query found and `"changed"` already ends with it, tagged — the command is
      given the held value, then the new one.
    - A sheet follows the fields that decide how another of its values is asked for
      (`ticket:9f5e3fee`; [[moldable-ui]]): a gadget says `"decides"`, the session
      keeps what each held when the sheet was made (`Asking.decided`) and what the
      loop asked (`Asking.asked`), and `acceptSheet()`, while one holds something else
      (`sheetIsStale`), asks for the panes again with what the gadgets hold
      (`followSheet()`) and leaves the sheet up — what was typed kept.
    - The view's `:field` and `:menu` are gadgets that hold their own value: what is typed
      or chosen is a live source of one row under the gadget's live name (`Session.setLive`,
      `held`; since `ticket:3f855b1a` not a map of its own, below).
    - A field that accepts only what it offers is a menu of its options; one whose
      source holds more than a browser's field is sent (its gadget says `"complete"`)
      is a button that opens a list searched as it is typed in — those that fit, found
      by the core as the server finds them for the browser's field (`loop/completions`,
      `Core.completions`, `Session.completions(of:for:)`), the first fifty with how
      many there are (`ticket:c425d2f6`, the author's instruction; [[moldable-ui]]). **Online
      the list is the server's** (`ticket:77a985ee`, the author's instruction): the picker
      asks the graph function `options` as the browser's field does
      (`Session.completions(asking:for:)`: `GET /api/graph?fn=options`, through
      `Transport.read`, with the query and inputs the gadget's `"complete"` names and
      what was typed; the limit is the server's), once typing has rested 200 ms, and
      an answer to what is no longer typed is not shown. So it finds among all the
      source holds now, an object made since the sheet was drawn included; what a
      value chosen there is called is kept with the choice. Until the answer comes,
      and wherever the server is not asked or does not answer — what is shown was
      drawn from the copy, a transport with no server, a token that may not read the
      whole graph — the list is the core's over the options the pane came with, as
      before. The pane still holds every option: that is what offline searches.
      A
      `:menu` over more than fifty rows is that same gadget (`ticket:6a2d885c`); where
      it names a command, `Gadget.changed(to:)` gives the choice bare, as an option's.
      Tested in the session (`CompletionTests`); the picker itself has not been
      looked at in a running app.
    - The server is told the document the command is run in (`ui`, with the
      signature), so an argument whose type only that document declares is asked for
      by the view that accepts its supertype. The core, offline, is given the document
      itself (`ticket:7b892900`, the author's instruction): `acceptPanes` takes its EDN text
      after the signature — the source of the tree shown, else the copy's — and reads
      its `:ui/types` from it as the server's store does, so the sheet asked offline is
      the one asked online (`LocalTransport` does the same by the name it is told).
      Not done: `&ui=` for a designer's working copy in the browser, whose types the
      store knows only as saved.
    - While an object is pointed at, the line's buttons run the commands every table
      has for it — `accept-name`, `accept-cancel`, `accept-default` — through
      `Session.run`, and their effects are the session's (`frameworkEffect`); they
      used to call the session directly, and the effects were not handled.
    - Accepted (Return, or the button with the command's own words), the core's
      `accepted` turns what the sheet holds into the command again, as the browser's loop
      does. A value is marked as one; an object typed is a ref, and an object left empty
      keeps what the command had, else is pointed at next. It then runs once, with
      `moldable/accepted` in what it is given.
  - **A command's `:confirm` is asked before it runs** (`"confirming"`; `Session.confirming`).
    The question is a confirmation dialog listing what the command was given. Yes runs the
    command with `moldable/confirmed`; Cancel does nothing.

  Either way the command runs again with the argument given.
- **What the core answers is cached** per tree, input context and words (`Session.answers`):
  drawing asks every presentation for its select, menu and pointer line on every redraw.

## 1. The pane tree: the frame's panes as data

Alongside `render` → HTML, add `co.fwoar.moldable.ui/panes` → a JSON-ready tree. It uses the
same expansion, checks, bound sources and state. Only the last step changes: it emits an
abstract pane where `render` emits markup.

```clojure
{"tag" "table" "path" [1 0] "props" {"title" "Authors"}
 "result" {"info" {"shape" "rel" "columns" [...]}        ; api/info->json, as /api/graph gives it
           "rows" [[{"pt" "person" "obj" "tolkien" "title" "J. R. R. Tolkien"} 12] ...]}
 "children" []}
```

- A component may register `:pane` beside `:render`: what its abstract pane carries, with no
  markup. **One that has none is still drawn:** its pane carries `"html"`, the markup
  `render` would have drawn, and a native frame manager with no concrete pane for it shows
  that markup in a small web view with the viewer's stylesheet (the *HTML island*). So every
  document works on every port from the first day, and native drawing grows one tag at a
  time. Components the wiki draws on its own (`:markdown`, `:backlinks`, `:margin-notes` …)
  start out this way.
- A presentation in the pane tree carries what the HTML puts in `data-pt` / `data-pobj`: its
  type, its object, `value?`. Its output record holds everything the command loop needs on any
  port.
  That includes where it is drawn: a presentation inside a view that has commands or
  translators of its own says `"views"` (those views' names, innermost first), which in HTML
  is read off the `data-scope` of the elements around it. A port hands the presentation to
  the core as the pane gave it, and the loop resolves a gesture against those views'
  translators over the document's, over the frame's ([[moldable-ui]], "A view's own commands
  and translators"; `ticket:cce80df5`, the author's instruction). The views' commands are in the one
  table (`"<view>.<name>"`), so a port's lookup in the inherited table finds them. A
  presentation inside an HTML island is in markup, where no key can be put on it: the
  island's pane says the views for all of them (`"views"` on the pane), and the port reads
  the markup as the browser does — `Island.presentingLinks(html, views:)` gives each link
  that presents an object the `data-scope` of the elements around it, innermost first, then
  the pane's (`ticket:5b66bfa3`, the author's instruction). A place something may be dropped is
  asked of the core with the presentation's views too (`dropTarget`): a view's `:drop`
  translator offers a drop only inside the view.
- The top level carries the frame: `"state"`, the command table (`co.fwoar.moldable.ui/table`,
  already JSON-shaped with string keys), `"regions"` and `"problems"`.
- **Nothing in it may depend on a set's or a hash map's order.** The rule that keeps the
  server and browser HTML byte-identical applies to the pane tree as well. The test is to
  compute the pane tree of every UI document on the JVM and in JavaScriptCore (or node), and
  require the two to be equal, as `test/ui/run.sh` does for HTML.
- **The HTML port.** In CLIM's terms, `render` is the HTML port with its frame manager built
  in. It would be possible to rewrite `render` as "the HTML port over the pane tree" (each
  component's `:render` becomes the HTML frame manager's concrete pane for its tag). Then
  every port would truly share one tree. **That rewrite is not part of this plan.** The viewer
  must keep drawing what it draws, byte for byte, and switching it is the operator's decision.
  This plan only requires that the pane tree and `render` agree: the HTML island of a pane is
  exactly what `render` draws for that node.

## 2. The frame's core runs on the device, in JavaScriptCore

iOS and macOS both ship JavaScriptCore, and the core is already ClojureScript. A headless
bundle, `moldable-core.js`, gives a port a small API:

| JS export | What it does |
|---|---|
| `load(snapshotJSON, library, namespaces)` | the graph into datascript, as `wiki.ui.local` does |
| `panes(docEDN, stateJSON)` | the pane tree of a document |
| `applicable(table, presentation, gesture)` | `interact/applicable`: what a gesture on a presentation means in the input context |
| `run(table, command, args, state)` | a command's effects → a new state, plus the effects meant for the host |

So the frame (state, command loop, translators, pane tree) is the same code on every port, and
only drawing is native. A pane tree on the phone cannot differ from one the server would have
computed. Reading works offline from a cached `db.json` without extra effort. A query that
needs a granted function (`wiki/search`) draws its failure, as it does in `wiki.ui.local`, or
the app asks the server's `/api/search` through the `:search` capability.

The core reaches its surroundings only through a host object, the JavaScriptCore counterpart
of `co.fwoar.moldable.dom/host!`. The port answers it: fetch over the transport, the
Keychain, the cache. No address or endpoint of the wiki goes into the library.

*Rejected:* pane trees computed only on the server (a thin client) would be simpler, but they
need a connection for every tap and give no offline reading. That path is still useful as a
fallback: `GET /api/ui/<name>?format=panes` costs little once `panes` exists, and it lets a
first prototype skip JavaScriptCore.

### The moldable main thread

The operator asked for as much native work as possible off the main thread — "even a simple
second 'moldable main thread' that keeps the Cocoa thread free" (the author's instruction) — built
for Swift's structured concurrency, so that nothing blocks (the author's instruction;
`ticket:c7a3f087`). A call into JavaScript cannot be interrupted, and loading the graph or
drawing a long page takes one the better part of a second, so the core has a thread of its own:

- **`CoreRoom` is an actor whose executor is one thread** (`CoreThread`: a stack as large as
  a Mac's main thread's, for the core's recursion over a deep tree, and a run loop, for the
  engine's collector). Whatever is asked (`room.ask { try $0.run(…) }`) is answered one at a
  time, in the order it was asked. What was cancelled before its turn is not answered; a call
  begun is not interrupted. `Core` itself is not `Sendable`: it is given to its room, and
  nothing else can call it. A session has two ("The database's thread", below).
- **No view asks the core.** What a drawing needs of it is worked out before a tree is shown
  and published in the same turn of the main actor (`Interaction`; `Session.can`): the command
  table in force, the commands that may not be run, the toolbar's rows, what is being shown,
  and of every presentation in the tree what a click and a describe run, its menu, its line
  and whether something may be dropped on it. The menus are worked out for all, since whether
  there is one decides how a presentation is drawn, and one asked for as it is raised would
  open empty; it is one call for up to 48 presentations (`answers`), the command table read
  once. Something drawn that nobody foresaw (a link in a pane of HTML) is asked about as it
  is drawn, and drawn again by the answer. An application says what of its own is to be asked
  before a tree is shown (`Session.foresight`; the wiki: its formulas, and what the page is
  called) and reads it with `Session.said`.
- **A gesture is sent and answered, in its turn** (`Session.inTurn`): what it runs is asked,
  the command run and the state it leaves taken before the next one begins, so two quick taps
  keep their order and the second is over what the first left. Its effects — a page fetched —
  come after its turn. The state of a command asked over a document since replaced is
  dropped, as a drawing overtaken is. What is typed while an answer is on its way stays. What
  would take a thing dragged is asked once, as the drag begins.
- **The copy on the device is read and written on a queue of its own** (`OfflineCache.ask`,
  `later`), in order.
- **What runs on the main thread is seen**: every call into the core and every large JSON
  read or written is a signpost (subsystem `co.fwoar.moldable`, categories `core` and `json`),
  and a test fails by `MainThreadWatch.watching`, which returns those that ran on the main
  thread (`MainThreadTests` opens a page from the copy and draws it in a window, and asks that
  there be none).

Measured on this page opened from the copy (a debug build on a shared machine, so roughly): the
main thread was held for 1.05 s at the longest before, and 1 to 3 ms after; opening takes about as
long as it did or somewhat longer (1.5 s before, 1.9 s after), with the window answering
meanwhile. Laying the page out in a window is SwiftUI's own and was left holding the main thread:
about 5 s of this page in that build, with the whole page in one `ScrollView` (6.6 s before,
0.9 s of it the core's) — since drawn as it comes into view (`ticket:8c314cee`, under "What is
built").

### The database's thread

The operator: "separating the database thread from the logic thread is also worthwhile"
(the author's instruction; `ticket:00cd00a0`). One thread kept the window free and still made a tap
wait for whatever drawing was under way, so a session has two cores, of the same script, each
a `CoreRoom` with its own thread and its own `JSVirtualMachine` (two contexts of one machine
share its lock):

| | `Session.room` | `Session.graph` |
|---|---|---|
| Answers | what a hand does: gestures, menus, `run`, what is enabled, the toolbar, completions, sheets, addresses, and the application's offers that read no graph (`offered`) | every drawing made here: `panes`, `viewDrawn`, `acceptPanes`, `editPanes`, `applicable`, a view made of the data the server sent (`viewAsked`, `viewAnswered`), and the offers that read the graph (`offeredByGraph`: what is near a page, the page a note is on) |
| Holds | the history of what was pointed at; nothing is loaded in it | the copy's graph and components, and the views it has made |

- **Neither asks the other.** The command table, the state, the answers of the tested
  translators and what is shown are the session's and go with each call. The first core needs
  neither the schema nor the components: the one call that uses them without the graph,
  `viewAnswered`, has them with the server's data, and it is a drawing (it parses a page's
  Markdown), so it is made with the drawings. Both ask the one host (the copy's texts, the
  namespaces), each on its own thread.
- **The graph is loaded when something reads it** (`Session.readied`), not because a copy is
  kept. Since the apps draw from the copy first (below, "Local first") that is the first
  drawing of a session that has a copy, online too; a session that does not draw first
  (`Session.drawsFirst` off) loads none until the server is out of reach.
- **A newer copy is loaded into a core beside the one in use** (`Session.renew`, the end of a
  sync) and takes its place when it is ready; what is in use answers meanwhile. A copy that
  came back unchanged (the same version, the same components) is not loaded again, and one that
  cannot be read is said and leaves the one in use.
- **A drawing is of one graph.** The core that drew what is shown is kept with it
  (`Document.graph`), so which translators apply, and a view chosen later in an inspector, are
  asked of the graph it was drawn over until it is drawn again. The older core is let go with
  the last drawing that names it, on its own thread.

Measured 2026-12-16 on an M4 Max Mac (release build, other work on it, over this knowledge base's copy: 11 MB of
graph) as the apps run now, which is without a JIT, as on iOS:

| | Time | Memory |
|---|---|---|
| a core begun, nothing loaded | 0.13 s | 21 MB the first, 7 to 13 MB the second |
| the graph and the components loaded | 0.34 s | 52 to 55 MB |
| the graph's core begun and loaded, in all | 0.47 s | 64 MB |
| a newer copy beside it, until the older is let go | 0.47 s | 38 to 54 MB more |
| a tap during a drawing of 1.5 s | 0.4 ms, where one core took 1517 ms | |

Where the core's time goes in a page's first drawing from the copy (a build with timers in it,
without a JIT; what a drawing reads of an entity outside a query is under "the drawing"):

| | Whole | Queries | Markdown parsed | as data | The drawing | Written as JSON |
|---|---|---|---|---|---|---|
| [[moldable-ui]] (460 KB) | 2.2 s | 26 ms | 740 ms | 237 ms | 1.1 s | 45 ms |
| this page (200 KB) | 1.0 s | 19 ms | 325 ms | 107 ms | 575 ms | 21 ms |
| iroh | 120 ms | 17 ms | 7 ms | 7 ms | 88 ms | 3 ms |
| the frame | 745 ms | 73 ms | | | 660 ms | 9 ms |
| the graph explorer | 1.4 s | 400 ms | 2 ms | | 1.0 s | 28 ms |
| the list of everything (`browse`) | 580 ms | 495 ms | | | 83 ms | 2 ms |

**Markdown after job 12** (the author's instruction, `ticket:960dd515`; 2026-12-27), whose aim
was to halve the Markdown columns above. Measured with `clojure -M:test -m
wiki.markdown-bench` ([[command-reference]], "Building"), which times the parse and the
turn into data apart, in the wiki's core run by node with `--jitless` (standing in for
JavaScriptCore in the apps), over the graph as built, on a Mac with other
work on it — CPU time, the least of several runs, which a busy machine distorts least. It is
not the instrument of the table above (a build with timers in it, in the app), so its own
figure before the job is the baseline:

| [[moldable-ui]], parse and as data, without a JIT | Time |
|---|---|
| before the job (`05e0003c`) | about 1,185 ms |
| the grammar compiled for an interpreter, the inline scan, block dispatch, the as-data step | 483 ms |
| at the job's end: block kinds say what their lines begin with, delimiters paired over the items so far, a linked page's entity read once, small nodes made in arrays | about 350–380 ms |

That is under a third of before, with every page drawn byte for byte as before but where
CommonMark asked otherwise ([[moldable-ui]], "Conformance"; the block fixes between the
second row and the third cost some of it back). With a JIT and on the JVM it is faster
too. **The final timing is still to come**: it is to be taken on the operator's own
devices (an iPhone and the Mac apps), by a session apart from the one that made the
changes.

So queries are 1 to 2% of a long page's drawing and 14% of a short one's: having the database
answer only a view's data and drawing elsewhere would gain little for pages, and is not done.
The pane tree read back into Swift costs about 0.5 s more for the longest page, on the
drawing's thread.

**The Mac apps run without a JIT**: a program signed as `swift.sh bundle` signs one, ad hoc
and with no entitlement, gets none. (Found by measuring a small program of the same calls:
signed with `com.apple.security.cs.allow-jit` as well it loads the graph in 88 ms and not 340,
and draws the longest page in 0.3 s and not 2.4, its memory then at 660 MB and not 105 until
the engine collects.) Whether to sign them with it is the
operator's to say: by default they are not signed with the Apple Development certificate
(the author's instruction, which also has the inspector not open on Facts by default). Running the
core on iOS in a hidden `WKWebView`, whose WebKit process has a JIT, is deferred
(the author's instruction; `ticket:00cd00a0`).

## 3. Iroh carries ordinary HTTP

(iroh, iroh-ffi)

- **On the device:** the app uses `IrohLib`, the Swift package of iroh-ffi. It is a
  prebuilt xcframework for iOS device, simulator and macOS **arm64 only**, so no Rust
  toolchain is needed. The iOS target links `-framework Network`. The sandboxed macOS app
  needs both network entitlements, client and server (iroh-swift-tutorial). A
  carrier carries HTTP/1.1 over one Iroh bidirectional stream per request (built as an
  `HTTPExchange` the HTTP transport is given, not a `URLProtocol`), so the rest of the app
  sees the same transport. The `Transport` protocol also has a plain
  HTTPS implementation, for a LAN, Tailscale or the edge mirror, so the ports never depend on
  Iroh.
- **On the host, in the JVM** (the author's instruction). `computer.iroh:iroh` on Maven Central is
  the Kotlin/JVM binding. It runs on JNA and bundles the native library for macOS arm64,
  Linux x86-64, Linux arm64 and Windows (iroh-maven-artifact), so the server binds an
  Iroh endpoint in-process on both the laptop and the deployed Linux container. It accepts
  connections on ALPN `moldable/http/1` and hands each stream to the same http-kit handler as
  `127.0.0.1`. Nothing else is reachable that way, and never the nREPL. Two costs:
  - **The async calls are Kotlin `suspend` functions.** `connect`, `acceptNext` and
    `shutdown` take a trailing `kotlin.coroutines.Continuation` on the JVM
    (iroh-maven-artifact). The library needs one small bridge, a `reify` of
    `Continuation` that completes a promise, plus a loop that accepts connections on a
    virtual thread.
  - **The jar is large:** about 25 MB, about 67 MB with all four native libraries. It belongs
    in `libs/moldable-native`'s `deps.edn`, so only a program that wants the native apps pulls
    it in.
- **No sidecar** (the author's instruction): the endpoint runs inside the server and dumbpipe is
  not used. The plan had `dumbpipe listen-tcp --host localhost:<port>` as a fallback needing no
  code — it forwards every Iroh connection to the server's local port and prints a ticket
  (dumbpipe-readme) — and it gives no endpoint id to check against a token.
- **Only the operator starts it**, as with any tunnel: `wiki serve --iroh`.
- **Relays:** about 10–20% of connections cannot be made directly and go through a relay. n0's
  default relays have capped bandwidth (dumbpipe-homepage). That is enough for scenes and
  pages. A large `db.json` over a relay is a reason to cache well, or to name a relay of our
  own in `models.json`-style configuration.

### Authentication: the endpoint selects a capability

The aim is for a paired device to connect and be authorized without any further step, while
the device never holds a bearer token (the author's instruction, the author's instruction).

- **The transport proves who is connecting.** An endpoint's id is the public half of a secret
  key, 64 hex characters (iroh-swift-tutorial). On the JVM, an accepted
  `computer.iroh.Connection` reports the peer's id with a plain `remoteId()`
  (iroh-maven-artifact). The phone pins the server's id from the ticket it was paired
  with, so authentication runs both ways.
- **The id selects a capability; it grants nothing itself.** The server keeps a device
  registry, `.wiki-devices`. It is a secret like `.wiki-secret`: gitignored, never printed,
  never committed. The registry maps each paired endpoint id to a macaroon that carries a new
  library caveat, `endpoint = <id>`. The in-process acceptor reads `remoteId()`, looks up the
  device's token and presents it for every request on that connection. An id that is not in
  the registry reaches only `/api/pair`, with the token it brings; anything else is answered
  403. Access is therefore still granted by a capability
  and nothing else: attenuation, expiry and `cap revoke` work unchanged, and a lost phone is
  one revocation. The registry plays the part the session cookie plays in the browser.
- **The id travels inside the process, never as a header.** The acceptor passes it to the
  handler under a request key that no HTTP client can set, so `X-Iroh-Id: …` from a client
  means nothing.
- **Only the first contact needs a person.** Trust on first use is not safe for a server that
  grants access. `wiki pair` shows the operator, on their own screen, a QR code holding the
  server's ticket and a **pairing token**. The token allows only `pair`, expires in about 10
  minutes (`before`) and can be used once (a new library caveat). The phone connects and
  presents it once. The server records the phone's `remoteId()`, mints the device's own
  narrower token into the registry — with the operations the operator named, and none by
  default: `--allow` is required, and a device reads only if `read` is among them
  (the author's instruction) — and marks the pairing token used. A route without a QR
  code: the phone shows its id, and the operator approves it with
  `wiki device add <id> --allow …`. What a paired device may do is changed with
  `wiki device modify <its name> --allow +design`: a new token, the old one revoked, in effect on the
  device's next request. The registry keeps only each endpoint's token and date; its
  operations and name are the token's own and are not written beside it
  (the author's instruction, the author's instruction).
  A device paired already can pair again with a new code: the pairing address is asked
  with the token the device sends, not the one the registry gives it (which never allows
  `pair`), and the new pairing replaces its token. A code past its ten minutes is refused
  as expired, saying to run `wiki pair` again (both had answered a bare
  403).
  - **Nothing is read over Iroh without `read` granted** (the author's instruction,
  the author's instruction). Besides the bridge refusing an unauthenticated unpaired endpoint, the
  server refuses (403), before anything is read or drawn, any request over Iroh whose token
  does not allow `read` — one with no token at all (only `/api/pair` is asked without a
  device's own), or a device paired without it. The anonymous capability (read, by default,
  for HTTP) is never given over Iroh.
  - **Browsing the HTML wiki over Iroh (`bin/wiki iroh-proxy`)** (`ticket:27718226`;
  the author's instruction, the author's instruction): a desktop browser connects to a localhost HTTP
  proxy (`127.0.0.1:8789` by default) that forwards each request over `moldable/http/1` to
  `serve --iroh`, preserving root-relative links (`WIKI_BASE` empty) and streaming SSE
  (`/api/ask`) incrementally. Paired proxy endpoints receive their device token server-side
  from `.wiki-devices`; unpaired proxies may forward client `Authorization`/`Cookie`
  headers (`:accept-client-auth? true`) or inject `--token`/`--token-file`/`WIKI_TOKEN`, and
  unauthenticated unpaired requests are still refused `403` (never leaking loopback's
  anonymous read).
- **The keys are the credentials now.** The phone keeps its secret key in the Keychain with a
  `…ThisDeviceOnly` accessibility, so the key is not carried into backups or onto another
  device; a Face ID gate can be added on top. The server keeps its own key in `.wiki-iroh`
  (a secret: with it, anyone could pose as the server to paired phones), so its ticket stays
  valid across restarts.
- **Never authorize through a forwarded pipe** (why the sidecar was not taken,
  the author's instruction). `dumbpipe listen-tcp` hands the server an
  ordinary loopback connection, so the device's identity is lost on the way. The server trusts
  a loopback peer only for the client address it logs, not for authority, but the anonymous
  capability is `read` by default, so anyone holding a dumbpipe ticket could read the whole
  wiki. A dumbpipe prototype would have had to run with `--anonymous none` and a token
  (dumbpipe-readme, [[clojure-backend]]).

## The ports

One Swift package, `MoldableKit`, in `libs/moldable-native/swift/`:

| Target | What it holds |
|---|---|
| `MoldableCore` | the pane tree model (Codable), the JavaScriptCore bridge and host, the command loop's driver, `Transport`, the cache |
| `MoldableSwiftUI` | the SwiftUI port, shared by iOS and macOS: its frame manager (`FrameManager.register("table") { pane, ctx in … }`, the counterpart of `register!`) and its concrete panes |
| `MoldableAppKit` | the AppKit port, for the Mac where SwiftUI falls short: big tables in `NSTableView`, the right-click menu. Its frame manager falls back to the SwiftUI one, then to the HTML island |
| `MoldableApp` | the generic app: open a server, list its UIs, draw them. It is the counterpart of `co.fwoar.moldable.run`, and knows nothing of the wiki |

What the SwiftUI frame manager resolves each abstract pane to:

| Abstract pane | Concrete pane |
|---|---|
| `:stack` `:row` `:section` | `VStack`; `RatioRow`, as the core's `row-layout` says ([[moldable-ui]], the author's instruction): children at the widths they would like (narrowed in proportion where together too wide), or sharing the width by `ratio`; `distribute`, `align` and `gap` as given; wrapping onto further lines, child by child, only where the row names a least width (`min`) its box cannot give each — decided by the width given, not by what the children would like (the author's instruction); `GroupBox` |
| `:heading` `:text` `:label` `:stat` `:value` | `Text` with dynamic type (a paragraph per string for `:text`; small and secondary for `:label`); a ✕ button for `:value` |
| `:table` | SwiftUI `Table` (sortable) on macOS and wide iPad, a list of rows on a phone; long results paged with the `offset` that `render` already takes (as built: AppKit's table on the Mac, a grid or cards elsewhere; its columns as wide as what they hold, stacked rows where they do not fit; sorted by the document where it holds the order — "What is built", `ticket:2240f78f`) |
| `:list` `:choose` | `List`, `Picker` / `Menu` |
| `:timeline` | Swift Charts |
| `:tree` | `OutlineGroup` |
| `:graph` | `Canvas` with a small force layout (or a library such as Grape) |
| `:inspector` | a tab per view (`TabView` / segmented control) |
| `:columns` | `NavigationSplitView` on Mac and iPad; a `NavigationStack` push on a phone (as built: columns side by side, each resized at its edge) |
| `:input` `:field` `:button` `:reply` `:menu` | `TextField`, `Button`, `TextEditor`, `Menu` |
| `:grid` `:import` | rows of fields with a button to add and to take out a row; the platform's file picker, then a form (`ticket:2240f78f`) |
| `:edit` | the view that edits the value's kind (its child), and a button that gives what it holds to the pane's command (`ticket:47b81678`) |
| `:dialog`, and any argument a command lacks | a sheet, as on the web: never a hand-wired alert |
| anything else | the HTML island |

The web's rules carry over to every port:

- **Panes adapt to their box, not the window.** Use `ViewThatFits` and layout proxies that
  measure the parent the pane sits in, never the screen size. This is the analogue of
  `@container`.
- **Every view is one panel anatomy.** A `ViewFigure` has a heading of fixed height, a body
  that scrolls and the query line, so views side by side line up as `view-figure` does.
- **Gestures are the presentation's, resolved by types.** A tap is `select`. A long press
  raises the same menu as a right click on the Mac, as the touch rule asks. `describe`
  (alt-click on the web) is an item in that menu. The menu's contents come from the core's
  `applicable`. No concrete pane wires its own handler: a tap names a command, and the one
  command loop runs it.
- **Effects:** `[:set slot v]` and the other state effects run in the core. An effect that
  writes (reply, annotate, save, upload) is POSTed to the server, with the operation its route
  needs. With no connection it is queued in an outbox and shown as pending ("The outbox",
  below; what it needs for a write to be applied once and never lost silently is specified
  in [[sync-spec]], the author's instruction; the operator's earlier decisions for it, the author's instruction, are set beside the outbox as built there).

## What is the wiki's, not the library's

*(The plan as written; what was built is under "The wiki's app" below. Markdown turned
out to be the framework's — its `:markdown` component — so MoldableKit draws it, and the
wiki adds only its own nodes; the wiki's capabilities stay on the server, which draws
the pane trees.)*

`libs/moldable-native` knows nothing of the wiki: no `:node/*`, no Markdown, no page. The
**wiki's app** is a thin target that depends on `MoldableKit` and does three things.

- It registers the wiki's capabilities: `:text` and `:page` over `/api/markdown`, `:listing`,
  `:search`.
- It registers concrete panes for the wiki's components with each frame manager. The first is
  `:markdown`: `co.fwoar.markdown` is compiled into the core bundle, which hands the port the
  parsed tree, and SwiftUI draws blocks, wiki links (which open the linked page in the app) and
  footnotes. LaTeX is read by KaTeX in the core and laid out natively (see below).
- It sets the shell: `ui/shell.edn`'s route table decides which address shows what, so a deep
  link (`wiki://<ref>`) goes through the same `co.fwoar.moldable.routes` as the browser does.

It lives in `libs/wiki-apple/`, a library of its own beside `libs/wiki` and
`libs/moldable-native`. The plan had put it in `libs/wiki/apple/`, as part of the program, and
it was built there; the operator decided it belongs in a separate place and chose this one
(the author's instruction, the author's instruction; moved in `ticket:fce914cc`). Its package names
MoldableKit and MoldableIroh by path (`../moldable-native/swift`, `swift-iroh`), and one test
reads the shell the program ships from `../wiki/resources/wiki/ui/`. A knowledge base's own look
stays a theme; nothing of this knowledge base goes in the app.

## Keeping it splittable

- `libs/moldable-native/` holds the Swift package, the JVM side of the transport
  (`co.fwoar.moldable-native.iroh`: the endpoint, the `Continuation` bridge, the
  `endpoint` caveat's check, hooked into `co.fwoar.moldable.cap`), its own `deps.edn` (naming
  `computer.iroh:iroh`) and `shadow-cljs.edn` for the headless bundle, and a `build.sh`. It
  names `co.fwoar/moldable` by `:local/root` here and by a published commit once split, as
  `libs/wiki` does.
- `moldable-core.js` is a compiled bundle: committed, never edited by hand, rebuilt by
  `scripts/build-moldable-native.sh` after any edit under `libs/moldable`. `check-links`
  should report it when stale, as it does the others.
- Its tests stay inside it: the pane-tree conformance test (JVM against JavaScriptCore), Swift
  unit tests of each frame manager and the command loop over recorded pane trees, and snapshot
  tests of each concrete pane against the invented example pages (`example-author`,
  `example-work` …).
- Xcode builds are host-only. The deployed container never builds the app; it only runs the
  JVM endpoint.
- Add it to `scripts/publish-libs.sh`, and add anything local to `scripts/local-only.txt`
  (signing team IDs, bundle identifiers that name the operator).

## Phases

1. **The pane tree.** Add `ui/panes` with `:pane` for the core components and the HTML island
   for the rest. Serve it at `GET /api/ui/<name>?format=panes`. Add the conformance test and
   the `:pane` docs to [[moldable-ui]]. *All Clojure, testable now.*
2. **The SwiftUI port on macOS, over HTTP.** Build `MoldableKit` with the pane tree model, the
   frame manager with stack, row, heading, stat, table, list and value, the HTML island, and
   taps running `[:set …]` through server-computed pane trees. The Mac comes first because it
   is the quickest loop: no device, no signing, and AppKit is there for the hard tables.
3. **The core in JavaScriptCore.** Compile `moldable-core.js` and load `db.json` on the
   device. Pane trees and the applicability test then run locally, and the Mac app reads
   offline.
4. **iOS.** The same port with phone layouts (columns → stack, tables → rows, long-press
   menus) and the wiki's app target with native `:markdown`.
5. **Iroh.** (The plan began with `dumbpipe listen-tcp` for a first prototype; the operator
   ruled it out, the author's instruction.) The in-JVM endpoint with
   `computer.iroh:iroh`, the device registry with the `endpoint` caveat, and pairing by a single-use token in a QR code. The plain HTTPS transport
   stays.
6. **Writing back.** Add reply, annotate (selection in native Markdown → a stand-off anchor)
   and upload to the ingest queue from the share sheet, with the outbox for offline.
7. **Later, if wanted:** the AppKit port; the rest of the native designer (built on the Mac,
   [The designer on the Mac](#the-designer-on-the-mac), and on iOS and iPadOS,
   [The designer on iOS and iPadOS](#the-designer-on-ios-and-ipados));
   `:graph` and `:timeline` done natively. Syncing documents and pages by iroh-blobs instead
   of HTTP caching would need Rust of our own, because iroh-ffi leaves `iroh-blobs` and
   `iroh-docs` out (iroh-ffi-readme).

### Parity with the web viewer on macOS

The current aim (the author's instruction) is for the Mac app to do what the web viewer does, in this
order:

1. **Navigation as the browser's** — *done:* the session keeps the address shown and a
   history of addresses to go back and forward in (⌘[ ⌘]); a command run anywhere is shown at
   the address the route table gives it (`co.fwoar.moldable-native.loop/executed`, as the
   browser's `route/executed!`); a link to a place on the page (`#id`) scrolls without
   running anything, and scrolls again when followed again; only the latest redraw's answer
   is shown; the shell is the session's to load (`loadFrame`: kept for offline, drawn from
   the copy when the server is down, tried again on the next link); the sidebar's chosen row
   is the one whose address is shown (since `ticket:50b2307d`, the one the router's live
   data names by its key: "What is built", below). Settings' token reconnects the window, and
   `WIKI_TOKEN` is only for the wiki the app was started with.
2. **The page's rail and panels natively** — *done* for contents (following the reading),
   backlinks, margin notes and the note index, and the kicker; the page's actions (refine,
   share, edit) are writing back, step 4.
3. **Asking for what a command lacks** — *begun:* gadgets as data, the events-to-gestures
   table, pointing for an object, a sheet for a value, and the menu reachable without a right
   click (see [Gadgets and gestures](#gadgets-and-gestures)), and — *done* — the sheet of all a
   command's arguments drawn from the view that accepts it, and a command's `confirm`.
4. **Writing back** — *done* (the author's instruction, the author's instruction): a passage annotated or
   highlighted, a note rewritten or trashed, a reply, a page edited and shared, files
   uploaded for ingest. Refining a page asks a model: it comes with Ask, step 5.
5. **Ask** with the model picker — *done* (the author's instruction): a question asked, and a page
   refined, of the model chosen in the sheet; the answer streamed, drawn and saved. The
   graph panel, the graph explorer and link previews — *done* (the author's instruction).

## What is built

- **Iroh, the server's side** (phase 5, begun):
  - `co.fwoar.moldable-native.iroh` (Clojure, in the library): `endpoint` (presets `:n0`,
    relays and discovery, and `:local`, neither), `serve!` — an accept loop on virtual
    threads, incremental HTTP/1.1 request reading (`read-http-request`) and buffered or
    `:co.fwoar.moldable/stream` responses per bidirectional stream on ALPN `moldable/http/1`,
    handed to a Ring handler — and `request` / `exchange-stream`, the client. A request is
    given the endpoint the connection proved under `:co.fwoar.moldable/endpoint`, a key no
    header can set; a paired device's `Authorization` and `Cookie` are dropped and replaced
    with its registry token, while `:accept-client-auth? true` lets an unpaired client
    present a capability `Authorization` or `Cookie` (never allowing unauthenticated access).
    `id-ticket` makes a ticket from an id alone, with no endpoint bound.
  - The `suspend` bridge: a `reify` of `Continuation` completing a future. Its context must
    be a dispatcher of its own (`Dispatchers/IO`): with the empty context the binding's
    futures resume on the native library's callback thread, and a connection between two
    endpoints never completes.
  - **Every endpoint asks the local network for a port mapping**, whatever the preset: the
    native library starts its port mapper (UPnP, NAT-PMP, PCP) and binds an IPv6 wildcard
    socket beside the address given, and the binding has no switch for either. So the
    loopback test that binds real endpoints runs only when asked (`MOLDABLE_IROH_LIVE=1`),
    and only the operator starts an endpoint. What a request becomes, and who is given which
    token, is tested without one.
  - The library's caveats `endpoint <id>` (holds only where the context's `:endpoint`, given
    by the transport, is that id) and `once` (holds only where the context says `:spend`: a
    route that revokes the token as it uses it).
  - The wiki ([[clojure-backend]], [[command-reference]]): `wiki serve --iroh` (capabilities
    on; the key in `.wiki-iroh`; preset `:n0`); `wiki.devices`, the registry `.wiki-devices`
    (owner-only, like the key); `wiki device list|add|modify|remove`; `wiki pair`, a QR code in the
    terminal holding the server's ticket and a pairing token (`allow pair`, `once`, ten
    minutes, `mode device <ops>`); and `POST /api/pair`, operation `pair` spent, which revokes
    the pairing token and mints the device's token (`allow <ops>`, `endpoint <id>`) into the
    registry — the device is never sent it. A device is given only the operations the operator names (`--allow`; `read` only if it is among them, the author's instruction), and never `pair`.
  - Not yet: a run against the operator's own server.
  - No dumbpipe prototype: the endpoint is the server's own (the author's instruction).

- **The frame, natively** (the author's instruction: on the Mac the wiki's app showed a page as the
  `page` UI alone — its regions one after another under the document's title, its
  behaviours as empty boxes, and no sidebar):
  - The frame's parts — `:sidebar`, `:main`, `:rail`, `:place` (which took the place of
    the plain element `:el`: the author's instruction) — and `:links` have panes (their props say everything), and so do the wiki's
    `:wordmark`, `:search-box` and `:catalog-drawers` (its drawers and their pages);
    `:catalog-toggle` and `:toolbar` have empty ones (the browser's narrow window; the
    browser's bar of the commands in force, which a port's platform toolbar takes the
    place of — made of the rows it follows, `Session.toolbarRows`: `ticket:35f4673b`, `ticket:3f855b1a`,
    the author's instruction, the author's instruction, [[moldable-ui]]). So the shell's pane tree is native: before, each part was one
    HTML island, the catalog among them.
  - The layout components added with them (the author's instruction) have native panes too
    (`Layout.swift`): `:panel` (a section's), `:tiles` (a `LazyVGrid` of adaptive
    columns, the least width by the size's name), `:tabs` (a segmented picker: choosing
    one runs that tab's command, and the core's tree says which child is shown),
    `:details` (a `DisclosureGroup`), `:divider`, `:link` (followed through the routes)
    and `:object-view` (the pane of the view the core chose).
  - `PaneTree.placing` (MoldableCore) puts a UI's regions in the frame's empty `:place`s by
    name, as the browser does by id (a place's id is its name); a place whose role is
    `data` is the browser's and is not drawn; a hidden place that is filled is shown; a UI with no regions
    fills the place named (the wiki: `article`).
  - The port draws nothing for a behaviour (it asks a browser script for what it adds;
    there is none) or for an island with no text. `FramedView` draws the frame's `:sidebar`
    as a sidebar (a split view) and the rest, scrolled, beside it; `FollowingScroll` goes
    to the address's fragment.
  - The wiki's app keeps the shell's pane tree (`Session.frameTree`) and draws every page
    in it: the wordmark, the search (the server's `/api/search`, on Enter), the top links
    followed through the routes, the catalog's drawers with the page shown marked.
  - Then (the author's instruction: links in the sidebar answered only a little above them, and
    some not at all): every row of the sidebar is a target across its whole width (a
    button's frame was outside its label, so only the strokes of its text were hit; the
    catalog's rows are no longer a lazy stack, whose rows a scroll view that is not lazy
    can hit apart from where they are drawn), and `fingerSized` gives a whole box to a
    pointer too. `/ui` showed a gallery of the wiki's UIs the app drew itself
    (`Session.present`, a tree the application makes); it now shows the document `uis`,
    as the browser does (`ticket:fccecb5d`, below); `/graph` was opened in the browser at first, and is
    now the app's own explorer (step 5, below). A tree the application makes has no commands of its own; once
    shown, it left every address unfollowable ("no command show-ui"; the author's instruction),
    because the shown tree's table was the only one looked in. **Command tables
    inherit** (the author's instruction), as CLIM's `:inherit-from`: what can be done where the
    session is (`Session.commandTable`) is the shown view's table over its frame's,
    made by the core (`co.fwoar.moldable-native.loop/inherit`: the view's commands, types
    and roots where it has them, else the frame's; its translators, then the frame's it
    lacks, renumbered after its own) and made again when either changes. Every lookup —
    running a command, following an address, a gesture, the menu, a sheet — goes through
    it. There is one router, the frame's; a view needs one of its own only if it would
    keep its own state in the address.
  - Then (the author's instruction: a click on one row of the catalog opened another):
    the sidebar is the platform's own (a `List` in the sidebar style, a row for each part of
    the aside). The scroll view of our own drew its rows lower than it hit them — by about
    the window toolbar's height — under the transparent title bar. A catalog title's own
    Markdown is drawn, not shown. (Not yet seen on screen by the agent: the tests cannot
    draw a split view, and Accessibility was not granted for computer use.)
  - Then (the author's instruction: drawn as one row of the list, the catalog's drawers did not
    open): a pane can say what it is in a sidebar (`FrameManager.registerSidebar`:
    sections of links, as data), and the frame draws those as the platform's own
    collapsible sections, a row chosen for each page; the row of the page shown is
    selected, however it was reached. The catalog's drawers are such sections.
  - The sections' own toggles then did nothing (commit 7d7eb90, the author's instruction): sections
    and rows were identified by position, the same offsets repeated at every level, and the
    list's outline toggled no section or the wrong one; they are identified by what they are
    (a section by its title, a row by its address), and each section's open binding is
    derived from the closed set's (one made by hand with `Binding(get:set:)` read the state
    outside any body, so a toggle redrew nothing). The Mac app, `wiki-app`, targets macOS
    27: SwiftPM records the deployment target as the SDK linked against, and AppKit draws
    an app linked against an older one in the old design (an opaque sidebar, the old
    toolbar).
  - **The Mac app as an app** (the author's instruction, the author's instruction): each package with a Mac app
    makes it a bundle with `swift.sh bundle` (`.build/app/Wiki.app`, `Moldable.app`: the
    release binary, its resource bundles in `Contents/Resources`, the wiki's icon
    (`Resources/AppIcon.icns`, rendered from the viewer's favicon by `scripts/build-icons.sh`,
    as the iOS app's `AppIcon` asset catalog is — the author's instruction), an `Info.plist`, an ad
    hoc signature unless `$SIGN_IDENTITY` names one). Opened from the Finder it has no
    environment, so the wiki's app has Settings (⌘,): the wiki it reads (an address, or a
    server's Iroh ticket or id, kept in the user defaults as `server`, as the iOS app keeps
    it), a server's token (the Keychain), and, over Iroh, this Mac's endpoint id and pairing
    by the pasted code; the window reconnects when the wiki changes. `WIKI_SERVER` or an
    argument still comes first. The secret a window opens its wiki with — the device's key, or
    the server's token — is read from the Keychain off the main thread
    (`WikiReader.opening`), and the window says "Connecting…" until it is: the login
    keychain's permission names the app's signature, which every rebuild changes, so the read
    may wait on the system asking whether to allow it, and before this the window stayed blank
    behind the question.
  - **Lint, format, language server** (the author's instruction): layout is swift-format's and the rest
    swiftlint's, each library configured in its own `.swift-format` and `.swiftlint.yml`
    (140 columns; short names allowed; a lossy `String(decoding:as:)` meant), run over both
    with `scripts/swift-lint.sh` (`--fix` formats first). The development shell
    (`flake.nix`) offers `swiftlint` (nixpkgs'), and Xcode's `swift-format` and
    `sourcekit-lsp` through wrappers that clear the shell's SDK variables — under them
    Xcode's tools are not found, which is why Claude Code's swift-lsp plugin had no server.
    The language server answers from the repository's root, across the packages.
  - **The rail** is what the shell marks complementary (`role="complementary"` on the
    `#rail` element of `ui/shell.edn`, which the browser reads as a landmark too).
    `FramedView` draws it as the window's inspector, beside the page, once something is
    placed in it (`FrameParts.complementary`), and the toolbar's *On this page* button shows
    and hides it. The wiki's rail components carry their rows as data (`:pane` in
    `wiki.ui`): `contents` its headings, each with `["scroll-to" id]`, and whether it
    follows the reading; `note-index` and `margin-notes` the notes, each with its command
    (`focus-note`, `note-mark`) and a note's text as a Markdown document; `backlinks` the
    citing pages as presentations. `WikiKit`'s `Rail.swift` draws them. A heading drawn
    reports where it is in the scroll, and `Session.reading` is the last one scrolled up to
    the top (the first, above them all), kept through a redraw and forgotten when something
    else is shown. The heading index keeps the row it marks in sight in the rail's own
    scroll, by as little as shows it, as the page is read (`keepInSight`, which the rail's
    scroll gives what is drawn in it; the author's instruction); where the rail is a phone's
    *On this page* sheet it opens with that row in its middle (the author's instruction). The
    browser's index does the same (`data-keep-in-view`, `co.fwoar.moldable.live/keep-in-view!`).
    `focus-note` points at `ann:<id>`, the note's card.
  - **A journal's months are its commands, in the window's toolbar** (the author's instruction,
    the author's instruction). `ui/log.edn` and `ui/facts.edn` have three, in the toolbar's group
    `journal`: *Newer Month* and *Older Month* (`:views {:toolbar "segment"}`), each
    disabled at its end and saying so (their `:when` asks the rules `[:rules :journal]`,
    `wiki.journal-months`), and *Month*, whose one argument is a month of the journal
    (`[:page :any "log-month"]`) and whose toolbar view is `choices`. The view that edits
    that kind (`log-month-chooser`, `facts-month-chooser`) is a `:menu` of the months, each
    the ref of its page, beginning on the month the state's `page` stands at; the core
    reads that menu for a port (`moldableCore.choices`, `loop/choosing` and `choice-of`;
    `Session.choices`) and the bar draws the command as a pull-down of those values, the
    one shown checked and named as its title — choosing one runs the command with it
    (`Session.barItem`, for any command whose toolbar view is `choices`; elsewhere, or where
    nothing is offered, it is a button that asks in its sheet). The two step through the
    effect `journal-step` (the core says it as `show-page` of the month the graph has next;
    the browser asks the graph function `journal-step`). The browser's frame leaves the
    group out of its bar (`:without`), for the row of months the page draws; in the page a
    port draws only the journal's title. The kicker (where the
    page lives: `wiki/<ref>.md`, `sources/…`, `raw/…`) is the window's subtitle on the Mac.
  - **A note's mark is a place.** An inline Markdown extension can name the anchor a node
    is (`MarkdownExtensions.anchor`); a paragraph carries the anchors of what is in it, so a
    scroll can reach a place inside a run of text. WikiKit names a mark `mark:<id>`, and
    `show-mark` (a card's *show the passage*, the command `note-mark`) points at it.
  - **Writing back** (step 4, `WikiKit/Writing.swift`): the wiki's commands that file
    something are run as anywhere, and what each lacks the core asks for — a sheet drawn
    from the view that accepts it, a yes. Their effects post to the server's routes through
    `Transport.write` (a transport with no server refuses, and the refusal is said under
    the UI), then draw the UI again. A passage is annotated or highlighted from the
    toolbar's *Annotate* menu (⇧⌘M, ⇧⌘H): the commands `annotate` and `highlight`, with
    what is selected in the window proposed on the Mac (read by asking the first responder
    to copy, the pasteboard put back; iOS gives an app no such reading, so there it is
    typed). The server finds the passage's words in the page (a wiki page's first match;
    by quotation, the first occurrence). A note card's tools are its data (`tools`): the
    passage shown, the note rewritten (`note-rewrite`, its text proposed in a text area),
    trashed (`note-trash`, confirmed first). A reply reaches its effect with both its
    arguments: an effect of the application's may take all of them
    (`Session.handle(arguments:)`).
  - **The page's own writing.** The toolbar's *Annotate* menu also has *Edit Page…* (⌘E) and
    *Share Page…*, which run the browser's top-bar commands (`edit-current`,
    `share-current`); their effects issue the commands that ask. `edit-current` reads the
    page's source (`/api/page-src`, through `Transport.read`) and runs `page-save` with it
    proposed in a text area, and with what it was read with (its mtime and the notes
    materialized in it) as the argument `base`, so a save over a change made meanwhile is
    refused (the server's 409, said under the UI). `share-page` asks, in the sheet the
    browser asks in (`ticket:816de8e6`, the author's instruction; [[moldable-ui]], *Sharing is
    the command share-page*), how the link shows the page (alone, or in the viewer), how
    many links it follows and which of the pages within reach are left out, when it
    expires (a menu: a day, a week, 30 days, never — it was a field that took any
    interval) and a note; posts `/api/share` with the mode and the pages left out, and
    copies the link. What the link would cover is the `:share-coverage` component, which
    `WikiKit` draws (`Sharing.swift`): the menu of depths and, under it, the pages by
    distance, each a toggle — the checklist without the browser's graph. It is shown while
    the mode's menu says *in the viewer* (it reads that menu's live value from the
    session), holds the pages left out under its live name, and, when another depth is
    chosen than the one the sheet was drawn with, asks the server what the link would
    then cover (`POST /api/share-preview`, through `Transport.write`). **Which pages a
    page left out takes with it is said by the wiki's core** (`ticket:2fb8e3b6`,
    the author's instruction): the core offers `share-coverage(preview, without)` — the
    portable `wiki.coverage/states` and `line`, the browser's own reckoning, nothing of
    it written again in Swift — and the sheet marks a page every way to which ran
    through one left out as *no longer reachable* (its toggle off), and says the core's
    line (*3 pages shared · 1 left out · 1 no longer reachable*) where it said only how
    many were left out. Where the core has no reckoning to give, the sheet says what it
    said before. The server still works the pages out again when the link is made.
    `WritingTests` asks the core, through a session, about a small preview: a page
    reachable only through the one left out is dropped, one another page still reaches
    stays. Not done: the browser's graph of the coverage is not drawn natively, and the
    pane's drawing itself (SwiftUI) has no test — there is no pane-tree fixture of an
    accept sheet.
    *Upload for Ingest* chooses files (`fileImporter`), reads them at once and holds them,
    and runs `upload-files` with their names: a sheet asks a name and a note, then each
    file is sent as it is (`Transport.upload`, `/api/ingest-file`) and the batch filed
    (`/api/ingest`).
  - **Search by name** (the author's instruction). The command `search` (the palette lists it)
    asks for its text in a sheet; its effect shows the UI `search` for that text, hybrid,
    as any UI is shown (`WikiKit/Wiki.swift`), drawn by `SearchResultsPane`. With nothing
    typed it says so and shows nothing.
  - **Ask** (step 5, `WikiKit/Ask.swift`). The toolbar's *Ask* (⌘K) runs `ask`, whose
    sheet — the one its signature makes, the model asked for by `model-editor.edn`, which
    edits that kind of value (the author's instruction) — shows the question and the models: nothing is asked of a
    model before the person has seen them and one is chosen. The models are listed as the
    registry lists them, and the menu begins on the one asked last on this device, else
    the registry's default (the author's instruction): the menu's gadget says `"remember"`, the
    core's `prepareSheet` is given what the device kept (`Remembered`, in
    `UserDefaults`) and answers with the sheet's values — the kept one where it is still
    an option — and with what to keep when the sheet is accepted. The port decides
    nothing: it stores and hands back. *Refine Page…* runs
    `refine-current`, which issues `refine-page` (its sheet: the model, a focus); its effect
    reads the page's source and hands it to the model as a draft to improve. The question
    goes to `POST /api/ask` through `Transport.stream`: Server-Sent Events, read as they
    arrive (`HTTPExchange.lines` — URLSession streams, and so does Iroh's carrier; one
    that cannot hands the lines over whole at the end). Over Iroh (`ticket:62533cf1`)
    the server's bridge writes the answer's head and then each event to the request's
    stream as it is made (a response that is `:co.fwoar.moldable/stream`, with no length
    said), and `IrohExchange.lines` reads the stream as it arrives: the head, then every
    whole line handed over at once (`HTTP1.lines`, which takes the bytes however they
    are cut — in the middle of the head, of a line, of a character). A response that
    says its length (a refusal) is read whole. Someone who stops reading has the
    server told to stop sending; a question none of which was sent, because the
    connection had gone stale, goes on a new one, and one that may have reached the
    server is never asked twice. Tested with the bytes cut every way and with an
    event handed over while the next is held back; not yet run on a device over Iroh. An `AskRun` keeps what has come in — the model,
    the pages it was seeded from (each opens), what it consulted, its reasoning, the answer
    — and a view of its own (`ask-run`, presented with the command table of what it
    replaced) shows it as it grows. Once the answer is in it is drawn as a page's Markdown
    is (`POST /api/ui-panes`, the UI `answer`), and *Save to the Wiki…* runs `ask-file`, its
    name proposed (a refined page's own, which it saves over). Its cost is not shown: money
    stays out of shipped UIs.
  - **The graph** (step 5, `WikiKit/Graph.swift`, `Explorer.swift`; the author's instruction). Under
    the page, *in the graph*: the `:graph-panel` pane carries its data — the page's type,
    roles, years and aliases; its typed relations by label, each entity a presentation
    (open, describe, the menu), a long group's rest behind "+N more"; its statistics and
    history; its neighbourhood as nodes and edges, which the app lays out itself (a force
    layout, deterministic, the page held at the centre) and draws with its nodes as
    presentations. *explore neighbourhood →* runs `explore-graph`, its query and the page:
    the app's own explorer, a view presented as Ask's is — the query in an editor, its
    input, the examples (`fn=presets`), and the result (`GET /api/graph?fn=cells`, an
    entity as its presentation) as a graph (a row's entities joined in order, labelled by
    the value between them) or a table. `/graph` opened it empty, with the examples; since
    `ticket:bb09a1a9` the route table's row for `/graph` is `show-ui` of the document `graph`
    (the browser's explorer, the author's instruction), so the address shows that document, drawn
    natively as any is, and the app's explorer is what `show-graph` (Go ▸ Graph Explorer) opens.
  - **Link previews** (step 5, `WikiKit/LinkPreview.swift`; the author's instruction). Where the pointer
    rests on a link to a page of the wiki that exists, a popover shows the page's card —
    its type, category and date, its title, its summary, its opening — as the browser's
    link cards do, after the same moment's rest (380 ms; it goes 220 ms after the pointer
    leaves, unless the pointer is on it). The card is the UI `preview`, drawn by the
    server as a pane tree (`Transport.panes`). The framework draws a paragraph's
    presentations each marked with a `TextAttribute` and finds where they were drawn
    from `Text.LayoutKey` (macOS 15, iOS 18), so a link in running text knows the
    pointer is on it; what is shown is the application's (`FrameManager.preview`). A
    pointer's convenience: a touch follows the link, as in the browser.
- **Iroh, the apps' side** (phase 5):
  - MoldableKit's `HTTPTransport` sends through an `HTTPExchange`: `URLSessionExchange` by
    default, or any carrier with a stream, using `HTTP1` (a request written as HTTP/1.1, its
    path and query only, a header unable to end itself early; a response read back). It
    gained `post`, with a token presented for that one request.
  - **MoldableIroh**, a package of its own (`libs/moldable-native/swift-iroh`), so that
    MoldableKit depends on nothing and only an app that wants Iroh brings in IrohLib (1.2.0,
    the release of the server's Kotlin binding; a prebuilt framework of about 40 MB, which
    needs macOS 14.5 and iOS 17.5 — MoldableKit's minimums were raised to match):
    `IrohServer` (a ticket or a bare endpoint id), `PairingCode` (`wiki pair`'s QR code),
    `DeviceKey` (32 bytes in the Keychain, this device only), `IrohExchange` (an actor: the
    endpoint bound and the connection made when first needed, made again once if a request
    fails; n0's relays and discovery, or `direct` for a ticket's own addresses), and
    `IrohTransport.make`/`pair`. No token is kept on the device: the server chooses one by the
    endpoint the connection proves.
  - Tested against the JVM server: the live test (only when `MOLDABLE_IROH_TICKET` names a
    server) was run once against `serve!` on loopback with an echo handler. An unpaired
    device is refused with 403 and told why; on the open path, the server sees the device's
    own endpoint id and the token it brought.
  - The wiki's app: `WikiAddress` (an HTTP(S) address or an Iroh server),
    `WikiReader.connect(_:)`, `deviceID()`, `pair(_:name:)`; a server's copy for offline
    reading is kept under its id. On iOS: scan the code (VisionKit's barcode scanner, with
    camera permission) or paste it; the device's id shown, for `wiki device add`; a server
    opened by its id or ticket. On the Mac: `WIKI_SERVER` may name an Iroh server;
    `wiki-app --id`, `wiki-app --pair 'CODE'`.
- **The pane tree** (phase 1): `co.fwoar.moldable.ui/panes` and `GET /api/ui/<name>?format=panes`,
  described in [[moldable-ui]].
- **`libs/moldable-native`**, the fifth library. So far it holds:
  - **the core**, `co.fwoar.moldable-native.core`, compiled by its `build.sh` into
    `resources/co/fwoar/moldable_native/moldable-core.js` (committed, stamped, reported by
    `check-links` when stale). It is one plain script that leaves `moldableCore` on the
    global: `load(snapshot)`, `setLibrary(sources)`, `panes(source, state)`,
    `panesJSON(source, state)`. What an object is, is the framework application's
    (`co.fwoar.moldable.objects`, now portable so that the server and the core share it).
    (Since `ticket:c9519085`, the author's instruction, also `viewPane(data, state, ref, view,
    type)`: one view of an object apart from its UI, made from the view's data — what the
    server answers `POST /api/ui-view` with, [[moldable-ui]] — and equal to the server's
    pane of it, which the conformance test checks over an empty graph. Since
    `ticket:aec13c06` a port asks for a view through `viewAsked`, `viewAnswered` and
    `viewDrawn`: "A view is asked for when its tab is chosen", below.)
  - **the conformance test**: for the framework's 8 documents and a document using every
    native pane in 3 states, the pane tree the core makes, evaluated by node as one plain
    script (as JavaScriptCore evaluates it), must equal the server's. On its first run it
    caught a release build without datascript's externs, in which every query returned
    nils.
  - its own `deps.edn`, naming the framework by its published commit, with `:dev` using
    `../moldable`; a README; a place in `scripts/publish-libs.sh` (after the wiki, since
    its repository is not made yet).
- **The command loop**, `co.fwoar.moldable-native.loop` (portable, in the core as
  `gesture`, `menu` and `run`): what a gesture on a presentation runs, by the framework's
  interaction model (`co.fwoar.moldable.interact`); the menu it raises; and what running a
  command does — its state effects applied, every other effect handed to the host, a
  missing argument reported for the host to ask for. A port therefore writes none of this
  again.
- **`MoldableKit`** (phase 2, `libs/moldable-native/swift/`), built and tested with Xcode's
  toolchain through `swift.sh`:
  - `MoldableCore`: the JSON model and pane tree, `Core` (the core script in
    JavaScriptCore), `HTTPTransport` (`GET /api/ui`, `GET /api/ui/<name>?format=panes`, a
    Bearer token when given), `LocalTransport` (trees made by the core on the device), and
    `Session`, the one loop: a gesture asks the core what it runs, a command's new state is
    applied and the tree fetched again, `show-ui` and `inspect` are done, and any other
    effect, or an argument to ask for, is said in the window rather than done (sheets and
    pointing come later).
  - `MoldableSwiftUI`: the frame manager and concrete panes for every pane the framework
    draws natively — stack, region, row (by its ratio, one under another where its box is
    too narrow), section, heading, text, table, list, stat, choose (a `Picker`), value,
    button, input, inspector (a segmented control over its views' panes) and columns —
    with every view in one panel anatomy (`ViewFigure`: its source and slots, a body that
    says when it waits or fails, the query line). A presentation is a button: a tap is
    `select`, its context menu (a right click, a long press) is the core's menu. An island
    is shown as text read from its HTML.
  - `moldable-app`: the generic Mac app, a server's UIs in a sidebar.
  - Tests: the core in JavaScriptCore makes the server's trees for every fixture document
    (the fixtures are the conformance test's, written by
    `co.fwoar.moldable-native.fixtures`, which fails when they are stale); a tap through a
    session runs the document's translator and the tree follows; a document is drawn to an
    image; and, given `MOLDABLE_SERVER`, every UI a server lists is drawn and a tap in
    Browse runs over HTTP. Against the framework's own application all 8 of its UIs were
    drawn (33 native panes, 6 islands).
  - Found on the way: an image renderer draws nothing inside a scroll view and leaves
    AppKit-backed controls as placeholders, so snapshots draw the content alone; a
    `GroupBox` drew only its title there, so a section is a panel like the views.
- **Views present their objects, and widths are worked out** (`ticket:69c71ea7`,
  the author's instruction, the author's instruction):
  - A pane's `"presents"` is drawn as a `Region`: it has the object's menu, takes what is
    dropped on it, and while a command asks for such an object it is outlined and a click
    anywhere on it answers. Text that can be selected keeps a click to itself, so it cannot
    be selected for as long (`selectableText`, used instead of `textSelection`).
  - The line saying what to point at floats over the page on the system's glass, over
    enough of the background's colour that its words are read whatever scrolls under it
    (the author's instruction).
  - How wide things side by side are is arithmetic of its own (`Widths`, tested without a
    window). A table's column is as wide as what its cells hold and no wider; where the
    columns do not fit, the widest give way first, down to a least width; where even that
    does not fit, the rows are drawn stacked. A row is as tall as its text wraps, three
    lines at most.
  - The inspector's columns share the room, none narrower than 340 points nor wider than
    608. The line at a column's right edge makes it wider or narrower, remembered for the
    kind of thing it shows; a double click gives it back its worked-out width. A table's
    columns are resized at its heading and remembered by the set of columns.
  - A stat is never broken letter by letter: it stands over its label, then smaller, where
    there is little room. A view with no title has no heading, as in the browser.
- **Reading offline** (phase 3):
  - The framework's application serves `GET /graph.json` under `read` (the wiki already
    did, under the authority `/api/graph` needs), and every pane tree comes with its
    document's `source`.
  - The core answers a document's tested translators (`applicable(source, objects)`, as
    `ui/applicable`); the conformance test checks it against the server's answer, over a
    translator in its own document that only someone who knows someone passes.
  - `OfflineCache` keeps, per server, under Application Support: the snapshot, the
    components, the listing and each UI's source (a name is a file name, never a path;
    files written with complete file protection). What it holds is what the server served
    to the token that asked.
  - `Session` takes a cache. `sync()` copies everything; each UI drawn online keeps its
    source. When the server cannot be reached, the core draws the tree from the copy
    (`offline`), and the loop goes on there: a tap, a new state, the tree made again
    locally. A new session reads a copy kept before. Tested translators are answered by
    the core over the copy, for every object a tree shows (`PaneTree.objects`).
  - The Mac app keeps a cache per server and has a "Copy for offline" button and an
    offline label.
  - Against the framework's own application: all 8 UIs copied and drawn with the server
    out of reach, 6 identical to the online trees; `import` and `schema` differ, their
    components needing capabilities only the server answers (`:import`, `:schema`).
    Offline reading is of the framework's components; a wiki document needs the wiki's,
    which come with the wiki's app (phase 4).
- **iOS** (phase 4, first half):
  - The libraries build for iOS unchanged (`swift.sh xcodebuild -scheme MoldableKit-Package
    -destination 'generic/platform=iOS Simulator' build`); the Mac app is Mac-only.
  - Phone layouts, each chosen by the pane's own box (`ViewThatFits`), never the screen: a
    table that does not fit is a card per row; columns that do not fit side by side are a
    stack, the last pane shown with a button back (the close command of that pane); a row's
    children one under another. Targets are at least 44 points on a touch screen
    (`fingerSized`), and a long press raises the menu a right click does. A narrow box on
    the Mac draws what a phone draws, so the snapshot test draws the test document at 390
    points too.
  - The generic iOS app is an app package, `swift/Apps/Moldable.swiftpm` (SwiftPM makes no
    iOS app bundle; Xcode builds an app package): a server's address, then its UIs, with
    the offline copy. Its bundle identifier is a placeholder (`com.example.Moldable`), to be
    set by whoever signs it. Its Info.plist allows plain HTTP on the local network and
    says why it asks for local-network access.
  - Not yet run on a simulator: this Xcode (iOS 27.2 SDK) offers no simulator device, those
    installed being iOS 18.1. The app was built for the generic simulator, and its bundle
    checked (the core's script inside it, iOS 17 the minimum).
  - Found on the way: on macOS, writing the offline copy with complete file protection was
    refused ("operation not permitted") where plain atomic writes succeed, so the
    protection is asked for on iOS only, where it means something.
- **Markdown, natively** (phase 4, second half):
  - The `:markdown` pane carries the page as a document: the parsed tree as plain data,
    with what only the application can say already resolved — the wiki's links (`href`,
    `label`, `missing`), its headings' ids, its query blocks as their drawn result (an
    island) ([[moldable-ui]], "`:markdown` is a document").
  - MoldableKit draws CommonMark's and GitHub's nodes with SwiftUI (`Markdown.swift`):
    headings (with their ids, to scroll to), paragraphs as one run of styled text, lists,
    task items, quotes, code, tables (scrolled sideways only where they do not fit), rules,
    images, notes (numbered, a tap scrolls to the note). Math an application gives no
    drawing for is drawn as its TeX, in a code face (the wiki's is drawn natively). A node of an application's dialect
    is drawn by what the application registers (`FrameManager.markdown`: inline or block);
    one nobody knows is drawn as its children, or its label.
  - A link is followed through the application's route table: `Session.follow(href)` asks
    the core (`address(table, frame, path)`, `co.fwoar.moldable-native.loop/address`) what
    the address runs — the route's params as the command's arguments, as the browser's
    router does — and runs it through the one loop; its fragment is pointed at, and the view
    scrolls to it. An address outside the application is the system's to open.
  - Effects of the application's own are done by the application (`Session.handle`).
  - **Its parts are presentations** (the author's instruction; [[moldable-ui]], "A document's parts
    are presentations"). A node that presents something carries it (`"presentation"`).
    A heading, a code block and a table are drawn `.presenting(…)`: a tap is the select
    gesture where a translator offers one (elsewhere the text inside stays selectable).
    They are prose, so selecting text wins (the author's instruction): the system keeps the long press and
    right click for selecting and copying, and the part's menu is a small button in its
    corner. Its entries are also accessibility actions. A link in a run of text (a link out, a wiki link) is an address,
    `moldable-present:` and the presentation: opening it is the select gesture on what it
    presents, so a wiki link runs the page's translator (`open` → `navigate`, which
    follows its `href`) and, while a page is wanted, answers it. Inside `Text` a link
    has no menu of its own yet. The session does `navigate`, `scroll-to`, `copy` and
    `copy-link` (the platform's pasteboard) and `open-url` (the system).
- **The wiki's app** (`libs/wiki-apple/`; built in `libs/wiki/apple/` and moved,
  the author's instruction):
  - `WikiKit`: a `WikiReader` over a wiki's server. A page is the `page` UI in the state
    `{page: ref}`; `show-page` and `show-home` are its effects; the shell's route table
    (`ui/shell.edn`, fetched as the `shell` document's source) decides what a link shows;
    the pages read are a history to go back in. It draws the wiki's own nodes: a wiki
    link (a page the graph lacks marked), a note's mark (a ✎ that opens the note at
    `/ann:<id>`; the span it marks is not yet set apart).
  - A token, where the wiki grants an anonymous reader less than it needs, is kept in the
    Keychain (`TokenStore`), never in defaults or a file.
  - `wiki-app` (the Mac: `WIKI_SERVER`, `WIKI_TOKEN`) and `Apps/Wiki.swiftpm` (iOS: the
    address and the token asked for, then the pages), both built; the iOS app for the
    generic simulator.
  - Tested over recorded pane trees of the example pages the program ships
    (`example-concept`, `example-author`, drawn on the JVM) and the template's shell: a
    page drawn natively, a link followed to the next page through the routes, back again,
    a heading's address pointed at.
  - Not yet: run against a live wiki (the wiki's server listens on every interface, so
    this session did not start one). It has been installed and launched on an iPhone.
- **The wiki read offline** (the author's instruction: cached read-only — the graph, the wiki's
  components and the pages read kept on the device; no outbox):
  - **The wiki's core**, `wiki.native` (`libs/wiki/src/wiki/native.cljs`), compiled by
    `scripts/build-native.sh` into WikiKit's resources (`wiki-core.js`, stamped, committed,
    reported by `check-links` when stale): the moldable native core's API with the wiki's
    objects (`wiki.graph.core`'s adapter), components (`wiki.ui`) and Markdown. It is what
    `wiki.ui.local` is to the browser, for a port.
  - The native core was split for it: `co.fwoar.moldable-native.api` is the API, with
    `configure!` (what an application's drawings are given, and the bindings drawing
    needs) and `host` (the port's host object, `moldableHost`); `co.fwoar.moldable-native.core`
    is now only the framework application's entry (its adapter, then `install!`).
  - **What a drawing is handed comes through the host object**, as the plan had it:
    `text(ref)`, a page's Markdown, and `namespaces()`, the namespaces the server served
    (`GET /namespaces.json`, made from the program and the graph — no file of the
    knowledge base's: the author's instruction), both answered by the port from its copy
    (`Core.provide`): the copy keeps the set it was last given, as it keeps the graph. The graph's attributes are read from the
    graph loaded; a listing, a search and the models are not given, and what needs them
    draws their absence.
  - **The texts a page needs are what the server read to draw it:** `GET
    /api/ui/<name>?format=panes&texts=1` adds `"texts"` ({ref Markdown}, read under the
    request's authority). WikiKit asks every tree for them (`HTTPTransport.panesQuery`),
    the tree carries them in `PaneTree.extras`, and the session tells the app of each tree
    the server sends (`Session.received`), which keeps them (`OfflineCache.keep`, kind
    `texts`). A page read online can therefore be read again offline, its notes included; a
    page never read is drawn without its text (its place in the graph still drawn).
  - **What is like what is kept the same way** (`ticket:88238fac`, the author's instruction):
    the vectors are the server's, and no device has them. A tree asked for with `texts=1`
    also carries `"like"` — what its `:neighbours-of` and `:uncovered-sources` panes say,
    read back out of them (`wiki.ui/like-said`: `{"neighbours" {ref [...]} "uncovered"
    [...]}`, a key only where a pane was given an answer). `WikiReader.keepLikeness`
    keeps it (`OfflineCache`, kind `neighbours` by ref; `uncovered.json`), the wiki's
    core is given the two capabilities (`wiki.native`: `:neighbours`, `:uncovered`),
    answered by the host's `neighbours(ref)` and `uncovered()` from the copy, and a pane
    drawn offline is then the one the server drew (a test compares the trees). What was
    never asked online has no answer: the pane says nothing is at hand, as the server
    does where there are no embeddings — a plain absence, never an error. So that a
    pane says "none is like enough" again and not "nothing is at hand", one that was
    given an empty answer now carries `"items" []`.
  - **The core is told when its host holds something else.** A pane that draws a
    capability's answer is kept from one drawing to the next (the framework's output
    records, keyed by `:cap-version`), and the core's was the constant `:local`: a page
    drawn before its text was kept stayed without it until the graph changed. The host
    object may now answer `version()` (`co.fwoar.moldable-native.api`), and WikiKit's
    counts what it has kept since the core was made (`KeptCount`, raised in
    `Session.received` when a tree brings texts or likeness).
  - **The two panes are drawn natively** (`WikiKit/Neighbours.swift`, registered as
    every wiki pane is): each item a row that presents its document — a tap is the
    select gesture, a held finger or a right click its menu — with the similarity
    beside it and, for a neighbour, whether the page links it ("not linked"); for an
    uncovered source, the page nearest it. The pane's `empty` line is drawn where there
    are no items, and a titled one names what it is of in its heading (`"subject"`, a
    link: "Pages like *Graph store*").
  - **Similar pages, in the app** (`ticket:b116279f`, the author's instruction; left from
    `ticket:111f6829`, [[moldable-ui]]). The command `similar-current` (the palette's
    *Similar pages*, where the page shown was embedded) and the address
    `/similar/<ref>` (the route table's `show-similar`) were the browser's: its shell
    does both effects in its script. **An application's own effect is now the core's to
    say in the framework's** (`co.fwoar.moldable-native.api/effects!`, over
    `loop/said-as`: every effect `run` hands back is offered to the application's
    `(fn [effect state])`, which gives the effects to do in its place, or nil to leave
    it), so no port writes it again. The wiki's core (`wiki.native/said`) says
    `similar-current` as `navigate` to `/similar` + the page's address, and
    `show-similar ref` as `["show-ui" {"value" "similar"} {"of" ref}]`: `show-ui` may
    now carry the state it is shown in, over the address's query
    (`Session.perform`). So the session follows the address through the route table,
    shows `ui/similar.edn` as the browser does, and back and forward and a link to
    `/similar/<ref>` show it again; offline the view is drawn by the core from the
    neighbours kept (the view's tree carries `"like"` as any does). Tested:
    `loop-test/an-applications-effect-is-said-in-the-frameworks`,
    `wiki.native-test/similar-pages-are-the-cores-to-show` (the address, the effects,
    and the view drawn offline equal to the server's), and WikiKit's `SimilarTests`
    (not offered for a page with no embedding; the command, the address, back and
    forward). *Not looked at on a device.*
  - **`/ui` is the document `uis`** (`ticket:fccecb5d`, the author's instruction), as in the
    browser ([[moldable-ui]]): the app's gallery pane and its `show-ui` handler are
    removed. Which document the address of no UI shows is the core's to say: `run` hands
    the host `["show-ui" {"value" "uis"}]` where the command names none
    (`loop/list-document`), and `loop/document` (`Core.document(shownBy:)`) says the
    document a `show-ui` command shows, so the session keeps the list's state in the
    address (`/ui?components==1 asc`) as it does any UI's. `LinkPane` draws each of a
    `:link` pane's `links`, one to a line. Of the document's two buttons, `design-ui`
    opens the designer on `/ui/<name>?design=1` (`MoldedView(document:)`, as molding a
    view does: on the Mac its own window, [The designer on the Mac](#the-designer-on-the-mac);
    on iOS and iPadOS over what is shown, [The designer on iOS and iPadOS](#the-designer-on-ios-and-ipados);
    offline it says the designer is the server's), and when
    it has saved the list of UIs is asked for again;
    `ask-for-ui` says only that it is done in the browser's designer — the name a new UI
    is given from the request's words is computed in the browser's client
    (`co.fwoar.moldable.client`), and would have to become portable code the core runs
    before a port could do it. **Not done**: a `document:`/`component:`/`view:` object
    still has no address of its own (the wiki's `href` reads it as a page's ref; `uis`
    opens such an object in the inspector by a translator), and `GET /api/ui`'s
    `components` is still sent — the designer's palette reads it (`designer.cljs`), the
    native listing does not (it reads `uis` and `library`).
  - `WikiReader` makes its session with the wiki's core (over HTTP and over Iroh alike).
    Opened online, it copies the wiki — `Session.sync()` and `namespaces.json` — when no
    copy is kept or the copy is over an hour old; the Go-to menu has *Copy for Offline*.
    Link previews are drawn from the copy too (`Session.panes`: the server's tree, else
    the core's).
  - **Conformance:** `wiki.native-test` runs the bundle in node, its host object answering
    from the server's own reads, and requires the pane trees of the shell, three pages, a
    preview and the answer view to equal the server's (and a page with no text kept to
    equal the server's drawing of it without one). WikiKit's `OfflineTests` draw pages and a
    preview in JavaScriptCore from a copy (`Fixtures/offline-copy.json`: the graph of a
    knowledge base new from the template, made in a directory of its own, cut down to the
    example pages, with the trees the server drew over that same copy; written by
    `clojure -M:test -m wiki.native-fixtures` — the same bytes at every run over the same
    checkout, so the fixtures change only when a pane or the template does: the one fact
    the new knowledge base starts with is the shipped template's, where it used to be made
    at each run under another id, and nothing is taken from the clock, neither the time
    the snapshot was built nor the time its uncommitted transaction file was written
    (`ticket:f79999f5`, the author's instruction). **What they are made from is the checkout,
    not only the panes** (`ticket:c03dc109`, the author's instruction): the template is taken
    from the checkout as it stands — its Meta pages, the schema, the types — and every
    entity's number is in the copy, so an attribute or a type added, or a Meta page
    added or linked otherwise, changes the fixtures though no pane changed, and they are
    written again then too. The report that two runs differed "with nothing changed" was
    made on a branch from before `ticket:f79999f5`; since it, three runs over one
    checkout — one under another time zone and temporary directory — gave the same four
    files, and what a run still shows modified is fixtures an earlier commit left stale
    (the schema's commit for the issues' records had).
    `clojure -M:test -m wiki.native-fixtures --check` writes nothing and says whether the
    committed fixtures are what the checkout gives (exit 1 if not), which tells the two
    apart. **The same command writes every fixture of that directory** from that new
    knowledge base (`ticket:e18b7df7`, the author's instruction): the page trees
    `page-example-concept.json` and `page-example-author.json`, `preview-example-concept.json`
    and `graph.json` beside `offline-copy.json`; they were once written with
    `bin/wiki ui page --panes` over this knowledge base's own graph, which draws its frame
    stereotypes as presentation types and so differs from a checkout to another.
    Writing them also writes `Fixtures/inputs.stamp`, a hash of the fixture files and of what the writer
    reads of the checkout (the Meta pages the index names, the schema, the types, the
    namespaces, the program's UI documents and components, and the native bundle's portable
    code); `check-links` reports the fixtures stale when it no longer matches, as it does a
    bundle, without the minute `--check` takes (`ticket:59002431`; it does not see a change
    to the template's graph transactions alone, which `--check` does). It was this knowledge base's graph until its
    log and transaction labels, carried into the library, stopped `publish-libs.sh`
    (the author's instruction)), every request
    failing as an unreachable server's does.
  - It names MoldableKit by path, beside it here; a package split out must name another by
    a repository whose root holds its `Package.swift`, to be settled when the libraries
    are split.
- **The platform's guidelines on iOS** (the author's instruction): a review of the iPhone app
  against Apple's guidelines, on the simulator, found its toolbar never shown, and its
  findings were worked through:
  - **The toolbar and title are the frame's to place.** iOS shows a title and a toolbar only
    from inside a navigation container, and they had been attached outside it.
    `FramedView` now takes the application's toolbar (`bar:`) and title, and draws them in
    its split view's detail, or in a `NavigationStack` where the frame has no aside. In a
    compact width the split view opens on what is shown, with the sidebar a step back, and
    choosing in the sidebar returns to what was chosen. The frame's helpers that divide the
    tree are `FrameParts` (`parts`, `complementary`, `flattened`).
  - **A phone's toolbar is short.** On a phone, `WikiBrowser` puts Back and Forward in the
    bottom bar (as Safari has it), keeps Ask at the top, and folds the rest into one *More*
    menu: the page's writing, Go To, Upload, Copy for Offline and *Change Wiki…*, which asks
    first (it was a button floating over the page). On a Mac or an iPad every action stays in
    the top bar. The bar's title is the page's first heading (`WikiReader.pageTitle`), else
    its ref.
  - **What is on this page** opens beside the page only where there is room. On a phone it
    is a sheet, half-height or full, with Done, opened from the bottom bar and never by
    itself. (An inspector hidden on a phone still lent the page its title and toolbar.)
  - **Pairing:** the scanner is a sheet with Cancel. The camera is asked for there. Where
    access is refused, the sheet says so and opens Settings, and a scanner that cannot start
    says why. Without a camera, the form says to paste the code.
  - **Errors are sentences** (`plainly(_:)`, MoldableCore): a refusal, nothing at the
    address, a fault at the server, a server out of reach, being offline, instead of the
    program's description. A drawing that failed offers Retry beside the notice
    (`Session.retry`, cleared whenever the notice changes).
  - **The rest:**
    - the search box looks like the system's field: a magnifier, a clear button, Search on
      the keyboard, a spinner, and "No results" rather than red text. It stays the shell's
      component in the sidebar, since `.searchable` would put it in the page's bar.
    - the top links wrap (`WrappingRow`) instead of stacking.
    - a presentation's menu stays a popover on a phone.
    - what a tap selects is a button to VoiceOver, with the tap as its action.
    - a heading's height and a text area's lines scale with the text (`@ScaledMetric`), and
      a stat is `.largeTitle`.
    - rows that overflowed a phone's width wrap or stack: the graph panel's facts, Ask's
      seeds, the explorer's input row. The explorer's table scrolls sideways.
    - small targets are finger-sized.
    - the prose menu's button sits beside its text, not over it.
    - the gesture is named in menus only on a Mac.
    - scrolling to a place honours Reduce Motion, and a link preview is no wider than the
      screen.
  - **A passage selected on the phone** (the author's instruction): a selection's own menu (Copy,
    Translate, Share) now also offers *Annotate* and *Highlight*. A SwiftUI `Text` keeps its
    selection to itself and its menu cannot be added to, so on iOS a paragraph of what is
    shown is drawn by UIKit's text view, read only (`SelectableProse`). Its runs carry over
    in UIKit's attributes (emphasis, code, strikethrough, links, colours, a footnote's raised
    number), a link tapped is followed through the environment's `openURL` as a `Text`'s
    is, and the menu has the application's `FrameManager.selectionActions` after Copy. The
    wiki registers `annotate` and `highlight`, which run the page's command with the passage,
    as the toolbar's menu does with a selection on the Mac. The rail and link previews keep
    `Text` (`proseIsShown` is set only on the page's own column), and so does the Mac.
  - **The sidebar's links on a phone** (the author's instruction): the top links and search hits
    were followed, but the sidebar stayed in front, so nothing seemed to happen. A compact
    split view now shows the page whenever the session goes anywhere. A notice that only
    reports a success (*Copied 31 UIs…*) clears itself after a few seconds.
  - **A crash on the Mac** (the author's instruction, the author's instruction): an accessibility client reading the
    Mac app recursed without end in SwiftUI's label (a label SwiftUI put on an AppKit
    view, asked of that view again). It came only after following a link in an inspector
    card (the author's instruction) — to a pane drawn as an island, its HTML read a moment before each
    crash — and the island was the one place selectable text carried a label of its own:
    on the Mac selectable text is an AppKit text view. The island's text is now read as
    itself, with no label. (A first guess, the prose menu's row, changed nothing: its
    rearrangement — the actions on the text, no container around the search field or the
    notice bar, a tap a button to VoiceOver only on iOS — stays.) Not reproduced in a
    test: SwiftUI builds its accessibility tree only for a client in another process.
  - **The inspector's cards** (the author's instruction): what a card opens goes beside it, after the card
    it was opened from, as in the browser — the core's `drill` is told which card
    (`given["depth"]`, the browser's `data-depth`). `PaneContext.depth` is the card a
    view is drawn in (the `columns` pane sets it for each), and every gesture made in it
    says so: a click, a tap, VoiceOver's action, a menu's choice, a link. Without it the
    path started over and the card was replaced. An island's links are followed too: a
    link that presents an object (`data-pt`, `data-pobj`, as the tree view draws them)
    points at its presentation, so following it is the select gesture on the object, and
    any other is an address, through the route table (`PaneContext.open`, as a page's
    links are).
  - **The inspector as a column browser** (the author's instruction): the `columns` pane is drawn
    as Finder's columns are, not as cards in a row — a column per object on the path,
    side by side in a horizontal scroll view as tall as the window, each column's name,
    type and view tabs fixed at its top and its view scrolling under them. The object
    opened in the next column is shown chosen in this one (`PaneContext.opened`: a
    tinted, bold presentation, the accessibility trait *selected*), and the browser
    opens on its newest column and brings each new one into view. A column is 340
    points, grown with the text size and never wider than the browser; on a phone it is
    the screen's width and the columns snap. Every UI, the browser and a page
    alike, is given the window's whole width: the frame imposes no measure, and one is
    the document's or its components' to set the author's instruction. The Markdown component fills its container; a measure or a margin comes from the structure that holds it the author's instruction. A `:measure` is that structure: the core gives its length taken apart (`amount`, `unit`), and the port caps the pane's width (a rem or an em is the body text's size, grown with it; a percentage is of its container) the author's instruction. Its controls
    are drawn as controls: a `choose` with no title is a labelled menu, not a panel
    headed by its source's name, a menu takes its share of a row rather than the width
    of its longest option, and a text area has its label above it, a border and its
    placeholder. A view's query line is left out where there is no query. A `tree` view
    is now drawn natively too: the core gives its nodes as data
    (`co.fwoar.moldable.ui/tree-nodes`: roots by title, a node met again on its way
    down a leaf marked `cycle`), each a presentation under a disclosure.
    Once an object is opened, the browser is also **framed in the page**
    (the author's instruction): it asks the page's scroll (`FollowingScroll`, through the
    environment's `revealInPage`) to bring it to the top, in a quick animation (none
    with Reduce Motion), so that on a phone the card fills the screen after a pick and
    what is above it is seen to have moved out of view.
  - **Graphs and timelines drawn natively** (the author's instruction): the two views the browser
    draws as SVG reach a port as data, so no query's result is left an island. The core
    lays them out once for both (`co.fwoar.moldable.views/view-data`, over the same plan
    the SVG is drawn from): a graph's nodes where d3's forces settle them, each a
    presentation with its radius, its colour as the application gives it and whether its
    name is shown, and its edges by node index; a timeline's bars by start, each with its
    span as text, and the axis's ticks. Rows that cannot be drawn so say why
    (`"problem"`); no rows are an empty drawing. The port fits a graph's extent to its
    panel (a small graph drawn larger, up to two and a half times), draws its edges with
    arrowheads and its discs in a `Canvas`, and puts over each disc a target a finger can
    hit that is the node's presentation — select it, raise its menu, read what it is by
    the pointer. A timeline is a row per object, its name a presentation beside its bar
    on an axis of years.
  - **The command table as the menu bar** (the author's instruction): a command that names a menu
    (`:menu`, with what the item says, `:label`, else its doc, and a key, `:keys`:
    `"cmd+opt+i"`) is an item in the menu bar, as a CLIM command table's menu is.
    `MoldableCommands` (the wiki's apps: `WikiCommands`) reads the command table of the
    window in front (`FocusedValues.moldableSession`, which `FramedView` sets), so the
    menus change with what is shown; chosen, an item runs through the session like any
    command, and asks for what it lacks — Inspect is pointed at an object, a value is
    asked for in a sheet (its title ends in an ellipsis where it asks). The framework's
    table has *Object* (Inspect ⌥⌘I, Describe ⌥⌘D, Show in Graph Explorer) and *Go*
    (Home ⇧⌘H, Graph Explorer ⇧⌘G); the wiki's adds *Page* (Edit Page ⌥⌘E, Refine
    Page, Share Page). On an iPad the same declaration gives the keys (holding ⌘ lists
    them). SwiftUI's menu bar is declared, not built: there is room for four menus of a
    table's own.
  - **The graph's editors, a query, a folder and a search drawn natively**
    (the author's instruction): `schema`, `facts-of` and `query` (the framework's) and `folder`
    and `search-results` (the wiki's) give a port data, not an HTML island. The editors
    send rows of text, each with the push-button that takes it away (`schema-remove`,
    `fact-retract`), and their **forms**: `co.fwoar.moldable.ui/form` makes the fields
    (gadgets that hold what they are given under a live name, `form:<id>/<field>`; a
    check box is the new `toggle-button` class) and the button that sends them, its
    command with `{field value}` last as the browser's `data-form-command` sends it. In
    Swift, `Gadget.sending` builds that command from the session's live values, so a
    form's button runs through the one command loop like any other. A query's box is a
    text area whose button sets the slot, and its answer is a view's pane, from a new
    capability, `:query-data` (a table's columns and rows, a tree's nodes, a graph's or
    a timeline's layout, or the error). A folder sends its path back and its entries as
    links, and a search sends a card per hit with the terms to mark. Where the
    application gives no schema or facts to edit (the native core gives the schema
    read-only and no facts), the editors show rows without forms, as the browser does.
    The import screen stays an island.
  - **Source pages, their notes marked, drawn natively** (the author's instruction): a source's
    title and crumbs (`source-title`) are a pane. `standoff` gives its children's panes,
    with the Markdown document's tree marked: `wiki.standoff/anchor-doc` finds each
    anchor's quote as `anchor` finds it in drawn HTML. It reads the tree's text as the
    drawing's text nodes read: after the text drawn before it (the title), a line break as
    a newline, a wikilink as its label, raw HTML and an island as their HTML's text, a
    footnote reference as its number, a newline after each block, and the footnotes after
    the body under their heading, each with its links back. It then puts in the
    `ann-open`/`ann-close` nodes a wiki page's inline markers make, so the port draws a
    source's notes as it draws a page's: the ✎ that opens the note, and the place the
    note's card scrolls to. Over random quotes from every Markdown source, the tree and
    the drawing count the same number of occurrences of each (an occurrence recorded in
    the browser picks the same passage natively). A quote found in the title or in a
    footnote is not an orphan, but is not marked in the tree. A text that has no tree (a
    PDF's preformatted pages) stays an island, marked in its HTML.
  - **Tables drawn by AppKit on the Mac** (the author's instruction): a `table` pane (a view's rows,
    a query's answer) is an `NSTableView` there, not a grid. Its columns are the pane's,
    sorted by a click on a heading (by what each cell says, as the Finder sorts names),
    resized and reordered, and remembered for each set of columns; typing selects by the
    first column; a row opened (double-click, Return) is its object selected, as a click
    on it would. Each cell is the same presentation as anywhere else, hosted in the
    cell, so a click or a menu on an object still goes through the one command loop. A
    row dragged carries its object: on the pasteboard as the presentation's JSON (the
    kind `co.fwoar.moldable.presentation`) and as its title. A phone and an iPad keep
    the grid, or a card per row where it does not fit.
  - **An island takes the colours of where it is drawn**: the HTML
    reader fixes black text (and a colour behind it) whatever the appearance, so a pane
    still drawn from its HTML — a source extracted from a PDF, its pages in a `pre` — was
    black on black in dark mode. Those colours are dropped as the text is read; it is
    drawn in the colours of its place, its links in the tint.
  - **Drag and drop** (the author's instruction): every presentation can be dragged
    (`PresentationItem`, a `Transferable` of the presentation's JSON as
    `co.fwoar.moldable.presentation`, and its title as text for anywhere else), and so
    can a row of the Mac's table (the same kind on the pasteboard). A presentation
    that some `:drop` translator says may be dropped on (`Interaction.Answer.drops`, the
    core's `loop/drop-target?`) takes one, lit while it is held over it; let go, the
    core says what runs (`loop/drop-hit`) and `Session.drop` runs it with what was
    dragged as `object` and what it landed on as `target`, the card's depth given as a
    click's is — so in the inspector an object dragged onto a card opens after it.
  - **Windows, and opening again where each was** (the author's instruction): an object's
    menu has Open in New Window (the framework's `open-window` command; on the Mac the
    Object menu has it too). Its effect is the host's: where the application can open
    windows — the Mac, an iPad — `Session.openWindow` opens one of the app's window
    group at the object's address (`WindowGroup(for: String.self)`), each with a session
    of its own (on iOS over the same connection and offline copy: `WikiReader.another`);
    on a phone the address is followed in place. Every window keeps the address it shows
    with it (`SceneStorage`) and opens there again when the system restores it.
  - **Off the home network, and saying why it is offline**: the
    Iroh exchange kept the endpoint it first made for as long as the app ran, and on a
    failure only made a new connection on it — so an endpoint made on one network (or
    whose sockets iOS closed while the app was suspended) stayed broken on the next,
    and the app read its copy. A failed request now lets go of the endpoint as well
    and tries once more on a new one (Retry starts clean), and making a connection
    gives up after 25 seconds with a reason. The offline notice says why
    ("Offline: reading the copy of …. The server didn't answer over Iroh …"), and an
    error's own description is used: `plainly` had taken every Swift error for one of
    Foundation's (all bridge to `NSError`) and said only "The operation couldn't be
    completed".
  - **The back button to the sidebar stays there** (the author's instruction): on a phone,
    the arrow that shows the sidebar often brought the page straight back. The sidebar's
    row follows the address shown, and any change to it showed the page, including the
    frame marking the row itself and the list letting go of its row as the sidebar came
    back. Now only a row the reader picks shows the page (`Frame`'s `mark`).
    That was not all of it (the author's instruction): reproduced on the simulator, the
    address itself went wrong. A page slow to come (the first, at launch; any, over Iroh)
    overtaken by the next one followed still wrote its address when it ended, so the
    session's address named a page that was not shown, and the change sent the phone
    from the sidebar back to the page. An address followed (or a command with a route)
    now counts as a navigation, and one overtaken by a later one leaves the address
    alone (`Session`'s `navigation`).
  - **Math, natively** (the author's instruction): the wiki's `$…$` and `$$…$$` are drawn
    in the apps as the browser draws them, without a web view. KaTeX reads the TeX, in
    the wiki's core: `wiki.math` (what `wiki.ui.math` typesets with in the browser) turns
    it into MathML, and `wiki.native` offers it to the port — a core offers its port what
    it adds with `api/offer!`, called as `Core.offered`/`Session.offered` (awaited), or read while drawing as `Session.said`. The framework
    lays the MathML out itself (`MathML.swift`: TeX's layout, simplified — operators
    spaced by what they are, scripts that tuck under an italic letter's lean, fractions
    on the math axis, radicals, accents and limits over and under, fences that stretch,
    `aligned` tables), in the platform's type (STIX Two where the system has it, Times
    New Roman on iOS; no face shipped), and draws it as a mask in the text's colour
    (`MathFigure`). Inline, a formula is an `InlineFigure` carried by its run of text —
    its characters are its TeX, for copying and reading aloud — and drawn on the
    baseline both by `Text` and by the selectable text view; displayed, a `FigureView`,
    centred, sideways where it is wide. All 773 formulas in the wiki lay out; one KaTeX
    cannot read is drawn as its TeX.
  - **The pairing code names the relay** (ticket `ticket:45241370`): a
    ticket holding only the server's id left a device off the home network waiting on n0's
    discovery. `serve --iroh` now watches the relay its endpoint is at home on (`serve!`'s
    `:on-relay`, the binding's `watchHomeRelay`) and records it in `.wiki-iroh-relay`
    (gitignored: this machine's, not a secret), and `wiki pair` puts it in the code's ticket
    (`id-ticket` with a relay, no addresses). The app goes to that relay at once, and keeps
    the ticket as its server, so it keeps the relay too. A code made before the server has
    ever run says it names no relay.
  - **The app remembers the relay of its last good connection** (`ticket:eaa8d5da`): a server's home relay can move after its ticket was scanned. Once a
    connection is made, `IrohExchange` asks its endpoint where the server is
    (`remoteAddr(id:)`) and, where the relay differs from the one it was given, says so
    (`onRelay`); WikiKit keeps it in `RelayMemory` (the defaults, by the server's id) and
    connects next time by way of it (`IrohServer.via`), the ticket's other addresses kept.
    The stored server text is left alone, so a window's address does not change under it.
  - **The presentation type is declared** (`ticket:10b69b3e`): `co.fwoar.moldable.presentation`
    (conforming to `public.json`), which `Drag.swift` exports, is in
    `UTExportedTypeDeclarations` in all four apps — the iOS apps' Info.plists and the Mac
    bundles `swift.sh bundle` writes — as an exported type must be.
  - **What a phone shows has one source** (the author's instruction: "We just need to make sure
    there's a single source of truth for what is visible at any point in time";
    `ticket:f7c046bf`): the sidebar's back arrow kept sending the phone back to the page,
    because three things moved the split view — the frame marked the list's row from the
    address (and on a phone a list's selection *is* the split view's navigation, so marking
    the row as the sidebar reappeared pushed the page again; at the start of the history no
    row matched, which is why going all the way back helped), any redraw (`loading`), and
    any change of address. Now the compact column moves to the page on one thing only, a
    navigation beginning (`Session.navigation`, public: following, back, forward — never a
    redraw or a retry), and to the sidebar only by the reader's back button. On a phone the
    sidebar's rows are buttons that follow their address and the list has no selection;
    where there is room the selection marks the row shown, as before. The operator
    confirmed it fixed.
  - **A note's own address** (`ticket:ab9cdb0b`, from the iOS review's tickets): a note's marker (" ✎") and a note found by search link to
    `/ann:<id>`, which the route table runs as `show-annotation`; the apps had no handler,
    so a tap said "not done here yet". Now WikiKit asks the wiki's core for the note's page
    (`annotation-page`, offered by `wiki.native` from the graph loaded — `:ann/on` — so it
    works offline, read through the library's new `api/snapshot`), shows it, and the address
    becomes `/<page>#ann:<id>` with no step of its own in the history, as the browser's
    `replaceState` has it: an effect says where what it showed really is with
    `Session.shown(at:)`, which `go` takes in place of the address followed. A fragment
    is now pointed at decoded (`#ann%3A…` was never found), and kept as written in the
    address.
  - **What is shown without a route is a step, and a UI's state is in its address**
    (`ticket:02e2663f`, part of `ticket:38db6765`). A tree the app
    makes itself (`Session.present`: the UIs, the graph explorer, Ask) now clears the UI
    by name shown before it, so the title, the page's actions (Edit, Annotate, Refine,
    Share) and a redraw no longer belong to a page that is hidden. (A command with no route
    was also made a step in the history, at an address of its own; that was undone — only
    what the route table routes is routing, below.) An address followed keeps
    its query, which the session holds while the navigation's command runs
    (`Session.query`): `show-ui` takes it as the UI's state and `show-graph` runs the query
    it names, so those addresses come back on Back, Forward and a window restored. Still
    the browser's alone: a UI's state written to the address as it changes (a drill, a
    choice). The session's code is in three files: `Session.swift`, its navigation
    (`Session+Navigation.swift`) and the trees not shown (`Session+Panes.swift`).
  - **A ref is shown by the UI document for its kind** (`ticket:e1c07346`): the apps opened every ref with `page`. The rule the server's
    `page-view` followed is now portable, `wiki.views/shown-by` — the index and the log a
    `document`, the facts `facts`, a federated page `federated`, a raw PDF or web page a
    `frame`, another file under `source:` or `raw:` a `source`, a path with no extension a
    `folder`, anything else a `page` — and the server (which alone also asks whether a wiki
    page is there), the wiki's core (`shown-by`, offered) and so WikiKit's `open` all follow
    it; the browser's `shown-as` makes the same choice with what else it needs. So the
    index and the log no longer carry a page's Edit and Annotate, a source is drawn with its
    breadcrumbs and stand-off notes (and a passage selected on it can be annotated), and a
    folder lists. The facts, a federated page and a frame were drawn by components with no
    native pane (`:facts`, `:wikitext`, `:raw-frame`): each has one now (`ticket:17691f8c`,
    `ticket:910ba191`, `ticket:0d74ef4f`).
  - **A federated page and the upload are drawn natively** (`ticket:910ba191`, from the iOS
    review, the author's instruction). The last two of that ticket's islands:
    - **`:wikitext`**. The browser draws a federated page's wikitext with a script
      (`wtf_wikipedia`), which no native port runs: its island said only that the wiki
      was being consulted. The component now prepares one model: the title, where the
      page came from and when, and — for a port — the page **read as Markdown** by
      `wiki.wikitext` (portable, no regular expressions), handed on as the same document
      tree a page's Markdown is, so `WikitextPane` draws it with the Markdown pane and
      its links are followed inside the same wiki. The reader shows what the browser's
      script shows — headings, paragraphs, lists, links (a link's trail, a subpage, an
      address outside), bold and italics, mathematics — and leaves out what that leaves
      out: templates, references, comments, tables, files, categories, and the sections
      that only list sources. The browser's HTML is unchanged, byte for byte; what only
      it needs (the wikitext, the anchors) is under keyword keys, which a pane does not
      carry. Not done natively: the stand-off notes' marks in the text (the notes
      themselves are in the rail) and a heading index for a federated page.
    - **`:upload`**. Its button is a gadget naming the `upload` command (the HTML is the
      same). A port has no drop target, so there the command asks for the files:
      WikiKit's `upload` effect shows the file chooser (`WikiReader.choosingFiles`, the
      one the bar's *Upload for Ingest* shows), and what is chosen is uploaded as before
      — `upload-files`, the name and the note asked for in a sheet.
    What is left `:kind :island` is `:import`, `:grid`, `:ask` and `:ask-actions`.
  - **A window's address is kept with its wiki; a new token connects again**
    (`ticket:e6d56938`): a window's `@SceneStorage` address is the
    window's, not the wiki's, so after Change Wiki (iOS) or another server in Settings
    (Mac) the window tried the last wiki's path in the new one. `WikiBrowser` now keeps the
    address with the wiki's identity (`WikiReader.wiki`, its offline copy's directory) and
    opens it again in that wiki only (`Kept`; one kept before, with no wiki, is taken as
    the current one's). On iOS a token saved in the server form, or the device paired
    again, drops the reader made for that wiki (`Readers.forget`), so the next connects
    with it — the Mac app's `serverRevision` does the same there.
  - **Navigations keep to themselves** (`ticket:e3465f6f`, `ticket:63b48b04`, from the
    review of these changes): what `go` knew about
    the address it followed — its query, where its effect said it really was, whether one
    was being followed — was held in flags saved and restored across an `await`, which two
    navigations at once (a slow page, another tapped) interleaved. It is now a `Visit`,
    owned by its navigation's number: `query` and `shown(at:)`'s replacing apply only to
    the current one, and one that ends clears only its own; whether an effect gave the
    address (so its command's route does not write over it) is the navigation it did so
    in (`placedAt`). Effects that wait before saying where they are (inspect, a note's
    address) say it only if not overtaken. `follow` counts a step from the address shown
    before to the one shown after (an address an effect replaced with the one already shown
    is none), and following from what has no address (an answer coming in) back to the
    page it was asked from leaves that page no step back to itself. A query is decoded as
    the browser writes it (`+` a space), and `/graph?q=…` is drawn as a table unless
    `view=graph`, as the browser's explorer has it (the app's own explorer, opening on the
    graph, says `view=graph`). The address tests are `NavigationTests`.
  - **What the copy does not have yet** (`ticket:99186e10`, `ticket:b8cec92a`, from the
    same review): the app leant on its offline copy before it was made
    — the copy comes at the end of opening a wiki, and is not made again for an hour.
    A note's page is asked of the copy, then of the server's graph (`fn=q`): a note made
    since, or one tapped before the first copy, is found (`WikiReader.annotationPage`); a
    note found nowhere leaves the address as it was, no step to `/ann:<id>`; its page is
    not drawn again when it is the one shown; and the page's name is percent-encoded in
    the address. The namespaces (`namespaces.json`, which says which refs are a federated
    wiki's) are fetched before the first address is followed when no copy holds them
    (`keepNamespaces`), so a `wp:` page opened first is a federated page.
  - **Only what the route table routes is routing** (the author's instruction): the phone's
    sidebar sent the reader back to the page again. Every command run counted as a
    navigation — which is what moves a phone to the page — and commands with no route
    (inspecting, exploring, asking) wrote the address and a history step. Now whether a
    command is routing is the route table's to say, whatever its rows are (the table is
    extensible; no command is named in the session): one with a row begins a navigation
    and writes its address when it ends, as a `Visit` of its own (so its effect can still
    say where it really is — a note's address is its page's); one with no row leaves the
    address, the history and the navigation as they are, and `shown(at:)` outside a routed
    navigation changes nothing.
    Still not all of it: what moves the phone to the page was watched by the sidebar's
    list, which is not drawn while the page is shown. A navigation made from the page (a
    link followed) went unseen there; when the back button brought the sidebar back,
    SwiftUI saw the navigation's number had changed, ran the change late, and the page
    came straight back. It is watched by the split view itself, which is always drawn.
  - **Describing and exploring an object** (`ticket:7aa74b98`): the framework's
    commands on any object that have nowhere of their own to go. `describe` (every fact
    about it) shows the wiki's UI `describe` — its Facts view of any object,
    `entity-facts` — drawn as any UI is, in a sheet over what is shown (as the browser
    draws describe in a sheet). `explore` with one object, where the wiki's own
    `explore-graph` has a query and its input, opens the explorer on the object's
    neighbourhood as the graph panel explores it: the wiki's core offers it
    (`explore-object`, from `wiki.views/page-panel-data`), or says the graph has nothing
    of it. Neither has a row in the route table, so neither touches routing.
  - **What is not a page** (`ticket:b7bfc8b5`, from the same review):
    a window's title is what is shown for any ref — a heading in it, else what the ref
    is called (Index, Log, a file's or folder's own name, a federated page's title) —
    not the title of the UI showing it ("Document", "Source", "Folder"). A source is
    annotated and highlighted as a page is: from the toolbar's menu and its shortcuts,
    and on the Mac with what is selected (`WikiReader.annotatable`: a page or a
    source); a page's own actions (edit, share, refine) stay a page's. A plain-text
    file — a PDF's extraction, a raw `.txt` — comes to a port as a document too
    (`plain-doc` beside the browser's `plain-pages`, which is unchanged): each page
    under its divider, its text a `pre` marked `"text": true`, which a port draws as
    prose to read, select and annotate (with its notes' marks), not as code.
  - **The window's shell is UIKit's and AppKit's, driven one-way by the session**
    (the author's instruction, `ticket:f7c046bf`, `ticket:f7f4e120`): even after routing and
    `Session.navigation` were narrowed, `NavigationSplitView(preferredCompactColumn:)` still
    reconciled its `$column` binding back to `.detail` whenever `FramedView.body` re-evaluated
    during UIKit's pop animation (for instance as `MarkdownBlock` reported scroll-heading
    geometry into `session.reading`), snapping the phone back onto the page. `FramedView` and
    `MoldableBrowser` now mount `NativeShellHost` (`ShellModel.swift`, `UIKitShell.swift`,
    `UIKitSidebar.swift`, `UIKitSearchResults.swift`, `AppKitShell.swift`,
    `AppKitSidebar.swift`, `AppKitSidebarViews.swift`) laid out according to each platform's
    Human Interface Guidelines (the author's instruction): `FrameManager` translates `<aside>` parts
    into native sidebar chrome (`registerSidebarTitle`, `registerSidebarSearch`,
    `registerSidebar` with SF Symbols and route alternates), leaving zero web fallback panes
    in `ui/shell.edn`. On iOS and iPadOS, `UISplitViewController` (`.doubleColumn`) pairs a
    large-title `.sidebar` `UICollectionView` (`UIListContentConfiguration.sidebarCell()`,
    integrated `UISearchController` + `UIKitSearchResultsController` with
    `UIContentUnavailableConfiguration`) with an inline-titled `UINavigationController` detail
    column, inline regular-width inspector, and compact `UISheetPresentationController` for "On
    this page"; on macOS, `NSSplitViewController` pairs a `.sourceList` `NSOutlineView`
    (`NSTableCellView` rows with automatic selection inversion and a pinned `NSSearchField` on
    `⌥⌘F`), main column and `NSSplitViewItem` inspector under a unified `NSToolbar` with
    `NSTrackingSeparatorToolbarItem`, `isNavigational` history buttons to the left of
    `window.title` + `window.subtitle`, and `window.contentLayoutRect` KVO insets
    (the author's instruction). `ShellNavigationGate` calls `show(.secondary)` on a collapsed split
    view only when `Session.navigation` advances (`ShellTests`, `ShellBarTests`), which the
    operator confirmed fixed `ticket:f7c046bf` on the phone.
  - **Seen on the simulator:** the page with its bars, on an iPhone 17 Pro and an iPhone 16e,
    in light and dark mode and at the largest text size.
  - **Not yet seen:** the sidebar, the More menu, the sheets and the scanner, since this
    Xcode has no Simulator app to tap with.
- **The wiki's own documents** use the wiki's components, which the core does not have, so
  their conformance is checked in the browser: `wiki.ui.local/panes` (`uiLocalPanes`) makes
  each document's pane tree, and `test/ui/run.sh` requires it to equal the server's for
  all 29; and in the wiki's own core (`wiki.native-test`, above).
- **Responsiveness over Iroh** (`ticket:f3544c7d`; the author's instruction,
  the author's instruction, the author's instruction, the author's instruction): a plan in six parts, each a
  ticket — measure; per-request work that grows with the graph; the Iroh transport (a
  connection made once and warmed, gzip, streamed answers, writes never sent twice);
  fetching ahead what the graph says the reader will open next; conditional requests;
  drawing from the device's copy first — decided by the operator: local first
  (the author's instruction; below).
  - **Per-request work cut** (`ticket:8029fd8a`, the author's instruction). Profiled over this
    wiki's graph (107,570 datoms): the core spent about 30% of a page's drawing in
    datascript, much of it in two queries of the "in the graph" panel that matched
    `[?x ?a ?e]` with the attribute unbound — datascript compares such a pattern with every
    datom, and an attribute bound by `ground` or an input does not help, only one written
    in the pattern. The panel's counts and neighbourhood, and `g/relations`, now read the
    indexes attribute by attribute (`:eavt` out, `:avet` in); the explorer is still given
    the same query. About 24% went to `type-lattice`, made twice for every object
    presented: it is now made once for each graph (`co.fwoar.moldable.graph`, kept for the
    last four by identity). About 29% went to parsing the page's Markdown again on every
    drawing: `wiki.markdown.wiki/parse` keeps the trees of the last 64 texts. The server
    also read and parsed every composite component on every request: `store/library` now
    reads them again only when a file, the application's components or the code
    components change. Drawings of 146 pages, pane trees and HTML, are byte for byte what
    they were. Measured (`iroh`, repeated draws): the server 11.5 → 3.1 ms; the core in
    node 131 → 13 ms, and without a JIT (as a stand-in for JavaScriptCore on iOS)
    293 → 51 ms; `moldable-native`, the longest page, 1,480 → 373 ms without a JIT.
  - **Fetching ahead by the graph's structure** (`ticket:c735b6e6`, the author's instruction).
    After a tree is drawn the session asks the server for the trees the reader is likely
    to open next, so the one tapped is at hand when it is tapped.
    - **The framework offers the hook and nothing else** (MoldableCore's `Ahead`, the
      session's `ahead`): `candidates` is the application's — what a tree reaches, in
      its order, each a UI and the state it would be shown in. With none set, nothing is
      fetched ahead. `anticipate` fetches one now, ahead of the rest.
    - **The order is the wiki's core's** (`wiki.ahead/reaches`, offered to the port as
      `reaches`; WikiKit's `Ahead.swift`): the links in what is drawn, in reading order;
      what else the page links to (`:node/links-to`); the pages that link to it; its
      neighbours by a relation (any reference attribute named `rel/…`, out and then in);
      the other pages of its category. Never the page itself, a place in a journal
      (`facts#id`) or something the graph does not say exists. With no copy of the graph
      only what is drawn is known. A link the pointer rests on or a finger holds (its
      preview card) is fetched at once.
    - **Within limits**: two at a time, six at most for one page (of the twelve the core
      ranks), and no more once 400 KB of trees have come for it — a quarter of that
      where the last request went through a relay or the system says the network is
      expensive (cellular, a hotspot), nothing in Low Data Mode (`NWPath.isConstrained`).
      The bytes counted are the trees' JSON as sent before compression.
    - **A navigation drops** what is still on its way and what was fetched and not
      taken. What came with a tree fetched ahead is kept as for any tree (the pages'
      texts: so a page's neighbours can be read offline before they are opened).
    - **A tree at hand is shown at once, and the server is still asked for it**: its
      answer takes the tree's place only where the drawing differs (the reader's place
      on the page kept). So nothing stale stays on screen longer than a request takes;
      the gain is that the page is there on the tap. This is the server's own drawing
      from moments before; where the device draws from its copy, what is fetched ahead
      is the pages' texts instead, and the device draws the page itself (below, "Local
      first").
    - **Measured**: `session.ahead.stats` counts navigations, those whose tree was at
      hand (the hit rate), and the trees and bytes fetched; each navigation and each
      fetch is logged (subsystem `co.fwoar.moldable`, category `ahead`: `log stream
      --predicate 'subsystem == "co.fwoar.moldable" && category == "ahead"'`). Not yet
      measured on a device over Iroh: no hit rate is known.
  - **Local first** (`ticket:4c33258d`; the operator: "native apps should be local-first
    with optimistic background fetch from the neighborhood of accessed entities",
    the author's instruction; and "we shouldn't ever stall on server connectivity and we should
    avoid rechecking connectivity too much", the author's instruction).
    - **A tap is drawn from the copy at once** (MoldableCore's `Session+Drawing`,
      `Session.drawsFirst`, on by default): the tree is asked of the server and of the
      core over the copy at the same moment, and whichever is ready first is shown. The
      core's, where the copy holds all the drawing needs — the application says what
      that is (`Session.copyHolds`; the wiki's core answers `copy-holds`,
      `wiki.ahead/copy-holds?`: not a UI only the server draws — a search, the Ask runs,
      the share links, a folder's listing, what is like what, the ingest queue — and the
      page's text at hand). The server's, where it comes first (the graph's core not yet
      loaded, a long page). What `show` and `redraw` wait for is a tree shown, nothing
      more: the address followed is written then, and the next tap is not held.
    - **The server's tree reconciles** (`Session.reconciling`, behind what is shown): it
      is compared with what is shown (`PaneTree.sameDrawing`: the trees compared as
      values — title, state, table, problems, regions and the root — but for what came
      with them and the panes' uids and tokens, which only a server that keeps output
      records gives). The same drawing is not shown again — nothing flickers, the
      reader's place is kept — and the server's tree is kept beside it (`served`), so a
      redraw still names the panes held. Where it differs and the copy held all the
      drawing needed, the copy is older than the server: it is asked for again behind
      what is shown, by its version (`copyDiffered`, `sync(quietly:)`; once in ten
      minutes at most). Catching the copy up by difference, not by the snapshot's
      version, is `ticket:6a22da5d`'s.
    - **Another drawing is offered, never drawn over what is shown** (the operator: "if
      the current page update async, it shouldn't reload automatically but should prompt
      the user to reload (discreet "reload" note somewhere)", the author's instruction;
      `ticket:8813a3c2`). Where the server's tree is another drawing of what is shown, what
      is drawn stays — and with it what is being typed or has been selected — and
      `Session.changed` holds the server's tree and says so: a quiet bar under the page,
      in the flow and over nothing (MoldableSwiftUI's `ChangedBar`, above the notice bar:
      "This page has changed." in the footnote's secondary style, an `arrow.clockwise`,
      and a borderless, finger-sized **Reload**), on the Mac and on iOS alike. Which of
      keeping, drawing and noting is the core's to say, not Swift's (`Core.underneath`,
      `co.fwoar.moldable-native.loop/underneath` over `co.fwoar.moldable.interact/underneath`,
      the browser's decision too): the same drawing is kept; a drawing shown before
      anything whole of it was — nothing shown yet, or what the copy drew without what it
      needed (below) — is drawn, which is no reload; anything else is noted. The note's
      words and command are the framework's (`interact/changed-note`). Its button runs the
      global table's `reload` through the one command loop, and the session does its
      effect (`Session.reload`): the tree that came is shown at once, nothing asked again;
      with none waiting, the server is asked — alone, not the copy first, which is what it
      is to be told from. Any drawing asked for later, and going to another screen, drops
      what came. The trees fetched ahead are untouched: they fill the cache silently, and
      only what is shown is ever noted.
    - **What the session wrote itself is drawn again whole** (the operator: "A full
      reload is appropriate after an edit via the form, but not an edit from another
      session or direct file modification", the author's instruction). A command of the
      session's own that writes — the `change` command, the schema's and facts' commands,
      an import, and WikiKit's writes (a page saved, a note or passage filed, a ticket's
      move, a list's command: `WikiReader.file`) — ends in `Session.wroteShown`: the write
      is held by the document's name and state (`Session.written`, as the core says:
      `Core.wrote`), the application told (`onWrite`: WikiKit's `RebuildWatch` follows the
      rebuild the write began), and what is shown drawn again by the server alone — not the
      copy first, which is older than the write and would only be noted. When the rebuild
      ends, `Session.rebuildEnded` asks the core whether what is shown is the session's own
      doing and lets every held write go (`Core.rebuilt`), and `askUnderneath(own:)` tells
      `underneath` so: the session's own is drawn, another's noted. Swift decides none of
      it. A change from elsewhere that comes in that same rebuild is drawn with it.
    - **A rebuild of the server's graph is followed to its end** (WikiKit's
      `RebuildWatch`, as the browser's `watch-rebuild!`, [[viewer]], "A rebuild under
      way"): a tree that came saying `"rebuilding"`, or a write of the session's own
      (`Session.onWrite`), starts the one watch on `POST /api/rebuild-events`
      (`Transport.stream`, over HTTP or Iroh); at its end the session is told
      (`Session.rebuildEnded`), and where one was under way it asks for what is shown
      again (`Session.askUnderneath`: the server's tree, compared and noted as above, never
      drawn by itself unless the session's own write began the rebuild).
    - **What the copy cannot draw whole waits on the server a while at most**
      (`Session.patience`, 800 ms): then the copy's drawing is shown anyway (a page
      without its text, as offline), and the server's still reconciles — and is drawn when
      it comes, since what was shown was waiting on it. With no copy at
      all there is nothing else to show, and the screen being left stays, veiled, until
      the server answers or fails. The server failing, what is shown stays, said to be
      offline (`Offline: reading the copy …`, with Retry), its translators answered from
      the copy.
    - **What is fetched ahead is what the device needs to draw** (MoldableCore's
      `Ahead.prefetch`, the application's): where the session draws from a copy, the
      ranked neighbourhood of the page shown (`wiki.ahead/reaches`, as before, twelve at
      most: `Ahead.readyLimit`) is not asked for as the server's trees but as the pages'
      texts, all in one request — `POST /api/texts` (`wiki.server/texts-asked`: each ref
      read under the request's authority, `may-read?` and then `page-text`, through
      `wiki.namespaces/readable-file`; the versions the device holds named, so an
      unchanged text is not sent again; no more once the budget is spent; what may not be
      read and what has no text alike `missing`, so a reader is not told which; its
      operation `read`, in `wiki.server/operation`). The budget is the one trees had
      (400 KB, a quarter relayed or on an expensive network, nothing in Low Data Mode),
      what is fetched is kept in the copy, and a navigation drops the counting as before.
      A page so readied and then tapped is a hit. The graph's own changes come with the
      copy as above ("since a generation", as the ticket first had it, is the copy's
      version against the server's: `ticket:6a22da5d` makes it a difference).
    - **The server is never asked whether it answers** (MoldableCore's `Reachability`,
      `BackoffExchange`, in front of both carriers in WikiKit and in the generic app): it
      is learnt from the requests made anyway. A request the carrier got no answer to
      marks the server out of reach for a second, doubled at each failure in a row up to a
      minute; meanwhile a read (a GET, or a read by POST: the framework's `/api/ui-panes`,
      `/api/ui-records`, `/api/ui-view`, `/api/ui-applicable`, and the wiki's
      `/api/texts`) is refused at once and the copy draws — so nothing waits out the 25 s
      a connection over Iroh may take to make, or URLSession's minute, that a request a
      moment ago found would not be met. Any answer, whatever its status, clears it; so
      does a change of the device's network (`NWPathMonitor`). A write is always sent: it
      is the person's act, and is told why it failed. `warm()` (launch, foreground) is
      skipped while the server is taken to be out of reach.
    - **Where it stalled before, and what was done** (the author's instruction): a tap, an
      address followed, Back and Forward waited on the server's tree (up to 25 s over
      Iroh before the copy was drawn, a minute over HTTPS) — now drawn from the copy at
      once; a launch with no frame kept waited on the server's frame — now the copy's
      after `patience`; a link's preview card and a sheet's view (`Session.panes`) asked
      the server first — now the copy's where it holds the drawing whole (the server asked
      behind it, what it came with kept), else the server's for `patience` at most; an
      inspector's tab chosen (`Session.view`) waited on the server's data for the view —
      now the copy's after `patience`; and every request during an outage waited out the
      carrier's time limit — now refused at once while the server was out of reach a
      moment ago. Left as they were: a search and Ask, which only the server can answer;
      the session's operations asked again in the foreground (`renewOperations`), behind
      what is shown.
    - **Measured** (on the Mac, a release build; not yet on an iPhone or over Iroh —
      `ticket:26bb1694`'s): a tap's first drawing from a real copy of this knowledge
      base (`CoreCostsTests.testATapsFirstDrawingFromTheCopy`, `MOLDABLE_COPY`; the
      server never answering, so the time is the device's alone), ten pages whose texts
      the copy kept: median 604 ms from the tap to the page shown, the shortest 317 ms,
      the longest 2.4 s (the first page, behind the frame); the core's drawing alone
      161–384 ms. Before, the same tap waited on the server's tree: over Iroh its answer
      on record was some hundreds of milliseconds on Wi-Fi, more on cellular, and a
      server out of reach held it up to 25 s (now refused at once). The graph's core is
      begun and the copy loaded once a session (1.3–2.6 s here, 85–93 MB), which the
      first drawing from the copy waits for and the server's tree does not. The
      fetch-ahead hit rate is simulated, over this knowledge base's link graph and
      `wiki.ahead/reaches` (a reader following one of a page's wiki links, each alike; a
      hit when its text was sent within the budget): twelve ranked and 400 KB, 79% of
      7,389 links from 836 pages, 130 KB fetched a page on average; a quarter of the
      budget (relayed), 70%; six ranked, 54%; twenty-four, 92%.
    - **Tests**: MoldableKit `LocalFirstTests` (a tap drawn at once from the copy while
      the server never answers; the server's same tree drawing nothing again and another
      taking its place, the copy asked for again once; what the copy cannot draw whole
      waiting `patience` at most; the server failing; what is fetched ahead being what the
      device needs), `ReachabilityTests`; WikiKit `LocalFirstTests` (a page and the frame
      drawn from the copy as the server draws them while the server never answers; a
      page whose text the copy lacks; the texts fetched ahead in one request and the page
      tapped then drawn whole from them, the server's tree the same); the server's
      `texts-are-given-in-bulk-under-the-readers-authority`, `wiki.ahead-test`'s
      `what-the-copy-holds-is-drawn-first`.
  - **Measuring** (`ticket:3dfe4b8e`, the author's instruction, the author's instruction). Four
    instruments:
    - `clojure -M:test -m wiki.native-bench [--doubled] [--repeat N] [PAGE ...]` draws
      the same documents (pages, the index, the frame) on the server and in the wiki's
      core in node (`test/native/bench.mjs`, the bundle evaluated as `core.mjs` evaluates
      it), with a JIT and without one (`--jitless`, standing in for JavaScriptCore in an
      iOS app, which has none), and prints each one's first drawing and the mean of the
      rest. `--doubled` does it again over the graph with every entity of the content
      copied (unique values marked, references made to the copies), so work that grows
      with the graph shows. First run: pages no longer grow with the graph; the frame
      does (its sidebar lists every page: 187 → 356 ms without a JIT, `ticket:3161a967`);
      and the index — `index.md` drawn as Markdown — takes 540 ms without a JIT, 1.3 s the
      first time (`ticket:0aeb1665`).
      **After those two tickets** (2026-12-06, without a JIT, first drawing / the rest):
      the index 1,026 / 313 → 390 / 55 ms, this page 930 / 243 → 444 / 133 ms, the frame
      184 → 100 ms (doubled: 361 → 195 ms). Profiled with the inspector over a build
      with readable names (`shadow-cljs release native --pseudo-names`), what was found
      and changed — none of it changing what is read or drawn (every page, source and
      raw file parses to the same tree as before):
      - *The inline scanner tried an address written bare at every letter* (a grammar
        match at each character of each word). A construct now says what it may follow
        (`co.fwoar.markdown/after`: `{:only chars}` or `{:not chars}`), and the engine
        does not try it elsewhere; the scanner reads character codes and takes running
        text as one piece of the line, not a character at a time.
      - *A grammar rule was run wherever it was asked about.* `co.fwoar.peg` now knows
        what each rule can begin with and passes over a place that cannot begin it
        (most lines are not headings, fences or quotes); a repetition of single
        characters is a plain loop; a rule that keeps nothing allocates nothing.
      - *A list item's line was read as an item three times running*; the last answer
        is kept for the parse.
      - *Every wikilink was resolved two or three times in the tree for a port* (its
        HTML drawn only to see whether the page was missing, its type looked up
        twice). It is resolved once; and the tree made of a parse over a graph is kept
        (`wiki.ui`'s `docs`, for the graph last drawn from), as the parse is kept by
        its text — which is what makes a drawing after the first cheap.
      - *The frame's catalog described every page with a pull of fourteen attributes
        and found its computed types, which a catalog does not show.* A page is now
        described by its ref, title and namespace alone
        (`wiki.graph.core/describe`), and a result laid out by a component
        (`co.fwoar.moldable.views/records`) no longer finds computed types.
      What was left: the frame still grows with the number of pages (about 170 µs a
      page without a JIT).
      **The frame's tree is kept with the offline copy** (`ticket:07a5daee`,
      2026-12-07): as a frame is drawn — by the server, or by the core over the copy —
      its pane tree is written beside the copy (`OfflineCache.saveFrame`, with the
      version of the graph the copy held), and a launch begins from the one kept
      (`Session.loadFrame`): it is shown at once, the first page is asked for
      meanwhile, and the server's tree takes its place when it comes (nothing is drawn
      again where it is the same tree). So a launch waits neither on the server's
      answer for the frame nor on the core's drawing of it (about 100 ms without a
      JIT here). With the server out of reach the kept tree stands while the copy's
      graph is the one it was drawn over; over a newer copy the core draws it again,
      and keeps that. A tree the server drew is marked with the copy's version, not
      the server's graph's, so a frame kept from the server may list a page a
      somewhat older copy does not hold. Tested in the session (kept, shown before
      the server is asked, standing without it); not timed on a device.
      **A long page's drawings after the first** (`ticket:d61ebeeb`, 2026-12-07, without
      a JIT, the mean of the drawings after the first): this page 138 → 42 ms, the index
      54 → 33 ms (with a JIT 25 → 9 and 9 → 5 ms; the first drawing is as it was).
      Profiled the same way; none of it changes what is drawn:
      - *The graph panel sorted a page's neighbours by title with a comparator that
        found each title, and read it for its order, at every comparison.* Each title
        is now found and read once (`wiki.views`' `by-title`, `natural-key`); an
        entity in a group and in the neighbourhood is presented once, from the
        context that already described it for its title
        (`co.fwoar.moldable.views/presentation-in`); and what the same graph says of
        the same page is kept (`page-panel-data`, as `docs` is: one graph's only).
      - *The kept tree was walked four times at every drawing* for its headings, its
        marks, their texts and its own text. What is read off a tree is kept with it
        (`wiki.ui`'s `read-tree`, by the tree itself).
      - *The whole pane tree was made into objects again for its JSON*, though most of
        a new tree is the same values as the last (the page's own tree, the panel).
        The core keeps the object made of a large part, weakly, by the part
        (`co.fwoar.moldable-native.api`'s `object-of`).
      What is left of a drawing after the first is the panes themselves, their
      queries asked again; of a first drawing, the parse.
      **The parse** (`ticket:b28fdd08`, 2026-12-07, without a JIT, the first drawing):
      this page 439 → 358 ms, the index 383 → 321 ms; every Markdown page, source and
      raw file parses to the same tree as before.
      - *A grammar's rule was found by name, in two maps, at every match*, and a match
        made a log for captures whether or not the rule keeps any. A grammar
        (`co.fwoar.peg`'s `Grammar`) now holds its rules in a table of the host's (by
        the keyword's text in JavaScript), and a rule that keeps nothing — known when
        the grammar is made — shares one empty log.
      - *An e-mail address written bare was tried at the start of every word.* A
        construct now says what texts it cannot be without
        (`co.fwoar.markdown/needs`), asked once of each text. What an address needs
        is not written by hand: the grammar works out, for every rule, the texts any
        match of it must hold (`co.fwoar.peg/needs`, as it works out what a rule can
        begin with — a sequence needs what each part does, a choice only what all its
        alternatives do, what may be absent nothing), and the construct declares
        that — an "@" and a "." — so the hint cannot come apart from the rule
        (`ticket:bf3518bc`, the author's instruction). It is a test of the whole text: one
        "@" in a paragraph has the address tried at every word of it again.
      - *Every line of a paragraph was put in lower case and tried as each kind of
        HTML block*; a line with no "<" is not looked at.
      What is left of the parse (about 180 ms of this page's first drawing) is spread
      over the block and inline engines themselves, with no one cost standing out.
    - `clojure -M:test -m wiki.markdown-bench [--repeat N] [--out FILE.json] [FILE ...]`
      (job 12, the author's instruction) times Markdown alone, in the same core: a document's
      parse and its turn into data apart, without a JIT, with one and on the JVM, over
      the graph as built — what it measured is under "Where the core's time goes", above,
      and how to run it is in [[command-reference]] ("Building").
    - **The server says what drawing took**: a pane tree or page from `/api/ui/<name>`
      carries `Server-Timing: draw;dur=…, encode;dur=…` (milliseconds).
    - **The apps time every request**: MoldableCore's `RequestLog` keeps the last 200
      `RequestTiming`s and logs each (subsystem `co.fwoar.moldable`, category
      `requests`): method, path, status, bytes, the whole wait, the server's account
      (its `Server-Timing`) and, over Iroh, the time spent making the connection when a
      request made it, whether the connection is direct or relayed (the selected path
      of `Connection.paths()`) and its round-trip time. Each call into the core is a
      signpost interval named by the call (category `core`; Instruments' os_signpost
      track), and so is evaluating its script. Read them with
      `log stream --predicate 'subsystem == "co.fwoar.moldable"' --info`.
    - **The first measurements on an iPhone** (2026-12-05): every connection direct,
      over Wi-Fi and over cellular alike. On Wi-Fi a request costs 20–50 ms beyond
      the server's drawing, and launch ~460 ms before the frame (232 ms making the
      connection). On cellular the wait is the bytes: about 60–90 ms a request plus
      3–5 Mbit/s, so launch took ~2.3 s — connecting 448 ms, the frame (81 KB) 517 ms,
      the listing (74 KB) 233 ms, the index (430 KB: its pane tree 289 KB, the text of
      `index.md` 131 KB) 1,078 ms. Gzipped they are 21, 17 and 122 KB.
    - **What the first measurements lacked, added**: the bridge puts the server's whole
      handling time first in `Server-Timing` (`handle`, beside a handler's `draw` and
      `encode`), so a request's wait splits into the server's overhead, its drawing and
      the network; a request's line names the UI state it asked for; over Iroh the RTT
      and congestion window are the selected path's (`PathSnapshot`: the connection's
      `rtt()` said 0 on any network); and each tree drawn is logged (category `drawing`):
      how long asking for it took (the request and decoding the answer), until it was
      shown, and since the tap or address that began it.
    Still to do: a relayed path (a network that refuses direct UDP), and a view in the
    apps that shows the recent requests.
  - **The Iroh carrier** (`ticket:203f4656`, the author's instruction):
    - **Compressed answers.** `IrohExchange` asks for gzip (not for a stream of events)
      and the bridge (`co.fwoar.moldable-native.iroh/compressed`) gzips an answer of a
      kilobyte or more that is not already encoded; MoldableCore's HTTP/1 codec reads it
      (`Gzip`: Foundation inflates the DEFLATE, the gzip wrapper is read by hand). The
      launch's frame, listing and index go from 81, 74 and 430 KB to 21, 17 and 122 KB.
    - **One connection made at a time.** Requests asked while a connection is being
      made wait on that one (`making`), rather than each binding an endpoint of its own.
    - **Made before it is needed.** `Transport.warm()` (to `HTTPExchange.warm()`, nothing
      for URLSession) makes the connection: WikiKit asks as a reader over Iroh is made —
      while the offline copy is opened — and as the app comes back to the foreground.
    - **Asked again only when it only reads.** A request whose answer did not come back
      is sent a second time only if it is a GET or HEAD: a note filed is never filed
      twice. And making the connection running out of time (25 s) is not tried a second
      time, which had doubled the wait before the offline copy was drawn.
    - **A failure lets go only of the connection it failed on** (`ticket:3e0a8f2d`,
      the author's instruction). Each making of the endpoint and connection is an `epoch`; a
      request remembers the one it used. Several requests failing on one dead connection
      had each let go of it again, closing the connection another had just made, until
      all said the server was out of reach. Now only a failure on the current one lets go;
      one that failed before anything was sent, waiting on a connection another request
      let go of, asks again without counting (a write too: nothing of it was sent). An
      endpoint bound after it was let go of is closed, not kept beside a newer one with
      the same key. An answer that came back but cannot be read is no longer taken for a
      dead connection.
    - Kept: a failure still lets the endpoint go as well as the connection, as it was
      written for iOS closing a suspended app's sockets; reusing the endpoint waits on
      what a device shows. Moved out, and since done: Ask's answer streamed over Iroh
      (`ticket:62533cf1`).
    - **Launch asks for the listing beside the first page**, not before it.
  - **Answers asked for again by their version** (`ticket:ed8c1113`, the author's instruction):
    - The bridge gives every successful GET an ETag (a hash of its body, unless the
      handler gave one) and answers 304 with nothing more when the request holds it
      (`co.fwoar.moldable-native.iroh/validated`). The handler still runs: what it would
      answer is how the version is known, so this saves bytes, not the server's work.
    - MoldableCore's `RevalidatingExchange` keeps each GET answered with an ETag on disk
      (keyed by address and authorization, the last 400, each ETag and body written together
      in one atomic `.entry` file so concurrent answers never cross-pair; `ticket:8be80801`),
      asks with If-None-Match, and answers a 304 from what it kept. WikiKit puts it in front
      of both carriers, in the
      offline copy's `http/` folder; over HTTPS the server sends no ETag yet, so it keeps
      nothing there. Exchanges now hand over headers (`HTTPAnswer`, `respond`).
    - `GET /api/ui?sources=1` adds every UI's EDN source to the listing; the offline
      copy takes them in one request (`Transport.sources()`), not one per UI.
    - **A page's text is sent only when new.** A tree asked for with texts=1 names the
      version of the page's text the device holds (`texts-held=REF:VERSION`, the first
      16 hex digits of its SHA-256: `wiki.server/text-version`, WikiKit's
      `textVersion`, keeping refs with commas or colons intact; `ticket:095815f5`), and the
      server leaves that text out — a page re-drawn because a
      backlink or a note changed is not sent its text again. A page's text is often as
      large as its tree (108 KB for this page).
    - **HTTP/1.1 and Gzip decoding over Iroh** (`ticket:095815f5`): `HTTP1.decode` refuses
      invalid or truncated `Content-Length` bodies (so `RevalidatingExchange` never caches a
      cut-off 200), `Gzip.decompress` verifies the IEEE 802.3 CRC-32 alongside `ISIZE`, and
      `IrohExchange` treats oversized (`readToEnd` `"too long"`) and malformed responses as
      `HTTP1.Malformed` / `Gzip.Malformed` outside its carrier `Failed` retry/reset path.
    - **The snapshot is asked for by its version and kept once.** The copy keeps the
      snapshot's ETag beside it (`OfflineCache.snapshotVersion`); `sync` asks with it
      (`Transport.snapshot(holding:)`), and an unchanged snapshot (4.6 MB) is not sent
      again — the copy is only marked current. It is asked with `Cache-Control:
      no-store`, which `RevalidatingExchange` leaves alone, as it does any request that
      names its own version.
    - **The copy is brought up to date by difference** (`ticket:6a22da5d`,
      the author's instruction, the author's instruction, the author's instruction, the author's instruction;
      [[graph-store]], "A copy brought up to date by difference"). `Session.sync` asks
      `GET /api/sync` with the copy's mark (`Core.syncAsk`: the root of the tree of its
      facts by name, its schema's hash, its commit); *same* sends nothing, *whole* the
      snapshot, kept with the mark its `Graph-Mark` header gives. A *difference* or a
      *walk* is taken by a core loaded with the copy beside the one in use
      (`Core.syncTake`, given the copy's version: a difference from another copy is not
      laid over it), which says what to ask next (`POST /api/sync-nodes`) until it is done;
      the copy it holds then is kept (`Core.syncSnapshot`) and the core takes the place of
      the one in use, as a renewed copy does, so what is shown is not drawn again by itself.
      Whatever does not check (a node whose hash is not its parent's word for it, a tree the
      server no longer keeps) is fetched whole; a server that has no such route (404) is
      copied by its version as before. One sync at a time (`Session.catchingUp`). What the
      session does is carried in Swift; what an answer comes to is the core's
      (`co.fwoar.moldable.sync`, the same code the server answers with). The core makes its
      own tree only for a walk: over this knowledge base's graph that takes 1.3 s in node
      with its JIT and 19 s without one, as JavaScriptCore runs in an app on iOS.
      Tested in Swift (`SyncTests`) over answers the server's half made
      (`Fixtures/sync.json`, written by `co.fwoar.moldable-native.fixtures`).
- **Raw PDFs via Quartz (`PDFKit`)** (`ticket:0d74ef4f`; the author's instruction): `:raw-frame`
  is now a `:prepare` component, no longer an island: the browser's frame is drawn as before,
  and a port is given the path back (`crumbs`, `leaf`, `title`), the file's address on the
  server (`path`, `/raw/<encoded>`), its `ref` and its `kind` (`pdf`, `html`, `file`).
  `Transport.bytes(path, query)` fetches a file as it is — `HTTPTransport` the same over HTTPS
  and over Iroh, the token presented as for any request (and, over Iroh, only with `read`
  granted) — and `OfflineCache.keep(_:_:data:)` keeps it, so a file read once opens again
  without the server. WikiKit's `RawFramePane` (`RawFrame.swift`) draws a PDF with PDFKit
  (`PDFView` over `PDFDocument(data:)`, on the Mac and on iOS): thumbnails along the bottom
  (`PDFThumbnailView`), a *Contents* menu from the outline, a find field stepping through
  matches (and, on iOS, the system find interaction), and `#page=N` in the address opening at
  that page, as a browser's PDF viewer reads it. A saved web page is drawn in a web view with
  scripts off, as the browser's sandboxed frame; any other file is named with its size.
  Not done: annotating a passage of a PDF — the server anchors notes only in text pages, in the
  browser as natively.
- **Correct-by-construction deduplication** (`ticket:ea0d6afe`; the author's instruction):
  - **One connection pool and server setup model** (`ticket:7e5d9212`, `ConnectionPool.swift`,
    `ConnectionPoolTests`): `WikiConnectionPool` caches only `(HTTPTransport, OfflineCache)`
    with single-flight connection creation and warms Iroh once per server, minting a dedicated
    `WikiReader` and `Session` per `WikiWindowSlot` on both iOS/iPadOS and macOS — so blank
    iPad windows never share a `Session` and multiple Mac windows never spin up duplicate Iroh
    endpoints. `ServerSetupModel` unifies HTTP token saving and Iroh pairing across iOS
    `ServerForm` and macOS `WikiSettings`, invalidating the pool, advancing `serverRevision`
    even when re-pairing the current server, and formatting failures with `plainly(error)`.
    Per-window leases evict and close (`HTTPExchange.close()`) any server's connection as soon
    as no window uses it, per-slot connect epochs discard slow Keychain builds superseded by a
    token save or switch, and a nil `reader` (e.g. Keychain locked before first unlock) retries
    on foregrounding or *Try Again* without needing a revision bump (`ticket:f08f772e`).
  - **One `DisplayedScreen` sum type on `Session`** (`ticket:41bd0524`, `Session+Displayed.swift`,
    `OfflineTests`, `GraphTests`): replaced `Session`'s parallel mutable per-screen fields
    (`name`, `state`, `tree`, `offline`, `tested`, `fragment`, `reading`, `headingTops`) and
    the leaky static `[ObjectIdentifier: …]` side-tables on `AskRun` and `Explorer` with a
    single `DisplayedScreen` sum type (`.empty`, `.document`, `.custom(model:)`). Every screen
    transition atomically replaces per-screen state — so `present(_:model:)` never leaves stale
    `offline` or `tested` flags from a preceding UI, and custom `AskRun` / `Explorer` models
    deallocate as soon as another screen replaces them or the window closes.
  - **One iOS prose view with attributed source-text projection** (`ticket:22298f38`,
    `Figure.swift`, `SelectableProse.swift`, `Markdown.swift`, `MarkdownTests`, `WritingTests`):
    marked synthetic decoration runs (`" ✎"` → `""`) and inline `MathFigure` attachments
    (`U+FFFC` → TeX `<annotation>`) with `SourceTextAttribute` so `ProseSource.passage` projects
    clean source text by construction without stripping rendered strings, scaled `MathFigure`
    with `MarkdownContext.typeSize`, and unified all iOS paragraphs onto `SelectableProse` with
    iPad `UIPointerInteraction` link hover popovers, Moldable presentation command menus, and
    native external-link menus.
  - **One portable `describe-ref` and behaviour-driven annotatability** (`ticket:5b983ddd`,
    `wiki.views`, `wiki.native`, `wiki.ui`, `shell.cljs`, `PaneTree.swift`, `Wiki.swift`,
    `Offline.swift`): baked the default `namespaces.json` registry into `wiki.views` and exposed
    `describe-ref` and `annotation-page-args` from `wiki-core.js`, so both the browser shell
    (`shown-as`, `show-page`, `show-annotation`) and `WikiKit` (`WikiReader.describeRef`,
    `kicker`, `title(of:)`, `open`, `show-annotation`, `annotationPage`) resolve canonical refs,
    UI dispatch, federated `_` hrefs, kickers, underscore-preserving `wiki`/`raw` titles, and the
    `:ann/on` Datalog query from one place. Added `:pane` to `:annotate-selection` and
    `PaneTree.behaviour(_:)` so `WikiReader.annotatable` and `SelectionAction.isEnabled` follow
    whatever UI document declares `[:annotate-selection]` instead of hardcoding `["page", "source"]`.
  - **Clojure-driven toolbar actions, shortcuts, and typed effects** (`ticket:4567713c`,
    `moldable/ui.cljc`, `store.clj`, `wiki/ui.cljc`, `Commands.swift`, `Wiki.swift`,
    `Explorer.swift`): added `:toolbar`, `:symbol`, `:sheet`, and `:order` metadata to Clojure
    command definitions so `TableCommand` drives both `MoldableCommands` (menu bar, with
    automatic `…` ellipses on 0-arg `:sheet true` commands like `Edit Page…`, `Share Page…`,
    `Refine Page…`) and `WikiBrowser` toolbar / `More` page actions and `SelectionAction` symbols
    without Swift button duplication or shortcut collisions (`⇧⌘L` on `highlight`, `⇧⌘H` on
    `show-home`, `⌘E` on `edit-current`). Replaced overloaded `"explore"` with namespaced
    1-arg `:moldable/explore` and 2-arg `:wiki/explore-query`, and added effect-arity, `:toolbar`
    `:symbol`, and shortcut-uniqueness validation to `bin/wiki ui --check`.
    A command both in a menu and on the toolbar has its key bound once, by the menu bar: the
    toolbar takes `TableCommand.toolbarShortcut`, none for a command with a `:menu`, so ⌘E and
    ⌘K are not listed twice on an iPad nor taken by the Mac's toolbar before its menu
    (`ticket:ac85f046`, the author's instruction).
  - **One `:prepare` model per component, native `:reply` and `:facts`, and `:kind :island` enforcement**
    (`ticket:17691f8c`, `moldable/ui.cljc`, `store.clj`, `wiki/ui.cljc`, `FrameManager.swift`,
    `Gadget.swift`, `Editors.swift`, `Listings.swift`): extended `register!` with `{:prepare -> data,
    :html -> string}` so `ui/panes` emits `:prepare` directly and `:render` formats that same map,
    eliminating HTML/pane drift across leaf views and gadget/form controls. Composed `:reply` over
    `m/submit-form` + `m/form-html` (`FormView` / `Gadget.sending` on iOS and macOS, clearing
    `form:*` live entries on redraw), added native `DialogPane` and `FactsPane` (aligning `/facts#<id>`
    and `fact-<id>` anchors), marked intentional HTML-only components (`:import`, `:grid`, `:wikitext`,
    `:ask`, `:ask-actions`, `:raw-frame`, `:upload`) as `:kind :island`, and taught `bin/wiki ui --check`
    (`check-components`) to fail on any non-behaviour component lacking pane data unless marked
    `:kind :island`.
  - **Portable session reducer, tagged bound arguments, and shared snapshot/library loaders**
    (`ticket:b3da2cb1`, `moldable-native/loop.cljc`, `api.cljs`, `moldable/graph.cljc`,
    `moldable/ui.cljc`, `moldable/client.cljs`, `wiki/ui/local.cljs`, `JSON.swift`, `Core.swift`,
    `Session.swift`, `Session+Navigation.swift`, `InputContext.swift`, `Gadget.swift`, `WikiKit`):
    moved pure session transitions (`prepare-sheet`, `give`, `parse-address`, `parse-query`,
    `state-query`, and `history-step` for visit/replace/back/forward) into
    `co.fwoar.moldable-native.loop`; replaced string `'='` command-argument prefixes across the
    command-loop boundary with tagged JSON (`{"value": text}` vs `{"object": ref, "type": type, …}`)
    decoded into Swift's `BoundArg` enum so user values starting with `'='` pass through sheets and
    effects intact without manual `hasPrefix("=")` / `"=" +` string surgery (including text typed
    into search, Ask, or any text gadget, while checking `"object"` before `"value"` in `bound-arg`
    and `gather` so inline value presentations keep their object rather than binding `"true"`;
    `ticket:3d5d6251`); and shared
    `load-snapshot` and `load-library` (`co.fwoar.moldable.snapshot`) between
    `moldable-native.api` and `wiki.ui.local`.
  - **A veil over the screen being left** (`ticket:639d18b1`, the author's instruction). Until
    the next screen's tree arrives the one shown is still the last: it said nothing of the
    tap and could be tapped again as if current. So from the moment another screen is
    asked for until it is drawn, what is shown is dimmed under a spinner and takes no
    taps (`MoldableSwiftUI/LoadingVeil.swift`, `.loadingVeil(session)`, on the framed
    page's column and on `MoldableView`, so in both apps). The session says which wait
    it is: `loading` while any tree is fetched, `arriving` where it is another
    screen's (`show`) and not the one shown drawn again (`redraw` — a tab chosen, a
    field changed), which is veiled only once it has taken 0.4 s, so a quick redraw does
    not flicker. With nothing shown yet the view's own spinner stands, as before. Tested
    in the session (the two waits told apart); the veil itself has not been looked at on
    a device.
  - **The HTML version, over the app's own connection** (`ticket:83fd965b`,
    the author's instruction). Both apps' bars have an **HTML Version** button (the wiki's also in
    the phone's More menu): it raises a sheet with a web view showing the address being
    shown as the server draws it for a browser. The web view is given no network address.
    Its pages have a scheme of their own (`moldable-server://server/…`), and a
    `WKURLSchemeHandler` answers every request under it — the page, its scripts, styles
    and fonts, and what its scripts ask the server, a POST's body included — read to the
    end of the stream the web view hands it over as, never only while the stream says
    bytes are available: a file's body says it has none before its first read, and an
    upload from the iPhone arrived empty until this was so (`ticket:256e29fc`,
    the author's instruction) — through the session's transport (`Transport.answer`, a `ServerRequest` → the `HTTPAnswer`
    whatever its status). So it travels as everything else the app asks does, over Iroh
    where the app is connected so and no browser could reach the server, and under the
    app's token: the transport presents its own and drops any `Authorization`, `Cookie`
    or `Host` the page names, so the page never holds the token. A link out of the
    server's pages opens in the system's browser; nothing of the web view is kept on the
    device (a non-persistent data store). It is the library's
    (`MoldableSwiftUI/HTMLVersion.swift`: `ServerPages`, `.htmlVersion(isPresented:session:)`,
    `BarItem.htmlVersion`), so any application built on it has it; reading the offline copy,
    the button is disabled. Tested with a real web view (a page, the script it names and
    the script's POST all reach the transport) and, where `MOLDABLE_SERVER` names a
    server, against its own pages (`MOLDABLE_HTML_PAGE`: an address other than `/`).
    **An answer reaches the web view as it arrives** (`ticket:e9fbf158`,
    the author's instruction): until then the handler awaited the whole answer, so a stream of
    events came only at its end — the page's one live stream (`/api/follow`) never
    delivered its `open` event and so never subscribed, and Ask's stream showed at its
    end. Now the transport hands over its head and then the body in pieces
    (`Transport.arriving` → `HTTPArriving`; `HTTPExchange.arriving`: over Iroh read from
    the stream as `HTTP1.arriving` decodes the bridge's HTTP/1.1 — a body of its stated
    length, or until the stream ends, a compressed one read whole and inflated; over
    the network `URLSession.bytes(for:)`, handed over at each line's end where no length
    is said; a carrier that keeps answers, `RevalidatingExchange`, hands what it would
    keep over whole), and the handler tells the web view the head when it comes, each
    piece as it does, then the end. A body still arriving is given no `Content-Length`.
    When the web view stops a request (the sheet closed) the task is cancelled and told
    nothing more, and over Iroh the stream is stopped (`recv.stop`) — iroh's reads are
    not cancelled with their task, so before this each sheet closed on a followed view
    left a stream whose sources the server went on asking every second; a whole answer
    given up on stops its stream the same way (`IrohExchange.whole`). Tested with a
    transport that holds the second piece back (the first reaches the handler first) and
    one that sees its body let go of when the request is stopped, and over a stream that
    reads as iroh's does; not yet watched in a real web view on a device. Not done:
    `location.origin` is
    not an `http` one there, so "copy link" and a share's address name the web view's
    scheme; the web view's address is not carried back to the native view when it is
    closed; and it has been run on the Mac against a local server only — not yet on a
    device over Iroh.
  - **The server asked what applies; a tree drawn again without the panes held; describe,
    explore and the graph's edits; a stack that fills** (`ticket:dd0ea268`,
    the author's instruction; `MoldableCore/Session+Drawing.swift`, `Session+Effects.swift`,
    `Transport.swift`, `PaneTree.swift`, `MoldableSwiftUI/Fill.swift`, `Describe.swift`;
    `co.fwoar.moldable.ui/panes`, `store/panes`). Four of the differences from the browser are closed:
    - *Tested translators are answered by the server.* A translator with a `:when` or a
      `:value` query asks the graph, and the browser posts the objects on the page to
      `POST /api/ui-applicable`. The session asked only its core, over the offline copy
      — so with no copy (`hasGraph` false) such translators silently never applied, and
      with one they were answered over a graph that might be older than the server's. Now
      a tree shown online is followed by that request (`Transport.applicable`,
      `HTTPTransport`'s over HTTP, `LocalTransport`'s by its core), without anything
      waiting on it (`Session.answering`); the same UI drawn again keeps the answers it
      had until the new ones come. The core over the copy answers only where the server
      cannot be asked: offline, a transport with no server, or a refusal (the wiki's
      server refuses a token that may not read the whole graph).
    - *A command that does not apply cannot be chosen* (`ticket:47c5e005`,
      the author's instruction; [[moldable-ui]], "When a command is enabled"). A command
      says the operations it needs (`:ops`) and a query over the state (`:when`); the
      table a tree carries says what the session may do (`"ops"`, from the request's
      token) and the tree comes with the `:when`s answered for its state (`"tested"
      {"commands" …}`, `PaneTree.enabledCommands` — the core's own tree, offline,
      likewise; `Session.applying` joins them to the translators' answers). `Session.disabledCommands` is the core's answer
      (`moldableCore.disabled(table, tested)`, `loop/disabled`), asked again when the
      inherited table or the answers change; `Session.enabled(name)` reads it. A
      gadget whose command is disabled is `.disabled` (`GadgetView`, `DismissGadget`),
      so is its entry in the menu bar (`MoldableCommands`), and the wiki's toolbar
      passes it to its items and its selection actions. The core does not run one
      (`run(…, tested)` answers `{"disabled" …}`, said as a notice), and its
      translators do not apply, so the object menu leaves it out. Nothing of this is
      decided in Swift.
      Since `ticket:91b3073d` the session **asks with the state it shows**
      (`Transport.applicable(name:objects:state:)`: `state` in `POST
      /api/ui-applicable`; offline, the core's `applicable(source, objects, state)`),
      so the `:when`s are answered again over the graph as it is now, beside the
      tested translators'. What the server said is kept for that state only
      (`Displayed.Document.holds`); until it has said anything, and in another state,
      the tree's own answer stands. A transport that does not take the state answers
      as before. An HTML island's gadgets come marked disabled by the server
      ([[moldable-ui]], "When a command is enabled"), and
      `libs/moldable-native/README.md` now describes enablement.
    - *A tree drawn again comes without the panes still held* — the pane tree's turn at
      what `POST /api/ui-records` does for the browser's HTML (clim-output-records).
      Asked for with `tokens=1` (`HTTPTransport.keepsPanes`, on by default) each pane the
      server could keep says its `"uid"` and `"token"`, the token made of the node's cache
      key: the same exactly while the server would reuse the pane. When the UI shown is
      drawn again (a slot changed, the graph edited, or the server asked again after a
      tree fetched ahead was shown), the session posts the tokens it holds
      (`POST /api/ui-panes {name, state, known: {uid token}}`, `PaneTree.tokens`) and the
      server answers with `{"uid" "token" "reuse": true}` in place of every pane named —
      wherever it is in the tree: a child, a tile's view, an inspector's — which
      `PaneTree.reusing` puts back from the tree held. Where one left out is not there to
      put back, the whole tree is asked for. A tree asked for without `tokens=1` is what
      it always was (a kept tree's cache is apart from a plain one's), so fixtures and the
      conformance test are unchanged, and the core's own trees say no tokens: offline
      there is no wire to save. Against the framework's own application, Browse with one
      slot changed comes back with two of its nine kept panes left out, and with nothing
      changed as one stub for the root. **A pane that
      read a page's text says its token too** since `ticket:dd9bfa4b`
      (the author's instruction): the server versions each text by its hash ([[moldable-ui]],
      "What a drawing read"), so a wiki page's Markdown, and the root, are kept like the
      rest. Measured on the page of [[moldable-ui]]: 805 kB the first time, and 20 kB (the
      command table and what is beside the tree, with a stub for the root) asked for again.
      A pane that asked for a search, the model list, what is like what, or the past says
      none, nor does any pane above it.
    - *A view is asked for when its tab is chosen* (`ticket:aec13c06`, left from
      `ticket:c9519085`; the author's instruction, the author's instruction). A pane tree carries the
      pane of the one view an inspector shows; each of the others is an entry with
      `"pending" {"object" "view" ["type"]}` and no `"pane"` ([[moldable-ui]]). What to do
      for one is the core's: the port hands it the entry and the UI the inspector is in
      (`DrawnUI`: its name, state, `"basis"` and whether it was drawn from the copy), and
      `moldableCore.viewAsked` answers with the pane, where it is kept; with the request to
      post (`POST /api/ui-view` with `form: "pane"`, the stamp of the library held in
      `have`), whose answer goes to `viewAnswered`, which makes the pane of the view's data
      and keeps it under the basis (`co.fwoar.moldable.kept`, as the browser does); or with
      `{"draw": true}`, and `viewDrawn` makes it over the copy. `Session.view(_:in:)` is the
      port's side: it carries the request (`Transport.view`, under the token of every other
      read) and falls to the copy where the server is out of reach — where the server
      *refuses*, the refusal is said and not gone around. Nothing shown is drawn again, and
      there is no address and no history entry. `PendingView` (`Inspector.swift`) asks as it
      appears, keeps what it drew while the UI around it is drawn again, and says what went
      wrong with a way to try again. What the view's gestures and gadgets run is asked about
      its objects then (`Document.viewsTested`, laid over the tree's own answers in
      `Session.applying`), since the tree's answers could not name them. A request made by
      the wiki's app also brings the texts the view read and what it was told is like what
      (`texts=1`), for the copy: a view never chosen online is drawn offline from the graph,
      without the texts only it reads. A sheet's tree has no name to ask by, so its
      inspectors carry every view. An app older than this, against a server that has it,
      shows nothing under the tabs left pending: the server and the app go together.
    - *A view left pending always ends* (`ticket:8b8ad441`; the author's instruction,
      the author's instruction). Over Iroh the Mac app's inspector of an upload (`ingest:…`,
      reached from a raw file's "Pointed at by") showed the sign of waiting for ever on
      its "Upload" tab: `Session.view` waited on the server with no bound — a request over
      Iroh has none of its own once its connection is made — and where the server missed
      `patience` it took the copy's drawing, which for an upload is "no such view": the
      server lays the ingest queue over its graph, and the copy never holds it. Now the
      server is still waited on `patience` at most where the copy can make the view, and
      the copy's is drawn first where it makes one; where it has none (or is slow to be
      loaded) the server's answer is taken when it comes, whichever of the two is first.
      The server's answer, whenever it comes — after the copy drew first, or after the
      asker went (its tab left, the UI drawn again) — is made into the view and kept, so
      the view asked for again is at hand without asking. All of it is bounded by
      `Session.viewWait` (20 s): then `Session.ViewNotAnswered` is thrown, and
      `PendingView` says so with "Try Again". The server out of reach and the copy without
      the view, the server's error is said, not "no such view". Each step is logged
      (subsystem `co.fwoar.moldable`, category `views`: asked, kept, answered in how long,
      drawn first from the copy, not in the copy, not answered, given up) — `log stream
      --predicate 'category == "views"'` shows it. What is still not done: the copy's view
      drawn first is not replaced on screen by the server's that comes after (the next
      choice of the tab shows it).
    - *A view whose source is followed is kept current while it is shown*
      (`ticket:2144b401`; the author's instruction, the author's instruction). A source that says
      `:follow true` shows work going on in the background (the ingest queue, a task's
      runs, a world's run, an upload's workflow): the browser keeps its figure current over
      `POST /api/follow` ([[moldable-ui]], "A source followed"), and now the Mac and iOS
      apps do too. Every view's pane says what it follows as the HTML's `data-follow` does
      (`"follow"`: the query, its inputs as refs; `co.fwoar.moldable.ui/view-pane`), and
      **what to ask and what each answer makes of the pane are the core's**:
      `Core.followAsked` (`loop/follow-asked` over `co.fwoar.moldable.progress/follow-request`)
      gives the request — or none, for a pane that follows nothing, a view drawn by views
      of its objects, and a page, which never says it follows (a page being read is never
      drawn again by itself, the author's instruction) — and `Core.followAnswered`
      (`loop/follow-answered` over `progress/followed-pane`) makes the pane again from each
      event, as the server would make it over the graph the rows were read from (a table's
      rows and what is chosen of them, a list's items and its "more", a stat's value, a
      workflow's steps), and asks `interact/underneath` with `follows`: drawn, or kept where
      it is the same; a keep-alive or an error the server said is no drawing. Every pane the
      session follows comes on its one stream (ticket:acf33e88, the author's instruction; the
      wire form is [[moldable-ui]]'s, "A client follows every source it shows on one
      stream"): before, a stream for each followed pane could hold the connection's streams
      and a host's few connections. What to ask is the core's too: `Core.followRequests`
      (`loop/follow-requests` over `progress/stream-requests`) says, from what is followed,
      what the server carries and the stream's id, whether to open the stream (with every
      source followed) or to subscribe and let go; `Core.followEvent` says whose an event is
      (its id said, or a source's key); `Core.followRefused` what a refusal means (410: open
      another; 400–404: let the panes of those sources go; else ask again later). Swift does
      the rest only: `FollowedPane` (MoldableSwiftUI, `Follow.swift`) wraps every pane that
      says `"follow"` where the frame manager draws it, and while it is on screen iterates
      `Session.following` (MoldableCore, `Session+Follow.swift`), which adds the pane to the
      session's `FollowStream` under its source's key and sends what the core says; the
      stream is read through the session's transport (`Transport.stream`: Server-Sent Events
      — over Iroh too, each event read as it comes on the request's bidirectional stream, as
      Ask's answers are; no polling), each event is routed by its key to the panes that
      follow it, handed to the core with each, what is new in the pane readied
      (`Session.ready`) and the pane given to the port to draw; SwiftUI draws it by its
      difference, and nothing else of the UI is asked for or drawn again. When the view goes
      (`.task` ended) its source is let go of where nothing else follows it; the stream is
      kept. A stream that ends after a while (the server ends one after an hour) is opened
      again at once; one that fails, or ends at once, after a wait doubling from
      `Session.followRetry` (1 s) to `followRetryMost` (30 s); one the server refuses as it is
      opened (400, 401, 403, 404), or a transport with no server to stream from, lets go of
      the panes it would carry. A tree drawn again gives the pane afresh, and it is followed
      from there. Each step is logged (subsystem `co.fwoar.moldable`, category `follow`:
      opened, drawn again, kept and why, ended, answered and what it meant, refused, let go)
      — `log stream --predicate 'category == "follow"'`. Tested: `a-followed-pane-is-made-again-from-its-rows`
      (Clojure: each event makes the pane the server makes over the graph as it then is);
      `the-panes-a-session-follows-come-on-one-stream` (Clojure: the requests, whose an event
      is, what a refusal means); MoldableKit's `FollowTests` (rows changed and the pane with
      them, the UI not asked for again, another key's event not its; two panes on one
      stream, the second subscribed, an event routed by its key, a stream ended opened again
      with both; a subscription refused lets its pane go and keeps the stream; a stat; a
      stream that fails asked for again; on the screen, drawn taller and its source let go
      of when the window goes; what follows nothing is not followed);
      WikiKit's `FollowTests` (a page is not followed; the ingest queue's two tables are).
    - *The framework's own effects are done.* `describe` draws the UI `describe` for the
      object (the server's, else from the copy) and keeps it as `Session.described`; the
      port shows it in a sheet over what is shown (`.inputContext` attaches it), and the
      address stays. `moldable/explore` follows where the application explores an object
      (`Session.exploreAddress`, by default `/graph?ent=<ref>` as the browser's host
      says) through the route table. `schema-set`, `schema-remove`, `schema-declare`,
      `fact-assert` and `fact-retract` post what the browser posts to `/api/schema` and
      `/api/facts` and draw what is shown again; a refusal is said. The wiki registers
      its own `describe` and `moldable/explore`, as before: an application's effect still
      comes first.
    - *A view's `change` is posted.* The one write a view makes — one attribute of the
      object it presents, from the value it saw to another — is posted as the browser's
      loop posts it: `POST /api/change`, the object named by the `Moldable-Scope` header
      (to which the server narrows the transport's token: no token is in the drawing or
      the body), `{attr old new}` as the core gave them. It goes by
      `Transport.write(_:_:headers:)`, which `HTTPTransport` sends through its exchange,
      so over the network and over Iroh alike; a transport that cannot send headers
      (the copy offline) refuses rather than write without the scope. Done, what is shown
      is drawn again over the graph as it now is; refused (the object no longer holds the
      old value, an attribute no view may change), the server's reason is said — "not
      changed: …" — and nothing is drawn. An `:edit` whose command is `change` (a value
      edited where it stands) is carried the same way (the author's instruction).
    - *`:fill` and `:grow`.* A `:stack` with `:fill` is as tall as its container (the
      window's scroll; never less than 20 em, as on the web), its rows sharing the height
      by their `:grow` and what is not a row keeping its own (`FillColumn`, a `Layout`);
      each cell of a row scrolls in its own box. Where the box is too narrow for a row's
      children side by side (a phone) nothing is filled and the page scrolls, as the
      web's rows wrap. It differs from the web in one thing: it is the cell that scrolls,
      its panel's heading with it, not the panel's body under a heading that stays.

    Tested: the framework's `a-pane-tree-leaves-out-the-panes-its-caller-holds` and its
    application's routes, the wiki server's
    `a-pane-tree-drawn-again-leaves-out-the-panes-held`; in Swift, `OfflineTests` (the server's answer preferred to the copy's, the copy asked
    when the server refuses; panes left out put back, and the whole tree asked for when
    one cannot be), `EffectsTests` (each edit's request, describe, explore, the fill's
    arithmetic and its drawing at two widths), and — where `MOLDABLE_SERVER` names a
    server — `ServerTests.testAServerLeavesOutThePanesHeld`. Nothing of it has been
    looked at on a device.

    **Not done**, of what the ticket lists:
    - *`sort`*: a table's sort is being moved into the document (a slot) by
      `ticket:578d5b82`, after which a port has it by drawing again; the Mac's table
      still sorts by itself, and the effect is still said and not done.
    - *A generic `:live` relation.* What follows a live source still reads the session
      for the two there are (`Session.reading` for a `:scroll-observer`'s, the address
      for the `:router`'s `:current`), and `LinksPane` still matches the address by
      rules of its own. The names a follower is given (`"follows"`) are not in the
      publishers' panes (a behaviour's pane drops its `:as`), and what is current — a
      page's ref, `route:<part>` — is published by the application in the browser
      (`markActive`), so doing it rightly changes the frame's panes, their fixtures and
      WikiKit's sidebar together. (Done since: `ticket:50b2307d`, below.)
    - *`:grid` and `:import` as native panes, and molding a view in place*: both are
      still HTML islands (`:kind :island`); the second waits on the browser's own
      in-place molding (`ticket:6ecd8188`).
  - **Live data: what provides it says its name, the core says what is being shown, and
    what follows it asks the session** (`ticket:50b2307d`, the author's instruction;
    `MoldableCore/Session+Live.swift`, `co.fwoar.moldable-native.loop/current`,
    `co.fwoar.moldable.routes/current-rows`, `wiki.views/shows`). A component may provide
    a relation whose rows are made where the UI is shown ([[moldable-ui]], "Live data"):
    in the browser a script publishes them and marks, or draws again, what follows. A
    port has no script, and until now read the session for the two cases it knew and
    matched addresses by rules written in Swift (`/` for `/index`, `/ui/` for `/ui`).
    - *The panes say the names.* What provides live data states the name its rows go by,
      `"live"`: the `:router` (`route/current`), the `:commands` (`commands/toolbar`) and
      the `:scroll-observer` (`scroll/reading`, with `"ids"`, the ids it watches). The
      last two were HTML islands holding the browser's mark; they are panes now, and
      none of the three carries HTML. What follows says `"follows"`, as before — and
      the `:toolbar`, which is *drawn* from the rows it follows and not marked by them,
      says so as the browser's hook does (`"rows": "toolbar"`, the kind beside the
      source). It still has nothing to draw in its place: the platform's toolbar is made
      of the same commands.
    - *What is being shown is the core's to say.* `loop/current` takes the command
      table, the frame's routes and a path, and answers the rows the browser's router
      publishes for that address, the most particular first: one keyed by the page's
      ref, one `ui:<name>` where a UI is shown, one `route:<part>`. The rows are made by
      one function on both sides (`routes/current-rows`, which the browser's
      `route/current!` now calls). The framework knows what its own command shows
      (`show-ui`: a UI); anything else is the application's, which its core registers
      (`api/shows!`). The wiki's says a page's ref and the part it belongs to (index,
      log, facts, page, graph) by `wiki.views/shows`, which the browser's shell reads
      too, so the two cannot drift apart.
    - *The session answers for a source; nothing is published by hand.* `Session.rows(of:)`
      gives a live source's rows as they are now: it finds the pane that says the name
      (`publisher(of:)`, in what is shown, then in the frame) and asks what answers for
      that component — the router (`currentRows`: the core, of the address shown), the
      scroll observer (the heading being read, if it is one it watches), the commands
      (`Core.toolbar`, of the table in force). Nothing is stored: the rows are worked
      out from the address, the scroll and the table when they are read, and a view that
      reads them is drawn again when those change (the session is observed). An
      application answers for a component of its own with `provide(live:)`, or says rows
      outright with `publish(_:_:)` — which outranks what the port works out, and is taken
      back with nil. `followed(_:)` is a source's keys, in the rows' order;
      `follows(_:_:)` whether one is among them.
    - *Followers follow by key.* A heading index marks the heading its `"follows"` names
      (WikiKit's `ContentsPane`); the catalog marks the page (`CatalogDrawers`); a row of
      links and the native sidebar mark one entry by `Session.marked(among:)` — the
      entry the followed source names, the first of the source's rows (the most
      particular) that one of them is called by. No address is compared: an entry
      that follows nothing is not marked. `SidebarItem` carries `key` and `follows`
      in place of `alternates` and `prefixes`, and `LinksPane.activeAddress` no
      longer names `/index` or `/ui/`.
    - *A route at a fixed address publishes its own key* (the author's instruction: the
      Ingest and Tickets links "are in the router component, I think"). The wiki's
      links to a UI at an address of its own (`/m/ingest`, `/m/tickets`) are keyed
      `route:ingest` and `route:tickets`, which nothing published: the browser marked
      *UIs* there, and the port first kept a rule of its own (the entry at the very
      address shown). Now a route whose pattern catches nothing (no `{…}` part) is
      called by its last segment — `route:ingest` for `/m/ingest` — and that row comes
      first (`co.fwoar.moldable.routes/own`, `current-rows`' `"route"`), each
      key once: `/m/ingest` gives `route:ingest`, `ui:ingest`, `route:ui`; `/ui` gives
      `route:ui`, `ui:`; `/graph` gives `route:graph`; `/ui/ingest` gave `ui:ingest`,
      `route:ui`, and still marked *UIs* (since `ticket:cdaf6641` it gives
      `route:ingest` first and marks *Ingest*: below). The root, `/`, has no segment to be called by
      and publishes no row of its own: what is at it is the application's to say
      (`route:index`, for the wiki). The same rows are published in the browser, where
      a follower with several rows the source names now marks only the first
      ([[moldable-ui]]), so both mark *Ingest* at `/m/ingest`, one link.
    - *The two kinds of follower.* One has rows of its own and marks those the source
      names (`followed`, `follows`); the other is drawn from the rows (`rows(of:)`). The
      toolbar is the only one of the second kind. (Then nothing read its rows to draw a
      bar — `TableCommand.toolbarGroups` made the platform's from the table; since
      `ticket:3f855b1a`, below, the platform's bar is made of the rows.)

    Tested: `loop_test` (`what-is-being-shown-is-the-routers-live-data`),
    `conformance_test` (`what-provides-live-data-says-its-name-and-what-follows-it-says-whose`;
    the core's tree for the new `live` document equals the server's); in Swift,
    `LiveTests` (the sidebar and a row of links marked by key, the scroll observer's
    and the commands' rows, `publish` and `provide(live:)`) and WikiKit's
    `ShellBarTests` (the shipped shell: a page, home, `/ui`, `/m/ingest`, a source);
    in the browser, a check that `/m/ingest` and `/m/tickets` mark their own link and
    not *UIs*. **Not looked at
    in a running app or on a device.** Not done then: a sheet's gadget values
    (`Session.live`, `form:<id>/<field>`) are live relations too and were still kept
    apart; the search box's `:mode` had no native follower (the sidebar's search is the
    platform's) — both are the next item's.
  - **Gadget values as live sources, the platform's toolbar from the core's rows, the
    search's mode** (`ticket:3f855b1a`, the author's instruction; left from `ticket:50b2307d`).
    - *What a gadget holds is a live source of one row.* A gadget that says `live` — a
      field or a menu of a sheet, a form's field (`form:<id>/<field>`) — provides its
      value under that name, as the browser's field provides `:value`. `Session.live`
      was a map of its own beside the published rows; now `setLive(name, value)` says
      the source's one row, `held(name)` reads it, and `rows(of:)`, `followed` and
      `follows` answer for it as for any live source. What is said of a source —
      by the application (`publish`) or by a gadget — is one store, by name
      (`Session.said`), and each source is observed on its own: a key typed in a
      sheet's field draws again what reads that field's value, and not the sidebar,
      the catalog or the toolbar, which read other sources. What a gadget holds is let
      go of when its sheet is accepted or cancelled, and a form's when what it is in is
      drawn again (`release`); what the application said stays, its own to take back.
      `Session.live` is still there to read — everything gadgets hold, by name —
      computed from the same store.
    - *The bar is always the platform's own* (the author's instruction: "The toolbar in swift
      should always be a native toolbar, matching macos/ios UI conventions"): the
      window's `NSToolbar` on the Mac (`AppKitShell`), `UIBarButtonItem`s in the
      navigation bar and the navigation controller's bottom toolbar on iOS
      (`UIKitShell`). The frame's `:toolbar` component draws nothing in a port, and a
      frame with no `:commands` component still has its bar there, made of the table in
      force.
    - *The platform's toolbar is made of the core's rows.* `Session.toolbarRows` is
      the rows of the frame's `:commands` component's live `:toolbar` — asked by
      `rows(of:)` of the name its pane says, so what an application publishes or
      provides for the source is what the bar is made of — and `toolbarCommands` is
      those rows as commands, in the rows' order, each with what its command says of
      itself in the table (its label, its key, its menu, whether it asks);
      `toolbarGroup(_:)`, `toolbarGroups` and `barCommands(without:)` read that list.
      Which commands take a place in a bar, in which group and in what order is
      `co.fwoar.moldable-native.loop/toolbar`'s to say and nothing in Swift sorts or
      groups: `TableCommand.toolbarGroup(_:in:)`, `toolbarGroups(in:)`, `barGroups` and
      `frameToolbarGroup` are gone. The rows are kept until the table in force changes
      (a bar asks at every drawing, and the core is asked once). Where no pane provides
      them — before the frame is drawn — they are the core's for the table in force,
      so the bar is there as early as it was. Two things the core's rows decide
      differently from the Swift they replace, neither of which changes a bar there is:
      a tie in `:order` is broken by the short label where a command has one (Swift
      compared the long label), and a view's own command (`"view"`) takes no place.
    - *The search's mode.* The search box's pane says the name of its live `:mode`
      (`search/mode`), which in the browser its three tabs choose and follow. The
      native box has no tabs and nothing chooses a mode: every search here is the
      usual one (hybrid, the server's default). So there is no follower to make; what
      there is to say is the mode in use, and WikiKit now says it once, as the box's
      live data (`provide(live: "search-box")`), and what searches reads it there
      (`WikiReader.searchMode(in:)`: the palette's `search`, the box and the sidebar's
      search, which now send `mode` to `/api/search`) — so a control that chose
      another would only publish it. No such control was added: that would change
      what the operator sees.
    - `libs/wiki-apple/README.md` named the iOS scheme `Wiki` and the bundle identifier
      `co.fwoar.moldable.Wiki`; they are `MoldableWiki` and
      `co.fwoar.moldable.MoldableWiki`.

    Tested in Swift: `LiveTests` (a gadget's value read as a live source, let go of
    with its sheet, the application's kept; each source observed on its own; the
    toolbar's rows from the pane and, with none, from the core; rows an application
    provides), `CommandsTests` (the bar's commands of the core's rows), and WikiKit's
    `ToolbarTests`, which pins both of the wiki's bars whole — every item's id, title,
    symbol, placement, key and whether it is enabled, and every entry of its menus, on
    the Mac's bar and the phone's compact one, before the frame is drawn and in it, on
    a page and on what is not one, and for a session that may only read — to what they
    were before the change. **Not looked at in a running app or on a device**: the
    marking `ticket:50b2307d` built, and these bars, have only been seen by tests.

    (The first and the third of these are the next item, `ticket:2240f78f`; the second
    is `ticket:50b2307d`.)
  - **A screen is shown at its own address** (`ticket:9e89b0ef`, the author's instruction:
    "UIs->Tickets->Sidebar shows UIs active instead of Tickets. The bidirectional routing
    projection between screens and "URLs" isn't preserved in native apps"). The sidebar
    did follow the session's address by key; the address was wrong. The route table read
    from command to address (`co.fwoar.moldable.routes/path-for`) took the first row that
    fits, and `/ui/{name*}` comes before `/m/tickets`, so showing the tickets UI — a link
    in the list of UIs (whose address is the document's `:moldable/address`, made by that
    same reading), or any command run — was put at `/ui/tickets`, which is of the UIs'
    part and marks *UIs*, while the title said Tickets. Now of the rows that fit it takes
    the one that fixes the most arguments, so the table read both ways is one projection:
    for every row, the command its address runs is shown at that address again, and
    what is being shown there (`loop/current`) is called by its own key first. The same
    reading is the browser's, so its list of UIs links to `/m/ingest` too. `/ui/<name>`
    typed or kept still showed the UI and still marked *UIs*, as before (facts#1505cace).
    **Then specificity, both ways** (`ticket:cdaf6641`; the author's instruction: "It should
    follow routing table precedence"; the author's instruction: "the point of specificity is
    to pick the least surprising route"): the core reads the table as the browser and
    the server do ([[moldable-ui]], "A row is chosen by its specificity") — an address
    by the most specific row it fits, a command's arguments by the most specific row
    they fill, a fixed argument over a caught one — and what is being shown is the
    route of the command and arguments the address runs, read back by the same
    measure (`routes/own`). So a typed or old `/ui/tickets` shows Tickets and the
    sidebar marks *Tickets* (`loop/current` gives `route:tickets`, `ui:tickets`,
    `route:ui`), while the session's address stays `/ui/tickets` and Back brings what
    came before it. Nothing changed in Swift: the session asks the core, as before
    (`LiveTests`, `ShellBarTests`: a typed `/ui/tickets` and `/ui/ingest` mark their
    own links). Nothing in Swift decides what an address shows
    any more: the session wrote a UI's state into its address only where the address was
    `/ui/<its name>` or one the core said shows it; the core's answer alone now decides.
    A port that changes what a UI document holds (a choice, a drill) runs the command
    that changes it through the session (`Session.run`/a gesture), and the session
    writes the state into the address as a step of the history (`syncStateQuery`, the
    core's `stateQuery`); Back runs the address's route again with its query as the
    UI's state (`Session.queryState`), so a level pushed by a choice and Back stay in
    step with `route/current`. Tested: `the-route-table-is-read-on-the-server-too`
    (every row both ways), `loop_test`
    (`every-screen-has-its-address-and-the-address-its-screen`), MoldableKit's
    `LiveTests.testTheSidebarMarksTheScreenALinkBroughtAndWhatBackBrings` (UIs, then
    Tickets: `/m/tickets`, Tickets marked; Back marks UIs, Forward Tickets) and
    WikiKit's `ShellBarTests` (the shipped shell: UIs, then Ingest, Back, Forward). Not
    looked at in a running app.
  - **A table that follows its document's order, rows edited in place, a file imported,
    and a view molded where it is** (`ticket:2240f78f`, the author's instruction; the
    framework's side is in [[moldable-ui]]). With it none of the framework's own
    components is an HTML island: what is left `:kind :island` is the wiki's `:ask` and
    `:ask-actions`.
    - *Sort.* A table whose document holds its order in a slot (`:views` with `:sort`,
      `ticket:578d5b82`) comes with its rows in that order, no more of them than the
      web shows, and with `"order"` in its pane: the column, the direction, how many
      rows of how many, a gadget for each heading and one for **more**.
      `TableOrder` (`MoldableSwiftUI/TableOrder.swift`) reads it. Such a table is
      sorted by nothing in the port: a heading pressed runs its gadget (`set-slot`),
      the document is drawn again — by the server, or by the core offline — and the
      rows come back in the new order. On the Mac the table has no sort descriptors
      then (`MacTable`: `didClick` on a heading, the indicator set on the column the
      pane names); elsewhere the grid's headings are buttons, and the cards a phone
      shows have a **Sort** menu of the columns, since cards have no headings to
      press. Under a table that does not show every row is the web's line —
      "showing 100 of 240 rows" — and the **more** button. **A table with no order
      of its document's sorts what it has**, as before on the Mac, and now on iOS
      and iPadOS too, by the same headings and menu (`TableOrder.sorted`: by what
      each cell says, as the Finder sorts names). The `sort` effect — the browser's
      way of asking its server to draw a table again — is nothing for a session to
      do, and is no longer said to be "not done here yet". *Of `ticket:856be89e`
      this is its second item whole* (the pane carries the order, the heading and
      "more" gadgets, and only the rows shown). **Its first and third, and the table
      with views and no slot, are `ticket:856be89e`'s own** (the author's instruction;
      [[moldable-ui]]): such a table's pane now holds the rows the web shows, in its
      order, and an `"order"` with no gadgets, so `TableOrder` is not nil and says it
      is not `sortable` — the grid's headings are then names and not buttons, the
      cards have no **Sort** menu, the Mac's table has neither sort descriptors nor a
      heading that does anything, and the line under it has no **more**. A cell or a
      list's item that is a plain value shown by a view of its type carries the
      view's pane as an object's does, and `Cell` draws it with no change.
    - *`:grid`.* A gadget of class `grid`: a field in every cell (never corrected:
      what a cell holds is a pattern, a command or data), a button that takes a row
      out and one that adds one (`GridGadget`, `GridRows` in
      `MoldableSwiftUI/GridGadget.swift`). The port keeps each cell's text; what the
      grid *holds* — its rows as written, under its live name (`Session.setLive`) —
      is made by the core on every change (`moldableCore.gridValue`,
      `Session.gridValue`, `co.fwoar.moldable.ui/grid-value`), so how a cell of data
      is read is not decided in Swift. So the view that edits a route table
      (`routes-editor`) is now drawn in a port's sheet where an argument says that
      kind, and `edit-panes` answers for it.
    - *`:import`.* `ImportPane` draws the pane's gadgets: the one that takes a file
      (class `file-chooser`, `FileGadget`: the platform's file picker; the file is
      sent as it is to `POST /api/import-file?name=…` through `Transport.upload` and
      the gadget's command run with the name it was kept under — `Session.keep`),
      and for the file held the mapping as a form — what a row is, named and called
      by, then a box for each column of the file with its five fields (a table of
      seven columns fits no phone) — sent by one button as any form is
      (`Gadget.sending`). The `import-data` effect posts what the browser posts
      (`/api/import {file, form}`), puts what the server says in the slot `imported`
      and draws the UI again; a document with no such slot is told it as a notice.
      The core on a device reads no files: there the pane says `"unsupported"` and
      the port says "data is not imported this way here".
    - *Molding in place.* An inspector's view that can be molded has a pencil button
      beside its tabs (its pane's `"design"` gadget, command `design-view`; not drawn
      for a session whose token lacks `design`). The effect `design` sets
      `Session.molding` (`MoldedView`: the view, the object, and the designer's
      address, `/ui/view:<tag>?design=1&object=<ref>` — the web link's own), and the
      port shows **the server's designer** in a sheet over what is shown (`Molding`,
      attached by `.inputContext`; the web view of *The HTML version*, so it travels
      over the app's connection and under its token). What is shown is not left:
      its state, its address and the history stay. When the sheet closes,
      `Session.molded()` gives the core the components as they now are (and keeps
      them, where there is a copy) and draws what is shown again — the view as it
      was just saved, in the place it was. Offline it is said that the designer is
      the server's. **The designer has since been native** — on the Mac
      ([The designer on the Mac](#the-designer-on-the-mac)) and on iOS and iPadOS
      ([The designer on iOS and iPadOS](#the-designer-on-ios-and-ipados)); the sheet is
      what either does over a server too old to draw a working copy as panes.
    - *A new view of the kind of thing shown* (`ticket:27b7c3fc`, the author's instruction).
      The web's **+ view** is a plus button beside the pencil (the inspector pane's
      `"new-view"` gadget, command `new-view`; not drawn for a session whose token
      lacks `design`, and there for an object that has no view yet). It opens the same
      sheet, the designer beginning from its prompt with the object as the new view's
      example; closed, what is shown is drawn again and the view, if it was saved, is
      one of its tabs. **The designer's address is the core's to say**: the loop hands a
      port the `design` effect as the view, the object and the address
      (`co.fwoar.moldable.routes/design-address`, the links' own), and Swift makes none
      (`MoldedView(view:object:address:)`).

    Tested: the framework's `a-grid-and-a-file-to-import-are-gadgets`, the order in
    `a-tables-columns-are-shown-by-views-of-their-type`, the design gadget in
    `an-inspectors-hidden-views-are-not-worked-out`; the conformance test (the own
    document now has a grid, an import and a table with a slot: the core's panes equal
    the server's); in Swift `TableGridImportTests` (a heading's gadget run through
    the session and the rows come back in the other order; the line and "more";
    the local sort; a grid's rows made by the core as cells change; a file kept and
    a mapping imported, a refusal said; the molding effect, its address and the
    redraw when it closes; each pane drawn to an image). **None of it has been
    looked at in a running app or on a device**, and three things could only be
    tried there: the file picker (`fileImporter`), a click on an AppKit table's
    heading, and the designer's own script inside the web view.

    **Not done:** a `"more"` that loads on scroll instead of a
    button (the web has a button too).

- **A long page is drawn as it comes into view** (`ticket:8c314cee`; the author's instruction).
  Laid out whole, this page held the Mac's main thread 1.2–1.4 s as it was opened, in a
  release build, 0.2 s more just after, and 0.4 s whenever its width changed; drawn a row
  at a time it holds it 0.06–0.2 s, then at most 0.07 s, and 0.02 s. A step of scrolling
  costs up to 0.03 s, where it cost almost nothing.
  (`LongPageTests.testHowLongALongPageTakes` is the measure: `MOLDABLE_LONG_PAGE` names the
  Markdown file.)
  - **Rows** (`MoldableSwiftUI/MarkdownRows.swift`): a document of thirty or more is a lazy
    stack of its blocks, its lists opened into the blocks of their items, since one list is
    often most of a page. A row says its markers, its indent being their width, and the
    space under it, so it stands where the block drawn whole does (a test compares the two
    pictures). A shorter document — a note, a card — is drawn whole, as before.
  - **What is being read** is asked of the rows, not the headings (`ReadingPlace`): a
    heading scrolled past is drawn no more, and one jumped over never was. Each row knows the
    heading it is under, and one that says it is above the reading line says so for all
    before it.
  - **Jumping**: a row's id is its heading's, so a heading never drawn is gone to; a place
    inside a row (a note's mark, a heading in a quotation) is found by its row
    (`PagePlaces`). The scroll first goes by heights that are guessed, then once more to the
    place itself, unless the reader has taken hold of it meanwhile.
  - **What it costs**: the scroll bar's length is a guess until the rows are drawn, and text
    selected is let go of when its row goes far out of view. Selection on the Mac was within
    a block before, and is still.
  - **Not done**: a plain text (a `pre` of prose: an extraction) is one run of text, so that
    it can be selected across its lines, and is still laid out whole: about 0.75 s for
    200 KB, 3 s for 800 KB.
  - **A link in the text is a presentation on the Mac** (`LinkHandle`, over each link where it
    was drawn): its menu under a right click, ⌥-click to describe, dragged, and dropped on.
    A click is the table's in force where the link is, as any presentation's: in an
    inspector's column it drills into the page (another column), in a page it opens it; only
    a link no translator answers is followed as an address (`ticket:c26f6b83`,
    the author's instruction, the author's instruction).
    A drag that begins on a link drags its object, where it used to select text.
  - **A PDF is parsed off the main thread** (`PDFParse`), once for its bytes and not at each
    drawing; finding in one is still the main thread's.
- **A list and what is chosen from it, as the platform shows one** (`:list-detail`;
  `ticket:c13a31a4`, the author's instruction, the author's instruction). On an iPhone the tickets, the
  ingest queue and the health report drew their inspector under their tables, off the
  screen, so a tap changed something nobody could see. The port now lays a list-detail out
  as iOS and the Mac lay out a list and its detail (`ListDetailPane`, `Semantic.swift`):
  - **Where there is room** — the Mac, an iPad in regular width — they are columns, the
    collection first and the narrower (on an iPad `RatioRow`, as before). A list-detail
    nested in a detail is one more column.
  - **On the Mac the columns are split** (`SplitColumns`; `ticket:3ec6ecec`,
    the author's instruction): a divider between each column that the reader drags, as a Mac app
    divides a list from its detail inside a window's content — the column-resize cursor over
    it, adjustable by VoiceOver, neither column dragged below its least (16 em). The
    collection starts with two parts of the width in five, as the row it replaced gave it,
    and the shares are the pane's own state (`SplitShares`, portable and tested). Where the
    box is too narrow for each column its least, the parts stand one under another
    (`ListDetailLayout.arrangement`, `.stacked`). Not `HSplitView`: inside a page that
    scrolls its `NSSplitView` was not placed where SwiftUI laid it out — it covered the
    title and the form above it — and it took the page's whole height. Not a
    `NavigationSplitView`, which is a window's own columns (its sidebar and toolbar), not a
    pane's. Which part is the collection and which the detail is the layout's (its first
    child, then the rest), read by `ListDetailLayout` and not decided again.
  - **Where there is not** — an iPhone (compact width), or an iPad's column narrower than
    two of the least a part is given — the collection alone fills the screen, and nothing
    is drawn below it. What is chosen is **the next level of the navigation**: pushed onto
    the navigation controller the page is in (`UIKitDetailController`'s), titled with the
    object (`ListDetailPush.swift`). Back pops it as UIKit pops any screen, and the list
    under it was never taken down, so it is where it was scrolled to.
  - **The push follows the state, never the other way.** Choosing an item is still the
    document's own translator or command setting a slot, so it is in the address
    (`/ui/tickets?ticket=…`, written by the session's state query as any change of state
    is); the level is there exactly while an inspector of the detail holds an object (its
    pane's `"inspecting"`). Going back from it is the session's step back
    (`Session.goBack`), where the address before is this UI's own: its route is run again
    with the query as the state, so the item is no longer held and Forward brings it back.
    Where the level came with the address (a deep link, the state brought back), or the
    slot is still set after, the inspector's `close` is run through the loop — a gadget the
    framework's inspector pane now carries whenever it holds an object,
    `["clear-slot", slot]`. Either way the slot is empty and the same item chosen again
    pushes again. An address that names the choice has the level there as it is first
    shown, pushed without a transition; another screen shown takes the level away and runs
    nothing. A list-detail in a pushed detail pushes a level of its own above it.
  - **What decides is portable and tested on the Mac** (`ListDetailLayout`,
    `DetailLevelStep`; `ListDetailTests`, and WikiKit's tickets drawn from the offline
    copy, whose fixture now keeps the example ticket and the `tickets` document). The
    UIKit push itself is built for the simulator, not driven by a test.
  - **The collection marks what its detail shows** (`ticket:2d176c9e`, the author's instruction).
    The Mac's table had marked nothing, so with an object in the detail the list did not
    say which row it was. What is chosen is now the core's to say: in expanding a
    list-detail the framework gives each `:table` of its collection the slot of the first
    inspector of its detail (`:chosen`, a prop a document may also set itself; not one of a
    list-detail nested in it), and a table that holds a choice says which of its rows hold
    what that slot does — its pane's `"chosen"` (indexes into its `"rows"`, `[]` while
    nothing is chosen), its HTML's `<tr aria-current="true">`. Every port marks that row
    as its platform marks a selection:
    - **the Mac**: the row is the `NSTableView`'s selection, drawn as AppKit draws one
      (the accent colour where the table has the focus, grey where it has not), brought
      into view when the choice changes and put back where a sort moved it. A selection
      given because the state says so runs nothing; a row the reader selects (a click
      beside its object, the arrow keys) is its object selected through the loop, as a
      Mac list chooses what its detail shows (`MacTable.Coordinator.mark`,
      `tableViewSelectionDidChange`). A table in no list-detail keeps no selection of the
      state's and runs nothing on one, as before;
    - **iOS** (and the Mac's cards, where the columns do not fit): the row's object is
      drawn chosen, as a column browser draws its selection (`PaneContext.opened`), and a
      card has the accent's tint and the selected trait. Where the detail is pushed (an
      iPhone) going back empties the slot, so nothing is marked;
    - **the browser**: the row is tinted and ruled at its start, as the palette's chosen
      row is (`ui.css`), and says `aria-current` to a screen reader. The server draws it,
      so it reads right before any script.
    Tested: `a-list-detail-marks-what-is-chosen` (the library), `ListDetailTests` (the
    pane, and the Mac table's selection and what selecting a row runs), the health
    report's browser check.
  - **Not done**: a detail of two inspectors (the shared lists': the list, then a thing on
    it) is one level, and Back empties both; the browser still stacks the two where narrow.
    Only the first inspector's object is marked in the collection (the list, not the thing
    on it, which is chosen from the list's own view).

- **A group of actions as each platform draws one** (`:actions`, `ActionsPane`;
  `ticket:3ec6ecec`, the author's instruction, the author's instruction). Its buttons are bordered and
  in the document's order; the one the group is for is `.borderedProminent` — the button's
  own `primary`, which the layout puts in its gadget, never its place in the row. On the Mac
  the row wraps where the box is narrow, as a sheet's or a form's push buttons stand; it is
  not a `ControlGroup`, which joins peer commands into one control and has no principal one,
  and the principal button is not made the default (Return) button, since Return in a
  form's field already gives the field. On iOS the row keeps as many of its buttons as fit
  and puts the rest, from the end, in a More menu (`ViewThatFits`; `ActionsLayout`,
  portable and tested): the principal one, and anything that is not a button, always stay
  in the row.
- **A form is a grouped section** (`:form`, `FormPane`): one box, a row for each value
  asked for with a separator between, and its groups of actions at its foot below the box
  (`FormLayout`), at a form's width. Not SwiftUI's `Form`, which scrolls of itself inside a
  page that already scrolls.
- **Seen in a window, not only in tests of their parts**: `SemanticSnapshotTests` draws a
  document of a form, its actions and a list-detail in an `NSWindow` (captured by the
  window server, so what AppKit draws is in it) and writes PNGs where `MOLDABLE_SNAPSHOTS`
  names a directory. Its iOS branch was run from a package outside the repository, since
  MoldableKit's test target does not build for iOS (several of its tests import AppKit).

### Forms, lists and choices drawn as the browser draws them

The operator's screenshots of the Mac and iOS apps (the author's instruction, the author's instruction)
showed where the SwiftUI port drew a pane otherwise than the browser. Each was mended in
the port, except one, which was the document's:

- **A field's placeholder is its prompt, never its title.** A text field was drawn as
  `TextField(placeholder, …)` beside a label of its own: in a sheet's `Form` the platform
  draws a field's title as a second label, so "File a ticket" read *Title · A short title for
  the ticket · [empty field]*. A field is now drawn as the platform labels a control
  (`LabeledContent`: in a form, its column of labels), the field's title hidden and the
  placeholder its prompt. A field of code (`:code`) types in the monospaced face but asks
  in the system's: on a phone the monospaced placeholder was cut short.
- **A choice is not emptied as a text box is.** A view that accepts a command where it
  stands is cleared when it is shown afresh and when its command is done
  (`interact/accepted-clears`). The port emptied every live name the core named, a menu's
  too, so ingest's model picker (an `:acceptor` of `model`) arrived holding `""` — none of
  its options — and was drawn empty. The browser empties only a text box; now the port
  does too (`Session.clear`, by the class of the gadget drawn under each name): shown
  afresh a menu holds what it was drawn holding again, and done it keeps what was chosen.
  A control never touched gives what it shows (`Session.drawnValue`), as a browser's
  `<select>` does.
- **The models are given to the core.** The wiki's core draws a UI from the copy where the
  copy holds it, and was given no models (`:models`), so a picker it drew had nothing in it.
  WikiKit keeps what the server says at `GET /api/models` beside the namespaces
  (`keepModels`, when the reader starts and with every copy), and the core makes of it what
  the server makes of its registry (`wiki.ui/available-models`, the one function the server,
  the browser and the core share).
- **A list's items drawn by a view are rows.** The list of UIs (`uis`, each document by its
  `document-brief`) ran its entries together: a stack's parts stood 14 points apart and the
  items 4, so a description sat nearer the next title than its own. An item drawn by a view
  is now a row of its own, set off by a divider, its parts close together; and a text or a
  label whose source has no rows keeps no room (a document with no description), as the
  browser draws no element for it. The document said enough: a `:list` with a `:view`.
- **A view's query is folded away**, under a disclosure named as the browser's caption is
  (`datalog · <source>`), not printed under every view — under "no results" it read as
  though it were the result.
- **A `:row` with a `:min` lays out as the browser's.** Its children each have their least
  and share what is over by their `:ratio` (as flex cells grow from their basis), where they
  had shared the whole line — which squeezed a ticket's kind and id (`[1 1 4]`, 13rem)
  below their least beside its Status menu; and the gap where a row names none is the
  core's, 1.2rem. The semantic combinators (`:together`, `:list-detail`) keep the port's
  own layout.
- **A sub-ticket's title was drawn twice, and that was the document.** The knowledge base's
  `subticket-view` listed each sub-ticket as `[?t ?title]`: the ticket, drawn by its title as
  a link, and its title again as the row's note, in the browser as in the app. Its lists
  now find the tickets alone.

The ⊖ the screenshots show to the left of a text area is not the port's: it is the system's
Writing Tools affordance on an editable text view, and is left as the system draws it.

## The designer on the Mac

(`ticket:6c6427bb`, the first slice and the second; the author's instruction: nobody should be able
to tell it is not a Mac app made by Apple's conventions.) An inspector's pencil and plus, and
the *UIs* page's button, open a UI or a view in **a window of its own, as a document's is**:

- the **outline** of its layout in the sidebar, a source list, with + and − under it. + shows
  the **library** of components, as Xcode's is shown: a popover, a source list of them by
  kind, each with what it is for beside it; double-clicked (or Return) one is placed where a
  click on the browser's palette places it;
- **dragging**: a row of the outline is dragged to another place in it — onto a container,
  or between the rows of what one holds — and a component from the library into it. The
  outline takes a drop only where the core says it can go, and letting go runs the browser's
  own command (`design-edit` with `move-node` or `add-node`), which Undo takes back as any
  edit;
- the **working copy drawn** beside it, as panes like any other: a picture, in which a click
  selects the innermost node it is on, and the node selected is outlined. Its problems are
  listed under it;
- the **inspector**, its pane chosen at its head by a segmented control of symbols, as
  Xcode's is: the node's **properties** (text given by Return or by leaving the field, a
  choice as it is made, and a kind of value with a view of its own edited in that view;
  selecting a node shows them); the document's **sources** (the one shown chosen in a pop-up
  menu, or a new one begun; its query and inputs; Apply or Add, and Remove); its **state**
  (each slot, what it starts with and what it holds, a slot added or taken away, the
  object it was opened on kept as its example; then its commands, translators and types, each
  as EDN); and its **EDN**, the whole text, taken as the document by Apply — text that is
  no document is said under the canvas and changes nothing;
- **Undo and Redo** are the Edit menu's (of what is being typed first, then of the copy),
  **Save** is File ▸ Save (⌘S), and both are in the toolbar. **Show and Hide Properties**
  are the View menu's (⌥⌘0), as an inspector's are: the core's command table puts them
  there (`co.fwoar.moldable-native.designer/commands`, `"menu" "View"`; the browser's table
  is not changed), and `DesignerCommands` draws what the designer in front's table holds in
  that menu, the switch's state that applies, as a toolbar draws a toggle. Undo, Redo and
  Save are in no menu of the table's: they are the platform's own items. The close button is marked while
  something is not saved, and closing the window, or quitting, asks Save, Cancel or Don't
  Save. Each save draws again what is shown in the window it was opened from.

**None of what it does is Swift's.** What a command does to the copy is
`co.fwoar.moldable.working-copy`, the browser's designer's own (see *The designer's logic is
portable* in [[moldable-ui]]). Three things carry it to a port:

1. **A mode** (`co.fwoar.moldable-native.loop`: `in-mode`, `mode-tested`, `run-in-mode`): a
   tool's commands, the state they set and which of them apply, over the table in force, as
   the browser's `client/mode!` has them. `Session.Mode` holds one. A command of the mode's
   is run by the session's one loop, and what it leaves is done in its turn, the server's
   answer included: the next command is over what the last came to.
2. **The panes as data** (`co.fwoar.moldable.designing`: `outline-pane`, `palette-pane`,
   `node-pane`, `problems-pane`, `tabs-pane`, `sources-pane`, `state-pane`, `edn-pane` — the
   last four what the browser's `sources-html`, `state-html` and `edn-html` draw, as
   gadgets). The outline is a gadget of a new class, `outline`: nested rows, one of them
   chosen, choosing one a command; a row may say what it holds when it is dragged
   (`"drag"`), have a command of its own (`"activate"`) and start closed, and while
   something is held the gadget says where it can be let go (`"drops"`, each with its
   command: `working-copy/drops`, by `drop-between`, a place as AppKit's outline says one —
   the browser's `drop-at` measures the pointer instead). The library is such a gadget
   (`palette-pane`'s `"library"`). A field of the Sources, State or EDN pane holds what is
   typed under a live name, and the pane's own button reads it, else what it was drawn
   with (an `accept` read's `"value"`); what was typed is let go of when what it was typed
   over is drawn otherwise. A property is the `:edit` pane the store
   made for it, so a new way of editing a kind of value is still one file under
   `ui/components/`. `co.fwoar.moldable-native.designer` joins these to the copy: `opening`
   (what to read), `step` (a command, and what is left to ask the server), `shown` (all a
   port draws).
3. **The draft as panes**: `POST /api/ui-draft` with `"form": "panes"` answers with the copy's
   pane tree (`"root"`, each node of the layout saying its `"path"`) where the browser is
   given HTML, and the editors of its properties as panes. Without it the answer is what it
   was.

`Designer` (MoldableCore) asks the server what the core says to ask and holds what it says to
draw, in a session of its own beside the one it was opened from. `DesignerWindow` is AppKit's
split view, outline, toolbar and undo manager around it. Its bar is `Designer.barItems`
(`DesignerBar.swift`), which iOS's draws too. An app takes `MoldableAppDelegate`
(the wiki's, `WikiAppDelegate`), so that quitting asks about what is not saved.

**What draws nothing is still on the canvas.** A view with no object yet, an empty stack, a
component that works unseen: each is a quiet dashed box saying what it is and why
("object-view: waits for ticket"), selected and outlined as any node is, and a node chosen in
the outline is scrolled to. The core decides which and says what (`canvas`: a node's
`"placeholder"`, its `"label"` and whether it is `"vacant"`, from the slots its properties and
their sources read); of a node it cannot tell about, the port measures what was drawn, and no
height is nothing drawn (`InItsPlace`). Nothing outside the designer's canvas says any of it.
A component's doc is read whole at the head of the properties.

**Go ▸ Design This View** (`design-shown`, in the framework's command table) opens the designer on the
UI shown. The inspector's pencil and plus are not drawn for a session that may not design; a menu
keeps the command, disabled, and its tooltip says why (`interact/withheld`, the operations the
connection was not given). [What a device may do](#what-a-device-may-do) says how to change it.

**Asking a model is in the window's toolbar** (`ticket:fe8750e8`; the author's instruction,
the author's instruction, the author's instruction). A command is a presentation type, drawn in the view
its place asks for (`co.fwoar.moldable.command-views`; [[moldable-ui]], *A command presented
by place*): `TableCommand` reads the views a command names (`toolbarView`, `menuView`; the
rows' ninth column), a menu draws a `plain` one without its symbol, and a `toggle` that does
not apply is not in a bar (`Session.barCommands`, the designer's `barItems`: the rule the
browser's command loop has, `interact/hidden`) — the designer's twin heuristic (same group,
symbol and order) is gone. `design-ask` names the custom view `design-ask`: in the designer's
`NSToolbar` it is a `BarItem` of the role `.ask` (`BarAskView`: a field, a pop-up of the
models, Ask; Return sends it), drawn from `shown`'s `"ask"` — the models `designer/opening`
read from `/api/models` (none where the store will not say), whether the session may ask,
whether a request is under way. The answer is said above the canvas, *Accept* or *Discard*
(`shown`'s `"proposal"`). A disabled item's tooltip says what would enable it (the
operation lacking, else the command's `"hint"`). iOS asks in a sheet
([The designer on iOS and iPadOS](#the-designer-on-ios-and-ipados)); the shell's own bar there
never holds `design-ask`. What is designed and how it stands are the window's title and
subtitle (`designer-about`, the browser's custom view `design-status`, is among the
commands the port has another control for).

**Not there yet**: trying the copy, running a source's query in the Sources pane (Run),
digging, and dragging on the canvas itself; the web's designer has them,
from a page's HTML version. A new view begins from the
designer's starting layout, not from a prompt. Nothing in the window offers what is missing.

Tested: `co.fwoar.moldable-native.designer-test` (against the framework's own application),
`a-mode-puts-a-tools-commands-in-force`, `a-working-copy-is-drawn-as-panes-for-a-native-designer`,
`working-copy-test`'s `the-rules-of-a-drop`;
in Swift `DesignerTests` and `DesignerWindowTests`, over what that application answered
(`Fixtures/designer.json`: opened, a property set, saved, a node dragged, a component
dragged in, a source changed, a slot added, the text replaced and text that is no
document), which draw the window — and the library, and each pane of the inspector — to an
image where `$MOLDABLE_SNAPSHOTS` names a directory. The operator has used the first slice in
the Mac app; the placeholders, dragging, the library and the inspector's other panes have
been drawn in tests only.

## The designer on iOS and iPadOS

(`ticket:6c6427bb`, its phone's layout; the author's instruction, the author's instruction.) The same
designer — the same `Designer`, the same panes from the core, the same canvas and inspector
views — drawn as an iPhone or iPad app is (`DesignerScreen`, MoldableSwiftUI). It covers what
is shown (a full-screen cover, `Molding`), and what is shown is drawn again when it is left.

- **The platform's own split view** (`NavigationSplitView`): the outline is its sidebar, the
  copy drawn its detail, the properties its **inspector** (`.inspector`: a column on an iPad,
  a sheet with a medium and a large detent on a phone). Whether the inspector is shown is the
  designer's own state, so the bar's Hide and Show Properties and a sheet swiped away say the
  same thing. **On a phone it opens on the canvas**, with the outline one step back and the
  properties hidden until asked for; choosing a row in the outline goes to the canvas with it
  selected. A tap on the canvas selects the innermost node, as a click does on the Mac.
- **The outline is the platform's list** (`DesignerOutlineList`), the rows indented by depth
  (`DesignerOutlineRow`, flattened from the outline gadget), at least 44 points high. A row
  that says what it holds is **dragged** (the platform's drag and drop, on an iPad and an
  iPhone): the core is told what is held and says where it may go. Let go near a row's top
  edge, it goes before that row among its parent's children; elsewhere on a container, into
  it. Each falls back to the other where the core says it is no place, and a row where
  neither is takes nothing. A line or an outline shows where it would go. Letting go runs
  the browser's command (`design-edit`), which Undo takes back. A component from the
  library is dragged the same way.
- **+ and −** place a component and take one away: under the outline on an iPad, in the
  bottom toolbar on a phone. + shows the **library** of components by kind, each with what it
  is for, in a popover (a sheet on a phone). A tap places one where a click on the browser's
  palette would.
- **The bar is the command table's** (`Designer.barItems`, the Mac's too): Done (asks first:
  see below), Undo and Redo, Save, Hide or Show Properties, Ask. On a phone, Undo, Redo and
  Ask are in the bottom toolbar; the rest are in the navigation bar. A disabled item says what
  would enable it to a pointer (`.help`) and to VoiceOver (its hint). With a keyboard, ⌘Z,
  ⇧⌘Z and ⌘S are Undo, Redo and Save.
- **Asking a model is a sheet** (`DesignerAskSheet`). It shows **the models first, with the
  default chosen** (the designer's `"ask"`, read from `/api/models`), then the request, then
  Ask. Nothing is sent to a model the sheet did not show. Where the session may not ask, or
  the server offers no model, the sheet says why and Ask stays disabled. While a request is
  under way the bar shows that it is. The answer is offered above the canvas, *Accept* or
  *Discard*, as on the Mac.
- **Done asks about what is not saved**, as a document does: Save, Don't Save or Cancel
  (where the session may not save, only whether to discard). The cover cannot be swiped away
  while there is something to save.

Over a server too old to draw a copy for a port, the cover gives way to the server's
designer in a sheet, as before.

**Not there yet on iOS**: the platform's undo manager itself. Undo and Redo are the bar's
buttons and keys, not the scene's `UndoManager`, so shaking the phone or a three-finger swipe
does nothing. The rest of the Mac's *Not there yet* is missing here too.

Tested: `DesignerScreenTests` (in the Mac's test run, where the view is drawn too: its bar
from the command table, a phone's placements, the request to a model showing the models and
sending the one chosen, the outline's rows and where a drop on each goes, the screen drawn
whole) and `DesignerWindowTests`' `testTheViewMenuHoldsTheCommandTables`; in Clojure
`the-menu-bar-holds-what-a-platform-has-no-item-of-its-own-for`; the iOS apps' simulator
builds. It has not yet been used on a device.

## What a device may do

A control for what a session may not do is not drawn, so a Mac paired with `read,annotate`
looked as if it had no designer (the author's instruction, the same work). The apps now say it: the
Mac's Settings has **Permissions**, and iOS has *Permissions…* in the menu that holds *Change
Wiki…* (`PermissionsView`, WikiKit). What is allowed is listed, then what is not, each with
the command the operator runs on the server to copy: `bin/wiki device modify <its name> --allow
+design`, or `bin/wiki cap mint --allow …` for a connection with a token over HTTP. It names
no secret.

- **The list is the server's**: `GET /api/session` answers, beside `ops`, `operations` (those a
  person meets in an app, each in words and whether it is held: `wiki.cap/in-an-app`) and
  `device`, what a paired device is called. Over a server older than that only what is held is
  listed.
- **What it is given meanwhile is taken up without a relaunch**: the server asks the device's
  present token of every request, but a tree already drawn says what the session might do then.
  On coming to the front a window asks `/api/session` again and, only where the operations
  differ from the drawn table's, draws its frame and what it shows again
  (`Session.renewOperations`).

Tested: `what-draws-nothing-can-be-seen-on-the-canvas` and `over-iroh-read-is-granted-explicitly`
in Clojure; `DesignerWindowTests`, `PermittedTests` and WikiKit's `PermissionsTests` in Swift.

## The outbox

A write made while the server is away is kept and sent when it is there (the author's instruction). What
it must hold to is `spec/sync/SyncWrites.tla` ([[sync-spec]], "Offline writes"), and its real
runs are checked against that.

- **The outbox is the core's**: `co.fwoar.moldable.outbox`, a pure function of the outbox and a
  step (`outboxStep`), which answers what to keep, what request to carry and what to say. A port
  keeps a text and carries requests; the steps are in `libs/moldable-native/README.md`. The
  wiki's writes are described as data in `wiki.write-effects` (a route, a body, what is laid over
  the copy), and the browser sends the same ones.
- **A write carries an id made on the device** (`Write-Id`), and the server answers what became
  of it (`Write-Outcome`: `applied`, `conflict` with the value it holds, `refused`). It is sent
  again under that id until it is answered. `wiki.writes` keeps the outcome with the write in one
  durable step and answers a write sent again from that; what a crash left half done is carried
  through, or cleared, when the server starts.
- **A write is judged by the pairing it was sent under.** The server names the pairing in force on
  every answer to a paired device (`Write-Pairing`: a name, no token) and the device says it on
  each write. One sent under a pairing since ended is refused however late it arrives.
- **What waits is shown**: the device draws its copy with its own writes laid over it, and the
  UI `outbox` lists what waits and what was not made. A write not applied is a **draft** there,
  with why, to be made again or let go of.
- **A draft that conflicted is settled from a view of the differences**
  (the author's instruction, the author's instruction). Its card (`outbox-conflict`) shows how the device
  changed the text both began from and how the server's was changed, what was taken out struck
  and what was put in underlined, and says whether the two fit together. **Put together…**
  opens a sheet (`outbox-settle`) whose field begins with both changes in one text: lines both
  put in at one place are both there, and where both changed the same words the device's
  stand there, and the sheet names them. What the field
  holds is what is sent, over what the server was said to hold: a third change made meanwhile
  is another conflict, settled from there. **Send mine instead** replaces the server's text,
  and **Keep the server's** discards the draft. Nothing is sent that was not shown.
  The comparison is `co.fwoar.moldable.differing` (by lines, and within them by words) and
  what is settled is `co.fwoar.moldable.outbox/reconciling`: the port only draws. A refusal, a
  ticket's move and a number have no two texts; their card (`outbox-unmade`) says what was
  asked and why it was not made.
- **A page's save that conflicts is told the page as it is now** (`"current"`, its time, and
  `"currently"`, its text), where the request may read it, and as it is when the answer is
  given: the record of writes keeps no page. Without it a save sent again was made over the
  same old time and conflicted for ever.
- **A write applied stays laid over the copy until the copy has it.** `/api/sync` says
  `Graph-Behind` where the server's graph has not been built since its last write; the device
  then keeps its applied writes laid and brings the copy along again after a while.
- **A page is not saved over the device's own unsent change to it**: such a save is declined and
  it is said why (the command is not yet drawn disabled beforehand).
- **What is not queued**: an upload, a share's link (shown once), a UI saved from the designer.
  They need the server.

## Open questions

Both questions filed in the [[review-queue]] are answered. Where the wiki's app target lives
(review:189dd8c5): a separate place, not `libs/wiki/apple/` (the author's instruction) — `libs/wiki-apple/`
(the author's instruction; moved in `ticket:fce914cc`). Whether the host's Iroh endpoint is a
sidecar or runs in the JVM (review:23abd508): inside the server, without dumbpipe
(the author's instruction) — as it was built. How much offline the first iOS version promises (review:9c230326) was
answered (the author's instruction): reading offline, with no
outbox; the outbox came later ("The outbox", above).

## Sources

- the author's instruction — the Iroh documentation captured: iroh-swift-tutorial,
  iroh-ffi-readme, iroh-ffi-kotlin-readme, irohlib-on-swift-package-index,
  iroh-maven-artifact, dumbpipe-homepage, dumbpipe-readme.
- [[moldable-ui]], [[clojure-backend]], [[share-edge-mirror]], [[viewer]],
  clim-js-spec-mapping, clim-gadgets — the existing renderer, capabilities, the
  browser-side renderer, the tunnel conventions, and the CLIM terms this plan builds on.
- the author's instruction (the operator: a TLA+ specification of the offline sync before it is built — [[sync-spec]])
- `test/wiki/markdown_bench.clj`, `test/native/markdown-bench.mjs` (the Markdown benchmark)
- [[facts#f9185601]] (this documentation came with the tool)
