(ns wiki.main
  "The backend's single entry point: `wiki [--root DIR] <command> [args]`.

  It operates on a knowledge base — a directory laid out with wiki/, raw/,
  sources/, annotations/, graph/, index.md, log.md, facts.md and namespaces.json
  — given by --root, else $WIKI_ROOT, else the working directory. Nothing is
  resolved relative to the program itself, so one program serves any such
  directory:

      clojure -M:run build-graph              # from a source checkout (bin/wiki)
      java -jar wiki.jar build-graph          # the distribution jar, in a knowledge base

  The commands below are the program's own. They are registered in the one
  command table (wiki.plugin), which a knowledge base's plugins —
  <root>/plugins/*.clj, loaded once the root is known — add theirs to."
  (:require [clojure.java.io :as io]
            [wiki.ask :as ask]
            [wiki.env :as env]
            [wiki.bulk-highlight :as bulk-highlight]
            [wiki.cap :as cap]
            [wiki.devices :as devices]
            [wiki.edge :as edge]
            [wiki.connections :as connections]
            [wiki.embeddings :as embeddings]
            [wiki.extract :as extract]
            [wiki.fetch :as fetch]
            [wiki.graph.commands :as graph]
            [wiki.graph.draft :as draft]
            [wiki.journal :as journal]
            [wiki.lint :as lint]
            [wiki.markdown-check :as markdown-check]
            [wiki.graph.pipeline :as pipeline]
            [wiki.graph.store :as store]
            [wiki.index :as index]
            [wiki.ingest :as ingest]
            [wiki.init :as init]
            [wiki.plugin :as plugin]
            [wiki.render :as render]
            [wiki.search :as search]
            [wiki.server :as server]
            [wiki.share :as share]
            [wiki.catalog :as catalog]
            [wiki.review :as review]
            [wiki.tickets :as tickets]
            [wiki.summaries :as summaries]
            [wiki.ui-store :as ui-store]
            [wiki.namespaces :as nss])
  (:gen-class))

(defn- build-index
  "Rebuild the graph store, then the search index, whose document records come
  from it (catalog.json and backlinks.json are queries over the graph). With
  --no-graph the existing snapshot is used."
  [args]
  (let [code (if (some #{"--no-graph"} args) 0 (pipeline/run []))]
    (if-not (zero? code)
      code
      (if-let [db (let [db (store/load-db)]
                    ;; index.md is written from the graph; when that changes it, the graph
                    ;; is built once more, since it reads the index as a page
                    (if (and db (catalog/sync! db) (zero? (pipeline/run ["--quiet"])))
                      (store/load-db)
                      db))]
        (let [n (index/build! db)]
          (println (str "indexed " n " doc(s) -> search-index.json"))
          0)
        (do (binding [*out* *err*] (println "wiki build-index: no graph snapshot — run without --no-graph"))
            1)))))

(defn- init-command
  "wiki init: make the directory a knowledge base (wiki.init), then build its
  graph and index, so it can be served and searched at once. With --export, only
  write a template."
  [args]
  (let [code (init/run args)]
    (if (or (not (zero? code)) (some #{"--export"} args))
      code
      (build-index []))))

(def core-commands
  "The program's own commands: name -> {:run (args -> exit code) :args :doc}."
  {"init"        {:run  init-command
                  :args "[--from DIR] | --export DIR [--from DIR]"
                  :doc  "make the directory a knowledge base: the schema, the graph's vocabulary, the namespaces, the UIs and the tool's documentation as wiki pages (nothing that is there is written over); --export writes the template a build bundles"}
   "build-index" {:run  build-index
                  :args "[--no-graph]"
                  :doc  "rebuild the graph store (which answers catalog.json and backlinks.json), then search-index.json"}
   "search"      {:run  search/run
                  :args "\"query terms\" [-n N]"
                  :doc  "BM25 search with subword matching over the search index"}
   "build-embeddings" {:run  embeddings/build!
                       :args "[--rebuild]"
                       :doc  "build the semantic embedding index (embeddings/); incremental by content hash"}
   "semantic-search"  {:run  embeddings/semantic-search
                       :args "\"query\" [-n N] [--docs]"
                       :doc  "dense-vector (cosine) search over chunks, or whole documents"}
   "hybrid-search"    {:run  embeddings/hybrid-search
                       :args "\"query\" [-n N] [--k K] [--w-lexical W] [--w-semantic W] [--candidates C]"
                       :doc  "fuse BM25 and embedding rankings with Reciprocal Rank Fusion"}
   "connections"      {:run  connections/run
                       :args "[--page REF] [-n N] [--min S] [--unlinked-only] [--sources] [--dot PATH] [--discover] [--raw] [--center-n N] [--graph] [--min-hops H]"
                       :doc  "per wiki page, the most similar documents, flagging unlinked pairs"}
   "distance"         {:run  connections/distance
                       :args "REF_A REF_B [--center-n N] [--raw]"
                       :doc  "similarity between two documents, raw and centered"}
   "check-links"      {:run  lint/check-command
                       :args "[--graph-strict]"
                       :doc  "lint: broken links, orphans, missing citations, annotation anchors, graph health"}
   "linkify-raw"      {:run  lint/linkify-command
                       :args "[--write]"
                       :doc  "convert plain raw/ path citations in wiki pages to [[raw:...]] links"}
   "append-fact"      {:run  journal/fact-command
                       :args "\"prompt\""
                       :doc  "append a timestamped fact to facts.md; prints its [[facts#id]]"}
   "append-log"       {:run  journal/log-command
                       :args "<op> \"<title>\" [\"body\"]"
                       :doc  "append an entry to log.md (op: init, ingest, query, lint, schema)"}
   "graph-query"      {:run  graph/query
                       :args "'<datalog>' [--in V]... [-n N] [--json] | --preset NAME | --presets | --test-presets | --facts REF... | --neighbors SEED..."
                       :doc  "Datalog over the graph snapshot"}
   "draft-graph-tx"   {:run  draft/run
                       :args "[REF...] [--stale] [--untyped] [--notes] [--max N] [--model ID | --response FILE|-] [--write] [--label T] [--slug S] [--cite facts#ID] [--chars N]"
                       :doc  "draft, validate and file an LLM-layer graph transaction"}
   "graph-check"      {:run  graph/check
                       :args "[--json] [--only ID,...] [--refs] [--strict] [-n N]"
                       :doc  "the graph health report"}
   "ask"              {:run  ask/run
                       :args "\"question\" [--model ID] [--list-models] [--draft REF|FILE] [--instruction T] [-n N] [--no-tools] [--no-schema] [--no-stream] [--hide-reasoning] ..."
                       :doc  "the Query operation: a model works through the wiki and streams a cited answer (read-only)"}
   "serve"            {:run  server/run
                       :args "[port] [--viewer DIR] [--anonymous OPS|none] [--no-auth] [--nrepl-port N] [--no-nrepl] [--share-port N] [--share-base URL] [--share-tunnel tailscale|cloudflared] [--iroh]"
                       :doc  "serve the viewer and its APIs (default port 8788), with an nREPL server on localhost"}
   "cap"              {:run  cap/run
                       :args "mint|attenuate|inspect|revoke [TOKEN] [--allow OPS] [--ns NAMES] [--ref REFS] [--model IDS] [--expires WHEN] [--note TEXT]"
                       :doc  "capability tokens (macaroons) for the server: mint, narrow, inspect, revoke"}
   "pair"             {:run  devices/pair-command
                       :args "[--allow OPS] [--expires WHEN] [--text]"
                       :doc  "a QR code, on your own screen, that pairs one device with this server over Iroh (needs `serve --iroh`)"}
   "device"           {:run  devices/run
                       :args "list | add ENDPOINT-ID [--allow OPS] [--name NAME] | remove ENDPOINT-ID"
                       :doc  "the devices paired over Iroh: each endpoint's own capability, kept in .wiki-devices"}
   "summaries"        {:run  summaries/run
                       :args "list [--all] [--limit N] | show|approve|regen|delete REF | edit REF \"text\" | export|import FILE"
                       :doc  "review the lazily generated page summaries used in link previews"}
   "review"           {:run  review/command
                       :args "[list [--open|--answered|--resolved|--all]] | add \"question\" [--about REF]... [--kind K] [--detail T] | show ID | reply ID \"text\" | resolve ID \"what was done\""
                       :doc  "the review queue: questions for the operator that the sources do not settle"}
   "ticket"           {:run  tickets/command
                       :args "[list [--open|--doing|--done|--all]] | add \"title\" [--kind K] [--about REF]... [--after ID]... [--part-of ID] [--cites facts#ID]... [--detail T] | show ID | start ID | done ID \"what was done\" | drop ID \"why\" | reopen ID"
                       :doc  "tickets: the work on the knowledge base and its tool, tracked in it"}
   "ingest-queue"     {:run  ingest/command
                       :args "[list [--all]] | wait [--timeout SECONDS] | start ID | done ID"
                       :doc  "sources the operator uploaded at /ui/ingest, waiting to be ingested; `wait` blocks until there is one"}
   "markdown-check"   {:run  markdown-check/run
                       :args "[DIR ...]"
                       :doc  "compare the program's Markdown parser with commonmark-java on every Markdown file: the files whose structure differs"}
   "render-page"      {:run  render/run
                       :args "REF"
                       :doc  "a wiki page's server-rendered article HTML"}
   "ui"               {:run  ui-store/run
                       :args "[NAME [--state JSON] [--panes] | NAME --prompt TEXT [--model ID] [--write]] | --check | --vocabulary"
                       :doc  "moldable UIs (ui/*.edn): list them, draw one as HTML, check them, list the components"}
   "bulk-highlight"   {:run  bulk-highlight/run
                       :args "PARAGRAPHS.txt [--top N] [--threshold T]"
                       :doc  "file highlights in bulk from \\n\\n-delimited text, located by hybrid search; asks before each"}
   "extract"          {:run  extract/run
                       :args "FILE [first [last]] [--all]"
                       :doc  "text of a PDF (with page markers), HTML, Word or other document, for sources/"}
   "pdf-render"       {:run  extract/render
                       :args "FILE OUTDIR [first [last]] [--scale N]"
                       :doc  "render PDF pages to PNG, for scanned PDFs with no text layer"}
   "share"            {:run  share/run
                       :args "REF [--mode page|viewer] [--depth N] [--without REFS] [--expires WHEN] [--note TEXT] [--base URL] | --list | --revoke NAME"
                       :doc  "a link, named in five words, to one wiki page or to the sub-wiki within N links of it"}
   "edge"             {:run  edge/run
                       :args "setup --worker URL | base | notify NAME... [--revoke] | --all"
                       :doc  "the share edge mirror: a Cloudflare Worker that keeps share links readable while this machine sleeps"}
   "fetch-wiki"       {:run  fetch/run
                       :args "<wiki> \"Page Title\" [more...]"
                       :doc  "fetch a federated wiki page into its local cache (only on the operator's request)"}
   "plugins"          {:run  plugin/run
                       :args ""
                       :doc  "the knowledge base's plugins (plugins/*.clj) with the commands and model providers each adds"}
   "build-graph" {:run  pipeline/run
                  :args "[--no-snapshot] [--strict] [--quiet]"
                  :doc  "extract the deterministic graph (graph/transactions.json) and snapshot graph/db.json"}})

(doseq [[name spec] core-commands] (plugin/command! name spec))

(defn- usage []
  (str "usage: wiki [--root DIR] <command> [args]\n\ncommands:\n"
       (apply str (for [[name {:keys [args doc plugin]}] (sort (plugin/commands))]
                    (str "  " name " " args "\n      " doc
                         (when plugin (str "  [plugin: " plugin "]")) "\n")))))

(defn run
  "Run a command line; -> exit code."
  [args]
  (let [[root args] (if (= "--root" (first args))
                      [(second args) (drop 2 args)]
                      [nil args])
        root (or root (env/get "WIKI_ROOT"))
        [cmd & more] args]
    ;; set for every thread (the server's workers included), not just this one
    (when root
      (alter-var-root #'nss/*root* (constantly (.getCanonicalFile (io/file root)))))
    ;; init makes the directory if need be
    (when (= cmd "init") (.mkdirs nss/*root*))
    ;; a directory that is not yet a knowledge base is made one before anything is run
    ;; in it — when it is empty (nothing in it but dot-files: there is nothing to
    ;; mistake it for), or wherever that is asked for ($WIKI_INIT=auto: the container
    ;; image, whose volume may not be quite empty). $WIKI_INIT=never: not at all.
    (when (and (not= cmd "init") (some? cmd)
               (.isDirectory nss/*root*) (not (init/initialized? nss/*root*))
               (case (env/get "WIKI_INIT")
                 "auto"  true
                 "never" false
                 (every? #(.startsWith (.getName ^java.io.File %) ".") (.listFiles nss/*root*))))
      (binding [*out* *err*]
        (println (str "wiki: " nss/*root* " is not a knowledge base yet — initializing it")))
      (let [code (binding [*out* *err*] (init-command []))]
        (when-not (zero? code)
          (binding [*out* *err*] (println "wiki: could not initialize the knowledge base")))))
    (cond
      (not (.isDirectory nss/*root*))
      (do (binding [*out* *err*] (println (str "wiki: no such directory: " nss/*root*))) 2)

      ;; the knowledge base's plugins add their commands before one is looked up
      (contains? (do (plugin/ensure-loaded!) (plugin/commands)) cmd)
      (try
        ((:run ((plugin/commands) cmd)) more)
        (catch clojure.lang.ExceptionInfo e
          ;; an expected failure (e.g. the embedding server is down): say so plainly
          (if (:wiki/error (ex-data e))
            (do (binding [*out* *err*] (println (str "wiki " cmd ": " (ex-message e)))) 1)
            (throw e))))

      :else
      (do (binding [*out* *err*] (print (usage)) (flush)) 2))))

(defn -main
  "The entry point: the one place the process's environment is read (wiki.env
  holds it from here on)."
  [& args]
  (env/init! (System/getenv))
  (let [code (run args)]
    (flush)
    (shutdown-agents)
    (System/exit code)))
