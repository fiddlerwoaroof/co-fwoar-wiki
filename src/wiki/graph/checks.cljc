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
            [co.fwoar.moldable.db :as d]))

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
   :items (->> (d/q '[:find ?r (count ?src)
                      :where
                      [?m :node/exists false ?tx]
                      [?tx :tx/source "llm"]
                      [?m :node/ref ?r]
                      [?src _ ?m]
                      ;; a finding about it (wiki.graph.health) is not a reference to it
                      (not [?src :finding/of _])]
                    db)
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
  the graph keeps it honest instead of overwriting it)."
  {"Concepts" #{"concept" "doctrine" "topic" "school" "period" "event"}
   ;; a tool that is not the wiki's own (an app, a library) is an entity
   "Entities" #{"person" "institution" "place" "work" "text-collection" "school"
                "event" "topic" "tool"}
   "Sources"  #{"source-page" "work" "text-collection"}
   "Meta"     #{"tool" "topic"}})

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

(def all
  [untyped uncatalogued stale hierarchy-cycles type-cycles undeclared-types uncited-facts duplicate-org-ids untyped-notes
   category-mismatch minted works-without-author people-without-dates uningested-raw
   stale-embeddings stale-summaries])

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
