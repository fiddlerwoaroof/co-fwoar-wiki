(ns wiki.graph.present
  "The graph as this checkout has it, from the store, kept in graph/db.json (wiki page
  graph-store, \"The graph a command reads\"; ticket:eb90c844, facts#53d918f0,
  facts#34ac88ed).

  **Nothing is rebuilt from the files.** The graph lives in the clone's Datahike store
  (wiki.graph.branches): each commit is applied to it once, by the replay, and what the
  checkout has besides — commits the store has not reached, and what is not committed — is
  laid over it without being written (wiki.graph.overlay). So bringing the graph up to date
  is two steps:

  1. **Apply what is pending** (`apply!`): the store of the branch checked out brought to
     its head (wiki.graph.merge/along!: every merge still to come compared first, then the
     replay, wiki.graph.forward); the store is made where the clone has none, by a replay from
     the graph's origin. Then the store is tidied (wiki.graph.branches/tidy!,
     facts#9699d1e5). A merge whose two sides conflict is not applied; another process
     bringing the store on is not waited for unless asked (`:wait?`): what it has not
     applied yet is laid over instead.
  2. **Read it** (`rebuild!`): the store's value at the checkout's commit, the working tree
     laid over it, exported as graph/db.json — datascript's form, which the portable sides
     read: the browser, the edge Worker, the native core, node (facts#cb1182d3: they hold
     the present, and ask the server for the past). The JVM serves the store's value itself
     (`snapshot`), cut as the file is: one store serves the present and the past
     (facts#dc62f59f).

  `ensure!` does both only where graph/db.json is not already the present: what it was made
  from — the commit checked out, and what of the working tree the graph is derived from —
  is recorded in it, and asked of git again (`key-now`) before anything is opened.

  **Where there is no store to read** — GRAPH_STORE=datascript (wiki.graph.engine, the one
  switch), a directory that is not a git repository or has no graph in its history yet (a
  knowledge base `wiki init` just made) — the graph is folded from the files
  (wiki.graph.core/build-db), as it was built before there were stores, and graph/db.json
  is read into memory."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.graph.core :as g]
            [wiki.graph.engine :as engine]
            [wiki.graph.overlay :as overlay]
            [wiki.env :as env]
            [wiki.log]
            [wiki.graph.pipeline :as pipeline]
            [wiki.ask-runs :as ask-runs]
            [wiki.task-runs :as task-runs]
            [wiki.cleanups :as cleanups]
            [wiki.peers :as peers]
            [wiki.ingest :as ingest]
            [wiki.namespaces :as nss])
  (:import (java.io File RandomAccessFile)
           (java.net JarURLConnection URL)
           (java.nio.file CopyOption Files StandardCopyOption)
           (java.security MessageDigest)
           (java.time Instant)
           (java.time.temporal ChronoUnit)))

(defn- read-json [& path] (json/read-str (slurp (apply nss/file path))))

(defn- git* [& args]
  ;; (no optional locks: several sessions share a checkout, and a `git status` that
  ;; refreshes the index would make another's `git add` fail on index.lock)
  (apply sh/sh "git" "--no-optional-locks" "-c" "core.quotepath=false" (concat args [:dir (str nss/*root*)])))

(defn- store-fn
  "A function of the store's namespaces, loaded when first asked (they need Datahike)."
  [sym]
  (requiring-resolve sym))

(defn- quietly
  "Call `f` with the store's libraries saying only warnings (they say every write at
  :debug; wiki.log)."
  [f]
  (wiki.log/quietly :warn (f)))

(defn head
  "The commit checked out, or nil (not a git repository, or no commit yet)."
  []
  (let [{:keys [exit out]} (git* "rev-parse" "-q" "--verify" "HEAD")]
    (when (zero? exit) (str/trim out))))

(defn- sha1 [^String s]
  (let [md (MessageDigest/getInstance "SHA-1")]
    (apply str (map #(format "%02x" %) (.digest md (.getBytes s "UTF-8"))))))

(defn- stamp
  "A line for each file under `dir` (a File): its path below `base`, size and time; \"\"
  where there is none. A file changed is another stamp, its contents unread."
  [^File base ^File dir]
  (let [b (.length (str (.getPath base)))]
    (str/join "\n" (for [^File f (sort-by #(.getPath ^File %) (filter #(.isFile ^File %) (file-seq dir)))]
                     (str (subs (.getPath f) (min b (count (.getPath f)))) " " (.length f) " " (.lastModified f))))))

(def program-prefixes
  "Where on the classpath the program keeps what the graph is derived by: the wiki's code
  and its resources (the UI documents and views it ships, wiki/ui/), and the libraries'
  (co.fwoar: the moldable framework's own documents, its meta transaction)."
  ["wiki/" "co/fwoar/"])

(defn program-identity
  "A hash of what the graph is derived by besides the knowledge base's files: every entry of
  the classpath under `program-prefixes` (a directory's files by path, size and time; a
  jar by its own), and the knowledge base's plugins/. A change to the deriving code, to a
  UI the program ships or to a plugin is another identity, though git says nothing changed."
  ([] (program-identity (enumeration-seq (.getResources (clojure.lang.RT/baseLoader) "wiki/"))
                        (enumeration-seq (.getResources (clojure.lang.RT/baseLoader) "co/fwoar/"))))
  ([& url-seqs]
   (sha1 (str/join "\n"
                   (concat
                    (for [^URL u (sort-by str (distinct (apply concat url-seqs)))]
                      (case (.getProtocol u)
                        "file" (let [d (io/file (.toURI u))] (str u "\n" (stamp d d)))
                        "jar"  (let [f (io/file (.toURI (.getJarFileURL ^JarURLConnection (.openConnection u))))]
                                 (str u " " (.length f) " " (.lastModified f)))
                        (str u)))
                    [(str "plugins\n" (stamp (nss/file "plugins") (nss/file "plugins")))])))))

(defn local-state
  "A hash of what the graph is derived from that git does not hold: the ingest queue
  (wiki.ingest, gitignored local state the pipeline loads), the Ask runs
  (wiki.ask-runs, local state beside it), the task runs (wiki.task-runs) and what their
  worlds' cleanups came to (wiki.cleanups), the shared lists
  (wiki.peers) and the stage
  (wiki.graph.stage, laid over every reading)."
  []
  (let [d (nss/file ingest/state-dir "queue")
        a (nss/file ask-runs/dir)
        t (nss/file task-runs/dir)
        c (nss/file cleanups/dir)
        s (nss/file overlay/stage)]
    (sha1 (str (stamp d d) "\n" (if (.isFile s) (str (.length s) " " (.lastModified s)) "")
               ;; (said only where there are runs: a key made before them is the same)
               (let [runs (stamp a a)] (when (seq runs) (str "\nasks\n" runs)))
               (let [runs (stamp t t)] (when (seq runs) (str "\ntask runs\n" runs)))
               (let [cs (stamp c c)] (when (seq cs) (str "\ncleanups\n" cs)))
               (let [lists (str/join "\n" (for [^File f (peers/files)] (str (.getName f) " " (.length f) " " (.lastModified f))))]
                 (when (seq lists) (str "\nlists\n" lists)))))))

(defn store-place
  "The directory the clone's stores are in (wiki.graph.branches/place, asked without
  loading Datahike), or nil outside a git repository."
  ^File []
  (if-let [given (env/get "WIKI_STORE")]
    (io/file given)
    (let [{:keys [exit out]} (git* "rev-parse" "--git-common-dir")]
      (when (zero? exit)
        (let [common (io/file (str/trim out))]
          (io/file (if (.isAbsolute common) common (io/file (str nss/*root*) (str common))) "wiki-store"))))))

(defn- store-identity
  "Which store a snapshot is read from, asked without opening it: its place and the ids
  of the stores there (a store made again has another)."
  []
  (if-let [p (when (engine/datahike?) (store-place))]
    (str (.getAbsolutePath p) " " (str/join "," (sort (for [^File f (or (.listFiles p) [])
                                                            :when (and (.isDirectory f) (re-matches #"[0-9a-f-]{36}" (.getName f)))]
                                                        (.getName f)))))
    ""))

(defn key-now
  "What graph/db.json would be made from now: {\"engine\" (GRAPH_STORE's: wiki.graph.engine)
  \"head\" (the commit checked out) \"status\"
  (a hash of what git says of the working tree where the graph is derived from, with the
  size and time of each file it names: a file edited again is another state) \"local\"
  (`local-state`: what the graph is derived from that git does not hold) \"program\"
  (`program-identity`) \"store\" (which store)}. Nothing is derived, and the store is not
  opened. nil outside a git repository."
  []
  (when-let [h (head)]
    (let [{:keys [exit out]} (apply git* "status" "--porcelain=v1" "-z" "--untracked-files=all" "--" (overlay/derived-from))]
      (when (zero? exit)
        {"engine"  (engine/named)
         "head"    h
         "status"  (sha1 (str out
                              (str/join "\n" (for [entry (str/split out #"\u0000")
                                                   :when (> (count entry) 3)
                                                   :let [f (nss/file (subs entry 3))]]
                                               (str (.length f) " " (.lastModified f))))))
         "local"   (local-state)
         "program" (program-identity)
         "store"   (sha1 (store-identity))}))))

(def key-names "What `key-now` names." ["engine" "head" "status" "local" "program" "store"])

;; ------------------------------------------------------------------------ the snapshot

(defn snapshot-file ^java.io.File [] (nss/file "graph" "db.json"))

(defn recorded
  "What graph/db.json says it was made from (`write!`'s \"present\"), or nil: there is
  none, or it was made by an older program. Read without parsing the whole file: it is
  written first."
  []
  (let [f (snapshot-file)]
    (when (.isFile f)
      (with-open [r (java.io.PushbackReader. (io/reader f) 64)]
        ;; {"present": {...}, ...: the first value is read alone
        (let [buf (char-array 4096)
              n   (.read r buf)
              s   (if (pos? n) (String. buf 0 n) "")]
          (when (str/starts-with? s "{\"present\":")
            (let [end (loop [i 11, depth 0, in-str? false, esc? false]
                        (when (< i (count s))
                          (let [c (.charAt s i)]
                            (cond
                              esc?               (recur (inc i) depth in-str? false)
                              (and in-str? (= c \\)) (recur (inc i) depth in-str? true)
                              (= c \")            (recur (inc i) depth (not in-str?) false)
                              in-str?            (recur (inc i) depth in-str? false)
                              (= c \{)           (recur (inc i) (inc depth) in-str? false)
                              (= c \})           (if (= depth 1) (inc i) (recur (inc i) (dec depth) in-str? false))
                              :else              (recur (inc i) depth in-str? false)))))]
              (when end (json/read-str (subs s 11 end))))))))))

(defn- move-over! [^java.io.File tmp ^java.io.File f]
  (Files/move (.toPath tmp) (.toPath f)
              (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))

(def ^:private tx0 "The first transaction number (datascript's and Datahike's)." 0x20000000)

(def ^:private store-only
  "What a transaction says of itself that only the store reads: a mark's Datahike commit and
  generation (a client names its copy by present.identity)."
  #{:tx/store-commit :tx/generation})

(defn- kept-txs
  "The transactions of `db` (either engine's) a portable side reads (`portable`): a set of
  their ids. Walks every datom."
  [db]
  (let [datoms  (d/datoms db :eavt)
        schema  (:schema db)
        ref?    (fn [a] (= :db.type/ref (get-in schema [a :db/valueType])))
        tx?     (fn [e] (>= e tx0))
        of-tx   (group-by :e (filter #(tx? (:e %)) datoms))
        attr    (fn [t a] (some #(when (= a (:a %)) (:v %)) (of-tx t)))
        commits (into (sorted-set) (filter #(attr % :tx/commit)) (keys of-tx))
        seeds   (into #{}
                      (comp (remove #(tx? (:e %)))
                            (mapcat (fn [{:keys [a v tx]}] (if (and (ref? a) (int? v) (tx? v)) [tx v] [tx]))))
                      datoms)
        seeds   (into seeds (filter #(attr % :tx/basis)) (keys of-tx))
        ;; (what a kept transaction refers to, kept too: an amendment's target)
        kept    (loop [kept seeds, todo (vec seeds)]
                  (if-let [t (peek todo)]
                    (let [new (into [] (comp (filter (fn [{:keys [a v]}] (and (ref? a) (int? v) (tx? v) (not (kept v)))))
                                             (map :v))
                                    (of-tx t))]
                      (recur (into kept new) (into (pop todo) new)))
                    kept))
        anchors (for [t kept
                      x [(when-not (commits t) (first (rsubseq commits < t)))
                         (when (and (attr t :tx/file) (not (commits t))) (inc t))]
                      :when x]
                  x)
        kept    (into kept anchors)]
    kept))

(def ^:private engine-own
  "Where the ids of what Datahike keeps for itself begin (its schema's entities): above any
  transaction's, never cut (co.fwoar.moldable.db.datahike)."
  2000000000)

(defn- shown
  "What a portable side reads, of a graph whose transactions `kept` are (`kept-txs`): a
  predicate of a datom — every fact, and of the transactions only those kept, less what only
  the store reads of them."
  ([kept] (shown kept nil))
  ([kept top]
   ;; (`top`: the last transaction of the value read; one laid over it later — the server's
   ;; own writes — is read whole)
   (fn [{:keys [e a]}] (or (< e tx0) (>= e engine-own) (and top (> e top))
                           (and (contains? kept e) (not (store-only a)))))))

(defn portable
  "`db` (datascript's) cut to what a portable side reads of it: every fact that stands, and of
  the transactions only those it is asked about — one that asserted a fact that stands, or
  that one refers to (:tx/amends), or that names the pages a judgment was made on
  (:tx/basis, which the staleness check reads), and the transaction before each of them
  that names a commit (a fact's commit is its transaction's, or that of the last before it
  that names one: wiki.graph.said/commit-of), and a file's own after the refs it minted. The
  rest — marks, superseded and derived transactions — is the store's bookkeeping, read by
  the server for the past. What only the store reads of a transaction (`store-only`) is
  left out."
  ([db] (portable db (kept-txs db)))
  ([db kept]
   (d/from-datoms (filter (shown kept) (d/datoms db :eavt)) (:schema db))))

(defn served-value
  "A value read from the store with the rest laid over (Datahike's), read as `portable` cuts
  a snapshot: through a filter that leaves out the store's bookkeeping
  (co.fwoar.moldable.db/filtered), nothing copied — so the JVM serves the datoms
  graph/db.json holds, and the server draws what the browser, the native core and a share's
  mirror draw from the file. `kept` is `kept-txs`'s answer."
  [db kept]
  (d/filtered db (shown kept (:max-tx db))))

(defn- stats-of
  "What graph/db.json says of the graph it holds (\"stats\")."
  [db warnings]
  (let [s (g/stats db)
        n (fn [q] (or (d/q q db) 0))]
    {"datoms"       (:datoms s)
     "nodes"        (:nodes s)
     "wiki_pages"   (:wiki-pages s)
     "typed_pages"  (:typed-pages s)
     "pipeline_txs" (n '[:find (count ?t) . :where [?t :tx/source "pipeline"]])
     "llm_txs"      (n '[:find (count ?t) . :where [?t :tx/source "llm"] [?t :tx/file]])
     "warnings"     (count warnings)}))

(defn write!
  "Write graph/db.json: {present, built, schema, stats, db} — `present` first, what it was
  made from (`key-now`, where it came from, whether it is the whole of the present:
  `complete`, and when it was written: `built`), so that it can be asked without reading
  the rest. Written beside and moved over: a reader never sees half of it, and two writers
  leave one whole file. -> {:stats :built :db (what was written: datascript's, in memory)}"
  [db {:keys [schema present warnings kept]}]
  (let [;; (in memory, datascript's: what is written)
        db    (if kept (portable db kept) (portable db))
        stats (stats-of db warnings)
        built (str (.truncatedTo (Instant/now) ChronoUnit/MILLIS))
        f     (snapshot-file)
        _     (io/make-parents f)
        ;; (a file of this write's own: two writers of one process — the server's cleanup
        ;; and a request refreshing the snapshot — must not share one, or the second's move
        ;; finds it gone)
        tmp   (java.io.File/createTempFile (str ".db.json." (.pid (java.lang.ProcessHandle/current)) ".") ".tmp" (.getParentFile f))]
    (with-open [w (io/writer tmp :encoding "UTF-8")]
      (json/write {"present" (assoc present "built" built)
                   "built"   built
                   "schema"  schema
                   "stats"   stats
                   "db"      (d/serializable db)}
                  w :escape-unicode false :escape-slash false))
    (move-over! tmp f)
    {:stats stats :built built :db db}))

;; ------------------------------------------------------------------------- the store

(def ^:dynamic *open-timeout-ms*
  "How long a store is given to open. Datahike, asked whether a damaged store exists, may
  never answer: past this it is taken for one that cannot be read."
  60000)

(def ^:private datascript-why "GRAPH_STORE=datascript: there is no store, the graph is folded from the files")

(defn- open-store
  "The clone's store, made where there is none when `create?`. nil under
  GRAPH_STORE=datascript or outside a git repository. Throws where it does not open in `*open-timeout-ms*` (a store that is not
  being made: making one takes the lock, which another's run may hold)."
  [create?]
  (when (and (engine/datahike?) (head))
    (let [open (store-fn 'wiki.graph.branches/open)
          ;; (opened first as it is)
          had  (future (quietly #(open {})))
          s    (deref had *open-timeout-ms* ::timeout)]
      (when (= ::timeout s)
        (future-cancel had)
        (throw (ex-info (str "it did not open in " (quot *open-timeout-ms* 1000) " s") {:wiki/error true})))
      (or s (when create? (quietly #(open {:create? true})))))))

(defn- close-store [store]
  (when store (quietly #((store-fn 'wiki.graph.branches/close) store))))

(defn- has-graph?
  "Has the commit checked out a graph (graph/llm: once there, it stays)?"
  []
  (let [{:keys [exit out]} (git* "ls-tree" "-d" "HEAD" "graph/llm")]
    (and (zero? exit) (not (str/blank? out)))))

(defn- no-store?
  "Can there be no store here to read the graph from? Then it is folded from the files."
  []
  (or (not (engine/datahike?)) (nil? (head)) (not (has-graph?))))

(defn apply!
  "Apply what is pending to the store of the branch checked out (see the namespace): the
  store made where the clone has none, unless `make?` is false (a command that only reads
  the graph does not start the replay of the whole history: it is folded meanwhile). With
  `wait?` another process's run is waited for; without, it is left to finish and nothing
  is applied here (:busy).
  -> {:applied [commits] :rewound :conflicts [...] :busy? :tidy :skipped (why nothing was
  tried) :error (what failed: the graph is then read with the rest laid over)}"
  [{:keys [wait? make? recheck] :or {make? false}}]
  (let [branch (when (engine/datahike?) ((store-fn 'wiki.graph.branches/current-branch)))]
    (cond
      (not (engine/datahike?)) {:skipped datascript-why}
      (nil? (head))     {:skipped "not a git repository, or no commit yet"}
      (nil? branch)     {:skipped "no branch is checked out (a commit is): nothing is applied, the rest is laid over"}
      (not (has-graph?)) {:skipped "nothing on this line has a graph yet"}
      :else
      (let [store (try (open-store make?) (catch Exception e {::error (str "it could not be opened: " (or (ex-message e) (str e)))}))]
       (cond
        (::error store) {:error (::error store)}
        store
        (try
          (quietly
           (fn []
            (let [conn  ((store-fn 'wiki.graph.branches/connection) store branch)
                  at    (when conn ((store-fn 'wiki.graph.branches/at) @conn))
                  ;; (nothing pending, asked without the lock or git's line: the store's
                  ;; last mark is the commit checked out, and nothing was written after it)
                  ;; (what another process did while this one waited is not done again:
                  ;; asked again with the lock held)
                  run   (fn [] (if (and recheck (recheck)) :current ((store-fn 'wiki.graph.merge/along!) store branch)))
                  out   (cond
                          (and (:exact? at) (= (:commit at) (head))) {:brought [] :conflicts []}
                          wait? ((store-fn 'wiki.graph.branches/locked) store run)
                          :else ((store-fn 'wiki.graph.branches/try-locked) store run))]
              (case out
                :busy    {:busy? true}
                :current {:current? true}
                (let [{:keys [brought conflicts rewound]} out
                      wrote? (or (seq brought) rewound)]
                  (cond-> {:applied (vec brought) :conflicts (vec conflicts)}
                    rewound (assoc :rewound rewound)
                    ;; (the write done: what is gone retired, what is due collected)
                    wrote?  (assoc :tidy ((store-fn 'wiki.graph.branches/tidy!) store))))))))
          ;; (whatever the store says: the graph is read with the rest laid over, and the
          ;; snapshot is not the whole of the present)
          (catch Exception e {:error (or (ex-message e) (str e))})
          (finally (close-store store)))
        :else
        {:skipped "the clone has no store yet: bin/wiki build-index --make makes it, by a replay of the graph's history"})))))

;; ---------------------------------------------------------------------------- reading

(defn- fold
  "The graph folded from the files (wiki.graph.core/build-db): where there is no store."
  [schema namespaces]
  (let [txs   (pipeline/build)
        times (into {} (pipeline/llm-times))
        ;; the stage last, laid over as it is over a store (wiki.graph.stage)
        files (for [rel (cond-> (vec (pipeline/llm-files)) (.isFile (nss/file overlay/stage)) (conj overlay/stage))]
                (try {:file rel :data (read-json rel) :committed (times rel)}
                     (catch Exception e {:warning (str rel ": invalid JSON (" (ex-message e) ") — skipped")})))
        {:keys [db warnings]} (g/build-db {:schema schema :namespaces namespaces :pipeline txs
                                           :llm-files (remove :warning files)})]
    {:db db :warnings (into (vec (keep :warning files)) warnings)}))

(defn read-present
  "Call `f` with the graph as this checkout has it: the store's value with the rest laid
  over it, or the fold where no store reaches the checkout — while the store is open (a
  value of it is read from the disk as it is asked). -> what `f` answers. `f` is given
  {:db :past (read from the store: the value `db` is laid over, which keeps the history)
  :warnings :from (\"store\" | \"files\") :identity (the store's: what a client's copy
  is named by) :overlay? :stopped-at (a merge whose sides conflict: nothing after the
  store's commit is laid over) :why (where folded)}"
  [{:keys [schema namespaces]} f]
  (let [store (try (open-store false) (catch Exception e {::unreadable (str "it could not be opened: " (or (ex-message e) (str e)))}))
        read-error (::unreadable store)
        _     (when read-error
                (binding [*out* *err*]
                  (println (str "wiki: the store at " (store-place) " could not be read (" read-error "): folded from the files"))))
        store (when-not read-error store)
        why   (cond (not (engine/datahike?)) datascript-why
                    (nil? (head))     "not a git repository, or no commit yet"
                    read-error        "the store could not be read"
                    (nil? store)      "the clone has no store yet")]
    (try
      (if-let [r (when store
                   (try (quietly #((store-fn 'wiki.graph.branches/reading) store {:schema schema :namespaces namespaces
                                                                                   :always? true}))
                        (catch Exception e
                          (let [msg (or (ex-message e) (str e))]
                            (binding [*out* *err*]
                              (println (str "wiki: the store at " (store-place) " could not be read (" msg "): folded from the files")))
                            {:read-error msg}))))]
        (if (:read-error r)
          (f (assoc (fold schema namespaces) :from "files" :why "the store could not be read" :read-error (:read-error r)))
        (f {:db         (:db r)
            :past       (:value r)
            :said       (vec (:said (:overlay r)))
            :store      (some-> (:identity r) :store)
            :store-commit (some-> (:identity r) :commit)
            :from       "store"
            :identity   (some-> (:identity r) (select-keys [:git :tx :generation]))
            :base       (:git (:base r))
            :overlay?   (boolean (:overlay r))
            :stopped-at (:stopped-at r)
            :warnings   (vec (:warnings (:overlay r)))}))
        (f (cond-> (assoc (fold schema namespaces) :from "files" :why (or why "no store reaches this checkout"))
             read-error (assoc :read-error read-error))))
      (finally (close-store store)))))

(defonce ^:private served
  ;; the present this process read from the store, by the graph/db.json it wrote of it
  (atom nil))

(defn laid-file
  "What this checkout's graph/db.json was read as from the store (`rebuild!`): the store and
  its commit the present is laid over, what was laid over it (wiki.graph.overlay/again), the
  transactions a portable side reads, and the stats — so that the present is read again from
  the store in a moment, without deriving anything. Beside the stores (`store-place`, in
  `laid/`), one per checkout (named by its root): never in the working tree, whose state it
  would change. nil outside a git repository."
  ^File []
  (when-let [p (store-place)]
    (io/file p "laid" (str (sha1 (str (.getCanonicalFile (io/file (str nss/*root*))))) ".edn"))))

(defn- write-laid!
  "Write `laid-file` (beside it and moved over, as graph/db.json is)."
  [m]
  (when-let [f (laid-file)]
   (io/make-parents f)
   (let [tmp (File/createTempFile (str ".db.laid." (.pid (java.lang.ProcessHandle/current)) ".") ".tmp" (.getParentFile f))]
    (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
      (spit tmp (pr-str m) :encoding "UTF-8"))
    (move-over! tmp f))))

(defn- read-laid
  "What `laid-file` says, or nil (none, or unreadable)."
  []
  (let [f (laid-file)]
    (when (and f (.isFile f))
      (try (edn/read-string {:readers *data-readers* :default (fn [_ v] v)} (slurp f :encoding "UTF-8"))
           (catch Exception _ nil)))))

(defn rebuild!
  "Read the present (`read-present`) and write it to graph/db.json. `applied` is what
  `apply!` said, recorded with it. -> {:stats :warnings :present :stopped-at :db}. :db is the
  present as this process serves it (`snapshot`): read from the store, the store's value
  with the rest laid over, read through the filter that cuts its bookkeeping
  (`served-value`), which stays readable when the store is closed; folded, the datascript
  value written. Read from the store, what it was read as is written beside it
  (`laid-file`)."
  ([] (rebuild! {}))
  ([{:keys [applied]}]
   (let [k          (key-now)
         schema     (read-json "graph" "schema.json")
         namespaces (nss/all-json)
         no-store?  (no-store?)]
     (read-present
      {:schema schema :namespaces namespaces}
      (fn [r]
        (let [;; (the whole of the present: read from a store that stands at the commit
              ;; checked out, or folded. Otherwise the next command tries again to apply
              ;; what is pending. Folded where a store could be but the clone has none yet
              ;; is as much as a command that only reads can have: build-index makes it.)
              ;; (a store that is there and cannot be read is not the want of one: said, and
              ;; never the whole of the present)
              no-store   (and (= "files" (:from r)) (not no-store?) (not (:read-error r)))
              complete?  (boolean (and (not (:stopped-at r)) (not (:busy? applied)) (not (:error applied))
                                       (not (:read-error r))
                                       (or (not= "store" (:from r)) (= (:base r) (get k "head")))))
              present    (cond-> {"from" (:from r) "complete" complete?}
                           k               (merge k)
                           (:identity r)   (assoc "identity" (update-keys (:identity r) name))
                           (:overlay? r)   (assoc "overlay" true)
                           (:why r)        (assoc "why" (:why r))
                           no-store        (assoc "no_store" true)
                           (:read-error r) (assoc "read_error" (:read-error r) "store_place" (str (store-place)))
                           (:error applied) (assoc "apply_error" (:error applied))
                           (:stopped-at r) (assoc "stopped_at" (:commit (:stopped-at r))))
              store?     (= "store" (:from r))
              kept       (when store? (kept-txs (:db r)))
              value      (if store? (served-value (:db r) kept) (:db r))
              {:keys [stats built db]} (write! (:db r) {:schema schema :present present :warnings (:warnings r) :kept kept})
              value      (if store? value db)
              present    (assoc present "built" built)]
          (when (and store? (:store-commit r))
            (write-laid! {:built built :store (:store r) :store-commit (:store-commit r)
                          :said (:said r) :kept kept :stats stats}))
          (reset! served {:root (str nss/*root*) :db value :past (:past r) :built built :stats stats
                          :schema schema :present present})
          {:stats stats :warnings (:warnings r) :present present :db value :stopped-at (:stopped-at r)}))))))

(defn- file-snapshot
  "graph/db.json read into memory (datascript's, or what co.fwoar.moldable.db/*open* makes
  of it) -> {:db :built :stats :schema :present}. A snapshot node wrote as a replay (\"form\":
  \"replay\") is built from what it holds."
  [^File f]
  (let [snap (json/read-str (slurp f))]
    {:db      (if (= "replay" (get snap "form"))
                (:db (g/build-db {:schema     (get snap "schema")
                                  :namespaces (get snap "namespaces")
                                  :pipeline   (get snap "pipeline")
                                  :llm-files  (for [f (get snap "llm_files")]
                                                {:file (get f "file") :data (get f "data")
                                                 :committed (get f "committed")})}))
                ;; (a node-written snapshot carries no set settings: nils dropped, so that
                ;; datascript's defaults apply)
                (d/from-serializable (into {} (remove (comp nil? val)) (get snap "db"))))
     :built   (get snap "built")
     :stats   (get snap "stats")
     :schema  (get snap "schema")
     :present (get snap "present")}))

(defn- held
  "The present this process read when it wrote graph/db.json as it is now, or read since
  (`snapshot`), or nil."
  [had]
  (let [s @served]
    (when (and s had (= (str nss/*root*) (:root s)) (= (get had "built") (get-in s [:present "built"])))
      (dissoc s :root))))

(defn- from-store
  "The present graph/db.json was read as from the store, read from it again: the store's
  value at the commit `laid-file` names, what was laid over it laid again, read through the
  filter (`served-value`) — nothing derived, and no datom walked. nil where that cannot be:
  no such file, or one of another graph/db.json, or a store or commit that is gone (the file
  is read then)."
  [had]
  (locking served
    (or (held had)
        (let [{:keys [built store said kept stats] :as l} (read-laid)]
          (when (and l (= built (get had "built")) (:store-commit l))
            (when-let [h (open-store false)]
              (try
                (when (= (str (:id h)) (str store))
                  (when-let [base (quietly #((store-fn 'co.fwoar.moldable.db.datahike-versions/at)
                                             h (java.util.UUID/fromString (str (:store-commit l)))))]
                    (let [s {:db      (served-value (overlay/again base said) (set kept))
                             :past    base
                             :built   built
                             :stats   stats
                             :schema  (read-json "graph" "schema.json")
                             :present had}]
                      (reset! served (assoc s :root (str nss/*root*)))
                      s)))
                (finally (close-store h)))))))))

(defn snapshot
  "The present as the JVM reads it -> {:db :built :stats :schema :present}, nil without
  graph/db.json (wiki.web/load-snapshot caches it by the file's version; the commands read
  it through wiki.graph.store/load-db). With GRAPH_STORE=datahike, where the file was read
  from the store, it is **the store's own value** with the rest laid over and its
  bookkeeping filtered out (`served-value`): this process's reading when it wrote the file,
  else read again from the store as the file says it was read (`from-store`: under a second,
  nothing derived) — never the file loaded into a second engine. Otherwise —
  GRAPH_STORE=datascript, a graph folded for want of a store, or one whose store's commit is
  gone — the file read into memory.

  **Datahike is loaded only where it is asked for** (`load?`: the server, which loads it as
  it starts): loading its code takes some twenty seconds in a process that has not, against
  a second or two to read the file, so a command that has not loaded it (nothing to apply)
  reads the file."
  ([] (snapshot {}))
  ([{:keys [load?]}]
   (let [f (snapshot-file)]
     (when (.isFile f)
       (let [had (recorded)]
         (or (held had)
             (when (and (engine/datahike?) (= "store" (get had "from"))
                        (or load? (some? (find-ns 'datahike.api))))
               (from-store had))
             (file-snapshot f)))))))

(defn store-made?
  "Has the clone a store (GRAPH_STORE=datahike, and one made in `store-place`)? Asked
  without opening it."
  []
  (boolean (and (engine/datahike?) (head) (re-find #" [0-9a-f-]{36}" (store-identity)))))

(defn past
  "The store's value that the present is laid over, which keeps the history: the one the
  present is read from (`snapshot`), else read from the store of the checkout's line
  (wiki.graph.branches/reading, nothing laid over) -> a value, or an error saying why there
  is none: GRAPH_STORE=datascript, no store yet, none reaching the checkout. Only the past
  is read from it (wiki.graph.temporal)."
  []
  (let [fail (fn [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))]
    (cond
      (not (engine/datahike?))
      (fail "there is no store with history here: GRAPH_STORE=datascript holds only the present, "
            "folded from the files (GRAPH_STORE=datahike reads the past from the checkout's store)")

      (not (store-made?))
      (fail "there is no store with history here: the clone has no store yet "
            "(bin/wiki build-index --make makes it, by a replay of the graph's history)")

      :else
      (or (:past (snapshot))
          (let [store (open-store false)]
            (try
              (or (when store (:value (quietly #((store-fn 'wiki.graph.branches/reading) store {:overlay? false}))))
                  (fail "there is no store with history here: no store of " (store-place) " reaches this checkout"))
              (finally (close-store store))))))))

(defn current?
  "Is graph/db.json the whole of the present: made from what the checkout has now, with
  nothing that could not be applied? With `make?`, one folded for want of a store is not:
  the store is to be made."
  ([] (current? {}))
  ([{:keys [make?]}]
   (let [had (recorded)]
     (boolean (and had (get had "complete") (not (and make? (get had "no_store")))
                   (let [k (key-now)]
                     (if k
                       (= (select-keys had key-names) k)
                       (= "files" (get had "from")))))))))

(defn- said [{:keys [applied conflicts rewound busy? error skipped tidy]} quiet?]
  (binding [*out* *err*]
    (when busy?
      (println "wiki: another process is bringing the graph's store on: what it has not applied yet is laid over"))
    (when error (println (str "wiki: the graph's store at " (store-place) " could not be brought on (" error "): the rest is laid over")))
    (when (seq conflicts)
      (println (str "wiki: a merge conflicts in the graph; nothing after the store's commit is applied "
                    "(wiki store bring says what, and how it is settled)")))
    (when-not quiet?
      (when rewound (println (str "wiki: the store was put back at " (subs (str (:commit rewound)) 0 8) " (" (:from rewound) "'s)")))
      (when (seq applied) (println (str "wiki: " (count applied) " commit(s) applied to the graph's store")))
      (when (and skipped (not (#{datascript-why "not asked"} skipped))) (println (str "wiki: " skipped)))
      (doseq [{n :name kept :kept} (:swept tidy)]
        (println (str "wiki: the store of " n " (its git branch is gone) is retired as " (subs (str kept) 1))))
      (when-let [e (:error tidy)] (println (str "wiki: the store was written, but tidying it failed: " e))))))

(defn ensure!
  "Make graph/db.json the present, unless it is (`current?`): apply what is pending (unless
  `apply?` is false — the server lays over, and never brings the store on; and with `make?`
  false a clone with no store is not given one), then read and write it. Never fails on what the store says: a store that cannot be brought on is read
  with the rest laid over, and one that cannot be read is folded from the files.
  -> nil where it was the present already, else `rebuild!`'s answer with :applied."
  ([] (ensure! {}))
  ([{:keys [apply? make? wait? quiet? force?] :or {apply? true make? false}}]
   (when (or force? (not (current? {:make? (and apply? make?)})))
     (let [applied (if apply? (apply! {:wait? wait? :make? make?
                                        ;; (waited for, another process may have made it the present)
                                        :recheck (when (and wait? (not force?)) #(current? {:make? make?}))})
                       {:skipped "not asked"})]
       (said applied quiet?)
       (when-not (:current? applied)
        (let [r (rebuild! {:applied applied})]
         (when-let [{:keys [commit]} (:stopped-at r)]
           (binding [*out* *err*]
             (println (str "wiki: the merge " (subs commit 0 8) " conflicts in the graph: what comes after the store's "
                           "commit is not laid over (wiki store bring)"))))
         (assoc r :applied applied)))))))

(defn report
  "Say what `ensure!` did, in a line."
  [r]
  (if (nil? r)
    (println "graph/db.json is the present already (nothing pending, nothing changed)")
    (let [{:keys [stats present warnings]} r]
      (binding [*out* *err*] (doseq [w warnings] (println (str "warning: " w))))
      (println (str "wrote graph/db.json: " (stats "datoms") " datoms, " (stats "nodes") " nodes; "
                    (stats "typed_pages") "/" (stats "wiki_pages") " wiki pages typed by the LLM layer; "
                    (if (= "store" (get present "from"))
                      (str "read from the store at " (subs (str (get-in present ["identity" "git"] "?")) 0 8)
                           (when (get present "overlay") ", the rest of the checkout laid over"))
                      (str "folded from the files (" (get present "why") ")"))
                    (when (seq warnings) (str ", " (count warnings) " warning(s)")))))))

;; ------------------------------------------------------------------------------ the hooks

(defn- hook-lock-file ^File []
  (let [{:keys [exit out]} (git* "rev-parse" "--git-path" "wiki-graph.hook.lock")]
    (when (zero? exit)
      (let [f (io/file (str/trim out))] (if (.isAbsolute f) f (nss/file (str/trim out)))))))

(defn hook!
  "What the git hooks run (scripts/graph-hook.sh: `build-graph --hook`): bring the store on
  and write graph/db.json — never index.md or the search index, tracked or not, which no
  session would own — waiting for another process's run, never making a store. One at a
  time: where another hook's run is waiting or running this one does nothing (that one
  asks again, when it is done, whether the checkout moved meanwhile, and goes round once
  more if it did, up to `rounds` times). -> {:busy? true} or {:rounds n :rebuilt n}."
  ([] (hook! {}))
  ([{:keys [rounds] :or {rounds 5}}]
   (if-let [f (hook-lock-file)]
     (do
       (io/make-parents f)
       (with-open [raf (RandomAccessFile. f "rw")]
         (if-let [held (try (.tryLock (.getChannel raf))
                            (catch java.nio.channels.OverlappingFileLockException _ nil))]
           (try
             (loop [n 1, rebuilt 0]
               (let [before (key-now)
                     r      (ensure! {:wait? true :make? false :quiet? true})
                     rebuilt (cond-> rebuilt r inc)]
                 (if (and (< n rounds) (not= before (key-now)) (not (current?)))
                   (recur (inc n) rebuilt)
                   {:rounds n :rebuilt rebuilt})))
             (finally (.release held)))
           {:busy? true})))
     {:skipped "not a git repository"})))

;; --------------------------------------------------------------------------- the command

(def cli-spec
  "Structured CLI specification for `wiki build-graph`."
  {:doc "apply what is pending to the graph's store and write the present (graph/db.json) — build-index's first step; --from-files folds the graph from the files instead (graph/transactions.json, graph/meta.json and graph/db.json, as before there were stores: to compare, and for node scripts/graph.cjs)"
   :positionals []
   :options [{:long "--from-files" :doc "fold the graph from the files, with no store"}
             {:long "--no-snapshot" :doc "with --from-files: write graph/transactions.json without snapshotting graph/db.json"}
             {:long "--again" :doc "write graph/db.json even where it is the present already: derived and read again, whole"}
             {:long "--make" :doc "make the clone's store where it has none (a replay of the graph's whole history, half an hour on a large one); without, the graph is folded from the files meanwhile"}
             {:long "--hook" :doc "what the git hooks run: wait for the store, one run at a time, never make one (scripts/graph-hook.sh)"}
             {:long "--no-apply" :doc "read the store as it is, the rest laid over: nothing is applied"}
             {:long "--wait" :doc "wait for another process that is bringing the store on"}
             {:long "--strict" :doc "exit non-zero on graph warnings"}
             {:long "--quiet" :doc "suppress warnings on stderr"}]})

(defn run
  "The build-graph command. -> exit code."
  [args]
  (cond
    (some #{"--from-files"} args)
    (pipeline/run (remove #{"--from-files"} args))

    (some #{"--hook"} args)
    (let [r (hook!)]
      (println (str (Instant/now) " " (or (some-> (head) (subs 0 8)) "-") " "
                    (cond (:busy? r) "another hook's run is waiting or running"
                          (:skipped r) (:skipped r)
                          :else (str (:rebuilt r) " snapshot(s) written in " (:rounds r) " round(s)"))))
      0)

    :else
    (let [opts (set args)
          r    (ensure! {:apply? (not (opts "--no-apply")) :wait? (opts "--wait") :quiet? (opts "--quiet")
                         :make? (boolean (opts "--make")) :force? (opts "--again")})]
      (if (opts "--quiet")
        (when r (println (str "wrote graph/db.json: " (get-in r [:stats "datoms"]) " datoms")))
        (report r))
      (if (and (opts "--strict") (seq (:warnings r))) 1 0))))
