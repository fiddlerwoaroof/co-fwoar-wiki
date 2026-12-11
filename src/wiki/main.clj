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
            [wiki.cli :as cli]
            [wiki.devices :as devices]
            [wiki.edge :as edge]
            [wiki.connections :as connections]
            [wiki.embeddings :as embeddings]
            [wiki.extract :as extract]
            [wiki.fetch :as fetch]
            [wiki.graph.commands :as graph]
            [wiki.graph.store-command :as store-command]
            [wiki.graph.draft :as draft]
            [wiki.journal :as journal]
            [wiki.lint :as lint]
            [wiki.markdown-check :as markdown-check]
            [wiki.graph.pipeline :as pipeline]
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
  "The program's own commands: name -> {:run (args -> exit code) :doc ... plus
  structured CLI specs (:options :positionals :subcommands :usage)}."
  {"init"             (assoc init/cli-spec :run init-command)
   "build-index"      {:run  build-index
                       :positionals []
                       :options [{:long "--no-graph" :doc "reuse existing graph snapshot instead of rebuilding"}]
                       :doc  "rebuild the graph store (which answers catalog.json and backlinks.json), then search-index.json"}
   "search"           (assoc search/cli-spec :run search/run)
   "build-embeddings" (assoc embeddings/build-spec :run embeddings/build!)
   "semantic-search"  (assoc embeddings/semantic-spec :run embeddings/semantic-search)
   "hybrid-search"    (assoc embeddings/hybrid-spec :run embeddings/hybrid-search)
   "connections"      (assoc connections/cli-spec :run connections/run)
   "distance"         (assoc connections/distance-spec :run connections/distance)
   "check-links"      (assoc lint/check-spec :run lint/check-command)
   "linkify-raw"      (assoc lint/linkify-spec :run lint/linkify-command)
   "append-fact"      (assoc journal/fact-spec :run journal/fact-command)
   "append-log"       (assoc journal/log-spec :run journal/log-command)
   "split-journals"   (assoc journal/split-spec :run journal/split-command)
   "graph-query"      (assoc graph/query-spec :run graph/query)
   "draft-graph-tx"   (assoc draft/cli-spec :run draft/run)
   "graph-check"      (assoc graph/check-spec :run graph/check)
   "ask"              (assoc ask/cli-spec :run ask/run)
   "serve"            (assoc server/serve-spec :run server/run)
   "iroh-proxy"       (assoc iroh-proxy/cli-spec :run iroh-proxy/run)
   "cap"              (assoc cap/cli-spec :run cap/run)
   "pair"             (assoc devices/pair-spec :run devices/pair-command)
   "device"           (assoc devices/cli-spec :run devices/run)
   "summaries"        (assoc summaries/cli-spec :run summaries/run)
   "review"           (assoc review/cli-spec :run review/command)
   "ticket"           (assoc tickets/cli-spec :run tickets/command)
   "store"            (assoc store-command/cli-spec :run store-command/command)
   "ingest-queue"     (assoc ingest/cli-spec :run ingest/command)
   "markdown-check"   (assoc markdown-check/cli-spec :run markdown-check/run)
   "render-page"      (assoc render/cli-spec :run render/run)
   "ui"               (assoc ui-store/cli-spec :run ui-store/run)
   "bulk-highlight"   (assoc bulk-highlight/cli-spec :run bulk-highlight/run)
   "extract"          (assoc extract/extract-spec :run extract/run)
   "pdf-render"       (assoc extract/render-spec :run extract/render)
   "share"            (assoc share/cli-spec :run share/run)
   "edge"             (assoc edge/cli-spec :run edge/run)
   "fetch-wiki"       (assoc fetch/cli-spec :run fetch/run)
   "plugins"          {:run  plugin/run
                       :positionals []
                       :options []
                       :doc  "the knowledge base's plugins (plugins/*.clj) with the commands and model providers each adds"}
   "build-graph"      (assoc pipeline/cli-spec :run pipeline/run)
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
    ;; the knowledge base's plugins add their commands before one is looked up
    (when (.isDirectory nss/*root*)
      (plugin/ensure-loaded!))
    (let [cmds (plugin/commands)
          spec (get cmds cmd)]
      (cond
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
  holds it from here on)."
  [& args]
  (env/init! (System/getenv))
  (let [code (run args)]
    (flush)
    (shutdown-agents)
    (System/exit code)))
