(ns wiki.ui.list
  "The script of a shared list's page (the Worker's GET /l/<link>, wiki.edge.lists): asks the
  room for what the link opens, draws it (wiki.list-page), and runs its commands.

  The link's token is what follows the # of the address: it is sent in a header, to this
  address alone, and nowhere else. What this browser keeps (localStorage, under the link's
  id): for a link to edit, its own copy of the list, so that a change made while the room
  cannot be reached is kept and sent when it can; for one to claim, a secret made at random,
  by which what it claimed is its own. Neither is kept once the link opens nothing.

  A claim is never made here first: it is the room's to grant, and is asked for."
  (:require [co.fwoar.moldable.client :as client]
            [co.fwoar.moldable.dom :as dom]
            [co.fwoar.moldable.graph :as g]
            [co.fwoar.moldable.objects :as objects]
            [co.fwoar.moldable.shared-list :as shared]
            [co.fwoar.moldable.ui :as ui]
            [shadow.resource :as rc]
            [wiki.list-page :as page]))

(def ^:private texts
  {"edit"  (rc/inline "wiki/lists/edit.edn")
   "claim" (rc/inline "wiki/lists/claim.edn")
   "library" {"add-item"     (rc/inline "wiki/lists/components/add-item.edn")
              "item-said"    (rc/inline "wiki/lists/components/item-said.edn")
              "item-to-edit" (rc/inline "wiki/lists/components/item-to-edit.edn")
              "item-free"    (rc/inline "wiki/lists/components/item-free.edn")
              "item-mine"    (rc/inline "wiki/lists/components/item-mine.edn")
              "item-taken"   (rc/inline "wiki/lists/components/item-taken.edn")}})

(def ^:private link (last (.split (.-pathname js/location) "/")))
(defn- token [] (subs (.-hash js/location) (min 1 (count (.-hash js/location)))))

;; ------------------------------------------------------------ what is kept here

(defn- storage-key [what] (str "list:" link ":" what))
(defn- kept [what] (try (.getItem js/localStorage (storage-key what)) (catch :default _ nil)))
(defn- keep! [what text] (try (.setItem js/localStorage (storage-key what) text) (catch :default _ nil)))
(defn- forget! []
  (doseq [what ["copy" "holder" "replica"]]
    (try (.removeItem js/localStorage (storage-key what)) (catch :default _ nil))))

(defonce ^:private secrets (atom {}))
(defn- secret
  "A name made at random the first time, and the same after: kept, or where nothing can be
  kept, as long as the page is open."
  [what]
  (or (kept what) (get @secrets what)
      (let [s (.randomUUID js/crypto)]
        (swap! secrets assoc what s)
        (keep! what s)
        s)))

;; -------------------------------------------------------------------- the room

(defonce ^{:private true :doc "What the room last answered, the list as it stands here."} answer (atom nil))

(defn- say! "Tell who is reading how things stand." [text] (dom/text! (dom/$ "#list-says") text))

(defn- ask!
  "Ask the room -> a promise of [status answer]; [0 nil] where it cannot be reached."
  [request]
  (-> (js/fetch (str "/l/" link)
                #js {:method "POST" :cache "no-store" :credentials "omit"
                     :headers #js {"Authorization" (str "Bearer " (token)) "Content-Type" "application/json"}
                     :body (js/JSON.stringify (clj->js request))})
      (.then (fn [^js r] (-> (.json r) (.then (fn [body] [(.-status r) (js->clj body)])))))
      (.catch (fn [_] [0 nil]))))

(defn- draw! []
  (let [{:strs [title] :as drawn} (page/page texts @answer)
        mount (dom/mount)
        root  (dom/mount ".ui-root")]
    (dom/title! title)
    (if root
      (client/apply-ui! root drawn)
      (do (dom/html! mount (get drawn "html"))
          (client/start! (dom/mount ".ui-root") drawn "list" {:draw (fn [_] (draw!) (js/Promise.resolve nil))})))))

(defn- gone! []
  (forget!)
  (reset! answer nil)
  (dom/title! "Nothing here")
  (dom/html! (dom/mount) "<h2>This link does not open anything</h2><p>It may have been ended, or not copied whole. Whoever sent it can give you another.</p>")
  (say! ""))

(defn- took!
  "Take what the room answered: its list, brought together with the copy here."
  [{:strs [role list] :as said}]
  (let [copy (shared/merge-lists (get @answer "list" shared/empty-list) list)]
    (reset! answer (assoc said "list" copy))
    (when (= role "edit") (keep! "copy" (js/JSON.stringify (clj->js copy))))
    (draw!)))

(defonce ^{:private true :doc "The request under way, or the last: a promise."} turn (atom (js/Promise.resolve nil)))

(defn- in-turn!
  "`f` run when the requests before it have been answered -> a promise of what it gives. One
  at a time, so that no answer is taken after a later one's."
  [f]
  (reset! turn (.then @turn f f)))

(declare sync!)
(defonce ^:private waiting (atom {:ms 1000}))

(defn- soon!
  "Ask again before long: after a second, then twice as long each time, to a minute."
  []
  (let [{:keys [ms timer]} @waiting]
    (some-> timer js/clearTimeout)
    (reset! waiting {:ms (min 60000 (* 2 ms)) :timer (js/setTimeout sync! ms)})))

(defn- reached! "The room answered: nothing waits to be asked again." []
  (some-> (:timer @waiting) js/clearTimeout)
  (reset! waiting {:ms 1000}))

(defn- sync!
  "Bring the copy here and the room's level -> a promise."
  []
  (in-turn!
   (fn []
     (let [editing? (= "edit" (get @answer "role"))]
       (-> (ask! (if editing?
                   {"op" "sync" "list" (get @answer "list")}
                   {"op" "sync" "holder" (secret "holder")}))
           (.then (fn [[status said]]
                    (case status
                      200 (do (reached!) (took! said) (say! ""))
                      404 (do (reached!) (gone!))
                      413 (do (reached!) (say! "The list is full: what you changed last is only here."))
                      (do (soon!)
                          (say! (cond (nil? @answer) "The list cannot be reached just now. It is asked for again before long."
                                      editing?       "Not sent yet: what you change is kept here, and sent when the list can be reached."
                                      :else          "The list cannot be reached just now: what is taken may have changed.")))))))))))

;; -------------------------------------------------------------------- commands

(defn- here? [id]
  (some #(= id (get % "id")) (shared/items (get @answer "list"))))

(defn- change! "Change the copy here, show it, and send it -> a promise." [f]
  (swap! answer update "list" f)
  (keep! "copy" (js/JSON.stringify (clj->js (get @answer "list"))))
  (draw!)
  (sync!))

(defn- claim! [op id]
  (-> (in-turn! #(ask! {"op" op "item" id "holder" (secret "holder")}))
      (.then (fn [[status said]]
               (when (get said "list") (took! said))
               (say! (case status
                       200 ""
                       409 (if (= op "claim") "Somebody else has just taken that." "That was not yours.")
                       404 (if (get said "list") "That is no longer on the list." "")
                       "That could not be done just now: nothing has changed. Try again in a little while."))
               (when (and (= 404 status) (nil? (get said "list"))) (gone!))
               false))))

(def ^:private text client/value-text)

(defn- effects! []
  (ui/extend-table! {:effects page/effects})
  (client/effect! "list-add"
                  (fn [[title link note]]
                    (if (= "" (.trim (text title)))
                      (do (say! "Say what it is first.") (throw (js/Error. "nothing to add")))
                      (-> (change! #(shared/add % (secret "replica") (.randomUUID js/crypto)
                                                (into {} (remove (fn [[_ v]] (= "" v)))
                                                      {"title" (.trim (text title)) "link" (.trim (text link)) "note" (.trim (text note))})))
                          (.then (fn [_] false))))))
  (client/effect! "list-change"
                  (fn [[item what _was to]]
                    (let [id (text item)]
                      (if (and (here? id) (contains? #{"title" "link" "note"} (text what)))
                        (-> (change! #(shared/change % (secret "replica") id {(text what) (.trim (text to))})) (.then (fn [_] false)))
                        (do (say! "That is no longer on the list.") false)))))
  (client/effect! "list-remove"
                  (fn [[item]] (-> (change! #(shared/remove-item % (secret "replica") (text item))) (.then (fn [_] false)))))
  (client/effect! "list-claim"   (fn [[item]] (claim! "claim" (text item))))
  (client/effect! "list-release" (fn [[item]] (claim! "release" (text item)))))

;; ---------------------------------------------------------------------- begin

(defn- again! []
  (when (and @answer (= "visible" (.-visibilityState js/document))
             ;; (nobody's typing is drawn over)
             (not (dom/matches? (.-activeElement js/document) "input,textarea")))
    (sync!)))

(defonce ^{:doc "The page, begun."} started
  (do
    (g/adapt! objects/adapter)
    (dom/host! {:mount "#article" :href (fn [_] "#") :lost! (fn [_]) :route! (fn [])})
    (effects!)
    (if (= "" (token))
      (gone!)
      ;; a copy kept here is of a link to edit; what it opens now is the room's to say
      (do (when-let [copy (some-> (kept "copy") js/JSON.parse js->clj)]
            (reset! answer {"role" "edit" "list" copy})
            (draw!))
          (sync!)))
    (.addEventListener js/window "online" (fn [] (when @answer (sync!))))
    (.addEventListener js/document "visibilitychange" again!)
    (.addEventListener js/window "hashchange" (fn [] (.reload js/location)))
    (js/setInterval again! 60000)
    true))
