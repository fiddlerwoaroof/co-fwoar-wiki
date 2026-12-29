(ns wiki.server
  "The HTTP server for the wiki viewer.

  Clean URLs, no /viewer/ prefix; namespaces match wikilink namespaces:

    /                          the index
    /log, /facts               the operations log, facts.md
    /<ref>                     a wiki page
    /wp:<slug> &c.             a federated wiki page
    /source:<name>, /raw:<path>  an extracted source, a raw document or directory
    /graph                     the Datalog explorer

    GET  /api/wiki/<wiki>/<slug>  {title, url, revision, fetched, wikitext} for a
                               federated page; fetched and cached on first request
                               (/api/wp/<slug> is the wp alias)
    GET  /api/raw-ls/<path>    {path, entries: [{name, dir}]} for a raw/ directory
    GET  /api/source-ls/<path> the same for a sources/ directory
    GET  /api/models           the Ask model registry, for the picker
    GET  /api/neighbours?ref=  {ref, neighbours}: the documents most like one, by the
                               embeddings as committed (wiki.neighbours: nothing is
                               embedded); ?uncovered=1 {uncovered}: the sources least
                               like any wiki page. Only what the reader may read
    GET  /api/coverage         {coverage}: how the wiki cites each of its sources
                               (wiki.source-coverage/said); /api/collisions {collisions}:
                               where the plans that wait meet (wiki.frame-collisions/said).
                               Both for a reader of the whole graph, else 404
    POST /api/embed-query      {q} -> {embedding, dim}: proxies the embedding server,
                               so the viewer's semantic search needs no cross-origin access
    POST /api/ask              {q, model?, top?, use_tools?, draft?, draft_ref?,
                               prior_model?, instruction?} -> text/event-stream, one
                               `data:` frame per wiki.ask event
    POST /mcp                  MCP over Streamable HTTP (JSON-RPC): four read-only
                               tools — ask_wiki, search, read_page, graph_query;
                               `mcp` opens it, and each call reads only what the
                               token's `read` (and ask/embed) allow. And a world's
                               tools (wiki.frame-world: frame_instantiate,
                               frame_agenda, frame_read, frame_fill, frame_patch,
                               frame_excuse, frame_switch, frame_finish,
                               frame_judge, frame_call), each
                               needing `world`, whose writes are proposals on the stage

  Static resolution: the viewer's own files are served from the root (/app.js,
  /style.css, /fonts/...), then a knowledge-base file that a namespace's ref
  designates (/wiki/x.md, /raw/..., /sources/...), as a read of that ref — and no
  other file, whatever is on disk (`static-get`, wiki.access); namespaced or
  extensionless paths fall back to the viewer SPA, which routes by pathname. The viewer's files come from
  --viewer DIR, else <root>/viewer, else the copy inside the jar — so the jar alone
  can serve any knowledge base. Caching is disabled, except that the large
  generated blobs are cached but always revalidated.

    GET  /api/page-src?ref=    {ref, namespace, text, mtime, materialized}: the raw
                               source of an editable page (wiki/source/raw); the
                               mtime guards a save against clobbering a concurrent change
    POST /api/save-page        {ref, text, base_mtime?, materialized?}: writes the page
                               and reindexes; enforces the annotation invariants (400),
                               returns warnings; a base_mtime mismatch is a 409
    GET  /api/ui[?sources=1]   the UIs, the components, their sources (a renderer's
                               library); with sources=1 also every UI's EDN source
    GET  /api/ui/<name>?format=panes[&texts=1]: a UI's pane tree, for a port that draws
                               natively; with texts=1 also the pages' texts it read
                               (less those named in texts-held=REF:VERSION,…, held already)
                               and what it was told is like what (\"like\": {neighbours
                               {ref [...]}, uncovered [...]}, where its panes show any)
    POST /api/ui-panes         {name, state[, known]}: a UI's pane tree, as GET /api/ui/<name>?format=panes;
                               for a state too long for an address, or with known ({uid token}:
                               the panes a port holds, by the tokens such a tree says; {} at
                               first), which leaves those panes out
    POST /api/ui-view          {name, state, object, view[, type, source, have, draw, form]}: one view of an
                               object apart from its UI — what an :inspector did not work out —
                               as its data (what drawing it read: co.fwoar.moldable.cut), which the
                               asker draws with the same code; with draw, its HTML. form \"pane\"
                               is a port's: the view is drawn as its pane; texts=1 and
                               texts-held in the query are as for a pane tree
    POST /api/texts            {refs, held?, budget?}: pages' texts in bulk, for a port that
                               draws from its own copy (fetching ahead): each ref, in the
                               order given, that this request may read — less those whose
                               version it holds already (held {ref version}, `text-version`),
                               and no more once budget bytes are sent -> {texts {ref text},
                               unchanged [ref], over [ref], missing [ref]}; `read`
    POST /api/annotate         {page, text, note, occurrence, kind?}: wiki pages get
                               [[<ann:id]] markers around the selection; stand-off
                               pages get a frontmatter anchor and are left untouched
    POST /api/edit-annotation  {id, note}: rewrites the note body only
    POST /api/trash-annotation {id}: moves the note to trash/, removes its markers
    POST /api/reply            {object, text}: what the operator says in reply to
                               something a UI shows, recorded as a fact
    POST /api/ticket-start     {object, text}: a ticket taken, by who `text` names — refused
                               (409) when someone has it; like the three below it needs
                               `change` on the object, asked of the token narrowed to it
    POST /api/ticket-done      {object, text}: a ticket closed, `text` what was done
    POST /api/ticket-drop      {object, text}: a ticket dropped, `text` why
    POST /api/review-resolve   {object, text}: a review item resolved, `text` what was done
    A write of the checkout (these, /api/change, /api/save-page, /api/file-answer,
    /api/ticket, /api/ui-save, /api/ingest) sent with the header `Write-Id: <id>` — an id
    made where it was written, as a native app's outbox does — is applied at most once
    however often it is sent, and answered again with what it was answered the first
    time; the answer says what became of it in `Write-Outcome: applied | conflict |
    refused`, and a conflict's body what is held now (\"current\") (wiki.writes).
    Every answer to a request that has a pairing names it (`Write-Pairing`), and a
    write with an id that names another than the one in force, or none, is refused
    (`pairing-name`)
    An upload filed, an answer filed and a UI saved are all there or not at all wherever
    the server stops, sent with an id or with none (wiki.writes/whole!)
    POST /api/frame-check      {world}: a world's plan checked and recorded; `apply`
    POST /api/frame-apply      {world}: its accepted steps applied under the capability made
                               of them; then its cleanup begins by itself (\"cleanup\": the
                               job, wiki.frame-cleanup/after-apply!); `apply`
    POST /api/frame-cleanup    {world, dry_run?, fact?}: cleanup after a world was applied
                               (wiki.frame-cleanup), on a thread of its own — the graph's
                               store laid over, never applied; 409 while one runs; `edit`
    POST /api/frame-cleanup-events {world, after?}: its steps as Server-Sent Events, each as
                               it comes, then {type end, status}; `apply`
    POST /api/follow           {sources?}: the client's one stream of the sources its views
                               follow (:follow), as Server-Sent Events — {type open, stream},
                               then each source's rows with its key, now and again each time
                               they change — over the graph the opening request may read; `read`
    POST /api/follow/subscribe {stream, sources [{key, query, inputs, view, …}]}: more sources
                               on that stream -> {stream, keys}; only the token that opened it
                               (403), and 410 for a stream that has ended; `read`
    POST /api/follow/unsubscribe {stream, keys}: sources let go of -> {stream, keys}; `read`
    POST /api/rebuild-events   one Server-Sent Event when no rebuild is under way
                               ({type end, rebuilt}); `read`
    POST /api/frame-cleanup-status {world}: that cleanup's steps so far, and whether it
                               runs, ended or stopped; `apply` (whoever approved follows it)
    POST /api/frame-retry      {world, from?, model}: a world restarted in place from what
                               its verification found, then verified again
                               (wiki.frame-retry), as a task run -> {id}; `ask` of the model
    POST /api/frame-resume     {world | run, model, world_model?}: a world or a task run that
                               stopped, taken up where it stopped (wiki.frame-resume): only
                               the open slots asked, then up to the approval -> {id}; `ask`
                               of the model
    POST /api/ingest-file?batch=&file=   the body is one uploaded file, staged
    POST /api/ingest           {batch, name?, note?, model?}: files the staged batch in raw/
                               (never over anything), commits it, and queues a
                               request for the LLM to ingest it (wiki.ingest); with a
                               model, a task run takes it at once and goes up to its
                               plan's approval (\"run\": {id} or {error}; `ask` of it)
    POST /api/share-preview    {ref, depth} -> the pages a share would cover, and their links
    POST /api/share            {ref, mode, depth, pages? | without?, expires?, note?} -> the link
    POST /api/list             {op, object, values}: the owner's lists (wiki.lists/act!, the
                               command shared-list) — made, added to, linked, synced, closed;
                               a link's address only in the answer to the one that asked
    POST /api/file-answer      {ref, title?, question?, answer, model?, overwrite?}:
                               writes a wiki page from a Query answer, with a
                               provenance [[facts#id]]; refuses to overwrite unless
                               overwrite=true, which checkpoints the page in git first

    GET  /s/<name>/…           a share link (wiki.share). The name is the permission, and
                               stays in the address of everything the share serves. For
                               one page: that page, rendered standalone. For a sub-wiki:
                               the viewer under /s/<name>/ (viewer/share-boot.js makes it
                               run under the prefix), given only the covered pages, with
                               the catalog, index, backlinks and graph cut down to them

  --share-port N opens a second listener, on localhost, that serves share links and
  the sessions they start and nothing else — no POST (so no Ask, MCP, embedding or
  sign-in), no API but a share's own scoped search and graph, and nothing that starts
  a model (a shared page never seeds its summary); --share-tunnel tailscale|cloudflared puts
  it on the internet (Tailscale Funnel, or a Cloudflare quick tunnel) and records the
  public address in the hidden .wiki-share-base for `wiki share` to print.
  Names that are no share are counted by where they come from, and a source that
  misses too often is answered 429 for a while (wiki.share-limit); behind a proxy
  on this machine that source is the address in the header --share-proxy-header
  names (CF-Connecting-IP with --share-tunnel cloudflared), and without one a
  request from this machine is not limited.

  Access is by capability (see wiki.cap). A request presents a token in an
  `Authorization: Bearer` header or the session cookie; a request with none gets
  the anonymous capability, read-only by default (--anonymous OPS|none changes
  it; --no-auth turns checking off). Each route needs one operation: read for
  GETs (fetch for a federated page not yet cached), embed for /api/embed-query,
  ask for /api/ask (the model caveat applies), mcp for /mcp, annotate for the
  annotation endpoints, edit for /api/save-page (the ns caveat applies), file
  for /api/file-answer and ingest for the uploads. The browser signs in by POSTing a token to /api/session,
  which sets an HttpOnly, SameSite=Strict cookie; the viewer does that when opened
  at /#cap=<token> (a fragment is never sent to a server or logged) and then
  removes it from the address bar. GET /api/session reports what the caller may
  do (and, in words, what it may not; and what a paired device is called); DELETE signs out.

  While it runs, the server also starts an nREPL server for live development:
  bound to 127.0.0.1 only (an nREPL is remote code execution — never expose it), on
  a free port written to .nrepl-port in the working directory. --nrepl-port N pins
  the port; --no-nrepl turns it off.

  Ported from scripts/serve.py (since removed). **Every address is a row of
  wiki.access/routes** — the operation it needs, with what context, and what it asks
  besides — and one with no row is refused: `gate!` asks the row before anything is
  read or done for a request."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as http]
            [nrepl.server :as nrepl]
            [wiki.restricted :as restricted]
            [wiki.access :as access]
            [wiki.peers :as peers]
            [wiki.ask :as ask]
            [co.fwoar.moldable.change :as change]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.command-views :as command-views]
            [co.fwoar.moldable.interact :as interact]
            [co.fwoar.moldable.follow :as follow]
            [co.fwoar.moldable.routes :as routes]
            [co.fwoar.moldable.store :as mstore]
            [co.fwoar.moldable.trace :as trace]
            [co.fwoar.moldable.ui :as mui]
            [wiki.cap :as cap]
            [wiki.change :as wiki-change]
            [wiki.cli :as cli]
            [wiki.cleanups :as cleanups]
            [wiki.devices :as devices]
            [wiki.catalog :as catalog]
            [wiki.edge :as edge]
            [wiki.edit :as edit]
            [wiki.embed :as e]
            [wiki.fetch :as fetch]
            [wiki.frame :as frame]
            [wiki.frame-collisions :as frame-collisions]
            [wiki.frame-world :as frame-world]
            [wiki.frame-write :as frame-write]
            [wiki.frame-verify :as verify]
            [wiki.graph.stage :as stage]
            [wiki.graph.commands :as graph]
            [wiki.graph.derived :as derived]
            [wiki.graph.pipeline :as pipeline]
            [wiki.graph.present :as present]
            [wiki.graph.engine :as engine]
            [wiki.graph.temporal :as temporal]
            [wiki.forms :as forms]
            [wiki.headers :as headers]
            [wiki.index :as index]
            [wiki.ask-runs :as ask-runs]
            [wiki.task-runs :as task-runs]
            [wiki.ingest :as ingest]
            [wiki.models :as models]
            [wiki.namespaces :as nss]
            [wiki.neighbours :as neighbours]
            [wiki.markdown.wiki :as markdown]
            [wiki.render :as render]
            [wiki.search :as search]
            [wiki.lists :as lists]
            [wiki.share :as share]
            [wiki.share-limit :as share-limit]
            [wiki.source-coverage :as source-coverage]
            [wiki.review :as review]
            [wiki.tickets :as tickets]
            [wiki.env :as env]
            [wiki.plugin :as plugin]
            [wiki.summaries :as summaries]
            [wiki.sync :as graph-sync]
            [wiki.text :as text]
            [wiki.ui :as wiki-ui]
            [wiki.ui-store :as ui-store]
            [wiki.views :as views]
            [wiki.web :as web]
            [wiki.writes :as writes])
  (:import (java.io File InputStream)
           (java.net JarURLConnection URLDecoder)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.security MessageDigest)
           (java.time Instant ZoneOffset ZonedDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def ^:private config
  "MCP tool definitions and protocol constants, the site description (see
  resources/wiki/server.json)."
  (delay (json/read-str (slurp (io/resource "wiki/server.json")))))

(def ^:private viewer-dir
  "Directory holding the viewer's files, or nil to use the copy on the classpath."
  (atom nil))

;; --------------------------------------------------------------- capabilities

(defn- anonymous-set
  "\"read,embed\" or \"none\" -> the set of operations a request with no token is given."
  [text]
  (if (= text "none") #{} (set (remove #(= "" %) (str/split (str text) #",")))))

(def ^:private auth
  "Whether capabilities are checked, and what a request with no token may do (the
  policy's switch :anonymous, wiki.access, unless `wiki serve --anonymous` says)."
  (atom {:enabled true :anonymous (anonymous-set (access/switch :anonymous))}))

(defn- unexpired?
  "Do a decoded token's `before` caveats still hold?"
  [t]
  (cap/permits? {:caveats (filterv #(str/starts-with? % "before ") (:caveats t))} {}))

(defn- presented-token
  "The token a request carries: a Bearer authorization, else the session cookie.
  A cookie that no longer holds a valid token (revoked, expired, or from before the
  secret changed) counts as no cookie: the browser is signed out, not locked out — it
  must still be able to load the viewer and sign in again, and is answered as a visitor
  with no token is, never more."
  [request]
  (or (some->> (get-in request [:headers "authorization"]) (re-matches #"(?i)bearer\s+(\S+)") second)
      (when-let [c (some->> (get-in request [:headers "cookie"]) (re-find #"(?:^|;\s*)wiki_cap=\"?([^;\s\"]+)\"?") second)]
        (when (some-> (cap/decode c) (#(and (cap/authentic? %) (unexpired? %)))) c))))

(defn- request-endpoint
  "The Iroh endpoint a request came from, as the transport proved it
  (co.fwoar.moldable-native.iroh puts it in a key of the request map, which no
  HTTP client can set), or nil for a request over HTTP: what a token's `endpoint`
  caveat is checked against."
  [request]
  (:co.fwoar.moldable/endpoint request))

(defn- anonymous-ops
  "What a request with no token may do: the anonymous capability over HTTP, and
  nothing over Iroh — a device is given exactly its own token, so a request over Iroh
  without one (an unpaired endpoint, on the one open path) reads nothing anonymously."
  [request]
  (if (request-endpoint request) #{} (:anonymous @auth)))

(defn- refuse [status & msg]
  (throw (ex-info (apply str msg) {:status status})))

(defn- authorize!
  "Allow the request to perform `op` (in context: {:ns :model}), or throw 401/403."
  ([request op] (authorize! request op nil))
  ([request op ctx]
   (when (:enabled @auth)
     (if-let [token (presented-token request)]
       (let [t (cap/decode token)]
         (cond
           (not (and t (cap/authentic? t))) (refuse 401 "invalid or revoked capability token")
           (not (cap/permits? t (assoc ctx :op op :endpoint (request-endpoint request))))
           (if (cap/permits? t (assoc ctx :op op :endpoint (request-endpoint request) :now Instant/EPOCH))
             (refuse 403 "this token has expired"
                     (when (= op "pair") ": run `wiki pair` again for a new code"))
             (refuse 403 "this token does not allow '" op "'"
                   (when (:ns ctx) (str " on " (:ns ctx) " pages"))
                   (when (:model ctx) (str " with model " (:model ctx)))))))
       (when-not (contains? (anonymous-ops request) op)
         (refuse 403 "this needs the '" op "' capability — sign in with a token (see `wiki cap mint`)"))))))

(defn- permitted?
  "Would the request's token allow `op` in context `ctx`? authorize!'s test, as a
  boolean."
  [request op ctx]
  (or (not (:enabled @auth))
      (if-let [token (presented-token request)]
        (let [t (cap/decode token)]
          (boolean (and t (cap/authentic? t) (cap/permits? t (assoc ctx :op op :endpoint (request-endpoint request))))))
        (contains? (anonymous-ops request) op))))

(declare reindex! share-base-script)

(defn- pull-through!
  "A federated wiki's page that is not yet cached, fetched from its origin and
  cached, for a request whose capability allows `fetch` -> its text as the cache
  now holds it (wiki.ui-store/file-text), or nil: another namespace's ref, a
  request that may not fetch, a page the origin does not have. Only the page a
  request asks for by its address comes this way — never one a drawing merely
  mentions, or showing a page would fetch every page it links to."
  [request ref]
  (let [[ns rest] (nss/split-ref (text/strip (str ref)))]
    (when (and (:federated ns) (seq rest)
               (permitted? request "fetch" {:ns (:name ns) :ref (str ref)}))
      (try
        (fetch/cache-page! rest ns)
        (reindex!) ; searchable when the rebuild ends
        (ui-store/file-text ref)
        (catch Exception _ nil)))))

(defn- page-text
  "What a drawing may read of a Markdown document's text, under a reader's
  authority: (fn [ref] -> text, or nil)."
  ([may-read?]
   (fn [ref] (when (may-read? ref) (ui-store/file-text ref))))
  ;; with the request and the page it asked for: that page, where it is a federated
  ;; wiki's and not yet cached, is fetched (pull-through!)
  ([may-read? request asked]
   (let [asked (some-> asked str views/describe-ref (get "ref"))]
     (fn [ref]
       (when (may-read? ref)
         (or (ui-store/file-text ref)
             (when (and asked (= asked (get (views/describe-ref (str ref)) "ref")))
               (pull-through! request ref))))))))

(defn- share-coverage
  "What a drawing may be told of what a share link would cover (wiki.ui's :coverage
  capability): wiki.share/preview for a request that may make one, nothing for any
  other — as POST /api/share-preview answers only the `share` operation."
  [request]
  (when (permitted? request "share" nil)
    (fn [ref depth] (share/preview (str ref) depth))))

(declare whole-graph)

(defn- read-authority
  "What the engines that read on a request's behalf (the MCP tools, Ask) may read.
  Never ambient: reaching /mcp or /api/ask grants no reads of its own. Each page is
  checked as a `read` of that page — its namespace and ref in the context, so `ns`
  and `ref` caveats bind; the whole graph, which no query can be filtered down from,
  only with read authority over every namespace (no ns caveat, or `ns *`) and no
  ref caveat; semantic search only with `embed`, asked of a request that reads
  nothing (a confined token's holds; a `ref` token's does not), its hits each
  read as a page."
  [request]
  {:may-read?  (fn [ref]
                 (let [ref (text/strip (str ref))]
                   (if-let [op (restricted/operation ref)]
                     ;; an Ask run only `ask` reads, a peer only `share` (wiki.restricted)
                     (permitted? request op nil)
                     (permitted? request "read" {:ns (:name (first (nss/split-ref ref))) :ref ref}))))
   :may-graph? (permitted? request "read" {:ns "*"})
   ;; the query's text embedded reads nothing (co.fwoar.moldable.cap :reads-nothing);
   ;; every hit is then asked of :may-read?
   :may-embed? (permitted? request "embed" {:reads-nothing true})
   :may-ask?   (fn [model]
                 (permitted? request "ask" {:model model}))
   ;; the whole graph as it may read it, for a query no page can be cut from
   :whole-graph (fn [] (whole-graph request))})

(defn- present-snapshot
  "The graph as it stands, whole (wiki.web/load-snapshot): what `graph-of` cuts. Asked
  for only to be given to `graph-of`."
  []
  (web/load-snapshot))

(defn- graph-of
  "**The database a request is given: the one place it is made** (ticket:9adb8810).
  Whatever reads the graph for a request — a query, its cells, a drawing, a page's view,
  the catalog, a copy's difference, an agent's or a model's query, a change's
  comparison, the graph as it was — reads the snapshot this gives and no other, so what
  the request may not read is in no datom any of them can reach:

  - what asks an operation the request's token does not allow is not in it
    (wiki.restricted/readable): the Ask runs without `ask`, the shared lists and peers
    without `share`, and **the facts of the attributes the schema marks sensitive**
    without `wiki.restricted/sensitive` — so no count, comparison, negation or sort
    over one tells anything either: to such a reader the attribute has no facts;
  - and, for a reader whose capability does not open every namespace, only what is
    said of the pages it may read is (wiki.share/readable-db), which never holds a
    sensitive fact.

  `snapshot` is what is cut — the present (wiki.web/load-snapshot) unless given: the
  graph as it was (`reader-past`). With `every-page?` the second cut is not made: for
  what is asked of a token narrowed to one object and never answered from the graph (a
  change's comparison). nil without a snapshot.

  **Nothing else in this namespace hands a request the snapshot** (`wiki.access-test`
  reads the source for it): a new route asks here."
  ([request] (graph-of request (present-snapshot)))
  ([request snapshot] (graph-of request snapshot false))
  ([request snapshot every-page?]
   (when snapshot
     (let [open (restricted/readable snapshot #(permitted? request % nil))
           {:keys [may-graph? may-read?]} (when-not every-page? (read-authority request))]
       (if (or every-page? may-graph?)
         open
         (share/readable-db (or (presented-token request) [:anonymous (sort (anonymous-ops request))])
                            may-read? open))))))

(defn- acted-on
  "The graph an engine acts on for a request that holds the operation to make it act —
  a world's plan checked or applied (`apply`), a world retried or a task run (`ask`):
  the whole of it, since what is written must be right whoever asked. It is the
  engine's, **never what an answer is made from**: nothing a route answers reads it.
  nil where no graph is built."
  []
  (:db (web/load-snapshot)))

(defn- shares-graph
  "The database a share link's requests are given: the snapshot cut down to the pages
  the share covers (wiki.share/scoped-db) — never a sensitive fact, an Ask run, a list
  or a peer, whoever follows the link."
  [pages]
  (share/scoped-db pages (web/load-snapshot)))

(defn- graph-version "The version of the graph as it stands (its snapshot's `built`)." []
  (:built (web/load-snapshot)))

(defn- whole-graph
  "The whole graph as a request may read it (`graph-of`): the snapshot, less the local
  state its capability does not allow the operation of (wiki.restricted: the Ask runs
  `ask`, facts#10c781c7; the shared lists and their peers `share`, facts#2273e2e8; the
  sensitive facts). The routes that ask it have refused a request that may not read
  every namespace; such a request is given its own cut all the same."
  [request]
  (graph-of request))

(defn- graph-cut
  "What of the graph a reader of the whole of it may not read (`whole-graph`): the
  operations of wiki.restricted its token does not allow, sorted. A copy's trees are made
  and kept for each such cut (wiki.sync)."
  [request]
  (vec (sort (remove #(permitted? request % nil) restricted/operations))))

(defn- reader-snapshot
  "The graph a request's pages are drawn from (`graph-of`): the whole snapshot for a reader
  whose capability opens the whole graph, else the snapshot cut down to the
  pages that capability lets it read (wiki.share/readable-db) — so a page is
  drawn by its view for every reader, from what that reader may see and nothing
  more."
  [request]
  (graph-of request))

(defn- reader-past
  "The graph's past as a request may read it: {:history (fn [ref-or-reference]) :as-of
  (fn [moment] -> snapshot)}, each cut down to what the request's token lets it read, as
  its reads of the present are (wiki.graph.temporal): the graph as it was is cut by
  `graph-of`, as the present is — the past of an Ask run, a shared list or a price is
  no more open than its present."
  [request]
  (let [{:keys [may-graph? may-read?]} (read-authority request)]
    {:history (fn [x] (temporal/history-view x (if may-graph? (constantly true) may-read?) may-graph?))
     :as-of   (fn [moment]
                (let [present (temporal/present)
                      {:keys [db commit tx]} (temporal/as-of present moment)
                      ;; (named by what was read, its last transaction: a commit's span
                      ;; grows while what is derived after it lands, and a cut made of it
                      ;; before is kept by that name — wiki.share/readable-db)
                      then (assoc (or (present-snapshot) {}) :db db :built (str "as of " commit " to " tx))]
                  (graph-of request then)))}))

(defn- session-ops
  "What a request may do: the operations of its token, else the anonymous ones."
  [request]
  (let [t (some-> (presented-token request) cap/decode)]
    (cond (not (:enabled @auth)) cap/ops
          ;; a token that has expired may do nothing (a Bearer: as a cookie it is no token)
          (and t (cap/authentic? t)) (if (unexpired? t)
                                       (cap/allowed-ops (:caveats t) {:endpoint (request-endpoint request)})
                                       [])
          ;; a Bearer that is none of this server's, or revoked, is refused everything
          t []
          (presented-token request) []
          :else (filterv (anonymous-ops request) cap/ops))))

(defn- session-info
  "What a session is told of itself: what it may do (\"ops\"), the same in words for an app
  that says so (\"operations\": [{\"name\" \"says\" \"held\"} …], those a person meets) and,
  for a paired device, what it is called here (\"device\")."
  [request]
  (let [t (some-> (presented-token request) cap/decode)
        ops (session-ops request)
        device (some-> (request-endpoint request) devices/device-name)]
    (cond-> {"auth" (:enabled @auth)
             "signed_in" (boolean (and t (cap/authentic? t) (unexpired? t)))
             "ops" ops
             "operations" (vec (for [[op says] cap/in-an-app]
                                 {"name" op "says" says "held" (boolean (some #{op} ops))}))}
      device (assoc "device" device))))

(defn- session-cookie [request token max-age]
  (str "wiki_cap=" token "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" max-age
       (when (= "https" (get-in request [:headers "x-forwarded-proto"])) "; Secure")))

;; ------------------------------------------------------------------ responses

(defn- respond-json [status obj]
  {:status status
   :headers {"Content-Type" "application/json; charset=utf-8"}
   :body (json/write-str obj)})

(defn- decode [^String s]
  (URLDecoder/decode (str/replace s "+" "%2B") StandardCharsets/UTF_8))

(def ^:private content-types
  {"html" "text/html" "htm" "text/html" "js" "text/javascript" "mjs" "text/javascript"
   "css" "text/css" "json" "application/json" "md" "text/markdown" "markdown" "text/markdown"
   "txt" "text/plain" "text" "text/plain" "wikitext" "text/plain" "org" "text/plain"
   "rst" "text/plain" "svg" "image/svg+xml" "png" "image/png" "jpg" "image/jpeg"
   "jpeg" "image/jpeg" "gif" "image/gif" "webp" "image/webp" "ico" "image/vnd.microsoft.icon"
   "pdf" "application/pdf" "woff2" "font/woff2" "woff" "font/woff" "ttf" "font/ttf"
   "otf" "font/otf" "xml" "application/xml" "csv" "text/csv" "map" "application/json"})

(defn- content-type [^String name]
  (let [i   (.lastIndexOf name ".")
        ext (if (neg? i) "" (str/lower-case (subs name (inc i))))
        t   (get content-types ext "application/octet-stream")]
    (if (or (str/starts-with? t "text/") (#{"application/json" "image/svg+xml" "application/xml"} t))
      (str t "; charset=utf-8")
      t)))

(defn- revalidatable?
  "The large generated blobs the viewer loads just-in-time: cached but always
  revalidated, so a rebuild is picked up without a reload while an unchanged file
  costs only a 304. Everything else is not stored."
  [rel]
  (or (#{"search-index.json" "graph/db.json" "embeddings/manifest.json"} rel)
      (and (str/starts-with? rel "embeddings/") (str/ends-with? rel ".npy"))))

(def ^:private http-date
  (.withZone (DateTimeFormatter/ofPattern "EEE, dd MMM yyyy HH:mm:ss 'GMT'" java.util.Locale/US) ZoneOffset/UTC))

(defn- serve-file
  "A file from disk, honouring If-Modified-Since for the revalidatable blobs."
  [^File f rel req]
  (let [modified (.truncatedTo (Instant/ofEpochMilli (.lastModified f)) ChronoUnit/SECONDS)
        since    (when (revalidatable? rel)
                   (try (some-> (get-in req [:headers "if-modified-since"])
                                (ZonedDateTime/parse http-date)
                                .toInstant)
                        (catch Exception _ nil)))
        headers  {"Content-Type" (content-type (.getName f))
                  "Last-Modified" (.format http-date modified)}]
    (if (and since (not (.isAfter modified since)))
      {:status 304 :headers headers}
      {:status 200 :headers headers :body f})))

(defn- ui-dev-dir
  "Where a watching compiler writes the viewer's script while it is being worked
  on ($WIKI_UI_DEV: `(user/cljs!)` at the REPL sets it), or nil: then the built
  script (viewer/ui.js) is what is served."
  ^java.io.File []
  (when-let [dir (not-empty (env/get "WIKI_UI_DEV" ""))]
    (let [f (io/file dir)] (when (.isFile (io/file f "ui.js")) f))))

(defn- ui-dev-file
  "The viewer's script from the watching compiler's output: ui.js itself, and
  the files it loads (ui-dev/…) — nothing outside that directory."
  [rel req]
  (when-let [dir (ui-dev-dir)]
    (when-let [sub (cond (= rel "ui.js") "ui.js"
                         (str/starts-with? rel "ui-dev/") (subs rel (count "ui-dev/")))]
      (let [f (.getCanonicalFile (io/file dir sub))]
        (when (and (.isFile f)
                   (str/starts-with? (.getPath f) (str (.getPath (.getCanonicalFile dir)) java.io.File/separator)))
          (assoc-in (serve-file f rel req) [:headers "Cache-Control"] "no-store"))))))

(defn- themed-file
  "A file of a theme's (a directory a plugin registered: wiki.plugin/assets!) by
  the path the viewer serves it at, or nil: the first of the directories that
  has it, and only a file inside the directory."
  ^File [rel]
  (when (and (seq rel) (not (some #{".." ""} (str/split rel #"/" -1))))
    (some (fn [^File dir]
            (let [f (io/file dir rel)]
              (when (and (.isFile f)
                         (.startsWith (.toPath (.getCanonicalFile f)) (.toPath (.getCanonicalFile dir))))
                f)))
          (plugin/asset-dirs))))

(def ^:private generated-stylesheet
  "The viewer's stylesheet made from the UI documents (co.fwoar.moldable.store/stylesheet)."
  "measures.css")

(defn- viewer-file
  "A viewer asset by relative path -> response, or nil: the stylesheet made from
  the UI documents; a theme's, where a knowledge base's plugin gives one; else the
  viewer's own."
  [rel req]
  (if (= rel generated-stylesheet)
    ;; made from the UI documents (each :measure's width), not a file
    {:status 200
     :headers {"Content-Type" (content-type rel) "Cache-Control" "no-cache"}
     :body (ui-store/stylesheet)}
  (if-let [dev (ui-dev-file rel req)]
    dev
  (if-let [themed (themed-file rel)]
    (serve-file themed rel req)
  (if-let [dir @viewer-dir]
    (let [f (io/file dir rel)]
      (when (.isFile f) (serve-file f rel req)))
    (when-let [url (and (re-find #"\.[A-Za-z0-9]+$" rel) (io/resource (str "viewer/" rel)))]
      {:status 200
       :headers {"Content-Type" (content-type rel)}
       :body (.openStream url)}))))))

(defn- viewer-text [rel]
  (if-let [themed (themed-file rel)]
    (slurp themed)
  (if-let [dir @viewer-dir]
    (slurp (io/file dir rel))
    (slurp (io/resource (str "viewer/" rel))))))

;; ---------------------------------------------------------------------- shell

(defn- escape-html [s]
  (-> (or s "")
      (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;") (str/replace "'" "&#x27;")))

(defn- og-block [title desc url og-type]
  (let [e escape-html]
    (str "<!-- og:start -->\n"
         (str/join "\n"
                   [(str "<title>" (e title) " — llm·wiki</title>")
                    "<meta property=\"og:site_name\" content=\"llm·wiki\">"
                    (str "<meta property=\"og:type\" content=\"" (e og-type) "\">")
                    (str "<meta property=\"og:title\" content=\"" (e title) "\">")
                    (str "<meta property=\"og:description\" content=\"" (e desc) "\">")
                    (str "<meta property=\"og:url\" content=\"" (e url) "\">")
                    "<meta name=\"twitter:card\" content=\"summary\">"
                    (str "<meta name=\"twitter:title\" content=\"" (e title) "\">")
                    (str "<meta name=\"twitter:description\" content=\"" (e desc) "\">")
                    (str "<meta name=\"description\" content=\"" (e desc) "\">")])
         "\n<!-- og:end -->")))

(defn- fill-shell
  "The shell with a page's view drawn into it: each region's HTML in the element
  of the shell that has its name as id (a region that drew something is no
  longer hidden), and the article saying which page was drawn (data-drawn), so
  the viewer adopts the drawing instead of asking for it."
  [shell ref regions]
  (reduce (fn [shell [id html]]
            (str/replace-first
             shell
             (re-pattern (str "(?s)(<(\\w+)\\s[^>]*?\\bid=\"" (java.util.regex.Pattern/quote id) "\"[^>]*>)(</\\2>)"))
             (fn [[_ open _ close]]
               (str (cond-> open
                      (seq html)       (str/replace #"\s+hidden(?=[\s>])" "")
                      (= id "article") (str/replace #">$" (java.util.regex.Matcher/quoteReplacement
                                                           (str " data-drawn=\"" (escape-html ref) "\">"))))
                    html close))))
          shell
          ;; the frame first (ui/shell.edn's "shell": it holds the other places)
          (sort-by (fn [[id _]] [(if (= id "shell") 0 1) id]) regions)))

(def ^:private shell-parts-of
  "The shell's own parts (the sidebar catalog, search model options, colophon) as
  drawn from a snapshot: the last one asked for is kept when snapshot and model
  registry match, since they depend on nothing else — and a share's sitemap
  draws every page of the share over one snapshot. What of the frame is the
  session's own is what it may do (co.fwoar.moldable.ui/*operations*, as the
  request bound it): the command table says it (\"ops\") and the drawing is
  made for it — a gadget of the frame whose command needs an operation the
  session lacks comes disabled, and what is there for a command's sake alone
  comes shown or hidden (ticket:1951dea3). So the parts are kept for each set of
  operations asked for, as the table is written for each."
  (let [kept (atom nil)]
    (fn [snapshot models]
      (let [ms  (when models (models))
            ops (some->> mui/*operations* (map str) sort vec)
            [for-snapshot for-models drawn] @kept
            drawn (if (and (identical? for-snapshot snapshot) (= for-models ms)) drawn {})
            parts (or (get drawn ops)
                      (let [ui (binding [ui-store/*models* (when models (constantly ms))
                                         mui/*operations* ops]
                                 (ui-store/page snapshot "shell" {} nil))]
                        ;; with its regions, the command table every page has (the route table's commands)
                        (assoc (get ui "regions") "shell-ui"
                               (mstore/script-data {"table" (get ui "table")
                                                    ;; and what a UI a script shows in the article has
                                                    "article" (mstore/article-table snapshot)
                                                    ;; and the frame itself: what the browser draws
                                                    ;; in it inherits the tables of its panes
                                                    "frame" (mstore/source "shell")}))))]
        (reset! kept [snapshot ms (assoc drawn ops parts)])
        parts))))

(defn- frame-for-page
  "The frame's drawing (`shell`) as it stands while a page's document is shown:
  what is in it for a command's sake alone (a toolbar's item) shown or hidden as
  the command stands in the table in force — the shown document's (`ui`: its
  \"table\", with the session's operations, and its commands' answers for the
  state, \"tested\") over the frame's — which is what the browser's command loop
  decides once the page is running, so it finds nothing to change. A command the
  document's table does not hold stays as the frame drew it; where nobody says
  what the session may do, everything does."
  [shell ui]
  (let [table (get ui "table")]
    (if-not (and (string? shell) (some? (get table "ops")))
      shell
      ;; (hidden as the command loop hides one: where the session may not run its
      ;; command at all, or a toggle that does not apply — every other is drawn
      ;; disabled, saying why: facts#80164612)
      (let [env  {:table table :tested (get ui "tested")}
            off  (set (filter #(contains? (get table "commands") %) (interact/disabled env)))
            hide (interact/hidden env off (command-views/toggles table))]
        (-> (mui/shown-html shell (fn [command]
                                    (when (contains? (get table "commands") command)
                                      (contains? hide command))))
            ;; (the rest marked as the loop marks them, saying why)
            (mui/disabled-html (sort (remove hide off))
                               (fn [written]
                                 (let [command (mui/named-command written)]
                                   (when (and (contains? off command) (not (contains? hide command)))
                                     (or (interact/hint env command) true))))))))))

(def ^:private no-graph
  "A snapshot of nothing: what the frame is drawn over before any graph is built."
  (delay {:db ((requiring-resolve 'co.fwoar.moldable.db/empty-db)) :built "none" :stats {} :schema {}}))

(defn- page-view
  "What the shell arrives with for a page, drawn by the UI document that shows
  its kind -> (fn [ref]) -> {region html}: the page's regions, what its commands
  run on (\"page-ui\": the viewer then asks for nothing), and the shell's own
  parts (the sidebar catalog). Everything is read through what is given — the
  snapshot, `text` (fn [ref]), `listing` (fn [ref]), and `models` (fn []) — which
  carry the reader's authority; nothing else is consulted."
  ([snapshot text listing] (page-view snapshot text listing nil))
  ([snapshot text listing models]
   (fn [ref]
     (binding [ui-store/*text* text ui-store/*listing* listing ui-store/*models* models]
       (let [frame (shell-parts-of snapshot models)]
       (merge
        frame
        (try
          ;; which UI document shows this kind of page
          ;; (views/shown-by: the rule the viewer and the native apps follow too; a wiki
          ;; page is drawn only where it is there)
          (when-let [ui (some-> (if (summaries/wiki-ref? ref)
                                  "page"
                                  (let [doc (views/shown-by ref)] (when-not (= "page" doc) doc)))
                                (as-> doc (ui-store/page snapshot doc {"page" ref} nil)))]
            (cond-> (assoc (get ui "regions") "page-ui"
                           (mstore/script-data (select-keys ui ["table" "state" "tested"])))
              ;; the frame's bar, as the page's commands stand
              (contains? frame "shell") (assoc "shell" (frame-for-page (get frame "shell") ui))))
          (catch Exception _ nil))))))))

(def ^:private ^:dynamic *covered*
  "Inside a share, the pages it covers: a page's file is then served without a trace of a
  link to any other (wiki.share/file-of)."
  nil)

(defn render-shell
  "The SPA shell (the viewer's index.html) with per-page Open Graph tags and, for a
  wiki page, its rendered article, so crawlers, curl and no-JS readers see real
  content (the viewer re-renders it on load). A wiki page's summary, once
  generated, is the description; it is seeded in the background, so a first hit is
  never blocked on the model — it gets the generic description, and the next one
  the summary. With `seed?` false (a share) no summary is started. The article's ```datalog blocks are rendered against `snapshot`
  (nil: the reader may not see the graph). `page-view`, where the page's view was
  asked for (?view=page), is (fn [ref]) -> the regions ui/page.edn draws for it:
  they are then what the shell arrives with, whole."
  ([rel host content?] (render-shell rel host content? nil))
  ([rel host content? snapshot] (render-shell rel host content? snapshot true))
  ([rel host content? snapshot seed?] (render-shell rel host content? snapshot seed? nil))
  ;; seed?: may this request start a summary (a model call)? Never from a share.
  ([rel host content? snapshot seed? page-view]
  (let [;; what the address is for is the route table's to say (ui/shell.edn's :router,
        ;; read as it is saved — the same table the browser routes by): a page — the
        ;; one the route's pattern caught or its row fixes — or something a command
        ;; of the browser's shows, of which the server draws the frame alone. Where
        ;; there is no table, an address is a page's, as it always was.
        route (try (ui-store/route (str "/" rel)) (catch Exception _ nil))
        page? (or (nil? route) (contains? #{"show-home" "show-page"} (:command route)))
        ref   (cond
                (= "show-page" (:command route)) (or (not-empty (get-in route [:params "page"])) "index")
                (= "show-home" (:command route)) "index"
                (= rel "") "index"
                :else rel)
        site  (get @config "site_desc")
        wiki? (and content? page? (summaries/wiki-ref? ref))
        _     (when (and wiki? seed?) (summaries/ensure-async! ref))
        row   (when wiki? (summaries/get-summary ref))
        ;; (in a share, less any trace of a link to what it does not cover)
        row   (if (and *covered* (string? (get row "summary")))
                (update row "summary" (partial share/words-of *covered*))
                row)
        [title desc og-type]
        (cond
          (= ref "index") ["llm·wiki" site "website"]
          (seq (get row "summary")) [(or (not-empty (get row "title")) ref) (get row "summary") "article"]
          ;; a journal, or a month of one: "Log", "Facts 2026-12"
          (#{"log" "facts"} (views/shown-by ref)) [(get (views/describe-ref ref) "title") site "article"]
          :else ; not a wiki page, or one not yet summarized
          (let [pretty (text/strip (-> (last (str/split ref #":" -1)) (str/replace "-" " ") (str/replace "_" " ")))]
            [(if (= pretty "") ref pretty) site "article"]))
        url   (if (seq host) (str "http://" host "/" rel) (str "/" rel))
        shell (str/replace (viewer-text "index.html") #"(?s)<!-- og:start -->.*?<!-- og:end -->"
                           (java.util.regex.Matcher/quoteReplacement (og-block title desc url og-type)))
        ;; a page's view: of a wiki page, or of whatever else has one (a source)
        ;; (for what is not a page, the frame's own parts: no page is looked for by that name)
        regions (when (and content? page-view) (try (page-view (if page? ref "")) (catch Exception _ nil)))
        ;; (not in a share: this reads the file itself, with its links to what is not covered)
        article (when (and wiki? (not *covered*) (not (seq (get regions "article"))))
                  (try (render/html-for-ref ref snapshot) (catch Exception _ nil)))]
    (cond
      ;; drawn, and its text was at hand (a file that is not text has no view)
      (and (seq (get regions "article")) (not (str/includes? (get regions "article") "ui-waiting")))
      (fill-shell shell ref regions)
      ;; no view of this page, but the shell's own parts (the catalog) come drawn
      (seq (dissoc regions "article" "page-ui"))
      ;; (everything of the shell's own: whatever is not a page's)
      (fill-shell shell ref (dissoc regions "article" "page-ui" "toc" "ann-index" "margin-notes" "backlinks"
                                    "graph-panel" "page-behaviours"))
      (seq article) (str/replace-first shell #"(?s)(<article id=\"article\"[^>]*>)(</article>)"
                                       (fn [[_ open close]] (str open article close)))
      :else shell))))

;; ----------------------------------------------------------------------- APIs

(def ^:private list-dir ui-store/list-dir)

(defn- available-models
  "The models that can be asked, for a drawing that offers them, in the registry's
  order: [[id label role default?] ...] — default? for the one the registry names."
  []
  (wiki-ui/available-models (models/payload)))

(defn- page-listing
  "What a drawing may list of a folder, under a reader's authority: (fn [ref])."
  [may-read?]
  (fn [ref] (when (may-read? ref) (ui-store/folder-listing ref))))

(def ^:private graph-rebuild (atom nil))
(def ^:private graph-pending (atom nil)) ; the latest background rebuild (a future)
;; is the share edge mirror told of every share by the server itself: when it starts and
;; after each rebuild (start!'s :edge-notify?; a REPL, which starts the server again at
;; every change of the code, says false). defonce: reloading the code does not set it back
(defonce ^:private edge-notify (atom true))
(def ^:private graph-asked (atom nil))   ; when the latest rebuild was asked for (ms)

(defn reindex!
  "Read the graph again and then rebuild the search index (its document records come
  from the graph) in the background, coalescing bursts into one pending rebuild.
  Nothing waits for it (`rebuilding?`): what is drawn meanwhile is drawn over the
  graph as it was, and a browser told so draws again when the rebuild has ended.

  The server never brings the graph's store on: what it writes is not committed, and is
  laid over the store's value (wiki.graph.present/rebuild!, wiki.graph.overlay), so no
  page read waits on a run that holds the store — a read is answered from the snapshot it
  has until the new one is written. Commits are applied by the commands and the git hooks
  (wiki.graph.present/ensure!)."
  []
  (let [mine (Object.)]
    (reset! graph-asked (System/currentTimeMillis))
    (reset! graph-rebuild mine)
    (reset! graph-pending
     (future
      (locking graph-rebuild
        (when (identical? mine @graph-rebuild) ; a later edit will rebuild instead
          (try (let [build (fn [] (:db (present/rebuild!)))
                     db    (build)
                     ;; index.md is written from the graph; if that changed it, once more
                     db    (if (catalog/sync! db) (build) db)]
                 (index/build! db)
                 ;; the share edge mirror pulls any share whose files changed
                 (when @edge-notify (edge/notify-all-async!)))
               (catch Exception exc
                 (binding [*out* *err*] (println "rebuild failed:" (ex-message exc)))))))))))

(defn- reindex-unawaited!
  "Rebuild as `reindex!` does, but with no browser told of it (`rebuilding?`): for a write whose
  own drawing does not read what the rebuild changes (a UI document saved: the
  designer shows it from its file at once; the graph's account of the UIs — the
  list of them — follows in the seconds the build takes). A drawing made
  meanwhile is made over the graph as it was, as it would have been."
  []
  (let [waited-for @graph-pending]
    (reindex!)
    (reset! graph-pending waited-for)))

(def ^:private journals
  "The directories of what the command line writes while a server runs (`wiki ticket`,
  `wiki review`, `wiki ingest-queue`, `wiki list`, `wiki ask` and the runs it records: each a file
  moved into place, so the directory's
  own time says when)."
  [tickets/dir review/dir (str ingest/state-dir "/queue") ask-runs/dir task-runs/dir cleanups/dir peers/dir])

(defn- notice-journals!
  "Rebuild when a ticket or a review item was written after the graph was last built
  (or a rebuild last asked for): the command line writes those files and nothing else,
  and a view that reads the graph must not lag what `ticket list` reads."
  []
  (let [built  (or @graph-asked (.lastModified (derived/snapshot-file)))
        newest (reduce max 0 (map #(.lastModified (nss/file %)) journals))]
    (when (and (pos? built) (> newest built))
      (reindex!))))

(defn- rebuilding?
  "Is the graph being rebuilt — after a write of the server's own, or one the command
  line made, which is noticed here (notice-journals!)? Nothing waits for a rebuild
  ([[facts#0f61f09a]]: it takes many seconds on a large knowledge base): a drawing is made
  over the graph as it is and says that one is under way (\"rebuilding\"), POST
  /api/rebuild-events says when it has ended (GET /api/rebuild, whether it has), and the
  browser then draws again what it shows."
  []
  (notice-journals!)
  (boolean (some-> @graph-pending realized? not)))

(def ^:private derived-bodies
  "The derived files made for a cut of the graph: {[rel built] body}, the last few."
  (atom {}))

(defn- serve-derived
  "A file answered by a Datalog query over the graph (wiki.graph.derived: the catalog,
  the backlinks), made from `snapshot` — the graph as the request may read it — with the
  snapshot file's time as its Last-Modified: the graph as it is, a rebuild under way or
  not. Nothing in it names what the request may not read (`may-read?`: a ref of a kind
  that asks its own operation, wiki.restricted)."
  [rel req snapshot]
  (when (derived/files rel)
    (rebuilding?) ; (a command line's write is noticed)
    (if snapshot
      (let [file     (derived/snapshot-file)
            modified (.truncatedTo (Instant/ofEpochMilli (.lastModified file)) ChronoUnit/SECONDS)
            since    (try (some-> (get-in req [:headers "if-modified-since"])
                                  (ZonedDateTime/parse http-date)
                                  .toInstant)
                          (catch Exception _ nil))
            headers  {"Content-Type" "application/json; charset=utf-8"
                      "Last-Modified" (.format http-date modified)}
            open?    (fn [ref] (if-let [op (restricted/operation ref)] (permitted? req op nil) true))
            k        [rel (:built snapshot) (:who snapshot) (.lastModified file)
                      (vec (for [op restricted/operations] (permitted? req op nil)))]]
        (if (and since (not (.isAfter modified since)))
          {:status 304 :headers headers}
          {:status 200 :headers headers
           :body (or (get @derived-bodies k)
                     (let [data ((derived/files rel) (:db snapshot))
                           data (if (= rel "backlinks.json")
                                  (into (sorted-map) (for [[target sources] data
                                                           :when (open? target)
                                                           :let [sources (filterv open? sources)]
                                                           :when (seq sources)]
                                                       [target sources]))
                                  data)
                           body (json/write-str data :escape-unicode false :escape-slash false)]
                       (swap! derived-bodies #(assoc (if (> (count %) 8) {} %) k body))
                       body))}))
      {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"}
       :body (str rel ": no graph snapshot yet — run: wiki build-index")})))

(defn- wiki-api
  "A federated MediaWiki page: cached, or fetched on first request."
  [request ns rest]
  (let [slug (str/replace (text/strip rest) " " "_")] ; a subpage "/" is preserved (lm)
    (try
      (let [rel  (or (nss/rel-path ns slug) (throw (ex-info "bad slug" {})))
            f    (nss/file rel)
            side (nss/file (str (subs rel 0 (- (count rel) (count (:suffix ns)))) ".json"))]
        (respond-json 200
                      (if (.exists f)
                        (assoc (if (.exists side)
                                 (json/read-str (slurp side))
                                 {"slug" slug "title" (str/replace slug "_" " ")})
                               "wikitext" (text/read-text f))
                        (let [_    (authorize! request "fetch") ; reaching out to the origin
                              info (fetch/cache-page! slug ns)]
                          (reindex!) ; newly cached pages become searchable when the rebuild ends
                          info))))
      (catch Exception exc ; surface fetch errors to the client
        (respond-json (or (:status (ex-data exc)) 502) {"error" (ex-message exc)})))))

(defn- embed-query [req]
  (let [q (str (get req "q" ""))]
    (if (= "" (text/strip q))
      (throw (ex-info "empty query" {}))
      (let [v (e/embed-query q)]
        {"embedding" (mapv double v) "dim" (alength v)}))))

(defn- ask-options
  "wiki.ask options from an /api/ask request body."
  [req]
  (cond-> (if (seq (get req "model")) (models/ask-options (str (get req "model"))) {})
    ;; an explicit request override wins over the model's tuning
    (number? (get req "top"))       (assoc :top (max 1 (min (long (get req "top")) 20)))
    (contains? req "use_tools")     (assoc :use-tools (boolean (get req "use_tools")))
    ;; refine/handoff: ground and improve a prior draft
    (seq (get req "draft"))         (assoc :draft (str (get req "draft"))
                                           :prior-model (str (or (get req "prior_model") "")))
    (seq (get req "draft_ref"))     (assoc :draft-ref (str (get req "draft_ref")))
    (seq (get req "instruction"))   (assoc :instruction (str (get req "instruction")))))

(defn- ask-sse
  "Stream the Query operation as Server-Sent Events (read-only)."
  [request req]
  (let [q (text/strip (str (get req "q" "")))]
    (if (= q "")
      (respond-json 400 {"error" "empty question"})
      (let [opts (try (ask-options req) (catch clojure.lang.ExceptionInfo exc exc))]
        (if (instance? Throwable opts)
          (respond-json 400 {"error" (ex-message opts)})
          (if (request-endpoint request)
            {:status 200
             :headers {"Content-Type" "text/event-stream; charset=utf-8"
                       "Cache-Control" "no-store"
                       "X-Accel-Buffering" "no"}
             :co.fwoar.moldable/stream
             (fn [^java.io.OutputStream out]
               (let [frame! (fn [ev]
                              (try
                                (.write out (.getBytes (str "data: " (json/write-str ev) "\n\n") "UTF-8"))
                                (.flush out)
                                (catch java.io.IOException _
                                  (throw (ex-info "client went away" {::gone true})))))]
                 (try
                   (ask/ask q (merge opts {:via "ask box"} (select-keys (read-authority request)
                                                                        [:may-read? :may-graph? :may-embed? :whole-graph]))
                            frame!)
                   (catch Exception exc
                     (when-not (::gone (ex-data exc))
                       (try (frame! {"type" "error" "message" (or (ex-message exc) (str exc))})
                            (catch Exception _ nil)))))))}
            (http/as-channel
             request
             {:on-open
              (fn [ch]
                (http/send! ch {:status 200
                                :headers {"Content-Type" "text/event-stream; charset=utf-8"
                                          "Cache-Control" "no-store"
                                          "X-Accel-Buffering" "no"}} ; don't let a proxy buffer the stream
                            false)
                (future
                  (let [frame! (fn [ev]
                                 (when-not (http/send! ch (str "data: " (json/write-str ev) "\n\n") false)
                                   (throw (ex-info "client went away" {::gone true}))))]
                    (try
                      (ask/ask q (merge opts {:via "ask box"} (select-keys (read-authority request)
                                                                           [:may-read? :may-graph? :may-embed? :whole-graph]))
                               frame!)
                      (catch Exception exc ; surface engine failures into the stream
                        (when-not (::gone (ex-data exc))
                          (try (frame! {"type" "error" "message" (or (ex-message exc) (str exc))})
                               (catch Exception _ nil))))
                      (finally (http/close ch))))))})))))))

;; ------------------------------------------------------------- a task run

(defn- sse
  "A response that streams Server-Sent Events: `produce` (fn [frame!]) is given the
  function that sends one event (a map) as a `data:` frame, and the stream ends when it
  returns. Over Iroh the body is written as a stream (:co.fwoar.moldable/stream), over
  HTTP through http-kit's channel — as ask-sse does."
  [request produce]
  (let [headers {"Content-Type" "text/event-stream; charset=utf-8" "Cache-Control" "no-store" "X-Accel-Buffering" "no"}
        failed  (fn [frame! ^Exception exc]
                  (when-not (::gone (ex-data exc))
                    (try (frame! {"type" "error" "message" (or (ex-message exc) (str exc))}) (catch Exception _ nil))))]
    (if (request-endpoint request)
      {:status 200 :headers headers
       :co.fwoar.moldable/stream
       (fn [^java.io.OutputStream out]
         (let [frame! (fn [ev]
                        (try (.write out (.getBytes (str "data: " (json/write-str ev) "\n\n") "UTF-8"))
                             (.flush out)
                             (catch java.io.IOException _ (throw (ex-info "client went away" {::gone true})))))]
           (try (produce frame!) (catch Exception exc (failed frame! exc)))))}
      (http/as-channel
       request
       {:on-open
        (fn [ch]
          (http/send! ch {:status 200 :headers headers} false)
          (future
            (let [frame! (fn [ev]
                           (when-not (http/send! ch (str "data: " (json/write-str ev) "\n\n") false)
                             (throw (ex-info "client went away" {::gone true}))))]
              (try (produce frame!)
                   (catch Exception exc (failed frame! exc))
                   (finally (http/close ch))))))}))))

(defn- follow-owner
  "Who a request is to the follow routes (co.fwoar.moldable.follow/owner): its token, or
  for a request with none, the anonymous authority and the endpoint it came from."
  [request]
  (follow/owner (or (presented-token request) [:anonymous (request-endpoint request) (sort (anonymous-ops request))])))

(defn- follow-route
  "POST /api/follow, /api/follow/subscribe, /api/follow/unsubscribe (co.fwoar.moldable.follow):
  the client's one stream of the sources its views follow (co.fwoar.moldable.progress: a UI
  showing work that goes on in the background) as Server-Sent Events, and the sources it
  carries changed against it — what each holds now, then again each time that changes,
  over the graph the opening request may read, asked again every second, with a
  keep-alive. A subscription is taken only from the token that opened the stream, so
  nothing in one widens what the stream reads. What is the wiki's own is what it notices
  before each reading: nothing is rebuilt for it but what any request begins — asking
  whether a rebuild is under way notices what the command line wrote to the journals
  (`wiki ingest-queue start`, `done`: notice-journals!) and begins one, and the rebuild
  brings the new rows."
  [request path req]
  (let [owner (follow-owner request)]
    (if (= path "/api/follow")
      (let [id (follow/open! owner req)]
        (sse request (fn [frame!] (follow/stream! #(reader-snapshot request) id frame! {:notice rebuilding?}))))
      (let [{:keys [status body]} (follow/route (subs path (count "/api/follow")) nil owner req nil)]
        (respond-json status body)))))

(defn- rebuild-sse
  "POST /api/rebuild-events: one Server-Sent Event when no rebuild of the graph is under
  way — at once if none is — {\"type\" \"end\" \"rebuilt\" (whether one was)}: what a page
  that was drawn while one was under way follows to draw again (ticket:691155aa), instead
  of asking GET /api/rebuild again and again."
  [request]
  (sse request
       (fn [frame!]
         (let [was (rebuilding?)]
           (loop [n 0]
             ;; (a rebuild begun as one ended is waited for too; a hung one is let go)
             (when (and (rebuilding?) (< n 30))
               (some-> @graph-pending (deref 60000 nil))
               (recur (inc n))))
           (frame! {"type" "end" "rebuilt" was})))))

(defn- frame-retry!
  "POST /api/frame-retry {world, from?, model}: the apply view's Retry — `world` restarted
  in place from what its verification `from` (the newest not yet acted on, unless given)
  found, then verified again (wiki.frame-retry/retry-and-verify!), begun in the background
  as a task run (wiki.task-runs) -> {id} at once. The model is the request's: with none
  named nothing is asked (400). What it would be told is made first, so a world that
  cannot be retried (applied, retried its limit, nothing found on a slot) is refused at
  once (400). The world's capability is narrowed from the request's token."
  [request req]
  (let [world (text/strip (str (get req "world" "")))
        from  (not-empty (text/strip (str (get req "from" ""))))
        model (text/strip (str (get req "model" "")))
        db    (acted-on)]
    (cond
      (not (str/starts-with? world "frame:")) (respond-json 400 {"error" "this retries a world: {\"world\": \"frame:task-<id>/<stem>\"}"})
      (= "" model) (respond-json 400 {"error" "choose the model to ask: none is chosen for you"})
      (nil? db) (respond-json 503 {"error" "the graph is not built yet"})
      :else
      (let [p    (try ((requiring-resolve 'wiki.frame-retry/plan) db world from) (catch clojure.lang.ExceptionInfo e e))
            conn (when-not (instance? Throwable p) (try (frame/connection model) (catch clojure.lang.ExceptionInfo e e)))]
        (cond
          (instance? Throwable p) (respond-json 400 {"error" (ex-message p)})
          (instance? Throwable conn) (respond-json 400 {"error" (ex-message conn)})
          :else
          (let [token (presented-token request)
                ;; what the request says of itself in every check its token's narrowed
                ;; worlds make (a paired device's token names its endpoint; ticket:51aba31c)
                base  {:endpoint (request-endpoint request)}
                out   (task-runs/start!
                       {:task (str "Retry " world " from " (:from p)) :source world :model model :world-model model :via "viewer"
                        :work (fn [emit]
                                (emit {"type" "begun" "text" (str world " asked again (" model "), reopening " (str/join ", " (:reopen p)))})
                                (let [{:keys [rounds settled?]}
                                      ((requiring-resolve 'wiki.frame-retry/retry-and-verify!)
                                       {:world world :from (:from p) :conn conn :model model :db db :token token
                                        :base base :on-event emit})]
                                  (doseq [{:keys [verification verdict] r :retry} rounds]
                                    (emit {"type" "verified" "text" (str "retry " (:n r) ": verified again by " verification ": " (or verdict "no verdict"))}))
                                  {:choice (if settled? "settled" "not settled") :ref world}))
                        :on-end (fn [_] (reindex!))})]
            (if-let [other (:running out)]
              (respond-json 409 {"error" (str "this world is being retried already: task-run:" other) "id" other})
              (do (reindex!) (respond-json 200 out)))))))))

(defn- frame-resume!
  "POST /api/frame-resume {world | run, model, world_model?}: a world, or a task run, that
  stopped taken up where it stopped (wiki.frame-resume; ticket:0c0ebf86): the run that names
  the world resumed under its own id (wiki.task-runs/resume!) — only the open slots asked,
  then the judge, the verification and the plan check, up to the approval — or, where no run
  names it, the world alone, as a task run of its own. -> {id} at once. The model is the
  request's: with none named nothing is asked (400). A world or run that cannot be resumed
  (not stopped, retired, nothing open) is refused at once (400), as is one going (409).
  The worlds' capabilities are narrowed from the request's token."
  [request req]
  (let [world (not-empty (text/strip (str (get req "world" ""))))
        rid   (not-empty (str/replace (text/strip (str (get req "run" ""))) #"^task-run:" ""))
        model (text/strip (str (get req "model" "")))
        wm    (or (not-empty (text/strip (str (get req "world_model" "")))) model)
        db    (acted-on)]
    (cond
      (and (nil? rid) (not (some-> world (str/starts-with? "frame:"))))
      (respond-json 400 {"error" "this resumes a world or a task run: {\"world\": \"frame:task-<id>/<stem>\"} or {\"run\": \"task-run:<id>\"}"})
      (= "" model) (respond-json 400 {"error" "choose the model to ask: none is chosen for you"})
      (nil? db) (respond-json 503 {"error" "the graph is not built yet"})
      :else
      (let [_     (when (not= wm model) (authorize! request "ask" {:model wm}))
            run   (if rid
                    (task-runs/read-run rid)
                    (last (filter (fn [r] (or (= world (get r "world")) (some #(= world (get % "instance")) (get r "events"))))
                                  (task-runs/runs))))
            stop  (some-> run task-runs/stopped-of)
            p     (when (and world (not stop))
                    (try ((requiring-resolve 'wiki.frame-resume/plan) db world) (catch clojure.lang.ExceptionInfo e e)))
            conns (try [(frame/connection model) (if (= wm model) nil (frame/connection wm))]
                       (catch clojure.lang.ExceptionInfo e e))]
        (cond
          (and rid (nil? run)) (respond-json 404 {"error" (str "no task run " rid)})
          (and rid (nil? stop)) (respond-json 400 {"error" (str "task-run:" rid " is " (get run "status") ", not stopped: there is nothing to resume")})
          (instance? Throwable p) (respond-json 400 {"error" (ex-message p)})
          (instance? Throwable conns) (respond-json 400 {"error" (ex-message conns)})
          :else
          (let [[conn wconn] conns
                token (presented-token request)
                base  {:endpoint (request-endpoint request)}
                opts  {:conn conn :model model :world-conn (or wconn conn) :world-model wm :token token :base base
                       :db acted-on}
                out   (if stop
                        ((requiring-resolve 'wiki.frame-resume/resume-run!) (get run "id") (assoc opts :on-end (fn [_] (reindex!))))
                        (task-runs/start!
                         {:task (str "Resume " world) :source world :model model :world-model wm :via "viewer"
                          :work (fn [emit]
                                  (emit {"type" "begun" "text" (str world " resumed (" wm "), asking " (str/join ", " (:open p)))})
                                  (let [mark (stage/mark)
                                        r  ((requiring-resolve 'wiki.frame-resume/resume-world!)
                                            {:world world :conn (or wconn conn) :model wm :db ((:db opts)) :token token :base base :on-event emit})
                                        r  (if-let [s (get-in r [:world "stopped"])]
                                             {:stopped (assoc s "stage" "worlds" "world" world)}
                                             (verify/up-to-approval! {:conn (or wconn conn) :model wm :world world :token token :base base
                                                                      :db ((:db opts)) :mark mark :emit emit}))]
                                    (cond-> {:choice "resumed" :ref world} (:stopped r) (assoc :stopped (:stopped r)))))
                          :on-end (fn [_] (reindex!))}))]
            (cond
              (:error out) (respond-json 400 {"error" (:error out)})
              (:running out) (respond-json 409 {"error" (str "this run is going already: task-run:" (:running out)) "id" (:running out)})
              :else (do (reindex!) (respond-json 200 {"id" (:id out) "ref" (str "task-run:" (:id out))})))))))))

(defn- run-task!
  "POST /api/run-task {task, source?, item?, model, world_model?}: a task run through the frame
  harness's orchestrator (wiki.frame/orchestrate), begun in the background as a job of
  the server's (wiki.task-runs) -> {id} at once; follow it with /api/task-run-events.
  The orchestrator asks `model` and the worlds `world_model` (else the same): each is
  named by the request — with none named nothing is asked (400) — and each is a model
  the request's token may ask. The source, a raw: or source: ref the reader may read,
  is given the worlds as the task's data (extracted first where it must be). The
  worlds' capabilities are narrowed from the request's token (wiki.frame/run-task). A
  run of the same task and source still going is not begun again: 409, naming it.

  `item`, an upload of the ingest queue (ingest:<id>, filed or one whose run failed; it
  needs `ingest` too), is the run's item (its record's `item`), and every file of it is
  given to the worlds (wiki.ingest/documents); the first is the record's source where none
  is given. A task that names none is to ingest it. Where the upload stands is its run's from then on
  (wiki.ingest/state, facts#605e8b97): nothing is written on the upload — the run stops
  at its checked plan and waits for the operator's approval."
  [request req]
  (let [item   (not-empty (str/replace (text/strip (str (get req "item" ""))) #"^ingest:" ""))
        upload (when item (first (filter #(= item (get % "id")) (ingest/requests))))
        task   (or (not-empty (text/strip (str (get req "task" ""))))
                   (when upload (str "Ingest " (get upload "name")))
                   "")
        at     (when upload (ingest/state-of item))
        source (or (not-empty (text/strip (str (get req "source" ""))))
                   (some-> upload (get "paths") first nss/ref-for-path)
                   "")
        given  (ingest/documents source item)
        model  (text/strip (str (get req "model" "")))
        wm     (or (not-empty (text/strip (str (get req "world_model" "")))) model)
        dm     (let [d (not-empty (text/strip (str (get req "draft_model" ""))))]
                 (when (and d (not= d model) (not= d wm)) d))
        probe? (boolean (get req "probe"))
        ps?    (boolean (get req "per_slot"))]
    (cond
      (= "" task) (respond-json 400 {"error" "say what the task is"})
      (and item (nil? upload)) (respond-json 404 {"error" (str "no upload ingest:" item " in the ingest queue")})
      (and upload (not (#{"filed" "starting" "failed"} (:state at))))
      (respond-json 409 {"error" (str "ingest:" item " is " (:state at) (when (:why at) (str " (" (:why at) ")"))
                                      ": only a filed upload, or one whose run failed, is run")})
      (= "" model) (respond-json 400 {"error" "choose the model to ask: none is chosen for you"})
      (and (seq source) (not (or (str/starts-with? source "raw:") (str/starts-with? source "source:"))))
      (respond-json 400 {"error" (str "a task's source is a raw: or source: ref, not " source)})
      :else
      (do
        (when (not= wm model) (authorize! request "ask" {:model wm}))
        (when (and dm (not= dm model) (not= dm wm)) (authorize! request "ask" {:model dm}))
        (when item (authorize! request "ingest" nil))
        (doseq [ref given]
          (authorize! request "read" {:ns (:name (first (nss/split-ref ref))) :ref ref}))
        (let [conns (try [(frame/connection model)
                          (if (= wm model) nil (frame/connection wm))
                          (when dm (frame/connection dm))]
                         (catch clojure.lang.ExceptionInfo e e))]
          (if (instance? Throwable conns)
            (respond-json 400 {"error" (ex-message conns)})
            (let [[conn wconn dconn] conns
                  token (presented-token request)
                  ;; what the request says of itself in every check its token's narrowed
                  ;; worlds make (a paired device's token names its endpoint; ticket:51aba31c)
                  base  {:endpoint (request-endpoint request)}
                  out   (task-runs/start!
                         {:task task :source source :item (when item (str "ingest:" item)) :model model :world-model wm :via "viewer"
                          :work (fn [emit]
                                  (let [mark (stage/mark)
                                        docs (mapv #(frame/doc-for % {:log (fn [s] (emit {"type" "extract" "text" s}))}) given)]
                                    (emit {"type" "begun" "text" (str "the orchestrator asks " model
                                                                      (when (not= wm model) (str ", the worlds " wm))
                                                                      (when dm (str ", draft " dm))
                                                                      (when probe? ", probe")
                                                                      (when ps? ", per-slot"))})
                                    (let [out (frame/orchestrate {:conn conn :draft-conn dconn :model model :draft-model dm
                                                                  :world-conn (or wconn conn) :world-model wm
                                                                  :probe? probe? :per-slot? ps?
                                                                  :task task :docs docs :token token :base base :on-event emit})]
                                      ;; then up to the approval, and no further (facts#2615f5f4): the world
                                      ;; chosen verified and its plan checked, for the operator to approve
                                      ;; (a run that stopped — no world finished, or the verification
                                      ;; reached no verdict — says so, and waits for a resume)
                                      (if-let [world (:ref out)]
                                        (let [r (verify/up-to-approval! {:conn (or wconn conn) :model wm :world world :token token :base base
                                                                         :db (acted-on) :mark mark :emit emit
                                                                         :stop? (constantly (:halt out))})]
                                          (cond-> out (:stopped r) (assoc :stopped (:stopped r))))
                                        out))))
                          ;; (its upload's state is the run's, read from its record: a view
                          ;; of either is drawn again as it ends)
                          :on-end (fn [_] (reindex!))})]
              (if-let [other (:running out)]
                (respond-json 409 {"error" (str "this task is being run already: task-run:" other) "id" other})
                (do (reindex!) ; the run's file is local state the graph lays over
                    (respond-json 200 {"id" (:id out) "ref" (str "task-run:" (:id out))}))))))))))

(defn- task-run-sse
  "POST /api/task-run-events {id, after?}: a task run's events as Server-Sent Events,
  one `data:` frame each — every event so far (after the `after`th), then each as it
  comes, until the run ends (wiki.task-runs/follow): a page that comes back to a run
  is shown what it has done. 404 for no such run."
  [request req]
  (let [id    (str/replace (text/strip (str (get req "id" ""))) #"^task-run:" "")
        after (let [a (get req "after")] (if (integer? a) a 0))]
    (if-not (task-runs/read-run id)
      (respond-json 404 {"error" (str "no task run " id)})
      (sse request (fn [frame!] (task-runs/follow id after frame!))))))

;; ------------------------------------------------------------------------ MCP

(defn- mcp-result
  ([s] (mcp-result s false))
  ([s error?] (cond-> {"content" [{"type" "text" "text" s}]} error? (assoc "isError" true))))

(defn- mcp-int [x default]
  (cond (integer? x) x
        (and (string? x) (re-matches #"\s*-?\d+\s*" x)) (parse-long (str/trim x))
        :else default))

(defn- lexical-note
  "A first line saying why `search` hits are BM25 only (\"\" when hybrid), so the
  client knows it may be missing hits that differ only in wording."
  [hits may-embed?]
  (if-let [why (:lexical-only (meta hits))]
    (str "(lexical only — "
         (if (and (= why "skipped") (not may-embed?))
           "this capability does not allow 'embed'; mint the token with --allow mcp,read,ask,embed"
           (str "semantic search unavailable: " why))
         ")\n")
    ""))

(defn- mcp-tool
  "Run an MCP tool call -> an MCP tool result. `authority` (read-authority) bounds
  what the call may read: the `mcp` operation only opens the endpoint."
  [name args {:keys [may-read? may-graph? may-embed? may-ask?] :as authority}]
  (case name
    "ask_wiki" ; the read-only Query, on the free local model only
    (let [question (text/strip (str (get args "question" "")))]
      (cond
        (= question "")
        (mcp-result "error: 'question' is required" true)
        (not (may-ask? (str (get @config "mcp_model"))))
        (mcp-result "error: this capability does not allow 'ask' (with the MCP model)" true)
        :else
        (let [parts (StringBuilder.) error (atom nil)]
          (ask/ask question (merge (models/ask-options (get @config "mcp_model")) {:via "mcp tool"}
                                   (select-keys authority [:may-read? :may-graph? :may-embed? :whole-graph]))
                   (fn [ev]
                     (case (get ev "type")
                       "answer" (when-not @error (.append parts ^String (get ev "text")))
                       "error"  (reset! error (get ev "message" "unknown error"))
                       nil)))
          (if @error
            (mcp-result (str "error: " @error) true)
            (mcp-result (or (not-empty (text/strip (str parts))) "(no answer produced)"))))))

    "search" ; hybrid retrieval: ranked refs + snippets
    (let [query (text/strip (str (get args "query" "")))]
      (if (= query "")
        (mcp-result "error: 'query' is required" true)
        (let [n    (mcp-int (get args "n") 8)
              hits (ask/retrieve query (max 1 (min (if (zero? n) 8 n) 25)) :prefer-wiki true
                                 :may-read? may-read? :semantic? may-embed?)]
          (if (empty? hits)
            (mcp-result (str (lexical-note hits may-embed?) "(no results)"))
            (mcp-result
             (str (lexical-note hits may-embed?)
                  (str/join "\n"
                            (mapcat (fn [h]
                                      (cond-> [(str "[[" (get h "ref") "]] — " (get h "title")
                                                    (when (seq (get h "heading")) (str " › " (get h "heading"))))]
                                        (seq (get h "snippet")) (conj (str "    " (get h "snippet")))))
                                    hits))))))))

    "read_page" ; the full stored text of any namespaced ref
    (let [ref (text/strip-chars (text/strip (str (get args "ref" ""))) "[]")]
      (if (= ref "")
        (mcp-result "error: 'ref' is required" true)
        (let [f (nss/readable-file ref)] ; confined to its namespace (.wiki-secret, .env unnameable)
          (cond
            (not (may-read? ref))
            (mcp-result (str "error: this capability does not allow reading '" ref "'") true)
            (not (and f (.isFile f)))
            (mcp-result (str "error: could not read '" ref "': [Errno 2] No such file or directory")
                        true)
            (= "" (text/strip (text/read-text f))) (mcp-result (str "error: page '" ref "' is empty") true)
            :else (mcp-result (text/read-text f))))))

    "graph_query" ; Datalog over the graph snapshot
    (let [q (text/strip (str (get args "query" "")))]
      (cond
        (= q "")
        (mcp-result "error: 'query' is required" true)
        (not may-graph?)
        (mcp-result "error: this capability does not allow querying the whole graph" true)
        :else
        (let [limit (max 1 (min (let [n (mcp-int (get args "limit") 100)] (if (zero? n) 100 n)) 1000))
              out   (graph/query-text q (mapv str (or (get args "inputs") [])) limit may-read?
                                      (restricted/to-a-model (:db ((:whole-graph authority)))))]
          (mcp-result out (str/starts-with? out "error:")))))

    ("frame_instantiate" "frame_agenda" "frame_read" "frame_fill" "frame_patch" "frame_excuse" "frame_switch" "frame_finish" "frame_judge" "frame_call")
    (let [{:keys [answer text image error?]}
          ((case name
             "frame_instantiate" frame-world/instantiate!
             "frame_agenda"      frame-world/agenda
             "frame_read"        frame-world/read-frame
             "frame_fill"        frame-world/fill!
             "frame_patch"       frame-world/patch!
             "frame_excuse"      frame-world/excuse!
             "frame_switch"      frame-world/switch!
             "frame_finish"      frame-world/finish!
             "frame_judge"       frame-world/judge!
             "frame_call"        frame-world/call!)
           (:world authority) args)
          result (mcp-result (or text (json/write-str answer :escape-slash false :escape-unicode false)) error?)]
      (cond-> result
        image (update "content" conj {"type" "image" "mimeType" (first image) "data" (second image)})))

    (mcp-result (str "unknown tool: " name) true)))

(defn- mcp-dispatch
  "Handle one JSON-RPC message -> a response map, or nil to acknowledge only."
  [authority msg]
  (when (and (map? msg) (contains? msg "method"))
    (let [request? (contains? msg "id")
          id       (get msg "id")
          method   (get msg "method")
          ok       (fn [result] (when request? {"jsonrpc" "2.0" "id" id "result" result}))
          err      (fn [code message] (when request? {"jsonrpc" "2.0" "id" id "error" {"code" code "message" message}}))]
      (try
        (cond
          (= method "initialize")
          (let [want (get-in msg ["params" "protocolVersion"])]
            (ok {"protocolVersion" (if (some #{want} (get @config "mcp_supported_protocols"))
                                     want
                                     (get @config "mcp_default_protocol"))
                 "capabilities" {"tools" {"listChanged" false}}
                 "serverInfo" (get @config "mcp_server_info")}))
          (= method "ping") (ok {})
          (= method "tools/list") (ok {"tools" (get @config "mcp_tools")})
          (= method "tools/call") (ok (mcp-tool (get-in msg ["params" "name"])
                                                (or (get-in msg ["params" "arguments"]) {})
                                                authority))
          (str/starts-with? (str method) "notifications/") nil ; acknowledged with 202
          :else (err -32601 (str "method not found: " method)))
        (catch Exception exc ; never let one message take down the endpoint
          (err -32603 (or (ex-message exc) (str exc))))))))

(defn- world-caller
  "What a world's tools are given of a request (wiki.frame-world): the id of its token
  (a world answers only the token that opened it), whether it may do `world` on a
  world's frame (on none, to open one), what it may read of a task's data, and the
  world's authority as its token narrowed to the world (wiki.frame/world-token) — made
  here, so no token leaves the server's own code; and the key a world keeps the cut of
  the graph it reads under (:cut-key: a digest of the token and its endpoint, so a token
  of the same id narrowed further is not given a wider one's cut). A request with no
  token opens no world where tokens are checked: a world's capability is its caller's,
  narrowed."
  [request]
  (let [token (presented-token request)]
    {:caller     (some-> token cap/decode :id)
     :cut-key    (let [d (.digest (MessageDigest/getInstance "SHA-256")
                                  (.getBytes (str token "\n" (request-endpoint request)) StandardCharsets/UTF_8))]
                   (apply str (map #(format "%02x" %) d)))
     :may-world? (fn [ref]
                   (boolean (and (or token (not (:enabled @auth)))
                                 (permitted? request "world" (when ref {:ref ref})))))
     :may-read?  (:may-read? (read-authority request))
     :authorize  (fn [instance task-id data]
                   (cap/authority (frame/world-token token instance task-id data)
                                  {:endpoint (request-endpoint request)}))
     :db         (fn [] (:db (whole-graph request)))}))

(defn- mcp
  "POST /mcp: dispatch a JSON-RPC message (or batch); 202 for notifications. Tool
  calls read only what the request's capability allows (read-authority); a world's,
  what its capability does (world-caller)."
  [request req]
  (let [dispatch (partial mcp-dispatch (assoc (read-authority request) :world (world-caller request)))
        out      (if (sequential? req) (vec (keep dispatch req)) (dispatch req))]
    (if (or (nil? out) (and (sequential? out) (empty? out)))
      {:status 202}
      (respond-json 200 out))))

;; -------------------------------------------------------------------- routing

(defn- query-param
  "The first value of a query-string parameter, or \"\"."
  [request name]
  (or (some (fn [pair]
              (let [[k v] (str/split pair #"=" 2)]
                (when (= name (URLDecoder/decode k StandardCharsets/UTF_8))
                  (URLDecoder/decode (or v "") StandardCharsets/UTF_8))))
            (str/split (or (:query-string request) "") #"&"))
      ""))

(defn- query-params
  "Every value of a query-string parameter, in order."
  [request name]
  (vec (for [pair (str/split (or (:query-string request) "") #"&")
             :when (seq pair)
             :let [[k v] (str/split pair #"=" 2)]
             :when (= name (URLDecoder/decode k StandardCharsets/UTF_8))]
         (URLDecoder/decode (or v "") StandardCharsets/UTF_8))))

(defn- as-int [x default]
  (cond (integer? x) (if (zero? x) default x)
        (and (string? x) (re-matches #"\s*-?\d+\s*" x)) (parse-long (str/trim x))
        (and (float? x) (== x (Math/rint x))) (long x)
        :else default))

(defn- write-endpoint
  "The write operations: run one, then reindex so search and the graph follow."
  [path req]
  (let [s (fn [k] (str (get req k "")))
        out (case path
              "/api/annotate" (edit/create-annotation! (s "page") (s "text") (s "note")
                                                       (as-int (get req "occurrence") 1)
                                                       (or (not-empty (s "kind")) "annotation"))
              "/api/edit-annotation" (edit/edit-annotation! (s "id") (s "note"))
              "/api/trash-annotation" (edit/trash-annotation! (s "id"))
              "/api/save-page" (edit/save-page! (s "ref") (s "text") (get req "base_mtime") (get req "materialized"))
              "/api/file-answer" (edit/file-answer! (s "ref") (s "title") (s "question") (s "answer") (s "model")
                                                    (boolean (get req "overwrite")))
              ;; the operator's reply to something a UI shows (a review item's
              ;; answer): a fact in facts.md
              "/api/reply" (review/reply-about! (s "object") (s "text"))
              ;; a ticket the operator files: their words a fact, which it cites
              "/api/ticket" (tickets/file! (s "title") (s "detail")))]
    (reindex!)
    out))

;; ------------------------------------------------- the viewer's queries (wiki.web)

(defn- web-search
  "GET /api/search?q=&mode=hybrid|semantic|lexical&n= — bounded by `authority`."
  [request {:keys [may-read? may-embed? index]}]
  (let [q (text/strip (query-param request "q"))]
    (if (= q "")
      (respond-json 400 {"error" "'q' is required"})
      (respond-json 200 (web/search q {:index     index
                                       :mode      (not-empty (query-param request "mode"))
                                       :n         (or (parse-long (str/trim (query-param request "n"))) 12)
                                       :may-read? may-read?
                                       :semantic? may-embed?})))))

(defn- web-graph
  "GET /api/graph?fn=NAME&args=[JSON...] over `snapshot` (the whole graph, or a
  share's cut-down one); `wiki/search` is granted within `may-read?`. `meta`
  carries the snapshot file's Last-Modified, so the viewer can revalidate it with a
  HEAD."
  ([request snapshot may-read?] (web-graph request snapshot may-read? nil))
  ([request snapshot may-read? index]
  (if-not snapshot
    (respond-json 404 {"error" "no graph snapshot yet — run: wiki build-index"})
    (let [fname (query-param request "fn")
          result (try (web/graph-call snapshot fname (web/parse-args (query-param request "args"))
                                      (search/grant may-read? index))
                      (catch clojure.lang.ExceptionInfo exc
                        (if (:status (ex-data exc)) (throw exc) {::error (ex-message exc)}))
                      (catch Exception exc {::error (or (ex-message exc) (str exc))}))]
      (if-let [err (and (map? result) (::error result))]
        (respond-json 400 {"error" err})
        (cond-> (respond-json 200 {"built" (:built snapshot) "result" result})
          (= fname "meta")
          (assoc-in [:headers "Last-Modified"]
                    (.format http-date (ZonedDateTime/ofInstant
                                        (Instant/ofEpochMilli (.lastModified (nss/file "graph" "db.json")))
                                        ZoneOffset/UTC)))))))))

(def ^:private moves
  "The moves of a ticket or a review item that a page asks for with words — who takes
  it, what was done, why not: more than the one attribute a `change` writes, so each
  is a route of its own -> [the kind of object it moves, (fn [ref text]) that moves
  it]. They are the command line's (`wiki ticket start|done|drop`, `wiki review
  resolve`) and refuse as it does: a ticket someone has does not start. Asked from a
  page, one already closed or resolved is refused too (409), since a page may show
  what has changed since."
  {"/api/ticket-start"   ["ticket" (fn [ref text] (tickets/start! ref text))]
   "/api/ticket-done"    ["ticket" (fn [ref text] (tickets/done! ref text tickets/still-open))]
   "/api/ticket-drop"    ["ticket" (fn [ref text] (tickets/drop! ref text tickets/still-open))]
   "/api/review-resolve" ["review" (fn [ref text]
                                     (when (str/blank? text) (throw (ex-info "say what was done about it" {:status 400})))
                                     (review/resolve! ref text review/unresolved))]})

(def ^:private write-endpoints
  #{"/api/annotate" "/api/edit-annotation" "/api/trash-annotation" "/api/save-page" "/api/file-answer"
    "/api/reply" "/api/ticket"})

(defn text-version
  "A text's version, as a port names the one it holds: the first 16 hex digits of the
  SHA-256 of its UTF-8."
  [^String text]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes text "UTF-8"))]
    (apply str (for [b (take 8 d)] (String/format java.util.Locale/ROOT "%02x" (object-array [(bit-and b 0xff)]))))))

(defn- texts-not-held
  "The texts a drawing read, less those the request says it holds already
  (texts-held=REF:VERSION,…, `text-version`): a page re-drawn because something around
  it changed — a backlink, a note — is not sent its unchanged text again. Entries may
  be repeated query parameters or separated after a 16-hex version, so a ref containing
  commas or colons is kept whole."
  [request texts]
  (let [held (into {} (for [raw  (query-params request "texts-held")
                            pair (str/split raw #"(?<=:[0-9a-f]{16}),|\n")
                            :let [i (str/last-index-of pair ":")]
                            :when (and i (pos? i))]
                        [(subs pair 0 i) (subs pair (inc i))]))]
    (into (sorted-map) (remove (fn [[ref text]] (= (held ref) (text-version text)))) texts)))

(def ^:private texts-at-most
  "How many refs one POST /api/texts reads."
  100)

(defn- texts-asked
  "Pages' texts in bulk (POST /api/texts), for a port that draws from its own copy and
  fetches ahead what the reader is likely to open next: `refs` in the order given (the
  likeliest first, at most `texts-at-most`), each read under the request's authority
  (`may-read?`, then `page-text`: `wiki.namespaces/readable-file` through
  `ui-store/file-text`; nothing is fetched from outside). A text whose version the port
  holds already (`held` {ref version}, `text-version`) is said to be unchanged, not sent;
  once `budget` bytes (UTF-8) have been sent no more are, and those left are `over`. What
  may not be read and what has no text are both `missing`, so a reader is not told which.
  -> {\"texts\" {ref text} \"unchanged\" [ref] \"over\" [ref] \"missing\" [ref]}"
  [may-read? {:strs [refs held budget]}]
  (let [refs   (->> (if (sequential? refs) refs []) (filter string?) distinct (take texts-at-most))
        held   (if (map? held) held {})
        budget (if (and (number? budget) (pos? budget)) (long budget) Long/MAX_VALUE)
        text   (page-text may-read?)]
    (loop [[ref & more :as left] refs spent 0
           out {"texts" (sorted-map) "unchanged" [] "over" [] "missing" []}]
      (cond
        (empty? left) out
        (>= spent budget) (update out "over" into left)
        :else
        (let [t (when (may-read? ref) (text ref))]
          (cond
            (nil? t) (recur more spent (update out "missing" conj ref))
            (= (get held ref) (text-version t)) (recur more spent (update out "unchanged" conj ref))
            :else (recur more (+ spent (alength (.getBytes ^String t "UTF-8")))
                         (assoc-in out ["texts" ref] t))))))))

(defn- reading
  "Run `f` — (fn [snapshot grant]) — with the framework's drawings handed what this
  request may read: the graph it may see, and its texts (`text`, (fn [ref])),
  listings, neighbours, search and past, each cut down to its authority."
  [request text f]
  (let [{:keys [may-read? may-graph?]} (read-authority request)
        auth-key (if may-graph?
                   (into [:full] (map #(permitted? request % nil)) restricted/operations)
                   [:tok (hash (presented-token request)) (:co.fwoar.moldable/endpoint request)])
        grant    (with-meta (search/grant may-read?) {:authority auth-key})
        snapshot (reader-snapshot request)]
    (binding [ui-store/*text* text ui-store/*listing* (page-listing may-read?)
              ui-store/*models* available-models
              ui-store/*history* (:history (reader-past request))
              ui-store/*as-of* (:as-of (reader-past request))
              ;; what is like what, of what this reader may read (the
              ;; vectors committed: nothing is embedded, no model asked)
              ui-store/*neighbours* (fn [ref] (neighbours/of ref {:may-read? may-read? :db (:db snapshot)}))
              ui-store/*uncovered* (fn [] (neighbours/uncovered {:may-read? may-read? :db (:db snapshot)}))
              ;; what is worked out of the files — how the sources are cited, where the plans
              ;; that wait meet — for a reader who may read the whole graph
              ui-store/*source-coverage* (when may-graph? (fn [] (source-coverage/said (:db snapshot) {:may-read? may-read?})))
              ui-store/*collisions* (when may-graph? (fn [] (frame-collisions/said (:db snapshot))))
              ;; the viewer's search, for the search view: what this reader may read
              ui-store/*search* (fn [q mode]
                                  (web/search-view q {:mode mode :may-read? may-read?
                                                      :semantic? (:may-embed? (read-authority request))
                                                      :snapshot snapshot}))]
      (f snapshot grant))))

(defn- ui-drawing
  "A UI drawn for this request, over the graph it may see, in a state: its HTML, or its
  pane tree for a port that draws natively (`panes?`) -> the response. A pane tree
  asked for with texts=1 also carries the pages' texts the drawing read, under this
  request's authority (\"texts\": {ref Markdown}), and what its panes say is like what
  (\"like\": wiki.ui/like-said — the vectors are the server's): what a port keeps to
  draw the same tree itself when the server is out of reach (wiki.native)."
  ([request name given panes?] (ui-drawing request name given panes? nil))
  ([request name given mode known]
   (let [pending  (rebuilding?)
         t0       (System/nanoTime)
         panes?   (true? mode)
         records? (= :records mode)
         {:keys [may-read?]} (read-authority request)
         read     (when (and panes? (= "1" (query-param request "texts"))) (atom (sorted-map)))
         text     (let [t (page-text may-read? request (get given "page"))]
                    (if read (fn [ref] (let [v (t ref)] (when v (swap! read assoc ref v)) v)) t))]
     (if-let [out (reading request text
                           (fn [snapshot grant]
                             (cond
                               panes?   (ui-store/panes snapshot name given grant known)
                               records? (ui-store/page-records snapshot name given grant known)
                               :else    (ui-store/page snapshot name given grant))))]
       (let [t1   (System/nanoTime)
             ;; what the tree's panes say is like what, as the drawing was given it
             like (when read (wiki-ui/like-said out))
             resp (respond-json 200 (cond-> out
                                      read    (assoc "texts" (texts-not-held request @read))
                                      (seq like) (assoc "like" like)
                                      ;; drawn over the graph as it was: there is more to come
                                      pending (assoc "rebuilding" true)))
             ms   (fn [a b] (String/format java.util.Locale/ROOT "%.1f" (object-array [(/ (- b a) 1e6)])))]
         ;; what drawing it took, and writing it out, for a client to tell from the
         ;; network's share of the wait (MoldableCore's request timings)
         (assoc-in resp [:headers "Server-Timing"]
                   (str "draw;dur=" (ms t0 t1) ", encode;dur=" (ms t1 (System/nanoTime)))))
       (respond-json 404 {"error" (str "no UI named " name)})))))

(defn- ui-view
  "One view of an object, apart from the rest of a UI (what an :inspector did not
  work out, asked for when its tab is chosen): its data — what drawing it read of
  the graph this request may see, and of its texts, neighbours and past — for the
  asker to draw (`form` \"pane\": a port, its pane), or with `draw` the drawing ->
  the response
  (co.fwoar.moldable.store/view)."
  [request {:strs [name source state object view type form draw have]}]
  (let [state (if (map? state) state {})
        {:keys [may-read? may-graph?]} (read-authority request)
        ;; a designer's working copy is queries of the asker's own: only a reader of
        ;; the whole graph asks those (as /api/ui-draft); another is drawn the saved UI
        source (if may-graph? source "")
        text   (page-text may-read? request (get state "page"))
        ;; a port that keeps a copy is given what the view read, as with a tree (texts=1)
        read   (when (= "1" (query-param request "texts")) (atom (sorted-map)))]
    (rebuilding?)
    (if-let [out (reading request (if read (fn [ref] (let [v (text ref)] (when v (swap! read assoc ref v)) v)) text)
                          (fn [snapshot grant]
                            (ui-store/view snapshot (str name) (str source) state grant
                                           {:object (str object) :view (str view) :type (str type) :form (str form)
                                            :draw? (true? draw) :have (when (string? have) have)})))]
      (let [like (when read (wiki-ui/like-said {"root" (or (:drawn (meta out)) (get out "view"))}))]
        (respond-json 200 (cond-> out
                            read       (assoc "texts" (texts-not-held request @read))
                            (seq like) (assoc "like" like))))
      (respond-json 404 {"error" (str "no view " view " of " object " in " name)}))))

(defn- namespaces-for
  "The namespaces a reader is told (GET /namespaces.json; facts#b2d576b6, facts#e4f4be24):
  every one, as they are made from the program and the graph (wiki.namespaces), less the
  kinds of entity that ask an operation `may?` (fn [op]) does not allow (wiki.restricted:
  that there are shared lists is not told to whoever may not read them)."
  [may?]
  (vec (remove #(when-let [op (get restricted/needs (get % "name"))] (not (may? op))) (nss/all-json))))

(defn- handle-get* [path request]
  (cond
    (= path "/api/session") (respond-json 200 (session-info request))
    ;; the namespaces, made on request: what a browser, a native app and a share's mirror
    ;; resolve refs by (a `read`, as every GET here is)
    (= path "/namespaces.json") (respond-json 200 (namespaces-for #(permitted? request % nil)))
    ;; is the graph being rebuilt: what a browser asks until it is not, then draws again
    (= path "/api/rebuild") (respond-json 200 {"pending" (rebuilding?)})
    (str/starts-with? path "/api/wp/")
    (wiki-api request (nss/by-name "wp") (subs path (count "/api/wp/")))

    (str/starts-with? path "/api/wiki/")
    (let [[name slug] (str/split (subs path (count "/api/wiki/")) #"/" 2)
          ns (nss/by-name name)]
      (if (:federated ns)
        (wiki-api request ns (or slug ""))
        (respond-json 404 {"error" (str "unknown federated wiki: " name)})))

    (str/starts-with? path "/api/raw-ls")
    (try (respond-json 200 (list-dir "raw" (text/strip-chars (subs path (count "/api/raw-ls")) "/")))
         (catch Exception exc (respond-json 404 {"error" (ex-message exc)})))

    (str/starts-with? path "/api/source-ls")
    (try (respond-json 200 (list-dir "sources" (text/strip-chars (subs path (count "/api/source-ls")) "/")))
         (catch Exception exc (respond-json 404 {"error" (ex-message exc)})))

    (= path "/api/page-src")
    (if (and (seq (query-param request "ref")) (not ((:may-read? (read-authority request)) (query-param request "ref"))))
      (respond-json 403 {"error" "this capability does not allow reading it"})
      (try (respond-json 200 (edit/read-page-src (query-param request "ref")))
           (catch Exception exc (respond-json 400 {"error" (or (ex-message exc) (str exc))}))))
    ;; a Markdown document as co.fwoar.markdown draws it, with the text it was drawn
    ;; from: the same code runs in the browser, and must draw the same from it
    (= path "/api/markdown")
    ;; what a drawing may read of a ref (wiki.ui-store/file-text): a Markdown document, a
    ;; text file, what the cache holds of a federated page — for the renderer in the browser
    (let [ref  (query-param request "ref")
          f    (nss/readable-file ref)
          md?  (boolean (and f (.isFile f) (str/ends-with? (.getName f) ".md")))
          text ((page-text (:may-read? (read-authority request)) request ref) ref)]
      (cond
        (not ((:may-read? (read-authority request)) ref))
        (respond-json 403 {"error" "this capability does not allow reading it"})
        (nil? text)
        (respond-json 404 {"error" (str "no document " ref)})
        :else (respond-json 200 (cond-> {"ref" ref "text" text}
                                  md? (assoc "html" (markdown/html (markdown/parse text)))))))
    (= path "/api/models") (respond-json 200 (models/payload))
    ;; the knowledge base's plugins that run in the browser, as text: part of the
    ;; viewer's own code, so anyone the viewer is served to is sent them
    ;; (while the script is being worked on the plugins are compiled into it, and
    ;; reloaded with it: there are no bundles to add)
    (= path "/api/plugins") (respond-json 200 {"plugins" (if (ui-dev-dir) [] (plugin/browser-scripts))})
    (re-matches #"/plugins/[A-Za-z0-9_-]+\.js" path)
    (if-let [f (plugin/bundle (second (re-matches #"/plugins/(.+)\.js" path)))]
      {:status 200 :headers {"Content-Type" "text/javascript; charset=utf-8" "Cache-Control" "no-cache"} :body f}
      (respond-json 404 {"error" "no such plugin"}))
    ;; the view that gathers a command's arguments, drawn for a sheet (wiki.ui: a
    ;; composite that :accepts the command), or as a pane tree (format=panes) for a
    ;; native port's sheet: a read of the graph, like any UI
    (= path "/api/ui-accept")
    (let [{:keys [may-graph? may-read?]} (read-authority request)
          supplied (let [v (some-> (not-empty (query-param request "args")) json/read-str)] (if (map? v) v {}))]
      (if-not may-graph?
        (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
        (if-let [out (binding [ui-store/*text* (page-text may-read?)
                               ui-store/*models* available-models
                               ui-store/*coverage* (share-coverage request)]
                       ((if (= "panes" (query-param request "format")) ui-store/accept-panes ui-store/accept)
                        (whole-graph request) (query-param request "command") supplied
                        ;; the command's signature, where the port sends it: with it a
                        ;; command no view accepts still has a sheet
                        {:specs (ui-store/arg-specs (query-param request "specs"))
                         :doc   (not-empty (query-param request "doc"))
                         ;; the document it is run in: its own types are read from it
                         :ui    (not-empty (query-param request "ui"))}))]
          (respond-json 200 out)
          (respond-json 404 {"error" "no view accepts that command"}))))
    ;; the view that edits a kind of value (wiki.ui: a composite that :edits it), drawn
    ;; with the value as it stands: for wherever a property of that kind is edited
    (= path "/api/ui-editor")
    (if-not (:may-graph? (read-authority request))
      (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
      (if-let [out ((if (= "panes" (query-param request "format")) ui-store/editor-panes ui-store/editor)
                    (or (whole-graph request) @no-graph) (query-param request "kind") (not-empty (query-param request "value")))]
        (respond-json 200 out)
        (respond-json 404 {"error" "no view edits that kind of value"})))
    (= path "/api/search") (web-search request (read-authority request))
    ;; what is like a document, or the sources no page covers — of what this reader
    ;; may read, from the vectors committed (wiki.neighbours): for the renderer in
    ;; the browser, which draws what the server would
    (= path "/api/neighbours")
    (let [{:keys [may-read?]} (read-authority request)]
      (if (= "1" (query-param request "uncovered"))
        (if-let [found (neighbours/uncovered {:may-read? may-read? :db (:db (reader-snapshot request))})]
          (respond-json 200 {"uncovered" found})
          (respond-json 404 {"error" "no embeddings here"}))
        (let [ref (text/strip (query-param request "ref"))]
          ;; one answer for a document that has no vectors and one this reader may
          ;; not read: which it is, is not said
          (if-let [found (when (seq ref)
                           (neighbours/of ref {:may-read? may-read? :db (:db (reader-snapshot request))}))]
            (respond-json 200 {"ref" ref "neighbours" found})
            (respond-json 404 {"error" "nothing is known to be like it"})))))
    ;; how the sources are cited, and where the plans that wait meet — worked out of the
    ;; files (wiki.source-coverage, wiki.frame-collisions) for a reader who may read the
    ;; whole graph: for the renderer in the browser, which draws what the server would
    (#{"/api/coverage" "/api/collisions"} path)
    (let [{:keys [may-read? may-graph?]} (read-authority request)]
      (cond (not may-graph?) (respond-json 404 {"error" "not shown here"})
            (= path "/api/coverage")
            (respond-json 200 {"coverage" (source-coverage/said (:db (reader-snapshot request)) {:may-read? may-read?})})
            :else (respond-json 200 {"collisions" (frame-collisions/said (:db (reader-snapshot request)))})))
    ;; the graph snapshot itself, for the renderer in the browser (wiki.ui.local):
    ;; what /api/graph answers queries from, so the same authority
    (= path "/graph.json")
    (if-not (:may-graph? (read-authority request))
      (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
      (let [f (nss/file "graph" "db.json")]
        (rebuilding?)
        (cond
          (not (.isFile f)) (respond-json 404 {"error" "no graph snapshot"})
          (every? #(permitted? request % nil) restricted/operations)
          {:status 200 :headers {"Content-Type" "application/json" "Cache-Control" "no-cache"} :body f}
          ;; else the graph less what it may not read, in the file's shape
          :else
          (let [{:keys [db built stats schema]} (whole-graph request)]
            {:status 200 :headers {"Content-Type" "application/json" "Cache-Control" "no-cache"}
             :body (json/write-str {"built" built "schema" schema "stats" stats "db" (d/serializable db)}
                                   :escape-unicode false :escape-slash false)}))))
    ;; a native app's copy brought up to date by difference (wiki.sync): what /graph.json
    ;; would serve this token, as the difference from the copy it holds, or a walk down
    ;; the tree of it, or the whole
    (= path "/api/sync")
    (if-not (:may-graph? (read-authority request))
      (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
      ;; (asked before the graph is read: a write applied by now is in it, or the answer
      ;; says that the graph is behind, and a device keeps its own laid over its copy)
      (let [behind?  (rebuilding?)
            snapshot (whole-graph request)]
        (if-not snapshot
          (respond-json 404 {"error" "no graph snapshot"})
          (cond-> (graph-sync/answer (graph-cut request) snapshot
                                     {:root     (not-empty (query-param request "root"))
                                      :meta     (not-empty (query-param request "meta"))
                                      :commit   (not-empty (query-param request "commit"))
                                      :chunking (not-empty (query-param request "chunking"))
                                      :whole    (= "1" (query-param request "whole"))})
            behind? (assoc-in [:headers "Graph-Behind"] "true")))))
    (= path "/api/graph")
    (let [{:keys [may-graph? may-read?]} (read-authority request)]
      ;; the graph can't be cut down per caller: it needs read over every namespace
      (if-not may-graph?
        (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
        (do (rebuilding?)
            (web-graph request (whole-graph request) may-read?))))
    ;; moldable UIs: their queries read the whole graph, so the same authority
    (or (= path "/api/ui") (str/starts-with? path "/api/ui/"))
    (let [{:keys [may-graph?]} (read-authority request)
          name (subs path (min (count path) (count "/api/ui/")))]
      (cond
        ;; the listing — every UI's name, the components as written — is for a
        ;; reader of the whole graph
        (and (= name "") (not may-graph?))
        (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
        (= name "")      (respond-json 200 (cond-> {"uis" (ui-store/listing)
                                                    "components" (web/->json (ui-store/vocabulary))
                                                    ;; for a renderer that is not this server (wiki.ui.local)
                                                    "library" (ui-store/library-sources)}
                                             ;; ?sources=1: every UI's source too, in one answer —
                                             ;; what a device copies to draw them offline
                                             (= "1" (query-param request "sources"))
                                             (assoc "sources" (into (sorted-map)
                                                                    (for [n (ui-store/names)
                                                                          :let [s (ui-store/source n)] :when s]
                                                                      [n s])))))
        :else
        (let [given (let [v (some-> (not-empty (query-param request "state")) json/read-str)]
                      (if (map? v) v {}))]
          ;; ?format=panes: the pane tree; ?records=1: incremental output records
          (ui-drawing request name given
                      (cond (= "panes" (query-param request "format")) true
                            (= "1" (query-param request "records"))    :records
                            :else false)
                      ;; tokens=1: from a port that keeps panes — each pane says its token
                      (when (and (= "panes" (query-param request "format")) (= "1" (query-param request "tokens")))
                        {})))))
    ;; MCP Streamable HTTP: no server->client stream is offered, so clients POST
    (= path "/mcp") {:status 405 :headers {"Allow" "POST"}}

    ;; the catalog and the backlinks, made from the graph as this request reads it
    (derived/files (subs path 1))
    (serve-derived (subs path 1) request (whole-graph request))

    :else {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "File not found"}))

(defn- as-an-upload
  "A file of the knowledge base as it is answered (wiki.headers/file, which the share
  edge mirror answers by too): its type is never guessed from its content (nosniff);
  one that is a document of its own is sandboxed — given an origin of its own, where no
  script runs — so that nothing uploaded or cached runs as the viewer (its cookie, its
  capability); and one of a script's type is answered as text, so that no page's
  Markdown can name it as a script of the viewer's origin. The viewer shows a document
  in a sandboxed frame already; this holds for the address opened directly too — at
  the server's address and under a share alike."
  [resp]
  (cond-> resp
    (= 200 (:status resp))
    (update :headers merge (headers/file (get-in resp [:headers "Content-Type"])))))

(defn- ref-file
  "The file `ref` designates -> File, or nil: inside its namespace's directory, nothing
  hidden (wiki.namespaces/readable-file). Whether a request may have it is not asked here."
  ^java.io.File [ref]
  (when-let [^File f (nss/readable-file ref)]
    (when (.isFile f) f)))

(defn- file-form
  "A ref's file as it is answered (`as-an-upload`), or nil where it has none."
  [ref request]
  (when-let [f (ref-file ref)]
    (as-an-upload
     (if-let [words (when *covered* (share/file-of *covered* ref))]
       ;; (what it leaves out is the share's to say, not the file's time: no 304 by that)
       {:status 200 :headers {"Content-Type" (content-type (.getName f))} :body words}
       (serve-file f (or (nss/resolve-rel ref) (.getName f)) request)))))

(defn- form-of
  "Which form of `ref` a request asks for (wiki.forms/choose); `may-read?` is its
  authority: a file it may not read is not offered."
  [ref request may-read?]
  (let [source? (= "true" (query-param request "source"))
        accept  (get-in request [:headers "accept"])]
    (forms/choose {:accept accept :source? source?
                   :type (when (and accept (not source?) (may-read? ref))
                           (get-in (file-form ref request) [:headers "Content-Type"]))})))

(defn- text-form
  "What wiki.forms/said is given of a ref's file -> {:source :linked}: its text as
  `file-form` answers it, nil for a file that is not text; and, for the index and the
  journals, whose links the graph does not hold, the refs that text links to."
  [ref]
  (when-let [f (ref-file ref)]
    (when (str/starts-with? (content-type (.getName f)) "text/")
      (let [source (or (when *covered* (share/file-of *covered* ref)) (text/read-text f))]
        (cond-> {:source source}
          (or (nss/specials ref) (nss/journals (first (str/split ref #":" 2))))
          (assoc :linked (pipeline/links-in source)))))))

(defn- another-form
  "What is answered at a ref's address in place of the viewer's page: the ref's file, or
  what the graph says of it — `snapshot`, as the request may read it — or nil where the
  page is what is asked for. By the one check a view of it makes (`may-read?`): what may
  not be read is not told from what is not there."
  [ref request may-read? snapshot base]
  (let [form (form-of ref request may-read?)]
    (when-not (= :page form)
      (-> (or (when (may-read? ref)
                (if (= :file form)
                  (file-form ref request)
                  (some->> (forms/said (:db (snapshot)) ref base (text-form ref)) (respond-json 200))))
              {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "File not found"})
          (update :headers merge forms/vary)))))

(defn- raw-spelled
  "The ref /raw/<path> spells (wiki.access/files :spelled), or nil."
  [rel]
  (let [[ns & more] (str/split rel #"/" 2)]
    (when (and more ((:spelled access/files) ns))
      (nss/ref-for-path rel))))

(defn- static-get
  "A GET the table names by what it is (wiki.access: :viewer-file, :file, :page), in that
  order: a file of the viewer's own; /raw/<path>, the file of raw:<path>; an address the
  viewer shows — a ref's, in the form the request asks for (wiki.forms), or another's: the
  frame, and the page drawn for a request that may read. Anything else is not found: no
  file is served because it is on disk."
  [path request]
  (let [rel    (str/replace path #"^/+" "")
        parts  (str/split rel #"/" -1)
        plain? (not (or (= rel "") (some #{".."} parts) (some #(str/starts-with? % ".") parts)))
        may?   (fn [op] (or (nil? op) (permitted? request op nil)))
        reads  (delay (:may-read? (read-authority request)))]
    (or (when-let [row (and plain? (access/class-row :viewer-file))]
          (when (may? (:needs row)) (viewer-file rel request)))
        (when-let [row (and plain? (access/class-row :file))]
          (when-let [ref (and (may? (:needs row)) (raw-spelled rel))]
            (when (@reads ref) (file-form ref request))))
        (when-let [row (and (nss/spa-path? rel) (not (some #{".."} parts)) (access/class-row :page))]
          (let [content? (may? (:content row))
                ref      (if (= rel "") "index" rel)]
            (or (when-let [other (another-form ref request (fn [ref] (and content? (@reads ref))) #(reader-snapshot request) nil)]
                  ;; the viewer fetched a page's markdown: seed its summary, so a
                  ;; later direct hit has a description for its link preview
                  (when (and (= 200 (:status other)) (summaries/wiki-ref? ref))
                    (summaries/ensure-async! ref))
                  other)
                {:status 200
                 :headers (merge {"Content-Type" "text/html; charset=utf-8"} forms/vary)
                 :body (if content?
                         (let [may-read? @reads
                               snapshot (reader-snapshot request)]
                           (render-shell rel (get-in request [:headers "host"]) true snapshot true
                                         ;; the frame and the page's view, drawn into the shell. The
                                         ;; frame is drawn whatever there is to show: where there is no
                                         ;; graph yet, over an empty one
                                         (page-view (or snapshot @no-graph) (page-text may-read? request rel) (page-listing may-read?) available-models)))
                         ;; not allowed to read: the empty frame — never knowledge-base
                         ;; content — still loads, since signing in (/#cap=<token>) happens in it
                         (render-shell rel (get-in request [:headers "host"]) false))})))
        {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "File not found"})))

(def ^:private not-found
  {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "Not found\n"})

(defn- rebase
  "The viewer's shell, made to run under `base` (/s/<name>): its own root-relative
  addresses moved under the prefix, and viewer/share-boot.js loaded first to do
  the same for everything the viewer asks for afterwards."
  [html base]
  (-> html
      (str/replace #"(href|src)=\"/(?!/)" (str "$1=\"" base "/"))
      (str/replace "\": \"/vendor/" (str "\": \"" base "/vendor/")) ; the import map
      (str/replace-first "<head>"
                         (str "<head>\n    <script>" (share-base-script base) "</script>"
                              "\n    <script src=\"" base "/share-boot.js\"></script>"
                              "\n    <meta name=\"robots\" content=\"noindex, nofollow\" />"
                              "\n    <meta name=\"referrer\" content=\"no-referrer\" />"))))

(def ^:private share-uis
  "The UI documents a share's browser draws itself, since no server is there to
  draw them once the share is read from its mirror: its search results, the
  card a link to a page shows, and the pages most like one (among the share's
  own: its neighbours.json)."
  ["search" "preview" "similar"])

(defn- share-ui-json
  "GET /s/<name>/ui.json: those documents as written, and the composite
  components they use — and no others: a share is told nothing of the rest of
  the UIs here -> the JSON text {\"documents\" {name EDN} \"library\" {tag EDN}}."
  []
  (let [documents (into (sorted-map) (for [n share-uis :let [text (ui-store/source n)] :when text] [n text]))
        all       (ui-store/library-sources)
        ;; the components a text names, and those they name in turn
        used      (loop [found (sorted-map) texts (vals documents)]
                    (let [more (into (sorted-map)
                                     (for [text texts
                                           [_ tag] (re-seq #"\[:([A-Za-z0-9*+!?<>=_-]+)" text)
                                           :when (and (contains? all tag) (not (contains? found tag)))]
                                       [tag (get all tag)]))]
                      (if (empty? more) found (recur (merge found more) (vals more)))))]
    (json/write-str {"documents" documents "library" used})))

(defn- share-opens
  "What a share's reader can open, by address (the :opens capability: the frame's
  links): what the route table says the address shows, where the share serves it —
  its index, a page it covers (`may-read?`, the share token's), the pages like one
  (drawn in the browser from its neighbours.json). Not the journals it does not
  cover, nor a UI (a share serves none by name: the graph explorer, the list of
  UIs, the ingest queue, the tickets) — so no link tells of what lies beyond it
  (facts#1bdba00a)."
  [may-read?]
  (fn [address]
    (let [{:keys [command params]} (try (ui-store/route (str address)) (catch Exception _ nil))]
      (case command
        "show-home"    true
        "show-similar" true
        "show-page"    (let [p (or (not-empty (get params "page")) "index")]
                         (boolean (or (= "index" p) (may-read? p))))
        false))))

(defn- scoped-get
  "A GET inside a shared sub-wiki (`path` is the part after /s/<name>): the
  viewer, the covered pages, and the viewer's data files cut down to them.
  Nothing else exists."
  ([path request pages base] (scoped-get path request pages base (set pages)))
  ([path request pages base may-read?]
  (binding [*covered* pages]
  (let [rel   (str/replace path #"^/+" "")
        parts (str/split rel #"/" -1)
        small (shares-graph pages)
        ;; what a drawing may read here: a page the share's token permits (`may-read?`
        ;; asks the token, nothing else), and the share's own index — index.md cut
        ;; down to those pages
        text  (fn [ref]
                (cond (= "index" ref) (:body (share/scoped-data pages "index.md"))
                      (may-read? ref) (some->> (ui-store/file-text ref) (share/words-of pages))))
        ;; a visitor to a share never starts a model call: the page's summary is
        ;; used if it exists, and is not generated (seed? false) if it does not.
        ;; The page arrives drawn by its view, as everywhere (the mirror keeps it so)
        shell (fn shell
                ([content?] (shell content? rel))
                ([content? rel]
                 {:status 200 :headers (merge {"Content-Type" "text/html; charset=utf-8"} forms/vary)
                  :body (rebase (binding [mui/*operations* ["read"] ; a share reads, and nothing else
                                          ;; and the frame offers only what it serves (facts#1bdba00a)
                                          ui-store/*opens* (share-opens may-read?)]
                                  (render-shell rel (get-in request [:headers "host"]) content? small false
                                                (when small (page-view small text (page-listing may-read?)))))
                                base)}))
        ;; an address the route table gives to a command of the browser's that is not a
        ;; page's (/similar/<ref>: the view is drawn there, from the share's files)
        command? (fn [rel]
                   (let [route (try (ui-store/route (str "/" rel)) (catch Exception _ nil))]
                     (boolean (and route (not (contains? #{"show-home" "show-page"} (:command route)))))))]
    (cond
      (= path "/api/session")
      (respond-json 200 {"auth" true "signed_in" false "ops" ["read"]
                         "share" {"root" (first pages) "pages" (count pages)}})
      (= path "/api/models") (respond-json 200 {"default" "" "models" []})
      (= path "/api/plugins") (respond-json 200 {"plugins" []})
      ;; the viewer's queries, over the shared pages only (lexical: a share can't embed)
      ;; (in the share's own index: its statistics are the share's, as its mirror's are)
      (= path "/api/search") (web-search request {:may-read? (set pages) :may-embed? false
                                                  :index (share/scoped-search-index pages)})
      (= path "/api/graph") (web-graph request (shares-graph pages) (set pages)
                                       (share/scoped-search-index pages))
      (str/starts-with? path "/api/") (respond-json 403 {"error" "not available in a shared view"})
      (or (some #{".."} parts) (some #(str/starts-with? % ".") parts)) not-found

      (share/scoped-data pages rel)
      (let [{:keys [body type modified]} (share/scoped-data pages rel)]
        {:status 200
         :headers {"Content-Type" type
                   "Last-Modified" (.format http-date (ZonedDateTime/ofInstant (Instant/ofEpochMilli modified) ZoneOffset/UTC))}
         :body body})

      ;; the file of a page it covers, or what its graph says of it, at the page's own
      ;; address — as everywhere (wiki.forms), by the share's token
      (and (some #{rel} pages) (not= :page (form-of rel request may-read?)))
      (another-form rel request may-read? (constantly small) base)
      ;; the file of what it does not cover is not there, nor told from what is not
      (and (= "true" (query-param request "source")) (nss/spa-path? rel)) not-found
      ;; …and a raw file's by the path a framed document's links have
      (some-> (raw-spelled rel) may-read?) (or (file-form (raw-spelled rel) request) not-found)
      ;; (a share reads none of what asks an operation of its own: wiki.restricted)
      (= rel "namespaces.json") (respond-json 200 (namespaces-for (constantly false)))
      (= rel "ui.json") {:status 200 :headers {"Content-Type" "application/json; charset=utf-8"}
                         :body (share-ui-json)}
      ;; any other knowledge-base file is outside the share, whatever it is; an address
      ;; of the viewer's there is answered as any the share does not cover (below)
      (.exists (nss/file (first parts))) (if (and (nss/spa-path? rel) (not (.isFile (nss/file rel))))
                                           (shell true "index")
                                           not-found)
      (and (not= rel "") (viewer-file rel request)) (viewer-file rel request)
      ;; what a command of the browser's shows: the frame, as the share's index
      ;; arrives — which is what the share's mirror answers such an address with
      (and (nss/spa-path? rel) (command? rel)) (shell true "index")
      ;; a page it covers, drawn; any other address, the frame as the share's index
      ;; arrives — as its mirror answers an address not in its sitemap, so the two say
      ;; the same, and nothing of what the share does not cover (facts#4742a609)
      (nss/spa-path? rel) (if (or (= rel "index") (some #{rel} pages)) (shell true) (shell true "index"))
      :else not-found)))))

(defn- themed-rels
  "The paths of every file the themes have (wiki.plugin/assets!), as the viewer serves them."
  []
  (for [^File dir (plugin/asset-dirs)
        :when (.isDirectory dir)
        :let [root (.toPath dir)]
        ^File f (file-seq dir)
        :when (.isFile f)
        :let [rel (str/replace (str (.relativize root (.toPath f))) File/separator "/")]
        :when (not (some (fn [part] (str/starts-with? part ".")) (str/split rel #"/")))]
    rel))

(declare own-viewer-rels)

(defn- viewer-rels
  "Every file the viewer is served with, by its path: the viewer's own and the
  themes' (a share is given them all)."
  []
  (sort (distinct (concat (own-viewer-rels) (themed-rels) [generated-stylesheet]))))

(defn- own-viewer-rels
  "Every viewer file's path, relative to the viewer: from its directory, or from
  the jar's viewer/ entries."
  []
  (if-let [dir @viewer-dir]
    (let [root (.toPath (io/file dir))]
      (->> (file-seq (io/file dir))
           (filter #(.isFile ^File %))
           (map #(str/replace (str (.relativize root (.toPath ^File %))) File/separator "/"))
           (remove #(some (fn [part] (str/starts-with? part ".")) (str/split % #"/")))
           sort))
    (when-let [url (io/resource "viewer/index.html")]
      (let [conn (.openConnection url)]
        (when (instance? JarURLConnection conn)
          (->> (enumeration-seq (.entries (.getJarFile ^JarURLConnection conn)))
               (map #(.getName ^java.util.jar.JarEntry %))
               (filter #(and (str/starts-with? % "viewer/") (not (str/ends-with? % "/"))))
               (map #(subs % (count "viewer/")))
               sort))))))

(defn- body-bytes
  "A response body's bytes (string, file or stream), or nil."
  ^bytes [body]
  (cond (string? body) (.getBytes ^String body StandardCharsets/UTF_8)
        (instance? File body) (Files/readAllBytes (.toPath ^File body))
        (instance? InputStream body) (with-open [in ^InputStream body] (.readAllBytes in))
        :else nil))

(defn- sha256-hex [^bytes bs]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") bs))))

(defn- share-sitemap
  "GET /s/<name>/api/sitemap: everything the share serves, for the share edge
  mirror (wiki page share-edge-mirror) to pull -> {generation mode root before
  pages scripts entries: [{path sha256 type size file}]}. Each entry is hashed from the very
  response `get-path` gives for it, so what the Worker fetches matches. Each
  covered page has an entry at its own address — the shell with the page drawn —
  and `index`, the shell with the share's index, serves every other viewer route.
  `generation` changes exactly when something the share serves does."
  [token pages scripts get-path]
  (let [mode  (share/mode token pages)
        paths (if (= mode "page")
                [""]
                ;; each covered page's own address: the viewer's shell with the page
                ;; drawn in it, which the mirror serves as it is (a page nobody may
                ;; draw falls back on `index`, the shell with the share's index)
                (distinct (concat pages
                                  ;; …its file, at the same address (wiki.forms), and a raw
                                  ;; file's by its path too: what a framed document links to
                                  (map forms/file-address (filter ref-file pages))
                                  (filter raw-spelled (keep share/rel-of pages))
                                  ["index" "namespaces.json" "catalog.json" "backlinks.json" "index.md"
                                   "graph.json" "search.json" "neighbours.json" "ui.json"]
                                  (viewer-rels))))
        entries (vec (for [p paths
                           :let [resp (get-path p)]
                           :when (= 200 (:status resp))
                           :let [bs (body-bytes (:body resp))]
                           :when bs]
                       (cond-> {"path" p "sha256" (sha256-hex bs) "size" (alength bs)
                                "type" (or (get-in resp [:headers "Content-Type"]) "application/octet-stream")}
                         ;; a file of the knowledge base, not the viewer's: the mirror
                         ;; answers it as one (wiki.headers/file)
                         (or (second (forms/split-address p)) (raw-spelled p)) (assoc "file" true))))
        before (some #(second (re-matches #"before\s+(.*)" %)) (:caveats (cap/decode token)))
        ;; (`scripts`: the hashes of the frame's own inline scripts under this share,
        ;; which the mirror allows a page it keeps — and no other inline script)
        head   {"mode" mode "root" (first pages) "before" before "pages" (count pages)
                "scripts" scripts}]
    (respond-json 200 (assoc head
                             "generation" (sha256-hex (.getBytes (json/write-str [head entries]) StandardCharsets/UTF_8))
                             "entries" entries))))

(defn- share-state
  "A fingerprint of everything a share's sitemap is made from, cheap to take
  (file times and sizes; nothing is read or drawn): the token, the address the
  share is asked at (a page's shell names it), the graph snapshot, the covered
  pages' files and summaries, the viewer's files, the UIs that draw a page, and
  the corpus-wide files a share is cut from. While it is the same the sitemap is
  the same."
  [token pages host]
  (let [stat  (fn [^File f] [(.getPath f) (.lastModified f) (.length f)])
        under (fn [& parts] (->> (file-seq (apply nss/file parts)) (filter #(.isFile ^File %)) (map stat) sort))]
    (sha256-hex
     (.getBytes
      (pr-str [token host (graph-version)
               (for [rel (keep share/rel-of pages)] (stat (nss/file rel)))
               (for [p pages :when (summaries/wiki-ref? p)] (stat (nss/file summaries/dir (str p ".json"))))
               (nss/all-json) ; (made, not a file: wiki.namespaces)
               (for [rel ["index.md" "search-index.json" "graph/db.json"]] (stat (nss/file rel)))
               (under "ui")
               (if-let [dir @viewer-dir]
                 (for [rel (viewer-rels)]
                   (stat (or (themed-file rel)
                             (io/file dir rel))))
                 (str (io/resource "viewer/index.html")))])
      StandardCharsets/UTF_8))))

(def ^:private sitemaps
  "The last sitemap made for each share: {name {:state fingerprint :response
  :host (the address it was asked at)}}.
  (Not kept across a reload of this code, which may draw a page differently.)"
  (atom {}))

(defn- cached-sitemap
  "A share's sitemap, made once for each state of what it is made from, with its
  generation as an ETag: a request that already has that generation (the edge
  mirror's, If-None-Match) is answered 304, with nothing drawn or sent."
  [name token pages request make]
  (let [state (share-state token pages (get-in request [:headers "host"]))
        resp  (or (let [kept (get @sitemaps name)] (when (= state (:state kept)) (:response kept)))
                  (let [made (make)
                        etag (str "\"" (get (json/read-str (:body made)) "generation") "\"")
                        made (assoc-in made [:headers "ETag"] etag)]
                    (swap! sitemaps assoc name {:state state :response made
                                                :host (get-in request [:headers "host"])})
                    made))
        etag  (get-in resp [:headers "ETag"])]
    (if (some #{etag "*"} (map str/trim (str/split (str (get-in request [:headers "if-none-match"])) #",")))
      {:status 304 :headers {"ETag" etag}}
      resp)))

(declare share-get shell-script-hashes)

(defn- share-generation
  "The generation of a share's sitemap as the edge mirror would be answered it
  now — what a notification carries, so the mirror can tell an unchanged share
  without asking — or nil when that cannot be said. A sitemap names the address
  it is asked at, so it is made for the address the mirror last asked at (else
  the share listener's public one); made once per state of the share, like any."
  [name]
  (when-let [host (or (:host (get @sitemaps name))
                      (let [f (nss/file ".wiki-share-base")]
                        (when (.exists f)
                          (some-> (re-find #"^https?://([^/]+)" (str/trim (slurp f))) second))))]
    (let [resp (share-get name "api/sitemap" {:request-method :get :uri (str "/s/" name "/api/sitemap")
                                              :headers {"host" host} :share-only true})]
      (when (= 200 (:status resp))
        (some-> (get-in resp [:headers "ETag"]) (str/replace "\"" ""))))))

(def ^:private no-share
  "What a name that is no live share is answered: not found, as anything else that
  is not there — marked, so that the miss can be counted (`limited-share-get`)."
  (with-meta not-found {::no-share true}))

(defonce ^{:private true
           :doc "The header this server was told its proxy puts a visitor's address in
  (lower case), or nil: `start!` sets it (wiki.share-limit/source)."}
  share-proxy
  (atom nil))

(defn- share-get
  "GET /s/<name>[/<rest>]. The name is the permission, and stays in the address
  of everything the share serves, so each share is a site of its own:
    /s/<name>/         a share of one page: that page, as a plain document;
                       a sub-wiki: on to its first page
    /s/<name>/<rest>   a sub-wiki: its viewer, pages and cut-down data
  An unknown, expired or revoked name is simply not found."
  [name rest request]
  (let [token (share/token-for name)
        pages (some-> token share/scope)
        base  (str "/s/" name)
        sealed (fn [resp] (-> resp
                              (assoc-in [:headers "Referrer-Policy"] "no-referrer")
                              (assoc-in [:headers "X-Robots-Tag"] "noindex, nofollow")))]
    (cond
      (empty? pages) no-share
      (nil? rest) {:status 302 :headers {"Location" (str base "/")}}
      (= rest "api/sitemap")
      ;; each path fetched as a plain visitor would (no conditional headers)
      (let [plain (select-keys request [:request-method :uri :headers :share-only :remote-addr])
            plain (update plain :headers select-keys ["host"])]
        (cached-sitemap name token pages request
                        #(share-sitemap token pages (shell-script-hashes base)
                                        (fn [path]
                                          (let [[path file?] (forms/split-address path)]
                                            (share-get name path (cond-> plain file? (assoc :query-string (subs forms/source-query 1)))))))))
      (= "page" (share/mode token pages))
      (if (= rest "")
        (sealed {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"}
                 :body (share/page-html (first pages))})
        not-found)
      (= rest "") {:status 302
                   :headers {"Location" (str base "/" (str/join "/" (map routes/component
                                                                         (str/split (first pages) #"/"))))}}
      :else (sealed (scoped-get (str "/" rest) request pages base
                                ;; the token is the only authority a share has
                                (let [t (cap/decode token)]
                                  (fn [ref]
                                    (let [ref (text/strip (str ref))]
                                      (cap/permits? t {:op "read" :ref ref
                                                       :ns (:name (first (nss/split-ref ref)))})))))))))

(defn- limited-share-get
  "`share-get`, behind the limit on guessing names (wiki.share-limit): a source that
  has missed too often is answered 429 — the same for every name, none looked up —
  until its time is up, except at a share it had opened; a miss is counted, a
  live share noted."
  [name rest request]
  (let [src (share-limit/source (:remote-addr request) (:headers request) @share-proxy)
        now (System/currentTimeMillis)]
    (if-let [wait (share-limit/refused src name now)]
      {:status 429
       :headers {"Content-Type" "text/plain; charset=utf-8" "Retry-After" (str wait)}
       :body "Too many requests\n"}
      (let [resp (share-get name rest request)]
        (if (::no-share (meta resp))
          (share-limit/miss! src now)
          (share-limit/hit! src name now))
        resp))))

(defn- gate-context
  "What a row's operation is asked with (wiki.access: :ctx), from the address and the body."
  [row path req]
  (let [c (:ctx row)]
    (case c
      :model       {:model (or (not-empty (str (get req "model" ""))) (get (models/load-models) "default" ""))}
      :model-named {:model (str (get req "model" ""))}
      :ns-of-ref   {:ns (:name (first (nss/split-ref (str (get req "ref" "")))))}
      :spend       {:spend true}
      (when-let [ns (access/read-ns row path)] {:ns ns}))))

(defn- gate!
  "Ask a row of the policy (wiki.access/routes) of the request, or throw 401/403: its
  operation with its context, then that it may read the whole graph where the row says
  the route does. What else a row asks (:then) the route asks as it reads."
  [request row path req]
  (when-let [op (:needs row)]
    (authorize! request op (gate-context row path req)))
  (when (and (some #{:whole-graph} (:then row)) (not (:may-graph? (read-authority request))))
    (refuse 403 "this capability does not allow reading the whole graph")))

(defn- handle-get [path request]
  (try
    (let [row (access/route :get path)]
      (cond
        ;; a share link carries its own permission; nothing else is consulted
        (= "share" (:id row))
        (let [[_ name rest] (re-matches #"/s/([^/]+)(?:/(.*))?" path)]
          (limited-share-get name rest request))
        (:share-only request) not-found
        row (do (gate! request row path nil)
                (handle-get* path request))
        ;; no row by its text: a file of the viewer's, a file a ref designates, a page —
        ;; or nothing
        :else (static-get path request)))
    (catch clojure.lang.ExceptionInfo exc
      (if-let [status (:status (ex-data exc))]
        (respond-json status {"error" (ex-message exc)})
        (throw exc)))))

(defn- authorize-change!
  "Allow the request to change the object `scope`, or throw 403: the `change`
  operation, asked only of the request's token narrowed to that object."
  [request scope]
  (let [token (presented-token request)]
    (when (and (:enabled @auth)
               (not (if token
                      (cap/scoped? token "change" scope {:ns (:name (first (nss/split-ref scope)))
                                                         :endpoint (request-endpoint request)})
                      (contains? (anonymous-ops request) "change"))))
      (refuse 403 "this needs the 'change' capability on " scope))))

(defn- plan-authority
  "(fn [caveats]) -> (fn [act ref]): what a world's plan is applied under from a page —
  the request's own token narrowed by the plan's caveats (wiki.frame-write/caveats; an
  attenuation, so it can allow nothing the request's token does not), or, where the
  request carries none (the server run without capabilities, or one whose anonymous
  visitor may apply), a token minted with the root secret carrying them alone. Every
  act is then asked of that token (wiki.cap/acts), as the request says of itself."
  [request]
  (fn [cvs]
    (cap/acts (if-let [t (presented-token request)] (cap/attenuate t cvs) (cap/mint cvs))
              {:endpoint (request-endpoint request)})))

(def ^:private checkout-writes
  "The routes by which a person writes the checkout: one of them at a time in its lane
  (`write-lane`), and each, sent with an id, applied at most once (`write-id`). Not
  here: what answers with a secret (a share's link, a list's, a pairing), which no
  record may keep, and an upload's files, which are only staged."
  (into #{"/api/change" "/api/ui-save" "/api/ingest"} (concat write-endpoints (keys moves))))

(defn- write-lane
  "The lane a write of the checkout is done in (wiki.writes/excluding). One that only
  writes files is in the checkout's, one at a time. One that commits to git — a page
  refined (two commits), an upload filed (its files hashed) — can take seconds, and is
  in a lane of its own: it waits for its own kind and holds up no other write."
  [path]
  (if (#{"/api/file-answer" "/api/ingest"} path) (subs path (count "/api/")) writes/lane))

(def ^:private whole-writes
  "The writes of the checkout kept whole wherever the server stops though they are sent
  with no id (wiki.writes/whole!): those that take long, or that no client sends with one."
  #{"/api/file-answer" "/api/ingest" "/api/ui-save"})

(defn- write-id
  "The id a write was sent with (the Write-Id header: a native app's outbox,
  wiki.writes), or nil: of a POST to one of `checkout-writes` and of no other request."
  [path request]
  (when (and (= :post (:request-method request)) (checkout-writes path))
    (get-in request [:headers writes/id-header])))

(defn- handle-post* [path request]
  (try
    ;; the share listener and share sessions read; they never write, sign in or spend
    ;; (asked before the body is read at all)
    (when (or (:share-only request) (str/starts-with? path "/s/"))
      (refuse 403 "not available in a shared view"))
    (let [upload? (= path "/api/ingest-file") ; its body is a file, not JSON
          body (when-not upload? (some-> (:body request) slurp))
          req  (if (seq body)
                 ;; (a body that is not JSON is refused, in the words it always was)
                 (try (json/read-str body) (catch Exception e (refuse 400 (or (ex-message e) (str e)))))
                 {})]
      ;; the policy's row (wiki.access): an address without one is refused, and nothing
      ;; is done for a request its row does not allow
      (let [row (or (access/route :post path) (refuse 404 "unknown endpoint"))]
        (gate! request row path req))
      (cond
        ;; sign in: trade a token for a session cookie
        (= path "/api/session")
        (let [token (str (get req "token" ""))
              t (cap/decode token)]
          ;; a token that no longer holds — expired, revoked, forged, none of this
          ;; server's — is given no session: what a cookie is refused (`presented-token`)
          ;; is refused before it is made one
          (if (and t (cap/authentic? t) (unexpired? t))
            (assoc-in (respond-json 200 {"signed_in" true "ops" (cap/allowed-ops (:caveats t))})
                      [:headers "Set-Cookie"] (session-cookie request token 31536000))
            (respond-json 401 {"error" "invalid or revoked capability token"})))
        ;; an upload for ingest: each file is staged, then the batch is filed in
        ;; raw/, committed and queued
        upload?
        (respond-json 200 (ingest/stage! (query-param request "batch") (query-param request "file")
                                         (:body request)))
        ;; cleanup after a world was applied, in the background (embeddings take
        ;; minutes); the server lays over the store, never applies it
        (= path "/api/frame-cleanup")
        (respond-json 200 ((requiring-resolve 'wiki.frame-cleanup/start!) (str (get req "world" ""))
                           {:dry-run? (true? (get req "dry_run")) :fact (not-empty (str (get req "fact" ""))) :apply? false}))
        ;; a cleanup's steps as Server-Sent Events, each as it comes, then its end (ticket:691155aa)
        (= path "/api/frame-cleanup-events")
        (let [world (str (get req "world" ""))
              after (let [a (get req "after")] (if (integer? a) a 0))]
          (if-not ((requiring-resolve 'wiki.frame-cleanup/job) world)
            (respond-json 404 {"error" (str "no cleanup of " world " has run here")})
            (sse request (fn [frame!] ((requiring-resolve 'wiki.frame-cleanup/follow) world after frame!)))))
        (= path "/api/rebuild-events") (rebuild-sse request)
        ;; the client's one stream of the sources its views follow (co.fwoar.moldable.progress)
        (contains? #{"/api/follow" "/api/follow/subscribe" "/api/follow/unsubscribe"} path)
        (follow-route request path req)
        (= path "/api/frame-cleanup-status")
        (respond-json 200 (or ((requiring-resolve 'wiki.frame-cleanup/job) (str (get req "world" "")))
                              {"world" (str (get req "world" "")) "status" "none" "steps" []}))
        ;; an upload filed in raw/ wakes its ingest (ticket:251c2ca3, facts#52e15fc6): with a
        ;; model named (the upload page's picker: none is chosen for it), a run of the
        ;; frame harness takes the upload and goes up to the plan's approval, no further
        ;; (facts#2615f5f4); without one it waits in the queue as before
        (= path "/api/ingest")
        (let [model (text/strip (str (get req "model" "")))
              ;; (filed naming its model: until the run begins it is starting, and wakes
              ;; no watcher — a session is never woken for what a run is about to take)
              out   (ingest/file! {:batch (str (get req "batch" "")) :name (get req "name")
                                   :note (get req "note") :model model})]
          (respond-json
           200
           (writes/later!
            out "ingest-begun" {"id" (get out "id") "model" model}
            (fn [_ out]
              (reindex!)
              (if (= "" model)
                out
                ;; (the upload stands whatever: a run that may not begin says why, on the
                ;; upload, and it is filed again)
                (let [run (try (authorize! request "ask" {:model model})
                               (json/read-str (:body (run-task! request {"item" (get out "id") "model" model})))
                               (catch clojure.lang.ExceptionInfo e {"error" (ex-message e)}))]
                  (when-let [why (get run "error")]
                    (ingest/not-begun! (get out "id") why)
                    (reindex!))
                  (assoc out "run" run)))))))
        ;; a device pairs: the pairing token (allowed above) is spent, and the device's
        ;; own token, bound to its endpoint, goes into the registry — never to it
        (= path "/api/pair")
        (respond-json 200 (devices/pair! (presented-token request) (request-endpoint request) (get req "name")))
        (= path "/api/ask") (ask-sse request req)
        (= path "/api/run-task") (run-task! request req)
        (= path "/api/frame-retry") (frame-retry! request req)
        (= path "/api/frame-resume") (frame-resume! request req)
        (= path "/api/task-run-events") (task-run-sse request req)
        ;; a UI's pane tree in a state too long for an address (an answer to draw)
        (= path "/api/ui-panes")
        (ui-drawing request (str (get req "name" "")) (let [v (get req "state")] (if (map? v) v {})) true
                    ;; the panes the port holds ({uid token}): left out of the answer
                    (let [k (get req "known")] (when (map? k) k)))
        ;; incremental output-record redraw for unchanged subtrees matching client's known tokens
        (= path "/api/ui-records")
        (ui-drawing request (str (get req "name" ""))
                    (let [v (get req "state")] (if (map? v) v {}))
                    :records
                    (let [k (get req "known")] (if (map? k) k {})))
        (= path "/mcp") (mcp request req)
        (= path "/api/embed-query") (respond-json 200 (embed-query req))
        ;; sharing from the viewer: what a link would cover, then the link itself
        (= path "/api/share-preview")
        (respond-json 200 (share/preview (str (get req "ref" "")) (as-int (get req "depth") 0)))
        (= path "/api/share")
        (let [made (share/create! {:ref (str (get req "ref" "")) :mode (get req "mode")
                                   :depth (as-int (get req "depth") 0)
                                   :pages (seq (filter string? (get req "pages")))
                                   :without (filter string? (get req "without"))
                                   :expires (get req "expires") :note (get req "note")})]
          (edge/notify-async! (get made "name") "sync")
          (respond-json 200 made))
        ;; the owner's shared lists, from the UI's command shared-list: done as `wiki list`
        ;; does it; what it refuses (a Worker that cannot be reached, a list closed) is said
        ;; as an error. A link's address is in this answer only, to be shown once
        (= path "/api/list")
        (try
          (respond-json 200 (lists/act! (str (get req "op" "")) (str (get req "object" ""))
                                        (vec (filter string? (get req "values")))))
          (catch clojure.lang.ExceptionInfo e
            (if (:wiki/error (ex-data e)) (respond-json 409 {"error" (ex-message e)}) (throw e)))
          (finally (reindex!)))
        ;; one view of an object, apart from its UI: its data, for the asker to draw
        (= path "/api/ui-view") (ui-view request req)
        ;; pages' texts in bulk, for a port that draws from its copy (fetched ahead)
        (= path "/api/texts") (respond-json 200 (texts-asked (:may-read? (read-authority request)) req))
        ;; the nodes of the tree of a copy's graph a walk asks for (wiki.sync): of the
        ;; trees made for what this token reads, and no other
        (= path "/api/sync-nodes")
        (if-not (:may-graph? (read-authority request))
          (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
          (graph-sync/nodes (graph-cut request) req))
        ;; which of a UI's tested translators apply to the objects on the page: a
        ;; read (queries over the whole graph), posted because the list is long
        (= path "/api/ui-applicable")
        (let [{:keys [may-graph? may-read?]} (read-authority request)]
          (if-not may-graph?
            (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
            (if-let [out (ui-store/applicable (whole-graph request) (str (get req "name" "")) (str (get req "source" ""))
                                              (filter string? (get req "objects")) (search/grant may-read?)
                                              (let [st (get req "state")] (when (map? st) st)))]
              (respond-json 200 out)
              (respond-json 404 {"error" "no such UI"}))))
        ;; what the graph says of one entity, for the designer's digging toward a
        ;; query: a read of the graph
        (= path "/api/ui-attributes")
        (let [{:keys [may-graph?]} (read-authority request)]
          (if-not may-graph?
            (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
            (if-let [out (ui-store/attributes (whole-graph request) (str (get req "ref" "")))]
              (respond-json 200 out)
              (respond-json 404 {"error" (str "nothing called " (get req "ref" ""))}))))
        ;; the designer's working copy: commands applied and the result drawn, nothing
        ;; saved — a read of the graph, like drawing a UI
        (= path "/api/ui-draft")
        (let [{:keys [may-graph? may-read?]} (read-authority request)]
          (if-not may-graph?
            (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
            (respond-json 200 (ui-store/draft (whole-graph request) (str (get req "source" ""))
                                              (filter sequential? (get req "commands"))
                                              (let [st (get req "state")] (if (map? st) st {}))
                                              (search/grant may-read?)
                                              ;; form: panes — from a port that draws natively
                                              (when (= "panes" (get req "form")) :panes)))))
        ;; a model's proposal for the working copy: `ask` (checked above, for the model
        ;; named) to spend on it, and a read of the graph to draw it
        (= path "/api/ui-prompt")
        (let [{:keys [may-graph? may-read?]} (read-authority request)]
          (if-not may-graph?
            (respond-json 403 {"error" "this capability does not allow reading the whole graph"})
            (respond-json 200 (ui-store/prompt (whole-graph request) (str (get req "source" ""))
                                               {:request  (str (get req "prompt" ""))
                                                :selected (let [p (get req "selected")] (when (sequential? p) (vec p)))
                                                :model    (not-empty (str (get req "model" "")))
                                                :state    (let [st (get req "state")] (if (map? st) st {}))
                                                :history  (get req "history")}
                                               (search/grant may-read?)))))
        ;; a model's account of what a view's query finds (`ask`, checked above)
        (= path "/api/ui-explain")
        (respond-json 200 {"text" ((requiring-resolve 'wiki.ui-prompt/explain)
                                   (str (get req "query" "")) (str (get req "inputs" ""))
                                   (not-empty (str (get req "model" ""))))})
        (= path "/api/ui-save")
        ;; (the UIs are in the graph, which the list of them is drawn from: a document
        ;; saved is a graph to build again)
        (let [name (str (get req "name" ""))
              _    (writes/step! (ui-store/saved-file name))
              out  (ui-store/save! name (str (get req "source" "")))]
          (reindex-unawaited!)
          (respond-json 200 out))
        ;; one attribute of the object a view presents, from the value the view saw to
        ;; another (co.fwoar.moldable.change). The request's token is narrowed to the
        ;; object its scope header names before it is asked anything, and a change
        ;; with no scope is refused; nothing waits for the graph (`rebuilding?`).
        (= path "/api/change")
        (let [scope (change/scope request)]
          (when-not scope
            (refuse 400 "a change names the object it is scoped to (the " change/scope-header " header)"))
          (authorize-change! request scope)
          ;; a change is compared with what the object holds, and says what it holds
          ;; where they differ: so it is compared in the graph the request reads
          ;; (`graph-of`; every page of it — the token is asked narrowed to the object,
          ;; above), and a sensitive attribute is changed only under the operation that
          ;; reads it — else what it held would be told, or written over unseen
          (let [snap (graph-of request (present-snapshot) true)
                attr (let [a (str/trim (str (get req "attr" "")))] (if (str/starts-with? a ":") a (str ":" a)))
                _    (when (and (true? (get-in (:schema snap) [attr ":graph/sensitive"]))
                                (not (permitted? request restricted/sensitive nil)))
                       (refuse 403 "a change of " attr " needs the '" restricted/sensitive "' capability: the schema marks it sensitive"))
                ;; compared with what the object's writer holds now, where it can say
                ;; (wiki.change/held): the graph is as last built, and a change that
                ;; follows another at once would meet the value before it
                out  (change/change! (:db snap) (:schema snap) :node/ref scope req
                                     #(wiki-change/write! % "the operator")
                                     #(wiki-change/held scope %))]
            (reindex!)
            (respond-json 200 out)))
        ;; a ticket started, done or dropped, a review item resolved: the object is the
        ;; request's `object`, and the token is asked narrowed to it (a scope header,
        ;; where one is sent, must name the same object); nothing waits for the graph
        ;; (`rebuilding?`): the board is drawn again when the rebuild lands
        (moves path)
        (let [[kind move!] (moves path)
              object (str/trim (str (get req "object" "")))
              scope  (change/scope request)]
          (when-not (str/starts-with? object (str kind ":"))
            (refuse 400 "this moves a " kind ": {\"object\": \"" kind ":<id>\", \"text\": …}"))
          (when (and scope (not= scope object))
            (refuse 400 "the request is scoped to " scope ", not " object))
          (authorize-change! request object)
          (let [e (move! object (str (get req "text" "")))]
            (reindex!)
            (respond-json 200 {"ref" (get e ":node/ref")
                               "status" (get e (str ":" kind "/status"))})))
        ;; the apply view's Check and Apply (wiki.frame-write/check!, apply-recorded!):
        ;; over the graph as it is; nothing waits for the rebuild that follows
        (#{"/api/frame-check" "/api/frame-apply"} path)
        (let [world (str/trim (str (get req "world" "")))
              db    (or (acted-on) (refuse 503 "the graph is not built yet"))]
          (when-not (str/starts-with? world "frame:")
            (refuse 400 "this checks or applies a world: {\"world\": \"frame:task-<id>/<stem>\"}"))
          (let [out (if (= path "/api/frame-check")
                      (frame-write/check! db world)
                      (frame-write/apply-recorded! db world (plan-authority request)))
                ;; an apply wakes the run's cleanup: the approval is the only click (ticket:99c6f1c2)
                job (when (= path "/api/frame-apply")
                      ((requiring-resolve 'wiki.frame-cleanup/after-apply!) world out))]
            (reindex!)
            (respond-json 200 (cond-> out job (assoc "cleanup" job)))))
        (write-endpoints path) (respond-json 200 (write-endpoint path req))
        :else (respond-json 404 {"error" "unknown endpoint"})))
    (catch Exception exc ; a conflict (409) says so; everything else is a bad request
      (let [data (ex-data exc)]
        (respond-json (or (:status data)
                          ;; — but a write sent with an id that failed, where nothing
                          ;; refused it (a full disk), is not told it was refused: it is
                          ;; told nothing of its outcome (500), and is sent again
                          (if (and (write-id path request) (not (or (:wiki/error data) (:moldable/error data))))
                            500
                            400))
                      ;; a conflict says what is held now, where what refused knows it
                      (cond-> {"error" (or (ex-message exc) (str exc))}
                        (and (= 409 (:status data)) (contains? data :current))
                        (assoc "current" (:current data))))))))

(defn- device-pairing
  "What a request from the Iroh endpoint is authorized by: the device's token, and
  what names the pairing the token is of (its id: held with the request while it is
  handled, never written anywhere), or nil for an endpoint not paired."
  [endpoint]
  (when-let [t (devices/token endpoint)]
    {:token t :pairing (:id (cap/decode t))}))

(defn- pairing-of
  "The name of the pairing a token is of, from the token's identifier (`pairing-name`)."
  [token-id]
  (subs (sha256-hex (.getBytes (str "wiki pairing " token-id) "UTF-8")) 0 16))

(defn- pairing-name
  "The name of the pairing in force for a request, or nil where there is none: what a
  device is told with every answer and names on what it writes (the `Write-Pairing`
  header), so that a write made under a pairing the device no longer has is known for
  one however late it arrives. Of a request over Iroh it is the endpoint's token's, of
  any other the token's it carries, where that stands: a digest of the token's
  identifier, cut short — the same for as long as the pairing stands, another once
  the device is removed and paired again or given other operations (a new token), and
  it does not say the token, its identifier or the endpoint. (A token is revoked by
  its identifier, so whether a named pairing still stands can be asked of the name
  alone: `pairing-stands?`.) Made when asked. It is kept only in the journal of a
  write being applied (wiki.writes: local state, gone when the write is settled);
  never in what is committed, the record, a log or the trace."
  [request]
  (when-let [token (if-let [endpoint (request-endpoint request)]
                     (devices/token endpoint)
                     (when-let [t (presented-token request)]
                       (when (some-> (cap/decode t) cap/authentic?) t)))]
    (some-> (cap/decode token) :id pairing-of)))

(defn- pairing-stands?
  "Does the pairing of this name still stand — is its token not revoked? What a write
  the server had begun when it stopped is asked before it is finished (wiki.writes):
  a device removed, or paired again, while the server was down has nothing applied
  afterwards."
  [pairing]
  (not-any? #(= pairing (pairing-of %)) (cap/revoked)))

(writes/standing! pairing-stands?)

(defn- pairing-refusal
  "nil where the authority a request came under still stands — the token it carries is
  authentic and not revoked (with none it came as the anonymous visitor); the pairing
  it names (`Write-Pairing`) is the one in force, and where one is in force it names
  one; and, of a request over Iroh, the pairing the endpoint has now is the one it had
  when the request arrived — else the refusal (401). What a write sent with an id is
  asked first, when its turn has come: a device revoked while its write waited is
  refused, also where it was paired again meanwhile, and nothing is looked up for it.
  (One that names no pairing may have been made under any: every answer names the one
  in force, so whoever sends it can ask first and name it.)"
  [request]
  (when (:enabled @auth)
    (cond
      (when-let [token (presented-token request)] (not (some-> (cap/decode token) cap/authentic?)))
      (respond-json 401 {"error" "invalid or revoked capability token"})
      (when-let [named (get-in request [:headers "write-pairing"])] (not= named (pairing-name request)))
      (respond-json 401 {"error" "this was written under a pairing this device no longer has"})
      (and (not (get-in request [:headers "write-pairing"])) (pairing-name request))
      (respond-json 401 {"error" "a write sent with an id names the pairing it was made under (Write-Pairing)"})
      (and (contains? request :co.fwoar.moldable/pairing)
           (not= (:co.fwoar.moldable/pairing request) (:pairing (device-pairing (request-endpoint request)))))
      (respond-json 401 {"error" "this device was paired again since this was sent"}))))

(defn- beside-now
  "The answer to a page's save that conflicts, with what the page is now beside it —
  \"current\", its time, and \"currently\" {\"text\" \"materialized\"}, as it is opened for
  editing — for a request that may read it: what whoever saved it needs to settle the two,
  and to save over what is there. Read as the answer is given, and no part of what the
  write's record keeps of it. `sent` is the save's body."
  [request sent resp]
  (or (when (= 409 (:status resp))
        (try
          (let [ref  (str (get (json/read-str sent) "ref" ""))
                src  (when ((:may-read? (read-authority request)) ref) (edit/read-page-src ref))
                body (json/read-str (:body resp))]
            (when src
              (assoc resp :body (json/write-str (assoc body "current" (get src "mtime")
                                                       "currently" (select-keys src ["text" "materialized"]))))))
          (catch Exception _ nil)))
      resp))

(defn- warm-snapshot!
  "Read the graph's file, as it is after a rebuild, before a change's turn in its lane
  comes, not while it holds up the others: nothing of it is given to the request (that
  is `graph-of`'s, from `present-snapshot`)."
  []
  (try (web/load-snapshot) (catch Exception _ nil)))

(defn- handle-write
  "A POST, sent with `id` or with none. One that writes the checkout (`checkout-writes`)
  is done while no other of its lane is; sent with an id it is applied at most once,
  however often it is sent, and answered again with what it was answered the first time
  (wiki.writes/handle!: the authority it came under asked again, then the record, then the
  route — which asks its own authority as for any request — all in the one exclusion)."
  [path request id]
  (when (= path "/api/change") (warm-snapshot!))
  (cond
    (not (checkout-writes path)) (handle-post* path request)
    (nil? id)                    (if (whole-writes path)
                                   (writes/whole! (write-lane path) #(pairing-name request) #(handle-post* path request))
                                   (writes/plain! (write-lane path) #(handle-post* path request)))
    (not (writes/valid-id? id))  (respond-json 400 {"error" "a write's id is letters, digits, . _ : and -, at most 128"})
    :else (writes/handle! id (write-lane path) #(pairing-refusal request) #(pairing-name request)
                          #(handle-post* path request))))

(defn- handle-post [path request]
  (let [id      (write-id path request)
        ;; (a save's body is read twice: by the route, and to say what the page is now)
        saved   (when (= path "/api/save-page") (some-> (:body request) slurp))
        request (cond-> request saved (assoc :body (java.io.StringReader. saved)))
        resp    (handle-write path request id)]
    (cond->> resp saved (beside-now request saved))))

(defn- sha256-base64 [^String text]
  (.encodeToString (java.util.Base64/getEncoder)
                   (.digest (MessageDigest/getInstance "SHA-256") (.getBytes text StandardCharsets/UTF_8))))

(def ^:private shell-scripts
  "The viewer's own inline scripts' hashes, by the frame's text and a share's base:
  {[base version] [\"'sha256-…'\" …]} — those written in viewer/index.html (the import
  map) and what a share's frame begins with. A script a page's Markdown wrote is not
  among them: the frame is hashed before any page is drawn into it."
  (atom {}))

(defn- shell-script-hashes
  "The hashes of the frame's inline scripts as they are served: as written, or — under a
  share's `base` — as `rebase` rewrites them (the import map's addresses)."
  [base]
  (let [html (cond-> (str (viewer-text "index.html")) base (rebase base))
        k    [base (hash html)]]
    (or (get @shell-scripts k)
        (let [hashes (vec (distinct (for [[_ attrs body] (re-seq #"(?s)<script\b([^>]*)>(.*?)</script>" html)
                                          :when (and (not (re-find #"\bsrc=" attrs)) (seq body))]
                                      (str "'sha256-" (sha256-base64 body) "'"))))]
          (swap! shell-scripts #(assoc (if (> (count %) 32) {} %) k hashes))
          hashes))))

(defn- share-base-script
  "The script a share's frame begins with (`rebase`), as it is written there."
  [base]
  (str "window.WIKI_BASE = " (json/write-str base :escape-slash false) ";"))

(defn- guarded
  "A response with what tells a browser how far to trust it (wiki.headers/guard, which
  the share edge mirror answers by too): its type is never guessed (nosniff); a page of
  the viewer runs only the viewer's scripts and the frame's own inline ones, by their
  hashes (`shell-script-hashes`, under a share's base where the path is a share's); JSON
  and text run nothing. A response that says its own policy (an upload:
  `as-an-upload`) keeps it. While the viewer's script is being worked on (WIKI_UI_DEV:
  a watching compiler's output, which evaluates code and talks to the compiler) the
  viewer's policy is only reported, not enforced."
  [resp path]
  (let [type (get-in resp [:headers "Content-Type"])]
    (update resp :headers merge
            (headers/guard {:type    type
                            :policy  (get-in resp [:headers headers/csp])
                            :scripts (when (= "text/html" (headers/media-type type))
                                       (shell-script-hashes (second (re-matches #"(/s/[^/]+)(?:/.*)?" (str path)))))
                            :report-only? (boolean (ui-dev-dir))}))))

(defn- client-address
  "Behind a local proxy or tunnel the socket peer is always loopback, so the real
  client IP arrives in CF-Connecting-IP or X-Forwarded-For. Those are trusted only
  when the peer is loopback, so a direct connection can't spoof its logged address."
  [request]
  (let [peer (:remote-addr request)]
    (or (when (#{"127.0.0.1" "::1" "0:0:0:0:0:0:0:1"} peer)
          (or (some-> (get-in request [:headers "cf-connecting-ip"]) text/strip not-empty)
              (some-> (get-in request [:headers "x-forwarded-for"]) (str/split #",") first text/strip not-empty)))
        peer)))

(defn handler [request]
  (let [path  (decode (:uri request))
        rel   (-> path (str/replace #"^/+" "") (str/replace #"^s/[^/]+/" "")) ; a share's files cache as their own
        resp  (binding [;; what this session may do, for the command tables drawn for it: a
                        ;; command that names operations is enabled only where they are
                        ;; held (a share's reader is told its own, where it is served)
                        mui/*operations* (session-ops request)]
               (cond
                ;; over Iroh nothing is anonymous, and nothing is read but by a grant: a
                ;; request whose token does not allow `read` (an endpoint not paired, a
                ;; device not given it) is refused before anything is read or drawn —
                ;; only pairing is asked without a device's own token
                (and (request-endpoint request) (not= path "/api/pair") (not (permitted? request "read" nil)))
                (cond-> (respond-json 403 {"error" (if (presented-token request)
                                                     "this device is not given 'read' — pair it again with `wiki pair --allow read,…`"
                                                     "this device is not paired with this server")})
                  ;; (a write with an id, refused for want of authority: nothing looked up)
                  (write-id path request) (->> (writes/refused! (write-id path request))))
                :else
                (case (:request-method request)
                (:get :head) (handle-get path request)
                :post (handle-post path request)
                :delete (cond
                          (:share-only request) not-found ; no sessions on the share listener
                          (= path "/api/session") ; sign out
                          (assoc-in (respond-json 200 {"signed_in" false})
                                    [:headers "Set-Cookie"] (session-cookie request "" 0))
                          :else {:status 405})
                {:status 405})))
        ;; (spec/sync, CatchUp: a copy's request refused for want of authority)
        _     (when (and (map? resp) (#{401 403} (:status resp)))
                (case [(:request-method request) path]
                  [:get "/api/sync"]        (trace/emit! {:act "ServeAsk" :reply "refused"})
                  [:post "/api/sync-nodes"] (trace/emit! {:act "ServeWant" :reply "refused"})
                  nil))
        ;; a write sent with an id is told what became of it (Write-Outcome)
        resp  (cond-> resp (write-id path request) writes/marked)
        ;; and whoever has a pairing, with every answer, which it is (Write-Pairing)
        resp  (if-let [pairing (when (map? resp) (pairing-name request))]
                (assoc-in resp [:headers "Write-Pairing"] pairing)
                resp)
        resp  (if (and (map? resp) (:status resp) (not (:co.fwoar.moldable/stream resp)))
                (-> resp
                    (guarded path)
                    ;; no-transform: Cloudflare (the share tunnel) must deliver bytes
                    ;; as sent, without injecting its analytics beacon into HTML; the
                    ;; share edge mirror checks every file against its sitemap hash
                    (assoc-in [:headers "Cache-Control"] (if (revalidatable? rel) "no-cache, no-transform" "no-store, no-transform"))
                    (cond-> (= :head (:request-method request)) (assoc :body nil)))
                resp)]
    (binding [*out* *err*]
      (println (str (client-address request) " - - ["
                    (.format (DateTimeFormatter/ofPattern "dd/MMM/yyyy HH:mm:ss" java.util.Locale/US)
                             (ZonedDateTime/now))
                    "] \"" (str/upper-case (name (:request-method request))) " "
                    ;; a share link's token is its permission: keep it out of the log
                    (str/replace (:uri request) #"^/s/[^/]+" "/s/…") "\" "
                    (if (map? resp) (:status resp "-") "stream"))))
    resp))

(defn- init-viewer!
  "Choose where the viewer's files come from: `dir`, else <root>/viewer, else the
  copy that comes with the program, on its classpath — a directory where the
  program is run from its sources (the library's resources/viewer), which is
  then used as one; inside the jar otherwise."
  [dir]
  (let [local (nss/file "viewer")
        ;; the program's own copy, where the classpath has it as files
        own   (when-let [url (io/resource "viewer/index.html")]
                (when (= "file" (.getProtocol url))
                  (.getParentFile (io/file (.toURI url)))))]
    (reset! viewer-dir (cond dir (io/file dir)
                             (.isDirectory local) local
                             own own
                             :else nil))
    (when-not (or @viewer-dir (io/resource "viewer/index.html"))
      (throw (ex-info "no viewer files: pass --viewer DIR (this build has none bundled)" {:wiki/error true})))))

(defn- start-nrepl!
  "Start an nREPL server on localhost and record its port in ./.nrepl-port (where
  editors look), removed again on exit. -> the port."
  [port]
  (let [server (nrepl/start-server :bind "127.0.0.1" :port (or port 0))
        file   (io/file ".nrepl-port")]
    (spit file (str (:port server)))
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (fn [] (.delete file))))
    (:port server)))

(def ^:private tunnels
  "How to put a local port on the internet, and how to spot the public address
  in what the program prints."
  {"tailscale"   {:command (fn [port]
                             [(or (some #(when (.canExecute (io/file %)) %)
                                        ["/Applications/Tailscale.app/Contents/MacOS/Tailscale"])
                                  "tailscale")
                              "funnel" (str port)])
                  :address #"https://[A-Za-z0-9.-]+\.ts\.net"}
   "cloudflared" {:command (fn [port] ["cloudflared" "tunnel" "--url" (str "http://127.0.0.1:" port)])
                  :address #"https://[a-z0-9-]+\.trycloudflare\.com"}})

(defn- record-share-base!
  "Note the public address of the share listener where `wiki share` looks for it,
  until this server exits."
  [url]
  (let [f (nss/file ".wiki-share-base")]
    (spit f (str url "\n"))
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (fn [] (.delete f))))
    (println (str "share links are public at " url "/s/<name>/"))))

(defn- start-tunnel!
  "Run the tunnel program for the share port, stop it when this server stops,
  and record the public address once the program prints it. -> the Process, or nil."
  [kind port]
  (let [{:keys [command address]} (or (tunnels kind)
                                      (throw (ex-info (str "--share-tunnel: unknown '" kind "' (use tailscale or cloudflared)")
                                                      {:wiki/error true})))
        proc (try (.start (doto (ProcessBuilder. ^java.util.List (command port)) (.redirectErrorStream true)))
                  (catch java.io.IOException _
                    ;; the listener is still useful behind a tunnel run some other way
                    (binding [*out* *err*]
                      (println (str "--share-tunnel: cannot run " (first (command port))
                                    " — the share listener stays up on port " port
                                    "; point your own tunnel at it (and see --share-base)")))
                    nil))]
    (when proc
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (fn [] (.destroy proc))))
    (doto (Thread. ^Runnable
           (fn []
             (with-open [r (io/reader (.getInputStream proc))]
               (loop [found? false]
                 (if-let [line (.readLine ^java.io.BufferedReader r)]
                   (let [url (when-not found? (re-find address line))]
                     (when url (record-share-base! url))
                     (recur (boolean (or found? url))))
                   (binding [*out* *err*]
                     (println (str "share tunnel (" kind ") stopped"
                                   (when-not found? " before giving a public address — run it by hand to see why")))))))))
      (.setDaemon true)
      (.start))
    proc)))

(defn- start-iroh!
  "Serve the handler over Iroh as well (`serve --iroh`, the operator's to start, as
  any tunnel): an endpoint reachable through n0's relays and discovery, keyed by
  .wiki-iroh. A paired device's requests carry its token from the registry
  (wiki.devices); an endpoint not paired may only pair. -> {:id :ticket :stop}."
  []
  (when-not (:enabled @auth)
    (throw (ex-info "--iroh needs capabilities on: a device is given exactly its own token" {:wiki/error true})))
  (let [serve!  (or (requiring-resolve 'co.fwoar.moldable-native.iroh/serve!)
                    (throw (ex-info "--iroh needs co.fwoar/moldable-native on the classpath" {:wiki/error true})))
        new-key (requiring-resolve 'co.fwoar.moldable-native.iroh/secret-key)
        key     (devices/iroh-key new-key)
        id      ((requiring-resolve 'co.fwoar.moldable-native.iroh/endpoint-id) key)
        server  (serve! {:handler    #'handler
                         :preset     :n0
                         :secret-key key
                         ;; what `wiki pair` names in its code, so a device goes to the relay
                         :on-relay   (fn [relay] (devices/note-relay! id relay))
                         :open       ["/api/pair"]
                         :accept-client-auth? true
                         :authorize  device-pairing})]
    (println (str "iroh endpoint " (:id server) " — paired devices: " (count (devices/all))
                  "; `wiki pair` shows a code to pair another"))
    server))

(def serve-spec
  "Structured CLI specification for `wiki serve`."
  {:doc "serve the viewer and its APIs (default port 8788), with an nREPL server on localhost"
   :positionals [{:name "port" :doc "HTTP port (default 8788)"}]
   :options [{:long "--viewer" :arg "DIR" :doc "serve static viewer assets from DIR"}
             {:long "--host" :arg "IP" :doc "the interface to listen on (default 0.0.0.0: every one; 127.0.0.1: this machine only)"}
             {:long "--anonymous" :arg "OPS|none" :doc "operations allowed without a token"}
             {:long "--no-auth" :doc "disable capability checks"}
             {:long "--nrepl-port" :arg "N" :type :long :doc "pin localhost nREPL port"}
             {:long "--no-nrepl" :doc "do not start nREPL"}
             {:long "--share-port" :arg "N" :type :long :doc "share-only localhost port"}
             {:long "--share-base" :arg "URL" :doc "public URL recorded for share links"}
             {:long "--share-tunnel" :arg "tailscale|cloudflared" :doc "tunnel program for share listener"}
             {:long "--share-proxy-header" :arg "NAME" :doc "the header a proxy on this machine puts the visitor's address in (the limit on guessing share names; cloudflared: CF-Connecting-IP, the default with --share-tunnel cloudflared)"}
             {:long "--iroh" :doc "also serve over Iroh"}]})

(defn- parse-args
  "The serve command's arguments -> an options map for `start!`."
  [args]
  (let [{:keys [pos opts]} (cli/parse "serve" serve-spec args)
        port-raw (first pos)
        port     (if port-raw
                   (or (parse-long port-raw)
                       (cli/fail "port must be an integer, got " (pr-str port-raw) "\n"
                                 (cli/command-help "serve" serve-spec)))
                   8788)
        tunnel   (opts "--share-tunnel")]
    {:port         port
     :ip           (opts "--host")
     :viewer       (opts "--viewer")
     :auth?        (not (opts "--no-auth"))
     :anonymous    (opts "--anonymous")
     :nrepl?       (not (opts "--no-nrepl"))
     :nrepl-port   (opts "--nrepl-port")
     :share-port   (or (opts "--share-port")
                       (when (or tunnel (opts "--share-base")) 8789))
     :share-base   (opts "--share-base")
     :share-tunnel tunnel
     :share-proxy-header (opts "--share-proxy-header")
     :iroh?        (boolean (opts "--iroh"))}))

(defn start!
  "Start the server -> a running system map, to hand to `stop!`. `opts` (all
  optional): :port (8788), :ip (`--host`; else $WIKI_BIND; else every interface), :viewer DIR, :auth?
  (true), :anonymous \"OPS\"|\"none\" (the policy's: \"read\"), :policy (switches of
  wiki.access to set), :nrepl? (false), :nrepl-port N, :share-port N, :share-base URL,
  :share-tunnel \"tailscale\"|\"cloudflared\", :share-proxy-header NAME (the header a
  proxy on this machine puts the visitor's address in: wiki.share-limit), :edge-notify? (true: tell the share edge
  mirror of every live share once started and after each rebuild; false: never on its
  own). From a REPL, see dev/user.clj."
  [{:keys [port ip viewer auth? anonymous nrepl? nrepl-port share-port share-base share-tunnel share-proxy-header
           edge-notify? iroh? policy]
    :or   {port 8788 auth? true edge-notify? true}}]
  ;; the policy's switches, where this server is to differ from wiki.access/defaults
  (when policy (access/choose! policy))
  (init-viewer! viewer)
  ;; the knowledge base's plugins (a model provider, a component): `wiki serve`
  ;; has loaded them already, a REPL's (go) has not
  (plugin/ensure-loaded!)
  (reset! auth {:enabled (boolean auth?)
                :anonymous (anonymous-set (or anonymous (access/switch :anonymous)))})
  (when-let [bad (seq (remove (set cap/ops) (:anonymous @auth)))]
    (throw (ex-info (str "--anonymous: unknown operation(s) " (str/join ", " bad)) {:wiki/error true})))
  (println (if (:enabled @auth)
             (str "capabilities: anonymous requests may "
                  (if (seq (:anonymous @auth)) (str/join ", " (filter (:anonymous @auth) cap/ops)) "do nothing")
                  "; anything else needs a token (wiki cap mint)")
             "capabilities: OFF (--no-auth) — every request may do everything"))
  (when (:enabled @auth) (cap/secret)) ; create the secret now, not on the first request
  ;; which engine holds the graph (GRAPH_STORE, wiki.graph.engine)
  (println (if (engine/datahike?)
             (str "graph: GRAPH_STORE=datahike — the present and the past from the checkout's store"
                  (when-not (present/store-made?) " (none made yet: folded from the files; bin/wiki build-index --make makes it)"))
             "graph: GRAPH_STORE=datascript — folded from the files, in memory; no past"))
  ;; (the present read now, in the background — under datahike, Datahike's code loaded and
  ;; the store's value read — so that the first request finds it read; only its version
  ;; is asked for here)
  (future (try (graph-version) (catch Exception _ nil)))
  (when nrepl?
    (println (str "nREPL server on 127.0.0.1:" (start-nrepl! nrepl-port) " (port in .nrepl-port)")))
  ;; a summary written or reviewed is a graph fact: rebuild, as after any write
  (reset! summaries/on-change (fn [_] (reindex!)))
  ;; the snapshot made again where it is not what the checkout has (a commit since it was
  ;; written, or none yet): in the background, read from the store and laid over
  (when-not (present/current?) (reindex!))
  ;; a notification to the share edge mirror says which generation the share is at
  (reset! edge/generation-of share-generation)
  (reset! edge-notify (boolean edge-notify?))
  ;; who a visitor behind a proxy on this machine is (the limit on guessing share
  ;; names): the header the server is told, or Cloudflare's where it runs the tunnel
  (reset! share-proxy (some-> (or (not-empty share-proxy-header)
                                         (when (= "cloudflared" share-tunnel) "cf-connecting-ip"))
                                     str/lower-case))
  ;; a write a server that stopped left begun is put back before anything is served
  (writes/settle!)
  ;; (spec/sync, CatchUp: a server that starts keeps no tree of the one before it)
  (trace/emit! {:act "Forget"})
  ;; the handler goes in as a var, so a re-evaluated `handler` takes effect at once
  (let [;; every interface, unless told one (:ip, `serve --host IP`; else $WIKI_BIND — a
        ;; server started for a test listens on 127.0.0.1 only)
        ip (or ip (not-empty (env/get "WIKI_BIND" "")) "0.0.0.0")
        stop-main (http/run-server #'handler {:ip ip :port port :thread 16 :max-body (* 64 1024 1024)})
        ;; the share edge mirror catches up on what changed while we were away (not
        ;; from a REPL, which starts the server again at every change of the code:
        ;; :edge-notify? false, which also silences the notification after each
        ;; rebuild, and user/notify-edge! when it is wanted)
        _ (when edge-notify? (edge/notify-all-async!))
        stop-share (when share-port
                     ;; share links and the sessions they start, and nothing else; local only,
                     ;; for a tunnel to reach
                     (let [stop (http/run-server (fn [request] (handler (assoc request :share-only true)))
                                                 {:ip "127.0.0.1" :port share-port :thread 8 :max-body (* 64 1024)})]
                       (println (str "share listener at http://127.0.0.1:" share-port "/ (share links only)"))
                       (when share-base (record-share-base! (str/replace share-base #"/+$" "")))
                       stop))
        tunnel (when (and share-port share-tunnel) (start-tunnel! share-tunnel share-port))
        iroh   (when iroh? (start-iroh!))]
    (println (str "serving " nss/*root* " at http://" ip ":" port "/"
                  (when-not @viewer-dir "  (viewer: bundled)")))
    {:port port :stop-main stop-main :stop-share stop-share :tunnel tunnel :iroh iroh}))

(defn stop!
  "Stop a system that `start!` returned. (The nREPL server, if any, stays up: it
  is how a REPL session reaches this process.) A rebuild of the graph still under
  way is let end first (two minutes at most): a REPL reloads the code after it
  stops the server, and a rebuild running across a reload meets two generations
  of the same classes (\"Grammar cannot be cast to Grammar\") and fails."
  [{:keys [stop-main stop-share ^Process tunnel iroh]}]
  (when tunnel (.destroy tunnel))
  (when iroh ((:stop iroh)))
  (when stop-share (stop-share :timeout 1000))
  (when stop-main (stop-main :timeout 1000))
  (reset! summaries/on-change nil)
  (when-let [rebuild @graph-pending] (deref rebuild 120000 nil))
  nil)

(defn run
  "The serve command — see `serve-spec`. Serves until interrupted."
  [args]
  (cli/handle!
   "serve" serve-spec args
   (fn [_]
     (start! (parse-args args))
     @(promise))))
