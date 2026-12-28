(ns wiki.graph.branches
  "A store per branch: which Datahike store a checkout reads, how a branch's begins, what is
  read when the checkout is not where its store is, and how long a store nobody reads is
  kept (wiki page graph-store, \"A store per branch\").

  **One store for a clone, a branch of it for each git branch.** The store is a directory
  under the repository's own .git (the one all its worktrees share), named by its id; a git
  branch `x` reads the store's branch `b/x`. Nothing of it is in git.

  **A mark** ties a git commit to the store: when a store has been brought to a commit, one
  transaction says so (:tx/commit) and names the store's commit it was written over
  (:tx/store-commit). The state at a git commit is the state its mark left; the store's
  commit of it is found from the next mark, a few steps back. A branch is cut there
  (Datahike's branch!: nothing is copied), so it begins with the history up to where it left.

  **Reading** never writes. The value is the store's at the newest commit of the checkout's
  line that the store has marked — its head, or an older commit when the checkout is behind
  its store — and the rest of the checkout is laid over it (wiki.graph.overlay).

  **One writer at a time.** A connection keeps its branch's head in memory, so two processes
  writing one branch would each drop what the other wrote. Whatever changes the store —
  bringing a branch along, marking, cutting, retiring, collecting — takes the store's lock
  file and reads the store again from the disk under it (`write!` for what applies commits).
  A reading reads it again too. Nothing is to transact through `connection` outside `write!`.

  **Nothing is deleted at once.** A branch whose git branch is gone is kept under
  `retired/<date>/<name>`, and its commits with it; `collect!` removes what was retired more
  than the retention time ago and the commits older than that.

  **A store is rewound, never merged.** When a branch's line no longer begins with what its
  store applied (main was merged into the branch: main's files go before its own), the store
  is put back where the line still begins (`rewind!`) and brought along from there
  (wiki.graph.merge). The state it leaves is kept as a retired branch is. Main's store is
  only ever added to.

  **What a client holds** is named by the store's id and a commit of it (`identity`);
  `copy-standing` says whether a copy so named can be brought along or must be fetched again.

  Loaded only where Datahike is (the alias :datahike)."
  (:refer-clojure :exclude [identity])
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.db.datahike-versions :as dv]
            [taoensso.timbre :as log]
            [wiki.log :as wlog]
            [wiki.env :as env]
            [wiki.graph.core :as g]
            [wiki.graph.layer :as layer]
            [wiki.graph.ledger :as ledger]
            [wiki.graph.migrate :as migrate]
            [wiki.graph.overlay :as overlay]
            [wiki.graph.pipeline :as pipeline]
            [wiki.namespaces :as nss])
  (:import (java.io File RandomAccessFile)
           (java.nio.file CopyOption Files StandardCopyOption)
           (java.time Instant LocalDate ZoneOffset)
           (java.util Date UUID)))

(def retention-days
  "How long a retired branch and old commits are kept: clients refer to them by id."
  90)

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- git [& args]
  (let [{:keys [exit out err]} (apply sh/sh "git" "-c" "core.quotepath=false" (concat args [:dir (str nss/*root*)]))]
    (when-not (zero? exit) (fail "git " (first args) ": " (str/trim err)))
    (str/trim out)))

(defn- read-json [& path] (json/read-str (slurp (apply nss/file path))))

;; ------------------------------------------------------------------------ where it is

(defn place
  "The directory the clone's stores are in: WIKI_STORE, or `wiki-store` in the repository's
  own .git, which its worktrees share."
  ^File []
  (if-let [given (env/get "WIKI_STORE")]
    (io/file given)
    (let [common (io/file (git "rev-parse" "--git-common-dir"))]
      (io/file (if (.isAbsolute common) common (io/file (str nss/*root*) (str common))) "wiki-store"))))

(defn- ids
  "The ids of the stores there."
  []
  (vec (for [^File f (sort (or (.listFiles (place)) []))
             :let [id (try (UUID/fromString (.getName f)) (catch Exception _ nil))]
             :when (and id (.isDirectory f))]
         id)))

(def ^:private writing "Held by the thread of this process that changes a store." (Object.))
;; (Of a store, not of the one in hand: a process works on one clone's store, and a thread
;; that holds one store's lock and asks for another's would be let through.)
(def ^:private ^:dynamic *held* "Does this thread hold the store's lock?" false)

(defn- with-lock*
  "One writer of a store at a time, among the threads and processes of this machine: the
  lock file in the stores' directory."
  [^File place f]
  (if *held*
    (f)
    (locking writing
      (.mkdirs place)
      (with-open [file (RandomAccessFile. (io/file place "lock") "rw")
                  _    (.lock (.getChannel file))]
        (binding [*held* true] (f))))))

(defn- refresh!
  "Read the store again from the disk (another process may have written), unless this
  thread is writing it."
  [store]
  (when-not *held* (locking writing (dv/refresh! store)))
  store)

(defmacro ^:private with-lock
  "With the store's lock held and the store read again."
  [store & body]
  `(let [store# ~store
         outer# (not *held*)]
     (with-lock* (:place store#) (fn [] (when outer# (dv/refresh! store#)) ~@body))))

(defn open
  "This clone's store: a handle, or nil where there is none. With `create?` one is made
  under a new id (with the lock held: two processes do not make two). `schema` is
  graph/schema.json as read (this checkout's, if not given). Close it (`close`)."
  ([] (open {}))
  ([{:keys [create? schema]}]
   (let [place (place)
         open* (fn []
                 (let [found (ids)
                       _     (when (next found)
                               (fail "more than one store in " place " (" (str/join ", " found) "): remove all but one"))
                       id    (or (first found) (when create? (UUID/randomUUID)))]
                   (when id
                     (some-> (dv/open {:path (io/file place (str id)) :id id :create? create?
                                       :schema (:ds (g/vocabulary (or schema (read-json "graph" "schema.json"))))})
                             (assoc :place place)))))]
     (if create? (with-lock* place open*) (open*)))))

(defn close [store] (dv/close store))

;; ---------------------------------------------------------------------------- names

(defn- live-key [name] (keyword (str "b/" name)))
(defn- text [k] (subs (str k) 1))

(defn live
  "The git branches that have a store: their names."
  [store]
  (set (for [k (dv/branches store) :let [s (text k)] :when (str/starts-with? s "b/")] (subs s 2))))

(defn retired
  "The branches kept after their git branch went: [{:key :name :on LocalDate :until LocalDate}],
  oldest first. :until is the last day it is kept: retired at any hour of :on, it has then
  been kept the retention time at the least."
  [store]
  (->> (for [k (dv/branches store)
             :let [[_ date name] (re-matches #"retired/(\d{4}-\d\d-\d\d)/(.+)" (text k))]
             :when date
             :let [on (LocalDate/parse date)]]
         {:key k :name name :on on :until (.plusDays on retention-days)})
       (sort-by (juxt :on :name))
       vec))

(defn connection
  "The connection to the store of git branch `name`, or nil where it has none: to read from
  (deref it for the value). Ask again after anything was written; write only in `write!`."
  [store name]
  (dv/connect store (live-key name)))

(defn main-name "The name of the main branch." [] (or (env/get "WIKI_MAIN_BRANCH") "main"))

(defn current-branch
  "The git branch checked out, or nil (a commit is)."
  []
  (let [{:keys [exit out]} (sh/sh "git" "symbolic-ref" "-q" "--short" "HEAD" :dir (str nss/*root*))]
    (when (zero? exit) (str/trim out))))

;; ---------------------------------------------------------------------------- marks

(defn mark-on!
  "Say, through `conn`, that its store has been brought to git commit `commit`: one
  transaction, which names the store's commit it is written over. To be called by whatever
  applies a commit, when all of it is applied — inside `write!` only. `generation` is the
  replay's for the commit (wiki.graph.replay/generation), what a client's copy is checked
  against."
  ([conn commit] (mark-on! conn commit nil))
  ([conn commit generation]
   (d/transact! conn [(cond-> {:db/id "datomic.tx" :tx/source "store" :tx/label "at commit"
                               ;; (of the value: `conn` may be one that dates what it writes, wiki.graph.replay)
                               :tx/commit commit :tx/store-commit (str (dv/commit-id @conn))}
                        generation (assoc :tx/generation generation))])
   commit))

(defn marks
  "The marks a value holds: [{:tx :commit :over :generation :date}], oldest first
  (:generation nil on a mark written without one; :date where the engine keeps time)."
  [db]
  (let [gens  (into {} (d/q '[:find ?t ?g :where [?t :tx/store-commit] [?t :tx/generation ?g]] db))
        dates (into {} (d/q '[:find ?t ?w :where [?t :tx/store-commit] [?t :db/txInstant ?w]] db))]
    (->> (d/q '[:find ?t ?c ?o :where [?t :tx/store-commit ?o] [?t :tx/commit ?c]] db)
         (sort-by first)
         (mapv (fn [[t c o]] {:tx t :commit c :over (UUID/fromString o) :generation (gens t) :date (dates t)})))))

(defn at
  "Where a value is: the last git commit it was brought to (nil: none), and whether it is
  exactly there (nothing was transacted since). {:commit :tx :exact?}"
  [db]
  (let [{:keys [tx commit]} (peek (marks db))]
    {:commit commit :tx tx :exact? (= tx (:max-tx db))}))

(defn- store-commit
  "The store's commit that the mark `tx` of the connection's history left, or nil when it is
  no longer kept."
  [store conn tx]
  (let [db @conn]
    (if (= tx (:max-tx db))
      (dv/commit-id conn)
      ;; the nearest commit known after it: what the next mark was written over
      (let [from (or (some (fn [m] (when (> (:tx m) tx) (:over m))) (marks db)) (dv/commit-id conn))]
        (dv/commit-of-tx store from tx)))))

(defn state
  "The value of the connection's history as the mark `tx` left it: {:db :how :head | :commit |
  :as-of, :store-commit}. :as-of is read from the head's history, the commit being collected:
  nothing can be laid over it."
  [store conn tx]
  (let [db @conn]
    (if (= tx (:max-tx db))
      {:db db :how :head :store-commit (dv/commit-id conn)}
      (if-let [id (store-commit store conn tx)]
        {:db (dv/at store id) :how :commit :store-commit id}
        {:db (dv/as-of db tx) :how :as-of}))))

;; ------------------------------------------------------------------------- a new branch

(defn sources
  "The names of the stores to look in for a commit of `branch`'s line: its own, main's, the
  others'."
  [store branch]
  (let [have (live store)]
    (distinct (concat (filter have [branch (main-name)]) (sort have)))))

(defn reach
  "The newest commit of `commits` (newest first) that a store of `names` has marked and
  whose state there is how `line` begins: {:name :commit :tx}, or nil. A mark alone does not
  serve: a branch's own store, after main was merged into the branch, has marked commits
  that are on the line while what it applied is no longer the line's order."
  [store names commits line]
  (let [found   (vec (for [name names
                           :let [db @(connection store name)]]
                       [name (into {} (map (juxt :commit :tx)) (marks db)) (ledger/applied db)]))
        begins? (fn [done tx]
                  (contains? #{:current :behind}
                             (:state (ledger/standing (filterv #(<= (:tx %) tx) done) line))))]
    (some (fn [c] (some (fn [[name by done]]
                          (when-let [tx (by c)] (when (begins? done tx) {:name name :commit c :tx tx})))
                        found))
          commits)))

(declare retire*)
(defn- today [] (LocalDate/now ZoneOffset/UTC))

(defn cut!
  "Make the store of git branch `name`, beginning at the newest commit of its line (`rev`:
  the branch itself, if not given) that a store here has been brought to and whose state
  there is how the line begins — with that store's history up to there. Where none reaches
  the line it begins empty, to be filled by a replay from the beginning. A branch that has a
  store already is an error, unless `again?`: its store is then retired (kept, as a deleted
  branch's is) and made again — for one that can no longer be brought along.
  -> {:name :from (the store it was cut from) :commit :store-commit :retired (the key the
  old one is kept under)}"
  ([store name] (cut! store name {}))
  ([store name {:keys [rev again? empty?]}]
   (with-lock store
     (let [has? (contains? (live store) name)
           _    (when (and has? (not again?)) (fail "the branch " name " has a store already"))
           rev  (or rev name)
           ;; (made again, it is not cut from the store it replaces; and that one is retired
           ;; only when it is known where the new one begins)
           ;; (main's store derives and replays its own commits, never begins at a state
           ;; another store holds: facts#56b4306a; a branch's begins at the merge base,
           ;; where it left main: facts#bdffa494)
           empty? (or empty? (= name (main-name)))
           {:keys [commit tx] from :name} (when-not empty?
                                            (reach store (remove #{name} (sources store name))
                                                   (ledger/commits-on-line rev) (ledger/line rev)))
           id   (when from
                  (or (store-commit store (connection store from) tx)
                      (fail "the store's commit of " (subs commit 0 8) " is no longer kept (it is older than "
                            retention-days " days): the store of " name " is to be made by a replay")))
           old  (when has? (retire* store name (today)))]
       (dv/branch! store id (live-key name))
       (cond-> {:name name :from from :commit commit :store-commit id}
         old (assoc :retired old))))))

;; -------------------------------------------------------------------------- retention

(defn- retire* [store name ^LocalDate on]
  (when-not ((live store) name) (fail "the branch " name " has no store"))
  (let [have (set (map text (dv/branches store)))
        base (str "retired/" on "/" name)
        kept (keyword (first (remove have (cons base (map #(str base "." %) (iterate inc 2))))))]
    (dv/branch! store (live-key name) kept)
    (dv/delete-branch! store (live-key name))
    kept))

(defn retire!
  "Take the store of git branch `name` out of use and keep it: it is the branch
  `retired/<today>/<name>` from now on, with its head, until `collect!` finds it older than
  the retention time. A process that goes on to write it is refused: it has no store.
  -> the key it is kept under."
  ([store name] (retire! store name (today)))
  ([store name ^LocalDate on] (with-lock store (retire* store name on))))

(defn back-to-mark!
  "Put the store of git branch `name` back at its last mark, where something was transacted
  after it (a step stopped before its mark: wiki.graph.forward), so that the commit is
  brought in again whole; the state it leaves is kept, retired, as a deleted branch's is. A
  store with no mark begins empty again. nil where the head is the mark; else the key the
  state left is kept under."
  [store name]
  (with-lock store
    (let [conn (or (connection store name) (fail "the branch " name " has no store"))
          db   @conn
          {:keys [tx exact?]} (at db)]
      (when (and (not exact?) (or tx (seq (d/q '[:find ?t :where [?t :tx/source]] db))))
        (let [id (when tx
                   (or (store-commit store conn tx)
                       (fail "the store's commit of the last mark of " name " is no longer kept")))
              kept (retire* store name (today))]
          (dv/branch! store id (live-key name))
          kept)))))

(defn main-ref
  "Main's branch here: the local one, or origin's where there is none (the deployed
  container has only that). nil where neither is."
  []
  (some #(when (zero? (:exit (sh/sh "git" "rev-parse" "-q" "--verify" % :dir (str nss/*root*)))) %)
        [(str "refs/heads/" (main-name)) (str "refs/remotes/origin/" (main-name))]))

(defn- git-branches
  "The git branches whose stores are live: the local ones, and main where only origin has it."
  []
  (cond-> (set (remove str/blank? (str/split-lines (git "for-each-ref" "--format=%(refname:short)" "refs/heads"))))
    (main-ref) (conj (main-name))))

(defn gone
  "The stores whose git branch is no longer there: their names."
  [store]
  (vec (sort (remove (git-branches) (live store)))))

(defn sweep!
  "Retire the store of every git branch that is gone. -> [{:name :kept}]"
  [store]
  (with-lock store
    (mapv (fn [name] {:name name :kept (retire* store name (today))}) (gone store))))

(defn due
  "The retired branches whose time is over on `day` (today): those kept through their last
  day."
  ([store] (due store (today)))
  ([store ^LocalDate day] (filterv #(.isAfter day ^LocalDate (:until %)) (retired store))))

(defn- cutoff-file ^File [store] (io/file (:place store) (str (:id store) ".collected")))

(defn last-cutoff
  "The date the store's garbage was last collected up to, or nil: it never was (there is no
  record, and so no guard: the first collection is taken to be the first). A record that
  cannot be read is an error naming it: what it said decides whether a collection is safe."
  ^Date [store]
  (let [f (cutoff-file store)]
    (when (.exists f)
      (try (Date/from (Instant/parse (str/trim (slurp f))))
           (catch Exception _
             (fail f " does not say up to when the store's garbage was collected (it is empty or damaged): "
                   "write the date of the last collection into it (as 2026-09-12T00:00:00Z), or, if the store "
                   "was never collected, remove it"))))))

(defn- record-cutoff!
  "Written whole or not at all: beside it, then moved over it."
  [store ^Date before]
  (let [f   (cutoff-file store)
        tmp (io/file (.getParentFile f) (str (.getName f) ".new"))]
    (spit tmp (str (.toInstant before) "\n"))
    (Files/move (.toPath tmp) (.toPath f)
                (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))))

(defn collect!
  "Remove what the retention time no longer keeps: the retired branches that are due on
  `day` (today), and then what no branch reaches. Age is judged by when a state was retired
  or left behind (facts#7c8d8cbe), never by the dates of its commits — those are git's,
  replayed into the store — so the history of a live branch is never collected. Datahike's
  collection is run with the cutoff recorded beside the store (`<id>.collected`), or none
  (the epoch) where there is no record: a cutoff is never raised by age, and never lowered.
  -> {:removed [retired branches] :before Date :collected n}"
  ([store] (collect! store (today)))
  ([store ^LocalDate day]
   (with-lock store
     (let [out       (due store day)
           ;; (Datahike follows a commit newer than the cutoff to its parents and fails on
           ;; one a collection up to a later date removed: the cutoff never goes back)
           before    (or (last-cutoff store) (Date. 0))
           collected (dv/gc! store before)
           _         (record-cutoff! store before)]
       (doseq [{:keys [key]} out] (dv/delete-branch! store key))
       {:removed out :before before
        ;; (what the removed branches alone reached is garbage now)
        :collected (cond-> collected (seq out) (+ (dv/gc! store before)))}))))

(defn tidy!
  "What a command that has written a store does after the write, under the store's lock
  (facts#9699d1e5): retire the stores of git branches that are gone (`sweep!`), and collect
  (`collect!`) only when something retired is due on `day` (today) — otherwise it costs
  nothing. Called at the end of `wiki store forward` (wiki.graph.forward) and `wiki store
  bring` (wiki.graph.merge); ticket:eb90c844 calls it from build-index when that writes the
  store. A failure is reported (logged, and returned as :error), never thrown: it must not
  fail the write before it. The collection's cutoff is recorded and never lowered
  (`collect!`). -> {:swept [{:name :kept}] :collected (`collect!`'s answer, or nil) :error}"
  ([store] (tidy! store (today)))
  ([store ^LocalDate day]
   (try
     (with-lock store
       (let [swept (mapv (fn [name] {:name name :kept (retire* store name day)}) (gone store))]
         {:swept swept
          :collected (when (seq (due store day)) (collect! store day))}))
     (catch Exception e
       (log/warn e "the store was written, but tidying it failed")
       {:swept [] :error (or (ex-message e) (str (class e)))}))))

;; ---------------------------------------------------------------------------- rewinding

(defn- within?
  "Is the head `db` a state in the history of the store's commit `id`?"
  [store id db]
  (= (dv/commit-id db) (dv/commit-of-tx store id (:max-tx db))))

(defn reach-line
  "Where the store of git branch `name` is to go on along its line (`commits`, newest
  first; `line`, the ledger's): `reach` over its sources — but never to a state that another
  store holds further along a line its own store is on. That store replays those commits
  itself (facts#56b4306a): what it is answered is its own place on the line. A branch whose
  own store no longer begins the line (main was merged into it) is put back where another
  store reaches it — the merge base (facts#bdffa494) — which is not ahead of it.
  {:name :commit :tx}, or nil."
  [store name commits line]
  (let [found (reach store (sources store name) commits line)]
    (if (and found (not= name (:name found)) (contains? (live store) name)
             (when-let [id (store-commit store (connection store (:name found)) (:tx found))]
               (within? store id @(connection store name))))
      (reach store [name] commits line)
      found)))

(defn unfinished
  "Was a step begun on the connection's store and not ended — something transacted after its
  last mark (a step transacts the ledger's entries, the files' difference, and only then the
  mark: stopped between, the head is past the mark) — while what it applied is still how
  `line` begins, and the mark is of one of `commits` (the line's)? Then the store is not to
  be rewound, nor taken for one whose line was rewritten: the step is done again from the
  mark, which applies only what is lacking. -> {:commit (of the last mark; nil: the first
  step was the one)}, or nil."
  [conn commits line]
  (let [db   @conn
        last (peek (marks db))
        done (ledger/applied db)]
    (when (and (not= (:tx last) (:max-tx db))
               (if last (some #{(:commit last)} commits) (seq done))
               (contains? #{:current :behind} (:state (ledger/standing done line))))
      {:commit (:commit last)})))

(defn rewind!
  "Put the store of git branch `name` where its line (`rev`: the branch itself, if not
  given) begins: at the newest commit of the line that a store here — its own first, then
  main's, then the others' — has been brought to and whose state there is how the line
  begins (`reach-line`: never ahead of it, facts#56b4306a). Its own head, if that is the
  one: nothing is done. Otherwise the branch is made again at that store's commit (Datahike's
  branch!: nothing is copied, and the commit keeps its id), and the state it leaves is kept
  as `retired/<today>/<name>` for the retention time. What the line has after that commit is then to be applied
  (wiki.graph.merge/along!). Main's store is never rewound: its line only grows. A store
  with a step unfinished (`unfinished`) is left as it is, whatever another store holds.
  -> {:name :from :commit :store-commit :moved? :kept (the key the state left is kept under)
      :unfinished? (a step is to be done again from :commit)}"
  ([store name] (rewind! store name {}))
  ([store name {:keys [rev]}]
   (with-lock store
     (let [rev  (or rev name)
           conn (or (connection store name) (fail "the branch " name " has no store"))
           head (dv/commit-id conn)
           commits (ledger/commits-on-line rev)
           line (ledger/line rev)
           undone (unfinished conn commits line)
           {:keys [commit tx] from :name} (when-not undone (reach-line store name commits line))
           id   (when from
                  (or (store-commit store (connection store from) tx)
                      (fail "the store's commit of " (subs commit 0 8) " is no longer kept (it is older than "
                            retention-days " days): the store of " name " is to be made by a replay")))]
       (cond
         undone
         {:name name :from name :commit (:commit undone) :store-commit head :moved? false :unfinished? true}

         (nil? from)
         (fail "no store here reaches the line of " name ": its store is to be made by a replay")

         (= id head)
         {:name name :from from :commit commit :store-commit id :moved? false}

         :else
         ;; (never forward to a state another store holds: facts#56b4306a, `reach-line`)
         (do (when (= name (main-name))
               (fail "the store of " name " has applied what its line does not begin with, and it is only ever "
                     "added to: the line was rewritten (scripts/git-rules.sh). Put the branch back, or make the "
                     "store again on purpose (wiki store cut --again)"))
             (let [kept (retire* store name (today))]
               (dv/branch! store id (live-key name))
               {:name name :from from :commit commit :store-commit id :moved? true :kept kept})))))))

(defn locked
  "Call `f` with the store's lock held and the store read again from the disk: for what
  changes a store in several steps (wiki.graph.merge/along!), each of which takes the lock
  itself."
  [store f]
  (with-lock store (f)))

(defn try-locked
  "As `locked`, but only where no other process holds the store's lock: what `f` answers,
  or :busy. For a command that would rather read what is there, with the rest laid over,
  than wait for another's run (a store made by a replay from the beginning holds it for
  half an hour: wiki.graph.present)."
  [store f]
  (if *held*
    (f)
    (locking writing
      (let [place ^File (:place store)]
        (.mkdirs place)
        (with-open [file (RandomAccessFile. (io/file place "lock") "rw")]
          (if-let [held (try (.tryLock (.getChannel file))
                             ;; (held through another channel of this process)
                             (catch java.nio.channels.OverlappingFileLockException _ nil))]
            (try (binding [*held* true] (dv/refresh! store) (f))
                 (finally (.release held)))
            :busy))))))

;; ---------------------------------------------------------------------------- reading

(defn identity
  "What names a value read from the store, for a client that keeps a copy: the git commit it
  was brought to and the last transaction of it — the name a client holds (facts#313c2834),
  the same in a store made again by replay — with :exact? false when more was transacted
  since; its generation (the last mark's: wiki.graph.replay/generation), which says how
  that history was derived; and, for what they are worth in this store only, its id and
  Datahike's commit."
  [store db]
  (let [{:keys [commit exact?]} (at db)]
    {:store (str (:id store)) :commit (str (dv/commit-id db)) :tx (:max-tx db) :git commit
     :generation (:generation (peek (marks db))) :exact? exact?}))

(defn- stopped
  "The first merge commit between `commit` (where the value `db` stands) and the checkout
  whose sides conflict, unsettled: {:commit :conflicts}, or nil. The merges this branch's own
  store has applied already are not compared again."
  [store branch db commit basics]
  (when-let [clash (first ((requiring-resolve 'wiki.graph.merge/pending)
                           store branch db commit "HEAD"
                           (set (some->> (when branch (connection store branch)) deref marks (map :commit)))
                           basics))]
    {:commit (:merge clash) :conflicts (:conflicts clash)}))

(defn reading
  "The graph as this checkout has it, without writing: the store's value at the newest commit
  of the checkout's line that a store has marked, with the rest of the checkout laid over it
  where there is any (`overlay?` false: never; the pipeline's transactions of the working
  tree are `txs`, derived here if not given). With `always?` the working tree is derived and
  laid over even where git says nothing differs from the commit: what the graph is derived
  from that git does not hold (the ingest queue) and what the program itself derives (the
  moldable UI, a change to the deriving code) are not the store's commits.
  -> {:db
      :value   the store's value `db` is laid over (`db` itself where nothing is): it
               keeps the history, which is read for the past (wiki.graph.temporal)
      :base    {:name (whose store) :git commit :how :head | :commit | :as-of}
      :identity (of the base: `identity`)
      :overlay nil, or what was laid over: {:entries :asserted :retracted :removed :warnings}
      :stopped-at nil, or {:commit :conflicts}: a merge commit between the base and the
               checkout whose two sides conflict (wiki.graph.merge) and that no later file
               has settled. Nothing is then laid over: the line's order would show the
               conflict as if it were decided. The value is the store's as of the base,
               which is where `wiki store bring` leaves it too.}
  nil where no store reaches the checkout (one is to be made by a replay)."
  ([store] (reading store {}))
  ([store {:keys [overlay? always? txs schema namespaces] :or {overlay? true}}]
   (refresh! store)
   (let [head    (git "rev-parse" "HEAD")
         basics  (delay {:schema     (or schema (read-json "graph" "schema.json"))
                         :namespaces (or namespaces (nss/all-json))})
         inputs  (delay (assoc @basics :line (ledger/line) :txs (or txs (pipeline/build))))
         branch  (current-branch)]
     ;; (a branch whose own store no longer begins the line — main was merged into it, and
     ;; its files go before the branch's — is read from another's: `reach`)
     (when-let [{:keys [name commit tx]} (reach store (sources store branch)
                                                (ledger/commits-on-line "HEAD") (ledger/line))]
       (let [{:keys [db how]} (state store (connection store name) tx)
             base {:name name :git commit :how how}
             ;; (the merges this branch's own store has applied already are not compared again)
             stop (when (and overlay? (not= commit head) (not= :as-of how))
                    (stopped store branch db commit @basics))]
         (cond
           stop
           {:db db :value db :base base :identity (identity store db) :overlay nil :stopped-at stop}

           (not (and overlay? (or (not= commit head) (and always? (not= :as-of how)) (overlay/dirty?))))
           {:db db :value db :base base :identity (when (not= :as-of how) (identity store db)) :overlay nil}

           (= :as-of how)
           (fail "the store's commit of " (subs commit 0 8) " is no longer kept, and nothing can be laid "
                 "over what is read from the history: commit or put away the changes, or make the store again")

           :else
           (let [laid (overlay/over db @inputs)]
             {:db (:db laid) :value db :base base :identity (identity store db)
              :overlay (when-not (identical? db (:db laid)) (dissoc laid :db))})))))))

;; ------------------------------------------------------------------------- for clients

(defn copy-standing
  "Whether a copy a client holds can go on. `held` is what it was given (`identity`), of
  which only the git commit, the transaction and the generation count (:git, :tx,
  :generation). A client names what it holds by the commit and the transaction
  (facts#313c2834); the generation — a running hash over the marks, facts#2941f242, facts#2e47aa4b — says
  the numbers were given the same way: the same history derived under the same schema by
  the same code. The store's id and Datahike's commit are not asked: a store made again by
  replay has others, and numbers everything the same. `conn` is the connection it would be
  brought along.
  -> {:state :same}                       the copy is the head
     {:state :behind :from {:git :tx :generation} :to {:git :tx :generation}}
                                          the commit's mark is in this history with that
                                          transaction and generation: what was transacted
                                          since is all it lacks
     {:state :refetch :why ...}           \"derived otherwise\": the commit and transaction are
                                          here, but given under another schema or by other
                                          code, so its numbers may name other things; or a
                                          history this branch does not have (another
                                          branch's, one rewritten or rewound). Of a state a
                                          rewind (or a deleted branch) left behind, :why is
                                          \"left behind\" and :kept-until the last day it is kept
  The copy itself stays good to read whatever the answer, and none is needed to read it: a
  rewound state is never called current, and never brought along.

  It answers as of the last mark, as `reading` reads: a head past it (a commit being
  applied, each of its transactions committed as it goes, or a step that was stopped) is
  not yet, so a copy is never sent toward a transaction no mark has — a difference from
  there would hold half a commit. A copy of the last mark is then :same."
  [store conn held]
  (let [db     @conn
        c      (some-> (:git held) str)
        t      (:tx held)
        g      (:generation held)
        all    (marks db)
        triple (fn [ms] (set (map (juxt :commit :tx :generation) ms)))
        {:keys [commit tx exact?]} (at db)
        head   (peek all)
        ;; (the last mark: the head where it is marked, else what was marked last)
        [commit tx to] (if exact? [commit tx (:max-tx db)] [(:commit head) (:tx head) (:tx head)])]
    (cond
      (not (and c (integer? t) g))
      {:state :refetch :why "no commit, transaction and generation named"}

      (and head (= [c t g] [commit tx (:generation head)]))
      {:state :same}

      ((triple all) [c t g])
      {:state :behind :from {:git c :tx t :generation g} :to {:git commit :tx to :generation (:generation head)}}

      (some #(and (= c (:commit %)) (= t (:tx %))) all)
      {:state :refetch :why "derived otherwise"}

      :else
      (or (some (fn [{:keys [key until]}]
                  (when ((triple (marks @(dv/connect store key))) [c t g])
                    {:state :refetch :why "left behind" :kept-until until}))
                (rseq (retired store)))
          {:state :refetch :why "not in this history"}))))

;; --------------------------------------------------------------------- bringing along

(defn write!
  "Call `f` with the connection to the store of git branch `name`, the store's lock held and
  its head read again from the disk: the one way to transact into a store. What applies
  commits (a replay, a fast-forward) does it in here, and marks each (`mark-on!`)."
  [store name f]
  (with-lock store
    (f (or (connection store name) (fail "the branch " name " has no store")))))

(defn mark!
  "Say that the store of git branch `name` has been brought to git commit `commit` (`mark-on!`)."
  [store name commit]
  (write! store name #(mark-on! % commit)))

(defn bring-on!
  "Through `conn` (inside `write!`), bring its store to git commit `commit`, which is next
  on its line: the entries of graph/llm up to it, the difference of its files (derived in a
  checkout of it under `dir`), and the mark. -> {:applied :asserted :retracted :removed}"
  [conn commit {:keys [schema namespaces dir]}]
  (let [schema     (or schema (read-json "graph" "schema.json"))
        namespaces (or namespaces (nss/all-json))]
    (when (empty? (d/datoms @conn :aevt :attr/ident))
      (migrate/begin! conn schema))
    (let [done (ledger/catch-up! conn {:schema schema :namespaces namespaces :line (ledger/line commit) :commit commit})
          diff (layer/advance! conn {:schema schema :namespaces namespaces :txs (layer/derive-at commit dir) :commit commit})]
      (mark-on! conn commit)
      (merge {:applied (:applied done)} (select-keys diff [:asserted :retracted :removed])))))

(defn bring!
  "Bring the store of git branch `name` to git commit `commit` (`bring-on!`), as one writer.
  The step a replay or a fast-forward repeats (ticket:7d4565a9, ticket:66da959c); here so
  that a store can be made and marked at all."
  [store name commit opts]
  (write! store name #(bring-on! % commit opts)))

;; --------------------------------------------------------------------------- the command

(defn- short-id [x] (subs (str x) 0 8))

(defn- status [store]
  (let [branch (current-branch)]
    (refresh! store)
    (println (str "store " (:id store) " in " (:place store)))
    (doseq [name (sort (live store))
            :let [conn (connection store name)
                  {:keys [commit exact?]} (at @conn)]]
      (println (str "  " (if (= name branch) "* " "  ") name ": at " (if commit (short-id commit) "no commit")
                    (when-not exact? " and further") ", store commit " (short-id (dv/commit-id conn)))))
    (doseq [{:keys [name on until]} (retired store)]
      (println (str "    retired " on ": " name " (kept through " until ")")))
    (when-let [names (seq (gone store))]
      (println (str "  no git branch any more: " (str/join ", " names) " (wiki store sweep retires them)")))
    (when-let [out (seq (due store))]
      (println (str "  " (count out) " retired branch(es) past " retention-days " days (wiki store collect removes them)")))
    (if-let [{:keys [base overlay]} (reading store {:overlay? false})]
      (do (when-let [at (and (not= (:git base) (git "rev-parse" "HEAD")) (not= :as-of (:how base))
                                 (:commit (stopped store branch (:db (reading store {:overlay? false})) (:git base)
                                                   {:schema (read-json "graph" "schema.json")
                                                    :namespaces (nss/all-json)})))]
            (println (str "  the merge " (short-id at) " conflicts with what was there: nothing after the store's commit is "
                          "read until a transaction file settles it (wiki store bring says what)")))
          (println (str "this checkout" (when branch (str " (" branch ")")) " reads the store of " (:name base) " at "
                        (short-id (:git base)) " (" (name (:how base)) ")"
                        (when (or (not= (:git base) (git "rev-parse" "HEAD")) (overlay/dirty?) overlay)
                          ", with the rest of the checkout laid over it")))
          (when (and branch (contains? (live store) branch) (not= branch (:name base)))
            (println (str "  the store of " branch " no longer begins its line (main was merged into the branch): "
                          "wiki store bring rewinds it and brings it along"))))
      (println "no store reaches this checkout: one is to be made by a replay"))))

(defn command
  "wiki store — see wiki.graph.store-command/cli-spec."
  [{:keys [sub opts] :as parsed}]
  (let [store (wlog/quietly :warn (open))]
    (if-not store
      (do (println (str "no store in " (place))) 0)
      (try
        (wlog/quietly :warn
          (or
           (case sub
             ;; (the merge's step is its own namespace's, which is built on this one)
             ("bring" "conflicts") ((requiring-resolve 'wiki.graph.merge/command) store parsed)
             "status"  (status store)
             "cut"     (let [branch (or (current-branch) (fail "no branch is checked out"))
                             {:keys [from commit retired]} (cut! store branch {:again? (boolean (get opts "--again"))})]
                         (when retired (println (str "its store until now is kept as " (text retired))))
                         (println (if from
                                    (str "the store of " branch " begins at " (short-id commit) ", cut from " from "'s")
                                    (str "the store of " branch " begins empty: no store reaches its line"))))
             "sweep"   (let [out (sweep! store)]
                         (doseq [{:keys [name kept]} out] (println (str "retired " name " as " (text kept))))
                         (println (str (count out) " store(s) retired")))
             "collect" (let [{:keys [removed before collected]} (collect! store)]
                         (doseq [{:keys [name on]} removed] (println (str "removed " name ", retired " on)))
                         (println (str (count removed) " retired branch(es) removed; " collected
                                       " stored value(s) collected (commits before " (.toInstant ^Date before) ")"))))
           0))
        (finally (wlog/quietly :warn (close store)))))))
