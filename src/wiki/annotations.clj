(ns wiki.annotations
  "Reading annotations/<id>.md files and matching anchor quotes.

  An annotation file is an optional YAML frontmatter block followed by the
  operator's note body. Frontmatter carries stand-off anchors (for pages whose
  files must not be mutated — wp:, source:, raw:) and, for a highlight, `kind`:

      ---
      anchors:
      - page: source:Foo.txt     # namespaced page ref, not a file path
        quote: the selected text, as rendered
        occurrence: 1            # 1-based, nth match in the rendered page
      ---
      note body

  Files without frontmatter are wiki-marker annotations: the whole file is the
  body and the anchor is the [[<ann:id]] marker pair in a wiki page.

  Port of the read side of scripts/annotation_files.py (writing stays in Python
  until the server is ported)."
  (:require [clj-yaml.core :as yaml]
            [clojure.string :as str]
            [wiki.text :as text]))

(def default-kind "annotation")

(def ^:private frontmatter #"(?s)\A---\n(.*?)\n---\n")

(defn parse
  "Annotation file text -> {:anchors [{\"page\" \"quote\" \"occurrence\"} ...]
  :body :kind}. Tolerant: no frontmatter means no anchors, the whole text as body,
  and the default kind."
  [^String raw]
  (if-let [[whole fm] (re-find frontmatter raw)]
    (let [meta (yaml/parse-string fm :keywords false)
          meta (if (map? meta) meta {})]
      {:anchors (vec (or (get meta "anchors") []))
       :body    (subs raw (count whole))
       :kind    (or (not-empty (get meta "kind")) default-kind)})
    {:anchors [] :body raw :kind default-kind}))

(defn read-annotation [^java.io.File f]
  (parse (text/read-text f)))

(defn embeddable-text
  "Text to index/embed for an annotation: its note, or — for a highlight with no
  note — the highlighted text itself (the stand-off quotes, or the marker span
  pulled from whichever of `wiki-texts` contains it). \"\" if nothing is found."
  [anchors ^String body ann-id wiki-texts]
  (cond
    (not= "" (text/strip body)) body
    (seq anchors) (str/join "\n\n" (keep #(not-empty (get % "quote")) anchors))
    :else
    (let [start (str "[[<ann:" ann-id "]]")
          end   (str "[[>ann:" ann-id "]]")]
      (or (some (fn [^String t]
                  (let [i (.indexOf t start)]
                    (when (>= i 0)
                      (let [j (.indexOf t end (+ i (count start)))]
                        (when (>= j 0)
                          (subs t (+ i (count start)) j))))))
                wiki-texts)
          ""))))

(defn quote-findable
  "How many times does the quote's word sequence occur in `target`?
  contiguous (preformatted text): words separated only by non-word characters.
  Otherwise an in-order word subsequence with arbitrary gaps, returning at most 1."
  [^String quote ^String target contiguous?]
  (let [words (re-seq #"[A-Za-z0-9]+" quote)]
    (cond
      (empty? words) 0
      contiguous?    (count (re-seq (re-pattern (str/join "[^A-Za-z0-9]+" words)) target))
      :else          (loop [pos 0, ws words]
                       (if-let [^String w (first ws)]
                         (let [i (.indexOf target w (int pos))]
                           (if (neg? i) 0 (recur (+ i (count w)) (rest ws))))
                         1)))))
