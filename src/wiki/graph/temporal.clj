(ns wiki.graph.temporal
  "The graph as it was (wiki page graph-store, \"Time travel\"): a store that keeps its
  history read as of a commit or a date, since one, an object's history, and a reference
  to a fact (wiki.graph.said) resolved.

  **A cut is a commit, not the clock.** Every transaction the ledger and the page-derived
  layer write names the commit it applied (:tx/commit); what is derived after it is that
  commit's too. As of a commit is after the last transaction of the latest commit of the
  store that is in that commit's history; a date is the last commit of the first-parent
  line made by then (the end of the day, UTC, for a day). Transactions dated by commit
  time can share a second, and Datahike's own clock is when the store was written, not
  when the history happened.

  **Only here.** The past is read on the JVM, from a store with history (Datahike's).
  Datascript keeps none, and what leaves the JVM — the browser's, node's, the Worker's
  and the native core's snapshot — is a present: they see the past only by asking the
  server. A reader is cut down as of then by the same token as now.

  **Which store.** `*store*`, a connection, where one is bound; else the store
  WIKI_GRAPH_STORE names (a directory of Datahike's file backend, history kept), which
  needs Datahike on the classpath (the :datahike alias). The store per branch
  (ticket:2f328988) is to take the place of the variable."
  (:require [clojure.data.json :as json]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.env :as env]
            [wiki.graph.core :as g]
            [wiki.graph.ledger :as ledger]
            [wiki.graph.said :as said]
            [wiki.namespaces :as nss]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

;; ----------------------------------------------------------------------- the store

(def ^:dynamic *store*
  "A connection to the store with history to read the past from, or nil (then
  WIKI_GRAPH_STORE)."
  nil)

(defn kept?
  "Is a store with history named here (bound, or WIKI_GRAPH_STORE)? Says nothing of
  whether it can be opened."
  []
  (boolean (or *store* (not-empty (env/get "WIKI_GRAPH_STORE")))))

(defn- open
  "The present value of the store in `dir`, read once: a store that is not there is
  refused, never made (the store is made, and caught up, by others: ticket:7d4565a9). A
  connection is opened for each read and let go at once (about a millisecond), so what
  another process has written since is seen; nothing here writes."
  [dir]
  (let [need   (fn [sym] (try (requiring-resolve sym)
                              (catch Exception _
                                (fail "WIKI_GRAPH_STORE names a store, and Datahike is not on the classpath "
                                      "(run with the :datahike alias)"))))
        exists (need 'datahike.api/database-exists?)
        path   (.getCanonicalPath (java.io.File. ^String dir))
        ;; (the file backend wants an id: one the path names, the same each time)
        config {:store {:backend :file :path path :id (java.util.UUID/nameUUIDFromBytes (.getBytes path "UTF-8"))}
                :keep-history? true :schema-flexibility :read}]
    (when-not (and (.isDirectory (java.io.File. path)) (exists config))
      (fail "WIKI_GRAPH_STORE names no store: there is none at " path))
    (let [conn ((need 'co.fwoar.moldable.db.datahike/connect) config
                (:ds (g/vocabulary (json/read-str (slurp (nss/file "graph" "schema.json"))))))]
      (try @conn (finally ((need 'co.fwoar.moldable.db.datahike/release) conn))))))

(defn present
  "The store's present value, refused where there is none or it keeps no history."
  []
  (let [dir (not-empty (env/get "WIKI_GRAPH_STORE"))
        db  (cond *store* @*store*
                  dir     (open dir)
                  :else   (fail "there is no store with history here: the graph is built from the files "
                                "(datascript), which hold only the present (WIKI_GRAPH_STORE names a Datahike store)"))]
    (when-not (d/history? db) (fail "the store keeps no history (made without :keep-history?)"))
    db))

;; ----------------------------------------------------------- commits and dates

(defn- git [& args]
  (let [{:keys [exit out]} (apply sh/sh "git" (concat args [:dir (str nss/*root*)]))]
    (when (zero? exit) (str/trim out))))

(defn- day? [s] (boolean (re-matches #"\d{4}-\d{2}-\d{2}" s)))
(defn- moment? [s] (boolean (re-matches #"\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(:\d{2})?.*" s)))

(defn commit-of-text
  "What a person wrote for a moment -> the commit it names: a revision git knows, a day
  (the last commit of HEAD's first-parent line made by its end, UTC) or a time; else a
  prefix of a commit the store names. nil where nothing fits."
  [db text]
  (let [text (str/trim (str text))]
    (cond
      (str/blank? text) nil
      (or (day? text) (moment? text))
      (let [before (if (day? text) (str text "T23:59:59Z") text)]
        (or (not-empty (git "rev-list" "-n1" "--first-parent" (str "--before=" before) "HEAD"))
            (fail "no commit of this branch was made by " text)))
      :else
      (or (git "rev-parse" "-q" "--verify" (str text "^{commit}"))
          (let [hits (when (>= (count text) 7) (said/matching (said/commits db) text))]
            (cond (next hits) (fail "the commit " text " is ambiguous: write more of it")
                  (seq hits)  (first hits)))))))

(defn cut
  "The transaction the store is as of `commit` after: {:tx :commit (the store's commit it
  stands at) :exact (that commit is the one asked)}, or nil where the store has nothing
  of the commit's history. A commit whose transactions are not together (applied again
  under a name it was given later) is as of its last. What a migration applied again of a
  file (wiki.graph.ledger/applied-again, and the refs it minted) is named by the commit that
  brought the file but is not of it in time: a cut passes over it, and it is of the step it
  was made in, as in a store made at once the file's statements are of their commit."
  [db commit]
  (let [again  (set (d/q '[:find [?t ...] :in $ ?l :where [?t :tx/label ?l]] db ledger/applied-again))
        cs     (vec (remove (fn [[t _]] (or (again t) (again (inc t)))) (said/commits db)))
        ;; each commit's transactions end before the next commit's first
        spans  (map (fn [[_ c] [next-t _]] [c (dec next-t)]) cs (conj (vec (rest cs)) [(inc (:max-tx db)) nil]))
        exact  (some (fn [[_ c]] (when (= c commit) c)) cs)
        within (or (when exact #{exact})
                   (some-> (git "rev-list" commit) str/split-lines set))
        at     (some (fn [[_ c]] (when (contains? within c) c)) (rseq cs))]
    (when at
      ;; (a commit whose transactions are not together ends at its last)
      {:tx (apply max (for [[c end] spans :when (= c at)] end)) :commit at :exact (= at commit)})))

(defn as-of
  "`db` (a present with history) as of what `text` names -> {:db :commit :asked :exact}."
  [db text]
  (let [commit (or (commit-of-text db text) (fail "neither git nor the store knows " text))
        found  (or (cut db commit) (fail "the store holds nothing as of " (subs commit 0 (min 8 (count commit)))))]
    {:db (d/as-of db (:tx found)) :commit (:commit found) :asked commit :exact (:exact found) :tx (:tx found)}))

(defn since
  "Only what was asserted after what `text` names, and still holds -> {:db :commit :asked}."
  [db text]
  (let [commit (or (commit-of-text db text) (fail "neither git nor the store knows " text))
        found  (cut db commit)]
    {:db (if found (d/since db (:tx found)) db) :commit (:commit found) :asked commit :exact (:exact found) :tx (:tx found)}))

(defn in-time
  "`db` (a present with history) as of one moment, since another, or both (a window: what
  was asserted after the one, as it was at the other) -> {:db :as-of :since}, each the
  answer of `as-of` and `since`; the moments are found in the present."
  [db {as-of-text :as-of since-text :since}]
  (let [then  (when as-of-text (as-of db as-of-text))
        after (when since-text (since db since-text))]
    {:db    (cond-> (or (:db then) db) (:tx after) (d/since (:tx after)))
     :as-of then
     :since after}))

;; ---------------------------------------------------------------------- history

(defn- describe-tx
  "What a transaction was, as the history shows it: its commit (its own, or the one it
  followed), file, source, label and when the commit was made."
  [db commits tx]
  (let [e (d/entity db tx)]
    (cond-> {:tx tx :commit (said/commit-of commits tx)}
      (:tx/source e)    (assoc :source (:tx/source e))
      (:tx/label e)     (assoc :label (:tx/label e))
      (:tx/file e)      (assoc :file (:tx/file e))
      (:tx/committed e) (assoc :committed (:tx/committed e)))))

(defn- name-in
  "A value named, its target's :node/ref found in the whole history (a target since removed
  keeps its name)."
  [db hist attr v]
  (if (= :db.type/ref (get-in (:schema db) [attr :db/valueType]))
    (or (said/named db attr v)
        (some->> (d/datoms hist :eavt v :node/ref) first :v (vector :node/ref)))
    v))

(defn history-of
  "What the graph has said of the object `ref`, from the first assertion: [{:attr :value
  (named) :asserted tx-description :retracted tx-description-or-nil :reference}], by
  attribute, value and time. nil where the store never held the object."
  [db ref]
  (let [hist (d/history db)
        e    (or (d/entid db [:node/ref ref])
                 (some-> (first (d/q '[:find ?e :in $ ?r :where [?e :node/ref ?r]] hist ref)) first))]
    (when e
      (let [cs (said/commits db)]
        (->> (for [[[a v] dts] (group-by (juxt :a :v) (d/datoms hist :eavt e))
                   :when (not= :node/ref a)
                   :let [named (name-in db hist a v)]
                                      ;; (in one transaction a retraction comes first: a value retracted and
                   ;; asserted again in one is two lives. The adapter writes neither.)
                   [add retract] (partition 2 2 [nil] (sort-by (juxt :tx :added) dts))
                   :when (:added add)
                   :let [asserted (describe-tx db cs (:tx add))]]
               {:attr a :value named
                :asserted asserted
                :retracted (when retract (describe-tx db cs (:tx retract)))
                :reference (when (and (:commit asserted) (some? named))
                             (said/write {:commit (:commit asserted) :attr a :ref ref :value named}))})
             ;; by attribute, then as they were asserted
             (sort-by (fn [{:keys [attr asserted]}] [(str attr) (:tx asserted)]))
             vec)))))

(defn resolve-said
  "A reference to a fact resolved in a store with history -> {:reference :ref :attr :value
  :asserted :retracted (nil while it holds) :held}, or nil where that commit asserted no
  such fact."
  [db reference]
  (let [r    (or (said/parse reference) (fail "not a reference to a fact: " reference))
        hits (said/matching (said/commits db) (:commit r))
        _    (when (next hits) (fail "the commit " (:commit r) " is ambiguous here: write it in full"))
        want (said/value-of db r)]
    (when (seq hits)
      (some (fn [{:keys [attr value asserted] :as row}]
              (when (and (= attr (:attr r)) (= value want) (hits (:commit asserted)))
                (assoc (select-keys row [:attr :value :asserted :retracted :reference])
                       :ref (:ref r) :held (nil? (:retracted row)))))
            (history-of db (:ref r))))))

;; ------------------------------------------------------------ for the components

(defn- moment
  "When a transaction was, as a reader may be shown it: with the whole graph, its commit,
  file (or source and label) and day; else its commit alone — a reader of part of the
  graph is shown no transaction's description now (wiki.share's cut keeps none), and the
  commit, which names the fact for good and the moment to read as of, says nothing of
  what else was written."
  [{:keys [commit file source label committed]} whole?]
  (str/join " " (remove str/blank? (cons (some-> commit (subs 0 (min 8 (count commit))))
                                         (when whole?
                                           [(or file (str/join " " (remove nil? [source label])))
                                            (some-> committed (subs 0 (min 10 (count committed))))])))))

(defn sensitive
  "The attributes general views leave out: those the store's attribute entities mark
  (:attr/sensitive), and those graph/schema.json does (:graph/sensitive)."
  [db]
  (into (set (map first (d/q '[:find ?a :where [?s :attr/ident ?a] [?s :attr/sensitive true]] db)))
        (for [[a spec] (try (json/read-str (slurp (nss/file "graph" "schema.json"))) (catch Exception _ {}))
              :when (true? (get spec ":graph/sensitive"))]
          (keyword (subs a 1)))))

(defn history-view
  "What the :history capability gives (co.fwoar.moldable.ui): of `x` — a ref, or a
  reference to a fact — what the store has said, under a reader's authority: `may-read?`
  (an object it may not read is not shown, nor a value that is one) and `whole?` (may it
  read the whole graph: else a transaction is shown by its commit alone). Sensitive
  attributes are left out. {\"empty\" why} without a store with history, or for text that
  is not a reference."
  ([x may-read?] (history-view x may-read? false))
  ([x may-read? whole?]
   (let [db (try (present) (catch clojure.lang.ExceptionInfo e e))]
     (if (instance? Exception db)
       {"empty" (ex-message db)}
       (let [one   (said/parse x)
             ref   (if one (:ref one) x)
             hide  (sensitive db)
             seen? (fn [{:keys [attr value]}]
                     (and (not (hide attr)) (or (not (vector? value)) (may-read? (second value)))))
             rows  (try (when (may-read? ref)
                          (if one
                            (some-> (resolve-said db x) vector)
                            (history-of db ref)))
                        (catch clojure.lang.ExceptionInfo e e))]
         (cond
           (instance? Exception rows) {"empty" (ex-message rows)}
           (and (str/starts-with? (str/trim (str x)) said/prefix) (not one)) {"empty" (str "not a reference to a fact: " x)}
           (and one (empty? (filter seen? rows))) {"empty" (str "the store has no such fact: " x)}
           :else
           {"of"   (if one (str ref " " (:attr one)) ref)
            "rows" (vec (for [{:keys [attr value asserted retracted reference] :as row} rows :when (seen? row)]
                          {"attr" (str attr) "value" (said/shown value)
                           "from" (moment asserted whole?)
                           "until" (some-> retracted (moment whole?))
                           "reference" reference}))}))))))
