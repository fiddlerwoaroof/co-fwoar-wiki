(ns wiki.standoff
  "Stand-off annotation anchoring, on drawn HTML: find a quoted selection in a
  page as it reads and wrap it in <mark class=\"ann\"> — for the namespaces
  whose files must not carry inline [[<ann:id]] markers (a source's lines are
  citable; a federated page is a faithful cache).

  It is viewer/standoff.js, which does the same on the DOM, and the two must
  agree, because the `occurrence` an annotation records is counted there when it
  is made: the page's text is its text nodes one after another with nothing
  between them, a quote is its words (runs of ASCII letters and digits) with
  anything that is not a word between them, and the nth such match is the one
  marked. A match that crosses elements gets one mark for each stretch of text
  it covers.

  Where the two can differ is text a script makes after the page is drawn (a
  formula, typeset): a quote whose words also occur inside one could be counted
  differently. Portable: no \\s, no trim."
  (:require [clojure.string :as str]))

(defn- unescape
  "A text token's characters: the entities a drawing writes, read back."
  [s]
  (if-not (str/includes? s "&")
    s
    (str/replace s #"&(amp|lt|gt|quot|apos|nbsp|#[0-9]+|#[xX][0-9a-fA-F]+);"
                 (fn [[whole e]]
                   (case e
                     "amp" "&" "lt" "<" "gt" ">" "quot" "\"" "apos" "'" "nbsp" " "
                     (let [n (if (#{\x \X} (second e))
                               #?(:clj (Integer/parseInt (subs e 2) 16) :cljs (js/parseInt (subs e 2) 16))
                               #?(:clj (Integer/parseInt (subs e 1)) :cljs (js/parseInt (subs e 1) 10)))]
                       (if (< 0 n 0x10000) (str (char n)) whole)))))))

(defn- escape [s]
  (-> s (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn- tokens
  "HTML as its tags and its stretches of text, in order: [{:tag s} | {:text s}]
  (a text's characters unescaped)."
  [html]
  (mapv (fn [t] (if (str/starts-with? t "<") {:tag t} {:text (unescape t)}))
        (re-seq #"<!--[\s\S]*?-->|<[^>]*>|[^<]+" html)))

(defn- matches
  "Where a quote occurs in `hay`, in order -> [[start end] ...]: its words, with
  anything that is not a word between them."
  [hay quote]
  (let [words (re-seq #"[A-Za-z0-9]+" (str quote))]
    (if (empty? words)
      []
      (let [pattern (str/join "[^A-Za-z0-9]*" words)]
        #?(:clj  (let [m (re-matcher (re-pattern pattern) hay)]
                   (loop [found []]
                     (if (.find m) (recur (conj found [(.start m) (.end m)])) found)))
           :cljs (let [re (js/RegExp. pattern "g")]
                   (loop [found []]
                     (if-let [m (.exec re hay)]
                       (recur (conj found [(.-index m) (+ (.-index m) (count (aget m 0)))]))
                       found))))))))

(defn occurrences
  "How many times a quote occurs in drawn HTML."
  [html quote]
  (count (matches (apply str (keep :text (tokens html))) quote)))

(defn anchor
  "Mark each anchor's quote in drawn HTML. `anchors` is [{:id :quote
  :occurrence}] (the occurrence 1-based; 1 when absent), marked in that order —
  where two overlap, the earlier is the outer mark. -> {:html (with the marks)
  :marks [{:id :text} ...] (each annotation marked, in the order its first mark
  comes in the page, with the text of that first mark) :orphans [id ...] (those
  whose quote is not there)}."
  [html anchors]
  (let [toks   (tokens html)
        texts  (keep :text toks)
        hay    (apply str texts)
        placed (keep-indexed
                (fn [i {:keys [id quote occurrence]}]
                  (when-let [[start end] (nth (matches hay quote) (dec (or occurrence 1)) nil)]
                    {:id id :order i :start start :end end}))
                anchors)
        found  (set (map :id placed))]
    (if (empty? placed)
      {:html html :marks [] :orphans (vec (distinct (map :id anchors)))}
      (let [;; each text token's place in the hay
            starts (reductions + 0 (map count texts))
            firsts (volatile! {}) ; id -> [hay offset, text] of its first mark
            draw   (fn [text at]
                     (let [end   (+ at (count text))
                           over  (filter #(and (< (:start %) end) (> (:end %) at)) placed)]
                       (if (empty? over)
                         (escape text)
                         (let [cuts (sort (distinct (concat [at end]
                                                            (for [p over b [(:start p) (:end p)] :when (< at b end)] b))))]
                           (apply str
                                  (for [[from to] (partition 2 1 cuts)
                                        :let [piece (subs text (- from at) (- to at))
                                              in    (sort-by :order (filter #(and (<= (:start %) from) (>= (:end %) to)) over))]]
                                    (do
                                      (doseq [{:keys [id start]} in
                                              :when (and (= from (max start at)) (not (contains? @firsts id)))]
                                        (vswap! firsts assoc id [from piece]))
                                      (str (apply str (for [{:keys [id]} in]
                                                        (str "<mark class=\"ann\" data-ann=\"" (escape id) "\">")))
                                           (escape piece)
                                           (apply str (repeat (count in) "</mark>"))))))))))
            out    (loop [toks toks starts starts acc []]
                     (if (empty? toks)
                       (apply str acc)
                       (let [{:keys [tag text]} (first toks)]
                         (if tag
                           (recur (rest toks) starts (conj acc tag))
                           (recur (rest toks) (rest starts) (conj acc (draw text (first starts))))))))]
        {:html    out
         :marks   (vec (for [[id [_ text]] (sort-by (comp first val) @firsts)] {:id id :text text}))
         :orphans (vec (distinct (remove found (map :id anchors))))}))))

(defn text-of
  "Drawn HTML's text, as `anchor` reads it: its text nodes one after another."
  [html]
  (apply str (keep :text (tokens html))))

;; The same anchoring on a Markdown document's tree, as a native port is given it
;; (["tag" {attrs} child ...], a string a piece of text). Its text is read as the
;; drawing's is: a string as it is, a line break as a newline, a wikilink as its
;; label, an island as its HTML's text, and a newline after each block (the drawing
;; puts one between blocks). A mark is a pair of nodes, :ann-open and :ann-close (as
;; a wiki page's inline markers are), put where the quote begins and ends: inside a
;; piece of text, or around a node that is read whole (a wikilink).

(def ^:private inline-tags
  #{"strong" "em" "code" "del" "link" "wikilink" "image" "softbreak" "hardbreak"
    "ann-open" "ann-close" "math" "fnref" "footnote-ref" "html-inline" "span" "sup" "sub" "mark"
    "raw" "br"})

(def ^:private ^:dynamic *numbers*
  "The footnotes' numbers, by id, as the drawing numbers them (by first reference)."
  {})

(defn- leaf-text
  "What a node with no children of its own reads as, or nil for one that has them."
  [[tag attrs & kids]]
  (cond
    ;; raw HTML (its source the node's text) reads as the HTML's text, and is never cut
    (= "raw" tag) (text-of (apply str (filter string? kids)))
    (some #(or (string? %) (vector? %)) kids) nil
    :else
    (case tag
      ("softbreak" "hardbreak" "br") "\n"
      "wikilink" (str (get attrs "label"))
      "island"   (text-of (str (get attrs "html")))
      "fnref"    (str (get *numbers* (get attrs "id") (get attrs "id")))
      "")))

(defn- body-text
  "A tree as it reads (the footnotes aside)."
  [node]
  (cond
    (string? node) node
    (vector? node) (let [[tag _ & kids] node]
                     (str (or (leaf-text node) (apply str (map body-text kids)))
                          (when-not (or (contains? inline-tags tag) (= "doc" tag)) "\n")))
    :else ""))

(defn- references
  "The footnote ids a tree refers to, each as often as it does, in order."
  [node]
  (if (vector? node)
    (let [[tag attrs & kids] node]
      (if (= "fnref" tag) [(get attrs "id")] (mapcat references kids)))
    []))

(defn- with-footnotes
  "(f body-reading tail): `f` called with the footnotes numbered as the drawing
  numbers them, and the text the drawing gives them after the body — a heading,
  then each note referred to and defined, ending with a link back (↩, then ↩2 …)
  for each reference to it."
  [doc f]
  (let [notes (get (second doc) "footnotes")
        refs  (references doc)
        ids   (filterv #(contains? notes %) (distinct refs))
        times (frequencies refs)]
    (binding [*numbers* (into {} (map-indexed (fn [i id] [id (str (inc i))]) ids))]
      (f (when (seq ids)
           (str "\nFootnotes\n"
                (apply str (for [id ids]
                             (str (apply str (map body-text (get notes id)))
                                  " " (str/join " " (for [n (range 1 (inc (get times id 1)))]
                                                      (str "↩" (when (> n 1) n))))
                                  "\n")))))))))

(defn doc-text
  "A document's tree as it reads, its footnotes after it: the text `anchor-doc`
  finds quotes in, as `text-of` is drawn HTML's."
  [doc]
  (with-footnotes doc (fn [tail] (str (body-text doc) tail))))

(defn- insert-marks
  "The tree with marks put in. `cuts` is [{:at offset :node [\"ann-open\"|\"ann-close\" attrs]}],
  in the order they go at one offset. Read in order, a mark goes just before the
  first piece of text (or node read whole) at or past its offset, a piece of text
  cut where a mark falls inside it; a node read whole that a quote begins inside
  has its opening mark before it. Marks past the last piece close the document."
  [doc cuts]
  (let [at      (volatile! 0)
        pending (volatile! (vec (sort-by :at cuts)))
        take!   (fn [pred] (let [[now later] ((juxt filter remove) pred @pending)]
                             (vreset! pending (vec later))
                             (map :node now)))
        before  (fn [a] (take! #(<= (:at %) a)))
        walk    (fn walk [node]
                  (cond
                    (string? node)
                    (let [from @at to (+ from (count node))
                          points (sort (distinct (concat [from to] (for [{o :at} @pending :when (< from o to)] o))))]
                      (vreset! at to)
                      (vec (mapcat (fn [[a b]] (concat (before a) [(subs node (- a from) (- b from))]))
                                   (partition 2 1 points))))
                    (vector? node)
                    (let [[tag attrs & kids] node from @at]
                      (if-let [t (leaf-text node)]
                        (let [to (+ from (count t))
                              marks (concat (before from)
                                            (take! #(and (< (:at %) to) (= "ann-open" (first (:node %))))))]
                          (vreset! at to)
                          (conj (vec marks) node))
                        (let [inner (vec (mapcat walk kids))]
                          (when-not (or (contains? inline-tags tag) (= "doc" tag)) (vswap! at inc))
                          [(into [tag attrs] inner)])))
                    :else [node]))
        out     (first (walk doc))]
    (into out (map :node @pending))))

(defn- anchor-body
  "`anchor-doc`, the footnotes numbered and read (`tail`)."
  [prefix doc anchors tail]
  (let [text   (body-text doc)
        hay    (str prefix text tail)
        skip   (count prefix)
        placed (keep-indexed
                (fn [i {:keys [id quote occurrence]}]
                  (when-let [[start end] (nth (matches hay quote) (dec (or occurrence 1)) nil)]
                    {:id id :order i :start start :end end}))
                anchors)
        found  (set (map :id placed))
        ;; marked where the tree has the text: not in the prefix, nor in the notes
        inside (filter #(and (>= (:start %) skip) (<= (:end %) (+ skip (count text)))) placed)
        ;; at one offset, what closes before what opens; the earlier anchor the outer
        cuts   (concat (for [{:keys [id end]} (sort-by (juxt :end (comp - :order)) inside)]
                         {:at (- end skip) :node ["ann-close" {"id" id}]})
                       (for [{:keys [id start]} (sort-by (juxt :start :order) inside)]
                         {:at (- start skip) :node ["ann-open" {"id" id}]}))]
    {:doc     (if (seq inside) (insert-marks doc (sort-by :at cuts)) doc)
     :marks   (vec (for [{:keys [id start end]} (sort-by :start (vals (into {} (map (juxt :id identity)) (reverse placed))))]
                     {:id id :text (subs hay start end)}))
     :orphans (vec (distinct (remove found (map :id anchors))))}))

(defn anchor-doc
  "Mark each anchor's quote in a Markdown document's tree, read after `prefix` (the
  text drawn before it: a source's title) — as `anchor` marks drawn HTML, and
  agreeing with it on which occurrence is which. -> {:doc (with :ann-open and
  :ann-close nodes) :marks [{:id :text} ...] :orphans [id ...]}; a quote found in
  the prefix is not an orphan, and is not marked in the tree."
  [prefix doc anchors]
  (with-footnotes doc (fn [tail] (anchor-body prefix doc anchors tail))))