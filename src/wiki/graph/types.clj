(ns wiki.graph.types
  "Each object's types (:entity/isa) in a store that lasts: a derived attribute, worked out
  again whenever what it follows from changes, and written as its difference — the types an
  object has gained, and those it no longer has — so that a store holds what a store built
  at once from the same files holds (wiki page graph-store, \"Types in a store that lasts\").

  What it follows from: each object's primary type (its :entity/type, else its namespace),
  graph/types.json's types as the pipeline asserts them (:type/isa, and a computed type's
  :type/when query, which may ask anything of the graph). Because a computed type is a query,
  no change is too small to move one: the whole graph's types are worked out each time and
  only what differs is written. Measured against a rule every query is given (the bench
  wiki.graph.store-bench), this is the cheaper by far, and it keeps :entity/isa an attribute,
  which is what every side that reads a snapshot asks (the browser, the edge, the phone).

  Where a step of the store is several transactions (the page-derived layer's difference, then
  the health checks, whose findings are objects with types too), the types are worked out
  once the step's other facts are in, and written last: as of the commit a step brings the
  store to, they agree. `with-types` is for a writer of one change (a value a view changes
  that moves a computed type: a ticket's status), whose types are to be in its own
  transaction, so that the store never holds, at any point of its history, types its other
  facts do not give."
  (:require [co.fwoar.moldable.db :as d]
            [wiki.graph.core :as g]))

(defn difference
  "What takes the types `db` holds to those its other facts give: tx-data, [] when they
  agree. (-> {:tx :warnings})"
  [db]
  (let [{want-tx :tx warnings :warnings} (g/derived-types db)
        want  (into {} (map (juxt :db/id (comp set :entity/isa))) want-tx)
        have  (reduce (fn [m {:keys [e v]}] (update m e (fnil conj #{}) v)) {} (d/datoms db :aevt :entity/isa))]
    {:warnings warnings
     :tx (vec (concat
               (for [[e ts] (sort-by key have), t (sort ts) :when (not (contains? (get want e) t))]
                 [:db/retract e :entity/isa t])
               (for [[e ts] (sort-by key want), t (sort ts) :when (not (contains? (get have e) t))]
                 [:db/add e :entity/isa t])))}))

(defn retype!
  "Write what the types now are, as their difference, in one transaction (none when they
  agree) -> {:added n :retracted n :warnings}."
  [conn]
  (let [{:keys [tx warnings]} (difference @conn)]
    (when (seq tx)
      (d/transact! conn (conj tx {:db/id "datomic.tx" :tx/source "derived" :tx/label "types"})))
    {:added     (count (filter #(= :db/add (first %)) tx))
     :retracted (count (filter #(= :db/retract (first %)) tx))
     :warnings  warnings}))

(defn with-types
  "`tx-data` and what it does to the types, as one transaction's data: the change is worked
  out over `db` (nothing is written) and the types' difference after it added. The entities
  `tx-data` makes are numbered in the store as they were in the working out, for the same
  data over the same value is numbered alike."
  [db tx-data]
  (let [after (d/db-with db tx-data)
        {:keys [tx]} (difference after)]
    (into (vec tx-data) tx)))
