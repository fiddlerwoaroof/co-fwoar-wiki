(ns wiki.graph.core
  "The graph store: building the datascript db from the wiki's JSON transactions,
  validating the LLM layer, and running / shaping Datalog queries.

  Portable (.cljc) and pure: everything here takes and returns Clojure data. The
  JS edges (JSON parsing, the browser globals, the node CLI) live in
  wiki.graph.interop / api / cli.

  The on-disk formats are JSON and keep the spelling they always had — attributes
  are strings like \":node/ref\", a lookup ref is [\":node/ref\", \"some-page\"].
  They are converted to keywords at this boundary (`vocabulary`, `tx->edn`), so the
  db holds ordinary keyword attributes and queries are ordinary Datalog: no
  rewriting of the query text is needed (the old JS implementation stored string
  attributes and had to). See the [[graph-store]] wiki page."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.graph :as mg]
            [co.fwoar.moldable.db :as d]
            [wiki.graph.health :as health]))

;; ------------------------------------------- the framework's half, by its names
;;
;; Reading, running and shaping queries, and the type lattice, are the moldable
;; UI framework's (co.fwoar.moldable.graph); they are named here too, so the
;; store's callers ask one namespace. (*granted* is not: a `binding` needs the
;; var itself — co.fwoar.moldable.graph/*granted*.)

(def kw mg/kw)
(def query-fns mg/query-fns)
(def query-aggregates mg/query-aggregates)
(def type-lattice mg/type-lattice)
(def supertypes mg/supertypes)
(def types-of mg/types-of)
(def extra-types mg/extra-types)
(def ref-attrs mg/ref-attrs)
(def read-query mg/read-query)
(def normalize-input mg/normalize-input)
(def bind-inputs mg/bind-inputs)
(def run-query mg/run-query)
(def clauses mg/clauses)
(def entity-vars mg/entity-vars)
(def find-columns mg/find-columns)
(def compare-values mg/compare-values)
(def compare-rows mg/compare-rows)
(def print-form mg/print-form)
(def to-rows mg/to-rows)
(def resolve-maybe mg/resolve-maybe)
(def node? mg/node?)
(def execute mg/execute)
(def query-inputs mg/query-inputs)

;; ---------------------------------------------------------------- JSON -> EDN

;; ------------------------------------------------------------- building the db

(def tx->edn mg/tx->edn)

(defn renames
  "graph/schema.json -> {old new}, both spelled as the file spells them (\":ns/name\"): an
  attribute renamed says what it was called in :graph/was, a list, and a file of the LLM
  layer written before that still says the old name, which means the new one. (A name the
  schema still has is not a rename.)"
  [schema]
  (into {} (for [[a spec] schema
                 :when (map? spec)
                 old (get spec ":graph/was")
                 :when (not (contains? schema old))]
             [old a])))

(defn vocabulary
  "graph/schema.json -> co.fwoar.moldable.graph/vocabulary's, and :renamed, its `renames`."
  [schema]
  (assoc (mg/vocabulary schema) :renamed (renames schema)))

(defn renamed
  "A transaction as a file has it (JSON-shaped), with every attribute that was renamed
  under its present name: as a key, in a datom, in a lookup ref."
  [{:keys [renamed]} tx-json]
  (if (empty? renamed)
    tx-json
    (let [nm     (fn [a] (get renamed a a))
          lookup (fn [v] (if (and (vector? v) (= 2 (count v)) (string? (first v))) [(nm (first v)) (second v)] v))
          value  (fn [v] (cond (and (vector? v) (= 2 (count v)) (string? (first v)) (contains? renamed (first v))) (lookup v)
                               (sequential? v) (mapv lookup v)
                               :else v))]
      (mapv (fn [item]
              (cond
                (map? item)    (into (empty item) (map (fn [[k v]] [(nm k) (value v)])) item)
                (vector? item) (let [[op e a & more] item]
                                 (into [op (lookup e) (nm a)] (map value) more))
                :else          item))
            tx-json))))

(defn- record-prefix
  "The `kind` of a ref written `kind:…` — lower-case letters, digits and hyphens
  before the colon, as `frame:` and `task:` are — or nil."
  [ref]
  (when-let [i (str/index-of ref ":")]
    (let [p (subs ref 0 i)]
      (when (and (pos? i) (every? #(or (<= (int \a) (int %) (int \z)) (<= (int \0) (int %) (int \9)) (= % \-)) p))
        p))))

(defn ns-of-ref
  "Namespace name of a ref, from namespaces.json (a list of {\"name\" \"prefix\" ...}).
  A ref `kind:…` of no namespace there is a record of that kind (a frame, a task),
  in a namespace named for it — never a wiki page, which is a bare name."
  [ref namespaces]
  (if (str/starts-with? ref "facts#")
    "fact"
    (or (some (fn [n]
                (let [p (get n "prefix")]
                  (when (and (seq p) (str/starts-with? ref p))
                    (get n "name"))))
              namespaces)
        (record-prefix ref)
        "wiki")))

;; ----------------------------------------------------------------------- types
;;
;; The kinds of thing the graph knows are themselves in the graph: a type is an
;; entity (:type/name, its supertypes in :type/isa, a doc, and for a *computed*
;; type a query, :type/when, that finds its members), asserted by the pipeline
;; from graph/types.json. From them and each node's own :entity/type the
;; snapshot derives :entity/isa — every type a node has, supertypes included — so
;; a query asks for a kind of thing with one clause, [?p :entity/isa "agent"].
;;
;; In memory the lattice is a Clojure hierarchy (make-hierarchy / derive), which
;; is what `isa?`, `ancestors` and multimethods dispatch on; wiki.ui matches a
;; presentation's type against a translator's or a view's with it.

(defn- record-kind
  "The kind of a record that names no file (a frame, its slot, a task: :node/exists
  false): the one declared type its own attributes are of — a record's namespace is
  its type — or nil. A slot `frame:<frame>/<name>` is in its frame's namespace, and
  is a slot, not a frame."
  [db eid e]
  (when (false? (:node/exists e))
    (let [kinds (distinct (keep (fn [[a]] (when (keyword? a)
                                            ;; (every node's own attributes are no record's kind)
                                            (when-not (#{"node" "entity"} (namespace a)) (namespace a))))
                                (d/q '[:find ?a :in $ ?e :where [?e ?a]] db eid)))
          declared (set (map first (d/q '[:find ?n :in $ [?n ...] :where [?t :type/name ?n]] db (vec kinds))))
          own (filter declared kinds)]
      (when (= 1 (count own)) (first own)))))

(defn stereotype-types
  "The frame harness's stereotypes as presentation types (the operator's decision: a
  prototype is a refinement of the presentation types): each is a type named by its
  ref, under its prototype's — `frame:ingest-summa` isa `frame:ingest-document` isa
  `frame:ingest-source` isa `frame` — and a world's frame is of its stereotype's
  type (`primary-type`). -> [{:name :isa :doc}]."
  [db]
  (let [stereotypes (d/q '[:find ?r ?t :where [?f :frame/kind "stereotype"] [?f :node/ref ?r]
                                               [(get-else $ ?f :frame/title "") ?t]] db)
        protos (into {} (d/q '[:find ?r ?pr :where [?f :frame/kind "stereotype"] [?f :node/ref ?r]
                                                  [?f :frame/prototype ?p] [?p :node/ref ?pr]] db))]
    (for [[ref title] (sort stereotypes)]
      {:name ref :isa [(get protos ref "frame")]
       :doc (when (seq title) (str "A frame of the stereotype " ref ": " title "."))})))

(defn primary-type
  "The one type a node is given: its :entity/type where the LLM layer gives one,
  else `page` for an untyped wiki page, else its namespace (source, raw, wp,
  fact, ann, …), else `entity`. A month's page of the log (`log:2026-12`, a node once
  something links to it) has the log's namespace, as an entry has
  (`log:2026-12#<its heading's id>`), and is no entry: it is one of the wiki's own
  pages, `special`, as `log` is (ticket:15d549be)."
  [db eid]
  ;; (`eid` may be the entity itself, where the caller has it: mg/entity)
  (let [e   (mg/entity db eid)
        eid (:db/id e)]
    (or (:entity/type e)
        (when (= "wiki" (:node/ns e)) "page")
        (when (and (= "log" (:node/ns e)) (not (str/includes? (str (:node/ref e)) "#"))) "special")
        ;; a world's frame: of its stereotype's type (stereotype-types). The stereotype is
        ;; asked for as an entity, not walked to: a drawing made from its data (co.fwoar.moldable.cut)
        ;; holds only what was asked for itself
        (when (= "instance" (:frame/kind e))
          (some->> e :frame/prototype :db/id (d/entity db) :node/ref))
        (record-kind db eid e)
        (:node/ns e)
        "entity")))

(defn- store-opts
  "How the wiki's layers are the framework's: the LLM layer is the authored one
  (it may assert neither what the pipeline extracts nor what is derived), a ref
  with no page is minted as a node that does not exist, and messages name the
  wiki's files."
  [namespaces]
  {:source    "llm"
   :protected #{"pipeline" "derived"}
   :names     {:schema "graph/schema.json" :types "graph/types.json" :layer "the LLM layer"}
   :mint      (fn [ref] {:node/ref ref :node/ns (ns-of-ref ref namespaces) :node/exists false})})

(defn prepare-llm-tx
  "Validate one LLM transaction against the vocabulary and the current db
  (co.fwoar.moldable.graph/prepare-tx, as the wiki's LLM layer)."
  [db vocab namespaces tx-json file committed]
  (mg/prepare-tx db vocab (store-opts namespaces) (renamed vocab tx-json) file committed))

(declare derive!)

(defn holdable
  "The pipeline's transactions (JSON-shaped) with what no store could hold of an attribute
  `vocab` does not declare left out: a value that is a collection (the moldable library's
  meta transaction writes its own attributes, a list of lookup refs among them, whatever
  graph/schema.json says). Undeclared, an attribute holds one plain value; a collection
  would be kept as a literal, which Datahike can neither find again nor retract, so that a
  schema that later declares the attribute could not be migrated to. Every way the graph is
  built from the pipeline reads them through this: the fold (`build-db`) and a store's
  difference (wiki.graph.layer/wanted)."
  [vocab txs]
  (let [ds    (:ds vocab)
        fits? (fn [[k v]] (not (and (coll? v) (string? k) (not= ":db/id" k) (not (contains? ds (kw k))))))]
    (mapv (fn [tx]
            (mapv (fn [m] (if (and (map? m) (not-every? fits? m)) (into (array-map) (filter fits?) m) m))
                  tx))
          txs)))

(defn build-db
  "Apply the schema, the pipeline transactions, then the LLM files in order, and
  last derive what follows from them (each node's types, and the health checks'
  findings): the framework's store (the steps of co.fwoar.moldable.graph/build-db) with
  the wiki's layers. All inputs are
  JSON-shaped data: `schema` is graph/schema.json, `namespaces` is
  namespaces.json, `pipeline` is graph/transactions.json, and `llm-files` is a seq
  of {:file \"graph/llm/NNNN-x.json\" :data tx-json :committed iso-string}.
  -> {:db, :warnings [strings], :llm-report [{:file :datoms :minted}]}."
  [{:keys [schema namespaces pipeline llm-files]}]
  (let [vocab   (vocabulary schema)
        opts    (store-opts namespaces)
        conn    (d/create-conn (:ds vocab))
        _       (mg/load-base! conn vocab {:schema schema :base (holdable vocab pipeline)})
        applied (mapv #(mg/apply-tx! conn vocab opts (update % :data (fn [data] (cond->> data (sequential? data) (renamed vocab)))))
                      llm-files)
        derived (derive! conn vocab namespaces)]
    {:db         @conn
     :warnings   (into (vec (mapcat :warnings applied)) derived)
     :llm-report (vec (keep :report applied))}))

;; The steps `build-db` is made of, for a store that lasts (wiki.graph.ledger).

(def load-base! mg/load-base!)

(defn apply-llm!
  "Apply one LLM file, {:file :data :committed} (co.fwoar.moldable.graph/apply-tx!)."
  [conn vocab namespaces entry]
  (mg/apply-tx! conn vocab (store-opts namespaces)
                (update entry :data #(cond->> % (sequential? %) (renamed vocab)))))

(defn derive!
  "What follows from the two layers: what the framework derives — the vocabulary's own
  objects named, every object's types (co.fwoar.moldable.graph/derive!) — then the
  health checks and what they find, read from the graph as it then stands
  (wiki.graph.health), and the types again where that wrote anything, for the checks
  and findings are objects too. -> [warnings]."
  [conn vocab namespaces]
  (let [opts     (store-opts namespaces)
        warnings (mg/derive! conn vocab opts)]
    (when (health/derive! conn vocab)
      (mg/derive! conn vocab opts))
    warnings))

(defn derived-types
  "For every node, :entity/isa (co.fwoar.moldable.graph/derived-types)."
  [db]
  (mg/derived-types db "graph/types.json"))

(defn stats
  "Headline counts recorded in graph/db.json and shown by the viewer."
  [db]
  (let [n (fn [q] (or (d/q q db) 0))]
    {:datoms      (count (d/datoms db :eavt))
     :nodes       (n '[:find (count ?e) . :where [?e :node/ref]])
     :wiki-pages  (n '[:find (count ?e) . :where
                       [?e :node/ns "wiki"] [?e :node/exists true]])
     :typed-pages (n '[:find (count ?e) . :where
                       [?e :node/ns "wiki"] [?e :node/exists true] [?e :entity/type]])}))

;; ------------------------------------------------- the wiki's objects, described

(defn- non-blank [s]
  (when (and (some? s) (not= s "")) s))

(defn describe
  "Display info for an entity id: {:eid :ref :title :ns :exists} (a node, a log
  entry, a transaction, a type or an attribute). The title is what the entity
  is called wherever it is drawn — a table's cell, a graph's node: a node's
  title, a log entry's date and title, a transaction's label, a type's name, an
  attribute's ident; failing all, its ref or its id."
  [db eid]
  (let [e     (d/entity db eid)
        ref   (:node/ref e)
        title (when ref (non-blank (:node/title e)))
        ns    (when title (non-blank (:node/ns e)))
        ;; a node with a title and a namespace — a page, nearly always — is
        ;; described by those alone; anything else by all that may name it
        p (when-not ns
            (d/pull db [:node/ref :node/title :node/ns :node/exists
                        :log/title :log/date :tx/label :tx/source
                        :type/name :attr/ident
                        :moldable/ident :moldable/kind :moldable/name :moldable/title]
                    eid))]
    (cond
      ns {:eid eid :ref ref :title title :ns ns :exists (not (false? (:node/exists e)))}
      (not p) {:eid eid}
      :else
      {:eid    eid
       :ref    (:node/ref p)
       :title  (or (non-blank (:node/title p))
                   (when (non-blank (:log/title p))
                     (str (:log/date p) " " (:log/title p)))
                   (when (or (non-blank (:tx/label p)) (non-blank (:tx/source p)))
                     (str "tx: " (or (non-blank (:tx/source p)) "llm")
                          (when (non-blank (:tx/label p)) (str " · " (:tx/label p)))))
                   ;; the graph's own vocabulary: a type by its name, an attribute by its ident
                   (non-blank (:type/name p))
                   (some-> (:attr/ident p) str non-blank)
                   ;; a part of the moldable UI: its title, else its name
                   (non-blank (:moldable/title p))
                   (non-blank (:moldable/name p))
                   (non-blank (:node/ref p))
                   (str "#" eid))
       :ns     (or (non-blank (:node/ns p))
                   (cond (non-blank (:log/title p)) "log"
                         (or (non-blank (:tx/label p)) (non-blank (:tx/source p))) "tx"
                         (non-blank (:type/name p)) "type"
                         (some? (:attr/ident p))    "attr"
                         (some? (:moldable/ident p)) (:moldable/kind p)))
       :exists (not (false? (:node/exists p)))})))

(defn eid-of
  "Entity id of a ref, or nil."
  [db ref]
  (d/entid db [:node/ref ref]))

(defn relations
  "Relations of one node over every ref attribute, both directions — for the
  per-page panel. -> {:eid, :rels [{:attr :dir \"out\"|\"in\" :eid}]}."
  ([db ref] (relations db ref nil))
  ([db ref {:keys [skip]}]
   ;; read from the indexes, attribute by attribute: a query's pattern with the
   ;; attribute a variable ([?v ?a ?e]) is matched against every datom in the graph
   (let [attrs (sort (remove (set skip) (ref-attrs db)))
         eid   (eid-of db ref)]
     (if (nil? eid)
       {:eid nil :rels []}
       {:eid  eid
        :rels (into
               (vec (for [a attrs dt (d/datoms db :eavt eid a)] {:attr a :dir "out" :eid (:v dt)}))
               (for [a attrs dt (d/datoms db :avet a eid)] {:attr a :dir "in" :eid (:e dt)}))}))))

(defn llm-facts
  "Each ref's current LLM-layer facts, {ref {attr [value | ref]}} — the \"what the
  graph already says\" context handed to a model before asking for changes."
  [db {:keys [layer refs]} node-refs]
  (let [attrs (vec (for [[a l] layer :when (= "llm" l)] a))]
    (into {}
          (for [r node-refs
                :let [e (eid-of db r)]
                :when e]
            [r (reduce (fn [m [a v]]
                         (update m a (fnil conj [])
                                 (if (contains? refs a) (:ref (describe db v)) v)))
                       {}
                       (d/q '[:find ?a ?v :in $ ?e [?a ...] :where [?e ?a ?v]]
                            db e attrs))]))))

(defn neighbors
  "Wiki pages adjacent to the seeds (best seed first), scored by the sum over seeds
  of 1/(seed rank + 1) × edge weight — typed LLM relations 1.0 (either direction),
  wiki links 0.4 — seeds excluded. The graph ranking that wiki.ask's retrieval fuses
  with BM25 + embeddings. -> [[ref score] ...], best first."
  [db {:keys [layer refs]} seeds]
  (let [weights (conj (vec (for [[a l] layer
                                 :when (and (= "llm" l) (contains? refs a))]
                             [a 1.0]))
                      [:node/links-to 0.4])
        seed?   (set seeds)
        scores  (reduce
                 (fn [score [rank seed]]
                   (if-let [e (eid-of db seed)]
                     (reduce
                      (fn [score [attr w]]
                        (reduce
                         (fn [score r]
                           (if (seed? r)
                             score
                             (update score r (fnil + 0) (* (/ 1.0 (inc rank)) w))))
                         score
                         (d/q '[:find [?r ...] :in $ ?e ?a
                                :where
                                (or [?e ?a ?x] [?x ?a ?e])
                                [?x :node/ns "wiki"]
                                [?x :node/exists true]
                                [?x :node/ref ?r]]
                              db e attr)))
                      score
                      weights)
                     score))
                 {}
                 (map-indexed vector seeds))]
    (vec (sort-by (fn [[r s]] [(- s) r]) scores))))

;; --------------------------------------------------------------------- presets

(def presets
  "Example queries offered by the viewer's /graph explorer and the CLI (--preset)."
  [{:name "Typed relations (LLM layer)"
    :q "[:find ?a ?rel ?b
 :where
 [?a ?rel ?b]
 [(contains? #{:work/author :rel/about :rel/broader :rel/part-of
               :rel/influenced-by :rel/responds-to :rel/critiques
               :rel/defends :rel/opposes :rel/member-of :rel/student-of} ?rel)]
 [?b :node/ref _]]"}
   {:name "People with life dates"
    :q "[:find ?p ?born ?died
 :where
 [?p :entity/type \"person\"]
 [(get-else $ ?p :person/born \"?\") ?born]
 [(get-else $ ?p :person/died \"?\") ?died]]"}
   {:name "Works, authors & years"
    :q "[:find ?w ?a ?year
 :where
 [?w :work/author ?a]
 [(get-else $ ?w :work/year \"?\") ?year]]"}
   {:name "Concept hierarchy (broader)"
    :q "[:find ?narrow ?broad
 :where [?narrow :rel/broader ?broad]]"}
   {:name "Entity types — counts"
    :q "[:find ?type (count ?e)
 :where [?e :entity/type ?type]]"}
   {:name "Most-linked wiki pages"
    :q "[:find ?p (count ?src)
 :where
 [?src :node/links-to ?p]
 [?p :node/ns \"wiki\"]]"}
   {:name "Wanted pages (dangling links)"
    :q "[:find ?m (count ?src)
 :where
 [?m :node/exists false]
 [?src :node/links-to ?m]]"}
   {:name "Wiki link graph"
    :q "[:find ?a ?b
 :where
 [?a :node/links-to ?b]
 [?a :node/ns \"wiki\"]
 [?b :node/ns \"wiki\"]]"}
   {:name "Most-cited sources"
    :q "[:find ?s (count ?p)
 :where
 [?p :node/cites ?s]
 [?s :node/ns ?ns]
 [(not= ?ns \"wiki\")]]"}
   {:name "Pages with no LLM facts yet"
    :q "[:find [?r ...]
 :where
 [?p :node/ns \"wiki\"]
 [?p :node/exists true]
 (not [?p :entity/type _])
 [?p :node/ref ?r]]"}
   {:name "Annotated pages"
    :q "[:find ?page (count ?a)
 :where [?a :ann/on ?page]]"}
   {:name "Ingest log, newest first"
    :q "[:find ?seq ?date ?title
 :where
 [?l :log/op \"ingest\"]
 [?l :log/seq ?seq]
 [?l :log/date ?date]
 [?l :log/title ?title]]"}
   {:name "Recently modified pages"
    :q "[:find ?modified ?p
 :where
 [?p :node/modified ?modified]
 [?p :node/ns \"wiki\"]]"}
   {:name "Two-hop: who cites what cites X"
    :q "[:find ?a ?b
 :in $ ?target
 :where
 [?t :node/ref ?target]
 [?b :node/links-to ?t]
 [?a :node/links-to ?b]]"
    :inputs ["michael-hanby"]}
   {:name "Timeline: people"
    :view "timeline"
    :q "[:find ?p ?born ?died
 :where
 [?p :entity/type \"person\"]
 [?p :person/born ?born]
 [(get-else $ ?p :person/died 2026) ?died]]"}
   {:name "Timeline: works by year"
    :view "timeline"
    :q "[:find ?w ?year
 :where [?w :work/year ?year]]"}
   {:name "Tree: concept hierarchy"
    :view "tree"
    :q "[:find ?narrow ?broad
 :where [?narrow :rel/broader ?broad]]"}
   {:name "Tree: part-whole"
    :view "tree"
    :q "[:find ?part ?whole
 :where [?part :rel/part-of ?whole]]"}
   {:name "Annotations as arguments"
    :view "graph"
    :q "[:find ?note ?rel ?page
 :where
 [?note :ann/kind \"annotation\"]
 [?note ?rel ?page]
 [(contains? #{:rel/critiques :rel/responds-to :rel/about} ?rel)]]"}
   {:name "Stale: pages edited since their facts"
    :q "[:find ?p ?modified (max ?written)
 :where
 [?p :node/ns \"wiki\"]
 [?p :node/modified-at ?modified]
 (or-join [?p ?tx] [?tx :tx/basis ?p] (and [?p ?a _ ?tx] [?tx :tx/source \"llm\"]))
 [?tx :tx/committed ?written]]"}
   {:name "Provenance: datoms per transaction"
    :q "[:find ?tx ?src ?label (count ?e)
 :where
 [?e _ _ ?tx]
 [?tx :tx/source ?src]
 [?tx :tx/label ?label]]"}])

;; ----------------------------------------------------------------- the host
;;
;; The wiki's graph is what the moldable UIs are drawn over: an object is a node
;; (an entity with a :node/ref), found by its ref and described as above.

(mg/adapt! {:ident        :node/ref
            :entid        (fn [db ref] (d/entid db [:node/ref ref]))
            :object?      (fn [db eid] (some? (first (d/datoms db :eavt eid :node/ref))))
            :describe     describe
            :primary-type primary-type
            :object-types stereotype-types})
