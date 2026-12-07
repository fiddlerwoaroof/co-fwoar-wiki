(ns wiki.graph.commands
  "The graph store's query and health-check commands on the JVM — the same
  commands, options and output as the node CLI (src/wiki/graph/cli.cljs,
  scripts/graph.cjs), run in-process over graph/db.json:

    graph-query '<datalog>' [--in V]... [-n N] [--json]
                | --preset NAME | --presets | --test-presets
                | --facts REF... | --neighbors SEED...
    graph-check [--json] [--only ID,...] [--refs] [--strict] [-n N]

  One difference from the node CLI: table rows that tie are ordered by plain
  string comparison here, by the JavaScript locale's collation there."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.graph.checks :as checks]
            [co.fwoar.moldable.graph :as mg]
            [wiki.graph.core :as g]
            [wiki.graph.store :as store]
            [wiki.namespaces :as nss]
            [wiki.search :as search]))

(defn- plain
  "Clojure data -> JSON-ready data, spelling keywords as the JSON files do: a
  namespaced keyword is \":ns/name\"; a plain keyword map key is its name."
  [x]
  (cond
    (keyword? x) (str x)
    (symbol? x)  (str x)
    (map? x)     (into (array-map)
                       (for [[k v] x]
                         [(cond (and (keyword? k) (nil? (namespace k))) (name k)
                                :else (str k))
                          (plain v)]))
    (coll? x)    (mapv plain x)
    :else        x))

(defn- to-json [x]
  (json/write-str (plain x) :escape-unicode false :escape-slash false))

(defn- fail [code & msg]
  (throw (ex-info (apply str msg) {:exit code})))

(defn- snapshot []
  (or (store/load-db)
      (fail 1 "graph/db.json missing — run: wiki build-graph")))

(defn- vocab []
  (g/vocabulary (json/read-str (slurp (nss/file "graph" "schema.json")))))

(def query-spec
  "Structured CLI specification for `wiki graph-query`."
  {:doc "Datalog over the graph snapshot"
   :usage "'<datalog>' [--in V]... [-n N] [--json] | --preset NAME | --presets | --test-presets | --facts REF... | --neighbors SEED..."
   :positionals [{:name "QUERY" :repeat true :doc "Datalog query, or refs/seeds for --facts / --neighbors"}]
   :options [{:long "--in" :arg "V" :repeat true :doc "query input value (repeatable)"}
             {:short "-n" :long "--limit" :arg "N" :type :long :default 200 :doc "maximum rows"}
             {:long "--json" :doc "emit JSON"}
             {:long "--preset" :arg "NAME" :doc "run a named preset query"}
             {:long "--presets" :doc "list preset queries"}
             {:long "--test-presets" :doc "verify all preset queries succeed"}
             {:long "--facts" :doc "show LLM facts about one or more refs"}
             {:long "--neighbors" :doc "show graph neighbours of seed refs"}]})

(def check-spec
  "Structured CLI specification for `wiki graph-check`."
  {:doc "the graph health report"
   :positionals []
   :options [{:long "--json" :doc "emit JSON report"}
             {:long "--only" :arg "ID,..." :doc "comma-separated check ids"}
             {:long "--refs" :doc "print affected refs only"}
             {:long "--strict" :doc "exit 1 when graph errors are present"}
             {:short "-n" :arg "N" :type :long :default 12 :doc "items per check"}]})

(defn- parse-query-args [args]
  (let [{:keys [pos opts]} (cli/parse "graph-query" query-spec args)]
    {:inputs (vec (cond
                    (or (opts "--facts") (opts "--neighbors")) pos
                    :else (opts "--in")))
     :json   (boolean (opts "--json"))
     :limit  (or (opts "--limit") 200)
     :query  (first pos)
     :preset (opts "--preset")
     :mode   (cond
               (opts "--presets")      :list
               (opts "--test-presets") :test
               (opts "--facts")        :facts
               (opts "--neighbors")    :neighbors
               :else                   :query)}))

(defn- cell
  "One result value as text; entity columns print as their :node/ref."
  [db v entity?]
  (cond
    (and entity? (number? v)) (let [info (g/describe db v)] (or (:ref info) (:title info)))
    (or (nil? v) (coll? v))   (to-json v)
    (keyword? v)              (str v)
    (and (float? v) (== v (Math/rint v)) (< (Math/abs (double v)) 1e15)) (str (long v))
    :else                     (str v)))

(defn- numeric? [^String s]
  (or (= "" (str/trim s))
      (try (Double/parseDouble (str/trim s)) true (catch NumberFormatException _ false))))

(defn- number-of [^String s]
  (if (= "" (str/trim s)) 0.0 (Double/parseDouble (str/trim s))))

(defn- compare-rows
  "Numeric last column (counts) descending, else by the whole row's text."
  [a b]
  (let [x (peek a) y (peek b)]
    (if (and (numeric? x) (numeric? y))
      (compare (number-of y) (number-of x))
      (compare (str/join "\t" a) (str/join "\t" b)))))

(defn- print-table [db {:keys [info rows]} limit]
  (let [cols (:columns info)
        rows (->> rows
                  (mapv (fn [r] (vec (map-indexed (fn [i v] (cell db v (:entity (get cols i)))) r))))
                  (sort compare-rows))]
    (when (seq cols) (println (str/join "\t" (map :name cols))))
    (doseq [r (take limit rows)] (println (str/join "\t" r)))
    (when (> (count rows) limit)
      (println (str "… " (- (count rows) limit) " more (use -n)")))
    (binding [*out* *err*]
      (println (str (count rows) " row" (when (not= 1 (count rows)) "s"))))))

(defn- query* [args]
  (let [{:keys [inputs limit mode preset] :as o} (parse-query-args args)]
    (case mode
      :list (doseq [p g/presets]
              (println (str (:name p) "\n  " (str/replace (:q p) "\n" "\n  ") "\n")))
      :neighbors (println (to-json (take limit (g/neighbors (snapshot) (vocab) inputs))))
      :facts (println (to-json (g/llm-facts (snapshot) (vocab) inputs)))
      :test (let [db (snapshot)
                  failed (reduce
                          (fn [failed p]
                            (try
                              (let [n (count (:rows (g/execute db (:q p) (:inputs p []))))]
                                (println (format "ok   %5d  %s" n (:name p)))
                                failed)
                              (catch Exception e
                                (println (str "FAIL        " (:name p) ": " (ex-message e)))
                                (inc failed))))
                          0 g/presets)]
              (when (pos? failed) (fail 1)))
      :query (let [p   (when preset
                         (or (first (filter #(str/starts-with? (str/lower-case (:name %))
                                                               (str/lower-case preset))
                                            g/presets))
                             (fail 2 "no preset matching \"" preset "\" (see --presets)")))
                   src (if p (:q p) (:query o))
                   inputs (if (and p (empty? inputs)) (:inputs p []) inputs)
                   _   (when-not src
                         (fail 2 "usage: wiki graph-query [--in VALUE]... [--json] [-n N] "
                               "'<datalog>' | --preset NAME | --presets"))
                   db  (snapshot)
                   ;; the operator's CLI: wiki/search over everything
                   result (try (binding [mg/*granted* (search/grant (constantly true))]
                                 (g/execute db src inputs))
                               (catch Exception e (fail 1 "query error: " (ex-message e))))]
               (if (:json o)
                 (println (to-json (:res result)))
                 (print-table db result limit))))))

(defn query-text
  "Run a Datalog query for a tool call -> TSV (header + rows, at most `limit`)
  followed by \"(N rows)\", or \"error: ...\". `may-read?` (ref -> bool, the
  caller's capability) bounds the functions granted to the query — `wiki/search`
  drops what the caller may not read."
  [q inputs limit may-read?]
  (try
    (let [db     (snapshot)
          result (binding [mg/*granted* (search/grant may-read?)]
                   (g/execute db q inputs))
          err    (java.io.StringWriter.)
          table  (binding [*err* err] (with-out-str (print-table db result limit)))]
      (str/trim (str (str/trimr table) "\n(" (str/trim (str err)) ")")))
    (catch Exception e
      (str "error: " (if (:exit (ex-data e)) (ex-message e) (str "query error: " (ex-message e)))))))

(def ^:private mark {"error" "ERROR" "warn" "warn " "info" "info "})

(defn- check* [args]
  (let [{:keys [opts]} (cli/parse "graph-check" check-spec args)
        only    (some-> (opts "--only") (str/split #","))
        limit   (or (opts "-n") 12)
        results (checks/run (snapshot) {:only only})
        total   (fn [level] (reduce + (for [r results :when (= level (:level r))] (count (:items r)))))]
    (cond
      (opts "--refs")
      (let [refs (distinct (mapcat #(map :ref (:items %)) results))]
        (println (if (opts "--json") (to-json refs) (str/join "\n" refs))))

      (opts "--json") (println (to-json results))

      :else
      (do
        (doseq [r results :when (seq (:items r))]
          (println (str (mark (:level r)) " " (:title r) " (" (count (:items r)) ")"))
          (println (str "      → " (:hint r)))
          (doseq [it (take limit (:items r))]
            (println (str "      " (:ref it) (when (seq (:detail it)) (str "  — " (:detail it))))))
          (when (> (count (:items r)) limit)
            (println (str "      … " (- (count (:items r)) limit) " more (-n N)"))))
        (println (str "graph: " (total "error") " error(s), " (total "warn") " warning(s)"))
        (when (and (opts "--strict") (pos? (total "error"))) (fail 1))))))

(defn- run* [f spec cmd-name args]
  (try
    (cli/handle! cmd-name spec args (fn [_] (f args) 0))
    (catch clojure.lang.ExceptionInfo e
      (if-let [code (:exit (ex-data e))]
        (do (when (seq (ex-message e))
              (binding [*out* *err*] (println (ex-message e))))
            code)
        (throw e)))))

(defn query [args] (run* query* query-spec "graph-query" args))
(defn check [args] (run* check* check-spec "graph-check" args))
