(ns wiki.task-run-ui
  "A task run through the frame harness from the viewer (the UI document `run-task`;
  facts#a993e3fc, facts#7e89f3a1): the command that begins one, and the components
  that show it as it goes. Portable, as wiki.ui is: the server draws them, and the
  browser draws the list of events again from the rows the script publishes.

  The command `run-task` is given a task, a document (optional) and a model, and
  begins a run on the server (POST /api/run-task, wiki.task-runs) — no model is
  chosen for it. The run's events are a live relation: the invisible `:task-run-stream`
  provides them (`:events`), the script (wiki.ui.task-run) follows the run on the
  server and publishes its rows, and `:task-run-events` follows them and draws the
  list (`events-html`, the same on both sides). The last row, the judge's choice,
  names the chosen world's frame: a gadget showing it (the document's `show-world`)."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.ui :as m :refer [behaviour-mark command-attr esc register! rows-of]]))

(m/extend-table!
 {:effects
  {:run-task {:doc "begin a task run through the frame harness, and follow it" :arity 3}}
  :commands
  ;; the task, the document it is given and the model are values: asked for by the view
  ;; that accepts the command (components/task-runner.edn), or in a sheet; the model is
  ;; asked for through the view of its kind, shown before anything is asked
  {:run-task {:doc "Run a task through the frame harness"
              :args [[:task :any "text"] [:source :any "document"] [:model :any "model"]]
              :do [[:run-task :task :source :model]] :ops ["ask"] :sheet true}}})

(def event-columns "The columns of a run's events, as the live relation has them." ["n" "type" "text" "ref"])

(defn event-row
  "An event of a run (a map, as /api/task-run-events sends it) as a row of the live
  relation: its number, kind, line and the frame it names (the chosen world's)."
  [ev]
  [(get ev "n") (str (get ev "type")) (str (get ev "text")) (when (= "chosen" (get ev "type")) (get ev "ref"))])

(def default-empty "What the list says while there is no event." "Nothing is being run: say what the task is, and run it.")

(defn events-html
  "What the list of a run's events holds, for its rows: a line an event, each keyed by
  its number; the judge's choice with a gadget that shows the world chosen (the
  command `show-world`, which the document that shows the list has). With none, a
  line saying `none`."
  [rows none]
  (if (empty? rows)
    (str "<li class=\"task-run-none dim\">" (esc (or (not-empty (str none)) default-empty)) "</li>")
  (apply str (for [[n kind text ref] rows]
               (str "<li data-key=\"" (esc (str n)) "\" class=\"task-run-" (esc (str kind)) "\">"
                    "<span class=\"task-run-text\">" (esc (str text)) "</span>"
                    (when (seq (str ref))
                      (str " <button class=\"ui-button\" type=\"button\"" (command-attr ["show-world" (str ref)]) ">"
                           "See the chosen world</button>"))
                    "</li>")))))

(register! :task-run-stream
  {:kind :behaviour
   :doc "invisible: a task run followed as it goes — the run begun here (the command run-task), else the newest of its source that is still going — providing, live, its events as :events, for a list to follow"
   :props {:source {:type :source :doc "the runs going: rows whose first column is a task run, the second when it began"}}
   :provides {:events {:doc "the events of the run followed: number, kind, line, the frame it names (made in the browser as they come)"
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
   :doc "the events of a task run as they come, a line each — the extraction, the frames picked and why, each world begun, each slot filled, patched or switched, each world done, the judge's choice and why — the last with a button that shows the world chosen. Given a live source: a :task-run-stream's :events"
   :props {:source {:type :source :required true :doc "the events: number, kind, line, frame — a :task-run-stream's :events"}
           :empty  {:type :string :doc "what is said while there is none"}}
   ;; the rows as drawn (none where the UI is drawn: they are made in the browser), what is
   ;; said while there is none, and the live source followed — a port follows it by name
   :prepare (fn [_ {:keys [source] none :empty} _]
              (cond-> {"rows" (vec (for [[n kind text ref] (rows-of source)] [n (str kind) (str text) ref]))
                       "empty" (or (not-empty (str none)) default-empty)}
                (:live source) (assoc "follows" (:live source))))
   :html (fn [{:strs [rows empty follows]} _ _ _]
           (str "<ol class=\"task-run-events mono\" data-empty=\"" (esc empty) "\""
                (when follows (str " data-follows=\"" (esc follows) "\" data-rows=\"task-run-events\""))
                ">" (events-html rows empty) "</ol>"))})
