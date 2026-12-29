(ns wiki.ui.task-run
  "A task run through the frame harness, followed in the browser (the UI document
  `run-task`; wiki.task-run-ui). The effect `run-task` begins a run on the server
  (POST /api/run-task) and follows it; a UI drawn with a run still going follows the
  newest one (the :task-run-stream mark's data-going). Following is reading the run's
  events (POST /api/task-run-events: those so far, then each as it comes) and
  publishing them as the mark's live relation; the list that follows it is drawn from
  the rows (`live/drawer!`, by wiki.task-run-ui/events-html, as the server draws it).
  When the run followed is done, the world it chose is shown (the document's command
  `show-world`, run by the command loop): the approval is then the run's only click.
  The cleanup that follows an approval is followed the same way (the :frame-cleanup-stream
  mark; POST /api/frame-cleanup-events), its steps drawn by
  wiki.task-run-ui/cleanup-html (ticket:8f3f4434). Nothing here draws but through that."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.client :as client :refer [value-text]]
            [co.fwoar.moldable.dom :as dom :refer [$]]
            [co.fwoar.moldable.live :as live]
            [co.fwoar.moldable.sse :as sse]
            [wiki.task-run-ui :as task-run-ui]
            [wiki.ui.page :as page]
            [wiki.ui.upload :as upload]))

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
                                   (publish!)
                                   ;; done: the world chosen shown, once — its plan is what is
                                   ;; approved next, with no click to find it
                                   (when (and (= "done" (get ev "type")) (not (:shown @following)))
                                     (when-let [world (some (fn [[_ kind _ ref]] (when (and (= "chosen" kind) (seq (str ref))) ref))
                                                            (:rows @following))]
                                       (swap! following assoc :shown true)
                                       (client/run-command! ["show-world" world] {} (mark))))))
                               {:on-error (fn [m]
                                            (when (mine)
                                              (swap! following update :rows conj [0 "error" (str "not followed: " m) nil])
                                              (publish!)))}))))))

;; the list is drawn from the rows, as the server draws it
(live/drawer! "task-run-events" (fn [rows el] (task-run-ui/events-html rows (dom/data el "empty"))))

(defonce ^{:private true :doc "The cleanup followed: {:world :rows :token :stream}, or nil."} cleaning (atom nil))

(defn- cleanup-mark [] ($ "[data-behaviour=\"frame-cleanup\"]"))

(defn- publish-cleanup! []
  (when-let [name (some-> (cleanup-mark) (dom/data "live") not-empty)]
    (live/publish! name (vec (:rows @cleaning)))))

(defn follow-cleanup!
  "Follow the cleanup of `world`: its steps so far, then each as it comes, published as
  rows. One followed already is not asked for again; another ends the one before. Where
  no cleanup of it has run on this server, that is said (the world's :frame/applied
  says what one that ran before came to). `again?`: followed afresh even where it is
  the one followed (a cleanup begun again by hand: Clean up again)."
  ([world] (follow-cleanup! world false))
  ([world again?]
  (when (or again? (not= world (:world @cleaning)))
    (when-let [abort (some-> @cleaning :stream :abort)] (abort))
    (let [token (js-obj)
          mine  #(= token (:token @cleaning))]
      (reset! cleaning {:world world :rows [] :token token})
      (publish-cleanup!)
      (swap! cleaning assoc :stream
             (sse/follow! (str js/WIKI_BASE "/api/frame-cleanup-events") {:world world}
                          (fn [ev]
                            (when (and (mine) (#{"step" "end"} (get ev "type")))
                              (swap! cleaning update :rows conj (task-run-ui/cleanup-row ev))
                              (publish-cleanup!)))
                          {:on-error (fn [m]
                                       (when (mine)
                                         (swap! cleaning update :rows conj [0 "none" "" (str m)])
                                         (publish-cleanup!)))}))))))

(live/drawer! "frame-cleanup-steps" (fn [rows el] (task-run-ui/cleanup-html rows (dom/data el "empty"))))

;; a world drawn applied has its cleanup followed; one not applied yet has none
(client/on-draw! ::frame-cleanup
                 (fn [_]
                   (when-let [m (cleanup-mark)]
                     (let [world (dom/data m "world")]
                       (if (= "true" (dom/data m "applied"))
                         (follow-cleanup! world)
                         (do (when (= world (:world @cleaning)) (reset! cleaning nil))
                             (publish-cleanup!)))))))

;; a UI drawn again keeps showing the run followed; one drawn with a run going follows the newest
(client/on-draw! ::task-run
                 (fn [_]
                   (when-let [m (mark)]
                     (let [going (remove str/blank? (str/split (or (dom/data m "going") "") #" "))]
                       (if (and (seq going) (nil? @following))
                         (follow! (last going))
                         (publish!))))))

;; a task, a document or an upload, and a model: the run begun, and followed. With
;; no model named nothing is asked (the server refuses one that names none). The upload
;; is a pending one of the ingest queue picked (`item`, ingest:<id>), or files attached
;; in place — held by the :files gadget the command was given by — filed for ingest
;; first as the ingest page files them (wiki.ui.upload: under `ingest`), the run then
;; given the request filed: every file of it is read, and the
;; finished run marks it ready (wiki.task-runs, POST /api/run-task). What could not be
;; begun rejects, so that what the box holds is kept.
(client/effect! "run-task"
                (fn [[task source item files model draft-model probe per-slot] at]
                  (let [task   (str/trim (value-text task)) model (str/trim (value-text model))
                        dm     (let [d (str/trim (value-text draft-model))] (when (and (seq d) (not= d model)) d))
                        probe? (or (true? probe) (= "true" (str/trim (value-text probe))))
                        ps?    (or (true? per-slot) (= "true" (str/trim (value-text per-slot))))
                        item   (str/trim (value-text item))
                        live   (client/files-given at :files (value-text files))
                        held   (when live (client/files-held live))
                        say    (fn [s] (when live (client/files-said! live s)))
                        refuse (fn [s] (say s) (page/tell! "Run a task" s at) (js/Promise.reject (js/Error. s)))
                        run!   (fn [item]
                                 (-> (dom/post-json (str js/WIKI_BASE "/api/run-task")
                                                    (cond-> {:task task :source (str/trim (value-text source)) :model model}
                                                      (seq item) (assoc :item item)
                                                      (seq dm)   (assoc :draft_model dm)
                                                      probe?     (assoc :probe true)
                                                      ps?        (assoc :per_slot true)))
                                     (.then (fn [out] (follow! (get out "id")) out))))]
                    (cond
                      ;; (an upload with no task said is to be ingested: the server says so)
                      (and (str/blank? task) (str/blank? item)) (refuse "say what the task is first")
                      (str/blank? model) (refuse "choose the model to ask first")
                      (and (seq held) (seq item)) (refuse "give the task files or an upload of the queue, not both")
                      (empty? held)
                      (-> (run! item)
                          (.then (fn [_] true))
                          (.catch (fn [e] (refuse (str "not begun: " (.-message e))))))
                      ;; (a second press while they are sent: refused, what is said of them kept)
                      (not (client/files-sending! live true)) (js/Promise.reject (js/Error. "already uploading"))
                      :else
                      (-> (upload/file! held {:note task :say say})
                          (.then (fn [up]
                                   (let [filed (str "filed " (str/join ", " (get up "paths")))]
                                     (say (str filed " — beginning the run…"))
                                     (-> (run! (str "ingest:" (get up "id")))
                                         (.then (fn [out] (say (str filed " — run as " (get out "ref"))) true))
                                         (.catch (fn [e] (refuse (str filed " (pending in the ingest queue), but the run was not begun: "
                                                                      (.-message e))))))))
                                 (fn [e] (refuse (str "not filed: " (.-message e)))))
                          (.finally (fn [] (client/files-sending! live false))))))))
