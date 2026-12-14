(ns wiki.graph.migrate
  "A change to graph/schema.json in a store that lasts: a migration, transacted over the data
  the store holds, that leaves it as a store made from nothing under the new schema would be
  (wiki page graph-store, \"Schema changes\").

  **What the store is at.** The migration's transaction records the schema it brought the
  store to (:tx/schema, a hash of the file as read); one whose schema is that already is left
  alone, so the migration is asked for before every step a store takes along the history
  (wiki.graph.ledger, wiki.graph.layer) and costs nothing when there is none.

  **What it changes**, by the difference between the schema the store holds and the file:

  - an attribute new: the store is told of it. What the store held of it before it was
    declared (one plain value: wiki.graph.core/holdable) is retracted first where the new
    schema makes it a reference or unique, and the next difference of the files writes it
    again as the schema says (wiki.graph.layer); what the graph/llm files said of it,
    dropped then, is applied again by wiki.graph.ledger/migrate!.
  - an attribute gone: what the store holds of it is retracted, as a store made under the new
    schema would never have had it.
  - an attribute renamed (it says what it was called, :graph/was): what the store holds under
    the old name is moved to the new; a file of the LLM layer that says the old name means
    the new one (wiki.graph.core/renamed), so a store made again from the history agrees.
  - one value now where there were many: refused while the store holds any of it, and the
    store is made again from the history. Which value was said last cannot be told from the
    store (a value said again keeps the transaction that first said it), and a list a file
    gave is, under one value, the list itself. So too where a rename brings a second value
    to an entity's one.
  - unique now, or unique another way: the values are written again (an engine indexes a
    unique attribute's values as they are written); two entities with one value are refused.
  - another type (a reference, a value): refused while the store holds any of it — what was
    one cannot be read as the other — and the store is to be made again from the history.
  - :graph/values: what the store holds of an attribute that is no longer one of them is said
    (a warning), not changed: it is a fact some file states, to be corrected there.

  The attributes as entities (:attr/*, one per attribute) follow the file by the same
  difference: what load-base! would assert for them, against what the store holds — each
  attribute's facts as sets, since one may hold several values (:attr/values, so a change
  of :graph/values is a change to the attribute's entity).

  One transaction, under which the engine's schema becomes the new one
  (co.fwoar.moldable.db.schema): what the new schema cannot hold retracted, what is moved
  written, the attributes' entities, and the schema recorded. It is written whole or not at
  all, so a migration that fails is asked for again. Then what is derived (types, health
  checks) follows, as after any change."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.db.schema :as schema]
            [wiki.graph.core :as g]
            [wiki.graph.types :as types])
  (:import (java.security MessageDigest)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn schema-hash
  "The hash a migration records of graph/schema.json as read: of its content, its keys in
  order, so that the same schema written another way is the same."
  [schema-json]
  (let [canon (fn canon [x] (cond (map? x) (into (sorted-map) (update-vals x canon))
                                  (sequential? x) (mapv canon x)
                                  :else x))
        bytes (.getBytes (pr-str (canon schema-json)) "UTF-8")]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest (MessageDigest/getInstance "SHA-256") bytes)))))

(defn at
  "The hash of the schema the store was last migrated to, or nil (a store made at once, or
  never migrated)."
  [db]
  (some->> (d/q '[:find ?t ?h :where [?t :tx/schema ?h]] db) (sort-by first) last second))

;; -------------------------------------------------------------- the attributes' entities

(defn- attr-keys [ds] (set (for [a (keys ds) :when (= "attr" (namespace a))] a)))

(defn- facts-of
  "What an entity holds of the attributes `keep?` admits: {attr #{value ...}} — a set,
  since one of them may hold several (:attr/values)."
  [db e keep?]
  (reduce (fn [m {:keys [a v]}] (if (keep? a) (update m a (fnil conj #{}) v) m))
          {} (d/datoms db :eavt e)))

(defn- move-keys [ds] (set (for [a (keys ds) :when (= "move" (namespace a))] a)))

(defn- moves-in
  "The moves' entities a db holds (one per move an attribute's :graph/moves declares):
  {[attribute from to] [e facts]}, the facts those `keep?` admits."
  [db keep?]
  (if-not (contains? (:schema db) :move/attribute)
    {}
    (into {} (for [[e a from to] (d/q '[:find ?e ?a ?f ?t :where [?e :move/attribute ?a] [?e :move/from ?f] [?e :move/to ?t]] db)]
               [[a from to] [e (facts-of db e keep?)]]))))

(defn- wanted-attrs
  "What load-base! asserts of each attribute under `schema-json`: {ident {attr value}},
  and of each move (:moves: {[attribute from to] {attr value}})."
  [schema-json vocab]
  (let [conn (d/create-conn (:ds vocab))]
    (g/load-base! conn vocab {:schema schema-json :base []})
    (let [db @conn]
      (with-meta
        (into {} (for [[e ident] (d/q '[:find ?e ?i :where [?e :attr/ident ?i]] db)]
                   [ident (facts-of db e (constantly true))]))
        {:moves (update-vals (moves-in db (constantly true)) second)}))))

(defn- moves-difference
  "tx-data taking the store's moves' entities to `want` ({[attribute from to] facts}):
  a move no longer declared retracted whole, one new or changed written as the schema
  says (`ks` the keys compared)."
  [db want ks]
  (let [held (moves-in db ks)
        by-str #(sort-by str %)]
    (vec (concat
          (for [[k [e]] (sort-by (comp str key) held) :when (not (contains? want k))]
            [:db.fn/retractEntity e])
          (for [[k m] (sort-by (comp str key) want)
                :let [[e have] (get held k)]
                a (by-str (into (set (keys have)) (keys m)))
                :let [had (get have a #{}) now (get m a #{})]
                op (concat (for [v (by-str (remove now had))] [:db/retract e a v])
                           (for [v (by-str (remove had now))] [:db/add (or e (str "move " (pr-str k))) a v]))]
            op)))))

(defn- attrs-difference
  "tx-data taking the store's attributes' entities to `want`; the keys compared are the
  :attr/* ones and what load-base! gives each besides (its name, its type)."
  [db want ks]
  (let [held (into {} (for [[e ident] (d/q '[:find ?e ?i :where [?e :attr/ident ?i]] db)]
                        [ident [e (facts-of db e ks)]]))
        by-str #(sort-by str %)]
    (vec (concat
          (for [[ident [e]] (sort-by (comp str key) held) :when (not (contains? want ident))]
            [:db.fn/retractEntity e])
          (for [[ident m] (sort-by (comp str key) want)
                :let [[e have] (get held ident)]
                a (by-str (into (set (keys have)) (keys m)))
                :let [had (get have a #{}) now (get m a #{})]
                op (concat (for [v (by-str (remove now had))] [:db/retract e a v])
                           (for [v (by-str (remove had now))] [:db/add (or e (str "attr " ident)) a v]))]
            op)))))

;; ------------------------------------------------------------------------- the plan

(defn- held-of [db a] (d/datoms db :aevt a))

(defn plan
  "What migrating `db` to `schema-json` does, worked out and not done:
  {:renamed {old new} :added [a] :removed [a] :changed [a] :retract tx-data :assert tx-data
   :schema ds-schema :vocab vocab}. Throws where the data cannot be carried over."
  [db schema-json]
  (let [vocab   (g/vocabulary schema-json)
        now-ds  (:ds vocab)
        old     (:schema db)
        ;; (as g/renames reads the files: the old name gone from the schema; the new one may
        ;; have been there already, added a step before the rename)
        renamed (into {} (for [[o n] (:renamed vocab)
                               :let [o (g/kw o) n (g/kw n)]
                               :when (contains? old o)]
                           [o n]))
        added   (sort (remove (set (vals renamed)) (remove old (keys now-ds))))
        removed (sort (remove renamed (remove now-ds (keys old))))
        changed (set (for [a (keys now-ds) :when (and (contains? old a) (not= (schema/kept (old a)) (schema/kept (now-ds a))))] a))
        rewrite (set (for [a changed :when (not= (:db/unique (old a)) (:db/unique (now-ds a)))] a))
        many?   (fn [spec] (= :db.cardinality/many (:db/cardinality spec)))
        ;; each attribute the store's data is carried to, from what
        targets  (sort (set (concat (vals renamed) changed)))
        check!  (fn [to]
                  (let [now     (now-ds to)
                        sources (cons to (for [[o n] renamed :when (= n to)] o))
                        held    (for [from sources :when (contains? old from), dt (held-of db from)] [from dt])]
                    (doseq [[from datoms] (group-by first held)
                            :when (not= (:db/valueType (old from)) (:db/valueType now))]
                      (fail "graph/schema.json makes " to " " (or (some-> (:db/valueType now) name) "a value")
                            " where the store holds " (count datoms) " of " from " as "
                            (or (some-> (:db/valueType (old from)) name) "values")
                            ": the store cannot carry it over; make it again from the history"))
                    (doseq [[from datoms] (group-by first held)
                            :when (and (many? (old from)) (not (many? now)))]
                      (fail "graph/schema.json makes " to " hold one value where the store holds " (count datoms)
                            " of " from " as many: what a file said as a list is one value of the list's own"
                            " under one, and which was said last cannot be told from the store; make it again from the history"))
                    (let [pairs (set (for [[_ {:keys [e v]}] held] [e v]))]
                      (when-not (many? now)
                        (when-let [[e] (first (filter #(> (count (val %)) 1) (group-by first pairs)))]
                          (fail "graph/schema.json makes " to " hold one value, and the store holds "
                                (count (filter #(= e (first %)) pairs)) " for entity " e
                                ": which was said last cannot be told from the store; make it again from the history")))
                      (when (:db/unique now)
                        (when-let [[v] (first (filter #(> (count (val %)) 1) (group-by second pairs)))]
                          (fail "graph/schema.json makes " to " unique, and the store holds a value of it that more "
                                "than one entity has (" (pr-str v) ")"))))))
        _       (run! check! targets)
        ;; (a collection held of an attribute new to the schema: written as a literal before
        ;; wiki.graph.core/holdable left such values out, and not to be found or retracted)
        _       (doseq [a added
                        :let [held (filter #(coll? (:v %)) (held-of db a))]
                        :when (seq held)]
                  (fail "graph/schema.json declares " a ", of which the store holds " (count held)
                        " value(s) as a literal list: the store cannot carry it over; make it again from the history"))
        ;; (held undeclared — one plain value, wiki.graph.core/holdable — where the new
        ;; schema makes the attribute a reference or unique: retracted before the schema
        ;; changes, and written again as it says by the next difference of the files)
        recast  (vec (for [a added
                           :let [spec (now-ds a)]
                           :when (or (= :db.type/ref (:db/valueType spec)) (:db/unique spec))
                           {:keys [e v]} (held-of db a)]
                       [:db/retract e a v]))
        retract (vec (concat
                      (for [a removed, {:keys [e v]} (held-of db a)] [:db/retract e a v])
                      (for [o (sort (keys renamed)), {:keys [e v]} (held-of db o)] [:db/retract e o v])
                      (for [a (sort rewrite), {:keys [e v]} (held-of db a)] [:db/retract e a v])))
        assert  (vec (concat
                      (for [[o n] (sort renamed), {:keys [e v]} (held-of db o)] [:db/add e n v])
                      (for [a (sort rewrite), {:keys [e v]} (held-of db a)] [:db/add e a v])))]
    {:renamed renamed :added (vec added) :removed (vec removed) :changed (vec (sort changed))
     :recast recast :retract retract :assert assert :schema now-ds :vocab vocab}))

(defn- outside-values
  "Warnings: what the store holds of an attribute with :graph/values that is not one of them."
  [db schema-json]
  (for [[a spec] (sort-by key schema-json)
        :let [values (get spec ":graph/values")]
        :when (seq values)
        :let [ok (set values)]
        {:keys [e v]} (d/datoms db :aevt (g/kw a))
        :when (not (ok v))]
    (str (or (:node/ref (d/entity db e)) e) ": " a " is " (pr-str v)
         ", which is not one of graph/schema.json's :graph/values for it")))

;; -------------------------------------------------------------------------- doing it

(deftype ^:private Under [conn schema first?]
  clojure.lang.IDeref
  (deref [_] @conn)
  d/Connection
  (-transact! [_ tx-data]
    (if (compare-and-set! first? true false)
      (schema/transact! conn schema tx-data)
      (d/transact! conn tx-data))))

(defn begin!
  "An empty store's first transaction: the schema's own entities (wiki.graph.core/load-base!),
  under `schema-json`'s schema. A store that holds no schema of its own is read under the one
  its handle was opened with, which need not be this checkout's (a store made again in a
  process that has gone on since: wiki.graph.forward); the engine is told the schema in the
  same transaction, as a store made under it is (it takes no transaction of its own)."
  [conn schema-json]
  (let [vocab (g/vocabulary schema-json)
        conn  (if (schema/same? (:ds vocab) (:schema @conn)) conn (Under. conn (:ds vocab) (atom true)))]
    (g/load-base! conn vocab {:schema schema-json :base []})))

(defn migrate!
  "Bring the store behind `conn` to graph/schema.json as read (`schema`), recording it, at
  `commit` (the commit whose schema it is, or nil). Nothing is done where the store is at
  this schema already; where it holds what the schema would have (a store made at once from
  the file, or a change only to what no entity holds, such as :graph/label), only
  the schema is recorded.
  -> {:migrated bool :renamed :added :removed :changed :retracted n :moved n :warnings [strings]}."
  [conn {:keys [schema namespaces commit]}]
  (let [h (schema-hash schema)]
    (if (= h (at @conn))
      {:migrated false :warnings []}
      (let [db    @conn
            {:keys [recast retract assert vocab] :as p} (plan db schema)
            _     (when (seq recast)
                    (d/transact! conn (conj recast {:db/id "datomic.tx" :tx/source "schema"
                                                    :tx/label "held undeclared, retracted before the migration"})))
            db    (if (seq recast) @conn db)
            ds    (:schema p)
            want  (wanted-attrs schema vocab)
            ks    (into #{:node/ref :entity/type} (concat (attr-keys ds) (attr-keys (:schema db))))
            attrs (into (attrs-difference db want ks)
                        ;; (the moves an attribute declares: their entities follow it)
                        (when (contains? ds :move/attribute)
                          (moves-difference db (:moves (meta want))
                                            (into #{:node/ref :entity/type} (concat (move-keys ds) (move-keys (:schema db)))))))
            stamp (cond-> {:db/id "datomic.tx" :tx/source "schema" :tx/label "migration" :tx/schema h}
                    commit (assoc :tx/commit commit))]
        (if (and (schema/same? ds (:schema db)) (empty? retract) (empty? assert) (empty? attrs))
          (do (d/transact! conn [(assoc stamp :tx/label "schema recorded")])
              {:migrated false :warnings (vec (outside-values @conn schema))})
          ;; one transaction: what the new schema cannot hold retracted, what is moved written,
          ;; the attributes' entities, and the schema recorded — all of it or, failing, none
          (do
            (schema/transact! conn ds (-> retract (into assert) (into attrs) (conj stamp)))
            (let [derived (g/derive! conn vocab (or namespaces []))]
              (types/retype! conn)
              (merge (select-keys p [:renamed :added :removed :changed])
                     {:migrated  true
                      :retracted (count retract)
                      :moved     (count assert)
                      :warnings  (into (vec derived) (outside-values @conn schema))}))))))))

(defn describe
  "A migration's report as a line."
  [{:keys [migrated renamed added removed changed retracted moved]}]
  (if-not migrated
    "the schema is as the store has it"
    (str/join "; " (remove nil? [(when (seq added) (str "new: " (str/join " " added)))
                                 (when (seq removed) (str "gone: " (str/join " " removed)))
                                 (when (seq renamed) (str "renamed: " (str/join ", " (for [[o n] renamed] (str o " → " n)))))
                                 (when (seq changed) (str "changed: " (str/join " " changed)))
                                 (str retracted " retracted, " moved " written again")]))))
