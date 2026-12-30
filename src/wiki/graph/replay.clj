(ns wiki.graph.replay
  "A store made from git: the graph's history replayed along its line (the first-parent
  line; on a branch main was merged into, main's and then the branch's own), a commit at a
  time, oldest first (wiki page graph-store; ticket:66da959c, facts#34ac88ed).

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
  is passed over (a merge is one only if the commits it brings are too: they change the
  files' history, whatever the merge's own files). What the deriving code learns of a file is kept while the file is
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
            [wiki.graph.migrate :as migrate]
            [wiki.graph.pipeline :as pipeline]
            [wiki.namespace-set :as nset]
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

(defn- date [^String stamp] (Date/from (.toInstant (OffsetDateTime/parse stamp))))

(defn- described-commits
  "{commit {:parent (its first, or nil) :date}} of `commits`, read in one `git log`."
  [commits]
  (let [{:keys [exit out err]} (sh/sh "git" "log" "--no-walk=unsorted" "--stdin" "--format=%H %P%x09%cI"
                                      :in (str (str/join "\n" commits) "\n") :dir (str nss/*root*))]
    (when-not (zero? exit) (environment "git log: " (str/trim err)))
    (into {} (for [l (str/split-lines out) :when (not (str/blank? l))
                   :let [[ids stamp] (str/split l #"\t")
                         [c p] (str/split ids #" ")]]
               [c {:parent p :date (date stamp)}]))))

(defn- ancestor? [a b] (zero? (:exit (sh/sh "git" "merge-base" "--is-ancestor" a b :dir (str nss/*root*)))))

(defn- has-graph? [commit] (not (str/blank? (git "ls-tree" "-d" commit "graph/llm"))))

(defn line-of
  "The line a store of `to`'s branch passes through, oldest first, from the graph's origin:
  [{:commit :parent :first :date :brings}]. It is the ledger's (wiki.graph.ledger/commits-on-line) —
  main's first-parent line as far as `to` has it, then the branch's own commits — less a
  commit of the branch's own from before main was last merged into it: its files have not
  what main's line has, and what it brought comes with the merge (:brings, the commits passed
  over that a commit brings). On main, and on a branch main was never merged into, it is the
  first-parent line. :parent is the commit before it on the line (whose files it is told
  from), :first its first parent; the origin is the first commit whose files have graph/llm; :date the commit's, held
  back to the one before where a clock went backwards, so that dates never decrease."
  [to]
  (let [all   (vec (reverse (ledger/commits-on-line to)))
        info  (described-commits all)
        kept  (loop [todo all, prev nil, passed [], out []]
                (if-let [c (first todo)]
                  (if (or (nil? prev) (= prev (:parent (info c))) (ancestor? prev c))
                    (recur (next todo) c [] (conj out {:commit c :parent prev :first (:parent (info c)) :brings passed}))
                    (recur (next todo) prev (conj passed c) out))
                  out))
        ;; (graph/llm, once there, stays: the first that has it is found by halving)
        start (loop [lo 0, hi (count kept)]
                (if (< lo hi)
                  (let [mid (quot (+ lo hi) 2)]
                    (if (has-graph? (:commit (kept mid))) (recur lo mid) (recur (inc mid) hi)))
                  lo))]
    (second (reduce (fn [[at out] {:keys [commit] :as c}]
                      (let [^Date d (:date (info commit))
                            d (if (and at (.before d ^Date at)) at d)]
                        [d (conj out (assoc c :date d))]))
                    [nil []] (subvec kept start)))))

(defn origin
  "The commit the graph began with on `to`'s line: the first whose files have graph/llm.
  nil where none has."
  [to]
  (:commit (first (line-of to))))

(defn- changed
  "{commit [paths it changed from the one before it on the line]} for the commits of `line`.
  A merge changes, besides, what the commits it brings to the line changed, though its
  files be those of the commit before it: they are in git's history of those files from
  the merge on, and a page's dates and count of commits are read from that history
  (wiki.graph.pipeline/history-since) — ticket:d220094e."
  [line]
  (let [{:keys [exit out err]} (sh/sh "git" "-c" "core.quotepath=false" "log" "--no-walk=unsorted" "--stdin" "--no-renames"
                                      "--diff-merges=first-parent" "--name-only" "--format=%x01%H %P"
                                      :in (str (str/join "\n" (map :commit line)) "\n") :dir (str nss/*root*))
        _      (when-not (zero? exit) (environment "git log: " (str/trim err)))
        [_ by-git merges]
        (reduce (fn [[c out merges] ^String l]
                  (cond (str/starts-with? l "\u0001") (let [[c & parents] (str/split (subs l 1) #" ")]
                                                        [c (assoc out c []) (cond-> merges (next parents) (conj c))])
                        (str/blank? l) [c out merges]
                        :else [c (update out c conj l) merges]))
                [nil {} #{}] (str/split-lines out))
        ;; (as the pipeline's log counts them: each commit's own changes, a merge's none)
        brought (fn [parent commit]
                  (remove str/blank? (str/split-lines (git "log" "--no-renames" "--name-only" "--format=" (str "^" parent) commit))))]
    (into {} (for [{:keys [commit parent first]} line]
               [commit
                (cond-> (if (and parent (not= parent first))
                          ;; (told from the commit before it on the line, not from its first parent)
                          (vec (remove str/blank? (str/split (git "diff-tree" "-r" "-z" "--name-only" "--no-renames" parent commit) #"\u0000")))
                          (get by-git commit []))
                  (and parent (merges commit)) (-> (into (brought parent commit)) distinct vec))]))))

(defn history
  "The line of `to` (`line-of`, or `line` as it gave it) from `from` (the origin) on, oldest
  first: [{:commit :date :paths :brings}]. :date is as a replay of the whole line gives it;
  :paths what the commit changed from the one before it on the line, and for a merge what
  the commits it brings changed (`changed`)."
  ([from to] (history from to (line-of to)))
  ([from to line]
   (let [from (commit-of from)
         part (vec (drop-while #(not= from (:commit %)) line))]
    (when (empty? part) (fail from " is not on the line of " to))
    (let [paths (changed part)]
      (mapv #(assoc (select-keys % [:commit :date :brings]) :paths (paths (:commit %))) part)))))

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
  "What `git -z` lists, split: [fields path] for each (none where it lists nothing: two
  commits with the same files)."
  [out]
  (let [parts (remove str/blank? (str/split out #"\u0000"))]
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
              pipeline/*local-state* false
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

(defn- shown
  "A file of a commit, read, or nil where the commit has none (or it is not JSON)."
  [rev path]
  (let [{:keys [exit out]} (sh/sh "git" "show" (str rev ":" path) :dir (str nss/*root*))]
    (when (zero? exit) (try (json/read-str out) (catch Exception _ nil)))))

(defn namespaces-at
  "The namespaces of a commit, made as wiki.namespaces makes a checkout's
  (wiki.namespace-set/compose): its own namespaces.json where it has one, else the
  federated wikis its transaction files assert and the program's; and the kinds of
  entity of its graph/types.json."
  [rev]
  (let [{:keys [out]} (sh/sh "git" "grep" "-l" "-F" "\"namespace:" rev "--" "graph/llm" :dir (str nss/*root*))
        files (sort (for [l (str/split-lines out) :when (seq l)] (subs l (inc (count (str rev))))))]
    (nset/compose {:legacy (shown rev "namespaces.json")
                   :datas  (keep #(shown rev %) files)
                   :types  (or (get (shown rev "graph/types.json") "types") {})})))

(defn- names-namespaces?
  "Does a commit's change to `path` bear on its namespaces?"
  [commit path]
  (or (= "namespaces.json" path) (= "graph/types.json" path)
      (and (str/starts-with? path "graph/llm/")
           (let [{:keys [out]} (sh/sh "git" "show" (str commit ":" path) :dir (str nss/*root*))]
             (str/includes? out "\"namespace:")))))

(defn- note! [conn commit more]
  (d/transact! conn [(merge {:db/id "datomic.tx" :tx/source "replay" :tx/commit commit} more)]))

(defn- step!
  "Bring in one commit: the page-derived layer's difference, then the LLM layer's entries
  of the commit, then what follows from both (once). -> {:commit :derived? :error
  :asserted :retracted :removed :applied :warnings :ms}."
  [conn {:keys [schema namespaces line position checkout files-at kept logged before]} {:keys [commit paths first? origin? migrated?]}]
  (let [start   (System/nanoTime)
        ;; (as a whole run decides, wherever the run begins: only the origin is derived for
        ;; itself; a run that begins later begins with nothing kept, and derives a commit only
        ;; when it changed something not code)
        ;; (and after a migration, whatever the commit changed: it retracted what the next
        ;; difference is to write again as the new schema says)
        derive? (or origin? migrated? (some (complement code?) paths))
        ;; what the deriving code kept of a file is forgotten when the file changed (all of
        ;; it where git had to quote a name, or where the namespaces changed what a link is:
        ;; namespaces.json, the types, a transaction naming a namespace)
        _       (if (or first? (some #(or (str/starts-with? % "\"") (names-namespaces? commit %)) paths))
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
                  (let [{:keys [claim tx minted] :as diff} (layer/difference @conn schema namespaces (:txs derived) commit
                                                                               {:before (when-not first? @before)})]
                    (reset! before (:wanted diff))
                    (when claim (d/transact! conn claim))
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

(def derivation-version
  "The version of what a commit derives to. Raised whenever the code would derive a commit
  otherwise than before — another datom, another number — so that a store derived the old
  way is told from one derived the new (`generation`). Nothing but a test holds this rule:
  wiki.graph.forward-test pins the fingerprint of a small history, and fails when what it
  derives to changes until this is raised and the pin is written again.

  2: the UI as the graph has it says more (co.fwoar.moldable.meta: what a document is an
  example of, where it is shown, the props a component must be given — ticket 2a221e57).
  3: sharing's own (the components :share-options and :share-coverage, the command
  share-leave-out, the capability :coverage, share-page's mode and pages left out —
  ticket 816de8e6).
  4: the framework has another component, `:edit` (a value edited in place), so the UI as
  the graph has it holds another entity — ticket 47b81678.
  5: the documents `tickets` and `review` have commands of their own (start, done, drop;
  resolve), which are entities of the graph, and the wiki's table four more effects —
  ticket 70d62a9f.
  6: two commands more in every table, so in the UI as the graph has it — `palette-move`
  (ticket c033c876) and `complete-field` (ticket c425d2f6).
  7: an entry of the log is a node (:node/ref log:<month>#<its heading's id>, type log, its
  text in :log/text) and no longer an entity named by :log/key; the views of a fact and of
  a log entry are parts of the UI — ticket cf14e603.
  8: the UI in the graph has two more capabilities, two more components, a view and a
  document (what is like what: :neighbours, :uncovered — ticket e48e9848).
  9: a page's links, its citations and the paths its Sources name are read from the
  Markdown engine's tree, not by patterns over its text (a link inside a code span or a
  cut table cell is none; one after a code span holding a literal fence is one again —
  ticket f79999f5); and a month's page of the log, linked, is `special`, no entry
  (ticket 15d549be).
  10: the components :tiles and :tree have another prop (:presents, the type of their plain
  values — ticket c52e20c1), so the UI as the graph has it holds two entities more.
  11: the UI in the graph has two more views (text-editor, object-chooser: how a kind of
  value is edited — ticket 5e8ef273), a command in every table (sheet-follow — ticket
  9f5e3fee), and props more (:edit's :current, :field's :decides — tickets dce27dd6,
  9f5e3fee).
  12: the `:toolbar` component has two more props, `:only` and `:idle` (a bar in parts, whose
  items keep their places: the designer's) — ticket d58a77ee.
  13: the component `:button` needs the capability `:commands` (a view's own command is
  labelled by the name its view gives it), an edge of the UI as the graph has it; and a
  view has an edge to each command of its own, :moldable/command — ticket 5b66bfa3.
  14: the wiki's table has four commands and four effects more (the in-place editors'
  buttons as gadgets — ticket 2aebfe13), `highlight` an argument more; the board three
  commands more (give-back, reopen, reopen-dropped) and four views that accept the
  documents' commands — ticket 6c3b73bb; a command's argument may say its slot and its
  :when the argument it asks about — tickets 44fe1cd9, 3d1df84d.
  15: the pages most like one have a command, an address and a document (`similar-current`,
  `show-similar` and two effects in the wiki's table, the document `similar`, a row of the
  route table — ticket 111f6829).
  16: the `:row` component has three more props (`:distribute`, `:gap`, `:min`) and another
  description: its children stand at their own widths unless it says otherwise.
  17: a merge is derived when a commit it brings to the line changed something not code,
  though its own files be those of the commit before it: the page's dates and count of
  commits follow git's history from the merge on, as a build of the commit says, where
  before they waited for the next commit derived — ticket d220094e.
  18: what an attribute graph/schema.json does not declare cannot hold — a collection: the
  meta vocabulary's lists where the file lacks them — is left out (wiki.graph.core/holdable);
  a store is brought to the schema before a replay's first step, and a migration that adds
  an attribute carries over what the store held of it and what the graph/llm files applied
  said of it (wiki.graph.ledger/migrate!).
  19: what the files say that a store holds only as the LLM layer minted it is said again in
  the pipeline's name (wiki.graph.layer/difference), as a build of the files has it — ticket
  d74f7dff.
  20: what a migration applies again of the graph/llm files is named by the commit that
  brought each file (wiki.graph.ledger/migrate!); the step after a migration derives its
  commit, though it changed only code; and an empty store is told its schema in its first
  transaction (wiki.graph.migrate/begin!).
  21: a ref `kind:…` of no namespace is in a namespace of its kind (a frame, a task), and a
  record that names no file is of the type of its own attributes (a slot); a world's frame
  is of its stereotype's type, the stereotypes being types laid over the lattice
  (presentation-types-and-prototypes; facts#66dbe65f, facts#5050573a).
  22: what is said again in the pipeline's name (19) is first taken back in a transaction of
  its own, \"taken from what was minted\": in one, retracted and asserted again, Datahike
  (0.8) keeps the fact as said by the transaction that said it before.
  23: the UI in the graph has a document and three views more (`asks`, `ask-run-brief`,
  `ask-run-card`, `tool-call-brief`: the Ask runs as objects — ticket 8d3c15b8) and the
  invented example run the program ships (`ask-run:example`, its tool calls): program data,
  in every commit's derivation as the UI documents are. The runs recorded in
  .wiki-ingest/asks/ are local state: laid over a reading, never derived into a commit
  (pipeline/*local-state*). 24: the framework ships a document of its own, `designer` (the
  designer's frame as a UI document — ticket 100782d4), so the moldable UIs a commit derives
  to include it. 25: the health report has two checks more, `worlds-to-retire` and
  `failing-validators` (the frame harness's workers — ticket 2e328aca), so every commit
  derives their check entities. 26: an attribute's moves are declared in the schema and
  derived as move entities (`move-def`, :move/* — ticket e55c0e87), with the built-in
  views `object-moves` and `move-values`; /graph is the built-in document `graph`
  (ticket bb09a1a9); the framework's command table gains `query-run`. 27: the built-in
  view `frame-world` reads a world's switches (:switch/*, a switch made in place —
  ticket 5ab01786), and the types gain `frame-switch`. 28: the built-in views
  `frame-apply`, `frame-plan` and `plan-step` (a world's plan made a capability, its
  steps accepted or skipped — tickets 79020460, b6474c8d), the effects frame-check,
  frame-apply and frame-cleanup, the type `plan-step`, and :step/decision's moves. 29: the wiki's command table gains
  `frame-cleanup` (cleanup after a world was applied — ticket a029553b). 30: the
  framework's command table gains `new-view`, and `design` a third argument (ticket
  27b7c3fc); the check `minted` counts only what an attribute that holds an object says,
  so a number equal to a node's id is no reference to it (ticket 196a72de). 31: the UI in the graph has a document
  and two views more (`run-task`, `task-runner`, `document-chooser`: a task run through the
  frame harness from the viewer — ticket 38b6cd7d), a command and components of the wiki's
  (`run-task`, `task-run-stream`, `task-run-events`), and the types gain `task-run`. The runs
  recorded in .wiki-ingest/task-runs/ are local state, as the Ask runs are. 32: the view
  `frame-plan` gains the command `retry` (a world restarted from its verification —
  ticket aa09dd2d), the effects gain `frame-retry`, and the types gain `frame-retry`.
  33: the component :measure may say whose drawing is in it (:object, ticket 69c71ea7), so
  it and the documents that give it one are other entities.
  34: the views of tickets, review items, checks, facts and the log draw their prose as
  Markdown and their titles as the object (ticket d28c2e40).
  35: an apply wakes its cleanup and updates are streamed (tickets 99c6f1c2, 691155aa),
  and the framework has the command design-shown.
  36: the types gain `shared-list`, `authority` and `peer` (ticket 3a7f88b3); what there is
  of them is local state, as the Ask runs are.
  37: the command upload-files takes a model, and the upload box asks for one (an upload
  wakes its ingest, ticket 251c2ca3); and the UI in the graph has a view more
  (upload-chooser, which edits an `upload`) and the task-runner two acceptors more (an
  upload, files) — tickets 53cca009, b756d11e.
  38: link cards are the page view's :hover translators (ticket 5f3ad78e): the commands
  link-card and note-card, the type `footnote`; the component :link-cards is gone from
  the documents that held it.
  39: named command tables (ticket d964f905): the frame defines them (shell.edn's
  :ui/tables, the :page table of what acts on the page shown), a pane holds one (the
  components' :table prop), and the commands that moved there are no longer the table
  every UI has.
  40: a command's :when says what would enable it (ticket 3570fa8f): its :enabled-by,
  in the documents and views, and the table's command a \"hint\".
  41: Annotate and Highlight apply where what is shown draws :annotate-selection (a
  :when {:shows …}: ticket a7bd063c).
  42: the owner's side of the shared lists is a moldable UI (ticket e4041171): the
  document `lists`, its views (shared-list-brief, shared-list-card, shared-item-card,
  shared-link-card) and the acceptors of its commands, the commands list-* and the effect
  shared-list; the types gain `shared-item`, `shared-link`, `shared-entry` and
  `open-shared-list` — of which, again, there is only local state.
  43: the run-a-task page as one page (ticket 8f3f4434): the views plan-step-brief and
  frame-run, frame-plan's steps read through the brief and its Check button gone.
  44: the moves drawn as a menu (ticket 761c71d4): the framework's command run-chosen, and
  object-moves' :control and :label; with the semantic layout combinators the documents
  and views were rewritten in (ticket 3ec6ecec).
  45: the framework has the capability :opens, which the component :links needs (a frame's
  links are those to what the reader can open: a share's to what it serves — ticket
  a8609fad, facts#1bdba00a).
  46: the namespaces are made, not read from namespaces.json (wiki.namespace-set; tickets
  44232780, edbf2f7f): each kind of entity of the types has one (`ticket:`, `shared-list:`
  …), so a ref of that kind is of it and no longer the wiki's, and the UI in the graph has a
  document more (`entity`: an entity at its own address, drawn by its first view).
  47: a command is presented by place (ticket fe8750e8): the command keys :views, :icon,
  :group-order and :pressed; the designer's commands say them, and it has another,
  `designer-about`; the component :design-head is gone (what it drew is the toolbar's).
  48: more of the documents in the semantic combinators (ticket 3ec6ecec, facts#9facbdcc):
  the query bars of search, inspect and authors are :form, the UIs' new-UI buttons
  :actions, the wine brief's figures a :summary; an inspector says an object's type once.
  49: what is shown, changed underneath, is kept and said to have changed (ticket 8813a3c2,
  facts#8d71877c): the framework's command `reload` and its effect, and the shell's place
  `changed` the note is drawn in.
  50: a document's :moldable/address is the route of its own where it has one (`/m/ingest`,
  not `/ui/ingest`): the route table read from command to address takes the row that
  fixes the most (co.fwoar.moldable.routes/path-for; ticket 9e89b0ef, facts#65006850).
  51: an inspector's pane holding an object has its close gadget (clear-slot) whether or
  not it is titled, which a native port runs when a pushed detail level is left
  (ticket c13a31a4, facts#4759ddd1, facts#45b75575).
  52: the framework has the effect :scroll, and the frame a table more, :main, whose four
  commands (scroll-top, scroll-bottom, scroll-page-up, scroll-page-down) are bound to the
  keys that page through what is read; the log's and the facts' documents have three
  commands each (newer-month, older-month, go-to-month) and the UI two components more
  (log-month-chooser, facts-month-chooser), with the effect :journal-step (ticket
  8dee3d42, facts#cfa487f0).
  53: the UI one view more, frame-verification, and a column read as one key of a JSON
  value (ticket 4fd2ffc8, facts#4956b6f9; raised in the merge of ticket 6a22da5d, whose
  own changes derive nothing new).
  54: the health report's findings: category-mismatch accepts an idea under Concepts and
  judges no type under Meta (its example pages are of every type), and minted leaves out
  records and what only records name (facts#9b58719e: graph-check's findings worked
  through).
  55: the component :table has another prop, :chosen (the slot of what is chosen from it,
  which a list-detail gives the tables of its collection; ticket 2d176c9e, facts#45b75575).
  56: the UI seven views more (frame-proposals, the
  views of an item by the kind its slot makes, frame-run-progress), the views of a world's
  run and an upload with a workflow, the :workflow and :list :shown/:limit of
  co.fwoar.moldable.progress and ui, sources that say :follow, and a task run's
  :task-run/stage and :task-run/item (ticket 4fd2ffc8, facts#4956b6f9, facts#7ac442e1).
  57: an upload's state is its run's — :ingest/stage, :ingest/why, :task-run/cleanup and
  :task-run/cleanup-why in the schema, the views of an upload and of a world's Progress
  (Clean up again moved there from the plan view), the workflow ingest made of the run's
  stages (ticket d60ca528, facts#605e8b97).
  58: the views of applying a world say :when they apply (an entry-phase world that makes
  something or has a plan: never a verification), the UI one view more (task-run-card),
  and the views of an upload, a world and a verification lead to its run, the world it
  chose and the upload (ticket 33e6c7ef, facts#a1088b5b, facts#4ae4116a).
  59: an upload's brief finds its run by the world they share where the run was recorded
  before it named its upload (facts#4ae4116a).
  60: a run that stopped says so, why and what Resume would ask, and Resume is a command
  of the views of a world's run and of a task run; Approve applies what is left of a plan
  applied in part (ticket 0c0ebf86, ticket 408609db).
  61: an extraction is tied to its raw file (:source/extracted-from) by more evidence than
  a name one raw file has: the path `extract` writes, the raw file's whole name, raw/'s
  folders written into the name, what a page's Sources say (wiki.graph.extracted — ticket
  e8f60ae6).
  62: the UIs `coverage`, `works` and `plans`, the view `work-parts`, the components
  :coverage-report, :coverage-documents and :plan-collisions and the capabilities
  :source-coverage and :collisions are entities of the graph (ticket e8f60ae6).
  63: 60 to 62 together, as main has them since the branch of 61 and 62 was merged.
  64: frame-efficiency (facts#8c312a93, facts#0c788e10): :frame/draft-model and :slot/tier
  in the schema, :optional-models on :model-registry, optional-model-editor and
  boolean-editor views, updated frame-world and task-runner views, and run-task command
  taking draft-model, probe, and per-slot.
  65: offline writes (facts#a9415859, facts#1052b9ae, facts#b551bd06): :moldable/draft
  in the schema, and the outbox's views (outbox, outbox-conflict, outbox-draft-chooser,
  outbox-settle, outbox-unmade) among the framework's own, with 64 as main has it.
  66: the components :folder, :raw-frame and :source-title need :opens (the path back
  through a file's folders is links to those the reader can open; facts#31de73e6).
  67: a type of a value says what it holds (:type/base, :field/*, :choice/* and its
  validators, asserted of graph/types.json; ticket:247384d5), and the views slot-fill,
  type-card and type-schema with the component :typed-value.
  68: an upload is run where it is pointed at: the command run-upload in the wiki's table,
  and the document `ingest` and the view ingest-brief with it.
  69: a slot a list makes inherits its template, and a frame may fill a slot (the frame rules'
  :slot/made-from, slot-template and frame-part; :slot/each, :slot/frame, :frame/fills and
  what goes with them in the schema): the view frame-part, and frame-world drawing a
  world's parts (ticket:38742847)."
  69)

(defn- sha256 [^String s]
  (format "%064x" (BigInteger. 1 (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn- sorted-deep [x]
  (cond (map? x) (into (sorted-map) (map (fn [[k v]] [(str k) (sorted-deep v)])) x)
        (sequential? x) (mapv sorted-deep x)
        :else x))

(defn hash-of
  "What a replay takes from the present rather than from each commit — the schema and
  namespaces.json (graph/schema.json and namespaces.json as read; namespaces.json decides
  what a link names, and so the :node/ns of what is minted) — as a hash, whatever the
  order of the schema's keys. (What else a commit derives from — types.json, the record
  mappings, the pages — is read from the commit's own files, and so is named by the commit;
  plugins are code, like the program's: `derivation-version`.)"
  ([schema] (hash-of schema nil))
  ([schema namespaces]
   (sha256 (str (pr-str (sorted-deep schema)) (when namespaces (str "\n" (pr-str (sorted-deep namespaces))))))))

(defn generation
  "The generation a commit is brought in at: a running hash (facts#2941f242, facts#2e47aa4b) of the one
  before it (`prev`, nil for the first), the commit, what is taken from the present — the
  schema and namespaces.json (`schema-hash`: `hash-of`) — and
  `derivation-version`. Two stores have the same generation at a commit exactly when they
  derived the same history the same way — and so numbered it the same."
  [prev commit schema-hash]
  (sha256 (str (or prev "") "\n" commit "\n" schema-hash "\n" derivation-version)))

(defn last-generation
  "The generation of the last commit a store was brought to: its newest mark's, or nil."
  [db]
  (some->> (d/q '[:find ?t ?g :where [?t :tx/generation ?g]] db) (sort-by first) last second))

(defn- vocabulary!
  "An empty store's first transaction: the schema's own entities. A store that has them is
  brought to `schema` (wiki.graph.migrate) before the first step: a step's derived data
  (the moldable UI's, from the classpath, among them) is transacted before the ledger's
  catch-up, and an attribute the store does not hold yet as a reference would keep a
  reference's temporary id as a string. -> {:empty? (the store was) :migrated? (a
  migration changed it: the first step then derives, whatever it changed)}."
  [conn schema namespaces]
  (if-not (seq (d/datoms @conn :aevt :attr/ident))
    (do (migrate/begin! conn schema) {:empty? true})
    {:migrated? (boolean (:migrated (ledger/migrate! conn {:schema schema :namespaces namespaces})))}))

(def ^:dynamic *scratch*
  "Where a replay makes its scratch directory: the system's temporary directory when nil. A
  test binds it to a directory of its own, so that another process's replay is not taken
  for one of its own."
  nil)

(defn replay!
  "Bring the store of `conn` along `to`'s line (HEAD; `line-of`), a commit at a time,
  from `from` (the graph's origin) — the way every store is made (facts#34ac88ed), and
  the way one is brought on from where it is. The store's schema, and namespaces.json,
  are those of `present` (HEAD): the code that derives every commit is the present one,
  and its schema goes with it (a schema's own history is its migrations'). The files are
  written in a temporary directory, removed after. `progress` is called with each
  commit's report. `after` is called with the connection, the commit and its generation
  (`generation`) when each is brought in, to transact in its name and with its date (a mark:
  wiki.graph.forward). With `check?`, the store is compared at the end with what `to`'s files say,
  derived again from nothing (wiki.graph.layer/drift).

  A store that holds a transaction dated after the first commit's date is refused: its
  history would go backwards (one written by the clock, after the commits it is brought
  on from). One a replay brought along the line before `from` goes on instead from the
  date a replay of the whole line gives the commit before `from`, where a clock that went
  backwards had it held forward. -> {:from :to :commits n :derived n
  :failed [report] :applied n :ms, :drift {:missing n :extra n} or {:error \"…\"} where
  checked}."
  [conn {:keys [from to present progress after check?] :or {to "HEAD" present "HEAD" progress (fn [_])}}]
  (let [to         (commit-of to)
        line       (line-of to)
        from       (if from (commit-of from) (or (:commit (first line)) (fail "there is no graph on the line of " to)))
        schema     (read-json present "graph/schema.json")
        namespaces (namespaces-at present)
        last-date  (ffirst (d/q '[:find (max ?when) :where [?t :tx/source] [?t :db/txInstant ?when]] @conn))
        ;; (dated as a replay of the whole line dates them: a store a replay brought along the
        ;; line before `from` goes on from its own last date)
        commits    (history from to line)
        ;; (a commit passed over is brought by the next: its entries are applied there)
        position   (into {} (mapcat (fn [[i {:keys [commit brings]}]] (cons [commit i] (map vector brings (repeat i)))))
                         (map-indexed vector line))
        _          (when (and last-date (.before ^Date (:date (first commits)) ^Date last-date))
                     (fail "the store holds a transaction of " (.toInstant ^Date last-date) ", after "
                           (subs (:commit (first commits)) 0 8) " (" (.toInstant ^Date (:date (first commits)))
                           "): replayed onto it, its history would go backwards"))
        origin     (:commit (first line))
        schema-hash (hash-of schema namespaces)
        made       (atom (last-generation @conn))
        tmp        (.toFile (let [none (make-array java.nio.file.attribute.FileAttribute 0)]
                              (if *scratch*
                                (java.nio.file.Files/createTempDirectory (.toPath (io/file *scratch*)) "wiki-replay" none)
                                (java.nio.file.Files/createTempDirectory "wiki-replay" none))))
        checkout   (str tmp "/files")
        dated      (Dated. conn (atom (first commits)))
        env        {:schema schema :namespaces namespaces :line (ledger/line to) :position position
                    :checkout checkout :files-at (atom nil) :kept (atom {}) :logged (atom {:at nil :raw {}}) :before (atom nil)}
        start      (System/nanoTime)]
    (try
      (let [{:keys [migrated?]} (vocabulary! dated schema namespaces)
            reports (reduce (fn [out [i c]]
                              (reset! (.-at dated) c)
                              (let [r   (step! dated env (assoc c :first? (zero? i) :origin? (= origin (:commit c))
                                                                :migrated? (and migrated? (zero? i))))
                                    gen (generation @made (:commit c) schema-hash)]
                                (reset! made gen)
                                (when after (after dated (:commit c) gen))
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
  "A new store, made by replaying `to`'s line from the beginning of the graph
  (facts#07747290): a connection to an empty one the engine makes for the schema at `to`.
  -> [conn report]."
  ([] (make! {}))
  ([{:keys [present] :or {present "HEAD"} :as opts}]
   (let [conn (d/create-conn (:ds (g/vocabulary (read-json present "graph/schema.json"))))]
     [conn (replay! conn opts)])))

;; ------------------------------------------------------------------------- comparing

(def ^:private own-store
  "What a store says of itself alone: the store's commit a mark was written over
  (wiki.graph.branches), a name no other store has for the same state."
  #{:tx/store-commit})

(defn fingerprint
  "A store as one hash: every datom (entity, attribute, value, transaction) in index
  order, and every transaction's date where the engine keeps one — but for what names the
  store's own commits (`own-store`), which differ in every store. Two replays of the same
  history are the same store when their fingerprints are equal."
  [db]
  (let [md (MessageDigest/getInstance "SHA-256")
        add (fn [x] (.update md (.getBytes (pr-str x) "UTF-8")))]
    (doseq [{:keys [e a v tx]} (d/datoms db :eavt) :when (not (own-store a))] (add [e a v tx]))
    (doseq [row (sort (d/q '[:find ?t ?when :where [?t :db/txInstant ?when]] db))] (add row))
    (format "%064x" (BigInteger. 1 (.digest md)))))

;; ------------------------------------------------------------------------- the command

(def cli-spec
  "Structured CLI specification for `wiki replay`."
  {:doc "make a store by replaying the graph's history along the first-parent line (in memory, or a Datahike store on disk)"
   :positionals []
   :options [{:long "--from" :arg "REV" :doc "the first commit (default: where the graph began)"}
             {:long "--to" :arg "REV" :doc "the last commit (default: HEAD)"}
             {:long "--store" :arg "DIR" :doc "make a bare Datahike store with history in DIR, which must not hold one, for measuring and comparing: not a checkout's store (no branches, no marks; that is `wiki store forward`). Run with the :datahike alias"}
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
                        (fail dir " is not empty: a store is made here from nothing (a checkout's store is made and brought on by `wiki store forward`)"))
                      ;; (Datahike's own log says each write: not here)
                      ((requiring-resolve 'taoensso.telemere/set-min-level!) :warn)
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
