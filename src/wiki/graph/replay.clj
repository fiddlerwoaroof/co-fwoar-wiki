(ns wiki.graph.replay
  "A store made from git: the graph's history replayed along the first-parent line, a commit
  at a time, oldest first (wiki page graph-store; ticket:66da959c, facts#34ac88ed).

  **Each commit** is brought in as what it changed: the page-derived layer's difference
  (wiki.graph.layer) from what the store holds to what the commit's files say, then the
  LLM layer's entries the commit brought (wiki.graph.ledger), then what follows from both.
  Every transaction names the commit (:tx/commit) and is dated with it: the commit's date
  is the transaction's :db/txInstant, so a store with history answers `as-of` a date as
  git's history does.

  **Today's code over the old files.** The files of a commit are written in a directory
  from git, moved from commit to commit by what changed, and the graph is derived from them
  by the code running now —
  never by the commit's own (the graph was derived by Python and node when it began, and
  the code has since moved). A commit that changes only code changes nothing derived, and
  is passed over. What the deriving code learns of a file is kept while the file is
  unchanged (wiki.text/*kept*), so a commit costs what it changed and the joins.

  **Repeatable.** The same history replayed by the same code gives the same store: the
  same datoms under the same transaction and entity numbers, the same dates. That is what
  lets a reference a client holds (facts#cb1182d3) outlive the store it was taken from.

  **A commit whose graph cannot be derived** by today's code is recorded (:tx/error, under
  its commit, in words that say nothing of the machine) and passed over: the store keeps
  what it had, and the next commit's difference brings in what both changed. Git's history
  cannot be mended, so a commit that fails must not stop every store made after it — the
  ledger treats a file it cannot apply the same way. **A failure of the machine** (git, a
  file of the replay's own that cannot be written, a disk full, too many files open) is not
  the commit's: the replay stops there, recording nothing of it, and another run gives the
  same store. Anything else the deriving code throws is the commit's — a committed JSON file
  cut short included, though Java calls it an IOException.

  **What git holds, and nothing else.** A symbolic link is the file git holds for it, whose
  text is where it points (as a large file stored outside git is its pointer): a replay
  never follows a link, so what it makes does not depend on the machine it runs on."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.db.schema :as schema]
            [wiki.cli :as cli]
            [wiki.graph.core :as g]
            [wiki.graph.layer :as layer]
            [wiki.graph.ledger :as ledger]
            [wiki.graph.pipeline :as pipeline]
            [wiki.namespaces :as nss]
            [wiki.text :as text])
  (:import (java.security MessageDigest)
           (java.time OffsetDateTime)
           (java.util Date)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- environment [& msg] (throw (ex-info (apply str msg) {:wiki/error true :wiki/environment true})))

(defn- git [& args]
  (let [{:keys [exit out err]} (apply sh/sh "git" "-c" "core.quotepath=false" (concat args [:dir (str nss/*root*)]))]
    (when-not (zero? exit) (environment "git " (first args) ": " (str/trim err)))
    out))

(defn- commit-of
  "A revision as the full name of its commit."
  [rev]
  (let [{:keys [exit out]} (sh/sh "git" "rev-parse" "-q" "--verify" (str rev "^{commit}") :dir (str nss/*root*))]
    (when-not (zero? exit) (fail rev " names no commit"))
    (str/trim out)))

;; ------------------------------------------------------------------------ the history

(defn origin
  "The commit the graph began with on `to`'s first-parent line: the first that brought a
  file of graph/llm. nil where none did."
  [to]
  (first (str/split-lines (git "log" "--first-parent" "--diff-merges=first-parent" "--reverse" "--format=%H"
                               to "--" "graph/llm"))))

(defn- date [^String stamp] (Date/from (.toInstant (OffsetDateTime/parse stamp))))

(defn history
  "The first-parent line of `to` from `from` (the origin), oldest first:
  [{:commit :date :paths}]. :date is the commit's, as a java.util.Date: when it was
  committed, held back to the one before where a clock went backwards, so that the dates
  never decrease (and never before `floor`, where given); :paths what it changed from the
  commit before it on the line (all of them for the first)."
  ([from to] (history from to nil))
  ([from to ^Date floor]
   (let [from  (commit-of from)
         range (if (str/blank? (:out (sh/sh "git" "rev-parse" "-q" "--verify" (str from "^") :dir (str nss/*root*))))
                 [to]
                 [(str "^" from "^") to])
         ;; (in the line's order, whatever the dates say: --topo-order)
         out   (apply git "log" "--first-parent" "--topo-order" "--diff-merges=first-parent" "--reverse" "--no-renames"
                      "--name-only" "--format=%x01%H %cI" range)
         line  (reduce (fn [out ^String l]
                         (cond
                           (str/starts-with? l "\u0001")
                           (let [[commit stamp] (str/split (subs l 1) #" ")]
                             (conj out {:commit commit :date (date stamp) :paths []}))
                           (str/blank? l) out
                           :else (update-in out [(dec (count out)) :paths] conj l)))
                       [] (str/split-lines out))
         line  (vec (drop-while #(not= from (:commit %)) line))]
     (when (empty? line) (fail from " is not on the first-parent line of " to))
     (second (reduce (fn [[at out] {:keys [^Date date] :as c}]
                       (let [d (if (and at (.before date at)) at date)]
                         [d (conj out (assoc c :date d))]))
                     [floor []] line)))))

;; What only code is: a commit that changes nothing else changes nothing derived, today's
;; code deriving every commit. (A path is data unless it is here.)
(def ^:private code-prefixes
  ["libs/" "scripts/" "test/" "edge/" "deploy/" "dev/" "bin/" "src/" "viewer/" ".github/" ".clj-kondo/"])

(def ^:private code-files
  #{"deps.edn" "shadow-cljs.edn" "package.json" "pnpm-lock.yaml" "pnpm-workspace.yaml" "flake.nix" "flake.lock"
    "build.clj" "pyproject.toml" "uv.lock" "serve.sh" "eslint.config.js" ".gitignore" ".gitattributes"
    "AGENTS.md" "ABOUT.md" "CLAUDE.md" "README.md"})

(defn- code? [path] (or (code-files path) (some #(str/starts-with? path %) code-prefixes)))

;; --------------------------------------------------------------------------- dating

(defn- stamped
  "`tx-data` naming the commit of `at` and dated by it: the commit is named unless the
  transaction names one of its own (an entry of the ledger, which names the commit that
  brought its file); the date is given only to an engine that keeps one (datascript keeps
  no history, and no time)."
  [conn at tx-data]
  (let [{:keys [commit date]} @at
        own?  (some #(and (map? %) (= "datomic.tx" (:db/id %)) (contains? % :tx/commit)) tx-data)
        stamp (cond-> {:db/id "datomic.tx"}
                (not own?) (assoc :tx/commit commit)
                (instance? co.fwoar.moldable.db.Connection conn) (assoc :db/txInstant date))]
    (cond-> (vec tx-data) (next stamp) (conj stamp))))

(deftype ^:private Dated [conn at]
  clojure.lang.IDeref
  (deref [_] @conn)
  co.fwoar.moldable.db.Connection
  (-transact! [_ tx-data] (d/transact! conn (stamped conn at tx-data)))
  schema/SchemaChange
  (-transact-schema! [_ new tx-data] (schema/transact! conn new (stamped conn at tx-data))))

;; ------------------------------------------------------------------------- a commit

;; The files of a commit are written into a plain directory by what git says changed —
;; no checkout, no index to refresh: the blobs are read in one `git cat-file` and written
;; as they come. Large files stored outside git are what git holds of them: their pointers
;; (so a replay does not depend on what a machine has fetched).

(defn- blobs!
  "Write each [path blob] of `todo` under `dir`, read from git in one process."
  [dir todo]
  (when (seq todo)
    (let [proc (.start (doto (ProcessBuilder. ^java.util.List ["git" "cat-file" "--batch"])
                         (.directory (io/file (str nss/*root*)))))
          in   (java.io.BufferedInputStream. (.getInputStream proc))
          line (fn [] (let [b (java.io.ByteArrayOutputStream.)]
                        (loop [] (let [c (.read in)] (when (and (>= c 0) (not= c 10)) (.write b c) (recur))))
                        (.toString b "UTF-8")))]
      (future (with-open [w (io/writer (.getOutputStream proc))]
                (doseq [[_ blob] todo] (.write w (str blob "\n")))))
      (doseq [[path] todo]
        (let [[_ type size] (str/split (line) #" ")
              _    (when-not (= "blob" type) (environment "git has no blob for " path))
              data (.readNBytes in (int (parse-long size)))
              f    (io/file dir path)]
          (.read in)                    ; the newline after it
          (io/make-parents f)
          (java.nio.file.Files/deleteIfExists (.toPath f))
          ;; (a symbolic link, mode 120000, is written as what git holds: its target's name)
          (java.nio.file.Files/write (.toPath f) data (make-array java.nio.file.OpenOption 0))))
      (when-not (zero? (.waitFor proc)) (environment "git cat-file failed")))))

(defn- tree-entries
  "What `git -z` lists, split: [fields path] for each."
  [out]
  (let [parts (str/split out #"\u0000")]
    (loop [parts parts, acc []]
      (if-let [head (first parts)]
        (if (str/starts-with? head ":")
          (recur (drop 2 parts) (conj acc [(str/split (subs head 1) #" ") (second parts)]))
          (let [[fields path] (str/split head #"\t" 2)]
            (recur (next parts) (conj acc [(str/split fields #" ") path]))))
        acc))))

(defn- remove-empty! [^java.io.File f stop]
  (let [p (.getParentFile f)]
    (when (and p (not= (.getPath p) (.getPath (io/file stop))) (.isDirectory p) (empty? (.list p)))
      (.delete p)
      (remove-empty! p stop))))

(defn- delete-tree!
  "Remove a directory and what is in it, never following a link out of it."
  [dir]
  (with-open [s (java.nio.file.Files/walk (.toPath (io/file dir)) (make-array java.nio.file.FileVisitOption 0))]
    (run! #(java.nio.file.Files/deleteIfExists %) (reverse (sort (iterator-seq (.iterator s)))))))

(defn- move!
  "Make the directory `files` hold the files of `commit`, from those of `at` (nil: it is
  empty): what changed, written; what is gone, removed, with the folders it leaves empty."
  [files at commit]
  (if (nil? at)
    (blobs! files (for [[[_ type blob] path] (tree-entries (git "ls-tree" "-r" "-z" "--full-tree" commit))
                        :when (= "blob" type)]
                    [path blob]))
    (let [changes (tree-entries (git "diff-tree" "-r" "-z" "--no-renames" at commit))]
      (doseq [[[_ _ _ _ status] path] changes :when (= "D" status)
              :let [f (io/file files path)]]
        (java.nio.file.Files/deleteIfExists (.toPath f))
        (remove-empty! f files))
      (blobs! files (for [[[_ mode _ blob status] path] changes
                          :when (and (not= "D" status) (not= "160000" mode))]
                      [path blob])))))

(defn- move-to!
  "Make the directory `files` hold the files of `commit`, from those of the commit it held
  (`files-at`)."
  [commit files files-at]
  (when-not (= commit @files-at)
    (move! files @files-at commit)
    (reset! files-at commit)))

(defn- derive-at
  "The pipeline's transactions at `commit`, by today's code, over its files in `files`
  (moved there by `move-to!`); what was learned of a file that did not change since is kept
  (`kept`), and git's history of the files is worked out from where it was (`logged`,
  {:at commit :raw …})."
  [commit files kept logged]
  (let [repo nss/*root*]
    (binding [nss/*root*             (io/file files)
              text/*kept*            kept
              pipeline/*strict*      true
              pipeline/*git-history* (fn [dirs]
                                       (let [{:keys [at raw]} @logged
                                             [hist raw] (pipeline/history-since raw at commit dirs repo)]
                                         (reset! logged {:at commit :raw raw})
                                         hist))]
      (pipeline/build))))

(def ^:private machine
  ;; (what the machine says of itself, whatever the exception: Java gives the first and the
  ;; third as a FileNotFoundException; the files are the replay's own, so none is the commit's)
  ["Too many open files" "No space left on device" "Permission denied"])

(defn- environmental?
  "Whether `e`, thrown while a commit was derived, is a failure of the machine rather than
  of the commit: one marked so (:wiki/environment — git failing), or one whose message is
  the machine's (`machine`). Anything else is the commit's, an IOException included: a
  committed JSON file cut short is an EOFException, and it is so on every machine. (The
  replay's own git calls and file writes are made outside the derivation, and stop it.)"
  [e]
  (some #(or (:wiki/environment (ex-data %))
             (some (fn [m] (str/includes? (str (ex-message %)) m)) machine))
        (take-while some? (iterate ex-cause e))))

(defn- described
  "What a failure says, without where on this machine the files were (`files`, `repo`)."
  [e files repo]
  (let [msg (or (ex-message e) (.getSimpleName (class e)))]
    (reduce (fn [msg dir] (-> msg (str/replace (str dir "/") "") (str/replace (str dir) ".")))
            msg [(io/file files) (io/file (str repo))])))

(defn- read-json [rev path] (json/read-str (git "show" (str rev ":" path))))

(defn- note! [conn commit more]
  (d/transact! conn [(merge {:db/id "datomic.tx" :tx/source "replay" :tx/commit commit} more)]))

(defn- step!
  "Bring in one commit: the page-derived layer's difference, then the LLM layer's entries
  of the commit, then what follows from both (once). -> {:commit :derived? :error
  :asserted :retracted :removed :applied :warnings :ms}."
  [conn {:keys [schema namespaces line position checkout files-at kept logged before]} {:keys [commit paths first?]}]
  (let [start   (System/nanoTime)
        derive? (or first? (some (complement code?) paths))
        ;; what the deriving code kept of a file is forgotten when the file changed (all of
        ;; it where git had to quote a name, or where namespaces.json changed what a link is)
        _       (if (or first? (some #(or (str/starts-with? % "\"") (= "namespaces.json" %)) paths))
                  (do (reset! kept {}) (nss/forget-registry! checkout))
                  ;; (and the listings of the folders it is in)
                  (swap! kept #(apply dissoc % (for [p paths
                                                     f (take-while some? (iterate (fn [^java.io.File f] (.getParentFile f)) (io/file p)))]
                                                 (.getPath (io/file checkout (.getPath ^java.io.File f)))))))
        derived (when derive?
                  (move-to! commit checkout files-at)
                  (try {:txs (derive-at commit checkout kept logged)}
                       (catch Exception e
                         (when (environmental? e) (throw e))
                         {:error (described e checkout nss/*root*)})))
        diff    (cond
                  (:txs derived)
                  (let [{:keys [tx minted] :as diff} (layer/difference @conn schema namespaces (:txs derived) commit
                                                                         {:before (when-not first? @before)})]
                    (reset! before (:wanted diff))
                    (when tx (d/transact! conn tx))
                    (when minted (d/transact! conn minted))
                    (assoc diff :changed? (boolean (or tx minted))))

                  (:error derived)
                  (do (note! conn commit {:tx/label "not derived" :tx/error (:error derived)}) nil))
        here    (position commit)
        ledger  (ledger/catch-up! conn {:schema schema :namespaces namespaces
                                        :line (vec (take-while #(<= (position (:commit %) -1) here) line))})
        derived-warnings (when (or (:changed? diff) (pos? (:applied ledger)))
                           (layer/retype! conn schema namespaces))]
    (cond-> {:commit   commit
             :derived? (boolean (:txs derived))
             :applied  (:applied ledger)
             :warnings (cond-> (into (vec (:warnings ledger)) derived-warnings)
                         (pos? (:unfit diff 0))
                         (conj (str (:unfit diff) " references of the files name nothing the schema can hold: left out")))
             :ms       (quot (- (System/nanoTime) start) 1000000)}
      diff             (merge (select-keys diff [:asserted :retracted :removed :unfit]))
      (:error derived) (assoc :error (:error derived)))))

;; ------------------------------------------------------------------------ the replay

(defn- vocabulary!
  "An empty store's first transaction: the schema's own entities."
  [conn schema]
  (when-not (seq (d/datoms @conn :aevt :attr/ident))
    (g/load-base! conn (g/vocabulary schema) {:schema schema :base []})))

(defn replay!
  "Bring the store of `conn` along `to`'s first-parent line (HEAD), a commit at a time,
  from `from` (the graph's origin) — the way every store is made (facts#34ac88ed), and
  the way one is brought on from where it is. The store's schema, and namespaces.json,
  are those of `present` (HEAD): the code that derives every commit is the present one,
  and its schema goes with it (a schema's own history is its migrations'). The files are
  written in a temporary directory, removed after. `progress` is called with each
  commit's report. With `check?`, the store is compared at the end with what `to`'s files say,
  derived again from nothing (wiki.graph.layer/drift).

  A store that holds a transaction dated after the first commit's date is refused: its
  history would go backwards (one written by the clock, after the commits it is brought
  on from). One a replay brought along the line before `from` goes on instead from the
  date a replay of the whole line gives the commit before `from`, where a clock that went
  backwards had it held forward. -> {:from :to :commits n :derived n
  :failed [report] :applied n :ms, :drift {:missing n :extra n} or {:error \"…\"} where
  checked}."
  [conn {:keys [from to present progress check?] :or {to "HEAD" present "HEAD" progress (fn [_])}}]
  (let [to         (commit-of to)
        from       (if from (commit-of from) (or (origin to) (fail "there is no graph on the first-parent line of " to)))
        schema     (read-json present "graph/schema.json")
        namespaces (read-json present "namespaces.json")
        last-date  (ffirst (d/q '[:find (max ?when) :where [?t :tx/source] [?t :db/txInstant ?when]] @conn))
        ;; (a store a replay brought along the line before `from` goes on from the date a
        ;; replay of the whole line gives the commit before it, which may be later than
        ;; `from`'s own where a clock went backwards; such a store's last date is one of
        ;; those the whole line's replay gives — a commit of code only writes nothing)
        began      (origin to)
        line-dates (when (and last-date began (not= from began)) (map :date (history began (str from "^"))))
        floor      (when (some #{last-date} line-dates) (last line-dates))
        commits    (history from to floor)
        position   (into {} (map-indexed (fn [i c] [(:commit c) i])) commits)
        _          (when (and last-date (.before ^Date (:date (first commits)) ^Date last-date))
                     (fail "the store holds a transaction of " (.toInstant ^Date last-date) ", after "
                           (subs (:commit (first commits)) 0 8) " (" (.toInstant ^Date (:date (first commits)))
                           "): replayed onto it, its history would go backwards"))
        tmp        (.toFile (java.nio.file.Files/createTempDirectory "wiki-replay" (make-array java.nio.file.attribute.FileAttribute 0)))
        checkout   (str tmp "/files")
        dated      (Dated. conn (atom (first commits)))
        env        {:schema schema :namespaces namespaces :line (ledger/line to) :position position
                    :checkout checkout :files-at (atom nil) :kept (atom {}) :logged (atom {:at nil :raw {}}) :before (atom nil)}
        start      (System/nanoTime)]
    (try
      (vocabulary! dated schema)
      (let [reports (reduce (fn [out [i c]]
                              (reset! (.-at dated) c)
                              (let [r (step! dated env (assoc c :first? (zero? i)))]
                                (progress r)
                                (conj out r)))
                            [] (map-indexed vector commits))]
        (cond-> {:from    from
                 :to      to
                 :commits (count reports)
                 :derived (count (filter :derived? reports))
                 :failed  (filterv :error reports)
                 :applied (reduce + (map :applied reports))
                 :ms      (quot (- (System/nanoTime) start) 1000000)}
          check?
          (assoc :drift (try
                          ;; (`to`'s files, derived from nothing: none of what the replay kept)
                          (move-to! to checkout (:files-at env))
                          (nss/forget-registry! checkout)
                          (let [txs (derive-at to checkout (atom {}) (atom {:at nil :raw {}}))]
                            (update-vals (layer/drift @conn schema txs) count))
                          (catch Exception e
                            (when (environmental? e) (throw e))
                            {:error (described e checkout nss/*root*)})))))
      (finally
        (delete-tree! tmp)))))

(defn make!
  "A new store, made by replaying `to`'s first-parent line from the beginning of the graph
  (facts#07747290): a connection to an empty one the engine makes for the schema at `to`.
  -> [conn report]."
  ([] (make! {}))
  ([{:keys [present] :or {present "HEAD"} :as opts}]
   (let [conn (d/create-conn (:ds (g/vocabulary (read-json present "graph/schema.json"))))]
     [conn (replay! conn opts)])))

;; ------------------------------------------------------------------------- comparing

(defn fingerprint
  "A store as one hash: every datom (entity, attribute, value, transaction) in index
  order, and every transaction's date where the engine keeps one. Two replays of the same
  history are the same store when their fingerprints are equal."
  [db]
  (let [md (MessageDigest/getInstance "SHA-256")
        add (fn [x] (.update md (.getBytes (pr-str x) "UTF-8")))]
    (doseq [{:keys [e a v tx]} (d/datoms db :eavt)] (add [e a v tx]))
    (doseq [row (sort (d/q '[:find ?t ?when :where [?t :db/txInstant ?when]] db))] (add row))
    (format "%064x" (BigInteger. 1 (.digest md)))))

;; ------------------------------------------------------------------------- the command

(def cli-spec
  "Structured CLI specification for `wiki replay`."
  {:doc "make a store by replaying the graph's history along the first-parent line (in memory, or a Datahike store on disk)"
   :positionals []
   :options [{:long "--from" :arg "REV" :doc "the first commit (default: where the graph began)"}
             {:long "--to" :arg "REV" :doc "the last commit (default: HEAD)"}
             {:long "--store" :arg "DIR" :doc "make a Datahike store with history in DIR, which must not hold one (run with the :datahike alias)"}
             {:long "--check" :doc "compare the store at the end with what the last commit's files say, derived again"}
             {:long "--allow-failed" :doc "exit 0 even where a commit could not be derived (it is recorded in the store)"}
             {:long "--quiet" :doc "no line for each commit"}]})

(defn- datahike [f] (or (requiring-resolve (symbol "co.fwoar.moldable.db.datahike" f))
                        (fail "--store needs Datahike: clojure -M:datahike:run replay …")))

(defn- size-of [dir] (reduce + (map #(.length ^java.io.File %) (filter #(.isFile ^java.io.File %) (file-seq (io/file dir))))))

(defn run
  "The replay command. -> exit code."
  [args]
  (cli/handle!
   "replay" cli-spec args
   (fn [{:keys [opts]}]
     (let [to     (or (opts "--to") "HEAD")
           schema (:ds (g/vocabulary (read-json "HEAD" "graph/schema.json")))
           dir    (opts "--store")
           conn   (if dir
                    (let [config {:store {:backend :file :path (.getAbsolutePath (io/file dir)) :id (random-uuid)} :keep-history? true}]
                      (when (and (.exists (io/file dir)) (seq (.list (io/file dir))))
                        (fail dir " is not empty: a store is made here from nothing (bringing one on is ticket:7d4565a9's)"))
                      ;; (Datahike's own log says each write: not here)
                      (some-> (requiring-resolve 'taoensso.timbre/set-min-level!) (apply [:warn]))
                      ((datahike "connect") config schema))
                    (d/create-conn schema))
           report (try
                    (replay! conn {:from (opts "--from") :to to :check? (opts "--check")
                                   :progress (fn [{:keys [commit ms error] :as r}]
                                               (when-not (opts "--quiet")
                                                 (println (str (subs commit 0 8) " " ms " ms"
                                                               (if error (str " not derived: " error)
                                                                   (str " +" (:asserted r 0) " -" (:retracted r 0)
                                                                        " llm " (:applied r)))))))})
                    (finally (when dir ((datahike "release") conn))))]
       (println (str "replayed " (:commits report) " commits (" (subs (:from report) 0 8) ".." (subs (:to report) 0 8) "), "
                     (:derived report) " derived, " (:applied report) " entries of graph/llm, in "
                     (format "%.1f" (/ (:ms report) 1000.0)) " s"))
       (doseq [{:keys [commit error]} (:failed report)]
         (println (str "not derived at " (subs commit 0 8) ": " error)))
       (when-not dir
         (println (str (count (d/datoms @conn :eavt)) " datoms, fingerprint " (fingerprint @conn))))
       (when dir (println (str "store: " dir ", " (quot (size-of dir) 1024) " KB")))
       (when-let [{:keys [missing extra error]} (:drift report)]
         (println (if error
                    (str "against the files: they cannot be derived: " error)
                    (str "against the files: " missing " facts missing, " extra " extra"))))
       (cond
         (let [{:keys [missing extra error]} (:drift report)] (or error (pos? (or missing 0)) (pos? (or extra 0)))) 1
         (and (seq (:failed report)) (not (opts "--allow-failed"))) 1
         :else 0)))))
