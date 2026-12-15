(ns wiki.quotes
  "Whether a page quotes its sources in their own words: every quotation of a page
  (a span in double quotes, straight or curly, of some length) is looked for in the
  extractions the page cites ([[source:…]]), compared as text is read — case, line
  breaks, words hyphenated across a line, bracketed letters ('[C]ontrol') and the
  kind of quote mark aside — each part of it between ellipses on its own.

  An extraction is OCR or a converter's text, so a quotation not found is not proved
  wrong: it is shown to whoever applies the page, to look at by hand. Worlds may run it
  as the script `check-quotes` before they fill a slot; `frame write` runs it on every
  page and edit it would write ([[facts#fda09020]], [[facts#6499c0bf]])."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.namespaces :as nss]
            [wiki.plugin :as plugin]))

(def min-length "The shortest span in quotes taken for a quotation." 16)

(defn normalize
  "Text as a quotation is compared: its letters and digits alone, in lower case — so
  line breaks, hyphenation, an OCR's stray spaces ('wel l'), brackets ('[C]ontrol'),
  quote marks and punctuation do not count."
  [s]
  (str/lower-case (str/replace (str s) #"[^\p{L}\p{N}]+" "")))

(defn quotations
  "The quotations of a Markdown text: what stands between double quotes, at least
  `min-length` long, outside code. A double quote after a digit or a vulgar fraction is
  an inch mark (`½\" dice`, `9\" pan`), not a quotation's start or end
  (ticket:013a1e19)."
  [markdown]
  (let [t (-> (str markdown)
              (str/replace #"(?s)```.*?```" " ")
              (str/replace #"`[^`\n]*`" " ")
              (str/replace #"([\p{N}\u00BC-\u00BE\u2150-\u215E])\"" "$1\u2033")
              (str/replace #"\s+" " "))]
    (vec (distinct
          (for [[_ a b] (re-seq #"\"([^\"]+)\"|“([^”]+)”" t)
                :let [q (str/trim (or a b))]
                :when (>= (count q) min-length)]
            q)))))

(defn cited-sources
  "The extractions a text cites: the names of its [[source:…]] links whose file exists."
  [markdown]
  (vec (distinct (for [[_ n] (re-seq #"\[\[source:([^\]|#]+)" (str markdown))
                       :let [n (str/trim n)]
                       :when (.isFile (nss/file "sources" n))]
                   n))))

(defn- parts
  "A quotation's parts between ellipses, normalized, each long enough to say something."
  [q]
  (vec (for [p (str/split (str q) #"\.\.\.|…")
             :let [p (normalize p)]
             :when (>= (count p) 10)]
         p)))

(defn unfound
  "The quotations of `markdown` not found in the extractions it cites (or in `texts`,
  given as {name text}) -> [quotation]. A text that cites no extraction has nothing to
  be checked against: -> nil."
  ([markdown] (unfound markdown nil))
  ([markdown texts]
   (let [texts (or texts (into {} (for [n (cited-sources markdown)] [n (slurp (io/file (nss/file "sources" n)))])))]
     (when (seq texts)
       (let [hay (mapv normalize (vals texts))]
         (vec (for [q (quotations markdown)
                    :when (some (fn [p] (not-any? #(str/includes? % p) hay)) (parts q))]
                q)))))))

(defn describe
  "What `unfound` makes of a text, in words."
  [markdown]
  (let [qs (quotations markdown) srcs (cited-sources markdown) miss (unfound markdown)]
    (cond
      (empty? srcs) (str "no extraction is cited ([[source:…]]), so the " (count qs) " quotation(s) were not checked")
      (empty? miss) (str "all " (count qs) " quotation(s) found in " (str/join ", " srcs))
      :else (str (count miss) " of " (count qs) " quotation(s) not found in " (str/join ", " srcs)
                 " (the extraction may be garbled there; else quote its own words):\n"
                 (str/join "\n" (map #(str "- \"" % "\"") miss))))))

;; the program's own script (registered as this namespace loads)
(plugin/script! "check-quotes"
  {:doc  "Check a page's quotations against the extractions it cites: every span in double quotes is looked for in the [[source:…]] files the text cites, case, line breaks and hyphenation aside. It answers with the quotations not found, so a quotation can be corrected to the source's own words (or kept, where the extraction is garbled) before the slot is filled."
   :args [{:name "markdown" :doc "the page, or the part of it to check, as Markdown with its [[source:…]] citations"}]
   :run  (fn [{:strs [markdown]}] (describe markdown))
   ;; as a validator (kind script): each quotation the cited extractions lack
   :violations (fn [{:strs [markdown]}]
                 (vec (for [q (unfound (str markdown))] (str "the quotation \"" q "\" is not in the extractions cited"))))})
