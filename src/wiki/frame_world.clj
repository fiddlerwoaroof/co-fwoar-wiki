(ns wiki.frame-world
  "A world over MCP (ticket:b4dbca50; the spec's section 10): an agent elsewhere — a
  Claude Code session, one reaching the server through wiki-remote — is a world, driven
  a step at a time by the same functions the harness's own model loop calls (wiki.frame:
  `open-world`, `next-slot`, `fill-slot!`, `world-read!`), so a fill is checked, recorded
  and laid over the world's reading one way whoever makes it.

  The server's /mcp offers it as nine tools (wiki.server/mcp-tool):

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
  log and the stage after a restart.

  **Idempotence** (the spec's API-1, as [[sync-spec]]): instantiate and every write (fill, patch, excuse, switch, finish) carry a
  writer-made `request_id`; the first answer to it is recorded in the world's log beside
  the write, and the same id again gets that answer and writes nothing — a refusal
  included, so a fill refused is sent again under a new id."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.frame :as frame]
            [wiki.graph.stage :as stage]
            [wiki.plugin :as plugin]))

(def tools "The world's read tools an agent elsewhere may call through frame_call."
  #{"read_page" "search_wiki" "graph_query" "view_page" "run_script"})

(defonce ^:private open-worlds (atom {})) ; frame ref -> {:w world :lock monitor}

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
        (get slot "makes") (assoc "makes" (get slot "makes"))
        (seq (get slot "reads")) (assoc "reads" (get slot "reads"))
        (some? (get slot "default")) (assoc "default" (get slot "default"))
        (seq (get pending "items")) (assoc "items_so_far" (count (get pending "items")))))))

(def ^:private nothing-left
  "What a world is told when its agenda has nothing more to ask."
  (str "nothing is left to fill: call frame_finish to end the world (the frame's own checks "
       "run, what it was shown is laid on its frame, the refinements its fills propose are said)"))

(defn agenda-answer
  "Where a world stands: the slot asked now (and its question, as the world's prompt
  puts it), every slot in the agenda's order with what it has come to, whether a
  mandatory slot is open, the stereotype its frame delegates to now, and — once nothing
  is asked — that it is to be finished (frame_finish), or that it has been."
  [w]
  (let [{:keys [record instance]} w
        st      (frame/world-st w)
        rec     @record
        now     (frame/next-slot st rec)
        fills   (into {} (map (juxt #(get % "slot") identity) (get rec "fills")))
        given   (set (map #(get % "slot") (get rec "open")))]
    (merge {"world" instance
            ;; the stereotype its frame delegates to now (another after a switch)
            "stereotype" (get st "ref")
            "next" (slot-info w now)}
           (cond
             (get rec "finished") {"finished" true}
             (nil? now) {"note" nothing-left})
           ;; the refinements its fills propose now (the spec's 5.4: a follow-up, never a switch)
           {"refinements" (not-empty (vec (for [l (frame/holding-links @(:conn (:reading w)) instance st "refines")]
                                            (select-keys l ["to" "why" "rank"]))))
            "agenda" (vec (for [s (frame/agenda st) :let [n (get s "name")]]
                            (cond-> {"slot" n
                                     "state" (cond (fills n) "filled" (given n) "given up"
                                                   (= n (get-in now [1 "name"])) "asked now" :else "to come")}
                              (fills n) (assoc "status" (get-in fills [n "status"]))
                              (true? (get s "mandatory")) (assoc "mandatory" true))))}
           (frame/world-status w))))

;; ------------------------------------------------------------------ the log

(defn- world-file [id stem] (io/file (frame/scratch) "tasks" id (str stem ".json")))

(defn- persist! [w] (frame/file-world! w @(:record w)))

(defn- take-up
  "A world opened over MCP, taken up again from its log and the stage (after a
  restart): its stereotype as the graph `db` has it, its reading of `db` with what the
  stage holds of its task and frame laid over. nil for a frame no agent opened."
  [ref db]
  (when-let [[id stem] (world-ref? ref)]
    (let [f (world-file id stem)]
      (when (.isFile f)
        (let [rec (json/read-str (slurp f))]
          (when (= "mcp" (get rec "over"))
            (let [task (let [t (io/file (frame/scratch) "tasks" id "task.json")]
                         (when (.isFile t) (json/read-str (slurp t))))
                  ;; the stereotype its frame delegates to now: the record's, which a switch re-points
                  st   (frame/stereotype db (get rec "world"))
                  rd   (frame/reading db)
                  own? (fn [r] (let [r (str r)]
                                 (or (= r ref) (str/starts-with? r (str ref "/")) (= r (str "task:" id)))))]
              (frame/transact! rd (filter #(and (map? %) (own? (get % ":node/ref"))) (stage/items)))
              {:st st :proto (atom st) :task (get task "text")
               :docs (mapv (fn [r] {:ref r}) (get task "data")) :images []
               :id id :dir (.getParentFile f) :stem stem :instance ref :reading rd :model (get rec "model")
               :record (atom (dissoc rec "task" "model" "stereotype"))})))))))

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
              (let [h {:w w :lock (Object.)}]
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

(defn- under
  "The world as this call reads it: its reading under the authority of the caller's
  token narrowed to it (wiki.frame/world-token, made anew for each call)."
  [w {:keys [authorize]}]
  (update w :reading assoc :authority (dissoc (authorize (:instance w) (:id w) (mapv :ref (:docs w))) :id) :cut (atom nil)))

(defn- stage-saw!
  "Lay what a read showed the world on its frame, and stage it."
  [w refs]
  (when-let [tx (frame/saw-tx (:reading w) (:instance w) refs)]
    (frame/transact! (:reading w) tx)
    (swap! (:record w) update "staged" into tx)
    (stage/add! tx)))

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
                {:answer seen :error? false}
                (let [w (frame/open-world {:st st :task task :docs docs :model (if (blank? agent) "an agent over MCP" (str agent))
                                           :db db :authorize authorize})]
                  (swap! (:record w) assoc "over" "mcp" "caller" caller "opened_by" (str request_id))
                  (stage/add! (:opening w))
                  (let [answer (merge (agenda-answer w)
                                      {"task" (str "task:" (:id w)) "stereotype" (get st "ref")
                                       "version" (frame/version st) "pin" (get @(:record w) "pin")})]
                    (swap! (:record w) assoc-in ["requests" (str request_id)] answer)
                    (persist! w)
                    (swap! open-worlds assoc (:instance w) {:w w :lock (Object.)})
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
  (fn [w]) -> {:answer :tx} — run once, holding the world's lock, its tx-data staged and
  its answer recorded in the world's log beside it; the same id again gets that answer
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
            (if-let [seen (get-in @(:record w) ["requests" rid])]
              {:answer seen :error? (contains? seen "code")}
              (let [w (under w caller)
                    {:keys [answer tx]} (step w)
                    _      (when (seq tx) (stage/add! tx))
                    answer (merge {"world" (:instance w)} answer
                                  (when (and (str/starts-with? (str (get answer "result")) "error:")
                                             (not (contains? answer "code")))
                                    {"code" "E_REFUSED"})
                                  (select-keys (agenda-answer w) ["next" "note" "finished" "complete" "mandatory_open" "unresolved" "switches" "orphaned" "stereotype"]))]
                (swap! (:record w) assoc-in ["requests" rid] answer)
                (persist! w)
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
                (let [slot (get-in (frame/next-slot (frame/world-st w) @(:record w)) [1 "name"])
                      {:keys [result filled? more? tx]} (frame/fill-slot! w (dissoc args "world" "request_id") nil)]
                  {:answer (merge {"slot" slot "result" result "recorded" (boolean filled?)} (when more? {"more" true}))
                   :tx tx})))))

(defn patch!
  "frame_patch: fill again a slot the world filled, as patch_slot does (wiki.frame/patch-slot!)."
  [caller {:strs [world request_id slot] :as args}]
  (write! caller world request_id "patch"
          (fn [w]
            (or (finished w "patch")
                (let [{:keys [result patched? tx]} (frame/patch-slot! w (dissoc args "world" "request_id") nil)]
                  {:answer {"slot" (str slot) "result" result "recorded" (boolean patched?)} :tx tx})))))

(defn excuse!
  "frame_excuse: excuse a serious or trivial violation recorded on the world, as excuse
  does (wiki.frame/excuse!)."
  [caller {:strs [world request_id validator] :as args}]
  (write! caller world request_id "excuse"
          (fn [w]
            (let [{:keys [result excused? tx]} (frame/excuse! w (dissoc args "world" "request_id"))]
              {:answer {"validator" (str validator) "result" result "recorded" (boolean excused?)} :tx tx}))))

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
                (let [{:keys [result switched? complained? tx]} (frame/switch-world! w (dissoc args "world" "request_id"))]
                  {:answer {"result" result "recorded" (boolean (or switched? complained?)) "switched" (boolean switched?)}
                   :tx tx})))))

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
                    (let [n0    (count (get rec "staged"))
                          why   (if (blank? why) "not filled before the world finished" (str "given up at the end: " (str/trim (str why))))
                          _     (doseq [_ left] (frame/give-up-current! w why nil))
                          fin   (frame/finish-world! w)
                          tx    (vec (drop n0 (get @record "staged")))
                          done  (merge {"result" "finished" "recorded" true
                                        "validations" (vec (for [v (get fin "validations") :when (nil? (get v "slot"))]
                                                             (select-keys v ["name" "kind" "grade" "message" "outcome" "rows" "why"])))
                                        "refinements" (vec (get fin "refinements"))
                                        "summary" (frame/summary-md st fin)}
                                       (when (seq left) {"given_up" (mapv #(get % "name") left)})
                                       (select-keys fin ["complete" "mandatory_open" "unresolved" "switches" "orphaned"]))]
                      (swap! record assoc "finished" done)
                      {:answer done :tx tx}))))))))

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
          (let [w    (under (:w h) caller)
                args (cond (map? arguments) arguments
                           (string? arguments) (try (let [m (json/read-str arguments)] (if (map? m) m {})) (catch Exception _ {}))
                           :else {})
                {:keys [result image saw]} (frame/world-read! w tool args {})]
            (stage-saw! w saw)
            (persist! w)
            (cond-> {:text (str result) :error? (str/starts-with? (str result) "error:")}
              image (assoc :image (let [^String url (second image)
                                        at (.indexOf url ";base64,")]
                                    [(subs url 5 at) (subs url (+ at 8))])))))))))

(defn forget!
  "Let go of the worlds held in memory (a test's; they are taken up again from their
  logs when next named)."
  []
  (reset! open-worlds {}))
