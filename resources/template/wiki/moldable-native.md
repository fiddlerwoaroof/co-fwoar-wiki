# Moldable native

**Status: plan, 2026-12-02; revised the same day to CLIM's vocabulary and to the captured
Iroh documentation. Phase 1 begun the same day (the author's instruction): the pane tree is built
and served (see [[moldable-ui]]). Then (the author's instruction) `libs/moldable-native` was made, with
the core compiled for a JavaScript engine and the conformance tests: the core's pane trees
equal the server's for the framework's documents, and the browser's equal the server's for
all of this knowledge base's. Then (the author's instruction) the framework's region, input, menu,
inspector and columns were given native panes. Then (the author's instruction) phase 2 was built: the
`MoldableKit` Swift package, with the SwiftUI port drawing the framework's UIs on the Mac
over HTTP. Then (the author's instruction) phase 3: the Mac app copies a server's graph, components and
UIs and reads them offline, and answers the documents' tested translators on the device.
Then (the author's instruction) phase 4 was begun: the port on iOS, with phone layouts, and the generic
iOS app; and finished (the author's instruction) with Markdown drawn natively and the wiki's own app,
for the Mac and iOS. Then (the author's instruction) phase 5 was begun: the server's side of Iroh —
HTTP over an in-JVM endpoint, the `endpoint` and `once` caveats, the device registry and
pairing; and continued (the author's instruction) with the apps' side: MoldableIroh, the device's key
in the Keychain, and pairing by scanning the code. Next: a run against the operator's own
server.** The plan covers a native iOS app for the wiki, and a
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
  - **A value is asked for in a sheet of all the command's arguments**, as the browser asks
    (the author's instruction). The core's `run` answers `"asking"` when a value (type `any`) is lacking, or
    the command always asks (`:sheet`), and it has not been asked yet. The answer lists
    every argument with what the command already has for it.
    - The session (`Session.asking`) shows the view that `:accepts` the command. It comes
      from the server (`/api/ui-accept?format=panes`), or is drawn by the core over the copy
      of the graph when the server cannot be reached (`acceptPanes`). Where no view
      accepts it, the sheet has a field for each argument.
    - The view's `:field` and `:menu` are gadgets that hold their own value: what is typed
      or chosen is kept in `Session.live` under the gadget's live name.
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
- **Fallback, no code:** `dumbpipe listen-tcp --host localhost:<port>` forwards every Iroh
  connection to the server's local port and prints a ticket (dumbpipe,
  dumbpipe-readme). This is enough for a first prototype. It gives no endpoint id to check
  against a token, so it suits the prototype only.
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
  narrower token (for example `read annotate reply`, never `design` or `edit` unless the
  operator says so) into the registry, and marks the pairing token used. A route without a QR
  code: the phone shows its id, and the operator approves it with
  `wiki device add <id> --allow …`.
- **The keys are the credentials now.** The phone keeps its secret key in the Keychain with a
  `…ThisDeviceOnly` accessibility, so the key is not carried into backups or onto another
  device; a Face ID gate can be added on top. The server keeps its own key in `.wiki-iroh`
  (a secret: with it, anyone could pose as the server to paired phones), so its ticket stays
  valid across restarts.
- **Never authorize through a forwarded pipe.** `dumbpipe listen-tcp` hands the server an
  ordinary loopback connection, so the device's identity is lost on the way. The server trusts
  a loopback peer only for the client address it logs, not for authority, but the anonymous
  capability is `read` by default, so anyone holding a dumbpipe ticket could read the whole
  wiki. A dumbpipe prototype runs with `--anonymous none` and a token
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
| `:stack` `:row` `:section` | `VStack`, a wrapping layout honouring `:ratio` and `:align`, `GroupBox` |
| `:heading` `:text` `:stat` `:value` | `Text` with dynamic type; a ✕ button for `:value` |
| `:table` | SwiftUI `Table` (sortable) on macOS and wide iPad, a list of rows on a phone; long results paged with the `offset` that `render` already takes |
| `:list` `:choose` | `List`, `Picker` / `Menu` |
| `:timeline` | Swift Charts |
| `:tree` | `OutlineGroup` |
| `:graph` | `Canvas` with a small force layout (or a library such as Grape) |
| `:inspector` | a tab per view (`TabView` / segmented control) |
| `:columns` | `NavigationSplitView` on Mac and iPad; a `NavigationStack` push on a phone |
| `:input` `:field` `:button` `:reply` `:menu` | `TextField`, `Button`, `TextEditor`, `Menu` |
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
  needs. With no connection it is queued in an outbox and shown as pending.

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
  footnotes. LaTeX is drawn with a native math view or a KaTeX island.
- It sets the shell: `ui/shell.edn`'s route table decides which address shows what, so a deep
  link (`wiki://<ref>`) goes through the same `co.fwoar.moldable.routes` as the browser does.

It lives in `libs/wiki/apple/` (the program is the wiki library, and its app is part of the
program). A knowledge base's own look stays a theme; nothing of this knowledge base goes in
the app.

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
5. **Iroh.** Use `dumbpipe listen-tcp` for a first prototype. Then the in-JVM endpoint with
   `computer.iroh:iroh`, the device registry with the `endpoint` caveat, and pairing by a single-use token in a QR code. The plain HTTPS transport
   stays.
6. **Writing back.** Add reply, annotate (selection in native Markdown → a stand-off anchor)
   and upload to the ingest queue from the share sheet, with the outbox for offline.
7. **Later, if wanted:** the AppKit port and a native designer on macOS (it changes documents
   only through commands, so a native designer issues the same `wiki.ui/edit` commands);
   `:graph` and `:timeline` done natively. Syncing documents and pages by iroh-blobs instead
   of HTTP caching would need Rust of our own, because iroh-ffi leaves `iroh-blobs` and
   `iroh-docs` out (iroh-ffi-readme).

### Parity with the web viewer on macOS

The current aim (the author's instruction) is for the Mac app to do what the web viewer does, in this
order:

1. **Navigation as the browser's** — *done:* the session keeps the address shown and a
   history of addresses to go back and forward in (⌘[ ⌘]); a command run anywhere is shown at
   the address the route table gives it (\`co.fwoar.moldable-native.loop/executed\`, as the
   browser's \`route/executed!\`); a link to a place on the page (\`#id\`) scrolls without
   running anything, and scrolls again when followed again; only the latest redraw's answer
   is shown; the shell is the session's to load (\`loadFrame\`: kept for offline, drawn from
   the copy when the server is down, tried again on the next link); the sidebar's chosen row
   is the one whose address is shown. Settings' token reconnects the window, and
   \`WIKI_TOKEN\` is only for the wiki the app was started with.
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
    threads, one HTTP/1.1 request per bidirectional stream on ALPN `moldable/http/1`, handed
    to a Ring handler — and `request`, the client. A request is given the endpoint the
    connection proved under `:co.fwoar.moldable/endpoint`, a key no header can set; whatever
    `Authorization` and `Cookie` the client sent are dropped, and a paired device's token from
    the registry put in their place. `id-ticket` makes a ticket from an id alone, with no
    endpoint bound.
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
    (owner-only, like the key); `wiki device list|add|remove`; `wiki pair`, a QR code in the
    terminal holding the server's ticket and a pairing token (`allow pair`, `once`, ten
    minutes, `mode device <ops>`); and `POST /api/pair`, operation `pair` spent, which revokes
    the pairing token and mints the device's token (`allow <ops>`, `endpoint <id>`) into the
    registry — the device is never sent it. A device is given `read,annotate` unless the
    operator says otherwise, and never `pair`.
  - Not yet: a run against the operator's own server.
  - The dumbpipe prototype needs no code: `wiki serve --anonymous none`, a token, and
    `dumbpipe listen-tcp --host localhost:8788`, which the operator starts.

- **The frame, natively** (the author's instruction: on the Mac the wiki's app showed a page as the
  `page` UI alone — its regions one after another under the document's title, its
  behaviours as empty boxes, and no sidebar):
  - `:el` and `:links` have panes (their props say everything), and so do the wiki's
    `:wordmark`, `:search-box` and `:catalog-drawers` (its drawers and their pages);
    `:catalog-toggle` and `:doc-actions` have empty ones (the browser's narrow window,
    the browser's script). So the shell's pane tree is native: before, each `:el` was one
    HTML island, the catalog among them.
  - `PaneTree.placing` (MoldableCore) puts a UI's regions in the frame's empty elements by
    id, as the browser does; a hidden place that is filled is shown; a UI with no regions
    fills the place named (the wiki: `article`).
  - The port draws nothing for a behaviour (it asks a browser script for what it adds;
    there is none) or for an island with no text. `FramedView` draws the frame's `aside`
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
    pointer too. `/ui` shows the gallery of the wiki's UIs natively (`Session.present`, a
    tree the application makes); `/graph` was opened in the browser at first, and is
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
  - Then (the author's instruction: a click on one row of the catalog opened the row two below it):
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
    makes it a bundle with \`swift.sh bundle\` (\`.build/app/Wiki.app\`, \`Moldable.app\`: the
    release binary, its resource bundles in \`Contents/Resources\`, an \`Info.plist\`, an ad
    hoc signature unless \`$SIGN_IDENTITY\` names one). Opened from the Finder it has no
    environment, so the wiki's app has Settings (⌘,): the wiki it reads (an address, or a
    server's Iroh ticket or id, kept in the user defaults as \`server\`, as the iOS app keeps
    it), a server's token (the Keychain), and, over Iroh, this Mac's endpoint id and pairing
    by the pasted code; the window reconnects when the wiki changes. \`WIKI_SERVER\` or an
    argument still comes first.
  - **Lint, format, language server** (the author's instruction): layout is swift-format's and the rest
    swiftlint's, each library configured in its own \`.swift-format\` and \`.swiftlint.yml\`
    (140 columns; short names allowed; a lossy \`String(decoding:as:)\` meant), run over both
    with \`scripts/swift-lint.sh\` (\`--fix\` formats first). The development shell
    (\`flake.nix\`) offers \`swiftlint\` (nixpkgs'), and Xcode's \`swift-format\` and
    \`sourcekit-lsp\` through wrappers that clear the shell's SDK variables — under them
    Xcode's tools are not found, which is why Claude Code's swift-lsp plugin had no server.
    The language server answers from the repository's root, across the packages.
  - **The rail** is what the shell marks complementary (`role="complementary"` on the
    `#rail` element of `ui/shell.edn`, which the browser reads as a landmark too).
    `FramedView` draws it as the window's inspector, beside the page, once something is
    placed in it (`FramedView.complementary`), and the toolbar's *On this page* button shows
    and hides it. The wiki's rail components carry their rows as data (`:pane` in
    `wiki.ui`): `contents` its headings, each with `["scroll-to" id]`, and whether it
    follows the reading; `note-index` and `margin-notes` the notes, each with its command
    (`focus-note`, `note-mark`) and a note's text as a Markdown document; `backlinks` the
    citing pages as presentations. `WikiKit`'s `Rail.swift` draws them. A heading drawn
    reports where it is in the scroll, and `Session.reading` is the last one scrolled up to
    the top (the first, above them all), kept through a redraw and forgotten when something
    else is shown. `focus-note` points at `ann:<id>`, the note's card. The kicker (where the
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
    refused (the server's 409, said under the UI). `share-page` asks how far the link
    reaches (a menu), until when and a note, posts `/api/share`, and copies the link.
    *Upload for Ingest* chooses files (`fileImporter`), reads them at once and holds them,
    and runs `upload-files` with their names: a sheet asks a name and a note, then each
    file is sent as it is (`Transport.upload`, `/api/ingest-file`) and the batch filed
    (`/api/ingest`).
  - **Ask** (step 5, `WikiKit/Ask.swift`). The toolbar's *Ask* (⌘K) runs `ask-model`, whose
    sheet shows the question and the models (`ask-model-values.edn`): nothing is asked of a
    model before the person has seen them and one is chosen. *Refine Page…* runs
    `refine-current`, which issues `refine-page` (its sheet: the model, a focus); its effect
    reads the page's source and hands it to the model as a draft to improve. The question
    goes to `POST /api/ask` through `Transport.stream`: Server-Sent Events, read as they
    arrive (`HTTPExchange.lines` — URLSession streams; a carrier that cannot, Iroh's,
    hands the lines over whole at the end). An `AskRun` keeps what has come in — the model,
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
    the value between them) or a table. `/graph` opens it empty, with the examples.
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
    images, notes (numbered, a tap scrolls to the note). Math is drawn as its TeX, in a
    code face, until there is a native drawing of it. A node of an application's dialect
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
- **The wiki's app** (`libs/wiki/apple/`, as the plan placed it — still an open question,
  review:189dd8c5):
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
    this session did not start one), and offline — a wiki document drawn on the device
    needs the wiki's components and pages' texts in the core.
  - It names MoldableKit by path, beside it here; a package split out must name another by
    a repository whose root holds its `Package.swift`, to be settled when the libraries
    are split.
- **The wiki's own documents** use the wiki's components, which the core does not have, so
  their conformance is checked in the browser: `wiki.ui.local/panes` (`uiLocalPanes`) makes
  each document's pane tree, and `test/ui/run.sh` requires it to equal the server's for
  all 29.

## Open questions

These are filed in the [[review-queue]]: where the wiki's app target lives
(review:189dd8c5); whether the host's Iroh endpoint is a sidecar or runs in the JVM
(review:23abd508; the captured docs now show the JVM binding is official, and the plan
recommends it); and how much offline the first iOS version promises (review:9c230326).

## Sources

- the author's instruction — the Iroh documentation captured: iroh-swift-tutorial,
  iroh-ffi-readme, iroh-ffi-kotlin-readme, irohlib-on-swift-package-index,
  iroh-maven-artifact, dumbpipe-homepage, dumbpipe-readme.
- [[moldable-ui]], [[clojure-backend]], [[share-edge-mirror]], [[viewer]],
  clim-js-spec-mapping, clim-gadgets — the existing renderer, capabilities, the
  browser-side renderer, the tunnel conventions, and the CLIM terms this plan builds on.
- [[facts#701fb83b]] (this documentation came with the tool)
