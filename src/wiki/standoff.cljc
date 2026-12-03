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
