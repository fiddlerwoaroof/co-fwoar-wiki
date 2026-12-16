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
            [wiki.task-run-ui :as task-run-ui]
            [wiki.ui.page :as page]))

(defonce ^{:private true :doc "The run followed: {:id :rows :ctrl}, or nil."} following (atom nil))

(defn- mark [] ($ "[data-behaviour=\"task-run\"]"))

(defn- publish!
  "The rows of the run followed, published under the name the mark says."
  []
  (when-let [name (some-> (mark) (dom/data "live") not-empty)]
    (live/publish! name (vec (:rows @following)))))

(defn- frames
  "Whole `data:` frames taken off the front of `buf`, each given to `f` as data -> what
  is left, waiting for more."
  [buf f]
  (let [i (.indexOf buf "\n\n")]
    (if (neg? i)
      buf
      (do (when-let [line (some #(when (str/starts-with? % "data:") %) (str/split (subs buf 0 i) #"\n"))]
            (try (f (js->clj (js/JSON.parse (str/trim (subs line 5)))))
                 (catch :default _ nil))) ; a malformed frame is passed over
          (recur (subs buf (+ i 2)) f)))))

(defn follow!
  "Follow the run `id` (task-run:<id> or the id): its events so far, then each as it
  comes, published as rows. A run followed already is not asked for again; another
  ends the one followed before."
  [id]
  (let [id (str/replace (str id) #"^task-run:" "")]
    (when-not (= id (:id @following))
      (some-> @following :ctrl .abort)
      (let [ctrl (js/AbortController.)
            mine #(= ctrl (:ctrl @following))]
        (reset! following {:id id :rows [] :ctrl ctrl})
        (publish!)
        ;; (not counted as the page's work: a run goes on for minutes)
        (-> (js/fetch (str js/WIKI_BASE "/api/task-run-events")
                      #js {:method "POST" :headers #js {"Content-Type" "application/json"}
                           :body (js/JSON.stringify #js {:id id}) :signal (.-signal ctrl)})
            (.then (fn [res]
                     (when (or (not (.-ok res)) (nil? (.-body res)))
                       (throw (js/Error. (str "server returned " (.-status res)))))
                     (let [reader (.getReader (.-body res)) decoder (js/TextDecoder.)
                           on-ev  (fn [ev]
                                    (when (mine)
                                      (swap! following update :rows conj (task-run-ui/event-row ev))
                                      (publish!)))]
                       ((fn pump [buf]
                          (-> (.read reader)
                              (.then (fn [chunk]
                                       (when-not (.-done chunk)
                                         (pump (frames (str buf (.decode decoder (.-value chunk) #js {:stream true})) on-ev)))))))
                        ""))))
            (.catch (fn [e]
                      (when (and (mine) (not= "AbortError" (.-name e)))
                        (swap! following update :rows conj [0 "error" (str "not followed: " (.-message e)) nil])
                        (publish!)))))))))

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
