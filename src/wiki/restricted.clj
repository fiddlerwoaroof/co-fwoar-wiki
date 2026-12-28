(ns wiki.restricted
  "What is in the graph and is not for everyone who may read the graph: local state that
  asks an operation of its own. One table (`needs`), and the one cut made of it; every
  gate that reads for somebody asks here.

  - the Ask runs, their tool calls and the task runs: `ask` (facts#10c781c7);
  - the shared lists — what is on them, their links (never a token) and their record —
    the peers, and which peer is the authority for what: `share`, the
    operation of who makes links (facts#fabef58a, facts#2273e2e8): that a peer exists is
    itself not told. **And never a model**, whatever the token it reads under may do
    (`to-a-model`): what it reads goes to whoever runs it;
  - the facts of the attributes the schema marks sensitive (money: `:graph/sensitive`,
    an attribute entity's `:attr/sensitive`): `sensitive` names their operation
    (ticket:9adb8810). A graph cut down to pages (wiki.share/cut-down) never holds them.

  **A restricted page, when there is such a thing, is a row of `needs`** (facts#208410e8:
  pages are public by default, and only what is restricted blocks `read`): every gate asks
  `operation` of a ref before it asks `read`, so a kind added here is closed everywhere at
  once (wiki.access)."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]))

(def needs
  "The kind of a thing (its namespace and type) -> the operation that reads it."
  (array-map "ask-run" "ask" "tool-call" "ask" "task-run" "ask"
             "shared-list" "share" "authority" "share" "peer" "share"
             "shared-item" "share" "shared-link" "share" "shared-entry" "share"))

(def sensitive
  "The operation that reads the facts of a sensitive attribute: that of who decides what
  others are given. Whoever reads the whole graph without it is given the graph without
  those facts."
  "share")

(def operations
  "Every operation that opens something `read` does not: those of `needs`, and that of
  the sensitive facts. Who holds them all reads the graph whole."
  (vec (distinct (concat (vals needs) [sensitive]))))

(defn sensitive-attrs
  "The attributes `db` marks sensitive (its attribute entities': :attr/sensitive)."
  [db]
  (set (map first (d/q '[:find ?a :where [?s :attr/sensitive true] [?s :attr/ident ?a]] db))))

(defn operation
  "The operation that reads `ref`, where it is not `read`; else nil."
  [ref]
  (let [ref (str ref)]
    (some (fn [[kind op]] (when (str/starts-with? ref (str kind ":")) op)) needs)))

(defn- cut
  "`db` without the things of `kinds`, nor anything that points at them — and, with
  `sensitive?`, without the facts of its sensitive attributes; `db` itself where it has
  none of either."
  ([db kinds] (cut db kinds false))
  ([db kinds sensitive?]
   (let [gone (set (map first (d/q '[:find ?e :in $ [?ns ...] :where [?e :node/ns ?ns]] db (vec kinds))))
         hide (if sensitive? (sensitive-attrs db) #{})
         hide (if (some #(seq (d/datoms db :aevt %)) hide) hide #{})]
     (if (and (empty? gone) (empty? hide))
       db
       (let [ref? (set (for [[a m] (:schema db) :when (= :db.type/ref (:db/valueType m))] a))]
         (d/from-datoms (remove (fn [dt] (or (gone (:e dt)) (hide (:a dt)) (and (ref? (:a dt)) (gone (:v dt)))))
                                (d/datoms db :eavt))
                        (:schema db)))))))

(defn- kinds-for [ops] (for [[kind op] needs :when ((set ops) op)] kind))

(def ^:private cuts (atom {}))

(defn without
  "`snapshot` ({:db :built …}) without what any of `ops` reads. Made once per version of
  the snapshot; nil without one."
  [snapshot ops]
  (when snapshot
    (let [k [(:built snapshot) (set ops)]]
      (or (get @cuts k)
          (let [db (cut (:db snapshot) (kinds-for ops) (contains? (set ops) sensitive))
                v  (if (identical? db (:db snapshot))
                     snapshot
                     (assoc snapshot :db db :built (str (:built snapshot) " (without " (str/join ", " (sort ops)) ")")))]
            (swap! cuts #(assoc (if (> (count %) 6) {} %) k v))
            v)))))

(defn readable
  "`snapshot` as one who may read the whole graph may read it: without what asks an
  operation `may?` (a predicate of an operation) does not allow."
  [snapshot may?]
  (let [missing (remove may? operations)]
    (if (seq missing) (without snapshot missing) snapshot)))

(def ^:private for-a-model (atom nil))

(defn to-a-model
  "`db` as any model may read it: nothing of who shares what, and through whom. (Made
  once for a database value: a model asks many queries of one.)"
  [db]
  (when db
    (let [[of made] @for-a-model]
      (if (identical? of db)
        made
        (let [made (cut db (kinds-for ["share"]))]
          (reset! for-a-model [db made])
          made)))))
