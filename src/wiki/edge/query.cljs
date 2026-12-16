(ns wiki.edge.query
  "A mirrored share's search and graph queries, answered in the Worker from the
  share's own graph.json and search.json (pulled with the rest of its sitemap), so
  they work while the laptop sleeps (wiki page share-edge-mirror).

  Graph queries run the server's own code: wiki.graph.api/graph-call over the
  share's cut-down snapshot, wiki.views for rendering. Search is a port of
  wiki.fold and wiki.search's BM25 (the same arithmetic and tie order) over the
  share's slice of the search index, which carries each term's corpus-wide
  document frequency. Like the laptop's answer to a share, it is lexical only."
  (:require [datascript.built-ins]
            [datascript.core :as d]
            [datascript.query]
            [wiki.graph.api :as api]
            [co.fwoar.moldable.graph :as mg]
            [wiki.graph.core :as g]
            [wiki.namespaces :as nss]))

;; What a query may call, as on the JVM (wiki.graph.core): only the listed
;; built-ins and aggregates, plus whatever the caller grants for one call
;; (*granted*: here `wiki/search`). ClojureScript's datascript resolves no other
;; symbol at all (its resolve-sym is nil), so the hook is installed here; the
;; checks below make the module refuse to load if either change did not take.
(set! datascript.built-ins/query-fns (select-keys datascript.built-ins/query-fns g/query-fns))
(set! datascript.built-ins/aggregates (select-keys datascript.built-ins/aggregates g/query-aggregates))
(set! (.-resolve_sym ^js datascript.query) (fn [sym] (get mg/*granted* sym)))

(let [calls? (fn [q] (try (some? (d/q q (d/empty-db))) (catch :default _ false)))]
  (when (or (calls? '[:find ?x . :in $ :where [(rand-int 5) ?x]])
            (not (calls? '[:find ?x . :in $ :where [(inc 1) ?x]]))
            (not (binding [mg/*granted* {'wiki/probe (constantly 1)}]
                   (calls? '[:find ?x . :in $ :where [(wiki/probe) ?x]]))))
    (throw (js/Error. "wiki.edge.query: the limits on what a query may call did not take effect"))))

;; ---------------------------------------------------------------------- fold

(def ^:private multigraph
  {"ä" "ae" "ö" "oe" "ü" "ue" "ß" "ss" "æ" "ae" "œ" "oe"})

(def ^:private combining?
  "Does a code point have a non-zero canonical combining class? As wiki.fold
  decides it: placed after U+0345 (class 240, the highest in use), a character is
  moved in front of it by NFD exactly when its own class is non-zero and lower."
  (memoize
   (fn [cp]
     (or (= cp 0x345)
         (let [probe (str "ͅ" (js/String.fromCodePoint cp))]
           (not= probe (.normalize probe "NFD")))))))

(defn fold
  "Lowercase, expand ligature/umlaut multigraphs, strip remaining diacritics
  (wiki.fold/fold)."
  [s]
  (let [s (.toLowerCase (.normalize (str s) "NFC"))
        s (.normalize (apply str (map #(get multigraph % %) s)) "NFKD")]
    (apply str (for [c (js/Array.from s)
                     :let [cp (.codePointAt c 0)]
                     :when (or (< cp 0x300) (not (combining? cp)))]
                 c))))

(defn tokenize [s] (re-seq #"[a-z0-9]+" (fold s)))

;; -------------------------------------------------------------------- search

(def ^:private prefix-weight 0.6)
(def ^:private substring-weight 0.35)
(def ^:private max-expansions 60)
(def ^:private candidates 100)

(defn- lower-bound [^js vocab term]
  (loop [lo 0, hi (.-length vocab)]
    (if (< lo hi)
      (let [mid (unsigned-bit-shift-right (+ lo hi) 1)]
        (if (< (aget vocab mid) term) (recur (inc mid) hi) (recur lo mid)))
      lo)))

(defn- expand-term
  "Index terms matching one query token -> [[term weight] ...] (wiki.search)."
  [term ^js vocab ^js postings]
  (let [exact  (if (.hasOwnProperty postings term) [[term 1.0]] [])
        n      (.-length vocab)
        prefix (loop [i (lower-bound vocab term), out []]
                 (if (and (< i n) (< (count out) (- max-expansions (count exact)))
                          (.startsWith (aget vocab i) term))
                   (recur (inc i) (if (= (aget vocab i) term) out (conj out [(aget vocab i) prefix-weight])))
                   out))
        out    (into exact prefix)]
    (if (and (empty? out) (>= (count term) 3))
      (->> (array-seq vocab)
           (filter #(.includes % term))
           (take max-expansions)
           (mapv (fn [v] [v substring-weight])))
      out)))

(defn bm25
  "Rank the share's documents for a query -> [[path score] ...], best first
  (wiki.search/bm25; the statistics — documents, average length, each term's
  document frequency — are the share's own, as the laptop's are for a share)."
  [query ^js idx]
  (let [docs     (.-docs idx)
        postings (.-postings idx)
        dfs      (.-df idx)
        vocab    (.-vocab idx)
        n        (.-n_docs idx)
        avgdl    (.-avgdl idx)
        k1       (.-k1 idx)
        b        (.-b idx)
        scores   (js/Map.)] ; insertion-ordered, so ties rank as on the JVM
    (doseq [q (tokenize query)
            [term weight] (expand-term q vocab postings)
            :let [plist (aget postings term)
                  df    (aget dfs term)
                  idf   (js/Math.log (+ 1.0 (/ (+ (- n df) 0.5) (+ df 0.5))))]
            doc (.sort (js/Object.keys plist))
            :let [f    (aget plist doc)
                  norm (* k1 (+ (- 1.0 b) (/ (* b (.-len (aget docs doc))) avgdl)))]]
      (.set scores doc (+ (or (.get scores doc) 0.0)
                          (/ (* (* (* weight idf) f) (+ k1 1.0)) (+ f norm)))))
    (vec (sort-by (fn [[_ s]] (- s)) (map vec (js/Array.from (.entries scores)))))))

(defn search
  "The viewer's search over a share -> its JSON-ready answer, shaped as
  wiki.web/search answers a share (lexical only: a share cannot embed)."
  [^js idx q mode n]
  (let [mode (if (#{"hybrid" "semantic" "lexical"} mode) mode "hybrid")
        n    (max 1 (min 50 (or n 12)))
        why  "this capability does not allow 'embed'"]
    (if (= mode "semantic")
      {"mode" mode "hits" [] "error" why}
      (let [lexical (take candidates (bm25 q idx))
            docs    (.-docs idx)]
        (cond-> {"mode" mode
                 "hits" (vec (map-indexed
                              (fn [i [path score]]
                                (let [doc (aget docs path)]
                                  {"path" path "ref" (or (.-ref doc) path)
                                   "title" (or (not-empty (.-title doc)) path)
                                   "score" score "ranks" {"bm25" i}}))
                              (take n lexical)))}
          (= mode "hybrid") (assoc "lexical_only" why))))))

(defn search-grant
  "`wiki/search` for graph queries (wiki.search/grant), over the share's index."
  [^js idx]
  {'wiki/search
   (fn search-fn
     ([q] (search-fn q 50))
     ([q n]
      (if idx
        (->> (bm25 (str q) idx)
             (take (max 1 (min 500 n)))
             (mapv (fn [[path score]] [path score])))
        [])))})

;; --------------------------------------------------------------------- loading

(defonce ^:private cache (atom {}))

(defn- remember! [k v]
  (swap! cache #(assoc (if (> (count %) 12) {} %) k v))
  v)

(defn ^:async load-blob
  "A mirrored file's parsed JSON, cached per share and content hash; nil when the
  share's manifest has no such file. `prepare` turns the parsed JSON into what is
  cached."
  [^js env name ^js manifest path prepare]
  (when-let [entry (aget manifest path)]
    (let [k [name path (.-sha256 entry)]]
      (or (get @cache k)
          (when-let [obj (await (.get (.-BUCKET env) (str "shares/" name "/blobs/" (.-sha256 entry))))]
            (remember! k (prepare (await (.json obj)))))))))

(defn prepare-search [^js idx]
  (set! (.-vocab idx) (.sort (js/Object.keys (.-postings idx))))
  idx)

(defn prepare-graph [^js snap]
  {:db     (d/from-serializable (.-db snap))
   :built  (.-built snap)
   :stats  (js->clj (.-stats snap))
   :schema (js->clj (.-schema snap))})

(defn prepare-namespaces [^js nss]
  (js->clj nss :keywordize-keys true))

(defn graph
  "Run one graph function -> {:status :body} (body JSON-ready)."
  [snapshot namespaces ^js search-idx fname args]
  (try
    (binding [nss/*namespaces* namespaces]
      {:status 200
       :body {"built" (:built snapshot)
              "result" (api/graph-call snapshot fname args (search-grant search-idx))}})
    (catch :default e
      {:status (or (:status (ex-data e)) 400)
       :body {"error" (or (ex-message e) (str e))}})))
