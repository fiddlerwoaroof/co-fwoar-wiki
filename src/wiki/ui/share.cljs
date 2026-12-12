;; see the docstring
(ns wiki.ui.share
  "The :share-coverage component in the browser: what a share link would cover,
  pruned in place. The server drew it — the pages one link away, all of them in.
  Here a page is left out or put back (the command share-leave-out, which its
  nodes and rows name), another depth is chosen (the server is asked again what
  the link would cover: POST /api/share-preview) and the mode it follows changes
  (it is shown only for a share in the viewer). Each time the pages are drawn
  again by their difference from the last drawing, with the function the server
  drew them with (wiki.coverage), and the pages left out, as written, are put in
  the hidden box that carries them — which whatever shows the component (the
  sheet of the command share-page) reads as it reads any field."
  (:require [co.fwoar.moldable.dom :as dom :refer [$ $$]]
            [wiki.coverage :as coverage]))

(defonce ^{:private true :doc "What each coverage on the page holds: its element -> {:preview :without}."}
  held (js/WeakMap.))

(defn- state
  "What a coverage holds: as the server drew it, until something here changed it."
  [box]
  (or (.get held box)
      {:preview (some-> (dom/data box "preview") js/JSON.parse js->clj)
       :without (coverage/read-written (some-> ($ box ".share-coverage-value") .-value))}))

(defn- say! [box text] (dom/text! ($ box ".share-summary") text))

(defn- show!
  "A coverage's pages and the pages left out of them, kept and drawn."
  [box preview without]
  (.set held box {:preview preview :without without})
  (when-let [value ($ box ".share-coverage-value")]
    (set! (.-value value) (coverage/written without)))
  (when-let [drawing ($ box ".share-coverage-drawing")]
    (when-not (dom/drawn? drawing) (dom/remember! drawing)) ; it came drawn: the server's
    (dom/draw! drawing (coverage/drawing preview without))
    ;; a box that was clicked holds what the click made of it, not what was drawn
    (doseq [check ($$ drawing ".share-item input")]
      (set! (.-checked check) (.hasAttribute check "checked"))))
  (say! box (if preview (coverage/summary preview without) "")))

(defn toggle!
  "The page `ref` of the coverage `at` is in is left out, or put back (never the
  page being shared)."
  [ref at]
  (when-let [box (dom/closest at "[data-share-coverage]")]
    (let [{:keys [preview without]} (state box)]
      (when (and preview (not= ref (get preview "root")))
        (show! box preview (if (contains? without ref) (disj without ref) (conj without ref)))))))

(defn- depth-chosen!
  "Another depth: what the link would then cover is asked for, and drawn; a page
  left out that is no longer within reach is forgotten."
  [box depth]
  (when-let [root (dom/data box "root")]
    (say! box "working…")
    (-> (dom/post-json "/api/share-preview" {:ref root :depth depth})
        (.then (fn [preview]
                 (let [known (set (map #(get % "ref") (get preview "nodes")))]
                   (show! box preview (set (filter known (:without (state box))))))))
        (.catch (fn [e] (say! box (str "could not work out the pages: " (.-message e))))))))

(defonce ^{:doc "What a coverage follows is listened to, once: the menu of depths it
  holds, and the menu whose choice it is shown for (data-follows-mode: that
  menu's live name, in the same sheet or document)."}
  listening
  (do (.addEventListener
       js/document "change"
       (fn [ev]
         (let [t (.-target ev)]
           (when (dom/matches? t "select[data-live]")
             (if-let [box (and (dom/matches? t ".share-depth") (dom/closest t "[data-share-coverage]"))]
               (depth-chosen! box (js/parseInt (.-value t) 10))
               (doseq [box ($$ (or (dom/closest t "dialog, .ui-root") js/document) "[data-share-coverage][data-follows-mode]")
                       :when (= (dom/data box "follows-mode") (dom/data t "live"))]
                 (set! (.-hidden box) (not= "viewer" (.-value t)))))))))
      true))
