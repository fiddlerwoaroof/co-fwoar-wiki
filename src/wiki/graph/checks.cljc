(ns wiki.graph.checks
  "Graph health checks over the store — pure functions of the db, shared by the
  graph itself (wiki.graph.health asserts each check and what it finds as entities,
  which the UI document `health` shows), the viewer's /graph \"health\" panel, the
  CLI (`wiki graph-check`, `wiki check-links`, `node scripts/graph.cjs check`) and
  `wiki draft-graph-tx`'s target selection.

  Each check -> {:id :level (\"error\"|\"warn\"|\"info\") :title :hint
                 :items [{:ref :detail}]}.
  See the [[graph-store]] wiki page."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.graph :as mg]))

(def llm-rel
  "The typed relations the LLM layer asserts."
  [:work/author :rel/about :rel/broader :rel/part-of :rel/influenced-by
   :rel/responds-to :rel/critiques :rel/defends :rel/opposes :rel/member-of
   :rel/student-of])

(def ^:private asset #"(?i)\.(png|jpe?g|gif|svg|css|ico|webp|js)$")

(defn- ref-items [refs]
  (mapv (fn [r] {:ref r}) (sort refs)))

(defn untyped [db]
  {:id    "untyped"
   :level "error"
   :title "Wiki pages with no LLM-layer facts"
   :hint  "every ingest writes one graph/llm/ transaction for its pages — draft one with bin/wiki draft-graph-tx --untyped"
   :items (ref-items
           (d/q '[:find [?r ...]
                  :where
                  [?p :node/ns "wiki"]
                  [?p :node/exists true]
                  (not [?p :entity/type _])
                  [?p :node/ref ?r]]
                db))})

(defn undeclared-types [db]
  (let [declared (set (map first (d/q '[:find ?n :where [?t :type/name ?n]] db)))
        used     (d/q '[:find ?type (count ?e) :where [?e :entity/type ?type]] db)
        supers   (d/q '[:find ?n ?p :where [?t :type/name ?n] [?t :type/isa ?p]] db)]
    {:id    "undeclared-types"
     :level "warn"
     :title "Types not declared in graph/types.json"
     :hint  "add the type (with its supertypes) to graph/types.json, or correct the :entity/type"
     :items (vec (concat
                  (when (seq declared) ; a knowledge base with no types file declares nothing
                    (for [[type n] (sort used) :when (not (declared type))]
                      {:label (str type " — the :entity/type of " n " node(s)")}))
                  (for [[n p] (sort supers) :when (not (declared p))]
                    {:label (str n " isa " p ", which is not declared")})))}))

(defn type-cycles [db]
  (let [parents (reduce (fn [m [n p]] (update m n (fnil conj #{}) p)) {}
                        (d/q '[:find ?n ?p :where [?t :type/name ?n] [?t :type/isa ?p]] db))
        reaches (fn reaches [seen n]
                  (reduce (fn [seen p] (if (seen p) seen (reaches (conj seen p) p)))
                          seen (parents n)))]
    {:id    "type-cycles"
     :level "error"
     :title "Types that are their own supertype"
     :hint  "graph/types.json: a type's isa chain leads back to it"
     :items (vec (for [n (sort (keys parents)) :when ((reaches #{} n) n)] {:label n}))}))

(defn- head16 [s]
  (subs s 0 (min 16 (count s))))

(defn stale
  "A page edited after every LLM transaction that asserted about it (or read it,
  :tx/basis). Timestamps are UTC ISO strings, so they compare lexically."
  [db]
  {:id    "stale"
   :level "warn"
   :title "Stale LLM facts (page edited since its graph facts were written)"
   :hint  "re-review: bin/wiki draft-graph-tx --stale (a transaction listing the page in :tx/basis marks it current, even with no changes)"
   :items (->> (d/q '[:find ?r ?m (max ?c)
                      :where
                      [?p :node/ns "wiki"]
                      [?p :node/modified-at ?m]
                      [?p :node/ref ?r]
                      (or-join [?p ?tx]
                               [?tx :tx/basis ?p]
                               (and [?p ?a _ ?tx] [?tx :tx/source "llm"]))
                      [?tx :tx/committed ?c]]
                    db)
               (filter (fn [[_ m c]] (pos? (compare m c))))
               (sort-by (fn [[r m _]] [m r]))
               reverse
               (mapv (fn [[r m c]]
                       {:ref r :detail (str "page " (head16 m) " > facts " (head16 c))})))})

(defn cycles
  "Cycles in a hierarchical relation (is-a / part-of must be acyclic), each as the
  vector of refs along the cycle."
  [db attr]
  (let [edges (d/q '[:find ?a ?b
                     :in $ ?attr
                     :where [?x ?attr ?y] [?x :node/ref ?a] [?y :node/ref ?b]]
                   db attr)
        adj   (reduce (fn [m [a b]] (update m a (fnil conj []) b)) {} (sort edges))
        color (volatile! {}) ; 1 = on stack, 2 = done
        seen  (volatile! #{})
        found (volatile! [])
        visit (fn visit [n stack]
                (vswap! color assoc n 1)
                (let [stack (conj stack n)]
                  (doseq [m (get adj n)]
                    (let [c (get @color m)]
                      (cond
                        (= c 1) (let [cyc (subvec stack (.indexOf stack m))
                                      k   (sort cyc)]
                                  (when-not (contains? @seen k)
                                    (vswap! seen conj k)
                                    (vswap! found conj cyc)))
                        (nil? c) (visit m stack)))))
                (vswap! color assoc n 2))]
    (doseq [n (sort (keys adj))]
      (when-not (get @color n)
        (visit n [])))
    @found))

(defn hierarchy-cycles [db]
  {:id    "cycles"
   :level "warn"
   :title "Cycles in the concept / part-whole hierarchy"
   :hint  "is-a and part-of must be acyclic — retract the wrong edge in a graph/llm/ transaction"
   :items (vec (for [attr [:rel/broader :rel/part-of]
                     cyc  (cycles db attr)]
                 {:ref    (first cyc)
                  :detail (str attr ": " (str/join " → " (conj cyc (first cyc))))}))})

(defn minted [db]
  {:id    "minted"
   :level "info"
   :title "Things the LLM layer refers to that have no page"
   :hint  "candidates for new pages (or typos in a transaction)"
   ;; (by the attributes that are references: in `[?src _ ?m]` any number equal to the
   ;; node's entity id — a count of words, of characters — would be one to it). A record
   ;; is a thing with no page (graph/types.json), so neither one nor what only records
   ;; name is a candidate: a harness's task and frames, and the page names a world
   ;; proposed that its apply wrote under another.
   :items (->> (d/q '[:find ?r (count ?src)
                      :in $ [?ref ...]
                      :where
                      [?m :node/exists false ?tx]
                      [?tx :tx/source "llm"]
                      [?m :node/ref ?r]
                      (not [?m :entity/isa "record"])
                      [?src ?ref ?m]
                      (not [?src :entity/isa "record"])
                      ;; a finding about it (wiki.graph.health) is not a reference to it
                      (not [?src :finding/of _])]
                    db (mg/ref-attrs db))
               (sort-by (fn [[r n]] [(- n) r]))
               (mapv (fn [[r n]] {:ref r :detail (str n " reference(s)")})))})

(defn uncited-facts [db]
  {:id    "uncited-facts"
   :level "warn"
   :title "Facts no wiki page cites"
   :hint  "every fact recorded in facts/ should ground some page"
   :items (ref-items
           (d/q '[:find [?r ...]
                  :where
                  [?f :fact/time _]
                  [?f :node/ref ?r]
                  (not-join [?f] [?p :node/cites ?f] [?p :node/ns "wiki"])
                  (not-join [?f] [?p :node/links-to ?f] [?p :node/ns "wiki"])]
                db))})

(defn duplicate-org-ids
  "Only the document (first) ID matters for \"same note\"; headline IDs can repeat
  across versions too, which is the same signal."
  [db]
  {:id    "org-duplicates"
   :level "warn"
   :title "Raw notes sharing an org-roam ID (two versions of one note)"
   :hint  "reconcile into one page/source per AGENTS.md — the org-roam :ID: is the note's identity"
   :items (->> (d/q '[:find ?id (distinct ?r)
                      :where
                      [?e :node/org-id ?id]
                      [?e :node/ns "raw"]
                      [?e :node/ref ?r]]
                    db)
               (filter (fn [[_ rs]] (> (count rs) 1)))
               (map (fn [[id rs]]
                      (let [rs (sort rs)]
                        {:ref    (first rs)
                         :detail (str "org-id " id " also in " (str/join ", " (rest rs)))})))
               (sort-by (juxt :ref :detail))
               vec)})

(defn uningested-raw
  "raw/ files no wiki page reaches: not cited/linked directly, not via a cited
  parent directory, not via a cited sources/ extraction, not via a cited source
  sharing its org-roam ID."
  [db]
  (let [reached   (set (d/q '[:find [?r ...]
                              :where
                              [?p :node/ns "wiki"]
                              (or [?p :node/cites ?t] [?p :node/links-to ?t])
                              [?t :node/ref ?r]]
                            db))
        via-source (set (d/q '[:find [?rr ...]
                               :where
                               [?s :source/extracted-from ?raw]
                               [?raw :node/ref ?rr]]
                             db))
        cited-sources (vec (filter #(str/starts-with? % "source:") reached))
        extracted-cited (set (d/q '[:find [?rr ...]
                                    :in $ [?sr ...]
                                    :where
                                    [?s :node/ref ?sr]
                                    [?s :source/extracted-from ?raw]
                                    [?raw :node/ref ?rr]]
                                  db cited-sources))
        cited-org (set (d/q '[:find [?id ...]
                              :in $ [?sr ...]
                              :where [?s :node/ref ?sr] [?s :node/org-id ?id]]
                            db cited-sources))
        dirs      (for [r reached :when (str/starts-with? r "raw:")]
                    (str (str/replace (subs r 4) #"/$" "") "/"))
        raws      (d/q '[:find ?r ?e
                         :where
                         [?e :node/ns "raw"] [?e :node/exists true] [?e :node/ref ?r]]
                       db)]
    {:id    "uningested-raw"
     :level "info"
     :title "Raw sources no wiki page reaches"
     :hint  "ingest candidates (cited neither directly, via a parent directory, a cited extraction, nor a shared org-roam ID)"
     :items (->> raws
                 (keep (fn [[r e]]
                         (let [path (subs r 4)
                               base (last (str/split path #"/"))]
                           (when-not (or (= base "ABOUT.md")
                                         (re-find asset path)
                                         (str/starts-with? (str base) ".")
                                         (reached r)
                                         (extracted-cited r)
                                         (some #(str/starts-with? path %) dirs)
                                         (some cited-org
                                               (d/q '[:find [?id ...] :in $ ?e
                                                      :where [?e :node/org-id ?id]]
                                                    db e)))
                             {:ref    r
                              :detail (if (via-source r)
                                        "extracted to sources/, not cited"
                                        "")}))))
                 (sort-by :ref)
                 vec)}))

(defn works-without-author [db]
  {:id    "works-no-author"
   :level "info"
   :title "Works with no author edge"
   :hint  "often the author has no page yet — see the minted list"
   :items (ref-items
           (d/q '[:find [?r ...]
                  :where
                  [?w :entity/type "work"]
                  [?w :node/ns "wiki"]
                  (not [?w :work/author _])
                  [?w :node/ref ?r]]
                db))})

(defn people-without-dates [db]
  {:id    "people-no-dates"
   :level "info"
   :title "People with no life dates"
   :hint  "add :person/born / :person/died only where a page states them"
   :items (ref-items
           (d/q '[:find [?r ...]
                  :where
                  [?p :entity/type "person"]
                  (not [?p :person/born _])
                  (not [?p :person/died _])
                  [?p :node/ref ?r]]
                db))})

(def category-types
  "The index's category vs the entity type (both are the LLM's; this is where
  the graph keeps it honest instead of overwriting it). Meta is not here: it holds the
  tool's documentation and the invented example pages the views present, which are of
  every type a view presents (an example author is a person)."
  {"Concepts" #{"idea" "concept" "doctrine" "topic" "school" "period" "event"}
   ;; a tool that is not the wiki's own (an app, a library) is an entity
   "Entities" #{"person" "institution" "place" "work" "text-collection" "school"
                "event" "topic" "tool"}
   "Sources"  #{"source-page" "work" "text-collection"}})

(defn category-mismatch [db]
  {:id    "category-mismatch"
   :level "info"
   :title "a page's index category disagrees with its entity type"
   :hint  "correct :node/category, or :entity/type"
   :items (->> (d/q '[:find ?r ?cat ?type
                      :where
                      [?p :node/category ?cat]
                      [?p :entity/type ?type]
                      [?p :node/ref ?r]]
                    db)
               (filter (fn [[_ cat type]]
                         (when-let [ok (category-types cat)]
                           (not (ok type)))))
               sort
               (mapv (fn [[r cat type]]
                       {:ref r :detail (str "category: " cat "; type: " type)})))})

(defn untyped-notes
  "Operator notes (annotations with a note body) the LLM layer hasn't read yet —
  the queue for treating notes as arguments (critiques / responds-to / about). A
  note counts as read once it carries a typed relation or appears in some LLM
  transaction's :tx/basis (reviewed, nothing to assert — e.g. a translation)."
  [db]
  (let [read? (into (set (d/q '[:find [?r ...]
                                :in $ [?a ...]
                                :where [?n :ann/kind _] [?n ?a _] [?n :node/ref ?r]]
                              db llm-rel))
                    (d/q '[:find [?r ...]
                           :where
                           [?tx :tx/source "llm"]
                           [?tx :tx/basis ?n]
                           [?n :ann/kind _]
                           [?n :node/ref ?r]]
                         db))]
    {:id    "untyped-notes"
     :level "info"
     :title "Operator notes not yet read into the graph"
     :hint  "does the note critique, respond to, or connect pages? bin/wiki draft-graph-tx --notes"
     :items (->> (d/q '[:find ?r ?note
                        :where
                        [?n :ann/kind "annotation"]
                        [?n :ann/note ?note]
                        [(not= ?note "")]
                        [?n :node/ref ?r]]
                      db)
                 (remove (fn [[r _]] (read? r)))
                 (sort-by first)
                 (mapv (fn [[r note]]
                         (let [s (str/replace note #"\s+" " ")]
                           {:ref r :detail (subs s 0 (min 90 (count s)))}))))}))

(defn stale-embeddings
  "Documents whose vectors predate their current text, or that have none."
  [db]
  {:id    "stale-embeddings"
   :level "info"
   :title "Embeddings older than their document, or missing"
   :hint  "check the embedding model, then bin/wiki build-embeddings (incremental)"
   :items (vec (sort-by :ref
                        (concat
                         (for [r (d/q '[:find [?r ...]
                                        :where [?n :embed/stale true] [?n :node/ref ?r]]
                                      db)]
                           {:ref r :detail "edited since it was embedded"})
                         (for [r (d/q '[:find [?r ...]
                                        :where
                                        [?n :node/indexed true]
                                        (not [?n :embed/hash _])
                                        [?n :node/ref ?r]]
                                      db)]
                           {:ref r :detail "not embedded"}))))})

(defn stale-summaries
  "Page summaries written from an older version of the page, or left blank."
  [db]
  {:id    "stale-summaries"
   :level "info"
   :title "Page summaries older than their page, or blank"
   :hint  "the server regenerates a stale summary when the page is next viewed; bin/wiki summaries regen REF"
   :items (vec (sort-by :ref
                        (concat
                         (for [r (d/q '[:find [?r ...]
                                        :where [?n :summary/stale true] [?n :node/ref ?r]]
                                      db)]
                           {:ref r :detail "page changed since"})
                         (for [r (d/q '[:find [?r ...]
                                        :where [?n :summary/text ""] [?n :node/ref ?r]]
                                      db)]
                           {:ref r :detail "blank"}))))})

(defn uncatalogued
  "A wiki page with no category or no summary: it is missing from the index, or
  listed with nothing said of it."
  [db]
  {:id    "uncatalogued"
   :level "warn"
   :title "wiki pages the index does not describe"
   :hint  "assert :node/category and :node/summary for the page in the ingest's graph transaction (index.md is generated from them)"
   :items (->> (d/q '[:find ?r ?category ?summary
                      :where
                      [?p :node/ns "wiki"]
                      [?p :node/exists true]
                      [?p :node/ref ?r]
                      [(get-else $ ?p :node/category "") ?category]
                      [(get-else $ ?p :node/summary "") ?summary]]
                    db)
               (filter (fn [[_ category summary]] (or (= "" category) (= "" summary))))
               sort
               (mapv (fn [[r category summary]]
                       {:ref r :detail (str/join ", " (remove nil? [(when (= "" category) "no category")
                                                                     (when (= "" summary) "no summary")]))})))})

;; ------------------------------------------------------- the frame harness's workers
;;
;; The workers of the frame harness (ticket:2e328aca; spec 8.1, refined by the phases,
;; facts#afebb807) are cleanup stereotypes, and what they find is a health check: a
;; pruner's candidates (`worlds-to-retire`) and a consistency checker's flags
;; (`failing-validators`). Each check is a Datalog query, held as data here so that a
;; frame — a validator, a world's graph_query — can run the same one (facts#d7502551);
;; the check only orders and words its rows. Ages are measured against the graph's
;; newest transaction date, not the clock, so a check stays a function of the db.

(defn- civil->days
  "A date \"YYYY-MM-DD\" -> days since 1970-01-01 (proleptic Gregorian; H. Hinnant's
  days_from_civil), or nil where it is not one."
  [s]
  (let [s (str s)]
    (when (and (>= (count s) 10) (= \- (nth s 4)) (= \- (nth s 7)))
      (let [y (parse-long (subs s 0 4)) m (parse-long (subs s 5 7)) d (parse-long (subs s 8 10))]
        (when (and y m d)
          (let [y   (if (<= m 2) (dec y) y)
                era (quot (if (>= y 0) y (- y 399)) 400)
                yoe (- y (* era 400))
                doy (+ (quot (+ (* 153 (+ m (if (> m 2) -3 9))) 2) 5) (dec d))
                doe (+ (* yoe 365) (quot yoe 4) (- (quot yoe 100)) doy)]
            (+ (* era 146097) doe -719468)))))))

(defn- days->civil
  "Days since 1970-01-01 -> \"YYYY-MM-DD\" (H. Hinnant's civil_from_days)."
  [z]
  (let [z   (+ z 719468)
        era (quot (if (>= z 0) z (- z 146096)) 146097)
        doe (- z (* era 146097))
        yoe (quot (- doe (quot doe 1460) (- (quot doe 36524)) (quot doe 146096)) 365)
        doy (- doe (- (+ (* 365 yoe) (quot yoe 4)) (quot yoe 100)))
        mp  (quot (+ (* 5 doy) 2) 153)
        d   (inc (- doy (quot (+ (* 153 mp) 2) 5)))
        m   (if (< mp 10) (+ mp 3) (- mp 9))
        y   (+ yoe (* era 400) (if (<= m 2) 1 0))
        pad (fn [n w] (let [s (str n)] (str (apply str (repeat (- w (count s)) "0")) s)))]
    (str (pad y 4) "-" (pad m 2) "-" (pad d 2))))

(defn days-before
  "The date `n` days before `date` (\"YYYY-MM-DD\"), or nil where it is not a date."
  [date n]
  (some-> (civil->days date) (- n) days->civil))

(defn newest-date
  "The graph's newest transaction date (:tx/date), its \"now\" for the checks; nil when
  no transaction has one."
  [db]
  (let [ds (d/q '[:find [?d ...] :where [_ :tx/date ?d]] db)]
    (when (seq ds) (last (sort (map str ds))))))

(def retire-days
  "How old a task's unchosen worlds are, in days, before they are worlds to retire."
  30)

(def retirable-query
  "The unchosen worlds of a settled task whose task was first written before ?cutoff (a
  date): a task is settled once one of its worlds is chosen or applied; a world neither
  chosen nor applied nor retired already is one to retire. -> rows [?w ?t ?d], ?d a
  date the task's text was written on (a task written more than once has a row each)."
  '[:find ?w ?t ?d
    :in $ ?cutoff
    :where
    [?w :frame/kind "instance"]
    [?w :frame/task ?t]
    (or-join [?t]
             (and [?c :frame/task ?t] [?c :frame/verdict "chosen"])
             (and [?c :frame/task ?t] [?c :frame/applied _]))
    (not [?w :frame/verdict "chosen"])
    (not [?w :frame/applied _])
    (not [?w :frame/retired true])
    [?t :task/text _ ?tx]
    [?tx :tx/date ?d]
    [(compare ?d ?cutoff) ?order]
    [(neg? ?order)]])

(defn retirable
  "The worlds to retire whose task was written before `cutoff` (\"YYYY-MM-DD\"), by
  `retirable-query` -> [{:world :task :date}], the task's first date, oldest first."
  [db cutoff]
  (->> (d/q retirable-query db cutoff)
       (reduce (fn [m [w t dt]]
                 (update m w (fn [o] (if (or (nil? o) (neg? (compare (str dt) (:date o)))) {:world w :task t :date (str dt)} o))))
               {})
       vals
       (map (fn [{:keys [world task] :as r}]
              (assoc r :world (:node/ref (d/entity db world)) :task (:node/ref (d/entity db task)))))
       (sort-by (juxt :date :world))
       vec))

(defn worlds-to-retire
  "The pruner's candidates: the unchosen worlds of settled tasks, `retire-days` older
  than the graph's newest transaction."
  [db]
  {:id    "worlds-to-retire"
   :level "warn"
   :title (str "worlds to retire: the unchosen worlds of a judged or applied task, its task " retire-days "+ days old")
   :hint  "the cleanup stereotype cleanup-retire: bin/wiki frame retire --stage, then stage commit (a retirement is a fact, :frame/retired; nothing is deleted)"
   :items (let [now (newest-date db)]
            (if-let [cutoff (some-> now (days-before retire-days))]
              (mapv (fn [{:keys [world task date]}]
                      {:ref world :detail (str "of " task " (" date "), not chosen; the graph's newest transaction is of " now)})
                    (retirable db cutoff))
              []))})

(def failing-k "A validator violated in this many of a stereotype's last `failing-m` worlds is flagged." 3)
(def failing-m "How many of a stereotype's latest worlds judged by a validator are read." 5)

(def validation-results-query
  "Every recorded validation of a world's frame or one of its slots (:validation/*), with
  the stereotype the world instantiates and when the world was filed: the date and the
  transaction of its :frame/task. -> rows [?st ?v ?w ?outcome ?d ?tx]."
  '[:find ?st ?v ?w ?outcome ?d ?tx
    :where
    [?x :validation/validator ?v]
    [?x :validation/outcome ?outcome]
    [?x :validation/of ?of]
    (or-join [?of ?w]
             (and [?of :frame/kind "instance"] [(identity ?of) ?w])
             (and [?of :slot/of ?w] [?w :frame/kind "instance"]))
    [?w :frame/prototype ?st]
    [?w :frame/task _ ?tx]
    [(get-else $ ?tx :tx/date "") ?d]])

(defn failing
  "The validators that keep failing: for each stereotype and validator, the last `m`
  worlds of the stereotype with a result of it (latest by the date and transaction of
  the world's :frame/task), and those where it was violated, when they are `k` or more
  -> [{:stereotype :validator :worlds [violated refs, latest first] :of n}]."
  ([db] (failing db {}))
  ([db {:keys [k m] :or {k failing-k m failing-m}}]
   (let [ref  #(:node/ref (d/entity db %))
         rows (d/q validation-results-query db)]
     (->> rows
          (reduce (fn [acc [st v w outcome dt tx]]
                    (update-in acc [[st v] w]
                               (fn [o] {:key [(str dt) tx (ref w)]
                                        :violated? (or (:violated? o) (= "violated" outcome))})))
                  {})
          (keep (fn [[[st v] by-world]]
                  (let [last-m (take m (sort-by (comp :key val) #(compare %2 %1) by-world))
                        bad    (filter (comp :violated? val) last-m)]
                    (when (>= (count bad) k)
                      {:stereotype (ref st) :validator (ref v) :of (count last-m)
                       :worlds (mapv (comp ref key) bad)}))))
          (sort-by (juxt :stereotype :validator))
          vec))))

(defn failing-validators
  "The consistency checker's flags: a stereotype whose worlds keep failing a validator."
  [db]
  {:id    "failing-validators"
   :level "warn"
   :title (str "stereotypes whose worlds keep failing a validator (" failing-k " of the last " failing-m ")")
   :hint  "the cleanup stereotype cleanup-validators: a review item (kind stereotype) per stereotype, citing the worlds; the stereotype is changed only by a promotion the operator accepts"
   :items (mapv (fn [{:keys [stereotype validator worlds of]}]
                  {:ref stereotype
                   :detail (str validator " violated in " (count worlds) " of its last " of " worlds: "
                                (str/join ", " worlds))})
                (failing db))})

(def all
  [untyped uncatalogued stale hierarchy-cycles type-cycles undeclared-types uncited-facts duplicate-org-ids untyped-notes
   category-mismatch minted works-without-author people-without-dates uningested-raw
   stale-embeddings stale-summaries worlds-to-retire failing-validators])

(def ^:private level-rank {"error" 0 "warn" 1 "info" 2})

(defn run
  "Every check (or just the ids in :only), errors first."
  ([db] (run db nil))
  ([db {:keys [only]}]
   (let [only (when (seq only) (set only))]
     (->> all
          (map #(% db))
          (filter #(or (nil? only) (only (:id %))))
          (sort-by (comp level-rank :level))
          vec))))
