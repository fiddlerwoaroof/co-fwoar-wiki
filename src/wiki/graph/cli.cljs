(ns wiki.graph.cli
  "The graph store's node CLI, compiled to scripts/graph.cjs:

    node scripts/graph.cjs snapshot [--strict] [--quiet] [--check FILE.json]
    node scripts/graph.cjs query    '<datalog>' [--in V]... [-n N] [--json]
                                    | --preset NAME | --presets | --test-presets
                                    | --facts REF... | --neighbors SEED...
    node scripts/graph.cjs check    [--json] [--only ID,...] [--refs] [--strict] [-n N]

  snapshot applies graph/schema.json, graph/transactions.json (the deterministic
  pipeline, scripts/build_graph.py) and graph/llm/*.json (one LLM transaction per
  ingest, filename order) and writes the cache graph/db.json; query and check read
  that cache. Python reaches all three through scripts/graph_store.py."
  (:require ["node:fs" :as fs]
            ["node:path" :as path]
            [clojure.string :as str]
            [datascript.core :as d]
            [wiki.graph.checks :as checks]
            [wiki.graph.core :as g]
            [wiki.graph.interop :refer [->js load-db]]
            [wiki.namespace-set :as nset]))

;; The compiled file lives in scripts/, one level below the repo root.
(def root (path/join js/__dirname ".."))
(def graph-dir (path/join root "graph"))

(defn- read-json [p]
  (js/JSON.parse (fs/readFileSync p "utf8")))

(defn- out [& xs] (js/console.log (apply str xs)))
(defn- err [& xs] (js/console.error (apply str xs)))

(defn- json [x] (js/JSON.stringify (->js x)))

(defn- fail
  "Abort with a message on stderr and an exit code."
  [code & msg]
  (throw (ex-info (apply str msg) {:exit code})))

(defn- flag? [args f] (boolean (some #{f} args)))

(defn- opt [args f]
  (let [i (.indexOf (to-array args) f)]
    (when (>= i 0) (nth args (inc i) nil))))

(defn- plural [n word]
  (str n " " word (when (not= n 1) "s")))

;; ------------------------------------------------------------------- snapshot

(defn- read-inputs
  "Everything build-db needs, read from disk -> {:schema-js :schema :namespaces
  :pipeline :llm-files :warnings}."
  []
  (let [tx-path   (path/join graph-dir "transactions.json")
        _         (when-not (fs/existsSync tx-path)
                    (fail 1 "graph/transactions.json missing — run: "
                          "uv run python scripts/build_graph.py"))
        schema-js (read-json (path/join graph-dir "schema.json"))
        meta-path (path/join graph-dir "meta.json")
        committed (if (fs/existsSync meta-path)
                    (get (js->clj (read-json meta-path)) "llm_committed" {})
                    {})
        llm-dir   (path/join graph-dir "llm")
        names     (if (fs/existsSync llm-dir)
                    (sort (filter #(str/ends-with? % ".json") (fs/readdirSync llm-dir)))
                    [])
        files     (for [f names
                        :let [file (str "graph/llm/" f)]]
                    (try
                      {:file      file
                       :data      (js->clj (read-json (path/join llm-dir f)))
                       :committed (get committed file)}
                      (catch :default e
                        {:warning (str file ": invalid JSON (" (ex-message e)
                                       ") — skipped")})))]
    {:schema-js  schema-js
     :schema     (js->clj schema-js)
     ;; (made as the JVM makes them: wiki.namespace-set)
     :namespaces (let [file (fn [& p] (let [f (apply path/join root p)] (when (fs/existsSync f) (js->clj (read-json f)))))]
                   (nset/compose {:legacy (file "namespaces.json")
                                  :datas  (concat (map :data (remove :warning files)) [(file "graph" "stage.json")])
                                  :types  (or (get (file "graph" "types.json") "types") {})}))
     :pipeline   (js->clj (read-json tx-path))
     :llm-files  (vec (remove :warning files))
     :warnings   (vec (keep :warning files))}))

(defn- check-candidate
  "Dry-run a candidate LLM transaction on top of everything: print its own
  warnings and datom count, write nothing. Exit 1 on warnings or failure. Used by
  scripts/draft_graph_tx.py before it files a draft."
  [inputs check-file]
  (let [data (try (js->clj (read-json check-file))
                  (catch :default e
                    (fail 1 check-file ": invalid JSON (" (ex-message e) ")")))
        rel  (path/relative root check-file)
        base (g/build-db inputs)
        cand (g/build-db
              (assoc inputs :llm-files
                     (conj (vec (remove #(= rel (:file %)) (:llm-files inputs)))
                           {:file rel :data data
                            :committed (.toISOString (js/Date.))})))
        fresh (remove (set (:warnings base)) (:warnings cand))
        rep   (first (filter #(= rel (:file %)) (:llm-report cand)))]
    (doseq [w fresh] (out "warning: " w))
    (out (if rep
           (str rel ": " (:datoms rep) " datoms, " (:minted rep) " minted, "
                (count fresh) " warning(s)")
           (str rel ": not applied")))
    (if (and rep (empty? fresh)) 0 1)))

(defn- snapshot [args]
  (let [inputs (read-inputs)]
    (if-let [check-file (opt args "--check")]
      (check-candidate inputs check-file)
      (let [{:keys [db warnings llm-report]} (g/build-db inputs)
            warnings (into (:warnings inputs) warnings)
            s        (g/stats db)]
        (when-not (flag? args "--quiet")
          (doseq [w warnings] (js/console.warn (str "warning: " w))))
        (fs/writeFileSync
         (path/join graph-dir "db.json")
         (js/JSON.stringify
          #js {:built  (.toISOString (js/Date.))
               :schema (:schema-js inputs)
               :stats  #js {:datoms       (:datoms s)
                            :nodes        (:nodes s)
                            :wiki_pages   (:wiki-pages s)
                            :typed_pages  (:typed-pages s)
                            :pipeline_txs (count (:pipeline inputs))
                            :llm_txs      (count llm-report)
                            :warnings     (count warnings)}
               :llm    (->js llm-report)
               :db     (d/serializable db)}))
        (out "wrote graph/db.json: " (:datoms s) " datoms, " (:nodes s) " nodes; "
             (:typed-pages s) "/" (:wiki-pages s)
             " wiki pages typed by the LLM layer ("
             (count llm-report) " LLM tx" (when (not= 1 (count llm-report)) "s") ", "
             (plural (count warnings) "warning") ")")
        (if (and (flag? args "--strict") (seq warnings)) 1 0)))))

;; ---------------------------------------------------------- query / check: db

(defn- load-snapshot
  "-> {:db :vocab} from graph/db.json."
  []
  (let [p (path/join graph-dir "db.json")]
    (when-not (fs/existsSync p)
      (fail 1 "graph/db.json missing — run: uv run python scripts/build_graph.py"))
    (let [snap (read-json p)]
      {:db    (load-db snap)
       :vocab (g/vocabulary (js->clj (.-schema snap)))})))

;; ---------------------------------------------------------------------- query

(defn- parse-query-args [args]
  (loop [xs (seq args)
         o  {:inputs [] :json false :limit 200 :query nil :preset nil :mode :query}]
    (if-not xs
      o
      (let [a (first xs)
            more (next xs)]
        (cond
          (= a "--in")                  (recur (next more) (update o :inputs conj (first more)))
          (= a "--json")                (recur more (assoc o :json true))
          (#{"-n" "--limit"} a)         (recur (next more) (assoc o :limit (js/Number (first more))))
          (= a "--preset")              (recur (next more) (assoc o :preset (first more)))
          (= a "--presets")             (recur more (assoc o :mode :list))
          (= a "--test-presets")        (recur more (assoc o :mode :test))
          (= a "--facts")               (recur more (assoc o :mode :facts))      ; rest are refs
          (= a "--neighbors")           (recur more (assoc o :mode :neighbors))  ; rest are seeds
          (#{:facts :neighbors} (:mode o)) (recur more (update o :inputs conj a))
          :else                         (recur more (assoc o :query a)))))))

(defn- cell
  "One result value as text; entity columns print as their :node/ref."
  [db v entity?]
  (if (and entity? (number? v))
    (let [info (g/describe db v)]
      (or (:ref info) (:title info)))
    (let [j (->js v)]
      (if (or (nil? j) (object? j) (array? j))
        (js/JSON.stringify j)
        (str j)))))

(defn- compare-rows
  "Numeric last column (counts) descending, else by the whole row's text."
  [a b]
  (let [x (peek a) y (peek b)]
    (if (and (not (js/isNaN x)) (not (js/isNaN y)))
      (- y x)
      (.localeCompare (str/join "\t" a) (str/join "\t" b)))))

(defn- print-table [db {:keys [info rows]} limit]
  (let [cols (:columns info)
        rows (->> rows
                  (mapv (fn [r] (vec (map-indexed
                                      (fn [i v] (cell db v (:entity (get cols i))))
                                      r))))
                  (sort compare-rows))]
    (when (seq cols)
      (out (str/join "\t" (map :name cols))))
    (doseq [r (take limit rows)]
      (out (str/join "\t" r)))
    (when (> (count rows) limit)
      (out "… " (- (count rows) limit) " more (use -n)"))
    (err (plural (count rows) "row"))))

(defn- query [args]
  (let [{:keys [inputs limit mode preset] :as o} (parse-query-args args)]
    (case mode
      :list
      (do (doseq [p g/presets]
            (out (:name p) "\n  " (str/replace (:q p) "\n" "\n  ") "\n"))
          0)

      :neighbors
      (let [{:keys [db vocab]} (load-snapshot)]
        (out (json (take limit (g/neighbors db vocab inputs))))
        0)

      :facts
      (let [{:keys [db vocab]} (load-snapshot)]
        (out (json (g/llm-facts db vocab inputs)))
        0)

      :test
      (let [{:keys [db]} (load-snapshot)
            failed (reduce
                    (fn [failed p]
                      (try
                        (let [n (count (:rows (g/execute db (:q p) (:inputs p []))))]
                          (out "ok   " (.padStart (str n) 5) "  " (:name p))
                          failed)
                        (catch :default e
                          (out "FAIL        " (:name p) ": " (ex-message e))
                          (inc failed))))
                    0
                    g/presets)]
        (if (pos? failed) 1 0))

      :query
      (let [p      (when preset
                     (or (first (filter #(str/starts-with? (str/lower-case (:name %))
                                                           (str/lower-case preset))
                                        g/presets))
                         (fail 2 "no preset matching \"" preset "\" (see --presets)")))
            src    (if p (:q p) (:query o))
            inputs (if (and p (empty? inputs)) (:inputs p []) inputs)
            _      (when-not src
                     (fail 2 "usage: graph.cjs query [--in VALUE]... [--json] [-n N] "
                           "'<datalog>' | --preset NAME | --presets"))
            {:keys [db]} (load-snapshot)
            result (try (g/execute db src inputs)
                        (catch :default e
                          (fail 1 "query error: " (ex-message e))))]
        (if (:json o)
          (out (json (:res result)))
          (print-table db result limit))
        0))))

;; ---------------------------------------------------------------------- check

(def ^:private mark {"error" "ERROR" "warn" "warn " "info" "info "})

(defn- check [args]
  (let [only    (some-> (opt args "--only") (str/split #","))
        limit   (js/Number (or (opt args "-n") 12))
        {:keys [db]} (load-snapshot)
        results (checks/run db {:only only})
        total   (fn [level]
                  (reduce + (map (comp count :items)
                                 (filter #(= level (:level %)) results))))]
    (cond
      (flag? args "--refs")
      (let [refs (distinct (mapcat #(map :ref (:items %)) results))]
        (out (if (flag? args "--json") (json refs) (str/join "\n" refs)))
        0)

      (flag? args "--json")
      (do (out (json results)) 0)

      :else
      (do
        (doseq [r results
                :when (seq (:items r))]
          (out (mark (:level r)) " " (:title r) " (" (count (:items r)) ")")
          (out "      → " (:hint r))
          (doseq [it (take limit (:items r))]
            (out "      " (:ref it)
                 (when (seq (:detail it)) (str "  — " (:detail it)))))
          (when (> (count (:items r)) limit)
            (out "      … " (- (count (:items r)) limit) " more (-n N)")))
        (out "graph: " (total "error") " error(s), " (total "warn") " warning(s)")
        (if (and (flag? args "--strict") (pos? (total "error"))) 1 0)))))

;; ----------------------------------------------------------------------- main

(defn- exit
  "Exit only after stdout has drained. process.exit() right after a large
  console.log truncates piped output at 64 KB (node writes pipes async), which
  would silently break big --json results read by Python."
  [code]
  (set! (.-exitCode js/process) code)
  (.write js/process.stdout "" (fn [] (js/process.exit code))))

(def ^:private usage
  "usage: node scripts/graph.cjs <snapshot|query|check> [options]")

(defn main [& [cmd & args]]
  (exit
   (try
     (case cmd
       "snapshot" (snapshot args)
       "query"    (query args)
       "check"    (check args)
       (fail 2 usage))
     (catch :default e
       (if-let [code (:exit (ex-data e))]
         (do (err (ex-message e)) code)
         (throw e))))))
