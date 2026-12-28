# Graph Store

The wiki keeps a **datascript graph store** for metadata: an in-memory, immutable triple
store with Datalog queries ([datascript](https://github.com/tonsky/datascript)). The store
is written in Clojure/ClojureScript (`libs/wiki/src/wiki/graph/`): it runs on the JVM, and is also
compiled to one committed JavaScript file for node (see *Implementation*
below). It sits beside the BM25 index and
the [[semantic-embeddings]] layer. Search answers *what text is about X*; the graph answers
structured questions such as *which works did this author write*, *which concepts fall under
this one*, *which pages cite this source*, and *what was ingested on a given day*
(the author's instruction).

## Two layers, one schema

Facts reach the store in two ways, split by whether working them out takes judgment
(the author's instruction):

- **The deterministic pipeline** (`bin/wiki build-graph`) extracts everything a program
  can work out from the corpus: every addressable node (wiki pages, `wp:`/federated pages,
  `source:` and `raw:` files at any depth, their names normalized to NFC as git stores them, so a
  macOS working tree's decomposed name does not mint a second node the author's instruction, `ann:`,
  `facts#<id>`), titles (the same ones the
  search index gives: a `raw:`/`source:` file's path, an annotation's note or highlighted
  text) the author's instruction, `[[links]]` in page bodies
  (`:node/links-to`), the citations in each page's `## Sources` section (`:node/cites`; see
  "What is a link", below), the
  [[index]] category, summary and touched date, word counts and headings, git
  created/modified dates, annotation anchors and quotes, [[log]] entries and the pages they
  mention (each entry a node, `log:<YYYY-MM>#<id>`: the month of its date and the id its
  heading has on that month's page, so the ref is its address; its type is `log`, and what it
  says is `:log/text` — `ticket:cf14e603`, the author's instruction; a month's page itself,
  `log:<YYYY-MM>`, a node once something links to it, has the same namespace and is no
  entry: its type is `special`, one of the wiki's own pages as `log` is —
  `wiki.graph.core/primary-type`, `ticket:15d549be`), the facts, federated-wiki sidecars, which `sources/` extraction came
  from which `raw/` file (`:source/extracted-from`, by evidence — see "An extraction and its
  raw file" below), each document's embedding record (`:embed/hash`,
  `:embed/chunks`, `:embed/tokens` from `embeddings/manifest.json`, plus `:embed/stale`
  when its current text no longer hashes to what was embedded), and page summaries
  (`:summary/*`) the author's instruction. It writes **`graph/transactions.json`**: a JSON array of
  datascript transactions, one per extractor. Each ends in a tx-metadata entity
  (`:tx/source "pipeline"`, `:tx/label "wiki links & citations"` and so on), so
  provenance is itself queryable. The viewer's `backlinks.json` is a named query over
  `:node/links-to` and `:node/cites` (`wiki.graph.derived`), not a file the author's instruction.
  The graph is also the source of document metadata the author's instruction: the pipeline marks every
  document search covers `:node/indexed` (from `wiki.index/corpus`, the one corpus rule) and
  records each annotation's stand-off anchors as their own entities (`:anchor/id`
  `"<ann>#<n>"`, `:anchor/of`, `:anchor/seq`, `:anchor/page`, `:anchor/quote`,
  `:anchor/occurrence`). `catalog.json` is a query over those, and `build-index` now runs
  the graph first and takes each document's search-index record from the same query —
  verified byte-identical to the index built the old way. Graph queries on the server may
  call `wiki/search` (BM25 as a clause; see [[clojure-backend]]).
- **The LLM layer** (`graph/llm/*.json`) records only what takes judgment: what a page is
  *about* (`:entity/type` person / work / concept / doctrine / topic / …), roles and
  aliases, life dates and composition years, authorship (`:work/author`), and typed
  relations between subjects (`:rel/broader`, `:rel/part-of`, `:rel/about`,
  `:rel/influenced-by`, `:rel/responds-to`, `:rel/critiques`, `:rel/defends`,
  `:rel/opposes`, `:rel/member-of`, `:rel/student-of`). Each ingest adds **one
  transaction file** of datascript tx-data. The existing wiki was described in a single
  base-layer transaction, `graph/llm/0000-base-layer.json`, which covers all 282 pages as
  of 2026-11-14. Its tx-metadata cites the operator's prompt and lists every page it was
  read from (`:tx/basis`).

Both layers share **`graph/schema.json`**. Every attribute there carries a `:graph/layer`
(`pipeline` / `llm` / `meta`), a `:graph/doc`, and, for refs, a `:graph/label` and
`:graph/inverse` that the viewer uses to name relations in both directions. A new
relation is added to the schema and nowhere else. An attribute renamed keeps its old names in
`:graph/was` (a list): a file of the LLM layer written before the rename says the old name,
which means the new one, and a store that lasts moves what it holds to it (see "Schema and
types in a store that lasts").

**What is a link** is the Markdown engine's to say (`ticket:f79999f5`, left from
`ticket:c9deb5c5`; the author's instruction). The pipeline reads a page — and an annotation's
note, and an entry of the log — into the tree `co.fwoar.markdown` makes of it in the wiki's
dialect (`wiki.graph.pipeline/links-in`), and a link is a link of that tree: what a reader
is drawn as one. It used to find links with a pattern, after taking out what another
pattern took for code. That pattern paired backticks without finding the fenced blocks
first, so a code span holding a literal fence (as [[clojure-backend]] has, to name a
`datalog` block) paired every backtick after it with the wrong one: the graph lost the real
links that then fell inside "code", and could gain links out of code. Read from the tree:

- Nothing of a code span, a fenced or an indented block, mathematics or raw HTML is a link;
  nor is an annotation marker. A footnote's link is one, of the page's body.
- The `## Sources` section is the first second level heading of the tree that says
  Sources, with the blocks down to the next second level heading: a line of a fenced block
  is no heading. The links under it are the page's citations (`:node/cites`), the rest its
  links (`:node/links-to`). A path written plainly there (`raw/<path>`) is looked for in
  the section's text as a reader reads it — a link's label included, code not.
- A `[[ref|label]]` in a table is cut in two by the cell its bar ends, and is no link:
  `check-links` reports it ([[command-reference]]), and it is written `[[ref\|label]]`,
  which is read as the link it is drawn as.

On this knowledge base (2026-12-11, 615 pages) the change added 47 links, all of
[[clojure-backend]]'s after its literal fence (to [[command-reference]], [[plugins]],
sollicitudo-rei-socialis and 44 facts), and took none away; what the log's entries
mention and what the annotations' notes link to did not change. In a replay an entry's
links are kept by its text (`wiki.text/*kept*`), the log being appended to at nearly every
commit. `derivation-version` is 9 for it.

**Snapshot.** **`graph/db.json`** is datascript's `serializable` form of the graph plus
stats, which the server, the CLI and every portable side load with `from-serializable`. It
is read from the graph's store, where each commit was applied once ("The graph a command
reads", below); it is no longer built from the files. The fold that built it — the schema,
then the pipeline transactions, then the LLM transactions in filename order — is still
there, for a directory that can have no store, and as `bin/wiki build-graph --from-files`
(`node scripts/graph.cjs snapshot` does the same), to compare with. LLM
transactions are checked, not trusted. An attribute missing from the schema, or one from
the pipeline layer, is dropped with a warning. A lookup ref to a node the pipeline didn't
produce mints that node with `:node/exists false` (a thing the wiki discusses but has no
page for) and reports it. The tx-metadata entity is stamped with `:tx/source "llm"` and
`:tx/file`. A transaction that still fails is skipped, and `--strict` makes any warning
fatal. The JVM backend and the node CLI run the same sources
(`wiki.graph.core/build-db` does the applying and validating for both), so the two
can never disagree.

`graph/db.json` is generated and gitignored, like the search index, and so are
`graph/transactions.json` and `graph/meta.json`, which only `build-graph --from-files`
writes now. `bin/wiki build-index` applies what is pending and writes `graph/db.json` where
it is not the present (pass `--no-graph` to skip), so does `scripts/init.sh` through it, and
the viewer server lays each save, annotation or filed answer over the store in a debounced
background read. `graph/schema.json` and `graph/llm/` are committed source.

## Types are in the graph

The kinds of thing the graph knows are themselves entities in it (the author's instruction).
`graph/types.json` (committed, next to the schema) declares each type: its name — a value
an `:entity/type` has, a namespace's name for an untyped node (`source`, `raw`, `wp`,
`fact`, `ann`; `page` for an untyped wiki page), or a presentation type a
[[moldable-ui]] gives a plain value (`ingredient`, `year`: those descend from `value`,
everything else from `entity`) — its supertypes (`isa`), a line of doc, and for a
**computed type** a Datalog query (`when`) whose first column finds its members:

| type | isa | members |
|---|---|---|
| `person`, `institution`, `school` | `agent` | by `:entity/type` |
| `concept`, `topic` | `idea` (`doctrine` isa `concept`) | by `:entity/type` |
| `work`, `recipe`, `source-page`, `page`, `source`, `raw`, `wp` … | `document` | by `:entity/type`, or the namespace |
| `author` | `person` | `[:find ?p :where [_ :work/author ?p]]` |
| `classified` | `entity` | anything in a `:rel/broader` relation |
| `annotated` | `document` | a page that carries operator notes |

The pipeline asserts them as `:type/name` / `:type/isa` / `:type/doc` / `:type/when`
entities (its "types" transaction). Then the snapshot, after the pipeline and the LLM
files, runs a third, **derived** step (`wiki.graph.core/derived-types`, a transaction
tagged `:tx/source "derived"`): for every node it asserts `:entity/isa` — its primary type,
the computed types whose query finds it, and all their supertypes. So a query asks for a
kind of thing with one clause, no rule needed:

```
[:find ?p :where [?p :entity/isa "agent"]]
```

`:entity/type` stays what it was (one string, the LLM layer's); `:entity/isa` is in a
third schema layer, `derived`, which the LLM layer may not assert (dropped with a warning,
as pipeline attributes are). A computed type's query sees `:entity/type` and the
relations, not other computed types; one that cannot be run has no members and a snapshot
warning. In a store that lasts, `:entity/isa` stays a derived attribute, written again as its
difference whenever what it follows from changes (see "Schema and types in a store that
lasts").

**A record is the kind of its own attributes, and an application may declare types of its
own objects** ([[presentation-types-and-prototypes]]). A ref `kind:…` of no other namespace is
in a namespace of that kind (`frame:`, `task:`), never the wiki's — and every type of
`graph/types.json` has such a namespace among the namespaces the program makes
(`wiki.namespace-set`; the author's instruction). A
node that names no file and whose own attributes are all of one declared type's namespace is
of that type, so a slot `frame:x/name` is a `slot`, not a `frame`. The host the library is
adapted to may also name types its objects declare (`:object-types` in
`co.fwoar.moldable.graph/adapt!`): the wiki declares each frame stereotype a type under its
prototype's. These are laid over the lattice whenever one is made, and never stored. A
world's frame is of its stereotype's type.

In memory the lattice is a **Clojure hierarchy** (`make-hierarchy` / `derive`, built by
`type-lattice`): `isa?`, `ancestors` and multimethod dispatch work on it, on the JVM and
in ClojureScript alike. A hierarchy says nothing about distance, so `type-lattice` also
gives each type's depth, and `types-of` orders an entity's types most specific first —
what a translator's specificity (the last tie-break of its ranking; see [[moldable-ui]]) needs.

**The schema's attributes are entities as well** (the author's instruction): the snapshot first asserts one
per attribute of `graph/schema.json` — `:attr/ident` (the attribute, as a keyword),
`:attr/kind` (`ref` or `value`), `:attr/layer`, `:attr/doc`, and `:attr/sensitive` for one
the schema marks `":graph/sensitive": true` (money), and `:attr/quiet` for a reference
it marks `":graph/quiet": true` — one the object it points at does not list (an Ask
run's seeds; the author's instruction): a page's panels leave it out, the holder's views show it.
A query joins on it:

```
[:find ?rel ?x :in $ ?e
 :where [?e ?rel ?x] [?s :attr/ident ?rel] [?s :attr/kind "ref"]]
```

— everything `?e` refers to, by whatever reference attribute, with no list of attributes
in the query. That is what the inspector's Facts view does; it used to carry two
hand-written sets of attributes, which a new kind of thing (a wine) silently fell outside
of. A number is still not mistaken for an entity: only a `ref` attribute's value is one.

Two health checks keep it honest: `undeclared-types` (warn: an `:entity/type` in use, or
a supertype, that `graph/types.json` does not declare) and `type-cycles` (error; a link
that would close a cycle is left out of the lattice). A share's cut-down graph keeps the
type entities — they are vocabulary, not content — so a shared UI has its hierarchy.
`/ui/types` shows the hierarchy and the members of each type.

Not everything in the graph is a page: [[tabular-records]] are rows of raw CSV files made
entities by mappings in `graph/records/` (the pipeline's "records" transaction), typed by
their namespace — the wine-cellar's wines, bottles and purchases.

## Querying

A query's inputs (`:in`) arrive as text — typed into the explorer, passed with `--in`, in
a URL. Where the query uses that variable as an entity, the text is taken as the entity it
names (`wiki.graph.core/bind-inputs`): `2153` is the entity id, `example-author` or
`wine:4177139` the node of that ref. Text for any other variable stays text. (Before, an id
typed into the explorer reached datascript as the string `"2153"`, which it refuses for an
entity — the author's instruction.)

Attributes in the db are ordinary **keywords** (`:node/ref`), and query text is read as
plain EDN, so users and the LLM write ordinary Datalog. The JSON files on disk
(`graph/schema.json`, `graph/transactions.json`, `graph/llm/*.json`) still spell an
attribute as the string `":node/ref"`, because JSON has no keywords; the store converts
them when it loads a transaction (`wiki.graph.core/tx->edn`) and converts back when it
hands results to JavaScript or prints JSON. (Before the Clojure port the db itself held
string attributes, and every query had to be rewritten before it ran
(the author's instruction).)

```
[:find ?w ?year
 :where
 [?a :node/ref "example-author"]
 [?w :work/author ?a]
 [(get-else $ ?w :work/year "?") ?year]]
```

Some notes:

- Reverse refs work in pull patterns (`{:node/_links-to [:node/ref]}`) and rules (`:in $ %`).
- `#"regex"` literals don't. Use `[(re-pattern "^a") ?p] [(re-find ?p ?r)]` instead.
- Attributes are keywords, so `[(namespace ?a) ?ns]` works on a variable attribute. A
  string function needs the text first: `[(str ?a) ?s] [(clojure.string/starts-with? ?s
  ":rel/")]` (calling `starts-with?` on `?a` directly is an error).
- An input that looks like an attribute (`--in :rel/broader`, or `":rel/broader"` from
  JavaScript) is passed as a keyword, so it can bind an attribute variable. An input
  starting `[[` is read as rules (`%`).
- **A variable attribute matches integers too.** In `[?e ?a ?v] [?v :node/ref _]`,
  `:node/words 294` passes for entity 294. Restrict `?a` to ref attributes, for example
  `[(contains? #{:rel/about :rel/broader} ?a)]`.

Ways to run a query:

- **Viewer**: `/graph`, the Datalog explorer (below).
- **CLI**: `bin/wiki graph-query '<query>' [--in VALUE]… [-n N] [--json]` (the same
  commands and options as `node scripts/graph.cjs query`), or
  `--preset "Wanted pages"` / `--presets`. `--test-presets` runs every preset as a smoke
  test. Entity columns print as their `:node/ref`.
- **MCP**: the viewer server's `graph_query` tool, alongside `ask_wiki`, `search`, and
  `read_page`.
- **Ask**: the Query engine (`bin/wiki ask`, the viewer's Ask box) has a `graph_query` tool next
  to `read_page` and `search_wiki`, for structured lookups mid-answer.
- **Facts / neighbours**: `bin/wiki graph-query --facts REF…` prints refs' current LLM-layer
  facts as JSON; `--neighbors SEED…` ranks the wiki pages adjacent to the seeds (typed
  relations weighted 1.0, links 0.4, by seed rank; ties in alphabetical order).

Large `--json` results are safe to pipe: the CLI waits for stdout to drain before
exiting. (Calling `process.exit()` straight after a large write used to cut piped output
off at 64 KB.)

## In the viewer

Results are drawn on the server (`wiki.views`, `GET /api/graph?fn=render`) and only hydrated
in the browser; a page's live blocks come prerendered in its HTML on a direct hit
(the author's instruction; details in [[viewer]]).

- **`/graph`** is the UI document `graph` (`libs/wiki/resources/wiki/ui/graph.edn`, shown
  there by the route table; until `ticket:bb09a1a9` it was the hand-written `graph.js`,
  the author's instruction). It has a query editor (the framework's `:query` component; ⌘/Ctrl-↵
  runs it), the example queries in a menu (`wiki.graph.core/presets`, each with its inputs and
  a default view; with nothing written or chosen the first is shown — an example is a query
  to start from: chosen, it fills the editor, and run from there, edited or not, its text,
  inputs and view are the query's and the address's, `?q=…`, the author's instruction), the schema with docs and
  the **health** report (below) folded beneath the graph's counts, and four views:
  **table**, **graph**, **timeline** (an entity column plus one or two year columns, as
  lanes; negative years are BC) and **tree** (child/parent columns, e.g. `:rel/broader`
  or `:rel/part-of`, as a nested outline). Tables sort by any column. Entity columns render as
  wiki links: columns the query binds as entities are detected from the query's shape, and
  values of a variable attribute only count when every row is a node. The graph view draws
  node-valued columns laid out as d3-force would, using the first two node columns as an edge and a
  string column as its label. With one node column it draws the nodes plus the wiki links
  among them. Nodes are coloured by namespace and sized by degree; you can drag, pan, and
  zoom. **Clicking an entity** in any view (table cell, tree, timeline, graph node) opens an
  **entity overview** beneath the results instead of leaving the explorer: the `entity-facts`
  view of it — every value it has, what it points at and what points at it — whose entities can
  be clicked in turn, walking from entity to entity; ✕ puts it away. A click on a check in the
  health report reads that check instead. Cmd/Ctrl/Shift-click or middle-click keeps ordinary
  link behaviour. The overview's entity is recorded in the URL (`&ent=<ref>`), alongside the
  query state (`/graph?q=…&in==[…]&view=graph`: what the query is given is one vector, a plain
  value; `?preset=<name>` for an example chosen), so any query and overview can be linked
  the author's instruction.
- **The "in the graph" panel** sits on every wiki page, under *cited by*. It shows the
  page's type, roles, dates and aliases; its typed relations in both directions (for
  example *author of* / *by*, *broader* / *narrower*); pipeline statistics (category,
  words, created/modified, commits, citations, annotations); its recent [[log]] history;
  and a one-hop ego graph that links to the explorer. It loads lazily when scrolled near.
  Annotations typed as critiquing or responding to the page appear here too (*critiqued
  by*, *responses*).
- **Search facets.** Search results (lexical, semantic, or hybrid) get filter chips by the
  linked page's entity type (non-wiki hits by namespace), loading the graph on demand.
- **Link previews** show the page's entity type when the graph is already loaded.
- **Live query blocks.** A fenced code block tagged `datalog` in any wiki page renders as a
  live result table (tagged `datalog graph`, `datalog timeline` or `datalog tree` for the
  other views). [[graph-views]] is a page made entirely of such blocks: people and works on
  timelines, works by author, the concept hierarchy, part-whole trees, the catalog by
  entity type, annotations as arguments, and disagreements. A query whose `:in` is
  exactly `$ ?page` gets the current page's ref bound automatically, so one block can be
  pasted into any page. On this page, for instance, the block below lists every
  tooling page with its entity type:

```datalog
[:find ?p ?type
 :where
 [?p :node/category "Meta"]
 [?p :entity/type ?type]]
```

## The review queue

Questions the LLM cannot settle from the sources are entities too: one committed file per
item, `graph/review/<id>.json`, loaded by the pipeline's "review queue" transaction
(`:review/*`, layer `pipeline`; refs `review:<id>`, type `review`, with the computed types
`open-review` and `answered-review`). The operator's answer is a fact the item links
(`:review/answer`). See [[review-queue]] (the author's instruction).

## Health checks

`libs/wiki/src/wiki/graph/checks.cljc` holds the checks. They are pure functions over the db, shared by
the viewer's health report (`/graph?health=1`, `/ui/health`), `bin/wiki graph-check` / `node scripts/graph.cjs check` (report,
`--json`, `--only ID,… --refs`, `--strict`), and `bin/wiki check-links`, which prints the
errors and warnings in its own run and fails on errors only with `--graph-strict`
(the author's instruction):

- **untyped** (error): wiki pages with no LLM-layer facts.
- **stale** (warn): a page edited after every LLM transaction that asserted about it or
  listed it in `:tx/basis`. Pages carry `:node/modified-at`, the UTC time of the latest
  commit (or the file's mtime when uncommitted); transactions carry `:tx/committed`, the
  time their graph/llm/ file was last written (from `graph/meta.json`, which `build-graph`
  writes). Second resolution matters, because day-granular dates miss same-day edits.
- **cycles** (warn) in `:rel/broader` and `:rel/part-of`, which must be acyclic.
- **uncited facts** (warn): facts no wiki page cites.
- **org-roam duplicates** (warn): two raw notes sharing an org-roam `:ID:` (`:node/org-id`,
  read from raw `.org` property drawers and the `org-id:` lines of their sources/ exports),
  that is, two versions of one note.
- **untyped notes** (info): operator notes the LLM layer hasn't read. A note counts as read
  once it carries a typed relation, or appears in some transaction's basis with nothing to
  assert.
- **uncatalogued** (warn): a wiki page with no `:node/category` or no `:node/summary`.
- **category mismatch** (info): the index category vs entity type. The graph checks the
  hand-curated [[index]] rather than overwriting it. Concepts take any idea (the
  supertype of concept and topic); Meta is not judged, since it holds the invented example
  pages the views present, which are of every type (the author's instruction).
- **minted** (info): things the LLM layer refers to that have no page (wanted pages). A
  record is a thing with no page (`graph/types.json`), so neither a record nor what only
  records name is counted: not the harness's tasks and frames, nor the page names a world
  proposed that its apply wrote under another name (the author's instruction; derivation 54).
- **works without an author** and **people without dates** (info).
- **uningested raw** (info): raw files no wiki page reaches directly, through a cited parent
  directory, through a cited extraction, or through a cited source sharing their org-roam ID.
  (It replaced a separate script, `find_uningested_raw.py`, now removed.)
- **stale embeddings** (info): documents edited since they were embedded (`:embed/stale`),
  or indexed but never embedded. Rebuild with `build-embeddings` (incremental), after
  checking the model.
- **stale summaries** (info): page summaries written from an older version of the page
  (`:summary/stale`; a human-edited summary is pinned and never stale), or blank.
- **undeclared types** (warn) and **type cycles** (error): see *Types are in the graph* above.
- **worlds to retire** (warn): the frame harness's pruner (ticket:2e328aca;
  frame-store-harness-for-llm-agents, "The workers are cleanup stereotypes"). It lists
  the unchosen worlds of a settled task, that is, a task one of whose worlds is chosen
  (`:frame/verdict`) or applied (`:frame/applied`), when neither the world is chosen,
  applied nor retired already (`:frame/retired`) and the task was first written
  (the `:tx/date` of its `:task/text`) 30 days or more before the graph's newest
  transaction date. That date, not the clock, is the check's now, so the check stays a
  function of the db. `frame retire --stage` stages their retirement.
- **failing validators** (warn): the consistency checker. It flags a stereotype one of whose
  validators was violated in at least 3 of the last 5 of its worlds that the validator judged.
  The results are the recorded `:validation/*` on a world's frame or its slots; the stereotype
  is the world's `:frame/prototype`; the worlds are ordered by the date and transaction of
  their `:frame/task`. The finding is about the stereotype, and its detail names the
  validator and the worlds. The cleanup stereotype `cleanup-validators` files a review item
  (kind `stereotype`) for each finding and never changes the stereotype.

  Both are Datalog queries held as data (`wiki.graph.checks/retirable-query`,
  `validation-results-query`), which a frame's validator or a world's graph_query can run as
  they are (the author's instruction). The checks only order and word the rows: the earliest date
  for each world, and the last five for each stereotype and validator. Both use only what a
  query may call (`compare`, `neg?`, `identity`, `get-else`).

**The report is in the graph** (`ticket:b211a3e3`, the author's instruction). When the snapshot
is built — after the pipeline's and the LLM's layers, and once every object has its
types, so that the checks read the graph as a query will — it runs the checks and asserts
what they say (`wiki.graph.health`), under a transaction of source `derived` labelled
"health checks"; the types are then derived once more, for the checks and findings are
objects too:

| Entity | Ref | Attributes |
|---|---|---|
| a check, whatever it found | `check:<id>`, `:node/ns` and type `check` | `:node/title` (what it looks for), `:check/level` (`error`, `warn`, `info`), `:check/hint` (what to do) |
| one thing a check found | `finding:<check>:<what>`, type `finding` | `:finding/of` (the check), `:finding/about` (the page or other thing, where it is about one), `:finding/detail` (what the check says of it) |

The five attributes are of the layer `derived`, like `:entity/isa`: nothing else may
assert them, and they are made again with every snapshot, so a finding that no longer
holds is not there. `failing-check` is a computed type, a check with a finding. The
report is therefore a query —

```
[:find ?c (count ?f) :where [?c :check/level "warn"] [?f :finding/of ?c]]
[:find ?check :where [?p :node/ref "some-page"] [?f :finding/about ?p] [?f :finding/of ?check]]
```

— and the document `health` (`/ui/health`, [[moldable-ui]]) shows it, a check through the
views `check-brief` and `check-card`. The checks stay pure functions of the db, so
`graph-check` run over the graph and the graph's own findings say the same (a test holds
them equal); `minted`, which counts what refers to a thing, does not count a finding about
it. A page's panel in the viewer leaves out the references of the derived layer, so a
finding about a page is not listed among its relations. A graph whose schema does not
declare `:check/level` holds no checks. In a store that lasts, deriving again
(`wiki.graph.core/derive!`) retracts the findings that are gone and writes nothing where
the report has not changed; and a finding about a thing does not keep it there when the
files no longer speak of it (`wiki.graph.layer`).


## An extraction and its raw file

The pipeline ties an extraction in `sources/` to the raw file it was made from
(`:source/extracted-from`) by evidence a program can read, never by a list of names and
never by a likeness (`wiki.graph.extracted`, `ticket:e8f60ae6`). The kinds of evidence,
strongest first; an extraction is tied by the first that names exactly one raw file, and a
kind that names several says nothing:

| Evidence | What it is | Example |
|---|---|---|
| `written` | its path is one `wiki extract` writes for the raw file (`wiki.extract/extraction-paths`: `raw/`'s folders mirrored, `.txt` or `.md`) | `sources/papal/srs.md` from `raw/papal/srs.html` |
| `whole` | its path is the raw file's whole path and one extension more | `sources/IMG_0995.heic.txt` from `raw/IMG_0995.heic` |
| `stem` | its file name without the extension is that of one raw file only, wherever in `raw/` (all there was before derivation 61) | `sources/keykos.txt` from `raw/keykos.pdf` |
| `flattened` | its path without the extension is the raw file's with the folders written into the name, letters compared without their case | `sources/CLIM-spec-2-4.txt` from `raw/CLIM-spec/2-4.html` |
| `said` | a wiki page says so in its `## Sources`: in one item, the citation of the extraction, then — before the next source cited — `extracted from` or `transcribed from` (`transcribed by hand from`) and the raw file, as a link, a code span `raw/…` or a plain `raw:…` | `- [[source:pcoai-giuse.md]] (pages 50–61), transcribed from [[raw:pcoai.pdf]]` |

A statement that names a folder, or a file `raw/` does not hold, ties nothing; neither do two
pages that name different files. **What none of these ties stays untied**: the same numbers
in two names, or a name alike but for its punctuation, is a guess, and the graph does not
guess. An extraction made from a raw file under a name of its own is tied by saying so
on the page that cites it. The health check *uningested raw* and `wiki coverage`
([[command-reference]]) read the tie and nothing else.

## The index is generated from the graph

The operator asked whether index.md should be turned into facts, and agreed that a generated
file makes sense (the author's instruction, the author's instruction). So the catalog of pages is two
attributes of the LLM layer, asserted in the transaction of the ingest that writes a page:

- `:node/category` — the section of the index the page belongs to. The schema lists the
  sections in the index's order (`:graph/values`: Concepts, Entities, Recipes, Sources, Meta).
- `:node/summary` — the page's one line.

`bin/wiki build-index` (and the server's rebuild after a write) then writes **index.md** from
them (`wiki.catalog`): a section a category, an entry a page by ref, with its summary and the
date the page last changed — from git, where it used to be kept by hand. When the file comes
out different the graph is read once more, the new index laid over the store, since the
index is itself a page whose links the graph records. Nothing reads index.md for facts any longer; it is there to be read — first,
by whoever answers a query — and the viewer's sidebar is drawn from the same facts
([[moldable-ui]]).

- The first generation said what the hand-kept file said: the same 459 pages, categories and
  summaries; only dates changed (233 of them, to the pages' true last changes).
- A wiki page with no category or no summary is a **warning** of the health report
  (`uncatalogued`): it would be missing from the index, or listed with nothing said of it.
- `:node/touched`, the hand-kept date, is gone.

## Ingest workflow

On every ingest, after writing pages, the agent files **one** LLM transaction,
`graph/llm/<NNNN>-<slug>.json`. It is datascript tx-data: entity maps keyed by
`":node/ref"`, with ref values as lookup refs `[":node/ref", "<ref>"]`, and
`[":db/retract", …]` vectors for wrong facts. A tx-metadata entity `{":db/id":
"datomic.tx", ":tx/label": …, ":tx/date": …, ":tx/cites": […], ":tx/basis": […]}` closes
it. The transaction asserts only `llm`-layer attributes.

`bin/wiki draft-graph-tx` does the work:

- Its targets are refs given explicitly, `--stale`, `--untyped` or `--notes`.
- It asks the model named with `--model ID` (a models.json id, via the Ask engine's chat
  backend) for the changes. **With neither `--model` nor `--response` it asks nothing**
  and lists its targets, one a line — so `draft-graph-tx --stale` alone is the listing of
  stale pages (`ticket:44aab663`, the author's instruction: it once sent the default model a
  request at once). The model
  is given the target pages (or notes with their anchored quotes), their current facts
  (`--facts`), the llm vocabulary, and the valid refs.
- With `--response FILE` it skips the model and validates a transaction drafted elsewhere,
  for example by the agent in-session.
- It drops any change whose subject isn't a target and adds the tx-metadata, with the
  targets as basis.
- It dry-runs the draft against the whole graph, in-process (`wiki.graph.draft`: it lays it
  over the present — the snapshot, brought up to date first — and reports its warnings).
- With `--write` it files the draft under the next number.

Listing a page in the basis marks it reviewed, so filing a transaction clears the page from
the stale queue even when nothing changed. Then run `bin/wiki build-index`: the file, not yet
committed, is laid over the store; committed, it is applied.

## Retrieval and connections

- **Ask** fuses a third, lighter ranking (RRF weight 0.5) into its BM25 + embedding
  retrieval. The top 8 text-retrieved wiki pages seed the neighbour ranking (`wiki.graph.core`), so a question
  about an author and a concept also surfaces the works of that author that are about the
  concept, and other authors' works on it, though their text shares few of the question's words. Set `ASK_GRAPH=0` to turn it off.
- **`bin/wiki connections --graph`** annotates each embedding-similar pair with its typed
  relation, if any, or with its hop distance in the graph. `--min-hops H` keeps only
  unlinked pairs at least H hops apart: similar in meaning but far apart in the graph, which
  are the most surprising candidates.

## Node is optional

`bin/wiki build-index` brings the graph on and snapshots it on the JVM, in-process, so the
backend needs no node; neither does the viewer, whose graph views query the server.
`scripts/graph.cjs` (the same store compiled to node) remains for
anyone who wants the graph CLI without a JVM: its `query` and `check` read the snapshot, and
its `snapshot` folds the files that `build-graph --from-files` writes.

## Implementation: Clojure / ClojureScript

The store was first written in JavaScript against datascript's JS API. It was ported to
Clojure/ClojureScript as the pilot for moving the wiki's code to Clojure
(the author's instruction); datascript is itself a Clojure library, so the store now uses it
natively.

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/graph/core.cljc` | JSON → datascript conversion, `build-db` and LLM-transaction validation, running and shaping queries (entity columns, result shapes), `describe` / `relations`, LLM facts, neighbour ranking, the preset queries |
| `libs/wiki/src/wiki/graph/checks.cljc` | the health checks |
| `libs/wiki/src/wiki/graph/interop.cljs` | Clojure data → plain JS; loading a `graph/db.json` snapshot (either form) |
| `libs/wiki/src/wiki/graph/api.cljc` | the functions behind `GET /api/graph?fn=…` (meta, q, execute, cells, pull, describe, relations, queryInputs, checks, presets, render, and the framework's `options` — what a completing field is offered for what is typed, `ticket:c425d2f6`), portable |
| `libs/wiki/src/wiki/web.clj` | the viewer's queries on the server: `GET /api/graph` (calling `api.cljc`) and `GET /api/search` |
| `libs/wiki/src/wiki/graph/store.clj`, `commands.clj`, `draft.clj`, `derived.clj`, `records.clj` | on the JVM: loading the snapshot; the `graph-query` / `graph-check` commands; `draft-graph-tx`; the named queries behind `catalog.json` and `backlinks.json`; [[tabular-records]] |
| `libs/wiki/src/wiki/graph/cli.cljs` | the node CLI: `snapshot`, `query`, `check` |
| `libs/wiki/src/wiki/graph/pipeline.clj` | the deterministic pipeline on the JVM, with an in-process snapshot (the `build-graph` command of the [[clojure-backend]]) |
| `test/wiki/graph/core_test.cljc` | tests, run on the JVM and on node |

The `.cljc` files are portable and take and return plain Clojure data, so they load in a
JVM REPL (`clj`) as well as compiling to JavaScript; only the `.cljs` files touch
JavaScript.

**Build.** `scripts/build-cljs.sh` compiles with shadow-cljs (`shadow-cljs.edn`;
dependencies in `deps.edn`) and installs one release output, which is **committed**:
`scripts/graph.cjs`, the node CLI. It is committed because the build is host-only: the
deployed container (which is given a JRE, not the build toolchain) can't compile it. After editing anything under `libs/wiki/src/wiki/graph/`, run
the build and commit the file with the change. There used to be a second output, a browser
bundle (`libs/wiki/resources/viewer/vendor/wiki-graph.js`, datascript included, about 500 KB) that ran the
viewer's queries over a downloaded `db.json`; the viewer now asks the server instead
(`GET /api/graph`, `wiki.web`), so it is gone the author's instruction. `scripts/build-cljs.sh --test` runs the tests first,
on the JVM and on node. The build is host-only, and its toolchain (the JDK, which
shadow-cljs needs at version 21 or newer, the `clojure` CLI and pnpm) comes from the
flake: the script re-runs itself under `nix develop`, so the committed files are always
built with the JDK pinned in `flake.lock` rather than whichever one is installed
(the author's instruction). It needs nix; node is taken from the surrounding environment.

**Page summaries are graph facts.** The one-paragraph summaries the server writes for link
previews (see [[viewer]]) are committed under `graph/summaries/<ref>.json`, one entity map
per page in this graph's vocabulary: `:summary/title`, `:summary/text`, `:summary/hash`
(of the page text it was written from), `:summary/model`, `:summary/score`,
`:summary/reviewed`, `:summary/edited`, `:summary/created`, `:summary/updated`.
`wiki.summaries` reads and writes these files directly (they replaced its gitignored
datascript store, `.wiki-summaries/`), the server rebuilds the graph after each write, and
the pipeline loads them as its "page summaries" transaction, adding `:summary/stale` when
the page has changed since. One file per page keeps concurrent edits of different pages
from conflicting; git is their history and backup the author's instruction.

**Stale bundles.** The build is reproducible, but advanced compilation renames identifiers
across the whole file, so any source change rewrites some 1,500 minified lines, and a
bundle that is rebuilt late lands days of changes as one unreadable diff (the bundles once
went three days without a rebuild, missing the query-function allowlist). So the build
stamps each bundle with a hash of its inputs: a `// wiki-graph-inputs: <sha256>` line (the
second line of `graph.cjs`, after its `#!`). The hash is sha256 over `sha256sum`'s output
for `libs/wiki/src/wiki/graph/*.clj[cs]`, `deps.edn`, `shadow-cljs.edn`, `package.json` and
`pnpm-lock.yaml`, sorted bytewise. `bin/wiki check-links` recomputes it
(`wiki.lint/bundle-inputs-hash`) and reports a missing or mismatched stamp as a problem,
so a source change can't be committed without its rebuild going unnoticed. `.gitattributes`
marks it (and the [[moldable-ui]] bundle, `libs/wiki/resources/viewer/ui.js`) `-diff linguist-generated`, so diffs report them as changed instead of
listing the renamed lines (the author's instruction).

Two things to know when changing the build:

- The node tests run against an **optimized** (release) build, the same as the shipped
  files. Datascript reads datom fields by name, and without its externs
  (`datascript/externs.js`, set in `shadow-cljs.edn`) an optimized build renames them:
  the db builds and counts correctly, but every query silently returns nils. An
  unoptimized test run does not catch this.
- The views are the UI document `graph`, in place of the hand-written `graph.js` (the author's instruction).
  The pipeline (`pipeline.clj`), queries, checks and `draft-graph-tx` are all in the
  [[clojure-backend]]; the Python originals have been removed.

The port was checked against the JavaScript implementation on the full corpus: the same
snapshot statistics, identical output for all 21 presets, identical results from all 11
health checks, and identical LLM facts and graph edges. The one intended difference is
that ties in the neighbour ranking are now ordered alphabetically rather than by
whatever order the query returned.

## History

The base layer (`0000`) was extracted in parallel batches. Several extractors read only
the intro and headings of long pages, so `0004-reextract-long-pages.json` re-read all 82
pages over 1,500 words in full and added 469 datoms, mostly `:rel/about`,
`:rel/influenced-by` and the stance relations. `0005` retracted the
analogous-names ⇄ imposition-of-names *broader* cycle (neither is a species of the
other) and read the operator's notes into the graph.

## See also

- [[graph-views]] — catalog views as live query blocks
- [[viewer]], [[semantic-embeddings]]
- frame-store-harness-for-llm-agents — a proposal to grow this store into a frame store for LLM agents: worlds as branches, frames and slots as records, promotion through the review queue

## What a query may call

On the server (the CLI, MCP's `graph_query`, the model in Ask) a query may call only the
functions listed in `wiki.graph.core/query-fns` and the aggregates in `query-aggregates`:
comparison, arithmetic, simple predicates, `str`/`subs`/`count`/`get`, `re-find` and
friends, the `clojure.string` predicates, the collection constructors, `get-else`,
`get-some`, `missing?`, `ground`; `count`, `sum`, `min`, `max`, `avg`, `median`,
`variance`, `stddev`, `distinct`, `count-distinct`. Anything else is an "Unknown function".
This is a security boundary, enforced inside datascript rather than by inspecting the
query, and a caller can grant a query further functions for one call (see
[[clojure-backend]], Capabilities and Datalog queries; the author's instruction). The viewer's
queries now run on the server too, under the same allowlist, with `wiki/search` granted
the author's instruction.

## The store is the UI framework's

Building the graph — the schema, layers of transactions, validation of an authored layer,
derived types — and reading, running and shaping queries are the moldable UI framework's
(`co.fwoar.moldable.graph`, in `libs/moldable`; the author's instruction). `wiki.graph.core` names those
functions too and supplies what is the wiki's: its layers (pipeline, LLM), how a ref with no
page is minted, what a node is called, and the wording of its warnings. See [[moldable-ui]].

## One way to the database

Every JVM namespace reaches the database through `co.fwoar.moldable.db` (`ticket:0c4aa9bf`,
the author's instruction): `create-conn`, `transact!`, `q`, `pull`, `entity`, `entid`, `datoms`,
`db-with`, and `serializable` / `from-serializable` for the snapshot, under datascript's own
names — and, for an engine that keeps its history, `as-of`, `since` and `history` (`history?`
says whether a value does; datascript's never does: see "Time travel" below). Datascript is what stands behind it. Another engine can: which one is chosen only where
a database is made (`*connect*`) or loaded from a snapshot (`*open*`), and every other call
follows the value it is handed. Only that namespace and the limits on a query
(`co.fwoar.moldable.db.datascript-limits`) name datascript; a test holds to it. In ClojureScript the names are
datascript's themselves: the browser, node, the edge Worker and the native core keep it, and
what they load is an export — `serializable` gives datascript's form whatever the engine. The
namespace is therefore two files: `db.clj`, with the protocols another engine implements and
the past, and `db.cljs`, datascript's functions under the same names; portable code asks only
for what both have (the author's instruction).

**Datahike behind it** is `co.fwoar.moldable.db.datahike`. The library does not depend on
Datahike; the program runs with it (`ticket:eb90c844`): `org.replikativ/datahike` is in the
repository's `:deps`, beside datascript, and the aliases that name it (`:datahike`,
`:run-tests`) name the same version. The graph's store is a Datahike database on disk; under
`GRAPH_STORE=datahike` ("One switch", below) the server serves its value and reads the past
from it, and what leaves the JVM (`graph/db.json`) is exported from it to datascript's form. A store on disk with its branches and commits is beside it
(`co.fwoar.moldable.db.datahike-versions`: a branch cut from a commit, a commit read as a
value, a value as of a transaction, the garbage collected before a date), and is how the
wiki reaches Datahike's versioning ("A store per branch", below). This knowledge
base's graph built on it exports the same snapshot, byte for byte. These things are done for
that to hold:

- **Numbering.** Datahike keeps the schema as entities. They are written with the first
  transaction, under ids above the transactions', so every other entity and transaction has
  the number it has in datascript.
- **A fact said again.** Datahike writes a single-valued attribute's value again under the new
  transaction even when it is the same, which would date the fact from its last repetition. A
  transaction is worked out first (`with`) and only what it changes is written.
- **Values stay as they are.** Before 0.8 Datahike's sorted set, editing in place, wrote into
  nodes that older database values still held, and the adapter turned that off. Since 0.8 it
  does not, and a test holds it to that (`a-value-stays-as-it-is`).
- **False is a value.** The adapter works a transaction out before writing it. It once tested
  a value by a set of that value, and a set of `false` finds nothing, so a retraction of a
  `false` value (`:node/exists false`) was lost.
- **An aggregate over a join.** Datahike 0.8 answers an aggregate over a join of two entities
  by walking its indexes where it can, and while deciding whether it can throws
  `IndexOutOfBoundsException` for a pattern that names no value (`[?e ?a]`): Browse's table of a
  type's attributes was an error on Datahike alone (`ticket:46ff81d3`). The adapter turns that
  way off by Datahike's own switch (`datahike.query.index-ordered-aggregate/*enabled*`), and the
  ordinary way answers.

Each engine has a sorted set of its own: since 0.8 Datahike's is
`org.replikativ.persistent-sorted-set` and datascript's `me.tonsky.persistent-sorted-set`, so
both are on the classpath and neither is left out.

```
clojure -M:test:datahike -m wiki.on-datahike test        # the JVM tests on Datahike
clojure -M:test:datahike -m wiki.on-datahike <command>   # any command of the wiki's
GRAPH_STORE=datahike test/ui/run.sh                      # the browser's tests, the store serving
GRAPH_STORE=datascript test/ui/run.sh                    # the same, the graph folded from the files
```

`wiki.on-datahike` is a test harness and nothing more: it says `GRAPH_STORE=datahike` and puts
Datahike, in memory, behind every graph a test makes for itself too (`use-memory!`: a fold, a
test's own graph, a snapshot loaded), so that each comes out as on datascript. Which engine
the program runs on is [the one switch](#one-switch-graph_store).

What still reads differently there is in datahike-trial.

## One switch: GRAPH_STORE

Which engine holds the graph on the JVM is one value, read from the environment when asked
(`wiki.graph.engine`; `ticket:df7bc9d9`, the author's instruction, the author's instruction):

| `GRAPH_STORE` | the present | the past |
|---|---|---|
| `datahike` | the checkout's store (`.git/wiki-store`, its branch for the branch checked out): its value at the commit checked out, the rest laid over (`db-with`) and read through a filter that leaves out the store's bookkeeping as `graph/db.json` cuts it — what the server serves | the same store, the value the present is laid over (`wiki.graph.temporal`) |
| `datascript` | folded from the files, kept in `graph/db.json` and read into datascript in memory; no store is opened, applied or made | refused, saying why |

- **Unset, it is `datahike`** where Datahike is on the classpath (this repository's `deps.edn`
  names it), else `datascript` — the operator's choice (the author's instruction). Datahike is the default because it is what a clone with a store
  has always done: the commands and the git hooks keep bringing the store on, and the past
  can be read. A default of `datascript` would leave every store behind its git line
  unasked, to be caught up later in one long replay.
- **Any other value is refused**: `wiki` names the two values it may have and runs nothing;
  `(go)` in the REPL throws. So is `datahike` where Datahike is not on the
  classpath.
- **It can go in `.env`**, which `bin/wiki` and `(load-env!)` read under the process's own
  environment: `GRAPH_STORE=datascript` there, and the server, the commands and the hooks of
  that checkout fold the graph from the files. `(env! {"GRAPH_STORE" "datascript"})` and a
  restart switch a running REPL's server. The server says which it is when it starts.
- **A clone with no store yet**, under `datahike`, folds the graph from the files until one is
  made (`build-index --make`): a store is made only when asked.
- **Switching is a new snapshot.** The engine is in what `graph/db.json` is made from
  (`"engine"`, "The graph a command reads"), so the first command after a switch writes it
  again.
- **The present is read from the store in under a second, and derived only by what writes
  `graph/db.json`.** The writer (`build-index`, a hook, any command that finds the file not
  the present) lays the working tree over the store's value and writes, beside the stores
  (`<store place>/laid/<checkout>.edn`, outside the working tree), what that came to: the
  store's commit, the transactions laid over it as the engine worked them out (by number,
  `co.fwoar.moldable.db/with-worked`), and which transactions a portable side reads. Any
  other process — the server's first request, after another wrote the file — opens the store
  at that commit, lays those transactions over it again (`wiki.graph.overlay/again`: the
  same value, the same numbers) and reads it through the filter (`co.fwoar.moldable.db/filtered`):
  no page derived, no datom walked. On this knowledge base (2026-12-28) that is 0.2–0.4 s
  against 22 s for deriving it again; held, 1 ms. Where the file says it was read so and the
  laid file does not match (another `built`, a commit the store no longer has), the file is
  read into memory instead.
- **A process loads Datahike's code only where it is asked to**: the server does as it starts
  (and reads the present then, in the background); a command that had nothing to apply
  reads `graph/db.json` into memory, because loading Datahike's code (some 8–20 s) costs more
  than reading the file (about a second).
- The engine behind the graphs a test makes in memory (`co.fwoar.moldable.db`'s `*connect*`
  and `*open*`) is not this switch: it stays datascript, and `wiki.on-datahike` changes it for
  the tests.

## The ledger: a transaction file is applied once

For a store that lasts, the LLM layer is not rebuilt: each file of `graph/llm/` is applied
once, and the store records which it has (`wiki.graph.ledger`, `ticket:83c70d7e`,
the author's instruction, the author's instruction). It is how `build-index` applies `graph/llm/` since
the rebuild was retired (`ticket:eb90c844`; "The graph a command reads").

- **The line** is the history of `graph/llm/` along `git log --first-parent`, oldest first: an
  entry for each file a commit added, changed or deleted, read from git and never from the
  working tree. It is the source of truth, and a new store is made by applying all of it. A
  file's number is only a name. Files written on two branches are applied in the order they
  are merged, so Datahike's own norms, which go by file name, do not serve.
- **On a branch** the line is main's, as far as the branch has it, and then the branch's own
  commits (the author's instruction). Main merged into a branch therefore does not put main's files after the
  branch's, and what the merge only brings from main is not an entry again. Main is the local
  branch, or origin's where that is further on (`WIKI_MAIN_BRANCH` names another).
- **Main's line only grows.** Fast-forward main to a branch that main was merged into, and the
  branch's commits become main's line and main's own a side of it; nothing in the commits says
  which was which. So a branch is merged into main with `--no-ff`, and nothing is rebased:
  `scripts/git-rules.sh` sets a clone up for both, and `check-links` reports a main whose line
  no longer has origin's main on it.
- **The ledger** is in the store. Each entry is one transaction, which records the file
  (`:tx/file`), its git blob (`:tx/hash`) and the commit (`:tx/commit`). Interrupted, a store
  goes on from where it was.
- **What a file states is fixed once it is committed.** Later files were written over it, so it
  is corrected by another file. What it says of its own transaction (label, date, citations,
  basis) may be amended, and the amendment is applied to that transaction (`:tx/amends`).
  `check-links` reports a file whose statements changed, or that is gone.
- **An entry that cannot be applied** (not JSON, statements changed, a file deleted) is recorded
  with the reason (`:tx/error`) and changes nothing else. It is in git's history for good, and
  must not stop every store made after it. Mended, the file is applied then.
- **Rewritten history.** Entries are compared by file and blob. If what a store applied is still
  how the line begins, it goes on, and learns the commits' new names (an amended message, a
  rebase that kept the files). If not, it has diverged: that is an error, the store is left as
  it was, and it is made again from the line. A shallow clone is refused.

This knowledge base's own history is a test of it. On 2026-12-09 it had 411 entries, 37 of them
amendments of citations or a date, and 15 files that arrived out of the order of their
numbers. Applied along the line they give the same facts as building from the files by name;
only the time two files were written differs, which were written in merge commits.

## The page-derived layer: a difference per commit

In a store that lasts, what the pipeline extracts from files is not loaded again: it is
transacted as its difference from what the store holds, in one transaction that names the
commit it was derived at (`wiki.graph.layer`, `ticket:7d8dca8d`, the author's instruction,
the author's instruction). The replay brings a store on by it, and what is not committed is laid
over by it (`ticket:eb90c844`).

- **Facts by name.** Every entity the pipeline speaks of has an identity attribute
  (`:node/ref`, `:anchor/id`, `:log/key`, `:type/name`, `:moldable/ident`), so a fact is
  compared as identity, attribute and value, and a reference by what it refers to.
  (`:log/key` is no longer asserted: since `ticket:cf14e603` a log entry is a node, named
  by its `:node/ref`. The attribute stays in the schema for the files and stores written
  while it was; a store brought to a commit derived the new way drops the old entities and
  gains the nodes, and `derivation-version` is 3 for it.) An entity
  given two identities is named by the first, in that order. A store, or a store and the
  files, can be compared without their numbers.
- **What the pipeline owns** is what a pipeline transaction asserted. The difference adds what
  the files say and the store lacks, and retracts what the pipeline asserted and the files no
  longer say. Nothing another layer asserted is retracted. What the files say that the store
  holds only as the LLM layer minted it (a node it referred to before a page linked to it)
  is said again in the pipeline's name, as a build of the files has it, where the pipeline
  speaks first and nothing is minted: the node is then no longer counted as `minted`.
- **An entity nothing speaks of is removed.** One that the LLM layer still speaks of or refers
  to is left as that layer mints a node with no page (`:node/exists false`), as a build from
  the files would have it. Types are derived again after the difference, and a type an object
  no longer has is retracted.
- **At a commit.** The files are a detached checkout of the commit, never the working tree,
  whose uncommitted changes are not the history's. The checkout is moved from one commit to the
  next, so only what changed is written, but the pipeline still reads every file: about 2.2 s a
  commit. The replay (below) pays only for what a commit changed.
- **The check** (`drift`) is the same comparison without transacting: what the store lacks of
  what the files say, and what of the pipeline's it holds that they do not say. It needs no old
  file.
- **A change to the deriving code** is migrated the same way: derive at the store's commit and
  transact the difference.

Seen as incremental-view-maintenance, the commits are the layer's time and the store holds its
running sum; deriving everything and then taking the difference is the plain form of an
incremental computation, which costs as much as a full derivation — which the replay, below,
narrows to what a commit changed. The comparison is drawn on that page (dbsp).

Tried on this knowledge base on 2026-12-10: a store built as of 2026-11-20 and brought to the
present by one difference (58,320 facts asserted, 1,657 retracted, 9 entities removed; 2.5 s on
datascript, 4.6 s on Datahike) has exactly the 112,112 facts of a store built from the present
files, and a second difference is empty.

## Schema and types in a store that lasts

A store that lasts is not rebuilt when `graph/schema.json` or `graph/types.json` changes
(`ticket:3eba59be`, the author's instruction, the author's instruction). A change to either is carried
over the data the store holds, and the store is left as a store made from nothing under the
new files would be. Tests on both engines compare the two fact by fact.

**The schema: a migration** (`wiki.graph.migrate`). Before the ledger applies a file
(`catch-up!`) and before the page-derived layer takes a step (`advance!`), the store is
brought to the schema as read. The migration's transaction records a hash of the file
(`:tx/schema`), so the store says which schema it is at, and asking again costs about 2 ms. A
store made at once records no hash. The first time such a store is asked, the migration
works the difference out (18 ms on datascript, 84 ms on Datahike, on this graph). When there
is none, it writes only a transaction recording the hash. The same happens when only what the
engine is not told changed and no entity holds, such as `:graph/label`. By the difference between the schema
the store holds and the file:

| The file says | What the store does |
|---|---|
| a new attribute | it is told of it; nothing else changes |
| an attribute gone | what it holds of it is retracted |
| an attribute renamed (`:graph/was`) | its values are moved to the new name, also where the new name was added a step earlier; refused where that brings an entity a second value of a one-valued attribute |
| one value where there were many | refused while the store holds any of it, and the store is made again from the history. Which value was said last cannot be told from the store (a value said again keeps the transaction that first said it), and a list a file gave is, under one value, the list itself |
| unique, or unique in another way | its values are written again (an engine indexes a unique attribute's values as they are written); two entities with one value are refused |
| another type (a reference where there was a value, or the reverse) | refused while the store holds any of it, and the store is made again from the history |
| different `:graph/values` | a value it holds that is no longer listed is reported as a warning, not changed: some file states it, and is corrected there. The attribute's entity follows the list (`:attr/values`, a fact for each value: an attribute entity's facts are compared as sets) |

The files of the LLM layer are never rewritten, so a rename also holds for them:
`wiki.graph.core/renamed` reads a file's old attribute names as the new ones, in a build as in
a store. That is why a rename is declared in the schema and not just left as an attribute gone
and another new. A migration is one transaction, under which the engine's schema becomes the
new one (`co.fwoar.moldable.db.schema/transact!`). It retracts what the new schema cannot
hold, writes what is moved and the attributes' own entities, and records the hash. It is
written whole or not at all: on datascript a failed transaction puts back the database and
its schema, and on Datahike it is one transaction. A migration that failed is simply asked
for again; a test makes one fail and retries it. What is derived then follows, as after any
change. Adding an attribute to this graph takes 261 ms on datascript and 407 ms on Datahike.

**A known limit:** the migration is worked out from the store as it is, and then written.
Another writer between the two could be overwritten, and on Datahike the connection takes
the new schema only after the transaction. Nothing else writes to a store while one is
migrated today. Once the server writes to a store (the change command), migrations and its
writes must go through one writer.

**The attributes as entities follow the file by the same difference.** These are the
`:attr/*` entities, one per attribute. The migration compares what `load-base!` would assert
for each attribute under the new file with what the store holds. It adds what is new,
retracts what is no longer said, and removes the entity of an attribute that is gone. So
do the moves an attribute declares (`:graph/moves`, the `:move/*` entities, one per value a
move goes from; [[moldable-ui]], "Moves declared in the schema"): each is known by its
attribute and the values it goes from and to, and the migration adds, changes or removes it
as the file says (`ticket:e55c0e87`, the author's instruction).

**The engines.** On datascript a schema change makes the indexes again under the new schema
and keeps the numbering where it was. Datahike keeps the schema as entities and will not change
an attribute's type, or make unique one that was not. The adapter therefore replaces such an
attribute's entity in the migration's own transaction. A store migrated on either engine has
the same facts under the same numbers. Opened again with its own schema
(`co.fwoar.moldable.db.datahike/connect` with a schema of `nil`), a store on disk has the
schema it was migrated to. Opened with another schema, it is still refused.

**`graph/types.json` needs no migration.** The pipeline asserts the types as entities, so a
type added, gone or given another supertype or query is part of the page-derived layer's
difference. **`:entity/isa` stays a derived attribute** (`wiki.graph.types`). After each step,
every object's types are worked out again and only the difference is written: types it has
gained, and types it no longer has. Nothing is written when they agree. The ticket left open
whether it should instead be a rule that every query is given. This was decided by measuring
this knowledge base's graph (122,890 datoms) on 2026-12-11 with
`clojure -M:test[:datahike] -m wiki.graph.store-bench [datahike]`:

| | datascript | Datahike |
|---|---|---|
| work the whole graph's types out, compare, write nothing | 47 ms | 70 ms |
| a page's type changed, then its types written again (twice) | 86 ms | 135 ms |
| "the agents": by the attribute / by the rule | 0.4 / 84 ms | 1.5 / 143 ms |
| works and their titles | 0.6 / 76 ms | 1.7 / 146 ms |
| open tickets (a computed type) | 0.7 / 79 ms | 1.2 / 138 ms |
| how many of each type | 11 / 106 ms | 22 / 237 ms |

A rule makes every query that asks for a kind of thing 100 to 200 times slower, and every
query has to be rewritten to use it. Working the types out again costs well under a tenth of a
second per change. A rule also could not serve what reads `:entity/isa` as an attribute: an
entity's types in the inspector, the views, and every side that loads a snapshot (the
browser, the edge Worker, the phone). So the attribute stays, and it is still never asserted
by hand. A computed type is a query that may ask anything of the graph, so no change is too
small to move one. That is why the whole graph is worked out each time, and not only the
objects a change touched. `with-types` puts a single change and the types it moves into one
transaction. It is for a writer of one value, such as a ticket's status, which moves a ticket
from `open-ticket` to `active-ticket`. Where a step is several transactions (the layer's
difference, then the health checks, whose findings have types too), the types are written
last: as of the commit the step brings the store to, they agree.

Clients will keep a copy of the store and catch up from the commit they hold, often while
the server is away (the author's instruction). These choices keep that copy usable. A schema change
arrives as transactions like any other, and needs no fresh download. The types a client reads
are plain facts it already holds, not a rule it has to evaluate.

## A store per branch, and the working tree laid over it

Which store a checkout reads is decided by its branch, and what is not committed is read
without being written (`wiki.graph.branches`, `wiki.graph.overlay`, `ticket:2f328988`,
the author's instruction, the author's instruction). The commands and the server read the graph this way
(`ticket:eb90c844`): `wiki.graph.present` calls `reading` and writes what it reads to
`graph/db.json` ("The graph a command reads", below).

- **One store for a clone, a branch of it for each git branch.** The store is a directory
  named by its id under `wiki-store/` in the repository's own `.git` — the one its worktrees
  share, which git never commits — or under `WIKI_STORE` (the deployed container's volume).
  Git branch `x` reads the store's branch `b/x`. Datahike's branches are root pointers over
  shared index nodes, so a branch copies nothing (datahike-trial). The store's first
  branch (Datahike's `:db`) is left empty: a history that no store reaches begins there.
- **One writer at a time.** A Datahike connection keeps its branch's head in memory, so two
  processes writing one branch would each write over what it last read and drop what the
  other wrote, both reporting success; and a collection would take for garbage what a writer
  has stored and not yet made its head. So whatever changes the store — making it, bringing
  a branch along, marking, cutting, retiring, collecting — takes the lock file in the
  stores' directory and reads the store again from the disk under it. What applies commits
  does so inside `write!`, the one way to transact into a store; a reading reads the store
  again too, and a connection handed out stays good across that. A process that goes on to
  write a branch another has retired is refused: it has no store. A migration of the schema
  ("Schema and types in a store that lasts") is written the same way, inside `write!`, by
  the ledger or the layer that `bring!` runs; each branch's connection is opened under the
  schema its own store holds, since one branch may have been migrated and the next not.
  A schema edited and not committed is laid over a reading like any other change.
- **One handle for a store in a process.** Datahike keeps one connection for a store's
  branch in a process and counts its holders: let go of by one of two it stays, head and
  all, and the store could not be read again. So a store opened twice in a process is the
  same handle, which alone holds Datahike's connections and counts its own openers. Its
  connections are let go of only when nothing is using one (a read-write lock in the
  handle): readings on several threads and a write may share a handle, as a server's do.
  A reading that begins while a thread of the same process is writing waits for the whole
  of that write — all of a `bring!`, seconds for a commit — before it reads the store
  again: right, since it then sees the commit whole, and a cost for a server that reads for
  each request, which is one more reason for it to keep a reading.
  The lock a writer holds is the process's, for whichever store: a process works on one
  clone's store, and a thread that held one store's lock and asked for another's would be
  let through.
- **A mark ties a git commit to the store.** When a store has been brought to a commit, one
  transaction says so: `:tx/commit`, and `:tx/store-commit`, the id of the store's own
  commit it was written over (`mark!`). A Datahike commit id cannot be written into the
  commit it names, so the mark records the one before it, and the state a mark left is found
  from the *next* mark: a few steps back along the commits' parents, one for each
  transaction of that git commit. This is the record the ledger was to keep of the Datahike
  commit of each git commit. Whatever applies a commit calls `mark!` when all of it is
  applied. The replay marks every commit it brings in, dated by the commit ("A store from
  git", below); `bring!` (a checkout of the commit, marked by the clock) is the older step,
  kept for the tests.
- **A new branch's store is cut where the branch left.** `wiki store cut` (`cut!`) looks
  along the branch's line, newest commit first, for one that a store here has marked — its
  own, main's, then any other's — and makes the branch there with Datahike's `branch!`. It
  begins with that store's history up to the commit, numbers and all, and the other store
  is untouched. A mark alone does not serve: the store's ledger as of the mark must be how
  the new branch's line begins. A branch's own store, after main was merged into the
  branch, has marked commits that are still on the line, while what it applied is no longer
  in the line's order (main's files go before the branch's own); a branch made there is cut
  from main's store instead. A store that can no longer be brought along is made again with
  `wiki store cut --again`: the old one is retired, as a deleted branch's is, and a new one
  cut — from another store than the one it replaces, and the old one retired only once it
  is known where the new one begins. Where no store reaches the line, the branch begins
  empty and is filled by a replay from the beginning (the author's instruction): a cut is a
  branch of a store the clone already has, never a store copied from another checkout. A
  new branch's store so begins at the merge base, where the branch left main — what the
  operator asked for (the author's instruction). Main's own store is never cut from another's: it
  begins empty and replays its own commits (the author's instruction).
- **Reading never writes** (`reading`). The value is the store's at the newest commit of
  the checkout's line that a store has marked, and the rest of the checkout is laid over it:
  - *at the head, clean*: the head itself;
  - *an older commit checked out* (the store is ahead): the store's commit that the
    commit's mark left, read as a value of its own — so what is edited there can be laid
    over it too. When that commit is older than the retention time and collected, the head's
    history still answers (`as-of` the mark's transaction), read only;
  - *a branch with no store yet*: main's store at the commit the branch left, with the
    branch's own commits laid over;
  - *a branch main was merged into*, whose own store no longer begins the line (main's
    files go before its own): main's store, with the branch's laid over, until the
    branch's store is rewound and brought along ("Merging", below).
- **The working tree is laid over, not transacted** (`wiki.graph.overlay/over`). What the
  checkout has besides the store's commit — entries of the line not applied yet, transaction
  files written and not committed, pages edited and not committed — goes through the same
  code that would transact it (the ledger, the page-derived layer's difference), into a
  connection that writes nothing (`db-with`). A page edited and not committed therefore
  draws right, and the history holds only commits. A clean checkout at its store's commit
  is not laid over at all: that is found by `git status` over the directories the graph is
  derived from (`wiki/`, `sources/`, `raw/`, `annotations/`, `facts/`, `log/`,
  `embeddings/`, `graph/`, `ui/`), without deriving anything. A file
  changed elsewhere — the program's own, a scratch file — is no reason to derive again.
  The directories are the namespaces' own (`wiki.namespaces/all`), so a federated wiki
  added by a transaction is among them. A committed transaction file edited in the working tree is reported
  as it is by the ledger: its statements stand.
- **What a reading costs when nothing is laid over** (about 130 ms here): the store is read
  again from the disk, git says where the checkout is and what its line is, and each
  candidate store's ledger is compared with the line. That is paid on every reading, so
  nothing reads for each request: what is read is kept in `graph/db.json`, with what it was
  read from, and read again only when HEAD or the working tree changes ("The graph a command
  reads").
- **An overlay's numbers are provisional.** An entity or transaction it makes is numbered
  after the store's last, and may be numbered otherwise once committed and applied
  (`provisional?`). What names a reading is always the store's commit under it.

### Nothing is deleted at once

Clients refer to what they hold by the store's ids, so a store's commits outlast the branch
that made them by the retention time, 90 days (the author's instruction, the author's instruction).

- **The store is tidied after every write** (the author's instruction): when `wiki store
  forward` or `wiki store bring` has written, it retires the stores of git branches that
  are gone and, only when a retired branch is past its time, collects — under the lock the
  write took, so no collection runs while another process writes. With nothing due it costs
  nothing more than listing the branches. A failure of it is reported and never fails the
  write before it (`tidy!`; `build-index` calls the same function when it has applied
  something, `ticket:eb90c844`).
  `wiki store sweep` and `wiki store collect` stay, to be run by hand.

- **A deleted branch's store is retired, not removed.** `wiki store sweep` finds the stores
  whose git branch is gone and keeps each as the branch `retired/<date>/<name>` of the same
  store. The date is in the name, so the day it may go is read from the store itself and
  kept nowhere else; it is kept through the ninetieth day after that date, so never less
  than 90 days whatever the hour it was retired. A merged branch is treated the same: its
  history is disposable, but only after the time.
- **`wiki store collect`** removes the retired branches kept for more than 90 days, and
  then what no branch reaches. It prints what it removed. A write runs it when something is
  due (above); `wiki store` says what is due.
- **The 90 days are counted from when a state was left, never from git's dates**
  (the author's instruction): from the day a branch was retired or a rewind left a state behind,
  which is in the retired branch's name. The commits of a replayed store carry git's dates
  (a store made today of last year's history is dated last year), so a collection by
  Datahike's cutoff of 90 days back would take most of a live branch's history the first
  time it ran. So no cutoff is set by age: Datahike's collection runs with the cutoff
  recorded beside the store (`<id>.collected`, written beside and moved over, so it is whole
  or the old one), or the epoch where none is, and the history of a live branch is never
  collected. A cutoff once recorded is never lowered — a collection with an earlier date
  than one before it fails in Datahike on the commits already gone. With no such file the
  store is taken never to have been collected; one that cannot be read stops `collect` with
  an error naming it, to be mended by hand.
- **What goes with a collected commit** (in a store collected by an older rule, or one whose
  state is otherwise gone): a branch is not cut there — `wiki store forward` replays it from
  the origin instead — and a checkout of it is read from the head's history, with nothing
  laid over. The state a rewind leaves behind is retired the same way ("Merging", below).

### What a client holds, and how it knows it is still good

The native apps are to work from a local copy, with a server that is often away
(the author's instruction). So what a copy is called must not need the server to stay meaningful,
and asking whether it is current must be one small question.

- **A copy is named by the git commit and the transaction it is of, and their generation**
  (`identity`: `git`, the commit the store was brought to; `tx`, the last transaction in it —
  the mark's; the author's instruction, refining the author's instruction, which spoke of the ids built
  into Datahike; and `generation`, the mark's, which refines the operator's (commit,
  transaction) in turn, as the operator approved: the author's instruction). The generation is a
  running hash over the marks (the author's instruction, the author's instruction): each mark's is the hash of the one before it, the git commit, what
  the replay takes from the present rather than from the commit — the schema and the
  namespaces (`wiki.graph.replay/namespaces-at`: the commit's `namespaces.json` where it has
  one, else those made from its transactions and types), which decide the namespace a
  minted ref is given — and the version of
  the derivation (`wiki.graph.replay/derivation-version`, raised whenever the code would
  derive a commit otherwise). Everything else a commit derives from (`graph/types.json`, the
  record mappings, the pages) is read from the commit's own files, and so is named by the
  commit. Nothing but a test holds the version to its rule: `wiki.graph.forward-test` pins
  the fingerprint of a small history, over a schema and `namespaces.json` kept with the test,
  and fails when what it derives to changes, until the version is raised and the pin written
  again. (It is 2 since the UI as the graph has it came to say more — what a document is an
  example of, where it is shown, the props a component must be given: `ticket:2a221e57`,
  the author's instruction, [[moldable-ui]].) Commit and transaction alone are
  not enough: a store brought across a change of the schema, or derived by other code, may
  give the same commit the same transaction and its pages other entity numbers. Two stores
  agree on a mark's generation exactly when they derived the same history the same way. The store's id and Datahike's commit are given too, but name the copy in this
  store only: a store made again by replay, after it was lost, has another id and other
  commit ids, though it numbers every entity and transaction the same ("A store from git",
  below). A reading with an overlay is named by the commit under it: a copy is only ever of
  a commit.
- **Entity and transaction numbers are ids along a line.** Two branches cut from one commit
  give the next number to different things, and after a rewind a number is used again; but
  a given git commit is marked by the same transaction in every store of a line.
- **Offline, the copy is read as it is**: nothing in it needs the server.
- **When the server is there, the client sends its name** and is told one of three things
  (`copy-standing`, as of the branch's last mark, as a reading is: a head past it — a commit
  half applied, or a step stopped — is not yet): *same*; *behind*, when its git commit is
  marked in the branch's history by its transaction and its generation — it lacks only what
  was transacted up to the last mark; or *fetch
  again*, with the reason `derived otherwise` where the commit and transaction are there under
  another generation, or where the copy is of a history the branch does not have (another
  branch's, one rewritten or rewound). A store brought across a change of the schema is not
  made again for it: it stays good, only of another generation than one made at once.
  A store made again answers the same for the same copy: tested across a store made at once,
  one fast-forwarded and one remade after it was deleted. A copy of a state that a rewind left behind
  ("Merging", below) is answered *fetch again* with the reason `left behind` and the last
  day that state is kept: it is never called current and never brought along, and it reads
  as it did meanwhile. The route that answers, and the difference a copy
  that is behind is sent, are the server's to add when it reads the store.
- **What two stores agree on is the fact by name**, not the number: `wiki.graph.layer/facts`
  gives a store's facts as identity, attribute and value, a reference by the identity of
  what it refers to — the form the page-derived layer is compared in. A copy on a device is
  brought up to date by those named facts (the author's instruction, the author's instruction,
  `ticket:6a22da5d`): see "A copy brought up to date by difference", below.
- **The protocol is specified before it is built** ([[sync-spec]], `ticket:27c9ef87`,
  the author's instruction): a TLA+ model of this section — the marks, the generation,
  `copy-standing`, rewinds, retention, a store made again — and of the sync to come, checked
  with TLC. It found that the route answering a client must read as of the last mark, as
  `reading` does: `copy-standing` handed a head past its mark answers *behind* with a name no
  mark has — half a commit shown for a while, then a needless refetch. Nothing calls it
  for a client yet (`ticket:85772c28`).

### Measured

On 2026-12-11, in a clone of this knowledge base, a store on disk with history
(Datahike 0.7.1624, through the adapter), brought to four commits of main: 124,493 datoms,
162 MB before any collection.

| | |
|---|---|
| the first commit: 440 entries of the ledger and the pages' 80,719 facts | 100 s |
| each commit after it (`bring!`: a checkout of the commit, the pipeline, the difference, the mark) | 3.4–3.7 s |
| a mark | 107 ms, 241 KB (what any small transaction costs) |
| a branch's store cut two commits back (`cut!`) | 104 ms |
| reading at the head, clean | 125–130 ms, nearly all of it git saying where the checkout is |
| reading an older commit checked out | 138 ms |
| reading with a page edited and not committed | 3.9 s: 2.6 s the pipeline over the working tree, the rest the difference |
| whether a copy two commits back can go on (`copy-standing`) | 1.4 ms |
| the store's 109,654 facts by name | 94 ms |
| retiring a store (`sweep!`) | 53 ms |
| `collect!` with nothing due | 5.6 s |

The overlay's cost is the pipeline's, which reads every file: reading only the files that
changed is the replay's work (`ticket:66da959c`), and the overlay gains by it. Until then a
reader that is asked often (the server) keeps the value it laid over until the working tree
changes. A mark doubles the transactions of a commit that changes one thing; the replay may
mark only the commits that changed the graph, since a commit is looked for along the line
and the newest marked one before it serves.

### A copy brought up to date by difference

The native apps keep a copy of the graph and draw from it first (the author's instruction); when
the server is there they bring it up to date without fetching it whole (the author's instruction,
the author's instruction, `ticket:6a22da5d`). The copy is named by what it holds, not by where
it came from:

- **The facts by name, in a Merkle Search Tree** (`co.fwoar.moldable.merkle`, portable: the
  server and the native core run the same code). Each entity is named by its identity
  attribute (the host's, `:node/ref`, first; else any unique identity, by name), and each
  fact is written as canonical JSON, `[[identity,value],attribute,value]`, a reference by the
  identity of what it refers to and a keyword as `{"k":…}` — printed by
  `co.fwoar.moldable.json`, the same bytes on the JVM and in JavaScript, never `pr-str`.
  An entity with no identity has no name and is left out. The entities are sorted by
  name, and a leaf is a run of whole entities, cut after one whose hash begins with a zero
  hex digit (one in sixteen; a node of depth *d* is cut after a child whose last entity
  has more than *d* such digits). So the tree is a function of the facts alone: two stores
  that hold the same facts have the same root whatever their entity numbers, the order
  they were transacted in or the history they came by, and a change moves only the leaves
  and nodes above it. A hash is the first 32 hex digits of SHA-256 (the cljs side's is
  written in the library, `platform/sha256-hex`). This is why the graph needs no walk in a
  deterministic order (the author's instruction): what decides a fact's place is the name of its
  entity, and a reference is a value like any other.
- **A copy's mark** is its root, the hash of its schema (`meta`), and the commit it was
  of; the commit is said only to be shown — the root and the meta decide.
- **The server keeps the trees of the last eight states it served of each cut**
  (`wiki.sync`, in memory: lost when it restarts; built from the present it serves in
  0.7 s for this graph, sharing the leaves that did not change). `GET /api/sync` with the
  copy's mark answers (`Graph-Sync` header) *same* where the root and the meta are the
  present's; *difference* where the root is one of a tree it keeps — the named facts to
  retract and to assert, the schema where it changed, and the root it is from; *walk*,
  else — the present's root node; and *whole*, the snapshot, where there is no mark or
  the difference would be more than half the facts. A walk asks for the nodes that differ,
  `POST /api/sync-nodes` with the root and their hashes (at most 4,096 a request), and is
  answered only from that root's tree: a tree no longer kept is `409`, and the client
  fetches the whole.
- **The client checks everything it is sent** (`co.fwoar.moldable.sync/take-answer`): a
  difference is laid only over the copy whose root it names, a node is kept only if it
  hashes to the hash its parent gave, and what was brought must hash to the root walked to.
  Whatever fails is fetched whole. The copy is rebuilt with the facts patched in
  (`merkle/patch`) under the schema it was sent.
- **A capability's cut has its own trees** (`wiki.server/graph-cut`): the facts hashed are
  those of the graph the token may read, cut as the snapshot is, so a hash is never made
  over a fact the reader may not read, and a root of another cut's tree is not answered
  from (`409`). Both routes need what a whole snapshot needs (`read` and the whole graph,
  `/api/sync-nodes` named in `wiki.server/operation`); `wiki.peers-test` holds that a
  reader's answers name nothing it may not read.
- **What is lost on the copy**: a fact brought by a difference is transacted by the copy,
  so its transaction is the copy's, not the server's; what a copy reads of a fact's history
  (who said it when) it asks the server for. The copy's entity numbers are its own, as
  the copy held by name was meant to have them (`review:6cace760`, design (a)).

The protocol is specified in `spec/sync/CatchUp.tla` ([[sync-spec]]).

#### Measured: catching up

On 2026-12-22, over this knowledge base's graph (about 223,000 named facts of 14,080
entities; the tree 981 nodes, 918 leaves), folded at each of twelve successive commits of
main that changed the graph, and the bytes a copy one commit behind and five commits
behind is sent (`dev/sync_measure.clj`; gzipped, as an answer over Iroh is where the
device asks, in brackets):

| | one commit behind | five commits behind |
|---|---|---|
| the whole snapshot | 13.3 MB (3.8 MB) | the same |
| the difference (the server keeps the copy's tree) | median 11.7 KB (2.0 KB); 0.5–25 KB, one commit 529 KB (56 KB) | 15–43 KB (2.4–8.2 KB); up to 569 KB (66 KB) |
| the walk (it does not) | median 425 KB (78 KB); 128 KB–2.1 MB (323 KB) | 576–793 KB (114–152 KB); up to 3.0 MB (496 KB) |

A walk takes three requests (the mark, then the nodes of two levels), each under 2 KB.
The large commit rewrote many pages' facts at once. A walk costs the leaves that differ,
whole: a leaf is about 26 KB of fact text on average, so a change touching many entities
scattered through the names touches many leaves.

### The stage: facts staged before a commit

The stage is a scratch transaction, `graph/stage.json`, outside git (the author's instruction). Facts
are put on it before they are committed: the frame harness's stereotypes and the worlds'
frames (frame-store-harness-for-llm-agents). Uncommitted facts are included as extra
facts, and persistent storage is never modified to integrate them into the graph for a query
(the author's instruction):

- **Laid over every reading.** The overlay takes it as the last of the working tree's
  transaction files (`wiki.graph.overlay/uncommitted`), and the fold, where there is no
  store, takes it after `graph/llm/`. A non-empty stage makes the checkout dirty, and its size
  and time are part of the snapshot key's `local`, so a command reading `graph/db.json` lays
  it over again when it changes.
- **Written whole, one writer at a time.** `wiki.graph.stage/add!` appends under a lock
  (`graph/stage.lock`) and writes the file whole. Its tx-metadata entity says the statements
  are the stage's, so what it says is found by its `:tx/file`.
- **Committed by the ordinary path.** `stage commit` files the statements as the next
  `graph/llm/` transaction, with its label, citations and basis, after the same dry run as
  `draft-graph-tx`, and empties the stage. Only then do they reach a store, when the commit is
  applied.

## Merging: main's order is the history

A merge is one more commit of a line, and a store follows its line through it
(`wiki.graph.merge`, `wiki store bring`, `ticket:43e6cb2f`, the author's instruction,
the author's instruction, the author's instruction). Stores are not merged with each other: what the
other side's store holds is only read, to find what the two sides say differently before
anything is applied. (A branch is merged into main directly — main is not first merged
into the branch — and branches waiting together go in one after another, tested once:
the author's instruction. Where several of them filed transactions saying different things of
one page, one transaction filed after the merges settles it, as
`0407-summaries-settled-after-merges` did for four pages' summaries.) It runs unasked: `build-index`, every command that reads the graph and
the git hooks apply what is pending by `along!` (`ticket:eb90c844`; "The graph a command
reads"), so a merge's conflict is reported by the first of them after the merge.

- **A merge into main is applied in main's order.** The merge commit brings the branch's
  transaction files to main's first-parent line, the files of one commit by name, after
  everything main had ("The ledger"). `wiki store bring` compares the merges still to come
  and then brings the store on by the replay (`wiki.graph.forward/forward!`), the one way a
  store is brought on: the ledger's entries, the difference of the pages as git merged them,
  and the mark, dated by the line and with its generation, for each commit. The branch's own store is
  neither read from for this nor changed.
- **Main's store is only ever added to.** Its line only grows (`--no-ff`, no rebases:
  `scripts/git-rules.sh`), so what it applied is always how the line begins. A main whose
  store has applied something the line no longer has was rewritten; the step refuses, and
  the store is left as it was. A store that is merely behind is never moved on to a state
  another store of the clone holds for a later commit of its line: it derives and replays
  those commits itself (the author's instruction; `reach-line`). Nor is a branch's: nothing needs
  it, and a store that replays its own line numbers it as every other store of that line
  does. A branch is put back only to where another store reaches its line behind it — the
  merge base, after main was merged into it.
- **A conflict is a fact the order would decide.** The transaction files of two sides were
  each written without the other's. A file is applied over what is there, so with a
  single-valued attribute the later file wins; and an entity said over again brings back a
  value the other side retracted, though the side that wrote it changed nothing by it. The
  line's order would settle both without anyone having decided. So the two orders are
  compared: the line as it is, and the same entries with the other side's line first. Each
  is laid over a store's value without writing (as the working tree is) — the line over
  this branch's store, the other order over the store as the other side had it: its own
  store where it stands on its line, main's as the side left it otherwise. Where no store
  here holds a state on the side's line — the side left main before any store was brought
  to a commit, or that commit was collected — the side's whole line is laid over an empty
  value instead: what transaction files state needs nothing but the files. The facts of
  the LLM layer the two outcomes do not share, compared by name as the page-derived layer
  is (identity, attribute, value), are the conflicts: *two values* for a single-valued attribute, or *a retraction against an
  assertion*, where one outcome has what the other has not. Where one side has nothing the
  other lacks before it, the orders are one and nothing is compared.
- **Only the LLM layer can conflict in the graph.** The page-derived layer is a function
  of the merged files, and two edits of one page that disagree are a conflict in git,
  settled in the merge commit. What is derived from both layers follows. So only what a
  transaction file asserted is compared: a fact the pipeline or the derivation asserted is
  left out even where its attribute is the LLM layer's (a UI document's type comes from its
  file), as is whatever is said of a transaction, whose number is its store's own. A known
  limit follows: where the pipeline states such a value on one side and a transaction file
  of the other side states another, no conflict is reported; the files' difference, applied
  after the ledger at each commit, decides.
- **Only merges brought into a standing store are compared.** The comparison guards a
  store that already stands on the line before the merge. A store that stands nowhere yet
  is being made from the history, and main's order is the history: the merges of the past
  are applied as git has them and nothing is recorded as a conflict (the replay,
  `ticket:66da959c`, does the same). A merge the branch's store has applied before is not
  compared again when the store is rewound and brought along once more.
- **A conflict stops the step, and nothing is applied.** Every merge commit the store has
  yet to apply is compared before anything is written: with a conflict the store stays
  where it was — not rewound either — `wiki store bring` prints each one (the entity, the
  attribute, what either order leaves and the file that stated it) and exits 1. `wiki
  store conflicts REV` asks the same before git merges, of the branch checked out and
  another, and exits 1 if there is anything.
- **A reading stops there too.** A checkout ahead of its store is read with the rest of the
  line laid over ("Reading never writes"), which would show the line's order as if the
  conflict had been decided. So `reading` makes the same comparison for the merge commits
  between the store's commit and the checkout, and with an unsettled conflict lays nothing
  over: the value is the store's as of its commit — where `bring` leaves it — and
  `:stopped-at` names the merge and its conflicts. `wiki store` says so. Settled, the rest
  is laid over again.
- **It is settled by a transaction file, filed like any other.** A file that states the
  attribute as it is to be — either side's value, or another — committed after the merge
  (or on the branch, before it is merged into main), is last in both orders, so they agree
  and the step goes on. Nothing is resolved by the tool: there is no rule by which one
  side wins. An agent settles what the sources settle; what they do not is the operator's,
  and goes to the review queue ([[review-queue]]) as a contradiction, the merge's graph
  step waiting for the answer.
- **The same comparison both ways.** Main merged into a branch is compared with the
  branch's own order first, a branch merged into main with the branch's line first; the
  two outcomes are the same pair. A conflict met when the agent's branch is brought up to
  date is settled on that branch, and main then takes the branch without one. A branch
  whose own files were committed out of the order of their names is caught the same way,
  if that order matters: main applies one commit's files by name.
- **A branch that main was merged into is rewound, not copied again** (`rewind!`). Main's
  files go before the branch's own on its line, so its store, which applied its own first,
  no longer begins the line. It is put back at the newest commit of the line that a store
  here holds a fitting state for — its own, where it left main; main's, if that was brought
  further — and the rest of the line is applied from there: main's commits it lacks, then
  the merge, with the branch's own entries. The branch's own commits from before the merge
  are not applied one by one: they have not what the store has by then, and what they
  brought comes with the merge. Rewinding is making the store's branch again at a commit
  (Datahike's `branch!`), which copies nothing and keeps the commit's id — so a client
  that holds that commit is *behind*, not lost. `force-branch!`, as tried
  (datahike-trial), writes a new commit for the same state, whose id no copy knows.
- **The state a rewind leaves is kept**, as a deleted branch's store is
  ("Nothing is deleted at once"): the branch `retired/<date>/<name>` of the same store,
  until `wiki store collect` finds it older than 90 days (the author's instruction). Its commits
  can be read by their ids meanwhile, so a client offline through the rewind still holds
  something the store can answer for (the author's instruction); asked, it is told to fetch
  again, with the day ("What a client holds").
- **One writer, one lock.** The whole step — the comparison, the rewind, each commit —
  holds the store's lock, and transacts inside `write!`. The lock is held in the process too, for the whole
  run: a reader in the same process that asks for the store's connection while a run brings
  it on waits for the run to end. So the server never calls it: it lays its writes over the
  store and serves the snapshot it has meanwhile ("The graph a command reads").
- **A step stopped halfway is done again, not taken for a rewritten line.** Applying a
  commit is several transactions — the ledger's entries, the files' difference, the mark —
  and Datahike commits each, so a process killed between them leaves the head past its last
  mark. Such a head, whose ledger still begins the line, is *unfinished* (`unfinished`): the
  store is neither rewound nor refused, on main or on a branch, whatever another store
  holds; `bring` applies the commit after the mark again, which adds only what is lacking
  (an entry of the ledger is applied once, the difference is of what is there), and marks
  it. Main's ids are kept. Only a head whose ledger the line does not begin with is a
  rewritten line.
- **The checkout a commit is derived in** is a temporary git worktree, removed when the
  step ends however it ends; one a killed process left registered is pruned at the next.
- **What it does not do yet.** A commit is applied as `bring!` applies it (a checkout of
  the commit and the whole pipeline); reading only the files that changed is the replay's
  (`ticket:66da959c`), and its step takes the place of this one (`along!` is given the
  step).

### Measured

On 2026-12-11, in a clone of this knowledge base: a store on disk with history, 124,889
datoms, main's brought to a commit three back from its head and then along; a branch
`agent` cut there, each side given a transaction file about the same page's summary.

| | |
|---|---|
| a commit applied (`bring`, as before: a checkout, the pipeline, the difference, the mark) | 3.4–3.6 s |
| what a merge would conflict on (`conflicts`: two git lines of 440 entries, two outcomes laid over, compared) | 0.7–1.0 s; 1.2–1.5 s the first time in a process |
| the LLM layer's 4,870 facts of a value, by name | 7 ms |
| `bring` on a merge with a conflict: found, reported, nothing applied | 1.2 s |
| a store rewound (`rewind!`: where the line begins, the state left retired, the branch made again) | 330 ms (the try-out's `force-branch!` alone took 30 ms; here the line is first read from git and each store's ledger compared with it) |
| the same with nothing to rewind | 270 ms |
| the agent's branch brought up to date after main was merged into it: compared, rewound, two commits applied | 6.5 s |
| whether a copy of the state left behind can go on (`copy-standing`: fetch again, kept until 2027-03-11) | 3 ms |
| main taking the branch's merge: compared, one commit applied | 3.4 s |

The comparison is cheap beside applying a commit, so it is made for every merge commit a
store has yet to apply, and may be asked before each merge.

## Time travel: the graph as it was

A store that keeps its history can be read as it was (`wiki.graph.temporal`,
`ticket:3b11bf05`): a query as of a commit or a date, or over what changed since one; an
object's history; a UI drawn as of a moment; and a fact named for good. Only Datahike's store
keeps a history (`:keep-history?`). **Datascript keeps none**: the graph built from the files
holds only the present, and asked for the past it says so — `co.fwoar.moldable.db`'s `as-of`,
`since` and `history` throw "this graph keeps no history" (`history?` says which a value is),
and nothing pretends to answer from the present.

- **A cut is a commit, not the clock.** Every transaction the [ledger](#the-ledger-a-transaction-file-is-applied-once)
  and the page-derived layer write names the commit it applied (`:tx/commit`); what is
  derived after it is that commit's too. As of a commit is after the last transaction of the
  latest commit of the store that is in that commit's history (`git rev-list`), so a commit
  that changed nothing of the graph reads as the last one before it that did, and the
  command says which. A date is the last commit of the first-parent line made by then — a day
  by its end, UTC. Transactions dated by commit time can share a second, and Datahike's own
  clock (`:db/txInstant`) is when the store was written, not when the history happened (in
  the try-out two changes fell in one millisecond — datahike-trial).
- **Since** a moment is only what was asserted after it and still holds; with as of, a window.
- **Which transactions are a commit's**: those that name it (`:tx/commit`), the refs a file
  mints (a transaction of their own just before the file's, naming the file), and what is
  derived after them. A commit whose transactions are not together — applied again under a
  name it was given later — is as of its last. A commit is named by seven characters or
  more.
- **Which store**: the checkout's own, under `GRAPH_STORE=datahike` ("One switch"): the value
  of its branch that the present is laid over (`wiki.graph.present/past`), so one store serves
  the present and the past (the author's instruction). The server reads the one it serves; a
  command reads it from the store (`wiki.graph.branches/reading`, nothing laid over). It is
  only read: a clone with no store is refused, never given one (`build-index --make` makes
  it). Under `GRAPH_STORE=datascript` the past is refused. (The trial's `WIKI_GRAPH_STORE`,
  which named another directory, is gone.) The commands are in [[command-reference]]
  (`graph-query --as-of`, `--since`, `--history`, `--said`).
- **Only the server reads the past.** The browser, node, the edge Worker and the native core
  hold a snapshot of the present (datascript's); they see the past by asking the server.

Tried on 2026-12-11 on this knowledge base's own line: its 439 entries of `graph/llm/` applied
by the ledger to a store on disk with history took 78 s and left 149 MB (the LLM layer only —
the page-derived layer's history is the backfill's, `ticket:66da959c`). Typed pages as of
2026-11-16, 2026-11-20 and 2026-12-01: 303, 344 and 467; at HEAD 615, as the snapshot has them.

### An object's history, and a UI as of a moment

- **The History view** (`entity-history`, presents `:entity`) shows what the graph has said
  of an object: each value, the commit and transaction file that asserted it, the one that
  retracted it, and the fact's reference. It is drawn by the framework's `:history-of`
  component from the `:history` capability, which the server gives from the store under the
  request's token ([[moldable-ui]]). It applies (`:when`) only where the graph records the
  commits its transactions applied, so a graph built from the files today shows no such tab.
- **A UI document drawn as of a moment** names the slot of its state that holds one
  (`:ui/as-of :as-of`): while the slot holds a commit or a date, every source and view in it is
  read over the graph as it was, and the address carries it — the inspector,
  `/ui/inspect?as-of==2026-12-08`. Where the past cannot be read (no store with history, a
  moment before the store) the document draws as that problem, never over the present. The
  refusal is the portable renderer's, so the browser (a share) and the native core, which hold
  only the present, draw the same problem; a graph of the past says which moment it is.
- **Access is the same.** An as-of read is cut down by the same token as a read of now
  (`wiki.share/readable-db` over the graph then); the history shows nothing of an object the
  reader may not read, nor a value that is one, nor a sensitive attribute (`:graph/sensitive`,
  `:attr/sensitive`: money stays off the shipped views). A reader of part of the graph is shown
  each transaction by its commit alone — its present read keeps no transaction's file, label
  or source — the commit being what names the fact and the moment, and saying nothing of what
  else was written.

### An immutable reference to a fact

With the history kept, an assertion is a datom never removed, only retracted later, so what
the graph said can be named for good (the author's instruction; `wiki.graph.said`). The name is what
every store and every side agrees on — **the fact in its named form, the entity's `:node/ref`,
the attribute and the value (a reference by the `:node/ref` of what it refers to), as the
page-derived layer compares a store with the files — and the commit that asserted it**; never
a store's entity or transaction number, which belong to one store, remade by replay.

```
said:<commit>/<attribute>/<ref>#<value>
said:991d5313a9ebbf1821bb3e96ff244625fb3827cb/entity/type/datahike-trial#"topic"
said:4b0d4a72…/rel/broader/example-concept#example-author
```

The attribute is written without its colon. In the ref each `%` and `#` is written `%25` and
`%23` (a ref may hold a `#`: `facts#00a6a3f2`), so the value follows the first `#`: a
reference's target by its ref (escaped the same way), any other value as EDN (a string
quoted). A `/` or `:` in a ref is written as it is, the ref being all of the path after the
attribute. Text that is not a reference — a value that cannot be read — is said to be none. The commit is written in full; a
prefix of seven or more is read where it names one commit of the store.

- **In a page** it is cited as text (in a code span) beside the address that shows it; **in an
  address**, `/ui/said?ref=said:…` (the document `said`, the History view's component over one
  fact): the value, what asserted it, and whether it holds still or what retracted it.
- **Resolved** by any store with history (`graph-query --said`), and **without the server**
  over what a client already holds: `wiki.graph.said/local` is portable, and the native core
  offers it to its port (`said`). A snapshot of the present carries each transaction's
  `:tx/commit`, so an assertion that still stands is found in the client's own copy; one
  retracted since is not there, and only a store with history says what became of it. This
  is what the offline-first apps hold (the author's instruction): ids that do not change while the
  server is away.
- **One commit, one value.** The value is part of the name, so a many-valued attribute's
  assertions are named one by one. What is derived in a transaction after a commit's files is
  named by that commit.
- **What would break one**: purging history, a rewritten commit on main (the ledger learns a
  commit's new name; a reference under the old one no longer resolves), and a replay that is
  not repeatable (`ticket:66da959c`). An entity without a `:node/ref` (an anchor, a log
  entry) cannot be named this way yet. A value retracted and asserted again in one transaction
  would be two lives of it, and the adapter writes neither.
- **Under a sync by content** (the author's instruction, `ticket:6a22da5d`): a summary of the graph
  by named facts — a prolly tree over `[[:node/ref x] attr value]` — and a reference are made
  of the same named fact; the reference adds the commit. So a reference, a sync summary and a
  store agree on what a fact is, and a client can tell whether the fact a reference names is
  in what it holds without asking anyone. Collapsing the graph's strongly connected components
  to make a hashable DAG (the author's instruction) gives no locality here: the link graph of
  `wiki/*.md` has 8 components, the largest 439 of 615 pages, and a change to one page reaches
  a median 596 of them; so the summary is chunked by the key's hash (a Merkle Search Tree or a
  prolly tree whose boundaries are decided by `hash(entity ref)`), as the ticket records.
- **Measured** (2026-12-19, `dev/chunks.clj`, the graph folded from the files at `c1723538` with
  `wiki.graph.layer/facts`; the author's instruction, the author's instruction, the author's instruction):
  198,361 named facts of 12,683 entities, about 20 MB as printed. Sorted by (entity, attribute,
  value) and cut after an entity whose key hash is divisible by $k$ (a key whose hash is divisible
  by $k^2$ also ends a node one level up: a Merkle Search Tree's levels), the leaf chunks are:

  | $k$ | leaf chunks | depth | median / p90 / max facts | median / p90 / max KB |
  |---|---|---|---|---|
  | 16 | 798 | 4 | 145 / 571 / 3,854 | 15 / 64 / 377 |
  | 32 | 381 | 3 | 320 / 1,217 / 6,784 | 30 / 126 / 641 |
  | 64 | 192 | 3 | 645 / 2,451 / 10,333 | 59 / 252 / 646 |

  The maximum is one entity's facts, which never split. Between the 20 successive first-parent
  commits of main before `c1723538` that changed `wiki/` or `graph/llm/` (each folded from its
  files, 7 s apiece), the leaf chunks whose hash changed were at $k=16$ a median 14 (p90 49,
  max 67) of 798 and all tree nodes a median 25 (p90 72) of about 830, about 1 MB (p90 2.5 MB)
  of the 20 MB; at $k=32$ a median 12 leaves and 1.9 MB; at $k=64$ a median 10 leaves and
  2.7 MB. A finer cut sends less, a coarser one fewer nodes; a smaller $k$ than 16 was not
  measured. **So it pays**: a typical commit dirties about 2% of the leaves and 5% of the
  bytes, where the whole snapshot is sent today. Recommendation: key-decided chunking at
  $k=16$ (about 12 entities, 15 KB median a chunk, four levels), a node being a chunk's last
  key and hash; the largest chunks are single entities and cannot be cut finer.

## The replay: a store made from git

Every store is made by replaying the graph's history along the first-parent line
(`wiki.graph.replay`, `ticket:66da959c`, the author's instruction, the author's instruction,
the author's instruction): from the commit the graph began with (the first to bring a file of
`graph/llm/`, `fc8b73e2` here), oldest first, each commit is brought in as the page-derived
layer's difference from what the store holds to what the commit's files say, then the LLM
layer's entries that commit brought (the ledger), then what follows from both (types, the
health checks), derived once. `replay!` brings a store along a range of the line and
`make!` makes one from nothing; `bin/wiki replay` runs it ([[command-reference]]).

- **Each transaction names its commit and is dated by it.** Every transaction of a commit
  carries `:tx/commit`, and on an engine that keeps history (Datahike) its `:db/txInstant`
  is the commit's committer date, held back to the one before where a clock went backwards,
  so dates never decrease along the line. A store with history then answers `as-of` a date
  as git's history does. (Datascript keeps no time, and is told none.) The line is read in
  its own order (`--topo-order`), not by date; so is the ledger's.
- **Repeatable.** The same history replayed by the same code is the same store: the same
  datoms, under the same entity and transaction numbers, with the same dates. `fingerprint`
  hashes a store so to compare it. This is what lets an id a client holds outlive the store it
  came from (the author's instruction). Datahike's own commit ids are not of this kind: they hash a
  store's random id and creation time, so a remade store has others.
- **Today's code over the old files.** A commit is derived by the code running now, not by
  its own: when the graph began it was derived by Python and node (`scripts/build_graph.py`),
  and the code has since moved (`src/` to `libs/wiki/src/`), so a checkout and a JVM per
  commit would not even run the same program, and would cost a JVM's start each time.
  The store's schema and namespaces are those of HEAD, which go with the code; a
  schema's own history is its migrations'. Two consequences: what the files said under an
  older schema that the present one cannot hold — a value where a reference is now declared,
  as the cellar's producers before they were made entities — is left out and counted; and a
  journal kept in one file (`facts.md`, `log.md`, as here until 2026-12-09) is read as one, so
  the facts are in the history from the beginning.
- **A commit that changes only code** (`libs/`, `scripts/`, `test/` and the like) changes
  nothing derived, and is passed over: of 699 commits, 86. **A merge is such a commit only
  if the commits it brings to the line are too** (`ticket:d220094e`, the author's instruction):
  a merge may leave every file as the commit before it on the line had it — both sides
  wrote a page and the line's text was kept; or main, merged into a branch, won — and still
  bring a commit that changed the page, which is in git's history of the file from the merge
  on. A page's dates and its count of commits (`:node/created`, `:node/commits`) are read
  from that history, so the merge is derived. Passed over, as it was, the store kept one
  commit too few and a later date of creation until the next commit derived; the generative
  suite found it on a side branch main was merged into, and the same held on main
  (`a-merge-that-changes-no-file-brings-its-commits`). None of this knowledge base's 52
  merges on main's line was one of these, so its stores hold what they held; the derivation
  version rose all the same (17), since another history derives otherwise. Two commits
  with the same files, one after the other, also stopped `--check` (git lists nothing
  between them, and the nothing was read as a file): mended with it.
- **A commit whose graph cannot be derived** by today's code is recorded — a transaction with
  `:tx/error` under its commit, the message saying nothing of where the files were on the
  machine — and passed over: the store keeps what it had, and the next commit's difference
  brings what both changed. Git's history cannot be mended, so one such commit must not stop
  every store made after it; the ledger treats a file it cannot apply the same way. A part a
  build of the working tree passes over with a word on stderr (the UIs) fails the commit in a
  replay (`pipeline/*strict*`). `bin/wiki replay` exits 1 when a commit failed, unless given
  `--allow-failed`. None of this knowledge base's commits fails.
- **A failure of the machine is not the commit's.** Git failing, a file of the replay's own
  that cannot be written, and, inside the derivation, only what the machine says of itself
  (no space left on the device, too many files open, permission denied): the replay stops
  there with an error and records nothing of that commit, so another run on a sound machine
  gives the same store. Anything else the deriving code throws is the commit's, though Java
  may call it an IOException: a committed JSON file cut short (an `EOFException`) fails its
  commit on every machine, and is recorded.
- **Only what changed is read.** The files are not checked out: they are written from git
  into a directory of the replay's own (`git diff-tree`, then the changed blobs in one `git
  cat-file`), so there is no index to refresh. What the deriving code learns of a file — its
  text, a page's links, a source's word count, a table's rows, a folder's listing — is kept
  while the file is unchanged (`wiki.text/kept`, bound only in a replay), and forgotten
  when a commit changes it or anything under the folder. (The UI framework's component
  library is read again when a component's text changes, not its time and size: files
  replaced from git may keep both.) Git's dates for the pages are
  worked out from the commit before (`git log` of the new commits only). The difference
  looks only at the entities the files now say something else of. Each of these was checked
  against a fresh build of every commit of three ranges (40, 31 and 41 commits, across the
  journals' split and the change to `namespaces.json`): the same transactions, every one.
- **What git holds, and nothing else.** Large files stored outside git (LFS) are their
  pointers, so a replay does not depend on what a machine has fetched; their word counts
  therefore differ from a build of the working tree, which has the files (21 facts here, the
  PDFs under `sources/`). A symbolic link is likewise the file git holds for it, whose text is
  where it points: a replay never follows a link, where a build of the working tree reads
  what is at the other end. A link under `raw/` may point out of the repository, at notes
  kept elsewhere on the operator's machine; followed, it would make the store depend on the
  machine. So a replayed store differs from the working tree's build in such files' facts
  (an org note's `:node/org-id`), and is the same everywhere.
- **Along the ledger's line** (`line-of`): on a branch main was merged into, main's line and
  then the branch's own commits ("A store from git", below); elsewhere the first-parent line.
  Each commit's dates are those a replay of the whole line gives it, wherever a run begins.
- **The same as a build of the commit.** A commit replayed is what a build of its checkout
  says, links and large files aside: the test (`a-commit-replayed-is-its-checkout-built`)
  compares every commit of a history with a table of records, a change to `namespaces.json`
  and a merge whose files are its second parent's. Two things had to hold for that. Git's
  dates for a file count every commit that changed it, the sides of merges included
  (`--full-history`, in a build of the working tree too): without it git, simplifying, follows
  only the side of a merge whose result is that side's, and which side that is depends on where
  the log begins, so a history read a commit at a time was not the one read at once. And where
  the files give an attribute of one value two values (a link's target minted as a missing
  page, then a record of that name), the difference takes the last, as applying the
  transactions in order does. `--check` (`:check?`) derives `to`'s files again from nothing,
  with none of what the replay kept, and compares the store with them.
- **Not onto a later history.** A replay refuses a store that holds a transaction dated after
  the first commit it would bring in (of the transactions that say their `:tx/source`, as all of
  the wiki's do): its history would go backwards, `as-of` a date answering with what came
  after it. A store brought on by the clock — the working tree laid over it, a store brought on
  by `bring!` — is therefore not replayed onto; one made by a replay is brought on by
  the replay, from the commit after its last, and its dates go on from the date a replay of
  the whole line gives the commit before (which a clock that went backwards may have held
  later than the next commit's own): the store is dated as if replayed whole.

Measured on this knowledge base on 2026-12-11, the whole line from `fc8b73e2` (701 commits,
613 of them derived, the 439 entries of `graph/llm/` applied, none failing):

| | time | store |
|---|---|---|
| datascript, in memory | 305 s (0.4 s a commit early in the line, about 1 s late) | 154,157 datoms |
| Datahike, on disk with history | 1,553 s (about 2.2 s a commit) | 2.3 GB in 166,000 files, before garbage collection |

Both end with nothing between the store and the last commit's files. Two replays of the
whole line on datascript gave the same fingerprint (305 s and 337 s). Of a late commit's second on datascript, about a third
is the deriving (the pipeline's joins, the records, the UIs), a quarter what follows (every
object's types and the health checks, worked out over the whole graph), a fifth the
difference. On Datahike the writes are most of it: a commit is about ten transactions (the
difference, the ledger's entries, and the derived layer's several), each written to disk. The
naive way — the whole graph built again at every commit and compared — was estimated at an
hour; the first version of this replay, deriving every file at every commit from a checkout,
took 590 s on datascript.

## A store from git: made by replay, brought on by fast-forward

A checkout's store is made and brought along by the replay (`wiki.graph.forward`,
`wiki store forward`, `ticket:7d4565a9`, the author's instruction, the author's instruction). A clone
with none — a fresh clone, the first worktree, the deployed container's volume when it is
new — makes one where `place` says (`wiki-store/<id>/` in the repository's `.git`, or
`WIKI_STORE`), with the branch's store `b/<branch>` replayed from the graph's origin. A
store the clone has is brought on the same way from the commit after the one it was last
brought to. No store is copied from another checkout or shipped with the container.

- **Every commit is marked, in its own name and with its date.** The replay marks each
  commit it brings in (`mark-on!`, through the replay's dated connection: `:tx/commit` the
  commit, `:db/txInstant` its date), so `reading` finds the store at the checkout's commit.
  The marks are part of the transaction sequence, the same in every path: a store made to
  B at once, one made to A and fast-forwarded to B, and one made again after it was lost
  give the same datoms under the same entity and transaction numbers with the same dates —
  tested by `fingerprint` and by the ids a client holds (each page's entity, each mark's
  transaction), on Datahike on disk. The alternative, marks kept outside the sequence (in a
  file beside the store), was not taken: a mark names the store's own commit and must be
  found in the store's history by any reader. What differs between two stores is only that
  store commit, `:tx/store-commit`, which `fingerprint` leaves out; the store's id and its
  commit ids are its own (the author's instruction). Nothing is dated by the clock, so a store so
  made can always be brought on by the replay, which refuses one with a later date. Each
  mark also holds its generation (`:tx/generation`, "What a client holds", above).
- **The schema first.** A replay onto a store that has the schema's entities brings it to
  the schema before its first step (`wiki.graph.ledger/migrate!`): a step's derived data is
  transacted before the ledger catches up, and data using an attribute the store does not
  yet hold as a reference would keep its temporary id as a string. A migration that adds an
  attribute leaves the store holding the facts one made under the new schema holds: what the
  store held of it undeclared, one plain value, is retracted first where the new schema
  makes it a reference or unique, and written again by the step's difference (the step after
  a migration derives its commit even where the commit changed only code); and what the
  `graph/llm` files the store applied said of it, dropped then as an unknown attribute, is
  applied again in each file's name, date and commit, so that `said:` names it by the commit
  that brought the file, as a store made at once does. The facts, not the numbering: the
  migration and the re-applications are transactions of their own, so the two stores'
  transaction numbers differ from there (the generation, which covers the schema, tells
  them apart), and the ledger counts a file applied again as applied twice. Where the same
  catch-up also renames commits (the line was rewritten), the re-applications, made first,
  keep the name the commit had. And only an attribute new to the schema is *added*: one
  moved to the `llm` layer is *changed*, and what the files said of it is not applied again.
  A re-application is marked (its label, `wiki.graph.ledger/applied-again`): named by an
  earlier commit, it is not of it in time, so a cut for time travel passes over it (`as of`
  that commit is the store as it was then, without what was applied again), and what is
  derived after it is named by the commit being brought in. A store that holds a list of an added
  attribute as a literal (`:damaged`, below) is not migrated but made again.
- **An empty store is told its schema in its first transaction**
  (`wiki.graph.migrate/begin!`): one that holds none of its own is read under the schema
  its handle was opened with, which in a process that has gone on since (a store made again
  after the schema changed) is not the checkout's.
- **What an undeclared attribute cannot hold is left out.** The moldable library's meta
  transaction (from the classpath) writes its own attributes whatever `graph/schema.json`
  says; undeclared, a list of lookup refs would be kept as a literal, which Datahike can
  neither find again nor retract. So wherever the pipeline's transactions meet a schema —
  the fold and a store's difference — a collection value of an undeclared attribute is left
  out (`wiki.graph.core/holdable`), and the attribute arrives whole when the schema declares
  it.
- **A fast-forward is found from the marks** (`standing`): the commits the store marked must
  be how the branch's line begins, and each mark must be the replay's — with a generation,
  dated as the line dates its commit. A store brought on otherwise (by the clock, as the
  first stores were) is retired and made again once; so is a damaged one (`:damaged`: a
  reference attribute holding a value that is no entity's — a temporary id kept as a string,
  which the replay wrote while a step transacted before the store was told the attribute is a
  reference; or an attribute it does not declare holding a list, kept as a literal by an
  older program, which no migration can carry over; `wiki.graph.forward/damaged`). Then only the rest of the line is
  replayed; a store at
  the commit already is left as it is, as is one further on (an older commit checked out).
- **Where it cannot go on** — the line was rewritten, the store is of another history (a
  volume from another clone), or main was merged into the branch and main's commits now go
  before the branch's own — a branch's store is put back where its line still begins
  (`rewind!`: its own state there, or another store's at the merge base, the author's instruction),
  the state it leaves retired. Where nothing reaches the line, main's store is first brought
  on to the last of main's commits on the branch's line and the branch cut there; failing
  that (or where a state to be cut from is no longer kept), the branch begins empty and is
  replayed from the origin. Main's own store is never cut from another's: it begins empty
  and replays its own commits (the author's instruction).
- **One writer from beginning to end.** `forward!` holds the store's lock from where it
  finds the store to the last mark (`locked`, the store read again from the disk as it
  begins): two processes bringing one store on do it one after the other, the second finding
  what the first did — never the same commit replayed twice.
- **Whether a commit is derived** is decided the same however a run begins: the origin is
  derived for itself, any other commit only when it changed something other than code. A run
  that begins later begins with nothing kept, but passes over a commit of code only as a
  whole run does.
- **A step stopped before its mark** (a process killed inside a commit) is undone: the store
  is put back at its last mark (`back-to-mark!`, the state left retired) and the commit
  brought in again whole. Applying only what is lacking would give its transactions other
  numbers than a replay of the whole line.
- **The line is the ledger's** (`wiki.graph.replay/line-of`): main's first-parent line as far
  as the branch has it, then the branch's own commits — less a commit of the branch's own from
  before main was last merged into it, whose files lack what main's line has; what it brought
  comes with the merge, and its transaction files are applied there. On main, and on a branch
  main was never merged into, this is the first-parent line, as before. Each commit is told
  from the one before it on the line, not from its first parent.
- **The deployed container** works on the `agent` branch, into which `scripts/init.sh`
  merges `origin/main` (the author's instruction). Its store is on the mounted volume
  (`WIKI_STORE`), so it outlasts the container, and the replay from the beginning is paid
  once. The order is the line's above, not the transactions' time stamps, as the operator
  confirmed (the author's instruction): it is the same in
  every clone, needs no clock, and makes the agent's store main's history up to the merged
  commit — the same ids as main's store for everything main has — followed by the agent's
  own. After each merge of main, `wiki store forward` puts the agent's store back where its
  line still begins and replays main's new commits and the merge: the cost of what is new,
  not of the history. Main's store (`b/main`) is live while `origin/main` is there, though the
  container has no local main: a branch is live when `refs/heads/<name>` is, or when it is
  main and origin has it (`branches/main-ref`), so a sweep never retires it. When the volume's store and the checkout disagree, the store is
  retired and made again as above. `init.sh` runs it after each merge, through `bin/wiki
  build-index --wait` (the image has Datahike since `ticket:eb90c844`); the store is on the
  volume with the clone's `.git`.
- **Measured** on 2026-12-11 on this knowledge base, a store on disk: `wiki store forward`
  making main's store to the 16th commit of the line from the origin took 31 s (16 commits,
  12 entries of `graph/llm/`), and bringing it on by 10 more 15 s (1.5 s a commit, marks
  included; a commit of code only 2–116 ms), 81 MB; finding the whole line (743 commits) and
  what each changed, 0.6 s. `wiki store` then read the checkout from that store.
- **`wiki replay --store DIR` is not a checkout's store**: it makes a bare Datahike database,
  with no branches and no marks, for measuring and comparing; `branches/open` does not find
  it there.

### A lost store is made again

A store that is lost — `.git/wiki-store` deleted, a new clone, a new container — is made again
from git, which is the backup; no copy of a store is kept (the author's instruction,
the author's instruction). `bin/wiki build-index` does it (or `bin/wiki store forward`, by hand;
[[command-reference]]), the deployed container's `scripts/init.sh` among them, whose image
has Datahike since `ticket:eb90c844`: it opens
the clone's store under a new id, cuts the branch and replays the line, marking each commit,
and the checkout is read from it at once. A client that holds ids from the lost store
(the author's instruction) sees:

- **The same**: every page's entity number, each mark's transaction number, commit and
  generation, every commit's date, an object's history, and the facts it named by
  `said:<commit>/…` — a fact since retracted still resolving as retracted. The store's
  `fingerprint` is equal, and so a copy held as (git commit, transaction, generation) is told
  `:same` or `:behind` exactly as before.
- **Different**: the store's id and Datahike's own commit ids, which a client does not hold
  (review item `6e4f1cf8`, answered: the author's instruction), and a retired branch, which is not remade — git does not
  hold it, so an id that only it had is not found.

Tested in `test/wiki/graph/remake_test.clj` on a fixture history (a merge, a deleted page, a
code-only commit, a clock that went backwards): two replays in memory on either engine, and,
under `wiki.on-datahike`, a store on disk with a retired branch, deleted whole and made again by
`forward!`. That a store forwarded A to B is the one made at once is `forward_test`'s.

## The graph a command reads

The graph is no longer rebuilt from the files on every `build-index` (`ticket:eb90c844`,
the author's instruction, the author's instruction, the author's instruction). It lives in the clone's store,
where each commit is applied once by the replay; what a command reads is that store's value
at the commit checked out, with the rest of the checkout laid over it, exported to
`graph/db.json` (`wiki.graph.present`). Git stays the graph's source and its backup: a store
is only ever made from git's history (the author's instruction).

- **Apply what is pending, then read.** `build-index` brings the store of the branch checked
  out to its head (`wiki.graph.merge/along!`: the merges still to come compared first, then
  the replay — "Merging", "A store from git"), tidies the store when it wrote
  (the author's instruction), and reads the present (`reading`): the store at the commit checked
  out, with the checkout derived again and laid over it, never transacted. That value,
  exported, is `graph/db.json`; `index.md` and the search index are written from it as
  before.
- **A store is made only when asked**: `build-index --make` (which `scripts/init.sh` runs)
  or `wiki store forward` — a replay of the whole history, half an hour and some 3 GB here.
  Without one, `build-index`, every other command and the hooks fold the graph from the files,
  as `build-index` did before, and `graph/db.json` says why (`"no_store"`).
- **Every command that reads the snapshot does the same first** (`graph-query`,
  `graph-check`, `check-links`, `draft-graph-tx`, `connections`, `distance`, `ask`,
  `render-page`, `share`, `ui`, `summaries`, `edge`: `:graph? true` in a command's spec, so a
  plugin's command can say it too). The `store` commands work on the store itself, and the
  searches read `search-index.json`.
- **What git does not hold is laid over too.** The ingest queue (`.wiki-ingest/`, local
  state the pipeline loads) and what the program derives from its own resources — the UIs
  it ships (`wiki/ui/` on the classpath), the framework's documents, a change to the
  deriving code, a plugin — are not in any commit the store applied. So every reading
  derives the checkout again and lays the difference over the store's value, even where git
  says nothing changed; where nothing differs the value is the store's own.
- **Every write of `graph/db.json` is through a file of its own**, moved over the snapshot
  when whole (`wiki.graph.present/write!`): two writers of one process — the server's
  cleanup rebuilding the index while a request refreshes the snapshot — once shared a temp
  file named for the process, and the second's move found it gone, stopping the cleanup
  (the author's instruction).
- **Nothing is done where nothing changed.** `graph/db.json` begins with what it was made
  from (`"present"`), and a command asks for the same, without opening the store, and goes
  on with the snapshot as it is where they agree: the commit checked out; a hash of what
  `git status` says of the files the graph is derived from, with each such file's size and
  time (a page edited again is another state; so is `index.md`, a page the graph reads); the
  ingest queue's files (`"local"`); the program (`"program"`: the classpath's entries under
  `wiki/` and `co/fwoar/` — a directory's files by size and time, a jar by its own — and the
  knowledge base's `plugins/`); which store (`"store"`: its place and its stores' ids); and
  which engine (`"engine"`: `GRAPH_STORE`'s, "One switch").
  It records too where it was read from, the store's identity — the git commit, transaction
  and generation a client's copy is named by — and whether it is the whole of the present.
  `--again` derives and reads everything again.
- **The git hooks bring the store on after the fact** — a commit, a merge, a checkout of a
  branch, a rewrite — as a convenience: `scripts/git-rules.sh` puts one line at the head of
  each of `post-commit`, `post-merge`, `post-checkout` and `post-rewrite`, beside git-lfs's
  (never in its place: git-lfs's last command still decides the hook's status; git-rules.sh
  installs git-lfs's hooks first, since `git lfs install` refuses a hook that is not only its
  own, and after that sets its filters only). The line calls `scripts/graph-hook.sh`, which
  starts `bin/wiki build-graph --hook` detached, git's own variables unset, its words going
  to `.git/wiki-graph.log` (kept to its last 256 KB). It never fails a git operation and
  makes no one wait. **It writes `graph/db.json` and nothing tracked** — not `index.md`,
  which would dirty the tree under every session a moment after a git command; that is
  `build-index`'s. **It never makes a store**: `git worktree add` and a first `git switch`
  fire it too. **One runs at a time**: where another hook's run is waiting or running it does
  nothing, and that one asks again when it is done whether the checkout moved meanwhile; a
  run that waited for the store asks again, with its lock held, whether the snapshot is the
  present already. It is not run where the program itself runs git (`WIKI_RUNNING`, which
  `bin/wiki` sets: a merge's step makes temporary checkouts — and the server's own commits
  of uploads, which the next command or hook applies), on a detached HEAD, or for a checkout
  of files.
- **The server never applies.** What it writes (a save, an annotation, a filed answer, an
  upload it commits) reaches the snapshot by its debounced rebuild: the store read with the
  rest laid over, `graph/db.json` written, and every request answered from the snapshot it
  has until the new one is there. **What it serves is the store's value itself** (under
  `GRAPH_STORE=datahike`; `wiki.graph.present/snapshot`), laid over and cut as the file is,
  never the file loaded into a second engine: the reading its rebuild made, or, where another
  process (a command, a hook) wrote `graph/db.json`, the store read again. A command that has
  just written the file reads the same value (`wiki.graph.store/load-db`); one that found the
  file the present already reads the file. So no page read waits on a run that holds the store's
  lock, however long; the commits are applied by the commands and the hooks, in their own
  processes. A server started where `graph/db.json` is not the present reads it again at
  once, in the background.
- **Several sessions in one checkout.** Whatever writes the store takes its lock, a file
  beside the stores, and reads the store again under it; the second of two processes finds
  what the first applied ("A store per branch"). A command does not wait for another's run:
  it tries the lock, and where another holds it, lays over what that run has not applied
  yet — the same graph, its new numbers provisional — and marks the snapshot not whole, so
  the next command applies it. Only the hooks and `scripts/init.sh` wait (`--wait`), in the
  background. There is one lock, taken in one order, and the file lock goes with its
  process: a run killed halfway leaves the store to be put back at its last mark by the
  next ("A step stopped before its mark"), never a lock no one can take. `graph/db.json` is
  written beside and moved over, so a reader never sees half of one, and two writers leave
  one whole file. Git commands the program runs to read take no optional locks
  (`--no-optional-locks`), so a `git status` of the graph's never makes another session's
  `git add` fail on `index.lock`.
- **Where there is no store to read** — `GRAPH_STORE=datascript`, a directory that is not a
  git repository, or whose history has no graph yet (what `wiki init` makes) — the graph is
  folded from the files, `wiki.graph.core/build-db` as before; `graph/db.json` says so
  (`"from": "files"`, and why).
- **A store that cannot be read is said, never taken for none.** The graph is folded from the
  files meanwhile, but the snapshot records the error and the store's place (`"read_error"`,
  `"store_place"`), is never the whole of the present (the next command tries again), and
  `check-links` says "the store at … could not be read". A damaged store may never answer
  Datahike's question whether it exists: a store is given a minute to open, and past that it
  is one that cannot be read. One that cannot be brought on is
  read with the rest laid over and said the same way (`"apply_error"`).
- **What it does not undo.** A merge whose two sides' transaction files conflict is not
  applied ("Merging"): the snapshot is the store's at the commit before, nothing laid over,
  until a transaction file settles it, and `build-index` says so. A store that cannot be
  brought on (main's line rewritten) is reported and read with the rest laid over; `wiki
  store forward` after `wiki store cut --again` makes it again.
- **What the portable sides read** (the author's instruction): the browser, the edge Worker, node
  and the native core load `graph/db.json`, datascript's form, and ask the server for the
  past. Of the transactions it keeps only what they are asked about
  (`wiki.graph.present/portable`): one that asserted a fact that stands, or that one refers
  to (`:tx/amends`), or that names the pages a judgment was made on (`:tx/basis`, which the
  staleness check reads), with the transaction before each of them that names a commit (a
  fact's commit is that of its transaction or the last before it: `said:` references are
  made alike on every side) and, for a file, its own after the refs it minted. Marks,
  superseded and derived transactions are the store's bookkeeping, and a transaction's
  Datahike commit and generation (`:tx/store-commit`, `:tx/generation`) are left out: a
  client names its copy by the snapshot's `identity`, the same name the store answers a copy
  by ("What a client holds"). It still keeps more than a fold does — the commits the
  History view and `said:` references read. The server serves the store's value cut the same
  way (`served-value`: read through a filter, nothing copied or written), so it holds
  the datoms the file holds and the server and the browser draw the same HTML, under either
  value of `GRAPH_STORE` (`test/ui/run.sh`, which fails where the clone has a store,
  `GRAPH_STORE=datahike`, and the graph was folded).

### Measured

`bin/wiki build-index` on this knowledge base (2026-12-11, one machine, JVM start included;
the search index is written each time, about 4 s of it):

| | before (the fold, every time) | after (the store) | after, always laid over and trimmed |
|---|---|---|---|
| nothing pending, nothing changed | 11.8 s | 7.3 s | 7.7–10.2 s |
| one page edited, not committed | 11.4 s | 19.2 s (laid over) | 18.8–21.0 s |
| one file added to `graph/llm/`, not committed | 15.2 s | 18.7 s (laid over) | 40.4–44.1 s (the machine's load 55–91; one rebuild alone 14.6 s at load 23) |
| a commit to apply (a merge of main's) | 11.8 s | 50.6 s, once; then 7.3 s |
| a clone with no store | 11.8 s | 1,802 s, once (the replay of the whole line); then 8.7 s |

The replay of the whole line (`store forward`, 771 commits, 450 transaction files) took
2,021 s and makes a store of about 3 GB. What is not committed costs more than the fold
did, being read from the store and laid over (`db-with`), and goes once it is committed;
a snapshot read from the store held, before it kept only what a portable side reads, 164,571
datoms (7.6 MB) against the fold's 123,695 (5.5 MB); trimmed, 132,918 (6.1 MB). On this
knowledge base the overlay is never empty: the replay derives each commit in a checkout of
its own, where git-lfs's files are pointers, so 24 facts of LFS-tracked files (their word
counts, the pointer's 13; org-roam ids missing) and 3 `:embed/stale` differ from what the
working tree says until they are laid over. The store holds what the pointers say: a replay
that smudges its checkout would make it hold the files' (not yet done).

### Random histories, the old build as the oracle

`test/wiki/graph/generative_test.clj` (the author's instruction, `ticket:cbfc5a11`) checks the
store against histories no one wrote by hand. test.check makes a history as data — a short
vector of operations, each a commit in a temporary git repository: pages written, linked and
deleted; judgments filed in `graph/llm/` (a type, an alias, a relation, one by an attribute
the schema lacks yet); a commit of code only; an attribute given back to the schema that it
was made without (`:moldable/exemplifies`, a reference the classpath's UI vocabulary
asserts, as it came in `0fa66966`; `:moldable/address`; the LLM layer's `:rel/opposes`; a
new one); a namespace added to `namespaces.json`; a side branch's life as one operation —
begun from main, one or two commits on it, one on main (a schema change among them), then
merged into main, main merged into it, or both, and maybe deleted; a commit whose files
cannot be derived and the one that mends it; a large file's pointer and a symbolic link; a
clock gone backwards. With it come after which operations a second store is brought on
while the history is made, whether one of those steps is stopped before its mark, the ages
of branches retired before a tidy (89, 90 and 91 days among them), and whether the store is
lost and made again. Over 300 generated cases: 174 side branches, 117 merges into main and
113 of main into a side (each with the side's store made before), 186 steps of main's store
taken under an older schema or `namespaces.json` than the final.

**The oracle is the old build**: at a commit, the pipeline over that commit's files in a
checkout of it (as git holds them), then `wiki.graph.core/build-db` — the schema, the
pipeline's transactions, `graph/llm/` in filename order, what is derived — under the schema
and `namespaces.json` the store was made with (found from the mark's generation). A store
and the fold are compared by named facts (`wiki.graph.layer/facts`), never by numbers. A
judgment of an attribute of one value is said once per history: filename order and the
line's order would otherwise decide between two, which is not the store's to settle.

Each case is observed once and every property reads its part. Under `wiki.on-datahike`
(stores on disk, through `forward!`): **the routes agree** — a store made at once, one
brought on as the history is made (main's after the chosen operations, a side branch's
after its commits, after main is merged into it and before it is deleted: so the rewind,
the cut made again and the retirement of a deleted branch are taken; each step under the
schema of then, which its marks' generations are checked to say) and one remade after its
directory was deleted have the same fingerprint, entities and marks (commit, transaction,
generation) where every step was made under the final schema and `namespaces.json`, and
otherwise the same marks as far as the present was the same and other generations after; **the store is the fold at every
mark** (as of the mark; a ref minted before its namespace was named keeps what it was minted
as, as above); **a copy is told what it holds** — a copy taken at a mark of one store and
shown to another is told `:same` or `:behind` exactly when the other's state at that commit
and transaction is the same data; **the store always reads** at every mark; and **`tidy!`
keeps what is needed** — every state of a live branch and of one retired within 90 days
reads the same after it, and one retired 91 days ago or more is removed (judged by the ages
the case gave, as `forward_test` gives retirement dates). A fold that fails fails the
property, unless the history broke that commit's files. Under `clojure -M:test:run-tests` (datascript, no history): a replay at
once and one in chunks are the same store, and each chunk's end is the fold of its commit.

- **Run larger**: `WIKI_GEN_TRIALS=<cases per property>` (default 5 on Datahike, 15 on
  datascript) and `WIKI_GEN_OPS=<the longest history>` (default 6).
- **Rerun a case**: a failure prints its `:seed`, the shrunk case (the operations, as
  vectors to read) and the case it was shrunk from; `WIKI_GEN_SEED=<seed>` runs the same
  cases again (the default seed is fixed, so the default run is the same every time). A
  shrink keeps the kind of problem it began with, and a problem that is a case found
  already (`unknown`) does not count, so a new failure is shrunk to a case of its own.
- **Written cases** (`written`) run beside the random ones every time, so the default run
  always has a store brought on under an older schema, a namespace added on the way, a
  merge each way with the side's store made before main is merged into it, and a schema
  change merged into a side branch that is then deleted.
- **What a case found stays**: `found` in the namespace holds each case a property found,
  shrunk, with what it showed, and `the-cases-found-hold` runs them every time. The first,
  on 2026-12-11 (main at `fe325be7`), is one operation: a store forwarded from the origin
  under a schema without `:moldable/exemplifies` — which the classpath vocabulary asserts
  all the same, kept as a literal list of lookup refs — across the commit that gives it to
  the schema as a reference fails: "Lookup ref should contain 2 elements"
  (`ticket:eb90c844` mends it). The second, the same day (`WIKI_GEN_SEED=7`,
  `WIKI_GEN_TRIALS=25`), is three: a judgment by `:rel/opposes` filed while the schema lacks
  it, then the schema given it; a store forwarded across that commit never has the
  judgment, which the store made at once and the fold have — the migration does not apply
  again what the ledger dropped. The third, the next day, a written case and on both
  engines: a ref the LLM layer minted, then linked from a page, keeps its `finding:minted`
  in a store replayed along the history; the fold has none. The fourth (`WIKI_GEN_SEED=4242`,
  `WIKI_GEN_TRIALS=25`): a side branch's store cut from main's, made under a schema with
  `:moldable/address`, and brought on under the side's schema, which lacks it, loses what
  the pipeline says by it, which a build of the side's commit keeps. All four fail on main
  until mended. The fifth (`WIKI_GEN_SEED=13`, `WIKI_GEN_TRIALS=25`, Datahike) is
  `ticket:d220094e`'s: on a side branch main is merged into, a merge whose files equal the
  commit before it was not derived. The sixth (the same seed, with that mended) is the third
  and fourth in one commit — a stale `finding:minted` and what `:moldable/address` says lost
  by a cut — which `unknown` knew only one at a time (`ticket:6bcbd488`). Since then a case
  is said of one differing fact at a time, and a store that differs from the fold is known
  when each fact missing or extra is explained by some case; a fact none explains still
  fails. The third case no longer
  excuses anything (`ticket:9f27534d`): replayed on both engines, the store and the fold
  agree on a minted ref later linked from a page, so a `finding:minted` a store has and the
  fold has not now fails like any other difference.
- **What it costs** (2026-12-12, on the operator's laptop): about 2.7 minutes added to the
  Datahike suite (5 random cases in 95 s — two or three stores on disk each, a fold at every
  mark — and the written and found cases), about 2 minutes to `clojure -M:test:run-tests`
  (15 cases and the same). Run larger, a case takes some 13 s on Datahike, and shrinking one
  that fails three to four minutes.
- **The stores in it are quicker than in use**: they hold a larger cache
  (`:store-cache-size`) and do not sync each blob to the disk, through the adapter's config
  (`quicker`). Datahike's default cache of 1000 index nodes made each commit read the index
  from the disk again, and the syncs took 40% of a case: with both, a case's stores take about a third of the time they would — how fast and how durable, not what is stored.

## The moldable UI is in the graph

Besides nodes, types and attributes, the graph has the parts of the moldable UI itself —
documents, views, components, commands, capabilities — as entities under `:moldable/*`
(layer `pipeline`: the transaction "moldable UIs", from `co.fwoar.moldable.meta`), with what
is made of what (`:moldable/uses`) and what needs what (`:moldable/needs`). See [[moldable-ui]]
(the author's instruction).

## Sources

- `test/wiki/graph/remake_test.clj` (a lost store remade, on both engines)
- [[facts#f9185601]] (this documentation came with the tool)
