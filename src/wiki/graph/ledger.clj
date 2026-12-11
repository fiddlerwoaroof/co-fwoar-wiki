(ns wiki.graph.ledger
  "The LLM layer in a store that lasts: each file of graph/llm is applied once, in the order
  it reached the branch, and the store says which it has (wiki page graph-store).

  **The line** is the history of graph/llm along `git log --first-parent`, oldest first: one
  entry for each file a commit added, changed or deleted. It is the source of truth, and a
  new store is made by applying all of it. A file's number is only a name: files written on
  two branches arrive in the order they are merged. On another branch the line is main's as
  far as the branch has it, and then the branch's own commits: main merged into a branch
  does not put main's files after the branch's.

  **The ledger** is in the store. Every entry applied is one transaction that records the
  file (:tx/file), the git blob it was (:tx/hash) and the commit (:tx/commit). A store is
  therefore somewhere along the line, and what it lacks is the rest of it (`standing`).

  An entry for a file that was already applied is an *amendment*. What a file says about its
  own transaction (the map of \"datomic.tx\": its label, date, citations, basis) may be
  amended; what it states may not, for later files were written over it — it is corrected by
  another file. An entry that cannot be applied is recorded with the reason (:tx/error) and
  changes nothing else: the history it is in cannot be made again without it.

  Rewritten history (a rebase, an amended commit): entries are compared by file and blob, so
  a store goes on if what it applied is still how the line begins, and learns the commits'
  new names. If not, it cannot be brought along, and is to be made again from the line."
  (:require [clojure.data.json :as json]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.env :as env]
            [wiki.graph.core :as g]
            [wiki.graph.migrate :as migrate]
            [wiki.namespaces :as nss])
  (:import (java.io ByteArrayOutputStream)
           (java.time OffsetDateTime ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def ^:private dir "graph/llm")

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

;; ------------------------------------------------------------------------- from git

(defn- git [& args]
  (let [{:keys [exit out err]} (apply sh/sh "git" "-c" "core.quotepath=false" (concat args [:dir (str nss/*root*)]))]
    (when-not (zero? exit) (fail "git " (first args) ": " (str/trim err)))
    out))

(def ^:private iso-seconds (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss'+00:00'"))

(defn- utc
  "A commit's date as :tx/committed has it."
  [stamp]
  (.format ^DateTimeFormatter iso-seconds
           (-> (OffsetDateTime/parse stamp) (.withOffsetSameInstant ZoneOffset/UTC) (.truncatedTo ChronoUnit/SECONDS))))

(defn- entries
  "The entries of one `git log --raw`, in its order. (:hash is nil for a file deleted.)"
  [args]
  (loop [lines (str/split-lines (apply git "log" "--raw" "--no-renames" "--no-abbrev" "--relative"
                                       "--format=%x01%H %aI" args))
         commit nil, date nil, out []]
    (if-let [^String line (first lines)]
      (cond
        (str/starts-with? line "\u0001")
        (let [[commit date] (str/split (subs line 1) #" ")] (recur (next lines) commit (utc date) out))

        (str/starts-with? line ":")
        (let [[what file]          (str/split line #"\t" 2)
              [_ _ _ blob status] (str/split what #" ")]
          (recur (next lines) commit date
                 (cond-> out
                   (str/ends-with? file ".json")
                   (conj {:commit commit :date date :file file :hash (when-not (= "D" status) blob)}))))

        :else (recur (next lines) commit date out))
      out)))

;; Which commits are main's is what its first-parent line says, so that line may only grow
;; (scripts/git-rules.sh). Fast-forwarded to a branch that main was merged into, main has the
;; branch's line and its own has become the side: nothing in the commits says which was which.

(defn- commits [& args] (remove str/blank? (str/split-lines (apply git "rev-list" args))))

(defn- main-branch
  "Main's refs that exist here: {:local :published}."
  []
  (let [main  (or (env/get "WIKI_MAIN_BRANCH") "main")
        have  (set (str/split-lines (git "for-each-ref" "--format=%(refname)" "refs/heads" "refs/remotes/origin")))]
    {:local     (have (str "refs/heads/" main))
     :published (have (str "refs/remotes/origin/" main))}))

(defn- has? "Is commit `a` in the history of `b`?" [a b] (empty? (commits "-n1" a (str "^" b))))

(defn- left-main
  "The last commit of main's line that `rev` has in its history; nil where there is none. Main
  is the local branch, or origin's where that is further on."
  [rev]
  (let [{:keys [local published]} (main-branch)]
    (when-let [main (if (and local published) (if (has? local published) published local) (or local published))]
      (some (set (commits rev)) (commits "--first-parent" main)))))

(defn swapped
  "A line for the lint where main no longer continues origin's: what was published has become
  a side branch of it. nil where it does."
  []
  (let [{:keys [local published]} (main-branch)]
    (when (and local published (has? published local)
               (not-any? #{(first (commits "-n1" published))} (commits "--first-parent" local)))
      (str "main's first-parent line no longer has origin's main on it (main was fast-forwarded to a branch, or "
           "pulled with commits of its own): before pushing, start from origin's main and merge the rest with --no-ff"))))

(defn- along
  "The entries of the first-parent line of `revs`."
  [& revs]
  ;; (--topo-order: in the line's order, where a clock went backwards)
  (entries (concat ["--first-parent" "--topo-order" "--reverse" "--diff-merges=first-parent"] revs ["--" dir])))

(defn commits-on-line
  "The commits of the line up to `rev` (HEAD), newest first: the branch's own, and then
  main's from where the branch left it. (Every commit, not only those that changed graph/llm.)"
  ([] (commits-on-line "HEAD"))
  ([rev]
   (if-let [left (left-main rev)]
     (concat (commits "--first-parent" rev (str "^" left)) (commits "--first-parent" left))
     (commits "--first-parent" rev))))

(defn- news
  "Of a branch's own entries, those that change what is there after `before`: a merge of main
  brings again what main's line has already."
  [before own]
  (second (reduce (fn [[there out] {:keys [file hash] :as e}]
                    (if (= hash (get there file ::none)) [there out] [(assoc there file hash) (conj out e)]))
                  [(into {} (map (juxt :file :hash)) before) []]
                  own)))

(defn line
  "The line up to `rev` (HEAD): [{:commit :date :file :hash}], oldest first, the files of one
  commit by name. :date is when the file was written as it is (the commit that wrote it, on
  whichever branch), :commit the one that brought it to this line."
  ([] (line "HEAD"))
  ([rev]
   (let [written (reduce (fn [m {:keys [file hash date]}] (update m [file hash] #(if (and % (neg? (compare date %))) % date)))
                         {}
                         (entries ["--no-merges" rev "--" dir]))
         left    (left-main rev)
         main    (if left (along left) [])
         own     (news main (if left (along rev (str "^" left)) (along rev)))]
     (mapv (fn [{:keys [file hash] :as e}] (update e :date #(get written [file hash] %)))
           (into main own)))))

(defn- blobs
  "{blob its text}, read in one process."
  [hashes]
  (let [hashes (distinct (remove nil? hashes))]
    (if (empty? hashes)
      {}
      (let [{:keys [exit ^bytes out err]} (sh/sh "git" "cat-file" "--batch" :in (str (str/join "\n" hashes) "\n")
                                                 :out-enc :bytes :dir (str nss/*root*))]
        (when-not (zero? exit) (fail "git cat-file: " err))
        ;; each is "<blob> blob <size>\n<bytes>\n"
        (loop [at 0, hashes hashes, found {}]
          (if-let [h (first hashes)]
            (let [head (ByteArrayOutputStream.)
                  from (loop [i (int at)]
                         (if (= 10 (aget out i)) (inc i) (do (.write head (aget out i)) (recur (inc i)))))
                  [_ type size] (str/split (.toString head "UTF-8") #" ")
                  _    (when-not (= "blob" type) (fail "git has no blob " h))
                  size (parse-long size)]
              (recur (+ from size 1) (next hashes) (assoc found h (String. out (int from) (int size) "UTF-8"))))
            found))))))

;; ----------------------------------------------------------------------- what a file says

(defn- parsed
  "A file's text -> its tx-data, or nil where it is not a JSON array."
  [text]
  (let [data (try (json/read-str text) (catch Exception _ nil))]
    (when (sequential? data) data)))

(defn- about-itself? [item] (and (map? item) (= "datomic.tx" (get item ":db/id"))))

(defn- statements
  "What a file states: all but what it says of its own transaction."
  [data]
  (vec (remove about-itself? data)))

(defn changed-files
  "Files of graph/llm that no longer state what they did when they reached the branch, as
  lines for the lint: one that is gone, and one whose statements differ."
  []
  (let [first-of (reduce (fn [m {:keys [file hash]}] (if (or (nil? hash) (m file)) m (assoc m file hash))) {} (line))
        texts    (blobs (vals first-of))]
    (for [[file hash] (sort first-of)
          :let [was (parsed (texts hash))
                f   (nss/file file)]
          :when (and was (or (not (.isFile f)) (not= (statements was) (some-> (parsed (slurp f)) statements))))]
      (if (.isFile f)
        (str file " states something else than when it was committed: put it back, and correct it with another transaction")
        (str file " is gone: a transaction file is kept, and corrected with another")))))

;; ---------------------------------------------------------------------------- the ledger

(def ^:private deleted "The :tx/hash recorded for a file deleted." "deleted")

(defn applied
  "The ledger: [{:tx :file :hash :commit :error}] in the order applied."
  [db]
  (->> (d/q '[:find ?t ?file ?hash ?commit
              :where [?t :tx/hash ?hash] [?t :tx/file ?file] [?t :tx/commit ?commit]]
            db)
       (sort-by first)
       (mapv (fn [[t file hash commit]]
               {:tx t :file file :hash hash :commit commit :error (:tx/error (d/entity db t))}))))

(defn standing
  "Where a store whose ledger is `done` is along `line`:
  {:state :current | :behind | :ahead | :diverged
   :at      the commit of the last entry applied (nil: none is)
   :pending the entries it lacks (:behind)
   :renamed [[tx commit]], entries whose commit has another name now}.
  :ahead is a store that has all of the line and more (an older commit is checked out);
  :diverged one that applied what the line does not have there."
  [done line]
  (let [id      (fn [{:keys [file hash]}] [file (or hash deleted)])
        shared  (count (take-while true? (map #(= (id %1) (id %2)) done line)))
        at      (:commit (peek done))
        renamed (vec (keep (fn [[a b]] (when (not= (:commit a) (:commit b)) [(:tx a) (:commit b)])) (map vector done line)))]
    (cond
      (= shared (count done) (count line)) {:state :current :at at :renamed renamed}
      (= shared (count done))              {:state :behind :at at :pending (subvec (vec line) shared) :renamed renamed}
      (= shared (count line))              {:state :ahead :at at}
      :else                                {:state :diverged :at at})))

;; ------------------------------------------------------------------------------ applying

(defn- note!
  "An entry of the ledger that states nothing about the graph."
  [conn {:keys [file hash commit]} more]
  (d/transact! conn [(merge {:db/id "datomic.tx" :tx/source "ledger" :tx/file file :tx/hash (or hash deleted) :tx/commit commit}
                            more)]))

(defn- refuse! [conn entry why]
  (note! conn entry {:tx/label "not applied" :tx/error why})
  [(str (:file entry) " at " (subs (:commit entry) 0 8) ": " why)])

(defn- amend!
  "What a file says of its own transaction `tx`, changed from `was` to `now`."
  [conn vocab namespaces {:keys [file date] :as entry} tx was now]
  (let [about  (fn [data] (or (first (filter about-itself? data)) {":db/id" "datomic.tx"}))
        [a b]  [(about was) (about now)]
        gone   (for [k (keys a) :when (and (not= k ":db/id") (not= (get a k) (get b k)))] (g/kw k))
        {:keys [mint-tx warnings] prepared :tx} (g/prepare-llm-tx @conn vocab namespaces [b] file date)]
    (d/transact! conn (-> (vec mint-tx)
                          (into (map (fn [k] [:db.fn/retractAttribute tx k])) gone)
                          (conj (assoc (first prepared) :db/id tx)
                                {:db/id     "datomic.tx"  :tx/source "ledger" :tx/label "amended"
                                 :tx/file   file          :tx/hash   (:hash entry)
                                 :tx/commit (:commit entry) :tx/amends tx})))
    warnings))

(defn- apply-entry!
  "Apply one entry of the line and record it. `held` is {file {:tx :data}}, what the store
  has of each file. -> [held warnings]."
  [conn vocab namespaces held {:keys [file hash commit date] :as entry} text]
  (let [data  (some-> text parsed)
        have  (held file)
        stamp {":tx/hash" hash ":tx/commit" commit}]
    (cond
      (nil? hash)
      [held (refuse! conn entry "the file was deleted; what it stated stands")]

      (nil? data)
      [held (refuse! conn entry "not a JSON array of tx-data")]

      (nil? have)
      (let [stamped (if (some about-itself? data)
                      (mapv #(if (about-itself? %) (merge % stamp) %) data)
                      (conj (vec data) (assoc stamp ":db/id" "datomic.tx")))
            {:keys [warnings error]} (g/apply-llm! conn vocab namespaces {:file file :data stamped :committed date})]
        (if error
          [held (into (vec (butlast warnings)) (refuse! conn entry error))]
          [(assoc held file {:tx (:max-tx @conn) :data data}) warnings]))

      (= (statements data) (statements (:data have)))
      (let [warnings (amend! conn vocab namespaces entry (:tx have) (:data have) data)]
        [(assoc-in held [file :data] data) warnings])

      :else
      [held (refuse! conn entry "what it states was changed after it was applied; correct it with another transaction")])))

(defn catch-up!
  "Bring a store along the line: apply what it lacks of it, each entry once. `schema` and
  `namespaces` are graph/schema.json and namespaces.json as read, `line` the line to follow.
  -> {:state (as it was found) :applied n :warnings [strings]}. A store that has diverged is
  an error, and is left as it was. The store is first brought to `schema`, where it has
  another (wiki.graph.migrate). `texts` ({hash text}) is what entries not in git say (the
  working tree's: wiki.graph.overlay)."
  [conn {:keys [schema namespaces line texts]}]
  (let [done (applied @conn)
        {:keys [state at pending renamed]} (standing done line)]
    (when (= :diverged state)
      (fail "the store was brought up to " (subs at 0 8) ", and this branch's history of " dir
            " does not begin with what it applied: make it again from the history"))
    (when (and (seq pending) (= "true" (str/trim (git "rev-parse" "--is-shallow-repository"))))
      (fail "this is a shallow clone: the history a store is made from is not all here (git fetch --unshallow)"))
    ;; (the schema as read, which is not said to be any commit's)
    (migrate/migrate! conn {:schema schema :namespaces namespaces})
    (when (seq renamed)
      (d/transact! conn (conj (mapv (fn [[tx commit]] {:db/id tx :tx/commit commit}) renamed)
                              {:db/id "datomic.tx" :tx/source "ledger" :tx/label "commits renamed"})))
    (let [vocab (g/vocabulary schema)
          files (set (map :file pending))
          ;; what the store has of the files that come again: the transaction that applied
          ;; each (the first without an error), and the text it has now (the last without)
          have  (reduce (fn [m {:keys [file tx hash error]}]
                          (if (or error (not (files file))) m (update m file #(assoc (or % {:tx tx}) :hash hash))))
                        {} done)
          texts (merge (blobs (remove (set (keys texts)) (concat (map :hash pending) (map :hash (vals have)))))
                       texts)
          held  (update-vals have (fn [{:keys [tx hash]}] {:tx tx :data (parsed (texts hash))}))]
      (loop [held held, todo pending, warnings []]
        (if-let [entry (first todo)]
          (let [[held more] (apply-entry! conn vocab namespaces held entry (texts (:hash entry)))]
            (recur held (next todo) (into warnings more)))
          {:state state :applied (count pending) :warnings warnings})))))
