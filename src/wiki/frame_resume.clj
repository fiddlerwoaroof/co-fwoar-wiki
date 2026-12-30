(ns wiki.frame-resume
  "A world's run stopped, left dormant or retired, and resumed where it stopped
  (ticket:0c0ebf86, facts#cf611464; the spec's 6.3, world states beyond a verdict), and a
  world a provider cut short never offered for approval (ticket:408609db, facts#c28a7fa0).

  **Stopped, not finished.** A world whose run ends on a provider's error, a cancel or a
  server stop is stopped (wiki.frame/run-world: its record's \"stopped\", wiki.frame/stop-of —
  why, and whether it passes). It is not judged incomplete, and it is never chosen.

  **Recorded as it goes**, where runs' local state lives (never committed): the world's log
  under scratch/frames/tasks/<task>/ is filed each time a slot is done with
  (wiki.frame/checkpoint!: its record, its conversation, the tx-data it opened with,
  \"running\" and the process), its fills staged when it ends; the task run's record
  (wiki.task-runs) says where the run stood. A resume does not take the conversation up
  again: the fills are in the graph, so the world is given them, said in a few lines
  (`filled-text`), and asked only what is left.

  **The states** (`world-state`), derived wherever they can be, as an upload's is its run's
  (facts#605e8b97):

    live        its log says running, and the process running it is alive
    stopped     its log says it stopped (or an error ended it, in a log made before worlds
                could stop), or says running where that process has gone (the server
                stopped)
    dormant     stopped, and not resumed for `dormant-days` days since: derived from when
                it stopped, never set
    retired     its frame is :frame/retired (`frame retire`, cleanup-retire): a fact,
                staged and committed
    completed   finished with no mandatory slot open
    incomplete  finished with a mandatory slot open (given up): resumable, as a stopped one

  **Resume** (`plan`, `resume-world!`, `continue-run!`; `frame resume WORLD --model ID`,
  POST /api/frame-resume): a model must be named; without one it says what it would ask. It
  asks the agenda's open slots only (a slot given up is open again), the world told what it
  had filled. A task run takes up where it stopped — the world, then choosing, then
  verification, then the plan check, up to approval, as up-to-approval! does — under its
  own id (wiki.task-runs/resume!). A world applied in part is resumed with its filled slots
  frozen (never patched; no switch), so that what it fills now is applied as the next steps
  of the same plan (wiki.frame-write/check!, apply-recorded!) and nothing applied is redone;
  its cleanup replays the run's edits over HEAD in the plan's order, so its own earlier
  writes are its own, never another's (wiki.frame-cleanup/foreign-changes)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.cleanups :as cleanups]
            [wiki.frame :as frame]
            [wiki.frame-proposals :as proposals]
            [wiki.frame-retry :as retry]
            [wiki.frame-verify :as verify]
            [wiki.frame-write :as frame-write]
            [wiki.graph.stage :as stage]
            [wiki.ingest :as ingest]
            [wiki.task-runs :as task-runs]
            [wiki.text :as text])
  (:import (java.time Duration Instant OffsetDateTime)
           (java.time.format DateTimeFormatter)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(def dormant-days
  "How long a stopped world waits for a resume before it is dormant: kept, not worked on
  (the spec's L4), still resumable."
  14)

(def ^:private strip-ref proposals/strip-ref)

;; ------------------------------------------------------------------ where a world stands

(defn- log-of [world] (try (frame/world-log world) (catch clojure.lang.ExceptionInfo _ nil)))

(defn- log-time
  "When a world's log was last filed, as the clock wrote it."
  [world]
  (when-let [[_ id stem] (re-matches #"frame:task-([^/\s]+)/([^/\s]+)" world)]
    (let [f (io/file (frame/scratch) "tasks" id (str stem ".json"))]
      (when (.isFile f)
        (.format DateTimeFormatter/ISO_OFFSET_DATE_TIME
                 (.atZone (Instant/ofEpochMilli (.lastModified f)) (java.time.ZoneId/systemDefault)))))))

(defn stop-in
  "The stop a world's log `rec` records — its \"stopped\"; an error that ended it, in a log made
  before worlds could stop (classified: wiki.frame/stop-of); or, where it says running and
  the process that ran it has gone, the server's -> a stop, or nil."
  [world rec]
  (cond
    (and (get rec "running") (not (cleanups/alive? (get rec "pid"))))
    {"kind" "server" "passes" "now" "error" "the process running it stopped before it ended"
     "at" (log-time world)}
    (get rec "stopped") (get rec "stopped")
    (and (get rec "error") (not (true? (get rec "complete"))))
    (frame/ordered (frame/stop-of (get rec "error")) "at" (log-time world) "derived" true)
    :else nil))

(defn- days-since [at]
  (try (.toDays (Duration/between (.toInstant (OffsetDateTime/parse (str at))) (Instant/now)))
       (catch Exception _ 0)))

(defn- prototype-of [db world rec]
  (or (some-> (d/entid db [:node/ref world]) (->> (d/entity db)) :frame/prototype :node/ref)
      (get-in rec ["stereotype" "ref"])))

(defn applied-ids
  "The steps of the plan of `world` that are done (wiki.frame-write/recorded) -> [id]."
  [db world]
  (vec (keep #(when (= "done" (:outcome %)) (:id %)) (frame-write/recorded db world))))

(defn world-state
  "Where the world `world` stands, in `db` and its log (see the namespace) -> {\"state\"
  \"stop\" \"open\" (the agenda's slots it has not filled, in its order) \"filled\" \"applied\"
  (its plan's steps done) \"retired\"}."
  [db world]
  (let [world (strip-ref world)
        [_ rec] (log-of world)
        retired (frame/retired? db world)
        proto (when rec (prototype-of db world rec))
        st    (when proto (try (frame/stereotype db proto) (catch clojure.lang.ExceptionInfo _ nil)))
        filled (set (map #(get % "slot") (get rec "fills")))
        open  (when st (vec (for [s (frame/agenda (frame/laid-out st rec)) :let [n (get s "name")] :when (not (filled n))] n)))
        stop  (when rec (stop-in world rec))
        live? (and rec (get rec "running") (cleanups/alive? (get rec "pid")))
        state (cond retired "retired"
                    (nil? rec) "unknown"
                    live? "live"
                    (true? (get rec "probe_lost")) "probe-lost"
                    stop (if (> (days-since (get stop "at")) dormant-days) "dormant" "stopped")
                    (true? (get rec "complete")) "completed"
                    :else "incomplete")]
    (into (array-map)
          (remove (comp nil? second))
          [["world" world] ["state" state] ["stop" stop] ["open" open]
           ["filled" (vec (keep #(get % "slot") (get rec "fills")))]
           ["applied" (count (applied-ids db world))]
           ["stereotype" proto]])))

(def resumable-states "The states a world is resumed from." #{"stopped" "dormant" "incomplete"})

;; ------------------------------------------------------------------ what a resume asks

(defn filled-text
  "The fills of a world's log, a line each — what it filled, said short: the conversation
  is not taken up again (the fills are in the graph), so the world is told what stands."
  [rec]
  (str/join "\n" (for [{:strs [slot status value]} (get rec "fills")]
                   (str "- `" slot "` (" (or status "filled") "): "
                        (text/truncate (str/join " " (re-seq #"(?U)\S+" (if (string? value) value (frame/canonical value)))) 240)))))

(defn note
  "What a resumed world is told before the first slot it is asked (frame.json's
  \"resume_note\", in the harness's words)."
  [world rec stop open frozen?]
  (frame/fill-in (get @frame/spec "resume_note")
                 {:why (or (frame/stop-text stop) "it ended with slots open")
                  :filled (let [t (filled-text rec)] (if (str/blank? t) "(none)" t))
                  :instance world
                  :frozen (if frozen? (get @frame/spec "resume_frozen_note") "")
                  :open (str/join ", " (map #(str "`" % "`") open))}))

(defn- run-naming
  "The newest task run that names `world`: chose it, or began it (its events) -> the run's
  record, or nil."
  [world]
  (last (filter (fn [r] (or (= world (get r "world"))
                            (some #(= world (get % "instance")) (get r "events"))))
                (task-runs/runs))))

(defn plan
  "What a resume of `world` would do, in `db` -> {:world :state :stop :open (the slots it
  would ask, in order) :frozen (the slots it would not patch: those of a world applied in
  part) :applied (steps done) :note (what it is told) :then (what follows, in words) :run
  (the task run that names it)}. Refused where the world cannot be resumed: retired,
  completed, live, or nothing open."
  [db world]
  (let [world (strip-ref world)
        _     (when-not (str/starts-with? world "frame:task-") (fail "not a world's frame: " world " (frame:task-<id>/<stem>)"))
        [_ rec] (or (log-of world) (fail "no log of " world " under " (.getPath (io/file (frame/scratch) "tasks"))))
        s     (world-state db world)
        run   (run-naming world)
        open  (get s "open")
        frozen (when (pos? (get s "applied" 0)) (get s "filled"))]
    (when-not (resumable-states (get s "state"))
      (fail world " is " (get s "state") ": only a stopped, dormant or incomplete world is resumed"
            (when (= "live" (get s "state")) " (its run is going)")))
    (when (empty? open) (fail world " has no slot open: there is nothing to ask (verify it, or check its plan)"))
    {:world world :state (get s "state") :stop (get s "stop") :open open :frozen (vec frozen) :applied (get s "applied" 0)
     :note (note world rec (get s "stop") open (seq frozen))
     :run (get run "id")
     :then (str "then, as the run goes on: "
                (if (pos? (get s "applied" 0))
                  (str "the world verified again, and the plan checked again: its " (get s "applied") " step(s) done stay done, "
                       "and what the slots filled now make are recorded as the next steps of the same plan, for your approval")
                  "the judge (where the run had not chosen yet), the world verified, its plan checked, for your approval"))}))

(defn render-plan
  "A resume's plan as `frame resume WORLD` prints it without a model."
  [{:keys [world state stop open frozen applied note then run]}]
  (str world " is " state (when stop (str ": " (frame/stop-text stop))) "\n"
       (when run (str "its run: task-run:" run "\n"))
       (when (pos? applied) (str applied " step(s) of its plan are applied; its filled slots stay as they are: "
                                 (str/join ", " frozen) "\n"))
       "a resume asks only these slots, in order: " (str/join ", " open) "\n"
       then "\n\n"
       "what the world is told first:\n\n" note
       "(nothing asked: --model ID resumes it)\n"))

;; ------------------------------------------------------------------ the world resumed

(defn- staged-db
  "`db` with the world's opening and what it staged laid over, where its frame is not in
  `db` (a world the server stopped before it ended: its checkpoint holds them), and staged."
  [db world rec]
  (if (d/entid db [:node/ref world])
    db
    (let [tx (vec (concat (get rec "opening") (get rec "staged")))]
      (when (empty? tx) (fail "the frame of " world " is not in the graph, and its log holds nothing to stage"))
      (stage/add! tx)
      (:db (frame/laid-over db tx)))))

(defn resume-world!
  "Resume the world `world` (`plan`): opened again from its log (wiki.frame-retry/open-again),
  its slots given up open again, its filled slots frozen where its plan was applied in part;
  a new conversation — the task, the stereotype, what it had filled (`note`) and the first
  slot left — run (wiki.frame/run-world, asking `conn`; `model` its name; `stop?`
  run-world's), checkpointed as it goes, its frame staged (unless `stage?` is false), its
  log filed again with the resume in its record (\"resumes\"; the conversation before it
  kept, \"earlier_messages\"). -> {:world the record :instance :st :dir :stem :plan}."
  [{:keys [world conn model db token base max-steps on-event stop? stage?]
    :or {max-steps 12 on-event (fn [_]) stop? (fn [] nil) stage? true}}]
  (when-not conn (fail "a resume asks the world's model: give --model"))
  (let [world (strip-ref world)
        p     (plan db world)
        [_ old] (frame/world-log world)
        db    (staged-db db world old)
        [w msgs] (retry/open-again db world token base)
        w     (assoc w :frozen (set (:frozen p)))
        _     (swap! (:record w) (fn [r] (cond-> (assoc r "open" [])
                                           (seq msgs) (update "earlier_messages" (fnil conj []) msgs))))
        st    (frame/world-st w)
        [i slot] (or (frame/next-slot st @(:record w)) (fail "no slot of " world " is open"))
        ask   (str (frame/fill-in (get @frame/spec "instance_note") {:instance world :stereotype (get st "ref")})
                   (:note p)
                   (frame/slot-question w i slot))
        rec   (frame/run-world w {:conn conn :max-steps max-steps :on-event on-event :stop? stop?
                                  :checkpoint #(frame/checkpoint! w %)
                                  :messages (frame/first-messages (:task-text w) (vec (:images w))
                                                                  (frame/render-stereotype st) ask)})
        entry (into (array-map) (remove (comp nil? second))
                    [["n" (inc (count (get old "resumes")))] ["model" (some-> model str not-empty)]
                     ["asked" (:open p)] ["stopped" (:stop p)] ["frozen" (not-empty (:frozen p))]])
        rec   (update rec "resumes" (fnil conj []) entry)]
    (when stage? (stage/add! (get rec "staged")))
    (frame/file-world! w rec)
    {:world rec :instance world :st (frame/world-st w) :dir (:dir w) :stem (:stem w) :plan p}))

;; ------------------------------------------------------------------ the run resumed

(defn- run-worlds
  "The worlds a run's events say it began, in order."
  [run]
  (vec (distinct (keep #(when (= "world" (get % "type")) (get % "instance")) (get run "events")))))

(defn- chose
  "The world a run chose (its last \"chosen\" event's), or nil."
  [run]
  (some #(when (= "chosen" (get % "type")) (not-empty (str (get % "ref")))) (reverse (get run "events"))))

(defn- logged-run
  "A world as the judge is given it (wiki.frame/choose!): its log's record, the stereotype
  it delegates to in `db`."
  [db world]
  (let [[_ rec] (frame/world-log world)
        st (frame/stereotype db (prototype-of db world rec))]
    {:stem (subs world (inc (str/last-index-of world "/"))) :instance world :st st :world rec}))

(defn continue-run!
  "Take the stopped task run `run` (its record) up where it stopped (`wiki.task-runs/resume!`'s
  work): each world of it that is stopped or incomplete resumed (`resume-world!`) — only the
  one it chose, where it had chosen — then, where it had not chosen, the judge among those that
  finished complete; then the world chosen verified and its plan checked, as up-to-approval!
  does. A run that began no world begins again (wiki.frame/orchestrate). `conn`, `model`: the
  orchestrator's; `world-conn`, `world-model`: the worlds' (else the same); `db` (fn []) the
  graph as it is now; `emit` each event. -> {:choice :ref} or, where it stopped again,
  {:stopped :ref}."
  [run {:keys [conn model world-conn world-model token base db emit max-steps] :or {max-steps 12}}]
  (let [wconn  (or world-conn conn)
        wm     (or world-model model)
        mark   (stage/mark)
        halt   (atom nil)
        chosen (chose run)
        worlds (if chosen [chosen] (run-worlds run))]
    (if (empty? worlds)
      ;; nothing begun: the run begun again
      (let [docs (mapv #(frame/doc-for % {:log (fn [s] (emit {"type" "extract" "text" s}))}) (ingest/documents (get run "source") (get run "item")))
            out  (frame/orchestrate {:conn conn :model model :world-conn wconn :world-model wm :task (get run "task")
                                     :docs docs :token token :base base :on-event emit :db (db)})]
        (if-let [w (:ref out)]
          (let [r (verify/up-to-approval! {:conn wconn :model wm :world w :token token :base base :db (db) :mark mark :emit emit
                                           :stop? (constantly (:halt out))})]
            (cond-> {:choice (:choice out) :ref w} (:stopped r) (assoc :stopped (:stopped r))))
          {:stopped (:stopped out)}))
      (do
        (doseq [w worlds
                :let [s (world-state (db) w)]
                :when (and (nil? @halt) (resumable-states (get s "state")) (seq (get s "open")))]
          (emit {"type" "world" "world" (subs w (inc (str/last-index-of w "/"))) "instance" w "stereotype" (get s "stereotype")
                 "text" (str "world " w " resumed: asking " (str/join ", " (get s "open")))})
          (let [r    (resume-world! {:world w :conn wconn :model wm :db (db) :token token :base base :max-steps max-steps
                                     :on-event emit :stop? #(deref halt)})
                fin  (:st r)
                stem (:stem r)
                filled (count (filter (set (map #(get % "name") (get fin "slots"))) (map #(get % "slot") (get-in r [:world "fills"]))))
                stop (get-in r [:world "stopped"])]
            (when (and stop (frame/halts-run? stop)) (reset! halt (assoc stop "world" w)))
            (emit (frame/world-done-event {:stem stem :instance w :world (:world r)} fin filled))))
        (let [runs (mapv #(logged-run (db) %) worlds)
              stop (frame/no-world-to-judge runs @halt)]
          (if stop
            {:stopped (cond-> stop chosen (frame/ordered "world" chosen))}
            (let [ref (or chosen
                          (let [[id _ task] (frame/world-log (first worlds))
                                docs (mapv #(frame/doc-for % {:db (db)}) (or (get task "docs") (get task "data") []))]
                            (:ref (frame/choose! {:conn conn :model model :world-model wm
                                                  :task-text (frame/render-task (get task "text") docs)
                                                  :frames (mapv :st runs) :picked-why "resumed"
                                                  :runs (filterv frame/judgeable? runs) :all runs
                                                  :id id :dir (io/file (frame/scratch) "tasks" id) :emit! emit}))))
                  r   (verify/up-to-approval! {:conn wconn :model wm :world ref :token token :base base :db (db) :mark mark :emit emit})]
              (cond-> {:choice (subs ref (inc (str/last-index-of ref "/"))) :ref ref}
                (:stopped r) (assoc :stopped (:stopped r))))))))))

(defn resume-run!
  "Resume the task run `id` in the background (wiki.task-runs/resume!: under its own id) by
  `continue-run!` -> resume!'s answer."
  [id {:keys [model world-model] :as opts}]
  (task-runs/resume! id {:model model :world-model (or world-model model) :on-end (:on-end opts)
                         :work (fn [run emit] (continue-run! run (assoc opts :emit emit)))}))

;; ------------------------------------------------------------------ the command

(defn- run-id-of [arg]
  (let [a (str/trim (str arg))]
    (cond (str/starts-with? a "task-run:") (subs a (count "task-run:"))
          (re-matches #"[0-9a-f]{12}" a) a
          :else nil)))

(defn run
  "`frame resume WORLD|task-run:ID [--model ID]`: without a model, what a resume would ask
  (`plan`; nothing is asked); with one, the run that names the world resumed (`resume-run!`)
  and followed to its end, or — where no run names it — the world alone (`resume-world!`)."
  [arg {:keys [conn model max-steps db]}]
  (let [db    (or db ((requiring-resolve 'wiki.graph.store/load-db)) (fail "graph/db.json missing — run: wiki build-index"))
        rid   (run-id-of arg)
        rrec  (when rid (or (task-runs/read-run rid) (fail "no task run " rid)))
        world (if rrec
                (or (get (task-runs/stopped-of rrec) "world") (get rrec "world") (first (run-worlds rrec)))
                (strip-ref arg))]
    (if-not conn
      (do (if (and rrec (nil? world))
            (println (str "task-run:" rid " began no world: a resume begins it again (" (task-runs/resume-text (task-runs/stopped-of rrec)) ")"))
            (print (render-plan (plan db world))))
          (flush) 0)
      (let [run (or rrec (run-naming world))]
        (if-let [id (when (and run (task-runs/stopped-of run)) (get run "id"))]
          (let [out (resume-run! id {:conn conn :model model :max-steps (or max-steps 12)
                                     :db #((requiring-resolve 'wiki.graph.store/load-db))})]
            (cond (:error out) (fail (:error out))
                  (:running out) (fail "task-run:" (:running out) " is going: it is not resumed while it runs")
                  :else (do (task-runs/follow id (count (get run "events")) #(do (println (get % "text")) (flush)))
                            (let [r (task-runs/read-run id)]
                              (println (str "task-run:" id " " (get r "status") (when-let [e (get r "error")] (str ": " e))))
                              (if (= "done" (get r "status")) 0 1)))))
          (let [{rec :world :keys [instance stem dir]} (resume-world! {:world world :conn conn :model model :db db
                                                                     :max-steps (or max-steps 12)
                                                                     :on-event (frame/printed-event println)})]
            (println (str instance ": " (if-let [s (get rec "stopped")] (str "stopped again, " (frame/stop-text s))
                                              (if (true? (get rec "complete")) "complete" (str "incomplete: mandatory " (str/join ", " (get rec "mandatory_open")) " open")))))
            (println (str "staged; its log " stem " in " (.getPath ^java.io.File dir)))
            (println (str "next: frame verify " instance " --model ID, then frame write " instance " (its plan)"))
            0))))))
