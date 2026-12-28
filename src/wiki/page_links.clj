(ns wiki.page-links
  "A page's links as references its reader may follow, and a page's text without the
  others (ticket:6466423d, facts#f0fae971, facts#c673feec).

  A page holds a list of its links: each page its text links to, with the address that
  opens it for this reader. The list is the graph's (`:node/links-to`, in the graph as the
  request may read it: wiki.forms/said gives it as \"links\") — made for each reader, never
  stored.

  A share serves no trace of a link it does not cover, drawn or as Markdown
  (facts#31de73e6): `without` leaves what is in the list as it was written, and of any
  other link its words alone —

    [[gamma]]                -> gamma
    [[gamma|the third one]]  -> the third one
    [the third](/gamma)      -> the third
    [[<ann:id]]words[[>ann:id]] -> words     (a mark names a note the share does not hold)

  What is a link is what the Markdown engine reads as one. In code nothing is a link, and
  [[ is ordinary there (a shell's test, a vector of vectors), so it is touched only where
  what it names is a page that is there (`known?`)."
  (:require [clojure.string :as str]
            [co.fwoar.markdown :as md]
            [wiki.graph.pipeline :as pipeline]
            [wiki.markdown.wiki :as markdown]
            [wiki.namespaces :as nss]))

(def ^:private wikilink #"\[\[([^\]|]+)(?:\|([^\]]+))?\]\]")

(defn- kids [node]
  (when (vector? node)
    (concat (when (= :doc (first node)) (mapcat val (:footnotes (second node))))
            (drop 2 node))))

(defn- nodes [text]
  (filter vector? (tree-seq vector? kids (md/parse text markdown/dialect))))

(defn- one-line [s] (str/replace (str/trim s) #"\s+" " "))

(defn- written
  "A wikilink's ref and label as the engine gives them, from the characters between the
  brackets: in a table's cell the bar between them is escaped."
  [ref label]
  [(one-line (if label (str/replace ref #"\\$" "") ref)) (one-line (or label ""))])

(defn- in-prose
  "Words that stood in a link, as Markdown that reads as those same words: a link's label
  is taken as it is, and in a paragraph a star or a bracket would mean something."
  [words]
  (str/replace words #"[*`<$~]|(?<![\p{L}\p{N}])_|_(?![\p{L}\p{N}])" #(str "\\" %)))

(defn internal
  "The ref an ordinary Markdown link's destination designates in this knowledge base
  (/gamma, gamma.md), or nil: it leads elsewhere, or within the page."
  [href]
  (when-not (or (str/blank? href) (re-find #"^(?:[a-zA-Z][a-zA-Z0-9+.-]*://|//|#|mailto:)" href))
    (let [path (-> href (str/split #"[#?]" 2) first (str/replace #"^\./|^/" ""))]
      (when (seq path)
        (or (nss/ref-for-path path) (str/replace path #"\.md$" ""))))))

(defn without
  "`text` (Markdown) without the links `opens?` (fn [canonical ref]) does not hold;
  `known?` (fn [canonical ref]): is it something of this knowledge base's?"
  [text opens? known?]
  (if-not (and text (or (str/includes? text "[[") (str/includes? text "](")))
    text
    (let [closed? (fn [ref] (let [r (pipeline/canon ref)] (and r (not (opens? r)))))
          found   (nodes text)
          links   (set (for [[tag {:keys [ref label]}] found
                             :when (and (= :wikilink tag) (closed? ref))]
                         [(one-line ref) (one-line (or label ""))]))
          marks   (set (for [[tag {:keys [id]}] found :when (#{:ann-open :ann-close} tag)] id))
          hrefs   (set (for [[tag {:keys [href]}] found
                             :when (= :a tag)
                             :let [ref (internal href)]
                             :when (and ref (known? ref) (not (opens? ref)))]
                         href))
          text    (str/replace
                   text wikilink
                   (fn [[whole ref label]]
                     (let [[ref label :as link] (written ref label)]
                       (cond
                         (re-find #"^[<>]ann:" ref)
                         (if (and (marks (subs ref 5)) (not (opens? (subs ref 1)))) "" whole)
                         (links link) (in-prose (if (seq label) label ref))
                         (and (closed? ref) (known? (pipeline/canon ref))) (if (seq label) label ref)
                         :else whole))))]
      (reduce (fn [t href]
                (str/replace t (re-pattern (str "(?<!!)\\[([^\\[\\]]*)\\]\\(<?" (java.util.regex.Pattern/quote href)
                                                ">?(?:\\s+(?:\"[^\"]*\"|'[^']*'))?\\)"))
                             (fn [[_ words]] words)))
              text hrefs))))

(defn remaining
  "The links of a Markdown text that `opens?` does not hold: none, once `without` has
  been over it."
  [text opens? known?]
  (distinct
   (for [[tag {:keys [ref href id]}] (nodes text)
         :let [r (case tag
                   :wikilink (pipeline/canon ref)
                   :a (when-let [r (internal href)] (when (known? r) r))
                   (:ann-open :ann-close) (str "ann:" id)
                   nil)]
         :when (and r (not (opens? r)))]
     r)))
