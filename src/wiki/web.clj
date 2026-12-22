(ns wiki.web
  "The viewer's queries, answered on the server: search (GET /api/search) and the
  graph store (GET /api/graph). The viewer used to download the search index, the
  embeddings and graph/db.json (some 80 MB) and answer these itself; it now holds
  only the small catalog and asks.

  Every answer is bounded by the caller's authority (wiki.server/read-authority):
  `may-read?` drops search hits and `wiki/search` results the caller may not read,
  and the graph is either the whole snapshot (read over every namespace) or, in a
  share, the snapshot cut down to the shared pages (wiki.share/scoped-db).

  Graph results are spelled as the node CLI spells them (wiki.graph.interop/->js): a
  namespaced keyword is \":ns/name\" wherever it appears, a plain keyword used as a
  map key is its name, sets and seqs are arrays."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.ask :as ask]
            [wiki.embeddings :as embeddings]
            [wiki.embed :as e]
            [wiki.graph.api :as api]
            [wiki.graph.derived :as derived]
            [wiki.namespaces :as nss]
            [wiki.search :as search]
            [wiki.views :as views]))

;; ---------------------------------------------------------------------- search

(def ^:private candidates 100)

(defn- ref-of [path] (or (nss/ref-for-path path) path))

(defn search
  "Ranked documents for the viewer's search box -> {\"mode\" \"hits\" [\"lexical_only\"]}.
  `mode` is \"hybrid\" (BM25 + embeddings fused by rank, k=60), \"semantic\" or
  \"lexical\". Each hit: {\"path\" \"ref\" \"title\" \"score\" \"ranks\" {\"bm25\" i \"vec\" j}
  [\"chunk\" {\"heading\" \"preview\"}]} (ranks 0-based, present for the rankers the
  hit came from; chunk is the best-matching passage). When the semantic side can't
  run — `semantic?` false (no `embed` authority), or the embedder or index is
  unavailable — hybrid falls back to lexical and says why in \"lexical_only\";
  semantic answers no hits and says why in \"error\"."
  [q {:keys [mode n may-read? semantic? index] :or {mode "hybrid" n 12 may-read? (constantly true) semantic? true}}]
  (let [mode     (if (#{"hybrid" "semantic" "lexical"} mode) mode "hybrid")
        n        (max 1 (min 50 n))
        readable (fn [path] (may-read? (ref-of path)))
        ;; `index`: the index to look in, where it is not the whole one (a share's own)
        idx      (when (not= mode "semantic")
                   (or index (ask/cached :search (nss/file "search-index.json") search/load-index)))
        lexical  (when idx
                   (vec (take candidates (filter (comp readable first) (search/bm25 q idx)))))
        [sem why] (when (not= mode "lexical")
                    (if-not semantic?
                      [nil "this capability does not allow 'embed'"]
                      (try
                        (let [f (nss/file "embeddings" "manifest.json")
                              {:keys [manifest chunks]}
                              (or (when (.exists f) (ask/cached :embeddings f e/load-index))
                                  (throw (ex-info "no embeddings index (run build-embeddings)" {})))
                              [paths best] (embeddings/semantic-doc-ranking q manifest chunks candidates)
                              paths (filterv readable paths)]
                          [{:paths paths :best best
                            :titles (into {} (for [doc (get manifest "docs")]
                                               [(get doc "path") (get doc "title")]))}
                           nil])
                        (catch Exception exc [nil (or (ex-message exc) (str exc))]))))
        lex-rank (into {} (map-indexed (fn [i [p]] [p i]) lexical))
        sem-rank (into {} (map-indexed (fn [i p] [p i]) (:paths sem)))
        ranked   (case mode
                   "lexical"  (take n lexical)
                   "semantic" (take n (for [p (:paths sem)] [p (get-in sem [:best p "score"])]))
                   (if sem
                     (take n (sort-by (comp - second)
                                      (embeddings/rrf [(mapv first lexical) (:paths sem)] [1.0 1.0] 60)))
                     (take n lexical)))
        docs     (get idx "docs")
        hit      (fn [[path score]]
                   (let [chunk (get-in sem [:best path])]
                     (cond-> {"path"  path
                              "ref"   (ref-of path)
                              "title" (or (not-empty (get-in docs [path "title"]))
                                          (not-empty (get-in sem [:titles path]))
                                          path)
                              "score" (double (or score 0.0))
                              "ranks" (cond-> {}
                                        (lex-rank path) (assoc "bm25" (lex-rank path))
                                        (sem-rank path) (assoc "vec" (sem-rank path)))}
                       chunk (assoc "chunk" {"heading" (get chunk "heading" "")
                                             "preview" (get chunk "preview" "")}))))]
    (cond-> {"mode" mode "hits" (mapv hit ranked)}
      (and why (= mode "hybrid")) (assoc "lexical_only" why)
      (and why (= mode "semantic")) (assoc "error" why))))

(defn search-view
  "A search, with what the viewer's result cards show of each hit (shaped by
  wiki.views/search-hits, which a browser shares) -> {:mode :lexical-only :error
  :hits [...]}. `opts` as `search`, and :snapshot (the graph, for the facets; nil
  leaves them out)."
  [q {:keys [mode snapshot] :as opts}]
  (let [mode (if (#{"hybrid" "semantic" "lexical"} mode) mode "hybrid")]
    (assoc (views/search-hits (search q (assoc opts :mode mode :n 12))
                              {:docs (get (derived/current "catalog.json") "docs")
                               :db   (:db snapshot)
                               :text (fn [path]
                                       (let [f (nss/file path)]
                                         (when (.isFile f) (slurp f :encoding "UTF-8"))))})
           :mode mode)))

;; ----------------------------------------------------------------------- graph

(def ->json
  "Clojure data -> JSON-ready data (wiki.graph.api/->json)."
  api/->json)

(defn load-snapshot
  "graph/db.json -> {:db :built :stats :schema :present}, once per version of the file
  (:present, what the snapshot is of: its \"head\" the commit)."
  []
  (let [f (nss/file "graph" "db.json")]
    (when (.exists f)
      (ask/cached :graph-snapshot f
                  (fn []
                    (let [snap (json/read-str (slurp f))]
                      {:db     (d/from-serializable (get snap "db"))
                       :built  (get snap "built")
                       :stats  (get snap "stats")
                       :schema (get snap "schema")
                       :present (get snap "present")}))))))

(defn graph-call
  "Run one of the viewer's graph functions over `snapshot` -> a JSON-ready result
  (wiki.graph.api/graph-call, shared with the share edge mirror's Worker)."
  [snapshot fname args grant]
  (api/graph-call snapshot fname args grant))

(defn parse-args
  "The args query parameter: a JSON array (absent -> [])."
  [s]
  (if (str/blank? s)
    []
    (let [v (json/read-str s)]
      (if (sequential? v) (vec v) (throw (ex-info "args must be a JSON array" {:status 400}))))))
