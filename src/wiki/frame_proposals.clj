(ns wiki.frame-proposals
  "What a proposal must hold, where Datalog cannot say it: the functions the proposal
  prototypes' validators name (kind fn; libs/wiki/resources/wiki/frame-proposals.json,
  [[frame-store-harness-for-llm-agents]], ticket:58bf9027). A proposal prototype is a
  frame of kind proposal, one per kind a slot makes (:frame/proposes page, edit, graph,
  review); a slot that makes that kind inherits its validators for each item, through
  the frame rules (slot-proposal, item-validator), and a stereotype overrides one by
  name. What Datalog can say (a page that exists, an edit's old text given and
  different from its new) is said in the prototypes' queries; what reads a fill's text
  or a file is here; a file is read as of the moment judged (`:text-of`), as Datalog's
  :node/exists is the reading's.

  Each is run on one item: given the validator's context (wiki.frame/run-validator)
  with :item the item as the world gave it and :n its place; it returns the violations
  as texts, the texts the world and `frame write` are told. A file is read as
  `:text-of` gives it (`frame write` gives the text earlier edits of the same page
  made), else as it is. Reading sources here is deliberate: a validator, like a script,
  acts as a capability ([[facts#87706098]]).

  Also here, what `frame write` makes of a judgment (`graph-item`) and the slug and
  file a page's ref names: one implementation, which the validators and the writer
  share."
  (:require [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame-parts :as parts]
            [wiki.namespaces :as nss]
            [wiki.plugin :as plugin]
            [wiki.quotes :as quotes]
            [wiki.review :as review]))

;; ------------------------------------------------------------------ refs and files

(defn strip-ref
  "A ref as a world may write it — ref, [[ref]] or [[ref|label]] — bare."
  [r]
  (-> (str r) str/trim (str/replace #"^\[\[|\]\]$" "") (str/replace #"\|.*$" "") str/trim))

(defn page-file
  "The file a page reference names — a ref, [[ref]] or [[ref|label]], or a wiki/ path —
  canonical, or nil where it names no file."
  [ref]
  (let [r (strip-ref ref)
        r (if (and (str/starts-with? r "wiki/") (str/ends-with? r ".md")) (subs r 5 (- (count r) 3)) r)]
    (when-not (str/blank? r)
      (when-let [f (try (nss/readable-file r) (catch Exception _ nil))]
        (let [f (io/file f)] (when (.isFile f) (.getCanonicalPath f)))))))

(defn wiki-page?
  "Is `file` (canonical) a page of wiki/ — the only pages a proposal may edit (a
  federated cache, a source or a raw file is never written)?"
  [file]
  (and file (str/starts-with? (str file) (str (.getCanonicalPath (nss/file "wiki")) "/"))))

(defn slug?
  "Is `ref` the name a new page may have: a lowercase slug?"
  [ref]
  (boolean (re-matches #"[a-z0-9][a-z0-9._-]*" (str/trim (str ref)))))

(defn occurrences
  "How often `part` occurs in `text`, without overlapping (0 for an empty part)."
  [^String text ^String part]
  (if (= "" part) 0
      (loop [i 0 n 0] (let [j (.indexOf text part i)] (if (neg? j) n (recur (+ j (count part)) (inc n)))))))

(defn on-disk
  "A file's text as the working tree has it, or nil where there is none."
  [f]
  (let [f (when f (io/file f))] (when (and f (.isFile f)) (slurp f))))

(defn page-text-of
  "The file `f`'s text as `text-of` gives it — (fn [file] -> text, nil where there is
  none): a check judging as of a commit reads the commit's (wiki.frame/text-at), `frame
  write` what earlier edits left — else as the working tree has it."
  [text-of f]
  ((or text-of on-disk) f))

(defn target-file
  "The file a page's ref names, whether or not it is there now: the file it names where
  there is one, else wiki/<ref>.md (canonical), or nil where the ref names no page."
  [ref]
  (or (page-file ref)
      (let [r (strip-ref ref)]
        (when (slug? r) (.getCanonicalPath (nss/file "wiki" (str r ".md")))))))

;; ------------------------------------------------------------------ judgments

(def aliases
  "Keys a world writes for an attribute without its namespace."
  {"type" ":entity/type" "category" ":node/category" "summary" ":node/summary" "aliases" ":entity/aliases"
   "year" ":work/year" "author" ":work/author" "authors" ":work/author" "anonymous" ":work/anonymous"
   "about" ":rel/about"})

(defn graph-item
  "One judgment as tx-data in the LLM layer's form, by `schema` (graph/schema.json's
  shape: attribute -> {\":graph/layer\" \":graph/values\" \":db/cardinality\"
  \":db/valueType\"}) -> {:item map-or-nil :dropped [text]}: what the schema does not
  take of it, said. The proposal-graph prototype's schema validator refuses a judgment
  with anything dropped; `frame write` stages the item."
  [schema {:strs [ref other] :as it}]
  (let [ref   (strip-ref ref)
        pairs (concat (for [[k v] (dissoc it "ref" "other")] [(get aliases k k) v])
                      (when (map? other) (for [[k v] other] [k v])))
        out   (reduce
               (fn [acc [k v]]
                 (let [spec  (get schema k)
                       many? (= ":db.cardinality/many" (get spec ":db/cardinality"))
                       ref?  (= ":db.type/ref" (get spec ":db/valueType"))
                       vals  (remove #(or (nil? %) (and (string? %) (str/blank? %))) (if (sequential? v) v [v]))
                       known (get spec ":graph/values")
                       bad   (when (seq known) (remove (set known) vals))]
                   (cond
                     (not (str/starts-with? (str k) ":")) (update acc :dropped conj (str "\"" k "\" (not an attribute)"))
                     (nil? spec)        (update acc :dropped conj (str k " (not in the schema)"))
                     (#{"pipeline" "derived" "meta"} (get spec ":graph/layer")) (update acc :dropped conj (str k " (the " (get spec ":graph/layer") " layer's)"))
                     (empty? vals)      acc
                     (seq bad)          (update acc :dropped conj (str k " " (json/write-str (vec bad)) " (not one of " (str/join ", " known) ")"))
                     :else
                     (let [vals (if ref? (map #(if (string? %) [":node/ref" (strip-ref %)] %) vals) vals)]
                       (assoc-in acc [:item k] (if many? (vec vals) (first vals)))))))
               {:item (array-map ":node/ref" ref) :dropped []} pairs)]
    (if (and (seq ref) (> (count (:item out)) 1)) out (assoc out :item nil))))

(defn graph-schema
  "The schema as the graph `db` holds it — its attributes as entities (:attr/ident,
  :attr/layer, :attr/values, :attr/kind), and which hold many values as the database's
  own schema says (`(:schema db)`: without it a judgment of several authors would keep
  one) — in graph/schema.json's shape, as much of it as `graph-item` checks by."
  [db]
  (let [many (set (for [[a spec] (:schema db) :when (= :db.cardinality/many (:db/cardinality spec))] a))
        rows (d/q '[:find ?a ?k ?l :where [?s :attr/ident ?a] [?s :attr/kind ?k] [?s :attr/layer ?l]] db)
        vals (reduce (fn [m [a v]] (update m a (fnil conj []) v)) {}
                     (d/q '[:find ?a ?v :where [?s :attr/ident ?a] [?s :attr/values ?v]] db))]
    (into {} (for [[a k l] rows]
               [(str a) (cond-> {":graph/layer" l}
                          (= "ref" k) (assoc ":db/valueType" ":db.type/ref")
                          (contains? many a) (assoc ":db/cardinality" ":db.cardinality/many")
                          (seq (get vals a)) (assoc ":graph/values" (vec (sort (get vals a)))))]))))

;; ------------------------------------------------------------------ the validators

(defn- item-fn!
  "Register a fn validator run on each item: `check` (fn [item ctx] -> [text])."
  [name doc check]
  (plugin/validator! name {:doc doc :item? true :run (fn [{:keys [item] :as ctx}] (vec (check item ctx)))}))

(defn- ref-of [m] (let [r (get m "ref")] (when (and (string? r) (not (str/blank? r))) (strip-ref r))))

(item-fn! "page-object" "Of a proposed page: the item is an object with a \"ref\"."
  (fn [it _] (when-not (and (map? it) (ref-of it)) ["each item is an object with \"ref\" and \"markdown\""])))

(item-fn! "page-slug" "Of a proposed page: its ref is a lowercase slug, a page of wiki/'s name."
  (fn [it _] (when-let [r (and (map? it) (ref-of it))]
               (when-not (slug? (get it "ref")) [(str "\"" r "\" is no page's name: a lowercase slug")]))))

(item-fn! "page-markdown" "Of a proposed page: its whole Markdown is given."
  (fn [it _] (when-let [r (and (map? it) (ref-of it))]
               (when (str/blank? (str (get it "markdown"))) [(str "give " r "'s whole page as \"markdown\"")]))))

(item-fn! "page-sources" "Of a proposed page: its Markdown has a ## Sources section."
  (fn [it _] (when-let [r (and (map? it) (ref-of it))]
               (let [md (str (get it "markdown"))]
                 (when (and (not (str/blank? md)) (not (re-find #"(?m)^## Sources\s*$" md)))
                   [(str r "'s page has no ## Sources section")])))))

(defn- sources-of
  "The extractions cited by any of `texts`, as {name text}."
  [& texts]
  (into {} (for [n (distinct (mapcat quotes/cited-sources texts))] [n (slurp (nss/file "sources" n))])))

(item-fn! "quotations" "Of a proposed page or edit: each quotation its text makes is found in the extractions it cites (an edit's: those its new text or the page cites)."
  (fn [it {:keys [slot text-of]}]
    (when (map? it)
      (case (get slot "makes")
        ("page" "addition") (quotes/unfound (str (get it "markdown")))
        "edit" (let [f   (target-file (get it "ref"))
                     cur (when (wiki-page? f) (page-text-of text-of f))
                     new (str (get it "new"))]
                 (quotes/unfound new (sources-of new cur)))
        nil))))

(defn math-outside
  "What of a Markdown text looks like mathematics written outside LaTeX: a superscript
  character, an angle, ceiling or floor bracket, or `x^y` — outside code and `$…$`,
  `$$…$$` (an escaped dollar is no delimiter). Subscripts are left alone: they are mostly
  chemistry in prose (H₂O). AGENTS.md: mathematics is written as LaTeX (ticket:e64b468c)."
  [markdown]
  (let [t (-> (str markdown)
              (str/replace #"(?s)```.*?```" " ")
              (str/replace #"`[^`\n]*`" " ")
              (str/replace "\\$" " ")
              (str/replace #"(?s)\$\$.*?\$\$" " ")
              (str/replace #"\$[^$\n]+\$" " "))]
    (vec (distinct (map #(if (string? %) % (first %))
                        (re-seq #"[\x{2070}\x{00B9}\x{00B2}\x{00B3}\x{2074}-\x{207F}⟨⟩⌈⌉⌊⌋]|[\p{L}\p{N})\]]\^[\p{L}\p{N}({]" t))))))

(item-fn! "page-math" "Of a proposed page or edit: its mathematics is LaTeX ($…$), not Unicode or a bare x^y outside math."
  (fn [it _]
    (when (map? it)
      (when-let [found (seq (math-outside (str (or (get it "markdown") (get it "new")))))]
        [(str "mathematics outside $…$: " (str/join " " (take 8 found))
              " — write it as LaTeX ($n^\\kappa$, $\\langle n, m, k \\rangle$)")]))))

(item-fn! "edit-object" "Of a proposed edit: the item is an object with a \"ref\"."
  (fn [it _] (when-not (and (map? it) (ref-of it)) ["each item is an object with \"ref\", \"old\" and \"new\""])))

(item-fn! "edit-once" "Of a proposed edit: its old text occurs exactly once in the page it changes, as the page is (or as earlier edits of it left it, in `frame write`)."
  (fn [it {:keys [text-of]}]
    (when-let [r (and (map? it) (ref-of it))]
      (let [{:strs [old new]} it f (target-file r) text (when (wiki-page? f) (page-text-of text-of f))]
        (when (and text (not (str/blank? (str old))) (not= old new))
          (let [n (occurrences text (str old))]
            (when (not= 1 n)
              [(str "\"old\" occurs " n " times in " r ", not once: quote it exactly, with enough around it to be unique")])))))))

(item-fn! "addition-object" "Of a proposed addition: the item is an object with the \"ref\" of the page it adds to and the paragraphs it adds, as \"markdown\"."
  (fn [it _] (cond (not (and (map? it) (ref-of it))) ["each item is an object with \"ref\" and \"markdown\""]
                   (str/blank? (str (get it "markdown"))) [(str "give the paragraphs added to " (ref-of it) " as \"markdown\"")])))

(item-fn! "graph-object" "Of a proposed judgment: the item is an object with a \"ref\"."
  (fn [it _] (when-not (and (map? it) (ref-of it)) ["each item is an object with \"ref\" and what is judged of it"])))

(plugin/validator! "graph-schema"
  {:doc "Of a proposed judgment: it asserts only attributes of the schema's LLM layer (by name, or an alias a world may write), each value one the schema lists where it lists them — the schema read from the graph's attributes as entities."
   :item? true
   :run (fn [{:keys [db item]}]
          (cond
            (nil? db) {"outcome" "n/a" "why" "no graph to read the schema from"}
            (not (and (map? item) (ref-of item))) []
            :else (let [{it :item dropped :dropped} (graph-item (graph-schema db) item)]
                    (cond (seq dropped) (mapv #(str "not taken: " %) dropped)
                          (nil? it)     [(str "nothing the schema takes is judged of " (ref-of item))]
                          :else         []))))})

(plugin/validator! "graph-refs"
  {:doc "Of a proposed judgment: each value of a reference attribute (an author, what it is about, what it is part of) names a node of the graph, or a page or judgment some item of this world names — never a bare name. A person not yet in the wiki is a new page or a judgment of their own (ticket:e64b468c)."
   :item? true
   :run (fn [{:keys [db world item]}]
          (cond
            (nil? db) {"outcome" "n/a" "why" "no graph to read"}
            (not (and (map? item) (ref-of item))) []
            :else
            (let [{it :item} (graph-item (graph-schema db) item)
                  named (if world
                          ;; (its own, and the frames' it is a part of)
                          (set (for [w (parts/within db world)
                                     r (d/q '[:find [?r ...] :in $ ?w :where [?s :slot/of ?w] [?i :item/of ?s] [?i :item/names ?p] [?p :node/ref ?r]] db w)]
                                 r))
                          #{})]
              (vec (for [[k v] (dissoc it ":node/ref")
                         [_ r] (filter #(and (vector? %) (= ":node/ref" (first %))) (if (and (sequential? v) (vector? (first v))) v [v]))
                         :when (not (or (contains? named r)
                                        (d/q '[:find ?e . :in $ ?r :where [?e :node/ref ?r]] db r)))]
                     (str k " names " (pr-str r) ", which is no node of the graph and no page this world proposes: name a page's ref (a lowercase slug), and propose a page or a judgment for one not yet in the wiki"))))))})

(item-fn! "review-question" "Of a proposed review item: it is an object with its question."
  (fn [it _] (cond (not (map? it)) ["each item is an object with its \"question\""]
                   (str/blank? (str (get it "question"))) ["no question"])))

(item-fn! "review-kind" "Of a proposed review item: its kind, where it gives one, is one the review queue knows."
  (fn [it _] (when (map? it)
               (let [k (get it "kind")]
                 (when-not (or (nil? k) (and (string? k) (str/blank? k)) (contains? review/kinds k))
                   [(str "unknown kind " k " (known: " (str/join " " (sort (keys review/kinds))) ")")])))))
