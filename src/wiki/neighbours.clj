(ns wiki.neighbours
  "Nearest neighbours of a document, and the sources no page covers, for whoever
  draws on a reader's behalf (wiki.ui's :neighbours and :uncovered capabilities;
  GET /api/neighbours; a share's neighbours.json).

  Everything here is read from the committed vectors (embeddings/doc.npy, the
  documents of embeddings/manifest.json): nothing is embedded and no model is
  asked. The measure is `wiki connections`'s — similarity anchored on the
  target's own neighbourhood (wiki.connections/target-row) — worked out without
  building the centered matrix: with m the unit mean of the target's nearest
  documents, the similarity of the target t to a document c, both with m
  projected out, is

      (t·c − (t·m)(c·m)) / (√(|t|² − (t·m)²) · √(|c|² − (c·m)²))

  which needs two products of the matrix with a vector for a target, where the
  command's makes the matrix again. The two agree to the precision the command
  prints (a test holds them together).

  Access: every function takes `may-read?` and names nothing it refuses — not a
  neighbour, not the document asked about. (The neighbourhood a similarity is
  anchored on is taken over every vector; only what is named is cut down.)

  The answers are data that draw the same wherever they are drawn: a similarity
  is text (three decimals, written here), and the order is the similarity's,
  then the ref's — never a set's or a map's."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.connections :as conn]
            [wiki.namespaces :as nss]
            [wiki.npy :as npy]))

(set! *warn-on-reflection* true)

(def shown        "How many neighbours are named." 10)
(def minimum      "The least similarity a neighbour has (the command's --min)." 0.35)
(def center-n     "The neighbourhood a target is anchored on (the command's --center-n)." 200)
(def uncovered-shown "How many uncovered sources are named." 40)

;; ------------------------------------------------------------------ the index

(def ^:private kept (atom nil)) ; {:stamp :index}

(defn- load-index []
  (let [mf (nss/file "embeddings" "manifest.json")
        df (nss/file "embeddings" "doc.npy")]
    (when (and (.isFile mf) (.isFile df))
      (let [docs (vec (for [doc (get (json/read-str (slurp mf)) "docs")]
                        (select-keys doc ["path" "ref" "title"])))
            dm   (npy/load-matrix df)
            rows (long (:rows dm))
            cols (long (:cols dm))
            ^floats data (:data dm)
            sq   (double-array rows)]
        (when (= rows (count docs))
          (dotimes [r rows]
            (let [off (* r cols)]
              (aset sq r (double (loop [j 0, s 0.0]
                                   (if (< j cols)
                                     (let [x (double (aget data (+ off j)))] (recur (inc j) (+ s (* x x))))
                                     s))))))
          {:docs docs :dm dm :sq sq
           :at   (into {} (map-indexed (fn [i doc] [(get doc "ref") i])) docs)
           ;; what was worked out of this version of the vectors
           :rows (atom {})
           :uncovered (atom nil)})))))

(defn index
  "The documents' vectors, read once per version of the files -> {:docs [{\"path\"
  \"ref\" \"title\"} ...] :dm (the matrix) :sq (each row's squared length) :at {ref
  row}}, or nil where there are none (or the two files disagree)."
  []
  (let [mf    (nss/file "embeddings" "manifest.json")
        df    (nss/file "embeddings" "doc.npy")
        stamp [(.lastModified mf) (.length mf) (.lastModified df) (.length df)]]
    (if (= stamp (:stamp @kept))
      (:index @kept)
      (let [idx (load-index)]
        (reset! kept {:stamp stamp :index idx})
        idx))))

;; ---------------------------------------------------------------- the measure

(defn- matrix-times
  "The matrix times a vector of doubles -> a double for each row."
  ^doubles [{:keys [rows cols ^floats data]} ^doubles v]
  (let [rows (long rows) cols (long cols) out (double-array rows)]
    (dotimes [r rows]
      (let [off (* r cols)]
        (aset out r (double (loop [j 0, s 0.0]
                              (if (< j cols)
                                (recur (inc j) (+ s (* (double (aget data (+ off j))) (aget v j))))
                                s))))))
    out))

(defn- similarities*
  ^doubles [{:keys [dm ^doubles sq]} ^long ti]
  (let [rows (long (:rows dm)) cols (long (:cols dm))
        ^floats data (:data dm)
        t    (double-array cols)
        _    (dotimes [j cols] (aset t j (double (aget data (+ (* ti cols) j)))))
        raw  (matrix-times dm t)
        ;; its nearest by plain cosine, itself left out; equal ones by their row, so
        ;; the same vectors give the same neighbourhood on every run
        near (let [idx (object-array (remove #(= ti (long %)) (range rows)))]
               (java.util.Arrays/sort idx (reify java.util.Comparator
                                            (compare [_ a b]
                                              (let [c (Double/compare (aget raw (long b)) (aget raw (long a)))]
                                                (if (zero? c) (Long/compare (long a) (long b)) c)))))
               (take center-n idx))
        mu   (double-array cols)]
    (doseq [r near]
      (let [off (* (long r) cols)]
        (dotimes [j cols] (aset mu j (+ (aget mu j) (double (aget data (+ off j))))))))
    (let [norm (Math/sqrt (loop [j 0, s 0.0] (if (< j cols) (recur (inc j) (+ s (* (aget mu j) (aget mu j)))) s)))
          out  (double-array rows)]
      (if (or (empty? near) (zero? norm))
        raw
        (do
          (dotimes [j cols] (aset mu j (/ (aget mu j) norm)))
          (let [pm (matrix-times dm mu)
                tm (aget pm ti)
                tn (Math/sqrt (max 0.0 (- (aget sq ti) (* tm tm))))]
            (dotimes [c rows]
              (let [cm (aget pm c)
                    cn (Math/sqrt (max 0.0 (- (aget sq c) (* cm cm))))
                    dn (* tn cn)]
                (aset out c (if (pos? dn) (/ (- (aget raw c) (* tm cm)) dn) 0.0))))
            out))))))

(defn similarities
  "How like the document in row `ti` every document is, anchored on `ti`'s own
  neighbourhood -> a double for each row (its own included). Kept for this version
  of the vectors: a document asked about again is not worked out again."
  ^doubles [idx ^long ti]
  (let [rows (:rows idx)]
    (or (get @rows ti)
        (let [out (similarities* idx ti)]
          ;; not without bound: a row is some kilobytes
          (swap! rows #(assoc (if (> (count %) 256) {} %) ti out))
          out))))

(defn- fixed3 [^double x] (String/format java.util.Locale/ROOT "%.3f" (object-array [x])))

;; --------------------------------------------------------------- what is linked

(def ^:private link-attrs [:node/links-to :node/cites :ann/on])

(defn linked
  "The refs a graph joins `ref` to by a link, a citation or a note's anchor, either
  way -> a set. `db` is the graph the reader may see; without one, nothing."
  [db ref]
  (if-not db
    #{}
    (into #{}
          (mapcat (fn [attr]
                    (concat
                     (d/q '[:find [?r ...] :in $ ?attr ?ref
                            :where [?e :node/ref ?ref] [?e ?attr ?x] [?x :node/ref ?r]]
                          db attr ref)
                     (d/q '[:find [?r ...] :in $ ?attr ?ref
                            :where [?e :node/ref ?ref] [?x ?attr ?e] [?x :node/ref ?r]]
                          db attr ref))))
          link-attrs)))

;; ------------------------------------------------------------------ neighbours

(defn of
  "The documents most like `ref` -> [{\"ref\" \"title\" \"similarity\" (text, three
  decimals) \"linked\" (whether the graph joins the two already)} ...], the most
  like first and equals by their ref; [] where none is like enough; nil where
  there is nothing to say — no vectors, none for `ref`, or `ref` not the reader's
  to read. opts: :may-read? (fn [ref]; everything, if absent — the operator's own
  command line), :db (the graph the reader may see, for \"linked\"), :n."
  [ref {:keys [may-read? db n] :or {may-read? (constantly true) n shown}}]
  (let [ref (conn/canon (str ref))]
    (when (may-read? ref)
      (when-let [{:keys [docs at] :as idx} (index)]
        (when-let [ti (at ref)]
          (let [^doubles sims (similarities idx ti)
                joined (delay (linked db ref))]
            (->> (range (count docs))
                 (keep (fn [i]
                         (let [s (aget sims (long i))]
                           (when (and (not= i ti) (>= s (double minimum)))
                             [s (get (nth docs i) "ref") (get (nth docs i) "title")]))))
                 (sort-by (fn [[s r]] [(- (double s)) r]))
                 (filter (fn [[_ r]] (may-read? r)))
                 (take n)
                 (mapv (fn [[s r title]]
                         {"ref" r "title" (str title) "similarity" (fixed3 s)
                          "linked" (contains? @joined r)})))))))))

;; ------------------------------------------------------- sources nothing covers

(defn- uncovered-rows
  "For every extracted or raw document, the wiki page most like it — over every
  vector; who may be told is settled by whoever asks -> [[source-ref source-title
  [[similarity page-ref page-title] ...]] ...]: each source's eight nearest pages,
  the most like first."
  [{:keys [docs] :as idx}]
  (let [under (fn [prefix] (vec (keep-indexed (fn [i doc] (when (str/starts-with? (get doc "path") prefix) i)) docs)))
        pages (under "wiki/")
        srcs  (into (under "sources/") (under "raw/"))]
    ;; a pass over every source, a few milliseconds each: side by side
    (vec (pmap (fn [i]
                 (let [^doubles sims (similarities* idx (long i))
                       near (->> pages
                                 (map (fn [p] [(aget sims (long p)) (get (nth docs p) "ref") (get (nth docs p) "title")]))
                                 (sort-by (fn [[s r]] [(- (double s)) r]))
                                 (take 8)
                                 vec)]
                   [(get (nth docs i) "ref") (get (nth docs i) "title") near]))
               srcs))))

(defn uncovered
  "The extracted and raw documents least like any wiki page — material no page yet
  covers (`wiki connections --discover`) -> [{\"ref\" \"title\" \"similarity\" (to its
  closest page; text) \"closest\" {\"ref\" \"title\"} \"linked\" (whether the graph
  joins the source and that page already — what the command prints as linked or
  NEW)} ...], the least covered first, equals by their ref; nil where there are no
  vectors. `:db` is the graph the reader may see; without one nothing is said to
  be linked. Only what `may-read?`
  allows is named: a source the reader may not read is left out, and a source's
  closest page is the closest the reader may read (of its eight nearest; a source
  none of which may be read is left out). Worked out once per version of the
  vectors — it is a pass over every source."
  [{:keys [may-read? db n] :or {may-read? (constantly true) n uncovered-shown}}]
  (when-let [idx (index)]
    (let [rows (or @(:uncovered idx) (reset! (:uncovered idx) (uncovered-rows idx)))]
      (->> rows
           (keep (fn [[ref title near]]
                   (when (may-read? ref)
                     (when-let [[s page page-title] (first (filter (fn [[_ r]] (may-read? r)) near))]
                       [s ref title page page-title]))))
           (sort-by (fn [[s ref]] [(double s) ref]))
           (take n)
           (mapv (fn [[s ref title page page-title]]
                   {"ref" ref "title" (str title) "similarity" (fixed3 s)
                    "closest" {"ref" page "title" (str page-title)}
                    "linked" (contains? (linked db ref) page)}))))))
