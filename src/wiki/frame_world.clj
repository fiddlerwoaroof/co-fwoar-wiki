(ns wiki.frame-world
  "A world over MCP (ticket:b4dbca50; the spec's section 10): an agent elsewhere — a
  Claude Code session, one reaching the server through wiki-remote — is a world, driven
  a step at a time by the same functions the harness's own model loop calls (wiki.frame:
  `open-world`, `next-slot`, `fill-slot!`, `world-read!`), so a fill is checked, recorded
  and laid over the world's reading one way whoever makes it.

  The server's /mcp offers it as ten tools (wiki.server/mcp-tool):

    frame_instantiate {stereotype, task, data?, agent?, request_id}
                      a world of the stereotype on the task -> its frame's ref, its
                      task, its pin, the agenda and the slot it is asked first
    frame_agenda      {world} -> the slots in the order the agenda asks them, what each
                      has come to, the slot asked now and its question
    frame_read        {world, slot?} -> the frame read through its pin (wiki.frame/world-map),
                      or one slot of it
    frame_fill        {world, slot, value, status, basis, more?, request_id} -> what
                      fill_slot answers a world: recorded, an item kept, or refused and why
    frame_patch       {world, slot, value, status, basis, why, request_id} -> what
                      patch_slot answers: a slot filled before filled again, its old fill
                      kept as superseded, the checks that read it judged again
    frame_excuse      {world, validator, slot?, why, kind?, request_id} -> a serious or
                      trivial violation recorded on the world, excused
    frame_switch      {world, why, to?, request_id} -> the world's frame does not fit, and
                      it goes on in one that does: its prototype re-pointed (by a
                      difference pointer, or to a stereotype named, a candidate pointer),
                      its fills kept and judged again, and the new agenda answered
                      (ticket:9f2a17e4, ticket:5ab01786)
    frame_finish      {world, give_up?, why?, request_id} -> the world ends as the
                      harness's own loop ends one (wiki.frame/finish-world!): the frame's
                      own validators, :frame/saw, the refinements its fills propose, its
                      summary; refused while a mandatory slot is to come unless it gives
                      up (ticket:4292063f). Once: a later finish answers what the first
                      did, and a fill, patch or switch after it is refused (E_FINISHED); an
                      excuse is not (the frame's own checks are found only at the end).
                      A world never finishes by itself: an agenda with nothing left says
                      to call it
    frame_judge       {task, choice?, why?, runner_up?, request_id} -> the worlds of the
                      task this caller opened, every one finished, judged as the
                      orchestrator judges its own (wiki.frame-judge): ranked by the
                      fixed order, the caller choosing among those tied at the top and
                      saying why (with several tied and no choice, the ranking and
                      their summaries, and nothing written); the verdicts staged
                      (ticket:ef514889)
    frame_call        {world, tool, arguments} -> one of the world's read tools
                      (read_page, search_wiki, graph_query, view_page, run_script), read
                      under the world's capability and recorded on the world, as its
                      own model's reads are (what a slot :slot/reads asks is checked
                      against them)

  **Authority.** Every one needs the `world` operation (wiki.cap), asked of the
  request's token with the world's frame as the ref (instantiate, which names none, with
  none), beside the `mcp` that opens the endpoint. What a call reads, it reads under the world's capability: the
  request's own token narrowed, server-side and anew for each call, by
  wiki.frame/world-token — `allow read,embed` and the `confine` caveat that keeps every
  other world's frame and task from it, but the worlds' frames its task's data names
  (a generalizer's: `data` may name them, as `frame run --data` does) — never more than
  the caller's token reads. No
  token is ever in an answer, the record or the graph: the record keeps the token's id
  (\"caller\"), and a world answers only a call whose token has the id of the one that
  opened it.

  **Writes go to the stage only** ([[facts#8ffe3abb]]): the task and the frame when it is
  opened, each fill and what the world was shown as they come (wiki.graph.stage), and
  its log (scratch/frames/tasks/<task>/<stem>.json and .md, written whole after every
  call). A world is held in memory while the server runs and taken up again from its
  log and the stage after a restart — reading its stereotype as its pin reads it
  (wiki.frame/pinned-stereotype), not as it is now; where that cannot be read (no past
  kept, or none to keep) and the stereotype has changed since, it reads it as it is and
  its pin says so (\"reading\" live, and why). Its question and answers name the tools it
  has (frame_fill, frame_patch, frame_switch, frame_finish: `tool-names`), not the
  harness's own loop's. Its graph_query cut of the graph is kept on the world for the
  caller's capability, made again only when the world's reading or the capability
  changes (`cut-of`).

  **Idempotence** (the spec's API-1, as [[sync-spec]]): instantiate and every write (fill, patch, excuse, switch, finish) carry a
  writer-made `request_id`; the first answer to it is recorded in the world's log beside
  the write, and the same id again gets that answer and writes nothing — a refusal
  included, so a fill refused is sent again under a new id. The log is written before
  the stage, what is to be staged in it (`stage-logged!`), so a crash between them
  leaves the write to be staged when the world is next taken up or written (`settle!`),
  never staged twice (ticket:ef514889). frame_judge records only a judgment: a refusal
  of it, or the ranking it answers when a choice is to be made, writes nothing."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame :as frame]
            [wiki.frame-judge :as judge]
            [wiki.graph.stage :as stage]
            [wiki.plugin :as plugin]
            [wiki.text :as text]))

(def tools "The world's read tools an agent elsewhere may call through frame_call."
  #{"read_page" "search_wiki" "graph_query" "view_page" "run_script"})

(def tool-names
  "What a world over MCP calls its own tools (wiki.frame/loop-tools' keys): its
  question names frame_fill where the harness's own model is told fill_slot
  (ticket:ef514889)."
  {:fill_tool "frame_fill" :patch_tool "frame_patch" :excuse_tool "frame_excuse" :switch_tool "frame_switch"
   :finish_step "call frame_finish to end the world"})

(defonce ^:private open-worlds (atom {})) ; frame ref -> {:w world :lock monitor :cut (atom [key cut])}

(def ^:private monitor "Instantiation and taking a world up, one at a time." (Object.))

(defn- error
  "An answer that refuses: a machine code (the spec's API-3) and a message."
  [code & msg]
  {:answer {"code" code "error" (apply str msg)} :error? true})

(defn- blank? [x] (str/blank? (str (or x ""))))

(defn- world-ref?
  "Is `ref` a world's frame as instantiate names it (frame:task-<id>/<stem>)? -> [id stem]."
  [ref]
  (when-let [[_ id stem] (re-matches #"frame:task-([0-9a-f]{12})/([A-Za-z0-9][A-Za-z0-9._-]*)" (str ref))]
    (when-not (str/includes? stem "..") [id stem])))

;; ------------------------------------------------------------------ answers

(defn- slot-info [w [i slot]]
  (when slot
    (let [pending (get @(:record w) "pending")]
      (cond-> {"slot" (get slot "name") "question" (frame/slot-question w i slot)
               "shape" (get slot "shape")}
        (true? (get slot "mandatory")) (assoc "mandatory" true)
        (get slot "schema") (assoc "type" (get slot "type") "schema" (get slot "schema"))
        (get slot "makes") (assoc "makes" (get slot "makes"))
        (seq (get slot "reads")) (assoc "reads" (get slot "reads"))
        (some? (get slot "default")) (assoc "default" (get slot "default"))
        (seq (get pending "items")) (assoc "items_so_far" (count (get pending "items")))))))

(def ^:private nothing-left
  "What a world is told when its agenda has nothing more to ask."
  (str "nothing is left to fill: call frame_finish to end the world (the frame's own checks "
       "run, what it was shown is laid on its frame, the refinements its fills propose are said)"))

(defn agenda-answer
  "Where a world stands: the stereotype it reads and its pin, the slot asked now (and
  its question, as the world's prompt puts it), every slot in the agenda's order with what it has come to, whether a
  mandatory slot is open, the stereotype its frame delegates to now, and — once nothing
  is asked — that it is to be finished (frame_finish), or that it has been."
  [w]
  (let [{:keys [record instance]} w
        st      (frame/world-st w)
        rec     @record
        at      (frame/next-slot st rec)
        ;; the frame asked now: this world's, or one that is a part of it
        now-w   (if at (frame/asking w) w)
        now     (if (identical? now-w w) at (frame/next-slot (frame/world-st now-w) @(:record now-w)))
        fills   (into {} (map (juxt #(get % "slot") identity) (get rec "fills")))
        given   (set (map #(get % "slot") (get rec "open")))]
    (merge {"world" instance
            ;; the stereotype its frame delegates to now (another after a switch), and how
            ;; it is read: at its pin, or live and why (a world taken up again: `pinned`)
            "stereotype" (get st "ref")
            "pin" (get rec "pin")
            "next" (slot-info now-w now)}
           (when-not (identical? now-w w)
             {"part" {"world" (:instance now-w) "stereotype" (get (frame/world-st now-w) "ref") "of" (get-in at [1 "name"])
                      "item" (get @(:record now-w) "item")}})
           (cond
             (get rec "finished") {"finished" true}
             (nil? at) {"note" nothing-left})
           ;; the refinements its fills propose now (the spec's 5.4: a follow-up, never a switch)
           {"refinements" (not-empty (vec (for [l (frame/holding-links @(:conn (:reading w)) instance st "refines")]
                                            (select-keys l ["to" "why" "rank"]))))
            "agenda" (vec (for [s (frame/agenda st) :let [n (get s "name")]]
                            (cond-> {"slot" n
                                     "state" (cond (fills n) "filled" (given n) "given up"
                                                   (= n (get-in at [1 "name"])) "asked now" :else "to come")}
                              (fills n) (assoc "status" (get-in fills [n "status"]))
                              (true? (get s "mandatory")) (assoc "mandatory" true))))}
           (frame/world-status w))))

;; ------------------------------------------------------------------ the log

(defn- world-file [id stem] (io/file (frame/scratch) "tasks" id (str stem ".json")))

(defn- persist! [w] (frame/file-world! w @(:record w)))

;; What a write stages is written in the world's log before the stage (API-1, as
;; [[sync-spec]] has it: the id is recorded with the write): under "unstaged", by the
;; key that names it (a request id, or a read's), beside the answer. Then it is staged,
;; and the log written again without it. A crash between the two leaves it in the log:
;; whoever takes the world up next stages it — unless the stage already holds every
;; statement of it (the crash came after the stage, before the second write) — so a
;; retried request id is answered from the log and stages nothing twice.

(defn- staged?
  "Does the stage hold every statement of `tx` already?"
  [tx]
  (let [held (set (map frame/canonical (stage/items)))]
    (every? #(held (frame/canonical %)) tx)))

(defn- settle!
  "Stage what a world's log says is still to stage (\"unstaged\"), and write it without."
  [w]
  (when-let [left (not-empty (get @(:record w) "unstaged"))]
    (doseq [[_ tx] (sort-by key left)]
      (when-not (staged? tx) (stage/add! tx)))
    (swap! (:record w) dissoc "unstaged")
    (persist! w)))

(defn- stage-logged!
  "Stage `tx` for world `w` under `k`, its log written first (`settle!`): the record as
  it stands, with `tx` under \"unstaged\"; then the stage; then the log without it."
  [w k tx]
  (swap! (:record w) assoc-in ["unstaged" k] (vec tx))
  (persist! w)
  (when (seq tx) (stage/add! tx))
  (swap! (:record w) update "unstaged" dissoc k)
  (when (empty? (get @(:record w) "unstaged")) (swap! (:record w) dissoc "unstaged"))
  (persist! w))

(defn- pinned
  "The stereotype a world taken up reads (ticket:ef514889): its frame's prototype as its
  pin reads it (wiki.frame/pinned-stereotype: as of the commit pinned, where the store
  keeps that past) in `db` — the graph with what the stage holds of the world laid
  over. -> [stereotype pin], the pin as the record says it: read at the pin where the
  stereotype read is the version pinned; else read live, and why. The record's own
  stereotype (`id`) as `db` has it now where the frame is not in `db`."
  [db ref id rec-pin]
  (let [e      (d/entity db [:node/ref ref])
        pinned (:frame/pinned-version e)
        commit (:frame/pinned-to e)
        st     (or (frame/pinned-stereotype db ref) (frame/stereotype db id))
        v      (frame/version st)]
    (if (or (nil? pinned) (= pinned v))
      [st (cond-> (or rec-pin {}) pinned (assoc "version" pinned))]
      [st (cond-> {"version" pinned "now" v "reading" "live"
                   "why" (str "taken up again after a restart, its stereotype is version " v
                              ", not the version pinned, and "
                              (if commit "the store here keeps no past of it at the commit pinned"
                                  "it was not committed when the world was opened, so it has no past to be read")
                              ": the world now reads it as it is")}
            commit (assoc "commit" commit))])))

(defn- take-up
  "A world opened over MCP, taken up again from its log and the stage (after a
  restart): what its log says is still to stage staged first (`settle!`), its reading
  of `db` with what the stage holds of its task and frame laid over, its stereotype as
  its pin reads it there (`pinned`). nil for a frame no agent opened."
  [ref db]
  (when-let [[id stem] (world-ref? ref)]
    (let [f (world-file id stem)]
      (when (.isFile f)
        (let [rec (json/read-str (slurp f))]
          (when (= "mcp" (get rec "over"))
            (let [task (let [t (io/file (frame/scratch) "tasks" id "task.json")]
                         (when (.isFile t) (json/read-str (slurp t))))
                  ;; staged before it is read: what a crash left between the log and the stage
                  _    (doseq [[_ tx] (sort-by key (get rec "unstaged"))]
                         (when-not (staged? tx) (stage/add! tx)))
                  rd   (frame/reading db)
                  own? (fn [r] (let [r (str r)]
                                 (or (= r ref) (str/starts-with? r (str ref "/")) (= r (str "task:" id)))))
                  _    (frame/transact! rd (filter #(and (map? %) (own? (get % ":node/ref"))) (stage/items)))
                  ;; its stereotype at its pin, not as it is now (ticket:ef514889)
                  [st pin] (pinned @(:conn rd) ref (get rec "world") (get rec "pin"))
                  w    {:st st :proto (atom st) :task (get task "text") :tool-names tool-names
                        :docs (mapv (fn [r] {:ref r}) (get task "data")) :images []
                        :id id :dir (.getParentFile f) :stem stem :instance ref :reading rd :model (get rec "model")
                        :record (atom (assoc (dissoc rec "task" "model" "stereotype") "pin" pin))}]
              (when (get rec "unstaged")
                (swap! (:record w) dissoc "unstaged")
                (persist! w))
              w)))))))

(defn- with-lock
  "Run `f` holding the world's lock (`held`'s): one call at a time on a world."
  [{:keys [lock]} f]
  (locking lock (f)))

(defn- held
  "The world `ref` names, held in memory or taken up again -> {:w :lock}, or nil."
  [ref db]
  (or (get @open-worlds ref)
      (locking monitor
        (or (get @open-worlds ref)
            (when-let [w (take-up ref db)]
              (let [h {:w w :lock (Object.) :cut (atom nil)}]
                (swap! open-worlds assoc ref h)
                h))))))

(defn- bound
  "The world `ref` for this caller -> [{:w :lock} nil], or [nil refusal]: the `world`
  operation on its frame, and the token that opened it (by its id)."
  [{:keys [caller may-world? db]} ref]
  (let [ref (str/trim (str (or ref "")))]
    (cond
      (= "" ref) [nil (error "E_BAD_REQUEST" "'world' is required: the frame instantiate answered")]
      (not (may-world? ref)) [nil (error "E_NOT_VISIBLE" "this capability does not allow 'world' on " ref)]
      :else
      (let [h (held ref (db))]
        (cond
          (nil? h) [nil (error "E_UNKNOWN_REF" "no world " ref " was opened by an agent here")]
          (not= caller (get @(:record (:w h)) "caller"))
          [nil (error "E_NOT_VISIBLE" "world " ref " was opened under another capability")]
          :else [h nil])))))

(defn- cut-of
  "The cut of the graph a world's graph_query reads (wiki.frame's reading :cut: [the db
  it was cut from, the cut]), kept on the world held `h` for the caller's capability
  (`cut-key`, a digest of the token presented and its endpoint, made by the server: no
  token is kept): a call under the same capability reads the cut the last one made, so
  long as the world's reading has not changed since (the cut is made again when it has);
  a call under another capability — a token of the same id narrowed further — is given a
  cut of its own, and the last one is dropped (ticket:ef514889)."
  [h {:keys [cut-key]}]
  (let [[k c] @(:cut h)]
    (if (and (some? cut-key) (= k cut-key))
      c
      (let [c (atom nil)]
        (reset! (:cut h) [cut-key c])
        c))))

(defn- under
  "The world as this call reads it: its reading under the authority of the caller's
  token narrowed to it (wiki.frame/world-token, made anew for each call), and the cut
  of the graph it reads under that authority (`cut-of`)."
  [h {:keys [authorize] :as caller}]
  (let [w (:w h)]
    (update w :reading assoc :authority (dissoc (authorize (:instance w) (:id w) (mapv :ref (:docs w))) :id)
            :cut (cut-of h caller))))

(defn- stage-saw!
  "Lay what a read showed the world `w`, or the part of it `in` that read it, on its frame,
  and stage it with whatever else the read recorded since its record held `n0` statements
  (its log written first, `stage-logged!`)."
  [w in n0 refs]
  (when-let [tx (frame/saw-tx (:reading in) (:instance in) refs)]
    (frame/transact! (:reading in) tx)
    (swap! (:record in) update "staged" into tx))
  (if-let [tx (seq (drop n0 (get @(:record w) "staged")))]
    (stage-logged! w (str "read-" (count (get @(:record w) "reads"))) tx)
    (persist! w)))

;; ------------------------------------------------------------------ the tools

(defn instantiate!
  "frame_instantiate: open a world of `stereotype` on the task over MCP. -> {:answer
  :error?}."
  [{:keys [caller may-world? may-read? authorize db]} {:strs [stereotype task data agent request_id]}]
  (cond
    (blank? request_id) (error "E_BAD_REQUEST" "'request_id' is required: a writer-made id, so a call sent again opens no second world")
    (blank? stereotype) (error "E_BAD_REQUEST" "'stereotype' is required (a stereotype id)")
    (blank? task) (error "E_BAD_REQUEST" "'task' is required: what the task is, in words")
    (not (may-world? nil)) (error "E_NOT_VISIBLE" "this capability does not allow 'world'")
    :else
    (try
      (plugin/ensure-loaded!)
      (let [db    (db)
            st    (frame/stereotype db (str stereotype))
            data  (cond (nil? data) [] (sequential? data) (mapv str data) :else [(str data)])
            docs  (mapv #(frame/doc-for % {:extract? false :db db}) data)
            unread (seq (for [{:keys [ref raw]} docs r (keep identity [ref raw]) :when (not (may-read? r))] r))
            undone (seq (for [{:keys [raw text image]} docs :when (and raw (not image) (blank? text))] raw))
            {:keys [applies? gates]} (frame/applies st task docs)]
        (cond
          unread (error "E_NOT_VISIBLE" "this capability does not allow reading " (str/join ", " unread))
          undone (error "E_BAD_REQUEST" (str/join ", " undone) " has no extraction: extract it first (bin/wiki extract)")
          (not applies?) (error "E_GATED" "stereotype '" stereotype "' does not apply to this task: its gate "
                                (str/join ", " (for [[g ok] gates :when (not ok)] (json/write-str g))) " fails")
          :else
          (locking monitor
            (let [id   (frame/task-id (frame/render-task task docs))
                  dir  (io/file (frame/scratch) "tasks" id)
                  seen (first (for [stem (when (.isDirectory dir) (frame/worlds-of dir))
                                    :let [rec (try (json/read-str (slurp (io/file dir (str stem ".json"))))
                                                   (catch Exception _ nil))]
                                    :when (and (= "mcp" (get rec "over")) (= caller (get rec "caller"))
                                               (= (str request_id) (get rec "opened_by")))]
                                (get-in rec ["requests" (str request_id)])))]
              (if seen
                ;; answered before; what a crash left unstaged is staged as the world is taken up
                (do (when-let [h (held (get seen "world") db)] (with-lock h #(settle! (:w h))))
                    {:answer seen :error? false})
                (let [w (assoc (frame/open-world {:st st :task task :docs docs :model (if (blank? agent) "an agent over MCP" (str agent))
                                                  :db db :authorize authorize})
                               :tool-names tool-names)]
                  (frame/focus! w)
                  (swap! (:record w) assoc "over" "mcp" "caller" caller "opened_by" (str request_id))
                  (let [answer (merge (agenda-answer w)
                                      {"task" (str "task:" (:id w)) "stereotype" (get st "ref")
                                       "version" (frame/version st) "pin" (get @(:record w) "pin")})]
                    (swap! (:record w) assoc-in ["requests" (str request_id)] answer)
                    ;; the log first, with the opening to stage; then the stage (`stage-logged!`)
                    (stage-logged! w (str "request-" request_id) (into (vec (:opening w)) (get @(:record w) "staged")))
                    (swap! open-worlds assoc (:instance w) {:w w :lock (Object.) :cut (atom nil)})
                    {:answer answer :error? false})))))))
      (catch clojure.lang.ExceptionInfo e
        (if (:wiki/error (ex-data e)) (error "E_UNKNOWN_REF" (ex-message e)) (throw e))))))

(defn agenda
  "frame_agenda: where the world stands."
  [caller {:strs [world]}]
  (let [[h refused] (bound caller world)]
    (or refused {:answer (agenda-answer (:w h)) :error? false})))

(defn read-frame
  "frame_read: the world's frame read through its pin, or its slot `slot`."
  [caller {:strs [world slot]}]
  (let [[h refused] (bound caller world)]
    (or refused
        (let [w  (:w h)
              fr (frame/world-map @(:conn (:reading w)) (:instance w))]
          (if (blank? slot)
            {:answer fr :error? false}
            (if-let [s (first (filter #(= (str slot) (get % "name")) (get fr "slots")))]
              {:answer s :error? false}
              (error "E_UNKNOWN_REF" "the frame has no slot \"" slot "\"")))))))

(defn- write!
  "A write to the world `world` under a writer-made `request_id` (API-1): `step` —
  (fn [w]) -> {:answer} — run once, holding the world's lock, what it added to the
  record's staged statements staged and its answer recorded in the world's log beside it; the same id again gets that answer
  and writes nothing. An answer whose result is an error is a refusal (E_REFUSED)."
  [caller world request_id what step]
  (let [[h refused] (bound caller world)]
    (cond
      refused refused
      (blank? request_id) (error "E_BAD_REQUEST" "'request_id' is required: a writer-made id, so a " what " sent again is not made twice")
      :else
      (with-lock h
        (fn []
          (let [w   (:w h)
                rid (str request_id)]
            (settle! w)
            (if-let [seen (get-in @(:record w) ["requests" rid])]
              {:answer seen :error? (contains? seen "code")}
              (let [w (under h caller)
                    n0  (count (get @(:record w) "staged"))
                    {:keys [answer]} (step w)
                    ;; what the program fills next is filled in the same write
                    _   (when-not (get @(:record w) "finished") (frame/focus! w))
                    tx  (vec (drop n0 (get @(:record w) "staged")))
                    answer (merge {"world" (:instance w)} answer
                                  (when (and (str/starts-with? (str (get answer "result")) "error:")
                                             (not (contains? answer "code")))
                                    {"code" "E_REFUSED"})
                                  (select-keys (agenda-answer w) ["next" "part" "note" "finished" "complete" "mandatory_open" "unresolved" "switches" "orphaned" "stereotype"]))]
                ;; the answer and what it stages in the log first, then the stage (API-1)
                (swap! (:record w) assoc-in ["requests" rid] answer)
                (stage-logged! w (str "request-" rid) tx)
                {:answer answer :error? (contains? answer "code")}))))))))

(defn- finished
  "The refusal of a write that would change a finished world's fills, or nil."
  [w what]
  (when (get @(:record w) "finished")
    {:answer {"result" (str "error: this world has finished (frame_finish): no " what " is made after its end")
              "code" "E_FINISHED" "recorded" false}}))

(defn fill!
  "frame_fill: fill the slot the world is asked now, as fill_slot does."
  [caller {:strs [world request_id] :as args}]
  (write! caller world request_id "fill"
          (fn [w]
            (or (finished w "fill")
                (let [w    (frame/asking w)
                      slot (get-in (frame/next-slot (frame/world-st w) @(:record w)) [1 "name"])
                      {:keys [result filled? more?]} (frame/fill-slot! w (dissoc args "world" "request_id") nil)]
                  {:answer (merge {"slot" slot "result" result "recorded" (boolean filled?)} (when more? {"more" true}))})))))

(defn patch!
  "frame_patch: fill again a slot the world filled, as patch_slot does (wiki.frame/patch-slot!)."
  [caller {:strs [world request_id slot] :as args}]
  (write! caller world request_id "patch"
          (fn [w]
            (or (finished w "patch")
                ;; (a slot of the part asked now, where it filled one of that name)
                (let [part (frame/asking w)
                      in   (if (some #(= (str slot) (get % "slot")) (get @(:record part) "fills")) part w)
                      {:keys [result patched?]} (frame/patch-slot! in (dissoc args "world" "request_id") nil)]
                  {:answer {"slot" (str slot) "result" result "recorded" (boolean patched?)}})))))

(defn excuse!
  "frame_excuse: excuse a serious or trivial violation recorded on the world, as excuse
  does (wiki.frame/excuse!)."
  [caller {:strs [world request_id validator] :as args}]
  (write! caller world request_id "excuse"
          (fn [w]
            (let [part (frame/asking w)
                  in   (if (some #(and (= (str validator) (get % "name")) (= "violated" (get % "outcome"))) (get @(:record part) "validations")) part w)
                  {:keys [result excused?]} (frame/excuse! in (dissoc args "world" "request_id"))]
              {:answer {"validator" (str validator) "result" result "recorded" (boolean excused?)}}))))

(defn switch!
  "frame_switch: the world says its frame does not fit, as switch_frame does
  (wiki.frame/switch-world!), and goes on in the one it switches to: the answer is the
  switch (\"result\" says what was kept, reopened and orphaned, and the frame it now
  fills) and the new agenda (\"next\", the slot that frame asks now). A complaint that
  led nowhere (no stereotype named, no pointer holding) is recorded, and the world goes
  on in its frame (\"recorded\" true, \"switched\" false)."
  [caller {:strs [world request_id] :as args}]
  (write! caller world request_id "switch"
          (fn [w]
            (or (finished w "switch")
                (when-not (identical? w (frame/asking w))
                  {:answer {"result" (get @frame/spec "part_no_switch") "recorded" false "switched" false}})
                (let [{:keys [result switched? complained?]} (frame/switch-world! w (dissoc args "world" "request_id"))]
                  {:answer {"result" result "recorded" (boolean (or switched? complained?)) "switched" (boolean switched?)}})))))

(defn- to-come
  "The slots of the agenda a world has not done with, in its order -> [slot map]."
  [st rec]
  (let [done (frame/settled-slots rec)]
    (filterv #(not (done (get % "name"))) (frame/agenda st))))

(defn finish!
  "frame_finish: end the world as the harness's own loop ends one (wiki.frame/finish-world!):
  its frame's own validators run over the whole of it, what it was shown laid on its
  frame (:frame/saw), the refinements its fills propose recorded (:frame/refinement).
  A mandatory slot still to come refuses it, unless `give_up` is true — then every slot
  still to come is given up, as run-world gives up a slot its steps ran out on (the items
  recorded first filled, the slot open, `why` the reason kept); a slot that is not
  mandatory still to come is given up so in any case. Once only: a world finished answers
  every later frame_finish with what the first did, and refuses fills, patches and
  switches (E_FINISHED). -> the validators of the frame, the refinements, whether it is
  complete, and its summary (the Markdown the judge reads)."
  [caller {:strs [world request_id give_up why]}]
  (write! caller world request_id "finish"
          (fn [w]
            (let [{:keys [record]} w
                  st  (frame/world-st w)
                  rec @record]
              (if-let [done (get rec "finished")]
                {:answer done}
                (let [left  (to-come st rec)
                      must  (filterv #(true? (get % "mandatory")) left)
                      give? (contains? #{true "true"} give_up)]
                  (if (and (seq must) (not give?))
                    {:answer {"result" (str "error: a mandatory slot is still to come ("
                                            (str/join ", " (map #(get % "name") must))
                                            "): fill it, or finish with give_up true to leave it open")
                              "recorded" false}}
                    (let [why   (if (blank? why) "not filled before the world finished" (str "given up at the end: " (str/trim (str why))))
                          ;; (one given up may leave a list empty that slots were to be made for)
                          _     (while (frame/next-slot (frame/world-st w) @record) (frame/give-up-current! w why nil))
                          fin   (frame/finish-world! w)
                          done  (merge {"result" "finished" "recorded" true
                                        "validations" (vec (for [v (get fin "validations") :when (nil? (get v "slot"))]
                                                             (select-keys v ["name" "kind" "grade" "message" "outcome" "rows" "why"])))
                                        "refinements" (vec (get fin "refinements"))
                                        "summary" (frame/summary-md st fin)}
                                       (when (seq left) {"given_up" (mapv #(get % "name") left)})
                                       (select-keys fin ["complete" "mandatory_open" "unresolved" "switches" "orphaned"]))]
                      (swap! record assoc "finished" done)
                      {:answer done}))))))))

;; ------------------------------------------------------------------ the judge

(def ^:private judging "One judgment at a time." (Object.))

(defn- task-id-of
  "A task named as frame_judge takes it (task:<id>, or the id) -> its id, or nil."
  [x]
  (second (re-matches #"(?:task:)?([0-9a-f]{12})" (str/trim (str (or x ""))))))

(defn- read-log [^java.io.File f]
  (try (json/read-str (slurp f)) (catch Exception _ nil)))

(defn- callers-worlds
  "The worlds of task `id` this caller opened over MCP: their frames' refs, in order."
  [caller id]
  (let [dir (io/file (frame/scratch) "tasks" id)]
    (vec (for [stem (when (.isDirectory dir) (frame/worlds-of dir))
               :let [rec (read-log (io/file dir (str stem ".json")))]
               :when (and (= "mcp" (get rec "over")) (= caller (get rec "caller")))]
           (str "frame:task-" id "/" stem)))))

(defn- judgment-of
  "The judgment this caller made of task `id` over MCP, if it made one -> [file record]."
  [caller id]
  (let [dir (io/file (frame/scratch) "tasks" id)]
    (first (for [^java.io.File f (sort (or (.listFiles dir) []))
                 :let [n (.getName f)]
                 :when (and (str/starts-with? n "judgment-") (str/ends-with? n ".json"))
                 :let [rec (read-log f)]
                 :when (and (= "mcp" (get rec "over")) (= caller (get rec "caller")))]
             [f rec]))))

(defn- write-judgment! [^java.io.File f rec]
  (text/spit-whole! f (with-out-str (json/pprint rec))))

(defn- stem-of [x]
  (let [x (str/trim (str (or x "")))] (if-let [i (str/last-index-of x "/")] (subs x (inc i)) x)))

(defn judge!
  "frame_judge: judge the worlds of a task this caller opened over MCP, as the
  orchestrator judges its own (wiki.frame-judge/judge): their summary frames ranked by
  the fixed order (JDG-2), and the caller — the judge's model, here — choosing among
  those tied at the top and writing why. Every world must have finished (frame_finish).
  With one world at the top it is chosen; with several and no `choice`, the answer is
  the ranking, who is tied and each world's summary, and nothing is written: call again
  with `choice` (a world tied at the top, by its stem or its frame) and `why`. A choice
  outside those tied is overruled for the first of them, and said (JDG-2). The verdicts
  — each world's :frame/verdict, :frame/why and the summary frame it was ranked by,
  :frame/summary (JDG-3) — are staged, and the judgment filed beside the worlds
  (judgment-<choice>.json, its log written before the stage, as every write's is).
  Needs `world` on every world judged. Once: a later frame_judge of the task answers
  what the first did, and writes nothing."
  [{:keys [caller may-world? db]} {:strs [task choice why runner_up request_id]}]
  (let [id (task-id-of task)]
    (cond
      (blank? request_id) (error "E_BAD_REQUEST" "'request_id' is required: a writer-made id, so a judgment sent again is not made twice")
      (nil? id) (error "E_BAD_REQUEST" "'task' is required: the task the worlds are of, as frame_instantiate answered (task:<id>)")
      (not (may-world? nil)) (error "E_NOT_VISIBLE" "this capability does not allow 'world'")
      :else
      (let [refs (callers-worlds caller id)]
        (cond
          (empty? refs) (error "E_UNKNOWN_REF" "no world of task:" id " was opened over MCP under this capability")
          (some (complement may-world?) refs)
          (error "E_NOT_VISIBLE" "this capability does not allow 'world' on " (str/join ", " (remove may-world? refs)))
          :else
          (locking judging
            (if-let [[f prior] (judgment-of caller id)]
              ;; judged before: what a crash left unstaged is staged now; the first answer again
              (do (when-let [tx (not-empty (get prior "unstaged"))]
                    (when-not (staged? tx) (stage/add! tx))
                    (write-judgment! f (dissoc prior "unstaged")))
                  {:answer (or (get-in prior ["requests" (str request_id)]) (get prior "answer")) :error? false})
              (let [hs     (mapv #(held % (db)) refs)
                    _      (doseq [h hs] (with-lock h #(settle! (:w h))))
                    undone (vec (for [h hs :when (not (get @(:record (:w h)) "finished"))] (:instance (:w h))))]
                (if (seq undone)
                  (error "E_REFUSED" "not every world of task:" id " has finished: " (str/join ", " undone)
                         " — call frame_finish on each first (nothing was written; send this again once they have)")
                  (let [worlds  (vec (for [h hs :let [w (:w h)]]
                                       {:stem (:stem w) :instance (:instance w) :st (frame/world-st w) :world @(:record w)}))
                        ranking (judge/rank-worlds (for [{:keys [stem st world]} worlds]
                                                     {:stem stem :summary (judge/record-summary st world)}))
                        tied    (judge/top ranking)
                        choice  (some-> choice stem-of not-empty)]
                    (cond
                      (and (> (count tied) 1) (nil? choice))
                      {:answer {"task" (str "task:" id) "result" "choose" "recorded" false
                                "tied" tied "ranking" (judge/ranking-json ranking)
                                "ranking_text" (judge/ranking-text ranking)
                                "summaries" (into (sorted-map) (for [{:keys [stem st world]} worlds] [stem (frame/summary-md st world)]))
                                "note" (str "several worlds are tied at the top of the fixed order: read their summaries, "
                                            "then call frame_judge again with choice (one of " (str/join ", " tied) ") and why")}
                       :error? false}

                      (and choice (> (count worlds) 1) (blank? why))
                      (error "E_BAD_REQUEST" "'why' is required with a choice: the judge's reasons are recorded with the verdict (JDG-3)")

                      :else
                      (let [said    (or choice (first tied))
                            verdict (judge/judge {:task-text (str "task:" id) :worlds worlds
                                                  :ask (fn [_ _ _] {"choice" said
                                                                    "why" (if (blank? why) "the only world at the top of the fixed order" (str/trim (str why)))
                                                                    "runner_up" (some-> runner_up stem-of)})})
                            tx      (judge/verdict-tx worlds verdict)
                            by-stem (into {} (map (juxt :stem :instance)) worlds)
                            answer  (cond-> {"task" (str "task:" id) "result" "judged" "recorded" true
                                             "choice" (:choice verdict) "world" (by-stem (:choice verdict))
                                             "why" (:why verdict) "ranking" (judge/ranking-json (:ranking verdict))}
                                      (:runner-up verdict) (assoc "runner_up" (:runner-up verdict))
                                      (:overruled verdict) (assoc "overruled" (:overruled verdict)))
                            f       (io/file (frame/scratch) "tasks" id (str "judgment-" (:choice verdict) ".json"))
                            rec     {"task" id "over" "mcp" "caller" caller "worlds" (mapv :stem worlds)
                                     "choice" (:choice verdict) "why" (:why verdict) "runner_up" (:runner-up verdict)
                                     "overruled" (:overruled verdict) "ranking" (judge/ranking-json (:ranking verdict))
                                     "answer" answer "requests" {(str request_id) answer}}]
                        ;; the judgment and its tx in the log first; then the stage; then the log without it
                        (write-judgment! f (assoc rec "unstaged" tx))
                        (stage/add! tx)
                        (write-judgment! f rec)
                        {:answer answer :error? false}))))))))))))

(defn call!
  "frame_call: one of the world's read tools, under its capability -> {:text :error?
  :image [media base64]} (the tool's own answer, as its model is given it)."
  [caller {:strs [world tool arguments]}]
  (let [[h refused] (bound caller world)
        tool (str tool)]
    (cond
      refused refused
      (not (tools tool)) (error "E_BAD_REQUEST" "'tool' is one of " (str/join ", " (sort tools)))
      :else
      (with-lock h
        (fn []
          (let [_    (settle! (:w h))
                w    (under h caller)
                args (cond (map? arguments) arguments
                           (string? arguments) (try (let [m (json/read-str arguments)] (if (map? m) m {})) (catch Exception _ {}))
                           :else {})
                ;; (read by the frame asked now, under its own authority; laid on it as shown)
                in   (if (get @(:record w) "finished") w (frame/asking w))
                n0   (count (get @(:record w) "staged"))
                {:keys [result image saw]} (frame/world-read! in tool args {})]
            (stage-saw! w in n0 saw)
            (cond-> {:text (str result) :error? (str/starts-with? (str result) "error:")}
              image (assoc :image (let [^String url (second image)
                                        at (.indexOf url ";base64,")]
                                    [(subs url 5 at) (subs url (+ at 8))])))))))))

(defn forget!
  "Let go of the worlds held in memory (a test's; they are taken up again from their
  logs when next named)."
  []
  (reset! open-worlds {}))
