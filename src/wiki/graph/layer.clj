(ns wiki.graph.layer
  "The page-derived layer in a store that lasts: what the pipeline extracts from files
  (wiki.graph.pipeline) is transacted as its difference from what the store holds, in one
  transaction that names the commit it was derived at (wiki page graph-store).

  **Facts by name.** Every entity the pipeline speaks of has an identity attribute
  (:node/ref, :anchor/id, :log/key, :type/name, :moldable/ident), so a fact is compared as
  [[identity value] attribute value], a reference by the identity of what it refers to.
  Two stores, or a store and the files, are then compared without their numbers.

  **What the pipeline owns** is what a pipeline transaction asserted. The difference adds
  what the files say and the store does not have (whoever asserted it there), and retracts
  what the pipeline asserted and the files no longer say; nothing another layer asserted is
  retracted. An entity nothing speaks of any more is removed; one that the LLM layer still
  speaks of, or refers to, is left as that layer mints a node with no page.

  **At a commit**: the files are a detached checkout of the commit (`derive-at`), never the
  working tree, whose uncommitted changes are not the history's.

  **The check** (`drift`) is the same comparison without transacting: re-derived from the
  files, what the store lacks and what it has that they do not say. A change to the deriving
  code is migrated the same way: derive at the store's commit and transact the difference."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.graph :as mg]
            [wiki.graph.core :as g]
            [wiki.graph.migrate :as migrate]
            [wiki.graph.pipeline :as pipeline]
            [wiki.graph.types :as types]
            [wiki.namespaces :as nss]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

;; ------------------------------------------------------------------------ the vocabulary

(defn- terms
  "What the comparison needs of graph/schema.json: the identity attributes (in the order an
  entity's is looked for), the pipeline's attributes, references, many-valued ones."
  [schema]
  (let [vocab (g/vocabulary schema)
        ds    (:ds vocab)]
    {:vocab      vocab
     :identities (vec (sort-by #(if (= % :node/ref) "" (str %))
                               (for [[a spec] ds :when (= :db.unique/identity (:db/unique spec))] a)))
     :pipeline?  (set (for [[a layer] (:layer vocab) :when (= "pipeline" layer)] a))
     :ref?       (:refs vocab)
     :many?      (set (for [[a spec] ds :when (= :db.cardinality/many (:db/cardinality spec))] a))}))

;; ------------------------------------------------------------------------- the files' side

(defn wanted
  "The pipeline's transactions (JSON-shaped, as `pipeline/build` makes them) -> {:facts
  #{fact} :entities #{identity}}: what the files say, by name. An entity given two
  identities is named by the first of them, in the order `terms` has them."
  [{:keys [vocab identities ref? many?]} txs]
  (let [id?   (set identities)
        maps  (for [tx txs, m (mg/tx->edn (:refs vocab) (vec (remove #(= "datomic.tx" (get % ":db/id")) tx)))] m)
        ids   (fn [m] (keep (fn [a] (when (contains? m a) [a (get m a)])) identities))
        alias (into {} (for [m maps, :let [[n & more] (ids m)], other more] [other n]))
        canon (fn [n] (get alias n n))
        value (fn [a v] (if (ref? a) (canon v) v))]
    (reduce
     (fn [acc m]
       (if-let [n (some-> (first (ids m)) canon)]
         (reduce (fn [acc [a v]]
                   (cond
                     (or (nil? v) (= :db/id a) (= a (first n))) acc
                     (id? a) (update acc :facts conj [n a v]) ; a second identity
                     (and (many? a) (sequential? v) (not (and (ref? a) (keyword? (first v)))))
                     (update acc :facts into (map (fn [x] [n a (value a x)])) v)
                     :else (update acc :facts conj [n a (value a v)])))
                 (update acc :entities conj n)
                 m)
         (fail "an entity of the pipeline with no identity: " (pr-str m))))
     {:facts #{} :entities #{}}
     maps)))

;; ------------------------------------------------------------------------- the store's side

(defn- pipeline-txs [db]
  (set (map first (d/q '[:find ?t :where [?t :tx/source "pipeline"]] db))))

(defn- namer
  "eid -> its identity [attribute value], or nil: the first, in the order `terms` has them,
  that a layer of files gave it, as `wanted` names it (the derived layer gives a type a
  :node/ref of its own, and a transaction one)."
  [db identities]
  (let [stamps (set (map first (d/q '[:find ?t :where [?t :tx/source "derived"]] db)))]
    (memoize (fn [e]
               (let [given (for [a identities, dt (d/datoms db :eavt e a)] [a dt])]
                 (or (some (fn [[a dt]] (when-not (stamps (:tx dt)) [a (:v dt)])) given)
                     (some (fn [[a dt]] [a (:v dt)]) given)))))))

(defn held
  "What the store holds of the pipeline's attributes, and of `also` (others the files speak
  of: the UIs give their parts an :entity/type), by name: {:facts #{fact} :owned #{fact the
  pipeline asserted}}."
  [db {:keys [identities pipeline? ref?]} also]
  (let [pipeline? (into pipeline? also)
        mine  (pipeline-txs db)
        named (namer db identities)]
    (reduce (fn [acc {:keys [e a v tx]}]
              (if (pipeline? a)
                (let [n (named e)
                      f [n a (if (ref? a) (named v) v)]]
                  (if (or (nil? n) (= a (first n)))
                    acc
                    (cond-> (update acc :facts conj f)
                      (mine tx) (update :owned conj f))))
                acc))
            {:facts #{} :owned #{}}
            (d/datoms db :eavt))))

;; ----------------------------------------------------------------------- the difference

(defn- tempid [[a v]] (str "e " (subs (str a) 1) " " v))

(defn- keeps?
  "Does anything but the pipeline's facts and what is derived keep entity `e`, once the
  facts `gone` (by name) are retracted? (`stamps`: the derived layer's transactions.)"
  [db {:keys [ref?]} named mine stamps gone e]
  (or (some (fn [{:keys [a v tx]}]
              (not (or (= :entity/isa a) (stamps tx)
                       (and (mine tx) (or (= a (first (named e))) (gone [(named e) a (if (ref? a) (named v) v)]))))))
            (d/datoms db :eavt e))
      ;; (references only: a number may equal the entity's; and not what is derived
      ;; about it — a health check's finding — which is derived again without it)
      (some (fn [[x a tx]] (and (ref? a) (not (stamps tx)) (not (gone [(named x) a (named e)]))))
            (d/q '[:find ?x ?a ?tx :in $ ?e :where [?x ?a ?e ?tx] [(not= ?a :entity/isa)]] db e))))

(defn difference
  "What takes the store to what the files say: {:tx tx-data (one transaction, named by
  its :tx/commit) :minted tx-data (what the LLM layer would mint for an entity left with
  only its facts) :asserted n :retracted n :removed n}. :tx is nil when nothing differs."
  [db schema namespaces txs commit]
  (let [{:keys [identities ref?] :as t} (terms schema)
        {want :facts entities :entities} (wanted t txs)
        {have :facts owned :owned} (held db t (set (map second want)))
        mine   (pipeline-txs db)
        stamps (set (map first (d/q '[:find ?t :where [?t :tx/source "derived"]] db)))
        named  (namer db identities)
        lookup (fn [[a v]] [a v])
        adds   (sort-by str (remove have want))
        gone   (set (remove want owned))
        ;; what nothing in the files speaks of any more, of what the pipeline gave
        dropped (sort-by str (set (for [[n] gone :when (not (entities n))] n)))
        eid    (fn [[a v]] (:db/id (d/entity db [a v])))
        [removed orphans] (reduce (fn [[r o] n]
                                    (if (keeps? db t named mine stamps gone (eid n)) [r (conj o n)] [(conj r n) o]))
                                  [[] []] dropped)
        removed? (set removed)
        mentioned (distinct (concat (map first adds) (keep (fn [[_ a v]] (when (ref? a) v)) adds)))
        tx (vec (concat
                 (for [[n a v] (sort-by str gone) :when (not (removed? n))]
                   [:db/retract (lookup n) a (if (ref? a) (lookup v) v)])
                 (for [n removed] [:db.fn/retractEntity (lookup n)])
                 (for [[a v :as n] mentioned] {:db/id (tempid n) a v})
                 (for [[n a v] adds] [:db/add (tempid n) a (if (ref? a) (tempid v) v)])))
        minted (vec (for [[a v] orphans
                          :when (= :node/ref a)
                          :let [m (dissoc ((fn [ref] {:node/ref ref :node/ns (g/ns-of-ref ref namespaces) :node/exists false}) v)
                                          :node/ref)
                                e (d/entity db [a v])]
                          [k x] m
                          ;; what the pipeline's own retraction leaves out of what is minted
                          :when (or (gone [[a v] k (get e k)]) (nil? (get e k)))]
                      [:db/add [a v] k x]))]
    {:tx        (when (seq tx)
                  (conj tx {:db/id "datomic.tx" :tx/source "pipeline" :tx/label "derived from files" :tx/commit commit}))
     :minted    (when (seq minted)
                  (conj minted {:db/id "datomic.tx" :tx/source "llm" :tx/label "minted refs" :tx/commit commit}))
     :asserted  (count adds)
     :retracted (count gone)
     :removed   (count removed)}))

(defn at
  "The commit the store's page-derived layer was last brought to, or nil."
  [db]
  (some->> (d/q '[:find ?t ?c :where [?t :tx/source "pipeline"] [?t :tx/commit ?c]] db)
           (sort-by first) last second))

(defn- retype!
  "What is derived, again: each object's types, and none it no longer has (wiki.graph.types)."
  [conn schema namespaces]
  (let [warnings (g/derive! conn (g/vocabulary schema) namespaces)]
    (types/retype! conn)
    warnings))

(defn advance!
  "Bring the store's page-derived layer to what the pipeline's transactions `txs` (derived at
  `commit`) say, then what follows from it; the store is first brought to `schema`, where
  it has another (wiki.graph.migrate). -> {:asserted :retracted :removed :warnings}."
  [conn {:keys [schema namespaces txs commit]}]
  (migrate/migrate! conn {:schema schema :namespaces namespaces :commit commit})
  (let [{:keys [tx minted] :as diff} (difference @conn schema namespaces txs commit)]
    (when tx (d/transact! conn tx))
    (when minted (d/transact! conn minted))
    (assoc (select-keys diff [:asserted :retracted :removed])
           :warnings (if (or tx minted) (retype! conn schema namespaces) []))))

(defn drift
  "The check: what the store lacks of what the files say, and what of the pipeline's it has
  that they do not say; by name. {:missing [facts] :extra [facts]}, both empty when the
  store is right."
  [db schema txs]
  (let [t (terms schema)
        {want :facts} (wanted t txs)
        {have :facts owned :owned} (held db t (set (map second want)))]
    {:missing (vec (sort-by str (remove have want)))
     :extra   (vec (sort-by str (remove want owned)))}))

(defn facts
  "Every fact of the store by name, as the comparison above names them: #{[identity attribute
  value]}, an entity by its identity [attribute value] and a reference by the identity of
  what it refers to. Two stores that say the same have the same set, whatever their numbers;
  so a summary of a store that another store can check is a summary of this. Left out: what
  a transaction says of itself (its number is the store's own), and what refers to one."
  [db schema]
  (let [{:keys [identities ref?]} (terms schema)
        named (namer db identities)
        tx?   (fn [e] (>= e 0x20000000))]
    (into #{}
          (keep (fn [{:keys [e a v]}]
                  (when-not (or (tx? e) (and (ref? a) (tx? v)))
                    (when-let [n (named e)]
                      (when-not (= a (first n))
                        (let [v (if (ref? a) (named v) v)]
                          (when (some? v) [n a v])))))))
          (d/datoms db :eavt))))

;; ------------------------------------------------------------------------- at a commit

(defn- git [& args]
  (let [{:keys [exit out err]} (apply sh/sh "git" (concat args [:dir (str nss/*root*)
                                                                 :env (assoc (into {} (System/getenv)) "GIT_LFS_SKIP_SMUDGE" "1")]))]
    (when-not (zero? exit) (fail "git " (first args) ": " (str/trim err)))
    (str/trim out)))

(defn derive-at
  "The pipeline's transactions as of `commit`, derived in `dir`: a detached checkout of
  it, made there the first time and moved on after (so that only what changed is written).
  Large files stored outside git are left as their pointers. -> txs."
  [commit dir]
  (let [dir    (io/file dir)
        commit (git "rev-parse" "--verify" (str commit "^{commit}"))]
    (if (.exists (io/file dir ".git"))
      (binding [nss/*root* dir] (git "checkout" "-q" "--detach" commit))
      (git "worktree" "add" "-q" "--detach" (str dir) commit))
    (binding [nss/*root* dir]
      (pipeline/build))))

(defn forget-checkout
  "Remove the checkout `derive-at` made in `dir`."
  [dir]
  (git "worktree" "remove" "--force" (str dir)))
