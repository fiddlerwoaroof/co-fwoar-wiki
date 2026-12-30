# Clojure Backend

The wiki's tooling was rewritten from Python and JavaScript into Clojure. The
[[graph-store]] went first, as a pilot (the author's instruction); the rest of the backend
followed on the JVM, in phases, with Python removed only at the end
(the author's instruction).

## The goal: one binary, any knowledge base

The long-term aim is to separate the [[viewer]] and infrastructure from the knowledge
base, so that a single binary can be run in any directory laid out as one
(the author's instruction). The port is built around that from the start:

- **One entry point.** `wiki.main` takes `wiki [--root DIR] <command> [args]`. Commands
  were added to it as scripts were ported; there are no per-script launchers.
- **Everything resolves against the knowledge-base root**, which is `--root`, else
  `$WIKI_ROOT`, else the working directory (`wiki.namespaces/*root*`). Nothing is resolved
  relative to where the code lives. The Python scripts did the opposite: each found the
  repo from its own file path.
- **One jar.** `clojure -T:build uber` writes `target/wiki.jar` (about 47 MB with the viewer
  and the document parsers inside; built beside it and renamed into place, so a running server
  keeps the jar it started with and is not broken by a rebuild, the author's instruction), which needs
  only a JVM: `java -jar wiki.jar build-index` inside a knowledge base, or with
  `--root DIR` from anywhere.
- **No node at runtime.** The graph store's core is portable Clojure, so the JVM applies
  the transactions and writes the snapshot in-process instead of shelling out to
  `scripts/graph.cjs`. The file it writes is the same one the node CLI reads.
- **The graph's store is Datahike** (`ticket:eb90c844`; [[graph-store]], "The graph a
  command reads"): the program runs with it — on `bin/wiki`'s classpath (`deps.edn`'s `:run`
  alias), the jar's and the image's (`build.clj` takes the `:datahike` alias's), the tests'
  (`:run-tests`) and `bin/repl`'s. It is kept out of `:deps`, from which shadow-cljs builds
  the browser's bundles: datascript there needs its own sorted set, whose place Datahike's
  takes on the JVM. The libraries do not depend on it. `build-index` applies what is
  pending to the clone's store (`wiki.graph.present`) and writes `graph/db.json` from it,
  datascript's form, for the browser, node, the native core and a share's mirror; the server
  serves the store's value itself and reads the past from the same store. Nothing rebuilds
  the graph from the files but `build-graph --from-files` and a directory that has no store.
- **One switch, `GRAPH_STORE`** (`wiki.graph.engine`; [[graph-store]], "One switch";
  the author's instruction): `datahike`, the default where Datahike is on the classpath, is the
  above; `datascript` opens no store and folds the graph from the files, in memory, with no
  past. Anything else is refused by `wiki.main` and `(go)` before anything runs. It is read
  from `wiki.env`, so it can go in `.env`.

**The jar now carries the viewer.** `clojure -T:build uber` copies `viewer/` into the
jar, and `serve` takes the viewer's files from `--viewer DIR`,
else `<root>/viewer`, else the copy inside the jar. Run against a copy of this
knowledge base with no `viewer/` directory, `java -jar wiki.jar --root DIR serve`
served a working viewer in Chrome: the graph explorer, a wiki page with its backlinks
and graph panel, and no page errors.

A knowledge base, for these purposes, is a directory with `wiki/`, `raw/`, `sources/`,
`annotations/`, `graph/` (`schema.json`, `llm/`), the federated caches, `index.md`,
`log/`, `facts/` and `models.json`. Its namespaces are not a file of it: they are made
from the program's own and its graph's (`wiki.namespace-set`: the federated wikis its
transactions assert, a namespace for each kind of entity — [[viewer]], "Namespace
registry"; the author's instruction, the author's instruction). Not yet separated: `graph/schema.json` is
configuration that still lives in the knowledge base with no built-in default. (A knowledge
base older than this, with a `namespaces.json` of its own, is still read from it.)

## Capabilities

The Clojure server checks **capabilities**, as macaroons (the author's instruction). The Python
server checked nothing: anyone who could reach it could edit pages, annotate, file
answers and spend on the paid models.

**Designation is confined to namespaces.** A token's operations say what its holder may
do; what it can *name* is bounded separately, by `wiki.namespaces/readable-file`, which
every read by a client-supplied ref goes through (MCP `read_page`, the Ask engine's
`read_page` tool). A ref designates an object inside its namespace's directory — `raw:x`
under raw/, `source:x` under sources/, a wiki ref under wiki/ — with symlinks followed,
and the specials `index`, `log` and `facts` name their fixed files. Nothing outside the
namespaces can be named: `.wiki-secret`, `.env`, `.git` and the code are not addressable
at all. Until 2026-11-18 the check only kept a ref inside the knowledge-base root, so
`raw:../.wiki-secret` read the root secret through MCP `read_page` (any `mcp` token could
then mint itself a full one) and `source:../.env` the API keys; found and fixed the same
day the author's instruction. A `raw:` symlink out of the repo (into the operator's notebook) is not
readable this way either.

A token is an identifier, a list of caveats and a signature that is an HMAC chain over
them, keyed by a root secret. Only the secret can mint a token; anyone holding a token
can append a caveat, because the new signature derives from the one the token carries;
nobody can remove one. Every caveat must hold, so caveats only ever restrict, and a
holder can hand on a narrower token without asking the server.

| Caveat | Meaning |
|---|---|
| `allow read,annotate` | the operation is one of these |
| `ns wiki` | for an edit, the page is in one of these namespaces |
| `model gemma4` | for Ask, the model is one of these |
| `before 2026-12-31T00:00:00Z` | not after this time |
| `ref a,b` | the page read is one of these (`cap mint --ref`; what a share link's token carries) |
| `endpoint <id>` | the request came over Iroh from this endpoint, as the connection proved it: a paired device's token ([[moldable-native]]) |
| `once` | the token is being spent: holds only on a route that revokes it as it uses it (`/api/pair`) |
| `confine <prefixes> <owns>` | the request is for a page, and a page whose ref begins with one of the prefixes is one of the owns or under one (`own/…`). Like `ref`, it never opens what serves everything. It holds also for a request the application says reads nothing (`:reads-nothing` in the context, never from what a client sent: the embedding of a query's text, whose hits are each then asked as a read), so a world's search may be semantic; `ref` and `act` do not (the author's instruction, ticket:9d4f0dfd). A world's token carries it: `confine frame:task-,task: <its frame>,task:<its task>` (frame-store-harness-for-llm-agents) |
| `act write=wiki/a.md,stage=b,…` | the request says what it does and to what (`:act`, `:ref`), and that pair is listed; one that names no act is refused. What a world's plan is made into, applying it: its steps' acts and nothing else, never a path outside wiki/ (`wiki.frame-write/caveats`; frame-store-harness-for-llm-agents, the author's instruction) |
| `note …`, `mode …` | labels; always hold (`mode` is a share's `page` or `viewer`, or a pairing token's `device <ops>`) |

An unknown caveat fails closed, and so does a caveat of more than one line. **One text
names one token** (`co.fwoar.moldable.cap/decode`): after the prefix, base64url and nothing
else (padded, if at all, as its length asks); UTF-8 with nothing malformed; one JSON object
with nothing before or after it and no control character in it; `i` and `s` strings, `c` an
array of strings, none with half a surrogate pair; and a signature is pairs of
**lower-case** hexadecimal digits, as the keeper writes one — the same bytes in upper
case are no signature (they used to be found authentic, by the server and the Worker
alike: a token had as many texts as its signature has letters, and whatever names a
token by its text named one of them), and a token whose signature is written otherwise
is not narrowed either (`attenuate`), since the narrowed token's signature would be
written anew and found sound. Anything else is no token, and `decode` never throws. The edge Worker reads tokens
with code of its own, and a differential fuzzer holds the two readings to each other
(`clojure -M:test -m wiki.cap-fuzz`; [[share-edge-mirror]], "The two checks are fuzzed
against each other", the author's instruction). The operations, and the routes that need them:

| Operation | Needed for |
|---|---|
| `read` | every GET that reads the knowledge base: pages, the files a ref designates, listings, page source, the model list, `/api/search`, `/api/graph`, `/api/neighbours` (what is like a document, from the committed vectors: nothing is embedded — [[moldable-ui]], `ticket:e48e9848`, the author's instruction); over every namespace, also the POSTs that only read the graph (`/api/ui-applicable`, `/api/ui-attributes`, `/api/ui-draft`); and the drawings that are posted for, cut down to the reader as a GET's is (`/api/ui-panes`, `/api/ui-records`, and `/api/ui-view` — one view's data, or a port's pane of it, `ticket:c9519085`, `ticket:aec13c06`, [[moldable-ui]]) |
| `fetch` | fetching a federated page that is not cached yet |
| `embed` | `/api/embed-query`, and the semantic side of `/api/search` |
| `ask` | `/api/ask`, `/api/ui-prompt`, `/api/ui-explain` (the `model` caveat applies); and reading the recorded Ask runs and their tool calls, wherever the graph is read — a token without it is given the graph without them ([[viewer]], "Every run is recorded"; the author's instruction) |
| `mcp` | `/mcp` — opens the endpoint, grants no reads: each tool call needs `read` (below) |
| `annotate` | creating, editing and trashing annotations |
| `edit` | `/api/save-page` (the `ns` caveat applies) |
| `file` | `/api/file-answer` |
| `share` | `/api/share`, `/api/share-preview`; and reading which lists are shared, the peers and what each decides (`wiki.restricted`; [[share-edge-mirror]], "Shared lists") |
| `design` | `/api/ui-save`: writing a [[moldable-ui]] document (`ui/<name>.edn`) |
| `ingest` | `/api/ingest-file`, `/api/ingest`: uploading sources into `raw/` for the [[ingest-queue]] |
| `pair` | `/api/pair`: a device pairing over Iroh, with a pairing token that is spent (`once`) |
| `change` | `/api/change`: one attribute of the object a view presents, from one value to another. Always asked of the request's token **narrowed to that object** (its `Moldable-Scope` header; `wiki.cap/scoped?`), never of the token as it came; a change with no scope is refused ([[moldable-ui]], "A view changes the object it presents"). Also `/api/ticket-start`, `/api/ticket-done`, `/api/ticket-drop` and `/api/review-resolve` (`{object, text}`): a ticket taken, closed or dropped and a review item resolved from their documents, asked of the token narrowed to the object the body names ([[tickets]], [[review-queue]]; `ticket:70d62a9f`) |
| `world` | the world's MCP tools, `frame_instantiate`, `frame_agenda`, `frame_read`, `frame_fill`, `frame_patch`, `frame_excuse`, `frame_switch`, `frame_finish`, `frame_judge` and `frame_call` (`wiki.frame-world`, `ticket:b4dbca50`, `ticket:9f2a17e4`, `ticket:4292063f`, `ticket:ef514889`; `frame_judge` asks it of every world it judges): asked of the request's token with the world's frame as its ref, beside the `mcp` that opens the endpoint. A world answers only the token that opened it (matched by id). What it reads it reads under that token narrowed to it for each call (`wiki.frame/world-token`, the `endpoint` of a device's token kept), and what it writes is proposals on the stage (frame-store-harness-for-llm-agents) |
| `apply` | `/api/frame-check`, `/api/frame-apply`: a world's plan checked and recorded, then applied — each step only as the request's token narrowed to the plan's acts (`act`) allows (frame-store-harness-for-llm-agents, "Applying a world: the plan made a capability"; `ticket:b6474c8d`) |

**No ambient reads.** Reaching `/mcp` or `/api/ask` gives the engines behind them no
authority of their own: they read on the caller's behalf, so every read is checked against
the caller's token (`wiki.server/read-authority`) the author's instruction. `read_page`, the Ask engine's
`read_page`/`ask_gemma` tools, and retrieval (MCP `search`, the model's `search_wiki`, Ask's
seeds and its `index.md` catalog) each test a `read` *of that page*, with its namespace and
ref in the context, so an `ns` caveat now binds reads here as it does edits, and search
results the caller may not read are dropped before any is returned. `graph_query` (MCP and
Ask) can't be filtered down from, so it needs read over every namespace: no `ns` caveat, or
`ns *`, and no `ref` caveat. `ask_wiki` needs `ask` with the MCP model; semantic retrieval
needs `embed` (without it, search is lexical, and MCP `search` says so in a first line, as
it does when the embedder is down; `ask/retrieve` records why in its result's metadata,
`:lexical-only`) the author's instruction. Tested with a capability matrix on a scratch
knowledge base: `mcp` alone reads nothing; `mcp,read` reads pages and the graph but cannot
ask; `ns raw` hides wiki pages and the graph; a page-limited (`ref`) token is refused at
`/mcp`, as at every route that serves everything.

### Every address is a row of one table

**The server's policy is declared once, in `wiki.access/routes`, and the server asks it
before it does anything for a request** (`wiki.server/gate!`; `ticket:9adb8810`,
the author's instruction). A row names an address (its method and path — exact, a prefix or a
pattern — or the class of thing it is), the operation it needs (`:needs`), what the
operation is asked with (`:ctx`: the model named, the namespace of the ref saved, that the
token is spent) and what the route asks besides as it reads (`:then`: read of the whole
graph; a read of each ref it touches; `change` of the token narrowed to one object; that
its answer is made from the graph cut down to the reader). **An address with no row is
refused**: an unknown POST is a 404, and a GET that no row names is answered only as one
of three classes, each a row too —

- **`:viewer-file`**: a file of the viewer's own (scripts, styles, typefaces; a theme's).
  Open to anyone: it holds no content.
- **`:file`**: `/raw/<path>`, a second spelling of the file of `raw:<path>` — kept for what a
  framed document links to, which is relative to its own address and carries no query. The
  request is asked a read *of that ref*. **There is no other address of a file by its path**
  (`/wiki/<ref>.md`, `/sources/…` and `/index.md` are 404 since `ticket:65f104f2`), and no
  file is served because it is on disk: `graph/db.json`, `search-index.json`,
  `models.json`, `graph/stage.json`, a transaction file, the schema, `embeddings/`, `ui/`,
  `scratch/`, `libs/`, `plugins/` and `deps.edn` have no address at all — to any token;
  what a client needs of them it asks a route for (`/graph.json`, `/api/search`,
  `/api/models`, `/api/ui`), which answers under the request's authority.
- **`:page`**: an address the viewer shows. The frame is open (signing in happens in it);
  the page is drawn only for a request that may `read`, from what it may read. A ref's
  address is one of these, and answers in more forms than the page (next).

### A ref's file is a form of the ref

**The capability that opens a ref in the viewer opens its file, and nothing else does**
(the author's instruction, `ticket:65f104f2`). A ref has one address and one check
(`may-read?` of `wiki.server/read-authority`: the ref's own operation where
`wiki.restricted` names one, else a `read` with its namespace and ref), and is answered
there in one of three forms (`wiki.forms`, portable: the server and the share edge
mirror's Worker both ask it):

| Form | Asked for by |
|---|---|
| the viewer's page | `Accept` naming `text/html`; `*/*`; no `Accept` |
| the file itself — a raw file's bytes, an extraction's text, a page's Markdown | `Accept` naming its type (any text also as `text/plain`); or `?source=true`, whatever `Accept` says |
| what the graph says of it, as JSON (`{"ref", "says": {attribute: [values]}, "source", "links": {ref: address}}` — `source`, the text of the ref's file as `?source=true` gives it to this reader, left out where the file is not text (the author's instruction); `links`, what the page links to that the reader may open, each with its address: [[share-edge-mirror]], *No trace of a link that leads outside*), from the graph as the request may read it | `Accept: application/json` |

Of the forms wanted alike the page is given, so a browser, a link's previewer and the
mirror's own pulls, which take anything, get the page; an image or a stylesheet named by a
page is asked for as one and is the file. `?source=true` is for what a browser asks for by
itself, where nobody sets a header (the author's instruction). Every answer says `Vary: Accept`. What may not be read
is 404 as a file and as JSON, not told from what is not there; an extraction's capability
does not open the raw file it was made from: each is a ref of its own. The viewer's frame
for a PDF or a saved page still names `/raw/<path>`, so that a link followed inside it
stays in the file.

`access_test`'s `every-form-of-a-ref-opens-or-refuses-together` asks a page, a page outside
the share, a raw file and an extraction in every form as every kind of token, and holds
each answer to that of the view. Before, a file asked for by its path was checked without
its namespace, so a token kept to `ns wiki` could fetch a raw file the viewer would not
show it.

Before this the last branch of the GET handler served any file under the root that was not
hidden, after one `read` check for the whole request. `GET /graph/db.json` therefore gave a
visitor with no token the Ask runs, their tool calls, the shared lists and the peers that
`GET /graph.json` withholds, and gave a token that may not read the whole graph the whole
graph; `/models.json` gave the addresses of the operator's model servers; the program's
source, a world's log and the stage were readable too.

What a request is asked by how it came is in the same namespace (`transports`): over Iroh
nothing is anonymous, and but for pairing a request's token must allow `read`; the share
listener answers share links by GET and nothing else. A share link is one row: its name
stands for its token, which alone is asked ([[share-edge-mirror]]).

**Pages are public by default; only what is restricted blocks `read`**
(the author's instruction). The table has one switch (`wiki.access/defaults`), set as the
operator decided:

| Switch | Set to | The other setting |
|---|---|---|
| `:anonymous` | `"read"`: a visitor with no token reads pages and what the viewer needs to draw them (`serve --anonymous OPS` widens it for one server) | `"none"` (`serve --anonymous none`): a visitor is given the viewer's own files and the empty frame, and nothing of the knowledge base — every reading route answers 403, a file 404 |

A token's `ns` caveat binds every read, by address or not: one kept to `ns wiki` is refused
raw and extracted files, their folders' listings, their sources for the editor and the
federated pages, and is given the catalog and the backlinks of what it may read. (A second
switch had left reads by address unbound; it went with `ticket:65f104f2`. A visitor with no
token still reads whatever is public.)

What is public is the pages. What is not a page stays behind its operation, each said in
one place: a kind of object that asks an operation of its own is a row of
`wiki.restricted/needs` (an Ask run `ask`; a shared list, a peer `share`), and **every
gate asks `wiki.restricted/operation` of a ref before it asks `read`** — so a restricted
page, when there is such a thing, is one more row there and is closed at every address at
once. The catalog and the backlinks are made for each request from the graph as it may
read it (`serve-derived`), and name nothing of a restricted kind the request may not read.

**Sensitive attributes.** Plain `read` does not open them. The facts of an attribute the
schema marks `:graph/sensitive` (money) are read only in the whole graph and only under
`wiki.restricted/sensitive`, the operation `share` — that of who decides what others are
given; `wiki.access/graph` says it beside the other things of the graph that ask an
operation of their own (the Ask runs `ask`, the sharing `share`), and a test holds the two
namespaces to each other. **Which operation opens them was chosen with this change and is
the operator's to confirm**: none had been named. A reader of the whole
graph without it (a visitor, a token `allow read`) is given the graph without those facts
(`wiki.restricted/without`: `/graph.json`, `/api/graph`, `/api/sync`, every drawing), and
a graph cut down to pages — a share's, a confined reader's, a world's
(`wiki.share/cut-down`) — never holds them. Before, a share's `graph.json` and a visitor's
`/graph.json` both held the prices of the pages they covered; only the attribute's own
entity was left out.

**One cut, at the database a request is given** (`wiki.server/graph-of`). Whatever
reads the graph for a request reads the snapshot that one function gives it, and no
other: the snapshot less what asks an operation the request's token does not allow
(`wiki.restricted/readable`: the Ask runs without `ask`; the shared lists and peers, and
the facts of the sensitive attributes, without `share`), and — for a reader whose
capability does not open every namespace — cut down to the pages it reads
(`wiki.share/readable-db`). The cut is of datoms, so nothing made of them can forget it:
a query (`q`, `execute`, `cells`, `render`, `options` of `/api/graph`), `/graph.json`,
`/api/sync`, a UI drawn or its pane tree, records or one view (`/api/ui/…`,
`/api/ui-panes`, `/api/ui-records`, `/api/ui-view`), the designer's working copy
(`/api/ui-draft`, `/api/ui-attributes`, `/api/ui-applicable`), the page as it arrives
and the ```` ```datalog ```` blocks in it, the catalog, the backlinks, the search view,
the MCP tools, and a model's `graph_query` inside Ask. **To a reader without the
operation a sensitive attribute has no facts**: a count, a sum, a maximum, a
comparison, a `not`, `missing?`, `get-else`, a sort or a join over one answers exactly
as it would of an attribute nobody ever asserted (the test asks each question twice,
once of an attribute that does not exist, and compares the answers byte for byte). The
attribute's own entity — its name, that it is sensitive — stays: the schema is not a
secret. The same holds of the restricted kinds: no join through a page that a run
read, no `:entity/isa`, no reverse reference and no error message reaches an Ask run or
a shared list, because the entities and every reference to them are not there.

Three things were read past the cut before it was made in one place:

- **the graph as it was** (`:ui/as-of`: `/ui/inspect?as-of==…`, and the same state sent
  to `/api/ui/inspect`, `/api/ui-panes`, `/api/ui-view`): for a reader of the whole graph
  the past was handed over uncut, so a visitor with no token was given the prices, the
  Ask runs and the shared lists of any moment the store keeps — by a query typed into
  the inspector. The past is now cut by `graph-of` as the present is;
- **a change's comparison** (`POST /api/change`): a change that does not match says what
  the object holds (409), and compared in the whole snapshot — a token with `change`
  and without `share` was told a sensitive attribute's value by guessing wrong. The
  comparison is now made in the request's graph, and a sensitive attribute is changed
  only under the operation that reads it (403 before anything is compared);
- **a model's query inside Ask** (`POST /api/ask`, the MCP `ask_wiki` tool): the
  engine's `graph_query` read `graph/db.json` itself, so a token with `read,ask` could
  have a model query the prices and say them. The engine is now given the request's
  graph (`:whole-graph`) and answers a model's queries from it, less what no model
  reads (`wiki.restricted/to-a-model`); only the operator's own command line, which
  gives none, reads the file.

`wiki.server` loads the snapshot in four functions named for what they do with it —
`present-snapshot` (asked for only to be given to `graph-of`), `shares-graph` (a share
link's graph: `wiki.share/scoped-db`, which never holds a sensitive fact or anything
restricted), `acted-on` (the graph an engine acts on — a world's plan checked or
applied, a world retried, a task run — never what an answer is made from) and
`graph-version` — and a test reads the source for it: a new route that hands a request
the snapshot any other way fails `the-snapshot-is-handed-to-a-request-in-one-place`.
What is *not* behind this cut, and why: a general view still leaves a sensitive
attribute out for everyone, the owner included (`pull`, `entity-facts`, the history
view: money stays off pages); `wiki ask` and the frame harness run from the command
line read the whole graph as the operator; and the counts in the snapshot's `stats`
are the uncut build's (how many datoms, not what they say).

**The matrix.** `test/wiki/access_test.clj` starts a server on a free port over a
knowledge base made for the test (`wiki init` in a temporary directory, with invented Ask
runs, a shared list and peer, a model registry, uploads and code) and asks **every row as
every kind of token** — none; the owner's; each operation alone and with `read`; the `ns`,
`model`, `ref` (a share's token sent as Bearer), `confine` (a world's), `act` (a plan's),
`before`, `once` and `endpoint` caveats; a revoked, a forged and a made-up token; a paired
device, its token from another endpoint, an unpaired endpoint and the owner's token over
Iroh; the share listener — 77 rows by 52 kinds, 4,004 answers, each compared with what
the row says (allowed, refused 401/403, or not found). What a route would do beyond
answering is put aside for it (no model asked, nothing fetched or written). The matrix
is run again under the other setting of each switch, every row is asked under a share
link, and a list of files that are on disk and designated by no ref is asked with the
owner's token (all 404). `-Dwiki.access.dump=FILE` writes the matrix as JSON. The
test's server listens on 127.0.0.1 only (`start!`'s `:ip`; `wiki serve --host IP`, else
`$WIKI_BIND`, says the same to `wiki serve`, which otherwise listens on every interface,
as it always has).

**A token that is dead is no token.** One that has expired, was revoked, was forged or
is none of this server's is answered no more openly than a request with no token, at any
address and under either setting of `:anonymous` (the matrix compares the two for every
row). As a Bearer it is refused (401, or 403 where it has expired) even where a visitor
reads. In the session cookie it counts as no cookie — the browser is signed out, and
reads as a visitor does; before, only a revoked cookie did, and an expired one was
refused every page while `GET /api/session` listed every operation as its own.
`GET /api/session` now says an expired token may do nothing. **Nor is one traded for a
session**: `POST /api/session` gives a cookie only for a token that holds now — signed by
this server, not revoked, not expired (it used to check the first two only, and set the
cookie for an expired token).

**What the table says only as rows, tested for what is given.** Beside the matrix
(statuses), `test/wiki/access_test.clj` asks for what a request must not be given, by
name, and reads the answers: a share's token — as a Bearer, as the session cookie, traded
at sign-in — over the main listener, at every row and at the addresses of a page, an
upload, a source, the graph and the Ask runs its share does not cover (it is given none
of them: a share's token is asked only at its share's address); any token, the owner's
included, at the share listener (every row but a share link's is 403, 404 or 405; inside
a share link only the share; an address that climbs out of one is not found). `HEAD`
answers every address as `GET` does, with the same policy and no body; `OPTIONS` and any
method the table does not name answer 405 with no body, no `Allow` and no
`Access-Control-*` header. The `Moldable-Scope` header only narrows: the token is
attenuated to the object it names, so a token kept to one object is refused another by
naming it, one without `change` gains none, the body cannot name another object than the
scope, and on a read the header opens nothing.

### What a browser may run

**Every answer says how far a browser may trust it** (`wiki.server/guarded`). **The
policy is data, in one portable namespace, `wiki.headers`** (`policy`; `guard`, `file`,
`viewer-policy`), which the server and the share edge mirror's Worker both answer by —
the Worker has no copy of it ([[share-edge-mirror]], "Serving"):

- `X-Content-Type-Options: nosniff` on everything: a file's type is never guessed from
  its content.
- **A page of the viewer carries a Content-Security-Policy**: scripts only from the
  server's own files (`script-src 'self'`) and the frame's own inline ones **by their
  SHA-256** (the import map in `viewer/index.html`; in a share, the one line that sets its
  base) — never `'unsafe-inline'`, and `script-src-attr 'none'`. Raw HTML is CommonMark's
  and is still parsed and drawn (the specification's tests are untouched): a `<script>` or
  an `onerror=` written in a page's Markdown, in a cached federated page or in anything a
  drawing carries is in the document and **does not run**. **The policy is the only
  thing between a page's raw HTML and the viewer's origin** — the Markdown engine
  removes nothing — so no document goes out without it: a test walks the route table
  (`every-html-answer-carries-the-policy`: every row, with and without a token, by GET,
  HEAD and its own method, at the server's address, under a share and at the share
  listener, and the addresses no row names) and fails on an HTML, SVG or XML answer
  that has no policy, or one that would let an inline script run. Nothing is fetched from or sent
  to another origin (`default-src 'self'`, `connect-src 'self'`, `object-src 'none'`,
  `base-uri 'self'`, `form-action 'self'`, `frame-ancestors 'self'`); images may come from
  anywhere, since pages show them; inline styles are allowed (the editor and the drawings
  write them). Hashes, not nonces: a share's pages are kept byte for byte by its mirror,
  and a nonce would change every answer.
- **A file of the knowledge base that is a document of its own — HTML, SVG, XML — is
  answered sandboxed** (`Content-Security-Policy: sandbox; default-src 'none'; …`): opened
  at its own address it has an origin of its own and runs no script, so an upload cannot
  act as the viewer (its cookie, its capability). The viewer already shows such a file in
  a sandboxed frame, and an SVG in an `<img>` runs nothing either way. **Under a share
  link too**: a raw file a share covers is answered so at `/s/<name>/raw/…` (it was not —
  a covered HTML file had the viewer's policy there, a covered SVG none).
- **A file of the knowledge base of a script's type is answered as text**
  (`text/plain`, with `nosniff`): the viewer's policy allows the origin's own files as
  scripts (`script-src 'self'`), and the knowledge base's files are at the same origin,
  so an uploaded `raw/x.js` named by a `<script src>` in a page's Markdown would have
  run as the viewer. The viewer's own scripts and a plugin's bundle (`/plugins/<name>.js`,
  a row of its own) are still scripts.
- JSON and text answers carry `default-src 'none'`.

While the viewer's script is being worked on (`WIKI_UI_DEV`, a watching compiler's output,
which evaluates code and talks to the compiler) the viewer's policy is sent as
`Content-Security-Policy-Report-Only` — reported, never loosened: nothing puts
`'unsafe-inline'` or `'unsafe-eval'` in `script-src`, and what `viewer-policy` is handed
as hashes is put in only where it is a hash (`'sha256-…'`); `access_test` asks every page
of the viewer for an enforced policy whose `script-src` is `'self'` and hashes alone. The
share edge mirror answers a share's pages from its own store, by the same definition
([[share-edge-mirror]]): the hashes are the frame's as the server took them, sent with
the share's sitemap.

**An address with no extension is one the viewer shows.** With `--anonymous none` a
visitor who asks for a raw file that has no extension (`/raw/x/sniff`) is answered 200
and `text/html` — the viewer's **empty frame**, under the viewer's policy, the same an
address with no file behind it gets, and nothing of the file (a visitor must be able to
load the viewer to sign in); a file with an extension is 404 for that visitor. To one who
may read it the file's bytes are answered as `application/octet-stream` with `nosniff`,
never as HTML, whatever they hold.

A request presents a token in an `Authorization: Bearer` header or the session cookie.
One with no token gets the **anonymous capability**, which is `read` by default:
`serve --anonymous read,embed` widens it, `--anonymous none` closes the site, and
`--no-auth` turns checking off altogether (what the Python server did). A bad, foreign
or revoked token is a 401; a valid one that does not cover the request is a 403.

Tokens are managed with the `cap` command:

- `cap mint [--allow OPS] [--ns NAMES] [--model IDS] [--expires 30d] [--note TEXT]` — a
  token with no `allow` caveat allows everything;
- `cap attenuate TOKEN […]` — narrow a token; needs no secret;
- `cap inspect TOKEN` — what it allows, and whether it is valid here;
- `cap revoke TOKEN` — lists its identifier in `.wiki-revoked`; tokens narrowed from it
  share the identifier, so they are revoked with it.

The root secret is `$WIKI_SECRET`, else the hidden file `.wiki-secret` in the knowledge
base, created on first use and readable only by its owner. It is gitignored and, being
hidden, never served. Replacing it revokes every token.

**In the browser.** Open the viewer at `/#cap=<token>`. A URL fragment is never sent to
a server or written to its logs; the viewer trades the token for a session cookie
(`HttpOnly`, `SameSite=Strict`) and removes it from the address bar. `GET /api/session`
reports what the caller may do; `DELETE /api/session` signs out. For an MCP client, pass
the token as a bearer header.

Signing in must always be possible, so two things hold whatever the caller may do. The
viewer's own files and an empty page shell (no article, no summary) are served even to a
caller who may not `read` — with `--anonymous none` the viewer still loads, and then asks
for the token. And a session cookie that no longer holds a valid token (revoked, or from
before the secret changed) counts as no cookie, not as an error: the browser is signed
out, not locked out. (Before this, a stale cookie got a 401 for every page, the viewer
included.) A bad *bearer* token is still refused with 401.

Checked end to end against a running server (30 checks): anonymous requests can read
and nothing else; garbage and foreign tokens are refused; a read-and-annotate token can
annotate but not save; a token narrowed offline to wiki edits can save a wiki page but
not a raw one; a model-restricted token cannot ask another model; the cookie session
works and signs out; revoking a token also stops the tokens narrowed from it. In Chrome,
opening `/page#cap=…` signed in, cleared the fragment, kept the cookie invisible to page
scripts, and left no trace of the token in the server's request log.

What this does not do: the **nREPL server is total authority** and is outside the
scheme, which is why it listens on localhost only. Inside the process, code still
reaches for ambient authority (the root directory, the filesystem, git, API keys in the
environment) rather than being handed capabilities; that is a refactor for later.

### Capabilities and Datalog queries

Where a query runs decides what governs it (the author's instruction):

- **From the viewer** — the `/graph` explorer, the page panels and ```` ```datalog ```` blocks
  are answered by the server (`GET /api/graph`, `wiki.web/graph-call`), no longer in the
  reader's own browser. Over the whole snapshot it needs `read` over every namespace; under
  a share link the server runs the query over the snapshot cut down to the share's pages
  (`wiki.share/scoped-db`), so a query in a shared view can only see those pages and their
  relations to each other.
- **MCP and Ask** — the MCP `graph_query` tool and the `graph_query` tool the model uses
  inside Ask run over the **whole** graph, so both need `read` over every namespace (no
  `ns` caveat, or `ns *`, and no `ref` caveat) besides `mcp` or `ask`; there is no
  page-level scoping there. Share links cannot reach either (they may not POST).
- **The CLI** (`bin/wiki graph-query`) is the operator, with no capability check.

**A query may call only an allowlist of functions, enforced inside the engine**
(the author's instruction, the author's instruction). On the JVM datascript resolves any fully-qualified symbol
in a clause to the Clojure var of that name and calls it, so before this
`[(clojure.core/slurp ".wiki-secret") ?s]` read the signing secret and
`clojure.java.shell/sh` ran programs — from an MCP client holding only `mcp`, or from a
model steered by a question or by text in a page.

The fix does not inspect queries (a first version walked the parsed query looking for
function names; that depends on anticipating every shape a call can take). Datascript
decides what a clause may call in three vars, and
`co.fwoar.moldable.db.datascript-limits/hold!` advises each of them with `alter-var-root`. The
list is `co.fwoar.moldable.graph`'s, which has it held as it loads, through
`co.fwoar.moldable.db/hold-queries!`: no command that can run a query loads without it, and
where a limit does not take, loading fails.

| Var | What it is | Becomes |
|---|---|---|
| `datascript.built-ins/query-fns` | its table of functions | only the names in `wiki.graph.core/query-fns` |
| `datascript.built-ins/aggregates` | its table of aggregates | only the names in `query-aggregates` |
| `datascript.query/resolve-sym` | the lookup of any other var | only what the caller granted for this call |

So the list in `wiki.graph.core` is the whole of what a query can call: comparison,
arithmetic, simple predicates, `str`/`subs`/`count`/`get`, the regular-expression and
`clojure.string` predicates, the collection constructors, and datascript's own `get-else`,
`get-some`, `missing?`, `ground`. Left off on purpose: `range` (unbounded), `rand`,
`rand-int` and `sample`, the printing functions, `meta`, `type`, `complement`. Adding a
function is adding its name to the list.

**The same list on Datahike** (`co.fwoar.moldable.db.datahike-limits`, `ticket:3f7d8062`
the author's instruction). Embedded Datahike has five such vars where datascript has three, and
left alone it is wider open: besides any var named with its namespace, a clause can call
every public function of `clojure.core` but `eval` without naming the namespace, any Java
method of a bound value (`[(.getBytes ?s) ?b]`, by reflection), and a nested `q`.

| Var | What it is | Becomes |
|---|---|---|
| `datahike.query/built-ins` | its table of functions | exactly the listed names |
| `datahike.query/clj-core-built-ins` | all of `clojure.core` | nothing |
| `datahike.query/built-in-aggregates` | its aggregates | only the listed aggregates |
| `datahike.query/resolve-sym` | the lookup of any other var | only what the caller granted |
| `datahike.query/resolve-method` | `(.method ?x)` | nothing |

Datahike's table lacks some listed functions that it reached through `clojure.core` or by
name (`get`, `keyword`, `re-pattern`, the `clojure.string` predicates); they are put into
the table from their vars, so a listed name means the same on either engine. Its own entry
is kept where it has one, except `empty?`, which Datahike binds to `empty`, and `max` and
`min`, which it binds to the aggregates (a `:where` calling `(max ?a ?b)` failed). `*granted*` is
the same var and works the same way. The namespace is loaded only where Datahike is on the
classpath (the library does not depend on it), applies to the whole process, and fails
closed like the other: its probes run when it loads, and it throws if any of them shows a
limit that did not take. Whatever hands a Datahike db to query text requires it first. Its
test runs with Datahike named: in `libs/moldable`, `clojure -M:test:datahike -e …`
(`co.fwoar.moldable-datahike-test`). A refused clause is logged by Datahike as an error
before it is thrown.

**Granting a query more, per call.** The replacement for `resolve-sym` looks in the dynamic
var `wiki.graph.core/*granted*`, a map from symbol to function that is empty by default. A
caller binds it for one call to functions of its own — `{'wiki/page-text (fn [ref] …)}` —
and the query may call them by those names. This is how a capability can reach a query:
the granted function closes over the request's token and decides per argument, so a query
can do exactly what its caller was allowed to hand it. The query-running callers (the
`graph-query` CLI, MCP `graph_query`, Ask's `graph_query`) grant `wiki/search`
(`wiki.search/grant`): BM25 over the search index as a function clause,
`[(wiki/search ?q) [[?path ?score]]]`, joined to graph facts on `:node/path` — e.g. people
whose pages match "transhumanism technology", ranked (Bohan, Heidegger, Hanby). It closes
over the caller's read authority and drops hits the caller may not read; it is lexical
only, so it never touches the embedding server the author's instruction. Postings stay out of the graph
on purpose: about 692,000 of them against the graph's 23,000 datoms would make `db.json`
30–100 times larger, and BM25 scoring and subword expansion are not Datalog shapes.

It fails closed: when the namespace loads it checks that every listed name exists in
datascript, then runs three probe queries (an arbitrary var must not be callable, a
built-in left off the list must not be, a listed one must be). If a datascript upgrade
renames a var or a build links the calls directly, the namespace — and every command that
can run a query — refuses to load. The limits apply to the whole JVM process, the wiki's
own queries included. The node build is unchanged: there the lookup is already nil.
(The viewer once ran queries in the browser, where `range` worked and the server refused
it; its queries now go to the server, under the same allowlist the author's instruction.)

Tested by effect rather than by message: queries that would write a file are run and the
file is not there; every preset and health check still passes; the MCP tool on a running
server refuses the query that read the secret.

Still open: a server-side query has no time or size limit, so a deliberately expensive one
(a large cross product, a pathological regular expression) ties up a server thread until
it finishes.

## Sharing

`bin/wiki share REF` makes a link to part of the wiki that needs no sign-in
(the author's instruction, the author's instruction, the author's instruction). The link is `/s/<name>/`, where the name
is two random words and twenty-six random letters and digits (`plum-otter-k3v9…`, 130 bits:
below) and **is the permission**. Behind
it is a capability token carrying `allow read`, a `ref` caveat listing exactly the pages
covered, a `mode` and, with `--expires`, a time limit; names and tokens are kept in the
hidden, never-served `.wiki-shares`. `share --list` shows the shares, `share --revoke NAME`
withdraws one at once, and `share --reissue NAME` gives one a new name.

**A share's name is its secret, and asking tells whether a name is live** (known, and
not closed): a live share's address answers (302 to its first page, then 200) and any
other name is not found, so a name can be tried. No uniform answer is possible — the
share must work for whoever holds the link, which is all a bearer secret is. What holds
it is the name's size, and names are long (`facts#654ae35d`: "Share names should be
longer"). A name that is no longer live — revoked, expired, never made — answers alike
at every address under it (404, the same headers and body:
`a-share-that-is-gone-answers-as-one-that-never-was`), so a guesser learns nothing of
what once was.

**A new name holds 130 bits** (`wiki.share/name-shape`, `new-name`): two words of a list
of some 250, then 26 characters of an alphabet of 32 — the lower-case letters and the
digits less the look-alikes `l`, `o`, `0` and `1` — joined by hyphens, 44 characters at
most. Only the 26 characters are counted on: $32^{26} = 2^{5 \cdot 26} = 2^{130} \ge 2^{128}$
names, whatever the words (which add some 16 bits and are there so that one link can be
told from another at a glance, in a list or a history). Every choice is drawn from
`java.security.SecureRandom` by `nextInt(bound)`, which is uniform for any bound — it
draws again where a remainder would favour some values — so nothing is reduced modulo
anything by hand. The words alone, as names were made before, were five of the list: a
little over 39 bits, enough only against guessing at the rate one server answers. The
long form was chosen over more words (128 bits is seventeen of them, well over a hundred
characters) and over letters and digits alone (nothing to tell two links apart by): it
needs no escaping in an address and stays under 60 characters. The edge mirror never
makes a name. `a-new-name-holds-128-bits-of-the-systems-generator` holds all of this.

**A share made before keeps its name and goes on working**: nothing is renamed or
issued again by the program. `share --list` marks each such share `SHORT NAME` (it is
printed to the operator's terminal, as the names are; nothing is logged), and `share
--reissue NAME` gives one a long name — the token behind it is the same, so what it
covers, its expiry and its note do not change; only the address does, the old link is
not found from then on, and the edge mirror is told to drop the old name's copy and
pull the new one. Whoever had the old link must be sent the new one. There is no page
that lists the share links (the viewer only makes one, from a page's share button), so
the marker has no UI to appear in: the list is the command's.

**Guessing is limited whatever a name's length** (`wiki.share-limit`,
`guessing-names-is-limited-by-source`). A request for a name that is no live share is a
miss, counted by its source; a source that makes 20 within ten minutes is answered
`429` with `Retry-After` for the next ten — whatever name it asks, none looked up, so a
blocked source learns nothing by going on. Reading a live share is never counted,
however many files it takes, and a source goes on reading the shares it had already
opened while it is blocked (the digests of their names are kept with it), so a reader
behind an address someone else got blocked is not cut off from what they were reading —
though a share they had not yet opened waits out the block. The table is in memory, lost
when the server stops, and bounded (4,096 sources, eight opened names each; what has
lapsed is dropped first, then the longest unseen). **A source is the socket's peer** —
an IPv6 address as its /64. A peer on this machine is a proxy, a tunnel or the operator,
and is a source only where the server was told the header its proxy puts the visitor's
address in: `serve --share-tunnel cloudflared` means `CF-Connecting-IP` (Cloudflare
sets it itself, over whatever a client sent), `--share-proxy-header NAME` names
another. Told none, a request from this machine is not limited: every visitor behind a
proxy the server knows nothing of would be one source, and one of them could shut the
rest out. A header is never believed from a peer that is not this machine, and
`X-Forwarded-For` — which a client can write — never unless it is the header named. So
**a tunnel the operator runs by hand needs `--share-proxy-header`, or there is no
limit behind it**. With five-word names and one address, 20 guesses in ten minutes are
under 3,000 a day against $2^{39}/n$.

**A name is looked for in constant work** (`wiki.share/token-for`,
`a-name-is-looked-for-in-constant-work`): the SHA-256 of the name asked for is compared
with that of every name recorded, each whole (`MessageDigest/isEqual`) and none
skipped, so how long an answer takes says nothing of how much of a name was right or
where in the file it stood.

`REF` is a wiki page, or a `source:`, `raw:` or cached federated page (the author's instruction).
There are two modes:

- **`--mode page`** (the default at depth 0): the page rendered on the server as a plain
  document — no viewer, and every wiki link turned into its text. Markdown and plain-text
  files only; anything else (a federated page, a PDF) needs the viewer.
- **`--mode viewer`** (the default otherwise): the sub-wiki — the page and the wiki pages
  within `--depth N` links of it, less any named by `--without` (and whatever was reachable
  only through them), fixed when the link is made, so a later edit cannot widen an old
  link. It opens the **full viewer under the share's own address**, `/s/<name>/<page>`
  (the author's instruction): the name stays in the path of every page and every file the share
  loads, so each share is a site of its own, one share cannot reach another's pages, and
  no cookie is involved. Under that prefix the server cuts the catalog, backlinks, search
  index, `index.md` and graph snapshot down to the covered pages, serves only their files,
  and refuses everything else: other pages, sources, raw documents, annotations, facts,
  the log, embeddings (so search there is lexical only), and every API that writes or
  spends. Links to pages outside the share are still shown, and lead to a "not found"
  page. Depth matters: here the median page reaches 9 pages at depth 1, a hub (a much-cited
  author) 35, and at depth 3 most pages reach two thirds of the wiki — so depth
  is capped at 4 and there is no unbounded closure.

The viewer is written against the site root, so the server serves a share's shell with its
own addresses moved under the prefix and `libs/wiki/resources/viewer/share-boot.js` loaded first; that file
makes root-relative `fetch`, `history` and `href`/`src` addresses mean "relative to the
share" (see [[viewer]]).

**From the viewer.** A session allowed the new `share` operation gets a **⤴ share** button
on pages (the author's instruction). It runs the command `share-page`, whose sheet chooses the mode
and how many links to follow, draws the pages the link would cover as a graph laid out by
distance from the page, and lists them; clicking a page in either leaves it out, and pages
reachable only through it drop out with it ([[viewer]], "Sharing"; `ticket:816de8e6`,
the author's instruction). `POST /api/share-preview {ref, depth}` returns the pages and the links
among them; `POST /api/share {ref, mode, depth, without, expires, note}` makes the link for
the pages within `depth` links less those in `without` and whatever was reachable only
through them (`wiki.share/closure`, as `--without` does; `pages`, an exact list, is still
accepted in its place). Both need `share`, which anonymous visitors and share links never
have. The sheet's first drawing of what a link would cover is the same `wiki.share/preview`,
handed to the drawing as the capability `:coverage` only for a request that may `share`
(`wiki.server/share-coverage`).

The links a share follows are to wiki pages and to `source:` pages, so a shared page's citations
and a source's links to other sources (a playlist's transcripts) resolve inside the share.
Before, only wiki pages were followed, and those links led outside it. `raw:` files, which may be
the operator's private material, and federated pages are covered only when listed explicitly the author's instruction.

**Publishing.** `serve --share-port N` opens a second listener, on localhost, that serves
share links and nothing else — no anonymous reading, no sign-in, no operator tokens — and
launches nothing (the author's instruction). Nothing on it reaches a model (the author's instruction): every
POST is refused (403) — Ask, the UI prompts, MCP, the embedding proxy, signing in — as is ending
a session; of the APIs only a share's own scoped, lexical `/api/search` and `/api/graph` (and its
sitemap) answer, under `/s/<name>/`; and reading a shared page does not start its summary. To
publish: point a tunnel at it, and `--share-base URL` records
its public address for `share` to print. `--share-tunnel tailscale` (Tailscale Funnel) or
`--share-tunnel cloudflared` (a Cloudflare quick tunnel) instead runs the tunnel program
against that port for as long as the server runs and records the address it reports in the
hidden `.wiki-share-base`; if the program cannot be run, the listener stays up. The main
listener is never tunnelled.

The name is in the path and not the hostname because hostnames are public (certificate
transparency logs, DNS). A name in a URL can still leak through histories and chat logs,
so: use `--expires`; the server masks names in its request log and sends `Referrer-Policy:
no-referrer` and `noindex`. Five words from a list of 265 is about 40 bits — enough
against guessing over a network, where each guess is a request; there is no rate limit on
guesses yet.

Verified: the scoping by request; the shared viewer (navigation, back, direct loads,
search) and the share sheet in headless Chrome; revocation; and the tunnel plumbing with
a stand-in program. **Not verified here: a real Tailscale Funnel or cloudflared tunnel**,
which only the operator should open.

## Switch-over

The Clojure binary is now what runs. `bin/wiki <command>` is the launcher: it runs the
program from the checkout's sources, on the classpath the `clojure` CLI resolves from
deps.edn (cached in `.cpcache`), on the directory it sits in — it never builds a
jar for distribution, which is for that and the Docker image only (the author's instruction).
`$WIKI_CLASSPATH` (the container's unpacked classes) or `$WIKI_JAR` (a prebuilt jar)
take precedence. On the dev host, where the
default Java is too old, it re-runs itself inside the flake's shell. (It is `bin/wiki`
and not `./wiki` because `wiki/` is the directory of pages.)

**A checkout may keep a compiled copy to start from** (the author's instruction). Run from its
sources, the program is compiled again by every command: 5.4 s for `ticket list` on
2026-12-29, about 5 s of it compiling. `scripts/precompile.sh` compiles it once into
`target/precompiled/` (gitignored, about 180 MB, made in some 20 s): a jar of the sources
and their classes, and Java's AOT cache of them, loaded and linked (JDK 25); the same command
then takes 0.6 s.
The copy is used only where it is of the sources as they are: the launcher asks, at each
run, whether anything it was made from (the libraries' sources and resources, the `deps.edn`
files, the java) has changed since the build began. Where something has, the command runs from
the sources as before and the copy is made again behind it, one build at a time. `serve`
and `init` always run from the sources: the server serves the viewer's files as they are
edited, and `init` names the sources to the knowledge base it makes. The first copy is made by hand, so a worktree whose code is being edited has none unless
asked for; `WIKI_PRECOMPILED=never` passes one over, and removing the directory does away
with it. `test/precompiled.sh` checks all this.

**The java and the clojure are the flake's**, and no others (the author's instruction). `bin/wiki` and
`scripts/precompile.sh` put the java and the clojure that `nix develop` gives first on the
PATH (`scripts/flake-java.sh`; kept in `target/flake-java` until `flake.nix` or `flake.lock`
changes). A shell entered before the flake changed still has the java of then, and a clojure
installed in a profile names one of its own: two such shells each refused the compiled copy
the other had made and made it again. Without nix, as in the container, the PATH's is used. The flake has one of
each, OpenJDK 25 and the clojure that runs it (until 2026-12-29 it had JDK 21 as well, first on
the PATH), so the checkout and the container's image run on the same release.

- `./serve.sh` runs `bin/wiki serve`.
- `scripts/init.sh` brings the graph's store on and rebuilds the index with `bin/wiki
  build-index --make --wait` when the binary can run
  (`bin/wiki --available`: a JRE 17+ and the app — `$WIKI_CLASSPATH`, `$WIKI_JAR`, or the
  sources with the `clojure` CLI), and otherwise skips the rebuild with a
  warning; it no longer needs `uv`.
- AGENTS.md now directs every workflow to `bin/wiki`, with a list of commands that points
  to [[command-reference]].

Two things change for the operator with the new server. It **checks capabilities**:
sign each browser in once with a token from `bin/wiki cap mint`, at `/#cap=<token>`, and
give MCP clients a bearer token. And, at the switch-over, the **summary cache started empty** until the old
one was imported (`review_summaries.py export`, since removed, then `bin/wiki summaries
import`); summaries are now committed files (below).

**The Python originals have been removed** (2026-11-17), with the parity harness
(`scripts/port-parity.sh`), the `WIKI_SERVER=python` fallback and the container's Python
index fallback the author's instruction. By then the Clojure side had built the embeddings against the
live server and served the viewer in daily use. `bulk_highlight.py` was ported first, as
`bin/wiki bulk-highlight` (`bulk_highlight.clj`, its word alignment checked against
Python's `difflib` on the same inputs), and `export_print.py` had its two annotation
helpers inlined. Two host-only Python tools remain, `doc_to_md.py` and `export_print.py`,
needing only PyYAML. The deployed container then had to be rebuilt with a JRE and the
app; it now takes both from the wiki image, with no jar (below, and `deploy/README.md`).

## Container image

Because nothing resolves against the code's location, the binary containerises without
a wiki inside it: `scripts/build-image.sh` builds an image whose base is a Nix
`dockerTools` layered image (a jlink'd OpenJDK 25 runtime cut to the modules the wiki
loads — about 660 MB of base against 1.2 GB with the full headless JDK — plus git,
git-lfs, ssh, bash and flock for `scripts/init.sh`), built inside a `nixos/nix`
container so a Mac needs no Linux builder, with the application layered on top by Jib
(`clojure -T:build image`: dependency jars and the AOT'd classes as separate layers).
A knowledge base mounted at `/wiki` is served on port 8788, and any other command runs
the same way the author's instruction. Tested end to end: search, Tika extraction, PDF
rendering, git and the server all work in it; `raw/` symlinks into directories outside
the mount dangle there. See `deploy/README.md`. The agent container takes its runtime from the same
image: `deploy/Dockerfile` copies `/nix`, `/opt/wiki` and `/app` onto the hermes agent
image, puts only the flake's `wikiTools` profile (JRE, git, git-lfs, ssh, curl) on PATH,
and `bin/wiki` runs the Jib layers through `WIKI_CLASSPATH` instead of a jar the author's instruction.

## Linting

The backend is linted with **clj-kondo** (in the flake's dev shell; config in `.clj-kondo/`):
`clj-kondo --lint src test build.clj`. The first lint found no errors and seven real
warnings — unused requires, a redundant `do`, test namespaces used without being required,
and one false positive on a shared per-ref lock — all fixed or marked, leaving zero
warnings the author's instruction. Its optional shadowed-variable check stays off: the code names
locals `ref`, `name`, `ns` and `rest` by convention, and of its 217 warnings none was a bug.

## Phases

| # | Phase | Python it replaces | Status |
|---|---|---|---|
| 1 | Shared libraries and the graph pipeline | `namespaces.py`, `annotation_files.py` (reading), `build_graph.py` | done |
| 2 | Indexing and lexical search | `build_index.py`, `search.py`, `text_fold.py` | done |
| 3 | Embeddings, semantic and hybrid search | `embed_lib.py`, `build_embeddings.py`, `semantic_search.py`, `hybrid_search.py`, `connections.py`, `distance.py` | done |
| 4 | Lint and small utilities | `check_links.py`, `append_fact.py`, `append_log.py`, `linkify_raw.py`, `graph_store.py` (and the node CLI's `query` / `check`) | done |
| 5a | Viewer server on http-kit: static and viewer files (the viewer inside the jar), read-only APIs, streamed Ask, MCP; the federated-wiki fetcher | `serve.py` (those parts), `fetch_wiki.py` | done |
| 5b | The server's write endpoints: page editing, annotations, filing an answer; an nREPL server while it runs | `serve.py` (the rest), `standoff_markers.py`, `annotation_files.py` (writing) | done |
| 5c | Per-page summaries in link-preview tags, the server-rendered article; the summary cache out of SQLite (first datascript's own file-backed storage, now committed files under `graph/summaries/`) | `render_page.py`, `summary_store.py`, `review_summaries.py` | done |
| 6 | Ask engine (done ahead of the server, so the server never has to call back into Python), and drafting graph transactions through the same chat backend | `ask_lib.py`, `ask.py`, `ask_models.py`, `draft_graph_tx.py` | done |
| 7 | Extraction, on Apache Tika | `pdf_text.py`, `html_text.py`, `pdf_render.py`, `doc_text.sh` | done |
| 8 | Bulk highlighting | `bulk_highlight.py` | done |
| — | Not ported (host-only tools) | `doc_to_md.py`, `export_print.py`, `org_to_md.sh` | — |

Each phase was checked against its Python original with `scripts/port-parity.sh` (byte-for-byte
outputs where the format allowed it) before the originals were removed.

## What exists

Phase 1:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/main.clj` | the entry point and the program's own commands, registered in the one command table |
| `libs/markdown/src/co/fwoar/markdown.cljc` | the program's own Markdown engine (CommonMark, and the protocol dialects are built on), portable, so the server and the browser draw the same ([[moldable-ui]]); `libs/markdown/src/co/fwoar/markdown/gfm.cljc` and `libs/wiki/src/wiki/markdown/wiki.cljc` are GitHub's and this wiki's constructs on it; `libs/markdown/src/co/fwoar/markdown/entities.cljc` is HTML5's named character references, as data (WHATWG's table, CC BY 4.0); `libs/wiki/src/wiki/markdown_check.clj` is the `markdown-check` command that measures it against commonmark-java |
| `libs/` | **the libraries the wiki is built on**, split out of it (the author's instruction: "split markdown/peg into libraries. I think we can temporarily have deps.edn refer by paths"; named `co.fwoar.*`, the author's instruction). Each is a directory with its own `deps.edn`, sources and tests, and the wiki's `deps.edn` names it by `:local/root`: `libs/peg` (`co.fwoar.peg`, no dependencies) and `libs/markdown` (`co.fwoar.markdown`, `co.fwoar.markdown.gfm`; depends on peg; `test/spec/` holds the CommonMark and GFM examples, every one of which it passes on the JVM and on node since job 12, the author's instruction). Neither knows anything of the wiki: the wiki's own Markdown dialect stays here (`wiki.markdown.wiki`, built on the library's protocol). Their tests run with the wiki's (`clojure -M:test:run-tests`, `scripts/build-cljs.sh --test`) and from their own directories; the build copies their sources into the jar and the image; the stale-bundle check and the REPL's watcher include them. |
| `libs/peg/src/co/fwoar/peg.cljc` | **a small parsing expression grammar** (the author's instruction): patterns written as data and matched at an index of a text — a substitute for regular expressions where one is wanted that reads the same on the JVM and in JavaScript, can be read, and can count. A grammar is a map of rule name → expression: a text, a rule's name (`:any`, `:end` built in), `[:cat …]`, `[:alt …]` (ordered), `[:* e]` `[:+ e]` `[:? e]` `[:repeat e n m]` (greedy, never given back), `[:& e]` `[:! e]` (lookahead), `[:in "_-" ["a" "z"]]` `[:not-in …]`, `[:ci "text"]`, `[:as k e]` (a capture). `(peg/grammar rules)` checks it (`check`: a missing rule, a malformed expression, left recursion) and compiles each expression to a function; `(peg/match g rule text i)` → `{:end :caps}` or nil, `find`, `matches?`. A rule may name itself, so brackets balance to any depth — the test grammar for a Markdown link's destination does what the engine's regular expression unrolls three deep by hand. `replace` puts something in place of every match. A step that keeps nothing allocates nothing: captures go to a log that a failed alternative puts back. `libs/peg/test/co/fwoar/peg_test.cljc` runs on the JVM and on node. **The Markdown engine is written with it** (the author's instruction: "redoing the markdown parse to use PEG grammars instead of regexes"): `co.fwoar.markdown`, `co.fwoar.markdown.gfm` and `wiki.markdown.wiki` each hold one grammar (line classifiers — headings, rules, fences, list markers, quotes; HTML tags and blocks; autolinks, entities, link destinations and titles, reference definitions; tables, bare links, task items, the tag filter; wikilinks, math, footnotes, frontmatter) and no regular expression: 69 are gone, the trimming, line-splitting and URL-encoding done by plain string code. Every Markdown file here (828) draws to the same HTML and heading ids, byte for byte, as before; the time over the sixty largest pages is the same (300 ms against 294). Where a grammar cannot go back into an alternative the way a regular expression does, CommonMark turned out to want the grammar's reading: a destination in `<…>` followed by more text is not then read as a bare one, and three more of the specification's examples pass (201, 493, 494). Parentheses in a destination now balance to any depth. Three things the two hosts used to read differently are gone with the regexes: `$` before a final line ending (the JVM stripped two line endings from a query block's code, JavaScript one), `.` and line separators, and percent-encoding a character beyond the basic plane (JavaScript threw on half a pair). |
| `libs/wiki/src/wiki/plugin.clj` | the extension points (`command!`, `provider!`) and the loading of a knowledge base's `plugins/*.clj`; the `plugins` command ([[plugins]]) |
| `libs/wiki/src/wiki/refs.cljc` | what a ref means (`split-ref`, `resolve-rel`, `ref-for-path`), as pure functions of the list of namespaces: the one implementation, on the server and in the browser |
| `libs/wiki/src/wiki/namespaces.clj` | that over the files: `namespaces.json` read, the journals' months, `readable-file`; the knowledge-base root. Beside it `namespaces.cljs` is the same namespace where there are no files: whoever draws binds `*namespaces*` to the list it was sent |
| `libs/wiki/src/wiki/annotations.clj` | reading annotation files (frontmatter anchors, kind), quote matching |
| `libs/wiki/src/wiki/text.clj` | text helpers with Python's exact semantics (below) |
| `libs/wiki/src/wiki/graph/pipeline.clj` | the deterministic graph pipeline and the fold of the files into a snapshot: `build-graph --from-files` |
| `libs/wiki/src/wiki/graph/present.clj` | the graph a command reads: what is pending applied to the store, the present read from it into `graph/db.json` (`ensure!`); the `build-graph` command |
| `build.clj` | the jar build |
| `test/wiki/backend_test.clj` | tests for the above |

Phase 2:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/index.clj` | `corpus` (the one definition of what search covers) and `search-index.json`: postings and token lengths over document records read from the graph |
| `libs/wiki/src/wiki/graph/derived.clj` | files answered by named Datalog queries over the graph: `backlinks.json` the author's instruction, `catalog.json` the author's instruction |
| `libs/wiki/src/wiki/search.clj` | the `search` command: BM25 with exact, prefix and substring matching |
| `libs/wiki/src/wiki/fold.clj` | the Unicode folding shared by indexing and querying |
| `libs/wiki/src/wiki/files.clj` | file listings in the orders the outputs depend on |
| `libs/wiki/src/wiki/pyjson.clj` | a JSON writer that spells output exactly as Python's `json.dumps` |

Phase 3:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/embed.clj` | the embedding server client, both chunkers, previews and hashes, loading and saving `embeddings/` |
| `libs/wiki/src/wiki/embeddings.clj` | the `build-embeddings`, `semantic-search` and `hybrid-search` commands |
| `libs/wiki/src/wiki/connections.clj` | the `connections` and `distance` commands (target-anchored centered similarity) |
| `libs/wiki/src/wiki/npy.clj` | reading and writing numpy `.npy` files, and float32 arithmetic in numpy's order |
| `libs/wiki/src/wiki/graph/store.clj` | in-process access to the graph snapshot, `graph/db.json` (what `graph_store.py` shelled out to node for) |

Phase 4:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/lint.clj` | the `check-links` and `linkify-raw` commands |
| `libs/wiki/src/wiki/journal.clj` | the `append-fact` and `append-log` commands |
| `libs/wiki/src/wiki/graph/commands.clj` | `graph-query` and `graph-check`: the node CLI's `query` and `check`, in-process on the JVM |

Phase 6:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/ask.clj` | the Query engine (`ask`, which reports its session through an event callback) and the `ask` command |
| `libs/wiki/src/wiki/ask_runs.clj` | every run of the engine recorded (`.wiki-ingest/asks/`, local state), the runs as the graph's entities, and the graph without them for a reader that may not ask |
| `libs/wiki/src/wiki/models.clj` | the model registry (`models.json`) |
| `libs/wiki/resources/wiki/ask.json` | the engine's prompts and tool definitions, extracted verbatim from `ask_lib.py` |
| `libs/wiki/src/wiki/graph/draft.clj` | the `draft-graph-tx` command (its system prompt is `libs/wiki/resources/wiki/draft.json`) |

Phase 5a:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/server.clj` | the `serve` command: the http-kit server (routes in its docstring) |
| `libs/wiki/src/wiki/fetch.clj` | the `fetch-wiki` command and the on-demand fetch of an uncached federated page |
| `plugins/*.clj` | a knowledge base's own commands and providers — plugins, not part of the program ([[plugins]]). The first was a fetcher for one site, which had been a command of the program until plugins existed (the author's instruction) |
| `libs/wiki/resources/wiki/server.json` | the MCP tool definitions and protocol constants, extracted verbatim from `serve.py` |

Phase 5b:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/edit.clj` | the viewer's write operations: annotations (create, edit, trash), page source and saving, stand-off markers, filing an answer with its git checkpoints |
| `libs/wiki/src/wiki/cap.clj` | the wiki's capability tokens: its operations, its `wk1_` prefix, where its secret and revocations are kept, the `cap` command — over the framework's token machinery, `co.fwoar.moldable.cap` (mint, attenuate, verify, revoke; [[moldable-ui]], the author's instruction) |

Phase 5c:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/summaries.clj` | lazily generated page summaries, their scoring and review, one committed file per page in `graph/summaries/<ref>.json`; the `summaries` command |
| `libs/wiki/src/wiki/render.clj` | the server-rendered article (commonmark-java); the `render-page` command |

Phase 7:

| File | What it is |
|---|---|
| `libs/wiki/src/wiki/extract.clj` | the `extract` and `pdf-render` commands |
| `libs/wiki/src/wiki/pdf_markdown.clj` | a PDF as Markdown, from its fonts and the places of its glyphs |

Commands run from the launcher (`bin/wiki …`), a checkout (`clojure -M:run …`) or the jar
(`java -jar wiki.jar …`); every command and its flags are listed in [[command-reference]]
(and by `bin/wiki` alone).

**Parity.** On the full corpus the Clojure pipeline writes a `graph/transactions.json`
and `graph/meta.json` that are byte-for-byte identical to Python's, and a `graph/db.json`
whose statistics and serialized indexes are identical to the one the node CLI writes.
Both the node CLI and the browser bundle (since removed: the viewer now queries the
server) read the JVM-written snapshot. The whole
`build-graph` run takes a little over a second from the jar. Likewise
`search-index.json`, `catalog.json` and `backlinks.json` were byte-identical (the latter two
have since become graph queries, `wiki.graph.derived`; `search-index.json` built from the
graph's records is byte-identical to the one built before), and
`search` prints the same ranking, scores and tie order as `search.py` for every query
in `scripts/port-parity.sh` (ligatures, umlauts, prefix, substring and no-result
cases among them).

For the embeddings, `build-embeddings` writes a `manifest.json`, `doc.npy` and
`chunks.npy` byte-identical to Python's, including the vectors of newly embedded
documents: `wiki.npy` normalizes in float32 with numpy's pairwise summation order. A
second run reuses everything and rewrites identical files. `semantic-search`,
`hybrid-search`, `distance` and `connections` (every mode, including the full report
over all pages) print identical output. Those similarities are computed with plain
float32 loops rather than the BLAS routines numpy uses, so they are guaranteed to
agree to the printed precision, not bit for bit; on this corpus no line differs.

For phase 4, `graph-query` and `graph-check` were compared with the node CLI over the
same snapshot: identical output for the presets, the health report (text and JSON),
LLM facts and neighbours; tables hold the same rows, though rows that tie are ordered
by plain string comparison on the JVM and by JavaScript's locale collation in node.
`check-links`, `linkify-raw`, `append-log` and `append-fact` were compared with the
Python scripts on a scratch copy of the knowledge base seeded with one of each kind of
defect (broken link and fact citation, orphan page, malformed fact, unbalanced
markers, a bad annotation kind, four kinds of bad anchor, unanchored and unindexed
annotations): the same problem lines and exit codes, the same rewritten page, the
same log entry, and a fact line of the same shape whose id matches its content. Two
deliberate differences: the lint's last line names `wiki graph-check` rather than the
node command, and unbalanced-marker lines come out sorted (Python's order there
varies from run to run). The graph part of the lint no longer needs node.

For the Ask engine a live model cannot be compared run to run, so both
implementations were run against a scripted stand-in chat server
(`scripts/port_parity_stub.py`) that replays fixed streamed completions: reasoning, an
inline `<think>` block split across chunks, server-parsed tool calls with arguments
split across deltas, a raw Gemma tool-call block, usage chunks, and an HTTP 400 while
tools are offered. Across five scenarios (an answer with seven tool calls, tools
rejected, no schema, and review of a wiki page and of a file, including the nag that
forces `submit_answer`), the requests each engine sends (system prefix, seed list,
every replayed tool result) and everything it prints are identical. Not covered by
that comparison: a real model, the `ask_gemma` delegation call, and the OpenRouter
payload additions.

`draft-graph-tx` was compared with `draft_graph_tx.py` in both modes. With `--response`
(a transaction drafted elsewhere): the same draft and report for a clean transaction,
one with unknown and pipeline-layer attributes, a non-target subject and a stray
tx entity, input on stdin with a label, slug and citations, more targets than the
label names, and nothing to do. In model mode, against the scripted server answering
with a fenced JSON array: the same request (the current-facts block compared as data,
since its order is not fixed), the same output, and an identical transaction file
filed on each scratch repository. Its dry run is now the same check in-process rather
than a node subprocess, so the command needs no node.

One deliberate change: `read_page` and `ask_gemma` now refuse a ref that resolves
outside the knowledge base (an absolute path, or `raw:../..`). The Python engine would
read whatever file such a ref named, and the ref is chosen by the model.

For the server, the Python and Clojure servers were started on the same knowledge
base, each with its own scripted chat stub, and compared request by request
(`scripts/port_parity_servers.py`): static and viewer files with their content types
and caching headers, a conditional request answered 304, SPA shells for non-wiki
pages, directory listings, the model list, cached federated pages, fifteen MCP calls,
and two streamed Ask sessions frame by frame. 62 checks match. Four differences are
expected: the shell of a wiki page (no summary or server-rendered article yet), the
text of a query-parse error, and two cases where the Clojure server is deliberately
stricter or more correct (it refuses `..` path segments, and it answers HEAD for
viewer files, which Python answered 404).

Two deliberate changes in the server. **Hidden files and directories are never
served.** The Python server serves any file under the root, including `.env`, which
holds the API keys, and `.git`; its comments describe running it behind a public
tunnel. And the federated-wiki fetcher no longer has a contact address built into its
client identification: it sends a generic name unless `WIKI_FETCH_UA` (or the
per-wiki `<NAME>_UA`) is set. Fetching was not exercised against a live wiki, since
federated pages are fetched only at the operator's request.

For the write endpoints, each server was rooted on its own scratch copy of the
knowledge base (a git repository) and driven through the same 48 requests
(`scripts/port_parity_writes.py`): annotating a wiki page and stand-off pages,
highlights, every refusal, editing notes, saving pages (an edit, a stale mtime, removed
and unbalanced markers, stand-off markers moved, deleted and malformed), trashing, and
filing answers including an overwrite with its two git checkpoints. All 48 responses
match (23 successes, 23 refusals, 2 conflicts), and afterwards the two trees are
identical: every file under `wiki/`, `annotations/`, `trash/`, `sources/` and `raw/`,
the facts (ids and times aside), the git history and the git status. Separately,
every annotation file already in the repository is reproduced byte for byte when
parsed and rewritten. That needed care: PyYAML single-quotes a multi-line quote where
the Java library, though a port of it, would write a block scalar or a multi-line
plain one, so `wiki.edit` builds the YAML nodes itself.

**Summaries and the rendered article.** The summary store is no longer SQLite. It was
first a datascript database with datascript's own durable storage under the gitignored
`.wiki-summaries/` (the author's instruction); summaries are now committed graph facts instead,
one entity map per page in `graph/summaries/<ref>.json`, which the graph pipeline loads
(see [[graph-store]]) the author's instruction. The old store's 78 rows were carried over with
`summaries export` (old code) and `summaries import`, which converts its epoch times to
ISO strings.
Against the scripted model, sixteen summary commands print the same output as
`review_summaries.py`, the requests sent to the model are identical, the exports are
identical (times aside), and each side imports the other's export to the same result.
Scores were not compared, because that needs the embedding server; with it
unreachable both sides record no score.

The server-rendered article uses commonmark-java in place of markdown-it-py. Its
markup is not byte-identical, and need not be: the viewer re-renders the article on
load. For all 304 wiki pages the rendered text and the set of links are the same,
with one deliberate difference: bare URLs become links (2 in the corpus). The Python
renderer was configured to do that but never did, because the package its option
relies on is not installed. With a summary present, the page shell (title,
link-preview tags) is identical to the Python server's apart from that article markup.

**Extraction.** The extractors are rebuilt on Apache Tika (the author's instruction) rather than
ported line by line: PDFs go through PDFBox (one page at a time, with the same
`--- page N ---` markers), HTML through jsoup (the same rule as before: the text of
each leaf block element, blank lines between), and everything else, Word, RTF and
OpenDocument among them, through Tika's auto-detecting parser. Two things follow.
Word documents no longer need macOS's `textutil`, so extraction works anywhere the jar
runs. And the jar grows from about 12 MB to about 47 MB, almost all of it the PDF and
Office parsers.

The output is **not** the same, line for line, as the Python extractors', because the
underlying libraries differ, and existing `sources/` files are cited by page and line.
So **existing extractions must not be regenerated with this**; it is for new documents.
Measured against the 19 documents in `raw/` that have an extraction: the 9 HTML files
come out identical (4) or at least 97.5% the same word sequence; 8 PDFs have the same
page count and a median 98.8% match (the lowest 94.3%, a two-column paper); the Word
document matches `textutil`'s output 99.2%. The ninth PDF is a scan with no text
layer, which no extractor can read; `pdf-render` turns such pages into images.

**PDFs as Markdown** (`wiki.pdf-markdown`, 2026-12-29; the author's instruction). PDFBox's text lost
what its fonts say, and more than that: 23 of the 277 plain texts of `sources/` hold control
or private-use characters where a glyph had no character; in the DBSP paper 1821 glyphs had none, or
another letter in their place (`5 : 𝐴 → 𝐵` for `𝑓 : 𝐴 → 𝐵`), because the font's table of
characters is wrong though its glyphs are named rightly; and a composite font's glyph with no
character was passed over in silence. Now the glyph's name decides, and what has none is
marked `⟦?N⟧`. Over the 327 PDFs of `raw/` (60 pages of each at most) no letter of the plain
text is lost but the running heads left out on purpose; four files differ, where wrong
characters were put right or marked.

**Extraction to Markdown.** HTML and the Tika formats now extract to **Markdown** rather
than flat text, so an extracted page is nicely formatted in the viewer
(the author's instruction). HTML goes through a small jsoup converter: headings, emphasis,
absolute links, lists, block quotes, preformatted text, tables and hard line breaks, with
characters Markdown would misread escaped (a numbered paragraph `2. The …` becomes `2\. The
…`, as in Markdown made by hand from such pages). It keeps only the page's main content: `<main>` (or
a lone `<article>`) or the body, narrowed one child at a time while a single child holds 80%
of the prose and no sibling before it carries a top-level heading, which drops the Holy See's
menus, font-size buttons and footer but keeps a title above the article (`--all` keeps the whole
body). Notes become Markdown footnotes (`[^N]` in the text, `[^N]: …` for the note), found in
one of two ways (the author's instruction). **Where the page links its notes, the links are followed**: a
reference and a note whose anchors point at each other (`<a name="-3" href="#$3">` in the text,
`<a name="$3" href="#-3">` at the note) are paired by name, numbered in the order the notes are
printed, and nothing is inferred from numbering. **Otherwise** a trailing run of paragraphs
numbered 1, 2, 3… (`1.`, `(1)` or `[1]`) is taken as the notes — but only if the text before
it refers to one of them as `[N]`, `(N)` or a superscript, since a document's own numbered
paragraphs are such a run too. (That guard and the anchors were added after the extractor made
footnotes of the 49 numbered paragraphs of sollicitudo-rei-socialis, whose real notes are
linked and begin with a bold number the run did not recognise.) Word, RTF, OpenDocument and EPUB go through Tika's XHTML into the same converter.
PDFs stay plain text with page markers. First used for three long HTML documents with footnotes (one and its Latin original, with 35 and 36 of them).

Not ported, and still Python or shell: `doc_to_md.py` (a Word treatise to Markdown
chapters with footnotes and Bekker ranges, built on pandoc), `export_print.py` (a
printable slice of a source with the operator's notes as sidenotes) and `org_to_md.sh`
(Org export, through Emacs, which is the right tool for Org). `bulk_highlight.py`
(interactive filing of highlights) was ported after all, as `bin/wiki bulk-highlight`;
the one-off script `extract_clim_spec.py` was removed; a fetcher for one site was removed too and
later ported (the author's instruction; now a plugin); and
`find_uningested_raw.py` was superseded by the graph health check.

**nREPL.** While `serve` runs it also starts an nREPL server for live development
(the author's instruction): on 127.0.0.1 only, since an nREPL is remote code execution, on a
free port written to `.nrepl-port` in the working directory (removed on exit).
`--nrepl-port N` pins the port and `--no-nrepl` turns it off. It works from the jar
too: connected to a running jar, a redefinition changed what the server returned
without a restart.

**Anthropic's models, through Anthropic's own API** (the author's instruction). The model
servers the engine speaks to are OpenAI-style chat servers (llama.cpp, OpenRouter).
The Anthropic provider (once `wiki.anthropic`; now the framework's plugin `libs/moldable/resources/plugins/anthropic.clj`, active when `ANTHROPIC_API_KEY` is in the environment,
beside `local` and `openrouter` — [[plugins]], the author's instruction) is a second kind of backend: a `models.json` entry whose `api_base` is
`https://api.anthropic.com` (key `ANTHROPIC_API_KEY`, `model` a Claude model id) is
spoken to through the Messages API with the official Java SDK
(`com.anthropic/anthropic-java`), not through an OpenAI-compatible shim. Its
`chat-stream` has the contract of `wiki.ask/chat-stream` — the same options, the same
`reasoning` / `content` / `toolcall` / `usage` deltas — and `wiki.ask/chat-stream` hands
over to it as a registered model provider (`wiki.plugin/provider!`, found by the `api_base`;
a plugin registers another the same way, [[plugins]]), so the Ask engine's tool loop, the summaries, the graph
drafter and the moldable UIs' prompts run on a Claude model unchanged. What differs is
translated in that one namespace:

- the conversation: a system message becomes the top-level `system` (marked cacheable:
  the conventions and catalog lead every Ask request), an assistant turn's tool calls
  become `tool_use` blocks, and the tool results that follow it are gathered into one
  user message;
- an assistant turn that called tools goes back **exactly as the model wrote it**,
  thinking blocks included, since the API ties thinking to the turn it came with: the
  namespace remembers each such turn by its tool-call ids;
- **the tools never change within a conversation.** The API binds a turn's thinking to
  the conversation it was written in, its list of tools included, and refuses a request
  that replays the thinking under different tools (400, "The block is bound to a different
  conversation … The `tools` list differs"). The loop used to withdraw the tools on its last
  step (or keep only `submit_answer` in review), which broke every refine that used up its
  look-ups. A provider now declares `:fixed-tools`: the loop (`wiki.ask/run-loop`) sends it
  the same tools on every step, says in an appended message that the last look-up is done
  (`last_step`, `last_step_review` in `libs/wiki/resources/wiki/ask.json` — said once, and kept), answers
  a look-up asked for after that with "Not run" instead of running it, and does not retry
  without tools after an error. Other servers are spoken to as before;
- what these models reject is not sent — no `temperature`, no forced tool choice — and
  thinking is adaptive, shown in summary so the reasoning stream is not empty;
  `max_tokens` below 16000 (a figure tuned for a small local model) is raised to 64000,
  since thinking shares the budget;
- from an entry's `extra_body`: `effort` (`high` if absent) and `"fallbacks": "default"`,
  which asks the API to re-run a request the model declines on another model within the
  same call (a beta; set on the Opus, Sonnet and Fable entries, which support it);
- an image part (OpenAI's `image_url` with a `data:` URL, as a frame's world is shown a
  page; the author's instruction) becomes an image block, its cache breakpoint kept;
- a refusal, or an API error, is reported as an error with its category or status.

The entries: `claude-opus` (Claude Opus 5.5), `claude-sonnet` (Sonnet 5.5),
`claude-haiku` (Haiku 5.5), `claude-fable` (Fable 5.2). The registry's default is
unchanged. **Tested against a stand-in for the API, not the API**: the tests run the
SDK's real request building and stream parsing against a local server that answers in
the Messages API's streaming format (the request's shape, thinking / text / tool-call
deltas, the round trip of a tool-using turn, an authentication error), and the whole
Ask loop was run that way once; no key was available to call the service itself, so
model ids, the fallback beta and billing behaviour are as documented, unverified here.

**The environment is a value** (the author's instruction). `System/getenv` is called in one
kind of place, an entry point — `wiki.main/-main`, and `dev/user.clj` for a REPL — which
hands what it read to `wiki.env/init!`. Everything else asks `wiki.env`: a model's API
key (`wiki.models/api-key`, the variable a `models.json` entry's `key_env` names), the
model and embedding servers (`ASK_API_BASE`, `EMBED_API_BASE`, …), `SUMMARY_MODEL`, the
root secret (`WIKI_SECRET`), a federated wiki's cookie, `WIKI_ROOT`. So the
configuration can be seen, and passed in: `(user/go {:env {"SOME_API_KEY" "…"}})` lays a
map over the process's environment for that run. Values that used to be read when a
namespace loaded (the default model server, the embedding server) are now functions,
read when asked, since the entry point sets the environment after the code is loaded.
**The CLI reads the knowledge base's `.env` too** (the author's instruction): `wiki.main/-main` lays
it under the process's environment once the root is known (`wiki.env/read-file`,
`wiki.env/under!`), so a command, `frame` among them, has the model keys `serve.sh` gives
the server, and a variable set in the shell wins over the file's. `user/load-env!` reads
the file with the same reader, laid over instead. Under test there is no environment unless
a test supplies one (a test calls `wiki.main/run`, which reads no `.env`), and a test fails if any
other source file mentions `System/getenv`. (git, run for the viewer's saves, inherits
the process's environment as any child process does.)

**Keys and new libraries from the REPL** (the author's instruction). `dev/user.clj` keeps what it lays
over the process's environment, so three things set a variable — a model's API key,
say — for the running program, at once (keys are read when needed, so nothing
restarts) and across the server's restarts:

- `(load-env!)` re-reads `.env`, the file `serve.sh` and `bin/repl` source — the way to
  add a key while the REPL is up, and the one that keeps it out of the REPL's history;
- `(env! {"NAME" "value"})` sets variables directly (a nil unsets one), e.g. with the
  value read from a file;
- `(go {:env {…}})` does the same when the server starts.

All three return the names set, never the values. And a **library added to `deps.edn`**
while the REPL is up is loaded into the running JVM by `(sync-deps!)`, which `restart`
and the watcher (it now watches `deps.edn` too) call first: a reload re-reads source
but cannot add a jar, so without it a namespace using a new dependency fails with
`ClassNotFoundException` until the REPL is restarted — as `wiki.anthropic` did the day
its SDK was added. It uses Clojure 1.12's `add-libs`; a library removed or changed in
version still needs the REPL restarted.

**The REPL workflow** (the author's instruction) needs no jar at all: `bin/repl` (= `clojure
-M:dev:repl` after loading `.env` as `serve.sh` does) starts an nREPL with cider's
middleware on the sources, with `dev/` and `test/` on the classpath and
`dev/user.clj` loaded. There `(go)` starts the server (`(go {:port 8790 :auth? false})`
takes any `wiki.server/start!` option), `(stop)` stops it, `(restart)` stops, reloads the
changed namespaces with tools.namespace and starts again with the same options, `(wiki
"build-index")` runs any command in-process, and `(run-tests)` runs the JVM tests. The
server is a plain start/stop pair, `wiki.server/start!` (an options map -> a system map
of http-kit stop functions and the tunnel process) and `stop!`; the `serve` command is
`start!` on its parsed arguments plus a block. The handler is passed as a var, so
re-evaluating `handler` takes effect without a restart. `dev/` itself is outside the
refresh dirs, since reloading `user` would forget the running system. While the server
runs, `user` **watches** `src/`, `test/` and `resources/` (polling modification times
twice a second) and on a save stops the server, refreshes and starts it again
(the author's instruction): a source change reloads that namespace and its dependents, a resource
change (the prompts and tool definitions are read once, at load) reloads everything, and
a file that fails to compile prints its error and leaves the server stopped until the
next save. `(unwatch)` and `(watch)` switch it off and on; `(stop)` stops both.
`bin/repl :cljs` adds shadow-cljs, for the ClojureScript builds from the same JVM, and its
nREPL middleware to the REPL's, so the one nREPL serves ClojureScript too: CIDER's sibling
ClojureScript REPL (`shadow`, build `:ui`) works on `.nrepl-port` once `(cljs!)` has started
the watch (the author's instruction).

One thing the comparison turned up about the embedding server itself: its output depends
slightly on the requests it handled just before (each of its parallel slots appears to
reuse what it last evaluated). With Python alone, a build that follows a search query and
a build that follows another build differ by up to about 1e-3 in the vectors of the first
document embedded (cosine 0.99999); like-for-like runs are bit-identical. So stored
vectors are reproducible only up to that, whichever implementation builds them.
`scripts/port-parity.sh` sends the same long query before each build, enough to occupy
every slot, so that the two builds start from the same server state.

The embedding server sits on the LAN, and macOS's Local Network privacy can block a
JVM (or Python) process from reaching it while `curl` still works; the command then
fails with "cannot reach the embedding server". The comparison above was run through
a local forwarder for that reason.

**Why `wiki.text` exists.** Byte-identical output needs the two languages to agree on
details where Java's defaults differ from Python's, so the port goes through helpers
rather than the nearest `clojure.string` function:

- whitespace: Python's `strip` removes no-break spaces; Java's `trim` does not;
- line breaks: `splitlines` splits on more characters than `\n` and `\r`, and in a
  regex Python's `$` and `.` treat only `\n` as a line break;
- `\w`, `\s`, `\d` are Unicode-aware in Python patterns, and `\w` excludes combining
  marks;
- length and slicing count code points, not UTF-16 units;
- reading a text file converts `\r\n` to `\n`;
- sorted directory listings compare path component by component;
- JSON is written with Python's separators, escapes and key order;
- folding drops exactly the characters with a canonical combining class. The JDK has
  no accessor for that class, so `wiki.fold` infers it from how NFD normalization
  reorders a probe string.

## The libraries can be split off

The three libraries under `libs/` — `peg`, `markdown`, `moldable` — are kept so that each can
become a repository of its own with `git subtree split` (the author's instruction: "we need to make sure I
can split the three libraries using git subtree split"):

```
git subtree split --prefix=libs/peg      -b peg
git subtree split --prefix=libs/markdown -b markdown
git subtree split --prefix=libs/moldable -b moldable
```

Each directory holds everything it needs and nothing of the wiki's: its `deps.edn`, sources,
tests and test data, a `.gitignore`; `moldable` also its stylesheets
(`resources/co/fwoar/moldable/css/`), the built script and stylesheet of its own page, and the
`shadow-cljs.edn` and `build.sh` that make them. This was checked by splitting all three,
cloning the branches side by side and, in the clones, running each library's tests and
`moldable`'s build — which produced the committed files byte for byte.

- **What the wiki takes from them**: the viewer's `ui.css` and `graph.css` are copies of the
  library's stylesheets, written by `scripts/build-moldable.sh` (`check-links` reports a copy
  that has fallen behind); edit the library's.
- **They are repositories now** (`github.com/fiddlerwoaroof/co-fwoar-peg`, `co-fwoar-markdown`, `co-fwoar-moldable`), and
  name one another by repository (the author's instruction: "point the markdown at the peg dependency.
  Moldable should depend on markdown for the markdown component"): `markdown`'s `deps.edn`
  names `peg` by `:git/url` and `:git/sha`. `moldable` depends on `markdown` — its `:markdown`
  component and the default `:page` and `:markdown` capabilities draw with it — and names it
  the same way.
- **The wiki still builds from `libs/`**: its own `deps.edn` names all three by
  `:local/root`, and a dependency an application names takes the place of one its libraries
  name. The clojure CLI nevertheless fetches a repository a library names, once, to read the
  commit (`~/.gitlibs`): a first build needs the network, and a commit a library names must
  exist on GitHub before the wiki that contains the library can be built.
- **Publishing them** (the author's instruction): `scripts/publish-libs.sh` splits and pushes the libraries
  in the order they depend on one another: `peg`, `markdown`, `moldable`, the program
  (`wiki`), then `moldable-native`. Where a
  library's published commit has moved, the commit the next one names in its `deps.edn` is
  brought up to it and committed here first (for `moldable`, after `scripts/build-moldable.sh`,
  since its `deps.edn` is among what its built script is stamped with), and only then is that
  one split: a commit is never named before it is on the remote. Each such commit holds
  only the files it names (`git commit -- PATHS`), so anything else already staged stays
  staged and out of it (the author's instruction). Each one published is rejoined
  — a merge commit that changes nothing, recording the commit it was split from and
  sparing the next split a walk of the whole history (the author's instruction;
  [[command-reference]]). It refuses to run with
  uncommitted changes under `libs/`; `--dry-run` says what would be pushed and changed
  without pushing or committing. The remotes are `$LIBS_PUSH_BASE<name>`
  (`git@github.com:fiddlerwoaroof/co-fwoar-` by default), branch `main`.
- **Run from GitHub**: `clojure -Sdeps '{:deps {co.fwoar/moldable {:git/url
  "https://github.com/fiddlerwoaroof/co-fwoar-moldable" :git/sha "<commit>"}}}' -M -m
  co.fwoar.moldable.run DIR [PORT]` serves a project directory with no checkout at all
  ([[moldable-ui]]); http-kit is a dependency of the library for that.
- **History**: a split carries the commits that touched the directory. The files were moved
  into `libs/` recently, so `peg` and `markdown` start at that move; their earlier history is
  under `libs/wiki/src/wiki/` in this repository.

## The program is a library too

The wiki's core — the program itself — is the fourth library, `libs/wiki` (`co.fwoar/wiki`),
so that it can be split off like the other three (the author's instruction: "split the wiki core into
a forth library").

- **What moved**: the program's code (`src/wiki/` → `libs/wiki/src/wiki/`), its resources
  (`resources/` → `libs/wiki/resources/`: the prompts and tool definitions, the `local`
  provider plugin) and the viewer's static files (`viewer/` → `libs/wiki/resources/viewer/`).
  The viewer is now on the program's classpath wherever the program is, so a knowledge base
  needs no copy: the server takes `--viewer DIR`, else `<root>/viewer`, else the program's own
  — the library's directory when it is run from its sources, the jar's entries otherwise.
- **`libs/wiki/deps.edn`** lists what the program depends on and names `peg`, `markdown` and
  `moldable` by a published commit. This repository's `deps.edn` is now only the four
  libraries named by path, the REPL's two, and the aliases.
- **A pin that had been implicit**: Tika brings a newer commonmark than the 0.24.0 the
  footnote and autolink extensions are built for. While everything was listed at the top
  level the listed version won; reached through a library, Tika's did, and a page with a
  footnote failed to render. The library leaves commonmark out of Tika's dependencies, so the
  versions are what they were.
- **`bin/wiki` is `clojure -M:run`** in a checkout ("bin/wiki should probably just wrap a
  clojure invocation?"): it changes to the knowledge base's directory and execs the clojure
  CLI, where it used to ask the CLI for a classpath, make it absolute and run `java` itself to
  keep the caller's directory. A relative file argument is therefore relative to the
  knowledge base. The container's and a jar's ways of running it are as they were.
- **What has not moved**, and why: the build scripts (`scripts/build-ui.sh`,
  `build-cljs.sh`, `build-edge.sh`, the image build) with `shadow-cljs.edn` and the npm
  configuration, the tests (`test/`: they run against this knowledge base's pages and data)
  and the edge Worker's glue (`edge/`). So `libs/wiki` is not yet self-contained in the way
  the other three are: it carries its compiled `resources/viewer/ui.js`, rebuilt from here.
  `scripts/publish-libs.sh` splits and pushes it last, as `co-fwoar-wiki`, once that
  repository exists.
- **Namespaces are still `wiki.*`**, not `co.fwoar.wiki.*`: renaming them touches every page
  of this wiki that names one.
- **What was this knowledge base's has come out of it** (the author's instruction: "split the others"):
  the viewer's typefaces (a theme plugin: [[plugins]]) and the operator's server addresses,
  which were the program's defaults — `wiki.embed` now takes the embedding server from
  `$EMBED_API_BASE` or the knowledge base's `models.json` (`"embed": {"api_base" "model"}`) and
  says so when there is neither, and `wiki.ask` has no server of its own where a call names
  none. Still in the program, and harmless: the wine examples in a docstring, the names of
  three federated namespaces in a colour table, the kinds named in the designer's prompt,
  and the tagline.
- **Nothing local leaves by a split** (the author's instruction: "make sure that the library split history doesn't
  accidentally upload the local-only stuff"). `scripts/local-only.txt` lists what may not be
  published — font files, secrets' files, the operator's addresses and sites, the licensed
  typefaces by name, anything shaped like a capability token — and `scripts/publish-libs.sh`
  checks each library against it before pushing (`guard`): its files as they are, and for a
  library published with its commits, everything those commits ever added. A match stops the
  run before anything of that library, or of those after it, is pushed.
- **The program's published history begins with a squash** (the author's instruction: "Can we split a subtree and
  simultaneously compress it to a single (initial) commit?" — yes, and only for the first publication: history follows the initial commit). The first publication is one commit whose tree is `libs/wiki`
  as it then was (`git commit-tree HEAD:libs/wiki`, no parent), so nothing of this
  repository's earlier history goes with it — the commit in which the fonts sat under
  `libs/wiki` for a moment is not there. From then on each commit here that changes
  `libs/wiki` becomes a commit there, on top of the published head, with its message, author
  and date; every published commit names the commit here it came from (`Source-Commit:`),
  which is how the next run knows where to go on. The guard reads those commits too — what
  they add and what they say. Published so: `github.com/fiddlerwoaroof/co-fwoar-wiki`, one
  commit. The other three keep being split with their history, which was already public.

## Sources

- `facts#654ae35d` (the operator: share names should be longer — `ticket:9adb8810`)
- the author's instruction (operator: shadow-cljs in the REPL's JVM; `(cljs!)` and `(cljs-stop!)` in dev/user.clj, described in [[plugins]])
- `libs/wiki/src/wiki/forms.cljc`
- [[facts#f9185601]] (this documentation came with the tool)
