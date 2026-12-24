(ns wiki.task-runs
  "Task runs: a task run through the frame harness's orchestrator from the viewer
  (POST /api/run-task; the UI document `run-task`) — the frames picked, a world of
  each, its steps, the judge's choice — recorded as local state the way Ask runs are
  (wiki.ask-runs; facts#a993e3fc, facts#7e89f3a1).

  A run is a job of the server's, in the background: it outlives the request that
  started it (`start!`), and what it does is a list of events (the orchestrator's:
  wiki.frame/orchestrate's `on-event`), kept in memory while it runs and followed by
  whoever asks (`follow`: every event so far, then each as it comes, until it ends).
  One run at a time per task: a run asked for while one of the same task and source
  is going is refused, naming that one.

  A run is one file, .wiki-ingest/task-runs/<id>.json, written when it begins (status
  running), again as it goes from one stage to the next (`stage`: its worlds running,
  the judge judging, the world chosen verifying, its plan checked) and again, whole,
  when it ends: {id task source item model world_model via at ms status stage error
  choice world events}. So what shows a run follows where it stands while it runs
  (facts#7ac442e1), not only once it has ended. Nothing of the request's authority is in it —
  no token, no key, no server's address. The directory is gitignored: a run is never
  committed. A run the server was stopped in the middle of stays `running` in its
  file; `follow` says it was interrupted.

  The pipeline loads the runs (`graph-items`): each an object of the graph, type
  task-run (ref task-run:<id>), laid over every reading as the Ask runs are, named in
  the snapshot's key (wiki.graph.present/local-state), and read only under `ask` —
  task-run is one of wiki.restricted/needs, so the cut a reader who may not ask is given
  (`restricted/without`), a share's cut and a ref's read authority leave it out as they
  leave out an Ask run."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.cleanups :as cleanups]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text])
  (:import (java.io File)
           (java.time OffsetDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def dir "Where the runs are kept: local state under the root, gitignored." ".wiki-ingest/task-runs")

(defn- now []
  (.format (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssxxx")
           (.truncatedTo (OffsetDateTime/now) ChronoUnit/SECONDS)))

(defn- run-id []
  (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 12))

(defn- run-file ^File [id] (nss/file dir (str id ".json")))

(defn- write! [run]
  (let [f (run-file (get run "id"))]
    (.mkdirs (.getParentFile f))
    (text/spit-whole! f (str (pyjson/indented run {:indent 1}) "\n"))
    run))

(defn- clean
  "A run as its file holds it: its keys in order, what is empty left out."
  [run]
  (apply array-map
         (mapcat identity
                 (for [k ["id" "task" "source" "item" "model" "world_model" "via" "at" "ms" "status" "stage" "error" "choice" "world" "pid" "events"]
                       :let [v (get run k)]
                       :when (not (or (nil? v) (= "" v) (= [] v)))]
                   [k v]))))

;; ---------------------------------------------------------------- the jobs

(defonce ^{:private true :doc "The runs going in this process: id -> {:run (atom the record)
  :lock :key}."} jobs (atom {}))

(defn- job-key [task source] (str (text/strip (str task)) "\n" (text/strip (str source))))

(defn running
  "The id of the run of this task and source going now, or nil."
  [task source]
  (let [k (job-key task source)]
    (some (fn [[id j]] (when (and (= k (:key j)) (= "running" (get @(:run j) "status"))) id)) @jobs)))

(defn- wake! "Whoever follows the run that `lock` is the lock of, woken." [^Object lock]
  (locking lock (.notifyAll lock)))

(defn- event!
  "An event of a run noted, and whoever follows it woken."
  [{:keys [run lock]} ev]
  ;; (an array-map, its keys in order: the file writes them so; numbered inside the
  ;; swap, for the worlds of a run tell of their steps at once)
  (swap! run update "events"
         (fn [evs] (conj (vec evs) (apply array-map (mapcat identity (sort-by key (assoc ev "n" (inc (count evs)))))))))
  (wake! lock))

(defn stage
  "Where a run stands, from its events: starting; worlds (its worlds filling their
  frames, once the frames are picked); judging (every world done); verifying (the
  world chosen, verified against its sources); checked (its plan checked, ready to
  approve). -> one of those words."
  [events]
  (:stage (reduce (fn [{:keys [frames done] :as at} ev]
                    (case (get ev "type")
                      "pick"       (assoc at :stage "worlds" :frames (count (get ev "frames")))
                      "world-done" (let [done (inc (or done 0))]
                                     (cond-> (assoc at :done done)
                                       (and frames (>= done frames)) (assoc :stage "judging")))
                      ("chosen" "verifying") (assoc at :stage "verifying")
                      "checked"    (assoc at :stage "checked")
                      at))
                  {:stage "starting"} events)))

(defn- world-of
  "The world a run's events say it chose (the judge's choice, or the world whose plan
  was checked), as a ref's text, or nil."
  [events]
  (some (fn [ev] (when (#{"chosen" "checked"} (get ev "type")) (not-empty (str (get ev "ref" "")))))
        (reverse events)))

(defn- staged!
  "A run's record told where it stands now; its file written again where that changed
  (the stage or the world chosen), so that a reading of the graph sees the run go on."
  [{:keys [run write-lock]}]
  (locking write-lock
    (let [r @run evs (get r "events") st (stage evs) w (or (world-of evs) (get r "world"))]
      (when (and (= "running" (get r "status")) (or (not= st (get r "stage")) (not= w (get r "world"))))
        (let [r (swap! run assoc "stage" st "world" w)]
          (try (write! (clean r))
               (catch Exception e
                 (binding [*out* *err*] (println (str "task run " (get r "id") ": not recorded — " (ex-message e)))))))))))

(defn start!
  "Begin a run in the background: `work` (fn [emit]) does it, telling `emit` each event
  (a map with \"type\" and \"text\"), and answers what it came to ({:choice :ref}). The
  run's file is written as it begins and when it ends. -> {:id} at once, or {:running
  id} where a run of the same task and source is going (and nothing is begun).
  `task`, `source`, `item` (the upload it was taken for, ingest:<id>), `model`,
  `world-model` and `via` are what the record says of it;
  `on-end` (fn [record]), where given, is told the run's record once it has ended."
  [{:keys [task source item model world-model via work on-end]}]
  (locking jobs
    (if-let [other (running task source)]
      {:running other}
      (let [id  (run-id)
            t0  (System/nanoTime)
            job {:run (atom {"id" id "task" (str task) "source" (not-empty (str source))
                             "item" (not-empty (str item)) "model" model
                             "world_model" world-model "via" via "at" (now) "status" "running" "stage" "starting"
                             "pid" (cleanups/pid) "events" []})
                 :lock (Object.) :write-lock (Object.) :key (job-key task source)}
            ;; (the file written before the run says it has ended: whoever followed it to
            ;; its end finds it recorded)
            end! (fn [status m]
                   (let [final (merge @(:run job) {"status" status "ms" (quot (- (System/nanoTime) t0) 1000000)} m)]
                     ;; (a run whose file could not be written still ends: nothing follows it forever)
                     (try (write! (clean final))
                          (catch Exception e
                            (binding [*out* *err*] (println (str "task run " id ": not recorded — " (ex-message e))))))
                     ;; what the run's ending is told to (the ingest queue), before it is
                     ;; seen to end — and never what keeps it from ending
                     (when on-end
                       (try (on-end final)
                            (catch Exception e
                              (binding [*out* *err*] (println (str "task run " id ": " (ex-message e)))))))
                     (reset! (:run job) final))
                   (wake! (:lock job)))]
        (swap! jobs assoc id job)
        (write! (clean @(:run job)))
        (future
          (try
            (let [{:keys [choice ref]} (work (fn [ev] (event! job ev) (staged! job)))]
              (event! job {"type" "done" "text" (str "done: " (or ref "no world chosen"))})
              (end! "done" {"choice" choice "world" ref}))
            (catch Throwable e
              (let [msg (or (ex-message e) (str e))]
                (event! job {"type" "error" "message" msg "text" (str "error: " msg)})
                (end! "failed" {"error" msg})))))
        {:id id}))))

(defn interrupted?
  "Does a run's record say it is running where the process that ran it (its `pid`) has
  gone — a server stopped in the middle of it? A record with no pid (one made before
  runs named their process) is running only where this process runs it."
  [run]
  (and (= "running" (get run "status"))
       (not (contains? @jobs (get run "id")))
       (not (cleanups/alive? (get run "pid")))))

(defn read-run
  "A run by its id: the one going in this process as it stands, else its file; nil if
  there is none."
  [id]
  (let [id (str id)]
    (or (some-> (get @jobs id) :run deref)
        (when (re-matches #"[0-9a-f]{12}" id)
          (let [f (run-file id)]
            (when (.isFile f)
              (try (json/read-str (slurp f)) (catch Exception _ nil))))))))

(defn follow
  "Follow a run: `send!` is given each event it has had so far (after the `after`th),
  then each as it comes, until it ends — or, for a run not going in this process, its
  events as recorded and, where its file says it was still running, an event saying
  it was interrupted. -> nil, or false where there is no such run."
  [id after send!]
  (let [id (str id) after (or after 0)]
    (if-let [{:keys [run lock]} (get @jobs id)]
      (loop [i after]
        (let [r @run evs (get r "events")]
          (doseq [ev (subvec evs (min i (count evs)))] (send! ev))
          (when (= "running" (get r "status"))
            (locking lock
              (when (and (= "running" (get @run "status")) (= (count evs) (count (get @run "events"))))
                (.wait ^Object lock 1000)))
            (recur (count evs)))))
      (if-let [r (read-run id)]
        (let [evs (vec (get r "events"))]
          (doseq [ev (drop after evs)] (send! ev))
          (when (= "running" (get r "status"))
            (send! {"type" "interrupted" "n" (inc (count evs))
                    "text" "interrupted: the server was stopped while this run was going"}))
          nil)
        false))))

;; ---------------------------------------------------------------- reading

(defn runs
  "Every run recorded here, oldest first."
  []
  (let [d (nss/file dir)]
    (->> (when (.isDirectory d) (.listFiles d))
         (filter #(str/ends-with? (.getName ^File %) ".json"))
         (keep (fn [^File f] (try (let [r (json/read-str (slurp f))] (when (and (map? r) (string? (get r "id"))) r))
                                  (catch Exception _ nil))))
         (sort-by (juxt #(str (get % "at" "")) #(get % "id")))
         vec)))

(def graph-attrs
  "The attributes a run has in the graph, in order."
  [":node/title" ":task-run/task" ":task-run/source" ":task-run/item" ":task-run/model" ":task-run/world-model" ":task-run/at"
   ":task-run/ms" ":task-run/status" ":task-run/stage" ":task-run/error" ":task-run/choice" ":task-run/world"
   ":task-run/cleanup" ":task-run/cleanup-why" ":task-run/log"])

(defn- one-line [s] (str/join " " (re-seq #"(?U)\S+" (str s))))

(defn graph-items
  "Every run as an entity map in the graph's vocabulary; none where `local?` is false
  (what a commit derives to holds no local state). A run's ref is task-run:<id>, its
  title its task; its source a reference (kept where it is a node), its world the
  chosen world's frame as a ref's text (the world is staged, laid over the reading
  after the pipeline), its log the lines of its events."
  ([] (graph-items true))
  ([local?]
   (vec (for [r (when local? (runs))
              :let [id (get r "id")
                    ;; (what the cleanup of its world came to, as recorded: wiki.cleanups)
                    c  (some-> (get r "world") not-empty cleanups/read-record)
                    ;; (a run whose process has gone was interrupted: it says so)
                    r  (if (interrupted? r)
                         (assoc r "status" "failed" "error" "interrupted: the process running it stopped before it ended")
                         r)]]
          (into (array-map ":node/ref" (str "task-run:" id))
                (remove (fn [[_ v]] (or (nil? v) (= "" v))))
                [[":node/title"           (text/truncate (one-line (get r "task")) 120)]
                 [":task-run/task"        (some-> (get r "task") str)]
                 [":task-run/source"      (some->> (get r "source") str not-empty (vector ":node/ref"))]
                 [":task-run/item"        (some->> (get r "item") str not-empty (vector ":node/ref"))]
                 [":task-run/model"       (some-> (get r "model") str)]
                 [":task-run/world-model" (some-> (get r "world_model") str)]
                 [":task-run/at"          (get r "at")]
                 [":task-run/ms"          (get r "ms")]
                 [":task-run/status"      (get r "status")]
                 [":task-run/stage"       (get r "stage")]
                 [":task-run/error"       (get r "error")]
                 [":task-run/choice"      (get r "choice")]
                 [":task-run/world"       (get r "world")]
                 [":task-run/cleanup"     (get c "status")]
                 [":task-run/cleanup-why" (cleanups/why c)]
                 [":task-run/log"         (not-empty (str/join "\n" (keep #(get % "text") (get r "events"))))]])))))
