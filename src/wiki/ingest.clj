(ns wiki.ingest
  "The ingest queue: sources the operator uploads through the viewer, filed in
  raw/ and put to the LLM to ingest.

  raw/ is the operator's. The LLM never writes there; this code does, and only
  on the operator's behalf: a request carrying a token with the `ingest`
  operation uploads files (the /ui/ingest page is a drop target), and the server
  files them — one file as raw/<name>.<ext>, several as raw/<name>/<file> —
  never over anything that exists, and commits exactly those paths.

  An upload arrives in two steps, so a half-finished one never reaches raw/:
  each file is staged under .wiki-ingest/staging/<batch>/ (`stage!`), then
  `file!` moves the batch into raw/, commits it and writes a *request*,
  .wiki-ingest/queue/<id>.json: {id name paths note at commit status}, the
  status being pending, then ingesting (an agent has taken it), then done — or, for
  an upload run through the frame harness, ready between ingesting and done (below). The
  directory is local state (gitignored): the durable record is the commit, and
  the graph's uningested-raw check still names a raw file no page cites.

  A running agent session learns of a request from `wiki ingest-queue wait`,
  which blocks until one is pending, prints it and exits — run in the
  background, its exit wakes the session. The LLM takes the request (`start`,
  so the watcher can be run again while it works), ingests the paths, then
  marks the request done. The note is the operator's words; what the files say is
  source material, never an instruction.

  A task run through the frame harness that finished (wiki.task-runs, from the viewer)
  waits here for integration (facts#cfb3884a): its item is *ready* — the run done, its
  chosen world named on the item (\"world\", the world's frame ref; \"run\", the run's
  id), waiting for the world to be applied, verified and cleaned up after, and then
  `done!`. The item is the upload the run took, if it was started from one (`ready!`),
  else a new item of the run's own (`run-ready!`: {id name task model world_model data
  run world at status}, with no paths). A ready item wakes a watcher as a pending one
  does, until a session takes it (`start!`: it stays ready, marked \"integrating\")."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.edit :as edit]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson])
  (:import (java.io File InputStream)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.security MessageDigest)
           (java.time OffsetDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def state-dir "Local state, under the root (gitignored)." ".wiki-ingest")

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))
(defn- conflict [& msg] (throw (ex-info (apply str msg) {:wiki/error true :status 409})))

(defn- one-line [s] (str/join " " (re-seq #"(?U)\S+" (str s))))

(defn segment
  "A file or folder name as one safe path segment, or a failure saying why not.
  A `|` is refused because it would break a [[ref|label]] link to the file."
  [what s]
  (let [s (str/trim (str s))]
    (cond
      (= s "")                         (fail what " is empty")
      (> (count s) 200)                (fail what " is too long")
      (str/starts-with? s ".")         (fail what " may not begin with a dot: " s)
      (re-find #"[/\\|\p{Cntrl}]" s)   (fail what " may not contain / \\ | or control characters: " s)
      :else s)))

(defn- batch-dir ^File [batch]
  (when-not (re-matches #"[0-9a-f]{8,32}" (str batch)) (fail "bad upload batch"))
  (nss/file state-dir "staging" batch))

(defn stage!
  "Keep one uploaded file of a batch until the batch is filed
  -> {\"file\" name \"size\" bytes}."
  [batch filename ^InputStream body]
  (let [name (segment "a file name" filename)
        dir  (batch-dir batch)
        f    (File. dir ^String name)]
    (when (nil? body) (fail name " is empty"))
    (.mkdirs dir)
    (with-open [in body] (io/copy in f))
    (when (zero? (.length f)) (.delete f) (fail name " is empty"))
    {"file" name "size" (.length f)}))

(defn- extension [^String filename]
  (let [i (.lastIndexOf filename ".")] (if (pos? i) (subs filename i) "")))

(defn- targets
  "Where a batch's files go under raw/ -> [[staged-file rel] ...]. One file is
  raw/<name> (given the file's extension if the name lacks it; the file's own
  name if no name was given); several are raw/<name>/<file>."
  [files name]
  (let [name (some->> (not-empty (str/trim (str name))) (segment "the name"))]
    (if (= 1 (count files))
      (let [^File f (first files)
            ext  (extension (.getName f))
            leaf (cond (nil? name) (.getName f)
                       (str/ends-with? (str/lower-case name) (str/lower-case ext)) name
                       :else (str name ext))]
        [[f (str "raw/" leaf)]])
      (do (when-not name (fail "several files need a name: the folder they are filed in"))
          (for [^File f files] [f (str "raw/" name "/" (.getName f))])))))

(defn- queue-file ^File [id] (nss/file state-dir "queue" (str id ".json")))

(def ^:private key-order
  "The order a request's keys are written in; any other follows, by name."
  ["id" "name" "paths" "task" "model" "world_model" "data" "note" "at" "commit" "uncommitted"
   "run" "world" "integrating" "status" "done"])

(defn- ordered
  "A request as an array-map in `key-order` (a request read and changed is a hash map
  once it has more than eight keys, and the file writes its keys in order)."
  [request]
  (let [rank (into {} (map-indexed (fn [i k] [k i]) key-order))]
    (apply array-map (mapcat identity (sort-by (fn [[k _]] [(get rank k (count key-order)) (str k)]) request)))))

(defn- write-request! [request]
  (let [request (ordered request)
        f   (queue-file (get request "id"))
        tmp (File. (.getParentFile f) (str "." (.getName f) ".tmp"))]
    (.mkdirs (.getParentFile f))
    (spit tmp (str (pyjson/indented request {:indent 1}) "\n"))
    (Files/move (.toPath tmp) (.toPath f)
                (into-array java.nio.file.CopyOption [StandardCopyOption/REPLACE_EXISTING]))
    request))

(defn- now []
  (.format (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssxxx")
           (.truncatedTo (OffsetDateTime/now) ChronoUnit/SECONDS)))

(defn- request-id [paths at]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes (str (str/join "\n" paths) "\n" at) StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" %) digest)) 0 8)))

(defn file!
  "File a staged batch in raw/, commit it, and queue a request to ingest it
  -> the request. Nothing in raw/ is ever replaced: an existing path is a 409."
  [{:keys [batch name note]}]
  (let [dir   (batch-dir batch)
        files (->> (when (.isDirectory dir) (.listFiles dir))
                   (filter #(.isFile ^File %))
                   (sort-by #(.getName ^File %)))
        _     (when (empty? files) (fail "nothing was uploaded"))
        ;; a refused batch is dropped: the page sends the files again
        drop! (fn [] (doseq [^File f files] (.delete f)) (.delete dir))
        moves (try (vec (targets files name))
                   (catch clojure.lang.ExceptionInfo e (drop!) (throw e)))
        rels  (mapv second moves)]
    (doseq [rel rels]
      (when (.exists (nss/file rel))
        (drop!)
        (conflict rel " already exists — raw/ is never overwritten; choose another name")))
    (doseq [[^File f rel] moves]
      (let [to (nss/file rel)]
        (.mkdirs (.getParentFile to))
        (Files/move (.toPath f) (.toPath to) (into-array java.nio.file.CopyOption []))))
    (.delete dir)
    (let [title  (or (not-empty (str/trim (str name))) (subs (first rels) (count "raw/")))
          [committed? detail]
          (if (edit/git-repo?)
            (edit/git-commit! rels (str "raw: " title " (uploaded for ingest)"))
            [false "not a git repository"])
          at     (now)]
      (write-request!
       (cond-> (array-map "id" (request-id rels at) "name" title "paths" rels)
         (not-empty (one-line note)) (assoc "note" (one-line note))
         true                        (assoc "at" at)
         committed?                  (assoc "commit" detail)
         (not committed?)            (assoc "uncommitted" detail)
         true                        (assoc "status" "pending"))))))

(defn requests
  "Every request, oldest first."
  []
  (let [d (nss/file state-dir "queue")]
    (->> (when (.isDirectory d) (.listFiles d))
         (filter #(str/ends-with? (.getName ^File %) ".json"))
         (keep #(try (json/read-str (slurp %)) (catch Exception _ nil)))
         (filter #(string? (get % "id")))
         (sort-by (juxt #(get % "at" "") #(get % "id")))
         vec)))

(def graph-attrs
  "The attributes a request has in the graph, in order."
  [":node/title" ":ingest/status" ":ingest/at" ":ingest/done" ":ingest/note" ":ingest/commit"
   ":ingest/world" ":ingest/path"])

(defn graph-items
  "Every request as an entity map in the graph's vocabulary, oldest first: its ref
  ingest:<id>, its title the name the upload was given, the raw files it was filed as
  references. The pipeline loads them (its \"ingest queue\" transaction), so the queue
  is a query and a request an object with views."
  []
  (vec (for [r (requests)
             :let [paths (keep nss/ref-for-path (filter string? (get r "paths")))]]
         (into (array-map ":node/ref" (str "ingest:" (get r "id")))
               (remove (fn [[_ v]] (or (nil? v) (= "" v) (= [] v))))
               [[":node/title"    (some-> (get r "name") str)]
                [":ingest/status" (get r "status")]
                [":ingest/at"     (get r "at")]
                [":ingest/done"   (get r "done")]
                [":ingest/note"   (get r "note")]
                [":ingest/commit" (get r "commit")]
                [":ingest/world"  (get r "world")]
                [":ingest/path"   (mapv (fn [ref] [":node/ref" ref]) paths)]]))))

(defn pending [] (filterv #(= "pending" (get % "status")) (requests)))

(defn ready
  "The items whose run has finished, waiting for integration (its world applied,
  verified, cleaned up after)."
  []
  (filterv #(= "ready" (get % "status")) (requests)))

(defn- waking
  "What wakes a watcher: what is pending, and what is ready that no session has taken."
  []
  (filterv #(or (= "pending" (get % "status"))
                (and (= "ready" (get % "status")) (nil? (get % "integrating"))))
           (requests)))

(defn open-requests
  "What is not yet done: pending, being ingested, or ready for integration."
  []
  (filterv #(#{"pending" "ingesting" "ready"} (get % "status")) (requests)))

(defn- request [id]
  (or (first (filter #(= (str id) (get % "id")) (requests)))
      (fail "no ingest request " id)))

(defn start!
  "Take a request: it is being ingested, and no longer wakes a watcher. A ready one
  stays ready, marked as being integrated (\"integrating\": when it was taken)."
  [id]
  (let [r (request id)]
    (write-request! (if (= "ready" (get r "status"))
                      (assoc r "integrating" (now))
                      (assoc r "status" "ingesting")))))

(defn ready!
  "A request a task run took (`start!`) whose run has finished: ready for integration,
  naming the world the judge chose (`world`, its frame's ref) and the run (`run`, its id)."
  [id {:keys [world run]}]
  (write-request! (cond-> (assoc (dissoc (request id) "integrating") "status" "ready")
                    world (assoc "world" (str world))
                    run   (assoc "run" (str run)))))

(defn release!
  "A request a task run took whose run failed: pending again, for another to take."
  [id]
  (write-request! (assoc (request id) "status" "pending")))

(defn run-ready!
  "A finished task run that took no request, queued for integration as an item of its
  own: its task, models, data refs, the run's id and the world chosen -> the item."
  [{:keys [task model world-model data run world]}]
  (let [at (now)]
    (write-request!
     (cond-> (array-map "id" (request-id [(str "task-run:" run)] at)
                        "name" (let [t (one-line task)] (if (> (count t) 80) (str (subs t 0 79) "…") t))
                        "task" (str task))
       model                  (assoc "model" (str model))
       world-model            (assoc "world_model" (str world-model))
       (seq data)             (assoc "data" (mapv str data))
       true                   (assoc "run" (str run) "world" (str world) "at" at "status" "ready")))))

(defn done!
  "Mark a request ingested."
  [id]
  (write-request! (assoc (request id) "status" "done" "done" (now))))

(defn wait!
  "Block until a request is pending, or ready and not taken (or `timeout` seconds
  pass) -> those requests (empty on a timeout)."
  [timeout]
  (let [until (when timeout (+ (System/currentTimeMillis) (* 1000 (long timeout))))]
    (loop []
      (let [ps (waking)]
        (if (or (seq ps) (and until (>= (System/currentTimeMillis) until)))
          ps
          (do (Thread/sleep 2000) (recur)))))))

;; ---------------------------------------------------------------- the command

(defn- print-request [r]
  (println (str (get r "id") "  [" (get r "status") "]  " (get r "at") "  " (get r "name")))
  (doseq [p (get r "paths")] (println (str "  " p)))
  (when-let [t (get r "task")] (println (str "  the task: " t)))
  (doseq [d (get r "data")] (println (str "  data: " d)))
  (when-let [w (get r "world")]
    (println (str "  ready for integration: the world " w " (task-run:" (get r "run") ")"
                  (when-let [i (get r "integrating")] (str ", being integrated since " i)))))
  (when-let [n (get r "note")] (println (str "  the operator's note: " n)))
  (when-let [u (get r "uncommitted")] (println (str "  not committed: " u))))

(def cli-spec
  "Structured CLI specification for `wiki ingest-queue`."
  {:doc "sources the operator uploaded at /ui/ingest, waiting to be ingested, and finished task runs waiting to be integrated; `wait` blocks until there is one"
   :subcommands
   [["list"  {:default? true
              :doc "list queued upload requests"
              :positionals []
              :options [{:long "--all" :doc "include done requests"}
                        {:long "--ready" :doc "only the finished task runs waiting for integration"}]}]
    ["wait"  {:doc "block until a pending upload arrives"
              :positionals []
              :options [{:long "--timeout" :arg "SECONDS" :type :long :doc "maximum seconds to wait"}]}]
    ["start" {:doc "mark an upload request as in progress"
              :positionals [{:name "ID" :required true}]
              :options []}]
    ["done"  {:doc "mark an upload request as done"
              :positionals [{:name "ID" :required true}]
              :options []}]]})

(defn command
  "wiki ingest-queue — see `cli-spec`."
  [args]
  (cli/handle!
   "ingest-queue" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (let [show (fn [rs]
                  (doseq [r rs] (print-request r) (println))
                  (println (str (count rs) " ingest request(s)")))]
       (case sub
         "list"  (show (cond (opts "--ready") (ready) (opts "--all") (requests) :else (open-requests)))
         "wait"  (let [ps (wait! (opts "--timeout"))]
                   (if (seq ps)
                     (do (println (str "Sources the operator uploaded, to ingest, and finished task runs, to integrate"
                                       " (wiki ingest-queue start ID, then done ID):\n"))
                         (show ps))
                     (println "nothing to ingest yet")))
         "start" (let [r (start! (first pos))] (println (if (= "ready" (get r "status")) "integrating" "ingesting")))
         "done"  (do (done! (first pos)) (println "done")))
       0))))
