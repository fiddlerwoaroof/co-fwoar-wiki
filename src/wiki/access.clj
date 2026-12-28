(ns wiki.access
  "The server's policy, declared once: for every address it answers, what a request must
  hold to be answered (ticket:9adb8810, facts#208410e8). wiki.server asks here before it
  does anything for a request, and **an address with no row is refused** — a new route is
  a row here first.

  Wiki pages are public by default (facts#208410e8): a visitor with no token keeps `read`
  (`:anonymous`), and a plain read — a page's file, a listing, a source's text asked for by
  its address — is not narrowed by a token's `ns` caveat (`:ns-binds-plain-reads`), which
  goes on binding edits and every read the MCP tools and Ask make. What is public is the
  pages and what the viewer needs to draw them. What is not a page stays behind its
  operation, and is said in one place each:

    wiki.restricted/needs        a kind of object of the graph that asks an operation of
                                 its own (an Ask run `ask`; a shared list, a peer `share`).
                                 A restricted page, when there is such a thing, is a row
                                 there: every gate here asks `wiki.restricted/operation`
                                 of a ref before `read`, so it fails closed.
    wiki.restricted/sensitive    the attributes the schema marks sensitive (money).
    `files` below                which files of the knowledge base have an address at
                                 all: those a namespace's ref designates. Everything
                                 else — graph/db.json, models.json, the code, local
                                 state — has none.

  A row:

    :id      its name in the matrix and in a refusal
    :method  :get, :post or :delete
    :path    the address; :match says how it is read — :exact (the default), :prefix,
             :pattern (a regular expression of the whole path)
    :class   in place of :path, for what is not known by its text: :viewer-file (a file
             of the viewer's own), :file (a file of the knowledge base, by a namespace's
             ref), :page (an address the viewer shows)
    :needs   the operation asked of the request before anything is read or done; nil:
             open to anyone who reaches the server
    :ctx     what the operation is asked with, beside the request's endpoint:
               :model        the model the body names, else the registry's default
               :model-named  the model the body names (none is chosen for it)
               :ns-of-ref    the namespace of the body's ref (an edit: `ns` binds)
               :spend        the token is spent by it (`once`)
               {:plain-ns N} a plain read in the namespace N: `ns` binds it only where
                             the switch :ns-binds-plain-reads is on (N `*`: of every
                             namespace — the catalog, the backlinks)
               :plain-ns-of-path  the same, the namespace being the path's next segment
    :then    what the route asks besides, each of the request's own token:
               :whole-graph   read of every namespace (no `ns` but `*`, no `ref`, no
                              `confine`): what no query can be cut down from
               :reads         each ref it reads, as a read of that ref (its namespace
                              and ref in the context, or the ref's own operation where
                              wiki.restricted names one); what is not readable is not
                              told from what is not there
               :reads-plain   the same, as a plain read (`ns` only by the switch)
               :cut           what it answers is made from the graph cut down to what
                              the token reads (wiki.restricted, wiki.share/readable-db)
               :change-scoped `change`, asked of the token narrowed to the one object
               :fetch         `fetch`, where what is asked for is not yet cached
               :ask-named     `ask` with the model named, where one is named
               :plan-acts     each step as the token narrowed to the plan allows (`act`)
               :tools         each MCP tool call as the reads and operations it makes
    :content the operation without which a :page is answered as the empty frame (the
             viewer must load for whoever is to sign in)
    :share   what the same address is under a share link (/s/<name>/…): :served (from
             the share's own cut-down data), :viewer; absent: an /api/ address is
             refused there, any other is not found
    :probe   what the matrix test asks it with: {:query :body :ref :path}
    :doc     what it is"
  (:require [clojure.string :as str]))

;; -------------------------------------------------------------------- switches

(def defaults
  "The policy's switches, as the owner decided them (facts#208410e8).

    :anonymous             the operations of a request with no token over HTTP: \"read\"
                           (pages are public), or \"none\" — then a visitor is given the
                           viewer's own files and the empty frame, to sign in, and nothing
                           of the knowledge base (`wiki serve --anonymous OPS|none`)
    :ns-binds-plain-reads  false: a token's `ns` caveat narrows edits and the reads the
                           MCP tools and Ask make (and what a page is drawn from), not a
                           plain read by address. true: a plain read is asked with its
                           namespace too — a file of another namespace, its listing, its
                           source are refused a token `ns` keeps from it, and the catalog
                           and backlinks of everything are for a reader of the whole graph"
  {:anonymous "read"
   :ns-binds-plain-reads false})

(defonce ^:private chosen (atom {}))

(defn switch "A switch's setting." [k] (get (merge defaults @chosen) k))

(defn choose!
  "Set switches for this process (`wiki.server/start!`'s :policy; a test's)."
  [m]
  (swap! chosen merge m))

(defn reset-choices! "The switches as `defaults` has them." [] (reset! chosen {}))

;; ---------------------------------------------------------------------- routes

(def transports
  "What holds for every address by how a request came, before its row is asked.

    :iroh        a request over Iroh (a paired device's): nothing is anonymous there. But
                 for pairing itself, its token must allow `read` before anything is read.
    :share-only  the share listener (`--share-port`): share links' addresses, by GET, and
                 nothing else."
  {:iroh       {:needs "read" :but #{"/api/pair"}}
   :share-only {:only :share}})

(def graph
  "What of the graph a request is given, wherever the graph is read (/graph.json,
  /api/graph, /api/sync, a drawing, a change's comparison, a model's query, the graph as
  it was, a share): `read` opens the pages' facts and nothing below. **The cut is made
  once, of the database the request is given** (`wiki.server/graph-of`), not by each
  function that reads it. Each of these is opened by the operation named, asked of the request's own token
  (wiki.restricted makes the cut; the names are its own, said again here so that the
  policy is read in one place — `wiki.access-test` holds the two to each other).

    :ask-runs   the Ask runs, their tool calls, the task runs          `ask`
    :sharing    the shared lists, their items, links and records,
                the peers and who decides what                         `share`
    :sensitive  the facts of the attributes the schema marks
                `:graph/sensitive` (money)                              `share`
                — **a choice made with the table, for the operator to confirm**: no
                operation was ever named for them. `share` is that of who decides what
                others are given; a visitor and a token that only reads get the graph
                without them, and a graph cut down to pages never holds them.
    :restricted-page  a page of a restricted kind, when there is one   its row's operation
                (wiki.restricted/needs): asked before `read` at every address"
  {:ask-runs "ask" :sharing "share" :sensitive "share" :restricted-page :its-own})

(def files
  "Which files of the knowledge base have an address (the :file row): one a ref of a
  namespace designates (wiki.namespaces/readable-file: inside the namespace's directory,
  nothing hidden), asked of the request as a read of that ref. The index is such a ref
  too. Nothing else is a file here, whatever is on disk."
  {:by :namespace-ref :specials {"index.md" "index"}})

(def routes
  "Every address the server answers. Read in order: the first row that fits is the row."
  [;; ------------------------------------------------------------------ sessions
   {:id "session" :method :get :path "/api/session" :needs nil :share :served
    :doc "what the caller may do"}
   {:id "sign-in" :method :post :path "/api/session" :needs nil
    :doc "trade a token for the session cookie: the token is checked, nothing is read"}
   {:id "sign-out" :method :delete :path "/api/session" :needs nil
    :doc "drop the session cookie"}
   ;; ------------------------------------------------------------- share links
   {:id "share" :method :get :path "/s/[^/]+(?:/.*)?" :match :pattern :needs nil
    :probe {:path :share}
    :doc "a share link: its name stands for its token, which alone is asked (wiki.share)"}
   ;; ------------------------------------------------------------- reads (GET)
   {:id "namespaces" :method :get :path "/namespaces.json" :needs "read" :then [:cut] :share :served
    :doc "the namespaces, less the kinds the token may not read"}
   {:id "rebuild" :method :get :path "/api/rebuild" :needs "read"
    :doc "is the graph being rebuilt"}
   {:id "wp" :method :get :path "/api/wp/" :match :prefix :needs "read" :ctx {:plain-ns "wp"} :then [:fetch]
    :probe {:path "/api/wp/Zz_Cached"}
    :doc "a federated page of wp: the cache's, or fetched"}
   {:id "federated" :method :get :path "/api/wiki/" :match :prefix :needs "read" :ctx :plain-ns-of-path :then [:fetch]
    :probe {:path "/api/wiki/wp/Zz_Cached"}
    :doc "a federated wiki's page: the cache's, or fetched"}
   {:id "raw-ls" :method :get :path "/api/raw-ls" :match :prefix :needs "read" :ctx {:plain-ns "raw"}
    :probe {:path "/api/raw-ls/"}
    :doc "a folder of raw/"}
   {:id "source-ls" :method :get :path "/api/source-ls" :match :prefix :needs "read" :ctx {:plain-ns "source"}
    :probe {:path "/api/source-ls/"}
    :doc "a folder of sources/"}
   {:id "page-src" :method :get :path "/api/page-src" :needs "read" :then [:reads-plain]
    :probe {:query "ref=zz-script" :ref "zz-script"}
    :doc "a page's source, for the editor"}
   {:id "markdown" :method :get :path "/api/markdown" :needs "read" :then [:reads]
    :probe {:query "ref=zz-script" :ref "zz-script"}
    :doc "a document's text and drawing"}
   {:id "models" :method :get :path "/api/models" :needs "read" :share :served
    :doc "the models that can be asked: names, never addresses or keys"}
   {:id "plugins" :method :get :path "/api/plugins" :needs "read" :share :served
    :doc "the plugins that run in the browser"}
   {:id "plugin-script" :method :get :path "/plugins/[A-Za-z0-9_-]+\\.js" :match :pattern :needs "read"
    :probe {:path "/plugins/zz-none.js"}
    :doc "a browser plugin's bundle: part of the viewer's code"}
   {:id "ui-accept" :method :get :path "/api/ui-accept" :needs "read" :then [:whole-graph]
    :probe {:query "command=zz-none"}
    :doc "the view that gathers a command's arguments"}
   {:id "ui-editor" :method :get :path "/api/ui-editor" :needs "read" :then [:whole-graph]
    :probe {:query "kind=zz-none"}
    :doc "the view that edits a kind of value"}
   {:id "search" :method :get :path "/api/search" :needs "read" :then [:reads] :share :served
    :probe {:query "q=script&mode=lexical"}
    :doc "search: each hit a read of its page"}
   {:id "neighbours" :method :get :path "/api/neighbours" :needs "read" :then [:reads]
    :probe {:query "ref=zz-script"}
    :doc "what is like a document, of what the token reads"}
   {:id "coverage" :method :get :path "/api/coverage" :needs "read" :then [:whole-graph :reads]
    :doc "how the wiki cites each of its sources"}
   {:id "collisions" :method :get :path "/api/collisions" :needs "read" :then [:whole-graph :cut]
    :doc "where the plans that wait meet"}
   {:id "graph.json" :method :get :path "/graph.json" :needs "read" :then [:whole-graph :cut] :share :served
    :doc "the graph, less what asks an operation the token lacks"}
   {:id "sync" :method :get :path "/api/sync" :needs "read" :then [:whole-graph :cut]
    :doc "a copy of the graph brought up to date by difference"}
   {:id "graph" :method :get :path "/api/graph" :needs "read" :then [:whole-graph :cut] :share :served
    :probe {:query "fn=presets"}
    :doc "a query over the graph"}
   {:id "ui-list" :method :get :path "/api/ui" :needs "read" :then [:whole-graph]
    :doc "every UI's name and the components as written"}
   {:id "ui" :method :get :path "/api/ui/" :match :prefix :needs "read" :then [:cut]
    :probe {:path "/api/ui/catalog"}
    :doc "a UI drawn over the graph the token reads"}
   {:id "mcp-get" :method :get :path "/mcp" :needs nil
    :doc "405: MCP is asked by POST"}
   {:id "catalog" :method :get :path "/catalog.json" :needs "read" :ctx {:plain-ns "*"} :then [:cut] :share :served
    :doc "the viewer's catalog, made from the graph"}
   {:id "backlinks" :method :get :path "/backlinks.json" :needs "read" :ctx {:plain-ns "*"} :then [:cut] :share :served
    :doc "what links to what, made from the graph"}
   ;; ------------------------------------------------ what is known by what it is
   {:id "viewer-file" :method :get :class :viewer-file :needs nil :share :viewer
    :probe {:path "/app.js"}
    :doc "the viewer's own files: scripts, styles, typefaces — no content"}
   {:id "file" :method :get :class :file :needs "read" :then [:reads-plain]
    :probe {:path "/wiki/zz-script.md" :ref "zz-script"}
    :doc "a file a namespace's ref designates (`files`), as a read of that ref"}
   {:id "page" :method :get :class :page :needs nil :content "read" :then [:cut] :share :served
    :probe {:path "/zz-script"}
    :doc "an address the viewer shows: the frame, and with `read` the page drawn from what the token reads"}
   ;; ------------------------------------------------------------- models (POST)
   {:id "ask" :method :post :path "/api/ask" :needs "ask" :ctx :model :then [:reads]
    :doc "a question put to a model"}
   {:id "ui-prompt" :method :post :path "/api/ui-prompt" :needs "ask" :ctx :model :then [:whole-graph]
    :doc "a model's proposal for a UI being designed"}
   {:id "ui-explain" :method :post :path "/api/ui-explain" :needs "ask" :ctx :model
    :doc "a model's account of a query"}
   {:id "run-task" :method :post :path "/api/run-task" :needs "ask" :ctx :model-named
    :doc "a task run through the frame harness"}
   {:id "frame-retry" :method :post :path "/api/frame-retry" :needs "ask" :ctx :model-named
    :doc "a world restarted from its verification"}
   {:id "frame-resume" :method :post :path "/api/frame-resume" :needs "ask" :ctx :model-named
    :doc "a world or a task run resumed where it stopped"}
   {:id "task-run-events" :method :post :path "/api/task-run-events" :needs "ask"
    :doc "a task run followed"}
   {:id "embed-query" :method :post :path "/api/embed-query" :needs "embed"
    :doc "a query's text embedded"}
   {:id "mcp" :method :post :path "/mcp" :needs "mcp" :then [:tools]
    :probe {:body {"jsonrpc" "2.0" "id" 1 "method" "tools/list"}}
    :doc "the MCP endpoint: it grants no reads of its own"}
   ;; -------------------------------------------------------------- reads (POST)
   {:id "ui-panes" :method :post :path "/api/ui-panes" :needs "read" :then [:cut]
    :probe {:body {"name" "catalog"}}
    :doc "a UI's pane tree"}
   {:id "ui-records" :method :post :path "/api/ui-records" :needs "read" :then [:cut]
    :probe {:body {"name" "catalog"}}
    :doc "a UI's output records"}
   {:id "ui-view" :method :post :path "/api/ui-view" :needs "read" :then [:cut]
    :probe {:body {"name" "page" "object" "zz-script" "view" "zz-none"}}
    :doc "one view of an object"}
   {:id "texts" :method :post :path "/api/texts" :needs "read" :then [:reads]
    :probe {:body {"refs" ["zz-script"]}}
    :doc "pages' texts in bulk"}
   {:id "sync-nodes" :method :post :path "/api/sync-nodes" :needs "read" :then [:whole-graph :cut]
    :doc "nodes of the tree of a copy's graph"}
   {:id "ui-applicable" :method :post :path "/api/ui-applicable" :needs "read" :then [:whole-graph]
    :doc "which translators apply to the objects on a page"}
   {:id "ui-attributes" :method :post :path "/api/ui-attributes" :needs "read" :then [:whole-graph]
    :doc "what the graph says of one entity, for the designer"}
   {:id "ui-draft" :method :post :path "/api/ui-draft" :needs "read" :then [:whole-graph]
    :doc "the designer's working copy drawn"}
   {:id "rebuild-events" :method :post :path "/api/rebuild-events" :needs "read"
    :doc "when a rebuild ends, as a stream"}
   {:id "follow" :method :post :path "/api/follow" :needs "read" :then [:cut]
    :doc "the stream of the sources a client's views follow"}
   {:id "follow-subscribe" :method :post :path "/api/follow/subscribe" :needs "read"
    :doc "a source added to the caller's own stream"}
   {:id "follow-unsubscribe" :method :post :path "/api/follow/unsubscribe" :needs "read"
    :doc "a source taken from the caller's own stream"}
   ;; --------------------------------------------------------------------- writes
   {:id "annotate" :method :post :path "/api/annotate" :needs "annotate" :doc "a note on a page"}
   {:id "edit-annotation" :method :post :path "/api/edit-annotation" :needs "annotate" :doc "a note changed"}
   {:id "trash-annotation" :method :post :path "/api/trash-annotation" :needs "annotate" :doc "a note removed"}
   {:id "reply" :method :post :path "/api/reply" :needs "annotate" :doc "the operator's reply, kept as a fact"}
   {:id "ticket" :method :post :path "/api/ticket" :needs "annotate" :doc "a ticket filed"}
   {:id "save-page" :method :post :path "/api/save-page" :needs "edit" :ctx :ns-of-ref
    :probe {:body {"ref" "zz-none-such"}}
    :doc "a page saved: `ns` binds"}
   {:id "file-answer" :method :post :path "/api/file-answer" :needs "file" :doc "an answer filed as a page"}
   {:id "frame-cleanup" :method :post :path "/api/frame-cleanup" :needs "edit" :doc "cleanup after a world, begun by hand"}
   {:id "frame-cleanup-status" :method :post :path "/api/frame-cleanup-status" :needs "apply" :doc "a cleanup's state"}
   {:id "frame-cleanup-events" :method :post :path "/api/frame-cleanup-events" :needs "apply" :doc "a cleanup followed"}
   {:id "ingest" :method :post :path "/api/ingest" :needs "ingest" :then [:ask-named] :doc "an upload filed in raw/"}
   {:id "ingest-file" :method :post :path "/api/ingest-file" :needs "ingest"
    :probe {:query "batch=0123456789abcdef&file=zz.txt" :body "zz"}
    :doc "one file of an upload, staged"}
   {:id "share-make" :method :post :path "/api/share" :needs "share" :doc "a share link made"}
   {:id "share-preview" :method :post :path "/api/share-preview" :needs "share"
    :probe {:body {"ref" "zz-script"}}
    :doc "what a share link would cover"}
   {:id "list" :method :post :path "/api/list" :needs "share" :doc "the owner's shared lists"}
   {:id "ui-save" :method :post :path "/api/ui-save" :needs "design" :doc "a UI document saved"}
   {:id "frame-check" :method :post :path "/api/frame-check" :needs "apply" :doc "a world's plan checked"}
   {:id "frame-apply" :method :post :path "/api/frame-apply" :needs "apply" :then [:plan-acts] :doc "a world's plan applied"}
   {:id "pair" :method :post :path "/api/pair" :needs "pair" :ctx :spend :doc "a device paired, over Iroh"}
   {:id "change" :method :post :path "/api/change" :needs nil :then [:change-scoped]
    :probe {:scope "zz-script"}
    :doc "one attribute of the object a view presents"}
   {:id "ticket-start" :method :post :path "/api/ticket-start" :needs nil :then [:change-scoped]
    :probe {:body {"object" "ticket:zz-none"}} :doc "a ticket taken"}
   {:id "ticket-done" :method :post :path "/api/ticket-done" :needs nil :then [:change-scoped]
    :probe {:body {"object" "ticket:zz-none"}} :doc "a ticket done"}
   {:id "ticket-drop" :method :post :path "/api/ticket-drop" :needs nil :then [:change-scoped]
    :probe {:body {"object" "ticket:zz-none"}} :doc "a ticket dropped"}
   {:id "review-resolve" :method :post :path "/api/review-resolve" :needs nil :then [:change-scoped]
    :probe {:body {"object" "review:zz-none" "text" "zz"}} :doc "a review item resolved"}])

(def ^:private patterns
  (delay (into {} (for [{:keys [id path match]} routes :when (= :pattern match)] [id (re-pattern path)]))))

(defn- fits? [{:keys [id path match]} ^String asked]
  (case (or match :exact)
    :exact   (= path asked)
    :prefix  (str/starts-with? asked path)
    :pattern (boolean (re-matches (get @patterns id) asked))))

(defn route
  "The row for `method` at `path` (decoded), or nil: an address the table does not name.
  (A GET the table does not name may still be one of the classes: `class-row`.)"
  [method path]
  (let [method (if (= :head method) :get method)]
    (some (fn [row] (when (and (= method (:method row)) (:path row) (fits? row path)) row)) routes)))

(defn class-row
  "The row of a class of address (:viewer-file, :file, :page), or nil where the table
  has none — then nothing of that class is served."
  [class]
  (some (fn [row] (when (= class (:class row)) row)) routes))

(defn plain-ns
  "The namespace a row's plain read is asked with — only where `ns` binds plain reads
  (the switch) — or nil. `path` is the address asked."
  [row path]
  (when (switch :ns-binds-plain-reads)
    (let [c (:ctx row)]
      (cond (map? c) (:plain-ns c)
            (= :plain-ns-of-path c) (second (re-matches #"/api/wiki/([^/]+)(?:/.*)?" (str path)))))))
