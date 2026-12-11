(ns wiki.graph.merge
  "Merging: a store follows its branch's line through a merge, and what the two sides say
  differently is found before anything is applied (wiki page graph-store, \"Merging\").

  **Stores are not merged.** A merge commit is one more commit of the line: the files of
  graph/llm it brings are applied in the line's order (main's first-parent line; on a branch,
  main's and then the branch's own), and the pages' difference is derived from the merged
  files, which git has merged already. The other side's store is only read.

  **A conflict is what the order decides.** The transaction files of two sides were each
  written without the other's. Applied with one side's first and with the other's first,
  they must leave the same facts of the LLM layer; a fact the two orders disagree on — two
  values of a single-valued attribute, a retraction on one side of what the other states — is
  a conflict, because the line's order would settle it without anyone having decided. The
  two outcomes are found by comparing stores: this branch's with the line laid over it, and
  the store as the other side had it (its own, where it has one) with the rest laid over.
  Nothing is written for it.

  **A conflict stops the step; nothing is applied.** It is settled by a transaction file
  that states the fact, filed like any other and committed after the merge (or on the branch
  before it is merged): with it last in both orders they agree, and the step goes on. What
  the sources do not settle is asked of the operator (the review queue).

  **A branch that main was merged into is rewound** (wiki.graph.branches/rewind!): put where
  its line still begins, the state it leaves kept, and brought along from there. Main's
  store is only ever added to.

  Loaded only where Datahike is (the alias :datahike)."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.graph.branches :as branches]
            [wiki.graph.core :as g]
            [wiki.graph.layer :as layer]
            [wiki.graph.ledger :as ledger]
            [wiki.graph.overlay :as overlay]
            [wiki.namespaces :as nss])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- git [& args]
  (let [{:keys [exit out err]} (apply sh/sh "git" "-c" "core.quotepath=false" (concat args [:dir (str nss/*root*)]))]
    (when-not (zero? exit) (fail "git " (first args) ": " (str/trim err)))
    (str/trim out)))

(defn- read-json [& path] (json/read-str (slurp (apply nss/file path))))

(defn- short-id [x] (subs (str x) 0 (min 8 (count (str x)))))

;; ------------------------------------------------------------------------- two orders

(defn- entry-id [{:keys [file hash]}] [file hash])

(defn- without
  "The entries of `line` that `other` does not have (by file and blob), in `line`'s order."
  [line other]
  (let [have (set (map entry-id other))]
    (vec (remove (comp have entry-id) line))))

(defn first-then
  "The other order: `side`'s line as it was, and then what `target` has besides."
  [side target]
  (into (vec side) (without target side)))

(defn- outcome
  "`db` with `line` laid over it (nothing is written): the value."
  [db line {:keys [schema namespaces]}]
  (let [conn (overlay/laid db)]
    (ledger/catch-up! conn {:schema schema :namespaces namespaces :line line})
    @conn))

(defn stated
  "What `db` holds of the LLM layer's attributes, by name: {:facts #{[identity attribute
  value]} :derived #{those no transaction file asserted}} — an entity by its identity, a
  reference by the identity of what it refers to. (Others state some of them too: the
  pipeline gives a UI's parts their type from the files, and a type or an attribute is
  given one as an object.)"
  [db schema]
  (let [{:keys [ds refs] layer-of :layer} (g/vocabulary schema)
        identities (sort-by #(if (= % :node/ref) "" (str %))
                            (for [[a spec] ds :when (= :db.unique/identity (:db/unique spec))] a))
        files      (set (map first (d/q '[:find ?t :where [?t :tx/source "llm"]] db)))
        ;; (a transaction's number is its store's own: what is said of one is not compared)
        tx?        (fn [e] (>= e 0x20000000))
        named      (memoize (fn [e] (some (fn [a] (when-let [dt (first (d/datoms db :eavt e a))] [a (:v dt)])) identities)))]
    (reduce (fn [acc {:keys [e a v tx]}]
              (let [n (when-not (tx? e) (named e))
                    v (if (refs a) (when-not (tx? v) (named v)) v)]
                (if (and n (some? v))
                  (cond-> (update acc :facts conj [n a v])
                    (not (files tx)) (update :derived conj [n a v]))
                  acc)))
            {:facts #{} :derived #{}}
            (for [[a l] layer-of :when (= "llm" l), dt (d/datoms db :aevt a)] dt))))

(defn- file-of
  "The transaction file that asserted the fact (by name) in `db`, or nil."
  [db refs [n a v]]
  (when-let [e (:db/id (d/entity db n))]
    (let [v (if (refs a) (:db/id (d/entity db v)) v)]
      (some (fn [dt] (when (= v (:v dt)) (:tx/file (d/entity db (:tx dt)))))
            (d/datoms db :eavt e a)))))

(defn differing
  "The facts of the LLM layer that the values `here` and `there` do not both have — what a
  transaction file or its minting stated, not what the pipeline derived from the files,
  which are merged by git whatever the order — an entry for each entity's attribute:
  [{:entity [attribute value] :attribute
    :kind  :two-values (a single-valued attribute with a value in each) | :retraction (one
           has what the other has not)
    :here  [{:value :file}] :there [{:value :file}]}] (the file is the one that stated it)."
  [schema here there]
  (let [{:keys [ds refs]} (g/vocabulary schema)
        many?  (fn [a] (= :db.cardinality/many (:db/cardinality (ds a))))
        a      (stated here schema)
        b      (stated there schema)
        by     (fn [facts] (group-by (fn [[n at _]] [n at]) facts))
        ;; (a known limit: a value the pipeline states for an attribute of the LLM layer —
        ;; a UI part's :entity/type — against a transaction file of the other side that
        ;; states another is not found here; the files' difference, applied after the
        ;; ledger at each commit, decides it)
        ;; (what the pipeline gave one and not the other is the files', which git merged:
        ;; the two values were laid over stores at different commits)
        only-a (by (remove (:derived a) (remove (:facts b) (:facts a))))
        only-b (by (remove (:derived b) (remove (:facts a) (:facts b))))
        said   (fn [db facts] (vec (sort-by (comp str :value) (for [[_ _ v :as f] facts] {:value v :file (file-of db refs f)}))))]
    (vec (for [[n at :as k] (sort-by str (distinct (concat (keys only-a) (keys only-b))))]
           {:entity    n
            :attribute at
            :kind      (if (and (only-a k) (only-b k) (not (many? at))) :two-values :retraction)
            :here      (said here (only-a k))
            :there     (said there (only-b k))}))))

(defn- blank
  "An empty value with the schema's own entities: what a line is laid over from its beginning."
  [{:keys [schema]}]
  (let [vocab (g/vocabulary schema)
        conn  (overlay/laid (d/empty-db (:ds vocab)))]
    (g/load-base! conn vocab {:schema schema :base []})
    @conn))

(defn- side-state
  "A value for `rev`'s line (`side`) to be laid over: the store's as far as one here reaches
  the line — the side's own store where it stands on it, main's where the side left it — and
  where none does (the side left main before any store here was brought to a commit, or that
  commit is no longer kept), an empty one, over which the whole of the side's line is laid:
  what the transaction files state needs nothing else."
  [store name rev side inputs]
  (let [{:keys [tx] from :name} (branches/reach store (branches/sources store name) (ledger/commits-on-line rev) side)
        {:keys [db how]}        (when from (branches/state store (branches/connection store from) tx))]
    (if (and db (not= :as-of how)) db (blank inputs))))

(defn compare-sides
  "For each of `sides` ([{:rev commit :merge the merge commit, if it is made}]): do the line
  `target` and the order with that side's line first leave the same facts of the LLM layer?
  `db` is a value whose ledger begins `target` (this branch's store). -> [{:rev :merge
  :conflicts (`differing`: :here is `target`'s order)}], only the sides with conflicts."
  [store name db target sides {:keys [schema] :as inputs}]
  (let [ids   (mapv entry-id target)
        here  (delay (outcome db target inputs))
        found (memoize (fn [rev side order]
                         (differing schema @here (outcome (side-state store name rev side inputs) order inputs))))]
    (vec (for [{:keys [rev] :as s} sides
               :let [side  (ledger/line rev)
                     order (first-then side target)]
               ;; (one side has nothing the other lacks before it: the orders are one)
               :when (not= ids (mapv entry-id order))
               :let [conflicts (found rev side order)]
               :when (seq conflicts)]
           (assoc s :conflicts conflicts)))))

;; ----------------------------------------------------------------------- before a merge

(defn- inputs-of [{:keys [schema namespaces]}]
  {:schema     (or schema (read-json "graph" "schema.json"))
   :namespaces (or namespaces (read-json "namespaces.json"))})

(defn would-conflict
  "Before git merges: what a merge of `rev` and the git branch `name` (either into the
  other: the two orders are the same two) would conflict on. Nothing is written.
  -> [{:rev :conflicts}] (`compare-sides`), empty where there is nothing."
  [store name rev opts]
  (let [inputs (inputs-of opts)
        commit (git "rev-parse" "--verify" (str rev "^{commit}"))
        mine   (ledger/line name)
        ;; as a merge commit would bring them: the files of one commit by name
        target (into (vec mine) (sort-by :file (without (ledger/line commit) mine)))]
    (compare-sides store name (side-state store name name mine inputs) target [{:rev commit}] inputs)))

;; ------------------------------------------------------------------ along the line

(defn- parents-after
  "{commit [its parents]} for the commits of `rev` that `at` (nil: nothing) does not have."
  [at rev]
  (into {} (for [line (str/split-lines (apply git "rev-list" "--parents" rev (when at [(str "^" at)])))
                 :when (not (str/blank? line))
                 :let [[c & ps] (str/split line #" ")]]
             [c (vec ps)])))

(defn pending
  "What the merge commits of `rev`'s line after `at` conflict on: `db` is a store's value
  that stands at the commit `at` of the line, and `seen` the merge commits not to compare
  (those the branch's store has applied before). A store that stands nowhere yet (`at` nil)
  is being made from the history, which is taken as it is: nothing is compared.
  -> `compare-sides`'s answer, a side of a merge each, in the line's order."
  [store name db at rev seen inputs]
  (if (nil? at)
    []
    (let [commits (reverse (ledger/commits-on-line rev))
          todo    (rest (drop-while #(not= % at) commits))
          parents (parents-after at rev)
          sides   (for [c todo, :let [ps (parents c)], :when (and (next ps) (not (seen c))), p ps] {:rev p :merge c})]
      (if (seq sides)
        (compare-sides store name db (ledger/line rev) sides inputs)
        []))))

(defn- in-history? [a b] (zero? (:exit (sh/sh "git" "merge-base" "--is-ancestor" a b :dir (str nss/*root*)))))

(defn- temp-dir [] (.toFile (Files/createTempDirectory "wiki-store-at" (make-array FileAttribute 0))))

(defn- clean!
  "Remove the checkout made under `made`, whatever fails on the way."
  [made dir]
  (try (when (.exists (io/file dir ".git")) (layer/forget-checkout dir))
       (finally
         (run! io/delete-file (reverse (file-seq made)))
         (git "worktree" "prune"))))

(defn along!
  "Bring the store of git branch `name` to the head of its line (`rev`: the branch itself,
  if not given), as one writer: the graph's step of a merge, and of any commit.

  1. Where the store is on the line is found (wiki.graph.branches/reach); a branch with no
     store is given one there (`cut!`). A store with a step unfinished
     (wiki.graph.branches/unfinished: stopped between what a commit brought and its mark)
     stays as it is, and the step is done again from its last mark.
  2. Every merge commit still to be applied is compared first (`pending`), but for those
     the branch's store has applied before. With a conflict nothing is done:
     -> {:conflicts [...] :at (where the store stays)}. A store that stands nowhere yet is
     being made from the history: its merges are taken as git has them.
  3. A store that no longer begins the line — main was merged into the branch — is rewound
     (`rewind!`: the state it leaves is kept for the retention time).
  4. Each commit of the line after that is applied in order (`step`:
     wiki.graph.branches/bring-on!, in a checkout of it under `dir`) and marked. A commit of
     the branch's own from before main was last merged into it is not applied by itself: it
     has not what the store has, and what it brought comes with the merge.

  -> {:name :at (the commit it was found at) :rewound (what `rewind!` said, where it moved
      the store) :resumed? (a step was unfinished) :brought [commits] :passed n (not applied
      by themselves) :conflicts []}"
  ([store name] (along! store name {}))
  ([store name {:keys [rev dir step check?] :or {check? true step branches/bring-on!} :as opts}]
   (branches/locked
    store
    (fn []
      (let [rev     (or rev name)
            inputs  (inputs-of opts)
            _       (when-not (contains? (branches/live store) name) (branches/cut! store name {:rev rev}))
            target  (ledger/line rev)
            commits (vec (reverse (ledger/commits-on-line rev)))
            conn    (branches/connection store name)
            undone  (branches/unfinished conn commits target)
            found   (when-not undone (branches/reach store (branches/sources store name) (rseq commits) target))
            fresh?  (and (nil? (:commit (branches/at @conn))) (empty? (ledger/applied @conn)))
            _       (when-not (or undone found fresh?)
                      (fail "no store here reaches the line of " name ": its store is to be made by a replay"))
            at      (:commit (or undone found))
            base    (if found
                      (let [{:keys [db how]} (branches/state store (branches/connection store (:name found)) (:tx found))]
                        (when (= :as-of how)
                          (fail "the store's commit of " (short-id (:commit found)) " is no longer kept: the store of "
                                name " is to be made by a replay"))
                        db)
                      @conn)
            todo    (if at (vec (rest (drop-while #(not= % at) commits))) commits)
            seen    (set (map :commit (branches/marks @conn)))
            clash   (if check? (pending store name base at rev seen inputs) [])]
        (if (seq clash)
          {:name name :at at :conflicts clash :brought [] :passed 0}
          (let [rewound (when found (branches/rewind! store name {:rev rev}))
                made    (when-not dir (git "worktree" "prune") (temp-dir))
                dir     (or dir (io/file made "checkout"))
                done    (try
                          {:ok (branches/write!
                                store name
                                (fn [conn]
                                  (loop [todo todo, at at, brought [], passed 0]
                                    (if-let [c (first todo)]
                                      (if (or (nil? at) (in-history? at c))
                                        (do (step conn c (assoc inputs :dir dir))
                                            (recur (next todo) c (conj brought c) passed))
                                        (recur (next todo) at brought (inc passed)))
                                      (cond-> {:name name :at at :brought brought :passed passed :conflicts []}
                                        undone            (assoc :resumed? true)
                                        (:moved? rewound) (assoc :rewound rewound))))))}
                          (catch Throwable t {:error t}))]
            ;; (the checkout goes whatever happened, and what the step threw is what is thrown)
            (when made
              (try (clean! made dir)
                   (catch Throwable c
                     (if-let [^Throwable t (:error done)] (.addSuppressed t c) (throw c)))))
            (if-let [t (:error done)] (throw t) (:ok done)))))))))

;; --------------------------------------------------------------------------- the command

(defn- shown [v] (if (vector? v) (str "[[" (second v) "]]") (pr-str v)))

(defn- said-line [label values]
  (str "      " label ": "
       (if (seq values)
         (str/join ", " (for [{:keys [value file]} values] (str (shown value) (when file (str " (" file ")")))))
         "nothing")))

(defn report
  "The lines that say what `compare-sides` found, for a person: each conflict with what
  either order leaves and the file that stated it, and how it is settled."
  [name found]
  (concat
   (for [{:keys [rev merge conflicts]} found
         line (cons (str (count conflicts) " conflict(s) between " name " and " (short-id rev)
                         (when merge (str ", merged in " (short-id merge))) ":")
                    (for [{:keys [entity attribute kind here there]} conflicts
                          line [(str "  " (shown entity) " " attribute " — "
                                     (case kind
                                       :two-values "two values"
                                       :retraction "stated on one side, retracted or not stated on the other"))
                                (said-line "in the line's order (what applying it would leave)" here)
                                (said-line (str "with " (short-id rev) "'s files first") there)]]
                      line))]
     line)
   ["Settle each with a transaction file that states the attribute as it is to be (bin/wiki draft-graph-tx),"
    "committed after the merge: with it last, both orders agree. What the sources do not settle is the"
    "operator's: bin/wiki review add \"which is it?\" --about REF --kind contradiction --detail \"both values\"."]))

(defn command
  "wiki store bring | conflicts — see wiki.graph.store-command/cli-spec. -> the exit code."
  [store {:keys [sub pos]}]
  (let [name (or (branches/current-branch) (fail "no branch is checked out"))]
    (case sub
      "conflicts"
      (let [rev   (first pos)
            found (would-conflict store name rev {})]
        (if (seq found)
          (do (run! println (report name found)) 1)
          (do (println (str "merging " rev " and " name " leaves the same graph in either order: no conflict")) 0)))

      "bring"
      (let [{:keys [at conflicts rewound resumed? brought passed]} (along! store name)]
        (if (seq conflicts)
          (do (run! println (report name conflicts))
              (println (str "nothing was applied: the store of " name " stays at " (if at (short-id at) "its beginning")))
              1)
          (do (when resumed?
                (println (str "a step on the store of " name " had not ended: done again from "
                              (if at (short-id at) "the beginning"))))
              (when rewound
                (println (str "the store of " name " was put at " (short-id (:commit rewound)) " (" (:from rewound) "'s)"
                              (when-let [kept (:kept rewound)]
                                (str "; the state it left is kept as " (subs (str kept) 1))))))
              (println (str "the store of " name ": " (count brought) " commit(s) applied"
                            (when (pos? passed) (str ", " passed " of the branch's own from before the merge not by themselves"))
                            (when-let [c (peek brought)] (str "; now at " (short-id c)))))
              0))))))
