(ns wiki.task-run-ui
  "A task run through the frame harness from the viewer (the UI document `run-task`;
  facts#a993e3fc, facts#7e89f3a1): the command that begins one, and the components
  that show it as it goes. Portable, as wiki.ui is: the server draws them, and the
  browser draws the list of events again from the rows the script publishes.

  The command `run-task` is given a task, a document or an upload (optional: a pending
  one of the ingest queue, or files attached in place, filed for ingest first) and a
  model, and begins a run on the server (POST /api/run-task, wiki.task-runs) — no model is
  chosen for it. The run's events are a live relation: the invisible `:task-run-stream`
  provides them (`:events`), the script (wiki.ui.task-run) follows the run on the
  server and publishes its rows, and `:task-run-events` follows them and draws the
  list (`events-html`, the same on both sides). The last row, the judge's choice,
  names the chosen world's frame: a gadget showing it (the document's `show-world`)."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.progress :as progress]
            [co.fwoar.moldable.ui :as m :refer [behaviour-mark command-attr esc register! rows-of]]))

;; A task's run and an upload's ingest, as workflows (co.fwoar.moldable.progress;
;; ticket:4fd2ffc8, facts#4956b6f9): the steps, what each awaits, what follows by
;; itself. How far one has come is what the graph knows of it — a view's source of
;; [step state], followed so that it changes as the run goes on (frame-run,
;; ingest-brief).
(progress/workflow!
 :frame-run
 {:doc   "a task run through the frame harness, from asking to done: its three phases (facts#afebb807), the first as the run goes through it (wiki.task-runs/stage)"
  :steps [{:step "worlds" :label "Worlds fill their frames"}
          {:step "judging" :label "The judge chooses one"}
          {:step "verifying" :label "The world chosen is read against the sources it cites"}
          {:step "checked" :label "Its plan is checked, step by step"}
          {:step "apply" :label "The plan is approved and applied" :awaits "your approval of its plan"}
          {:step "cleanup" :label "Cleaned up after: the fact, the transaction, the index, the checks, the embeddings, the log, the commit"}]})

(progress/workflow!
 :ingest
 {:doc   "an upload, from filed to done: filed, then its run's stages — an upload's state is its run's (wiki.ingest/state; facts#605e8b97)"
  :steps [{:step "filed" :label "Filed in raw/"}
          {:step "worlds" :label "Worlds fill their frames" :awaits "a run to take it: a model chosen as it is uploaded, or the run-task page"}
          {:step "judging" :label "The judge chooses one"}
          {:step "verifying" :label "The world chosen is read against the sources it cites"}
          {:step "checked" :label "Its plan is checked, step by step"}
          {:step "apply" :label "The plan is approved and applied" :awaits "your approval of its plan"}
          {:step "cleanup" :label "Cleaned up after: the fact, the transaction, the index, the checks, the embeddings, the log, the commit"}]})

(m/extend-table!
 {:effects
  {:run-task {:doc "begin a task run through the frame harness, and follow it" :arity 8}}
  :commands
  ;; the task, the document it is given, an upload (one of the ingest queue's pending, or
  ;; files attached in place: filed for ingest first, under `ingest`), the model, optional
  ;; draft model, and boolean probe / per-slot flags are values: asked for by the view
  ;; that accepts the command (components/task-runner.edn), or in a sheet; both models are
  ;; asked for through the view of kind "model", shown before anything is asked
  {:run-task {:doc "Run a task through the frame harness"
              :args [[:task :any "text"] [:source :any "document"] [:item :any "upload"] [:files :any "files"]
                     [:model :any "model"] [:draft-model :any "optional-model"] [:probe :any "boolean"] [:per-slot :any "boolean"]]
              :do [[:run-task :task :source :item :files :model :draft-model :probe :per-slot]] :ops ["ask"] :sheet true}
   ;; an upload pointed at, wherever one is shown: the same run, given the object itself.
   ;; Its model is asked for — or is the one the upload was let go on (ui/ingest.edn)
   :run-upload {:doc "Ingest this upload with a model"
                :args [[:item :ingest] [:model :any "model"]]
                :do [[:run-task "" "" :item "" :model "" false false]] :ops ["ask" "ingest"]
                :when {:enabled-by "An upload is ingested once: only one that nothing has taken yet, or whose run failed, can be run."
                       :query '[:find ?r . :in $ ?r :where [?r :ingest/status ?s] [(contains? #{"filed" "failed"} ?s)]]
                       :inputs [[:arg :item]]}}}})

(def event-columns "The columns of a run's events, as the live relation has them." ["n" "type" "text" "ref" "holds"])

(defn event-row
  "An event of a run (a map, as /api/task-run-events sends it) as a row of the live
  relation: its number, kind, line, the frame it names (the chosen world's) and, for a
  step a world took, what the slot holds (its \"holds\": wiki.frame/slot-holds)."
  [ev]
  [(get ev "n") (str (get ev "type")) (str (get ev "text")) (when (= "chosen" (get ev "type")) (get ev "ref"))
   (let [h (get ev "holds")] (when (and (map? h) (seq h)) h))])

(defn- item-html
  "One item a slot holds, drawn by what the slot makes: a page's ref, title and length
  with its Markdown openable (a <details>: opened with no script), an edit's page and
  sizes old -> new, a judgment's ref and attributes, a question with its kind and what
  it is about; else its ref or its text."
  [makes {:strs [ref title chars markdown attrs text kind about pages] was "old" now "new"}]
  (let [code (fn [s] (str "<code>" (esc (str s)) "</code>"))]
    (str "<li class=\"task-run-item\">"
         (case makes
           "page"   (str (code ref) (when (seq (str title)) (str " " (esc (str title))))
                         " <span class=\"dim\">(" (esc (str chars)) " characters)</span>"
                         (when (seq (str markdown))
                           (str "<details class=\"task-run-markdown\"><summary>Markdown</summary><pre>"
                                (esc (str markdown)) "</pre></details>")))
           "edit"   (str (code ref) " <span class=\"dim\">" (esc (str was)) " → " (esc (str now)) " characters</span>")
           "source" (str (code ref) " <span class=\"dim\">(" (esc (str pages)) " pages)</span>")
           (cond
             (seq attrs) (str (when ref (str (code ref) " "))
                              (apply str (for [[k v] attrs]
                                           (str "<span class=\"task-run-attr\">" (code k) " " (esc (str v)) "</span> "))))
             ref         (code ref)
             :else       (str (esc (str text))
                              (when (seq (str kind)) (str " <span class=\"dim\">(" (esc (str kind)) ")</span>"))
                              (when (seq about) (str " <span class=\"dim\">about</span> "
                                                     (apply str (interpose ", " (map code about))))))))
         "</li>")))

(defn holds-html
  "What a slot holds after a step, as its event tells it (wiki.frame/slot-holds): a
  short value in full, a map's attributes, a list's items by their kind (`item-html`),
  then the checks it met — held, violated, excused — and a switch's why. Empty where
  the event holds nothing."
  [{:strs [makes value chars attrs items checks why status]}]
  (let [parts
        (str (when (some? value)
               (str "<div class=\"task-run-value\">" (esc (str value))
                    (when (and chars (> chars (count (str value)))) (str " <span class=\"dim\">(" (esc (str chars)) " characters)</span>"))
                    "</div>"))
             (when (seq attrs)
               (str "<dl class=\"task-run-attrs\">"
                    (apply str (for [[k v] attrs] (str "<dt>" (esc (str k)) "</dt><dd>" (esc (str v)) "</dd>")))
                    "</dl>"))
             (when (some? items)
               (if (seq items)
                 (str "<ol class=\"task-run-items\">" (apply str (map #(item-html makes %) items)) "</ol>")
                 "<div class=\"task-run-value dim\">no items</div>"))
             (when (seq checks)
               (str "<ul class=\"task-run-checks\">"
                    (apply str (for [{:strs [outcome grade] check "name" w "why"} checks]
                                 (str "<li class=\"task-run-check task-run-check-" (esc (str outcome)) "\">"
                                      (esc (str outcome)) ": " (esc (str check))
                                      (when (seq (str grade)) (str " <span class=\"dim\">(" (esc (str grade)) ")</span>"))
                                      (when (seq (str w)) (str " — " (esc (str w))))
                                      "</li>")))
                    "</ul>"))
             (when (seq (str why)) (str "<div class=\"task-run-why\">why: " (esc (str why)) "</div>")))]
    (if (= "" parts)
      ""
      (str "<div class=\"task-run-holds\"" (when (seq (str status)) (str " data-status=\"" (esc (str status)) "\"")) ">"
           parts "</div>"))))

(def default-empty "What the list says while there is no event." "Nothing is being run: say what the task is, and run it.")

(defn events-html
  "What the list of a run's events holds, for its rows: a line an event, each keyed by
  its number; the judge's choice with a gadget that shows the world chosen (the
  command `show-world`, which the document that shows the list has). With none, a
  line saying `none`."
  [rows none]
  (if (empty? rows)
    (str "<li class=\"task-run-none dim\">" (esc (or (not-empty (str none)) default-empty)) "</li>")
  (apply str (for [[n kind text ref holds] rows]
               (str "<li data-key=\"" (esc (str n)) "\" class=\"task-run-" (esc (str kind)) "\">"
                    "<span class=\"task-run-text\">" (esc (str text)) "</span>"
                    (when (seq (str ref))
                      (str " <button class=\"ui-button\" type=\"button\"" (command-attr ["show-world" (str ref)]) ">"
                           "See the chosen world</button>"))
                    (when (map? holds) (holds-html holds))
                    "</li>")))))

(register! :task-run-stream
  {:kind :behaviour
   :doc "invisible: a task run followed as it goes — the run begun here (the command run-task), else the newest of its source that is still going — providing, live, its events as :events, for a list to follow"
   :props {:source {:type :source :doc "the runs going: rows whose first column is a task run, the second when it began"}}
   :provides {:events {:doc "the events of the run followed: number, kind, line, the frame it names, what a slot holds (made in the browser as they come)"
                       :columns event-columns :live true
                       :rows (fn [_ _ _] [])}}
   :render (fn [_ {:keys [source as]} _]
             (behaviour-mark "task-run"
                             {:live  (when as (m/live-name as :events))
                              ;; (oldest first, by the second column where there is one: when it began)
                              :going (str/join " " (for [[r] (sort-by #(str (second %)) (rows-of source))
                                                         :let [ref (str (if (map? r) (:ref r) r))]
                                                         :when (str/starts-with? ref "task-run:")]
                                                     ref))}))})

(register! :task-run-events
  {:kind :view
   :doc "the events of a task run as they come, a line each — the extraction, the frames picked and why, each world begun, each slot filled, patched or switched (with what the slot holds now, drawn by its kind, and the checks it met), each world done, the judge's choice and why — the last with a button that shows the world chosen. Given a live source: a :task-run-stream's :events"
   :props {:source {:type :source :required true :doc "the events: number, kind, line, frame, what a slot holds — a :task-run-stream's :events"}
           :empty  {:type :string :doc "what is said while there is none"}}
   ;; the rows as drawn (none where the UI is drawn: they are made in the browser), what is
   ;; said while there is none, and the live source followed — a port follows it by name
   :prepare (fn [_ {:keys [source] none :empty} _]
              (cond-> {"rows" (vec (for [[n kind text ref holds] (rows-of source)] [n (str kind) (str text) ref holds]))
                       "empty" (or (not-empty (str none)) default-empty)}
                (:live source) (assoc "follows" (:live source))))
   :html (fn [{:strs [rows empty follows]} _ _ _]
           (str "<ol class=\"task-run-events mono\" data-empty=\"" (esc empty) "\""
                (when follows (str " data-follows=\"" (esc follows) "\" data-rows=\"task-run-events\""))
                ">" (events-html rows empty) "</ol>"))})

;; Cleanup after a world was applied, followed in the page that approved it (ticket:8f3f4434):
;; it runs on the server's own thread (wiki.frame-cleanup), and its steps are a live
;; relation as a run's events are — the invisible `:frame-cleanup-stream` provides them
;; (`:steps`), the script (wiki.ui.task-run) follows the cleanup (POST
;; /api/frame-cleanup-events) and publishes its rows, and `:frame-cleanup-steps` draws
;; them (`cleanup-html`, the same on both sides). A cleanup is followed only once the
;; world is applied; one that ran before the server began has nothing to follow (what it
;; came to is the world's :frame/applied, which the views of the world show).

(def cleanup-columns "The columns of a cleanup's steps, as the live relation has them." ["n" "name" "status" "said"])

(defn cleanup-row
  "An event of a cleanup (a map, as /api/frame-cleanup-events sends it) as a row of the
  live relation: a step's number, name, status and what it said; its end as the row
  [0 \"end\" status]."
  [{:strs [type n name status said]}]
  (if (= "end" type)
    [0 "end" (str status) ""]
    [n (str name) (str status) (str said)]))

(def cleanup-empty "What the list says while there is no step." "Nothing has been cleaned up here yet: approving the plan begins it.")

(defn cleanup-html
  "What the list of a cleanup's steps holds, for its rows: a line a step, keyed by its
  number — its name, its status and what it did — and the end, saying whether it was
  done or stopped. With none, a line saying `none`."
  [rows none]
  (if (empty? rows)
    (str "<li class=\"task-run-none dim\">" (esc (or (not-empty (str none)) cleanup-empty)) "</li>")
    (apply str (for [[n name status said] rows]
                 (cond
                   ;; (no cleanup to follow on this server: what was said of it)
                   (= "none" name)
                   (str "<li data-key=\"none\" class=\"task-run-none dim\">" (esc said) "</li>")
                   (= "end" name)
                   (str "<li data-key=\"end\" class=\"cleanup-end\" data-status=\"" (esc status) "\">"
                        (if (= "done" status) "Cleaned up: done." (str "Cleanup " (esc status) ": what came before stays done; Clean up again goes on from here."))
                        "</li>")
                   :else
                   (str "<li data-key=\"" (esc (str n)) "\" class=\"cleanup-step\" data-status=\"" (esc status) "\">"
                        "<span class=\"cleanup-name\">" (esc (str n)) " " (esc name) "</span>"
                        " <span class=\"dim\">(" (esc status) ")</span>"
                        (when (seq said) (str " <span class=\"cleanup-said\">" (esc said) "</span>"))
                        "</li>"))))))

(register! :frame-cleanup-stream
  {:kind :behaviour
   :doc "invisible: the cleanup after a world was applied, followed as it goes once the world is applied — providing, live, its steps as :steps, for a list to follow"
   :props {:object  {:type :object :required true :doc "the world (a frame instance) whose cleanup is followed"}
           :applied {:type :source :doc "how many of the world's steps are done: a cleanup is followed only where some is"}}
   :provides {:steps {:doc "the steps of the cleanup followed: number, name, status, what it said (made in the browser as they come)"
                      :columns cleanup-columns :live true
                      :rows (fn [_ _ _] [])}}
   :render (fn [_ {:keys [object applied as]} _]
             (let [done (first (first (rows-of applied)))]
               (behaviour-mark "frame-cleanup"
                               {:live    (when as (m/live-name as :steps))
                                :world   (str (if (map? object) (:ref object) object))
                                :applied (if (and (number? done) (pos? done)) "true" "false")})))})

(register! :frame-cleanup-steps
  {:kind :view
   :doc "the steps of a cleanup after a world was applied, as they come — the fact, what was applied, the transaction, the index, the checks, the lint, the embeddings, the log, the commits, the queue — each with what it did, and the end: done, or where it stopped. Given a live source: a :frame-cleanup-stream's :steps"
   :props {:source {:type :source :required true :doc "the steps: number, name, status, what it said — a :frame-cleanup-stream's :steps"}
           :empty  {:type :string :doc "what is said while there is none"}}
   :prepare (fn [_ {:keys [source] none :empty} _]
              (cond-> {"rows" (vec (for [[n name status said] (rows-of source)] [n (str name) (str status) (str said)]))
                       "empty" (or (not-empty (str none)) cleanup-empty)}
                (:live source) (assoc "follows" (:live source))))
   :html (fn [{:strs [rows empty follows]} _ _ _]
           (str "<ol class=\"frame-cleanup-steps\" data-empty=\"" (esc empty) "\""
                (when follows (str " data-follows=\"" (esc follows) "\" data-rows=\"frame-cleanup-steps\""))
                ">" (cleanup-html rows empty) "</ol>"))})
