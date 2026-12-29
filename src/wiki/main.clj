(ns wiki.main
  "The backend's single entry point: `wiki [--root DIR] <command> [args]`.

  It operates on a knowledge base — a directory laid out with wiki/, raw/,
  sources/, annotations/, graph/, index.md, log/ and facts/ (its namespaces made from the graph)
  — given by --root, else $WIKI_ROOT, else the working directory. Nothing is
  resolved relative to the program itself, so one program serves any such
  directory:

      clojure -M:run build-graph              # from a source checkout (bin/wiki)
      java -jar wiki.jar build-graph          # the distribution jar, in a knowledge base

  The commands below are the program's own. They are registered in the one
  command table (wiki.plugin), which a knowledge base's plugins —
  <root>/plugins/*.clj, loaded once the root is known — add theirs to."
  (:require [clojure.java.io :as io]
            [wiki.log]
            [wiki.ask :as ask]
            [wiki.env :as env]
            [wiki.bulk-highlight :as bulk-highlight]
            [wiki.cap :as cap]
            [wiki.cli :as cli]
            [wiki.devices :as devices]
            [wiki.edge :as edge]
            [wiki.lists :as lists]
            [wiki.connections :as connections]
            [wiki.embeddings :as embeddings]
            [wiki.extract :as extract]
            [wiki.fetch :as fetch]
            [wiki.bench :as bench]
            [wiki.frame :as frame]
            [wiki.frame-cleanup]
            [wiki.frame-work]
            [wiki.graph.commands :as graph]
            [wiki.graph.store-command :as store-command]
            [wiki.graph.draft :as draft]
            [wiki.graph.engine :as engine]
            [wiki.graph.stage :as stage]
            [wiki.journal :as journal]
            [wiki.lint :as lint]
            [wiki.claim-units :as claim-units]
            [wiki.quote-check :as quote-check]
            [wiki.markdown-check :as markdown-check]
            [wiki.graph.present :as present]
            [wiki.graph.replay :as replay]
            [wiki.graph.store :as store]
            [wiki.index :as index]
            [wiki.ingest :as ingest]
            [wiki.init :as init]
            [wiki.iroh-proxy :as iroh-proxy]
            [wiki.plugin :as plugin]
            [wiki.render :as render]
            [wiki.search :as search]
            [wiki.server :as server]
            [wiki.share :as share]
            [wiki.source-coverage :as source-coverage]
            [wiki.catalog :as catalog]
            [wiki.review :as review]
            [wiki.tickets :as tickets]
            [wiki.summaries :as summaries]
            [wiki.trace-check :as trace-check]
            [wiki.ui-store :as ui-store]
            [wiki.namespaces :as nss])
  (:gen-class))

(defn- build-index
  "Apply what is pending to the graph's store and read the present from it into
  graph/db.json (wiki.graph.present), then write index.md and the search index, whose
  document records come from the graph (catalog.json and backlinks.json are queries over
  it). Nothing is rebuilt from the files. With --no-graph the existing snapshot is used."
  [args]
  (let [opts  (set args)
        quiet (opts "--quiet")]
    (when-not (opts "--no-graph")
      (let [r (present/ensure! {:wait? (opts "--wait") :quiet? quiet :make? (boolean (opts "--make"))})]
        (when-not quiet (present/report r))))
    (if-let [db (let [db (store/load-db)]
                  ;; index.md is written from the graph; when that changes it, the graph
                  ;; is read once more, since it reads the index as a page (laid over)
                  (if (and db (catalog/sync! db) (not (opts "--no-graph")))
                    (do (present/ensure! {:apply? false :quiet? true}) (store/load-db))
                    db))]
      (let [n (index/build! db)]
        (when-not quiet (println (str "indexed " n " doc(s) -> search-index.json")))
        0)
      (do (binding [*out* *err*] (println "wiki build-index: no graph snapshot — run without --no-graph"))
          1))))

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
  "The program's own commands: name -> {:run (args -> exit code) :doc ... plus
  structured CLI specs (:options :positionals :subcommands :usage)}."
  {"init"             (assoc init/cli-spec :run init-command)
   "build-index"      {:run  build-index
                       :positionals []
                       :options [{:long "--no-graph" :doc "reuse the graph snapshot as it is"}
                                 {:long "--wait" :doc "wait for another process that is bringing the graph's store on, rather than laying over what it has not applied"}
                                 {:long "--make" :doc "make the clone's store where it has none: a replay of the graph's whole history (half an hour on a large one; scripts/init.sh). Without, the graph is folded from the files meanwhile"}
                                 {:long "--quiet" :doc "say only what went wrong"}]
                       :doc  "apply what is pending to the graph's store (with --make, made by a replay where there is none) and read the present from it into graph/db.json (which answers catalog.json and backlinks.json), then index.md and search-index.json"}
   "search"           (assoc search/cli-spec :run search/run)
   "build-embeddings" (assoc embeddings/build-spec :run embeddings/build!)
   "semantic-search"  (assoc embeddings/semantic-spec :run embeddings/semantic-search)
   "hybrid-search"    (assoc embeddings/hybrid-spec :run embeddings/hybrid-search)
   "connections"      (assoc connections/cli-spec :run connections/run :graph? true)
   "distance"         (assoc connections/distance-spec :run connections/distance :graph? true)
   "check-links"      (assoc lint/check-spec :run lint/check-command :graph? true)
   "linkify-raw"      (assoc lint/linkify-spec :run lint/linkify-command)
   "quote-check"      (assoc quote-check/cli-spec :run quote-check/run)
   "claims"           (assoc claim-units/cli-spec :run claim-units/run)
   "append-fact"      (assoc journal/fact-spec :run journal/fact-command)
   "append-log"       (assoc journal/log-spec :run journal/log-command)
   "split-journals"   (assoc journal/split-spec :run journal/split-command)
   "graph-query"      (assoc graph/query-spec :run graph/query :graph? true)
   "draft-graph-tx"   (assoc draft/cli-spec :run draft/run :graph? true)
   "stage"            (assoc stage/cli-spec :run stage/run)
   "frame"            (assoc frame/cli-spec :run frame/run :graph? true)
   "bench"            (assoc bench/cli-spec :run bench/run)
   "graph-check"      (assoc graph/check-spec :run graph/check :graph? true)
   "coverage"         (assoc source-coverage/cli-spec :run source-coverage/run :graph? true)
   "ask"              (assoc ask/cli-spec :run ask/run :graph? true)
   "serve"            (assoc server/serve-spec :run server/run)
   "iroh-proxy"       (assoc iroh-proxy/cli-spec :run iroh-proxy/run)
   "cap"              (assoc cap/cli-spec :run cap/run)
   "pair"             (assoc devices/pair-spec :run devices/pair-command)
   "device"           (assoc devices/cli-spec :run devices/run)
   "summaries"        (assoc summaries/cli-spec :run summaries/run :graph? true)
   "review"           (assoc review/cli-spec :run review/command)
   "ticket"           (assoc tickets/cli-spec :run tickets/command)
   "store"            (assoc store-command/cli-spec :run store-command/command)
   "ingest-queue"     (assoc ingest/cli-spec :run ingest/command)
   "markdown-check"   (assoc markdown-check/cli-spec :run markdown-check/run)
   "trace-check"      (assoc trace-check/cli-spec :run trace-check/run)
   "render-page"      (assoc render/cli-spec :run render/run :graph? true)
   "ui"               (assoc ui-store/cli-spec :run ui-store/run :graph? true)
   "bulk-highlight"   (assoc bulk-highlight/cli-spec :run bulk-highlight/run)
   "extract"          (assoc extract/extract-spec :run extract/run)
   "pdf-render"       (assoc extract/render-spec :run extract/render)
   "share"            (assoc share/cli-spec :run share/run :graph? true)
   "edge"             (assoc edge/cli-spec :run edge/run :graph? true)
   "list"             (assoc lists/cli-spec :run lists/run)
   "fetch-wiki"       (assoc fetch/cli-spec :run fetch/run)
   "plugins"          {:run  plugin/run
                       :positionals []
                       :options []
                       :doc  "the knowledge base's plugins (plugins/*.clj) with the commands and model providers each adds"}
   "build-graph"      (assoc present/cli-spec :run present/run)
   "replay"           (assoc replay/cli-spec :run replay/run)})

(doseq [[name spec] core-commands] (plugin/command! name spec))

(defn- usage []
  (str "usage: wiki [--root DIR] <command> [args]\n\ncommands:\n"
       (apply str (for [[name spec] (sort-by first (plugin/commands))
                        :let [args (cli/args-synopsis spec)
                              doc  (:doc spec)
                              plug (:plugin spec)]]
                    (str "  " name (when (seq args) (str " " args)) "\n      " doc
                         (when plug (str "  [plugin: " plug "]")) "\n")))))

(def ^:dynamic *dotenv*
  "Lay the knowledge base's .env under the environment (`-main`'s run; not a run
  called from a test, whose environment is what it was given)."
  false)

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
    ;; the knowledge base's .env (its model keys, as serve.sh sources them), under what
    ;; the process was given: a variable set in the shell wins
    (when *dotenv*
      (env/under! (env/read-file (io/file nss/*root* ".env"))))
    ;; the knowledge base's plugins add their commands before one is looked up
    (when (.isDirectory nss/*root*)
      (plugin/ensure-loaded!))
    (let [cmds (plugin/commands)
          spec (get cmds cmd)
          ;; which engine holds the graph (GRAPH_STORE, wiki.graph.engine): a value that
          ;; names none is refused before anything is run
          bad  (engine/check!)]
      (cond
        bad
        (do (binding [*out* *err*] (println (str "wiki: " bad))) 2)

        ;; top-level help: print generated command list without initializing an empty directory
        (contains? #{"--help" "-h"} cmd)
        (do (print (usage)) (flush) 0)

        ;; per-command help: works for every command (and subcommand) before side effects
        (and spec (cli/help-requested? more))
        (do (print (cli/command-help cmd spec more)) (flush) 0)

        :else
        (do
          ;; init makes the directory if need be
          (when (= cmd "init") (.mkdirs nss/*root*))
          ;; a directory that is not yet a knowledge base is made one before anything is run
          ;; in it — when it is empty (nothing in it but dot-files: there is nothing to
          ;; mistake it for), or wherever that is asked for ($WIKI_INIT=auto: the container
          ;; image, whose volume may not be quite empty). $WIKI_INIT=never: not at all.
          (when (and (not (#{"init" "iroh-proxy"} cmd)) (some? cmd)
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

            spec
            (try
              (when (cli/structured? spec)
                (cli/parse cmd spec more))
              ;; a command that reads the graph reads the present: what is pending applied
              ;; first, and the snapshot made again where it is not what the checkout has
              ;; (a clone with no store is not given one here: that is a replay of the whole
              ;; history, build-index's to begin)
              (when (:graph? spec)
                (try (present/ensure! {:quiet? true :make? false})
                     (catch Exception e
                       (binding [*out* *err*]
                         (println (str "wiki " cmd ": the graph could not be brought up to date (the store at "
                                       (present/store-place) ": " (or (ex-message e) (str e))
                                       "): the snapshot is read as it is"))))))
              ((:run spec) more)
              (catch clojure.lang.ExceptionInfo e
                ;; an expected failure (CLI parse error, missing index, embedding server down)
                (if (or (:wiki/error (ex-data e)) (:exit (ex-data e)))
                  (do (when (seq (ex-message e))
                        (binding [*out* *err*] (println (str "wiki " cmd ": " (ex-message e)))))
                      (or (:exit (ex-data e)) 1))
                  (throw e))))

            :else
            (do (binding [*out* *err*] (print (usage)) (flush)) 2)))))))

(defn -main
  "The entry point: the one place the process's environment is read (wiki.env
  holds it from here on), with the knowledge base's .env under it."
  [& args]
  (env/init! (System/getenv))
  (wiki.log/route!)
  (let [code (binding [*dotenv* true] (run args))]
    (flush)
    (shutdown-agents)
    (System/exit code)))
