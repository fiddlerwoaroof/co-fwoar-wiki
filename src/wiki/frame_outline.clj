(ns wiki.frame-outline
  "A page written by expanding an outline (ticket:38742847, [[facts#b20e2eed]]: \"A good page
  should be made by iteratively expanding an outline\"; [[facts#d80f909a]]).

  The stereotype `write-page` asks for the parts: the topics (`outline`), what is under each
  one it says to divide, level by level (`expand`), the text of each topic that is not
  divided (`text`), and the title, lead and related pages (`opening`). **The page is put
  together here** (the filler `page-from-outline`), so its structure is the program's and
  is not asked of a model: the title, the lead, a section for every topic in the outline's
  order at the heading level of its depth, See also, and the Sources, which are the
  citations the text makes. A topic with neither text nor topics under it is refused, never
  left out.

  Each part is checked when it is filled, by the validators here a slot names: an outline's
  headings and sources (`outline-topics`), a section's text (`section-text`: no heading of
  its own, something cited, its quotations the source's words at the place cited).

  `judgment-of-page` puts the graph's judgment of a page together in the same way, from what
  the page is and how it is related to others (the stereotype `judge-page`)."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame-parts :as parts]
            [wiki.namespaces :as nss]
            [wiki.plugin :as plugin]
            [wiki.quote-check :as quote-check]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(def ^:private kept-headings
  "The sections the program writes: no topic may take the name of one."
  #{"sources" "see also"})

(defn- heading-lines
  "The lines of `s` that are headings, those in a fenced block aside."
  [s]
  (loop [[l & more] (str/split-lines (str s)) fenced? false out []]
    (cond (nil? l) out
          (re-find #"^\s{0,3}(?:```|~~~)" l) (recur more (not fenced?) out)
          (and (not fenced?) (re-find #"^\s{0,3}#{1,6}(?:\s|$)" l)) (recur more fenced? (conj out (str/trim l)))
          :else (recur more fenced? out))))

;; ------------------------------------------------------------------ the page

(defn- sections
  "The sections of the topics `topics` (a fill's value) at `path`, as Markdown: a topic's text,
  or the sections under it. `fills`, the frame's by slot name."
  [fills path topics]
  (for [[k topic _] (parts/keyed topics)
        :let [path    (conj path k)
              at      (str/join "." path)
              heading (str (apply str (repeat (inc (count path)) "#")) " " (str/trim (str (get topic "heading"))))
              text    (get fills (str "text:" at))
              under   (parts/items (get fills (str "expand:" at)))]]
    (cond
      (not (str/blank? (str text))) (str heading "\n\n" (str/trim (str text)))
      (seq under) (str heading "\n\n" (str/join "\n\n" (sections fills path under)))
      :else (fail "the section `" at "` (" (get topic "heading") ") has no text: fill `text:" at "`"))))

(defn- source-lines
  "The Sources of a page: each thing its text cites, once, in the order it is first cited — an
  extraction with the document it was made from, where the task's data (`docs`) say it."
  [body docs]
  (let [raws (into {} (keep (fn [{:keys [ref raw]}] (when (and ref raw (not= ref raw)) [ref raw]))) docs)
        refs (distinct (for [{:keys [ns ref]} (quote-check/citations body)] (if (= "facts" ns) (str "facts#" ref) (str ns ":" ref))))
        own  (for [r refs] (str "- [[" r "]]"
                                (when-let [raw (raws r)]
                                  (when-not (some #{raw} refs)
                                    ;; (a name with a bar in it breaks a link: its path is given plain)
                                    (if (str/includes? raw "|") (str " (the extraction of `" (str/replace-first raw "raw:" "raw/") "`)")
                                        (str " (the extraction of [[" raw "]])"))))))]
    (vec own)))

(defn page
  "The page a `write-page` frame's fills come to -> {\"ref\" \"markdown\"}: # title, lead, a
  section for each topic, ## See also, ## Sources. Refused, saying which part, where a
  topic has no text, or where nothing is cited."
  [{:keys [fills docs]}]
  (let [{:strs [title lead see_also]} (get fills "opening")
        topics (parts/items (get fills "outline"))
        _      (when (empty? topics) (fail "the outline has no topic"))
        body   (str (str/trim (str lead)) "\n\n" (str/join "\n\n" (sections fills [] topics)))
        cited  (source-lines body docs)
        _      (when (empty? cited) (fail "no part of the page cites anything"))
        links  (for [r (distinct see_also) :let [r (str/replace (str r) #"^\[\[|\]\]$" "")] :when (not (str/blank? r))] (str "- [[" r "]]"))]
    {"ref" (get-in fills ["subject" "ref"])
     "markdown" (str "# " (str/trim (str title)) "\n\n" body "\n\n"
                     (when (seq links) (str "## See also\n\n" (str/join "\n" links) "\n\n"))
                     "## Sources\n\n" (str/join "\n" cited) "\n")}))

(plugin/filler! "page-from-outline"
  {:doc "The page an outline's topics and their texts come to: title, lead, a section for each topic in the outline's order, See also, and the Sources its text cites."
   :run page})

;; ------------------------------------------------------------------ the parts checked

(defn- source-there?
  "Is there something at the ref `s` names, whatever it says of the place in it?"
  [s]
  (let [s (str/trim (str s))
        [_ linked] (re-find #"\[\[([^\]|]+)(?:\|[^\]]*)?\]\]" s)
        ;; (a ref given plain may be followed by its place: tried whole, then without it)
        plain (when-not linked [s (str/replace s #"\s*[(,].*$" "") (first (str/split s #"\s+" 2))])]
    (boolean (some (fn [r]
                     (let [r (str/trim (str r))]
                       (and (not (str/blank? r))
                            (or (str/starts-with? r "facts#")
                                (try (some-> (nss/readable-file r) (.isFile)) (catch Exception _ false))))))
                   (if linked [linked] plain)))))

(plugin/validator! "outline-topics"
  {:doc "Of an outline: it has a topic; each has a heading of its own, one line and no Markdown heading, that is no section the program writes (See also, Sources); and each names what it rests on, something there is."
   :run (fn [{:keys [value]}]
          (let [topics (parts/items value)
                said   (fn [t] (str/lower-case (str/trim (str (get t "heading")))))
                twice  (set (for [[k n] (frequencies (map said topics)) :when (> n 1)] k))]
            (if (empty? topics)
              ["it has no topic"]
              (vec (mapcat (fn [i t]
                             (let [h (said t) at (str "topic " (inc i) " (" (get t "heading") ")")]
                               (remove nil?
                                       (concat
                                        [(when (str/blank? h) (str at " has no heading"))
                                         (when (or (str/includes? h "\n") (str/starts-with? h "#")) (str at ": a heading is one line, without its #"))
                                         (when (kept-headings h) (str at ": the program writes that section itself"))
                                         (when (twice h) (str at ": another topic has the same heading"))
                                         (when (empty? (get t "sources")) (str at " names no source it rests on"))]
                                        (for [s (get t "sources") :when (not (source-there? s))]
                                          (str at " rests on " (pr-str s) ", which is nothing there is: name a source by its ref, then the place in it"))))))
                           (range) topics)))))})

(defn- misquoted
  "What is wrong with the quotations of the text `s`: each that is not its source's words, at
  the place its citation names (wiki.quote-check, as check-links has it)."
  [s]
  (vec (for [r (quote-check/check-text "the page" s (quote-check/source-cache) (:chosen (quote-check/marks)))
             :when (quote-check/failing? r)]
         (str/replace-first (quote-check/describe r) #"^wiki/the page\.md:" "line "))))

(plugin/validator! "section-text"
  {:doc "Of the text of one section: it has some, and no heading of its own (the program writes the page's), and it cites what it says."
   :run (fn [{:keys [value]}]
          (vec (remove nil?
                       [(when (str/blank? (str value)) "it is empty")
                        (when-let [h (first (heading-lines value))] (str "it has a heading (" h "): the program writes the headings; give the section's text alone"))
                        (when (empty? (quote-check/citations (str value))) "it cites nothing: say where what it says is from, by a link to the source and the place in it")])))})

(plugin/validator! "quotations-in-place"
  {:doc "Of a page's text, or a part of it: every quotation is its source's own words, at the place its citation names."
   :run (fn [{:keys [value]}]
          (misquoted (if (map? value) (str (get value "lead")) (str value))))})

(plugin/validator! "page-opening"
  {:doc "Of a page's opening: a title of one line without its #, and a lead that is text and has no heading."
   :run (fn [{:keys [value]}]
          (let [{:strs [title lead]} (when (map? value) value)]
            (vec (remove nil?
                         [(when (or (str/blank? (str title)) (re-find #"\n|^\s*#" (str title))) "the title is one line, without its #")
                          (when (str/blank? (str lead)) "it has no lead")
                          (when-let [h (first (heading-lines lead))] (str "the lead has a heading (" h ")"))]))))})

(plugin/validator! "page-there"
  {:doc "Of a ref to a page of the wiki: it is there, or a frame this one is a part of, or this one, plans or writes it."
   :run (fn [{:keys [db world value]}]
          (when-not ((requiring-resolve 'wiki.frame/there-or-planned?) db world (str value))
            [(str value " is no page and is not planned")]))})

(plugin/validator! "edits-its-page"
  {:doc "Of the edits of a frame that edits one page: each is of that page."
   :run (fn [{:keys [db world value]}]
          (let [page (some-> (when (and db world)
                               (d/q '[:find ?v . :in $ ?w :where [?s :slot/of ?w] [?s :slot/name "subject"] [?s :slot/value ?v]] db world))
                             json/read-str (get "ref"))]
            (vec (for [[i e] (map-indexed vector (parts/items value))
                       :when (and page (not= (str page) (str/replace (str (get e "ref")) #"^\[\[|\]\]$" "")))]
                   (str "item " (inc i) " is of " (get e "ref") ": this frame edits " page " alone")))))})

;; ------------------------------------------------------------------ the judgment

(defn relation-of
  "The attribute a relation is named by: a model says `about` or `rel/about` as readily as
  `:rel/about`, and means the one thing. (Whether the schema has it is asked after.)"
  [relation]
  (let [said (str/replace (str/trim (str relation)) #"^:" "")]
    (str ":" (if (str/includes? said "/") said (str "rel/" said)))))

(defn judgment
  "The graph's judgment a `judge-page` frame's fills come to -> [{\"ref\" …}], as an ingest's
  graph slot gives one; none where nothing is said of the page."
  [{:keys [fills]}]
  (let [{:strs [type category summary aliases authors year]} (get fills "described")
        none? #(or (nil? %) (and (string? %) (str/blank? %)) (and (sequential? %) (empty? %)))
        anon? (= ["anonymous"] (map #(str/lower-case (str %)) authors))
        rel   (reduce (fn [m {:strs [relation to]}] (update m (relation-of relation) (fnil into []) (parts/items to)))
                      (array-map) (parts/items (get fills "related")))
        it    (into (array-map)
                    (remove (comp none? second))
                    [[":entity/type" type] [":node/category" category] [":node/summary" summary] [":entity/aliases" aliases]
                     [":work/author" (when-not anon? authors)] [":work/anonymous" (when anon? true)] [":work/year" year]
                     ["other" (not-empty (into (array-map) (remove (comp none? second)) rel))]])]
    (if (empty? it) [] [(merge (array-map "ref" (get-in fills ["subject" "ref"])) it)])))

(plugin/filler! "judgment-of-page"
  {:doc "The graph's judgment of one page, from what it is and how it is related to others."
   :run judgment})
