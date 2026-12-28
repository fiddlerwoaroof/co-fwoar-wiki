# Wiki Viewer

The wiki's reading interface: a static single-page app in `viewer/`, served by
`bin/wiki serve` behind the `./serve.sh [port]` entrypoint (default port 8788). It renders
the live repo content directly — there is no build step (except the compiled `ui.js`; see
*Moldable UIs*) and no duplicated state. Its wordmark
calls it "a personal memex," after Vannevar Bush's device (see memex).

## URLs

Client-side and server-side routing match, so every URL is bookmarkable, shareable, and
survives reload. `/viewer/` never appears in URLs, and URL namespaces are identical to
wikilink namespaces — resolution depends only on the namespace, consistently in all contexts:

- `/` — the [[index]] (catalog, also rendered as the sidebar)
- `/log` — the operations [[log]]
- `/facts` — a log view of the facts, a month at a time (`/facts:2026-12`; `/log` likewise — [[command-reference]], the author's instruction), each fact shown with its citable `[[facts#<id>]]` reference;
  `/facts#<id>` scrolls to and flashes that fact
- `/graph` — the Datalog explorer over the [[graph-store]], the UI document `graph`
  (`libs/wiki/resources/wiki/ui/graph.edn`; the route table's row `["/graph" "show-ui" {:name
  "graph"}]`): query editor, example queries, the schema and the health report folded beneath,
  sortable table / force-graph / timeline / tree views, what the graph says of an entity
  clicked; state lives in the URL (`/graph?q=…&in==[…]&view=graph`, `?preset=…`, `?ent=…`,
  `?health=1`) the author's instruction
- `/<ref>` — a wiki page, e.g. `/fundamental-attribution-error`
- `/wp:Slug` — a Wikipedia page, e.g. `/wp:Abelian_group`; and the other federated wikis
  `/rldev:ADOM` (RogueBasin), `/osdev:Getting_Started` (OSDev), `/lm:Authors/Boethius`
  (Logic Museum; subpage slugs nest)
- `/source:<name>` — an extracted source, e.g. `/source:Repenning-Sterman_CMR_su01_.txt`,
  rendered with its `--- page N ---` markers as page headings (`.md` sources render as markdown,
  footnotes included). Sources may nest in folders, e.g. a work split by chapter as
  `/source:De_Anima/Book02-Chapter01.md`. A path without a file extension, including bare
  `/source:`, is a **folder index page**: a listing via `/api/source-ls/<path>`, subfolders first,
  with breadcrumbs, the same way `raw:` directories render. Nested source files carry the same
  breadcrumbs back to their folder the author's instruction.
- `/raw:<path>` — a raw/ document or directory, with structured (nested) paths, e.g.
  `/raw:alb-de-predicamentis/tr01-cap01.md`. Files render by type: PDFs in an iframe that
  delegates to the browser's own PDF viewer, HTML in a sandboxed iframe, markdown rendered,
  anything else as preformatted text. Directories render as listings (via `/api/raw-ls/<path>`)
  and every view carries breadcrumbs linking each ancestor directory. Text and markdown raw
  files are editable (see *Editing*) and annotatable (see *Annotations*); the *operator*
  drives both; with uploads at `/ui/ingest` (the [[ingest-queue]], which adds files and never
  replaces one) they are the only paths by which raw/ changes through the viewer — the agent
  still never writes to raw/.
- `/ann:<id>` — an annotation link. It resolves via the boot catalog (`catalog.json`: the
  annotation doc's anchor-page field) to the page the annotation is anchored to, then opens
  `/<ref>#ann:<id>`.

The server resolves real files first: viewer assets at the root, then **a file of the
knowledge base that a namespace's ref designates** (`/wiki/<ref>.md`, `/raw/…`,
`/sources/…`), as a read of that ref — and no other file: `graph/db.json`,
`search-index.json` and the rest have no address ([[clojure-backend]], "Every address is a
row of one table"; `ticket:9adb8810`). Namespaced or extensionless paths fall back to
the SPA, which routes by pathname (a file-looking path that doesn't exist gets an honest
404). In-app navigation uses pushState against the same paths.

## Rendering

- Markdown pages render with **marked** (vendored), extended with a custom inline tokenizer
  for our wikilink conventions: local refs (`[[ref]]`, `[[ref|label]]`), namespaced refs
  (`[[wp:slug]]`, `[[source:name]]`, `[[raw:path]]`, `[[ann:id]]`), annotation span markers
  (`[[<ann:id]] ... [[>ann:id]]`), and special refs (`[[index]]`, `[[log]]`, `[[facts]]`).
  **The index is always at `/index`** (its nav link and `[[index]]` go there); `/` is home — the
  index in the wiki itself, but in a share the page that was shared (the author's instruction,
  [[share-edge-mirror]]).
  Links to pages that don't exist yet render in a distinct "missing" style.
- **A text that is no page has a dialect of its own** (`wiki.markdown.wiki/text-dialect`;
  the author's instruction, `ticket:d28c2e40`): a ticket's detail and outcome, a review item's
  question and detail, a fact, the log, an answer. It is the wiki's dialect with two
  differences. An object named by its **bare ref** — `ticket:`, `facts#` or `review:` and the
  eight hexadecimal digits of its id — is the link `[[…]]` would be, saying what was written;
  not in a code span, in a link's text, or as part of a word, a path or an address. Only
  these three, since their names are ids of one fixed form that nothing else reads as. And
  **raw HTML is text**: `facts#<id>` written in a ticket means those characters, and a tag
  is never an element. Wiki pages keep the page dialect: with bare refs on, 13 pages would
  have gained 151 links, and the graph, which reads a page's links in the same dialect,
  as many relations.
- Federated pages (`wp:`, `rldev:`, `osdev:`, `lm:`) store raw wikitext cached locally and are
  parsed server-side into Markdown by `wiki.wikitext` (`wikitext/markdown`) with stand-off
  annotations anchored via `wiki.standoff`, arriving whole with `:sections`, ordered `:notes`,
  and pane-tree parity without loading `wtf_wikipedia` in the browser (the author's instruction).
- Markdown `[^n]` **footnotes** render via the vendored **marked-footnote** plugin (refs become
  superscript links, definitions collect into a `<section class="footnotes">`). This works for
  every markdown-rendered view — wiki pages, source `.md` extractions, and `raw:` markdown alike
  (source `.md` is parsed in a single pass so footnotes resolve across page-break markers).
  Clicking a ref/backref scrolls to it in place rather than navigating (see *Fragment scrolling*
  below).
- **LaTeX math**: `$…$` is inline math and `$$…$$`, alone in its block, a displayed equation.
  KaTeX renders it as **MathML**, which the browser draws itself, so there is no stylesheet and no
  fonts to ship. KaTeX is an npm dependency (`pnpm`) compiled into `libs/wiki/resources/viewer/ui.js` by shadow-cljs —
  not a vendored script — and the syntax is a `marked` extension written in ClojureScript
  (`libs/wiki/src/wiki/ui/math.cljs`), installed when `ui.js` loads (after marked, before `app.js`). It
  therefore works in every Markdown view: pages, sources, facts, notes, previews, answers.
  (the author's instruction, the author's instruction)
  - A dollar sign is also money, so the inline form follows pandoc's rule: the opening `$` does
    not follow a letter or digit and is followed by a non-space; the closing `$` follows a
    non-space and is not followed by a letter or digit. "\$5 and \$10" and "US\$5" stay text, and a
    code span is never math.
  - An error in the TeX shows the source in red with the message as its tooltip.
  - Browsers no longer draw MathML's `mathvariant`, which KaTeX writes for `\mathbb{R}` and
    `\mathbf{1}`; the extension replaces such a letter with its Unicode character (ℝ, 𝟏).
  - The server's own rendering (`wiki.render`: what a crawler or a reader without scripts gets)
    leaves the TeX as written. (the author's instruction)
- **How wide the text runs is the document's, not the stylesheet's** (the author's instruction,
  the author's instruction). The main column (`#main`) is a grid of the reading column, which
  takes what the rail leaves, and the rail; a page's document (`page.edn`, and the
  source, document, federated, folder and frame views) sets its article and backlinks
  in a `:measure {:width "56rem"}`, whose rule is in `/measures.css`, a stylesheet the
  server makes from the UI documents ([[moldable-ui]]). A UI that fills none of a page's
  places arrives whole in the article (its `.ui-root` there), and then has the whole
  width: the rail and the margin are not shown.
- The **right rail** (`#rail`) is a sticky column holding two stacked panels — the section
  heading index and, under it, this page's note index. Each is a self-contained panel: a fixed
  `.rail-label` header (title, count, collapse button) over a `.rail-scroll` list that carries
  the `overflow-y`, so the label stays put while a long list scrolls under it, and each
  collapses independently (state persists while browsing). The rail shares grid-column 2 with
  the annotation margin: its panels **layer over** an ann-card (opaque background, higher
  z-index) instead of hiding whenever a page carries margin notes, and an ann-card is nudged
  right so a sliver still shows past the rail's edge, popping to the front on hover. The rail
  itself is transparent and click-through, so a card also shows through the gap between panels.
  On narrow screens, where the right rail collapses into the flow, the whole rail is hidden.
  - The **section heading index** ("On this page"): after each render the `h2`/`h3` headings of
    the article are collected into `#toc` (ids are assigned and de-duplicated there, so anchors
    are reliable regardless of render path), with the current section highlighted on scroll and
    clicking an entry scrolling to it. It appears only when a page has at least two headings.
    The highlighted entry is kept in sight in the index's own `.rail-scroll`, by as little as
    shows it and never by scrolling the page (the list says `data-keep-in-view`;
    `co.fwoar.moldable.live/keep-in-view!`; the author's instruction).
  - The **note index** ("Notes") lists this page's annotations and highlights, one row per
    margin card and in the same order (orphans first, then marks in article order). It is
    derived from the cards themselves (`buildAnnIndex()`), so it inherits their kind — 🖌 for a
    highlight, ✎ for an annotation, ⚠ for an orphaned stand-off quote — and labels each row with
    the *marked text* (clamped to two lines), since a highlight's note is usually blank; an
    orphan, having no mark, falls back to its note body. Clicking a row activates and scrolls to
    the mark and flashes its card (`focusAnnotation()`, shared with `#ann:<id>` deep links) —
    the cards sit behind the rail, so on a long page this is how you reach them.
- **Pages are shown by the page view** (the author's instruction: "let's now switch the view=page
  setting to default on"). The viewer was rebuilt out of UI-framework components
  ([[moldable-ui]]) under the operator's rule that nothing about using the wiki changes: "The
  goal of this exercise was to create the components etc. necessary to create the original wiki
  in the UI framework, not to change the interaction of the original wiki"
  (the author's instruction); a page drawn that way "should behave exactly like it used to", and
  arrive whole in the server's first render, "not flash in via a fetch" (the author's instruction).
  - Every kind of page — wiki pages, sources, raw files, folders, federated pages, the index,
    the log, the facts — and search results, the Ask view and the sidebar catalog are drawn by
    components, the server sending the page whole.
  - **The hand-written drawing is gone** (the author's instruction: "Clean it up", after
    the author's instruction, the author's instruction, the author's instruction). It went in four steps: the Ask
    view, refine setup and filing an answer (reachable from neither view); share links onto
    the page views ([[share-edge-mirror]]); a share's search results onto the search view,
    drawn in the browser; and last everything else — the page drawers for wiki pages,
    sources, raw files, folders, federated pages and the facts, the annotations and their
    margin layout, the heading index and its scroll spy, the note index, the selection
    toolbar's wiring, the backlinks, the catalog built from the index's text, and the
    `marked` set-up with its wikilink extension. `?view=classic` no longer means anything.
    `libs/wiki/resources/viewer/app.js` went from 2,611 lines to under 900 and **draws nothing**: it routes an
    address to `showPage` and runs the search box and the model picker (the page editor is
    `wiki.ui.edit`'s since `ticket:3a65e466`; `app.js` only imports its module) (federated
    wikitext is parsed on the server by `wiki.wikitext`, not hydrated by `app.js`). `marked` is no longer loaded by the
    viewer or vendored (it stays a dependency of `scripts/render_md.mjs`, the printable
    export's renderer; `markdown-check` compares the engine with commonmark-java, and the
    fuzzer with commonmark.js and micromark: [[command-reference]]); a link card is the view `ui/preview.edn` (see *Link previews*).
    What this page describes below of the notes, the rail and the selection toolbar is their
    behaviour, which the components and `wiki.ui.page` reproduce; where it names a function
    of `app.js`, that function is gone.
  - **Where there is nothing to draw** — no such page, a page this reader may not read, a
    file with no text (an image, an archive) — the viewer says the card is not found; for a
    raw file it adds a link to open the file itself. (The hand-written view showed such a
    file's bytes as text.)
  - **A reader of part of the graph gets the same views.** A capability that does not open
    the whole graph (an `ns` or `ref` caveat) used to fall back on the hand-written drawing,
    since a view needs the graph. Such a reader is now drawn the page from the graph **cut
    down to what its capability lets it read** (`wiki.server/reader-snapshot`,
    `wiki.share/readable-db`; cut once per token and snapshot): the page, its notes, and
    beside it only pages it may read. `GET /api/ui/<name>` answers such a reader the same
    way; the listing of UIs (`/api/ui`) still asks for the whole graph.
  - Briefly it was the default (the author's instruction): its layout differed from this viewer's
    (contents, notes and linked-from as sections in a side column; a note box in place of the
    selection toolbar), and the viewer fetched the drawing again on every load. Both were
    faults against the rule above, and the default was put back.
  - What must be reproduced exactly is, above all, what was designed with care here: "The
    old annotation and highlight behavior was carefully designed and must be replicated
    exactly. Same with the behavior of the contents and note panels on the right"
    (the author's instruction).
  - **Now**: the page view is this viewer's page, part for part — the article, the rail's
    heading index and note index, the margin's cards, "cited by", "in the graph" — each drawn by a component
    with the markup described on this page ([[moldable-ui]]). The server sends it whole in
    the first render, and the script adopts it: it draws nothing and asks for nothing.
  - Its behaviour is no longer this script's (the author's instruction): what is described above —
    folding, the section being read, the notes beside their marks, bringing a note to
    attention, editing in place, the trash, the selection toolbar and filing — is ported to
    `libs/wiki/src/wiki/ui/page.cljs` as selection/note-placement behaviours (`annotate-selection`,
    `note-placement`) while generic gadgets and presentation gestures across every region
    dispatch through `#shell`'s root command loop (`ticket:1bed7ee1`, the author's instruction). The browser tests run the same checks of that behaviour
    against both views. The heading index is fed by the Markdown block as a data source, and
    the section being read by an invisible scroll observer (the author's instruction).
  - Two things differ in the adopted page, each to keep it as this viewer has it: it opens at
    its top (the browser would otherwise put a reloaded page back where it was scrolled), and
    a card carries its note as written, so editing it needs no fetch.
  - **Sources and raw files of text have the view too** (`ui/source.edn`): the title and crumbs, the text
    (Markdown, or preformatted pages), the notes anchored by quotation marked by the server
    as it draws (`wiki.standoff`), the rail and the margin. The browser tests compare a
    source's whole article between the two views character for character. A native port is given the same notes
    marked in the Markdown document's tree (`wiki.standoff/anchor-doc`; [[moldable-native]], the author's instruction).
  - **Notes are placed again when the article's entrance animation ends**, in both views
    (the author's instruction). The animation holds the article's blocks 10px low; notes placed
    meanwhile — their texts at hand before it was over — used to stay that much under their
    marks.
  - **The entrance animation leaves nothing behind** (the author's instruction). It animates
    each block of the article from transparent and 10px low, and was filled `forwards`:
    its last frame stayed on the element for good, and with it a compositing layer as tall
    as the document. Safari paints such a layer tile by tile on the main thread as it
    scrolls, so a long page scrolled at five or six frames a second with almost no script
    running (two Web Inspector recordings: the time was all in compositing, in 512px
    tiles). It now fills `backwards` — the same motion, begun from a `from` keyframe —
    and when it ends the element is as the stylesheet has it. The full-window paper grain
    (`.grain`, blended with `multiply` over the page) was the first suspect; removing it
    from the frame did not cure the lag.
  - What the operator changed on purpose, with the mechanism of sheets
    ([[moldable-ui]]): refining a page asks its model and note in a sheet over the page,
    filing an answer asks the page's name in a sheet, and trashing a note confirms in one —
    where the hand-written view uses a setup panel, `prompt()` and `confirm()`.
- **Touch** (the author's instruction): nothing important is reached only by hover or a right click
  ([[moldable-ui]] has the rule for UIs). Link and footnote cards are for a mouse and do not
  open for a finger. A selection made with a finger offers the note and highlight buttons
  once it rests (the selection is watched, there being no mouse-up), placed under it, where
  the system's own menu is not. A margin note has an edit button (✎) beside its ✕, since a
  touch screen has no double click.
- **Fragment scrolling** — headings, footnote refs/defs, fact rows, or any other in-page id — is
  handled from one place, `scrollToLocationHash()`: content renders asynchronously after a route
  dispatches, so the browser's native one-shot on-load fragment scroll fires before the target
  exists, and every view re-checks `location.hash` once its DOM is in place instead of each
  re-implementing its own ad hoc logic. It takes an optional id-mapping (facts prefix their raw
  hash with `fact-`) and scroll style, and covers both a fresh load/reload *and* an in-app click
  (`onLinkClick` treats any same-document `#fragment` link this way, so a footnote or heading
  link scrolls instead of triggering a full re-render). `#ann:<id>` deep links are the one
  exception, handled by `setupAnnotations` instead, since they need to flash/activate both a
  mark and its margin card, not just scroll to one element.
- Every page shows **backlinks** ("cited by"), read from **`backlinks.json`** — a map
  (linked-to ref → the wiki refs that link to or cite it), which the server answers with a
  Datalog query over the [[graph-store]]'s `:node/links-to` and `:node/cites`
  (`wiki.graph.derived`), so the client never scans page text. Annotations and the special
  files are not backlink sources; links inside code spans don't count, and targets are the
  canonical refs (`wp:Integer`, not `wp:integer`), so a federated page finds every page
  citing it however the link was spelled the author's instruction. This is what let boot stop prefetching the whole corpus (see *Performance*).
- A page's parts are presentations (the author's instruction; [[moldable-ui]]): its wiki links
  are the pages they name, its headings, code blocks, tables and links out are objects of
  their own types, and internal wiki components (`:folder`, `:raw-frame`, `:source-title`,
  `:search-results`, `:catalog-drawers`, `:note-index`, `:margin-notes`, `:backlinks`) as well as
  ego and Datalog force-graph nodes (`client/listen!`, `client/node-click!`) emit typed entity
  presentations (`data-pt`, `data-pobj`, `data-eid`, `data-pisa`); `Alt-click` / `describe` opens
  the built-in `describe.edn` sheet filtered by `:attr/sensitive` (the author's instruction). The command loop's single root listener is mounted once on `#shell` (`client/hear!`, with nested `[data-ui-listening]` ownership and `.ud-designing` inertness so inner standalone UIs and the designer do not double-fire), so gadgets and presentations across `#article`, `#toc`, `#ann-index`, `#margin-notes`, `#backlinks`, `#graph-panel`, `#doc-actions`, and `.stacks` (`#search`, `.search-modes`, `#catalog-toggle`, `#catalog`, `#ask-model`) act through one command loop without parallel CSS allowlists, while shell place transitions reconcile in place via `dom/draw!` (`draw-places!`, `:lost`, `:colophon`, `:model-registry` feeding `:search-box`). A click that selects text
  (a double click, a drag, a click leaving text selected) is never taken for a gesture,
  and the link under it is not followed (the author's instruction).
- On a direct / clean-URL hit the server renders a wiki page's markdown into `#article`
  server-side — **SSR-lite** (`bin/wiki render-page`, `wiki.render`, with wikilink
  resolution) — so crawlers, `curl`, and no-JS readers get real prose; the client then
  re-renders `#article` authoritatively on load (progressive enhancement).

## A rebuild under way

**No request waits for a rebuild of the graph** (the author's instruction). After a write — a page
saved, a note filed, a ticket or a review item written from the browser or the command line, a
federated page fetched — the server rebuilds the graph and the search index in the background
(`wiki.server/reindex!`), which takes many seconds on a large knowledge base. A drawing asked
for meanwhile is made at once over the graph as it was, and its answer says so
(`"rebuilding": true`); `GET /api/rebuild` answers `{"pending": true|false}`, and `POST
/api/rebuild-events` is a stream that ends with the rebuild, its one Server-Sent Event
`{"type": "end", "rebuilt": …}` (the author's instruction, ticket:691155aa: a page follows, never
asks again). The browser (`wiki.ui.shell/watch-rebuild!`) follows it — after a write of its
own, after an answer that said one was under way, and once when a page arrives — and when
the rebuild has ended asks for what is showing again (`offer-again!`).

**What is shown is never drawn again by itself** (the operator: "if the current page update
async, it shouldn't reload automatically but should prompt the user to reload (discreet
"reload" note somewhere)", the author's instruction; `ticket:8813a3c2`). A page's new drawing is
compared, place by place, with what was last drawn there (`co.fwoar.moldable.dom/drawn-as?`:
the drawing, not the page a script or the reader has changed since); what to do with it is
the framework's to say, as it is a native port's (`co.fwoar.moldable.interact/underneath`):
the same drawing is left alone and nothing is said; another is kept aside, and a quiet note —
"This page has changed." and a **Reload** — appears in the frame's `changed` place, between
the kicker and the page, in the flow and over nothing (a `:place` of `ui/shell.edn`, hidden
while empty; `.changed-note` in `style.css`, finger-sized under `pointer: coarse`). The note's
words and the command are the framework's (`interact/changed-note`); its button is a gadget
naming the global table's `reload`, whose effect the shell gives (`reload!`): the drawing
kept aside is drawn where it stands, by its difference — nothing scrolled or revealed anew —
or, with none waiting, the page is asked for again and drawn so. A UI document is not asked
for again: it is said to have changed, and its reload draws it again by its difference
(`client/redraw!`) — unless it follows a source (`:follow`), which says it shows work going
on in the background: watched, not read, it is drawn again at once, and its followed views
are kept current meanwhile by their stream (the author's instruction, the author's instruction;
[[moldable-ui]], "Work going on: workflows and followed sources"). Until the reader reloads, nothing of what is shown changes, so what is
being typed or has been selected stays; a page whose source is being edited is left alone and
nothing is said. Going to another page or UI drops what was kept aside, and the note with it.

**What the reader wrote themself is drawn again whole** (the operator, asked whether a change
the reader made should wait behind the note: "A full reload is appropriate after an edit via
the form, but not an edit from another session or direct file modification",
the author's instruction). A write of the session's own — the editor's save (`wiki.ui.edit/save-page!`),
a note rewritten or a passage marked (`wiki.ui.page`'s writes), a ticket's or review item's
move, a list's command, a plan applied, a reply, an answer filed, and the framework's own
`change`, schema and fact commands (which tell the shell through the host's `:wrote!`) — is
held by what was shown when it was made (a page by its ref, a UI by its name;
`interact/wrote`, the shell's `written`), and the rebuild it began is followed. When that
rebuild ends, the writes held are let go of (`interact/rebuilt`, asked at every end, whether
one was under way or not), and what is shown, where a write was held for it, is told to
`interact/underneath` as the reader's own doing (`"own"`): drawn as it now is, whole, and no
note is shown. So what was just written shows first as the files have it (a page's text at
once), and what the graph adds to it (a note's place in the index, a backlink, a ticket's row
on the board) as soon as the rebuild lands. A change from another session, an agent or a file
edited on disk is still only noted; one that comes in the same rebuild as the reader's write
is drawn with it, as that rebuild is the one the write asked for. A refusal holds nothing. A native port does the same
([[moldable-native]], "Local first": WikiKit's `RebuildWatch` follows the stream, and
MoldableCore's `Session.askUnderneath` asks again and offers what changed). The files a rebuild writes (`graph/db.json`,
`graph/transactions.json`, `graph/meta.json`, `search-index.json`, `index.md`) are each
written beside and moved into place (`wiki.text/spit-whole!`), so a request never reads half
of one.

## Federated wikis

Several MediaWiki sites behave as **federated wikis**, lazily expanded as the operator browses:
`wp:` (Wikipedia), `rldev:` (RogueBasin), `osdev:` (the OSDev wiki), and `lm:` (the Logic
Museum). A page is read by its prefix: asked for by its address (`/wp:<slug>`, or the view the
viewer asks for when such a link is followed), a federated page comes from the cache,
`<dir>/<slug>.wikitext`, and one not yet cached is fetched from the wiki's `api.php` first, the
wikitext written with a `<slug>.json` metadata sidecar (nested directories for `lm:` subpages) —
for a request whose capability allows `fetch`, and only the page asked for, never one a drawing
merely mentions (`wiki.server/pull-through!`; the author's instruction). `GET /api/wiki/<wiki>/<slug>`
(`/api/wp/<slug>` the wp alias) gives the same page as JSON. The graph and the search index are rebuilt in the background after a fetch: the new page is searchable when that ends. Internal links inside a rendered article stay inside the
viewer, so browsing crawls more of each wiki into the local cache. All four are indexed and
embedded like the rest of the corpus; a new federated wiki is a `namespace` entity of the
graph, asserted by an LLM-layer transaction (see *Namespace registry* below), and nothing
else. A new knowledge base comes with none of them set up (the author's instruction). The LLM never auto-fetches these during
ingest (Wikipedia included) — only the operator's browsing, or an explicit request, expands the
caches. osdev is behind a Cloudflare challenge, so its server-side fetch needs a solved-in-browser
clearance cookie (`OSDEV_COOKIE`/`OSDEV_UA`; see `bin/wiki fetch-wiki`).

### Namespace registry

Every `[[ref]]`/URL namespace (`wp:`, `rldev:`, `osdev:`, `lm:`, `source:`, `raw:`, `ann:`, the
journals' months, each kind of entity's, plain wiki refs) is a record — name, prefix,
directory, suffix, `annotatable`, `standoff`, `federated`, (federated only) `api`/`page_url`/
`expand`, and `entities` for a kind's — and **the records are made, never kept in a file**
(`wiki.namespace-set`; the author's instruction, the author's instruction). There was a `namespaces.json`
at the root of the knowledge base, shared by the backend and the viewer; it is gone, and so is
the template's. The records come from three places, in the order a ref is matched against
them:

- **The federated wikis are the graph's.** Each is a `namespace` entity (`namespace:wp`, of
  the type `namespace`), its record its attributes (`:namespace/prefix`,
  `:namespace/directory`, `:namespace/suffix`, `:namespace/annotatable`,
  `:namespace/standoff`, `:namespace/federated`, `:namespace/api`, `:namespace/page-url`,
  `:namespace/expand`; the LLM layer). This knowledge base's four were asserted by the
  transaction `graph/llm/0520-federated-namespaces.json`, from facts recording each as the
  file had declared it (the author's instruction, the author's instruction, the author's instruction,
  the author's instruction). A new federated wiki is one more such transaction. Because what a ref
  names must be known before the rest of the graph is derived, they are read from the
  transactions themselves (`graph/llm/`, then the stage), in the order each was first
  asserted, a later retraction taking an attribute away — each file read once.
- **The program's own** (`wiki.namespace-set/program`): source, raw, ann, log, facts, and the
  wiki itself, last, with no prefix.
- **A namespace for each kind of entity** (the author's instruction): every type of
  `graph/types.json` that no other namespace names — `ticket:`, `review:`, `shared-list:`,
  `finding:`, `ingest:`, `frame:`, `wine:` … — with `entities` true: its refs are graph
  entities, name no file, and are shown at their own address (below). A new kind is a new
  type, and its addresses come with it.

A knowledge base that still has a `namespaces.json` of its own (one older than this, and every
commit of the history before it, which a store's replay reads: `wiki.graph.replay/namespaces-at`)
is read from it, the kinds of entity added.

Who has them:

- **JVM commands make them** (`wiki.namespaces/all`, remade when the types, the transaction
  files or the stage change), and `wiki.refs` (portable) works out what a ref means —
  `split-ref` / `resolve-rel` / `ref-for-path` — as pure functions of the list, for the server
  and the browser alike (the author's instruction). `wiki.namespaces` adds `slugify-ref`,
  `contiguous-quote-match?` and `markdown-file?` for the annotation machinery.
- **The server serves them** (`GET /namespaces.json`, under `read` as every GET; made on
  request, as the present is read): less every kind of entity that asks an operation the
  reader lacks (`wiki.restricted/needs`: without `share`, there are no shared lists to be told
  of). A share serves them the same way, less every such kind, and its mirror is given them
  with the share's other files ([[share-edge-mirror]]).
- **The browser** asks for them once at boot (`NS.init()` in
  `libs/wiki/resources/viewer/namespaces.js`, which merges in its per-namespace `href` /
  `filePath` / `label` / `exists`; `wiki.ui.shell` binds the records into
  `wiki.namespaces/*namespaces*`). `NS` is a script's `const`: a global name but **not a
  property of `window`**, so the ClojureScript reads it as `js/NS`. **The native apps** ask for
  them as for anything else and keep the set they were last given in their copy
  ([[moldable-native]]).
- `wiki.views` (portable) defines `describe-ref` — canonical `ref`, `kind`, `ns`, `rest`, `ui`
  (`shown-by`), `href`, `path`, `kicker`, `label`, fallback `title`, `annotatable` — called
  alike by `wiki.ui.shell` and by `WikiKit` via `wiki-core.js` (`ticket:5b983ddd`).

### An entity at its own address

A ref of a kind's namespace (`/ticket:c01fe636`, `/shared-list:<id>`, `/finding:…`) is shown
by the document `entity` (`shown-by`: `"entity"`): an `:object-view` of it, which draws the
first of the views found for its type — as the inspector orders them, by `:order`, then the
more specific type, then the tag — so a new view of a kind is one new file and nothing names a
type in code (the author's instruction). The "Open the page" command on a shared list went to
`/shared-list%3A…` and said *No card found*; it now draws the list's card. The graph it is drawn
from is the reader's (`reader-snapshot`: cut down by the reader's capability, less what
`wiki.restricted` keeps from it), so an entity the reader may not read is not there to draw,
and is answered as one that does not exist: the article is empty and the viewer says it is not
found. The native apps open the same addresses: the core says which document shows a ref, and
the framework's `object-view` is drawn natively.

### A colon in an address

**An address writes a ref's `:` as it is, never `%3A`** (the author's instruction):
`/ticket:4c33258d`, `/source:notes/a:b.txt`, `?path=ticket:4c33258d`. One portable function
writes an address's parts, `co.fwoar.moldable.routes/component` (encodeURIComponent, the
colon put back; `co.fwoar.moldable.platform/encode-component` is the per-side primitive under
it), and everything that builds an address from a ref goes through it: `wiki.views/href`
(and `url-encode`), the route table's encoding, the command loop's queries and links
(`co.fwoar.moldable.dom/enc`), the server's redirects, the edge Worker's requests to the
server; `namespaces.js` keeps the colon the same way, and the Swift ports' addresses
(`Session.exploreAddress`, the designer's) allow it. A colon is a character of a path's
segment, a query and a fragment (RFC 3986), and every address built here begins with `/`, so
none is read as a scheme. Reading one back still reads `%3A` as `:`, as old links have it.

## Annotations

Selecting text raises an *annotate* button; the note typed in (markdown, wikilinks allowed) is
saved as `annotations/<id>.md` via `POST /api/annotate`. Two anchoring schemes are chosen by
namespace:

- **Wiki pages — inline markers.** The selected span is wrapped with
  `[[<ann:id]] ... [[>ann:id]]` markers in the page source (the matcher tolerates inline
  markup inside the selection and refuses selections that would cut through a link).
- **`wp:`, `source:`, and text/markdown `raw:` pages — stand-off.** The target file is never
  mutated; the anchor (page ref + quote + occurrence) lives in the annotation's YAML
  frontmatter, and the viewer re-locates the quote in the rendered page at view time (a
  word-sequence match tolerant of markup drift), flagging "quote not found" rather than
  silently dropping it if the quote no longer matches. This is what makes raw/ annotatable
  without writing to it — e.g. translating passages of a raw Latin commentary as margin
  notes (the author's instruction). PDF and HTML raw files are *not* annotatable: they render in an
  iframe with no reachable text layer.

Creating one updates the page in place rather than reloading it: the client seeds its
in-memory caches with the new annotation's metadata and note body, then wraps the selection in
a mark the same way a stand-off anchor is placed at render time (word-sequence matching against
the live DOM, so it's correct whichever anchoring scheme the server chose) and rebuilds the
margin cards — falling back to a reload only if that local placement fails.

What the panel files is the command `annotate` (or `highlight`), and what a card's *file
it* sends is the command `note-rewrite` — the commands a native port runs from its sheets
— each with one effect, so the browser has no writing of a note of its own
(`ticket:3a65e466`, the author's instruction; [[moldable-ui]], *The browser writes by the
commands a port runs*). A refusal is said in the panel, or in a sheet over the page;
never with `alert()`.

Notes float in the right margin, approximately aligned with their annotated
text (collapsing into the flow on narrow screens). Annotated spans carry no inline highlight:
clicking a margin note highlights and scrolls to its span (the highlight persists until
another note is clicked), and clicking a span flashes its note. Double-clicking a note opens
it for editing in place: the rendered note stays in the card as a hidden text layer and the
textarea overlays a raw-text replica of it, so the editor fills the container and grows with
its content (the editing card also borrows width from the article gutter). Saving rewrites the
note body via `POST /api/edit-annotation` without touching the page markers and re-renders the
note in place; discard restores the original text layer. The ✕ on a note
moves the annotation to `trash/` and strips the
markers from the page (`POST /api/trash-annotation`). `[[ann:<id>]]` links, mainly useful
from pages other than the annotated page, and annotation search results open the annotated
page at `/<ref>#ann:<id>`, scrolled to the highlight, so annotations are always displayed with
the thing they annotate.

A second **🖌 highlight** button sits next to *annotate* on selection. It is the same
mechanism end to end — same file (`annotations/<id>.md`), same two anchoring schemes, same
margin-note UI — just tagged `kind: highlight` in the annotation's frontmatter (the `kind`
key is otherwise absent; an ordinary annotation's implicit kind is `"annotation"`). The only
functional difference is that a highlight's note is optional (an annotation still requires
one), and its margin card gets a brass border and a 🖌 mark before the label instead of the
default look — a purely cosmetic tag so highlights (verbatim passages worth marking, no
commentary) read as visually distinct from annotations (a note worth writing) at a glance. The
annotated span itself behaves identically either way (transparent until its card is clicked or
it's deep-linked). `bin/wiki bulk-highlight` files highlights in bulk from a `\n\n`-delimited
text — for each paragraph it hybrid-searches the whole corpus for the best-matching page,
locates the paragraph there (exact word-sequence match, falling back to a fuzzy difflib
alignment for wording that has drifted further than punctuation), and prompts for approval
before filing each one via the same `wiki.edit/create-annotation!` the viewer's buttons call.

## Editing

Editable pages — `wiki/`, `source:`, and text/markdown `raw:` — carry an *edit* affordance that
opens an in-page **CodeMirror 6** editor (vendored as native ESM under `libs/wiki/resources/viewer/vendor/cm/`). It
loads the page source with `GET /api/page-src?ref=<ref>` and saves with `POST /api/save-page`,
which writes the file and reindexes. A `base_mtime` captured at load guards against clobbering a
concurrent change (a mismatch returns 409). Because saving is **operator-driven**, the editor
may write to `raw/` — the one path by which raw/ changes through the viewer; the agent still
never edits raw/ directly.

Saving enforces the annotation invariants: on a wiki page the `[[<ann:id]] ... [[>ann:id]]`
marker pairs must stay balanced and reference real annotation files (or the save is rejected),
and stand-off cases surface as a warnings list. So that stand-off annotations stay visible and
editable in source, the editor **materializes** them as inline markers while editing and
**projects them back** to frontmatter anchors on save, leaving the underlying file unmutated.

The editor is opened, saved and left by `wiki.ui.edit` (ClojureScript; it was `app.js`'s
`enterEdit`, `saveEdit` and `cancelEdit`). *save* (the button, ⌘S) runs the command
`page-save` — the one a native port's sheet runs — with the page, what the editor holds
and what the source was read with; its one effect writes it. A refusal (the 409, markers
out of balance) is said in the editor's own line and the editor stays open; the warnings
of a save that went through are said in a sheet over the page shown again
(`ticket:3a65e466`, the author's instruction).

## Every command by name

The toolbar ends with **Commands** (`ticket:16b77f7a`, the author's instruction), on every
page and UI. (The toolbar is one bar across the top of the whole window, above the wordmark,
drawn as the designer's bar is and staying there as the page scrolls (the author's instruction) —
in the flow of the page, it lies over nothing — and holds the commands in force that name a
toolbar group: on a wiki page *Edit*, *Share* and *Refine* before it, on a UI document whatever
that document's own commands add. Nothing in it is written in the shell: [[moldable-ui]],
"The toolbar: the commands in force"; `ticket:35f4673b`, the author's instruction,
the author's instruction.) It opens the framework's palette ([[moldable-ui]]) — a sheet listing the
commands there are by what they do, with their names and keys, narrowed as a name is
typed — and the one chosen is run as its button or key would run it, what it lacks asked
for. Its chord is ⌘⇧P (Ctrl+Shift+P elsewhere), heard on a page too. A command that
wants an object — *Inspect*, *Describe* — is offered the one last pointed at (a link
followed is the page pointed at) in the line that says what is wanted, which a page now
shows as a UI does. The palette lists only what can be run where one is: a command
that is not enabled (*Edit this page* on the index, or for a reader who may not edit)
is left out, by the one predicate the toolbar's items are shown by ([[moldable-ui]],
"When a command is enabled").

## Keys that page through what is read

**Home, End, Page Up and Page Down are commands** (the author's instruction): `scroll-top`,
`scroll-bottom`, `scroll-page-up` and `scroll-page-down`, in the table of the main column
(`:main` in `ui/shell.edn`, which `:page` inherits, so whatever is shown there has them),
each a `:key` naming the key as `KeyboardEvent.key` does and doing the framework's
`[:scroll where]`. They are heard by the one command loop as every key is, and so not while
something is typed into: a key pressed in a field stays the field's. On a page, where no
UI's keys are otherwise heard, the loop hears these four as it hears the palette's chord:
from the table in force (`co.fwoar.moldable.client`'s document listener). In the browser the
effect scrolls the document — the main column is its scroll — to the top, the end, or seven
eighths of a window up or down, as the browser's own paging goes; a native port moves its
main scroll view ([[moldable-native]]).

## Refining a page

Every wiki page carries a **⟳ refine** button (in the toolbar, after *edit* and *share*), shown only on curated `wiki/`
pages, to a session that may ask a model (the command `refine-current` says so; since
`ticket:35f4673b` it is no longer left out where no model is registered — its panel then has none to offer). Clicking it first opens a **setup
panel** — pick the handoff model (and an optional focus note) before anything runs; the choice is
deliberate, not auto-picked — with a *cancel* that returns to the page. *refine →* then runs the
wiki's [[semantic-embeddings|Query]] in **review/handoff mode** (`bin/wiki ask --draft <ref>`): the
page's current text becomes a draft, and the chosen (deeper) model grounds and improves it
against the wiki, verifying claims by reading the cited pages. The page's own ref is passed as `draft_ref`, so it
is dropped from the retrieval seeds and protected from `read_page` (the model has it already and
mustn't self-cite). The result streams in like any Query — reasoning, tool trace, and the
rewritten page — and the post-answer **refine with** box lets the operator chain further passes
(deeper model, optional focus note) before saving.

**Save back over the page.** When the streamed result is filed (`save to wiki ↓`) under the same
ref, `POST /api/file-answer` takes the `overwrite` path: it first commits the page's current
state as a checkpoint (so the pre-refine version is preserved), overwrites the file, then commits
the refined version with its provenance `[[facts#id]]`. Both commits are made with **git
plumbing** — a throwaway index seeded from HEAD, `write-tree` → `commit-tree` → `update-ref` —
so the real index and working tree are never touched and a commit lands even mid-merge (a normal
`git commit -- <path>` is refused during a merge). These per-file commits are the trail a future
change-history view reads (the author's instruction). Filing under a *new* ref instead creates a fresh
page as before (no overwrite, no checkpoint).

## Link previews

**A card is what the page view's `:hover` gesture runs** (the author's instruction). A mouse that
comes to rest on a presentation (about 380 ms) runs the translator of the `:hover` gesture that
the table in force has for it, as a click runs the `:select` one ([[moldable-ui]]). Only
`ui/page.edn`, the view of a wiki page, has such translators: an entity runs `link-card`, a
note's reference `note-card`. So cards are shown on a wiki page — its article, its margin
notes, *cited by*, its graph panel — and nowhere else: not in the catalog, search results,
sources, the log, or any UI whose links are its data. Previews are for links in prose, and
where links are the data a card over every row gets in the way (the author's instruction). Touch and
pen never hover, so a finger is shown no card. A hover is not in the menu: what it shows lasts
only while the pointer stays.

The card shows catalog metadata (the [[graph-store]] entity type, the index category, and the
touched date), the title, the [[index]] one-line summary, and the page's opening paragraphs. The
excerpt stops at `## Sources` and skips headings, annotation markers, and footnote refs. A link to
the page being shown, and a page the graph has no text for, show none. The card itself is
`wiki.ui.preview` (ClojureScript) with `preview.css`; it replaces the classic script
`preview.js`, which watched every link in the document itself and decided by class and
container which ones to preview, with a `:link-cards` component switching it on in a UI
(the author's instruction, the author's instruction).

**The card's content is the view `ui/preview.edn`** (the `:link-preview` component,
[[moldable-ui]]) — the one a native port shows — since `ticket:3a65e466`
(the author's instruction). For what is in it, `wiki.ui.preview` asks `window.linkPreview(ref)`, which
gives the view's drawing of the page: the server's (`GET /api/ui/preview`), or inside a share the
browser's own from what the share serves ([[share-edge-mirror]]). It used to build the card
itself: the summary and category by a regular expression over `index.md`, the excerpt from the
page's file, the type only once the tab had used the graph. So the type is now always shown, a
card costs one request, kept until something is written, and the links in the opening are drawn
as on a page.

**Footnote cards** are the same card for a note's reference on a wiki page. The reference is a
presentation of the note (type `footnote`, a value: the note's id), and hovering it shows the
note's text, cloned from the page's footnotes section without its "↩" back-link, under a "note N"
label. Nothing is fetched. Clicking the reference still jumps to the note the author's instruction.
(Before the author's instruction footnote cards were shown in any rendered markdown, extracted
sources included.)

**Dismissal is designed so a card can't be stranded**, because a hover card that outlives its link
is the classic failure:

- There is one card element, ever.
- Every async step is checked against a generation token, so a slow fetch for a link the pointer
  has already left never pops a card later.
- Show (≈380 ms of hover intent, the command loop's rest) and hide (≈220 ms grace, to travel from
  link to card) run on timers. Entering the card cancels the hide, so its links can be clicked and its text read.
- A **watchdog** re-checks, from the last known pointer position (`elementFromPoint`), whether the
  pointer is still over the link or the card. It runs on every pointer move and scroll, and on a
  400 ms poll while a card is visible. That covers the cases where no `mouseleave` ever fires: the
  page scrolls under a still pointer, or the content is re-rendered.
- A card whose link has left the DOM hides at once.
- The card also hides on view change (`draw-places!`, popstate), Escape, any pointer-down outside it,
  window blur or resize, the pointer leaving the window, and the tab being hidden.
- Mouse only: touch and pen taps just navigate (the gesture is a mouse's).

These paths were exercised at the time by a one-off headless-Chrome DevTools-protocol check
covering 18 scenarios; it is not a script in the repository.

Building this exposed a long-standing bug. `NS.exists` for wiki/ann refs checked only the
fetched-text cache, so once boot stopped prefetching every page, almost every wiki link rendered in
the "missing" style. Existence now comes from the boot catalog (`catalog.json`), falling back to
the text cache.

## Signing in

Under the server ([[clojure-backend]]) what a visitor may do is decided by a
capability token, not by who they are: with none, a visitor can read and nothing else.
Opening the viewer at `/#cap=<token>` signs the browser in: `adoptCapability()` in
`app.js` posts the token to `/api/session`, which sets an `HttpOnly` cookie, and removes
the fragment from the address bar and history, before anything else loads. A fragment is
never sent to a server, so the token does not reach a log (the author's instruction).

## Sharing

**Sharing from a page** is the command `share-page`, as a native port runs it
(`ticket:816de8e6`, the author's instruction; [[moldable-ui]], *Sharing is the command
share-page*): the dialog `share.js` drew, posting `/api/share` itself, is gone. A session
allowed the `share` operation (the viewer asks `GET /api/session` at boot) has **Share**
in the bar across the top of the window on wiki, source, raw and federated pages
(the author's instruction): the command `share-current` says so itself — the operation it needs
and, as a query, the pages it applies to — and its button is there where it is enabled
([[moldable-ui]], "When a command is enabled"). It runs `share-page` with the page, which
asks for the rest in its sheet (the view `share-page-values`):

- **show** — a menu: *this page only*, a link to the page as a plain document, with links
  to other pages turned into text (offered for wiki pages and Markdown or plain-text
  files, and then what the sheet begins on); or *in the viewer*, a link to this viewer
  limited to the page and the pages around it.
- For the viewer, **what the link would cover** (the `:share-coverage` component, out of
  sight while *this page only* is chosen): *follow links*, 0–3 steps (it begins on 1), and
  the pages within that many links of the page — a graph laid out left to right in columns
  by distance (not drawn above 250 pages) and, beneath it, the same pages as a checklist
  grouped by distance. Clicking a page in either leaves it out (dashed, struck through);
  pages that were reachable only through it drop out too (faded), and the line beside the
  menu counts what is in, left out and no longer reachable. Changing the depth keeps what
  was left out and is still within reach. The server draws the first of these with the
  sheet; another depth asks it again (`POST /api/share-preview`).
- **link expires** — in a day, a week (the default), 30 days, or never — and a **note**
  for whoever keeps the list of shares.

*Share this page* posts the page, the mode, the depth and the pages left out to
`/api/share` — the server works out the pages still in, as `bin/wiki share --without`
does — copies the link, and says it in a sheet: how many pages, the link in a box to copy
by hand, and how it is withdrawn. The link's address is the share tunnel's public address
when the server knows one, else this server's. See [[clojure-backend]] for the links
themselves.

What differs from the dialog it replaces: the choice of mode is a menu, not two radio
buttons, and a page that cannot be a plain document is not offered *this page only*
(it was shown, disabled); the sheet's own *cancel* and ✕ close it (there is no *close*
button of its own, and a click on the backdrop does not close a sheet); once the link is
made the sheet goes and the link is said in a second one, copied already (the dialog
stayed open, showed the link under its controls with a *copy* button, and could make
another); and there is a note to give. What is asked at boot — what this session may
do, and inside a share the page that was shared (`GET /api/session`) — is asked by
`wiki.ui.shell` (`read-session!`; `ticket:56b20370`, the author's instruction): `share.js` is gone.

**Shared views** (`libs/wiki/resources/viewer/share-boot.js`). A sub-wiki link opens this same viewer under
the share's own path, `/s/<name>/<page>` (the author's instruction). The viewer is written against
the site root, so the server serves the shell with its own addresses moved under the
prefix, `window.WIKI_BASE` set to it, and `share-boot.js` loaded first, which makes
root-relative addresses mean "relative to the share": it wraps `fetch` and
`history.pushState`/`replaceState`, and rewrites `href`/`src` attributes as elements
appear (so a link opened in a new tab stays in the share). Code that reads an address
back — the router, the hover previews, search results — strips the prefix with
`wikiPath()` (`namespaces.js`), and the two scripts the viewer adds by hand prefix their
own `src`. Outside a share `WIKI_BASE` is empty and none of this runs. The server hands a
share a catalog, backlinks map, search index, `index.md` and graph snapshot cut down to
its pages, an empty model list, and refuses the rest, so the home page, search (lexical
only — the embeddings are withheld), backlinks and graph panels simply show less, and
editing, annotating, Ask and the share button are absent or refused.

**A shared view offers only what the share serves** (the author's instruction, the author's instruction).
The frame's links between screens (the `:links` component, `#toplinks`) are those to what the
reader can open: whoever draws says so with the framework's `:opens` capability, (fn [address])
— the server binds `wiki.ui-store/*opens*` for a share (`wiki.server/share-opens`) to what the
route table says an address shows, where the share serves it: its index, a page it covers (the
share token's `may-read?`), the pages like one. So a share's frame has *Index* alone: not the
journals (which no share covers), the graph explorer, the list of UIs, the ingest queue or the
tickets — a share serves no UI by name — and nothing in it tells its reader what lies beyond
the share. Where nobody says (the knowledge base's own listener) every link is there. These are
hidden rather than drawn disabled (as a top-bar command that does not apply is,
the author's instruction): they are not commands that may come to apply, but places the reader cannot
reach. The page's commands in the bar (*Edit*, *Share*, *Refine*) were shown on an address a
share does not cover, which the mirror answers with the index's drawing: the command loop showed
an item drawn for a command's sake wherever the table it asked had no such command (the
frame's, once no page is shown); it now hides one whose command is no command of the table in
force (`co.fwoar.moldable.client/enablement!`). A UI that cannot be shown says why as a notice
(`.ui-notice`, a `div` and not the page's first paragraph, so the article's drop cap —
`article > p:first-of-type::first-letter`, which no longer takes a `.g-empty` either — does not
open it), and offers *Design a UI called …* and *✎ design* only where `design-ui` is enabled:
to a session that may `design` (`data-when-command`).

**Ask is offered only to a session that may ask** (the author's instruction). The model picker, the "↵ to ask" hint and the **⟳ refine** button carry no meaning for a visitor whose session lacks the `ask` operation (`GET /api/session`), so they are not there and Enter in the search box does nothing more than search: the commands `ask` and `refine-current` say they need `ask`, and the command loop shows what is drawn for a command only where it is enabled (`data-when-command`; [[moldable-ui]], "When a command is enabled", `ticket:47c5e005`, the author's instruction — before, `updateAskAccess` and `sessionMay` in `share.js` hid them by hand). A share's session is `read` alone, so a shared view has no Ask at all; the same holds for a read-only visitor to the main listener. Nor does a shared view start a model in the background: a shared page is served with its summary if one exists, and never generates one (see *Link previews* below). Share links can also be mirrored to a Cloudflare Worker, which pulls each share through its `/s/<name>/api/sitemap` and keeps serving it while the laptop sleeps: see [[share-edge-mirror]].

## Graph store

Three views over the [[graph-store]] (drawn by the UI framework's components, styled by `graph.css`, the framework's). The store is
queried **on the server**: `GET /api/graph?fn=NAME&args=[JSON…]` runs one of
`wiki.web/graph-call`'s functions (meta, q, execute, pull, describe, relations,
queryInputs, checks) over `graph/db.json`, so the viewer downloads neither the snapshot nor
a compiled store the author's instruction. Query results are **drawn on the server** too
(`fn=render`, `wiki.views`): a table, timeline, tree or force graph as HTML/SVG that reads
without JavaScript — the force layout is a deterministic port of the d3-force simulation,
laid out once on the server. On a direct hit a page's `datalog` blocks arrive
**prerendered in the article** (marked `data-ssr`); the viewer adopts them on first load
and a page shown by in-app navigation arrives drawn the same way. A script only
**hydrates** (`co.fwoar.moldable.force`, the framework's; `wiki.ui.page/hydrate-blocks!` for a
page's blocks): a table re-sorts by asking for itself again, sorted; a graph is dragged,
panned and zoomed starting from the server's positions, the same forces run again in the
browser while a node is held; its nodes are links for readers without JavaScript
the author's instruction. (Until `ticket:bb09a1a9` the hand-written `graph.js` did this, with d3-force,
and drew the explorer itself; it is gone, the author's instruction; the operator accepted how the document's drawing differs
from it, the author's instruction.) The views: the **`/graph` explorer** — the
UI document `graph`, whose `:query` component offers the example queries
(`wiki.graph.core/presets`, given as the capability `:query-presets`) and the four views, and
whose entity overview is the `entity-facts` view of what was clicked; the per-page **in the
graph** panel under *cited by* (type, roles, dates, typed relations both ways, pipeline stats,
log history, a 1-hop ego graph); and **live `datalog` blocks** — a fenced code block tagged
`datalog` (or `datalog graph`) renders as a live table (or graph), with `:in $ ?page` bound to
the current page. A fence may also be named by its view alone — `table`, `graph`, `tree` or
`timeline` — when it holds a query, i.e. its text starts `[:find` (the author's instruction); a block
with one of those names that is not a query stays an ordinary code block. Views: table, force graph, **timeline** (years as lanes), and **tree**
(child/parent outline); `/graph` also has a **health** report, folded (`?health=1` opens it):
the graph's checks as objects, each read through the views of its type (the same report is at `/ui/health` as objects of the graph, each check read through the views of its type — [[graph-store]], `ticket:b211a3e3`, the author's instruction), and search results get **entity-type facet chips**. [[graph-views]] is a page
of live blocks. Explorer queries may call `wiki/search` (BM25 over what the session may
read). Calls need read over every namespace; inside a share they run over the snapshot cut
down to the shared pages. See [[graph-store]] for the data model and query notes.

## Moldable UIs

`/ui` lists the [[moldable-ui]] documents in `ui/` and the components they may use (the
list is itself one of them, the framework's `uis`, read from the graph: `ticket:2a221e57`,
the author's instruction);
`/ui/<name>` shows one (`libs/wiki/resources/viewer/ui.js` + `ui.css`, linked from the top links). The server
draws the whole UI (`GET /api/ui/<name>`); the viewer places the HTML and hydrates its
tables and graphs with the same code as a page's `datalog` blocks, since each view is
drawn as the same figure (the author's instruction). `libs/wiki/resources/viewer/ui.js` also holds the interaction
(one listener, translators, state in the address) and the designer at
`/ui/<name>?design=1`. Unlike the rest of the viewer it is **compiled**: ClojureScript
from `libs/wiki/src/wiki/ui/`, built by `scripts/build-ui.sh` and committed; never edit it by
hand. It calls the hand-written viewer's functions by name. See [[moldable-ui]].

## Search

The sidebar search has a **hybrid / semantic / catalog** toggle, defaulting to *hybrid*. All
three cover the same corpus — `wiki/`, `sources/`, the federated wiki caches (`wikipedia/`,
`rldev/`, `osdev/`, `lm/`), `annotations/`, and markdown &
text under `raw/` (a commentary kept as Markdown, project notes, etc.), which `sources/` would
otherwise exclude since it holds only PDF/HTML/org extractions (the author's instruction).

All three run **on the server** (`GET /api/search?q=&mode=hybrid|semantic|lexical&n=`,
`wiki.web/search`), bounded by what the session may read; the viewer only renders the hits
the author's instruction. It used to download the 30 MB index and 48 MB of vectors and rank in the
browser.

*Catalog* mode is BM25 over `search-index.json` (`bin/wiki search`'s ranking)
with **subword matching**: exact terms weigh 1.0, prefix matches 0.6, substring matches 0.35.
Results show scores, paths, and snippets highlighted from the hit's text.

Before tokenizing, both index and query text pass through a **Unicode fold**
(`wiki.fold`) so a term hits whichever
way it is spelled: Latin ligatures and German umlauts expand to two-letter ASCII *before*
diacritics are stripped (`æ`/`ä` → `ae`, `œ`/`ö` → `oe`, `ü` → `ue`, `ß` → `ss`), then NFKD
strips remaining combining marks (`é` → `e`, `poëta` → `poeta`) and compatibility ligatures
(`ﬁ` → `fi`). Index time and query time apply the *same* fold — the load-bearing invariant, since
a folded posting is reachable only by a folded query (the author's instruction). The
[[semantic-embeddings|embeddings layer]] folds the same way — the embedder tokenizes `hæc` and
`haec` to *disjoint* tokens, so the variants must be unified before embedding too.

*Semantic* mode ranks by [[semantic-embeddings|dense embedding]] similarity: the server
embeds the query and ranks chunks by dot product (both sides are L2-normalized), keeping
the best chunk per document. It needs the session's `embed` authority. Results show the
cosine score, the matched section heading, and the chunk preview.

*Hybrid* mode (the default) fuses the two by **Reciprocal Rank Fusion**: it takes the BM25
document ranking and the semantic document ranking (each doc's best chunk) and sums
`1/(60 + rank)` across both, so the incompatible BM25 and cosine scales never have to be
reconciled. (The Cave project's own clim-docs-browser independently arrived at the same
three-tier BM25 + semantic, k=60 RRF design for its offline Markdown corpus.) Each result shows its fused score, its provenance (`bm25 #r · vec #r`), and a
snippet. If the semantic side can't run (no `embed` authority — a share never has it — or
the embedder or vectors are unavailable), hybrid mode falls back to catalog search and
says so above the results ("lexical only — …").

## Ask (the Query operation)

Where *search* finds pages, **Ask** answers questions. Pressing **↵** in the search box (live
typing still filters the catalog) runs the wiki's read-only **Query** operation in the main
panel: the viewer `POST`s the question to `/api/ask`, which streams Server-Sent Events from the
shared engine in `wiki.ask` — the same engine behind the `bin/wiki ask` CLI. Hybrid
retrieval seeds a ranked candidate list (not full page bodies, which would over-feed the model);
the model then works through the wiki pages, reading what it needs with `read_page` /
`search_wiki` and following `[[ref]]` links, and synthesizes a cited answer (see
[[semantic-embeddings]]). `read_page` returns a **word-boundary character slice** (≈10k
chars by default — enough for ~80% of wiki pages whole) ending in a note that gives the
char range and total; a longer page is paged by calling again with the `offset` the note
reports. Because each read is bounded, every tool result is replayed across turns intact
(no eliding to a stub), so the model keeps the exact text it read (the author's instruction). The view renders each event as it arrives: the **seed** candidates as
links, the model's **reasoning** in a collapsible panel that streams live (and collapses when
the answer begins), a **tool trace** — each line **timestamped** — showing every page read
(`read … [[ref]]`, with the byte count), search, or `ask·gemma` delegation, the **answer**
rendered as Markdown (its `[[ref]]` citations are clickable wikilinks that navigate the SPA), and
a **metrics** line (tokens in/out, cost when the backend reports it, call count, and wall-clock).
Navigating away aborts the in-flight stream.

**Model swapping and handoff.** A model picker in the sidebar (`ask with …`) chooses which
backend answers, from a registry in **`models.json`** (`GET /api/models`): the local llama.cpp
servers (Gemma 4 for fast drafts; MiniMax, CPU-bound, for high-value review) and OpenRouter
models (Claude Opus, GPT-5.5, Gemini, GLM 5.2, Mercury 2, MiniMax M3, and DeepSeek), and
**Anthropic's models through Anthropic's own API** (Claude Opus 5.5, Sonnet 5.5, Haiku 5.5,
Fable 5.2; key `ANTHROPIC_API_KEY`; see [[clojure-backend]]). Keys come
from each entry's `key_env` (e.g. `OPENROUTER_API_KEY`,
sourced from `.env` by `serve.sh`); the picker greys out backends whose key is unset. `api_base`
omits `/v1` (the engine appends it), and per-model context tuning + an optional OpenRouter
`extra_body` (e.g. a Fusion preset plugin — supported, though no model currently sets one) live
in the registry. The workflow is **draft → refine**: take a quick
Gemma draft, then **refine with** a deeper model — that hands the draft off in *review mode*
(`draft` + a reviewer brief), where the deeper model is told to **verify each claim by reading
the cited pages** before improving the answer. In review mode the seed candidates are retrieved
from the **draft's content**, not the reviewer brief — a generic brief ("tighten this") would
otherwise seed off "fix/improve" instead of the page's subject. An iteration breadcrumb shows the chain (e.g.
*Gemma 4 → Claude Opus*). In review mode the model's running commentary (what it checked,
corrected, cut) streams into a **reviewer notes** panel, while the finished page comes back
through a **`submit_answer`** tool — so the answer the viewer shows and saves stays clean of
commentary. A model that trails off into commentary and forgets `submit_answer` is **nagged**
once (re-prompted with the tool forced) before the engine gives up, so the finished page is not
lost to the commentary stream. Deeper models also get an **`ask_gemma`** tool that delegates a narrow
per-page question to the fast local model (the registry's `delegate`), so they spend their budget
on synthesis and verification. The large prefix — conventions + the `index.md` catalog — is sent
as a cacheable system prefix (with an explicit cache breakpoint for Anthropic via OpenRouter).

**Filing answers back.** `bin/wiki ask`/the engine is **read-only**, but the answer toolbar's **save to
wiki ↓** persists the current answer as a new wiki page (`POST /api/file-answer`): it writes
`wiki/<ref>.md` with the answer and a provenance `[[facts#id]]` citation, then opens it for
editing (it refuses to overwrite an existing page, except when a refined page is saved back over itself — see *Refining a page*). Tool calls need the chat server started with
llama.cpp `--jinja`; the default chat endpoint/model are still env-configurable (`ASK_API_BASE` /
`ASK_MODEL` / `ASK_API_KEY`) for the CLI, while the viewer routes through `models.json`.

**Every run is recorded** (the author's instruction, `ticket:8d3c15b8`). Each question put to the
engine — from the Ask box, `bin/wiki ask` or the MCP tool `ask_wiki` — is kept as a run:
one file, `.wiki-ingest/asks/<id>.json`, written whole when the run ends (`wiki.ask-runs`,
around `wiki.ask/ask`). It holds the question, the model asked (by the name the engine
asked it by), where it was asked (`ask box`, `command line`, `mcp tool`), the time and
how long it took, how it ended (`answered`, `unanswered`, `failed` with what ended it),
the answer, the pages retrieval seeded it with, and each tool call — its name, its
arguments, the size of its result and its first characters, how long it took. Nothing
of the request's authority goes in it: no token, no key, no server's address. The file
is **local state, never committed** — gitignored beside the [[ingest-queue]]'s — and the
pipeline lays the runs over every reading as objects of the graph, an `ask-run`
(`ask-run:<id>`) and a `tool-call` (`tool-call:<run id>/<nnn>`) for each call, named in
the snapshot's key as the queue is ([[graph-store]]) — laid over the reading, never
derived into a commit a store replays (`wiki.graph.pipeline/*local-state*`, false where a
commit is derived). The program's invented example run is program data, as its UI documents
are, and so is in every commit's derivation. **Only `ask` reads them**: a token
that may not ask is given the graph without the runs and without anything pointing at
them (`wiki.restricted`: the drawings, `/api/graph`, `/graph.json`, the MCP
`graph_query`), a run's ref is a read only `ask` allows, and a share never covers one.
They are shown at `/ui/asks` — the runs in a table and an inspector — through the views
`ask-run-brief`, `ask-run-card` (the brief, the answer, the seeds, and each tool call by
`tool-call-brief`; [[moldable-ui]]). **Every run is kept** — they are small; deleting a
file forgets one. The program ships one invented run (`wiki/ask-example.json`,
`ask-run:example`), laid over with the rest, as the views' example. `:record? false`
asks without recording. **A page does not list the runs** (the author's instruction): the two
references a run holds of a page — the seeds (`seeded an Ask run`) and what a tool
call read (`read by a tool call`) — are marked `":graph/quiet": true` in the schema, and
a page's panels leave out a quiet reference pointing at it: the graph panel (its
groups and its neighbourhood) and the Facts view's "Pointed at by". The run keeps
them: its card lists its seeds and what its calls read, and `/ui/asks` is unchanged.

**A task run is recorded the same way** (the author's instruction, the author's instruction,
ticket:38b6cd7d). A task run through the frame harness from `/ui/run-task` is a job of the
server's. It starts with `POST /api/run-task`, which needs `ask` and is refused unless it
names the models, and its events are followed with `POST /api/task-run-events`, as
Server-Sent Events. Each run is a file in `.wiki-ingest/task-runs/` and an object of type
`task-run` in the graph, local state read only under `ask` like an Ask run
(frame-store-harness-for-llm-agents, "Running a task from the viewer").

**MCP endpoint.** The wiki is exposed to MCP clients (Claude Code/Desktop, &c.) at `POST /mcp` — a
stateless JSON-RPC **Model Context Protocol** server over the Streamable HTTP transport
(`initialize` / `tools/list` / `tools/call`; notifications get `202`, a `GET` gets `405`). Four
read-only tools:
- **`ask_wiki`**`(question)` — the full Query: retrieval + tool-use, returning a cited answer.
  Hard-wired to the **free local Gemma 4** backend (`mcp_model` in `libs/wiki/resources/wiki/server.json`) — no model selection
  is exposed — so the endpoint can be shared without handing out the paid OpenRouter models. (the author's instruction)
- **`search`**`(query, n?)` — hybrid (BM25 + embedding RRF) retrieval; ranked `[[ref]]`s + snippets.
  When the semantic half can't run — the token lacks `embed`, or the embedder or index is
  unavailable — the hits are BM25 only and the result opens with a `(lexical only — <why>)`
  line, rather than degrading silently the author's instruction.
- **`read_page`**`(ref)` — the full stored text of any namespaced ref (`wiki`, `wp:`, `source:`,
  `raw:`, `ann:`).
- **`graph_query`**`(query, inputs?, limit?)` — Datalog over the [[graph-store]] snapshot
  (`graph/db.json`, in-process: `wiki.graph.commands/query-text`); TSV with entity columns as refs.

`search` and `read_page` use the Query engine's own retrieval (`wiki.ask/retrieve`) and the
namespace resolver (`wiki.namespaces/readable-file`), so an external agent can drive the
same find-then-read loop the Query uses. The endpoint needs a token allowed the `mcp`
operation (`bin/wiki cap mint --allow mcp,read,ask,embed`); register with e.g. `claude mcp add
--transport http llm-wiki http://localhost:8788/mcp --header "Authorization: Bearer <token>"`.

## Performance: lazy loading, just-in-time data, revalidation

First load is kept to a handful of requests:

- **Boot loads only small companions.** Instead of the full `search-index.json` (tens of MB)
  plus a prefetch of every page's text, boot fetches **`catalog.json`** (titles/structure —
  the same records as the index's `docs`, minus the token lengths) and **`backlinks.json`**,
  both Datalog queries over the [[graph-store]] answered by the server
  (`wiki.graph.derived`) the author's instruction, plus `index.md` for the catalog. The index's `docs` are
  built from that same catalog query, so a title is the same in the catalog and in a
  search hit.
- **The editor and wtf_wikipedia load on demand.** CodeMirror (`editor.js` + ~19
  `vendor/cm/*` ES modules via the import map) loads the first time a page is edited
  (`ensureEditor()`); wtf_wikipedia (≈145 KB) loads the first time a federated page is viewed
  (`ensureWtf()`). A normal read pays for neither. What is graph-shaped — `/graph`, a `datalog`
  block, the per-page *in the graph* panel (which waits until it is scrolled near) — arrives
  drawn by the server; the script that drags a graph is part of `ui.js`, and nothing more is
  loaded for it.
- **Search downloads nothing.** Search and graph queries are answered by the server, so
  the tab holds only `catalog.json`, `backlinks.json` and the pages it shows.
- **Server caching.** `bin/wiki serve` serves `search-index.json`, `catalog.json` and `backlinks.json`
  (both stamped with the graph snapshot's time), `graph/db.json`,
  and `embeddings/*.npy` + `manifest.json` with `Cache-Control: no-cache` (cache-but-revalidate)
  so repeat loads cost a 304 when unchanged; everything else stays `no-store`.

## Link previews (Open Graph) and page summaries

Clean URLs carry per-page **Open Graph** metadata so a shared link unfurls with a real title
and description. The description is a one-paragraph summary generated **lazily on first
request** and **committed** as a graph fact: one entity map per page in
**`graph/summaries/<ref>.json`**, loaded into the [[graph-store]] by its pipeline (each write
triggers a graph rebuild) the author's instruction:

- The first time a wiki page is served — as its markdown (SPA navigation) or as a clean-URL hit
  (a crawler/`curl`) — `wiki.summaries` generates a faithful plain-prose summary via
  the local **Gemma** backend (`gemma4`), embeds it (length-safe), and **scores** it by cosine
  similarity to the page's own document vector (low score ⇒ drift ⇒ flagged for review).
  Generation runs in a background thread, so no request is blocked (it's slow — a reasoning
  model); a first, uncached hit serves generic OG and fills in for next time. Wiki pages only.
  **A share never seeds a summary** — a page read through `/s/<name>/…` uses the summary it has
  and starts no generation, so visitors to a share link cannot drive the model
  (the author's instruction).
- Summaries are marked **unreviewed**; **`bin/wiki summaries`** lists them worst-score
  first and lets the operator `approve` / `edit` (an edit pins the row so Gemma never clobbers
  it) / `regen`; git is the backup. A page edit (content-hash change) re-seeds an un-edited
  row; until then the graph marks it `:summary/stale`.
- **The lazy summaries stand beside the rule that no model is asked unshown**: the
  operator's decision (the author's instruction: "the lazy summaries feature stays as-is"), made
  when `ticket:44aab663` found that this seeding was what rewrote
  `graph/summaries/<ref>.json` with the local model's text during a browser test run.
  What changed is narrower: **a server started for a test starts no summary**. With
  `WIKI_SUMMARIES=off` in its environment (read through `wiki.env` when a page is served;
  `wiki.summaries/lazy?`) the seeding does nothing; `test/ui/run.sh` and `test/edge/run.sh`
  set it for the servers they start. Unset — the default — nothing differs.
- **On request** (the author's instruction): `bin/wiki summaries stale` lists the pages whose
  summary is missing, or was written from another version of the page and is not pinned by
  an edit (it asks no model); `bin/wiki summaries regen --stale` writes all of those, and
  `regen` takes `--model ID` (a `models.json` id; without it `$SUMMARY_MODEL`, else the
  registry's default).
- `bin/wiki serve` injects the tags into the shell's `<!-- og:start -->…<!-- og:end -->` block and,
  for wiki pages, the SSR-lite article (above).

## Responsive layout

On wide screens the layout is three columns (sidebar · article · heading rail). Below 1200px the
ToC rail drops and margin notes fold into the flow; below 880px the sidebar collapses to a compact
top bar — wordmark, search, and toplinks stay visible while the long catalog hides behind a
**browse catalog** toggle (so a few hundred entries don't bury the article), `#main` falls back to
single-column block flow, and form fields render at 16px to stop iOS Safari zooming on focus.

## Assets

Everything is vendored; the viewer makes no CDN or third-party requests. Type: the program's
viewer names typefaces a reader's machine has (a serif for body and display, a sans, a
monospace: the four variables `--display`, `--body`, `--sans`, `--mono` of `style.css`), and a
knowledge base's theme may name and ship its own ([[plugins]]). JS dependencies
(`marked`, `wtf_wikipedia`) are pnpm-managed and copied into `libs/wiki/resources/viewer/vendor/` by
`scripts/vendor-viewer.sh`; **CodeMirror 6** (the in-page editor) is vendored as native ESM
into `libs/wiki/resources/viewer/vendor/cm/` by `scripts/vendor-esm.mjs`; the [[graph-store]]
views need nothing vendored (a graph is dragged by the framework's own ClojureScript), and the store
itself runs on the server (the author's instruction, the author's instruction). The design is a card-catalog /
academic-journal aesthetic: warm
paper, ink, oxblood accents, drawer-style sidebar.

## Sources

- `libs/wiki/src/wiki/markdown_check.clj`, `test/markdown/references.mjs`, `scripts/render_md.mjs`, `package.json` (what compares the engine with which reference, and what still uses `marked`)
- [[facts#f9185601]] (this documentation came with the tool)
