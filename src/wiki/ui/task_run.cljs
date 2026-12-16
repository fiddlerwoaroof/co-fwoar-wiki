(ns wiki.ui.task-run
  "A task run through the frame harness, followed in the browser (the UI document
  `run-task`; wiki.task-run-ui). The effect `run-task` begins a run on the server
  (POST /api/run-task) and follows it; a UI drawn with a run still going follows the
  newest one (the :task-run-stream mark's data-going). Following is reading the run's
  events (POST /api/task-run-events: those so far, then each as it comes) and
  publishing them as the mark's live relation; the list that follows it is drawn from
  the rows (`live/drawer!`, by wiki.task-run-ui/events-html, as the server draws it).
  Nothing here draws but through that."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.client :as client :refer [value-text]]
            [co.fwoar.moldable.dom :as dom :refer [$]]
            [co.fwoar.moldable.live :as live]
            [co.fwoar.moldable.sse :as sse]
            [wiki.task-run-ui :as task-run-ui]
            [wiki.ui.page :as page]))

(defonce ^{:private true :doc "The run followed: {:id :rows :token :stream}, or nil."} following (atom nil))

(defn- mark [] ($ "[data-behaviour=\"task-run\"]"))

(defn- publish!
  "The rows of the run followed, published under the name the mark says."
  []
  (when-let [name (some-> (mark) (dom/data "live") not-empty)]
    (live/publish! name (vec (:rows @following)))))

(defn follow!
  "Follow the run `id` (task-run:<id> or the id): its events so far, then each as it
  comes, published as rows — a stream of Server-Sent Events read by
  co.fwoar.moldable.sse. A run followed already is not asked for again; another
  ends the one followed before."
  [id]
  (let [id (str/replace (str id) #"^task-run:" "")]
    (when-not (= id (:id @following))
      (when-let [abort (some-> @following :stream :abort)] (abort))
      (let [token (js-obj)
            mine  #(= token (:token @following))]
        (reset! following {:id id :rows [] :token token})
        (publish!)
        ;; (not counted as the page's work: a run goes on for minutes)
        (swap! following assoc :stream
               (sse/follow! (str js/WIKI_BASE "/api/task-run-events") {:id id}
                               (fn [ev]
                                 (when (mine)
                                   (swap! following update :rows conj (task-run-ui/event-row ev))
                                   (publish!)))
                               {:on-error (fn [m]
                                            (when (mine)
                                              (swap! following update :rows conj [0 "error" (str "not followed: " m) nil])
                                              (publish!)))}))))))

;; the list is drawn from the rows, as the server draws it
(live/drawer! "task-run-events" (fn [rows el] (task-run-ui/events-html rows (dom/data el "empty"))))

;; a UI drawn again keeps showing the run followed; one drawn with a run going follows the newest
(client/on-draw! ::task-run
                 (fn [_]
                   (when-let [m (mark)]
                     (let [going (remove str/blank? (str/split (or (dom/data m "going") "") #" "))]
                       (if (and (seq going) (nil? @following))
                         (follow! (last going))
                         (publish!))))))

;; a task, a document and a model: the run begun, and followed. With no model named
;; nothing is asked (the server refuses one that names none). What could not be begun
;; rejects, so that what the box holds is kept.
(client/effect! "run-task"
                (fn [[task source model] at]
                  (let [task (str/trim (value-text task)) model (str/trim (value-text model))
                        refuse (fn [s] (page/tell! "Run a task" s at) (js/Promise.reject (js/Error. s)))]
                    (cond
                      (str/blank? task)  (refuse "say what the task is first")
                      (str/blank? model) (refuse "choose the model to ask first")
                      :else
                      (-> (dom/post-json (str js/WIKI_BASE "/api/run-task")
                                         {:task task :source (str/trim (value-text source)) :model model})
                          (.then (fn [out] (follow! (get out "id")) true))
                          (.catch (fn [e] (refuse (str "not begun: " (.-message e))))))))))
