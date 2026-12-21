(ns wiki.restricted
  "What is in the graph and is not for everyone who may read the graph: local state that
  asks an operation of its own. One table (`needs`), and the one cut made of it; every
  gate that reads for somebody asks here.

  - the Ask runs, their tool calls and the task runs: `ask` (facts#10c781c7);
  - the shared lists — what is on them, their links (never a token) and their record —
    the peers, and which peer is the authority for what: `share`, the
    operation of who makes links (facts#fabef58a, facts#2273e2e8): that a peer exists is
    itself not told. **And never a model**, whatever the token it reads under may do
    (`to-a-model`): what it reads goes to whoever runs it."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]))

(def needs
  "The kind of a thing (its namespace and type) -> the operation that reads it."
  (array-map "ask-run" "ask" "tool-call" "ask" "task-run" "ask"
             "shared-list" "share" "authority" "share" "peer" "share"
             "shared-item" "share" "shared-link" "share" "shared-entry" "share"))

(defn operation
  "The operation that reads `ref`, where it is not `read`; else nil."
  [ref]
  (let [ref (str ref)]
    (some (fn [[kind op]] (when (str/starts-with? ref (str kind ":")) op)) needs)))

(defn- cut
  "`db` without the things of `kinds`, nor anything that points at them; `db` itself where
  it has none."
  [db kinds]
  (let [gone (set (map first (d/q '[:find ?e :in $ [?ns ...] :where [?e :node/ns ?ns]] db (vec kinds))))]
    (if (empty? gone)
      db
      (let [ref? (set (for [[a m] (:schema db) :when (= :db.type/ref (:db/valueType m))] a))]
        (d/from-datoms (remove (fn [dt] (or (gone (:e dt)) (and (ref? (:a dt)) (gone (:v dt)))))
                               (d/datoms db :eavt))
                       (:schema db))))))

(defn- kinds-for [ops] (for [[kind op] needs :when ((set ops) op)] kind))

(def ^:private cuts (atom {}))

(defn without
  "`snapshot` ({:db :built …}) without what any of `ops` reads. Made once per version of
  the snapshot; nil without one."
  [snapshot ops]
  (when snapshot
    (let [k [(:built snapshot) (set ops)]]
      (or (get @cuts k)
          (let [db (cut (:db snapshot) (kinds-for ops))
                v  (if (identical? db (:db snapshot))
                     snapshot
                     (assoc snapshot :db db :built (str (:built snapshot) " (without " (str/join ", " (sort ops)) ")")))]
            (swap! cuts #(assoc (if (> (count %) 6) {} %) k v))
            v)))))

(defn readable
  "`snapshot` as one who may read the whole graph may read it: without what asks an
  operation `may?` (a predicate of an operation) does not allow."
  [snapshot may?]
  (let [missing (remove may? (distinct (vals needs)))]
    (if (seq missing) (without snapshot missing) snapshot)))

(defn to-a-model
  "`db` as any model may read it: nothing of who shares what, and through whom."
  [db]
  (when db (cut db (kinds-for ["share"]))))
