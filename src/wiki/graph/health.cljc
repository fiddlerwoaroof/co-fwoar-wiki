(ns wiki.graph.health
  "The health report as objects of the graph: every check (wiki.graph.checks) is an
  entity, `check:<id>`, and everything one finds is an entity, `finding:<check>:<what>`,
  that says which check found it (:finding/of), what it is about (:finding/about, where
  it is about one thing) and what the check says of it (:finding/detail).

  They are derived: the snapshot asserts them once its layers are in and its objects
  have their types — the checks read the graph as a query will — under a transaction of
  source \"derived\"; the types are then worked out again, so a check or a finding has
  its types like any object, and a computed type may ask about them. Nothing else writes
  them, and a finding that no longer holds is retracted when they are derived again. The
  checks are pure functions of the db, so the report run over the graph
  (`wiki graph-check`) and the report the graph holds say the same.

  A graph whose schema does not declare :check/level holds none. See the [[graph-store]]
  wiki page."
  (:require [co.fwoar.moldable.db :as d]
            [wiki.graph.checks :as checks]))

(defn- finding-title [{:keys [ref detail label]}]
  (cond
    (and ref (seq detail)) (str ref " — " detail)
    ref                    (str ref)
    :else                  (str label)))

(defn entities
  "The checks and their findings as entity maps (keyword attributes, references as
  lookup refs), in the report's order -> [maps]. A finding's ref is made of its check
  and what it is about (or says); two of one check about the same thing are numbered."
  [db]
  (vec
   (mapcat
    (fn [{:keys [id level title hint items]}]
      (let [check (str "check:" id)]
        (cons
         {:node/ref check :node/ns "check" :node/exists true :node/title title
          :check/level level :check/hint hint}
         (second
          (reduce
           (fn [[seen out] {:keys [ref detail label] :as item}]
             (let [what (str (or ref label))
                   n    (inc (get seen what 0))
                   fref (str "finding:" id ":" what (when (> n 1) (str "#" n)))
                   said (or (when (seq detail) detail) (when-not ref (str label)))]
               [(assoc seen what n)
                (conj out
                      (cond-> {:node/ref fref :node/ns "finding" :node/exists true
                               :node/title (finding-title item)
                               :finding/of [:node/ref check]}
                        (and ref (d/entid db [:node/ref ref])) (assoc :finding/about [:node/ref ref])
                        (seq said)                             (assoc :finding/detail said)))]))
           [{} []]
           items)))))
    (checks/run db))))

(defn held
  "The refs of the checks and findings a db holds."
  [db]
  (into (set (d/q '[:find [?r ...] :where [?c :check/level _] [?c :node/ref ?r]] db))
        (d/q '[:find [?r ...] :where [?f :finding/of _] [?f :node/ref ?r]] db)))

(defn- holds?
  "Does the db say of an entity all that the map `m` says?"
  [db m]
  (when-let [e (d/entity db [:node/ref (:node/ref m)])]
    (every? (fn [[a v]]
              (if (vector? v)
                (= (second v) (:node/ref (get e a)))
                (= v (get e a))))
            m)))

(defn derive!
  "Assert the checks and what they find, as the graph now stands, and retract what was
  found before and is not now -> true when anything was written (the new objects are
  then to be given their types). Nothing is done where the schema has no :check/level,
  or where the graph holds the report already."
  [conn vocab]
  (when (contains? (:ds vocab) :check/level)
    (let [db     @conn
          want   (entities db)
          gone   (sort (remove (set (map :node/ref want)) (held db)))
          new    (remove #(holds? db %) want)
          ;; every check first: a finding refers to its check
          tx     (vec (concat (for [r gone] [:db.fn/retractEntity [:node/ref r]])
                              (filter :check/level new)
                              (remove :check/level new)))]
      (when (seq tx)
        (d/transact! conn (conj tx {:db/id "datomic.tx" :tx/source "derived" :tx/label "health checks"}))
        true))))
