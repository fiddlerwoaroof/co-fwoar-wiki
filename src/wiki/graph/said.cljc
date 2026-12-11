(ns wiki.graph.said
  "An immutable reference to a fact: what the graph said, named for good (wiki page
  graph-store, \"An immutable reference to a fact\"; facts#72ae913a).

  A fact is named as every store and every side names it — the entity by its :node/ref,
  the attribute, the value (a reference by the :node/ref of what it refers to), as
  wiki.graph.layer compares a store with the files — and the commit that asserted it:
  never a store's own entity or transaction number, which belong to one store, remade by
  replay. With the history kept, an assertion is never removed, only retracted later, so
  the name holds; any store with history resolves it (wiki.graph.temporal), and a side
  that holds only the present resolves it while the assertion still stands (`local`).

  Written (in a page, an address, a client's copy):

    said:<commit>/<attribute>/<ref>#<value>
    said:4b0d4a72c3e1…/rel/broader/example-concept#example-author
    said:4b0d4a72c3e1…/node/summary/example-concept#\"A concept of the examples.\"

  the attribute without its colon; the ref with each `%` and `#` in it written `%25` and
  `%23` (a ref may hold either: facts#00a6a3f2), so that the value follows the first `#`
  — the :node/ref of what it refers to for a reference (escaped the same way), else the
  value as EDN (a string quoted). `/` and `:` in a ref are written as they are: the ref is
  all of the path after the attribute. The commit is written in full; a shorter prefix
  (seven or more) is read, where it names one commit.

  Portable: the browser and the native core read and resolve one over what they hold."
  (:require #?(:clj [clojure.edn :as edn] :cljs [cljs.reader :as edn])
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]))

(def prefix "said:")

(defn- hex? [s] (and (<= 7 (count s) 40) (every? #(str/includes? "0123456789abcdef" (str %)) s)))

(defn- ref-attr? [db attr] (= :db.type/ref (get-in (:schema db) [attr :db/valueType])))

;; ------------------------------------------------------------------------ the text

(defn- escape [ref] (-> (str ref) (str/replace "%" "%25") (str/replace "#" "%23")))

(defn- unescape
  "A ref as written -> the ref; nil where an escape is not one of the two."
  [text]
  (loop [i 0 out ""]
    (if (>= i (count text))
      out
      (let [c (nth text i)]
        (if (= \% c)
          (case (subs text (inc i) (min (count text) (+ i 3)))
            "25" (recur (+ i 3) (str out "%"))
            "23" (recur (+ i 3) (str out "#"))
            nil)
          (recur (inc i) (str out c)))))))

(defn parse
  "A reference's text -> {:commit :attr :ref :value-text}, or nil where it is not one."
  [text]
  (let [text (str/trim (str text))]
    (when (str/starts-with? text prefix)
      (let [body          (subs text (count prefix))
            hash-at       (str/index-of body "#")
            [path vtext]  (if hash-at [(subs body 0 hash-at) (subs body (inc hash-at))] [body nil])
            [commit ns nm & ref] (str/split path #"/" -1)
            ref           (unescape (str/join "/" ref))]
        (when (and (hex? (str commit)) (seq ns) (seq nm) (seq ref) (some? vtext) (seq vtext))
          {:commit commit :attr (keyword ns nm) :ref ref :value-text vtext})))))

(defn value-text
  "A fact's value as a reference writes it: a reference ([:node/ref x]) by its ref, any
  other value as EDN."
  [value]
  (if (and (vector? value) (= :node/ref (first value))) (escape (second value)) (pr-str value)))

(defn shown
  "A fact's value as a person reads it: a reference by its ref as it is, any other value
  as EDN."
  [value]
  (if (and (vector? value) (= :node/ref (first value))) (str (second value)) (pr-str value)))

(defn write
  "{:commit :attr :ref :value} -> the reference's text. `value` is named: a reference is
  [:node/ref x]."
  [{:keys [commit attr ref value]}]
  (str prefix commit "/" (namespace attr) "/" (name attr) "/" (escape ref) "#" (value-text value)))

(defn value-of
  "The named value a parsed reference says, read by what `db`'s schema says the attribute
  holds: [:node/ref x] for a reference, else the EDN read."
  [db {:keys [attr value-text]}]
  (let [bad #(throw (ex-info (str "not a reference to a fact: its value " value-text " cannot be read") {:said value-text}))]
    (if (ref-attr? db attr)
      [:node/ref (or (unescape value-text) (bad))]
      (try (edn/read-string value-text)
           (catch #?(:clj Exception :cljs :default) _ (bad))))))

;; -------------------------------------------------- transactions and their commits

(defn commits
  "The store's transactions that name a commit, in their order: [[tx commit] ...]. The
  refs a file mints are a transaction of their own just before the file's (\"minted
  refs\", which names the file and no commit): it is the file's commit's."
  [db]
  (let [named (into {} (d/q '[:find ?t ?c :where [?t :tx/commit ?c]] db))
        files (into {} (d/q '[:find ?t ?f :where [?t :tx/file ?f]] db))
        mints (for [[t f] files
                    :when (not (contains? named t))
                    :let [c (named (inc t))]
                    :when (and c (= f (files (inc t))))]
                [t c])]
    (vec (sort-by first (concat named mints)))))

(defn commit-of
  "The commit transaction `tx` belongs to: its own, or that of the last before it that
  names one (what is derived after a commit's files is the commit's). nil before any."
  [commits tx]
  (some (fn [[t c]] (when (<= t tx) c)) (rseq commits)))

(defn matching
  "The commits of the store that `commit` (a full name or a prefix) names: a set."
  [commits commit]
  (set (for [[_ c] commits :when (str/starts-with? c commit)] c)))

(defn named
  "A value as a fact names it: a reference's target by its :node/ref (as `db` has it), any
  other value as itself. nil for a target with no :node/ref."
  [db attr v]
  (if (ref-attr? db attr)
    (some->> (d/datoms db :eavt v :node/ref) first :v (vector :node/ref))
    v))

;; ------------------------------------------------------------------ what is held

(defn local
  "Resolve a reference over a database that holds only the present (a client's copy, a
  snapshot): {:reference :ref :attr :value :commit :tx :held true} where the assertion
  still stands there, else nil — and then only a store with history can say what became
  of it (ask the server). Throws on a reference that names more than one commit."
  [db reference]
  (let [r (if (map? reference) reference (parse reference))]
    (when-not r (throw (ex-info (str "not a reference to a fact: " reference) {:said reference})))
    (let [cs    (commits db)
          hits  (matching cs (:commit r))
          _     (when (next hits) (throw (ex-info (str "the commit " (:commit r) " is ambiguous here: write it in full") {:said reference})))
          value (value-of db r)
          e     (d/entid db [:node/ref (:ref r)])
          v     (if (vector? value) (d/entid db value) value)]
      (when (and e (some? v) (seq hits))
        (some (fn [dt]
                (when (and (= v (:v dt)) (hits (commit-of cs (:tx dt))))
                  {:reference (write (assoc r :value value :commit (first hits)))
                   :ref (:ref r) :attr (:attr r) :value value :commit (first hits) :tx (:tx dt) :held true}))
              (d/datoms db :eavt e (:attr r)))))))

(defn of-datom
  "The reference to the assertion a datom of `db` is (a present one: its transaction's
  commit, as the store has it), or nil where it cannot be named (no commit, an entity or a
  target without a :node/ref)."
  ([db dt] (of-datom db (commits db) dt))
  ([db commits {:keys [e a v tx]}]
   (let [ref    (some-> (first (d/datoms db :eavt e :node/ref)) :v)
         value  (named db a v)
         commit (commit-of commits tx)]
     (when (and ref (some? value) commit)
       (write {:commit commit :attr a :ref ref :value value})))))
