(ns wiki.graph.extracted
  "Which raw file an extraction in sources/ was made from (:source/extracted-from), by
  evidence a program can read — never by a list of names, and never by a likeness.

  The evidence, strongest first; an extraction is tied by the first kind that names
  exactly one raw file, and a kind that names several says nothing:

  1. `written`   — its path is one `wiki extract` writes for the raw file
                   (wiki.extract/extraction-paths: raw/'s folders mirrored, `.txt` or `.md`).
  2. `whole`     — its path is the raw file's whole path with one more extension
                   (`IMG_0995.heic.txt` for `raw/IMG_0995.heic`: a transcription).
  3. `stem`      — its file name, without the extension, is that of one raw file only,
                   wherever in raw/ that file is.
  4. `flattened` — its path, without the extension, is the raw file's with the folders
                   written into the name (`CLIM-spec-2-4.txt` for `raw/CLIM-spec/2-4.html`),
                   letters compared without their case.
  5. `said`      — a wiki page says so in its Sources section: the citation of the
                   extraction, then `extracted from` or `transcribed from` and the raw
                   file, in the same item.

  What none of these ties is left untied — a likeness of names (the same numbers, a name
  but for its punctuation) is no evidence — and `wiki coverage` counts it as a document
  apart from its raw file. A page that says what it was made from is how it is tied."
  (:require [clojure.string :as str]
            [wiki.extract :as extract]
            [wiki.files :refer [stem]]))

;; ------------------------------------------------------ what a page says

(defn- flat
  "An inline run of the Markdown tree as one line of text, a wiki link written
  \\u0001ref\\u0002 and a code span \\u0003text\\u0004, so that neither can be mistaken
  for prose."
  [nodes]
  (let [sb (StringBuilder.)]
    ((fn walk [n]
       (cond
         (string? n) (.append sb ^String n)
         (vector? n) (case (first n)
                       (:softbreak :br) (.append sb " ")
                       :wikilink (.append sb (str "\u0001" (str/trim (str (:ref (second n)))) "\u0002"))
                       :code     (.append sb (str "\u0003" (apply str (filter string? (drop 2 n))) "\u0004"))
                       (:pre :raw :html :math :math-block :fnref :ann-open :ann-close) nil
                       (run! walk (drop 2 n)))))
     (into [:run {}] nodes))
    (str sb)))

(def ^:private a-source #"\u0001source:([^\u0002#]+)(?:#[^\u0002]*)?\u0002")

(def ^:private made-from
  (re-pattern (str "(?i)(?<![\\p{L}\\p{N}])(?:extracted|transcribed)(?:\\s+by\\s+hand)?\\s+from\\s+"
                   "(?:\u0001raw:([^\u0002#]+)(?:#[^\u0002]*)?\u0002"
                   "|\u0003raw/([^\u0004]+)\u0004"
                   "|raw[:/]([^\\s)\\];,\u0001\u0003]+))")))

(defn- paragraphs
  "The paragraphs under these nodes: where a statement stands whole."
  [nodes]
  (filter #(and (vector? %) (= :p (first %)))
          (mapcat #(tree-seq vector? (fn [n] (drop 2 n)) %) nodes)))

(defn said
  "What the blocks of a page's Sources section say was made from what -> [[source path
  under sources/, raw path under raw/] …], as written: in one paragraph, a link to a
  source, then — before the next link to a source — `extracted from` or `transcribed
  from` and a raw file (a link, a code span `raw/…`, or a plain `raw:…`, `raw/…`)."
  [nodes]
  (vec
   (for [p (paragraphs nodes)
         :let [s  (flat (drop 2 p))
               m  (re-matcher a-source s)
               at (loop [out []] (if (.find m) (recur (conj out [(.group m 1) (.end m) (.start m)])) out))]
         [[src from] nxt] (map vector at (concat (rest at) [nil]))
         :let [seg (subs s from (if nxt (nth nxt 2) (count s)))
               [_ link code plain] (re-find made-from seg)
               raw (or link code (some-> plain (str/replace #"[.]+$" "")))]
         :when raw]
     [(str/trim src) (-> raw str/trim (str/replace #"^/+|/+$" ""))])))

;; ------------------------------------------------------------- the ties

(defn- no-ext
  "A path without its file name's last extension."
  [^String path]
  (let [i (.lastIndexOf path "/")]
    (str (subs path 0 (inc i)) (stem (subs path (inc i))))))

(defn- base [^String path] (subs path (inc (.lastIndexOf path "/"))))

(defn- flattened [^String path] (str/lower-case (str/replace (no-ext path) "/" "-")))

(defn ties
  "The raw file each extraction was made from, where the evidence names one -> {source
  path under sources/ {:raw path under raw/, :by \"written\"|\"whole\"|\"stem\"|
  \"flattened\"|\"said\"}}. `sources` and `raws` are the files' paths under sources/ and
  raw/; `statements` is what the pages say (`said`), of which only those naming a file of
  `raws` count."
  [sources raws statements]
  (let [raws      (vec raws)
        raw?      (set raws)
        by        (fn [f] (reduce (fn [m r] (reduce #(update %1 %2 (fnil conj []) r) m (f r))) {} raws))
        written   (by extract/extraction-paths)
        by-stem   (by #(vector (stem (base %))))
        by-flat   (by #(vector (flattened %)))
        stated    (reduce (fn [m [s r]] (if (raw? r) (update m s (fnil conj #{}) r) m)) {} statements)
        kinds     [["written"   #(get written %)]
                   ["whole"     #(let [w (no-ext %)] (when (and (not= w %) (raw? w)) [w]))]
                   ["stem"      #(get by-stem (stem (base %)))]
                   ["flattened" #(get by-flat (flattened %))]
                   ["said"      #(seq (get stated %))]]]
    (into {}
          (for [s sources
                :let [tie (first (for [[kind f] kinds
                                       :let [cands (distinct (f s))]
                                       :when (= 1 (count cands))]
                                   {:raw (first cands) :by kind}))]
                :when tie]
            [s tie]))))
