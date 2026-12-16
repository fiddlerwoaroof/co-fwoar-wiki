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
    :footnote-def [:cat :indent3 "[^" [:as :id [:+ [:not-in "] \t\n\r\f"]]] "]:" [:* :sp] [:as :text [:* :any]] :end]
    :footnote-ref [:cat "[^" [:as :id [:+ [:not-in "] \t\n\r\f"]]] "]"]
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
  (when-not (:in-link? ctx)
    (when-let [{:keys [end]} (peg/match grammar :bare-ref s i)]
      (let [ref (subs s i end)]
        [end [:wikilink {:ref ref :label ref}]]))))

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

(defn- math-html [opts tex display?]
  ((or (:math opts)
       (fn [tex display?]
         (str "<span class=\"math\"" (when display? " data-display=\"block\"") ">" (md/esc tex) "</span>")))
   tex display?))
(defmethod md/draw :math [opts [_ _ tex]] (math-html opts tex false))
(defmethod md/draw :math-block [opts [_ _ tex]] (str "<p class=\"math-block\">" (math-html opts tex true) "</p>\n"))

;; ----------------------------------------------------------------- footnotes

(defmethod md/prepare :footnote-defs [_ state]
  ;; a note goes on through indented lines, blank ones between them, and lines
  ;; continuing its paragraph
  (let [ctx (:ctx state)
        [notes lines]
        (md/outside-fences
         (:lines state) {:notes {} :order []}
         (fn [acc line i lines _]
           (if-let [{:keys [id text]} (:caps (peg/match grammar :footnote-def line))]
             (let [n   (count lines)
                   end (loop [j (inc i)]
                         (cond (>= j n) j
                               (>= (md/indent-of (nth lines j)) 4) (recur (inc j))
                               (and (md/blank? (nth lines j))
                                    (let [m (loop [m j] (if (and (< m n) (md/blank? (nth lines m))) (recur (inc m)) m))]
                                      (and (< m n) (>= (md/indent-of (nth lines m)) 4))))
                               (recur (inc j))
                               (and (not (md/blank? (nth lines j))) (not (md/blank? (nth lines (dec j))))
                                    (not (md/interrupts-paragraph? lines j ctx))
                                    (not (peg/match grammar :footnote-def (nth lines j))))
                               (recur (inc j))
                               :else j))
                   body (into [text] (map #(md/strip-indent % 4) (subvec lines (inc i) end)))]
               [(-> acc
                    (assoc-in [:notes id] body)
                    (update :order #(if (contains? (:notes acc) id) % (conj % id))))
                false (- end i 1)])
             [acc true 0])))]
    (-> state
        (assoc :lines lines)
        (assoc-in [:ctx :footnotes] (set (keys (:notes notes))))
        (assoc-in [:ctx :footnote-lines] notes))))

(defmethod md/starts :fnref [_] "[")
(defmethod md/inline :fnref [_ s i ctx]
  (when-let [{end :end {:keys [id]} :caps} (peg/match grammar :footnote-ref s i)]
    ;; only a note that is defined
    (when (contains? (:footnotes ctx) id)
      [end [:fnref {:id id}]])))
(defmethod md/text :fnref [_] "")

(defmethod md/complete :footnotes [_ tree ctx]
  (let [{:keys [notes order]} (:footnote-lines ctx)]
    (update tree 1 assoc
            :footnotes (into {} (for [[id lines] notes] [id (:blocks (md/parse-blocks lines ctx))]))
            :order (vec order))))

(defn- referred
  "The footnote ids referred to, in order of first reference."
  [tree]
  (let [seen (volatile! [])]
    ((fn walk [n] (when (vector? n)
                    (when (and (= :fnref (first n)) (not (some #{(:id (second n))} @seen)))
                      (vswap! seen conj (:id (second n))))
                    (run! walk (drop 2 n))))
     tree)
    @seen))

;; Drawn as the viewer has always drawn them (the marked-footnote extension): a
;; reference is a numbered superscript link, a note referred to again gets a
;; numbered id (-2, -3 …); the notes follow the body under a heading only a screen
;; reader hears, each ending with a link back to every reference to it.

(defn- noted
  "The footnote ids that are both referred to and defined, in order of first reference."
  [tree]
  (filterv #(contains? (:footnotes (second tree)) %) (referred tree)))

(defmethod md/drawing :footnotes [_ tree opts]
  ;; notes are numbered by first reference; ::seen counts the references drawn to each
  (let [ids (noted tree)]
    (assoc opts ::ids ids ::numbers (into {} (map-indexed (fn [i id] [id (str (inc i))]) ids))
           ::seen (volatile! {}))))

(defn- ref-id [id n] (str "footnote-ref-" id (when (> n 1) (str "-" n))))

(defmethod md/draw :fnref [opts [_ {:keys [id]}]]
  (let [n (get (vswap! (::seen opts) update id (fnil inc 0)) id)]
    (str "<sup><a id=\"" (md/esc (ref-id id n)) "\" href=\"#footnote-" (md/esc id)
         "\" data-footnote-ref aria-describedby=\"footnote-label\">"
         (md/esc (get (::numbers opts) id id)) "</a></sup>")))

(defmethod md/append :footnotes [_ tree opts]
  (let [notes (:footnotes (second tree))]
    (when-let [ids (seq (::ids opts))]
      (str "<section class=\"footnotes\" data-footnotes>\n<h2 id=\"footnote-label\" class=\"sr-only\">Footnotes</h2>\n<ol>\n"
           (apply str
                  (for [id ids
                        :let [body  (md/children-html opts (get notes id))
                              ;; references drawn in the body, and any in the notes drawn so far
                              refs  (get @(::seen opts) id 1)
                              backs (str/join " "
                                              (for [n (range 1 (inc refs))]
                                                (str "<a href=\"#" (md/esc (ref-id id n)) "\" data-footnote-backref aria-label=\"Back to reference "
                                                     (md/esc id) "\">↩" (when (> n 1) (str "<sup>" n "</sup>")) "</a>")))]]
                    (str "<li id=\"footnote-" (md/esc id) "\">\n"
                         ;; the links back go at the end of the note's last paragraph
                         (if (str/ends-with? body "</p>\n")
                           (str (subs body 0 (- (count body) 5)) " " backs "</p>\n")
                           (str body "<p>" backs "</p>\n"))
                         "</li>\n")))
           "</ol>\n</section>\n"))))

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
    ((fn walk [n] (when (vector? n)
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

(defn headings
  "A tree's headings, wherever they are, in order -> [{:level :id :text} ...]:
  what a table of contents is made of. The ids are the ones `html` gives the
  headings: a heading's `slug`, and for a second or third level heading whose
  slug (of the heading as written) an earlier one has, the slug with -2, -3 … (\"section\" for one with no
  text), as the viewer's heading index has always numbered them."
  [tree]
  (let [found (volatile! [])
        used  (volatile! #{})]
    ((fn walk [n]
       (when (vector? n)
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
           (run! walk (drop 2 n)))))
     (into [:body {}] (drop 2 tree)))
    ;; the notes' own heading, where there are notes: last, as it is drawn
    (cond-> @found
      (and (map? (second tree)) (seq (noted tree)))
      (conj {:level 2 :id "footnote-label" :text "Footnotes"}))))

;; ------------------------------------------------------------------- dialect

(def dialect
  "The wiki's Markdown: GitHub's, with wikilinks, annotation markers, footnotes
  and math. The bracketed ones are tried before a link; math before emphasis
  can take its underscores."
  (md/extend-dialect gfm/dialect
                     {:blocks   {:before :paragraph :add [:math-block]}
                      :inlines  {:before :image :add [:math :wikilink :fnref]}
                      :prepare  {:before :link-defs :add [:footnote-defs]}
                      :complete [:footnotes]
                      :finish   [:footnotes]
                      :languages ["datalog" "table" "graph" "tree" "timeline"]
                      :namespaces ['wiki.markdown.wiki]}))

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
  {:heading-id (fn [node] (slug (md/text-of node)))})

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
        ;; node with no heading under it is kept as it is
        walk (fn walk [x]
               (if (vector? x)
                 (let [x (give x)
                       n (count x)]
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
                    :heading-id (fn [[_ attrs :as node]] (or (:id attrs) (slug (md/text-of node))))}
                   opts))))
