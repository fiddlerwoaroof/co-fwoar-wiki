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
            [wiki.cli :as cli]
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
      (for [[rel raw] wiki-raw]
        (text/kept (nss/file rel) :embeddable
                   #(let [s (str/replace raw ann-marker "")]
                      {:path rel :text s :title (text/title-of s (files/stem (files/base-name rel)))})))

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
         :text  (let [f (nss/file dir r)] (text/kept f :embeddable #(index/strip-wikitext (text/read-text f))))
         :title (or title (str/replace (files/stem (files/base-name r)) "_" " "))})

      (for [name (files/children "annotations")
            :when (str/ends-with? name ".md")
            :let [id (files/stem name)
                  {:keys [anchors body]} (ann/read-annotation (nss/file "annotations" name))
                  s  (ann/embeddable-text anchors body id (map second wiki-raw))]
            :when (not= "" (text/strip s))]
        {:path (str "annotations/" name) :text s :title id})))))

(defn- load-cache
  "path -> {:hash :doc-vec :chunk-vecs :chunk-meta} from a prior build. An index
  whose matrices do not have the rows its manifest counts (a run killed between
  its files) is not trusted: nothing is reused from it."
  []
  (if-let [{:keys [manifest docs chunks]} (e/load-index)]
    (if (or (not= (:rows docs) (count (get manifest "docs")))
            (not= (:rows chunks) (count (get manifest "chunks"))))
      (do (binding [*out* *err*]
            (println "embeddings/: the manifest and its matrices disagree; nothing is reused from them"))
          {})
      (into {}
            (map-indexed
             (fn [i d]
               (let [s (get d "chunk_start") n (get d "n_chunks")]
                 [(get d "path") {:hash       (get d "hash")
                                  :title      (get d "title")
                                  :doc-vec    (npy/row docs i)
                                  :chunk-vecs (npy/rows-slice chunks s n)
                                  :chunk-meta (subvec (get manifest "chunks") s (+ s n))}]))
             (get manifest "docs"))))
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

(def build-spec
  "Structured CLI specification for `wiki build-embeddings`."
  {:doc "build the semantic embedding index (embeddings/); incremental by content hash. Given pages, only those are embedded again (where they changed, or always with --rebuild) and every other document keeps the vectors it has"
   :positionals [{:name "PAGE" :repeat true :doc "a page to embed: a wiki page's ref, a namespaced ref (source:…, raw:…) or a repo-relative path"}]
   :options [{:long "--rebuild" :doc "re-embed every document (or every PAGE given) instead of reusing cached vectors"}]})

(defn- chosen
  "The paths of `docs` the `pages` given name (each a path, a ref, or a wiki page's
  basename), or nil when none are given. A page no document answers to fails."
  [docs pages]
  (when (seq pages)
    (let [by (into {} (mapcat (fn [{:keys [path]}] [[path path] [(e/ref-of path) path]])) docs)
          found (for [p pages] [p (or (by p) (by (str "wiki/" p ".md")))])]
      (when-let [missing (seq (keep (fn [[p f]] (when-not f p)) found))]
        (throw (ex-info (str "no embeddable document for " (str/join ", " missing)) {})))
      (set (map second found)))))

(def semantic-spec
  "Structured CLI specification for `wiki semantic-search`."
  {:doc "dense-vector (cosine) search over chunks, or whole documents"
   :positionals [{:name "QUERY" :required true :repeat true :doc "query terms"}]
   :options [{:short "-n" :arg "N" :type :long :default 8 :doc "maximum hits"}
             {:long "--docs" :doc "rank whole documents instead of chunks"}]})

(def hybrid-spec
  "Structured CLI specification for `wiki hybrid-search`."
  {:doc "fuse BM25 and embedding rankings with Reciprocal Rank Fusion"
   :positionals [{:name "QUERY" :required true :repeat true :doc "query terms"}]
   :options [{:short "-n" :arg "N" :type :long :default 10 :doc "maximum hits"}
             {:long "--k" :arg "K" :type :long :default 60 :doc "RRF smoothing constant"}
             {:long "--w-lexical" :arg "W" :type :double :default 1.0 :doc "lexical (BM25) weight"}
             {:long "--w-semantic" :arg "W" :type :double :default 1.0 :doc "semantic cosine weight"}
             {:long "--candidates" :arg "C" :type :long :default 100 :doc "candidates drawn from each ranker"}]})

(def ^:private nothing-built {:docs [] :chunks [] :doc-rows [] :chunk-rows [] :reused 0 :embedded 0})

(defn- with-document
  "`acc` with one more document: its path, title and hash, and what was embedded
  for it (`result`: {:doc-vec :chunk-vecs :chunk-meta})."
  [acc {:keys [path title]} h result]
  (let [ref   (e/ref-of path)
        di    (count (:docs acc))
        start (count (:chunks acc))
        meta  (:chunk-meta result)]
    (-> acc
        (update :chunks into (map #(assoc % "doc" di "ref" ref "title" title) meta))
        (update :chunk-rows conj (:chunk-vecs result))
        (update :doc-rows conj (:doc-vec result))
        (update :docs conj
                (array-map "path" path "ref" ref "title" title "hash" h
                           "chunk_start" start "n_chunks" (count meta)
                           "n_tokens" (reduce + (map #(get % "n_tokens") meta)))))))

(defn- save!
  "Write what `acc` holds as the index."
  [acc budget]
  (e/save-index!
   (array-map "model" (e/model) "dim" e/dim "max_ctx" e/max-ctx "chunk_token_budget" budget
              "doc_prefix" e/doc-prefix "query_prefix" e/query-prefix
              "n_docs" (count (:docs acc)) "n_chunks" (count (:chunks acc))
              "docs" (:docs acc) "chunks" (:chunks acc))
   (npy/vstack e/dim (:doc-rows acc))
   (npy/vstack e/dim (:chunk-rows acc))))

(defn- so-far
  "What a run that has not ended has to keep: the documents it has been through
  (`acc`), and after them what the index it began with holds of every document it
  has not reached (`cache`, less the paths in `seen`) — under the hash it had, so
  the next run reuses or embeds each as it would have. Saved, it is an index a
  search can use, and the next run embeds only what this one did not get to."
  [acc cache seen]
  (reduce (fn [acc [path {:keys [hash title] :as cached}]]
            (with-document acc {:path path :title (or title (get (first (:chunk-meta cached)) "title"))} hash cached))
          acc
          (sort-by key (remove (fn [[path c]] (or (seen path) (zero? (:rows (:chunk-vecs c))))) cache))))

(def ^:dynamic *keep-every*
  "A build writes what it has so far after this many documents newly embedded, or
  this many milliseconds since it last wrote, whichever is first."
  {:documents 50 :ms 60000})

(defn build!
  "The build-embeddings command: [PAGE...] [--rebuild]. -> exit code.

  Given pages, only they are embedded again ([[facts#63c275c5]]): each where its
  content changed, or always with --rebuild; every other document keeps what the
  index holds of it, changed or not, so one session's run embeds only its own
  pages. A document the index does not yet hold is left out until it is named or
  a run without pages embeds it.

  A run that does not end keeps what it embedded (ticket:4a52e2a0): the index is
  written as the run goes (`*keep-every*`), when a request fails for good, and
  when the process is told to stop (an interrupt from the keyboard, a TERM) — each
  time whole (`so-far`), so the next run embeds only what is still missing."
  [args]
  (cli/handle!
   "build-embeddings" build-spec args
   (fn [{:keys [opts pos]}]
     (let [docs   (gather)
           only   (chosen docs pos)
           cache  (if (and (opts "--rebuild") (nil? only)) {} (load-cache))
           budget (e/chunk-token-budget)
           total  (count docs)
           ;; what has been built, the paths gone through, and how much of it is unwritten
           state  (atom {:acc nothing-built :seen #{} :unkept 0 :kept-at (System/currentTimeMillis) :done false})
           lock   (Object.)
           keep!  (fn [why]
                    (locking lock
                      (let [{:keys [acc seen unkept done]} @state]
                        (when (and (not done) (pos? unkept))
                          (save! (so-far acc cache seen) budget)
                          (swap! state assoc :unkept 0 :kept-at (System/currentTimeMillis))
                          (binding [*out* *err*]
                            (println (str why ": kept " (:embedded acc) " newly embedded document(s) in embeddings/")))))))
           hook   (Thread. ^Runnable (fn [] (try (keep! "stopped") (catch Throwable _ nil))))]
       (.addShutdownHook (Runtime/getRuntime) hook)
       (try
         (doseq [[n d] (map-indexed (fn [i d] [(inc i) d]) docs)]
           (let [cached (get cache (:path d))
                 named? (or (nil? only) (only (:path d)))
                 ;; a document not named keeps what the index holds of it, under its hash then
                 h      (if named? (e/content-hash (:text d)) (:hash cached))
                 reuse? (and cached (pos? (:rows (:chunk-vecs cached)))
                             (or (not named?) (and (= h (:hash cached)) (not (and only (opts "--rebuild"))))))
                 result (cond reuse? cached
                              named? (embed-document d budget))]
             (when (and result (not reuse?))
               (println (str "[" n "/" total "] embed " (:path d) " (" (count (:chunk-meta result)) " chunks)")))
             (swap! state (fn [s]
                            (cond-> (update s :seen conj (:path d))
                              result (update :acc #(-> (with-document % d h result)
                                                       (update (if reuse? :reused :embedded) inc)))
                              (and result (not reuse?)) (update :unkept inc))))
             (let [{:keys [unkept kept-at]} @state]
               (when (or (>= unkept (:documents *keep-every*))
                         (and (pos? unkept) (>= (- (System/currentTimeMillis) kept-at) (:ms *keep-every*))))
                 (keep! "so far")))))
         (catch Throwable t
           (try (keep! "failed") (catch Throwable _ nil))
           (throw t))
         (finally
           (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _ nil))))
       (let [built (locking lock
                     (let [built (:acc @state)]
                       (save! built budget)
                       (swap! state assoc :done true)
                       built))]
         (println (str "\n" (count (:docs built)) " docs · " (count (:chunks built)) " chunks ("
                       (:embedded built) " embedded, " (:reused built) " reused) -> embeddings/"))
         0)))))

;; --------------------------------------------------------------------- search

(defn- no-index []
  (binding [*out* *err*]
    (println "no embeddings/ index — run build-embeddings first"))
  1)

(defn semantic-search
  "The semantic-search command: \"query\" [-n N] [--docs]. Ranks chunks (or whole
  documents) by cosine similarity to the query. -> exit code."
  [args]
  (cli/handle!
   "semantic-search" semantic-spec args
   (fn [{:keys [opts] words :pos}]
     (let [n (or (opts "-n") 8)]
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
         (no-index))))))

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
  (cli/handle!
   "hybrid-search" hybrid-spec args
   (fn [{:keys [opts] words :pos}]
     (let [query      (str/join " " words)
           n          (or (opts "-n") 10)
           candidates (or (opts "--candidates") 100)
           idx        (search/load-index)]
       (if-let [{:keys [manifest chunks]} (e/load-index)]
         (let [lexical  (mapv first (take candidates (search/bm25 query idx)))
               [semantic best] (semantic-doc-ranking query manifest chunks candidates)
               fused    (rrf [lexical semantic]
                             [(or (opts "--w-lexical") 1.0)
                              (or (opts "--w-semantic") 1.0)]
                             (or (opts "--k") 60))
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
         (no-index))))))
