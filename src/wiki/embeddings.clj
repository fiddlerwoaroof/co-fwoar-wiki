(ns wiki.embeddings
  "Build the semantic embedding index over wiki/, sources/, raw/ (text and
  markdown), the federated wiki caches, and annotations/, and search it.

  Each document is split into overlapping token windows that fit the model's
  512-token context (wiki.embed/chunk-sliding), every chunk is embedded with the
  \"search_document: \" prefix, and a document-level vector is formed as the
  token-weighted mean of its chunk vectors, L2-normalized. Incremental by content
  hash: documents whose prepared text is unchanged reuse their stored vectors.

  Ports of scripts/build_embeddings.py, semantic_search.py and hybrid_search.py."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.annotations :as ann]
            [wiki.embed :as e]
            [wiki.files :as files]
            [wiki.index :as index]
            [wiki.namespaces :as nss]
            [wiki.npy :as npy]
            [wiki.search :as search]
            [wiki.text :as text]))

(def ^:private ann-marker #"\[\[[<>]ann:[^\]]+\]\]")

(defn gather
  "Every embeddable document: {:path :text :title}, prepared (markup-light)."
  []
  (let [wiki-raw (vec (for [name (files/children "wiki") :when (str/ends-with? name ".md")]
                        [(str "wiki/" name) (text/read-text (nss/file "wiki" name))]))]
    (vec
     (concat
      (for [[rel raw] wiki-raw
            :let [s (str/replace raw ann-marker "")]]
        {:path rel :text s :title (text/title-of s (files/stem (files/base-name rel)))})

      (for [r (files/walk-files "sources")
            :when (or (str/ends-with? r ".txt") (str/ends-with? r ".md"))]
        {:path (str "sources/" r) :text (text/read-text (nss/file "sources" r)) :title r})

      (for [r (index/raw-text-files)
            :let [s (text/read-text-strict (nss/file "raw" r))]
            :when (and s (not= "" (text/strip s)))]
        {:path (str "raw/" r) :text s :title r})

      (for [ns (nss/federated)
            :let [dir (:directory ns)]
            r (files/walk-files dir)
            :when (str/ends-with? r ".wikitext")
            :let [side  (nss/file dir (str (subs r 0 (- (count r) (count ".wikitext"))) ".json"))
                  title (when (.exists side)
                          (try (let [t (get (json/read-str (slurp side)) "title")]
                                 (when (and t (not= t "")) t))
                               (catch Exception _ nil)))]]
        {:path  (str dir "/" r)
         :text  (index/strip-wikitext (text/read-text (nss/file dir r)))
         :title (or title (str/replace (files/stem (files/base-name r)) "_" " "))})

      (for [name (files/children "annotations")
            :when (str/ends-with? name ".md")
            :let [id (files/stem name)
                  {:keys [anchors body]} (ann/read-annotation (nss/file "annotations" name))
                  s  (ann/embeddable-text anchors body id (map second wiki-raw))]
            :when (not= "" (text/strip s))]
        {:path (str "annotations/" name) :text s :title id})))))

(defn- load-cache
  "path -> {:hash :doc-vec :chunk-vecs :chunk-meta} from a prior build."
  []
  (if-let [{:keys [manifest docs chunks]} (e/load-index)]
    (into {}
          (map-indexed
           (fn [i d]
             (let [s (get d "chunk_start") n (get d "n_chunks")]
               [(get d "path") {:hash       (get d "hash")
                                :doc-vec    (npy/row docs i)
                                :chunk-vecs (npy/rows-slice chunks s n)
                                :chunk-meta (subvec (get manifest "chunks") s (+ s n))}]))
           (get manifest "docs")))
    {}))

(defn- embed-document
  "Chunk and embed one document -> {:doc-vec :chunk-vecs :chunk-meta}, or nil when
  it has no tokens."
  [{:keys [path text title]} budget]
  (let [pieces (e/chunk-sliding text budget)]
    (when (seq pieces)
      (let [texts  (mapv first pieces)
            counts (mapv second pieces)
            cvecs  (e/embed texts)
            ^floats data (:data cvecs)
            sum    (float-array e/dim)]
        ;; token-weighted sum of the chunk vectors, accumulated chunk by chunk
        (dotimes [i (count texts)]
          (let [w (float (nth counts i))]
            (dotimes [j e/dim]
              (aset sum j (float (+ (aget sum j) (float (* (aget data (+ (* i e/dim) j)) w))))))))
        {:doc-vec    (:data (npy/l2norm! (npy/matrix 1 e/dim sum)))
         :chunk-vecs cvecs
         :chunk-meta (vec (map-indexed
                           (fn [j t]
                             (array-map "doc" 0 "ref" (e/ref-of path) "title" title "ord" j
                                        "heading" (e/heading-of t) "n_tokens" (nth counts j)
                                        "preview" (e/preview t)))
                           texts))}))))

(defn build!
  "The build-embeddings command: [--rebuild]. -> exit code."
  [args]
  (let [cache  (if (some #{"--rebuild"} args) {} (load-cache))
        budget (e/chunk-token-budget)
        docs   (gather)
        total  (count docs)
        built
        (reduce
         (fn [acc [n d]]
           (let [h      (e/content-hash (:text d))
                 cached (get cache (:path d))
                 reuse? (and cached (= h (:hash cached)) (pos? (:rows (:chunk-vecs cached))))
                 result (if reuse? cached (embed-document d budget))]
             (if-not result
               acc
               (let [ref   (e/ref-of (:path d))
                     di    (count (:docs acc))
                     start (count (:chunks acc))
                     meta  (:chunk-meta result)]
                 (when-not reuse?
                   (println (str "[" n "/" total "] embed " (:path d) " (" (count meta) " chunks)")))
                 (-> acc
                     (update (if reuse? :reused :embedded) inc)
                     (update :chunks into (map #(assoc % "doc" di "ref" ref "title" (:title d)) meta))
                     (update :chunk-rows conj (:chunk-vecs result))
                     (update :doc-rows conj (:doc-vec result))
                     (update :docs conj
                             (array-map "path" (:path d) "ref" ref "title" (:title d) "hash" h
                                        "chunk_start" start "n_chunks" (count meta)
                                        "n_tokens" (reduce + (map #(get % "n_tokens") meta)))))))))
         {:docs [] :chunks [] :doc-rows [] :chunk-rows [] :reused 0 :embedded 0}
         (map-indexed (fn [i d] [(inc i) d]) docs))]
    (e/save-index!
     (array-map "model" (e/model) "dim" e/dim "max_ctx" e/max-ctx "chunk_token_budget" budget
                "doc_prefix" e/doc-prefix "query_prefix" e/query-prefix
                "n_docs" (count (:docs built)) "n_chunks" (count (:chunks built))
                "docs" (:docs built) "chunks" (:chunks built))
     (npy/vstack e/dim (:doc-rows built))
     (npy/vstack e/dim (:chunk-rows built)))
    (println (str "\n" (count (:docs built)) " docs · " (count (:chunks built)) " chunks ("
                  (:embedded built) " embedded, " (:reused built) " reused) -> embeddings/"))
    0))

;; --------------------------------------------------------------------- search

(defn- parse-args
  "Split args into [options positional]; `valued` names the options taking a value."
  [args valued]
  (loop [xs args, opts {}, pos []]
    (if-let [a (first xs)]
      (cond
        (valued a)                 (recur (drop 2 xs) (assoc opts a (second xs)) pos)
        (str/starts-with? a "--")  (recur (rest xs) (assoc opts a true) pos)
        :else                      (recur (rest xs) opts (conj pos a)))
      [opts pos])))

(defn- no-index []
  (binding [*out* *err*]
    (println "no embeddings/ index — run build-embeddings first"))
  1)

(defn semantic-search
  "The semantic-search command: \"query\" [-n N] [--docs]. Ranks chunks (or whole
  documents) by cosine similarity to the query. -> exit code."
  [args]
  (let [[opts words] (parse-args args #{"-n"})
        n (parse-long (get opts "-n" "8"))]
    (if-let [{:keys [manifest docs chunks]} (e/load-index)]
      (let [qv    (e/embed-query (str/join " " words))
            m     (if (opts "--docs") docs chunks)
            sims  (npy/mat-vec m qv)
            order (take n (npy/argsort-desc sims))]
        (doseq [[rank i] (map-indexed vector order)]
          (if (opts "--docs")
            (let [d (nth (get manifest "docs") i)]
              (println (format "%2d. %.3f  [[%s]]  %s" (inc rank) (aget sims i) (get d "ref") (get d "title"))))
            (let [c (nth (get manifest "chunks") i)]
              (println (format "%2d. %.3f  [[%s]]%s" (inc rank) (aget sims i) (get c "ref")
                               (if (seq (get c "heading")) (str " › " (get c "heading")) "")))
              (println (str "      " (get c "title")))
              (println (str "      " (get c "preview") "\n")))))
        0)
      (no-index))))

(defn semantic-doc-ranking
  "Rank documents by their best chunk -> [paths, {path best-chunk}]. A long query
  is embedded as several vectors and each chunk scored by its best match to any of
  them, so the ranking is the union of what every part of the query retrieves."
  [query manifest chunks candidates]
  (let [qm    (e/embed-query-multi query)
        sims  (reduce (fn [^floats best k]
                        (let [^floats s (npy/mat-vec chunks (npy/row qm k))]
                          (if best
                            (do (dotimes [i (alength s)]
                                  (when (> (aget s i) (aget best i)) (aset best i (aget s i))))
                                best)
                            s)))
                      nil
                      (range (:rows qm)))
        metas (get manifest "chunks")
        mdocs (get manifest "docs")]
    (loop [order (npy/argsort-desc sims), paths [], best {}]
      (if (or (empty? order) (>= (count paths) candidates))
        [paths best]
        (let [i     (first order)
              chunk (nth metas i)
              path  (get (nth mdocs (get chunk "doc")) "path")]
          (if (contains? best path)
            (recur (rest order) paths best)
            (recur (rest order) (conj paths path)
                   (assoc best path (assoc chunk "score" (double (aget ^floats sims i)))))))))))

(defn rrf
  "Reciprocal Rank Fusion: [[key score] ...] over several ranked lists, in first-seen
  order (BM25 and cosine scores are on incompatible scales, so fuse by rank)."
  [rankings weights k]
  (let [fused (java.util.LinkedHashMap.)]
    (doseq [[weight ranking] (map vector weights rankings)
            [rank key] (map-indexed vector ranking)]
      (.put fused key (+ (double (.getOrDefault fused key 0.0))
                         (/ (double weight) (+ (double k) rank 1.0)))))
    (mapv (fn [en] [(key en) (val en)]) fused)))

(defn hybrid-search
  "The hybrid-search command: \"query\" [-n N] [--k K] [--w-lexical W]
  [--w-semantic W] [--candidates C]. -> exit code."
  [args]
  (let [[opts words] (parse-args args #{"-n" "--k" "--w-lexical" "--w-semantic" "--candidates"})
        query      (str/join " " words)
        n          (parse-long (get opts "-n" "10"))
        candidates (parse-long (get opts "--candidates" "100"))
        idx        (search/load-index)]
    (if-let [{:keys [manifest chunks]} (e/load-index)]
      (let [lexical  (mapv first (take candidates (search/bm25 query idx)))
            [semantic best] (semantic-doc-ranking query manifest chunks candidates)
            fused    (rrf [lexical semantic]
                          [(parse-double (get opts "--w-lexical" "1.0"))
                           (parse-double (get opts "--w-semantic" "1.0"))]
                          (parse-long (get opts "--k" "60")))
            rank-of  (fn [ranking] (into {} (map-indexed (fn [r p] [p r]) ranking)))
            lex-rank (rank-of lexical)
            sem-rank (rank-of semantic)
            docmeta  (into {} (map (juxt #(get % "path") identity)) (get manifest "docs"))]
        (doseq [[rank [path score]] (map-indexed vector (take n (sort-by (fn [[_ s]] (- (double s))) fused)))]
          (let [meta  (get docmeta path {})
                ref   (or (not-empty (get meta "ref")) (e/ref-of path))
                title (or (not-empty (get meta "title")) (get-in idx ["docs" path "title"] path))
                tags  (cond-> []
                        (lex-rank path) (conj (str "bm25 #" (inc (lex-rank path))))
                        (sem-rank path) (conj (str "vec #" (inc (sem-rank path)))))]
            (println (format "%2d. %.4f  [[%s]]  (%s)" (inc rank) score ref (str/join ", " tags)))
            (println (str "      " title))
            (when-let [chunk (best path)]
              (when (seq (get chunk "heading"))
                (println (str "      › " (get chunk "heading"))))
              (println (str "      " (get chunk "preview"))))
            (println)))
        0)
      (no-index))))
