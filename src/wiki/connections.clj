(ns wiki.connections
  "Find latent connections between wiki pages from their document embeddings.

  For each wiki page, rank the most similar documents (cosine over
  embeddings/doc.npy) and flag neighbours not already linked from the page —
  candidate links worth adding. Report only; never edits pages. A connection
  counts as already linked if either endpoint links to the other.

  Similarity is target-anchored centered by default, not raw cosine: this corpus
  is heavily and uniformly scholastic, so raw cosine gives every pair an inflated
  floor from vocabulary alone. For each target, the mean of its own --center-n
  nearest raw-cosine neighbours is taken as that page's local \"generic direction\",
  projected out of the target and every candidate, and the rest renormalized
  before ranking (the \"all-but-the-top\" anisotropy correction, fitted per target).
  --raw restores uncentered cosine.

  --discover lists source/raw documents by ascending max similarity to any wiki
  page: ingested material no wiki page yet covers.

  Ports of scripts/connections.py and scripts/distance.py. Similarities agree with
  numpy's to the printed precision, not bit for bit (numpy multiplies matrices
  with BLAS, whose summation order is not reproduced here)."
  (:require [clojure.string :as str]
            [wiki.annotations :as ann]
            [wiki.cli :as cli]
            [wiki.embed :as e]
            [wiki.graph.store :as store]
            [wiki.namespaces :as nss]
            [wiki.npy :as npy]
            [wiki.text :as text]))

(set! *unchecked-math* true)

(def ^:private link #"\[\[([^\]|]+)(?:\|[^\]]*)?\]\]")

(defn target-row
  "Similarity of every document to doc `ti`, anchored on `ti`'s own neighbourhood
  (see the namespace docstring). `raw-row` is ti's raw cosine to every document."
  ^floats [{:keys [rows cols ^floats data]} ^floats raw-row ^long ti ^long center-n]
  (let [rows (long rows) cols (long cols)
        order (take center-n (remove #(= ti (long %)) (npy/argsort-desc raw-row)))
        mu (float-array cols)]
    (doseq [r order]
      (let [off (* (long r) cols)]
        (dotimes [j cols] (aset mu j (float (+ (aget mu j) (aget data (+ off j))))))))
    (let [cnt (float (count order))
          _   (dotimes [j cols] (aset mu j (float (/ (aget mu j) cnt))))
          mn  (float (Math/sqrt (loop [j 0, s (float 0.0)]
                                  (if (< j cols)
                                    (recur (inc j) (float (+ s (float (* (aget mu j) (aget mu j))))))
                                    s))))
          _   (dotimes [j cols] (aset mu j (float (/ (aget mu j) mn))))
          centered (float-array (* rows cols))]
      (dotimes [r rows]
        (let [off (* r cols)
              p   (float (loop [j 0, s (float 0.0)]
                           (if (< j cols)
                             (recur (inc j) (float (+ s (float (* (aget data (+ off j)) (aget mu j))))))
                             s)))]
          (dotimes [j cols]
            (aset centered (+ off j) (float (- (aget data (+ off j)) (float (* p (aget mu j)))))))))
      (let [cm (npy/l2norm! (npy/matrix rows cols centered))]
        (npy/mat-vec cm (npy/row cm ti))))))

(defn canon
  "Canonical ref for comparison: federated titles get underscores; the marker forms
  [[<ann:id]] / [[>ann:id]] normalize to the same ann:<id> ref as a plain citation."
  [ref]
  (let [ref (str/replace (text/strip ref) #"^[<>]+" "")
        [ns rest] (nss/split-ref ref)]
    (str (:prefix ns) (if (:federated ns) (str/replace rest " " "_") rest))))

(defn- linked-refs
  "Refs already linked from a file (empty if it isn't decodable text)."
  [path]
  (let [f (nss/file path)
        s (when (.isFile f) (text/read-text-strict f))]
    (set (when s (remove #(= "" %) (map #(canon (second %)) (re-seq link s)))))))

(defn- graph-index
  "Undirected adjacency over the graph store's ref edges, for --graph."
  []
  (let [edges (store/edges)]
    (when (empty? edges)
      (binding [*out* *err*] (println "graph store unavailable (needs graph/db.json)")))
    (reduce (fn [g [a rel b]]
              (cond-> (-> g
                          (update-in [:adj a] (fnil conj #{}) b)
                          (update-in [:adj b] (fnil conj #{}) a))
                (or (str/starts-with? rel ":rel/") (str/starts-with? rel ":work/"))
                (update-in [:typed #{a b}] (fnil conj (sorted-set)) rel)))
            {:adj {} :typed {}}
            edges)))

(defn- relate
  "-> [typed-relations hops]: the typed relations between a pair, and their hop
  distance in the graph (nil beyond 5 hops or when unconnected)."
  [{:keys [adj typed]} a b]
  (let [rels (vec (get typed #{a b} []))]
    (if-not (and (contains? adj a) (contains? adj b))
      [rels nil]
      (loop [hops 1, seen #{a}, frontier #{a}]
        (let [nxt (reduce (fn [s n] (into s (remove seen (get adj n)))) #{} frontier)]
          (cond
            (contains? nxt b)                [rels hops]
            (or (empty? nxt) (= hops 5))     [rels nil]
            :else                            (recur (inc hops) (into seen nxt) nxt)))))))

(def ^:private ns-fill
  {"wiki" "#cfe8ff" "wp" "#d6f5d6" "source" "#eeeeee" "raw" "#dddddd" "ann" "#ffe9a8"})

(defn- write-dot
  "Emit a Graphviz graph: solid edges are existing links, dashed are proposed.
  `edges` is [[#{a b} {:linked :sim}] ...] in first-seen order."
  [path edges docs]
  (let [title (into {} (map (juxt #(get % "ref") #(get % "title"))) docs)
        nodes (sort (distinct (mapcat first edges)))
        esc   (fn [s] (-> s (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")))
        lines (concat
               ["graph connections {"
                "  graph [overlap=false, splines=true];"
                "  node [shape=box, style=\"rounded,filled\", fontname=\"Helvetica\"];"]
               (for [ref nodes]
                 (str "  \"" (esc ref) "\" [label=\"" (esc (get title ref ref)) "\", fillcolor=\""
                      (get ns-fill (:name (first (nss/split-ref ref))) "#ffffff") "\"];"))
               (for [[k {:keys [linked sim]}] (sort-by (fn [[_ e]] (- (double (:sim e)))) edges)
                     :let [[a b] (sort k)]]
                 (str "  \"" (esc a) "\" -- \"" (esc b) "\" ["
                      (if linked "color=black" "color=\"#cc0000\", style=dashed")
                      ", penwidth=1.4, tooltip=\"" (format "%.3f" sim) "\"];"))
               ["}"])
        dot   (str (str/join "\n" lines) "\n")]
    (if (= path "-")
      (do (print dot) (flush))
      (do (spit path dot)
          (binding [*out* *err*]
            (println (str "wrote " (count nodes) " nodes, " (count edges) " edges -> " path)))))))

(def cli-spec
  "Structured CLI specification for `wiki connections`."
  {:doc "per wiki page, the most similar documents, flagging unlinked pairs"
   :positionals []
   :options [{:long "--page" :arg "REF" :doc "inspect links for one page ref"}
             {:short "-n" :arg "N" :type :long :default 6 :doc "neighbours per page"}
             {:long "--min" :arg "S" :type :double :default 0.35 :doc "minimum cosine similarity"}
             {:long "--unlinked-only" :doc "omit already-linked neighbours"}
             {:long "--sources" :doc "include source/raw documents"}
             {:long "--dot" :arg "PATH" :doc "write Graphviz .dot graph to PATH"}
             {:long "--discover" :doc "list sources/raw sorted by lowest max similarity to any wiki page"}
             {:long "--raw" :doc "use uncentered raw cosine similarity"}
             {:long "--center-n" :arg "N" :type :long :default 200 :doc "local neighbourhood size for centering"}
             {:long "--graph" :doc "annotate pairs with typed relation / hop distance"}
             {:long "--min-hops" :arg "H" :type :long :default 0 :doc "keep unlinked pairs >= H hops apart"}]})

(def distance-spec
  "Structured CLI specification for `wiki distance`."
  {:doc "similarity between two documents, raw and centered"
   :positionals [{:name "REF_A" :required true :doc "first document ref"}
                 {:name "REF_B" :required true :doc "second document ref"}]
   :options [{:long "--center-n" :arg "N" :type :long :default 200 :doc "local neighbourhood size for centering"}
             {:long "--raw" :doc "print only raw cosine"}]})

(defn- fail [& msg]
  (binding [*out* *err*] (println (apply str msg)))
  1)

(defn- py-repr [s] (str "'" s "'"))

(defn- discover
  "List source/raw docs by ascending max similarity to any wiki page."
  [docs dm raw-row-of linked? n center-n raw?]
  (let [idx-where (fn [pred] (vec (keep-indexed (fn [i d] (when (pred (get d "path")) i)) docs)))
        wiki-idx (idx-where #(str/starts-with? % "wiki/"))
        src-idx  (idx-where #(or (str/starts-with? % "sources/") (str/starts-with? % "raw/")))]
    (if (or (empty? wiki-idx) (empty? src-idx))
      (fail "need both wiki/ pages and source/raw docs in the index")
      (let [rows  (sort-by first
                           (for [i src-idx
                                 :let [^floats row (if raw? (raw-row-of i) (target-row dm (raw-row-of i) i center-n))
                                       b (apply max-key #(aget row (long %)) (reverse wiki-idx))]]
                             [(double (aget row (long b))) (nth docs i) (nth docs b)]))
            shown (if (pos? n) (take n rows) rows)]
        (println (str "sources by ascending max-similarity to any wiki page ("
                      (count shown) " of " (count rows) ", most orphaned first):"))
        (doseq [[sim src wp] shown]
          (println (format "\n  %.3f  [[%s]]  %s" sim (get src "ref") (get src "title")))
          (println (str "          closest [" (if (linked? src wp) "linked" " NEW! ") "] [["
                        (get wp "ref") "]]  " (get wp "title"))))
        0))))

(defn run
  "The connections command — see `cli-spec`. -> exit code."
  [args]
  (cli/handle!
   "connections" cli-spec args
   (fn [{:keys [opts]}]
     (let [n        (or (opts "-n") 6)
           min-sim  (float (or (opts "--min") 0.35))
           center-n (or (opts "--center-n") 200)
           min-hops (or (opts "--min-hops") 0)
           graph    (when (or (opts "--graph") (pos? min-hops)) (graph-index))]
    (if-let [{:keys [manifest] dm :docs} (e/load-index)]
      (let [docs  (get manifest "docs")
            raw-row-of (fn [i] (npy/mat-vec dm (npy/row dm i)))
            ;; Outbound links per doc. An annotation is connected to the pages it
            ;; anchors: marker anchors show up as inbound links; stand-off anchors
            ;; live in its frontmatter, so fold those into its own outbound set.
            out   (into {}
                        (for [d docs :let [path (get d "path")]]
                          [(get d "ref")
                           (cond-> (linked-refs path)
                             (str/starts-with? path "annotations/")
                             (into (for [a (:anchors (ann/read-annotation (nss/file path)))
                                         :let [p (get a "page")]
                                         :when (and p (not= p ""))]
                                     (canon (str p)))))]))
            linked? (fn [a b] (or (contains? (get out (get a "ref") #{}) (get b "ref"))
                                  (contains? (get out (get b "ref") #{}) (get a "ref"))))]
        (if (opts "--discover")
          (discover docs dm raw-row-of linked? n center-n (opts "--raw"))
          (let [targets (keep-indexed
                         (fn [i d]
                           (when (or (opts "--sources")
                                     (str/starts-with? (get d "path") "wiki/")
                                     (str/starts-with? (get d "path") "annotations/"))
                             i))
                         docs)
                page    (some-> (opts "--page") canon)
                targets (if page (filter #(= page (get (nth docs %) "ref")) targets) targets)]
            (if (and page (empty? targets))
              (fail "no wiki page with ref " (py-repr (opts "--page")) " in the index")
              (let [edges (java.util.LinkedHashMap.)]
                (doseq [i targets]
                  (let [d (nth docs i)
                        ^floats row (if (opts "--raw") (raw-row-of i) (target-row dm (raw-row-of i) i center-n))
                        _ (aset row (long i) (float -1.0))
                        order (take (* n 3) (filter #(>= (aget row (long %)) min-sim) (npy/argsort-desc row)))
                        lines
                        (loop [order order, lines []]
                          (if (or (empty? order) (>= (count lines) n))
                            lines
                            (let [j (long (first order))
                                  nb (nth docs j)
                                  ref (get nb "ref")
                                  linked (linked? d nb)
                                  [rels hops] (when graph (relate graph (get d "ref") ref))]
                              (if (or (and (opts "--unlinked-only") linked)
                                      (and graph (pos? min-hops)
                                           (or linked (seq rels) (and hops (< (long hops) min-hops)))))
                                (recur (rest order) lines)
                                (let [note (cond
                                             (not graph) ""
                                             (seq rels)  (str "  {" (str/join ", " rels) "}")
                                             hops        (str "  (" hops " hops)")
                                             :else       "  (not connected)")
                                      sim  (double (aget row j))
                                      k    #{(get d "ref") ref}
                                      prev (.get edges k)]
                                  (cond
                                    (or (nil? prev) (> sim (double (:sim prev))))
                                    (.put edges k {:linked linked :sim sim})
                                    linked (.put edges k (assoc prev :linked true)))
                                  (recur (rest order)
                                         (conj lines (format "     %.3f [%s] [[%s]]  %s%s" sim
                                                             (if linked "linked" " NEW! ") ref
                                                             (get nb "title") note))))))))]
                    (when (and (not (opts "--dot")) (seq lines))
                      (println (str "\n[[" (get d "ref") "]]  " (get d "title")))
                      (println (str/join "\n" lines)))))
                (when (opts "--dot")
                  (write-dot (opts "--dot") (mapv (fn [en] [(key en) (val en)]) edges) docs))
                0)))))
      (fail "no embeddings/ index — run build-embeddings first"))))))

(defn distance
  "The distance command — see `distance-spec`. -> exit code."
  [args]
  (cli/handle!
   "distance" distance-spec args
   (fn [{:keys [pos opts]}]
     (let [[ref-a ref-b] pos
           center-n (or (opts "--center-n") 200)]
       (if-let [{:keys [manifest] dm :docs} (e/load-index)]
         (let [docs (get manifest "docs")
               idx  (into {} (map-indexed (fn [i d] [(get d "ref") i])) docs)
               find-doc (fn [raw] (or (idx (canon raw)) raw))
               ia (find-doc ref-a)
               ib (find-doc ref-b)
               missing (first (filter string? [ia ib]))]
           (if missing
             (fail "no document with ref " (py-repr missing) " (resolved to "
                   (py-repr (canon missing)) ") in the index")
             (let [^floats raw-a (npy/mat-vec dm (npy/row dm ia))
                   ^floats raw-b (npy/mat-vec dm (npy/row dm ib))]
               (println (str "A  [[" (get (nth docs ia) "ref") "]]  " (get (nth docs ia) "title")))
               (println (str "B  [[" (get (nth docs ib) "ref") "]]  " (get (nth docs ib) "title")))
               (println (format "\nraw cosine:             %.4f" (aget raw-a (long ib))))
               (when-not (opts "--raw")
                 (let [sa (double (aget (target-row dm raw-a ia center-n) (long ib)))
                       sb (double (aget (target-row dm raw-b ib center-n) (long ia)))]
                   (println (format "centered, A-anchored:   %.4f   (using A's own neighbourhood)" sa))
                   (println (format "centered, B-anchored:   %.4f   (using B's own neighbourhood)" sb))
                   (println (format "centered, average:      %.4f" (/ (+ sa sb) 2.0)))))
               0)))
         (fail "no embeddings/ index — run build-embeddings first"))))))
