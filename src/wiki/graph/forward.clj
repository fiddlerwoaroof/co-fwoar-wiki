(ns wiki.graph.forward
  "A branch's store brought to a commit by the replay (wiki page graph-store, \"A store from
  git\"; ticket:7d4565a9, facts#34ac88ed, facts#07747290).

  **Made by replay, brought on by replay.** A clone with no store — a fresh clone, a
  worktree's first, the deployed container's volume when it is new — makes one: the
  branch's store begins empty and its line is replayed from the graph's origin
  (wiki.graph.replay). A store the clone has is brought on the same way, from the commit
  after the one it was last brought to: a fast-forward. Every commit brought in is marked
  (wiki.graph.branches/mark-on!), in the commit's name and with its date, so a store made
  in one run and a store made to A and brought on to B are the same store — the same
  datoms under the same entity and transaction numbers, with the same dates
  (wiki.graph.replay/fingerprint), which is what lets a client's copy outlive the server's
  absences (facts#cb1182d3). Nothing is dated by the clock.

  **When it is not a fast-forward.** A store goes on only where the commits it marked are
  how the branch's line begins. Where they are not — the line was rewritten, the store is of
  another history (a volume from another clone), or main was merged into the branch and its
  commits now go before the branch's own — the store is retired (kept for the retention
  time) and cut again where another store here reaches the line, or begins empty and is
  replayed from the origin. For a branch other than main, main's store is first brought to
  the last of main's commits on the branch's line, so that the branch's is cut there and
  only its own commits are replayed: that is how the deployed container's `agent` branch
  goes on after each merge of main.

  **A step stopped before its mark** (a process killed in the middle of a commit) is undone:
  the store is put back at its last mark (wiki.graph.branches/back-to-mark!) and the commit
  brought in again whole, since applying only what is lacking would number things otherwise
  than a replay of the whole line.

  Loaded only where Datahike is (the alias :datahike)."
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [taoensso.timbre :as log]
            [wiki.graph.branches :as branches]
            [wiki.graph.replay :as replay]
            [wiki.namespaces :as nss]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- git [& args]
  (let [{:keys [exit out err]} (apply sh/sh "git" (concat args [:dir (str nss/*root*)]))]
    (when-not (zero? exit) (fail "git " (first args) ": " (str/trim err)))
    (str/trim out)))

(defn- commit-of [rev]
  (let [{:keys [exit out]} (sh/sh "git" "rev-parse" "-q" "--verify" (str rev "^{commit}") :dir (str nss/*root*))]
    (when-not (zero? exit) (fail rev " names no commit"))
    (str/trim out)))

(defn- main-name [] (branches/main-name))

(defn- short-id [x] (subs (str x) 0 (min 8 (count (str x)))))

;; --------------------------------------------------------------------- where it is

(defn damaged
  "The attributes of the store value `db` that hold what it cannot read or carry over: a
  reference attribute holding a value no entity is (what a transaction wrote before the
  store was told the attribute is a reference: a temporary id kept as a string), and an
  attribute it does not declare holding a collection (a list of lookup refs kept as a
  literal, which an older program wrote: wiki.graph.core/holdable leaves them out now; Datahike
  can neither find nor retract one, so no migration can declare the attribute). Such a
  store is `standing`'s :off, :damaged, and is put back or made again."
  [db]
  (let [schema (:schema db)]
    (vec (concat
          (for [[a spec] (sort-by (comp str key) schema)
                :when (= :db.type/ref (:db/valueType spec))
                :when (some #(not (integer? (:v %))) (d/datoms db :aevt a))]
            a)
          (sort-by str (set (for [dt (d/datoms db :eavt)
                                  :let [a (:a dt)]
                                  :when (and (keyword? a) (not (contains? schema a)) (coll? (:v dt)))]
                              a)))))))

(defn standing
  "Where the store value `db` is on `line` (wiki.graph.replay/line-of):
  {:state :empty}        nothing of the line is in it
  {:state :unfinished}   something was transacted after its last mark
  {:state :same}         it is at the line's last commit
  {:state :behind :at :next}  it is at :at, and :next is the commit to bring in next
  {:state :ahead}        the line is how its marks begin (an older commit is asked for)
  {:state :off :kind :why}  it cannot go on by the replay: what it marked is not how the
                         line begins (:kind :rewritten, :other-history), or a mark was not
                         written by the replay — without a generation, or dated otherwise
                         than the line dates its commit (:kind :not-replayed: a store
                         brought along by the clock), or it holds a reference that is
                         none (:kind :damaged: `damaged`)"
  [db line]
  (let [ms      (branches/marks db)
        marks   (mapv :commit ms)
        commits (mapv :commit line)
        dates   (into {} (map (juxt :commit :date)) line)
        n       (min (count marks) (count commits))
        ;; (a scan of the whole store: made only where it is asked)
        hurt    (delay (damaged db))]
    (cond
      (and (empty? marks) (empty? (d/q '[:find ?t :where [?t :tx/source]] db))) {:state :empty}
      (not (:exact? (branches/at db)))                                           {:state :unfinished}
      (not= (subvec marks 0 n) (subvec commits 0 n))
      (if (some (set commits) marks)
        {:state :off :kind :rewritten
         :why "what it was brought along is not how the line begins (the line was rewritten, or main was merged in)"}
        {:state :off :kind :other-history :why "it was brought along another history"})
      (some #(or (nil? (:generation %)) (and (:date %) (not= (:date %) (dates (:commit %))))) (take n ms))
      {:state :off :kind :not-replayed :why "it was brought along otherwise than by the replay"}
      (seq @hurt)
      {:state :off :kind :damaged
       :why (str "it holds values of " (str/join ", " @hurt) " that it cannot read or carry over "
                 "(transacted before the store was told they are references, or lists held as literals)")}
      (= (count marks) (count commits)) {:state :same}
      (> (count marks) (count commits)) {:state :ahead}
      :else {:state :behind :at (peek marks) :next (commits (count marks))})))

;; -------------------------------------------------------------------- bringing on

(defn- replay-onto!
  "Replay `to`'s line from `from` onto the store of `name`, as its one writer, marking each
  commit with its generation."
  [store name from to {:keys [progress check?]}]
  (branches/write! store name
                   (fn [conn]
                     (replay/replay! conn (cond-> {:from from :to to :check? check?
                                                   :after (fn [conn commit gen] (branches/mark-on! conn commit gen))}
                                            progress (assoc :progress progress))))))

(declare forward!)

(defn- through-main!
  "For a branch other than main: main's store brought to the last of main's commits on the
  branch's `line`, so that the branch's can be cut there. -> forward!'s report, or nil."
  [store name line opts]
  (when-let [main (and (not= name (main-name)) (branches/main-ref))]
    (let [mains (set (str/split-lines (git "rev-list" "--first-parent" main)))]
      (when-let [last-main (last (filter mains (map :commit line)))]
        (forward! store (main-name) (assoc opts :rev last-main :tidy? false))))))

(defn- attempt
  "`f`'s answer, or nil where it fails as the wiki says (a store's commit no longer kept, no
  store reaching the line): the next way is then tried."
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (when-not (:wiki/error (ex-data e)) (throw e)) nil)))

(defn forward!
  "Bring the store of git branch `name` to `rev` (the branch itself, if not given) by the
  replay, making it where there is none (see the namespace), as the store's one writer from
  where it is found to the end (wiki.graph.branches/locked): two processes bringing one
  store on do it one after the other, the second finding what the first did. `progress` is
  called with each commit's report, `check?` compares the store at the end with what the
  commit's files say; with `tidy?` false the store is not tidied after.
  -> {:name :to :state (where it was found: `standing`'s, :none where it had no store)
      :rewound (what wiki.graph.branches/rewind! said, where it put the store back)
      :cut (what wiki.graph.branches/cut! said, where it was cut) :undone (the key the
      unfinished state is kept under) :retired (the key the store left is kept under)
      :main (main's own report, where it was brought first) :replay (the replay's report)
      :brought [commits replayed]
      :tidy (wiki.graph.branches/tidy!'s report: what was retired and collected after)}"
  ([store name] (forward! store name {}))
  ([store name {:keys [rev progress] :as opts}]
   (branches/locked
    store
    (fn []
      (let [to      (commit-of (or rev name))
            line    (replay/line-of to)
            _       (when (empty? line) (fail "there is no graph on the line of " (or rev name)))
            found   (fn [] (standing @(branches/connection store name) line))
            out     (atom {:name name :to to})
            main!   (fn [] (when-let [m (through-main! store name line opts)] (swap! out assoc :main m)))
            ok?     (fn [st] (not (#{:off :unfinished} (:state st))))
            cut     (fn [o] (let [c (or (attempt #(branches/cut! store name (assoc o :rev to)))
                                        ;; (a state it was to be cut from is no longer kept: replayed)
                                        (branches/cut! store name (assoc o :rev to :empty? true)))]
                              (swap! out assoc :cut c)
                              (when-let [r (:retired c)] (swap! out update :retired #(or % r)))
                              (found)))
            ;; (where it is, a store made or put back where it can go on from)
            st      (if-not (contains? (branches/live store) name)
                      (do (main!)
                          (swap! out assoc :state :none)
                          (cut {}))
                      (let [st (found)]
                        (swap! out assoc :state (:state st))
                        (if (= :unfinished (:state st))
                          (do (swap! out assoc :undone (branches/back-to-mark! store name)) (found))
                          st)))
            st      (if (ok? st)
                      st
                      (or
                       ;; a branch: put back where its line still begins (its own store, or
                       ;; another's at the merge base: facts#bdffa494); never main's, which
                       ;; replays its own commits (facts#56b4306a)
                       (when (and (not= name (main-name)) (not= :not-replayed (:kind st)))
                         (when-let [r (attempt #(branches/rewind! store name {:rev to}))]
                           (when (:moved? r)
                             (swap! out assoc :rewound r :retired (:kept r))
                             (let [st (found)] (when (ok? st) st)))))
                       (do (main!)
                           (let [st (cut {:again? true})]
                             (if (ok? st)
                               st
                               ;; (cut from a store not brought along this line by the replay)
                               (cut {:again? true :empty? true}))))))
            brought (atom [])
            opts    (assoc opts :progress (fn [r] (swap! brought conj (:commit r)) (when progress (progress r))))]
        (cond-> (case (:state st)
                  (:same :ahead) @out
                  :empty         (assoc @out :replay (replay-onto! store name (:commit (first line)) to opts))
                  :behind        (assoc @out :replay (replay-onto! store name (:next st) to opts))
                  (fail "the store of " name " cannot be brought to " (short-id to) ": " (:why st (clojure.core/name (:state st)))))
          true (assoc :brought @brought)
          ;; (when the write is done: the stores of branches that are gone retired, and what
          ;; is due collected, facts#9699d1e5)
          (:tidy? opts true) (assoc :tidy (branches/tidy! store))))))))

;; --------------------------------------------------------------------------- the command

(defn- said [{:keys [name to state rewound cut undone retired main replay tidy]}]
  (when main (said main))
  (doseq [{n :name kept :kept} (:swept tidy)]
    (println (str "the store of " n " (its git branch is gone) is retired as " (subs (str kept) 1))))
  (when-let [{:keys [removed]} (:collected tidy)]
    (println (str (count removed) " retired branch(es) past their time removed")))
  (when-let [e (:error tidy)] (println (str "warning: the store was written, but tidying it failed: " e)))
  (when undone (println (str "the store of " name " was put back at its last mark; what a step left is kept as " (subs (str undone) 1))))
  (when retired (println (str "the store of " name " could not go on (" (clojure.core/name state) "): kept as " (subs (str retired) 1))))
  (when rewound
    (println (str "the store of " name " was put back at " (short-id (:commit rewound)) " (" (:from rewound) "'s)")))
  (when cut
    (println (if (:from cut)
               (str "the store of " name " begins at " (short-id (:commit cut)) ", cut from " (:from cut) "'s")
               (str "the store of " name " begins empty: replayed from the origin"))))
  (if replay
    (println (str name ": replayed " (:commits replay) " commits (" (short-id (:from replay)) ".." (short-id (:to replay)) "), "
                  (:derived replay) " derived, " (:applied replay) " entries of graph/llm, in "
                  (format "%.1f" (/ (:ms replay) 1000.0)) " s"))
    (println (str name ": at " (short-id to) " already")))
  (doseq [{:keys [commit error]} (:failed replay)]
    (println (str "  not derived at " (short-id commit) ": " error)))
  (when-let [{:keys [missing extra error]} (:drift replay)]
    (println (if error
               (str "against the files: they cannot be derived: " error)
               (str "against the files: " missing " facts missing, " extra " extra")))))

(defn command
  "wiki store forward — see wiki.graph.store-command/cli-spec. -> exit code."
  [{:keys [opts]}]
  (let [name  (or (opts "--branch") (branches/current-branch) (fail "no branch is checked out: name one with --branch"))
        store (log/with-min-level :warn (branches/open {:create? true}))]
    (try
      (let [report (log/with-min-level :warn
                     (forward! store name {:rev      (opts "--to")
                                           :check?   (opts "--check")
                                           :progress (fn [{:keys [commit ms error] :as r}]
                                                       (when-not (opts "--quiet")
                                                         (println (str (short-id commit) " " ms " ms"
                                                                       (if error (str " not derived: " error)
                                                                           (str " +" (:asserted r 0) " -" (:retracted r 0)
                                                                                " llm " (:applied r)))))))}))]
        (said report)
        (let [{:keys [missing extra error]} (:drift (:replay report))]
          (if (or error (pos? (or missing 0)) (pos? (or extra 0))) 1 0)))
      (finally (log/with-min-level :warn (branches/close store))))))
