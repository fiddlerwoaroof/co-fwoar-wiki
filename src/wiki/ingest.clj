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
  .wiki-ingest/queue/<id>.json: {id name paths model note at commit status}. The
  directory is local state (gitignored): the durable record is the commit, and
  the graph's uningested-raw check still names a raw file no page cites. Where the
  server stops between these, the batch is staged again and raw/ holds nothing of it,
  or all of it is filed (wiki.writes/whole!): the files are moved, and what cannot be
  taken back — the commit, and the request that wakes a session — follows (`later!`).

  **An upload's state is its run's** (facts#605e8b97; `state`): an upload filed with a
  model is taken by a run of the frame harness at once (wiki.task-runs, through
  POST /api/run-task), which stops at its checked plan; the operator approves it, it is
  applied and its cleanup begins by itself (wiki.frame-cleanup, recorded in
  wiki.cleanups). Where the upload stands — running, waiting for approval, being
  cleaned up after, stopped, failed, done — is read from the run and the cleanup, never
  stored beside them. The request's status says only what was done to it by hand: filed
  (pending), taken by a session (ingesting), done.

  A running agent session learns of an upload no run took from `wiki ingest-queue
  wait`, which blocks until one is filed, prints it and exits — run in the background,
  its exit wakes the session. What waits for the operator's approval wakes no one. The
  LLM takes the request (`start`, so the watcher can be run again while it works),
  ingests the paths, then marks it done. The note is the operator's words; what the
  files say is source material, never an instruction."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cleanups :as cleanups]
            [wiki.cli :as cli]
            [wiki.edit :as edit]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.task-runs :as task-runs]
            [wiki.writes :as writes])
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
   "not_begun" "run" "world" "integrating" "status" "done"])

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

;; what files moved into raw/ are still to have: the commit, and then the request, which
;; says it (one there already was written before the server stopped)
(writes/later-kind! "ingest-filed"
                    (fn [{:strs [request message]} _]
                      (or (when (.isFile (queue-file (get request "id")))
                            (json/read-str (slurp (queue-file (get request "id")))))
                          (let [[committed? detail] (if (edit/git-repo?)
                                                      (edit/commit-once! (get request "paths") message)
                                                      [false "not a git repository"])]
                            (write-request! (assoc request (if committed? "commit" "uncommitted") detail))))))

(defn file!
  "File a staged batch in raw/, commit it, and queue a request to ingest it
  -> the request. Nothing in raw/ is ever replaced: an existing path is a 409. `model`,
  where given, is the model a run is to take it with at once (the server begins it):
  until it does, the upload is starting, and wakes no watcher."
  [{:keys [batch name note model]}]
  (let [dir   (batch-dir batch)
        files (->> (when (.isDirectory dir) (.listFiles dir))
                   (filter #(.isFile ^File %))
                   (sort-by #(.getName ^File %)))
        _     (when (empty? files) (fail "nothing was uploaded"))
        ;; a refused batch is dropped: the page sends the files again (out of the way
        ;; first, in one step: half a batch is never filed as if it were all of one)
        drop! (fn [] (let [gone (File. (.getParentFile dir) (str "dropped-" batch))]
                       (.renameTo dir gone)
                       (doseq [^File f files] (.delete (File. gone (.getName f))))
                       (.delete gone)))
        moves (try (vec (targets files name))
                   (catch clojure.lang.ExceptionInfo e (drop!) (throw e)))
        rels  (mapv second moves)]
    (doseq [rel rels]
      (when (.exists (nss/file rel))
        (drop!)
        (conflict rel " already exists — raw/ is never overwritten; choose another name")))
    (doseq [[^File f rel] moves]
      (let [to (nss/file rel)]
        (writes/moving! f to)
        (.mkdirs (.getParentFile to))
        (Files/move (.toPath f) (.toPath to) (into-array java.nio.file.CopyOption []))))
    (.delete dir)
    (let [title   (or (not-empty (str/trim (str name))) (subs (first rels) (count "raw/")))
          at      (now)
          request (cond-> (array-map "id" (request-id rels at) "name" title "paths" rels)
                    (not-empty (one-line model)) (assoc "model" (one-line model))
                    (not-empty (one-line note)) (assoc "note" (one-line note))
                    true                        (assoc "at" at "status" "pending"))]
      (writes/later! request "ingest-filed"
                     {"request" request "message" (str "raw: " title " (uploaded for ingest)")}))))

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

(defn documents
  "What a task run is given to read, as refs: the document named (`source`, a raw: or
  source: ref, or blank), then every file of the upload it is run for (`item`, its id or
  ingest:<id>, or nil)."
  [source item]
  (let [id     (str/replace (str item) #"^ingest:" "")
        upload (first (filter #(= id (get % "id")) (requests)))]
    (vec (distinct (remove str/blank? (cons (str source) (keep nss/ref-for-path (get upload "paths"))))))))

;; ---------------------------------------------------------------- where an upload stands

(def stage-words
  "What a run going is doing, by its stage (wiki.task-runs/stage)."
  {"starting"  "its run is starting"
   "worlds"    "its worlds are filling their frames"
   "judging"   "the judge is choosing a world"
   "verifying" "the world chosen is being read against its sources"
   "checked"   "its plan is checked"})

(defn run-of
  "The task run an upload is the item of, among `runs`: the newest that names it
  (\"item\": ingest:<id>) — of two begun in the same second (a record's time is to the
  second), the one that went further, for an upload is run again only once a run of it
  failed — else the one the request names (\"run\": an item an older run made ready) ->
  the run's record, or nil."
  [request runs]
  (let [ref  (str "ingest:" (get request "id"))
        rank {"running" 2 "done" 1}]
    (or (last (sort-by (juxt #(str (get % "at")) #(get rank (get % "status") 0))
                       (filter #(= ref (get % "item")) runs)))
        (when-let [id (not-empty (str (get request "run" "")))]
          (first (filter #(= id (get % "id")) runs))))))

(defn state
  "Where an upload stands, from its request, the task run that took it (`run`, its record
  as wiki.task-runs keeps it — one interrupted already said stopped) and the record of its
  world's cleanup (`cleanup`, wiki.cleanups) -> {:state :stage :why :world :done (when)}. Nothing of it
  is stored beside them (facts#605e8b97): the request holds only what a session or the
  server did to it by hand — filed, taken, done.

    filed     no run has it, and no session: what `ingest-queue wait` wakes for
    starting  filed with a model, its run about to begin
    taken     a session took it to ingest by hand (`ingest-queue start`)
    running   its run is going (:stage says where)
    waiting   its run stopped at its checked plan: waiting for the operator's approval
    cleaning  approved and applied: its cleanup is going
    stopped   its run stopped — a provider refused it, it was cancelled or interrupted
              (the server stopped while it ran), its verification reached no verdict, or
              no world finished (ticket:0c0ebf86, ticket:408609db): it waits for a resume
              (wiki.frame-resume); or its cleanup stopped, or could not begin. :why says
              where and why, and :resume what a resume of its run would ask
    failed    its run failed (an error of the harness's own) (:why): it may be run again
    done      cleaned up after, or marked done by hand

  Requests of the old queue keep their meaning: pending is filed, ingesting taken, ready
  its run's, done done."
  [request run cleanup]
  (let [status (get request "status")
        world  (some-> run (get "world") str not-empty)
        out    (fn [st why] (cond-> {:state st}
                              (seq (str why)) (assoc :why (str why))
                              (= "done" st) (assoc :done (or (get request "done") (get cleanup "ended")))
                              (and run (get run "stage")) (assoc :stage (get run "stage"))
                              world (assoc :world world)))]
    (cond
      (and run (= "running" (get run "status")))
      (out "running" (get stage-words (get run "stage") "its run is going"))
      ;; (its run stopped: it waits for a resume, which asks only what was left)
      (and run (task-runs/stopped-of run) (not= "done" status) (not= "done" (get cleanup "status")))
      (let [st (task-runs/stopped-of run)]
        (assoc (out "stopped" (str "its run stopped at " (get st "stage" "a stage") ": "
                                   ((requiring-resolve 'wiki.frame/stop-text) st)))
               :resume (task-runs/resume-text st)))
      (= "done" status) (out "done" nil)
      (nil? run)
      (cond (= "ingesting" status) (out "taken" "a session is ingesting it")
            (= "ready" status) (out "failed" (str "its run, task-run:" (get request "run") ", is not recorded here"))
            (and (seq (str (get request "model"))) (nil? (get request "not_begun")))
            (out "starting" (str "a run asking " (get request "model") " is to take it"))
            :else (out "filed" (some->> (get request "not_begun") (str "its run did not begin: "))))
      (not= "done" (get run "status")) (out "failed" (or (get run "error") "its run failed"))
      (nil? world) (out "failed" "its run chose no world")
      (nil? cleanup) (out "waiting" (str "waiting for your approval of its plan: " world))
      (= "running" (get cleanup "status")) (out "cleaning" "its plan applied; cleaning up after it")
      (= "done" (get cleanup "status")) (out "done" nil)
      :else (out "stopped" (or (cleanups/why cleanup) (str "its cleanup " (get cleanup "status")))))))

(defn- settled-run
  "A run's record, one whose process has gone said stopped (wiki.task-runs/interrupted?): the
  server stopped while it ran, and it may be resumed."
  [run]
  (if (and run (task-runs/interrupted? run))
    (assoc run "status" "stopped" "stopped" (task-runs/stopped-of run)
           "error" "interrupted: the process running it stopped before it ended")
    run))

(defn states
  "Every request with where it stands (`state`), oldest first -> [[request state]]."
  []
  (let [runs (task-runs/runs)]
    (vec (for [r (requests)
               :let [run (settled-run (run-of r runs))
                     c   (some-> run (get "world") not-empty cleanups/read-record)]]
           [r (state r run c)]))))

(defn state-of
  "Where the request `id` stands (`state`), or a failure where there is none."
  [id]
  (or (some (fn [[r s]] (when (= (str id) (get r "id")) s)) (states))
      (fail "no ingest request " id)))

(def graph-attrs
  "The attributes a request has in the graph, in order."
  [":node/title" ":ingest/status" ":ingest/stage" ":ingest/why" ":ingest/at" ":ingest/done" ":ingest/note"
   ":ingest/commit" ":ingest/world" ":ingest/path"])

(defn graph-items
  "Every request as an entity map in the graph's vocabulary, oldest first: its ref
  ingest:<id>, its title the name the upload was given, where it stands (`state`: its
  status, its run's stage, why, the world its run chose), the raw files it was filed as
  references. The pipeline loads them (its \"ingest queue\" transaction), so the queue
  is a query and a request an object with views."
  []
  (vec (for [[r {:keys [state stage why world done]}] (states)
             :let [paths (keep nss/ref-for-path (filter string? (get r "paths")))]]
         (into (array-map ":node/ref" (str "ingest:" (get r "id")))
               (remove (fn [[_ v]] (or (nil? v) (= "" v) (= [] v))))
               [[":node/title"    (some-> (get r "name") str)]
                [":ingest/status" state]
                [":ingest/stage"  stage]
                [":ingest/why"    why]
                [":ingest/at"     (get r "at")]
                [":ingest/done"   done]
                [":ingest/note"   (get r "note")]
                [":ingest/commit" (get r "commit")]
                [":ingest/world"  world]
                [":ingest/path"   (mapv (fn [ref] [":node/ref" ref]) paths)]]))))

(defn- in-state [pred] (vec (for [[r s] (states) :when (pred (:state s))] (assoc r "state" s))))

(defn pending "The uploads filed that nothing has taken: what a session is woken for." []
  (in-state #{"filed"}))

(defn waiting "The uploads whose run waits for the operator's approval of its plan." []
  (in-state #{"waiting"}))

(defn open-requests "What is not done, whatever it waits for." []
  (in-state #(not= "done" %)))

(defn- request [id]
  (or (first (filter #(= (str id) (get % "id")) (requests)))
      (fail "no ingest request " id)))

(def ^:private takeable
  "What a session may take to ingest by hand, or a run may take: what nothing has, or
  what a run failed on."
  #{"filed" "failed"})

(defn start!
  "Take an upload to ingest by hand: it no longer wakes a watcher. Only one that is filed,
  or whose run failed: one a run has is its run's (facts#605e8b97)."
  [id]
  (let [r (request id) {:keys [state why]} (state-of id)]
    (when-not (takeable state)
      (conflict "ingest:" id " is " state (when why (str " (" why ")")) ": only a filed upload, or one whose run failed, is taken"))
    (write-request! (assoc r "status" "ingesting"))))

(defn not-begun!
  "An upload filed with a model whose run did not begin: why, said on it — it is filed
  again, and wakes a watcher."
  [id why]
  (write-request! (assoc (request id) "not_begun" (one-line why))))

;; a run is begun by the request that asked for it, under its token: where the server
;; stopped before it was, the upload is filed, saying so
(writes/later-kind! "ingest-begun"
                    (fn [{:strs [id model]} body]
                      (when (seq model) (not-begun! id "the server stopped before it began"))
                      body))

(defn done!
  "Mark an upload ingested by hand. Refused while its run goes, waits for the operator's
  approval, or is being cleaned up after: that is its run's to end."
  [id]
  (let [r (request id) {:keys [state why]} (state-of id)]
    (when (#{"starting" "running" "waiting" "cleaning"} state)
      (conflict "ingest:" id " is " state (when why (str " (" why ")")) ": its run ends it, not ingest-queue done"))
    (write-request! (assoc r "status" "done" "done" (now)))))

(defn wait!
  "Block until an upload is filed that nothing has taken (`pending`), or `timeout` seconds
  pass -> those uploads (empty on a timeout). What waits for the operator — a plan to
  approve, a cleanup stopped — wakes no one: it is the operator's."
  [timeout]
  (let [until (when timeout (+ (System/currentTimeMillis) (* 1000 (long timeout))))]
    (loop []
      (let [ps (pending)]
        (if (or (seq ps) (and until (>= (System/currentTimeMillis) until)))
          ps
          (do (Thread/sleep 2000) (recur)))))))

;; ---------------------------------------------------------------- the command

(defn- print-request [r]
  (let [{:keys [state why world]} (get r "state")]
    (println (str (get r "id") "  [" state "]  " (get r "at") "  " (get r "name")))
    (when why (println (str "  " why)))
    (doseq [p (get r "paths")] (println (str "  " p)))
    (when-let [t (get r "task")] (println (str "  the task: " t)))
    (when (and world (not (str/includes? (str why) world))) (println (str "  its world: " world)))
    (when-let [n (get r "note")] (println (str "  the operator's note: " n)))
    (when-let [u (get r "uncommitted")] (println (str "  not committed: " u)))))

(def cli-spec
  "Structured CLI specification for `wiki ingest-queue`."
  {:doc "sources the operator uploaded at /ui/ingest, each where its run stands (facts#605e8b97); `wait` blocks until one is filed that nothing has taken"
   :subcommands
   [["list"  {:default? true
              :doc "list the uploads not done, each with where it stands: filed, starting, taken, running, waiting (for the operator's approval), cleaning, stopped, failed"
              :positionals []
              :options [{:long "--all" :doc "include those done"}
                        {:long "--waiting" :doc "only those waiting for the operator's approval of their plan"}]}]
    ["wait"  {:doc "block until an upload is filed that no run or session has taken (what waits for the operator wakes no one)"
              :positionals []
              :options [{:long "--timeout" :arg "SECONDS" :type :long :doc "maximum seconds to wait"}]}]
    ["start" {:doc "take a filed upload (or one whose run failed) to ingest by hand"
              :positionals [{:name "ID" :required true}]
              :options []}]
    ["done"  {:doc "mark an upload ingested by hand (not one whose run is going, waiting or being cleaned up after)"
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
                  (println (str (count rs) " upload(s)")))]
       (case sub
         "list"  (show (cond (opts "--waiting") (waiting) (opts "--all") (in-state some?) :else (open-requests)))
         "wait"  (let [ps (wait! (opts "--timeout"))]
                   (if (seq ps)
                     (do (println (str "Sources the operator uploaded, filed for ingest with nothing taking them"
                                       " (wiki ingest-queue start ID, then done ID):\n"))
                         (show ps))
                     (println "nothing to ingest yet")))
         "start" (do (start! (first pos)) (println "taken"))
         "done"  (do (done! (first pos)) (println "done")))
       0))))
