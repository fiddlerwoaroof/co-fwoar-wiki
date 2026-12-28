(ns wiki.markdown.wiki
  "This wiki's own Markdown, as constructs on the engine (co.fwoar.markdown), over
  GitHub's (co.fwoar.markdown.gfm): wikilinks and annotation markers, footnotes,
  LaTeX math, and ids on headings. `dialect` is the one the wiki's pages are
  written in; `parse` and `html` read and draw it. `text-dialect` (`parse-text`) is
  the one for a piece of text that is no page — a ticket's detail, a review item's, a
  fact, the log — where an object is named by its bare ref.

    [[ref]] [[ref|label]]         :wikilink {:ref :label}
    [[<ann:id]] … [[>ann:id]]     :ann-open / :ann-close {:id}
    [^id] and [^id]: note         :fnref {:id}; the notes in the :doc's
                                  :footnotes, drawn after the body
    $tex$ and $$ … $$             :math / :math-block
    ticket:1a2b3c4d               (`text-dialect` only) a :wikilink to it

    ```datalog [view] … ```       a graph query, drawn as its result (also
                                  ```table / graph / tree / timeline holding one)

  Drawing takes: :wikilink (fn [ref label] -> HTML), :math (fn [tex display?]
  -> HTML), :query-block (fn [info query] -> HTML) and :annotation-kind (fn
  [id] -> \"highlight\" | \"annotation\" | nil). Without :math a formula is drawn as its TeX in `<span class=\"math\">`
  — what the server draws, there being no typesetter there, and what the browser
  then typesets in place (wiki.ui.math): the page reads right before any script
  runs, and better after."
  (:require [clojure.string :as str]
            [co.fwoar.markdown :as md]
            [co.fwoar.markdown.gfm :as gfm]
            [co.fwoar.peg :as peg]))

;; ------------------------------------------------------------------ grammar

(def ^:private alnum [:in ["A" "Z"] ["a" "z"] ["0" "9"]])

(def ^:private grammar
  "What this wiki's own constructs look like (co.fwoar.peg)."
  (peg/grammar
   {:sp       [:in " \t"]
    :ws       [:in " \t\n\r\f"]
    :indent3  [:repeat " " 0 3]
    :wikilink [:cat "[[" [:as :ref [:+ [:not-in "]|"]]] [:? [:cat "|" [:as :label [:+ [:not-in "]"]]]]] "]]"]
    ;; inline math, by pandoc's rule: no space just inside the dollar signs, no
    ;; digit or letter after the closing one. A backslash takes the character
    ;; after it with it; an unescaped dollar sign ends the formula.
    :math-solid [:alt [:cat "\\" [:not-in "\n\r"]] [:not-in " \t\n\r\f$\\"]]
    :math       [:cat "$" [:as :tex [:cat :math-solid [:* [:cat [:* [:in " \t\r\f"]] :math-solid]]]] "$" [:! alnum]]
    ;; what a dollar sign follows when it is money, or escaped
    :not-math-before [:alt alnum [:in "\\$"]]
    ;; an object named by its bare ref: a namespace whose names are ids of one fixed
    ;; form, so nothing else reads as one; not the beginning of a longer name or a path
    :hex        [:in ["0" "9"] ["a" "f"]]
    :bare-ref   [:cat [:alt "ticket:" "facts#" "review:"] [:repeat :hex 8 8]
                 [:! [:alt alnum "_" [:cat [:in "-/:#.%@="] alnum]]]]
    :math-fence [:cat :indent3 "$$" [:as :tail [:* :any]] :end]
    ;; code that is a graph query: it begins [:find
    :query      [:cat [:* :ws] "[" [:* :ws] ":find" [:! [:alt alnum "_"]]]
    ;; what is not a letter or a digit of a heading's id
    :not-slug   [:+ [:not-in ["a" "z"] ["0" "9"]]]
    ;; a leading YAML frontmatter block: --- on the first line, to the next line that is ---
    :nl          [:cat [:? "\r"] "\n"]
    :fm-close    [:cat :nl "---" [:* :sp] [:alt :nl :end]]
    :frontmatter [:cat "---" :nl [:as :block [:* [:cat [:! :fm-close] :any]]] :fm-close]}))

;; ----------------------------------------------- wikilinks, annotation markers

(defmethod md/starts :wikilink [_] "[")
(defmethod md/inline :wikilink [_ s i _]
  (when-let [{end :end {:keys [ref label]} :caps} (peg/match grammar :wikilink s i)]
    (let [ref (md/trim ref)]
      [end
       (cond (str/starts-with? ref "<ann:") [:ann-open {:id (subs ref 5)}]
             (str/starts-with? ref ">ann:") [:ann-close {:id (subs ref 5)}]
             :else [:wikilink {:ref ref :label (md/trim (or label ""))}])])))

(defmethod md/draw :wikilink [opts [_ {:keys [ref label]}]]
  ((or (:wikilink opts)
       (fn [ref label] (str "<a class=\"wl\" href=\"/" (md/esc ref) "\">" (md/esc (if (seq label) label ref)) "</a>")))
   ref label))
(defmethod md/text :wikilink [[_ {:keys [ref label]}]] (if (seq label) label ref))
(defmethod md/draw :ann-open [_ [_ {:keys [id]}]]
  ;; as the viewer has always drawn a mark: what kind of annotation it is shows in its card
  (str "<mark class=\"ann\" data-ann=\"" (md/esc id) "\">"))
(defmethod md/draw :ann-close [_ _] "</mark>")

;; --------------------------------------------------------- objects named bare

;; A ticket, a fact or a review item written as its ref alone (ticket:1a2b3c4d) is the
;; link [[ticket:1a2b3c4d]] is — so it presents the object, or is marked missing, as that
;; is — and says what was written. Not inside a word or an address, nor in a link's text;
;; a code span has taken its own characters already.
(defmethod md/starts :bare-ref [_] "tfr")
(defmethod md/after :bare-ref [_]
  {:not "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-/:#.@&=?%+~\\"})
(defmethod md/inline :bare-ref [_ s i ctx]
  ;; (inside a link's text it is text again: md/bare)
  (when-not (:in-link? ctx)
    (when-let [{:keys [end]} (peg/match grammar :bare-ref s i)]
      (let [ref (subs s i end)]
        [end (md/bare [:wikilink {:ref ref :label ref}] ref)]))))

;; ---------------------------------------------------------------------- math

(defmethod md/starts :math [_] "$")
(defmethod md/inline :math [_ s i _]
  (let [prev (when (pos? i) (nth s (dec i)))]
    ;; a dollar sign after a letter, a digit or a backslash is money or an escape
    (when-not (and prev (peg/match grammar :not-math-before s (dec i)))
      (when-let [{:keys [end caps]} (peg/match grammar :math s i)]
        [end [:math {} (:tex caps)]]))))

(defmethod md/block :math-block [_ lines i _]
  (when-let [{:keys [tail]} (:caps (peg/match grammar :math-fence (nth lines i)))]
    (let [n    (count lines)
          bare (md/trimr-blanks tail)]
      ;; closed on its own line: the formula is what stands before the closing $$
      (if (str/ends-with? bare "$$")
        [(inc i) [:math-block {} (md/trim (subs bare 0 (- (count bare) 2)))]]
        (let [end  (loop [j (inc i)]
                     (cond (>= j n) j (str/includes? (nth lines j) "$$") j :else (recur (inc j))))
              body (concat [tail] (subvec lines (inc i) end)
                           (when (< end n) [(let [l (nth lines end)] (subs l 0 (str/index-of l "$$")))]))]
          [(min n (inc end)) [:math-block {} (md/trim (str/join "\n" body))]])))))
(defmethod md/interrupts? :math-block [_ lines i _] (boolean (peg/match grammar :math-fence (nth lines i))))
(defmethod md/begins :math-block [_] "$")

(defn- math-html [opts tex display?]
  ((or (:math opts)
       (fn [tex display?]
         (str "<span class=\"math\"" (when display? " data-display=\"block\"") ">" (md/esc tex) "</span>")))
   tex display?))
(defmethod md/draw :math [opts [_ _ tex]] (math-html opts tex false))
(defmethod md/draw :math-block [opts [_ _ tex]] (str "<p class=\"math-block\">" (math-html opts tex true) "</p>\n"))

;; ----------------------------------------------------------------- footnotes

;; Footnotes are GitHub's (co.fwoar.markdown.gfm), read as it reads them; drawn as
;; the viewer has always drawn them (the marked-footnote extension): a reference is a
;; numbered superscript link, a note referred to again gets a numbered id (-2, -3 …);
;; the notes follow the body under a heading only a screen reader hears, each ending
;; with a link back to every reference to it.

(defn- ref-id [id n] (str "footnote-ref-" id (when (> n 1) (str "-" n))))

(defn- footnote-ref
  "The n-th reference to note `id`, numbered `number`."
  [id n number]
  (str "<sup><a id=\"" (md/esc (ref-id id n)) "\" href=\"#footnote-" (md/esc id)
       "\" data-footnote-ref aria-describedby=\"footnote-label\">"
       (md/esc number) "</a></sup>"))

(defn- footnote-notes
  "The notes after the body: [{:id :number :html :refs}] in order."
  [notes]
  (str "<section class=\"footnotes\" data-footnotes>\n<h2 id=\"footnote-label\" class=\"sr-only\">Footnotes</h2>\n<ol>\n"
       (apply str
              (for [{:keys [id html refs]} notes
                    :let [backs (str/join " "
                                          (for [n (range 1 (inc refs))]
                                            (str "<a href=\"#" (md/esc (ref-id id n)) "\" data-footnote-backref aria-label=\"Back to reference "
                                                 (md/esc id) "\">↩" (when (> n 1) (str "<sup>" n "</sup>")) "</a>")))]]
                (str "<li id=\"footnote-" (md/esc id) "\">\n"
                     ;; the links back go at the end of the note's last paragraph
                     (if (str/ends-with? html "</p>\n")
                       (str (subs html 0 (- (count html) 5)) " " backs "</p>\n")
                       (str html "<p>" backs "</p>\n"))
                     "</li>\n")))
       "</ol>\n</section>\n"))

;; -------------------------------------------------------------- query blocks
;;
;; A fenced block that is a graph query is drawn as its result: ```datalog,
;; optionally with a view (```datalog timeline), or the view alone (```table,
;; ```graph, ```tree, ```timeline) when the block holds a query — a view's name
;; is an ordinary word, so other code under it stays code. The engine knows no
;; graph: whoever draws passes :query-block (fn [info query] -> HTML), and
;; without it the block is the code it was written as.

(defn- query-block [opts language code info]
  (when-let [draw-query (:query-block opts)]
    (when (or (= language "datalog") (peg/match grammar :query code))
      ;; (the code without the line ending a block ends with)
      (draw-query info (if (str/ends-with? code "\n") (subs code 0 (dec (count code))) code)))))

(defmethod md/code-block "datalog" [opts language code info] (query-block opts language code info))
(defmethod md/code-block "table" [opts language code info] (query-block opts language code info))
(defmethod md/code-block "graph" [opts language code info] (query-block opts language code info))
(defmethod md/code-block "tree" [opts language code info] (query-block opts language code info))
(defmethod md/code-block "timeline" [opts language code info] (query-block opts language code info))

;; --------------------------------------------------------------- heading ids

(defn slug
  "A heading's id: its text lower-cased, runs of other characters as hyphens."
  [s]
  (let [s (peg/replace grammar :not-slug (str/lower-case s) (constantly "-"))
        s (if (str/starts-with? s "-") (subs s 1) s)]
    (if (str/ends-with? s "-") (subs s 0 (dec (count s))) s)))

(defn marks
  "The ids of a tree's annotation markers, in the order they open."
  [tree]
  (let [seen (volatile! [])]
    ((fn walk [n] (when (and (not (string? n)) (vector? n))
                    (when (= :ann-open (first n)) (vswap! seen conj (:id (second n))))
                    (run! walk (drop 2 n))))
     tree)
    @seen))

(defn strip-frontmatter
  "Text without a leading YAML frontmatter block (an annotation's anchors, a
  highlight's kind)."
  [text]
  (let [text (str text)]
    (if-let [m (peg/match grammar :frontmatter text)] (subs text (:end m)) text)))

(defn frontmatter-value
  "The value of a top-level key of a text's leading YAML frontmatter block, as
  written (quotes taken off), or nil: an annotation's `kind`."
  [text key]
  (when-let [{:keys [block]} (:caps (peg/match grammar :frontmatter (str text)))]
    (some (fn [line]
            (when (str/starts-with? line (str key ":"))
              (let [v (md/trim (subs line (inc (count key))))]
                (if (and (> (count v) 1) (#{\" \'} (first v)) (= (first v) (last v)))
                  (subs v 1 (dec (count v)))
                  v))))
          (md/split-lines block))))

(defn mark-texts
  "A tree's annotation marks, in the order they open -> [{:id :text}], the text
  being what the mark covers as a reader sees it (a line break as one)."
  [tree]
  (let [order (volatile! [])
        open  (volatile! #{})
        texts (volatile! {})
        add!  (fn [s] (doseq [id @open] (vswap! texts update id str s)))]
    ((fn walk [n]
       (cond
         (string? n) (add! n)
         (vector? n) (case (first n)
                       :ann-open  (let [id (:id (second n))]
                                    (when-not (contains? @texts id) (vswap! order conj id) (vswap! texts assoc id ""))
                                    (vswap! open conj id))
                       :ann-close (vswap! open disj (:id (second n)))
                       (:softbreak :br) (add! "\n")
                       (:raw :fnref :html) nil
                       (run! walk (drop 2 n)))))
     (into [:body {}] (drop 2 tree)))
    (mapv (fn [id] {:id id :text (md/trim (get @texts id))}) @order)))

(defn text-of
  "A tree's text, as a reader would read it out."
  [tree]
  (md/trim (md/text-of tree)))

(def ^:private headings-of
  "The last tree whose headings were asked for, and its headings: [tree headings]."
  (atom nil))

(def ^:private inline-blocks
  "The blocks whose children are inlines (or text): a heading is never among them."
  #{:p :table :pre :html :math-block})

(defn- headings*
  "`headings`, worked out."
  [tree]
  (let [found (volatile! [])
        used  (volatile! #{})]
    ((fn walk [n]
       (when (and (not (string? n)) (vector? n))
         (if (= :h (first n))
           (let [text  (md/text-of n)
                 level (:level (second n))
                 ;; from the heading as written, markup and all (a link's address is
                 ;; part of it): the viewer has always made the id so
                 id    (slug (or (:raw (second n)) text))
                 id    (if (and (#{2 3} level) (or (= "" id) (contains? @used id)))
                         (let [base (if (= "" id) "section" id)]
                           (first (remove @used (cons base (map #(str base "-" %) (iterate inc 2))))))
                         id)]
             (when (#{2 3} level) (vswap! used conj id))
             (vswap! found conj {:level level :id id :text text}))
           ;; (a block whose children are inlines holds no heading)
           (when-not (contains? inline-blocks (first n))
             (run! walk (drop 2 n))))))
     (into [:body {}] (drop 2 tree)))
    ;; the notes' own heading, where there are notes: last, as it is drawn
    (cond-> @found
      (and (map? (second tree)) (seq (gfm/noted tree)))
      (conj {:level 2 :id "footnote-label" :text "Footnotes"}))))

(defn headings
  "A tree's headings, wherever they are, in order -> [{:level :id :text} ...]:
  what a table of contents is made of. The ids are the ones `html` gives the
  headings: a heading's `slug`, and for a second or third level heading whose
  slug (of the heading as written) an earlier one has, the slug with -2, -3 … (\"section\" for one with no
  text), as the viewer's heading index has always numbered them."
  [tree]
  ;; (asked of a page's tree by what reads it and again by what draws it: the last
  ;; tree's are kept, for that tree, not an equal one)
  (let [[seen kept] @headings-of]
    (if (identical? seen tree)
      kept
      (let [made (headings* tree)]
        (reset! headings-of [tree made])
        made))))

;; ------------------------------------------------------------------- dialect

(def dialect
  "The wiki's Markdown: GitHub's, with wikilinks, annotation markers, footnotes
  and math. The bracketed ones are tried before a link; math before emphasis
  can take its underscores."
  (-> (md/extend-dialect gfm/dialect
                         {:blocks   {:before :paragraph :add [:math-block]}
                          :inlines  {:before :image :add [:math :wikilink]}
                          :languages ["datalog" "table" "graph" "tree" "timeline"]
                          :namespaces ['wiki.markdown.wiki]})
      ;; an address written bare stands where the viewer has always drawn one, not
      ;; where GFM's example 19 has it (the owner's decision, facts#ea3e451f): a web
      ;; address only at the start, after whitespace or after one of * _ ~ (, not
      ;; after a quote or a semicolon; an email address not after a slash or a colon
      (update :after merge {:bare-url   {:only " \t\n\r\u00a0*_~("}
                            :bare-email {:not "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._+@/:-"}})))

(def text-dialect
  "The Markdown of a text that is no page: a ticket's detail and outcome, a review
  item's, a fact, an entry of the log. The wiki's, with an object named by its bare
  ref a link to it (:bare-ref), and without raw HTML: a tag in such a text is
  something it speaks of (\"facts#<id>\"), and is drawn as written."
  (-> dialect
      (update :blocks (fn [kinds] (filterv #(not= :html-block %) kinds)))
      (update :inlines (fn [kinds] (conj (filterv #(not= :html %) kinds) :bare-ref)))))

(def html-opts
  "What drawing this dialect needs beyond the tree: headings carry ids (`html`
  gives each the id `headings` lists for it)."
  {:heading-id (fn [node] (slug (md/text-of node)))
   :footnote-ref footnote-ref
   :footnote-notes footnote-notes})

(def ^:private parsed
  "The trees of the texts parsed lately, by their text, a map for each dialect: every
  component that draws from a page's text parses it, on every drawing, and a tree is
  a value."
  (atom {}))

(defn- parse-in
  "Markdown text -> its tree in a dialect, kept under the key `k`."
  [k dialect text]
  (or (get-in @parsed [k text])
      (let [tree (md/parse text dialect)]
        (swap! parsed update k (fn [m] (assoc (if (< (count m) 64) m {}) text tree)))
        tree)))

(defn parse
  "Markdown text -> its tree, in the wiki's dialect."
  [text]
  (parse-in :page dialect text))

(defn parse-text
  "A piece of text that is no page -> its tree (`text-dialect`)."
  [text]
  (parse-in :text text-dialect text))

(defn text-ref?
  "Is what a ref names written as text is (`text-dialect`), and not as a page: a
  month of the log or of the facts, or a place in one?"
  [ref]
  (let [ref (str ref)]
    (or (contains? #{"log" "facts"} (first (str/split ref #"#" 2)))
        (str/starts-with? ref "log:")
        (str/starts-with? ref "facts:"))))

(defn parse-of
  "The text of what a ref names -> its tree, in the dialect it is written in."
  [ref text]
  (if (text-ref? ref) (parse-text text) (parse text)))

(defn with-heading-ids
  "A tree with each heading's id, as `headings` lists it, in its attributes (:id):
  what the HTML gives the heading, what an address points at, and the object the
  heading presents."
  [tree]
  (let [ids  (volatile! (map :id (headings tree)))
        give (fn [x]
               (if (and (= :h (first x)) (map? (second x)))
                 (let [id (first @ids)] (vswap! ids rest) (assoc-in x [1 :id] id))
                 x))
        ;; a node, then its children in order (a child is a node or a text); a
        ;; node with no heading under it is kept as it is, and one whose children
        ;; are inlines (a paragraph, a heading, a table, code) is not looked into
        walk (fn walk [x]
               (if (and (not (string? x)) (vector? x))
                 (let [x (give x)
                       n (if (or (= :h (nth x 0 nil)) (contains? inline-blocks (nth x 0 nil))) 0 (count x))]
                   (loop [i 2 out x]
                     (if (< i n)
                       (let [c (nth x i) c' (walk c)]
                         (recur (inc i) (if (identical? c c') out (assoc out i c'))))
                       out)))
                 x))]
    (into [(first tree) (second tree)] (map walk) (drop 2 tree))))

(defn html
  "A tree as HTML. opts: :wikilink (fn [ref label] -> HTML), :math (fn [tex
  display?] -> HTML), :attributes (co.fwoar.markdown/html's), over `html-opts`."
  ([tree] (html tree nil))
  ([tree opts]
   (md/html (with-heading-ids tree)
            (merge {;; a Markdown link leaves the wiki: it is marked so and opens beside it
                    ;; (as the viewer has always drawn one; a title is not kept)
                    :link (fn [{:keys [href]} inner]
                            (if (and (string? href)
                                     (str/starts-with? href "/")
                                     (not (str/starts-with? href "//"))
                                     (not (str/starts-with? href "/raw/")))
                              (str "<a class=\"wl\" href=\"" (md/esc href) "\">" inner "</a>")
                              (str "<a class=\"ext\" href=\"" (md/esc href) "\" target=\"_blank\" rel=\"noopener\">"
                                   inner "</a>")))
                    :heading-id (fn [[_ attrs :as node]] (or (:id attrs) (slug (md/text-of node))))
                    :footnote-ref footnote-ref
                    :footnote-notes footnote-notes}
                   opts))))
