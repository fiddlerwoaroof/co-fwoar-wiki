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

(defn- parse-query-args [args]
  (loop [xs (seq args)
         o  {:inputs [] :json false :limit 200 :query nil :preset nil :mode :query}]
    (if-not xs
      o
      (let [a (first xs), more (next xs)]
        (cond
          (= a "--in")           (recur (next more) (update o :inputs conj (first more)))
          (= a "--json")         (recur more (assoc o :json true))
          (#{"-n" "--limit"} a)  (recur (next more) (assoc o :limit (parse-long (first more))))
          (= a "--preset")       (recur (next more) (assoc o :preset (first more)))
          (= a "--presets")      (recur more (assoc o :mode :list))
          (= a "--test-presets") (recur more (assoc o :mode :test))
          (= a "--facts")        (recur more (assoc o :mode :facts))
          (= a "--neighbors")    (recur more (assoc o :mode :neighbors))
          (#{:facts :neighbors} (:mode o)) (recur more (update o :inputs conj a))
          :else                  (recur more (assoc o :query a)))))))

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

(defn- opt [args f]
  (second (drop-while #(not= f %) args)))

(defn- check* [args]
  (let [flag?   (fn [f] (boolean (some #{f} args)))
        only    (some-> (opt args "--only") (str/split #","))
        limit   (parse-long (or (opt args "-n") "12"))
        results (checks/run (snapshot) {:only only})
        total   (fn [level] (reduce + (for [r results :when (= level (:level r))] (count (:items r)))))]
    (cond
      (flag? "--refs")
      (let [refs (distinct (mapcat #(map :ref (:items %)) results))]
        (println (if (flag? "--json") (to-json refs) (str/join "\n" refs))))

      (flag? "--json") (println (to-json results))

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
        (when (and (flag? "--strict") (pos? (total "error"))) (fail 1))))))

(defn- run* [f args]
  (try
    (f args)
    0
    (catch clojure.lang.ExceptionInfo e
      (if-let [code (:exit (ex-data e))]
        (do (when (seq (ex-message e))
              (binding [*out* *err*] (println (ex-message e))))
            code)
        (throw e)))))

(defn query [args] (run* query* args))
(defn check [args] (run* check* args))
